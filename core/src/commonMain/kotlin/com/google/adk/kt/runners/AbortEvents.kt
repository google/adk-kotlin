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

package com.google.adk.kt.runners

import com.google.adk.kt.agents.FinishTaskTool
import com.google.adk.kt.auth.RequestCredentialArgs
import com.google.adk.kt.events.Event
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.BranchPath

/** The error code of the events that seal a canceled invocation, as in ADK Python. */
internal const val INVOCATION_ABORTED = "INVOCATION_ABORTED"

private const val ABORT_MESSAGE = "Invocation was aborted by client."

/** Whether this event seals a canceled invocation. */
internal val Event.isAbortEvent: Boolean
  get() = errorCode == INVOCATION_ABORTED

/**
 * Returns the events that seal the canceled invocation [invocationId] in [events], the session
 * history. Each call it left unanswered, except those in [keepOpen], gets an error response under
 * the author, branch and scope of the event that made it; with no such call, one content-less event
 * authored by [rootName] marks the invocation. A task paused on its question to the user, or every
 * unanswered call kept open, gets no events.
 */
internal fun buildAbortEvents(
  events: List<Event>,
  invocationId: String,
  rootName: String,
  branch: String?,
  keepOpen: Set<String>,
): List<Event> {
  val invocationEvents = events.filter { it.invocationId == invocationId }
  if (isPausedTaskReply(invocationEvents)) return emptyList()
  val answered =
    invocationEvents.flatMap { it.functionResponses() }.mapNotNullTo(HashSet()) { it.id }
  val unanswered = linkedMapOf<Triple<String, String?, String?>, MutableList<FunctionCall>>()
  var keptOpen = false
  for (event in invocationEvents) {
    for (call in event.functionCalls()) {
      val id = call.id ?: continue
      if (id in answered) continue
      if (id in keepOpen) {
        keptOpen = true
        continue
      }
      val key = Triple(event.author, event.branch ?: branch, event.isolationScope)
      unanswered.getOrPut(key) { mutableListOf() } += call
    }
  }
  if (unanswered.isEmpty()) {
    if (keptOpen) return emptyList()
    return listOf(abortEvent(invocationId, rootName, branch, isolationScope = null, content = null))
  }
  return unanswered.map { (key, calls) ->
    val (author, callBranch, scope) = key
    val responses = calls.map { call ->
      Part(
        functionResponse =
          FunctionResponse(
            id = call.id,
            name = call.name,
            response = mapOf("error" to ABORT_MESSAGE),
          )
      )
    }
    abortEvent(
      invocationId,
      author,
      callBranch,
      scope,
      Content(role = Role.USER, parts = responses),
    )
  }
}

private fun abortEvent(
  invocationId: String,
  author: String,
  branch: String?,
  isolationScope: String?,
  content: Content?,
) =
  Event(
    invocationId = invocationId,
    author = author,
    content = content,
    errorCode = INVOCATION_ABORTED,
    errorMessage = ABORT_MESSAGE,
    branch = branch,
    isolationScope = isolationScope,
  )

/** Whether [invocationEvents] end with a task's reply that waits for the user. */
private fun isPausedTaskReply(invocationEvents: List<Event>): Boolean {
  val last = invocationEvents.lastOrNull() ?: return false
  val scope = last.isolationScope ?: return false
  if (last.author == Role.USER || !last.isFinalResponse) return false
  // A finished task is not paused, even if its after callbacks emit more events in its scope.
  return invocationEvents.none {
    it.isolationScope == scope && FinishTaskTool.isTerminalResponse(it)
  }
}

/**
 * Returns the ids of the calls an open interrupt in [invocationEvents] still waits on: the
 * interrupt's own call, the call a confirmation or credential request was raised for, and the calls
 * whose branch it was raised on.
 */
internal fun guardedCallIds(invocationEvents: List<Event>): Set<String> {
  val open = openInterruptIds(invocationEvents)
  val guarded = open.toMutableSet()
  for (event in invocationEvents) {
    for (call in event.functionCalls()) {
      if (call.id !in open) continue
      guarded += BranchPath.runIds(event.branch)
      call.gatedCallId()?.let(guarded::add)
    }
  }
  return guarded
}

/** The id of the call that this confirmation or credential request was raised for, if any. */
private fun FunctionCall.gatedCallId(): String? =
  when (name) {
    FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME -> {
      val original = args[FunctionCall.ORIGINAL_FUNCTION_CALL_KEY] as? Map<*, *>
      original?.get(FunctionCall.ID_KEY) as? String
    }
    FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME ->
      RequestCredentialArgs.fromMap(args)?.functionCallId
    else -> null
  }

/**
 * Returns the ids of the interrupts in [invocationEvents] that no user response answers, by id or
 * on a sub-branch named after the interrupt, and no seal answers by id.
 */
private fun openInterruptIds(invocationEvents: List<Event>): Set<String> {
  val open = linkedSetOf<String>()
  for (event in invocationEvents) {
    if (event.author == Role.USER || event.errorCode != null) {
      for (response in event.functionResponses()) {
        open.remove(response.id)
      }
    }
    if (event.author == Role.USER && event.functionResponses().isNotEmpty()) {
      open.removeAll(BranchPath.runIds(event.branch))
    }
    open += event.longRunningToolIds
    // Older stored requests may lack the long-running mark.
    event
      .functionCalls()
      .filter {
        it.name == FunctionCall.REQUEST_INPUT_FUNCTION_CALL_NAME ||
          it.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME
      }
      .mapNotNullTo(open) { it.id }
  }
  return open
}
