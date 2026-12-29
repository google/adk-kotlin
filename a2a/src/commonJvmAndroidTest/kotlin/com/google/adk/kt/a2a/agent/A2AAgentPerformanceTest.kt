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

package com.google.adk.kt.a2a.agent

import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.userMessage
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.function.BiConsumer
import java.util.function.Consumer
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger as JulLogger
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.a2aproject.sdk.client.Client
import org.a2aproject.sdk.client.ClientEvent
import org.a2aproject.sdk.client.MessageEvent
import org.a2aproject.sdk.client.TaskEvent
import org.a2aproject.sdk.spec.A2AClientException
import org.a2aproject.sdk.spec.AgentCapabilities
import org.a2aproject.sdk.spec.AgentCard
import org.a2aproject.sdk.spec.CancelTaskParams
import org.a2aproject.sdk.spec.Message
import org.a2aproject.sdk.spec.Task
import org.a2aproject.sdk.spec.TaskState
import org.a2aproject.sdk.spec.TaskStatus
import org.a2aproject.sdk.spec.TextPart
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@RunWith(JUnit4::class)
class A2AAgentPerformanceTest {

  private fun testAgentCard(streaming: Boolean = false): AgentCard =
    AgentCard.builder()
      .name("remote-agent")
      .description("Remote Agent")
      .url("http://example.com")
      .version("1.0.0")
      .defaultInputModes(listOf("text"))
      .defaultOutputModes(listOf("text"))
      .skills(listOf())
      .supportedInterfaces(listOf())
      .capabilities(AgentCapabilities.builder().streaming(streaming).build())
      .build()

  private fun testContext(mode: StreamingMode = StreamingMode.NONE): InvocationContext {
    val session =
      Session(
        key = SessionKey(appName = "demo", userId = "user", id = "session-1"),
        events =
          mutableListOf(
            Event(invocationId = "invocation-0", author = "user", content = userMessage("hello"))
          ),
      )
    return InvocationContext(
      agent = DummyAgent(),
      session = session,
      runConfig = RunConfig(streamingMode = mode),
    )
  }

  private fun agentMessage(text: String): Message =
    Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(TextPart(text))).build()

  /**
   * Non-copyable [Error] subclass whose constructor signature `(String, Int)` prevents
   * `kotlinx.coroutines` stack-trace recovery from cloning the instance and dropping
   * `suppressedExceptions` across coroutine boundaries.
   */
  private class FatalTestError(message: String, val marker: Int) : Error(message)

  private fun taskWithState(id: String, state: TaskState): Task =
    Task.builder().id(id).contextId("ctx-1").status(TaskStatus(state)).build()

  /**
   * Dispatcher wrapper that can deterministically pause dispatches so tests can cancel or deliver
   * callbacks while a coroutine resumption is queued.
   */
  private class GatedDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    private val lock = ReentrantLock()
    private val enqueued = lock.newCondition()
    private var paused = false
    private val queued = ArrayDeque<Pair<CoroutineContext, Runnable>>()

    fun pause() {
      lock.withLock { paused = true }
    }

    fun awaitQueued(minCount: Int = 1, timeoutMs: Long = 5_000L): Boolean {
      var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
      lock.withLock {
        while (queued.size < minCount) {
          if (remainingNanos <= 0L) return false
          remainingNanos = enqueued.awaitNanos(remainingNanos)
        }
        return true
      }
    }

    fun resumeAll() {
      val toRun = lock.withLock {
        paused = false
        queued.toList().also { queued.clear() }
      }
      for ((ctx, block) in toRun) {
        delegate.dispatch(ctx, block)
      }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
      val shouldRunNow = lock.withLock {
        if (paused) {
          queued.addLast(context to block)
          enqueued.signalAll()
          false
        } else {
          true
        }
      }
      if (shouldRunNow) {
        delegate.dispatch(context, block)
      }
    }
  }

  private data class CapturedWarning(val message: String, val thrown: Throwable?)

  private fun captureAgentWarnings(
    onRecord: ((CapturedWarning) -> Unit)? = null,
    block: (List<CapturedWarning>) -> Unit,
  ) {
    val julLogger = JulLogger.getLogger(A2AAgentImpl::class.java.name)
    val records = Collections.synchronizedList(mutableListOf<CapturedWarning>())
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord) {
          if (record.level.intValue() >= java.util.logging.Level.WARNING.intValue()) {
            val captured = CapturedWarning(record.message ?: "", record.thrown)
            records.add(captured)
            onRecord?.invoke(captured)
          }
        }

        override fun flush() {}

        override fun close() {}
      }
    julLogger.addHandler(handler)
    try {
      block(records)
    } finally {
      julLogger.removeHandler(handler)
    }
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_offloadedFromCallerThread() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val sendThread = AtomicReference<String>()
    val sendEntered = CompletableDeferred<Unit>()
    val allowSendToReturn = CountDownLatch(1)
    val closeCalled = CountDownLatch(1)

    doAnswer { invocation ->
        sendThread.set(Thread.currentThread().name)
        sendEntered.complete(Unit)
        assertTrue(allowSendToReturn.await(5, TimeUnit.SECONDS))
        val consumers = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)
        consumers[0].accept(MessageEvent(agentMessage("done")), card)
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closeCalled.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "simulated-main-thread") }
    val mainDispatcher = mainExecutor.asCoroutineDispatcher()
    try {
      runBlocking(mainDispatcher) {
        val heartbeatRanWhileBlocked = CompletableDeferred<Boolean>()
        val eventsRef = AtomicReference<List<Event>>()
        val collectJob =
          launch(start = CoroutineStart.UNDISPATCHED) {
            eventsRef.set(agent.runAsync(testContext()).toList())
          }
        // Runs on simulated-main-thread while sendMessage() is blocked on Dispatchers.IO.
        val heartbeatJob = launch {
          sendEntered.await()
          heartbeatRanWhileBlocked.complete(!collectJob.isCompleted)
          allowSendToReturn.countDown()
        }
        collectJob.join()
        heartbeatJob.join()

        assertTrue(heartbeatRanWhileBlocked.await())
        assertEquals(1, eventsRef.get().size)
        val observedThread = assertNotNull(sendThread.get())
        assertFalse(
          observedThread.startsWith("simulated-main-thread"),
          "Blocking a2aClient.sendMessage() ran on caller thread: $observedThread",
        )
        assertEquals(0L, closeCalled.count, "a2aClient.close() must complete before flow returns")
      }
    } finally {
      mainDispatcher.close()
      mainExecutor.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_happyPath_doesNotInterruptSendAndClosesClientStrictlyAfterReturn() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val lifecycle = Collections.synchronizedList(mutableListOf<String>())
    val wasInterruptedAfterDeliver = AtomicBoolean(false)
    val closeDone = CountDownLatch(1)

    doAnswer { invocation ->
        val consumers = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)
        // Deliver event BEFORE sendMessage returns (exact A2A SDK blocking behavior).
        consumers[0].accept(MessageEvent(agentMessage("done")), card)
        // Simulate brief SDK unwind work after handler.accept() returns.
        try {
          Thread.sleep(60)
        } catch (_: InterruptedException) {
          wasInterruptedAfterDeliver.set(true)
          Thread.currentThread().interrupt()
        }
        lifecycle.add("sendMessage-exit")
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        lifecycle.add("client-close")
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    val events = runBlocking { agent.runAsync(testContext()).toList() }
    assertEquals(1, events.size)
    assertEquals(0L, closeDone.count, "a2aClient.close() must complete before flow returns")
    assertFalse(
      wasInterruptedAfterDeliver.get(),
      "Normal blocking completion must not interrupt sendMessage() while it is returning",
    )
    assertEquals(listOf("sendMessage-exit", "client-close"), lifecycle)
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_cancelledFlow_interruptsSendAndClosesClientStrictlyAfterExit() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val enteredSend = CountDownLatch(1)
    val wasInterrupted = AtomicBoolean(false)
    val lifecycle = Collections.synchronizedList(mutableListOf<String>())
    val closeDone = CountDownLatch(1)

    doAnswer { _ ->
        enteredSend.countDown()
        try {
          Thread.sleep(10_000L)
        } catch (e: InterruptedException) {
          wasInterrupted.set(true)
          // Clear interrupt briefly and record exit before close() runs.
          Thread.interrupted()
          lifecycle.add("sendMessage-exit")
          Thread.currentThread().interrupt()
          throw e
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        lifecycle.add("client-close")
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "simulated-main-thread") }
    val mainDispatcher = mainExecutor.asCoroutineDispatcher()
    try {
      runBlocking {
        val job = launch(mainDispatcher) { agent.runAsync(testContext()).toList() }
        assertTrue(enteredSend.await(5, TimeUnit.SECONDS), "sendMessage never started")
        job.cancelAndJoin()
      }
      assertTrue(wasInterrupted.get(), "Expected blocking sendMessage to be interrupted on cancel")
      assertEquals(0L, closeDone.count, "a2aClient.close() must complete before flow returns")
      assertEquals(listOf("sendMessage-exit", "client-close"), lifecycle)
    } finally {
      mainDispatcher.close()
      mainExecutor.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_wrappedInterruptOnCancel_interruptsAndClosesBeforeReturn() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val enteredSend = CountDownLatch(1)
    val enteredInterruptCatch = AtomicBoolean(false)
    val closeDone = CountDownLatch(1)

    doAnswer { _ ->
        enteredSend.countDown()
        try {
          Thread.sleep(10_000L)
        } catch (e: InterruptedException) {
          enteredInterruptCatch.set(true)
          // Matches real JSONRPCTransport.sendMessage(): catches InterruptedException and wraps it
          // in A2AClientException without restoring interrupt status.
          throw A2AClientException("Request interrupted", e)
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    runBlocking {
      val job = launch(Dispatchers.Default) { agent.runAsync(testContext()).collect {} }
      assertTrue(enteredSend.await(5, TimeUnit.SECONDS), "sendMessage never started")
      job.cancelAndJoin()
    }

    assertTrue(
      enteredInterruptCatch.get(),
      "Expected sendMessage() to be interrupted and wrap InterruptedException " +
        "in A2AClientException",
    )
    assertEquals(0L, closeDone.count, "a2aClient.close() must complete before flow returns")
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_spuriousInterruptedExceptionWhileActive_reportsErrorEvent() {
    val card = testAgentCard()
    val mockClient: Client = mock()

    doAnswer { _ -> throw InterruptedException("transport thread interrupted externally") }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    val events = runBlocking { agent.runAsync(testContext()).toList() }
    assertEquals(1, events.size)
    assertEquals("A2A request failed (InterruptedException)", events.single().errorMessage)
  }

  @Test(timeout = 30_000L)
  fun streamingSendMessage_keepsClientOpenUntilStreamCompletesAndRunsOffCallerThread() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val sendThread = AtomicReference<String>()
    val clientClosedBeforeStreamEnd = AtomicBoolean(false)
    val closeDone = CountDownLatch(1)
    val streamExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "sse-producer") }

    doAnswer { invocation ->
        sendThread.set(Thread.currentThread().name)
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        val errorConsumer = invocation.getArgument<Consumer<Throwable?>>(2)
        // Like real SSE transport: sendMessage() returns immediately and events arrive later,
        // ending with errorConsumer.accept(null) on stream completion.
        streamExecutor.execute {
          Thread.sleep(40)
          if (closeDone.count == 0L) {
            clientClosedBeforeStreamEnd.set(true)
          }
          consumer.accept(MessageEvent(agentMessage("streamed-reply")), card)
          errorConsumer.accept(null)
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = true,
      )

    val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "simulated-main-thread") }
    val mainDispatcher = mainExecutor.asCoroutineDispatcher()
    try {
      val events =
        runBlocking(mainDispatcher) { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
      assertEquals(1, events.size)
      assertEquals("streamed-reply", events.single().content?.parts?.single()?.text)
      assertFalse(clientClosedBeforeStreamEnd.get(), "Client must stay open until stream finishes")
      assertEquals(0L, closeDone.count, "a2aClient.close() must complete before flow returns")
      val observedThread = assertNotNull(sendThread.get())
      assertFalse(observedThread.startsWith("simulated-main-thread"))
    } finally {
      mainDispatcher.close()
      mainExecutor.shutdownNow()
      streamExecutor.shutdownNow()
    }
  }

  private fun stubBlockingAgent(
    onClose: () -> Unit = {},
    onSend: (BiConsumer<ClientEvent, AgentCard>, AgentCard) -> Unit,
  ): A2AAgentImpl {
    val card = testAgentCard()
    val mockClient: Client = mock()
    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        onSend(consumer, card)
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        onClose()
        null
      }
      .whenever(mockClient)
      .close()
    return A2AAgentImpl(
      name = "remote-agent",
      clientProvider = { mockClient },
      agentCard = card,
      transportSupportsStreaming = false,
    )
  }

  @Test(timeout = 30_000L)
  fun slowClientClose_completesBeforeFlowReturns() {
    val closed = AtomicBoolean(false)
    val agent =
      stubBlockingAgent(
        onClose = {
          Thread.sleep(50)
          closed.set(true)
        }
      ) { consumer, card ->
        consumer.accept(MessageEvent(agentMessage("done")), card)
      }

    val events = runBlocking { agent.runAsync(testContext()).toList() }
    assertEquals(1, events.size)
    assertTrue(closed.get(), "a2aClient.close() must complete before runAsync().toList() returns")
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_completedTaskWithPostDeliveryUnwind_doesNotInterruptSend() {
    val interrupted = AtomicBoolean(false)
    val lifecycle = Collections.synchronizedList(mutableListOf<String>())
    val completedTask =
      Task.builder()
        .id("task-1")
        .contextId("ctx-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .build()
    val agent =
      stubBlockingAgent(onClose = { lifecycle.add("client-close") }) { consumer, card ->
        consumer.accept(TaskEvent(completedTask), card)
        try {
          Thread.sleep(60)
        } catch (_: InterruptedException) {
          interrupted.set(true)
          Thread.currentThread().interrupt()
        }
        lifecycle.add("sendMessage-exit")
      }

    val events = runBlocking { agent.runAsync(testContext()).toList() }
    assertEquals(1, events.size)
    assertFalse(
      interrupted.get(),
      "Completed blocking task must not interrupt sendMessage() while it unwinds",
    )
    assertEquals(listOf("sendMessage-exit", "client-close"), lifecycle)
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_genuineCancellationWrappingInterruptedException_rethrownVerbatim() {
    val closed = AtomicBoolean(false)
    val agent =
      stubBlockingAgent(onClose = { closed.set(true) }) { _, _ ->
        throw CancellationException("genuine cancel").apply {
          initCause(InterruptedException("underlying interrupt"))
        }
      }

    val thrown =
      assertFailsWith<CancellationException> {
        runBlocking { agent.runAsync(testContext()).toList() }
      }
    assertEquals("genuine cancel", thrown.message)
    assertTrue(closed.get(), "a2aClient.close() must still run on CancellationException")
  }

  @Test(timeout = 30_000L)
  fun collectorException_propagatesWithoutErrorEventAndClosesClient() {
    val closed = AtomicBoolean(false)
    val emitted = Collections.synchronizedList(mutableListOf<Event>())
    val agent =
      stubBlockingAgent(onClose = { closed.set(true) }) { consumer, card ->
        consumer.accept(MessageEvent(agentMessage("first")), card)
      }

    val thrown =
      assertFailsWith<IllegalStateException> {
        runBlocking {
          agent.runAsync(testContext()).collect { event ->
            emitted.add(event)
            throw IllegalStateException("collector boom")
          }
        }
      }
    assertEquals("collector boom", thrown.message)
    assertEquals(1, emitted.size)
    assertTrue(closed.get(), "a2aClient.close() must complete before collector exception rethrows")
  }

  @Test(timeout = 30_000L)
  fun abandonedTask_stalledCancelTask_boundedByTimeoutAndClosesClient() {
    for ((caseName, wrapInClientException) in
      listOf("wrapped-A2AClientException" to true, "raw-InterruptedException" to false)) {
      val card = testAgentCard()
      val mockClient: Client = mock()
      val cancelInterrupted = AtomicBoolean(false)
      val closeDone = CountDownLatch(1)
      val taskId = "task-stalled-$caseName"
      val workingTask = taskWithState(taskId, TaskState.TASK_STATE_WORKING)

      doAnswer { invocation ->
          val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
          consumer.accept(TaskEvent(workingTask), card)
          null
        }
        .whenever(mockClient)
        .sendMessage(
          any<Message>(),
          any<List<BiConsumer<ClientEvent, AgentCard>>>(),
          any<Consumer<Throwable>>(),
          isNull(),
        )
      doAnswer { _ ->
          try {
            Thread.sleep(10_000L)
          } catch (e: InterruptedException) {
            cancelInterrupted.set(true)
            Thread.currentThread().interrupt()
            if (wrapInClientException) {
              throw A2AClientException("Cancel interrupted", e)
            }
            throw e
          }
          null
        }
        .whenever(mockClient)
        .cancelTask(any<CancelTaskParams>())
      doAnswer {
          closeDone.countDown()
          null
        }
        .whenever(mockClient)
        .close()

      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = false,
          cancelTaskTimeout = 100.milliseconds,
        )

      captureAgentWarnings { warnings ->
        runBlocking { agent.runAsync(testContext()).toList() }
        assertTrue(
          closeDone.await(5, TimeUnit.SECONDS),
          "[$caseName] Stalled cancelTask must be bounded so a2aClient.close() runs promptly",
        )
        assertTrue(
          cancelInterrupted.get(),
          "[$caseName] Expected stalled cancelTask to be interrupted on timeout",
        )
        val snapshot = synchronized(warnings) { warnings.toList() }
        assertTrue(
          snapshot.any { it.message.contains("Timed out after 100ms cancelling task $taskId") },
          "[$caseName] Expected timeout warning for $taskId, got: $snapshot",
        )
        assertTrue(
          snapshot.none { it.message.contains("Failed to cancel task $taskId") },
          "[$caseName] Timeout must not be misreported as a generic cancel failure: $snapshot",
        )
      }
    }
  }

  @Test(timeout = 30_000L)
  fun cancelAndCloseWarnings_redactRawExceptionMessages() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val closeDone = CountDownLatch(1)
    val closeWarningLogged = CountDownLatch(1)
    val workingTask = taskWithState("task-redact", TaskState.TASK_STATE_WORKING)

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        consumer.accept(TaskEvent(workingTask), card)
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer { _ -> throw A2AClientException("secret-cancel-token-123") }
      .whenever(mockClient)
      .cancelTask(any<CancelTaskParams>())
    doAnswer {
        closeDone.countDown()
        throw RuntimeException("secret-close-url-456")
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    captureAgentWarnings(
      onRecord = { captured ->
        if (captured.message.contains("Failed to close A2A client")) {
          closeWarningLogged.countDown()
        }
      }
    ) { warnings ->
      runBlocking { agent.runAsync(testContext()).toList() }
      assertTrue(closeDone.await(5, TimeUnit.SECONDS))
      assertTrue(
        closeWarningLogged.await(5, TimeUnit.SECONDS),
        "Close warning was never published to JUL",
      )
      val snapshot = synchronized(warnings) { warnings.toList() }
      val cancelRecord = snapshot.firstOrNull {
        it.message.contains("Failed to cancel task task-redact (A2AClientException)")
      }
      val closeRecord = snapshot.firstOrNull {
        it.message.contains("Failed to close A2A client (RuntimeException)")
      }
      assertNotNull(cancelRecord, "Expected redacted cancel warning, got: $snapshot")
      assertNotNull(closeRecord, "Expected redacted close warning, got: $snapshot")
      assertEquals(
        null,
        cancelRecord.thrown,
        "Cancel warning must not attach raw Throwable (leaks message/stack): " +
          "${cancelRecord.thrown}",
      )
      assertEquals(
        null,
        closeRecord.thrown,
        "Close warning must not attach raw Throwable (leaks message/stack): ${closeRecord.thrown}",
      )
      assertTrue(
        snapshot.none {
          it.message.contains("secret-cancel-token-123") ||
            it.message.contains("secret-close-url-456")
        },
        "Raw exception messages must be redacted from logs: $snapshot",
      )
    }
  }

  @Test(timeout = 30_000L)
  fun streamingErrorWhileSendBlocked_cancelsSendJobAndEmitsFailureEvent() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val sendInterrupted = AtomicBoolean(false)
    val closed = AtomicBoolean(false)

    doAnswer { invocation ->
        val errorConsumer = invocation.getArgument<Consumer<Throwable>>(2)
        errorConsumer.accept(A2AClientException("stream broke"))
        try {
          Thread.sleep(10_000L)
        } catch (e: InterruptedException) {
          sendInterrupted.set(true)
          Thread.currentThread().interrupt()
          throw A2AClientException("interrupted", e)
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closed.set(true)
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = true,
      )

    val events = runBlocking { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
    assertEquals(1, events.size)
    assertEquals("A2A request failed (A2AClientException)", events.single().errorMessage)
    assertTrue(sendInterrupted.get(), "Error exit must cancel blocked a2a-send job")
    assertTrue(closed.get(), "a2aClient.close() must complete before flow returns")
  }

  @Test(timeout = 30_000L)
  fun streamingTerminalEventWhileSendBlocked_cancelsSendJobPromptly() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val sendInterrupted = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val completedTask =
      Task.builder()
        .id("task-1")
        .contextId("ctx-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .build()

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        consumer.accept(TaskEvent(completedTask), card)
        try {
          Thread.sleep(10_000L)
        } catch (e: InterruptedException) {
          sendInterrupted.set(true)
          Thread.currentThread().interrupt()
          throw e
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closed.set(true)
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = true,
      )

    val events = runBlocking { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
    assertEquals(1, events.size)
    assertTrue(sendInterrupted.get(), "Streaming shouldClose must cancel blocked a2a-send job")
    assertTrue(closed.get(), "a2aClient.close() must complete before flow returns")
  }

  @Test(timeout = 30_000L)
  fun ioDispatcherSameAsCollectorDispatcher_andClientCloseThrows_completesCleanly() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        consumer.accept(MessageEvent(agentMessage("ok")), card)
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer { throw RuntimeException("close boom") }.whenever(mockClient).close()

    val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "shared-single") }
    val dispatcher = exec.asCoroutineDispatcher()
    try {
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = false,
          ioDispatcher = dispatcher,
        )
      val events = runBlocking(dispatcher) { agent.runAsync(testContext()).toList() }
      assertEquals(1, events.size)
      assertEquals("ok", events.single().content?.parts?.single()?.text)
    } finally {
      dispatcher.close()
      exec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun streamingUnspecifiedTaskState_doesNotPrematurelyTerminateStream() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val unspecifiedTask =
      Task.builder()
        .id("task-1")
        .contextId("ctx-1")
        .status(TaskStatus(TaskState.TASK_STATE_UNSPECIFIED))
        .build()
    val completedTask =
      Task.builder()
        .id("task-1")
        .contextId("ctx-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .build()

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        consumer.accept(TaskEvent(unspecifiedTask), card)
        consumer.accept(TaskEvent(completedTask), card)
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = true,
      )

    val events = runBlocking { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
    assertEquals(2, events.size)
    assertFalse(events[0].turnComplete)
    assertTrue(events[1].turnComplete)
  }

  @Test(timeout = 30_000L)
  fun blockingUnspecifiedTaskState_reportsUnfinishedTaskAndTriggersRemoteCancel() {
    val card = testAgentCard(streaming = false)
    val mockClient: Client = mock()
    val cancelledTaskId = AtomicReference<String>()
    val cancelDone = CountDownLatch(1)
    val closeDone = CountDownLatch(1)
    val unspecifiedTask = taskWithState("task-unspec-blocking", TaskState.TASK_STATE_UNSPECIFIED)

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        consumer.accept(TaskEvent(unspecifiedTask), card)
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer { invocation ->
        cancelledTaskId.set(invocation.getArgument<CancelTaskParams>(0).id())
        cancelDone.countDown()
        null
      }
      .whenever(mockClient)
      .cancelTask(any<CancelTaskParams>())
    doAnswer {
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    val events = runBlocking { agent.runAsync(testContext(StreamingMode.NONE)).toList() }
    assertEquals(2, events.size)
    assertFalse(events[0].turnComplete)
    assertEquals(
      "A2A response ended before the remote task reached a terminal state",
      events[1].errorMessage,
    )
    assertTrue(
      cancelDone.await(5, TimeUnit.SECONDS),
      "Unfinished UNSPECIFIED task must be cancelled",
    )
    assertEquals("task-unspec-blocking", cancelledTaskId.get())
    assertTrue(closeDone.await(5, TimeUnit.SECONDS), "Client must close after detached cancel")
  }

  @Test(timeout = 30_000L)
  fun syncRelease_lateWorkingBeforeIoHop_handsOffToDetachedCancelAndSingleClose() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val consumerRef = AtomicReference<BiConsumer<ClientEvent, AgentCard>>()
    val sendStarted = CountDownLatch(1)
    val lifecycle = Collections.synchronizedList(mutableListOf<String>())
    val closeCount = AtomicInteger(0)
    val cancelDone = CountDownLatch(1)
    val closeDone = CountDownLatch(1)

    doAnswer { invocation ->
        consumerRef.set(invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0])
        sendStarted.countDown()
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer { invocation ->
        lifecycle.add("cancel:${invocation.getArgument<CancelTaskParams>(0).id()}")
        cancelDone.countDown()
        null
      }
      .whenever(mockClient)
      .cancelTask(any<CancelTaskParams>())
    doAnswer {
        lifecycle.add("close")
        closeCount.incrementAndGet()
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "gated-sync-release-io") }
    val baseIoDispatcher = ioExec.asCoroutineDispatcher()
    val gatedIo = GatedDispatcher(baseIoDispatcher)
    try {
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = true,
          ioDispatcher = gatedIo,
        )

      runBlocking {
        val collectJob =
          launch(Dispatchers.Default) { agent.runAsync(testContext(StreamingMode.SSE)).collect {} }
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS), "sendMessage never started")
        // Ensure sendJob has exited runInterruptible(gatedIo) before gating ioDispatcher.
        ioExec.submit {}.get(5, TimeUnit.SECONDS)

        // Gate ioDispatcher while taskOutcome is still Empty, then cancel so release() takes the
        // synchronous close branch and queues the withContext(ioDispatcher) hop.
        gatedIo.pause()
        collectJob.cancel()
        assertTrue(
          gatedIo.awaitQueued(minCount = 1),
          "Synchronous release ioDispatcher hop was not queued",
        )

        // Inject first WORKING callback before the sync ioDispatcher hop claims Released.
        consumerRef
          .get()
          .accept(TaskEvent(taskWithState("task-late-sync", TaskState.TASK_STATE_WORKING)), card)
        gatedIo.resumeAll()
        collectJob.join()
      }

      assertTrue(
        cancelDone.await(5, TimeUnit.SECONDS),
        "Late WORKING callback during sync release must hand off to detached cancelTask",
      )
      assertTrue(closeDone.await(5, TimeUnit.SECONDS), "Client must close after detached cancel")
      assertEquals(1, closeCount.get(), "Client must be closed exactly once")
      assertEquals(listOf("cancel:task-late-sync", "close"), lifecycle)
    } finally {
      baseIoDispatcher.close()
      ioExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun cancellationDuringSuspendedReaderHandoff_workingCancelsAndCompletedSkipsCancel() {
    val collectorExec = Executors.newSingleThreadExecutor { r -> Thread(r, "handoff-collector") }
    val baseCollectorDispatcher = collectorExec.asCoroutineDispatcher()
    try {
      // Case 1: WORKING delivered directly to suspended BufferedChannelIterator, then cancelled
      // before consumer resumes -> remote cancelTask MUST run.
      run {
        val card = testAgentCard(streaming = true)
        val mockClient: Client = mock()
        val consumerRef = AtomicReference<BiConsumer<ClientEvent, AgentCard>>()
        val sendStarted = CountDownLatch(1)
        val cancelledTaskId = AtomicReference<String>()
        val cancelDone = CountDownLatch(1)
        val closeDone = CountDownLatch(1)
        val gatedCollector = GatedDispatcher(baseCollectorDispatcher)

        doAnswer { invocation ->
            consumerRef.set(invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0])
            sendStarted.countDown()
            null
          }
          .whenever(mockClient)
          .sendMessage(
            any<Message>(),
            any<List<BiConsumer<ClientEvent, AgentCard>>>(),
            any<Consumer<Throwable>>(),
            isNull(),
          )
        doAnswer { invocation ->
            cancelledTaskId.set(invocation.getArgument<CancelTaskParams>(0).id())
            cancelDone.countDown()
            null
          }
          .whenever(mockClient)
          .cancelTask(any<CancelTaskParams>())
        doAnswer {
            closeDone.countDown()
            null
          }
          .whenever(mockClient)
          .close()

        val agent =
          A2AAgentImpl(
            name = "remote-agent",
            clientProvider = { mockClient },
            agentCard = card,
            transportSupportsStreaming = true,
          )
        val emitted = Collections.synchronizedList(mutableListOf<Event>())
        val scope = CoroutineScope(Job() + gatedCollector)
        val collectJob = scope.launch {
          agent.runAsync(testContext(StreamingMode.SSE)).collect { emitted.add(it) }
        }
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS), "sendMessage never started")
        // Drain collectorExec so the consumer coroutine is suspended in
        // responses.iterator().hasNext().
        collectorExec.submit {}.get(5, TimeUnit.SECONDS)

        gatedCollector.pause()
        consumerRef
          .get()
          .accept(
            TaskEvent(taskWithState("task-handoff-working", TaskState.TASK_STATE_WORKING)),
            card,
          )
        assertTrue(
          gatedCollector.awaitQueued(minCount = 1),
          "Consumer resumption was not queued on suspended-reader handoff",
        )
        collectJob.cancel()
        gatedCollector.resumeAll()
        runBlocking { collectJob.join() }

        assertTrue(emitted.isEmpty(), "Consumer loop body should not have executed: $emitted")
        assertTrue(
          cancelDone.await(5, TimeUnit.SECONDS),
          "Working task handed off to cancelled suspended reader must be cancelled remotely",
        )
        assertEquals("task-handoff-working", cancelledTaskId.get())
        assertTrue(closeDone.await(5, TimeUnit.SECONDS), "Client must close after detached cancel")
      }

      // Case 2: WORKING already observed, then COMPLETED delivered directly to suspended
      // BufferedChannelIterator, then cancelled before consumer resumes -> cancelTask MUST NOT run.
      run {
        val card = testAgentCard(streaming = true)
        val mockClient: Client = mock()
        val consumerRef = AtomicReference<BiConsumer<ClientEvent, AgentCard>>()
        val sendStarted = CountDownLatch(1)
        val workingEmitted = CountDownLatch(1)
        val cancelCalled = AtomicBoolean(false)
        val closeDone = CountDownLatch(1)
        val gatedCollector = GatedDispatcher(baseCollectorDispatcher)

        doAnswer { invocation ->
            consumerRef.set(invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0])
            sendStarted.countDown()
            null
          }
          .whenever(mockClient)
          .sendMessage(
            any<Message>(),
            any<List<BiConsumer<ClientEvent, AgentCard>>>(),
            any<Consumer<Throwable>>(),
            isNull(),
          )
        doAnswer { _ ->
            cancelCalled.set(true)
            null
          }
          .whenever(mockClient)
          .cancelTask(any<CancelTaskParams>())
        doAnswer {
            closeDone.countDown()
            null
          }
          .whenever(mockClient)
          .close()

        val agent =
          A2AAgentImpl(
            name = "remote-agent",
            clientProvider = { mockClient },
            agentCard = card,
            transportSupportsStreaming = true,
          )
        val scope = CoroutineScope(Job() + gatedCollector)
        val collectJob = scope.launch {
          agent.runAsync(testContext(StreamingMode.SSE)).collect { workingEmitted.countDown() }
        }
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS))
        collectorExec.submit {}.get(5, TimeUnit.SECONDS)

        consumerRef
          .get()
          .accept(
            TaskEvent(taskWithState("task-handoff-completed", TaskState.TASK_STATE_WORKING)),
            card,
          )
        assertTrue(workingEmitted.await(5, TimeUnit.SECONDS), "Working event was not emitted")
        collectorExec.submit {}.get(5, TimeUnit.SECONDS)

        gatedCollector.pause()
        consumerRef
          .get()
          .accept(
            TaskEvent(taskWithState("task-handoff-completed", TaskState.TASK_STATE_COMPLETED)),
            card,
          )
        assertTrue(
          gatedCollector.awaitQueued(minCount = 1),
          "Consumer resumption for COMPLETED was not queued",
        )
        collectJob.cancel()
        gatedCollector.resumeAll()
        runBlocking { collectJob.join() }

        assertTrue(closeDone.await(5, TimeUnit.SECONDS), "Client must close cleanly")
        assertFalse(
          cancelCalled.get(),
          "Task that reached COMPLETED during suspended-reader handoff must not be cancelled",
        )
      }
    } finally {
      baseCollectorDispatcher.close()
      collectorExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun abandonedWorkingTask_lateInputRequiredBeforeDetachedCancel_skipsRemoteCancel() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val consumerRef = AtomicReference<BiConsumer<ClientEvent, AgentCard>>()
    val sendStarted = CountDownLatch(1)
    val workingEmitted = CountDownLatch(1)
    val cancelCalled = AtomicBoolean(false)
    val closeDone = CountDownLatch(1)

    doAnswer { invocation ->
        consumerRef.set(invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0])
        sendStarted.countDown()
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer { _ ->
        cancelCalled.set(true)
        null
      }
      .whenever(mockClient)
      .cancelTask(any<CancelTaskParams>())
    doAnswer {
        closeDone.countDown()
        null
      }
      .whenever(mockClient)
      .close()

    val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "gated-io") }
    val baseIoDispatcher = ioExec.asCoroutineDispatcher()
    val gatedIo = GatedDispatcher(baseIoDispatcher)
    try {
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = true,
          ioDispatcher = gatedIo,
        )

      runBlocking {
        val collectJob =
          launch(Dispatchers.Default) {
            agent.runAsync(testContext(StreamingMode.SSE)).collect { workingEmitted.countDown() }
          }
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS))
        consumerRef
          .get()
          .accept(TaskEvent(taskWithState("task-paused", TaskState.TASK_STATE_WORKING)), card)
        assertTrue(workingEmitted.await(5, TimeUnit.SECONDS))

        // Pause ioDispatcher so detached cleanup is queued before claiming TaskOutcome.Released.
        gatedIo.pause()
        collectJob.cancelAndJoin()
        assertTrue(gatedIo.awaitQueued(minCount = 1), "Detached cleanup was not queued")

        // Deliver late INPUT_REQUIRED before detached cleanup claims cancellation.
        consumerRef
          .get()
          .accept(
            TaskEvent(taskWithState("task-paused", TaskState.TASK_STATE_INPUT_REQUIRED)),
            card,
          )
        gatedIo.resumeAll()
      }

      assertTrue(closeDone.await(5, TimeUnit.SECONDS), "Detached cleanup must close client")
      assertFalse(
        cancelCalled.get(),
        "Task that transitioned to INPUT_REQUIRED before detached claim must not be cancelled",
      )
    } finally {
      baseIoDispatcher.close()
      ioExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun stickyTerminal_trailingWorkingSameDistinctOrInterleavedTaskIgnored() {
    val sequences =
      listOf(
        "same-id" to
          listOf(
            taskWithState("task-same", TaskState.TASK_STATE_COMPLETED),
            taskWithState("task-same", TaskState.TASK_STATE_WORKING),
          ),
        "distinct-id" to
          listOf(
            taskWithState("task-1", TaskState.TASK_STATE_COMPLETED),
            taskWithState("task-2", TaskState.TASK_STATE_WORKING),
          ),
        "interleaved-after-input-required" to
          listOf(
            taskWithState("task-a", TaskState.TASK_STATE_INPUT_REQUIRED),
            taskWithState("task-b", TaskState.TASK_STATE_WORKING),
            taskWithState("task-a", TaskState.TASK_STATE_WORKING),
          ),
      )

    for ((label, tasks) in sequences) {
      val card = testAgentCard(streaming = true)
      val mockClient: Client = mock()
      val cancelCalled = AtomicBoolean(false)
      val closeDone = CountDownLatch(1)

      doAnswer { invocation ->
          val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
          for (task in tasks) {
            consumer.accept(TaskEvent(task), card)
          }
          null
        }
        .whenever(mockClient)
        .sendMessage(
          any<Message>(),
          any<List<BiConsumer<ClientEvent, AgentCard>>>(),
          any<Consumer<Throwable>>(),
          isNull(),
        )
      doAnswer { _ ->
          cancelCalled.set(true)
          null
        }
        .whenever(mockClient)
        .cancelTask(any<CancelTaskParams>())
      doAnswer {
          closeDone.countDown()
          null
        }
        .whenever(mockClient)
        .close()

      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = true,
        )
      val events = runBlocking { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
      assertEquals(1, events.size, "[$label] expected single terminal/paused event")
      assertEquals(0L, closeDone.count, "[$label] client must close synchronously before return")
      assertFalse(
        cancelCalled.get(),
        "[$label] trailing callbacks after a terminal/paused task must be ignored",
      )
    }
  }

  @Test(timeout = 30_000L)
  fun streamingCleanEofWhileSendBlocked_cancelsSendJobAndClosesClientBeforeReturn() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val sendInterrupted = AtomicBoolean(false)
    val closed = AtomicBoolean(false)

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        val errorConsumer = invocation.getArgument<Consumer<Throwable?>>(2)
        consumer.accept(MessageEvent(agentMessage("eof-reply")), card)
        errorConsumer.accept(null)
        try {
          Thread.sleep(10_000L)
        } catch (e: InterruptedException) {
          sendInterrupted.set(true)
          Thread.currentThread().interrupt()
          throw A2AClientException("interrupted on clean EOF", e)
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        Thread.sleep(30)
        closed.set(true)
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = true,
      )

    val events = runBlocking { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
    assertEquals(1, events.size)
    assertEquals("eof-reply", events.single().content?.parts?.single()?.text)
    assertTrue(sendInterrupted.get(), "Clean EOF must cancel blocked streaming sendJob promptly")
    assertTrue(closed.get(), "a2aClient.close() must complete before flow returns")
  }

  @Test(timeout = 30_000L)
  fun sharedSingleThreadDispatcher_streamingEndAndExternalCancel_neverDeadlocks() {
    val sharedExec = Executors.newSingleThreadExecutor { r -> Thread(r, "shared-single-stream") }
    val sharedDispatcher = sharedExec.asCoroutineDispatcher()
    try {
      // 1. Streaming clean EOF while sendMessage blocks on the shared single thread.
      run {
        val card = testAgentCard(streaming = true)
        val mockClient: Client = mock()
        val interrupted = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        doAnswer { invocation ->
            val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
            val errorConsumer = invocation.getArgument<Consumer<Throwable?>>(2)
            consumer.accept(MessageEvent(agentMessage("shared-eof")), card)
            errorConsumer.accept(null)
            try {
              CountDownLatch(1).await()
            } catch (e: InterruptedException) {
              interrupted.set(true)
              Thread.currentThread().interrupt()
              throw A2AClientException("eof-interrupted", e)
            }
            null
          }
          .whenever(mockClient)
          .sendMessage(
            any<Message>(),
            any<List<BiConsumer<ClientEvent, AgentCard>>>(),
            any<Consumer<Throwable>>(),
            isNull(),
          )
        doAnswer {
            closed.set(true)
            null
          }
          .whenever(mockClient)
          .close()

        val agent =
          A2AAgentImpl(
            name = "remote-agent",
            clientProvider = { mockClient },
            agentCard = card,
            transportSupportsStreaming = true,
            ioDispatcher = sharedDispatcher,
          )
        val events =
          runBlocking(sharedDispatcher) { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
        assertEquals(1, events.size)
        assertEquals("shared-eof", events.single().content?.parts?.single()?.text)
        assertTrue(interrupted.get())
        assertTrue(closed.get())
      }

      // 2. Streaming error while sendMessage blocks on the shared single thread.
      run {
        val card = testAgentCard(streaming = true)
        val mockClient: Client = mock()
        val interrupted = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        doAnswer { invocation ->
            val errorConsumer = invocation.getArgument<Consumer<Throwable>>(2)
            errorConsumer.accept(A2AClientException("shared-err"))
            try {
              CountDownLatch(1).await()
            } catch (e: InterruptedException) {
              interrupted.set(true)
              Thread.currentThread().interrupt()
              throw A2AClientException("err-interrupted", e)
            }
            null
          }
          .whenever(mockClient)
          .sendMessage(
            any<Message>(),
            any<List<BiConsumer<ClientEvent, AgentCard>>>(),
            any<Consumer<Throwable>>(),
            isNull(),
          )
        doAnswer {
            closed.set(true)
            null
          }
          .whenever(mockClient)
          .close()

        val agent =
          A2AAgentImpl(
            name = "remote-agent",
            clientProvider = { mockClient },
            agentCard = card,
            transportSupportsStreaming = true,
            ioDispatcher = sharedDispatcher,
          )
        val events =
          runBlocking(sharedDispatcher) { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
        assertEquals(1, events.size)
        assertEquals("A2A request failed (A2AClientException)", events.single().errorMessage)
        assertTrue(interrupted.get())
        assertTrue(closed.get())
      }

      // 3. Streaming terminal task while sendMessage blocks on the shared single thread.
      run {
        val card = testAgentCard(streaming = true)
        val mockClient: Client = mock()
        val interrupted = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        doAnswer { invocation ->
            val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
            consumer.accept(
              TaskEvent(taskWithState("task-shared-done", TaskState.TASK_STATE_COMPLETED)),
              card,
            )
            try {
              CountDownLatch(1).await()
            } catch (e: InterruptedException) {
              interrupted.set(true)
              Thread.currentThread().interrupt()
              throw e
            }
            null
          }
          .whenever(mockClient)
          .sendMessage(
            any<Message>(),
            any<List<BiConsumer<ClientEvent, AgentCard>>>(),
            any<Consumer<Throwable>>(),
            isNull(),
          )
        doAnswer {
            closed.set(true)
            null
          }
          .whenever(mockClient)
          .close()

        val agent =
          A2AAgentImpl(
            name = "remote-agent",
            clientProvider = { mockClient },
            agentCard = card,
            transportSupportsStreaming = true,
            ioDispatcher = sharedDispatcher,
          )
        val events =
          runBlocking(sharedDispatcher) { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
        assertEquals(1, events.size)
        assertTrue(events.single().turnComplete)
        assertTrue(interrupted.get())
        assertTrue(closed.get())
      }

      // 4. External cross-thread cancellation while sendMessage blocks on the shared single thread.
      run {
        val card = testAgentCard(streaming = true)
        val mockClient: Client = mock()
        val enteredSend = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        doAnswer { _ ->
            enteredSend.countDown()
            try {
              CountDownLatch(1).await()
            } catch (e: InterruptedException) {
              interrupted.set(true)
              Thread.currentThread().interrupt()
              throw e
            }
            null
          }
          .whenever(mockClient)
          .sendMessage(
            any<Message>(),
            any<List<BiConsumer<ClientEvent, AgentCard>>>(),
            any<Consumer<Throwable>>(),
            isNull(),
          )
        doAnswer {
            closed.set(true)
            null
          }
          .whenever(mockClient)
          .close()

        val agent =
          A2AAgentImpl(
            name = "remote-agent",
            clientProvider = { mockClient },
            agentCard = card,
            transportSupportsStreaming = true,
            ioDispatcher = sharedDispatcher,
          )
        val scope = CoroutineScope(Job() + sharedDispatcher)
        val collectJob = scope.launch { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
        assertTrue(enteredSend.await(5, TimeUnit.SECONDS), "sendMessage never started")
        // Cancel from the JUnit test thread, off sharedDispatcher.
        collectJob.cancel()
        runBlocking { collectJob.join() }
        assertTrue(interrupted.get(), "External cancel must interrupt blocked sendMessage")
        assertTrue(closed.get(), "Client must close after external cancel")
      }
    } finally {
      sharedDispatcher.close()
      sharedExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_terminalThenGenuineCancellationException_propagatesVerbatim() {
    val completedEmitted = CountDownLatch(1)
    val closed = AtomicBoolean(false)
    val completedTask = taskWithState("task-term-ce", TaskState.TASK_STATE_COMPLETED)
    val agent =
      stubBlockingAgent(onClose = { closed.set(true) }) { consumer, card ->
        consumer.accept(TaskEvent(completedTask), card)
        // Wait until the consumer has observed the terminal task and exited its loop before
        // throwing a genuine SDK CancellationException during sendMessage unwind.
        assertTrue(completedEmitted.await(5, TimeUnit.SECONDS))
        throw CancellationException("sdk-unwind-cancel")
      }

    val thrown =
      assertFailsWith<CancellationException> {
        runBlocking { agent.runAsync(testContext()).collect { completedEmitted.countDown() } }
      }
    assertEquals("sdk-unwind-cancel", thrown.message)
    assertTrue(closed.get(), "a2aClient.close() must still run on unwind CancellationException")
  }

  @Test(timeout = 30_000L)
  fun blockingSendMessage_terminalThenCallbackCancellationException_propagatesVerbatim() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val completedEmitted = CountDownLatch(1)
    val closed = AtomicBoolean(false)
    val completedTask = taskWithState("task-term-cb-ce", TaskState.TASK_STATE_COMPLETED)

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        val errorHandler = invocation.getArgument<Consumer<Throwable>>(2)
        consumer.accept(TaskEvent(completedTask), card)
        // Wait until the consumer has observed the terminal task and exited its loop before the
        // SDK reports a genuine CancellationException through errorHandler and returns normally.
        assertTrue(completedEmitted.await(5, TimeUnit.SECONDS))
        errorHandler.accept(CancellationException("sdk-callback-cancel"))
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closed.set(true)
        null
      }
      .whenever(mockClient)
      .close()

    val agent =
      A2AAgentImpl(
        name = "remote-agent",
        clientProvider = { mockClient },
        agentCard = card,
        transportSupportsStreaming = false,
      )

    val thrown =
      assertFailsWith<CancellationException> {
        runBlocking { agent.runAsync(testContext()).collect { completedEmitted.countDown() } }
      }
    assertEquals("sdk-callback-cancel", thrown.message)
    assertTrue(closed.get(), "a2aClient.close() must still run on callback CancellationException")
  }

  @Test(timeout = 30_000L)
  fun streamingSendMessage_terminalThenCallbackCancellationException_completesNormally() {
    val card = testAgentCard(streaming = true)
    val mockClient: Client = mock()
    val consumerRef = AtomicReference<BiConsumer<ClientEvent, AgentCard>>()
    val errorRef = AtomicReference<Consumer<Throwable>>()
    val sendReturned = CountDownLatch(1)
    val closed = AtomicBoolean(false)
    val completedTask = taskWithState("task-stream-term-cb-ce", TaskState.TASK_STATE_COMPLETED)

    doAnswer { invocation ->
        consumerRef.set(invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0])
        errorRef.set(invocation.getArgument<Consumer<Throwable>>(2))
        sendReturned.countDown()
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closed.set(true)
        null
      }
      .whenever(mockClient)
      .close()

    val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "stream-cb-ce-io") }
    val ioDispatcher = ioExec.asCoroutineDispatcher()
    try {
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = true,
          ioDispatcher = ioDispatcher,
        )

      val events = runBlocking {
        val collectJob =
          async(Dispatchers.Default) { agent.runAsync(testContext(StreamingMode.SSE)).toList() }
        assertTrue(sendReturned.await(5, TimeUnit.SECONDS), "sendMessage never returned")
        // Flush ioExec so sendJob has already completed (isCancelled == false), matching SSE
        // transports and isolating the streamEnded guard in errorHandler.
        ioExec.submit {}.get(5, TimeUnit.SECONDS)

        consumerRef.get().accept(TaskEvent(completedTask), card)
        errorRef.get().accept(CancellationException("deliberate-stream-stop"))
        collectJob.join()
        assertFalse(
          collectJob.isCancelled,
          "Trailing callback CancellationException must not cancel collection",
        )
        collectJob.await()
      }
      assertEquals(1, events.size)
      assertTrue(closed.get())
    } finally {
      ioDispatcher.close()
      ioExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun syncRelease_doesNotStarveBehindBlockedSendOnSaturatedIoDispatcher() {
    val card = testAgentCard(streaming = true)
    val clientA: Client = mock()
    val clientB: Client = mock()
    val streamAOpened = CountDownLatch(1)
    val sendBStarted = CountDownLatch(1)
    val releaseSendB = CountDownLatch(1)
    val sendBExited = AtomicBoolean(false)
    val sendBReleasedCleanly = AtomicBoolean(false)
    val clientAClosed = AtomicBoolean(false)
    val sendCount = AtomicInteger(0)

    doAnswer { _ ->
        streamAOpened.countDown()
        null
      }
      .whenever(clientA)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        clientAClosed.set(true)
        null
      }
      .whenever(clientA)
      .close()

    doAnswer { _ ->
        sendBStarted.countDown()
        try {
          sendBReleasedCleanly.set(releaseSendB.await(10, TimeUnit.SECONDS))
        } finally {
          sendBExited.set(true)
        }
        null
      }
      .whenever(clientB)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )

    val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "saturated-io") }
    val closeExec = Executors.newSingleThreadExecutor { r -> Thread(r, "isolated-close") }
    val ioDispatcher = ioExec.asCoroutineDispatcher()
    val closeDispatcher = closeExec.asCoroutineDispatcher()
    try {
      assertTrue(
        A2AAgentImpl.defaultCloseDispatcherFor(Dispatchers.IO) !== Dispatchers.IO,
        "Default closeDispatcher must be isolated from Dispatchers.IO's default limit",
      )
      assertTrue(
        A2AAgentImpl.defaultCloseDispatcherFor(ioDispatcher) === ioDispatcher,
        "Custom ioDispatcher must be preserved when closeDispatcher is not overridden",
      )
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { if (sendCount.getAndIncrement() == 0) clientA else clientB },
          agentCard = card,
          transportSupportsStreaming = true,
          ioDispatcher = ioDispatcher,
          closeDispatcher = closeDispatcher,
        )

      runBlocking {
        val jobA =
          launch(Dispatchers.Default) { agent.runAsync(testContext(StreamingMode.SSE)).collect {} }
        assertTrue(streamAOpened.await(5, TimeUnit.SECONDS), "Stream A never opened")
        // Ensure A's sendMessage() has exited ioExec before saturating it with B.
        ioExec.submit {}.get(5, TimeUnit.SECONDS)

        val jobB =
          launch(Dispatchers.Default) { agent.runAsync(testContext(StreamingMode.NONE)).collect {} }
        try {
          assertTrue(sendBStarted.await(5, TimeUnit.SECONDS), "Send B never saturated ioExec")
          withTimeout(2.seconds) { jobA.cancelAndJoin() }
          assertFalse(sendBExited.get(), "Send B must still be blocking ioExec")
          assertTrue(clientAClosed.get(), "Client A must close while ioExec is still blocked by B")
          releaseSendB.countDown()
          withTimeout(5.seconds) { jobB.join() }
          assertTrue(sendBReleasedCleanly.get(), "Send B must exit via release latch, not timeout")
        } finally {
          releaseSendB.countDown()
          jobB.cancelAndJoin()
        }
      }
    } finally {
      closeDispatcher.close()
      closeExec.shutdownNow()
      ioDispatcher.close()
      ioExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun uncaughtErrorInSend_notMaskedByCrossDispatcherClose() {
    val card = testAgentCard()
    val mockClient: Client = mock()
    val closeEntered = CountDownLatch(1)
    val allowCloseToReturn = CountDownLatch(1)
    val closed = AtomicBoolean(false)

    doAnswer { _ -> throw FatalTestError("fatal send error", 1) }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        closeEntered.countDown()
        assertTrue(allowCloseToReturn.await(5, TimeUnit.SECONDS))
        closed.set(true)
        null
      }
      .whenever(mockClient)
      .close()

    val collectorExec = Executors.newSingleThreadExecutor { r -> Thread(r, "collector-thread") }
    val collectorDispatcher = collectorExec.asCoroutineDispatcher()
    val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "io-close-thread") }
    val ioDispatcher = ioExec.asCoroutineDispatcher()
    try {
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = false,
          ioDispatcher = ioDispatcher,
        )
      val caught = CompletableDeferred<Throwable>()
      val scope = CoroutineScope(SupervisorJob() + collectorDispatcher)
      val collectJob = scope.launch {
        try {
          agent.runAsync(testContext()).toList()
        } catch (t: Throwable) {
          caught.complete(t)
        }
      }
      assertTrue(closeEntered.await(5, TimeUnit.SECONDS), "close() never entered")
      // Cancel collectorJob externally while close() is parked on ioDispatcher. With
      // withContext(NonCancellable + ioDispatcher), returning to collectorDispatcher would throw a
      // JobCancellationException (attaching it as a suppressed exception on FatalTestError).
      collectJob.cancel()
      allowCloseToReturn.countDown()
      runBlocking { collectJob.join() }

      val thrown = runBlocking { caught.await() }
      assertTrue(thrown is FatalTestError, "Expected FatalTestError, got $thrown")
      assertEquals("fatal send error", thrown.message)
      assertTrue(
        thrown.suppressedExceptions.isEmpty(),
        "Nested NonCancellable close must not attach a spurious CancellationException: " +
          thrown.suppressedExceptions.toList(),
      )
      assertTrue(closed.get(), "a2aClient.close() must still run on uncaught Error")
    } finally {
      collectorDispatcher.close()
      collectorExec.shutdownNow()
      ioDispatcher.close()
      ioExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun secondaryExceptionsInClose_preservePrimaryErrorAndPropagateFatalOverRoutineCancel() {
    // 1. Primary FatalTestError + close() throws CancellationException -> FatalTestError escapes
    // with CancellationException attached as suppressed.
    run {
      val agent =
        stubBlockingAgent(onClose = { throw CancellationException("close cancel") }) { _, _ ->
          throw FatalTestError("primary send boom", 1)
        }
      val thrown =
        assertFailsWith<FatalTestError> { runBlocking { agent.runAsync(testContext()).toList() } }
      assertEquals("primary send boom", thrown.message)
      val suppressed = thrown.suppressedExceptions.singleOrNull()
      assertTrue(
        suppressed is CancellationException && suppressed.message == "close cancel",
        "Expected close CancellationException to be suppressed, got: " +
          thrown.suppressedExceptions.toList(),
      )
    }

    // 2. Routine collector cancellation (.first()) + close() throws fatal FatalTestError ->
    // FatalTestError propagates with CancellationException attached as suppressed.
    run {
      val card = testAgentCard(streaming = true)
      val mockClient: Client = mock()
      doAnswer { invocation ->
          val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
          consumer.accept(MessageEvent(agentMessage("first")), card)
          null
        }
        .whenever(mockClient)
        .sendMessage(
          any<Message>(),
          any<List<BiConsumer<ClientEvent, AgentCard>>>(),
          any<Consumer<Throwable>>(),
          isNull(),
        )
      doAnswer { throw FatalTestError("fatal close boom", 2) }.whenever(mockClient).close()

      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { mockClient },
          agentCard = card,
          transportSupportsStreaming = true,
        )
      val thrown =
        assertFailsWith<FatalTestError> {
          runBlocking { agent.runAsync(testContext(StreamingMode.SSE)).first() }
        }
      assertEquals("fatal close boom", thrown.message)
      val suppressed = thrown.suppressedExceptions.singleOrNull()
      assertTrue(
        suppressed is CancellationException,
        "Expected routine CancellationException to be suppressed on fatal close Error, got: " +
          thrown.suppressedExceptions.toList(),
      )
    }
  }

  @Test(timeout = 30_000L)
  fun cancelTaskTimeout_rejectsNonPositiveAndInfinite() {
    val card = testAgentCard()
    for (invalid in listOf(Duration.ZERO, (-1).milliseconds, Duration.INFINITE)) {
      assertFailsWith<IllegalArgumentException>(
        "Expected cancelTaskTimeout=$invalid to be rejected"
      ) {
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { error("clientProvider should not be invoked") },
          agentCard = card,
          transportSupportsStreaming = false,
          cancelTaskTimeout = invalid,
        )
      }
    }
  }

  @Test(timeout = 30_000L)
  fun detachedCancelAndClose_doesNotStarveBehindBlockedSendOnSaturatedIoDispatcher() {
    val card = testAgentCard(streaming = true)
    val clientA: Client = mock()
    val clientB: Client = mock()
    val streamAOpened = CountDownLatch(1)
    val cancelACalled = CountDownLatch(1)
    val closeACalled = CountDownLatch(1)
    val sendBStarted = CountDownLatch(1)
    val releaseSendB = CountDownLatch(1)
    val sendBExited = AtomicBoolean(false)
    val sendBReleasedCleanly = AtomicBoolean(false)
    val sendCount = AtomicInteger(0)
    val workingTask = taskWithState("task-detached-saturated", TaskState.TASK_STATE_WORKING)

    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        consumer.accept(TaskEvent(workingTask), card)
        streamAOpened.countDown()
        null
      }
      .whenever(clientA)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        cancelACalled.countDown()
        null
      }
      .whenever(clientA)
      .cancelTask(any<CancelTaskParams>())
    doAnswer {
        closeACalled.countDown()
        null
      }
      .whenever(clientA)
      .close()

    doAnswer { _ ->
        sendBStarted.countDown()
        try {
          sendBReleasedCleanly.set(releaseSendB.await(10, TimeUnit.SECONDS))
        } finally {
          sendBExited.set(true)
        }
        null
      }
      .whenever(clientB)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )

    val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "cancel-sat-io") }
    val cancelExec = Executors.newSingleThreadExecutor { r -> Thread(r, "isolated-cancel") }
    val ioDispatcher = ioExec.asCoroutineDispatcher()
    val cancelDispatcher = cancelExec.asCoroutineDispatcher()
    try {
      val defaultCancel = A2AAgentImpl.defaultCancelDispatcherFor(Dispatchers.IO)
      assertTrue(
        defaultCancel !== Dispatchers.IO,
        "Default cancelDispatcher must be isolated from Dispatchers.IO's default limit",
      )
      assertTrue(
        defaultCancel !== A2AAgentImpl.defaultCloseDispatcherFor(Dispatchers.IO),
        "Default cancelDispatcher must be separate from defaultCloseDispatcher",
      )
      assertTrue(
        A2AAgentImpl.defaultCancelDispatcherFor(ioDispatcher) === ioDispatcher,
        "Custom ioDispatcher must be preserved when cancelDispatcher is not overridden",
      )
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = { if (sendCount.getAndIncrement() == 0) clientA else clientB },
          agentCard = card,
          transportSupportsStreaming = true,
          ioDispatcher = ioDispatcher,
          cancelDispatcher = cancelDispatcher,
        )

      runBlocking {
        val jobA =
          launch(Dispatchers.Default) { agent.runAsync(testContext(StreamingMode.SSE)).collect {} }
        assertTrue(streamAOpened.await(5, TimeUnit.SECONDS), "Stream A never opened")
        // Ensure A's sendMessage() has exited ioExec before saturating it with B.
        ioExec.submit {}.get(5, TimeUnit.SECONDS)

        val jobB =
          launch(Dispatchers.Default) { agent.runAsync(testContext(StreamingMode.NONE)).collect {} }
        try {
          assertTrue(sendBStarted.await(5, TimeUnit.SECONDS), "Send B never saturated ioExec")
          withTimeout(2.seconds) { jobA.cancelAndJoin() }
          assertTrue(
            cancelACalled.await(2, TimeUnit.SECONDS),
            "Detached cancelTask() must run while ioExec is blocked by B",
          )
          assertTrue(
            closeACalled.await(2, TimeUnit.SECONDS),
            "Detached close() must run while ioExec is blocked by B",
          )
          assertFalse(sendBExited.get(), "Send B must still be blocking ioExec")
          releaseSendB.countDown()
          withTimeout(5.seconds) { jobB.join() }
          assertTrue(sendBReleasedCleanly.get(), "Send B must exit via release latch, not timeout")
        } finally {
          releaseSendB.countDown()
          jobB.cancelAndJoin()
        }
      }
    } finally {
      cancelDispatcher.close()
      cancelExec.shutdownNow()
      ioDispatcher.close()
      ioExec.shutdownNow()
    }
  }

  @Test(timeout = 30_000L)
  fun cancelledQueuedSend_exitsPromptlyWithoutInvokingSendMessage() {
    val card = testAgentCard(streaming = false)
    val clientA: Client = mock()
    val clientB: Client = mock()
    val sendAStarted = CountDownLatch(1)
    val releaseSendA = CountDownLatch(1)
    val sendAExited = AtomicBoolean(false)
    val sendAReleasedCleanly = AtomicBoolean(false)
    val clientBCreated = CountDownLatch(1)
    val sendBInvocations = AtomicInteger(0)
    val clientBClosed = AtomicBoolean(false)
    val sendCount = AtomicInteger(0)

    doAnswer { _ ->
        sendAStarted.countDown()
        try {
          sendAReleasedCleanly.set(releaseSendA.await(10, TimeUnit.SECONDS))
        } finally {
          sendAExited.set(true)
        }
        null
      }
      .whenever(clientA)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer { _ ->
        sendBInvocations.incrementAndGet()
        null
      }
      .whenever(clientB)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
    doAnswer {
        clientBClosed.set(true)
        null
      }
      .whenever(clientB)
      .close()

    val sendExec = Executors.newSingleThreadExecutor { r -> Thread(r, "queued-send-io") }
    val closeExec = Executors.newSingleThreadExecutor { r -> Thread(r, "queued-send-close") }
    val collectorBExec = Executors.newSingleThreadExecutor { r -> Thread(r, "queued-send-col-b") }
    val sendDispatcher = sendExec.asCoroutineDispatcher()
    val closeDispatcher = closeExec.asCoroutineDispatcher()
    val collectorBDispatcher = collectorBExec.asCoroutineDispatcher()
    try {
      assertTrue(
        A2AAgentImpl.defaultSendDispatcherFor(Dispatchers.IO) !== Dispatchers.IO,
        "Default sendDispatcher must be isolated from Dispatchers.IO's default limit",
      )
      assertTrue(
        A2AAgentImpl.defaultSendDispatcherFor(sendDispatcher) === sendDispatcher,
        "Custom ioDispatcher must be preserved when sendDispatcher is not overridden",
      )
      assertNotNull(
        A2AAgentImpl.defaultSendSemaphoreFor(Dispatchers.IO),
        "Default sendSemaphore must be enabled for Dispatchers.IO",
      )
      assertEquals(
        null,
        A2AAgentImpl.defaultSendSemaphoreFor(sendDispatcher),
        "Custom ioDispatcher must default sendSemaphore to null unless overridden",
      )
      val agent =
        A2AAgentImpl(
          name = "remote-agent",
          clientProvider = {
            if (sendCount.getAndIncrement() == 0) {
              clientA
            } else {
              clientBCreated.countDown()
              clientB
            }
          },
          agentCard = card,
          transportSupportsStreaming = false,
          ioDispatcher = sendDispatcher,
          closeDispatcher = closeDispatcher,
          sendDispatcher = sendDispatcher,
          sendSemaphore = Semaphore(1),
        )

      runBlocking {
        val jobA =
          launch(Dispatchers.Default) { agent.runAsync(testContext()).collect {} }
        try {
          assertTrue(sendAStarted.await(5, TimeUnit.SECONDS), "Send A never saturated sendExec")
          val jobB = launch(collectorBDispatcher) { agent.runAsync(testContext()).collect {} }
          assertTrue(clientBCreated.await(5, TimeUnit.SECONDS), "Client B was never created")
          // Flush collectorBExec twice: first lets channelFlow suspend after launching a2a-send,
          // second guarantees a2a-send has reached and suspended on sendSemaphore.withPermit.
          collectorBExec.submit {}.get(5, TimeUnit.SECONDS)
          collectorBExec.submit {}.get(5, TimeUnit.SECONDS)

          withTimeout(2.seconds) { jobB.cancelAndJoin() }
          assertFalse(sendAExited.get(), "Send A must still be blocking sendExec")
          assertEquals(0, sendBInvocations.get(), "Queued send B must not invoke sendMessage()")
          assertTrue(clientBClosed.get(), "Client B must close promptly after cancellation")

          releaseSendA.countDown()
          withTimeout(5.seconds) { jobA.join() }
          assertTrue(sendAReleasedCleanly.get(), "Send A must exit via release latch, not timeout")
        } finally {
          releaseSendA.countDown()
          jobA.cancelAndJoin()
        }
      }
    } finally {
      collectorBDispatcher.close()
      collectorBExec.shutdownNow()
      closeDispatcher.close()
      closeExec.shutdownNow()
      sendDispatcher.close()
      sendExec.shutdownNow()
    }
  }
}
