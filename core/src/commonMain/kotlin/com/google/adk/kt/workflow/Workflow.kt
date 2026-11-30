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

@file:OptIn(ExperimentalWorkflowApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalWorkflowApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.types.Schema
import kotlin.jvm.JvmStatic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A graph of nodes, and a [Node] itself so graphs nest, assembled and validated on construction
 * (throwing [GraphValidationException] if malformed) and run concurrently as predecessors finish.
 *
 * On resume, finished nodes and children run on this workflow's own context (such as a sibling
 * handoff target) replay in the order they first finished or paused, as in ADK Python. A replay
 * that waits over 15 seconds (behind a slow rerun of a finished node, or a child on this context
 * that a replayed node skips) fails with an unretried [NodeExecutionException] named
 * `WorkflowInvariantException`.
 *
 * @property edges The edges of the graph, which [edges][com.google.adk.kt.workflow.edges] or the
 *   [workflow] DSL can declare. A workflow with no edges runs nothing and produces nothing.
 * @property maxConcurrency The most nodes to run at once, not counting nodes that replay on resume.
 *   Null does not limit. As in ADK Python, it limits only nodes the edges trigger: a child that a
 *   node runs with [Context.runNode][com.google.adk.kt.agents.Context.runNode] is awaited by that
 *   node, and limiting it could deadlock.
 * @property config The workflow's own retry policy and execution timeout, applied whether it runs
 *   as the root of an invocation or nested inside another graph. A workflow reports a child's
 *   failure rather than raising, so its retry policy re-runs the graph on a child failure; a retry
 *   replays the children that already finished and reruns the rest.
 * @property inputSchema Validates the workflow's input before it runs.
 * @property outputSchema Validates the terminal node's output as the workflow's own output, which
 *   an enclosing workflow reads as this node's result.
 * @property stateSchema Declares the state keys the workflow and its nodes use; keys containing a
 *   colon are not checked.
 */
@ExperimentalWorkflowApi
class Workflow(
  name: String,
  val edges: List<Edge> = emptyList(),
  description: String = "",
  val maxConcurrency: Int? = null,
  rerunOnResume: Boolean = true,
  waitForOutput: Boolean = false,
  config: NodeConfig = NodeConfig(),
  inputSchema: Schema? = null,
  outputSchema: Schema? = null,
  stateSchema: Schema? = null,
) :
  BaseNode(
    name = name,
    description = description,
    rerunOnResume = rerunOnResume,
    waitForOutput = waitForOutput,
    config = config,
    inputSchema = inputSchema,
    outputSchema = outputSchema,
    stateSchema = stateSchema,
  ) {

  /** The assembled graph, or null when the workflow has no edges. */
  internal val graph: Graph? = if (edges.isEmpty()) null else Graph.of(edges)

  init {
    validateNodeName(name)
    require(maxConcurrency == null || maxConcurrency >= 1) {
      "maxConcurrency must be at least 1, or null for no limit."
    }
  }

  /**
   * Runs this workflow as the root of [context] without a Runner, so emitted state deltas never
   * reach the session and later nodes miss them; only tests use it. Production code runs a workflow
   * via [com.google.adk.kt.runners.Runner.runAsync], and a nested workflow runs via [runNode].
   */
  internal fun runAsync(context: InvocationContext): Flow<Event> = NodeRunner.runRoot(this, context)

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val graph = graph ?: return@flow
    validateChatAgentWiring(graph.edges)
    // A workflow that runNode starts escapes the check runLive makes before anything connects.
    if (context.invocationContext.liveRun != null) requireRunnableLive(this@Workflow)
    // Child events are attributed to the workflow, not to the node inside it.
    context.eventAuthor = name
    Scheduler(this@Workflow, graph, context).run(nodeInput)
  }

  /**
   * Fluent builder for [Workflow], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var name: String? = null
    private var edges: List<Edge> = emptyList()
    private var description: String = ""
    private var maxConcurrency: Int? = null
    private var rerunOnResume: Boolean = true
    private var waitForOutput: Boolean = false
    private var config: NodeConfig = NodeConfig()
    private var inputSchema: Schema? = null
    private var outputSchema: Schema? = null
    private var stateSchema: Schema? = null

    fun name(name: String): Builder = apply { this.name = name }

    fun edges(edges: List<Edge>): Builder = apply { this.edges = edges }

    fun edges(vararg edges: Edge): Builder = apply { this.edges = edges.toList() }

    /**
     * Sets the edges that [graphDefinition] declares, so Java can write `.edges(g -> ...)` without
     * `EdgesDsl.edges`.
     */
    fun edges(graphDefinition: EdgesDslBlock<EdgesBuilder>): Builder = apply {
      this.edges = com.google.adk.kt.workflow.edges(graphDefinition)
    }

    fun description(description: String): Builder = apply { this.description = description }

    fun maxConcurrency(maxConcurrency: Int?): Builder = apply {
      this.maxConcurrency = maxConcurrency
    }

    fun rerunOnResume(rerunOnResume: Boolean): Builder = apply {
      this.rerunOnResume = rerunOnResume
    }

    fun waitForOutput(waitForOutput: Boolean): Builder = apply {
      this.waitForOutput = waitForOutput
    }

    fun config(config: NodeConfig): Builder = apply { this.config = config }

    fun inputSchema(inputSchema: Schema?): Builder = apply { this.inputSchema = inputSchema }

    fun outputSchema(outputSchema: Schema?): Builder = apply { this.outputSchema = outputSchema }

    fun stateSchema(stateSchema: Schema?): Builder = apply { this.stateSchema = stateSchema }

    fun build(): Workflow =
      Workflow(
        name = checkNotNull(name) { "Workflow.Builder requires name to be set." },
        edges = edges,
        description = description,
        maxConcurrency = maxConcurrency,
        rerunOnResume = rerunOnResume,
        waitForOutput = waitForOutput,
        config = config,
        inputSchema = inputSchema,
        outputSchema = outputSchema,
        stateSchema = stateSchema,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
