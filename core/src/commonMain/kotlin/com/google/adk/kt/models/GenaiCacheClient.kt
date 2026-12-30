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

import com.google.adk.kt.types.toGenaiSdk
import com.google.genai.kotlin.Caches
import com.google.genai.kotlin.types.CreateCachedContentConfig
import com.google.genai.kotlin.types.DeleteCachedContentConfig
import com.google.genai.kotlin.types.HttpOptions
import com.google.genai.kotlin.types.HttpRetryOptions
import kotlin.time.Instant

/**
 * [GeminiContextCacheManager.CacheClient] backed by the GenAI SDK's `client.caches`.
 *
 * This is the single place that touches the GenAI SDK cache API, translating ADK common types to
 * and from the SDK so the manager itself stays decoupled from the SDK and can be faked in tests.
 *
 * @param apiVersion The API version requested on each call, or `null` to keep the client's own.
 */
internal class GenaiCacheClient(private val caches: Caches, private val apiVersion: String?) :
  GeminiContextCacheManager.CacheClient {

  override suspend fun create(
    request: GeminiContextCacheManager.CacheCreateRequest
  ): GeminiContextCacheManager.CreatedCache {
    // Cache creation is fail-open (the turn proceeds uncached on error/timeout), so make one
    // attempt like Python's default client instead of inheriting ADK's 5-attempt retry policy.
    val httpOptions =
      (request.httpOptions?.toGenaiSdk().withApiVersion(apiVersion) ?: HttpOptions()).copy(
        retryOptions = HttpRetryOptions(attempts = 1)
      )
    val config =
      CreateCachedContentConfig(
        contents = request.contents?.map { it.toGenaiSdk() },
        systemInstruction = request.systemInstruction?.toGenaiSdk(),
        tools = request.tools?.map { it.toGenaiSdk() },
        toolConfig = request.toolConfig?.toGenaiSdk(),
        ttl = request.ttl,
        displayName = request.displayName,
        httpOptions = httpOptions,
      )
    val cachedContent = caches.create(request.model, config)
    val name = checkNotNull(cachedContent.name) { "Created cache has no resource name." }
    // The SDK's Instant exposes only its ISO-8601 text in common code.
    val expireTime = cachedContent.expireTime?.let { Instant.parse(it.toString()) }
    return GeminiContextCacheManager.CreatedCache(name, expireTime)
  }

  override suspend fun delete(name: String) {
    // Deletion is best-effort (caches expire with their TTL), so make one attempt without
    // overriding timeout (keeping any shorter caller Client timeout and sharing its HTTP pool).
    val config =
      DeleteCachedContentConfig(
        httpOptions =
          HttpOptions(
            apiVersion = apiVersion,
            retryOptions = HttpRetryOptions(attempts = 1),
          )
      )
    val unused = caches.delete(name, config)
  }
}
