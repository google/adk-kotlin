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
package com.google.adk.kt.models

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import kotlin.jvm.JvmStatic
import kotlinx.coroutines.flow.Flow

/**
 * Speech-to-text stage of a `CascadeLive` model, which calls [transcribe] once per audio segment to
 * turn user audio into text and turn-boundary events.
 *
 * A segment ends when the client signals the end of its activity or audio stream; the returned flow
 * must complete once its audio flow completes and its last events are emitted, because the next
 * segment waits for it. To implement a stage in Java, extend `BasePublisherSpeechToText`.
 */
@ExperimentalCascadeLiveApi
fun interface SpeechToText {
  /**
   * Returns the events recognized in [audio], emitting a final [SttEvent.Transcript] for each
   * complete user utterance. If interim transcripts receive no final, a stage should end them with
   * an empty final transcript, as [GeminiStt] does.
   */
  fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent>
}

/** What a [SpeechToText] emits while it recognizes the user's speech. */
@ExperimentalCascadeLiveApi
sealed interface SttEvent {
  /**
   * A transcript of the current utterance, which [CascadeLive] forwards to the client as an input
   * transcription; a non-empty final one is also sent to the model as the user's turn.
   *
   * @property text While [partial], the whole hypothesis so far (not a delta), replacing the
   *   previous one; otherwise the utterance's final transcript, or empty if interim transcripts
   *   received no final in time.
   * @property partial Whether this is an interim result that a later transcript replaces.
   */
  @ExperimentalCascadeLiveApi
  data class Transcript(val text: String, val partial: Boolean) : SttEvent {
    companion object {
      /** Returns an interim transcript, intended primarily for Java callers. */
      @AdkJavaInteropApi @JvmStatic fun partial(text: String): Transcript = Transcript(text, true)

      /** Returns a final transcript, intended primarily for Java callers. */
      @AdkJavaInteropApi
      @JvmStatic
      fun finalTranscript(text: String): Transcript = Transcript(text, false)
    }
  }

  /**
   * The start of the user's speech. A stage that emits it should also emit interim transcripts
   * while the user keeps speaking, because [CascadeLive] treats 5 seconds without a transcript as
   * the end of the user's speech when a reply is waiting for it.
   */
  @ExperimentalCascadeLiveApi data object SpeechStarted : SttEvent
}
