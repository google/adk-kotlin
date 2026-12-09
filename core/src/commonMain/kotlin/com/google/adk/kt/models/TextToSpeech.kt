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

import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import kotlinx.coroutines.flow.Flow

/**
 * Text-to-speech stage of a `CascadeLive` model that turns the model's streamed text into audio and
 * reports which text was spoken.
 *
 * The returned flow must complete once its text flow completes and the audio is emitted, because
 * the turn ends only then; when the user interrupts, `CascadeLive` cancels its collection, so
 * implementations stop in-flight synthesis on cancellation. To implement a stage in Java, extend
 * `BasePublisherTextToSpeech`.
 */
@ExperimentalCascadeLiveApi
fun interface TextToSpeech {
  /**
   * Synthesizes audio from the text deltas in [text]. For each sentence, the returned flow emits
   * its [TtsEvent.Audio] events followed by a [TtsEvent.SpokenOutput] with that sentence's text.
   */
  fun synthesize(text: Flow<String>): Flow<TtsEvent>
}

/** What a [TextToSpeech] emits while it synthesizes the model's text. */
@ExperimentalCascadeLiveApi
sealed interface TtsEvent {
  /** Synthesized audio to be sent to the client. */
  @ExperimentalCascadeLiveApi data class Audio(val chunk: AudioChunk) : TtsEvent

  /**
   * Text whose audio was just emitted, recorded by `CascadeLive` as what the agent said. Unlike a
   * partial [SttEvent.Transcript], it never replaces earlier text.
   *
   * @property text The text just synthesized (for example, one sentence), including its surrounding
   *   whitespace; the turn's record concatenates these values as-is.
   */
  @ExperimentalCascadeLiveApi data class SpokenOutput(val text: String) : TtsEvent
}
