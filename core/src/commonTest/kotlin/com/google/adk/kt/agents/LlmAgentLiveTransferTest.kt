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

@file:OptIn(ExperimentalCascadeLiveApi::class)

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.CascadeLive
import com.google.adk.kt.models.CascadeLiveConnection
import com.google.adk.kt.models.ClockedCascadeLive
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.FakeTts
import com.google.adk.kt.models.HeldTts
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.SPEECH_WAIT_TIMEOUT
import com.google.adk.kt.models.SPOKEN_REPLY_WAIT_TIMEOUT
import com.google.adk.kt.models.ScriptedReasoner
import com.google.adk.kt.models.SentMessageCount
import com.google.adk.kt.models.SingleWordGatedTts
import com.google.adk.kt.models.SpeechToText
import com.google.adk.kt.models.SttEvent
import com.google.adk.kt.models.TextToSpeech
import com.google.adk.kt.models.audio
import com.google.adk.kt.models.call
import com.google.adk.kt.models.mixesAnswers
import com.google.adk.kt.models.modelText
import com.google.adk.kt.models.settle
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.EndStream
import com.google.adk.kt.testing.DummyLiveStep.Fail
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.audioFrame
import com.google.adk.kt.testing.awaitToolResponse
import com.google.adk.kt.testing.connectionDrop
import com.google.adk.kt.testing.goAway
import com.google.adk.kt.testing.inputTranscription
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelTransferToAgentResponse
import com.google.adk.kt.testing.nonBlockingTool
import com.google.adk.kt.testing.outputTranscriptionStep
import com.google.adk.kt.testing.storedEvents
import com.google.adk.kt.testing.turnCompleteStep
import com.google.adk.kt.testing.wholeText
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.TaskCompletedTool.Companion.TASK_COMPLETED_TOOL_NAME
import com.google.adk.kt.tools.TransferToAgentTool.Companion.TRANSFER_TO_AGENT_TOOL_NAME
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.Transcription
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * Covers handing a live conversation from one agent to another.
 *
 * If a transfer ran inside function-response handling rather than around the connection, the parent
 * would see the child's events and answer the child's tool calls on its own connection too. These
 * tests therefore check what each connection received, not only what the caller saw; tests using
 * `runTest` skip the handover's 100 ms delay in virtual time.
 */
class LlmAgentLiveTransferTest {

  private fun sunnyChild() =
    LlmAgent(name = "weather_agent", model = DummyLiveModel(listOf(wholeText("sunny"), EndStream)))

  /** Screening the heard input "hi" suspends between queuing a turn's answers and its handover. */
  private val slowScreening = BeforeModelCallback { _, request ->
    if (request.contents.any { c -> c.parts.any { it.text == "hi" } }) delay(100.milliseconds)
    CallbackChoice.Continue(request)
  }

  /** A parent that immediately hands over, and the child it hands over to. */
  private data class Handover(
    val runner: InMemoryRunner,
    val parentModel: DummyLiveModel,
    val childModel: DummyLiveModel,
  )

  /** The names of the tool answers [model]'s only connection was sent. */
  private fun toolResponseNames(model: DummyLiveModel) =
    model.connections
      .single()
      .sent
      .filterIsInstance<ContentInput>()
      .flatMap { it.content.parts }
      .mapNotNull { it.functionResponse?.name }

  /** A parent that immediately hands over, and a child that then calls a tool of its own. */
  private fun handoverTree(): Handover {
    val childModel =
      DummyLiveModel(
        listOf(
          Respond(modelFunctionCallResponse("get_weather")),
          awaitToolResponse(),
          wholeText("sunny"),
          EndStream,
        )
      )
    val child =
      LlmAgent(
        name = "weather_agent",
        model = childModel,
        instruction = Instruction("Report the weather."),
        tools =
          listOf(DummyTool(name = "get_weather", declares = true) { _, _ -> mapOf("tempF" to 72) }),
      )
    val parentModel =
      DummyLiveModel(listOf(Respond(modelTransferToAgentResponse("weather_agent")), EndStream))
    val parent = LlmAgent(name = "router", model = parentModel, subAgents = listOf(child))
    return Handover(InMemoryRunner(agent = parent), parentModel, childModel)
  }

  @Test
  fun runLive_transferWhileAToolStreams_recordsTheParentsStreamAsStopped(): Unit = runTest {
    val stopped =
      mapOf(
        "status" to
          "monitor stopped streaming when its live session ended; no more updates will arrive."
      )
    val childModel =
      DummyLiveModel(
        listOf(Respond(LlmResponse(content = modelMessage("sunny"), partial = false)), EndStream)
      )
    val monitor = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
    val parentModel =
      DummyLiveModel(
        listOf(
          Respond(modelFunctionCallResponse("monitor", id = "c1")),
          AwaitSent("a tool response") {
            it is ContentInput && it.content.parts.all { p -> p.functionResponse != null }
          },
          Respond(modelTransferToAgentResponse("weather_agent")),
          EndStream,
        )
      )
    val child = LlmAgent(name = "weather_agent", model = childModel)
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        subAgents = listOf(child),
        tools = listOf(monitor),
      )
    val runner = InMemoryRunner(agent = parent)

    val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

    parentModel.connections.forEach { it.assertAllWaitsMet() }
    val records =
      runner.sessionService
        .getSession(SessionKey(runner.appName, "u", "s"))
        ?.events
        .orEmpty()
        .filter { event ->
          event.functionResponses().any { it.id == "c1" && it.response == stopped }
        }
    assertThat(records.map { it.author }).containsExactly("router")
  }

  @Test
  fun runLive_transferWithToolEventsStillQueued_storesThemBeforeTheStoppedAnswers(): Unit =
    runTest {
      val childModel =
        DummyLiveModel(
          listOf(Respond(LlmResponse(content = modelMessage("sunny"), partial = false)))
        )
      val monitor =
        DummyTool(name = "monitor") { _, args ->
          flow {
            emit(Event(content = Content(Role.MODEL, listOf(Part(text = "watching ${args["n"]}")))))
            awaitCancellation()
          }
        }
      val calls =
        (1..6).map { FunctionCall(name = "monitor", args = mapOf("n" to it), id = "c$it") }
      // Each call answers from the background, on a message of its own.
      val pending = mutableSetOf<String>()
      val parentModel =
        DummyLiveModel(
          listOf(
            Respond(
              LlmResponse(content = Content(Role.MODEL, calls.map { Part(functionCall = it) }))
            ),
            AwaitSent("the pending answers") {
              if (it is ContentInput)
                it.content.parts.mapNotNullTo(pending) { p -> p.functionResponse?.id }
              pending.size == 6
            },
            Respond(modelTransferToAgentResponse("weather_agent")),
            EndStream,
          )
        )
      val child = LlmAgent(name = "weather_agent", model = childModel)
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(monitor),
        )
      val queue = LiveRequestQueue()
      val runner = InMemoryRunner(agent = parent)

      // A slow caller leaves tool events queued when the transfer stops the streams.
      val unused =
        runner
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.branch?.startsWith("monitor@") == true) delay(3000.milliseconds)
            if (event.content?.parts?.any { it.text == "sunny" } == true) queue.close()
          }
          .toList()

      val events =
        checkNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "u", "s"))).events
      val toolEventsAt = events.indices.filter { events[it].branch?.startsWith("monitor@") == true }
      val stopped =
        mapOf(
          "status" to
            "monitor stopped streaming when its live session ended; no more updates will arrive."
        )
      val stoppedAnswersAt =
        events.indices.filter { index ->
          events[index].functionResponses().any { it.response == stopped }
        }
      assertThat(toolEventsAt).hasSize(6)
      assertThat(stoppedAnswersAt).hasSize(6)
      assertThat(toolEventsAt.max()).isLessThan(stoppedAnswersAt.min())
    }

  @Test
  fun runLive_streamingCallInTheSameTurnAsATransfer_neverStarts(): Unit = runTest {
    var started = false
    val monitor =
      DummyTool(name = "monitor") { _, _ ->
        flow<String> {
          started = true
          awaitCancellation()
        }
      }
    // Answers from the background once the transfer is decided, while the turn is screening.
    val transferSeen = CompletableDeferred<Unit>()
    var newsStarted = false
    val news =
      nonBlockingTool("news") {
        transferSeen.await()
        flow<String> {
          newsStarted = true
          awaitCancellation()
        }
      }
    val transfer =
      FunctionCall(
        name = TRANSFER_TO_AGENT_TOOL_NAME,
        args = mapOf("agent_name" to "weather_agent"),
        id = "t1",
      )
    val monitorCall = FunctionCall(name = "monitor", args = emptyMap(), id = "c1")
    val calls =
      inputTranscription("hi", finished = true)
        .copy(
          content =
            Content(
              Role.MODEL,
              listOf(
                Part(functionCall = monitorCall),
                Part(functionCall = FunctionCall(name = "news", id = "c2")),
                Part(functionCall = transfer),
              ),
            )
        )
    val parentModel = DummyLiveModel(listOf(Respond(calls), EndStream))
    val childModel =
      DummyLiveModel(
        listOf(Respond(LlmResponse(content = modelMessage("sunny"), partial = false)), EndStream)
      )
    val child = LlmAgent(name = "weather_agent", model = childModel)
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        subAgents = listOf(child),
        tools = listOf(monitor, news),
        beforeModelCallbacks = listOf(slowScreening),
      )

    val events =
      InMemoryRunner(agent = parent)
        .runLive("u", "s", LiveRequestQueue())
        .onEach { if (it.actions.transferToAgent != null) transferSeen.complete(Unit) }
        .toList()

    assertWithMessage("a stream answered alongside a transfer should never start")
      .that(started || newsStarted)
      .isFalse()
    val transferAt = events.indexOfFirst { it.actions.transferToAgent != null }
    val newsAnswerAt = events.indexOfFirst { e -> e.functionResponses().any { it.id == "c2" } }
    assertWithMessage("the background call answered after the transfer")
      .that(newsAnswerAt)
      .isGreaterThan(transferAt)
    val heard =
      childModel.connections
        .flatMap { it.sent }
        .filterIsInstance<ContentInput>()
        .filter { input ->
          input.content.parts.any { it.functionResponse?.id in setOf("c1", "c2") }
        }
    assertWithMessage("the child heard the never-started stream").that(heard).isEmpty()
  }

  @Test
  fun runLive_backgroundCallAnswersWhileARestartedSessionTransfers_streamNeverStarts(): Unit =
    runBlocking {
      val transferSeen = CompletableDeferred<Unit>()
      var newsStarted = false
      val news =
        nonBlockingTool("news") {
          transferSeen.await()
          flow<String> {
            newsStarted = true
            awaitCancellation()
          }
        }
      val transferAfterSpeech =
        inputTranscription("hi", finished = true)
          .copy(content = modelTransferToAgentResponse("weather_agent").content)
      val parentModel =
        DummyLiveModel.perConnection(
          listOf(
            listOf(Respond(modelFunctionCallResponse("news", id = "c1")), Respond(goAway())),
            listOf(Respond(transferAfterSpeech), EndStream),
          )
        )
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(sunnyChild()),
          tools = listOf(news),
          beforeModelCallbacks = listOf(slowScreening),
        )

      val events =
        InMemoryRunner(agent = parent)
          .runLive("u", "s", LiveRequestQueue())
          .onEach { if (it.actions.transferToAgent != null) transferSeen.complete(Unit) }
          .toList()

      val transferAt = events.indexOfFirst { it.actions.transferToAgent != null }
      val answerAt = events.indexOfFirst { e -> e.functionResponses().any { it.id == "c1" } }
      assertThat(answerAt).isGreaterThan(transferAt)
      assertThat(newsStarted).isFalse()
    }

  @Test
  fun runLive_transferWithToolEventsStillQueued_deliversThemBeforeTheChildsTurn(): Unit = runTest {
    val childModel =
      DummyLiveModel(listOf(Respond(LlmResponse(content = modelMessage("sunny"), partial = false))))
    val monitor =
      DummyTool(name = "monitor") { _, args ->
        flow {
          emit(Event(content = Content(Role.MODEL, listOf(Part(text = "watching ${args["n"]}")))))
          awaitCancellation()
        }
      }
    // Distinct arguments, so no call counts as a repeat of another.
    val calls =
      (1..6).map { n -> FunctionCall(name = "monitor", args = mapOf("n" to n), id = "c$n") }
    // Each call answers from the background, on a message of its own.
    val pending = mutableSetOf<String>()
    val parentModel =
      DummyLiveModel(
        listOf(
          Respond(
            LlmResponse(content = Content(Role.MODEL, calls.map { Part(functionCall = it) }))
          ),
          AwaitSent("the pending answers") {
            if (it is ContentInput)
              it.content.parts.mapNotNullTo(pending) { p -> p.functionResponse?.id }
            pending.size == 6
          },
          Respond(modelTransferToAgentResponse("weather_agent")),
          EndStream,
        )
      )
    val child = LlmAgent(name = "weather_agent", model = childModel)
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        subAgents = listOf(child),
        tools = listOf(monitor),
      )
    val queue = LiveRequestQueue()

    val events =
      InMemoryRunner(agent = parent)
        .runLive("u", "s", queue)
        .onEach { event ->
          // A slow caller leaves tool events still queued when the transfer starts.
          if (event.branch?.startsWith("monitor@") == true) delay(3000.milliseconds)
          if (event.content?.parts?.any { it.text == "sunny" } == true) queue.close()
        }
        .toList()

    val sunny = events.indexOfFirst { e -> e.content?.parts?.any { it.text == "sunny" } == true }
    val toolEvents = events.indices.filter { events[it].branch?.startsWith("monitor@") == true }
    assertWithMessage("every tool event should reach the caller").that(toolEvents).hasSize(6)
    assertWithMessage("a parent's tool event came after the child's turn")
      .that(toolEvents.max())
      .isLessThan(sunny)
  }

  @Test
  fun runLive_transfer_runsTheChildOverItsOwnConnection(): Unit = runTest {
    val tree = handoverTree()

    val events = tree.runner.runLive("u", "s", LiveRequestQueue()).toList()

    assertWithMessage("the child should open its own live connection")
      .that(tree.childModel.connections.size)
      .isEqualTo(1)
    assertWithMessage("the child's turn should reach the caller (${events.size} events)")
      .that(events.any { it.content?.parts?.any { part -> part.text == "sunny" } == true })
      .isTrue()
    assertWithMessage("the parent should not reconnect after handing over")
      .that(tree.parentModel.connections.size)
      .isEqualTo(1)
    tree.childModel.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_transfer_doesNotAnswerTheChildsToolCallsOnTheParentsConnection(): Unit = runTest {
    // Transfer is handled around the connection so the child's answer reaches its own model.
    val tree = handoverTree()

    val unused = tree.runner.runLive("u", "s", LiveRequestQueue()).toList()

    val onParent = toolResponseNames(tree.parentModel)
    assertWithMessage("the child answers its own call")
      .that(toolResponseNames(tree.childModel))
      .isEqualTo(listOf("get_weather"))
    assertWithMessage(
        "the child's tool answer must not be sent on the parent's connection too: $onParent"
      )
      .that(onParent)
      .doesNotContain("get_weather")
    tree.childModel.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_transfer_closesTheChildsConnectionToo(): Unit = runTest {
    // Each live connection owns a pump coroutine, so an open connection keeps it running.
    val tree = handoverTree()

    val unused = tree.runner.runLive("u", "s", LiveRequestQueue()).toList()

    assertWithMessage("the parent's connection was left open")
      .that(tree.parentModel.connections.single().isClosed)
      .isTrue()
    assertWithMessage("the child's connection was left open")
      .that(tree.childModel.connections.single().isClosed)
      .isTrue()
    tree.childModel.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_transfer_givesTheChildItsOwnPersonaAndTools(): Unit = runTest {
    // After a transfer, the child opens its own connection built from its own settings.
    val tree = handoverTree()

    val unusedEvents = tree.runner.runLive("u", "s", LiveRequestQueue()).toList()

    val childRequest = tree.childModel.connectRequests.single()
    val instruction = childRequest.config.systemInstruction?.parts.orEmpty().mapNotNull { it.text }
    assertWithMessage("the child took over without its own instruction")
      .that(instruction.any { "Report the weather." in it })
      .isTrue()
    val declared =
      childRequest.config.tools?.flatMap { it.functionDeclarations.orEmpty().map { fn -> fn.name } }
    // Its own tool, plus transfer_to_agent, which lets a child with a parent hand back.
    assertWithMessage("the child took over without its own tools")
      .that(declared)
      .containsAtLeast("get_weather", "transfer_to_agent")
    tree.childModel.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_afterALiveTransfer_nextRunContinuesWithTheChild(): Unit = runTest {
    // The events a live transfer stores are what routes the next run to the child.
    val tree = handoverTree()

    val unusedFirst = tree.runner.runLive("u", "s", LiveRequestQueue()).toList()
    val unusedSecond = tree.runner.runLive("u", "s", LiveRequestQueue()).toList()

    assertWithMessage("the next run must not start at the parent")
      .that(tree.parentModel.connections.size)
      .isEqualTo(1)
    assertWithMessage("the next run should continue with the child")
      .that(tree.childModel.connections.size)
      .isEqualTo(2)
    tree.childModel.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_transferWhileAToolStreams_stopsItBeforeTheChildConnects(): Unit = runTest {
    var childConnectionsWhenStopped: Int? = null
    val childModel = DummyLiveModel(listOf(wholeText("sunny"), EndStream))
    val ticker =
      flow {
          while (true) {
            emit("tick")
            delay(50.milliseconds)
          }
        }
        .onCompletion { childConnectionsWhenStopped = childModel.connections.size }
    val model =
      DummyLiveModel(
        listOf(
          Respond(modelFunctionCallResponse("monitor", id = "c1")),
          awaitToolResponse(),
          Respond(modelTransferToAgentResponse("weather_agent")),
          EndStream,
        )
      )
    val child = LlmAgent(name = "weather_agent", model = childModel)
    val tools = listOf(DummyTool(name = "monitor") { _, _ -> ticker })
    val parent = LlmAgent(name = "router", model = model, subAgents = listOf(child), tools = tools)
    val unused = InMemoryRunner(agent = parent).runLive("u", "s", LiveRequestQueue()).toList()

    assertWithMessage("the stream should stop before the child connects")
      .that(childConnectionsWhenStopped)
      .isEqualTo(0)
    val heard = childModel.connections.flatMap { it.sent }.filterIsInstance<ContentInput>()
    assertWithMessage("the child should get no answer for the parent's call")
      .that(heard.none { it.content.parts.any { p -> p.functionResponse?.id == "c1" } })
      .isTrue()
  }

  @Test
  fun runLive_transferWhileBackgroundCallsRun_answersEachCallOnce() {
    runBlocking {
      val firstHandled = CompletableDeferred<Unit>()
      val idle = flow<String> { awaitCancellation() }
      val tools =
        listOf(
          nonBlockingTool("first") { "done" },
          nonBlockingTool("plain") {
            firstHandled.await()
            "done"
          },
          nonBlockingTool("ticker") {
            firstHandled.await()
            idle
          },
          nonBlockingTool("hang") { awaitCancellation() },
          nonBlockingTool("held") { idle },
        )
      val hold = AfterToolCallback { _, tool, _, r ->
        if (tool.name == "held") awaitCancellation() else r
      }
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val parentModel =
        DummyLiveModel(
          listOf(
            Respond(LlmResponse(content = Content(Role.MODEL, calls))),
            Respond(modelTransferToAgentResponse("weather_agent")),
            EndStream,
          )
        )
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(sunnyChild()),
          tools = tools,
          afterToolCallbacks = listOf(hold),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            if (event.functionResponses().any { it.id == "first" }) {
              firstHandled.complete(Unit)
              delay(300.milliseconds)
            }
          }
          .toList()

      val names = tools.map { it.name }
      val answers =
        runner.storedEvents().flatMap { it.functionResponses() }.filter { it.id in names }
      assertThat(answers.map { it.id to it.response.values.single() })
        .containsExactly(
          "first" to "done",
          "plain" to "done",
          "ticker" to "The function is running asynchronously and the results are pending.",
          "ticker" to
            "ticker stopped streaming when its live session ended; no more updates will arrive.",
          "hang" to "hang was stopped when its live session ended; its result will not arrive.",
          "held" to "held was stopped when its live session ended; its result will not arrive.",
        )
    }
  }

  /**
   * An agent named [name] that says "sunny" over its own connection, and that connection's model.
   */
  private fun talkingChild(name: String): Pair<LlmAgent, DummyLiveModel> {
    val model = DummyLiveModel(listOf(wholeText("sunny"), EndStream))
    return LlmAgent(name = name, model = model) to model
  }

  @Test
  fun runLive_backgroundAnswerTransfers_handsOverToTheTarget() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse("route", id = "r1")),
            awaitToolResponse(),
            // Read only by a parent that kept talking after the transfer.
            wholeText("late"),
            EndStream,
          )
        )
      val route = nonBlockingTool("route", transferTo = "weather_agent") { "routed" }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = parent)

      val events = runner.runLive("u", "s", LiveRequestQueue()).toList()

      assertThat(childModel.connections).hasSize(1)
      assertThat(events.filter { it.author == "weather_agent" }.map { it.contentText() })
        .contains("sunny")
      assertThat(events.map { it.contentText() }).doesNotContain("late")
      // The transfer's answer still reached the parent's model before it handed over.
      assertThat(toolResponseNames(parentModel)).containsExactly("route")
      // Its write ended the wait for it, which would otherwise last five seconds.
      assertThat(testScheduler.currentTime).isLessThan(5_000L)
      val transfers = runner.storedEvents().filter { it.actions.transferToAgent != null }
      assertThat(transfers.flatMap { e -> e.functionResponses().map { it.id } })
        .containsExactly("r1")
    }
  }

  @Test
  fun runLive_transferWhileTheSpeechNeverEnds_handsOverAtTheSpeechWaitBound() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel = speechCascade(listOf(listOf(transferCall("weather_agent"))))
      val parent = LlmAgent(name = "router", model = parentModel, subAgents = listOf(child))
      val runner = InMemoryRunner(agent = parent)

      val events = withTimeout(1.minutes) { runner.runLive("u", "s", userStillSpeaking()).toList() }

      assertThat(childModel.connections).hasSize(1)
      assertThat(events.filter { it.author == "weather_agent" }.map { it.contentText() })
        .contains("sunny")
      // No end of speech arrives, so only the bound stops the wait, and its answer is still sent.
      assertThat(testScheduler.currentTime).isAtLeast(SPEECH_WAIT_TIMEOUT.inWholeMilliseconds)
      assertThat(testScheduler.currentTime)
        .isLessThan((SPEECH_WAIT_TIMEOUT + 1.seconds).inWholeMilliseconds)
      assertThat(parentModel.answersSent()).containsExactly(TRANSFER_TO_AGENT_TOOL_NAME)
    }
  }

  @Test
  fun runLive_callbackTransferWhileTheUserSpeaks_doesNotEndTheWaitAtTheAgentsTurnEnd() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      // CascadeLive turns ending in a call omit turn-complete; this transfer uses a callback.
      // The turn ends after its words, while the user is still speaking.
      val parentModel = speechCascade(listOf(listOf(modelText("Transferring."))))
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          afterModelCallbacks = listOf(handOffOnTransferring()),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused = withTimeout(1.minutes) { runner.runLive("u", "s", userStillSpeaking()).toList() }

      assertThat(childModel.connections).hasSize(1)
      assertThat(testScheduler.currentTime).isAtLeast(SPEECH_WAIT_TIMEOUT.inWholeMilliseconds)
    }
  }

  @Test
  fun runLive_speechWaitBoundWhileTheFinishedSpeechIsScreened_letsTheScreeningFinish() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel = speechCascade(listOf(listOf(transferCall("weather_agent"))))
      val queue = userStillSpeaking()
      // The speech ends just before the wait limit, and its screening outlasts the limit.
      launch {
        delay(SPEECH_WAIT_TIMEOUT - 500.milliseconds)
        queue.sendRealtime(audio("what is it"))
      }
      val refusal = Content(Role.MODEL, listOf(Part(text = "not now")))
      val slowBlock = BeforeModelCallback { _, request ->
        if (request.contents.lastOrNull()?.parts?.any { it.text == "what is it" } == true) {
          delay(1.seconds)
          CallbackChoice.Break(LlmResponse(content = refusal))
        } else {
          CallbackChoice.Continue(request)
        }
      }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowBlock),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused = withTimeout(1.minutes) { runner.runLive("u", "s", queue).toList() }

      assertThat(childModel.connections).hasSize(1)
      // The wait limit did not cut screening short, so its reply was stored before the handover.
      val stored = runner.storedEvents()
      val reply = stored.indexOfFirst {
        it.content?.parts?.any { p -> p.text == "not now" } == true
      }
      assertThat(reply).isIn(0 until stored.indexOfFirst { it.author == "weather_agent" })
    }
  }

  @Test
  fun runLive_callbackTransferWhileTheSpeechNeverEnds_handsOverAtTheSpeechWaitBound() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      // The turn keeps producing speech, so it never completes.
      val parentModel = speechCascade(listOf(listOf(modelText("Transferring."))), HeldTts())
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          afterModelCallbacks = listOf(handOffOnTransferring()),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused = withTimeout(1.minutes) { runner.runLive("u", "s", userStillSpeaking()).toList() }

      assertThat(childModel.connections).hasSize(1)
      assertThat(testScheduler.currentTime).isAtLeast(SPEECH_WAIT_TIMEOUT.inWholeMilliseconds)
      assertThat(testScheduler.currentTime)
        .isLessThan((SPEECH_WAIT_TIMEOUT + 1.seconds).inWholeMilliseconds)
      assertThat(runner.storedEvents().mapNotNull { it.actions.transferToAgent })
        .containsExactly("weather_agent")
    }
  }

  @Test
  fun runLive_callbackTransferWhileTheUserSpeaks_isDroppedWhenTheFinishedSpeechIsBlocked() {
    runTest { assertBlockedSpeechDropsTheCallbackTransfer(screensPastTheBound = false) }
  }

  @Test
  fun runLive_callbackTransferWhileTheUserSpeaks_isDroppedWhenScreeningPastTheBoundBlocks() {
    runTest { assertBlockedSpeechDropsTheCallbackTransfer(screensPastTheBound = true) }
  }

  /**
   * Requests a transfer in an after-model callback while the user speaks, then blocks the finished
   * speech, screening it past [SPEECH_WAIT_TIMEOUT] when [screensPastTheBound] is true. Verifies
   * that the parent restarts without a transfer and that the child never connects.
   */
  private suspend fun assertBlockedSpeechDropsTheCallbackTransfer(screensPastTheBound: Boolean) =
    coroutineScope {
      val (child, childModel) = talkingChild("weather_agent")
      val queue = userStillSpeaking("forbidden")
      val parentModel =
        speechCascade(listOf(listOf(modelText("Transferring."))), HeldTts()) { connections ->
          // The restarted session only ends the run.
          if (connections > 1) queue.close()
        }
      val refusal = Content(Role.MODEL, listOf(Part(text = "blocked")))
      val block = BeforeModelCallback { _, request ->
        if (request.contents.lastOrNull()?.parts?.any { it.text == "forbidden" } == true) {
          if (screensPastTheBound) delay(1.seconds)
          CallbackChoice.Break(LlmResponse(content = refusal))
        } else {
          CallbackChoice.Continue(request)
        }
      }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(block),
          afterModelCallbacks = listOf(handOffOnTransferring()),
        )
      val runner = InMemoryRunner(agent = parent)
      var finished = false

      val events =
        withTimeout(1.minutes) {
          runner
            .runLive("u", "s", queue)
            .onEach { event ->
              // The user finishes the blocked sentence after the transfer is set.
              if (!finished && event.outputTranscription?.text == "Transferring.") {
                finished = true
                launch {
                  if (screensPastTheBound) delay(SPEECH_WAIT_TIMEOUT - 500.milliseconds)
                  queue.sendRealtime(audio("forbidden"))
                }
              }
            }
            .toList()
        }

      assertThat(parentModel.connections).hasSize(2)
      assertThat(childModel.connections).isEmpty()
      assertThat(events.map { it.contentText() }).contains("blocked")
      assertThat(events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(runner.storedEvents().mapNotNull { it.actions.transferToAgent }).isEmpty()
    }

  @Test
  fun runLive_backgroundTransferReleasedByTheFirstPartial_waitsForTheFinishedSpeech() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val release = CompletableDeferred<Unit>()
      val route =
        nonBlockingTool("route", transferTo = "weather_agent") {
          release.await()
          "routed"
        }
      // The model calls the tool before the user starts speaking.
      val parentModel =
        speechCascade(listOf(listOf(call("route", emptyMap(), id = "r1"))), gated = false)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio("hello"))
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused =
        withTimeout(1.minutes) {
          runner
            .runLive("u", "s", queue)
            .onEach { event ->
              // The user starts speaking after the tool call is issued.
              if (event.content?.parts?.any { it.functionCall?.name == "route" } == true) {
                queue.sendRealtime(audio("what..."))
              }
              // The background transfer finishes while the caller receives the first partial.
              if (event.inputTranscription?.text == "what") {
                release.complete(Unit)
                delay(10.milliseconds)
                launch {
                  delay(1.seconds)
                  queue.sendRealtime(audio("what is it"))
                }
              }
            }
            .toList()
        }

      assertThat(runner.storedEvents().mapNotNull { it.inputTranscription?.text })
        .contains("what is it")
      // The child's history contains the finished speech, showing the handover waited for it.
      val history = childModel.connections.single().sent.filterIsInstance<List<*>>().flatten()
      assertThat(history.filterIsInstance<Content>().flatMap { it.parts }.mapNotNull { it.text })
        .contains("what is it")
    }
  }

  @Test
  fun runLive_backgroundTransferWhileABlockingToolRuns_handsOverWithoutWaitingForIt() {
    runTest { assertBackgroundTransferSkipsTheBlockingCall(BlockingCallCase.GEMINI_LIVE) }
  }

  @Test
  fun runLive_cascadeBackgroundTransferWhileABlockingToolRuns_handsOverWithoutWaitingForIt() {
    runTest { assertBackgroundTransferSkipsTheBlockingCall(BlockingCallCase.CASCADE) }
  }

  @Test
  fun runLive_cascadeBackgroundTransferWhileTheUserSpeaksAndABlockingToolRuns_handsOverAtTheBound() {
    runTest {
      assertBackgroundTransferSkipsTheBlockingCall(BlockingCallCase.CASCADE_WHILE_SPEAKING)
    }
  }

  @Test
  fun runLive_cascadeSequentialBackgroundTransferWhileTheUserSpeaks_handsOverAtTheBound() {
    runTest {
      assertBackgroundTransferSkipsTheBlockingCall(
        BlockingCallCase.CASCADE_SEQUENTIAL_WHILE_SPEAKING
      )
    }
  }

  @Test
  fun runLive_cascadeBackgroundTransferWhileTheReplyOutlastsTheBound_cutsTheReplyFirst() {
    // 5 of the reply's 15 seconds had played, which covers "Rain" but not "Rain on".
    runTest { assertTheReplyIsCutAtTheBound(listenOnly = false, reply = "Rain") }
  }

  @Test
  fun runLive_cascadeListenOnlyTransferWhileTheReplyOutlastsTheBound_keepsItsStreamedText() {
    runTest { assertTheReplyIsCutAtTheBound(listenOnly = true, reply = "Rain ") }
  }

  @Test
  fun runLive_cascadeListenOnlyTransferDuringAnOpenActivityWithNoReply_waitsForTheActivityToEnd() {
    runTest {
      val (child, _) = talkingChild("weather_agent")
      val release = CompletableDeferred<Unit>()
      val route =
        nonBlockingTool("route", transferTo = "weather_agent") {
          release.await()
          "routed"
        }
      val parentModel =
        speechCascade(
          listOf(listOf(call("route", emptyMap(), id = "r1"))),
          tts = null,
          gated = false,
          now = { testScheduler.currentTime.milliseconds },
        )
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = parent)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio("hello"))
      var opened = false
      var transferredAt: Long? = null
      var activityEndedAt: Long? = null
      var childAt: Long? = null
      val activityEndDelay = SPOKEN_REPLY_WAIT_TIMEOUT / 2

      val unused =
        withTimeout(1.minutes) {
          runner
            .runLive("u", "s", queue)
            .onEach { event ->
              if (!opened && event.functionCalls().any { it.name == "route" }) {
                opened = true
                queue.sendActivityStart()
                // Let ActivityStart reach CascadeLiveConnection before the transfer fires.
                launch {
                  delay(50.milliseconds)
                  parentModel.connections.single().settle()
                  release.complete(Unit)
                }
              }
              if (event.actions.transferToAgent != null && transferredAt == null) {
                transferredAt = testScheduler.currentTime
                launch {
                  delay(activityEndDelay)
                  activityEndedAt = testScheduler.currentTime
                  queue.sendActivityEnd()
                }
              }
              if (event.author == "weather_agent" && childAt == null) {
                childAt = testScheduler.currentTime
              }
            }
            .toList()
        }

      assertThat(transferredAt).isNotNull()
      assertThat(activityEndedAt).isNotNull()
      assertThat(childAt).isAtLeast(activityEndedAt!!)
      assertThat(childAt!! - transferredAt!!)
        .isLessThan(SPOKEN_REPLY_WAIT_TIMEOUT.inWholeMilliseconds)
    }
  }

  /**
   * Asserts that a router whose reply outlasts the bound, without a TTS if [listenOnly], is cut
   * once the bound passes, keeping [reply] before the child.
   */
  private suspend fun TestScope.assertTheReplyIsCutAtTheBound(listenOnly: Boolean, reply: String) {
    val run = transferWhileTheReplyOutlastsTheBound(listenOnly)

    val replyAt =
      run.events.indexOfFirst {
        it.author == "router" &&
          it.outputTranscription?.finished == true &&
          it.outputTranscription.text == reply
      }
    val interruptedAt = run.events.indexOfFirst { it.author == "router" && it.interrupted }
    val childAt = run.events.indexOfFirst { it.author == "weather_agent" }
    assertThat(replyAt).isAtLeast(0)
    assertThat(interruptedAt).isGreaterThan(replyAt)
    assertThat(childAt).isGreaterThan(interruptedAt)
    assertThat(run.childAt - run.transferredAt)
      .isAtLeast(SPOKEN_REPLY_WAIT_TIMEOUT.inWholeMilliseconds)
    val stored = run.runner.storedEvents()
    val storedReplyAt = stored.indexOfFirst { it.outputTranscription?.text == reply }
    assertThat(storedReplyAt)
      .isGreaterThan(stored.indexOfFirst { it.functionResponses().isNotEmpty() })
    assertThat(storedReplyAt).isLessThan(stored.indexOfFirst { it.author == "weather_agent" })
  }

  @Test
  fun runLive_cascadeSpeechStartedLateInTheReplyWait_sharesTheReplyBound() {
    runTest {
      val run = transferWhileTheReplyOutlastsTheBound { queue ->
        // A barge-in shortly before the bound cuts the reply; its utterance never ends.
        delay(SPOKEN_REPLY_WAIT_TIMEOUT - 1.seconds)
        queue.sendActivityStart()
        queue.sendRealtime(audio("what..."))
      }

      assertThat(run.childAt - run.transferredAt)
        .isAtLeast(SPOKEN_REPLY_WAIT_TIMEOUT.inWholeMilliseconds)
      assertThat(run.childAt - run.transferredAt)
        .isLessThan((SPOKEN_REPLY_WAIT_TIMEOUT + 1.seconds).inWholeMilliseconds)
    }
  }

  /** What [transferWhileTheReplyOutlastsTheBound] observed, with virtual times in milliseconds. */
  private class OutlastingReplyRun(
    val runner: InMemoryRunner,
    val events: List<Event>,
    val transferredAt: Long,
    val childAt: Long,
  )

  /**
   * Runs a CascadeLive `router` whose `route` tool transfers to `weather_agent` and returns while
   * the router replies and then never finishes: "Rain on both." as 15 seconds of audio, or, if
   * [listenOnly], "Rain " as text alone. Runs [afterTransfer] once the transfer arrives.
   */
  private suspend fun TestScope.transferWhileTheReplyOutlastsTheBound(
    listenOnly: Boolean = false,
    afterTransfer: suspend (LiveRequestQueue) -> Unit = {},
  ): OutlastingReplyRun {
    val (child, _) = talkingChild("weather_agent")
    val tts = SingleWordGatedTts(audio = SPOKEN_REPLY_WAIT_TIMEOUT * 3)
    val releaseRoute = CompletableDeferred<Unit>()
    val route =
      nonBlockingTool("route", transferTo = "weather_agent") {
        releaseRoute.await()
        "routed"
      }
    val reply = if (listenOnly) modelText("Rain ", partial = true) else modelText("Rain on both.")
    val parentModel =
      speechCascade(
        listOf(listOf(call("route", emptyMap(), id = "r1")), listOf(reply)),
        tts = tts.takeUnless { listenOnly },
        gated = false,
        // Playback time is virtual too, so the cut finds exactly the bound's worth played.
        now = { testScheduler.currentTime.milliseconds },
        holdsTheLastTurnOpen = listenOnly,
      )
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        subAgents = listOf(child),
        tools = listOf(route),
      )
    val runner = InMemoryRunner(agent = parent)
    val queue = LiveRequestQueue()
    queue.sendRealtime(audio("hello"))
    var sentFollowUp = false
    var transferredAt: Long? = null
    var childAt: Long? = null

    val events =
      runner
        .runLive("u", "s", queue, RunConfig())
        .onEach { event ->
          if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
            sentFollowUp = true
            queue.sendRealtime(audio("and tomorrow"))
            // The route returns while the reply, which never finishes, is being spoken.
            if (!listenOnly) {
              launch {
                tts.speaking.await()
                releaseRoute.complete(Unit)
              }
            }
          }
          // Without a TTS, the route returns once the reply's first words reach the caller.
          if (listenOnly && event.outputTranscription?.text == "Rain ") releaseRoute.complete(Unit)
          if (event.actions.transferToAgent != null && transferredAt == null) {
            transferredAt = testScheduler.currentTime
            launch { afterTransfer(queue) }
          }
          if (event.author == "weather_agent" && childAt == null) {
            childAt = testScheduler.currentTime
          }
        }
        .toList()

    val transferred = assertNotNull(transferredAt)
    val childStarted = assertNotNull(childAt)
    return OutlastingReplyRun(runner, events, transferred, childStarted)
  }

  /** Scenario in which [assertBackgroundTransferSkipsTheBlockingCall] runs the parent agent. */
  private enum class BlockingCallCase {
    /** Runs on Gemini Live. */
    GEMINI_LIVE,
    /** Runs on CascadeLive with no speech pending at the handover. */
    CASCADE,
    /** Runs on CascadeLive while the user is still speaking. */
    CASCADE_WHILE_SPEAKING,
    /**
     * Runs like [CASCADE_WHILE_SPEAKING], but in sequential mode, where the blocking call first
     * waits for an earlier sequential call that is still running.
     */
    CASCADE_SEQUENTIAL_WHILE_SPEAKING,
  }

  /**
   * Tests a background transfer that arrives during a blocking call in the turn for [case]. When
   * the user is still speaking, the handover waits for the speech-wait bound; otherwise, it does
   * not wait for the call.
   */
  private suspend fun TestScope.assertBackgroundTransferSkipsTheBlockingCall(
    case: BlockingCallCase
  ) {
    val (child, childModel) = talkingChild("weather_agent")
    var blockingFinished = false
    val blocking =
      DummyTool(name = "lookup", declares = true) { _, _ ->
        delay(1.hours)
        blockingFinished = true
        "looked up"
      }
    val route = nonBlockingTool("route", transferTo = "weather_agent") { "routed" }
    // Long-running, so the next turn starts when `quick` answers while `slow` still runs.
    val slow =
      DummyTool(name = "slow", isLongRunning = true, declares = true) { _, _ ->
        // Outlasts the speech-wait bound; handover then waits for it as a call in its model turn.
        delay(SPEECH_WAIT_TIMEOUT + 500.milliseconds)
        "slow"
      }
    val quick = DummyTool(name = "quick", declares = true) { _, _ -> "quick" }
    // A model transfer call in the same turn keeps `lookup` in the turn, not the background.
    val calls =
      listOf(
        Part(functionCall = FunctionCall("route", id = "r1")),
        Part(functionCall = FunctionCall("lookup", id = "l1")),
      ) + modelTransferToAgentResponse("weather_agent").content!!.parts
    val turn = LlmResponse(content = Content(Role.MODEL, calls))
    val sequential = case == BlockingCallCase.CASCADE_SEQUENTIAL_WHILE_SPEAKING
    val speaking = sequential || case == BlockingCallCase.CASCADE_WHILE_SPEAKING
    val queue = if (speaking) userStillSpeaking() else LiveRequestQueue()
    // A final transcript starts the turn, leaving no pending speech at the handover.
    if (case == BlockingCallCase.CASCADE) queue.sendRealtime(audio("hello"))
    val parentModel =
      when (case) {
        BlockingCallCase.GEMINI_LIVE -> DummyLiveModel(listOf(Respond(turn), awaitToolResponse()))
        BlockingCallCase.CASCADE -> speechCascade(listOf(listOf(turn)), gated = false)
        BlockingCallCase.CASCADE_WHILE_SPEAKING -> speechCascade(listOf(listOf(turn)))
        BlockingCallCase.CASCADE_SEQUENTIAL_WHILE_SPEAKING -> {
          val earlier =
            Content(
              Role.MODEL,
              listOf(
                Part(functionCall = FunctionCall("quick", id = "q1")),
                Part(functionCall = FunctionCall("slow", id = "s1")),
              ),
            )
          speechCascade(listOf(listOf(LlmResponse(content = earlier)), listOf(turn)))
        }
      }
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        subAgents = listOf(child),
        tools = listOf(route, blocking, quick, slow),
      )
    val runner = InMemoryRunner(agent = parent)
    val mode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL

    val unused = runner.runLive("u", "s", queue, RunConfig(toolExecutionMode = mode)).toList()

    assertThat(childModel.connections).hasSize(1)
    // The handover did not wait for the blocking call to finish.
    assertThat(blockingFinished).isFalse()
    if (speaking) {
      // The call blocks the reader from reading speech end, so the bound applies.
      assertThat(testScheduler.currentTime).isAtLeast(SPEECH_WAIT_TIMEOUT.inWholeMilliseconds)
      assertThat(testScheduler.currentTime)
        .isLessThan((SPEECH_WAIT_TIMEOUT + 1.seconds).inWholeMilliseconds)
    } else {
      assertThat(testScheduler.currentTime).isLessThan(SPEECH_WAIT_TIMEOUT.inWholeMilliseconds)
    }
  }

  @Test
  fun runLive_backgroundSpeechWaitBoundWhileTheFinishedSpeechIsScreened_letsTheScreeningFinish() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel = speechCascade(listOf(listOf(call("route", emptyMap(), id = "r1"))))
      val route = nonBlockingTool("route", transferTo = "weather_agent") { "routed" }
      val queue = userStillSpeaking()
      // The speech ends just before the wait limit, and its screening outlasts the limit.
      launch {
        delay(SPEECH_WAIT_TIMEOUT - 500.milliseconds)
        queue.sendRealtime(audio("what is it"))
      }
      val refusal = Content(Role.MODEL, listOf(Part(text = "not now")))
      val slowBlock = BeforeModelCallback { _, request ->
        if (request.contents.lastOrNull()?.parts?.any { it.text == "what is it" } == true) {
          delay(1.seconds)
          CallbackChoice.Break(LlmResponse(content = refusal))
        } else {
          CallbackChoice.Continue(request)
        }
      }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
          beforeModelCallbacks = listOf(slowBlock),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused = withTimeout(1.minutes) { runner.runLive("u", "s", queue).toList() }

      assertThat(childModel.connections).hasSize(1)
      // The wait limit did not cut screening short, so its reply was stored before the handover.
      val stored = runner.storedEvents()
      val reply = stored.indexOfFirst {
        it.content?.parts?.any { p -> p.text == "not now" } == true
      }
      assertThat(reply).isIn(0 until stored.indexOfFirst { it.author == "weather_agent" })
    }
  }

  @Test
  fun runLive_backgroundTransferWhileTheSpeechNeverEnds_handsOverAtTheSpeechWaitBound() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel = speechCascade(listOf(listOf(call("route", emptyMap(), id = "r1"))))
      val route = nonBlockingTool("route", transferTo = "weather_agent") { "routed" }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused = withTimeout(1.minutes) { runner.runLive("u", "s", userStillSpeaking()).toList() }

      assertThat(childModel.connections).hasSize(1)
      // No end of speech arrives, so only the bound stops the wait, and the answer is still sent.
      assertThat(testScheduler.currentTime).isAtLeast(SPEECH_WAIT_TIMEOUT.inWholeMilliseconds)
      assertThat(testScheduler.currentTime)
        .isLessThan((SPEECH_WAIT_TIMEOUT + 1.seconds).inWholeMilliseconds)
      assertThat(parentModel.answersSent()).containsExactly("route")
    }
  }

  /**
   * A model that opens [delegate]'s connections unwrapped so the live flow recognizes them as
   * CascadeLive connections. It stores each connection in [connections] and reports the updated
   * count to [onConnect].
   */
  private class CascadeCapture(
    private val delegate: Model,
    private val onConnect: (connections: Int) -> Unit,
  ) : Model by delegate {
    val connections = mutableListOf<CascadeLiveConnection>()

    override suspend fun connect(request: LlmRequest): LiveConnection {
      val connection = delegate.connect(request) as CascadeLiveConnection
      connections += connection
      onConnect(connections.size)
      return connection
    }

    /** Names of the function responses recorded in the connections' conversations. */
    suspend fun answersSent(): List<String> =
      connections
        .flatMap { it.conversation() }
        .flatMap { it.parts }
        .mapNotNull { it.functionResponse?.name }
  }

  /**
   * A [CascadeLive] whose speech-to-text emits each audio chunk's text as a transcript (partial
   * when the text ends with "...") and whose model runs [turns] with [tts]. When [gated] is true,
   * each turn starts only after the first partial transcript so that the model's output follows the
   * user's unfinished speech. With [holdsTheLastTurnOpen], the last turn never ends on its own.
   */
  private fun speechCascade(
    turns: List<List<LlmResponse>>,
    tts: TextToSpeech? = FakeTts(),
    gated: Boolean = true,
    now: (() -> Duration)? = null,
    holdsTheLastTurnOpen: Boolean = false,
    onConnect: (connections: Int) -> Unit = {},
  ): CascadeCapture {
    val partialSent = CompletableDeferred<Unit>()
    val reasoner = ScriptedReasoner(turns)
    val gatedReasoner =
      object : Model by reasoner {
        override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
          if (gated) partialSent.await()
          emitAll(reasoner.generateContent(request, stream))
          if (holdsTheLastTurnOpen && reasoner.requests.size == turns.size) awaitCancellation()
        }
      }
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          val text = chunk.blob.data!!.decodeToString()
          val partial = text.endsWith("...")
          emit(SttEvent.Transcript(text.removeSuffix("..."), partial))
          if (partial) partialSent.complete(Unit)
        }
      }
    }
    val cascade =
      if (now == null) CascadeLive(gatedReasoner, stt, tts)
      else ClockedCascadeLive(gatedReasoner, stt, tts, now)
    return CascadeCapture(cascade, onConnect)
  }

  /** A queue where the user says "hello" and then starts saying [words] without finishing. */
  private fun userStillSpeaking(words: String = "what"): LiveRequestQueue {
    val queue = LiveRequestQueue()
    queue.sendRealtime(audio("hello"))
    queue.sendRealtime(audio("$words..."))
    return queue
  }

  /** The model call that transfers to [agentName]. */
  private fun transferCall(agentName: String) =
    call(TRANSFER_TO_AGENT_TOOL_NAME, mapOf("agent_name" to agentName))

  /**
   * An after-model callback that transfers to `weather_agent` when the model outputs
   * "Transferring.".
   */
  private fun handOffOnTransferring() = AfterModelCallback { context, response ->
    if (response.outputTranscription?.text == "Transferring.") {
      context.actions.transferToAgent = "weather_agent"
    }
    response
  }

  @Test
  fun runLive_backgroundTransferWhoseAnswerWriteDrops_handsOverWithoutWaiting() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel =
        DummyLiveModel.perConnection(
          listOf(
            listOf(Respond(modelFunctionCallResponse("route", id = "r1")), awaitToolResponse())
          ),
          onSend = { _, message ->
            val parts = (message as? ContentInput)?.content?.parts.orEmpty()
            if (parts.any { it.functionResponse != null }) throw connectionDrop()
          },
        )
      val route = nonBlockingTool("route", transferTo = "weather_agent") { "routed" }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val unused = InMemoryRunner(agent = parent).runLive("u", "s", LiveRequestQueue()).toList()

      assertThat(parentModel.connections).hasSize(1)
      assertThat(childModel.connections).hasSize(1)
      // Nothing waits for a write that can no longer happen.
      assertThat(testScheduler.currentTime).isLessThan(5_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferBehindADroppedWrite_handsOverWithoutWaiting() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val queue = LiveRequestQueue()
      val parentModel =
        DummyLiveModel.perConnection(
          listOf(
            listOf(Respond(modelFunctionCallResponse("route", id = "r1")), awaitToolResponse())
          ),
          onSend = { _, message ->
            val parts = (message as? ContentInput)?.content?.parts.orEmpty()
            if (parts.any { it.text == "hold on" }) {
              delay(100.milliseconds)
              throw connectionDrop()
            }
          },
        )
      val route =
        nonBlockingTool("route", transferTo = "weather_agent") {
          // Queued first, so the answer waits behind a write that then drops the connection.
          queue.sendContent(Content(Role.USER, listOf(Part(text = "hold on"))))
          "routed"
        }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val unused = InMemoryRunner(agent = parent).runLive("u", "s", queue).toList()

      assertThat(parentModel.connections).hasSize(1)
      assertThat(childModel.connections).hasSize(1)
      // The parent never wrote the answer, and the child must not get it instead.
      assertThat(toolResponseNames(childModel)).isEmpty()
      // The drop ended the wait for the answer's write, which would otherwise last five seconds.
      assertThat(testScheduler.currentTime).isLessThan(5_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferBehindASlowWrite_stillSendsItsAnswer() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val queue = LiveRequestQueue()
      val parentModel =
        DummyLiveModel.perConnection(
          listOf(
            listOf(Respond(modelFunctionCallResponse("route", id = "r1")), awaitToolResponse())
          ),
          onSend = { _, message ->
            val parts = (message as? ContentInput)?.content?.parts.orEmpty()
            if (parts.any { it.text == "hold on" }) delay(100.milliseconds)
          },
        )
      val route =
        nonBlockingTool("route", transferTo = "weather_agent") {
          // Queued first, so the answer is still queued when the other calls are stopped.
          queue.sendContent(Content(Role.USER, listOf(Part(text = "hold on"))))
          "routed"
        }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val unused = InMemoryRunner(agent = parent).runLive("u", "s", queue).toList()

      assertThat(childModel.connections).hasSize(1)
      assertThat(toolResponseNames(parentModel)).containsExactly("route")
      assertThat(toolResponseNames(childModel)).isEmpty()
      assertThat(testScheduler.currentTime).isLessThan(5_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferWhileTheModelKeepsTalking_stillSendsItsAnswer() {
    runTest {
      val (child, childModel) = talkingChild("weather_agent")
      val queue = LiveRequestQueue()
      val parentModel =
        DummyLiveModel.perConnection(
          listOf(
            listOf(
              Respond(modelFunctionCallResponse("route", id = "r1")),
              AwaitSent("hold on") { message ->
                (message as? ContentInput)?.content?.parts.orEmpty().any { it.text == "hold on" }
              },
              wholeText("late"),
              EndStream,
            )
          ),
          onSend = { _, message ->
            val parts = (message as? ContentInput)?.content?.parts.orEmpty()
            if (parts.any { it.text == "hold on" }) delay(100.milliseconds)
          },
        )
      val route =
        nonBlockingTool("route", transferTo = "weather_agent") {
          queue.sendContent(Content(Role.USER, listOf(Part(text = "hold on"))))
          "routed"
        }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )

      // Holding the answer's event lets the reading end on its own, so the stop after it runs.
      val unused =
        InMemoryRunner(agent = parent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "r1" }) delay(10.milliseconds)
          }
          .toList()

      assertThat(childModel.connections).hasSize(1)
      assertThat(toolResponseNames(parentModel)).containsExactly("route")
      assertThat(testScheduler.currentTime).isLessThan(5_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferWhileTheModelSpeaks_handsOverOnceTheReplyEnds() {
    runTest {
      val run = backgroundAnswerMidReply(rest = replyEnd())

      run.assertReplyKeptBeforeTheHandover("Rain on both days.", cut = false)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTaskCompletedWhileTheModelSpeaks_endsTheStepOnceTheReplyEnds() {
    runTest {
      val run = backgroundAnswerMidReply(rest = replyEnd(), taskCompleted = true)

      run.assertReplyKeptBeforeTheHandover("Rain on both days.", cut = false)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferBeforeTheModelSpeaks_handsOverAtOnce() {
    runTest {
      val run = backgroundAnswerMidReply(rest = replyEnd(), spokenFirst = false)

      // No reply had started, so nothing holds the handover and nothing is cut.
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
      val router = run.events.filter { it.author == "router" }
      assertThat(router.mapNotNull { it.outputTranscription }).isEmpty()
      assertThat(router.filter { it.interrupted }).isEmpty()
    }
  }

  @Test
  fun runLive_backgroundTransferWhileTheReplyOutlastsTheBound_cutsTheReplyAtTheBound() {
    runTest {
      // The reply never ends, so only the bound ends the wait.
      val run = backgroundAnswerMidReply(rest = emptyList())

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      assertThat(run.handedOverAt - run.answeredAt)
        .isAtLeast(SPOKEN_REPLY_WAIT_TIMEOUT.inWholeMilliseconds)
      assertThat(run.handedOverAt - run.answeredAt)
        .isLessThan((SPOKEN_REPLY_WAIT_TIMEOUT + 1.seconds).inWholeMilliseconds)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenTheUserBargesInMidReply_handsOverAtTheBargeIn() {
    runTest {
      val bargeIn =
        listOf(
          outputTranscriptionStep("Rain on", finished = true),
          Respond(LlmResponse(interrupted = true)),
        )
      val run = backgroundAnswerMidReply(rest = bargeIn)

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenABargeInCutsAudioOff_keepsTheWordsThatFollowIt() {
    runTest {
      // The connection sends the cut-off audio with the interruption, then the finished words.
      val rest = listOf(Respond(cutOffAudio()), outputTranscriptionStep("Rain on", finished = true))
      val run = backgroundAnswerMidReply(rest = rest)

      val words = { e: Event ->
        e.author == "router" &&
          e.outputTranscription?.let { it.finished == true && it.text == "Rain on" } == true
      }
      assertThat(run.events.count(words)).isEqualTo(1)
      assertThat(run.runner.storedEvents().count(words)).isEqualTo(1)
      assertThat(run.events.count { it.author == "router" && it.interrupted }).isEqualTo(1)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenTheWordsAfterACutOffNeverCome_keepsTheWordsSent() {
    runTest {
      // The finished copy never follows the cut-off audio, so the bound ends the wait.
      val run = backgroundAnswerMidReply(rest = listOf(Respond(cutOffAudio())))

      val words = { e: Event ->
        e.author == "router" &&
          e.outputTranscription?.let { it.finished == true && it.text == "Rain on" } == true
      }
      assertThat(run.runner.storedEvents().count(words)).isEqualTo(1)
      assertThat(run.events.count { it.author == "router" && it.interrupted }).isEqualTo(1)
      assertThat(run.handedOverAt - run.answeredAt)
        .isAtLeast(SPOKEN_REPLY_WAIT_TIMEOUT.inWholeMilliseconds)
    }
  }

  @Test
  fun runLive_backgroundTransferCutAfterACutOffAndALateChunk_keepsAllWordsSent() {
    runTest {
      // A chunk follows the cut-off audio; the caller is still handling it at the bound.
      val late = outputTranscriptionStep(" both", finished = false)
      val run =
        backgroundAnswerMidReply(
          rest = listOf(Respond(cutOffAudio()), late),
          slowOn = { it.outputTranscription?.text == " both" },
        )

      val words = { e: Event ->
        e.author == "router" &&
          e.outputTranscription?.let { it.finished == true && it.text == "Rain on both" } == true
      }
      assertThat(run.runner.storedEvents().count(words)).isEqualTo(1)
      assertThat(run.events.count { it.author == "router" && it.interrupted }).isEqualTo(1)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenACutOffReplyEndsAtOnce_handsOverAtOnce() {
    runTest {
      val finished = Transcription("Rain on", finished = true)
      val rests =
        listOf(
          listOf(Respond(cutOffAudio()), Respond(LlmResponse(interrupted = true))),
          listOf(Respond(cutOffAudio()), turnCompleteStep()),
          listOf(Respond(cutOffAudio()), Respond(modelFunctionCallResponse("lookup", id = "l1"))),
          // The cut-off audio carries its finished words, so none follow it.
          listOf(Respond(cutOffAudio().copy(outputTranscription = finished))),
        )
      for ((i, rest) in rests.withIndex()) {
        val run = backgroundAnswerMidReply(rest = rest)

        assertWithMessage("case $i").that(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
      }
    }
  }

  @Test
  fun runLive_backgroundTransferWhenTheConnectionDropsMidReply_keepsTheWordsAndHandsOver() {
    runTest {
      val run = backgroundAnswerMidReply(rest = listOf(Fail(connectionDrop())))

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferCutByADropAsTheBoundPasses_keepsTheInterruption() {
    runTest {
      val run =
        backgroundAnswerMidReply(
          rest = listOf(Fail(connectionDrop())),
          slowOn = { it.outputTranscription?.finished == true },
        )

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenAGoAwayArrivesMidReply_handsOverAtTheGoAway() {
    runTest {
      val run = backgroundAnswerMidReply(rest = listOf(Respond(goAway(timeLeft = 5.seconds))))

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferCutWhileACallbackScreensTheReply_storesOnlyScreenedWords() {
    runTest {
      // The callback is still screening the second chunk when the bound cuts the reply.
      val slow = AfterModelCallback { _, response ->
        if (response.outputTranscription?.text?.contains("both") == true) delay(1.hours)
        response
      }
      val rest = listOf(audioFrame(), outputTranscriptionStep(" both days.", finished = false))
      val run = backgroundAnswerMidReply(rest = rest, afterModel = slow)

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      val stored = run.runner.storedEvents()
      assertThat(stored.filter { it.outputTranscription?.text?.contains("both") == true }).isEmpty()
    }
  }

  @Test
  fun runLive_backgroundTransferCutWhileTheCallerHandlesFinishedWords_keepsThemOnce() {
    runTest {
      // The caller is still handling the finished words when the bound cuts the reply.
      val run =
        backgroundAnswerMidReply(
          rest = listOf(outputTranscriptionStep("Rain on", finished = true)),
          slowOn = { it.outputTranscription?.finished == true },
        )

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
    }
  }

  @Test
  fun runLive_backgroundTransferCutWhileFinishedWordsWaitForTheUser_keepsThemOnce() {
    runTest {
      // The user's unfinished speech holds the finished words until the bound cuts the reply.
      val rest =
        listOf(
          Respond(inputTranscription("When", finished = false)),
          outputTranscriptionStep("Rain on", finished = true),
        )
      val run = backgroundAnswerMidReply(rest = rest)

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
    }
  }

  @Test
  fun runLive_backgroundTransferDuringATextReply_handsOverAtOnce() {
    runTest {
      // Only a spoken reply holds the handover, so this one never ending does not delay it.
      val run = backgroundAnswerMidReply(rest = emptyList(), textReply = true)

      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
      assertThat(run.events.filter { it.author == "router" && it.interrupted }).isEmpty()
    }
  }

  @Test
  fun runLive_backgroundTransferRightAfterAGoAwayMidReply_handsOverWithoutWaiting() {
    runTest {
      // The go-away's drain bounds the reply, so the handover cuts it at once.
      val run =
        backgroundAnswerMidReply(
          rest = emptyList(),
          beforeAnswer = listOf(Respond(goAway(timeLeft = 5.seconds))),
          answerAfter = 100.milliseconds,
        )

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferDuringAGoAwayDrainMidReply_handsOverWithoutWaiting() {
    runTest {
      // The reply goes on in the drain, which bounds it, so the handover cuts it at once.
      val run =
        backgroundAnswerMidReply(
          rest = emptyList(),
          beforeAnswer = listOf(Respond(goAway(timeLeft = 5.seconds)), audioFrame()),
          answerAfter = 100.milliseconds,
        )

      run.assertReplyKeptBeforeTheHandover("Rain on", cut = true)
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferDuringAGoAwayDrainOfAnAudioOnlyReply_cutsIt() {
    runTest {
      // No transcript comes with the audio, so the cut keeps no words, only the interruption.
      val audio = listOf(audioFrame(), Respond(goAway(timeLeft = 5.seconds)), audioFrame())
      val run =
        backgroundAnswerMidReply(
          rest = emptyList(),
          spokenFirst = false,
          beforeAnswer = audio,
          answerAfter = 100.milliseconds,
        )

      val router = run.events.filter { it.author == "router" }
      assertThat(router.mapNotNull { it.outputTranscription }).isEmpty()
      assertThat(router.count { it.interrupted }).isEqualTo(1)
      val cutAt = run.events.indexOfFirst { it.author == "router" && it.interrupted }
      assertThat(cutAt).isLessThan(run.events.indexOfFirst { it.author == "weather_agent" })
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferAfterTheReplyEndsInAGoAwayDrain_cutsNothing() {
    runTest {
      // With resumption, the drain waits for a handle after the turn, so the reply ended first.
      val live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1"))
      val run =
        backgroundAnswerMidReply(
          rest = emptyList(),
          beforeAnswer = listOf(Respond(goAway(timeLeft = 5.seconds)), turnCompleteStep()),
          answerAfter = 100.milliseconds,
          runConfig = RunConfig(live = live),
        )

      assertThat(run.events.filter { it.author == "router" && it.interrupted }).isEmpty()
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenTheReplyCallsATool_handsOverWithoutRunningIt() {
    runTest {
      var lookedUp = false
      val lookup = DummyTool("lookup", declares = true) { _, _ -> "found".also { lookedUp = true } }
      val rest =
        listOf(
          outputTranscriptionStep("Rain on", finished = true),
          Respond(modelFunctionCallResponse("lookup", id = "l1")),
        )
      val run = backgroundAnswerMidReply(rest = rest, otherTools = listOf(lookup))

      // The call ends the reply; the handover is decided, so its tool never runs.
      run.assertReplyKeptBeforeTheHandover("Rain on", cut = false)
      assertThat(lookedUp).isFalse()
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferWhenACallbackBlocksTheReply_storesNoneOfIt() {
    runTest {
      val refusal = Content(Role.MODEL, listOf(Part(text = "not now")))
      val block = AfterModelCallback { _, response ->
        if (response.outputTranscription?.text?.contains("both") == true) {
          LlmResponse(content = refusal)
        } else {
          response
        }
      }
      val rest = listOf(audioFrame(), outputTranscriptionStep(" both days.", finished = false))
      val run = backgroundAnswerMidReply(rest = rest, afterModel = block)

      // The block ends the reply, so the handover goes with the refusal and no blocked words.
      val stored = run.runner.storedEvents()
      assertThat(stored.filter { it.author == "router" && it.outputTranscription != null })
        .isEmpty()
      assertThat(stored.count { it.content?.parts?.any { p -> p.text == "not now" } == true })
        .isEqualTo(1)
      assertThat(run.events.filter { it.author == "router" && it.interrupted }).isEmpty()
      assertThat(run.handedOverAt - run.answeredAt).isLessThan(1_000L)
    }
  }

  /** The rest of a Gemini Live reply that started with "Rain on": more audio, then its end. */
  private fun replyEnd(): List<DummyLiveStep> =
    listOf(
      audioFrame(),
      outputTranscriptionStep(" both days.", finished = false),
      outputTranscriptionStep("Rain on both days.", finished = true),
      turnCompleteStep(),
    )

  /** Model audio cut off by a barge-in, which comes before the finished copy of its words. */
  private fun cutOffAudio(): LlmResponse =
    (audioFrame() as Respond).response.copy(interrupted = true)

  /** What [backgroundAnswerMidReply] observed, with virtual times in milliseconds. */
  private class MidReplyRun(
    val runner: InMemoryRunner,
    val events: List<Event>,
    val answeredAt: Long,
    val handedOverAt: Long,
  ) {
    /**
     * Asserts that the router's finished reply [heard] was emitted and stored after the background
     * answer and before `weather_agent`'s turn, followed by an interruption only if it was [cut].
     */
    suspend fun assertReplyKeptBeforeTheHandover(heard: String, cut: Boolean) {
      val heardAt = events.indexOfFirst { it.author == "router" && it.isFinishedSpeech(heard) }
      val cutAt = events.indexOfFirst { it.author == "router" && it.interrupted }
      val childAt = events.indexOfFirst { it.author == "weather_agent" }
      assertThat(heardAt).isIn(0 until childAt)
      if (cut) assertThat(cutAt).isIn(heardAt + 1 until childAt)
      else assertThat(cutAt).isEqualTo(-1)
      // Kept once: neither the words nor the cut goes out twice.
      assertThat(events.count { it.author == "router" && it.isFinishedSpeech(heard) }).isEqualTo(1)
      assertThat(events.count { it.author == "router" && it.interrupted })
        .isEqualTo(if (cut) 1 else 0)
      val stored = runner.storedEvents()
      assertThat(stored.count { it.author == "router" && it.isFinishedSpeech(heard) }).isEqualTo(1)
      val answerAt = stored.indexOfFirst { e -> e.functionResponses().any { it.id == "r1" } }
      val storedAt = stored.indexOfFirst { it.author == "router" && it.isFinishedSpeech(heard) }
      assertThat(answerAt).isAtLeast(0)
      assertThat(storedAt)
        .isIn(answerAt + 1 until stored.indexOfFirst { it.author == "weather_agent" })
    }

    private fun Event.isFinishedSpeech(text: String) =
      outputTranscription?.let { it.finished == true && it.text == text } == true
  }

  /**
   * Runs a Gemini Live `router` whose background call answers mid-reply, and reports what the run
   * emitted and when the handover went.
   *
   * @param rest the reply after the answer; the connection stays open once it ends.
   * @param taskCompleted ends the router's step in a sequence instead of transferring.
   * @param spokenFirst answers once the router starts saying "Rain on"; otherwise before it speaks.
   * @param otherTools more tools for the router.
   * @param afterModel an after-model callback for the router.
   * @param beforeAnswer steps read before the answer.
   * @param answerAfter how long after the reply starts the answer comes.
   * @param textReply starts the reply with text instead of audio.
   * @param slowOn events the caller takes longer than the wait's bound to handle.
   * @param runConfig the run's configuration.
   */
  private suspend fun TestScope.backgroundAnswerMidReply(
    rest: List<DummyLiveStep>,
    taskCompleted: Boolean = false,
    spokenFirst: Boolean = true,
    otherTools: List<BaseTool> = emptyList(),
    afterModel: AfterModelCallback? = null,
    beforeAnswer: List<DummyLiveStep> = emptyList(),
    answerAfter: Duration = Duration.ZERO,
    textReply: Boolean = false,
    slowOn: (Event) -> Boolean = { false },
    runConfig: RunConfig = RunConfig(),
  ): MidReplyRun {
    val child =
      LlmAgent(
        name = "weather_agent",
        description = "A sequential step.",
        model = DummyLiveModel(listOf(wholeText("sunny"), EndStream)),
      )
    val answer = CompletableDeferred<Unit>()
    val tool =
      if (taskCompleted) {
        nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
          answer.await()
          "done"
        }
      } else {
        nonBlockingTool("route", transferTo = "weather_agent") {
          answer.await()
          "routed"
        }
      }
    val textStart = LlmResponse(content = Content(Role.MODEL, listOf(Part(text = "Rain on"))))
    val replyStart =
      when {
        !spokenFirst -> emptyList()
        textReply -> listOf(Respond(textStart.copy(partial = true)))
        else -> listOf(audioFrame(), outputTranscriptionStep("Rain on", finished = false))
      }
    val script =
      listOf(Respond(modelFunctionCallResponse(tool.name, id = "r1"))) +
        replyStart +
        beforeAnswer +
        awaitToolResponse() +
        rest +
        EndStream
    val router =
      LlmAgent(
        name = "router",
        description = "A sequential step.",
        model = openAfterScript(DummyLiveModel(script)),
        subAgents = if (taskCompleted) emptyList() else listOf(child),
        tools = listOf(tool) + otherTools,
        afterModelCallbacks = listOfNotNull(afterModel),
      )
    val agent =
      if (taskCompleted) SequentialAgent(name = "sequence", subAgents = listOf(router, child))
      else router
    val runner = InMemoryRunner(agent = agent)
    var answeredAt: Long? = null
    var handedOverAt: Long? = null

    val events =
      runner
        .runLive("u", "s", LiveRequestQueue(), runConfig)
        .onEach { event ->
          if (slowOn(event)) delay(SPOKEN_REPLY_WAIT_TIMEOUT + 1.seconds)
          val replyStarted =
            event.outputTranscription?.text == "Rain on" || event.contentText() == "Rain on"
          if (replyStarted || (!spokenFirst && event.functionCalls().isNotEmpty())) {
            backgroundScope.launch {
              delay(answerAfter)
              answer.complete(Unit)
            }
          }
          if (answeredAt == null && event.functionResponses().any { it.id == "r1" }) {
            answeredAt = testScheduler.currentTime
          }
          if (handedOverAt == null && event.author == "weather_agent") {
            handedOverAt = testScheduler.currentTime
          }
        }
        .toList()

    return MidReplyRun(runner, events, assertNotNull(answeredAt), assertNotNull(handedOverAt))
  }

  /** [model], whose connections stay open once their script ends, like a reply that never ends. */
  private fun openAfterScript(model: DummyLiveModel): Model =
    object : Model by model {
      override suspend fun connect(request: LlmRequest): LiveConnection {
        val connection = model.connect(request)
        val closed = CompletableDeferred<Unit>()
        return object : LiveConnection by connection {
          override fun receive() = flow {
            var turnEnded = false
            connection.receive().collect { response ->
              turnEnded = response.turnComplete == true
              emit(response)
            }
            // A turn's end ends the collection; a script's end waits for the close instead.
            if (!turnEnded) closed.await()
          }

          override suspend fun closeSession() {
            closed.complete(Unit)
            connection.closeSession()
          }
        }
      }
    }

  @Test
  fun runLive_backgroundTransferDuringAGoAwayDrain_handsOverWithoutWaiting() {
    runTest {
      // The drain stopped the parent's writes, so its answer goes out on neither connection.
      val (child, childModel) = talkingChild("weather_agent")
      val parentModel =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse("route", id = "r1")),
            Respond(LlmResponse(content = modelMessage("checking"))),
            Respond(goAway(timeLeft = 5.seconds)),
            awaitToolResponse(),
          )
        )
      val route =
        nonBlockingTool("route", transferTo = "weather_agent") {
          delay(100.milliseconds)
          "routed"
        }
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val events = InMemoryRunner(agent = parent).runLive("u", "s", LiveRequestQueue()).toList()

      assertThat(parentModel.connections).hasSize(1)
      assertThat(toolResponseNames(parentModel)).isEmpty()
      assertThat(childModel.connections).hasSize(1)
      assertThat(toolResponseNames(childModel)).isEmpty()
      assertThat(events.filter { it.author == "weather_agent" }.map { it.contentText() })
        .contains("sunny")
      // The reply was text, not audio, so the handover cuts nothing.
      assertThat(events.filter { it.author == "router" && it.interrupted }).isEmpty()
      // The handover went at the answer, with no wait or pause inside the drain's four seconds.
      assertThat(testScheduler.currentTime).isLessThan(200L)
    }
  }

  @Test
  fun runLive_twoBackgroundAnswersTransfer_handsOverToTheFirstOnly() {
    runTest {
      val (weather, weatherModel) = talkingChild("weather_agent")
      val (news, newsModel) = talkingChild("news_agent")
      val tools =
        listOf(
          nonBlockingTool("route_weather", transferTo = "weather_agent") { "routed" },
          nonBlockingTool("route_news", transferTo = "news_agent") { "routed" },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val parentModel =
        DummyLiveModel(
          listOf(
            Respond(LlmResponse(content = Content(Role.MODEL, calls))),
            awaitToolResponse(),
            EndStream,
          )
        )
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(weather, news),
          tools = tools,
        )
      val runner = InMemoryRunner(agent = parent)

      val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

      assertThat(weatherModel.connections).hasSize(1)
      assertThat(newsModel.connections).isEmpty()
      // The losing answer is kept, without a transfer that never happened, and no model hears it.
      val losing =
        runner.storedEvents().single { e -> e.functionResponses().any { it.id == "route_news" } }
      assertThat(losing.actions.transferToAgent).isNull()
      assertThat(losing.functionResponses().single().response)
        .isEqualTo(mapOf("result" to "routed"))
      assertThat(toolResponseNames(parentModel)).containsExactly("route_weather")
    }
  }

  @Test
  fun runLive_backgroundAnswerTransfersAfterTheModelsTransfer_keepsTheModelsTarget() {
    runTest {
      val (weather, weatherModel) = talkingChild("weather_agent")
      val (news, newsModel) = talkingChild("news_agent")
      val modelTransferSeen = CompletableDeferred<Unit>()
      val route =
        nonBlockingTool("route", transferTo = "news_agent") {
          modelTransferSeen.await()
          "routed"
        }
      val calls =
        Content(
          Role.MODEL,
          listOf(
            Part(functionCall = FunctionCall("route", id = "r1")),
            Part(
              functionCall =
                FunctionCall(
                  TRANSFER_TO_AGENT_TOOL_NAME,
                  mapOf("agent_name" to "weather_agent"),
                  id = "t1",
                )
            ),
          ),
        )
      val parentModel = DummyLiveModel(listOf(Respond(LlmResponse(content = calls)), EndStream))
      val parent =
        LlmAgent(
          name = "router",
          model = parentModel,
          subAgents = listOf(weather, news),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = parent)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            if (event.functionResponses().any { it.id == "t1" }) modelTransferSeen.complete(Unit)
          }
          .toList()

      assertThat(weatherModel.connections).hasSize(1)
      assertThat(newsModel.connections).isEmpty()
      val losing = runner.storedEvents().single { e -> e.functionResponses().any { it.id == "r1" } }
      assertThat(losing.actions.transferToAgent).isNull()
      assertThat(losing.functionResponses().single().response)
        .isEqualTo(mapOf("result" to "routed"))
      assertThat(toolResponseNames(parentModel)).containsExactly(TRANSFER_TO_AGENT_TOOL_NAME)
    }
  }

  @Test
  fun runLive_callbackTransferBeforeAToolTransfer_handsOverToTheFirst(): Unit = runTest {
    val (weather, weatherModel) = talkingChild("weather_agent")
    val (news, newsModel) = talkingChild("news_agent")
    // Screening the speech beside the call hands over on the call's event, before its answer.
    val handOff = AfterModelCallback { context, response ->
      context.actions.transferToAgent = "weather_agent"
      response
    }
    val speakingCall =
      modelTransferToAgentResponse("news_agent")
        .copy(outputTranscription = Transcription(text = "Transferring.", finished = false))
    val parentModel = DummyLiveModel(listOf(Respond(speakingCall), EndStream))
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        subAgents = listOf(weather, news),
        afterModelCallbacks = listOf(handOff),
      )
    val runner = InMemoryRunner(agent = parent)

    val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

    assertThat(weatherModel.connections).hasSize(1)
    assertThat(newsModel.connections).isEmpty()
    val transfers = runner.storedEvents().mapNotNull { it.actions.transferToAgent }
    assertThat(transfers).containsExactly("weather_agent")
    // The losing transfer's answer reaches no model.
    assertThat(toolResponseNames(parentModel)).isEmpty()
  }

  @Test
  fun runLive_backgroundAnswerToTaskCompleted_endsTheStepAfterItsPause() {
    runTest {
      val step2Model = DummyLiveModel(listOf(wholeText("sunny"), EndStream))
      val step1Model =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse(TASK_COMPLETED_TOOL_NAME, id = "tc1")),
            awaitToolResponse(),
            // Read only by a step that kept talking after its task_completed answer.
            wholeText("late"),
            EndStream,
          )
        )
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(
              LlmAgent(
                name = "step1",
                description = "A sequential step.",
                model = step1Model,
                tools = listOf(nonBlockingTool(TASK_COMPLETED_TOOL_NAME) { "done" }),
              ),
              LlmAgent(name = "step2", description = "A sequential step.", model = step2Model),
            ),
        )

      val events = InMemoryRunner(agent = sequence).runLive("u", "s", LiveRequestQueue()).toList()

      assertThat(events.map { it.contentText() }).doesNotContain("late")
      assertThat(step2Model.connections).hasSize(1)
      // The answer reached the step's model, and the step paused before the next one connected.
      assertThat(toolResponseNames(step1Model)).containsExactly(TASK_COMPLETED_TOOL_NAME)
      assertThat(testScheduler.currentTime).isAtLeast(100L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTaskCompletedBeforeABackgroundTransfer_endsWithoutTheTransfer(): Unit =
    runTest {
      val (weather, weatherModel) = talkingChild("weather_agent")
      val taskCompletedSeen = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool(TASK_COMPLETED_TOOL_NAME) { "done" },
          nonBlockingTool("route", transferTo = "weather_agent") {
            taskCompletedSeen.await()
            // Halfway through the 100 ms pause that follows the task_completed answer.
            delay(50.milliseconds)
            "routed"
          },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val parentModel =
        DummyLiveModel(listOf(Respond(LlmResponse(content = Content(Role.MODEL, calls)))))
      val parent =
        LlmAgent(name = "router", model = parentModel, subAgents = listOf(weather), tools = tools)
      val runner = InMemoryRunner(agent = parent)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            if (event.functionResponses().any { it.name == TASK_COMPLETED_TOOL_NAME }) {
              taskCompletedSeen.complete(Unit)
            }
          }
          .toList()

      // The first answer wins; the transfer that lands in its pause is kept, without its transfer.
      assertThat(weatherModel.connections).isEmpty()
      val losing =
        runner.storedEvents().single { e -> e.functionResponses().any { it.id == "route" } }
      assertThat(losing.actions.transferToAgent).isNull()
      assertThat(losing.functionResponses().single().response)
        .isEqualTo(mapOf("result" to "routed"))
      assertThat(toolResponseNames(parentModel)).containsExactly(TASK_COMPLETED_TOOL_NAME)
    }

  @Test
  fun runLive_callFinishingDuringTheTaskCompletedPause_storesItsAnswer() {
    runTest {
      val taskCompletedSeen = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          taskCompletedSeen.await()
          // Halfway through the 100 ms pause that follows the task_completed answer.
          delay(50.milliseconds)
          "found"
        }
      val model =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse("lookup", id = "l1")),
            Respond(modelFunctionCallResponse(TASK_COMPLETED_TOOL_NAME, id = "tc1")),
          )
        )
      val taskCompleted = DummyTool(TASK_COMPLETED_TOOL_NAME, onRun = { _, _ -> "done" })
      val agent = LlmAgent(name = "agent", model = model, tools = listOf(lookup, taskCompleted))
      val runner = InMemoryRunner(agent = agent)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            if (event.functionResponses().any { it.id == "tc1" }) taskCompletedSeen.complete(Unit)
          }
          .toList()

      // The run ended by itself, and the late answer is stored after the one that ended it.
      val answers =
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.name to it.response }
      assertThat(answers)
        .containsExactly(
          TASK_COMPLETED_TOOL_NAME to mapOf("result" to "done"),
          "lookup" to mapOf("result" to "found"),
        )
        .inOrder()
      // The model stopped being read at task_completed, so it never hears the late answer.
      assertThat(toolResponseNames(model)).containsExactly(TASK_COMPLETED_TOOL_NAME)
    }
  }

  @Test
  fun runLive_handoverTurnsBackgroundCalls_finishAndStoreTheirStateFirst() = runTest {
    val transfer =
      FunctionCall(TRANSFER_TO_AGENT_TOOL_NAME, mapOf("agent_name" to "weather_agent"), id = "t1")
    val done = FunctionCall(TASK_COMPLETED_TOOL_NAME, id = "t1")
    val save = FunctionCall("save_order", id = "o1")
    val check = FunctionCall("check", id = "c1")
    // Each turn's messages: a call beside or before its handover, non-blocking, before a tool's
    // own transfer, or before a sequential call that the handover keeps in the turn.
    val turns =
      listOf(
        listOf(listOf(save, transfer)),
        listOf(listOf(save, done)),
        listOf(listOf(FunctionCall("notify", id = "n1"), transfer)),
        listOf(listOf(save), listOf(transfer)),
        listOf(listOf(save), listOf(done)),
        listOf(listOf(save, FunctionCall("route", id = "t1"))),
        listOf(listOf(save), listOf(check, transfer)),
      )
    for (messages in turns) {
      val log = mutableListOf<String>()
      val tools =
        listOf(
          DummyTool("save_order", declares = true) { ctx, _ ->
            delay(1500.milliseconds)
            ctx.actions.stateDelta["order_saved"] = true
            "save_order".also { log += it }
          },
          nonBlockingTool("notify") {
            delay(1500.milliseconds)
            "notify".also { log += it }
          },
          DummyTool("check", declares = true) { _, _ -> "check".also { log += it } },
          DummyTool("route", declares = true) { ctx, _ ->
            ctx.actions.transferToAgent = "weather_agent"
            "routed"
          },
          DummyTool(TASK_COMPLETED_TOOL_NAME, onRun = { _, _ -> "done" }),
        )
      val responses = messages.map { calls ->
        Respond(LlmResponse(content = Content(Role.MODEL, calls.map { Part(functionCall = it) })))
      }
      val model = DummyLiveModel(responses + EndStream)
      val agent = LlmAgent("router", model, subAgents = listOf(sunnyChild()), tools = tools)
      val sequential = check in messages.flatten()
      val mode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL
      val runner = InMemoryRunner(agent = agent)

      val unused =
        runner.runLive("u", "s", LiveRequestQueue(), RunConfig(toolExecutionMode = mode)).toList()

      // Each call ran to the end, in order, and its answer and state change were stored.
      val ran = messages.flatten().filter { it.id != "t1" }
      assertWithMessage("$messages")
        .that(log)
        .containsExactlyElementsIn(ran.map { it.name })
        .inOrder()
      val answers = runner.storedEvents().flatMap { it.functionResponses() }
      assertWithMessage("$messages")
        .that(answers.filter { it.id != "t1" }.map { it.id to it.response["result"] })
        .containsExactlyElementsIn(ran.map { it.id to it.name })
        .inOrder()
      val state = runner.sessionService.getSession(SessionKey(runner.appName, "u", "s"))?.state
      assertThat(state?.get("order_saved")).isEqualTo(true.takeIf { save in ran })
    }
  }

  /** [model], whose connections split mixed content with the answers last. */
  private fun sendingAnswersLast(model: DummyLiveModel): Model =
    object : Model by model {
      override suspend fun connect(request: LlmRequest): LiveConnection {
        val connection = model.connect(request)
        return object : LiveConnection by connection, SentMessageCount {
          override var sentMessages = 0L
            private set

          override val reportsConsumedIndex = false

          override fun sendsAnswersLast(content: Content) = true

          override suspend fun sendContent(content: Content, partial: Boolean) {
            connection.sendContent(content, partial)
            val answers = content.parts.count { it.functionResponse != null }
            sentMessages += if (answers in 1 until content.parts.size) 2 else 1
          }
        }
      }
    }

  @Test
  fun runLive_mixedContentSentAnswersLastBeforeTransfer_awaitsSameTurnBackgroundCall() = runTest {
    val queue = LiveRequestQueue()
    var lookupFinished = false
    var lookupCancelled = false
    val lookup =
      nonBlockingTool("lookup") {
        // Sent mid-turn, mixed content with answers last leaves the turn open, not ended.
        queue.sendContent(
          Content(
            role = Role.USER,
            parts =
              listOf(
                Part(
                  functionResponse =
                    FunctionResponse(name = "other", response = emptyMap(), id = "c0")
                ),
                Part(text = "go on"),
              ),
          )
        )
        try {
          delay(1500.milliseconds)
          lookupFinished = true
          "found"
        } catch (e: CancellationException) {
          lookupCancelled = true
          throw e
        }
      }
    val inner =
      DummyLiveModel(
        listOf(
          Respond(modelFunctionCallResponse("lookup", id = "l1")),
          AwaitSent("mixed content") { it is ContentInput && it.mixesAnswers },
          Respond(modelTransferToAgentResponse("weather_agent", id = "t1")),
          EndStream,
        )
      )
    val agent =
      LlmAgent(
        name = "router",
        model = sendingAnswersLast(inner),
        subAgents = listOf(sunnyChild()),
        tools = listOf(lookup),
      )
    val runner = InMemoryRunner(agent = agent)

    val unused = runner.runLive("u", "s", queue).toList()

    assertThat(lookupFinished).isTrue()
    assertThat(lookupCancelled).isFalse()
    val answers = runner.storedEvents().flatMap { it.functionResponses() }
    assertThat(answers.single { it.id == "l1" }.response).isEqualTo(mapOf("result" to "found"))
  }
}
