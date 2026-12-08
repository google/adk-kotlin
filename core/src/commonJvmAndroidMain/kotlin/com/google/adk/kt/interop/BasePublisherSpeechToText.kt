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
import com.google.adk.kt.models.SpeechToText
import com.google.adk.kt.models.SttEvent
import kotlinx.coroutines.flow.Flow
import org.reactivestreams.Publisher

/**
 * Java-friendly base class for a [SpeechToText] stage: Java subclasses override [transcribeJava] to
 * map a Reactive Streams [Publisher] of audio to a [Publisher] of events, which this base adapts to
 * the `Flow`-based [transcribe] contract that Java cannot express. Because this base requests
 * events one at a time, a publisher that checks demand itself (such as `PublishProcessor` or
 * `Flowable.create` with the `ERROR`, `DROP`, or `LATEST` strategy) fails or loses events when it
 * emits a burst, so apply `onBackpressureBuffer()` to it.
 */
@AdkJavaInteropApi
@ExperimentalCascadeLiveApi
abstract class BasePublisherSpeechToText : SpeechToText {

  /**
   * Returns events recognized in one segment's [audio], completing after [audio] ends and
   * publishing finishes; an error from [audio] reaches this stage only through `onError`, so the
   * transcription fails only if the returned publisher fails. Subscribe to [audio] at most once,
   * return promptly, and run blocking work (including reading [audio]) on another thread; this runs
   * on the engine's coroutine thread and [audio] signals use engine threads. Stop recognition on
   * cancel (the engine cancels on session close); once the returned publisher ends or is canceled,
   * [audio] ends with an error so a blocked reader returns.
   */
  protected abstract fun transcribeJava(
    audio: Publisher<AudioChunk>
  ): Publisher<out @JvmWildcard SttEvent>

  final override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> =
    audio.throughPublisherStage(::transcribeJava)
}
