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
import com.google.adk.kt.models.SttEvent
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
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
class BasePublisherSpeechToTextTest {

  /** A stage whose [transcribeJava] is [body], as a Java lambda-style subclass would be. */
  private class Stt(private val body: (Publisher<AudioChunk>) -> Publisher<out SttEvent>) :
    BasePublisherSpeechToText() {
    override fun transcribeJava(audio: Publisher<AudioChunk>): Publisher<out SttEvent> = body(audio)
  }

  @Test
  fun transcribe_publisherReadsAudio_eventsFlowThroughInOrder() {
    runBlocking {
      val stt = Stt { audio ->
        flow {
            emit(SttEvent.SpeechStarted)
            audio.asFlow().collect {
              emit(SttEvent.Transcript(it.blob.displayName!!, partial = true))
            }
            emit(SttEvent.Transcript("done", partial = false))
          }
          .asPublisher()
      }

      val events =
        stt
          .transcribe(
            flowOf(AudioChunk(Blob(displayName = "a")), AudioChunk(Blob(displayName = "b")))
          )
          .toList()

      assertThat(events)
        .containsExactly(
          SttEvent.SpeechStarted,
          SttEvent.Transcript("a", partial = true),
          SttEvent.Transcript("b", partial = true),
          SttEvent.Transcript("done", partial = false),
        )
        .inOrder()
    }
  }

  @Test
  fun transcribe_collectorCancelled_cancelsPublisherSubscription() {
    runBlocking {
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
  }

  @Test
  fun transcribe_publisherEndsWithAudioOpen_cancelsAudio() {
    runBlocking {
      val audioCancelled = CompletableDeferred<Unit>()
      val audio = flow {
        try {
          emit(AudioChunk(Blob(displayName = "a")))
          awaitCancellation()
        } finally {
          audioCancelled.complete(Unit)
        }
      }
      // Reads one chunk, then completes without cancelling its audio subscription.
      val stt = Stt { input ->
        val firstChunk = CompletableDeferred<AudioChunk>()
        input.subscribe(
          object : Subscriber<AudioChunk> {
            override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

            override fun onNext(item: AudioChunk) {
              firstChunk.complete(item)
            }

            override fun onError(t: Throwable) {}

            override fun onComplete() {}
          }
        )
        flow { emit(SttEvent.Transcript(firstChunk.await().blob.displayName!!, partial = false)) }
          .asPublisher()
      }

      val events = stt.transcribe(audio).toList()

      assertThat(events).containsExactly(SttEvent.Transcript("a", partial = false))
      withTimeout(GUARD_TIMEOUT) { audioCancelled.await() }
    }
  }

  @Test
  fun transcribe_publisherFails_propagatesTheError() {
    runBlocking {
      val stt = Stt { flow<SttEvent> { throw IOException("stt down") }.asPublisher() }

      val error = assertFailsWith<IOException> { stt.transcribe(flowOf()).toList() }

      assertThat(error).hasMessageThat().isEqualTo("stt down")
    }
  }

  @Test
  fun transcribe_publisherRecoversFromAnAudioError_returnsItsEvents() {
    runBlocking {
      val audio = flow {
        emit(AudioChunk(Blob(displayName = "a")))
        throw IOException("mic down")
      }
      // Ends the segment with what was received on an audio error, without propagating the error.
      val stt = Stt { input ->
        val heard = mutableListOf<String>()
        val audioError = CompletableDeferred<Throwable?>()
        input.subscribe(
          object : Subscriber<AudioChunk> {
            override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

            override fun onNext(item: AudioChunk) {
              heard += item.blob.displayName!!
            }

            override fun onError(t: Throwable) {
              audioError.complete(t)
            }

            override fun onComplete() {
              audioError.complete(null)
            }
          }
        )
        flow {
            if (audioError.await() is IOException) {
              emit(SttEvent.Transcript(heard.joinToString(), partial = false))
            }
          }
          .asPublisher()
      }

      val events = stt.transcribe(audio).toList()

      assertThat(events).containsExactly(SttEvent.Transcript("a", partial = false))
    }
  }

  @Test
  fun transcribe_publisherPassesTheAudioErrorOn_propagatesIt() {
    runBlocking {
      val audio = flow {
        emit(AudioChunk(Blob(displayName = "a")))
        throw IOException("mic down")
      }
      val stt = Stt { input ->
        flow {
            input.asFlow().collect {
              emit(SttEvent.Transcript(it.blob.displayName!!, partial = true))
            }
          }
          .asPublisher()
      }

      val error = assertFailsWith<IOException> { stt.transcribe(audio).toList() }

      assertThat(error).hasMessageThat().isEqualTo("mic down")
    }
  }

  @Test
  fun transcribe_publisherEndsWhileAudioWaitsOnASerialDispatcher_nextFrameReachesTheNextReader() {
    runBlocking {
      // A single-threaded dispatcher and an audio channel, as CascadeLiveConnection uses.
      val serial = Dispatchers.Default.limitedParallelism(1)
      val frames = Channel<AudioChunk>(Channel.UNLIMITED)
      val audio = flow { while (true) emit(frames.receive()) }
      val stt = Stt { input ->
        val firstChunk = CompletableDeferred<AudioChunk>()
        subscribeAll(input) { firstChunk.complete(it) }
        flow { emit(SttEvent.Transcript(firstChunk.await().blob.displayName!!, partial = false)) }
          .asPublisher()
      }
      frames.send(AudioChunk(Blob(displayName = "a")))

      val nextFrame =
        withTimeout(GUARD_TIMEOUT) {
          withContext(serial) {
            stt.transcribe(audio).toList()
            // The ended segment's reader is gone, so it cannot take this frame.
            val unused = frames.trySend(AudioChunk(Blob(displayName = "b")))
            frames.tryReceive().getOrNull()
          }
        }

      assertThat(nextFrame).isEqualTo(AudioChunk(Blob(displayName = "b")))
    }
  }

  companion object {
    /** Bounds a wait whose failure mode is a hang. */
    private val GUARD_TIMEOUT = 10.seconds

    /** Subscribes to [publisher], requests all items, and passes each item to [onItem]. */
    private fun <T> subscribeAll(publisher: Publisher<T>, onItem: (T) -> Unit) {
      publisher.subscribe(
        object : Subscriber<T> {
          override fun onSubscribe(s: Subscription) = s.request(Long.MAX_VALUE)

          override fun onNext(item: T) = onItem(item)

          override fun onError(t: Throwable) {}

          override fun onComplete() {}
        }
      )
    }
  }
}
