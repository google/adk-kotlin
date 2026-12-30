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
 * ([tts]) transforms, used as an agent's model; outside live runs it delegates to [model].
 *
 * In a live run, the user's audio goes to [stt], each recognized user turn and tool response is
 * sent to [model] as an ordinary request over the conversation so far, and [model]'s text is spoken
 * by [tts], if set; tools and instructions apply unchanged. A response to a non-blocking call
 * follows its [scheduling][com.google.adk.kt.types.FunctionResponse.scheduling]: a silent response
 * is only added to the conversation. With [tts] set, an interrupting response stops a reply in
 * progress, and a reply to any other response waits, for at most 15 seconds each time, until the
 * user stops speaking: their utterance or client activity ends, they send a typed turn, or, outside
 * an activity, 5 seconds pass without a new transcript. If the user starts speaking before hearing
 * any of a reply that answers only their own input or an interrupting response, that reply also
 * waits, with no 15-second limit.
 *
 * @param model The text model that performs reasoning. Other input can follow a function call
 *   before its response, as when the user speaks while a long-running or non-blocking call runs.
 *   Unless the model reports [LlmCapabilities.deferredFunctionResponses], each request answers such
 *   a call with a pending response and sends the real one later as user text, without its media.
 * @param stt Turns the user's audio into text; when [tts] is set, the start of speech interrupts an
 *   in-progress reply.
 * @param tts Converts the model's text to audio. With `null`, the agent listens without speaking:
 *   replies reach the client and session only as output transcriptions, and an utterance finished
 *   during a reply is stored after the reply, though a turn typed in the meantime is stored before
 *   that utterance. Speech and interrupting function responses never cut a reply off; a transfer or
 *   task completion from a background tool waits up to 5 seconds for a reply in progress and the
 *   user's utterance, then cuts off a reply still streaming, keeping its text.
 */
@ExperimentalCascadeLiveApi
class CascadeLive(
  internal val model: Model,
  private val stt: SpeechToText,
  private val tts: TextToSpeech?,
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
   * Fluent builder for [CascadeLive], provided primarily for Java callers. `model`, `stt` and `tts`
   * are all required, and `tts(null)` builds an agent that listens without speaking; if any is
   * unset, `build()` throws [IllegalStateException] naming the first missing one.
   */
  @AdkJavaInteropApi
  @ExperimentalCascadeLiveApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var model: Model? = null
    private var stt: SpeechToText? = null
    private var tts: TextToSpeech? = null
    private var ttsSet = false

    fun model(model: Model): Builder = apply { this.model = model }

    fun stt(stt: SpeechToText): Builder = apply { this.stt = stt }

    fun tts(tts: TextToSpeech?): Builder = apply {
      this.tts = tts
      ttsSet = true
    }

    fun build(): CascadeLive =
      CascadeLive(
        model = checkNotNull(model) { "model is required." },
        stt = checkNotNull(stt) { "stt is required." },
        tts = tts.also { check(ttsSet) { "tts is required." } },
      )
  }

  companion object {
    @AdkJavaInteropApi @ExperimentalCascadeLiveApi @JvmStatic fun builder(): Builder = Builder()
  }
}
