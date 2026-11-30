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

@file:OptIn(ExperimentalAuthApi::class)

package com.google.adk.kt.sessions

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.testing.capturingLogs
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

// The warning is reported once per type for the whole process, so each test uses its own type.
private data class WarnedProfile(val note: String)

private data class NestedProfile(val note: String)

private data class TempProfile(val note: String)

private data class RepeatedProfile(val note: String)

private data class StoredProfile(val note: String)

private data class FirstProfile(val note: String)

private data class SecondProfile(val note: String)

private data class SeedProfile(val note: String)

private data class CollidingProfile(val note: String)

private data class ArgsProfile(val note: String)

private data class MetadataProfile(val note: String)

private data class AnswerProfile(val note: String)

private data class ToolArgsProfile(val note: String)

private data class ToolResponseProfile(val note: String)

class NonJsonStateWarningTest {

  private val service = InMemorySessionService()

  @Test
  fun appendEvent_nonJsonValue_warnsWithTheTypeOnly(): Unit = runBlocking {
    val records = appendCapturing(mapOf(SECRET_KEY to WarnedProfile(SECRET)))

    val message = records.single().message
    assertThat(message).contains("WarnedProfile")
    assertThat(message).doesNotContain(SECRET)
    assertThat(message).doesNotContain(SECRET_KEY)
  }

  @Test
  fun appendEvent_nonJsonValueNestedInAMap_warns(): Unit = runBlocking {
    val records = appendCapturing(mapOf("k" to mapOf("inner" to listOf(NestedProfile(SECRET)))))

    assertThat(records.single().message).contains("NestedProfile")
  }

  @Test
  fun appendEvent_jsonValues_doNotWarn(): Unit = runBlocking {
    val records =
      appendCapturing(
        mapOf(
          "text" to "a",
          "number" to 1,
          "fraction" to 1.5,
          "flag" to true,
          "map" to mapOf("k" to listOf(1L, "x", null)),
          "removed" to State.REMOVED,
          "json" to JsonPrimitive(2),
          "content" to Content(role = "user", parts = listOf(Part(text = "hi"))),
          "schema" to Schema(type = Type.STRING),
          "credential" to AuthCredential.ApiKey(Secret(SECRET)),
        )
      )

    assertThat(records).isEmpty()
  }

  @Test
  fun appendEvent_tempKey_doesNotWarn(): Unit = runBlocking {
    val records = appendCapturing(mapOf("${State.TEMP_PREFIX}scratch" to TempProfile(SECRET)))

    assertThat(records).isEmpty()
  }

  @Test
  fun appendEvent_nonFiniteNumber_warns(): Unit = runBlocking {
    val records = appendCapturing(mapOf("k" to Float.NaN))

    assertThat(records.single().message).contains("non-finite Float")
  }

  @Test
  fun appendEvent_nonStrictJsonElement_warns(): Unit = runBlocking {
    val records = appendCapturing(mapOf("k" to JsonPrimitive(Double.NaN)))

    assertThat(records.single().message).contains("non-strict JsonElement")
  }

  @Test
  fun appendEvent_twoNonJsonTypesInOneValue_warnsForEach(): Unit = runBlocking {
    val first = appendCapturing(mapOf("a" to FirstProfile("a")))
    val both = appendCapturing(mapOf("b" to listOf(FirstProfile("b"), SecondProfile("b"))))

    assertThat(first.single().message).contains("FirstProfile")
    assertThat(both.single().message).contains("SecondProfile")
  }

  @Test
  fun createSession_nonJsonSeedValue_warns(): Unit = runBlocking {
    val records =
      capturingLogs(LOGGER, Level.WARNING) {
          service.createSession(
            SessionKey("app", "user", null),
            mapOf("${State.USER_PREFIX}seed" to SeedProfile(SECRET)),
          )
        }
        .second

    assertThat(records.single().message).contains("SeedProfile")
    assertThat(records.single().message).doesNotContain(SECRET)
  }

  @Test
  fun createSession_nonJsonValueUnderAKeyAnotherScopeShares_warns(): Unit = runBlocking {
    val records =
      capturingLogs(LOGGER, Level.WARNING) {
          service.createSession(
            SessionKey("app", "user", null),
            mapOf("${State.APP_PREFIX}shared" to CollidingProfile(SECRET), "shared" to "text"),
          )
        }
        .second

    assertThat(records.single().message).contains("CollidingProfile")
  }

  @Test
  fun appendEvent_nonJsonValueInsideContentFunctionArgs_warns(): Unit = runBlocking {
    val content =
      Content(
        role = "model",
        parts =
          listOf(
            Part(functionCall = FunctionCall(name = "f", args = mapOf("x" to ArgsProfile("a"))))
          ),
      )

    val records = appendCapturing(mapOf("content" to content))

    assertThat(records.single().message).contains("ArgsProfile")
  }

  @Test
  fun appendEvent_nonJsonValueInsideContentPartMetadata_warns(): Unit = runBlocking {
    val part = Part(text = "hi", partMetadata = mapOf("m" to MetadataProfile("a")))

    val records = appendCapturing(mapOf("content" to Content(role = "user", parts = listOf(part))))

    assertThat(records.single().message).contains("MetadataProfile")
  }

  @Test
  fun appendEvent_nonJsonValuesInsideOtherContentFields_warnForEach(): Unit = runBlocking {
    val parts =
      listOf(
        Part(
          functionResponse =
            FunctionResponse(name = "f", response = mapOf("r" to AnswerProfile("a")))
        ),
        Part(toolCall = ToolCall(args = mapOf("a" to ToolArgsProfile("a")))),
        Part(toolResponse = ToolResponse(response = mapOf("r" to ToolResponseProfile("a")))),
      )

    val records = appendCapturing(mapOf("content" to Content(role = "model", parts = parts)))

    val messages = records.map { it.message }.joinToString("\n")
    assertThat(records).hasSize(3)
    assertThat(messages).contains("AnswerProfile")
    assertThat(messages).contains("ToolArgsProfile")
    assertThat(messages).contains("ToolResponseProfile")
  }

  @Test
  fun appendEvent_sameTypeTwice_warnsOnce(): Unit = runBlocking {
    val first = appendCapturing(mapOf("a" to RepeatedProfile("a")))
    val second = appendCapturing(mapOf("b" to RepeatedProfile("b")))

    assertThat(first).hasSize(1)
    assertThat(second).isEmpty()
  }

  @Test
  fun appendEvent_nonJsonValue_stillStoresIt(): Unit = runBlocking {
    val session = service.createSession(SessionKey("app", "user", null))
    val profile = StoredProfile("a")

    val unused =
      service.appendEvent(
        session,
        Event(actions = EventActions(stateDelta = mutableMapOf("stored" to profile))),
      )

    assertThat(service.getSession(session.key)?.state?.get("stored")).isSameInstanceAs(profile)
  }

  private suspend fun appendCapturing(delta: Map<String, Any>): List<LogRecord> {
    val session = service.createSession(SessionKey("app", "user", null))
    return capturingLogs(LOGGER, Level.WARNING) {
        service.appendEvent(
          session,
          Event(actions = EventActions(stateDelta = delta.toMutableMap())),
        )
      }
      .second
  }

  companion object {
    // Session content that must never reach the log.
    private const val SECRET = "private-user-text"
    private const val SECRET_KEY = "private-state-key"
    private val LOGGER: String = NonJsonStateWarning::class.java.name
  }
}
