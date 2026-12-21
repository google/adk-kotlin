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
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.models.SingleCollectorLiveConnection
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.plugins.PluginManager
import com.google.adk.kt.processors.LlmRequestProcessor
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.telemetry.Span
import com.google.adk.kt.telemetry.SpanBuilder
import com.google.adk.kt.telemetry.Telemetry
import com.google.adk.kt.telemetry.TelemetryAttributes
import com.google.adk.kt.telemetry.TelemetryConfig
import com.google.adk.kt.telemetry.Tracer
import com.google.adk.kt.testing.DummyLiveConnection
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.EndStream
import com.google.adk.kt.testing.DummyLiveStep.Fail
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.DummyTracer
import com.google.adk.kt.testing.SaveHookArtifactService
import com.google.adk.kt.testing.TRANSFER_TO_AGENT_RESPONSE_PART
import com.google.adk.kt.testing.connectionDrop
import com.google.adk.kt.testing.goAway
import com.google.adk.kt.testing.handleUpdate
import com.google.adk.kt.testing.inputTranscription
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.modelTransferToAgentResponse
import com.google.adk.kt.testing.nonBlockingTool
import com.google.adk.kt.testing.outputTranscription
import com.google.adk.kt.testing.simplifyEvents
import com.google.adk.kt.testing.storedBytes
import com.google.adk.kt.testing.storedEvents
import com.google.adk.kt.testing.testApiKeyConfig
import com.google.adk.kt.testing.transferToAgentCallPart
import com.google.adk.kt.testing.turnComplete
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.GoogleSearchTool
import com.google.adk.kt.tools.TaskCompletedTool.Companion.TASK_COMPLETED_TOOL_NAME
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.tools.TransferToAgentTool.Companion.TRANSFER_TO_AGENT_TOOL_NAME
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.InteractionStatus
import com.google.adk.kt.types.LiveServerGoAway
import com.google.adk.kt.types.LiveServerSessionResumptionUpdate
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.TurnCompleteReason
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.types.VoiceActivity
import com.google.adk.kt.types.VoiceActivityType
import com.google.adk.kt.workflow.InNodeRun
import com.google.adk.kt.workflow.NodeInterruptedException
import com.google.adk.kt.workflow.RequestInput
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.genai.kotlin.GenAiApiException
import kotlin.random.Random
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LlmAgentTurnTest {

  /** The final answer a live run records for a call to [toolName] that it stops. */
  private fun stoppedAnswer(toolName: String) =
    mapOf(
      "status" to
        "$toolName stopped streaming when its live session ended; no more updates will arrive."
    )

  /** The answer a live run gives a streaming call at once. */
  private val pendingAnswer =
    mapOf("status" to "The function is running asynchronously and the results are pending.")

  /**
   * A live run in which the model streams `monitor` as c1, says "Watching gold.", then answers the
   * user's "Tell me a joke.", with [afterThePendingAnswer] right after c1's pending answer.
   */
  private fun conversationAfterAStreamingCall(
    afterThePendingAnswer: DummyLiveStep? = null
  ): List<DummyLiveStep> =
    listOfNotNull(
      Respond(modelFunctionCallResponse("monitor", id = "c1")),
      AwaitSent("the pending answer") { it.answers("c1", pendingAnswer) },
      afterThePendingAnswer,
      Respond(LlmResponse(content = modelMessage("Watching gold."), partial = false)),
      AwaitSent("the user's question") {
        it is ContentInput && it.content.parts.any { part -> part.text == "Tell me a joke." }
      },
      Respond(LlmResponse(content = modelMessage("Why did the chicken cross?"), partial = false)),
      Respond(LlmResponse(turnComplete = true)),
    )

  /**
   * Runs [first] on one live run, then starts another, and returns the history it connects with.
   * [onEvent] sees each event the caller gets.
   */
  private suspend fun nextRunHistory(
    first: List<DummyLiveStep>,
    tool: BaseTool,
    includeContents: LlmAgent.IncludeContents = LlmAgent.IncludeContents.DEFAULT,
    onEvent: (Event) -> Unit = {},
  ): List<Content> {
    val second = listOf(Respond(LlmResponse(turnComplete = true)))
    val model = DummyLiveModel.perConnection(listOf(first, second), name = "gemini-3.8-live")
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(tool),
        includeContents = includeContents,
      )
    val runner = InMemoryRunner(agent = agent)
    repeat(2) {
      val queue = LiveRequestQueue()
      val unused =
        runner
          .runLive("u", "s", queue, RunConfig())
          .onEach { event ->
            onEvent(event)
            if (event.content?.parts?.any { it.text == "Watching gold." } == true) {
              queue.sendContent(userMessage("Tell me a joke."))
            }
            if (event.turnComplete) queue.close()
          }
          .toList()
    }
    return model.connectRequests[1].contents
  }

  /** Each content's single part: its text, called function's name, or answer. */
  private fun summaries(contents: List<Content>): List<Any?> = contents.map { content ->
    val part = content.parts.single()
    part.text ?: part.functionCall?.name ?: part.functionResponse?.response
  }

  /** A tool marked as streaming, so a live run answers its calls in their turn; runs [onRun]. */
  @OptIn(FrameworkInternalApi::class)
  private fun inTurnTool(name: String, onRun: suspend () -> Any): BaseTool =
    object : BaseTool(name, "A tool.") {
      override val isStreaming = true

      override fun declaration() = FunctionDeclaration(name, description)

      override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = onRun()
    }

  /** The answer `lookup` gives once the model has answered the user's question. */
  private val lateAnswer = mapOf("result" to "gold is 300")

  private suspend fun nextRunHistoryAfterALateAnswer(
    includeContents: LlmAgent.IncludeContents = LlmAgent.IncludeContents.DEFAULT
  ): List<Content> {
    val modelAnswered = CompletableDeferred<Unit>()
    val tool =
      nonBlockingTool("lookup") {
        modelAnswered.await()
        "gold is 300"
      }
    val first =
      listOf(Respond(modelFunctionCallResponse("lookup", id = "c1"))) +
        conversationAfterAStreamingCall().drop(2).dropLast(1) +
        listOf(
          AwaitSent("the late answer") { it.answers("c1", lateAnswer) },
          Respond(LlmResponse(turnComplete = true)),
        )
    return nextRunHistory(first, tool, includeContents) { event ->
      if (event.content?.parts?.any { it.text == "Why did the chicken cross?" } == true) {
        modelAnswered.complete(Unit)
      }
    }
  }

  @Test
  fun runLive_dropLosesAStreamsPendingAnswer_anIdenticalCallAfterTheReconnectStartsIt(): Unit =
    runBlocking {
      val monitorRan = CompletableDeferred<Unit>()
      val slowRan = CompletableDeferred<Unit>()
      var streams = 0
      val monitor =
        inTurnTool("monitor") {
          monitorRan.complete(Unit)
          flow {
            streams++
            emit("300")
            awaitCancellation()
          }
        }
      // Answered in the turn, so it holds the response's answers back until a send drops it.
      val slow =
        inTurnTool("slow") {
          slowRan.complete(Unit)
          awaitCancellation()
        }
      val pending =
        mapOf("status" to "The function is running asynchronously and the results are pending.")
      val first =
        listOf(
          Respond(
            LlmResponse(
              liveSessionResumptionUpdate =
                LiveServerSessionResumptionUpdate(newHandle = "h1", resumable = true)
            )
          ),
          Respond(
            LlmResponse(
              content =
                Content(
                  Role.MODEL,
                  listOf(
                    Part(
                      functionCall = FunctionCall(name = "monitor", args = emptyMap(), id = "c1")
                    ),
                    Part(functionCall = FunctionCall(name = "slow", args = emptyMap(), id = "s1")),
                  ),
                )
            )
          ),
        )
      val second =
        listOf(
          Respond(modelFunctionCallResponse("monitor", id = "c2")),
          AwaitSent("the pending answer") { it.answers("c2", pending) },
          AwaitSent("the value") { it.answers("c2", mapOf("result" to "300")) },
          Respond(LlmResponse(turnComplete = true)),
        )
      val model =
        DummyLiveModel.perConnection(
          listOf(first, second),
          name = "gemini-3.8-live",
          onSend = { connection, message ->
            if (connection == 0 && message is ContentInput) {
              throw GenAiApiException(1006, "ConnectionClosed", "socket closed")
            }
          },
        )
      val runner =
        InMemoryRunner(
          agent = LlmAgent(name = "agent", model = model, tools = listOf(monitor, slow))
        )
      val queue = LiveRequestQueue()

      launch {
        monitorRan.await()
        slowRan.await()
        queue.sendContent(Content(Role.USER, listOf(Part(text = "hello"))))
      }
      val unused =
        runner
          .runLive("u", "s", queue, RunConfig())
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      model.connections[1].assertAllWaitsMet()
      assertEquals(1, streams)
      // c1's batch dropped before its pending answer was stored, so only c2 gets a stop record.
      val stopped =
        runner.sessionService
          .getSession(SessionKey(runner.appName, "u", "s"))
          ?.events
          .orEmpty()
          .flatMap { it.functionResponses() }
          .filter { it.response == stoppedAnswer("monitor") }
      assertEquals(listOf("c2"), stopped.map { it.id })
    }

  @Test
  fun runLive_freshRestartWithAStoredBackgroundAnswerQueued_dropsTheQueuedAnswer() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = true)

      assertThat(restart.heard).isEmpty()
      assertThat(restart.history.mapNotNull { it.text }.joinToString()).contains("returned result")
    }
  }

  @Test
  fun runLive_freshRestartWithAStoredAnswerToACallWithoutAnId_dropsTheQueuedAnswer() {
    runBlocking {
      val restart =
        freshRestartWithAQueuedAnswer(stored = true, callId = null, liveSessionId = null)

      assertThat(restart.heard).isEmpty()
    }
  }

  @Test
  fun runLive_freshRestartWithAnUnstoredBackgroundAnswerQueued_stillSendsIt() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = false)

      assertThat(restart.heard).containsExactly(mapOf("result" to "done"))
    }
  }

  @Test
  fun runLive_freshRestartWithQueuedAnswerMissingFromHistory_keepsItsCallInHistory() {
    runBlocking {
      val restart =
        freshRestartWithAQueuedAnswer(stored = true, liveSessionId = null, storeAnswer = false)

      assertThat(restart.history.mapNotNull { it.functionCall?.name }).containsExactly("slow")
      assertThat(restart.heard).containsExactly(mapOf("result" to "done"))
    }
  }

  @Test
  fun runLive_freshRestartAfterBackgroundAnswerWriteFails_dropsStoredAndReplaysUnstored() {
    runBlocking {
      val stored = freshRestartWithAQueuedAnswer(stored = true, failOnAnswerWrite = true)
      assertThat(stored.heard).isEmpty()
      assertThat(stored.history.mapNotNull { it.text }.joinToString()).contains("returned result")

      val unstored =
        freshRestartWithAQueuedAnswer(
          stored = true,
          liveSessionId = null,
          storeAnswer = false,
          failOnAnswerWrite = true,
        )
      assertThat(unstored.history.mapNotNull { it.functionCall?.name }).containsExactly("slow")
      assertThat(unstored.heard).containsExactly(mapOf("result" to "done"))
    }
  }

  @Test
  fun runLive_freshRestartAfterInTurnAnswerWriteCancels_doesNotResendIt() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = true, failOnAnswerWrite = true)

      assertThat(restart.heard).isEmpty()
    }
  }

  @Test
  fun runLive_freshRestartWhoseHistoryLacksAStoredBackgroundAnswer_stillSendsItOnce() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = true, currentTurnOnly = true)

      assertThat(restart.heard).containsExactly(mapOf("result" to "done"))
    }
  }

  @Test
  fun runLive_freshRestartWithABackgroundStreamQueued_dropsOnlyItsStoredPendingAnswer() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = true, streams = true)

      assertThat(restart.heard).containsExactly(mapOf("result" to "300"))
    }
  }

  @Test
  fun runLive_freshRestartWithAStoredBlockingAnswerQueued_sendsItOnlyInTheHistory() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = true, blocking = true)

      assertThat(restart.heard).isEmpty()
      assertThat(restart.history.mapNotNull { it.text }.joinToString()).contains("returned result")
    }
  }

  @Test
  fun runLive_storedBackgroundAnswerDuringTheDrain_reachesTheFreshSessionOnlyInItsHistory() {
    runBlocking {
      val restart = freshRestartWithAQueuedAnswer(stored = true, drains = true)

      assertThat(restart.heard).isEmpty()
      assertThat(restart.history.mapNotNull { it.text }.joinToString()).contains("returned result")
    }
  }

  @Test
  fun runLive_nonBlockingCallDuringTheDrain_neverRuns() {
    runBlocking {
      // A call during the drain restarts the session fresh, so it must not also start running.
      var runs = 0
      val first =
        ScriptedConn("c0") {
          emit(LlmResponse(content = modelMessage("checking")))
          emit(goAway(timeLeft = 5.seconds))
          emit(modelFunctionCallResponse("slow", id = "c1"))
        }
      val second =
        ScriptedConn("c1") {
          emit(turnComplete())
          it.closed.await()
        }
      val queue = LiveRequestQueue()
      val model = RecordingLiveModel(first, second)
      val slow = nonBlockingTool("slow") { "done".also { runs++ } }
      val agent = LlmAgent(name = "agent", model = model, tools = listOf(slow))

      val events =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      assertThat(runs).isEqualTo(0)
      assertThat(model.connectCalls).isEqualTo(2)
      assertThat(events.flatMap { it.functionResponses() }).isEmpty()
    }
  }

  @Test
  fun runLive_secondFreshRestartWhoseHistoryDropsTheNarratedAnswer_stillSendsTheQueuedOne() {
    runBlocking { secondFreshRestartDroppingTheNarratedAnswer(reusesCallId = false) }
  }

  @Test
  fun runLive_secondFreshRestartKeepingAnEarlierAnswerToTheSameCallId_stillSendsTheQueuedOne() {
    runBlocking { secondFreshRestartDroppingTheNarratedAnswer(reusesCallId = true) }
  }

  /**
   * Restarts fresh twice while `slow`'s answer is queued; the third session's history drops its
   * narration. With [reusesCallId], an earlier call answered under the same id stays in it.
   */
  private suspend fun secondFreshRestartDroppingTheNarratedAnswer(reusesCallId: Boolean) {
    // Arrange: `slow`'s queued answer is narrated before `fast`'s last answer, which drops it.
    val oldAnswered = CompletableDeferred<Unit>()
    val writing = CompletableDeferred<Unit>()
    val slowReleased = CompletableDeferred<Unit>()
    val slowAnswered = CompletableDeferred<Unit>()
    val fastAnswered = CompletableDeferred<Unit>()
    val nextSent = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        if (reusesCallId) {
          emit(modelFunctionCallResponse("old", id = "c1"))
          oldAnswered.await()
        }
        emit(modelFunctionCallResponse("slow", id = "c1").copy(liveSessionId = "live-1"))
        emit(goAway())
      }
    val second =
      ScriptedConn("c1") {
        writing.await()
        emit(modelFunctionCallResponse("fast", id = "c2"))
        fastAnswered.await()
        emit(goAway())
      }
    second.onSendRealtime = {
      writing.complete(Unit)
      awaitCancellation()
    }
    val heard = mutableListOf<Map<String, Any?>>()
    val third =
      ScriptedConn("c2") {
        nextSent.await()
        emit(turnComplete())
        it.closed.await()
      }
    third.onSendContent = { content ->
      content.parts.mapNotNullTo(heard) {
        it.functionResponse?.takeIf { r -> r.name == "slow" }?.response
      }
      if (content.parts.any { it.text == "next" }) nextSent.complete(Unit)
    }
    val queue = LiveRequestQueue()
    val audio = RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = ByteArray(640)))
    val model =
      RecordingLiveModel(first, second, third) { connects ->
        if (connects == 2) queue.sendRealtime(audio)
        if (connects == 3) queue.sendContent(userMessage("next"))
      }
    val slow =
      nonBlockingTool("slow") {
        slowReleased.await()
        "late"
      }
    // Streaming tools answer in the turn, so its response triggers the latest-response rewrite.
    val fast =
      @OptIn(FrameworkInternalApi::class)
      object : BaseTool("fast", "A tool.") {
        override val isStreaming = true

        override fun declaration() = null

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
          slowReleased.complete(Unit)
          slowAnswered.await()
          return "quick"
        }
      }
    val old = DummyTool("old") { _, _ -> "earlier" }
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(old, slow, fast))

    val unused =
      InMemoryRunner(agent = agent)
        .runLive("u", "s", queue)
        .onEach { event ->
          val answered = event.functionResponses().map { it.name }
          if ("old" in answered) oldAnswered.complete(Unit)
          if ("slow" in answered) slowAnswered.complete(Unit)
          if ("fast" in answered) fastAnswered.complete(Unit)
          if (event.turnComplete) queue.close()
        }
        .toList()

    // Assert: the third session's history lacks the answer, so it hears the queued copy once.
    val history = model.connectedRequests[2].contents.flatMap { it.parts }
    assertThat(history.mapNotNull { it.text }.joinToString()).doesNotContain("late")
    assertThat(heard).containsExactly(mapOf("result" to "late"))
  }

  /** What a restarted connection heard as answers to `slow`, and the history it opened with. */
  private data class RestartResult(val heard: List<Map<String, Any?>>, val history: List<Part>)

  /**
   * Restarts a fresh session on a go-away while a background answer to `slow`, called as [callId]
   * in live session [liveSessionId], is still queued. [stored] runs through a runner, whose session
   * stores the answer; otherwise nothing stores it. [streams] makes the call return a Flow whose
   * first value the go-away waits for, [currentTurnOnly] keeps only the turn the user's next words
   * start, [drains] answers during a go-away's drain instead of behind a stuck write, [storeAnswer]
   * controls whether the session stores `slow`'s answer event, [failOnAnswerWrite] stalls/cancels
   * the first connection while writing `slow`'s answer, and [blocking] makes `slow` an ordinary
   * tool.
   */
  private suspend fun freshRestartWithAQueuedAnswer(
    stored: Boolean,
    callId: String? = "c1",
    liveSessionId: String? = "live-1",
    streams: Boolean = false,
    currentTurnOnly: Boolean = false,
    drains: Boolean = false,
    storeAnswer: Boolean = true,
    failOnAnswerWrite: Boolean = false,
    blocking: Boolean = false,
  ): RestartResult {
    val writing = CompletableDeferred<Unit>()
    val draining = CompletableDeferred<Unit>()
    val answerSeen = CompletableDeferred<Unit>()
    val valueQueued = CompletableDeferred<Unit>()
    val nextSent = CompletableDeferred<Unit>()
    // A stuck write, or a drain's stopped sender, keeps the answer unsent for the restart.
    val first =
      ScriptedConn("c0") {
        if (!drains && !failOnAnswerWrite) writing.await()
        emit(modelFunctionCallResponse("slow", id = callId).copy(liveSessionId = liveSessionId))
        if (drains) {
          emit(LlmResponse(content = modelMessage("checking")))
          emit(goAway(timeLeft = 5.seconds))
          draining.complete(Unit)
        }
        answerSeen.await()
        if (failOnAnswerWrite) writing.await()
        if (streams) valueQueued.await()
        if (currentTurnOnly) emit(inputTranscription("And tomorrow?", finished = true))
        emit(if (drains) turnComplete() else goAway())
      }
    first.onSendRealtime = {
      writing.complete(Unit)
      awaitCancellation()
    }
    if (failOnAnswerWrite) {
      first.onSendContent = {
        writing.complete(Unit)
        awaitCancellation()
      }
    }
    val heard = mutableListOf<Map<String, Any?>>()
    val second =
      ScriptedConn("c1") {
        nextSent.await()
        emit(turnComplete())
        it.closed.await()
      }
    second.onSendContent = { content ->
      content.parts.mapNotNullTo(heard) {
        it.functionResponse?.takeIf { r -> r.name == "slow" }?.response
      }
      if (content.parts.any { it.text == "next" }) nextSent.complete(Unit)
    }
    val queue = LiveRequestQueue()
    // Queued behind anything left over, so the restarted connection writes those first.
    val model =
      RecordingLiveModel(first, second) { connects ->
        if (connects == 2) queue.sendContent(userMessage("next"))
      }
    val run: suspend () -> Any = {
      if (drains) draining.await()
      if (!streams) {
        "done"
      } else {
        flow {
          emit("300")
          // The value is queued once emit returns.
          valueQueued.complete(Unit)
          awaitCancellation()
        }
      }
    }
    val slow =
      if (blocking) DummyTool("slow", declares = true) { _, _ -> run() }
      else nonBlockingTool("slow", onRun = run)
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(slow),
        includeContents = if (currentTurnOnly) LlmAgent.IncludeContents.NONE else null,
      )
    if (!drains && !failOnAnswerWrite) {
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = ByteArray(640)))
      )
    }
    val events =
      if (stored) {
        val inner = InMemorySessionService()
        val sessions =
          if (storeAnswer) inner
          else
            object : SessionService by inner {
              override suspend fun appendEvent(session: Session, event: Event): Event =
                if (event.functionResponses().any { it.name == "slow" }) event
                else inner.appendEvent(session, event)
            }
        InMemoryRunner(agent = agent, sessionService = sessions).runLive("u", "s", queue)
      } else {
        agent.runLive(liveContextFor(agent, queue))
      }

    val unused =
      events
        .onEach { event ->
          if (event.functionResponses().any { it.name == "slow" }) answerSeen.complete(Unit)
          // Only the restarted session's turn ends the run; a drain's turn ends before it.
          if (event.turnComplete && nextSent.isCompleted) queue.close()
        }
        .toList()

    return RestartResult(heard, model.connectedRequests[1].contents.flatMap { it.parts })
  }

  @Test
  fun runLive_freshRestartWhileABackgroundCallRuns_keepsTheCallForItsAnswer() {
    runBlocking {
      val history = freshRestartWhileABackgroundCallRuns(liveSessionId = null)

      assertThat(history.mapNotNull { it.functionCall?.name }).containsExactly("slow")
    }
  }

  @Test
  fun runLive_freshRestartBesideAnAnsweredCall_keepsTheRunningBackgroundCall() {
    runBlocking {
      val syncAnswered = CompletableDeferred<Unit>()
      val released = CompletableDeferred<Unit>()
      val bgAnswered = CompletableDeferred<Unit>()
      val parallelCalls =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(functionCall = FunctionCall(name = "fast", args = emptyMap(), id = "c1")),
                  Part(functionCall = FunctionCall(name = "slow", args = emptyMap(), id = "b1")),
                ),
            )
        )
      val first =
        ScriptedConn("c0") {
          emit(parallelCalls)
          syncAnswered.await()
          emit(goAway())
        }
      first.onSendContent = { content ->
        if (content.parts.any { it.functionResponse?.name == "fast" }) syncAnswered.complete(Unit)
      }
      val keptIdsAfterRestart = CompletableDeferred<Set<String>?>()
      val second =
        ScriptedConn("c1") {
          emit(modelFunctionCallResponse("fast", id = "c2"))
          keptIdsAfterRestart.await()
          bgAnswered.await()
          emit(turnComplete())
          it.closed.await()
        }
      second.onSendContent = { content ->
        if (content.parts.any { it.functionResponse?.name == "slow" }) bgAnswered.complete(Unit)
      }
      val model =
        RecordingLiveModel(first, second) { connects -> if (connects == 2) released.complete(Unit) }
      val fast =
        DummyTool("fast") { toolContext, _ ->
          if (toolContext.functionCallId == "c2") {
            keptIdsAfterRestart.complete(toolContext.invocationContext.liveRun?.historyKeptCallIds)
          }
          "quick"
        }
      val slow =
        nonBlockingTool("slow") {
          released.await()
          "done"
        }
      val queue = LiveRequestQueue()

      val unused =
        InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(fast, slow)))
          .runLive("u", "s", queue)
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      val history = model.connectedRequests[1].contents.flatMap { it.parts }
      assertThat(history.mapNotNull { it.functionCall?.name })
        .containsExactly("fast", "slow")
        .inOrder()
      assertThat(history.mapNotNull { it.functionResponse?.name }).containsExactly("fast")
      assertThat(keptIdsAfterRestart.await()).isEmpty()
    }
  }

  // A call from a live session reaches the restarted session as narration.
  @Test
  fun runLive_freshRestartWhileABackgroundLiveSessionCallRuns_narratesTheCall() {
    runBlocking {
      val history = freshRestartWhileABackgroundCallRuns(liveSessionId = "live-1")

      assertThat(history.mapNotNull { it.functionCall }).isEmpty()
      assertThat(history.mapNotNull { it.text }.joinToString()).contains("called tool `slow`")
    }
  }

  /**
   * Restarts a fresh session on a go-away while a background call to `slow`, made in live session
   * [liveSessionId], still runs, and returns the history the restarted connection opened with.
   */
  private suspend fun freshRestartWhileABackgroundCallRuns(liveSessionId: String?): List<Part> {
    val released = CompletableDeferred<Unit>()
    val answered = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(modelFunctionCallResponse("slow", id = "c1").copy(liveSessionId = liveSessionId))
        emit(goAway())
      }
    val second =
      ScriptedConn("c1") {
        answered.await()
        emit(turnComplete())
        it.closed.await()
      }
    second.onSendContent = { content ->
      if (content.parts.any { it.functionResponse?.name == "slow" }) answered.complete(Unit)
    }
    // The call answers only once the restarted connection has its history.
    val model =
      RecordingLiveModel(first, second) { connects -> if (connects == 2) released.complete(Unit) }
    val slow =
      nonBlockingTool("slow") {
        released.await()
        "done"
      }
    val queue = LiveRequestQueue()

    val unused =
      InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(slow)))
        .runLive("u", "s", queue)
        .onEach { if (it.turnComplete) queue.close() }
        .toList()

    return model.connectedRequests[1].contents.flatMap { it.parts }
  }

  @Test
  fun runLive_dropBeforeABackgroundFlowAnswers_streamsAfterReconnect() {
    runBlocking {
      val registered = CompletableDeferred<Unit>()
      val reconnected = CompletableDeferred<Unit>()
      val ticker =
        nonBlockingTool("ticker") {
          flow {
            emit("300")
            awaitCancellation()
          }
        }
      val holdAnswer = AfterToolCallback { _, _, _, result ->
        registered.complete(Unit)
        reconnected.await()
        result
      }
      val handle = LiveServerSessionResumptionUpdate(newHandle = "h1", resumable = true)
      val first =
        listOf(
          Respond(LlmResponse(liveSessionResumptionUpdate = handle)),
          Respond(modelFunctionCallResponse("ticker", id = "c1")),
          AwaitSent("user") { it is ContentInput },
        )
      val second =
        listOf(
          AwaitSent("pending") { it.answers("c1", pendingAnswer) },
          AwaitSent("value") { it.answers("c1", mapOf("result" to "300")) },
          Respond(LlmResponse(turnComplete = true)),
        )
      val model =
        DummyLiveModel.perConnection(
          listOf(first, second),
          onConnect = { if (it == 1) reconnected.complete(Unit) },
          onSend = { c, m ->
            if (c == 0 && m is ContentInput)
              throw GenAiApiException(1006, "ConnectionClosed", "closed")
          },
        )
      val agent =
        LlmAgent("agent", model, tools = listOf(ticker), afterToolCallbacks = listOf(holdAnswer))
      val queue = LiveRequestQueue()

      launch {
        registered.await()
        queue.sendContent(userMessage("hello"))
      }
      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue, RunConfig())
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      model.connections[1].assertAllWaitsMet()
    }
  }

  @Test
  fun runLive_connectionDropsWhileAToolStreams_deliversWhatItSendsAcrossTheDropOnce(): Unit =
    runBlocking {
      val reconnecting = CompletableDeferred<Unit>()
      val tool =
        DummyTool(name = "monitor") { _, _ ->
          flow {
            reconnecting.await()
            emit(Event(content = Content(Role.MODEL, listOf(Part(text = "still watching")))))
            emit("300")
            awaitCancellation()
          }
        }
      val pending =
        mapOf("status" to "The function is running asynchronously and the results are pending.")
      val first =
        listOf(
          Respond(
            LlmResponse(
              liveSessionResumptionUpdate =
                LiveServerSessionResumptionUpdate(newHandle = "h1", resumable = true)
            )
          ),
          Respond(modelFunctionCallResponse("monitor", id = "c1")),
          AwaitSent("the pending answer") { it.answers("c1", pending) },
          Fail(GenAiApiException(1006, "ConnectionClosed", "socket closed")),
        )
      val second =
        listOf(
          AwaitSent("the value") { it.answers("c1", mapOf("result" to "300")) },
          Respond(LlmResponse(turnComplete = true)),
        )
      val model =
        DummyLiveModel.perConnection(
          listOf(first, second),
          name = "gemini-3.8-live",
          onConnect = { if (it == 1) reconnecting.complete(Unit) },
        )
      val runner =
        InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(tool)))
      val queue = LiveRequestQueue()

      val events =
        runner
          .runLive("u", "s", queue, RunConfig())
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      assertEquals(1, events.count { it.branch == "monitor@c1" })
      assertEquals(
        1,
        model.connections.flatMap { it.sent }.count { it.answers("c1", mapOf("result" to "300")) },
      )
    }

  @Test
  fun runLive_goAwayWithoutAHandle_streamsAToolCalledOnTheNewSession(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val pending =
      mapOf("status" to "The function is running asynchronously and the results are pending.")
    val second =
      listOf(
        Respond(modelFunctionCallResponse("monitor", id = "c1")),
        AwaitSent("the pending answer") { it.answers("c1", pending) },
        AwaitSent("the value") { it.answers("c1", mapOf("result" to "300")) },
        Respond(LlmResponse(turnComplete = true)),
      )
    // A go-away without a handle restarts the turn on a new session.
    val model = DummyLiveModel.perConnection(listOf(listOf(Respond(goAway())), second))
    val tools = listOf(DummyTool(name = "monitor") { _, _ -> flowOf("300") })
    val agent = LlmAgent(name = "agent", model = model, tools = tools)

    agent
      .runLive(liveContextFor(agent, queue))
      .onEach { if (it.turnComplete) queue.close() }
      .toList()

    model.connections.forEach { it.assertAllWaitsMet() }
  }

  @Test
  fun runLive_dropBeforeTheTransferIsRecorded_stopsTheStreamBeforeTheChildHearsIt(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val childConn = ScriptedConn("child") { it.closed.await() }
      val childHeard = mutableListOf<String>()
      childConn.onSendContent = { content ->
        content.parts.mapNotNullTo(childHeard) { it.functionResponse?.id }
      }
      val childModel = RecordingLiveModel(childConn, onConnect = { queue.close() })
      val started = CompletableDeferred<Unit>()
      val closing = CompletableDeferred<Unit>()
      var childConnectsWhenStopped: Int? = null
      val monitor =
        DummyTool(name = "monitor") { _, _ ->
          flow {
            started.complete(Unit)
            try {
              // Ticks only once the dropped connection's slow teardown starts.
              closing.await()
              while (true) {
                emit("tick")
                delay(20.milliseconds)
              }
            } finally {
              childConnectsWhenStopped = childModel.connectCalls
            }
          }
        }
      val parentConn =
        ScriptedConn("parent") {
          emit(modelFunctionCallResponse("monitor", id = "c1"))
          started.await()
          emit(transferWithHeardInput())
          it.closed.await()
        }
      // The transfer answer's write drops the connection while the heard input is still screened.
      parentConn.onSendContent = { content ->
        if (content.parts.any { it.functionResponse?.id == "t1" }) throw connectionDrop()
      }
      parentConn.onClose = {
        closing.complete(Unit)
        delay(200.milliseconds)
      }
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(parentConn),
          subAgents = listOf(child),
          tools = listOf(monitor),
          beforeModelCallbacks = listOf(slowScreening()),
        )

      parent.runLive(liveContextFor(parent, queue)).toList()

      assertEquals(1, childModel.connectCalls)
      assertEquals("the stream should stop before the child connects", 0, childConnectsWhenStopped)
      assertEquals("the child heard the parent's stream", emptyList<String>(), childHeard)
    }

  @Test
  fun runLive_connectionDropsWhileAToolStreams_recordsNoStopForTheReconnect() {
    runBlocking {
      val stopped = stoppedAnswer("monitor")
      val pending =
        mapOf("status" to "The function is running asynchronously and the results are pending.")
      val reconnecting = CompletableDeferred<Unit>()
      val tool =
        DummyTool(name = "monitor") { _, _ ->
          flow {
            reconnecting.await()
            emit("300")
            awaitCancellation()
          }
        }
      val first =
        listOf(
          Respond(
            LlmResponse(
              liveSessionResumptionUpdate =
                LiveServerSessionResumptionUpdate(newHandle = "h1", resumable = true)
            )
          ),
          Respond(modelFunctionCallResponse("monitor", id = "c1")),
          AwaitSent("the pending answer") { it.answers("c1", pending) },
          Fail(GenAiApiException(1006, "ConnectionClosed", "socket closed")),
        )
      val second =
        listOf(
          AwaitSent("the value after the drop") { it.answers("c1", mapOf("result" to "300")) },
          Respond(LlmResponse(turnComplete = true)),
        )
      val model =
        DummyLiveModel.perConnection(
          listOf(first, second),
          name = "gemini-3.8-live",
          onConnect = { if (it == 1) reconnecting.complete(Unit) },
        )
      val runner =
        InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(tool)))
      val queue = LiveRequestQueue()

      val unused =
        runner
          .runLive("u", "s", queue, RunConfig())
          .onEach { if (it.turnComplete) queue.close() }
          .toList()

      model.connections.forEach { it.assertAllWaitsMet() }
      // Only the run's end stops the stream; the reconnect kept it going.
      val records =
        runner.sessionService
          .getSession(SessionKey(runner.appName, "u", "s"))
          ?.events
          .orEmpty()
          .flatMap { it.functionResponses() }
          .filter { it.response == stopped }
      assertEquals(listOf("c1"), records.map { it.id })
    }
  }

  @Test
  fun runLive_nextRunAfterAStreamWasStopped_replaysTheCallAsStoppedAndKeepsTheLaterTurns() {
    runBlocking {
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }

      val history = nextRunHistory(conversationAfterAStreamingCall(), tool)

      assertEquals(
        listOf(
          "monitor",
          stoppedAnswer("monitor"),
          "Watching gold.",
          "Tell me a joke.",
          "Why did the chicken cross?",
        ),
        summaries(history),
      )
    }
  }

  @Test
  fun runLive_includeContentsNone_nextRunAfterAStreamWasStopped_connectsWithTheLastTurn() {
    runBlocking {
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }

      val history =
        nextRunHistory(
          conversationAfterAStreamingCall(),
          tool,
          includeContents = LlmAgent.IncludeContents.NONE,
        )

      assertEquals(listOf("Tell me a joke.", "Why did the chicken cross?"), summaries(history))
    }
  }

  @Test
  fun runLive_nextRunAfterTwoStreamsWereStopped_replaysBothAsStopped() {
    runBlocking {
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val first =
        listOf(
          Respond(modelFunctionCallResponse("monitor", mapOf("symbol" to "gold"), id = "c1")),
          AwaitSent("the gold pending answer") { it.answers("c1", pendingAnswer) },
          Respond(modelFunctionCallResponse("monitor", mapOf("symbol" to "silver"), id = "c2")),
          AwaitSent("the silver pending answer") { it.answers("c2", pendingAnswer) },
          Respond(LlmResponse(content = modelMessage("Watching both."), partial = false)),
          Respond(LlmResponse(turnComplete = true)),
        )

      val history = nextRunHistory(first, tool)

      val stopped = stoppedAnswer("monitor")
      assertEquals(
        listOf("monitor", stopped, "monitor", stopped, "Watching both."),
        summaries(history),
      )
    }
  }

  @Test
  fun runLive_nextRunAfterAStreamFinishedOnItsOwn_replaysTheCallAsFinished() {
    runBlocking {
      val tool = DummyTool(name = "monitor") { _, _ -> flow { emit("300") } }
      val value = AwaitSent("the value") { it.answers("c1", mapOf("result" to "300")) }

      val history = nextRunHistory(conversationAfterAStreamingCall(value), tool)

      val finished = mapOf("status" to "monitor finished streaming; no more updates will arrive.")
      assertEquals(
        listOf(
          "monitor",
          finished,
          "Watching gold.",
          "Tell me a joke.",
          "Why did the chicken cross?",
        ),
        summaries(history),
      )
    }
  }

  @Test
  // runTest: virtual time skips the ten seconds the run's end waits for the call.
  fun runLive_nextRunAfterANonBlockingCallWasStopped_replaysTheCallAsStopped() {
    runTest {
      var cancelled = false
      val tool =
        nonBlockingTool("lookup") {
          try {
            awaitCancellation()
          } finally {
            cancelled = true
          }
        }
      // The streaming conversation, with no pending answer to wait for.
      val first =
        listOf(Respond(modelFunctionCallResponse("lookup", id = "c1"))) +
          conversationAfterAStreamingCall().drop(2)

      val history = nextRunHistory(first, tool)

      val stopped =
        mapOf(
          "status" to "lookup was stopped when its live session ended; its result will not arrive."
        )
      assertThat(summaries(history))
        .containsExactly(
          "lookup",
          stopped,
          "Watching gold.",
          "Tell me a joke.",
          "Why did the chicken cross?",
        )
        .inOrder()
      assertWithMessage("the run's end should cancel the call").that(cancelled).isTrue()
    }
  }

  @Test
  fun runLive_nextRunAfterALateNonBlockingAnswer_replaysItAfterItsCallAndKeepsTheLaterTurns() {
    runBlocking {
      val history = nextRunHistoryAfterALateAnswer()

      assertThat(summaries(history))
        .containsExactly(
          "lookup",
          lateAnswer,
          "Watching gold.",
          "Tell me a joke.",
          "Why did the chicken cross?",
        )
        .inOrder()
    }
  }

  @Test
  fun runLive_includeContentsNone_nextRunAfterALateNonBlockingAnswer_connectsWithTheLastTurn() {
    runBlocking {
      val history = nextRunHistoryAfterALateAnswer(LlmAgent.IncludeContents.NONE)

      assertThat(summaries(history))
        .containsExactly("Tell me a joke.", "Why did the chicken cross?")
        .inOrder()
    }
  }

  @Test
  fun runLive_freshSessionAfterAToolEvent_leavesTheEventOutOfItsHistory(): Unit = runBlocking {
    val tool =
      DummyTool(name = "monitor") { _, _ ->
        flow {
          emit(Event(content = Content(Role.MODEL, listOf(Part(text = "watching")))))
          emit("300")
          awaitCancellation()
        }
      }
    val first =
      listOf(
        Respond(modelFunctionCallResponse("monitor", id = "c1")),
        AwaitSent("the value") { it.answers("c1", mapOf("result" to "300")) },
        Respond(LlmResponse(goAway = LiveServerGoAway(timeLeft = null))),
      )
    val second = listOf(Respond(LlmResponse(turnComplete = true)))
    val model = DummyLiveModel.perConnection(listOf(first, second), name = "gemini-3.8-live")
    val runner =
      InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(tool)))
    val queue = LiveRequestQueue()

    val events =
      runner
        .runLive("u", "s", queue, RunConfig())
        .onEach { if (it.turnComplete) queue.close() }
        .toList()

    assertEquals(1, events.count { it.branch == "monitor@c1" })
    val history = model.connectRequests[1].contents.flatMap { it.parts }
    assertTrue(history.any { it.functionCall?.id == "c1" }, "the history should keep the call")
    assertTrue(
      history.mapNotNull { it.text }.none { "watching" in it },
      "the tool's event should stay out of the model's history",
    )
  }

  private fun Any.answers(callId: String, response: Map<String, Any?>): Boolean =
    this is ContentInput &&
      content.parts.any {
        it.functionResponse?.id == callId && it.functionResponse.response == response
      }

  /**
   * Root `MissionControl` transfers to sub-agent `HeartOfGold`, which calls a tool and then
   * answers. Asserts the exact 5-event sequence (transfer call → transfer response → tool call →
   * tool response → final text) and that the tool runs exactly once. Regression guard for the
   * `tracedFlow` fix: the old `channelFlow + send` design could let the sub-agent's second turn see
   * stale conversation history and re-emit the tool call.
   */
  @Test
  fun runAsync_rootAgentDelegatesToSubAgentThatInvokesTool_emitsOrderedEventSequence() = runTest {
    var toolCallCount = 0
    val returnRandomNumberTool =
      DummyTool(
        name = "return_random_number",
        description = "Returns a random number.",
        onRun = { _, _ ->
          toolCallCount++
          mapOf("number" to 42)
        },
      )
    // Tool call on first turn; final text once a function response is in the conversation.
    val subModel =
      DummyModel("sub-model") { request ->
        flow {
          val lastContent = request.contents.lastOrNull()
          val isFunctionResponse = lastContent?.parts?.any { it.functionResponse != null } == true
          if (!isFunctionResponse) {
            emit(
              modelFunctionCallResponse(
                name = "return_random_number",
                args = emptyMap(),
                id = "call_1",
              )
            )
          } else {
            emit(LlmResponse(content = modelMessage("The answer is 42.")))
          }
        }
      }
    // Root agent model: unconditionally delegates to the HeartOfGold sub-agent.
    val rootModel =
      DummyModel("root-model") {
        flow { emit(modelTransferToAgentResponse("HeartOfGold", id = "transfer_call_1")) }
      }
    val heartOfGoldAgent =
      LlmAgent(
        name = "HeartOfGold",
        description = "Sub-agent that knows about random numbers.",
        model = subModel,
        tools = listOf(returnRandomNumberTool),
      )
    val missionControlAgent =
      LlmAgent(
        name = "MissionControl",
        description = "Root agent that transfers to HeartOfGold.",
        subAgents = listOf(heartOfGoldAgent),
        model = rootModel,
      )
    val runner = InMemoryRunner(agent = missionControlAgent)
    val userMessage = userMessage("What's the answer?")

    val flowEvents =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage)
        .toList()
        .filter { it.author != Role.USER }

    assertEquals("tool should have been invoked exactly once", 1, toolCallCount)
    assertEquals(
      listOf(
        "MissionControl" to transferToAgentCallPart("HeartOfGold"),
        "MissionControl" to TRANSFER_TO_AGENT_RESPONSE_PART,
        "HeartOfGold" to Part(functionCall = FunctionCall("return_random_number")),
        "HeartOfGold" to
          Part(
            functionResponse =
              FunctionResponse("return_random_number", response = mapOf("number" to 42))
          ),
        "HeartOfGold" to "The answer is 42.",
      ),
      simplifyEvents(flowEvents),
    )
  }

  /**
   * `errorCode` and `customMetadata` exist on both [LlmResponse] and `Event`, so finalizing the
   * model-response event must carry them over.
   */
  @Test
  fun runAsync_withErrorCodeAndCustomMetadata_propagatesToFinalEvent() = runBlocking {
    val model =
      DummyModel("metadata-model") {
        flow {
          emit(
            LlmResponse(
              content = modelMessage("Answered."),
              errorCode = "SAFETY",
              customMetadata = mapOf("trace_id" to "abc123", "attempt" to 2),
            )
          )
        }
      }
    val agent = LlmAgent(name = "MetadataAgent", description = "Echoes metadata.", model = model)
    val runner = InMemoryRunner(agent = agent)

    val modelEvent =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hello?"))
        .toList()
        .single { it.author == agent.name }

    assertEquals("SAFETY", modelEvent.errorCode)
    assertEquals(mapOf("trace_id" to "abc123", "attempt" to 2), modelEvent.customMetadata)
  }

  @Test
  fun runAsync_responseCarryingOnlyGroundingMetadata_stillBecomesAnEvent() = runBlocking {
    // ADK Python and Java keep a grounding-only response as an event too.
    val grounding = GroundingMetadata(webSearchQueries = listOf("kotlin adk"))
    val model =
      DummyModel("grounding-model") {
        flow {
          emit(LlmResponse(groundingMetadata = grounding))
          emit(LlmResponse(content = modelMessage("Grounded.")))
        }
      }
    val agent = LlmAgent(name = "Searcher", description = "Searches.", model = model)
    val runner = InMemoryRunner(agent = agent)

    val modelEvents =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hi?"))
        .toList()
        .filter { it.author == agent.name }

    assertEquals(grounding, modelEvents.first().groundingMetadata)
    val key = SessionKey(runner.appName, "user1", "session1")
    val saved = checkNotNull(runner.sessionService.getSession(key)).events
    assertTrue(saved.any { it.groundingMetadata == grounding })
  }

  @Test
  fun runAsync_responseCarryingOnlyErrorCode_stillBecomesAnEvent() = runBlocking {
    // ADK Python and Java keep an error-code-only response as an event too.
    val model =
      DummyModel("error-model") {
        flow {
          emit(LlmResponse(errorCode = "E1"))
          emit(LlmResponse(content = modelMessage("Done.")))
        }
      }
    val agent = LlmAgent(name = "Erring", description = "Errs.", model = model)
    val runner = InMemoryRunner(agent = agent)

    val modelEvents =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hi?"))
        .toList()
        .filter { it.author == agent.name }

    assertEquals("E1", modelEvents.first().errorCode)
    val key = SessionKey(runner.appName, "user1", "session1")
    val saved = checkNotNull(runner.sessionService.getSession(key)).events
    assertTrue(saved.any { it.errorCode == "E1" })
  }

  @Test
  fun runAsync_responseCarryingOnlyAnEmptyErrorCode_isDropped() = runBlocking {
    // ADK Python drops it too: an empty error code is falsy there.
    val model =
      DummyModel("error-model") {
        flow {
          emit(LlmResponse(errorCode = ""))
          emit(LlmResponse(content = modelMessage("Done.")))
        }
      }
    val agent = LlmAgent(name = "Erring", description = "Errs.", model = model)
    val runner = InMemoryRunner(agent = agent)

    val modelEvents =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hi?"))
        .toList()
        .filter { it.author == agent.name }

    assertEquals(modelMessage("Done."), modelEvents.single().content)
  }

  @Test
  fun runAsync_responseCarryingOnlyALiveSignal_isDropped() = runBlocking {
    // ADK Python's turn-based check keeps none of these live-signal-only chunks.
    val model =
      DummyModel("transcribing-model") {
        flow {
          emit(outputTranscription("hi", finished = true))
          emit(inputTranscription("hey", finished = true))
          emit(
            LlmResponse(
              voiceActivity = VoiceActivity(voiceActivityType = VoiceActivityType.ACTIVITY_START)
            )
          )
          emit(handleUpdate("h"))
          emit(turnComplete())
          emit(LlmResponse(content = modelMessage("Hello.")))
        }
      }
    val agent = LlmAgent(name = "Scribe", description = "Transcribes.", model = model)
    val runner = InMemoryRunner(agent = agent)

    val modelEvents =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hi?"))
        .toList()
        .filter { it.author == agent.name }

    assertEquals(listOf(modelMessage("Hello.")), modelEvents.map { it.content })
    assertTrue(
      modelEvents.none {
        it.outputTranscription != null ||
          it.inputTranscription != null ||
          it.voiceActivity != null ||
          it.liveSessionResumptionUpdate != null ||
          it.turnComplete
      }
    )
  }

  @Test
  fun runAsync_usageMetadataOnlyResponse_isDropped() = runBlocking {
    // A streamed turn-based reply can end with a usage-only chunk, which must not add an event.
    val model =
      DummyModel("usage-model") {
        flow {
          emit(LlmResponse(usageMetadata = UsageMetadata(totalTokenCount = 7)))
          emit(LlmResponse(content = modelMessage("Done.")))
        }
      }
    val agent = LlmAgent(name = "Counter", description = "Counts.", model = model)
    val runner = InMemoryRunner(agent = agent)

    val modelEvents =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hi?"))
        .toList()
        .filter { it.author == agent.name }

    assertEquals(emptyList<UsageMetadata>(), modelEvents.mapNotNull { it.usageMetadata })
  }

  @Test
  fun runLive_toolCall_answersTheModelThroughTheQueue() = runBlocking {
    val connection = RecordingLiveConnection(toolCallTurn())
    val agent = toolAgent(connection)

    // The queue stays open: the run ends when the connection does.
    val events = agent.runLive(liveContextFor(agent)).toList()

    val answered = connection.sentContent.flatMap { it.parts }.mapNotNull { it.functionResponse }
    assertEquals(listOf("my_function"), answered.map { it.name })
    assertEquals(listOf("c1"), answered.map { it.id })
    assertEquals(
      listOf("my_function"),
      events.flatMap { it.functionResponses() }.mapNotNull { it.name },
    )
  }

  @Test
  fun runLive_toolRunsOnlyAfterTheCallerHasHandledTheCallEvent() = runBlocking {
    var callHandled = false
    var handledWhenToolRan: Boolean? = null
    val tool =
      DummyTool(
        "my_function",
        onRun = { _, _ ->
          handledWhenToolRan = callHandled
          mapOf("response" to "done")
        },
      )
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = RecordingLiveModel(RecordingLiveConnection(toolCallTurn())),
        tools = listOf(tool),
      )

    // Stores the call slowly, as a runner writing to a remote session would.
    agent.runLive(liveContextFor(agent)).collect { event ->
      if (event.functionCalls().isNotEmpty()) {
        delay(100)
        callHandled = true
      }
    }

    assertEquals(true, handledWhenToolRan)
  }

  @Test
  fun runLive_toolAnswerAfterTheCallerClosed_isDroppedWithoutFailingTheRun() = runBlocking {
    // The call arrives only once the connection is closed, which rejects any later write.
    val connection = RecordingLiveConnection(toolCallTurn(), servesAfterClose = true)
    val agent = toolAgent(connection)
    val queue = LiveRequestQueue()
    queue.close()

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(emptyList<Content>(), connection.sentContent)
    assertEquals(
      listOf("my_function"),
      events.flatMap { it.functionResponses() }.mapNotNull { it.name },
    )
  }

  @OptIn(ExperimentalAuthApi::class)
  @Test
  fun runLive_toolRequestingCredential_answersAndRequestsNone() = runBlocking {
    val config = testApiKeyConfig(credentialKey = "key")
    val asking =
      object : FunctionTool("my_function", "Needs a credential.") {
        override fun declaration() = null

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
          context.requestCredential(config)
          return mapOf("status" to "pending")
        }
      }
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = RecordingLiveModel(RecordingLiveConnection(toolCallTurn())),
        tools = listOf(asking),
      )

    val events = agent.runLive(liveContextFor(agent)).toList()

    // A live run can't take a sign-in, so it asks for none.
    assertTrue(
      events
        .flatMap { it.functionCalls() }
        .none { it.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME }
    )
    assertEquals(
      mapOf<String, Any?>("status" to "pending"),
      events.flatMap { it.functionResponses() }.single().response,
    )
  }

  @Test
  fun runLive_anotherConnectionIsReadingTheRunsInput_failsWithoutTakingARequest() = runBlocking {
    val model =
      RecordingLiveModel(RecordingLiveConnection(listOf(turnComplete()), untilClosed = true))
    val agent = LlmAgent(name = "LiveAgent", description = "Answers live.", model = model)
    val queue = LiveRequestQueue()
    val context = liveContextFor(agent, queue)
    // Another live connection is already waiting on the run's input.
    val other =
      async(start = CoroutineStart.UNDISPATCHED) {
        checkNotNull(context.liveRun).receiveRequest("other")
      }
    try {
      val failure =
        withTimeout(10.seconds) {
          assertFailsWith<IllegalStateException> { agent.runLive(context).toList() }
        }
      queue.sendContent(userMessage("hello"))

      assertThat(failure).hasMessageThat().contains("already reading its LiveRequestQueue")
      assertThat(assertIs<ContentInput>(checkNotNull(other.await()).input).content.text())
        .isEqualTo("hello")
      // It fails before it connects, so it opens no model session.
      assertThat(model.connectCalls).isEqualTo(0)
    } finally {
      other.cancel()
    }
  }

  @Test
  fun runLive_toolRequiringConfirmation_answersWithTheGateErrorAndRequestsNone() = runBlocking {
    var executions = 0
    val gated =
      object : FunctionTool("my_function", "Needs approval.", requiresConfirmation = true) {
        override fun declaration() = null

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
          executions++
          return mapOf("response" to "done")
        }
      }
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = RecordingLiveModel(RecordingLiveConnection(toolCallTurn())),
        tools = listOf(gated),
      )

    val events = agent.runLive(liveContextFor(agent)).toList()

    // As in ADK Python, a live run can't take an approval, so it asks for none.
    assertTrue(
      events
        .flatMap { it.functionCalls() }
        .none { it.name == FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME }
    )
    assertEquals(0, executions)
    assertEquals(
      "This tool call requires confirmation, please approve or reject.",
      events.flatMap { it.functionResponses() }.single().response["error"],
    )
  }

  @Test
  fun runLive_toolResponse_carriesTheCallsLiveSessionId() = runBlocking {
    val connection = RecordingLiveConnection(toolCallTurn(liveSessionId = "live-1"))
    val agent = toolAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals("live-1", events.single { it.functionResponses().isNotEmpty() }.liveSessionId)
  }

  @Test
  fun runLive_toolWithAResponseScheduling_answersWithIt() {
    runBlocking {
      val whenIdle =
        object : FunctionTool("my_function", "Answers when idle.") {
          // Blocking, so its call is answered inline, before the turn ends.
          override val behavior = Behavior.BLOCKING
          override val responseScheduling = FunctionResponseScheduling.WHEN_IDLE

          override fun declaration() = null

          override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
            mapOf("response" to "done")
        }
      val connection = RecordingLiveConnection(toolCallTurn())
      val agent =
        LlmAgent(
          name = "LiveAgent",
          model = RecordingLiveModel(connection),
          tools = listOf(whenIdle),
        )

      val events = agent.runLive(liveContextFor(agent)).toList()

      val sent = connection.sentContent.flatMap { it.parts }.mapNotNull { it.functionResponse }
      assertEquals(
        listOf(mapOf("response" to "done") to FunctionResponseScheduling.WHEN_IDLE),
        sent.map { it.response to it.scheduling },
      )
      val answer = events.single { it.functionResponses().isNotEmpty() }
      assertEquals(
        listOf(FunctionResponseScheduling.WHEN_IDLE),
        answer.functionResponses().map { it.scheduling },
      )
    }
  }

  @Test
  fun runLive_usageMetadataOnlyResponse_becomesAnEvent() = runBlocking {
    // Only a live run keeps a usage-only response; the turn-based test above checks the other case.
    val usage = UsageMetadata(totalTokenCount = 7)
    val connection =
      RecordingLiveConnection(listOf(LlmResponse(usageMetadata = usage), turnComplete()))
    val agent = liveAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(listOf(usage), events.mapNotNull { it.usageMetadata })
  }

  @Test
  fun runLive_outputTranscriptionOnlyResponse_becomesAnEvent() = runBlocking {
    // The live counterpart of the turn-based drop test above: a live run keeps the signal.
    val spoken = Transcription(text = "hello there", finished = true)
    val connection =
      RecordingLiveConnection(listOf(LlmResponse(outputTranscription = spoken), turnComplete()))
    val agent = liveAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(listOf(spoken), events.mapNotNull { it.outputTranscription })
  }

  @Test
  fun runLive_voiceActivityAndResumptionUpdate_becomeEvents() = runBlocking {
    val activity = VoiceActivity(voiceActivityType = VoiceActivityType.ACTIVITY_START)
    val update = LiveServerSessionResumptionUpdate(newHandle = "h-1", resumable = true)
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(voiceActivity = activity),
          LlmResponse(liveSessionResumptionUpdate = update),
          turnComplete(),
        )
      )
    val agent = liveAgent(connection)
    // The stored handle makes a clean close reconnect now, so the caller closes to end the run.
    val queue = LiveRequestQueue()
    queue.close()

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(listOf(activity), events.mapNotNull { it.voiceActivity })
    assertEquals(listOf(update), events.mapNotNull { it.liveSessionResumptionUpdate })
  }

  @Test
  fun runLive_inputTranscription_isAttributedToTheUser() = runBlocking {
    // Transcribed input is the user's words; the agent as author would misattribute them.
    val heard = Transcription(text = "is the room free", finished = false)
    val connection =
      RecordingLiveConnection(listOf(LlmResponse(inputTranscription = heard), turnComplete()))
    val agent = liveAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(Role.USER, events.single { it.inputTranscription != null }.author)
  }

  @Test
  fun runLive_serverContentMarkedUser_isAttributedToTheUser() = runBlocking {
    // User-role content is the user's too; the transcription test above does not cover it.
    val spoken = Content(Role.USER, listOf(Part(text = "book it")))
    val connection = RecordingLiveConnection(listOf(LlmResponse(content = spoken), turnComplete()))
    val agent = liveAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(Role.USER, events.single { it.content == spoken }.author)
  }

  @Test
  fun runLive_sessionHistory_seedsTheConnection() = runBlocking {
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)

    agent.runLive(liveContextFor(agent, session = sessionWithEarlierMessage())).toList()

    assertEquals(
      listOf("earlier"),
      connection.sentHistory.flatMap { it.parts }.mapNotNull { it.text },
    )
  }

  @Test
  fun runLive_callersResumptionHandle_skipsTheHistory() = runBlocking {
    // The server already holds a resumed session's history, as ADK Python assumes.
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)
    val runConfig =
      RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1")))
    // The caller handle makes a clean close reconnect now, so the caller closes to end the run.
    val queue = LiveRequestQueue()
    queue.close()

    agent
      .runLive(
        liveContextFor(agent, queue, session = sessionWithEarlierMessage(), runConfig = runConfig)
      )
      .toList()

    assertEquals(0, connection.sendHistoryCalls)
  }

  @Test
  fun runLive_emptyHistory_doesNotSeedTheConnection() = runBlocking {
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)

    agent.runLive(liveContextFor(agent)).toList()

    assertEquals(0, connection.sendHistoryCalls)
  }

  @Test
  fun runLive_seedingHistory_recordsASendDataSpan() = runBlocking {
    val tracer = DummyTracer()
    Telemetry.setTracerForTest(tracer)
    TelemetryConfig.captureMessageContent = false
    try {
      val connection = RecordingLiveConnection(listOf(turnComplete()))
      val agent = liveAgent(connection)
      val context = liveContextFor(agent, session = sessionWithEarlierMessage())

      agent.runLive(context).toList()

      val span = tracer.recordedSpans.single { it.name == "send_data" }
      assertEquals(
        context.invocationId,
        span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_INVOCATION_ID],
      )
      val eventId = span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID]
      assertNotNull(eventId)
      assertNotEquals(context.invocationId, eventId)
      // Content capture is off, so the span carries the placeholder instead of the history.
      assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_DATA])
    } finally {
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runLive_seedingHistory_sendsTheHistoryInsideTheSendDataSpan() = runBlocking {
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    Telemetry.setTracerForTest(SpanLoggingTracer(connection.log))
    try {
      val agent = liveAgent(connection)

      agent.runLive(liveContextFor(agent, session = sessionWithEarlierMessage())).toList()

      assertEquals(
        listOf("span start: send_data", "history:earlier", "span end: send_data"),
        connection.log.filter { "send_data" in it || it.startsWith("history:") },
      )
    } finally {
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runLive_emptyHistory_recordsNoSendDataSpan() = runBlocking {
    val tracer = DummyTracer()
    Telemetry.setTracerForTest(tracer)
    try {
      val connection = RecordingLiveConnection(listOf(turnComplete()))
      val agent = liveAgent(connection)

      agent.runLive(liveContextFor(agent)).toList()

      assertTrue(tracer.recordedSpans.none { it.name == "send_data" })
    } finally {
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runLive_twoRuns_recordDistinctSendDataEventIds() = runBlocking {
    val tracer = DummyTracer()
    Telemetry.setTracerForTest(tracer)
    try {
      repeat(2) {
        val connection = RecordingLiveConnection(listOf(turnComplete()))
        val agent = liveAgent(connection)
        agent.runLive(liveContextFor(agent, session = sessionWithEarlierMessage())).toList()
      }

      val eventIds =
        tracer.recordedSpans
          .filter { it.name == "send_data" }
          .map { it.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] }
      assertEquals(2, eventIds.toSet().size)
    } finally {
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runLive_sendDataSpan_summarizesInlineMediaAndLeavesOutThoughtSignatures() = runBlocking {
    val tracer = DummyTracer()
    Telemetry.setTracerForTest(tracer)
    TelemetryConfig.captureMessageContent = true
    try {
      val connection = RecordingLiveConnection(listOf(turnComplete()))
      val agent = liveAgent(connection)
      val history =
        userMessage(
          Part(inlineData = Blob(mimeType = "audio/pcm", data = ByteArray(64))),
          Part(inlineData = Blob()),
          Part(inlineData = Blob(mimeType = "", data = ByteArray(8))),
          Part(text = "signed", thoughtSignature = ByteArray(32)),
        )

      agent.runLive(liveContextFor(agent, session = sessionWithEarlierMessage(history))).toList()

      val data =
        tracer.recordedSpans
          .single { it.name == "send_data" }
          .attributes[TelemetryAttributes.GCP_VERTEX_AGENT_DATA]
          .toString()
      assertTrue("<inline_data: audio/pcm, 64 bytes>" in data)
      assertTrue("<inline_data: unknown, 0 bytes>" in data)
      assertTrue("<inline_data: unknown, 8 bytes>" in data)
      assertTrue("inlineData" !in data)
      assertTrue("signed" in data)
      assertTrue("thoughtSignature" !in data)
    } finally {
      TelemetryConfig.captureMessageContent = false
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runLive_callersResumptionHandle_recordsNoSendDataSpan() = runBlocking {
    // A resumed session's history is already on the server, so nothing is seeded and no span opens.
    val tracer = DummyTracer()
    Telemetry.setTracerForTest(tracer)
    try {
      val connection = RecordingLiveConnection(listOf(turnComplete()))
      val agent = liveAgent(connection)
      val runConfig =
        RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1")))
      // The caller handle makes a clean close reconnect now, so the caller closes to end the run.
      val queue = LiveRequestQueue()
      queue.close()

      agent
        .runLive(
          liveContextFor(agent, queue, session = sessionWithEarlierMessage(), runConfig = runConfig)
        )
        .toList()

      assertTrue(tracer.recordedSpans.none { it.name == "send_data" })
    } finally {
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runLive_queuedContentAndRealtime_reachTheConnectionAfterTheHistory() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("now"), partial = true)
    queue.sendActivityEnd()
    queue.close()

    agent.runLive(liveContextFor(agent, queue, session = sessionWithEarlierMessage())).toList()

    assertEquals(
      listOf("history:earlier", "content:now partial=true", "realtime", "close"),
      connection.log.distinct(),
    )
  }

  @Test
  fun runLive_contentWithoutARole_isSentAsTheUsers() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendContent(Content(parts = listOf(Part(text = "hi"))))
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(Role.USER, connection.sentContent.single().role)
  }

  @Test
  fun runLive_toolAnswerFromTheCaller_isSentWithoutARoleOrScreening() = runBlocking {
    var screened = 0
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent =
      liveAgent(
        connection,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              screened++
              CallbackChoice.Continue(request)
            }
          ),
      )
    val answer = FunctionResponse("my_function", response = mapOf("ok" to true), id = "c1")
    val queue = LiveRequestQueue()
    queue.sendContent(Content(parts = listOf(Part(functionResponse = answer))))
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertNull(connection.sentContent.single().role)
    assertEquals(0, screened)
  }

  @Test
  fun runLive_secondTurn_isReadOnTheSameConnection() = runBlocking {
    val connection =
      RecordingLiveConnection(
        listOf(LlmResponse(content = modelMessage("first")), turnComplete()),
        listOf(LlmResponse(content = modelMessage("second")), turnComplete()),
      )
    val agent = liveAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(listOf("first", "second"), events.mapNotNull { it.content?.parts?.single()?.text })
  }

  @Test
  fun runLive_callerClosesTheQueue_endsTheRunAndClosesTheConnection() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertTrue(connection.closeCalls > 0)
  }

  @Test
  fun runLive_callerCancels_closesTheConnection() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "LiveAgent", model = model)
    val context = liveContextFor(agent)

    val job = launch { agent.runLive(context).toList() }
    while (model.connectCalls == 0) yield()
    job.cancelAndJoin()

    assertEquals(1, connection.closeCalls)
  }

  @Test
  fun runLive_callerClosesAndTheCloseFails_stillEndsTheRunNormally() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true, failsClose = true)
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.close()

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(emptyList<Event>(), events)
  }

  @Test
  fun runLive_teardownFails_keepsTheCallersExceptionNotTheTeardownOne(): Unit = runBlocking {
    val connection = RecordingLiveConnection(failsTurn = true, failsClose = true)
    val agent = liveAgent(connection)

    val error =
      assertFailsWith<ScriptedTurnFailure> { agent.runLive(liveContextFor(agent)).toList() }

    assertEquals("the turn failed", error.message)
  }

  private fun runInNode(block: suspend CoroutineScope.() -> Unit): Unit =
    runBlocking(InNodeRun, block)

  private fun pausingMonitor(
    paused: CompletableDeferred<Unit>? = null,
    beforePause: suspend () -> Unit,
  ) =
    DummyTool("monitor") { _, _ ->
      flow<String> {
        try {
          beforePause()
          throw NodeInterruptedException()
        } finally {
          paused?.complete(Unit)
        }
      }
    }

  private fun notifierOnClose(conn: ScriptedConn, sent: CompletableDeferred<Unit>) =
    DummyTool("notifier") { _, _ ->
      flow {
        conn.closed.await()
        sent.complete(Unit)
        emit(Event(content = modelMessage("checking")))
      }
    }

  private fun functionCallsResponse(vararg names: String): LlmResponse {
    val parts = names.mapIndexed { i, n -> Part(functionCall = FunctionCall(n, id = "c${i + 1}")) }
    return LlmResponse(content = Content(Role.MODEL, parts))
  }

  private fun pausingOnCancelMonitor(started: CompletableDeferred<Unit>) =
    DummyTool("monitor") { _, _ ->
      flow<String> {
        try {
          started.complete(Unit)
          awaitCancellation()
        } finally {
          throw NodeInterruptedException()
        }
      }
    }

  private fun agentOn(conn: LiveConnection, vararg tools: BaseTool) =
    LlmAgent("LiveAgent", model = RecordingLiveModel(conn), tools = tools.toList())

  private fun transferParent(conn: LiveConnection, child: Model, vararg tools: BaseTool) =
    LlmAgent(
      "parent",
      model = RecordingLiveModel(conn),
      subAgents = listOf(LlmAgent("child", description = "c", model = child)),
      tools = tools.toList(),
    )

  private fun transferringParentConn(streaming: CompletableDeferred<Unit>) =
    ScriptedConn("parent") {
      emit(modelFunctionCallResponse("monitor", id = "c1"))
      streaming.await()
      emit(modelTransferToAgentResponse("child"))
      it.closed.await()
    }

  private suspend fun assertRunPauses(
    agent: LlmAgent,
    queue: LiveRequestQueue = LiveRequestQueue(),
  ) {
    assertFailsWith<NodeInterruptedException> {
      agent.runLive(liveContextFor(agent, queue)).toList()
    }
  }

  private suspend fun assertCancelledAt(
    agent: LlmAgent,
    at: CompletableDeferred<Unit>,
    afterCancel: () -> Unit = {},
  ): Unit = coroutineScope {
    var outcome: Result<List<Event>>? = null
    val collecting = launch {
      outcome = runCatching { agent.runLive(liveContextFor(agent)).toList() }
    }
    at.await()
    collecting.cancel()
    afterCancel()
    collecting.join()
    assertIs<CancellationException>(outcome?.exceptionOrNull())
  }

  private fun answeredConn(
    answered: CompletableDeferred<Unit> = CompletableDeferred(),
    onClose: (suspend () -> Unit)? = null,
    script: suspend FlowCollector<LlmResponse>.(ScriptedConn, CompletableDeferred<Unit>) -> Unit,
  ): ScriptedConn =
    ScriptedConn("c") { script(it, answered) }
      .apply {
        onSendContent = { c ->
          if (c.parts.any { it.functionResponse != null }) answered.complete(Unit)
        }
        if (onClose != null) this.onClose = onClose
      }

  private fun resumableDropConn(
    paused: CompletableDeferred<Unit>,
    vararg calls: String = arrayOf("monitor"),
    afterPaused: () -> Unit = {},
  ): ScriptedConn =
    answeredConn(
      onClose = {
        paused.await()
        afterPaused()
      }
    ) { _, answered ->
      emit(handleUpdate("h-1"))
      emit(functionCallsResponse(*calls))
      answered.await()
      throw connectionDrop()
    }

  @Test
  fun runLive_streamPausingItsNodeAfterTheTurnFailed_keepsTheTurnsFailure() = runInNode {
    val conn = answeredConn { _, answered ->
      emit(modelFunctionCallResponse("monitor", id = "c1"))
      answered.await()
      throw ScriptedTurnFailure()
    }
    val agent =
      agentOn(conn, pausingMonitor { withContext(NonCancellable) { conn.closed.await() } })
    assertFailsWith<ScriptedTurnFailure> { agent.runLive(liveContextFor(agent)).toList() }
  }

  @Test
  fun runLive_streamPausingItsNodeBeforeAReconnect_pausesWithoutReconnecting() = runInNode {
    val paused = CompletableDeferred<Unit>()
    val conn = resumableDropConn(paused)
    val agent = agentOn(conn, pausingMonitor(paused) { conn.closed.await() })
    assertRunPauses(agent)
    assertEquals(1, (agent.model as RecordingLiveModel).connectCalls)
  }

  @Test
  fun runLive_streamPauseAndASendSideDropInOneAttempt_pausesTheRun() = runInNode {
    val writing = CompletableDeferred<Unit>()
    val stopped = CompletableDeferred<Unit>()
    val conn =
      ScriptedConn("c") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        try {
          it.closed.await()
        } finally {
          stopped.complete(Unit)
        }
      }
    conn.onSendContent = { content ->
      if (content.parts.any { it.functionResponse != null }) {
        writing.complete(Unit)
        withContext(NonCancellable) { stopped.await() }
        throw connectionDrop()
      }
    }
    assertRunPauses(agentOn(conn, pausingMonitor { writing.await() }))
  }

  @Test
  fun runLive_callerFailsOnADrainedToolEventAfterAPause_getsItsOwnFailure() = runInNode {
    val sent = CompletableDeferred<Unit>()
    val started = CompletableDeferred<Unit>()
    val conn =
      answeredConn(onClose = { sent.await() }) { _, answered ->
        emit(functionCallsResponse("notifier", "monitor"))
        answered.await()
        started.await()
      }
    val agent = agentOn(conn, notifierOnClose(conn, sent), pausingOnCancelMonitor(started))

    val failure =
      assertFailsWith<IllegalStateException> {
        agent.runLive(liveContextFor(agent)).collect { event ->
          if (event.content?.parts?.any { it.text == "checking" } == true) error("caller failed")
        }
      }
    assertEquals("caller failed", failure.message)
  }

  @Test
  fun runLive_typedTurnTakenAsAStreamPauses_storesTheTurn() = runInNode {
    val sessions = InMemorySessionService()
    val key = SessionKey("app", "user", "paused-turn")
    val queue = LiveRequestQueue()
    val answered = CompletableDeferred<Unit>()
    val conn =
      answeredConn(answered) { it, _ ->
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        try {
          it.closed.await()
        } finally {
          queue.sendContent(userMessage("follow up"))
        }
      }
    val agent = agentOn(conn, pausingMonitor { answered.await() })
    val ctx =
      liveContextFor(agent, queue, session = sessions.createSession(key), sessionService = sessions)

    assertFailsWith<NodeInterruptedException> { agent.runLive(ctx).toList() }

    val userTexts =
      checkNotNull(sessions.getSession(key))
        .events
        .filter { it.author == Role.USER }
        .mapNotNull { it.content?.parts?.singleOrNull()?.text }
    assertEquals(listOf("follow up"), userTexts)
  }

  @Test
  fun runLive_streamPausingBetweenConnections_firstDeliversWhatAnotherStreamSent() = runInNode {
    val agent = agentPausingBetweenConnectionsWithDrainedMessage()

    val texts = mutableListOf<String>()
    assertFailsWith<NodeInterruptedException> {
      agent.runLive(liveContextFor(agent)).collect { event ->
        event.content?.parts?.mapNotNullTo(texts) { it.text }
      }
    }
    assertTrue("checking" in texts)
  }

  private fun agentPausingBetweenConnectionsWithDrainedMessage(): LlmAgent {
    val sent = CompletableDeferred<Unit>()
    val paused = CompletableDeferred<Unit>()
    val conn = resumableDropConn(paused, "notifier", "monitor")
    return agentOn(conn, notifierOnClose(conn, sent), pausingMonitor(paused) { sent.await() })
  }

  @Test
  fun runLive_callerFailsOnDrainedEventAfterStreamPause_getsItsOwnFailure() = runInNode {
    val agent = agentPausingBetweenConnectionsWithDrainedMessage()

    val failure =
      assertFailsWith<IllegalStateException> {
        agent.runLive(liveContextFor(agent)).collect { event ->
          if (event.content?.parts?.any { it.text == "checking" } == true) error("caller failed")
        }
      }
    assertEquals("caller failed", failure.message)
  }

  @Test
  fun runLive_callerPausesOnDrainedEventAfterStreamPause_keepsItsOwnRequest() = runInNode {
    val agent = agentPausingBetweenConnectionsWithDrainedMessage()
    val request = RequestInput("caller-q", "Continue?")

    val pause =
      assertFailsWith<NodeInterruptedException> {
        agent.runLive(liveContextFor(agent)).collect { event ->
          if (event.content?.parts?.any { it.text == "checking" } == true) {
            throw NodeInterruptedException(request)
          }
        }
      }
    assertEquals(listOf(request), pause.requests)
  }

  @Test
  fun runLive_callerTimingOutOnDrainedEventAfterStreamPause_getsItsOwnTimeout() = runInNode {
    val agent = agentPausingBetweenConnectionsWithDrainedMessage()

    assertFailsWith<TimeoutCancellationException> {
      agent.runLive(liveContextFor(agent)).collect { event ->
        if (event.content?.parts?.any { it.text == "checking" } == true) {
          withTimeout(1.milliseconds) { awaitCancellation() }
        }
      }
    }
  }

  private fun agentFailingWithQueuedStreamMessage(failure: Throwable = connectionDrop()): LlmAgent {
    val sent = CompletableDeferred<Unit>()
    val conn =
      answeredConn(onClose = { sent.await() }) { _, answered ->
        emit(modelFunctionCallResponse("notifier", id = "c1"))
        answered.await()
        throw failure
      }
    return agentOn(conn, notifierOnClose(conn, sent))
  }

  @Test
  fun runLive_dropWithAQueuedStreamMessage_deliversItThenFails() = runBlocking {
    val agent = agentFailingWithQueuedStreamMessage()
    val texts = mutableListOf<String>()

    assertFailsWith<GenAiApiException> {
      agent.runLive(liveContextFor(agent)).collect { event ->
        event.content?.parts?.mapNotNullTo(texts) { it.text }
      }
    }
    assertEquals(listOf("checking"), texts)
  }

  @Test
  fun runLive_cancelledAtAMessageDrainedAfterADrop_endsCancelled() =
    runBlocking<Unit> {
      val agent = agentFailingWithQueuedStreamMessage()
      var thrown: Throwable? = null

      launch {
          thrown =
            runCatching {
                agent.runLive(liveContextFor(agent)).collect { event ->
                  if (event.content?.parts?.any { it.text == "checking" } == true) {
                    currentCoroutineContext().job.cancel()
                    yield()
                  }
                }
              }
              .exceptionOrNull()
        }
        .join()

      assertIs<CancellationException>(thrown)
    }

  @Test
  fun runLive_callerErrorOnAMessageDrainedAfterADrop_isNotHiddenByTheDrop() =
    runBlocking<Unit> {
      val agent = agentFailingWithQueuedStreamMessage()

      assertFailsWith<FatalFailure> {
        agent.runLive(liveContextFor(agent)).collect { event ->
          if (event.content?.parts?.any { it.text == "checking" } == true) throw FatalFailure()
        }
      }
    }

  @Test
  fun runLive_errorWithAQueuedStreamMessage_deliversNothingMore() = runBlocking {
    val agent = agentFailingWithQueuedStreamMessage(FatalFailure())
    val texts = mutableListOf<String>()

    assertFailsWith<FatalFailure> {
      agent.runLive(liveContextFor(agent)).collect { event ->
        event.content?.parts?.mapNotNullTo(texts) { it.text }
      }
    }
    assertEquals(emptyList<String>(), texts)
  }

  private fun agentPausingInlineWithAQueuedStreamMessage(vararg requests: RequestInput): LlmAgent {
    val sent = CompletableDeferred<Unit>()
    val conn =
      answeredConn(onClose = { sent.await() }) { it, answered ->
        emit(modelFunctionCallResponse("notifier", id = "c1"))
        answered.await()
        emit(modelFunctionCallResponse("asker", id = "c2"))
        it.closed.await()
      }
    val asker = DummyTool("asker") { _, _ -> throw NodeInterruptedException(requests.toList()) }
    return agentOn(conn, notifierOnClose(conn, sent), asker)
  }

  @Test
  fun runLive_callerStoppingAtAMessageDrainedAfterAnInlinePause_stillPauses() = runInNode {
    val agent = agentPausingInlineWithAQueuedStreamMessage()
    val texts = mutableListOf<String>()

    assertFailsWith<NodeInterruptedException> {
      agent
        .runLive(liveContextFor(agent))
        .onEach { event -> event.content?.parts?.mapNotNullTo(texts) { it.text } }
        .first { event -> event.content?.parts?.any { it.text == "checking" } == true }
    }
    assertEquals(listOf("checking"), texts)
  }

  @Test
  fun runLive_callerPausingOnAMessageDrainedAfterAnInlinePause_asksBothRequests() = runInNode {
    val toolRequest = RequestInput("tool-q", "Approve?")
    val callerRequest = RequestInput("caller-q", "Continue?")
    val agent = agentPausingInlineWithAQueuedStreamMessage(toolRequest)

    val pause =
      assertFailsWith<NodeInterruptedException> {
        agent.runLive(liveContextFor(agent)).collect { event ->
          if (event.content?.parts?.any { it.text == "checking" } == true) {
            throw NodeInterruptedException(callerRequest)
          }
        }
      }
    assertEquals(listOf(callerRequest, toolRequest), pause.requests)
  }

  private class FatalFailure : Error("fatal")

  @Test
  fun runLive_callerPausingWhileAToolMessageWaits_endsWithItsOwnPause() = runInNode {
    val sent = CompletableDeferred<Unit>()
    val conn =
      answeredConn(onClose = { sent.await() }) { it, answered ->
        emit(modelFunctionCallResponse("notifier", id = "c1"))
        answered.await()
        emit(LlmResponse(content = modelMessage("go"), turnComplete = true))
        it.closed.await()
      }
    val agent = agentOn(conn, notifierOnClose(conn, sent))
    val pause = NodeInterruptedException()
    val thrown =
      assertFailsWith<NodeInterruptedException> {
        agent.runLive(liveContextFor(agent)).collect { event ->
          if (event.content?.parts?.any { it.text == "go" } == true) throw pause
        }
      }
    assertSame(pause, thrown)
  }

  @Test
  fun runLive_streamPausingAsTheCallerHangsUpAfterADrop_pausesTheRun() = runInNode {
    val queue = LiveRequestQueue()
    val paused = CompletableDeferred<Unit>()
    val conn = resumableDropConn(paused) { queue.close() }
    assertRunPauses(agentOn(conn, pausingMonitor(paused) { conn.closed.await() }), queue)
  }

  @Test
  fun runLive_streamPausingAsTheRunStopsIt_pausesTheRun() = runInNode {
    val streaming = CompletableDeferred<Unit>()
    val conn =
      ScriptedConn("c") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        streaming.await()
      }
    assertRunPauses(agentOn(conn, pausingOnCancelMonitor(streaming)))
  }

  @Test
  fun runLive_cancelledAsAStreamPauses_endsWithTheCancellation() = runInNode {
    val streaming = CompletableDeferred<Unit>()
    val paused = CompletableDeferred<Unit>()
    val conn =
      ScriptedConn("c") {
          emit(modelFunctionCallResponse("monitor", id = "c1"))
          it.closed.await()
        }
        .apply { onClose = { paused.await() } }
    val monitor =
      pausingMonitor(paused) {
        streaming.complete(Unit)
        conn.closed.await()
      }
    assertCancelledAt(agentOn(conn, monitor), streaming)
  }

  @Test
  fun runLive_streamWaitingUnderNonCancellablePausesOnTransferClose_pausesBeforeTargetRuns() =
    runInNode {
      val streaming = CompletableDeferred<Unit>()
      val parentConn = transferringParentConn(streaming)
      val monitor = pausingMonitor {
        streaming.complete(Unit)
        withContext(NonCancellable) { parentConn.closed.await() }
      }
      val childModel = RecordingLiveModel(ScriptedConn("child") {})
      val parent = transferParent(parentConn, childModel, monitor)
      assertRunPauses(parent)
      assertEquals(0, childModel.connectCalls)
    }

  @Test
  fun runLive_streamPausedDuringInFlightTransfer_skipsHandoverWaitAndTarget() = runInNode {
    val goPause = CompletableDeferred<Unit>()
    val paused = CompletableDeferred<Unit>()
    val transfer = modelTransferToAgentResponse("child").content!!.parts
    val calls = listOf(Part(functionCall = FunctionCall("gate", id = "g1"))) + transfer
    val parentConn =
      ScriptedConn("parent") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        emit(LlmResponse(content = Content(Role.MODEL, calls)))
        it.closed.await()
      }
    val gate =
      DummyTool("gate") { _, _ ->
        goPause.complete(Unit)
        paused.await()
        "ok"
      }
    val childModel = RecordingLiveModel(ScriptedConn("child") {})
    val parent =
      transferParent(parentConn, childModel, pausingMonitor(paused) { goPause.await() }, gate)

    assertFailsWith<NodeInterruptedException> {
      withTimeout(2.seconds) { parent.runLive(liveContextFor(parent)).toList() }
    }
    assertEquals(0, childModel.connectCalls)
  }

  @Test
  fun runLive_streamPausingWhileQueuedEventsDrain_runsNoLaterToolCall() = runInNode {
    val started = List(3) { CompletableDeferred<Unit>() }
    val go = List(3) { CompletableDeferred<Unit>() }
    val paused = CompletableDeferred<Unit>()
    val allowLookup = CompletableDeferred<Unit>()
    var afterPauseRan = false
    fun notifier(i: Int, text: String) =
      DummyTool("n$i") { _, _ ->
        flow {
          started[i].complete(Unit)
          go[i].await()
          emit(Event(content = modelMessage(text)))
        }
      }
    val conn =
      ScriptedConn("c") {
        emit(functionCallsResponse("n0", "n1", "monitor"))
        started.forEach { it.await() }
        emit(modelFunctionCallResponse("lookup", id = "c4"))
        emit(modelFunctionCallResponse("afterPause", id = "c5"))
        it.closed.await()
      }
    val monitor =
      pausingMonitor(paused) {
        started[2].complete(Unit)
        go[2].await()
      }
    val lookup =
      inTurnTool("lookup") {
        go[0].complete(Unit)
        allowLookup.await()
        "found"
      }
    val afterPause = DummyTool("afterPause") { _, _ -> afterPauseRan = true }
    val agent = agentOn(conn, notifier(0, "msg1"), notifier(1, "msg2"), monitor, lookup, afterPause)

    val texts = mutableListOf<String>()
    assertFailsWith<NodeInterruptedException> {
      agent.runLive(liveContextFor(agent)).collect { event ->
        event.content?.parts?.mapNotNullTo(texts) { it.text }
        if (event.content?.parts?.any { it.text == "msg1" } == true) {
          go[1].complete(Unit)
          go[2].complete(Unit)
          paused.await()
          allowLookup.complete(Unit)
          yield()
          yield()
        }
      }
    }
    assertFalse(afterPauseRan)
    assertTrue("msg2" in texts)
  }

  @Test
  fun runLive_streamPausingBeforeARestartedSessionConnects_pausesWithoutReconnecting() = runInNode {
    val goPause = CompletableDeferred<Unit>()
    val paused = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("first") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        emit(goAway())
        it.closed.await()
      }
    var prepares = 0
    val pauseOnRestart = Instruction { _ ->
      if (++prepares == 2) {
        goPause.complete(Unit)
        paused.await()
      }
      null
    }
    val model = RecordingLiveModel(first, ScriptedConn("second") {})
    val tools = listOf(pausingMonitor(paused) { goPause.await() })
    val agent = LlmAgent("LiveAgent", model = model, tools = tools, instruction = pauseOnRestart)

    assertRunPauses(agent)
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_streamPausingDuringABackgroundTransfer_discardsTheTransferAnswer() =
    runBlocking(InNodeRun) {
      val queue = LiveRequestQueue()
      val started = CompletableDeferred<Unit>()
      val route =
        nonBlockingTool("route", transferTo = "child") {
          started.await()
          "routed"
        }
      val conn =
        ScriptedConn("parent") {
            emit(functionCallsResponse("monitor", "route"))
            it.closed.await()
          }
          .apply { onSendContent = { awaitCancellation() } }
      val childModel = RecordingLiveModel(ScriptedConn("child") {})
      val parent = transferParent(conn, childModel, pausingOnCancelMonitor(started), route)

      assertRunPauses(parent, queue)
      queue.close()
      assertEquals(0, childModel.connectCalls)
      assertEquals(null, queue.receiveRequest())
    }

  @Test
  fun runLive_cancelledDuringApplyHandoverStop_endsWithCancellation() = runInNode {
    val streaming = CompletableDeferred<Unit>()
    val inStopAll = CompletableDeferred<Unit>()
    val releasePause = CompletableDeferred<Unit>()
    val parentConn = transferringParentConn(streaming)
    val monitor = pausingMonitor {
      streaming.complete(Unit)
      withContext(NonCancellable) {
        parentConn.closed.await()
        inStopAll.complete(Unit)
        releasePause.await()
      }
    }
    val parent = transferParent(parentConn, RecordingLiveModel(ScriptedConn("child") {}), monitor)
    assertCancelledAt(parent, inStopAll) { releasePause.complete(Unit) }
  }

  @Test
  fun runLive_closeThatNeverReturns_endsTheRunAfterTheTeardownTimeout() = runTest {
    // runTest's virtual time skips the 10-second close bound; the connection ends at once.
    val connection = RecordingLiveConnection(hangsClose = true)
    val agent = liveAgent(connection)

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(emptyList<Event>(), events)
    assertEquals(1, connection.closeCalls)
    assertTrue(testScheduler.currentTime >= 10_000)
  }

  @Test
  fun runLive_beforeModelCallbackReturningZeroOrSeveralContents_sendsTheOriginal() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent =
      liveAgent(
        connection,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              val original = request.contents.single()
              val rewritten =
                if (original.parts.single().text == "none") emptyList()
                else listOf(original, original)
              CallbackChoice.Continue(request.copy(contents = rewritten))
            }
          ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("none"))
    queue.sendContent(userMessage("two"))
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(listOf("none", "two"), connection.sentTexts())
  }

  @Test
  fun runLive_beforeModelRewriteBreakingTheContentRules_failsNamingTheCallback() = runBlocking {
    val agent =
      liveAgent(
        RecordingLiveConnection(untilClosed = true),
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              CallbackChoice.Continue(
                request.copy(contents = listOf(Content(Role.USER, emptyList())))
              )
            }
          ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    queue.close()

    val error =
      assertFailsWith<IllegalArgumentException> {
        agent.runLive(liveContextFor(agent, queue)).toList()
      }

    assertTrue("before-model callback" in error.message.orEmpty())
  }

  @Test
  fun runLive_restartWhileAStateDeltaIsSaving_stillSavesIt() = runBlocking {
    val inner = InMemorySessionService()
    val slowSessionService =
      object : SessionService by inner {
        override suspend fun appendEvent(session: Session, event: Event): Event {
          delay(100)
          return inner.appendEvent(session, event)
        }
      }
    val key = SessionKey("app", "user", "slow-delta")
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(stateDelta = mapOf("k" to "v")))
    val model =
      RecordingLiveModel(secretTurn(), RecordingLiveConnection(untilClosed = true)) { connects ->
        if (connects == 2) queue.close()
      }
    val agent =
      LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))

    // The block restarts the session while the sender is still saving the delta.
    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = inner.createSession(key),
          sessionService = slowSessionService,
        )
      )
      .toList()

    assertEquals("v", checkNotNull(inner.getSession(key)).state["k"])
  }

  @Test
  fun runLive_callerClosesAndCloseNeverReturns_closesOnceWithinTheBound() = runTest {
    // runTest's virtual time skips the 10-second close bound.
    val connection = RecordingLiveConnection(untilClosed = true, hangsClose = true)
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(1, connection.closeCalls)
    assertTrue(testScheduler.currentTime < 20_000)
  }

  @Test
  fun runLive_callerClosesAndTheConnectionNeverEnds_endsAfterTheTeardownTimeout() = runTest {
    val connection =
      object : LiveConnection {
        override suspend fun sendHistory(history: List<Content>) {}

        override suspend fun sendContent(content: Content, partial: Boolean) {}

        override suspend fun sendRealtime(input: RealtimeInput) {}

        override fun receive(): Flow<LlmResponse> = flow { awaitCancellation() }

        override suspend fun closeSession() {
          awaitCancellation()
        }
      }
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.close()

    // Bounded so a regression fails here instead of hanging the suite.
    withTimeout(60.seconds) { agent.runLive(liveContextFor(agent, queue)).toList() }

    assertTrue(testScheduler.currentTime < 20_000)
  }

  @Test
  fun runLive_contextWithoutALiveRequestQueue_failsBeforeConnecting(): Unit = runBlocking {
    val model = RecordingLiveModel(RecordingLiveConnection())
    val agent = LlmAgent(name = "LiveAgent", model = model)
    val context =
      InvocationContext(
        agent = agent,
        session = InMemorySessionService().createSession(SessionKey("app", "user", "no-queue")),
      )

    val error = assertFailsWith<IllegalStateException> { agent.runLive(context).toList() }

    assertEquals("a live run needs a live request queue on its context", error.message)
    assertEquals(0, model.connectCalls)
  }

  @Test
  fun executeLive_requestPreparationEndsTheInvocation_doesNotConnect() = runBlocking {
    val model = RecordingLiveModel(RecordingLiveConnection(listOf(turnComplete())))
    val agent = LlmAgent(name = "LiveAgent", model = model)
    val context = liveContextFor(agent)
    val ending =
      object : LlmRequestProcessor {
        override suspend fun process(
          context: InvocationContext,
          request: LlmRequest,
          emitEvent: suspend (Event) -> Unit,
        ): LlmRequest {
          context.isEndOfInvocation = true
          return request
        }
      }

    LlmAgentTurn(agent, context, listOf(ending), emptyList()).executeLive().toList()

    assertEquals(0, model.connectCalls)
  }

  @Test
  fun runLive_beforeModelCallback_screensEachTypedMessageOnItsOwn() = runBlocking {
    // Partial input is screened too; nothing is screened at connect time.
    val screened = mutableListOf<List<Content>>()
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent =
      liveAgent(
        connection,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              screened += request.contents
              CallbackChoice.Continue(request)
            }
          ),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first"))
    queue.sendContent(userMessage("second"), partial = true)
    queue.close()

    agent.runLive(liveContextFor(agent, queue, session = sessionWithEarlierMessage())).toList()

    assertEquals(listOf(listOf(userMessage("first")), listOf(userMessage("second"))), screened)
    assertEquals(listOf("first", "second"), connection.sentTexts())
  }

  @Test
  fun runLive_beforeModelCallbackBlocksATypedMessage_skipsItsSendAndCompletesTheTurn() =
    runBlocking {
      val refusal = modelMessage("not allowed")
      val connection = RecordingLiveConnection(untilClosed = true)
      val agent =
        liveAgent(connection, beforeModelCallbacks = listOf(blockText("blocked", refusal)))
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("blocked"))
      queue.sendContent(userMessage("fine"))
      queue.close()

      val events = agent.runLive(liveContextFor(agent, queue)).toList()

      assertEquals(listOf("fine"), connection.sentTexts())
      val blocked = events.single { it.content == refusal }
      assertEquals(agent.name, blocked.author)
      assertEquals(true, blocked.turnComplete)
      assertEquals("v", blocked.actions.stateDelta["k"])
    }

  @Test
  fun runLive_beforeModelCallbackBlocks_savesItsTextToOutputKey() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent =
      liveAgent(
        connection,
        outputKey = "answer",
        beforeModelCallbacks = listOf(blockText("blocked", modelMessage("refused"))),
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("blocked"))
    queue.close()

    val event = agent.runLive(liveContextFor(agent, queue)).toList().single()

    assertEquals("refused", event.actions.stateDelta["answer"])
  }

  @Test
  fun runLive_beforeModelCallbackRewritesATypedMessage_sendsTheRewrite() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val agent = liveAgent(connection, beforeModelCallbacks = listOf(redactingCallback()))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("card 4111"))
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(listOf("card ****"), connection.sentTexts())
  }

  @Test
  fun runLive_beforeModelCallbackStateWriteOnTypedInput_reachesTheSession() = runBlocking {
    val connection = RecordingLiveConnection(untilClosed = true)
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "callback-state")
    val agent =
      liveAgent(connection, beforeModelCallbacks = listOf(writeStateAndContinue("k", "v")))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    queue.close()

    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    val stored = checkNotNull(sessionService.getSession(key))
    assertEquals("v", stored.state["k"])
    // The session holds the user turn plus the callback's state event.
    assertEquals(2, stored.events.size)
    assertTrue(stored.events.any { it.author == Role.USER })
    assertTrue(stored.events.any { it.author == agent.name })
    assertEquals(listOf("hi"), connection.sentTexts())
  }

  @Test
  fun runLive_afterModelCallbackStateWriteOnOutputTranscription_reachesTheSession() = runBlocking {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "after-model-state")
    val agent =
      liveAgent(
        RecordingLiveConnection(
          listOf(
            LlmResponse(outputTranscription = Transcription(text = "hi"), partial = true),
            turnComplete(),
          )
        ),
        afterModelCallbacks =
          listOf(
            AfterModelCallback { callbackContext, response ->
              callbackContext.updateState("k", "v")
              response
            }
          ),
      )

    agent
      .runLive(
        liveContextFor(
          agent,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    val stored = checkNotNull(sessionService.getSession(key))
    assertEquals("v", stored.state["k"])
    assertEquals(agent.name, stored.events.single().author)
  }

  @Test
  fun runLive_afterModelCallbackStateWriteOnANonPartialFrame_ridesOnItsEvent() = runBlocking {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "after-model-final")
    val agent =
      liveAgent(
        RecordingLiveConnection(
          listOf(LlmResponse(outputTranscription = Transcription(text = "hi")), turnComplete())
        ),
        afterModelCallbacks =
          listOf(
            AfterModelCallback { callbackContext, response ->
              callbackContext.updateState("k", "v")
              response
            }
          ),
      )

    val events =
      agent
        .runLive(
          liveContextFor(
            agent,
            session = sessionService.createSession(key),
            sessionService = sessionService,
          )
        )
        .toList()

    // The caller saves this non-partial event itself, so the turn saves nothing of its own.
    assertEquals("v", events.first { it.outputTranscription != null }.actions.stateDelta["k"])
    assertEquals(emptyList<Event>(), checkNotNull(sessionService.getSession(key)).events)
  }

  @Test
  fun runLive_afterModelCallback_seesTheTurnsOutputTranscriptionSoFar() = runBlocking {
    // A finished chunk or a completed turn starts the next screening from nothing.
    val seen = mutableListOf<String?>()
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(outputTranscription = Transcription(text = "Hel")),
          LlmResponse(outputTranscription = Transcription(text = "lo")),
          outputTranscription("Hello", finished = true),
          turnComplete(),
        ),
        listOf(LlmResponse(outputTranscription = Transcription(text = "Bye")), turnComplete()),
      )
    val agent =
      liveAgent(
        connection,
        afterModelCallbacks =
          listOf(
            AfterModelCallback { _, response ->
              seen += response.outputTranscription?.text
              response
            }
          ),
      )
    val model = agent.model as RecordingLiveModel

    agent.runLive(liveContextFor(agent)).toList()

    assertEquals(listOf("Hel", "Hello", "Bye"), seen)
    // Returning the screened response unchanged lets the output through without a restart.
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_afterModelCallback_skipsResponsesWithoutOutputTranscription() = runBlocking {
    var calls = 0
    val connection =
      RecordingLiveConnection(listOf(LlmResponse(content = modelMessage("hi")), turnComplete()))
    val agent =
      liveAgent(
        connection,
        afterModelCallbacks =
          listOf(
            AfterModelCallback { _, response ->
              calls++
              response
            }
          ),
      )

    agent.runLive(liveContextFor(agent)).toList()

    assertEquals(0, calls)
  }

  @Test
  fun runLive_afterModelCallbackReplacesTheOutput_restartsWithoutTheResumptionHandle() =
    runBlocking {
      val redacted = modelMessage("redacted")
      val first =
        RecordingLiveConnection(
          listOf(
            LlmResponse(outputTranscription = Transcription(text = "secret")),
            LlmResponse(content = modelMessage("never seen")),
            turnComplete(),
          )
        )
      val second = RecordingLiveConnection(listOf(turnComplete()))
      val model = RecordingLiveModel(first, second)
      val agent =
        LlmAgent(
          name = "LiveAgent",
          model = model,
          afterModelCallbacks =
            listOf(
              AfterModelCallback { _, response ->
                if (response.outputTranscription?.text == "secret") LlmResponse(content = redacted)
                else response
              }
            ),
        )
      val runConfig =
        RunConfig(
          live =
            LiveRunConfig(
              sessionResumption = SessionResumptionConfig(handle = "h-1", transparent = true)
            )
        )

      val events = agent.runLive(liveContextFor(agent, runConfig = runConfig)).toList()

      assertEquals(true, events.single { it.content == redacted }.turnComplete)
      assertTrue(events.none { it.content == modelMessage("never seen") })
      assertTrue(first.closeCalls > 0)
      assertEquals(
        listOf(
          SessionResumptionConfig(handle = "h-1", transparent = true),
          SessionResumptionConfig(transparent = true),
        ),
        model.connectedRequests.map { it.liveConnectConfig.sessionResumption },
      )
    }

  @Test
  fun runLive_beforeModelCallbackBlocksFinishedInputTranscription_emitsItThenRestarts() =
    runBlocking {
      val screened = mutableListOf<String?>()
      val refusal = modelMessage("not allowed")
      val first =
        RecordingLiveConnection(
          listOf(
            LlmResponse(inputTranscription = Transcription(text = "forbid")),
            inputTranscription("forbidden", finished = true),
            LlmResponse(content = modelMessage("never seen")),
            turnComplete(),
          )
        )
      val second = RecordingLiveConnection(listOf(turnComplete()))
      val model = RecordingLiveModel(first, second)
      val agent =
        LlmAgent(
          name = "LiveAgent",
          model = model,
          beforeModelCallbacks =
            listOf(
              BeforeModelCallback { _, request ->
                val text = request.contents.single().parts.single().text
                screened += text
                if (text == "forbidden") CallbackChoice.Break(LlmResponse(content = refusal))
                else CallbackChoice.Continue(request)
              }
            ),
        )

      val events = agent.runLive(liveContextFor(agent)).toList()

      assertEquals(listOf<String?>("forbidden"), screened)
      val heardAt = events.indexOfFirst { it.inputTranscription?.finished == true }
      val blockedAt = events.indexOfFirst { it.content == refusal }
      assertTrue(heardAt in 0 until blockedAt)
      assertEquals(true, events[blockedAt].turnComplete)
      assertTrue(events.none { it.content == modelMessage("never seen") })
      assertEquals(2, model.connectCalls)
    }

  @Test
  fun runLive_blockedTurnWithInputQueuedBeforeAnUpFrontClose_restartsAndSendsTheRest() =
    runBlocking {
      val firstSent = CompletableDeferred<Unit>()
      // Blocks its turn once it reads the first input, while that input's write is still open.
      val first =
        object : SingleCollectorLiveConnection() {
          override fun responses(): Flow<LlmResponse> = flow {
            firstSent.await()
            emit(LlmResponse(outputTranscription = Transcription(text = "secret")))
            awaitCancellation()
          }

          override suspend fun sendHistory(history: List<Content>) {}

          override suspend fun sendContent(content: Content, partial: Boolean) {
            firstSent.complete(Unit)
            awaitCancellation()
          }

          override suspend fun sendRealtime(input: RealtimeInput) {}

          override suspend fun closeSession() {}
        }
      val second = RecordingLiveConnection(untilClosed = true)
      val model = RecordingLiveModel(first, second)
      val agent =
        LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("first"))
      queue.sendContent(userMessage("second"))
      // A close sent up front still delivers the input queued before it.
      queue.close()

      withTimeout(10.seconds) { agent.runLive(liveContextFor(agent, queue)).toList() }

      assertEquals(2, model.connectCalls)
      assertTrue("second" in second.sentTexts())
    }

  @Test
  fun runLive_turnBlockedAfterTheSenderReadTheClose_endsWithoutReconnecting() = runBlocking {
    val closed = CompletableDeferred<Unit>()
    // Blocks its turn only after the sender has read the caller's close and closed the session.
    val first =
      object : SingleCollectorLiveConnection() {
        override fun responses(): Flow<LlmResponse> = flow {
          closed.await()
          emit(LlmResponse(outputTranscription = Transcription(text = "secret")))
        }

        override suspend fun sendHistory(history: List<Content>) {}

        override suspend fun sendContent(content: Content, partial: Boolean) {}

        override suspend fun sendRealtime(input: RealtimeInput) {}

        override suspend fun closeSession() {
          closed.complete(Unit)
        }
      }
    val model = RecordingLiveModel(first, RecordingLiveConnection(untilClosed = true))
    val agent =
      LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first"))
    queue.close()

    withTimeout(10.seconds) { agent.runLive(liveContextFor(agent, queue)).toList() }

    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_repeatedRestarts_doNotNestFlows() = runBlocking {
    val queue = LiveRequestQueue()
    val model =
      RecordingLiveModel(
        secretTurn(),
        secretTurn(),
        secretTurn(),
        RecordingLiveConnection(untilClosed = true),
      ) { connects ->
        if (connects == 4) queue.close()
      }
    val agent =
      LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))
    val depths = mutableListOf<Int>()

    agent.runLive(liveContextFor(agent, queue)).collect { event ->
      if (event.content?.parts?.firstOrNull()?.text == "x") {
        depths += Throwable().stackTraceToString().lines().size
      }
    }

    // A nested restart would put more frames between each later session and this collector.
    assertEquals(4, model.connectCalls)
    assertEquals(3, depths.size)
    assertEquals(1, depths.distinct().size)
  }

  @Test
  fun runLive_repeatedGoAwaysWithNoHandle_doNotNestFlows() = runTest {
    val queue = LiveRequestQueue()
    // Each session speaks once, then a handle-less go-away, which reopens a fresh session.
    fun goAwayTurn() =
      RecordingLiveConnection(
        listOf(LlmResponse(content = modelMessage("x"), turnComplete = true), goAway())
      )
    val model =
      RecordingLiveModel(
        goAwayTurn(),
        goAwayTurn(),
        goAwayTurn(),
        RecordingLiveConnection(untilClosed = true),
      ) { connects ->
        if (connects == 4) queue.close()
      }
    val agent = LlmAgent(name = "LiveAgent", model = model)
    val depths = mutableListOf<Int>()

    agent.runLive(liveContextFor(agent, queue)).collect { event ->
      if (event.content?.parts?.firstOrNull()?.text == "x") {
        depths += Throwable().stackTraceToString().lines().size
      }
    }

    // A nested restart would put more frames between each later session and this collector.
    assertEquals(4, model.connectCalls)
    assertEquals(3, depths.size)
    assertEquals(1, depths.distinct().size)
  }

  @Test
  fun runLive_restartedTurnEndingTheInvocation_skipsAfterAgentCallbacks() = runBlocking {
    val queue = LiveRequestQueue()
    // The input arrives only after the first session ends, so only the restarted turn screens it.
    val model =
      RecordingLiveModel(secretTurn(), RecordingLiveConnection(untilClosed = true)) { connects ->
        if (connects == 2) {
          queue.sendContent(userMessage("bye"))
          queue.close()
        }
      }
    var afterAgentCalls = 0
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = model,
        afterModelCallbacks = listOf(blockSecret()),
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { callbackContext, request ->
              if (request.contents.single().parts.single().text == "bye") {
                callbackContext.endInvocation()
              }
              CallbackChoice.Continue(request)
            }
          ),
        afterAgentCallbacks =
          listOf(
            AfterAgentCallback { _ ->
              afterAgentCalls++
              CallbackChoice.Continue(Unit)
            }
          ),
      )

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertEquals(0, afterAgentCalls)
  }

  @Test
  fun runLive_restart_keepsReadingTheSameQueue() = runBlocking {
    val queue = LiveRequestQueue()
    val first =
      RecordingLiveConnection(
        listOf(LlmResponse(outputTranscription = Transcription(text = "secret")), turnComplete())
      )
    val second = RecordingLiveConnection(untilClosed = true)
    // The input arrives only after the first sender has stopped, so only the restart can read it.
    val model =
      RecordingLiveModel(first, second) { connects ->
        if (connects == 2) {
          queue.sendContent(userMessage("after restart"))
          queue.close()
        }
      }
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = model,
        afterModelCallbacks =
          listOf(
            AfterModelCallback { _, response ->
              if (response.outputTranscription?.text == "secret")
                LlmResponse(content = modelMessage("x"))
              else response
            }
          ),
      )

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(emptyList<String>(), first.sentTexts())
    assertEquals(listOf("after restart"), second.sentTexts())
  }

  @Test
  fun runLive_restartAfterABlockedTurn_replaysItEvenWhenTheCallerStoresItSlowly() = runBlocking {
    val first =
      RecordingLiveConnection(
        listOf(LlmResponse(outputTranscription = Transcription(text = "secret")), turnComplete())
      )
    val second = RecordingLiveConnection(listOf(turnComplete()))
    val model = RecordingLiveModel(first, second)
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = model,
        afterModelCallbacks =
          listOf(
            AfterModelCallback { _, response ->
              if (response.outputTranscription?.text == "secret") {
                LlmResponse(content = modelMessage("redacted"))
              } else {
                response
              }
            }
          ),
      )
    val sessionService = InMemorySessionService()
    val context =
      liveContextFor(
        agent,
        session = sessionService.createSession(SessionKey("app", "user", "slow")),
        sessionService = sessionService,
      )

    // Stores each final event after a delay, as a runner writing to a remote session would.
    agent.runLive(context).collect { event ->
      if (!event.partial) {
        delay(100)
        val unused = sessionService.appendEvent(context.session, event)
      }
    }

    assertEquals(2, model.connectCalls)
    val replayed = model.connectedRequests[1].contents.flatMap { it.parts }.mapNotNull { it.text }
    assertTrue("redacted" in replayed)
  }

  @Test
  fun runLive_afterModelCallbackBlocksByCopyingAPartialChunk_emitsAFinalTurnWithoutTheTranscript() =
    runBlocking {
      val redacted = modelMessage("redacted")
      val agent =
        LlmAgent(
          name = "LiveAgent",
          model = RecordingLiveModel(partialSecretTurn(), RecordingLiveConnection(listOf())),
          outputKey = "answer",
          afterModelCallbacks =
            listOf(
              AfterModelCallback { _, response ->
                if (response.outputTranscription?.text == "secret") {
                  response.copy(content = redacted)
                } else {
                  response
                }
              }
            ),
        )

      val events = agent.runLive(liveContextFor(agent)).toList()

      val blocked = events.single { it.content == redacted }
      assertEquals(true, blocked.turnComplete)
      assertEquals(false, blocked.partial)
      assertNull(blocked.outputTranscription)
      assertEquals("redacted", blocked.actions.stateDelta["answer"])
    }

  @Test
  fun runLive_afterModelCallbackReplacesTheTranscript_blockedTurnKeepsTheReplacement() =
    runBlocking {
      val removed = Transcription(text = "[removed]", finished = true)
      val agent =
        LlmAgent(
          name = "LiveAgent",
          model = RecordingLiveModel(partialSecretTurn(), RecordingLiveConnection(listOf())),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { _, response ->
                if (response.outputTranscription?.text == "secret") {
                  response.copy(outputTranscription = removed)
                } else {
                  response
                }
              }
            ),
        )

      val events = agent.runLive(liveContextFor(agent)).toList()

      val blocked = events.single { it.turnComplete && it.outputTranscription != null }
      assertEquals(false, blocked.partial)
      assertEquals(removed, blocked.outputTranscription)
    }

  @Test
  fun runLive_customToolTransfer_doesNotRunTheTargetTurnBased() = runTest {
    var childModelCalls = 0
    var childConnects = 0
    val childModel =
      object : Model {
        override val name = "child-model"

        override suspend fun connect(request: LlmRequest): LiveConnection {
          childConnects++
          return RecordingLiveConnection(listOf(turnComplete()))
        }

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {
            childModelCalls++
          }
      }
    val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
    // A custom tool can also request a transfer without calling transfer_to_agent.
    val handOff =
      DummyTool("hand_off") { toolContext, _ ->
        toolContext.actions.transferToAgent = "child"
        mapOf("status" to "ok")
      }
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(
            content =
              Content(
                Role.MODEL,
                listOf(Part(functionCall = FunctionCall("hand_off", emptyMap(), id = "t1"))),
              )
          ),
          turnComplete(),
        )
      )
    val root =
      LlmAgent(
        name = "root",
        description = "Transfers mid-conversation.",
        model = RecordingLiveModel(connection),
        tools = listOf(handOff),
        subAgents = listOf(child),
      )

    root.runLive(liveContextFor(root)).toList()

    // Running the target turn-based would call its model with the parent's live queue in hand.
    assertEquals(0, childModelCalls)
    assertEquals(1, childConnects)
  }

  @Test
  fun runLive_stateDelta_reachesTheSession() = runBlocking {
    val agent = liveAgent(RecordingLiveConnection(untilClosed = true))
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "state-session")
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(stateDelta = mapOf("k" to "v")))
    queue.close()

    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    assertEquals("v", sessionService.getSession(key)?.state?.get("k"))
  }

  @Test
  fun runLive_queuedInputs_storeEachAnswerBeforeTheNextInput(): Unit = runBlocking {
    val firstTurn = "hi"
    val firstAnswer = "first"
    val secondTurn = "and then?"
    val secondAnswer = "second"
    val agent =
      liveAgent(
        DummyLiveConnection(
          listOf(
            awaitText(firstTurn),
            Respond(LlmResponse(content = modelMessage(firstAnswer))),
            Respond(turnComplete()),
            awaitText(secondTurn),
            Respond(LlmResponse(content = modelMessage(secondAnswer))),
            Respond(turnComplete()),
          )
        )
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage(firstTurn))
    queue.sendContent(userMessage(secondTurn))

    val texts = storedTextsOfLiveRun(agent, queue, lastText = secondAnswer)

    assertThat(texts).containsExactly(firstTurn, firstAnswer, secondTurn, secondAnswer).inOrder()
  }

  @Test
  fun runLive_inputDuringAStreamedAnswer_doesNotWaitForTheAnswerToEnd() = runBlocking {
    val firstTurn = "hi"
    val secondTurn = "and then?"
    val lastAnswer = "done"
    val chunks = List(50) { Respond(LlmResponse(content = modelMessage("chunk"), partial = true)) }
    val connection =
      DummyLiveConnection(
        listOf(awaitText(firstTurn)) +
          chunks +
          listOf(
            Respond(turnComplete()),
            awaitText(secondTurn),
            Respond(LlmResponse(content = modelMessage(lastAnswer))),
            Respond(turnComplete()),
          )
      )
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage(firstTurn))
    var seen = 0
    var seenWhenSent: Int? = null

    agent.runLive(liveContextFor(agent, queue)).collect { event ->
      if (++seen == 5) queue.sendContent(userMessage(secondTurn))
      if (seenWhenSent == null && connection.sent.any { it.isText(secondTurn) }) {
        seenWhenSent = seen
      }
      if (event.content?.parts?.firstOrNull()?.text == lastAnswer) queue.close()
    }

    // The second input reached the model while the first answer was still streaming.
    assertThat(seenWhenSent).isLessThan(chunks.size)
  }

  @Test
  fun runLive_firstTypedTurn_waitsForAnAnswerAlreadyArriving(): Unit = runBlocking {
    val openingReply = "welcome back"
    val turn = "hi"
    val answer = "first"
    val agent =
      liveAgent(
        DummyLiveConnection(
          listOf(
            // The opening reply, as to resent history, arrives before any input.
            Respond(LlmResponse(content = modelMessage(openingReply))),
            Respond(turnComplete()),
            awaitText(turn),
            Respond(LlmResponse(content = modelMessage(answer))),
            Respond(turnComplete()),
          )
        )
      )
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage(turn))

    val texts = storedTextsOfLiveRun(agent, queue, lastText = answer)

    // The model's opening reply was already arriving, so it is stored before the first typed turn.
    assertThat(texts).containsExactly(openingReply, turn, answer).inOrder()
  }

  @Test
  fun runLive_dropAfterTheUserTurnIsStored_doesNotStoreItTwice() = runTest {
    val committed = CompletableDeferred<Unit>()
    val sessionService = CommitThenYieldSessionService({ it.author == Role.USER }, committed)
    val key = SessionKey("app", "user", "replay-user")
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    val firstSent = mutableListOf<String>()
    val secondSent = mutableListOf<String>()
    val first =
      ScriptedConn("c0") {
        committed.await()
        throw connectionDrop()
      }
    first.onSendContent = { c -> firstSent += c.parts.mapNotNull { it.text } }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendContent = { c -> secondSent += c.parts.mapNotNull { it.text } }
    val agent = LlmAgent(name = "live_agent", model = RecordingLiveModel(first, second))
    val context =
      liveContextFor(
        agent,
        queue,
        session = sessionService.createSession(key),
        sessionService = sessionService,
        runConfig =
          RunConfig(
            live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1"))
          ),
      )

    agent.runLive(context).toList()

    // The cancelled sender never writes to c0; the resumed c1 receives the replayed turn.
    assertEquals(emptyList<String>(), firstSent)
    assertEquals(listOf("hi"), secondSent)
    val stored = checkNotNull(sessionService.getSession(key))
    assertEquals(1, stored.events.count { it.author == Role.USER })
  }

  @Test
  fun runLive_dropAfterACallbacksStateIsStored_doesNotStoreItTwice() = runTest {
    val committed = CompletableDeferred<Unit>()
    val sessionService =
      CommitThenYieldSessionService({ it.actions.stateDelta["k"] == "v" }, committed)
    val key = SessionKey("app", "user", "replay-delta")
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    var callbackRuns = 0
    val countingCallback = BeforeModelCallback { callbackContext, request ->
      callbackRuns++
      callbackContext.updateState("k", "v")
      CallbackChoice.Continue(request)
    }
    val firstSent = mutableListOf<String>()
    val secondSent = mutableListOf<String>()
    val first =
      ScriptedConn("c0") {
        committed.await()
        throw connectionDrop()
      }
    first.onSendContent = { c -> firstSent += c.parts.mapNotNull { it.text } }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendContent = { c -> secondSent += c.parts.mapNotNull { it.text } }
    val agent =
      LlmAgent(
        name = "live_agent",
        model = RecordingLiveModel(first, second),
        beforeModelCallbacks = listOf(countingCallback),
      )
    val context =
      liveContextFor(
        agent,
        queue,
        session = sessionService.createSession(key),
        sessionService = sessionService,
        runConfig =
          RunConfig(
            live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1"))
          ),
      )

    agent.runLive(context).toList()

    // The replay reuses the screened content, so the callback runs once and c1 receives the turn.
    assertEquals(emptyList<String>(), firstSent)
    assertEquals(listOf("hi"), secondSent)
    assertEquals(1, callbackRuns)
    val stored = checkNotNull(sessionService.getSession(key))
    assertEquals(1, stored.events.count { it.actions.stateDelta["k"] == "v" })
  }

  @Test
  fun runLive_sessionAppendThatTimesOut_failsTheRunWithAClearError() =
    runTest(timeout = 20.seconds) {
      val inner = InMemorySessionService()
      val sessionService =
        object : SessionService by inner {
          override suspend fun appendEvent(session: Session, event: Event): Event =
            awaitCancellation()
        }
      val key = SessionKey("app", "user", "hung-append")
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("hi"))
      queue.close()
      val connection = ScriptedConn("c0") { it.closed.await() }
      val agent = LlmAgent(name = "live_agent", model = RecordingLiveModel(connection))
      val context =
        liveContextFor(
          agent,
          queue,
          session = inner.createSession(key),
          sessionService = sessionService,
        )

      // A timed-out append leaves the session state unknown, so the run fails rather than continue.
      val failure = assertFailsWith<IllegalStateException> { agent.runLive(context).toList() }

      assertTrue(testScheduler.currentTime >= 10_000, "did not wait the append timeout first")
      assertTrue(
        failure.message?.contains("did not finish") == true,
        "the failure did not explain itself: ${failure.message}",
      )
      assertTrue(failure.message?.contains("hi") != true, "the error echoed the payload")
    }

  @Test
  fun runLive_stateWrites_addNoEventToTheStream() = runBlocking {
    val agent =
      liveAgent(
        RecordingLiveConnection(untilClosed = true),
        beforeModelCallbacks = listOf(writeStateAndContinue("c", "d")),
      )
    val sessionService = InMemorySessionService()
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(stateDelta = mapOf("k" to "v")))
    queue.sendContent(userMessage("typed"))
    queue.close()

    val events =
      agent
        .runLive(
          liveContextFor(
            agent,
            queue,
            session = sessionService.createSession(SessionKey("app", "user", "no-extra-events")),
            sessionService = sessionService,
          )
        )
        .toList()

    assertEquals(emptyList<Event>(), events)
  }

  @Test
  fun runLive_agentWithSubAgents_isOfferedTransferToAgent() = runBlocking {
    val model = RecordingLiveModel(RecordingLiveConnection(untilClosed = true))
    val agent =
      LlmAgent(
        name = "LiveAgent",
        model = model,
        subAgents =
          listOf(LlmAgent(name = "Helper", description = "Helps.", model = DummyModel("helper"))),
      )
    val queue = LiveRequestQueue()
    queue.close()

    agent.runLive(liveContextFor(agent, queue)).toList()

    val offered =
      model.connectedRequests.single().config.tools.orEmpty().flatMap {
        it.functionDeclarations.orEmpty()
      }
    assertTrue(offered.any { it.name == TRANSFER_TO_AGENT_TOOL_NAME })
  }

  @Test
  fun runLive_stateDeltaWithoutASessionService_isDroppedWithoutFailingTheRun() = runBlocking {
    val agent = liveAgent(RecordingLiveConnection(untilClosed = true))
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(stateDelta = mapOf("k" to "v")))
    queue.close()

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(emptyList<Event>(), events)
  }

  @Test
  fun runLive_turnComplete_carriesInteractionStatusReasonAndSessionIdToTheEvent() = runBlocking {
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(
            turnComplete = true,
            turnCompleteReason = TurnCompleteReason.NEED_MORE_INPUT,
            interactionStatus = InteractionStatus.IN_PROGRESS,
            liveSessionId = "live-1",
          )
        )
      )
    val agent = liveAgent(connection)

    val event = agent.runLive(liveContextFor(agent)).toList().single { it.turnComplete }

    assertEquals(TurnCompleteReason.NEED_MORE_INPUT, event.turnCompleteReason)
    assertEquals(InteractionStatus.IN_PROGRESS, event.interactionStatus)
    assertEquals("live-1", event.liveSessionId)
  }

  @Test
  fun runLive_outputKey_savesNonPartialFinalText() = runBlocking {
    val agent =
      outputKeyAgent(LlmResponse(content = Content(Role.MODEL, listOf(Part(text = "done")))))
    val saved = mutableListOf<Any?>()

    // Read on arrival: a save made after emitting would still show on the retained event.
    agent.runLive(liveContextFor(agent)).collect { saved += it.actions.stateDelta["answer"] }

    assertEquals(listOf("done", null), saved)
  }

  @Test
  fun runLive_outputKey_skipsPartialText() = runBlocking {
    val agent =
      outputKeyAgent(
        LlmResponse(content = Content(Role.MODEL, listOf(Part(text = "do"))), partial = true)
      )

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertNull(events.single { it.partial }.actions.stateDelta["answer"])
  }

  @Test
  fun runLive_outputKey_skipsUserAuthoredText() = runBlocking {
    // The user's words arrive as live events; the author check keeps them out of the output key.
    val agent =
      outputKeyAgent(LlmResponse(content = Content(Role.USER, listOf(Part(text = "book it")))))

    val events = agent.runLive(liveContextFor(agent)).toList()

    assertEquals(listOf(null, null), events.map { it.actions.stateDelta["answer"] })
  }

  @Test
  fun runLive_contentResponse_carriesLiveSessionIdButNoTurnSignals() = runBlocking {
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(
            content = Content(Role.MODEL, listOf(Part(text = "hi"))),
            liveSessionId = "live-1",
          )
        )
      )
    val agent = liveAgent(connection)

    val event = agent.runLive(liveContextFor(agent)).toList().single()

    assertEquals("live-1", event.liveSessionId)
    assertNull(event.turnCompleteReason)
    assertNull(event.interactionStatus)
  }

  @Test
  fun runAsync_streamingStep_eachEmittedEventGetsItsOwnActionsSnapshot() = runBlocking {
    // Each emitted event must carry its own EventActions, isolating already-emitted partials.
    val streamingModel =
      DummyModel(
        "streaming-model",
        listOf(
          flowOf(
            LlmResponse(content = modelMessage("a"), partial = true),
            LlmResponse(content = modelMessage("b"), partial = true),
            LlmResponse(content = modelMessage("ab")),
          )
        ),
      )
    val agent = LlmAgent(name = "test-agent", model = streamingModel, outputKey = "output")
    val runner = InMemoryRunner(agent = agent)

    val modelEvents =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(streamingMode = StreamingMode.SSE),
        )
        .toList()
        .filter { it.author == "test-agent" }

    // Two partials followed by the aggregated final event, each with a distinct EventActions.
    assertEquals(3, modelEvents.size)
    assertNotSame(modelEvents[0].actions, modelEvents[1].actions)
    assertNotSame(modelEvents[1].actions, modelEvents[2].actions)
    assertNotSame(modelEvents[0].actions, modelEvents[2].actions)

    // The final-response event writes outputKey into its own snapshot, not the earlier partials'.
    assertEquals("ab", modelEvents[2].actions.stateDelta["output"])
    assertNull(modelEvents[0].actions.stateDelta["output"])
    assertNull(modelEvents[1].actions.stateDelta["output"])
  }

  @Test
  fun runAsync_streamingSteps_shareOneEventIdPerModelResponse() = runBlocking {
    // Clients such as the Dev UI replace a reply's streamed rows with its complete event by id.
    val call = FunctionCall(name = "lookup", id = "call_1")
    val streamingModel =
      DummyModel(
        "streaming-model",
        listOf(
          flowOf(
            LlmResponse(
              content = Content(Role.MODEL, listOf(Part(functionCall = call))),
              partial = true,
            ),
            LlmResponse(content = Content(Role.MODEL, listOf(Part(functionCall = call)))),
          ),
          flowOf(
            LlmResponse(content = modelMessage("a"), partial = true),
            LlmResponse(content = modelMessage("b"), partial = true),
            LlmResponse(content = modelMessage("ab")),
          ),
        ),
      )
    val agent =
      LlmAgent(
        name = "test-agent",
        model = streamingModel,
        tools = listOf(DummyTool(name = "lookup")),
      )
    val runner = InMemoryRunner(agent = agent)

    val events =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(streamingMode = StreamingMode.SSE),
        )
        .toList()
        .filter { it.author == "test-agent" }

    val callIds = events.filter { it.functionCalls().isNotEmpty() }.map { it.id }
    val responseIds = events.filter { it.functionResponses().isNotEmpty() }.map { it.id }
    val textIds =
      events.filter { it.content?.parts.orEmpty().any { p -> p.text != null } }.map { it.id }
    assertEquals(2, callIds.size)
    assertEquals(1, callIds.toSet().size)
    assertEquals(3, textIds.size)
    assertEquals(1, textIds.toSet().size)
    // The tool response and the second model response each start a new id.
    assertEquals(3, (callIds + responseIds + textIds).toSet().size)
  }

  @Test
  fun runAsync_oneCallWithTwoCompleteResponses_givesEachItsOwnId() = runBlocking {
    // Both complete events are saved, and RoomSessionService keys rows by event id.
    val streamingModel =
      DummyModel(
        "streaming-model",
        listOf(
          flowOf(
            LlmResponse(content = modelMessage("a"), partial = true),
            LlmResponse(content = modelMessage("a")),
            LlmResponse(content = modelMessage("b"), partial = true),
            LlmResponse(content = modelMessage("b")),
          )
        ),
      )
    val runner = InMemoryRunner(agent = LlmAgent(name = "test-agent", model = streamingModel))

    val events =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(streamingMode = StreamingMode.SSE),
        )
        .toList()
        .filter { it.author == "test-agent" }

    assertEquals(listOf(true, false, true, false), events.map { it.partial })
    assertEquals(events[0].id, events[1].id)
    assertEquals(events[2].id, events[3].id)
    assertNotEquals(events[1].id, events[3].id)
  }

  @Test
  fun runLive_withSaveLiveBlob_recordsTheInterruptedChunkInTheBargeInsRecording() = runBlocking {
    val artifacts = InMemoryArtifactService()
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(content = modelAudio(1, 2)),
          LlmResponse(content = modelAudio(3), interrupted = true),
          LlmResponse(content = modelAudio(4)),
          turnComplete(),
        )
      )
    val agent = liveAgent(connection)
    val context =
      liveContextFor(
        agent,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    // The barge-in saves the chunk it carried; audio after it goes to the turn end's recording.
    val recordings = events.filter { it.content?.parts?.firstOrNull()?.fileData != null }
    assertEquals(
      listOf(listOf<Byte>(1, 2, 3), listOf<Byte>(4)),
      recordings.map { artifacts.storedBytes(it, context.session.key)?.toList() },
    )
  }

  @Test
  fun runLive_withSaveLiveBlobButNoArtifactService_keepsNoAudio() = runBlocking {
    val agent = liveAgent(RecordingLiveConnection(listOf(LlmResponse(content = modelAudio(1, 2)))))
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    queue.close()
    val context =
      liveContextFor(agent, queue, runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)))

    val unused = agent.runLive(context).toList()

    // With nowhere to save a recording, neither side's audio is held for one.
    val liveRun = checkNotNull(context.liveRun)
    assertEquals(0, liveRun.inputRealtimeCache.take().size)
    assertEquals(0, liveRun.outputRealtimeCache.take().size)
  }

  private fun modelAudio(vararg bytes: Byte) =
    Content(
      role = Role.MODEL,
      parts = listOf(Part(inlineData = Blob(mimeType = "audio/pcm;rate=24000", data = bytes))),
    )

  private fun liveAgent(
    connection: LiveConnection,
    outputKey: String? = null,
    beforeModelCallbacks: List<BeforeModelCallback> = emptyList(),
    afterModelCallbacks: List<AfterModelCallback> = emptyList(),
  ) =
    LlmAgent(
      name = "LiveAgent",
      description = "Answers live.",
      model = RecordingLiveModel(connection),
      outputKey = outputKey,
      beforeModelCallbacks = beforeModelCallbacks,
      afterModelCallbacks = afterModelCallbacks,
    )

  private fun toolAgent(connection: LiveConnection) =
    LlmAgent(
      name = "LiveAgent",
      description = "Answers live.",
      model = RecordingLiveModel(connection),
      tools = listOf(DummyTool("my_function", onRun = { _, _ -> mapOf("response" to "done") })),
    )

  private fun outputKeyAgent(response: LlmResponse) =
    liveAgent(RecordingLiveConnection(listOf(response, turnComplete())), outputKey = "answer")

  /** A model turn that calls `my_function`, then completes. */
  private fun toolCallTurn(liveSessionId: String? = null): List<LlmResponse> =
    listOf(
      LlmResponse(
        content =
          Content(
            Role.MODEL,
            listOf(Part(functionCall = FunctionCall("my_function", mapOf("a" to "b"), id = "c1"))),
          ),
        liveSessionId = liveSessionId,
      ),
      turnComplete(),
    )

  /** Writes state [key] = [value] and lets the input through. */
  private fun writeStateAndContinue(key: String, value: String) =
    BeforeModelCallback { callbackContext, request ->
      callbackContext.updateState(key, value)
      CallbackChoice.Continue(request)
    }

  /** Blocks a typed message reading [text], writing state `k` = `v` and answering [refusal]. */
  private fun blockText(text: String, refusal: Content) =
    BeforeModelCallback { callbackContext, request ->
      if (request.contents.single().parts.single().text == text) {
        callbackContext.updateState("k", "v")
        CallbackChoice.Break(LlmResponse(content = refusal))
      } else {
        CallbackChoice.Continue(request)
      }
    }

  /** Rewrites "4111" to "****" in every text part and continues, as a redaction guardrail would. */
  private fun redactingCallback() = BeforeModelCallback { _, request ->
    val redacted =
      request.contents.map { content ->
        content.copy(
          parts =
            content.parts.map { part ->
              part.text?.let { Part(text = it.replace("4111", "****")) } ?: part
            }
        )
      }
    CallbackChoice.Continue(request.copy(contents = redacted))
  }

  /** Replaces any output transcription reading "secret", which blocks the turn and restarts. */
  private fun blockSecret() = AfterModelCallback { _, response ->
    if (response.outputTranscription?.text == "secret") LlmResponse(content = modelMessage("x"))
    else response
  }

  /** A turn whose output transcription reads "secret", then completes. */
  private fun secretTurn() =
    RecordingLiveConnection(
      listOf(LlmResponse(outputTranscription = Transcription(text = "secret")), turnComplete())
    )

  /** A turn whose first chunk is a partial output transcription reading "secret". */
  private fun partialSecretTurn() =
    RecordingLiveConnection(
      listOf(
        LlmResponse(outputTranscription = Transcription(text = "secret"), partial = true),
        turnComplete(),
      )
    )

  /**
   * Writes each span's start and end into [log], so a test can order them against the connection.
   */
  private class SpanLoggingTracer(private val log: MutableList<String>) : Tracer {
    private val delegate = DummyTracer()

    override fun spanBuilder(spanName: String): SpanBuilder {
      val builder = delegate.spanBuilder(spanName)
      return object : SpanBuilder by builder {
        override fun startSpan(): Span {
          log += "span start: $spanName"
          val span = builder.startSpan()
          return object : Span by span {
            override fun end() {
              log += "span end: $spanName"
              span.end()
            }
          }
        }
      }
    }

    override suspend fun currentContext() = delegate.currentContext()

    override fun contextWithSpan(span: Span) = delegate.contextWithSpan(span)
  }

  private suspend fun sessionWithEarlierMessage(
    content: Content = userMessage("earlier")
  ): Session {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "live-session")
    val unused =
      sessionService.appendEvent(
        sessionService.createSession(key),
        Event(author = Role.USER, content = content),
      )
    return checkNotNull(sessionService.getSession(key))
  }

  @Test
  fun runLive_callbackTransferHeldForTrackedSpeech_bareInterruptionWaitsForTheFinishedSpeech() =
    runTest {
      val queue = LiveRequestQueue()
      // Connection with unfinished speech followed by a bare interruption and a final copy.
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          emit(LlmResponse(interrupted = true))
          emit(LlmResponse(inputTranscription = Transcription("hi there", finished = true)))
          emit(turnComplete())
          it.closed.await()
        }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
          queue.close()
          it.closed.await()
        }
      val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(parentConn),
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowScreening()),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { ctx, response ->
                ctx.actions.transferToAgent = "child"
                response
              }
            ),
        )

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      // The held transfer still waits for the finished speech, which is emitted first.
      val finished = events.indexOfFirst { it.inputTranscription?.text == "hi there" }
      val transfer = events.indexOfFirst { it.actions.transferToAgent == "child" }
      assertThat(finished).isIn(0 until transfer)
    }

  private suspend fun liveContextFor(
    agent: BaseAgent,
    queue: LiveRequestQueue = LiveRequestQueue(),
    session: Session? = null,
    sessionService: SessionService? = null,
    runConfig: RunConfig? = null,
    artifactService: ArtifactService? = null,
    pluginManager: PluginManager = PluginManager(),
  ): InvocationContext =
    InvocationContext(
        agent = agent,
        session =
          session
            ?: InMemorySessionService().createSession(SessionKey("app", "user", "live-session")),
        runConfig = runConfig,
        sessionService = sessionService,
        artifactService = artifactService,
        pluginManager = pluginManager,
      )
      .apply { openLiveRun(queue) }

  /**
   * Commits an append, then suspends, so a drop can cancel the caller after the commit is stored.
   */
  private class CommitThenYieldSessionService(
    private val gateOn: (Event) -> Boolean,
    private val committed: CompletableDeferred<Unit>,
    private val inner: InMemorySessionService = InMemorySessionService(),
  ) : SessionService by inner {
    override suspend fun appendEvent(session: Session, event: Event): Event {
      val stored = inner.appendEvent(session, event)
      if (gateOn(event)) {
        committed.complete(Unit)
        yield()
      }
      return stored
    }
  }

  /**
   * A live connection that records what is written to it and replays [turns] one per collection,
   * holding a turn open after a tool call until the answer arrives as a live model may. Once the
   * turns run out, a collection comes back empty and ends the run, unless [untilClosed] makes it
   * wait for [closeSession] first. A closed connection rejects writes; [hangsClose] makes the close
   * never return.
   */
  private class RecordingLiveConnection(
    vararg turns: List<LlmResponse>,
    private val untilClosed: Boolean = false,
    private val servesAfterClose: Boolean = false,
    private val failsTurn: Boolean = false,
    private val failsClose: Boolean = false,
    private val hangsClose: Boolean = false,
  ) : SingleCollectorLiveConnection() {
    private val turns = turns.toList()
    val log = mutableListOf<String>()
    val sentContent = mutableListOf<Content>()
    val sentHistory = mutableListOf<Content>()
    var sendHistoryCalls = 0
    var closeCalls = 0
    private var next = 0
    private val answered = CompletableDeferred<Unit>()
    private val closed = CompletableDeferred<Unit>()

    fun sentTexts(): List<String> = sentContent.flatMap { it.parts }.mapNotNull { it.text }

    override fun responses(): Flow<LlmResponse> = flow {
      if (failsTurn) throw ScriptedTurnFailure()
      if (servesAfterClose) closed.await()
      when {
        next < turns.size -> {
          for (response in turns[next++]) {
            emit(response)
            if (
              response.content?.parts.orEmpty().any { it.functionCall != null } &&
                !closed.isCompleted
            ) {
              withTimeoutOrNull(5.seconds) { answered.await() }
            }
          }
        }
        untilClosed -> closed.await()
      }
    }

    override suspend fun sendHistory(history: List<Content>) {
      sendHistoryCalls++
      sentHistory += history
      log += "history:" + history.flatMap { it.parts }.mapNotNull { it.text }.joinToString()
    }

    override suspend fun sendContent(content: Content, partial: Boolean) {
      check(!closed.isCompleted) { "connection closed" }
      sentContent += content
      log += "content:" + content.parts.mapNotNull { it.text }.joinToString() + " partial=$partial"
      if (content.parts.any { it.functionResponse != null }) answered.complete(Unit)
    }

    override suspend fun sendRealtime(input: RealtimeInput) {
      log += "realtime"
    }

    override suspend fun closeSession() {
      closeCalls++
      log += "close"
      closed.complete(Unit)
      if (failsClose) throw TeardownFailure()
      if (hangsClose) awaitCancellation()
    }
  }

  /**
   * Runs [agent] live on [queue], storing each whole event as the runner would, until an event with
   * [lastText] arrives; returns the stored texts in order.
   */
  private suspend fun storedTextsOfLiveRun(
    agent: BaseAgent,
    queue: LiveRequestQueue,
    lastText: String,
  ): List<String> {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "live-order")
    val session = sessionService.createSession(key)
    val context = liveContextFor(agent, queue, session = session, sessionService = sessionService)
    agent.runLive(context).collect { event ->
      if (!event.partial) {
        val unused = sessionService.appendEvent(session, event)
      }
      if (event.content?.parts?.firstOrNull()?.text == lastText) queue.close()
    }
    return checkNotNull(sessionService.getSession(key)).events.mapNotNull {
      it.content?.parts?.firstOrNull()?.text
    }
  }

  /** Waits until the code under test sends a typed turn with [text]. */
  private fun awaitText(text: String) = AwaitSent(text) { it.isText(text) }

  private fun Any.isText(text: String): Boolean =
    (this as? ContentInput)?.content?.parts?.firstOrNull()?.text == text

  /** Hands out [connections] in order, one per connect, and records each connect's request. */
  private class RecordingLiveModel(
    private vararg val connections: LiveConnection,
    private val onConnect: (connects: Int) -> Unit = {},
  ) : Model {
    override val name = "live-model"
    val connectedRequests = mutableListOf<LlmRequest>()
    val connectCalls: Int
      get() = connectedRequests.size

    override suspend fun connect(request: LlmRequest): LiveConnection {
      connectedRequests += request
      onConnect(connectCalls)
      return connections[minOf(connectCalls, connections.size) - 1]
    }

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {}
  }

  @Test
  fun runLive_callersResumptionHandle_resumesTheFirstConnectionFromIt() = runBlocking {
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "live_agent", description = "A live agent.", model = model)
    val runConfig =
      RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1")))
    // The caller handle makes a clean close reconnect now, so the caller closes to end the run.
    val queue = LiveRequestQueue()
    queue.close()

    agent.runLive(liveContextFor(agent, queue, runConfig = runConfig)).toList()

    assertEquals(
      "h-1",
      model.connectedRequests.single().liveConnectConfig.sessionResumption?.handle,
    )
  }

  /** Plays one turn, then never answers a close, like a peer that went silent. */
  private class NeverClosingConnection(private val script: List<LlmResponse>) :
    SingleCollectorLiveConnection() {
    private var served = false

    override fun responses(): Flow<LlmResponse> = flow {
      if (served) return@flow
      served = true
      for (response in script) emit(response)
    }

    override suspend fun sendHistory(history: List<Content>) {}

    override suspend fun sendContent(content: Content, partial: Boolean) {}

    override suspend fun sendRealtime(input: RealtimeInput) {}

    override suspend fun closeSession(): Unit = awaitCancellation()
  }

  @Test
  fun runLive_transferWhileTheOldConnectionNeverCloses_stillHandsOver() =
    runTest(timeout = 30.seconds) {
      // runTest: virtual time skips the handover pause and the 10 s teardown timeout.
      val childModel = RecordingLiveModel(RecordingLiveConnection(listOf(turnComplete())))
      val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
      val silentParent =
        NeverClosingConnection(listOf(modelTransferToAgentResponse("child", id = "t1")))
      val root =
        LlmAgent(
          name = "root",
          description = "Transfers mid-conversation.",
          model = RecordingLiveModel(silentParent),
          subAgents = listOf(child),
        )

      root.runLive(liveContextFor(root)).toList()

      assertEquals(1, childModel.connectCalls)
    }

  /** Plays its turn once a realtime write has started, and takes 3 s over each realtime write. */
  private class SlowRealtimeConnection(private val turn: List<LlmResponse>) :
    SingleCollectorLiveConnection() {
    val sentContent = mutableListOf<Content>()
    private val writing = CompletableDeferred<Unit>()
    private var served = false

    override fun responses(): Flow<LlmResponse> = flow {
      if (served) return@flow
      served = true
      writing.await()
      for (response in turn) emit(response)
    }

    override suspend fun sendHistory(history: List<Content>) {}

    override suspend fun sendContent(content: Content, partial: Boolean) {
      sentContent += content
    }

    override suspend fun sendRealtime(input: RealtimeInput) {
      writing.complete(Unit)
      delay(3.seconds)
    }

    override suspend fun closeSession() {}
  }

  @Test
  fun runLive_transferAnswerQueuedBehindASlowWrite_reachesTheParentNotTheChild() =
    runTest(timeout = 60.seconds) {
      // runTest: virtual time runs the 3 s write, the handover's wait and pause, and the teardowns.
      val queue = LiveRequestQueue()
      // Open until the queue closes, so an answer left in the queue would be written to it.
      val childConnection = RecordingLiveConnection(listOf(turnComplete()), untilClosed = true)
      val child =
        LlmAgent(
          name = "child",
          description = "The transfer target.",
          model = RecordingLiveModel(childConnection, onConnect = { queue.close() }),
        )
      val parent = SlowRealtimeConnection(listOf(modelTransferToAgentResponse("child", id = "t1")))
      val root =
        LlmAgent(
          name = "root",
          description = "Transfers mid-conversation.",
          model = RecordingLiveModel(parent),
          subAgents = listOf(child),
        )
      // Written first, so the answer queues behind a write that outlasts the handover pause.
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = ByteArray(640)))
      )

      root.runLive(liveContextFor(root, queue)).toList()

      fun answers(sent: List<Content>) =
        sent.flatMap { it.parts }.mapNotNull { it.functionResponse?.name }
      assertEquals(
        "transfer answers (parent to child)",
        listOf("transfer_to_agent") to emptyList<String>(),
        answers(parent.sentContent) to answers(childConnection.sentContent),
      )
    }

  /**
   * A live connection whose [script] drives what `receive()` emits or throws, for the reconnect and
   * drop tests. [onSendContent] and [onClose] let a test interpose on a write or the teardown. The
   * script runs once and [afterwards], if set, on the next `receive()`; a later `receive()` returns
   * empty, which the flow reads as a close.
   */
  private class ScriptedConn(
    val name: String,
    private val afterwards:
      (suspend kotlinx.coroutines.flow.FlowCollector<LlmResponse>.(ScriptedConn) -> Unit)? =
      null,
    private val script:
      suspend kotlinx.coroutines.flow.FlowCollector<LlmResponse>.(ScriptedConn) -> Unit,
  ) : LiveConnection {
    val closed = CompletableDeferred<Unit>()
    var closeCalls = 0
    var onSendContent: suspend (Content) -> Unit = {}
    var onSendRealtime: suspend (RealtimeInput) -> Unit = {}
    var onClose: suspend () -> Unit = {}
    var sendHistoryCalls = 0
    private var served = 0

    override suspend fun sendHistory(history: List<Content>) {
      sendHistoryCalls++
    }

    override suspend fun sendContent(content: Content, partial: Boolean) {
      onSendContent(content)
    }

    override suspend fun sendRealtime(input: RealtimeInput) {
      onSendRealtime(input)
    }

    override fun receive(): Flow<LlmResponse> = flow {
      val next = listOfNotNull(script, afterwards).getOrNull(served++) ?: return@flow
      next(this@ScriptedConn)
    }

    override suspend fun closeSession() {
      closeCalls++
      closed.complete(Unit)
      onClose()
    }
  }

  @Test
  fun runLive_reconnectAfterADrop_closesEachConnectionOnce() = runTest {
    // The close-once flag is per connection, so a reconnect's new connection is also closed once.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw connectionDrop()
      }
    val second = ScriptedConn("c1") { it.closed.await() }
    val model = RecordingLiveModel(first, second) { connects -> if (connects == 2) queue.close() }
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertEquals(1, first.closeCalls)
    assertEquals(1, second.closeCalls)
  }

  @Test
  fun runLive_senderCancelledAtGoAwayWhileACallbackSavesState_reconnectStillAppends() = runTest {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "cancelled-append")
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first"))
    var screened = false
    // Screens "first" under NonCancellable until the sender is cancelled, then writes state once.
    val callback = BeforeModelCallback { callbackContext, request ->
      if (request.contents.any { c -> c.parts.any { it.text == "first" } } && !screened) {
        screened = true
        val job = currentCoroutineContext().job
        withContext(NonCancellable) { withTimeout(5.seconds) { while (job.isActive) delay(10) } }
        callbackContext.updateState("k", "v")
      }
      CallbackChoice.Continue(request)
    }
    // conn1 hands back a handle, then a go-away that cancels the sender mid-callback.
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(goAway())
      }
    // conn2 resumes, waits for the re-sent "first", takes a new "second", then ends the run.
    val firstResent = CompletableDeferred<Unit>()
    val secondSent = CompletableDeferred<Unit>()
    val second =
      ScriptedConn("c1") {
        firstResent.await()
        queue.sendContent(userMessage("second"))
        secondSent.await()
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    second.onSendContent = { content ->
      when (content.parts.singleOrNull()?.text) {
        "first" -> firstResent.complete(Unit)
        "second" -> secondSent.complete(Unit)
      }
    }
    val model = RecordingLiveModel(first, second)
    val agent =
      LlmAgent(name = "live_agent", model = model, beforeModelCallbacks = listOf(callback))
    val context =
      liveContextFor(
        agent,
        queue,
        session = sessionService.createSession(key),
        sessionService = sessionService,
      )

    agent.runLive(context).toList()

    assertEquals(2, model.connectCalls)
    val stored = checkNotNull(sessionService.getSession(key))
    val userTexts =
      stored.events
        .filter { it.author == Role.USER }
        .mapNotNull { it.content?.parts?.singleOrNull()?.text }
    assertEquals(listOf("first", "second"), userTexts)
  }

  @Test
  fun runLive_reconnectWhoseOpenDrops_isRetriedWithinTheBudget() = runTest {
    // conn1 drops after seeding a handle; the 2nd open fails as a drop; the 3rd opens and ends.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw connectionDrop()
      }
    val third =
      ScriptedConn("c2") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model =
      RecordingLiveModel(first, third) { connects ->
        if (connects == 2) {
          throw IllegalStateException(
            "The live session failed to open.",
            GenAiApiException(1011, "ConnectionClosed", "internal error"),
          )
        }
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(3, model.connectCalls)
    assertEquals(
      listOf("h-1", "h-1"),
      model.connectedRequests.drop(1).map { it.liveConnectConfig.sessionResumption?.handle },
    )
  }

  @Test
  fun runLive_firstOpenDropsWithoutAHandle_failsAtOnce() = runBlocking {
    // With no handle to resume from, a drop while opening fails the run as any drop does.
    val openFailure = IllegalStateException("The live session failed to open.", connectionDrop())
    val model =
      RecordingLiveModel(ScriptedConn("unused") {}) { connects ->
        if (connects == 1) throw openFailure
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<IllegalStateException> {
        agent.runLive(liveContextFor(agent, LiveRequestQueue())).toList()
      }

    assertSame(openFailure, failure)
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_reconnectWhoseOpenIsRefused_failsAtOnce() = runTest {
    // conn1 drops after seeding a handle; the 2nd open fails with a non-drop cause, so it surfaces.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw connectionDrop()
      }
    val second = ScriptedConn("c1") { it.closed.await() }
    val model =
      RecordingLiveModel(first, second) { connects ->
        if (connects == 2) {
          throw IllegalStateException(
            "The live session failed to open.",
            GenAiApiException(1008, "ConnectionClosed", "policy"),
          )
        }
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<IllegalStateException> {
        agent.runLive(liveContextFor(agent, queue)).toList()
      }

    assertEquals("The live session failed to open.", failure.message)
    assertEquals(2, model.connectCalls)
  }

  @Test
  fun runLive_everyReconnectsOpenDrops_failsAfterTheBudget() = runTest {
    // conn1 seeds a handle then drops; every later open fails as a drop, exhausting the budget.
    var connects = 0
    val model =
      object : Model {
        override val name = "always-fails-to-open"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {}

        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          if (connects == 1) {
            return ScriptedConn("c0") {
              emit(handleUpdate("h-1"))
              throw connectionDrop()
            }
          }
          throw IllegalStateException("The live session failed to open.", connectionDrop())
        }
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<IllegalStateException> { agent.runLive(liveContextFor(agent)).toList() }

    assertEquals("The live session failed to open.", failure.message)
    assertEquals(MAX_LIVE_CONNECTS, connects)
  }

  @Test
  fun runLive_policyViolationClose_isNotRetried() = runBlocking {
    // A policy close (1008) is the server refusing us, not a drop, so the run does not reconnect.
    val connection =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw GenAiApiException(1008, "ConnectionClosed", "policy violation")
      }
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<GenAiApiException> { agent.runLive(liveContextFor(agent)).toList() }

    assertEquals(1008, failure.code)
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_unresumableUpdate_dropResumesFromTheLastHandle() = runBlocking {
    // An update without a handle keeps the last one, so the next drop resumes from it.
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("c0") {
        emit(handleUpdate("h-old"))
        emit(turnComplete())
        emit(
          LlmResponse(
            liveSessionResumptionUpdate =
              LiveServerSessionResumptionUpdate(newHandle = null, resumable = false)
          )
        )
        throw connectionDrop()
      }
    val resumed =
      ScriptedConn("c1") {
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(connection, resumed)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals("h-old", model.connectedRequests[1].liveConnectConfig.sessionResumption?.handle)
  }

  @Test
  fun runLive_cleanCloseWhileHoldingAHandle_resumesTheSession() = runTest {
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        // receive() ends here cleanly: no drop, no go-away, caller still connected.
      }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("resumed"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertEquals("h-1", model.connectedRequests[1].liveConnectConfig.sessionResumption?.handle)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "resumed" })
  }

  @Test
  fun runLive_goAwayWhileHoldingAHandle_resumesWithItAndSendsNoHistory() = runTest {
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(goAway())
        it.closed.await()
      }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("resumed"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val events =
      agent.runLive(liveContextFor(agent, queue, session = sessionWithEarlierMessage())).toList()

    assertEquals(2, model.connectCalls)
    assertEquals(1, first.sendHistoryCalls)
    assertEquals("h-1", model.connectedRequests[1].liveConnectConfig.sessionResumption?.handle)
    // The resumed session already holds the history, so it is not sent again.
    assertEquals(0, second.sendHistoryCalls)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "resumed" })
  }

  @Test
  fun runLive_dropsUntilTheBudgetRunsOut_rethrowsTheDrop() = runTest {
    // On exhaustion the drop that caused it surfaces, not a generic IllegalStateException.
    var connects = 0
    val model =
      object : Model {
        override val name = "always-drops"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {}

        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          val first = connects == 1
          return ScriptedConn("c$connects") {
            if (first) emit(handleUpdate("h-1"))
            throw connectionDrop()
          }
        }
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<GenAiApiException> { agent.runLive(liveContextFor(agent)).toList() }

    assertEquals(1006, failure.code)
    assertEquals(MAX_LIVE_CONNECTS, connects)
  }

  @Test
  fun runLive_dropsAroundACompletedTurn_resetTheReconnectBudget() = runTest {
    // c5 completes a turn before it drops, resetting the budget, so all nine drops reconnect.
    val queue = LiveRequestQueue()
    var connects = 0
    val model =
      object : Model {
        override val name = "completed-turn-resets-budget"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {}

        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          return when (connects) {
            1 ->
              ScriptedConn("c1") {
                emit(handleUpdate("h-1"))
                throw connectionDrop()
              }
            5 ->
              ScriptedConn("c5") {
                emit(turnComplete())
                throw connectionDrop()
              }
            10 ->
              ScriptedConn("c10") {
                emit(turnComplete())
                queue.close()
                it.closed.await()
              }
            else -> ScriptedConn("c$connects") { throw connectionDrop() }
          }
        }
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    // The completed turn reset the budget, so the run finishes instead of exhausting it.
    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(10, connects)
  }

  @Test
  fun runLive_cancelledWhileClosing_opensNoFurtherConnection() = runTest {
    // A run cancelled during the uninterruptible close must not then open the child's connection.
    var job: Job? = null
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    parentConn.onClose = {
      job?.cancel()
      delay(10)
    }
    val childModel = RecordingLiveModel(ScriptedConn("child") { it.closed.await() })
    val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        description = "Transfers mid-conversation.",
        model = RecordingLiveModel(parentConn),
        subAgents = listOf(child),
      )

    job = launch { runCatching { parent.runLive(liveContextFor(parent)).toList() } }
    checkNotNull(job).join()

    assertEquals(0, childModel.connectCalls)
  }

  @Test
  fun runLive_collectorThrowsConnectionClosed_propagatesWithoutReconnect() = runBlocking {
    // A ConnectionClosed thrown by the caller collecting events is theirs, not a drop to retry.
    val connection =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        it.closed.await()
      }
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<GenAiApiException> {
        agent.runLive(liveContextFor(agent)).collect {
          throw GenAiApiException(1006, "ConnectionClosed", "downstream")
        }
      }

    assertEquals(1006, failure.code)
    assertTrue("downstream" in failure.message.orEmpty())
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_dropAfterTheCallerClosedMidWrite_isReportedWithoutReconnecting() = runBlocking {
    // The caller hangs up mid-send, so the direct queue check, not the sender, catches it.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hold me"))
    val sendStarted = CompletableDeferred<Unit>()
    val mayDrop = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        mayDrop.await()
        throw connectionDrop()
      }
    first.onSendContent = {
      sendStarted.complete(Unit)
      awaitCancellation()
    }
    val second = ScriptedConn("c1") { it.closed.await() }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    var failure: Throwable? = null
    val job = launch {
      failure =
        runCatching { agent.runLive(liveContextFor(agent, queue)).toList() }.exceptionOrNull()
    }
    sendStarted.await()
    queue.close()
    mayDrop.complete(Unit)
    job.join()

    assertEquals(1, model.connectCalls)
    assertTrue(failure is GenAiApiException)
  }

  @Test
  fun runLive_goAwayWithNoHandle_continuesInAFreshSession() = runTest {
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        emit(goAway())
      }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("fresh"), turnComplete = true))
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second, onConnect = { if (it == 2) queue.close() })
    val agent = LlmAgent(name = "live_agent", model = model)
    val context = liveContextFor(agent, queue, session = sessionWithEarlierMessage())

    val events = agent.runLive(context).toList()

    assertEquals(2, model.connectCalls)
    // The fresh session is seeded with history and carries no resumption handle.
    assertNull(model.connectedRequests[1].liveConnectConfig.sessionResumption?.handle)
    assertTrue(
      "earlier" in model.connectedRequests[1].contents.flatMap { it.parts }.mapNotNull { it.text }
    )
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "fresh" })
  }

  @Test
  fun runLive_goAwaysWithAHandleThatNeverCompleteATurn_doNotExhaustTheBudget() = runTest {
    // A go-away never counts against the reconnect budget, so seven in a row still reconnect.
    goAwaysThenFinish(withHandle = true)
  }

  @Test
  fun runLive_goAwaysWithNoHandleThatNeverCompleteATurn_doNotExhaustTheBudget() = runTest {
    // The same on the fresh-session path: a handle-less go-away restarts and never counts either.
    goAwaysThenFinish(withHandle = false)
  }

  private suspend fun goAwaysThenFinish(withHandle: Boolean) {
    val queue = LiveRequestQueue()
    var connects = 0
    val model =
      object : Model {
        override val name = "goaways-then-finish"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {}

        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          return if (connects <= 7) {
            ScriptedConn("c$connects") {
              if (withHandle) emit(handleUpdate("h"))
              emit(goAway())
            }
          } else {
            ScriptedConn("c$connects") {
              emit(LlmResponse(content = modelMessage("done"), turnComplete = true))
              queue.close()
              it.closed.await()
            }
          }
        }
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(8, connects)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "done" })
  }

  @Test
  fun runLive_withSaveLiveBlob_audioOnATurnCompleteResponse_isRecordedWithItsOwnTurn() =
    runBlocking {
      val artifacts = InMemoryArtifactService()
      val connection =
        RecordingLiveConnection(
          listOf(LlmResponse(content = modelAudio(1, 2), turnComplete = true)),
          listOf(LlmResponse(content = modelAudio(3)), turnComplete()),
        )
      val agent = liveAgent(connection)
      val context =
        liveContextFor(
          agent,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = artifacts,
        )

      val events = agent.runLive(context).toList()

      val recorded =
        events
          .filter { it.content?.parts?.firstOrNull()?.fileData != null }
          .map { artifacts.storedBytes(it, context.session.key)?.toList() }
      // The caller heard the audio on the turnComplete response, so that turn's recording keeps it.
      assertEquals(listOf(listOf<Byte>(1, 2), listOf<Byte>(3)), recorded)
    }

  @Test
  fun runLive_dropWhileWritingTheTransferAnswer_stillTransfers() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    // The sender drops exactly when it writes the transfer answer.
    parentConn.onSendContent = { content ->
      if (content.parts.any { it.functionResponse != null }) {
        throw connectionDrop()
      }
    }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val childModel = RecordingLiveModel(childConn)
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "child here" })
  }

  @Test
  fun runLive_dropDuringTheHandoverPause_stillTransfers() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    parentConn.onSendContent = { content ->
      when {
        // Once the answer is written, the caller speaks during the 100 ms pause.
        content.parts.any { it.functionResponse != null } -> queue.sendContent(userMessage("late"))
        content.parts.any { it.text == "late" } -> throw connectionDrop()
      }
    }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val childModel = RecordingLiveModel(childConn)
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "child here" })
  }

  @Test
  fun runLive_speechDuringTheHandoverPause_isStoredFinishedWithoutTheCallsOrAudio(): Unit =
    runBlocking {
      var lookups = 0
      val lookup =
        DummyTool(
          "lookup",
          onRun = { _, _ ->
            lookups++
            "found"
          },
        )
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn(
          "parent",
          afterwards = {
            emit(LlmResponse(outputTranscription = Transcription("One moment"), partial = true))
            emit(LlmResponse(content = modelAudio(1, 2)))
            emit(modelFunctionCallResponse("lookup", id = "l1"))
            emit(LlmResponse(outputTranscription = Transcription(" please."), partial = true))
            it.closed.await()
          },
        ) {
          emit(modelTransferToAgentResponse("child"))
        }

      val events = runTransferToChattyChild(queue, parentConn, tools = listOf(lookup))

      assertEquals(listOf("One moment please.", "child here"), spokenAndSaid(events))
      assertEquals(0, lookups)
      assertTrue(events.none { e -> e.functionCalls().any { it.name == "lookup" } })
      assertTrue(events.none { e -> e.content?.parts?.any { it.inlineData != null } == true })
    }

  @Test
  fun runLive_dropAfterSpeechDuringTheHandoverPause_keepsTheSpeechAndTransfers(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn(
          "parent",
          afterwards = {
            emit(LlmResponse(outputTranscription = Transcription("One moment."), partial = true))
            throw connectionDrop()
          },
        ) {
          emit(modelTransferToAgentResponse("child"))
        }
      val parentModel = RecordingLiveModel(parentConn)

      val events = runTransferToChattyChild(queue, parentConn, parentModel = parentModel)

      assertEquals(1, parentModel.connectCalls)
      assertEquals(listOf("One moment.", "child here"), spokenAndSaid(events))
    }

  @Test
  fun runLive_sendSideDropAfterSpeechDuringTheHandoverPause_keepsTheSpeechAndTransfers(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn(
          "parent",
          afterwards = {
            emit(LlmResponse(outputTranscription = Transcription("One moment."), partial = true))
            it.closed.await()
          },
        ) {
          emit(modelTransferToAgentResponse("child"))
        }
      parentConn.onSendContent = { content ->
        when {
          // Once the answer is written, the caller speaks, and writing that drops the connection.
          content.parts.any { it.functionResponse != null } ->
            queue.sendContent(userMessage("late"))
          content.parts.any { it.text == "late" } -> throw connectionDrop()
        }
      }

      // A long pause, so only the drop can end it in time.
      val runConfig = RunConfig(live = LiveRunConfig(handoverDelay = 60.seconds))

      val events =
        withTimeout(10.seconds) {
          runTransferToChattyChild(queue, parentConn, runConfig = runConfig)
        }

      assertEquals(listOf("One moment.", "child here"), spokenAndSaid(events) - "late")
    }

  @Test
  fun runLive_inputWhileTheHandoverPausesSpeechIsScreened_goesToTheNextAgent(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn(
        "parent",
        afterwards = {
          emit(LlmResponse(outputTranscription = Transcription("One moment."), partial = true))
          it.closed.await()
        },
      ) {
        emit(modelTransferToAgentResponse("child"))
      }
    val parentGot = mutableListOf<String>()
    parentConn.onSendContent = { content -> parentGot += content.parts.mapNotNull { it.text } }
    val childGotLate = CompletableDeferred<Unit>()
    val childConn =
      ScriptedConn("child") {
        withTimeoutOrNull(5.seconds) { childGotLate.await() }
        emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    childConn.onSendContent = { content ->
      if (content.parts.any { it.text == "late" }) childGotLate.complete(Unit)
    }
    // The caller speaks while the heard speech is screened, after the parent stopped writing.
    val screen = AfterModelCallback { _, response ->
      if (response.outputTranscription?.text == "One moment." && "late" !in parentGot) {
        queue.sendContent(userMessage("late"))
        yield()
      }
      response
    }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(parentConn),
        subAgents = listOf(child),
        afterModelCallbacks = listOf(screen),
      )

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertTrue("late" !in parentGot, "the old connection got $parentGot")
    assertTrue(childGotLate.isCompleted)
    assertEquals(listOf("One moment.", "child here"), spokenAndSaid(events) - "late")
  }

  @Test
  fun runLive_failureAfterSpeechDuringTheHandoverPause_finishesTheTurnsWordsAndTransfers(): Unit =
    runBlocking {
      // Neither part is finished, so the words before the call are finished with the rest.
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn(
          "parent",
          afterwards = {
            emit(LlmResponse(outputTranscription = Transcription(" please."), partial = true))
            throw IllegalStateException("closed")
          },
        ) {
          emit(LlmResponse(outputTranscription = Transcription("One moment"), partial = true))
          emit(modelTransferToAgentResponse("child"))
        }

      val events = runTransferToChattyChild(queue, parentConn)

      assertEquals(listOf("One moment please.", "child here"), spokenAndSaid(events))
    }

  @Test
  fun runLive_blockedSpeechDuringTheHandoverPause_isReplacedAndStillTransfers(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn(
          "parent",
          afterwards = {
            emit(LlmResponse(outputTranscription = Transcription("secret"), partial = true))
            it.closed.await()
          },
        ) {
          emit(modelTransferToAgentResponse("child"))
        }

      val events =
        runTransferToChattyChild(queue, parentConn, afterModelCallbacks = listOf(blockSecret()))

      assertEquals(listOf("x", "child here"), spokenAndSaid(events))
    }

  @Test
  fun runLive_speechAfterATransferToItself_isNotStored(): Unit = runBlocking {
    // Its next connection must end on the transfer's answer, so the model answers it.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn(
        "first",
        afterwards = {
          emit(LlmResponse(outputTranscription = Transcription(" please.", finished = true)))
          it.closed.await()
        },
      ) {
        emit(modelTransferToAgentResponse("parent"))
      }
    val second =
      ScriptedConn("second") {
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    // A transfer target, so the parent is offered `transfer_to_agent` at all.
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model = RecordingLiveModel(ScriptedConn("child") { it.closed.await() }),
      )
    val parent = LlmAgent(name = "parent", model = model, subAgents = listOf(child))

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertTrue(events.none { it.outputTranscription != null })
  }

  /**
   * Runs a parent on [parentConn], which transfers to a child that says "child here" and hangs up,
   * and returns the run's events.
   */
  private suspend fun runTransferToChattyChild(
    queue: LiveRequestQueue,
    parentConn: ScriptedConn,
    tools: List<BaseTool> = emptyList(),
    parentModel: RecordingLiveModel = RecordingLiveModel(parentConn),
    afterModelCallbacks: List<AfterModelCallback> = emptyList(),
    runConfig: RunConfig? = null,
  ): List<Event> {
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        tools = tools,
        subAgents = listOf(child),
        afterModelCallbacks = afterModelCallbacks,
      )
    return parent.runLive(liveContextFor(parent, queue, runConfig = runConfig)).toList()
  }

  /** The finished output transcriptions and the single-text contents of [events], in order. */
  private fun spokenAndSaid(events: List<Event>): List<String> = events.mapNotNull { event ->
    event.outputTranscription?.takeIf { it.finished == true }?.text
      ?: event.content?.parts?.singleOrNull()?.text
  }

  @Test
  fun runLive_transferSetOnANonToolEvent_handsOverWithoutWaitingForAnAnswer() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      RecordingLiveConnection(
        listOf(
          LlmResponse(
            content = modelMessage("ok"),
            outputTranscription = Transcription(text = "ok"),
          )
        )
      )
    var childAtMs = -1L
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel =
      RecordingLiveModel(
        childConn,
        onConnect = {
          childAtMs = testScheduler.currentTime
          queue.close()
        },
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(parentConn),
        subAgents = listOf(child),
        afterModelCallbacks =
          listOf(
            AfterModelCallback { ctx, response ->
              ctx.actions.transferToAgent = "child"
              response
            }
          ),
      )

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    assertTrue(
      childAtMs in 0 until 2_000,
      "the handover waited for an answer that never comes (${childAtMs}ms)",
    )
    // No call came, so no speech can follow one, and the partial "ok" stays unfinished.
    assertTrue(events.none { it.outputTranscription?.finished == true })
  }

  @Test
  fun runLive_transferToAnUndeclaredAgent_failsWithoutRunningIt() = runTest {
    // "grandchild" exists in the tree but is not a declared target from the root, so it is refused.
    val grandchildModel = RecordingLiveModel(ScriptedConn("gc") { it.closed.await() })
    val grandchild = LlmAgent(name = "grandchild", description = "g", model = grandchildModel)
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model = RecordingLiveModel(ScriptedConn("c") { it.closed.await() }),
        subAgents = listOf(grandchild),
      )
    val root =
      LlmAgent(
        name = "root",
        model =
          RecordingLiveModel(
            ScriptedConn("root") {
              emit(modelTransferToAgentResponse("grandchild"))
              it.closed.await()
            }
          ),
        subAgents = listOf(child),
      )

    val failure =
      assertFailsWith<IllegalArgumentException> { root.runLive(liveContextFor(root)).toList() }

    assertEquals("Agent 'root' is not allowed to transfer to the requested agent.", failure.message)
    assertEquals(0, grandchildModel.connectCalls)
  }

  @Test
  fun runLive_transferToItself_reopensTheSameAgent() = runTest {
    // Naming the running agent is allowed: it continues on a fresh connection of its own.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("first") {
        emit(handleUpdate("h-1"))
        emit(modelTransferToAgentResponse("root"))
        it.closed.await()
      }
    val second = ScriptedConn("second") { it.closed.await() }
    val model = RecordingLiveModel(first, second) { connects -> if (connects == 2) queue.close() }
    // A sub-agent, so transfer_to_agent is offered at all.
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model = RecordingLiveModel(ScriptedConn("c") { it.closed.await() }),
      )
    val root = LlmAgent(name = "root", model = model, subAgents = listOf(child))

    root.runLive(liveContextFor(root, queue)).toList()

    assertEquals(
      listOf(null, null),
      model.connectedRequests.map { it.liveConnectConfig.sessionResumption?.handle },
    )
  }

  @Test
  fun runLive_transferWithACallersResumptionHandle_childConnectsWithoutIt() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parentModel = RecordingLiveModel(parentConn)
    val parent = LlmAgent(name = "parent", model = parentModel, subAgents = listOf(child))
    val runConfig =
      RunConfig(
        live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "parent-h"))
      )

    parent.runLive(liveContextFor(parent, queue, runConfig = runConfig)).toList()

    assertEquals(
      "parent-h",
      parentModel.connectedRequests.single().liveConnectConfig.sessionResumption?.handle,
    )
    assertNull(childModel.connectedRequests.single().liveConnectConfig.sessionResumption?.handle)
  }

  @Test
  fun runLive_transferAnswerBehindTwoWrites_waitsForTheAnswerNotAnEarlierWrite() = runTest {
    // Only the answer's own write ends the wait; an earlier write finishing must not.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("a"))
    queue.sendContent(userMessage("b"))
    val writingA = CompletableDeferred<Unit>()
    val parentAnswers = mutableListOf<String>()
    val parentConn =
      ScriptedConn("parent") {
        writingA.await()
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    parentConn.onSendContent = { content ->
      when (content.parts.firstOrNull()?.text) {
        "a" -> {
          writingA.complete(Unit)
          delay(1.seconds)
        }
        "b" -> delay(3.seconds)
      }
      parentAnswers += content.parts.mapNotNull { it.functionResponse?.name }
    }
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model =
          RecordingLiveModel(
            RecordingLiveConnection(untilClosed = true),
            onConnect = { queue.close() },
          ),
      )
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(listOf("transfer_to_agent"), parentAnswers)
  }

  @Test
  fun runLive_transferAfterUnfinishedSpeech_storesItAsOneFinishedTranscriptionBeforeTheCall() =
    runTest {
      // The handover closes the connection before the speech is marked finished.
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("Can you ", finished = false))
          emit(inputTranscription("transfer me?", finished = false))
          emit(modelTransferToAgentResponse("child"))
          it.closed.await()
        }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
          queue.close()
          it.closed.await()
        }
      val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
      val parent =
        LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      val finished = events.filter { it.inputTranscription?.finished == true }
      assertEquals(listOf("Can you transfer me?"), finished.map { it.inputTranscription?.text })
      assertEquals("user", finished.single().author)
      assertEquals(false, finished.single().partial)
      // Before the call, so the target agent reads it as the question rather than a new request.
      val call = events.indexOfFirst { e ->
        e.content?.parts.orEmpty().any { it.functionCall != null }
      }
      assertTrue(events.indexOf(finished.single()) < call)
    }

  @Test
  fun runLive_transferAfterUnfinishedSpeechThatACallbackBlocks_restartsWithoutTransferring() =
    runTest {
      // As ADK Python does for Gemini 3.x speech, which it screens before the call arrives.
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("hi", finished = false))
          emit(modelTransferToAgentResponse("child"))
          it.closed.await()
        }
      val parentModel =
        RecordingLiveModel(parentConn, ScriptedConn("restarted") { it.closed.await() }) { n ->
          if (n == 2) queue.close()
        }
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = { queue.close() },
        )
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowScreening(block = true)),
        )

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      assertEquals(0 to 2, childModel.connectCalls to parentModel.connectCalls)
      assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
    }

  @Test
  fun runLive_transferCallReplacedByACallback_storesTheSpeechOnce() = runTest {
    // Stored ahead of the call; with no transfer, the connection still sends its finished copy.
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you transfer me?", finished = false))
        emit(modelTransferToAgentResponse("child"))
        emit(
          LlmResponse(inputTranscription = Transcription("Can you transfer me?", finished = true))
        )
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val childModel = RecordingLiveModel(ScriptedConn("child") { it.closed.await() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(parentConn),
        subAgents = listOf(child),
        beforeToolCallbacks =
          listOf(BeforeToolCallback { _, _, _ -> CallbackChoice.Break(mapOf("result" to "no")) }),
      )

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(0, childModel.connectCalls)
    assertEquals(1, events.count { it.inputTranscription?.finished == true })
  }

  /** A parent whose `transfer_to_agent` result a callback replaces, so it never transfers. */
  private fun parentWhoseTransferIsReplaced(conn: ScriptedConn, child: LlmAgent) =
    LlmAgent(
      name = "parent",
      model = RecordingLiveModel(conn),
      subAgents = listOf(child),
      beforeToolCallbacks =
        listOf(BeforeToolCallback { _, _, _ -> CallbackChoice.Break(mapOf("result" to "no")) }),
    )

  @Test
  fun runLive_transferCallReplacedThenMoreSpeech_storesOnlyTheNewWordsAgain() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you transfer me?", finished = false))
        emit(modelTransferToAgentResponse("child"))
        emit(inputTranscription(" Also now.", finished = false))
        emit(
          LlmResponse(
            inputTranscription = Transcription("Can you transfer me? Also now.", finished = true)
          )
        )
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model = RecordingLiveModel(ScriptedConn("child") { it.closed.await() }),
      )

    val events =
      parentWhoseTransferIsReplaced(parentConn, child).let {
        it.runLive(liveContextFor(it, queue)).toList()
      }

    assertEquals(
      listOf("Can you transfer me?", "Also now."),
      events.filter { it.inputTranscription?.finished == true }.map { it.inputTranscription?.text },
    )
  }

  @Test
  fun runLive_sameSpeechInALaterTurn_isStoredAgain() = runTest {
    // The skip ends with the turn, so a repeat in the next turn is the user's, not a copy.
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you transfer me?", finished = false))
        emit(modelTransferToAgentResponse("child"))
        emit(turnComplete())
        emit(
          LlmResponse(inputTranscription = Transcription("Can you transfer me?", finished = true))
        )
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model = RecordingLiveModel(ScriptedConn("child") { it.closed.await() }),
      )

    val events =
      parentWhoseTransferIsReplaced(parentConn, child).let {
        it.runLive(liveContextFor(it, queue)).toList()
      }

    assertEquals(2, events.count { it.inputTranscription?.finished == true })
  }

  @Test
  fun runLive_twoReplacedTransferCallsInOneTurn_storesEachSpeechOnce() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("A", finished = false))
        emit(modelTransferToAgentResponse("child", id = "t1"))
        emit(inputTranscription(" B", finished = false))
        emit(modelTransferToAgentResponse("child", id = "t2"))
        emit(LlmResponse(inputTranscription = Transcription("A B", finished = true)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val child =
      LlmAgent(
        name = "child",
        description = "c",
        model = RecordingLiveModel(ScriptedConn("child") { it.closed.await() }),
      )

    val events =
      parentWhoseTransferIsReplaced(parentConn, child).let {
        it.runLive(liveContextFor(it, queue)).toList()
      }

    assertEquals(
      listOf("A", " B"),
      events.filter { it.inputTranscription?.finished == true }.map { it.inputTranscription?.text },
    )
  }

  @Test
  fun runLive_speechAfterAReplacedTransferThatACallbackBlocks_restartsWithoutTransferring() =
    runTest {
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("Can you transfer me?", finished = false))
          emit(modelTransferToAgentResponse("child"))
          emit(inputTranscription(" hi", finished = false))
          emit(
            LlmResponse(
              inputTranscription = Transcription("Can you transfer me? hi", finished = true)
            )
          )
          it.closed.await()
        }
      val parentModel =
        RecordingLiveModel(parentConn, ScriptedConn("restarted") { it.closed.await() }) { n ->
          if (n == 2) queue.close()
        }
      val childModel = RecordingLiveModel(ScriptedConn("child") { it.closed.await() })
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowScreening(block = true)),
          beforeToolCallbacks =
            listOf(BeforeToolCallback { _, _, _ -> CallbackChoice.Break(mapOf("result" to "no")) }),
        )

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      assertEquals(0 to 2, childModel.connectCalls to parentModel.connectCalls)
      assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
    }

  @Test
  fun runLive_dropWhileTheCallerHandlesTheTransferEvent_stillTransfers() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(handleUpdate("h-1"))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    parentConn.onSendContent = { content ->
      if (content.parts.any { it.text == "x" }) {
        throw connectionDrop()
      }
    }
    val parentModel =
      RecordingLiveModel(parentConn, ScriptedConn("reconnected") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent = LlmAgent(name = "parent", model = parentModel, subAgents = listOf(child))

    val events = mutableListOf<Event>()
    parent.runLive(liveContextFor(parent, queue)).collect { event ->
      events += event
      // The sender's next write drops the connection while this caller still handles the event.
      if (event.actions.transferToAgent != null) {
        queue.sendContent(userMessage("x"))
        delay(100)
      }
    }

    assertEquals(1 to 1, childModel.connectCalls to parentModel.connectCalls)
    assertEquals(1, events.count { it.actions.transferToAgent == "child" })
  }

  @Test
  fun runLive_dropBeforeTheTransferEventReachesTheCaller_deliversItOnceAndTransfers() = runTest {
    // The caller is busy with a blocked reply when the drop lands, so the transfer event waits.
    val queue = LiveRequestQueue()
    val callerBusy = CompletableDeferred<Unit>()
    val parentConn =
      ScriptedConn("parent") {
        emitAll(
          channelFlow {
            send(handleUpdate("h-1"))
            send(modelTransferToAgentResponse("child"))
            callerBusy.await()
            delay(60)
            throw connectionDrop()
          }
        )
      }
    val parentModel =
      RecordingLiveModel(parentConn, ScriptedConn("reconnected") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val blockTypedHi = BeforeModelCallback { _, request ->
      val typedHi = request.contents.any { c -> c.parts.any { it.text == "hi" } }
      if (typedHi) CallbackChoice.Break(LlmResponse(content = modelMessage("no")))
      else CallbackChoice.Continue(request)
    }
    val parent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        subAgents = listOf(child),
        beforeModelCallbacks = listOf(blockTypedHi),
        // Holds the tool, so the sender's blocked reply reaches the caller before the answer.
        beforeToolCallbacks =
          listOf(
            BeforeToolCallback { _, _, args ->
              delay(50)
              CallbackChoice.Continue(args)
            }
          ),
      )

    val events = mutableListOf<Event>()
    parent.runLive(liveContextFor(parent, queue)).collect { event ->
      events += event
      if (event.content?.parts.orEmpty().any { it.functionCall != null }) {
        queue.sendContent(userMessage("hi"))
      }
      if (event.content?.parts.orEmpty().any { it.text == "no" }) {
        callerBusy.complete(Unit)
        delay(100)
      }
    }

    assertEquals(1 to 1, childModel.connectCalls to parentModel.connectCalls)
    assertEquals(1, events.count { it.actions.transferToAgent == "child" })
  }

  @Test
  fun runLive_customToolTransferAfterUnfinishedSpeech_storesItBeforeTheCall() = runTest {
    val queue = LiveRequestQueue()
    val handOff =
      DummyTool("hand_off") { toolContext, _ ->
        toolContext.actions.transferToAgent = "child"
        mapOf("status" to "ok")
      }
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you hand me over?", finished = false))
        emit(modelFunctionCallResponse("hand_off"))
        it.closed.await()
      }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(parentConn),
        tools = listOf(handOff),
        subAgents = listOf(child),
      )

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    val finished = events.filter { it.inputTranscription?.finished == true }
    assertEquals(listOf("Can you hand me over?"), finished.map { it.inputTranscription?.text })
    // Before the call, so the speech is screened before the tool runs.
    val call = events.indexOfFirst { it.functionCalls().isNotEmpty() }
    assertTrue(events.indexOf(finished.single()) < call)
    assertTrue(events.any { it.author == "child" })
  }

  @Test
  fun runLive_customToolTransferAfterBlockedSpeech_restartsWithoutRunningTheTool() = runTest {
    val queue = LiveRequestQueue()
    var runs = 0
    val handOff =
      DummyTool("hand_off") { toolContext, _ ->
        runs++
        toolContext.actions.transferToAgent = "child"
        mapOf("status" to "ok")
      }
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(modelFunctionCallResponse("hand_off"))
        it.closed.await()
      }
    val parentModel =
      RecordingLiveModel(parentConn, ScriptedConn("restarted") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        tools = listOf(handOff),
        subAgents = listOf(child),
        beforeModelCallbacks = listOf(slowScreening(block = true)),
      )

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(listOf(0, 0, 2), listOf(runs, childModel.connectCalls, parentModel.connectCalls))
    assertTrue(events.none { it.actions.transferToAgent != null })
  }

  @Test
  fun runLive_transferWithoutAToolCallAfterBlockedUnfinishedSpeech_restartsWithoutTransferring() =
    runTest {
      // A transfer set by an after-model callback waits for the finished speech; a block drops it.
      assertBlockedSpeechDropsTheTransfer(
        afterModelCallbacks =
          listOf(
            AfterModelCallback { ctx, response ->
              ctx.actions.transferToAgent = "child"
              response
            }
          )
      )
    }

  @Test
  fun runLive_pluginTransferAfterBlockedUnfinishedSpeech_restartsWithoutTransferring(): Unit =
    runBlocking {
      // A transfer set by a plugin's after-model callback also waits for the finished speech.
      val transferring =
        object : Plugin {
          override val name = "transferring"

          override suspend fun afterModel(
            context: CallbackContext,
            response: LlmResponse,
          ): LlmResponse {
            context.actions.transferToAgent = "child"
            return response
          }
        }
      assertBlockedSpeechDropsTheTransfer(pluginManager = PluginManager(listOf(transferring)))
    }

  /**
   * Runs a parent whose speech "hi" is blocked once finished, after [afterModelCallbacks] or a
   * plugin in [pluginManager] set a transfer, and asserts the block restarts without a handover.
   */
  private suspend fun assertBlockedSpeechDropsTheTransfer(
    afterModelCallbacks: List<AfterModelCallback> = emptyList(),
    pluginManager: PluginManager = PluginManager(),
  ) {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        emit(turnComplete())
        // Reached only when nothing blocked the speech.
        queue.close()
        it.closed.await()
      }
    val parentModel =
      RecordingLiveModel(parentConn, ScriptedConn("restarted") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        subAgents = listOf(child),
        beforeModelCallbacks = listOf(slowScreening(block = true)),
        afterModelCallbacks = afterModelCallbacks,
      )

    val events =
      parent.runLive(liveContextFor(parent, queue, pluginManager = pluginManager)).toList()

    assertEquals(1, events.count { it.inputTranscription?.finished == true })
    assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
    assertEquals(2, parentModel.connectCalls)
    assertEquals(0, childModel.connectCalls)
    assertTrue(events.none { it.actions.transferToAgent != null })
  }

  @Test
  fun runLive_connectionEndWhileATransferIsHeld_screensTheSpeechThenTransfers(): Unit =
    runBlocking {
      assertTransfersAfter { emit(goAway()) }
      assertTransfersAfter { throw connectionDrop() }
    }

  /**
   * Holds a transfer for unfinished "hi" until [end] ends the connection; asserts it follows "hi".
   */
  private suspend fun assertTransfersAfter(end: suspend FlowCollector<LlmResponse>.() -> Unit) {
    val queue = LiveRequestQueue()
    val conn =
      ScriptedConn("parent") {
        emit(handleUpdate("h-1"))
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        end()
      }

    val (events, connects) = runTransferringParent(queue, conn, listOf(slowScreening()))

    assertEquals(1 to 1, connects)
    val finished = events.indexOfFirst { it.inputTranscription?.finished == true }
    assertTrue(finished in 0 until events.indexOfFirst { it.actions.transferToAgent == "child" })
  }

  @Test
  fun runLive_dropWhileATransferIsHeld_stopsTheStreamsBeforeTheChildConnects(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val order = mutableListOf<String>()
    val started = CompletableDeferred<Unit>()
    val monitor =
      DummyTool(name = "monitor") { _, _ ->
        flow<String> {
          started.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            order += "stopped"
          }
        }
      }
    val conn =
      ScriptedConn("parent") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        started.await()
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        throw connectionDrop()
      }

    val (_, connects) =
      runTransferringParent(queue, conn, listOf(slowScreening()), listOf(monitor)) {
        order += "child"
      }

    assertEquals(1 to 1, connects)
    assertEquals(listOf("stopped", "child"), order)
  }

  @Test
  fun runLive_streamPausingAsAHeldTransferStopsIt_pausesBeforeTheChildConnects() = runInNode {
    val started = CompletableDeferred<Unit>()
    var childConnected = false
    val conn =
      ScriptedConn("parent") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        started.await()
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        throw connectionDrop()
      }

    val tools = listOf(pausingOnCancelMonitor(started))
    assertFailsWith<NodeInterruptedException> {
      runTransferringParent(LiveRequestQueue(), conn, listOf(slowScreening()), tools) {
        childConnected = true
      }
    }
    assertFalse(childConnected)
  }

  @Test
  fun runLive_finishedCopyReleasesAHeldTransfer_stopsTheStreamsBeforeTheChildConnects() = runTest {
    val queue = LiveRequestQueue()
    val order = mutableListOf<String>()
    val started = CompletableDeferred<Unit>()
    val monitor =
      DummyTool(name = "monitor") { _, _ ->
        flow<String> {
          started.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            order += "stopped"
          }
        }
      }
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        started.await()
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        it.closed.await()
      }

    val (_, connects) =
      runTransferringParent(queue, conn, listOf(slowScreening()), listOf(monitor)) {
        order += "child"
      }

    assertEquals(1 to 1, connects)
    assertEquals(listOf("stopped", "child"), order)
  }

  @Test
  fun runLive_dropWhileATransferIsHeldForBlockedSpeech_restartsWithoutTransferring(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val conn =
        ScriptedConn("parent") {
          emit(handleUpdate("h-1"))
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          throw connectionDrop()
        }

      val (events, connects) = runTransferringParent(queue, conn, listOf(slowScreening(true)))

      assertEquals(2 to 0, connects)
      assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
      assertTrue(events.none { it.actions.transferToAgent != null })
    }

  @Test
  fun runLive_backgroundTransferWhileATransferIsHeldForBlockedSpeech_stillTransfers() {
    runTest {
      // The background answer's transfer lands while a transfer waits for speech a callback blocks.
      val queue = LiveRequestQueue()
      val heldTransferSet = CompletableDeferred<Unit>()
      val route =
        nonBlockingTool("route", transferTo = "child") {
          heldTransferSet.await()
          "routed"
        }
      val conn =
        ScriptedConn("parent") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          heldTransferSet.complete(Unit)
          it.closed.await()
        }

      val (events, connects) =
        runTransferringParent(queue, conn, listOf(slowScreening(true)), listOf(route))

      assertEquals(1 to 1, connects)
      assertTrue(events.none { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
    }
  }

  @Test
  fun runLive_backgroundTaskCompletedWhileATransferIsHeld_endsTheRunWithoutTheTransfer(): Unit =
    runTest {
      // The background answer lands while a callback's transfer waits for the speech to pass.
      val queue = LiveRequestQueue()
      val heldTransferSet = CompletableDeferred<Unit>()
      val answerWritten = CompletableDeferred<Unit>()
      val taskCompleted =
        nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
          heldTransferSet.await()
          "done"
        }
      val conn =
        ScriptedConn("parent") {
          emit(modelFunctionCallResponse(TASK_COMPLETED_TOOL_NAME, id = "tc1"))
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          heldTransferSet.complete(Unit)
          // The speech passes only after the answer, so a transfer that still went would follow it.
          answerWritten.await()
          emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
          emit(turnComplete())
          it.closed.await()
        }
      conn.onSendContent = { content ->
        if (content.parts.any { it.functionResponse?.name == TASK_COMPLETED_TOOL_NAME }) {
          answerWritten.complete(Unit)
        }
      }

      val (events, connects) =
        runTransferringParent(queue, conn, listOf(slowScreening()), listOf(taskCompleted))

      assertEquals(1 to 0, connects)
      assertTrue(events.none { it.actions.transferToAgent != null })
    }

  @Test
  fun runLive_receiveDropAfterABackgroundTaskCompleted_storesOneAnswerPerCall() {
    runTest {
      // The drop lands while the caller handles the task_completed answer, so the handover stops
      // and drains after it; the last call would answer while the caller handles a drained one.
      val taskCompletedSeen = CompletableDeferred<Unit>()
      val firstDrained = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool(TASK_COMPLETED_TOOL_NAME) { "done" },
          nonBlockingTool("first") {
            taskCompletedSeen.await()
            "a"
          },
          nonBlockingTool("second") {
            firstDrained.await()
            "b"
          },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          taskCompletedSeen.await()
          throw connectionDrop()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)
      val runner = InMemoryRunner(agent = agent)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            val names = event.functionResponses().map { it.name }
            if (TASK_COMPLETED_TOOL_NAME in names) taskCompletedSeen.complete(Unit)
            if ("first" in names) firstDrained.complete(Unit)
            if (names.isNotEmpty()) delay(100)
          }
          .toList()

      // The handover ends the run despite the drop, and no call is answered twice.
      val stored = runner.sessionService.getSession(SessionKey(runner.appName, "u", "s"))?.events
      val answers = stored.orEmpty().flatMap { it.functionResponses() }.groupingBy { it.id }
      assertEquals(
        mapOf(TASK_COMPLETED_TOOL_NAME to 1, "first" to 1, "second" to 1),
        answers.eachCount(),
      )
    }
  }

  private fun toolCallsResponse(tools: List<BaseTool>): LlmResponse =
    LlmResponse(
      content =
        Content(Role.MODEL, tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) })
    )

  private fun routerWithChild(
    conn: ScriptedConn,
    tools: List<BaseTool>,
    childSent: MutableList<Content>? = null,
  ): Pair<LlmAgent, RecordingLiveModel> {
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("sunny"), turnComplete = true))
      }
    if (childSent != null) childConn.onSendContent = { childSent += it }
    val childModel = RecordingLiveModel(childConn)
    val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
    val router =
      LlmAgent(
        name = "router",
        model = RecordingLiveModel(conn),
        subAgents = listOf(child),
        tools = tools,
      )
    return router to childModel
  }

  @Test
  fun runLive_cleanCloseWithBufferedBackgroundTransfer_handsOverAfterThePause() {
    runTest {
      // The server closes while the caller holds the first answer; the others are buffered.
      val firstSeen = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool("second") {
            firstSeen.await()
            "b"
          },
          nonBlockingTool("route", transferTo = "child") {
            firstSeen.await()
            "routed"
          },
        )
      val conn =
        ScriptedConn("router") {
          emit(toolCallsResponse(tools))
          firstSeen.await()
        }
      val childSent = mutableListOf<Content>()
      val (agent, childModel) = routerWithChild(conn, tools, childSent)

      val events =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            if (event.functionResponses().any { it.id == "first" }) {
              firstSeen.complete(Unit)
              delay(100)
            }
          }
          .toList()

      assertEquals(1, childModel.connectCalls)
      // Each buffered answer reaches the caller once, in order, before the target speaks.
      assertEquals(
        listOf("first", "second", "route", "sunny"),
        events.mapNotNull { e ->
          e.functionResponses().singleOrNull()?.id ?: e.content?.parts?.singleOrNull()?.text
        },
      )
      // None of them is left queued for the target's connection.
      assertEquals(emptyList<Content>(), childSent)
      // One handover pause, with no wait for an answer the closed connection can't take.
      assertThat(testScheduler.currentTime).isAtLeast(200L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_cleanCloseWithBufferedTaskCompleted_storesACallFinishingInThePause() {
    runTest {
      // The task_completed answer is buffered at close, and lookup finishes in the pause after it.
      val firstSeen = CompletableDeferred<Unit>()
      val taskCompletedSeen = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
            firstSeen.await()
            "done"
          },
          nonBlockingTool("lookup") {
            taskCompletedSeen.await()
            delay(50.milliseconds)
            "found"
          },
        )
      val conn =
        ScriptedConn("agent") {
          emit(toolCallsResponse(tools))
          firstSeen.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)
      val runner = InMemoryRunner(agent = agent)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            val ids = event.functionResponses().map { it.id }
            if ("first" in ids) {
              firstSeen.complete(Unit)
              delay(100)
            }
            if (TASK_COMPLETED_TOOL_NAME in ids) taskCompletedSeen.complete(Unit)
          }
          .toList()

      assertEquals(
        listOf(
          "first" to mapOf("result" to "a"),
          TASK_COMPLETED_TOOL_NAME to mapOf("result" to "done"),
          "lookup" to mapOf("result" to "found"),
        ),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun runLive_cleanCloseWithBufferedStreamMessage_streamsOnThroughTheTaskCompletedPause() {
    runTest {
      // A stream message and task_completed answer are buffered at close, in that order.
      val tickerStarted = CompletableDeferred<Unit>()
      val firstSeen = CompletableDeferred<Unit>()
      val tickIn = CompletableDeferred<Unit>()
      val taskCompletedSeen = CompletableDeferred<Unit>()
      val ticker =
        DummyTool(name = "ticker") { _, _ ->
          flow<Any> {
            tickerStarted.complete(Unit)
            firstSeen.await()
            tickIn.complete(Unit)
            emit(Event(content = Content(Role.USER, listOf(Part(text = "tick 1")))))
            taskCompletedSeen.await()
            emit(Event(content = Content(Role.USER, listOf(Part(text = "tick 2")))))
            awaitCancellation()
          }
        }
      val tools =
        listOf(
          nonBlockingTool("first") {
            tickerStarted.await()
            "a"
          },
          nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
            tickIn.await()
            "done"
          },
          ticker,
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          firstSeen.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)

      val events =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            val ids = event.functionResponses().map { it.id }
            if ("first" in ids) {
              firstSeen.complete(Unit)
              delay(100)
            }
            if (TASK_COMPLETED_TOOL_NAME in ids) taskCompletedSeen.complete(Unit)
          }
          .toList()

      // The stream's second message comes during the pause, as at the end of a turn.
      assertEquals(
        listOf("tick 1", "tick 2"),
        events.mapNotNull { e -> e.content?.parts?.singleOrNull()?.text?.takeIf { "tick" in it } },
      )
    }
  }

  @Test
  fun runLive_cleanCloseWithHandleAndBufferedStreamMessage_keepsStreamingOnResume() = runTest {
    val aSeen = CompletableDeferred<Unit>()
    val queue = LiveRequestQueue()
    val tools =
      listOf(
        DummyTool("a") { _, _ ->
          flow<Any> {
            emit(Event(content = userMessage("a1")))
            awaitCancellation()
          }
        },
        DummyTool("b") { _, _ ->
          flow<Any> {
            aSeen.await()
            emit(Event(content = userMessage("b1")))
            emit(Event(content = userMessage("b2")))
            awaitCancellation()
          }
        },
      )
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(toolCallsResponse(tools))
        aSeen.await()
      }
    val second = ScriptedConn("c1") { withTimeoutOrNull(10.seconds) { it.closed.await() } }
    val model = RecordingLiveModel(first, second)
    val ticks = mutableListOf<String>()
    InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = tools))
      .runLive("u", "s", queue)
      .onEach { e ->
        val text = e.content?.parts?.singleOrNull()?.text ?: return@onEach
        if (text in setOf("a1", "b1", "b2")) ticks += text
        if (text == "a1") {
          aSeen.complete(Unit)
          delay(100)
        }
        if (text == "b2") queue.close()
      }
      .toList()
    assertEquals(2, model.connectCalls)
    assertEquals(listOf("a1", "b1", "b2"), ticks)
  }

  @Test
  fun runLive_cleanCloseWithHandleAndBufferedBackgroundAnswer_sendsAnswerOnResume() {
    runTest {
      val firstSeen = CompletableDeferred<Unit>()
      val secondSent = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool("second") {
            firstSeen.await()
            "b"
          },
        )
      val first =
        ScriptedConn("c0") {
          emit(handleUpdate("h-1"))
          emit(toolCallsResponse(tools))
          firstSeen.await()
        }
      val sentIds = mutableListOf<String>()
      val second =
        ScriptedConn("c1") {
          withTimeoutOrNull(5.seconds) { secondSent.await() }
          emit(turnComplete())
        }
      second.onSendContent = { c ->
        val ids = c.parts.mapNotNull { it.functionResponse?.id }
        sentIds += ids
        if ("second" in ids) secondSent.complete(Unit)
      }
      val queue = LiveRequestQueue()
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(first, second), tools = tools)
      InMemoryRunner(agent = agent)
        .runLive("u", "s", queue)
        .onEach { e ->
          if (e.functionResponses().any { it.id == "first" }) {
            firstSeen.complete(Unit)
            delay(100)
          }
          if (e.turnComplete) queue.close()
        }
        .toList()
      assertTrue("second" in sentIds, "sent=$sentIds")
    }
  }

  @Test
  fun runLive_dropWithBufferedBackgroundTransfer_failsInsteadOfHandingOver() {
    runTest {
      val firstSeen = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool("route", transferTo = "child") {
            firstSeen.await()
            "routed"
          },
        )
      val conn =
        ScriptedConn("router") {
          emit(toolCallsResponse(tools))
          firstSeen.await()
          throw connectionDrop()
        }
      val (agent, childModel) = routerWithChild(conn, tools)
      assertFailsWith<GenAiApiException> {
        InMemoryRunner(agent = agent)
          .runLive("u", "s", LiveRequestQueue())
          .onEach { e ->
            if (e.functionResponses().any { it.id == "first" }) {
              firstSeen.complete(Unit)
              delay(100)
            }
          }
          .toList()
      }
      assertEquals(0, childModel.connectCalls)
    }
  }

  @Test
  fun runLive_taskCompletedAnswerAsTheServerCloses_pausesAndKeepsItFromTheNextStep() {
    runTest {
      // Writes fail once the server closes, and the reading stops at the handover, not the close.
      val firstSeen = CompletableDeferred<Unit>()
      val taskCompletedSeen = CompletableDeferred<Unit>()
      var serverClosed = false
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
            firstSeen.await()
            "done"
          },
          nonBlockingTool("lookup") {
            taskCompletedSeen.await()
            delay(50.milliseconds)
            "found"
          },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          firstSeen.await()
          serverClosed = true
          awaitCancellation()
        }
      conn.onSendContent = { if (serverClosed) throw IllegalStateException("closed") }
      val nextConn =
        ScriptedConn("next") {
          emit(LlmResponse(content = modelMessage("next"), turnComplete = true))
        }
      val nextSent = mutableListOf<Content>()
      nextConn.onSendContent = { nextSent += it }
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(
              LlmAgent(
                name = "step1",
                description = "A sequential step.",
                model = RecordingLiveModel(conn),
                tools = tools,
              ),
              LlmAgent(
                name = "step2",
                description = "A sequential step.",
                model = RecordingLiveModel(nextConn),
              ),
            ),
        )
      val runner = InMemoryRunner(agent = sequence)

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            val ids = event.functionResponses().map { it.id }
            if ("first" in ids) {
              firstSeen.complete(Unit)
              delay(100)
            }
            if (TASK_COMPLETED_TOOL_NAME in ids) taskCompletedSeen.complete(Unit)
          }
          .toList()

      // The failed write skips only the wait for the answer's write, not the pause.
      assertEquals(
        listOf(
          "first" to mapOf("result" to "a"),
          TASK_COMPLETED_TOOL_NAME to mapOf("result" to "done"),
          "lookup" to mapOf("result" to "found"),
        ),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      // The answer the closed connection never took doesn't reach the next step either.
      assertEquals(emptyList<Content>(), nextSent)
    }
  }

  @Test
  fun runLive_backgroundTransferAsTheConnectionClosesCleanly_dropsItsUnwrittenAnswer() {
    runTest {
      // The caller holds the transfer's answer as the server closes, and no write gets through.
      val firstSeen = CompletableDeferred<Unit>()
      val routeSeen = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool("route", transferTo = "child") {
            firstSeen.await()
            "routed"
          },
        )
      val conn =
        ScriptedConn("router") {
          emit(toolCallsResponse(tools))
          routeSeen.await()
        }
      conn.onSendContent = { content ->
        if (content.parts.any { it.functionResponse != null }) awaitCancellation()
      }
      val childSent = mutableListOf<Content>()
      val (agent, childModel) = routerWithChild(conn, tools, childSent)

      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event ->
            val ids = event.functionResponses().map { it.id }
            if ("first" in ids) firstSeen.complete(Unit)
            if ("route" in ids) {
              routeSeen.complete(Unit)
              delay(100)
            }
          }
          .toList()

      assertEquals(1, childModel.connectCalls)
      // The closed connection never took the transfer's answer, and the target doesn't get it.
      assertEquals(emptyList<Content>(), childSent)
      // One handover pause, with no wait for a write the closed connection never takes.
      assertThat(testScheduler.currentTime).isAtLeast(200L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_backgroundTransferAnsweringAsTheReadingEnds_stillPausesAndDropsItsAnswer() {
    runTest {
      // Both finish at 100 ms, so the answer lands just after the reading has found the close.
      val tools =
        listOf(
          nonBlockingTool("route", transferTo = "child") {
            delay(100.milliseconds)
            yield()
            "routed"
          }
        )
      val conn =
        ScriptedConn("router") {
          // A handle would resume the session, so only the late answer's handover ends it.
          emit(handleUpdate("h-1"))
          emit(toolCallsResponse(tools))
          delay(100.milliseconds)
        }
      val childSent = mutableListOf<Content>()
      val (agent, childModel) = routerWithChild(conn, tools, childSent)

      val unused = InMemoryRunner(agent = agent).runLive("u", "s", LiveRequestQueue()).toList()

      assertEquals(1, childModel.connectCalls)
      // As for a buffered answer at close: one pause, and nothing left for the target.
      assertEquals(emptyList<Content>(), childSent)
      assertThat(testScheduler.currentTime).isAtLeast(200L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  /**
   * A transfer target that, once connected, gets "hello child" and then the queue's close, and
   * records in [sent] the texts and answer ids written to it, so a stale answer would show.
   */
  private fun helloChild(
    queue: LiveRequestQueue,
    sent: MutableList<String>,
  ): Pair<LlmAgent, RecordingLiveModel> {
    val conn = ScriptedConn("child") { it.closed.await() }
    conn.onSendContent = { content ->
      sent += content.parts.mapNotNull { it.text ?: it.functionResponse?.id }
    }
    val model =
      RecordingLiveModel(
        conn,
        onConnect = {
          queue.sendContent(userMessage("hello child"))
          queue.close()
        },
      )
    return LlmAgent(name = "child", description = "The transfer target.", model = model) to model
  }

  @Test
  fun runLive_backgroundTransferAtAGoAwayWithoutADrain_handsOverWithoutWaitingForTheWrite(): Unit =
    runTest {
      // The go-away comes while the caller holds the transfer's answer, whose write never returns.
      val queue = LiveRequestQueue()
      val routeSeen = CompletableDeferred<Unit>()
      val goAwayDone = CompletableDeferred<Unit>()
      val route = nonBlockingTool("route", transferTo = "child") { "routed" }
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          routeSeen.await()
          try {
            emit(goAway())
          } finally {
            goAwayDone.complete(Unit)
          }
        }
      conn.onSendContent = { content ->
        if (content.parts.any { it.functionResponse != null }) awaitCancellation()
      }
      val childSent = mutableListOf<String>()
      val (child, childModel) = helloChild(queue, childSent)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val events =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "r1" }) {
              routeSeen.complete(Unit)
              goAwayDone.await()
            }
          }
          .toList()

      assertEquals(1, childModel.connectCalls)
      assertEquals(listOf("r1"), events.flatMap { it.functionResponses() }.map { it.id })
      // The retiring connection never took the answer, and the target doesn't get it either.
      assertEquals(listOf("hello child"), childSent)
      // One handover pause, with no 5 s wait for a write the retiring connection never takes.
      assertThat(testScheduler.currentTime).isAtLeast(100L)
      assertThat(testScheduler.currentTime).isLessThan(500L)
    }

  @Test
  fun runLive_hangUpInTheHandoverPauseAfterAGoAway_endsTheRunWithoutTheHandover() {
    runTest {
      // The caller hangs up once it has the transfer's answer, after the go-away ended the reading.
      val queue = LiveRequestQueue()
      val routeSeen = CompletableDeferred<Unit>()
      val goAwayDone = CompletableDeferred<Unit>()
      val route = nonBlockingTool("route", transferTo = "child") { "routed" }
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          routeSeen.await()
          try {
            emit(goAway())
          } finally {
            goAwayDone.complete(Unit)
          }
        }
      val (child, childModel) = helloChild(queue, mutableListOf())
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val events =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "r1" }) {
              routeSeen.complete(Unit)
              goAwayDone.await()
              launch {
                delay(50)
                queue.close()
              }
            }
          }
          .toList()

      assertEquals(listOf("r1"), events.flatMap { it.functionResponses() }.map { it.id })
      assertEquals(0, childModel.connectCalls)
      assertThat(testScheduler.currentTime).isLessThan(100L)
    }
  }

  @Test
  fun runLive_backgroundTransferAtAGoAwayAfterTheCallerClosed_deliversTheQueuedInput(): Unit =
    runTest {
      // The caller closed with input queued behind a write that never returns, then a go-away.
      val queue = LiveRequestQueue()
      queue.sendContent(userMessage("a"))
      queue.sendContent(userMessage("bye"))
      queue.close()
      val routeSeen = CompletableDeferred<Unit>()
      val goAwayDone = CompletableDeferred<Unit>()
      val route = nonBlockingTool("route", transferTo = "child") { "routed" }
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          routeSeen.await()
          try {
            emit(goAway())
          } finally {
            goAwayDone.complete(Unit)
          }
        }
      conn.onSendContent = { awaitCancellation() }
      val childSent = mutableListOf<String>()
      val (child, childModel) = helloChild(queue, childSent)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "r1" }) {
              routeSeen.complete(Unit)
              goAwayDone.await()
            }
          }
          .toList()

      // The close came before the go-away, so the target still runs and gets the queued input.
      assertEquals(1, childModel.connectCalls)
      assertEquals(listOf("bye"), childSent)
    }

  @Test
  fun runLive_modelTransferWhoseAnswerWriteFails_handsOverWithoutWaitingForTheWrite(): Unit =
    runTest {
      // The connection is closed, so the write of the transfer's answer fails.
      val queue = LiveRequestQueue()
      val conn =
        ScriptedConn("router") {
          emit(modelTransferToAgentResponse("child", id = "t1"))
          it.closed.await()
        }
      conn.onSendContent = { content ->
        if (content.parts.any { it.functionResponse != null }) {
          throw IllegalStateException("closed")
        }
      }
      val childSent = mutableListOf<String>()
      val (child, childModel) = helloChild(queue, childSent)
      val agent =
        LlmAgent(name = "router", model = RecordingLiveModel(conn), subAgents = listOf(child))

      val events = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

      assertEquals(1, childModel.connectCalls)
      assertEquals(listOf("t1"), events.flatMap { it.functionResponses() }.map { it.id })
      // The closed connection never took the answer, and the target doesn't get it either.
      assertEquals(listOf("hello child"), childSent)
      // The failed write ends the wait for it, so only the handover pause remains.
      assertThat(testScheduler.currentTime).isAtLeast(100L)
      assertThat(testScheduler.currentTime).isLessThan(500L)
    }

  @Test
  fun runLive_modelTransferQueuedBehindAFailedWrite_keepsItsAnswerFromTheTarget(): Unit = runTest {
    // A realtime write fails first, so the transfer's answer is still queued at the handover.
    val queue = LiveRequestQueue()
    queue.sendActivityStart()
    val conn =
      ScriptedConn("router") {
        emit(modelTransferToAgentResponse("child", id = "t1"))
        it.closed.await()
      }
    conn.onSendRealtime = { throw IllegalStateException("closed") }
    val childSent = mutableListOf<String>()
    val (child, childModel) = helloChild(queue, childSent)
    val agent =
      LlmAgent(name = "router", model = RecordingLiveModel(conn), subAgents = listOf(child))

    val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

    assertEquals(1, childModel.connectCalls)
    // The target never made the call, so it gets the caller's words but not the answer.
    assertEquals(listOf("hello child"), childSent)
    // The failed write ends the wait for the answer's write, so only the handover pause remains.
    assertThat(testScheduler.currentTime).isAtLeast(100L)
    assertThat(testScheduler.currentTime).isLessThan(500L)
  }

  @Test
  fun runLive_modelTransferBehindFailedWriteCancelledBeforeHandover_discardsItsAnswer(): Unit =
    runTest {
      // The run is cancelled during the handover pause after a failed write, before the handover.
      val queue = LiveRequestQueue()
      queue.sendActivityStart()
      val writeStarted = CompletableDeferred<Unit>()
      val transferSeen = CompletableDeferred<Unit>()
      val conn =
        ScriptedConn("router") {
          writeStarted.await()
          // Let t = 0 drain so the sender records the write failure before the transfer arrives.
          delay(1)
          emit(modelTransferToAgentResponse("child", id = "t1"))
          it.closed.await()
        }
      conn.onSendRealtime = {
        writeStarted.complete(Unit)
        throw IllegalStateException("closed")
      }
      val childSent = mutableListOf<String>()
      val (child, _) = helloChild(queue, childSent)
      val agent =
        LlmAgent(name = "router", model = RecordingLiveModel(conn), subAgents = listOf(child))

      val runJob = launch {
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "t1" }) transferSeen.complete(Unit)
          }
          .collect {}
      }
      transferSeen.await()
      // Cancel once t1's answer is queued and the handover pause is running, before the target.
      delay(50)
      runJob.cancelAndJoin()
      // A later run on the same queue must not receive the unwritten transfer answer.
      val unusedNext = InMemoryRunner(agent = child).runLive("u", "s2", queue).toList()

      assertEquals(listOf("hello child"), childSent)
    }

  @Test
  fun runLive_modelTransferBehindFailedWriteAbortedOnDrainedToolEvent_discardsItsAnswer(): Unit =
    runTest {
      // Caller aborts on a drained tool event during handover after a failed write.
      val queue = LiveRequestQueue()
      val answered = CompletableDeferred<Unit>()
      val writeStarted = CompletableDeferred<Unit>()
      val transferSeen = CompletableDeferred<Unit>()
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("notifier", id = "c1"))
          answered.await()
          queue.sendActivityStart()
          writeStarted.await()
          delay(1)
          emit(modelTransferToAgentResponse("child", id = "t1"))
          it.closed.await()
        }
      conn.onSendContent = { answered.complete(Unit) }
      conn.onSendRealtime = {
        writeStarted.complete(Unit)
        throw IllegalStateException("closed")
      }
      val notifier =
        DummyTool("notifier") { _, _ ->
          flow {
            transferSeen.await()
            emit(Event(content = modelMessage("checking")))
          }
        }
      val childSent = mutableListOf<String>()
      val (child, _) = helloChild(queue, childSent)
      val agent =
        LlmAgent(
          "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(notifier),
        )

      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "t1" }) {
              transferSeen.complete(Unit)
              delay(1)
            }
          }
          .first { it.content?.parts?.any { p -> p.text == "checking" } == true }
      val unusedNext = InMemoryRunner(agent = child).runLive("u", "s2", queue).toList()

      assertEquals(listOf("hello child"), childSent)
    }

  @Test
  fun runLive_modelTransferQueuedBehindASendDrop_keepsItsAnswerFromTheTarget(): Unit = runTest {
    // A realtime write drops once the transfer's answer is queued behind it.
    val queue = LiveRequestQueue()
    queue.sendActivityStart()
    val transferQueued = CompletableDeferred<Unit>()
    val conn =
      ScriptedConn("router") {
        emit(modelTransferToAgentResponse("child", id = "t1"))
        it.closed.await()
      }
    conn.onSendRealtime = {
      transferQueued.await()
      // Let t = 0 drain so the receiver queues t1 before the drop fires at 1 ms.
      delay(1)
      throw connectionDrop()
    }
    val childSent = mutableListOf<String>()
    val (child, childModel) = helloChild(queue, childSent)
    val agent =
      LlmAgent(name = "router", model = RecordingLiveModel(conn), subAgents = listOf(child))

    val unused =
      InMemoryRunner(agent = agent)
        .runLive("u", "s", queue)
        .onEach { event ->
          if (event.functionResponses().any { it.id == "t1" }) transferQueued.complete(Unit)
        }
        .toList()

    assertEquals(1, childModel.connectCalls)
    assertEquals(listOf("hello child"), childSent)
  }

  @Test
  fun runLive_modelTransferQueuedBehindHungWriteAtReceiveDrop_keepsItsAnswerFromTheTarget(): Unit =
    runTest {
      // A receive-side drop in the pause ends the attempt while a hung write holds the answer.
      val queue = LiveRequestQueue()
      queue.sendActivityStart()
      val conn =
        ScriptedConn(
          "router",
          afterwards = {
            delay(1)
            throw connectionDrop()
          },
        ) {
          emit(modelTransferToAgentResponse("child", id = "t1"))
        }
      conn.onSendRealtime = { awaitCancellation() }
      val childSent = mutableListOf<String>()
      val (child, childModel) = helloChild(queue, childSent)
      val agent =
        LlmAgent(name = "router", model = RecordingLiveModel(conn), subAgents = listOf(child))

      val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

      assertEquals(1, childModel.connectCalls)
      assertEquals(listOf("hello child"), childSent)
    }

  @Test
  fun runLive_sequentialStepTaskCompletedQueuedBehindAFailedWrite_advancesWithoutLeakingAnswer():
    Unit = runTest {
    // A realtime write fails first, so the task_completed answer is still queued at step 1's end.
    val queue = LiveRequestQueue()
    queue.sendActivityStart()
    val step1Conn =
      ScriptedConn("step1") {
        emit(taskCompletedCall("tc1"))
        it.closed.await()
      }
    step1Conn.onSendRealtime = { throw IllegalStateException("closed") }
    val step2Sent = mutableListOf<String>()
    val (step2, step2Model) = helloChild(queue, step2Sent)
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", RecordingLiveModel(step1Conn)), step2),
      )

    val events = InMemoryRunner(agent = sequence).runLive("u", "s", queue).toList()

    assertEquals(1, step2Model.connectCalls)
    assertEquals(listOf("tc1"), events.flatMap { it.functionResponses() }.map { it.id })
    // Step 2 never made the call, so it gets the caller's words but not step 1's answer.
    assertEquals(listOf("hello child"), step2Sent)
    // The failed write ends the 5 s wait early, leaving only the handover pause.
    assertThat(testScheduler.currentTime).isAtLeast(100L)
    assertThat(testScheduler.currentTime).isLessThan(500L)
  }

  @Test
  fun runLive_modelTransferTimedOutOnOpenConnection_stillReachesTheTarget(): Unit = runTest {
    // The connection stays open behind a hung realtime write, so the 5 s bound expires cleanly.
    val queue = LiveRequestQueue()
    queue.sendActivityStart()
    val conn =
      ScriptedConn("router") {
        emit(modelTransferToAgentResponse("child", id = "t1"))
        it.closed.await()
      }
    conn.onSendRealtime = { awaitCancellation() }
    val childSent = mutableListOf<String>()
    val (child, childModel) = helloChild(queue, childSent)
    val agent =
      LlmAgent(name = "router", model = RecordingLiveModel(conn), subAgents = listOf(child))

    val unused = InMemoryRunner(agent = agent).runLive("u", "s", queue).toList()

    assertEquals(1, childModel.connectCalls)
    assertEquals(listOf("t1", "hello child"), childSent)
    // Waits the full 5 s answer bound plus the handover pause before transferring.
    assertThat(testScheduler.currentTime).isAtLeast(5_100L)
  }

  @Test
  fun runLive_inputSentAsTheConnectionClosesCleanly_reachesTheTransferTarget() {
    runTest {
      // The caller speaks while it holds the transfer's answer, after the server has closed.
      val routeSeen = CompletableDeferred<Unit>()
      var serverClosed = false
      val route = nonBlockingTool("route", transferTo = "child") { "routed" }
      val queue = LiveRequestQueue()
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          routeSeen.await()
          serverClosed = true
        }
      conn.onSendContent = { if (serverClosed) throw IllegalStateException("closed") }
      val childSent = mutableListOf<String>()
      val childConn = ScriptedConn("child") { withTimeoutOrNull(10.seconds) { it.closed.await() } }
      childConn.onSendContent = { content ->
        childSent += content.parts.mapNotNull { it.text ?: it.functionResponse?.id }
        queue.close()
      }
      val child =
        LlmAgent(
          name = "child",
          description = "The transfer target.",
          model = RecordingLiveModel(childConn),
        )
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(route),
        )

      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            if (event.functionResponses().any { it.id == "r1" }) {
              routeSeen.complete(Unit)
              delay(100)
              queue.sendContent(userMessage("hello child"))
            }
          }
          .toList()

      // The closed connection never took the input, and the target gets it without the answer.
      assertEquals(listOf("hello child"), childSent)
    }
  }

  @Test
  fun runLive_hangUpInTheCleanCloseHandoverPause_endsTheRunWithoutTheHandover() {
    runTest {
      // The transfer answer is buffered at close, and the caller hangs up in the pause after it.
      val firstSeen = CompletableDeferred<Unit>()
      val queue = LiveRequestQueue()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool("route", transferTo = "child") {
            firstSeen.await()
            "routed"
          },
        )
      val conn =
        ScriptedConn("router") {
          emit(toolCallsResponse(tools))
          firstSeen.await()
        }
      val (agent, childModel) = routerWithChild(conn, tools)

      val unused =
        InMemoryRunner(agent = agent)
          .runLive("u", "s", queue)
          .onEach { event ->
            val ids = event.functionResponses().map { it.id }
            if ("first" in ids) {
              firstSeen.complete(Unit)
              delay(100)
            }
            if ("route" in ids) {
              backgroundScope.launch {
                delay(50)
                queue.close()
              }
            }
          }
          .toList()

      // The run paused for the handover until the hang-up, which then ended it, as in the turn.
      assertEquals(0, childModel.connectCalls)
      assertThat(testScheduler.currentTime).isAtLeast(150L)
      assertThat(testScheduler.currentTime).isLessThan(200L)
    }
  }

  @Test
  fun runLive_cleanCloseWhileABackgroundCallRuns_storesItsAnswerOnceItComes() {
    runTest {
      // The server closes as soon as the call starts, and the call answers two seconds later.
      val started = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          started.complete(Unit)
          delay(2.seconds)
          "found"
        }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          started.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)

      val events = runner.runLive("u", "s", LiveRequestQueue()).toList()

      // The caller and the session get the call's own answer, and the run ends once it comes.
      assertEquals(listOf("c1"), events.flatMap { it.functionResponses() }.map { it.id })
      assertEquals(
        listOf("c1" to mapOf("result" to "found")),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(2_000L)
      assertThat(testScheduler.currentTime).isLessThan(3_000L)
    }
  }

  @Test
  fun runLive_cleanCloseWithACallRunningPastTenSeconds_storesTheEarlierAnswerAndStopsIt() {
    runTest {
      // Both calls run at the close: early answers just inside ten seconds, late never does.
      val started = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("early") {
            started.complete(Unit)
            delay(9_900.milliseconds)
            "found"
          },
          nonBlockingTool("late") { awaitCancellation() },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          started.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)
      val runner = InMemoryRunner(agent = agent)

      val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

      val stopped = "late was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("early" to mapOf("result" to "found"), "late" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      // The call still running is stopped once the ten seconds are up.
      assertThat(testScheduler.currentTime).isAtLeast(10_000L)
      assertThat(testScheduler.currentTime).isLessThan(11_000L)
    }
  }

  @Test
  fun runLive_hangUpWhileABackgroundCallRuns_storesItsAnswerOnceItComes() {
    runTest {
      // The caller hangs up as soon as it sees the call, which answers half a second later.
      val queue = LiveRequestQueue()
      val lookup =
        nonBlockingTool("lookup") {
          delay(500.milliseconds)
          "done"
        }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          it.closed.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)

      val events =
        runner
          .runLive("u", "s", queue)
          .onEach { event -> if (event.functionCalls().isNotEmpty()) queue.close() }
          .toList()

      assertEquals(listOf("c1"), events.flatMap { it.functionResponses() }.map { it.id })
      assertEquals(
        listOf("c1" to mapOf("result" to "done")),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun runLive_hangUpWhileABackgroundTransferRuns_storesItsAnswerWithoutTheTransfer() {
    runTest {
      // The caller hangs up on seeing the call, so its transfer lands in the end-of-run wait.
      val queue = LiveRequestQueue()
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          it.closed.await()
        }
      val route =
        nonBlockingTool("route", transferTo = "child") {
          delay(500.milliseconds)
          "routed"
        }
      val childModel = RecordingLiveModel(ScriptedConn("child") {})
      val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = agent)

      val events =
        runner
          .runLive("u", "s", queue)
          .onEach { if (it.functionCalls().isNotEmpty()) queue.close() }
          .toList()

      assertEquals(0, childModel.connectCalls)
      val emitted = events.single { it.functionResponses().isNotEmpty() }
      assertNull(emitted.actions.transferToAgent)
      val stored = runner.storedEvents().single { it.functionResponses().isNotEmpty() }
      assertEquals(mapOf("result" to "routed"), stored.functionResponses().single().response)
      assertNull(stored.actions.transferToAgent)
    }
  }

  @Test
  fun runLive_hangUpInTheCleanCloseWaitBeforeATransferAnswers_storesBothWithoutTheTransfer() {
    runTest {
      // The caller hangs up during the clean-close wait, before route or lookup has answered.
      val queue = LiveRequestQueue()
      val started = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("route", transferTo = "child") {
            started.complete(Unit)
            delay(500.milliseconds)
            "routed"
          },
          nonBlockingTool("lookup") {
            delay(1.seconds)
            "found"
          },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("router") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          started.await()
        }
      val childModel = RecordingLiveModel(ScriptedConn("child") {})
      val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = tools,
        )
      val runner = InMemoryRunner(agent = agent)
      launch {
        delay(200.milliseconds)
        queue.close()
      }

      val unused = runner.runLive("u", "s", queue).toList()

      assertEquals(0, childModel.connectCalls)
      val answers = runner.storedEvents().filter { it.functionResponses().isNotEmpty() }
      assertEquals(
        listOf("route" to mapOf("result" to "routed"), "lookup" to mapOf("result" to "found")),
        answers.flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertEquals(listOf(null, null), answers.map { it.actions.transferToAgent })
    }
  }

  @Test
  fun runLive_transferAnswerInTheCleanCloseWait_handsOverWithoutWaitingForTheOtherCall() {
    runTest {
      // Both calls run at the close: route transfers after half a second, lookup never answers.
      val started = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("route", transferTo = "child") {
            started.complete(Unit)
            delay(500.milliseconds)
            "routed"
          },
          nonBlockingTool("lookup") { awaitCancellation() },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("router") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          started.await()
        }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("sunny"), turnComplete = true))
        }
      val childModel = RecordingLiveModel(childConn)
      val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = tools,
        )
      val runner = InMemoryRunner(agent = agent)

      val events = runner.runLive("u", "s", LiveRequestQueue()).toList()

      // The answer hands over after the transfer pause, and the call still running is stopped.
      assertEquals(1, childModel.connectCalls)
      assertEquals(
        listOf("route", "sunny"),
        events.mapNotNull { e ->
          e.functionResponses().singleOrNull()?.id ?: e.content?.parts?.singleOrNull()?.text
        },
      )
      val stopped = "lookup was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("route" to mapOf("result" to "routed"), "lookup" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(600L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_dropWithoutAHandleWhileABackgroundCallRuns_failsWithoutWaitingForIt() {
    runTest {
      val started = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          started.complete(Unit)
          awaitCancellation()
        }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          started.await()
          throw connectionDrop()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)

      assertFailsWith<GenAiApiException> { runner.runLive("u", "s", LiveRequestQueue()).toList() }

      // A failed run stops the call at once, without the wait a normal end has.
      val stopped = "lookup was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("c1" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  /**
   * A runner whose live agent calls `lookup` in the background, and whose connection drops with no
   * handle just as the call finishes, before the turn takes its answer.
   */
  private fun runnerWithADropRightAfterABackgroundAnswer(): InMemoryRunner {
    val release = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    val lookup =
      nonBlockingTool("lookup") {
        release.await()
        finished.complete(Unit)
        "found"
      }
    val conn =
      ScriptedConn("agent") {
        emit(modelFunctionCallResponse("lookup", id = "c1"))
        release.complete(Unit)
        finished.await()
        throw connectionDrop()
      }
    val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
    return InMemoryRunner(agent = agent)
  }

  @Test
  fun runLive_dropWithoutAHandleAfterABackgroundCallFinished_deliversItsAnswerThenFails() {
    runBlocking {
      val runner = runnerWithADropRightAfterABackgroundAnswer()
      val answered = mutableListOf<String?>()

      assertFailsWith<GenAiApiException> {
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event -> answered += event.functionResponses().map { it.id } }
          .toList()
      }

      // The caller and the session get the call's own answer once, and no "stopped" one.
      assertEquals(listOf("c1"), answered)
      assertEquals(
        listOf("c1" to mapOf("result" to "found")),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun runLive_callerStopsAtTheAnswerHandedOverAfterADrop_stillFailsWithTheDrop() {
    runBlocking {
      val runner = runnerWithADropRightAfterABackgroundAnswer()

      assertFailsWith<GenAiApiException> {
        runner.runLive("u", "s", LiveRequestQueue()).first { it.functionResponses().isNotEmpty() }
      }

      // Stopping at the answer, as a workflow node does at a handover, doesn't hide the failure.
      assertEquals(
        listOf("c1" to mapOf("result" to "found")),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun runLive_callerThrowsOnTheAnswerHandedOverAfterADrop_stillFailsWithTheDrop() {
    runBlocking {
      val runner = runnerWithADropRightAfterABackgroundAnswer()

      assertFailsWith<GenAiApiException> {
        runner
          .runLive("u", "s", LiveRequestQueue())
          .onEach { event -> if (event.functionResponses().isNotEmpty()) throw CallerFailure() }
          .toList()
      }

      // The session stored the answer before the caller threw on it.
      assertEquals(
        listOf("c1" to mapOf("result" to "found")),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun runLive_callerThrowsWhileAFinishedAnswerWaits_failsWithItsOwnErrorAlone() {
    runBlocking {
      // The caller fails on first's answer once lookup has finished, so lookup's answer waits.
      val firstSeen = CompletableDeferred<Unit>()
      val lookupFinished = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "one" },
          nonBlockingTool("lookup") {
            firstSeen.await()
            lookupFinished.complete(Unit)
            "found"
          },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          awaitCancellation()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)
      val runner = InMemoryRunner(agent = agent)

      val error =
        assertFailsWith<CallerFailure> {
          runner
            .runLive("u", "s", LiveRequestQueue())
            .onEach { event ->
              if (event.functionResponses().any { it.id == "first" }) {
                firstSeen.complete(Unit)
                lookupFinished.await()
                throw CallerFailure()
              }
            }
            .toList()
        }

      // No hand-over was tried: an emit to a caller that threw fails with IllegalStateException.
      assertTrue(
        generateSequence<Throwable>(error) { it.cause }
          .flatMap { it.suppressedExceptions }
          .none { it is IllegalStateException }
      )
      // Nothing more reaches the caller, so the session keeps the call's stop, not its answer.
      val stopped = "lookup was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("first" to mapOf("result" to "one"), "lookup" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
    }
  }

  @Test
  fun runLive_dropAfterABackgroundTransferFinished_storesItsAnswerWithoutTheTransfer() {
    runBlocking {
      // The connection drops right after the transfer call finishes, before the turn takes it.
      val release = CompletableDeferred<Unit>()
      val finished = CompletableDeferred<Unit>()
      val route =
        nonBlockingTool("route", transferTo = "child") {
          release.await()
          finished.complete(Unit)
          "routed"
        }
      val conn =
        ScriptedConn("router") {
          emit(modelFunctionCallResponse("route", id = "r1"))
          release.complete(Unit)
          finished.await()
          throw connectionDrop()
        }
      val childModel = RecordingLiveModel(ScriptedConn("child") {})
      val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = listOf(route),
        )
      val runner = InMemoryRunner(agent = agent)
      val events = mutableListOf<Event>()

      assertFailsWith<GenAiApiException> {
        runner.runLive("u", "s", LiveRequestQueue()).onEach { events += it }.toList()
      }

      assertEquals(0, childModel.connectCalls)
      assertNull(events.single { it.functionResponses().isNotEmpty() }.actions.transferToAgent)
      val stored = runner.storedEvents().single { it.functionResponses().isNotEmpty() }
      assertEquals(mapOf("result" to "routed"), stored.functionResponses().single().response)
      assertNull(stored.actions.transferToAgent)
    }
  }

  private class CallerFailure : RuntimeException("the caller failed")

  @Test
  fun runLive_hangUpWhileAStreamRuns_endsWithoutWaitingForIt() = runTest {
    val queue = LiveRequestQueue()
    // The stream sends the caller one message, then runs until stopped.
    val monitor =
      DummyTool(name = "monitor") { _, _ ->
        flow {
          emit(Event(content = Content(Role.MODEL, listOf(Part(text = "tick")))))
          awaitCancellation()
        }
      }
    val conn =
      ScriptedConn("agent") {
        emit(modelFunctionCallResponse("monitor", id = "c1"))
        it.closed.await()
      }
    val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(monitor))

    val unused =
      InMemoryRunner(agent = agent)
        .runLive("u", "s", queue)
        .onEach { event -> if (event.content?.parts?.singleOrNull()?.text == "tick") queue.close() }
        .toList()

    // A stream runs until stopped, so the run's end does not wait for it.
    assertThat(testScheduler.currentTime).isLessThan(1_000L)
  }

  @Test
  fun runLive_secondBackgroundTransferBehindTheFirst_isStoredWithoutItsTransfer() {
    runTest {
      // Both answer together: the first hands over, and the second waits behind it.
      val release = CompletableDeferred<Unit>()
      val tools =
        listOf("route", "reroute").map { name ->
          nonBlockingTool(name, transferTo = "child") {
            release.await()
            name
          }
        }
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("router") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          release.complete(Unit)
          awaitCancellation()
        }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("sunny"), turnComplete = true))
        }
      val childModel = RecordingLiveModel(childConn)
      val child = LlmAgent(name = "child", description = "The transfer target.", model = childModel)
      val agent =
        LlmAgent(
          name = "router",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          tools = tools,
        )
      val runner = InMemoryRunner(agent = agent)

      val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

      // Only the answer that handed over keeps its transfer, so the run transfers once.
      assertEquals(1, childModel.connectCalls)
      val answers = runner.storedEvents().filter { it.functionResponses().isNotEmpty() }
      assertEquals(
        listOf("route" to "child", "reroute" to null),
        answers.map { it.functionResponses().single().id to it.actions.transferToAgent },
      )
    }
  }

  @Test
  fun runLive_cleanCloseWhileALongRunningBackgroundCallDefers_endsOnceItReturns() {
    runTest {
      // The call returns no answer half a second after the close, as a long-running tool may.
      val started = CompletableDeferred<Unit>()
      val lookup =
        object : BaseTool("lookup", "A tool.", isLongRunning = true) {
          override val behavior = Behavior.NON_BLOCKING

          override fun declaration() = FunctionDeclaration(name, description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            started.complete(Unit)
            delay(500.milliseconds)
            return Unit
          }
        }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          started.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)

      val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

      // The run waits for the call and ends when it returns, not after the full ten seconds.
      assertThat(testScheduler.currentTime).isAtLeast(500L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
      // The call deferred its answer, so nothing is stored for it, not even a stop record.
      assertThat(runner.storedEvents().flatMap { it.functionResponses() }).isEmpty()
    }
  }

  @Test
  fun runLive_taskCompletedAnswerInTheCleanCloseWait_endsStepWithoutWaitingForTheOtherCall() {
    runTest {
      // Both run at the close: task_completed answers at 500 ms while lookup never answers.
      val started = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
            started.complete(Unit)
            delay(500.milliseconds)
            "done"
          },
          nonBlockingTool("lookup") { awaitCancellation() },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("step1") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          started.await()
        }
      val nextConn =
        ScriptedConn("step2") {
          emit(LlmResponse(content = modelMessage("next"), turnComplete = true))
        }
      val nextModel = RecordingLiveModel(nextConn)
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(
              LlmAgent(name = "step1", model = RecordingLiveModel(conn), tools = tools),
              LlmAgent(name = "step2", model = nextModel),
            ),
        )
      val runner = InMemoryRunner(agent = sequence)

      val events = runner.runLive("u", "s", LiveRequestQueue()).toList()

      assertEquals(1, nextModel.connectCalls)
      assertEquals(
        listOf(TASK_COMPLETED_TOOL_NAME, "next"),
        events.mapNotNull { e ->
          e.functionResponses().singleOrNull()?.id ?: e.content?.parts?.singleOrNull()?.text
        },
      )
      val stopped = "lookup was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf(
          TASK_COMPLETED_TOOL_NAME to mapOf("result" to "done"),
          "lookup" to mapOf("status" to stopped),
        ),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(600L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_hangUpWhileABackgroundCallPauses_pausesWithoutWaitingForTheOtherCall() {
    runTest(InNodeRun) {
      val queue = LiveRequestQueue()
      val tools =
        listOf(
          nonBlockingTool("pauser") {
            delay(300.milliseconds)
            throw NodeInterruptedException()
          },
          nonBlockingTool("watch") { awaitCancellation() },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          it.closed.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)
      val runner = InMemoryRunner(agent = agent)

      assertFailsWith<NodeInterruptedException> {
        runner
          .runLive("u", "s", queue)
          .onEach { if (it.functionCalls().isNotEmpty()) queue.close() }
          .toList()
      }

      val stopped = "watch was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("watch" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(300L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_cleanCloseWhileABackgroundCallFails_storesItsErrorAnswer() {
    runTest {
      val started = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          started.complete(Unit)
          delay(500.milliseconds)
          throw IllegalStateException("boom")
        }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          started.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)

      val events = runner.runLive("u", "s", LiveRequestQueue()).toList()

      val error = mapOf("error" to "Invoking `lookup()` failed with an internal error.")
      assertEquals(listOf("c1"), events.flatMap { it.functionResponses() }.map { it.id })
      assertEquals(
        listOf("c1" to error),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(500L)
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_customToolFinishTimeout_stopsStillRunningCallAtThatTimeout() {
    runTest {
      val started = CompletableDeferred<Unit>()
      val lookup =
        nonBlockingTool("lookup") {
          started.complete(Unit)
          awaitCancellation()
        }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          started.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)
      val config = RunConfig(live = LiveRunConfig(toolFinishTimeout = 2.seconds))

      val unused = runner.runLive("u", "s", LiveRequestQueue(), runConfig = config).toList()

      val stopped = "lookup was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("c1" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(2_000L)
      assertThat(testScheduler.currentTime).isLessThan(3_000L)
    }
  }

  @Test
  fun runLive_zeroToolFinishTimeout_deliversBufferedAnswerAndStopsRunningCallImmediately() {
    runTest {
      // buffered finishes while the collector pauses on first; slow never answers.
      val firstSeen = CompletableDeferred<Unit>()
      val tools =
        listOf(
          nonBlockingTool("first") { "a" },
          nonBlockingTool("buffered") {
            firstSeen.await()
            "ready"
          },
          nonBlockingTool("slow") { awaitCancellation() },
        )
      val calls = tools.map { Part(functionCall = FunctionCall(it.name, id = it.name)) }
      val conn =
        ScriptedConn("agent") {
          emit(LlmResponse(content = Content(Role.MODEL, calls)))
          firstSeen.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = tools)
      val runner = InMemoryRunner(agent = agent)
      val config = RunConfig(live = LiveRunConfig(toolFinishTimeout = Duration.ZERO))

      val unused =
        runner
          .runLive("u", "s", LiveRequestQueue(), runConfig = config)
          .onEach { event ->
            if ("first" in event.functionResponses().map { it.id }) {
              firstSeen.complete(Unit)
              delay(100)
            }
          }
          .toList()

      val stopped = "slow was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf(
          "first" to mapOf("result" to "a"),
          "buffered" to mapOf("result" to "ready"),
          "slow" to mapOf("status" to stopped),
        ),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isLessThan(1_000L)
    }
  }

  @Test
  fun runLive_hangUpWithCustomToolFinishTimeout_stopsStillRunningCallAtThatTimeout() {
    runTest {
      val queue = LiveRequestQueue()
      val lookup = nonBlockingTool("lookup") { awaitCancellation() }
      val conn =
        ScriptedConn("agent") {
          emit(modelFunctionCallResponse("lookup", id = "c1"))
          it.closed.await()
        }
      val agent = LlmAgent(name = "agent", model = RecordingLiveModel(conn), tools = listOf(lookup))
      val runner = InMemoryRunner(agent = agent)
      val config = RunConfig(live = LiveRunConfig(toolFinishTimeout = 2.seconds))

      val unused =
        runner
          .runLive("u", "s", queue, runConfig = config)
          .onEach { if (it.functionCalls().isNotEmpty()) queue.close() }
          .toList()

      val stopped = "lookup was stopped when its live session ended; its result will not arrive."
      assertEquals(
        listOf("c1" to mapOf("status" to stopped)),
        runner.storedEvents().flatMap { it.functionResponses() }.map { it.id to it.response },
      )
      assertThat(testScheduler.currentTime).isAtLeast(2_000L)
      assertThat(testScheduler.currentTime).isLessThan(3_000L)
    }
  }

  @Test
  fun runLive_taskCompletedWhileATransferIsHeld_transfersOnceTheSpeechPasses() = runTest {
    val queue = LiveRequestQueue()
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        emit(taskCompletedCall("tc1"))
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val taskCompleted = DummyTool(TASK_COMPLETED_TOOL_NAME, onRun = { _, _ -> "done" })

    val (events, connects) =
      runTransferringParent(queue, conn, listOf(slowScreening()), listOf(taskCompleted))

    assertEquals(1 to 1, connects)
    assertEquals(1, events.count { it.actions.transferToAgent != null })
  }

  @Test
  fun runLive_cutOffReplyWhileSpeechIsUnfinished_stillHoldsTheTransferForIt(): Unit = runBlocking {
    // The cut-off reply keeps the unfinished speech, so its block still stops the transfer.
    val queue = LiveRequestQueue()
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelAudio(1), interrupted = true))
        emit(LlmResponse(outputTranscription = Transcription("ok"), partial = true))
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }

    val (events, connects) = runTransferringParent(queue, conn, listOf(slowScreening(true)))

    assertEquals(2 to 0, connects)
    assertEquals(1, events.count { it.inputTranscription?.finished == true })
    assertTrue(events.none { it.actions.transferToAgent != null })
  }

  @Test
  fun runLive_callbackTransferAfterAToolCallDuringSplitSpeech_waitsForTheRestOfTheSpeech(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val conn =
        ScriptedConn("parent") {
          emit(inputTranscription("Well,", finished = false))
          emit(modelFunctionCallResponse("lookup"))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          emit(LlmResponse(inputTranscription = Transcription("Well, hi", finished = true)))
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }

      val (events, connects) =
        runTransferringParent(queue, conn, listOf(slowScreening(true)), listOf(DummyTool("lookup")))

      assertEquals(2 to 0, connects)
      assertTrue(events.none { it.actions.transferToAgent != null })
    }

  @Test
  fun runLive_toolTransferWhileACallbackTransferIsHeld_transfersOnceToTheToolsTarget() = runTest {
    val queue = LiveRequestQueue()
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        emit(modelTransferToAgentResponse("child", id = "t1"))
        it.closed.await()
      }

    val (events, connects) = runTransferringParent(queue, conn, listOf(slowScreening()))

    assertEquals(1 to 1, connects)
    val transfer = events.single { it.actions.transferToAgent != null }
    assertTrue(transfer.content?.parts.orEmpty().any { it.functionResponse != null })
  }

  @Test
  fun runLive_callbackTransferWithoutABeforeModelCallback_handsOverWithoutWaiting() = runTest {
    val queue = LiveRequestQueue()
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        emit(
          LlmResponse(content = modelMessage(" more"), outputTranscription = Transcription(" more"))
        )
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        it.closed.await()
      }

    val (events, connects) = runTransferringParent(queue, conn, beforeModelCallbacks = emptyList())

    assertEquals(1 to 1, connects)
    assertEquals(1, events.count { it.inputTranscription?.finished == true })
    val finished = events.indexOfFirst { it.inputTranscription?.finished == true }
    val transfer = events.indexOfFirst { it.actions.transferToAgent == "child" }
    val more = events.indexOfFirst { it.outputTranscription?.text == " more" }
    assertTrue(finished in 0 until transfer && (more == -1 || transfer < more))
  }

  /**
   * Runs [parentConn] for a parent whose after-model callback transfers to "child" at its first
   * screened output, and returns its events and the parent's and the child's connect counts.
   */
  private suspend fun runTransferringParent(
    queue: LiveRequestQueue,
    parentConn: ScriptedConn,
    beforeModelCallbacks: List<BeforeModelCallback>,
    tools: List<BaseTool> = emptyList(),
    runConfig: RunConfig? = null,
    artifactService: ArtifactService? = null,
    onChildConnect: () -> Unit = {},
  ): Pair<List<Event>, Pair<Int, Int>> {
    val parentModel =
      RecordingLiveModel(parentConn, ScriptedConn("second") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }) {
        onChildConnect()
        queue.close()
      }
    var screenedOutputs = 0
    val parent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        subAgents = listOf(LlmAgent(name = "child", description = "c", model = childModel)),
        tools = tools,
        beforeModelCallbacks = beforeModelCallbacks,
        afterModelCallbacks =
          listOf(
            AfterModelCallback { ctx, response ->
              if (screenedOutputs++ == 0) ctx.actions.transferToAgent = "child"
              response
            }
          ),
      )
    val context =
      liveContextFor(parent, queue, runConfig = runConfig, artifactService = artifactService)
    val events = parent.runLive(context).toList()
    return events to (parentModel.connectCalls to childModel.connectCalls)
  }

  @Test
  fun runLive_callbackTransferDuringUnfinishedSpeech_waitsForTheFinishedSpeechThenTransfers() =
    runTest {
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
          it.closed.await()
        }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
          queue.close()
          it.closed.await()
        }
      val childModel = RecordingLiveModel(childConn)
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(parentConn),
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowScreening()),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { ctx, response ->
                ctx.actions.transferToAgent = "child"
                response
              }
            ),
        )

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      val output = events.indexOfFirst { it.outputTranscription != null }
      val finished = events.indexOfFirst { it.inputTranscription?.finished == true }
      val transfer = events.indexOfFirst { it.actions.transferToAgent == "child" }
      // The reply goes out first; the transfer follows on its own, once the finished speech passed.
      assertTrue(output in 0 until finished && finished < transfer)
      assertEquals(1, events.count { it.actions.transferToAgent != null })
      assertEquals(1, childModel.connectCalls)
      assertTrue(events.any { it.author == "child" })
    }

  @Test
  fun runLive_speechSplitAroundTheReplyStart_isScreenedAsAWhole(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you", finished = false))
        emit(
          LlmResponse(content = modelMessage("Sure"), outputTranscription = Transcription("Sure"))
        )
        emit(inputTranscription(" delete my account", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        emit(
          LlmResponse(
            inputTranscription = Transcription("Can you delete my account", finished = true)
          )
        )
        emit(turnComplete())
        // Reached only when nothing blocked the speech.
        queue.close()
        it.closed.await()
      }
    val parentModel =
      RecordingLiveModel(parentConn, ScriptedConn("restarted") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val agent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        beforeModelCallbacks = listOf(deleteAccountGuardrail()),
        afterModelCallbacks = listOf(AfterModelCallback { _, response -> response }),
      )

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
    assertEquals(2, parentModel.connectCalls)
  }

  @Test
  fun runLive_callbackTransferAfterSplitSpeech_waitsForTheWholePhraseBeforeTransferring(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("Can you", finished = false))
          emit(
            LlmResponse(content = modelMessage("Sure"), outputTranscription = Transcription("Sure"))
          )
          emit(inputTranscription(" delete my account", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          emit(
            LlmResponse(
              inputTranscription = Transcription("Can you delete my account", finished = true)
            )
          )
          emit(turnComplete())
          // Reached only when nothing blocked the speech or handed over.
          queue.close()
          it.closed.await()
        }
      val parentModel =
        RecordingLiveModel(parentConn, ScriptedConn("restarted") { it.closed.await() }) { n ->
          if (n == 2) queue.close()
        }
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = { queue.close() },
        )
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      var transferSet = false
      val parent =
        LlmAgent(
          name = "parent",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(deleteAccountGuardrail()),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { ctx, response ->
                // Hands over at the first screened output, before the rest of the speech arrives.
                if (!transferSet) {
                  transferSet = true
                  ctx.actions.transferToAgent = "child"
                }
                response
              }
            ),
        )

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
      assertEquals(0, childModel.connectCalls)
      assertTrue(events.none { it.actions.transferToAgent != null })
    }

  @Test
  fun runLive_outputAfterUnfinishedSpeech_keepsTheConnectionsOrderAndIsScreenedOnce(): Unit =
    runBlocking {
      // Output screening does not move the speech: it is screened once, when it is finished.
      assertSpeechKeepsTheConnectionsOrder(afterModelCallbacks = emptyList())
      assertSpeechKeepsTheConnectionsOrder(
        afterModelCallbacks = listOf(AfterModelCallback { _, response -> response })
      )
      // A finished reply waits only to see whether a call follows; without one, its order holds.
      assertSpeechKeepsTheConnectionsOrder(
        afterModelCallbacks = emptyList(),
        output = LlmResponse(outputTranscription = Transcription("ok", finished = true)),
      )
    }

  /**
   * Runs unfinished "hi", the model's "ok", then the connection's finished "hi", and asserts that
   * "hi" comes after the output, once, and is screened once.
   */
  private suspend fun assertSpeechKeepsTheConnectionsOrder(
    afterModelCallbacks: List<AfterModelCallback>,
    output: LlmResponse =
      LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")),
  ) {
    val queue = LiveRequestQueue()
    var screens = 0
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(output)
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val agent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(conn),
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              if (request.contents.any { c -> c.parts.any { it.text == "hi" } }) screens++
              CallbackChoice.Continue(request)
            }
          ),
        afterModelCallbacks = afterModelCallbacks,
      )

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    val finished = events.filter { it.inputTranscription?.finished == true }
    assertEquals(listOf("hi"), finished.map { it.inputTranscription?.text })
    val output = events.indexOfFirst { it.outputTranscription != null }
    assertTrue(output in 0 until events.indexOf(finished.single()))
    assertEquals(1, screens)
  }

  @Test
  fun runLive_finishedReplyThenACallAfterUnfinishedSpeech_storesTheSpeechFirstAndScreensItOnce():
    Unit = runBlocking {
    // The call needs the speech stored before the words that led to it; the later copy is skipped.
    val queue = LiveRequestQueue()
    var screens = 0
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(outputTranscription = Transcription("ok", finished = true)))
        emit(modelFunctionCallResponse("lookup"))
        emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val agent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(conn),
        tools = listOf(DummyTool("lookup")),
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              if (request.contents.any { c -> c.parts.any { it.text == "hi" } }) screens++
              CallbackChoice.Continue(request)
            }
          ),
      )

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    val finished = events.filter { it.inputTranscription?.finished == true }
    assertEquals(listOf("hi"), finished.map { it.inputTranscription?.text })
    val reply = events.indexOfFirst { it.outputTranscription?.finished == true }
    val call = events.indexOfFirst { it.functionCalls().isNotEmpty() }
    assertTrue(events.indexOf(finished.single()) in 0 until reply && reply < call)
    assertEquals(1, screens)
  }

  @Test
  fun runLive_finishedReplyThenACallAfterBlockedSpeech_keepsNeitherTheReplyNorTheCall() = runTest {
    val queue = LiveRequestQueue()
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(LlmResponse(outputTranscription = Transcription("ok", finished = true)))
        emit(modelFunctionCallResponse("lookup"))
        it.closed.await()
      }
    val model =
      RecordingLiveModel(conn, ScriptedConn("restarted") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val agent =
      LlmAgent(
        name = "parent",
        model = model,
        tools = listOf(DummyTool("lookup")),
        beforeModelCallbacks = listOf(slowScreening(block = true)),
      )

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertTrue(events.none { it.outputTranscription?.finished == true })
    assertTrue(events.none { it.functionCalls().isNotEmpty() })
  }

  @Test
  fun runLive_callbackTransferThenCutOffReply_waitsForTheFinishedSpeechAndScreensItOnce(): Unit =
    runBlocking {
      // The cut-off reply comes before the connection's finished copy, so the transfer still waits.
      val queue = LiveRequestQueue()
      var screens = 0
      val conn =
        ScriptedConn("parent") {
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          emit(LlmResponse(content = modelAudio(1), interrupted = true))
          emit(LlmResponse(inputTranscription = Transcription("hi", finished = true)))
          emit(turnComplete())
          // Reached only when nothing handed over.
          queue.close()
          it.closed.await()
        }
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = { queue.close() },
        )
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(conn),
          subAgents = listOf(child),
          beforeModelCallbacks =
            listOf(
              BeforeModelCallback { _, request ->
                if (request.contents.any { c -> c.parts.any { it.text == "hi" } }) screens++
                CallbackChoice.Continue(request)
              }
            ),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { ctx, response ->
                ctx.actions.transferToAgent = "child"
                response
              }
            ),
        )

      val events = parent.runLive(liveContextFor(parent, queue)).toList()

      val output = events.indexOfFirst { it.outputTranscription != null }
      val finished = events.indexOfFirst { it.inputTranscription?.finished == true }
      val transfer = events.indexOfFirst { it.actions.transferToAgent == "child" }
      assertTrue(output in 0 until finished && finished < transfer)
      assertEquals(1, screens)
      assertEquals(1, childModel.connectCalls)
    }

  @Test
  fun runLive_toolCallAfterUnfinishedSpeech_storesItOnceBeforeTheCallAndRunsTheTool() =
    runBlocking {
      val queue = LiveRequestQueue()
      var runs = 0
      val lookup =
        DummyTool("lookup") { _, _ ->
          runs++
          mapOf("status" to "ok")
        }
      val answers = mutableListOf<String>()
      val answered = CompletableDeferred<Unit>()
      val conn =
        ScriptedConn("parent") {
          emit(inputTranscription("What is the weather?", finished = false))
          emit(modelFunctionCallResponse("lookup"))
          emit(inputTranscription("What is the weather?", finished = true))
          emit(turnComplete())
          // The answer comes from the background, so the caller hangs up once it is sent.
          answered.await()
          queue.close()
          it.closed.await()
        }
      conn.onSendContent = { content ->
        answers += content.parts.mapNotNull { it.functionResponse?.name }
        if ("lookup" in answers) answered.complete(Unit)
      }
      val agent =
        LlmAgent(name = "parent", model = RecordingLiveModel(conn), tools = listOf(lookup))

      val events = agent.runLive(liveContextFor(agent, queue)).toList()

      val finished = events.filter { it.inputTranscription?.finished == true }
      assertEquals(listOf("What is the weather?"), finished.map { it.inputTranscription?.text })
      val call = events.indexOfFirst { it.functionCalls().isNotEmpty() }
      assertTrue(events.indexOf(finished.single()) < call)
      assertEquals(1 to listOf("lookup"), runs to answers)
    }

  @Test
  fun runLive_toolCallAfterUnfinishedSpeechThatACallbackBlocks_restartsWithoutRunningTheTool() =
    runTest {
      // As ADK Python does, a blocked question runs no tool and sends no answer.
      val queue = LiveRequestQueue()
      var runs = 0
      val lookup =
        DummyTool("lookup") { _, _ ->
          runs++
          mapOf("status" to "ok")
        }
      val answers = mutableListOf<String>()
      val conn =
        ScriptedConn("parent") {
          emit(inputTranscription("hi", finished = false))
          emit(modelFunctionCallResponse("lookup"))
          emit(inputTranscription("hi", finished = true))
          it.closed.await()
        }
      conn.onSendContent = { content ->
        answers += content.parts.mapNotNull { it.functionResponse?.name }
      }
      val model =
        RecordingLiveModel(conn, ScriptedConn("restarted") { it.closed.await() }) { n ->
          if (n == 2) queue.close()
        }
      val agent =
        LlmAgent(
          name = "parent",
          model = model,
          tools = listOf(lookup),
          beforeModelCallbacks = listOf(slowScreening(block = true)),
        )

      val events = agent.runLive(liveContextFor(agent, queue)).toList()

      assertEquals(0 to 2, runs to model.connectCalls)
      assertEquals(emptyList<String>(), answers)
      assertTrue(events.any { e -> e.content?.parts.orEmpty().any { it.text == "no" } })
      assertTrue(events.none { it.functionCalls().isNotEmpty() })
    }

  /**
   * Runs a turn that stores "hi" ahead of a tool call, then gets [between] and a finished "hi".
   *
   * @return the finished user transcriptions and how many times "hi" was screened.
   */
  private suspend fun storedSpeechThen(between: LlmResponse): Pair<List<String?>, Int> {
    val queue = LiveRequestQueue()
    var screens = 0
    val conn =
      ScriptedConn("parent") {
        emit(inputTranscription("hi", finished = false))
        emit(modelFunctionCallResponse("lookup"))
        emit(between)
        emit(inputTranscription("hi", finished = true))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val countScreens = BeforeModelCallback { _, request ->
      if (request.contents.any { c -> c.parts.any { it.text == "hi" } }) screens++
      CallbackChoice.Continue(request)
    }
    val agent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(conn),
        tools = listOf(DummyTool("lookup")),
        beforeModelCallbacks = listOf(countScreens),
      )

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    val finished = events.filter { it.inputTranscription?.finished == true }
    return finished.map { it.inputTranscription?.text } to screens
  }

  @Test
  fun runLive_cutOffReplyBetweenStoredSpeechAndItsFinishedCopy_storesTheSpeechOnce() = runBlocking {
    // The connection sends a cut-off reply's content before its finished copy of the speech.
    val cutOffReply =
      LlmResponse(
        content =
          Content(
            Role.MODEL,
            listOf(Part(inlineData = Blob(mimeType = "audio/pcm", data = ByteArray(8)))),
          ),
        interrupted = true,
      )

    assertEquals(listOf("hi") to 1, storedSpeechThen(cutOffReply))
  }

  @Test
  fun runLive_cutOffGroundingBetweenStoredSpeechAndItsFinishedCopy_storesTheSpeechOnce() =
    runBlocking {
      // A frame with only grounding and the interruption also comes before the finished copy.
      val cutOff =
        LlmResponse(
          groundingMetadata = GroundingMetadata(webSearchQueries = listOf("q")),
          interrupted = true,
        )

      assertEquals(listOf("hi") to 1, storedSpeechThen(cutOff))
    }

  @Test
  fun runLive_bareInterruptionAfterStoredSpeech_takesALaterRepeatAsNewSpeech() = runBlocking {
    assertEquals(listOf("hi", "hi") to 2, storedSpeechThen(LlmResponse(interrupted = true)))
  }

  @Test
  fun runLive_turnCompleteAfterStoredSpeech_takesALaterRepeatAsNewSpeech() = runBlocking {
    assertEquals(listOf("hi", "hi") to 2, storedSpeechThen(turnComplete()))
  }

  @Test
  fun runLive_turnCompleteWithContentAfterStoredSpeech_takesALaterRepeatAsNewSpeech() =
    runBlocking {
      val reply = LlmResponse(content = modelMessage("ok"), turnComplete = true)

      assertEquals(listOf("hi", "hi") to 2, storedSpeechThen(reply))
    }

  @Test
  fun runLive_dropDuringACustomToolTransferAfterUnfinishedSpeech_stillStoresTheSpeechOnce() =
    runTest {
      val queue = LiveRequestQueue()
      val handOff =
        DummyTool("hand_off") { toolContext, _ ->
          toolContext.actions.transferToAgent = "child"
          mapOf("status" to "ok")
        }
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("Can you hand me over?", finished = false))
          emit(modelFunctionCallResponse("hand_off"))
          it.closed.await()
        }
      parentConn.onSendContent = { content ->
        if (content.parts.any { it.text == "x" }) {
          throw connectionDrop()
        }
      }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
          queue.close()
          it.closed.await()
        }
      val childModel = RecordingLiveModel(childConn)
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(parentConn),
          tools = listOf(handOff),
          subAgents = listOf(child),
        )

      val events = mutableListOf<Event>()
      parent.runLive(liveContextFor(parent, queue)).collect { event ->
        events += event
        // The sender's next write drops the connection while this caller still handles the event.
        if (event.actions.transferToAgent != null) {
          queue.sendContent(userMessage("x"))
          delay(100)
        }
      }

      val finished = events.filter { it.inputTranscription?.finished == true }
      assertEquals(listOf("Can you hand me over?"), finished.map { it.inputTranscription?.text })
      assertTrue(events.indexOf(finished.single()) < events.indexOfFirst { it.author == "child" })
      assertEquals(1, childModel.connectCalls)
    }

  @Test
  fun runLive_dropDuringATransferWithoutAToolCall_stillStoresTheUnfinishedSpeechOnce() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you hand me over?", finished = false))
        emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
        // The transfer waits for the finished speech, which the connection sends here.
        emit(
          LlmResponse(inputTranscription = Transcription("Can you hand me over?", finished = true))
        )
        it.closed.await()
      }
    parentConn.onSendContent = { content ->
      if (content.parts.any { it.text == "x" }) {
        throw connectionDrop()
      }
    }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val childModel = RecordingLiveModel(childConn)
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(parentConn),
        subAgents = listOf(child),
        afterModelCallbacks =
          listOf(
            AfterModelCallback { ctx, response ->
              ctx.actions.transferToAgent = "child"
              response
            }
          ),
      )

    val events = mutableListOf<Event>()
    parent.runLive(liveContextFor(parent, queue)).collect { event ->
      events += event
      // The sender's next write drops the connection while this caller still handles the event.
      if (event.actions.transferToAgent != null) {
        queue.sendContent(userMessage("x"))
        delay(100)
      }
    }

    val finished = events.filter { it.inputTranscription?.finished == true }
    assertEquals(listOf("Can you hand me over?"), finished.map { it.inputTranscription?.text })
    assertTrue(events.indexOf(finished.single()) < events.indexOfFirst { it.author == "child" })
    assertEquals(1, childModel.connectCalls)
  }

  @Test
  fun runLive_transferAfterFinishedSpeech_addsNoSecondTranscription() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Can you transfer me?", finished = false))
        emit(
          LlmResponse(inputTranscription = Transcription("Can you transfer me?", finished = true))
        )
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, events.count { it.inputTranscription?.finished == true })
    assertEquals(1, childModel.connectCalls)
  }

  @Test
  fun runLive_transferAfterAnEarlierTurnsUnfinishedSpeech_keepsOnlyThisTurnsSpeech() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(inputTranscription("Hello.", finished = false))
        emit(turnComplete())
        emit(inputTranscription("Can you transfer me?", finished = false))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    val events = parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(
      listOf("Can you transfer me?"),
      events.filter { it.inputTranscription?.finished == true }.map { it.inputTranscription?.text },
    )
  }

  /** A `transfer_to_agent` call in the same response as the caller's finished speech. */
  private fun transferWithHeardInput(): LlmResponse =
    modelTransferToAgentResponse("child", id = "t1")
      .copy(inputTranscription = Transcription(text = "hi", finished = true))

  /** Blocks the user's speech only once a single screening sees the whole phrase. */
  private fun deleteAccountGuardrail() = BeforeModelCallback { _, request ->
    val text = request.contents.flatMap { it.parts }.mapNotNull { it.text }.joinToString("")
    if ("Can you delete my account" in text) {
      CallbackChoice.Break(LlmResponse(content = modelMessage("no")))
    } else {
      CallbackChoice.Continue(request)
    }
  }

  /** Screens the heard "hi" for 100 ms of virtual time, so the sender runs first; may block it. */
  private fun slowScreening(block: Boolean = false) = BeforeModelCallback { _, request ->
    if (request.contents.any { c -> c.parts.any { it.text == "hi" } }) {
      delay(100)
      if (block) {
        return@BeforeModelCallback CallbackChoice.Break(LlmResponse(content = modelMessage("no")))
      }
    }
    CallbackChoice.Continue(request)
  }

  @Test
  fun runLive_transferAndABlockedInputInOneResponse_stillTransfers() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(transferWithHeardInput())
        it.closed.await()
      }
    val restarted = ScriptedConn("restarted") { it.closed.await() }
    val parentModel = RecordingLiveModel(parentConn, restarted) { n -> if (n == 2) queue.close() }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = parentModel,
        subAgents = listOf(child),
        beforeModelCallbacks = listOf(slowScreening(block = true)),
      )

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1 to 1, childModel.connectCalls to parentModel.connectCalls)
  }

  @Test
  fun runLive_dropBeforeTheTransferIsRecorded_stillTransfers() = runTest {
    // The answer's write drops the connection while the same response's input is still screened.
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(transferWithHeardInput())
        it.closed.await()
      }
    parentConn.onSendContent = { content ->
      if (content.parts.any { it.functionResponse != null }) {
        throw connectionDrop()
      }
    }
    val childModel =
      RecordingLiveModel(ScriptedConn("child") { it.closed.await() }, onConnect = { queue.close() })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(
        name = "parent",
        model = RecordingLiveModel(parentConn),
        subAgents = listOf(child),
        beforeModelCallbacks = listOf(slowScreening()),
      )

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
  }

  @Test
  fun runLive_dropBeforeTheTransferIsRecordedWithAHandle_handsOverInsteadOfReconnecting() =
    runTest {
      val queue = LiveRequestQueue()
      val first =
        ScriptedConn("c0") {
          emit(handleUpdate("h-1"))
          emit(transferWithHeardInput())
          it.closed.await()
        }
      first.onSendContent = { content ->
        if (content.parts.any { it.functionResponse != null }) {
          throw connectionDrop()
        }
      }
      val second =
        ScriptedConn("c1") {
          emit(LlmResponse(content = modelMessage("c1 speaks"), turnComplete = true))
          it.closed.await()
        }
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = { queue.close() },
        )
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parentModel = RecordingLiveModel(first, second)
      val parent =
        LlmAgent(
          name = "parent",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowScreening()),
        )

      parent.runLive(liveContextFor(parent, queue)).toList()

      assertEquals(1 to 1, parentModel.connectCalls to childModel.connectCalls)
    }

  @Test
  fun runLive_streamingCallInATransferResponseWithHeardInput_neverStarts() {
    runBlocking {
      val queue = LiveRequestQueue()
      var started = false
      val monitor =
        DummyTool(name = "monitor") { _, _ ->
          flow<String> {
            started = true
            awaitCancellation()
          }
        }
      // The heard input's slow screening suspends between queuing the answers and the handover.
      val transfer = transferWithHeardInput()
      val content = checkNotNull(transfer.content)
      val monitorCall = Part(functionCall = FunctionCall("monitor", id = "c1"))
      val withMonitor =
        transfer.copy(content = content.copy(parts = listOf(monitorCall) + content.parts))
      val parentConn =
        ScriptedConn("parent") {
          emit(withMonitor)
          it.closed.await()
        }
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = { queue.close() },
        )
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(parentConn),
          subAgents = listOf(child),
          tools = listOf(monitor),
          beforeModelCallbacks = listOf(slowScreening()),
        )

      parent.runLive(liveContextFor(parent, queue)).toList()

      assertEquals(1, childModel.connectCalls)
      assertFalse(started, "a stream answered alongside a transfer should never start")
    }
  }

  @Test
  fun runLive_dropBeforeTheTransferIsRecorded_recordsTheStoppedStreamBeforeTheChildConnects() {
    runBlocking {
      val order = mutableListOf<String>()
      val inner = InMemorySessionService()
      val sessionService =
        object : SessionService by inner {
          override suspend fun appendEvent(session: Session, event: Event): Event {
            val stopped = stoppedAnswer("monitor")
            if (event.functionResponses().any { it.id == "c1" && it.response == stopped }) {
              order += "stopped c1"
            }
            return inner.appendEvent(session, event)
          }
        }
      val queue = LiveRequestQueue()
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = {
            order += "child connects"
            queue.close()
          },
        )
      val started = CompletableDeferred<Unit>()
      val monitor =
        DummyTool(name = "monitor") { _, _ ->
          flow<String> {
            started.complete(Unit)
            awaitCancellation()
          }
        }
      val parentConn =
        ScriptedConn("parent") {
          emit(modelFunctionCallResponse("monitor", id = "c1"))
          started.await()
          emit(transferWithHeardInput())
          it.closed.await()
        }
      // The transfer answer's write drops the connection while the heard input is still screened.
      parentConn.onSendContent = { content ->
        if (content.parts.any { it.functionResponse?.id == "t1" }) throw connectionDrop()
      }
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = RecordingLiveModel(parentConn),
          subAgents = listOf(child),
          tools = listOf(monitor),
          beforeModelCallbacks = listOf(slowScreening()),
        )
      val runner = InMemoryRunner(agent = parent, sessionService = sessionService)

      val unused = runner.runLive("u", "s", queue, RunConfig()).toList()

      assertEquals(listOf("stopped c1", "child connects"), order)
    }
  }

  @Test
  fun runLive_blockedReplyCutOffByADrop_isStillEmittedOnce() = runTest {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("blocked"))
    val refusal = modelMessage("not allowed")
    val callbackRan = CompletableDeferred<Unit>()
    // The drop lands before the refusal is delivered, so only the re-emit delivers it.
    val first =
      ScriptedConn("c0") {
        callbackRan.await()
        throw connectionDrop()
      }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent =
      LlmAgent(
        name = "live_agent",
        model = model,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              if (request.contents.single().parts.single().text == "blocked") {
                callbackRan.complete(Unit)
                CallbackChoice.Break(LlmResponse(content = refusal))
              } else {
                CallbackChoice.Continue(request)
              }
            }
          ),
      )
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig =
          RunConfig(
            live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1"))
          ),
      )

    val events = agent.runLive(context).toList()

    assertEquals(1, events.count { it.content == refusal })
  }

  @Test
  fun runLive_blockedReplyWhenTheCallerHangsUp_isEmittedExactlyOnce() = runBlocking {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("blocked"))
    val refusal = modelMessage("not allowed")
    val callbackRan = CompletableDeferred<Unit>()
    // A hang-up waits for the in-flight reply to be handled, so it arrives once.
    val connection =
      ScriptedConn("c0") {
        callbackRan.await()
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(connection)
    val agent =
      LlmAgent(
        name = "live_agent",
        model = model,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              if (request.contents.single().parts.single().text == "blocked") {
                callbackRan.complete(Unit)
                CallbackChoice.Break(LlmResponse(content = refusal))
              } else {
                CallbackChoice.Continue(request)
              }
            }
          ),
      )

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(1, events.count { it.content == refusal })
  }

  /**
   * Opens connect `n` when [opens] holds for it, playing [script] for `n`, and otherwise refuses it
   * as a dropped socket fails an open. Records the handle each connect resumes.
   */
  private class RefusingLiveModel(
    private val opens: (Int) -> Boolean,
    private val onConnect: () -> Unit = {},
    private val script: suspend FlowCollector<LlmResponse>.(Int) -> Unit,
  ) : Model {
    override val name = "refusing-live-model"
    val resumedHandles = mutableListOf<String?>()
    val connects: Int
      get() = resumedHandles.size

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {}

    override suspend fun connect(request: LlmRequest): LiveConnection {
      onConnect()
      resumedHandles += request.liveConnectConfig.sessionResumption?.handle
      val number = connects
      if (!opens(number)) {
        throw IllegalStateException("The live session failed to open.", connectionDrop())
      }
      return ScriptedConn("c$number") { script(number) }
    }
  }

  @Test
  fun runLive_reconnectThatOpens_restartsTheAttemptCount() = runTest {
    // Connects 1, 2 and 5 open and drop, and only the first completes a turn; the rest are refused.
    val model =
      RefusingLiveModel(opens = { it in setOf(1, 2, 5) }) { connect ->
        if (connect == 1) emit(handleUpdate("h-1").copy(turnComplete = true))
        throw connectionDrop()
      }
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<IllegalStateException> { agent.runLive(liveContextFor(agent)).toList() }

    // Connect 5 opened, so the five refusals after it still fit: the fifth ends the run.
    assertEquals("The live session failed to open.", failure.message)
    assertEquals(10, model.connects)
  }

  @Test
  fun runLive_callersHandleWithEveryConnectRefused_spendsAnAttemptOnTheFirstConnect() = runTest {
    val model = RefusingLiveModel(opens = { false }) {}
    val agent = LlmAgent(name = "live_agent", model = model)
    val runConfig =
      RunConfig(
        live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-caller"))
      )

    val failure =
      assertFailsWith<IllegalStateException> {
        agent.runLive(liveContextFor(agent, runConfig = runConfig)).toList()
      }

    // The first connect resumes the caller's handle, so it is the first of the five attempts.
    assertEquals("The live session failed to open.", failure.message)
    assertEquals(List(5) { "h-caller" }, model.resumedHandles)
  }

  @Test
  fun runLive_serverThatKeepsClosingCleanly_failsAtTheIdleLimit() = runTest {
    // Each connection opens, offers a handle and closes with no turn, so each reconnect is idle.
    val model = RefusingLiveModel(opens = { true }) { connect -> emit(handleUpdate("h-$connect")) }
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<IllegalStateException> { agent.runLive(liveContextFor(agent)).toList() }

    assertEquals("live session reconnected 5 times without completing a turn", failure.message)
    // The first connection plus five idle reconnects, each resuming the handle before it.
    assertEquals(listOf(null, "h-1", "h-2", "h-3", "h-4", "h-5"), model.resumedHandles)
  }

  @Test
  fun runLive_idleReconnectsBetweenRefusals_waitFollowsTheLargerCount() = runTest {
    // Connects 1, 2, 4, 7, 8 and 10 open and drop with no turn; the rest are refused.
    val waits = maxReconnectWaits(opens = setOf(1, 2, 4, 7, 8, 10))

    // Max jitter hits each ceiling: the larger of the idle and attempt counts sets it.
    assertEquals(listOf(250L, 500L, 500L, 1000L, 1000L, 1000L, 2000L, 4000L, 4000L), waits)
  }

  @Test
  fun runLive_refusalsBetweenIdleReconnects_keepTheIdleWaitCeiling() = runTest {
    // Connects 1, 2, 7, 12, 17 and 22 open and drop with no turn; the rest are refused.
    val waits = maxReconnectWaits(opens = setOf(1, 2, 7, 12, 17, 22))

    // Connect 22 is the fifth idle reconnect. Each refusal waits at least as long as the idle
    // reconnect before it, rather than falling back to its own attempt count.
    assertEquals(
      listOf(250L, 500L, 500L, 1000L, 2000L, 4000L, 1000L, 1000L, 1000L, 2000L, 4000L) +
        listOf(2000L, 2000L, 2000L, 2000L, 4000L, 4000L, 4000L, 4000L, 4000L, 4000L),
      waits,
    )
  }

  /**
   * Runs a live turn whose connect `n` opens and drops with no turn when `n` is in [opens] and is
   * refused otherwise, drawing the longest wait each time, until the fifth idle reconnect's drop
   * ends it. Returns the waits between connects.
   */
  private suspend fun TestScope.maxReconnectWaits(opens: Set<Int>): List<Long> {
    val connectTimes = mutableListOf<Long>()
    val model =
      RefusingLiveModel(
        opens = { it in opens },
        onConnect = { connectTimes += testScheduler.currentTime },
      ) { connect ->
        if (connect == 1) emit(handleUpdate("h-1"))
        throw connectionDrop()
      }
    val agent = LlmAgent(name = "live_agent", model = model)
    val maxDraw =
      object : Random() {
        override fun nextBits(bitCount: Int) = 0

        override fun nextLong(from: Long, until: Long) = until - 1
      }

    val failure =
      assertFailsWith<GenAiApiException> {
        LlmAgentTurn(
            agent,
            liveContextFor(agent),
            emptyList(),
            emptyList(),
            reconnectRandom = maxDraw,
          )
          .executeLive()
          .toList()
      }

    assertEquals(1006, failure.code)
    return connectTimes.zipWithNext { before, after -> after - before }
  }

  @Test
  fun liveReconnectDelay_eachAttempt_staysWithinADoublingCeiling() {
    // A max draw hits the ceiling, so this checks that the ceiling doubles on each attempt.
    val maxDraw =
      object : Random() {
        override fun nextBits(bitCount: Int) = 0

        override fun nextLong(from: Long, until: Long) = until - 1
      }
    // attempt is 1-based: the first reconnect's ceiling is the 250 ms base, not twice it.
    assertEquals(
      listOf(250L, 500L, 1000L, 2000L, 4000L),
      (1..5).map { liveReconnectDelay(it, maxDraw).inWholeMilliseconds },
    )
    // Full jitter: every draw stays within the ceiling across the reconnect budget.
    val random = Random(20260824)
    repeat(200) {
      for (attempt in 1..5) {
        val delay = liveReconnectDelay(attempt, random)
        val ceiling = (250L shl (attempt - 1)).milliseconds
        assertTrue(delay in 0.milliseconds..ceiling, "attempt $attempt drew $delay, above $ceiling")
      }
    }
  }

  @Test
  fun liveReconnectDelay_fixedDraw_returnsTheDraw() {
    // The draw is used, not ignored: a zero draw gives no wait, a fixed draw gives exactly it.
    val zeroDraw =
      object : Random() {
        override fun nextBits(bitCount: Int) = 0

        override fun nextLong(from: Long, until: Long) = from
      }
    assertEquals(0L, liveReconnectDelay(3, zeroDraw).inWholeMilliseconds)
    val fixedDraw =
      object : Random() {
        override fun nextBits(bitCount: Int) = 0

        override fun nextLong(from: Long, until: Long) = 123L
      }
    assertEquals(123L, liveReconnectDelay(3, fixedDraw).inWholeMilliseconds)
  }

  @Test
  fun liveReconnectDelay_lastAttemptInTheBudget_capsAtFourSeconds() {
    // Five reconnects is the whole budget, so the ceiling never exceeds 4 s.
    val maxDraw =
      object : Random() {
        override fun nextBits(bitCount: Int) = 0

        override fun nextLong(from: Long, until: Long) = until - 1
      }
    assertEquals(4000L, liveReconnectDelay(5, maxDraw).inWholeMilliseconds)
  }

  @Test
  fun unwrapLiveSocketLost_marker_returnsTheCauseWithTheMarkersSuppressedExceptions() {
    val lost = IllegalStateException("socket lost")
    val suppressed = IllegalStateException("suppressed while the socket was lost")
    val marker = LiveSocketLost(lost).apply { addSuppressed(suppressed) }

    val failure = marker.unwrapLiveSocketLost()

    assertSame(lost, failure)
    assertEquals(listOf<Throwable>(suppressed), failure.suppressedExceptions)
  }

  @Test
  fun unwrapLiveSocketLost_otherFailure_returnsItUnchanged() {
    val failure = IllegalStateException("not a lost socket", IllegalStateException("cause"))

    assertSame(failure, failure.unwrapLiveSocketLost())
  }

  @Test
  fun isRecoverableDrop_lostSocketOrTransportDrop_isRecoverableWhetherOpenOrOpening() {
    for (opening in listOf(false, true)) {
      val lost = LiveSocketLost(IllegalStateException("lost"))
      assertTrue(lost.isRecoverableDrop(opening), "lost socket, opening = $opening")
      assertTrue(connectionDrop().isRecoverableDrop(opening), "transport drop, opening = $opening")
    }
  }

  @Test
  fun isRecoverableDrop_wrappedTransportDrop_isRecoverableOnlyWhileOpening() {
    // A failed open wraps its cause; a live connection's wrapped drop is not a drop.
    val wrapped = IllegalStateException("The live session failed to open.", connectionDrop())

    assertTrue(wrapped.isRecoverableDrop(opening = true))
    assertFalse(wrapped.isRecoverableDrop(opening = false))
  }

  @Test
  fun isRecoverableDrop_cancellationRefusalOrOtherFailure_isNeverRecoverable() {
    val refusal = GenAiApiException(1008, "ConnectionClosed", "policy violation")
    val failures =
      listOf(
        CancellationException("open cancelled", connectionDrop()),
        refusal,
        IllegalStateException("The live session failed to open.", refusal),
        IllegalStateException("not a drop"),
      )
    for (failure in failures) {
      for (opening in listOf(false, true)) {
        assertFalse(failure.isRecoverableDrop(opening), "$failure, opening = $opening")
      }
    }
  }

  @Test
  fun runLive_withSaveLiveBlob_interruption_keepsRecordingTheCaller() = runBlocking {
    val artifacts = InMemoryArtifactService()
    val connection =
      RecordingLiveConnection(
        listOf(
          LlmResponse(content = modelAudio(1)),
          LlmResponse(content = modelAudio(2), interrupted = true),
          turnComplete(),
        )
      )
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    queue.close()
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val userRecordings = events.filter {
      it.author == Role.USER && it.content?.parts?.firstOrNull()?.fileData != null
    }
    assertEquals(1, userRecordings.size)
    assertEquals(
      listOf<Byte>(9),
      artifacts.storedBytes(userRecordings.single(), context.session.key)?.toList(),
    )
    // The caller's recording is emitted at turnComplete, after the earlier interrupted event.
    val interruptedAt = events.indexOfFirst { it.interrupted }
    assertTrue(interruptedAt in 0 until events.indexOf(userRecordings.single()))
  }

  @Test
  fun runLive_withSaveLiveBlob_interruption_emitsTheModelRecordingAfterTheInterruption() =
    runBlocking {
      val artifacts = InMemoryArtifactService()
      val connection =
        RecordingLiveConnection(
          listOf(
            LlmResponse(content = modelAudio(1)),
            LlmResponse(interrupted = true),
            turnComplete(),
          )
        )
      val agent = liveAgent(connection)
      val context =
        liveContextFor(
          agent,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = artifacts,
        )

      val events = agent.runLive(context).toList()

      val recordingAt = events.indexOfFirst { it.content?.parts?.firstOrNull()?.fileData != null }
      val interruptedAt = events.indexOfFirst { it.interrupted }
      // The interruption goes out first, so the caller can stop playback before the save.
      assertTrue(
        interruptedAt in 0 until recordingAt,
        "interrupted $interruptedAt, recording $recordingAt",
      )
    }

  @Test
  fun runLive_withSaveLiveBlob_transfer_savesEachAgentsAudioUnderItsOwnName() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val parentConn =
      ScriptedConn("parent") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelAudio(3)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val context =
      liveContextFor(
        parent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = parent.runLive(context).toList()

    val recordings = events.filter { it.content?.parts?.firstOrNull()?.fileData != null }
    val parentRecording = recordings.single { it.author == "parent" }
    assertEquals(
      listOf<Byte>(1, 2),
      artifacts.storedBytes(parentRecording, context.session.key)?.toList(),
    )
    val childRecording = recordings.single { it.author == "child" }
    assertEquals(
      listOf<Byte>(3),
      artifacts.storedBytes(childRecording, context.session.key)?.toList(),
    )
    // The handover saves the parent's audio and the caller's, so both land before the child speaks.
    val childStartsAt = events.indexOfFirst { it.author == "child" && it !in recordings }
    val callerRecording = recordings.single { it.author == Role.USER }
    assertTrue(events.indexOf(parentRecording) in 0 until childStartsAt)
    assertTrue(events.indexOf(callerRecording) in 0 until childStartsAt)
  }

  @Test
  fun runLive_withSaveLiveBlob_transferAfterUnfinishedSpeech_ordersSpeechThenRecordingsThenChild() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
      )
      val parentConn =
        ScriptedConn("parent") {
          emit(inputTranscription("Can you transfer me?", finished = false))
          emit(LlmResponse(content = modelAudio(1, 2)))
          emit(modelTransferToAgentResponse("child"))
          it.closed.await()
        }
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("child here")))
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
      val parent =
        LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
      val context =
        liveContextFor(
          parent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = artifacts,
        )

      val events = parent.runLive(context).toList()

      val speechAt = events.indexOfFirst { it.inputTranscription?.finished == true }
      val recordingsAt =
        events.indices.filter { i ->
          events[i].content?.parts?.firstOrNull()?.fileData != null && events[i].author != "child"
        }
      val childAt = events.indexOfFirst { it.author == "child" }
      // The caller's words come first, then this agent's recordings, then the next agent.
      assertEquals(2, recordingsAt.size)
      assertTrue(speechAt >= 0)
      assertTrue(recordingsAt.all { it in (speechAt + 1) until childAt })
    }

  /**
   * An artifact store whose saves take [delaysMillis] in call order (the last repeats), like a
   * remote one.
   */
  private fun slowArtifactService(
    inner: InMemoryArtifactService = InMemoryArtifactService(),
    delaysMillis: List<Long> = listOf(1_500),
  ) = SaveHookArtifactService(inner) { delay(delaysMillis[minOf(it, delaysMillis.lastIndex)]) }

  @Test
  fun runLive_withSaveLiveBlob_slowSave_emitsTheInterruptionWithoutWaitingForIt() = runTest {
    var interruptSentAt = -1L
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        interruptSentAt = testScheduler.currentTime
        emit(LlmResponse(interrupted = true))
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        LiveRequestQueue(),
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = slowArtifactService(),
      )
    var interruptedAt = -1L
    var recordedAt = -1L
    backgroundScope.launch {
      agent.runLive(context).collect { event ->
        if (event.interrupted) interruptedAt = testScheduler.currentTime
        if (event.content?.parts?.firstOrNull()?.fileData != null) {
          recordedAt = testScheduler.currentTime
        }
      }
    }

    testScheduler.advanceTimeBy(5_000)

    // The caller stops playback on the interruption, so it must not wait for the upload.
    assertEquals(interruptSentAt, interruptedAt)
    assertEquals(interruptSentAt + 1_500, recordedAt)
  }

  @Test
  fun runLive_withSaveLiveBlob_blockedOutput_savesTheBlockedTurnsAudioOnItsOwn() = runBlocking {
    val artifacts = InMemoryArtifactService()
    val model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(
            LlmResponse(content = modelAudio(1, 2)),
            LlmResponse(outputTranscription = Transcription(text = "secret")),
          )
        ),
        RecordingLiveConnection(listOf(LlmResponse(content = modelAudio(3)), turnComplete())),
      )
    val agent =
      LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))
    val context =
      liveContextFor(
        agent,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val recorded =
      events
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // The block ends the turn, so the audio heard before it is not folded into the next turn.
    assertEquals(listOf(listOf<Byte>(1, 2), listOf<Byte>(3)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_blockedTurn_savesTheUsersBlockedAudioAsItsOwnRecording() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    // The user speaks [9] before the block.
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val sent9 = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        // Nothing until [9] is cached; then a transcription the after-model callback blocks.
        sent9.await()
        emit(LlmResponse(outputTranscription = Transcription(text = "secret")))
        it.closed.await()
      }
    first.onSendRealtime = { sent9.complete(Unit) }
    val sent10 = CompletableDeferred<Unit>()
    val second =
      ScriptedConn("c1") {
        // The restarted session hears [10], then the turn completes.
        queue.sendRealtime(
          RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(10)))
        )
        sent10.await()
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendRealtime = { sent10.complete(Unit) }
    val agent =
      LlmAgent(
        name = "a",
        model = RecordingLiveModel(first, second),
        afterModelCallbacks = listOf(blockSecret()),
      )
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val userRecordings =
      events
        .filter { it.author == Role.USER && it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // The blocked sentence is its own recording, not joined with the next turn's input.
    assertEquals(listOf(listOf<Byte>(9), listOf<Byte>(10)), userRecordings)
  }

  @Test
  fun runLive_withSaveLiveBlob_blockedInput_savesTheUsersBlockedAudioAsItsOwnRecording() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val sent9 = CompletableDeferred<Unit>()
    val refusal = modelMessage("not allowed")
    val first =
      ScriptedConn("c0") {
        // Nothing until [9] is cached; then a finished input transcription the callback blocks.
        sent9.await()
        emit(inputTranscription("forbidden", finished = true))
        it.closed.await()
      }
    first.onSendRealtime = { sent9.complete(Unit) }
    val sent10 = CompletableDeferred<Unit>()
    val second =
      ScriptedConn("c1") {
        queue.sendRealtime(
          RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(10)))
        )
        sent10.await()
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendRealtime = { sent10.complete(Unit) }
    val agent =
      LlmAgent(
        name = "a",
        model = RecordingLiveModel(first, second),
        beforeModelCallbacks = listOf(blockText("forbidden", refusal)),
      )
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val userRecordings =
      events
        .filter { it.author == Role.USER && it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // A blocked spoken sentence is its own recording, not joined with the next turn's input.
    assertEquals(listOf(listOf<Byte>(9), listOf<Byte>(10)), userRecordings)
  }

  @Test
  fun runLive_withSaveLiveBlob_blockedOutput_savesBeforeTheBlockedTurnEnd() = runBlocking {
    val artifacts = InMemoryArtifactService()
    val model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(
            LlmResponse(content = modelAudio(1, 2)),
            LlmResponse(outputTranscription = Transcription(text = "secret")),
          )
        )
      )
    val agent =
      LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))
    val context =
      liveContextFor(
        agent,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    // A caller that stops reading at the turn's end.
    val events =
      agent
        .runLive(context)
        .transformWhile {
          emit(it)
          !it.turnComplete
        }
        .toList()

    val recorded =
      events
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // The blocked turn's end follows its recording, so that caller still has it.
    assertEquals(listOf(listOf<Byte>(1, 2)), recorded)
    assertTrue(events.last().turnComplete)
    assertEquals("x", events.last().content?.parts?.singleOrNull()?.text)
  }

  @Test
  fun runLive_withSaveLiveBlob_blockedInput_savesBeforeTheBlockedTurnEnd() = runBlocking {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val sent9 = CompletableDeferred<Unit>()
    val connection =
      ScriptedConn("c0") {
        // Nothing until [9] is cached; then a finished input transcription the callback blocks.
        sent9.await()
        emit(inputTranscription("forbidden", finished = true))
        it.closed.await()
      }
    connection.onSendRealtime = { sent9.complete(Unit) }
    val agent =
      LlmAgent(
        name = "a",
        model = RecordingLiveModel(connection),
        beforeModelCallbacks = listOf(blockText("forbidden", modelMessage("not allowed"))),
      )
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    // A caller that stops reading at the turn's end.
    val events =
      agent
        .runLive(context)
        .transformWhile {
          emit(it)
          !it.turnComplete
        }
        .toList()

    val recorded =
      events
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // The user's blocked sentence is saved before the blocked turn's end.
    assertEquals(listOf(listOf<Byte>(9)), recorded)
    assertTrue(events.last().turnComplete)
    assertEquals("not allowed", events.last().content?.parts?.singleOrNull()?.text)
  }

  @Test
  fun runLive_withSaveLiveBlob_typedTurnDuringABlockedTurnsSave_goesToTheRestartedSession() =
    runTest {
      // runTest: virtual time covers the slow save the caller types during.
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      val firstTexts = mutableListOf<String>()
      val first =
        ScriptedConn("c0") {
          emit(LlmResponse(content = modelAudio(1, 2)))
          emit(LlmResponse(outputTranscription = Transcription(text = "secret")))
          it.closed.await()
        }
      first.onSendContent = { content -> firstTexts += content.parts.mapNotNull { it.text } }
      val secondGotHi = CompletableDeferred<Unit>()
      val second =
        ScriptedConn("c1") {
          withTimeoutOrNull(5_000) { secondGotHi.await() }
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      second.onSendContent = { content ->
        if (content.parts.any { it.text == "hi" }) secondGotHi.complete(Unit)
      }
      val agent =
        LlmAgent(
          name = "a",
          model = RecordingLiveModel(first, second),
          afterModelCallbacks = listOf(blockSecret()),
        )
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          // The caller types while the blocked turn's end waits for this save.
          artifactService =
            SaveHookArtifactService(artifacts) {
              if (it == 0) queue.sendContent(userMessage("hi"))
              delay(1_500)
            },
        )

      val events = agent.runLive(context).toList()

      val order = events.mapNotNull { event ->
        event.content?.parts?.firstOrNull()?.fileData?.let {
          artifacts.storedBytes(event, context.session.key)?.toList().toString()
        } ?: "turn end".takeIf { event.turnComplete }
      }
      // The typed turn reaches the restarted session, not the one closing for the block.
      assertEquals(listOf("[1, 2]", "turn end", "turn end"), order)
      assertEquals(emptyList<String>(), firstTexts)
      assertTrue(secondGotHi.isCompleted)
    }

  @Test
  fun runLive_withSaveLiveBlob_heldTransferForBlockedSpeech_savesBeforeTheBlockedTurnEnd(): Unit =
    runBlocking {
      val conn =
        ScriptedConn("parent") {
          emit(handleUpdate("h-1"))
          emit(inputTranscription("hi", finished = false))
          emit(LlmResponse(content = modelAudio(1, 2)))
          emit(LlmResponse(content = modelMessage("ok"), outputTranscription = Transcription("ok")))
          // The drop ends the connection before the speech finishes, so the block comes after it.
          throw connectionDrop()
        }

      val (events, connects) =
        runTransferringParent(
          LiveRequestQueue(),
          conn,
          listOf(slowScreening(block = true)),
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = InMemoryArtifactService(),
        )

      val order = events.mapNotNull { event ->
        "recording".takeIf { event.content?.parts?.firstOrNull()?.fileData != null }
          ?: "turn end".takeIf { event.turnComplete }
      }
      // The blocked turn's end follows its recording, and the session restarts without a handover.
      assertEquals(listOf("recording", "turn end"), order)
      assertEquals(2 to 0, connects)
    }

  @Test
  fun runLive_withSaveLiveBlob_transferAndABlockedInputInOneResponse_savesBeforeTheBlockedTurnAndTransfers() =
    runBlocking {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      val parentConn =
        ScriptedConn("parent") {
          emit(LlmResponse(content = modelAudio(1, 2)))
          emit(transferWithHeardInput())
          it.closed.await()
        }
      val restarted = ScriptedConn("restarted") { it.closed.await() }
      val parentModel = RecordingLiveModel(parentConn, restarted) { n -> if (n == 2) queue.close() }
      val childModel =
        RecordingLiveModel(
          ScriptedConn("child") { it.closed.await() },
          onConnect = { queue.close() },
        )
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      val parent =
        LlmAgent(
          name = "parent",
          model = parentModel,
          subAgents = listOf(child),
          beforeModelCallbacks = listOf(slowScreening(block = true)),
        )
      val context =
        liveContextFor(
          parent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = artifacts,
        )

      val events = parent.runLive(context).toList()

      val order = events.mapNotNull { event ->
        event.content?.parts?.firstOrNull()?.fileData?.let {
          artifacts.storedBytes(event, context.session.key)?.toList().toString()
        } ?: event.content?.parts?.firstOrNull()?.text?.takeIf { event.turnComplete }
      }
      // The blocked turn's end follows its recording, and the recorded handover still wins.
      assertEquals(listOf("[1, 2]", "no"), order)
      assertEquals(1, childModel.connectCalls)
      assertEquals(1, parentModel.connectCalls)
    }

  @Test
  fun runLive_withSaveLiveBlob_backgroundHandoverDuringTurnEndSave_dropsOldTurnEnd() = runTest {
    val saveStarted = CompletableDeferred<Unit>()
    val taskCompleted =
      nonBlockingTool(TASK_COMPLETED_TOOL_NAME) {
        saveStarted.await()
        "done"
      }
    val conn =
      ScriptedConn("c0") {
        emit(modelFunctionCallResponse(TASK_COMPLETED_TOOL_NAME, id = "tc1"))
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(turnComplete())
        it.closed.await()
      }
    val agent =
      LlmAgent(name = "a", model = RecordingLiveModel(conn), tools = listOf(taskCompleted))
    val context =
      liveContextFor(
        agent,
        LiveRequestQueue(),
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService =
          SaveHookArtifactService(InMemoryArtifactService()) {
            saveStarted.complete(Unit)
            delay(1_000)
          },
      )

    val events = agent.runLive(context).toList()

    val handover = events.indexOfFirst { e ->
      e.functionResponses().any { it.name == TASK_COMPLETED_TOOL_NAME }
    }
    val recording = events.indexOfFirst { it.content?.parts?.firstOrNull()?.fileData != null }
    assertTrue(handover in 0 until recording)
    assertTrue(events.none { it.turnComplete })
  }

  @Test
  fun runLive_withSaveLiveBlob_runCancelledMidSave_cancelsTheSave() = runTest {
    val saving = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    // A hung but cancellable store: it signals when a save starts, and when it is cancelled.
    val store = SaveHookArtifactService {
      saving.complete(Unit)
      try {
        awaitCancellation()
      } finally {
        cancelled.complete(Unit)
      }
    }
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // Starts a save that hangs while the turn's end waits on it; the connection stays open.
        emit(turnComplete())
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = store,
      )

    val run = backgroundScope.launch { agent.runLive(context).collect {} }
    saving.await()
    // Cancelling the run must cancel the detached save, not leave it holding the taken audio.
    run.cancelAndJoin()
    advanceUntilIdle()

    assertTrue(cancelled.isCompleted, "the save was not cancelled when the run was")
  }

  @Test
  fun runLive_withSaveLiveBlob_callerClosesMidAnswer_stillSavesBothSides() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val recordings = events.filter { it.content?.parts?.firstOrNull()?.fileData != null }
    // Hanging up mid-answer still keeps what both sides said so far.
    assertEquals(
      listOf<Byte>(1, 2),
      artifacts.storedBytes(recordings.single { it.author == "a" }, context.session.key)?.toList(),
    )
    assertEquals(
      listOf<Byte>(9),
      artifacts
        .storedBytes(recordings.single { it.author == Role.USER }, context.session.key)
        ?.toList(),
    )
  }

  @Test
  fun runLive_withSaveLiveBlob_callerClosesDuringTheReconnectWait_stillSavesBothSides() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val sent = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(LlmResponse(content = modelAudio(1, 2)))
        sent.await()
      }
    first.onSendRealtime = { sent.complete(Unit) }
    // Launched from the teardown so the hang-up lands in the wait before the reconnect; this relies
    // on nothing suspending between the teardown and the queue.isClosed check above the wait.
    first.onClose = { launch { queue.close() } }
    val second = ScriptedConn("c1") { it.closed.await() }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val recorded =
      events
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { it.author to artifacts.storedBytes(it, context.session.key)?.toList() }
    // Hanging up before the clean close resumes still keeps what both sides said so far. On a zero
    // jitter draw (about 1 run in 251) the normal close branch saves instead, so green is stable.
    assertEquals(listOf(Role.USER to listOf<Byte>(9), "a" to listOf<Byte>(1, 2)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_closeWhoseModelSaveHangs_stillDeliversTheCallersRecording() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
      )
      val connection =
        ScriptedConn("model") {
          emit(LlmResponse(content = modelAudio(1, 2)))
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          // The caller's audio saves first; the model's save then never finishes.
          artifactService = SaveHookArtifactService(artifacts) { if (it == 1) awaitCancellation() },
        )

      val events = withTimeoutOrNull(60_000) { agent.runLive(context).toList() }

      val recorded =
        checkNotNull(events)
          .filter { it.content?.parts?.firstOrNull()?.fileData != null }
          .map { it.author to artifacts.storedBytes(it, context.session.key)?.toList() }
      // A stored recording is still reported when the save after it times out.
      assertEquals(listOf(Role.USER to listOf<Byte>(9)), recorded)
    }

  @Test
  fun runLive_withSaveLiveBlob_slowSave_doesNotDelayTheEventsAfterIt() = runTest {
    var interruptSentAt = -1L
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        interruptSentAt = testScheduler.currentTime
        emit(LlmResponse(interrupted = true))
        emit(LlmResponse(inputTranscription = Transcription(text = "stop", finished = true)))
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        LiveRequestQueue(),
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = slowArtifactService(),
      )
    var heardAt = -1L
    backgroundScope.launch {
      agent.runLive(context).collect { event ->
        if (event.inputTranscription?.text == "stop") heardAt = testScheduler.currentTime
      }
    }

    testScheduler.advanceTimeBy(5_000)

    // The recording saves in the background, so the caller's next words are not held behind it.
    assertEquals(interruptSentAt, heardAt)
  }

  @Test
  fun runLive_withSaveLiveBlob_dropDuringASave_stillDeliversTheRecording() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(LlmResponse(interrupted = true))
        delay(200)
        throw connectionDrop()
      }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig =
          RunConfig(
            live =
              LiveRunConfig(
                saveLiveBlob = true,
                sessionResumption = SessionResumptionConfig(handle = "h-1"),
              )
          ),
        artifactService = slowArtifactService(artifacts),
      )

    val events = agent.runLive(context).toList()

    // The drop must not cancel a save that is still running.
    val recording = events.single { it.content?.parts?.firstOrNull()?.fileData != null }
    assertEquals(
      listOf<Byte>(1, 2),
      artifacts.storedBytes(recording, context.session.key)?.toList(),
    )
  }

  @Test
  fun runLive_withSaveLiveBlob_dropOnTheSendSideDuringASave_stillDeliversTheRecording() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(LlmResponse(interrupted = true))
        // Sent while the barge-in's recording is still saving; writing it drops the connection.
        queue.sendContent(userMessage("hi"))
        it.closed.await()
      }
    first.onSendContent = { throw connectionDrop() }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig =
          RunConfig(
            live =
              LiveRunConfig(
                saveLiveBlob = true,
                sessionResumption = SessionResumptionConfig(handle = "h-1"),
              )
          ),
        artifactService = slowArtifactService(artifacts),
      )

    val events = agent.runLive(context).toList()

    val recorded =
      events
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // A drop the send side sees must not cancel a save either.
    assertEquals(listOf(listOf<Byte>(1, 2)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_dropOnTheSendSideDuringATurnEndsSave_stillDeliversTheTurnEnd() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      val first =
        ScriptedConn("c0") {
          emit(LlmResponse(content = modelAudio(1, 2)))
          emit(turnComplete())
          it.closed.await()
        }
      first.onSendContent = { throw connectionDrop() }
      val second =
        ScriptedConn("c1") {
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig =
            RunConfig(
              live =
                LiveRunConfig(
                  saveLiveBlob = true,
                  sessionResumption = SessionResumptionConfig(handle = "h-1"),
                )
            ),
          // The caller writes while the turn's end waits for this save, and the write drops.
          artifactService =
            SaveHookArtifactService(artifacts) {
              if (it == 0) queue.sendContent(userMessage("hi"))
              delay(1_500)
            },
        )

      val events = agent.runLive(context).toList()

      val order = events.mapNotNull { event ->
        event.content?.parts?.firstOrNull()?.fileData?.let {
          artifacts.storedBytes(event, context.session.key)?.toList().toString()
        } ?: "turn end".takeIf { event.turnComplete }
      }
      // The first turn's end still follows its recording, and the run then resumes.
      assertEquals(listOf("[1, 2]", "turn end", "turn end"), order)
    }

  @Test
  fun runLive_withSaveLiveBlob_receiveSideDropDuringATurnEndsSave_stillDeliversTheTurnEnd() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      val first =
        ScriptedConn("c0") {
          emitAll(
            channelFlow {
              send(LlmResponse(content = modelAudio(1, 2)))
              send(turnComplete())
              // The connection drops while the turn's end waits for its save.
              delay(200)
              throw connectionDrop()
            }
          )
        }
      val second =
        ScriptedConn("c1") {
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig =
            RunConfig(
              live =
                LiveRunConfig(
                  saveLiveBlob = true,
                  sessionResumption = SessionResumptionConfig(handle = "h-1"),
                )
            ),
          artifactService = slowArtifactService(artifacts),
        )

      val events = agent.runLive(context).toList()

      val order = events.mapNotNull { event ->
        event.content?.parts?.firstOrNull()?.fileData?.let {
          artifacts.storedBytes(event, context.session.key)?.toList().toString()
        } ?: "turn end".takeIf { event.turnComplete }
      }
      // The first turn's end still follows its recording, and the run then resumes.
      assertEquals(listOf("[1, 2]", "turn end", "turn end"), order)
    }

  @Test
  fun runLive_withSaveLiveBlob_dropWithNoHandle_savesTheAudioBeforeFailing() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val connection =
      ScriptedConn("c0") {
        // Audio with no turn-complete stays in the cache, then the connection drops with no handle.
        emit(LlmResponse(content = modelAudio(1, 2)))
        throw connectionDrop()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val recordings = mutableListOf<Event>()
    // No handle, so the drop fails the run; the recording must still come out before it does.
    assertFailsWith<GenAiApiException> {
      agent.runLive(context).collect { event ->
        if (event.content?.parts?.firstOrNull()?.fileData != null) recordings += event
      }
    }

    val recorded = recordings.map {
      it.author to artifacts.storedBytes(it, context.session.key)?.toList()
    }
    assertEquals(listOf(Role.USER to listOf<Byte>(9), "a" to listOf<Byte>(1, 2)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_saveThatNeverEnds_doesNotHoldTheRunOpen() = runTest {
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )

    val events = withTimeoutOrNull(60_000) { agent.runLive(context).toList() }

    // The wait for unfinished saves is bounded, so a stuck store cannot keep the run from ending.
    assertNotNull(events)
    assertTrue(testScheduler.currentTime < 60_000)
  }

  @Test
  fun runLive_withSaveLiveBlob_twoSavesInFlight_deliverTheirRecordingsInTurnOrder() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        emit(LlmResponse(interrupted = true))
        emit(LlmResponse(content = modelAudio(2)))
        emit(turnComplete())
        delay(5_000)
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        // The first save is the slow one, so finishing order alone would put it second.
        artifactService = slowArtifactService(artifacts, listOf(1_500, 100)),
      )

    val events = agent.runLive(context).toList()

    val recorded =
      events
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_transferDuringASave_deliversItBeforeTheChild() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(LlmResponse(interrupted = true))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here")))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val context =
      liveContextFor(
        parent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = slowArtifactService(),
      )

    val events = parent.runLive(context).toList()

    // The handover waits for the save, so the parent's recording still comes before the child.
    val recordingAt = events.indexOfFirst {
      it.author == "parent" && it.content?.parts?.firstOrNull()?.fileData != null
    }
    val childAt = events.indexOfFirst { it.author == "child" }
    assertTrue(recordingAt in 0 until childAt, "recording $recordingAt, child $childAt")
  }

  /** An artifact store whose saves never finish, like one that hangs. */
  private fun hungArtifactService() = SaveHookArtifactService { awaitCancellation() }

  /** A store whose every save blocks uncancellably, like GCS blocking I/O in Dispatchers.IO. */
  private fun uncancellableHungArtifactService() = SaveHookArtifactService {
    withContext(NonCancellable) { delay(60_000) }
  }

  @Test
  fun runLive_withSaveLiveBlob_uncancellableCloseSave_proceedsAtTheBoundAndDropsTheRecording() =
    runTest {
      val queue = LiveRequestQueue()
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
      )
      val connection =
        ScriptedConn("model") {
          // Audio with no turn-complete stays cached; the caller then hangs up.
          emit(LlmResponse(content = modelAudio(1, 2)))
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = uncancellableHungArtifactService(),
        )

      val events = withTimeoutOrNull(120_000) { agent.runLive(context).toList() }
      val endedAt = testScheduler.currentTime

      // A store that ignores cancellation cannot hold the close past the bound.
      assertNotNull(events)
      assertTrue(endedAt in 10_000..11_000, "ended at $endedAt ms")
      // The late save's recording is never emitted.
      assertTrue(checkNotNull(events).none { it.content?.parts?.firstOrNull()?.fileData != null })
    }

  @Test
  fun runLive_withSaveLiveBlob_uncancellableBgSave_proceedsAtBoundAndDropsIt() = runTest {
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // This barge-in's background save starts and blocks uncancellably.
        emit(LlmResponse(interrupted = true))
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = uncancellableHungArtifactService(),
      )

    val events = withTimeoutOrNull(120_000) { agent.runLive(context).toList() }
    val endedAt = testScheduler.currentTime

    // finish()'s wait is bounded even when the save ignores cancellation.
    assertNotNull(events)
    assertTrue(endedAt in 10_000..11_000, "ended at $endedAt ms")
    // The late background recording is cut off, never delivered after the run moved on.
    assertTrue(checkNotNull(events).none { it.content?.parts?.firstOrNull()?.fileData != null })
  }

  @Test
  fun runLive_withSaveLiveBlob_transferWithAHungStore_stillHandsOver() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(LlmResponse(content = modelAudio(1, 2)))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelMessage("child here")))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val context =
      liveContextFor(
        parent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )

    val events = withTimeoutOrNull(60_000) { parent.runLive(context).toList() }

    // A stuck store costs the recording, not the handover.
    assertNotNull(events)
    assertTrue(checkNotNull(events).any { it.author == "child" })
  }

  @Test
  fun runLive_withSaveLiveBlob_blockedOutputWithAHungStore_stillRestarts() = runTest {
    val model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(
            LlmResponse(content = modelAudio(1, 2)),
            LlmResponse(outputTranscription = Transcription(text = "secret")),
          )
        ),
        RecordingLiveConnection(listOf(turnComplete())),
      )
    val agent =
      LlmAgent(name = "LiveAgent", model = model, afterModelCallbacks = listOf(blockSecret()))
    val context =
      liveContextFor(
        agent,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )

    val events = withTimeoutOrNull(60_000) { agent.runLive(context).toList() }

    // A stuck store costs the recording, not the blocked turn's event or the restart.
    val list = checkNotNull(events)
    assertTrue(list.any { it.turnComplete && it.content?.parts?.singleOrNull()?.text == "x" })
    assertEquals(2, list.count { it.turnComplete })
  }

  @Test
  fun runLive_withSaveLiveBlob_transferWithAHungStore_waitsOneSaveTimeoutInTotal() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    var childAtMs = -1L
    val parentConn =
      ScriptedConn("parent") {
        emit(LlmResponse(content = modelAudio(1)))
        // This turn's save never finishes, so its end waits out the bound.
        emit(turnComplete())
        emit(LlmResponse(content = modelAudio(2)))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childConn =
      ScriptedConn("child") {
        emit(LlmResponse(content = modelAudio(3)))
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val childModel =
      RecordingLiveModel(childConn, onConnect = { childAtMs = testScheduler.currentTime })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val context =
      liveContextFor(
        parent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = SaveHookArtifactService(artifacts) { if (it == 0) awaitCancellation() },
      )

    val events = withTimeoutOrNull(60_000) { parent.runLive(context).toList() }

    // Once the store has timed out, the handover skips its own save instead of waiting again.
    assertNotNull(events)
    assertTrue(childAtMs in 10_000..11_000, "child connected at $childAtMs ms")
    // The parent's last audio is dropped then, not saved under the child's name.
    val childRecording =
      checkNotNull(events).single {
        it.author == "child" && it.content?.parts?.firstOrNull()?.fileData != null
      }
    assertEquals(
      listOf<Byte>(3),
      artifacts.storedBytes(childRecording, context.session.key)?.toList(),
    )
  }

  @Test
  fun runLive_withSaveLiveBlob_closeWithAHungStore_waitsOneSaveTimeoutInTotal() = runTest {
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // This barge-in's save starts in the background and never finishes.
        emit(LlmResponse(interrupted = true))
        emit(LlmResponse(content = modelAudio(2)))
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )

    val events = withTimeoutOrNull(60_000) { agent.runLive(context).toList() }

    // Once the store has timed out, the close skips its own save instead of waiting again.
    assertNotNull(events)
    assertTrue(
      testScheduler.currentTime in 10_000..10_500,
      "ended at ${testScheduler.currentTime} ms",
    )
  }

  @Test
  fun runLive_withSaveLiveBlob_turnEndsWithAHungStore_waitOneSaveTimeoutInTotal() = runTest {
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // This turn's save never finishes, so its end waits out the bound.
        emit(turnComplete())
        emit(LlmResponse(content = modelAudio(2)))
        emit(turnComplete())
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        LiveRequestQueue(),
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )
    val turnEndsAt = mutableListOf<Long>()
    backgroundScope.launch {
      agent.runLive(context).collect { event ->
        if (event.turnComplete) turnEndsAt += testScheduler.currentTime
      }
    }

    testScheduler.advanceTimeBy(60_000)

    // The store already timed out, so the second turn's end does not wait again.
    assertEquals(listOf(10_000L, 10_000L), turnEndsAt)
  }

  @Test
  fun runLive_withSaveLiveBlob_dropMidTurnEndWaitWithAHungStore_waitsOneSaveTimeoutInTotal() =
    runTest {
      val queue = LiveRequestQueue()
      val first =
        ScriptedConn("c0") {
          emit(LlmResponse(content = modelAudio(1, 2)))
          // This turn's save never finishes; a send-side drop cuts the wait short at 7 s.
          emit(turnComplete())
          it.closed.await()
        }
      first.onSendContent = { throw connectionDrop() }
      val second =
        ScriptedConn("c1") {
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig =
            RunConfig(
              live =
                LiveRunConfig(
                  saveLiveBlob = true,
                  sessionResumption = SessionResumptionConfig(handle = "h-1"),
                )
            ),
          artifactService = hungArtifactService(),
        )
      backgroundScope.launch {
        delay(7_000)
        queue.sendContent(userMessage("hi"))
      }
      val turnEndsAt = mutableListOf<Long>()
      agent.runLive(context).collect { event ->
        if (event.turnComplete) turnEndsAt += testScheduler.currentTime
      }

      // Finishing after the mid-wait drop reuses the remaining budget, so the turn end still lands
      // at 10 s instead of waiting another full timeout.
      assertEquals(10_000L, turnEndsAt.first())
      assertEquals(2, turnEndsAt.size)
    }

  @Test
  fun runLive_withSaveLiveBlob_slowCallerDuringMultiRecordingTurn_keepsRecordingsBeforeTurnEnd() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      val userAudioSent = CompletableDeferred<Unit>()
      val connection =
        ScriptedConn("model") {
          userAudioSent.await()
          emit(LlmResponse(content = modelAudio(1)))
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      connection.onSendRealtime = { userAudioSent.complete(Unit) }
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
      )
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = artifacts,
        )
      val order = mutableListOf<String>()
      var slowed = false
      agent.runLive(context).collect { event ->
        val recorded =
          event.content?.parts?.firstOrNull()?.fileData?.let {
            artifacts.storedBytes(event, context.session.key)?.toList().toString()
          }
        if (recorded != null) {
          order += recorded
          // Slow caller backpressure (> SAVE_TIMEOUT) must not let turnComplete overtake the rest.
          if (!slowed) {
            slowed = true
            delay(15_000)
          }
        } else if (event.turnComplete) {
          order += "turn end"
        }
      }

      assertEquals(listOf("[9]", "[1]", "turn end"), order)
    }

  @Test
  fun runLive_withSaveLiveBlob_receiveAndSendDropMidTurnEndWaitWithAHungStore_waitsOneTimeout() =
    runTest {
      val queue = LiveRequestQueue()
      val first =
        ScriptedConn("c0") {
          emitAll(
            channelFlow {
              send(LlmResponse(content = modelAudio(1, 2)))
              // Receive-side drop at 5 s enters receiver's finish; send-side drop at 7 s cancels
              // it so collectLiveTurns runs finish a second time on the remaining budget.
              send(turnComplete())
              delay(5_000)
              throw connectionDrop()
            }
          )
        }
      first.onSendContent = { throw connectionDrop() }
      val second =
        ScriptedConn("c1") {
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(first, second))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig =
            RunConfig(
              live =
                LiveRunConfig(
                  saveLiveBlob = true,
                  sessionResumption = SessionResumptionConfig(handle = "h-1"),
                )
            ),
          artifactService = hungArtifactService(),
        )
      backgroundScope.launch {
        delay(7_000)
        queue.sendContent(userMessage("hi"))
      }
      val turnEndsAt = mutableListOf<Long>()
      agent.runLive(context).collect { event ->
        if (event.turnComplete) turnEndsAt += testScheduler.currentTime
      }

      assertEquals(10_000L, turnEndsAt.first())
      assertEquals(2, turnEndsAt.size)
    }

  @Test
  fun runLive_withSaveLiveBlob_emptyTurnEndAfterBargeIn_doesNotWaitForBargeInSave() = runTest {
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // Barge-in starts a background save that hangs; the next turn caches nothing.
        emit(LlmResponse(interrupted = true))
        emit(turnComplete())
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        LiveRequestQueue(),
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )
    val turnEndsAt = mutableListOf<Long>()
    backgroundScope.launch {
      agent.runLive(context).collect { event ->
        if (event.turnComplete) turnEndsAt += testScheduler.currentTime
      }
    }

    testScheduler.advanceTimeBy(1_000)

    assertEquals(listOf(0L), turnEndsAt)
  }

  @Test
  fun runLive_withSaveLiveBlob_storeRecoveringAfterATurnEndTimeout_waitsAgainAndKeepsTheRest() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      val connection =
        ScriptedConn("model") {
          emit(LlmResponse(content = modelAudio(1)))
          // This turn's save outlasts the bound, so its end goes out first.
          emit(turnComplete())
          emit(LlmResponse(content = modelAudio(2)))
          // By now that save has finished, so the store is fast again.
          delay(2_000)
          emit(turnComplete())
          emit(LlmResponse(content = modelAudio(3)))
          queue.close()
          it.closed.await()
        }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = slowArtifactService(artifacts, listOf(11_000, 0)),
        )

      val events = agent.runLive(context).toList()

      val order = events.mapNotNull { event ->
        event.content?.parts?.firstOrNull()?.fileData?.let {
          artifacts.storedBytes(event, context.session.key)?.toList().toString()
        } ?: "turn end".takeIf { event.turnComplete }
      }
      // The second turn's end waits for its recording again, and the close still saves the rest.
      assertEquals(listOf("turn end", "[1]", "[2]", "turn end", "[3]"), order)
    }

  @Test
  fun runLive_withSaveLiveBlob_laterSaveDoneWhileAnEarlierOneHangs_stillDeliversIt() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // This turn's save never finishes, so its end goes out at the bound.
        emit(turnComplete())
        emit(LlmResponse(content = modelAudio(2)))
        // This turn's save finishes at once, then waits for the first to keep turn order.
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = SaveHookArtifactService(artifacts) { if (it == 0) awaitCancellation() },
      )

    val events = withTimeoutOrNull(60_000) { agent.runLive(context).toList() }

    val recorded =
      checkNotNull(events)
        .filter { it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    // Only the hung save is dropped; the later recording is already stored, so it still goes out.
    assertEquals(listOf(listOf<Byte>(2)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_turnWhoseModelSaveHangs_stillDeliversTheCallersRecording() =
    runTest {
      val artifacts = InMemoryArtifactService()
      val queue = LiveRequestQueue()
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
      )
      val sent = CompletableDeferred<Unit>()
      val connection =
        ScriptedConn("model") {
          sent.await()
          emit(LlmResponse(content = modelAudio(1, 2)))
          // This turn's save stores the caller's audio, then never finishes the model's.
          emit(turnComplete())
          queue.close()
          it.closed.await()
        }
      connection.onSendRealtime = { sent.complete(Unit) }
      val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
      val context =
        liveContextFor(
          agent,
          queue,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = SaveHookArtifactService(artifacts) { if (it == 1) awaitCancellation() },
        )

      val events = withTimeoutOrNull(60_000) { agent.runLive(context).toList() }

      val recorded =
        checkNotNull(events)
          .filter { it.content?.parts?.firstOrNull()?.fileData != null }
          .map { it.author to artifacts.storedBytes(it, context.session.key)?.toList() }
      // A save that times out still reports the recording it stored.
      assertEquals(listOf(Role.USER to listOf<Byte>(9)), recorded)
    }

  @Test
  fun runLive_withSaveLiveBlob_dropAfterAStoreTimeout_skipsTheHandoversSave() = runTest {
    val queue = LiveRequestQueue()
    var childAtMs = -1L
    val parentConn =
      ScriptedConn("parent") {
        emitAll(
          channelFlow {
            send(LlmResponse(content = modelAudio(1)))
            // This barge-in's save starts in the background and never finishes.
            send(LlmResponse(interrupted = true))
            send(LlmResponse(content = modelAudio(2)))
            send(modelTransferToAgentResponse("child"))
            // The connection drops during the handover pause.
            delay(50)
            throw connectionDrop()
          }
        )
      }
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel =
      RecordingLiveModel(
        childConn,
        onConnect = {
          childAtMs = testScheduler.currentTime
          queue.close()
        },
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val context =
      liveContextFor(
        parent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = hungArtifactService(),
      )

    val events = withTimeoutOrNull(60_000) { parent.runLive(context).toList() }

    // The drop's wait already timed out, so the handover skips its own save instead of waiting
    // again.
    assertNotNull(events)
    assertTrue(childAtMs in 10_000..11_000, "child connected at $childAtMs ms")
  }

  @Test
  fun runLive_withSaveLiveBlob_slowSaveThenAHungClose_stillSavesTheTransfersAudio() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(LlmResponse(content = modelAudio(1)))
        // This turn's save takes 6 s but finishes.
        emit(turnComplete())
        emit(LlmResponse(content = modelAudio(2)))
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    // The close never returns, so the teardown waits out its own bound.
    parentConn.onClose = { awaitCancellation() }
    val childConn =
      ScriptedConn("child") {
        queue.close()
        it.closed.await()
      }
    val child = LlmAgent(name = "child", description = "c", model = RecordingLiveModel(childConn))
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val context =
      liveContextFor(
        parent,
        queue,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = slowArtifactService(artifacts, listOf(6_000, 0)),
      )

    val events = withTimeoutOrNull(60_000) { parent.runLive(context).toList() }

    // The slow teardown is not the store's fault, so the handover's own save still runs.
    val recorded =
      checkNotNull(events)
        .filter { it.author == "parent" && it.content?.parts?.firstOrNull()?.fileData != null }
        .map { artifacts.storedBytes(it, context.session.key)?.toList() }
    assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), recorded)
  }

  @Test
  fun runLive_withSaveLiveBlob_serverEndsDuringASave_leavesNoTimerBehind() = runTest {
    val connection =
      ScriptedConn("model") {
        emit(LlmResponse(content = modelAudio(1)))
        // This barge-in's save takes 1.5 s; the server ends the session with no handle meanwhile.
        emit(LlmResponse(interrupted = true))
      }
    val agent = LlmAgent(name = "a", model = RecordingLiveModel(connection))
    val context =
      liveContextFor(
        agent,
        LiveRequestQueue(),
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = slowArtifactService(),
      )

    agent.runLive(context).toList()
    val endedAt = testScheduler.currentTime
    testScheduler.advanceUntilIdle()

    // Nothing the run started is still waiting once it has ended.
    assertEquals(endedAt, testScheduler.currentTime)
  }

  @Test
  fun runLive_withSaveLiveBlob_sequentialStepWithAHungStore_waitsOneSaveTimeoutInTotal() = runTest {
    val artifacts = InMemoryArtifactService()
    var step2AtMs = -1L
    val step1Model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(
            LlmResponse(content = modelAudio(1)),
            // This turn's save never finishes, so its end waits out the bound.
            turnComplete(),
            LlmResponse(content = modelAudio(2)),
            taskCompletedCall("tc1"),
          )
        )
      )
    val step2Model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(LlmResponse(content = modelAudio(3)), turnComplete(), taskCompletedCall("tc2"))
        ),
        onConnect = { step2AtMs = testScheduler.currentTime },
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )
    val context =
      liveContextFor(
        sequence,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = SaveHookArtifactService(artifacts) { if (it == 0) awaitCancellation() },
      )

    val events = withTimeoutOrNull(60_000) { sequence.runLive(context).toList() }

    // Once the store times out, the step end skips its own save; only the 100 ms pause remains.
    assertNotNull(events)
    assertTrue(step2AtMs in 10_100..11_100, "step 2 connected at $step2AtMs ms")
    // Step 1's last audio is dropped then, not saved under step 2's name.
    val step2Recording =
      checkNotNull(events).single {
        it.author == "step2" && it.content?.parts?.firstOrNull()?.fileData != null
      }
    assertEquals(
      listOf<Byte>(3),
      artifacts.storedBytes(step2Recording, context.session.key)?.toList(),
    )
  }

  @Test
  fun runLive_withSaveLiveBlob_sequentialStepCompletes_savesItsAudioBeforeTheNextStep() = runTest {
    val artifacts = InMemoryArtifactService()
    val step1Model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(LlmResponse(content = modelAudio(1, 2)), taskCompletedCall("tc1"))
        )
      )
    val step2Model =
      RecordingLiveModel(
        RecordingLiveConnection(
          listOf(LlmResponse(content = modelAudio(3)), turnComplete(), taskCompletedCall("tc2"))
        )
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )
    val context =
      liveContextFor(
        sequence,
        runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
        artifactService = artifacts,
      )

    val events = sequence.runLive(context).toList()

    val recordings = events.filter { it.content?.parts?.firstOrNull()?.fileData != null }
    val step1Recording = recordings.single { it.author == "step1" }
    assertEquals(
      listOf<Byte>(1, 2),
      artifacts.storedBytes(step1Recording, context.session.key)?.toList(),
    )
    val step2Recording = recordings.single { it.author == "step2" }
    assertEquals(
      listOf<Byte>(3),
      artifacts.storedBytes(step2Recording, context.session.key)?.toList(),
    )
    // The step's end saves its audio, so it lands before the next step says anything.
    val step2StartsAt = events.indexOfFirst { it.author == "step2" && it !in recordings }
    assertTrue(events.indexOf(step1Recording) in 0 until step2StartsAt)
  }

  @Test
  fun runLive_withSaveLiveBlob_sequentialStepClosedByTheServer_savesItsLastAudioAsItsOwn() =
    runTest {
      val artifacts = InMemoryArtifactService()
      // Step 1's server closes cleanly, with no handle, partway into its second turn.
      val step1Model =
        RecordingLiveModel(
          RecordingLiveConnection(
            listOf(
              LlmResponse(content = modelAudio(1)),
              turnComplete(),
              LlmResponse(content = modelAudio(2)),
            )
          )
        )
      val step2Model =
        RecordingLiveModel(
          RecordingLiveConnection(
            listOf(LlmResponse(content = modelAudio(3)), turnComplete(), taskCompletedCall("tc2"))
          )
        )
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
        )
      val context =
        liveContextFor(
          sequence,
          runConfig = RunConfig(live = LiveRunConfig(saveLiveBlob = true)),
          artifactService = artifacts,
        )

      val events = sequence.runLive(context).toList()

      val recorded =
        events
          .filter { it.content?.parts?.firstOrNull()?.fileData != null }
          .map { it.author to artifacts.storedBytes(it, context.session.key)?.toList() }
      // The close saves the step's last audio, so the next step does not record it as its own.
      assertEquals(
        listOf("step1" to listOf<Byte>(1), "step1" to listOf<Byte>(2), "step2" to listOf<Byte>(3)),
        recorded,
      )
    }

  @Test
  fun runLive_withoutSaveLiveBlob_recordsNothing() = runBlocking {
    val artifacts = InMemoryArtifactService()
    val connection =
      RecordingLiveConnection(listOf(LlmResponse(content = modelAudio(1, 2)), turnComplete()))
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    queue.close()
    val context = liveContextFor(agent, queue, runConfig = RunConfig(), artifactService = artifacts)

    val events = agent.runLive(context).toList()

    assertTrue(events.none { it.content?.parts?.firstOrNull()?.fileData != null })
    assertEquals(emptyList<String>(), artifacts.listArtifactKeys(context.session.key))
  }

  @Test
  fun runLive_withSaveLiveBlob_dropMidAudioWrite_recordsTheReplayedChunkOnce() = runTest {
    val artifacts = InMemoryArtifactService()
    val queue = LiveRequestQueue()
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(9)))
    )
    val writing = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        writing.await()
        throw connectionDrop()
      }
    first.onSendRealtime = {
      writing.complete(Unit)
      awaitCancellation()
    }
    val resent = CompletableDeferred<Unit>()
    val second =
      ScriptedConn("c1") {
        resent.await()
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendRealtime = { resent.complete(Unit) }
    val agent = LlmAgent(name = "live_agent", model = RecordingLiveModel(first, second))
    val context =
      liveContextFor(
        agent,
        queue,
        runConfig =
          RunConfig(
            live =
              LiveRunConfig(
                saveLiveBlob = true,
                sessionResumption = SessionResumptionConfig(handle = "h-1"),
              )
          ),
        artifactService = artifacts,
      )

    val events = agent.runLive(context).toList()

    val recording = events.single { it.content?.parts?.firstOrNull()?.fileData != null }
    // The replay re-sends the chunk to the new connection but does not record it a second time.
    assertEquals(listOf<Byte>(9), artifacts.storedBytes(recording, context.session.key)?.toList())
  }

  @Test
  fun runLive_contentWithStateDelta_recordsTheDeltaOnceOnTheUserTurn() = runBlocking {
    val agent = liveAgent(RecordingLiveConnection(untilClosed = true))
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "delta")
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(ContentInput(userMessage("hi")), stateDelta = mapOf("k" to "v")))
    queue.close()

    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    val withDelta =
      sessionService.getSession(key)?.events.orEmpty().filter { it.actions.stateDelta.isNotEmpty() }
    assertEquals(1, withDelta.size)
    assertEquals("hi", withDelta.single().content?.parts?.single()?.text)
    assertEquals("v", withDelta.single().actions.stateDelta["k"])
  }

  @Test
  fun runLive_transferAnswerNeverWritten_handsOverAfterTheBound() = runTest {
    val queue = LiveRequestQueue()
    // Queued before the transfer, so the answer waits behind a write that never returns.
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = ByteArray(4)))
    )
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    parentConn.onSendRealtime = { awaitCancellation() }
    var childAtMs = -1L
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel =
      RecordingLiveModel(
        childConn,
        onConnect = {
          childAtMs = testScheduler.currentTime
          queue.close()
        },
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    // Virtual time is exact: the 5 s answer bound, then the 100 ms pause.
    assertEquals(5_100L, childAtMs)
  }

  @Test
  fun runLive_transfer_pausesBeforeHandingOver() = runTest {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    var childAtMs = -1L
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel =
      RecordingLiveModel(
        childConn,
        onConnect = {
          childAtMs = testScheduler.currentTime
          queue.close()
        },
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    assertTrue(childAtMs >= 100, "no handover pause before the child connected (${childAtMs}ms)")
  }

  @Test
  fun runLive_transfer_zeroHandoverDelaySkipsPause() = runTest {
    val childAtMs = runTransferWithHandoverDelay(Duration.ZERO)

    assertThat(childAtMs).isEqualTo(0L)
  }

  @Test
  fun runLive_transfer_zeroHandoverDelayStillWaitsForAnswerWrite() = runTest {
    var transferAnswerSent = false
    val childAtMs =
      runTransferWithHandoverDelay(Duration.ZERO) { queue, parentConn ->
        queue.sendRealtime(
          RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = ByteArray(4)))
        )
        parentConn.onSendRealtime = { delay(100.milliseconds) }
        parentConn.onSendContent = { content ->
          if (content.parts.any { it.functionResponse?.name == TRANSFER_TO_AGENT_TOOL_NAME }) {
            transferAnswerSent = true
          }
        }
      }

    assertThat(transferAnswerSent).isTrue()
    assertThat(childAtMs).isEqualTo(100L)
  }

  @Test
  fun runLive_transfer_customHandoverDelayWaitsConfiguredDuration() = runTest {
    val childAtMs = runTransferWithHandoverDelay(3.seconds)

    assertThat(childAtMs).isEqualTo(3_000L)
  }

  private suspend fun TestScope.runTransferWithHandoverDelay(
    handoverDelay: Duration,
    beforeRun: (LiveRequestQueue, ScriptedConn) -> Unit = { _, _ -> },
  ): Long {
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    beforeRun(queue, parentConn)
    var childAtMs = -1L
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel =
      RecordingLiveModel(
        childConn,
        onConnect = {
          childAtMs = testScheduler.currentTime
          queue.close()
        },
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))
    val runConfig = RunConfig(live = LiveRunConfig(handoverDelay = handoverDelay))

    parent.runLive(liveContextFor(parent, queue, runConfig = runConfig)).toList()

    assertThat(childModel.connectCalls).isEqualTo(1)
    return childAtMs
  }

  @Test
  fun runLive_goAwayAfterTheCallerClosed_deliversTheQueuedInput() = runTest {
    // A go-away after close() still drains input queued before the close, resuming from the handle.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("a"))
    queue.sendContent(userMessage("bye"))
    queue.close()
    // conn1 parks its write so nothing leaves on it, then hands back a handle and a go-away.
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(goAway())
        it.closed.await()
      }
    first.onSendContent = { awaitCancellation() }
    val second = RecordingLiveConnection(untilClosed = true)
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "LiveAgent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals("the go-away did not reconnect to drain the closed queue", 2, model.connectCalls)
    assertTrue("bye" in second.sentTexts(), "queued input was dropped on the reconnect")
  }

  @Test
  fun runLive_callerHangsUpDuringHandover_endsPromptly() = runTest {
    // A hang-up before a handover skips the 5 s + 100 ms wait: the answer can never be written.
    val queue = LiveRequestQueue()
    val parentConn =
      ScriptedConn("parent") {
        queue.close()
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel = RecordingLiveModel(childConn)
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertTrue(testScheduler.currentTime < 100, "waited out the handover after a hang-up")
  }

  @Test
  fun runLive_transferAnswerWritten_handsOverWithoutWaitingTheBound() = runTest {
    // A written answer hands over after only the pause, not the full 5 s answer bound.
    val queue = LiveRequestQueue()
    var childAtMs = -1L
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel =
      RecordingLiveModel(
        childConn,
        onConnect = {
          childAtMs = testScheduler.currentTime
          queue.close()
        },
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    assertTrue(
      childAtMs < 5_000,
      "waited the answer bound though the answer was written (${childAtMs}ms)",
    )
  }

  @Test
  fun runLive_transferAfterTheCallerClosed_opensNoChildConnection() = runBlocking {
    // Once the caller closes the queue, a transfer ends the run instead of opening the child.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("a"))
    queue.close()
    val parentConn =
      ScriptedConn("parent") {
        emit(modelTransferToAgentResponse("child"))
        it.closed.await()
      }
    // Park the write so the sender never drains to the close, leaving isClosed the only stopper.
    parentConn.onSendContent = { awaitCancellation() }
    val childConn = ScriptedConn("child") { it.closed.await() }
    val childModel = RecordingLiveModel(childConn)
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val parent =
      LlmAgent(name = "parent", model = RecordingLiveModel(parentConn), subAgents = listOf(child))

    parent.runLive(liveContextFor(parent, queue)).toList()

    assertEquals(0, childModel.connectCalls)
  }

  @Test
  fun runLive_resumptionUpdateWithAnEmptyHandle_dropSurfacesInsteadOfResuming() = runBlocking {
    // An empty handle update is no handle, so the following drop surfaces rather than resuming.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        emit(handleUpdate(""))
        throw connectionDrop()
      }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<GenAiApiException> { agent.runLive(liveContextFor(agent, queue)).toList() }

    assertEquals(1006, failure.code)
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_closeCode1011_isRetriedLikeAnAbnormalClose() = runTest {
    // 1011 (internal server error) is a recoverable drop, so a held handle reconnects on it.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw GenAiApiException(1011, "ConnectionClosed", "internal error")
      }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("resumed"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "resumed" })
  }

  @Test
  fun runLive_dropWithoutTheConnectionClosedStatus_isNotRetried() = runBlocking {
    // A 1006 with a non-abnormal-close status is a refusal, not a drop, so it surfaces.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw GenAiApiException(1006, "ServerError", "not a socket close")
      }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      assertFailsWith<GenAiApiException> { agent.runLive(liveContextFor(agent, queue)).toList() }

    assertEquals(1006, failure.code)
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_cancelledAsADropIsCaught_opensNoFurtherConnection() = runBlocking {
    // Cancellation caught alongside the drop ends the run; it must not be retried as a drop.
    var job: Job? = null
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        job?.cancel()
        throw connectionDrop()
      }
    val second = ScriptedConn("c1") { it.closed.await() }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    job = launch { runCatching { agent.runLive(liveContextFor(agent)).toList() } }
    checkNotNull(job).join()

    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_freshSessionAfterAHandlelessGoAway_rebuildsRequestFromTheSession() = runTest {
    // A fresh restart rebuilds from the session, so the second connection gets the first's turn.
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "fresh-restart")
    val unused =
      sessionService.appendEvent(
        sessionService.createSession(key),
        Event(author = Role.USER, content = userMessage("earlier")),
      )
    val session = checkNotNull(sessionService.getSession(key))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("during"))
    val duringSeen = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        duringSeen.await()
        emit(goAway())
      }
    // The first connection persists "during" before signalling, so the restart can rebuild with it.
    first.onSendContent = { content ->
      if (content.parts.any { it.text == "during" }) duringSeen.complete(Unit)
    }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent
      .runLive(liveContextFor(agent, queue, session = session, sessionService = sessionService))
      .toList()

    assertEquals(2, model.connectCalls)
    val secondHistory =
      model.connectedRequests[1].contents.flatMap { it.parts }.mapNotNull { it.text }
    assertTrue("during" in secondHistory)
  }

  @Test
  fun runLive_handlelessGoAway_waitsTheBackoffBeforeRestarting() = runTest {
    // Each handle-less go-away restarts through the jittered backoff, so virtual time advances.
    val queue = LiveRequestQueue()
    fun goAwayTurn() =
      ScriptedConn("c") {
        emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        emit(goAway())
      }
    val last =
      ScriptedConn("last") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(goAwayTurn(), goAwayTurn(), goAwayTurn(), last)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(4, model.connectCalls)
    assertTrue(testScheduler.currentTime > 0)
  }

  @Test
  fun runLive_goAway_doesNotReadFurtherFromTheOldConnection() = runTest {
    // After a go-away the loop reconnects; a payload riding that response is not read or emitted.
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(
          LlmResponse(
            goAway = LiveServerGoAway(),
            content = modelMessage("leaked"),
            turnComplete = true,
          )
        )
      }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("resumed"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertTrue(events.none { it.content?.parts?.singleOrNull()?.text == "leaked" })
  }

  /** A model response whose single function call is `task_completed`. */
  private fun taskCompletedCall(id: String = "tc") =
    modelFunctionCallResponse(TASK_COMPLETED_TOOL_NAME, id = id)

  /** A one-turn script that calls `task_completed`, which ends a live sequential step. */
  private fun taskCompletedTurn(id: String = "tc"): List<LlmResponse> =
    listOf(taskCompletedCall(id))

  /** An LlmAgent named [name] that runs on [model], to use as a step of a SequentialAgent. */
  private fun sequentialStep(name: String, model: RecordingLiveModel) =
    LlmAgent(name = name, description = "A sequential step.", model = model)

  /** The names of the function tools [model] was offered on its only connect. */
  private fun offeredToolNames(model: RecordingLiveModel): List<String> =
    model.connectedRequests
      .single()
      .config
      .tools
      .orEmpty()
      .flatMap { it.functionDeclarations.orEmpty() }
      .map { it.name }

  @Test
  fun runLive_unofferedTaskCompletedCall_doesNotEndTheRun() = runTest {
    val queue = LiveRequestQueue()
    // The agent has no task_completed tool, so the call gets a tool-not-found answer.
    val connection =
      ScriptedConn("c") {
        emit(taskCompletedCall("tc1"))
        emit(LlmResponse(content = modelMessage("still here"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "agent", model = model)

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertTrue(
      events.any { it.content?.parts?.singleOrNull()?.text == "still here" },
      "a tool-not-found task_completed answer ended the run",
    )
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_taskCompletedToolFromAToolset_endsTheRunOnItsAnswer() = runTest {
    val toolsetTool = DummyTool(TASK_COMPLETED_TOOL_NAME, onRun = { _, _ -> "done" })
    val toolset =
      object : Toolset {
        override suspend fun getTools(readonlyContext: ReadonlyContext?) = listOf(toolsetTool)
      }
    // Open until closed, and the queue never closes, so only the tool's answer can end the run.
    val connection = RecordingLiveConnection(taskCompletedTurn("tc1"), untilClosed = true)
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "agent", model = model, toolsets = listOf(toolset))

    agent.runLive(liveContextFor(agent)).toList()

    assertEquals(1, model.connectCalls)
    val answer = connection.sentContent.flatMap { it.parts }.firstNotNullOf { it.functionResponse }
    assertEquals(mapOf("result" to "done"), answer.response)
  }

  @Test
  fun runLive_plainAgentWithItsOwnTaskCompletedTool_endsTheRunOnItsAnswer() = runTest {
    val ownTool = DummyTool(TASK_COMPLETED_TOOL_NAME, onRun = { _, _ -> "done" })
    // Open until closed, and the queue never closes, so only the tool's answer can end the run.
    val connection = RecordingLiveConnection(taskCompletedTurn("tc1"), untilClosed = true)
    val model = RecordingLiveModel(connection)
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(ownTool))

    agent.runLive(liveContextFor(agent)).toList()

    assertEquals(1, model.connectCalls)
    val answer = connection.sentContent.flatMap { it.parts }.firstNotNullOf { it.functionResponse }
    assertEquals(mapOf("result" to "done"), answer.response)
  }

  @Test
  fun runLive_sequentialStepCallsAStreamAndTaskCompletedTogether_neverStartsTheStream() {
    runBlocking {
      val pending =
        mapOf("status" to "The function is running asynchronously and the results are pending.")
      val stopped = stoppedAnswer("ticker")
      val collected = CompletableDeferred<Unit>()
      val ticker =
        DummyTool(name = "ticker") { _, _ ->
          flow {
            collected.complete(Unit)
            emit("tick")
            awaitCancellation()
          }
        }
      // The heard input's slow screening suspends between queuing the answers and the step's end.
      val step1Model =
        DummyLiveModel(
          listOf(
            Respond(
              LlmResponse(
                content =
                  Content(
                    Role.MODEL,
                    listOf(
                      Part(functionCall = FunctionCall("ticker", id = "c1")),
                      Part(functionCall = FunctionCall("task_completed", id = "tc1")),
                    ),
                  ),
                inputTranscription = Transcription(text = "hi", finished = true),
              )
            )
          )
        )
      val step2Model = DummyLiveModel(listOf(EndStream))
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(
              LlmAgent(
                name = "step1",
                description = "A sequential step.",
                model = step1Model,
                tools = listOf(ticker),
                beforeModelCallbacks = listOf(slowScreening()),
              ),
              LlmAgent(name = "step2", description = "A sequential step.", model = step2Model),
            ),
        )
      val runner = InMemoryRunner(agent = sequence)

      val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

      // The step is ending, so the stream it asked for in the same response never starts.
      assertFalse(collected.isCompleted, "the stream started although the step was ending")
      assertTrue(
        step2Model.connections
          .flatMap { it.sent }
          .none { message ->
            (message as? ContentInput)?.content?.parts?.any { it.functionResponse?.id == "c1" } ==
              true
          },
        "the next step heard the never-started stream",
      )
      // A pending answer with no final one would replay as still running.
      val answers =
        runner.sessionService
          .getSession(SessionKey(runner.appName, "u", "s"))
          ?.events
          .orEmpty()
          .flatMap { it.functionResponses() }
          .filter { it.id == "c1" }
          .map { it.response }
      assertEquals(listOf(pending, stopped), answers)
    }
  }

  @Test
  fun runLive_sequentialAgent_runsEachStepOnItsOwnConnectionInOrderWithoutAHandle() = runTest {
    val order = mutableListOf<String>()
    val step1Connection = RecordingLiveConnection(taskCompletedTurn("tc1"))
    val step1Model = RecordingLiveModel(step1Connection, onConnect = { order += "step1" })
    val step2Model =
      RecordingLiveModel(
        RecordingLiveConnection(taskCompletedTurn("tc2")),
        onConnect = { order += "step2" },
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )
    // The caller's handle names the caller's own session, so no step may resume from it.
    val runConfig =
      RunConfig(
        live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-caller"))
      )

    sequence.runLive(liveContextFor(sequence, runConfig = runConfig)).toList()

    assertEquals(listOf("step1", "step2"), order)
    assertNull(step1Model.connectedRequests.single().liveConnectConfig.sessionResumption?.handle)
    assertNull(step2Model.connectedRequests.single().liveConnectConfig.sessionResumption?.handle)
    val answer =
      step1Connection.sentContent.flatMap { it.parts }.firstNotNullOf { it.functionResponse }
    assertEquals(mapOf("result" to "Task completion signaled."), answer.response)
  }

  @Test
  fun runLive_sequentialAgent_laterStepConnectsWithTheSessionHistory() = runTest {
    val step1Conn = RecordingLiveConnection(taskCompletedTurn("tc1"))
    val step2Conn = RecordingLiveConnection(taskCompletedTurn("tc2"))
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents =
          listOf(
            sequentialStep("step1", RecordingLiveModel(step1Conn)),
            sequentialStep("step2", RecordingLiveModel(step2Conn)),
          ),
      )

    sequence.runLive(liveContextFor(sequence, session = sessionWithEarlierMessage())).toList()

    assertTrue(
      "earlier" in step2Conn.sentHistory.flatMap { it.parts }.mapNotNull { it.text },
      "the later step's connection was not seeded with the session history",
    )
  }

  @Test
  fun runLive_sequentialAgent_offersTaskCompletedToEachStep() = runTest {
    val step1Model = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc1")))
    val step2Model = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc2")))
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence)).toList()

    assertEquals(listOf("task_completed"), offeredToolNames(step1Model))
    assertEquals(listOf("task_completed"), offeredToolNames(step2Model))
  }

  @Test
  fun runLive_sequentialStep_pausesBeforeEndingTheStep() = runTest {
    var step2AtMs = -1L
    val step1Model = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc1")))
    val step2Model =
      RecordingLiveModel(
        RecordingLiveConnection(taskCompletedTurn("tc2")),
        onConnect = { step2AtMs = testScheduler.currentTime },
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence)).toList()

    assertEquals(1, step2Model.connectCalls)
    assertTrue(
      step2AtMs >= 100,
      "no handover pause before the next step connected (${step2AtMs}ms)",
    )
    assertTrue(
      step2AtMs < 5_000,
      "waited the answer bound though the answer was written (${step2AtMs}ms)",
    )
  }

  @Test
  fun runLive_sequentialStep_zeroHandoverDelaySkipsPause() = runTest {
    val step2AtMs = runSequentialStepWithHandoverDelay(Duration.ZERO)

    assertThat(step2AtMs).isEqualTo(0L)
  }

  @Test
  fun runLive_sequentialStep_customHandoverDelayWaitsConfiguredDuration() = runTest {
    val step2AtMs = runSequentialStepWithHandoverDelay(250.milliseconds)

    assertThat(step2AtMs).isEqualTo(250L)
  }

  private suspend fun TestScope.runSequentialStepWithHandoverDelay(handoverDelay: Duration): Long {
    var step2AtMs = -1L
    val step1Model = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc1")))
    val step2Model =
      RecordingLiveModel(
        RecordingLiveConnection(taskCompletedTurn("tc2")),
        onConnect = { step2AtMs = testScheduler.currentTime },
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )
    val runConfig = RunConfig(live = LiveRunConfig(handoverDelay = handoverDelay))

    sequence.runLive(liveContextFor(sequence, runConfig = runConfig)).toList()

    assertThat(step2Model.connectCalls).isEqualTo(1)
    return step2AtMs
  }

  @Test
  fun runLive_sequentialStepEndsOnTaskCompleted_stopsItsStreamsBeforeTheNextStep(): Unit =
    runBlocking {
      val tick = mapOf("result" to "tick")
      val stopped = stoppedAnswer("ticker")
      val ticker =
        DummyTool(name = "ticker") { _, _ ->
          flow {
            while (true) {
              emit("tick")
              delay(20.milliseconds)
            }
          }
        }
      val step1Model =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse("ticker", id = "c1")),
            AwaitSent("the first tick") { it.answers("c1", tick) },
            Respond(taskCompletedCall("tc1")),
          )
        )
      val step2Model = DummyLiveModel(listOf(EndStream))
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(
              LlmAgent(
                name = "step1",
                description = "A sequential step.",
                model = step1Model,
                tools = listOf(ticker),
              ),
              LlmAgent(name = "step2", description = "A sequential step.", model = step2Model),
            ),
        )
      val runner = InMemoryRunner(agent = sequence)

      val unused = runner.runLive("u", "s", LiveRequestQueue()).toList()

      step1Model.connections.forEach { it.assertAllWaitsMet() }
      val step1Sent = step1Model.connections.single().sent
      val completedAt = step1Sent.indexOfFirst { message ->
        (message as? ContentInput)?.content?.parts?.any {
          it.functionResponse?.name == "task_completed"
        } == true
      }
      assertTrue(completedAt >= 0, "the task_completed answer never reached the connection")
      // Like the step's other calls, its streams run through the closing pause before they stop.
      assertTrue(
        step1Sent.drop(completedAt + 1).any { it.answers("c1", tick) },
        "the stream stopped before the step's closing pause",
      )
      assertTrue(
        step2Model.connections
          .flatMap { it.sent }
          .none { message ->
            (message as? ContentInput)?.content?.parts?.any { it.functionResponse?.id == "c1" } ==
              true
          },
        "the next step heard the previous step's stream",
      )
      val records =
        runner.sessionService
          .getSession(SessionKey(runner.appName, "u", "s"))
          ?.events
          .orEmpty()
          .flatMap { it.functionResponses() }
          .filter { it.id == "c1" && it.response == stopped }
      assertEquals(1, records.size)
    }

  @Test
  fun runLive_sequentialStep_taskCompletedAmongParallelCalls_endsTheStep() = runTest {
    val queue = LiveRequestQueue()
    val otherTool = DummyTool("other", onRun = { _, _ -> mapOf("ok" to true) })
    // Never closes on its own, so only task_completed, the second answer, can end the step.
    val step1Conn =
      ScriptedConn("s1") {
        emit(
          modelParallelFunctionCallsResponse(
            FunctionCall("other", id = "o1"),
            FunctionCall("task_completed", id = "tc1"),
          )
        )
        it.closed.await()
      }
    val step2Model = RecordingLiveModel(ScriptedConn("s2") { it.closed.await() })
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents =
          listOf(
            LlmAgent(
              name = "step1",
              description = "A sequential step.",
              model = RecordingLiveModel(step1Conn),
              tools = listOf(otherTool),
            ),
            sequentialStep("step2", step2Model),
          ),
      )

    val job = launch { sequence.runLive(liveContextFor(sequence, queue)).toList() }
    advanceUntilIdle()

    assertEquals(
      "task_completed among parallel calls did not end the step",
      1,
      step2Model.connectCalls,
    )
    queue.close()
    job.join()
  }

  @Test
  fun runLive_sequentialStep_withoutATaskCompletedCall_runsUntilTheCallerCloses() = runTest {
    val queue = LiveRequestQueue()
    val connection = RecordingLiveConnection(untilClosed = true)
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", RecordingLiveModel(connection))),
      )

    val job = launch { sequence.runLive(liveContextFor(sequence, queue)).toList() }
    runCurrent()
    // No task_completed call, so the step keeps its connection open.
    assertEquals(0, connection.closeCalls)
    queue.close()
    job.join()
    assertEquals(1, connection.closeCalls)
  }

  @Test
  fun runLive_emptySequentialAgent_emitsNothing() = runBlocking {
    val sequence = SequentialAgent(name = "sequence")

    val events = sequence.runLive(liveContextFor(sequence)).toList()

    assertTrue(events.isEmpty(), "an empty SequentialAgent emitted events")
  }

  @Test
  fun runLive_transferIntoASequentialAgent_runsItsStepsThenEnds() = runTest {
    val step1Model = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc1")))
    val step2Model = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc2")))
    val sequence =
      SequentialAgent(
        name = "sequence",
        description = "Runs its steps.",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )
    val root =
      LlmAgent(
        name = "root",
        model =
          RecordingLiveModel(
            ScriptedConn("root") {
              emit(modelTransferToAgentResponse("sequence"))
              it.closed.await()
            }
          ),
        subAgents = listOf(sequence),
      )

    root.runLive(liveContextFor(root)).toList()

    assertEquals(1, step1Model.connectCalls)
    assertEquals(1, step2Model.connectCalls)
  }

  @Test
  fun runLive_nestedSequentialAgent_runsTheInnerSteps() = runTest {
    val outerStepModel = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc-out")))
    val innerStepModel = RecordingLiveModel(RecordingLiveConnection(taskCompletedTurn("tc-in")))
    val inner =
      SequentialAgent(
        name = "inner",
        subAgents = listOf(sequentialStep("inner_step", innerStepModel)),
      )
    val outer =
      SequentialAgent(
        name = "outer",
        subAgents = listOf(sequentialStep("outer_step", outerStepModel), inner),
      )

    outer.runLive(liveContextFor(outer)).toList()

    assertEquals(1, outerStepModel.connectCalls)
    assertEquals(1, innerStepModel.connectCalls)
  }

  @Test
  fun runLive_callerHangsUpMidSequence_opensNoFurtherConnection() = runBlocking {
    val queue = LiveRequestQueue()
    // step1 never signals completion; it ends only when the caller closes the queue.
    val step1Model =
      RecordingLiveModel(RecordingLiveConnection(untilClosed = true), onConnect = { queue.close() })
    val step2Model = RecordingLiveModel(RecordingLiveConnection(untilClosed = true))
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertEquals(1, step1Model.connectCalls)
    assertEquals("a later step opened after the caller hung up", 0, step2Model.connectCalls)
  }

  @Test
  fun runLive_callerSendsAndHangsUpBeforeTheRun_firstStepStillSendsTheInput() = runBlocking {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    queue.close()
    val step1Connection = RecordingLiveConnection(untilClosed = true)
    val step1Model = RecordingLiveModel(step1Connection)
    val step2Model = RecordingLiveModel(RecordingLiveConnection(untilClosed = true))
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    // Like a bare LlmAgent, the first step drains what the caller sent before hanging up.
    assertEquals(listOf("hi"), step1Connection.sentTexts())
    assertEquals("a later step opened after the caller hung up", 0, step2Model.connectCalls)
  }

  @Test
  fun runLive_dropDuringAStepWithAHandle_resumesTheSameStep() = runTest {
    val queue = LiveRequestQueue()
    val step1First =
      ScriptedConn("s1a") {
        emit(handleUpdate("h-1"))
        throw connectionDrop()
      }
    val step1Second =
      ScriptedConn("s1b") {
        emit(taskCompletedCall("tc1"))
        it.closed.await()
      }
    val step1Model = RecordingLiveModel(step1First, step1Second)
    val step2Model =
      RecordingLiveModel(
        ScriptedConn("s2") {
          emit(taskCompletedCall("tc2"))
          queue.close()
          it.closed.await()
        }
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertEquals(
      "the dropped step did not resume on its own connection",
      2,
      step1Model.connectCalls,
    )
    assertEquals(1, step2Model.connectCalls)
  }

  @Test
  fun runLive_dropWhileWritingTheTaskCompletedAnswer_stillCompletesTheStep() = runTest {
    // With no handle, a drop while writing the answer still ends the step; the next step runs.
    val (_, step2Connects) = dropWhileWritingTheTaskCompletedAnswer(withHandle = false)

    assertEquals(1, step2Connects)
  }

  @Test
  fun runLive_dropWritingTaskCompletedWithAHandle_completesWithoutResuming() = runTest {
    // With a handle, a recorded task_completed still ends the step instead of resuming it.
    val (step1Connects, step2Connects) = dropWhileWritingTheTaskCompletedAnswer(withHandle = true)

    assertEquals("the step resumed instead of completing on task_completed", 1, step1Connects)
    assertEquals(1, step2Connects)
  }

  /**
   * Runs a sequence whose step1 drops while writing its `task_completed` answer; returns step1's
   * and step2's connect counts.
   */
  private suspend fun dropWhileWritingTheTaskCompletedAnswer(withHandle: Boolean): Pair<Int, Int> {
    val queue = LiveRequestQueue()
    val step1Conn =
      ScriptedConn("s1") {
        if (withHandle) emit(handleUpdate("h-1"))
        emit(taskCompletedCall("tc1"))
        it.closed.await()
      }
    step1Conn.onSendContent = { content ->
      if (content.parts.any { it.functionResponse != null }) {
        throw connectionDrop()
      }
    }
    val step1Model = RecordingLiveModel(step1Conn)
    val step2Model =
      RecordingLiveModel(
        ScriptedConn("s2") {
          emit(taskCompletedCall("tc2"))
          queue.close()
          it.closed.await()
        }
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    return step1Model.connectCalls to step2Model.connectCalls
  }

  /** How many of [events] carry the `task_completed` answer. */
  private fun taskCompletedAnswers(events: List<Event>): Int = events.count { e ->
    e.functionResponses().any { it.name == "task_completed" }
  }

  @Test
  fun runLive_dropBeforeTheTaskCompletedEventReachesTheCaller_deliversItOnceAndEndsTheStep() =
    runTest {
      // The caller is busy with a blocked reply when the drop lands, so the answer event waits.
      val queue = LiveRequestQueue()
      val callerBusy = CompletableDeferred<Unit>()
      val step1Conn =
        ScriptedConn("s1") {
          emitAll(
            channelFlow {
              send(handleUpdate("h-1"))
              send(taskCompletedCall("tc1"))
              callerBusy.await()
              delay(60)
              throw connectionDrop()
            }
          )
        }
      val step1Model =
        RecordingLiveModel(step1Conn, ScriptedConn("s1-resumed") { it.closed.await() }) { n ->
          if (n == 2) queue.close()
        }
      val step2Model =
        RecordingLiveModel(ScriptedConn("s2") { it.closed.await() }, onConnect = { queue.close() })
      val blockTypedHi = BeforeModelCallback { _, request ->
        val typedHi = request.contents.any { c -> c.parts.any { it.text == "hi" } }
        if (typedHi) CallbackChoice.Break(LlmResponse(content = modelMessage("no")))
        else CallbackChoice.Continue(request)
      }
      val step1 =
        LlmAgent(
          name = "step1",
          description = "s",
          model = step1Model,
          beforeModelCallbacks = listOf(blockTypedHi),
          // Holds the tool, so the sender's blocked reply reaches the caller before the answer.
          beforeToolCallbacks =
            listOf(
              BeforeToolCallback { _, _, args ->
                delay(50)
                CallbackChoice.Continue(args)
              }
            ),
        )
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents = listOf(step1, sequentialStep("step2", step2Model)),
        )

      val events = mutableListOf<Event>()
      sequence.runLive(liveContextFor(sequence, queue)).collect { event ->
        events += event
        if (event.content?.parts.orEmpty().any { it.functionCall != null }) {
          queue.sendContent(userMessage("hi"))
        }
        if (event.content?.parts.orEmpty().any { it.text == "no" }) {
          callerBusy.complete(Unit)
          delay(100)
        }
      }

      assertEquals(1 to 1, step1Model.connectCalls to step2Model.connectCalls)
      assertEquals(1, taskCompletedAnswers(events))
    }

  /** A `task_completed` call in the same response as the caller's finished speech. */
  private fun taskCompletedWithHeardInput(): LlmResponse =
    taskCompletedCall("tc1").copy(inputTranscription = Transcription(text = "hi", finished = true))

  @Test
  fun runLive_dropBeforeTheTaskCompletedIsRecorded_stillEndsTheStep() = runTest {
    val (_, step2Connects, answers) = dropBeforeTheTaskCompletedIsRecorded(withHandle = false)

    assertEquals(1, step2Connects)
    assertEquals(1, answers)
  }

  @Test
  fun runLive_dropBeforeTheTaskCompletedIsRecordedWithAHandle_endsTheStepWithoutResuming() =
    runTest {
      val (step1Connects, step2Connects, answers) =
        dropBeforeTheTaskCompletedIsRecorded(withHandle = true)

      assertEquals(1 to 1, step1Connects to step2Connects)
      assertEquals(1, answers)
    }

  /**
   * Runs a sequence whose step1's answer write drops while the same response's input is still
   * screened; returns the two steps' connects and how many `task_completed` answers were emitted.
   */
  private suspend fun dropBeforeTheTaskCompletedIsRecorded(
    withHandle: Boolean
  ): Triple<Int, Int, Int> {
    val queue = LiveRequestQueue()
    val first =
      ScriptedConn("s1a") {
        if (withHandle) emit(handleUpdate("h-1"))
        emit(taskCompletedWithHeardInput())
        it.closed.await()
      }
    first.onSendContent = { content ->
      if (content.parts.any { it.functionResponse != null }) {
        throw connectionDrop()
      }
    }
    // A resume hangs up, so a step that resumes instead of ending runs no next step.
    val step1Model =
      RecordingLiveModel(first, ScriptedConn("s1b") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val step2Model =
      RecordingLiveModel(ScriptedConn("s2") { it.closed.await() }, onConnect = { queue.close() })
    val step1 =
      LlmAgent(
        name = "step1",
        description = "s",
        model = step1Model,
        beforeModelCallbacks = listOf(slowScreening()),
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(step1, sequentialStep("step2", step2Model)),
      )

    val events = sequence.runLive(liveContextFor(sequence, queue)).toList()

    return Triple(step1Model.connectCalls, step2Model.connectCalls, taskCompletedAnswers(events))
  }

  @Test
  fun runLive_stepTransferringToItsOwnSubAgent_doesNotOfferTheSubAgentTaskCompleted() = runTest {
    val queue = LiveRequestQueue()
    val childModel =
      RecordingLiveModel(
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
          queue.close()
          it.closed.await()
        }
      )
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val step1 =
      LlmAgent(
        name = "step1",
        description = "s",
        model =
          RecordingLiveModel(
            ScriptedConn("s1") {
              emit(modelTransferToAgentResponse("child"))
              it.closed.await()
            }
          ),
        subAgents = listOf(child),
      )
    val sequence = SequentialAgent(name = "sequence", subAgents = listOf(step1))

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertEquals(1, childModel.connectCalls)
    assertTrue(
      "task_completed" !in offeredToolNames(childModel),
      "a transfer target of a step must not be offered task_completed",
    )
  }

  @Test
  fun runLive_transferAndTaskCompletedInOneResponse_transfersThenEndsTheStep() = runTest {
    val order = mutableListOf<String>()
    // Ends on its own after one turn, so the sequence can go on once the transfer is over.
    val childConn =
      ScriptedConn("child") { emit(LlmResponse(content = modelMessage("hi"), turnComplete = true)) }
    childConn.onClose = { order += "child closed" }
    val childModel = RecordingLiveModel(childConn, onConnect = { order += "child" })
    val child = LlmAgent(name = "child", description = "c", model = childModel)
    val step1Conn =
      ScriptedConn("s1") {
        emit(
          LlmResponse(
            content =
              Content(
                Role.MODEL,
                listOf(
                  transferToAgentCallPart("child"),
                  Part(functionCall = FunctionCall("task_completed", id = "tc1")),
                ),
              )
          )
        )
        it.closed.await()
      }
    val step1 =
      LlmAgent(
        name = "step1",
        description = "s",
        model = RecordingLiveModel(step1Conn),
        subAgents = listOf(child),
      )
    val step2Model =
      RecordingLiveModel(
        RecordingLiveConnection(taskCompletedTurn("tc2")),
        onConnect = { order += "step2" },
      )
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(step1, sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence)).toList()

    // The task_completed never replaces the transfer, and step1 ends only once the target has.
    assertEquals(listOf("child", "child closed", "step2"), order)
  }

  @Test
  fun runLive_callbackTransferAndTaskCompletedOnSeparateEvents_transfersThenEndsTheStep() =
    runTest {
      val order = mutableListOf<String>()
      val childConn =
        ScriptedConn("child") {
          emit(LlmResponse(content = modelMessage("hi"), turnComplete = true))
        }
      childConn.onClose = { order += "child closed" }
      val childModel = RecordingLiveModel(childConn, onConnect = { order += "child" })
      val child = LlmAgent(name = "child", description = "c", model = childModel)
      // The words run the after-model callback, so the transfer and the answer are separate events.
      val step1Conn =
        ScriptedConn("s1") {
          emit(
            taskCompletedCall("tc1")
              .copy(outputTranscription = Transcription(text = "Over to you", finished = false))
          )
          it.closed.await()
        }
      val step1 =
        LlmAgent(
          name = "step1",
          description = "s",
          model = RecordingLiveModel(step1Conn),
          subAgents = listOf(child),
          afterModelCallbacks =
            listOf(
              AfterModelCallback { ctx, response ->
                ctx.actions.transferToAgent = "child"
                response
              }
            ),
        )
      val step2Model =
        RecordingLiveModel(
          RecordingLiveConnection(taskCompletedTurn("tc2")),
          onConnect = { order += "step2" },
        )
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents = listOf(step1, sequentialStep("step2", step2Model)),
        )

      sequence.runLive(liveContextFor(sequence)).toList()

      assertEquals(listOf("child", "child closed", "step2"), order)
    }

  @Test
  fun runLive_hangUpDuringTheCompletionPause_opensNoNextStep() = runBlocking {
    val queue = LiveRequestQueue()
    val step1Conn =
      ScriptedConn("s1") {
        emit(taskCompletedCall("tc1"))
        it.closed.await()
      }
    // The caller hangs up once the answer is written, i.e. during the 100 ms completion pause.
    step1Conn.onSendContent = { content ->
      if (content.parts.any { it.functionResponse != null }) queue.close()
    }
    val step1Model = RecordingLiveModel(step1Conn)
    val step2Model = RecordingLiveModel(ScriptedConn("s2") { it.closed.await() })
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertEquals(1, step1Model.connectCalls)
    assertEquals("a next step opened after a hang-up during the pause", 0, step2Model.connectCalls)
  }

  @Test
  fun runLive_unfinishedSpeechBeforeTaskCompleted_storedAsOneFinishedTranscriptionBeforeTheCall() =
    runTest {
      // Gemini 3.x audio sends the words, the call, then the finished marker: store words first.
      val queue = LiveRequestQueue()
      val step1Conn =
        ScriptedConn("s1") {
          emit(inputTranscription("Can you ", finished = false))
          emit(inputTranscription("finish up?", finished = false))
          emit(taskCompletedCall("tc1"))
          it.closed.await()
        }
      val step2Conn =
        ScriptedConn("s2") {
          emit(taskCompletedCall("tc2"))
          queue.close()
          it.closed.await()
        }
      val step1Model = RecordingLiveModel(step1Conn)
      val step2Model = RecordingLiveModel(step2Conn)
      val sequence =
        SequentialAgent(
          name = "sequence",
          subAgents =
            listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
        )

      val events = sequence.runLive(liveContextFor(sequence, queue)).toList()

      val finished = events.filter { it.inputTranscription?.finished == true }
      assertEquals(listOf("Can you finish up?"), finished.map { it.inputTranscription?.text })
      assertEquals("user", finished.single().author)
      assertEquals(false, finished.single().partial)
      // Before the task_completed call event, so the next step reads it as the question.
      val callIndex = events.indexOfFirst { e ->
        e.content?.parts.orEmpty().any { it.functionCall?.name == "task_completed" }
      }
      assertTrue(callIndex >= 0, "no task_completed call event was emitted")
      assertTrue(events.indexOf(finished.single()) < callIndex)
      assertEquals(1, step2Model.connectCalls)
    }

  @Test
  fun runLive_taskCompletedAfterFinishedSpeech_addsNoSecondTranscription() = runTest {
    // When the connection sends its own finished copy, the words are not stored a second time.
    val queue = LiveRequestQueue()
    val step1Conn =
      ScriptedConn("s1") {
        emit(inputTranscription("Can you finish up?", finished = false))
        emit(inputTranscription("Can you finish up?", finished = true))
        emit(taskCompletedCall("tc1"))
        it.closed.await()
      }
    val step2Model =
      RecordingLiveModel(
        ScriptedConn("s2") {
          emit(taskCompletedCall("tc2"))
          queue.close()
          it.closed.await()
        }
      )
    val step1Model = RecordingLiveModel(step1Conn)
    val sequence =
      SequentialAgent(
        name = "sequence",
        subAgents = listOf(sequentialStep("step1", step1Model), sequentialStep("step2", step2Model)),
      )

    val events = sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertEquals(1, events.count { it.inputTranscription?.finished == true })
    assertEquals(1, step2Model.connectCalls)
  }

  @Test
  fun runLive_sequentialStepWithASingleBypassingSearchTool_swapsItForTheAgentTool() = runTest {
    // task_completed is a second tool, so an opted-in search tool becomes the agent-tool form.
    val queue = LiveRequestQueue()
    val step1Model =
      RecordingLiveModel(
        ScriptedConn("s1") {
          emit(taskCompletedCall("tc1"))
          queue.close()
          it.closed.await()
        }
      )
    val step1 =
      LlmAgent(
        name = "step1",
        description = "s",
        model = step1Model,
        tools = listOf(GoogleSearchTool(bypassMultiToolsLimit = true)),
      )
    val sequence = SequentialAgent(name = "sequence", subAgents = listOf(step1))

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertTrue(
      "google_search_agent" in offeredToolNames(step1Model),
      "the search tool was not swapped despite the injected task_completed tool",
    )
  }

  @Test
  fun runLive_unfinishedSpeechBlockedBeforeTaskCompleted_restartsWithoutCompleting() = runTest {
    // A blocked question restarts the step before the call, so the next step never runs.
    val queue = LiveRequestQueue()
    val step1Conn =
      ScriptedConn("s1") {
        emit(inputTranscription("hi", finished = false))
        emit(taskCompletedCall("tc1"))
        it.closed.await()
      }
    val step1Model =
      RecordingLiveModel(step1Conn, ScriptedConn("s1-restart") { it.closed.await() }) { n ->
        if (n == 2) queue.close()
      }
    val step2Model = RecordingLiveModel(ScriptedConn("s2") { it.closed.await() })
    val step1 =
      LlmAgent(
        name = "step1",
        description = "s",
        model = step1Model,
        beforeModelCallbacks = listOf(slowScreening(block = true)),
      )
    val step2 = sequentialStep("step2", step2Model)
    val sequence = SequentialAgent(name = "sequence", subAgents = listOf(step1, step2))

    sequence.runLive(liveContextFor(sequence, queue)).toList()

    assertEquals("the blocked step did not restart", 2, step1Model.connectCalls)
    assertEquals("a later step ran though the step never completed", 0, step2Model.connectCalls)
  }

  @Test
  fun runLive_transferToALoopAgent_failsWithoutRunningIt() = runTest {
    // A LoopAgent has no live run (nor in ADK Python), so it is not an allowed live target.
    // The live sibling is there so transfer_to_agent is offered at all.
    val stepModel = RecordingLiveModel(RecordingLiveConnection(untilClosed = true))
    val liveSib =
      LlmAgent(
        name = "live_sib",
        description = "s",
        model = RecordingLiveModel(RecordingLiveConnection(untilClosed = true)),
      )
    val workflow =
      LoopAgent(
        name = "workflow",
        subAgents = listOf(LlmAgent(name = "step", description = "s", model = stepModel)),
      )
    val root =
      LlmAgent(
        name = "root",
        model =
          RecordingLiveModel(
            ScriptedConn("root") {
              emit(modelTransferToAgentResponse("workflow"))
              it.closed.await()
            }
          ),
        subAgents = listOf(liveSib, workflow),
      )

    val failure =
      assertFailsWith<IllegalArgumentException> { root.runLive(liveContextFor(root)).toList() }

    assertEquals(0, stepModel.connectCalls)
    assertEquals("Agent 'root' is not allowed to transfer to the requested agent.", failure.message)
  }

  @Test
  fun runLive_goAwayWithNoHandleWhileAWriteDrops_continuesInAFreshSession() = runTest {
    // A handle-less go-away restarts fresh even when a concurrent write drops the old connection.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val gate = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        gate.complete(Unit)
        emit(goAway())
      }
    first.onSendContent = {
      gate.await()
      throw connectionDrop()
    }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("fresh"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    val events = agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "fresh" })
  }

  @Test
  fun runLive_writeFailsBeforeTheReceiveReportsTheDrop_resumesAndResendsTheRequest() = runTest {
    // A write failure before the receive side drops still replays the request on resume.
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "write-before-drop")
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val sendFailed = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        sendFailed.await()
        throw connectionDrop()
      }
    first.onSendContent = {
      sendFailed.complete(Unit)
      throw kotlinx.coroutines.channels.ClosedSendChannelException("socket closed")
    }
    val resent = CompletableDeferred<Unit>()
    val secondSent = mutableListOf<String>()
    val second =
      ScriptedConn("c1") {
        resent.await()
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendContent = { content ->
      secondSent += content.parts.mapNotNull { it.text }
      resent.complete(Unit)
    }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    assertEquals(2, model.connectCalls)
    assertEquals(listOf("hello"), secondSent)
    assertEquals(
      1,
      checkNotNull(sessionService.getSession(key)).events.count { it.author == Role.USER },
    )
  }

  @Test
  fun runLive_writeFailsAfterAGoAway_continuesInAFreshSession() = runTest {
    // A plain write failure after a handleless go-away restarts fresh rather than failing the run.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val gate = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        gate.complete(Unit)
        emit(goAway())
      }
    first.onSendContent = {
      gate.await()
      throw kotlinx.coroutines.channels.ClosedSendChannelException("socket closed")
    }
    val second =
      ScriptedConn("c1") {
        emit(LlmResponse(content = modelMessage("fresh"), turnComplete = true))
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
  }

  @Test
  fun runLive_writeFailsOnAnOpenConnection_failsTheRunWithTheWriteError() = runTest {
    // A write failure while the receive side stays open fails the run after the teardown timeout.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val first = ScriptedConn("c0") { it.closed.await() }
    first.onSendContent = { throw IllegalStateException("bad frame") }
    val model = RecordingLiveModel(first)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      runCatching { agent.runLive(liveContextFor(agent, queue)).toList() }.exceptionOrNull()

    assertTrue(failure is IllegalStateException && failure.message == "bad frame")
    assertTrue(
      testScheduler.currentTime >= 10_000,
      "did not wait the teardown bound before failing",
    )
    assertEquals(1, first.closeCalls)
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_writeFailsOnAnOpenConnectionWithAHandle_failsTheRunWithTheWriteError() = runTest {
    // The connection outlived the failed write, so a handle cannot help.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val handleStored = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        handleStored.complete(Unit)
        it.closed.await()
      }
    first.onSendContent = {
      // Fail only once the handle is held, so the no-handle path cannot explain the failure.
      handleStored.await()
      throw IllegalStateException("bad frame")
    }
    val model = RecordingLiveModel(first)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      runCatching { agent.runLive(liveContextFor(agent, queue)).toList() }.exceptionOrNull()

    assertTrue(failure is IllegalStateException && failure.message == "bad frame")
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_storedTurnWriteFailsBeforeACleanClose_failsTheRunWithTheWriteError() = runTest {
    // The session holds a turn the model never got, and a clean close cannot resume it.
    val sessionService = InMemorySessionService()
    val session = sessionService.createSession(SessionKey("app", "user", "stored-turn"))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val sendFailed = CompletableDeferred<Unit>()
    val first = ScriptedConn("c0") { sendFailed.await() }
    first.onSendContent = {
      sendFailed.complete(Unit)
      throw IllegalStateException("bad frame")
    }
    val model = RecordingLiveModel(first)
    val agent = LlmAgent(name = "live_agent", model = model)

    val failure =
      runCatching {
          agent
            .runLive(
              liveContextFor(agent, queue, session = session, sessionService = sessionService)
            )
            .toList()
        }
        .exceptionOrNull()

    assertTrue(failure is IllegalStateException && failure.message == "bad frame")
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_unstoredTurnWriteFailsBeforeACleanClose_endsTheRunNormally() = runTest {
    // Without a session service the turn is never stored, so a failed write is dropped, not raised.
    LiveRequestQueue().use { queue ->
      queue.sendContent(userMessage("hello"))
      val sendFailed = CompletableDeferred<Unit>()
      val first = ScriptedConn("c0") { sendFailed.await() }
      first.onSendContent = {
        sendFailed.complete(Unit)
        throw IllegalStateException("bad frame")
      }
      val model = RecordingLiveModel(first)
      val agent = LlmAgent(name = "live_agent", model = model)

      val failure =
        runCatching { agent.runLive(liveContextFor(agent, queue)).toList() }.exceptionOrNull()

      assertThat(failure).isNull()
      assertThat(model.connectCalls).isEqualTo(1)
    }
  }

  @Test
  fun runLive_audioWriteFailsBeforeACleanClose_endsTheRunNormally() = runTest {
    // An audio frame is never stored, so a clean close with no handle ends normally, as in Python.
    val sessionService = InMemorySessionService()
    val session = sessionService.createSession(SessionKey("app", "user", "audio-frame"))
    val queue = LiveRequestQueue()
    queue.sendRealtime(RealtimeInput.Audio(Blob(mimeType = "audio/pcm", data = ByteArray(64))))
    val sendFailed = CompletableDeferred<Unit>()
    val first = ScriptedConn("c0") { sendFailed.await() }
    first.onSendRealtime = {
      sendFailed.complete(Unit)
      throw kotlinx.coroutines.channels.ClosedSendChannelException("socket closed")
    }
    val model = RecordingLiveModel(first)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent
      .runLive(liveContextFor(agent, queue, session = session, sessionService = sessionService))
      .toList()

    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_writeFailsThenTheServerClosesWithAHandle_resumesAndResendsTheRequest() = runTest {
    // A clean close with a handle reconnects, so the failed write is replayed, not raised.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val sendFailed = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        sendFailed.await()
      }
    first.onSendContent = {
      sendFailed.complete(Unit)
      throw kotlinx.coroutines.channels.ClosedSendChannelException("socket closed")
    }
    val resent = CompletableDeferred<Unit>()
    val secondSent = mutableListOf<String>()
    val second =
      ScriptedConn("c1") {
        resent.await()
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendContent = { content ->
      secondSent += content.parts.mapNotNull { it.text }
      resent.complete(Unit)
    }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(2, model.connectCalls)
    assertEquals(listOf("hello"), secondSent)
  }

  @Test
  fun runLive_receiveDropsWhileTheCallerHandlesABlockedReply_deliversItAndResumes() = runTest {
    // A receive-side drop while the caller handles the refusal must not turn into a caller failure.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("blocked"))
    val refusal = modelMessage("not allowed")
    val handling = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        handling.await()
        throw connectionDrop()
      }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    val model = RecordingLiveModel(first, second)
    val agent =
      LlmAgent(
        name = "live_agent",
        model = model,
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { _, request ->
              if (request.contents.single().parts.single().text == "blocked") {
                CallbackChoice.Break(LlmResponse(content = refusal))
              } else {
                CallbackChoice.Continue(request)
              }
            }
          ),
      )
    var refusals = 0

    agent.runLive(liveContextFor(agent, queue)).collect { event ->
      if (event.content == refusal) {
        handling.complete(Unit)
        // Still handling the refusal while the receive side drops.
        delay(100)
        refusals++
      }
    }

    assertEquals(1, refusals)
    assertEquals(2, model.connectCalls)
  }

  @Test
  fun runLive_dropWhileTheCallerHandlesAnEvent_deliversItAndResumes() = runTest {
    // A drop must not cancel the event the caller is still handling, or the run cannot resume.
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hello"))
    val handling = CompletableDeferred<Unit>()
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        emit(LlmResponse(content = modelMessage("hi")))
        it.closed.await()
      }
    first.onSendContent = {
      handling.await()
      throw connectionDrop()
    }
    val resent = CompletableDeferred<Unit>()
    val secondSent = mutableListOf<String>()
    val second =
      ScriptedConn("c1") {
        resent.await()
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendContent = { content ->
      secondSent += content.parts.mapNotNull { it.text }
      resent.complete(Unit)
    }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)
    val handled = mutableListOf<String>()

    agent.runLive(liveContextFor(agent, queue)).collect { event ->
      val text = event.content?.parts?.firstNotNullOfOrNull { it.text } ?: return@collect
      if (text == "hi") {
        handling.complete(Unit)
        // Still handling "hi" while the write drops.
        delay(100)
      }
      handled += text
    }

    assertEquals(listOf("hi"), handled)
    assertEquals(2, model.connectCalls)
    assertEquals(listOf("hello"), secondSent)
  }

  @Test
  fun runLive_callersEmptyResumptionHandle_stillSeedsTheHistory() = runBlocking {
    // An empty handle names no session to resume, so the run starts fresh and sends history.
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)
    val runConfig =
      RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "")))

    agent
      .runLive(liveContextFor(agent, session = sessionWithEarlierMessage(), runConfig = runConfig))
      .toList()

    assertEquals(1, connection.sendHistoryCalls)
  }

  @Test
  fun runLive_partialContent_isNotRecordedInTheSession() = runBlocking {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "partial")
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("half"), partial = true)
    queue.close()

    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    assertEquals(listOf("half"), connection.sentTexts())
    assertEquals(
      0,
      checkNotNull(sessionService.getSession(key)).events.count { it.author == Role.USER },
    )
  }

  @Test
  fun runLive_toolAnswerFromTheCaller_isNotRecordedAsAUserTurn() = runBlocking {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "tool-answer")
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendContent(
      Content(
        parts =
          listOf(
            Part(functionResponse = FunctionResponse(name = "f", response = mapOf("r" to "ok")))
          )
      )
    )
    queue.close()

    agent
      .runLive(
        liveContextFor(
          agent,
          queue,
          session = sessionService.createSession(key),
          sessionService = sessionService,
        )
      )
      .toList()

    assertEquals(1, connection.sentContent.size)
    assertEquals(
      0,
      checkNotNull(sessionService.getSession(key)).events.count { it.author == Role.USER },
    )
  }

  @Test
  fun runLive_wrappedDropAfterTheOpen_isNotRetried() = runTest {
    // Only a failed open wraps its cause; a wrapped drop from a live connection is not a drop.
    val first =
      ScriptedConn("c0") {
        emit(handleUpdate("h-1"))
        throw IllegalStateException("wrapped", connectionDrop())
      }
    val second = ScriptedConn("c1") { it.closed.await() }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    assertFailsWith<IllegalStateException> { agent.runLive(liveContextFor(agent)).toList() }
    assertEquals(1, model.connectCalls)
  }

  @Test
  fun runLive_openCancelledWithADropCause_isNotRetried() = runBlocking {
    // A cancellation that carries a drop as its cause is still a cancellation, never a retry.
    val queue = LiveRequestQueue()
    val second = ScriptedConn("c1") { it.closed.await() }
    var connects = 0
    val model =
      object : Model {
        override val name = "live-model"

        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          if (connects == 1) {
            throw kotlinx.coroutines.CancellationException("open cancelled").apply {
              initCause(connectionDrop())
            }
          }
          // Reached only by a retry; closing the queue lets that run end on its own.
          queue.close()
          return second
        }

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {}
      }
    val agent = LlmAgent(name = "live_agent", model = model)
    val runConfig =
      RunConfig(live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1")))

    val outcome = runCatching {
      agent.runLive(liveContextFor(agent, queue, runConfig = runConfig)).toList()
    }

    assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    assertEquals(1, connects)
  }

  @Test
  fun runLive_dropWhileARealtimeInputsStateIsStored_sendsItOnTheResumedConnection() = runTest {
    val committed = CompletableDeferred<Unit>()
    val sessionService = CommitThenYieldSessionService({ it.author == Role.USER }, committed)
    val key = SessionKey("app", "user", "replay-realtime")
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(RealtimeInput.ActivityStart, stateDelta = mapOf("k" to "v")))
    var firstSent = 0
    var secondSent = 0
    val first =
      ScriptedConn("c0") {
        committed.await()
        throw connectionDrop()
      }
    first.onSendRealtime = { firstSent++ }
    val second =
      ScriptedConn("c1") {
        emit(turnComplete())
        queue.close()
        it.closed.await()
      }
    second.onSendRealtime = { secondSent++ }
    val agent = LlmAgent(name = "live_agent", model = RecordingLiveModel(first, second))
    val context =
      liveContextFor(
        agent,
        queue,
        session = sessionService.createSession(key),
        sessionService = sessionService,
        runConfig =
          RunConfig(
            live = LiveRunConfig(sessionResumption = SessionResumptionConfig(handle = "h-1"))
          ),
      )

    agent.runLive(context).toList()

    // The cancelled sender stops before writing to the dropped c0; the resumed c1 gets the input.
    assertEquals(0, firstSent)
    assertEquals(1, secondSent)
    assertEquals(
      1,
      checkNotNull(sessionService.getSession(key)).events.count { it.author == Role.USER },
    )
  }

  @Test
  fun runLive_goAwayAfterTheCallerHungUpAndEverythingWasSent_endsTheRun() = runTest {
    // The caller closed and the sender drained the queue, so a late go-away has nothing to resume.
    val queue = LiveRequestQueue()
    queue.close()
    val first =
      ScriptedConn("c0") {
        it.closed.await()
        emit(goAway())
      }
    val second = ScriptedConn("c1") { it.closed.await() }
    val model = RecordingLiveModel(first, second)
    val agent = LlmAgent(name = "live_agent", model = model)

    agent.runLive(liveContextFor(agent, queue)).toList()

    assertEquals(1, model.connectCalls)
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun runLive_scopedContextOutsideANode_storesUserEventsWithoutAScope() = runBlocking {
    // Only a workflow node scopes the user's turns, as only its node runner scopes the model's.
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "scope")
    val agent = liveAgent(RecordingLiveConnection(listOf(turnComplete())))
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    queue.close()
    val context =
      InvocationContext(
          agent = agent,
          session = sessionService.createSession(key),
          sessionService = sessionService,
          frameworkData = ContextFrameworkData(isolationScope = "paused-task"),
        )
        .apply { openLiveRun(queue) }

    agent.runLive(context).toList()

    val userEvents =
      checkNotNull(sessionService.getSession(key)).events.filter { it.author == Role.USER }
    assertEquals(listOf<String?>(null), userEvents.map { it.isolationScope })
  }

  @Test
  fun runLive_contextOnABranch_storesUserEventsWithoutABranch() = runBlocking {
    // Live user events carry no branch, as ADK Python's live user events do not.
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "branch")
    val connection = RecordingLiveConnection(listOf(turnComplete()))
    val agent = liveAgent(connection)
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("hi"))
    queue.send(LiveRequest(stateDelta = mapOf("k" to "v")))
    queue.close()
    val context =
      InvocationContext(
          agent = agent,
          session = sessionService.createSession(key),
          sessionService = sessionService,
          branch = "root.child",
        )
        .apply { openLiveRun(queue) }

    agent.runLive(context).toList()

    val userEvents =
      checkNotNull(sessionService.getSession(key)).events.filter { it.author == Role.USER }
    assertEquals(2, userEvents.size)
    assertTrue(userEvents.all { it.branch == null })
  }

  private class ScriptedTurnFailure : RuntimeException("the turn failed")

  @Test
  fun runLive_writeFailsAndIsReplayed_copiesTheRequestToLiveRequestsOnce() {
    runBlocking {
      val collecting = CompletableDeferred<Unit>()
      val heard = mutableListOf<LiveRequest>()
      val listener =
        DummyTool(name = "listener") { context, _ ->
          flow<String> {
            context.liveRequests.onStart { collecting.complete(Unit) }.collect { heard += it }
          }
        }

      val isHello: (Content) -> Boolean = { content -> content.parts.any { it.text == "hello" } }
      val queue = LiveRequestQueue()
      val first =
        ScriptedConn("c0") {
          emit(handleUpdate("h-1"))
          emit(modelFunctionCallResponse("listener", id = "c1"))
          it.closed.await()
        }
      first.onSendContent = { if (isHello(it)) throw connectionDrop() }
      val second = ScriptedConn("c1") { it.closed.await() }
      second.onSendContent = { if (isHello(it)) queue.close() }

      val agent =
        LlmAgent(name = "a", model = RecordingLiveModel(first, second), tools = listOf(listener))

      withTimeout(10.seconds) {
        val run = launch { agent.runLive(liveContextFor(agent, queue)).collect {} }
        collecting.await()
        queue.sendContent(userMessage("hello"))
        run.join()
      }

      assertEquals(1, heard.count { (it.input as? ContentInput)?.content?.let(isHello) == true })
    }
  }

  @Test
  fun runAsync_toolCollectsLiveRequests_findsThemEmpty() {
    runBlocking {
      val tool = DummyTool(name = "listener") { context, _ -> context.liveRequests.toList().size }
      val model =
        DummyModel.createSequential(
          "model",
          listOf(
            modelFunctionCallResponse("listener", id = "c1"),
            LlmResponse(content = modelMessage("done")),
          ),
        )
      val agent = LlmAgent(name = "agent", model = model, tools = listOf(tool))

      val events =
        InMemoryRunner(agent = agent)
          .runAsync(userId = "u", sessionId = "s", newMessage = userMessage("run"))
          .toList()

      val answer = events.flatMap { it.functionResponses() }.single { it.id == "c1" }
      assertEquals(mapOf("result" to 0), answer.response)
    }
  }

  @Test
  fun runAsync_toolReturnsAFlow_failsTheRun() {
    runBlocking {
      val runner = InMemoryRunner(agent = flowToolAgent())

      val failure =
        assertFailsWith<IllegalStateException> {
          runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("run")).toList()
        }

      assertEquals(
        "Only a connected live run can stream a tool's Flow; return a value instead.",
        failure.message,
      )
    }
  }

  @Test
  fun runAsync_rootNodeAgentToolReturnsAFlow_failsTheRun() {
    runBlocking {
      val runner = InMemoryRunner(app = App(appName = "node_app", rootNode = flowToolAgent()))

      val failure =
        assertFailsWith<IllegalStateException> {
          runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("run")).toList()
        }

      assertEquals(
        "Only a connected live run can stream a tool's Flow; return a value instead.",
        failure.message,
      )
    }
  }

  @Test
  fun runLive_approvedFlowToolResumes_failsBeforeConnecting() {
    runBlocking {
      // A live run asks for no approval, so the one it resumes was given to an earlier turn's call.
      val log = mutableListOf<String>()
      val gated =
        object : FunctionTool("my_function", "Needs approval.", requiresConfirmation = true) {
          override fun declaration() = null

          override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            log += "tool"
            return flowOf(mapOf("rows" to 42))
          }
        }
      val model =
        RecordingLiveModel(
          RecordingLiveConnection(listOf(turnComplete())),
          onConnect = { log += "connect" },
        )
      val agent = LlmAgent(name = "LiveAgent", model = model, tools = listOf(gated))
      val session = sessionWithApprovedCall(agent.name, toolName = "my_function", callId = "orig_1")

      // The timeout keeps a hang from stalling the suite; it is not the failure this test expects.
      val failure =
        assertFailsWith<IllegalStateException> {
          withTimeout(5.seconds) {
            agent.runLive(liveContextFor(agent, session = session)).toList()
          }
        }

      assertEquals(
        "Only a connected live run can stream a tool's Flow; return a value instead.",
        failure.message,
      )
      assertEquals(listOf("tool"), log)
    }
  }

  /** A session in which [agentName]'s call [callId] to [toolName] asked for approval and got it. */
  private suspend fun sessionWithApprovedCall(
    agentName: String,
    toolName: String,
    callId: String,
  ): Session {
    val sessionService = InMemorySessionService()
    val key = SessionKey("app", "user", "live-session")
    val session = sessionService.createSession(key)
    val args = mapOf("param" to "value")
    val original =
      mapOf(
        FunctionCall.NAME_KEY to toolName,
        FunctionCall.ARGS_KEY to args,
        FunctionCall.ID_KEY to callId,
      )
    val confirm = FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME
    val history =
      listOf(
        Event(author = agentName, content = modelFunctionCall(toolName, args, id = callId)),
        Event(
          author = agentName,
          content =
            userFunctionResponse(
              toolName,
              callId,
              response = mapOf("error" to "requires confirmation"),
            ),
          actions =
            EventActions().apply {
              requestedToolConfirmations[callId] =
                ToolConfirmation(confirmed = false, hint = "please confirm")
            },
        ),
        Event(
          author = agentName,
          content =
            modelFunctionCall(
              confirm,
              mapOf(FunctionCall.ORIGINAL_FUNCTION_CALL_KEY to original),
              id = "synth_1",
            ),
        ),
        Event(
          author = Role.USER,
          content =
            userFunctionResponse(
              confirm,
              "synth_1",
              response = mapOf(ToolConfirmation.CONFIRMED_KEY to true),
            ),
        ),
      )
    for (event in history) {
      val unused = sessionService.appendEvent(session, event)
    }
    return checkNotNull(sessionService.getSession(key))
  }

  /** An agent whose model calls a tool that returns a [kotlinx.coroutines.flow.Flow]. */
  private fun flowToolAgent(): LlmAgent {
    val tool = DummyTool(name = "analyze") { _, _ -> flowOf(mapOf("rows" to 42)) }
    val model =
      DummyModel.createSequential(
        "model",
        listOf(
          modelFunctionCallResponse("analyze", id = "c1"),
          LlmResponse(content = modelMessage("done")),
        ),
      )
    return LlmAgent(name = "agent", model = model, tools = listOf(tool))
  }

  private class TeardownFailure : RuntimeException("teardown failed")
}

/** The connections a live run opens before giving up: the first plus `MAX_RECONNECT_ATTEMPTS`. */
private const val MAX_LIVE_CONNECTS = 6
