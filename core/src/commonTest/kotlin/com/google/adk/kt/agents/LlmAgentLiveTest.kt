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
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LlmCapabilities
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.processors.OUT_OF_TURN_ANSWER_KEY
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.audioFrame
import com.google.adk.kt.testing.goAway
import com.google.adk.kt.testing.inputTranscription
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.storedBytes
import com.google.adk.kt.testing.storedEvents
import com.google.adk.kt.testing.turnCompleteStep
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.testing.wholeText
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Covers the live turn loop: sends reach the connection, responses become events, close ends it.
 *
 * Unlike the runner tests, these tests use a real `LlmAgent` because its live flow is what stores
 * the caller's turns; a custom agent would store nothing and pass without exercising that path.
 */
class LlmAgentLiveTest {

  /** One turn answering with [texts], each a whole response. */
  private fun replyingWith(vararg texts: String): List<DummyLiveStep> =
    texts.map { wholeText(it) } + turnCompleteStep()

  /** Runs live until [turns] turns have completed, then hangs up as a caller would. */
  private suspend fun runUntilTurnsComplete(
    runner: InMemoryRunner,
    queue: LiveRequestQueue,
    runConfig: RunConfig? = null,
    turns: Int = 1,
  ): List<Event> {
    var completed = 0
    return runner
      .runLive("u", "s", queue, runConfig)
      .onEach { if (it.turnComplete && ++completed == turns) queue.close() }
      .toList()
  }

  private fun clientContents(model: DummyLiveModel) =
    model.connections.single().sent.filterIsInstance<ContentInput>()

  /** Waits for the caller's turn, so the model cannot reply before it is sent. */
  private fun awaitContent() = AwaitSent("the caller's turn") { it is ContentInput }

  /** A part answering the model's `lookup` call. */
  private fun lookupAnswer() = Part(functionResponse = FunctionResponse(name = "lookup", id = "c1"))

  private fun textOf(events: List<Event>) = events.mapNotNull { e ->
    e.content?.parts?.mapNotNull { it.text }?.joinToString()
  }

  private fun runnerFor(model: DummyLiveModel) =
    InMemoryRunner(agent = LlmAgent(name = "replier", model = model))

  /** One spoken chunk followed by the turn boundary, which is what triggers a recording flush. */
  private suspend fun runOneSpokenTurn(runConfig: RunConfig? = null): List<Event> {
    val script = listOf(audioFrame(), turnCompleteStep())
    return runUntilTurnsComplete(runnerFor(DummyLiveModel(script)), LiveRequestQueue(), runConfig)
  }

  /**
   * A tool whose [behavior], [isStreaming], declared behavior, [responseScheduling] and result each
   * test chooses.
   */
  @OptIn(FrameworkInternalApi::class)
  private class DeclaredTool(
    name: String,
    override val behavior: Behavior? = null,
    override val isStreaming: Boolean = false,
    private val declared: Behavior? = null,
    override val responseScheduling: FunctionResponseScheduling? = null,
    private val onRun: suspend (ToolContext) -> Any = { "done" },
  ) : BaseTool(name, "A tool.") {
    override fun declaration(): FunctionDeclaration =
      FunctionDeclaration(name, description, behavior = declared)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = onRun(context)
  }

  /** A hand-written tool that streams two ticks and declares itself non-blocking. */
  private class TickerTool : BaseTool("ticker", "Streams two ticks.") {
    override fun declaration(): FunctionDeclaration =
      FunctionDeclaration(name, description, behavior = Behavior.NON_BLOCKING)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
      flowOf("tick 1", "tick 2")
  }

  /** The answer a live run gives a streaming call at once. */
  private val pendingAnswer =
    mapOf("status" to "The function is running asynchronously and the results are pending.")

  /** Whether a message sent to the model answers [callId] with [response]. */
  private fun answers(callId: String, response: Map<String, Any?>): (Any) -> Boolean = { message ->
    message is ContentInput &&
      message.content.parts.any { part ->
        part.functionResponse.let { it != null && it.id == callId && it.response == response }
      }
  }

  /** A tool the model can call that always throws, as one whose backend is down does. */
  private fun failingTool(name: String = "check_calendar") =
    DummyTool(name = name, declares = true) { _, _ ->
      throw RuntimeException("calendar unavailable")
    }

  /** The answer the model gets for a live call to [toolName] that threw. */
  private fun internalError(toolName: String) =
    mapOf("error" to "Invoking `$toolName()` failed with an internal error.")

  /**
   * A live turn on session `live-1` that calls `check_calendar` as `c1`, waits until [answered]
   * accepts what the run sends back, then completes.
   */
  private fun callingTheCalendar(
    answered: (Any) -> Boolean = answers("c1", internalError("check_calendar"))
  ): List<DummyLiveStep> =
    listOf(
      Respond(
        modelFunctionCallResponse("check_calendar", id = "c1").copy(liveSessionId = "live-1")
      ),
      AwaitSent("the answer to c1", answered),
      turnCompleteStep(),
    )

  /** Runs [agent] live with [runConfig] until its first turn completes and returns its runner. */
  private suspend fun runOneTurn(agent: LlmAgent, runConfig: RunConfig? = null): InMemoryRunner {
    val runner = InMemoryRunner(agent = agent)
    val unused = runUntilTurnsComplete(runner, LiveRequestQueue(), runConfig)
    return runner
  }

  /** Runs two calls from one response, the first to [failing], in [mode]; both get answers. */
  private suspend fun assertBothCallsAnswered(mode: ToolExecutionMode, failing: BaseTool) {
    // Each call may answer on its own message, in either order.
    val answered = mutableSetOf<String>()
    val bothAnswered: (Any) -> Boolean = { message ->
      if (answers("c1", internalError("check_calendar"))(message)) answered += "c1"
      if (answers("c2", mapOf("result" to "3 slots"))(message)) answered += "c2"
      answered.size == 2
    }
    val script =
      listOf(
        Respond(
          modelParallelFunctionCallsResponse(
            FunctionCall("check_calendar", id = "c1"),
            FunctionCall("list_slots", id = "c2"),
          )
        ),
        AwaitSent("both answers", bothAnswered),
        turnCompleteStep(),
      )
    val model = DummyLiveModel(script)
    val slots = DummyTool(name = "list_slots", declares = true) { _, _ -> "3 slots" }
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(failing, slots))

    val runner = runOneTurn(agent, RunConfig(toolExecutionMode = mode))

    model.connections.single().assertAllWaitsMet()
    assertThat(runner.storedEvents().flatMap { it.functionResponses() }.map { it.id })
      .containsExactly("c1", "c2")
  }

  /** A toolset that counts how often a run lists its [tools]. */
  private class CountingToolset(private val tools: List<BaseTool>) : Toolset {
    var getToolsCalls = 0

    override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> {
      getToolsCalls++
      return tools
    }
  }

  /** The behavior on each function declaration when a live run with [tools] connects. */
  private suspend fun liveDeclaredBehaviors(vararg tools: BaseTool): Map<String, Behavior?> {
    val model = DummyLiveModel(replyingWith("ok"))
    val queue = LiveRequestQueue()
    queue.close()
    val agent = LlmAgent(name = "live_agent", model = model, tools = tools.toList())

    val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

    return behaviorsOf(model.connectRequests.single())
  }

  private fun behaviorsOf(request: LlmRequest): Map<String, Behavior?> =
    request.config.tools
      .orEmpty()
      .flatMap { it.functionDeclarations.orEmpty() }
      .associate { it.name to it.behavior }

  @Test
  fun runLive_inputTranscription_isAuthoredAsTheUser(): Unit = runBlocking {
    // Speech is the user's too; runLive_persistsTheUsersTurnAuthoredAsTheUser covers typed input.
    val model =
      DummyLiveModel(
        listOf(
          Respond(inputTranscription("what is the weather", finished = true)),
          turnCompleteStep(),
        )
      )
    val runner = runnerFor(model)

    val events = runUntilTurnsComplete(runner, LiveRequestQueue())

    val transcribed = events.filter { it.inputTranscription != null }
    assertWithMessage("no transcription reached the caller (${events.size} events)")
      .that(transcribed)
      .isNotEmpty()
    for (event in transcribed) {
      assertWithMessage("a transcript of what the caller said was attributed to the agent")
        .that(event.author)
        .isEqualTo("user")
    }
  }

  @Test
  fun runLive_persistsBothSidesOfTheConversationInOrder(): Unit = runBlocking {
    // Rebuilt history needs the user's side too, or the agent's replies answer nothing.
    val model =
      DummyLiveModel(
        listOf(
          // Wait for the user's turn, so the fake model cannot reply before it is sent.
          AwaitSent("the user's turn") { it is ContentInput },
          wholeText("sunny"),
          turnCompleteStep(),
        )
      )
    val runner = runnerFor(model)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("what is the weather"))

    val unused = runUntilTurnsComplete(runner, queue)

    val transcript = runner.storedEvents().mapNotNull { it.content?.parts?.firstOrNull()?.text }
    assertWithMessage("the session should hold both halves, in the order they happened")
      .that(transcript)
      .isEqualTo(listOf("what is the weather", "sunny"))
    model.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_persistsTheUsersTurnAuthoredAsTheUser(): Unit = runBlocking {
    val runner = runnerFor(DummyLiveModel(replyingWith("sunny")))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))

    val unused = runUntilTurnsComplete(runner, queue)

    val stored = runner.storedEvents().first { it.content?.parts?.firstOrNull()?.text == "hello" }
    assertWithMessage("the caller's own turn was attributed to the agent")
      .that(stored.author)
      .isEqualTo("user")
  }

  @Test
  fun runLive_spokenTurn_persistsNoUserContentEvent(): Unit = runBlocking {
    // saveLiveBlob's audio cache records speech; storing it here too would keep it twice.
    val runner = runnerFor(DummyLiveModel(replyingWith("sunny")))
    val queue = LiveRequestQueue()
    queue.sendRealtime(RealtimeInput.Audio(Blob(mimeType = "audio/pcm", data = ByteArray(4))))

    val unused = runUntilTurnsComplete(runner, queue)

    val stored = runner.storedEvents()
    assertWithMessage(
        "a spoken turn must not also be stored as a user turn (${stored.size} stored)"
      )
      .that(stored.none { it.author == "user" })
      .isTrue()
  }

  @Test
  fun runLive_partialContent_isNotPersisted(): Unit = runBlocking {
    // A partial is superseded by the whole, so storing it would leave a half-sentence in history.
    val runner = runnerFor(DummyLiveModel(replyingWith("sunny")))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("half a th"), partial = true)

    val unused = runUntilTurnsComplete(runner, queue)

    assertWithMessage("a partial turn should not be stored")
      .that(runner.storedEvents().none { it.author == "user" })
      .isTrue()
  }

  @Test
  fun runLive_completeContent_reachesTheConnectionAsAClosedTurn(): Unit = runBlocking {
    // No LlmAgentTurnTest case checks partial=false on the wire.
    val model = DummyLiveModel(replyingWith("sunny"))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("a whole thought"))

    val unused = runUntilTurnsComplete(runnerFor(model), queue)

    assertThat(clientContents(model).map { it.partial }).isEqualTo(listOf(false))
  }

  @Test
  fun runLive_functionResponseBesideText_reachesTheConnectionAsSent(): Unit = runBlocking {
    // Unlike typed text alone, a turn holding a function response keeps its unset role.
    val model = DummyLiveModel(listOf(awaitContent()) + replyingWith("ok"))
    val queue = LiveRequestQueue()
    val mixed = Content(parts = listOf(Part(text = "a note"), lookupAnswer()))
    queue.sendContent(mixed)

    val unused = runUntilTurnsComplete(runnerFor(model), queue)

    assertThat(clientContents(model)).containsExactly(ContentInput(mixed))
  }

  @Test
  fun runLive_functionResponseBesideText_isScreenedByBeforeModelCallbacks(): Unit = runBlocking {
    val screened = mutableListOf<String>()
    val recordText = BeforeModelCallback { _, request ->
      screened += request.contents.flatMap { it.parts }.mapNotNull { it.text }
      CallbackChoice.Continue(request)
    }
    val model = DummyLiveModel(listOf(awaitContent()) + replyingWith("ok"))
    val agent = LlmAgent(name = "replier", model = model, beforeModelCallbacks = listOf(recordText))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage(lookupAnswer(), Part(text = "hello")))

    val unused = runUntilTurnsComplete(InMemoryRunner(agent = agent), queue)

    assertThat(screened).containsExactly("hello")
  }

  @Test
  fun runLive_functionResponseBesideText_storesOnlyItsStateDelta(): Unit = runBlocking {
    // Like a lone tool answer, only the turn's state change is stored.
    val runner = runnerFor(DummyLiveModel(listOf(awaitContent()) + replyingWith("ok")))
    val queue = LiveRequestQueue()
    val mixed = userMessage(Part(text = "a note"), lookupAnswer())
    queue.send(LiveRequest(ContentInput(mixed), stateDelta = mapOf("k" to "v")))

    val unused = runUntilTurnsComplete(runner, queue)

    val stored = runner.storedEvents().single { it.author == "user" }
    assertThat(stored.content).isNull()
    assertThat(stored.actions.stateDelta).containsExactly("k", "v")
  }

  @Test
  fun runLive_textBesideADiscardedAnswer_isSentButOnlyItsStateDeltaStored(): Unit = runBlocking {
    val model = DummyLiveModel(listOf(awaitContent()) + replyingWith("ok"))
    val queue = LiveRequestQueue()
    val mixed = userMessage(Part(text = "a note"), lookupAnswer())
    queue.send(LiveRequest(ContentInput(mixed), stateDelta = mapOf("k" to "v")))
    queue.discardAnswersTo(listOf("c1"))

    val runner = runnerFor(model)
    val unused = runUntilTurnsComplete(runner, queue)

    // The stale answer is gone, and the note stays out of the session as it would beside it.
    assertThat(clientContents(model)).containsExactly(ContentInput(userMessage("a note")))
    val stored = runner.storedEvents().single { it.author == "user" }
    assertThat(stored.content).isNull()
    assertThat(stored.actions.stateDelta).containsExactly("k", "v")
  }

  @Test
  fun runLive_functionResponseBesideText_replaysAcrossFreshRestartWithoutRescreening(): Unit =
    runBlocking {
      var screens = 0
      val countScreens = BeforeModelCallback { _, request ->
        screens++
        CallbackChoice.Continue(request)
      }
      val mixed = Content(parts = listOf(Part(text = "a note"), lookupAnswer()))
      val model =
        DummyLiveModel.perConnection(
          listOf(
            listOf(awaitContent(), Respond(goAway())),
            listOf(awaitContent()) + replyingWith("ok"),
          )
        ) { connection, message ->
          // Hold the first write open until go-away cancels it, after storeRequest has persisted.
          if (connection == 0 && message is ContentInput) awaitCancellation()
        }
      val agent =
        LlmAgent(name = "replier", model = model, beforeModelCallbacks = listOf(countScreens))
      val queue = LiveRequestQueue()
      queue.sendContent(mixed)

      val unused = runUntilTurnsComplete(InMemoryRunner(agent = agent), queue)

      assertThat(screens).isEqualTo(1)
      assertThat(model.connections[1].sent.filterIsInstance<ContentInput>())
        .containsExactly(ContentInput(mixed))
    }

  @Test
  fun runLive_sendsRealtimeInputToTheConnection(): Unit = runBlocking {
    val model = DummyLiveModel(replyingWith("ok"))
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1)))
    )
    queue.sendActivityEnd()

    val unused = runUntilTurnsComplete(runnerFor(model), queue)

    val sentRealtime = model.connections.single().sent.filterIsInstance<RealtimeInput>()
    assertThat(sentRealtime.last()).isEqualTo(RealtimeInput.ActivityEnd)
    assertThat(sentRealtime.first()).isInstanceOf(RealtimeInput.Audio::class.java)
  }

  @Test
  fun runLive_readsSeveralTurnsOnOneConnection(): Unit = runBlocking {
    // The loop re-enters after each boundary, so a second turn arrives on the same connection.
    val script =
      listOf(wholeText("first"), turnCompleteStep(), wholeText("second"), turnCompleteStep())
    val model = DummyLiveModel(script)

    val events = runUntilTurnsComplete(runnerFor(model), LiveRequestQueue(), turns = 2)
    val text = textOf(events).joinToString(" ")

    assertWithMessage("both turns should arrive on one connection")
      .that(model.connections.size)
      .isEqualTo(1)
    assertWithMessage("expected turn 1 in ${text.length} characters of text")
      .that(text)
      .contains("first")
    assertWithMessage("expected turn 2 in ${text.length} characters of text")
      .that(text)
      .contains("second")
  }

  @Test
  fun runLive_withSaveLiveBlob_writesTheTurnsAudioToAnArtifact(): Unit = runBlocking {
    val events = runOneSpokenTurn(RunConfig(live = LiveRunConfig(saveLiveBlob = true)))

    val references = events.mapNotNull { it.content?.parts?.singleOrNull()?.fileData?.fileUri }
    assertWithMessage("the turn's audio should be written once (${events.size} events)")
      .that(references.size)
      .isEqualTo(1)
    assertWithMessage("unexpected artifact reference")
      .that(references.single())
      .contains("adk_live_audio_storage_output_audio_")
  }

  @Test
  fun runLive_withoutSaveLiveBlob_deliversTheSpokenAudioEvent(): Unit = runBlocking {
    val events = runOneSpokenTurn()

    assertWithMessage(
        "the model's audio must reach the caller when saveLiveBlob is unset (${events.size} events)"
      )
      .that(events.any { event -> event.content?.parts?.any { it.inlineData != null } == true })
      .isTrue()
  }

  @Test
  fun runLive_withSaveLiveBlob_emitsTheRecordingBeforeTheTurnEndAndLeavesBothIntact(): Unit =
    runBlocking {
      // The turn's audio is saved before its turn boundary goes out.
      val events = runOneSpokenTurn(RunConfig(live = LiveRunConfig(saveLiveBlob = true)))

      val audio = events.indexOfFirst { e ->
        e.content?.parts?.any { it.inlineData != null } == true
      }
      val recording = events.indexOfFirst { e ->
        e.content?.parts?.any { it.fileData != null } == true
      }
      val control = events.indexOfFirst { it.turnComplete }

      assertWithMessage("saveLiveBlob removed the model's audio (${events.size} events)")
        .that(audio)
        .isAtLeast(0)
      assertWithMessage("saveLiveBlob emitted no recording (${events.size} events)")
        .that(recording)
        .isAtLeast(0)
      assertWithMessage(
          "saveLiveBlob consumed the turnComplete that flushed it (${events.size} events)"
        )
        .that(control)
        .isAtLeast(0)
      assertWithMessage("expected audio < recording < control, got $audio, $recording, $control")
        .that(audio < recording && recording < control)
        .isTrue()
    }

  /** The caller's audio chunk and image frame, sent before the model answers. */
  private fun queueWithAudioAndAFrame() =
    LiveRequestQueue().apply {
      sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1)))
      )
      sendRealtime(RealtimeInput.Video(Blob(mimeType = "image/jpeg", data = byteArrayOf(2))))
    }

  /** Waits until the connection has the frame [queueWithAudioAndAFrame] sent, and so its audio. */
  private val frameSent = AwaitSent("the caller's frame") { it is RealtimeInput.Video }

  /** Each recording's author and mime type, in the order they were emitted. */
  private fun List<Event>.recordings() = mapNotNull { event ->
    event.content?.parts?.singleOrNull()?.fileData?.let { event.author to it.mimeType }
  }

  @Test
  fun runLive_withSaveLiveBlob_callerStoppingAtTheTurnEnd_stillGetsTheTurnsRecordings(): Unit =
    runBlocking {
      val runner = runnerFor(DummyLiveModel(listOf(frameSent, audioFrame(), turnCompleteStep())))
      val runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true))

      // The caller stops reading at the turn's end, as a turn-by-turn client does.
      val events =
        runner
          .runLive("u", "s", queueWithAudioAndAFrame(), runConfig)
          .transformWhile {
            emit(it)
            !it.turnComplete
          }
          .toList()

      val turnsRecordings =
        listOf(
          Role.USER to "audio/pcm;rate=16000",
          "replier" to "audio/pcm;rate=24000",
          Role.USER to "application/zip",
        )
      assertThat(events.recordings()).containsExactlyElementsIn(turnsRecordings).inOrder()
      assertThat(runner.storedEvents().recordings())
        .containsExactlyElementsIn(turnsRecordings)
        .inOrder()
    }

  @Test
  fun runLive_withSaveLiveBlob_interruptionEndingTheTurn_savesTheModelsAudioBeforeIt(): Unit =
    runBlocking {
      val script =
        listOf(
          frameSent,
          audioFrame(),
          Respond(LlmResponse(interrupted = true, turnComplete = true)),
          turnCompleteStep(),
        )

      val events =
        runUntilTurnsComplete(
          runnerFor(DummyLiveModel(script)),
          queueWithAudioAndAFrame(),
          RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          turns = 2,
        )

      // The model's audio goes out before the turn's end; the caller's audio and frames wait for
      // the next one, since the caller is mid-sentence.
      val order = events.mapNotNull { event ->
        event.content?.parts?.singleOrNull()?.fileData?.let { event.author }
          ?: "turn end".takeIf { event.turnComplete }
      }
      assertThat(order)
        .containsExactly("replier", "turn end", Role.USER, Role.USER, "turn end")
        .inOrder()
    }

  @Test
  fun runLive_withSaveLiveBlob_callerHangsUpBeforeTheTurnEnds_stillSavesTheFrames(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      queue.sendRealtime(RealtimeInput.Video(Blob(mimeType = "image/jpeg", data = byteArrayOf(2))))
      queue.close()

      val events =
        runnerFor(DummyLiveModel(listOf(frameSent)))
          .runLive("u", "s", queue, RunConfig(live = LiveRunConfig(saveLiveBlob = true)))
          .toList()

      // No turn ended, so only the save at the hang-up keeps the frame.
      assertThat(events.recordings()).containsExactly(Role.USER to "application/zip")
    }

  @Test
  fun runLive_withSaveLiveBlob_interruption_keepsTheFramesForTheTurnsEnd(): Unit = runBlocking {
    val script =
      listOf(frameSent, audioFrame(), Respond(LlmResponse(interrupted = true)), turnCompleteStep())

    val events =
      runUntilTurnsComplete(
        runnerFor(DummyLiveModel(script)),
        queueWithAudioAndAFrame(),
        RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
      )

    // The caller is mid-sentence at a barge-in, so its audio and frames wait for the turn's end.
    val frames = events.indexOfFirst {
      it.content?.parts?.singleOrNull()?.fileData?.mimeType == "application/zip"
    }
    val interruptedAt = events.indexOfFirst { it.interrupted }
    assertThat(interruptedAt).isAtLeast(0)
    assertThat(frames).isIn(interruptedAt + 1 until events.indexOfFirst { it.turnComplete })
    // The barge-in's save holds only the model's audio; the turn end's holds the caller's.
    assertThat(events.recordings())
      .containsExactly(
        "replier" to "audio/pcm;rate=24000",
        Role.USER to "audio/pcm;rate=16000",
        Role.USER to "application/zip",
      )
      .inOrder()
  }

  @Test
  fun runLive_withSaveLiveBlob_audioSentWithAnInterruption_isSavedWithTheAudioBeforeIt(): Unit =
    runBlocking {
      fun audio(byte: Byte, interrupted: Boolean = false) =
        Respond(
          LlmResponse(
            content =
              modelMessage(
                Part(inlineData = Blob(mimeType = "audio/pcm", data = byteArrayOf(byte)))
              ),
            interrupted = interrupted,
          )
        )
      // The barge-in carries the model's last chunk; a bare interruption may follow it.
      val script =
        listOf(
          audio(1),
          audio(2, interrupted = true),
          Respond(LlmResponse(interrupted = true)),
          turnCompleteStep(),
        )
      val runner = runnerFor(DummyLiveModel(script))

      val events =
        runUntilTurnsComplete(
          runner,
          LiveRequestQueue(),
          RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        )

      val recording = events.single { it.content?.parts?.singleOrNull()?.fileData != null }
      val saved =
        runner.artifactService?.storedBytes(recording, SessionKey(runner.appName, "u", "s"))
      assertThat(saved?.toList()).containsExactly(1.toByte(), 2.toByte()).inOrder()
      // The interruption still goes out before the save, so the caller can stop playback at once.
      assertThat(events.indexOfFirst { it.interrupted }).isIn(0 until events.indexOf(recording))
    }

  @Test
  fun runLive_passesTheLiveConfigThroughToConnect(): Unit = runBlocking {
    val model = DummyLiveModel(replyingWith("ok"))
    val agent =
      LlmAgent(
        name = "live_agent",
        model = model,
        staticInstruction = Content(parts = listOf(Part(text = "Answer briefly."))),
      )
    val queue = LiveRequestQueue()
    queue.close()

    val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

    // The request the processors built is what reaches connect, not a fresh empty one.
    assertThat(model.connectRequests.single().config.systemInstruction?.parts?.firstOrNull()?.text)
      .isEqualTo("Answer briefly.")
  }

  /**
   * An agent with an output schema and, by default, a tool. Its model takes no response schema
   * beside tools, as Gemini models on the Gemini API do, so a turn-based run would offer
   * `set_model_response`.
   */
  private fun reporter(
    model: DummyLiveModel,
    outputKey: String? = null,
    tools: List<BaseTool> = listOf(DummyTool(name = "lookup", declares = true)),
    subAgents: List<BaseAgent> = emptyList(),
  ) =
    LlmAgent(
      name = "reporter",
      model =
        object : Model by model {
          override val capabilities = LlmCapabilities(outputSchemaAndTools = false)
        },
      tools = tools,
      subAgents = subAgents,
      outputSchema =
        Schema(type = Type.OBJECT, properties = mapOf("answer" to Schema(type = Type.STRING))),
      outputKey = outputKey,
    )

  /** The names of the functions [request] declares. */
  private fun declaredNames(request: LlmRequest): List<String> =
    request.config.tools.orEmpty().flatMap { it.functionDeclarations.orEmpty() }.map { it.name }

  @Test
  fun runLive_outputSchemaWithTools_offersNoSetModelResponse(): Unit = runBlocking {
    val model = DummyLiveModel(replyingWith("ok"))
    val queue = LiveRequestQueue()
    queue.close()

    val unused = InMemoryRunner(agent = reporter(model)).runLive("u", "s", queue).toList()

    val request = model.connectRequests.single()
    assertThat(declaredNames(request)).containsExactly("lookup")
    val instruction = request.config.systemInstruction?.parts.orEmpty().mapNotNull { it.text }
    assertThat(instruction.joinToString()).doesNotContain("set_model_response")
  }

  @Test
  fun runLive_outputSchemaWithSubAgents_offersOnlyTheTransfer(): Unit = runBlocking {
    // A sub-agent is offered through transfer_to_agent, which counts as a tool too.
    val model = DummyLiveModel(replyingWith("ok"))
    val helper = LlmAgent(name = "helper", model = DummyLiveModel(emptyList()))
    val queue = LiveRequestQueue()
    queue.close()
    val agent = reporter(model, tools = emptyList(), subAgents = listOf(helper))

    val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

    assertThat(declaredNames(model.connectRequests.single())).containsExactly("transfer_to_agent")
  }

  @Test
  fun runLive_modelCallsSetModelResponse_savesNoStructuredAnswer(): Unit = runBlocking {
    val script =
      listOf(
        Respond(modelFunctionCallResponse("set_model_response", mapOf("answer" to "42"), "c1")),
        AwaitSent("the answer to c1") { message ->
          message is ContentInput && message.content.parts.any { it.functionResponse?.id == "c1" }
        },
        turnCompleteStep(),
      )
    val model = DummyLiveModel(script)
    val runner = InMemoryRunner(agent = reporter(model, outputKey = "report"))

    val events = runUntilTurnsComplete(runner, LiveRequestQueue())

    // The call is answered like any other, and no final answer is made from it.
    model.connections.single().assertAllWaitsMet()
    val agentParts =
      events.filter { it.author == "reporter" }.flatMap { it.content?.parts.orEmpty() }
    assertThat(agentParts.mapNotNull { it.text }).isEmpty()
    assertThat(events.mapNotNull { it.actions.stateDelta["report"] }).isEmpty()
  }

  @Test
  fun runLive_nonBlockingTool_isDeclaredNonBlocking() {
    runBlocking {
      val tool =
        DeclaredTool("tool", behavior = Behavior.NON_BLOCKING, declared = Behavior.BLOCKING)

      assertThat(liveDeclaredBehaviors(tool)).containsExactly("tool", Behavior.NON_BLOCKING)
    }
  }

  @Test
  fun runLive_blockingTool_isDeclaredBlocking() {
    runBlocking {
      val tool =
        DeclaredTool("tool", behavior = Behavior.BLOCKING, declared = Behavior.NON_BLOCKING)

      assertThat(liveDeclaredBehaviors(tool)).containsExactly("tool", Behavior.BLOCKING)
    }
  }

  @Test
  fun runLive_unmarkedTool_keepsItsDeclarationAsItIs() {
    runBlocking {
      val behaviors =
        liveDeclaredBehaviors(
          DeclaredTool("plain"),
          DeclaredTool("self_declared", declared = Behavior.BLOCKING),
          DeclaredTool("unspecified", declared = Behavior.UNSPECIFIED),
          DeclaredTool(
            "unspecified_behavior",
            behavior = Behavior.UNSPECIFIED,
            declared = Behavior.BLOCKING,
          ),
          DummyTool(name = "inherited", declares = true),
        )

      assertThat(behaviors)
        .isEqualTo(
          mapOf(
            "plain" to null,
            "self_declared" to Behavior.BLOCKING,
            "unspecified" to Behavior.UNSPECIFIED,
            "unspecified_behavior" to Behavior.BLOCKING,
            "inherited" to null,
          )
        )
    }
  }

  @Test
  fun runLive_streamingMarkedTool_isDeclaredNonBlockingEvenWhenBlocking() {
    runBlocking {
      val behaviors =
        liveDeclaredBehaviors(
          DeclaredTool("marked", isStreaming = true),
          DeclaredTool(
            "marked_blocking",
            behavior = Behavior.BLOCKING,
            isStreaming = true,
            declared = Behavior.BLOCKING,
          ),
        )

      assertThat(behaviors)
        .isEqualTo(
          mapOf("marked" to Behavior.NON_BLOCKING, "marked_blocking" to Behavior.NON_BLOCKING)
        )
    }
  }

  @Test
  fun runLive_streamingToolInAToolset_isDeclaredNonBlockingWithoutListingTheToolsetAgain() {
    runBlocking {
      val toolset = CountingToolset(listOf(DeclaredTool("marked", isStreaming = true)))
      val model = DummyLiveModel(emptyList())
      val queue = LiveRequestQueue()
      queue.close()
      val agent = LlmAgent(name = "live_agent", model = model, toolsets = listOf(toolset))

      val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

      assertThat(behaviorsOf(model.connectRequests.single()))
        .containsExactly("marked", Behavior.NON_BLOCKING)
      // Preparing the request lists the toolset once; marking reads the tools it found.
      assertThat(toolset.getToolsCalls).isEqualTo(1)
    }
  }

  @Test
  fun runLive_toolWithResponseScheduling_isDeclaredNonBlockingUnlessItsBehaviorIsSet() {
    runBlocking {
      val silent = FunctionResponseScheduling.SILENT
      val behaviors =
        liveDeclaredBehaviors(
          DeclaredTool("scheduled", responseScheduling = silent),
          DeclaredTool("blocking", behavior = Behavior.BLOCKING, responseScheduling = silent),
          DeclaredTool(
            "unspecified",
            behavior = Behavior.UNSPECIFIED,
            declared = Behavior.BLOCKING,
            responseScheduling = silent,
          ),
        )

      assertThat(behaviors)
        .isEqualTo(
          mapOf(
            "scheduled" to Behavior.NON_BLOCKING,
            "blocking" to Behavior.BLOCKING,
            "unspecified" to Behavior.BLOCKING,
          )
        )
    }
  }

  @Test
  fun runLive_flowToolDeclaringNonBlocking_isDeclaredNonBlockingAndStreamsItsValues() {
    runBlocking {
      val pending =
        mapOf("status" to "The function is running asynchronously and the results are pending.")
      val script =
        listOf(
          Respond(modelFunctionCallResponse("ticker", id = "c1")),
          AwaitSent("the pending answer", answers("c1", pending)),
          AwaitSent("the first tick", answers("c1", mapOf("result" to "tick 1"))),
          AwaitSent("the second tick", answers("c1", mapOf("result" to "tick 2"))),
          Respond(LlmResponse(turnComplete = true)),
        )
      val model = DummyLiveModel(script)
      val queue = LiveRequestQueue()
      val agent = LlmAgent(name = "agent", model = model, tools = listOf(TickerTool()))

      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      model.connections.single().assertAllWaitsMet()
      assertThat(behaviorsOf(model.connectRequests.single()))
        .containsExactly("ticker", Behavior.NON_BLOCKING)
    }
  }

  @Test
  fun runLive_toolThrows_answersTheModelWithAnErrorAndStoresTheCallWithIt(): Unit = runBlocking {
    val model = DummyLiveModel(callingTheCalendar())
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(failingTool()))

    val runner = runOneTurn(agent)

    model.connections.single().assertAllWaitsMet()
    val stored = runner.storedEvents()
    assertThat(stored.flatMap { it.functionCalls() }.map { it.id }).containsExactly("c1")
    val answer = stored.single { it.functionResponses().isNotEmpty() }
    assertThat(answer.functionResponses().map { it.id to it.response })
      .containsExactly("c1" to internalError("check_calendar"))
    assertThat(answer.liveSessionId).isEqualTo("live-1")
    assertThat(stored.mapNotNull { it.errorCode }).isEmpty()
  }

  @Test
  fun runLive_toolCallsTodo_answersTheModelWithAnError(): Unit = runBlocking {
    val model = DummyLiveModel(callingTheCalendar())
    val unfinished = DummyTool(name = "check_calendar", declares = true) { _, _ -> TODO() }
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(unfinished))

    val unused = runOneTurn(agent)

    model.connections.single().assertAllWaitsMet()
  }

  @Test
  fun runLive_toolsOwnTimeoutFires_answersTheModelWithAnError(): Unit = runBlocking {
    val model = DummyLiveModel(callingTheCalendar())
    val slow =
      DummyTool(name = "check_calendar", declares = true) { _, _ ->
        withTimeout(1.milliseconds) { awaitCancellation() }
      }
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(slow))

    val unused = runOneTurn(agent)

    model.connections.single().assertAllWaitsMet()
  }

  @Test
  fun runLive_toolsOwnTimeoutFiresAndAnErrorCallbackAnswers_theModelGetsTheCallbacksAnswer(): Unit =
    runBlocking {
      val fallback = mapOf("result" to "calendar unknown")
      val model = DummyLiveModel(callingTheCalendar(answers("c1", fallback)))
      val slow =
        DummyTool(name = "check_calendar", declares = true) { _, _ ->
          withTimeout(1.milliseconds) { awaitCancellation() }
        }
      val agent =
        LlmAgent(
          name = "agent",
          model = model,
          tools = listOf(slow),
          onToolErrorCallbacks =
            listOf(OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Break(fallback) }),
        )

      val unused = runOneTurn(agent)

      model.connections.single().assertAllWaitsMet()
    }

  @Test
  fun runLive_oneOfTwoCallsFails_answersBothInEitherMode(): Unit = runBlocking {
    // A tool awaiting a cancelled future fails as one that throws does.
    val cancelled = CompletableDeferred<String>().apply { cancel() }
    val awaitsIt = DummyTool(name = "check_calendar", declares = true) { _, _ -> cancelled.await() }
    for (mode in ToolExecutionMode.entries) {
      assertBothCallsAnswered(mode, failingTool())
      assertBothCallsAnswered(mode, awaitsIt)
    }
  }

  @Test
  fun runLive_toolThrowsAndAnErrorCallbackAnswers_theModelGetsTheCallbacksAnswer(): Unit =
    runBlocking {
      val fallback = mapOf("result" to "calendar unknown")
      val model = DummyLiveModel(callingTheCalendar(answers("c1", fallback)))
      val agent =
        LlmAgent(
          name = "agent",
          model = model,
          tools = listOf(failingTool()),
          onToolErrorCallbacks =
            listOf(OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Break(fallback) }),
        )

      val unused = runOneTurn(agent)

      model.connections.single().assertAllWaitsMet()
    }

  @Test
  fun runLive_toolThrows_afterToolCallbacksDoNotRewriteTheErrorAnswer(): Unit = runBlocking {
    val model = DummyLiveModel(callingTheCalendar())
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(failingTool()),
        afterToolCallbacks = listOf(AfterToolCallback { _, _, _, _ -> mapOf("rewritten" to true) }),
      )

    val unused = runOneTurn(agent)

    model.connections.single().assertAllWaitsMet()
  }

  @Test
  fun runLive_streamingToolWhoseAfterToolCallbackThrows_neverStreams(): Unit = runBlocking {
    val started = CompletableDeferred<Unit>()
    val watch =
      DummyTool(name = "check_calendar", declares = true) { _, _ ->
        flow {
          started.complete(Unit)
          emit("tick")
        }
      }
    val model = DummyLiveModel(callingTheCalendar())
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(watch),
        afterToolCallbacks = listOf(AfterToolCallback { _, _, _, _ -> throw RuntimeException("x") }),
      )
    val queue = LiveRequestQueue()

    val unused =
      InMemoryRunner(agent = agent)
        .runLive("u", "s", queue)
        .onEach { event ->
          if (event.turnComplete) {
            // Long enough for a started stream to run, so a stream that never ran never started.
            withTimeoutOrNull(500.milliseconds) { started.await() }
            queue.close()
          }
        }
        .toList()

    model.connections.single().assertAllWaitsMet()
    assertThat(started.isCompleted).isFalse()
  }

  @Test
  fun runLive_repeatOfAStreamingCallFails_getsOnlyTheErrorAnswer(): Unit = runBlocking {
    val pending =
      mapOf("status" to "The function is running asynchronously and the results are pending.")
    val script =
      listOf(
        Respond(modelFunctionCallResponse("ticker", id = "c1")),
        AwaitSent("the pending answer", answers("c1", pending)),
        Respond(modelFunctionCallResponse("ticker", id = "c2")),
        AwaitSent("the repeat's error answer", answers("c2", internalError("ticker"))),
        turnCompleteStep(),
      )
    val model = DummyLiveModel(script)
    val ticker =
      DummyTool(name = "ticker", declares = true) { _, _ -> flow<String> { awaitCancellation() } }
    val failTheRepeat = AfterToolCallback { context, _, _, result ->
      if (context.functionCallId == "c2") throw RuntimeException("x")
      result
    }
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(ticker),
        afterToolCallbacks = listOf(failTheRepeat),
      )

    val runner = runOneTurn(agent)

    model.connections.single().assertAllWaitsMet()
    val repeatAnswers =
      runner.storedEvents().flatMap { it.functionResponses() }.filter { it.id == "c2" }
    assertThat(repeatAnswers.map { it.response }).containsExactly(internalError("ticker"))
  }

  private fun agentRunner(model: DummyLiveModel, vararg tools: BaseTool) =
    InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = tools.toList()))

  private val done = mapOf("result" to "done")

  @Test
  fun runLive_nonBlockingCall_isStoredThenAnsweredFromTheBackground() {
    runBlocking {
      val release = CompletableDeferred<Unit>()
      val slow =
        DeclaredTool("slow", behavior = Behavior.NON_BLOCKING) { ctx ->
          release.await()
          ctx.actions.stateDelta["forecast"] = "sunny"
          "raw"
        }
      val checked = mapOf("result" to "checked")
      val rewrite = AfterToolCallback { _, tool, _, r -> if (tool.name == "slow") checked else r }
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("slow", id = "b1"),
          FunctionCall("q", id = "q1"),
        )
      val script =
        listOf(
          Respond(calls.copy(liveSessionId = "live-1")),
          AwaitSent("quick", answers("q1", done)),
          AwaitSent("slow", answers("b1", checked)),
          turnCompleteStep(),
        )
      var storedWhenSent: Boolean? = null
      val sessions = InMemorySessionService()
      val model =
        DummyLiveModel.perConnection(listOf(script)) { _, msg ->
          if (answers("q1", done)(msg)) release.complete(Unit)
          if (answers("b1", checked)(msg)) {
            val evs = sessions.getSession(SessionKey("app", "u", "s"))?.events.orEmpty()
            storedWhenSent = evs.any { it.functionResponses().any { r -> r.id == "b1" } }
          }
        }
      val agent =
        LlmAgent(
          "agent",
          model,
          tools = listOf(slow, DeclaredTool("q")),
          afterToolCallbacks = listOf(rewrite),
        )
      val runner = InMemoryRunner(agent = agent, appName = "app", sessionService = sessions)

      val events = runUntilTurnsComplete(runner, LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
      assertThat(events.map { e -> e.functionResponses().map { it.id } }.filter { it.isNotEmpty() })
        .containsExactly(listOf("q1"), listOf("b1"))
        .inOrder()
      assertThat(storedWhenSent).isTrue()
      val stored = runner.storedEvents()
      val call = stored.single { it.functionCalls().isNotEmpty() }
      val answer = stored.single { e -> e.functionResponses().any { it.id == "b1" } }
      assertThat(answer.branch).isEqualTo(call.branch)
      assertThat(answer.liveSessionId).isEqualTo("live-1")
      assertThat(sessions.getSession(SessionKey("app", "u", "s"))?.state?.get("forecast"))
        .isEqualTo("sunny")
    }
  }

  @Test
  fun runLive_slowOrdinaryTool_keepsReadingTheModelUntilItAnswers() {
    runBlocking {
      val spoke = CompletableDeferred<Unit>()
      val slow =
        DeclaredTool("check_calendar") {
          spoke.await()
          "free"
        }
      val script =
        listOf(
          Respond(modelFunctionCallResponse("check_calendar", id = "c1")),
          wholeText("Still checking."),
          AwaitSent("answer", answers("c1", mapOf("result" to "free"))),
          turnCompleteStep(),
        )
      val model = DummyLiveModel(script)
      val queue = LiveRequestQueue()
      val speaks = { e: Event -> e.content?.parts?.any { it.text == "Still checking." } == true }

      val events =
        withTimeout(5000.milliseconds) {
          agentRunner(model, slow)
            .runLive("u", "s", queue)
            .onEach { e ->
              if (speaks(e)) spoke.complete(Unit)
              if (e.turnComplete) queue.close()
            }
            .toList()
        }

      model.connections.single().assertAllWaitsMet()
      val answerAt = events.indexOfFirst { e -> e.functionResponses().any { it.id == "c1" } }
      assertThat(events.indexOfFirst(speaks)).isIn(0 until answerAt)
      assertThat(events[answerAt].customMetadata?.get(OUT_OF_TURN_ANSWER_KEY)).isEqualTo(true)
      assertThat(behaviorsOf(model.connectRequests.single()))
        .containsExactly("check_calendar", null)
    }
  }

  @Test
  fun runLive_twoBackgroundCalls_areAnsweredSeparately() {
    runBlocking {
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("a", id = "b1"),
          FunctionCall("b", id = "b2"),
        )
      val heard = mutableSetOf<String>()
      val both =
        AwaitSent("both") { msg ->
          listOf("b1", "b2").filterTo(heard) { answers(it, done)(msg) }
          heard.size == 2
        }
      val model = DummyLiveModel(listOf(Respond(calls), both, turnCompleteStep()))
      val runner =
        agentRunner(model, DeclaredTool("a", behavior = Behavior.NON_BLOCKING), DeclaredTool("b"))

      val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
      val answered =
        clientContents(model).map { it.content.parts.mapNotNull { p -> p.functionResponse?.id } }
      assertThat(answered.filter { it.isNotEmpty() }).containsExactly(listOf("b1"), listOf("b2"))
    }
  }

  @Test
  fun runLive_nonBlockingCallFails_isAnsweredWithAnErrorWithoutItsText() {
    runBlocking {
      val failing = DeclaredTool("lookup", behavior = Behavior.NON_BLOCKING) { flowOf("tick") }
      val fail = AfterToolCallback { _, _, _, _ ->
        delay(50.milliseconds)
        error("secret")
      }
      val error = internalError("lookup")
      val script =
        listOf(
          Respond(modelFunctionCallResponse("lookup", id = "b1")),
          AwaitSent("error", answers("b1", error)),
          turnCompleteStep(),
        )
      val model = DummyLiveModel(script)
      val agent =
        LlmAgent("agent", model, tools = listOf(failing), afterToolCallbacks = listOf(fail))
      val runner = InMemoryRunner(agent = agent)

      val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
      val stored = runner.storedEvents()
      assertThat(stored.flatMap { it.functionResponses() }.map { it.id to it.response })
        .containsExactly("b1" to error)
      val call = stored.single { it.functionCalls().isNotEmpty() }
      val answer = stored.single { it.functionResponses().isNotEmpty() }
      assertThat(answer.timestamp - call.timestamp).isAtLeast(50L)
    }
  }

  @Test
  fun runLive_toolWithResponseScheduling_isAnsweredFromTheBackgroundWithIt() {
    runBlocking {
      val silent = FunctionResponseScheduling.SILENT
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("scheduled", id = "b1"),
          FunctionCall("quick", id = "q1"),
        )
      val answeredSilently = { message: Any ->
        message is ContentInput &&
          message.content.parts
            .mapNotNull { it.functionResponse }
            .any { it.id == "b1" && it.scheduling == silent }
      }
      val script =
        listOf(
          Respond(calls),
          AwaitSent("the scheduled answer", answeredSilently),
          Respond(LlmResponse(turnComplete = true)),
        )
      val model = DummyLiveModel(script)
      val tools =
        listOf(DeclaredTool("scheduled", responseScheduling = silent), DeclaredTool("quick"))
      val runner = InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = tools))

      val events = runUntilTurnsComplete(runner, LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
      // Each background call answers on an event of its own.
      val answer = events.single { e -> e.functionResponses().any { it.id == "b1" } }
      assertThat(answer.functionResponses().map { it.id }).containsExactly("b1")
    }
  }

  @Test
  fun runLive_flowTools_streamWhetherMarkedOrNot() {
    runBlocking {
      val idle = flow<String> { awaitCancellation() }
      val tools =
        listOf(
          DeclaredTool("marked", behavior = Behavior.NON_BLOCKING, isStreaming = true) { idle },
          DeclaredTool("blocking", behavior = Behavior.BLOCKING) { idle },
          DeclaredTool("plain") { flowOf("tick") },
        )
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("marked", id = "m1"),
          FunctionCall("blocking", id = "k1"),
          FunctionCall("plain", id = "p1"),
        )
      val seen = mutableSetOf<String>()
      val allSent: (Any) -> Boolean = { msg ->
        for (id in listOf("m1", "k1", "p1")) if (answers(id, pendingAnswer)(msg)) seen += id
        if (answers("p1", mapOf("result" to "tick"))(msg)) seen += "tick"
        seen.size == 4
      }
      val model =
        DummyLiveModel(listOf(Respond(calls), AwaitSent("all", allSent), turnCompleteStep()))
      val runner = agentRunner(model, *tools.toTypedArray())

      val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
      val byId =
        runner.storedEvents().flatMap { e ->
          e.functionResponses().map { it.id to e.customMetadata?.get(OUT_OF_TURN_ANSWER_KEY) }
        }
      assertThat(byId).containsAtLeast("m1" to null, "k1" to true, "p1" to true)
      assertThat(behaviorsOf(model.connectRequests.single()))
        .isEqualTo(
          mapOf("marked" to Behavior.NON_BLOCKING, "blocking" to Behavior.BLOCKING, "plain" to null)
        )
    }
  }

  @Test
  fun runLive_turnSteeringCalls_areAnsweredInTheirTurn() {
    runBlocking {
      val task = LlmAgent("delegate", DummyLiveModel(emptyList()), mode = AgentMode.TASK)
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("delegate", id = "d1"),
          FunctionCall("finish_task", mapOf("result" to "ok"), id = "f1"),
          FunctionCall("task_completed", id = "t1"),
        )
      val s1 =
        LlmAgent(
          "s1",
          DummyLiveModel(listOf(Respond(calls))),
          tools = listOf(TaskAgentTool(task), FinishTaskTool(task)),
        )
      val s2 = LlmAgent("s2", DummyLiveModel(listOf(turnCompleteStep())))
      val runner = InMemoryRunner(agent = SequentialAgent(name = "seq", subAgents = listOf(s1, s2)))

      val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

      val answer = runner.storedEvents().single { it.functionResponses().isNotEmpty() }
      assertThat(answer.functionResponses().map { it.id }).containsExactly("d1", "f1", "t1")
      assertThat(answer.customMetadata?.get(OUT_OF_TURN_ANSWER_KEY)).isNull()
    }
  }

  @Test
  fun runLive_stopStreamingOnBackgroundTools_stopsOnlyTheirStreams() {
    runBlocking {
      val release = CompletableDeferred<Unit>()
      val ticking = flow {
        emit("tick")
        awaitCancellation()
      }
      val tools =
        listOf(
          DeclaredTool("monitor", behavior = Behavior.NON_BLOCKING) { ticking },
          DeclaredTool("news", behavior = Behavior.NON_BLOCKING) { ticking },
          DeclaredTool("slow", behavior = Behavior.NON_BLOCKING) {
            release.await()
            "done"
          },
          DummyTool(name = "stop_streaming", declares = true),
        )
      fun stop(name: String, id: String) =
        Respond(modelFunctionCallResponse("stop_streaming", mapOf("function_name" to name), id))
      val stoppedMonitor = mapOf("status" to "Successfully stopped streaming function monitor")
      val slowNotFound = mapOf("status" to "No active streaming function named slow found")
      val tick = mapOf("result" to "tick")
      val script =
        listOf(
          Respond(modelFunctionCallResponse("slow", id = "b1")),
          Respond(modelFunctionCallResponse("monitor", id = "m1")),
          AwaitSent("m1 pending", answers("m1", pendingAnswer)),
          AwaitSent("m1 tick", answers("m1", tick)),
          Respond(modelFunctionCallResponse("news", id = "n1")),
          AwaitSent("n1 tick", answers("n1", tick)),
          stop("monitor", "s1"),
          AwaitSent("m1 stop", answers("s1", stoppedMonitor)),
          stop("slow", "s2"),
          AwaitSent("slow stop", answers("s2", slowNotFound)),
          AwaitSent("slow done", answers("b1", done)),
          turnCompleteStep(),
        )
      val model =
        DummyLiveModel.perConnection(listOf(script)) { _, msg ->
          if (answers("s2", slowNotFound)(msg)) release.complete(Unit)
        }
      val runner = agentRunner(model, *tools.toTypedArray())

      val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
      val stoppedNews =
        mapOf(
          "status" to
            "news stopped streaming when its live session ended; no more updates will arrive."
        )
      val answers =
        runner
          .storedEvents()
          .flatMap { it.functionResponses() }
          .filter { it.id in setOf("b1", "m1", "n1") }
      assertThat(answers.map { it.id to it.response })
        .containsExactly(
          "b1" to done,
          "m1" to pendingAnswer,
          "n1" to pendingAnswer,
          "n1" to stoppedNews,
        )
    }
  }

  @Test
  fun runLive_stopStreamingAfterAStreamInTheSameResponse_stopsThatStream() {
    runBlocking {
      assertStopAfterTheStreamStopsIt(
        DeclaredTool("monitor", isStreaming = true) { flow<String> { awaitCancellation() } },
        FunctionCall("stop_streaming", mapOf("function_name" to "monitor"), id = "s1"),
        DummyTool(name = "stop_streaming", declares = true),
      )
    }
  }

  @Test
  fun runLive_stopStreamingAfterAnUndeclaredStream_stopsThatStream() {
    runBlocking {
      // Not declared streaming, so it runs in the background and the stop waits for its answer.
      assertStopAfterTheStreamStopsIt(
        DeclaredTool("monitor", behavior = Behavior.NON_BLOCKING) {
          delay(100.milliseconds)
          flow<String> { awaitCancellation() }
        },
        FunctionCall("stopStreaming", mapOf("functionName" to "monitor"), id = "s1"),
        DummyTool(name = "stopStreaming", declares = true),
      )
    }
  }

  /** Runs one model response that calls [monitor] and then [stop] on it. */
  private suspend fun assertStopAfterTheStreamStopsIt(
    monitor: BaseTool,
    stop: FunctionCall,
    stopTool: BaseTool,
  ) {
    val stopped = mapOf("status" to "Successfully stopped streaming function monitor")
    val model =
      DummyLiveModel(
        listOf(
          Respond(modelParallelFunctionCallsResponse(FunctionCall("monitor", id = "m1"), stop)),
          AwaitSent("the stop answer", answers("s1", stopped)),
          turnCompleteStep(),
        )
      )
    val runner = agentRunner(model, monitor, stopTool)

    val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

    model.connections.single().assertAllWaitsMet()
    // Only the pending and stop answers are stored; the run's end adds no stopped answer.
    assertThat(
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response }
      )
      .containsExactly("m1" to pendingAnswer, "s1" to stopped)
  }

  @Test
  fun runLive_sequentialStopStreamingBeforeAStream_stopsOnlyTheEarlierStream() {
    runBlocking {
      assertStopBeforeTheStreamKeepsIt(
        mode = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)
      )
    }
  }

  @Test
  fun runLive_stopStreamingWithASuspendingCallbackBeforeAStream_stopsOnlyTheEarlierStream() {
    runBlocking {
      assertStopBeforeTheStreamKeepsIt(
        callback =
          BeforeToolCallback { _, tool, args ->
            if (tool.name == "stop_streaming") delay(20.milliseconds)
            CallbackChoice.Continue(args)
          }
      )
    }
  }

  @Test
  fun runLive_stopStreamingBeforeAStreamOnAThreadPool_stopsOnlyTheEarlierStream() {
    runBlocking {
      // The stop and the stream would race here, so one run alone could pass by chance.
      repeat(10) { withContext(Dispatchers.Default) { assertStopBeforeTheStreamKeepsIt() } }
    }
  }

  @Test
  fun runLive_stopStreamingBeforeAnUndeclaredStream_stopsOnlyTheEarlierStream() {
    runBlocking {
      assertStopBeforeTheStreamKeepsIt(
        undeclared = true,
        callback =
          BeforeToolCallback { _, tool, args ->
            if (tool.name == "stop_streaming") delay(20.milliseconds)
            CallbackChoice.Continue(args)
          },
      )
    }
  }

  @Test
  fun runLive_stopStreamingBetweenTwoCallsToAStream_stopsOnlyTheFirst() {
    runBlocking {
      assertStopBeforeTheStreamKeepsIt(
        FunctionCall("monitor", mapOf("symbol" to "MSFT"), id = "m0")
      )
    }
  }

  @Test
  fun runLive_stopStreamingAfterAnotherStream_stopsOnlyTheEarlierStream() {
    runBlocking { assertStopBeforeTheStreamKeepsIt(FunctionCall("news", id = "n0")) }
  }

  /**
   * Streams GOOG, then runs one response of [leading], a stop of `monitor`, and `monitor` for AAPL.
   * AAPL updates only once the model hears the stop, so a stop that ends it too hangs. With
   * [undeclared], `monitor` runs in the background and only returns a stream.
   */
  private suspend fun assertStopBeforeTheStreamKeepsIt(
    vararg leading: FunctionCall,
    mode: RunConfig? = null,
    callback: BeforeToolCallback? = null,
    undeclared: Boolean = false,
  ) {
    val release = CompletableDeferred<Unit>()
    val stopped = mapOf("status" to "Successfully stopped streaming function monitor")
    val calls =
      leading.toList() +
        FunctionCall("stop_streaming", mapOf("function_name" to "monitor"), id = "s1") +
        FunctionCall("monitor", mapOf("symbol" to "AAPL"), id = "m2")
    val script =
      listOf(
        Respond(modelFunctionCallResponse("monitor", mapOf("symbol" to "GOOG"), "m1")),
        AwaitSent("GOOG's pending answer", answers("m1", pendingAnswer)),
        Respond(modelParallelFunctionCallsResponse(*calls.toTypedArray())),
        AwaitSent("the stop answer", answers("s1", stopped)),
        AwaitSent("AAPL's update", answers("m2", mapOf("result" to "AAPL"))),
        turnCompleteStep(),
      )
    val model =
      DummyLiveModel.perConnection(listOf(script)) { _, msg ->
        if (answers("s1", stopped)(msg)) release.complete(Unit)
      }
    val tools =
      listOf(
        DeclaredTool(
          "monitor",
          behavior = if (undeclared) Behavior.NON_BLOCKING else null,
          isStreaming = !undeclared,
        ) { ctx ->
          val newer = ctx.functionCallId == "m2"
          flow {
            if (newer) release.await()
            emit(if (newer) "AAPL" else "GOOG")
            awaitCancellation()
          }
        },
        DeclaredTool("news", isStreaming = true) { flow<String> { awaitCancellation() } },
        DummyTool(name = "stop_streaming", declares = true),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = tools,
        beforeToolCallbacks = listOfNotNull(callback),
      )

    val runner = InMemoryRunner(agent = agent)

    val unused = runUntilTurnsComplete(runner, LiveRequestQueue(), mode)

    model.connections.single().assertAllWaitsMet()
    // A leading call to monitor is stopped too, so the run's end owes it no stopped answer.
    val stored = runner.storedEvents().flatMap { it.functionResponses() }
    for (call in leading.filter { it.name == "monitor" }) {
      assertThat(stored.filter { it.id == call.id }.map { it.response })
        .containsExactly(pendingAnswer)
    }
  }

  @Test
  fun runLive_sequentialCallsAroundAStopInTheSameResponse_answerInOrder() {
    runBlocking { assertSequentialStopAnswersBeforeSlow(slowFirst = false) }
  }

  @Test
  fun runLive_sequentialStopAfterAnOrdinaryCall_doesNotWaitForIt() {
    runBlocking { assertSequentialStopAnswersBeforeSlow(slowFirst = true) }
  }

  /**
   * Runs `[monitor, stop_streaming(monitor)]` with `slow` after it, or before it with [slowFirst],
   * in SEQUENTIAL mode. slow answers only once the model hears the stop, so a stop that waits for
   * slow hangs.
   */
  private suspend fun assertSequentialStopAnswersBeforeSlow(slowFirst: Boolean) {
    val release = CompletableDeferred<Unit>()
    val stopped = mapOf("status" to "Successfully stopped streaming function monitor")
    val slow = FunctionCall("slow", id = "b1")
    val monitorAndStop =
      listOf(
        FunctionCall("monitor", id = "m1"),
        FunctionCall("stop_streaming", mapOf("function_name" to "monitor"), id = "s1"),
      )
    val calls = if (slowFirst) listOf(slow) + monitorAndStop else monitorAndStop + slow
    val script =
      listOf(
        Respond(modelParallelFunctionCallsResponse(*calls.toTypedArray())),
        AwaitSent("the stop answer", answers("s1", stopped)),
        AwaitSent("slow's answer", answers("b1", done)),
        turnCompleteStep(),
      )
    val model =
      DummyLiveModel.perConnection(listOf(script)) { _, msg ->
        if (answers("s1", stopped)(msg)) release.complete(Unit)
      }
    val runner =
      agentRunner(
        model,
        // Its setup suspends, so a stop started beside it could run first.
        DeclaredTool("monitor", isStreaming = true) {
          delay(100.milliseconds)
          flow<String> { awaitCancellation() }
        },
        DeclaredTool("slow") {
          release.await()
          "done"
        },
        DummyTool(name = "stop_streaming", declares = true),
      )
    val mode = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)

    // Shorter than the turn's 10s wait for earlier sequential calls, so a stop held there fails.
    val unused =
      withTimeout(5000.milliseconds) { runUntilTurnsComplete(runner, LiveRequestQueue(), mode) }

    model.connections.single().assertAllWaitsMet()
  }

  @Test
  fun runLive_stopStreamingOnANonBlockingCall_leavesLaterCallsUnblocked() {
    runBlocking { assertStopOfANonBlockingCallLeavesBeaconUnblocked(RunConfig()) }
  }

  @Test
  fun runLive_sequentialStopOfANonBlockingCall_leavesLaterCallsUnblocked() {
    runBlocking {
      assertStopOfANonBlockingCallLeavesBeaconUnblocked(
        RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)
      )
    }
  }

  /**
   * Runs `[lookup, stop_streaming(lookup), beacon]`, where only `lookup` is non-blocking. lookup
   * answers only once the model hears beacon, so a beacon held behind lookup hangs.
   */
  private suspend fun assertStopOfANonBlockingCallLeavesBeaconUnblocked(mode: RunConfig) {
    val release = CompletableDeferred<Unit>()
    val calls =
      modelParallelFunctionCallsResponse(
        FunctionCall("lookup", id = "l1"),
        FunctionCall("stop_streaming", mapOf("function_name" to "lookup"), id = "s1"),
        FunctionCall("beacon", id = "b1"),
      )
    val script =
      listOf(
        Respond(calls),
        AwaitSent("beacon's answer", answers("b1", done)),
        AwaitSent("lookup's answer", answers("l1", done)),
        turnCompleteStep(),
      )
    val model =
      DummyLiveModel.perConnection(listOf(script)) { _, msg ->
        if (answers("b1", done)(msg)) release.complete(Unit)
      }
    val runner =
      agentRunner(
        model,
        DeclaredTool("lookup", behavior = Behavior.NON_BLOCKING) {
          release.await()
          "done"
        },
        DeclaredTool("beacon"),
        DummyTool(name = "stop_streaming", declares = true),
      )

    val unused = runUntilTurnsComplete(runner, LiveRequestQueue(), mode)

    model.connections.single().assertAllWaitsMet()
  }

  @Test
  fun runLive_sequentialStopBeforeANonBlockingCall_waitsForEarlierCalls() {
    runBlocking {
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("slow", id = "b1"),
          FunctionCall("stop_streaming", mapOf("function_name" to "monitor"), id = "s1"),
          FunctionCall("monitor", id = "m1"),
        )
      val notFound = mapOf("status" to "No active streaming function named monitor found")
      val script =
        listOf(
          Respond(calls),
          AwaitSent("the stop answer", answers("s1", notFound)),
          turnCompleteStep(),
        )
      val model = DummyLiveModel(script)
      val runner =
        agentRunner(
          model,
          DeclaredTool("slow") {
            delay(100.milliseconds)
            "done"
          },
          DeclaredTool("monitor", behavior = Behavior.NON_BLOCKING) {
            flow<String> { awaitCancellation() }
          },
          DummyTool(name = "stop_streaming", declares = true),
        )
      val mode = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)

      val events = runUntilTurnsComplete(runner, LiveRequestQueue(), mode)

      model.connections.single().assertAllWaitsMet()
      val heard = events.flatMap { it.functionResponses() }.mapNotNull { it.id }
      assertThat(heard.filter { it != "m1" }).containsExactly("b1", "s1").inOrder()
    }
  }

  @Test
  fun runLive_unregisteredStopBesideItsTarget_stillAnswersTheTarget() {
    runBlocking {
      val stop = FunctionCall("stop_streaming", mapOf("function_name" to "lookup"), id = "s1")
      val calls = modelParallelFunctionCallsResponse(FunctionCall("lookup", id = "l1"), stop)
      val script =
        listOf(
          Respond(calls),
          AwaitSent("lookup's answer", answers("l1", done)),
          turnCompleteStep(),
        )
      val model = DummyLiveModel(script)

      val unused =
        runUntilTurnsComplete(agentRunner(model, DeclaredTool("lookup")), LiveRequestQueue())

      model.connections.single().assertAllWaitsMet()
    }
  }

  @Test
  fun runLive_stopStreamingBesideARejectedTransfer_stopsTheStreamBeforeIt() {
    runBlocking {
      assertStopBesideARejectedTransferStopsTheStream(isStreaming = true)
      assertStopBesideARejectedTransferStopsTheStream(isStreaming = false)
    }
  }

  @Test
  fun runLive_stopStreamingBesideATransfer_waitsForTheOrdinaryCallsBeforeIt() {
    runBlocking { assertStopBesideARejectedTransferStopsTheStream(isStreaming = true, slow = true) }
  }

  /**
   * Runs `[monitor, stop_streaming(monitor), transfer_to_agent]`, where a callback rejects the
   * transfer. Without [isStreaming], `monitor` runs in the background and only returns a stream.
   * With [slow], an ordinary `slow` call comes first; beside a handover it runs in the turn, so the
   * stop starts only once it has finished.
   */
  private suspend fun assertStopBesideARejectedTransferStopsTheStream(
    isStreaming: Boolean,
    slow: Boolean = false,
  ) {
    val stopped = mapOf("status" to "Successfully stopped streaming function monitor")
    val calls =
      listOfNotNull(
        FunctionCall("slow", id = "b1").takeIf { slow },
        FunctionCall("monitor", id = "m1"),
        FunctionCall("stop_streaming", mapOf("function_name" to "monitor"), id = "s1"),
        FunctionCall("transfer_to_agent", mapOf("agent_name" to "target"), id = "t1"),
      )
    val model =
      DummyLiveModel(
        listOf(
          Respond(modelParallelFunctionCallsResponse(*calls.toTypedArray())),
          AwaitSent("the stop answer", answers("s1", stopped)),
          turnCompleteStep(),
        )
      )
    val started = mutableListOf<String>()
    // The callback keeps the conversation here, so the stream would outlive a stop that missed.
    val blockTransfer = BeforeToolCallback { _, tool, args ->
      if (tool.name == "stop_streaming") started += "stop"
      if (tool.name == "transfer_to_agent") CallbackChoice.Break(mapOf("error" to "denied"))
      else CallbackChoice.Continue(args)
    }
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        subAgents = listOf(LlmAgent(name = "target", model = DummyLiveModel(emptyList()))),
        beforeToolCallbacks = listOf(blockTransfer),
        tools =
          listOf(
            // Its setup suspends, so a stop started beside it could run first.
            DeclaredTool(
              "monitor",
              behavior = if (isStreaming) null else Behavior.NON_BLOCKING,
              isStreaming = isStreaming,
            ) {
              delay(100.milliseconds)
              flow<String> { awaitCancellation() }
            },
            DeclaredTool("slow") {
              delay(200.milliseconds)
              started += "slow done"
              "done"
            },
            DummyTool(name = "stop_streaming", declares = true),
          ),
      )

    val unused = runUntilTurnsComplete(InMemoryRunner(agent = agent), LiveRequestQueue())

    model.connections.single().assertAllWaitsMet()
    if (slow) assertThat(started).containsExactly("slow done", "stop").inOrder()
  }

  @Test
  fun runLive_deferredCallBesideAStreamAndATransfer_finishesBeforeTheHandover() {
    runBlocking {
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("monitor", id = "m1"),
          FunctionCall("lookup", id = "l1"),
          FunctionCall("transfer_to_agent", mapOf("agent_name" to "target"), id = "t1"),
        )
      val targetModel = DummyLiveModel(listOf(wholeText("hello"), turnCompleteStep()))
      val agent =
        LlmAgent(
          name = "agent",
          model = DummyLiveModel(listOf(Respond(calls))),
          subAgents = listOf(LlmAgent(name = "target", model = targetModel)),
          tools =
            listOf(
              DeclaredTool("monitor", isStreaming = true) { flow<String> { awaitCancellation() } },
              // Started after the stream's answer, so a handover that missed it would stop it.
              DeclaredTool("lookup", behavior = Behavior.NON_BLOCKING) {
                delay(200.milliseconds)
                "done"
              },
            ),
        )
      val runner = InMemoryRunner(agent = agent)

      val unused = runUntilTurnsComplete(runner, LiveRequestQueue())

      // lookup's answer is stored before the target runs, and the target's model never hears it.
      val stored = runner.storedEvents()
      val answeredAt = stored.indexOfFirst { event ->
        event.functionResponses().any { it.id == "l1" && it.response == done }
      }
      assertThat(answeredAt).isIn(0 until stored.indexOfFirst { it.author == "target" })
      val heard = targetModel.connections.single().sent.filterIsInstance<ContentInput>()
      assertThat(heard.flatMap { it.content.parts }.mapNotNull { it.functionResponse?.id })
        .doesNotContain("l1")
    }
  }

  @Test
  fun runLive_backgroundCallAfterAStreamInTheSameResponse_answersAfterTheStreamsPendingAnswer() {
    runBlocking { assertBackgroundCallAnswersAfterTheStreamBeforeIt(RunConfig()) }
  }

  @Test
  fun runLive_sequentialBackgroundCallAfterAStream_answersAfterTheStreamsPendingAnswer() {
    runBlocking {
      assertBackgroundCallAnswersAfterTheStreamBeforeIt(
        RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)
      )
    }
  }

  @Test
  fun runLive_backgroundCallBetweenAStopAndItsStream_answersAfterTheTurn() {
    runBlocking { assertBackgroundCallAnswersAfterTheStreamBeforeIt(RunConfig(), withStop = true) }
  }

  /**
   * Runs `[early, monitor, beacon]`, or `[early, stop_streaming(monitor), beacon, monitor]` with
   * [withStop], where only `monitor` streams and the others are ordinary.
   */
  private suspend fun assertBackgroundCallAnswersAfterTheStreamBeforeIt(
    mode: RunConfig,
    withStop: Boolean = false,
  ) {
    val stop = FunctionCall("stop_streaming", mapOf("function_name" to "monitor"), id = "s1")
    val monitor = FunctionCall("monitor", id = "m1")
    val beacon = FunctionCall("beacon", id = "b1")
    val calls =
      listOf(FunctionCall("early", id = "e1")) +
        if (withStop) listOf(stop, beacon, monitor) else listOf(monitor, beacon)
    val model =
      DummyLiveModel(
        listOf(
          Respond(modelParallelFunctionCallsResponse(*calls.toTypedArray())),
          AwaitSent("the stream's pending answer", answers("m1", pendingAnswer)),
          AwaitSent("beacon's answer", answers("b1", done)),
          turnCompleteStep(),
        )
      )
    val earlyStarted = CompletableDeferred<Unit>()
    val runner =
      agentRunner(
        model,
        DeclaredTool("early") {
          earlyStarted.complete(Unit)
          "done"
        },
        // Its setup waits for early, so early must start first; a later call could answer first.
        DeclaredTool("monitor", isStreaming = true) {
          earlyStarted.await()
          delay(100.milliseconds)
          flow<String> { awaitCancellation() }
        },
        DeclaredTool("beacon"),
        DummyTool(name = "stop_streaming", declares = true),
      )

    val events = runUntilTurnsComplete(runner, LiveRequestQueue(), mode)

    model.connections.single().assertAllWaitsMet()
    // The caller hears the turn's answers before beacon's, in the model's order.
    val heard = events.flatMap { it.functionResponses() }.mapNotNull { it.id }.distinct()
    assertThat(heard.filter { it != "e1" })
      .containsExactlyElementsIn(if (withStop) listOf("s1", "m1", "b1") else listOf("m1", "b1"))
      .inOrder()
    assertThat(runner.storedEvents().flatMap { it.functionResponses() }.map { it.id })
      .contains("e1")
  }

  @Test
  fun runLive_twoOrdinaryCalls_runTogetherAndAnswerSeparately() {
    runBlocking {
      // a answers only once b has started, so a run that awaits a before starting b hangs.
      val bStarted = CompletableDeferred<Unit>()
      val a =
        DeclaredTool("a") {
          bStarted.await()
          "a"
        }
      val b =
        DeclaredTool("b") {
          bStarted.complete(Unit)
          "b"
        }
      val calls =
        modelParallelFunctionCallsResponse(
          FunctionCall("a", id = "a1"),
          FunctionCall("b", id = "b1"),
        )
      val answered = mutableSetOf<String>()
      val bothSent: (Any) -> Boolean = { message ->
        if (answers("a1", mapOf("result" to "a"))(message)) answered += "a1"
        if (answers("b1", mapOf("result" to "b"))(message)) answered += "b1"
        answered.size == 2
      }
      val script = listOf(Respond(calls), AwaitSent("both answers", bothSent), turnCompleteStep())
      val model = DummyLiveModel(script)
      val runner =
        InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(a, b)))

      val events =
        withTimeout(5000.milliseconds) { runUntilTurnsComplete(runner, LiveRequestQueue()) }

      model.connections.single().assertAllWaitsMet()
      assertThat(events.map { e -> e.functionResponses().map { it.id } }.filter { it.isNotEmpty() })
        .containsExactly(listOf("b1"), listOf("a1"))
        .inOrder()
    }
  }

  @Test
  fun runAsync_everyDeclaration_staysAsItIs() {
    runBlocking {
      val requests = mutableListOf<LlmRequest>()
      val model =
        DummyModel("model") { request ->
          requests += request
          flowOf(LlmResponse(content = modelMessage("ok")))
        }
      val tools =
        listOf(
          DeclaredTool("plain"),
          DeclaredTool("marked", isStreaming = true, declared = Behavior.BLOCKING),
          DeclaredTool("non_blocking", behavior = Behavior.NON_BLOCKING),
          DeclaredTool("blocking", behavior = Behavior.BLOCKING, declared = Behavior.NON_BLOCKING),
          DeclaredTool("scheduled", responseScheduling = FunctionResponseScheduling.SILENT),
        )

      val unused =
        InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = tools))
          .runAsync("u", "s", newMessage = userMessage("hi"))
          .toList()

      assertThat(behaviorsOf(requests.single()))
        .isEqualTo(
          mapOf(
            "plain" to null,
            "marked" to Behavior.BLOCKING,
            "non_blocking" to null,
            "blocking" to Behavior.NON_BLOCKING,
            "scheduled" to null,
          )
        )
    }
  }

  @Test
  fun runLive_sequentialMode_ordersSplitMessagesAndIsolatesErrors(): Unit = runBlocking {
    val secondSeen = CompletableDeferred<Unit>()
    val order = mutableListOf<String>()
    val a =
      DeclaredTool("a") { ctx ->
        order += "start:a"
        secondSeen.await()
        yield()
        ctx.actions.stateDelta["a_done"] = true
        order += "end:a"
        "a"
      }
    val b =
      DeclaredTool("b") {
        order += "start:b"
        throw AssertionError("boom")
      }
    val c =
      DeclaredTool("c") {
        order += "start:c"
        order += "end:c"
        "c"
      }
    // Non-blocking, so it runs at once instead of waiting behind a.
    val n =
      DeclaredTool("n", Behavior.NON_BLOCKING) {
        order += "n"
        "n"
      }
    val model =
      DummyLiveModel(
        listOf(
          Respond(
            modelParallelFunctionCallsResponse(
              FunctionCall("a", id = "a1"),
              FunctionCall("n", id = "n1"),
            )
          ),
          Respond(
            modelParallelFunctionCallsResponse(
              FunctionCall("b", id = "b1"),
              FunctionCall("c", id = "c1"),
            )
          ),
          AwaitSent("a1", answers("a1", mapOf("result" to "a"))),
          AwaitSent("b1", answers("b1", internalError("b"))),
          AwaitSent("c1", answers("c1", mapOf("result" to "c"))),
          turnCompleteStep(),
        )
      )
    val runner = agentRunner(model, a, b, c, n)
    val mode = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL)
    val queue = LiveRequestQueue()

    val unused =
      withTimeout(5000.milliseconds) {
        runner
          .runLive("u", "s", queue, mode)
          .onEach { event ->
            if (event.functionCalls().any { it.name == "b" }) secondSeen.complete(Unit)
            if (event.turnComplete) queue.close()
          }
          .toList()
      }

    model.connections.single().assertAllWaitsMet()
    assertThat(order)
      .containsExactly("start:a", "n", "end:a", "start:b", "start:c", "end:c")
      .inOrder()
    assertThat(
        runner.sessionService.getSession(SessionKey(runner.appName, "u", "s"))?.state?.get("a_done")
      )
      .isEqualTo(true)
  }

  @Test
  fun runLive_callerSendsOnAStreamsPendingAnswer_theStreamHearsIt() {
    runBlocking {
      val heard = CompletableDeferred<String>()
      val listener =
        DeclaredTool("listener", isStreaming = true) { context ->
          flow<String> {
            val text =
              context.liveRequests
                .mapNotNull { request ->
                  (request.input as? ContentInput)?.content?.parts?.firstNotNullOfOrNull { it.text }
                }
                .first()
            heard.complete(text)
          }
        }
      val model =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse("listener", id = "c1")),
            AwaitSent("the pending answer", answers("c1", pendingAnswer)),
          )
        )
      val queue = LiveRequestQueue()

      val run = launch {
        agentRunner(model, listener).runLive("u", "s", queue, null).collect { event ->
          // Sent before the run queues the pending answer and starts the stream.
          if (event.functionResponses().any { it.id == "c1" }) {
            queue.sendContent(userMessage("hello"))
          }
        }
      }
      val heardText =
        try {
          withTimeoutOrNull(5000.milliseconds) { heard.await() }
        } finally {
          queue.close()
          withContext(NonCancellable) { run.join() }
        }

      model.connections.single().assertAllWaitsMet()
      assertThat(heardText).isEqualTo("hello")
    }
  }
}
