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

package com.google.adk.kt.tools.mcp

import com.google.adk.kt.annotations.AdkJavaInteropApi
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class McpConnectionParametersTest {

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun streamableHttp_toBuilder_matchesCopy() {
    val params =
      McpConnectionParameters.StreamableHttp(
        url = "http://localhost:5678",
        headers = mapOf("X-Test" to "1"),
        timeout = Duration.ofSeconds(7),
        readTimeout = Duration.ofMinutes(9),
      )

    assertEquals(params.copy(), params.toBuilder().build())
    assertEquals(
      params.copy(url = "http://localhost:9999"),
      params.toBuilder().url("http://localhost:9999").build(),
    )
  }

  @Test
  fun sse_toString_omitsHeaderValuesAndShowsNonHeaderFields() {
    val params =
      McpConnectionParameters.Sse(
        url = "https://host",
        sseEndpoint = "events",
        headers = SECRET_HEADERS,
        timeout = Duration.ofSeconds(10),
        sseReadTimeout = Duration.ofMinutes(2),
      )

    val text = params.toString()

    assertEquals(
      "Sse(url=https://host, sseEndpoint=events, headers=[Authorization, X-Api-Key], " +
        "timeout=PT10S, sseReadTimeout=PT2M)",
      text,
    )
    assertFalse(BEARER_CANARY in text)
    assertFalse(API_KEY_CANARY in text)
  }

  @Test
  fun sse_toString_emptyHeaders() {
    val params = McpConnectionParameters.Sse(url = "https://host")

    assertEquals(
      "Sse(url=https://host, sseEndpoint=sse, headers=[], timeout=PT5S, sseReadTimeout=PT5M)",
      params.toString(),
    )
  }

  @Test
  fun streamableHttp_toString_omitsHeaderValuesAndShowsNonHeaderFields() {
    val params =
      McpConnectionParameters.StreamableHttp(
        url = "https://host/mcp",
        headers = SECRET_HEADERS,
        timeout = Duration.ofSeconds(10),
        readTimeout = Duration.ofMinutes(2),
      )

    val text = params.toString()

    assertEquals(
      "StreamableHttp(url=https://host/mcp, headers=[Authorization, X-Api-Key], " +
        "timeout=PT10S, readTimeout=PT2M)",
      text,
    )
    assertFalse(BEARER_CANARY in text)
    assertFalse(API_KEY_CANARY in text)
  }

  @Test
  fun streamableHttp_toString_emptyHeaders() {
    val params = McpConnectionParameters.StreamableHttp(url = "https://host/mcp")

    assertEquals(
      "StreamableHttp(url=https://host/mcp, headers=[], timeout=PT5S, readTimeout=PT5M)",
      params.toString(),
    )
  }

  @Test
  fun transportConfigStreamableHttp_toString_omitsHeaderValuesAndShowsNonHeaderFields() {
    val config =
      McpTransportConfig.StreamableHttp(
        url = "http://localhost/mcp",
        headers = SECRET_HEADERS,
        connectTimeout = 10.seconds,
        requestTimeout = 2.minutes,
        allowInsecureHttp = true,
      )

    val text = config.toString()

    assertEquals(
      "StreamableHttp(url=http://localhost/mcp, headers=[Authorization, X-Api-Key], " +
        "connectTimeout=10s, requestTimeout=2m, allowInsecureHttp=true)",
      text,
    )
    assertFalse(BEARER_CANARY in text)
    assertFalse(API_KEY_CANARY in text)
  }

  @Test
  fun transportConfigStreamableHttp_toString_emptyHeaders() {
    val config = McpTransportConfig.StreamableHttp(url = "https://host/mcp")

    assertEquals(
      "StreamableHttp(url=https://host/mcp, headers=[], connectTimeout=5s, " +
        "requestTimeout=5m, allowInsecureHttp=false)",
      config.toString(),
    )
  }

  @Test
  fun remoteMcpToolsetConfig_toString_omitsHeaderValues() {
    val config =
      RemoteMcpToolsetConfig(
        transport =
          McpTransportConfig.StreamableHttp(url = "https://host/mcp", headers = SECRET_HEADERS)
      )

    val text = config.toString()

    assertFalse(BEARER_CANARY in text)
    assertFalse(API_KEY_CANARY in text)
  }

  private companion object {
    const val BEARER_CANARY = "Bearer canary-bearer-token-value"
    const val API_KEY_CANARY = "canary-api-key-value"
    val SECRET_HEADERS = mapOf("Authorization" to BEARER_CANARY, "X-Api-Key" to API_KEY_CANARY)
  }
}
