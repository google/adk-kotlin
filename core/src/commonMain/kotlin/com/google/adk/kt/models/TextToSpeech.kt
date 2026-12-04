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
import com.google.adk.kt.types.Blob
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
   * Returns the audio synthesized from the text deltas in [text], each sentence's
   * [TtsEvent.AudioChunk]s followed by a [TtsEvent.SpokenOutput] with its text.
   */
  fun synthesize(text: Flow<String>): Flow<TtsEvent>
}

/** What a [TextToSpeech] emits while it synthesizes the model's text. */
@ExperimentalCascadeLiveApi
sealed interface TtsEvent {
  /**
   * Synthesized audio bound for the client.
   *
   * @property blob The audio and its MIME type, e.g. `audio/pcm;rate=24000`; 16-bit mono PCM lets
   *   `CascadeLive` estimate how much of it the user heard before an interruption.
   */
  @ExperimentalCascadeLiveApi data class AudioChunk(val blob: Blob) : TtsEvent

  /**
   * Text whose audio was just emitted, which `CascadeLive` records as what the agent said.
   *
   * @property text The text just synthesized, e.g. one sentence, with its surrounding whitespace:
   *   the turn's record concatenates these as they are.
   */
  @ExperimentalCascadeLiveApi data class SpokenOutput(val text: String) : TtsEvent
}
