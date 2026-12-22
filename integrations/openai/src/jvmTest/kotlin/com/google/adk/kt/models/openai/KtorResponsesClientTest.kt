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

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.TrackingHeaders
import com.google.adk.kt.types.HttpOptions
import com.google.common.truth.Truth.assertThat
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/** Transport tests exercising [KtorResponsesClient] and [Responses] against [MockWebServer]. */
@RunWith(JUnit4::class)
class KtorResponsesClientTest {

  private lateinit var server: MockWebServer

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
  }

  @After
  fun tearDown() {
    server.close()
  }

  @Test
  fun create_postsToResponsesEndpointWithBearerAuth() {
    server.enqueue(jsonResponse("""{"id":"resp_1","model":"gpt-5","status":"completed"}"""))
    val response = runBlocking {
      client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
    }
    val recorded = server.takeRequest()

    assertThat(recorded.method).isEqualTo("POST")
    assertThat(recorded.target).isEqualTo("/responses")
    assertThat(recorded.headers["Authorization"]).isEqualTo("Bearer secret-key")
    // Tracking headers go only to Google APIs, and HTTP/2 is never offered over cleartext.
    assertThat(recorded.headers["x-goog-api-client"]).isNull()
    assertThat(recorded.headers["user-agent"].orEmpty()).doesNotContain("google-adk/")
    assertThat(recorded.headers["upgrade"]).isNull()
    assertThat(recorded.body?.utf8()).doesNotContain("stream")
    assertThat(response.status).isEqualTo("completed")
  }

  @Test
  fun constructors_applyApiKeyAndHeadersProviders() {
    val options =
      HttpOptions(baseUrl = server.url("/").toString(), headers = mapOf("X-Custom" to "override"))
    repeat(5) { server.enqueue(jsonResponse("""{"status":"completed"}""")) }

    runBlocking {
      val unusedStatic =
        Responses("gpt-5", "static-key", options)
          .generateContent(LlmRequest(), stream = false)
          .toList()
      val unusedDynamic =
        Responses("gpt-5", options) { "dynamic-key" }
          .generateContent(LlmRequest(), stream = false)
          .toList()
      val unusedHeaders =
        Responses.withHeadersProvider("gpt-5", options) {
            mapOf("api-key" to "azure-key", "x-custom" to "initial")
          }
          .generateContent(LlmRequest(), stream = false)
          .toList()
      val unusedNoKey =
        Responses("gpt-5", httpOptions = options)
          .generateContent(LlmRequest(), stream = false)
          .toList()
      // A blank key counts as unset.
      val unusedBlankKey =
        Responses("gpt-5", " ", options).generateContent(LlmRequest(), stream = false).toList()
    }

    val staticReq = server.takeRequest()
    assertThat(staticReq.headers["Authorization"]).isEqualTo("Bearer static-key")
    val dynamicReq = server.takeRequest()
    assertThat(dynamicReq.headers["Authorization"]).isEqualTo("Bearer dynamic-key")
    val headersReq = server.takeRequest()
    assertThat(headersReq.headers["api-key"]).isEqualTo("azure-key")
    assertThat(headersReq.headers["X-Custom"]).isEqualTo("override")
    assertThat(headersReq.headers["Authorization"]).isNull()
    assertThat(server.takeRequest().headers["Authorization"]).isNull()
    assertThat(server.takeRequest().headers["Authorization"]).isNull()
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun create_onCloudRun_sendsTrackingHeadersWithRuntimeTag() {
    val trackedClient =
      KtorResponsesClient(
        headersProvider = { emptyMap() },
        httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
        sendTrackingHeaders = true,
        sendRuntimeTag = true,
        env = mapOf("K_SERVICE" to "service")::get,
      )
    server.enqueue(jsonResponse("""{"status":"completed"}"""))

    val unused = runBlocking {
      trackedClient.create(ResponsesRequest(model = "gpt-5", input = emptyList()))
    }

    val recorded = server.takeRequest()
    val tracking = "${TrackingHeaders.ADK_TAG}+cloud_run gl-kotlin/${KotlinVersion.CURRENT}"
    assertThat(recorded.headers.values("user-agent")).containsExactly(tracking)
    assertThat(recorded.headers.values("x-goog-api-client")).containsExactly(tracking)
  }

  @Test
  fun createStream_setsStreamTrueWithoutStreamOptionsAndStopsAtEofOrDone() {
    server.enqueue(
      sseResponse(
        ": keep-alive\n\n" +
          "event: response.output_text.delta\n" +
          "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n" +
          "data: [DONE]\n" +
          "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ignored\"}\n"
      )
    )
    val events = runBlocking {
      client().createStream(ResponsesRequest(model = "gpt-5", input = emptyList())).toList()
    }
    val body = server.takeRequest().body?.utf8()

    assertThat(body).contains(""""stream":true""")
    assertThat(body).doesNotContain("stream_options")
    assertThat(events.map { it.delta }).containsExactly("hi")
  }

  @Test
  fun createStream_completesAtEofWithoutDoneSentinel(): Unit = runBlocking {
    server.enqueue(
      sseResponse(
        "event: response.output_text.delta\n" +
          "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n" +
          "event: response.completed\n" +
          "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
      )
    )
    val events =
      client().createStream(ResponsesRequest(model = "gpt-5", input = emptyList())).toList()

    assertThat(events.map { it.type })
      .containsExactly("response.output_text.delta", "response.completed")
      .inOrder()
  }

  @Test
  fun create_acceptsNullOutputAndPolymorphicItems(): Unit = runBlocking {
    server.enqueue(
      jsonResponse(
        """
        {
          "model": "gpt-5",
          "status": "completed",
          "output": [
            {"type": "reasoning", "summary": null, "content": null, "encrypted_content": "sig"},
            {"type": "reasoning", "summary": [{"type": "summary_text", "text": "plan"}, "skip"], "content": [{"type": "reasoning_text", "text": "step"}]},
            {"type": "message", "content": [{"type": "output_text", "text": "hi"}, {"type": "custom", "text": {"nested": 1}}]},
            {"type": "tool_search_call", "arguments": {"query": "weather"}, "content": "raw"}
          ]
        }
        """
          .trimIndent()
      )
    )
    val response = client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
    val items = response.output.orEmpty()
    assertThat(items).hasSize(4)
    assertThat(items[0].content).isEmpty()
    assertThat(items[0].summary).isEmpty()
    assertThat(items[0].encryptedContent).isEqualTo("sig")
    assertThat(items[1].summary.map { it.text }).containsExactly("plan")
    assertThat(items[1].content.map { it.text }).containsExactly("step")
    assertThat(items[2].content.map { it.text }).containsExactly("hi", null).inOrder()
    assertThat(items[3].argumentsText).isNull()
    assertThat(items[3].hasMalformedArguments).isTrue()
    assertThat(items[3].content).isEmpty()

    server.enqueue(jsonResponse("""{"status":"completed","output":null}"""))
    val nullOutput = client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
    assertThat(nullOutput.output).isNull()
  }

  @Test
  fun createStream_acceptsPolymorphicUnknownEventShapes(): Unit = runBlocking {
    server.enqueue(
      sseResponse(
        "data: {\"type\":\"response.shell_call_output.delta\",\"delta\":{\"chunk\":\"x\"}}\n\n" +
          "data: {\"type\":\"response.mcp_call.failed\",\"error\":\"raw provider message\"}\n\n" +
          "data: {\"type\":\"error\",\"error\":{\"type\":\"server_error\",\"code\":\"500\"}}\n\n" +
          "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n"
      )
    )
    val events =
      client().createStream(ResponsesRequest(model = "gpt-5", input = emptyList())).toList()
    assertThat(events).hasSize(4)
    assertThat(events[0].delta).isNull()
    assertThat(events[1].error).isNull()
    assertThat(events[2].error).isEqualTo(OpenAiError(type = "server_error", code = "500"))
    assertThat(events[3].delta).isEqualTo("ok")
  }

  @Test
  fun createStream_reportsHttpErrorWithStrippedBody(): Unit = runBlocking {
    server.enqueue(MockResponse(code = 400, body = ERROR_BODY))

    val error =
      assertFailsWith<ResponsesApiException> {
        client().createStream(ResponsesRequest(model = "gpt-5", input = emptyList())).toList()
      }
    assertThat(error.statusCode).isEqualTo(400)
    assertThat(error.message).isEqualTo("Responses API error: HTTP 400 (invalid_request_error)")
    assertThat(error.message).doesNotContain("secret prompt text")
  }

  @Test
  fun create_distinguishesBareHttp200ErrorEnvelopeFromFailedResponse(): Unit = runBlocking {
    server.enqueue(jsonResponse(ERROR_BODY))
    server.enqueue(
      jsonResponse("""{"status":"","error":{"type":"server_error","message":"secret"}}""")
    )
    server.enqueue(
      jsonResponse("""{"error":{"type":"","code":"rate_limit_exceeded","message":"secret"}}""")
    )
    server.enqueue(jsonResponse("""{"error":{"type":"","code":""}}"""))
    server.enqueue(jsonResponse("""{"error":{}}"""))
    server.enqueue(
      jsonResponse("""{"status":"failed","error":{"code":"server_error","message":"secret"}}""")
    )

    val error =
      assertFailsWith<ResponsesApiException> {
        client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
      }
    assertThat(error.statusCode).isNull()
    assertThat(error.message).isEqualTo("Responses API error: invalid_request_error")

    val emptyStatusError =
      assertFailsWith<ResponsesApiException> {
        client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
      }
    assertThat(emptyStatusError.statusCode).isNull()
    assertThat(emptyStatusError.message).isEqualTo("Responses API error: server_error")

    val codeFallback =
      assertFailsWith<ResponsesApiException> {
        client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
      }
    assertThat(codeFallback.message).isEqualTo("Responses API error: rate_limit_exceeded")

    val emptyFieldsFallback =
      assertFailsWith<ResponsesApiException> {
        client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
      }
    assertThat(emptyFieldsFallback.message).isEqualTo("Responses API error: error")

    val emptyErrorFallback =
      assertFailsWith<ResponsesApiException> {
        client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
      }
    assertThat(emptyErrorFallback.message).isEqualTo("Responses API error: error")

    val failed = client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
    assertThat(failed.status).isEqualTo("failed")
    assertThat(failed.error?.code).isEqualTo("server_error")
  }

  @Test
  fun decode_omitsMalformedBodyFromException(): Unit = runBlocking {
    server.enqueue(jsonResponse("not-json-secret"))
    val unaryError =
      assertFailsWith<ResponsesApiException> {
        client().create(ResponsesRequest(model = "gpt-5", input = emptyList()))
      }
    assertThat(unaryError.message).isEqualTo("Responses API error: malformed response body")

    server.enqueue(sseResponse("data: not-json-secret\n"))
    val streamError =
      assertFailsWith<ResponsesApiException> {
        client().createStream(ResponsesRequest(model = "gpt-5", input = emptyList())).toList()
      }
    assertThat(streamError.message).isEqualTo("Responses API error: malformed stream event")
  }

  private fun client(): KtorResponsesClient =
    KtorResponsesClient(
      headersProvider = { bearerAuth("secret-key") },
      httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
      retryDelay = { _, _ -> Duration.ZERO },
    )

  private fun jsonResponse(body: String): MockResponse =
    MockResponse(headers = Headers.headersOf("content-type", "application/json"), body = body)

  private fun sseResponse(body: String): MockResponse =
    MockResponse(headers = Headers.headersOf("content-type", "text/event-stream"), body = body)

  companion object {
    private const val ERROR_BODY =
      """{"error":{"type":"invalid_request_error","message":"secret prompt text"}}"""
  }
}
