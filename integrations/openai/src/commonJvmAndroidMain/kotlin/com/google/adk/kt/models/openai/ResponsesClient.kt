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
 * Responses API transport in wire types, so [Responses] owns ADK conversion and tests can swap out
 * the HTTP client.
 */
internal interface ResponsesClient {
  suspend fun create(request: ResponsesRequest): ResponsesResponse

  fun createStream(request: ResponsesRequest): Flow<ResponsesStreamEvent>
}

/** [ResponsesClient] backed by the shared [OpenAiHttpClient] targeting `POST /responses`. */
internal class KtorResponsesClient(
  headersProvider: () -> Map<String, String>,
  httpOptions: HttpOptions? = null,
  retryDelay: ((retry: Int, retryAfter: Duration?) -> Duration)? = null,
  streamReadTimeout: Duration? = null,
  sendTrackingHeaders: Boolean? = null,
  sendRuntimeTag: Boolean? = null,
  env: ((String) -> String?)? = null,
) : ResponsesClient {

  private val http =
    OpenAiHttpClient(
      path = "responses",
      apiLabel = "Responses",
      headersProvider = headersProvider,
      httpOptions = httpOptions,
      retryDelay = retryDelay,
      streamReadTimeout = streamReadTimeout,
      sendTrackingHeaders = sendTrackingHeaders,
      sendRuntimeTag = sendRuntimeTag,
      env = env,
      newException = { message, statusCode ->
        ResponsesApiException(message, statusCode = statusCode)
      },
    )

  override suspend fun create(request: ResponsesRequest): ResponsesResponse {
    val body = http.post(openAiJson.encodeToString(request))
    val decoded: ResponsesResponse =
      http.decode(body, "response body", openAiJson::decodeFromString)
    // Throw on bare HTTP 200 error envelopes; a `failed` status is returned for conversion.
    if (decoded.status.isNullOrEmpty() && decoded.error != null) {
      val code =
        decoded.error.type?.ifEmpty { null } ?: decoded.error.code?.ifEmpty { null } ?: "error"
      throw ResponsesApiException("Responses API error: $code")
    }
    return decoded
  }

  override fun createStream(request: ResponsesRequest): Flow<ResponsesStreamEvent> {
    val streaming = request.copy(stream = true)
    return http.postStream(openAiJson.encodeToString(streaming)).map {
      http.decode(it, "stream event", openAiJson::decodeFromString)
    }
  }
}
