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

import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.sessions.dto.ListEventsResponseDto
import com.google.adk.kt.sessions.dto.ListSessionsResponseDto
import com.google.adk.kt.sessions.dto.SessionDto
import com.google.adk.kt.sessions.dto.SessionEventDto
import com.google.adk.kt.sessions.dto.TimestampDto
import com.google.adk.kt.testing.SessionServiceAssertions
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.UsageMetadata
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking

/**
 * Unit tests for [VertexAiSessionService].
 *
 * These exercise the service-level logic (engine resolution, DTO-to-domain mapping, event
 * filtering/sorting, the append-event write-through and error propagation) against a mocked
 * [VertexAiSessionsClient], so no HTTP transport is involved. The transport itself is covered by
 * `VertexAiSessionsClientTest`.
 */
@RunWith(JUnit4::class)
class VertexAiSessionServiceTest {

  private fun service(client: VertexAiSessionsClient, sessionTtl: Duration? = null) =
    VertexAiSessionService(
      client,
      project = PROJECT,
      location = LOCATION,
      reasoningEngineId = ENGINE_ID,
      sessionTtl = sessionTtl,
    )

  /** A client that accepts any create call, for asserting what the service forwarded. */
  private fun expiringSessionClient() =
    mock<VertexAiSessionsClient> {
      onBlocking {
        createSession(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
      } doReturn Result.success(SessionDto(name = "reasoningEngines/123/sessions/s"))
    }

  @Test
  fun addressesConfiguredEngineRegardlessOfAppName() = runTest {
    val client = expiringSessionClient()

    // The app name is only a label; the service always addresses the engine set at construction.
    val unused =
      service(client).createSession(SessionKey("any-label", "user", id = null), state = null)

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }
  }

  @Test
  fun constructor_blankReasoningEngineId_throws() {
    assertFailsWith<IllegalArgumentException> {
      VertexAiSessionService(
        mock<VertexAiSessionsClient>(),
        project = PROJECT,
        location = LOCATION,
        reasoningEngineId = "",
      )
    }
  }

  @Test
  fun constructor_resourceNameReasoningEngineId_throws() {
    // A full resource name is rejected: reasoningEngineId must be the bare numeric id, with project
    // and location passed separately.
    assertFailsWith<IllegalArgumentException> {
      VertexAiSessionService(
        mock<VertexAiSessionsClient>(),
        project = PROJECT,
        location = LOCATION,
        reasoningEngineId = "projects/p/locations/l/reasoningEngines/123",
      )
    }
  }

  @Test
  fun validateSessionId_rejectsPathEscapingIds() {
    for (bad in listOf("a/b", "..", "a?b", "a#b", "a b", "")) {
      assertFailsWith<IllegalArgumentException> { VertexAiSessionService.validateSessionId(bad) }
    }
  }

  @Test
  fun validateSessionId_acceptsAllowlistedIds() {
    // No exception for ids restricted to [A-Za-z0-9_-].
    VertexAiSessionService.validateSessionId("abc-123_XYZ")
  }

  @Test
  fun getSession_invalidSessionId_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service(mock<VertexAiSessionsClient>()).getSession(SessionKey("123", "user", "bad/id"))
    }
  }

  @Test
  fun appendEvent_invalidSessionId_throws() = runTest {
    val session = Session(SessionKey("123", "user", ".."))

    assertFailsWith<IllegalArgumentException> {
      service(mock<VertexAiSessionsClient>())
        .appendEvent(session, Event(author = "user", timestamp = 1000L))
    }
  }

  @Test
  fun appendEvent_seedEventWithoutInvocationId_isForwardedVerbatim(): Unit = runBlocking {
    // Guards the invariant: the store neither mints nor rewrites invocation_id; it forwards
    // whatever the event carries (see the route's withSeededInvocationId for where a seed is
    // stamped).
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn Result.success(Unit)
      }
    val session = Session(SessionKey("123", "user", "s1"))

    val unused =
      service(client)
        .appendEvent(session, Event(author = "user", invocationId = null, timestamp = 1000L))

    val captor = argumentCaptor<SessionEventDto>()
    verifyBlocking(client) { appendEvent(eq(ENGINE), eq("s1"), captor.capture()) }
    assertThat(captor.firstValue.invocationId.isNullOrBlank()).isTrue()
  }

  @Test
  fun appendEvent_eventWithInvocationId_isPreserved(): Unit = runBlocking {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn Result.success(Unit)
      }
    val session = Session(SessionKey("123", "user", "s1"))

    val unused =
      service(client)
        .appendEvent(session, Event(author = "user", invocationId = "inv-1", timestamp = 1000L))

    val captor = argumentCaptor<SessionEventDto>()
    verifyBlocking(client) { appendEvent(eq(ENGINE), eq("s1"), captor.capture()) }
    assertThat(captor.firstValue.invocationId).isEqualTo("inv-1")
  }

  @Test
  fun createSession_nullId_mintsId(): Unit = runBlocking {
    SessionServiceAssertions.createSessionMintsIdWhenAbsent(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun createSession_withInitialState_retainsState(): Unit = runBlocking {
    SessionServiceAssertions.createSessionRetainsInitialState(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun createSession_mapsClientResponse() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking {
          createSession(eq(ENGINE), eq("user"), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        } doReturn
          Result.success(
            SessionDto(
              name = "reasoningEngines/123/sessions/session-1",
              updateTime = "2024-12-12T12:12:12Z",
              sessionState = JsonObject(mapOf("k" to JsonPrimitive("v"))),
            )
          )
      }

    val session =
      service(client).createSession(SessionKey("123", "user", id = null), mapOf("k" to "v"))

    assertThat(session.key.id).isEqualTo("session-1")
    assertThat(session.key.appName).isEqualTo("123")
    assertThat(session.key.userId).isEqualTo("user")
    assertThat(session.state["k"]).isEqualTo("v")
  }

  @Test
  fun createSession_clientFails_propagates() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking {
          createSession(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        } doReturn Result.failure(IOException("boom"))
      }

    assertFailsWith<IOException> {
      service(client).createSession(SessionKey("123", "user", id = null), state = null)
    }
  }

  @Test
  fun createSession_ttl_forwardsTtlOnly() {
    val client = expiringSessionClient()

    runBlocking {
      val unused =
        service(client).createSession(SessionKey("123", "user", id = null), ttl = 24.hours)
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), eq(24.hours), eq(null), anyOrNull())
    }
  }

  @Test
  fun createSession_expireTime_forwardsExpireTimeOnly() {
    val client = expiringSessionClient()
    val expiry = Instant.parse("2026-10-01T00:00:00Z")

    runBlocking {
      val unused =
        service(client).createSession(SessionKey("123", "user", id = null), expireTime = expiry)
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), eq(null), eq(expiry), anyOrNull())
    }
  }

  @Test
  fun createSession_noExpiration_forwardsNeither() {
    val client = expiringSessionClient()

    // The SessionService overload must not invent an expiration of its own.
    runBlocking {
      val unused = service(client).createSession(SessionKey("123", "user", id = null))
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), eq(null), eq(null), anyOrNull())
    }
  }

  @Test
  fun createSession_ttlAndExpireTime_throwsWithoutCallingBackend() {
    val client = expiringSessionClient()

    assertFailsWith<IllegalArgumentException> {
      runBlocking {
        service(client)
          .createSession(
            SessionKey("123", "user", id = null),
            ttl = 24.hours,
            expireTime = Instant.parse("2026-10-01T00:00:00Z"),
          )
      }
    }
    verifyBlocking(client, never()) {
      createSession(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }
  }

  @Test
  fun createSession_serviceTtl_appliedThroughSessionServiceInterface() {
    val client = expiringSessionClient()
    // The runner and the web server create sessions through the interface, where the per-call
    // overload is unreachable, so the configured default has to reach them.
    val sessionService: SessionService = service(client, sessionTtl = 24.hours)

    runBlocking {
      val unused = sessionService.createSession(SessionKey("123", "user", id = null))
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), eq(24.hours), eq(null), anyOrNull())
    }
  }

  @Test
  fun createSession_perCallTtl_overridesServiceTtl() {
    val client = expiringSessionClient()

    runBlocking {
      val unused =
        service(client, sessionTtl = 24.hours)
          .createSession(SessionKey("123", "user", id = null), ttl = 48.hours)
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), eq(48.hours), eq(null), anyOrNull())
    }
  }

  @Test
  fun createSession_perCallExpireTime_suppressesServiceTtl() {
    val client = expiringSessionClient()
    val expiry = Instant.parse("2026-10-01T00:00:00Z")

    // Both arms are a single wire choice, so the default must not ride along with expireTime.
    runBlocking {
      val unused =
        service(client, sessionTtl = 24.hours)
          .createSession(SessionKey("123", "user", id = null), expireTime = expiry)
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), eq(null), eq(expiry), anyOrNull())
    }
  }

  @Test
  fun createSession_keyId_forwardedAsSessionId() {
    val client = expiringSessionClient()

    val session = runBlocking {
      service(client).createSession(SessionKey("123", "user", id = "my-session"))
    }

    // The backend is authoritative: the returned session carries its id, not the requested one.
    assertThat(session.key.id).isEqualTo("s")
    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), anyOrNull(), anyOrNull(), eq("my-session"))
    }
  }

  @Test
  fun createSession_noKeyId_forwardsNullSessionId() {
    val client = expiringSessionClient()

    runBlocking {
      val unused = service(client).createSession(SessionKey("123", "user", id = null))
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), anyOrNull(), anyOrNull(), eq(null))
    }
  }

  @Test
  fun createSession_emptyKeyId_forwardsNullSessionId() {
    val client = expiringSessionClient()

    // An empty id means the same as an absent one: let the backend generate it.
    runBlocking {
      val unused = service(client).createSession(SessionKey("123", "user", id = ""))
    }

    verifyBlocking(client) {
      createSession(eq(ENGINE), eq("user"), anyOrNull(), anyOrNull(), anyOrNull(), eq(null))
    }
  }

  @Test
  fun createSession_invalidKeyId_throwsWithoutCallingBackend() {
    val client = expiringSessionClient()

    // Whitespace is not empty, so it reaches the allowlist and is rejected there.
    for (bad in listOf("bad/id", "   ")) {
      assertFailsWith<IllegalArgumentException> {
        runBlocking {
          val unused = service(client).createSession(SessionKey("123", "user", id = bad))
        }
      }
    }
    verifyBlocking(client, never()) {
      createSession(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }
  }

  @Test
  fun constructor_sessionTtlBelowOneSecond_throws() {
    for (bad in listOf(Duration.ZERO, (-1).seconds, 500.milliseconds)) {
      assertFailsWith<IllegalArgumentException> {
        service(mock<VertexAiSessionsClient>(), sessionTtl = bad)
      }
    }
  }

  @Test
  fun createSession_ttlBelowOneSecond_throwsWithoutCallingBackend() {
    val client = expiringSessionClient()

    // 500ms is positive but truncates to "0s" on the wire, so it must be rejected too.
    for (bad in listOf(Duration.ZERO, (-1).seconds, 500.milliseconds)) {
      assertFailsWith<IllegalArgumentException> {
        runBlocking {
          service(client).createSession(SessionKey("123", "user", id = null), ttl = bad)
        }
      }
    }
    verifyBlocking(client, never()) {
      createSession(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }
  }

  @Test
  fun getSession_notFound_returnsNull() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("missing")) } doReturn
          Result.success<SessionDto?>(null)
      }

    assertThat(service(client).getSession(SessionKey("123", "user", "missing"))).isNull()
  }

  @Test
  fun getSession_clientFails_propagates() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(any(), any()) } doReturn Result.failure(IOException("boom"))
      }

    assertFailsWith<IOException> { service(client).getSession(SessionKey("123", "user", "s1")) }
  }

  @Test
  fun getSession_numRecentEvents_returnsMostRecentSorted() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(
            SessionDto(
              name = "reasoningEngines/123/sessions/s1",
              userId = "user",
              updateTime = "2024-12-12T12:00:30Z",
            )
          )
        onBlocking { listEvents(eq(ENGINE), eq("s1"), anyOrNull()) } doReturn
          Result.success(
            ListEventsResponseDto(
              sessionEvents =
                listOf(eventDto("e3", 3000), eventDto("e1", 1000), eventDto("e2", 2000))
            )
          )
      }

    val session =
      service(client)
        .getSession(SessionKey("123", "user", "s1"), GetSessionConfig(numRecentEvents = 2))

    assertThat(session!!.events.map { it.id }).containsExactly("e2", "e3").inOrder()
  }

  @Test
  fun getSession_numRecentEventsZero_skipsListEventsAndKeepsState() {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(
            SessionDto(
              name = "reasoningEngines/123/sessions/s1",
              userId = "user",
              updateTime = "2024-12-12T12:00:30Z",
              sessionState = JsonObject(mapOf("k" to JsonPrimitive("v"))),
            )
          )
      }

    val session = runBlocking {
      service(client)
        .getSession(SessionKey("123", "user", "s1"), GetSessionConfig(numRecentEvents = 0))
    }

    assertThat(session).isNotNull()
    assertThat(session!!.events).isEmpty()
    assertThat(session.state).containsEntry("k", "v")
    verifyBlocking(client, never()) { listEvents(any(), any(), anyOrNull()) }
  }

  @Test
  fun getSession_numRecentEventsZeroWithAfterTimestamp_skipsListEvents() {
    val threshold = Instant.parse("2024-12-12T12:00:10Z")
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "user"))
      }

    val session = runBlocking {
      service(client)
        .getSession(
          SessionKey("123", "user", "s1"),
          GetSessionConfig(numRecentEvents = 0, afterTimestamp = threshold),
        )
    }

    assertThat(session).isNotNull()
    assertThat(session!!.events).isEmpty()
    verifyBlocking(client, never()) { listEvents(any(), any(), anyOrNull()) }
  }

  @Test
  fun getSession_numRecentEventsZeroWrongUser_returnsNullWithoutListingEvents() {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "other"))
      }

    val session = runBlocking {
      service(client)
        .getSession(SessionKey("123", "user", "s1"), GetSessionConfig(numRecentEvents = 0))
    }

    assertThat(session).isNull()
    verifyBlocking(client, never()) { listEvents(any(), any(), anyOrNull()) }
  }

  @Test
  fun getSession_afterTimestamp_passesInclusiveServerFilter() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "user"))
        onBlocking { listEvents(eq(ENGINE), eq("s1"), anyOrNull()) } doReturn
          Result.success(ListEventsResponseDto())
      }
    val threshold = Instant.parse("2024-12-12T12:00:10Z")

    val unused =
      service(client)
        .getSession(SessionKey("123", "user", "s1"), GetSessionConfig(afterTimestamp = threshold))

    verifyBlocking(client) { listEvents(eq(ENGINE), eq("s1"), eq("timestamp>=\"$threshold\"")) }
  }

  @Test
  fun getSession_numRecentEventsAndAfterTimestamp_appliesBothFilters() = runTest {
    val threshold = Instant.parse("2024-12-12T12:00:10Z")
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "user"))
        // Server returns events >= threshold; client trims to 2 most recent.
        onBlocking { listEvents(eq(ENGINE), eq("s1"), anyOrNull()) } doReturn
          Result.success(
            ListEventsResponseDto(
              sessionEvents =
                listOf(eventDto("e2", 2000), eventDto("e3", 3000), eventDto("e4", 4000))
            )
          )
      }

    val session =
      service(client)
        .getSession(
          SessionKey("123", "user", "s1"),
          GetSessionConfig(numRecentEvents = 2, afterTimestamp = threshold),
        )

    // afterTimestamp is sent to the server even with numRecentEvents set; both apply.
    verifyBlocking(client) { listEvents(eq(ENGINE), eq("s1"), eq("timestamp>=\"$threshold\"")) }
    assertThat(session!!.events.map { it.id }).containsExactly("e3", "e4").inOrder()
  }

  @Test
  fun getSession_missingId_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service(mock<VertexAiSessionsClient>()).getSession(SessionKey("123", "user", id = null))
    }
  }

  @Test
  fun getSession_matchingUser_returnsSession() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "user"))
        onBlocking { listEvents(eq(ENGINE), eq("s1"), anyOrNull()) } doReturn
          Result.success(ListEventsResponseDto())
      }

    val session = service(client).getSession(SessionKey("123", "user", "s1"))

    assertThat(session).isNotNull()
    assertThat(session!!.key.userId).isEqualTo("user")
  }

  @Test
  fun getSession_wrongUser_returnsNull() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "owner"))
      }

    val session = service(client).getSession(SessionKey("123", "attacker", "s1"))

    assertThat(session).isNull()
    verifyBlocking(client, never()) { listEvents(any(), any(), anyOrNull()) }
  }

  @Test
  fun getSession_afterCreate_returnsSession(): Unit = runBlocking {
    SessionServiceAssertions.createdSessionIsRetrievable(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun getSession_unknownId_returnsNull(): Unit = runBlocking {
    SessionServiceAssertions.getUnknownSessionReturnsNull(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun listSessions_mapsClientResponse() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { listSessions(eq(ENGINE), eq("user")) } doReturn
          Result.success(
            ListSessionsResponseDto(
              sessions =
                listOf(
                  SessionDto(name = "reasoningEngines/123/sessions/1"),
                  SessionDto(name = "reasoningEngines/123/sessions/2"),
                )
            )
          )
      }

    val response = service(client).listSessions("123", "user")

    assertThat(response.sessions.map { it.key.id }).containsExactly("1", "2").inOrder()
  }

  @Test
  fun listSessions_usesBackendUserId() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { listSessions(eq(ENGINE), eq("user1")) } doReturn
          Result.success(
            ListSessionsResponseDto(
              sessions =
                listOf(SessionDto(name = "reasoningEngines/123/sessions/3", userId = "user2"))
            )
          )
      }

    val response = service(client).listSessions("123", "user1")

    assertThat(response.sessions.single().key.userId).isEqualTo("user2")
  }

  @Test
  fun listSessions_clientReturnsNull_returnsEmpty() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { listSessions(any(), any()) } doReturn
          Result.success<ListSessionsResponseDto?>(null)
      }

    assertThat(service(client).listSessions("123", "user").sessions).isEmpty()
  }

  @Test
  fun listSessions_includesCreatedSession(): Unit = runBlocking {
    SessionServiceAssertions.listSessionsReturnsUsersSessions(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun listSessions_unknownUser_isEmpty(): Unit = runBlocking {
    SessionServiceAssertions.listSessionsIsEmptyForUnknownUser(
      service(FakeVertexAiSessionsClient())
    )
  }

  @Test
  fun listEvents_returnsAppendsInOrder(): Unit = runBlocking {
    SessionServiceAssertions.listEventsReturnsAppendsInOrder(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun listEvents_missingSession_returnsEmpty(): Unit = runBlocking {
    SessionServiceAssertions.listEventsIsEmptyForUnknownSession(
      service(FakeVertexAiSessionsClient())
    )
  }

  @Test
  fun listEvents_returnsEventsInServerOrder() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { listEvents(eq(ENGINE), eq("s1"), anyOrNull()) } doReturn
          Result.success(
            ListEventsResponseDto(
              sessionEvents =
                listOf(eventDto("e2", 2000), eventDto("e3", 3000), eventDto("e1", 1000))
            )
          )
      }

    val response = service(client).listEvents(SessionKey("123", "user", "s1"))

    // listEvents does not re-sort; it returns events in the order the server sent them.
    assertThat(response.events.map { it.id }).containsExactly("e2", "e3", "e1").inOrder()
  }

  @Test
  fun deleteSession_removesSession(): Unit = runBlocking {
    SessionServiceAssertions.deleteRemovesSession(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun deleteSession_unknownId_isNoOp(): Unit = runBlocking {
    SessionServiceAssertions.deleteUnknownSessionIsNoOp(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun deleteSession_ownerMatches_delegatesToClient() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "user"))
        onBlocking { deleteSession(any(), any()) } doReturn Result.success(Unit)
      }

    service(client).deleteSession(SessionKey("123", "user", "s1"))

    verifyBlocking(client) { deleteSession(eq(ENGINE), eq("s1")) }
  }

  @Test
  fun deleteSession_wrongUser_deniedAndNotDeleted() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn
          Result.success(SessionDto(name = "reasoningEngines/123/sessions/s1", userId = "owner"))
        onBlocking { deleteSession(any(), any()) } doReturn Result.success(Unit)
      }

    val error =
      assertFailsWith<SecurityException> {
        service(client).deleteSession(SessionKey("123", "attacker", "s1"))
      }
    assertThat(error).hasMessageThat().doesNotContain("attacker")
    assertThat(error).hasMessageThat().doesNotContain("s1")
    verifyBlocking(client, never()) { deleteSession(any(), any()) }
  }

  @Test
  fun deleteSession_missingSession_isNoOp() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { getSession(eq(ENGINE), eq("s1")) } doReturn Result.success<SessionDto?>(null)
      }

    service(client).deleteSession(SessionKey("123", "user", "s1"))

    verifyBlocking(client, never()) { deleteSession(any(), any()) }
  }

  @Test
  fun deleteSession_missingId_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service(mock<VertexAiSessionsClient>()).deleteSession(SessionKey("123", "user", id = null))
    }
  }

  @Test
  fun appendEvent_tempKey_visibleInInvocationButNotPersisted(): Unit = runBlocking {
    SessionServiceAssertions.tempStateVisibleInInvocationButNotPersisted(
      service(FakeVertexAiSessionsClient())
    )
  }

  @Test
  fun appendEvent_tempKey_trimmedFromReturnedEvent(): Unit = runBlocking {
    SessionServiceAssertions.tempStateTrimmedFromReturnedEvent(
      service(FakeVertexAiSessionsClient())
    )
  }

  @Test
  fun appendEvent_tempKeyRemoved_reflectedOnLiveSession(): Unit = runBlocking {
    SessionServiceAssertions.tempStateRemovalReflectedOnLiveSession(
      service(FakeVertexAiSessionsClient())
    )
  }

  @Test
  fun appendEvent_sessionScopedKey_isPersisted(): Unit = runBlocking {
    SessionServiceAssertions.appendPersistsSessionScopedState(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun appendEvent_credentialInState_keepsItsSecrets(): Unit = runBlocking {
    SessionServiceAssertions.appendPersistsCredentialSecretsInState(
      service(FakeVertexAiSessionsClient())
    )
  }

  @Test
  fun appendEvent_removedSentinel_deletesKey(): Unit = runBlocking {
    SessionServiceAssertions.appendRemovesStateWithSentinel(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun appendEvent_syncsCallerSession(): Unit = runBlocking {
    SessionServiceAssertions.appendSyncsCallerSession(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun appendEvent_appAndUserScopedKeys_roundTripWithinSession(): Unit = runBlocking {
    val client = FakeVertexAiSessionsClient()
    val session = service(client).createSession(SessionKey("123", "user", id = null))
    val unused =
      service(client)
        .appendEvent(
          session,
          Event(
            author = "agent",
            timestamp = 1000L,
            actions =
              EventActions(
                stateDelta = mutableMapOf<String, Any>("app:shared" to "v", "user:pref" to "w")
              ),
          ),
        )

    // Vertex has no app:/user: scope, so these persist as plain session state and round-trip.
    val reloaded = service(client).getSession(session.key)
    assertThat(reloaded).isNotNull()
    assertThat(reloaded!!.state["app:shared"]).isEqualTo("v")
    assertThat(reloaded.state["user:pref"]).isEqualTo("w")
  }

  @Test
  fun appendEvent_appAndUserScopedKeys_notSharedAcrossSessions(): Unit = runBlocking {
    val client = FakeVertexAiSessionsClient()
    val writer = service(client).createSession(SessionKey("123", "user", id = null))
    val unused =
      service(client)
        .appendEvent(
          writer,
          Event(
            author = "agent",
            timestamp = 1000L,
            actions =
              EventActions(
                stateDelta = mutableMapOf<String, Any>("app:shared" to "v", "user:pref" to "w")
              ),
          ),
        )

    // Vertex has no app:/user: scope, so unlike InMemory/Room they are not shared across sessions.
    val other = service(client).createSession(SessionKey("123", "user", id = null))
    val reloaded = service(client).getSession(other.key)
    assertThat(reloaded).isNotNull()
    assertThat(reloaded!!.state.containsKey("app:shared")).isFalse()
    assertThat(reloaded.state.containsKey("user:pref")).isFalse()
  }

  @Test
  fun appendEvent_thenGetSession_keepsFieldsTheApiDrops(): Unit = runBlocking {
    val service = service(FakeVertexAiSessionsClient())
    val session = service.createSession(SessionKey("123", "user", id = null))
    val event =
      Event(
        id = "client-event-id",
        invocationId = "inv-1",
        author = "agent",
        timestamp = 1_700_000_000_123L,
        usageMetadata = UsageMetadata(totalTokenCount = 12),
        customMetadata = mapOf("k" to "v"),
        actions =
          EventActions(
            transferToAgent = "other",
            endOfAgent = true,
            requestedToolConfirmations =
              mutableMapOf("call-1" to ToolConfirmation(confirmed = false, hint = "ok?")),
            agentState = TypedData.MapValue(mapOf("step" to TypedData.IntValue(2))),
          ),
      )

    val unused = service.appendEvent(session, event)
    val reloaded = service.getSession(session.key)!!.events.single()

    assertThat(reloaded).isEqualTo(event)
  }

  @Test
  fun appendEvent_nonPartial_writesThroughAndUpdatesSession() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn Result.success(Unit)
      }
    val session = Session(SessionKey("123", "user", "s1"))
    val event =
      Event(
        author = "user",
        timestamp = 1000L,
        content = userMessage("hi"),
        actions = EventActions(stateDelta = mutableMapOf<String, Any>("k" to "v")),
      )

    val returned = service(client).appendEvent(session, event)

    assertThat(returned).isEqualTo(event)
    verifyBlocking(client) { appendEvent(eq(ENGINE), eq("s1"), any()) }
    // super.appendEvent keeps the in-memory session in sync.
    assertThat(session.events).contains(event)
    assertThat(session.state["k"]).isEqualTo("v")
  }

  @Test
  fun appendEvent_partial_notWrittenRemotelyOrInMemory() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn Result.success(Unit)
      }
    val session = Session(SessionKey("123", "user", "s1"))
    val event = Event(author = "user", partial = true, timestamp = 1000L)

    val returned = service(client).appendEvent(session, event)

    // Diverging from Python (which posts partials to the backend), Vertex now matches the base
    // service, InMemory, Room, and ADK Go: a partial event is a no-op passthrough, neither posted
    // remotely nor applied in-memory.
    assertThat(returned).isSameInstanceAs(event)
    verifyBlocking(client, never()) { appendEvent(any(), any(), any()) }
    assertThat(session.events).isEmpty()
  }

  @Test
  fun appendEvent_partial_isNotPersisted(): Unit = runBlocking {
    SessionServiceAssertions.appendPartialNotPersisted(service(FakeVertexAiSessionsClient()))
  }

  @Test
  fun appendEvent_clientFails_propagates() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn
          Result.failure(IOException("append failed"))
      }
    val session = Session(SessionKey("123", "user", "s1"))

    assertFailsWith<IOException> {
      service(client).appendEvent(session, Event(author = "user", timestamp = 1000L))
    }
  }

  @Test
  fun appendEvent_clientFails_appliesNoNonTempStateAndAppendsNoEvent() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn
          Result.failure(IOException("append failed"))
      }
    val session = Session(SessionKey("123", "user", "s1"))
    val event =
      Event(
        author = "agent",
        timestamp = 1000L,
        actions = EventActions(stateDelta = mutableMapOf<String, Any>("k" to "v")),
      )

    assertFailsWith<IOException> { service(client).appendEvent(session, event) }

    // A failed remote append applies no persistent state and appends no event (super never runs).
    assertThat(session.events).isEmpty()
    assertThat(session.state).doesNotContainKey("k")
  }

  @Test
  fun appendEvent_clientFails_stillAppliesTempState() = runTest {
    val client =
      mock<VertexAiSessionsClient> {
        onBlocking { appendEvent(any(), any(), any()) } doReturn
          Result.failure(IOException("append failed"))
      }
    val session = Session(SessionKey("123", "user", "s1"))
    val event =
      Event(
        author = "agent",
        timestamp = 1000L,
        actions = EventActions(stateDelta = mutableMapOf<String, Any>("temp:k" to "v")),
      )

    assertFailsWith<IOException> { service(client).appendEvent(session, event) }

    // `temp:` state is applied before the post (matching Python), so it survives a failed append;
    // the event itself is still not appended, since super never runs.
    assertThat(session.state["temp:k"]).isEqualTo("v")
    assertThat(session.events).isEmpty()
  }

  private companion object {
    const val PROJECT = "test-project"
    const val LOCATION = "test-location"
    const val ENGINE_ID = "123"
    val ENGINE = ReasoningEngineRef(PROJECT, LOCATION, ENGINE_ID)

    fun eventDto(id: String, epochMillis: Long): SessionEventDto =
      SessionEventDto(
        name = "reasoningEngines/123/sessions/s1/events/$id",
        author = "agent",
        timestamp = TimestampDto.fromEpochMillis(epochMillis),
      )
  }
}
