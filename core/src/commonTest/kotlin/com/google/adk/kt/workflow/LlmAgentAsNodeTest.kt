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
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.memory.InMemoryMemoryService
import com.google.adk.kt.memory.MemoryService
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.tools.PreloadMemoryTool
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
import kotlin.test.assertNull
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
  fun runAsync_resumedNodeAfterLongRunningCall_seesItsCallAndAnswer() = runBlocking {
    // Arrange: `prep -> agent`; the agent calls a long-running tool, which pauses turn 1.
    val model =
      ScriptedModel(
        Content(
          role = Role.MODEL,
          parts = listOf(Part(functionCall = FunctionCall("approve", emptyMap(), id = "call_1"))),
        ),
        Content.fromText(Role.MODEL, "approved"),
      )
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
    val answer =
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              functionResponse =
                FunctionResponse(id = "call_1", name = "approve", response = mapOf("ok" to true))
            )
          ),
      )

    // Act
    val resumed = runner.runAsync("u", "s", newMessage = answer).toList()

    // Assert: the resumed turn starts at the user message, not the node input.
    assertEquals(2, model.requests.size)
    assertEquals(listOf("the task"), textsOf(model.requests[0]))
    val second = model.requests[1].contents
    assertEquals(listOf("go"), second.first().parts.mapNotNull { it.text })
    assertTrue(second.any { c -> c.parts.any { it.functionCall?.id == "call_1" } })
    assertTrue(second.any { c -> c.parts.any { it.functionResponse?.id == "call_1" } })
    assertTrue(resumed.none { it.author == Role.USER && it.contentText() == "the task" })
  }

  @Test
  fun runAsync_resumedNodeAfterAnsweredRequest_seesItsCallAndAnswer() = runBlocking {
    // Arrange: `ask -> agent`; the agent's own history sees the answer to `ask` without its call.
    val model =
      ScriptedModel(
        Content(
          role = Role.MODEL,
          parts = listOf(Part(functionCall = FunctionCall("approve", emptyMap(), id = "call_1"))),
        ),
        Content.fromText(Role.MODEL, "approved"),
      )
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
    val answer =
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              functionResponse =
                FunctionResponse(id = "call_1", name = "approve", response = mapOf("ok" to true))
            )
          ),
      )

    // Act
    val unusedResumed = runner.runAsync("u", "s", newMessage = answer).toList()

    // Assert
    assertEquals(2, model.requests.size)
    val second = model.requests[1].contents
    assertEquals(listOf("go"), second.firstOrNull()?.parts?.mapNotNull { it.text })
    assertTrue(second.any { c -> c.parts.any { it.functionCall?.id == "call_1" } })
    assertTrue(second.any { c -> c.parts.any { it.functionResponse?.id == "call_1" } })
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

  @Test
  fun runAsync_dispatchedSingleTurnNode_seesItsInputButNotTheUserMessageInItsScope() = runBlocking {
    for (case in INPUT_AND_SCOPE_CASES) {
      val model = ScriptedModel(Content.fromText(Role.MODEL, "worker done"))
      val worker =
        LlmAgent(
          name = "worker",
          model = model,
          mode = AgentMode.SINGLE_TURN,
          includeContents = case.includeContents,
        )

      // Act
      val events = dispatchedRunner(worker, case.input, case.scope).send(ROOT_MESSAGE)

      // Assert
      val label =
        "input=${case.input != null}, scope=${case.scope != null}, ${case.includeContents}"
      assertTrue(events.any { it.output == "worker done" }, label)
      assertEquals(case.expected, model.requests.single().contents.map { it.texts() }, label)
    }
  }

  @Test
  fun runAsync_scopedSingleTurnNodeCallingATool_keepsOnlyItsInputAcrossRounds() = runBlocking {
    for (includeContents in LlmAgent.IncludeContents.entries) {
      val model =
        ScriptedModel(
          modelFunctionCall("lookup_item", mapOf("item" to "x"), id = "lookup-1"),
          Content.fromText(Role.MODEL, "worker done"),
        )
      val lookup = DummyTool(name = "lookup_item") { _, _ -> mapOf("status" to "found:x") }
      val worker =
        LlmAgent(
          name = "worker",
          model = model,
          mode = AgentMode.SINGLE_TURN,
          includeContents = includeContents,
          tools = listOf(lookup),
        )

      // Act
      val events = dispatchedRunner(worker).send(ROOT_MESSAGE)

      // Assert
      assertTrue(events.any { it.output == "worker done" }, "$includeContents")
      assertEquals(
        listOf(listOf(WORKER_INPUT)),
        model.requests[0].contents.map { it.texts() },
        "$includeContents",
      )
      val second = model.requests[1].contents
      assertEquals(
        listOf(Role.USER, Role.MODEL, Role.USER),
        second.map { it.role },
        "$includeContents",
      )
      assertEquals(listOf(WORKER_INPUT), second[0].texts(), "$includeContents")
      assertEquals("lookup_item", second[1].parts.single().functionCall?.name, "$includeContents")
      assertEquals(
        mapOf("status" to "found:x"),
        second[2].parts.single().functionResponse?.response,
        "$includeContents",
      )
    }
  }

  @Test
  fun runAsync_scopedTaskNode_opensWithItsInputWithoutTheNoReplyNudge() = runBlocking {
    // Arrange
    val model = ScriptedModel(modelFunctionCall("finish_task", mapOf("result" to "task done")))
    val taskWorker = LlmAgent(name = "task_worker", model = model, mode = AgentMode.TASK)

    // Act
    val events =
      dispatchedRunner(taskWorker, input = "task input", scope = "task-scope").send(ROOT_MESSAGE)

    // Assert
    assertTrue(events.any { it.output == mapOf("result" to "task done") })
    assertEquals(listOf(listOf("task input")), model.requests.single().contents.map { it.texts() })
  }

  @Test
  fun runAsync_singleTurnSubAgentOfATaskCoordinator_seesOnlyItsRequest() = runBlocking {
    for (delegatedFromChat in listOf(true, false)) {
      val subModel = ScriptedModel(Content.fromText(Role.MODEL, "ok"))
      val sub =
        LlmAgent(
          name = "sub",
          description = "Handles requests.",
          model = subModel,
          mode = AgentMode.SINGLE_TURN,
        )
      val coordModel =
        ScriptedModel(
          modelFunctionCall("sub", mapOf("request" to "R")),
          modelFunctionCall("finish_task", mapOf("result" to "finished")),
        )
      val coord =
        LlmAgent(
          name = "coord",
          description = "Coordinates a task.",
          model = coordModel,
          mode = AgentMode.TASK,
          subAgents = listOf(sub),
        )
      val entry: Node =
        if (delegatedFromChat) {
          LlmAgent(
            name = "root",
            model =
              ScriptedModel(
                modelFunctionCall("coord", mapOf("request" to "T-ARGS")),
                Content.fromText(Role.MODEL, "done"),
              ),
            mode = AgentMode.CHAT,
            subAgents = listOf(coord),
          )
        } else {
          Workflow("wf", listOf(Edge(Start, coord)))
        }

      // Act
      val unused =
        InMemoryRunner(app = App("app", rootNode = entry))
          .runAsync("u", "s", newMessage = Content.fromText(Role.USER, "root prompt"))
          .toList()

      // Assert
      val case = "delegatedFromChat=$delegatedFromChat"
      assertEquals(
        listOf(listOf("R")),
        subModel.requests.single().contents.map { it.texts() },
        case,
      )
      val coordAnswers =
        coordModel.requests[1].contents.flatMap { it.parts }.mapNotNull { it.functionResponse }
      assertEquals(listOf(mapOf("result" to "ok")), coordAnswers.map { it.response }, case)
    }
  }

  @Test
  fun runAsync_singleTurnNodeWithInput_givesItToCallbacksInstructionsAndMemory() = runBlocking {
    for (scope in listOf(WORKER_SCOPE, null)) {
      val observer = UserContentObserver()
      val model = ScriptedModel(Content.fromText(Role.MODEL, "worker done"))
      val memory = seededMemory()

      // Act
      val events =
        dispatchedRunner(observer.worker(model), scope = scope, memoryService = memory)
          .send(WORKFLOW_MESSAGE)

      // Assert
      val case = "scope=${scope != null}"
      assertTrue(events.any { it.output == "worker done" }, case)
      assertEquals(listOf(listOf(WORKER_INPUT)), observer.callbackSaw.map { it?.texts() }, case)
      assertTrue(observer.instructionSaw.isNotEmpty(), case)
      assertTrue(observer.instructionSaw.all { it?.texts() == listOf(WORKER_INPUT) }, case)
      val request = model.requests.single()
      assertEquals(listOf(WORKER_INPUT), request.contents.last().texts(), case)
      assertTrue(request.contents.flatMap { it.texts() }.none { NO_REPLY_NUDGE in it }, case)
      assertContains(request.systemInstructionText(), "helpful otter", message = case)
      assertFalse("secret zebra" in request.systemInstructionText(), case)
    }
  }

  @Test
  fun runAsync_scopedSingleTurnNodeWithoutInput_hasNoUserContent() = runBlocking {
    // Arrange
    val observer = UserContentObserver()
    val model = ScriptedModel(Content.fromText(Role.MODEL, "worker done"))
    val runner =
      dispatchedRunner(observer.worker(model), input = null, memoryService = seededMemory())

    // Act
    val events = runner.send(WORKFLOW_MESSAGE)

    // Assert: nothing stands in for the missing input, so the model gets no contents.
    assertTrue(events.any { it.output == "worker done" })
    assertEquals(listOf<Content?>(null), observer.callbackSaw)
    assertTrue(observer.instructionSaw.isNotEmpty())
    assertTrue(observer.instructionSaw.all { it == null })
    val request = model.requests.single()
    assertEquals(emptyList(), request.contents)
    assertFalse("secret zebra" in request.systemInstructionText())
  }

  @Test
  fun runAsync_unscopedSingleTurnNodeWithoutInput_keepsTheUserMessageAsUserContent() = runBlocking {
    // Arrange
    val observer = UserContentObserver()
    val model = ScriptedModel(Content.fromText(Role.MODEL, "worker done"))
    val runner = dispatchedRunner(observer.worker(model), input = null, scope = null)

    // Act
    val unused = runner.send(WORKFLOW_MESSAGE)

    // Assert
    assertEquals(listOf(listOf(WORKFLOW_MESSAGE)), observer.callbackSaw.map { it?.texts() })
  }

  @Test
  fun runAsync_resumedScopedSingleTurnNode_opensWithItsInput() = runBlocking {
    // Arrange: the worker pauses on a long-running call, which the second turn answers.
    val model =
      ScriptedModel(
        modelFunctionCall("approval_gate", id = "gate-1"),
        Content.fromText(Role.MODEL, "resumed done"),
      )
    val worker =
      LlmAgent(
        name = "worker",
        model = model,
        mode = AgentMode.SINGLE_TURN,
        includeContents = LlmAgent.IncludeContents.DEFAULT,
        tools =
          listOf(DummyTool(name = "approval_gate", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val runner = dispatchedRunner(worker, resumable = true)
    val unusedFirst = runner.send(ROOT_MESSAGE)
    val answer = userFunctionResponse("approval_gate", id = "gate-1", mapOf("ok" to true))

    // Act
    val resumed = runner.runAsync("u", "s", newMessage = answer).toList()

    // Assert: the resumed history opens with the node's input, not the user message.
    assertTrue(resumed.any { it.output == "resumed done" })
    assertEquals(listOf(listOf(WORKER_INPUT)), model.requests[0].contents.map { it.texts() })
    val second = model.requests[1].contents
    assertEquals(listOf(Role.USER, Role.MODEL, Role.USER), second.map { it.role })
    assertEquals(listOf(WORKER_INPUT), second[0].texts())
    assertEquals("gate-1", second[1].parts.single().functionCall?.id)
    assertEquals(mapOf("ok" to true), second[2].parts.single().functionResponse?.response)
  }

  @Test
  fun runAsync_handoffTargetOfAScopedSingleTurnNode_opensWithTheUserMessage() = runBlocking {
    // Arrange: the scoped worker hands off to its chat helper, which runs in the worker's scope.
    val helperModel = ScriptedModel(Content.fromText(Role.MODEL, "from helper"))
    val helper = LlmAgent(name = "helper", model = helperModel)
    val worker =
      LlmAgent(
        name = "worker",
        model =
          ScriptedModel(modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "helper"))),
        mode = AgentMode.SINGLE_TURN,
        subAgents = listOf(helper),
      )

    // Act
    val events = dispatchedRunner(worker).send(ROOT_MESSAGE)

    // Assert: as a chat agent, the target opens with the user content, then the worker's input.
    assertTrue(events.any { it.output == "from helper" })
    val contents = helperModel.requests.single().contents.map { it.texts() }
    assertEquals(listOf(listOf(ROOT_MESSAGE), listOf(WORKER_INPUT)), contents.take(2))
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

private const val ROOT_MESSAGE = "root msg"
private const val WORKFLOW_MESSAGE = "workflow message"
private const val WORKER_INPUT = "worker input"
private const val WORKER_SCOPE = "worker-scope"

/** A dispatched node's [input] and [scope], and the texts of each content its model receives. */
private data class DispatchCase(
  val input: String?,
  val scope: String?,
  val includeContents: LlmAgent.IncludeContents,
  val expected: List<List<String>>,
)

/** Ported from ADK Python's `_INPUT_AND_SCOPE_CASES`. */
private val INPUT_AND_SCOPE_CASES =
  listOf(
    DispatchCase(WORKER_INPUT, null, LlmAgent.IncludeContents.NONE, listOf(listOf(WORKER_INPUT))),
    DispatchCase(
      WORKER_INPUT,
      null,
      LlmAgent.IncludeContents.DEFAULT,
      listOf(listOf(ROOT_MESSAGE), listOf(WORKER_INPUT)),
    ),
    DispatchCase(null, null, LlmAgent.IncludeContents.NONE, listOf(listOf(ROOT_MESSAGE))),
    DispatchCase(null, null, LlmAgent.IncludeContents.DEFAULT, listOf(listOf(ROOT_MESSAGE))),
    DispatchCase(
      WORKER_INPUT,
      WORKER_SCOPE,
      LlmAgent.IncludeContents.NONE,
      listOf(listOf(WORKER_INPUT)),
    ),
    DispatchCase(
      WORKER_INPUT,
      WORKER_SCOPE,
      LlmAgent.IncludeContents.DEFAULT,
      listOf(listOf(WORKER_INPUT)),
    ),
    DispatchCase(null, WORKER_SCOPE, LlmAgent.IncludeContents.NONE, emptyList()),
    DispatchCase(null, WORKER_SCOPE, LlmAgent.IncludeContents.DEFAULT, emptyList()),
  )

/**
 * A runner for a workflow whose only node dispatches [worker] on [input] in [scope], as ADK
 * Python's `_make_dispatched_runner` builds.
 */
private fun dispatchedRunner(
  worker: Node,
  input: Any? = WORKER_INPUT,
  scope: String? = WORKER_SCOPE,
  memoryService: MemoryService = InMemoryMemoryService(),
  resumable: Boolean = false,
): InMemoryRunner {
  val app =
    App(
      "app",
      rootNode =
        Workflow(
          "wf",
          listOf(Edge(Start, ScopedDispatcher("dispatch", worker, scope, childInput = input))),
        ),
      resumabilityConfig = ResumabilityConfig(isResumable = true).takeIf { resumable },
    )
  return InMemoryRunner(app = app, memoryService = memoryService)
}

/** Runs one turn on the user message [text] and returns its events. */
private suspend fun InMemoryRunner.send(text: String): List<Event> =
  withTimeout(10.seconds) {
    runAsync("u", "s", newMessage = Content.fromText(Role.USER, text)).toList()
  }

/** A memory holding one past message about the user message and one about the worker input. */
private suspend fun seededMemory(): MemoryService {
  val memory = InMemoryMemoryService()
  val pastMessages =
    listOf("workflow message recalls secret zebra", "worker input recalls helpful otter").map {
      Event(author = Role.USER, content = Content.fromText(Role.USER, it))
    }
  memory.addEventsToMemory(appName = "app", userId = "u", events = pastMessages)
  return memory
}

/** Records the user content a single-turn worker's callback and instruction provider see. */
private class UserContentObserver {
  val callbackSaw = mutableListOf<Content?>()
  val instructionSaw = mutableListOf<Content?>()

  /** A single-turn worker on [model] that preloads memory and reports to this observer. */
  fun worker(model: Model): LlmAgent {
    val instruction = Instruction { context ->
      instructionSaw += context.userContent
      Content.fromText(Role.USER, "Worker.")
    }
    val callback = BeforeAgentCallback { context ->
      callbackSaw += context.userContent
      CallbackChoice.Continue(EventActions())
    }
    return LlmAgent(
      name = "worker",
      model = model,
      mode = AgentMode.SINGLE_TURN,
      instruction = instruction,
      tools = listOf(PreloadMemoryTool()),
      beforeAgentCallbacks = listOf(callback),
    )
  }
}

private fun LlmRequest.systemInstructionText(): String =
  config.systemInstruction?.parts?.mapNotNull { it.text }?.joinToString("\n").orEmpty()
