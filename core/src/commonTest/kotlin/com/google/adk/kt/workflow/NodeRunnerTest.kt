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

import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking

/** A custom node that writes [value]'s JSON form with `Context.setOutput`. */
private class SetOutputNode(override val name: String, private val value: List<Int>) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.setOutput(value)
  }
}

/** A custom node that passes an [Event] to `Context.setOutput`, which has no JSON form. */
private class SetEventOutputNode(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.setOutput(Event(output = 1))
  }
}

/** Runs a workflow of `Start -> node` through the runner, returning a failed run too. */
private fun runAlone(node: Node): AppRun =
  runWorkflowAsAppCatching(Workflow(name = "wf", edges = listOf(Edge(Start, node))))

/** Emits a single content event flagged as the node's output, optionally carrying [output] too. */
private class MessageNode(
  override val name: String,
  private val message: Content,
  private val output: Any? = null,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(
      Event(
        author = "",
        content = message,
        output = output,
        nodeInfo = NodeInfo(messageAsOutput = true),
      )
    )
  }
}

/** Emits one native event carrying a transfer-to-agent directive. */
private class TransferNode(override val name: String, private val target: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(Event(author = "", actions = EventActions(transferToAgent = target)))
  }
}

/** Sets an output, a route and a state change without emitting them, then throws. */
private class UnflushedResultsThenFailNode(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.output = "unflushed"
    context.routes = listOf(Route.Tag("unflushed"))
    context.updateState("k", "v")
    throw IllegalStateException("node failed")
  }
}

/** Emits a native event selecting [route], so inline route recording can be observed. */
private class RoutingNode(override val name: String, private val route: Route) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(Event(author = "", actions = EventActions(route = listOf(route))))
  }
}

/** Selects [route] without emitting, so the deferred-route path can be observed. */
private class DeferredRouteNode(override val name: String, private val route: Route) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.routes = listOf(route)
  }
}

/** Sets [value] as the output without emitting, so the deferred-output path can be observed. */
private class DeferredOutputNode(override val name: String, private val value: Any?) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.output = value
  }
}

class NodeRunnerTest {

  /** Runs [node] under a root parent whose branch is [parentBranch], collecting emitted events. */
  private fun runNode(
    node: Node,
    parentBranch: String?,
    useSubBranch: Boolean = false,
    overrideBranch: String? = null,
  ): Pair<Context, List<Event>> = runBlocking {
    val events = mutableListOf<Event>()
    val invocationContext = testInvocationContext(branch = parentBranch)
    val root =
      Context(
        invocationContext = invocationContext,
        node = StubNode("root"),
        eventSink = { event, _ -> events.add(event) },
        nodePath = "",
      )
    val context =
      NodeRunner(
          node = node,
          parent = root,
          runId = "1",
          useSubBranch = useSubBranch,
          overrideBranch = overrideBranch,
        )
        .run(nodeInput = null)
    context to events.toList()
  }

  @Test
  fun aFannedOutNodeRunsOnASubBranchDerivedFromItsParentBranch() {
    // Act
    val (context, events) =
      runNode(Emitter("greet", "hi"), parentBranch = "root", useSubBranch = true)

    // Assert: the branch descends from the parent's, named for the node and its run id.
    assertEquals("root.greet@1", context.invocationContext.branch)
    assertEquals("root.greet@1", events.single().branch)
  }

  @Test
  fun anOverrideBranchReplacesTheInheritedBranch() {
    // Act: a join re-merge or single-successor inheritance arrives as an override branch.
    val (context, events) =
      runNode(Emitter("greet", "hi"), parentBranch = "root", overrideBranch = "merged")

    // Assert
    assertEquals("merged", context.invocationContext.branch)
    assertEquals("merged", events.single().branch)
  }

  @Test
  fun withNoBranchDirectiveTheNodeInheritsItsParentBranch() {
    // Act
    val (context, events) = runNode(Emitter("greet", "hi"), parentBranch = "root")

    // Assert
    assertEquals("root", context.invocationContext.branch)
    assertEquals("root", events.single().branch)
  }

  @Test
  fun aMessageAsOutputEventCapturesItsContentAsTheNodeOutput() {
    // Arrange
    val message = Content(parts = listOf(Part(text = "hi")))
    val node = MessageNode("greet", message)

    // Act
    val (context, events) = runNode(node, parentBranch = "root")

    // Assert: the content becomes the output, and only the content event is emitted (no duplicate).
    assertEquals(message, context.output)
    assertEquals(1, events.size)
    assertEquals(message, events.single().content)
    assertNull(events.single().output)
  }

  @Test
  fun aMessageAsOutputEventThatAlsoCarriesOutputIsEmittedOnce() {
    // Arrange
    val message = Content(parts = listOf(Part(text = "hi")))
    val node = MessageNode("greet", message, output = "hi")

    // Act
    val (_, events) = runNode(node, parentBranch = "root")

    // Assert: the content event delivers the output; the deferred output event is suppressed.
    assertEquals(1, events.size)
    assertEquals(message, events.single().content)
    assertNull(events.single().output)
  }

  @Test
  fun everyEmittedEventIsStampedWithTheNodePathAndInvocationId() {
    // Act
    val (_, events) = runNode(Emitter("greet", "hi"), parentBranch = "root")

    // Assert: the path roots at the node under the empty-path parent, and the id is the run's.
    val event = events.single()
    assertEquals("greet", event.author)
    assertEquals("greet@1", event.nodeInfo?.path)
    assertEquals("test-invocation-id", event.invocationId)
    assertEquals("hi", event.output)
  }

  @Test
  fun anExplicitEventAuthorOnTheParentIsInheritedByChildNodes() {
    // Arrange: parent explicitly overrides eventAuthor.
    val events = mutableListOf<Event>()
    val root =
      Context(
        invocationContext = testInvocationContext(),
        node = StubNode("root"),
        eventSink = { event, _ -> events.add(event) },
        nodePath = "",
      )
    root.eventAuthor = "custom-agent"

    // Act
    val (_, childEvents) =
      runBlocking {
        val context =
          NodeRunner(node = Emitter("worker", "done"), parent = root).run(nodeInput = null)
        context to events.toList()
      }

    // Assert: child inherits the explicit eventAuthor.
    assertEquals("custom-agent", childEvents.single().author)
  }

  @Test
  fun aFailureReportsTheExceptionClassNameAndMessage() {
    // Arrange
    val node = ThrowingNode("boom") { IllegalStateException("node failed") }

    // Act
    val (context, events) = runNode(node, parentBranch = "root")

    // Assert
    assertEquals("IllegalStateException", events.single().errorCode)
    assertEquals("node failed", events.single().errorMessage)
    assertEquals("boom@1", context.requireNodeState().failure?.nodePath)
  }

  @Test
  fun aNativeEventsTransferToAgentIsRecordedOnTheNodeActions() {
    // Act: the node emits its own event requesting a transfer.
    val (context, _) = runNode(TransferNode("router", "specialist"), parentBranch = "root")

    // Assert: the directive is aggregated onto the node's actions for the scheduler to read.
    assertEquals("specialist", context.actions.transferToAgent)
  }

  @Test
  fun aStateChangeMadeBeforeAFailureRidesTheErrorEvent() {
    // Arrange
    val node = StateThenFailNode("boom", key = "k", value = "v")

    // Act
    val (_, events) = runNode(node, parentBranch = "root")

    // Assert: the single error event carries the pending delta rather than dropping it.
    val errorEvent = events.single()
    assertEquals("IllegalStateException", errorEvent.errorCode)
    assertEquals("v", errorEvent.actions.stateDelta["k"])
  }

  @Test
  fun aCancellationExceptionPropagatesInsteadOfBecomingAFailureEvent() {
    // Arrange
    val node = ThrowingNode("boom") { CancellationException("cancelled") }

    // Act + Assert: cancellation is rethrown so structured concurrency is honored.
    assertFailsWith<CancellationException> {
      runBlocking {
        val root =
          Context(
            invocationContext = testInvocationContext(),
            node = StubNode("root"),
            eventSink = { _, _ -> },
            nodePath = "",
          )
        NodeRunner(node = node, parent = root).run(nodeInput = null)
      }
    }
  }

  @Test
  fun aJvmErrorPropagatesInsteadOfBecomingAFailureEvent() {
    // Arrange: run() catches Exception, not Throwable, so an Error stays fatal.
    val node = ThrowingNode("boom") { AssertionError("fatal") }

    // Act + Assert
    assertFailsWith<AssertionError> {
      runBlocking {
        val root =
          Context(
            invocationContext = testInvocationContext(),
            node = StubNode("root"),
            eventSink = { _, _ -> },
            nodePath = "",
          )
        NodeRunner(node = node, parent = root).run(nodeInput = null)
      }
    }
  }

  @Test
  fun anEmittedRouteIsRecordedAndRidesItsOwnEvent() {
    // Act
    val (context, events) = runNode(RoutingNode("router", Route.Tag("next")), parentBranch = "root")

    // Assert: the route is recorded on the context and carried on its event; no extra event
    // follows.
    assertEquals(listOf(Route.Tag("next")), context.routes)
    assertEquals(listOf(Route.Tag("next")), events.single().actions.route)
  }

  @Test
  fun aRouteSetWithoutAnEventIsEmittedAsADeferredEvent() {
    // Act
    val (_, events) = runNode(DeferredRouteNode("router", Route.Tag("next")), parentBranch = "root")

    // Assert: the runner emits a final event carrying the pending route.
    assertEquals(listOf(Route.Tag("next")), events.single().actions.route)
  }

  @Test
  fun anOutputSetWithoutAnEventIsEmittedAsADeferredEvent() {
    // Act
    val (_, events) = runNode(DeferredOutputNode("worker", "result"), parentBranch = "root")

    // Assert: the runner emits a final event carrying the deferred output.
    assertEquals("result", events.single().output)
  }

  @Test
  fun anAgentRunAsANodeStampsEventsWithTheAgentsAuthor() {
    // Arrange: the node's name differs from the author its agent emits, so the assertion proves the
    // author is propagated from the emitted event (BaseAgent.runNode) rather than supplied by the
    // node-name fallback in stamp.
    val agent =
      DummyAgent(name = "router") {
        emit(Event(author = "worker", content = Content(parts = listOf(Part(text = "hi")))))
      }

    // Act
    val (_, events) = runNode(agent, parentBranch = "root")

    // Assert: the event keeps the agent's own author "worker", not the node name "router", and is
    // stamped with the node path.
    val contentEvent = events.first { it.content != null }
    assertEquals("worker", contentEvent.author)
    assertEquals("router@1", contentEvent.nodeInfo?.path)
    assertTrue(events.all { it.nodeInfo?.path == "router@1" }, "every event is path-stamped")
  }

  @Test
  fun runRootEmitsTheErrorEventBeforeRethrowingTheFailure() = runBlocking {
    // Arrange
    val node = UnflushedResultsThenFailNode("worker")
    val collected = mutableListOf<Event>()

    // Act
    assertFailsWith<IllegalStateException> {
      NodeRunner.runRoot(node, testInvocationContext()).collect { collected.add(it) }
    }

    // Assert: the error event carries the state delta, but not the unflushed output or routes.
    val errorEvent = collected.single()
    assertEquals("worker", errorEvent.author)
    assertEquals("worker@1", errorEvent.nodeInfo?.path)
    assertNull(errorEvent.nodeInfo?.outputFor)
    assertNull(errorEvent.output)
    assertNull(errorEvent.actions.route)
    assertEquals("IllegalStateException", errorEvent.errorCode)
    assertEquals("v", errorEvent.actions.stateDelta["k"])
  }

  @Test
  fun runRootAttachesTheFailureWhenTheCollectorRejectsItsErrorEvent() = runBlocking {
    // Arrange
    val node = UnflushedResultsThenFailNode("worker")

    // Act
    val thrown =
      assertFailsWith<UnsupportedOperationException> {
        NodeRunner.runRoot(node, testInvocationContext()).collect {
          throw UnsupportedOperationException("collector failed")
        }
      }

    // Assert
    assertTrue(
      thrown.allSuppressed.any { it.message == "node failed" },
      "node failure not attached",
    )
  }

  @Test
  fun runRootAttachesANestedNodesFailureWhenTheCollectorRejectsItsErrorEvent() = runBlocking {
    // Arrange
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, UnflushedResultsThenFailNode("worker"))))

    // Act
    val thrown =
      assertFailsWith<UnsupportedOperationException> {
        NodeRunner.runRoot(workflow, testInvocationContext()).collect {
          if (it.errorCode != null) throw UnsupportedOperationException("collector failed")
        }
      }

    // Assert
    assertTrue(
      thrown.allSuppressed.any { it.message == "node failed" },
      "node failure not attached",
    )
  }

  @Test
  fun runRootAttachesEveryQueuedSiblingFailureWhenTheCollectorRejectsAnErrorEvent() = runBlocking {
    // Arrange: both nodes fail, and the collector throws on the first error event.
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, ThrowingNode("a") { IllegalStateException("a failed") }),
            Edge(Start, ThrowingNode("b") { IllegalStateException("b failed") }),
          ),
      )

    // Act
    val thrown =
      assertFailsWith<UnsupportedOperationException> {
        NodeRunner.runRoot(workflow, testInvocationContext()).collect {
          if (it.errorCode != null) throw UnsupportedOperationException("collector failed")
        }
      }

    // Assert
    assertTrue(
      thrown.allSuppressed.map { it.message }.containsAll(listOf("a failed", "b failed")),
      "sibling failures not attached",
    )
  }

  @Test
  fun runRootAttachesAQueuedSiblingFailureWhenTheCollectorRejectsANonErrorEvent() = runBlocking {
    // Arrange: runBlocking runs a, then b, then the collector, so b's error event is in the queue.
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, Emitter("a", "A")),
            Edge(Start, ThrowingNode("b") { IllegalStateException("b failed") }),
          ),
      )

    // Act
    val thrown =
      assertFailsWith<UnsupportedOperationException> {
        NodeRunner.runRoot(workflow, testInvocationContext()).collect {
          if (it.output == "A") throw UnsupportedOperationException("collector failed")
        }
      }

    // Assert
    assertTrue(
      thrown.allSuppressed.any { it.message == "b failed" },
      "sibling failure not attached",
    )
  }

  @Test
  fun runRootDoesNotAttachTheFailureToACollectorCancellation() = runBlocking {
    // Arrange
    val node = UnflushedResultsThenFailNode("worker")
    val cancellation = CancellationException("collector stopped")

    // Act
    assertFailsWith<CancellationException> {
      NodeRunner.runRoot(node, testInvocationContext()).collect { throw cancellation }
    }

    // Assert
    assertTrue(
      cancellation.suppressedExceptions.isEmpty(),
      "node failure attached to a cancellation",
    )
  }

  /** Fails a node whose output has no JSON form, naming the type but not the value. */
  @Test
  fun run_outputWithoutJsonForm_failsTheNode() {
    // Arrange
    val order = LiveOrder("secret-id")
    val nodes =
      listOf(
        Emitter("raw", order),
        Emitter("event", Event(output = order)),
        Emitter("set", setOf(1)),
        node<Any?, Event>("typed_event") { _, _ -> Event(output = order) },
        SetEventOutputNode("set_event"),
      )

    // Act
    val runs = nodes.map { runAlone(it) }

    // Assert
    runs.zip(nodes).forEach { (run, node) ->
      assertIs<IllegalArgumentException>(run.failure)
      val error = run.session.events.single { it.errorCode != null }
      val message = error.errorMessage!!
      assertEquals("wf@1/${node.name}@1", error.nodeInfo?.path)
      assertContains(message, "output of node '${node.name}' contains a value of type")
      assertContains(message, "Emit its JSON form instead")
      assertFalse("secret-id" in message, message)
    }
    assertContains(
      runs[0].session.events.single { it.errorCode != null }.errorMessage!!,
      "type LiveOrder,",
    )
  }

  /** Passes JSON-native values, a [Content], a `setOutput` result and a typed node's output. */
  @Test
  fun run_outputWithJsonForm_isTheNodeOutput() {
    // Arrange
    val content = Content.fromText(Role.MODEL, "hi")
    val nodes =
      listOf(
        Emitter("map", mapOf("k" to 1)),
        Emitter("list", listOf("a")),
        Emitter("scalar", 3),
        Emitter("content", content),
        SetOutputNode("set_output", listOf(1, 2)),
        node<Any?, Int>("typed") { _, _ -> 7 },
      )

    // Act
    val runs = nodes.map { runAlone(it) }

    // Assert
    assertEquals(List(nodes.size) { null }, runs.map { it.failure })
    val outputs =
      runs.zip(nodes).map { (run, node) ->
        run.session.events.single { it.nodeInfo?.path == "wf@1/${node.name}@1" }.output
      }
    assertEquals(listOf(mapOf("k" to 1), listOf("a"), 3, content, listOf(1L, 2L), 7L), outputs)
  }

  /** Keeps a custom node's emitted [RequestInput] an interrupt, which the check leaves alone. */
  @Test
  fun run_customNodeEmitsRequestInput_pausesForInput() {
    // Arrange
    val asker = Emitter("asker", RequestInput(interruptId = "approval", message = "Approve?"))

    // Act
    val run = runAlone(asker)

    // Assert
    assertNull(run.failure)
    assertEquals(emptyList(), run.session.events.mapNotNull { it.errorCode })
    val request = run.session.events.single { it.nodeInfo?.path == "wf@1/asker@1" }
    assertEquals(setOf("approval"), request.longRunningToolIds)
    assertEquals(
      RequestInput.FUNCTION_CALL_NAME,
      request.content?.parts?.single()?.functionCall?.name,
    )
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun startToolCallRun_runStoredBeforeItsHeldCall_keepsItsFirstCutoffOnResume() {
    // Arrange: the step held its call while the run at [RUN_PATH] started, and the caller typed
    // after the run's first stored event and before the held call was stored.
    val session = testSession()
    session.events.add(userEvent("input", "order 4417"))
    session.events.add(runEvent())
    session.events.add(userEvent("typed", "typed"))
    session.events.add(stepCallEvent())

    // Act
    val run = NodeRunner.startToolCallRun(stepContext(session), "fc_1", RUN_PATH)

    // Assert
    assertEquals("input", run.cutoffEventId)
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun startToolCallRun_callIdUsedInAnEarlierInvocation_ignoresThatInvocation() {
    // Arrange: an earlier invocation ran the same call id to the end.
    val session = testSession()
    session.events.add(stepCallEvent(invocationId = "inv-0"))
    session.events.add(runEvent(invocationId = "inv-0"))
    session.events.add(userEvent("next", "next turn"))

    // Act: before and after this invocation's call is stored.
    val beforeCall = NodeRunner.startToolCallRun(stepContext(session), "fc_1", RUN_PATH)
    session.events.add(stepCallEvent(id = "call"))
    val afterCall = NodeRunner.startToolCallRun(stepContext(session), "fc_1", RUN_PATH)

    // Assert
    assertEquals("next", beforeCall.cutoffEventId)
    assertEquals("call", afterCall.cutoffEventId)
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun startToolCallRun_anotherNodeUsedTheCallId_cutsAtTheCallersOwnCall() {
    // Arrange: a sub-node's call reused the step's call id after the user typed.
    val session = testSession()
    session.events.add(stepCallEvent(id = "call"))
    session.events.add(userEvent("typed", "typed"))
    session.events.add(
      Event(
        invocationId = INVOCATION_ID,
        author = "helper",
        content = modelFunctionCall("lookup", id = "fc_1"),
        nodeInfo = NodeInfo(RUN_PATH),
      )
    )

    // Act
    val run = NodeRunner.startToolCallRun(stepContext(session), "fc_1")

    // Assert
    assertEquals("call", run.cutoffEventId)
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun startToolCallRun_scopedCallerNotStoredYet_cutsAtItsLatestEventOutsideOtherScopes() {
    // Arrange: the caller runs in scope `t1`, and a task in scope `t2` stored the latest event.
    val session = testSession()
    session.events.add(
      Event(id = "mine", invocationId = INVOCATION_ID, author = "user", isolationScope = "t1")
    )
    session.events.add(
      Event(id = "task", invocationId = INVOCATION_ID, author = "user", isolationScope = "t2")
    )
    val context = stepContext(session)
    val scoped = context.copy(frameworkData = context.frameworkData.copy(isolationScope = "t1"))

    // Act
    val run = NodeRunner.startToolCallRun(scoped, "fc_1", RUN_PATH)

    // Assert
    assertEquals("mine", run.cutoffEventId)
    assertEquals("t1", run.callerScope)
    // The caller's own call may be unscoped, as a live root stores it, and words may follow it.
    session.events.add(stepCallEvent(id = "call"))
    session.events.add(userEvent("later", "later").copy(isolationScope = "t1"))
    assertEquals("call", NodeRunner.startToolCallRun(scoped, "fc_1", RUN_PATH).cutoffEventId)
  }

  private fun userEvent(id: String, text: String) =
    Event(id = id, invocationId = INVOCATION_ID, author = "user", content = userMessage(text))

  private fun runEvent(invocationId: String = INVOCATION_ID) =
    Event(
      invocationId = invocationId,
      author = "helper",
      content = modelMessage("hi"),
      nodeInfo = NodeInfo(RUN_PATH),
    )

  private fun stepCallEvent(invocationId: String = INVOCATION_ID, id: String = "c-$invocationId") =
    Event(
      id = id,
      invocationId = invocationId,
      author = "step",
      content = modelFunctionCall("helper", id = "fc_1"),
      nodeInfo = NodeInfo(STEP_PATH),
    )

  /** A context of the step at [STEP_PATH] in invocation [INVOCATION_ID] on [session]. */
  @OptIn(FrameworkInternalApi::class)
  private fun stepContext(session: Session): InvocationContext {
    val context = testInvocationContext(session = session, invocationId = INVOCATION_ID)
    return context.copy(frameworkData = context.frameworkData.copy(nodePath = STEP_PATH))
  }

  private companion object {
    const val INVOCATION_ID = "inv-1"
    const val STEP_PATH = "wf@1/step@1"
    const val RUN_PATH = "$STEP_PATH/helper@fc_1"
  }
}
