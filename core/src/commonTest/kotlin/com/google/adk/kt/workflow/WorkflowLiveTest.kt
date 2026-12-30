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

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.DEFERRED_HANDOFF_KEY
import com.google.adk.kt.agents.FinishTaskTool
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LiveRequest
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LiveRunConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SingleTurnAgentTool
import com.google.adk.kt.agents.ToolExecutionMode
import com.google.adk.kt.agents.taskWaitsInAnotherInvocation
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.models.SingleCollectorLiveConnection
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.processors.OUT_OF_TURN_ANSWER_KEY
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.SaveHookArtifactService
import com.google.adk.kt.testing.connectionDrop
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.nonBlockingTool
import com.google.adk.kt.testing.storedBytes
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.InteractionStatus
import com.google.adk.kt.types.LiveServerGoAway
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.VoiceActivity
import com.google.adk.kt.types.VoiceActivityType
import com.google.genai.kotlin.GenAiApiException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A live-only model whose connections each answer their inputs with the turns of their own script,
 * in connect order, completing each turn only if [completesTurns], and ending cleanly after their
 * last turn if [endsAfterItsTurns]. Connects and closes go to [log], and on its first connection a
 * send of the text [stallOn] never completes.
 */
private class LiveNodeModel(
  override val name: String,
  private val scripts: List<List<Content>>,
  private val log: MutableList<String> = mutableListOf(),
  private val stallOn: String? = null,
  private val completesTurns: Boolean = true,
  private val turnReplies: List<Content> = emptyList(),
  private val failSend: ((Content) -> Boolean)? = null,
  private val failedSendsMax: Int = 1,
  private val stallAfterSend: ((Content) -> Boolean)? = null,
  private val beforeSend: suspend (Content) -> Unit = {},
  private val endsAfterItsTurns: Boolean = false,
  private val beforeResponse: suspend (Content) -> Unit = {},
) : Model {
  val connections = mutableListOf<LiveNodeConnection>()
  val requests = mutableListOf<LlmRequest>()
  /** Completes once this model first connects. */
  val connected = CompletableDeferred<Unit>()
  /** Completes once this model connects a second time. */
  val reconnected = CompletableDeferred<Unit>()
  private var nextTurnReply = 0
  private var failedSends = 0

  override suspend fun connect(request: LlmRequest): LiveConnection {
    log += "$name connect"
    requests += request
    val turns = checkNotNull(scripts.getOrNull(connections.size)) { "$name connected unscripted" }
    val shouldFailSend: (Content) -> Boolean = { content ->
      if (failedSends < failedSendsMax && failSend?.invoke(content) == true) {
        failedSends++
        true
      } else {
        false
      }
    }
    val stall = stallOn.takeIf { connections.isEmpty() }
    return LiveNodeConnection(
        name,
        turns,
        log,
        stall,
        completesTurns,
        shouldFailSend,
        stallAfterSend ?: { false },
        beforeSend,
        endsAfterItsTurns,
        beforeResponse,
      )
      .also {
        connections += it
        connected.complete(Unit)
        if (connections.size == 2) reconnected.complete(Unit)
      }
  }

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
    val reply = checkNotNull(turnReplies.getOrNull(nextTurnReply++)) { "$name runs only live" }
    emit(LlmResponse(content = reply))
  }
}

/**
 * Answers each input, including history that ends with a user turn, with its next scripted turn,
 * and ends once closed.
 */
private class LiveNodeConnection(
  private val name: String,
  private val turns: List<Content>,
  private val log: MutableList<String>,
  private val stallOn: String?,
  private val completesTurns: Boolean,
  private val shouldFailSend: (Content) -> Boolean = { false },
  private val stallAfterSend: (Content) -> Boolean = { false },
  private val beforeSend: suspend (Content) -> Unit = {},
  private val endsAfterItsTurns: Boolean = false,
  private val beforeResponse: suspend (Content) -> Unit = {},
) : SingleCollectorLiveConnection() {
  val received = mutableListOf<Content>()
  /** The realtime audio sent to this connection, each chunk's bytes read as text. */
  val receivedAudio = mutableListOf<String>()
  var closed = false
    private set

  /** Completes once the agent starts closing this connection. */
  val closing = CompletableDeferred<Unit>()

  /** How many times the agent has started reading this connection's next turn. */
  val reads = MutableStateFlow(0)

  private val replies = Channel<Content>(Channel.UNLIMITED)
  private var next = 0

  fun receivedTexts(): List<String> = received.flatMap { it.parts }.mapNotNull { it.text }

  fun receivedResponses(): List<FunctionResponse> =
    received.flatMap { it.parts }.mapNotNull { it.functionResponse }

  override fun responses(): Flow<LlmResponse> = flow {
    reads.update { it + 1 }
    val turn = replies.receiveCatching().getOrNull() ?: return@flow
    beforeResponse(turn)
    when {
      turn === GO_AWAY -> emit(LlmResponse(goAway = LiveServerGoAway(timeLeft = null)))
      turn === SIGNAL -> emit(LlmResponse(turnComplete = true))
      turn === INTERRUPTED || turn === TURN_INTERRUPTED -> emit(LlmResponse(interrupted = true))
      turn === VOICE_ACTIVITY_START ->
        emit(LlmResponse(voiceActivity = VoiceActivity(VoiceActivityType.ACTIVITY_START)))
      turn.role == SPOKEN ->
        emit(LlmResponse(outputTranscription = Transcription(turn.text()), partial = true))
      turn.role == Role.USER -> emit(LlmResponse(inputTranscription = Transcription(turn.text())))
      turn.role == PART_OF_TURN -> emit(LlmResponse(content = turn.copy(role = Role.MODEL)))
      turn.role == IN_PROGRESS_TURN ->
        emit(
          LlmResponse(
            content = turn.copy(role = Role.MODEL),
            turnComplete = true,
            interactionStatus = InteractionStatus.IN_PROGRESS,
          )
        )
      turn.role == INTERRUPTED_TURN ->
        emit(LlmResponse(content = turn.copy(role = Role.MODEL), interrupted = true))
      else -> emit(LlmResponse(content = turn, turnComplete = completesTurns))
    }
  }

  override suspend fun sendHistory(history: List<Content>) {
    received += history
    if (history.lastOrNull()?.role == Role.USER) answer()
  }

  override suspend fun sendContent(content: Content, partial: Boolean) {
    // Holds the sender with this input taken off the queue but not yet sent.
    if (content.text() == stallOn) awaitCancellation()
    if (shouldFailSend(content)) {
      val unused = replies.trySend(GO_AWAY)
      error("dead socket")
    }
    beforeSend(content)
    received += content
    answer()
    if (stallAfterSend(content)) awaitCancellation()
  }

  override suspend fun sendRealtime(input: RealtimeInput) {
    // Video frames carry no speech, so only audio or activity signals draw an answer.
    if (input is RealtimeInput.Video) return
    if (input is RealtimeInput.Audio) receivedAudio += input.blob.data?.decodeToString().orEmpty()
    answer()
  }

  override suspend fun closeSession() {
    log += "$name close"
    closed = true
    closing.complete(Unit)
    replies.cancel()
  }

  private fun answer() {
    // A server sends what it heard with the turn after it, and a go-away or signal right after.
    do {
      val turn = turns.getOrNull(next++) ?: return
      val unused = replies.trySend(turn)
    } while (
      turn.role == Role.USER ||
        turn.role == PART_OF_TURN ||
        turn.role == IN_PROGRESS_TURN ||
        turn === TURN_INTERRUPTED ||
        turn === VOICE_ACTIVITY_START ||
        turns.getOrNull(next).let { it === GO_AWAY || it === SIGNAL }
    )
    // The reading then finds the connection ended, as after a server's clean close.
    if (endsAfterItsTurns && next == turns.size) replies.close()
  }
}

/** A script entry that sends a go-away without a resumption handle, so the agent reconnects. */
private val GO_AWAY = modelMessage("(server going away)")

/** A script entry that sends a bare turn-complete signal right after the turn before it. */
private val SIGNAL = modelMessage("(turn complete)")

/** A script entry that emits a bare interruption marker. */
private val INTERRUPTED = modelMessage("(interrupted)")

/** An interruption marker emitted before the next turn's scripted entries on caller input. */
private val TURN_INTERRUPTED = modelMessage("(turn interrupted)")

/** A server voice-activity start marker emitted before the next turn's scripted entries. */
private val VOICE_ACTIVITY_START = modelMessage("(voice activity start)")

/** The role of a script entry the model speaks; see [spoke]. */
private const val SPOKEN = "spoken"

/** A script entry for a partial transcription of the model saying [text]. */
private fun spoke(text: String) = Content(role = SPOKEN, parts = listOf(Part(text = text)))

/** The role of a script entry the model sends with an interruption; see [interrupted]. */
private const val INTERRUPTED_TURN = "interrupted"

/** A script entry for [turn] arriving with an interruption, as when the user barges in. */
private fun interrupted(turn: Content) = turn.copy(role = INTERRUPTED_TURN)

/** A script entry for the model hearing the user say [text]. */
private fun heard(text: String) = userMessage(text)

/** The role of a script entry the model sends mid-turn; see [partOfTurn]. */
private const val PART_OF_TURN = "partOfTurn"

/**
 * A script entry for the model's [content] as one message of a turn the next entry continues, as a
 * live model can send one turn's calls as separate messages.
 */
private fun partOfTurn(content: Content) = content.copy(role = PART_OF_TURN)

/** The role of an `IN_PROGRESS` script entry; see [inProgressTurn]. */
private const val IN_PROGRESS_TURN = "inProgressTurn"

/** A model script entry marked `turnComplete` with [InteractionStatus.IN_PROGRESS]. */
private fun inProgressTurn(content: Content) = content.copy(role = IN_PROGRESS_TURN)

private fun finishTask(vararg args: Pair<String, Any?>) =
  modelFunctionCall("finish_task", mapOf(*args))

/** A script that acknowledges each of [heard], then calls `finish_task` with [result]. */
private fun ackThenFinish(vararg heard: String, result: String): List<Content> =
  heard.map { modelMessage("Acknowledged: $it") } + finishTask("result" to result)

/** Realtime audio whose bytes spell [text]. */
private fun audioSaying(text: String) =
  RealtimeInput.Audio(Blob("audio/pcm", data = text.encodeToByteArray()))

/** `Start -> intake -> classify`, where classify routes RETRY back to intake and DONE to `done`. */
private fun retryLoop(intake: Node, classify: Node) =
  Workflow(
    "wf",
    listOf(
      Edge(Start, intake),
      Edge(intake, classify),
      Edge(classify, intake, Route.Tag("RETRY")),
      Edge(classify, CaptureInput("done"), Route.Tag("DONE")),
    ),
  )

/** The non-empty text of each event. */
private fun List<Event>.replies(): List<String> =
  map { it.contentText() }.filter { it.isNotEmpty() }

/** A plugin that marks each event it sees, so a test can tell which events went through it. */
private object MarkingPlugin : Plugin {
  const val KEY = "marked"
  override val name = "marking"

  override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event =
    event.copy(customMetadata = event.customMetadata.orEmpty() + (KEY to true))
}

/** The events that reference a saved live recording. */
private fun List<Event>.recordings(): List<Event> = filter { event ->
  event.content?.parts?.any { it.fileData != null } == true
}

/** Whether this event carries inline audio. */
private fun Event.hasAudio(): Boolean = content?.parts?.any { it.inlineData != null } == true

/** A model turn that speaks a short audio chunk filled with [byte]. */
private fun audio(byte: Byte = 0) =
  Content(
    role = Role.MODEL,
    parts =
      listOf(
        Part(inlineData = Blob(mimeType = "audio/pcm;rate=24000", data = ByteArray(8) { byte }))
      ),
  )

/** A short audio chunk without a role, as Gemini Live sends the model's speech. */
private fun roleLessAudio() = audio().copy(role = null)

/** The function calls and answers in [author]'s events, in order, as "call x" and "answer x". */
private fun List<Event>.functionSteps(author: String): List<String> =
  filter { it.author == author }
    .flatMap { event ->
      event.functionCalls().map { "call ${it.name}" } +
        event.functionResponses().map { "answer ${it.name}" }
    }

/** A tool marked as streaming, so a live run answers its calls in their turn; runs [onRun]. */
@OptIn(FrameworkInternalApi::class)
private fun streamingTool(name: String, onRun: suspend () -> Any): BaseTool =
  object : BaseTool(name, "A tool.") {
    override val isStreaming = true

    override fun declaration() = FunctionDeclaration(name, description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = onRun()
  }

/** Whether [event] records a stream the run stopped, not an answer the stream's call gave. */
private fun isStopRecord(event: Event): Boolean =
  event.customMetadata?.get(OUT_OF_TURN_ANSWER_KEY) == true &&
    event.functionResponses().any { it.response["status"].toString().contains("stopped") }

/** A task agent that books trips, run live on [model]. */
private fun booker(model: LiveNodeModel) =
  LlmAgent(name = "booker", model = model, description = "Books trips.", mode = AgentMode.TASK)

/** A chat agent on [model] that delegates to [tasks] and calls [tools]. */
private fun planner(
  model: LiveNodeModel,
  vararg tasks: LlmAgent,
  tools: List<BaseTool> = listOf(),
) =
  LlmAgent(
    name = "planner",
    model = model,
    subAgents = tasks.toList(),
    tools = tools,
    mode = AgentMode.CHAT,
  )

/**
 * Runs [workflow] live as an app's root on [queue] with [runConfig], [sessionService] and
 * [artifactService], resumable if [resumable], handing each event to [onEvent] as the caller
 * receives it. A run that never ends fails.
 */
private suspend fun runLiveWorkflow(
  workflow: Workflow,
  queue: LiveRequestQueue,
  runConfig: RunConfig? = null,
  resumable: Boolean = false,
  sessionService: SessionService = InMemorySessionService(),
  artifactService: ArtifactService = InMemoryArtifactService(),
  plugins: List<Plugin> = emptyList(),
  onEvent: (Event) -> Unit = {},
): List<Event> {
  val resumability = ResumabilityConfig(isResumable = true).takeIf { resumable }
  val app =
    App(appName = "app", rootNode = workflow, resumabilityConfig = resumability, plugins = plugins)
  val runner =
    InMemoryRunner(app = app, sessionService = sessionService, artifactService = artifactService)
  return withTimeout(30.seconds) {
    runner.runLive("user", "live", queue, runConfig).onEach(onEvent).toList()
  }
}

/**
 * Runs [workflow] live on [queue] and [sessions] until the caller stops at the first event that
 * carries [author]'s output.
 */
private suspend fun runLiveUntilTheOutputOf(
  author: String,
  workflow: Workflow,
  queue: LiveRequestQueue,
  sessions: SessionService,
) {
  val runner =
    InMemoryRunner(
      app = App(appName = "app", rootNode = workflow),
      sessionService = sessions,
      artifactService = InMemoryArtifactService(),
    )
  val unused =
    withTimeout(30.seconds) {
      runner.runLive("user", "live", queue).first { it.author == author && it.output != null }
    }
}

/** A single-turn helper whose long-running `approve` call pauses it, and so its caller's node. */
private fun pausingHelper() =
  LlmAgent(
    name = "helper",
    description = "Checks.",
    mode = AgentMode.SINGLE_TURN,
    model = DummyModel("helper") { flowOf(modelFunctionCallResponse("approve", id = "a1")) },
    tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
  )

/**
 * [tool] declared non-blocking, so a live run calls it in the background; [around] runs its body.
 */
private fun nonBlocking(
  tool: BaseTool,
  onPrepare: suspend () -> Unit = {},
  around: suspend (body: suspend () -> Any) -> Any = { body -> body() },
): BaseTool =
  object : BaseTool(tool.name, tool.description) {
    override val behavior = Behavior.NON_BLOCKING

    override fun declaration() = tool.declaration()

    override suspend fun processLlmRequest(
      toolContext: ToolContext,
      llmRequest: LlmRequest,
    ): LlmRequest {
      onPrepare()
      return super.processLlmRequest(toolContext, llmRequest)
    }

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = around {
      tool.run(context, args)
    }
  }

/**
 * A node that starts [task] with runNode on its own input, the task's output standing as its own,
 * timing out after [timeout] when set.
 */
private fun started(task: LlmAgent, timeout: Duration? = null): Node =
  node<Any?, Any?>(
    "start_${task.name}",
    rerunOnResume = true,
    config = NodeConfig(timeout = timeout),
  ) { context, input ->
    context.runNode(task, nodeInput = input, useAsOutput = true)
  }

/**
 * A plugin that keeps the runner waiting on the first event [holds] picks until another event
 * reaches the plugins, which is the round storing what it still held after its node was cancelled.
 */
private class HoldingPlugin(private val holds: (Event) -> Boolean) : Plugin {
  override val name = "holding"
  private val holding = CompletableDeferred<Unit>()
  private val released = CompletableDeferred<Unit>()

  /** Whether another event ended the wait, so the round stored while the runner still waited. */
  var releasedByTheRound = false
    private set

  override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
    if (holds(event) && holding.complete(Unit)) {
      releasedByTheRound = withTimeoutOrNull(10.seconds) { released.await() } != null
    } else if (holding.isCompleted) {
      released.complete(Unit)
    }
    return event
  }
}

/** A model message that calls `lookup` and delegates `booker` in one step, after [prefix]. */
private fun lookupAndBookStep(vararg prefix: Part) =
  Content(
    role = Role.MODEL,
    parts =
      prefix.toList() +
        Part(functionCall = FunctionCall("lookup", emptyMap())) +
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
  )

/** A chat agent on [turns] that runs `lookup` ([onLookup]) and delegates to a `booker` task. */
private fun plannerCallingLookupAndBooker(
  turns: List<List<Content>> = listOf(listOf(lookupAndBookStep())),
  completesTurns: Boolean = true,
  log: MutableList<String> = mutableListOf(),
  onLookup: suspend () -> Any = { mapOf("weather" to "sunny") },
): LlmAgent {
  val task = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log = log)
  return LlmAgent(
    name = "planner",
    model = LiveNodeModel("planner", turns, log = log, completesTurns = completesTurns),
    subAgents = listOf(booker(task)),
    tools = listOf(DummyTool("lookup") { _, _ -> onLookup() }),
    mode = AgentMode.CHAT,
  )
}

/**
 * Runs [root] with [opening] and `saveLiveBlob = true`, cancelling it via a sibling failure once
 * its round-end audio save starts, and returns the stored session events.
 */
private suspend fun runCancelledDuringRoundEndSave(
  root: Node,
  opening: String,
  answerSpeechOf: String? = null,
): List<Event> {
  val saving = CompletableDeferred<Unit>()
  val slowStore = SaveHookArtifactService {
    saving.complete(Unit)
    delay(500)
  }
  val failing =
    node<Any?, Any?>("failing") { _, _ ->
      saving.await()
      error("sibling failed")
    }
  val sessions = InMemorySessionService()
  val queue = LiveRequestQueue().apply { sendContent(userMessage(opening)) }
  val unused =
    assertFailsWith<IllegalStateException> {
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, root), Edge(Start, failing))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        sessionService = sessions,
        artifactService = slowStore,
      ) { event ->
        if (event.author == answerSpeechOf && event.hasAudio()) {
          queue.sendContent(userMessage("go on"))
        }
      }
    }
  return checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
}

/** A live `writer` task that speaks, then finishes before its turn completes. */
private fun writerFinishingAfterSpeech(outputSchema: Schema? = null, timeout: Duration? = null) =
  started(
    LlmAgent(
      name = "writer",
      model =
        LiveNodeModel(
          "writer",
          listOf(listOf(audio(), finishTask("result" to "memo"))),
          completesTurns = false,
        ),
      mode = AgentMode.TASK,
      outputSchema = outputSchema,
      outputKey = "draft",
    ),
    timeout = timeout,
  )

/**
 * Runs the chat [chat] builds on its sub-agents, which hands off to `support` beside delegating to
 * a `booker` task, live from a node until support talks, logging every connect and close to [log].
 */
private suspend fun runCallbackHandoffBesideATask(
  log: MutableList<String>,
  chat: (subAgents: List<LlmAgent>) -> LlmAgent,
): List<Event> {
  val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
  val supportModel = LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))), log)
  val support = LlmAgent(name = "support", model = supportModel, description = "Helps.")
  val planner = chat(listOf(booker(taskModel), support))
  val queue = LiveRequestQueue()
  queue.sendContent(userMessage("plan a trip"))
  return runLiveWorkflow(
    Workflow("wf", listOf(Edge(Start, started(planner)))),
    queue,
    resumable = true,
  ) { event ->
    if (event.contentText() == "Hi, support.") queue.close()
  }
}

/**
 * Asserts the chat's task ran first and the chat then handed over to support without reconnecting,
 * ending its own run only after the task answered.
 */
private fun assertHandsOverAfterTheTask(events: List<Event>, log: List<String>) {
  assertEquals(
    listOf(
      "planner connect",
      "planner close",
      "booker connect",
      "booker close",
      "support connect",
      "support close",
    ),
    log,
  )
  // So a resume before the task answered still answers it.
  val answered = events.indexOfFirst { e -> e.functionResponses().any { it.name == "booker" } }
  val ended = events.indexOfFirst { it.author == "planner" && it.actions.endOfAgent }
  assertTrue(answered in 0 until ended)
}

/** Retries once with no delay so tests never wait on backoff. */
private val RETRY_ONCE = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)

/**
 * A live model whose first connect fails, simulating an unavailable endpoint; later connects go to
 * [model].
 */
private class FailsFirstConnect(private val model: Model) : Model by model {
  var connects = 0
    private set

  override suspend fun connect(request: LlmRequest): LiveConnection {
    connects++
    if (connects == 1) throw IllegalStateException("unavailable")
    return model.connect(request)
  }
}

/** Covers agent nodes of a live workflow run: which run live, and how they share the input. */
class WorkflowLiveTest {

  @Test
  fun taskNode_startedByRunNode_runsLiveAndHandsItsFinishArgumentsOn() = runBlocking {
    // Arrange: the task asks once, then finishes on the user's second message.
    val model =
      LiveNodeModel(
        "writer",
        listOf(listOf(modelMessage("Which topic?"), finishTask("result" to "memo"))),
      )
    val writer = started(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    queue.sendContent(userMessage("about live"))

    // Act: the queue stays open, so only the task's finish ends the node.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, writer), Edge(writer, CaptureInput("capture")))),
        queue,
      )

    assertEquals(
      listOf(mapOf("result" to "memo"), mapOf("received" to mapOf("result" to "memo"))),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("write", "about live"), model.connections.single().receivedTexts())
    assertTrue(model.connections.single().closed)
  }

  @Test
  fun taskNode_startedByRunNode_finishTaskOutsideTheEnum_answersAnErrorAndTheModelRetries() =
    runBlocking {
      // Arrange: the output takes only YES or NO, and the first finish_task sends MAYBE.
      val schema =
        Schema(
          type = Type.OBJECT,
          properties = mapOf("answer" to Schema(type = Type.STRING, enum = listOf("YES", "NO"))),
          required = listOf("answer"),
        )
      val model =
        LiveNodeModel(
          "confirm",
          listOf(listOf(finishTask("answer" to "MAYBE"), finishTask("answer" to "YES"))),
        )
      val confirm =
        started(
          LlmAgent(name = "confirm", model = model, outputSchema = schema, mode = AgentMode.TASK)
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("confirm"))

      val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, confirm))), queue)

      // Assert: the model hears the rule but not its value, and the node ends with the retry.
      val error =
        model.connections.single().receivedResponses().single().response["error"] as String
      assertContains(error, "not one of the schema's enum values")
      assertFalse("MAYBE" in error)
      assertEquals(mapOf("answer" to "YES"), events.mapNotNull { it.output }.single())
    }

  @Test
  fun taskNode_startedByRunNode_answersOnlyAFailedFinishTaskThroughTheQueue() = runBlocking {
    // Arrange: the first finish_task lacks `result`, so the model gets an error and retries.
    val model =
      LiveNodeModel("writer", listOf(listOf(finishTask(), finishTask("result" to "memo"))))
    val writer = started(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, writer))), queue)

    // Assert: the model got only the error, and the success answer is not left in the queue.
    val answers = model.connections.single().receivedResponses()
    assertEquals(listOf("finish_task"), answers.map { it.name })
    assertContains(answers.single().response["error"].toString(), "validation errors")
    assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
    queue.close()
    assertNull(queue.receiveRequest())
  }

  @Test
  fun taskNode_startedByRunNode_toolThrows_answersTheModelWithAnErrorAndFinishes() = runBlocking {
    // Arrange: the task calls a tool that throws, then finishes once it hears the error.
    val model =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelFunctionCall("check_calendar", id = "c1"), finishTask("result" to "x"))),
      )
    val calendar =
      DummyTool(name = "check_calendar", declares = true) { _, _ ->
        throw RuntimeException("calendar unavailable")
      }
    val task =
      LlmAgent(name = "booker", model = model, mode = AgentMode.TASK, tools = listOf(calendar))
    val sessionService = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(task)))),
        queue,
        sessionService = sessionService,
      )

    // Assert: the model heard the error, the task finished, and the call kept its answer.
    val error = mapOf("error" to "Invoking `check_calendar()` failed with an internal error.")
    val heard = model.connections.single().receivedResponses()
    assertEquals(listOf("c1" to error), heard.map { it.id to it.response })
    assertEquals(mapOf("result" to "x"), events.mapNotNull { it.output }.single())
    val stored = assertNotNull(sessionService.getSession(SessionKey("app", "user", "live"))).events
    val calls = stored.flatMap { it.functionCalls() }.filter { it.name == "check_calendar" }
    val answers = stored.flatMap { it.functionResponses() }.filter { it.name == "check_calendar" }
    assertEquals(listOf("c1"), calls.map { it.id })
    assertEquals(listOf("c1" to error), answers.map { it.id to it.response })
  }

  @Test
  fun taskNode_startedByRunNode_reconnectInsideItsRound_hearsTheUsersEarlierTurns() = runBlocking {
    // Arrange: the server sends a go-away right after the task's question, so the task reconnects.
    val log = mutableListOf<String>()
    val model =
      LiveNodeModel(
        "writer",
        listOf(
          listOf(modelMessage("Which topic?"), GO_AWAY),
          listOf(finishTask("result" to "memo")),
        ),
        log = log,
      )
    val writer = started(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act: the caller answers the question, which only the reconnected task can answer.
    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, writer))), queue) { event ->
        if (event.contentText() == "Which topic?") queue.sendContent(userMessage("about live"))
      }

    // Assert: the new session's history keeps the task's own user turn, as its scope does.
    assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
    assertEquals(listOf("writer connect", "writer close", "writer connect", "writer close"), log)
    assertEquals(
      listOf("write", "Which topic?", "about live"),
      model.connections[1].receivedTexts(),
    )
  }

  @Test
  fun taskNode_startedByRunNode_storesItsStreamsFinalAnswersInItsOwnScope() = runBlocking {
    val model =
      LiveNodeModel(
        "writer",
        listOf(listOf(modelFunctionCall("monitor", emptyMap()), finishTask("result" to "memo"))),
      )
    val monitor = DummyTool("monitor") { _, _ -> flow<String> { awaitCancellation() } }
    val writer =
      LlmAgent(name = "writer", model = model, tools = listOf(monitor), mode = AgentMode.TASK)
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(writer)))),
        queue,
        sessionService = sessions,
      )

    // Assert: the stopped stream's answer is in the task's scope, where its call is.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    val call = stored.single { event -> event.functionCalls().any { it.name == "monitor" } }
    val finalAnswer = stored.single(::isStopRecord)
    assertNotNull(call.isolationScope)
    assertEquals(call.isolationScope, finalAnswer.isolationScope)
    // The caller receives the answer too, not only the session.
    assertEquals(listOf(finalAnswer.id), events.filter(::isStopRecord).map { it.id })
  }

  @Test
  fun taskNode_startedByRunNode_finishingWithABackgroundCallRunning_stopsTheCallAndFinishes() =
    runBlocking {
      // Arrange: the task calls a tool that never answers, beside its finish_task.
      val stopped = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          try {
            awaitCancellation()
          } finally {
            stopped.complete(Unit)
          }
        }
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap())),
          Part(functionCall = FunctionCall("finish_task", mapOf("result" to "memo"))),
        )
      val writer =
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", listOf(listOf(turn))),
          tools = listOf(lookup),
          mode = AgentMode.TASK,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(writer)))), queue)

      // Assert: the round's end stopped the call, and the task still finished.
      assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
      assertTrue(stopped.isCompleted)
    }

  @Test
  fun taskNode_startedByRunNode_finishingWithASilentCallRunning_stopsTheCallAndFinishes() =
    runBlocking {
      // Arrange: pins what finish_task's instruction promises; SILENT alone runs the call in the
      // background.
      val stopped = CompletableDeferred<Unit>()
      val log =
        object : BaseTool("log_call", "Logs the call.") {
          override val responseScheduling = FunctionResponseScheduling.SILENT

          override fun declaration() = FunctionDeclaration(name, description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            try {
              awaitCancellation()
            } finally {
              stopped.complete(Unit)
            }
          }
        }
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("log_call", emptyMap())),
          Part(functionCall = FunctionCall("finish_task", mapOf("result" to "memo"))),
        )
      val writer =
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", listOf(listOf(turn))),
          tools = listOf(log),
          mode = AgentMode.TASK,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(writer)))), queue)

      // Assert: the silent call was stopped, and the task still finished.
      assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
      assertTrue(stopped.isCompleted)
    }

  @Test
  fun taskNode_startedByRunNode_freshRestartWhileABackgroundCallRuns_keepsTheCall() {
    runBlocking {
      // Arrange: a go-away with no handle follows the call, so the task restarts while it runs.
      val model =
        LiveNodeModel(
          "writer",
          listOf(
            listOf(modelFunctionCall("lookup", id = "b1"), GO_AWAY),
            listOf(finishTask("result" to "memo")),
          ),
        )
      val lookup =
        nonBlockingTool("lookup") {
          model.reconnected.await()
          "found"
        }
      val writer =
        LlmAgent(name = "writer", model = model, tools = listOf(lookup), mode = AgentMode.TASK)
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(writer)))), queue)

      // Assert: the new session opened with the running call, which its answer then paired.
      assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
      val history = model.requests[1].contents.flatMap { it.parts }
      assertEquals(listOf("lookup"), history.mapNotNull { it.functionCall?.name })
      assertEquals(listOf("lookup"), model.connections[1].receivedResponses().map { it.name })
    }
  }

  @Test
  fun taskNode_startedByRunNode_finishingResumably_doesNotEndAsAHandoff() = runBlocking {
    val model = LiveNodeModel("writer", listOf(listOf(finishTask("result" to "memo"))))
    val writer = started(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, writer))), queue, resumable = true)

    // Assert: only a handoff ends the agent's run early for a resume.
    assertEquals(listOf(mapOf("result" to "memo")), events.mapNotNull { it.output })
    assertEquals(0, events.count { it.author == "writer" && it.actions.endOfAgent })
  }

  @Test
  fun taskNode_startedByRunNode_callerStopsAtTheFirstStoppedStream_storesTheOthers() = runBlocking {
    // Arrange: one response starts two streams and finishes the task, which stops both.
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("first_monitor", emptyMap())),
        Part(functionCall = FunctionCall("second_monitor", emptyMap())),
        Part(functionCall = FunctionCall("finish_task", mapOf("result" to "memo"))),
      )
    val monitors =
      listOf("first_monitor", "second_monitor").map { name ->
        DummyTool(name) { _, _ -> flow<String> { awaitCancellation() } }
      }
    val writer =
      LlmAgent(
        name = "writer",
        model = LiveNodeModel("writer", listOf(listOf(turn))),
        tools = monitors,
        mode = AgentMode.TASK,
      )
    val sessions = InMemorySessionService()
    val app = App(appName = "app", rootNode = Workflow("wf", listOf(Edge(Start, started(writer)))))
    val runner = InMemoryRunner(app = app, sessionService = sessions)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act: the caller stops collecting at the first stopped stream's answer.
    val unused =
      withTimeout(30.seconds) { runner.runLive("user", "live", queue).first(::isStopRecord) }

    // Assert: both streams are still recorded as stopped.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    val records = stored.filter(::isStopRecord)
    assertEquals(
      listOf("first_monitor", "second_monitor"),
      records.flatMap { it.functionResponses() }.map { it.name }.sorted(),
    )
  }

  @Test
  fun taskNode_startedByRunNode_failingAfterTheUserSpoke_failsAsTheTask() = runBlocking {
    // Arrange: the task hears the user, then its connection goes away and cannot reopen.
    val model = LiveNodeModel("writer", listOf(listOf(heard("hello"), GO_AWAY)))
    val writer = started(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    val errors = mutableListOf<Event>()

    val failure =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, writer))), queue) { event ->
          if (event.errorCode != null) errors += event
        }
      }

    assertContains(failure.message.orEmpty(), "connected unscripted")
    assertEquals(listOf("writer"), errors.map { it.author })
  }

  @Test
  fun taskNode_startedByRunNode_failingBeforeItsFirstEvent_failsAsTheTask() = runBlocking {
    val writer =
      started(
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", emptyList()),
          mode = AgentMode.TASK,
        )
      )
    val errors = mutableListOf<Event>()

    val failure =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, writer))), LiveRequestQueue()) { event ->
          if (event.errorCode != null) errors += event
        }
      }

    assertContains(failure.message.orEmpty(), "connected unscripted")
    assertEquals(listOf("writer"), errors.map { it.author })
  }

  @Test
  fun taskNodes_startedByRunNode_inputSentOnTheFirstTasksOutputReachesTheSecond() = runBlocking {
    // Arrange: the second task opens on the first task's output, then reads the caller's input.
    val firstModel = LiveNodeModel("first", listOf(ackThenFinish("first start", result = "first")))
    val secondModel =
      LiveNodeModel(
        "second",
        listOf(ackThenFinish("opening turn", "second start", result = "second")),
      )
    val first = started(LlmAgent(name = "first", model = firstModel, mode = AgentMode.TASK))
    val second = started(LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first start"))
    queue.sendContent(userMessage("first end"))

    // Act: the caller sends the next messages as soon as it sees the first task finish.
    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, first), Edge(first, second))), queue) {
        event ->
        if (event.output == mapOf("result" to "first")) {
          queue.sendContent(userMessage("second start"))
          queue.sendContent(userMessage("second end"))
        }
      }

    assertEquals(
      listOf("first start", "first end"),
      firstModel.connections.single().receivedTexts(),
    )
    assertEquals(
      listOf("""{"result":"first"}""", "second start", "second end"),
      secondModel.connections.single().receivedTexts(),
    )
    assertEquals(mapOf("result" to "second"), events.mapNotNull { it.output }.last())
  }

  @Test
  fun taskNodes_startedByRunNode_withACallersHandle_onlyTheFirstSessionResumesIt() = runBlocking {
    // Arrange: the first task finishes on the user's input, the second on its opening turn.
    val firstModel = LiveNodeModel("first", listOf(listOf(finishTask("result" to "a"))))
    val secondModel = LiveNodeModel("second", listOf(listOf(finishTask("result" to "b"))))
    val first = started(LlmAgent(name = "first", model = firstModel, mode = AgentMode.TASK))
    val second = started(LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("go"))
    val handle = SessionResumptionConfig(handle = "h-1")

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, first), Edge(first, second))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(sessionResumption = handle)),
      )

    // Assert: the second task starts a new session, so it is sent its opening turn and finishes.
    val sessions = listOf(firstModel.requests.single(), secondModel.requests.single())
    assertEquals(
      listOf("h-1", null),
      sessions.map { it.liveConnectConfig.sessionResumption?.handle },
    )
    assertEquals(
      listOf(mapOf("result" to "a"), mapOf("result" to "b")),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_startedByRunNode_streamCalledWithFinishTask_isRecordedAsStopped() = runBlocking {
    val stored = runStreamWithClosingCall(FunctionCall("finish_task", mapOf("result" to "memo")))

    assertContains(lastMonitorAnswer(stored), "stopped streaming")
    // The record follows the finish_task answer, and a later reader still finds the task finished.
    val scope = checkNotNull(stored.single { FinishTaskTool.isTerminalResponse(it) }.isolationScope)
    val delegation = FunctionCall(name = "writer", id = scope)
    assertFalse(taskWaitsInAnotherInvocation(stored, delegation, invocationId = "later"))
  }

  @Test
  fun taskNode_startedByRunNode_streamCalledWithATransfer_isRecordedAsStopped() = runBlocking {
    val transfer = FunctionCall("transfer_to_agent", mapOf("agent_name" to "helper"))

    val stored = runStreamWithClosingCall(transfer)

    assertContains(lastMonitorAnswer(stored), "stopped streaming")
  }

  /**
   * Runs a live task that starts the streaming tool `monitor` in the same response as
   * [closingCall], which ends its run, and returns the stored session events.
   */
  private suspend fun runStreamWithClosingCall(closingCall: FunctionCall): List<Event> {
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("monitor", emptyMap())),
        Part(functionCall = closingCall),
      )
    val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))))
    val writer =
      LlmAgent(
        name = "writer",
        model = LiveNodeModel("writer", listOf(listOf(turn))),
        tools = listOf(streamingTool("monitor") { flow<String> { awaitCancellation() } }),
        subAgents = listOf(LlmAgent(name = "helper", model = helperModel, description = "Helps.")),
        mode = AgentMode.TASK,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(writer)))),
        queue,
        sessionService = sessions,
      ) { event ->
        if (event.contentText() == "helped") queue.close()
      }

    return checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
  }

  /** The status of the last answer [events] give the `monitor` call. */
  private fun lastMonitorAnswer(events: List<Event>): String =
    events
      .flatMap { it.functionResponses() }
      .last { it.name == "monitor" }
      .response["status"]
      .toString()

  @Test
  fun taskNode_startedByRunNode_connectionLostWithAStreamRunning_recordsTheStreamAsStopped() =
    runBlocking {
      // Arrange: the task starts a stream, then its connection goes away and cannot reopen.
      val turn = modelMessage(Part(functionCall = FunctionCall("monitor", emptyMap())))
      val writer =
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", listOf(listOf(turn, GO_AWAY))),
          tools = listOf(DummyTool("monitor") { _, _ -> flow<String> { awaitCancellation() } }),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val workflow = Workflow("wf", listOf(Edge(Start, started(writer))))
      val failure =
        assertFailsWith<IllegalStateException> {
          runLiveWorkflow(workflow, queue, sessionService = sessions)
        }

      assertContains(failure.message.orEmpty(), "connected unscripted")
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertContains(lastMonitorAnswer(stored), "stopped streaming")
      // Written straight to the session, the answer still carries the task's scope, as its call
      // does.
      val call = stored.single { event -> event.functionCalls().any { it.name == "monitor" } }
      val finalAnswer = stored.single(::isStopRecord)
      assertNotNull(call.isolationScope)
      assertEquals(call.isolationScope, finalAnswer.isolationScope)
    }

  @Test
  fun taskNode_startedByRunNode_connectionLostWithAStreamRunning_storesTheStopInItsNode() =
    runBlocking {
      // Arrange: as above, the task's connection goes away for good while its stream runs.
      val turn = modelMessage(Part(functionCall = FunctionCall("monitor", emptyMap())))
      val writer =
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", listOf(listOf(turn, GO_AWAY))),
          tools = listOf(DummyTool("monitor") { _, _ -> flow<String> { awaitCancellation() } }),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      // Act:
      val unused =
        assertFailsWith<IllegalStateException> {
          runLiveWorkflow(
            Workflow("wf", listOf(Edge(Start, started(writer)))),
            queue,
            sessionService = sessions,
          )
        }

      // Assert: the failed round stores the stop under the task's node, where its call is.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      val call = stored.single { event -> event.functionCalls().any { it.name == "monitor" } }
      val stop = stored.single(::isStopRecord)
      val path = assertNotNull(call.nodeInfo?.path)
      assertEquals(path, stop.nodeInfo?.path)
    }

  @Test
  fun taskNode_startedByRunNode_callbackTransferOnAPartialResponse_storesTheHandoff() =
    runBlocking {
      val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))))
      val handOff = AfterModelCallback { context, response ->
        context.actions.transferToAgent = "helper"
        response
      }
      val writer =
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", listOf(listOf(spoke("Let me")))),
          subAgents =
            listOf(LlmAgent(name = "helper", model = helperModel, description = "Helps.")),
          afterModelCallbacks = listOf(handOff),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val unused =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(writer)))),
          queue,
          sessionService = sessions,
        ) { event ->
          if (event.contentText() == "helped") queue.close()
        }

      // Assert: the handoff is stored, as a resumed run needs it to see that the task ended.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertTrue(stored.any { it.author == "writer" && it.actions.transferToAgent == "helper" })
    }

  @Test
  fun taskNodes_startedByRunNode_afterACaughtFailure_theNextOneStillConnects() = runBlocking {
    // Arrange: the first task cannot connect, and its caller goes on to a second task.
    val failing =
      LlmAgent(
        name = "failing",
        model = LiveNodeModel("failing", emptyList()),
        mode = AgentMode.TASK,
      )
    val writerModel = LiveNodeModel("writer", listOf(listOf(finishTask("result" to "memo"))))
    val writer = LlmAgent(name = "writer", model = writerModel, mode = AgentMode.TASK)
    var failure: Throwable? = null
    val starter =
      node<Any?, Any?>("starter", rerunOnResume = true) { context, _ ->
        failure = runCatching { context.runNode(failing) }.exceptionOrNull()
        context.runNode(writer, nodeInput = "write")
      }

    val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, starter))), LiveRequestQueue())

    // Assert: the failed task gave up the run, so the second one, on the same caller, connected.
    assertNotNull(failure)
    assertEquals(1, writerModel.connections.size)
    assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.first())
  }

  @Test
  fun taskNodes_startedByRunNode_aroundAPlainNode_eachReadsOnlyItsOwnInput() = runBlocking {
    // Arrange: each task acknowledges every input but its last, and finishes on the last.
    val log = mutableListOf<String>()
    val firstModel =
      LiveNodeModel("first", listOf(ackThenFinish("first start", result = "first")), log = log)
    val secondModel =
      LiveNodeModel(
        "second",
        listOf(ackThenFinish("plain", "second start", result = "second")),
        log = log,
      )
    var plainInput: Any? = null
    val plain =
      node<Any?, String>("plain") { _, input ->
        plainInput = input
        "plain"
      }
    val first = started(LlmAgent(name = "first", model = firstModel, mode = AgentMode.TASK))
    val second = started(LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first start"))
    queue.sendContent(userMessage("first end"))

    // Act: the second task's messages are sent only once the plain node has run.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, first), Edge(first, plain), Edge(plain, second))),
        queue,
      ) { event ->
        if (event.output == "plain") {
          queue.sendContent(userMessage("second start"))
          queue.sendContent(userMessage("second end"))
        }
      }

    // Assert: the plain node's output is the second task's opening turn.
    assertEquals(
      listOf(mapOf("result" to "first"), "plain", mapOf("result" to "second")),
      events.mapNotNull { it.output },
    )
    assertEquals(mapOf("result" to "first"), plainInput)
    assertEquals(
      listOf("first start", "first end"),
      firstModel.connections.single().receivedTexts(),
    )
    assertEquals(
      listOf("plain", "second start", "second end"),
      secondModel.connections.single().receivedTexts(),
    )
    assertEquals(listOf("first connect", "first close", "second connect", "second close"), log)
    assertEquals(
      listOf("Acknowledged: first start", "Acknowledged: plain", "Acknowledged: second start"),
      events.replies(),
    )
  }

  @Test
  fun taskNodes_startedByRunNode_withSaveLiveBlob_eachRecordsOnlyItsOwnRecordings() = runBlocking {
    // Arrange: the first task ends before its turn completes, leaving the audio and frame unsaved.
    val firstModel =
      LiveNodeModel(
        "first",
        listOf(listOf(audio(), finishTask("result" to "a"))),
        completesTurns = false,
      )
    val secondModel = LiveNodeModel("second", listOf(listOf(audio(), finishTask("result" to "b"))))
    val firstTask =
      LlmAgent(name = "first", model = firstModel, mode = AgentMode.TASK, outputKey = "first_out")
    val first = started(firstTask)
    val second = started(LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("speak"))

    // Act: the caller answers the first task's speech with a frame and voice, the second's by text.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, first), Edge(first, second))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
      ) { event ->
        if (event.hasAudio()) {
          when (event.author) {
            "first" -> {
              queue.sendRealtime(RealtimeInput.Video(Blob("image/jpeg", data = ByteArray(4))))
              queue.sendRealtime(RealtimeInput.Audio(Blob("audio/pcm", data = ByteArray(8))))
            }
            "second" -> queue.sendContent(userMessage("go on"))
          }
        }
      }

    // Assert: the user's recordings and the first task's audio are saved apart from the second's.
    val recordings = events.recordings()
    assertEquals(listOf("user", "first", "user", "second"), recordings.map { it.author })
    assertEquals("application/zip", recordings[2].content?.parts?.single()?.fileData?.mimeType)
    // The first task's finish stays its last event, so the task still reads as finished, and it
    // carries the task's output write.
    val firstScope = events.first { it.author == "first" }.isolationScope
    val last = events.last { it.isolationScope == firstScope }
    assertEquals(listOf("finish_task"), last.functionResponses().map { it.name })
    assertEquals(listOf(last), events.filter { "first_out" in it.actions.stateDelta })
  }

  @Test
  fun taskNode_startedByRunNode_storeHangsOnTheModelsRecording_keepsTheUsersRecording() =
    runBlocking {
      // Arrange: both sides' audio is left unsaved at the task's end, and the model's save hangs.
      val model =
        LiveNodeModel(
          "writer",
          listOf(listOf(audio(), finishTask("result" to "memo"))),
          completesTurns = false,
        )
      val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
      // The user's recording saves first; the model's, second, never finishes.
      val hangsOnTheModelsAudio = SaveHookArtifactService {
        if (it == 1) withContext(NonCancellable) { delay(60.seconds) }
      }
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      // Act: the caller answers the task's speech by voice, and the task then finishes.
      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(writer)))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = hangsOnTheModelsAudio,
        ) { event ->
          if (event.hasAudio()) {
            queue.sendRealtime(RealtimeInput.Audio(Blob("audio/pcm", data = ByteArray(8))))
          }
        }

      assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
      assertEquals(listOf("user"), events.recordings().map { it.author })
    }

  @Test
  fun taskNode_startedByRunNode_finishesWhileATurnsRecordingSaves_keepsTheRecording() =
    runBlocking {
      // Arrange: the task's turn completes and saves its audio slowly; the caller's reply draws
      // finish_task, which ends the round while that save still runs.
      val model = LiveNodeModel("writer", listOf(listOf(audio(), finishTask("result" to "memo"))))
      val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
      val slowStore = SaveHookArtifactService { delay(200) }
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(writer)))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = slowStore,
        ) { event ->
          if (event.hasAudio()) queue.sendContent(userMessage("done"))
        }

      // Assert: the recording is out once, authored by the task, and the finish is still last.
      assertEquals(listOf("writer"), events.recordings().map { it.author })
      val scope = events.first { it.author == "writer" }.isolationScope
      assertEquals(
        listOf("finish_task"),
        events.last { it.isolationScope == scope }.functionResponses().map { it.name },
      )
    }

  @Test
  fun taskNode_finishesWhileItsBargeInRecordingSaves_keepsTheInterruptedAudioOnce() = runBlocking {
    // Arrange: the task's speech is cut off, and the barge-in saves both chunks slowly; the
    // caller's reply draws finish_task, which ends the round while that save still runs.
    val script = listOf(audio(1), interrupted(audio(2)), finishTask("result" to "memo"))
    val model = LiveNodeModel("writer", listOf(script), completesTurns = false)
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val slowStore = SaveHookArtifactService { delay(200) }
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(writer)))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = slowStore,
      ) { event ->
        if (event.hasAudio()) queue.sendContent(userMessage("go on"))
      }

    // Assert: finish_task ended the task, and one recording, by the task, holds both chunks.
    assertEquals(mapOf("result" to "memo"), events.mapNotNull { it.output }.single())
    val recording = events.recordings().single()
    assertEquals("writer", recording.author)
    assertEquals(
      List<Byte>(8) { 1 } + List<Byte>(8) { 2 },
      slowStore.storedBytes(recording, SessionKey("app", "user", "live"))?.toList(),
    )
  }

  @Test
  fun taskNode_cancelledWithAStreamAndAudio_storesThemInItsScopeWithTheRunsMetadata() =
    runBlocking {
      // Arrange: the task speaks and starts a stream; a sibling node then fails, cancelling it.
      val streaming = CompletableDeferred<Unit>()
      val script = listOf(audio(), modelFunctionCall("monitor", emptyMap()))
      val writer =
        LlmAgent(
          name = "writer",
          model = LiveNodeModel("writer", listOf(script), completesTurns = false),
          tools =
            listOf(
              DummyTool("monitor") { _, _ ->
                flow<String> {
                  streaming.complete(Unit)
                  awaitCancellation()
                }
              }
            ),
          mode = AgentMode.TASK,
        )
      val failing =
        node<Any?, Any?>("failing") { _, _ ->
          streaming.await()
          error("sibling failed")
        }
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      // Act: answering the speech brings the call.
      val unused =
        assertFailsWith<IllegalStateException> {
          runLiveWorkflow(
            Workflow("wf", listOf(Edge(Start, started(writer)), Edge(Start, failing))),
            queue,
            runConfig =
              RunConfig(
                customMetadata = mapOf("tag" to "x"),
                live = LiveRunConfig(saveLiveBlob = true),
              ),
            sessionService = sessions,
            plugins = listOf(MarkingPlugin),
          ) { event ->
            if (event.author == "writer" && event.hasAudio()) {
              queue.sendContent(userMessage("go on"))
            }
          }
        }

      // Assert: the cancelled task's audio and stream ending are stored where its call is.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertContains(lastMonitorAnswer(stored), "stopped streaming")
      val callScope = stored.single { it.functionCalls().isNotEmpty() }.isolationScope
      assertNotNull(callScope)
      val recording = stored.recordings().single()
      assertEquals("writer", recording.author)
      assertEquals(callScope, recording.isolationScope)
      assertEquals("x", recording.customMetadata?.get("tag"))
      assertEquals(true, recording.customMetadata?.get(MarkingPlugin.KEY))
    }

  @Test
  fun taskNode_cancelledWhileItsRoundEndSaves_keepsTheRecording(): Unit = runBlocking {
    // Arrange: the task speaks without completing the turn, then finishes; its round's end saves
    // the audio slowly, and a sibling node fails during that save, cancelling the task.
    val script = listOf(audio(), finishTask("result" to "memo"))
    val model = LiveNodeModel("writer", listOf(script), completesTurns = false)
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val saving = CompletableDeferred<Unit>()
    val slowStore = SaveHookArtifactService {
      saving.complete(Unit)
      delay(500)
    }
    val failing =
      node<Any?, Any?>("failing") { _, _ ->
        saving.await()
        error("sibling failed")
      }
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act: answering the speech brings the finish.
    val unused =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(writer)), Edge(Start, failing))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          sessionService = sessions,
          artifactService = slowStore,
        ) { event ->
          if (event.author == "writer" && event.hasAudio()) queue.sendContent(userMessage("go on"))
        }
      }

    // Assert: the save the cancel cut into still lands, once, in the task's scope.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    val recording = stored.recordings().single()
    assertEquals("writer", recording.author)
    assertNotNull(recording.isolationScope)
  }

  @Test
  fun taskNode_cancelledWhileItsRoundEndSaves_storesItsFinishTaskAnswer(): Unit = runBlocking {
    val stored = runCancelledDuringRoundEndSave(writerFinishingAfterSpeech(), "write", "writer")

    // Assert: the stored finish_task call keeps its answer, so no call is left unanswered, and the
    // answer keeps the task's output, the nodes it is output for, and its `draft` write.
    assertEquals(listOf("call finish_task", "answer finish_task"), stored.functionSteps("writer"))
    val finish = stored.single { it.functionResponses().any { r -> r.name == "finish_task" } }
    assertEquals(mapOf("result" to "memo"), finish.output)
    assertEquals(
      listOf("wf@1/start_writer@1/writer@1", "wf@1/start_writer@1", "wf@1"),
      finish.nodeInfo?.outputFor,
    )
    assertEquals(mapOf("result" to "memo"), finish.actions.stateDelta["draft"])
  }

  @Test
  fun taskNode_cancelledWhileItsRoundEndSaves_storesItsOutputWithTheSchemaDefaults(): Unit =
    runBlocking {
      val schema =
        Schema(
          type = Type.OBJECT,
          properties =
            mapOf(
              "result" to Schema(type = Type.STRING),
              "tone" to Schema(type = Type.STRING, default = "plain"),
            ),
          required = listOf("result"),
        )
      val stored =
        runCancelledDuringRoundEndSave(writerFinishingAfterSpeech(schema), "write", "writer")

      // Assert: the stored output has the default filled, while the output key keeps raw args.
      val finish = stored.single { it.functionResponses().any { r -> r.name == "finish_task" } }
      assertEquals(mapOf("result" to "memo", "tone" to "plain"), finish.output)
      assertEquals(mapOf("result" to "memo"), finish.actions.stateDelta["draft"])
    }

  @Test
  fun taskNode_startedByRunNode_finishingWithAnUncheckedDefault_handsItOn() = runBlocking {
    // Arrange: the output schema's `count` defaults to a non-integer, which a default may be.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to Schema(type = Type.STRING),
            "count" to Schema(type = Type.INTEGER, default = "none"),
          ),
      )
    val model = LiveNodeModel("writer", listOf(listOf(finishTask("result" to "memo"))))
    val writer =
      LlmAgent(name = "writer", model = model, mode = AgentMode.TASK, outputSchema = schema)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act
    val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(writer)))), queue)

    // Assert: the default is filled once and left unchecked, as for any node's output.
    assertEquals(mapOf("result" to "memo", "count" to "none"), events.firstNotNullOf { it.output })
  }

  @Test
  fun taskNode_timingOutWhileAPluginHoldsItsRecording_storesTheRecordingOnce(): Unit = runBlocking {
    val writer = writerFinishingAfterSpeech(timeout = 500.milliseconds)
    val plugin = HoldingPlugin { it.content?.parts?.any { p -> p.fileData != null } == true }
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue().apply { sendContent(userMessage("write")) }

    val unused =
      assertFailsWith<NodeTimeoutException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, writer))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          sessionService = sessions,
          plugins = listOf(plugin),
        ) { event ->
          if (event.author == "writer" && event.hasAudio()) queue.sendContent(userMessage("go on"))
        }
      }

    // Assert: the recording the runner still held is stored once.
    assertTrue(plugin.releasedByTheRound)
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(1, stored.recordings().size)
  }

  @Test
  fun taskNode_cancelledWhileAnEarlierTurnsRecordingSaves_keepsTheRecording(): Unit = runBlocking {
    // Arrange: the task's turn completes and starts saving its audio slowly; a sibling node then
    // fails, cancelling the task while that save runs.
    val model = LiveNodeModel("writer", listOf(listOf(audio())))
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val saving = CompletableDeferred<Unit>()
    val slowStore = SaveHookArtifactService {
      saving.complete(Unit)
      delay(500)
    }
    val failing =
      node<Any?, Any?>("failing") { _, _ ->
        saving.await()
        error("sibling failed")
      }
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act:
    val unused =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(writer)), Edge(Start, failing))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          sessionService = sessions,
          artifactService = slowStore,
        )
      }

    // Assert: the earlier turn's recording is still stored, in the task's scope.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    val recording = stored.recordings().single()
    assertEquals("writer", recording.author)
    assertNotNull(recording.isolationScope)
  }

  @Test
  fun taskNode_startedByRunNode_failingAfterSpeaking_keepsItsAudioFromTheNextTask() = runBlocking {
    // Arrange: the first task speaks, then fails; the node goes on to a second task.
    val first =
      LlmAgent(
        name = "first",
        model = LiveNodeModel("first", listOf(listOf(audio(), GO_AWAY)), completesTurns = false),
        mode = AgentMode.TASK,
      )
    val second =
      LlmAgent(
        name = "second",
        model = LiveNodeModel("second", listOf(listOf(finishTask("result" to "done")))),
        mode = AgentMode.TASK,
      )
    val orchestrator =
      node<Any?, Any?>("orchestrator", rerunOnResume = true) { context, input ->
        try {
          context.runNode(first, nodeInput = input)
        } catch (e: DynamicNodeFailedException) {
          // The second task takes over.
        }
        context.runNode(second, nodeInput = "take over", useAsOutput = true)
      }
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act:
    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, orchestrator))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        sessionService = sessions,
      )

    // Assert: the failed task's audio is saved as its own, not as the second task's.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(listOf("first"), stored.recordings().map { it.author })
  }

  @Test
  fun taskNode_startedByRunNode_speaksAsItCallsATool_storesTheCallWithoutTheAudio() = runBlocking {
    // Arrange: one model frame carries both speech and a tool call, as Gemini Live can send.
    val speakingCall =
      Content(
        role = Role.MODEL,
        parts = audio().parts + Part(functionCall = FunctionCall("lookup", emptyMap(), id = "c1")),
      )
    val model =
      LiveNodeModel("writer", listOf(listOf(speakingCall, finishTask("result" to "memo"))))
    val writer =
      LlmAgent(
        name = "writer",
        model = model,
        tools = listOf(DummyTool("lookup") { _, _ -> "found" }),
        mode = AgentMode.TASK,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act:
    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(writer)))),
        queue,
        sessionService = sessions,
      )

    // Assert: the call is stored beside its answer, and the audio stays out of the session.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    val calls = stored.filter { it.author == "writer" }.flatMap { it.functionCalls() }
    assertEquals(listOf("lookup", "finish_task"), calls.map { it.name })
    val answers = stored.flatMap { it.functionResponses() }
    assertEquals(listOf("lookup", "finish_task"), answers.map { it.name })
    assertEquals(emptyList(), stored.filter { it.hasAudio() })
  }

  @Test
  fun taskNode_startedByRunNode_keepsItsLiveModelsAudioOutOfTheSession() = runBlocking {
    val model = LiveNodeModel("writer", listOf(listOf(audio(), finishTask("result" to "memo"))))
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act: the caller answers the task's speech, and the task then finishes.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(writer)))),
        queue,
        sessionService = sessions,
      ) { event ->
        if (event.hasAudio()) queue.sendContent(userMessage("done"))
      }

    // Assert: the caller hears the speech, but the session keeps it out, as for a live agent.
    assertTrue(events.any { it.hasAudio() })
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(emptyList(), stored.filter { it.hasAudio() })
  }

  @Test
  fun taskNode_startedByRunNode_callbackTransfersOnAPartialAudioFrame_recordsItsAudioOnly() =
    runBlocking {
      // Arrange: the model's only frame mixes speech text and audio, so it is partial.
      val partialAudioModel =
        object : Model {
          override val name = "writer"

          override suspend fun connect(request: LlmRequest): LiveConnection =
            object : SingleCollectorLiveConnection() {
              override fun responses(): Flow<LlmResponse> =
                flowOf(
                  LlmResponse(
                    content = audio(),
                    outputTranscription = Transcription(text = "hi", finished = false),
                    partial = true,
                  )
                )

              override suspend fun sendHistory(history: List<Content>) {}

              override suspend fun sendContent(content: Content, partial: Boolean) {}

              override suspend fun sendRealtime(input: RealtimeInput) {}

              override suspend fun closeSession() {}
            }

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {}
        }
      val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("ok"))))
      val helper = LlmAgent(name = "helper", model = helperModel, description = "Helps.")
      // A callback's transfer on that frame makes the round store it whole, as the handoff.
      val writer =
        LlmAgent(
          name = "writer",
          model = partialAudioModel,
          subAgents = listOf(helper),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { context, response ->
                context.actions.transferToAgent = "helper"
                response
              }
            ),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("go"))

      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(writer)))),
          queue,
          sessionService = sessions,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          resumable = true,
        ) { event ->
          if (event.contentText() == "ok") queue.close()
        }

      // Assert: the caller gets the whole handoff with its audio, which is recorded as an artifact
      // and kept out of the session.
      assertTrue(
        events.any { it.hasAudio() && !it.partial && it.actions.transferToAgent == "helper" }
      )
      assertEquals(listOf("writer"), events.recordings().map { it.author })
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(emptyList(), stored.filter { it.hasAudio() })
    }

  @Test
  fun taskNode_startedByRunNode_callbackTransfersOnAnAudioFrame_storesTheHandoffForAResume() =
    runBlocking {
      // Arrange: the model's only frame mixes speech text and audio, and a callback hands off on
      // it.
      var writerCalls = 0
      val audioModel =
        object : Model {
          override val name = "writer"

          override suspend fun connect(request: LlmRequest): LiveConnection {
            writerCalls++
            return object : SingleCollectorLiveConnection() {
              override fun responses(): Flow<LlmResponse> =
                flowOf(
                  LlmResponse(
                    content = audio(),
                    outputTranscription = Transcription(text = "hi", finished = false),
                    partial = true,
                  )
                )

              override suspend fun sendHistory(history: List<Content>) {}

              override suspend fun sendContent(content: Content, partial: Boolean) {}

              override suspend fun sendRealtime(input: RealtimeInput) {}

              override suspend fun closeSession() {}
            }
          }

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
            writerCalls++
            return flow {}
          }
        }
      val helper =
        LlmAgent(
          name = "helper",
          model = DummyModel("helper") { flowOf(LlmResponse(content = modelMessage("helped"))) },
          description = "Helps.",
        )
      val writer =
        LlmAgent(
          name = "writer",
          model = audioModel,
          subAgents = listOf(helper),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { context, response ->
                context.actions.transferToAgent = "helper"
                response
              }
            ),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val app =
        App(
          appName = "app",
          rootNode = Workflow("wf", listOf(Edge(Start, started(writer)))),
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      val runner = InMemoryRunner(app = app, sessionService = sessions)
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("go"))
      // The caller stops at the handoff, before the target runs.
      val handoff =
        withTimeout(30.seconds) {
          runner.runLive("user", "live", queue).first { it.actions.transferToAgent == "helper" }
        }

      // Act: resume the interrupted invocation.
      val resumed =
        withTimeout(30.seconds) {
          runner
            .runAsync("user", "live", invocationId = handoff.invocationId, newMessage = null)
            .toList()
        }

      // Assert: the handoff is stored without its audio, so the resume runs the target, not the
      // task again.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      val storedHandoff = stored.single { it.id == handoff.id }
      assertEquals("helper", storedHandoff.actions.transferToAgent)
      assertFalse(storedHandoff.hasAudio())
      assertEquals(listOf("helped"), resumed.filter { it.author == "helper" }.replies())
      assertEquals(1, writerCalls)
    }

  @Test
  fun taskNode_startedByRunNode_transferLeavingUserAudioUnsaved_isStillEndedByTheTask() =
    runBlocking {
      // Arrange: the caller only speaks, and the task transfers before its turn completes.
      val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))))
      val helper = LlmAgent(name = "helper", model = helperModel, description = "Helps.")
      val routerModel =
        LiveNodeModel(
          "router",
          listOf(listOf(modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "helper")))),
          completesTurns = false,
        )
      val router =
        LlmAgent(
          name = "router",
          model = routerModel,
          subAgents = listOf(helper),
          mode = AgentMode.TASK,
        )
      val queue = LiveRequestQueue()
      queue.sendRealtime(RealtimeInput.Audio(Blob("audio/pcm", data = ByteArray(8))))

      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(router)))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          resumable = true,
        ) { event ->
          if (event.contentText() == "helped") queue.close()
        }

      // Assert: the user's audio is saved under the user, and the task still ends its own run.
      assertEquals(listOf("user"), events.recordings().map { it.author })
      assertEquals(1, events.count { it.author == "router" && it.actions.endOfAgent })
    }

  @Test
  fun taskNode_startedByRunNode_liveTransfer_endsTheTaskAndRunsTheTarget() = runBlocking {
    // Arrange: the live task hears the user, then hands them to a chat sub-agent, which answers.
    val log = mutableListOf<String>()
    val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))), log = log)
    val helper = LlmAgent(name = "helper", model = helperModel, description = "Helps.")
    val routerModel =
      LiveNodeModel(
        "router",
        listOf(
          listOf(
            heard("I need help"),
            modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "helper")),
          )
        ),
        log = log,
      )
    val router =
      LlmAgent(
        name = "router",
        model = routerModel,
        subAgents = listOf(helper),
        mode = AgentMode.TASK,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("help me"))

    // Act: the user hangs up once the helper has answered.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(router)))),
        queue,
        resumable = true,
      ) { event ->
        if (event.contentText() == "helped") queue.close()
      }

    // Assert: the transfer closes the task's connection and marks the task done for a resume.
    assertEquals(listOf("router connect", "router close", "helper connect", "helper close"), log)
    assertEquals(emptyList(), routerModel.connections.single().receivedResponses())
    assertEquals(listOf("helped"), events.filter { it.author == "helper" }.replies())
    assertEquals(1, events.count { it.author == "router" && it.actions.endOfAgent })
    // What the task heard is the user's own turn, so the target hears it too.
    assertContains(helperModel.connections.single().receivedTexts(), "I need help")
  }

  @Test
  fun taskNode_startedByRunNode_backgroundAnswerTransfer_endsTheTaskAndRunsTheTarget() {
    runTest {
      // Arrange: the live task calls a background tool whose answer hands the user to a helper.
      val log = mutableListOf<String>()
      val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))), log = log)
      val helper = LlmAgent(name = "helper", model = helperModel, description = "Helps.")
      val routerModel =
        LiveNodeModel("router", listOf(listOf(modelFunctionCall("route", emptyMap()))), log = log)
      val router =
        LlmAgent(
          name = "router",
          model = routerModel,
          subAgents = listOf(helper),
          tools = listOf(nonBlockingTool("route", transferTo = "helper") { "routed" }),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("help me"))

      // Act: the user hangs up once the helper has answered.
      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(router)))),
          queue,
          resumable = true,
          sessionService = sessions,
        ) { event ->
          if (event.contentText() == "helped") queue.close()
        }

      // Assert: the round ends at the answer, the helper runs once, and nothing waits on time.
      assertEquals(listOf("router connect", "router close", "helper connect", "helper close"), log)
      assertEquals(emptyList(), routerModel.connections.single().receivedResponses())
      assertEquals(1, events.count { it.author == "router" && it.actions.endOfAgent })
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      val answers = stored.flatMap { it.functionResponses() }.filter { it.name == "route" }
      assertEquals(listOf(mapOf("result" to "routed")), answers.map { it.response })
      assertEquals(0L, testScheduler.currentTime)
    }
  }

  @Test
  fun taskNode_startedByRunNode_backgroundAnswerToTaskCompleted_endsTheTaskByItself() {
    runTest {
      // Arrange: the live task's own task_completed tool answers in the background.
      val log = mutableListOf<String>()
      val routerModel =
        LiveNodeModel(
          "router",
          listOf(listOf(modelFunctionCall("task_completed", emptyMap()), modelMessage("late"))),
          log = log,
        )
      val router =
        LlmAgent(
          name = "router",
          model = routerModel,
          tools = listOf(nonBlockingTool("task_completed") { "done" }),
          mode = AgentMode.TASK,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("help me"))

      // Act: a task that talks on after the answer gets hung up on.
      val events =
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(router)))), queue) { event ->
          if (event.contentText() == "late") queue.close()
        }

      // Assert: the answer reached the model and ended the task after its pause, before "late".
      assertEquals(listOf("router connect", "router close"), log)
      assertEquals(
        listOf("task_completed"),
        routerModel.connections.single().receivedResponses().map { it.name },
      )
      assertFalse("late" in events.replies())
      assertFalse(queue.isClosed)
      assertTrue(testScheduler.currentTime >= 100L)
    }
  }

  @Test
  fun taskNode_startedByRunNode_callFinishingDuringTheTaskCompletedPause_storesItsAnswer() =
    runTest {
      // Arrange: the task's background lookup finishes halfway through task_completed's pause.
      val taskCompletedSeen = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          taskCompletedSeen.await()
          delay(50.milliseconds)
          "found"
        }
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap())),
          Part(functionCall = FunctionCall("task_completed", emptyMap())),
        )
      val routerModel = LiveNodeModel("router", listOf(listOf(turn)))
      val taskCompleted = DummyTool("task_completed", onRun = { _, _ -> "done" })
      val router =
        LlmAgent(
          name = "router",
          model = routerModel,
          tools = listOf(lookup, taskCompleted),
          mode = AgentMode.TASK,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("help me"))

      val unused =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(router)))),
          queue,
          sessionService = sessions,
        ) { event ->
          if (event.functionResponses().any { it.name == "task_completed" }) {
            taskCompletedSeen.complete(Unit)
          }
        }

      // Assert: the answer is stored in the task's scope, where its call is, and no model hears it.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      val call = stored.single { event -> event.functionCalls().any { it.name == "lookup" } }
      val answers = stored.filter { event -> event.functionResponses().any { it.name == "lookup" } }
      assertEquals(
        listOf(mapOf("result" to "found")),
        answers.flatMap { it.functionResponses() }.map { it.response },
      )
      assertNotNull(call.isolationScope)
      assertEquals(listOf(call.isolationScope), answers.map { it.isolationScope })
      assertEquals(
        listOf("task_completed"),
        routerModel.connections.single().receivedResponses().map { it.name },
      )
    }

  @Test
  fun taskNode_toolPausingDuringTheTaskCompletedPause_pausesTheRunBeforeTheNextNode() = runTest {
    // Arrange: a non-blocking helper call pauses its node halfway through task_completed's pause.
    val taskCompletedSeen = CompletableDeferred<Unit>()
    val helper =
      nonBlocking(SingleTurnAgentTool(pausingHelper())) { body ->
        taskCompletedSeen.await()
        delay(50.milliseconds)
        body()
      }
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
        Part(functionCall = FunctionCall("task_completed", emptyMap())),
      )
    val routerModel = LiveNodeModel("router", listOf(listOf(turn)))
    val router =
      LlmAgent(
        name = "router",
        model = routerModel,
        tools = listOf(helper, DummyTool("task_completed", onRun = { _, _ -> "done" })),
        mode = AgentMode.TASK,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("help me"))

    val task = started(router)

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, task), Edge(task, CaptureInput("next")))),
        queue,
        sessionService = sessions,
      ) { event ->
        if (event.functionResponses().any { it.name == "task_completed" }) {
          taskCompletedSeen.complete(Unit)
        }
      }

    // Assert: the pause wins, so the helper's call stays open and the next node never runs.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertTrue("call helper" in stored.functionSteps("router"))
    assertFalse("answer helper" in stored.functionSteps("router"))
    assertEquals(listOf("call approve"), stored.functionSteps("helper"))
    assertTrue(events.none { (it.output as? Map<*, *>)?.containsKey("received") == true })
  }

  @Test
  fun taskNodes_startedByRunNode_firstFinishesBeforeSendingATakenInput_dropsIt() = runBlocking {
    // Arrange: the first task finishes on "first start" while its sender holds "first end" unsent.
    val log = mutableListOf<String>()
    val firstModel =
      LiveNodeModel(
        "first",
        listOf(listOf(finishTask("result" to "first"))),
        log = log,
        stallOn = "first end",
      )
    val secondModel =
      LiveNodeModel(
        "second",
        listOf(ackThenFinish("""{"result":"first"}""", result = "second")),
        log = log,
      )
    val first = started(LlmAgent(name = "first", model = firstModel, mode = AgentMode.TASK))
    val second = started(LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first start"))
    queue.sendContent(userMessage("first end"))
    queue.sendContent(userMessage("second end"))

    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, first), Edge(first, second))), queue)

    // Assert: neither task receives the held input, and the second reads what came after it.
    assertEquals(
      listOf(mapOf("result" to "first"), mapOf("result" to "second")),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("first start"), firstModel.connections.single().receivedTexts())
    assertEquals(
      listOf("""{"result":"first"}""", "second end"),
      secondModel.connections.single().receivedTexts(),
    )
    assertEquals(listOf("first connect", "first close", "second connect", "second close"), log)
  }

  @Test
  fun taskNodes_startedByRunNode_laterTaskStartsAfterAnEarlierOneIsCancelled() = runBlocking {
    // Arrange: the first task never finishes; the second finishes on its opening turn.
    val log = mutableListOf<String>()
    val waiterModel = LiveNodeModel("waiter", listOf(emptyList()), log = log)
    val writerModel =
      LiveNodeModel("writer", listOf(listOf(finishTask("result" to "memo"))), log = log)
    val waiter = LlmAgent(name = "waiter", model = waiterModel, mode = AgentMode.TASK)
    val writer = LlmAgent(name = "writer", model = writerModel, mode = AgentMode.TASK)
    val starter =
      node<Any?, Any?>("starter", rerunOnResume = true) { context, _ ->
        coroutineScope {
          val waiting = launch { context.runNode(waiter) }
          waiterModel.connected.await()
          // The writer starts while the cancelled waiter may still be unwinding.
          waiting.cancel()
          context.runNode(writer, nodeInput = "write")
        }
      }

    val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, starter))), LiveRequestQueue())

    // Assert: the cancelled task gave up the run, so the next one connected and finished.
    assertEquals(
      setOf("waiter connect", "waiter close", "writer connect", "writer close"),
      log.toSet(),
    )
    assertContains(events.mapNotNull { it.output }, mapOf("result" to "memo"))
  }

  @Test
  fun taskNodes_startedByRunNodeAtOnce_secondFailsBeforeItConnects() = runBlocking {
    // Arrange: neither task can finish without input, so the first keeps the run.
    val leftModel = LiveNodeModel("left", listOf(emptyList()))
    val rightModel = LiveNodeModel("right", listOf(emptyList()))
    val left = LlmAgent(name = "left", model = leftModel, mode = AgentMode.TASK)
    val right = LlmAgent(name = "right", model = rightModel, mode = AgentMode.TASK)
    val errors = mutableListOf<Event>()

    val failure =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(left)), Edge(Start, started(right)))),
          LiveRequestQueue(),
        ) { event ->
          if (event.errorCode != null) errors += event
        }
      }

    // Assert: both tasks are named, the caller gets an error event, and only one task connected.
    val message = failure.message.orEmpty()
    assertContains(message, "left")
    assertContains(message, "right")
    assertEquals(listOf(failure.message), errors.map { it.errorMessage })
    val connections = leftModel.connections + rightModel.connections
    assertEquals(1, connections.size)
    assertTrue(connections.single().closed)
  }

  @Test
  fun taskNode_inTheGraph_runsLiveAndHandsItsFinishArgumentsOn() = runBlocking {
    // Arrange: the task asks once, then finishes on the user's second message.
    val model =
      LiveNodeModel(
        "writer",
        listOf(listOf(modelMessage("Which topic?"), finishTask("result" to "memo"))),
      )
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    queue.sendContent(userMessage("about live"))

    // Act: the queue stays open, so only the task's finish ends the node.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, writer), Edge(writer, CaptureInput("capture")))),
        queue,
      )

    assertEquals(
      listOf(mapOf("result" to "memo"), mapOf("received" to mapOf("result" to "memo"))),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("write", "about live"), model.connections.single().receivedTexts())
    assertTrue(model.connections.single().closed)
  }

  @Test
  fun taskNodes_inTheGraphAroundAPlainNode_eachReadsOnlyItsOwnInput() = runBlocking {
    // Arrange: each task acknowledges every input but its last, and finishes on the last.
    val log = mutableListOf<String>()
    val firstModel =
      LiveNodeModel("first", listOf(ackThenFinish("first start", result = "first")), log = log)
    val secondModel =
      LiveNodeModel("second", listOf(ackThenFinish("plain", result = "second")), log = log)
    val first = LlmAgent(name = "first", model = firstModel, mode = AgentMode.TASK)
    val plain = CaptureInput("plain")
    val second = LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first start"))
    queue.sendContent(userMessage("first end"))

    // Act: the caller speaks to the second task while the plain node is still emitting its output.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, first), Edge(first, plain), Edge(plain, second))),
        queue,
      ) { event ->
        if (event.output == mapOf("received" to mapOf("result" to "first"))) {
          queue.sendRealtime(audioSaying("second end"))
        }
      }

    // Assert: the plain node's output is the second task's opening turn.
    assertEquals(
      listOf(
        mapOf("result" to "first"),
        mapOf("received" to mapOf("result" to "first")),
        mapOf("result" to "second"),
      ),
      events.mapNotNull { it.output },
    )
    assertEquals(
      listOf("first start", "first end"),
      firstModel.connections.single().receivedTexts(),
    )
    val secondConnection = secondModel.connections.single()
    assertEquals(listOf("""{"received":{"result":"first"}}"""), secondConnection.receivedTexts())
    assertEquals(listOf("second end"), secondConnection.receivedAudio)
    assertEquals(listOf("first connect", "first close", "second connect", "second close"), log)
  }

  @Test
  fun taskNode_inANestedWorkflow_runsLive() = runBlocking {
    val model = LiveNodeModel("inner_task", listOf(ackThenFinish("inner start", result = "inner")))
    val task = LlmAgent(name = "inner_task", model = model, mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("inner start"))
    queue.sendContent(userMessage("inner end"))

    val events =
      runLiveWorkflow(
        Workflow("outer", listOf(Edge(Start, Workflow("inner", listOf(Edge(Start, task)))))),
        queue,
      )

    assertEquals(listOf(mapOf("result" to "inner")), events.mapNotNull { it.output })
    assertEquals(listOf("Acknowledged: inner start"), events.replies())
    assertEquals(listOf("inner start", "inner end"), model.connections.single().receivedTexts())
  }

  @Test
  fun taskNodes_inANestedWorkflowAndAfterIt_eachReadsOnlyItsOwnInput() = runBlocking {
    // Arrange: a task in a nested workflow, then a plain node, then a task in the outer workflow.
    val innerModel =
      LiveNodeModel("inner_task", listOf(ackThenFinish("inner start", result = "inner")))
    val outerModel = LiveNodeModel("outer_task", listOf(ackThenFinish("prep", result = "outer")))
    val inner =
      Workflow(
        "inner",
        listOf(
          Edge(Start, LlmAgent(name = "inner_task", model = innerModel, mode = AgentMode.TASK))
        ),
      )
    val prep = node<Any?, String>("prep") { _, _ -> "prep" }
    val outerTask = LlmAgent(name = "outer_task", model = outerModel, mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("inner start"))
    queue.sendContent(userMessage("inner end"))

    // Act: the outer task's message is sent only once the plain node has run.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, inner), Edge(inner, prep), Edge(prep, outerTask))),
        queue,
      ) { event ->
        if (event.output == "prep") queue.sendContent(userMessage("outer end"))
      }

    assertEquals(
      listOf(mapOf("result" to "inner"), "prep", mapOf("result" to "outer")),
      events.mapNotNull { it.output },
    )
    assertEquals(
      listOf("inner start", "inner end"),
      innerModel.connections.single().receivedTexts(),
    )
    assertEquals(listOf("prep", "outer end"), outerModel.connections.single().receivedTexts())
  }

  @Test
  fun taskNode_reenteredByACappedRetryEdge_runsLiveAgainOnTheRetryInputAlone() = runBlocking {
    // Arrange: intake's first request is unclear, so classify sends it back once, at most.
    val log = mutableListOf<String>()
    val model =
      LiveNodeModel(
        "intake",
        listOf(
          listOf(finishTask("result" to "um")),
          listOf(modelMessage("Sorry, what was it?"), finishTask("result" to "move my visit")),
        ),
        log = log,
      )
    val intake = LlmAgent(name = "intake", model = model, mode = AgentMode.TASK)
    var asks = 0
    val classify =
      node<Any?, Any?>("classify") { context, input ->
        val said = (input as Map<*, *>)["result"].toString()
        if ("move" !in said && ++asks < 2) {
          context.routes = listOf(Route.Tag("RETRY"))
          "Not understood. Ask again."
        } else {
          context.routes = listOf(Route.Tag("DONE"))
          said
        }
      }
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val handle = SessionResumptionConfig(handle = "h-1")

    // Act: the caller answers the second run of intake only once classify has sent it back.
    val events =
      runLiveWorkflow(
        retryLoop(intake, classify),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(sessionResumption = handle)),
      ) { event ->
        if (event.output == "Not understood. Ask again.") {
          queue.sendContent(userMessage("move my visit"))
        }
      }

    assertEquals(
      listOf(
        mapOf("result" to "um"),
        "Not understood. Ask again.",
        mapOf("result" to "move my visit"),
        "move my visit",
        mapOf("received" to "move my visit"),
      ),
      events.mapNotNull { it.output },
    )
    // Assert: each run talked on its own connection, the second one without the first one's turns.
    assertEquals(listOf("intake connect", "intake close", "intake connect", "intake close"), log)
    assertEquals(listOf("hello"), model.connections[0].receivedTexts())
    assertEquals(
      listOf("Not understood. Ask again.", "move my visit"),
      model.connections[1].receivedTexts(),
    )
    // Each run has its own path and scope, and only the first session resumes the caller's.
    assertEquals(
      setOf("wf@1/intake@1", "wf@1/intake@2").map { it to it }.toSet(),
      events.filter { it.author == "intake" }.map { it.nodeInfo?.path to it.isolationScope }.toSet(),
    )
    assertEquals(
      listOf("h-1", null),
      model.requests.map { it.liveConnectConfig.sessionResumption?.handle },
    )
  }

  @Test
  fun taskNode_reenteredUntilTheRetryCap_endsThroughTheExitEdge() = runBlocking {
    // Arrange: intake never hears a clear request, so classify sends it back twice, then gives up.
    val model = LiveNodeModel("intake", List(3) { listOf(finishTask("result" to "um")) })
    val intake = LlmAgent(name = "intake", model = model, mode = AgentMode.TASK)
    var asks = 0
    val classify =
      node<Any?, Any?>("classify") { context, _ ->
        val retry = ++asks < 3
        context.routes = listOf(Route.Tag(if (retry) "RETRY" else "DONE"))
        if (retry) "Ask again." else "out of scope"
      }
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))

    val events = runLiveWorkflow(retryLoop(intake, classify), queue)

    val um = mapOf("result" to "um")
    assertEquals(
      listOf(
        um,
        "Ask again.",
        um,
        "Ask again.",
        um,
        "out of scope",
        mapOf("received" to "out of scope"),
      ),
      events.mapNotNull { it.output },
    )
    assertEquals(
      listOf(listOf("hello"), listOf("Ask again."), listOf("Ask again.")),
      model.connections.map { it.receivedTexts() },
    )
    assertTrue(model.connections.all { it.closed })
  }

  @Test
  fun taskNode_inTheGraph_callerHangsUpBeforeItFinishes_endsTheRunWithoutAnOutput() = runBlocking {
    val model = LiveNodeModel("writer", listOf(listOf(modelMessage("Which topic?"))))
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act: the caller hangs up on the task's question.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, writer), Edge(writer, CaptureInput("capture")))),
        queue,
      ) { event ->
        if (event.contentText() == "Which topic?") queue.close()
      }

    // Assert: the task produced no output, so the next node never ran.
    assertEquals(emptyList(), events.mapNotNull { it.output })
    assertTrue(model.connections.single().closed)
  }

  @Test
  fun taskNode_inTheGraph_nextResumableRunAfterAHangUp_restartsTheGraph() = runBlocking {
    // Arrange: the caller hangs up on the task's question, then calls again on the same session.
    val model =
      LiveNodeModel(
        "writer",
        listOf(listOf(modelMessage("Which topic?")), listOf(finishTask("result" to "cats"))),
      )
    val writer = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    var prepRuns = 0
    val prep =
      node<Any?, Any?>("prep") { _, _ ->
        prepRuns++
        "go"
      }
    val workflow =
      Workflow(
        "wf",
        listOf(Edge(Start, prep), Edge(prep, writer), Edge(writer, CaptureInput("capture"))),
      )
    val sessions = InMemorySessionService()
    val firstCall = LiveRequestQueue()
    firstCall.sendContent(userMessage("write"))
    val firstEvents =
      runLiveWorkflow(workflow, firstCall, resumable = true, sessionService = sessions) { event ->
        if (event.contentText() == "Which topic?") firstCall.close()
      }
    assertEquals(listOf("go"), firstEvents.mapNotNull { it.output })
    val secondCall = LiveRequestQueue()
    secondCall.sendContent(userMessage("cats"))

    val events = runLiveWorkflow(workflow, secondCall, resumable = true, sessionService = sessions)

    // Assert: the new invocation runs the graph from its start, and the task finishes this time.
    assertEquals(2, prepRuns)
    assertEquals(
      listOf("go", mapOf("result" to "cats"), mapOf("received" to mapOf("result" to "cats"))),
      events.mapNotNull { it.output },
    )
    assertEquals(0, events.count { it.author == "writer" && it.actions.endOfAgent })
    // A task's scope is its node path, so a new call on the session continues its conversation.
    assertEquals(
      listOf("go", "write", "Which topic?", "cats"),
      model.connections[1].receivedTexts(),
    )
  }

  @Test
  fun taskNode_inAParallelNodeOverTwoItems_secondItemFailsBeforeItConnects() = runBlocking {
    // Arrange: the first item cannot finish without input, so it keeps the run's live node.
    val model = LiveNodeModel("writer", listOf(emptyList()))
    val writer = parallelNode(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val items = node<Any?, List<String>>("items") { _, _ -> listOf("a", "b") }

    val failure =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, items), Edge(items, writer))),
          LiveRequestQueue(),
        )
      }

    // Assert: a live run runs one live node at a time, so only the first item connected.
    assertContains(failure.message.orEmpty(), "one live node at a time")
    assertTrue(model.connections.single().closed)
  }

  @Test
  fun taskNode_inAParallelNodeWithOneWorker_runsEachItemLiveInTurn() = runBlocking {
    val model =
      LiveNodeModel(
        "writer",
        listOf(listOf(finishTask("result" to "A")), listOf(finishTask("result" to "B"))),
      )
    val task = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
    val writer = parallelNode(task, maxParallelWorkers = 1)
    val items = node<Any?, List<String>>("items") { _, _ -> listOf("a", "b") }

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, items), Edge(items, writer))),
        LiveRequestQueue(),
      )

    val (a, b) = listOf(mapOf("result" to "A"), mapOf("result" to "B"))
    assertEquals(listOf(listOf("a", "b"), a, b, listOf(a, b)), events.mapNotNull { it.output })
    assertEquals(listOf(listOf("a"), listOf("b")), model.connections.map { it.receivedTexts() })
    assertTrue(model.connections.all { it.closed })
  }

  /** A task agent on [model] that books trips and delegates the payment to a `payer` task. */
  private fun payingBooker(
    model: LiveNodeModel,
    payerModel: LiveNodeModel,
    tools: List<BaseTool> = emptyList(),
  ) =
    LlmAgent(
      name = "booker",
      model = model,
      description = "Books trips.",
      subAgents =
        listOf(
          LlmAgent(name = "payer", model = payerModel, description = "Pays.", mode = AgentMode.TASK)
        ),
      tools = tools,
      mode = AgentMode.TASK,
    )

  /** A booker script that delegates the payment, then finishes with [result] on its answer. */
  private fun delegateThenFinish(result: String) =
    listOf(
      listOf(modelFunctionCall("payer", mapOf("request" to "pay"))),
      listOf(finishTask("result" to result)),
    )

  @Test
  fun taskNode_inTheGraph_liveDelegation_runsTheTaskThenFinishesOnItsAnswer() = runBlocking {
    // Arrange: the booker delegates the payment; the payer asks for a card and finishes on it.
    val log = mutableListOf<String>()
    val payerModel =
      LiveNodeModel(
        "payer",
        listOf(listOf(modelMessage("Which card?"), finishTask("result" to "paid"))),
        log = log,
      )
    val bookerModel = LiveNodeModel("booker", delegateThenFinish("booked"), log = log)
    val booker = payingBooker(bookerModel, payerModel)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, booker), Edge(booker, CaptureInput("capture")))),
        queue,
      ) { event ->
        if (event.contentText() == "Which card?") queue.sendContent(userMessage("Visa"))
      }

    // Assert: the payer is the queue's only reader, and the booker finishes on a new connection.
    assertEquals(
      listOf(
        "booker connect",
        "booker close",
        "payer connect",
        "payer close",
        "booker connect",
        "booker close",
      ),
      log,
    )
    assertEquals(
      listOf("""{"request":"pay"}""", "Visa"),
      payerModel.connections.single().receivedTexts(),
    )
    assertEquals(listOf("book a trip"), bookerModel.connections[1].receivedTexts())
    val answer = bookerModel.connections[1].receivedResponses().single()
    assertEquals("payer", answer.name)
    assertEquals(mapOf("result" to "paid"), answer.response)
    // The graph goes on with the booker's output.
    val booked = mapOf("result" to "booked")
    assertEquals(
      listOf(mapOf("result" to "paid"), booked, mapOf("received" to booked)),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_startedByRunNode_liveDelegation_runsTheTaskThenFinishesOnItsAnswer() = runBlocking {
    val log = mutableListOf<String>()
    val payerModel =
      LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))), log = log)
    val bookerModel = LiveNodeModel("booker", delegateThenFinish("booked"), log = log)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, started(payingBooker(bookerModel, payerModel))))),
        queue,
      )

    assertEquals(
      listOf(
        "booker connect",
        "booker close",
        "payer connect",
        "payer close",
        "booker connect",
        "booker close",
      ),
      log,
    )
    assertEquals(
      listOf(mapOf("result" to "paid"), mapOf("result" to "booked")),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun chatNode_liveDelegationToATaskThatDelegates_finishesTheInnerTaskFirst() = runBlocking {
    // Arrange: the planner delegates the booking, and the booker delegates the payment.
    val log = mutableListOf<String>()
    val payerModel =
      LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))), log = log)
    val bookerModel = LiveNodeModel("booker", delegateThenFinish("booked"), log = log)
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book"))),
          listOf(modelMessage("All set.")),
        ),
        log = log,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))

    val events =
      runLiveWorkflow(
        Workflow(
          "wf",
          listOf(Edge(Start, planner(chatModel, payingBooker(bookerModel, payerModel)))),
        ),
        queue,
      ) { event ->
        if (event.contentText() == "All set.") queue.close()
      }

    // Assert: each agent's connection stays closed while the task it delegated runs.
    assertEquals(
      listOf(
        "planner connect",
        "planner close",
        "booker connect",
        "booker close",
        "payer connect",
        "payer close",
        "booker connect",
        "booker close",
        "planner connect",
        "planner close",
      ),
      log,
    )
    assertEquals(
      listOf(mapOf("result" to "paid"), mapOf("result" to "booked")),
      events
        .flatMap { it.functionCalls() }
        .filter { it.name == FinishTaskTool.NAME }
        .map { it.args },
    )
    assertEquals(
      mapOf("result" to "booked"),
      chatModel.connections[1].receivedResponses().single().response,
    )
  }

  @Test
  fun taskNode_liveDelegationBesideFinishTask_rejectsTheFinishUntilTheTaskAnswers() = runBlocking {
    // Arrange: the booker finishes in the turn that delegates the payment, then again after it.
    val payerModel = LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))))
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("payer", mapOf("request" to "pay"))),
        Part(functionCall = FunctionCall("finish_task", mapOf("result" to "too early"))),
      )
    val bookerModel =
      LiveNodeModel("booker", listOf(listOf(turn), listOf(finishTask("result" to "booked"))))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, payingBooker(bookerModel, payerModel)))),
        queue,
      )

    // Assert: the early finish is answered with an error, and the task ends on the later one.
    val done = mapOf("result" to FinishTaskTool.SUCCESS_RESULT)
    assertEquals(
      listOf(FinishTaskTool.REJECTED_RESPONSE, done, done),
      events
        .flatMap { it.functionResponses() }
        .filter { it.name == FinishTaskTool.NAME }
        .map { it.response },
    )
    assertEquals(
      listOf(FinishTaskTool.NAME, "payer"),
      bookerModel.connections[1].receivedResponses().map { it.name },
    )
    assertEquals(
      listOf(mapOf("result" to "paid"), mapOf("result" to "booked")),
      events.mapNotNull { it.output },
    )
  }

  /**
   * Checks that a booker whose live turn delegates, finishes too early and starts a slow background
   * call that keeps the step open hears the finish rejected on its open connection; with
   * [splitTurn] the finish comes in a later message of that turn.
   */
  private suspend fun assertEarlyFinishRejectedOnTheOpenConnection(splitTurn: Boolean) {
    // Arrange: the booker delegates, finishes too early and starts a slow background call.
    val pay = Part(functionCall = FunctionCall("payer", mapOf("request" to "pay")))
    val finish = Part(functionCall = FunctionCall("finish_task", mapOf("result" to "too early")))
    val notify = Part(functionCall = FunctionCall("notify", emptyMap()))
    val turn =
      if (splitTurn) listOf(partOfTurn(modelMessage(pay, notify)), modelMessage(finish))
      else listOf(modelMessage(pay, finish, notify))
    val payerModel = LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))))
    val finishAnswered = CompletableDeferred<Unit>()
    val bookerModel =
      LiveNodeModel(
        "booker",
        listOf(turn, listOf(finishTask("result" to "booked"))),
        beforeSend = { sent ->
          if (sent.parts.any { it.functionResponse?.name == "finish_task" }) {
            finishAnswered.complete(Unit)
          }
        },
      )
    val notifyTool =
      nonBlockingTool("notify") {
        withTimeoutOrNull(5.seconds) { finishAnswered.await() }
        "notified"
      }
    val booker = payingBooker(bookerModel, payerModel, tools = listOf(notifyTool))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, booker))), queue)

    // Assert: the open connection hears the finish rejected, as stored, so no success leaks.
    assertEquals(
      listOf(FinishTaskTool.REJECTED_RESPONSE),
      bookerModel.connections[0]
        .receivedResponses()
        .filter { it.name == "finish_task" }
        .map { it.response },
    )
    assertEquals(
      listOf(mapOf("result" to "paid"), mapOf("result" to "booked")),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_liveFinishBesideADelegationAndABackgroundCall_isRejectedOnTheOpenConnection() =
    runBlocking {
      assertEarlyFinishRejectedOnTheOpenConnection(splitTurn = false)
    }

  @Test
  fun taskNode_liveFinishInALaterMessageOfADelegatingTurn_isRejectedOnTheOpenConnection() =
    runBlocking {
      assertEarlyFinishRejectedOnTheOpenConnection(splitTurn = true)
    }

  @Test
  fun taskNode_queueClosesDuringLiveDelegation_endsWithoutAnOutput() = runBlocking {
    // Arrange: the booker delegates the payment, and the payer asks a question.
    val log = mutableListOf<String>()
    val payerModel = LiveNodeModel("payer", listOf(listOf(modelMessage("Which card?"))), log = log)
    val bookerModel = LiveNodeModel("booker", delegateThenFinish("booked"), log = log)
    val booker = payingBooker(bookerModel, payerModel)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    // Act: the user hangs up while the payer waits for an answer.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, booker), Edge(booker, CaptureInput("capture")))),
        queue,
      ) { event ->
        if (event.contentText() == "Which card?") queue.close()
      }

    // Assert: neither task finished, the booker did not reconnect, and the next node never ran.
    assertEquals(listOf("booker connect", "booker close", "payer connect", "payer close"), log)
    assertEquals(emptyList(), events.mapNotNull { it.output })
    assertEquals(emptyList(), events.flatMap { it.functionResponses() }.map { it.name })
  }

  @Test
  fun taskNode_nextRunAfterAHangUpDuringItsDelegatedTask_resumesTheTask() = runBlocking {
    // Arrange: the first run's payer asks for a card, and the user hangs up.
    val log = mutableListOf<String>()
    val payerModel =
      LiveNodeModel(
        "payer",
        listOf(listOf(modelMessage("Which card?")), listOf(finishTask("result" to "paid"))),
        log = log,
      )
    val bookerModel = LiveNodeModel("booker", delegateThenFinish("booked"), log = log)
    val booker = payingBooker(bookerModel, payerModel)
    val workflow =
      Workflow("wf", listOf(Edge(Start, booker), Edge(booker, CaptureInput("capture"))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("book a trip"))
    val unused =
      runLiveWorkflow(workflow, firstQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Which card?") firstQueue.close()
      }
    log.clear()

    // Act: the user calls back with the card.
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("Visa"))
    val events = runLiveWorkflow(workflow, secondQueue, sessionService = sessions)

    // Assert: the payer picks up where it stopped, and the booker then finishes on its answer.
    assertEquals(listOf("payer connect", "payer close", "booker connect", "booker close"), log)
    assertEquals("Visa", payerModel.connections[1].receivedTexts().last())
    assertEquals("payer", bookerModel.connections[1].receivedResponses().single().name)
    val booked = mapOf("result" to "booked")
    assertEquals(
      listOf(mapOf("result" to "paid"), booked, mapOf("received" to booked)),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_liveTurnMixingAStreamAndATask_recordsTheStreamStopped() = runBlocking {
    // Arrange: one booker turn starts a streaming tool and delegates the payment.
    val mixedTurn =
      modelMessage(
        Part(functionCall = FunctionCall("monitor", emptyMap())),
        Part(functionCall = FunctionCall("payer", mapOf("request" to "pay"))),
      )
    val payerModel = LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))))
    val bookerModel =
      LiveNodeModel("booker", listOf(listOf(mixedTurn), listOf(finishTask("result" to "booked"))))
    val booker =
      LlmAgent(
        name = "booker",
        model = bookerModel,
        subAgents = listOf(LlmAgent(name = "payer", model = payerModel, mode = AgentMode.TASK)),
        tools = listOf(DummyTool("monitor") { _, _ -> flow<String> { awaitCancellation() } }),
        mode = AgentMode.TASK,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, booker))), queue, sessionService = sessions)

    // Assert: the stream stopped as the booker's connection closed, and it reconnects knowing so.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertContains(lastMonitorAnswer(stored), "stopped streaming")
    val heard = bookerModel.connections[1].receivedResponses().last { it.name == "monitor" }
    assertContains(heard.response["status"].toString(), "stopped streaming")
    assertEquals(mapOf("result" to "booked"), events.last { it.output != null }.output)
  }

  @Test
  fun taskNode_liveTransferBesideADelegation_runsTheTaskThenTheTarget() = runBlocking {
    // Arrange: one booker turn delegates the payment and hands the user to its chat sub-agent.
    val log = mutableListOf<String>()
    val payerModel =
      LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))), log = log)
    val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))), log = log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("payer", mapOf("request" to "pay"))),
        Part(functionCall = FunctionCall("transfer_to_agent", mapOf("agent_name" to "helper"))),
      )
    val booker =
      LlmAgent(
        name = "booker",
        model = LiveNodeModel("booker", listOf(listOf(turn)), log = log),
        subAgents =
          listOf(
            LlmAgent(
              name = "payer",
              model = payerModel,
              description = "Pays.",
              mode = AgentMode.TASK,
            ),
            LlmAgent(name = "helper", model = helperModel, description = "Helps."),
          ),
        mode = AgentMode.TASK,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book a trip"))

    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, booker))), queue) { event ->
        if (event.contentText() == "helped") queue.close()
      }

    // Assert: the transfer waits for the payer's answer, then the helper talks on its own.
    assertEquals(
      listOf(
        "booker connect",
        "booker close",
        "payer connect",
        "payer close",
        "helper connect",
        "helper close",
      ),
      log,
    )
    assertEquals(
      listOf("payer", "transfer_to_agent"),
      events
        .flatMap { it.functionResponses() }
        .map { it.name }
        .filter { it == "payer" || it == "transfer_to_agent" },
    )
    assertEquals(listOf("helped"), events.filter { it.author == "helper" }.replies())
  }

  @Test
  fun taskNode_inAParallelNode_callerHangsUpBeforeItFinishes_runsNoNextNode() = runBlocking {
    // Arrange
    val model = LiveNodeModel("writer", listOf(listOf(modelMessage("Which topic?"))))
    val writer = parallelNode(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val items = node<Any?, List<String>>("items") { _, _ -> listOf("a") }
    val queue = LiveRequestQueue()

    // Act: the caller hangs up on the item's question.
    val events =
      runLiveWorkflow(
        Workflow(
          "wf",
          listOf(Edge(Start, items), Edge(items, writer), Edge(writer, CaptureInput("capture"))),
        ),
        queue,
      ) { event ->
        if (event.contentText() == "Which topic?") queue.close()
      }

    // Assert: the item still waits, so no list is output and the next node never ran.
    assertEquals(listOf(listOf("a")), events.mapNotNull { it.output })
    assertTrue(model.connections.single().closed)
  }

  @Test
  fun taskNode_inAParallelNode_nextResumableRunAfterAHangUp_runsTheNextNodeOnce() = runBlocking {
    // Arrange: the caller hangs up on the item's question, then calls again on the same session.
    val model =
      LiveNodeModel(
        "writer",
        listOf(listOf(modelMessage("Which topic?")), listOf(finishTask("result" to "cats"))),
      )
    val writer = parallelNode(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val items = node<Any?, List<String>>("items") { _, _ -> listOf("a") }
    val workflow =
      Workflow(
        "wf",
        listOf(Edge(Start, items), Edge(items, writer), Edge(writer, CaptureInput("capture"))),
      )
    val sessions = InMemorySessionService()
    val firstCall = LiveRequestQueue()
    val firstEvents =
      runLiveWorkflow(workflow, firstCall, resumable = true, sessionService = sessions) { event ->
        if (event.contentText() == "Which topic?") firstCall.close()
      }
    val secondCall = LiveRequestQueue()
    secondCall.sendContent(userMessage("cats"))

    // Act
    val events = runLiveWorkflow(workflow, secondCall, resumable = true, sessionService = sessions)

    // Assert: only the call where the item finishes outputs the list and runs the next node.
    assertEquals(listOf(listOf("a")), firstEvents.mapNotNull { it.output })
    val cats = mapOf("result" to "cats")
    assertEquals(
      listOf(listOf("a"), cats, listOf(cats), mapOf("received" to listOf(cats))),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_inAParallelNodeWithOneWorker_hangUpOnItemB_nextRunRunsTheNextNodeOnce() =
    runBlocking {
      // Arrange: item a finishes, then the caller hangs up on item b's question.
      val model =
        LiveNodeModel(
          "writer",
          listOf(
            listOf(finishTask("result" to "A")),
            listOf(modelMessage("Which topic?")),
            listOf(finishTask("result" to "A")),
            listOf(finishTask("result" to "B")),
          ),
        )
      val task = LlmAgent(name = "writer", model = model, mode = AgentMode.TASK)
      val writer = parallelNode(task, maxParallelWorkers = 1)
      val items = node<Any?, List<String>>("items") { _, _ -> listOf("a", "b") }
      val workflow =
        Workflow(
          "wf",
          listOf(Edge(Start, items), Edge(items, writer), Edge(writer, CaptureInput("capture"))),
        )
      val sessions = InMemorySessionService()
      val firstCall = LiveRequestQueue()
      val firstEvents =
        runLiveWorkflow(workflow, firstCall, resumable = true, sessionService = sessions) { event ->
          if (event.contentText() == "Which topic?") firstCall.close()
        }
      val (a, b) = listOf(mapOf("result" to "A"), mapOf("result" to "B"))
      val secondCall = LiveRequestQueue()

      // Act: the new call runs item a again, then the caller answers item b's question.
      val events =
        runLiveWorkflow(workflow, secondCall, resumable = true, sessionService = sessions) {
          if (it.output == a) secondCall.sendContent(userMessage("dogs"))
        }

      // Assert: the first call outputs only item a's result; the second outputs the list once.
      assertEquals(listOf(listOf("a", "b"), a), firstEvents.mapNotNull { it.output })
      assertEquals(
        listOf(listOf("a", "b"), a, b, listOf(a, b), mapOf("received" to listOf(a, b))),
        events.mapNotNull { it.output },
      )
    }

  @Test
  fun taskNode_inAParallelNodeAfterAHangUp_holdsBackAQueuedTaskNode() = runBlocking {
    // Arrange: one node at a time, and `items` triggers the parallel node before `second`.
    val model = LiveNodeModel("writer", listOf(listOf(modelMessage("Which topic?"))))
    val secondModel = LiveNodeModel("second", listOf(listOf(finishTask("result" to "b"))))
    val writer = parallelNode(LlmAgent(name = "writer", model = model, mode = AgentMode.TASK))
    val second = LlmAgent(name = "second", model = secondModel, mode = AgentMode.TASK)
    val items = node<Any?, List<String>>("items") { _, _ -> listOf("a") }
    val edges = listOf(Edge(Start, items), Edge(items, writer), Edge(items, second))
    val queue = LiveRequestQueue()

    // Act: the caller hangs up on the item's question.
    val events =
      runLiveWorkflow(Workflow("wf", edges, maxConcurrency = 1), queue) { event ->
        if (event.contentText() == "Which topic?") queue.close()
      }

    // Assert: as behind a task node, the second task never connects.
    assertTrue(events.none { it.author == "second" })
    assertTrue(secondModel.connections.isEmpty())
  }

  @Test
  fun taskNodes_aroundARouter_routeOnTheFirstTasksCheckedOutput() = runBlocking {
    // Arrange: confirm first finishes without its answer, hears the error, and answers again.
    val log = mutableListOf<String>()
    val confirmModel =
      LiveNodeModel(
        "confirm",
        listOf(listOf(finishTask(), finishTask("answer" to "YES"))),
        log = log,
      )
    val answer = Schema(type = Type.STRING, enum = listOf("YES", "NO"))
    val confirm =
      LlmAgent(
        name = "confirm",
        model = confirmModel,
        mode = AgentMode.TASK,
        outputSchema =
          Schema(
            type = Type.OBJECT,
            properties = mapOf("answer" to answer),
            required = listOf("answer"),
          ),
      )
    val route =
      node<Any?, Any?>("route") { context, input ->
        context.routes = listOf(Route.Tag((input as Map<*, *>)["answer"].toString()))
        "slot 2"
      }
    val bookModel =
      LiveNodeModel("book", listOf(listOf(finishTask("result" to "booked"))), log = log)
    val book = LlmAgent(name = "book", model = bookModel, mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("yes"))

    val events =
      runLiveWorkflow(
        Workflow(
          "wf",
          listOf(
            Edge(Start, confirm),
            Edge(confirm, route),
            Edge(route, book, Route.Tag("YES")),
            Edge(route, CaptureInput("kept"), Route.Tag("NO")),
          ),
        ),
        queue,
      )

    // Assert: only the rejected call was answered, and the router took YES from the checked output.
    val answers = confirmModel.connections.single().receivedResponses()
    assertEquals(listOf("finish_task"), answers.map { it.name })
    assertContains(answers.single().response["error"].toString(), "validation errors")
    assertEquals(
      listOf(mapOf("answer" to "YES"), "slot 2", mapOf("result" to "booked")),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("slot 2"), bookModel.connections.single().receivedTexts())
    assertEquals(listOf("confirm connect", "confirm close", "book connect", "book close"), log)
  }

  /** A task agent on [model] whose chat sub-agent `helper` runs on [helperModel]. */
  private fun router(model: LiveNodeModel, helperModel: LiveNodeModel) =
    LlmAgent(
      name = "router",
      model = model,
      subAgents = listOf(LlmAgent(name = "helper", model = helperModel, description = "Helps.")),
      mode = AgentMode.TASK,
    )

  /** A model turn that transfers to [agent]. */
  private fun transferTo(agent: String) =
    modelFunctionCall("transfer_to_agent", mapOf("agent_name" to agent))

  @Test
  fun taskNode_inTheGraph_liveTransfer_runsTheTargetLiveOnceItsConnectionCloses() = runBlocking {
    // Arrange: the task hears the user, then hands them to its chat sub-agent, which answers.
    val log = mutableListOf<String>()
    val helperModel = LiveNodeModel("helper", listOf(listOf(modelMessage("helped"))), log = log)
    val routerModel =
      LiveNodeModel("router", listOf(listOf(heard("I need help"), transferTo("helper"))), log = log)
    val router = router(routerModel, helperModel)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("help me"))

    // Act: the user hangs up once the helper has answered.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, router), Edge(router, CaptureInput("capture")))),
        queue,
      ) { event ->
        if (event.contentText() == "helped") queue.close()
      }

    // Assert: the helper talks on its own connection, as a child of the task in the task's scope.
    assertEquals(listOf("router connect", "router close", "helper connect", "helper close"), log)
    assertEquals(listOf("helped"), events.filter { it.author == "helper" }.replies())
    assertContains(helperModel.connections.single().receivedTexts(), "I need help")
    assertEquals(
      setOf("wf@1/router@1/helper@1" to "wf@1/router@1"),
      events.filter { it.author == "helper" }.map { it.nodeInfo?.path to it.isolationScope }.toSet(),
    )
    // The helper ends without an output, so the task still waits for one and capture never runs.
    assertEquals(emptyList(), events.mapNotNull { it.output })
  }

  @Test
  fun taskNode_inTheGraph_liveTransferHandedBack_finishesAndGoesOnThroughItsEdge() = runBlocking {
    // Arrange: the helper hands the user back once thanked, and the task then finishes.
    val log = mutableListOf<String>()
    val helperModel =
      LiveNodeModel("helper", listOf(listOf(modelMessage("Moved it."), transferTo("router"))), log)
    val routerModel =
      LiveNodeModel(
        "router",
        listOf(listOf(transferTo("helper")), listOf(finishTask("result" to "moved"))),
        log,
      )
    val router = router(routerModel, helperModel)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("move my visit"))

    // Act: the queue stays open, so only the workflow's end ends the run.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, router), Edge(router, CaptureInput("capture")))),
        queue,
      ) { event ->
        if (event.contentText() == "Moved it.") queue.sendContent(userMessage("thanks"))
      }

    // Assert: the task's second run hands its output on through the task node's edge.
    assertEquals(
      listOf(mapOf("result" to "moved"), mapOf("received" to mapOf("result" to "moved"))),
      events.mapNotNull { it.output },
    )
    assertEquals(
      listOf(
        "router connect",
        "router close",
        "helper connect",
        "helper close",
        "router connect",
        "router close",
      ),
      log,
    )
    assertEquals(
      listOf("wf@1/router@2"),
      events.filter { it.output != null && it.author == "router" }.map { it.nodeInfo?.path },
    )
  }

  @Test
  fun taskNode_terminalInTheGraph_liveTransferHandedBack_givesTheWorkflowItsOutput() = runBlocking {
    val helperModel = LiveNodeModel("helper", listOf(listOf(transferTo("router"))))
    val routerModel =
      LiveNodeModel(
        "router",
        listOf(listOf(transferTo("helper")), listOf(finishTask("result" to "moved"))),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("move my visit"))

    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, router(routerModel, helperModel)))), queue)

    // The task's second run stands for the terminal node, so its one output is the workflow's.
    val output = events.single { it.output != null }
    assertEquals(mapOf("result" to "moved"), output.output)
    assertEquals(listOf("wf@1/router@2", "wf@1"), output.nodeInfo?.outputFor)
    assertEquals(2, routerModel.connections.size)
  }

  @Test
  fun chatNode_liveRun_talksUntilTheQueueCloses() = runBlocking {
    val model = LiveNodeModel("greeter", listOf(listOf(modelMessage("Hi!"), modelMessage("Bye!"))))
    val greeter = LlmAgent(name = "greeter", model = model, mode = AgentMode.CHAT)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))

    // Act: the user answers the first reply, then hangs up after the second.
    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, greeter))), queue) { event ->
        when (event.contentText()) {
          "Hi!" -> queue.sendContent(userMessage("goodbye"))
          "Bye!" -> queue.close()
        }
      }

    assertEquals(listOf("Hi!", "Bye!"), events.filter { it.author == "greeter" }.replies())
    val connection = model.connections.single()
    assertEquals(listOf("hello", "goodbye"), connection.receivedTexts())
    assertTrue(connection.closed)
    assertEquals(emptyList(), events.mapNotNull { it.output })
  }

  @Test
  fun chatNode_inANestedWorkflow_talksLiveUntilTheQueueCloses() = runBlocking {
    val model = LiveNodeModel("greeter", listOf(listOf(modelMessage("Hi!"), modelMessage("Bye!"))))
    val greeter = LlmAgent(name = "greeter", model = model, mode = AgentMode.CHAT)
    val inner = Workflow("inner", listOf(Edge(Start, greeter)))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))

    // Act: the user answers the first reply, then hangs up after the second.
    val events =
      runLiveWorkflow(Workflow("outer", listOf(Edge(Start, inner))), queue) { event ->
        when (event.contentText()) {
          "Hi!" -> queue.sendContent(userMessage("goodbye"))
          "Bye!" -> queue.close()
        }
      }

    assertEquals(listOf("Hi!", "Bye!"), events.replies())
    assertEquals(listOf("hello", "goodbye"), model.connections.single().receivedTexts())
    assertTrue(model.connections.single().closed)
  }

  @Test
  fun chatNode_liveTaskDelegation_closesItsConnectionWhileTheTaskRuns() = runBlocking {
    // Arrange: the chat delegates the booking; the task asks for a date and finishes on the answer.
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?"), finishTask("result" to "booked Friday"))),
        log = log,
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
          listOf(modelMessage("Booked.")),
        ),
        log = log,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel))))),
        queue,
      ) { event ->
        when (event.contentText()) {
          "Which date?" -> queue.sendContent(userMessage("Friday"))
          "Booked." -> queue.close()
        }
      }

    // Assert: the task is the queue's only reader, and the chat resumes on a new connection.
    assertEquals(
      listOf(
        "planner connect",
        "planner close",
        "booker connect",
        "booker close",
        "planner connect",
        "planner close",
      ),
      log,
    )
    assertEquals("Friday", taskModel.connections.single().receivedTexts().last())
    // The chat's new connection does not hear the user's reply to its task.
    assertEquals(listOf("plan a trip"), chatModel.connections[1].receivedTexts())
    val answer = chatModel.connections[1].receivedResponses().single()
    assertEquals("booker", answer.name)
    assertEquals(mapOf("result" to "booked Friday"), answer.response)
    assertEquals(
      "Booked.",
      events.last { it.author == "planner" && it.content != null }.contentText(),
    )
  }

  // A node records no answer for a background call its round's end stopped, so none ever comes.
  @Test
  fun chatNode_liveTaskDelegationWhileABackgroundCallRuns_leavesTheCallOutOfTheNextRound() {
    runBlocking {
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))))
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(
            listOf(
              modelFunctionCall("lookup", id = "b1"),
              modelFunctionCall("booker", mapOf("request" to "book a trip")),
            ),
            listOf(modelMessage("Booked.")),
          ),
        )
      val planner =
        LlmAgent(
          name = "planner",
          model = chatModel,
          tools = listOf(nonBlockingTool("lookup") { awaitCancellation() }),
          subAgents = listOf(booker(taskModel)),
          mode = AgentMode.CHAT,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("plan a trip"))

      // Act: the user's next words make the chat delegate, which ends its round.
      val events =
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
          if (event.functionCalls().any { it.name == "lookup" }) {
            queue.sendContent(userMessage("book it"))
          }
          if (event.contentText() == "Booked.") queue.close()
        }

      // Assert: the call is stored, but the chat's next round opens without it.
      assertTrue(events.any { event -> event.functionCalls().any { it.name == "lookup" } })
      val history = chatModel.requests[1].contents.flatMap { it.parts }
      assertEquals(listOf("booker"), history.mapNotNull { it.functionCall?.name })
    }
  }

  /** A model turn calling [tools] beside the `booker` task. */
  private fun delegatingTurn(vararg tools: String, id: String? = null, taskId: String? = null) =
    Content(
      Role.MODEL,
      tools.map { Part(functionCall = FunctionCall(it, emptyMap(), id = id)) } +
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"), id = taskId)),
    )

  /** Queues a caller [FunctionResponse] to [id] / [name] with [body]. */
  private fun LiveRequestQueue.sendAnswer(
    id: String?,
    name: String,
    body: Map<String, Any?> = mapOf("ok" to true),
  ) =
    sendContent(
      Content(
        Role.USER,
        listOf(Part(functionResponse = FunctionResponse(id = id, name = name, response = body))),
      )
    )

  /** Runs [planner] live with initial [messages] until `"Booked."`. */
  private suspend fun runLiveChat(
    planner: LlmAgent,
    vararg messages: String = arrayOf("book"),
    extraEdges: List<Edge> = emptyList(),
    onQueue: (LiveRequestQueue) -> Unit = {},
    runConfig: RunConfig? = null,
    onEvent: (LiveRequestQueue, Event) -> Unit = { _, _ -> },
  ): List<Event> {
    val queue = LiveRequestQueue().apply { for (m in messages) sendContent(userMessage(m)) }
    onQueue(queue)
    val workflow = Workflow("wf", listOf(Edge(Start, planner)) + extraEdges)
    return withTimeout(3.seconds) {
      runLiveWorkflow(workflow, queue, runConfig = runConfig) { e ->
        onEvent(queue, e)
        if (e.contentText() == "Booked.") queue.close()
      }
    }
  }

  private fun bookingTask(log: MutableList<String> = mutableListOf()) =
    LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)

  private fun approveTool() =
    DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })

  @Test
  fun chatNode_liveTurnDelegatingBesideTwoBackgroundCalls_answersBothBeforeTheTask() {
    runBlocking { assertNotifyAnswersBeforeTheTask(nonBlockingTool("lookup") { "found" }, "found") }
  }

  @Test
  fun chatNode_liveTurnMixingAToolAndABackgroundCallBesideATask_waitsForTheBackgroundAnswer() =
    runBlocking {
      assertNotifyAnswersBeforeTheTask(DummyTool("lookup", onRun = { _, _ -> "sunny" }), "sunny")
      // As on the wire, where turnComplete follows the calls on its own.
      assertNotifyAnswersBeforeTheTask(
        DummyTool("lookup", onRun = { _, _ -> "sunny" }),
        "sunny",
        turn = listOf(partOfTurn(delegatingTurn("lookup", "notify")), SIGNAL),
      )
    }

  private suspend fun assertNotifyAnswersBeforeTheTask(
    lookup: BaseTool,
    lookupResult: String,
    turn: List<Content> = listOf(delegatingTurn("lookup", "notify")),
  ) {
    val heard = CompletableDeferred<Unit>()
    val script = turn + roleLessAudio()
    val chatModel = LiveNodeModel("planner", listOf(script, listOf(modelMessage("Booked."))))
    val notify =
      nonBlockingTool("notify") {
        heard.await()
        "sent"
      }
    val planner = planner(chatModel, booker(bookingTask()), tools = listOf(lookup, notify))
    var openWhenHeard: Boolean? = null
    var answersAtDelegation: List<String>? = null
    val events =
      runLiveChat(planner) { _, e ->
        if (answersAtDelegation == null && e.functionCalls().any { it.name == "booker" }) {
          answersAtDelegation = chatModel.connections[0].receivedResponses().map { it.name }
        }
        if (e.author == "planner" && e.hasAudio()) {
          openWhenHeard = !chatModel.connections[0].closed
          heard.complete(Unit)
        }
      }
    assertEquals(true, openWhenHeard)
    // The lookup answer alone kept the call held; it went out with the speech that answer prompted.
    assertEquals(listOf("lookup"), answersAtDelegation)
    assertEquals(
      listOf("call lookup", "call notify", "call booker", "answer lookup", "answer notify"),
      events.functionSteps("planner"),
    )
    assertEquals(
      listOf(mapOf("result" to lookupResult), mapOf("result" to "sent")),
      events
        .filter { it.author == "planner" }
        .flatMap { it.functionResponses() }
        .map { it.response },
    )
    assertEquals(
      listOf("lookup", "notify", "booker"),
      chatModel.connections[1].receivedResponses().map { it.name },
    )
  }

  @Test
  fun chatNode_earlierTurnsBackgroundAnswerDuringADelegatingStep_leavesTheStepOpen() {
    runBlocking {
      // Arrange: run in order, notify starts once the earlier turn's lookup has answered, which
      // lookup does only after the delegating step started.
      val script = listOf(modelFunctionCall("lookup", emptyMap()), delegatingTurn("notify"))
      val chatModel = LiveNodeModel("planner", listOf(script, listOf(modelMessage("Booked."))))
      val lookup =
        DummyTool("lookup") { _, _ ->
          chatModel.connections[0].reads.first { it >= 3 }
          "found"
        }
      val notify = DummyTool("notify") { _, _ -> "sent" }
      val planner = planner(chatModel, booker(bookingTask()), tools = listOf(lookup, notify))
      val sequential = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)
      val events =
        runLiveChat(planner, "look it up", runConfig = sequential) { queue, e ->
          if (e.functionCalls().any { it.name == "lookup" }) {
            queue.sendContent(userMessage("book it"))
          }
        }
      assertEquals(
        listOf("call lookup", "answer lookup", "call notify", "call booker", "answer notify"),
        events.functionSteps("planner"),
      )
    }
  }

  @Test
  fun chatNode_liveTurnSendingItsCallsInSeparateMessages_answersThemBeforeTheTask() {
    runBlocking {
      // Arrange: one turn splits its calls across messages, then streams thought and audio.
      val heardOnce = CompletableDeferred<Unit>()
      val firstAudio = audio()
      val turn =
        listOf(
          partOfTurn(modelFunctionCall("cache", emptyMap())),
          partOfTurn(modelFunctionCall("lookup", emptyMap())),
          partOfTurn(modelFunctionCall("notify", emptyMap())),
          partOfTurn(modelFunctionCall("booker", mapOf("request" to "book"))),
          partOfTurn(modelMessage(Part(text = "thinking", thought = true))),
          firstAudio,
        )
      var audioDelivered = false
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(turn, listOf(modelMessage("Booked."))),
          beforeResponse = { if (it === firstAudio) audioDelivered = true },
        )
      val cache =
        DummyTool("cache") { _, _ ->
          heardOnce.await()
          "warm"
        }
      val lookup =
        nonBlockingTool("lookup") {
          heardOnce.await()
          "found"
        }
      val notify =
        nonBlockingTool("notify") {
          heardOnce.await()
          "sent"
        }
      val planner = planner(chatModel, booker(bookingTask()), tools = listOf(cache, lookup, notify))

      // Act: the caller hangs up once the chat replies after the task.
      var delegationSeenAfterAudio: Boolean? = null
      var openOnSpeech: Boolean? = null
      val events =
        runLiveChat(planner) { _, event ->
          if (event.functionCalls().any { it.name == "booker" }) {
            delegationSeenAfterAudio = audioDelivered
          }
          if (event.author == "planner" && event.hasAudio()) {
            openOnSpeech = !chatModel.connections[0].closed
            heardOnce.complete(Unit)
          }
        }

      // Assert: thought stayed held until audio; every call answered before the task ran.
      assertEquals(true, delegationSeenAfterAudio)
      val bookerIdx = events.indexOfFirst { it.functionCalls().any { c -> c.name == "booker" } }
      val thoughtIdx = events.indexOfFirst {
        it.content?.parts?.any { p -> p.thought == true } == true
      }
      val firstAudioIdx = events.indexOfFirst { it.author == "planner" && it.hasAudio() }
      assertTrue(bookerIdx in 0 until thoughtIdx && thoughtIdx < firstAudioIdx)
      assertEquals(true, openOnSpeech)
      val steps = events.functionSteps("planner")
      assertEquals(listOf("call cache", "call lookup", "call notify", "call booker"), steps.take(4))
      assertEquals(listOf("answer cache", "answer lookup", "answer notify"), steps.drop(4).sorted())
      assertEquals(emptyList(), chatModel.connections[0].receivedResponses())
      val nextAnswers = chatModel.connections[1].receivedResponses().map { it.name }
      assertEquals(listOf("cache", "lookup", "notify"), nextAnswers.dropLast(1).sorted())
      assertEquals("booker", nextAnswers.last())
    }
  }

  @Test
  fun chatNode_turnBoundaryByVoiceActivityOrText_stopsEarlierCallsAtASplitDelegation() {
    runBlocking {
      // Arrange: each turn boundary stops an uncompleted call before an IN_PROGRESS split turn.
      for (boundary in
        listOf("interrupted", "voiceActivity", "audioStreamEnd", "activity", "typed")) {
        val prefix =
          when (boundary) {
            "interrupted" -> listOf(modelFunctionCall("watch", emptyMap()), TURN_INTERRUPTED)
            "voiceActivity" -> listOf(modelFunctionCall("watch", emptyMap()), VOICE_ACTIVITY_START)
            else -> listOf(modelFunctionCall("watch", emptyMap()))
          }
        val script =
          prefix +
            inProgressTurn(modelFunctionCall("lookup", emptyMap())) +
            modelFunctionCall("booker", mapOf("request" to "book"))
        val chatModel =
          LiveNodeModel(
            "planner",
            listOf(script, listOf(modelMessage("Booked."))),
            completesTurns = false,
          )
        val watch = nonBlockingTool("watch") { awaitCancellation() }
        val lookup =
          nonBlockingTool("lookup") {
            chatModel.connections[0].reads.first { it >= script.size + 1 }
            "found"
          }
        val planner = planner(chatModel, booker(bookingTask()), tools = listOf(watch, lookup))

        val events =
          runLiveChat(planner, "start") { queue, event ->
            if (event.functionCalls().any { it.name == "watch" }) {
              when (boundary) {
                "audioStreamEnd" -> queue.sendRealtime(RealtimeInput.AudioStreamEnd)
                "activity" -> queue.sendRealtime(RealtimeInput.ActivityStart)
                "typed" -> queue.sendContent(userMessage("book"))
                else -> queue.sendRealtime(audioSaying("go"))
              }
            }
          }

        // Assert: only the delegating turn's lookup waited and survived into the next round.
        assertEquals(
          listOf("call watch", "call lookup", "answer lookup", "call booker"),
          events.functionSteps("planner"),
          message = "boundary=$boundary",
        )
        val history = chatModel.requests[1].contents.flatMap { it.parts }
        assertEquals(
          listOf("lookup", "booker"),
          history.mapNotNull { it.functionCall?.name },
          message = "boundary=$boundary",
        )
        assertEquals(
          listOf("lookup", "booker"),
          chatModel.connections[1].receivedResponses().map { it.name },
          message = "boundary=$boundary",
        )
      }
    }
  }

  @Test
  fun chatNode_lateInputTranscriptionBetweenSplitMessages_keepsTheEarlierCall() {
    runBlocking {
      // Arrange: a late non-empty or empty user transcription arrives mid-turn before booker.
      for (transcript in listOf("book a trip", "")) {
        val turn =
          listOf(
            partOfTurn(modelFunctionCall("lookup", emptyMap())),
            heard(transcript),
            modelFunctionCall("booker", mapOf("request" to "book")),
          )
        val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))))
        val lookup =
          nonBlockingTool("lookup") {
            chatModel.connections[0].reads.first { it >= 4 }
            "found"
          }
        val planner = planner(chatModel, booker(bookingTask()), tools = listOf(lookup))

        val events = runLiveChat(planner)

        assertEquals(
          listOf("call lookup", "answer lookup", "call booker"),
          events.functionSteps("planner"),
          message = "transcript='$transcript'",
        )
        assertEquals(
          listOf("lookup", "booker"),
          chatModel.connections[1].receivedResponses().map { it.name },
          message = "transcript='$transcript'",
        )
      }
    }
  }

  @Test
  fun chatNode_splitTurnDelegatingBeforeAnotherParallelCall_answersBothBeforeTheTask() =
    runBlocking {
      // Arrange: one split turn calls lookup, delegates to booker, then calls notify.
      val turn =
        listOf(
          partOfTurn(modelFunctionCall("lookup", emptyMap())),
          partOfTurn(modelFunctionCall("booker", mapOf("request" to "book"))),
          modelFunctionCall("notify", emptyMap()),
        )
      val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))))
      val lookupDone = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          chatModel.connections[0].reads.first { it >= 4 }
          lookupDone.complete(Unit)
          "found"
        }
      val notify =
        nonBlockingTool("notify") {
          lookupDone.await()
          "sent"
        }
      val planner = planner(chatModel, booker(bookingTask()), tools = listOf(lookup, notify))

      val events = runLiveChat(planner)

      // Assert: both lookup and notify answered before booker ran and reached the next connection.
      assertEquals(
        listOf("call lookup", "call notify", "answer lookup", "answer notify", "call booker"),
        events.functionSteps("planner"),
      )
      assertEquals(
        listOf("lookup", "notify", "booker"),
        chatModel.connections[1].receivedResponses().map { it.name },
      )
    }

  @Test
  fun chatNode_splitTurnUnpairedTransferAfterDelegation_endsStepWithoutTransferring() =
    runBlocking {
      val turn =
        listOf(
          partOfTurn(modelFunctionCall("lookup", emptyMap())),
          partOfTurn(modelFunctionCall("booker", mapOf("request" to "book"))),
          modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "support")),
        )
      val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))))
      val supportModel = LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))))
      val lookup =
        nonBlockingTool("lookup") {
          chatModel.connections[0].reads.first { it >= 4 }
          "found"
        }
      val support = LlmAgent("support", supportModel, "Helps.")
      val planner = planner(chatModel, booker(bookingTask()), support, tools = listOf(lookup))

      val events = runLiveChat(planner) { q, e -> if (e.contentText() == "Hi, support.") q.close() }

      assertTrue(supportModel.connections.isEmpty())
      assertEquals(listOf("call lookup", "call booker"), events.functionSteps("planner"))
      assertTrue(events.any { it.contentText() == "Booked." })
    }

  @Test
  fun chatNode_trailingCallAfterEmittedDelegation_answersAndReachesNextConnection() {
    runBlocking {
      val silent = Content(role = null, parts = emptyList())
      val turn =
        listOf(
          partOfTurn(modelFunctionCall("approve", id = "a1")),
          partOfTurn(modelFunctionCall("booker", mapOf("request" to "book"))),
          modelFunctionCall("notify", emptyMap()),
          silent,
          silent,
        )
      val notifyDone = CompletableDeferred<Unit>()
      val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))))
      val notify =
        nonBlockingTool("notify") {
          chatModel.connections[0].reads.first { it >= 4 }
          notifyDone.complete(Unit)
          "sent"
        }
      val planner = planner(chatModel, booker(bookingTask()), tools = listOf(approveTool(), notify))

      var notifyDoneAtAnswer = false
      val events =
        runLiveChat(planner) { queue, event ->
          if (event.functionCalls().any { it.name == "notify" }) {
            notifyDoneAtAnswer = notifyDone.isCompleted
            queue.sendAnswer("a1", "approve")
          }
        }

      assertEquals(true, notifyDoneAtAnswer)
      assertEquals(
        listOf("call approve", "call booker", "call notify", "answer notify"),
        events.functionSteps("planner"),
      )
      assertEquals(
        listOf("approve", "booker", "notify"),
        chatModel.connections[1].receivedResponses().map { it.name },
      )
    }
  }

  @Test
  fun chatNode_reusingAnsweredCallIdAtDelegation_waitsForAnswerAndWrite() {
    runBlocking {
      val notifyReturned = CompletableDeferred<Unit>()
      var notifyDoneAtApprove: Boolean? = null
      runReusedIdDelegation(
        scripts = { turn2, silent ->
          listOf(
            listOf(modelFunctionCall("lookup", id = "c1"), roleLessAudio(), turn2, silent, silent),
            listOf(modelMessage("Booked.")),
          )
        },
        completesTurns = true,
        writeConnection = 0,
        onNotify = { model ->
          model.connections[0].reads.first { it >= 4 }
          notifyReturned.complete(Unit)
        },
      ) { queue, event ->
        if (event.author == "planner" && event.hasAudio()) queue.sendContent(userMessage("book"))
        if (event.functionCalls().any { it.name == "approve" }) {
          notifyDoneAtApprove = notifyReturned.isCompleted
          queue.sendAnswer("a1", "approve")
        }
      }
      assertEquals(true, notifyDoneAtApprove)
    }
  }

  @Test
  fun chatNode_sameTurnReusingAnsweredCallIdAcrossReconnect_waitsForNewAnswerWrite() {
    runBlocking {
      var prompted = false
      runReusedIdDelegation(
        scripts = { msg2, silent ->
          listOf(
            listOf(modelFunctionCall("lookup", id = "c1"), roleLessAudio(), msg2, GO_AWAY),
            listOf(silent, SIGNAL, silent, SIGNAL, silent, SIGNAL),
            listOf(modelMessage("Booked.")),
          )
        },
        completesTurns = false,
        writeConnection = 1,
        onNotify = { it.reconnected.await() },
      ) { queue, event ->
        if (!prompted && event.author == "planner" && event.hasAudio()) {
          prompted = true
          queue.sendRealtime(audioSaying("go"))
        }
        if (event.functionCalls().any { it.name == "approve" }) queue.sendAnswer("a1", "approve")
      }
    }
  }

  private suspend fun runReusedIdDelegation(
    scripts: (Content, Content) -> List<List<Content>>,
    completesTurns: Boolean,
    writeConnection: Int,
    onNotify: suspend (LiveNodeModel) -> Unit,
    onEvent: (LiveRequestQueue, Event) -> Unit,
  ) {
    val turn2 =
      modelMessage(
        Part(functionCall = FunctionCall("notify", emptyMap(), id = "c1")),
        Part(functionCall = FunctionCall("approve", emptyMap(), id = "a1")),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val silent = Content(role = null, parts = emptyList())
    var modelRef: LiveNodeModel? = null
    val chatModel =
      LiveNodeModel(
        "planner",
        scripts(turn2, silent),
        completesTurns = completesTurns,
        beforeSend = { content ->
          if (content.parts.any { it.functionResponse?.name == "notify" }) {
            checkNotNull(modelRef).connections[writeConnection].reads.first { it >= 5 }
          }
        },
      )
    modelRef = chatModel
    val notify =
      nonBlockingTool("notify") {
        onNotify(chatModel)
        "sent"
      }
    val tools = listOf(nonBlockingTool("lookup") { "found" }, approveTool(), notify)
    val events =
      runLiveChat(
        planner(chatModel, booker(bookingTask()), tools = tools),
        "start",
        onEvent = onEvent,
      )
    assertEquals(
      listOf("lookup", "approve", "notify"),
      chatModel.connections[writeConnection].receivedResponses().map { it.name },
    )
    assertEquals(
      listOf(
        "call lookup",
        "answer lookup",
        "call notify",
        "call approve",
        "call booker",
        "answer notify",
      ),
      events.functionSteps("planner"),
    )
    assertTrue(events.any { it.contentText() == "Booked." })
  }

  @Test
  fun chatNode_liveTurnWithALongRunningAndABackgroundCallBesideATask_waitsOnTheCallerAfterward() =
    runBlocking {
      assertCallerAnswersApproveBeforeTheTask(nonBlockingTool("notify") { "sent" })
    }

  @Test
  fun chatNode_liveTurnWithALongRunningAndAPlainToolBesideATask_waitsOnTheCallerAfterward() =
    runBlocking {
      assertCallerAnswersApproveBeforeTheTask()
    }

  @Test
  fun chatNode_callerAnswersLongRunningCallAndModelCompletesTurn_endsTheStep() = runBlocking {
    val silent = Content(role = null, parts = emptyList())
    assertCallerAnswersApproveBeforeTheTask(afterCalls = listOf(silent, silent))
  }

  @Test
  fun chatNode_modelSpeaksTextWhileWaitingOnCaller_keepsTheStepOpen() = runBlocking {
    assertCallerAnswersApproveBeforeTheTask(
      afterCalls = listOf(modelMessage("Please approve."), roleLessAudio()),
      answerOnText = "Please approve.",
      expectedChatAnswers = listOf("notify", "approve"),
    )
  }

  @Test
  fun chatNode_emptyInputTranscriptionWhileWaitingOnCaller_keepsTheStepOpen() = runBlocking {
    assertCallerAnswersApproveBeforeTheTask(
      afterCalls = listOf(heard(""), modelMessage("Please approve."), roleLessAudio()),
      answerOnText = "Please approve.",
      expectedChatAnswers = listOf("notify", "approve"),
    )
  }

  @Test
  fun chatNode_roleLessAudioBeforeSiblingAnswerIsWritten_keepsTheStepOpen() = runBlocking {
    val audioSeen = CompletableDeferred<Unit>()
    assertCallerAnswersApproveBeforeTheTask(
      afterCalls = listOf(roleLessAudio(), roleLessAudio()),
      beforeSend = {
        if (it.parts.any { p -> p.functionResponse?.name == "notify" }) audioSeen.await()
      },
      onEvent = { if (it.author == "planner" && it.hasAudio()) audioSeen.complete(Unit) },
    )
  }

  @Test
  fun chatNode_callerTypesWhileRegularToolRunsBesideLongRunningAndTask_laterTextEndsStep() =
    runBlocking {
      val scripts =
        listOf(
          listOf(delegatingTurn("approve", "notify"), modelMessage("Okay."), modelMessage("Wait.")),
          listOf(modelMessage("Booked.")),
        )
      val typed = CompletableDeferred<Unit>()
      val chatModel =
        LiveNodeModel(
          "planner",
          scripts,
          beforeSend = { if (it.text() == "never mind") typed.complete(Unit) },
        )
      val taskModel = bookingTask()
      lateinit var queue: LiveRequestQueue
      val notify =
        DummyTool("notify") { _, _ ->
          queue.sendContent(userMessage("never mind"))
          typed.await()
          "sent"
        }
      val planner = planner(chatModel, booker(taskModel), tools = listOf(approveTool(), notify))
      val events = runLiveChat(planner, onQueue = { queue = it })
      assertEquals(listOf("book", "never mind"), chatModel.connections[0].receivedTexts())
      assertEquals(1, taskModel.connections.size)
      assertTrue(events.any { it.contentText() == "Booked." })
    }

  @Test
  fun chatNode_reusedCallIdAcrossRounds_waitsOnLongRunningCall() = runBlocking {
    val lookupC2 =
      Content(
        Role.MODEL,
        listOf(Part(functionCall = FunctionCall("lookup", emptyMap(), id = "c2"))),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(delegatingTurn("lookup", id = "c1", taskId = "b1")),
          listOf(delegatingTurn("approve", id = "c1", taskId = "b2"), roleLessAudio()),
          listOf(lookupC2, delegatingTurn("approve", id = "c2", taskId = "b3"), roleLessAudio()),
          listOf(modelMessage("Booked.")),
        ),
      )
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(
          listOf(finishTask("result" to "b1")),
          listOf(finishTask("result" to "b2")),
          listOf(finishTask("result" to "b3")),
        ),
      )
    val tools = listOf(DummyTool("lookup", onRun = { _, _ -> "ok" }), approveTool())
    val planner = planner(chatModel, booker(taskModel), tools = tools)
    val approvedIds = mutableListOf<String>()
    val events =
      runLiveChat(planner) { queue, e ->
        e.functionCalls()
          .firstOrNull { it.name == "approve" }
          ?.let {
            approvedIds += it.id.orEmpty()
            queue.sendAnswer(it.id, "approve")
          }
      }
    assertEquals(listOf("c1", "c2"), approvedIds)
    assertEquals(3, taskModel.connections.size)
    assertTrue(events.any { it.contentText() == "Booked." })
  }

  @Test
  fun chatNode_parallelSingleTurnNodeInputWhileWaitingOnCaller_keepsTheStepOpen() = runBlocking {
    val released = CompletableDeferred<Unit>()
    val helperInjected = CompletableDeferred<Unit>()
    val helperDone = CompletableDeferred<Unit>()
    val gate =
      node<Any?, String>("gate") { _, _ ->
        released.await()
        "side input"
      }
    val helperModel =
      DummyModel("helper") {
        flow {
          helperInjected.complete(Unit)
          helperDone.await()
          emit(LlmResponse(content = modelMessage("helper done")))
        }
      }
    val helper = LlmAgent(name = "helper", model = helperModel, mode = AgentMode.SINGLE_TURN)
    assertCallerAnswersApproveBeforeTheTask(
      afterCalls = listOf(modelMessage("Please approve."), roleLessAudio()),
      answerOnText = "Please approve.",
      expectedChatAnswers = listOf("notify", "approve"),
      beforeResponse = { if (it.text() == "Please approve.") helperInjected.await() },
      extraEdges = listOf(Edge(Start, gate), Edge(gate, helper)),
      onEvent = { e ->
        if (e.functionCalls().any { it.name == "approve" }) released.complete(Unit)
        if (e.contentText() == "Please approve.") helperDone.complete(Unit)
      },
    )
  }

  private suspend fun assertCallerAnswersApproveBeforeTheTask(
    notify: BaseTool = DummyTool("notify", onRun = { _, _ -> "sent" }),
    afterCalls: List<Content> = listOf(Content(role = null, parts = emptyList()), roleLessAudio()),
    answerOnText: String? = null,
    expectedChatAnswers: List<String> = listOf("approve", "notify"),
    beforeSend: suspend (Content) -> Unit = {},
    beforeResponse: suspend (Content) -> Unit = {},
    extraEdges: List<Edge> = emptyList(),
    onEvent: (Event) -> Unit = {},
  ) {
    val log = mutableListOf<String>()
    val scripts =
      listOf(
        listOf(delegatingTurn("approve", "notify")) + afterCalls,
        listOf(modelMessage("Booked.")),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        scripts,
        log,
        beforeSend = beforeSend,
        beforeResponse = beforeResponse,
      )
    val taskModel = bookingTask(log)
    val approve = approveTool()
    val planner = planner(chatModel, booker(taskModel), tools = listOf(approve, notify))
    var approveId: String? = null
    val events =
      runLiveChat(planner, extraEdges = extraEdges) { queue, e ->
        onEvent(e)
        e.functionCalls().firstOrNull { it.name == "approve" }?.let { approveId = it.id }
        val ready =
          if (answerOnText == null) e.functionCalls().any { it.name == "approve" }
          else e.contentText() == answerOnText
        if (ready && approveId != null) queue.sendAnswer(approveId, "approve")
      }
    assertEquals(expectedChatAnswers, chatModel.connections[0].receivedResponses().map { it.name })
    assertEquals(emptyList(), taskModel.connections.single().receivedResponses())
    val chatRound = listOf("planner connect", "planner close")
    assertEquals(chatRound + listOf("booker connect", "booker close") + chatRound, log)
    assertEquals(
      listOf("call approve", "call notify", "call booker", "answer notify"),
      events.functionSteps("planner"),
    )
  }

  @Test
  fun chatNode_backgroundAnswerSentInRestartHistory_letsTurnCompleteEndTheStep() {
    runBlocking {
      val notifyDelivered = CompletableDeferred<Unit>()
      val silent = Content(role = null, parts = emptyList())
      val scripts =
        listOf(
          listOf(delegatingTurn("notify", "approve"), GO_AWAY),
          listOf(silent, silent, silent),
          listOf(modelMessage("Booked.")),
        )
      val chatModel =
        LiveNodeModel("planner", scripts, stallOn = "hold") {
          if (it === GO_AWAY) notifyDelivered.await()
        }
      val taskModel = bookingTask()
      val approve = approveTool()
      val planner =
        planner(
          chatModel,
          booker(taskModel),
          tools = listOf(nonBlockingTool("notify") { "sent" }, approve),
        )
      var approveId: String? = null
      val events =
        runLiveChat(
          planner,
          "book",
          "hold",
          onQueue = { q ->
            chatModel.reconnected.invokeOnCompletion { q.sendAnswer(approveId, "approve") }
          },
        ) { _, e ->
          e.functionCalls().firstOrNull { it.name == "approve" }?.let { approveId = it.id }
          if (e.functionResponses().any { it.name == "notify" }) notifyDelivered.complete(Unit)
        }
      assertEquals(
        listOf("notify", "approve"),
        chatModel.connections[1].receivedResponses().map { it.name },
      )
      assertEquals(emptyList(), taskModel.connections.single().receivedResponses())
      assertTrue(events.any { it.contentText() == "Booked." })
    }
  }

  @Test
  fun chatNode_callerAnsweringABackgroundCallItself_stillWaitsForTheCallsOwnAnswer() {
    runBlocking {
      val heardTwice = CompletableDeferred<Unit>()
      val script = listOf(delegatingTurn("lookup", "notify"), roleLessAudio(), roleLessAudio())
      val chatModel = LiveNodeModel("planner", listOf(script, listOf(modelMessage("Booked."))))
      val notify =
        nonBlockingTool("notify") {
          heardTwice.await()
          "sent"
        }
      val planner =
        planner(
          chatModel,
          booker(bookingTask()),
          tools = listOf(nonBlockingTool("lookup") { "found" }, notify),
        )
      var notifyId: String? = null
      var heard = 0
      val events =
        runLiveChat(planner) { queue, e ->
          e.functionCalls().firstOrNull { it.name == "notify" }?.let { notifyId = it.id }
          if (e.author == "planner" && e.hasAudio()) {
            if (++heard == 1) queue.sendAnswer(notifyId, "notify", mapOf("by" to "caller"))
            else heardTwice.complete(Unit)
          }
        }
      assertEquals(
        listOf("call lookup", "call notify", "call booker", "answer lookup", "answer notify"),
        events.functionSteps("planner"),
      )
      assertEquals(
        listOf(mapOf("result" to "found"), mapOf("result" to "sent")),
        events
          .filter { it.author == "planner" }
          .flatMap { it.functionResponses() }
          .map { it.response },
      )
    }
  }

  @Test
  fun chatNode_liveSignalWhileADelegatingStepWaits_keepsTheStepHeld() {
    runBlocking {
      val script = listOf(delegatingTurn("notify"), SIGNAL)
      val chatModel = LiveNodeModel("planner", listOf(script, listOf(modelMessage("Booked."))))
      val notify =
        nonBlockingTool("notify") {
          chatModel.connections[0].reads.first { it >= 3 }
          "sent"
        }
      val planner = planner(chatModel, booker(bookingTask()), tools = listOf(notify))
      var closedAtDelegation: Boolean? = null
      val events =
        runLiveChat(planner) { _, e ->
          if (e.functionCalls().any { it.name == "booker" }) {
            closedAtDelegation = chatModel.connections[0].closed
          }
        }
      assertEquals(true, closedAtDelegation)
      assertEquals(
        listOf("call notify", "call booker", "answer notify"),
        events.functionSteps("planner"),
      )
    }
  }

  @Test
  fun chatNode_liveStepEndingWithAToolAnswerStillQueued_keepsTheAnswerFromTheTask() {
    runBlocking {
      val scripts =
        listOf(listOf(delegatingTurn("lookup", "notify")), listOf(modelMessage("Booked.")))
      val chatModel = LiveNodeModel("planner", scripts, stallOn = "hold")
      val taskModel = bookingTask()
      val lookup = DummyTool("lookup", onRun = { _, _ -> "sunny" })
      val notify =
        nonBlockingTool("notify") {
          chatModel.connections[0].reads.first { it >= 2 }
          "sent"
        }
      val planner = planner(chatModel, booker(taskModel), tools = listOf(lookup, notify))
      val events = runLiveChat(planner, "book", "hold")
      assertEquals(
        listOf("call lookup", "call notify", "call booker", "answer lookup", "answer notify"),
        events.functionSteps("planner"),
      )
      assertEquals(emptyList(), taskModel.connections.single().receivedResponses())
      assertEquals(
        listOf("lookup", "notify", "booker"),
        chatModel.connections[1].receivedResponses().map { it.name },
      )
    }
  }

  @Test
  fun chatNode_startedByRunNode_liveTransferBesideATaskAndABackgroundCall_handsOverAfterTheTask() =
    runBlocking {
      val log = mutableListOf<String>()
      val transfer =
        Part(functionCall = FunctionCall("transfer_to_agent", mapOf("agent_name" to "support")))
      val turn = delegatingTurn("notify").let { it.copy(parts = it.parts + transfer) }
      val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)
      val support =
        LlmAgent(
          "support",
          LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))), log),
          "Helps.",
        )
      val notify = nonBlockingTool("notify") { awaitCancellation() }
      val planner = planner(chatModel, booker(bookingTask(log)), support, tools = listOf(notify))
      val queue = LiveRequestQueue().apply { sendContent(userMessage("plan a trip")) }
      val unused =
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(planner)))), queue) { e ->
          if (e.contentText() == "Hi, support.") queue.close()
        }
      assertEquals(
        listOf("planner connect", "planner close", "booker connect", "booker close") +
          listOf("support connect", "support close"),
        log,
      )
    }

  @Test
  fun chatNode_stepEndingEarlyWithLongRunningAnswerQueued_keepsItFromTheTask() = runBlocking {
    val transfer =
      Part(functionCall = FunctionCall("transfer_to_agent", mapOf("agent_name" to "support")))
    val turn = delegatingTurn("approve").let { it.copy(parts = it.parts + transfer) }
    val chatModel = LiveNodeModel("planner", listOf(listOf(turn)))
    val taskModel = bookingTask()
    val support =
      LlmAgent("support", LiveNodeModel("support", listOf(listOf(modelMessage("Hi.")))), "Helps.")
    val approve = approveTool()
    val planner = planner(chatModel, booker(taskModel), support, tools = listOf(approve))
    val queue = LiveRequestQueue().apply { sendContent(userMessage("book")) }
    val unused =
      withTimeout(3.seconds) {
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(planner)))), queue) { e ->
          if (e.contentText() == "Hi.") queue.close()
          e.functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { q -> queue.sendAnswer(q.id, "approve", mapOf()) }
        }
      }
    assertEquals(emptyList(), taskModel.connections.single().receivedResponses())
  }

  @Test
  fun chatNode_modelTextAndInterruptionWhileWaitingOnBackgroundCall_reachCallerAndWait() =
    runBlocking {
      val interruptedSeen = CompletableDeferred<Unit>()
      val thought = modelMessage(Part(text = "hm", thought = true))
      val script =
        listOf(
          delegatingTurn("lookup", "cache", "notify"),
          thought,
          modelMessage("Working on it."),
          INTERRUPTED,
        )
      val chatModel = LiveNodeModel("planner", listOf(script, listOf(modelMessage("Booked."))))
      val tools =
        listOf(
          DummyTool("lookup", onRun = { _, _ -> "sunny" }),
          nonBlockingTool("cache") { "warm" },
          nonBlockingTool("notify") {
            interruptedSeen.await()
            "sent"
          },
        )
      val planner = planner(chatModel, booker(bookingTask()), tools = tools)
      var closedWhenInterrupted: Boolean? = null
      var answersAtDelegation: List<String>? = null
      val events =
        runLiveChat(planner) { queue, e ->
          if (answersAtDelegation == null && e.functionCalls().any { it.name == "booker" }) {
            answersAtDelegation = chatModel.connections[0].receivedResponses().map { it.name }
          }
          if (e.contentText() == "Working on it.") queue.sendContent(userMessage("stop"))
          if (e.interrupted) {
            closedWhenInterrupted = chatModel.connections[0].closed
            interruptedSeen.complete(Unit)
          }
        }
      assertEquals(setOf("lookup", "cache"), answersAtDelegation?.toSet())
      assertEquals(false, closedWhenInterrupted)
      assertContains(events.functionSteps("planner"), "answer notify")
    }

  @Test
  fun chatNode_startedByRunNode_liveTransferBesideATaskDelegation_handsOverOnceTheTaskAnswers() =
    runBlocking {
      // Arrange: in one turn, the chat delegates the booking and transfers to support.
      val log = mutableListOf<String>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book a trip"))),
          Part(functionCall = FunctionCall("transfer_to_agent", mapOf("agent_name" to "support"))),
        )
      val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)
      val supportModel = LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))), log)
      val support = LlmAgent(name = "support", model = supportModel, description = "Helps.")
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("plan a trip"))

      val events =
        runLiveWorkflow(
          Workflow(
            "wf",
            listOf(Edge(Start, started(planner(chatModel, booker(taskModel), support)))),
          ),
          queue,
        ) { event ->
          if (event.contentText() == "Hi, support.") queue.close()
        }

      // Assert: the task runs first; then the chat hands over without reconnecting, and support
      // talks.
      assertEquals(
        listOf(
          "planner connect",
          "planner close",
          "booker connect",
          "booker close",
          "support connect",
          "support close",
        ),
        log,
      )
      val unused =
        events.flatMap { it.functionResponses() }.single { it.name == "transfer_to_agent" }
      assertEquals(
        "Hi, support.",
        events.last { it.author == "support" && it.content != null }.contentText(),
      )
    }

  @Test
  fun chatNode_startedByRunNode_backgroundAnswerTransferBesideATask_handsOverOnceTheTaskAnswers() {
    runTest {
      // Arrange: one chat turn delegates the booking and calls a tool that hands over to support.
      val log = mutableListOf<String>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("route", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book a trip"))),
        )
      val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)
      val supportModel = LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))), log)
      val support = LlmAgent(name = "support", model = supportModel, description = "Helps.")
      val planner =
        LlmAgent(
          name = "planner",
          model = chatModel,
          subAgents = listOf(booker(taskModel), support),
          tools = listOf(nonBlockingTool("route", transferTo = "support") { "routed" }),
          mode = AgentMode.CHAT,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("plan a trip"))

      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(planner)))),
          queue,
          sessionService = sessions,
        ) { event ->
          if (event.contentText() == "Hi, support.") queue.close()
        }

      // Assert: the task runs first, then the chat hands over once, and nothing waits on time.
      assertEquals(
        listOf(
          "planner connect",
          "planner close",
          "booker connect",
          "booker close",
          "support connect",
          "support close",
        ),
        log,
      )
      assertEquals(emptyList(), chatModel.connections.single().receivedResponses())
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      val answers = stored.flatMap { it.functionResponses() }.filter { it.name == "route" }
      assertEquals(listOf(mapOf("result" to "routed")), answers.map { it.response })
      assertEquals(
        "Hi, support.",
        events.last { it.author == "support" && it.content != null }.contentText(),
      )
      assertEquals(0L, testScheduler.currentTime)
    }
  }

  @Test
  fun chatNode_startedByRunNode_liveToolCallbackTransferBesideATask_handsOverAfterTheTask() =
    runBlocking {
      // Arrange: one chat turn looks something up and delegates the booking; a callback on the
      // lookup hands off to support.
      val log = mutableListOf<String>()
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book a trip"))),
        )
      val handOff = AfterToolCallback { context, _, _, result ->
        context.actions.transferToAgent = "support"
        result
      }
      val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)

      val events =
        runCallbackHandoffBesideATask(log) { subAgents ->
          LlmAgent(
            name = "planner",
            model = chatModel,
            subAgents = subAgents,
            tools = listOf(DummyTool(name = "lookup", onRun = { _, _ -> "found" })),
            afterToolCallbacks = listOf(handOff),
            mode = AgentMode.CHAT,
          )
        }

      assertHandsOverAfterTheTask(events, log)
    }

  @Test
  fun chatNode_splitTurnToolCallbackTransferBesideATask_storesTheHandoffAfterTheTask() =
    runBlocking {
      // Arrange: lookup, called in an earlier message, answers after the delegation; a callback on
      // it hands off to support.
      val log = mutableListOf<String>()
      val turn =
        listOf(
          partOfTurn(modelFunctionCall("lookup", emptyMap())),
          modelFunctionCall("booker", mapOf("request" to "book a trip")),
        )
      val handOff = AfterToolCallback { context, _, _, result ->
        context.actions.transferToAgent = "support"
        result
      }
      val chatModel = LiveNodeModel("planner", listOf(turn), log)
      val lookup =
        DummyTool("lookup") { _, _ ->
          // Answers once the delegating message is in.
          chatModel.connections[0].reads.first { it >= 3 }
          "found"
        }

      val events =
        runCallbackHandoffBesideATask(log) { subAgents ->
          LlmAgent(
            name = "planner",
            model = chatModel,
            subAgents = subAgents,
            tools = listOf(lookup),
            afterToolCallbacks = listOf(handOff),
            mode = AgentMode.CHAT,
          )
        }

      // Assert: a resume reading the stored events still finds the handoff.
      assertHandsOverAfterTheTask(events, log)
      val delegated = events.indexOfFirst { e -> e.functionCalls().any { it.name == "booker" } }
      val deferred = events.indexOfFirst {
        it.customMetadata?.containsKey(DEFERRED_HANDOFF_KEY) == true
      }
      assertTrue(delegated in 0 until deferred)
    }

  @Test
  fun chatNode_startedByRunNode_liveModelCallbackTransferBesideATask_handsOverAfterTheTask() =
    runBlocking {
      // Arrange: the chat says it books while it delegates, and a callback screening that speech
      // hands off to support.
      val log = mutableListOf<String>()
      val speakingModel =
        object : Model {
          override val name = "planner"

          override suspend fun connect(request: LlmRequest): LiveConnection {
            log += "planner connect"
            return object : SingleCollectorLiveConnection() {
              override fun responses(): Flow<LlmResponse> =
                flowOf(
                  LlmResponse(
                    content = modelFunctionCall("booker", mapOf("request" to "book a trip")),
                    outputTranscription = Transcription(text = "Booking.", finished = false),
                  )
                )

              override suspend fun sendHistory(history: List<Content>) {}

              override suspend fun sendContent(content: Content, partial: Boolean) {}

              override suspend fun sendRealtime(input: RealtimeInput) {}

              override suspend fun closeSession() {
                log += "planner close"
              }
            }
          }

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {}
        }
      val handOff = AfterModelCallback { context, response ->
        context.actions.transferToAgent = "support"
        response
      }

      val events =
        runCallbackHandoffBesideATask(log) { subAgents ->
          LlmAgent(
            name = "planner",
            model = speakingModel,
            subAgents = subAgents,
            afterModelCallbacks = listOf(handOff),
            mode = AgentMode.CHAT,
          )
        }

      assertHandsOverAfterTheTask(events, log)
    }

  @Test
  fun chatNode_startedByRunNode_resumedAfterTheTaskBeforeACallbackHandoff_handsOver() =
    runBlocking {
      // Arrange: a callback on the chat's lookup hands off to support beside a booking task.
      val log = mutableListOf<String>()
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book a trip"))),
        )
      val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val supportModel =
        DummyModel("support") { flowOf(LlmResponse(content = modelMessage("Hi, support."))) }
      val support = LlmAgent(name = "support", model = supportModel, description = "Helps.")
      val planner =
        LlmAgent(
          name = "planner",
          model = chatModel,
          subAgents = listOf(booker(taskModel), support),
          tools = listOf(DummyTool(name = "lookup", onRun = { _, _ -> "found" })),
          afterToolCallbacks =
            listOf(
              AfterToolCallback { context, _, _, result ->
                context.actions.transferToAgent = "support"
                result
              }
            ),
          mode = AgentMode.CHAT,
        )
      val app =
        App(
          appName = "app",
          rootNode = Workflow("wf", listOf(Edge(Start, started(planner)))),
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      val runner = InMemoryRunner(app = app)
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("plan a trip"))
      // The caller stops once the task answers, before the handoff.
      val answer =
        withTimeout(30.seconds) {
          runner.runLive("user", "live", queue).first { event ->
            event.functionResponses().any { it.name == "booker" }
          }
        }

      // Act: resume the stopped invocation.
      val resumed =
        withTimeout(30.seconds) {
          runner
            .runAsync("user", "live", invocationId = answer.invocationId, newMessage = null)
            .toList()
        }

      // Assert: the chat hands over to support without connecting again.
      assertEquals(
        listOf("planner connect", "planner close", "booker connect", "booker close"),
        log,
      )
      assertEquals(listOf("Hi, support."), resumed.filter { it.author == "support" }.replies())
    }

  @Test
  fun chatNode_liveInputSentOnTheDelegation_reachesTheTask() = runBlocking {
    // Arrange: the task asks for a date and finishes on the answer.
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?"), finishTask("result" to "booked Friday"))),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
          listOf(modelMessage("Booked.")),
        ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))

    // Act: the caller answers as soon as it sees the chat delegate.
    var chatClosedOnDelegation = false
    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel))))),
        queue,
      ) { event ->
        if (event.functionCalls().any { it.name == "booker" }) {
          chatClosedOnDelegation = chatModel.connections[0].closed
          queue.sendContent(userMessage("Friday"))
        }
        if (event.contentText() == "Booked.") queue.close()
      }

    // Assert: the delegation reached the caller only once the chat had closed its connection.
    assertTrue(chatClosedOnDelegation)
    assertEquals(listOf("plan a trip"), chatModel.connections[0].receivedTexts())
    assertEquals("Friday", taskModel.connections.single().receivedTexts().last())
  }

  @Test
  fun chatNode_liveTurnDelegatingTwoTasks_runsThemOneAfterTheOther() = runBlocking {
    // Arrange: one chat turn delegates two tasks, and each task asks a question before finishing.
    val log = mutableListOf<String>()
    val bookerModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?"), finishTask("result" to "booked"))),
        log = log,
      )
    val payerModel =
      LiveNodeModel(
        "payer",
        listOf(listOf(modelMessage("Which card?"), finishTask("result" to "paid"))),
        log = log,
      )
    val twoDelegations =
      modelMessage(
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        Part(functionCall = FunctionCall("payer", mapOf("request" to "pay"))),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(twoDelegations), listOf(modelMessage("Done."))),
        log = log,
      )
    val payer =
      LlmAgent(name = "payer", model = payerModel, description = "Pays.", mode = AgentMode.TASK)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book and pay"))

    // Act: the caller answers each question as it arrives.
    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(bookerModel), payer)))),
        queue,
      ) { event ->
        when (event.contentText()) {
          "Which date?" -> queue.sendContent(userMessage("Friday"))
          "Which card?" -> queue.sendContent(userMessage("Visa"))
          "Done." -> queue.close()
        }
      }

    // Assert: each task reads the queue in turn and hears only its own answer.
    assertEquals(
      listOf(
        "planner connect",
        "planner close",
        "booker connect",
        "booker close",
        "payer connect",
        "payer close",
        "planner connect",
        "planner close",
      ),
      log,
    )
    assertEquals(
      listOf("""{"request":"book"}""", "Friday"),
      bookerModel.connections.single().receivedTexts(),
    )
    assertEquals(
      listOf("""{"request":"pay"}""", "Visa"),
      payerModel.connections.single().receivedTexts(),
    )
    assertEquals(
      listOf("booker", "payer"),
      chatModel.connections[1].receivedResponses().map { it.name },
    )
  }

  @Test
  fun chatNode_queueClosesDuringLiveTaskDelegation_leavesTheDelegationUnanswered() = runBlocking {
    // Arrange: the chat delegates the booking, and the task asks a question.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(modelMessage("Which date?"))), log = log)
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(modelFunctionCall("booker", mapOf("request" to "book a trip")))),
        log = log,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))

    // Act: the user hangs up while the task waits for an answer.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel))))),
        queue,
      ) { event ->
        if (event.contentText() == "Which date?") queue.close()
      }

    // Assert: the task ends without an output, and the chat leaves the delegation unanswered.
    assertEquals(listOf("planner connect", "planner close", "booker connect", "booker close"), log)
    assertEquals(emptyList(), events.mapNotNull { it.output })
    assertEquals(emptyList(), events.flatMap { it.functionResponses() }.map { it.name })
  }

  @Test
  fun chatNode_nextRunAfterAHangUpDuringATask_resumesTheTask() = runBlocking {
    // Arrange: the first run's task asks a question, and the user hangs up.
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?")), listOf(finishTask("result" to "booked"))),
        log = log,
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
          listOf(modelMessage("Booked.")),
        ),
        log = log,
      )
    val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel)))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("plan a trip"))
    val unused =
      runLiveWorkflow(workflow, firstQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Which date?") firstQueue.close()
      }
    log.clear()

    // Act: the user calls back with the answer to the task's question.
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("Friday"))
    val events =
      runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Booked.") secondQueue.close()
      }

    // Assert: the task picks up where it stopped, and the chat then hears its answer.
    assertEquals(listOf("booker connect", "booker close", "planner connect", "planner close"), log)
    assertEquals("Friday", taskModel.connections[1].receivedTexts().last())
    assertEquals("booker", chatModel.connections[1].receivedResponses().single().name)
    assertEquals(listOf("Booked."), events.filter { it.author == "planner" }.replies())
  }

  @Test
  fun chatNode_nextRunWithItsQueueClosedBeforeItStarts_stillResumesTheTask() = runBlocking {
    // Arrange: the first run hangs up while its task waits for an answer.
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?")), listOf(finishTask("result" to "booked"))),
        log = log,
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(modelFunctionCall("booker", mapOf("request" to "book a trip")))),
        log = log,
      )
    val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel)))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("plan a trip"))
    val unused =
      runLiveWorkflow(workflow, firstQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Which date?") firstQueue.close()
      }
    log.clear()

    // Act: the caller queues the answer and closes the queue before the second run starts.
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("Friday"))
    secondQueue.close()
    val unusedEvents = runLiveWorkflow(workflow, secondQueue, sessionService = sessions)

    // Assert: the task still resumes and reads the queued answer; the chat opens no round.
    assertEquals(listOf("booker connect", "booker close"), log)
    assertEquals("Friday", taskModel.connections[1].receivedTexts().last())
  }

  @Test
  fun chatNode_hangUpDuringTheTaskTheNextRunResumes_opensNoChatRound() = runBlocking {
    // Arrange: the first run's task asks a question; the user answers it in a second run.
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?")), listOf(finishTask("result" to "booked"))),
        log = log,
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(modelFunctionCall("booker", mapOf("request" to "book a trip")))),
        log = log,
      )
    val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel)))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("plan a trip"))
    val unused =
      runLiveWorkflow(workflow, firstQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Which date?") firstQueue.close()
      }
    log.clear()

    // Act: the user hangs up again once the resumed task has answered.
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("Friday"))
    val events =
      runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
        if (event.author == "booker" && event.output != null) secondQueue.close()
      }

    // Assert: the task's answer is stored for the chat, which opens no round after the hang-up.
    assertEquals(listOf("booker connect", "booker close"), log)
    assertTrue(events.any { event -> event.functionResponses().any { it.name == "booker" } })
  }

  @Test
  fun chatNode_hangUpWhileTheNextRunResumesTwoTasks_stillStartsTheSecond() = runBlocking {
    // Arrange: the first run delegates two tasks and hangs up during the first.
    val log = mutableListOf<String>()
    val bookerModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?")), listOf(finishTask("result" to "booked"))),
        log = log,
      )
    val payerModel =
      LiveNodeModel("payer", listOf(listOf(finishTask("result" to "paid"))), log = log)
    val twoDelegations =
      modelMessage(
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        Part(functionCall = FunctionCall("payer", mapOf("request" to "pay"))),
      )
    val chatModel = LiveNodeModel("planner", listOf(listOf(twoDelegations)), log = log)
    val payer =
      LlmAgent(name = "payer", model = payerModel, description = "Pays.", mode = AgentMode.TASK)
    val workflow =
      Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(bookerModel), payer))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("book and pay"))
    val unused =
      runLiveWorkflow(workflow, firstQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Which date?") firstQueue.close()
      }
    log.clear()

    // Act: the second run resumes both tasks; the user hangs up once the first has answered.
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("Friday"))
    val events =
      runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
        if (event.author == "booker" && event.output != null) secondQueue.close()
      }

    // Assert: the hang-up still lets the second task run, but the chat opens no round after it.
    assertEquals(listOf("booker connect", "booker close", "payer connect", "payer close"), log)
    assertEquals(
      listOf("booker", "payer"),
      events.flatMap { it.functionResponses() }.map { it.name }.filter { it != "finish_task" },
    )
  }

  @Test
  fun chatNode_nextRunAfterAStopAtTheTasksOutput_answersWithItWithoutRunningTheTask() =
    runBlocking {
      // Arrange: the chat delegates the booking, and the task finishes.
      val log = mutableListOf<String>()
      val taskModel =
        LiveNodeModel(
          "booker",
          listOf(listOf(finishTask("result" to "booked")), listOf(finishTask("result" to "again"))),
          log = log,
        )
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(
            listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
            listOf(modelMessage("Booked.")),
          ),
          log = log,
        )
      val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel)))))
      val sessions = InMemorySessionService()
      val firstQueue = LiveRequestQueue()
      firstQueue.sendContent(userMessage("plan a trip"))

      // Act: the caller stops at the task's output, before the chat stores the task's answer.
      runLiveUntilTheOutputOf("booker", workflow, firstQueue, sessions)
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(listOf("finish_task"), stored.flatMap { it.functionResponses() }.map { it.name })
      log.clear()
      val secondQueue = LiveRequestQueue()
      secondQueue.sendContent(userMessage("hello?"))
      val unused =
        runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
          if (event.contentText() == "Booked.") secondQueue.close()
        }

      // Assert: the chat hears the stored output, and the finished task does not run again.
      assertEquals(listOf("planner connect", "planner close"), log)
      assertEquals(
        listOf(mapOf("result" to "booked")),
        chatModel.connections[1]
          .receivedResponses()
          .filter { it.name == "booker" }
          .map { it.response },
      )
    }

  @Test
  fun chatNode_newDelegationAfterAReplayedTask_runsTheTaskAgain() = runBlocking {
    // Arrange: the chat delegates the booking twice, the second time in the next run.
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(finishTask("result" to "booked")), listOf(finishTask("result" to "again"))),
        log = log,
      )
    val delegation = modelFunctionCall("booker", mapOf("request" to "book a trip"))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(delegation), listOf(delegation), listOf(modelMessage("Booked twice."))),
        log = log,
      )
    val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel)))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("plan a trip"))
    runLiveUntilTheOutputOf("booker", workflow, firstQueue, sessions)
    log.clear()

    // Act: the next run replays the finished task, and the chat delegates the booking again.
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("book another"))
    val unused =
      runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Booked twice.") secondQueue.close()
      }

    // Assert: only the new delegation runs the task, and the chat hears both outputs.
    assertEquals(
      listOf(
        "planner connect",
        "planner close",
        "booker connect",
        "booker close",
        "planner connect",
        "planner close",
      ),
      log,
    )
    assertEquals(
      listOf(mapOf("result" to "booked"), mapOf("result" to "again")),
      chatModel.connections[2]
        .receivedResponses()
        .filter { it.name == "booker" }
        .map { it.response },
    )
  }

  @Test
  fun chatNode_nextRunAfterRewindingAFinishedTask_runsTheTaskAgain() = runBlocking {
    // Arrange: run 1 delegates and hangs up mid-task; run 2 finishes the task, then stops before
    // the chat stores the answer.
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(
          listOf(modelMessage("Which date?")),
          listOf(finishTask("result" to "friday")),
          listOf(finishTask("result" to "saturday")),
        ),
        log = log,
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
          listOf(modelMessage("Booked Saturday.")),
        ),
        log = log,
      )
    val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel)))))
    val sessions = InMemorySessionService()
    val firstQueue = LiveRequestQueue()
    firstQueue.sendContent(userMessage("plan a trip"))
    val unusedFirst =
      runLiveWorkflow(workflow, firstQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Which date?") firstQueue.close()
      }
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("Friday"))
    runLiveUntilTheOutputOf("booker", workflow, secondQueue, sessions)
    val finishedInvocation =
      checkNotNull(
        checkNotNull(sessions.getSession(SessionKey("app", "user", "live")))
          .events
          .last { it.author == "booker" && it.output != null }
          .invocationId
      )
    val runner =
      InMemoryRunner(app = App(appName = "app", rootNode = workflow), sessionService = sessions)
    runner.rewindAsync("user", "live", finishedInvocation)
    log.clear()

    // Act: the next run arrives after the finish was rewound.
    val thirdQueue = LiveRequestQueue()
    thirdQueue.sendContent(userMessage("Saturday"))
    val unusedThird =
      runLiveWorkflow(workflow, thirdQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Booked Saturday.") thirdQueue.close()
      }

    // Assert: the rewound output is ignored and the task runs again.
    assertEquals(listOf("booker connect", "booker close", "planner connect", "planner close"), log)
    assertEquals(
      listOf(mapOf("result" to "saturday")),
      chatModel.connections[1]
        .receivedResponses()
        .filter { it.name == "booker" }
        .map { it.response },
    )
  }

  @Test
  fun chatNode_nextRunAfterSiblingFailsDuringTasksRoundEndSave_replaysTaskAndRunsSibling() =
    runBlocking {
      // Arrange: the chat delegates to booker, which speaks audio and finishes; a parallel sibling
      // node fails during booker's round-end audio save on run 1, before the chat stores the
      // answer, and succeeds on run 2.
      val log = mutableListOf<String>()
      val taskModel =
        LiveNodeModel(
          "booker",
          listOf(
            listOf(audio(), finishTask("result" to "booked")),
            listOf(finishTask("result" to "again")),
          ),
          log = log,
          completesTurns = false,
        )
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(
            listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
            listOf(modelMessage("Booked.")),
          ),
          log = log,
        )
      val saving = CompletableDeferred<Unit>()
      val slowStore = SaveHookArtifactService {
        saving.complete(Unit)
        delay(500)
      }
      var siblingRuns = 0
      val sibling =
        node<Any?, String>("sibling") { _, _ ->
          siblingRuns++
          if (siblingRuns == 1) {
            saving.await()
            error("sibling failed")
          }
          "sibling ok"
        }
      val workflow =
        Workflow(
          "wf",
          listOf(Edge(Start, planner(chatModel, booker(taskModel))), Edge(Start, sibling)),
        )
      val sessions = InMemorySessionService()
      val firstQueue = LiveRequestQueue()
      firstQueue.sendContent(userMessage("plan a trip"))

      // Act: run 1 fails in the sibling while booker's round-end save runs, then run 2 starts.
      val unusedFailure =
        assertFailsWith<IllegalStateException> {
          runLiveWorkflow(
            workflow,
            firstQueue,
            runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
            sessionService = sessions,
            artifactService = slowStore,
          ) { event ->
            if (event.author == "booker" && event.hasAudio()) {
              firstQueue.sendContent(userMessage("go on"))
            }
          }
        }
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(listOf("finish_task"), stored.flatMap { it.functionResponses() }.map { it.name })
      assertTrue(stored.any { it.errorCode != null })
      log.clear()
      val secondQueue = LiveRequestQueue()
      secondQueue.sendContent(userMessage("hello?"))
      val secondEvents =
        runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
          if (event.contentText() == "Booked.") secondQueue.close()
        }

      // Assert: run 2 replays booker's output without connecting it again and runs the sibling.
      assertEquals(listOf("planner connect", "planner close"), log)
      assertEquals(2, siblingRuns)
      assertTrue(secondEvents.any { it.output == "sibling ok" })
      assertEquals(
        listOf(mapOf("result" to "booked")),
        chatModel.connections[1]
          .receivedResponses()
          .filter { it.name == "booker" }
          .map { it.response },
      )
    }

  @Test
  fun taskNode_nextRunAfterStoppingAtNestedSubTasksOutput_replaysSubTaskWithoutRunningIt() =
    runBlocking {
      // Arrange: planner delegates to booker, which delegates to payer; the caller stops at
      // payer's output so payer's path sits under booker's segment rather than planner's.
      val log = mutableListOf<String>()
      val payerModel =
        LiveNodeModel(
          "payer",
          listOf(listOf(finishTask("result" to "paid")), listOf(finishTask("result" to "twice"))),
          log = log,
        )
      val payer =
        LlmAgent(
          name = "payer",
          model = payerModel,
          description = "Takes payments.",
          mode = AgentMode.TASK,
        )
      val bookerModel =
        LiveNodeModel(
          "booker",
          listOf(
            listOf(modelFunctionCall("payer", mapOf("request" to "charge"))),
            listOf(finishTask("result" to "booked")),
          ),
          log = log,
        )
      val booker =
        LlmAgent(
          name = "booker",
          model = bookerModel,
          description = "Books trips.",
          subAgents = listOf(payer),
          mode = AgentMode.TASK,
        )
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(
            listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
            listOf(modelMessage("Booked and paid.")),
          ),
          log = log,
        )
      val workflow = Workflow("wf", listOf(Edge(Start, planner(chatModel, booker))))
      val sessions = InMemorySessionService()
      val firstQueue = LiveRequestQueue()
      firstQueue.sendContent(userMessage("plan a trip"))

      // Act: stop at payer's output, before booker stores payer's answer, then run live again.
      runLiveUntilTheOutputOf("payer", workflow, firstQueue, sessions)
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(listOf("finish_task"), stored.flatMap { it.functionResponses() }.map { it.name })
      log.clear()
      val secondQueue = LiveRequestQueue()
      secondQueue.sendContent(userMessage("hello?"))
      val unused =
        runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
          if (event.contentText() == "Booked and paid.") secondQueue.close()
        }

      // Assert: booker resumes and hears payer's stored output without payer connecting again.
      assertEquals(
        listOf("booker connect", "booker close", "planner connect", "planner close"),
        log,
      )
      assertEquals(
        listOf(mapOf("result" to "paid")),
        bookerModel.connections[1]
          .receivedResponses()
          .filter { it.name == "payer" }
          .map { it.response },
      )
      assertEquals(
        listOf(mapOf("result" to "booked")),
        chatModel.connections[1]
          .receivedResponses()
          .filter { it.name == "booker" }
          .map { it.response },
      )
    }

  @Test
  fun chatNode_liveTurnMixingToolAndTask_keepsTheToolAnswerOutOfTheQueue() = runBlocking {
    // Arrange: one chat turn calls a plain tool and delegates the booking, which asks a question.
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelMessage("Which date?"), finishTask("result" to "booked"))),
      )
    val mixedTurn =
      modelMessage(
        Part(functionCall = FunctionCall("lookup", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel =
      LiveNodeModel("planner", listOf(listOf(mixedTurn), listOf(modelMessage("Booked."))))
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool("lookup", onRun = { _, _ -> mapOf("weather" to "sunny") })),
        mode = AgentMode.CHAT,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    // Act: the caller answers the task's question, then hangs up once the chat replies.
    var chatClosedWhenDelegationSeen: Boolean? = null
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner))),
        queue,
        sessionService = sessions,
      ) { event ->
        if (event.functionCalls().any { it.name == "booker" }) {
          chatClosedWhenDelegationSeen = chatModel.connections[0].closed
        }
        when (event.contentText()) {
          "Which date?" -> queue.sendContent(userMessage("Friday"))
          "Booked." -> queue.close()
        }
      }

    // Assert: the task got the answer, and only the chat's new connection got the tool's answer.
    assertEquals("Friday", taskModel.connections.single().receivedTexts().last())
    assertEquals(
      listOf("call lookup", "call booker", "answer lookup"),
      events.functionSteps("planner"),
    )
    assertEquals(emptyList(), taskModel.connections.single().receivedResponses())
    assertEquals(emptyList(), chatModel.connections[0].receivedResponses())
    assertEquals(
      listOf("lookup", "booker"),
      chatModel.connections[1].receivedResponses().map { it.name },
    )
    // A plain tool answers at once, so the delegating step is held until the chat's connection
    // ends.
    assertEquals(true, chatClosedWhenDelegationSeen)
    // Delivered once the round ends, each held event is stored once.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(
      listOf("call lookup", "call booker", "answer lookup"),
      stored.functionSteps("planner"),
    )
  }

  @Test
  fun chatNode_callerStopsAtItsHeldDelegatingStep_storesItOnceWithTheToolsAnswer() = runBlocking {
    val planner = plannerCallingLookupAndBooker()
    val sessions = InMemorySessionService()
    val runner =
      InMemoryRunner(
        app = App(appName = "app", rootNode = Workflow("wf", listOf(Edge(Start, planner)))),
        sessionService = sessions,
      )
    val queue = LiveRequestQueue().apply { sendContent(userMessage("book")) }

    // Act: the caller stops at the delegating step, delivered before the tool's answer.
    val unused =
      withTimeout(30.seconds) {
        runner.runLive("user", "live", queue).first { event ->
          event.functionCalls().any { it.name == "booker" }
        }
      }

    // Assert: the step the runner already stored is not stored again, and the answer is kept.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(
      listOf("call lookup", "call booker", "answer lookup"),
      stored.functionSteps("planner"),
    )
  }

  @Test
  fun chatNode_timingOutWhileAPluginHoldsItsHeldStep_storesTheStepOnce(): Unit = runBlocking {
    val planner = plannerCallingLookupAndBooker()
    val plugin = HoldingPlugin { event -> event.functionCalls().any { it.name == "booker" } }
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue().apply { sendContent(userMessage("book")) }

    val unused =
      assertFailsWith<NodeTimeoutException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(planner, timeout = 500.milliseconds)))),
          queue,
          sessionService = sessions,
          plugins = listOf(plugin),
        )
      }

    // Assert: the step is stored once, before the tool's answer.
    assertTrue(plugin.releasedByTheRound)
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(
      listOf("call lookup", "call booker", "answer lookup"),
      stored.functionSteps("planner"),
    )
  }

  @Test
  fun chatNode_timingOutWhileTheRunnerAppendsItsHeldStep_storesTheStepBeforeTheAnswer(): Unit =
    runBlocking {
      // Arrange: hold the runner's append of the delegating step until a later append lands.
      val planner = plannerCallingLookupAndBooker()
      val delegate = InMemorySessionService()
      val holdingStep = CompletableDeferred<Unit>()
      val laterAppended = CompletableDeferred<Unit>()
      val sessions =
        object : SessionService by delegate {
          override suspend fun appendEvent(session: Session, event: Event): Event {
            if (event.functionCalls().any { it.name == "booker" } && holdingStep.complete(Unit)) {
              val unused = withTimeoutOrNull(1500.milliseconds) { laterAppended.await() }
            }
            return delegate.appendEvent(session, event).also {
              if (holdingStep.isCompleted && event.functionCalls().none { it.name == "booker" }) {
                laterAppended.complete(Unit)
              }
            }
          }
        }
      val queue = LiveRequestQueue().apply { sendContent(userMessage("book")) }
      var runnerEmittedStep = false

      val unused =
        assertFailsWith<NodeTimeoutException> {
          runLiveWorkflow(
            Workflow("wf", listOf(Edge(Start, started(planner, timeout = 500.milliseconds)))),
            queue,
            sessionService = sessions,
          ) { event ->
            if (event.functionCalls().any { it.name == "booker" }) runnerEmittedStep = true
          }
        }

      // Assert: the runner's append finishes before the round appends the tool's answer.
      assertTrue(runnerEmittedStep)
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(
        listOf("call lookup", "call booker", "answer lookup"),
        stored.functionSteps("planner"),
      )
    }

  @Test
  fun chatNode_cancelledMidToolBesideATask_leavesNextTurnBasedRequestBalanced(): Unit =
    runBlocking {
      // Arrange: one live chat turn calls a slow tool and delegates, and a sibling fails mid-tool.
      val lookupStarted = CompletableDeferred<Unit>()
      val mixedTurn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap(), id = "1")),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"), id = "c2")),
        )
      val livePlanner =
        plannerCallingLookupAndBooker(listOf(listOf(mixedTurn))) {
          lookupStarted.complete(Unit)
          awaitCancellation()
        }
      val failing =
        node<Any?, Any?>("failing") { _, _ ->
          lookupStarted.await()
          error("sibling failed")
        }
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("book"))
      val unused =
        assertFailsWith<IllegalStateException> {
          runLiveWorkflow(
            Workflow("wf", listOf(Edge(Start, livePlanner), Edge(Start, failing))),
            queue,
            sessionService = sessions,
          )
        }
      val run1Steps =
        checkNotNull(sessions.getSession(SessionKey("app", "user", "live")))
          .events
          .functionSteps("planner")

      // Act: run a turn-based turn on the same session and capture the chat's first request.
      val turnRequests = mutableListOf<LlmRequest>()
      val turnBooker =
        LlmAgent(
          name = "booker",
          description = "Books trips.",
          model =
            DummyModel("booker") {
              flowOf(LlmResponse(content = finishTask("result" to "booked")))
            },
          mode = AgentMode.TASK,
        )
      val turnPlanner =
        LlmAgent(
          name = "planner",
          model =
            DummyModel("planner") { request ->
              turnRequests += request
              flowOf(LlmResponse(content = modelMessage("Booked.")))
            },
          subAgents = listOf(turnBooker),
          tools = listOf(DummyTool("lookup", onRun = { _, _ -> mapOf("weather" to "sunny") })),
          mode = AgentMode.CHAT,
        )
      val runner =
        InMemoryRunner(
          app = App(appName = "app", rootNode = Workflow("wf", listOf(Edge(Start, turnPlanner)))),
          sessionService = sessions,
        )
      val unusedTurn =
        withTimeout(30.seconds) {
          runner.runAsync("user", "live", newMessage = userMessage("status?")).toList()
        }

      // Assert: every function call in the chat's first request has a matching response by id.
      val parts = turnRequests.first().contents.flatMap { it.parts }
      val callIds = parts.mapNotNull { it.functionCall?.id }
      val responseIds = parts.mapNotNull { it.functionResponse?.id }.toSet()
      assertContains(callIds, "c2")
      assertEquals(emptyList(), callIds.filterNot { it in responseIds }, "run1 stored $run1Steps")
    }

  @Test
  fun chatNode_cancelledWhileItsRoundEndSaves_storesItsHeldStepWithoutTheAudio(): Unit =
    runBlocking {
      val speech = Part(inlineData = Blob(mimeType = "audio/pcm;rate=24000", data = ByteArray(8)))
      val planner =
        plannerCallingLookupAndBooker(
          listOf(listOf(lookupAndBookStep(speech))),
          completesTurns = false,
        )

      val stored = runCancelledDuringRoundEndSave(planner, "book")

      // Assert: the step keeps its calls without the live model's audio, before the tool's answer.
      assertEquals(
        listOf("call lookup", "call booker", "answer lookup"),
        stored.functionSteps("planner"),
      )
      assertEquals(emptyList(), stored.filter { it.hasAudio() }.map { it.author })
    }

  @Test
  fun chatNode_abandonedHeldEventStoreFailsOnFirstEvent_storesTheRestAndKeepsOriginalFailure():
    Unit = runBlocking {
    // Arrange: a sibling fails while the round's end saves audio, and storing the first held event
    // throws; the second held event must still be stored without masking the sibling's failure.
    val speech = Part(inlineData = Blob(mimeType = "audio/pcm;rate=24000", data = ByteArray(8)))
    val planner =
      plannerCallingLookupAndBooker(
        listOf(listOf(lookupAndBookStep(speech))),
        completesTurns = false,
      )
    val saving = CompletableDeferred<Unit>()
    val slowStore = SaveHookArtifactService {
      saving.complete(Unit)
      delay(500)
    }
    val failing =
      node<Any?, Any?>("failing") { _, _ ->
        saving.await()
        error("sibling failed")
      }
    val delegate = InMemorySessionService()
    var failedFirstEvent = false
    val sessions =
      object : SessionService by delegate {
        override suspend fun appendEvent(session: Session, event: Event): Event {
          if (event.functionCalls().any { it.name == "booker" }) {
            failedFirstEvent = true
            throw IllegalArgumentException("storage failed")
          }
          return delegate.appendEvent(session, event)
        }
      }
    val queue = LiveRequestQueue().apply { sendContent(userMessage("book")) }

    val failure =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, planner), Edge(Start, failing))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          sessionService = sessions,
          artifactService = slowStore,
        )
      }

    assertTrue(failedFirstEvent)
    assertEquals("sibling failed", failure.message)
    val stored = checkNotNull(delegate.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(listOf("answer lookup"), stored.functionSteps("planner"))
  }

  @Test
  fun chatNode_callerStopsAtTheRecordingBeforeItsTask_storesTheStepForTheNextRun() = runBlocking {
    val log = mutableListOf<String>()
    val planner =
      plannerCallingLookupAndBooker(
        listOf(listOf(audio(), lookupAndBookStep()), listOf(modelMessage("Booked."))),
        completesTurns = false,
        log = log,
      )
    val workflow = Workflow("wf", listOf(Edge(Start, planner)))
    val sessions = InMemorySessionService()
    val runner =
      InMemoryRunner(
        app = App(appName = "app", rootNode = workflow),
        sessionService = sessions,
        artifactService = InMemoryArtifactService(),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    // Act: answering the speech brings the calls; the caller stops at the chat's recording, which
    // the round emits once its connection closes, before the task starts.
    val unused =
      withTimeout(30.seconds) {
        runner
          .runLive("user", "live", queue, RunConfig(live = LiveRunConfig(saveLiveBlob = true)))
          .onEach { event ->
            if (event.author == "planner" && event.hasAudio()) {
              queue.sendContent(userMessage("go on"))
            }
          }
          .first { event ->
            event.author == "planner" && event.content?.parts?.any { it.fileData != null } == true
          }
      }

    // Assert: the session keeps the turn's calls and the tool's answer.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(
      listOf("call lookup", "call booker", "answer lookup"),
      stored.functionSteps("planner"),
    )

    // Act: the user calls back.
    log.clear()
    val secondQueue = LiveRequestQueue()
    secondQueue.sendContent(userMessage("hello?"))
    val unusedEvents =
      runLiveWorkflow(workflow, secondQueue, sessionService = sessions) { event ->
        if (event.contentText() == "Booked.") secondQueue.close()
      }

    // Assert: the next run starts the delegated task before the chat talks again.
    assertEquals(listOf("booker connect", "booker close", "planner connect", "planner close"), log)
  }

  @Test
  fun chatNode_liveTurnWhoseSingleTurnToolPausesBesideATask_storesTheChatsCall() = runBlocking {
    // Arrange: one chat turn calls a single-turn helper, whose long-running call pauses it, and
    // delegates the booking.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val helper =
      LlmAgent(
        name = "helper",
        description = "Checks.",
        mode = AgentMode.SINGLE_TURN,
        model = DummyModel("helper") { flowOf(modelFunctionCallResponse("approve", id = "a1")) },
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel = LiveNodeModel("planner", listOf(listOf(turn), listOf(turn)), log)
    val workflow =
      Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel), helper))))
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("check and book"))

    val events = runLiveWorkflow(workflow, queue, sessionService = sessions)

    // Assert: the chat's call is emitted and stored beside the helper's pause; the task waits.
    assertEquals(listOf("call helper", "call booker"), events.functionSteps("planner"))
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(listOf("call helper", "call booker"), stored.functionSteps("planner"))
    assertEquals(listOf("call approve"), stored.functionSteps("helper"))
    assertEquals(listOf("planner connect", "planner close"), log)

    // Stopping at helper's pausing call still leaves helper unanswered for resume.
    val stoppedRunner =
      InMemoryRunner(app = App("app", rootNode = workflow), sessionService = sessions)
    val stopQueue = LiveRequestQueue().apply { sendContent(userMessage("check and book")) }
    val unused =
      withTimeout(30.seconds) {
        stoppedRunner.runLive("user", "stopped", stopQueue).first {
          it.functionCalls().any { call -> call.name == "approve" }
        }
      }
    val stoppedStored =
      checkNotNull(sessions.getSession(SessionKey("app", "user", "stopped"))).events
    assertEquals(listOf("call helper", "call booker"), stoppedStored.functionSteps("planner"))
  }

  @Test
  fun chatNode_liveTurnPausingAfterItSpoke_emitsItsRecording() = runBlocking {
    // Arrange: the chat speaks, then calls a single-turn helper that pauses, beside a task.
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))))
    val helper =
      LlmAgent(
        name = "helper",
        description = "Checks.",
        mode = AgentMode.SINGLE_TURN,
        model = DummyModel("helper") { flowOf(modelFunctionCallResponse("approve", id = "a1")) },
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel = LiveNodeModel("planner", listOf(listOf(audio(), turn)), completesTurns = false)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("check and book"))

    // Act: answering the speech brings the calls, and the helper's pause ends the run.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel), helper)))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
      ) { event ->
        if (event.author == "planner" && event.hasAudio()) queue.sendContent(userMessage("go on"))
      }

    // Assert: the paused round's speech reaches the caller as the chat's recording.
    assertEquals(listOf("planner"), events.recordings().map { it.author })
  }

  private fun watchPausingInHelper(beforePause: suspend () -> Unit) =
    DummyTool("watch") { context, _ ->
      flow {
        emit(
          withContext(NonCancellable) {
            beforePause()
            SingleTurnAgentTool(pausingHelper()).run(context, mapOf("request" to "check"))
          }
        )
      }
    }

  private fun watchCallingRequestInput(
    id: String = "ask-1",
    name: String = "watch",
    before: suspend () -> Unit = {},
  ) =
    streamingTool(name) {
      flow<String> {
        before()
        emit("started")
        requestInput(interruptId = id, message = "Approve?")
      }
    }

  private suspend fun runSingleNodeLive(
    node: LlmAgent,
    prompt: String,
    queue: LiveRequestQueue = LiveRequestQueue(),
    runConfig: RunConfig? = null,
    closeOnReply: String? = null,
  ): Session {
    val sessions = InMemorySessionService()
    queue.sendContent(userMessage(prompt))
    val wf = Workflow("wf", listOf(Edge(Start, node)))
    val unused =
      runLiveWorkflow(wf, queue, runConfig = runConfig, sessionService = sessions) { event ->
        if (closeOnReply != null && event.contentText() == closeOnReply) queue.close()
      }
    return checkNotNull(sessions.getSession(SessionKey("app", "user", "live")))
  }

  private fun chatPlanner(model: LiveNodeModel, vararg tools: BaseTool) =
    LlmAgent("planner", model = model, tools = tools.toList(), mode = AgentMode.CHAT)

  private fun watchThenFailScript() =
    listOf(
      modelFunctionCall("watch", emptyMap()),
      modelMessage("Watching."),
      modelMessage("Noted."),
      modelMessage("It failed."),
    )

  @Test
  fun chatNode_liveStreamPausingItsNode_pausesTheRunWithoutAnErrorAnswer() = runBlocking {
    val log = mutableListOf<String>()
    val chatModel = LiveNodeModel("planner", listOf(watchThenFailScript()), log)
    val planner = chatPlanner(chatModel, watchCallingRequestInput())
    val queue = LiveRequestQueue()
    val config = RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig("h-1")))

    val session = runSingleNodeLive(planner, "watch it", queue, config, closeOnReply = "It failed.")

    assertFalse(queue.isClosed)
    assertTrue(chatModel.connections.single().receivedResponses().none { "error" in it.response })
    assertEquals(listOf<Any?>("ask-1"), session.events.requestIds())
    assertEquals(setOf("ask-1"), session.events.flatMap { it.longRunningToolIds }.toSet())
    assertEquals(
      "watch stopped streaming when its live session ended; no more updates will arrive.",
      session.events
        .flatMap { it.functionResponses() }
        .last { it.name == "watch" }
        .response["status"],
    )
    assertEquals(listOf("planner connect", "planner close"), log)
  }

  @Test
  fun chatNode_liveStreamPausingAsADelegationEndsTheRound_stillPausesTheRun() = runBlocking {
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      listOf(
        modelFunctionCall("watch", emptyMap()),
        modelFunctionCall("booker", mapOf("request" to "book")),
      )
    val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))), log)
    val watch = watchPausingInHelper { chatModel.connections.first().closing.await() }
    val planner =
      LlmAgent(
        "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(watch),
        mode = AgentMode.CHAT,
      )

    val session = runSingleNodeLive(planner, "watch and book", closeOnReply = "Booked.")

    assertEquals(listOf("call approve"), session.events.functionSteps("helper"))
    assertEquals(listOf("planner connect", "planner close"), log)
  }

  @Test
  fun taskNode_withOutputKey_streamPausingAsFinishTaskEndsTheRound_writesOutputKey() = runBlocking {
    val turn = listOf(modelFunctionCall("watch", emptyMap()), finishTask("result" to "booked"))
    val taskModel = LiveNodeModel("booker", listOf(turn))
    val watch = watchPausingInHelper { taskModel.connections.first().closing.await() }
    val booker =
      LlmAgent(
        "booker",
        model = taskModel,
        tools = listOf(watch),
        mode = AgentMode.TASK,
        outputKey = "booking",
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue().apply { sendContent(userMessage("book it")) }

    val wf = Workflow("wf", listOf(Edge(Start, booker), Edge(booker, CaptureInput("downstream"))))
    val events = runLiveWorkflow(wf, queue, resumable = true, sessionService = sessions)

    val session = checkNotNull(sessions.getSession(SessionKey("app", "user", "live")))
    assertEquals(listOf<Any?>(mapOf("result" to "booked")), events.mapNotNull { it.output })
    assertEquals(mapOf("result" to "booked"), session.state["booking"])
    assertEquals(listOf("call approve"), session.events.functionSteps("helper"))
  }

  private suspend fun runWatchAndLookup(
    queue: LiveRequestQueue = LiveRequestQueue(),
    watch: (CompletableDeferred<Unit>) -> BaseTool,
    onLookup: suspend (ToolContext) -> Any,
  ): Session {
    val lookupStarted = CompletableDeferred<Unit>()
    val calls =
      listOf(
        modelFunctionCall("watch", emptyMap()),
        modelFunctionCall("lookup", emptyMap()),
        modelMessage("Found it."),
      )
    val chatModel = LiveNodeModel("planner", listOf(calls))
    val lookup =
      DummyTool("lookup") { context, _ ->
        lookupStarted.complete(Unit)
        chatModel.connections.first().closing.await()
        onLookup(context)
      }
    val planner = chatPlanner(chatModel, watch(lookupStarted), lookup)
    return runSingleNodeLive(planner, "look it up", queue, closeOnReply = "Found it.")
  }

  @Test
  fun chatNode_liveStreamPausingDuringABlockingCall_recordsTheBlockingCallsAnswer() = runBlocking {
    val queue = LiveRequestQueue()

    val session =
      runWatchAndLookup(queue, watch = { watchPausingInHelper { it.await() } }) { "found" }

    assertFalse(queue.isClosed)
    queue.close()
    assertNull(queue.receiveRequest())
    assertEquals(
      listOf("call watch", "answer watch", "call lookup", "answer lookup", "answer watch"),
      session.events.functionSteps("planner"),
    )
    assertEquals(listOf("call approve"), session.events.functionSteps("helper"))
  }

  @Test
  fun classicLiveRoot_streamCallingRequestInput_sendsAnErrorAnswerAndContinues() = runBlocking {
    val chatModel = LiveNodeModel("assistant", listOf(watchThenFailScript()))
    val assistant =
      LlmAgent("assistant", model = chatModel, tools = listOf(watchCallingRequestInput()))
    val app = App("app", rootAgent = assistant)
    val queue = LiveRequestQueue().apply { sendContent(userMessage("watch it")) }

    withTimeout(30.seconds) {
      InMemoryRunner(app = app)
        .runLive("user", "live", queue, null)
        .onEach { event -> if (event.contentText() == "It failed.") queue.close() }
        .toList()
    }

    assertTrue(queue.isClosed)
    val errors = chatModel.connections.single().receivedResponses().count { "error" in it.response }
    assertEquals(1, errors)
  }

  private fun List<Event>.requestIds(): List<Any?> =
    flatMap { it.functionCalls() }
      .filter { it.name == RequestInput.FUNCTION_CALL_NAME }
      .map { it.args["interruptId"] }

  @Test
  fun chatNode_twoLiveStreamsCallingRequestInput_emitsBothRequests() = runBlocking {
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("askA", id = "ca")),
        Part(functionCall = FunctionCall("askB", id = "cb")),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(turn, modelMessage("Waiting."), modelMessage("Done."))),
      )
    val planner =
      chatPlanner(
        chatModel,
        watchCallingRequestInput("ia", "askA"),
        watchCallingRequestInput("ib", "askB"),
      )
    val queue = LiveRequestQueue()

    val session = runSingleNodeLive(planner, "ask", queue, closeOnReply = "Done.")

    assertFalse(queue.isClosed)
    assertEquals(listOf<Any?>("ia", "ib"), session.events.requestIds())
  }

  @Test
  fun chatNode_streamRequestInputWhileBlockingCallPausesInline_keepsBothPauses() = runBlocking {
    val session =
      runWatchAndLookup(watch = { s -> watchCallingRequestInput("ask-w") { s.await() } }) { context
        ->
        SingleTurnAgentTool(pausingHelper()).run(context, mapOf("request" to "check"))
      }

    assertEquals(listOf<Any?>("ask-w"), session.events.requestIds())
    assertEquals(listOf("call approve"), session.events.functionSteps("helper"))
  }

  /** What a paused chat run stored and logged: its own and its helper's calls and answers. */
  private data class PausedRun(
    val planner: List<String>,
    val helper: List<String>,
    val log: List<String>,
    val toolErrors: List<String>,
  )

  /** Runs [planner] in a live workflow with [initialPrompt] and returns the stored events. */
  private suspend fun runStoredChat(
    planner: LlmAgent,
    initialPrompt: String = "check and book",
    runConfig: RunConfig? = null,
    onEvent: (Event, LiveRequestQueue) -> Unit = { _, _ -> },
  ): List<Event> {
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage(initialPrompt))
    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner))),
        queue,
        runConfig = runConfig,
        sessionService = sessions,
      ) {
        onEvent(it, queue)
        if (it.contentText() == "Booked.") queue.close()
      }
    return checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
  }

  /**
   * Runs a chat whose turn calls a pausing single-turn helper beside a booking task: as a
   * sub-agent, or with [asNonBlockingTool] as a non-blocking tool. A run that does not pause runs
   * the task and talks on.
   */
  private suspend fun runChatWhoseHelperPauses(asNonBlockingTool: Boolean): PausedRun {
    val log = mutableListOf<String>()
    val toolErrors = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel =
      LiveNodeModel("planner", listOf(listOf(turn), listOf(modelMessage("Booked."))), log)
    val helper = pausingHelper()
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOfNotNull(booker(taskModel), helper.takeUnless { asNonBlockingTool }),
        tools =
          listOfNotNull(nonBlocking(SingleTurnAgentTool(helper)).takeIf { asNonBlockingTool }),
        onToolErrorCallbacks =
          listOf(
            OnToolErrorCallback { _, tool, _, _ ->
              toolErrors += tool.name
              CallbackChoice.Continue(Unit)
            }
          ),
        mode = AgentMode.CHAT,
      )
    val stored = runStoredChat(planner)
    return PausedRun(
      stored.functionSteps("planner"),
      stored.functionSteps("helper"),
      log,
      toolErrors,
    )
  }

  @Test
  fun chatNode_liveTurnWhoseHelperPausesBesideATask_pausesTheSameAsASubAgentOrANonBlockingTool() {
    val asSubAgent = runBlocking { runChatWhoseHelperPauses(asNonBlockingTool = false) }
    val asTool = runBlocking { runChatWhoseHelperPauses(asNonBlockingTool = true) }

    // Assert: no answer or error callback for the pause, and the task waits for a resume.
    assertEquals(
      PausedRun(
        planner = listOf("call helper", "call booker"),
        helper = listOf("call approve"),
        log = listOf("planner connect", "planner close"),
        toolErrors = emptyList(),
      ),
      asTool,
    )
    assertEquals(asSubAgent, asTool)
  }

  @Test
  fun chatNode_backgroundToolPausingBesideAFailingOne_answersOnlyTheFailure() {
    runBlocking {
      // Arrange: beside a task, a background lookup fails and then a background helper pauses.
      val log = mutableListOf<String>()
      val lookupAnswered = CompletableDeferred<Unit>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap())),
          Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      // The chat speaks once it hears the lookup's answer, which shows the caller that answer.
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(listOf(turn, roleLessAudio()), listOf(modelMessage("Booked."))),
          log,
        )
      val helper =
        nonBlocking(SingleTurnAgentTool(pausingHelper())) { body ->
          lookupAnswered.await()
          body()
        }
      val lookup = nonBlockingTool("lookup") { error("lookup failed") }
      val planner = planner(chatModel, booker(taskModel), tools = listOf(lookup, helper))

      val stored =
        runStoredChat(planner) { event, _ ->
          if (event.functionResponses().any { it.name == "lookup" }) lookupAnswered.complete(Unit)
        }

      // Assert: the failure's error answer is stored, the pause gets none, and the run pauses.
      assertEquals(
        listOf("call lookup", "call helper", "call booker", "answer lookup"),
        stored.functionSteps("planner"),
      )
      val lookupAnswer = stored.flatMap { it.functionResponses() }.single { it.name == "lookup" }
      assertEquals(listOf("error"), lookupAnswer.response.keys.toList())
      assertEquals(listOf("planner connect", "planner close"), log)
    }
  }

  /**
   * Runs a chat whose helper pauses as the connection closes and asserts the pause wins over the
   * close or later delegation so the task never runs.
   */
  private suspend fun assertChatPausesWhenHelperPausesOnClose(
    turns: List<Content>,
    initialPrompt: String,
    endsAfterItsTurns: Boolean = false,
    onEvent: (Event, LiveRequestQueue) -> Unit = { _, _ -> },
  ) {
    val log = mutableListOf<String>()
    val taskModel = bookingTask(log)
    val scripts = listOf(turns, listOf(modelMessage("Booked.")))
    val chatModel = LiveNodeModel("planner", scripts, log, endsAfterItsTurns = endsAfterItsTurns)
    val helper = pausingOnClose(chatModel)
    val stored =
      runStoredChat(
        planner(chatModel, booker(taskModel), tools = listOf(helper)),
        initialPrompt,
        onEvent = onEvent,
      )
    assertEquals(listOf("call helper", "call booker"), stored.functionSteps("planner"))
    assertEquals(listOf("call approve"), stored.functionSteps("helper"))
    assertEquals(listOf("planner connect", "planner close"), log)
  }

  @Test
  fun chatNode_backgroundToolPausingAsTheConnectionClosesCleanly_stillPausesTheRun() {
    runBlocking {
      // Arrange: the connection ends cleanly after the turn, and the helper pauses as it closes.
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      assertChatPausesWhenHelperPausesOnClose(
        turns = listOf(turn),
        initialPrompt = "check and book",
        endsAfterItsTurns = true,
      )
    }
  }

  @Test
  fun chatNode_backgroundToolPausingAfterACleanClose_pausesWithoutWaitingForTheOtherCall() {
    runTest {
      // Arrange: after a clean close, the helper pauses at 300 ms while watch never answers.
      val log = mutableListOf<String>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
          Part(functionCall = FunctionCall("watch")),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(listOf(turn), listOf(modelMessage("Booked."))),
          log,
          endsAfterItsTurns = true,
        )
      val helper =
        nonBlocking(SingleTurnAgentTool(pausingHelper())) { body ->
          chatModel.connections.first().closing.await()
          delay(300.milliseconds)
          body()
        }
      val watch =
        nonBlocking(
          DummyTool(name = "watch", declares = true, onRun = { _, _ -> awaitCancellation() })
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("check and book"))

      val unused =
        runLiveWorkflow(
          Workflow(
            "wf",
            listOf(
              Edge(Start, planner(chatModel, booker(taskModel), tools = listOf(helper, watch)))
            ),
          ),
          queue,
          sessionService = sessions,
        ) { event ->
          if (event.contentText() == "Booked.") queue.close()
        }

      // Assert: the run waited for the helper and paused at its pause, not after ten seconds.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(
        listOf("call helper", "call watch", "call booker"),
        stored.functionSteps("planner"),
      )
      assertEquals(listOf("call approve"), stored.functionSteps("helper"))
      assertEquals(listOf("planner connect", "planner close"), log)
      assertTrue(testScheduler.currentTime < 5_000L, "paused at ${testScheduler.currentTime} ms")
    }
  }

  @Test
  fun chatNode_dropAfterABackgroundCallFinished_storesItsAnswerThenFails() {
    runBlocking {
      // The call finishes just as the chat's connection drops, before the turn takes its answer.
      val release = CompletableDeferred<Unit>()
      val finished = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          release.await()
          finished.complete(Unit)
          "found"
        }
      val model =
        object : Model {
          override val name = "planner"

          override suspend fun connect(request: LlmRequest): LiveConnection =
            object : SingleCollectorLiveConnection() {
              override fun responses(): Flow<LlmResponse> = flow {
                emit(modelFunctionCallResponse("lookup", id = "c1"))
                release.complete(Unit)
                finished.await()
                throw connectionDrop()
              }

              override suspend fun sendHistory(history: List<Content>) {}

              override suspend fun sendContent(content: Content, partial: Boolean) {}

              override suspend fun sendRealtime(input: RealtimeInput) {}

              override suspend fun closeSession() {}
            }

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {}
        }
      val chat =
        LlmAgent(name = "planner", model = model, tools = listOf(lookup), mode = AgentMode.CHAT)
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("where is my order?"))
      val answered = mutableListOf<String?>()

      assertFailsWith<GenAiApiException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, chat))),
          queue,
          sessionService = sessions,
        ) { event ->
          answered += event.functionResponses().map { it.id }
        }
      }

      // The caller and the session get the call's own answer once, though the node failed.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(listOf<String?>("c1"), answered)
      assertEquals(
        listOf("c1" to mapOf("result" to "found")),
        stored.flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun chatNode_inlineToolPausingWithAStreamMessageWaiting_storesTheMessage() {
    runBlocking {
      // The stream queues a message right as the inline helper's pause unwinds the turn.
      val log = mutableListOf<String>()
      val release = CompletableDeferred<Unit>()
      val sending = CompletableDeferred<Unit>()
      val monitor =
        DummyTool("monitor") { _, _ ->
          flow {
            release.await()
            sending.complete(Unit)
            emit(Event(content = userMessage("tick")))
            awaitCancellation()
          }
        }
      val helper =
        object : BaseTool("helper", "Checks.") {
          private val inner = SingleTurnAgentTool(pausingHelper())
          // Streaming tools answer in the turn, so the helper's pause is an inline one.
          @OptIn(FrameworkInternalApi::class) override val isStreaming = true

          override fun declaration() = inner.declaration()

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
            try {
              inner.run(context, args)
            } catch (e: Throwable) {
              release.complete(Unit)
              sending.await()
              throw e
            }
        }
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(
            listOf(
              modelFunctionCall("monitor", emptyMap()),
              modelFunctionCall("helper", mapOf("request" to "check")),
            ),
            listOf(modelMessage("Done.")),
          ),
          log,
        )
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("check"))

      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, planner(chatModel, tools = listOf(monitor, helper))))),
          queue,
          sessionService = sessions,
        )

      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertTrue("call helper" in stored.functionSteps("planner"))
      assertFalse("answer helper" in stored.functionSteps("planner"))
      assertEquals(listOf("call approve"), stored.functionSteps("helper"))
      assertContains(events.map { it.contentText() }, "tick")
      assertContains(stored.map { it.contentText() }, "tick")
      assertEquals(listOf("planner connect", "planner close"), log)
    }
  }

  @Test
  fun chatNode_backgroundToolPausingAsALaterDelegationEndsTheRound_stillPausesTheRun() =
    runBlocking {
      // Arrange: a later delegation ends the round; the helper pauses as its connection closes.
      assertChatPausesWhenHelperPausesOnClose(
        turns =
          listOf(
            modelFunctionCall("helper", mapOf("request" to "check")),
            modelFunctionCall("booker", mapOf("request" to "book")),
          ),
        initialPrompt = "check",
      ) { event, queue ->
        if (event.functionCalls().any { it.name == "helper" }) {
          queue.sendContent(userMessage("book it"))
        }
      }
    }

  /** A non-blocking helper that pauses as [model]'s first connection closes. */
  private fun pausingOnClose(model: LiveNodeModel): BaseTool =
    nonBlocking(SingleTurnAgentTool(pausingHelper())) { body ->
      withContext(NonCancellable) {
        model.connections.first().closing.await()
        body()
      }
    }

  /** A non-blocking helper that pauses once [trigger] completes, then signals [paused]. */
  private fun pausingOnTrigger(
    trigger: CompletableDeferred<Unit>,
    paused: CompletableDeferred<Unit>,
    delayBefore: Duration = Duration.ZERO,
    onPrepare: suspend () -> Unit = {},
  ): BaseTool =
    nonBlocking(SingleTurnAgentTool(pausingHelper()), onPrepare) { body ->
      trigger.await()
      if (delayBefore > Duration.ZERO) delay(delayBefore)
      try {
        body()
      } finally {
        paused.complete(Unit)
      }
    }

  /** Runs a chat whose first turn calls a background helper and triggers a restart. */
  private suspend fun assertPausedRestart(
    firstTurns: List<Content>,
    pauseOnClose: Boolean,
    expectedRestartPrepares: Int,
    afterModel: List<AfterModelCallback> = emptyList(),
    onEvent: (Event, LiveRequestQueue) -> Unit = { _, _ -> },
  ) {
    val log = mutableListOf<String>()
    val trigger = CompletableDeferred<Unit>()
    val paused = CompletableDeferred<Unit>()
    var restartPrepares = 0
    val base = LiveNodeModel("planner", listOf(firstTurns, listOf(modelMessage("Booked."))), log)
    val model: Model =
      if (!pauseOnClose) base
      else
        object : Model by base {
          override suspend fun connect(request: LlmRequest): LiveConnection {
            val conn = base.connect(request)
            if (base.connections.size > 1) return conn
            return object : LiveConnection by conn {
              override suspend fun closeSession() {
                conn.closeSession()
                trigger.complete(Unit)
                paused.await()
              }
            }
          }
        }
    val helper =
      pausingOnTrigger(trigger, paused) {
        if (base.connections.firstOrNull()?.closed == true) {
          restartPrepares++
          if (!pauseOnClose) {
            trigger.complete(Unit)
            paused.await()
          }
        }
      }
    val planner =
      LlmAgent(
        name = "planner",
        model = model,
        tools = listOf(helper),
        afterModelCallbacks = afterModel,
        mode = AgentMode.CHAT,
      )
    val stored = runStoredChat(planner, "check", onEvent = onEvent)
    assertEquals(expectedRestartPrepares, restartPrepares)
    assertEquals(listOf("planner connect", "planner close"), log)
    assertEquals(listOf("call approve"), stored.functionSteps("helper"))
  }

  @Test
  fun chatNode_backgroundToolPausingOnABlockedTurn_pausesWithoutRestarting() {
    runBlocking {
      // Arrange: a blocked turn closes the connection and pauses the helper before the restart.
      val block = AfterModelCallback { _, _ -> LlmResponse(content = modelMessage("Blocked.")) }
      assertPausedRestart(
        firstTurns = listOf(modelFunctionCall("helper", mapOf("request" to "check")), spoke("bad")),
        pauseOnClose = true,
        expectedRestartPrepares = 0,
        afterModel = listOf(block),
      ) { event, queue ->
        if (event.functionCalls().any { it.name == "helper" }) {
          queue.sendContent(userMessage("next"))
        }
      }
    }
  }

  @Test
  fun chatNode_backgroundToolPausingDuringRestartPrepare_pausesWithoutReconnecting() {
    runTest {
      // Arrange: after a go-away, the helper pauses while the restarted session prepares.
      assertPausedRestart(
        firstTurns = listOf(modelFunctionCall("helper", mapOf("request" to "check")), GO_AWAY),
        pauseOnClose = false,
        expectedRestartPrepares = 1,
      )
    }
  }

  @Test
  fun chatNode_backgroundToolPausingAtReconnectLimit_pausesInsteadOfFailing() {
    runTest {
      // Arrange: at the reconnect limit, a sibling lookup answers and then the helper pauses.
      val trigger = CompletableDeferred<Unit>()
      val lookupDone = CompletableDeferred<Unit>()
      val paused = CompletableDeferred<Unit>()
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("lookup", emptyMap())),
          Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
        )
      val base =
        LiveNodeModel(
          "planner",
          listOf(listOf(turn)),
          completesTurns = false,
          endsAfterItsTurns = true,
        )
      var connects = 0
      lateinit var first: LiveConnection
      val model =
        object : Model by base {
          override suspend fun connect(request: LlmRequest): LiveConnection {
            if (++connects == 1) return base.connect(request).also { first = it }
            return object : LiveConnection by first {
              override fun receive(): Flow<LlmResponse> = flowOf()

              override suspend fun closeSession() {
                if (connects == 6) {
                  trigger.complete(Unit)
                  paused.await()
                }
              }
            }
          }
        }
      val lookup =
        nonBlockingTool("lookup") {
          trigger.await()
          lookupDone.complete(Unit)
          "found"
        }
      val helper = pausingOnTrigger(lookupDone, paused, delayBefore = 1.milliseconds)
      val planner =
        LlmAgent("planner", model, tools = listOf(lookup, helper), mode = AgentMode.CHAT)
      val runConfig =
        RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h1")))
      val stored = runStoredChat(planner, "check", runConfig = runConfig)
      // Assert: lookup's queued answer drains before the pause.
      assertEquals(6, connects)
      assertEquals(
        listOf("call lookup", "call helper", "answer lookup"),
        stored.functionSteps("planner"),
      )
      assertEquals(listOf("call approve"), stored.functionSteps("helper"))
    }
  }

  @Test
  fun chatNode_backgroundToolPausingOnCloseBesideATransfer_pausesWithoutRunningTheTarget() {
    runBlocking {
      // Arrange: a transfer ends the round while a background helper pauses on close.
      val log = mutableListOf<String>()
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
          Part(functionCall = FunctionCall("transfer_to_agent", mapOf("agent_name" to "support"))),
        )
      val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)
      val support =
        LlmAgent(
          "support",
          LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))), log),
          "Helps.",
        )
      val helper = pausingOnClose(chatModel)
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue().apply { sendContent(userMessage("check")) }
      val planner = planner(chatModel, support, tools = listOf(helper))
      val workflow = Workflow("wf", listOf(Edge(Start, started(planner))))
      val unused =
        runLiveWorkflow(workflow, queue, sessionService = sessions) { event ->
          if (event.contentText() == "Hi, support.") queue.close()
        }
      // Assert: the pause wins over the handoff, so the transfer target never connects.
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertEquals(listOf("planner connect", "planner close"), log)
      assertEquals(
        listOf("call helper", "call transfer_to_agent", "answer transfer_to_agent"),
        stored.functionSteps("planner"),
      )
      assertEquals(listOf("call approve"), stored.functionSteps("helper"))
    }
  }

  @Test
  fun chatNode_backgroundToolPausingAlongsideAWriteFailure_pausesInsteadOfFailing() {
    runBlocking {
      // Arrange: a second user message fails to write while a background helper pauses mid-session.
      val trigger = CompletableDeferred<Unit>()
      val paused = CompletableDeferred<Unit>()
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(listOf(modelFunctionCall("helper", mapOf("request" to "check")))),
          beforeSend = { content ->
            if (content.text() == "next") {
              trigger.complete(Unit)
              error("write failed")
            }
          },
        )
      val planner = planner(chatModel, tools = listOf(pausingOnTrigger(trigger, paused)))
      val stored =
        runStoredChat(planner, "check") { event, queue ->
          if (event.functionCalls().any { it.name == "helper" }) {
            queue.sendContent(userMessage("next"))
          }
        }
      // Assert: the mid-connection pause wins over the write failure.
      assertEquals(listOf("call helper"), stored.functionSteps("planner"))
      assertEquals(listOf("call approve"), stored.functionSteps("helper"))
    }
  }

  @Test
  fun taskNode_startedByRunNode_backgroundToolPausingOnCloseBesideFinishTask_stillWritesOutputKey() {
    runBlocking {
      // Arrange: finish_task closes a task round while a background helper pauses on close.
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("helper", mapOf("request" to "check"))),
          Part(functionCall = FunctionCall("finish_task", mapOf("result" to "memo"))),
        )
      val model = LiveNodeModel("writer", listOf(listOf(turn)))
      val helper = pausingOnClose(model)
      val writer =
        LlmAgent(
          "writer",
          model,
          tools = listOf(helper),
          outputKey = "draft",
          mode = AgentMode.TASK,
        )
      val queue = LiveRequestQueue().apply { sendContent(userMessage("write")) }
      val events = runLiveWorkflow(Workflow("wf", listOf(Edge(Start, started(writer)))), queue)
      // Assert: the held finish_task event carries both its output and the outputKey state write.
      val finish = events.single { it.functionResponses().any { r -> r.name == "finish_task" } }
      assertEquals(mapOf("result" to "memo"), finish.output)
      assertEquals(mapOf("result" to "memo"), finish.actions.stateDelta["draft"])
    }
  }

  @Test
  fun chatNode_liveTurnDeferringALongRunningCallBesideATask_letsTheCallerAnswerIt() = runBlocking {
    // Arrange: one chat turn calls a long-running tool that defers its answer, and delegates.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    // The model's reply to the answer ends the delegating step and is dropped; the chat speaks
    // again on its next connection, after the task.
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(turn, modelMessage("Checking.")), listOf(modelMessage("Approved."))),
        log,
      )
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    // Act: the caller answers the deferred call as soon as it sees it, and hangs up once the chat
    // replies after the task.
    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
        if (event.contentText() == "Approved.") queue.close()
        event
          .functionCalls()
          .firstOrNull { it.name == "approve" }
          ?.let { call ->
            val answer =
              FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
            queue.sendContent(
              Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
            )
          }
      }

    // Assert: the chat's connection got the answer, the task ran, then the chat talked again.
    assertEquals("approve", chatModel.connections.first().receivedResponses().single().name)
    assertEquals(
      listOf(
        "planner connect",
        "planner close",
        "booker connect",
        "booker close",
        "planner connect",
        "planner close",
      ),
      log,
    )
    assertEquals(listOf("call approve", "call booker"), events.functionSteps("planner"))
    assertContains(events.functionSteps(Role.USER), "answer booker")
    assertEquals(listOf("Approved."), events.filter { it.author == "planner" }.replies())
  }

  @Test
  fun chatNode_callerAnswersADeferredCallAndTheModelRepliesWithoutARole_endsTheStep() =
    runBlocking {
      // Arrange: as above, but the reply is audio whose content has no role, as Gemini Live sends.
      val log = mutableListOf<String>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("approve", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      val audio = Blob(mimeType = "audio/pcm;rate=24000", data = byteArrayOf(1, 2))
      val spoken = Content(role = null, parts = listOf(Part(inlineData = audio)))
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(listOf(turn, spoken), listOf(modelMessage("Approved."))),
          log,
        )
      val planner =
        LlmAgent(
          name = "planner",
          model = chatModel,
          subAgents = listOf(booker(taskModel)),
          tools =
            listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
          mode = AgentMode.CHAT,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("book"))

      // Act: the caller answers the deferred call and hangs up once the chat talks again.
      val unused =
        withTimeout(10.seconds) {
          runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
            if (event.contentText() == "Approved.") queue.close()
            event
              .functionCalls()
              .firstOrNull { it.name == "approve" }
              ?.let { call ->
                val answer =
                  FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
                queue.sendContent(
                  Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
                )
              }
          }
        }

      // Assert: the role-less reply ended the step, so the task ran and the chat talked again.
      assertEquals("approve", chatModel.connections.first().receivedResponses().single().name)
      assertEquals(
        listOf(
          "planner connect",
          "planner close",
          "booker connect",
          "booker close",
          "planner connect",
          "planner close",
        ),
        log,
      )
    }

  @Test
  fun chatNode_callerAnswersADeferredCallBesideText_endsTheStep() = runBlocking {
    // Arrange: as above, but the caller sends its answer after some text, in one turn.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val audio = Blob(mimeType = "audio/pcm;rate=24000", data = byteArrayOf(1, 2))
    val spoken = Content(role = null, parts = listOf(Part(inlineData = audio)))
    val chatModel =
      LiveNodeModel("planner", listOf(listOf(turn, spoken), listOf(modelMessage("Approved."))), log)
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))
    val sessionService = InMemorySessionService()

    // Act: the caller answers beside text, and hangs up once the chat talks again, or once it hears
    // the role-less reply, which reaches it only while the step stays open.
    val events =
      withTimeout(10.seconds) {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, planner))),
          queue,
          sessionService = sessionService,
        ) { event ->
          if (event.contentText() == "Approved." || event.hasAudio()) queue.close()
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { call ->
              val answer =
                FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
              queue.sendContent(
                userMessage(Part(text = "approved"), Part(functionResponse = answer))
              )
            }
        }
      }

    // Assert: the answer counted, so the role-less reply ended the step unheard and the task ran,
    // and only the deferred function response (not the text beside it) was stored in the session.
    assertEquals(emptyList(), events.filter { it.hasAudio() })
    assertEquals(listOf("booker connect", "booker close"), log.filter { "booker" in it })
    val storedEvents =
      sessionService.getSession(SessionKey("app", "user", "live"))?.events.orEmpty()
    val storedAnswerParts =
      storedEvents
        .single { it.functionResponses().any { fr -> fr.name == "approve" } }
        .content
        ?.parts
        .orEmpty()
    assertEquals(1, storedAnswerParts.size)
    assertEquals("approve", storedAnswerParts.single().functionResponse?.name)
    assertTrue(storedEvents.none { it.contentText() == "approved" })
  }

  @Test
  fun chatNode_modelSpeaksWithoutARoleBeforeTheCallerAnswersADeferredCall_keepsTheStepOpen() =
    runBlocking {
      // Arrange: after its delegating turn the chat speaks role-less audio, then talks again.
      val log = mutableListOf<String>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("approve", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      val audio = Blob(mimeType = "audio/pcm;rate=24000", data = byteArrayOf(1, 2))
      val spoken = Content(role = null, parts = listOf(Part(inlineData = audio)))
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(
            listOf(turn, spoken, modelMessage("Still here.")),
            listOf(modelMessage("Booked.")),
          ),
          log,
        )
      val planner =
        LlmAgent(
          name = "planner",
          model = chatModel,
          subAgents = listOf(booker(taskModel)),
          tools =
            listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
          mode = AgentMode.CHAT,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("book"))

      // Act: the caller talks twice instead of answering the deferred call.
      val events =
        withTimeout(10.seconds) {
          runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
            if (event.contentText() == "Booked.") queue.close()
            if (event.functionCalls().any { it.name == "approve" }) {
              queue.sendContent(userMessage("hello?"))
              queue.sendContent(userMessage("still there?"))
            }
          }
        }

      // Assert: the role-less speech stayed part of the step, which ended at the next turn.
      assertEquals(
        listOf(audio),
        events
          .filter { it.author == "planner" && it.hasAudio() }
          .map { it.content?.parts?.single()?.inlineData },
      )
      assertEquals(listOf("Booked."), events.filter { it.author == "planner" }.replies())
    }

  @Test
  fun chatNode_callbackDropsTheAnswerBesideTheCallersText_keepsTheStepOpen() = runBlocking {
    // Arrange: as above, but a before-model callback strips function responses from the caller's
    // turns, so an answer sent beside text never reaches the model.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val audio = Blob(mimeType = "audio/pcm;rate=24000", data = byteArrayOf(1, 2))
    val spoken = Content(role = null, parts = listOf(Part(inlineData = audio)))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(turn, spoken, modelMessage("Still here.")), listOf(modelMessage("Booked."))),
        log,
      )
    val stripAnswers = BeforeModelCallback { _, request ->
      val contents =
        request.contents.map { c -> c.copy(parts = c.parts.filter { it.text != null }) }
      CallbackChoice.Continue(request.copy(contents = contents))
    }
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
        beforeModelCallbacks = listOf(stripAnswers),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    val sessionService = InMemorySessionService()

    // Act: the caller answers the deferred call beside text, then talks again.
    val events =
      withTimeout(10.seconds) {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, planner))),
          queue,
          sessionService = sessionService,
        ) { event ->
          if (event.contentText() == "Booked.") queue.close()
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { call ->
              val answer =
                FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
              queue.sendContent(userMessage(Part(functionResponse = answer), Part(text = "hello?")))
              queue.sendContent(userMessage("still there?"))
            }
        }
      }

    // Assert: the stripped answer neither reached any connection nor entered the session.
    assertTrue(chatModel.connections.first().receivedResponses().isEmpty())
    assertEquals(
      emptyList(),
      chatModel.connections.flatMap { it.receivedResponses() }.filter { it.name == "approve" },
    )
    val storedAnswers =
      sessionService
        .getSession(SessionKey("app", "user", "live"))
        ?.events
        .orEmpty()
        .flatMap { it.functionResponses() }
        .filter { it.name == "approve" }
    assertEquals(emptyList(), storedAnswers)
    assertEquals(
      listOf(audio),
      events
        .filter { it.author == "planner" && it.hasAudio() }
        .map { it.content?.parts?.single()?.inlineData },
    )
  }

  @Test
  fun chatNode_callbackBlocksMixedDeferredAnswer_doesNotStoreOrSendIt() = runBlocking {
    // Arrange: a before-model callback blocks any turn carrying a function response.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel = LiveNodeModel("planner", listOf(listOf(turn)), log)
    val blockMixed = BeforeModelCallback { _, request ->
      if (request.contents.any { c -> c.parts.any { it.functionResponse != null } }) {
        CallbackChoice.Break(LlmResponse(content = modelMessage("Blocked.")))
      } else {
        CallbackChoice.Continue(request)
      }
    }
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
        beforeModelCallbacks = listOf(blockMixed),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))
    val sessionService = InMemorySessionService()

    // Act: the caller answers the deferred call beside text, which the callback blocks.
    val events =
      withTimeout(10.seconds) {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, planner))),
          queue,
          sessionService = sessionService,
        ) { event ->
          if (event.contentText() == "Blocked.") queue.close()
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { call ->
              val answer =
                FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
              val mixed = userMessage(Part(functionResponse = answer), Part(text = "hello?"))
              queue.send(LiveRequest(ContentInput(mixed), stateDelta = mapOf("k" to "v")))
            }
        }
      }

    // Assert: the blocked reply was emitted, the answer stayed out of the model and session, and
    // the request's state change was still stored.
    assertTrue(events.any { it.contentText() == "Blocked." })
    assertTrue(chatModel.connections.all { it.receivedResponses().isEmpty() })
    val sessionEvents =
      sessionService.getSession(SessionKey("app", "user", "live"))?.events.orEmpty()
    val storedAnswers =
      sessionEvents.flatMap { it.functionResponses() }.filter { it.name == "approve" }
    assertEquals(emptyList(), storedAnswers)
    val deltaEvent = sessionEvents.single { it.actions.stateDelta["k"] == "v" }
    assertEquals(null, deltaEvent.content)
  }

  @Test
  fun chatNode_modelSpeaksWithoutARoleBeforeTheCallerAnswers_theCallerHearsItFirst() = runBlocking {
    // Arrange: after its delegating turn the chat speaks role-less audio, then replies to the
    // caller's answer.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val audio = Blob(mimeType = "audio/pcm;rate=24000", data = byteArrayOf(1, 2))
    val spoken = Content(role = null, parts = listOf(Part(inlineData = audio)))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(turn, spoken, modelMessage("Approved.")), listOf(modelMessage("Booked."))),
        log,
      )
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))
    var approveId: String? = null

    // Act: the caller talks on seeing the calls, and answers the deferred call only once it
    // hears the speech.
    val unused =
      withTimeout(10.seconds) {
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
          if (event.contentText() == "Booked.") queue.close()
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let {
              approveId = it.id
              queue.sendContent(userMessage("hello?"))
            }
          if (event.author == "planner" && event.hasAudio()) {
            val answer =
              FunctionResponse(id = approveId, name = "approve", response = mapOf("ok" to true))
            queue.sendContent(
              Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
            )
          }
        }
      }

    // Assert: the caller heard the speech in time to answer, so the task ran.
    assertEquals("approve", chatModel.connections.first().receivedResponses().single().name)
    assertEquals(listOf("booker connect", "booker close"), log.filter { "booker" in it })
  }

  @Test
  fun chatNode_recordingSavedWhileADelegatingStepWaitsOnTheCaller_reachesTheCaller() = runBlocking {
    // Arrange: the chat speaks and is barged in on, then delegates beside a deferred call; its
    // speech saves in the background, so the recording arrives while the step waits on the caller.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(partOfTurn(audio()), INTERRUPTED, turn, modelMessage("Approved.")),
          listOf(modelMessage("Booked.")),
        ),
        log,
      )
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
      )
    val waitingOnCaller = CompletableDeferred<Unit>()
    val slowStore = SaveHookArtifactService { waitingOnCaller.await() }
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))
    var approveId: String? = null

    // Act: the caller goes on after the barge-in, and answers the deferred call once it gets the
    // recording.
    val events =
      withTimeout(10.seconds) {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, planner))),
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = slowStore,
        ) { event ->
          if (event.contentText() == "Booked.") queue.close()
          if (event.author == "planner" && event.interrupted) {
            queue.sendContent(userMessage("go on"))
          }
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let {
              approveId = it.id
              waitingOnCaller.complete(Unit)
            }
          if (
            event.author == "planner" && event.content?.parts?.any { it.fileData != null } == true
          ) {
            val answer =
              FunctionResponse(id = approveId, name = "approve", response = mapOf("ok" to true))
            queue.sendContent(
              Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
            )
          }
        }
      }

    // Assert: the recording reached the caller and did not end the step, which ended at the reply.
    assertEquals(listOf("planner"), events.recordings().map { it.author })
    assertEquals("approve", chatModel.connections.first().receivedResponses().single().name)
  }

  @Test
  fun chatNode_callbackHandsOffOnSpeechWhileADelegatingStepWaits_defersTheHandoff() = runBlocking {
    // Arrange: the chat delegates beside a deferred call, and a callback hands off on its next
    // speech.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val supportModel = LiveNodeModel("support", listOf(listOf(modelMessage("Hi, support."))), log)
    val support = LlmAgent(name = "support", model = supportModel, description = "Helps.")
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel = LiveNodeModel("planner", listOf(listOf(turn, spoke("Handing you over."))), log)
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel), support),
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        afterModelCallbacks =
          listOf(
            AfterModelCallback { context, response ->
              if (response.outputTranscription != null) {
                context.actions.transferToAgent = "support"
              }
              response
            }
          ),
        mode = AgentMode.CHAT,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    // Act: the caller answers the deferred call, which brings the speech.
    val unused =
      withTimeout(10.seconds) {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, started(planner)))),
          queue,
          resumable = true,
          sessionService = sessions,
        ) { event ->
          if (event.contentText() == "Hi, support.") queue.close()
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { call ->
              val answer =
                FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
              queue.sendContent(
                Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
              )
            }
        }
      }

    // Assert: the turn handed over only once the task answered, and the handoff is stored, though a
    // callback set it on a partial transcription.
    assertEquals(
      listOf(
        "planner connect",
        "planner close",
        "booker connect",
        "booker close",
        "support connect",
        "support close",
      ),
      log,
    )
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertEquals(
      listOf("support"),
      stored.mapNotNull { it.customMetadata?.get("adk_deferred_handoff") },
    )
  }

  @Test
  fun chatNode_earlierTurnsDeferredCallUnanswered_roleLessReplyStillEndsTheStep() = runBlocking {
    // Arrange: an earlier turn leaves a deferred call unanswered; the next turn delegates beside
    // another, which the caller answers, and the model replies role-less.
    val log = mutableListOf<String>()
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
    val turn =
      modelMessage(
        Part(functionCall = FunctionCall("approve", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val audio = Blob(mimeType = "audio/pcm;rate=24000", data = byteArrayOf(1, 2))
    val spoken = Content(role = null, parts = listOf(Part(inlineData = audio)))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("hold", emptyMap()), turn, spoken),
          listOf(modelMessage("Booked.")),
        ),
        log,
      )
    val deferred = { name: String ->
      DummyTool(name = name, isLongRunning = true, onRun = { _, _ -> Unit })
    }
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(deferred("hold"), deferred("approve")),
        mode = AgentMode.CHAT,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    // Act: the caller leaves `hold` unanswered, goes on, and answers `approve`.
    val unused =
      withTimeout(10.seconds) {
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
          if (event.contentText() == "Booked.") queue.close()
          if (event.functionCalls().any { it.name == "hold" }) queue.sendContent(userMessage("go"))
          event
            .functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { call ->
              val answer =
                FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
              queue.sendContent(
                Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
              )
            }
        }
      }

    // Assert: the role-less reply ended the step, so the task ran.
    assertEquals(listOf("booker connect", "booker close"), log.filter { "booker" in it })
  }

  @Test
  fun chatNode_liveTaskDelegationWithACallersHandle_onlyTheFirstSessionResumesIt() = runBlocking {
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
          listOf(modelMessage("Booked.")),
        ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))
    val handle = SessionResumptionConfig(handle = "h-1")

    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel))))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(sessionResumption = handle)),
      ) { event ->
        if (event.contentText() == "Booked.") queue.close()
      }

    // Assert: later sessions start fresh, so the chat's second one is sent the task's answer.
    val sessions = listOf(chatModel.requests[0], taskModel.requests.single(), chatModel.requests[1])
    assertEquals(
      listOf("h-1", null, null),
      sessions.map { it.liveConnectConfig.sessionResumption?.handle },
    )
    assertEquals("booker", chatModel.connections[1].receivedResponses().single().name)
  }

  @Test
  fun chatNodes_liveInParallel_secondFailsBeforeItConnects() = runBlocking {
    val leftModel = LiveNodeModel("left", listOf(emptyList()))
    val rightModel = LiveNodeModel("right", listOf(emptyList()))
    val left = LlmAgent(name = "left", model = leftModel, mode = AgentMode.CHAT)
    val right = LlmAgent(name = "right", model = rightModel, mode = AgentMode.CHAT)

    val failure =
      assertFailsWith<IllegalStateException> {
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, left), Edge(Start, right))),
          LiveRequestQueue(),
        )
      }

    assertContains(failure.message.orEmpty(), "cannot start while live node")
    assertEquals(1, (leftModel.connections + rightModel.connections).size)
  }

  @Test
  fun chatNode_liveDelegatedTaskCutOffMidSpeech_savesItsAudioAndStaysFinished() = runBlocking {
    // Arrange: the task speaks, then finishes on the user's reply before its turn completes.
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(audio(), finishTask("result" to "booked"))),
        completesTurns = false,
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book"))),
          listOf(modelMessage("Booked.")),
        ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    // Act: the caller answers the task by voice, then hangs up once the chat replies.
    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel))))),
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
      ) { event ->
        if (event.author == "booker" && event.hasAudio()) {
          queue.sendRealtime(RealtimeInput.Audio(Blob("audio/pcm", data = ByteArray(8))))
        }
        if (event.contentText() == "Booked.") queue.close()
      }

    // Assert: the task keeps its audio, and its finish stays the last event in its scope.
    assertEquals(listOf("user", "booker"), events.recordings().map { it.author })
    val taskScope = events.first { it.author == "booker" }.isolationScope
    val last = events.last { it.isolationScope == taskScope }
    assertEquals(listOf("finish_task"), last.functionResponses().map { it.name })
    assertEquals(listOf("Booked."), events.filter { it.author == "planner" }.replies())
  }

  @Test
  fun chatNode_liveTurnDeferringALongRunningCallBesideATask_talksAgainBeforeItIsAnswered() =
    runBlocking {
      // Arrange: one chat turn calls a long-running tool that defers its answer, and delegates.
      val log = mutableListOf<String>()
      val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log)
      val turn =
        modelMessage(
          Part(functionCall = FunctionCall("approve", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(listOf(turn, modelMessage("Still here.")), listOf(modelMessage("Booked."))),
          log,
        )
      val planner =
        LlmAgent(
          name = "planner",
          model = chatModel,
          subAgents = listOf(booker(taskModel)),
          tools =
            listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
          mode = AgentMode.CHAT,
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("book"))

      // Act: the caller speaks instead of answering the deferred call, and hangs up once the chat
      // talks again.
      val unused =
        runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
          if (event.contentText() == "Booked.") queue.close()
          if (event.functionCalls().any { it.name == "approve" }) {
            queue.sendContent(userMessage("still there?"))
          }
        }

      // Assert: as in ADK Python, the chat reconnects after the task with the call left open.
      assertEquals(
        listOf("booker connect", "planner connect"),
        log.drop(2).filter { "connect" in it },
      )
      // The new connection's history has the open call and the task's answer, and no other answer.
      val replayed = chatModel.connections[1].received.flatMap { it.parts }
      assertContains(replayed.mapNotNull { it.functionCall?.name }, "approve")
      assertEquals(listOf("booker"), replayed.mapNotNull { it.functionResponse?.name })
    }

  @Test
  fun chatNode_liveTurnMixingAStreamAndATask_recordsTheStreamStopped() = runBlocking {
    val mixedTurn =
      modelMessage(
        Part(functionCall = FunctionCall("monitor", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val chatModel =
      LiveNodeModel("planner", listOf(listOf(mixedTurn), listOf(modelMessage("Booked."))))
    val taskModel = LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))))
    val planner =
      LlmAgent(
        name = "planner",
        model = chatModel,
        subAgents = listOf(booker(taskModel)),
        tools = listOf(DummyTool("monitor") { _, _ -> flow<String> { awaitCancellation() } }),
        mode = AgentMode.CHAT,
      )
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("book"))

    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner))),
        queue,
        sessionService = sessions,
      ) { event ->
        if (event.contentText() == "Booked.") queue.close()
      }

    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    assertContains(lastMonitorAnswer(stored), "stopped streaming")
  }

  @Test
  fun chatNode_queueClosesAfterTheTaskAnswers_doesNotReconnect() = runBlocking {
    val log = mutableListOf<String>()
    val taskModel =
      LiveNodeModel("booker", listOf(listOf(finishTask("result" to "booked"))), log = log)
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(modelFunctionCall("booker", mapOf("request" to "book a trip"))),
          listOf(modelMessage("Booked.")),
        ),
        log = log,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))

    // Act: the user hangs up once the task has answered.
    val unused =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, planner(chatModel, booker(taskModel))))),
        queue,
      ) { event ->
        if (event.author == "booker" && event.output != null) queue.close()
      }

    assertEquals(listOf("planner connect", "planner close", "booker connect", "booker close"), log)
  }

  @Test
  fun taskNode_inTheGraph_longRunningCallAnsweredLive_handsItsOutputOn() = runBlocking {
    val (model, events) = runTaskWithALongRunningCallAnsweredLive(wrap = { it }, resumable = false)

    // Assert: the caller's answer reached the task's connection, and its output the next node.
    assertEquals(listOf("approve"), model.connections.single().receivedResponses().map { it.name })
    assertEquals(
      listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_inTheGraph_longRunningCallAnsweredLiveResumably_endsTheWorkflow() = runBlocking {
    val (_, events) = runTaskWithALongRunningCallAnsweredLive(wrap = { it }, resumable = true)

    assertEquals(
      listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_startedByRunNode_longRunningCallAnsweredLive_handsItsOutputOn() = runBlocking {
    val (model, events) =
      runTaskWithALongRunningCallAnsweredLive(wrap = ::started, resumable = false)

    assertEquals(listOf("approve"), model.connections.single().receivedResponses().map { it.name })
    assertEquals(
      listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
      events.mapNotNull { it.output },
    )
  }

  @Test
  fun taskNode_startedByRunNode_longRunningCallAnsweredLiveResumably_endsTheWorkflow() =
    runBlocking {
      val (_, events) = runTaskWithALongRunningCallAnsweredLive(wrap = ::started, resumable = true)

      assertEquals(
        listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
        events.mapNotNull { it.output },
      )
      assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
    }

  @Test
  fun taskNode_inTheGraph_oneOfTwoLongRunningCallsAnsweredLive_keepsWaitingOnTheOther() =
    runBlocking {
      // Arrange: the task asks to approve two items in one turn, then finishes.
      val bothItems =
        modelMessage(
          Part(functionCall = FunctionCall("approve", mapOf("item" to "memo"))),
          Part(functionCall = FunctionCall("approve", mapOf("item" to "draft"))),
        )
      val model =
        LiveNodeModel("writer", listOf(listOf(bothItems, finishTask("result" to "approved"))))
      val writer = approvingTask(model)
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      // Act: the caller answers only the memo's call.
      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, writer), Edge(writer, CaptureInput("capture")))),
          queue,
          resumable = true,
        ) { event ->
          answerApprovals(event, queue) { it.args["item"] == "memo" }
        }

      // Assert: the draft's open call keeps the task waiting, so its output goes no further.
      assertEquals(
        listOf("approve"),
        model.connections.single().receivedResponses().map { it.name },
      )
      assertEquals(listOf(mapOf("result" to "approved")), events.mapNotNull { it.output })
      assertFalse(events.any { it.actions.endOfAgent })
    }

  @Test
  fun chatNode_longRunningCallAnsweredLiveResumably_endsTheWorkflow() = runBlocking {
    // Arrange: the chat asks for approval, then speaks once it has the answer.
    val model =
      LiveNodeModel(
        "planner",
        listOf(listOf(modelFunctionCall("approve", mapOf("item" to "trip")), modelMessage("Done."))),
      )
    val planner =
      LlmAgent(
        name = "planner",
        model = model,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan"))

    // Act: the caller answers the call, and hangs up once the chat speaks.
    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue, resumable = true) { event
        ->
        if (event.contentText() == "Done.") queue.close()
        answerApprovals(event, queue)
      }

    // Assert: with its call answered, the chat ends the workflow as one that made no call does.
    assertEquals(listOf("approve"), model.connections.single().receivedResponses().map { it.name })
    assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_inTheGraph_longRunningToolsOwnFirstResult_keepsItWaitingOnTheCaller() = runBlocking {
    // Arrange: the tool answers "pending" itself, and the caller never answers the call.
    val model = approvingModel()
    val writer = approvingTask(model, firstResult = mapOf("status" to "pending"))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events = runLiveWorkflow(writerCaptureWorkflow(writer), queue, resumable = true)

    // Assert: the tool's own answer reached the model, but the call still waits on the caller.
    assertEquals(listOf("approve"), model.connections.single().receivedResponses().map { it.name })
    assertEquals(listOf(mapOf("result" to "approved")), events.mapNotNull { it.output })
    assertFalse(events.any { it.actions.endOfAgent })
  }

  @Test
  fun taskNode_inTheGraph_callerAnswersAfterTheToolsOwnFirstResult_handsItsOutputOn() =
    runBlocking {
      // Arrange: the tool answers "pending" itself, and the model finishes once both answers came.
      val model = approvingModel(middle = modelMessage("Waiting for approval."))
      val writer = approvingTask(model, firstResult = mapOf("status" to "pending"))
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      // Act: the caller answers the call as well.
      val events =
        runLiveWorkflow(
          Workflow("wf", listOf(Edge(Start, writer), Edge(writer, CaptureInput("capture")))),
          queue,
          resumable = true,
        ) { event ->
          answerApprovals(event, queue)
        }

      // Assert: the caller's answer, not the tool's, stopped the task waiting.
      assertEquals(
        listOf("approve", "approve"),
        model.connections.single().receivedResponses().map { it.name },
      )
      assertEquals(
        listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
        events.mapNotNull { it.output },
      )
      assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
    }

  @Test
  fun taskNode_inTheGraph_longRunningStreamsOwnValue_keepsItWaitingOnTheCaller() = runBlocking {
    // Arrange: the tool streams a value itself, and the caller never answers the call.
    val model = approvingModel(middle = modelMessage("Waiting for approval."))
    val writer = approvingTask(model, firstResult = flowOf(mapOf("progress" to 50)))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events = runLiveWorkflow(writerCaptureWorkflow(writer), queue, resumable = true)

    // Assert: the stream's pending answer and its value reached the model; the call still waits.
    assertEquals(
      listOf("approve", "approve"),
      model.connections.single().receivedResponses().map { it.name },
    )
    assertEquals(listOf(mapOf("result" to "approved")), events.mapNotNull { it.output })
    assertFalse(events.any { it.actions.endOfAgent })
  }

  @Test
  fun taskNode_inTheGraph_resumedAfterALaterPause_handsItsOutputOn() = runBlocking {
    // Arrange: the caller answers the task's call live, and the workflow pauses at `ask` after it.
    val model = approvingModel()
    val writer = approvingTask(model)
    val ask = askNode()
    val runner =
      resumableRunner(
        Workflow(
          "wf",
          listOf(Edge(Start, writer), Edge(writer, ask), Edge(ask, CaptureInput("capture"))),
        )
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    val live =
      withTimeout(30.seconds) {
        runner.runLive("user", "live", queue).onEach { answerApprovals(it, queue) }.toList()
      }
    assertEquals(listOf(mapOf("result" to "approved")), live.mapNotNull { it.output })

    // Act: resume with `ask`'s answer.
    val resumed =
      withTimeout(30.seconds) {
        runner.runAsync("user", "live", newMessage = requestInputAnswer("ask_1", "yes")).toList()
      }

    // Assert: the live-answered task replays instead of re-parking, so `ask` and `capture` finish.
    assertEquals(1, model.connections.size)
    val expected = mapOf("task" to mapOf("result" to "approved"), "ok" to "yes")
    assertEquals(
      listOf(mapOf("result" to "approved"), expected, mapOf("received" to expected)),
      resumed.mapNotNull { it.output },
    )
    assertEquals(listOf("wf"), resumed.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_startedByRunNode_resumedAfterALaterPause_handsItsOutputOn() = runBlocking {
    // Arrange: a `runNode` caller runs the task live, then pauses at `requestInput`.
    val model = approvingModel()
    val writer = approvingTask(model)
    val parent =
      node<Any?, Any?>("parent", rerunOnResume = true) { context, input ->
        val taskOutput = context.runNode(writer, nodeInput = input)
        val ok =
          context.resumeInputs["ask_1"] ?: requestInput(interruptId = "ask_1", message = "Ok?")
        mapOf("task" to taskOutput, "ok" to ok)
      }
    val runner =
      resumableRunner(
        Workflow("wf", listOf(Edge(Start, parent), Edge(parent, CaptureInput("capture"))))
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    val unused =
      withTimeout(30.seconds) {
        runner.runLive("user", "live", queue).onEach { answerApprovals(it, queue) }.toList()
      }

    // Act: resume with `ask_1`'s answer.
    val resumed =
      withTimeout(30.seconds) {
        runner.runAsync("user", "live", newMessage = requestInputAnswer("ask_1", "yes")).toList()
      }

    // Assert: `writer` replays inside `parent` without reconnecting, and `wf` finishes.
    assertEquals(1, model.connections.size)
    val expected = mapOf("task" to mapOf("result" to "approved"), "ok" to "yes")
    assertEquals(listOf(expected, mapOf("received" to expected)), resumed.mapNotNull { it.output })
    assertEquals(listOf("wf"), resumed.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun chatNode_twoLongRunningCallsAnsweredAcrossAPause_endsTheWorkflow() = runBlocking {
    // Arrange: the chat asks to approve two items; one is answered live and the other on resume.
    val bothItems =
      modelMessage(
        Part(functionCall = FunctionCall("approve", mapOf("item" to "memo"))),
        Part(functionCall = FunctionCall("approve", mapOf("item" to "draft"))),
      )
    val model =
      LiveNodeModel(
        "planner",
        scripts = listOf(listOf(bothItems, modelMessage("Waiting on draft."))),
        turnReplies = listOf(modelMessage("All approved.")),
      )
    val planner =
      LlmAgent(
        name = "planner",
        model = model,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.CHAT,
      )
    val runner = resumableRunner(Workflow("wf", listOf(Edge(Start, planner))))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan"))
    var draftId: String? = null
    val live =
      withTimeout(30.seconds) {
        runner
          .runLive("user", "live", queue)
          .onEach { event ->
            event
              .functionCalls()
              .firstOrNull { it.args["item"] == "draft" }
              ?.let { draftId = it.id }
            answerApprovals(event, queue) { it.args["item"] == "memo" }
            if (event.contentText() == "Waiting on draft.") queue.close()
          }
          .toList()
      }
    assertFalse(live.any { it.actions.endOfAgent })

    // Act: resume with the second call's answer.
    val secondAnswer = userFunctionResponse("approve", checkNotNull(draftId), mapOf("ok" to true))
    val resumed =
      withTimeout(30.seconds) {
        runner.runAsync("user", "live", newMessage = secondAnswer).toList()
      }

    // Assert: the first call stays answered, so the chat replies and ends the workflow.
    assertEquals(listOf("All approved."), resumed.filter { it.author == "planner" }.replies())
    assertEquals(
      listOf("planner", "wf"),
      resumed.filter { it.actions.endOfAgent }.map { it.author },
    )
  }

  @Test
  fun taskNode_inTheGraph_callersAnswerBesideTheToolsOwn_isStoredOnceAsTheUsers() = runBlocking {
    // Arrange: the tool answers "pending" itself, and the caller answers the call too.
    val model = approvingModel(middle = modelMessage("Waiting for approval."))
    val writer = approvingTask(model, firstResult = mapOf("status" to "pending"))
    val sessions = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val unused =
      runLiveWorkflow(
        writerCaptureWorkflow(writer),
        queue,
        resumable = true,
        sessionService = sessions,
      ) { event ->
        answerApprovals(event, queue)
      }

    // Assert: the caller's answer is stored once as the user's; the tool's own stays the agent's.
    val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
    val answers = stored.flatMap { event ->
      event.functionResponses().filter { it.name == "approve" }.map { event.author to it.response }
    }
    assertEquals(
      listOf("user" to mapOf("ok" to true), "writer" to mapOf("status" to "pending")),
      answers.sortedBy { it.first },
    )
  }

  @Test
  fun taskNode_inASubWorkflow_retriedAfterACallAnsweredLive_handsItsOutputOn() = runBlocking {
    // Arrange: the caller answers the task's call live, and the node after it fails once, which
    // retries the sub-workflow in the same run.
    val model = approvingModel()
    val writer = approvingTask(model)
    var checkRuns = 0
    val checker =
      node<Any?, Any?>("checker") { _, input ->
        checkRuns++
        if (checkRuns == 1) error("first check fails")
        input
      }
    val sub =
      Workflow(
        "sub",
        listOf(Edge(Start, writer), Edge(writer, checker)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events =
      runLiveWorkflow(
        Workflow("wf", listOf(Edge(Start, sub), Edge(sub, CaptureInput("capture")))),
        queue,
        resumable = true,
      ) { event ->
        answerApprovals(event, queue)
      }

    // Assert: the retry replays the answered task instead of waiting on it, so its output goes on.
    assertEquals(2, checkRuns)
    assertEquals(1, model.connections.size)
    assertContains(
      events.mapNotNull { it.output },
      mapOf("received" to mapOf("result" to "approved")),
    )
  }

  @Test
  fun taskNode_inTheGraph_longRunningToolThrows_handsItsOutputOn() = runBlocking {
    // Arrange: `approve` throws; the error answer lets the model finish with a fallback.
    val model = approvingModel(result = "fallback")
    val writer = approvingTask(model) { throw IllegalStateException("boom") }
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events = runLiveWorkflow(writerCaptureWorkflow(writer), queue, resumable = true)

    // Assert: the failed call received its error answer and no longer holds the finished task.
    assertEquals(
      listOf("approve" to setOf("error")),
      model.connections.single().receivedResponses().map { it.name to it.response.keys },
    )
    assertEquals(
      listOf(mapOf("result" to "fallback"), mapOf("received" to mapOf("result" to "fallback"))),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_inTheGraph_longRunningToolReturnsErrorText_keepsItWaitingOnTheCaller() =
    runBlocking {
      // Arrange: the tool returns the same error map as a failed invocation, without throwing.
      val model = approvingModel()
      val errorMap = mapOf("error" to "Invoking `approve()` failed with an internal error.")
      val writer = approvingTask(model, firstResult = errorMap)
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      val events = runLiveWorkflow(writerCaptureWorkflow(writer), queue, resumable = true)

      // Assert: returning error text is not an invocation failure, so the call still waits.
      assertEquals(listOf(mapOf("result" to "approved")), events.mapNotNull { it.output })
      assertFalse(events.any { it.actions.endOfAgent })
    }

  @Test
  fun taskNode_inTheGraph_resumedAfterALongRunningToolThrows_handsItsOutputOn() = runBlocking {
    // Arrange: `approve` throws, the task finishes with a fallback, and the workflow pauses at
    // `ask`.
    val model = approvingModel(result = "fallback")
    val writer = approvingTask(model) { throw IllegalStateException("boom") }
    val ask = askNode()
    val runner =
      resumableRunner(
        Workflow(
          "wf",
          listOf(Edge(Start, writer), Edge(writer, ask), Edge(ask, CaptureInput("capture"))),
        )
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    val unused = withTimeout(30.seconds) { runner.runLive("user", "live", queue).toList() }

    // Act: resume with `ask`'s answer.
    val resumed =
      withTimeout(30.seconds) {
        runner.runAsync("user", "live", newMessage = requestInputAnswer("ask_1", "yes")).toList()
      }

    // Assert: resume treats the failed call as closed, replaying `writer` without reconnecting.
    assertEquals(1, model.connections.size)
    val expected = mapOf("task" to mapOf("result" to "fallback"), "ok" to "yes")
    assertEquals(
      listOf(mapOf("result" to "fallback"), expected, mapOf("received" to expected)),
      resumed.mapNotNull { it.output },
    )
    assertEquals(listOf("wf"), resumed.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_inTheGraph_ownFirstResultReplayedAfterADrop_keepsItWaitingOnTheCaller() =
    runBlocking {
      // Arrange: writing the tool's own "pending" answer fails on the first connection and replays
      // on the second; the caller never answers the call.
      val model = failApproveSendModel()
      val writer = approvingTask(model, firstResult = mapOf("status" to "pending"))
      val sessions = InMemorySessionService()
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))
      val runConfig =
        RunConfig(
          live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "resume_1"))
        )

      val events =
        runLiveWorkflow(
          writerCaptureWorkflow(writer),
          queue,
          runConfig = runConfig,
          resumable = true,
          sessionService = sessions,
        )

      // Assert: the replayed answer stayed the agent's own, so the call still waits on the caller.
      assertEquals(2, model.connections.size)
      assertEquals(listOf("approve"), model.connections[1].receivedResponses().map { it.name })
      assertEquals(listOf(mapOf("result" to "approved")), events.mapNotNull { it.output })
      assertFalse(events.any { it.actions.endOfAgent })
      val stored = checkNotNull(sessions.getSession(SessionKey("app", "user", "live"))).events
      assertTrue(stored.none { it.author == Role.USER && it.functionResponses().isNotEmpty() })
    }

  @Test
  fun taskNode_inTheGraph_answerSendCancelledByFinishTask_handsItsOutputOn() = runBlocking {
    assertAnswerSendCancelledByFinishTaskHandsOutputOn()
  }

  @Test
  fun taskNode_inTheGraph_answerSendCancelledByFinishTaskWithResumptionHandle_handsItsOutputOn() =
    runBlocking {
      val runConfig =
        RunConfig(
          live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "resume_1"))
        )
      assertAnswerSendCancelledByFinishTaskHandsOutputOn(runConfig)
    }

  private suspend fun assertAnswerSendCancelledByFinishTaskHandsOutputOn(
    runConfig: RunConfig? = null
  ) {
    // Arrange: `sendContent` delivers the caller's answer, triggering `finish_task`, and suspends
    // until the ending round cancels the sender.
    val model =
      LiveNodeModel(
        "writer",
        scripts =
          listOf(
            listOf(
              modelFunctionCall("approve", mapOf("item" to "memo")),
              finishTask("result" to "approved"),
            )
          ),
        stallAfterSend = ::answersApprove,
      )
    val writer = approvingTask(model)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events =
      runLiveWorkflow(
        writerCaptureWorkflow(writer),
        queue,
        runConfig = runConfig,
        resumable = true,
      ) { event ->
        answerApprovals(event, queue)
      }

    // Assert: cancelling `sendContent` after delivery still clears the wait and passes output on.
    assertEquals(
      listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_inTheGraph_callerAnswerStoredBeforeFreshRestart_handsItsOutputOn() = runBlocking {
    // Arrange: the caller's answer is stored, then a handle-less go-away restarts the session
    // fresh, sending the stored answer in the new connection's history.
    val model = failApproveSendModel()
    val writer = approvingTask(model)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    val events =
      runLiveWorkflow(writerCaptureWorkflow(writer), queue, resumable = true) { event ->
        answerApprovals(event, queue)
      }

    // Assert: the restarted turn records the stored answer as sent, so `capture` receives output.
    assertEquals(2, model.connections.size)
    assertEquals(
      listOf(mapOf("result" to "approved"), mapOf("received" to mapOf("result" to "approved"))),
      events.mapNotNull { it.output },
    )
    assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
  }

  @Test
  fun taskNode_callerAnswerBesideTextStoredBeforeFreshRestart_sendsTheTextToTheNewSession() =
    runBlocking {
      // Arrange: as above, but the caller sends a note beside the answer it waits on.
      val model = failApproveSendModel()
      val sessionService = InMemorySessionService()

      val events = runApprovalBesideNote(model, sessionService)

      // Assert: history replays the first turn and the stored answer, and the note follows as a
      // turn that the session does not store.
      assertEquals(2, model.connections.size)
      assertEquals(listOf("write", "note"), model.connections[1].receivedTexts())
      assertEquals(1, model.connections[1].receivedResponses().count { it.name == "approve" })
      assertEquals(Role.USER, model.connections[1].received.last().role)
      assertTrue(storedTexts(sessionService).none { it == "note" })
      assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
    }

  @Test
  fun taskNode_noteBesideAStoredAnswerCutTwiceByFreshRestarts_reachesTheThirdSession() =
    runBlocking {
      // Arrange: the answer's send fails, then the note's replay fails too.
      val model =
        LiveNodeModel(
          "writer",
          scripts =
            listOf(
              listOf(modelFunctionCall("approve", mapOf("item" to "memo"))),
              emptyList(),
              listOf(finishTask("result" to "approved")),
            ),
          failSend = { answersApprove(it) || it.text() == "note" },
          failedSendsMax = 2,
        )

      val events = runApprovalBesideNote(model, InMemorySessionService())

      // Assert: the note survives a second restart, and history carries the answer once.
      assertEquals(3, model.connections.size)
      assertEquals(listOf("write", "note"), model.connections[2].receivedTexts())
      assertEquals(1, model.connections[2].receivedResponses().count { it.name == "approve" })
      assertEquals(listOf("wf"), events.filter { it.actions.endOfAgent }.map { it.author })
    }

  /** Runs the writer task, answering each `approve` call with a note beside the answer. */
  private suspend fun runApprovalBesideNote(
    model: LiveNodeModel,
    sessionService: InMemorySessionService,
  ): List<Event> {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))
    return runLiveWorkflow(
      writerCaptureWorkflow(approvingTask(model)),
      queue,
      resumable = true,
      sessionService = sessionService,
    ) { event ->
      for (call in event.functionCalls().filter { it.name == "approve" }) {
        val answer =
          FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
        // Role-less, as a live caller sends a tool answer.
        queue.sendContent(
          Content(parts = listOf(Part(functionResponse = answer), Part(text = "note")))
        )
      }
    }
  }

  private suspend fun storedTexts(sessionService: InMemorySessionService): List<String> =
    sessionService.getSession(SessionKey("app", "user", "live"))?.events.orEmpty().mapNotNull {
      it.contentText()
    }

  @Test
  fun taskNode_overrunningItsTimeoutLive_failsNamingTheAgentAndClosesItsConnection() = runTest {
    // Arrange: the model never answers; under virtual time the timeout fires once the node waits.
    val log = mutableListOf<String>()
    val model = LiveNodeModel("writer", listOf(emptyList()), log)
    val writer =
      LlmAgent(
        name = "writer",
        model = model,
        mode = AgentMode.TASK,
        nodeConfig = NodeConfig(timeout = 200.milliseconds),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act
    val error =
      assertFailsWith<NodeTimeoutException> {
        runLiveWorkflow(writerCaptureWorkflow(writer), queue)
      }

    // Assert
    assertEquals("writer", error.nodeName)
    assertEquals(listOf("writer connect", "writer close"), log)
  }

  @Test
  fun agentRootingALiveRun_ignoresItsNodeConfigTimeout() = runTest {
    // Arrange: a live run's root agent runs as an agent, not as a node.
    val log = mutableListOf<String>()
    val model = LiveNodeModel("writer", listOf(emptyList()), log)
    val writer =
      LlmAgent(name = "writer", model = model, nodeConfig = NodeConfig(timeout = 50.milliseconds))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = writer))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("write"))

    // Act: the caller hangs up long after the node timeout would have fired.
    val events = coroutineScope {
      launch {
        delay(1.seconds)
        queue.close()
      }
      runner.runLive("user", "live", queue).toList()
    }

    // Assert: the connection stayed open until the caller hung up.
    assertEquals(emptyList(), events.mapNotNull { it.errorCode })
    assertEquals(listOf("writer connect", "writer close"), log)
    assertEquals(1000, testScheduler.currentTime)
  }

  @Test
  fun taskNode_startedByRunNodeTimingOutLiveWithARetryConfig_reconnectsAndHandsItsOutputOn() =
    runBlocking {
      // Arrange: the first connection never answers; the retry connection finishes the task.
      val log = mutableListOf<String>()
      val model =
        LiveNodeModel("writer", listOf(emptyList(), listOf(finishTask("result" to "memo"))), log)
      val writer =
        LlmAgent(
          name = "writer",
          model = model,
          mode = AgentMode.TASK,
          nodeConfig = NodeConfig(retryConfig = RETRY_ONCE, timeout = 2.seconds),
        )
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("write"))

      // Act
      val events = runLiveWorkflow(writerCaptureWorkflow(started(writer)), queue)

      // Assert: the retry connection gets the request again, and the output reaches capture.
      assertEquals(listOf("writer connect", "writer close", "writer connect", "writer close"), log)
      assertContains(model.connections[1].receivedTexts(), "write")
      assertContains(
        events.mapNotNull { it.output },
        mapOf("received" to mapOf("result" to "memo")),
      )
    }

  @Test
  fun chatNode_failingToConnectLiveWithARetryConfig_connectsAgainAndTalks() = runBlocking {
    // Arrange: the first connect fails; the retry's connection greets the caller.
    val model =
      FailsFirstConnect(LiveNodeModel("planner", listOf(listOf(modelMessage("Hi, planner here.")))))
    val planner =
      LlmAgent(
        name = "planner",
        model = model,
        mode = AgentMode.CHAT,
        nodeConfig = NodeConfig(retryConfig = RETRY_ONCE),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("plan a trip"))

    // Act
    val events =
      runLiveWorkflow(Workflow("wf", listOf(Edge(Start, planner))), queue) { event ->
        if (event.contentText() == "Hi, planner here.") queue.close()
      }

    // Assert
    assertEquals(2, model.connects)
    assertEquals(listOf("IllegalStateException"), events.mapNotNull { it.errorCode })
    assertContains(events.replies(), "Hi, planner here.")
  }

  @Test
  fun singleTurnNode_inALiveRunWithARetryConfig_retriesItsFailedModelCall() = runBlocking {
    // Arrange: in the live run the single-turn node runs turn-based, and its first call fails.
    var calls = 0
    val model =
      DummyModel("summarizer") {
        calls++
        if (calls == 1) flow { throw IllegalStateException("unavailable") }
        else flowOf(LlmResponse(content = modelMessage("summary")))
      }
    val summarizer =
      LlmAgent(
        name = "summarizer",
        model = model,
        mode = AgentMode.SINGLE_TURN,
        nodeConfig = NodeConfig(retryConfig = RETRY_ONCE),
      )

    // Act
    val events = runLiveWorkflow(writerCaptureWorkflow(summarizer), LiveRequestQueue())

    // Assert
    assertEquals(2, calls)
    assertContains(events.mapNotNull { it.output }, mapOf("received" to "summary"))
  }

  @Test
  fun singleTurnNode_inALiveRun_seesItsInputAsTheUserContent() = runBlocking {
    // Arrange: the live run starts with no user message, so only the node input can be the content.
    val seen = mutableListOf<String?>()
    val summarizer =
      LlmAgent(
        name = "summarizer",
        model = DummyModel("summarizer") { flowOf(LlmResponse(content = modelMessage("summary"))) },
        mode = AgentMode.SINGLE_TURN,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { context, request ->
              seen += context.userContent?.parts?.mapNotNull { it.text }?.joinToString()
              CallbackChoice.Continue(request)
            }
          ),
      )
    val prep = Emitter("prep", "the notes")
    val workflow =
      Workflow(
        "wf",
        listOf(Edge(Start, prep), Edge(prep, summarizer), Edge(summarizer, CaptureInput("capture"))),
      )

    // Act
    val events = runLiveWorkflow(workflow, LiveRequestQueue())

    // Assert
    assertContains(events.mapNotNull { it.output }, mapOf("received" to "summary"))
    assertEquals(listOf<String?>("the notes"), seen)
  }

  @Test
  fun chatNode_ordinaryToolRunsInTheBackground_soTheModelIsHeardWhileItRuns() = runBlocking {
    // Arrange: the model speaks while its ordinary call still runs; the call waits for that speech.
    val release = CompletableDeferred<Unit>()
    val call = modelMessage(Part(functionCall = FunctionCall("ordinary", emptyMap(), id = "o1")))
    val planner =
      chatPlanner(
        LiveNodeModel("planner", listOf(listOf(partOfTurn(call), modelMessage("Still checking.")))),
        DummyTool("ordinary", declares = true) { _, _ ->
          release.await()
          "sync"
        },
      )

    // Act
    val stored =
      withTimeout(3.seconds) {
        runStoredChat(planner, "check") { event, queue ->
          if (event.contentText() == "Still checking.") release.complete(Unit)
          if (event.functionResponses().any { it.id == "o1" }) queue.close()
        }
      }

    // Assert: the speech came before the answer, which arrived out of its turn.
    val answer = stored.single { e -> e.functionResponses().any { it.id == "o1" } }
    assertEquals(true, answer.customMetadata?.get(OUT_OF_TURN_ANSWER_KEY))
    assertTrue(
      stored.indexOfFirst { it.contentText() == "Still checking." } < stored.indexOf(answer)
    )
    assertEquals(listOf("call ordinary", "answer ordinary"), stored.functionSteps("planner"))
  }

  @Test
  fun chatNode_heldAnswersBesideALongRunningCall_reachTheModelOnceOnlyTheCallerIsLeft() =
    runBlocking {
      // Arrange: beside a task, lookup and notify answer while approve waits on the caller; the
      // model sent lookup in an earlier message of its turn.
      val silent = Content(role = null, parts = emptyList())
      val turn =
        listOf(
          partOfTurn(modelFunctionCall("lookup", emptyMap())),
          delegatingTurn("approve", "notify"),
          silent,
          silent,
          silent,
        )
      val lookupSent = CompletableDeferred<Unit>()
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(turn, listOf(modelMessage("Booked."))),
          beforeSend = { sent ->
            if (sent.parts.any { it.functionResponse?.name == "lookup" }) lookupSent.complete(Unit)
          },
        )
      val lookupDone = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          chatModel.connections[0].reads.first { it >= 3 }
          "found".also { lookupDone.complete(Unit) }
        }
      val notify =
        nonBlockingTool("notify") {
          lookupDone.await()
          // Gives lookup's answer time to reach the model, as it would if it were not held.
          withTimeoutOrNull(200.milliseconds) { lookupSent.await() }
          "sent"
        }
      val tools = listOf(approveTool(), lookup, notify)
      val planner = planner(chatModel, booker(bookingTask()), tools = tools)

      // Act: the caller answers approve as soon as it sees the call.
      var answersWhenAsked: List<String>? = null
      val events =
        runLiveChat(planner) { queue, e ->
          e.functionCalls()
            .firstOrNull { it.name == "approve" }
            ?.let { call ->
              answersWhenAsked = chatModel.connections[0].receivedResponses().map { it.name }
              queue.sendAnswer(call.id, "approve")
            }
        }

      // Assert: both answers waited until only approve was left, then reached the same connection.
      assertEquals(emptyList(), answersWhenAsked)
      assertEquals(
        listOf("approve", "lookup", "notify"),
        chatModel.connections[0].receivedResponses().map { it.name },
      )
      assertEquals(
        listOf("call lookup", "answer lookup", "call approve", "call notify", "call booker"),
        events.functionSteps("planner").take(5),
      )
    }

  @Test
  fun chatNode_splitTurnAnswerLeavingOnlyTheCaller_isStoredBeforeTheDelegation() = runBlocking {
    // Arrange: lookup, called in an earlier message, answers last beside approve and a task.
    val silent = Content(role = null, parts = emptyList())
    val turn =
      listOf(partOfTurn(modelFunctionCall("lookup", emptyMap())), delegatingTurn("approve"))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(turn + listOf(silent, silent), listOf(modelMessage("Booked."))),
      )
    val lookup =
      nonBlockingTool("lookup") {
        chatModel.connections[0].reads.first { it >= 3 }
        "found"
      }
    val planner = planner(chatModel, booker(bookingTask()), tools = listOf(approveTool(), lookup))

    // Act: the caller answers approve once it sees the call.
    val events =
      runLiveChat(planner) { queue, e ->
        e.functionCalls()
          .firstOrNull { it.name == "approve" }
          ?.let { queue.sendAnswer(it.id, "approve") }
      }

    // Assert
    assertEquals(
      listOf("call lookup", "answer lookup", "call approve", "call booker"),
      events.functionSteps("planner"),
    )
  }

  @Test
  fun chatNode_splitTurnSecondDelegationBesideACall_storesTheCallsAnswerAfterIt() = runBlocking {
    // Arrange: the turn's second message calls lookup beside a second delegation.
    val first =
      modelMessage(
        Part(functionCall = FunctionCall("cache", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
      )
    val second =
      modelMessage(
        Part(functionCall = FunctionCall("lookup", emptyMap())),
        Part(functionCall = FunctionCall("booker", mapOf("request" to "rebook"))),
      )
    val scripts = listOf(listOf(partOfTurn(first), second), listOf(modelMessage("Booked.")))
    val chatModel = LiveNodeModel("planner", scripts)
    val task = listOf(finishTask("result" to "booked"))
    val cache =
      nonBlockingTool("cache") {
        chatModel.connections[0].reads.first { it >= 3 }
        "warm"
      }
    val tools = listOf(cache, nonBlockingTool("lookup") { "found" })
    val planner =
      planner(chatModel, booker(LiveNodeModel("booker", listOf(task, task))), tools = tools)

    // Act
    val events = runLiveChat(planner)

    // Assert: lookup's answer follows the message that called it.
    val steps = events.functionSteps("planner")
    assertEquals(listOf("call cache", "call booker", "call lookup", "call booker"), steps.take(4))
    assertEquals(listOf("answer cache", "answer lookup"), steps.drop(4).sorted())
  }

  @Test
  fun chatNode_splitTurnStreamBesideATask_reachesTheModelWhileTheStepHoldsAnswers() = runBlocking {
    // Arrange: lookup, sent in an earlier message, runs until ticker, called beside the task,
    // streams a value.
    val tickSent = CompletableDeferred<Unit>()
    val turn = listOf(partOfTurn(modelFunctionCall("lookup", emptyMap())), delegatingTurn("ticker"))
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(turn, listOf(modelMessage("Booked."))),
        beforeSend = { sent ->
          if (sent.parts.any { it.functionResponse?.response == mapOf("tick" to 1) }) {
            tickSent.complete(Unit)
          }
        },
      )
    val ticker =
      DummyTool("ticker") { _, _ ->
        flow {
          emit(mapOf("tick" to 1))
          awaitCancellation()
        }
      }
    val lookup =
      DummyTool("lookup") { _, _ ->
        withTimeoutOrNull(1.seconds) { tickSent.await() }
        "found"
      }
    val planner = planner(chatModel, booker(bookingTask()), tools = listOf(ticker, lookup))

    // Act
    val events = runLiveChat(planner)

    // Assert: ticker's pending answer, then its value, reached the model mid-step; lookup's did
    // not.
    assertTrue("answer lookup" in events.functionSteps("planner"))
    assertEquals(
      listOf("ticker" to false, "ticker" to true),
      chatModel.connections[0].receivedResponses().map {
        it.name to (it.response == mapOf("tick" to 1))
      },
    )
  }

  @Test
  fun chatNode_splitTurnHeldAnswerBeforeTheTurnsLastMessage_keepsTheTurnOpen() = runBlocking {
    for (nonBlocking in listOf(false, true)) {
      // Arrange: fast answers before the turn's second message calls extra and a second task.
      val first =
        modelMessage(
          Part(functionCall = FunctionCall("fast", emptyMap())),
          Part(functionCall = FunctionCall("slow", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "book"))),
        )
      val second =
        modelMessage(
          Part(functionCall = FunctionCall("extra", emptyMap())),
          Part(functionCall = FunctionCall("booker", mapOf("request" to "rebook"))),
        )
      val fastDone = CompletableDeferred<Unit>()
      val log = mutableListOf<String>()
      val chatModel =
        LiveNodeModel(
          "planner",
          listOf(listOf(partOfTurn(first), second), listOf(modelMessage("Booked."))),
          log,
          beforeResponse = { turn ->
            if (turn === second) {
              fastDone.await()
              // Gives fast's answer time to reach the step first.
              delay(100.milliseconds)
            }
          },
        )
      fun tool(name: String, onRun: suspend () -> Any): BaseTool =
        if (nonBlocking) nonBlockingTool(name, onRun = onRun)
        else DummyTool(name, declares = true) { _, _ -> onRun() }
      val fast = tool("fast") { "quick".also { fastDone.complete(Unit) } }
      val slow =
        tool("slow") {
          // Runs until the turn's second message is in.
          withTimeoutOrNull(1.seconds) { chatModel.connections[0].reads.first { it >= 3 } }
          "done"
        }
      val task = listOf(finishTask("result" to "booked"))
      val taskModel = LiveNodeModel("booker", listOf(task, task), log)
      val tools = listOf(fast, slow, tool("extra") { "ok" })
      val planner = planner(chatModel, booker(taskModel), tools = tools)

      // Act
      val events = runLiveChat(planner)

      // Assert: the second message joined the step, so extra ran and both tasks did too.
      val message = "nonBlocking=$nonBlocking"
      val answers = events.functionSteps("planner").filter { it.startsWith("answer") }.sorted()
      assertEquals(listOf("answer extra", "answer fast", "answer slow"), answers, message)
      assertEquals(2, log.count { it == "booker connect" }, message)
    }
  }

  @Test
  fun chatNode_splitTurnAnswerBeforeItsDelegation_isHeardOnlyWithTheStepsOtherAnswers() =
    runBlocking {
      for (nonBlocking in listOf(false, true)) {
        // Arrange: lookup answers at once, before the turn's later messages call notify and a task.
        val turn =
          listOf(
            partOfTurn(modelFunctionCall("lookup", emptyMap())),
            partOfTurn(modelFunctionCall("notify", emptyMap())),
            modelFunctionCall("booker", mapOf("request" to "book")),
          )
        val lookupDone = CompletableDeferred<Unit>()
        val chatModel =
          LiveNodeModel(
            "planner",
            listOf(turn, listOf(modelMessage("Booked."))),
            beforeResponse = { content ->
              if (content === turn[1]) {
                lookupDone.await()
                // Gives lookup's answer time to reach the model if nothing holds it.
                delay(100.milliseconds)
              }
            },
          )
        fun tool(name: String, onRun: suspend () -> Any): BaseTool =
          if (nonBlocking) nonBlockingTool(name, onRun = onRun)
          else DummyTool(name, declares = true) { _, _ -> onRun() }
        val lookup = tool("lookup") { "found".also { lookupDone.complete(Unit) } }
        val notify = tool("notify") { "sent" }
        val planner = planner(chatModel, booker(bookingTask()), tools = listOf(lookup, notify))

        // Act
        val events = runLiveChat(planner)

        // Assert: neither answer reached the model before the task.
        val message = "nonBlocking=$nonBlocking"
        assertEquals(1, events.functionSteps("planner").count { it == "call booker" }, message)
        assertEquals(emptyList(), chatModel.connections[0].receivedResponses(), message)
        assertEquals(
          listOf("lookup", "notify", "booker"),
          chatModel.connections[1].receivedResponses().map { it.name },
          message,
        )
      }
    }

  @Test
  fun chatNode_toolCallWhoseTurnWaitsForItsAnswer_isAnsweredWithinASecond() = runBlocking {
    // Arrange: a model that ends its turn only once it hears lookup's answer.
    val booked = modelMessage("Booked.")
    val answered = CompletableDeferred<Unit>()
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(listOf(partOfTurn(modelFunctionCall("lookup", emptyMap())), booked)),
        beforeSend = { sent ->
          if (sent.parts.any { it.functionResponse?.name == "lookup" }) answered.complete(Unit)
        },
        beforeResponse = { if (it === booked) answered.await() },
      )
    val lookup = DummyTool("lookup") { _, _ -> "found" }
    val planner = planner(chatModel, booker(bookingTask()), tools = listOf(lookup))

    // Act
    val events = runLiveChat(planner)

    // Assert
    assertEquals(listOf("lookup"), chatModel.connections[0].receivedResponses().map { it.name })
    assertEquals(listOf("call lookup", "answer lookup"), events.functionSteps("planner"))
  }

  @Test
  fun chatNode_splitTurnStreamsPendingAnswerBeforeARecall_endsTheTurn() = runBlocking {
    // Arrange: ticker's pending answer reaches the model mid-step; the model then calls the task
    // again, which a turn it ended must not absorb.
    val log = mutableListOf<String>()
    val turn =
      listOf(
        partOfTurn(modelFunctionCall("lookup", emptyMap())),
        delegatingTurn("ticker"),
        modelFunctionCall("booker", mapOf("request" to "react")),
      )
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(turn, listOf(modelMessage("Booked."))),
        log,
        completesTurns = false,
      )
    val ticker =
      nonBlockingTool("ticker") {
        flow {
          emit(mapOf("tick" to 1))
          awaitCancellation()
        }
      }
    val lookup =
      nonBlockingTool("lookup") {
        withTimeoutOrNull(500.milliseconds) { chatModel.connections[0].reads.first { it >= 4 } }
        "found"
      }
    val task = listOf(finishTask("result" to "booked"))
    val taskModel = LiveNodeModel("booker", listOf(task, task), log)
    val planner = planner(chatModel, booker(taskModel), tools = listOf(ticker, lookup))

    // Act
    val events = runLiveChat(planner)

    // Assert
    assertEquals(1, log.count { it == "booker connect" })
    assertEquals(1, events.functionSteps("planner").count { it == "call booker" })
  }

  @Test
  fun chatNode_heldSplitStepThenATaskWithABackgroundTool_answersTheTasksToolAlone() = runBlocking {
    // Arrange: lookup's answer is held when the step ends; the task then calls reserve.
    val turn =
      listOf(
        partOfTurn(modelFunctionCall("lookup", emptyMap())),
        modelFunctionCall("booker", mapOf("request" to "book")),
      )
    val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))))
    val lookup =
      DummyTool("lookup") { _, _ ->
        chatModel.connections[0].reads.first { it >= 3 }
        "found"
      }
    val taskModel =
      LiveNodeModel(
        "booker",
        listOf(listOf(modelFunctionCall("reserve", emptyMap()), finishTask("result" to "booked"))),
      )
    val task =
      LlmAgent(
        name = "booker",
        model = taskModel,
        description = "Books trips.",
        tools = listOf(DummyTool("reserve") { _, _ -> "reserved" }),
        mode = AgentMode.TASK,
      )
    val planner = planner(chatModel, task, tools = listOf(lookup))

    // Act
    val events = runLiveChat(planner)

    // Assert: the task heard its own answer only, and the next round heard lookup's once.
    assertEquals(
      listOf("reserve"),
      taskModel.connections.single().receivedResponses().map { it.name },
    )
    assertEquals(
      listOf("lookup", "booker"),
      chatModel.connections[1].receivedResponses().map { it.name },
    )
    assertTrue(events.any { it.contentText() == "Booked." })
  }

  @Test
  fun chatNode_turnOpenPastItsHoldLimit_endsTheTurnWithTheAnswerItHeard() = runBlocking {
    // Arrange: past the hold's limit, the model hears lookup's answer and calls the task again.
    val recall = modelFunctionCall("booker", mapOf("request" to "again"))
    val lookupHeard = CompletableDeferred<Unit>()
    val chatModel =
      LiveNodeModel(
        "planner",
        listOf(
          listOf(partOfTurn(delegatingTurn("lookup", "notify")), recall),
          listOf(modelMessage("Booked.")),
        ),
        completesTurns = false,
        beforeSend = { sent ->
          if (sent.parts.any { it.functionResponse?.name == "lookup" }) lookupHeard.complete(Unit)
        },
        beforeResponse = { if (it === recall) lookupHeard.await() },
      )
    val task = listOf(finishTask("result" to "booked"))
    val taskModel = LiveNodeModel("booker", listOf(task, task))
    val lookup = DummyTool("lookup") { _, _ -> "found" }
    val notify =
      DummyTool("notify") { _, _ ->
        chatModel.connections[0].reads.first { it >= 3 }
        "sent"
      }
    val planner = planner(chatModel, booker(taskModel), tools = listOf(lookup, notify))

    // Act
    val events = runLiveChat(planner)

    // Assert: the answer reached the model, so the re-call is not a second task in the same step.
    assertEquals(listOf("lookup"), chatModel.connections[0].receivedResponses().map { it.name })
    assertEquals(1, events.functionSteps("planner").count { it == "call booker" })
  }

  @Test
  fun chatNode_splitTurnModelCallingAgainOnAPartialAnswer_hearsNoAnswerUntilTheStepEnds() {
    runBlocking {
      for (nonBlocking in listOf(false, true)) {
        // Arrange: as a native-audio model, the planner sends each call as its own message and
        // calls lookup again if it hears lookup's answer while notify still runs.
        val turn =
          listOf(
            partOfTurn(modelFunctionCall("lookup", emptyMap())),
            partOfTurn(modelFunctionCall("notify", emptyMap())),
            modelFunctionCall("booker", mapOf("request" to "book")),
            modelFunctionCall("lookup", emptyMap()),
          )
        val log = mutableListOf<String>()
        val chatModel = LiveNodeModel("planner", listOf(turn, listOf(modelMessage("Booked."))), log)
        val lookupDone = CompletableDeferred<Unit>()
        var notifyAnswered = false
        fun tool(name: String, onRun: suspend () -> Any): BaseTool =
          if (nonBlocking) nonBlockingTool(name, onRun = onRun)
          else DummyTool(name, declares = true) { _, _ -> onRun() }
        val lookup =
          tool("lookup") {
            chatModel.connections[0].reads.first { it >= 4 }
            "found".also { lookupDone.complete(Unit) }
          }
        val notify =
          tool("notify") {
            lookupDone.await()
            // Gives a re-call time to end the step first, as it would if lookup's answer went out.
            withTimeoutOrNull(200.milliseconds) { chatModel.connections[0].closing.await() }
            "sent".also { notifyAnswered = true }
          }
        val planner = planner(chatModel, booker(bookingTask(log)), tools = listOf(lookup, notify))

        // Act
        val events = runLiveChat(planner)

        // Assert: neither answer reached the model mid-step; both reached the next connection.
        val message = "nonBlocking=$nonBlocking"
        assertEquals(true, notifyAnswered, message)
        assertEquals(emptyList(), chatModel.connections[0].receivedResponses(), message)
        assertEquals(1, log.count { it == "booker connect" }, message)
        assertEquals(
          listOf("call lookup", "call notify", "answer lookup", "answer notify", "call booker"),
          events.functionSteps("planner"),
          message,
        )
        assertEquals(
          listOf("lookup", "notify", "booker"),
          chatModel.connections[1].receivedResponses().map { it.name },
          message,
        )
      }
    }
  }
}

private fun writerCaptureWorkflow(first: Node) =
  Workflow("wf", listOf(Edge(Start, first), Edge(first, CaptureInput("capture"))))

private fun answersApprove(content: Content) =
  content.parts.any { it.functionResponse?.name == "approve" }

private fun failApproveSendModel() =
  LiveNodeModel(
    "writer",
    scripts =
      listOf(
        listOf(modelFunctionCall("approve", mapOf("item" to "memo"))),
        listOf(finishTask("result" to "approved")),
      ),
    failSend = ::answersApprove,
  )

private fun resumableRunner(workflow: Workflow) =
  InMemoryRunner(
    app = App(appName = "app", rootNode = workflow, resumabilityConfig = ResumabilityConfig(true))
  )

private fun askNode() =
  node<Any?, Any?>("ask", rerunOnResume = true) { context, input ->
    val ok = context.resumeInputs["ask_1"] ?: requestInput(interruptId = "ask_1", message = "Ok?")
    mapOf("task" to input, "ok" to ok)
  }

private fun requestInputAnswer(interruptId: String, value: Any?) =
  userFunctionResponse(RequestInput.FUNCTION_CALL_NAME, interruptId, mapOf("result" to value))

private fun approvingModel(result: String = "approved", middle: Content? = null) =
  LiveNodeModel(
    "writer",
    listOf(
      listOfNotNull(
        modelFunctionCall("approve", mapOf("item" to "memo")),
        middle,
        finishTask("result" to result),
      )
    ),
  )

/**
 * Runs `Start -> first -> capture` live, resumable if [resumable], where [wrap] makes `first` from
 * a `writer` task. The task calls the long-running `approve` tool, which the caller answers on the
 * queue, then finishes. Returns the task's model and the events.
 */
private suspend fun runTaskWithALongRunningCallAnsweredLive(
  wrap: (LlmAgent) -> Node,
  resumable: Boolean,
): Pair<LiveNodeModel, List<Event>> {
  val model = approvingModel()
  val first = wrap(approvingTask(model))
  val queue = LiveRequestQueue()
  queue.sendContent(userMessage("write"))
  val events =
    runLiveWorkflow(
      Workflow("wf", listOf(Edge(Start, first), Edge(first, CaptureInput("capture")))),
      queue,
      resumable = resumable,
    ) { event ->
      answerApprovals(event, queue)
    }
  return model to events
}

/**
 * A `writer` task on [model] whose long-running `approve` tool returns [firstResult], or runs
 * [onApprove]; `Unit` leaves the answer to the caller.
 */
private fun approvingTask(
  model: LiveNodeModel,
  firstResult: Any = Unit,
  onApprove: () -> Any = { firstResult },
) =
  LlmAgent(
    name = "writer",
    model = model,
    tools =
      listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> onApprove() })),
    mode = AgentMode.TASK,
  )

/** Answers on [queue], as a live caller does, each `approve` call in [event] that [which] picks. */
private fun answerApprovals(
  event: Event,
  queue: LiveRequestQueue,
  which: (FunctionCall) -> Boolean = { true },
) {
  for (call in event.functionCalls().filter { it.name == "approve" && which(it) }) {
    val answer = FunctionResponse(id = call.id, name = "approve", response = mapOf("ok" to true))
    queue.sendContent(Content(role = Role.USER, parts = listOf(Part(functionResponse = answer))))
  }
}
