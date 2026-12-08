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

package com.google.adk.kt.interop

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.models.AudioChunk
import com.google.adk.kt.models.TtsEvent
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

@OptIn(AdkJavaInteropApi::class, ExperimentalCascadeLiveApi::class)
@RunWith(JUnit4::class)
class BasePublisherTextToSpeechTest {

  /** A stage whose [synthesizeJava] is [body], as a Java lambda-style subclass would be. */
  private class Tts(private val body: (Publisher<String>) -> Publisher<out TtsEvent>) :
    BasePublisherTextToSpeech() {
    override fun synthesizeJava(text: Publisher<String>): Publisher<out TtsEvent> = body(text)
  }

  @Test
  fun synthesize_publisherReadsText_eventsFlowThroughInOrder() {
    runBlocking {
      val tts = Tts { text ->
        flow {
            text.asFlow().collect {
              emit(TtsEvent.Audio(AudioChunk(Blob(mimeType = "audio/pcm", displayName = it))))
              emit(TtsEvent.SpokenOutput(it))
            }
          }
          .asPublisher()
      }

      val events = tts.synthesize(flowOf("Hi. ", "Bye.")).toList()

      assertThat(events)
        .containsExactly(
          TtsEvent.Audio(AudioChunk(Blob(mimeType = "audio/pcm", displayName = "Hi. "))),
          TtsEvent.SpokenOutput("Hi. "),
          TtsEvent.Audio(AudioChunk(Blob(mimeType = "audio/pcm", displayName = "Bye."))),
          TtsEvent.SpokenOutput("Bye."),
        )
        .inOrder()
    }
  }

  @Test
  fun synthesize_collectorCancelled_cancelsPublisherSubscription() {
    runBlocking {
      val synthesisCancelled = CompletableDeferred<Unit>()
      val textCancelled = CompletableDeferred<Unit>()
      val text = flow {
        try {
          emit("Hello.")
          awaitCancellation()
        } finally {
          textCancelled.complete(Unit)
        }
      }
      val tts = Tts { input ->
        flow {
            try {
              input.asFlow().collect { emit(TtsEvent.SpokenOutput(it)) }
            } finally {
              synthesisCancelled.complete(Unit)
            }
          }
          .asPublisher()
      }

      // Stops after the first event, as an interruption does.
      val first = tts.synthesize(text).first()

      assertThat(first).isEqualTo(TtsEvent.SpokenOutput("Hello."))
      withTimeout(GUARD_TIMEOUT) {
        synthesisCancelled.await()
        textCancelled.await()
      }
    }
  }

  @Test
  fun synthesize_cancelledBeforeThePublisherCallsOnSubscribe_cancelsTheLateSubscription() {
    runBlocking {
      val lateSubscriber = CompletableDeferred<Subscriber<in TtsEvent>>()
      // Calls onSubscribe later, like a publisher that subscribes on a worker thread.
      val tts = Tts { Publisher { subscriber -> lateSubscriber.complete(subscriber) } }
      val collectionError = CompletableDeferred<Throwable?>()
      val collection = launch {
        collectionError.complete(
          runCatching { tts.synthesize(flowOf("Hi.")).toList() }.exceptionOrNull()
        )
      }
      val subscriber = withTimeout(GUARD_TIMEOUT) { lateSubscriber.await() }

      collection.cancelAndJoin()

      assertThat(collectionError.await()).isInstanceOf(CancellationException::class.java)
      val requested = AtomicLong(0)
      val cancelled = AtomicBoolean(false)
      subscriber.onSubscribe(
        object : Subscription {
          override fun request(n: Long) {
            requested.addAndGet(n)
          }

          override fun cancel() = cancelled.set(true)
        }
      )
      assertThat(cancelled.get()).isTrue()
      assertThat(requested.get()).isEqualTo(0)
    }
  }

  @Test
  fun synthesize_publisherIgnoresText_cancelsTextWhenDone() {
    runBlocking {
      val textStarted = CompletableDeferred<Unit>()
      val textCancelled = CompletableDeferred<Unit>()
      val text =
        flow<String> {
          try {
            textStarted.complete(Unit)
            awaitCancellation()
          } finally {
            textCancelled.complete(Unit)
          }
        }
      // Subscribes to the text and leaves that subscription open when it completes.
      val tts = Tts { input ->
        subscribeAll(input)
        flow {
            textStarted.await()
            emit(TtsEvent.SpokenOutput("canned"))
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events).containsExactly(TtsEvent.SpokenOutput("canned"))
      withTimeout(GUARD_TIMEOUT) { textCancelled.await() }
    }
  }

  @Test
  fun synthesize_publisherFails_propagatesTheError() {
    runBlocking {
      val tts = Tts { flow<TtsEvent> { throw IOException("tts down") }.asPublisher() }

      val error = assertFailsWith<IOException> { tts.synthesize(flowOf("Hi.")).toList() }

      assertThat(error).hasMessageThat().isEqualTo("tts down")
    }
  }

  @Test
  fun synthesize_collectorCancelled_cancelsRawTextSubscription() {
    runBlocking {
      val textStarted = CompletableDeferred<Unit>()
      val textCancelled = CompletableDeferred<Unit>()
      val text =
        flow<String> {
          try {
            textStarted.complete(Unit)
            awaitCancellation()
          } finally {
            textCancelled.complete(Unit)
          }
        }
      // Holds a raw text subscription it never cancels, and an output that never completes.
      val tts = Tts { input ->
        subscribeAll(input)
        flow {
            textStarted.await()
            emit(TtsEvent.SpokenOutput("Hello."))
            awaitCancellation()
          }
          .asPublisher()
      }

      // Stops after the first event, as an interruption does.
      val first = tts.synthesize(text).first()

      assertThat(first).isEqualTo(TtsEvent.SpokenOutput("Hello."))
      withTimeout(GUARD_TIMEOUT) { textCancelled.await() }
    }
  }

  @Test
  fun synthesize_publisherSubscribesToTextAfterItEnds_textNeverStarts() {
    runBlocking {
      val textStarted = AtomicBoolean(false)
      val text = flow {
        textStarted.set(true)
        emit("late")
      }
      var captured: Publisher<String>? = null
      val tts = Tts { input ->
        captured = input
        flowOf<TtsEvent>(TtsEvent.SpokenOutput("canned")).asPublisher()
      }
      tts.synthesize(text).toList()
      val lateItems = mutableListOf<String>()
      var lateError: Throwable? = null

      // Requests nothing, so only an immediate terminal signal reaches it.
      captured!!.subscribe(
        object : Subscriber<String> {
          override fun onSubscribe(s: Subscription) {}

          override fun onNext(item: String) {
            lateItems += item
          }

          override fun onError(t: Throwable) {
            lateError = t
          }

          override fun onComplete() {}
        }
      )

      assertThat(textStarted.get()).isFalse()
      assertThat(lateItems).isEmpty()
      assertThat(lateError).hasMessageThat().contains("output ended")
    }
  }

  @Test
  fun synthesize_publisherRequestsTextAfterItEnds_textNeverStarts() {
    runBlocking {
      val textStarted = AtomicBoolean(false)
      val text = flow {
        textStarted.set(true)
        emit("late")
      }
      var subscription: Subscription? = null
      val lateError = CompletableDeferred<Throwable>()
      // Subscribes to the text while the stage runs, but requests only after the output ends.
      val tts = Tts { input ->
        input.subscribe(
          object : Subscriber<String> {
            override fun onSubscribe(s: Subscription) {
              subscription = s
            }

            override fun onNext(item: String) {}

            override fun onError(t: Throwable) {
              lateError.complete(t)
            }

            override fun onComplete() {}
          }
        )
        flowOf<TtsEvent>(TtsEvent.SpokenOutput("canned")).asPublisher()
      }
      tts.synthesize(text).toList()

      subscription!!.request(Long.MAX_VALUE)

      val error = withTimeout(GUARD_TIMEOUT) { lateError.await() }
      assertThat(textStarted.get()).isFalse()
      assertThat(error).hasMessageThat().contains("output ended")
    }
  }

  @Test
  fun synthesize_collectorCancelled_endsTheTextForAReaderOnAnotherThread() {
    runBlocking {
      val text = flow {
        emit("Hello.")
        awaitCancellation()
      }
      val textRead = CompletableDeferred<Unit>()
      val readerError = CompletableDeferred<Throwable?>()
      // Reads the text in a blocking loop on a worker thread, as the base KDoc advises.
      val tts = Tts { input ->
        thread(isDaemon = true) {
          val result = runCatching { AsyncJavaHelpers.forEach(input) { textRead.complete(Unit) } }
          readerError.complete(result.exceptionOrNull())
        }
        flow {
            textRead.await()
            emit(TtsEvent.SpokenOutput("Hello."))
            awaitCancellation()
          }
          .asPublisher()
      }

      // Stops after the first event, as an interruption does.
      tts.synthesize(text).first()

      val error = withTimeout(GUARD_TIMEOUT) { readerError.await() }
      // Unchecked, so a Java reader's catch (RuntimeException) sees it.
      assertThat(error).isInstanceOf(RuntimeException::class.java)
      assertThat(error).hasMessageThat().contains("output ended")
    }
  }

  @Test
  fun synthesize_lateSubscriberCancelsInOnSubscribe_getsNoError() {
    runBlocking {
      var captured: Publisher<String>? = null
      val tts = Tts { input ->
        captured = input
        flowOf<TtsEvent>(TtsEvent.SpokenOutput("canned")).asPublisher()
      }
      tts.synthesize(flowOf("late")).toList()
      var lateError: Throwable? = null

      captured!!.subscribe(
        object : Subscriber<String> {
          override fun onSubscribe(s: Subscription) = s.cancel()

          override fun onNext(item: String) {}

          override fun onError(t: Throwable) {
            lateError = t
          }

          override fun onComplete() {}
        }
      )

      assertThat(lateError).isNull()
    }
  }

  @Test
  fun synthesize_publisherSubscribesToTextTwice_secondSubscriptionFailsAndTextRunsOnce() {
    runBlocking {
      val textRuns = AtomicInteger(0)
      val text = flow {
        textRuns.incrementAndGet()
        emit("Hi.")
      }
      val secondError = CompletableDeferred<Throwable>()
      val tts = Tts { input ->
        val firstEnded = CompletableDeferred<Unit>()
        subscribeAll(input, onEnd = { firstEnded.complete(Unit) })
        input.subscribe(
          object : Subscriber<String> {
            override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

            override fun onNext(item: String) {}

            override fun onError(t: Throwable) {
              secondError.complete(t)
            }

            override fun onComplete() {}
          }
        )
        flow {
            firstEnded.await()
            emit(TtsEvent.SpokenOutput("Hi."))
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events).containsExactly(TtsEvent.SpokenOutput("Hi."))
      assertThat(textRuns.get()).isEqualTo(1)
      assertThat(withTimeout(GUARD_TIMEOUT) { secondError.await() })
        .isInstanceOf(IllegalStateException::class.java)
    }
  }

  @Test
  fun synthesize_textFailsAsItIsCancelledAfterThePublisherCompletes_succeeds() {
    runBlocking {
      val textStarted = CompletableDeferred<Unit>()
      val textFailed = AtomicBoolean(false)
      val text =
        flow<String> {
          textStarted.complete(Unit)
          try {
            awaitCancellation()
          } catch (e: CancellationException) {
            textFailed.set(true)
            // Simulates a client that wraps its cancellation on close.
            throw IOException("aborted on close", e)
          }
        }
      val tts = Tts { input ->
        subscribeAll(input)
        flow {
            textStarted.await()
            emit(TtsEvent.SpokenOutput("canned"))
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events).containsExactly(TtsEvent.SpokenOutput("canned"))
      assertThat(textFailed.get()).isTrue()
    }
  }

  @Test
  fun synthesize_textFailsAsThePublisherCancelsIt_succeeds() {
    runBlocking {
      val textWaiting = CompletableDeferred<Unit>()
      val textFailed = CompletableDeferred<Unit>()
      val text = flow {
        try {
          emit("Hi.")
          textWaiting.complete(Unit)
          awaitCancellation()
        } catch (e: CancellationException) {
          textFailed.complete(Unit)
          // Simulates a client that wraps its cancellation on close.
          throw IOException("aborted on close", e)
        }
      }
      // Cancels its own text subscription once the text waits, then completes its output.
      val tts = Tts { input ->
        val subscription = CompletableDeferred<Subscription>()
        input.subscribe(
          object : Subscriber<String> {
            override fun onSubscribe(s: Subscription) {
              subscription.complete(s)
              // More than one, so the text gets past emit and reaches awaitCancellation.
              s.request(2)
            }

            override fun onNext(item: String) {}

            override fun onError(t: Throwable) {}

            override fun onComplete() {}
          }
        )
        flow {
            textWaiting.await()
            subscription.await().cancel()
            textFailed.await()
            emit(TtsEvent.SpokenOutput("canned"))
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events).containsExactly(TtsEvent.SpokenOutput("canned"))
      assertThat(textFailed.isCompleted).isTrue()
    }
  }

  @Test
  fun synthesize_publisherCompletesAfterTextFails_succeeds() {
    runBlocking {
      val text = flow<String> { throw IOException("model down") }
      // Completes its output when the text ends, without passing on the text's error.
      val tts = Tts { input ->
        val textEnded = CompletableDeferred<Unit>()
        subscribeAll(input, onEnd = { textEnded.complete(Unit) })
        flow {
            textEnded.await()
            emit(TtsEvent.SpokenOutput("partial"))
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events).containsExactly(TtsEvent.SpokenOutput("partial"))
    }
  }

  @Test
  fun synthesize_publisherSpeaksAFallbackWhenTextFails_returnsTheFallback() {
    runBlocking {
      val text = flow {
        emit("Hi.")
        throw IOException("model down")
      }
      // Speaks a fallback on a text error, as a Kotlin stage can with catch {}.
      val tts = Tts { input ->
        val textError = CompletableDeferred<Throwable?>()
        input.subscribe(
          object : Subscriber<String> {
            override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

            override fun onNext(item: String) {}

            override fun onError(t: Throwable) {
              textError.complete(t)
            }

            override fun onComplete() {
              textError.complete(null)
            }
          }
        )
        flow {
            val error = textError.await()
            if (error is IOException && error.message == "model down") {
              emit(
                TtsEvent.Audio(AudioChunk(Blob(mimeType = "audio/pcm", displayName = "fallback")))
              )
            }
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events)
        .containsExactly(
          TtsEvent.Audio(AudioChunk(Blob(mimeType = "audio/pcm", displayName = "fallback")))
        )
    }
  }

  @Test
  fun synthesize_publisherPassesTheTextErrorOn_propagatesIt() {
    runBlocking {
      val text = flow {
        emit("Hi.")
        throw IOException("model down")
      }
      val tts = Tts { input ->
        flow { input.asFlow().collect { emit(TtsEvent.SpokenOutput(it)) } }.asPublisher()
      }

      val error = assertFailsWith<IOException> { tts.synthesize(text).toList() }

      assertThat(error).hasMessageThat().isEqualTo("model down")
    }
  }

  @Test
  fun synthesize_textFlow_seesTheCollectorsContext() {
    runBlocking {
      val textName = CompletableDeferred<CoroutineName?>()
      val text = flow {
        textName.complete(currentCoroutineContext()[CoroutineName])
        emit("Hi.")
      }
      val tts = Tts { input ->
        flow { input.asFlow().collect { emit(TtsEvent.SpokenOutput(it)) } }.asPublisher()
      }

      withContext(CoroutineName("collector")) { tts.synthesize(text).toList() }

      assertThat(textName.await()).isEqualTo(CoroutineName("collector"))
    }
  }

  @Test
  fun synthesize_publisherReadsTextOnItsOwnThread_textRunsOnTheCollectorsDispatcher() {
    runBlocking {
      val textThread = CompletableDeferred<String>()
      val text = flow {
        textThread.complete(Thread.currentThread().name)
        emit("Hi.")
      }
      // Reads the text on a worker thread, as the base KDoc advises.
      val tts = Tts { input ->
        val textEnded = CompletableDeferred<Unit>()
        thread(isDaemon = true, name = "stage-worker") {
          runCatching { AsyncJavaHelpers.forEach(input) {} }
          textEnded.complete(Unit)
        }
        flow {
            textEnded.await()
            emit(TtsEvent.SpokenOutput("Hi."))
          }
          .asPublisher()
      }

      Executors.newSingleThreadExecutor { Thread(it, "collector").apply { isDaemon = true } }
        .asCoroutineDispatcher()
        .use { collector -> withContext(collector) { tts.synthesize(text).toList() } }

      assertThat(textThread.await()).startsWith("collector")
    }
  }

  @Test
  fun synthesize_publisherReadsTextAcrossAPause_readsEveryDelta() {
    runBlocking {
      val firstRead = CompletableDeferred<Unit>()
      val text = flow {
        emit("a")
        // Keeps the text open, with the output still running, until the stage has read "a".
        firstRead.await()
        emit("b")
      }
      val tts = Tts { input ->
        flow {
            input.asFlow().collect {
              emit(TtsEvent.SpokenOutput(it))
              firstRead.complete(Unit)
            }
          }
          .asPublisher()
      }

      val events = tts.synthesize(text).toList()

      assertThat(events)
        .containsExactly(TtsEvent.SpokenOutput("a"), TtsEvent.SpokenOutput("b"))
        .inOrder()
    }
  }

  @Test
  fun synthesize_publisherCompletesWithTextOpen_returnsAfterTheTextIsTornDown() {
    runBlocking {
      val textStarted = CompletableDeferred<Unit>()
      val textTornDown = AtomicBoolean(false)
      val text =
        flow<String> {
          try {
            textStarted.complete(Unit)
            awaitCancellation()
          } finally {
            textTornDown.set(true)
          }
        }
      val tts = Tts { input ->
        subscribeAll(input)
        flow {
            textStarted.await()
            emit(TtsEvent.SpokenOutput("canned"))
          }
          .asPublisher()
      }

      tts.synthesize(text).toList()

      assertThat(textTornDown.get()).isTrue()
    }
  }

  @Test
  fun synthesize_collectorCancelledWithTextOpen_returnsAfterTheTextIsTornDown() {
    runBlocking {
      val textTornDown = AtomicBoolean(false)
      val text = flow {
        try {
          emit("Hello.")
          awaitCancellation()
        } finally {
          textTornDown.set(true)
        }
      }
      val tts = Tts { input ->
        flow { input.asFlow().collect { emit(TtsEvent.SpokenOutput(it)) } }.asPublisher()
      }

      // Stops after the first event, as an interruption does.
      tts.synthesize(text).first()

      assertThat(textTornDown.get()).isTrue()
    }
  }

  companion object {
    /** Bounds a wait whose failure mode is a hang. */
    private val GUARD_TIMEOUT = 10.seconds

    /** Subscribes to [publisher], requesting everything; [onEnd] runs when it ends or fails. */
    private fun <T> subscribeAll(publisher: Publisher<T>, onEnd: () -> Unit = {}) {
      publisher.subscribe(
        object : Subscriber<T> {
          override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

          override fun onNext(item: T) {}

          override fun onError(t: Throwable) = onEnd()

          override fun onComplete() = onEnd()
        }
      )
    }
  }
}
