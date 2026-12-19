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

@file:OptIn(FrameworkInternalApi::class, ExperimentalAtomicApi::class)

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.ChildRunIds
import com.google.adk.kt.agents.ChildRuns
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.InvocationEventSink
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ToolCallRun
import com.google.adk.kt.agents.failedLiveCallIds
import com.google.adk.kt.agents.matchesToolCallCaller
import com.google.adk.kt.agents.withToolCallRun
import com.google.adk.kt.agents.withoutLiveRun
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.types.Content
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Runs one node to completion and returns the context holding its results.
 *
 * This is where a node's declared behavior is applied: the timeout around an attempt, the retry
 * budget across attempts, and the stamping that gives every event its author and its place in the
 * graph. The scheduler reads `output`, `routes` and `interruptIds` off the returned context.
 */
internal class NodeRunner
private constructor(
  private val node: Node,
  private val invocationContext: InvocationContext,
  private val eventSink: EventSink,
  private val parent: Context? = null,
  private val runId: String = "1",
  private val useAsOutput: Boolean = false,
  private val resumeInputs: Map<String, Any?> = emptyMap(),
  private val useSubBranch: Boolean = false,
  private val overrideBranch: String? = null,
  private val overrideIsolationScope: String? = null,
  private val openInterrupts: Set<String> = emptySet(),
  private val handoffOutputOf: LlmAgent? = null,
  private val standalone: Boolean = false,
) {

  constructor(
    node: Node,
    parent: Context,
    runId: String = "1",
    useAsOutput: Boolean = false,
    resumeInputs: Map<String, Any?> = emptyMap(),
    useSubBranch: Boolean = false,
    overrideBranch: String? = null,
    overrideIsolationScope: String? = null,
    openInterrupts: Set<String> = emptySet(),
    handoffOutputOf: LlmAgent? = null,
    turnBased: Boolean = false,
    toolCallRun: ToolCallRun? = null,
  ) : this(
    node = node,
    invocationContext =
      parent.invocationContext
        .let { if (turnBased) it.withoutLiveRun() else it }
        .let { if (toolCallRun != null) it.withToolCallRun(toolCallRun) else it },
    eventSink = parent.requireNodeState().eventSink,
    parent = parent,
    runId = runId,
    useAsOutput = useAsOutput,
    resumeInputs = resumeInputs,
    useSubBranch = useSubBranch,
    overrideBranch = overrideBranch,
    overrideIsolationScope = overrideIsolationScope,
    openInterrupts = openInterrupts,
    handoffOutputOf = handoffOutputOf,
  )

  private val childRunIds = ChildRunIds()
  private val childRuns = ChildRuns()

  // A non-single-turn agent reads answers from its own history, so it skips the root scans.
  private val resumesItself: Boolean =
    node is BaseAgent &&
      (node !is LlmAgent || node.nodeMode(invocationContext) != AgentMode.SINGLE_TURN)

  // A root reads its invocation's events once, for its own answers and replay; a standalone node
  // never does.
  private val rootHistory: List<Event>? =
    if (parent == null && !standalone && !resumesItself) {
      ResumeScan.invocationEvents(invocationContext)
    } else {
      null
    }

  // A standalone node runs under its caller, if it has a path; a follow-up turn's sub-agent, or a
  // sub-agent a live root agent's tool runs, under its ancestor agents, as in ADK Python.
  private val nodePath: String =
    Context.buildNodePath(
      parent?.nodePath
        ?: (if (standalone) invocationContext.frameworkData.nodePath else null)
        ?: ancestorAgentPath(node),
      node.name,
      runId,
    )

  // Child nodes receive recovered answers from their parent's scan; only root runs scan here.
  private val resolvedResumeInputs: Map<String, Any?> =
    if (rootHistory != null) {
      ResumeScan.answersFor(rootHistory, nodePath, invocationContext.invocationId)
    } else {
      resumeInputs
    }

  // Python's runner opens the root workflow's span once per invocation, not once per attempt.
  private val tracesWholeRun: Boolean = parent == null && !standalone && node is Workflow
  private val runSpanEventIds = mutableListOf<String>()
  private val nestedInWorkflow: Boolean =
    generateSequence(parent) { it.parent }.any { it.node is Workflow }

  /** Runs the node, retrying per its policy, and returns the context of the final attempt. */
  suspend fun run(nodeInput: Any?, validateInput: Boolean = true): Context {
    replayRoot()?.let {
      return it
    }
    if (!tracesWholeRun) return runAttempts(nodeInput, validateInput)
    return traceRootWorkflow(
      node as Workflow,
      invocationContext.session.key.id,
      runSpanEventIds,
      failure = { it.requireNodeState().failure?.cause },
    ) {
      runAttempts(nodeInput, validateInput)
    }
  }

  private suspend fun runAttempts(nodeInput: Any?, validateInput: Boolean): Context {
    val policy = node.config.retryConfig
    var attempt = 1
    while (true) {
      // Snapshot child counters so a child-failure retry can rewind them.
      val countersAtStart =
        if (policy != null && node !is Workflow) childRunIds.snapshot() else null
      val activation = Activation(newContext(attempt))
      // Only the targets of a single-turn node's handoff read its input, not the nodes they start.
      val handoff = if (handoffOutputOf != null) EmptyCoroutineContext else HandoffInput.NONE
      val context = withContext(InNodeRun + handoff) { activation.run(nodeInput, validateInput) }
      val failure = context.requireNodeState().failure
      // Workflows set failure on context; parallel nodes leave retryConfig unset.
      if (failure != null && policy != null && policy.shouldRetry(failure.cause, attempt)) {
        delay(policy.delayFor(attempt))
        if (activation.childFailed && countersAtStart != null) {
          childRunIds.restore(countersAtStart)
        }
        // Wait until events queued by siblings (even cancelled ones) are persisted before rescan.
        eventSink.drain()
        attempt += 1
        continue
      }
      keepOpenInterrupts(context)
      return context
    }
  }

  /**
   * Keeps waiting on the interrupts a rerun started with when it ends without an output or route,
   * as only an answer closes them. A handoff waits for them too, and so does an interrupt of a
   * child the rerun no longer runs.
   */
  private fun keepOpenInterrupts(context: Context) {
    val state = context.requireNodeState()
    val hasResult = state.failure != null || context.hasProducedOutput || context.routes != null
    if (openInterrupts.isNotEmpty() && !hasResult) state.addInterruptIds(openInterrupts)
  }

  /**
   * On resume, completes a standalone root node from its recorded outcome instead of running it,
   * the way a workflow intercepts its children. Returns null when the node must run.
   */
  private suspend fun replayRoot(): Context? {
    if (rootHistory == null || node is Workflow) return null
    val segment = BranchPath.segment(node.name, runId)
    val recovered =
      ResumeScan.scan(rootHistory, basePath = "", invocationContext.invocationId)[segment]
    // A root runs like a dynamic child: one that left events but no outcome runs again. A
    // single-turn node's top-level target replied for that node, so its reply reads as that node's.
    val interception =
      ResumeScan.intercept(node, recovered, dynamic = true, outputOf = handoffOutputOf ?: node)
    if (interception.shouldRun) return null
    val context = newContext(attempt = 1)
    interception.output?.let { context.output = it }
    interception.route?.let { context.routes = it }
    interception.transferToAgent?.let { context.actions.transferToAgent = it }
    context.requireNodeState().addInterruptIds(interception.interrupts)
    Activation(context).flushPending()
    return context
  }

  private fun newContext(attempt: Int): Context =
    Context(
      invocationContext = childInvocationContext(),
      node = node,
      eventSink = eventSink,
      parent = parent,
      runId = runId,
      attemptCount = attempt,
      resumeInputs = resolvedResumeInputs,
      useAsOutput = useAsOutput,
      nodePath = nodePath,
      // A retried workflow restarts node numbering, so finished nodes replay under their paths.
      childRunIds = if (node is Workflow) ChildRunIds() else childRunIds,
      childRuns = if (node is Workflow) ChildRuns() else childRuns,
      isolationScope = overrideIsolationScope,
    )

  private fun childInvocationContext(): InvocationContext =
    scheduledInvocationContext(invocationContext, overrideBranch, useSubBranch, node.name, runId)

  /**
   * State for a single execution of [node].
   *
   * Runs the node, stamps each emitted event with its author and path, and forwards it to the event
   * sink. If the stream includes events from nested nodes (such as a sub-workflow or child agent),
   * we pass them through without re-applying their routing or agent transfers. When the node
   * finishes, we send one final event for any output, routes, or state changes that weren't already
   * sent on an earlier event.
   */
  private inner class Activation(val context: Context) {
    private val nodeState = context.requireNodeState()
    private val spanEventIds = if (tracesWholeRun) runSpanEventIds else mutableListOf()
    var childFailed = false
      private set

    suspend fun run(nodeInput: Any?, validateInput: Boolean): Context {
      val frameworkData = context.invocationContext.frameworkData
      val cancelledNodePaths = frameworkData.cancelledNodePaths
      val failedNodePaths = frameworkData.failedNodePaths
      try {
        try {
          runAttempt(nodeInput, validateInput)
        } catch (e: NodeInterruptedException) {
          // A dispatched child paused or raiseOnWait aborted; interrupts are already recorded.
          nodeState.childWaiting = true
        }
        flushPending()
      } catch (e: DynamicNodeFailedException) {
        // The child already emitted its error event; adopt its failure without sending another.
        childFailed = true
        nodeState.failure = NodeExecutionFailure(e.error, e.errorNodePath)
      } catch (e: CancellationException) {
        // This node's own timeout already surfaced as a NodeTimeoutException, so a cancellation
        // reaching here is an outer scope tearing the node down and must not be retried.
        cancelledNodePaths[nodeState.nodePath] = Unit
        failedNodePaths -= nodeState.nodePath
        throw e
      } catch (e: Exception) {
        fail(e)
      }
      // A node that swallowed the cancellation is cut short too; a clean finish clears the record.
      if (currentCoroutineContext().isActive) cancelledNodePaths -= nodeState.nodePath
      else cancelledNodePaths[nodeState.nodePath] = Unit
      if (nodeState.failure != null) failedNodePaths[nodeState.nodePath] = Unit
      else failedNodePaths -= nodeState.nodePath
      return context
    }

    /**
     * Runs one attempt in the node's span, or in the root workflow's span when that covers the
     * whole run. The input request a node raises is sent inside the span too.
     */
    private suspend fun runAttempt(nodeInput: Any?, validateInput: Boolean) {
      suspend fun attempt() {
        try {
          runWithinTimeout(nodeInput, validateInput)
        } catch (e: NodeInterruptedException) {
          // The node asked for input; a request that fails to send fails this node.
          val requests = e.requests
          if (requests.isEmpty()) throw e
          for (request in requests) dispatch(request.toEvent())
        }
      }
      if (tracesWholeRun) return attempt()
      traceNode(
        node,
        invocationContext.session.key.id,
        nestedInWorkflow,
        spanEventIds,
        failure = { nodeState.failure?.cause },
      ) {
        attempt()
      }
    }

    /**
     * Runs one attempt, bounding it by the node's timeout when one is set. A timeout cancels the
     * attempt and surfaces as a [NodeTimeoutException], which is an ordinary failure the retry
     * policy can act on.
     */
    private suspend fun runWithinTimeout(nodeInput: Any?, validateInput: Boolean) {
      val timeout = node.config.timeout
      if (timeout == null) {
        withActivationJob {
          asBaseNode(node).run(context, nodeInput, validateInput).collect(::dispatch)
        }
        return
      }
      try {
        withTimeout(timeout) {
          withActivationJob {
            asBaseNode(node).run(context, nodeInput, validateInput).collect(::dispatch)
          }
        }
      } catch (e: TimeoutCancellationException) {
        // Only relabel our own timeout: if an outer scope already cancelled us the coroutine is no
        // longer active, so rethrow the cancellation rather than blaming this node.
        if (currentCoroutineContext().isActive) throw NodeTimeoutException(node.name, timeout, e)
        else throw e
      }
    }

    /**
     * Runs [block] with this activation's job set and then cancels the job, so work started for the
     * attempt outside its coroutine ends with it. The job is a supervisor, so one failed call does
     * not cancel the others.
     */
    private suspend inline fun withActivationJob(block: () -> Unit) {
      val job = SupervisorJob(currentCoroutineContext()[Job])
      nodeState.activationJob = job
      try {
        block()
      } finally {
        job.cancel()
      }
    }

    /**
     * Records the event on [context], then sends it, or what [withoutDroppedOutput] leaves of it
     * when a `useAsOutput` child holds this node's output.
     */
    private suspend fun dispatch(event: Event) {
      spanEventIds += event.id
      val checked = withCheckedStateDelta(withHandoffOutput(event))
      val outputKept = track(checked)
      val outgoing = if (outputKept) checked else withoutDroppedOutput(checked)
      if (outgoing != null) send(outgoing)
    }

    /** Marks this hop's final reply as the output of the single-turn node that handed off. */
    private fun withHandoffOutput(event: Event): Event {
      val owner = handoffOutputOf ?: return event
      // Any reply of this hop's run, an inner agent's too, so a second fails as a second output; a
      // delegated task is a node of its own.
      return owner.markHandoffOutput(event)
    }

    /** Returns [event] with its state delta as the state schema reads it. */
    private fun withCheckedStateDelta(event: Event): Event {
      val delta = context.checkedStateDelta(event.actions.stateDelta)
      return if (delta === event.actions.stateDelta) event
      else event.copy(actions = event.actions.copy(stateDelta = delta))
    }

    /**
     * Updates [context] with any output, interrupts, or routing carried by [event]. Returns false
     * if a `useAsOutput` child holds this node's output, so the event's own output was dropped.
     */
    private fun track(event: Event): Boolean {
      val outputKept =
        when {
          event.output != null -> nodeState.produceOutput(event.output)
          // A final message-as-output event has no separate output; its content is the output.
          event.isMessageAsOutput -> nodeState.produceOutput(event.content)
          else -> true
        }
      if (event.longRunningToolIds.isNotEmpty()) nodeState.addInterruptIds(event.longRunningToolIds)
      // A live long-running call whose invocation threw no longer waits on the caller.
      val failedIds = event.failedLiveCallIds()
      if (failedIds.isNotEmpty()) nodeState.removeInterruptIds(failedIds)
      // Only apply routing from this node's own events; events from nested nodes were already
      // handled at their own level.
      val isOwnEvent = event.author.isEmpty() || event.author == node.name
      if (isOwnEvent) {
        event.actions.route?.let {
          context.routes = it
          nodeState.routesEmitted = true
        }
        event.actions.transferToAgent?.let { context.actions.transferToAgent = it }
      }
      return outputKept
    }

    /**
     * Returns [event] without the output this node produced after delegating its output, or null if
     * the event has no content, long-running tool ids or actions to send without it. A
     * message-as-output event becomes a plain message, so its text is not read back as the output.
     */
    private fun withoutDroppedOutput(event: Event): Event? {
      val carriesMore =
        event.content != null ||
          event.longRunningToolIds.isNotEmpty() ||
          event.actions != EventActions()
      if (!carriesMore) return null
      return event.copy(output = null, nodeInfo = event.nodeInfo?.copy(messageAsOutput = false))
    }

    /** Stamps the event, flushes any pending deltas onto it (unless partial), and sends it. */
    private suspend fun send(event: Event) {
      // When content carries message-as-output, clear output to prevent duplicate text on the wire.
      val stamped = stamp(if (event.isMessageAsOutput) event.copy(output = null) else event)
      // Reject a pause before withPendingDeltas takes the deltas, so fail() puts them on the error.
      (nodeState.eventSink as? PauseRejectingSink)?.rejectPause(stamped)
      val outgoing = if (stamped.partial) stamped else withPendingDeltas(stamped)
      nodeState.eventSink.send(outgoing)

      if (outgoing.output != null) {
        nodeState.markOutputEmitted()
      } else if (
        event.isMessageAsOutput && context.hasProducedOutput && !nodeState.hasEmittedOutput
      ) {
        // The output was already sent as this event's content, so mark it emitted to avoid sending
        // a duplicate output event in flushPending.
        nodeState.markOutputEmitted()
      }
    }

    /** Emits a final event for any output, routes, or deltas not yet sent on an event. */
    suspend fun flushPending() {
      val hasPendingOutput = context.hasProducedOutput && !nodeState.hasEmittedOutput
      val hasPendingRoute = context.routes != null && !nodeState.routesEmitted
      val hasDeltas =
        context.actions.stateDelta.isNotEmpty() || context.actions.artifactDelta.isNotEmpty()
      if (!hasPendingOutput && !hasPendingRoute && !hasDeltas) return

      val event =
        stamp(
          Event(
            output = if (hasPendingOutput) context.output else null,
            actions = EventActions(route = if (hasPendingRoute) context.routes else null),
          )
        )
      nodeState.eventSink.send(withPendingDeltas(event))

      if (hasPendingOutput) nodeState.markOutputEmitted()
      if (hasPendingRoute) nodeState.routesEmitted = true
    }

    /** Records the exception as a node failure and emits an error event carrying pending deltas. */
    private suspend fun fail(e: Exception) {
      // Only Exceptions become node failures; Errors are fatal and propagate. Each failed attempt
      // is reported so a retried node's history shows every try, and pending state deltas ride the
      // error event so state changes made before the failure are not lost.
      val errorEvent =
        withPendingDeltas(
          stamp(Event(errorCode = RetryConfig.errorTypeName(e), errorMessage = e.message ?: ""))
        )
      nodeState.eventSink.send(errorEvent, nodeFailure = e)
      nodeState.failure = NodeExecutionFailure(e, context.nodePath)
    }

    /**
     * Moves the context's pending deltas onto the event, so each change is written exactly once.
     */
    private fun withPendingDeltas(event: Event): Event {
      val stateDelta = context.actions.stateDelta
      val artifactDelta = context.actions.artifactDelta
      if (stateDelta.isEmpty() && artifactDelta.isEmpty()) return event

      event.actions.stateDelta.putAll(stateDelta)
      event.actions.artifactDelta.putAll(artifactDelta)
      stateDelta.clear()
      artifactDelta.clear()
      return event
    }

    /** Attributes an event to its author and to the node activation that produced it. */
    private fun stamp(event: Event): Event =
      event.copy(
        author = context.eventAuthor.ifEmpty { node.name },
        invocationId = context.invocationContext.invocationId,
        branch = event.branch ?: context.invocationContext.branch,
        isolationScope = event.isolationScope ?: context.isolationScope,
        nodeInfo =
          (event.nodeInfo ?: NodeInfo()).copy(
            path = context.nodePath,
            outputFor =
              if (event.output != null || event.isMessageAsOutput) {
                nodeState.outputFor
              } else {
                event.nodeInfo?.outputFor
              },
            // Marked, so that a stored session reads the output back as a message, not as a map.
            messageAsOutput = event.nodeInfo?.messageAsOutput == true || event.output is Content,
          ),
      )
  }

  companion object {
    /**
     * Runs [node] standalone, outside any node activation, as for a tool call: under the caller's
     * node path if any, sending its events to [sink]; [node] itself is never replayed. A pause
     * fails [node] before its request is stored, since a standalone run cannot pause yet. A run
     * that the tool call [callId] starts does not read what its caller, such as a live agent that
     * keeps talking, records after that call.
     */
    suspend fun runStandalone(
      node: Node,
      invocationContext: InvocationContext,
      sink: EventSink,
      runId: String,
      input: Any?,
      useSubBranch: Boolean,
      overrideBranch: String?,
      overrideIsolationScope: String?,
      callId: String? = null,
    ): Context {
      val frameworkData = invocationContext.frameworkData
      val parentPath = frameworkData.nodePath ?: ancestorAgentPath(node)
      val toolCallRun =
        callId?.let { startToolCallRun(invocationContext, it) } ?: frameworkData.toolCallRun
      return NodeRunner(
          node = node,
          // The caller's node context and mode are its own, not the child's. As in ADK Python, the
          // child keeps the end flag, so a child agent started after endInvocation() does not run.
          // The child runs turn-based even in a live run, since the live input has one reader.
          invocationContext =
            invocationContext.copy(
              frameworkData =
                frameworkData
                  .copy(nodeContext = null, agentModeOverride = null, toolCallRun = toolCallRun)
                  .also { it.liveRun = null }
            ),
          eventSink = PauseRejectingSink(sink),
          runId = runId,
          useSubBranch = useSubBranch,
          overrideBranch = overrideBranch,
          overrideIsolationScope = overrideIsolationScope ?: taskScope(node, parentPath, runId),
          standalone = true,
        )
        // Context.runNode already validated [input] against [node]'s input schema.
        .run(nodeInput = input, validateInput = false)
    }

    /**
     * The run that the tool call [callId] starts, cut off at that call's event, or at the caller's
     * latest event if the call is not stored yet, and nested in the run its caller is in, if any.
     * When the caller held the call, so the run's events at [runPath] were stored first, the cutoff
     * is the caller's latest event before the run's first stored one.
     */
    fun startToolCallRun(
      context: InvocationContext,
      callId: String,
      runPath: String? = null,
    ): ToolCallRun {
      val frameworkData = context.frameworkData
      // One snapshot, as nodes may add and remove their input events meanwhile.
      val events = context.session.events.toList()
      // An earlier invocation, or another node, may have used the same call id.
      val ownInvocation = { event: Event -> event.invocationId == context.invocationId }
      val callIndex = events.indexOfLast { event ->
        ownInvocation(event) &&
          event.nodeInfo?.path.orEmpty() == frameworkData.nodePath.orEmpty() &&
          event.isolationScope.let { it == null || it == frameworkData.isolationScope } &&
          event.functionCalls().any { it.id == callId }
      }
      val runStart =
        if (runPath == null) -1
        else
          events.indexOfFirst { event ->
            val path = event.nodeInfo?.path
            ownInvocation(event) && (path == runPath || path?.startsWith("$runPath/") == true)
          }
      val callEvent = events.getOrNull(callIndex)?.takeIf { runStart < 0 || callIndex < runStart }
      val beforeRun = if (runStart >= 0) events.subList(0, runStart) else events
      // The fallback is the latest event the filter counts as the caller's, so earlier ones stay.
      val cutoff =
        callEvent
          ?: beforeRun.lastOrNull {
            it.matchesToolCallCaller(frameworkData.nodePath, frameworkData.isolationScope)
          }
      return ToolCallRun(
        cutoff?.id,
        frameworkData.nodePath,
        frameworkData.toolCallRun,
        frameworkData.isolationScope,
      )
    }

    /**
     * Runs [node] at the top of the invocation, beside the root node that [root] ran, as part of
     * [toolCallRun] if set, and returns its context.
     */
    suspend fun runAtTopLevel(
      node: Node,
      root: Context,
      handoffOutputOf: LlmAgent? = null,
      turnBased: Boolean = false,
      toolCallRun: ToolCallRun? = null,
    ): Context =
      runTopLevelHop(
        node,
        root.invocationContext
          .let { if (turnBased) it.withoutLiveRun() else it }
          .let { if (toolCallRun != null) it.withToolCallRun(toolCallRun) else it },
        root.requireNodeState().eventSink,
        input = null,
        handoffOutputOf = handoffOutputOf,
      )

    /**
     * Runs [node] without a parent activation, under its ancestor agents' path, with a run ID from
     * the invocation's shared top-level counter, and a task scope when it is a task agent.
     */
    private suspend fun runTopLevelHop(
      node: Node,
      invocationContext: InvocationContext,
      sink: EventSink,
      input: Any?,
      handoffOutputOf: LlmAgent? = null,
    ): Context {
      validateRootNodeName(node)
      val parentPath = ancestorAgentPath(node)
      val id = invocationContext.frameworkData.nextTopLevelRunId(parentPath.orEmpty(), node.name)
      return NodeRunner(
          node = node,
          invocationContext = invocationContext,
          eventSink = sink,
          runId = id,
          overrideIsolationScope = taskScope(node, parentPath, id),
          handoffOutputOf = handoffOutputOf,
        )
        .run(nodeInput = input)
    }

    /**
     * Runs [node] as the root of [context]; only the [com.google.adk.kt.runners.Runner] should
     * collect it. Each non-partial event suspends the emitting node until the Runner persists and
     * emits it, so a successor sees committed state deltas and an error event is stored before its
     * exception surfaces; partial events do not wait. If the collector throws a non-cancellation
     * Exception, this attaches each queued node failure to it as suppressed.
     */
    fun runRoot(node: Node, context: InvocationContext): Flow<Event> =
      withEventSink(context) { rootContext, sink -> runRootLoop(node, rootContext, sink) }

    /**
     * Runs [body] on a copy of [context] whose event sink, on which tools run nodes, feeds this
     * flow as [runRoot] describes; once the collector stops, the sink throws
     * [EventSinkClosedException]. [body]'s returned failure is thrown after every event sent before
     * it. With [ownEventsInStep], [body]'s own events wait even when partial, as a direct emit
     * does, and a collector that stops while [body] waits on one throws into that send instead of
     * cancelling [body].
     */
    // Confined to the flow's coroutineScope: async sends to channel, and emit runs on the collector
    // coroutine.
    @Suppress("UnsafeCoroutineCrossing")
    fun withEventSink(
      context: InvocationContext,
      ownEventsInStep: Boolean = false,
      body: suspend (InvocationContext, EventSink) -> Throwable?,
    ): Flow<Event> = flow {
      // The senders still waiting for their events to be handled, each mapped to whether it is own.
      val waiting = concurrentMutableMapOf<CompletableDeferred<Unit>, Boolean>()
      // What the collector threw when it stopped.
      val stop = AtomicReference<Throwable?>(null)
      val bodyEnded = AtomicBoolean(false)
      val failure = coroutineScope {
        val channel = Channel<QueuedEvent>(Channel.BUFFERED)

        suspend fun send(event: Event?, nodeFailure: Exception?, own: Boolean) {
          try {
            // A late sender, after the collector stopped or [body] ended, finds the sink closed
            // too.
            if (stop.load() != null || bodyEnded.load()) throw EventSinkClosedException()
            if (event != null && event.partial && !own) {
              channel.sendOrClosed(QueuedEvent(event, processed = null, nodeFailure))
              return
            }
            val processed = CompletableDeferred<Unit>()
            waiting[processed] = own
            try {
              channel.sendOrClosed(QueuedEvent(event, processed, nodeFailure))
              processed.await()
            } finally {
              waiting.remove(processed)
            }
          } catch (e: EventSinkClosedException) {
            // As a direct emit would, [body]'s own send throws what the collector threw.
            throw if (own) stop.load() ?: e else e
          }
        }

        fun sinkFor(own: Boolean): EventSink =
          object : EventSink {
            override suspend fun send(event: Event, nodeFailure: Exception?) =
              send(event, nodeFailure, own)

            override suspend fun drain() = send(event = null, nodeFailure = null, own)
          }

        val failureDeferred = async {
          try {
            val sink = sinkFor(own = false)
            val ownSink = if (ownEventsInStep) sinkFor(own = true) else sink
            // Every context derived from this one copies the sink. A copy of the holder starts
            // without the live run, so pass it on.
            val frameworkData =
              context.frameworkData.copy(eventSink = InvocationEventSink(sink)).also {
                it.liveRun = context.frameworkData.liveRun
              }
            body(context.copy(frameworkData = frameworkData), ownSink)
          } finally {
            bodyEnded.store(true)
            // Explicit cause: no-arg close() fails to link against kotlinx-coroutines < 1.11.
            val unused = channel.close(cause = null)
          }
        }
        var callerStop: Throwable? = null
        try {
          for ((event, processed, nodeFailure) in channel) {
            if (event == null) {
              processed?.complete(Unit)
              continue
            }
            try {
              emit(event)
            } catch (e: Exception) {
              if (e !is CancellationException) {
                // A cancelled node cannot record its failure, so attach the failure here.
                if (nodeFailure != null) e.addSuppressed(nodeFailure)
                // The queue can also contain other error events, so attach their failures.
                while (true) {
                  val queued = channel.tryReceive().getOrNull() ?: break
                  queued.nodeFailure?.let { e.addSuppressed(it) }
                }
              }
              throw e
            }
            processed?.complete(Unit)
          }
        } catch (e: Throwable) {
          // Only the collector stops while this job is active; otherwise the job was cancelled.
          val collectorStopped = currentCoroutineContext().isActive
          stop.store(e)
          // Lets go every sender at once, even one that ignores cancellation.
          channel.cancel(EventSinkClosedException())
          var bodyWaits = false
          for ((processed, own) in waiting) {
            // An own sender let go already but not yet resumed waits no more.
            val released =
              processed.completeExceptionally(if (own) e else EventSinkClosedException())
            bodyWaits = bodyWaits || (own && released)
          }
          if (!collectorStopped || !ownEventsInStep) throw e
          if (!bodyWaits) {
            // An idle [body] is cancelled, but a failure it already returned still ends the flow,
            // as its emit would have taken the stop: an Error wins. Else the failure ends it, and
            // the Runner's catch operator attaches the stop to it as suppressed.
            failureDeferred.cancel()
            val ended =
              try {
                failureDeferred.await()
              } catch (cancelled: CancellationException) {
                null
              }
            if (ended == null || e is Error) throw e
            throw ended
          }
          // [body] then ends on its own, as when its emit throws.
          callerStop = e
        }
        val bodyFailure = failureDeferred.await()
        // The collector's exception still ends the flow when [body] ends without its own.
        if (bodyFailure == null && callerStop != null) throw callerStop
        bodyFailure
      }
      if (failure != null) throw failure
    }

    /**
     * Runs [rootNode] and follows any `transfer_to_agent` handoffs across the agent tree until an
     * agent finishes without transferring, pauses, or fails.
     */
    private suspend fun runRootLoop(
      rootNode: Node,
      invocationContext: InvocationContext,
      sink: EventSink,
    ): Throwable? {
      val frameworkData = invocationContext.frameworkData
      (rootNode as? BaseAgent)?.parentAgent?.let { firstParent ->
        var prefix = ""
        for (ancestor in generateSequence(firstParent) { it.parentAgent }.toList().asReversed()) {
          val id = frameworkData.nextTopLevelRunId(prefix, ancestor.name)
          prefix = Context.buildNodePath(prefix.ifEmpty { null }, ancestor.name, id)
        }
      }
      val input: Any? = if (rootNode is BaseAgent) null else invocationContext.userContent
      val first = runTopLevelHop(rootNode, invocationContext, sink, input)
      val last =
        followHandoffs(rootNode, first, parent = null) { agent, parent ->
          if (parent == null) {
            runTopLevelHop(agent, invocationContext, sink, input = null)
          } else {
            validateNodeName(agent.name)
            val id = parent.requireNodeState().nextChildRunId(agent.name)
            NodeRunner(
                node = agent,
                parent = parent,
                runId = id,
                overrideIsolationScope = taskScope(agent, parent.nodePath, id),
              )
              .run(nodeInput = null)
          }
        }
      return last.requireNodeState().failure?.cause
    }

    /** A task agent works in a scope named by its node path, as in [Context.runNode]. */
    private fun taskScope(node: Node, parentPath: String?, runId: String): String? =
      Context.buildNodePath(parentPath, node.name, runId).takeIf {
        (node as? LlmAgent)?.mode == AgentMode.TASK
      }

    /** Returns the static `@1` node path of [node]'s ancestor agents, or null when it has none. */
    private fun ancestorAgentPath(node: Node): String? =
      (node as? BaseAgent)?.parentAgent?.let { firstParent ->
        generateSequence(firstParent) { it.parentAgent }
          .toList()
          .asReversed()
          .joinToString("/") { "${it.name}@1" }
      }
  }
}

/**
 * An event on its way to the root collector, or a drain barrier when [event] is null. [processed]
 * is null for a partial event, and [nodeFailure] is set when [event] is the error event of a node
 * that failed with it.
 */
private data class QueuedEvent(
  val event: Event?,
  val processed: CompletableDeferred<Unit>?,
  val nodeFailure: Exception?,
)

/** Sends [event], throwing [EventSinkClosedException] when the channel was closed meanwhile. */
private suspend fun Channel<QueuedEvent>.sendOrClosed(event: QueuedEvent) {
  try {
    send(event)
  } catch (e: ClosedSendChannelException) {
    throw EventSinkClosedException(cause = e)
  }
}

/** Whether this is a standalone run's sink, from which a handoff can't leave the run yet. */
internal val EventSink.isStandaloneRun: Boolean
  get() = this is PauseRejectingSink

/**
 * The sink of a node run outside a node activation, which cannot pause yet: [rejectPause] fails a
 * pause before its request is stored.
 */
private class PauseRejectingSink(sink: EventSink) : EventSink by sink {
  /** Throws if [event], already stamped with its node's path, pauses for input. */
  fun rejectPause(event: Event) {
    if (event.longRunningToolIds.isEmpty()) return
    throw UnsupportedWorkflowException(
      "Node '${event.nodeInfo?.path}' paused for input, and a run outside a node activation" +
        " cannot pause yet."
    )
  }
}

/**
 * A final content event whose content *is* the node's output, so no separate output event follows.
 * An event whose output field already holds a [Content] carries its message in `output`, not in
 * `content`.
 */
private val Event.isMessageAsOutput: Boolean
  get() = !partial && nodeInfo?.messageAsOutput == true && content != null && output !is Content

/**
 * Adapts any [Node] to a [BaseNode] so the engine's execution and normalization loop can run it.
 */
internal fun asBaseNode(node: Node): BaseNode =
  node as? BaseNode
    ?: object :
      BaseNode(
        name = node.name,
        description = node.description,
        rerunOnResume = node.rerunOnResume,
        waitForOutput = node.waitForOutput,
        config = node.config,
        inputSchema = node.inputSchema,
        outputSchema = node.outputSchema,
        stateSchema = node.stateSchema,
      ) {
      override val requiresAllPredecessors: Boolean
        get() = node.requiresAllPredecessors

      override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> =
        node.runNode(context, nodeInput)
    }

/**
 * The invocation context the run [runId] of the node [name] runs against. A fanned-out node runs on
 * a sub-branch derived from its base branch; an override branch (a single successor inheriting its
 * predecessor's, or a join re-merging to the common prefix) replaces the inherited one; otherwise
 * [parent] is shared unchanged. The branch keeps one parallel branch's events out of a sibling's
 * LLM history.
 */
internal fun scheduledInvocationContext(
  parent: InvocationContext,
  overrideBranch: String?,
  useSubBranch: Boolean,
  name: String,
  runId: String,
): InvocationContext {
  val base = overrideBranch ?: parent.branch
  return when {
    useSubBranch -> parent.copy(branch = BranchPath.subBranch(base, name, runId))
    overrideBranch != null -> parent.copy(branch = overrideBranch)
    else -> parent
  }
}

/** Marks the coroutine scope of a [NodeRunner] activation, the only caller that catches pauses. */
internal object InNodeRun : AbstractCoroutineContextElement(Key) {
  object Key : CoroutineContext.Key<InNodeRun>
}
