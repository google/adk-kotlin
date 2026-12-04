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
import com.google.adk.kt.models.SpeechToText
import com.google.adk.kt.models.SttEvent
import com.google.adk.kt.types.Blob
import kotlinx.coroutines.flow.Flow
import org.reactivestreams.Publisher

/**
 * Java-friendly base class for implementing a [SpeechToText] stage. A Java subclass overrides
 * [transcribeJava] to map a Reactive Streams [Publisher] of audio to a [Publisher] of events. This
 * base adapts that method to the `Flow`-based [transcribe] contract that Java cannot express.
 */
@AdkJavaInteropApi
@ExperimentalCascadeLiveApi
abstract class BasePublisherSpeechToText : SpeechToText {

  /**
   * Returns events recognized in one segment's [audio], completing after [audio] completes and
   * publishing finishes; an [audio] error fails the transcription even if the returned publisher
   * completes. Subscribe to [audio] at most once, return promptly, and run blocking work (including
   * reading [audio]) on another thread; this runs on the engine's coroutine thread and [audio]
   * signals use engine threads. Stop recognition on cancel (the engine cancels on session close);
   * once the returned publisher ends or is canceled, [audio] ends with an error so a blocked reader
   * returns.
   */
  protected abstract fun transcribeJava(
    audio: Publisher<Blob>
  ): Publisher<out @JvmWildcard SttEvent>

  final override fun transcribe(audio: Flow<Blob>): Flow<SttEvent> =
    audio.throughPublisherStage(::transcribeJava)
}
