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
import com.google.adk.kt.models.SttEvent
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

@OptIn(AdkJavaInteropApi::class, ExperimentalCascadeLiveApi::class)
@RunWith(JUnit4::class)
class BasePublisherSpeechToTextTest {

  /** A stage whose [transcribeJava] is [body], as a Java lambda-style subclass would be. */
  private class Stt(private val body: (Publisher<Blob>) -> Publisher<out SttEvent>) :
    BasePublisherSpeechToText() {
    override fun transcribeJava(audio: Publisher<Blob>): Publisher<out SttEvent> = body(audio)
  }

  @Test
  fun transcribe_publisherReadsAudio_eventsFlowThroughInOrder(): Unit = runBlocking {
    val stt = Stt { audio ->
      flow {
          emit(SttEvent.SpeechStarted)
          audio.asFlow().collect { emit(SttEvent.Transcript(it.displayName!!, partial = true)) }
          emit(SttEvent.Transcript("done", partial = false))
        }
        .asPublisher()
    }

    val events = stt.transcribe(flowOf(Blob(displayName = "a"), Blob(displayName = "b"))).toList()

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("a", partial = true),
        SttEvent.Transcript("b", partial = true),
        SttEvent.Transcript("done", partial = false),
      )
      .inOrder()
  }

  @Test
  fun transcribe_collectorCancelled_cancelsPublisherSubscription(): Unit = runBlocking {
    val publisherCancelled = CompletableDeferred<Unit>()
    val stt = Stt {
      flow {
          try {
            emit(SttEvent.SpeechStarted)
            awaitCancellation()
          } finally {
            publisherCancelled.complete(Unit)
          }
        }
        .asPublisher()
    }

    val first = stt.transcribe(flowOf()).first()

    assertThat(first).isEqualTo(SttEvent.SpeechStarted)
    withTimeout(GUARD_TIMEOUT) { publisherCancelled.await() }
  }

  @Test
  fun transcribe_publisherEndsWithAudioOpen_cancelsAudio(): Unit = runBlocking {
    val audioCancelled = CompletableDeferred<Unit>()
    val audio = flow {
      try {
        emit(Blob(displayName = "a"))
        awaitCancellation()
      } finally {
        audioCancelled.complete(Unit)
      }
    }
    // Reads one chunk, then completes without cancelling its audio subscription.
    val stt = Stt { input ->
      val firstChunk = CompletableDeferred<Blob>()
      input.subscribe(
        object : Subscriber<Blob> {
          override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

          override fun onNext(item: Blob) {
            firstChunk.complete(item)
          }

          override fun onError(t: Throwable) {}

          override fun onComplete() {}
        }
      )
      flow { emit(SttEvent.Transcript(firstChunk.await().displayName!!, partial = false)) }
        .asPublisher()
    }

    val events = stt.transcribe(audio).toList()

    assertThat(events).containsExactly(SttEvent.Transcript("a", partial = false))
    withTimeout(GUARD_TIMEOUT) { audioCancelled.await() }
  }

  @Test
  fun transcribe_publisherFails_propagatesTheError(): Unit = runBlocking {
    val stt = Stt { flow<SttEvent> { throw IOException("stt down") }.asPublisher() }

    val error = assertFailsWith<IOException> { stt.transcribe(flowOf()).toList() }

    assertThat(error).hasMessageThat().isEqualTo("stt down")
  }

  private companion object {
    /** Bounds a wait whose failure mode is a hang. */
    val GUARD_TIMEOUT = 10.seconds
  }
}
