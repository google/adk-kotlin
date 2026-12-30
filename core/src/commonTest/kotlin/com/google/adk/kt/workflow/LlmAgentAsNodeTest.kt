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
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/** A model that records the request contents it receives, so a test can see what the agent saw. */
private class RecordingModel(
  private val captured: MutableList<Content>,
  private val responseContent: Content =
    Content(role = Role.MODEL, parts = listOf(Part(text = "done"))),
) : Model {
  constructor(
    captured: MutableList<Content>,
    responseText: String,
  ) : this(captured, Content(role = Role.MODEL, parts = listOf(Part(text = responseText))))

  override val name = "recording"

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
    captured.clear()
    captured.addAll(request.contents)
    return flowOf(LlmResponse(content = responseContent))
  }
}

private data class NodeResult(val output: Any?)

/** Asks the user for input, which pauses the workflow until the answer arrives. */
private class AskForInputNode(override val name: String, private val interruptId: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(RequestInput(interruptId = interruptId, message = "name?"))
  }
}

/** The user's answer to the input request [interruptId]. */
private fun inputAnswer(interruptId: String, response: Map<String, Any?>) =
  Content(
    role = Role.USER,
    parts =
      listOf(
        Part(
          functionResponse =
            FunctionResponse(
              id = interruptId,
              name = RequestInput.FUNCTION_CALL_NAME,
              response = response,
            )
        )
      ),
  )

/** Runs `ask -> agent` resumably: the first turn pauses on the request, the second answers it. */
private suspend fun runAgentAfterAnsweredRequest(agent: LlmAgent): List<Event> {
  val ask = AskForInputNode("ask", "ask_1")
  val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, agent)))
  val runner =
    InMemoryRunner(
      app =
        App(
          appName = "app",
          rootNode = workflow,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
    )
  val paused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
  check(paused.isNotEmpty()) { "the first turn produced no events to resume from" }
  return runner
    .runAsync("u", "s", newMessage = inputAnswer("ask_1", mapOf("name" to "John")))
    .toList()
}

/**
 * A minimal non-[LlmAgent] agent that emits one model turn, to exercise base [BaseAgent.runNode].
 */
private class BaseNodeEchoAgent(name: String, private val text: String) : BaseAgent(name = name) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
    emit(
      Event(author = name, content = Content(role = Role.MODEL, parts = listOf(Part(text = text))))
    )
  }
}

/** Records whether it ran, so a test can tell whether its predecessor triggered it. */
private class RanFlagNode(override val name: String) : Node {
  var ran = false
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { ran = true }
}

/** Records the input handed to it by its predecessor. */
private class CaptureNode(override val name: String) : Node {
  var captured: Any? = null
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    captured = nodeInput
  }
}

/**
 * Runs [node] inside a workflow, chained to a capture node, and returns the output the node handed
 * downstream. A message-as-output node delivers its value off the wire (on the node context, not on
 * the emitted event), so its output is observed through the successor it feeds.
 */
private suspend fun runNodeAsRoot(
  node: Node,
  context: InvocationContext,
  eventSink: EventSink,
  nodeInput: Any? = null,
): NodeResult {
  val capture = CaptureNode(name = "capture")
  val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, node), Edge(node, capture)))
  val inputContext =
    if (nodeInput != null) {
      val content =
        when (nodeInput) {
          is Content -> nodeInput
          is String -> Content(role = Role.USER, parts = listOf(Part(text = nodeInput)))
          else -> null
        }
      context.copy(userContent = content)
    } else {
      context
    }
  workflow.runAsync(inputContext).collect { event -> eventSink.send(event, null) }
  return NodeResult(capture.captured)
}

/** Answers each call with the next of [responses] and records every request it receives. */
private class ScriptedModel(private vararg val responses: Content) : Model {
  val requests = mutableListOf<LlmRequest>()

  override val name = "scripted"

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
    requests += request
    val content = responses.getOrElse(requests.size - 1) { Content.fromText(Role.MODEL, "extra") }
    return flowOf(LlmResponse(content = content))
  }
}

/** A model turn that calls the long-running `approve` tool with call [id]. */
private fun approveCall(id: String) =
  Content(
    role = Role.MODEL,
    parts = listOf(Part(functionCall = FunctionCall("approve", emptyMap(), id = id))),
  )

/** The user's answer to the long-running `approve` call [id]. */
private fun approveAnswer(id: String): Content {
  val answer = FunctionResponse(id = id, name = "approve", response = mapOf("ok" to true))
  return Content(role = Role.USER, parts = listOf(Part(functionResponse = answer)))
}

/**
 * Runs single-turn `worker_a` and `worker_b` at once on `INPUT_A` and `INPUT_B`, both pausing on a
 * long-running call, resumes them, and returns each worker's model requests.
 */
private suspend fun resumedParallelWorkerRequests(
  useSubBranch: Boolean
): Pair<List<LlmRequest>, List<LlmRequest>> {
  val modelA = ScriptedModel(approveCall("call_a"), Content.fromText(Role.MODEL, "done-a"))
  val modelB = ScriptedModel(approveCall("call_b"), Content.fromText(Role.MODEL, "done-b"))
  val gate = DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })
  val workerA =
    LlmAgent(name = "worker_a", model = modelA, mode = AgentMode.SINGLE_TURN, tools = listOf(gate))
  val workerB =
    LlmAgent(name = "worker_b", model = modelB, mode = AgentMode.SINGLE_TURN, tools = listOf(gate))
  val fanOut =
    FanOutNode("fanout") {
      coroutineScope {
        awaitAll(
          async { runNode(workerA, "INPUT_A", runId = "a", useSubBranch = useSubBranch) },
          async { runNode(workerB, "INPUT_B", runId = "b", useSubBranch = useSubBranch) },
        )
      }
    }
  val runner =
    InMemoryRunner(
      app =
        App(
          "app",
          rootNode = Workflow("wf", listOf(Edge(Start, fanOut))),
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
    )
  val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
  val answers =
    Content(
      role = Role.USER,
      parts = (approveAnswer("call_a").parts + approveAnswer("call_b").parts),
    )
  val unusedResumed = runner.runAsync("u", "s", newMessage = answers).toList()
  return modelA.requests to modelB.requests
}

/**
 * Checks that a worker's resumed request opens with [own] and holds neither [other] nor the user
 * message.
 */
private fun assertOwnInputOnResume(requests: List<LlmRequest>, own: String, other: String) {
  assertEquals(2, requests.size, own)
  assertEquals(listOf(own), requests[1].contents.first().parts.mapNotNull { it.text }, own)
  assertTrue(other !in textsOf(requests[1]), own)
  assertTrue("go" !in textsOf(requests[1]), own)
}

/** The texts of every part of every content in [request]. */
private fun textsOf(request: LlmRequest): List<String> =
  request.contents.flatMap { it.parts }.mapNotNull { it.text }

/**
 * A node that emits [note] as a model turn, if given, and then runs [run], which starts children.
 */
private class FanOutNode(
  override val name: String,
  private val note: String? = null,
  private val run: suspend Context.() -> Unit,
) : Node {
  override val rerunOnResume = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    if (note != null) emit(Event(author = name, content = Content.fromText(Role.MODEL, note)))
    context.run()
  }
}

/** An agent that emits a user turn of its own, then runs [inner] as its sub-agent. */
private class NoteThenRunAgent(private val inner: LlmAgent) :
  BaseAgent(name = "noter", subAgents = listOf(inner)) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
    emit(
      Event(
        invocationId = context.invocationId,
        author = Role.USER,
        content = Content.fromText(Role.USER, "a note from my node"),
      )
    )
    emitAll(inner.runAsync(context))
  }
}

/** An agent that completes [done] when it finishes, and starts only after [after] completes. */
private fun orderedWorker(
  name: String,
  model: Model,
  includeContents: LlmAgent.IncludeContents,
  done: CompletableDeferred<Unit>? = null,
  after: CompletableDeferred<Unit>? = null,
) =
  LlmAgent(
    name = name,
    model = model,
    includeContents = includeContents,
    beforeAgentCallbacks =
      listOfNotNull(
        after?.let { gate ->
          BeforeAgentCallback { _ ->
            gate.await()
            CallbackChoice.Continue(EventActions())
          }
        }
      ),
    afterAgentCallbacks =
      listOfNotNull(
        done?.let { signal ->
          AfterAgentCallback { _ ->
            signal.complete(Unit)
            CallbackChoice.Continue(Unit)
          }
        }
      ),
  )

/**
 * Runs [firstCall] on the first request to simulate a failure or stall, and replies with [answer]
 * on later requests.
 */
private class FlakyFirstCallModel(
  private val firstCall: Flow<LlmResponse>,
  private val answer: Content,
) : Model {
  override val name = "flaky"
  var calls = 0
    private set

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
    calls++
    return if (calls == 1) firstCall else flowOf(LlmResponse(content = answer))
  }
}

/** A model call that fails, simulating an unavailable backend. */
private fun failingCall(): Flow<LlmResponse> = flow { throw IllegalStateException("unavailable") }

/** A model call that never answers, simulating a hung backend. */
private fun stalledCall(): Flow<LlmResponse> = flow { awaitCancellation() }

/** Retries once with no delay so tests never wait on backoff. */
private val RETRY_ONCE = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)

/**
 * Runs a workflow of [edges] as the app root with the user message "go" and returns its events.
 * Fails if the run never finishes.
 */
private suspend fun runInApp(vararg edges: Edge): List<Event> =
  withTimeout(10.seconds) {
    InMemoryRunner(app = App("app", rootNode = Workflow("wf", edges.toList())))
      .runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go"))
      .toList()
  }

class LlmAgentAsNodeTest {

  @Test
  fun nodeFlags_llmAgent_matchPythonSingleTurnDefaults() {
    // Arrange
    val agent = LlmAgent(name = "a", model = RecordingModel(mutableListOf()))

    // Assert
    assertTrue(agent.rerunOnResume)
    assertFalse(agent.waitForOutput)
  }

  @Test
  fun runNode_stringOutputSchema_returnsPlainTextVerbatim() = runBlocking {
    // Arrange: plain text that is not JSON is kept as-is under a string schema.
    val agent =
      LlmAgent(
        name = "a",
        model = RecordingModel(mutableListOf(), responseText = "The answer is 42"),
        outputSchema = Schema(type = Type.STRING),
      )

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> })

    // Assert
    assertEquals("The answer is 42", result.output)
  }

  @Test
  fun runNode_quotedStringAnswer_decodesTheJsonString() = runBlocking {
    // Arrange: in JSON mode the model wraps a string answer in quotes.
    val agent =
      LlmAgent(
        name = "a",
        model = RecordingModel(mutableListOf(), responseText = "\"Paris\""),
        outputSchema = Schema(type = Type.STRING),
        outputKey = "city",
      )
    val events = mutableListOf<Event>()

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { event, _ -> events.add(event) })

    // Assert
    assertEquals("Paris", result.output)
    assertEquals("Paris", events.single { it.content != null }.actions.stateDelta["city"])
  }

  @Test
  fun runNode_numberAnswerWithStringSchema_keepsRawText() = runBlocking {
    // Arrange: the answer decodes to a number, which fails the string schema.
    val agent =
      LlmAgent(
        name = "a",
        model = RecordingModel(mutableListOf(), responseText = "42"),
        outputSchema = Schema(type = Type.STRING),
      )

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> })

    // Assert
    assertEquals("42", result.output)
  }

  @Test
  fun runNode_textInput_isFedAsUserTurn() = runBlocking {
    // Arrange: node output uses `output` not `content`, reaching an agent only via a user turn.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))

    // Act
    val unused =
      runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = "translate this")

    // Assert: the agent saw its input as a user turn.
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf("translate this"), texts)
  }

  @Test
  fun runNode_contentInput_isRetaggedAsUserTurn() = runBlocking {
    // Arrange
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))
    val input = Content(role = Role.MODEL, parts = listOf(Part(text = "from upstream")))

    // Act
    val unused = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = input)

    // Assert: a Content input is re-tagged as the user's turn and reaches the agent.
    val roles = captured.map { it.role }
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf(Role.USER), roles)
    assertEquals(listOf("from upstream"), texts)
  }

  @Test
  fun runNode_mapInput_rendersAsJson() = runBlocking {
    // Arrange: a node that receives a map feeds its JSON text as the user turn.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))
    val context = testInvocationContext()
    val nodeCtx = Context(invocationContext = context, node = agent, eventSink = { _, _ -> })

    // Act
    val unused = agent.runNode(nodeCtx, mapOf("city" to "Kraków", "days" to 3)).toList()

    // Assert: non-ASCII text is preserved.
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf("{\"city\":\"Kraków\",\"days\":3}"), texts)
  }

  @Test
  fun runNode_listAndNestedMapInput_rendersAsJson() = runBlocking {
    // Arrange
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))
    val nodeCtx =
      Context(invocationContext = testInvocationContext(), node = agent, eventSink = { _, _ -> })

    // Act
    val unused = agent.runNode(nodeCtx, listOf(1, mapOf("tags" to listOf("a", "b")))).toList()

    // Assert
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf("[1,{\"tags\":[\"a\",\"b\"]}]"), texts)
  }

  @Test
  fun runNode_secondAgentNode_receivesFirstAnswerAsUserTurn() = runBlocking {
    // Arrange
    val firstRequest = mutableListOf<Content>()
    val secondRequest = mutableListOf<Content>()
    val first = LlmAgent(name = "first", model = RecordingModel(firstRequest, "Paris"))
    val second = LlmAgent(name = "second", model = RecordingModel(secondRequest, "done"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, first), Edge(first, second)))
    val context =
      testInvocationContext(
        userContent = Content(role = Role.USER, parts = listOf(Part(text = "Capital of France?")))
      )

    // Act
    val unused = workflow.runAsync(context).toList()

    // Assert: the second agent's user turn is the first agent's answer.
    assertEquals(listOf("Paris"), secondRequest.flatMap { it.parts }.mapNotNull { it.text })
  }

  @Test
  fun runAsync_fannedOutNodeWithFullHistory_doesNotSeeItsPredecessorsTurn() = runBlocking {
    // Arrange: `first` fans out to two nodes, which puts `second` on its own sub-branch.
    val secondRequest = mutableListOf<Content>()
    val first = LlmAgent(name = "first", model = RecordingModel(mutableListOf(), "Paris"))
    val second =
      LlmAgent(
        name = "second",
        model = RecordingModel(secondRequest),
        includeContents = LlmAgent.IncludeContents.DEFAULT,
      )
    val other = RanFlagNode("other")
    val edges = listOf(Edge(Start, first), Edge(first, second), Edge(first, other))
    val runner = InMemoryRunner(app = App("app", rootNode = Workflow("wf", edges)))

    // Act
    val unused =
      runner
        .runAsync("u", "s", newMessage = Content.fromText(Role.USER, "Capital of France?"))
        .toList()

    // Assert
    assertTrue(other.ran)
    assertEquals(
      listOf("Capital of France?", "Paris"),
      secondRequest.flatMap { it.parts }.mapNotNull { it.text },
    )
  }

  @Test
  fun runNode_nullInput_injectsNoUserTurn() = runBlocking {
    // Arrange
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))

    // Act
    val unused = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = null)

    // Assert: nothing is injected, so the agent sees no user turn.
    assertTrue(captured.isEmpty())
  }

  @Test
  fun runAsync_firstNodeAgent_seesUserMessageOnce() = runBlocking {
    // Arrange: runner and node both supply the user input, so a history-free agent sees it once.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "process_request", model = RecordingModel(captured))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, agent)))
    val runner = InMemoryRunner(app = App("app", rootNode = workflow))

    // Act
    val unused =
      runner
        .runAsync("u", "s", newMessage = Content.fromText(Role.USER, "I want 3 days off"))
        .toList()

    // Assert
    assertEquals(1, captured.size)
    assertEquals(Role.USER, captured.single().role)
    assertEquals(listOf("I want 3 days off"), captured.single().parts.mapNotNull { it.text })
  }

  @Test
  fun runNode_defaultIncludeContents_runsHistoryFree() = runBlocking {
    // Arrange: an agent added directly as a history-free node must not see prior root history.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))
    val context = testInvocationContext()
    context.session.events.add(
      Event(
        author = "user",
        content = Content(role = Role.USER, parts = listOf(Part(text = "earlier question"))),
      )
    )
    context.session.events.add(
      Event(
        author = "root",
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "earlier answer"))),
      )
    )

    // Act: the LlmAgent runs as the node itself.
    val unused = runNodeAsRoot(agent, context, { _, _ -> }, nodeInput = "current task")

    // Assert: it saw only its injected node_input, not the prior root history.
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf("current task"), texts)
  }

  @Test
  fun runNode_agentWithParent_keepsHistoryWithoutInjectingInput() = runBlocking {
    // Arrange: an agent with a parent converses with the session, as a sub-agent does.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))
    val unusedParent =
      LlmAgent(name = "lead", model = RecordingModel(mutableListOf()), subAgents = listOf(agent))
    val context = testInvocationContext()
    context.session.events.add(
      Event(
        author = "user",
        content = Content(role = Role.USER, parts = listOf(Part(text = "earlier question"))),
      )
    )

    // Act
    val result = runNodeAsRoot(agent, context, { _, _ -> }, nodeInput = "current task")

    // Assert: the model gets the history but not the node input, and the node gives no output.
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf("earlier question"), texts)
    assertNull(result.output)
  }

  @Test
  fun runNode_explicitIncludeContentsDefault_preservesHistory() = runBlocking {
    // Arrange: explicit includeContents DEFAULT keeps prior history rather than forcing NONE.
    val captured = mutableListOf<Content>()
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(captured),
        includeContents = LlmAgent.IncludeContents.DEFAULT,
      )
    val context = testInvocationContext()
    context.session.events.add(
      Event(
        author = "user",
        content = Content(role = Role.USER, parts = listOf(Part(text = "earlier question"))),
      )
    )
    context.session.events.add(
      Event(
        author = "worker",
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "earlier answer"))),
      )
    )

    // Act
    val unused = runNodeAsRoot(agent, context, { _, _ -> }, nodeInput = "current task")

    // Assert: explicit DEFAULT preserves prior history alongside the injected user turn.
    val texts = captured.flatMap { it.parts }.mapNotNull { it.text }
    assertEquals(listOf("earlier question", "earlier answer", "current task"), texts)
  }

  @Test
  fun runAsync_nodeAfterAnsweredRequest_seesOnlyAnswerAsUserTurn() = runBlocking {
    // Arrange: the resuming answer is a function response a history-free agent cannot see alone.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "writer", model = RecordingModel(captured, "hello John"))

    // Act
    val events = runAgentAfterAnsweredRequest(agent)

    // Assert
    val replies = events.filter { it.author == "writer" }.map { it.contentText() }
    assertEquals(listOf("hello John"), replies.filter { it.isNotEmpty() })
    assertEquals(
      listOf("{\"name\":\"John\"}"),
      captured.flatMap { it.parts }.mapNotNull { it.text },
    )
  }

  @Test
  fun runAsync_nodeWithHistoryAfterAnsweredRequest_endsOnAnswerAsUserTurn() = runBlocking {
    // Arrange: with history, injected input stays last so the answer is not a dangling response.
    val captured = mutableListOf<Content>()
    val agent =
      LlmAgent(
        name = "writer",
        model = RecordingModel(captured, "hello John"),
        includeContents = LlmAgent.IncludeContents.DEFAULT,
      )

    // Act
    val events = runAgentAfterAnsweredRequest(agent)

    // Assert
    val replies = events.filter { it.author == "writer" }.map { it.contentText() }
    assertEquals(listOf("hello John"), replies.filter { it.isNotEmpty() })
    assertEquals(Role.USER, captured.last().role)
    assertEquals(listOf("{\"name\":\"John\"}"), captured.last().parts.mapNotNull { it.text })
  }

  @Test
  fun runNode_inputEvent_inheritsBranch() = runBlocking {
    // Arrange: the injected user turn inherits the node's branch so parallel branches stay apart.
    val ic = testInvocationContext(branch = "parent.worker@1")
    var branchSeen: String? = null
    val model =
      DummyModel("m") {
        branchSeen = ic.session.events.last { it.author == Role.USER }.branch
        flowOf(LlmResponse(content = Content.fromText(Role.MODEL, "done")))
      }
    val agent = LlmAgent(name = "worker", model = model)
    val nodeCtx = Context(invocationContext = ic, node = agent, eventSink = { _, _ -> })

    // Act
    val unused = agent.runNode(nodeCtx, "scoped input").toList()

    // Assert
    assertEquals("parent.worker@1", branchSeen)
  }

  @Test
  fun runNode_injectedInput_isRemovedAfterTheRun() = runBlocking {
    // Arrange: a later node on the same branch must not see this node's input.
    val captured = mutableListOf<Content>()
    val agent = LlmAgent(name = "worker", model = RecordingModel(captured))
    val ic = testInvocationContext()
    val before = ic.session.events.toList()
    val nodeCtx = Context(invocationContext = ic, node = agent, eventSink = { _, _ -> })

    // Act
    val unused = agent.runNode(nodeCtx, "one-off input").toList()

    // Assert
    assertEquals(listOf("one-off input"), captured.flatMap { it.parts }.mapNotNull { it.text })
    assertEquals(before, ic.session.events.toList())
  }

  @Test
  fun runNode_modelFails_stillRemovesInjectedInput() = runBlocking {
    // Arrange
    val model = DummyModel("m") { throw IllegalStateException("503 unavailable") }
    val agent = LlmAgent(name = "worker", model = model)
    val ic = testInvocationContext()
    val before = ic.session.events.toList()
    val nodeCtx = Context(invocationContext = ic, node = agent, eventSink = { _, _ -> })

    // Act
    assertFailsWith<IllegalStateException> { agent.runNode(nodeCtx, "one-off input").toList() }

    // Assert
    assertEquals(before, ic.session.events.toList())
  }

  @Test
  fun runNode_thoughtParts_areFilteredFromOutputAndStateDelta() = runBlocking {
    // Arrange: thought parts are excluded from both the node's output and outputKey state delta.
    val responseWithThought =
      Content(
        role = Role.MODEL,
        parts =
          listOf(Part(text = "internal reasoning", thought = true), Part(text = "visible answer")),
      )
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseContent = responseWithThought),
        outputKey = "summary",
      )
    val events = mutableListOf<Event>()

    // Act
    val result =
      runNodeAsRoot(
        agent,
        testInvocationContext(),
        { event, _ -> events.add(event) },
        nodeInput = "go",
      )

    // Assert
    assertEquals("visible answer", result.output)
    assertEquals(
      "visible answer",
      events.single { it.content != null }.actions.stateDelta["summary"],
    )
  }

  @Test
  fun runNode_toolCall_finishesBeforeFinalOutput() = runBlocking {
    // Arrange: tool events carry no output; only the final text turn is marked messageAsOutput.
    val toolCall =
      Content(
        role = Role.MODEL,
        parts = listOf(Part(functionCall = FunctionCall("lookup", emptyMap(), id = "call_1"))),
      )
    val finalReply = Content(role = Role.MODEL, parts = listOf(Part(text = "It is 72")))
    val agent =
      LlmAgent(
        name = "worker",
        model =
          DummyModel.createSequential(
            "m",
            listOf(LlmResponse(content = toolCall), LlmResponse(content = finalReply)),
          ),
        tools = listOf(DummyTool("lookup", onRun = { _, _ -> mapOf("temp" to 72) })),
      )
    val events = mutableListOf<Event>()

    // Act
    val result =
      runNodeAsRoot(
        agent,
        testInvocationContext(),
        { event, _ -> events.add(event) },
        nodeInput = "go",
      )

    // Assert
    assertEquals("It is 72", result.output)
    val contentEvents = events.filter { it.content != null }
    assertEquals(3, contentEvents.size)
    assertFalse(contentEvents[0].nodeInfo?.messageAsOutput == true)
    assertFalse(contentEvents[1].nodeInfo?.messageAsOutput == true)
    assertTrue(contentEvents[2].nodeInfo?.messageAsOutput == true)
  }

  @Test
  fun runNode_output_isDeliveredOnExactlyOneEvent() = runBlocking {
    // Arrange: a message-as-output node emits its answer once on the content event, not twice.
    val agent =
      LlmAgent(name = "worker", model = RecordingModel(mutableListOf(), responseText = "hi"))
    val events = mutableListOf<Event>()
    val sink = EventSink { event, _ -> events.add(event) }

    // Act
    val unused = runNodeAsRoot(agent, testInvocationContext(), sink, nodeInput = "go")

    // Assert: one event carries the answer on message-as-output content with no `output` field.
    val outputBearing = events.filter {
      it.output != null || it.nodeInfo?.outputFor?.isNotEmpty() == true
    }
    assertEquals(1, outputBearing.size)
    val outputEvent = outputBearing.single()
    assertNull(outputEvent.output)
    assertTrue(outputEvent.nodeInfo?.messageAsOutput == true)
    assertEquals("hi", outputEvent.content?.parts?.mapNotNull { it.text }?.joinToString(""))
  }

  @Test
  fun runNode_answerNotMatchingSchema_failsWithoutQuotingModelText() = runBlocking {
    // Arrange: the schema requires an object while the model returns prose, failing validation.
    val schema = Schema(type = Type.OBJECT, properties = mapOf("n" to Schema(type = Type.INTEGER)))
    val answer = "sorry, I do not know"
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseText = answer),
        outputSchema = schema,
      )
    val events = mutableListOf<Event>()
    val sink = EventSink { event, _ -> events.add(event) }

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        runNodeAsRoot(agent, testInvocationContext(), sink)
      }

    // Assert: the engine rejects the output without repeating the model text in events or errors.
    assertContains(error.message.orEmpty(), "validation error")
    assertFalse(error.message.orEmpty().contains(answer))
    assertTrue(events.none { it.errorMessage.orEmpty().contains(answer) })
  }

  @Test
  fun runNode_noModelTurn_stillTriggersSuccessor() = runBlocking {
    // Arrange: capped at one step, the agent's only turn is a tool call, so it produces no output.
    val toolCall =
      Content(
        role = Role.MODEL,
        parts = listOf(Part(functionCall = FunctionCall("dummy_tool", emptyMap(), id = "call_1"))),
      )
    val agent =
      LlmAgent(
        name = "worker",
        model = DummyModel.createSequential("m", listOf(LlmResponse(content = toolCall))),
        tools = listOf(DummyTool()),
        maxSteps = 1,
      )
    val successor = RanFlagNode("after")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, agent), Edge(agent, successor)))

    // Act
    workflow.runAsync(testInvocationContext()).collect {}

    // Assert: the node finishes instead of waiting for missing output so the graph continues.
    assertTrue(successor.ran)
  }

  @Test
  fun runNode_nonLlmAgent_forwardsItsEvents() = runBlocking {
    // Arrange: a non-LlmAgent uses base runNode to drive runAsync and stamp author and node path.
    val agent = BaseNodeEchoAgent(name = "echo", text = "hello from base")
    val events = mutableListOf<Event>()
    val sink = EventSink { event, _ -> events.add(event) }

    // Act
    val unused = runNodeAsRoot(agent, testInvocationContext(), sink)

    // Assert: the agent's event is forwarded, attributed to the agent, and placed at its node path.
    val agentEvents = events.filter { it.content != null }
    val texts = agentEvents.flatMap { it.content?.parts.orEmpty() }.mapNotNull { it.text }
    assertEquals(listOf("hello from base"), texts)
    assertTrue(agentEvents.all { it.author == "echo" })
    assertTrue(agentEvents.all { it.nodeInfo?.path?.contains("echo") == true })
  }

  @Test
  fun runNode_outputSchemaAndOutputKey_writesParsedValueToBoth() = runBlocking {
    // Arrange
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf("title" to Schema(type = Type.STRING), "count" to Schema(type = Type.INTEGER)),
        required = listOf("title", "count"),
      )
    val agent =
      LlmAgent(
        name = "writer",
        model =
          RecordingModel(mutableListOf(), responseText = "{\"title\": \"Story\", \"count\": 3}"),
        outputSchema = schema,
        outputKey = "story_meta",
      )
    val events = mutableListOf<Event>()

    // Act
    val result =
      runNodeAsRoot(
        agent,
        testInvocationContext(),
        { event, _ -> events.add(event) },
        nodeInput = "write",
      )

    // Assert
    val expected = mapOf("title" to "Story", "count" to 3L)
    assertEquals(expected, result.output)
    assertEquals(expected, events.single { it.content != null }.actions.stateDelta["story_meta"])
  }

  @Test
  fun runNode_fencedAnswerWithOutputSchema_writesParsedValueToBoth() = runBlocking {
    // Arrange
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("title" to Schema(type = Type.STRING)),
        required = listOf("title"),
      )
    val agent =
      LlmAgent(
        name = "writer",
        model =
          RecordingModel(mutableListOf(), responseText = "```json\n{\"title\": \"Story\"}\n```"),
        outputSchema = schema,
        outputKey = "story_meta",
      )
    val events = mutableListOf<Event>()

    // Act
    val result =
      runNodeAsRoot(
        agent,
        testInvocationContext(),
        { event, _ -> events.add(event) },
        nodeInput = "write",
      )

    // Assert
    val expected = mapOf("title" to "Story")
    assertEquals(expected, result.output)
    assertEquals(expected, events.single { it.content != null }.actions.stateDelta["story_meta"])
  }

  @Test
  fun runNode_undeclaredKeyInAnswer_failsNode() = runBlocking {
    // Arrange: an object answer may only carry the keys its schema declares.
    val schema =
      Schema(type = Type.OBJECT, properties = mapOf("title" to Schema(type = Type.STRING)))
    val agent =
      LlmAgent(
        name = "writer",
        model =
          RecordingModel(
            mutableListOf(),
            responseText = "{\"title\": \"Story\", \"extra\": \"x\"}",
          ),
        outputSchema = schema,
        outputKey = "story_meta",
      )

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = "write")
      }

    // Assert
    assertContains(error.message.orEmpty(), "validation error")
  }

  @Test
  fun runNode_textWithLongRunningCall_savesTextToOutputKey() = runBlocking {
    // Arrange: text alongside a long-running call is a final response, though not the node output.
    val text = "Checking with the user."
    val turn =
      Content(
        role = Role.MODEL,
        parts =
          listOf(
            Part(text = text),
            Part(functionCall = FunctionCall("ask", emptyMap(), id = "call_1")),
          ),
      )
    val agent =
      LlmAgent(
        name = "worker",
        model = DummyModel.createSequential("m", listOf(LlmResponse(content = turn))),
        tools = listOf(DummyTool(name = "ask", isLongRunning = true, onRun = { _, _ -> Unit })),
        outputKey = "answer",
        maxSteps = 1,
      )
    val events = mutableListOf<Event>()

    // Act
    val unused =
      runNodeAsRoot(
        agent,
        testInvocationContext(),
        { event, _ -> events.add(event) },
        nodeInput = "go",
      )

    // Assert
    val turnEvent = events.single { event ->
      event.content?.parts.orEmpty().any { it.text == text }
    }
    assertEquals(text, turnEvent.actions.stateDelta["answer"])
    assertFalse(turnEvent.nodeInfo?.messageAsOutput == true)
  }

  @Test
  fun runNode_outputSchema_carriesParsedValueWithoutMessageFlag() = runBlocking {
    // Arrange
    val schema = Schema(type = Type.OBJECT, properties = mapOf("n" to Schema(type = Type.INTEGER)))
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseText = """{"n": 7}"""),
        outputSchema = schema,
      )
    val events = mutableListOf<Event>()

    // Act
    val result =
      runNodeAsRoot(
        agent,
        testInvocationContext(),
        { event, _ -> events.add(event) },
        nodeInput = "go",
      )

    // Assert
    val answer = events.single { it.contentText() == """{"n": 7}""" }
    assertEquals(mapOf("n" to 7L), answer.output)
    assertFalse(answer.nodeInfo?.messageAsOutput == true)
    assertEquals(mapOf("n" to 7L), result.output)
  }

  @Test
  fun runNode_blankAnswerWithOutputSchema_producesNoOutput() = runBlocking {
    // Arrange
    val schema = Schema(type = Type.OBJECT, properties = mapOf("n" to Schema(type = Type.INTEGER)))
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseText = "   "),
        outputSchema = schema,
      )

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = "go")

    // Assert
    assertNull(result.output)
  }

  @Test
  fun runNode_quotedNumberForIntegerProperty_failsNode() = runBlocking {
    // Arrange: validation is strict, so the text "7" is not an integer.
    val schema = Schema(type = Type.OBJECT, properties = mapOf("n" to Schema(type = Type.INTEGER)))
    val agent =
      LlmAgent(
        name = "counter",
        model = RecordingModel(mutableListOf(), responseText = """{"n": "7"}"""),
        outputSchema = schema,
      )

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        runNodeAsRoot(agent, testInvocationContext(), { _, _ -> })
      }

    // Assert
    assertContains(error.message.orEmpty(), "validation error")
  }

  @Test
  fun runNode_arrayOutputSchema_parsesJsonArray() = runBlocking {
    // Arrange
    val schema = Schema(type = Type.ARRAY, items = Schema(type = Type.INTEGER))
    val agent =
      LlmAgent(
        name = "numbers",
        model = RecordingModel(mutableListOf(), responseText = "[1, 2, 3]"),
        outputSchema = schema,
      )

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> })

    // Assert
    assertEquals(listOf(1L, 2L, 3L), result.output)
  }

  @Test
  fun runAsync_firstNodeAgentWithFullHistory_seesUserMessageOnce() = runBlocking {
    // Arrange: the runner records the user message, which is also the first node's input.
    val captured = mutableListOf<Content>()
    val agent =
      LlmAgent(
        name = "process_request",
        model = RecordingModel(captured),
        includeContents = LlmAgent.IncludeContents.DEFAULT,
      )
    val runner =
      InMemoryRunner(app = App("app", rootNode = Workflow("wf", listOf(Edge(Start, agent)))))

    // Act
    val unused =
      runner
        .runAsync("u", "s", newMessage = Content.fromText(Role.USER, "I want 3 days off"))
        .toList()

    // Assert
    assertEquals(listOf("I want 3 days off"), captured.flatMap { it.parts }.mapNotNull { it.text })
  }

  @Test
  fun runAsync_resumedFirstNodeWithFullHistory_seesTheUserMessageOnce() = runBlocking {
    // Arrange: the first node's input is the user message the runner recorded.
    val model = ScriptedModel(approveCall("call_1"), Content.fromText(Role.MODEL, "approved"))
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        includeContents = LlmAgent.IncludeContents.DEFAULT,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val runner =
      InMemoryRunner(
        app =
          App(
            "app",
            rootNode = Workflow("wf", listOf(Edge(Start, agent))),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
          )
      )
    val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()

    // Act
    val unusedResumed = runner.runAsync("u", "s", newMessage = approveAnswer("call_1")).toList()

    // Assert: unlike Python, which adds it again, the recorded message is not restored twice.
    assertEquals(listOf("go"), textsOf(model.requests[0]))
    assertEquals(listOf("go"), textsOf(model.requests[1]))
  }

  @Test
  fun runNode_resumedNodeAfterARewind_restoresItsInputBeforeItsActiveEvent() = runBlocking {
    // Arrange: as in Python's test, an earlier event of the node in this invocation was rewound.
    val path = "root@1/worker@1"
    val session = testSession()
    val ic = testInvocationContext(session = session, invocationId = "inv-2")
    val rewound =
      Event(
        invocationId = "inv-2",
        author = "worker",
        content = Content.fromText(Role.MODEL, "old"),
        nodeInfo = NodeInfo(path),
        timestamp = 10,
      )
    val marker =
      Event(
        invocationId = "inv-rewind",
        author = Role.USER,
        actions = EventActions(rewindBeforeInvocationId = "inv-2"),
        timestamp = 15,
      )
    val active =
      Event(
        invocationId = "inv-2",
        author = "worker",
        content = Content.fromText(Role.MODEL, "active"),
        nodeInfo = NodeInfo(path),
        timestamp = 25,
      )
    val answer =
      Event(
        invocationId = "inv-2",
        author = Role.USER,
        content = approveAnswer("fc-1"),
        timestamp = 30,
      )
    session.events += listOf(rewound, marker, active, answer)
    var seen = emptyList<Event>()
    val model =
      object : Model {
        override val name = "snapshot"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
          seen = session.events.toList()
          return flowOf(LlmResponse(content = Content.fromText(Role.MODEL, "resumed done")))
        }
      }
    val agent = LlmAgent(name = "worker", model = model, mode = AgentMode.SINGLE_TURN)
    val context =
      Context(
        ic,
        agent,
        EventSink { _, _ -> },
        resumeInputs = mapOf("fc-1" to mapOf("ok" to true)),
        nodePath = path,
      )

    // Act
    val unused = agent.runNode(context, "restored").toList()

    // Assert: as in Python, the input goes before the active event, at its timestamp.
    val restored = seen.indexOfFirst { it.contentText() == "restored" }
    assertEquals(2, restored)
    assertSame(active, seen[3])
    assertEquals(25L, seen[restored].timestamp)
    assertTrue(session.events.none { it.contentText() == "restored" })
  }

  @Test
  fun runAsync_resumedNodeAfterLongRunningCall_seesItsInputCallAndAnswer() = runBlocking {
    // Arrange: `prep -> agent`; the agent calls a long-running tool, which pauses turn 1.
    val model = ScriptedModel(approveCall("call_1"), Content.fromText(Role.MODEL, "approved"))
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val prep = Emitter("prep", "the task")
    val runner =
      InMemoryRunner(
        app =
          App(
            "app",
            rootNode = Workflow("wf", listOf(Edge(Start, prep), Edge(prep, agent))),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
          )
      )
    val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
    val answer = approveAnswer("call_1")

    // Act
    val resumed = runner.runAsync("u", "s", newMessage = answer).toList()

    // Assert: as in Python, the input comes back before the call, and the user message stays out.
    assertEquals(2, model.requests.size)
    assertEquals(listOf("the task"), textsOf(model.requests[0]))
    val second = model.requests[1].contents
    assertEquals(listOf("the task"), second.first().parts.mapNotNull { it.text })
    assertTrue("go" !in textsOf(model.requests[1]))
    assertTrue(second.any { c -> c.parts.any { it.functionCall?.id == "call_1" } })
    assertTrue(second.any { c -> c.parts.any { it.functionResponse?.id == "call_1" } })
    assertTrue(resumed.none { it.author == Role.USER && it.contentText() == "the task" })
    val stored = assertNotNull(runner.sessionService.getSession(SessionKey("app", "u", "s")))
    assertTrue(stored.events.none { it.contentText() == "the task" })
  }

  @Test
  fun runAsync_resumedNodeAfterAnsweredRequest_seesItsInputCallAndAnswer() = runBlocking {
    // Arrange: `ask -> agent`; the agent's own history sees the answer to `ask` without its call.
    val model = ScriptedModel(approveCall("call_1"), Content.fromText(Role.MODEL, "approved"))
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val ask = AskForInputNode("ask", "ask_1")
    val runner =
      InMemoryRunner(
        app =
          App(
            "app",
            rootNode = Workflow("wf", listOf(Edge(Start, ask), Edge(ask, agent))),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
          )
      )
    val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
    val unusedAnswered =
      runner.runAsync("u", "s", newMessage = inputAnswer("ask_1", mapOf("name" to "John"))).toList()
    val answer = approveAnswer("call_1")

    // Act
    val unusedResumed = runner.runAsync("u", "s", newMessage = answer).toList()

    // Assert: as in Python, the input (the answer to `ask`) comes back before the call.
    assertEquals(2, model.requests.size)
    val second = model.requests[1].contents
    assertEquals(listOf("""{"name":"John"}"""), second.firstOrNull()?.parts?.mapNotNull { it.text })
    assertTrue("go" !in textsOf(model.requests[1]))
    assertTrue(second.any { c -> c.parts.any { it.functionCall?.id == "call_1" } })
    assertTrue(second.any { c -> c.parts.any { it.functionResponse?.id == "call_1" } })
  }

  @Test
  fun runAsync_nodeResumedTwice_keepsOneLeadingInput() = runBlocking {
    // Arrange: `prep -> agent`; the agent pauses on two long-running calls in turn.
    val model =
      ScriptedModel(
        approveCall("call_1"),
        approveCall("call_2"),
        Content.fromText(Role.MODEL, "all done"),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val prep = Emitter("prep", "two sums")
    val runner =
      InMemoryRunner(
        app =
          App(
            "app",
            rootNode = Workflow("wf", listOf(Edge(Start, prep), Edge(prep, agent))),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
          )
      )
    val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
    val unusedFirst = runner.runAsync("u", "s", newMessage = approveAnswer("call_1")).toList()

    // Act
    val resumed = runner.runAsync("u", "s", newMessage = approveAnswer("call_2")).toList()

    // Assert: as in Python, every request opens with the input once, and the answers pile up.
    assertTrue(resumed.any { it.contentText() == "all done" })
    assertEquals(3, model.requests.size)
    for (request in model.requests) {
      assertEquals(listOf("two sums"), request.contents.first().parts.mapNotNull { it.text })
      assertEquals(
        1,
        request.contents.count { c -> c.parts.mapNotNull { it.text } == listOf("two sums") },
      )
      assertTrue("go" !in textsOf(request))
    }
    val answered =
      model.requests[2].contents.flatMap { it.parts }.mapNotNull { it.functionResponse?.id }
    assertEquals(listOf("call_1", "call_2"), answered)
    val stored = assertNotNull(runner.sessionService.getSession(SessionKey("app", "u", "s")))
    assertTrue(stored.events.none { it.contentText() == "two sums" })
  }

  @Test
  fun runAsync_parallelNodesResumedOnOneBranch_eachGetsItsOwnInput() = runBlocking {
    // Act
    val (requestsA, requestsB) = resumedParallelWorkerRequests(useSubBranch = false)

    // Assert: as in Python, each worker gets back only its own input.
    assertOwnInputOnResume(requestsA, own = "INPUT_A", other = "INPUT_B")
    assertOwnInputOnResume(requestsB, own = "INPUT_B", other = "INPUT_A")
  }

  @Test
  fun runAsync_parallelNodesResumedOnSubBranches_eachGetsItsOwnInput() = runBlocking {
    // Act
    val (requestsA, requestsB) = resumedParallelWorkerRequests(useSubBranch = true)

    // Assert: as in Python, each worker gets back only its own input.
    assertOwnInputOnResume(requestsA, own = "INPUT_A", other = "INPUT_B")
    assertOwnInputOnResume(requestsB, own = "INPUT_B", other = "INPUT_A")
  }

  @Test
  fun runNode_resumedNodeWhoseChildRanFirst_restoresItsInputBeforeTheChild() = runBlocking {
    // Arrange: as in Python, which anchors on the run's descendants, a child's event comes first.
    val path = "root@1/worker@1"
    val session = testSession()
    val ic = testInvocationContext(session = session, invocationId = "inv-1")
    val child =
      Event(
        invocationId = "inv-1",
        author = "child",
        content = Content.fromText(Role.MODEL, "child turn"),
        nodeInfo = NodeInfo("$path/child@1"),
        timestamp = 20,
      )
    val own =
      Event(
        invocationId = "inv-1",
        author = "worker",
        content = approveCall("call_1"),
        nodeInfo = NodeInfo(path),
        timestamp = 25,
      )
    val answer =
      Event(
        invocationId = "inv-1",
        author = Role.USER,
        content = approveAnswer("call_1"),
        timestamp = 30,
      )
    session.events += listOf(child, own, answer)
    var seen = emptyList<Event>()
    val model =
      object : Model {
        override val name = "snapshot"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
          seen = session.events.toList()
          return flowOf(LlmResponse(content = Content.fromText(Role.MODEL, "resumed done")))
        }
      }
    val agent = LlmAgent(name = "worker", model = model, mode = AgentMode.SINGLE_TURN)
    val context =
      Context(
        ic,
        agent,
        EventSink { _, _ -> },
        resumeInputs = mapOf("call_1" to mapOf("ok" to true)),
        nodePath = path,
      )

    // Act
    val unused = agent.runNode(context, "restored").toList()

    // Assert
    assertEquals(0, seen.indexOfFirst { it.contentText() == "restored" })
    assertSame(child, seen[1])
  }

  @Test
  fun runAsync_nodeResumedInALaterInvocation_getsThatInvocationsInput() = runBlocking {
    // Arrange: `prep -> agent` runs twice; the second run pauses on a long-running call.
    val model =
      ScriptedModel(
        Content.fromText(Role.MODEL, "first reply"),
        approveCall("call_1"),
        Content.fromText(Role.MODEL, "second reply"),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val inputs = ArrayDeque(listOf("first node input", "second node input"))
    val prep = node<Any?, String>("prep") { _, _ -> inputs.removeFirst() }
    val runner =
      InMemoryRunner(
        app =
          App(
            "app",
            rootNode = Workflow("wf", listOf(Edge(Start, prep), Edge(prep, agent))),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
          )
      )
    val unusedFirst =
      runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "first message")).toList()
    val unusedSecond =
      runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "second message")).toList()

    // Act
    val resumed = runner.runAsync("u", "s", newMessage = approveAnswer("call_1")).toList()

    // Assert: as in Python, the input of the paused run comes back, nothing of the first run.
    assertTrue(resumed.any { it.contentText() == "second reply" })
    assertEquals(3, model.requests.size)
    val texts = textsOf(model.requests[2])
    assertEquals(
      listOf("second node input"),
      model.requests[2].contents.first().parts.mapNotNull { it.text },
    )
    assertTrue("first reply" !in texts)
    assertTrue("first node input" !in texts)
    assertTrue("second message" !in texts)
  }

  @Test
  fun runAsync_messageAsOutputNodeBeforeAPause_isNotRunAgainOnResume() = runBlocking {
    // Arrange: `summarizer -> ask`; the summarizer finishes, then `ask` pauses turn 1.
    val model = ScriptedModel(Content.fromText(Role.MODEL, "summary"))
    val summarizer = LlmAgent(name = "summarizer", model = model)
    val ask = AskForInputNode("ask", "ask_1")
    val runner =
      InMemoryRunner(
        app =
          App(
            "app",
            rootNode = Workflow("wf", listOf(Edge(Start, summarizer), Edge(summarizer, ask))),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
          )
      )
    val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()

    // Act
    val resumed =
      runner.runAsync("u", "s", newMessage = inputAnswer("ask_1", mapOf("ok" to true))).toList()

    // Assert: the summarizer's model ran once, and the resumed turn has no summarizer events.
    assertEquals(1, model.requests.size)
    assertTrue(resumed.none { it.author == "summarizer" })
  }

  @Test
  fun runAsync_subAgentOfANonLlmAgentNode_seesAUserTurnItsNodeEmitted() = runBlocking {
    // Arrange: the node's own user turn carries its node path, which its sub-agent must match.
    val captured = mutableListOf<Content>()
    val inner =
      LlmAgent(
        name = "inner",
        model = RecordingModel(captured),
        includeContents = LlmAgent.IncludeContents.DEFAULT,
      )
    val noter = NoteThenRunAgent(inner)
    val runner =
      InMemoryRunner(app = App("app", rootNode = Workflow("wf", listOf(Edge(Start, noter)))))

    // Act
    val unused = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()

    // Assert
    assertContains(captured.flatMap { it.parts }.mapNotNull { it.text }, "a note from my node")
  }

  @Test
  fun runNode_singleTurnAgentWithSubAgent_getsTheTransferToolWithoutInstructions() = runBlocking {
    // Arrange: as in ADK Python, a single-turn agent is not told to hand the question over.
    val model = ScriptedModel(Content.fromText(Role.MODEL, "done"))
    val helper = LlmAgent(name = "helper", model = RecordingModel(mutableListOf()))
    val router =
      LlmAgent(
        name = "router",
        model = model,
        subAgents = listOf(helper),
        mode = AgentMode.SINGLE_TURN,
      )

    // Act
    val unused = runNodeAsRoot(router, testInvocationContext(), { _, _ -> }, nodeInput = "go")

    // Assert
    val config = model.requests.single().config
    assertTrue(
      config.tools.orEmpty().any { tool ->
        tool.functionDeclarations.orEmpty().any { it.name == "transfer_to_agent" }
      }
    )
    val instruction = config.systemInstruction?.parts.orEmpty().mapNotNull { it.text }
    assertTrue(instruction.none { it.contains("transfer_to_agent") })
  }

  @Test
  fun runNode_afterAgentCallbackContent_isNotASecondOutput() = runBlocking {
    // Arrange: the callback's content follows the final model turn with the agent as author.
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseText = "answer"),
        afterAgentCallbacks =
          listOf(
            AfterAgentCallback { _ -> CallbackChoice.Break(Content.fromText(Role.MODEL, "note")) }
          ),
      )

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = "go")

    // Assert
    assertEquals("answer", result.output)
  }

  @Test
  fun runNode_codeExecutionResultTurn_isNotTheOutput() = runBlocking {
    // Arrange: a turn that ends with a code execution result is not final, so the agent runs again.
    val model =
      ScriptedModel(
        Content(
          role = Role.MODEL,
          parts =
            listOf(
              Part(text = "Let me compute."),
              Part(codeExecutionResult = CodeExecutionResult(output = "42")),
            ),
        ),
        Content.fromText(Role.MODEL, "The answer is 42."),
      )
    val agent = LlmAgent(name = "calc", model = model)

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = "go")

    // Assert
    assertEquals("The answer is 42.", result.output)
  }

  @Test
  fun runNode_thoughtOnlyAnswer_givesNoOutputAsOnReplay() = runBlocking {
    // Arrange: a replay reads no output from a turn without visible text.
    val thoughtOnly =
      Content(role = Role.MODEL, parts = listOf(Part(text = "internal reasoning", thought = true)))
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseContent = thoughtOnly),
      )
    val events = mutableListOf<Event>()

    // Act
    val result =
      runNodeAsRoot(agent, testInvocationContext(), { e, _ -> events.add(e) }, nodeInput = "go")

    // Assert
    assertNull(result.output)
    assertTrue(events.none { it.nodeInfo?.messageAsOutput == true })
  }

  @Test
  fun runNode_paddedAnswer_isTrimmedAsOnReplay() = runBlocking {
    // Arrange
    val agent =
      LlmAgent(
        name = "worker",
        model = RecordingModel(mutableListOf(), responseText = "  the answer\n"),
      )

    // Act
    val result = runNodeAsRoot(agent, testInvocationContext(), { _, _ -> }, nodeInput = "go")

    // Assert
    assertEquals("the answer", result.output)
  }

  @Test
  fun runNode_mapInputHoldingANonJsonValue_failsNamingOnlyItsType() = runBlocking {
    // Arrange
    val agent = LlmAgent(name = "worker", model = RecordingModel(mutableListOf()))
    val nodeCtx =
      Context(invocationContext = testInvocationContext(), node = agent, eventSink = { _, _ -> })

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        agent.runNode(nodeCtx, mapOf("slot" to Slot("secret-day"))).toList()
      }

    // Assert
    val message = error.message.orEmpty()
    assertContains(message, "node input")
    assertContains(message, "Slot")
    assertFalse(message.contains("secret-day"))
  }

  @Test
  fun runNode_parallelSingleTurnNodes_doNotSeeTheSiblingsTurn() = runBlocking {
    for (sharedBranch in listOf(true, false)) {
      for (includeContents in LlmAgent.IncludeContents.entries) {
        // Act
        val texts = workerBRequestTexts(includeContents, sharedBranch)

        // Assert
        val case = "sharedBranch=$sharedBranch, $includeContents"
        assertContains(texts, "SECRET_FOR_B", case)
        assertTrue(texts.none { "SECRET_FOR_A" in it || "REPLY_FROM_A" in it }, case)
      }
    }
  }

  @Test
  fun runNode_singleTurnChildNodeWithFullHistory_seesItsAncestorsButNotItsSibling() = runBlocking {
    for (useSubBranch in listOf(true, false)) {
      // Act
      val texts = targetRequestTexts(useSubBranch)

      // Assert
      assertTrue(texts.any { "ANCESTOR_CONTEXT_FACT" in it }, "useSubBranch=$useSubBranch")
      assertContains(texts, "TARGET_INPUT", "useSubBranch=$useSubBranch")
      assertTrue(
        texts.none { "SIBLING_INPUT" in it || "SIBLING_ONLY_REPLY" in it },
        "useSubBranch=$useSubBranch",
      )
    }
  }

  @Test
  fun runAsync_singleTurnNodeWithARetryConfig_retriesAFailedModelCall() = runBlocking {
    // Arrange: the model fails its first call and answers its second.
    val model = FlakyFirstCallModel(failingCall(), Content.fromText(Role.MODEL, "recovered"))
    val agent =
      LlmAgent(name = "worker", model = model, nodeConfig = NodeConfig(retryConfig = RETRY_ONCE))
    val capture = CaptureNode("capture")

    // Act
    val events = runInApp(Edge(Start, agent), Edge(agent, capture))

    // Assert: the failed attempt is reported and the node outputs the retry's answer.
    assertEquals(2, model.calls)
    assertEquals(listOf("IllegalStateException"), events.mapNotNull { it.errorCode })
    assertEquals("recovered", capture.captured)
  }

  @Test
  fun runAsync_taskNodeWithARetryConfig_retriesAFailedModelCall() = runBlocking {
    // Arrange: the model fails its first call and finishes the task on its second.
    val finish =
      Content(
        role = Role.MODEL,
        parts = listOf(Part(functionCall = FunctionCall("finish_task", mapOf("result" to "memo")))),
      )
    val model = FlakyFirstCallModel(failingCall(), finish)
    val agent =
      LlmAgent(
        name = "writer",
        model = model,
        mode = AgentMode.TASK,
        nodeConfig = NodeConfig(retryConfig = RETRY_ONCE),
      )
    val capture = CaptureNode("capture")

    // Act
    val unused = runInApp(Edge(Start, agent), Edge(agent, capture))

    // Assert
    assertEquals(2, model.calls)
    assertEquals(mapOf("result" to "memo"), capture.captured)
  }

  @Test
  fun runAsync_chatNodeWithARetryConfig_retriesAFailedModelCall() = runBlocking {
    // Arrange: the model fails its first call and answers its second.
    val model = FlakyFirstCallModel(failingCall(), Content.fromText(Role.MODEL, "Hi there."))
    val agent =
      LlmAgent(
        name = "chat",
        model = model,
        mode = AgentMode.CHAT,
        nodeConfig = NodeConfig(retryConfig = RETRY_ONCE),
      )

    // Act
    val events = runInApp(Edge(Start, agent))

    // Assert
    assertEquals(2, model.calls)
    assertEquals(listOf("IllegalStateException"), events.mapNotNull { it.errorCode })
    assertTrue(events.any { it.author == "chat" && it.contentText() == "Hi there." })
  }

  @Test
  fun runAsync_nodeOverrunningItsTimeout_failsNamingTheAgent() = runTest {
    // Arrange: under virtual time, the timeout fires only once the node waits in the stalled call.
    val model = FlakyFirstCallModel(stalledCall(), Content.fromText(Role.MODEL, "never sent"))
    val agent =
      LlmAgent(name = "worker", model = model, nodeConfig = NodeConfig(timeout = 50.milliseconds))

    // Act
    val error = assertFailsWith<NodeTimeoutException> { runInApp(Edge(Start, agent)) }

    // Assert
    assertEquals("worker", error.nodeName)
    assertEquals(1, model.calls)
  }

  @Test
  fun runAsync_timedOutNodeWithARetryConfig_runsAgainAndHandsItsAnswerOn() = runBlocking {
    // Arrange: the model hangs on its first call and answers its second.
    val model = FlakyFirstCallModel(stalledCall(), Content.fromText(Role.MODEL, "recovered"))
    val agent =
      LlmAgent(
        name = "worker",
        model = model,
        nodeConfig = NodeConfig(retryConfig = RETRY_ONCE, timeout = 2.seconds),
      )
    val capture = CaptureNode("capture")

    // Act
    val events = runInApp(Edge(Start, agent), Edge(agent, capture))

    // Assert
    assertEquals(listOf("NodeTimeoutException"), events.mapNotNull { it.errorCode })
    assertEquals("recovered", capture.captured)
  }
}

private data class Slot(val day: String)

/**
 * Runs single-turn `worker_a` and `worker_b` at once under one node, `worker_b` only after
 * `worker_a` finished, either both on one branch or `worker_b` on a sub-branch, and returns the
 * texts of `worker_b`'s only model request. Ported from ADK Python's
 * `test_parallel_single_turn_nodes_in_branches_do_not_anchor_on_sibling_reply`.
 */
private suspend fun workerBRequestTexts(
  includeContents: LlmAgent.IncludeContents,
  sharedBranch: Boolean,
): List<String> {
  val aDone = CompletableDeferred<Unit>()
  val modelA = ScriptedModel(Content.fromText(Role.MODEL, "REPLY_FROM_A"))
  val modelB = ScriptedModel(Content.fromText(Role.MODEL, "REPLY_FROM_B"))
  val workerA = orderedWorker("worker_a", modelA, includeContents, done = aDone)
  val workerB = orderedWorker("worker_b", modelB, includeContents, after = aDone)
  val branch = if (sharedBranch) "parent@1" else null
  val fanOut =
    FanOutNode("fanout") {
      coroutineScope {
        awaitAll(
          async { runNode(workerA, "SECRET_FOR_A", runId = "a", overrideBranch = branch) },
          async {
            runNode(
              workerB,
              "SECRET_FOR_B",
              runId = "b",
              useSubBranch = !sharedBranch,
              overrideBranch = branch,
            )
          },
        )
      }
    }
  val runner =
    InMemoryRunner(app = App("app", rootNode = Workflow("wf", listOf(Edge(Start, fanOut)))))
  val unused =
    runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "root prompt")).toList()
  return textsOf(modelB.requests.single())
}

/**
 * Runs a parent node that emits a model turn and then starts single-turn `sibling_agent` and
 * `target_agent`, with the full history, `target_agent` only after `sibling_agent` finished, and
 * returns the texts of `target_agent`'s only model request. Ported from ADK Python's
 * `test_single_turn_child_node_sees_ancestor_history_with_or_without_sub_branch`.
 */
private suspend fun targetRequestTexts(useSubBranch: Boolean): List<String> {
  val siblingDone = CompletableDeferred<Unit>()
  val siblingModel = ScriptedModel(Content.fromText(Role.MODEL, "SIBLING_ONLY_REPLY"))
  val targetModel = ScriptedModel(Content.fromText(Role.MODEL, "TARGET_REPLY"))
  val full = LlmAgent.IncludeContents.DEFAULT
  val sibling = orderedWorker("sibling_agent", siblingModel, full, done = siblingDone)
  val target = orderedWorker("target_agent", targetModel, full, after = siblingDone)
  val parent =
    FanOutNode("parent_node", "ANCESTOR_CONTEXT_FACT") {
      coroutineScope {
        awaitAll(
          async { runNode(sibling, "SIBLING_INPUT", runId = "a", useSubBranch = useSubBranch) },
          async { runNode(target, "TARGET_INPUT", runId = "b", useSubBranch = useSubBranch) },
        )
      }
    }
  val runner =
    InMemoryRunner(app = App("app", rootNode = Workflow("wf", listOf(Edge(Start, parent)))))
  val unused =
    runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "root prompt")).toList()
  return textsOf(targetModel.requests.single())
}
