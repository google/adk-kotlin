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
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.types.CitationMetadata
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.GenerateContentResponse
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.InteractionStatus
import com.google.adk.kt.types.LiveServerGoAway
import com.google.adk.kt.types.LiveServerSessionResumptionUpdate
import com.google.adk.kt.types.LogprobsResult
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.TurnCompleteReason
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.types.VoiceActivity
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.encodeToJsonElement

// BEGIN_GENERATED_CODE: LlmResponse
// Do not edit, code generation overwrites it.
/**
 * LLM response class that provides the first candidate response from the model if available.
 * Otherwise, contains the error code and message.
 *
 * @property content The generative content of the response. This should only contain content from
 *   the user or the model, and not any framework or system-generated data.
 * @property usageMetadata Metadata about token usage for the LLM call.
 * @property finishReason The finish reason of the response.
 * @property errorMessage Error message if the response is an error.
 * @property partial Whether this response is an incomplete fragment of a streamed response. Only
 *   used in streaming mode.
 * @property interrupted Flag indicating that LLM was interrupted when generating the content.
 *   Usually it's due to user interruption during a bidi streaming.
 * @property modelVersion Output only. The model version used to generate the response.
 * @property citationMetadata Citation metadata for the response. This field is automatically
 *   populated when citation is enabled.
 * @property groundingMetadata The grounding metadata of the response.
 * @property errorCode Error code if the response is an error. Code varies by model.
 * @property customMetadata Optional key-value pairs labeling the response. The entire map must be
 *   JSON serializable.
 * @property avgLogprobs Average log probability of the generated tokens.
 * @property logprobsResult Detailed log probabilities for chosen and top candidate tokens.
 * @property cacheMetadata Context cache metadata if caching was used for this response. Contains
 *   cache identification, usage tracking, and lifecycle information. This field is automatically
 *   populated when context caching is enabled.
 * @property turnComplete Whether the model has finished its turn. Live only.
 * @property turnCompleteReason Why the turn ended, when it ended for a reason other than ordinary
 *   completion. Live only.
 * @property interactionStatus Whether the model is still working on the prompt, reported only with
 *   [turnComplete]; see [InteractionStatus]. On a completed turn, `null` means the model does not
 *   report it and is done. Live only.
 * @property inputTranscription Transcription of the audio the user sent. Live only.
 * @property outputTranscription Transcription of the audio the model returned. Live only.
 * @property liveSessionId Identifier of the live session. Live only.
 * @property liveSessionResumptionUpdate A resumption handle issued by the live server. Live only.
 * @property goAway Warning that the server will stop serving this connection shortly. Live only.
 * @property voiceActivity A server-detected change in whether the user is speaking. Live only.
 */
@Serializable
data class LlmResponse
@JvmOverloads
constructor(
  val content: Content? = null,
  @JsonNames("usage_metadata") val usageMetadata: UsageMetadata? = null,
  @JsonNames("finish_reason") val finishReason: FinishReason? = null,
  @JsonNames("error_message") val errorMessage: String? = null,
  val partial: Boolean = false,
  val interrupted: Boolean = false,
  @JsonNames("model_version") val modelVersion: String? = null,
  @JsonNames("citation_metadata") val citationMetadata: CitationMetadata? = null,
  @JsonNames("grounding_metadata") val groundingMetadata: GroundingMetadata? = null,
  @JsonNames("error_code") val errorCode: String? = null,
  @JsonNames("custom_metadata") val customMetadata: Map<String, @Contextual Any?>? = null,
  @JsonNames("avg_logprobs") val avgLogprobs: Double? = null,
  @JsonNames("logprobs_result") val logprobsResult: LogprobsResult? = null,
  @JsonNames("cache_metadata") val cacheMetadata: CacheMetadata? = null,
  @JsonNames("turn_complete") val turnComplete: Boolean? = null,
  @JsonNames("turn_complete_reason") val turnCompleteReason: TurnCompleteReason? = null,
  @JsonNames("interaction_status") val interactionStatus: InteractionStatus? = null,
  @JsonNames("input_transcription") val inputTranscription: Transcription? = null,
  @JsonNames("output_transcription") val outputTranscription: Transcription? = null,
  @JsonNames("live_session_id") val liveSessionId: String? = null,
  @JsonNames("live_session_resumption_update")
  val liveSessionResumptionUpdate: LiveServerSessionResumptionUpdate? = null,
  @JsonNames("go_away") val goAway: LiveServerGoAway? = null,
  @JsonNames("voice_activity") val voiceActivity: VoiceActivity? = null,
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .content(content)
      .usageMetadata(usageMetadata)
      .finishReason(finishReason)
      .errorMessage(errorMessage)
      .partial(partial)
      .interrupted(interrupted)
      .modelVersion(modelVersion)
      .citationMetadata(citationMetadata)
      .groundingMetadata(groundingMetadata)
      .errorCode(errorCode)
      .customMetadata(customMetadata)
      .avgLogprobs(avgLogprobs)
      .logprobsResult(logprobsResult)
      .cacheMetadata(cacheMetadata)
      .turnComplete(turnComplete)
      .turnCompleteReason(turnCompleteReason)
      .interactionStatus(interactionStatus)
      .inputTranscription(inputTranscription)
      .outputTranscription(outputTranscription)
      .liveSessionId(liveSessionId)
      .liveSessionResumptionUpdate(liveSessionResumptionUpdate)
      .goAway(goAway)
      .voiceActivity(voiceActivity)

  // END_GENERATED_CODE: LlmResponse

  // BEGIN_GENERATED_CODE: LlmResponse_Builder
  // Do not edit, code generation overwrites it.
  /**
   * Fluent builder for [LlmResponse], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var content: Content? = null
    private var usageMetadata: UsageMetadata? = null
    private var finishReason: FinishReason? = null
    private var errorMessage: String? = null
    private var partial: Boolean = false
    private var interrupted: Boolean = false
    private var modelVersion: String? = null
    private var citationMetadata: CitationMetadata? = null
    private var groundingMetadata: GroundingMetadata? = null
    private var errorCode: String? = null
    private var customMetadata: Map<String, @Contextual Any?>? = null
    private var avgLogprobs: Double? = null
    private var logprobsResult: LogprobsResult? = null
    private var cacheMetadata: CacheMetadata? = null
    private var turnComplete: Boolean? = null
    private var turnCompleteReason: TurnCompleteReason? = null
    private var interactionStatus: InteractionStatus? = null
    private var inputTranscription: Transcription? = null
    private var outputTranscription: Transcription? = null
    private var liveSessionId: String? = null
    private var liveSessionResumptionUpdate: LiveServerSessionResumptionUpdate? = null
    private var goAway: LiveServerGoAway? = null
    private var voiceActivity: VoiceActivity? = null

    fun content(content: Content?): Builder = apply { this.content = content }

    fun usageMetadata(usageMetadata: UsageMetadata?): Builder = apply {
      this.usageMetadata = usageMetadata
    }

    fun finishReason(finishReason: FinishReason?): Builder = apply {
      this.finishReason = finishReason
    }

    fun errorMessage(errorMessage: String?): Builder = apply { this.errorMessage = errorMessage }

    fun partial(partial: Boolean): Builder = apply { this.partial = partial }

    fun interrupted(interrupted: Boolean): Builder = apply { this.interrupted = interrupted }

    fun modelVersion(modelVersion: String?): Builder = apply { this.modelVersion = modelVersion }

    fun citationMetadata(citationMetadata: CitationMetadata?): Builder = apply {
      this.citationMetadata = citationMetadata
    }

    fun groundingMetadata(groundingMetadata: GroundingMetadata?): Builder = apply {
      this.groundingMetadata = groundingMetadata
    }

    fun errorCode(errorCode: String?): Builder = apply { this.errorCode = errorCode }

    fun customMetadata(customMetadata: Map<String, @Contextual Any?>?): Builder = apply {
      this.customMetadata = customMetadata
    }

    fun avgLogprobs(avgLogprobs: Double?): Builder = apply { this.avgLogprobs = avgLogprobs }

    fun logprobsResult(logprobsResult: LogprobsResult?): Builder = apply {
      this.logprobsResult = logprobsResult
    }

    fun cacheMetadata(cacheMetadata: CacheMetadata?): Builder = apply {
      this.cacheMetadata = cacheMetadata
    }

    fun turnComplete(turnComplete: Boolean?): Builder = apply { this.turnComplete = turnComplete }

    fun turnCompleteReason(turnCompleteReason: TurnCompleteReason?): Builder = apply {
      this.turnCompleteReason = turnCompleteReason
    }

    fun interactionStatus(interactionStatus: InteractionStatus?): Builder = apply {
      this.interactionStatus = interactionStatus
    }

    fun inputTranscription(inputTranscription: Transcription?): Builder = apply {
      this.inputTranscription = inputTranscription
    }

    fun outputTranscription(outputTranscription: Transcription?): Builder = apply {
      this.outputTranscription = outputTranscription
    }

    fun liveSessionId(liveSessionId: String?): Builder = apply {
      this.liveSessionId = liveSessionId
    }

    fun liveSessionResumptionUpdate(
      liveSessionResumptionUpdate: LiveServerSessionResumptionUpdate?
    ): Builder = apply { this.liveSessionResumptionUpdate = liveSessionResumptionUpdate }

    fun goAway(goAway: LiveServerGoAway?): Builder = apply { this.goAway = goAway }

    fun voiceActivity(voiceActivity: VoiceActivity?): Builder = apply {
      this.voiceActivity = voiceActivity
    }

    fun build(): LlmResponse =
      LlmResponse(
        content = content,
        usageMetadata = usageMetadata,
        finishReason = finishReason,
        errorMessage = errorMessage,
        partial = partial,
        interrupted = interrupted,
        modelVersion = modelVersion,
        citationMetadata = citationMetadata,
        groundingMetadata = groundingMetadata,
        errorCode = errorCode,
        customMetadata = customMetadata,
        avgLogprobs = avgLogprobs,
        logprobsResult = logprobsResult,
        cacheMetadata = cacheMetadata,
        turnComplete = turnComplete,
        turnCompleteReason = turnCompleteReason,
        interactionStatus = interactionStatus,
        inputTranscription = inputTranscription,
        outputTranscription = outputTranscription,
        liveSessionId = liveSessionId,
        liveSessionResumptionUpdate = liveSessionResumptionUpdate,
        goAway = goAway,
        voiceActivity = voiceActivity,
      )
    // END_GENERATED_CODE: LlmResponse_Builder
  }

  // BEGIN_GENERATED_CODE: LlmResponse_Companion
  // Do not edit, code generation overwrites it.
  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()

    // END_GENERATED_CODE: LlmResponse_Companion

    /**
     * Creates an [LlmResponse] from a [GenerateContentResponse].
     *
     * @param response The [GenerateContentResponse] to create the [LlmResponse] from.
     * @return The [LlmResponse].
     */
    fun from(response: GenerateContentResponse): LlmResponse {
      val candidate = response.candidates.firstOrNull()
      val finishReason =
        candidate?.finishReason ?: response.promptFeedback?.blockReason?.toFinishReason()

      return LlmResponse(
        // Keep content only when it has parts or the turn finished normally, matching Python ADK.
        content =
          candidate?.content?.takeIf {
            it.parts.isNotEmpty() || candidate.finishReason == FinishReason.STOP
          },
        usageMetadata = response.usageMetadata,
        finishReason = finishReason,
        errorCode = finishReason?.takeIf { it != FinishReason.STOP }?.name,
        errorMessage =
          finishReason
            ?.takeIf { it != FinishReason.STOP }
            ?.let {
              candidate?.finishMessage
                ?: response.promptFeedback?.blockReasonMessage
                ?: "Unknown error."
            },
        modelVersion = response.modelVersion,
        citationMetadata = candidate?.citationMetadata,
        groundingMetadata = candidate?.groundingMetadata,
        avgLogprobs = candidate?.avgLogprobs,
        logprobsResult = candidate?.logprobsResult,
      )
    }
  }
}

/**
 * Serializes this response for the `call_llm` span's `gcp.vertex.agent.llm_response` attribute,
 * with its inline media summarized and without thought signatures.
 *
 * Uses the shared [adkJson] serializer, which omits null/empty fields (`exclude_none`) and produces
 * byte-identical JSON on every platform.
 */
@OptIn(FrameworkInternalApi::class)
internal fun LlmResponse.toTracePayload(): JsonElement =
  adkJson.encodeToJsonElement(copy(content = content?.withInlineDataSummarized()))
