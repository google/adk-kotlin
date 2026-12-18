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
import com.google.adk.kt.collections.concurrentMutableListOf
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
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
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.Type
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
private fun callingModel(toolName: String, onAnswer: (FunctionResponse) -> Unit = {}) =
  DummyLiveModel.perConnection(
    scripts =
      listOf(listOf(DummyLiveStep.Respond(modelFunctionCallResponse(toolName, id = "fc_1")))),
    onSend = { _, message ->
      for (part in (message as? ContentInput)?.content?.parts.orEmpty()) {
        part.functionResponse?.let(onAnswer)
      }
    },
  )

/**
 * A live model whose connection streams [receive], hands what it is sent to [onSend], and runs
 * [onClose] when it closes.
 */
private fun liveModel(
  onClose: suspend () -> Unit = {},
  onSend: (Content) -> Unit = {},
  receive: suspend FlowCollector<LlmResponse>.() -> Unit,
): Model =
  object : Model {
    override val name = "live"

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
      throw UnsupportedOperationException()

    override suspend fun connect(request: LlmRequest): LiveConnection =
      object : LiveConnection {
        override suspend fun sendHistory(history: List<Content>) {}

        override suspend fun sendContent(content: Content, partial: Boolean) = onSend(content)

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
          answers += answer.response
          if (answer.response != PENDING_ANSWER) queue.close()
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
        runner.storedEvents().flatMap { it.functionResponses() }.last().response["status"],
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
        .response["status"],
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
        .associate { it.id to it.response["status"] }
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

  /**
   * Runs, live, a root that [buildRoot] makes from a model that calls `order_status` as `fc_1`,
   * then has [heard] stored once [speakWhen] picks a [Signals] deferred that completes. The tool
   * [makeTool] makes runs a workflow of [steps], each built from its text model and a shared
   * `slow_lookup` tool that waits until [heard] is stored. Returns each step's requests, by name.
   */
  private fun stepRequests(
    steps: List<(Model, BaseTool) -> LlmAgent>,
    makeTool: (Workflow, Signals) -> BaseTool,
    buildRoot: (Model, BaseTool) -> Node = { model, tool -> liveAgent(model, tool) },
    heard: LlmResponse = LlmResponse(inputTranscription = Transcription(CALLER_WORDS, true)),
    speakWhen: (Signals) -> CompletableDeferred<Unit> = { it.lookupStarted },
    inputSchema: Schema? = ORDER_SCHEMA,
  ): Map<String, List<LlmRequest>> = runBlocking {
    val signals = Signals()
    val slowLookup =
      DummyTool(name = "slow_lookup") { _, _ ->
        signals.lookupStarted.complete(Unit)
        signals.heardStored.await()
        mapOf("eta" to "Thursday")
      }
    val requests = concurrentMutableMapOf<String, MutableList<LlmRequest>>()
    val agents = steps.mapIndexed { i, step ->
      val name = "step$i"
      val model =
        DummyModel(name) { request ->
          val seen = requests.getOrPut(name) { concurrentMutableListOf() }.apply { add(request) }
          if (seen.size == 1) flowOf(modelFunctionCallResponse("slow_lookup", id = "${name}_t"))
          else flowOf(LlmResponse(content = modelMessage("ETA Thursday")))
        }
      step(model, slowLookup)
    }
    val edges = buildList {
      add(Edge(Start, agents.first()))
      for ((a, b) in agents.zipWithNext()) add(Edge(a, b))
    }
    val tool =
      makeTool(Workflow(name = "order_status", edges = edges, inputSchema = inputSchema), signals)
    val model = liveModel {
      emit(modelFunctionCallResponse(tool.name, mapOf("order_id" to "4417"), id = "fc_1"))
      speakWhen(signals).await()
      emit(heard)
      awaitCancellation()
    }
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = buildRoot(model, tool)))
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { event ->
        // Stored before the caller gets it, so the tool returns only once the session has it.
        val spoken = event.inputTranscription ?: event.outputTranscription
        if (spoken?.finished == true) signals.heardStored.complete(Unit)
        event.functionResponses().any { it.id == "fc_1" }
      }
    }
    requests.mapValues { it.value.toList() }
  }

  /** What a [stepRequests] run waits on: the root's tool starting, `slow_lookup`, and the words. */
  private class Signals {
    val toolStarted = CompletableDeferred<Unit>()
    val lookupStarted = CompletableDeferred<Unit>()
    val heardStored = CompletableDeferred<Unit>()
  }

  /** A single-turn step named after its text model, with [includeContents] if set. */
  private fun step(
    includeContents: LlmAgent.IncludeContents? = null
  ): (Model, BaseTool) -> LlmAgent = { model, tool ->
    LlmAgent(
      name = model.name,
      model = model,
      tools = listOf(tool),
      includeContents = includeContents,
    )
  }

  private val nodeTool: (Workflow, Signals) -> BaseTool = { workflow, _ -> NodeTool(workflow) }

  /**
   * The simplest tool that runs the workflow by dynamic invocation, on the model's arguments if
   * [withArgs], and answers with its output. With [afterTheWords], it first waits until the words
   * are stored, so they come after the call but before the workflow starts.
   */
  private fun runNodeTool(
    withArgs: Boolean = true,
    afterTheWords: Boolean = false,
  ): (Workflow, Signals) -> BaseTool = { workflow, signals ->
    DummyTool(name = "order_status") { context, args ->
      signals.toolStarted.complete(Unit)
      if (afterTheWords) signals.heardStored.await()
      val output = if (withArgs) context.runNode(workflow, args) else context.runNode(workflow)
      mapOf("result" to output)
    }
  }

  /** The texts, call names and answer names of [request]. */
  private fun shapeOf(request: LlmRequest): List<String?> =
    request.contents
      .flatMap { it.parts }
      .map { part ->
        part.text
          ?: part.functionCall?.let { "call:${it.name}" }
          ?: part.functionResponse?.let { "answer:${it.name}" }
      }

  /** [shape] without its texts, so a failure message echoes no conversation. */
  private fun redacted(shape: List<String?>): List<String?> = shape.map {
    if (it?.startsWith("call:") == true || it?.startsWith("answer:") == true) it else "text"
  }

  /**
   * Asserts that [request] holds the step's call, its answer, its input if [withInput], and no
   * [foreign].
   */
  private fun assertKeepsItsTurn(
    request: LlmRequest,
    withInput: Boolean = true,
    foreign: String = CALLER_WORDS,
  ) {
    val shape = shapeOf(request)
    if (withInput)
      assertTrue(shape.any { it?.contains("4417") == true }, "input missing: ${redacted(shape)}")
    assertTrue("call:slow_lookup" in shape, "call missing: ${redacted(shape)}")
    assertTrue("answer:slow_lookup" in shape, "answer missing: ${redacted(shape)}")
    assertTrue(shape.none { it?.contains(foreign) == true }, "foreign words: ${redacted(shape)}")
  }

  @Test
  fun nodeTool_ofLiveAgentRoot_callerSpeaksWhileSubAgentToolRuns_subAgentKeepsItsTurn() {
    // Act
    val requests = stepRequests(listOf(step()), nodeTool).getValue("step0")

    // Assert
    assertEquals(2, requests.size)
    assertKeepsItsTurn(requests.last())
  }

  @Test
  fun nodeTool_ofLiveWorkflowStep_callerSpeaksWhileSubAgentToolRuns_subAgentKeepsItsTurn() {
    // Act
    val requests =
      stepRequests(listOf(step()), nodeTool, buildRoot = ::liveWorkflow).getValue("step0")

    // Assert
    assertEquals(2, requests.size)
    assertKeepsItsTurn(requests.last())
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_callerSpeaksWhileSubAgentToolRuns_subAgentKeepsItsTurn() {
    // Act
    val requests = stepRequests(listOf(step()), runNodeTool()).getValue("step0")

    // Assert
    assertEquals(2, requests.size)
    assertKeepsItsTurn(requests.last())
  }

  @Test
  fun runNodeTool_ofLiveWorkflowStep_callerSpeaksWhileSubAgentToolRuns_subAgentKeepsItsTurn() {
    // Act
    val requests =
      stepRequests(listOf(step()), runNodeTool(), buildRoot = ::liveWorkflow).getValue("step0")

    // Assert
    assertEquals(2, requests.size)
    assertKeepsItsTurn(requests.last())
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_explicitDefaultContents_stepKeepsItsTurnWithoutCallerSpeech() {
    // Act: the caller speaks after the call, before the step's input is recorded.
    val requests =
      stepRequests(
        listOf(step(LlmAgent.IncludeContents.DEFAULT)),
        runNodeTool(afterTheWords = true),
        speakWhen = { it.toolStarted },
      )

    // Assert: the full history ends at the call, and the step's own turn follows.
    assertKeepsItsTurn(requests.getValue("step0").last())
  }

  @Test
  fun runNodeTool_ofLiveWorkflowStep_explicitDefaultContents_stepKeepsItsTurnWithoutCallerSpeech() {
    // Act
    val requests =
      stepRequests(
        listOf(step(LlmAgent.IncludeContents.DEFAULT)),
        runNodeTool(afterTheWords = true),
        buildRoot = ::liveWorkflow,
        speakWhen = { it.toolStarted },
      )

    // Assert
    assertKeepsItsTurn(requests.getValue("step0").last())
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_noNodeInput_stepKeepsItsCallAndAnswer() {
    // Act: the tool runs the workflow without input, so the step has no input turn of its own.
    val requests = stepRequests(listOf(step()), runNodeTool(withArgs = false), inputSchema = null)

    // Assert
    assertKeepsItsTurn(requests.getValue("step0").last(), withInput = false)
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_callerSpeaksBeforeTheToolRunsTheNode_noRequestHoldsIt() {
    // Act: the caller speaks after the call but before the tool runs the input-less workflow.
    val requests =
      stepRequests(
        listOf(step()),
        runNodeTool(withArgs = false, afterTheWords = true),
        speakWhen = { it.toolStarted },
        inputSchema = null,
      )

    // Assert
    val stepRequests = requests.getValue("step0")
    for (request in stepRequests) {
      assertTrue(
        shapeOf(request).none { it?.contains(CALLER_WORDS) == true },
        "${redacted(shapeOf(request))}",
      )
    }
    assertKeepsItsTurn(stepRequests.last(), withInput = false)
  }

  @Test
  fun nodeTool_ofLiveAgentRoot_callerSpeaksDuringTheFirstStep_neitherStepSeesIt() {
    // Act: the caller speaks while `step0` runs, before `step1` starts.
    val requests = stepRequests(listOf(step(), step()), nodeTool)

    // Assert
    assertKeepsItsTurn(requests.getValue("step0").last())
    for (request in requests.getValue("step1")) {
      assertTrue(
        shapeOf(request).none { it?.contains(CALLER_WORDS) == true },
        "${redacted(shapeOf(request))}",
      )
    }
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_agentSpeaksDuringTheStepsTool_stepKeepsItsTurn() {
    // Act: the live agent's own speech, another agent's reply to the step, lands mid-tool.
    val requests =
      stepRequests(
        listOf(step()),
        runNodeTool(),
        heard = LlmResponse(outputTranscription = Transcription("Let me check that.", true)),
      )

    // Assert
    assertKeepsItsTurn(requests.getValue("step0").last(), foreign = "Let me check")
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_chatChild_doesNotSeeSpeechAfterItsCall() {
    // Act: a chat agent the tool runs turn-based reads the full history up to its call.
    val requests =
      stepRequests(
        listOf({ model, tool ->
          LlmAgent(name = model.name, model = model, tools = listOf(tool), mode = AgentMode.CHAT)
        }),
        runNodeTool(afterTheWords = true),
        speakWhen = { it.toolStarted },
      )

    // Assert
    assertKeepsItsTurn(requests.getValue("step0").last())
  }

  @Test
  fun runNodeTool_inAToolRunNode_callerSpeaksBeforeTheInnerRun_innerStepIgnoresIt() = runBlocking {
    // Arrange: the caller speaks between the root's call and `outer`'s call that runs `inner`.
    val outerStarted = CompletableDeferred<Unit>()
    val heardStored = CompletableDeferred<Unit>()
    val innerRequests = concurrentMutableListOf<LlmRequest>()
    val lookup = DummyTool(name = "slow_lookup") { _, _ -> "Thursday" }
    val innerModel =
      DummyModel("inner") { request ->
        innerRequests += request
        if (innerRequests.size == 1) flowOf(modelFunctionCallResponse(lookup.name, id = "i1"))
        else flowOf(LlmResponse(content = modelMessage("Thursday")))
      }
    val inner =
      Workflow(
        name = "inner",
        edges =
          listOf(Edge(Start, LlmAgent(name = "inner", model = innerModel, tools = listOf(lookup)))),
      )
    val innerTool =
      DummyTool(name = "inner_tool") { context, _ -> mapOf("result" to context.runNode(inner)) }
    var outerCalls = 0
    val outerModel =
      DummyModel("outer") { _ ->
        outerCalls += 1
        if (outerCalls > 1) return@DummyModel flowOf(LlmResponse(content = modelMessage("done")))
        flow {
          outerStarted.complete(Unit)
          heardStored.await()
          emit(modelFunctionCallResponse(innerTool.name, id = "o1"))
        }
      }
    val outer =
      Workflow(
        name = "order_status",
        edges =
          listOf(
            Edge(Start, LlmAgent(name = "outer", model = outerModel, tools = listOf(innerTool)))
          ),
      )
    val tool =
      DummyTool(name = "order_status") { context, _ -> mapOf("result" to context.runNode(outer)) }
    val model = liveModel {
      emit(modelFunctionCallResponse(tool.name, id = "fc_1"))
      outerStarted.await()
      emit(LlmResponse(inputTranscription = Transcription(CALLER_WORDS, true)))
      awaitCancellation()
    }
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, tool)))

    // Act
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { event ->
        if (event.inputTranscription?.finished == true) heardStored.complete(Unit)
        event.functionResponses().any { it.id == "fc_1" }
      }
    }

    // Assert: the words came after the root's call, so the inner step's turn is its own.
    assertEquals(2, innerRequests.size)
    assertKeepsItsTurn(innerRequests.last(), withInput = false)
  }

  @Test
  fun runNodeTool_ofLiveAgentRoot_laterSiblingNodeTool_staysHiddenFromAChatChild() = runBlocking {
    // Arrange: the root calls `notes` while a chat child waits, so `notes` precedes its call.
    val stepStarted = CompletableDeferred<Unit>()
    val notesAnswered = CompletableDeferred<Unit>()
    val stepRequests = concurrentMutableListOf<LlmRequest>()
    val slowLookup = DummyTool(name = "slow_lookup") { _, _ -> "Thursday" }
    val stepModel =
      DummyModel("step") { request ->
        stepRequests += request
        if (stepRequests.size > 1)
          return@DummyModel flowOf(LlmResponse(content = modelMessage("done")))
        flow {
          stepStarted.complete(Unit)
          notesAnswered.await()
          emit(modelFunctionCallResponse(slowLookup.name, id = "s1"))
        }
      }
    val chatStep =
      LlmAgent(name = "step", model = stepModel, tools = listOf(slowLookup), mode = AgentMode.CHAT)
    val orderStatus =
      runNodeTool(withArgs = false)(
        Workflow(name = "order_status", edges = listOf(Edge(Start, chatStep))),
        Signals(),
      )
    val note =
      object : Node {
        override val name = "note"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit(Event(author = "", content = modelMessage("Sibling note.")))
          emit("noted")
        }
      }
    val notes =
      NodeTool(
        Workflow(
          name = "notes",
          edges = listOf(Edge(Start, note)),
          inputSchema = Schema(type = Type.OBJECT),
        )
      )
    val model = liveModel {
      emit(modelFunctionCallResponse(orderStatus.name, id = "fc_1"))
      stepStarted.await()
      emit(modelFunctionCallResponse(notes.name, id = "fc_2"))
      awaitCancellation()
    }
    val root = LlmAgent(name = "agent", model = model, tools = listOf(orderStatus, notes))
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = root))

    // Act
    withTimeout(10.seconds) {
      runner.runLive("u", "s", LiveRequestQueue()).first { event ->
        if (event.functionResponses().any { it.id == "fc_2" }) notesAnswered.complete(Unit)
        event.functionResponses().any { it.id == "fc_1" }
      }
    }

    // Assert: the call to `notes` is hidden from the child, and so is that tool's own branch.
    assertEquals(2, stepRequests.size)
    val shape = shapeOf(stepRequests.last())
    assertTrue("answer:slow_lookup" in shape, "answer missing: ${redacted(shape)}")
    assertTrue(shape.none { it?.contains("Sibling note") == true }, "sibling note seen")
  }

  @Test
  fun nodeTool_ofTurnBasedAgentRoot_secondTurn_stepReadsOnlyItsOwnInput() = runBlocking {
    // Arrange: the root calls `order_status` once per user turn, each time with a new order.
    val stepRequests = concurrentMutableListOf<LlmRequest>()
    val stepModel =
      DummyModel("step") { request ->
        stepRequests += request
        flowOf(LlmResponse(content = modelMessage("done")))
      }
    val orderStatus =
      NodeTool(
        Workflow(
          name = "order_status",
          edges = listOf(Edge(Start, LlmAgent(name = "step", model = stepModel))),
          inputSchema = ORDER_SCHEMA,
        )
      )
    var rootCalls = 0
    val rootModel =
      DummyModel("root") { request ->
        if (request.contents.last().parts.any { it.functionResponse != null }) {
          flowOf(LlmResponse(content = modelMessage("ok")))
        } else {
          rootCalls += 1
          val args = mapOf("order_id" to "o$rootCalls")
          flowOf(modelFunctionCallResponse(orderStatus.name, args, "c$rootCalls"))
        }
      }
    val root = LlmAgent(name = "agent", model = rootModel, tools = listOf(orderStatus))
    val runner = InMemoryRunner(App(appName = "app", rootNode = root))

    // Act
    for (text in listOf("first", "second")) {
      val message = Content(role = Role.USER, parts = listOf(Part(text = text)))
      runner.runAsync("u", "s", newMessage = message).toList()
    }

    // Assert: the second turn's step reads its own order only.
    assertEquals(2, stepRequests.size)
    val texts = stepRequests.last().contents.flatMap { it.parts }.mapNotNull { it.text }
    assertTrue(texts.any { "o2" in it }, "own order missing among ${texts.size} texts")
    assertTrue(texts.none { "o1" in it || "first" in it || "second" in it }, "earlier turn seen")
  }

  @Test
  fun confirmedToolRunningANode_ofAgentRoot_stepKeepsTheUsersTurn() = runBlocking {
    // Arrange: the root's tool asks for confirmation, then runs `order_status` once confirmed.
    val stepRequests = concurrentMutableListOf<LlmRequest>()
    val stepModel =
      DummyModel("step") { request ->
        stepRequests += request
        flowOf(LlmResponse(content = modelMessage("done")))
      }
    val orderStatus =
      Workflow(
        name = "order_status",
        edges = listOf(Edge(Start, LlmAgent(name = "step", model = stepModel))),
      )
    val toolInvocations = concurrentMutableListOf<String>()
    val tool =
      DummyTool(name = "confirmed_status") { context, _ ->
        toolInvocations += context.invocationContext.invocationId
        if (context.toolConfirmation == null) {
          context.requestConfirmation()
          mapOf("error" to "needs confirmation")
        } else {
          mapOf("result" to context.runNode(orderStatus))
        }
      }
    val rootModel =
      DummyModel("root") { request ->
        val answered = request.contents.last().parts.any { it.functionResponse != null }
        if (answered) flowOf(LlmResponse(content = modelMessage("ok")))
        else flowOf(modelFunctionCallResponse(tool.name, id = "c1"))
      }
    val root = LlmAgent(name = "agent", model = rootModel, tools = listOf(tool))
    val runner = InMemoryRunner(App(appName = "app", rootNode = root))
    val ask = Content(role = Role.USER, parts = listOf(Part(text = CONFIRMATION_WORDS)))
    val confirmationId =
      runner
        .runAsync("u", "s", newMessage = ask)
        .toList()
        .flatMap { it.functionCalls() }
        .single { it.name == FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME }
        .id
    val confirmation =
      FunctionResponse(
        name = FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
        id = confirmationId,
        response = mapOf(ToolConfirmation.CONFIRMED_KEY to true),
      )

    // Act
    val reply = Content(role = Role.USER, parts = listOf(Part(functionResponse = confirmation)))
    runner.runAsync("u", "s", newMessage = reply).toList()

    // Assert: the confirmed call re-runs in its own invocation, so the step keeps the user's turn.
    assertEquals(1, toolInvocations.distinct().size)
    val shape = shapeOf(stepRequests.single())
    assertTrue(CONFIRMATION_WORDS in shape, "user's turn missing: ${redacted(shape)}")
  }

  @Test
  fun runNodeTool_ofLiveWorkflowStep_delegatesAndCallsInOneTurn_stepKeepsWhatWasTypedBefore() =
    runBlocking {
      // Arrange: the caller types, then the step delegates and calls in one turn, so the call is
      // not stored yet when the input-less node starts.
      val typed = CompletableDeferred<Unit>()
      val stepRequests = concurrentMutableListOf<LlmRequest>()
      val stepModel =
        DummyModel("step0") { request ->
          stepRequests += request
          flowOf(LlmResponse(content = modelMessage("done")))
        }
      val step = LlmAgent(name = "step0", model = stepModel, mode = AgentMode.CHAT)
      val tool =
        runNodeTool(withArgs = false)(
          Workflow(name = "order_status", edges = listOf(Edge(Start, step))),
          Signals(),
        )
      val worker = taskWorker()
      val model =
        liveModel(
          onSend = { if (it.parts.any { part -> part.text == TYPED }) typed.complete(Unit) }
        ) {
          typed.await()
          emit(delegateAndCall(worker, emptyMap()))
          awaitCancellation()
        }
      val queue = LiveRequestQueue()
      queue.sendContent(Content(role = Role.USER, parts = listOf(Part(text = TYPED))))

      // Act
      withTimeout(10.seconds) {
        runner(liveDelegatingWorkflow(model, worker, tool)).runLive("u", "s", queue).first { event
          ->
          event.functionResponses().any { it.id == "fc_1" }
        }
      }

      // Assert
      val shape = shapeOf(stepRequests.first())
      assertTrue(TYPED in shape, "typed words missing: ${redacted(shape)}")
    }

  @Test
  fun nodeTool_ofLiveWorkflowStep_delegatesAndCallsWhileASiblingRuns_stepKeepsItsTurn() =
    runBlocking {
      // Arrange: the step delegates and calls `order_status` in one turn while `sibling` runs a
      // node whose input is then the latest event; `sibling` ends, and only then the caller types.
      val sibStarted = CompletableDeferred<Unit>()
      val sibReleased = CompletableDeferred<Unit>()
      val sibEnded = CompletableDeferred<Unit>()
      val signals = Signals()
      val sibModel =
        DummyModel("sib") { _ ->
          flow {
            sibStarted.complete(Unit)
            sibReleased.await()
            emit(LlmResponse(content = modelMessage("sib_done")))
          }
        }
      val sibWorkflow =
        Workflow(
          name = "sibling",
          edges = listOf(Edge(Start, LlmAgent(name = "sib", model = sibModel))),
          inputSchema = ORDER_SCHEMA,
        )
      val sibling =
        DummyTool(name = "sibling") { context, args ->
          mapOf("result" to context.runNode(sibWorkflow, args)).also { sibEnded.complete(Unit) }
        }
      val slowLookup =
        DummyTool(name = "slow_lookup") { _, _ ->
          signals.lookupStarted.complete(Unit)
          signals.heardStored.await()
          mapOf("eta" to "Thursday")
        }
      val stepRequests = concurrentMutableListOf<LlmRequest>()
      val stepModel =
        DummyModel("step0") { request ->
          stepRequests += request
          if (stepRequests.size == 1) flowOf(modelFunctionCallResponse(slowLookup.name, id = "s1"))
          else flowOf(LlmResponse(content = modelMessage("ETA Thursday")))
        }
      val orderStatus =
        NodeTool(
          Workflow(
            name = "order_status",
            edges = listOf(Edge(Start, step()(stepModel, slowLookup))),
            inputSchema = ORDER_SCHEMA,
          )
        )
      val worker = taskWorker()
      val queue = LiveRequestQueue()
      val model =
        liveModel(
          onSend = {
            if (it.parts.any { part -> part.text == CALLER_WORDS })
              signals.heardStored.complete(Unit)
          }
        ) {
          emit(modelFunctionCallResponse(sibling.name, mapOf("order_id" to "S1"), id = "fc_0"))
          sibStarted.await()
          emit(delegateAndCall(worker, mapOf("order_id" to "4417")))
          signals.lookupStarted.await()
          sibReleased.complete(Unit)
          sibEnded.await()
          queue.sendContent(Content(role = Role.USER, parts = listOf(Part(text = CALLER_WORDS))))
          awaitCancellation()
        }

      // Act
      withTimeout(10.seconds) {
        runner(liveDelegatingWorkflow(model, worker, sibling, orderStatus))
          .runLive("u", "s", queue)
          .first { event -> event.functionResponses().any { it.id == "fc_1" } }
      }

      // Assert
      assertEquals(2, stepRequests.size)
      assertKeepsItsTurn(stepRequests.last())
    }

  /** A task agent that finishes at once; delegating to it holds its caller's live turn. */
  private fun taskWorker() =
    LlmAgent(
      name = "worker",
      mode = AgentMode.TASK,
      model =
        DummyModel("worker") { _ ->
          flowOf(modelFunctionCallResponse("finish_task", args = mapOf("result" to "done")))
        },
    )

  /** A live turn that delegates to [worker] and calls `order_status` on [args] as `fc_1`. */
  private fun delegateAndCall(worker: LlmAgent, args: Map<String, Any?>) =
    modelParallelFunctionCallsResponse(
      FunctionCall(name = worker.name, args = mapOf("request" to "go"), id = "t1"),
      FunctionCall(name = "order_status", args = args, id = "fc_1"),
    )

  /** A workflow whose only step is a live chat agent on [model] that may delegate to [worker]. */
  private fun liveDelegatingWorkflow(model: Model, worker: LlmAgent, vararg tools: BaseTool) =
    Workflow(
      name = "wf",
      edges =
        listOf(
          Edge(
            Start,
            LlmAgent(
              name = "agent",
              model = model,
              tools = tools.toList(),
              subAgents = listOf(worker),
              mode = AgentMode.CHAT,
            ),
          )
        ),
    )

  private fun runner(root: Node) = InMemoryRunner(App(appName = "live_app", rootNode = root))

  /**
   * A single-turn agent `helper` on [model] that looks up an order with [lookup], with
   * [includeContents] if set.
   */
  private fun singleTurnHelper(
    model: Model,
    lookup: BaseTool,
    includeContents: LlmAgent.IncludeContents? = null,
  ) =
    LlmAgent(
      name = "helper",
      model = model,
      tools = listOf(lookup),
      mode = AgentMode.SINGLE_TURN,
      includeContents = includeContents,
      inputSchema = ORDER_SCHEMA,
    )

  /** A model that records its [requests], calls `slow_lookup` and then answers. */
  private fun lookupModel(name: String, requests: MutableList<LlmRequest>) =
    DummyModel(name) { request ->
      requests += request
      if (requests.size == 1) flowOf(modelFunctionCallResponse("slow_lookup", id = "${name}_t"))
      else flowOf(LlmResponse(content = modelMessage("ETA Thursday")))
    }

  /**
   * Runs, live, a workflow step whose model calls its single-turn sub-agent `helper` on order
   * `4417` as `fc_1`, with the sub-agents that [subAgents] builds around a `slow_lookup` tool. The
   * caller types [CALLER_WORDS] while that tool runs, and the tool returns once they are stored.
   */
  private fun runStepTypingDuringLookup(subAgents: (BaseTool) -> List<LlmAgent>): Unit =
    runBlocking {
      val lookupStarted = CompletableDeferred<Unit>()
      val stored = CompletableDeferred<Unit>()
      val slowLookup =
        DummyTool(name = "slow_lookup") { _, _ ->
          lookupStarted.complete(Unit)
          stored.await()
          mapOf("eta" to "Thursday")
        }
      val queue = LiveRequestQueue()
      // A typed turn is stored before the model is sent it.
      val model =
        liveModel(
          onSend = { if (it.parts.any { part -> part.text == CALLER_WORDS }) stored.complete(Unit) }
        ) {
          emit(modelFunctionCallResponse("helper", mapOf("order_id" to "4417"), id = "fc_1"))
          lookupStarted.await()
          queue.sendContent(Content(role = Role.USER, parts = listOf(Part(text = CALLER_WORDS))))
          awaitCancellation()
        }
      val step =
        LlmAgent(
          name = "agent",
          model = model,
          subAgents = subAgents(slowLookup),
          mode = AgentMode.CHAT,
        )
      val runner = runner(Workflow(name = "wf", edges = listOf(Edge(Start, step))))
      withTimeout(10.seconds) {
        runner.runLive("u", "s", queue).first { event ->
          event.functionResponses().any { it.id == "fc_1" }
        }
      }
    }

  @Test
  fun singleTurnSubAgent_ofLiveWorkflowStep_callerTypesWhileItsToolRuns_subAgentKeepsItsTurn() {
    // Arrange
    val helperRequests = concurrentMutableListOf<LlmRequest>()

    // Act
    runStepTypingDuringLookup { lookup ->
      listOf(singleTurnHelper(lookupModel("helper", helperRequests), lookup))
    }

    // Assert
    assertEquals(2, helperRequests.size)
    assertKeepsItsTurn(helperRequests.last())
  }

  @Test
  fun singleTurnSubAgent_ofLiveWorkflowStep_handsOffToASibling_callerTypes_siblingKeepsItsTurn() {
    // Arrange: `helper` hands off to `peer`, which replies for it and reads only its own turn.
    val peerRequests = concurrentMutableListOf<LlmRequest>()
    val handoff =
      modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"), "t1")
    val helperModel = DummyModel("helper") { _ -> flowOf(handoff) }

    // Act
    runStepTypingDuringLookup { lookup ->
      listOf(
        singleTurnHelper(helperModel, lookup),
        LlmAgent(
          name = "peer",
          model = lookupModel("peer", peerRequests),
          tools = listOf(lookup),
          includeContents = LlmAgent.IncludeContents.NONE,
        ),
      )
    }

    // Assert
    assertEquals(2, peerRequests.size)
    assertKeepsItsTurn(peerRequests.last())
  }

  @Test
  fun singleTurnSubAgent_inAToolRunNode_explicitDefaultContents_doesNotSeeSpeechAfterRootsCall() =
    runBlocking {
      // Arrange: the caller speaks between the root's call and the step's call to `helper`, which
      // reads the full history; only the root's run hides those words, so helper's must nest in it.
      val stepStarted = CompletableDeferred<Unit>()
      val heardStored = CompletableDeferred<Unit>()
      val lookup = DummyTool(name = "slow_lookup") { _, _ -> "Thursday" }
      val helperRequests = concurrentMutableListOf<LlmRequest>()
      val helperModel = lookupModel("helper", helperRequests)
      val helper = singleTurnHelper(helperModel, lookup, LlmAgent.IncludeContents.DEFAULT)
      var stepCalls = 0
      val stepModel =
        DummyModel("step") { _ ->
          stepCalls += 1
          if (stepCalls > 1) return@DummyModel flowOf(LlmResponse(content = modelMessage("done")))
          flow {
            stepStarted.complete(Unit)
            heardStored.await()
            emit(modelFunctionCallResponse(helper.name, mapOf("order_id" to "4417"), id = "s1"))
          }
        }
      val step =
        LlmAgent(
          name = "step",
          model = stepModel,
          subAgents = listOf(helper),
          mode = AgentMode.SINGLE_TURN,
        )
      val tool =
        NodeTool(
          Workflow(
            name = "order_status",
            edges = listOf(Edge(Start, step)),
            inputSchema = ORDER_SCHEMA,
          )
        )
      val model = liveModel {
        emit(modelFunctionCallResponse(tool.name, mapOf("order_id" to "4417"), id = "fc_1"))
        stepStarted.await()
        emit(LlmResponse(inputTranscription = Transcription(CALLER_WORDS, true)))
        awaitCancellation()
      }
      val runner = runner(liveAgent(model, tool))

      // Act
      withTimeout(10.seconds) {
        runner.runLive("u", "s", LiveRequestQueue()).first { event ->
          if (event.inputTranscription?.finished == true) heardStored.complete(Unit)
          event.functionResponses().any { it.id == "fc_1" }
        }
      }

      // Assert: the words came after the root's call, so the sub-agent's history leaves them out.
      assertEquals(2, helperRequests.size)
      assertKeepsItsTurn(helperRequests.last())
    }

  @Test
  fun nodeTool_withLiveSettings_isDeclaredAndAnsweredWithThem(): Unit = runBlocking {
    // Arrange
    val sent = mutableListOf<FunctionResponse>()
    val queue = LiveRequestQueue()
    val model =
      callingModel("child") { answer ->
        sent += answer
        queue.close()
      }
    val tool =
      NodeTool(
        node<Unit, String>("child") { _, _ -> "C" },
        behavior = Behavior.BLOCKING,
        responseScheduling = FunctionResponseScheduling.WHEN_IDLE,
      )
    val runner = InMemoryRunner(App(appName = "live_app", rootNode = liveAgent(model, tool)))

    // Act
    withTimeout(10.seconds) { runner.runLive("u", "s", queue).toList() }

    // Assert: the model sees the tool as blocking and hears its answer when idle.
    val declared =
      model.connectRequests.first().config.tools.orEmpty().flatMap {
        it.functionDeclarations.orEmpty()
      }
    assertEquals(Behavior.BLOCKING, declared.single { it.name == "child" }.behavior)
    assertEquals(
      listOf(mapOf("result" to "C") to FunctionResponseScheduling.WHEN_IDLE),
      sent.map { it.response to it.scheduling },
    )
  }

  companion object {
    private val PENDING_ANSWER: Map<String, Any?> =
      mapOf("status" to "The function is running asynchronously and the results are pending.")
    private const val CALLER_WORDS = "Hello, are you still there?"
    private const val TYPED = "My order is 4417."
    private const val CONFIRMATION_WORDS = "Yes, check order 4417."
    private val ORDER_SCHEMA =
      Schema(type = Type.OBJECT, properties = mapOf("order_id" to Schema(type = Type.STRING)))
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
