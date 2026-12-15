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
package com.google.adk.kt.models.openai

import com.google.adk.kt.types.HttpOptions
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Chat Completions transport in wire types, so [ChatCompletions] owns the ADK conversion and tests
 * can replace the HTTP client.
 */
internal interface ChatCompletionsClient {
  /** Sends a non-streaming request and returns the full response. */
  suspend fun create(request: ChatCompletionRequest): ChatCompletionResponse

  /** Sends a streaming request and emits each response chunk as it arrives. */
  fun createStream(request: ChatCompletionRequest): Flow<ChatCompletionResponse>
}

/**
 * [ChatCompletionsClient] backed by the shared [OpenAiHttpClient] for `POST /chat/completions`;
 * tests pass [retryDelay], [streamReadTimeout], [sendTrackingHeaders], [sendRuntimeTag], and [env].
 */
internal class KtorChatCompletionsClient(
  headersProvider: () -> Map<String, String>,
  httpOptions: HttpOptions? = null,
  retryDelay: ((retry: Int, retryAfter: Duration?) -> Duration)? = null,
  streamReadTimeout: Duration? = null,
  sendTrackingHeaders: Boolean? = null,
  sendRuntimeTag: Boolean? = null,
  env: ((String) -> String?)? = null,
) : ChatCompletionsClient {

  private val http =
    OpenAiHttpClient(
      path = "chat/completions",
      apiLabel = "Chat Completions",
      headersProvider = headersProvider,
      httpOptions = httpOptions,
      retryDelay = retryDelay,
      streamReadTimeout = streamReadTimeout,
      sendTrackingHeaders = sendTrackingHeaders,
      sendRuntimeTag = sendRuntimeTag,
      env = env,
      newException = { message, statusCode ->
        ChatCompletionsApiException(message, statusCode = statusCode)
      },
    )

  override suspend fun create(request: ChatCompletionRequest): ChatCompletionResponse {
    val body = http.post(openAiJson.encodeToString(request))
    val decoded: ChatCompletionResponse =
      http.decode(body, "response body", openAiJson::decodeFromString)
    // Some providers report a failure as HTTP 200 with an error body; surface it as an error.
    decoded.error?.let {
      throw ChatCompletionsApiException(
        "Chat Completions API error: ${it.type ?: it.code ?: "error"}"
      )
    }
    return decoded
  }

  override fun createStream(request: ChatCompletionRequest): Flow<ChatCompletionResponse> {
    val streaming = request.copy(stream = true, streamOptions = StreamOptions(includeUsage = true))
    return http.postStream(openAiJson.encodeToString(streaming)).map {
      http.decode(it, "stream event", openAiJson::decodeFromString)
    }
  }
}
