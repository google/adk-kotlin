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

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import kotlin.jvm.JvmStatic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow

/**
 * A live model that wraps a text [model] with speech-to-text ([stt]) and optional text-to-speech
 * ([tts]) transforms, used as an agent's model.
 *
 * In a live run, the user's audio goes to [stt], each recognized user turn and tool response is
 * sent to [model] as an ordinary request over the conversation so far, and [model]'s text is spoken
 * by [tts], if set; tools and instructions apply unchanged. Outside live runs it delegates to
 * [model].
 *
 * @param model The text model that does the reasoning.
 * @param stt Turns the user's audio into text; when [tts] is set, the start of speech interrupts an
 *   in-progress reply.
 * @param tts Converts the model's text to audio. Without it, the agent listens without speaking:
 *   replies reach the client and session only as output transcriptions, user speech never
 *   interrupts a reply, and an utterance finished during a reply is stored after the reply, though
 *   a turn typed in the meantime is stored before that utterance.
 */
@ExperimentalCascadeLiveApi
class CascadeLive(
  internal val model: Model,
  private val stt: SpeechToText,
  private val tts: TextToSpeech? = null,
) : Model {
  /**
   * The name of `model`, so rules keyed on the model name, such as `gemini-2.*` ones, still apply.
   */
  override val name: String
    get() = model.name

  override val capabilities: LlmCapabilities
    get() = model.capabilities

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
    model.generateContent(request, stream)

  /**
   * Opens a cascaded connection; it calls `model` only once a user turn or history needs a reply.
   */
  override suspend fun connect(request: LlmRequest): LiveConnection =
    CascadeLiveConnection(request, model, stt, tts, currentCoroutineContext())

  /**
   * Fluent builder for [CascadeLive], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor. `model` and `stt` have no default, so
   * `build()` throws [IllegalStateException] naming the first one left unset.
   */
  @AdkJavaInteropApi
  @ExperimentalCascadeLiveApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var model: Model? = null
    private var stt: SpeechToText? = null
    private var tts: TextToSpeech? = null

    fun model(model: Model): Builder = apply { this.model = model }

    fun stt(stt: SpeechToText): Builder = apply { this.stt = stt }

    fun tts(tts: TextToSpeech?): Builder = apply { this.tts = tts }

    fun build(): CascadeLive =
      CascadeLive(
        model = checkNotNull(model) { "model is required." },
        stt = checkNotNull(stt) { "stt is required." },
        tts = tts,
      )
  }

  companion object {
    @AdkJavaInteropApi @ExperimentalCascadeLiveApi @JvmStatic fun builder(): Builder = Builder()
  }
}
