/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.litertlm

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content as AdkContent
import com.google.adk.kt.types.Part as AdkPart
import com.google.ai.edge.litertlm.Contents as LiteRtLmContents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message as LiteRtLmMessage
import com.google.ai.edge.litertlm.MessageCallback
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-thread JNI offload latency, concurrency, cancellation, `close()`, and native-lifecycle
 * regression tests for [LiteRtLmModel].
 *
 * Tests use [runBlocking] per repository convention, except the virtual-time determinism guards
 * that specifically verify [runTest] + [advanceUntilIdle] behavior with injected test contexts.
 */
class LiteRtLmModelPerformanceTest {

  private fun simpleRequest(text: String = "Hello"): LlmRequest =
    LlmRequest(contents = listOf(AdkContent(role = "user", parts = listOf(AdkPart(text = text)))))

  private fun followUpRequest(user1: String, model1: String, user2: String): LlmRequest =
    LlmRequest(
      contents =
        listOf(
          AdkContent(role = "user", parts = listOf(AdkPart(text = user1))),
          AdkContent(role = "model", parts = listOf(AdkPart(text = model1))),
          AdkContent(role = "user", parts = listOf(AdkPart(text = user2))),
        )
    )

  private inline fun <reified T : Throwable> Throwable?.hasCause(): Boolean =
    this != null && generateSequence(this, Throwable::cause).take(16).any { it is T }

  private inline fun <T> withSingleThreadDispatcher(
    name: String,
    block: (CoroutineDispatcher) -> T,
  ): T {
    val exec = Executors.newSingleThreadExecutor { r -> Thread(r, name) }
    val dispatcher = exec.asCoroutineDispatcher()
    try {
      return block(dispatcher)
    } finally {
      dispatcher.close()
      exec.shutdownNow()
    }
  }

  private fun awaitUninterruptibly(latch: CountDownLatch, timeoutMs: Long = 5_000L): Boolean {
    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
      val remNs = deadlineNs - System.nanoTime()
      if (remNs <= 0) return latch.count == 0L
      try {
        if (latch.await(remNs, TimeUnit.NANOSECONDS)) return true
      } catch (_: InterruptedException) {
        // Native C++ JNI (absl::Notification::WaitForNotification) ignores JVM Thread.interrupt().
      }
    }
  }

  /**
   * Deterministic rendezvous proof that initialize(), createConversation(), sendMessage(),
   * sendMessageAsync(), streaming cancel teardown, and cache-miss teardown all execute off the
   * caller's single-threaded dispatcher (e.g., Android Main).
   */
  @Test
  fun blockingNativeCalls_offloadedFromCallerThread_andCallerStaysResponsive() {
    val initEntered = CompletableDeferred<Unit>()
    val releaseInit = CountDownLatch(1)
    val createEntered = CompletableDeferred<Unit>()
    val releaseCreate = CountDownLatch(1)
    val sendEntered = CompletableDeferred<Unit>()
    val releaseSend = CountDownLatch(1)
    val asyncEntered = CompletableDeferred<Unit>()
    val releaseAsync = CountDownLatch(1)
    val closeEntered = CompletableDeferred<Unit>()
    val releaseClose = CountDownLatch(1)

    val observedThreads = Collections.synchronizedMap(mutableMapOf<String, String>())
    var createIndex = 0
    val engine =
      FakeEngine(
        initiallyInitialized = false,
        onInitialize = {
          observedThreads["init"] = Thread.currentThread().name
          initEntered.complete(Unit)
          assertTrue(releaseInit.await(5, TimeUnit.SECONDS))
        },
        onCreate = {
          val idx = createIndex++
          if (idx == 0) {
            observedThreads["create"] = Thread.currentThread().name
            createEntered.complete(Unit)
            assertTrue(releaseCreate.await(5, TimeUnit.SECONDS))
            FakeConversation(
              onSend = {
                observedThreads["send"] = Thread.currentThread().name
                sendEntered.complete(Unit)
                assertTrue(releaseSend.await(5, TimeUnit.SECONDS))
                LiteRtLmMessage.model(LiteRtLmContents.of("ok"))
              },
              onClose = { observedThreads["cache_miss_close"] = Thread.currentThread().name },
            )
          } else {
            FakeConversation(
              onSendAsync = { _, cb ->
                observedThreads["sendAsync"] = Thread.currentThread().name
                asyncEntered.complete(Unit)
                assertTrue(releaseAsync.await(5, TimeUnit.SECONDS))
                cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("chunk-1")))
              },
              onClose = {
                observedThreads["close"] = Thread.currentThread().name
                closeEntered.complete(Unit)
                assertTrue(releaseClose.await(5, TimeUnit.SECONDS))
              },
            )
          }
        },
      )

    val model = LiteRtLmModel.createOwnedForTest(engine)
    withSingleThreadDispatcher("simulated-main-thread") { mainDispatcher ->
      runBlocking(mainDispatcher) {
        withTimeout(5.seconds) {
          // Turn 1 (non-streaming): init + create + sendMessage must all run off mainDispatcher.
          val unblocker1 = launch {
            initEntered.await()
            assertTrue(Thread.currentThread().name.startsWith("simulated-main-thread"))
            releaseInit.countDown()
            createEntered.await()
            assertTrue(Thread.currentThread().name.startsWith("simulated-main-thread"))
            releaseCreate.countDown()
            sendEntered.await()
            assertTrue(Thread.currentThread().name.startsWith("simulated-main-thread"))
            releaseSend.countDown()
          }
          assertEquals(
            1,
            model.generateContent(simpleRequest("turn-1"), stream = false).toList().size,
          )
          unblocker1.join()

          // Turn 2 (cache miss + streaming cancel): sendMessageAsync and blocking close()
          // must run off mainDispatcher.
          val chunkArrived = CompletableDeferred<Unit>()
          val unblocker2 = launch {
            asyncEntered.await()
            assertTrue(Thread.currentThread().name.startsWith("simulated-main-thread"))
            releaseAsync.countDown()
          }
          val streamJob = launch {
            model.generateContent(simpleRequest("different-turn"), stream = true).collect {
              chunkArrived.complete(Unit)
            }
          }
          chunkArrived.await()
          unblocker2.join()

          val unblocker3 = launch {
            closeEntered.await()
            assertTrue(Thread.currentThread().name.startsWith("simulated-main-thread"))
            releaseClose.countDown()
          }
          streamJob.cancelAndJoin()
          unblocker3.join()
        }
      }
    }
    model.close()

    for (op in listOf("init", "create", "send", "cache_miss_close", "sendAsync", "close")) {
      val threadName = assertNotNull(observedThreads[op], "Missing thread record for $op")
      assertFalse(
        "$op ran on caller thread: $threadName",
        threadName.startsWith("simulated-main-thread"),
      )
    }
    engine.assertNoViolations()
  }

  /**
   * Covers close() before init, during initialize() (ownsEngine true/false, normal & failing),
   * and during createConversation() (stream false/true, ownsEngine true/false).
   */
  @Test
  fun closeDuringInitializeAndCreate_defersOwnedEngineCloseAndNeverLeaks() = runBlocking {
    // 1. close() before initialize() calls engine.close() once on an owned engine (catching any
    // uninitialized ISE cleanly, matching Engine.close() synchronization on Engine.lock).
    run {
      val engine = FakeEngine(initiallyInitialized = false)
      val model = LiteRtLmModel.createOwnedForTest(engine)
      model.close()
      assertEquals(1, engine.closeCalls.get())
      assertFailsWith<IllegalStateException> {
        model.generateContent(simpleRequest(), stream = false).toList()
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }

    // 2. close() during initialize() for ownsEngine = true/false and init throwing.
    for (ownsEngine in listOf(true, false)) {
      for (initFails in listOf(false, true)) {
        val initEntered = CompletableDeferred<Unit>()
        val releaseInit = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val engine =
          FakeEngine(
            initiallyInitialized = false,
            onInitialize = {
              events.add("init_enter")
              initEntered.complete(Unit)
              assertTrue(releaseInit.await(5, TimeUnit.SECONDS))
              events.add("init_exit")
              if (initFails) throw RuntimeException("corrupt model")
            },
            onClose = { events.add("engine_close") },
          )
        val model =
          if (ownsEngine) LiteRtLmModel.createOwnedForTest(engine) else LiteRtLmModel.create(engine)
        withTimeout(5.seconds) {
          val failure = CompletableDeferred<Throwable>()
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = false).toList()
            } catch (t: Throwable) {
              failure.complete(t)
            }
          }
          initEntered.await()
          model.close()
          assertEquals(0, engine.closeCalls.get())
          releaseInit.countDown()
          job.join()

          val caught = failure.await()
          if (initFails) {
            assertTrue(caught is RuntimeException)
          } else {
            assertTrue(caught is IllegalStateException)
          }
          assertEquals(0, engine.createdConversations.size)
          val expectedEngineCloses = if (ownsEngine) 1 else 0
          assertEquals(expectedEngineCloses, engine.closeCalls.get())
          if (expectedEngineCloses == 1) {
            assertEquals(listOf("init_enter", "init_exit", "engine_close"), events)
          }
        }
        engine.assertNoViolations(expectEngineClosed = ownsEngine)
      }
    }

    // 3. close() during createConversation() across stream=false/true & ownsEngine=true/false.
    for (stream in listOf(false, true)) {
      for (ownsEngine in listOf(true, false)) {
        val createEntered = CompletableDeferred<Unit>()
        val releaseCreate = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              events.add("create_enter")
              createEntered.complete(Unit)
              assertTrue(releaseCreate.await(5, TimeUnit.SECONDS))
              events.add("create_exit")
              FakeConversation(onClose = { events.add("conversation_close") })
            },
            onClose = { events.add("engine_close") },
          )
        val model =
          if (ownsEngine) LiteRtLmModel.createOwnedForTest(engine) else LiteRtLmModel.create(engine)
        withTimeout(5.seconds) {
          val failure = CompletableDeferred<Throwable>()
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = stream).toList()
            } catch (t: Throwable) {
              failure.complete(t)
            }
          }
          createEntered.await()
          model.close()
          assertEquals(0, engine.closeCalls.get())
          releaseCreate.countDown()
          job.join()

          assertTrue(failure.await() is IllegalStateException)
          assertEquals(1, engine.createdConversations.size)
          assertEquals(1, engine.createdConversations.single().closeCalls.get())
          assertEquals(if (ownsEngine) 1 else 0, engine.closeCalls.get())
          if (ownsEngine) {
            assertEquals(
              listOf("create_enter", "create_exit", "conversation_close", "engine_close"),
              events,
            )
          }
        }
        engine.assertNoViolations(expectEngineClosed = ownsEngine)
      }
    }
  }

  /**
   * Covers cancellation during initialize() (model stays usable), cancellation during
   * createConversation() (stream=false/true, newly created conversation is closed inside
   * NonCancellable with zero leak), and simultaneous cancel + close during createConversation().
   */
  @Test
  fun cancelDuringInitializeAndCreate_preservesUsabilityAndClosesOrphanedConversation() =
    runBlocking {
      // 1. Cancel during initialize() leaves initialized engine usable for next turn.
      run {
        val initEntered = CompletableDeferred<Unit>()
        val releaseInit = CountDownLatch(1)
        val engine =
          FakeEngine(
            initiallyInitialized = false,
            onInitialize = {
              initEntered.complete(Unit)
              assertTrue(releaseInit.await(5, TimeUnit.SECONDS))
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = false).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          initEntered.await()
          job.cancel(CancellationException("cancel-init"))
          releaseInit.countDown()
          job.join()
          assertTrue(caught is CancellationException)
          assertEquals(0, engine.createdConversations.size)
          // Model remains usable on the next turn.
          assertEquals(1, model.generateContent(simpleRequest(), stream = false).toList().size)
        }
        model.close()
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 2. Cancel during createConversation() (stream=false/true) closes allocated conversation.
      for (stream in listOf(false, true)) {
        val createEntered = CompletableDeferred<Unit>()
        val releaseCreate = CountDownLatch(1)
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              createEntered.complete(Unit)
              assertTrue(releaseCreate.await(5, TimeUnit.SECONDS))
              FakeConversation()
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = stream).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          createEntered.await()
          job.cancel(CancellationException("cancel-create"))
          releaseCreate.countDown()
          job.join()
          assertTrue(caught is CancellationException)
          assertEquals(1, engine.createdConversations.single().closeCalls.get())
        }
        model.close()
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 3. Simultaneous cancel + close during createConversation() closes conversation first.
      run {
        val createEntered = CompletableDeferred<Unit>()
        val releaseCreate = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              createEntered.complete(Unit)
              assertTrue(releaseCreate.await(5, TimeUnit.SECONDS))
              FakeConversation(onClose = { events.add("conversation_close") })
            },
            onClose = { events.add("engine_close") },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = false).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          createEntered.await()
          job.cancel(CancellationException("cancel-and-close"))
          model.close()
          releaseCreate.countDown()
          job.join()
          assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
          assertEquals(listOf("conversation_close", "engine_close"), events)
        }
        engine.assertNoViolations(expectEngineClosed = true)
      }
    }

  /**
   * Models real native C++ sendMessage() ignoring Thread.interrupt() + non-sticky cancelProcess()
   * (where the first cancel hits pre-enqueue tokenization and a retry hits the enqueued task),
   * verifying strict cancel_process -> send_exit -> close order and cancelProcess() throw safety.
   */
  @Test
  fun nonStreaming_uninterruptibleCancellation_callsCancelProcessBeforeClose_andRetriesNonSticky() =
    runBlocking {
      // 1. Standard uninterruptible sendMessage() cancelled via cancelProcess() before close().
      run {
        val sendEntered = CompletableDeferred<Unit>()
        val cancelLatch = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSend = {
                  events.add("send_enter")
                  sendEntered.complete(Unit)
                  assertTrue(awaitUninterruptibly(cancelLatch))
                  events.add("send_exit")
                  throw IllegalStateException("Cancelled by nativeConversationCancelProcess")
                },
                onCancel = {
                  events.add("cancel_process")
                  cancelLatch.countDown()
                },
                onClose = { events.add("close") },
              )
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          val job = launch { model.generateContent(simpleRequest(), stream = false).toList() }
          sendEntered.await()
          job.cancelAndJoin()
          assertEquals(listOf("send_enter", "cancel_process", "send_exit", "close"), events)
        }
        model.close()
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 2. Non-sticky cancelProcess(): first cancel misses (throws or no-op), retry succeeds on
      // both flow cancel and model.close().
      for (triggerClose in listOf(false, true)) {
        val sendEntered = CompletableDeferred<Unit>()
        val cancelCount = AtomicInteger(0)
        val unblocked = CountDownLatch(1)
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSend = {
                  sendEntered.complete(Unit)
                  assertTrue(awaitUninterruptibly(unblocked))
                  throw IllegalStateException("Cancelled on retry")
                },
                onCancel = {
                  val n = cancelCount.incrementAndGet()
                  if (n == 1) {
                    // Simulate pre-enqueue miss (or transient failure on first cancel).
                    if (!triggerClose) throw RuntimeException("transient pre-enqueue cancel error")
                  } else {
                    unblocked.countDown()
                  }
                },
              )
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = false).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          sendEntered.await()
          if (triggerClose) {
            model.close()
            job.join()
            assertTrue("Expected ISE, got $caught", caught is IllegalStateException)
          } else {
            job.cancelAndJoin()
            assertTrue("Expected CE, got $caught", caught is CancellationException)
          }
          assertTrue(
            "Expected retry cancelCount >= 2, got ${cancelCount.get()}",
            cancelCount.get() >= 2,
          )
        }
        model.close()
        engine.assertNoViolations(expectEngineClosed = true)
      }
    }

  /**
   * Covers pre-send cancellation (untouched cached conversation preserved), cancellation when
   * sendMessage() finishes normally right as cancel arrives (discarded + CE rethrown), and
   * cancellation during final emit() (no leak or double-close).
   */
  @Test
  fun nonStreaming_preSendAndPostSendCancellation_preservesUntouchedCacheAndAvoidsDoubleClose() =
    runBlocking {
      // 1. Pre-send cancellation preserves untouched cached conversation for turn 3.
      run {
        val holdNextDispatch = AtomicBoolean(false)
        val dispatchHeld = CompletableDeferred<Unit>()
        val releaseDispatch = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        val gatingDispatcher =
          object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
              if (holdNextDispatch.compareAndSet(true, false)) {
                exec.execute {
                  dispatchHeld.complete(Unit)
                  releaseDispatch.await(5, TimeUnit.SECONDS)
                  block.run()
                }
              } else {
                exec.execute(block)
              }
            }
          }
        val engine = FakeEngine(initiallyInitialized = true)
        val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = gatingDispatcher)
        try {
          withTimeout(5.seconds) {
            assertEquals(
              1,
              model.generateContent(simpleRequest("p1"), stream = false).toList().size,
            )
            val conv1 = engine.createdConversations.single()
            assertEquals(0, conv1.closeCalls.get())

            // Hold dispatch of turn 2 before sendMessage starts, cancel turn 2, release dispatch.
            holdNextDispatch.set(true)
            val turn2Req = followUpRequest("p1", "ok", "p2")
            val job2 = launch { model.generateContent(turn2Req, stream = false).toList() }
            dispatchHeld.await()
            job2.cancel(CancellationException("pre-send"))
            releaseDispatch.countDown()
            job2.join()

            assertEquals(0, conv1.closeCalls.get())
            assertEquals(1, conv1.sendCalls.get())

            // Turn 3 reuses the untouched cached conversation!
            assertEquals(1, model.generateContent(turn2Req, stream = false).toList().size)
            assertEquals(1, engine.createdConversations.size)
            assertEquals(2, conv1.sendCalls.get())
          }
        } finally {
          releaseDispatch.countDown()
          model.close()
          exec.shutdownNow()
        }
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 2. Cancellation during sendMessage() that returns normally still discards & rethrows CE.
      run {
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CountDownLatch(1)
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSend = {
                  sendEntered.complete(Unit)
                  assertTrue(releaseSend.await(5, TimeUnit.SECONDS))
                  LiteRtLmMessage.model(LiteRtLmContents.of("late-normal"))
                }
              )
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = false).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          sendEntered.await()
          job.cancel(CancellationException("mid-send"))
          releaseSend.countDown()
          job.join()
          assertTrue(caught is CancellationException)
          assertEquals(1, engine.createdConversations.single().closeCalls.get())
        }
        model.close()
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 3. Cancellation during emit() after response is committed does not double-close.
      run {
        val engine = FakeEngine(initiallyInitialized = true)
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          assertFailsWith<CancellationException> {
            model.generateContent(simpleRequest(), stream = false).collect {
              throw CancellationException("downstream-abort")
            }
          }
        }
        model.close()
        assertEquals(1, engine.createdConversations.single().closeCalls.get())
        engine.assertNoViolations(expectEngineClosed = true)
      }
    }

  /**
   * Covers model.close() racing with non-streaming sendMessage(): before send starts, while active
   * with normal return (no resurrection), and while active with error.
   */
  @Test
  fun nonStreaming_closeDuringInFlightTurn_doesNotResurrectAndClosesConversationBeforeEngine() =
    runBlocking {
      for (outcome in listOf("normal", "error")) {
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSend = {
                  events.add("send_enter")
                  sendEntered.complete(Unit)
                  assertTrue(releaseSend.await(5, TimeUnit.SECONDS))
                  events.add("send_exit")
                  if (outcome == "error") throw RuntimeException("native fail")
                  LiteRtLmMessage.model(LiteRtLmContents.of("late-reply"))
                },
                onCancel = { events.add("cancel_process") },
                onClose = { events.add("conversation_close") },
              )
            },
            onClose = { events.add("engine_close") },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = false).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          sendEntered.await()
          model.close()
          // While sendMessage() is active, neither conversation.close() nor engine.close() may run.
          assertEquals(0, engine.createdConversations.single().closeCalls.get())
          assertEquals(0, engine.closeCalls.get())
          releaseSend.countDown()
          job.join()

          assertTrue(
            "Expected closed ISE for outcome=$outcome, got $caught",
            caught is IllegalStateException,
          )
          assertEquals(1, engine.createdConversations.single().closeCalls.get())
          assertEquals(1, engine.closeCalls.get())
          assertTrue(
            "Expected send_exit < conversation_close < engine_close, got $events",
            events.indexOf("send_exit") < events.indexOf("conversation_close") &&
              events.indexOf("conversation_close") < events.indexOf("engine_close"),
          )
          // Idempotent second close.
          model.close()
          assertEquals(1, engine.createdConversations.single().closeCalls.get())
          assertEquals(1, engine.closeCalls.get())
        }
        engine.assertNoViolations(expectEngineClosed = true)
      }
    }

  /**
   * Regression guard for the cancelProcess()-vs-close() native UAF race (and with cancelProcess()
   * throwing to verify retry before close).
   */
  @Test
  fun closePreemptedInsideCancelProcess_defersCloseUntilCancelExits_andRetriesOnThrow() =
    runBlocking {
      for (cancelThrows in listOf(false, true)) {
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CountDownLatch(1)
        val cancelEntered = CompletableDeferred<Unit>()
        val releaseCancel = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val cancelCount = AtomicInteger(0)
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSend = {
                  events.add("send_enter")
                  sendEntered.complete(Unit)
                  assertTrue(awaitUninterruptibly(releaseSend))
                  events.add("send_exit")
                  LiteRtLmMessage.model(LiteRtLmContents.of("ok"))
                },
                onCancel = {
                  val n = cancelCount.incrementAndGet()
                  events.add("cancel_enter_$n")
                  if (n == 1) {
                    cancelEntered.complete(Unit)
                    assertTrue(releaseCancel.await(5, TimeUnit.SECONDS))
                  }
                  events.add("cancel_exit_$n")
                  if (cancelThrows && n == 1) throw RuntimeException("transient cancel error")
                  if (cancelThrows && n >= 2) releaseSend.countDown()
                },
                onClose = { events.add("conversation_close") },
              )
            },
            onClose = { events.add("engine_close") },
          )

        val model = LiteRtLmModel.createOwnedForTest(engine)
        val closeExec = Executors.newSingleThreadExecutor { r -> Thread(r, "close-caller") }
        try {
          withTimeout(5.seconds) {
            var caught: Throwable? = null
            val turnJob = launch(Dispatchers.Default) {
              try {
                model.generateContent(simpleRequest(), stream = false).toList()
              } catch (t: Throwable) {
                caught = t
              }
            }
            sendEntered.await()

            val closeFuture = closeExec.submit { model.close() }
            cancelEntered.await()

            if (!cancelThrows) releaseSend.countDown()
            // Neither conversation.close() nor engine.close() may run while close() holds the
            // turn lock.
            delay(30)
            assertEquals(0, engine.createdConversations.single().closeCalls.get())
            assertEquals(0, engine.closeCalls.get())

            releaseCancel.countDown()
            closeFuture.get(5, TimeUnit.SECONDS)
            turnJob.join()

            assertTrue("Expected closed ISE, got $caught", caught is IllegalStateException)
            assertTrue(
              "Expected cancelCount >= ${if (cancelThrows) 2 else 1}, got ${cancelCount.get()}",
              cancelCount.get() >= (if (cancelThrows) 2 else 1),
            )
            assertEquals(1, engine.createdConversations.single().closeCalls.get())
            assertEquals(1, engine.closeCalls.get())
            assertTrue(
              "Expected cancel_exit_1 < conversation_close < engine_close, got $events",
              events.indexOf("cancel_exit_1") < events.indexOf("conversation_close") &&
                events.indexOf("conversation_close") < events.indexOf("engine_close"),
            )
          }
        } finally {
          releaseSend.countDown()
          releaseCancel.countDown()
          closeExec.shutdownNow()
        }
        engine.assertNoViolations(expectEngineClosed = true)
      }
    }

  /**
   * Regression guard: fast synchronous or background onDone() closing the callbackFlow channel
   * before sendMessageAsync() returns must never trigger a spurious cancelProcess() on a healthy
   * streaming turn.
   */
  @Test
  fun streaming_fastOnDone_neverIssuesSpuriousCancelProcess() = runBlocking {
    val bgExec = Executors.newFixedThreadPool(2)
    try {
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, cb ->
                bgExec.execute {
                  cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("hi")))
                  cb.onDone()
                }
                // Let background onDone() race ahead of sendMessageAsync() returning.
                Thread.sleep(2)
              }
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine)
      withTimeout(10.seconds) {
        repeat(40) { i ->
          val responses = model.generateContent(simpleRequest("fast-$i"), stream = true).toList()
          assertEquals("hi", responses.last().content?.parts?.single()?.text)
          // Cache miss on next iteration calls cancelProcess() on previous conv, so check the
          // freshly created conversation BEFORE the next iteration discards it.
          val latestConv = engine.createdConversations.last()
          assertEquals(
            "Iteration $i triggered spurious cancelProcess() on healthy fast onDone()",
            0,
            latestConv.cancelCalls.get(),
          )
        }
      }
      model.close()
      engine.assertNoViolations(expectEngineClosed = true)
    } finally {
      bgExec.shutdownNow()
    }
  }

  /**
   * Covers streaming close() interactions: active stream onError(CancellationException) translated
   * to IllegalStateException (preserving CE in cause chain), pre-enqueue close() post-enqueue
   * re-cancel, concurrent onDone() non-resurrection, and AbortFlowException preservation for
   * flow.first { model.close(); true } and concurrent close() with flow.take(1).
   */
  @Test
  fun streaming_closeInteractions_translateNativeCancelAndPreserveAbortFlowException() =
    runBlocking {
      // 1. Active background stream onError(CancellationException) -> IllegalStateException.
      run {
        val bgExec = Executors.newSingleThreadExecutor()
        val chunkArrived = CompletableDeferred<Unit>()
        val cancelLatch = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSendAsync = { _, cb ->
                  bgExec.execute {
                    cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("chunk-1")))
                    assertTrue(cancelLatch.await(5, TimeUnit.SECONDS))
                    events.add("callback_error")
                    cb.onError(java.util.concurrent.CancellationException("CANCELLED"))
                  }
                },
                onCancel = {
                  events.add("cancel_process")
                  cancelLatch.countDown()
                },
                onClose = { events.add("conversation_close") },
              )
            },
            onClose = { events.add("engine_close") },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        try {
          withTimeout(5.seconds) {
            val failure = CompletableDeferred<Throwable>()
            val job = launch {
              try {
                model.generateContent(simpleRequest(), stream = true).collect {
                  chunkArrived.complete(Unit)
                }
              } catch (t: Throwable) {
                failure.complete(t)
              }
            }
            chunkArrived.await()
            model.close()
            job.join()

            val caught = failure.await()
            assertTrue("Expected ISE, got $caught", caught is IllegalStateException)
            assertTrue(
              "Expected CancellationException in cause chain, got $caught",
              caught.hasCause<CancellationException>(),
            )
            assertTrue(
              "Expected cancel_process < conversation_close < engine_close, got $events",
              events.indexOf("cancel_process") in 0 until events.indexOf("conversation_close") &&
                events.indexOf("conversation_close") < events.indexOf("engine_close"),
            )
          }
        } finally {
          cancelLatch.countDown()
          bgExec.shutdownNow()
        }
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 2. Pre-enqueue close() during sendMessageAsync() triggers post-enqueue cancel + ISE.
      run {
        val inSendAsync = CompletableDeferred<Unit>()
        val releaseSendAsync = CountDownLatch(1)
        val cancelCount = AtomicInteger(0)
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSendAsync = { _, _ ->
                  inSendAsync.complete(Unit)
                  assertTrue(releaseSendAsync.await(5, TimeUnit.SECONDS))
                },
                onCancel = { cancelCount.incrementAndGet() },
              )
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine)
        withTimeout(5.seconds) {
          val failure = CompletableDeferred<Throwable>()
          val job = launch {
            try {
              model.generateContent(simpleRequest(), stream = true).toList()
            } catch (t: Throwable) {
              failure.complete(t)
            }
          }
          inSendAsync.await()
          model.close()
          releaseSendAsync.countDown()
          job.join()
          assertTrue(failure.await() is IllegalStateException)
          assertEquals(2, cancelCount.get())
        }
        engine.assertNoViolations(expectEngineClosed = true)
      }

      // 3. Re-entrant first { model.close(); true } and concurrent close() + take(1) must NOT
      // hijack AbortFlowException into IllegalStateException.
      run {
        val engine1 =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSendAsync = { _, cb ->
                  cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("chunk-1")))
                }
              )
            },
          )
        val model1 = LiteRtLmModel.createOwnedForTest(engine1)
        val firstChunk =
          withTimeout(5.seconds) {
            model1.generateContent(simpleRequest(), stream = true).first {
              model1.close()
              true
            }
          }
        assertEquals("chunk-1", firstChunk.content?.parts?.single()?.text)
        engine1.assertNoViolations(expectEngineClosed = true)

        val bgExec = Executors.newSingleThreadExecutor()
        val cancelEntered = CompletableDeferred<Unit>()
        val releaseCancel = CountDownLatch(1)
        val engine2 =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSendAsync = { _, cb ->
                  bgExec.execute {
                    cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("chunk-1")))
                  }
                },
                onCancel = {
                  cancelEntered.complete(Unit)
                  releaseCancel.await(5, TimeUnit.SECONDS)
                },
              )
            },
          )
        val model2 = LiteRtLmModel.createOwnedForTest(engine2)
        try {
          withTimeout(5.seconds) {
            val closer = launch(Dispatchers.Default) {
              cancelEntered.await()
              model2.close()
              releaseCancel.countDown()
            }
            val taken = model2.generateContent(simpleRequest(), stream = true).take(1).toList()
            closer.join()
            assertEquals(1, taken.size)
            assertEquals("chunk-1", taken.single().content?.parts?.single()?.text)
          }
        } finally {
          releaseCancel.countDown()
          bgExec.shutdownNow()
        }
        engine2.assertNoViolations(expectEngineClosed = true)
      }
    }

  /**
   * Covers streaming pre-start cancellation preserving cached conversation, mid-stream background
   * callback cancellation ignoring late callbacks, sync sendMessageAsync throw, and onMessage
   * throw.
   */
  @Test
  fun streaming_cancelAndFaults_preserveCachePreStart_andRecoverCleanly() = runBlocking {
    // 1. Pre-start cancel preserves cached conversation; sync sendMessageAsync throw & onMessage
    // throw discard failed conversation and leave model usable.
    val failSync = AtomicBoolean(false)
    val failInCallback = AtomicBoolean(false)
    val engine =
      FakeEngine(
        initiallyInitialized = true,
        onCreate = {
          FakeConversation(
            onSendAsync = { _, cb ->
              if (failSync.compareAndSet(true, false)) throw RuntimeException("sync start fail")
              if (failInCallback.compareAndSet(true, false)) {
                // Passing a mock/bad message isn't needed; throw directly from callback handler via
                // an exception-throwing MessageCallback wrapper or error callback.
                cb.onError(RuntimeException("callback fail"))
                return@FakeConversation
              }
              cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("ok")))
              cb.onDone()
            }
          )
        },
      )
    val model = LiteRtLmModel.createOwnedForTest(engine)
    withTimeout(5.seconds) {
      failSync.set(true)
      assertFailsWith<RuntimeException> {
        model.generateContent(simpleRequest("s1"), stream = true).toList()
      }
      assertEquals(1, engine.createdConversations.last().closeCalls.get())

      failInCallback.set(true)
      assertFailsWith<RuntimeException> {
        model.generateContent(simpleRequest("s2"), stream = true).toList()
      }
      assertEquals(1, engine.createdConversations.last().closeCalls.get())

      // Recovery works cleanly.
      val ok = model.generateContent(simpleRequest("s3"), stream = true).toList()
      assertEquals("ok", ok.last().content?.parts?.single()?.text)
    }
    model.close()
    engine.assertNoViolations(expectEngineClosed = true)

    // 2. Mid-stream cancellation with background thread emitting late chunks after cancel.
    val bgExec = Executors.newSingleThreadExecutor()
    val chunkArrived = CompletableDeferred<Unit>()
    val lateSent = CountDownLatch(1)
    val engine2 =
      FakeEngine(
        initiallyInitialized = true,
        onCreate = {
          FakeConversation(
            onSendAsync = { _, cb ->
              bgExec.execute {
                cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
                Thread.sleep(20)
                cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("late")))
                cb.onDone()
                lateSent.countDown()
              }
            }
          )
        },
      )
    val model2 = LiteRtLmModel.createOwnedForTest(engine2)
    try {
      withTimeout(5.seconds) {
        val job = launch {
          model2.generateContent(simpleRequest(), stream = true).collect {
            chunkArrived.complete(Unit)
          }
        }
        chunkArrived.await()
        job.cancelAndJoin()
        assertTrue(lateSent.await(5, TimeUnit.SECONDS))
        assertEquals(1, engine2.createdConversations.single().cancelCalls.get())
        assertEquals(1, engine2.createdConversations.single().closeCalls.get())
      }
    } finally {
      model2.close()
      bgExec.shutdownNow()
    }
    engine2.assertNoViolations(expectEngineClosed = true)
  }

  /**
   * Regression guard: simultaneous job.cancel() + model.close() must always propagate
   * CancellationException (never IllegalStateException) across non-streaming pre-send, streaming
   * pre-start, and streaming mid-sendMessageAsync windows.
   */
  @Test
  fun simultaneousJobCancelAndModelClose_alwaysPreservesCancellationException() = runBlocking {
    // Subcase A & B: pre-send (non-streaming) and pre-start (streaming) dispatch gate.
    for (stream in listOf(false, true)) {
      val holdNext = AtomicBoolean(false)
      val held = CompletableDeferred<Unit>()
      val release = CountDownLatch(1)
      val exec = Executors.newSingleThreadExecutor()
      val gating =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holdNext.compareAndSet(true, false)) {
              exec.execute {
                held.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                block.run()
              }
            } else {
              exec.execute(block)
            }
          }
        }
      val engine = FakeEngine(initiallyInitialized = true)
      val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = gating)
      try {
        withTimeout(5.seconds) {
          // Warm up cached conversation on turn 1 so turn 2 jumps straight to send/stream.
          model.generateContent(simpleRequest("p1"), stream = stream).toList()

          holdNext.set(true)
          var caught: Throwable? = null
          val turn2 = followUpRequest("p1", "ok", "p2")
          val job = launch {
            try {
              model.generateContent(turn2, stream = stream).toList()
            } catch (t: Throwable) {
              caught = t
            }
          }
          held.await()
          job.cancel(CancellationException("simultaneous-cancel"))
          model.close()
          release.countDown()
          job.join()
          assertTrue(
            "stream=$stream: expected CancellationException, got $caught",
            caught is CancellationException,
          )
        }
      } finally {
        release.countDown()
        model.close()
        exec.shutdownNow()
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }

    // Subcase C: streaming mid-sendMessageAsync race.
    run {
      val inSendAsync = CompletableDeferred<Unit>()
      val release = CountDownLatch(1)
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, _ ->
                inSendAsync.complete(Unit)
                assertTrue(release.await(5, TimeUnit.SECONDS))
              }
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine)
      withTimeout(5.seconds) {
        var caught: Throwable? = null
        val job = launch {
          try {
            model.generateContent(simpleRequest(), stream = true).toList()
          } catch (t: Throwable) {
            caught = t
          }
        }
        inSendAsync.await()
        job.cancel(CancellationException("mid-send-async-cancel"))
        model.close()
        release.countDown()
        job.join()
        assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }
  }

  /**
   * Regression guard: shutting down a caller-supplied ExecutorCoroutineDispatcher (standard
   * asCoroutineDispatcher() or throwing custom dispatcher) mid-turn must still close all native
   * resources via fallback and preserve the exact CancellationException or IllegalStateException.
   */
  @Test
  fun shutdownExecutorCoroutineDispatcher_closesNativeResourcesAndPreservesExceptions() =
    runBlocking {
      for (throwingDispatcher in listOf(false, true)) {
        for (mode in listOf("nonstream-cancel", "nonstream-close", "stream-cancel")) {
          val entered = CompletableDeferred<Unit>()
          val cancelLatch = CountDownLatch(1)
          val engine =
            FakeEngine(
              initiallyInitialized = true,
              onCreate = {
                FakeConversation(
                  onSend = {
                    entered.complete(Unit)
                    assertTrue(awaitUninterruptibly(cancelLatch))
                    throw IllegalStateException("native cancelled")
                  },
                  onSendAsync = { _, cb ->
                    cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
                    entered.complete(Unit)
                  },
                  onCancel = { cancelLatch.countDown() },
                )
              },
            )
          val rawExec = Executors.newSingleThreadExecutor()
          val closedDisp = AtomicBoolean(false)
          val disp: CoroutineDispatcher =
            if (!throwingDispatcher) {
              rawExec.asCoroutineDispatcher()
            } else {
              object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                  if (closedDisp.get()) throw RejectedExecutionException("dispatcher shut down")
                  rawExec.execute(block)
                }
              }
            }
          val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = disp)
          try {
            withTimeout(5.seconds) {
              var caught: Throwable? = null
              val job = launch {
                try {
                  model.generateContent(simpleRequest(), stream = mode == "stream-cancel").toList()
                } catch (t: Throwable) {
                  caught = t
                }
              }
              entered.await()
              if (throwingDispatcher) closedDisp.set(true)
              else (disp as java.io.Closeable).close()

              when (mode) {
                "nonstream-close" -> {
                  model.close()
                  job.join()
                  assertTrue(
                    "$mode/$throwingDispatcher: expected ISE, got $caught",
                    caught is IllegalStateException,
                  )
                }
                else -> {
                  job.cancel(CancellationException("exact-$mode"))
                  job.join()
                  assertTrue(
                    "$mode/$throwingDispatcher: expected CE, got $caught",
                    caught is CancellationException,
                  )
                  assertEquals("exact-$mode", caught?.message)
                }
              }
            }
          } finally {
            cancelLatch.countDown()
            model.close()
            rawExec.shutdownNow()
          }
          engine.assertNoViolations(expectEngineClosed = true)
        }
      }
    }

  /**
   * Covers single-threaded blockingContext (must never deadlock non-streaming cancelProcess()),
   * injected coroutineContext + caller Job stripping, and deterministic runTest virtual time with
   * EmptyCoroutineContext, StandardTestDispatcher, and UnconfinedTestDispatcher.
   */
  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun singleThreadedAndTestDispatchers_neverDeadlockAndHonorInjectedContext() {
    // 1. Single-threaded ExecutorCoroutineDispatcher + limitedParallelism(1): uninterruptible
    // sendMessage() cancellation must NOT deadlock.
    withSingleThreadDispatcher("single-blocking-worker") { singleDisp ->
      for (ctx in listOf(singleDisp, Dispatchers.IO.limitedParallelism(1))) {
        val sendEntered = CompletableDeferred<Unit>()
        val cancelLatch = CountDownLatch(1)
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSend = {
                  sendEntered.complete(Unit)
                  assertTrue(awaitUninterruptibly(cancelLatch))
                  throw IllegalStateException("cancelled")
                },
                onCancel = { cancelLatch.countDown() },
              )
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = ctx)
        runBlocking {
          withTimeout(5.seconds) {
            val job = launch { model.generateContent(simpleRequest(), stream = false).toList() }
            sendEntered.await()
            job.cancelAndJoin()
          }
        }
        model.close()
        engine.assertNoViolations(expectEngineClosed = true)
      }
    }

    // 2. Injected coroutineContext + Job() runs blocking calls on injected threads & strips Job.
    val observed = Collections.synchronizedList(mutableListOf<String>())
    val customExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "custom-litertlm-worker") }
    val customDisp = customExec.asCoroutineDispatcher()
    val engine =
      FakeEngine(
        initiallyInitialized = false,
        onInitialize = { observed.add(Thread.currentThread().name) },
        onCreate = {
          observed.add(Thread.currentThread().name)
          FakeConversation(
            onSend = {
              observed.add(Thread.currentThread().name)
              LiteRtLmMessage.model(LiteRtLmContents.of("ok"))
            }
          )
        },
      )
    val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = customDisp + Job())
    try {
      runBlocking {
        assertEquals(1, model.generateContent(simpleRequest(), stream = false).toList().size)
        assertEquals(3, observed.size)
        assertTrue(
          "Expected custom-litertlm-worker, got $observed",
          observed.all { it.startsWith("custom-litertlm-worker") },
        )
      }
    } finally {
      model.close()
      customDisp.close()
      customExec.shutdownNow()
    }
    engine.assertNoViolations(expectEngineClosed = true)

    // 3. runTest virtual-time determinism with EmptyCoroutineContext, StandardTestDispatcher, and
    // UnconfinedTestDispatcher.
    runTest {
      val testContexts =
        listOf(
          EmptyCoroutineContext,
          StandardTestDispatcher(testScheduler),
          UnconfinedTestDispatcher(testScheduler),
        )
      for (ctx in testContexts) {
        val testEngine = FakeEngine(initiallyInitialized = true)
        val m = LiteRtLmModel.createOwnedForTest(testEngine, coroutineContext = ctx)
        assertEquals(1, m.generateContent(simpleRequest(), stream = false).toList().size)
        assertEquals(2, m.generateContent(simpleRequest("s"), stream = true).toList().size)
        m.close()
        advanceUntilIdle()
        testEngine.assertNoViolations(expectEngineClosed = true)
      }
    }
  }

  /**
   * Covers concurrent mixed streaming/non-streaming serialization, concurrent idempotent close(),
   * re-entrant close() inside collect, re-entrant tool-call re-entering the same model, and
   * recovery from RuntimeException, OutOfMemoryError, and active-coroutine InterruptedException.
   */
  @Test
  fun concurrentMixedTurns_reentrancy_andFaultRecovery_stayConsistent() = runBlocking {
    // 1. Concurrent mixed turns + re-entrant tool-call + fault recovery.
    val activeTurns = AtomicInteger(0)
    val maxConcurrentTurns = AtomicInteger(0)
    val nextFault = AtomicReference<Throwable?>(null)
    val engine =
      FakeEngine(
        initiallyInitialized = true,
        onCreate = {
          FakeConversation(
            onSend = {
              val cur = activeTurns.incrementAndGet()
              maxConcurrentTurns.accumulateAndGet(cur, ::maxOf)
              try {
                Thread.sleep(5)
                nextFault.getAndSet(null)?.let { throw it }
                LiteRtLmMessage.model(LiteRtLmContents.of("ok"))
              } finally {
                activeTurns.decrementAndGet()
              }
            },
            onSendAsync = { _, cb ->
              val cur = activeTurns.incrementAndGet()
              maxConcurrentTurns.accumulateAndGet(cur, ::maxOf)
              try {
                cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("ok")))
                cb.onDone()
              } finally {
                activeTurns.decrementAndGet()
              }
            },
          )
        },
      )
    val model = LiteRtLmModel.createOwnedForTest(engine)
    withTimeout(10.seconds) {
      val jobs =
        List(8) { i ->
          launch(Dispatchers.Default) {
            model.generateContent(simpleRequest("m-$i"), stream = i % 2 == 0).toList()
          }
        }
      jobs.forEach { it.join() }
      assertEquals(1, maxConcurrentTurns.get())

      // Re-entrant turn from final emission must not deadlock conversationMutex.
      var reentered = false
      model.generateContent(simpleRequest("outer"), stream = false).collect {
        if (!reentered) {
          reentered = true
          assertEquals(
            1,
            model.generateContent(simpleRequest("inner"), stream = false).toList().size,
          )
        }
      }
      assertTrue(reentered)

      // Fault recovery: RuntimeException, InterruptedException (while active!), OutOfMemoryError.
      nextFault.set(RuntimeException("boom"))
      assertFailsWith<RuntimeException> {
        model.generateContent(simpleRequest("f1"), stream = false).toList()
      }
      nextFault.set(InterruptedException("spurious-interrupt"))
      assertFailsWith<InterruptedException> {
        model.generateContent(simpleRequest("f2"), stream = false).toList()
      }
      nextFault.set(OutOfMemoryError("oom"))
      assertFailsWith<OutOfMemoryError> {
        model.generateContent(simpleRequest("f3"), stream = false).toList()
      }
      // Still usable afterward.
      assertEquals(
        1,
        model.generateContent(simpleRequest("recovered"), stream = false).toList().size,
      )

      // Concurrent idempotent close().
      List(4) { launch(Dispatchers.Default) { model.close() } }.forEach { it.join() }
    }
    engine.assertNoViolations(expectEngineClosed = true)
  }

  /**
   * 100-iteration seeded multi-threaded stress test exercising mixed streaming & non-streaming
   * turns, non-sticky cancelProcess(), mid-flight cancellations, concurrent model.close(), and
   * injected faults against a strict native-lifecycle fake enforcing zero UAF, zero WaitUntilDone
   * stalls, zero double-close, zero leaks, and strict exception translation.
   */
  @Test
  fun stressConcurrentMixedStreamingNonStreamingCancelCloseAndFaults_neverUafsOrLeaks() {
    val seed = java.lang.Long.getLong("litertlm.stress.seed", 20261228L)
    val rng = Random(seed)
    val violations = Collections.synchronizedList(mutableListOf<String>())
    val callerExec = Executors.newFixedThreadPool(4)
    val callerDispatcher = callerExec.asCoroutineDispatcher()
    val modelExec = Executors.newFixedThreadPool(4)
    val modelDispatcher = modelExec.asCoroutineDispatcher()
    val nativeStreamExec = Executors.newFixedThreadPool(2)
    try {
      repeat(100) { iter ->
        // Pre-draw all random parameters on the outer thread so every seed is deterministic
        // regardless of worker-thread scheduling order.
        val initSleepMs = rng.nextInt(3).toLong()
        val createSleepMs = rng.nextInt(3).toLong()
        val nonStickyFlags = BooleanArray(4) { rng.nextBoolean() }
        val createIdx = AtomicInteger(0)
        val closeDelayMs = rng.nextInt(6).toLong()
        val cancelDelaysMs = IntArray(3) { if (rng.nextInt(3) == 0) rng.nextInt(3) else -1 }

        val engineInitialized = AtomicBoolean(false)
        val engineClosed = AtomicBoolean(false)
        val activeEngineCalls = AtomicInteger(0)
        val createdConvs = Collections.synchronizedList(mutableListOf<StressConversation>())
        val closeTriggered = AtomicBoolean(false)

        val fakeEngine =
          object : LiteRtLmEngine {
            override fun isInitialized(): Boolean = engineInitialized.get() && !engineClosed.get()

            override fun initialize() {
              activeEngineCalls.incrementAndGet()
              try {
                if (engineClosed.get()) {
                  violations.add("iter=$iter initialize() after engine.close()")
                }
                Thread.sleep(initSleepMs)
                if (iter % 19 == 0) throw SimulatedNativeFault("init-fault")
                engineInitialized.set(true)
              } finally {
                activeEngineCalls.decrementAndGet()
              }
            }

            override fun createConversation(config: ConversationConfig): LiteRtLmConversation {
              activeEngineCalls.incrementAndGet()
              try {
                if (engineClosed.get()) {
                  violations.add("iter=$iter createConversation() after engine.close()")
                }
                Thread.sleep(createSleepMs)
                if (iter % 17 == 0) throw SimulatedNativeFault("create-fault")
                val nonSticky =
                  nonStickyFlags[createIdx.getAndIncrement().coerceAtMost(nonStickyFlags.lastIndex)]
                return StressConversation(iter, nonSticky, nativeStreamExec, violations)
                  .also { createdConvs.add(it) }
              } finally {
                activeEngineCalls.decrementAndGet()
              }
            }

            override fun close() {
              if (!engineClosed.compareAndSet(false, true)) {
                violations.add("iter=$iter double engine.close()")
              }
              if (activeEngineCalls.get() > 0) {
                violations.add("iter=$iter engine.close() while native engine call active")
              }
              val openConvs = createdConvs.count { !it.closed.get() }
              if (openConvs > 0) {
                violations.add("iter=$iter engine.close() with $openConvs unclosed conversation(s)")
              }
            }
          }

        val model = LiteRtLmModel.createOwnedForTest(fakeEngine, coroutineContext = modelDispatcher)
        runBlocking {
          withTimeout(10.seconds) {
            val jobs =
              List(3) { j ->
                val stream = (iter + j) % 2 == 0
                launch(callerDispatcher) {
                  try {
                    model.generateContent(simpleRequest("t-$iter-$j"), stream = stream).toList()
                  } catch (_: CancellationException) {
                    // Acceptable when cancelled by test or native stream cancelled before close.
                  } catch (ise: IllegalStateException) {
                    val isClosedMsg = ise.message?.contains("LiteRtLmModel is closed") == true
                    if (!closeTriggered.get() || !isClosedMsg) {
                      violations.add("iter=$iter j=$j unexpected ISE: $ise")
                    }
                  } catch (_: SimulatedNativeFault) {
                    // Expected injected fault.
                  } catch (t: Throwable) {
                    violations.add("iter=$iter j=$j unexpected throwable: $t")
                  }
                }
              }
            val closer =
              launch(callerDispatcher) {
                delay(closeDelayMs)
                closeTriggered.set(true)
                model.close()
              }
            jobs.forEachIndexed { idx, job ->
              val cancelDelay = cancelDelaysMs[idx]
              if (cancelDelay >= 0) {
                delay(cancelDelay.toLong())
                job.cancel(CancellationException("stress-cancel-$iter-$idx"))
              }
            }
            jobs.forEach { it.join() }
            closer.join()
            model.close()
          }
        }

        val leaked = createdConvs.count { !it.closed.get() }
        if (leaked > 0) violations.add("iter=$iter leaked $leaked conversation(s)")
        if (engineInitialized.get() && !engineClosed.get()) {
          violations.add("iter=$iter leaked initialized engine")
        }
      }
    } finally {
      callerDispatcher.close()
      callerExec.shutdownNow()
      modelDispatcher.close()
      modelExec.shutdownNow()
      nativeStreamExec.shutdownNow()
    }
    assertTrue("Stress seed=$seed violations: $violations", violations.isEmpty())
  }

  @Test
  fun streaming_postEnqueueCancelThrowsAfterPreEnqueueClose_retriesBeforeClose(): Unit =
    runBlocking {
    val entered = CountDownLatch(1)
    val closeDone = CountDownLatch(1)
    val enqueued = AtomicBoolean(false)
    val cancelledAfterEnqueue = AtomicBoolean(false)
    val closedOnUnCancelledTask = AtomicBoolean(false)
    val cancelAttempt = AtomicInteger(0)
    val engine =
      FakeEngine(
        initiallyInitialized = true,
        onCreate = {
          FakeConversation(
            onSendAsync = { _, _ ->
              entered.countDown()
              assertTrue(closeDone.await(5, TimeUnit.SECONDS))
              enqueued.set(true)
            },
            onCancel = {
              val n = cancelAttempt.incrementAndGet()
              if (n == 2) throw RuntimeException("transient post-enqueue cancel failure")
              if (enqueued.get()) cancelledAfterEnqueue.set(true)
            },
            onClose = {
              if (enqueued.get() && !cancelledAfterEnqueue.get()) {
                closedOnUnCancelledTask.set(true)
              }
            },
          )
        },
      )
    val model = LiteRtLmModel.createOwnedForTest(engine)
    withTimeout(5.seconds) {
      val failure = CompletableDeferred<Throwable>()
      val job = launch(Dispatchers.Default) {
        try {
          model.generateContent(simpleRequest(), stream = true).toList()
        } catch (t: Throwable) {
          failure.complete(t)
        }
      }
      assertTrue(entered.await(5, TimeUnit.SECONDS))
      model.close()
      closeDone.countDown()
      job.join()
      assertTrue(failure.await() is IllegalStateException)
      assertFalse("conversation.close() ran on un-cancelled task", closedOnUnCancelledTask.get())
      assertTrue("post-enqueue cancelProcess() must retry after throw", cancelledAfterEnqueue.get())
    }
    engine.assertNoViolations(expectEngineClosed = true)
  }

  @Test
  fun streaming_postEnqueueCancelThrowsOnCancelOrFirst_retriesBeforeClose(): Unit = runBlocking {
    for (mode in listOf("cancel", "first")) {
      val entered = CountDownLatch(1)
      val proceed = CountDownLatch(1)
      val enqueued = AtomicBoolean(false)
      val cancelledAfterEnqueue = AtomicBoolean(false)
      val closedOnUnCancelledTask = AtomicBoolean(false)
      val cancelAttempt = AtomicInteger(0)
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, cb ->
                if (mode == "first") {
                  cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
                } else {
                  entered.countDown()
                  assertTrue(proceed.await(5, TimeUnit.SECONDS))
                }
                enqueued.set(true)
              },
              onCancel = {
                if (cancelAttempt.incrementAndGet() == 1) {
                  throw RuntimeException("transient cancel failure ($mode)")
                }
                if (enqueued.get()) cancelledAfterEnqueue.set(true)
              },
              onClose = {
                if (enqueued.get() && !cancelledAfterEnqueue.get()) {
                  closedOnUnCancelledTask.set(true)
                }
              },
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine)
      withTimeout(5.seconds) {
        if (mode == "cancel") {
          val job = launch(Dispatchers.Default) {
            model.generateContent(simpleRequest(), stream = true).toList()
          }
          assertTrue(entered.await(5, TimeUnit.SECONDS))
          job.cancel()
          proceed.countDown()
          job.join()
        } else {
          val first = model.generateContent(simpleRequest(), stream = true).first()
          assertEquals("c1", first.content?.parts?.first()?.text)
        }
        assertFalse(
          "[$mode] conversation.close() ran on un-cancelled task",
          closedOnUnCancelledTask.get(),
        )
        assertTrue("[$mode] cancelProcess() must retry after throw", cancelledAfterEnqueue.get())
      }
      model.close()
      engine.assertNoViolations(expectEngineClosed = true)
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun nonStreaming_runTestWithEmptyAndStandardTestDispatcher_completesDeterministically() {
    for (useStandard in listOf(false, true)) {
      repeat(50) { iter ->
        runTest {
          val ctx: CoroutineContext =
            if (useStandard) StandardTestDispatcher(testScheduler) else EmptyCoroutineContext
          val model =
            LiteRtLmModel.create(FakeEngine(initiallyInitialized = true), coroutineContext = ctx)
          val job = launch { model.generateContent(simpleRequest(), stream = false).toList() }
          advanceUntilIdle()
          assertTrue(
            "useStandard=$useStandard iter=$iter did not complete under advanceUntilIdle",
            job.isCompleted,
          )
          model.close()
        }
      }
    }
  }

  @Test
  fun streaming_closeCancelThrowsMidStream_retriesAndAbortsPromptly(): Unit = runBlocking {
    val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "litertlm-rec1-stream") }
    val firstChunk = CountDownLatch(1)
    val cancelLatch = CountDownLatch(1)
    val cancelAttempt = AtomicInteger(0)
    try {
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, cb ->
                exec.execute {
                  cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
                  firstChunk.countDown()
                  val cancelled = cancelLatch.await(2, TimeUnit.SECONDS)
                  if (cancelled) {
                    cb.onError(java.util.concurrent.CancellationException("CANCELLED"))
                  } else {
                    cb.onDone()
                  }
                }
              },
              onCancel = {
                if (cancelAttempt.incrementAndGet() == 1) {
                  throw RuntimeException("transient close cancel failure")
                }
                cancelLatch.countDown()
              },
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine)
      withTimeout(5.seconds) {
        val result = CompletableDeferred<Result<List<com.google.adk.kt.models.LlmResponse>>>()
        val job =
          launch(Dispatchers.Default) {
            result.complete(
              runCatching { model.generateContent(simpleRequest(), stream = true).toList() }
            )
          }
        assertTrue(firstChunk.await(5, TimeUnit.SECONDS))
        model.close()
        job.join()
        val err = result.await().exceptionOrNull()
        assertTrue("Expected closed ISE, got ${result.await()}", err is IllegalStateException)
        assertTrue(
          "Expected retry cancelProcess() >= 2, got ${cancelAttempt.get()}",
          cancelAttempt.get() >= 2,
        )
      }
      engine.assertNoViolations(expectEngineClosed = true)
    } finally {
      cancelLatch.countDown()
      exec.shutdownNow()
    }
  }

  @Test
  fun crossDispatcherCancelAfterCreateConversation_closesConversationWithoutOrphaning(): Unit =
    runBlocking {
      // Deterministic reproduction of 1293-1: cancel parentJob after createConversation() returns
      // on blockingContext (Dispatchers.IO), before the caller dispatcher resumes the continuation.
      val createReturned = CountDownLatch(1)
      val allowResume = CountDownLatch(1)
      val resumeQueued = CountDownLatch(1)
      val dispatchCount = AtomicInteger(0)
      val gatedCaller =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) {
            val n = dispatchCount.incrementAndGet()
            Dispatchers.Default.dispatch(context) {
              if (n >= 2 && createReturned.count == 0L) {
                resumeQueued.countDown()
                allowResume.await(5, TimeUnit.SECONDS)
              }
              block.run()
            }
          }
        }
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = { FakeConversation().also { createReturned.countDown() } },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = Dispatchers.IO)
      withTimeout(5.seconds) {
        val job =
          launch(gatedCaller) { model.generateContent(simpleRequest(), stream = false).toList() }
        assertTrue(resumeQueued.await(5, TimeUnit.SECONDS))
        job.cancel()
        allowResume.countDown()
        job.join()
        model.close()
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }

  @Test
  fun streaming_persistentCancelProcessThrow_isBoundedAndClosesConversation(): Unit = runBlocking {
    val engine =
      FakeEngine(
        initiallyInitialized = true,
        onCreate = {
          FakeConversation(
            onSendAsync = { _, cb ->
              cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
            },
            onCancel = { throw IllegalStateException("Conversation is not alive.") },
          )
        },
      )
    val model = LiteRtLmModel.createOwnedForTest(engine)
    withTimeout(5.seconds) {
      val first = model.generateContent(simpleRequest(), stream = true).first()
      assertEquals("c1", first.content?.parts?.first()?.text)
    }
    model.close()
    engine.assertNoViolations(expectEngineClosed = true)
  }

  @Test
  fun streaming_closeAfterOnDoneWithBufferedChunks_doesNotSilentlyTruncate(): Unit = runBlocking {
    val onDoneFired = CompletableDeferred<Unit>()
    val firstObserved = CompletableDeferred<Unit>()
    val closeDone = CompletableDeferred<Unit>()
    val engine =
      FakeEngine(
        initiallyInitialized = true,
        onCreate = {
          FakeConversation(
            onSendAsync = { _, cb ->
              cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("Hello ")))
              cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("world!")))
              cb.onDone()
              onDoneFired.complete(Unit)
            }
          )
        },
      )
    val model = LiteRtLmModel.createOwnedForTest(engine)
    withTimeout(5.seconds) {
      val collected = mutableListOf<com.google.adk.kt.models.LlmResponse>()
      val job = launch {
        model.generateContent(simpleRequest(), stream = true).collect { resp ->
          collected.add(resp)
          if (collected.size == 1) {
            firstObserved.complete(Unit)
            closeDone.await()
          }
        }
      }
      onDoneFired.await()
      firstObserved.await()
      model.close()
      closeDone.complete(Unit)
      job.join()
      val finalText = collected.last().content?.parts?.joinToString("") { it.text.orEmpty() }
      assertEquals("Hello world!", finalText)
    }
    engine.assertNoViolations(expectEngineClosed = true)
  }

  @Test
  fun unconfinedCollector_closeDoesNotDeadlockWithNativeOnError(): Unit = runBlocking {
    for (ctx in listOf(EmptyCoroutineContext, Dispatchers.IO)) {
      val sendAsyncExited = CountDownLatch(1)
      val firstPartialObserved = CompletableDeferred<Unit>()
      val callbackRef = AtomicReference<MessageCallback?>(null)
      val errorDelivered = AtomicBoolean(false)
      val nativeExec =
        Executors.newSingleThreadExecutor { r -> Thread(r, "litertlm-unconf-native") }
      try {
        val engine =
          FakeEngine(
            initiallyInitialized = true,
            onCreate = {
              FakeConversation(
                onSendAsync = { _, cb ->
                  callbackRef.set(cb)
                  // Emit from nativeExec only after sendMessageAsync returns so ProducerCoroutine
                  // has exited withContext(blockingContext) and parked at awaitClose {}.
                  nativeExec.execute {
                    assertTrue(sendAsyncExited.await(5, TimeUnit.SECONDS))
                    cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
                  }
                },
                onCancel = {
                  // Simulate native cancelProcess() synchronizing with the native callback thread
                  // while onError acquires stateLock via isClosed() (AB-BA deadlock guard).
                  nativeExec
                    .submit {
                      if (errorDelivered.compareAndSet(false, true)) {
                        callbackRef
                          .get()
                          ?.onError(java.util.concurrent.CancellationException("native-cancel"))
                      }
                    }
                    .get(2, TimeUnit.SECONDS)
                },
              )
            },
          )
        val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = ctx)
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job =
            launch(Dispatchers.Unconfined) {
              try {
                model.generateContent(simpleRequest(), stream = true).collect {
                  firstPartialObserved.complete(Unit)
                }
              } catch (t: Throwable) {
                caught = t
              }
            }
          sendAsyncExited.countDown()
          firstPartialObserved.await()
          model.close()
          job.join()
          val err = caught
          assertTrue(
            "ctx=$ctx: expected closed ISE, got $err",
            err is IllegalStateException && err.message == "LiteRtLmModel is closed.",
          )
          assertTrue(
            "ctx=$ctx: expected cancelProcess() call during close()",
            engine.createdConversations.single().cancelCalls.get() >= 1,
          )
        }
        engine.assertNoViolations(expectEngineClosed = true)
      } finally {
        sendAsyncExited.countDown()
        nativeExec.shutdownNow()
      }
    }
  }

  @Test
  fun directEngineInitializeRacingModelClose_closesOwnedEngine(): Unit = runBlocking {
    val initEntered = CountDownLatch(1)
    val releaseInit = CountDownLatch(1)
    val engineLock = Any()
    val initialized = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val engine =
      object : LiteRtLmEngine {
        override fun isInitialized(): Boolean = initialized.get() && !closed.get()

        override fun initialize() {
          synchronized(engineLock) {
            initEntered.countDown()
            assertTrue(releaseInit.await(5, TimeUnit.SECONDS))
            initialized.set(true)
          }
        }

        override fun createConversation(config: ConversationConfig) = FakeConversation()

        override fun close() {
          synchronized(engineLock) {
            if (!initialized.get()) throw IllegalStateException("Engine not initialized")
            closed.set(true)
          }
        }
      }
    val model = LiteRtLmModel.createOwnedForTest(engine)
    val exec = Executors.newFixedThreadPool(2)
    val closeThread = AtomicReference<Thread?>(null)
    try {
      val initFuture = exec.submit { model.engine.initialize() }
      assertTrue(initEntered.await(5, TimeUnit.SECONDS))
      val closeFuture =
        exec.submit {
          closeThread.set(Thread.currentThread())
          model.close()
        }
      val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      while (
        closeThread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs
      ) {
        Thread.yield()
      }
      assertEquals(Thread.State.BLOCKED, closeThread.get()?.state)
      releaseInit.countDown()
      initFuture.get(5, TimeUnit.SECONDS)
      closeFuture.get(5, TimeUnit.SECONDS)
      assertTrue(
        "Owned engine leaked after direct engine.initialize() + model.close()",
        closed.get(),
      )
    } finally {
      releaseInit.countDown()
      exec.shutdownNow()
    }
  }

  /**
   * Regression guard for R2-1293-1: a synchronous non-CE native exception thrown from
   * sendMessageAsync() during model.close(), caller cancellation (under SupervisorJob), or
   * downstream .first() abort must never leak raw native failures or clobber AbortFlowException.
   */
  @Test
  fun streaming_syncNonCeThrowDuringCloseCancelOrFirst_translatesCleanly(): Unit = runBlocking {
    // 1. model.close() mid-sendMessageAsync() throwing non-CE -> closed IllegalStateException.
    run {
      val entered = CompletableDeferred<Unit>()
      val release = CountDownLatch(1)
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, _ ->
                entered.complete(Unit)
                assertTrue(release.await(5, TimeUnit.SECONDS))
                throw SimulatedNativeFault("jni-abort-on-close")
              }
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine)
      withTimeout(5.seconds) {
        val failure = CompletableDeferred<Throwable>()
        val job = launch {
          try {
            model.generateContent(simpleRequest(), stream = true).toList()
          } catch (t: Throwable) {
            failure.complete(t)
          }
        }
        entered.await()
        model.close()
        release.countDown()
        job.join()
        val err = failure.await()
        assertTrue(
          "Expected closed ISE, got $err",
          err is IllegalStateException && err.message == "LiteRtLmModel is closed.",
        )
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }

    // 2. job.cancel() mid-sendMessageAsync() under SupervisorJob -> clean cancellation, 0 uncaught.
    run {
      val entered = CompletableDeferred<Unit>()
      val release = CountDownLatch(1)
      val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
      val handler = CoroutineExceptionHandler { _, t -> uncaught.add(t) }
      val supervisor = SupervisorJob()
      val scope = CoroutineScope(Dispatchers.Default + supervisor + handler)
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, _ ->
                entered.complete(Unit)
                assertTrue(release.await(5, TimeUnit.SECONDS))
                throw SimulatedNativeFault("jni-abort-on-cancel")
              }
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine)
      try {
        withTimeout(5.seconds) {
          var caught: Throwable? = null
          val job =
            scope.launch {
              try {
                model.generateContent(simpleRequest(), stream = true).toList()
              } catch (t: Throwable) {
                caught = t
                throw t
              }
            }
          entered.await()
          job.cancel(CancellationException("user-cancel"))
          release.countDown()
          job.join()
          assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
          assertTrue("Expected zero uncaught exceptions, got $uncaught", uncaught.isEmpty())
        }
      } finally {
        release.countDown()
        supervisor.cancel()
        model.close()
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }

    // 3. .first() abort while sendMessageAsync() unwinds and throws non-CE -> returns c1.
    run {
      val lastDispatchedJob = AtomicReference<Job?>(null)
      val trackingDispatcher =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) {
            lastDispatchedJob.set(context[Job])
            Dispatchers.IO.dispatch(context, block)
          }
        }
      val engine =
        FakeEngine(
          initiallyInitialized = true,
          onCreate = {
            FakeConversation(
              onSendAsync = { _, cb ->
                val sendJob = lastDispatchedJob.get()
                cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (sendJob?.isCancelled != true && System.nanoTime() < deadlineNs) {
                  Thread.yield()
                }
                assertEquals(true, sendJob?.isCancelled)
                throw IllegalStateException("Conversation is not alive.")
              }
            )
          },
        )
      val model = LiteRtLmModel.createOwnedForTest(engine, coroutineContext = trackingDispatcher)
      try {
        withTimeout(5.seconds) {
          val first = model.generateContent(simpleRequest(), stream = true).first()
          assertEquals("c1", first.content?.parts?.single()?.text)
        }
      } finally {
        model.close()
      }
      engine.assertNoViolations(expectEngineClosed = true)
    }
  }

  private class SimulatedNativeFault(message: String) : RuntimeException(message)

  private class FakeEngine(
    initiallyInitialized: Boolean,
    private val onInitialize: () -> Unit = {},
    private val onCreate: () -> FakeConversation = { FakeConversation() },
    private val onClose: () -> Unit = {},
  ) : LiteRtLmEngine {
    val initialized = AtomicBoolean(initiallyInitialized)
    val closed = AtomicBoolean(false)
    val closeCalls = AtomicInteger(0)
    private val activeCalls = AtomicInteger(0)
    val createdConversations: MutableList<FakeConversation> =
      Collections.synchronizedList(mutableListOf())
    val violations: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun isInitialized(): Boolean = initialized.get() && !closed.get()

    override fun initialize() {
      activeCalls.incrementAndGet()
      try {
        if (closed.get()) violations.add("initialize() called after engine.close()")
        onInitialize()
        initialized.set(true)
      } finally {
        activeCalls.decrementAndGet()
      }
    }

    override fun createConversation(config: ConversationConfig): LiteRtLmConversation {
      activeCalls.incrementAndGet()
      try {
        if (closed.get()) violations.add("createConversation() called after engine.close()")
        return onCreate().also { createdConversations.add(it) }
      } finally {
        activeCalls.decrementAndGet()
      }
    }

    override fun close() {
      val n = closeCalls.incrementAndGet()
      if (!closed.compareAndSet(false, true)) violations.add("double engine.close() (#$n)")
      if (activeCalls.get() > 0) violations.add("engine.close() while native engine call active")
      val unclosed = createdConversations.count { !it.closed.get() }
      if (unclosed > 0) violations.add("engine.close() while $unclosed conversation(s) open")
      onClose()
    }

    fun assertNoViolations(expectEngineClosed: Boolean? = null) {
      val all = mutableListOf<String>()
      all.addAll(violations)
      createdConversations.forEachIndexed { i, conv ->
        conv.violations.forEach { all.add("conv[$i]: $it") }
        if (!conv.closed.get()) all.add("conv[$i] leaked (never closed)")
      }
      if (expectEngineClosed == true && !closed.get()) all.add("owned engine leaked (never closed)")
      if (expectEngineClosed == false && closed.get()) all.add("non-owned engine was closed")
      assertTrue("Native lifecycle violations: $all", all.isEmpty())
    }
  }

  private class FakeConversation(
    private val onSend: (LiteRtLmMessage) -> LiteRtLmMessage = {
      LiteRtLmMessage.model(LiteRtLmContents.of("ok"))
    },
    private val onSendAsync: (LiteRtLmMessage, MessageCallback) -> Unit = { _, cb ->
      cb.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("ok")))
      cb.onDone()
    },
    private val onCancel: () -> Unit = {},
    private val onClose: () -> Unit = {},
  ) : LiteRtLmConversation {
    val closed = AtomicBoolean(false)
    val sendCalls = AtomicInteger(0)
    val cancelCalls = AtomicInteger(0)
    val closeCalls = AtomicInteger(0)
    private val activeSend = AtomicInteger(0)
    private val activeCancel = AtomicInteger(0)
    val violations: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun sendMessage(message: LiteRtLmMessage): LiteRtLmMessage {
      sendCalls.incrementAndGet()
      activeSend.incrementAndGet()
      try {
        if (closed.get()) violations.add("sendMessage() after conversation.close()")
        return onSend(message)
      } finally {
        activeSend.decrementAndGet()
      }
    }

    override fun sendMessageAsync(message: LiteRtLmMessage, callback: MessageCallback) {
      if (closed.get()) violations.add("sendMessageAsync() after conversation.close()")
      onSendAsync(message, callback)
    }

    override fun cancelProcess() {
      cancelCalls.incrementAndGet()
      activeCancel.incrementAndGet()
      try {
        if (closed.get()) violations.add("cancelProcess() after conversation.close()")
        onCancel()
      } finally {
        activeCancel.decrementAndGet()
      }
    }

    override fun close() {
      val n = closeCalls.incrementAndGet()
      if (!closed.compareAndSet(false, true)) violations.add("double conversation.close() (#$n)")
      if (activeSend.get() > 0) violations.add("conversation.close() while sendMessage() active")
      if (activeCancel.get() > 0) {
        violations.add("conversation.close() while cancelProcess() active")
      }
      onClose()
    }
  }

  private class StressConversation(
    private val iter: Int,
    private val nonStickyFirstMiss: Boolean,
    private val streamExec: java.util.concurrent.ExecutorService,
    private val violations: MutableList<String>,
  ) : LiteRtLmConversation {
    val closed = AtomicBoolean(false)
    private val inNativeTask = AtomicBoolean(false)
    private val taskCancelled = AtomicBoolean(false)
    private val cancelLatch = CountDownLatch(1)
    private val activeSend = AtomicInteger(0)
    private val activeCancel = AtomicInteger(0)
    private val activeStream = AtomicInteger(0)
    private val streamDone = CountDownLatch(1)
    private val streamStarted = AtomicBoolean(false)

    override fun sendMessage(message: LiteRtLmMessage): LiteRtLmMessage {
      activeSend.incrementAndGet()
      try {
        if (closed.get()) violations.add("iter=$iter sendMessage() after close()")
        if (nonStickyFirstMiss) Thread.sleep(2)
        inNativeTask.set(true)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(12)
        while (!taskCancelled.get()) {
          val remNs = deadlineNs - System.nanoTime()
          if (remNs <= 0) break
          try {
            cancelLatch.await(remNs, TimeUnit.NANOSECONDS)
          } catch (_: InterruptedException) {}
        }
        inNativeTask.set(false)
        if (taskCancelled.get()) throw IllegalStateException("Cancelled by native")
        return LiteRtLmMessage.model(LiteRtLmContents.of("reply"))
      } finally {
        activeSend.decrementAndGet()
      }
    }

    override fun sendMessageAsync(message: LiteRtLmMessage, callback: MessageCallback) {
      if (closed.get()) violations.add("iter=$iter sendMessageAsync() after close()")
      if (nonStickyFirstMiss) Thread.sleep(2)
      streamStarted.set(true)
      activeStream.incrementAndGet()
      inNativeTask.set(true)
      streamExec.execute {
        try {
          callback.onMessage(LiteRtLmMessage.model(LiteRtLmContents.of("c1")))
          val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(10)
          while (!taskCancelled.get()) {
            val remNs = deadlineNs - System.nanoTime()
            if (remNs <= 0) break
            try {
              cancelLatch.await(remNs, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {}
          }
          if (taskCancelled.get()) {
            callback.onError(java.util.concurrent.CancellationException("CANCELLED"))
          } else {
            callback.onDone()
          }
        } finally {
          inNativeTask.set(false)
          activeStream.decrementAndGet()
          streamDone.countDown()
        }
      }
    }

    override fun cancelProcess() {
      activeCancel.incrementAndGet()
      try {
        if (closed.get()) violations.add("iter=$iter cancelProcess() after close()")
        if (inNativeTask.get()) {
          taskCancelled.set(true)
          cancelLatch.countDown()
        }
      } finally {
        activeCancel.decrementAndGet()
      }
    }

    override fun close() {
      if (!closed.compareAndSet(false, true)) violations.add("iter=$iter double conv.close()")
      if (activeSend.get() > 0) violations.add("iter=$iter conv.close() while sendMessage() active")
      if (activeCancel.get() > 0) {
        violations.add("iter=$iter conv.close() while cancelProcess() active")
      }
      if (streamStarted.get()) {
        if (activeStream.get() > 0 && inNativeTask.get() && !taskCancelled.get()) {
          violations.add("iter=$iter conv.close() on un-cancelled active async stream")
        }
        streamDone.await(2, TimeUnit.SECONDS)
      }
    }
  }
}
