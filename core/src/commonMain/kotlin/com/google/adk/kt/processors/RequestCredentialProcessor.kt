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

@file:OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.processors

import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthConfigSerializer
import com.google.adk.kt.auth.CredentialKey
import com.google.adk.kt.auth.StoreSignInResponseOutcome
import com.google.adk.kt.auth.adkSecretRevealingJson
import com.google.adk.kt.auth.findCredentialRequest
import com.google.adk.kt.auth.latestSignInResponses
import com.google.adk.kt.auth.storeSignInResponse
import com.google.adk.kt.events.Event
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.sessions.State
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Role

/**
 * Before each model call, stores the credentials the app sent back for this agent's credential
 * requests and re-runs the tool calls waiting on them. Only the latest event with content counts,
 * and only when the user wrote it, so a response isn't handled again once its tools have re-run,
 * and the model can't forge one.
 */
internal class RequestCredentialProcessor : LlmRequestProcessor {

  @OptIn(SecretAccess::class)
  override suspend fun process(
    context: InvocationContext,
    request: LlmRequest,
    emitEvent: suspend (Event) -> Unit,
  ): LlmRequest {
    val agent =
      requireNotNull(context.agent as? LlmAgent) {
        "RequestCredentialProcessor requires an LlmAgent."
      }
    // All invocations, so a response that starts a new invocation still finds its request.
    val events = context.getEvents(currentInvocation = false, currentBranch = true)
    val signInResponses = events.latestSignInResponses()
    if (signInResponses.isEmpty()) return request

    // Only this agent's events count, so a peer can't choose what is stored or re-run.
    val agentEvents = events.filter { it.author == agent.name }
    val requestedConfigs = agentEvents.requestedAuthConfigsByCallId()
    val requestingCallIds = mutableSetOf<String>()
    val storedKeys = mutableSetOf<CredentialKey>()
    for ((id, response) in signInResponses) {
      val credentialRequest = agentEvents.findCredentialRequest(id, requestedConfigs)
      if (credentialRequest == null) {
        logger.warn { "Ignoring a credential response that matches no credential request." }
        continue
      }
      requestingCallIds += credentialRequest.functionCallId
      val authConfig = credentialRequest.authConfig
      // Straight into the live session, so ADK copies the token into no event.
      when (authConfig.storeSignInResponse(response, context.session.state)) {
        StoreSignInResponseOutcome.STORED -> storedKeys += authConfig.credentialKey
        StoreSignInResponseOutcome.NO_CREDENTIAL ->
          logger.warn { "Ignoring a credential response that holds no credential." }
        StoreSignInResponseOutcome.NEEDS_CODE_EXCHANGE ->
          logger.warn {
            "Ignoring a credential response without an access token; ADK can't exchange an " +
              "authorization code yet."
          }
      }
    }

    val callIds = agentEvents.callIdsToRerun(requestingCallIds, storedKeys)
    val callEvent =
      agentEvents.lastOrNull { event -> event.functionCalls().any { it.id in callIds } }
        ?: return request
    context
      .handleFunctionCalls(
        functionCalls = callEvent.functionCalls().filter { it.id in callIds },
        tools = agent.toolsByName(context),
      )
      ?.let { emitEvent(it) }
    return request
  }

  private companion object {
    private val logger = LoggerFactory.getLogger(RequestCredentialProcessor::class)
  }
}

/**
 * Returns the subset of [callIds] whose credential requests by [agentName] have a matching user
 * sign-in response in [events]. When [state] is non-null, also restores those credentials into
 * [state] so a call replayed after pausing on a sub-branch can read them.
 */
internal fun applyRecordedCredentials(
  events: List<Event>,
  agentName: String,
  callIds: Set<String>,
  state: State? = null,
): Set<String> {
  if (callIds.isEmpty()) return emptySet()
  val agentEvents = events.filter { it.author == agentName }
  val requestedConfigs = agentEvents.requestedAuthConfigsByCallId()
  if (requestedConfigs.isEmpty()) return emptySet()
  val answered = mutableSetOf<String>()
  val answeredRequestIds = mutableSetOf<String>()
  val probe = State()
  for (event in events) {
    if (event.author != Role.USER) continue
    for (response in event.functionResponses()) {
      if (response.name != FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME) continue
      val id = response.id ?: continue
      val credentialRequest = agentEvents.findCredentialRequest(id, requestedConfigs) ?: continue
      answeredRequestIds += id
      val authConfig = credentialRequest.authConfig
      val outcome = authConfig.storeSignInResponse(response.response, probe)
      val storedKeys =
        if (outcome == StoreSignInResponseOutcome.STORED) setOf(authConfig.credentialKey)
        else emptySet()
      val matched =
        agentEvents.callIdsToRerun(setOf(credentialRequest.functionCallId), storedKeys).filter {
          it in callIds
        }
      if (matched.isNotEmpty()) {
        answered.addAll(matched)
        if (state != null) {
          val unused = authConfig.storeSignInResponse(response.response, state)
        }
      }
    }
  }
  if (state == null && answered.isNotEmpty()) {
    // A second unanswered credential request for the same call clears it from answered.
    for (event in agentEvents) {
      for (call in event.functionCalls()) {
        val reqId =
          call.id?.takeIf { call.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME } ?: continue
        if (reqId in answeredRequestIds) continue
        val req = agentEvents.findCredentialRequest(reqId, requestedConfigs) ?: continue
        answered.removeAll(
          agentEvents.callIdsToRerun(setOf(req.functionCallId), setOf(req.authConfig.credentialKey))
        )
      }
    }
  }
  return answered
}

/**
 * Returns the auth configs requested by these events, grouped by tool call ID after a JSON
 * round-trip so comparisons match the args parsed back out of `adk_request_credential` calls.
 */
@OptIn(SecretAccess::class)
private fun List<Event>.requestedAuthConfigsByCallId(): Map<String, List<AuthConfig>> =
  flatMap { it.actions.requestedAuthConfigs.entries }
    .groupBy({ it.key }) { (_, config) ->
      adkSecretRevealingJson.decodeFromJsonElement(
        AuthConfigSerializer,
        adkSecretRevealingJson.encodeToJsonElement(AuthConfigSerializer, config),
      )
    }

/**
 * Returns the tool calls to re-run: [requestingCallIds], and each other call in the same
 * `requestedAuthConfigs` map of these events whose credential key is in [storedKeys]. Calls that
 * share a key get one request, so one response covers them all.
 */
private fun List<Event>.callIdsToRerun(
  requestingCallIds: Set<String>,
  storedKeys: Set<CredentialKey>,
): Set<String> {
  val sameMapCallIds =
    asSequence()
      .map { it.actions.requestedAuthConfigs }
      .filter { configs -> requestingCallIds.any(configs::containsKey) }
      .flatMap { configs -> configs.filterValues { it.credentialKey in storedKeys }.keys }
  return requestingCallIds + sameMapCallIds
}
