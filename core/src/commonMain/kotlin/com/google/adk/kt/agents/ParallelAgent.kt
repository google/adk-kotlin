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

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.ids.Uuid
import kotlin.jvm.JvmStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/**
 * A shell agent that runs its sub-agents in parallel in an isolated manner.
 *
 * This approach is beneficial for scenarios requiring multiple perspectives or attempts on a single
 * task, such as:
 * - Running different algorithms simultaneously.
 * - Generating multiple responses for review by a subsequent evaluation agent.
 */
class ParallelAgent(
  name: String,
  description: String = "",
  subAgents: List<BaseAgent> = emptyList(),
  beforeAgentCallbacks: List<BeforeAgentCallback> = emptyList(),
  afterAgentCallbacks: List<AfterAgentCallback> = emptyList(),
) :
  BaseAgent(
    name = name,
    description = description,
    subAgents = subAgents,
    beforeAgentCallbacks = beforeAgentCallbacks,
    afterAgentCallbacks = afterAgentCallbacks,
  ) {

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> =
    executeParallel(context) { agent, invocationContext -> agent.runAsync(invocationContext) }

  private fun executeParallel(
    context: InvocationContext,
    runBlock: (BaseAgent, InvocationContext) -> Flow<Event>,
  ): Flow<Event> = flow {
    if (subAgents.isEmpty()) return@flow

    if (context.isResumable && loadAgentState(context) { it } == null) {
      // Only a fresh run resets sub-agents; a re-entered ended ParallelAgent still skips them.
      if (context.endOfAgents[context.agentStateKey(name)] != true) {
        context.resetSubAgentStates(name)
      }
      context.setAgentState(name, TypedData.MapValue(emptyMap()))
      emit(
        Event(
          id = Uuid.random(),
          invocationId = context.invocationId,
          author = name,
          branch = context.branch,
          actions = EventActions(agentState = TypedData.MapValue(emptyMap())),
        )
      )
    }

    val activeSubAgents = subAgents.filter { context.endOfAgents[it.name] != true }

    var pauseInvocation = false
    var escalated = false
    val subAgentNames = subAgents.map { it.name }.toSet()

    // Run each sub-agent on its own isolated branch (`<parent>.<parallel>.<sub>`) so parallel
    // siblings cannot see each other's conversation history. This is the only place a branch is
    // deepened; plain agent runs and transfers keep their parent's branch. Mirrors Python ADK 1.x
    // `ParallelAgent._create_branch_ctx_for_sub_agent`.
    val flows = activeSubAgents.map { subAgent ->
      runBlock(subAgent, context.branch(this@ParallelAgent).branch(subAgent))
    }

    // Stop at a direct sub-agent escalation (still emitting that event), which cancels the
    // still-running sibling branches via structured concurrency -- mirrors Python
    // `_asks_this_agent_to_exit` and ADK Java's takeUntil(escalate). A pause seen earlier in the
    // merged stream still takes precedence via the check below.
    mergeAwaitingCollector(flows)
      .transformWhile { event ->
        if (context.shouldPauseInvocation(event)) {
          pauseInvocation = true
        }
        val escalate = event.actions.escalate && event.author in subAgentNames
        if (escalate) {
          escalated = true
        }
        emit(event)
        !escalate
      }
      .collect { emit(it) }

    if (pauseInvocation) return@flow

    // Ends when a sub-agent escalates or all active branches finish (Python parallel_agent.py).
    if (
      context.isResumable &&
        (escalated || activeSubAgents.all { context.endOfAgents[it.name] == true })
    ) {
      context.setAgentState(name, endOfAgent = true)
      emitEndOfAgent(context)
    }
  }

  /**
   * Fluent builder for [ParallelAgent], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var name: String? = null
    private var description: String = ""
    private var subAgents: List<BaseAgent> = emptyList()
    private var beforeAgentCallbacks: List<BeforeAgentCallback> = emptyList()
    private var afterAgentCallbacks: List<AfterAgentCallback> = emptyList()

    fun name(name: String): Builder = apply { this.name = name }

    fun description(description: String): Builder = apply { this.description = description }

    fun subAgents(subAgents: List<BaseAgent>): Builder = apply { this.subAgents = subAgents }

    fun subAgents(vararg subAgents: BaseAgent): Builder = apply {
      this.subAgents = subAgents.toList()
    }

    fun beforeAgentCallbacks(callbacks: List<BeforeAgentCallback>): Builder = apply {
      this.beforeAgentCallbacks = callbacks
    }

    fun beforeAgentCallbacks(vararg callbacks: BeforeAgentCallback): Builder = apply {
      this.beforeAgentCallbacks = callbacks.toList()
    }

    fun afterAgentCallbacks(callbacks: List<AfterAgentCallback>): Builder = apply {
      this.afterAgentCallbacks = callbacks
    }

    fun afterAgentCallbacks(vararg callbacks: AfterAgentCallback): Builder = apply {
      this.afterAgentCallbacks = callbacks.toList()
    }

    fun build(): ParallelAgent =
      ParallelAgent(
        name = checkNotNull(name) { "ParallelAgent.Builder requires name to be set." },
        description = description,
        subAgents = subAgents,
        beforeAgentCallbacks = beforeAgentCallbacks,
        afterAgentCallbacks = afterAgentCallbacks,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}

/** Holds an event and the signal that the collector has processed it. */
private class Handoff(val event: Event) {
  val processed = CompletableDeferred<Unit>()
}

/**
 * Collects [flows] concurrently like `merge()`, but each `emit` returns only after the collector
 * has processed the event, as it would without the merge. This ensures a sub-agent's next step sees
 * the session state and history the runner has already updated. Mirrors Python ADK
 * `_merge_agent_run`.
 */
// Each flow is collected by one coroutine of this scope, and emit runs on the collector coroutine.
@Suppress("UnsafeCoroutineCrossing")
private fun mergeAwaitingCollector(flows: List<Flow<Event>>): Flow<Event> = flow {
  coroutineScope {
    val handoffs = Channel<Handoff>()
    val producers = flows.map { branch ->
      launch {
        branch.collect { event ->
          val handoff = Handoff(event)
          handoffs.send(handoff)
          handoff.processed.await()
        }
      }
    }
    launch {
      producers.joinAll()
      // Explicit cause: no-arg close() fails to link against kotlinx-coroutines < 1.11.
      val unused = handoffs.close(cause = null)
    }
    for (handoff in handoffs) {
      emit(handoff.event)
      handoff.processed.complete(Unit)
    }
  }
}
