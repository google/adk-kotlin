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

import com.google.adk.kt.types.PrebuiltVoiceConfig
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.VoiceConfig
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.ServerException
import com.google.genai.kotlin.types.HttpOptions
import com.google.genai.kotlin.types.HttpRetryOptions
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers

/** Covers the real speech seam of [Gemini] against a local server, as [GeminiJvmTest] does. */
class GeminiSpeechJvmTest {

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
  fun synthesize_requestsAudioInTheVoiceAndStreamsTheAudio() =
    runBlocking<Unit> {
      mockServer.enqueue(
        MockResponse(
          headers = Headers.headersOf("Content-Type", "text/event-stream"),
          body =
            "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"inlineData\":" +
              "{\"mimeType\":\"audio/L16;codec=pcm;rate=24000\",\"data\":\"AQI=\"}}]}}]}\n\n",
        )
      )

      client().use { client ->
        val blobs =
          Gemini(client, "tts-model").speech.synthesize("tts-model", "Hello.", PUCK).toList()

        assertThat(blobs.single().mimeType).isEqualTo("audio/L16;codec=pcm;rate=24000")
        assertThat(blobs.single().data).isEqualTo(byteArrayOf(1, 2))
      }
      val body = mockServer.takeRequest(10, TimeUnit.SECONDS)?.body?.utf8().orEmpty()
      assertThat(body).contains("\"responseModalities\":[\"AUDIO\"]")
      assertThat(body).contains("\"voiceName\":\"Puck\"")
      assertThat(body).contains("\"text\":\"Hello.\"")
    }

  @Test
  fun synthesize_withoutASpeechConfig_leavesTheVoiceToTheServer() =
    runBlocking<Unit> {
      mockServer.enqueue(
        MockResponse(
          headers = Headers.headersOf("Content-Type", "text/event-stream"),
          body =
            "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"inlineData\":" +
              "{\"mimeType\":\"audio/L16;codec=pcm;rate=24000\",\"data\":\"AQI=\"}}]}}]}\n\n",
        )
      )

      client().use { client ->
        val blobs =
          Gemini(client, "tts-model").speech.synthesize("tts-model", "Hello.", null).toList()

        assertThat(blobs.single().data).isEqualTo(byteArrayOf(1, 2))
      }
      val body = mockServer.takeRequest(10, TimeUnit.SECONDS)?.body?.utf8().orEmpty()
      assertThat(body).contains("\"responseModalities\":[\"AUDIO\"]")
      assertThat(body).doesNotContain("speechConfig")
    }

  @Test
  fun adkBuiltClient_makesOneAttemptPerRequest() =
    runBlocking<Unit> {
      repeat(10) { mockServer.enqueue(unavailable()) }
      // Built the same way as the public constructors, with the SDK's default retries on.
      val model = Gemini.withBaseUrl("tts-model", "fake-key", mockServer.url("/").toString())

      model.client.use {
        assertFailsWith<ServerException> {
          model.speech.synthesize("tts-model", "Hello.", PUCK).toList()
        }
        assertFailsWith<ServerException> { model.speech.warmUp("tts-model") }
      }
      // GeminiTts retries a transient failure itself, on a live turn's budget.
      assertThat(mockServer.requestCount).isEqualTo(2)
    }

  @Test
  fun callersClient_keepsItsRetryOptions() =
    runBlocking<Unit> {
      repeat(6) { mockServer.enqueue(unavailable()) }

      client(retryOptions = HttpRetryOptions(attempts = 3, initialDelay = 0.01, maxDelay = 0.01))
        .use { client ->
          val speech = Gemini(client, "tts-model").speech
          assertFailsWith<ServerException> {
            speech.synthesize("tts-model", "Hello.", PUCK).toList()
          }
          assertThat(mockServer.requestCount).isEqualTo(3)
          assertFailsWith<ServerException> { speech.warmUp("tts-model") }
        }
      assertThat(mockServer.requestCount).isEqualTo(6)
    }

  @Test
  fun synthesize_deliversTheAudioReceivedBeforeAFailure() =
    runBlocking<Unit> {
      mockServer.enqueue(
        MockResponse(
          headers = Headers.headersOf("Content-Type", "text/event-stream"),
          body =
            "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"inlineData\":" +
              "{\"mimeType\":\"audio/L16;codec=pcm;rate=24000\",\"data\":\"AQI=\"}}]}}]}\n\n" +
              "data: {\"error\":{\"code\":503,\"message\":\"unavailable\",\"status\":\"UNAVAILABLE\"}}\n\n",
        )
      )
      val received = mutableListOf<List<Byte>?>()

      client().use { client ->
        // GeminiTts retries only before any audio, so the chunk must arrive before the failure.
        assertFailsWith<GenAiApiException> {
          Gemini(client, "tts-model").speech.synthesize("tts-model", "Hello.", PUCK).collect {
            received += it.data?.toList()
          }
        }
      }

      assertThat(received).containsExactly(listOf<Byte>(1, 2))
    }

  @Test
  fun warmUp_fetchesTheModelsMetadata() =
    runBlocking<Unit> {
      mockServer.enqueue(
        MockResponse(
          headers = Headers.headersOf("Content-Type", "application/json"),
          body = "{\"name\":\"models/tts-model\"}",
        )
      )

      client().use { client -> Gemini(client, "tts-model").speech.warmUp("tts-model") }

      val request = mockServer.takeRequest(10, TimeUnit.SECONDS)
      assertThat(request?.method).isEqualTo("GET")
      assertThat(request?.url?.encodedPath).endsWith("/models/tts-model")
    }

  private fun unavailable() =
    MockResponse(
      code = 503,
      headers = Headers.headersOf("Content-Type", "application/json"),
      body = "{\"error\":{\"code\":503,\"message\":\"unavailable\",\"status\":\"UNAVAILABLE\"}}",
    )

  private fun client(retryOptions: HttpRetryOptions? = null) =
    Client(
      apiKey = "fake-key",
      httpOptions =
        HttpOptions(baseUrl = mockServer.url("/").toString(), retryOptions = retryOptions),
    )

  companion object {
    private val PUCK =
      SpeechConfig(
        voiceConfig = VoiceConfig(prebuiltVoiceConfig = PrebuiltVoiceConfig(voiceName = "Puck"))
      )
  }
}
