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
import com.google.adk.kt.models.TtsEvent
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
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
  fun synthesize_publisherReadsText_eventsFlowThroughInOrder(): Unit = runBlocking {
    val tts = Tts { text ->
      flow {
          text.asFlow().collect {
            emit(TtsEvent.AudioChunk(Blob(mimeType = "audio/pcm", displayName = it)))
            emit(TtsEvent.SpokenOutput(it))
          }
        }
        .asPublisher()
    }

    val events = tts.synthesize(flowOf("Hi. ", "Bye.")).toList()

    assertThat(events)
      .containsExactly(
        TtsEvent.AudioChunk(Blob(mimeType = "audio/pcm", displayName = "Hi. ")),
        TtsEvent.SpokenOutput("Hi. "),
        TtsEvent.AudioChunk(Blob(mimeType = "audio/pcm", displayName = "Bye.")),
        TtsEvent.SpokenOutput("Bye."),
      )
      .inOrder()
  }

  @Test
  fun synthesize_collectorCancelled_cancelsPublisherSubscription(): Unit = runBlocking {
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

  @Test
  fun synthesize_publisherIgnoresText_cancelsTextWhenDone(): Unit = runBlocking {
    val textCancelled = CompletableDeferred<Unit>()
    val text =
      flow<String> {
        try {
          awaitCancellation()
        } finally {
          textCancelled.complete(Unit)
        }
      }
    // Subscribes to the text and leaves that subscription open when it completes.
    val tts = Tts { input ->
      input.subscribe(
        object : Subscriber<String> {
          override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

          override fun onNext(item: String) {}

          override fun onError(t: Throwable) {}

          override fun onComplete() {}
        }
      )
      flowOf<TtsEvent>(TtsEvent.SpokenOutput("canned")).asPublisher()
    }

    val events = tts.synthesize(text).toList()

    assertThat(events).containsExactly(TtsEvent.SpokenOutput("canned"))
    withTimeout(GUARD_TIMEOUT) { textCancelled.await() }
  }

  @Test
  fun synthesize_publisherFails_propagatesTheError(): Unit = runBlocking {
    val tts = Tts { flow<TtsEvent> { throw IOException("tts down") }.asPublisher() }

    val error = assertFailsWith<IOException> { tts.synthesize(flowOf("Hi.")).toList() }

    assertThat(error).hasMessageThat().isEqualTo("tts down")
  }

  @Test
  fun synthesize_collectorCancelled_cancelsRawTextSubscription(): Unit = runBlocking {
    val textCancelled = CompletableDeferred<Unit>()
    val text =
      flow<String> {
        try {
          awaitCancellation()
        } finally {
          textCancelled.complete(Unit)
        }
      }
    // Holds a raw text subscription it never cancels, and an output that never completes.
    val tts = Tts { input ->
      subscribeAll(input)
      flow {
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

  @Test
  fun synthesize_publisherSubscribesToTextAfterItEnds_textNeverStarts(): Unit = runBlocking {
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
    assertThat(lateError).hasMessageThat().isEqualTo("The stage's output ended.")
  }

  @Test
  fun synthesize_publisherRequestsTextAfterItEnds_textNeverStarts(): Unit = runBlocking {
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
    assertThat(error).hasMessageThat().isEqualTo("The stage's output ended.")
  }

  @Test
  fun synthesize_collectorCancelled_endsTheTextForAReaderOnAnotherThread(): Unit = runBlocking {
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
    assertThat(error).hasMessageThat().isEqualTo("The stage's output ended.")
  }

  @Test
  fun synthesize_textFailsAsItIsCancelledAfterThePublisherCompletes_succeeds(): Unit = runBlocking {
    val textStarted = CompletableDeferred<Unit>()
    val text =
      flow<String> {
        textStarted.complete(Unit)
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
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
  }

  @Test
  fun synthesize_textFailsAsThePublisherCancelsIt_succeeds(): Unit = runBlocking {
    val textFailed = CompletableDeferred<Unit>()
    val text =
      flow<String> {
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
          textFailed.complete(Unit)
          // Simulates a client that wraps its cancellation on close.
          throw IOException("aborted on close", e)
        }
      }
    // Cancels its own text subscription, as when it has read enough, then completes its output.
    val tts = Tts { input ->
      input.subscribe(
        object : Subscriber<String> {
          override fun onSubscribe(s: Subscription) {
            s.request(1)
            s.cancel()
          }

          override fun onNext(item: String) {}

          override fun onError(t: Throwable) {}

          override fun onComplete() {}
        }
      )
      flowOf<TtsEvent>(TtsEvent.SpokenOutput("canned")).asPublisher()
    }

    val events = tts.synthesize(text).toList()

    assertThat(events).containsExactly(TtsEvent.SpokenOutput("canned"))
    assertThat(textFailed.isCompleted).isTrue()
  }

  @Test
  fun synthesize_publisherCompletesAfterTextFails_propagatesTheTextError(): Unit = runBlocking {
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

    val error = assertFailsWith<IOException> { tts.synthesize(text).toList() }

    assertThat(error).hasMessageThat().isEqualTo("model down")
  }

  @Test
  fun synthesize_textFlow_seesTheCollectorsContext(): Unit = runBlocking {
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

  private companion object {
    /** Bounds a wait whose failure mode is a hang. */
    val GUARD_TIMEOUT = 10.seconds

    /** Subscribes to [publisher], requesting everything; [onEnd] runs when it ends or fails. */
    fun <T> subscribeAll(
      publisher: Publisher<T>,
      onItem: (T) -> Unit = {},
      onEnd: () -> Unit = {},
    ) {
      publisher.subscribe(
        object : Subscriber<T> {
          override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

          override fun onNext(item: T) = onItem(item)

          override fun onError(t: Throwable) = onEnd()

          override fun onComplete() = onEnd()
        }
      )
    }
  }
}
