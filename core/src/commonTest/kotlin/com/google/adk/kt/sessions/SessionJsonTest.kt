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
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class, SecretAccess::class)
class SessionJsonTest {

  @Test
  fun encodeEvent_typedCredential_keepsItsSecretsWhereAdkJsonDoesNot() {
    val config =
      AuthConfig(
        AuthScheme.ApiKey(name = "X-Key", location = AuthScheme.ApiKey.Location.HEADER),
        rawAuthCredential = AuthCredential.ApiKey(Secret(SECRET)),
      )
    val event =
      Event(
        author = "agent",
        actions = EventActions(requestedAuthConfigs = mutableMapOf("call-1" to config)),
        timestamp = 1L,
      )

    val json = SessionJson.encodeEvent(event)

    assertTrue(SECRET in json)
    assertFalse(SECRET in adkJson.encodeToString(Event.serializer(), event))
    assertEquals(
      mapOf("call-1" to config),
      SessionJson.decodeEvent(json).actions.requestedAuthConfigs,
    )
  }

  @Test
  fun encodeEvent_removedSentinel_roundTrips() {
    val event =
      Event(
        author = "agent",
        actions = EventActions(stateDelta = mutableMapOf<String, Any>("k" to State.REMOVED)),
        timestamp = 1L,
      )

    val decoded = SessionJson.decodeEvent(SessionJson.encodeEvent(event))

    assertSame(State.REMOVED, decoded.actions.stateDelta["k"])
  }

  @Test
  fun encodeEvent_tempKeysInStateDelta_areOmittedWithoutMutatingCaller() {
    val event =
      Event(
        author = "agent",
        actions =
          EventActions(
            stateDelta =
              mutableMapOf(
                "kept" to "v",
                "app:temp:scoped" to "app-val",
                "temp:sign_in" to AuthCredential.ApiKey(Secret(SECRET)),
              )
          ),
        timestamp = 1L,
      )

    val json = SessionJson.encodeEvent(event)
    val decoded = SessionJson.decodeEvent(json)

    assertFalse(SECRET in json)
    assertEquals(
      mapOf<String, Any>("kept" to "v", "app:temp:scoped" to "app-val"),
      decoded.actions.stateDelta,
    )
    assertTrue("temp:sign_in" in event.actions.stateDelta)
  }

  @Test
  fun encodeEvent_typedCredential_keepsSecretInStateDeltaAndOutputAndStripsMetadataAndToolResult() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val result = FunctionResponse("f", mapOf("key" to credential))
    val event =
      Event(
        author = "agent",
        content = Content(parts = listOf(Part(functionResponse = result))),
        customMetadata = mapOf("key" to credential),
        output = mapOf("key" to credential),
        actions = EventActions().apply { stateDelta["key"] = credential },
        timestamp = 1L,
      )

    val decoded = SessionJson.decodeEvent(SessionJson.encodeEvent(event))

    val redacted = mapOf("key" to mapOf("authType" to "apiKey"))
    val preserved = mapOf<String, Any>("key" to mapOf("authType" to "apiKey", "apiKey" to SECRET))
    assertEquals(redacted, decoded.content!!.parts.single().functionResponse!!.response)
    assertEquals(redacted, decoded.customMetadata)
    assertEquals(preserved, decoded.output)
    assertEquals(preserved, decoded.actions.stateDelta)
  }

  @Test
  fun encodeEvent_doesNotMutateCaller() {
    val event =
      Event(
        author = "agent",
        actions = EventActions(stateDelta = mutableMapOf<String, Any>("k" to State.REMOVED)),
        timestamp = 1L,
      )

    val unused = SessionJson.encodeEvent(event)

    assertSame(State.REMOVED, event.actions.stateDelta["k"])
  }

  @Test
  fun encodeState_credentials_keepTheirSecretsAndDecodeAsPlainMaps() {
    // State keys of the form ADK derives for a stored credential.
    val derivedKey = "adk_apiKey_39c5e4ced628d031_"
    val state =
      mapOf<String, Any>(
        "typed" to AuthCredential.ApiKey(Secret(SECRET)),
        "plain" to mapOf("authType" to "apiKey", "apiKey" to SECRET),
        derivedKey to AuthCredential.ApiKey(Secret(SECRET)),
        "user:adk_apiKey_fedcba9876543210_" to SECRET,
      )

    val decoded = SessionJson.decodeState(SessionJson.encodeState(state))

    val credential = mapOf("authType" to "apiKey", "apiKey" to SECRET)
    assertEquals(
      mapOf<String, Any>(
        "typed" to credential,
        "plain" to credential,
        derivedKey to credential,
        "user:adk_apiKey_fedcba9876543210_" to SECRET,
      ),
      decoded,
    )
  }

  @Test
  fun encodeState_tempKey_leavesItOut() {
    // A temp: key lasts one invocation and can hold the user's sign-in reply.
    val state =
      mapOf<String, Any>("kept" to "v", "temp:sign_in" to AuthCredential.ApiKey(Secret(SECRET)))

    val json = SessionJson.encodeState(state)

    assertEquals(mapOf("kept" to "v"), SessionJson.decodeState(json))
    assertFalse(SECRET in json)
  }

  @Test
  fun encodeScopedState_keepsTempKeysAndDropsRemovedSentinel() {
    val state =
      mapOf<String, Any>("kept" to "v", "temp:scoped" to "val", "removed" to State.REMOVED)

    val json = SessionJson.encodeScopedState(state)

    assertEquals(mapOf("kept" to "v", "temp:scoped" to "val"), SessionJson.decodeState(json))
  }

  @Test
  fun encodeState_removedSentinel_leavesTheKeyOut() {
    val state = mapOf("kept" to "v", "removed" to State.REMOVED)

    assertEquals(mapOf("kept" to "v"), SessionJson.decodeState(SessionJson.encodeState(state)))
  }

  @Test
  fun decodeState_explicitNull_leavesTheKeyOut() {
    assertEquals(
      mapOf("kept" to "v"),
      SessionJson.decodeState("""{"kept": "v", "missing": null}"""),
    )
  }

  @Test
  fun decodeEvent_malformedJson_throwsWithoutQuotingIt() {
    val failure =
      assertFailsWith<IllegalArgumentException> {
        SessionJson.decodeEvent("""{"author": "agent", "x": "$SECRET"""")
      }

    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun decodeEvent_nullStateDeltaValue_throwsWithoutQuotingIt() {
    val failure =
      assertFailsWith<IllegalArgumentException> {
        SessionJson.decodeEvent(
          """{"author": "a", "actions": {"stateDelta": {"$SECRET": null}}, "timestamp": 1}"""
        )
      }

    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun decodeState_notAnObject_throwsWithoutQuotingIt() {
    val failure =
      assertFailsWith<IllegalArgumentException> { SessionJson.decodeState("[\"$SECRET\"]") }

    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun encodeState_nonFiniteNumberBesideSecret_throwsWithoutQuotingSecret() {
    val state =
      linkedMapOf<String, Any>(
        "cred" to AuthCredential.ApiKey(Secret(SECRET)),
        "bad_$SECRET" to Double.NaN,
      )

    val failure = assertFailsWith<IllegalArgumentException> { SessionJson.encodeState(state) }

    assertEquals(IllegalArgumentException::class, failure::class)
    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun encodeEvent_nonFiniteNumberBesideSecretInStateDelta_throwsWithoutQuotingSecret() {
    val event =
      Event(
        author = "agent",
        actions =
          EventActions(
            stateDelta =
              linkedMapOf<String, Any>(
                "cred" to AuthCredential.ApiKey(Secret(SECRET)),
                "bad_$SECRET" to Double.NaN,
              )
          ),
        timestamp = 1L,
      )

    val failure = assertFailsWith<IllegalArgumentException> { SessionJson.encodeEvent(event) }

    assertEquals(IllegalArgumentException::class, failure::class)
    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun encodeEvent_nonFiniteNumberUnderSecretKeyInContent_throwsWithoutQuotingKey() {
    val response = FunctionResponse("f", mapOf("k_$SECRET" to Double.NaN))
    val event =
      Event(
        author = "agent",
        content = Content(parts = listOf(Part(functionResponse = response))),
        timestamp = 1L,
      )

    val failure = assertFailsWith<IllegalArgumentException> { SessionJson.encodeEvent(event) }

    assertEquals(IllegalArgumentException::class, failure::class)
    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  companion object {
    private const val SECRET = "sentinel-secret-value"
  }
}
