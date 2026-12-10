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

@file:OptIn(ExperimentalNodeToolApi::class)

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.ToolExecutionMode
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.awaitToolResponse
import com.google.adk.kt.testing.connectionDrop
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.nonBlockingTool
import com.google.adk.kt.testing.storedEvents
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.NodeTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.genai.kotlin.GenAiApiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What a live run left: the events the caller got, the stored session and the model's answers. */
private class LiveToolRun(
  val events: List<Event>,
  val session: Session,
  val answers: List<Map<String, Any?>?>,
)

/**
 * A live model that calls [toolName] once as `fc_1`, handing every answer it hears to [onAnswer].
 */
private fun callingModel(toolName: String, onAnswer: (Map<String, Any?>?) -> Unit = {}) =
  DummyLiveModel.perConnection(
    scripts =
      listOf(listOf(DummyLiveStep.Respond(modelFunctionCallResponse(toolName, id = "fc_1")))),
    onSend = { _, message ->
      for (part in (message as? ContentInput)?.content?.parts.orEmpty()) {
        part.functionResponse?.let { onAnswer(it.response) }
      }
    },
  )

/** A live model whose connection streams [receive] and runs [onClose] when it closes. */
private fun liveModel(
  onClose: suspend () -> Unit = {},
  receive: suspend FlowCollector<LlmResponse>.() -> Unit,
): Model =
  object : Model {
    override val name = "live"

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
      throw UnsupportedOperationException()

    override suspend fun connect(request: LlmRequest): LiveConnection =
      object : LiveConnection {
        override suspend fun sendHistory(history: List<Content>) {}

        override suspend fun sendContent(content: Content, partial: Boolean) {}

        override suspend fun sendRealtime(input: RealtimeInput) {}

        override suspend fun closeSession() = onClose()

        override fun receive(): Flow<LlmResponse> = flow(receive)
      }
  }

/** A streaming tool whose stream runs `child` and sends its output. */
private val streamingChildTool =
  DummyTool(name = "stream_child") { context, _ ->
    flow { emit(mapOf("result" to context.runNode(Emitter("child", "C")))) }
  }

/** A tool that runs `child` and answers with its output. */
private val childTool = childRunningTool { it.runNode(Emitter("child", "C")) }

private fun liveAgent(model: Model, tool: BaseTool, mode: AgentMode? = null) =
  LlmAgent(name = "agent", model = model, tools = listOf(tool), mode = mode)

/** A workflow whose only step is a chat agent on [model], which runs live. */
private fun liveWorkflow(model: Model, tool: BaseTool) =
  Workflow(name = "wf", edges = listOf(Edge(Start, liveAgent(model, tool, AgentMode.CHAT))))

/** A node that sends a partial event with each of [texts], and no output. */
private class PartialEmitter(override val name: String, private vararg val texts: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    for (text in texts) emit(Event(author = "", content = modelMessage(text), partial = true))
  }
}

/** A non-blocking tool `bg` that runs `child` in the background and answers with its output. */
private val backgroundChildTool =
  object : BaseTool("bg", "A tool.") {
    override val behavior = Behavior.NON_BLOCKING

    override fun declaration() = FunctionDeclaration(name, description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
      mapOf("result" to context.runNode(Emitter("child", "C")))
  }

/** A plugin that records how each run ended: `afterRun`, or `onRunError` with the error's class. */
private class RunEndRecorder : Plugin {
  override val name = "run_end_recorder"
  val ends = mutableListOf<String>()

  override suspend fun afterRun(invocationContext: InvocationContext) {
    ends += "afterRun"
  }

  override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
    ends += "onRunError:${error::class.simpleName}"
  }
}

/**
 * A live root agent whose connection drops, with no handle to resume from, just as its background
 * call `lookup` finishes, so the run hands the caller the call's answer and then fails.
 */
private fun runnerDroppingAfterABackgroundAnswer(plugin: Plugin): InMemoryRunner {
  val release = CompletableDeferred<Unit>()
  val finished = CompletableDeferred<Unit>()
  val lookup =
    nonBlockingTool("lookup") {
      release.await()
      finished.complete(Unit)
      "found"
    }
  val model = liveModel {
    emit(modelFunctionCallResponse("lookup", id = "c1"))
    release.complete(Unit)
    finished.await()
    throw connectionDrop()
  }
  return InMemoryRunner(
    App(appName = "live_app", rootNode = liveAgent(model, lookup), plugins = listOf(plugin))
  )
}

/**
 * A live root agent whose streaming tool runs a node that sends the partials `p1` and `p2`, and
 * whose connection drops, with no handle, once [firstSeen] completes.
 */
private fun runnerDroppingWhileANodePartialWaits(
  firstSeen: CompletableDeferred<Unit>,
  plugin: Plugin,
): InMemoryRunner {
  val tool =
    DummyTool(name = "stream_child") { context, _ ->
      flow<Any?> {
        context.runNode(PartialEmitter("two", "p1", "p2"))
        awaitCancellation()
      }
    }
  val model = liveModel {
    emit(modelFunctionCallResponse(tool.name, id = "fc_1"))
    firstSeen.await()
    throw connectionDrop()
  }
  return InMemoryRunner(
    App(appName = "live_app", rootNode = liveAgent(model, tool), plugins = listOf(plugin))
  )
}

/** A node that signals once it runs, then waits until cancelled and signals that too. */
private class BlockingChild(
  val started: CompletableDeferred<Unit> = CompletableDeferred(),
  val cancelled: CompletableDeferred<Unit> = CompletableDeferred(),
) : Node {
  override val name = "blocking"

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    started.complete(Unit)
    try {
      awaitCancellation()
    } finally {
      cancelled.complete(Unit)
    }
  }
}

class LiveToolRunNodeTest {
  /**
   * Runs, live, the root [buildRoot] makes from a model that calls [tool] once, until the model
   * hears an answer to that call that is not pending; then the caller hangs up.
   */
  private fun runLiveUntilAnswered(tool: BaseTool, buildRoot: (Model) -> Node): LiveToolRun =
    runBlocking {
      val queue = LiveRequestQueue()
      val answers = mutableListOf<Map<String, Any?>?>()
      val model =
        callingModel(tool.name) { answer ->
          answers += answer
          if (answer != PENDING_ANSWER) queue.close()
        }
      val runner = InMemoryRunner(App(appName = "live_app", rootNode = buildRoot(model)))
      val events = withTimeout(10.seconds) { runner.runLive("u", "s", queue).toList() }
      val session = checkNotNull(runner.sessionService.getSession(SessionKey("live_app", "u", "s")))
      LiveToolRun(events, session, answers)
    }

  @Test
  fun runNode_inStreamOfLiveAgentRoot_sendsTheChildsOutputAndStoresItsEvents() {
    // Act
    val run = runLiveUntilAnswered(streamingChildTool) { liveAgent(it, streamingChildTool) }

    // Assert: as in ADK Python, a live root agent's tool runs the child at the top level.
    assertEquals(listOf(PENDING_ANSWER, mapOf("result" to "C")), run.answers)
    val child = run.events.single { it.nodeInfo?.path == "child@1" }
    assertEquals("C", child.output)
    assertTrue(run.session.events.any { it.id == child.id })
  }

  @Test
  fun runNode_inStreamOfLiveWorkflowStep_runsTheChildUnderTheStep() {
    // Act
    val run = runLiveUntilAnswered(streamingChildTool) { liveWorkflow(it, streamingChildTool) }

    // Assert
    assertEquals(listOf(PENDING_ANSWER, mapOf("result" to "C")), run.answers)
    val child = run.events.single { it.nodeInfo?.path == "wf@1/agent@1/child@1" }
    assertEquals("C", child.output)
    assertTrue(run.session.events.any { it.id == child.id })
  }

  @Test
  fun runNode_fromToolCallOfLiveAgentRoot_storesTheChildBetweenTheCallAndItsResponse() {
    // Act
    val run = runLiveUntilAnswered(childTool) { liveAgent(it, childTool) }

    // Assert
    assertEquals(listOf<Map<String, Any?>?>(mapOf("result" to "C")), run.answers)
    val events = run.session.events
    val callIndex = events.indexOfFirst { e -> e.functionCalls().any { it.id == "fc_1" } }
    val childIndex = events.indexOfFirst { it.nodeInfo?.path == "child@1" }
    val responseIndex = events.indexOfFirst { e -> e.functionResponses().any { it.id == "fc_1" } }
    assertTrue(callIndex in 0..<childIndex, "call $callIndex, child $childIndex")
    assertTrue(childIndex < responseIndex, "child $childIndex, response $responseIndex")
  }

  @Test
  fun runNode_fromToolCallOfLiveWorkflowStep_answersWithTheChildsOutput() {
    // Act
    val run = runLiveUntilAnswered(childTool) { liveWorkflow(it, childTool) }

    // Assert
    assertEquals(listOf<Map<String, Any?>?>(mapOf("result" to "C")), run.answers)
    assertTrue(run.events.any { it.nodeInfo?.path == "wf@1/agent@1/child@1" })
  }

  @Test
  fun nodeTool_ofLiveAgentRoot_answersWithTheNodesOutput() {
    // Arrange
    val tool = NodeTool(node<Unit, String>("get_constant") { _, _ -> "constant_val" })

    // Act
    val run = runLiveUntilAnswered(tool) { liveAgent(it, tool) }

    // Assert
    assertEquals(listOf<Map<String, Any?>?>(mapOf("result" to "constant_val")), run.answers)
  }

  @Test
  fun runNode_inStreamOfLiveAgentRoot_callerHangsUpWhileTheChildRuns_cancelsTheChild(): Unit =
    runBlocking {
      // Arrange
      val child = BlockingChild()
      val tool =
        DummyTool(name = "stream_child") { context, _ ->
          flow { emit(mapOf("result" to context.runNode(child))) }
        }
      val queue = LiveRequestQueue()
      val runner =
        InMemoryRunner(
          App(appName = "live_app", rootNode = liveAgent(callingModel(tool.name), tool))
        )

      // Act
      withTimeout(10.seconds) {
        val run = async { runner.runLive("u", "s", queue).toList() }
        child.started.await()
        queue.close()
        val unused = run.await()
        // Assert: the run ended, and so did the child it was running.
        child.cancelled.await()
      }
    }

  @Test
  fun runNode_inStreamOfLiveAgentRoot_callerStopsCollecting_cancelsTheStream(): Unit = runBlocking {
    // Arrange
    val streamCancelled = CompletableDeferred<Unit>()
    val tool =
      DummyTool(name = "stream_child") { context, _ ->
        flow {
          try {
            emit(mapOf("result" to context.runNode(Emitter("child", "C"))))
            awaitCancellation()
          } finally {
            streamCancelled.complete(Unit)
          }
        }
      }
    val runner =
      InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(callingModel(tool.name), tool)))

    // Act
    val child =
      withTimeout(10.seconds) {
        runner.runLive("u", "s", LiveRequestQueue()).first { it.nodeInfo?.path == "child@1" }
      }

    // Assert
    assertEquals("C", child.output)
    withTimeout(10.seconds) { streamCancelled.await() }
  }

  @Test
  fun liveAgentRoot_connectionFailsAfterPartials_slowCallerGetsEachPartialThenTheFailure(): Unit =
    runBlocking {
      // Arrange: the agent sends its partials, then its connection fails.
      val model =
        DummyLiveModel(
          steps =
            listOf("a", "b", "c").map {
              DummyLiveStep.Respond(LlmResponse(content = modelMessage(it), partial = true))
            } + DummyLiveStep.Fail(IllegalStateException("connection dropped"))
        )
      val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, childTool)))
      val texts = mutableListOf<String>()

      // Act
      val failure =
        assertFailsWith<IllegalStateException> {
          withTimeout(10.seconds) {
            runner.runLive("u", "s", LiveRequestQueue()).collect { event ->
              delay(200.milliseconds)
              event.content?.text()?.let { texts += it }
            }
          }
        }

      // Assert
      assertEquals("connection dropped", failure.message)
      assertEquals(listOf("a", "b", "c"), texts)
    }

  @Test
  fun runNode_fromToolCallOfLiveAgentRoot_childEventWithImage_isStoredWithItsStateDelta() {
    // Arrange: a live root agent's own media stays out of the session, but a node's does not.
    val image = Part(inlineData = Blob(mimeType = "image/png", data = ByteArray(4)))
    val drawing =
      object : Node {
        override val name = "draw"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit(
            Event(
              author = "",
              content = Content(role = Role.MODEL, parts = listOf(image)),
              actions = EventActions(stateDelta = mutableMapOf("drawn" to true)),
            )
          )
        }
      }
    val tool = childRunningTool { it.runNode(drawing) }

    // Act
    val run = runLiveUntilAnswered(tool) { liveAgent(it, tool) }

    // Assert
    assertTrue(run.session.events.any { it.nodeInfo?.path == "draw@1" && it.content != null })
    assertEquals(true, run.session.state["drawn"])
  }

  @Test
  fun liveAgentRoot_connectionThrowsWhileTheCallerStops_callerGetsTheFailure(): Unit = runBlocking {
    // Arrange
    val model = liveModel {
      try {
        emit(LlmResponse(content = modelMessage("hello"), turnComplete = true))
        awaitCancellation()
      } finally {
        throw IllegalStateException("close failed")
      }
    }
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, childTool)))

    // Act
    val failure =
      assertFailsWith<IllegalStateException> {
        withTimeout(10.seconds) { runner.runLive("u", "s", LiveRequestQueue()).first() }
      }

    // Assert: as when the agent runs without a node path, the failure is not lost.
    assertEquals("close failed", failure.message)
  }

  @Test
  fun runNode_inNonCancellableStreamOfLiveAgentRoot_callerStops_letsTheStreamGo(): Unit =
    runBlocking {
      // Arrange: the stream runs `child` while the caller handles the event it stops at.
      val handling = CompletableDeferred<Unit>()
      val childRan = CompletableDeferred<Unit>()
      val streamDone = CompletableDeferred<Unit>()
      val child =
        object : Node {
          override val name = "child"

          override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
            childRan.complete(Unit)
            emit("C")
          }
        }
      val tool =
        DummyTool(name = "stream_child") { context, _ ->
          flow<Any?> {
            withContext(NonCancellable) {
              handling.await()
              try {
                context.runNode(child)
              } catch (e: CancellationException) {
                // The run is gone, so its answer never comes.
              }
              streamDone.complete(Unit)
            }
          }
        }
      val model =
        DummyLiveModel(
          steps =
            listOf(
              DummyLiveStep.Respond(modelFunctionCallResponse(tool.name, id = "fc_1")),
              awaitToolResponse(),
              DummyLiveStep.Respond(
                LlmResponse(content = modelMessage("stop"), turnComplete = true)
              ),
            )
        )
      val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, tool)))

      // Act
      withTimeout(10.seconds) {
        runner.runLive("u", "s", LiveRequestQueue()).first { event ->
          val stop = event.content?.text() == "stop"
          if (stop) {
            handling.complete(Unit)
            childRan.await()
            // Lets the child's event reach the queue the caller is about to stop reading.
            delay(50.milliseconds)
          }
          stop
        }
      }

      // Assert
      withTimeout(10.seconds) { streamDone.await() }
    }

  @Test
  fun runNode_inNonCancellableStreamOfLiveAgentRoot_callerStopsAtTheChildsEvent_letsTheStreamGo() {
    // Act
    val failure = runNonCancellableStream { events ->
      events.first { it.nodeInfo?.path == "child@1" }
    }

    // Assert
    assertNull(failure)
  }

  @Test
  fun runNode_inNonCancellableStreamOfLiveAgentRoot_callerThrowsAtTheChildsEvent_letsTheStreamGo() {
    // Act
    val failure = runNonCancellableStream { events ->
      events.collect { if (it.nodeInfo?.path == "child@1") throw IllegalArgumentException("x") }
    }

    // Assert
    assertIs<IllegalArgumentException>(failure)
  }

  @Test
  fun runNode_inNonCancellableStreamOfLiveAgentRoot_callerErrsAtTheChildsEvent_letsTheStreamGo() {
    // Act
    val failure = runNonCancellableStream { events ->
      events.collect { if (it.nodeInfo?.path == "child@1") throw AssertionError("x") }
    }

    // Assert
    assertIs<AssertionError>(failure)
  }

  @Test
  fun runNode_ofSubAgentFromToolCallOfLiveAgentRoot_runsItTurnBasedUnderTheRoot() {
    // Arrange: the sub-agent's model only answers turn-based requests.
    val helper =
      LlmAgent(
        name = "helper",
        model = DummyModel("helper") { flowOf(LlmResponse(content = modelMessage("hi"))) },
      )
    val tool = childRunningTool { it.runNode(helper) }

    // Act
    val run =
      runLiveUntilAnswered(tool) { model ->
        LlmAgent(name = "agent", model = model, tools = listOf(tool), subAgents = listOf(helper))
      }

    // Assert: as in ADK Python, a sub-agent runs under its ancestor agents.
    assertTrue(
      run.events.any { it.nodeInfo?.path == "agent@1/helper@1" && it.content?.text() == "hi" }
    )
  }

  @Test
  fun runNode_ofTaskSubAgentFromToolCallOfLiveAgentRoot_scopesItByItsNodePath() {
    // Arrange
    val helper =
      LlmAgent(
        name = "helper",
        mode = AgentMode.TASK,
        model =
          DummyModel.createSequential(
            "helper",
            listOf(modelFunctionCallResponse("finish_task", args = mapOf("result" to "done"))),
          ),
      )
    val tool = childRunningTool { it.runNode(helper) }

    // Act
    val run =
      runLiveUntilAnswered(tool) { model ->
        LlmAgent(name = "agent", model = model, tools = listOf(tool), subAgents = listOf(helper))
      }

    // Assert
    val taskEvents = run.events.filter { it.nodeInfo?.path == "agent@1/helper@1" }
    assertTrue(taskEvents.isNotEmpty())
    assertTrue(taskEvents.all { it.isolationScope == "agent@1/helper@1" })
  }

  @Test
  fun runNode_inStreamOfLiveAgentRoot_afterTheCallerStopped_recordsTheStreamAsStopped(): Unit =
    runBlocking {
      // Arrange: the stream runs a node once the caller stopped, while closing still takes time.
      val callerStopped = CompletableDeferred<Unit>()
      val tool =
        DummyTool(name = "stream_child") { context, _ ->
          flow<Any?> {
            context.runNode(PartialEmitter("first", "partial"))
            callerStopped.await()
            context.runNode(Emitter("second", "C"))
          }
        }
      val model =
        liveModel(onClose = { delay(200.milliseconds) }) {
          emit(modelFunctionCallResponse(tool.name, id = "fc_1"))
          awaitCancellation()
        }
      val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, tool)))

      // Act
      withTimeout(10.seconds) {
        runner.runLive("u", "s", LiveRequestQueue()).first { event ->
          (event.nodeInfo?.path == "first@1").also { if (it) callerStopped.complete(Unit) }
        }
      }

      // Assert: the stream's final answer says the session ended, not that the stream failed.
      assertEquals(
        "stream_child stopped streaming when its live session ended; no more updates will arrive.",
        runner.storedEvents().flatMap { it.functionResponses() }.last().response?.get("status"),
      )
    }

  @Test
  fun runNode_inNonCancellableStreamOfLiveAgentRoot_callerStops_releasesTheStreamBeforeClosing():
    Unit = runBlocking {
    // Arrange: closing records whether the stream, which ignores cancellation, was let go already.
    val streamDone = CompletableDeferred<Unit>()
    var releasedBeforeClosing = false
    val tool =
      DummyTool(name = "stream_child") { context, _ ->
        flow<Any?> {
          withContext(NonCancellable) {
            try {
              context.runNode(Emitter("child", "C"))
            } catch (e: CancellationException) {
              // The run is gone, so its answer never comes.
            }
            streamDone.complete(Unit)
          }
        }
      }
    val model =
      liveModel(
        onClose = {
          releasedBeforeClosing = withTimeoutOrNull(2.seconds) { streamDone.await() } != null
        }
      ) {
        emit(modelFunctionCallResponse(tool.name, id = "fc_1"))
        awaitCancellation()
      }
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, tool)))

    // Act
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { it.nodeInfo?.path == "child@1" }
    }

    // Assert: the stream did not wait for the run's teardown to give up on it.
    assertTrue(releasedBeforeClosing)
  }

  @Test
  fun liveAgentRoot_callerStopsAtAnAnswerDrainedAfterADrop_stillFailsWithTheDrop(): Unit =
    runBlocking {
      // Arrange
      val recorder = RunEndRecorder()
      val runner = runnerDroppingAfterABackgroundAnswer(recorder)

      // Act
      assertFailsWith<GenAiApiException> {
        withTimeout(10.seconds) {
          runner.runLive("u", "s", LiveRequestQueue()).first { it.functionResponses().isNotEmpty() }
        }
      }

      // Assert: as when the agent runs without a node path, the drop reaches onRunError.
      assertEquals(listOf("onRunError:GenAiApiException"), recorder.ends)
    }

  @Test
  fun liveAgentRoot_callerThrowsOnAnAnswerDrainedAfterADrop_stillFailsWithTheDrop(): Unit =
    runBlocking {
      // Arrange
      val recorder = RunEndRecorder()
      val runner = runnerDroppingAfterABackgroundAnswer(recorder)

      // Act
      assertFailsWith<GenAiApiException> {
        withTimeout(10.seconds) {
          runner.runLive("u", "s", LiveRequestQueue()).collect { event ->
            if (event.functionResponses().isNotEmpty()) throw IllegalArgumentException("caller")
          }
        }
      }

      // Assert
      assertEquals(listOf("onRunError:GenAiApiException"), recorder.ends)
    }

  @Test
  fun liveAgentRoot_partialResponses_reachTheCallerBeforeTheModelIsReadAgain(): Unit = runBlocking {
    // Arrange
    val log = mutableListOf<String>()
    val model = liveModel {
      for (text in listOf("a", "b", "c")) {
        log += "model:$text"
        emit(LlmResponse(content = modelMessage(text), partial = true))
      }
      emit(LlmResponse(turnComplete = true))
      awaitCancellation()
    }
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, childTool)))

    // Act
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { event ->
        if (event.partial) {
          // A slow caller, so an agent that does not wait for it reads on meanwhile.
          delay(50.milliseconds)
          log += "caller:${event.content?.text()}"
        }
        event.turnComplete
      }
    }

    // Assert: as when the agent emits directly, it reads on only once the caller took a partial.
    assertEquals(listOf("model:a", "caller:a", "model:b", "caller:b", "model:c", "caller:c"), log)
  }

  @Test
  fun liveAgentRoot_connectionDropsWhileANodePartialWaits_callerGetsItThenTheDrop(): Unit =
    runBlocking {
      // Arrange
      val firstSeen = CompletableDeferred<Unit>()
      val runner = runnerDroppingWhileANodePartialWaits(firstSeen, RunEndRecorder())
      val texts = mutableListOf<String>()

      // Act
      assertFailsWith<GenAiApiException> {
        withTimeout(10.seconds) {
          runner.runLive("u", "s", LiveRequestQueue()).collect { event ->
            val text = event.content?.text()
            if (text == "p1") {
              firstSeen.complete(Unit)
              // Lets the drop end the agent while p2 still waits.
              delay(1.seconds)
            }
            if (text == "p1" || text == "p2") texts += text
          }
        }
      }

      // Assert: the node's queued partial still comes before the failure.
      assertEquals(listOf("p1", "p2"), texts)
    }

  @Test
  fun liveAgentRoot_callerStopsAtANodePartialQueuedBeforeADrop_stillFailsWithTheDrop(): Unit =
    runBlocking {
      // Arrange
      val firstSeen = CompletableDeferred<Unit>()
      val recorder = RunEndRecorder()
      val runner = runnerDroppingWhileANodePartialWaits(firstSeen, recorder)

      // Act
      assertFailsWith<GenAiApiException> {
        withTimeout(10.seconds) {
          runner.runLive("u", "s", LiveRequestQueue()).first { event ->
            val text = event.content?.text()
            if (text == "p1") {
              firstSeen.complete(Unit)
              delay(1.seconds)
            }
            text == "p2"
          }
        }
      }

      // Assert: the agent had already failed, so its failure, not the stop, ends the run.
      assertEquals(listOf("onRunError:GenAiApiException"), recorder.ends)
    }

  @Test
  fun liveAgentRoot_callerThrowsAtANodePartialQueuedBeforeADrop_failsWithTheDropKeepingItsError():
    Unit = runBlocking {
    // Arrange
    val firstSeen = CompletableDeferred<Unit>()
    val recorder = RunEndRecorder()
    val runner = runnerDroppingWhileANodePartialWaits(firstSeen, recorder)

    // Act
    val failure =
      assertFailsWith<GenAiApiException> {
        withTimeout(10.seconds) {
          runner.runLive("u", "s", LiveRequestQueue()).collect { event ->
            val text = event.content?.text()
            if (text == "p1") {
              firstSeen.complete(Unit)
              delay(1.seconds)
            }
            if (text == "p2") throw IllegalArgumentException("caller")
          }
        }
      }

    // Assert: the agent's failure ends the run and keeps the caller's exception, once.
    assertEquals(1, failure.suppressedExceptions.count { it is IllegalArgumentException })
    assertEquals(listOf("onRunError:GenAiApiException"), recorder.ends)
  }

  @Test
  fun liveAgentRoot_callerErrsAtANodePartialQueuedBeforeADrop_failsWithItsError(): Unit =
    runBlocking {
      // Arrange
      val firstSeen = CompletableDeferred<Unit>()
      val runner = runnerDroppingWhileANodePartialWaits(firstSeen, RunEndRecorder())

      // Act and assert: as when the agent emits directly, the caller's Error wins over the drop.
      assertFailsWith<AssertionError> {
        withTimeout(10.seconds) {
          runner.runLive("u", "s", LiveRequestQueue()).collect { event ->
            val text = event.content?.text()
            if (text == "p1") {
              firstSeen.complete(Unit)
              delay(1.seconds)
            }
            if (text == "p2") throw AssertionError("caller")
          }
        }
      }
    }

  @Test
  fun runNode_inBackgroundCallOfLiveAgentRoot_callerStopsAtTheChildsEvent_recordsTheCallAsStopped():
    Unit = runBlocking {
    // Arrange
    val runner =
      InMemoryRunner(
        App(
          appName = "live_app",
          rootNode = liveAgent(callingModel(backgroundChildTool.name), backgroundChildTool),
        )
      )

    // Act
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { it.nodeInfo?.path == "child@1" }
    }

    // Assert
    assertEquals(
      "bg was stopped when its live session ended; its result will not arrive.",
      runner
        .storedEvents()
        .flatMap { it.functionResponses() }
        .last { it.id == "fc_1" }
        .response
        ?.get("status"),
    )
  }

  @Test
  fun runNode_inSequentialCallOfLiveAgentRoot_callerStopsAtTheChildsEvent_recordsBothCallsAsStopped():
    Unit = runBlocking {
    // Arrange: the second call waits for the first, whose child the caller stops at.
    val first = childRunningTool { it.runNode(Emitter("child", "C")) }
    val second = DummyTool(name = "second") { _, _ -> mapOf("result" to "done") }
    val model =
      liveModel(onClose = { delay(200.milliseconds) }) {
        emit(
          modelParallelFunctionCallsResponse(
            FunctionCall(name = first.name, id = "fc_1"),
            FunctionCall(name = second.name, id = "fc_2"),
          )
        )
        awaitCancellation()
      }
    val runner =
      InMemoryRunner(
        App(
          appName = "live_app",
          rootNode = LlmAgent(name = "agent", model = model, tools = listOf(first, second)),
        )
      )

    // Act
    withTimeout(10.seconds) {
      runner
        .runLive(
          "u",
          "s",
          LiveRequestQueue(),
          RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL),
        )
        .first { it.nodeInfo?.path == "child@1" }
    }

    // Assert
    val answers =
      runner
        .storedEvents()
        .flatMap { it.functionResponses() }
        .associate { it.id to it.response?.get("status") }
    assertEquals<Map<String?, Any?>>(
      mapOf(
        "fc_1" to "run_child was stopped when its live session ended; its result will not arrive.",
        "fc_2" to "second was stopped when its live session ended; its result will not arrive.",
      ),
      answers,
    )
  }

  @Test
  fun runNode_inStreamOfLiveAgentRoot_callerStopsAtANodeEventRightAfterTheAgents_endsTheRun():
    Unit = runBlocking {
    // Arrange: the stream's partial queues behind the agent's turn end while the caller handles it.
    val streamStarted = CompletableDeferred<Unit>()
    val turnEndSeen = CompletableDeferred<Unit>()
    val tool =
      DummyTool(name = "stream_child") { context, _ ->
        flow<Any?> {
          streamStarted.complete(Unit)
          turnEndSeen.await()
          context.runNode(PartialEmitter("after", "p"))
          awaitCancellation()
        }
      }
    val model = liveModel {
      emit(modelFunctionCallResponse(tool.name, id = "fc_1"))
      streamStarted.await()
      emit(LlmResponse(content = modelMessage("hello"), turnComplete = true))
      awaitCancellation()
    }
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, tool)))

    // Act: the run ends although the agent, idle after its turn, sends nothing more.
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { event ->
        if (event.turnComplete) {
          turnEndSeen.complete(Unit)
          // Lets the partial reach the queue before the caller takes the next event.
          delay(100.milliseconds)
        }
        event.nodeInfo?.path == "after@1"
      }
    }
  }

  @Test
  fun runNode_inNonCancellableStreamOfLiveAgentRoot_afterTheRunEnded_findsTheSinkClosed(): Unit =
    runBlocking {
      // Arrange: the stream ignores the stop and runs a node only once the run has ended.
      val started = CompletableDeferred<Unit>()
      val runEnded = CompletableDeferred<Unit>()
      val failure = CompletableDeferred<Throwable?>()
      val tool =
        DummyTool(name = "stream_child") { context, _ ->
          flow<Any?> {
            withContext(NonCancellable) {
              started.complete(Unit)
              runEnded.await()
              failure.complete(
                try {
                  context.runNode(Emitter("late", "C"))
                  null
                } catch (e: Throwable) {
                  e
                }
              )
            }
          }
        }
      val queue = LiveRequestQueue()
      val runner =
        InMemoryRunner(
          App(appName = "live_app", rootNode = liveAgent(callingModel(tool.name), tool))
        )

      // Act: the caller hangs up once the stream runs, so the run ends normally.
      withTimeout(10.seconds) {
        val run = async { runner.runLive("u", "s", queue).toList() }
        started.await()
        queue.close()
        val unused = run.await()
      }
      runEnded.complete(Unit)

      // Assert: as after a stop, the late node finds the run's sink closed.
      assertIs<EventSinkClosedException>(withTimeout(10.seconds) { failure.await() })
    }

  @Test
  fun liveAgentRoot_streamThenATransfer_startsTheStreamAndStopsItAtTheHandoff() {
    // Act
    val seenByReport = runStreamThenATransfer { root -> App(appName = "live_app", rootNode = root) }

    // Assert: as in ADK Python, the stream started, and the handoff stopped it before `sub` ran.
    assertEquals(true to true, seenByReport)
  }

  @Test
  fun liveRootAgent_streamThenATransfer_slowCaller_stillStartsTheStream() {
    // Act: the caller takes a while with each event, so the stream's answer reaches the model late.
    val seenByReport =
      runStreamThenATransfer(callerDelay = 50.milliseconds) { root ->
        App(appName = "live_app", rootAgent = root)
      }

    // Assert: the call came before the transfer, so the stream starts however slow the caller is.
    assertEquals(true to true, seenByReport)
  }

  companion object {
    private val PENDING_ANSWER: Map<String, Any?> =
      mapOf("status" to "The function is running asynchronously and the results are pending.")
  }
}

/**
 * Runs, live, a root agent whose model calls a streaming tool that runs `child` without being
 * cancellable, has [collect] collect the run, waits until the stream has finished, and returns what
 * the collection threw, if anything.
 */
private fun runNonCancellableStream(collect: suspend (Flow<Event>) -> Unit): Throwable? =
  runBlocking {
    val streamDone = CompletableDeferred<Unit>()
    val tool =
      DummyTool(name = "stream_child") { context, _ ->
        flow<Any?> {
          withContext(NonCancellable) {
            try {
              context.runNode(Emitter("child", "C"))
            } catch (e: CancellationException) {
              // The run is gone, so its answer never comes.
            }
            streamDone.complete(Unit)
          }
        }
      }
    val runner =
      InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(callingModel(tool.name), tool)))
    val failure =
      try {
        withTimeout(10.seconds) { collect(runner.runLive("u", "s", LiveRequestQueue())) }
        null
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        e
      }
    withTimeout(10.seconds) { streamDone.await() }
    failure
  }

/**
 * Runs, live, a root agent whose model calls the streaming tool `monitor`, then transfers to `sub`,
 * whose model calls `report`; the caller hangs up once `report` has answered, after [callerDelay]
 * per event. Returns whether `monitor` had started and stopped when `report` ran, as ADK Python's
 * test_streaming_tool_stops_when_its_agent_hands_off checks.
 */
private fun runStreamThenATransfer(
  callerDelay: Duration = Duration.ZERO,
  buildApp: (LlmAgent) -> App,
): Pair<Boolean, Boolean>? = runBlocking {
  var monitorStarted = false
  var monitorStopped = false
  var seenByReport: Pair<Boolean, Boolean>? = null
  val monitor =
    DummyTool(name = "monitor") { _, _ ->
      flow<Any?> {
        monitorStarted = true
        try {
          while (true) {
            emit("tick")
            delay(100.milliseconds)
          }
        } finally {
          monitorStopped = true
        }
      }
    }
  val report =
    DummyTool(name = "report") { _, _ ->
      seenByReport = monitorStarted to monitorStopped
      "reported"
    }
  val rootModel = liveModel {
    emit(modelFunctionCallResponse(monitor.name, id = "m1"))
    emit(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "sub"), "t1"))
    awaitCancellation()
  }
  val subModel = liveModel {
    emit(modelFunctionCallResponse(report.name, id = "r1"))
    awaitCancellation()
  }
  val sub = LlmAgent(name = "sub", model = subModel, tools = listOf(report))
  val root =
    LlmAgent(name = "agent", model = rootModel, tools = listOf(monitor), subAgents = listOf(sub))
  val runner = InMemoryRunner(buildApp(root))
  withTimeout(10.seconds) {
    runner.runLive("u", "s", LiveRequestQueue()).first { event ->
      delay(callerDelay)
      event.content?.parts.orEmpty().any { it.functionResponse?.name == report.name }
    }
  }
  seenByReport
}
