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

package com.google.adk.kt.events

import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part

/**
 * Whether this call has the confirmation request's name, `adk_request_confirmation`. The name
 * doesn't show that ADK made the call, so a caller that relies on it checks more, such as the
 * event's author and long-running IDs.
 */
internal val FunctionCall.isConfirmationRequest: Boolean
  get() = name == FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME

/**
 * Recovers the original `FunctionCall` that this synthetic `adk_request_confirmation` call was
 * created to gate, from the synth call's `args[`[FunctionCall.ORIGINAL_FUNCTION_CALL_KEY]`]`
 * payload.
 */
internal fun FunctionCall.embeddedOriginalCall(): FunctionCall? {
  val raw = args[FunctionCall.ORIGINAL_FUNCTION_CALL_KEY] as? Map<*, *> ?: return null
  val name = raw[FunctionCall.NAME_KEY] as? String ?: return null
  val id = raw[FunctionCall.ID_KEY] as? String ?: return null
  @Suppress("UNCHECKED_CAST")
  val args = (raw[FunctionCall.ARGS_KEY] as? Map<String, Any?>) ?: emptyMap()
  return FunctionCall(name = name, args = args, id = id)
}

/**
 * Encodes pending tool-confirmation requests into a synthetic agent-authored event whose
 * [Event.content] carries one [FunctionCall] per request, named
 * [FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME]. The synthetic call ids are added to
 * [Event.longRunningToolIds] so the runner pauses, and the original call args + the
 * [ToolConfirmation] details are embedded in the synthetic call's `args` map under
 * [FunctionCall.ORIGINAL_FUNCTION_CALL_KEY] and [FunctionCall.TOOL_CONFIRMATION_KEY].
 *
 * The decoder counterpart lives in [com.google.adk.kt.processors.RequestConfirmationProcessor]: on
 * the resume turn it reads the user's [com.google.adk.kt.types.FunctionResponse] for the synthetic
 * call, recovers the original [FunctionCall] from the embedded args, and re-executes the underlying
 * tool with the supplied [ToolConfirmation].
 *
 * Returns `null` if [functionResponseEvent] does not carry any
 * [EventActions.requestedToolConfirmations] or if none of those ids correspond to function calls in
 * [functionCallEvent].
 */
internal fun generateRequestConfirmationEvent(
  invocationContext: InvocationContext,
  functionCallEvent: Event,
  functionResponseEvent: Event,
): Event? {
  if (functionResponseEvent.actions.requestedToolConfirmations.isEmpty()) return null

  val parts = mutableListOf<Part>()
  val longRunningToolIds = mutableSetOf<String>()
  val functionCalls = functionCallEvent.functionCalls()

  for ((functionCallId, toolConfirmation) in
    functionResponseEvent.actions.requestedToolConfirmations) {
    val originalFunctionCall = functionCalls.find { it.id == functionCallId } ?: continue

    val args =
      mapOf(
        FunctionCall.ORIGINAL_FUNCTION_CALL_KEY to
          mapOf(
            FunctionCall.NAME_KEY to originalFunctionCall.name,
            FunctionCall.ARGS_KEY to originalFunctionCall.args,
            FunctionCall.ID_KEY to originalFunctionCall.id,
          ),
        FunctionCall.TOOL_CONFIRMATION_KEY to
          mapOf(
            ToolConfirmation.CONFIRMED_KEY to toolConfirmation.confirmed,
            ToolConfirmation.PAYLOAD_KEY to toolConfirmation.payload,
            ToolConfirmation.HINT_KEY to toolConfirmation.hint,
          ),
      )

    val confirmationCallId = FunctionCall.generateId()
    val requestConfirmationFunctionCall =
      FunctionCall(
        name = FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
        args = args,
        id = confirmationCallId,
      )
    longRunningToolIds.add(confirmationCallId)
    parts.add(Part(functionCall = requestConfirmationFunctionCall))
  }
  if (parts.isEmpty()) return null

  return Event(
    invocationId = invocationContext.invocationId,
    author = invocationContext.agent.name,
    branch = invocationContext.branch,
    content = Content(role = functionCallEvent.content?.role ?: "user", parts = parts),
    longRunningToolIds = longRunningToolIds,
    actions = functionResponseEvent.actions,
  )
}
