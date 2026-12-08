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

import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.types.HttpOptions
import java.net.ProtocolException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer

/** Covers how [GeminiStt] handles a refused session over the real transport, as Python does. */
class GeminiSttJvmTest {

  private lateinit var mockServer: MockWebServer

  @BeforeTest
  fun startMockServer() {
    mockServer = MockWebServer()
    mockServer.start()
  }

  @AfterTest
  fun stopMockServer() {
    mockServer.close()
  }

  @Test
  fun handshakeRefusedForGood_isNotRetried() =
    runBlocking<Unit> {
      repeat(3) { mockServer.enqueue(MockResponse(code = 403)) }

      client().use { client -> assertFailsWith<ProtocolException> { transcribeOneFrame(client) } }

      assertThat(mockServer.requestCount).isEqualTo(1)
    }

  @Test
  fun handshakeRefusedForNow_isRetried() =
    runBlocking<Unit> {
      repeat(3) { mockServer.enqueue(MockResponse(code = 503)) }

      client().use { client -> assertFailsWith<ProtocolException> { transcribeOneFrame(client) } }

      // The first attempt and two reconnects.
      assertThat(mockServer.requestCount).isEqualTo(3)
    }

  private suspend fun transcribeOneFrame(client: Client) {
    val frame = AudioChunk(Blob(mimeType = "audio/pcm;rate=16000", data = ByteArray(320)))
    val unused = GeminiStt(Gemini(client, "stt-model")).transcribe(flowOf(frame)).toList()
  }

  private fun client() =
    Client(apiKey = "fake-key", httpOptions = HttpOptions(baseUrl = mockServer.url("/").toString()))
}
