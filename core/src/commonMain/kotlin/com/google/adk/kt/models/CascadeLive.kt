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
@file:OptIn(ExperimentalCascadeLiveApi::class)

package com.google.adk.kt.models

import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow

/**
 * A live model built from a text [model] wrapped in speech-to-text ([stt]) and text-to-speech
 * ([tts]) transforms, used as an agent's model.
 *
 * In a live run, the user's audio goes to [stt], each recognized user turn and tool response is
 * sent to [model] as an ordinary request over the conversation so far, and [model]'s text is spoken
 * by [tts]; tools and instructions apply unchanged. Outside live runs it delegates to [model].
 *
 * @property model The text model that does the reasoning.
 * @property stt Turns the user's audio into text.
 * @property tts Turns the model's text into audio.
 */
@ExperimentalCascadeLiveApi
class CascadeLive(val model: Model, val stt: SpeechToText, val tts: TextToSpeech) : Model {
  /**
   * The name of [model], so rules keyed on the model name, such as `gemini-2.*` ones, still apply.
   */
  override val name: String
    get() = model.name

  override val capabilities: LlmCapabilities
    get() = model.capabilities

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
    model.generateContent(request, stream)

  /**
   * Opens a cascaded connection; it calls [model] only once a user turn or history needs a reply.
   */
  override suspend fun connect(request: LlmRequest): LiveConnection =
    CascadeLiveConnection(request, model, stt, tts, currentCoroutineContext())
}
