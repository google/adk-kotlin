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

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.AgentModeOverride
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.ContextCacheConfig
import com.google.adk.kt.agents.FinishTaskTool
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LiveRun
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.boundedFlush
import com.google.adk.kt.agents.findAgent
import com.google.adk.kt.agents.hasInlineMedia
import com.google.adk.kt.agents.openLiveRun
import com.google.adk.kt.agents.runsAsTool
import com.google.adk.kt.agents.signalsTaskCompleted
import com.google.adk.kt.agents.storedFromLiveModel
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.REWIND_TOMBSTONE
import com.google.adk.kt.auth.withCompletedSignInResponses
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.runAfterRunCallbacksPipeline
import com.google.adk.kt.callbacks.runBeforeRunCallbacksPipeline
import com.google.adk.kt.callbacks.runOnEventCallbacksPipeline
import com.google.adk.kt.callbacks.runOnRunErrorCallbacksPipeline
import com.google.adk.kt.callbacks.runOnUserMessageCallbacksPipeline
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.applyRewinds
import com.google.adk.kt.events.functionCallIds
import com.google.adk.kt.events.isToolBranch
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.memory.MemoryService
import com.google.adk.kt.plugins.PluginManager
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionNotFoundException
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.sessions.State
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.summarizer.LlmEventSummarizer
import com.google.adk.kt.summarizer.SlidingWindowEventCompactor
import com.google.adk.kt.summarizer.isCompactionEvent
import com.google.adk.kt.telemetry.currentTelemetryContext
import com.google.adk.kt.telemetry.trace
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.NodeTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.BranchPath
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeRunner
import com.google.adk.kt.workflow.ParallelWorkerNode
import com.google.adk.kt.workflow.ToolNode
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.findUserMessageForInvocation
import com.google.adk.kt.workflow.isValidNodeName
import com.google.adk.kt.workflow.traceWorkflowEntrypoint
import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmOverloads
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** An abstract base class for [Runner] implementations that provides common orchestration logic. */
abstract class AbstractRunner : Runner {

  final override val appName: String

  final override val agent: BaseAgent
  final override val node: Node?

  final override val sessionService: SessionService
  final override val artifactService: ArtifactService?
  final override val memoryService: MemoryService?
  final override val pluginManager: PluginManager
  final override val resumabilityConfig: ResumabilityConfig

  /** Effective compaction config, with a default summarizer injected when one was not supplied. */
  private val eventsCompactionConfig: EventsCompactionConfig?
  private val contextCacheConfig: ContextCacheConfig?
  private val autoCreateSession: Boolean

  /**
   * The unit this runner runs, as a [Node]: the [node] when node-rooted, otherwise the [agent].
   * Internal replacement for the removed public `root`.
   */
  private val root: Node
    get() = node ?: agent

  /**
   * Creates a runner from explicit fields, not using an [App].
   *
   * The supplied [pluginManager] is closed by [close]. Two runners sharing one manager therefore
   * means closing either disables the other's plugins; construct it with
   * [PluginManager.skipClosingPlugins] set to prevent closing the plugins by this runner.
   *
   * @param autoCreateSession Whether a run creates a session that does not exist yet; when false,
   *   it throws [SessionNotFoundException] instead.
   * @throws IllegalArgumentException if any agent in [agent]'s tree sets a mode, which needs the
   *   root passed as a node.
   */
  @JvmOverloads
  constructor(
    appName: String,
    agent: BaseAgent,
    sessionService: SessionService,
    artifactService: ArtifactService?,
    memoryService: MemoryService?,
    pluginManager: PluginManager,
    resumabilityConfig: ResumabilityConfig = ResumabilityConfig(),
    autoCreateSession: Boolean = true,
  ) {
    this.appName = appName
    this.agent = agent
    this.node = null
    this.sessionService = sessionService
    this.artifactService = artifactService
    this.memoryService = memoryService
    this.pluginManager = pluginManager
    this.resumabilityConfig = resumabilityConfig
    this.eventsCompactionConfig = null
    this.contextCacheConfig = null
    this.autoCreateSession = autoCreateSession
    requireRunnableRoot()
  }

  /**
   * Creates a runner from an [App], deriving its [App.appName], [App.rootAgent], [App.plugins], and
   * [App.resumabilityConfig].
   *
   * This is the recommended way to configure plugins and resumability: the [App] is the single
   * source of truth. The field-based primary constructor still accepts a [pluginManager] and
   * [resumabilityConfig] for backward compatibility.
   *
   * [App.eventsCompactionConfig] is resolved at construction, failing fast if a default summarizer
   * is required but the root agent is not an [LlmAgent].
   *
   * @param autoCreateSession Whether a run creates a session that does not exist yet; when false,
   *   it throws [SessionNotFoundException] instead.
   * @throws IllegalArgumentException if the root can't run: a single-turn root, a root passed as a
   *   node whose agent tree has a name a node path can't carry, or a mode in an agent root's tree.
   */
  @JvmOverloads
  constructor(
    app: App,
    sessionService: SessionService,
    artifactService: ArtifactService?,
    memoryService: MemoryService?,
    skipClosingPlugins: Boolean = false,
    autoCreateSession: Boolean = true,
  ) {
    this.appName = app.appName
    this.agent = app.rootAgent
    this.node = app.rootNode
    this.sessionService = sessionService
    this.artifactService = artifactService
    this.memoryService = memoryService
    this.pluginManager = PluginManager(app.plugins, skipClosingPlugins = skipClosingPlugins)
    this.resumabilityConfig = app.resumabilityConfig ?: ResumabilityConfig()
    this.eventsCompactionConfig =
      resolveEventsCompactionConfig(
        app.rootNode as? BaseAgent ?: app.rootAgent,
        app.eventsCompactionConfig,
      )
    this.contextCacheConfig = app.contextCacheConfig
    this.autoCreateSession = autoCreateSession
    requireRunnableRoot()
  }

  /**
   * Main entry method to run the agent in this runner.
   *
   * Flushes [sessionService] after appending each final response and before emitting it, and when
   * the run completes or fails with an exception, but not when it is canceled (including by a
   * collector that stops early) or fails with an [Error]. A failed flush is thrown, or attached as
   * suppressed if the run already failed; an end-of-run flush can fail only after the last event
   * was emitted.
   *
   * A canceled run stores an `INVOCATION_ABORTED` error response for each call it left unanswered,
   * except calls that a pending confirmation, credential request, or long-running tool still waits
   * on. Let a canceled collection finish, for example with `cancelAndJoin()`, before sending the
   * next message in the session.
   *
   * @param userId The user ID of the session.
   * @param sessionId The session ID, fetched (or created, if this runner creates missing sessions)
   *   when collection starts.
   * @param invocationId The invocation ID of the session, set this to resume an interrupted
   *   invocation.
   * @param newMessage A new message to append to the session.
   * @param stateDelta Optional state changes to apply to the session.
   * @param runConfig The run config for the agent.
   * @return The events generated by the agent.
   * @throws SessionNotFoundException from the flow if the session does not exist and this runner
   *   does not create missing sessions.
   */
  override fun runAsync(
    userId: String,
    sessionId: String,
    invocationId: String?,
    newMessage: Content?,
    stateDelta: Map<String, Any>?,
    runConfig: RunConfig?,
  ): Flow<Event> {
    // Capture on the calling thread now: the flow is cold and may be collected later on another
    // thread where the caller's ambient context is gone, so parent the invocation span here.
    val parentContext = currentTelemetryContext()
    val turn = flow {
      val session = getOrCreateSession(userId, sessionId, runConfig?.sessionLoadConfig)
      runThenFlush(flush = { sessionService.flush(session.key) }) {
        runInvocation(session, invocationId, newMessage, stateDelta, runConfig)
      }
    }
    // As in Python, a workflow root's span covers the whole turn under `invocation`.
    val traced = if (node is Workflow) turn.traceWorkflowEntrypoint(node, sessionId) else turn
    return traced.trace("invocation", parent = parentContext, restoresContextAtEnd = true)
  }

  /**
   * Returns the session [sessionId] with the events [config] selects, creating it if it is missing
   * and [autoCreateSession] is set.
   *
   * @throws SessionNotFoundException if the session is missing and [autoCreateSession] is not set.
   */
  private suspend fun getOrCreateSession(
    userId: String,
    sessionId: String,
    config: GetSessionConfig?,
  ): Session {
    val key = SessionKey(appName, userId, sessionId)
    val session = sessionService.getSession(key, config)
    return when {
      session != null -> session
      autoCreateSession -> sessionService.createSession(key)
      else -> throw SessionNotFoundException()
    }
  }

  /** Runs one invocation on [session] and emits its events; [runAsync] flushes once it ends. */
  private suspend fun FlowCollector<Event>.runInvocation(
    session: Session,
    invocationId: String?,
    newMessage: Content?,
    stateDelta: Map<String, Any>?,
    runConfig: RunConfig?,
  ) {
    // Building the context resolves the agent to run.
    val context = createInvocationContext(session, invocationId, newMessage, stateDelta, runConfig)

    // A resumed invocation whose resolved agent is already final has nothing left to run. Mirrors
    // Python ADK 1.x `runners.run_async`. A new invocation's `endOfAgents` is empty, so this never
    // short-circuits a fresh run. As in Python, a node-path root has no such check: a task root
    // ends each question turn yet resumes when the user replies.
    if (!runsOnNodePath && context.endOfAgents[context.node?.name ?: context.agent.name] == true) {
      return
    }

    emitAll(runAgentWithPlugins(context))

    // A compaction failure is not a run error, so onRunError is not told of it.
    runPostInvocationCompaction(session)
  }

  /**
   * Runs [run] and flushes the session with [flush] when it finishes. On an `Exception`, still
   * flushes and attaches any flush failure as suppressed before rethrowing; skips the flush on
   * cancellation or `Error`.
   */
  private suspend inline fun runThenFlush(noinline flush: suspend () -> Unit, run: () -> Unit) {
    try {
      run()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      flushAfterFailure(e, flush)
      throw e
    }
    // A failed end-of-run flush is not a run error, so plugins are not notified.
    flush()
  }

  /** Flushes with [flush] after the run failed with [failure], attaching a flush failure to it. */
  private suspend fun flushAfterFailure(failure: Exception, flush: suspend () -> Unit) {
    try {
      flush()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      failure.addSuppressed(e)
    }
  }

  /**
   * Runs the root live as [Runner.runLive] describes. Flushes [sessionService] once per turn, when
   * the turn completes or hands over to another agent or step, and when the run completes or fails;
   * each flush is bounded, so a stuck session service fails the run instead of hanging it. A node
   * root's turn-based nodes complete no live turn, so their events are flushed at a transfer or at
   * the end of the run.
   *
   * @throws SessionNotFoundException from the flow if the session does not exist and this runner
   *   does not create missing sessions.
   * @throws IllegalStateException from the flow if another live connection is reading
   *   [liveRequestQueue], or if a live node of the run starts while another one is connected.
   */
  override fun runLive(
    userId: String,
    sessionId: String,
    liveRequestQueue: LiveRequestQueue,
    runConfig: RunConfig?,
  ): Flow<Event> {
    // Captured here, as in runAsync: the cold flow may be collected on another thread later.
    val parentContext = currentTelemetryContext()
    return flow {
        val session = getOrCreateSession(userId, sessionId, runConfig?.sessionLoadConfig)
        runThenFlush(flush = { sessionService.boundedFlush(session.key) }) {
          val context = createLiveInvocationContext(session, runConfig)
          // Copies share frameworkData by reference, so every context derived later sees the run.
          val liveRun = context.openLiveRun(liveRequestQueue)
          emitAll(runAgentWithPlugins(context, liveRun))
        }
      }
      // ADK Python opens no live invocation span; keep agent spans in the caller's trace.
      .flowOn(parentContext.asContextElement())
  }

  /**
   * Builds the [InvocationContext] for a live run, choosing the agent from session history as
   * [runAsync] does. Unlike [createInvocationContext], it takes no initial message and appends
   * nothing: live input arrives on the queue.
   */
  private suspend fun createLiveInvocationContext(
    session: Session,
    runConfig: RunConfig?,
  ): InvocationContext {
    // No run config means the defaults, as in ADK Python, and those transcribe both sides.
    val effectiveRunConfig = runConfig ?: RunConfig()
    warnIfTransferLacksTranscription(effectiveRunConfig)
    val context =
      InvocationContext(
        session = session,
        runConfig = effectiveRunConfig,
        agent = agent,
        node = node,
        invocationId = newInvocationId(),
        artifactService = artifactService,
        memoryService = memoryService,
        sessionService = sessionService,
        pluginManager = pluginManager,
        resumabilityConfig = resumabilityConfig,
        eventsCompactionConfig = eventsCompactionConfig,
        contextCacheConfig = contextCacheConfig,
      )
    return routeToAgentToRun(context)
  }

  /**
   * Sync interface for local testing and convenience purpose.
   *
   * @param userId The user ID of the session.
   * @param sessionId The session ID, fetched (or created, if this runner creates missing sessions)
   *   before the run starts.
   * @param newMessage A new message to append to the session.
   * @param runConfig The run config for the agent.
   * @return The events generated by the agent.
   * @throws SessionNotFoundException if the session does not exist and this runner does not create
   *   missing sessions.
   */
  override fun run(
    userId: String,
    sessionId: String,
    newMessage: Content,
    runConfig: RunConfig?,
  ): Iterator<Event> {
    return runBlocking {
      runAsync(
          userId = userId,
          sessionId = sessionId,
          newMessage = newMessage,
          runConfig = runConfig,
        )
        .toList()
        .iterator()
    }
  }

  /**
   * Closes this runner, releasing the resources it owns.
   *
   * Closes, in order, every [Toolset][com.google.adk.kt.tools.Toolset] and [BaseTool] reachable
   * from the root node or agent (walking sub-agents, workflow graphs, parallel nodes, and tool
   * nodes), then the [pluginManager].
   *
   * Each resource is closed once, even when reached by multiple paths.
   *
   * A failure closing one resource never prevents the rest from being closed. Every failure is
   * collected; if there were any, the first is rethrown with the others attached to it via
   * [Throwable.addSuppressed].
   *
   * Calling this more than once is safe as long as the tools, toolsets, and plugins involved are
   * themselves idempotent, which [AutoCloseable] strongly recommends of its implementers.
   *
   * Services that were supplied by the caller ([sessionService], [artifactService],
   * [memoryService]) are deliberately *not* closed -- the runner does not own them, and closing a
   * shared client would break other users of it. Nor does it flush [sessionService]; what a
   * canceled run, or one that failed with an [Error], left pending is for the service's owner to
   * flush.
   */
  override fun close() {
    val exceptions = mutableListOf<Exception>()

    // Deduplicates tools reached by multiple paths.
    val toolsToClose = mutableSetOf<AutoCloseable>()
    collectToolsToClose(root, toolsToClose)

    for (tool in toolsToClose) {
      closeQuietly(tool, if (tool is BaseTool) "tool '${tool.name}'" else "toolset", exceptions)
    }
    closeQuietly(pluginManager, "plugin manager", exceptions)

    if (exceptions.isEmpty()) return
    val failure = exceptions.first()
    for (other in exceptions.drop(1)) {
      failure.addSuppressed(other)
    }
    throw failure
  }

  /**
   * Closes [closeable], recording any failure in [exceptions] so remaining resources still close.
   */
  private fun closeQuietly(
    closeable: AutoCloseable,
    description: String,
    exceptions: MutableList<Exception>,
  ) {
    try {
      closeable.close()
    } catch (e: Exception) {
      logger.error(e) { "Error closing $description" }
      exceptions.add(e)
    }
  }

  /**
   * Collects every [Toolset][com.google.adk.kt.tools.Toolset] and [BaseTool] reachable from
   * [current] into [into], walking [BaseAgent.subAgents], [Workflow] graphs, parallel nodes,
   * [ToolNode]s, and the nodes [NodeTool]s run.
   */
  @OptIn(ExperimentalNodeToolApi::class)
  private fun collectToolsToClose(current: Node, into: MutableSet<AutoCloseable>) {
    when (current) {
      is LlmAgent -> {
        into.addAll(current.toolsets)
        into.addAll(current.tools)
        current.tools.filterIsInstance<NodeTool>().forEach { collectToolsToClose(it.node, into) }
      }
      is ToolNode -> {
        into.add(current.tool)
        (current.tool as? NodeTool)?.let { collectToolsToClose(it.node, into) }
      }
      is ParallelWorkerNode -> collectToolsToClose(current.node, into)
      is Workflow -> current.graph?.nodes?.forEach { collectToolsToClose(it, into) }
    }
    if (current is BaseAgent) {
      for (sub in current.subAgents) collectToolsToClose(sub, into)
    }
  }

  /**
   * Rewinds the session as [Runner.rewindAsync] describes, then flushes [sessionService] so the
   * rewind is persisted.
   */
  override suspend fun rewindAsync(
    userId: String,
    sessionId: String,
    rewindBeforeInvocationId: String,
  ) {
    val key = SessionKey(appName, userId, sessionId)
    val session = sessionService.getSession(key) ?: throw SessionNotFoundException()

    val rewindEventIndex =
      session.events.indexOfFirst { it.invocationId == rewindBeforeInvocationId }
    if (rewindEventIndex == -1) {
      throw IllegalArgumentException("Invocation ID not found: $rewindBeforeInvocationId")
    }

    val stateDelta = computeStateDeltaForRewind(session, rewindEventIndex)
    val artifactDelta = computeArtifactDeltaForRewind(session, rewindEventIndex)

    val rewindEvent =
      Event(
        invocationId = newInvocationId(),
        author = Role.USER,
        actions =
          EventActions(
            rewindBeforeInvocationId = rewindBeforeInvocationId,
            stateDelta = stateDelta,
            artifactDelta = artifactDelta,
          ),
      )

    val unused = sessionService.appendEvent(session, rewindEvent)
    sessionService.flush(session.key)
  }

  /**
   * Computes a state delta that, when applied, reverses every state mutation that happened on or
   * after [rewindEventIndex]. Keys prefixed with [State.APP_PREFIX] or [State.USER_PREFIX] are left
   * untouched. Mirrors Python ADK `runners.py:_compute_state_delta_for_rewind`.
   */
  private fun computeStateDeltaForRewind(
    session: Session,
    rewindEventIndex: Int,
  ): MutableMap<String, Any> {
    val stateAtRewindPoint = mutableMapOf<String, Any>()
    for (i in 0 until rewindEventIndex) {
      for ((k, v) in session.events[i].actions.stateDelta) {
        if (k.startsWith(State.APP_PREFIX) || k.startsWith(State.USER_PREFIX)) continue
        if (v === State.REMOVED) {
          stateAtRewindPoint.remove(k)
        } else {
          stateAtRewindPoint[k] = v
        }
      }
    }

    val currentState = session.state
    val rewindStateDelta = mutableMapOf<String, Any>()

    // 1. Restore keys whose values changed or vanished since the rewind point.
    for ((key, valueAtRewind) in stateAtRewindPoint) {
      if (currentState[key] != valueAtRewind) {
        rewindStateDelta[key] = valueAtRewind
      }
    }

    // 2. Mark keys added after the rewind point for removal. `State.REMOVED` is the sentinel that
    // `SessionService.appendEvent` is expected to recognize.
    for (key in currentState.keys) {
      if (key.startsWith(State.APP_PREFIX) || key.startsWith(State.USER_PREFIX)) continue
      if (key !in stateAtRewindPoint) {
        rewindStateDelta[key] = State.REMOVED
      }
    }

    return rewindStateDelta
  }

  /**
   * Computes an artifact delta that restores artifacts to their state at [rewindEventIndex] and
   * re-saves them under fresh version numbers. Artifacts prefixed with [State.USER_PREFIX] are
   * preserved. Mirrors Python ADK `runners.py:_compute_artifact_delta_for_rewind`.
   */
  private suspend fun computeArtifactDeltaForRewind(
    session: Session,
    rewindEventIndex: Int,
  ): MutableMap<String, Int> {
    val artifactService = this.artifactService ?: return mutableMapOf()

    val versionsAtRewindPoint = mutableMapOf<String, Int>()
    for (i in 0 until rewindEventIndex) {
      versionsAtRewindPoint.putAll(session.events[i].actions.artifactDelta)
    }

    val currentVersions = mutableMapOf<String, Int>()
    for (event in session.events) {
      currentVersions.putAll(event.actions.artifactDelta)
    }

    val rewindArtifactDelta = mutableMapOf<String, Int>()
    for ((filename, vn) in currentVersions) {
      // User artifacts outlive the rewind window, mirroring the Python behavior.
      if (filename.startsWith(State.USER_PREFIX)) continue
      val vt = versionsAtRewindPoint[filename]
      if (vt == vn) continue

      val artifact =
        if (vt == null) {
          // Artifact did not exist at rewind point. Mark it as inaccessible.
          REWIND_TOMBSTONE
        } else {
          // Load actual data via the artifact service (rather than constructing a `fileData` part)
          // because file-backed services (e.g. GCS) reject `fileData` writes.
          artifactService.loadArtifact(session.key, filename, version = vt)
            ?: run {
              // The filename and session id are user-derived and must not reach the logs.
              logger.warn {
                "Artifact version $vt not found during rewind. Replacing with empty data."
              }
              REWIND_TOMBSTONE
            }
        }
      rewindArtifactDelta[filename] = artifactService.saveArtifact(session.key, filename, artifact)
    }

    return rewindArtifactDelta
  }

  /**
   * Creates an [InvocationContext] for the given [session].
   *
   * @param session The current session.
   * @param invocationId An optional ID for the invocation.
   * @param newMessage The new message content, if any.
   * @param stateDelta Optional state changes.
   * @param runConfig Configuration for the run.
   * @return A newly created [InvocationContext].
   */
  protected suspend fun createInvocationContext(
    session: Session,
    invocationId: String?,
    newMessage: Content?,
    stateDelta: Map<String, Any>?,
    runConfig: RunConfig?,
  ): InvocationContext {
    val isResumable = resumabilityConfig.isResumable
    // A node-path root resolves function responses even when not resumable; other roots need it.
    val isNodeRoot = runsOnNodePath
    // As in ADK Python, an inbound message is always a user turn, whatever role the caller set.
    val userMessage =
      if (newMessage != null && newMessage.role != Role.USER) {
        newMessage.copy(role = Role.USER)
      } else {
        newMessage
      }
    // Typed before plugins or the session see it, so their output leaves its secrets out.
    val message = userMessage?.withCompletedSignInResponses(applyRewinds(session.events))
    if (isNodeRoot) requireNoTextWithFunctionResponses(message)
    val resolvedInvocationId =
      if (isResumable || isNodeRoot) {
        // Without a caller-supplied id, a node root skips responses that carry no id.
        val requireFirstId = !isNodeRoot || invocationId != null
        resolveInvocationId(session, message, invocationId, requireFirstId)
      } else {
        invocationId
      }
    // A message that no function response ties to an invocation continues a paused task.
    val invocationIdToJoin =
      resolvedInvocationId
        ?: if (isNodeRoot && message != null && !message.hasIdentifiedFunctionResponses()) {
          pausedTaskEvent(session.events)?.invocationId
        } else {
          null
        }

    // `isResumable` enables stateful checkpointing (`agentState` / `endOfAgent` events) and
    // resuming without a new user message (`newMessage == null`). When `isResumable` is false, a
    // node root still reuses `invocationIdToJoin` via `setupContextForNewInvocation` so the
    // response event joins the calling invocation's history.
    if (isResumable && resolvedInvocationId != null) {
      return setupContextForResumedInvocation(
        session,
        message,
        resolvedInvocationId,
        runConfig,
        stateDelta,
      )
    }

    requireNotNull(message) {
      if (isResumable) "No new message provided and no resumable invocation to resume"
      else "No new message provided and session is not resumable"
    }
    return setupContextForNewInvocation(session, invocationIdToJoin, message, runConfig, stateDelta)
  }

  /**
   * Throws [IllegalArgumentException] if [newMessage] mixes identified function responses and text.
   */
  private fun requireNoTextWithFunctionResponses(newMessage: Content?) {
    val hasResponses = newMessage?.hasIdentifiedFunctionResponses() == true
    require(!hasResponses || newMessage.parts.none { it.text != null }) {
      "Message cannot contain both function responses and text. Function responses resume an " +
        "existing invocation while text starts a new one."
    }
  }

  /** Whether this message carries a function response with an id, which ties it to a call. */
  private fun Content.hasIdentifiedFunctionResponses(): Boolean = parts.any {
    !it.functionResponse?.id.isNullOrEmpty()
  }

  /**
   * If [newMessage] contains identified function responses, returns the single invocation ID of the
   * matching function calls in non-rewound [session] history (overriding [invocationId]); otherwise
   * returns [invocationId]. Throws [IllegalArgumentException] if [requireFirstId] and the first
   * response has no ID, any response ID is unmatched, or responses span multiple invocations.
   */
  private fun resolveInvocationId(
    session: Session,
    newMessage: Content?,
    invocationId: String?,
    requireFirstId: Boolean,
  ): String? {
    val functionResponses = newMessage?.parts?.mapNotNull { it.functionResponse }.orEmpty()
    if (functionResponses.isEmpty()) return invocationId

    require(!requireFirstId || !functionResponses.first().id.isNullOrEmpty()) {
      "Function response id is required to resume an invocation."
    }

    val unmatchedIds =
      functionResponses.mapNotNullTo(mutableSetOf()) { it.id?.takeIf(String::isNotEmpty) }
    if (unmatchedIds.isEmpty()) return invocationId
    val matchedInvocationIds = mutableSetOf<String?>()
    for (event in applyRewinds(session.events).asReversed()) {
      for (call in event.functionCalls()) {
        if (unmatchedIds.remove(call.id)) matchedInvocationIds.add(event.invocationId)
      }
      if (unmatchedIds.isEmpty()) break
    }

    require(unmatchedIds.isEmpty()) {
      "Function call not found for ${unmatchedIds.size} function response id(s). Ensure each " +
        "function response ID matches an existing function call in the session history."
    }
    require(matchedInvocationIds.size == 1) {
      "Function responses resolve to multiple invocations (${matchedInvocationIds.size}). All " +
        "function responses in a single message must belong to the same invocation."
    }

    val resolved = matchedInvocationIds.single()
    if (invocationId != null && invocationId != resolved) {
      logger.warn {
        "Provided invocation id is ignored because the function response resolves to another " +
          "invocation."
      }
    }
    return resolved
  }

  /**
   * Runs the agent with the registered plugins.
   *
   * The afterRun callbacks also run when the caller stops collecting early, for example with
   * `first()`, or its collector throws, unless a `buffer()` or a dispatcher-changing `flowOn()` in
   * between turns the stop into a cancel. The onRunError callbacks hear of every run failure, which
   * is rethrown, and of an afterRun failure after an early stop, which is rethrown only if it is an
   * Error.
   *
   * @param context The current [InvocationContext].
   * @return A [Flow] of [Event]s generated during the execution.
   */
  protected fun runAgentWithPlugins(context: InvocationContext): Flow<Event> =
    runAgentWithPlugins(context, liveRun = null)

  /**
   * Runs the resolved root with plugins, live when [liveRun] is set (see [store]), and notifies
   * onRunError of a run failure. An exception thrown out of `emit` while this job is still active
   * is the caller stopping early (`first()`, `take(n)` or a throwing collector). If the run then
   * ends with that exception or a copy of it while the job is still active, afterRun runs and the
   * exception is rethrown; an Error from afterRun is thrown instead.
   */
  private fun runAgentWithPlugins(context: InvocationContext, liveRun: LiveRun?): Flow<Event> =
    flow {
        // Only the emit site knows an exception came from the caller rather than the agent.
        var callerStop: Throwable? = null
        try {
          runBeforeRunAndAgent(context, liveRun).collect { event ->
            try {
              emit(event)
            } catch (e: Throwable) {
              // first() throws a CancellationException; only isActive tells a stop from a cancel.
              if (currentCoroutineContext().isActive) callerStop = e
              throw e
            }
          }
        } catch (e: Throwable) {
          val stop = callerStop
          // A cancel, not a caller's early stop, seals the turn, as in ADK Python; a live turn not.
          if (
            stop == null &&
              liveRun == null &&
              e is CancellationException &&
              !currentCoroutineContext().isActive
          ) {
            withContext(NonCancellable) { sealAbortedInvocation(context) }
          }
          when {
            // No caller stop: the run failed or was canceled, so rethrow it unchanged.
            stop == null -> {}
            // The caller's own exception, or a same-class copy of it, so the caller stopped early.
            e.isCopyOf(stop) -> {
              // A cancel while the agent unwound after the stop skips afterRun.
              if (currentCoroutineContext().isActive) runAfterRunAfterEarlyStop(context)
            }
            // The agent threw another exception after the stop; notifyingRunError skips this.
            e !is CancellationException ->
              runOnRunErrorCallbacksPipeline(pluginManager.onRunErrorCallbacks, context, e)
            // Any other CancellationException, such as a cancel or the agent's own: nothing runs.
            else -> {}
          }
          throw e
        }
        runAfterRunCallbacksPipeline(pluginManager.afterRunCallbacks, context)
      }
      .notifyingRunError(context)

  /**
   * Runs afterRun after the caller stopped early. A failure is logged and goes to onRunError, and
   * only an Error also reaches the caller; a cancellation is rethrown, as after a full run.
   */
  private suspend fun runAfterRunAfterEarlyStop(context: InvocationContext) {
    try {
      runAfterRunCallbacksPipeline(pluginManager.afterRunCallbacks, context)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      logger.error(e) { "afterRun failed after an early stop" }
      runOnRunErrorCallbacksPipeline(pluginManager.onRunErrorCallbacks, context, e)
      // An Error is fatal, so it is still thrown, as on the completion path.
      if (e is Error) throw e
    }
  }

  /**
   * Stores the events that seal the canceled invocation of [context] (see [buildAbortEvents]),
   * leaving open the calls an open interrupt waits on, so the invocation can still resume. A
   * failure is logged and dropped, so the caller still gets the cancellation.
   */
  private suspend fun sealAbortedInvocation(context: InvocationContext) {
    try {
      val events = context.session.events
      val invocationEvents = events.filter { it.invocationId == context.invocationId }
      val seal =
        buildAbortEvents(
          events,
          context.invocationId,
          rootName = root.name,
          branch = context.branch,
          keepOpen = guardedCallIds(invocationEvents),
        )
      for (event in seal) {
        val unused =
          sessionService.appendEvent(
            context.session,
            processEventWithPluginCallbacks(context, event),
          )
      }
    } catch (e: Exception) {
      logger.error(e) { "Failed to seal a canceled invocation" }
    }
  }

  /** Runs the beforeRun callbacks and then the resolved root, live when [liveRun] is set. */
  private fun runBeforeRunAndAgent(context: InvocationContext, liveRun: LiveRun?): Flow<Event> {
    return flow {
      // 1. Run beforeRun callback
      val beforeResult = runBeforeRunCallbacksPipeline(pluginManager.beforeRunCallbacks, context)
      when (beforeResult) {
        is CallbackChoice.Break -> {
          context.isEndOfInvocation = true
          val earlyExitEvent =
            processEventWithPluginCallbacks(
              context,
              Event(
                invocationId = context.invocationId,
                author = Role.MODEL,
                content = beforeResult.value,
              ),
            )
          // An early answer is the runner's own, never a node's.
          store(context, earlyExitEvent, liveRun, fromNode = false)
          emit(earlyExitEvent)
        }
        is CallbackChoice.Continue -> {
          // 2. Dispatch to the resolved root rather than the runner's root `agent`: on a follow-up
          // user turn, `findAgentToRun` may have selected a sub-agent based on the prior turn's
          // history (see `findAgentToRun` below for the selection rules).
          runRoot(context, isLiveCall = liveRun != null).collect { event ->
            // Persist the post-callback event so the session matches what the caller received.
            val finalEvent = processEventWithPluginCallbacks(context, event)
            // A node that a live root agent's tool runs stores its events as a node root does.
            val fromNode = context.node != null || !event.nodeInfo?.path.isNullOrEmpty()
            store(context, finalEvent, liveRun, fromNode)
            emit(finalEvent)
          }
        }
      }
    }
  }

  /**
   * Notifies `onRunError` plugins when the run itself fails, including a timeout inside the run,
   * then rethrows the failure unchanged. A downstream collector's error never reaches it, and
   * cancellation of the run is rethrown without notifying.
   */
  private fun Flow<Event>.notifyingRunError(context: InvocationContext): Flow<Event> =
    catch { error ->
      // A timeout inside an active run is a run failure; any other cancellation skips onRunError.
      if (
        error !is CancellationException ||
          (error is TimeoutCancellationException && currentCoroutineContext().isActive)
      ) {
        runOnRunErrorCallbacksPipeline(pluginManager.onRunErrorCallbacks, context, error)
      }
      throw error
    }

  /**
   * Appends a non-partial [event] to the session: [runAsync] flushes after each final response, and
   * [runLive] only after an event that ends a turn ([endsLiveTurn]). A live run drops an event with
   * inline audio, video or image from an agent root or a live model connection, but stores a node's
   * event ([fromNode]: the root's, or one a tool runs) whole, as [runAsync] does, and, from a live
   * model, one with any actions, function calls, function responses or deferred handoff minus its
   * inline media; its append and flush time out if the session service hangs.
   */
  private suspend fun store(
    context: InvocationContext,
    event: Event,
    liveRun: LiveRun?,
    fromNode: Boolean,
  ) {
    // Before the media mark: a live node's round that claimed this event stores it itself.
    val claim = if (liveRun != null && !event.partial) liveRun.claim(event) ?: return else null
    // Taken before the checks below, so a partial spends its mark and a marked event whose media a
    // plugin removed drops it.
    val fromLiveModel = liveRun?.takeLiveModelMediaMark(event) == true
    // A partial event is superseded by its whole, so it is never stored, as in ADK Python.
    if (event.partial) return
    if (liveRun != null) {
      try {
        val stored =
          when {
            !fromNode -> event.takeUnless { it.hasInlineMedia() }
            fromLiveModel -> event.storedFromLiveModel()
            else -> event
          }
        if (stored != null) liveRun.append(stored)
      } finally {
        claim?.complete(Unit)
      }
      // A turn whose media stays out of the session is still flushed.
      if (event.endsLiveTurn()) liveRun.flush()
    } else {
      appendAndFlushIfFinal(context, event)
    }
  }

  /** Warns, as ADK Python does, that a transfer may lack context while a transcription is off. */
  private fun warnIfTransferLacksTranscription(runConfig: RunConfig) {
    // The root, not `agent`, which differs from it when the App's root is a node.
    if ((root as? BaseAgent)?.subAgents.isNullOrEmpty()) return
    val live = runConfig.live
    if (live.inputAudioTranscription == null || live.outputAudioTranscription == null) {
      logger.warn {
        "Audio transcription is disabled while sub-agents are configured; agent transfer may not " +
          "work properly without transcription context."
      }
    }
  }

  /**
   * Whether this live event ends a turn: the model's turn-complete, or a transfer or
   * `task_completed` response, which hands the conversation over without one. An interruption is
   * not an end: the turn-complete that follows it is.
   */
  private fun Event.endsLiveTurn(): Boolean =
    turnComplete || actions.transferToAgent != null || signalsTaskCompleted()

  /**
   * Handles new user content by running plugins and appending events to the session.
   *
   * @param context The current [InvocationContext].
   * @param newMessage The new content from the user.
   * @param stateDelta Optional state changes.
   * @return The updated [InvocationContext].
   */
  protected suspend fun handleNewUserContent(
    context: InvocationContext,
    newMessage: Content,
    stateDelta: Map<String, Any>?,
  ): InvocationContext {
    // Pre-merge stateDelta into session.state so that onUserMessage callbacks (and the agent run
    // that follows) observe it. The delta is still attached to the user event below and persisted
    // via SessionService.appendEvent (which merges it idempotently). Mirrors ADK Java
    // `Runner.runAsyncImpl`.
    if (stateDelta != null && stateDelta.isNotEmpty()) {
      context.session.state.putAll(stateDelta)
    }

    val message =
      runOnUserMessageCallbacksPipeline(
        pluginManager.onUserMessageCallbacks,
        context.copy(userContent = userContentFor(context, newMessage)),
        newMessage,
      )
    val currentContext = context.copy(userContent = userContentFor(context, message))

    val event =
      Event(
          invocationId = currentContext.invocationId,
          author = Role.USER,
          content = message,
          // A reply while a task is paused belongs to that task; an answer to a call, to the call.
          isolationScope =
            if (message.hasIdentifiedFunctionResponses()) {
              null
            } else {
              pausedTaskEvent(context.session.events)?.isolationScope
            },
        )
        .apply { applyStateDelta(this, stateDelta) }
        .let { applyRunConfigCustomMetadata(it, context.runConfig) }
        .withContextFromMatchingCall(currentContext)

    // A live run stores user input from the turn as it arrives, so only turn-based runs call this.
    val unused = sessionService.appendEvent(context.session, event)

    return currentContext
  }

  /**
   * Returns the user content for a run on [message]. As in ADK Python, a node root whose message
   * answers calls by id, as on a resume, gets the message that started the invocation instead.
   */
  private fun userContentFor(context: InvocationContext, message: Content): Content =
    if (runsOnNodePath && message.hasIdentifiedFunctionResponses()) {
      findUserMessageForInvocation(context.session.events, context.invocationId) ?: message
    } else {
      message
    }

  /**
   * Applies the provided [stateDelta] to the given [event].
   *
   * @param event The event to modify.
   * @param stateDelta The state changes to apply.
   */
  internal fun applyStateDelta(event: Event, stateDelta: Map<String, Any>?) {
    if (stateDelta != null) {
      event.actions.stateDelta.putAll(stateDelta)
    }
  }

  /**
   * Gives a function-response message the branch and isolation scope of the call it answers, so the
   * answer lands in the history of the branch and scope the call was made in. A message answering
   * calls on several branches takes their common branch, which each of them reads.
   */
  private suspend fun Event.withContextFromMatchingCall(context: InvocationContext): Event {
    // The latest call with each id, as an id can be asked again.
    val callsById = mutableMapOf<String, Event>()
    for (event in context.getEvents(currentInvocation = true)) {
      for (call in event.functionCalls()) {
        call.id?.let { callsById[it] = event }
      }
    }
    val calls = functionResponses().mapNotNull { response -> response.id?.let { callsById[it] } }
    return copy(
      branch = BranchPath.commonPrefix(calls.map { it.branch }).ifEmpty { null } ?: branch,
      isolationScope = isolationScope ?: calls.firstNotNullOfOrNull { it.isolationScope },
    )
  }

  /**
   * Sets up an [InvocationContext] for a brand new invocation.
   *
   * @param session The current session.
   * @param invocationId An optional ID for the invocation.
   * @param newMessage The initial user message.
   * @param runConfig Configuration for the run.
   * @param stateDelta Optional state changes.
   * @return The prepared [InvocationContext].
   */
  protected suspend fun setupContextForNewInvocation(
    session: Session,
    invocationId: String?,
    newMessage: Content,
    runConfig: RunConfig?,
    stateDelta: Map<String, Any>?,
  ): InvocationContext {
    // Create invocation context
    return InvocationContext(
        session = session,
        runConfig = runConfig,
        agent = agent,
        node = node,
        invocationId = invocationId ?: newInvocationId(),
        artifactService = artifactService,
        memoryService = memoryService,
        sessionService = sessionService,
        userContent = newMessage,
        pluginManager = pluginManager,
        resumabilityConfig = resumabilityConfig,
        eventsCompactionConfig = eventsCompactionConfig,
        contextCacheConfig = contextCacheConfig,
      )
      .let {
        // Run callbacks and append user message to session
        handleNewUserContent(it, newMessage, stateDelta)
      }
      .let { routeToAgentToRun(it) }
  }

  /**
   * Returns [context] rooted on the unit chosen from session history, so a follow-up can land on
   * the sub-agent that handled the previous turn. A routed sub-agent runs on the branch it last ran
   * on, read from history with rewinds applied, as ADK Python does.
   */
  @OptIn(FrameworkInternalApi::class)
  private suspend fun routeToAgentToRun(context: InvocationContext): InvocationContext {
    val unitToRun = selectAgentToRun(context)
    if (unitToRun !is BaseAgent || unitToRun === root) {
      return context.withRoot(unitToRun).copy(branch = null)
    }
    val liveEvents = applyRewinds(context.session.events)
    val routed =
      context
        .withRoot(unitToRun)
        .copy(branch = resumeBranch(liveEvents, invocationId = null, unitToRun))
    // A sub-agent that ran in a paused task's scope answers a reply stored there, as in Python.
    val replyScope =
      liveEvents.lastOrNull { it.author == Role.USER }?.isolationScope ?: return routed
    if (liveEvents.lastOrNull { it.author == unitToRun.name }?.isolationScope != replyScope) {
      return routed
    }
    return routed.copy(frameworkData = routed.frameworkData.copy(isolationScope = replyScope))
  }

  /**
   * Sets up an [InvocationContext] for a resumed invocation.
   *
   * @param session The current session.
   * @param newMessage Optional new message content.
   * @param invocationId The ID of the invocation to resume.
   * @return The prepared [InvocationContext].
   * @throws UnsupportedOperationException if resumable sessions are not supported.
   */
  protected suspend fun setupContextForResumedInvocation(
    session: Session,
    newMessage: Content?,
    invocationId: String?,
    runConfig: RunConfig?,
    stateDelta: Map<String, Any>?,
  ): InvocationContext {
    if (session.events.isEmpty()) {
      throw IllegalArgumentException("Session ${session.key.id} has no events to resume.")
    }

    val effectiveInvocationId =
      invocationId
        ?: session.events
          .lastOrNull { it.invocationId != null && !it.isCompactionEvent() }
          ?.invocationId
        ?: throw IllegalArgumentException("No invocation ID found to resume.")

    val userMessage =
      newMessage
        ?: findUserMessageForInvocation(session.events, effectiveInvocationId)
        ?: throw IllegalArgumentException(
          "No user message available for resuming invocation: $effectiveInvocationId"
        )

    val context =
      InvocationContext(
        session = session,
        runConfig = runConfig,
        agent = agent,
        node = node,
        invocationId = effectiveInvocationId,
        artifactService = artifactService,
        memoryService = memoryService,
        sessionService = sessionService,
        userContent = userMessage,
        pluginManager = pluginManager,
        resumabilityConfig = resumabilityConfig,
        eventsCompactionConfig = eventsCompactionConfig,
        contextCacheConfig = contextCacheConfig,
      )

    val currentContext =
      if (newMessage != null) {
        handleNewUserContent(context, newMessage, stateDelta)
      } else {
        context
      }

    currentContext.populateInvocationAgentStates()

    return if (currentContext.endOfAgents[root.name] == false) {
      // The root has a pending checkpoint (a mid-run workflow such as Sequential/Loop/Parallel):
      // keep it as the agent to run so it fast-forwards and advances its remaining sub-agents.
      currentContext
    } else {
      // The root is finished (e.g. an LlmAgent that transferred and closed) or has no checkpoint:
      // resolve the agent to actually resume from history -- e.g. the transferred-to sub-agent --
      // and restore its branch. A genuinely finished invocation is caught by the endOfAgents no-op
      // guard in runInvocation.
      val resumeRoot = selectAgentToRun(currentContext)
      // A node root has no agent tree to restore a branch from, so it keeps the one it has.
      val resumedBranch =
        (resumeRoot as? BaseAgent)?.let { resumeBranch(session.events, effectiveInvocationId, it) }
          ?: currentContext.branch
      currentContext.withRoot(resumeRoot).copy(branch = resumedBranch)
    }
  }

  /**
   * Returns the branch [resumeAgent] last ran on, or null for the root branch. Only events in
   * [invocationId] count when it is given, and events without a branch are skipped. Restoring the
   * branch lets an agent under a [ParallelAgent][com.google.adk.kt.agents.ParallelAgent] see its
   * branch-scoped paused calls.
   */
  private fun resumeBranch(
    events: List<Event>,
    invocationId: String?,
    resumeAgent: BaseAgent,
  ): String? {
    // A streaming tool's message carries the agent's name on its own branch, so it is skipped.
    val toolCallIds = events.functionCallIds()
    for (event in events.asReversed()) {
      val branch = event.branch
      if (
        (invocationId == null || event.invocationId == invocationId) &&
          event.author == resumeAgent.name &&
          !branch.isNullOrEmpty() &&
          !isToolBranch(branch, resumeAgent.name, toolCallIds)
      ) {
        return branch
      }
    }
    return null
  }

  /**
   * Whether [root] runs through [NodeRunner]: a non-agent node does, and so does an [LlmAgent]
   * passed as the runner's [node], which may then use agent modes.
   */
  private val runsOnNodePath: Boolean
    get() = root !is BaseAgent || node is LlmAgent

  /**
   * Runs whatever this invocation is rooted on. Any non-agent [Node] (a
   * [Workflow][com.google.adk.kt.workflow.Workflow] or a standalone node) runs through
   * [NodeRunner], and an agent as [runAgentRoot] decides.
   */
  private fun runRoot(context: InvocationContext, isLiveCall: Boolean): Flow<Event> =
    when (val root = context.node ?: context.agent) {
      is BaseAgent ->
        if (isLiveCall) runLiveAgentRoot(root, context) else runAgentRoot(root, context)
      else -> NodeRunner.runRoot(root, context)
    }

  /**
   * Runs an agent root live. Under an [LlmAgent] passed as the runner's [node], a tool can run a
   * node, as it can when the root runs turn-based, and the node's events reach the caller beside
   * the agent's.
   */
  private fun runLiveAgentRoot(agent: BaseAgent, context: InvocationContext): Flow<Event> {
    if (node !is LlmAgent) return agent.runLive(context)
    return NodeRunner.withEventSink(context, ownEventsInStep = true) { liveContext, sink ->
      try {
        agent.runLive(liveContext).collect { sink.send(it) }
        null
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        // Once cancelled, nothing awaits a returned failure, so only a throw reaches the caller.
        if (!currentCoroutineContext().isActive) throw e
        // Returned, so the events sent before it still reach the caller first.
        e
      }
    }
  }

  /**
   * Rejects, when the runner is built, a root that can't run. An agent root not passed as a node
   * keeps the classic flow, so no agent in its tree may set a mode.
   */
  private fun requireRunnableRoot() {
    val rootAgent = root as? BaseAgent ?: return
    if (rootAgent is LlmAgent && runsOnNodePath) {
      require(rootAgent.mode != AgentMode.SINGLE_TURN) {
        "LlmAgent as root agent must have mode='chat' or 'task', but got mode='single_turn'."
      }
      requireNodeNamesInTree(rootAgent)
      return
    }
    val agentsWithMode =
      (listOf(rootAgent) + rootAgent.descendantAgents())
        .filter { (it as? LlmAgent)?.mode != null }
        .map { it.name }
    require(agentsWithMode.isEmpty()) {
      "Agents $agentsWithMode set a mode, which needs the root LlmAgent passed as a node, such as" +
        " with App(rootNode = ...)."
    }
  }

  /** Any agent in the tree can start a later turn as a node, so every name must fit a node path. */
  private fun requireNodeNamesInTree(rootAgent: BaseAgent) {
    val invalidNames =
      rootAgent.descendantAgents().map { it.name }.filterNot(::isValidNodeName).distinct().sorted()
    require(invalidNames.isEmpty()) {
      "Sub-agents $invalidNames can run as workflow nodes, so their names must not contain '.'."
    }
  }

  /**
   * Runs an agent root. Under an [LlmAgent] passed as the runner's [node], the agent picked for
   * this turn runs as a workflow node; any other agent root keeps its own lifecycle.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun runAgentRoot(agent: BaseAgent, context: InvocationContext): Flow<Event> {
    val rootAgent = node as? LlmAgent ?: return agent.runAsync(context)
    val mode = AgentModeOverride(agent = rootAgent, mode = rootAgent.mode ?: AgentMode.CHAT)
    val nodeContext =
      context.copy(frameworkData = context.frameworkData.copy(agentModeOverride = mode))
    return NodeRunner.runRoot(agent, nodeContext)
  }

  private fun BaseAgent.descendantAgents(): List<BaseAgent> = subAgents.flatMap {
    listOf(it) + it.descendantAgents()
  }

  /**
   * Picks which agent handles this turn. A follow-up turn can land on a sub-agent chosen from the
   * prior turn's history; a node root has no agent tree, so it always runs itself.
   */
  private suspend fun selectAgentToRun(context: InvocationContext): Node =
    (root as? BaseAgent)?.let { findAgentToRun(context, it) } ?: root

  /**
   * Returns the latest event of the task still waiting on the user: the newest live event, left
   * after rewinds, whose task has not finished since. A node path scope repeats in every
   * invocation, so a terminal `finish_task` response closes only the events before it and the rest
   * of its invocation; a sealed, canceled invocation closes its tasks, as in ADK Python. Compaction
   * events, which carry an invocation id of their own, are skipped, as in ADK Python.
   */
  private fun pausedTaskEvent(events: List<Event>): Event? {
    val live = applyRewinds(events)
    val lastFinish = mutableMapOf<String, IndexedValue<Event>>()
    val aborted = mutableSetOf<String?>()
    for (indexed in live.withIndex()) {
      if (indexed.value.isAbortEvent) aborted += indexed.value.invocationId
      val scope = indexed.value.isolationScope ?: continue
      if (FinishTaskTool.isTerminalResponse(indexed.value)) lastFinish[scope] = indexed
    }
    return live
      .withIndex()
      .lastOrNull { (index, event) ->
        if (event.isCompactionEvent()) return@lastOrNull false
        val scope = event.isolationScope ?: return@lastOrNull false
        if (event.invocationId in aborted) return@lastOrNull false
        val finish = lastFinish[scope]
        finish == null || (index > finish.index && event.invocationId != finish.value.invocationId)
      }
      ?.value
  }

  /**
   * Finds the appropriate [BaseAgent] to run for the session in [context].
   *
   * @param context The current invocation context.
   * @param rootAgent The root agent of the runner.
   * @return The agent that should be executed.
   */
  protected suspend fun findAgentToRun(
    context: InvocationContext,
    rootAgent: BaseAgent,
  ): BaseAgent {
    val lastEvent = context.session.events.lastOrNull()

    // 1. If the last event is a USER function response, route it back to the agent that issued the
    // corresponding function call, regardless of that agent's type or transferability (e.g. a
    // remote a2a agent may surface a credential request as a long-running function call). Mirrors
    // Python ADK 1.x `runners.py:_find_agent_to_run`.
    if (lastEvent?.author == Role.USER && lastEvent.functionResponses().isNotEmpty()) {
      val liveEvents = applyRewinds(context.session.events)
      // As in ADK Python, an answer that follows a seal is not routed by the call it answers.
      val afterSeal = liveEvents.lastOrNull { it.author != Role.USER }?.isAbortEvent == true
      val matchingCall =
        findCallAnsweredBy(liveEvents, lastEvent)
          ?: context.findMatchingFunctionCall(lastEvent)?.takeIf { it in liveEvents }
      if (!afterSeal && matchingCall != null && matchingCall.author != Role.USER) {
        // An author no longer in the agent tree falls through to the history scan, as in Python.
        val agentToRun = rootAgent.findAgent(matchingCall.author)
        if (agentToRun != null) {
          return resolveTaskDelegator(agentToRun, rootAgent)
        }
      }
    }

    // 2. Scan backwards to find the last active agent.
    //
    // Both filters are off: this matches Python's `reversed(session.events)` in
    // `_find_agent_to_run` (see `runners.py` line 1185 for the equivalent). Filtering by
    // current branch would be wrong because the runner constructs a fresh context here whose
    // `branch` is null, while events from prior turns of sub-agents are tagged with non-null
    // branch paths (e.g. "root.subagent") - a branch filter would discard the very events we
    // need to look at to decide which sub-agent should keep handling the conversation.
    val filteredEvents =
      context.getEvents(currentInvocation = false, currentBranch = false).reversed().filter { event
        ->
        // A seal's author does not say who holds the conversation, as in ADK Python.
        event.author != Role.USER &&
          !event.isAbortEvent &&
          event.actions.agentState == null &&
          !event.actions.endOfAgent
      }

    for (event in filteredEvents) {
      if (event.author == rootAgent.name) {
        return rootAgent
      }

      val agentToRun = rootAgent.findAgent(event.author) ?: continue

      // Check for transferability up the tree.
      if (isTransferableAcrossAgentTree(agentToRun)) {
        return resolveTaskDelegator(agentToRun, rootAgent)
      }
    }

    return rootAgent
  }

  /**
   * Returns the agent that called the outermost task or single-turn agent [agent] runs inside, or
   * [agent] when it runs in none, so that caller resumes it. Mirrors Python ADK's
   * `_resolve_task_delegator`, and the ancestor authors Python's `_resolve_resumed_agent` uses for
   * an interrupt inside a tool's sub-branch.
   */
  private fun resolveTaskDelegator(agent: BaseAgent, rootAgent: BaseAgent): BaseAgent {
    var delegator = agent
    var current = agent
    while (current !== rootAgent) {
      val parent = current.parentAgent ?: break
      if ((current as? LlmAgent)?.mode.runsAsTool) delegator = parent
      current = parent
    }
    return delegator
  }

  /**
   * Returns the latest event carrying the call that [responseEvent]'s first response answers,
   * searching the whole session because a non-resumable runner receives it in a new invocation.
   * Returns null when the responses answer calls from several agents, since no one agent can take
   * them all; the caller then matches only within the current invocation.
   */
  private fun findCallAnsweredBy(events: List<Event>, responseEvent: Event): Event? {
    val callEvents =
      responseEvent.functionResponses().map { response ->
        response.id?.let { id ->
          events.lastOrNull { event -> event.functionCalls().any { it.id == id } }
        }
      }
    val first = callEvents.firstOrNull() ?: return null
    return first.takeIf { callEvents.all { it == null || it.author == first.author } }
  }

  /**
   * Whether [agentToRun] can transfer across the agent tree, walking from [agentToRun] up through
   * every ancestor to the root. Mirrors Python ADK's `_is_transferable_across_agent_tree`
   * (`runners.py`): every agent in the chain must (a) be an [LlmAgent] -- only LLM agents can host
   * a conversational follow-up, so a [com.google.adk.kt.agents.SequentialAgent] /
   * [com.google.adk.kt.agents.LoopAgent] / [com.google.adk.kt.agents.ParallelAgent] ancestor is a
   * hard stop (Python excludes them via `hasattr(agent, 'disallow_transfer_to_parent')`) -- and (b)
   * have `disallowTransferToParent = false`. Otherwise the candidate is rejected so the next user
   * turn falls back to a higher candidate (typically the root) instead of being trapped inside a
   * workflow agent's child.
   */
  private fun isTransferableAcrossAgentTree(agentToRun: BaseAgent): Boolean {
    var current: BaseAgent? = agentToRun
    while (current != null) {
      if (current !is LlmAgent || current.disallowTransferToParent) {
        return false
      }
      current = current.parentAgent
    }
    return true
  }

  /**
   * Runs the onEvent callbacks on [event]. The run config's custom metadata is applied before them,
   * so callbacks see it, and again after, in case a callback returned an event without it.
   */
  private suspend fun processEventWithPluginCallbacks(
    context: InvocationContext,
    event: Event,
  ): Event {
    val enriched = applyRunConfigCustomMetadata(event, context.runConfig)
    val processed = runOnEventCallbacksPipeline(pluginManager.onEventCallbacks, context, enriched)
    return applyRunConfigCustomMetadata(processed, context.runConfig)
  }

  /**
   * Appends [event] to the session and flushes the session when [event] is a final response, so the
   * caller never receives a final response that a buffering session service has not persisted.
   */
  private suspend fun appendAndFlushIfFinal(context: InvocationContext, event: Event) {
    val unused = sessionService.appendEvent(context.session, event)
    if (event.isFinalResponse) sessionService.flush(context.session.key)
  }

  private fun applyRunConfigCustomMetadata(event: Event, runConfig: RunConfig?): Event {
    val runConfigMetadata = runConfig?.customMetadata
    if (runConfigMetadata.isNullOrEmpty()) return event

    return event.copy(customMetadata = runConfigMetadata + (event.customMetadata ?: emptyMap()))
  }

  private fun newInvocationId(): String {
    return "e-" + Uuid.random()
  }

  /**
   * Runs post-invocation sliding-window context compaction over [session] when configured. A no-op
   * when no compaction config was supplied or sliding-window compaction is not configured. The
   * compactor appends a single summary [Event] to [session] (via [sessionService]) when the
   * configured invocation interval is reached.
   */
  private suspend fun runPostInvocationCompaction(session: Session) {
    val config = eventsCompactionConfig ?: return
    if (!config.hasSlidingWindowConfig()) return
    SlidingWindowEventCompactor(config).compact(session, sessionService)
  }

  private companion object {
    private val logger = LoggerFactory.getLogger(AbstractRunner::class)

    /**
     * Returns [config] with a default [LlmEventSummarizer] injected when compaction is configured
     * but no summarizer was supplied. The default summarizer uses [rootAgent]'s model, so
     * [rootAgent] must be an [LlmAgent] in that case; otherwise an [IllegalArgumentException] is
     * thrown. Returns [config] unchanged when it is `null` or already carries a summarizer. Any
     * configured compaction strategy needs a summarizer, so this does not depend on which strategy
     * is set.
     */
    private fun resolveEventsCompactionConfig(
      rootAgent: BaseAgent?,
      config: EventsCompactionConfig?,
    ): EventsCompactionConfig? {
      if (config == null || config.summarizer != null) return config
      val model =
        (rootAgent as? LlmAgent)?.model
          ?: throw IllegalArgumentException("No BaseLlm model available for event compaction")
      return config.copy(summarizer = LlmEventSummarizer(model))
    }
  }
}

/**
 * Whether this is the caller's [stop] or a same-class copy of it, judged by class and `cause`,
 * rather than an exception of another class or cause that the agent threw while unwinding. With JVM
 * assertions on, as in Gradle tests, upstream kotlinx's stack-trace recovery can rethrow an
 * exception that crosses a coroutine boundary as a same-class copy caused by the original, or by
 * the original's cause for a copy of a copy. Builds without that recovery keep the same object, and
 * first() or take(n) are never copied.
 */
private fun Throwable.isCopyOf(stop: Throwable): Boolean =
  this === stop ||
    (this::class == stop::class && (cause === stop || (stop.cause != null && cause === stop.cause)))
