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

package com.google.adk.firebase.models

import com.google.adk.firebase.utils.Conversions
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.LlmCapabilities
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.StreamingResponseAggregator
import com.google.firebase.ai.FirebaseAI
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FirebaseAIException
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.PromptBlockedException
import com.google.firebase.ai.type.ResponseStoppedException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/**
 * Implementation of the [Model] interface using Firebase AI.
 *
 * `candidateCount` greater than 1 is unsupported: only the first candidate is used in
 * [LlmResponse], the SDK exposes no candidate index, and the Firebase SDK stops the call if any
 * candidate finishes abnormally. A warning is logged once per call (or per stream collection) when
 * a response or chunk contains more than one candidate.
 *
 * When the Firebase SDK throws `ResponseStoppedException` or `PromptBlockedException` in either
 * streaming or non-streaming calls, it is converted into a non-partial terminal [LlmResponse]
 * instead of propagating as an exception. For `PromptBlockedException`, content is cleared so
 * blocked prompts do not retain or dispatch content or function calls. For
 * `ResponseStoppedException`, the first candidate determines the outcome: if it finished with
 * `STOP`, the response succeeds (though in streaming mode the SDK ends the stream when another
 * candidate stops); if it had not finished when another candidate stopped, the response completes
 * with `FinishReason.OTHER` and a message naming the other candidate's finish reason when
 * available.
 */
class Firebase private constructor(override val name: String, val firebaseAI: FirebaseAI) : Model {

  private val conversions = Conversions()

  /**
   * Derives the capabilities from [name] and always reports
   * [LlmCapabilities.deferredFunctionResponses], because Firebase AI serves Gemini models.
   */
  override val capabilities: LlmCapabilities
    get() = super.capabilities.copy(deferredFunctionResponses = true)

  companion object {
    /**
     * Creates a new Firebase model.
     *
     * Note the session persistence limitation with thinking models documented on [Firebase].
     */
    fun create(
      /** The name of the underlying model, e.g. "gemini-3.1-flash-lite" */
      name: String,
      /** The FirebaseAI instance */
      firebaseAI: FirebaseAI,
    ) = Firebase(name, firebaseAI)

    // TODO: Log redacted requests and responses at trace level, as `GenaiPrompt` does.
    private fun trace(response: GenerateContentResponse) {}

    private fun trace(request: List<Content>) {}

    private fun trace(request: LlmRequest) {}

    private fun trace(response: LlmResponse) {}
  }

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
    if (stream) {
      return generateContentStreaming(request)
    } else {
      return flow { emit(generateContentNonStreaming(request)) }
    }
  }

  private suspend fun generateContentNonStreaming(request: LlmRequest): LlmResponse {
    trace(request)
    val requestConverter = conversions.forRequest(request)
    val model = buildModel(requestConverter)
    val contents = requestConverter.contents().also { trace(it) }
    return generateToLlmResponse(conversions) {
        model.generateContent(contents).also { trace(it) }
      }
      .also { trace(it) }
  }

  /**
   * Emits every chunk as a partial [LlmResponse], then the aggregated final one.
   *
   * If the model finishes abnormally (a non-`STOP` finish or a prompt block) the Firebase SDK
   * throws mid-stream instead of emitting; [streamToLlmResponses] catches that and still emits a
   * terminal error response, so partials already delivered are not lost.
   */
  private fun generateContentStreaming(request: LlmRequest): Flow<LlmResponse> = flow {
    trace(request)
    val requestConverter = conversions.forRequest(request)
    val model = buildModel(requestConverter)
    val chunks =
      model.generateContentStream(requestConverter.contents().also { trace(it) }).onEach {
        trace(it)
      }
    emitAll(streamToLlmResponses(chunks, conversions).onEach { trace(it) })
  }

  private fun buildModel(requestConverter: Conversions.RequestConverter): GenerativeModel =
    requestConverter.convert {
      firebaseAI.generativeModel(
        name,
        generationConfig(),
        safetySettings(),
        tools(),
        toolConfig(),
        systemInstruction(),
        requestOptions(),
      )
    }
}

private fun Conversions.toErrorLlmResponseOrNull(
  error: Throwable,
  shouldWarn: (GenerateContentResponse?) -> Boolean = { true },
): LlmResponse? =
  when (error) {
    is ResponseStoppedException ->
      toErrorLlmResponse(
        error.response,
        error.message,
        isPromptBlocked = false,
        warnOnMultipleCandidates = shouldWarn(error.response),
      )
    is PromptBlockedException ->
      toErrorLlmResponse(
        error.response,
        error.message,
        isPromptBlocked = true,
        warnOnMultipleCandidates = shouldWarn(error.response),
      )
    else -> null
  }

/**
 * Executes a single non-streaming Firebase generation call and converts the result to an ADK
 * [LlmResponse]. When `generate` throws `ResponseStoppedException` or `PromptBlockedException`,
 * recovers into a non-partial terminal [LlmResponse] matching [streamToLlmResponses].
 */
internal suspend fun generateToLlmResponse(
  conversions: Conversions = Conversions(),
  generate: suspend () -> GenerateContentResponse,
): LlmResponse {
  val response =
    try {
      generate()
    } catch (e: FirebaseAIException) {
      return conversions.toErrorLlmResponseOrNull(e) ?: throw e
    }
  return conversions.convertResponse(response)
}

/**
 * Converts a raw Firebase chunk stream into ADK [LlmResponse]s: each chunk as a partial, then one
 * aggregated terminal response. On an abnormal finish the SDK throws mid-stream; that is recovered
 * into a terminal response so partials already delivered are not lost, except on a prompt block,
 * which clears accumulated content on the terminal response.
 */
@OptIn(FrameworkInternalApi::class)
internal fun streamToLlmResponses(
  chunks: Flow<GenerateContentResponse>,
  conversions: Conversions = Conversions(),
): Flow<LlmResponse> = flow {
  val aggregator = StreamingResponseAggregator()
  var warnedMultipleCandidates = false
  var promptBlocked = false
  fun shouldWarnMultipleCandidates(response: GenerateContentResponse?): Boolean {
    if (warnedMultipleCandidates || (response?.candidates?.size ?: 0) <= 1) return false
    warnedMultipleCandidates = true
    return true
  }

  chunks
    .catch { e ->
      val terminal =
        conversions.toErrorLlmResponseOrNull(e, ::shouldWarnMultipleCandidates) ?: throw e
      if (e is PromptBlockedException) promptBlocked = true
      // Feed the terminating response into the aggregator for its finish reason / error; the
      // returned partial is intentionally discarded so only the aggregated terminal response is
      // emitted.
      val unused = aggregator.processResponse(terminal)
    }
    .collect { chunk ->
      emit(
        aggregator.processResponse(
          conversions.convertResponse(chunk, shouldWarnMultipleCandidates(chunk))
        )
      )
    }

  aggregator.aggregate()?.let { finalResponse ->
    // Clear accumulated content on a prompt block so no prior buffered function call can run.
    emit(if (promptBlocked) finalResponse.copy(content = null) else finalResponse)
  }
}
