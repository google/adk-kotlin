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

package com.google.adk.kt.runners

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.RequestCredentialArgs
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AbortEventsTest {

  @Test
  fun buildAbortEvents_danglingCall_isAnsweredWithAnErrorFromItsAuthor() {
    // Act
    val event = build(listOf(callEvent("agent", "call_1"))).single()

    // Assert
    assertEquals(INVOCATION, event.invocationId)
    assertEquals("agent", event.author)
    assertEquals(Role.USER, event.content?.role)
    assertEquals(INVOCATION_ABORTED, event.errorCode)
    assertEquals(ABORTED, event.errorMessage)
    val response = event.functionResponses().single()
    assertEquals("call_1" to "tool_call_1", response.id to response.name)
    assertEquals(mapOf("error" to ABORTED), response.response)
  }

  @Test
  fun buildAbortEvents_answeredAndIdLessCalls_areLeftAlone() {
    // Arrange
    val events = listOf(callEvent("agent", "call_1", "call_2", null), responseEvent("call_1"))

    // Act + Assert
    assertEquals(listOf(listOf("call_2")), responseIds(build(events)))
  }

  @Test
  fun buildAbortEvents_longRunningCall_isSealed() {
    // Arrange: only the runner keeps a call open; the builder seals every unanswered one.
    val events = listOf(callEvent("agent", "call_1", longRunning = setOf("call_1")))

    // Act + Assert
    assertEquals(listOf(listOf("call_1")), responseIds(build(events)))
  }

  @Test
  fun buildAbortEvents_everyUnansweredCallKeptOpen_returnsNothing() {
    // Arrange
    val events = listOf(callEvent("agent", "call_1", "call_2"), responseEvent("call_1"))

    // Act + Assert
    assertEquals(emptyList(), build(events, keepOpen = setOf("call_2")))
  }

  @Test
  fun buildAbortEvents_keptOpenCall_isLeftOutBesideASealedOne() {
    // Act
    val result = build(listOf(callEvent("agent", "call_1", "call_2")), keepOpen = setOf("call_1"))

    // Assert
    assertEquals(listOf(listOf("call_2")), responseIds(result))
  }

  @Test
  fun buildAbortEvents_callsOfOtherInvocations_areNotSealed() {
    // Arrange
    val events =
      listOf(callEvent("agent", "old_call", invocationId = "inv_0"), callEvent("agent", "call_1"))

    // Act + Assert
    assertEquals(listOf(listOf("call_1")), responseIds(build(events)))
  }

  @Test
  fun buildAbortEvents_calls_areGroupedByAuthorBranchAndScope() {
    // Arrange
    val events =
      listOf(
        callEvent("researcher", "call_a", branch = "root.researcher"),
        callEvent("researcher", "call_b", branch = "root.researcher"),
        callEvent("coder", "call_c", branch = "root.coder"),
        callEvent("coder", "call_d", branch = "root.coder", scope = "task_1"),
      )

    // Act
    val result = build(events)

    // Assert
    assertEquals(
      listOf(
        Triple("researcher", "root.researcher", null),
        Triple("coder", "root.coder", null),
        Triple("coder", "root.coder", "task_1"),
      ),
      result.map { Triple(it.author, it.branch, it.isolationScope) },
    )
    assertEquals(
      listOf(listOf("call_a", "call_b"), listOf("call_c"), listOf("call_d")),
      responseIds(result),
    )
  }

  @Test
  fun buildAbortEvents_callWithoutBranch_isAnsweredOnTheInvocationBranch() {
    // Act
    val event = build(listOf(callEvent("agent", "call_1")), branch = "root").single()

    // Assert
    assertEquals("agent" to "root", event.author to event.branch)
  }

  @Test
  fun buildAbortEvents_nothingUnanswered_returnsOneContentLessEventFromTheRoot() {
    // Arrange
    val events = listOf(callEvent("agent", "call_1"), responseEvent("call_1"))

    // Act
    val event = build(events, branch = "root").single()

    // Assert
    assertEquals("root_agent" to "root", event.author to event.branch)
    assertNull(event.content)
    assertEquals(INVOCATION_ABORTED, event.errorCode)
    assertEquals(ABORTED, event.errorMessage)
  }

  @Test
  fun isAbortEvent_onlyTheSealErrorCode_counts() {
    // Arrange
    val built = build(emptyList()) + build(listOf(callEvent("agent", "call_1")))

    // Act + Assert
    assertTrue(built.all { it.isAbortEvent })
    assertFalse(callEvent("agent", "call_1").isAbortEvent)
    assertFalse(
      Event(author = "agent", errorCode = "SAFETY", errorMessage = "blocked").isAbortEvent
    )
  }

  @Test
  fun buildAbortEvents_taskPausedOnItsQuestionAtTheEnd_sealsNothing() {
    // Arrange
    val question =
      Event(
        invocationId = INVOCATION,
        author = "task_worker",
        isolationScope = "call_1",
        content = Content(Role.MODEL, listOf(Part(text = "Which city?"))),
      )

    // Act + Assert
    assertEquals(emptyList(), build(listOf(callEvent("coordinator", "call_1"), question)))
  }

  @Test
  fun buildAbortEvents_finishedTaskAtTheEnd_sealsTheDelegation() {
    for (trailingEvent in listOf(false, true)) {
      // Arrange: a finished task is not paused, even with a later event in its scope.
      val finish =
        Event(
          invocationId = INVOCATION,
          author = "task_worker",
          isolationScope = "call_1",
          content =
            Content(
              Role.USER,
              listOf(
                Part(
                  functionResponse =
                    FunctionResponse(
                      id = "finish_1",
                      name = "finish_task",
                      response = mapOf("result" to "Task completed."),
                    )
                )
              ),
            ),
          actions = EventActions(skipSummarization = true),
        )
      val trailing =
        Event(invocationId = INVOCATION, author = "task_worker", isolationScope = "call_1")
      val events =
        listOf(callEvent("coordinator", "call_1"), finish) +
          if (trailingEvent) listOf(trailing) else emptyList()

      // Act + Assert
      assertEquals(listOf(listOf("call_1")), responseIds(build(events)), "trailing=$trailingEvent")
    }
  }

  @Test
  fun guardedCallIds_openConfirmation_guardsItAndTheCallItGates() {
    // Arrange
    val events =
      listOf(callEvent("agent", "pay_1"), confirmationEvent("confirm_1", gates = "pay_1"))

    // Act + Assert
    assertEquals(setOf("confirm_1", "pay_1"), guardedCallIds(events))
  }

  @Test
  fun guardedCallIds_answeredOrSealedInterrupt_guardsNothing() {
    // Arrange
    val confirmation = confirmationEvent("confirm_1", gates = "pay_1")
    val answered = Event(author = Role.USER, content = responses("confirm_1"))
    val sealed =
      Event(author = "agent", content = responses("confirm_1"), errorCode = INVOCATION_ABORTED)

    // Act + Assert
    assertEquals(emptySet(), guardedCallIds(listOf(confirmation, answered)))
    assertEquals(emptySet(), guardedCallIds(listOf(confirmation, sealed)))
  }

  @Test
  fun guardedCallIds_interruptOnAToolBranch_guardsTheCallsItsBranchNames() {
    // Arrange: a single-turn tool, called as `helper_1`, paused on a long-running call.
    val events =
      listOf(
        callEvent("root", "helper_1"),
        callEvent(
          "helper",
          "approve_1",
          branch = "root.helper@helper_1",
          longRunning = setOf("approve_1"),
        ),
      )

    // Act + Assert
    assertEquals(setOf("approve_1", "helper_1"), guardedCallIds(events))
  }

  @Test
  fun guardedCallIds_answerOnTheToolBranch_closesTheInterrupt() {
    // Arrange
    val events =
      listOf(
        callEvent(
          "helper",
          "approve_1",
          branch = "root.helper@helper_1",
          longRunning = setOf("approve_1"),
        ),
        Event(author = Role.USER, branch = "root.helper@approve_1", content = responses("other")),
      )

    // Act + Assert
    assertEquals(emptySet(), guardedCallIds(events))
  }

  @Test
  fun guardedCallIds_credentialRequestWithoutTheLongRunningMark_guardsTheCallItGates() {
    // Arrange: an older stored sign-in request may lack the mark.
    val request =
      Event(
        author = "agent",
        content =
          Content(
            Role.MODEL,
            listOf(
              Part(
                functionCall =
                  FunctionCall(
                    name = FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME,
                    args = RequestCredentialArgs("fetch_1", API_KEY_AUTH_CONFIG).toMap(),
                    id = "auth_1",
                  )
              )
            ),
          ),
      )

    // Act + Assert
    assertEquals(
      setOf("auth_1", "fetch_1"),
      guardedCallIds(listOf(callEvent("agent", "fetch_1"), request)),
    )
  }

  @Test
  fun guardedCallIds_inputRequestWithoutTheLongRunningMark_guardsIt() {
    // Arrange: an older stored input request may lack the mark.
    val request =
      Event(
        author = "agent",
        content =
          Content(
            Role.MODEL,
            listOf(
              Part(
                functionCall =
                  FunctionCall(FunctionCall.REQUEST_INPUT_FUNCTION_CALL_NAME, emptyMap(), "input_1")
              )
            ),
          ),
      )

    // Act + Assert
    assertEquals(setOf("input_1"), guardedCallIds(listOf(request)))
  }
}

private const val INVOCATION = "inv_1"
private const val ABORTED = "Invocation was aborted by client."

private val API_KEY_AUTH_CONFIG =
  AuthConfig(AuthScheme.ApiKey(name = "X-Key", location = AuthScheme.ApiKey.Location.HEADER))

private fun build(
  events: List<Event>,
  branch: String? = null,
  keepOpen: Set<String> = emptySet(),
): List<Event> = buildAbortEvents(events, INVOCATION, "root_agent", branch, keepOpen)

private fun responseIds(events: List<Event>): List<List<String?>> = events.map { event ->
  event.functionResponses().map { it.id }
}

/** An event by [author] calling `tool_<id>` once per id in [callIds]. */
private fun callEvent(
  author: String,
  vararg callIds: String?,
  invocationId: String = INVOCATION,
  branch: String? = null,
  scope: String? = null,
  longRunning: Set<String> = emptySet(),
): Event =
  Event(
    invocationId = invocationId,
    author = author,
    content =
      Content(
        Role.MODEL,
        callIds.map { Part(functionCall = FunctionCall("tool_$it", emptyMap(), it)) },
      ),
    branch = branch,
    isolationScope = scope,
    longRunningToolIds = longRunning,
  )

private fun responseEvent(callId: String): Event =
  Event(invocationId = INVOCATION, author = "agent", content = responses(callId))

private fun responses(vararg ids: String): Content =
  Content(
    Role.USER,
    ids.map { Part(functionResponse = FunctionResponse(id = it, name = "tool_$it")) },
  )

/** The long-running confirmation request [id] for the call [gates]. */
private fun confirmationEvent(id: String, gates: String): Event =
  Event(
    invocationId = INVOCATION,
    author = "agent",
    content =
      Content(
        Role.MODEL,
        listOf(
          Part(
            functionCall =
              FunctionCall(
                name = FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
                args = mapOf("originalFunctionCall" to mapOf("id" to gates, "name" to "pay")),
                id = id,
              )
          )
        ),
      ),
    longRunningToolIds = setOf(id),
  )
