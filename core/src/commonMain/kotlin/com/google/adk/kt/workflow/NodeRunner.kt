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

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.ChildRunIds
import com.google.adk.kt.agents.ChildRuns
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.InvocationEventSink
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.failedLiveCallIds
import com.google.adk.kt.agents.withoutLiveRun
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.types.Content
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
import kotlinx.coroutines.channels.consumeEach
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
  private val standaloneCall: StandaloneCall? = null,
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
    copyInvocationContext: Boolean = false,
  ) : this(
    node = node,
    invocationContext =
      parent.invocationContext.let {
        val copied = if (copyInvocationContext) it.copy() else it
        if (turnBased) copied.withoutLiveRun() else copied
      },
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
    if (parent == null && standaloneCall == null && !resumesItself) {
      ResumeScan.invocationEvents(invocationContext)
    } else {
      null
    }

  // A standalone node runs under its caller; a follow-up turn's sub-agent, under its ancestor
  // agents.
  private val nodePath: String =
    Context.buildNodePath(
      parent?.nodePath
        ?: if (standaloneCall != null) invocationContext.frameworkData.nodePath
        else ancestorAgentPath(node),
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
  private val tracesWholeRun: Boolean = parent == null && standaloneCall == null && node is Workflow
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
      val activation = Activation(newContext(attempt))
      // Only the targets of a single-turn node's handoff read its input, not the nodes they start.
      val handoff = if (handoffOutputOf != null) EmptyCoroutineContext else HandoffInput.NONE
      val context = withContext(InNodeRun + handoff) { activation.run(nodeInput, validateInput) }
      // A workflow reports a child's failure by setting it on the context and returning, not by
      // raising, so both thrown exceptions and child failures run through the retry policy here.
      val failure = context.requireNodeState().failure
      if (
        activation.canRetry &&
          failure != null &&
          policy != null &&
          policy.shouldRetry(failure.cause, attempt)
      ) {
        delay(policy.delayFor(attempt))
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
      standaloneCall = standaloneCall,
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
    var canRetry = true
      private set

    suspend fun run(nodeInput: Any?, validateInput: Boolean): Context {
      val cancelledNodePaths = context.invocationContext.frameworkData.cancelledNodePaths
      try {
        runAttempt(nodeInput, validateInput)
        flushPending()
      } catch (e: NodeInterruptedException) {
        // A dispatched child paused, or raiseOnWait aborted the run. Any interrupt ids are already
        // recorded where the child was dispatched, so this attempt counts as finished.
        nodeState.childWaiting = true
        flushPending()
      } catch (e: DynamicNodeFailedException) {
        // A dynamically dispatched child failed; carry its failure up without retrying here.
        canRetry = false
        nodeState.failure = NodeExecutionFailure(e.error, e.errorNodePath)
      } catch (e: CancellationException) {
        // This node's own timeout already surfaced as a NodeTimeoutException, so a cancellation
        // reaching here is an outer scope tearing the node down and must not be retried.
        cancelledNodePaths[nodeState.nodePath] = Unit
        throw e
      } catch (e: Exception) {
        fail(e)
      }
      // A node that swallowed the cancellation is cut short too; a clean finish clears the record.
      if (currentCoroutineContext().isActive) cancelledNodePaths -= nodeState.nodePath
      else cancelledNodePaths[nodeState.nodePath] = Unit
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
     * node path, sending its events to [sink], with no replay of [node] or of the agents it hands
     * off to. Follows its `transfer_to_agent` handoffs and returns the context of the agent that
     * ends them. A pause fails the node that pauses, before its request is stored, since a
     * standalone run cannot pause yet.
     */
    suspend fun runStandalone(
      node: Node,
      invocationContext: InvocationContext,
      sink: InvocationEventSink,
      runId: String,
      input: Any?,
      useSubBranch: Boolean,
      overrideBranch: String?,
      overrideIsolationScope: String?,
    ): Context {
      val call =
        StandaloneCall(
          // The caller's node context and mode are its own, not the child's. As in ADK Python, the
          // child keeps the end flag, so a child agent started after endInvocation() does not run.
          invocationContext =
            invocationContext.copy(
              frameworkData =
                invocationContext.frameworkData.copy(nodeContext = null, agentModeOverride = null)
            ),
          invocationSink = sink,
          useSubBranch = useSubBranch,
          overrideBranch = overrideBranch,
          overrideIsolationScope = overrideIsolationScope,
        )
      // Reserve [runId] upfront so concurrent or eventless handoffs skip an explicit "hop-" ID.
      sink.reserveStandaloneHopRunId(call.callerPath, node.name, runId)
      val first = runUnderCaller(node, call, runId, input, handoffOutputOf = null)
      // A single-turn router's targets answer as its output, as in ADK Python.
      val singleTurn =
        (node as? LlmAgent)?.takeIf { it.nodeMode(call.invocationContext) == AgentMode.SINGLE_TURN }
      return followHandoffs(node, first, parent = null) { agent, parent ->
        runStandaloneHop(agent, parent, call, handoffOutputOf = singleTurn)
      }
    }

    /**
     * Runs [agent], a handoff target in [call]'s standalone run, under [parent], or under [call]'s
     * caller when [parent] is null (as ADK Python caps a handoff at the tool). Each visit under the
     * caller takes the next run ID for the agent across the invocation, so a later visit doesn't
     * replay an earlier one's children.
     */
    suspend fun runStandaloneHop(
      agent: BaseAgent,
      parent: Context?,
      call: StandaloneCall,
      handoffOutputOf: LlmAgent?,
    ): Context {
      if (parent != null) {
        return runChildHop(
          agent,
          parent,
          call.useSubBranch,
          call.overrideBranch,
          call.overrideIsolationScope,
          handoffOutputOf = handoffOutputOf,
          copyInvocationContext = true,
        )
      }
      // A target is not in the static graph that Workflow validates, so check it here.
      if (call.useSubBranch) validateNodeName(agent.name) else validateRootNodeName(agent)
      reserveRecordedChildren(call.invocationContext, call.callerPath, call.invocationSink)
      val id = call.invocationSink.nextStandaloneHopRunId(call.callerPath, agent.name)
      return runUnderCaller(agent, call, id, input = null, handoffOutputOf)
    }

    /**
     * Reserves run IDs of direct children already recorded under [callerPath] in this invocation.
     */
    private fun reserveRecordedChildren(
      invocationContext: InvocationContext,
      callerPath: String,
      sink: InvocationEventSink,
    ) {
      val prefix = if (callerPath.isEmpty()) "" else "$callerPath/"
      for (event in ResumeScan.invocationEvents(invocationContext)) {
        val path = event.nodeInfo?.path ?: continue
        if (!path.startsWith(prefix)) continue
        val segment = path.removePrefix(prefix).substringBefore('/')
        val sep = segment.lastIndexOf('@')
        if (sep <= 0) continue
        sink.reserveStandaloneHopRunId(
          callerPath,
          segment.substring(0, sep),
          segment.substring(sep + 1),
        )
      }
    }

    /** Runs [node] standalone under [call]'s caller as run [runId] on the already valid [input]. */
    private suspend fun runUnderCaller(
      node: Node,
      call: StandaloneCall,
      runId: String,
      input: Any?,
      handoffOutputOf: LlmAgent?,
    ): Context {
      val parentPath = call.invocationContext.frameworkData.nodePath
      return NodeRunner(
          node = node,
          // Isolate endInvocation() per hop so one hop calling it doesn't skip the target.
          invocationContext = call.invocationContext.copy(),
          eventSink = call.sink,
          runId = runId,
          useSubBranch = call.useSubBranch,
          overrideBranch = call.overrideBranch,
          overrideIsolationScope =
            call.overrideIsolationScope ?: taskScope(node, parentPath, runId),
          handoffOutputOf = handoffOutputOf,
          standaloneCall = call,
        )
        .run(nodeInput = input, validateInput = false)
    }

    /**
     * Runs [node] at the top of the invocation, beside the root node that [root] ran, and returns
     * its context.
     */
    suspend fun runAtTopLevel(
      node: Node,
      root: Context,
      handoffOutputOf: LlmAgent? = null,
      turnBased: Boolean = false,
    ): Context =
      runTopLevelHop(
        node,
        root.invocationContext.let { if (turnBased) it.withoutLiveRun() else it },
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
    // Confined to the flow's coroutineScope: async sends to channel, and emit runs on the collector
    // coroutine.
    @Suppress("UnsafeCoroutineCrossing")
    fun runRoot(node: Node, context: InvocationContext): Flow<Event> = flow {
      val failure = coroutineScope {
        val channel = Channel<QueuedEvent>(Channel.BUFFERED)
        val failureDeferred = async {
          try {
            val sink = EventSink { event, nodeFailure ->
              val processed = if (event.partial) null else CompletableDeferred<Unit>()
              channel.send(QueuedEvent(event, processed, nodeFailure))
              processed?.await()
            }
            // Every context derived from the root copies the sink, so tools can run nodes. A copy
            // of
            // the holder starts without the live run, so pass it on.
            val frameworkData =
              context.frameworkData.copy(eventSink = InvocationEventSink(sink)).also {
                it.liveRun = context.frameworkData.liveRun
              }
            runRootLoop(node, context.copy(frameworkData = frameworkData), sink)
          } finally {
            // Explicit cause: no-arg close() fails to link against kotlinx-coroutines < 1.11.
            val unused = channel.close(cause = null)
          }
        }
        // If emit throws, the scope cancels all nodes.
        channel.consumeEach { (event, processed, nodeFailure) ->
          try {
            emit(event)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // A cancelled node cannot record its failure, so attach the failure here.
            if (nodeFailure != null) e.addSuppressed(nodeFailure)
            // The queue can also contain other error events, so attach their failures.
            while (true) {
              val queued = channel.tryReceive().getOrNull() ?: break
              queued.nodeFailure?.let { e.addSuppressed(it) }
            }
            throw e
          }
          processed?.complete(Unit)
        }
        failureDeferred.await()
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
            runChildHop(agent, parent)
          }
        }
      return last.requireNodeState().failure?.cause
    }

    /**
     * Runs [agent], a handoff target that runs under [parent], with the next run ID for its name
     * there and, unless [overrideIsolationScope] is set, in its own scope when it is a task agent.
     */
    private suspend fun runChildHop(
      agent: BaseAgent,
      parent: Context,
      useSubBranch: Boolean = false,
      overrideBranch: String? = null,
      overrideIsolationScope: String? = null,
      handoffOutputOf: LlmAgent? = null,
      copyInvocationContext: Boolean = false,
    ): Context {
      validateNodeName(agent.name)
      val id = parent.requireNodeState().nextChildRunId(agent.name)
      return NodeRunner(
          node = agent,
          parent = parent,
          runId = id,
          useSubBranch = useSubBranch,
          overrideBranch = overrideBranch,
          overrideIsolationScope = overrideIsolationScope ?: taskScope(agent, parent.nodePath, id),
          handoffOutputOf = handoffOutputOf,
          copyInvocationContext = copyInvocationContext,
        )
        .run(nodeInput = null)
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
 * An event on its way to the root collector; [processed] is null for a partial event, and
 * [nodeFailure] is set when [event] is the error event of a node that failed with it.
 */
private data class QueuedEvent(
  val event: Event,
  val processed: CompletableDeferred<Unit>?,
  val nodeFailure: Exception?,
)

/**
 * A [Context.runNode] call outside a node activation, as from a tool: the invocation context and
 * sink its run uses, and the options it was called with. A handoff that leaves the run's nodes runs
 * under this call too, as ADK Python caps a handoff at the tool that ran the node.
 */
internal class StandaloneCall(
  val invocationContext: InvocationContext,
  val invocationSink: InvocationEventSink,
  val useSubBranch: Boolean,
  val overrideBranch: String?,
  val overrideIsolationScope: String?,
) {
  val sink: EventSink = PauseRejectingSink(invocationSink.sink)
  val callerPath: String = invocationContext.frameworkData.nodePath.orEmpty()
}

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
