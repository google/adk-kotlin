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

package com.google.adk.kt.sessions

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.gcp.GoogleApiClient
import com.google.adk.kt.sessions.dto.EventMetadataDto
import com.google.adk.kt.sessions.dto.SessionEventDto
import com.google.adk.kt.sessions.dto.TimestampDto
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.common.truth.Truth.assertThat
import io.ktor.client.HttpClient
import java.io.IOException
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Transport-level tests for [VertexAiSessionsClient]. These drive a real [GoogleApiClient] (with a
 * fake, non-expiring credential) against a [MockWebServer], so they exercise URL construction,
 * header injection, JSON (de)serialization, the create-session long-running-operation poll, and the
 * [Result] error contract end to end.
 */
@RunWith(JUnit4::class)
class VertexAiSessionsClientTest {

  private lateinit var server: MockWebServer
  private lateinit var httpClient: HttpClient
  private lateinit var client: VertexAiSessionsClient

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    // Use an isolated per-test client so a closed MockWebServer's CLOSE_WAIT socket cannot be
    // reused from sharedConnectionPool on ephemeral port reuse (GET skips extensive health checks).
    httpClient = GoogleApiClient.defaultHttpClient()
    client =
      VertexAiSessionsClient(
        apiClient = GoogleApiClient(httpClient = httpClient, credentials = fakeCredentials()),
        baseUrlOverride = server.url("/").toString(),
      )
  }

  @After
  fun tearDown() {
    httpClient.close()
    server.close()
  }

  @Test
  fun createSession_pollsOperationThenFetchesSession() {
    // 1) create returns an LRO whose name encodes the session id and operation id.
    server.enqueue(
      jsonResponse("""{"name":"reasoningEngines/123/sessions/sess-1/operations/op-1"}""")
    )
    // 2) the operation poll reports completion immediately.
    server.enqueue(jsonResponse("""{"name":"operations/op-1","done":true}"""))
    // 3) the materialized session is fetched.
    server.enqueue(
      jsonResponse(
        """{"name":"reasoningEngines/123/sessions/sess-1","updateTime":"2024-12-12T12:12:12Z"}"""
      )
    )

    val session = runBlocking {
      client.createSession(ENGINE, "user", mapOf("k" to "v")).getOrThrow()
    }

    assertThat(session.name).isEqualTo("reasoningEngines/123/sessions/sess-1")

    val createRequest = server.takeRequest()
    assertThat(createRequest.method).isEqualTo("POST")
    assertThat(createRequest.target)
      .isEqualTo(
        "/v1beta1/projects/test-project/locations/test-location/reasoningEngines/123/sessions"
      )
    assertThat(createRequest.headers.values("Authorization").firstOrNull())
      .isEqualTo("Bearer fake-token")
    assertThat(createRequest.headers.values("Content-Type").firstOrNull())
      .contains("application/json")
    val body = createRequest.body?.utf8()
    assertThat(body).contains("\"userId\":\"user\"")
    assertThat(body).contains("\"k\":\"v\"")

    assertThat(server.takeRequest().target).endsWith("/operations/op-1")
    assertThat(server.takeRequest().target).endsWith("/reasoningEngines/123/sessions/sess-1")
  }

  @Test
  fun createSession_nestedState_serializedAsJsonNotToString() {
    enqueueCreateSessionExchange()

    val unused = runBlocking {
      client.createSession(ENGINE, "user", mapOf("nested" to mapOf("a" to listOf(1L, 2L))))
    }

    // Nested Map/List must round-trip as JSON, not be flattened via toString().
    val body = server.takeRequest().body?.utf8()
    assertThat(body).contains("\"nested\":{\"a\":[1,2]}")
  }

  @Test
  fun createSession_ttl_sendsProtoDurationAndNoExpireTime() {
    enqueueCreateSessionExchange()

    val unused = runBlocking { client.createSession(ENGINE, "user", null, ttl = 24.hours) }

    val body = server.takeRequest().body?.utf8()
    assertThat(body).contains("\"ttl\":\"86400s\"")
    // `ttl` and `expireTime` are a wire oneof, so the unset arm must not be sent at all.
    assertThat(body).doesNotContain("expireTime")
  }

  @Test
  @OptIn(ExperimentalAuthApi::class)
  fun createSession_typedCredentialInState_sendsItsSecrets() {
    enqueueCreateSessionExchange()

    val unused = runBlocking {
      client.createSession(ENGINE, "user", mapOf("key" to AuthCredential.ApiKey(Secret("sk-123"))))
    }

    val body = server.takeRequest().body?.utf8()
    assertThat(body).contains("\"key\":{\"authType\":\"apiKey\",\"apiKey\":\"sk-123\"}")
  }

  @Test
  fun createSession_subSecondTtl_truncatesToWholeSeconds() {
    enqueueCreateSessionExchange()

    val unused = runBlocking {
      client.createSession(ENGINE, "user", null, ttl = 24.hours + 900.milliseconds)
    }

    assertThat(server.takeRequest().body?.utf8()).contains("\"ttl\":\"86400s\"")
  }

  @Test
  fun createSession_expireTime_sendsRfc3339AndNoTtl() {
    enqueueCreateSessionExchange()

    val unused = runBlocking {
      client.createSession(ENGINE, "user", null, expireTime = EXPIRE_TIME)
    }

    val body = server.takeRequest().body?.utf8()
    assertThat(body).contains("\"expireTime\":\"2026-10-01T00:00:00Z\"")
    assertThat(body).doesNotContain("ttl")
  }

  @Test
  fun createSession_noExpiration_sendsNeitherField() {
    enqueueCreateSessionExchange()

    val unused = runBlocking { client.createSession(ENGINE, "user", null) }

    // An unset arm is omitted entirely rather than sent as an explicit JSON null.
    val body = server.takeRequest().body?.utf8()
    assertThat(body).doesNotContain("ttl")
    assertThat(body).doesNotContain("expireTime")
  }

  @Test
  fun createSession_sessionId_sentAsQueryParameter() {
    enqueueCreateSessionExchange()

    val unused = runBlocking { client.createSession(ENGINE, "user", null, sessionId = "sess-1") }

    val createRequest = server.takeRequest()
    assertThat(createRequest.target)
      .isEqualTo(
        "/v1beta1/projects/test-project/locations/test-location/reasoningEngines/123/" +
          "sessions?sessionId=sess-1"
      )
    assertThat(createRequest.body?.utf8()).doesNotContain("sess-1")
  }

  @Test
  fun createSession_sessionIdWithReservedCharacters_isUrlEncoded() {
    enqueueCreateSessionExchange()

    // The client is reachable without the service's id validation, so escape defensively.
    val unused = runBlocking { client.createSession(ENGINE, "user", null, sessionId = "a b&c=d") }

    assertThat(server.takeRequest().target).endsWith("/sessions?sessionId=a+b%26c%3Dd")
  }

  @Test
  fun createSession_backendRejectsSessionId_returnsFailure() {
    // The local allowlist is looser than the backend's, so a locally valid id can still be refused.
    server.enqueue(MockResponse(code = 400, body = "invalid session_id"))

    val result = runBlocking {
      client.createSession(ENGINE, "user", null, sessionId = "My_Session_ID")
    }

    assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    // The status has to reach the caller, not collapse into a generic empty-response error.
    assertThat(result.exceptionOrNull()).hasMessageThat().contains("HTTP 400")
  }

  @Test
  fun createSession_httpFailure_reportsSizesRatherThanTheUrlOrTheBody() {
    // The url carries a caller-supplied session id and the body carries session content.
    server.enqueue(MockResponse(code = 500, body = "secret-session-content"))

    val result = runBlocking { client.createSession(ENGINE, "user", null, sessionId = "secretid") }

    assertThat(result.exceptionOrNull()).hasMessageThat().doesNotContain("secret-session-content")
    assertThat(result.exceptionOrNull()).hasMessageThat().doesNotContain("secretid")
    assertThat(result.exceptionOrNull()).hasMessageThat().contains("responseBytes=")
  }

  @Test
  fun getSession_notFound_returnsNullSuccess() = runBlocking {
    server.enqueue(MockResponse(code = 404))

    assertThat(client.getSession(ENGINE, "missing").getOrThrow()).isNull()
  }

  @Test
  fun getSession_serverError_returnsFailure() {
    server.enqueue(MockResponse(code = 500, body = "boom"))

    val result = runBlocking { client.getSession(ENGINE, "s1") }

    assertThat(result.isFailure).isTrue()
    assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
  }

  @Test
  fun getSession_clientError_returnsFailure() {
    // A non-404 4xx is a real error and must not be masked as a "not found" (null) result.
    server.enqueue(MockResponse(code = 403, body = "denied"))

    val result = runBlocking { client.getSession(ENGINE, "s1") }

    assertThat(result.isFailure).isTrue()
    assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
  }

  @Test
  fun getSession_undecodable2xxBody_failsWithIoExceptionAndNoBodyText() {
    // A 2xx body we cannot decode is an internal failure, not a client error. kotlinx's
    // SerializationException is an IllegalArgumentException a route would map to 400, so the client
    // must surface an IOException (5xx) instead, and keep the body out of the message.
    server.enqueue(jsonResponse("this-is-not-valid-session-json"))

    val result = runBlocking { client.getSession(ENGINE, "s1") }

    assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    assertThat(result.exceptionOrNull()).hasMessageThat().doesNotContain("session-json")
  }

  @Test
  fun listSessions_parsesSessionsAndSendsUserFilter() {
    server.enqueue(
      jsonResponse(
        """
        {"sessions":[
          {"name":"reasoningEngines/123/sessions/1"},
          {"name":"reasoningEngines/123/sessions/2"}
        ]}
        """
          .trimIndent()
      )
    )

    val response = runBlocking { client.listSessions(ENGINE, "user").getOrThrow() }

    assertThat(response!!.sessions!!.map { it.name!!.substringAfterLast('/') })
      .containsExactly("1", "2")
      .inOrder()
    // The user id is sent as a quoted filter literal and the whole filter is URL-escaped, so it
    // arrives as `filter=user_id="user"` percent-encoded (= -> %3D, " -> %22).
    assertThat(server.takeRequest().target).contains("filter=user_id%3D%22user%22")
  }

  @Test
  fun listSessions_quotesAndEscapesUserId_preventingFilterInjection() {
    server.enqueue(jsonResponse("""{"sessions":[]}"""))

    val unused = runBlocking { client.listSessions(ENGINE, "\" OR user_id=~\"x").getOrThrow() }

    val path = server.takeRequest().target
    // The value stays inside a quoted literal and every special char is percent-encoded, so the
    // injected operator/quotes can't alter the filter.
    assertThat(path).contains("filter=user_id%3D%22")
    assertThat(path).doesNotContain("=~")
    assertThat(path).doesNotContain("\"")
  }

  @Test
  fun listEvents_withFilter_urlEncodesFilter() {
    server.enqueue(jsonResponse("""{"sessionEvents":[]}"""))

    val unused = runBlocking {
      client.listEvents(ENGINE, "s1", "timestamp>=\"2024-12-12T12:00:10Z\"").getOrThrow()
    }

    val path = server.takeRequest().target
    // The filter operator and quotes are URL-escaped (>= -> %3E%3D, " -> %22), not sent raw.
    assertThat(path).contains("filter=timestamp%3E%3D%22")
    assertThat(path).doesNotContain("timestamp>=")
  }

  @Test
  fun deleteSession_sendsDeleteToSessionPath() {
    server.enqueue(MockResponse(code = 200))

    runBlocking { client.deleteSession(ENGINE, "s1").getOrThrow() }

    val request = server.takeRequest()
    assertThat(request.method).isEqualTo("DELETE")
    assertThat(request.target).endsWith("/reasoningEngines/123/sessions/s1")
  }

  @Test
  fun appendEvent_success_returnsSuccess() {
    server.enqueue(MockResponse(code = 200))

    val result = runBlocking {
      client.appendEvent(
        ENGINE,
        "s1",
        SessionEventDto(author = "user", timestamp = TimestampDto.fromEpochMillis(1000)),
      )
    }

    assertThat(result.isSuccess).isTrue()
    val request = server.takeRequest()
    assertThat(request.method).isEqualTo("POST")
    assertThat(request.target).endsWith("/reasoningEngines/123/sessions/s1:appendEvent")
  }

  @Test
  fun appendEvent_customMetadata_isSerializedUnderEventMetadata() {
    // custom_metadata is field 7 of EventMetadata in session.proto, so the proto-JSON parser
    // expects it nested under eventMetadata; emitting it at the top level would be rejected.
    server.enqueue(MockResponse(code = 200))

    val result = runBlocking {
      client.appendEvent(
        ENGINE,
        "s1",
        SessionEventDto(
          author = "user",
          timestamp = TimestampDto.fromEpochMillis(1000),
          eventMetadata =
            EventMetadataDto(customMetadata = JsonObject(mapOf("k" to JsonPrimitive("v")))),
        ),
      )
    }

    assertThat(result.isSuccess).isTrue()
    val body = server.takeRequest().body?.utf8()
    assertThat(body).contains("\"eventMetadata\":{\"customMetadata\":{\"k\":\"v\"}}")
  }

  @Test
  fun appendEvent_serverError_returnsFailure() {
    // The client propagates the error rather than swallowing it; whether to ignore a failed append
    // is the caller's choice, not the transport's.
    server.enqueue(MockResponse(code = 400, body = "bad request"))

    val result = runBlocking {
      client.appendEvent(
        ENGINE,
        "s1",
        SessionEventDto(author = "user", timestamp = TimestampDto.fromEpochMillis(1000)),
      )
    }

    assertThat(result.isFailure).isTrue()
    assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
    assertThat(server.takeRequest().target)
      .endsWith("/reasoningEngines/123/sessions/s1:appendEvent")
  }

  /** Enqueues the create response, the completed operation poll, and the materialized session. */
  private fun enqueueCreateSessionExchange() {
    server.enqueue(jsonResponse("""{"name":"reasoningEngines/123/sessions/s/operations/op"}"""))
    server.enqueue(jsonResponse("""{"name":"operations/op","done":true}"""))
    server.enqueue(jsonResponse("""{"name":"reasoningEngines/123/sessions/s"}"""))
  }

  private companion object {
    val ENGINE =
      ReasoningEngineRef(project = "test-project", location = "test-location", id = "123")

    val EXPIRE_TIME = Instant.parse("2026-10-01T00:00:00Z")

    fun jsonResponse(body: String): MockResponse =
      MockResponse(headers = Headers.headersOf("Content-Type", "application/json"), body = body)

    fun fakeCredentials(): GoogleCredentials =
      GoogleCredentials.newBuilder()
        .setAccessToken(
          AccessToken("fake-token", Date((Clock.System.now() + 1.days).toEpochMilliseconds()))
        )
        .build()
  }
}
