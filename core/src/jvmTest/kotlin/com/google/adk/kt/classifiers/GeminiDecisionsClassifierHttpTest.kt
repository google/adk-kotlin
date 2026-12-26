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

@file:OptIn(ExperimentalClassifierApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.interop.CompletableFutureClassifier
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.types.HttpOptions
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

class GeminiDecisionsClassifierHttpTest {

  private val sampleRequest =
    ClassifierRequest("Check item", mapOf("q" to Binary(instructions = "Is this safe?")))

  @Test
  fun developerApiRoundTripSendsExpectedHeadersAndPayload() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(200)
          .body("""{"model_version":"m1","answers":{"q":{"type":"noul","noul":0.85}}}""")
          .build()
      )
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "dev-api-key",
          httpOptions =
            HttpOptions(
              baseUrl = server.url("/").toString(),
              headers = mapOf("X-Custom" to "val"),
            ),
        )

      val response = classifier.classify(sampleRequest)
      assertEquals("m1", response.modelVersion)
      assertEquals(0.85, assertIs<BinaryAnswer>(response.answers["q"]).probability)

      val recorded = server.takeRequest()
      assertEquals("POST", recorded.method)
      assertEquals("/v1beta/decisions", recorded.target)
      assertEquals("dev-api-key", recorded.headers["x-goog-api-key"])
      assertEquals("application/json", recorded.headers["content-type"])
      assertEquals("application/json", recorded.headers["accept"])
      assertEquals("val", recorded.headers["x-custom"])
      assertNull(recorded.headers["x-goog-api-client"])
      val userAgent = recorded.headers["user-agent"]
      assertFalse(userAgent?.contains("google-adk/") == true)
      assertFalse(userAgent?.contains("gl-kotlin/") == true)

      val payload = Json.parseToJsonElement(recorded.body!!.utf8()).jsonObject
      assertEquals("gemini-decision-2", payload["model"]?.jsonPrimitive?.content)
      assertEquals("Check item", payload["input"]?.jsonPrimitive?.content)
    }
  }

  @Test
  fun vertexAiRoundTripSendsBearerTokenAndQuotaProject() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(200)
          .body("""{"answers":{"q":{"type":"noul","noul":0.42}}}""")
          .build()
      )
      val token = AccessToken("vertex-token-abc", Date(System.currentTimeMillis() + 3_600_000))
      val mockCreds =
        mock<GoogleCredentials> {
          on { accessToken } doReturn token
          on { quotaProjectId } doReturn "quota-proj-9"
        }
      val classifier =
        GeminiDecisionsClassifier(
          vertexCredentials =
            VertexCredentials(
              project = "my-proj",
              location = "us-central1",
              credentials = mockCreds,
            ),
          httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
        )

      val response = classifier.classify(sampleRequest)
      assertEquals(0.42, assertIs<BinaryAnswer>(response.answers["q"]).probability)

      val recorded = server.takeRequest()
      assertEquals("POST", recorded.method)
      assertEquals("/v1beta1/projects/my-proj/locations/us-central1/decisions", recorded.target)
      assertEquals("Bearer vertex-token-abc", recorded.headers["authorization"])
      assertEquals("quota-proj-9", recorded.headers["x-goog-user-project"])
    }
  }

  @Test
  fun redirectsAreRefusedWithoutFollowingLocation() = runBlocking<Unit> {
    MockWebServer().use { targetServer ->
      targetServer.start()
      targetServer.enqueue(
        MockResponse.Builder()
          .code(200)
          .body("""{"answers":{"q":{"type":"noul","noul":0.1}}}""")
          .build()
      )
      MockWebServer().use { redirectServer ->
        redirectServer.start()
        redirectServer.enqueue(
          MockResponse.Builder()
            .code(302)
            .addHeader("Location", targetServer.url("/v1beta/decisions").toString())
            .addHeader("x-request-id", "redir-1")
            .build()
        )
        val classifier =
          GeminiDecisionsClassifier(
            apiKey = "k",
            httpOptions = HttpOptions(baseUrl = redirectServer.url("/").toString()),
          )

        val ex = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
        assertEquals(302, ex.statusCode)
        assertEquals("redir-1", ex.requestId)
        assertEquals(0, targetServer.requestCount)
      }
    }
  }

  @Test
  fun slowResponseExceedingTimeoutThrowsGeminiDecisionsException() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(200)
          .headersDelay(1500, TimeUnit.MILLISECONDS)
          .body("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
          .build()
      )
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions =
            HttpOptions(baseUrl = server.url("/").toString(), timeout = 150.milliseconds),
        )

      val ex = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
      assertNull(ex.statusCode)
    }
  }

  @Test
  fun coroutineCancellationAbortsInFlightRequestPromptly() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(200)
          .headersDelay(3, TimeUnit.SECONDS)
          .body("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
          .build()
      )
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions = HttpOptions(baseUrl = server.url("/").toString(), timeout = 30.seconds),
        )

      val startNanos = System.nanoTime()
      val job = async(Dispatchers.Default) { classifier.classify(sampleRequest) }
      server.takeRequest()
      delay(50.milliseconds)
      job.cancel()
      assertFailsWith<CancellationException> { job.await() }
      val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
      assertTrue(elapsedMs < 1500, "Expected prompt cancellation, took ${elapsedMs}ms")
    }
  }

  @Test
  fun responseExceedingSixteenMibCapThrowsGeminiDecisionsException() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      val limit = 16 * 1024 * 1024
      val oversized = " ".repeat(limit + 1)
      server.enqueue(MockResponse.Builder().code(200).body(oversized).build())

      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
        )

      val ex = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
      assertNull(ex.statusCode)
      assertFalse(ex.message!!.contains(oversized))
    }
  }

  @Test
  fun completableFutureClassifierInteropWorks() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(200)
          .body("""{"answers":{"q":{"type":"noul","noul":0.73}}}""")
          .build()
      )
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
        )

      CompletableFutureClassifier.of(classifier).use { futureClassifier ->
        val response = futureClassifier.classify(sampleRequest).get(5, TimeUnit.SECONDS)
        assertEquals(0.73, assertIs<BinaryAnswer>(response.answers["q"]).probability)
      }
    }
  }

  @Test
  fun concurrentHttpRequestsSucceedOnSingleClassifier() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse {
            val payload = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
            val idx = payload["input"]!!.jsonPrimitive.content.removePrefix("req-").toInt()
            val prob = (idx + 1) / 10.0
            return MockResponse.Builder()
              .code(200)
              .body("""{"answers":{"q":{"type":"noul","noul":$prob}}}""")
              .build()
          }
        }
      server.start()
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
        )

      val results = coroutineScope {
        List(8) { idx ->
          async(Dispatchers.Default) {
            classifier.classify(ClassifierRequest("req-$idx", sampleRequest.questions))
          }
        }.awaitAll()
      }
      for (idx in 0 until 8) {
        val answer = assertIs<BinaryAnswer>(results[idx].answers["q"])
        assertEquals((idx + 1) / 10.0, answer.probability)
      }
    }
  }

  @Test
  fun http400SafetyRefusalAnd429And500ErrorStreamsOverMockWebServer() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(400)
          .body("""{"error":{"code":"SAFETY","message":"blocked"}}""")
          .build()
      )
      server.enqueue(
        MockResponse.Builder()
          .code(429)
          .addHeader("x-request-id", "rl-429")
          .body("""{"error":{"message":"SECRET_429_DETAIL"}}""")
          .build()
      )
      server.enqueue(
        MockResponse.Builder()
          .code(500)
          .addHeader("x-goog-request-id", "srv-500")
          .body("""{"error":{"message":"SECRET_500_DETAIL"}}""")
          .build()
      )
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
        )

      val refusal = classifier.classify(sampleRequest)
      assertEquals(RefusalAnswer, refusal.answers["q"])

      val ex429 = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
      assertEquals(429, ex429.statusCode)
      assertEquals("rl-429", ex429.requestId)
      assertFalse(ex429.message!!.contains("SECRET_429_DETAIL"))

      val ex500 = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
      assertEquals(500, ex500.statusCode)
      assertEquals("srv-500", ex500.requestId)
      assertFalse(ex500.message!!.contains("SECRET_500_DETAIL"))
    }
  }

  @Test
  fun subMillisecondTimeoutClampsToOneMillisecondAndTimesOutPromptly() = runBlocking<Unit> {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(
        MockResponse.Builder()
          .code(200)
          .headersDelay(500, TimeUnit.MILLISECONDS)
          .body("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
          .build()
      )
      val classifier =
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions =
            HttpOptions(baseUrl = server.url("/").toString(), timeout = 500.microseconds),
        )

      val startNanos = System.nanoTime()
      val ex = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
      val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
      assertNull(ex.statusCode)
      assertTrue(elapsedMs < 350, "Expected sub-ms timeout clamped to 1ms, took ${elapsedMs}ms")
    }
  }

  @Test
  fun malformed2xxPayloadsAndInvalidUtf8OverHttpThrowWithoutLeakingBody() =
    runBlocking<Unit> {
      MockWebServer().use { server ->
        server.start()
        val secret = "SECRET_2XX_HTTP"
        val validJson = """{"answers":{"q":{"type":"noul","noul":0.5}}}"""

        server.enqueue(
          MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "text/html")
            .body("<html>oops $secret</html>")
            .build()
        )
        server.enqueue(
          MockResponse.Builder().code(200).addHeader("Content-Length", "0").body("").build()
        )
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().code(200).body("$validJson $secret").build())
        server.enqueue(MockResponse.Builder().code(200).body("\uFEFF$validJson").build())

        val invalidUtf8Buffer =
          Buffer()
            .write("""{"model_version":"$secret""".encodeToByteArray())
            .writeByte(0xFF)
            .writeByte(0xFE)
            .write("""","answers":{"q":{"type":"noul","noul":0.5}}}""".encodeToByteArray())
        server.enqueue(MockResponse.Builder().code(200).body(invalidUtf8Buffer).build())

        val truncatedUtf8Buffer =
          Buffer()
            .write("""{"model_version":"bad""".encodeToByteArray())
            .writeByte(0xE2)
            .writeByte(0x82)
        server.enqueue(MockResponse.Builder().code(200).body(truncatedUtf8Buffer).build())

        server.enqueue(
          MockResponse.Builder()
            .code(200)
            .chunkedBody("""{"answers":{"q":{"type":"noul","noul":""", 5)
            .build()
        )

        val classifier =
          GeminiDecisionsClassifier(
            apiKey = "k",
            httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
          )

        repeat(8) {
          val ex = assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
          assertNull(ex.statusCode)
          assertFalse(ex.message!!.contains(secret))
        }
      }
    }

  @Test
  fun oversizedAndInvalidUtf8Http400BodiesRedirectsAndUnsanitaryRequestId() =
    runBlocking<Unit> {
      MockWebServer().use { targetServer ->
        targetServer.start()
        targetServer.enqueue(
          MockResponse.Builder()
            .code(200)
            .body("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
            .build()
        )
        MockWebServer().use { server ->
          server.start()
          val secret = "SECRET_400_HTTP"
          val oversizedHtml = "<html>$secret" + "x".repeat(70 * 1024) + "</html>"
          server.enqueue(
            MockResponse.Builder()
              .code(400)
              .addHeader("Content-Type", "text/html")
              .body(oversizedHtml)
              .build()
          )

          val invalidUtf8Error =
            Buffer()
              .write("""{"error":{"code":"SAFETY","message":""".encodeToByteArray())
              .writeByte(0xFF)
              .writeByte(0xFE)
              .write("""}}""".encodeToByteArray())
          server.enqueue(MockResponse.Builder().code(400).body(invalidUtf8Error).build())

          for (redirectStatus in listOf(301, 307, 308)) {
            server.enqueue(
              MockResponse.Builder()
                .code(redirectStatus)
                .addHeader("Location", targetServer.url("/v1beta/decisions").toString())
                .build()
            )
          }

          server.enqueue(
            MockResponse.Builder()
              .code(429)
              .addHeaderLenient("x-request-id", "bad id\u007F")
              .body("""{"error":{"message":"$secret"}}""")
              .build()
          )

          val classifier =
            GeminiDecisionsClassifier(
              apiKey = "k",
              httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
            )

          val exOversized =
            assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
          assertEquals(400, exOversized.statusCode)
          assertNull(exOversized.errorCode)
          assertFalse(exOversized.message!!.contains(secret))

          val exInvalidUtf8 =
            assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
          assertEquals(400, exInvalidUtf8.statusCode)
          assertNull(exInvalidUtf8.errorCode)

          for (redirectStatus in listOf(301, 307, 308)) {
            val exRedirect =
              assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
            assertEquals(redirectStatus, exRedirect.statusCode)
          }
          assertEquals(0, targetServer.requestCount)

          val exUnsanitaryId =
            assertFailsWith<GeminiDecisionsException> { classifier.classify(sampleRequest) }
          assertEquals(429, exUnsanitaryId.statusCode)
          assertNull(exUnsanitaryId.requestId)
          assertFalse(exUnsanitaryId.message!!.contains(secret))
        }
      }
    }
}
