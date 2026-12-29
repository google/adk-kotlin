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

package com.google.adk.kt.mlkit

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.mlkit.GenaiPromptConversions.includeThoughts
import com.google.adk.kt.mlkit.GenaiPromptConversions.toGenerateContentRequest
import com.google.adk.kt.mlkit.GenaiPromptConversions.toLlmResponse
import com.google.adk.kt.mlkit.GenaiPromptTracing.format
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.StreamingResponseAggregator
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A [Model] implementation that uses the ML Kit GenAI API to generate content.
 *
 * Requests with function declarations or function-call history are sent with native per-turn roles,
 * declarations as tools, and calls and responses as native parts so agents can call tools on
 * device. This requires an on-device model that lists `Feature.FUNCTION_CALLING`; ML Kit rejects
 * these requests on any other model. For other multi-turn requests, each turn's text is prefixed
 * with a `[role]:` marker (such as `[user]:`), and a default system instruction tells the model not
 * to echo a marker or continue the conversation past its own reply.
 *
 * Limitations:
 * - Only function declarations are sent; built-in tools (such as Google Search) and the tool
 *   configuration are ignored.
 * - ML Kit has no system role for conversation history; use the system instruction instead.
 * - Only the first response candidate and its first thought are used.
 *
 * Thinking mode is off when the request has no `thinkingConfig` or sets `thinkingBudget = 0`, and
 * on for any other config - ML Kit has no token budget or thinking level, so those fields are
 * ignored. The model's thoughts come back as parts with `thought = true`, but only when
 * `includeThoughts` is set. Thinking needs a device whose AI Core and base model both support it;
 * where they do not, the request still succeeds and no thoughts come back.
 *
 * @param generativeModel The [GenerativeModel] to use for generation.
 * @param name The name of the model.
 */
class GenaiPrompt
private constructor(val generativeModel: GenerativeModel, override val name: String) : Model {

  companion object {
    private val logger = LoggerFactory.getLogger(GenaiPrompt::class)

    /**
     * Creates a [GenaiPrompt] instance with the given [generativeModel] and [name].
     *
     * @param generativeModel The [GenerativeModel] to use for generation.
     * @param name The name of the model.
     */
    fun create(generativeModel: GenerativeModel, name: String = "GenaiPrompt"): GenaiPrompt =
      GenaiPrompt(generativeModel, name)
  }

  private suspend fun generateContentNonStreaming(request: LlmRequest): LlmResponse {
    logger.trace { "request: ${format(request)}, stream: false" }
    val genRequest = request.toGenerateContentRequest()
    logger.trace { format(genRequest) }
    val genResponse = generativeModel.generateContent(genRequest)
    logger.trace { format(genResponse) }
    return genResponse.toLlmResponse(request.includeThoughts()).also { logger.trace { format(it) } }
  }

  /** Emits every chunk as a partial [LlmResponse], then the aggregated final one. */
  @OptIn(FrameworkInternalApi::class)
  private fun generateContentStreaming(request: LlmRequest): Flow<LlmResponse> = flow {
    logger.trace { "request: ${format(request)}, stream: true" }
    val aggregator = StreamingResponseAggregator()
    val genRequest = request.toGenerateContentRequest()
    val includeThoughts = request.includeThoughts()
    logger.trace { format(genRequest) }
    generativeModel.generateContentStream(genRequest).collect { chunk ->
      logger.trace { "partial response: ${format(chunk)}" }
      // A stream delivers thoughts incrementally in candidate-less chunks and then repeats the
      // whole thought on the terminal chunk, the one carrying the finish reason. Taking that copy
      // too would surface the reasoning twice.
      val chunkCarriesNewThought = chunk.candidates.firstOrNull()?.finishReason == null
      emit(
        aggregator.processResponse(chunk.toLlmResponse(includeThoughts && chunkCarriesNewThought))
      )
    }

    aggregator.aggregate()?.let { response ->
      logger.trace { "final response: ${format(response)}" }
      emit(response)
    }
  }

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
    if (stream) {
      generateContentStreaming(request)
    } else {
      flow { emit(generateContentNonStreaming(request)) }
    }
}
