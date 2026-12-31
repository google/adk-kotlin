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

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.generateRequestCredentialEvent
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.runAfterModelCallbacksPipeline
import com.google.adk.kt.callbacks.runBeforeModelCallbacksPipeline
import com.google.adk.kt.callbacks.runOnModelErrorCallbacksPipeline
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.generateRequestConfirmationEvent
import com.google.adk.kt.events.getLongRunningFunctionIds
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.CascadeLiveConnection
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LiveInput
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.models.SPEECH_WAIT_TIMEOUT
import com.google.adk.kt.models.SPOKEN_REPLY_WAIT_TIMEOUT
import com.google.adk.kt.models.SentMessageCount
import com.google.adk.kt.models.answersCallsOnly
import com.google.adk.kt.models.hasFunctionResponse
import com.google.adk.kt.models.liveSocketLossCause
import com.google.adk.kt.models.mixesAnswers
import com.google.adk.kt.models.toTracePayload
import com.google.adk.kt.models.withInlineDataSummarized
import com.google.adk.kt.models.withoutModelOutput
import com.google.adk.kt.plugins.GlobalInstructionPlugin
import com.google.adk.kt.processors.LlmRequestProcessor
import com.google.adk.kt.processors.LlmResponseProcessor
import com.google.adk.kt.processors.OUT_OF_TURN_ANSWER_KEY
import com.google.adk.kt.processors.createFinalModelResponseEvent
import com.google.adk.kt.processors.findTransferTargets
import com.google.adk.kt.processors.getStructuredModelResponse
import com.google.adk.kt.processors.liveTransferTargets
import com.google.adk.kt.processors.offersTaskCompletedTool
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.telemetry.EMPTY_JSON
import com.google.adk.kt.telemetry.Span
import com.google.adk.kt.telemetry.TelemetryAttributes
import com.google.adk.kt.telemetry.TelemetryContextElement
import com.google.adk.kt.telemetry.capturedJson
import com.google.adk.kt.telemetry.noop.NoOpSpan
import com.google.adk.kt.telemetry.toDecimal
import com.google.adk.kt.telemetry.tracedFlow
import com.google.adk.kt.telemetry.withCoroutineSpanCurrent
import com.google.adk.kt.telemetry.withSpan
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.GoogleSearchAgentTool
import com.google.adk.kt.tools.GoogleSearchTool
import com.google.adk.kt.tools.TaskCompletedTool.Companion.TASK_COMPLETED_TOOL_NAME
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.TransferToAgentTool.Companion.TRANSFER_TO_AGENT_TOOL_NAME
import com.google.adk.kt.tools.VertexAiSearchAgentTool
import com.google.adk.kt.tools.VertexAiSearchTool
import com.google.adk.kt.tools.createGoogleSearchAgent
import com.google.adk.kt.tools.createVertexAiSearchAgent
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.InteractionStatus
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.VoiceActivityType
import com.google.adk.kt.workflow.NodeInterruptedException
import com.google.errorprone.annotations.CanIgnoreReturnValue
import com.google.genai.kotlin.GenAiApiException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmSynthetic
import kotlin.jvm.Volatile
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Encapsulates the logic for a single turn of an [LlmAgent].
 *
 * A turn consists of preparing a request, calling the model, processing the response, and handling
 * any ensuing actions (like function calls or transfers).
 *
 * @property agent The agent executing the turn.
 * @property context The current invocation context.
 * @property requestProcessors The pipeline of request processors to run before model call.
 * @property responseProcessors The pipeline of response processors to run after model call.
 * @property liveTools The live run's streaming tools, set by [executeLive] on the turns it runs;
 *   null otherwise.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LlmAgentTurn(
  private val agent: LlmAgent,
  private val context: InvocationContext,
  private val requestProcessors: List<LlmRequestProcessor>,
  private val responseProcessors: List<LlmResponseProcessor>,
  private val liveTools: LiveStreamingTools? = null,
  private val reconnectRandom: Random = Random.Default,
) {

  /**
   * Whether this step's response processing (response processors, tool calls, transfers) or the
   * caller handling an event failed in [passOn]. Python runs both outside its `call_llm` span, so
   * neither sets that span's `error.type`.
   */
  private var passOnFailed = false

  /**
   * Tool map resolved once in [prepareLiveSession] for this live session (reused across handle
   * reconnects; a fresh [restartedTurn] prepares anew). Written once before the sender and receiver
   * start; they only read it.
   */
  @Volatile private var liveToolMap: Map<String, BaseTool>? = null

  private fun requireLiveToolMap(): Map<String, BaseTool> =
    checkNotNull(liveToolMap) { "liveToolMap read before prepareLiveSession completed" }

  /**
   * Keeps the run's audio when `LiveRunConfig.saveLiveBlob` asks for it; null records nothing. It
   * is also null without an artifact service, which leaves nowhere to save a recording.
   */
  private val audioCache: AudioCacheManager? by lazy {
    when {
      context.runConfig?.live?.saveLiveBlob != true -> null
      context.artifactService == null -> {
        logger.warn {
          "LiveRunConfig.saveLiveBlob is set but the run has no artifact service, so live audio " +
            "and image frames are not recorded."
        }
        null
      }
      else -> AudioCacheManager(context)
    }
  }

  /** Returns this turn's live run, which the runner opens before any live turn starts. */
  private fun liveRun(): LiveRun =
    checkNotNull(context.liveRun) { "a live run needs a live request queue on its context" }

  /**
   * The request the send loop has taken off the queue but not yet written.
   *
   * Kept across reconnects because the unlimited channel preserves only requests still in the
   * queue; a request already taken is lost when the sender is cancelled.
   */
  private val pendingRequest = AtomicReference<PendingSend?>(null)

  /**
   * The newest session resumption handle, or null when there is none; a reconnect resumes from it.
   *
   * Held on this turn and never persisted, so a restart or a transfer begins with a new turn and no
   * handle. Without a handle, a dropped connection fails rather than silently starting a new
   * conversation.
   */
  private val resumptionHandle = AtomicReference<String?>(null)

  /** The input a transparent session's handle does not cover yet, which a resume re-sends. */
  private val unconsumed = UnconsumedInput()

  /**
   * Whether this turn sent the caller's audio, which the history holds only as its transcription.
   * Audio sent before the turn does not count, even when a caller's handle resumes its session.
   */
  @Volatile private var sentAudio = false

  /**
   * The transfer or `task_completed` the model or a background call's answer asked for, kept so
   * that a drop before the handover does not lose it.
   */
  private val pendingHandover = AtomicReference<PendingHandover?>(null)

  /** The latest live connection attempt, so teardown sees a failed or dropped connection. */
  @Volatile private var lastAttempt: LiveAttemptResult? = null

  /** Whether the latest live connection attempt recorded a write failure or transport drop. */
  private val lastAttemptConnectionFailed: Boolean
    get() = lastAttempt?.connectionFailed == true

  /**
   * A callback's reply to a blocked input, held until the collector confirms delivery so a drop
   * mid-emit cannot lose it; [runLiveSession] emits it after the attempt if still undelivered, as
   * ADK Python enqueues the reply before waiting.
   */
  private val pendingBlockedReply = AtomicReference<Event?>(null)

  /** Saves recordings for the connection being read; null between connections. */
  private val recordingSaves = AtomicReference<RecordingSaves?>(null)

  /** Whether the store timed out on the saves still running when the last connection ended. */
  @Volatile private var storeTimedOut = false

  /**
   * The save of a turn end that outlasted [AudioCacheManager.SAVE_TIMEOUT] on this connection.
   * While it runs, the store counts as hung and no later save on this connection waits.
   */
  @Volatile private var hungTurnEndSave: Job? = null

  /**
   * The turn-end event held while its recordings save, so a drop that cuts the wait short still
   * delivers it after them.
   */
  private val pendingTurnEnd = AtomicReference<Event?>(null)

  /**
   * The model's speech heard during a handover's pause and not yet emitted. It goes out once the
   * reading has ended: after a drop ends it, or once the writing has stopped too.
   */
  private val speechInPause = AtomicReference<List<LlmResponse>?>(null)

  /**
   * The completed turns callbacks put in place of blocked output or speech in a run that records,
   * in order, held until the connection has closed and the turn's recordings are saved, so they
   * follow them.
   */
  private val pendingBlockedTurns = AtomicReference(emptyList<Event>())

  /**
   * The model's output transcription so far in this turn, which the after-model callbacks screen.
   */
  @Volatile private var spoken = ""

  /**
   * The model's words in this reply that passed the callbacks and reached the caller; a cut reply
   * keeps them.
   */
  @Volatile private var deliveredSpoken = ""

  /** The user's speech in this turn that the connection has not yet marked finished. */
  @Volatile private var unfinishedInput = ""

  /** Speech stored ahead of a tool call, so the connection's own finished copy is skipped. */
  @Volatile private var storedInput: String? = null

  /**
   * The current attempt's connection when it is a [CascadeLiveConnection], whose model reads only
   * finished speech. Connections that wrap a [CascadeLiveConnection] are not recognized. Set only
   * while collecting the flow returned by [collectLiveTurns].
   */
  @Volatile private var cascadeConnection: CascadeLiveConnection? = null

  /**
   * Whether the reader is running a turn's blocking calls or waiting for earlier sequential calls
   * first, so it is not reading responses.
   */
  @Volatile private var runningTurnCalls = false

  /**
   * Whether the model is speaking a reply on a connection other than CascadeLive's: set by its
   * audio, cleared by its turn end, a bare interruption (or the words after a cut-off), a call, a
   * block, a go-away or a cut. A background handover lets that reply end.
   */
  @Volatile private var replying = false

  /** Whether the model is speaking a reply that a go-away's drain lets finish. */
  @Volatile private var replyingInDrain = false

  /**
   * Whether a barge-in cut the reply off before the connection sent the finished copy of its words.
   */
  @Volatile private var awaitsCutOffWords = false

  /** The background calls of the model's current turn, which a handover in it waits for. */
  private val turnCallIds = AtomicReference<Set<String>>(emptySet())

  /** Whether the live turn ended, so the model's next output starts a new [turnCallIds] set. */
  private val modelTurnEnded = AtomicBoolean(false)

  /** Whether this live round delegated a task, so it cannot finish its own yet. */
  private val delegated = AtomicBoolean(false)

  /**
   * The model's words held, in order, until it is clear whether a tool call follows: during a
   * drain, or while the user is still speaking.
   */
  private val heldOutput = mutableListOf<LlmResponse>()

  /**
   * A transfer set while the user was still speaking, which waits until that speech passes; if the
   * connection ends first, [runLiveSession] screens the speech so far and then applies it.
   */
  @Volatile private var heldTransfer: String? = null

  /**
   * Executes the turn logic and returns a flow of events.
   *
   * The execution follows these stages:
   * 1. **REQUEST PREPARATION**: Builds the request with instructions and tools, registering
   *    request-scoped tools -- notably `transfer_to_agent` -- before any resume path is chosen.
   * 2. **RESUMPTION CHECK**: If this invocation paused (a long-running tool call, or an unresolved
   *    function/transfer call), resume without re-invoking the model instead of starting a new
   *    step.
   * 3. **MODEL INVOCATION**: Calls the underlying model to generate content based on the request.
   * 4. **POST-PROCESSING & ACTION EXECUTION**: Runs response processors on model outputs and
   *    executes tool calls, auth requests, or triggers agent transfers if applicable.
   */
  fun execute(): Flow<Event> = flow {
    if (context.isEndOfInvocation) return@flow

    // STAGE 1: Build the request first so request-scoped tools -- notably the `transfer_to_agent`
    // tool added by `AgentTransferProcessor` -- are registered before we choose a resume path.
    // Mirrors Python ADK 1.x `_run_one_step_async`, which always preprocesses before resuming.
    val prepared =
      when (val requestOrResponse = prepareRequest { emit(it) }) {
        is RequestOrResponse.Request -> requestOrResponse
        is RequestOrResponse.Response -> {
          val response = requestOrResponse.response
          emit(
            Event(
              id = Uuid.random(),
              invocationId = context.invocationId,
              author = agent.name,
              branch = context.branch,
              content = response.content,
            )
          )
          return@flow
        }
      }

    // STAGE 2: Resumption check.
    // If this invocation paused on a long-running tool call, do not re-execute it. HITL resumption
    // follows a separate path: the user replies with a `FunctionResponse` for the synthetic
    // `adk_request_confirmation` call, handled by the RequestConfirmationProcessor in STAGE 1.
    if (context.shouldPause()) {
      return@flow
    }

    // If the last event in this invocation is an unresolved function call (a transfer or tool call
    // that paused before producing a response), resume by executing it directly with the tools
    // registered on the request above, without re-invoking the model. A transferred-to sub-agent
    // shares its parent's branch (see `BaseAgent.runAsync`), so it sees the parent's transfer
    // response here and won't re-run the parent's still-pending call. Mirrors Python ADK 1.x
    // `base_llm_flow._run_one_step_async`.
    //
    // Ordering invariant with `shouldPause()` above: it has already returned for a still-unanswered
    // long-running call (a `Unit` defer that emitted no response), so by this point a last
    // function-call event is always a genuinely unresolved call (e.g. a transfer) -- never a
    // long-running pause. A long-running call answered by a response (the tool's own value, or a
    // user-injected resume) does not pause; the model summarizes it instead.
    val events = context.getEvents(currentInvocation = true, currentBranch = true)
    val lastEvent = events.lastOrNull()
    // An answer below a paused single-turn tool's branch replays the tool's call.
    val subBranchCall = lastEvent?.let { pausedToolCallToReplay(it, events) }
    if (subBranchCall != null) {
      emitAll(handleActions(subBranchCall, prepared.toolsFor()))
      return@flow
    }
    if (context.isResumable && lastEvent != null && lastEvent.functionCalls().isNotEmpty()) {
      emitAll(handleActions(lastEvent, prepared.toolsFor()))
      return@flow
    }

    // STAGES 3 & 4: Model Invocation & Post-processing
    invokeAndProcessModel(prepared).collect { emit(it) }
  }

  /**
   * Returns the call event to replay when the answers so far resume a single-turn tool that paused,
   * else null. For example, with this history:
   * ```
   * author       branch                 event
   * coordinator  coordinator            calls helper (id c1) and lookup (id c2)
   * coordinator  coordinator            lookup answers
   * helper       coordinator.helper@c1  calls the long-running approve (id a1); the turn pauses
   * user         coordinator.helper@c1  answers approve
   * ```
   *
   * a1 was called below the branch `c1` opened, so this returns the coordinator's call event with
   * only the helper call, since lookup already has a response. Python replays every unanswered call
   * too.
   */
  private suspend fun pausedToolCallToReplay(answer: Event, events: List<Event>): Event? {
    // Only a user's function response resumes a paused tool.
    if (answer.author != Role.USER || answer.functionResponses().isEmpty()) return null
    // A resumable run gathers answers across replies; otherwise this reply's answers decide.
    val triggerIds = answeredCallIds(if (context.isResumable) events else listOf(answer))
    // By id, not by the reply's branch, since one reply can also answer the agent's own calls.
    val runIds = context.toolCallsWithAnswersBelow(triggerIds)
    val callEvent =
      events.findLast { event ->
        event.author == agent.name && event.functionCalls().any { it.id in runIds }
      } ?: return null
    val content = callEvent.content ?: return null
    // Only answers after this event count, as an earlier call may have used the same id.
    val answeredAfter = answeredCallIds(events.dropWhile { it !== callEvent })
    // The calls without answers run again; with none left, the tool has already finished.
    val parts =
      content.parts.filter { it.functionCall == null || it.functionCall.id !in answeredAfter }
    if (parts.none { it.functionCall != null }) return null
    return callEvent.copy(content = content.copy(parts = parts))
  }

  private suspend fun prepareRequest(emitEvent: suspend (Event) -> Unit): RequestOrResponse {
    val request = LlmRequest()

    val processedRequest =
      requestProcessors.fold(request) { req, processor ->
        processor.process(context, req) { emitEvent(it) }
      }

    val toolContext = ToolContext(invocationContext = context)
    val reqAfterCodeExecutor =
      canonicalDirectTools.fold(processedRequest) { req, tool ->
        tool.processLlmRequest(toolContext, req)
      }

    val listedToolsetTools = mutableListOf<BaseTool>()
    val finalRequest =
      agent.toolsets.fold(reqAfterCodeExecutor) { req, toolset ->
        val setReq = toolset.processLlmRequest(toolContext, req)
        val tools = toolset.getTools(context.toReadonlyContext())
        listedToolsetTools.addAll(tools)
        tools.fold(setReq) { r, tool -> tool.processLlmRequest(toolContext, r) }
      }
    val fallbackTools = (canonicalDirectTools + listedToolsetTools).associateBy { it.name }
    return RequestOrResponse.Request(finalRequest, fallbackTools)
  }

  /** Returns this request with each tool's [liveBehavior] set on its function declaration. */
  private fun LlmRequest.withToolBehaviors(): LlmRequest {
    // The tools that prepareRequest declared, so no toolset is listed again before connecting.
    val behaviors =
      toolsDict.mapNotNull { tool -> liveBehavior(tool)?.let { tool.name to it } }.toMap()
    val tools =
      config.tools?.map { tool ->
        tool.copy(
          functionDeclarations =
            tool.functionDeclarations?.map { declaration ->
              when (val behavior = behaviors[declaration.name]) {
                null -> declaration
                else -> declaration.copy(behavior = behavior)
              }
            }
        )
      }
    return copy(config = config.copy(tools = tools))
  }

  /**
   * The agent's directly-declared tools (its own tools plus any injected by the runtime) with the
   * built-in multi-tools-limit workaround applied, resolved once per turn.
   *
   * Built-in tools (e.g. `google_search`) cannot be combined with other tools in a single request,
   * so when the agent exposes more than one tool a built-in that opted in via its
   * `bypassMultiToolsLimit` flag is swapped for a function-tool equivalent. Mirrors the Python ADK
   * `LlmAgent.canonical_tools`, which is likewise resolved once and cached per invocation.
   */
  private val canonicalDirectTools: List<BaseTool> by lazy {
    val tools = agent.tools + context.extraTools.values
    // The injected task_completed tool counts toward the limit too, as Python's len(tools) > 1.
    val injectedToolCount = if (offersTaskCompletedTool(context)) 1 else 0
    if (tools.size + agent.toolsets.size + injectedToolCount <= 1) {
      tools
    } else {
      tools.map { tool ->
        when {
          tool is GoogleSearchTool && tool.bypassMultiToolsLimit ->
            GoogleSearchAgentTool(createGoogleSearchAgent(agent.model))
          tool is VertexAiSearchTool && tool.bypassMultiToolsLimit ->
            VertexAiSearchAgentTool(createVertexAiSearchAgent(agent.model, tool))
          else -> tool
        }
      }
    }
  }

  /**
   * Runs the live conversation over a live connection, preparing the request as [execute] does,
   * draining the context's [LiveRequestQueue] onto the connection while reading one model turn at a
   * time, and screening both with the model callbacks.
   *
   * A connection that drops or retires resumes from the resumption handle; a go-away continues in a
   * fresh session when there is none, or when the last update carried none and the history holds
   * this session's speech, and a drop without one fails the run. A blocked turn always continues in
   * a fresh session, and a transfer hands the conversation to another agent that can run live.
   */
  // finishLiveRun stops the tools under NonCancellable, so the finally's stop survives.
  @Suppress("SuspendInFinally")
  fun executeLive(): Flow<Event> = flow {
    // One set per run, so streaming tools outlive reconnects and restarts but not the run itself.
    val tools =
      context.liveRequestQueue?.let { queue ->
        LiveStreamingTools(queue, agent.name, context.invocationId, currentCoroutineContext())
      }
    // Set once the caller throws, since a flow must not emit to it after that.
    var callerThrew = false
    val caller =
      FlowCollector<Event> { event ->
        try {
          this@flow.emit(event)
        } catch (e: Throwable) {
          callerThrew = true
          throw e
        }
      }
    var turn =
      LlmAgentTurn(agent, context, requestProcessors, responseProcessors, tools, reconnectRandom)
    var firstSession = true
    var failure: Throwable? = null
    try {
      // Restarting in a loop keeps repeated restarts from nesting flows.
      while (turn.runLiveSession(caller, firstSession) && !turn.context.isEndOfInvocation) {
        if (tools?.isPaused == true) break
        firstSession = false
        turn = turn.restartedTurn()
      }
      // Each restart runs on a copy, so an invocation one of them ended has to end here too.
      if (turn.context.isEndOfInvocation) context.isEndOfInvocation = true
    } catch (e: Throwable) {
      failure = e
      throw e
    } finally {
      if (
        failure == null || failure is CancellationException || failure is NodeInterruptedException
      ) {
        turn.recordPendingCallerAnswer()
      }
      turn.pendingHandover.load()?.let { handover ->
        if (!handover.written.isCompleted) {
          val toDiscard =
            if (turn.lastAttemptConnectionFailed) {
              handover.answerCallIds
            } else {
              handover.backgroundCallIds
            }
          context.liveRequestQueue?.discardAnswersTo(toDiscard)
        }
      }
      finishLiveRun(tools, failure, callerThrew)
    }
  }

  /**
   * Stops the run's streaming [tools] however the run ended, recording each call it stops, after
   * handing the caller what the tools sent (without any transfer) unless [callerThrew] or a
   * cancellation or [Error] ended the run. Only a normal end, with no [failure], first waits up to
   * [LiveRunConfig.toolFinishTimeout] for the running background calls. Unless a failure or a
   * cancellation ended the run, a tool's pause then pauses it.
   */
  // close and the record run under NonCancellable; a recorded pause throws without suspending.
  @Suppress("SuspendInFinally")
  private suspend fun FlowCollector<Event>.finishLiveRun(
    tools: LiveStreamingTools?,
    failure: Throwable?,
    callerThrew: Boolean,
  ) {
    if (tools == null) return
    var end = failure
    try {
      if (failure == null) {
        val timeout = toolFinishTimeout()
        // Emitted first, so the session stores them before the `finally` records the answers.
        if (timeout > Duration.ZERO) {
          tools.awaitRunningCalls(timeout) { next ->
            emit(next.event.withoutTransfer())
            true
          }
        }
      }
      // Keeps what finished unless the caller threw, or a cancellation or an Error ended the run.
      val deliversToolEvents =
        failure == null ||
          (!callerThrew &&
            failure !is CancellationException &&
            failure !is Error &&
            currentCoroutineContext().isActive)
      if (deliversToolEvents) {
        tools.stopRunning()
        try {
          for (event in tools.drainEvents()) emit(event.withoutTransfer())
        } catch (e: Throwable) {
          // A caller that stops early, as first() does, cancels while active; its timeout fails.
          val callerAbort =
            e is CancellationException &&
              e !is TimeoutCancellationException &&
              currentCoroutineContext().isActive
          val outerCancel = e is CancellationException && !currentCoroutineContext().isActive
          if (
            failure == null ||
              outerCancel ||
              e is Error ||
              (failure is NodeInterruptedException && !callerAbort)
          ) {
            // The caller's own pause still asks what the run's pause asked.
            if (e is NodeInterruptedException && failure is NodeInterruptedException) {
              val missing = failure.requests.filter { it !in e.requests }
              if (missing.isNotEmpty()) throw NodeInterruptedException(e.requests + missing)
            }
            throw e
          }
          // The run still fails if the caller stops or throws at one of them, as a node round can.
          failure.addSuppressed(e)
          throw failure
        }
      }
    } catch (e: Throwable) {
      end = e
      throw e
    } finally {
      recordFinalAnswers(tools.close())
      // A caller that stops reading, as a node round does at a step's end, does not cancel the run.
      val stopped = end is CancellationException && end !is TimeoutCancellationException
      if (end == null || stopped) tools.throwIfPaused()
      else if (end is NodeInterruptedException) tools.rethrowWithPauseRequests(end)
    }
  }

  private fun toolFinishTimeout(): Duration =
    context.runConfig?.live?.toolFinishTimeout ?: LiveRunConfig.DEFAULT_TOOL_FINISH_TIMEOUT

  /**
   * Runs one live session, reconnecting it as needed, and emits its events into [collector].
   *
   * @param firstSession whether this is the run's first session, which warns once about an
   *   unsupported [LlmAgent.outputSchema] after its request is prepared.
   * @return whether the session must continue in a [restartedTurn]: a callback blocked the model's
   *   output or spoken input, or a go-away left no handle; the caller has handled every event by
   *   the time this returns.
   */
  private suspend fun runLiveSession(
    collector: FlowCollector<Event>,
    firstSession: Boolean,
  ): Boolean {
    if (context.isEndOfInvocation) return false
    // Background calls outlive a restart, so they check this turn's handover, not the last one's.
    liveTools?.handingOver = { pendingHandover.load() != null }

    val queue = liveRun().requestQueue
    // Before connecting, so a second reader usually opens no session; the sender still claims it.
    liveRun().checkNoOtherReader(agent.name)
    // A background call's answer may not be stored yet, so the history must not drop its call.
    liveRun().historyKeptCallIds = liveTools?.backgroundCallIds().orEmpty()
    val request =
      try {
        prepareLiveSession(collector)
      } finally {
        liveRun().historyKeptCallIds = emptySet()
      } ?: return false
    if (firstSession) agent.warnIfLiveOutputSchemaUnsupported()
    // Once per session, as the agent's instruction is; screening keeps the plain request.
    val connectBase = request.withGlobalInstructionPlugins()
    // A fresh session's history may already hold a queued background answer; send it only once.
    if (resumptionHandle.load() == null) {
      val dropped = liveTools?.discardQueuedAnswers(liveRun().historyAnswerIds).orEmpty()
      val pending = pendingRequest.load()
      if (pending != null && dropped.any { it === pending.request }) pendingRequest.store(null)
    }
    // A connect with the caller's handle is already a resume, so it spends an attempt.
    var attempt = if (resumptionHandle.load() == null) 0 else 1
    // Reconnects that opened but completed no turn, which bound a server that keeps dropping them.
    var idleReconnects = 0
    var reconnected = false
    while (true) {
      // A tool that paused between connections pauses the run before another one opens.
      liveTools?.throwIfPaused()
      liveTools?.onBeforeConnect()
      // A timeout on the last connection says nothing about this connection's saves.
      storeTimedOut = false
      hungTurnEndSave = null
      pendingTurnEnd.store(null)
      speechInPause.store(null)
      val handle = resumptionHandle.load()
      val attemptRequest = if (handle == null) request else request.resumingFrom(handle)
      val connectRequest = if (handle == null) connectBase else connectBase.resumingFrom(handle)
      val result =
        connectAndCollect(attemptRequest, connectRequest, fresh = handle == null, queue, collector)
      val droppedBy = result.droppedBy
      // A failed write fails the run wherever it would end, but not where it goes on.
      val failure = droppedBy ?: result.writeFailure
      // Deliver any blocked reply the sender could not finish emitting before branching.
      pendingBlockedReply.exchange(null)?.let { collector.emit(it) }
      // A blocked turn's recordings save here, so later input goes to the next session or agent.
      val emittedBlocked = emitBlockedTurn(collector)
      // A stream that paused as the connection closed pauses the run before it goes on or ends.
      liveTools?.throwIfPaused()

      // A blocked turn starts a fresh session; it is not a drop. A recorded handover wins.
      if (
        (emittedBlocked || result.end == LiveTurnsEnd.BLOCKED) &&
          pendingHandover.load() == null &&
          !result.closedByCaller
      ) {
        return true
      }

      // Before the hang-up check, so a hang-up in the pause skips the handover, as in the turn.
      if (failure == null && result.end == LiveTurnsEnd.CLOSED && !queue.isClosed) {
        // Before the close audio save, so a handover answer keeps the audio for applyHandover.
        if (resumptionHandle.load() == null && heldTransfer == null) {
          deliverToolEventsAtClose(queue, collector)
        }
        settleBackgroundHandover(queue)
      }

      val goAway = result.end == LiveTurnsEnd.GO_AWAY
      // Stop once the caller hung up, unless a go-away still has queued input left to drain.
      if (result.closedByCaller || (!goAway && queue.isClosed)) {
        // Best effort: save the recordings made since the last turn ended.
        saveRecordingsAndRethrow(collector, "close", failure)
        return false
      }

      // A held transfer: screen its speech so far once, then hand over, or restart on a block.
      if (screenHeldTransfer(attemptRequest, queue, collector)) return true

      // Transfer before the drop rethrow, so a drop during the handover still hands over.
      if (applyHandover(collector, connectionFailed = result.connectionFailed)) return false

      // Without a handle a drop fails the run; a go-away continues in a fresh session below.
      if (droppedBy != null && !goAway && resumptionHandle.load() == null) {
        // Save the recordings so far, so the failed run keeps them, as the close branch does.
        emitRecordingsNow(collector, "a drop")
        throw droppedBy
      }
      // The kept handle predates the turn, so a fresh session replays it, unless the history lacks
      // speech this session heard.
      val historyHoldsSpeech =
        request.liveConnectConfig.inputAudioTranscription != null || !sentAudio
      if (goAway && result.unresumable && historyHoldsSpeech) resumptionHandle.store(null)
      // A go-away with no handle cannot resume, so it reopens a fresh session.
      val freshRestart = goAway && resumptionHandle.load() == null
      // A clean close with a handle reconnects; with none the run ends.
      if (!freshRestart && resumptionHandle.load() == null) {
        // Save the recordings so far, so a later step does not save this agent's as its own.
        saveRecordingsAndRethrow(collector, "a server close", failure)
        return false
      }
      // A background call that paused its node pauses the run instead of reconnecting.
      if (liveTools?.isPaused == true) return false
      // Only a connect that fails to open spends an attempt; one that opens may count as idle.
      if (result.opened) attempt = 0
      // A go-away never counts as idle; a completed turn resets the idle count too.
      when {
        result.completedATurn || goAway -> idleReconnects = 0
        reconnected && result.opened -> idleReconnects++
      }
      if (attempt >= MAX_RECONNECT_ATTEMPTS || idleReconnects >= MAX_RECONNECT_ATTEMPTS) {
        failAfterExhaustedReconnects(collector, failure)
      }
      attempt++
      reconnected = true
      if (
        !waitToReconnect(
          attempt,
          idleReconnects + 1,
          result.opened,
          freshRestart,
          goAway,
          droppedBy,
          queue,
        )
      ) {
        // A hang-up while waiting saves what both sides said, as the close above does.
        saveRecordingsAndRethrow(collector, "close", failure)
        return false
      }
      // No handle to resume, so leave the reconnect loop and start a fresh turn.
      if (freshRestart) return true
    }
  }

  /**
   * Prepares the session's request and seeds any caller handle. Returns null when there is nothing
   * to connect for: a request processor answered (the answer is emitted) or ended the invocation.
   */
  private suspend fun prepareLiveSession(collector: FlowCollector<Event>): LlmRequest? {
    val prepared =
      when (val result = prepareRequest { collector.emit(it) }) {
        is RequestOrResponse.Request -> result
        is RequestOrResponse.Response -> {
          collector.emit(createModelResponseEvent().copy(content = result.response.content))
          return null
        }
      }
    // A request processor can end the invocation.
    if (context.isEndOfInvocation) return null

    liveToolMap = prepared.toolsFor()
    val request = prepared.request.withToolBehaviors()

    // A non-empty caller handle seeds the first connection, so it resumes and can retry.
    request.liveConnectConfig.sessionResumption
      ?.handle
      ?.takeIf { it.isNotEmpty() }
      ?.let { resumptionHandle.store(it) }
    return request
  }

  /**
   * Opens one connection with [connectRequest], which is [request] plus the global instructions,
   * sends the history to a [fresh] session, and emits the connection's events into [collector]
   * until it ends. A transport drop ends it without throwing and is kept in the result; any other
   * failure is rethrown.
   */
  // closeQuietly runs under NonCancellable itself, so the finally's close survives cancellation.
  @Suppress("SuspendInFinally")
  private suspend fun connectAndCollect(
    request: LlmRequest,
    connectRequest: LlmRequest,
    fresh: Boolean,
    queue: LiveRequestQueue,
    collector: FlowCollector<Event>,
  ): LiveAttemptResult {
    // Null until the open returns, so the teardown can tell a failed open from a live connection.
    var connection: LiveConnection? = null
    // Closed at most once per connection, so a close that never returns holds one bound, not two.
    var closed = false
    val close: suspend () -> Boolean = {
      val conn = connection
      // A failed open leaves nothing to close, so the teardown is a no-op.
      if (closed || conn == null) true
      else {
        closed = true
        closeQuietly(conn)
      }
    }
    val result = LiveAttemptResult()
    lastAttempt = result
    // Set when the downstream collector threw, so its failure is never taken for a drop.
    var collectorFailed = false
    try {
      // Inside the try so a drop while opening is retried; a model without live support throws.
      val opened = agent.model.connect(connectRequest)
      connection = opened
      result.opened = true
      // The model replies only if history ends with the user; a resumed session already has it.
      if (fresh && request.contents.isNotEmpty()) sendTracedHistory(opened, request)
      // Only a transparent connection that counts its sends can match its handles' indices.
      val counter = (opened as? SentMessageCount)?.takeIf { it.reportsConsumedIndex }
      unconsumed.startConnection(resumed = !fresh, sentBefore = counter?.sentMessages)
      collectLiveTurns(request, opened, queue, close, result).collect { event ->
        // A failure thrown here is the caller's, not the connection's; never retry it.
        try {
          collector.emit(event)
          // Delivered, so a blocked reply no longer needs re-emitting after the attempt.
          if (event === pendingBlockedReply.load()) pendingBlockedReply.store(null)
          pendingHandover.load()?.recordDelivery(event)
        } catch (t: Throwable) {
          // Flow.trace's flowOn runs emit in the caller's context; only the caller throws here.
          collectorFailed = true
          throw t
        }
      }
    } catch (e: Throwable) {
      // The failure the connection raised, kept as it was so a run that cannot resume rethrows it.
      val failure = e.unwrapLiveSocketLost()
      if (collectorFailed || !e.isRecoverableDrop(opening = connection == null)) throw failure
      result.droppedBy = failure
    } finally {
      // The one teardown per connection, and it precedes any restart, transfer or reconnect.
      val unused = close()
    }
    // The teardown is uninterruptible, so re-check before opening any further connection.
    currentCoroutineContext().ensureActive()
    // A write the connection outlived failed on its own; only a lost socket can still resume.
    if (result.droppedBy == null && result.outlivedWriteFailure) {
      result.writeFailure?.let { writeFailure ->
        if (writeFailure.liveSocketLossCause() == null) throw writeFailure
        result.droppedBy = writeFailure
      }
    }
    return result
  }

  /**
   * Returns this request with each [GlobalInstructionPlugin]'s instruction added in plugin order,
   * since opening a live connection runs no before-model callback.
   */
  private suspend fun LlmRequest.withGlobalInstructionPlugins(): LlmRequest {
    val plugins = context.pluginManager.plugins.filterIsInstance<GlobalInstructionPlugin>()
    if (plugins.isEmpty()) return this
    val callbackContext = CallbackContext(context)
    return plugins.fold(this) { request, plugin ->
      plugin.withGlobalInstruction(callbackContext, request)
    }
  }

  /** Sends [request]'s history on [connection], traced as the data a live run sends at connect. */
  private suspend fun sendTracedHistory(connection: LiveConnection, request: LlmRequest) {
    // Safe inside `flow { }`: withSpan switches context, but nothing in this block emits.
    withSpan(
      SEND_DATA_SPAN,
      {
        this[TelemetryAttributes.GCP_VERTEX_AGENT_INVOCATION_ID] = context.invocationId
        this[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] = Uuid.random()
        this[TelemetryAttributes.GCP_VERTEX_AGENT_DATA] = capturedJson {
          request.contents.toLiveTracePayload()
        }
      },
    ) {
      connection.sendHistory(request.contents)
    }
    // Answers sent in a fresh session's history are no longer unwritten on this connection.
    val nodePath = nodePath() ?: return
    val inHistory = liveRun().historyAnswerIds
    if (inHistory.isNotEmpty()) liveRun().recordSentHistoryAnswerEvents(nodePath, inHistory)
  }

  /**
   * Once the connection has ended with a transfer still held, screens the speech it waits for;
   * unless a callback blocks it, records the transfer as the handover and stops this agent's
   * streams.
   *
   * @return whether a callback blocked the speech, so the session restarts without the transfer.
   */
  private suspend fun screenHeldTransfer(
    request: LlmRequest,
    queue: LiveRequestQueue,
    collector: FlowCollector<Event>,
  ): Boolean {
    // A background answer's handover, recorded first, wins over the held transfer.
    if (heldTransfer == null || pendingHandover.load() != null) return false
    val speech = unfinishedInput
    if (
      speech.isNotEmpty() &&
        emitAsFinishedInput(request, speech, LlmResponse(), queue, collector::emit)
    ) {
      val unused = emitBlockedTurn(collector)
      liveTools?.throwIfPaused()
      return true
    }
    releaseHeldTransfer()
    // Stopped before the handover, so this agent's streams reach no other agent.
    liveTools?.stopRunning()
    return false
  }

  /**
   * Applies the handover the model or a background call's answer asked for, even when a drop ended
   * the attempt before it: runs the transfer's target, or ends the step on a task_completed.
   *
   * @return whether there was a handover, which ends this agent's session.
   */
  private suspend fun applyHandover(
    collector: FlowCollector<Event>,
    connectionFailed: Boolean,
  ): Boolean {
    val handover = pendingHandover.exchange(null) ?: return false
    // Before emitting so a caller aborting below cannot leave the unwritten answer in the queue.
    if (!handover.written.isCompleted) {
      val toDiscard = if (connectionFailed) handover.answerCallIds else handover.backgroundCallIds
      liveRun().requestQueue.discardAnswersTo(toDiscard)
    }
    // A drop may have cut its emit short; the caller still sees it before the handover.
    if (!handover.delivered) collector.emit(handover.event)
    if (liveTools != null) {
      // Stopped first, so no answer lands between the drain and the stop; the handover's stays.
      liveTools.stopRunning(keepAnswersTo = handover.backgroundCallIds)
      // As at a run's end, the stopped streams' queued events are stored before their answers.
      for (event in liveTools.drainEvents()) collector.emit(event.withoutTransfer())
      // After the lost handover event, which may hold the pending answers these supersede.
      recordFinalAnswers(liveTools.stopAll())
    }
    // A stream that paused while the handover stopped it pauses the run before the target runs.
    liveTools?.throwIfPaused()
    val agentName = handover.transferTo
    if (agentName == null) {
      // Any other handover is a task_completed, which ends its run (in a sequence, the step).
      // Save the recordings so far, so the next step does not save this step's as its own.
      emitRecordingsNow(collector, "a completed step")
      return true
    }
    // Save the recordings so far, so the next agent does not save this agent's as its own.
    emitRecordingsNow(collector, "a transfer")
    val target =
      if (agentName == agent.name) agent
      else
        liveTransferTargets(agent).firstOrNull { it.name == agentName }
          ?: throw IllegalArgumentException(
            "Agent '${agent.name}' is not allowed to transfer to the requested agent."
          )
    collector.emitAll(target.runLive(context.forLiveChild(target)))
    return true
  }

  /**
   * Emits finished background tool answers and streaming tool messages still buffered in
   * [liveTools] when the server closed the connection cleanly, so a transfer or `task_completed`
   * among them still hands over. Since the run then ends, it also waits up to
   * [LiveRunConfig.toolFinishTimeout] for the running calls, whose answers can hand over too, and
   * stops them unless one does.
   */
  private suspend fun deliverToolEventsAtClose(
    queue: LiveRequestQueue,
    collector: FlowCollector<Event>,
  ) {
    val tools = liveTools ?: return
    if (pendingHandover.load() != null) return
    // Held until the wait ends, so a stream can't keep it going with new messages.
    val taken = mutableListOf<LiveStreamingTools.ToolEvent>()
    val take: suspend (LiveStreamingTools.ToolEvent) -> Boolean = { next ->
      // Once the caller hung up, no handover will run, so the wait keeps going without it.
      if (queue.isClosed) {
        collector.emit(next.event.withoutTransfer())
        true
      } else {
        // With no handover pending this takes every event, recording one that hands over.
        val unused = takesToolEvent(next.event)
        collector.emit(next.event)
        pendingHandover.load()?.recordDelivery(next.event)
        taken += next
        pendingHandover.load() == null
      }
    }
    val timeout = toolFinishTimeout()
    if (timeout > Duration.ZERO) {
      tools.awaitRunningCalls(timeout, take)
    } else {
      while (true) {
        val next = tools.pollEvent() ?: break
        if (!take(next)) break
      }
    }
    // Without a handover the run ends now, so no stream may go on, and no call is waited for twice.
    if (pendingHandover.load() == null) {
      tools.stopRunning()
      return
    }
    // Handled as in the turn, so the streams go on; the stops then drop any queued answer.
    for (event in taken) event.handled.complete(Unit)
  }

  /**
   * Pauses before a background handover the turn left unsettled, such as one recorded as the
   * reading ended, and drops its answer, since no connection is left to take it.
   */
  private suspend fun settleBackgroundHandover(queue: LiveRequestQueue) {
    val handover = pendingHandover.load()?.takeIf { it.inBackground && !it.settled } ?: return
    handover.settled = true
    // The close already waited for the running calls until this handover's answer came.
    turnCallIds.store(emptySet())
    stoppingCallsAround(handover) {
      pauseBeforeHandover(queue)
      // Dropped, since the next agent must not get it either.
      queue.discardAnswersTo(handover.backgroundCallIds)
    }
  }

  /** Saves the recordings so far, so an exhausted reconnect keeps them, then fails the run. */
  private suspend fun failAfterExhaustedReconnects(
    collector: FlowCollector<Event>,
    failure: Throwable?,
  ): Nothing {
    emitRecordingsNow(collector, "exhausted reconnects")
    // The exhausting failure surfaces as itself; only a clean close at the idle limit gets here.
    failure?.let { throw it }
    error("live session reconnected $MAX_RECONNECT_ATTEMPTS times without completing a turn")
  }

  /**
   * Logs the next reconnect's [attempt], or its [idleReconnect] number when the last connection
   * [opened] and that number is larger, or a [freshRestart] after a go-away, with [droppedBy]'s
   * close code or lost socket's error type, and waits before it. The larger count sets the wait, so
   * a refusal between idle reconnects does not shorten it.
   *
   * @return false when the caller hung up while waiting, so the run ends instead.
   */
  private suspend fun waitToReconnect(
    attempt: Int,
    idleReconnect: Int,
    opened: Boolean,
    freshRestart: Boolean,
    goAway: Boolean,
    droppedBy: Throwable?,
    queue: LiveRequestQueue,
  ): Boolean {
    if (freshRestart) {
      logger.info { "Restarting the live session fresh after a go-away with no handle to resume." }
    } else {
      // A drop names its close code, even when a failed open wrapped it, or its socket error.
      val closeCode =
        (droppedBy as? GenAiApiException ?: droppedBy?.cause as? GenAiApiException)?.code
      val socketLoss = droppedBy?.liveSocketLossCause()
      logger.info {
        // A refusal spent an attempt, so it reports that rather than repeat an idle number.
        val count =
          if (opened && idleReconnect > attempt) "idle reconnect $idleReconnect"
          else "attempt $attempt"
        "Reconnecting the live session ($count of $MAX_RECONNECT_ATTEMPTS)." +
          (closeCode?.let { " Close code $it." }
            ?: socketLoss?.let { " Socket lost (${it::class.simpleName})." }
            ?: "")
      }
    }
    // Waiting before every reconnect and restart keeps a go-away-only server from spinning.
    val wait = liveReconnectDelay(maxOf(attempt, idleReconnect), reconnectRandom)
    if (goAway) {
      // A go-away still drains queued input, so a closed queue does not cut the wait short.
      delay(wait)
      return true
    }
    return withTimeoutOrNull(wait) { queue.closed.await() } == null
  }

  /** Saves both sides' audio and the frames so far, for [reason], and emits the recordings. */
  private suspend fun emitRecordingsNow(collector: FlowCollector<Event>, reason: String) {
    saveRecordingsNow(reason).forEach { collector.emit(it) }
  }

  /** Saves the recordings so far, as [emitRecordingsNow] does, then fails with [failure] if any. */
  private suspend fun saveRecordingsAndRethrow(
    collector: FlowCollector<Event>,
    reason: String,
    failure: Throwable?,
  ) {
    emitRecordingsNow(collector, reason)
    failure?.let { throw it }
  }

  /**
   * Pumps the caller's queue into [connection] while reading turns back out of it, until the caller
   * closes the queue, the connection ends or retires, a handover starts, or a callback blocks the
   * model's output or spoken input. Records how it stopped in [result]; the flow completes only
   * once the sender has stopped. Collect the result once.
   */
  // Only the sender writes the connection; the session service must accept concurrent appends.
  @Suppress("UnsafeCoroutineCrossing")
  private fun collectLiveTurns(
    request: LlmRequest,
    connection: LiveConnection,
    queue: LiveRequestQueue,
    close: suspend () -> Boolean,
    result: LiveAttemptResult,
  ): Flow<Event> {
    // Completed when the receiver's latest event is taken, or early behind another event.
    val answerTaken = AtomicReference<CompletableDeferred<Unit>?>(null)
    // Set while the emitter hands the caller an event that is not the receiver's latest.
    val emittingOther = AtomicBoolean(false)
    return channelFlow {
        // Set before reader, sender, and tool coroutines start; cleared when the attempt ends.
        cascadeConnection = connection as? CascadeLiveConnection
        val deliver: suspend (Event) -> Unit = { event -> handOver(Delivery(event)) }
        val saves = RecordingSaves(this, deliver, liveRun(), nodePath())
        recordingSaves.store(saves)
        // With resumption on, a drain waits for the handle sent after the turn.
        val drain = GoAwayDrain(resuming = request.liveConnectConfig.sessionResumption != null)
        // A transport drop the sender saw, kept so it surfaces after the saves finish instead of
        // cancelling the scope and its in-flight saves; read once the sender has joined below.
        var sendDrop: Throwable? = null
        // Set once the receiver stops reading, before a drop's cut reply and saves.
        val readingEnded = AtomicBoolean(false)
        val receiver = async {
          try {
            receiveTurns(request, connection, queue, result, drain) { event ->
              val delivery = Delivery(event, keptWords = keptWordsAfter(event))
              answerTaken.store(delivery.taken)
              // Read while the caller holds another event, so a typed turn must not wait on it.
              if (emittingOther.load()) delivery.taken.complete(Unit)
              val cascade = cascadeConnection
              if (cascade == null) {
                send(delivery)
                // Only the emitter claims it, so the caller has these words once it is sent.
                delivery.keptWords?.let { deliveredSpoken = it }
                delivery.handled.await()
              } else {
                cascade.handOverRead(delivery::claim) { handOver(delivery) }
              }
            }
          } catch (e: Throwable) {
            readingEnded.store(true)
            if (e !is CancellationException) {
              // Background task_completed calls stop later, after its pause or in applyHandover.
              val pending = pendingHandover.load()
              if (pending != null && (pending.transferTo != null || !pending.inBackground)) {
                liveTools?.stopRunning(
                  keepAnswersTo = pending.backgroundCallIds,
                  keepUnfinished = true,
                )
              }
              // A drop still hands over, so a reply the handover waited for keeps its words.
              if (e.isRecoverableDrop(opening = false)) {
                emitCutReply(request, queue, result, drain, deliver)
                // So does the speech heard during a handover's pause.
                try {
                  emitSpeechInPause(request, queue, deliver)
                } catch (emitFailure: Throwable) {
                  if (emitFailure !is CancellationException && !saves.finish(saveWaitLeft())) {
                    storeTimedOut = true
                  }
                  throw emitFailure
                }
              }
              // A drop or error cancels this scope; finish running saves first.
              if (!saves.finish(saveWaitLeft())) storeTimedOut = true
              // Then the turn end whose wait a concurrently failing receive flow cut short,
              // unless a background handover already went out ahead of it.
              val turnEnd = pendingTurnEnd.exchange(null)
              if (turnEnd != null && pendingHandover.load()?.inBackground != true) {
                deliver(turnEnd)
              }
            }
            throw e
          } finally {
            readingEnded.store(true)
          }
        }
        suspend fun awaitAnswerBeforeStore(toStore: PendingSend) {
          // Only an input the session stores as a turn waits behind the answer.
          if (toStore.persisted || !storesTurn(toStore)) return
          try {
            // yield() lets the receiver record an answer that already arrived; best effort.
            yield()
            answerTaken.load()?.await()
          } catch (e: CancellationException) {
            // A stopped or failed attempt still stores the turn, unless the caller left an
            // answer untaken: that answer is not stored, and the turn must not go before it.
            val ended = !this@channelFlow.isActive || liveTools?.isPaused == true
            if (ended && answerTaken.load()?.isCompleted != false) {
              storeQuietly(toStore)
            }
            throw e
          }
        }
        // A reading that already ended finishes a drop's cut reply first; CascadeLive cuts its own.
        fun stopReading() {
          if (cascadeConnection != null || !readingEnded.load()) receiver.cancel()
        }
        /**
         * Runs [write]; on a [LiveWriteFailure] it records the error when the pending turn, or a
         * [storedTurn] still to be re-sent, was already stored, then waits for `receiver` to end,
         * and if it is still running after [CONNECTION_TEARDOWN_TIMEOUT] records the error anyway
         * and closes the connection. Returns false after a failed write, so the sender stops and
         * keeps the request to replay.
         */
        suspend fun writeOrStop(storedTurn: Boolean = false, write: suspend () -> Unit): Boolean {
          try {
            write()
            return true
          } catch (e: LiveWriteFailure) {
            // Nothing more is written here, so a handover waiting for its answer goes on now.
            val unused = result.writeFailed.complete(Unit)
            if (liveTools?.isPaused == true) return false
            // A turn the session already stored must reach the model, or the run fails with it.
            val stored = storedTurn || pendingRequest.load()?.storedTurn == true
            if (stored) result.writeFailure = e.cause
            if (withTimeoutOrNull(CONNECTION_TEARDOWN_TIMEOUT) { receiver.join() } == null) {
              result.writeFailure = e.cause
              result.outlivedWriteFailure = true
              if (!close()) receiver.cancel()
            }
            return false
          } catch (e: Throwable) {
            // A transport drop would otherwise cancel the scope and its saves. Keep it, stop the
            // receiver, and let the saves finish below; it is rethrown like a receive-side drop.
            if (e is CancellationException || !e.isLiveTransportDrop()) throw e
            val unused = result.writeFailed.complete(Unit)
            sendDrop = e
            stopReading()
            return false
          }
        }
        /** Writes [pending], storing its turn first, through [writeOrStop]. */
        suspend fun sendOrReplay(pending: PendingSend): Boolean = writeOrStop {
          writeRequest(request, connection, pending, deliver, ::awaitAnswerBeforeStore)
        }
        val sender = launch {
          // Input the resumed handle does not cover goes first, as written before, without a store.
          val replayed = unconsumed.replay { input, storedTurn ->
            writeOrStop(storedTurn) { sendingToConnection { connection.sendAgain(input) } }
          }
          if (!replayed) return@launch
          // Re-send what the dead attempt had taken off the queue but not yet written.
          pendingRequest.load()?.let { pending ->
            if (!sendOrReplay(pending)) return@launch
            liveTools?.onRequestWritten(pending.request)
          }
          pendingRequest.store(null)
          while (true) {
            // Left in the queue, so a restart, transfer or block after the drain still gets it.
            if (drain.isDraining || liveTools?.isPaused == true) return@launch
            val queued = liveRun().receiveQueued(agent.name) ?: break
            // Held until the write returns, so a cancellation in between re-sends it.
            val pending =
              PendingSend(
                queued.request,
                persisted = false,
                screened = null,
                ownAnswer = queued.ownAnswer,
                unstoredRest = queued.besideAnswers,
              )
            pendingRequest.store(pending)
            // Copied once, as taken off the queue; the replay above is not copied again.
            liveTools?.copyInput(queued.request)
            if (!sendOrReplay(pending)) return@launch
            liveTools?.onRequestWritten(queued.request)
            pendingRequest.store(null)
          }
          // receiveQueued returns null only once the caller has closed the queue.
          liveTools?.closeInput()
          result.closedByCaller = true
          val closedInTime = close()
          // A close that timed out or failed may never end the connection's receive, so stop
          // reading.
          if (!closedInTime) receiver.cancel()
        }
        // Streaming tools' messages join the turn's events in arrival order.
        val toolEvents =
          if (liveTools == null) {
            null
          } else {
            launch {
              while (true) {
                val next =
                  try {
                    liveTools.nextEvent()
                  } catch (_: NodeInterruptedException) {
                    // Closing lets a response being handled finish its tool calls first.
                    if (!close()) receiver.cancel()
                    break
                  }
                val delivery = Delivery(next)
                try {
                  send(delivery)
                  delivery.handled.await()
                } catch (e: CancellationException) {
                  // Unclaimed means the emitter never took it, sent or not, so it goes back.
                  if (delivery.claim()) liveTools.putBack(next)
                  throw e
                }
                // A background answer's handover ends the reading; the handover follows below.
                val handover = pendingHandover.load()
                if (handover?.event === next.event) {
                  if (handover.isDue) {
                    stopReading()
                  } else {
                    // A blocking call can keep the reader from reading either end; bound the wait.
                    val finished =
                      withTimeoutOrNull(
                        if (cascadeConnection == null) SPOKEN_REPLY_WAIT_TIMEOUT
                        else maxOf(SPEECH_WAIT_TIMEOUT, SPOKEN_REPLY_WAIT_TIMEOUT)
                      ) {
                        select {
                          receiver.onJoin {}
                          handover.replyEndQueued.onAwait {}
                        }
                        // With only the reply end left, a reader running calls is cut below.
                        if (!handover.speechEnd.isCompleted || !runningTurnCalls) receiver.join()
                        true
                      }
                    // Other connections' replies are cut at the bound; CascadeLive cuts its own.
                    if (runningTurnCalls) receiver.cancel()
                    else if (finished == null && cascadeConnection == null) stopReading()
                  }
                  break
                }
              }
            }
          }
        val unused = drain.sender.complete(sender)
        // Ends a drain at its deadline, shortly after the turn or at a hang-up, by closing.
        val deadline = launch {
          withTimeoutOrNull(drain.readFor.await()) {
            select {
              queue.closed.onAwait {}
              drain.turnEnded.onAwait { delay(DRAIN_GRACE) }
            }
          }
          // Closing ends the reading normally, once it has handled what was already read; a close
          // that timed out or failed may never end it, so the reading is stopped too.
          if (!close()) stopReading()
        }

        // Whether the connection ended, or a go-away retired it, so no write to it is worth a wait.
        val connectionEnded =
          try {
            receiver.await()
            result.end == LiveTurnsEnd.CLOSED || result.end == LiveTurnsEnd.GO_AWAY
          } catch (e: CancellationException) {
            // Only the sender, a drain, a background handover or a pause cancels it; else, rethrow.
            ensureActive()
            // A receiver stopped that way never saw whether a call followed, so the words go out.
            releaseHeldOutput(request, queue, deliver)
            false
          }
        // The reading stopped, so a reply a background handover cut keeps its words.
        emitCutReply(request, queue, result, drain, deliver)
        deadline.cancel()
        // A close before now may hold input (an empty one closes on connect); one after hangs up.
        val closedBefore = queue.isClosed
        // An ended or retired connection gets no more writes, so the caller's input stays queued.
        if (connectionEnded) sender.cancelAndJoin()
        // Like the model's own handover: wait for the answer's write, then pause.
        val handover = pendingHandover.load()
        if (handover?.inBackground == true) {
          handover.settled = true
          toolEvents?.join()
          stoppingCallsAround(handover) {
            // A drain or a tool's pause is closing this connection anyway, so skip the settle
            // pause.
            if (!drain.isDraining && liveTools?.isPaused != true) {
              val writing = launch { awaitHandoverAnswer(handover, queue, result.writeFailed) }
              // Like the receiver's cancel on the model path, the sender's end cuts the wait short.
              select {
                writing.onJoin {}
                sender.onJoin {}
              }
              writing.cancel()
              pauseBeforeHandover(queue)
              // With the sender gone, the answer could only reach the next agent.
              if (sender.isCompleted) queue.discardAnswersTo(handover.backgroundCallIds)
              // The sender may be gone, so it cannot record the hang-up itself.
              if (!closedBefore && queue.isClosed) result.closedByCaller = true
            }
          }
        }
        // Joined so the sender has stopped before the caller restarts or reconnects.
        sender.cancelAndJoin()
        toolEvents?.cancelAndJoin()
        // The speech heard during a handover's pause; with the sender stopped, no drop can cut it
        // and input the caller sends meanwhile stays queued for the next agent.
        try {
          emitSpeechInPause(request, queue, deliver)
        } catch (e: Throwable) {
          if (e !is CancellationException && !saves.finish(saveWaitLeft())) storeTimedOut = true
          throw e
        }
        var awaitedBlocked = false
        if (sendDrop == null && connection is CascadeLiveConnection) {
          // Join so any close it started finishes before the speech drain reads what was queued.
          deadline.join()
          try {
            // Store before any handover, restart, or pause so the next agent or session has it.
            for (speech in connection.drainFinishedSpeech(close)) {
              val blocked =
                if (speech.screenOnly) {
                  // The caller already has this speech's event, so it is only screened.
                  screenSpokenInput(request, speech.text, deliver)
                } else {
                  emitAsFinishedInput(request, speech.text, LlmResponse(), queue, deliver)
                }
              if (blocked && speech.awaited) awaitedBlocked = true
            }
          } catch (e: Throwable) {
            if (e !is CancellationException && !saves.finish(saveWaitLeft())) storeTimedOut = true
            throw e
          }
        }
        // As in handleTurnResponse, drop a callback's transfer that waited for this speech.
        if (awaitedBlocked && handover?.dropsOnBlock == true) {
          pendingHandover.store(null)
          result.end = LiveTurnsEnd.BLOCKED
        } else if (handover?.callsDeferred == true) {
          // Stops calls stoppingCallsAround left running for a transfer the speech drain kept.
          stoppingCallsAround(handover) {}
        }
        // Recordings still saving go out before a transfer, restart, reconnect or the run's end.
        if (!saves.finish(saveWaitLeft())) storeTimedOut = true
        recordingSaves.store(null)
        // A turn end whose save wait a cancelled read cut short goes out after its recordings,
        // unless a background handover already went out ahead of it.
        val turnEnd = pendingTurnEnd.exchange(null)
        if (turnEnd != null && pendingHandover.load()?.inBackground != true) deliver(turnEnd)
        // Surfaced after the saves, so a send-side drop fails or resumes as a receive-side one
        // does.
        sendDrop?.let { throw it }
      }
      .buffer(Channel.RENDEZVOUS)
      .transform { delivery ->
        // A producer that claimed it puts it back, so its tool waits for the later delivery.
        if (delivery.claim()) {
          val toolEvent = delivery.toolEvent
          if (toolEvent != null && !takesToolEvent(delivery.event)) {
            // Behind a handover, so its drain stores the event and no model hears the answer.
            liveTools?.putBack(toolEvent)
            // Held back for the handover, so a sequential call behind it need not wait.
            toolEvent.taken.complete(Unit)
            return@transform
          }
          val other = delivery.taken !== answerTaken.load()
          if (other) {
            emittingOther.store(true)
            // Re-read after setting the flag: an answer behind this event must not hold a turn.
            answerTaken.load()?.complete(Unit)
          }
          // Frees a waiting typed turn before the store, so a slow store does not hold it.
          val unused = delivery.taken.complete(Unit)
          // Taken now, so the caller has these words even if the reading stops before it is done.
          delivery.keptWords?.let { deliveredSpoken = it }
          try {
            emit(delivery.event)
          } finally {
            if (other) emittingOther.store(false)
          }
          // After the store, so a sequential call behind this answer sees its state changes.
          toolEvent?.taken?.complete(Unit)
          delivery.handled.complete(Unit)
        }
      }
      // Prevent a later attempt or tool delivery at close from reaching this connection.
      .onCompletion { cascadeConnection = null }
  }

  /**
   * Reads the model's turns off [connection] and emits their events, answering tool calls through
   * [queue], and records in [result] how the reading stopped. A go-away that leaves time starts the
   * [drain], which lets the model finish its turn first. The model's handover then waits in
   * [handOverHearingSpeech].
   */
  private suspend fun receiveTurns(
    request: LlmRequest,
    connection: LiveConnection,
    queue: LiveRequestQueue,
    result: LiveAttemptResult,
    drain: GoAwayDrain,
    emitEvent: suspend (Event) -> Unit,
  ) {
    spoken = ""
    deliveredSpoken = ""
    replying = false
    replyingInDrain = false
    awaitsCutOffWords = false
    unfinishedInput = ""
    storedInput = null
    heldOutput.clear()
    // Whether the model is partway through a turn; a go-away drains only then.
    var modelTurnOpen = false
    while (true) {
      var sawResponse = false
      var end: LiveTurnsEnd? = null
      connection
        .receive()
        // Upstream only, so an IO error from a callback is never taken for a lost socket.
        .catch { e ->
          throw if (e !is CancellationException && e.liveSocketLossCause() != null) {
            LiveSocketLost(e)
          } else {
            e
          }
        }
        .takeWhile { response ->
          if (liveTools?.isPaused == true) return@takeWhile false
          // An update without a handle means the session can't be resumed; the last handle stays.
          response.liveSessionResumptionUpdate?.let { update ->
            val handle = update.newHandle?.takeIf { it.isNotEmpty() }
            if (handle != null) resumptionHandle.store(handle)
            if (handle != null) unconsumed.onHandle(update.lastConsumedClientMessageIndex)
            result.unresumable = handle == null
          }
          // A go-away warns of a close; it is not an event.
          val goAway = response.goAway
          if (goAway != null) {
            // Cleared before the check, so a handover recorded meanwhile does not wait either.
            val wasReplying = replying
            replying = false
            // A handover already waiting goes now; restoring the flag keeps the words it heard.
            val waiting = pendingHandover.load()?.takeIf { wasReplying && it.waitsForReply }
            if (cascadeConnection == null && waiting != null) {
              replying = wasReplying
              waiting.replyEnd.complete(Unit)
              end = waiting.end
              return@takeWhile false
            }
            val drainFor = goAway.timeLeft?.minus(GO_AWAY_CLOSE_MARGIN)?.takeIf { it.isPositive() }
            // With no time to spare or no turn to finish, stop and let the loop reconnect.
            if (drainFor == null || !modelTurnOpen) {
              end = LiveTurnsEnd.GO_AWAY
              result.end = LiveTurnsEnd.GO_AWAY
              return@takeWhile false
            }
            // Set now, so a close or a drop before the turn ends still counts as the go-away.
            result.end = LiveTurnsEnd.GO_AWAY
            if (!drain.isDraining) replyingInDrain = wasReplying
            drain.start(drainFor)
            return@takeWhile true
          }
          sawResponse = true
          modelTurnOpen = response.leavesModelTurnOpen(modelTurnOpen)
          end = handleTurnResponse(request, response, queue, result, drain, emitEvent)
          end == null
        }
        // Words held for a call that never came are stored once the reading ends, drop or not; a
        // collection that ends at an in-progress turn's end is not the reading's end.
        .onCompletion { cause ->
          if (
            cause !is CancellationException &&
              (cause != null || end != null || !sawResponse || liveTools?.isPaused == true)
          ) {
            releaseHeldOutput(request, queue, emitEvent)
          }
        }
        .collect()
      end?.let {
        val handover = pendingHandover.load()?.takeIf { h -> !h.inBackground && h.end == it }
        if (handover != null) {
          handOverHearingSpeech(connection, queue, result, drain, handover)
        }
        result.end = it
        return
      }
      if (liveTools?.isPaused == true) return
      // An empty collection is the connection's end, per `LiveConnection.receive`.
      if (!sawResponse) {
        logger.info { "The live connection produced no further responses." }
        return
      }
    }
  }

  /**
   * Handles one [received] response that [receiveTurns] read: stores or screens the user's speech,
   * emits the response, and releases a held transfer when it is due.
   *
   * @return how the reading stops after [received], including at the end of a go-away's [drain], or
   *   null to read on.
   */
  private suspend fun handleTurnResponse(
    request: LlmRequest,
    received: LlmResponse,
    queue: LiveRequestQueue,
    result: LiveAttemptResult,
    drain: GoAwayDrain,
    emitEvent: suspend (Event) -> Unit,
  ): LiveTurnsEnd? {
    val pending = pendingHandover.load()
    val cascade = cascadeConnection
    val endsReply = cascade?.endsSpokenReply(received) == true
    if (endsReply) pending?.replyEnd?.complete(Unit)
    // A background answer's handover stops reading once the user's speech and the reply end.
    if (pending?.inBackground == true && pending.isDue) return pending.end
    if (cascade == null) {
      // Cut-off audio or grounding comes before the finished copy of the words, so the reply waits.
      val cutOff =
        replying &&
          received.interrupted &&
          received.turnComplete != true &&
          received.outputTranscription?.finished != true &&
          !received.isBareInterruption() &&
          spoken.isNotEmpty()
      replying =
        when {
          drain.isDraining -> false
          cutOff -> true
          awaitsCutOffWords && replying -> !received.endsCutOffReply()
          else -> received.continuesReply(replying)
        }
      awaitsCutOffWords = cutOff || (awaitsCutOffWords && replying)
    }
    // Read again, so a handover recorded while the reply went on also drops this response's calls.
    val waiting = if (cascade == null) pending ?: pendingHandover.load() else pending
    if (waiting !== pending && waiting?.inBackground == true && waiting.isDue) {
      // This response never reaches the caller, so it starts no reply to cut.
      replying = false
      return waiting.end
    }
    if (cascade == null && drain.isDraining) {
      replyingInDrain = received.continuesReply(replyingInDrain)
    }
    // CascadeLive: speech signals store nothing; a handover drops output once its reply ends.
    val response =
      when {
        cascade?.isSpeechSignal(received) == true || endsReply -> LlmResponse()
        // The reply a background handover lets finish keeps its words but runs no more tools.
        waiting != null && !waiting.replyEnd.isCompleted -> received.withoutFunctionCalls()
        cascade != null && pending != null -> received.withoutModelOutput()
        else -> received
      }
    val modelContent = response.content?.let { it.role != Role.USER } == true
    if (modelContent && modelTurnEnded.exchange(false)) turnCallIds.store(emptySet())
    val activityStart =
      response.voiceActivity?.voiceActivityType == VoiceActivityType.ACTIVITY_START
    if (response.endsModelTurn() || response.interrupted || activityStart)
      modelTurnEnded.store(true)
    if (response.turnComplete == true) {
      result.completedATurn = true
    }
    // Words held for the user's speech go out first, unless this is the call they wait for.
    if (!drain.isDraining && response.content?.hasFunctionCall() != true) {
      releaseHeldOutput(request, queue, emitEvent)
    }
    storedInput?.let { stored ->
      val rest = response.finishedInputAfter(stored) ?: return@let
      storedInput = null
      unfinishedInput = ""
      // The turn went on after the stored speech, so keep only what the user said after it.
      if (rest.isNotEmpty() && emitAsFinishedInput(request, rest, response, queue, emitEvent)) {
        return LiveTurnsEnd.BLOCKED
      }
      // The whole speech has now passed, so a transfer held for it goes.
      val handover = releaseHeldTransfer()
      if (handover != null) {
        emitEvent(handover.event)
        return LiveTurnsEnd.TRANSFER
      }
      return null
    }
    // Cut-off audio or grounding comes before GeminiLiveConnection's finished copy, so wait.
    if (response.turnComplete == true || response.isBareInterruption()) storedInput = null
    spoken = spokenSoFar(spoken, response)
    // CascadeLive partials are whole hypotheses that the model never reads; record their
    // speech before emitting so a handover recorded during emission waits for it.
    if (cascade == null) unfinishedInput = unfinishedInputSoFar(unfinishedInput, response)
    else cascade.onRead(received)
    val screensOutput = shouldScreenModelOutput(response, spoken)
    if (drain.isDraining) {
      if (response.content?.hasFunctionCall() == true) {
        return restartForDrainCall(request, response, queue, emitEvent)
      }
      // The model's text and transcript can both come before its call, so they wait for the end.
      if (response.isStoredModelOutput()) {
        heldOutput += response
        return null
      }
      if (response.endsModelTurn() || response.interrupted) {
        releaseHeldOutput(request, queue, emitEvent)
      }
    } else if (
      unfinishedInput.isNotEmpty() &&
        response.outputTranscription?.finished == true &&
        response.isStoredModelOutput()
    ) {
      // If a call follows, the speech goes before these words, so they wait for one response.
      heldOutput += response
      return null
    }
    // Store and screen the speech before any tool runs, and before the words held for it.
    if (unfinishedInput.isNotEmpty() && response.content?.hasFunctionCall() == true) {
      val speech = unfinishedInput
      unfinishedInput = ""
      // A blocked question runs no tool and keeps no reply; the turn ends and starts over.
      if (emitAsFinishedInput(request, speech, response, queue, emitEvent)) {
        heldOutput.clear()
        return LiveTurnsEnd.BLOCKED
      }
      storedInput = storedInput.orEmpty() + speech
    }
    if (!drain.isDraining) releaseHeldOutput(request, queue, emitEvent)
    // The speech is screened only once it is finished, so a transfer set meanwhile waits.
    val holdTransfer: ((String) -> Unit)? =
      if (cascade != null) ::recordTransferAfterSpeech.takeIf { cascade.speechPending }
      else if (unfinishedInput.isEmpty() && storedInput == null) null
      else { target -> heldTransfer = heldTransfer ?: target }
    val blocked =
      handleLiveResponse(
        request,
        response,
        spoken.takeIf { screensOutput },
        queue,
        emitEvent,
        holdTransfer,
      )
    // A cut-off frame resets the words before their finished copy, so a cut keeps the words sent.
    if (blocked) deliveredSpoken = "" else if (!awaitsCutOffWords) deliveredSpoken = spoken
    // With no before-model callback nothing can block the speech, so it goes out now.
    val unscreenable = heldTransfer != null && !screensUserInput()
    if (!blocked && unscreenable && unfinishedInput.isNotEmpty()) {
      val unused = emitAsFinishedInput(request, unfinishedInput, response, queue, emitEvent)
      unfinishedInput = ""
    }
    // End the speech only after emitting so a transfer set during handling still waits.
    val releasedHeldSpeech = cascade?.onHandled(received) == true
    // A held transfer goes only after the finished speech passed, or once the turn is over.
    val speechDone =
      unscreenable || response.turnComplete == true || response.inputTranscription?.finished == true
    if (!blocked && speechDone && pendingHandover.load() == null) {
      val released = releaseHeldTransfer()
      if (released != null) emitEvent(released.event)
    }
    // This response ended the reply, so a background handover may go now.
    if (cascade == null && !replying) pendingHandover.load()?.replyEnd?.complete(Unit)
    // A handover while the user is speaking waits for the speech, unless a block ends the turn.
    val handover = pendingHandover.load()?.takeIf { it.isDue || (blocked && !releasedHeldSpeech) }
    if (handover != null) {
      // Drop a callback transfer that waited for blocked speech; the turn starts over.
      if (blocked && handover.dropsOnBlock) {
        pendingHandover.store(null)
        return LiveTurnsEnd.BLOCKED
      }
      // The handover runs once the reading stops, in receiveTurns or in collectLiveTurns.
      return handover.end
    }
    // Released speech precedes the awaited speech; if blocked, a pending handover keeps waiting.
    val keepsWaiting = releasedHeldSpeech && pendingHandover.load() != null
    // A handover beats a blocked input in the same response: any answer is already queued.
    if (blocked && !keepsWaiting) return LiveTurnsEnd.BLOCKED
    return if (drain.isDraining && drain.isOverAfter(response)) LiveTurnsEnd.GO_AWAY else null
  }

  /**
   * Ends the drain at a tool call without running it, dropping the handle so the session restarts
   * fresh with the user's question last and the model answers it again. Without input transcription
   * a fresh history would lack the spoken turns, so it keeps the handle before the question; unless
   * a transparent session re-sends the question, the model waits for the user to ask again.
   * [runLiveSession] still drops that handle after an update without one when this session heard no
   * speech.
   *
   * @return [LiveTurnsEnd.BLOCKED] when a callback blocks the user's unfinished speech, else
   *   [LiveTurnsEnd.GO_AWAY].
   */
  private suspend fun restartForDrainCall(
    request: LlmRequest,
    response: LlmResponse,
    queue: LiveRequestQueue,
    emitEvent: suspend (Event) -> Unit,
  ): LiveTurnsEnd {
    // The model's words for this turn would follow the question in the history.
    heldOutput.clear()
    if (request.liveConnectConfig.inputAudioTranscription != null) resumptionHandle.store(null)
    val speech = unfinishedInput
    unfinishedInput = ""
    if (speech.isNotEmpty() && emitAsFinishedInput(request, speech, response, queue, emitEvent)) {
      return LiveTurnsEnd.BLOCKED
    }
    return LiveTurnsEnd.GO_AWAY
  }

  /**
   * Waits out the model's [handover] as [handOverConnection] does, still reading [connection],
   * since the model's speech can be transcribed after its call, into [speechInPause]. A transfer to
   * the agent itself, a callback's transfer with no call, and a CascadeLive connection only wait.
   * Records a hang-up that leaves the queue empty during the wait in [result].
   */
  // Only the hearing reads the connection and adds to `heard` until it is joined, so it is safe.
  @Suppress("UnsafeCoroutineCrossing")
  private suspend fun handOverHearingSpeech(
    connection: LiveConnection,
    queue: LiveRequestQueue,
    result: LiveAttemptResult,
    drain: GoAwayDrain,
    handover: PendingHandover,
  ) {
    stoppingCallsAround(handover) {
      // A drain or a tool's pause is closing this connection anyway, so skip the settle pause.
      if (drain.isDraining || liveTools?.isPaused == true) return@stoppingCallsAround
      // This agent's next connection must end on its own transfer's answer, not on its words. Only
      // a call has speech after it, so a callback's transfer keeps the turn's words as they are. A
      // CascadeLive connection drops the model's output after a handover, and its speech drain
      // needs the user's speech left unread.
      val hears =
        handover.transferTo != agent.name && handover.answer != null && cascadeConnection == null
      if (!hears) {
        handOverConnection(handover, queue, result.writeFailed)
      } else {
        val heard = mutableListOf<LlmResponse>()
        speechInPause.store(heard)
        coroutineScope {
          // Undispatched, so frames already buffered are heard even without a pause.
          val hearing =
            launch(start = CoroutineStart.UNDISPATCHED) { hearSpeech(connection, heard) }
          handOverConnection(handover, queue, result.writeFailed)
          hearing.cancelAndJoin()
        }
      }
      // A hang-up leaving the queue empty ends the run, even if the speech drain blocks it.
      if (handover.dropsOnBlock && queue.isDrainedAfterClose()) result.closedByCaller = true
    }
  }

  /**
   * Adds the output transcriptions of the rest of the model's turn on [connection] to [heard],
   * dropping its calls and audio, since the handover is decided. A transport drop or lost socket is
   * rethrown, so the attempt ends as a drop; any other failure only ends the listening.
   */
  private suspend fun hearSpeech(connection: LiveConnection, heard: MutableList<LlmResponse>) {
    try {
      connection.receive().collect { response ->
        response.outputTranscriptionOnly()?.let { heard += it }
      }
    } catch (e: Exception) {
      if (e is CancellationException || e.isLiveTransportDrop()) throw e
      if (e.liveSocketLossCause() != null) throw LiveSocketLost(e)
      logger.debug { "Stopped reading speech before a handover: ${e::class.simpleName}." }
    }
  }

  /**
   * Emits the model's speech heard during a handover's pause, if not yet emitted, screened as the
   * turn's output, then the turn's unfinished words as a finished transcription, since its
   * connection now closes.
   */
  private suspend fun emitSpeechInPause(
    request: LlmRequest,
    queue: LiveRequestQueue,
    emitEvent: suspend (Event) -> Unit,
  ) {
    val heard = speechInPause.exchange(null) ?: return
    for (response in heard) {
      spoken = spokenSoFar(spoken, response)
      val screened = spoken.takeIf { shouldScreenModelOutput(response, spoken) }
      if (handleLiveResponse(request, response, screened, queue, emitEvent)) return
    }
    if (spoken.isEmpty()) return
    val finished = (heard.lastOrNull() ?: LlmResponse()).asFinishedOutput(spoken)
    spoken = ""
    val unused = handleLiveResponse(request, finished, screenedOutput = null, queue, emitEvent)
  }

  /** Emits the model's words a drain held, in order and unscreened. */
  private suspend fun releaseHeldOutput(
    request: LlmRequest,
    queue: LiveRequestQueue,
    emitEvent: suspend (Event) -> Unit,
  ) {
    while (heldOutput.isNotEmpty()) {
      val held = heldOutput.removeAt(0)
      val unused = handleLiveResponse(request, held, null, queue, emitEvent)
      // The caller now has these finished words, so a cut reply does not repeat them.
      if (held.outputTranscription?.finished == true) deliveredSpoken = ""
    }
  }

  /**
   * Once the reading stopped before the end of the reply a background handover waited for, or cut
   * during a go-away's [drain], emits the words the caller got so far as finished, then an
   * interruption, as a barge-in does. Nothing is emitted when the caller hung up or a tool paused
   * the run, since no handover follows.
   */
  private suspend fun emitCutReply(
    request: LlmRequest,
    queue: LiveRequestQueue,
    result: LiveAttemptResult,
    drain: GoAwayDrain,
    emitEvent: suspend (Event) -> Unit,
  ) {
    // As in runLiveSession, a go-away still hands over with input queued before a close.
    val goAway = result.end == LiveTurnsEnd.GO_AWAY
    val handsOver =
      !result.closedByCaller && (goAway || !queue.isClosed) && liveTools?.isPaused != true
    val pending = pendingHandover.load()
    // A drain bounds the reply itself, so its handover goes at once and keeps the words sent.
    val cutsReply =
      if (drain.isDraining) replyingInDrain && pending?.inBackground == true
      else replying && pending?.waitsForReply == true
    val cut = cutsReply && handsOver && cascadeConnection == null
    // The cut-off frame already told the caller of the interruption.
    val interruptionSent = awaitsCutOffWords
    replying = false
    replyingInDrain = false
    awaitsCutOffWords = false
    if (!cut) return
    val words = deliveredSpoken
    spoken = ""
    deliveredSpoken = ""
    if (words.isNotEmpty()) {
      val finished = Transcription(text = words, finished = true)
      val unused =
        handleLiveResponse(
          request,
          LlmResponse(outputTranscription = finished),
          null,
          queue,
          emitEvent,
        )
    }
    if (interruptionSent) return
    val unused =
      handleLiveResponse(request, LlmResponse(interrupted = true), null, queue, emitEvent)
  }

  /** The words a cut reply keeps once the caller has [event], or null if it changes none. */
  private fun keptWordsAfter(event: Event): String? {
    val words = event.outputTranscription?.takeIf { event.partial || it.finished == true }
    return when {
      words == null || cascadeConnection != null -> null
      words.finished == true -> ""
      // A cut-off frame reset [spoken], so later chunks add to the words sent.
      awaitsCutOffWords -> deliveredSpoken + words.text.orEmpty()
      else -> spoken
    }
  }

  /**
   * Emits the user's [speech] as the finished transcription the connection has not sent yet.
   *
   * @return whether a callback blocked it.
   */
  private suspend fun emitAsFinishedInput(
    request: LlmRequest,
    speech: String,
    response: LlmResponse,
    queue: LiveRequestQueue,
    emitEvent: suspend (Event) -> Unit,
  ): Boolean =
    handleLiveResponse(
      request,
      response.asFinishedInput(speech),
      screenedOutput = null,
      queue,
      emitEvent,
    )

  /**
   * Records the held transfer, if any, as the handover, on an event of its own that the caller then
   * emits. Recorded first, so a drop mid-emit cannot lose it; runLiveSession emits it if lost.
   *
   * @return the recorded handover, or null when no transfer was held or a background answer's
   *   handover was recorded first.
   */
  @CanIgnoreReturnValue
  private fun releaseHeldTransfer(): PendingHandover? {
    val held = heldTransfer ?: return null
    heldTransfer = null
    val event = createModelResponseEvent().copy(actions = EventActions(transferToAgent = held))
    return PendingHandover(null, event, held).takeIf { recordHandover(it) }
  }

  /**
   * Records a callback transfer to [target] as a handover that waits for the user's speech to end.
   * The transfer event is emitted only at the handover, after the speech finishes.
   */
  private fun recordTransferAfterSpeech(target: String) {
    val event = createModelResponseEvent().copy(actions = EventActions(transferToAgent = target))
    val unused = recordHandover(PendingHandover(null, event, target, dropsOnBlock = true))
  }

  /**
   * Records [handover] if none is already pending, waiting for any unfinished user speech reported
   * by the connection and, for a background handover, for the reply the agent is speaking.
   */
  private fun recordHandover(handover: PendingHandover): Boolean {
    val cascade = cascadeConnection
    // Ready at once unless the user is speaking; the receiver may read it before the gate is set.
    if (cascade == null || !cascade.speechPending) handover.speechEnd.complete(Unit)
    // Only a background handover waits for a reply in progress, which CascadeLive detects itself.
    val awaitsReply = handover.inBackground && (cascade != null || replying)
    // Other connections end a reply on the connection itself; only CascadeLive queues an end.
    if (!awaitsReply || cascade == null) handover.replyEndQueued.complete(Unit)
    if (!awaitsReply) handover.replyEnd.complete(Unit)
    handover.waitsForReply = awaitsReply
    if (!pendingHandover.compareAndSet(null, handover)) return false
    cascade?.startHandover(handover.speechEnd, if (awaitsReply) handover.replyEndQueued else null)
    // A reply that ended meanwhile was read before this handover was recorded.
    if (cascade == null && !replying) handover.replyEnd.complete(Unit)
    return true
  }

  /** The user's unfinished speech in this turn, [unfinished], updated with [response]. */
  private fun unfinishedInputSoFar(unfinished: String, response: LlmResponse): String {
    val input = response.inputTranscription
    return when {
      // A cut-off reply keeps the speech, whose finished copy still follows it.
      input?.finished == true || response.turnComplete == true || response.isBareInterruption() ->
        ""
      input != null -> unfinished + input.text.orEmpty()
      else -> unfinished
    }
  }

  /** The turn's output transcription so far, [spoken], updated with [response]. */
  private fun spokenSoFar(spoken: String, response: LlmResponse): String {
    val turnSoFar = if (response.turnComplete == true || response.interrupted) "" else spoken
    val heard = response.outputTranscription ?: return turnSoFar
    return if (heard.finished == true) "" else turnSoFar + heard.text.orEmpty()
  }

  /**
   * Whether after-model callbacks should screen [response], given the turn's output so far,
   * [spoken]. Every plugin counts, since each adds an after-model callback.
   */
  private fun shouldScreenModelOutput(response: LlmResponse, spoken: String): Boolean =
    response.outputTranscription != null &&
      spoken.isNotEmpty() &&
      (context.pluginManager.afterModelCallbacks.isNotEmpty() ||
        agent.afterModelCallbacks.isNotEmpty())

  /**
   * Whether any before-model callback screens the user's speech, so it could block it. Every plugin
   * counts, since each adds a before-model callback.
   */
  private fun screensUserInput(): Boolean =
    context.pluginManager.beforeModelCallbacks.isNotEmpty() ||
      agent.beforeModelCallbacks.isNotEmpty()

  /**
   * Screens and emits one live [response], answering its tool calls through [queue].
   *
   * @param screenedOutput the turn's output so far for the after-model callbacks, or null to skip.
   * @param holdTransfer takes a callback's transfer instead of handing over, when set.
   * @return whether a callback blocked the model's output or the user's spoken input.
   */
  private suspend fun handleLiveResponse(
    request: LlmRequest,
    response: LlmResponse,
    screenedOutput: String?,
    queue: LiveRequestQueue,
    emitEvent: suspend (Event) -> Unit,
    holdTransfer: ((String) -> Unit)? = null,
  ): Boolean {
    val callbackContext = CallbackContext(context)
    if (screenedOutput != null) {
      val blockedOutput = screenModelOutput(response, screenedOutput, callbackContext)
      if (blockedOutput != null) {
        emitOrHoldBlockedTurn(blockedOutput, emitEvent)
        return true
      }
    }
    // Set once this response's turn end saved the turn's recordings ahead of its event.
    var savedBeforeTurnEnd = false
    emitLiveResponse(request, response, callbackContext) { emitted ->
      val target = emitted.actions.transferToAgent
      // Only a callback's transfer is held; a tool's already follows its screened speech.
      val event =
        if (target != null && holdTransfer != null && emitted.functionResponses().isEmpty()) {
          holdTransfer(target)
          emitted.withoutTransfer()
        } else {
          emitted
        }
      val transferTo = event.actions.transferToAgent
      val asksForHandover =
        transferTo != null ||
          (event.signalsTaskCompleted() &&
            // A held transfer wins: it goes once the speech passes, or neither does.
            heldTransfer == null &&
            // A tool-not-found answer to an unoffered task_completed call does not count.
            TASK_COMPLETED_TOOL_NAME in requireLiveToolMap())
      // A recorded transfer wins over a held one, so the held one never replaces it later.
      if (transferTo != null) heldTransfer = null
      // Kept before the emit, so a drop mid-emit cannot lose it; runLiveSession emits it if lost.
      val lost = asksForHandover && !recordModelHandover(event, transferTo)
      // A handover that lost is stored without its transfer, and its answer reaches no model.
      val kept = if (lost) event.withoutTransfer() else event
      // Before the emit, which a handoff can end the turn at.
      cacheModelAudio(kept)
      liveRun().markLiveModelMedia(nodePath(), kept)
      // Saved first, so a caller that stops reading at the turn's end still has its recordings.
      if (response.turnComplete == true && kept.turnComplete && !savedBeforeTurnEnd) {
        savedBeforeTurnEnd = true
        pendingTurnEnd.store(kept)
        flushRecordingsOnControlEvent(response, emitEvent, beforeTurnEnd = true)
        // Cleared before the emit, so a cancel during the hand-over cannot deliver it twice.
        pendingTurnEnd.store(null)
      }
      emitEvent(kept)
      // Once a background answer's handover won, nothing else reaches the model.
      if (!lost && pendingHandover.load()?.inBackground != true) sendToolResponse(queue, kept)
    }
    // A barge-in, or a turn end whose event a response processor dropped, saves after its events.
    if (!savedBeforeTurnEnd) flushRecordingsOnControlEvent(response, emitEvent)
    val heard = response.inputTranscription
    if (heard?.finished == true && !heard.text.isNullOrEmpty()) {
      // Screened after its own event is emitted, so the user's words still reach the caller.
      if (screenSpokenInput(request, heard.text, emitEvent)) return true
    }
    return false
  }

  /**
   * Runs the before-model callbacks on the user's spoken [speech] and emits their blocked reply, if
   * any.
   *
   * @return whether a callback blocked it.
   */
  private suspend fun screenSpokenInput(
    request: LlmRequest,
    speech: String,
    emitEvent: suspend (Event) -> Unit,
  ): Boolean {
    val screened = screenUserContent(request, Content(Role.USER, listOf(Part(text = speech))))
    if (screened !is CallbackChoice.Break) return false
    emitOrHoldBlockedTurn(screened.value, emitEvent)
    return true
  }

  /**
   * Records the handover the model's [event] asks for, a transfer to [transferTo] or else a
   * `task_completed`, unless an earlier handover is pending.
   *
   * @return whether [event]'s handover was recorded.
   */
  private fun recordModelHandover(event: Event, transferTo: String?): Boolean {
    // An answer to wait for only when there is one; a non-tool transfer has none.
    val answer = event.content?.takeIf { c -> c.parts.any { it.functionResponse != null } }
    return recordHandover(PendingHandover(answer, event, transferTo))
  }

  /**
   * Whether a tool's [event] goes to the caller now: no handover is pending, or [event] is a
   * background answer whose transfer or `task_completed` comes first and so becomes the handover.
   */
  private fun takesToolEvent(event: Event): Boolean {
    val target = event.actions.transferToAgent
    if (target == null && !event.signalsTaskCompleted()) return pendingHandover.load() == null
    val handover = PendingHandover(event.content, event, target, inBackground = true)
    return recordHandover(handover)
  }

  /**
   * Emits [blocked], the turn a callback put in place of blocked output or speech, unless the run
   * records: then it is held for [emitBlockedTurn], so it follows the turn's recordings.
   */
  private suspend fun emitOrHoldBlockedTurn(blocked: Event, emitEvent: suspend (Event) -> Unit) {
    // The block ends any reply, so a cut during this emit keeps none of its words.
    replying = false
    replyingInDrain = false
    deliveredSpoken = ""
    if (audioCache == null) emitEvent(blocked) else pendingBlockedTurns.mutate { it + blocked }
  }

  /**
   * Emits the turns callbacks blocked, if any are held, after saving the turn's recordings, and
   * returns whether any was emitted.
   */
  private suspend fun emitBlockedTurn(collector: FlowCollector<Event>): Boolean {
    val blocked = pendingBlockedTurns.exchange(emptyList())
    if (blocked.isEmpty()) return false
    emitRecordingsNow(collector, "a blocked turn")
    for (turn in blocked) collector.emit(turn)
    return true
  }

  /**
   * The turn that replaces this one's live session after a callback blocked the model's output or
   * spoken input, as ADK Python's restart does, or after a go-away with no handle.
   *
   * It runs with the resumption handle cleared and reads the same queue, which redelivers a request
   * whose receive was cancelled. An unstored request or a tracked background answer the sender had
   * not finished writing goes first; [runLiveSession] drops a background answer the fresh history
   * already holds. It also starts with a fresh reconnect budget.
   */
  private fun restartedTurn(): LlmAgentTurn {
    val restartContext = context.copy(runConfig = context.runConfig?.forNewLiveSession())
    val next =
      LlmAgentTurn(
        agent,
        restartContext,
        requestProcessors,
        responseProcessors,
        liveTools,
        reconnectRandom,
      )
    val pending = pendingRequest.load()
    val mixed = (pending?.request?.input as? ContentInput)?.mixesAnswers == true
    val replayUnstoredMixed = pending != null && mixed && !pending.storedTurn
    if (
      pending != null &&
        (!pending.persisted ||
          replayUnstoredMixed ||
          pending.unstoredRest ||
          liveTools?.isQueuedAnswer(pending.request) == true)
    ) {
      next.pendingRequest.store(pending)
    } else {
      // A stored tool answer goes to the next connection in history, so record it as sent now.
      recordPendingCallerAnswer(storedOnly = true)
      // History has the stored answers, so the other parts sent beside them replay as a turn.
      if (pending != null && mixed) pending.withoutAnswers()?.let(next.pendingRequest::store)
    }
    // The restart stays in this round, which still cannot finish once it delegated.
    next.delegated.store(delegated.load())
    return next
  }

  /**
   * Records a caller's pending tool answer whose write was cut off when this turn stopped without
   * replaying it. With [storedOnly], records only an answer stored for the next session's history.
   */
  private fun recordPendingCallerAnswer(storedOnly: Boolean = false) {
    val pending = pendingRequest.load() ?: return
    if (pending.ownAnswer || !(if (storedOnly) pending.storedTurn else pending.persisted)) return
    val input = pending.request.input
    if (input is ContentInput) {
      val content = if (input.answersCallsOnly) input.content else pending.screened ?: return
      recordSentAnswers(content, byCaller = true)
    }
  }

  /**
   * Gives the model's turn time to finish before a transfer or `task_completed` hands the
   * connection over: waits for [handover]'s answer to be written to this connection, then pauses.
   */
  private suspend fun handOverConnection(
    handover: PendingHandover,
    queue: LiveRequestQueue,
    writeFailed: Deferred<Unit>,
  ) {
    awaitHandoverAnswer(handover, queue, writeFailed)
    pauseBeforeHandover(queue)
  }

  /**
   * Waits up to [TRANSFER_ANSWER_TIMEOUT] for the sender to write [handover]'s answer, if it has
   * one. Stops early once the caller hangs up or a write fails ([writeFailed]), after which the
   * sender writes nothing more.
   */
  // The queue is only ever awaited here, never written, so the cross-coroutine read is safe.
  @Suppress("UnsafeCoroutineCrossing")
  private suspend fun awaitHandoverAnswer(
    handover: PendingHandover,
    queue: LiveRequestQueue,
    writeFailed: Deferred<Unit>,
  ) {
    if (handover.answer == null) return
    val settled =
      withTimeoutOrNull(TRANSFER_ANSWER_TIMEOUT) {
        select {
          handover.written.onAwait { true }
          writeFailed.onAwait { false }
          queue.closed.onAwait { true }
        }
      }
    when (settled) {
      null -> logger.warn { "The tool answer was not sent before the handover." }
      false ->
        logger.warn { "The tool answer was not sent before the handover after a write failure." }
      true -> Unit
    }
  }

  /**
   * Pauses for [LiveRunConfig.handoverDelay] (100 milliseconds by default) before handing over, so
   * the model's turn and, at a `task_completed`, the running calls can finish. A hang-up ends it
   * early, since nothing follows one.
   */
  // The queue is only ever awaited here, never written, so the cross-coroutine read is safe.
  @Suppress("UnsafeCoroutineCrossing")
  private suspend fun pauseBeforeHandover(queue: LiveRequestQueue) {
    val pause = context.runConfig?.live?.handoverDelay ?: LiveRunConfig.DEFAULT_HANDOVER_DELAY
    withTimeoutOrNull(pause) { queue.closed.await() }
  }

  /**
   * Waits up to [LiveRunConfig.toolFinishTimeout] for the background calls of [handover]'s turn,
   * then runs [settle], the pause before it, and stops this agent's calls: before it for a
   * transfer, so no answer reaches the next agent, and after it for a `task_completed`, so the
   * calls that finish meanwhile keep their answers. The handover's own answer stays queued. If the
   * speech drain may still drop the transfer, only [settle] runs; a second invocation stops its
   * calls.
   */
  private suspend inline fun stoppingCallsAround(handover: PendingHandover, settle: () -> Unit) {
    // The speech drain may still drop this transfer, so the calls keep running until it decides.
    val unscreened = cascadeConnection?.awaitsUnscreenedSpeech == true
    if (handover.dropsOnBlock && !handover.callsDeferred && unscreened) {
      handover.callsDeferred = true
      return settle()
    }
    // As if they ran in the turn, so their work and state changes come before the handover.
    liveTools?.awaitCalls(turnCallIds.load(), toolFinishTimeout())
    val keep = handover.backgroundCallIds
    if (handover.transferTo != null) {
      liveTools?.stopRunning(keepAnswersTo = keep, keepUnfinished = true)
    }
    settle()
    if (handover.transferTo == null) {
      liveTools?.stopRunning(keepAnswersTo = keep, keepUnfinished = true)
    }
  }

  /**
   * Closes [connection], logging rather than throwing a failure, which would replace an exception
   * already unwinding the run.
   *
   * Runs under [NonCancellable] so a cancelled run still frees the connection, bounded by
   * [CONNECTION_TEARDOWN_TIMEOUT].
   *
   * @return false when the close timed out or failed, so it may not have ended the connection's
   *   receive.
   */
  private suspend fun closeQuietly(connection: LiveConnection): Boolean =
    withContext(NonCancellable) {
      val closed =
        withTimeoutOrNull(CONNECTION_TEARDOWN_TIMEOUT) {
          try {
            connection.closeSession()
            true
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            logger.warn(e) { "Closing the live connection failed." }
            false
          }
        }
      if (closed == null) {
        logger.warn { "Closing the live connection timed out after $CONNECTION_TEARDOWN_TIMEOUT." }
      }
      closed == true
    }

  /**
   * Records what the caller said, so the session holds both halves of a live conversation and a
   * later or resumed run sees what it is replying to.
   *
   * Partial content is skipped as superseded; other parts sent beside a function response are not
   * stored either, and function responses are skipped except as [turnPartsToStore] says. Realtime
   * audio is not stored here; `saveLiveBlob` records it through the audio cache.
   */
  private suspend fun persistUserTurn(pending: PendingSend): Boolean {
    val parts = turnPartsToStore(pending)
    if (parts.isEmpty()) return false
    val liveRun = liveRun()
    if (!liveRun.storesEvents) return false
    val content = pending.screened ?: (pending.request.input as ContentInput).content
    // A tool answer is sent without a role but stored as the user's, as a turn-based answer is.
    val stored = Content(role = content.role ?: Role.USER, parts = parts)
    liveRun.append(userEvent(pending.request.stateDelta, stored))
    return true
  }

  private fun storesTurn(pending: PendingSend): Boolean = turnPartsToStore(pending).isNotEmpty()

  /**
   * The parts of [pending] to record as a user turn in the session: every part of a whole typed
   * turn, or the caller's answers to long-running calls this turn's workflow node waits on, which a
   * resume or retry reads as answered. Empty when [pending] adds no turn to the session.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun turnPartsToStore(pending: PendingSend): List<Part> {
    val input = pending.request.input as? ContentInput ?: return emptyList()
    if (input.partial || pending.unstoredRest) return emptyList()
    if (!input.hasFunctionResponse) return input.content.parts
    if (pending.ownAnswer) return emptyList()
    val content =
      if (input.answersCallsOnly) input.content else pending.screened ?: return emptyList()
    val node = context.frameworkData.nodeContext ?: return emptyList()
    val waits = node.requireNodeState().interruptIds
    return content.parts.filter { it.functionResponse?.id in waits }
  }

  /**
   * A user event in the [nodeIsolationScope], so a live task node keeps the user's turns to itself.
   */
  private fun userEvent(stateDelta: Map<String, Any>, content: Content? = null): Event =
    Event(
      invocationId = context.invocationId,
      author = Role.USER,
      content = content,
      actions = EventActions(stateDelta = stateDelta.toMutableMap()),
      isolationScope = nodeIsolationScope(),
    )

  /** The path of the workflow node this turn runs in, whose node runner stores what it emits. */
  @OptIn(FrameworkInternalApi::class)
  private fun nodePath(): String? = context.frameworkData.nodeContext?.nodePath

  /**
   * The isolation scope of the workflow node this turn runs in, for the events it writes straight
   * to the session, as the node runner scopes its other events; null outside a node.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun nodeIsolationScope(): String? {
    val frameworkData = context.frameworkData
    return frameworkData.isolationScope.takeIf { frameworkData.nodeContext != null }
  }

  /**
   * Records the final [answers] once the run ended or handed over: a streaming call's when its
   * pending or repeat answer reached the session, so a later run's history shows the stream ended,
   * and a stopped background call's unless its own answer did. Outside a workflow node it writes
   * straight to the session because the connection is closing and a failed or abandoned run has no
   * collector; a node, which may still hold the first answers, records only its streams' after
   * those, or straight to the session if its round fails. A failed append is logged rather than
   * thrown, so it does not replace an exception unwinding the run.
   */
  private suspend fun recordFinalAnswers(answers: LiveStreamingTools.FinalAnswers) {
    if (answers.streams.isEmpty() && answers.background.isEmpty()) return
    val nodePath = nodePath()
    if (nodePath != null) {
      // A node may still hold a background call's answer, so it records no stopped one yet.
      if (answers.streams.isNotEmpty()) {
        liveRun().deferFinalAnswers(nodePath, answers.streams.map(::finalAnswerRecord))
      }
      return
    }
    val answered = answeredCallIds(context.session.events)
    val isAnswered = { answer: Content -> answer.parts.any { it.functionResponse?.id in answered } }
    val owed = answers.streams.filter(isAnswered) + answers.background.filterNot(isAnswered)
    if (owed.isEmpty()) return
    withContext(NonCancellable) {
      try {
        for (answer in owed) liveRun().append(finalAnswerRecord(answer))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logger.warn { "Recording ${owed.size} final answers failed (${e::class.simpleName})." }
      }
    }
  }

  /** The event that records a stopped call's final [answer]. */
  private fun finalAnswerRecord(answer: Content): Event =
    createModelResponseEvent()
      .copy(
        content = answer,
        // As the runner adds the run's metadata to each event it stores.
        customMetadata =
          context.runConfig?.customMetadata.orEmpty() + (OUT_OF_TURN_ANSWER_KEY to true),
      )

  /** Records the request's state change on an event of its own. */
  private suspend fun persistStateDeltaOnly(liveRequest: LiveRequest) {
    val delta = liveRequest.stateDelta
    if (delta.isEmpty()) return
    liveRun().append(userEvent(delta))
  }

  /** Saves a continuing callback's state and artifact writes on an event of their own. */
  private suspend fun saveCallbackWrites(callbackContext: CallbackContext) {
    val actions = callbackContext.eventActions
    if (actions.stateDelta.isEmpty() && actions.artifactDelta.isEmpty()) return
    liveRun().append(createModelResponseEvent().copy(actions = actions.snapshot()))
  }

  /**
   * Records [pending] in the session, as the user's turn or else as its state change alone, and
   * caches its audio or frame. Marks it persisted, so a replay after a drop redoes none of it.
   */
  private suspend fun storeRequest(pending: PendingSend) {
    val liveRequest = pending.request
    val input = liveRequest.input
    if (input is RealtimeInput.Audio) audioCache?.cacheInput(input.blob)
    if (input is RealtimeInput.Video) audioCache?.cacheVideoInput(input.blob)
    val storedTurn = persistUserTurn(pending)
    // A state delta reaches the session even when nothing was said to carry it.
    if (!storedTurn) persistStateDeltaOnly(liveRequest)
    pendingRequest.store(pendingRequest.load()?.copy(persisted = true, storedTurn = storedTurn))
  }

  /**
   * Runs [storeRequest] for a run that is stopping, logging rather than throwing a failure, which
   * would replace the cancellation unwinding the run.
   */
  private suspend fun storeQuietly(pending: PendingSend) {
    withContext(NonCancellable) {
      try {
        storeRequest(pending)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logger.warn { "Storing a typed turn as the run stopped failed (${e::class.simpleName})." }
      }
    }
  }

  /**
   * Writes one queued request to the connection: records it, screens it with the before-model
   * callbacks unless it is made only of function responses (mixed content is screened before it is
   * recorded), then sends it.
   *
   * A blocked input is not sent; the callback's response is emitted as a completed turn instead.
   * [pending] carries what a replay after a drop already did, so neither step runs twice, and a
   * replay sends the content the callbacks returned.
   */
  private suspend fun writeRequest(
    request: LlmRequest,
    connection: LiveConnection,
    pending: PendingSend,
    emitEvent: suspend (Event) -> Unit,
    beforeStore: suspend (PendingSend) -> Unit,
  ) {
    val input = pending.request.input
    val screenBeforeStore = input is ContentInput && input.mixesAnswers

    // Skipped on a replay, so a re-sent request does not record the same user turn twice.
    // Mixed content screens first so a stripped or blocked answer stays out of the session.
    if (!pending.persisted && !screenBeforeStore) {
      beforeStore(pending)
      storeRequest(pending)
    }
    // A sender cancelled mid-append stops here, so the request replays on the next connection.
    currentCoroutineContext().ensureActive()
    when (input) {
      is RealtimeInput -> {
        if (input is RealtimeInput.ActivityStart || input is RealtimeInput.AudioStreamEnd) {
          modelTurnEnded.store(true)
          nodePath()?.let(liveRun()::recordTurnBoundary)
        }
        // Before the write, since the server may hear part of a write that fails.
        if (input is RealtimeInput.Audio) sentAudio = true
        sendingAndKeeping(connection, input) { connection.sendRealtime(input) }
      }
      is ContentInput -> {
        val sent = input.contentWithRole()
        val toSend =
          when {
            input.answersCallsOnly -> sent
            pending.screened != null -> pending.screened
            else ->
              when (val screened = screenUserContent(request, sent)) {
                // A callback that rewrites the request rewrites what the model receives.
                is CallbackChoice.Continue -> {
                  checkSendable(screened.value, input.partial)
                  // Kept before the write, so a replay after a drop is not screened again.
                  pendingRequest.store(pendingRequest.load()?.copy(screened = screened.value))
                  // A sender cancelled mid-screen stops here, so a replay sends, not re-screens.
                  currentCoroutineContext().ensureActive()
                  screened.value
                }
                is CallbackChoice.Break -> {
                  if (!pending.persisted && screenBeforeStore) {
                    persistStateDeltaOnly(pending.request)
                  }
                  // Dropped before the event, so a reconnect neither re-sends nor re-screens it.
                  pendingRequest.store(null)
                  // Kept so a drop mid-emit cannot lose it; runLiveSession re-emits it after.
                  pendingBlockedReply.store(screened.value)
                  emitEvent(screened.value)
                  return
                }
              }
          }
        if (!pending.persisted && screenBeforeStore) {
          // The callbacks above ran before this wait, so they may miss a model reply in flight.
          val toStore = pendingRequest.load() ?: pending.copy(screened = toSend)
          beforeStore(toStore)
          storeRequest(toStore)
          currentCoroutineContext().ensureActive()
        }
        val contentInput = ContentInput(toSend, input.partial)
        // Text left open before its answers joins the model's reply instead of ending its turn.
        val answersLast = connection.sendsAnswersLast(contentInput)
        if (!input.partial && toSend.parts.any { it.functionResponse == null } && !answersLast) {
          modelTurnEnded.store(true)
          nodePath()?.let(liveRun()::recordTurnBoundary)
        }
        // The connection closes on handover, so a reply to this answer would be discarded.
        val handover =
          pendingHandover.load()?.takeIf { input.answersCallsOnly && it.answer == sent }
        sendingAndKeeping(connection, contentInput) {
          if (handover != null && connection is CascadeLiveConnection) {
            connection.recordHandoverAnswer(toSend)
          } else {
            connection.sendContent(toSend, input.partial)
          }
        }
        // Only once written, so a write replayed after a drop does not count as answered early. A
        // reply that overtakes this record can still reach the round first, as speech before it.
        recordSentAnswers(toSend, byCaller = !pending.ownAnswer)
        if (handover != null) {
          val unused = handover.written.complete(Unit)
        }
      }
      null -> {}
    }
  }

  /**
   * Records the calls [answers] answered for this turn's workflow node, whose round sees no event
   * for them. If [byCaller], the node also stops waiting on those calls; the agent's own answers
   * leave it waiting.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun recordSentAnswers(answers: Content, byCaller: Boolean) {
    val node = context.frameworkData.nodeContext ?: return
    val ids = answers.parts.mapNotNullTo(mutableSetOf()) { it.functionResponse?.id }
    if (ids.isEmpty()) return
    liveRun().recordSentAnswers(node.nodePath, ids)
    if (byCaller) node.requireNodeState().removeInterruptIds(ids)
  }

  /**
   * Runs a connection [write], letting a cancellation or a transport drop pass through unchanged
   * and wrapping any other failure as a [LiveWriteFailure], which the sender can resume from.
   *
   * The SDK's send throws a plain channel or IO error on a dead socket, not the drop the receive
   * side reports; wrapping keeps that from failing the run before the receiver can resume it.
   */
  private suspend inline fun sendingToConnection(write: () -> Unit) {
    try {
      write()
    } catch (e: Exception) {
      if (e is CancellationException || e.isLiveTransportDrop()) throw e
      throw LiveWriteFailure(e)
    }
  }

  /**
   * Runs a connection [write] of [input] like [sendingToConnection], keeping [input] until a
   * resumption handle covers it.
   */
  private suspend inline fun sendingAndKeeping(
    connection: LiveConnection,
    input: LiveInput,
    write: () -> Unit,
  ) {
    val counter = connection as? SentMessageCount
    val sentBefore = counter?.sentMessages
    sendingToConnection(write)
    // A connection that drops the input, such as media the model refuses, sent no message.
    if (counter != null && counter.sentMessages == sentBefore) return
    val stored = pendingRequest.load()?.storedTurn == true
    // Kept per message, so a handle covering only the first re-sends the second.
    val messages = input.messages(connection.sendsAnswersLast(input))
    for (message in messages) {
      // Of mixed content, the session stores only the function responses.
      val storedPart = messages.size == 1 || (message as? ContentInput)?.answersCallsOnly == true
      unconsumed.keep(message, storedTurn = stored && storedPart)
    }
  }

  /** Fails with a message naming the before-model callback when its rewrite can't be sent. */
  private fun checkSendable(rewrite: Content, partial: Boolean) {
    try {
      val unused = ContentInput(rewrite, partial)
    } catch (e: IllegalArgumentException) {
      throw IllegalArgumentException(
        "A before-model callback rewrote a live input: ${e.message}",
        e,
      )
    }
  }

  /**
   * Answers a tool call by queuing its response like the caller's input, as ADK Python does.
   *
   * A live model may hold the turn open until the answer arrives. Once the caller has closed the
   * queue the answer is dropped, as it is in ADK Python.
   */
  private suspend fun sendToolResponse(queue: LiveRequestQueue, event: Event) {
    val content = event.content ?: return
    if (content.parts.none { it.functionResponse != null }) return
    // Once a stream paused the node, the closing connection needs no answer and starts no stream.
    if (liveTools?.isPaused == true) {
      liveTools.onAnswersQueued(content)
      return
    }
    queue.sendOwnAnswer(content)
    liveTools?.onAnswersQueued(content)
  }

  /**
   * Records the model's audio, so a completed turn can be written out as one artifact.
   *
   * Reading the emitted event rather than the raw response records what the response processors
   * produced, which is what the caller heard and what ADK Python records.
   */
  private suspend fun cacheModelAudio(event: Event) {
    val cache = audioCache ?: return
    event.content?.parts?.forEach { part -> part.inlineData?.let { cache.cacheOutput(it) } }
  }

  /**
   * Saves every cache now, outside any connection, for a blocked turn, a close by either side, a
   * transfer, a completed step, a drop with no handle or an exhausted reconnect. It waits at most
   * [AudioCacheManager.SAVE_TIMEOUT], and skips the save when the store already timed out at this
   * connection's end, so a stuck store holds the run for one timeout, not two, and costs the
   * recording rather than the run; [where] names the moment in the log.
   */
  private suspend fun saveRecordingsNow(where: String): List<Event> {
    val cache = audioCache ?: return emptyList()
    // Taken first, so the audio and frames leave the caches even when they are not saved.
    val taken = cache.take()
    if (taken.isEmpty) return emptyList()
    if (storeTimedOut) {
      logger.error { "Dropped live recordings at $where: the artifact store already timed out." }
      return emptyList()
    }
    return cache.writeWithin(taken, where)
  }

  /**
   * Writes the recorded audio and frames out when a turn ends, emitting one event per recording;
   * the control event's own audio is already recorded, and an interruption flushes only the model's
   * audio, since the caller is mid-sentence. [beforeTurnEnd] waits up to
   * [AudioCacheManager.SAVE_TIMEOUT] for them to save, then emits them, so a caller that stops
   * reading at the turn's end still has them, and skips waiting while an earlier turn end's save on
   * this connection is still past that bound. Otherwise they follow from the background, so a slow
   * artifact save cannot delay a barge-in.
   */
  private suspend fun flushRecordingsOnControlEvent(
    response: LlmResponse,
    emitEvent: suspend (Event) -> Unit,
    beforeTurnEnd: Boolean = false,
  ) {
    val cache = audioCache ?: return
    val turnEnded =
      when {
        response.interrupted -> false
        response.turnComplete == true -> true
        else -> return
      }
    // Taken now, so the turn ends here.
    val taken =
      cache.take(flushUserAudio = turnEnded, flushModelAudio = true, flushUserVisual = turnEnded)
    if (taken.isEmpty) return
    val saves = recordingSaves.load()
    if (saves == null || !saves.isActive) {
      cache.write(taken, emitEvent)
      return
    }
    // Started behind any earlier save, so the recordings still go out in turn order.
    val handle = saves.start(cache, taken)
    // A store still hung on an earlier save is not waited for again; these follow the event.
    if (!beforeTurnEnd || storeHung()) return
    val timeout = AudioCacheManager.SAVE_TIMEOUT
    if (!saves.awaitBeforeTurnEnd(handle, timeout)) {
      hungTurnEndSave = handle.saveDone
      logger.error { "Live recordings still saving after $timeout follow their turn's end." }
    }
  }

  /** Whether an earlier turn end's save on this connection is still running past its bound. */
  private fun storeHung(): Boolean = hungTurnEndSave?.isActive == true

  /** How long a connection's end still waits for its saves: nothing while the store is hung. */
  private fun saveWaitLeft(): Duration =
    if (storeHung()) Duration.ZERO else AudioCacheManager.SAVE_TIMEOUT

  /**
   * Saves recordings off the receive loop and delivers each once saved, in turn order. Barge-in
   * saves run in the background, whereas [awaitBeforeTurnEnd] pauses the receive loop for up to its
   * bound while a turn end's save finishes and then joins its delivery, delaying further reads on
   * this connection until it completes or times out. [finish] waits up to the time it is given (or
   * what remains of an interrupted turn-end wait), then leaves a still-running save to finish
   * detached: its artifact still lands in the store, but its event is dropped, so nothing is
   * delivered after the run moved on. A store that ignores cancellation can leave such detached
   * saves running across reconnects until it returns; a cancellable one is cancelled when this
   * connection's scope ends, unless a workflow node's round ended it: the saves it cut off then go
   * to [LiveRun.strandSaves] for that round to finish.
   */
  private class RecordingSaves(
    private val scope: CoroutineScope,
    private val deliver: suspend (Event) -> Unit,
    private val liveRun: LiveRun,
    private val nodePath: String?,
  ) {
    /**
     * One started save: [saveDone] completes once writing ends; [delivery] once events are sent.
     */
    class SaveHandle(val saveDone: Job, val delivery: Job)

    // Saves run here, detached from [scope], so a store that ignores cancellation cannot hold the
    // run open past [finish]; the dispatcher is [scope]'s, the job an independent supervisor.
    private val saveScope = CoroutineScope(scope.coroutineContext + SupervisorJob())
    // The started saves, children of [scope] so [finish] can bound them; read once [finish]
    // stopped.
    private val handles = mutableListOf<SaveHandle>()
    // Set once a delivery cut off by a workflow node's round left its save to that round.
    private val stranded = AtomicBoolean(false)
    // Completed by [finish] when it gives up waiting, so a delivery job stops waiting for a save
    // still running and emits only what that save has already stored.
    private val cutOff = CompletableDeferred<Unit>()
    // Remaining budget of an in-flight turn-end wait, so a drop mid-wait does not wait a full
    // timeout again in [finish].
    @Volatile private var turnEndBudget: Job? = null

    init {
      // Cancel the detached saves whenever this connection's scope ends, including the abnormal
      // exits that skip [finish] (a caller cancel, a collector or sender failure), so no save
      // outlives the run; a cancellable store then stops and frees its taken recordings.
      // Saves left to a workflow node's round instead stay running; that round cancels them.
      scope.coroutineContext.job.invokeOnCompletion { if (!stranded.load()) saveScope.cancel() }
    }

    /** Saves [taken]; the returned handle tracks save completion and event delivery separately. */
    // The caches lock, writes go to the artifact service, and taken recordings never change. Each
    // save publishes an immutable snapshot as it stores each recording, so a delivery cut short
    // still sees what was saved before the cut-off without racing the save.
    @Suppress("UnsafeCoroutineCrossing")
    fun start(cache: AudioCacheManager, taken: AudioCacheManager.TakenBlobs): SaveHandle {
      val previous = handles.lastOrNull()
      val saved = AtomicReference(emptyList<Event>())
      val savedDone = CompletableDeferred<Unit>()
      // Detached, so a stuck save never blocks the run.
      val write = cache.launchSave(saveScope, taken, saved)
      // Undispatched, so the finally below runs even if the scope ends before the job is started.
      val delivery =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
          var delivered = false
          try {
            try {
              // Wait for the save, unless [finish] cuts the wait short first.
              select {
                write.onJoin {}
                cutOff.onAwait {}
              }
              // Earlier saves must finish saving before this turn end counts as saved.
              previous?.saveDone?.join()
            } finally {
              savedDone.complete(Unit)
            }
            // A later turn's save can finish first; its recordings still wait for this one.
            previous?.delivery?.join()
            // All of it on a normal finish, what was stored so far on a cut-off.
            for (recording in saved.load()) deliver(recording)
            delivered = true
          } finally {
            // A workflow node's round ends its turn by cancelling it, so a delivery cut off there
            // leaves its save to that round, before this scope ends and the round reads it.
            if (!delivered && nodePath != null) {
              stranded.store(true)
              liveRun.strandSaves(
                nodePath,
                listOf(StrandedSave(write, saved) { saveScope.cancel() }),
              )
            }
          }
        }
      val handle = SaveHandle(savedDone, delivery)
      handles += handle
      return handle
    }

    /**
     * Waits up to [timeout] for [handle]'s save (and earlier saves) to finish, then joins its
     * delivery so caller backpressure never lets a turn end overtake already-saved recordings.
     *
     * @return whether the saves finished within [timeout].
     */
    suspend fun awaitBeforeTurnEnd(handle: SaveHandle, timeout: Duration): Boolean {
      val budget = scope.launch { delay(timeout) }
      turnEndBudget = budget
      val finished = select {
        handle.saveDone.onJoin { true }
        budget.onJoin { false }
      }
      // Only reached when not cancelled; a drop leaves [turnEndBudget] running for [finish].
      turnEndBudget = null
      budget.cancel()
      if (!finished) return false
      handle.delivery.join()
      return true
    }

    /** Whether recordings can still be started here; false once this connection's scope ended. */
    val isActive: Boolean
      get() = scope.isActive

    /**
     * Waits up to [wait] (or the remaining budget of a cut-short turn-end wait) for the saves to
     * finish and deliver in turn order. On timeout it stops waiting and returns false: each
     * delivery then emits only what its save had already stored, and a save that ignores
     * cancellation is left to finish detached, its later recordings dropped, so it cannot hold the
     * run open.
     */
    // running is a freshly created, unmutated snapshot of active delivery jobs.
    @Suppress("UnsafeCoroutineCrossing")
    suspend fun finish(wait: Duration): Boolean {
      val budget = turnEndBudget
      var cancelled = false
      try {
        val running = handles.map { it.delivery }.filter { it.isActive }
        if (running.isEmpty()) {
          saveScope.cancel()
          return true
        }
        val completed =
          if (budget != null && wait.isPositive()) {
            val waiter = scope.launch { running.joinAll() }
            try {
              select {
                waiter.onJoin { true }
                budget.onJoin { false }
              }
            } finally {
              waiter.cancel()
            }
          } else {
            withTimeoutOrNull(wait) { running.joinAll() } != null
          }
        if (completed) {
          saveScope.cancel()
          return true
        }
        val after = if (wait.isPositive()) " after $wait" else ""
        logger.error { "Cut off ${running.size} live recording save(s) still running$after." }
        // Release the delivery jobs to emit what was stored so far; they are bounded now, so join
        // them, then stop any lingering save (best effort; a non-cancellable one finishes
        // detached).
        cutOff.complete(Unit)
        running.joinAll()
        saveScope.cancel()
        return false
      } catch (e: CancellationException) {
        // Leave [turnEndBudget] intact if a concurrent drop cancels this wait so a follow-up
        // [finish] reuses the remaining budget; a cancelled [scope] cancels [budget] itself.
        cancelled = true
        throw e
      } finally {
        if (!cancelled) {
          turnEndBudget = null
          budget?.cancel()
        }
      }
    }
  }

  /**
   * Runs one live response through the response processors and tool calls, as ADK Python's live
   * postprocessing does; the model callbacks run only where [receiveTurns] calls them.
   */
  private suspend fun emitLiveResponse(
    request: LlmRequest,
    response: LlmResponse,
    callbackContext: CallbackContext,
    emitEvent: suspend (Event) -> Unit,
  ) {
    val baseEvent =
      createModelResponseEvent()
        .copy(author = liveAuthorFor(response))
        .withActionsFrom(callbackContext)
    // Live runs record no call_llm span.
    processModelResponse(
      request,
      response,
      baseEvent,
      span = NoOpSpan,
      toolsDict = requireLiveToolMap(),
      emitEvent = emitEvent,
    )
  }

  /**
   * Runs the before-model callbacks over [request] carrying only [content], as ADK Python screens
   * each live user input; a continuing callback's state and artifact writes go straight to the
   * session on an event of their own, as ADK Python adds no event to the stream for them.
   *
   * @return the completed turn to emit when a callback returns [CallbackChoice.Break], else the
   *   content to continue with: the returned request's content when it holds exactly one, else
   *   [content].
   */
  private suspend fun screenUserContent(
    request: LlmRequest,
    content: Content,
  ): CallbackChoice<Content, Event> {
    val screened = request.copy(contents = listOf(content))
    val callbackContext = CallbackContext(context)
    val result =
      runBeforeModelCallbacksPipeline(
        callbacks = context.pluginManager.beforeModelCallbacks + agent.beforeModelCallbacks,
        context = callbackContext,
        request = screened,
      )
    return when (result) {
      is CallbackChoice.Continue -> {
        saveCallbackWrites(callbackContext)
        val contents = result.value.contents
        if (contents.size != 1) {
          logger.warn {
            "Before-model callbacks returned ${contents.size} contents for a live input; keeping " +
              "the original. Return a response to block it."
          }
        }
        CallbackChoice.Continue(contents.singleOrNull() ?: content)
      }
      is CallbackChoice.Break ->
        CallbackChoice.Break(blockedTurnEvent(result.value, callbackContext))
    }
  }

  /**
   * Runs the after-model callbacks over [response] carrying the turn's output transcription so far,
   * [spoken], as ADK Python does. A continuing callback's state and artifact writes are saved on an
   * event of their own, since the partial chunk that carries them is never saved.
   *
   * @return the completed turn to emit when a callback returns a different response, else null.
   */
  private suspend fun screenModelOutput(
    response: LlmResponse,
    spoken: String,
    callbackContext: CallbackContext,
  ): Event? {
    val screened =
      response.copy(outputTranscription = Transcription(text = spoken, finished = false))
    val processed =
      runAfterModelCallbacksPipeline(
        callbacks = context.pluginManager.afterModelCallbacks + agent.afterModelCallbacks,
        context = callbackContext,
        response = screened,
      )
    // A Kotlin callback cannot return "nothing", so passing means returning an equal response.
    if (processed == screened) {
      if (response.partial) saveCallbackWrites(callbackContext)
      return null
    }
    // The accumulated transcription is ours: drop it unless the callback replaced it.
    val transcription = processed.outputTranscription.takeIf { it != screened.outputTranscription }
    return blockedTurnEvent(processed.copy(outputTranscription = transcription), callbackContext)
  }

  /**
   * The completed model turn that stands in for input or output a callback blocked; it is final
   * even when the callback copied a partial chunk, so the caller stores it.
   */
  private fun blockedTurnEvent(response: LlmResponse, callbackContext: CallbackContext): Event =
    createModelResponseEvent()
      .withActionsFrom(callbackContext)
      .finalizeModelResponseEvent(
        response.copy(partial = false, turnComplete = true),
        requireLiveToolMap(),
      )

  /** Runs [block], setting [passOnFailed] when a failure escapes it. */
  private inline fun passOn(block: () -> Unit) {
    try {
      block()
    } catch (e: Throwable) {
      passOnFailed = true
      throw e
    }
  }

  private fun invokeAndProcessModel(prepared: RequestOrResponse.Request): Flow<Event> =
    tracedFlow<Event>(
      "call_llm",
      isOwnFailure = { !passOnFailed },
      builder = {
        this[TelemetryAttributes.GEN_AI_SYSTEM] = TelemetryAttributes.SYSTEM_GCP_VERTEX_AGENT
        this[TelemetryAttributes.GEN_AI_REQUEST_MODEL] = agent.model.name
        this[TelemetryAttributes.GCP_VERTEX_AGENT_INVOCATION_ID] = context.invocationId
        context.session.key.id?.let { this[TelemetryAttributes.GCP_VERTEX_AGENT_SESSION_ID] = it }
        // Safe defaults, refined once the request/response are known. Always present because the
        // ADK Dev UI JSON.parses these on call_llm spans (including early-return paths).
        this[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST] = EMPTY_JSON
        this[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE] = EMPTY_JSON
      },
    ) { span, spanContext ->
      val request = prepared.request
      passOnFailed = false
      // One context for this step's before/after-model and on-model-error callbacks; their
      // accumulated actions reach the emitted event via withActionsFrom.
      var modelResponseEvent = createModelResponseEvent()
      val callbackContext = CallbackContext(context)

      // 1. Run before model callbacks.
      // Plugin callbacks first - they can short-circuit by returning a response.
      val allBeforeModelCallbacks =
        context.pluginManager.beforeModelCallbacks + agent.beforeModelCallbacks
      val currentRequest =
        when (
          val result =
            withCoroutineSpanCurrent(spanContext) {
              runBeforeModelCallbacksPipeline(
                callbacks = allBeforeModelCallbacks,
                context = callbackContext,
                request = request,
              )
            }
        ) {
          is CallbackChoice.Continue -> result.value
          is CallbackChoice.Break -> {
            val toolsDict = prepared.toolsFor()
            modelResponseEvent = modelResponseEvent.withActionsFrom(callbackContext)
            passOn {
              processModelResponse(request, result.value, modelResponseEvent, span, toolsDict) {
                emit(it)
              }
            }
            return@tracedFlow
          }
        }

      span.recordCallLlmRequest(currentRequest)

      // Enforce RunConfig.maxLlmCalls. After before-model callbacks so a short-circuiting callback
      // doesn't consume the budget (parity with Python ADK base_llm_flow); throwing aborts the run.
      context.incrementLlmCallsCount()

      // Present even if the call emits nothing: trace consumers drop call_llm spans without it.
      span[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] = modelResponseEvent.id
      // Tracks the last response seen so response-derived span attributes (usage, finish reasons,
      // serialized response) reflect the final value, matching Python's single `trace_call_llm`.
      var lastResponse: LlmResponse? = null

      val toolsDict = prepared.toolsFor(currentRequest)
      val responses =
        invokeModel(currentRequest, callbackContext, span, spanContext, modelResponseEvent.id)
      responses.collect { response ->
        // 2. Run after model callbacks
        val allAfterModelCallbacks =
          context.pluginManager.afterModelCallbacks + agent.afterModelCallbacks
        val currentResponse =
          withCoroutineSpanCurrent(spanContext) {
            runAfterModelCallbacksPipeline(
              callbacks = allAfterModelCallbacks,
              context = callbackContext,
              response = response,
            )
          }
        lastResponse = currentResponse

        modelResponseEvent = modelResponseEvent.withActionsFrom(callbackContext)
        passOn {
          processModelResponse(
            currentRequest,
            currentResponse,
            modelResponseEvent,
            span,
            toolsDict,
          ) {
            modelResponseEvent =
              modelResponseEvent.copy(
                // A streamed reply keeps one id until its complete event, as in ADK Python.
                id = if (it.partial) modelResponseEvent.id else Uuid.random(),
                timestamp = Clock.System.now().toEpochMilliseconds(),
              )
            emit(it)
          }
        }
      }

      // Response-derived span attributes (parity with Python `trace_call_llm`).
      lastResponse?.let { span.recordCallLlmResponse(it) }
    }

  /**
   * Streams the model's responses to [request]. Only the model's own failures go to the
   * onModelError callbacks, which may replace a failure with a response, as Python's
   * `run_and_handle_error` does. The model client's stream runs in a `generate_content` span under
   * [span], the `call_llm` span with context [spanContext]; [eventId] is the id of the event the
   * response will be emitted on.
   */
  private fun invokeModel(
    request: LlmRequest,
    callbackContext: CallbackContext,
    span: Span,
    spanContext: TelemetryContextElement,
    eventId: String,
  ): Flow<LlmResponse> {
    val isStreaming = context.runConfig?.streamingMode == StreamingMode.SSE
    // Inside the flow so a model throwing before returning its stream still reaches onModelError.
    return flow { emitAll(agent.model.generateContent(request, stream = isStreaming)) }
      .traceGenerateContent(span, agent.model, request, agent.name, context, eventId)
      .onEach { span.addEvent("chunk_received") }
      .catch { e ->
        // Recover only Exceptions, as Python does; rethrow cancellation, which is one in Kotlin.
        if (e !is Exception || e is CancellationException) throw e
        val allOnModelErrorCallbacks =
          context.pluginManager.onModelErrorCallbacks + agent.onModelErrorCallbacks
        when (
          val result =
            withCoroutineSpanCurrent(spanContext) {
              runOnModelErrorCallbacksPipeline(
                callbacks = allOnModelErrorCallbacks,
                context = callbackContext,
                request = request,
                error = e,
              )
            }
        ) {
          is CallbackChoice.Continue -> throw e
          // As in Python, only `generate_content` records a recovered failure.
          is CallbackChoice.Break -> emit(result.value)
        }
      }
  }

  /** Records request-derived `call_llm` span attributes (parity with Python `trace_call_llm`). */
  private fun Span.recordCallLlmRequest(request: LlmRequest) {
    request.config.topP?.let { this[TelemetryAttributes.GEN_AI_REQUEST_TOP_P] = it.toDecimal() }
    request.config.maxOutputTokens?.let {
      this[TelemetryAttributes.GEN_AI_REQUEST_MAX_TOKENS] = it.toLong()
    }
    request.config.thinkingConfig?.thinkingBudget?.let {
      this[TelemetryAttributes.GEN_AI_USAGE_REASONING_TOKENS_LIMIT] = it.toLong()
    }
    // OTel wants the exact string sent to the provider, which is the enum name (e.g. "HIGH").
    request.config.thinkingConfig?.thinkingLevel?.let {
      this[TelemetryAttributes.GEN_AI_REQUEST_REASONING_LEVEL] = it.name
    }
    this[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST] = capturedJson {
      request.toTracePayload()
    }
  }

  /** Records response-derived `call_llm` span attributes (parity with Python `trace_call_llm`). */
  private fun Span.recordCallLlmResponse(response: LlmResponse) {
    response.usageMetadata?.let { recordTokenUsage(it) }
    response.finishReason?.let {
      this[TelemetryAttributes.GEN_AI_RESPONSE_FINISH_REASONS] = listOf(it.name.lowercase())
    }
    this[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE] = capturedJson {
      response.toTracePayload()
    }
  }

  /**
   * Who a live response is from: the user for an input transcription or user-role content, or this
   * agent otherwise. A live model reports what it heard as well as what it said.
   */
  private fun liveAuthorFor(response: LlmResponse): String =
    if (response.inputTranscription != null || response.content?.role == Role.USER) Role.USER
    else agent.name

  private fun createModelResponseEvent() =
    Event(
      id = Uuid.random(),
      invocationId = context.invocationId,
      author = agent.name,
      branch = context.branch,
      isolationScope = nodeIsolationScope(),
    )

  /**
   * Returns this event carrying the actions [callbackContext] accumulated, so a model callback's
   * writes reach the session. Python and Java ADK instead alias the event's actions into the
   * context; Kotlin cannot, because [CallbackContext.updateState] replaces the actions object
   * rather than mutating it. The whole object moves, so control-flow signals cross too, not just
   * the deltas.
   *
   * The base event holds the live [EventActions][com.google.adk.kt.events.EventActions] that
   * in-step writers such as `CallbackContext.saveArtifact` and
   * [EventActions.removeStateByKey][com.google.adk.kt.events.EventActions.removeStateByKey] mutate
   * in place. `finalizeModelResponseEvent` snapshots those actions onto each emitted event (via
   * `EventActions.snapshot`), so a later write -- e.g. `LlmAgent.maybeSaveOutputToState` on the
   * final event -- no longer leaks back into an already-emitted partial. This matches ADK Python
   * 1.x's per-event snapshot; Python 2.x and Java share one mutable instance across the step.
   */
  private fun Event.withActionsFrom(callbackContext: CallbackContext): Event =
    if (actions === callbackContext.eventActions) this
    else copy(actions = callbackContext.eventActions)

  private suspend fun processModelResponse(
    request: LlmRequest,
    response: LlmResponse,
    baseEvent: Event,
    span: Span,
    toolsDict: Map<String, BaseTool>,
    emitEvent: suspend (Event) -> Unit,
  ) {
    val callbackContext = CallbackContext(context)
    var responseEvent = baseEvent
    val processedResponse =
      responseProcessors.fold(response) { res, processor ->
        processor.process(callbackContext, request, res) { event ->
          emitEvent(event)
          // baseEvent predates the model call; restamp past this event while keeping its id.
          responseEvent = responseEvent.copy(timestamp = Clock.System.now().toEpochMilliseconds())
        }
      }

    if (processedResponse.isEmpty()) return

    val finalizedEvent = responseEvent.finalizeModelResponseEvent(processedResponse, toolsDict)
    // Last write wins, so a trace lookup by the last saved event's id finds this span.
    span[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] = finalizedEvent.id
    emitEvent(finalizedEvent)

    // Skip partial function call events - they should not trigger execution since partial events
    // are not saved to session. Only execute function calls in the non-partial events.
    val hasActions = finalizedEvent.functionCalls().isNotEmpty()
    if (hasActions && !finalizedEvent.partial) {
      // HITL resumption happens via the wire-format path handled by RequestConfirmationProcessor;
      // there is no longer an in-memory toolConfirmations injection point on InvocationContext.
      handleActions(finalizedEvent, toolsDict).collect { emitEvent(it) }
    }
  }

  /**
   * Finalizes the model response event by populating content, usage metadata, and long-running tool
   * IDs.
   *
   * This method takes a base event and updates it with the final response from the model. It also
   * checks for function calls and determines if any of them are long-running tools, updating the
   * event with these IDs.
   */
  private fun Event.finalizeModelResponseEvent(
    response: LlmResponse,
    toolsDict: Map<String, BaseTool>,
  ): Event {
    val finalModelResponseEvent =
      copy(
          // Snapshot so a later in-step write can't mutate an already-emitted partial.
          actions = actions.snapshot(),
          content = response.content,
          usageMetadata = response.usageMetadata,
          finishReason = response.finishReason,
          errorMessage = response.errorMessage,
          partial = response.partial,
          interrupted = response.interrupted,
          cacheMetadata = response.cacheMetadata,
          modelVersion = response.modelVersion,
          avgLogProbs = response.avgLogprobs,
          groundingMetadata = response.groundingMetadata,
          citationMetadata = response.citationMetadata,
          errorCode = response.errorCode,
          customMetadata = response.customMetadata,
          turnComplete = response.turnComplete ?: false,
          turnCompleteReason = response.turnCompleteReason,
          interactionStatus = response.interactionStatus,
          inputTranscription = response.inputTranscription,
          outputTranscription = response.outputTranscription,
          liveSessionId = response.liveSessionId,
          liveSessionResumptionUpdate = response.liveSessionResumptionUpdate,
          voiceActivity = response.voiceActivity,
        )
        .populateClientFunctionCallId()

    val functionCalls = finalModelResponseEvent.functionCalls()
    val longRunningIds =
      if (functionCalls.isNotEmpty()) {
        functionCalls.getLongRunningFunctionIds(toolsDict)
      } else {
        emptySet()
      }

    return finalModelResponseEvent.copy(longRunningToolIds = longRunningIds)
  }

  /**
   * Whether this response carries nothing worth emitting as an event.
   *
   * An error code or grounding metadata alone still counts, as in ADK Python and Java. A live
   * signal or usage metadata alone counts only on a live run, as in ADK Python, whose turn-based
   * check keeps neither; a go-away has no [Event] field, so it never counts.
   */
  private fun LlmResponse.isEmpty(): Boolean {
    return content == null &&
      errorMessage == null &&
      errorCode.isNullOrEmpty() &&
      finishReason == null &&
      !interrupted &&
      groundingMetadata == null &&
      (context.liveRequestQueue == null ||
        (turnComplete != true &&
          inputTranscription == null &&
          outputTranscription == null &&
          liveSessionResumptionUpdate == null &&
          voiceActivity == null &&
          usageMetadata == null))
  }

  private fun handleActions(actionEvent: Event, tools: Map<String, BaseTool>): Flow<Event> = flow {
    // Execute function calls and code blocks identified in the model response.
    val functionResponseEvent = handleFunctionCalls(actionEvent, tools) { emit(it) }

    // A tool's transfer runs the target here, unless a node loop follows it.
    if (!agent.runsInNodeLoop(context)) {
      functionResponseEvent?.actions?.transferToAgent?.let { agentName ->
        // Live runs hand over to the target in `runLiveSession`, so they skip this path.
        if (context.liveRequestQueue != null) return@let
        require(agentName != agent.name) { "Agent '${agent.name}' cannot transfer to itself." }
        // Declared targets only, so the model cannot reach any other agent in the tree.
        val targetAgent =
          requireNotNull(findTransferTargets(agent).firstOrNull { it.name == agentName }) {
            if (agent.rootAgent.findAgent(agentName) == null) {
              "Agent '${agent.name}' requested a transfer to an agent that is not in the agent " +
                "tree."
            } else {
              "Agent '${agent.name}' is not allowed to transfer to the requested agent."
            }
          }
        // The invocation doesn't end, so this agent can answer after the target returns.
        emitAll(targetAgent.runAsync(context))
      }
    }
  }

  private suspend fun handleFunctionCalls(
    actionEvent: Event,
    tools: Map<String, BaseTool>,
    emitEvent: suspend (Event) -> Unit,
  ): Event? {
    val calls = actionEvent.functionCalls()
    // Only a node runs a delegation; elsewhere the task can still finish.
    if (
      liveTools != null &&
        agent.runsInNodeLoop(context) &&
        calls.any { tools[it.name] is TaskAgentTool }
    ) {
      delegated.store(true)
    }
    // Ordinary calls beside a handover or a finish answer in their turn.
    val hasHandover = calls.any { it.name in tools && it.name in TURN_STEERING_TOOL_NAMES }
    fun runsInTurn(call: FunctionCall) =
      liveTools == null || !runsInBackground(tools[call.name], hasHandover)
    // A stop of a tool this response also calls runs where that tool's calls run. In the turn, it
    // runs alone between them, so it stops the ones before it and none after it.
    fun targetCallOf(stop: FunctionCall): FunctionCall? {
      if (stop.name !in tools) return null
      val target = stopTarget(stop) ?: return null
      return calls.firstOrNull { it !== stop && it.name == target }
    }
    val stopsInTurn =
      if (liveTools == null) emptySet()
      else calls.filterTo(mutableSetOf()) { targetCallOf(it)?.let(::runsInTurn) == true }
    fun inBackground(call: FunctionCall) = !runsInTurn(targetCallOf(call) ?: call)
    val (background, functionCalls) = calls.partition { inBackground(it) }
    // Background calls after the first stream or in-turn stop wait for the turn's answers, so they
    // keep the model's order.
    val deferFrom =
      calls.indexOfFirst { streams(tools[it.name]) || it in stopsInTurn }.takeIf { it >= 0 }
        ?: calls.size
    val launchNow = calls.take(deferFrom).count { inBackground(it) }
    val liveSessionId = actionEvent.liveSessionId
    val sequential = context.runConfig?.toolExecutionMode == ToolExecutionMode.SEQUENTIAL
    launchInBackground(background.take(launchNow), calls, tools, liveSessionId, sequential)
    try {
      val functionResponseEvent =
        functionCalls
          .takeIf { it.isNotEmpty() }
          ?.let { calls ->
            // A live run runs tools through its streaming tools, so a returned Flow streams.
            val runner: ToolRunner = if (liveTools == null) DEFAULT_TOOL_RUNNER else liveTools::run
            // A background handover may cancel the reader while it awaits or runs these calls.
            runningTurnCalls = true
            try {
              // A blocking call kept in the turn still runs after the earlier sequential calls. An
              // in-turn stop waits for no queued call: its targets run in this turn, and any of
              // them that is ordinary waits here already.
              if (
                sequential &&
                  calls.any { it !in stopsInTurn && runsInBackground(tools[it.name], false) }
              ) {
                liveTools?.awaitLastSequential(toolFinishTimeout())
                if (liveTools?.isPaused == true) return null
              }
              // A failed live call gets an error answer, so it cannot end the conversation.
              context.handleFunctionCallsWith(
                calls,
                tools,
                toolRunner = runner,
                onCallFailed = if (liveTools == null) null else liveTools::onCallFailed,
                runsAlone = { it in stopsInTurn },
              )
            } finally {
              runningTurnCalls = false
            }
          }
          // A live answer names the session its call came from, as in ADK Python.
          ?.copy(liveSessionId = liveSessionId)
          // Rejected here, so the open connection hears what the stored event says.
          ?.let { if (delegated.load()) it.withFinishTaskRejected() else it }

      functionResponseEvent?.let { responseEvent ->
        // A live run can't take approvals or sign-ins yet, so it asks for neither.
        if (context.liveRequestQueue == null) {
          generateRequestCredentialEvent(context, responseEvent)?.let {
            emitEvent(it)
            // The tool's response isn't final, so end the call before another model call.
            context.isEndOfInvocation = true
          }
          // A gated tool's placeholder sets skipSummarization: the turn ends, the call doesn't.
          generateRequestConfirmationEvent(context, actionEvent, responseEvent)?.let {
            emitEvent(it)
          }
        }
        emitEvent(responseEvent)
        // When the output-schema-with-tools workaround is active, the model produces its final
        // answer by calling the `set_model_response` tool. Convert that structured response into
        // a synthetic final model-response event so the turn terminates and the output is saved
        // to state.
        getStructuredModelResponse(responseEvent, tools)?.let { json ->
          emitEvent(createFinalModelResponseEvent(context, json))
        }
      }
      return functionResponseEvent
    } finally {
      // Started even if a turn call throws, pauses or is cancelled, like the calls launched above.
      launchInBackground(background.drop(launchNow), calls, tools, liveSessionId, sequential)
    }
  }

  /**
   * Starts [calls], from the model's [response], in the background of a live run; their answers
   * name [liveSessionId].
   */
  private fun launchInBackground(
    calls: List<FunctionCall>,
    response: List<FunctionCall>,
    tools: Map<String, BaseTool>,
    liveSessionId: String?,
    sequential: Boolean,
  ) {
    val liveTools = liveTools ?: return
    for (call in calls) {
      val tool = tools.getValue(call.name)
      val errorEvent = createModelResponseEvent().copy(liveSessionId = liveSessionId)
      // Every live call has an id: the turn fills in a missing one before any tool runs.
      val callId = checkNotNull(call.id) { "A live tool call has no id." }
      turnCallIds.mutate { ids -> ids + callId }
      // A stop waits for the response's earlier calls to the tool it names, which may return a
      // stream, and a call waits for the response's earlier stops of its tool.
      val target = stopTarget(call)
      val earlier =
        response
          .takeWhile { it !== call }
          .filter { it.name == target || stopTarget(it) == call.name }
      liveTools.runInBackground(
        tool,
        callId,
        errorEvent,
        // A stop that waits for a non-blocking call stays out of the queue too.
        sequential =
          sequential &&
            !isNonBlocking(tool) &&
            earlier.none { it.name == target && tools[it.name]?.let(::isNonBlocking) == true },
        after = earlier.mapNotNullTo(mutableSetOf()) { it.id },
      ) {
        context
          .executeSingleFunctionCall(call, tools, toolRunner = liveTools::run)
          ?.copy(liveSessionId = liveSessionId)
      }
    }
  }

  // Pauses while a paused event still waits on a call; see hasUnansweredPausedCall.
  private suspend fun InvocationContext.shouldPause(): Boolean = hasUnansweredPausedCall()
}

private val logger = LoggerFactory.getLogger(LlmAgentTurn::class)

/**
 * How long closing the live connection may take before the run gives up on it.
 *
 * Generous, because a normal close finishes in milliseconds; the bound exists only so a server that
 * never answers cannot hold the run open. A close that blocks its thread is not bounded.
 */
private val CONNECTION_TEARDOWN_TIMEOUT = 10.seconds

/**
 * How the receive loop of one connection stopped: the connection or the caller closed it, a
 * callback blocked the model's output or spoken input, the server announced a go-away, the model or
 * a background call's answer handed the conversation to another agent, or a `task_completed` tool
 * answered.
 */
private enum class LiveTurnsEnd {
  CLOSED,
  BLOCKED,
  GO_AWAY,
  TRANSFER,
  TASK_COMPLETED,
}

/**
 * How one connection's turn loop ended.
 *
 * @property end why the receive loop stopped; a transport drop is signalled out of band, by a
 *   thrown failure, and leaves this at [LiveTurnsEnd.CLOSED], or [LiveTurnsEnd.GO_AWAY] once a
 *   go-away's drain has started.
 * @property opened whether the connection opened, which restarts the reconnect attempt count.
 * @property completedATurn whether the connection delivered at least one turn-complete, which marks
 *   a healthy session and resets the idle reconnect count.
 * @property closedByCaller whether the sender drained the caller's closed queue, or the caller hung
 *   up while a background or callback handover was settling, after which nothing is resumed.
 * @property writeFailure the error of a failed write of a turn already stored in the session, or of
 *   any write the connection outlived; it fails the run wherever the run would end, but not where
 *   it resumes, restarts or continues after a go-away.
 * @property outlivedWriteFailure whether the receive loop was still running
 *   [CONNECTION_TEARDOWN_TIMEOUT] after the failed write, so the write failed on its own.
 * @property droppedBy the transport drop or lost socket that ended the connection, as the
 *   connection raised it, which the run may resume.
 * @property unresumable whether the server's last resumption update carried no handle, so the kept
 *   handle predates the turn in progress.
 * @property writeFailed completed once a write fails, after which the sender writes nothing more to
 *   the connection.
 */
private class LiveAttemptResult {
  @Volatile var end: LiveTurnsEnd = LiveTurnsEnd.CLOSED
  @Volatile var droppedBy: Throwable? = null
  @Volatile var opened: Boolean = false
  @Volatile var completedATurn: Boolean = false
  @Volatile var closedByCaller: Boolean = false
  @Volatile var writeFailure: Throwable? = null
  @Volatile var outlivedWriteFailure: Boolean = false
  @Volatile var unresumable: Boolean = false
  val writeFailed = CompletableDeferred<Unit>()

  /** Whether a write failure or transport drop ended this attempt's writes. */
  val connectionFailed: Boolean
    get() = writeFailed.isCompleted || droppedBy != null
}

/** A connection write failure other than cancellation or a recoverable transport drop. */
private class LiveWriteFailure(override val cause: Throwable) : Exception(cause)

/**
 * Marks a lost live socket that [LiveConnection.receive] raised, unwrapped before it is rethrown.
 */
internal class LiveSocketLost(override val cause: Throwable) : Exception(cause)

/**
 * Returns the failure as the connection raised it: a [LiveSocketLost]'s cause, which takes on the
 * marker's suppressed exceptions, or this failure itself.
 */
@JvmSynthetic
internal fun Throwable.unwrapLiveSocketLost(): Throwable {
  if (this !is LiveSocketLost) return this
  for (suppressed in suppressedExceptions) cause.addSuppressed(suppressed)
  return cause
}

/**
 * Whether this failure, as caught before [unwrapLiveSocketLost], is a lost socket or transport drop
 * the run may resume. While [opening], it also counts when it wraps a transport drop or has an IO
 * socket loss anywhere in its cause chain, unless it is a cancellation.
 */
@JvmSynthetic
internal fun Throwable.isRecoverableDrop(opening: Boolean): Boolean =
  when {
    this is LiveSocketLost || isLiveTransportDrop() -> true
    !opening || this is CancellationException -> false
    else -> cause?.isLiveTransportDrop() == true || liveSocketLossCause() != null
  }

/**
 * One event on its way to the caller, with the signals that the emitter has taken it and that the
 * caller has handled it.
 *
 * The emitter and a producer whose send was cancelled can both see it; whichever claims it first
 * owns it, so it is delivered once. A tool's event keeps its [toolEvent], so the emitter can put it
 * back.
 */
@OptIn(ExperimentalAtomicApi::class)
private class Delivery(
  val event: Event,
  val handled: CompletableDeferred<Unit> = CompletableDeferred(),
  val toolEvent: LiveStreamingTools.ToolEvent? = null,
  /** The model's words a cut reply keeps once the emitter takes [event], if it changes them. */
  val keptWords: String? = null,
) {
  constructor(
    toolEvent: LiveStreamingTools.ToolEvent
  ) : this(toolEvent.event, toolEvent.handled, toolEvent)

  val taken = CompletableDeferred<Unit>()

  private val claimed = AtomicBoolean(false)

  fun claim(): Boolean = claimed.compareAndSet(false, true)
}

/**
 * Sends [delivery] and returns once the caller has handled it, so no loop's events queue up ahead
 * of the caller.
 */
private suspend fun SendChannel<Delivery>.handOver(delivery: Delivery) {
  send(delivery)
  delivery.handled.await()
}

/**
 * Lets the model finish its turn on a connection the server is retiring, so the reconnect does not
 * drop it.
 *
 * [start] stops the sender at once, so a cut send and later input go to the next connection; the
 * reading goes on for [readFor] at most, then the connection is closed, which lets the response
 * being handled finish. A tool call ends it at once and restarts the session fresh.
 */
private class GoAwayDrain(private val resuming: Boolean) {
  /** The connection's sender, completed once it is launched. */
  val sender = CompletableDeferred<Job>()

  /** How long the reading may go on, completed once a go-away starts the drain. */
  val readFor = CompletableDeferred<Duration>()

  /** Whether a go-away has started the drain. */
  val isDraining: Boolean
    get() = readFor.isCompleted

  /** Completed once the model's turn ends during the drain, after which only its handle is due. */
  val turnEnded = CompletableDeferred<Unit>()

  /**
   * Records [response] and returns whether the drain is over after it: at an interruption or at the
   * end of the model's turn. When [resuming], the turn's end also waits for the handle sent after
   * it, so the next connection has it.
   */
  fun isOverAfter(response: LlmResponse): Boolean {
    if (response.interrupted) return true
    if (response.endsModelTurn()) {
      val unused = turnEnded.complete(Unit)
    }
    return turnEnded.isCompleted && (!resuming || response.handsOutResumableHandle())
  }

  /** Starts the reading's deadline, then stops the sender; a repeated call keeps the first time. */
  suspend fun start(drainFor: Duration) {
    val unused = readFor.complete(drainFor)
    sender.await().cancel()
  }
}

/**
 * Whether the session stores this response as the model's words before its turn's end: its whole
 * text, or its finished transcript.
 */
private fun LlmResponse.isStoredModelOutput(): Boolean =
  !partial &&
    !interrupted &&
    turnComplete != true &&
    ((content?.hasUserRole() == false && content.parts.any { !it.text.isNullOrEmpty() }) ||
      (outputTranscription?.finished == true && !outputTranscription.text.isNullOrEmpty()))

/** Whether this response ends the model's turn with nothing still in progress. */
private fun LlmResponse.endsModelTurn(): Boolean =
  turnComplete == true && interactionStatus != InteractionStatus.IN_PROGRESS

/** Whether this response hands out a handle the next connection can resume from. */
private fun LlmResponse.handsOutResumableHandle(): Boolean {
  val update = liveSessionResumptionUpdate
  return update?.resumable == true && !update.newHandle.isNullOrEmpty()
}

/**
 * Whether the model's turn is open after this response, given whether it was before: a tool call,
 * an interruption or [endsModelTurn] closes it, and its content or a turn end in progress opens it.
 */
private fun LlmResponse.leavesModelTurnOpen(wasOpen: Boolean): Boolean =
  when {
    interrupted || content?.hasFunctionCall() == true || endsModelTurn() -> false
    turnComplete == true || hasModelOutput() -> true
    else -> wasOpen
  }

/**
 * Whether the model is still speaking after this response, given whether it was before: its audio
 * starts a reply, and its turn's end, an interruption or a call ends one. A transcript starts none,
 * since it can follow the model's call.
 */
private fun LlmResponse.continuesReply(wasReplying: Boolean): Boolean =
  when {
    interrupted || turnComplete == true || content?.hasFunctionCall() == true -> false
    content
      ?.takeIf { !it.hasUserRole() }
      ?.parts
      .orEmpty()
      .any { part -> part.inlineData?.mimeType?.startsWith("audio/") == true } -> true
    else -> wasReplying
  }

/**
 * Whether this response carries the model's content; its transcript can arrive later, even after a
 * tool call, so it doesn't count.
 */
private fun LlmResponse.hasModelOutput(): Boolean = content?.hasUserRole() == false

/**
 * The time a go-away still leaves when its drain stops reading, so this side closes the connection
 * before the server aborts it.
 */
private val GO_AWAY_CLOSE_MARGIN = 1.seconds

/**
 * How long a drain reads on after the model's turn, for the resumption handle the server sends
 * next.
 */
private val DRAIN_GRACE = 1.seconds

/**
 * A request taken off the queue, whether its session writes have run, and the content the
 * before-model callbacks returned for it (null until they run).
 *
 * These fields live here rather than on [LiveRequest] because they track this delivery attempt, and
 * [LiveRequest] is public API.
 *
 * @property ownAnswer whether the agent queued this request as its own tool answer, not the caller.
 * @property storedTurn whether those writes stored a user turn, which a failed write must not drop
 *   silently.
 * @property unstoredRest whether this holds only the parts sent beside answers, which no session
 *   stores, so a fresh restart before they are written resends them.
 */
private data class PendingSend(
  val request: LiveRequest,
  val persisted: Boolean,
  val screened: Content?,
  val ownAnswer: Boolean,
  val storedTurn: Boolean = false,
  val unstoredRest: Boolean = false,
) {
  /** This screened request without its function responses, or null when nothing else is left. */
  fun withoutAnswers(): PendingSend? {
    val content = screened ?: return null
    val rest = content.parts.filter { it.functionResponse == null }
    if (rest.isEmpty()) return null
    // Without the answers it is plain user content, so it takes the user role as typed text does.
    val turn = content.copy(role = content.role ?: Role.USER, parts = rest)
    // Never stored, so a failed write restarts the session rather than failing the run.
    return copy(
      request = request.copy(input = ContentInput(turn)),
      screened = turn,
      storedTurn = false,
      unstoredRest = true,
    )
  }
}

/**
 * The client messages written on a transparent session that its latest resumption handle may not
 * cover, oldest first, so a resume can re-send them.
 *
 * The server numbers each connection's messages from 1 and, with each handle, names the last one
 * the handle covers. Past [MAX_REPLAY_MESSAGES] or [MAX_REPLAY_BYTES] nothing is re-sent until a
 * handle covers the overflow, so a stalled server cannot grow the buffer without bound.
 */
@OptIn(ExperimentalAtomicApi::class)
private class UnconsumedInput {
  /**
   * A kept message, with its [number] on the current connection or null until re-sent there, and
   * whether it is a [storedTurn] that must reach the model.
   */
  private class Kept(
    val input: LiveInput,
    val number: Long?,
    val bytes: Long,
    val storedTurn: Boolean,
  ) {
    fun numbered(number: Long?) = Kept(input, number, bytes, storedTurn)
  }

  /**
   * @property toReplay the kept messages this connection started with, re-sent whatever handles
   *   arrive meanwhile.
   * @property counted whether this connection's messages are numbered as its server numbers them.
   * @property covered the last message on this connection that the latest handle covers.
   * @property overflowed the last message sent but not kept, which a handle must cover before a
   *   resume re-sends anything again.
   * @property replayable whether a resume from the latest handle re-sends exactly what it lacks;
   *   true at first and on a counted resume, whose handle covers none of what follows.
   */
  private data class State(
    val kept: List<Kept> = emptyList(),
    val toReplay: List<Kept> = emptyList(),
    val counted: Boolean = false,
    val lastNumber: Long = 0,
    val covered: Long = 0,
    val overflowed: Long = 0,
    val replayable: Boolean = true,
  )

  private val state = AtomicReference(State())

  /** Set once the bound first drops input, so the warning is logged once per turn. */
  @Volatile private var warnedFull = false

  /**
   * Starts a connection that already sent [sentBefore] messages, or whose messages are not counted
   * when that is null. A [resumed] connection re-sends what its handle does not cover, when the
   * handle said; any other start forgets the kept messages.
   */
  fun startConnection(resumed: Boolean, sentBefore: Long?) = state.mutate { current ->
    val replay = resumed && current.replayable
    val toReplay = if (replay) current.kept.map { it.numbered(null) } else emptyList()
    State(
      kept = toReplay,
      toReplay = toReplay,
      counted = sentBefore != null,
      lastNumber = sentBefore ?: 0,
      // What the connection sent first is not kept, so a handle must cover it too.
      overflowed = sentBefore ?: 0,
      replayable = replay || (resumed && sentBefore == 0L),
    )
  }

  /** Numbers [input], just written, and keeps it unless a handle already covers it. */
  fun keep(input: LiveInput, storedTurn: Boolean) {
    var overflowed = false
    state.mutate { current ->
      overflowed = false
      if (!current.counted) return@mutate current
      val number = current.lastNumber + 1
      if (number <= current.covered) return@mutate current.copy(lastNumber = number)
      val kept = current.kept + Kept(input, number, input.replayBytes(), storedTurn)
      if (kept.size <= MAX_REPLAY_MESSAGES && kept.sumOf { it.bytes } <= MAX_REPLAY_BYTES) {
        return@mutate current.copy(kept = kept, lastNumber = number)
      }
      // A partial replay could re-send a later message without the earlier one it follows.
      overflowed = true
      current.copy(kept = emptyList(), lastNumber = number, overflowed = number, replayable = false)
    }
    if (overflowed && !warnedFull) {
      warnedFull = true
      logger.warn {
        "Live input outgrew $MAX_REPLAY_MESSAGES messages or $MAX_REPLAY_BYTES bytes before a " +
          "resumption handle covered it, so a resume re-sends none of it."
      }
    }
  }

  /**
   * Drops the messages a new handle covers, up to [lastConsumed] on this connection; the server
   * leaves out an index of 0. On an uncounted connection nothing written so far can be matched.
   */
  fun onHandle(lastConsumed: Long?) = state.mutate { current ->
    if (!current.counted) {
      current.copy(kept = emptyList(), overflowed = current.lastNumber, replayable = false)
    } else {
      // Messages an earlier handle covered are gone, so a lower index cannot bring them back.
      val overflowed = maxOf(current.overflowed, current.covered)
      val index = lastConsumed ?: 0
      current.copy(
        kept = current.kept.filter { it.number == null || it.number > index },
        covered = index,
        overflowed = overflowed,
        replayable = index >= overflowed,
      )
    }
  }

  /**
   * Re-sends, in order, the messages this connection started with, numbering each before [send] so
   * a handle that covers it drops it. [send] learns whether a stored turn is among the messages not
   * yet re-sent; returns false as soon as [send] fails.
   */
  suspend fun replay(
    send: suspend (input: LiveInput, storedTurnLeft: Boolean) -> Boolean
  ): Boolean {
    var unsent = emptyList<Kept>()
    state.mutate { current ->
      unsent = current.toReplay
      current.copy(toReplay = emptyList())
    }
    for ((index, message) in unsent.withIndex()) {
      currentCoroutineContext().ensureActive()
      state.mutate { current ->
        if (!current.counted) return@mutate current
        val number = current.lastNumber + 1
        val kept = current.kept.map { if (it === message) it.numbered(number) else it }
        current.copy(kept = kept, lastNumber = number)
      }
      val storedTurnLeft = unsent.subList(index, unsent.size).any { it.storedTurn }
      if (!send(message.input, storedTurnLeft)) return false
    }
    return true
  }
}

/**
 * This input as the messages a connection sends for it: content that mixes function responses with
 * other parts goes as the responses and the rest as a user turn, the turn first and left open when
 * [answersLast].
 */
private fun LiveInput.messages(answersLast: Boolean): List<LiveInput> {
  if (this !is ContentInput || !mixesAnswers) return listOf(this)
  val (answers, rest) = content.parts.partition { it.functionResponse != null }
  val answersInput = ContentInput(content.copy(parts = answers))
  val turn =
    ContentInput(
      content.copy(role = content.role ?: Role.USER, parts = rest),
      partial = answersLast,
    )
  return if (answersLast) listOf(turn, answersInput) else listOf(answersInput, turn)
}

/** Whether this connection sends [input], when it mixes function responses, with them last. */
private fun LiveConnection.sendsAnswersLast(input: LiveInput): Boolean =
  input is ContentInput &&
    input.mixesAnswers &&
    (this as? SentMessageCount)?.sendsAnswersLast(input.content) == true

/** Sends [input] as it was written before, without screening or storing it again. */
private suspend fun LiveConnection.sendAgain(input: LiveInput) =
  when (input) {
    is ContentInput -> sendContent(input.content, input.partial)
    is RealtimeInput -> sendRealtime(input)
  }

/** Roughly how much memory keeping this input holds: its media, text and answers. */
@JvmSynthetic
internal fun LiveInput.replayBytes(): Long =
  when (this) {
    is RealtimeInput.Audio -> blob.data?.size?.toLong() ?: 0
    is RealtimeInput.Video -> blob.data?.size?.toLong() ?: 0
    RealtimeInput.ActivityStart,
    RealtimeInput.ActivityEnd,
    RealtimeInput.AudioStreamEnd -> 0
    is ContentInput ->
      content.parts.sumOf {
        val answer = it.functionResponse?.response?.toString()?.length ?: 0
        (it.text?.length ?: 0).toLong() + (it.inlineData?.data?.size ?: 0) + answer
      }
  }

/** The most client messages kept for a resume while the server's handle lags them. */
internal const val MAX_REPLAY_MESSAGES = 1000

/** The most media and text bytes kept for a resume, about two minutes of 16 kHz audio. */
internal const val MAX_REPLAY_BYTES = 4L * 1024 * 1024

/**
 * A handover the model or a background call's answer asked for: a transfer to [transferTo], or,
 * when that is null, the answer of a `task_completed` tool the agent has, which ends its live run
 * (in a sequence, the step). It holds the tool's [answer], the [event] that carries it, whether
 * that event is a background call's answer ([inBackground]), and the signal the sender completes
 * once it has written that answer.
 *
 * @property dropsOnBlock whether this handover is dropped if a callback blocks the user's speech.
 */
private class PendingHandover(
  val answer: Content?,
  val event: Event,
  val transferTo: String?,
  val inBackground: Boolean = false,
  val dropsOnBlock: Boolean = false,
) {
  val written = CompletableDeferred<Unit>()

  /**
   * Completes when any user speech in progress at the handover ends, or immediately if none is in
   * progress; see `recordHandover`.
   */
  val speechEnd = CompletableDeferred<Unit>()

  /**
   * Completes once the connection has queued the end of a CascadeLive agent's reply at a background
   * handover, or has closed, and immediately for any other handover; see `recordHandover`.
   */
  val replyEndQueued = CompletableDeferred<Unit>()

  /**
   * Completes once the live flow has read the end that [replyEndQueued] reports queued, or on other
   * connections the end of the reply the model was streaming at a background handover.
   */
  val replyEnd = CompletableDeferred<Unit>()

  /** Whether this background handover waited for a reply being spoken when it was recorded. */
  @Volatile var waitsForReply = false

  /** Whether the handover no longer waits for the user's speech or the agent's reply. */
  val isDue: Boolean
    get() = speechEnd.isCompleted && replyEnd.isCompleted

  /** Whether `stoppingCallsAround` left this transfer's calls running for the speech drain. */
  @Volatile var callsDeferred = false

  /**
   * The calls [answer] answers, dropped if unwritten on a background handover, write failure, or
   * transport drop.
   */
  val answerCallIds: Set<String> =
    answer?.parts?.mapNotNullTo(mutableSetOf()) { it.functionResponse?.id }.orEmpty()

  /** The background call whose queued [answer] must outlast the handover's stop of the calls. */
  val backgroundCallIds: Set<String>
    get() = if (inBackground) answerCallIds else emptySet()

  /** How the reading stops for this handover. */
  val end: LiveTurnsEnd
    get() = if (transferTo != null) LiveTurnsEnd.TRANSFER else LiveTurnsEnd.TASK_COMPLETED

  /** Whether [event] reached the caller; if not, it is emitted before the handover. */
  @Volatile var delivered = false

  /** Whether a background handover's pause has run, or a drain skipped it, so it runs once. */
  @Volatile var settled = false

  /** Records that [emitted] reached the caller, so the handover does not emit it again. */
  fun recordDelivery(emitted: Event) {
    if (emitted === event) delivered = true
  }
}

/**
 * How long a handover waits for its `transfer_to_agent` or `task_completed` answer to reach this
 * connection.
 *
 * The answer queues behind the caller's earlier input, so a backlog of audio can delay it. Past the
 * bound on an open connection, the handover goes ahead and a model-requested answer still goes to
 * the next connection; an unwritten background answer, or any handover answer after a write failure
 * or transport drop, is dropped.
 */
private val TRANSFER_ANSWER_TIMEOUT = 5.seconds

/** This response, or none of it if it carries calls, which live connections send separately. */
private fun LlmResponse.withoutFunctionCalls(): LlmResponse =
  if (content?.hasFunctionCall() == true) withoutModelOutput() else this

/** This event without its `transferToAgent`. */
private fun Event.withoutTransfer(): Event =
  if (actions.transferToAgent == null) this
  else copy(actions = actions.copy(transferToAgent = null))

/**
 * Whether this event carries a `task_completed` function response. The model may call it alongside
 * other tools, whose responses merge into one event, so every response is scanned, not just the
 * first (parity with ADK Python).
 */
@JvmSynthetic
internal fun Event.signalsTaskCompleted(): Boolean =
  functionResponses().any { it.name == TASK_COMPLETED_TOOL_NAME }

/**
 * The rest of a finished transcription that starts with the already stored [speech], or null when
 * this response is not one; the connection sends such a transcription on its own.
 */
private fun LlmResponse.finishedInputAfter(speech: String): String? {
  val text = inputTranscription?.takeIf { it.finished == true }?.text ?: return null
  val alone =
    copy(inputTranscription = null, partial = false, modelVersion = null, liveSessionId = null) ==
      LlmResponse()
  return if (alone && text.startsWith(speech)) text.removePrefix(speech).trimStart() else null
}

/** Whether this response is an interruption with no cut-off audio or grounding on it. */
private fun LlmResponse.isBareInterruption(): Boolean =
  interrupted && content == null && groundingMetadata == null

/**
 * Whether this response ends a reply a barge-in cut off: its finished words, its end, or a call.
 */
private fun LlmResponse.endsCutOffReply(): Boolean =
  outputTranscription?.finished == true ||
    isBareInterruption() ||
    turnComplete == true ||
    content?.hasFunctionCall() == true

/** The user's [speech] as a finished transcription on a response of its own, from this session. */
private fun LlmResponse.asFinishedInput(speech: String): LlmResponse =
  LlmResponse(
    inputTranscription = Transcription(text = speech, finished = true),
    modelVersion = modelVersion,
    liveSessionId = liveSessionId,
  )

/** The model's [speech] as a finished transcription on a response of its own, from this session. */
private fun LlmResponse.asFinishedOutput(speech: String): LlmResponse =
  LlmResponse(
    outputTranscription = Transcription(text = speech, finished = true),
    modelVersion = modelVersion,
    liveSessionId = liveSessionId,
  )

/** This response's output transcription alone, or null when it has none. */
private fun LlmResponse.outputTranscriptionOnly(): LlmResponse? = outputTranscription?.let {
  LlmResponse(
    outputTranscription = it,
    partial = partial,
    modelVersion = modelVersion,
    liveSessionId = liveSessionId,
  )
}

/**
 * Span over the history a live run sends at connect, which no `call_llm` span covers; named as in
 * Python.
 */
private const val SEND_DATA_SPAN = "send_data"

/**
 * Serializes this history for the span, with its inline media summarized and without thought
 * signatures.
 */
@OptIn(FrameworkInternalApi::class)
private fun List<Content>.toLiveTracePayload(): JsonElement =
  adkJson.encodeToJsonElement(map { it.withInlineDataSummarized() })

/**
 * Whether this failure is a recoverable live transport drop rather than a server refusal.
 *
 * Checks the close code because the SDK raises every abnormal close with the same type and status;
 * only an abnormal disconnect (1006) or an internal server error (1011) is retried, codes ADK
 * Python also retries. Policy, invalid-argument and auth closes are refusals; retrying would loop.
 */
private fun Throwable.isLiveTransportDrop(): Boolean =
  this is GenAiApiException && status == CONNECTION_CLOSED_STATUS && code in RECOVERABLE_CLOSE_CODES

/** The status the Gen AI SDK gives a websocket that closed abnormally. */
private const val CONNECTION_CLOSED_STATUS = "ConnectionClosed"

/**
 * The websocket close codes a dropped live connection is reopened for: an abnormal disconnect and
 * an internal server error. A clean close raises nothing in the SDK, so 1000 is not among them.
 */
private val RECOVERABLE_CLOSE_CODES = setOf(1006, 1011)

/**
 * The limit on each of the two counts that end a live run's reconnects.
 *
 * A connect that fails to open spends an attempt, and any connection that opens restarts that
 * count. A reconnect that opens but completes no turn is idle, and only a completed turn or a
 * go-away resets that count, so a server that keeps accepting and dropping connections stops.
 */
private const val MAX_RECONNECT_ATTEMPTS = 5

private val BASE_RECONNECT_DELAY = 250.milliseconds

/**
 * How long to wait before opening the next live connection: full jitter up to an exponential
 * ceiling (at most 4 s under [MAX_RECONNECT_ATTEMPTS]), so clients that lost the same server do not
 * reconnect in lockstep.
 *
 * Takes [random] for testing, and is `@JvmSynthetic` to stay off the Java surface.
 */
@JvmSynthetic
internal fun liveReconnectDelay(attempt: Int, random: Random = Random.Default): Duration {
  // attempt is 1-based, so the first reconnect's ceiling is the base, not twice it.
  val ceiling = BASE_RECONNECT_DELAY * (1 shl (attempt - 1))
  return random.nextLong(0, ceiling.inWholeMilliseconds + 1).milliseconds
}

/** The ids of the calls that [events] answer. */
@JvmSynthetic
internal fun answeredCallIds(events: List<Event>): Set<String> =
  events.flatMapTo(mutableSetOf()) { event -> event.functionResponses().mapNotNull { it.id } }

/**
 * Returns a copy of this request configured to resume [handle].
 *
 * Preserves the caller's [SessionResumptionConfig] (such as `transparent`) and replaces only the
 * handle with the newest one.
 */
private fun LlmRequest.resumingFrom(handle: String): LlmRequest =
  copy(
    liveConnectConfig =
      liveConnectConfig.copy(
        sessionResumption =
          liveConnectConfig.sessionResumption?.copy(handle = handle)
            ?: SessionResumptionConfig(handle = handle)
      )
  )

/**
 * The content to send: without a role it is the user's, unless it holds a tool answer, which keeps
 * the role as sent.
 */
private fun ContentInput.contentWithRole(): Content =
  if (content.role == null && !hasFunctionResponse) content.copy(role = Role.USER) else content

/**
 * The behavior a live run declares for [tool], or null to leave its declaration as it is. A
 * streaming tool's results arrive after its call is answered, so it is non-blocking even when its
 * [BaseTool.behavior] or its declaration says [Behavior.BLOCKING].
 */
@OptIn(FrameworkInternalApi::class)
private fun liveBehavior(tool: BaseTool): Behavior? =
  when {
    tool.isStreaming || isNonBlocking(tool) -> Behavior.NON_BLOCKING
    tool.behavior == Behavior.BLOCKING -> Behavior.BLOCKING
    else -> null
  }

/**
 * Whether a live run answers a call to [tool] from the background, so it keeps hearing the model
 * and the caller while the tool runs. A stream answers in the turn, and so does an ordinary call
 * when [nonBlockingOnly] is true or when [tool] steers the turn.
 */
@OptIn(FrameworkInternalApi::class)
private fun runsInBackground(tool: BaseTool?, nonBlockingOnly: Boolean): Boolean =
  tool != null &&
    !tool.isStreaming &&
    (isNonBlocking(tool) || (!nonBlockingOnly && !steersTheTurn(tool)))

/** Whether [tool] streams, which keeps its live call in the turn. */
@OptIn(FrameworkInternalApi::class)
private fun streams(tool: BaseTool?): Boolean = tool?.isStreaming == true

/** The tool a stop_streaming [call] names, or null when [call] is no such stop. */
private fun stopTarget(call: FunctionCall): String? = stopTargetOf(call.name, call.args)

/** Whether [tool] hands the conversation over, or ends or delegates a task. */
private fun steersTheTurn(tool: BaseTool): Boolean =
  tool is TaskAgentTool || tool.name in TURN_STEERING_TOOL_NAMES

private val TURN_STEERING_TOOL_NAMES =
  setOf(TRANSFER_TO_AGENT_TOOL_NAME, TASK_COMPLETED_TOOL_NAME, FinishTaskTool.NAME)

/**
 * Whether [tool] is non-blocking in a live run: a set [BaseTool.behavior] decides, and otherwise a
 * [BaseTool.responseScheduling] makes it so, since only a non-blocking call's answer is scheduled.
 */
private fun isNonBlocking(tool: BaseTool): Boolean =
  when (val behavior = tool.behavior) {
    null -> tool.responseScheduling != null
    else -> behavior == Behavior.NON_BLOCKING
  }

/**
 * A sealed class representing either a [LlmRequest] or a [LlmResponse].
 *
 * This is used to represent the intermediate results of the turn execution flow, where a step can
 * either continue with a modified request, or break/short-circuit with a final response.
 */
private sealed class RequestOrResponse {
  /** Represents a continuing [LlmRequest] along with its prepared direct and toolset tools. */
  class Request(val request: LlmRequest, private val fallbackTools: Map<String, BaseTool>) :
    RequestOrResponse() {
    /**
     * Resolves the tool map for [effectiveRequest], preserving `canonicalDirectTools <
     * listedToolsetTools < effectiveRequest.tools` precedence (last wins). Processor-only tools
     * live only in [LlmRequest.tools], so they are absent if a callback builds a fresh
     * [LlmRequest].
     */
    fun toolsFor(effectiveRequest: LlmRequest = request): Map<String, BaseTool> =
      fallbackTools + effectiveRequest.tools
  }

  /** Represents a short-circuiting or terminal [LlmResponse]. */
  data class Response(val response: LlmResponse) : RequestOrResponse()
}
