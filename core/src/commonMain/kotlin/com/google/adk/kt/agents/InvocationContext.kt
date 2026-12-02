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

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.callbacks.BeforeToolCallbacksResult
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.runAfterToolCallbacksPipeline
import com.google.adk.kt.callbacks.runBeforeToolCallbacksPipeline
import com.google.adk.kt.callbacks.runOnToolErrorCallbacksPipeline
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.memory.MemoryService
import com.google.adk.kt.plugins.PluginManager
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.telemetry.EMPTY_JSON
import com.google.adk.kt.telemetry.Span
import com.google.adk.kt.telemetry.TelemetryAttributes
import com.google.adk.kt.telemetry.capturedJson
import com.google.adk.kt.telemetry.errorType
import com.google.adk.kt.telemetry.withSpan
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.NodeTool
import com.google.adk.kt.tools.SetModelResponseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.EventSink
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeInterruptedException
import com.google.adk.kt.workflow.findNodeInterruptedException
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmSynthetic
import kotlin.jvm.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonElement

/**
 * An invocation context represents the data of a single invocation of an agent.
 *
 * An invocation:
 * 1. Starts with a user message and ends with a final response.
 * 2. Can contain one or multiple agent calls.
 * 3. Is handled by runner.run_async().
 *
 * An invocation runs an agent until it does not request to transfer to another agent.
 *
 * An agent call:
 * 1. Is handled by agent.run().
 * 2. Ends when agent.run() ends.
 *
 * An LLM agent call is an agent with a BaseLLMFlow. An LLM agent call can contain one or multiple
 * steps.
 *
 * An LLM agent runs steps in a loop until:
 * 1. A final response is generated.
 * 2. The agent transfers to another agent.
 * 3. The end_invocation is set to true by any callbacks or tools.
 *
 * A step:
 * 1. Calls the LLM only once and yields its response.
 * 2. Calls the tools and yields their responses if requested.
 *
 * The summarization of the function response is considered another step, since it is another llm
 * call. A step ends when it's done calling llm and tools, or if the end_invocation is set to true
 * at any time.
 *
 * ```
 *    ┌─────────────────────── invocation ──────────────────────────┐
 *    ┌──────────── llm_agent_call_1 ────────────┐ ┌─ agent_call_2 ─┐
 *    ┌──── step_1 ────────┐ ┌───── step_2 ──────┐
 *    [call_llm] [call_tool] [call_llm] [transfer]
 * ```
 */
data class InvocationContext(
  // Required fields
  /** The current session of this invocation context. Readonly. */
  val session: Session,
  /** Configurations for live agents under this invocation. */
  val runConfig: RunConfig? = null,
  /**
   * The agent this invocation runs. For a node-rooted invocation this is a NodeViewAgent over the
   * running node, so `agent.name` and the other [BaseAgent] members stay correct.
   */
  val agent: BaseAgent,
  /**
   * The branch of the invocation context.
   *
   * The format is like agent_1.agent_2.agent_3, where agent_1 is the parent of agent_2, and agent_2
   * is the parent of agent_3.
   *
   * Branch is used when multiple sub-agents shouldn't see their peer agents' conversation history.
   */
  val branch: String? = null,
  /** The id of this invocation context. Readonly. */
  val invocationId: String = "e-" + Uuid.random(),

  // Services
  val artifactService: ArtifactService? = null,
  val memoryService: MemoryService? = null,
  val sessionService: SessionService? = null,

  // Configs
  /** Optional resumability configuration for this invocation. */
  val resumabilityConfig: ResumabilityConfig? = null,

  /**
   * Optional event-compaction configuration for this invocation.
   *
   * Threaded from the runner's [App][com.google.adk.kt.apps.App] so intra-invocation request
   * processors (e.g. token-threshold compaction) can read it. `null` when no compaction is
   * configured.
   */
  val eventsCompactionConfig: EventsCompactionConfig? = null,

  /**
   * Optional context cache configuration for this invocation, propagated from the
   * [App][com.google.adk.kt.apps.App]. When `null`, context caching is disabled for the invocation.
   */
  val contextCacheConfig: ContextCacheConfig? = null,

  // State
  /** The user content that started this invocation. Readonly. */
  val userContent: Content? = null,

  // Mutable state
  /** The state of the agent for this invocation. */
  val agentStates: MutableMap<String, TypedData> = concurrentMutableMapOf(),
  /** The end of agent status for each agent in this invocation. */
  val endOfAgents: MutableMap<String, Boolean> = concurrentMutableMapOf(),
  /**
   * Tools that each [LlmAgent] run under this context offers in addition to its own
   * [LlmAgent.tools]. Contexts copied for sub-agents share this map, so its tools reach them too.
   */
  val extraTools: MutableMap<String, BaseTool> = concurrentMutableMapOf(),
  /**
   * Framework-internal per-invocation data (see [ContextFrameworkData]). Kept as a dedicated holder
   * so its opt-in-requiring members stay off this public constructor. Not a public API by contract,
   * but the reference itself needs no opt-in; its fields do.
   */
  val frameworkData: ContextFrameworkData = ContextFrameworkData(),
  /**
   * Whether to end this invocation.
   *
   * Set to True in callbacks or tools to terminate this invocation.
   */
  @Volatile var isEndOfInvocation: Boolean = false,

  /** The manager for keeping track of plugins in this invocation. */
  val pluginManager: PluginManager = PluginManager(),

  /**
   * Per-invocation LLM-call counter for enforcing [RunConfig.maxLlmCalls]. Shared across contexts
   * derived via [copy] (sub-agents, transfers) so the cap spans the whole invocation; a context
   * built from the constructor starts fresh.
   */
  private val invocationCostManager: InvocationCostManager = InvocationCostManager(),

  /**
   * The node this invocation runs, set when rooted on a node graph rather than an agent tree. The
   * go-forward field; once [agent] is removed it holds the running unit for every invocation.
   * Readonly.
   */
  // Last, so positional calls and `componentN` keep their 1.1.0 order.
  val node: Node? = null,
) {

  /**
   * The 1.1.0 constructor, which had no [node]. Stays visible because javac skips hidden
   * constructors, so Java code written against 1.1.0 would otherwise fail to compile.
   */
  constructor(
    session: Session,
    runConfig: RunConfig? = null,
    agent: BaseAgent,
    branch: String? = null,
    invocationId: String = "e-" + Uuid.random(),
    artifactService: ArtifactService? = null,
    memoryService: MemoryService? = null,
    sessionService: SessionService? = null,
    resumabilityConfig: ResumabilityConfig? = null,
    eventsCompactionConfig: EventsCompactionConfig? = null,
    contextCacheConfig: ContextCacheConfig? = null,
    userContent: Content? = null,
    agentStates: MutableMap<String, TypedData> = concurrentMutableMapOf(),
    endOfAgents: MutableMap<String, Boolean> = concurrentMutableMapOf(),
    extraTools: MutableMap<String, BaseTool> = concurrentMutableMapOf(),
    frameworkData: ContextFrameworkData = ContextFrameworkData(),
    isEndOfInvocation: Boolean = false,
    pluginManager: PluginManager = PluginManager(),
    invocationCostManager: InvocationCostManager = InvocationCostManager(),
  ) : this(
    session = session,
    runConfig = runConfig,
    agent = agent,
    branch = branch,
    invocationId = invocationId,
    artifactService = artifactService,
    memoryService = memoryService,
    sessionService = sessionService,
    resumabilityConfig = resumabilityConfig,
    eventsCompactionConfig = eventsCompactionConfig,
    contextCacheConfig = contextCacheConfig,
    userContent = userContent,
    agentStates = agentStates,
    endOfAgents = endOfAgents,
    extraTools = extraTools,
    frameworkData = frameworkData,
    isEndOfInvocation = isEndOfInvocation,
    pluginManager = pluginManager,
    invocationCostManager = invocationCostManager,
    node = null,
  )

  init {
    // A node-view agent must carry its node so `node` exposes the running unit.
    require(agent !is NodeViewAgent || node != null) { "A node-view agent requires its node." }
  }

  /** The live run this invocation belongs to, or `null` on a turn-based one; see [LiveRun]. */
  internal val liveRun: LiveRun?
    get() = frameworkData.liveRun

  /**
   * The queue a live run reads the user's input from, or `null` where this context runs turn-based,
   * including the turn-based parts of a live run such as a single-turn agent. Contexts derived from
   * this one with [copy] or [branch] share it.
   */
  val liveRequestQueue: LiveRequestQueue?
    get() = liveRun?.requestQueue

  /** Returns whether the current invocation is resumable. */
  val isResumable: Boolean
    get() = resumabilityConfig?.isResumable == true

  /**
   * Counts this LLM call and enforces [RunConfig.maxLlmCalls].
   *
   * @throws LlmCallsLimitExceededException if the limit is exceeded.
   */
  fun incrementLlmCallsCount() {
    invocationCostManager.incrementAndEnforceLlmCallsLimit(runConfig)
  }

  /**
   * Creates a new InvocationContext for running [childAgent], derived from this context, keeping
   * the current [branch] unchanged.
   *
   * This is the default way an agent is entered (including via a `transfer_to_agent`): the branch
   * is only deepened explicitly where conversation history must be segregated (see [branch], used
   * by [ParallelAgent]). Mirrors Python ADK 1.x `BaseAgent._create_invocation_context`, which swaps
   * only the agent.
   *
   * @param childAgent The agent that will run under the returned context.
   * @return The new InvocationContext.
   */
  internal fun forAgent(childAgent: BaseAgent): InvocationContext =
    this.copy(agent = childAgent, node = null)

  /**
   * Returns a context for [childAgent] taking over a live conversation from this one.
   *
   * The session and [liveRequestQueue] carry over, but the run config's resumption handle does not:
   * it names this agent's live session, and the child would resume into it. ADK Python clears it on
   * transfer too.
   */
  internal fun forLiveChild(childAgent: BaseAgent): InvocationContext =
    forAgent(childAgent).copy(runConfig = runConfig?.forNewLiveSession())

  /**
   * Creates a new InvocationContext for a child agent, derived from this context. Appends the given
   * agent's name to the branch path.
   *
   * Use this only to isolate an agent's conversation history from its siblings (e.g.
   * [ParallelAgent]); a plain agent entry or transfer should use [forAgent] so the child shares the
   * parent's branch, matching Python ADK 1.x.
   *
   * @param childAgent The new agent for the branched context.
   * @return The new InvocationContext.
   */
  fun branch(childAgent: BaseAgent): InvocationContext {
    val newBranchPath =
      if (this.branch.isNullOrEmpty()) childAgent.name else "${this.branch}.${childAgent.name}"
    return this.copy(branch = newBranchPath, agent = childAgent, node = null)
  }

  /**
   * Returns a copy of this context rooted on [root], routing it to [agent] or [node] by type. Used
   * by the runner when it resolves which unit to run.
   */
  internal fun withRoot(root: Node): InvocationContext =
    if (root is BaseAgent) copy(agent = root, node = null)
    else copy(agent = NodeViewAgent(root), node = root)

  /** Set state of an agent explicitly. Does not implicitly initialize. */
  fun setAgentState(agentName: String, agentState: TypedData? = null, endOfAgent: Boolean = false) {
    if (endOfAgent) {
      endOfAgents[agentName] = true
      agentStates.remove(agentName)
    } else if (agentState != null) {
      agentStates[agentName] = agentState
      endOfAgents[agentName] = false
    } else {
      endOfAgents.remove(agentName)
      agentStates.remove(agentName)
    }
  }

  /** Resets the state of all sub-agents of the given agent recursively. */
  fun resetSubAgentStates(agentName: String) {
    val targetAgent = agent.findAgent(agentName) ?: return
    for (subAgent in targetAgent.subAgents) {
      setAgentState(subAgent.name, null, false) // Clear state
      resetSubAgentStates(subAgent.name) // Recurse
    }
  }

  /**
   * Populates agent states for the current invocation if it is resumable.
   *
   * For history events that contain agent state information, set the agentState and endOfAgent of
   * the agent that generated the event.
   *
   * For non-workflow agents, also set an initial agentState if it has already generated some
   * contents.
   */
  suspend fun populateInvocationAgentStates() {
    if (!isResumable) return
    val events = getEvents(currentInvocation = true)
    for (event in events) {
      val author = event.author
      val agentState = event.actions.agentState
      if (event.actions.endOfAgent) {
        endOfAgents[author] = true
        agentStates.remove(author)
      } else if (agentState != null) {
        agentStates[author] = agentState
        endOfAgents[author] = false
      } else if (author != "user" && event.content != null && !agentStates.containsKey(author)) {
        agentStates[author] = TypedData.MapValue(emptyMap())
        endOfAgents[author] = false
      }
    }
  }

  /**
   * Returns the current session's events from the in-memory [Session.events], which
   * [SessionService.appendEvent] keeps in sync. Reads memory rather than re-fetching from the
   * session service each step, matching Python, Java, and Go ADK.
   *
   * @param currentInvocation Whether to filter the events by the current invocation.
   * @param currentBranch Whether to filter the events by the current branch. The rule is
   *   author-asymmetric: a user event matches this branch, a descendant sub-branch, or no branch,
   *   and one carrying function responses must also answer a call issued on this branch or below,
   *   while every other event must sit on exactly this branch.
   * @return A list of events from the current session.
   */
  // suspend kept for the ReadonlyContext.getEvents contract; the read never suspends.
  @Suppress("RedundantSuspendModifier")
  suspend fun getEvents(
    currentInvocation: Boolean = false,
    currentBranch: Boolean = false,
  ): List<Event> {
    // One snapshot per call, so the filter and the id set derived from it cannot disagree.
    val allEvents: List<Event> = session.events.toList()
    var results: List<Event> = allEvents
    if (currentInvocation) {
      results = results.filter { it.invocationId == this.invocationId }
    }
    if (currentBranch) {
      // Only the user-response cross-check needs these; a null or empty branch skips it.
      val scopeBranch = branch
      // From the unfiltered session, so a reply to an earlier invocation's call keeps its id.
      val branchCallIds =
        if (scopeBranch.isNullOrEmpty()) emptySet()
        else branchFunctionCallIds(allEvents, scopeBranch)
      results = results.filter { isOnCurrentBranch(it, scopeBranch, branchCallIds) }
    }
    return results
  }

  /**
   * Returns whether [event] belongs to the branch this invocation is running on.
   *
   * A user event matches this branch, a descendant sub-branch, or no branch at all; one carrying
   * function responses must additionally answer a call issued on this branch or below, which is
   * what stops a reply leaking in from a parallel tree. Any other event must sit on exactly this
   * branch, so a descendant's own events stay hidden.
   */
  private fun isOnCurrentBranch(
    event: Event,
    scopeBranch: String?,
    branchCallIds: Set<String>,
  ): Boolean {
    val eventBranch = event.branch
    if (event.author != Role.USER) {
      return eventBranch == scopeBranch
    }
    if (!scopeBranch.isNullOrEmpty()) {
      val responseIds = event.functionResponses().mapNotNull { it.id }.toSet()
      if (responseIds.isNotEmpty() && responseIds.none { it in branchCallIds }) {
        return false
      }
    }
    return eventBranch == null ||
      scopeBranch == null ||
      eventBranch == scopeBranch ||
      (scopeBranch.isNotEmpty() && eventBranch.startsWith("$scopeBranch."))
  }

  /**
   * Returns the ids of function calls issued on this branch or on a descendant sub-branch.
   *
   * Branches are dot-joined, so the trailing dot keeps the prefix test on a segment boundary.
   */
  private fun branchFunctionCallIds(events: List<Event>, scopeBranch: String): Set<String> {
    val descendantPrefix = "$scopeBranch."
    return events
      .filter { event ->
        val eventBranch = event.branch
        !eventBranch.isNullOrEmpty() &&
          (eventBranch == scopeBranch || eventBranch.startsWith(descendantPrefix))
      }
      .flatMap { it.functionCalls() }
      .mapNotNull { it.id }
      .toSet()
  }

  /**
   * Returns whether to pause the invocation right after this event.
   *
   * "Pausing" an invocation is different from "ending" an invocation. A paused invocation can be
   * resumed later, while an ended invocation cannot.
   *
   * Pausing the current agent's run will also pause all the agents that depend on its execution,
   * i.e. the subsequent agents in a workflow, and the current agent's ancestors, etc.
   *
   * Note that parallel sibling agents won't be affected, but their common ancestors will be paused
   * after all the non-blocking sub-agents finished running.
   *
   * Both of the following conditions must hold to pause an invocation:
   * 1. The app is resumable ([isResumable]).
   * 2. The current event has a long running function call (this includes tool-confirmation / HITL
   *    requests, which are emitted as a synthetic long-running `adk_request_confirmation` call).
   *
   * Mirrors Python ADK 1.x `InvocationContext.should_pause_invocation`. (Pausing is tied to
   * resumability: only a resumable app checkpoints the paused point so a later turn can resume it.)
   *
   * @param event The current event.
   * @return Whether to pause the invocation right after this event.
   */
  fun shouldPauseInvocation(event: Event): Boolean {
    if (!isResumable) return false
    if (event.longRunningToolIds.isEmpty()) return false
    val functionCalls = event.functionCalls()
    if (functionCalls.isEmpty()) return false
    return functionCalls.any { it.id != null && it.id in event.longRunningToolIds }
  }

  /**
   * Returns whether any call on a paused long-running event in this invocation and branch remains
   * unanswered, scanning all events including the last.
   */
  internal suspend fun hasUnansweredPausedCall(): Boolean =
    unansweredPausedIds(includeAllCalls = true).isNotEmpty()

  /** Returns only the unanswered `longRunningToolIds` on paused events in this branch. */
  internal suspend fun unansweredPausedInterruptIds(): Set<String> =
    unansweredPausedIds(includeAllCalls = false)

  @OptIn(FrameworkInternalApi::class)
  private suspend fun unansweredPausedIds(includeAllCalls: Boolean): Set<String> {
    if (!isResumable && frameworkData.eventSink == null) return emptySet()
    val events = getEvents(currentInvocation = true, currentBranch = true)
    if (events.isEmpty()) return emptySet()
    val awaited = mutableSetOf<String>()
    for (event in events) {
      if (event.longRunningToolIds.isEmpty()) continue
      val calls = event.functionCalls()
      if (calls.none { it.id != null && it.id in event.longRunningToolIds }) continue
      if (includeAllCalls) calls.mapNotNullTo(awaited) { it.id }
      awaited.addAll(event.longRunningToolIds)
    }
    if (awaited.isEmpty()) return emptySet()
    val answered = mutableSetOf<String>()
    for (event in events) {
      for (response in event.functionResponses()) {
        response.id?.let { answered.add(it) }
      }
    }
    return awaited - answered
  }

  /**
   * Processes a list of function calls by executing them efficiently and safely.
   *
   * This handles parallel or sequential execution (per [RunConfig.toolExecutionMode]), argument
   * conversion, error processing, and merging all resulting [EventActions] and standard outputs.
   *
   * @param functionCalls List of [FunctionCall] instances to process.
   * @param tools A mapping from tool name to the available [BaseTool] instance.
   * @param filters Optional set of specific function call IDs to process; others will be skipped.
   * @param toolConfirmations Map of user-approved confirmations per function call ID.
   * @return A single merged [Event] containing all responses and actions, or `null` if no tools
   *   executed.
   */
  suspend fun handleFunctionCalls(
    functionCalls: List<FunctionCall>,
    tools: Map<String, BaseTool>,
    filters: Set<String> = emptySet(),
    toolConfirmations: Map<String, ToolConfirmation>? = null,
  ): Event? = handleFunctionCallsWith(functionCalls, tools, filters, toolConfirmations.orEmpty())

  /**
   * As [handleFunctionCalls], running each resolved tool through [toolRunner]. Given
   * [onCallFailed], as a live run gives it, a call that throws gets an error answer instead of
   * failing the others, and [onCallFailed] receives its id before that answer is queued.
   */
  internal suspend fun handleFunctionCallsWith(
    functionCalls: List<FunctionCall>,
    tools: Map<String, BaseTool>,
    filters: Set<String> = emptySet(),
    toolConfirmations: Map<String, ToolConfirmation> = emptyMap(),
    toolRunner: ToolRunner = DEFAULT_TOOL_RUNNER,
    onCallFailed: ((callId: String) -> Unit)? = null,
  ): Event? {
    // Filter function calls
    val filteredCalls =
      if (filters.isEmpty()) {
        functionCalls
      } else {
        functionCalls.filter { it.id == null || it.id in filters }
      }
    if (filteredCalls.isEmpty()) {
      return null
    }

    val functionResponseEvents =
      executeFunctionCalls(filteredCalls, tools, toolConfirmations, toolRunner, onCallFailed)
    if (functionResponseEvents.isEmpty()) {
      return null
    }

    val mergedEvent = mergeParallelFunctionResponseEvents(functionResponseEvents)
    // When multiple tool calls run in one turn, emit a synthetic merged span so the merged response
    // event is traceable in the Dev UI (parity with Python `trace_merged_tool_calls`).
    if (functionResponseEvents.size > 1) {
      recordMergedToolCallSpan(mergedEvent)
    }
    return mergedEvent
  }

  // Each call builds its own isolated ToolContext and EventActions; merging happens after awaitAll.
  // A call that pauses ends the batch, and the calls that finished before it keep their responses.
  @Suppress("UnsafeCoroutineCrossing")
  private suspend fun executeFunctionCalls(
    functionCalls: List<FunctionCall>,
    tools: Map<String, BaseTool>,
    toolConfirmations: Map<String, ToolConfirmation>,
    toolRunner: ToolRunner,
    onCallFailed: ((callId: String) -> Unit)?,
  ): List<Event> =
    when (runConfig?.toolExecutionMode ?: ToolExecutionMode.PARALLEL) {
      ToolExecutionMode.SEQUENTIAL -> {
        val finished = mutableListOf<Event>()
        for (functionCall in functionCalls) {
          try {
            executeFunctionCall(
                functionCall,
                tools,
                toolConfirmations[functionCall.id],
                toolRunner,
                onCallFailed,
              )
              ?.let(finished::add)
          } catch (e: NodeInterruptedException) {
            throw keepingResponses(e, finished)
          }
        }
        finished
      }
      ToolExecutionMode.PARALLEL -> {
        val results = arrayOfNulls<Event>(functionCalls.size)
        val pausedIds = arrayOfNulls<Set<String>>(functionCalls.size)
        val queuedInterrupts = List(functionCalls.size) { concurrentMutableMapOf<String, Unit>() }
        try {
          coroutineScope {
            functionCalls
              .mapIndexed { index, functionCall ->
                async {
                  try {
                    executeFunctionCall(
                        functionCall,
                        tools,
                        toolConfirmations[functionCall.id],
                        toolRunner,
                        onCallFailed,
                        queuedInterrupts[index],
                      )
                      .also { results[index] = it }
                  } catch (e: NodeInterruptedException) {
                    pausedIds[index] = e.interruptIds
                    throw e
                  }
                }
              }
              .awaitAll()
              .filterNotNull()
          }
        } catch (e: NodeInterruptedException) {
          val allInterruptIds = buildSet {
            for (ids in pausedIds) {
              if (ids != null) addAll(ids)
            }
            addAll(e.interruptIds)
            for (index in queuedInterrupts.indices) {
              if (results[index] == null) addAll(queuedInterrupts[index].keys)
            }
          }
          throw keepingResponses(
            NodeInterruptedException(e.requests, allInterruptIds),
            results.filterNotNull(),
          )
        }
      }
    }

  /**
   * Returns [pause] with the [finished] calls' plain results merged into its kept responses, as ADK
   * Python keeps them for the turn to save before it pauses. A live run keeps none.
   */
  private suspend fun keepingResponses(
    pause: NodeInterruptedException,
    finished: List<Event>,
  ): NodeInterruptedException {
    val kept = finished.filter(::isPlainResult)
    if (kept.isEmpty() || liveRequestQueue != null) return pause
    val merged = mergeParallelFunctionResponseEvents(kept)
    if (kept.size > 1) recordMergedToolCallSpan(merged)
    return NodeInterruptedException(pause.requests, pause.interruptIds, keptResponses = merged)
  }

  /**
   * Runs [functionCall] as [executeSingleFunctionCall] does. Given [onCallFailed], an exception or
   * a timeout that escapes the tool and its callbacks, or a cancellation from inside the call, gets
   * an error answer instead of being thrown, unless the call itself was cancelled.
   */
  private suspend fun executeFunctionCall(
    functionCall: FunctionCall,
    tools: Map<String, BaseTool>,
    toolConfirmation: ToolConfirmation?,
    toolRunner: ToolRunner,
    onCallFailed: ((callId: String) -> Unit)?,
    queuedInterrupts: MutableMap<String, Unit>? = null,
  ): Event? {
    if (onCallFailed == null) {
      return executeSingleFunctionCall(
        functionCall,
        tools,
        toolConfirmation,
        toolRunner,
        queuedInterrupts,
      )
    }
    return try {
      executeSingleFunctionCall(functionCall, tools, toolConfirmation, toolRunner, queuedInterrupts)
    } catch (e: CancellationException) {
      // A timeout or cancellation from inside the call; answerFailure rethrows an outer cancel.
      answerFailure(functionCall, tools, e, onCallFailed)
    } catch (e: Exception) {
      answerFailure(functionCall, tools, e, onCallFailed)
    } catch (e: NotImplementedError) {
      // A tool's TODO() is answered like an exception, as a failed stream's is.
      answerFailure(functionCall, tools, e, onCallFailed)
    }
  }

  /**
   * Returns the error answer to [functionCall], which failed with [e], after passing its id to
   * [onCallFailed]. Rethrows [e] when the call was cancelled or has no id to answer.
   */
  private suspend fun answerFailure(
    functionCall: FunctionCall,
    tools: Map<String, BaseTool>,
    e: Throwable,
    onCallFailed: (callId: String) -> Unit,
  ): Event {
    if (!currentCoroutineContext().isActive) throw e
    val callId = functionCall.id ?: throw e
    onCallFailed(callId)
    val resolvedTool = tools[functionCall.name]
    // No exception text or unregistered name is logged: either can carry user or model data.
    logger.warn {
      val failed = e::class.simpleName
      if (resolvedTool == null) "A live tool call failed ($failed)."
      else "Tool ${resolvedTool.name} failed in a live call ($failed)."
    }
    val tool = resolvedTool ?: MissingTool(functionCall.name.ifEmpty { UNNAMED_TOOL })
    // No actions: a failed call's writes are not applied.
    return Event(
      id = Uuid.random(),
      invocationId = invocationId,
      author = agent.name,
      content = internalErrorContent(tool, callId),
      branch = branch,
      customMetadata = mapOf(FAILED_LIVE_CALL_IDS_KEY to listOf(callId)),
    )
  }

  /** Emits the `execute_tool (merged)` span describing a merged parallel tool-call response. */
  private suspend fun recordMergedToolCallSpan(mergedEvent: Event) {
    withSpan("execute_tool (merged)") { span ->
      val mergedLabel = "(merged tools)"
      span[TelemetryAttributes.GEN_AI_OPERATION_NAME] = TelemetryAttributes.OPERATION_EXECUTE_TOOL
      span[TelemetryAttributes.GEN_AI_TOOL_NAME] = mergedLabel
      span[TelemetryAttributes.GEN_AI_TOOL_DESCRIPTION] = mergedLabel
      span[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS] = "N/A"
      span[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST] = EMPTY_JSON
      span[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE] = EMPTY_JSON
      span[TelemetryAttributes.GEN_AI_TOOL_CALL_ID] = mergedEvent.id
      span[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] = mergedEvent.id
      span[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE] = capturedJson {
        toTraceJson(mergedEvent.functionResponses().map { it.response })
      }
    }
  }

  /**
   * Executes a single function call synchronously and builds a corresponding response event.
   *
   * A name that resolves to no tool is answered with a function response listing available tools,
   * unless an error callback handles or fails it.
   */
  internal suspend fun executeSingleFunctionCall(
    functionCall: FunctionCall,
    tools: Map<String, BaseTool>,
    toolConfirmation: ToolConfirmation? = null,
    toolRunner: ToolRunner = DEFAULT_TOOL_RUNNER,
    queuedInterrupts: MutableMap<String, Unit>? = null,
  ): Event? {
    val resolvedTool = tools[functionCall.name]
    // The placeholder lets the tool callbacks answer a call the registry could not resolve.
    val tool = resolvedTool ?: MissingTool(functionCall.name.ifEmpty { UNNAMED_TOOL })
    val llmAgent = this.agent as? LlmAgent
    val toolContext =
      ToolContext(
          invocationContext = this,
          functionCallId = functionCall.id,
          toolConfirmation = toolConfirmation,
        )
        .also { it.queuedInterrupts = queuedInterrupts }

    val safeArgs = safeCastToMapStringAny(functionCall.args)
    val responseEventId = Uuid.random()

    // The span covers the tool callbacks too, as Python's `record_tool_execution` does.
    return withSpan("execute_tool ${tool.name}") { span ->
      // Recorded first, so a span whose callbacks fail still has them, as in Python.
      span.recordExecuteToolMeta(tool, toolContext, responseEventId, safeArgs)
      // 1. Run before tool callbacks
      val before = runBeforeToolCallbacks(llmAgent, tool, safeArgs, toolContext)
      val currentArgs = before.args
      val replacement = before.replacement
      if (currentArgs !== safeArgs) span.recordToolCallArgs(currentArgs)

      if (resolvedTool == null && replacement == null) {
        return@withSpan respondToolNotFound(
          span,
          llmAgent,
          tool,
          tools,
          currentArgs,
          toolContext,
          responseEventId,
        )
      }

      // 2. Execute the tool; a before-tool replacement skips it, but the after-tool callbacks run.
      var toolResult: Any =
        replacement
          ?: try {
            toolRunner(tool, toolContext, currentArgs)
          } catch (e: TimeoutCancellationException) {
            // A timeout the tool hit itself is its failure; an outer one cancels the call.
            if (!currentCoroutineContext().isActive) throw e
            runErrorBaseToolCallbacks(llmAgent, tool, currentArgs, toolContext, e) ?: throw e
          } catch (e: CancellationException) {
            // CancellationException is an Exception in Kotlin; rethrow before recovery sees it.
            throw e
          } catch (e: Exception) {
            // A Java tool blocking on `get()`/`join()` wraps a child's pause; propagate it.
            e.findNodeInterruptedException()?.let { throw it }
            // withSpan records the error that escapes it.
            runErrorBaseToolCallbacks(llmAgent, tool, currentArgs, toolContext, e) ?: throw e
          }

      // A long-running tool returning `Unit` defers: suppress the FR event so the function-call
      // event (which carries `longRunningToolIds`, hence is the turn's final response) ends the
      // turn
      // instead of re-invoking the model with an empty payload -- otherwise a tool that keeps
      // requesting input (e.g. request_input) loops. Every other value is emitted as a response.
      // Done before `runAfterToolCallbacks` to avoid wrapping `Unit` as `{result: Unit}`. See
      // [BaseTool.isLongRunning]. A task delegation's `Unit` defers too: its task node answers
      // it.
      if ((tool.isLongRunning || tool is TaskAgentTool) && toolResult === Unit) {
        return@withSpan null
      }
      // A returned FunctionResponse contributes its payload map and per-call scheduling; its name
      // and id are stamped below, since the call it answers is not the tool's to choose.
      val returnedScheduling = (toolResult as? FunctionResponse)?.scheduling
      val unwrapped = unwrapToolResult(toolResult)
      // A regular tool's `Unit`, or a `null` leaked by a Java tool that breaks the non-null `run`
      // contract, is Python's `None`: it answers as `{"result": null}`, since the spec requires
      // the
      // response to be a map. Only a long-running tool's or a task delegation's `Unit` defers.
      toolResult =
        if (unwrapped === Unit || unwrapped == null) mapOf(BaseTool.RESULT_KEY to null)
        else unwrapped

      // 3. Run after tool callbacks
      val rawResult = toolResult
      val afterResult = runAfterToolCallbacks(llmAgent, tool, currentArgs, toolContext, toolResult)
      if (afterResult != null) {
        toolResult = afterResult
      }

      detectReportedFailure(tool, toolContext, toolResult)?.let { errorType ->
        span[TelemetryAttributes.ERROR_TYPE] = errorType
        span.setErrorStatus(errorType)
      }
      span[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE] = capturedJson {
        toTraceJson(toFinalResponseMap(toolResult))
      }

      // The callbacks see the result as a map; what a user sees stays the tool's own output unless
      // a callback changed it, as in ADK Python.
      val shownResult =
        if (afterResult == null || afterResult == toFinalResponseMap(rawResult)) rawResult
        else afterResult
      buildResponseEvent(
        tool,
        toolResult,
        toolContext,
        responseEventId,
        shownResult,
        returnedScheduling,
      )
    }
  }

  /**
   * Answers a call to a tool name that resolves to nothing, giving the on-tool-error callbacks
   * first refusal and otherwise reporting the miss back to the model so it can retry. The
   * after-tool callbacks are skipped, mirroring Python's tool-lookup-failure branch.
   */
  private suspend fun respondToolNotFound(
    span: Span,
    llmAgent: LlmAgent?,
    tool: BaseTool,
    tools: Map<String, BaseTool>,
    args: Map<String, Any?>,
    toolContext: ToolContext,
    responseEventId: String,
  ): Event {
    val availableToolNames = tools.keys.joinToString(", ").ifEmpty { "none" }
    // Python raises a ValueError here; IllegalArgumentException is its Kotlin counterpart.
    val error =
      IllegalArgumentException(
        "$TOOL_NOT_FOUND_ERROR. The tools you can call are: $availableToolNames."
      )
    val recovered = runErrorBaseToolCallbacks(llmAgent, tool, args, toolContext, error)
    // Marked only after the callbacks return, so a cancelled callback leaves the span unset.
    span[TelemetryAttributes.ERROR_TYPE] = errorType(error)
    span.setErrorStatus(errorType(error))
    val response =
      recovered
        ?: run {
          // The name itself is model-provided, so only the shape of the miss is logged.
          logger.warn {
            "Model called a tool name that is not registered; ${tools.size} tool(s) available."
          }
          buildToolNotFoundResponse(tool.name, availableToolNames)
        }
    span[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE] = capturedJson {
      toTraceJson(toFinalResponseMap(response))
    }
    return buildResponseEvent(tool, response, toolContext, responseEventId)
  }

  /**
   * Returns the `error.type` of a failure [tool] reports in its final [response] without throwing.
   * A call asking for credentials or a confirmation is pausing, not failing, and a check that
   * throws is logged so it cannot fail the call.
   */
  @OptIn(ExperimentalAuthApi::class)
  private fun detectReportedFailure(
    tool: BaseTool,
    toolContext: ToolContext,
    response: Any?,
  ): String? {
    val actions = toolContext.actions
    if (
      actions.requestedAuthConfigs.isNotEmpty() || actions.requestedToolConfirmations.isNotEmpty()
    ) {
      return null
    }
    return try {
      tool.detectErrorInResponse(response)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // The exception may carry the response, so only its type is logged.
      logger.warn {
        "Failure check of a ${tool::class.simpleName} response threw ${e::class.simpleName}."
      }
      null
    }
  }

  /** Records the static `execute_tool` span attributes (parity with Python `trace_tool_call`). */
  private fun Span.recordExecuteToolMeta(
    tool: BaseTool,
    toolContext: ToolContext,
    eventId: String,
    args: Map<String, Any?>,
  ) {
    this[TelemetryAttributes.GEN_AI_OPERATION_NAME] = TelemetryAttributes.OPERATION_EXECUTE_TOOL
    this[TelemetryAttributes.GEN_AI_TOOL_NAME] = tool.name
    this[TelemetryAttributes.GEN_AI_TOOL_DESCRIPTION] = tool.description
    this[TelemetryAttributes.GEN_AI_TOOL_TYPE] = tool::class.simpleName ?: "unknown"
    this[TelemetryAttributes.GEN_AI_AGENT_NAME] = agent.name
    // Associate this client-side span with a remote MCP tool's destination resource (for AppHub),
    // when the tool carries the id in its custom metadata (parity with Python `trace_tool_call`).
    tool.customMetadata[TelemetryAttributes.GCP_MCP_SERVER_DESTINATION_ID]?.let {
      this[TelemetryAttributes.GCP_MCP_SERVER_DESTINATION_ID] = it.toString()
    }
    this[TelemetryAttributes.GCP_VERTEX_AGENT_INVOCATION_ID] = invocationId
    session.key.id?.let { this[TelemetryAttributes.GCP_VERTEX_AGENT_SESSION_ID] = it }
    this[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] = eventId
    toolContext.functionCallId?.let { this[TelemetryAttributes.GEN_AI_TOOL_CALL_ID] = it }
    // Empty placeholders; the ADK Dev UI JSON.parses these on every tool span. (Parity with
    // Python.)
    this[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST] = EMPTY_JSON
    this[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE] = EMPTY_JSON
    recordToolCallArgs(args)
  }

  private fun Span.recordToolCallArgs(args: Map<String, Any?>) {
    this[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS] = capturedJson { toTraceJson(args) }
  }

  private fun buildResponseEvent(
    tool: BaseTool,
    toolResult: Any?,
    toolContext: ToolContext,
    eventId: String,
    shownResult: Any? = toolResult,
    scheduling: FunctionResponseScheduling? = null,
  ): Event {
    return Event(
      id = eventId,
      invocationId = this.invocationId,
      author = this.agent.name,
      content =
        Content(
          role = Role.USER,
          parts =
            listOfNotNull(
              Part(
                functionResponse =
                  FunctionResponse(
                    name = tool.name,
                    response = toFinalResponseMap(toolResult),
                    id = toolContext.functionCallId,
                    // Stamped outside live runs too, so a tool's answers look the same in history.
                    scheduling = scheduling ?: tool.responseScheduling,
                  )
              ),
              skippedSummaryText(tool, toolResult, shownResult, toolContext)?.let {
                Part(text = it)
              },
            ),
        ),
      actions = toolContext.actions,
      branch = this.branch,
    )
  }

  /**
   * Returns the text ADK Python adds when a [NodeTool] call skips summarization: [shown] itself if
   * it is a string, else its JSON, so a UI that shows no function responses still shows it. Null
   * for other calls, errors and empty outputs.
   */
  @OptIn(ExperimentalNodeToolApi::class, FrameworkInternalApi::class)
  private fun skippedSummaryText(
    tool: BaseTool,
    result: Any?,
    shown: Any?,
    toolContext: ToolContext,
  ): String? {
    if (tool !is NodeTool || !toolContext.actions.skipSummarization) return null
    if (FunctionTool.ERROR_KEY in toFinalResponseMap(result)) return null
    return when (shown) {
      null,
      "",
      mapOf(BaseTool.RESULT_KEY to null) -> null
      is String -> shown
      else -> anyToJsonElement(shown).toString()
    }
  }

  private fun mergeParallelFunctionResponseEvents(events: List<Event>): Event {
    if (events.isEmpty()) throw IllegalArgumentException("No events to merge")
    if (events.size == 1) return events.single()

    val mergedContent =
      Content(role = "user", parts = events.mapNotNull { it.content?.parts }.flatten())

    val mergedActions = events.fold(EventActions()) { acc, event -> acc.mergeWith(event.actions) }
    val failedIds = events.flatMap { it.failedLiveCallIds() }
    val mergedMetadata =
      events
        .fold(emptyMap<String, Any?>()) { acc, event -> acc + event.customMetadata.orEmpty() }
        .let { if (failedIds.isEmpty()) it else it + (FAILED_LIVE_CALL_IDS_KEY to failedIds) }
        .ifEmpty { null }
    // New id: the first event's id belongs to its own tool span. Python also builds a new event.
    return events
      .first()
      .copy(
        id = Uuid.random(),
        content = mergedContent,
        actions = mergedActions,
        customMetadata = mergedMetadata,
      )
  }

  private suspend fun runBeforeToolCallbacks(
    llmAgent: LlmAgent?,
    tool: BaseTool,
    args: Map<String, Any?>,
    toolContext: ToolContext,
  ): BeforeToolCallbacksResult {
    if (llmAgent == null) return BeforeToolCallbacksResult(args, replacement = null)
    val allBeforeCallbacks = pluginManager.beforeToolCallbacks + llmAgent.beforeToolCallbacks
    return runBeforeToolCallbacksPipeline(allBeforeCallbacks, toolContext, tool, args)
  }

  /**
   * Finds the function call event in the current invocation that matches the function response id.
   */
  suspend fun findMatchingFunctionCall(functionResponseEvent: Event): Event? {
    val functionResponses = functionResponseEvent.functionResponses()
    if (functionResponses.isEmpty()) {
      return null
    }

    val targetId = functionResponses.first().id ?: return null
    val events = getEvents(currentInvocation = true)

    // Search backwards from the event before the current response event.
    return events.findLast { event -> event.functionCalls().any { it.id == targetId } }
  }

  private suspend fun runAfterToolCallbacks(
    llmAgent: LlmAgent?,
    tool: BaseTool,
    args: Map<String, Any?>,
    toolContext: ToolContext,
    toolResult: Any?,
  ): Any? {
    if (llmAgent == null) return null

    val result = toFinalResponseMap(toolResult)
    val pluginResult =
      runAfterToolCallbacksPipeline(
        pluginManager.afterToolCallbacks,
        toolContext,
        tool,
        args,
        result,
      )
    // Any map but the one the plugins were given is an answer, so the agent's callbacks don't run.
    if (pluginResult !== result) return pluginResult
    return runAfterToolCallbacksPipeline(
      llmAgent.afterToolCallbacks,
      toolContext,
      tool,
      args,
      result,
    )
  }

  private suspend fun runErrorBaseToolCallbacks(
    llmAgent: LlmAgent?,
    tool: BaseTool,
    args: Map<String, Any?>,
    toolContext: ToolContext,
    error: Exception,
  ): Any? {
    if (llmAgent == null) return null
    val allOnToolErrorCallbacks = pluginManager.onToolErrorCallbacks + llmAgent.onToolErrorCallbacks
    when (
      val result =
        runOnToolErrorCallbacksPipeline(allOnToolErrorCallbacks, toolContext, tool, args, error)
    ) {
      is CallbackChoice.Break -> return result.value
      is CallbackChoice.Continue -> return null
    }
  }

  /**
   * Converts a tool-call args or tool-response payload (JSON-native maps/lists/primitives) into a
   * [JsonElement] via the shared `adkJson` serializer, so tool span payloads serialize identically
   * on every platform.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun toTraceJson(payload: Any?): JsonElement = anyToJsonElement(payload)

  /**
   * Coerces an arbitrary payload into the `Map<String, Any?>` shape used by tool arguments and the
   * tool-callback pipeline. String-keyed entries are preserved verbatim, including `null` values;
   * only non-string keys are dropped. A non-[Map] payload becomes an empty map.
   */
  private fun safeCastToMapStringAny(value: Any?): Map<String, Any?> {
    if (value !is Map<*, *>) return emptyMap()
    return buildMap {
      for ((key, entryValue) in value) {
        if (key is String) put(key, entryValue)
      }
    }
  }

  private companion object {
    private val logger = LoggerFactory.getLogger(InvocationContext::class)
  }
}

/** Name reported for a function call the model emitted without one. */
private const val UNNAMED_TOOL = "<unnamed>"

/** Message prefix of the lookup failure handed to error callbacks; carries no model data. */
private const val TOOL_NOT_FOUND_ERROR = "No tool with the requested name is registered"

/**
 * Stands in for a tool name that resolved to nothing, so the tool callbacks receive a [BaseTool]
 * for a call that can never run (parity with Python's `BaseTool(name=…, description='Tool not
 * found')`).
 */
internal class MissingTool(name: String) : BaseTool(name = name, description = "Tool not found") {
  override fun declaration(): FunctionDeclaration? = null

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
    throw IllegalStateException(TOOL_NOT_FOUND_ERROR)
}

/**
 * Returns the error payload reported back to the model for a tool name it made up, naming
 * [available] tools it may call instead. Mirrors Python's `build_tool_not_found_response`.
 */
private fun buildToolNotFoundResponse(toolName: String, available: String): Map<String, Any?> =
  mapOf(
    "error" to
      "Invoking `$toolName()` failed as no tool with that name is available. The tools you can " +
        "call are: $available. You could retry, but it is IMPORTANT that you only call a tool " +
        "from that list."
  )

/**
 * Whether [event] is a tool result with no actions besides state, artifact and skip-summarization
 * changes, and neither a `finish_task` nor a `set_model_response` answer: any other action is a
 * step the paused turn never took. Mirrors Python's `_is_plain_result`, and also drops
 * `set_model_response`, whose final response event a kept answer would skip.
 */
@OptIn(ExperimentalAuthApi::class)
private fun isPlainResult(event: Event): Boolean {
  val controlActions =
    event.actions.copy(
      skipSummarization = false,
      stateDelta = concurrentMutableMapOf(),
      artifactDelta = concurrentMutableMapOf(),
    )
  return controlActions == EventActions() &&
    event.functionResponses().none {
      it.name == FinishTaskTool.NAME || it.name == SetModelResponseTool.NAME
    }
}

/**
 * Framework-internal per-invocation data holder. Groups scratch state used by ADK's own machinery
 * and the ADK Java interop so it stays off [InvocationContext]'s public constructor. The type
 * itself needs no opt-in; its public members are marked [FrameworkInternalApi].
 */
data class ContextFrameworkData(
  /**
   * Per-invocation scratch data shared across the invocation's callbacks and its sub-agent/branch
   * context copies. Mirrors Java ADK's `InvocationContext.callbackContextData()`.
   */
  @FrameworkInternalApi val callbackContextData: MutableMap<String, Any> = concurrentMutableMapOf(),
  /**
   * The workflow node path the agent runs at, or `null` outside a workflow. The contents processor
   * uses it to keep the agent's history to its own node path.
   */
  @FrameworkInternalApi val nodePath: String? = null,
  /**
   * The isolation scope the contents processor filters session events by: only events stamped with
   * this exact scope reach the model, so `null` sees only unscoped events.
   */
  @FrameworkInternalApi val isolationScope: String? = null,
  /**
   * The mode [LlmAgent.runNode] sets for the agent it runs, keyed to that agent so sub-agents and
   * transfer targets that inherit the copy do not take it; `null` outside a node run.
   */
  @FrameworkInternalApi val agentModeOverride: AgentModeOverride? = null,
  /**
   * The workflow node activation an agent node runs under, so its tools can run a sub-agent as a
   * child node there; `null` outside a node run.
   */
  @FrameworkInternalApi val nodeContext: Context? = null,
  /**
   * The invocation's event sink, which [Context.runNode] uses outside a node activation, as from a
   * tool; set by the node runner, or `null` when the invocation does not run on the node path.
   */
  @FrameworkInternalApi val eventSink: InvocationEventSink? = null,
  /**
   * The node run that a tool call started outside a node activation, so the contents processor
   * hides from it what its caller recorded after that call; `null` otherwise.
   */
  @FrameworkInternalApi val toolCallRun: ToolCallRun? = null,
) {
  /**
   * The live run this invocation belongs to, set by [openLiveRun], or `null` on a turn-based
   * invocation.
   *
   * Declared as a body property so it stays off every public signature; contexts derived with
   * [InvocationContext.copy] share this holder and therefore the same run. A [copy] of the holder
   * starts without one, so an agent node's copy runs turn-based unless [LlmAgent] passes the run
   * on.
   */
  @Volatile internal var liveRun: LiveRun? = null

  /**
   * True only while [LlmAgentTurn] emits kept sibling responses right before rethrowing
   * [com.google.adk.kt.workflow.NodeInterruptedException], so [LlmAgent]'s delegation loop keeps
   * collecting until the pause propagates. Scoped to one emit on the owning agent's holder.
   */
  @Volatile internal var emittingKeptResponses: Boolean = false

  /**
   * Paths of workflow nodes cancelled mid-run in this turn. Their events show progress rather than
   * a result, so a retry runs them again. Copies of the holder share them through [eventSink], so a
   * node a tool runs sees them too; a [copy] without one starts with none.
   */
  @OptIn(FrameworkInternalApi::class)
  internal val cancelledNodePaths: MutableMap<String, Unit>
    get() = eventSink?.cancelledNodePaths ?: ownCancelledNodePaths

  private var ownCancelledNodePaths: MutableMap<String, Unit> = concurrentMutableMapOf()

  /**
   * ID of this turn's user event, or `null` on a `newMessage = null` resume; shared via
   * [eventSink].
   */
  @OptIn(FrameworkInternalApi::class)
  internal val turnUserEventId: String?
    get() = eventSink?.turnUserEventId ?: ownTurnUserEventId

  @Volatile internal var ownTurnUserEventId: String? = null

  /**
   * Run IDs of the nodes that run without a parent activation, by the path of their ancestor agents
   * (empty for the root), so every top-level handoff of the invocation draws from one counter.
   */
  private var topLevelRunIds: MutableMap<String, ChildRunIds> = concurrentMutableMapOf()

  /** The next run ID for a top-level run of [name] under its ancestor agents' [parentPath]. */
  internal fun nextTopLevelRunId(parentPath: String, name: String): String =
    topLevelRunIds.getOrPut(parentPath) { ChildRunIds() }.next(name)

  /**
   * A copy without [liveRun] that shares the rest of this run's state, for a turn-based part. A
   * body property added later must be shared here too, or this copy resets it.
   */
  internal fun withoutLiveRun(): ContextFrameworkData =
    copy().also {
      it.ownCancelledNodePaths = ownCancelledNodePaths
      it.ownTurnUserEventId = ownTurnUserEventId
      it.topLevelRunIds = topLevelRunIds
    }
}

/**
 * A copy of this context that runs turn-based inside a live run; see
 * [ContextFrameworkData.withoutLiveRun].
 */
internal fun InvocationContext.withoutLiveRun(): InvocationContext =
  copy(frameworkData = frameworkData.withoutLiveRun())

/**
 * Returns a copy of this config for a fresh live session, with the resumption handle cleared and
 * the rest (including `transparent`) kept, as ADK Python's `run_config_for_new_live_session` does.
 *
 * `@JvmSynthetic` hides the top-level internal function from Java callers.
 */
@JvmSynthetic
internal fun RunConfig.forNewLiveSession(): RunConfig =
  copy(live = live.copy(sessionResumption = live.sessionResumption?.copy(handle = null)))

/** Runs one resolved tool call and returns its result, so a live run can stream a returned Flow. */
internal typealias ToolRunner =
  suspend (tool: BaseTool, context: ToolContext, args: Map<String, Any?>) -> Any

/**
 * Calls [BaseTool.run] everywhere except a connected live run, and fails the call when the tool
 * returns a [Flow].
 */
@get:JvmSynthetic
internal val DEFAULT_TOOL_RUNNER: ToolRunner = { tool, context, args ->
  val result = tool.run(context, args)
  check(result !is Flow<*>) {
    "Only a connected live run can stream a tool's Flow; return a value instead."
  }
  result
}

/**
 * Unwraps a [FunctionResponse] returned or emitted by a tool to its payload map, leaving any other
 * value as is.
 */
@JvmSynthetic
internal fun unwrapToolResult(value: Any?): Any? =
  if (value is FunctionResponse) value.response else value

/**
 * Returns [payload] as a function-response map: a [Map] keeps its string-keyed entries, and any
 * other value goes under [BaseTool.RESULT_KEY].
 */
@JvmSynthetic
internal fun toFinalResponseMap(payload: Any?): Map<String, Any?> {
  val map = if (payload is Map<*, *>) payload else mapOf(BaseTool.RESULT_KEY to payload)
  return buildMap { for ((key, value) in map) if (key is String) put(key, value) }
}

/**
 * The mode a workflow node wrapper runs [agent] in, keyed to that agent so it does not leak to
 * sub-agents or transfer targets when the invocation context is copied down. The type is public
 * only because it is a [ContextFrameworkData] property type; its constructor and members are
 * non-public.
 */
class AgentModeOverride
internal constructor(internal val agent: BaseAgent, internal val mode: AgentMode) {
  /** The steps [agent] has taken in this run, so `maxSteps` holds across its delegation rounds. */
  internal var stepsTaken: Int = 0
}

/**
 * The event sink of an invocation that runs on the node path, so a tool can run a node and store
 * its events. The type is public only because it is a [ContextFrameworkData] property type; its
 * constructor and members are non-public.
 */
class InvocationEventSink
internal constructor(
  internal val sink: EventSink,
  /** The invocation's [ContextFrameworkData.cancelledNodePaths], shared by every holder copy. */
  internal val cancelledNodePaths: MutableMap<String, Unit> = concurrentMutableMapOf(),
  /** Whether a node started under this sink may pause for input. */
  internal val canPause: Boolean = true,
  /**
   * Per-call maps recording interrupt IDs queued onto [sink] by standalone runs, so a sibling
   * cancelled while awaiting persistence does not lose an already-emitted interrupt.
   */
  internal val queuedInterrupts: List<MutableMap<String, Unit>> = emptyList(),
  /** ID of the user event appended for this turn, or `null` when resuming without a message. */
  internal val turnUserEventId: String? = null,
) {
  /** Returns this sink with [canPause] tightened by [allow] and [queued] appended when non-null. */
  internal fun forStandaloneRun(allow: Boolean, queued: MutableMap<String, Unit>?) =
    if (canPause == (canPause && allow) && queued == null) this
    else
      InvocationEventSink(
        sink,
        cancelledNodePaths,
        canPause && allow,
        if (queued == null) queuedInterrupts else queuedInterrupts + queued,
        turnUserEventId,
      )
}

/**
 * A node run that a tool call started outside a node activation. Its history leaves out the
 * non-compaction events with no node path or at [callerPath] recorded after [cutoffEventId], or all
 * of them if it is `null`, and likewise for each [outer] run. The type is public only because it is
 * a [ContextFrameworkData] property type; its constructor and members are non-public.
 */
class ToolCallRun
internal constructor(
  internal val cutoffEventId: String?,
  internal val callerPath: String?,
  internal val outer: ToolCallRun?,
)

/** The mode override set for [agent], or null when none is. */
@OptIn(FrameworkInternalApi::class)
internal fun ContextFrameworkData.modeOverrideFor(agent: BaseAgent): AgentMode? =
  agentModeOverride?.takeIf { it.agent === agent }?.mode

/**
 * Whether a node runs [agent] single-turn: it runs history-free unless it sets
 * [LlmAgent.includeContents], and a schema mismatch in its output saves nothing to
 * [LlmAgent.outputKey]. As in Python, only a node placement does this.
 */
internal fun ContextFrameworkData.isSingleTurnNode(agent: BaseAgent): Boolean =
  modeOverrideFor(agent) == AgentMode.SINGLE_TURN

/**
 * Whether [agent] runs single-turn by its node's mode override or else its own mode, which decides
 * its identity prompt, as Python checks `mode` there.
 */
internal fun ContextFrameworkData.runsSingleTurn(agent: BaseAgent): Boolean =
  (modeOverrideFor(agent) ?: (agent as? LlmAgent)?.mode) == AgentMode.SINGLE_TURN

/**
 * Per-invocation LLM-call counter for enforcing [RunConfig.maxLlmCalls]. The type is public only
 * because it is an [InvocationContext] constructor-property type; its constructor and members are
 * non-public.
 */
@OptIn(ExperimentalAtomicApi::class)
class InvocationCostManager internal constructor() {
  // Atomic so concurrent turns (e.g. sub-agents under a ParallelAgent) count without races.
  private val numberOfLlmCalls = AtomicInt(0)

  /**
   * Counts one LLM call and throws once the count exceeds a positive [RunConfig.maxLlmCalls]. A
   * null config or non-positive limit means unbounded.
   *
   * @throws LlmCallsLimitExceededException if the limit is exceeded.
   */
  internal fun incrementAndEnforceLlmCallsLimit(runConfig: RunConfig?) {
    val currentCount = numberOfLlmCalls.addAndFetch(1)
    if (runConfig != null && runConfig.maxLlmCalls > 0 && currentCount > runConfig.maxLlmCalls) {
      throw LlmCallsLimitExceededException(
        "Max number of llm calls limit of `${runConfig.maxLlmCalls}` exceeded"
      )
    }
  }
}
