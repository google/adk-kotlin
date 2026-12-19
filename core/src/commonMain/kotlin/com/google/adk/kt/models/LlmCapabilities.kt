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
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * What a [Model] supports, as it reports through [Model.capabilities].
 *
 * @property outputSchemaAndTools Whether the model can apply a response schema in a request that
 *   also offers tools. When false, an agent with an output schema and tools (including
 *   `transfer_to_agent`) gets its final answer through a `set_model_response` tool call instead,
 *   unless the agent runs live.
 * @property liveFinalInputTranscription Whether the model's live sessions send each input
 *   transcription once, already complete. When true, ADK's Gemini live connections deliver each one
 *   finished on arrival instead of joining pieces until the turn ends.
 * @property liveAffectiveDialogAndProactivity Whether the model's live setup accepts affective
 *   dialog and proactivity. When false, ADK leaves `enableAffectiveDialog` and `proactivity` unset
 *   in an agent's live config, since such a model refuses a setup that asks for them; when true, it
 *   passes them through.
 * @property liveRealtimeText Whether the model takes typed user text as realtime input. When true,
 *   ADK's Gemini live connections send a complete single-text message that way instead of as client
 *   content, since such a model takes client content only as context.
 * @property liveMediaByMimeType Whether the model takes audio only as audio and images only as
 *   video. When true, ADK's Gemini live connections route realtime media by MIME type and drop
 *   other media with a warning; when false, each input goes on the audio or video field it was sent
 *   as.
 * @property liveContextUpdates Whether the model's live sessions may take
 *   [LiveConnection.sendContextUpdate]. When false, ADK's Gemini live connections throw
 *   [UnsupportedOperationException] instead of sending an update the server would end the session
 *   over.
 * @property deferredFunctionResponses Whether the model takes a function call followed by other
 *   turns before the call's response. When false, [CascadeLive] answers such a call with a pending
 *   response right after it, and sends the real response later as user text, without the media in
 *   its parts.
 */
data class LlmCapabilities
@JvmOverloads
constructor(
  val outputSchemaAndTools: Boolean = false,
  val liveFinalInputTranscription: Boolean = false,
  val liveAffectiveDialogAndProactivity: Boolean = true,
  val liveRealtimeText: Boolean = false,
  val liveMediaByMimeType: Boolean = false,
  val liveContextUpdates: Boolean = true,
  val deferredFunctionResponses: Boolean = false,
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .outputSchemaAndTools(outputSchemaAndTools)
      .liveFinalInputTranscription(liveFinalInputTranscription)
      .liveAffectiveDialogAndProactivity(liveAffectiveDialogAndProactivity)
      .liveRealtimeText(liveRealtimeText)
      .liveMediaByMimeType(liveMediaByMimeType)
      .liveContextUpdates(liveContextUpdates)
      .deferredFunctionResponses(deferredFunctionResponses)

  /**
   * Fluent builder for [LlmCapabilities], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var outputSchemaAndTools: Boolean = false
    private var liveFinalInputTranscription: Boolean = false
    private var liveAffectiveDialogAndProactivity: Boolean = true
    private var liveRealtimeText: Boolean = false
    private var liveMediaByMimeType: Boolean = false
    private var liveContextUpdates: Boolean = true
    private var deferredFunctionResponses: Boolean = false

    fun outputSchemaAndTools(outputSchemaAndTools: Boolean): Builder = apply {
      this.outputSchemaAndTools = outputSchemaAndTools
    }

    fun liveFinalInputTranscription(liveFinalInputTranscription: Boolean): Builder = apply {
      this.liveFinalInputTranscription = liveFinalInputTranscription
    }

    fun liveAffectiveDialogAndProactivity(liveAffectiveDialogAndProactivity: Boolean): Builder =
      apply {
        this.liveAffectiveDialogAndProactivity = liveAffectiveDialogAndProactivity
      }

    fun liveRealtimeText(liveRealtimeText: Boolean): Builder = apply {
      this.liveRealtimeText = liveRealtimeText
    }

    fun liveMediaByMimeType(liveMediaByMimeType: Boolean): Builder = apply {
      this.liveMediaByMimeType = liveMediaByMimeType
    }

    fun liveContextUpdates(liveContextUpdates: Boolean): Builder = apply {
      this.liveContextUpdates = liveContextUpdates
    }

    fun deferredFunctionResponses(deferredFunctionResponses: Boolean): Builder = apply {
      this.deferredFunctionResponses = deferredFunctionResponses
    }

    fun build(): LlmCapabilities =
      LlmCapabilities(
        outputSchemaAndTools = outputSchemaAndTools,
        liveFinalInputTranscription = liveFinalInputTranscription,
        liveAffectiveDialogAndProactivity = liveAffectiveDialogAndProactivity,
        liveRealtimeText = liveRealtimeText,
        liveMediaByMimeType = liveMediaByMimeType,
        liveContextUpdates = liveContextUpdates,
        deferredFunctionResponses = deferredFunctionResponses,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
