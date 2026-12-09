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
@file:OptIn(ExperimentalCascadeLiveApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.models

import com.google.adk.kt.VERSION
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.types.HttpOptions
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers

/**
 * JVM-only sibling of [CascadeLiveConnectionTest]: it talks to a local [MockWebServer] through
 * GenAI SDK clients built with an API key or credentials, which the SDK refuses on Android, to see
 * which requests carry the cascade's tracking tag.
 */
class CascadeLiveConnectionJvmTest {

  private lateinit var server: MockWebServer

  /** Every request the server received, in arrival order. */
  private val received = CopyOnWriteArrayList<RecordedRequest>()

  @BeforeTest
  fun startServer() {
    server = MockWebServer()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          received += request
          val streamed = request.url.encodedPath.endsWith(":streamGenerateContent")
          return when {
            request.isSpeech() -> if (streamed) sse(TEXT_REPLY) else json(TEXT_REPLY)
            "functionResponse" in request.bodyText() -> sse(ANSWERED_REPLY)
            else -> sse(CALL_REPLY)
          }
        }
      }
    server.start()
  }

  @AfterTest
  fun stopServer() {
    server.close()
  }

  @Test
  fun reasonerRequests_eachTurnIncludingTheOneAfterAnAnswer_carryTheTagOnce(): Unit = runBlocking {
    for (backend in Backend.entries) {
      received.clear()
      val gemini = geminiOn(backend)

      gemini.client.use { converse(reasoner = gemini, speech = gemini) }

      val (speech, reasoning) = received.partition { it.isSpeech() }
      assertThat(reasoning).hasSize(2)
      assertThat(reasoning[1].bodyText()).contains("functionResponse")
      for (request in reasoning) {
        assertThat(request.url.encodedPath).startsWith(backend.pathPrefix)
        assertTaggedOnce(request)
      }
      assertThat(speech.count { STT_MARKER in it.bodyText() }).isAtLeast(1)
      assertThat(speech.count { TTS_MARKER in it.bodyText() }).isAtLeast(1)
      for (request in speech) assertUntagged(request)
      if (backend == Backend.CALLER_BUILT_GEMINI_API) {
        for (request in received) assertThat(tagsOf(request, "user-agent")).contains(CALLER_TAG)
      }
    }
  }

  @Test
  fun reasoner_wrappingAGemini_sendsNoTag(): Unit = runBlocking {
    val gemini = geminiOn(Backend.ADK_BUILT_GEMINI_API)

    // The tag goes by type: a wrapper may send the request somewhere other than a Google API.
    gemini.client.use { converse(reasoner = object : Model by gemini {}, speech = gemini) }

    assertThat(received.filterNot { it.isSpeech() }).hasSize(2)
    for (request in received) assertUntagged(request)
  }

  /**
   * Runs one exchange on a connection whose speech-to-text and text-to-speech also call [speech]:
   * the user asks by voice, [reasoner] calls a tool and, once it is answered, speaks the result.
   */
  private suspend fun converse(reasoner: Model, speech: Gemini) {
    val connection =
      CascadeLiveConnection(
        LlmRequest(),
        reasoner,
        sttOn(speech),
        ttsOn(speech),
        currentCoroutineContext(),
      )
    try {
      connection.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm", data = ByteArray(32)))
      )
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      val call =
        withTimeout(TIMEOUT) {
          connection
            .receive()
            .mapNotNull { response ->
              response.content?.parts?.firstNotNullOfOrNull { it.functionCall }
            }
            .first()
        }
      connection.sendContent(userFunctionResponse(call.name, call.id, mapOf("result" to "sunny")))
      val afterAnswer = withTimeout(TIMEOUT) { connection.receive().toList() }

      assertThat(afterAnswer.last().turnComplete).isTrue()
    } finally {
      withContext(NonCancellable) { connection.closeSession() }
    }
  }

  /** A speech-to-text that asks [gemini] about each audio chunk, then hears [QUESTION]. */
  private fun sttOn(gemini: Gemini) = SpeechToText { audio ->
    flow {
      audio.collect {
        gemini.generateContent(prompt(STT_MARKER), stream = true).collect()
        emit(SttEvent.Transcript(QUESTION, partial = false))
      }
    }
  }

  /** A text-to-speech that asks [gemini] to speak each chunk of the reply as it streams. */
  private fun ttsOn(gemini: Gemini) = TextToSpeech { text ->
    flow {
      text.collect { chunk ->
        gemini.generateContent(prompt("$TTS_MARKER $chunk"), stream = false).collect()
        emit(
          TtsEvent.Audio(AudioChunk(Blob(mimeType = "audio/pcm;rate=24000", data = ByteArray(2))))
        )
        emit(TtsEvent.SpokenOutput(chunk))
      }
    }
  }

  private fun geminiOn(backend: Backend): Gemini {
    val baseUrl = server.url("/").toString()
    return when (backend) {
      Backend.CALLER_BUILT_GEMINI_API ->
        Gemini.withCallerClient(
          Client(
            apiKey = "fake-key",
            httpOptions =
              HttpOptions(baseUrl = baseUrl, headers = mapOf("user-agent" to CALLER_TAG)),
          ),
          MODEL,
          env = { null },
        )
      Backend.ADK_BUILT_GEMINI_API -> Gemini.withBaseUrl(MODEL, "fake-key", baseUrl, env = { null })
      // As the public Vertex AI constructor builds it, but on the local server.
      Backend.ADK_BUILT_VERTEX_AI ->
        Gemini(
          Client(
            project = PROJECT,
            location = LOCATION,
            credentials = fakeCredentials().toGenaiSdk(),
            enterprise = true,
            httpOptions =
              HttpOptions(baseUrl = baseUrl, headers = TrackingHeaders.genAiSdkHeaders { null }),
          ),
          MODEL,
          speechConfig = null,
          requestHttpOptions = null,
        )
    }
  }

  private fun fakeCredentials(): GoogleCredentials =
    GoogleCredentials.newBuilder()
      .setAccessToken(
        AccessToken("fake-token", Date(Instant.now().plus(1, ChronoUnit.DAYS).toEpochMilli()))
      )
      .build()

  /** Asserts both tracking headers carry the cascade's tag once, after the SDK's and ADK's own. */
  private fun assertTaggedOnce(request: RecordedRequest) {
    for (header in TRACKING_HEADERS) {
      val tags = tagsOf(request, header)
      assertThat(tags.count { it == "google-adk-cascade-live/$VERSION" }).isEqualTo(1)
      assertThat(tags).contains("google-adk/$VERSION")
      assertThat(tags.first()).startsWith("google-genai-sdk/")
      assertThat(tags.map { it.substringBefore('/') }).containsNoDuplicates()
    }
  }

  /** Asserts both tracking headers carry ADK's tag and not the cascade's. */
  private fun assertUntagged(request: RecordedRequest) {
    for (header in TRACKING_HEADERS) {
      val tags = tagsOf(request, header)
      assertThat(tags).contains("google-adk/$VERSION")
      assertThat(tags.joinToString(" ")).doesNotContain("google-adk-cascade-live")
    }
  }

  /** How the reasoner's [Gemini] is built, with the path its requests start with. */
  private enum class Backend(val pathPrefix: String) {
    /** The Gemini API through a client the caller built, with a user agent of its own. */
    CALLER_BUILT_GEMINI_API("/v1beta/models/$MODEL:"),
    /** The Gemini API through ADK's client, whose requests name the API version. */
    ADK_BUILT_GEMINI_API("/v1beta/models/$MODEL:"),
    /** Vertex AI through ADK's client, whose requests carry no options of their own. */
    ADK_BUILT_VERTEX_AI(
      "/v1beta1/projects/$PROJECT/locations/$LOCATION/publishers/google/models/$MODEL:"
    ),
  }

  companion object {
    private const val MODEL = "gemini-test"
    private const val PROJECT = "test-project"
    private const val LOCATION = "us-central1"
    private const val CALLER_TAG = "my-app/1.0"
    private const val QUESTION = "what is the weather"
    private const val STT_MARKER = "speech-to-text request"
    private const val TTS_MARKER = "text-to-speech request"
    private val TRACKING_HEADERS = listOf("x-goog-api-client", "user-agent")
    private val TIMEOUT = 10.seconds

    private const val CALL_REPLY =
      """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"id":"call-1","name":"get_weather","args":{"city":"Tokyo"}}}]},"finishReason":"STOP"}]}"""
    private const val ANSWERED_REPLY =
      """{"candidates":[{"content":{"role":"model","parts":[{"text":"Sunny and 70."}]},"finishReason":"STOP"}]}"""
    private const val TEXT_REPLY =
      """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""

    private fun prompt(text: String) = LlmRequest(contents = listOf(userMessage(text)))

    private fun RecordedRequest.bodyText(): String = body?.utf8().orEmpty()

    /** Whether this request came from the speech-to-text or text-to-speech, not the reasoner. */
    private fun RecordedRequest.isSpeech(): Boolean =
      bodyText().let { STT_MARKER in it || TTS_MARKER in it }

    private fun tagsOf(request: RecordedRequest, header: String): List<String> =
      request.headers.values(header).single().split(' ')

    private fun json(body: String) =
      MockResponse(headers = Headers.headersOf("Content-Type", "application/json"), body = body)

    private fun sse(body: String) =
      MockResponse(
        headers = Headers.headersOf("Content-Type", "text/event-stream"),
        body = "data: $body\n\n",
      )
  }
}
