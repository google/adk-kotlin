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

@file:OptIn(FrameworkInternalApi::class)

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.runAfterAgentCallbacksPipeline
import com.google.adk.kt.callbacks.runBeforeAgentCallbacksPipeline
import com.google.adk.kt.callbacks.runOnAgentErrorCallbacksPipeline
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.telemetry.TelemetryAttributes
import com.google.adk.kt.telemetry.isCollectorFailure
import com.google.adk.kt.telemetry.isFailure
import com.google.adk.kt.telemetry.trace
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.BaseNode
import com.google.adk.kt.workflow.Node
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/**
 * Base class for all agents.
 *
 * Implements the Template Method pattern to handle the agent execution lifecycle, including context
 * creation, tracing, and callbacks. Subclasses must implement [runAsyncImpl] to define specific
 * behavior.
 *
 * @property name The name of the agent. Must be non-empty, must not be the reserved value `"user"`,
 *   and must be groups of letters and digits joined by single dots, spaces, underscores, or
 *   hyphens, optionally starting with an underscore. Construction throws [IllegalArgumentException]
 *   if [name] does not meet these requirements.
 * @property description The description of the agent.
 * @property subAgents List of sub-agents.
 * @property beforeAgentCallbacks List of callbacks to run before the agent executes.
 * @property afterAgentCallbacks List of callbacks to run after the agent executes.
 * @property disallowTransferToParent When `true`, the run fails with [IllegalArgumentException] if
 *   this agent transfers to its parent, and the next user turn after the parent transfers to this
 *   agent goes to an earlier agent, usually the parent, instead of staying here. Set this on
 *   utility sub-agents the parent calls and returns from (translators, summarizers, classifiers);
 *   leave it `false` for sub-agents that should keep handling follow-up turns (e.g. billing,
 *   support).
 * @property disallowTransferToPeers When `true`, the run fails with [IllegalArgumentException] if
 *   this agent transfers to a peer under the same parent. Typically set together with
 *   [disallowTransferToParent] on one-shot utility agents.
 */
abstract class BaseAgent(
  name: String,
  description: String = "",
  val subAgents: List<BaseAgent> = emptyList(),
  val beforeAgentCallbacks: List<BeforeAgentCallback> = emptyList(),
  val afterAgentCallbacks: List<AfterAgentCallback> = emptyList(),
  val disallowTransferToParent: Boolean = false,
  val disallowTransferToPeers: Boolean = false,
) : BaseNode(name = name, description = description) {
  /** Parent agent, set when this agent is added to another agent's subAgents list. */
  internal var parentAgent: BaseAgent? = null

  /** The root agent in the hierarchy (i.e. the agent with no parent). */
  internal val rootAgent: BaseAgent
    get() {
      val visited = mutableSetOf<BaseAgent>()
      return generateSequence<BaseAgent>(this) {
          if (!visited.add(it)) {
            throw IllegalStateException(
              "Cycle detected in agent hierarchy involving agent: ${it.name}"
            )
          }
          it.parentAgent
        }
        .last()
    }

  init {
    require(name.isNotEmpty()) { "Agent name cannot be empty." }
    require(VALID_AGENT_NAME_REGEX.matches(name)) {
      "Invalid agent name '$name': must be groups of letters and digits joined by single " +
        "dots, spaces, underscores, or hyphens, optionally starting with an underscore."
    }
    require(name != Role.USER) { "Agent name cannot be 'user'; reserved for end-user input." }

    // Establish parent-child relationship.
    for (agent in subAgents) {
      if (agent.parentAgent != null) {
        throw IllegalStateException(
          "Agent ${agent.name} already has a parent: ${agent.parentAgent?.name}"
        )
      }
      agent.parentAgent = this
    }
  }

  /**
   * Public entry point for executing the agent asynchronously (text-based).
   *
   * @param parentContext The context from the caller (runner or parent agent).
   * @return A Flow of events generated by this agent (and its callbacks).
   */
  fun runAsync(parentContext: InvocationContext): Flow<Event> =
    runWithAgentCallbacks(parentContext) { runAsyncImpl(it) }

  /**
   * Runs [runAgentStages] under an `invoke_agent` trace and reports this agent's own failures, not
   * its caller's, to the plugins' `onAgentError`.
   */
  private fun runWithAgentCallbacks(
    parentContext: InvocationContext,
    work: (InvocationContext) -> Flow<Event>,
  ): Flow<Event> =
    flow {
        // 2. Context Creation. Keep the parent's branch; entering an agent (including via a
        // `transfer_to_agent`) does not deepen the branch -- only agents that segregate history do
        // (e.g. `ParallelAgent`). Mirrors Python ADK 1.x `BaseAgent._create_invocation_context`.
        val context = parentContext.forAgent(this@BaseAgent)

        // Only the emit site knows an exception came from the caller rather than from this agent.
        var callerStop: Throwable? = null
        try {
          runAgentStages(context, work).collect { event ->
            try {
              emit(event)
            } catch (e: Throwable) {
              callerStop = e
              throw e
            }
          }
        } catch (e: Throwable) {
          // A timeout inside an active call is a failure. Once cancelled, nothing is reported: a
          // suspending hook would abort and replace the error.
          val failed =
            currentCoroutineContext().isActive &&
              (isFailure(e) || e is TimeoutCancellationException)
          if (failed && !e.isCollectorFailure(callerStop)) {
            runOnAgentErrorCallbacksPipeline(
              context.pluginManager.onAgentErrorCallbacks,
              context.toCallbackContext(),
              e,
            )
          }
          throw e
        }
      }
      .trace("invoke_agent $name") {
        this[TelemetryAttributes.GEN_AI_OPERATION_NAME] = TelemetryAttributes.OPERATION_INVOKE_AGENT
        this[TelemetryAttributes.GEN_AI_SYSTEM] = TelemetryAttributes.SYSTEM_GCP_VERTEX_AGENT
        this[TelemetryAttributes.GEN_AI_AGENT_NAME] = name
        this[TelemetryAttributes.GEN_AI_AGENT_DESCRIPTION] = description
        parentContext.session.key.id?.let { this[TelemetryAttributes.GEN_AI_CONVERSATION_ID] = it }
      }

  /**
   * Runs this agent's before callbacks, [work], and after callbacks, ending early at invocation
   * end.
   */
  private fun runAgentStages(
    context: InvocationContext,
    work: (InvocationContext) -> Flow<Event>,
  ): Flow<Event> = flow {
    // 3. Before Callbacks
    val beforeEvent = handleBeforeAgentCallback(context)
    if (beforeEvent != null) {
      emit(beforeEvent)
    }

    if (context.isEndOfInvocation) return@flow

    // 4. Core Logic
    emitAll(work(context))

    if (context.isEndOfInvocation) return@flow

    // 5. After Callbacks
    val afterEvent = handleAfterAgentCallback(context)
    if (afterEvent != null) {
      emit(afterEvent)
    }
  }

  private suspend fun handleBeforeAgentCallback(context: InvocationContext): Event? {
    val callbackContext = context.toCallbackContext()

    val allBeforeCallbacks = context.pluginManager.beforeAgentCallbacks + beforeAgentCallbacks
    when (val result = runBeforeAgentCallbacksPipeline(allBeforeCallbacks, callbackContext)) {
      is CallbackChoice.Break ->
        return processCallbackChoice(
          context,
          callbackContext,
          result.value,
          shouldShortCircuit = true,
        )

      is CallbackChoice.Continue -> {
        return processCallbackChoice(context, callbackContext, null, shouldShortCircuit = true)
      }
    }
  }

  private suspend fun handleAfterAgentCallback(context: InvocationContext): Event? {
    val callbackContext = context.toCallbackContext()

    val allAfterCallbacks = context.pluginManager.afterAgentCallbacks + afterAgentCallbacks
    when (
      val result: CallbackChoice<Unit, Content> =
        runAfterAgentCallbacksPipeline(allAfterCallbacks, callbackContext)
    ) {
      is CallbackChoice.Break ->
        return processCallbackChoice(
          context,
          callbackContext,
          result.value,
          shouldShortCircuit = false,
        )

      is CallbackChoice.Continue -> {
        return processCallbackChoice(context, callbackContext, null, shouldShortCircuit = false)
      }
    }
  }

  private fun processCallbackChoice(
    context: InvocationContext,
    callbackContext: CallbackContext,
    returnedContent: Content?,
    shouldShortCircuit: Boolean,
  ): Event? {
    if (returnedContent != null) {
      if (shouldShortCircuit) {
        context.isEndOfInvocation = true
      }
      return Event(
        invocationId = context.invocationId,
        author = name,
        branch = context.branch,
        content = returnedContent,
        actions = callbackContext.eventActions,
      )
    }

    if (callbackContext.hasActions()) {
      return Event(
        invocationId = context.invocationId,
        author = name,
        branch = context.branch,
        actions = callbackContext.eventActions,
      )
    }
    return null
  }

  @OptIn(ExperimentalAuthApi::class)
  private fun CallbackContext.hasActions(): Boolean =
    eventActions.stateDelta.isNotEmpty() ||
      eventActions.artifactDelta.isNotEmpty() ||
      eventActions.transferToAgent != null ||
      eventActions.escalate ||
      eventActions.endOfAgent ||
      eventActions.requestedToolConfirmations.isNotEmpty() ||
      eventActions.requestedAuthConfigs.isNotEmpty() ||
      eventActions.rewindBeforeInvocationId != null

  /**
   * Loads the state of this agent from the invocation context, keyed as
   * [InvocationContext.setAgentState] keys it.
   *
   * @param context The invocation context.
   * @param mapper A function to map the [TypedData] to the specific state type.
   * @return The mapped state object.
   */
  protected fun <T> loadAgentState(context: InvocationContext, mapper: (TypedData?) -> T): T {
    val key = context.agentStateKey(name)
    // Falls back to a state kept under the name, like one from events with no node path.
    val state =
      context.agentStates[key]
        ?: if (key != name && key !in context.endOfAgents) {
          context.agentStates[name]
        } else {
          null
        }
    return mapper(state)
  }

  /**
   * Creates an event carrying the given agent state.
   *
   * @param context The invocation context.
   * @param state The agent state to persist.
   * @return An event with the state attached.
   */
  protected fun createStateEvent(context: InvocationContext, state: AgentState): Event {
    return Event(
      invocationId = context.invocationId,
      author = name,
      branch = context.branch,
      actions = EventActions(agentState = state.toStateValue()),
    )
  }

  /** Saves the agent state to the [context] and emits a corresponding state event. */
  protected suspend fun FlowCollector<Event>.saveAndEmitState(
    context: InvocationContext,
    state: AgentState,
  ) {
    context.setAgentState(name, state.toStateValue())
    emit(createStateEvent(context, state))
  }

  /** Emits an end-of-agent event. */
  protected suspend fun FlowCollector<Event>.emitEndOfAgent(context: InvocationContext) {
    val endStateEvent =
      Event(
        id = Uuid.random(),
        invocationId = context.invocationId,
        author = name,
        branch = context.branch,
        actions = EventActions(endOfAgent = true),
      )
    emit(endStateEvent)
  }

  /**
   * Runs this agent as a graph node by driving its [runAsync] lifecycle, so an agent placed in a
   * workflow graph executes exactly as it would under a runner. Its events are forwarded as the
   * node's output and its author is tracked; the node runner stamps each event's path.
   */
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val ic = context.invocationContext
    // The agent and its sub-agents build their history from the node's path and isolation scope.
    @OptIn(FrameworkInternalApi::class)
    val agentContext =
      ic.copy(
        frameworkData =
          ic.frameworkData.copy(
            nodePath = context.nodePath,
            isolationScope = context.isolationScope,
          )
      )
    runAsync(agentContext).collect { event ->
      if (event.author.isNotEmpty()) context.eventAuthor = event.author
      emit(event)
    }
  }

  /** Abstract method for agent-specific asynchronous logic. */
  protected abstract fun runAsyncImpl(context: InvocationContext): Flow<Event>

  /**
   * Runs this agent over a live (bidirectional streaming) connection, taking the user's input from
   * the [LiveRequestQueue] on [parentContext]; closing the queue ends the run. Only a context the
   * runner opens for a live run, or one a live parent agent passes down, carries that queue.
   *
   * The agent callbacks run as they do in [runAsync]; the model callbacks run where the agent
   * type's live flow calls them.
   */
  fun runLive(parentContext: InvocationContext): Flow<Event> =
    runWithAgentCallbacks(parentContext) { runLiveImpl(it) }

  /**
   * The agent's own work on a live connection.
   *
   * Unsupported by default: most agent types have no live behavior, and an agent that cannot run
   * live should say so rather than silently producing nothing. A [LiveRequestQueue] has one live
   * reader at a time, so an agent that runs others live must run them one after another.
   *
   * @throws UnsupportedOperationException when collected, unless the agent type overrides it.
   * @throws IllegalStateException when collected, if another live agent still reads the same
   *   [LiveRequestQueue].
   */
  protected open fun runLiveImpl(context: InvocationContext): Flow<Event> = flow {
    throw UnsupportedOperationException(
      "${this@BaseAgent::class.simpleName} does not support live runs"
    )
  }

  private companion object {
    /** Matches the agent name rule used by the Java implementation, for cross-language parity. */
    val VALID_AGENT_NAME_REGEX = Regex("_?[a-zA-Z0-9]*([. _-][a-zA-Z0-9]+)*")
  }
}

/**
 * Finds an agent with the given name in this agent's subtree (including itself).
 *
 * @param targetName The name of the agent to find.
 * @return The agent if found, null otherwise.
 */
fun BaseAgent.findAgent(targetName: String): BaseAgent? {
  if (this.name == targetName) return this
  for (sub in subAgents) {
    val found = sub.findAgent(targetName)
    if (found != null) return found
  }
  return null
}

/**
 * Read-only [BaseAgent] view over a non-agent [Node], so the deprecated non-null agent members
 * expose the running node's common fields (name, description) during the deprecation window. Never
 * runs: the engine dispatches on the underlying [node].
 */
internal class NodeViewAgent(val node: Node) :
  BaseAgent(name = node.name, description = node.description) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> =
    error("NodeViewAgent is a view over node '${node.name}' and never runs.")
}
