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
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.awaitToolResponse
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.AgentTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A leaf node that interrupts by surfacing a long-running tool id instead of an output. */
private class InterruptingChild(override val name: String, private val interruptId: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(Event(author = "", longRunningToolIds = setOf(interruptId)))
  }
}

/**
 * A wait-for-output leaf that runs but produces nothing, so a raiseOnWait dispatcher waits on it.
 */
private class WaitingChild(override val name: String) : Node {
  override val waitForOutput: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {}
}

/** A leaf node that echoes the input it received, prefixed with a label. */
private class EchoChild(override val name: String, private val prefix: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit("$prefix:$nodeInput")
  }
}

/** An agent whose node run outputs [value], as a custom agent's can. */
private class FixedOutputAgent(name: String, private val value: String) : BaseAgent(name = name) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(value) }
}

/**
 * An agent that runs [step] on every visit and hands off to [next] on its first, then outputs the
 * step's result.
 */
private class StepThenHandOffAgent(name: String, private val step: Node, private val next: String) :
  BaseAgent(name = name) {
  private var visits = 0
  override val rerunOnResume = true

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val result = context.runNode(step)
    if (++visits == 1) emit(Event(author = "", actions = EventActions(transferToAgent = next)))
    else emit("$name: $result")
  }
}

/**
 * A node that dynamically dispatches [child] via [Context.runNode], then emits [ownOutput] if
 * given, else whatever the child returned, unless [emitResult] is false. With [useAsOutput], the
 * child's output is this node's, so an output this node emits itself is dropped.
 */
private class Dispatcher(
  override val name: String,
  private val child: Node,
  private val childInput: Any? = null,
  private val childRunId: String? = null,
  private val useAsOutput: Boolean = false,
  private val useSubBranch: Boolean = false,
  private val overrideBranch: String? = null,
  private val raiseOnWait: Boolean = false,
  private val ownOutput: Any? = null,
  private val emitResult: Boolean = true,
  override val rerunOnResume: Boolean = true,
  override val config: NodeConfig = NodeConfig(),
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val result =
      context.runNode(
        child,
        nodeInput = childInput ?: nodeInput,
        runId = childRunId,
        useAsOutput = useAsOutput,
        useSubBranch = useSubBranch,
        overrideBranch = overrideBranch,
        raiseOnWait = raiseOnWait,
      )
    if (emitResult) emit(ownOutput ?: result)
  }
}

/** A node that attempts to delegate its output to two dynamic children in one activation. */
private class DoubleDelegatingDispatcher(
  override val name: String,
  private val first: Node,
  private val second: Node,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.runNode(first, useAsOutput = true)
    context.runNode(second, useAsOutput = true)
  }
}

/** A node that dispatches [children] one after another and emits their outputs as a list. */
private class SequentialDispatcher(override val name: String, private val children: List<Node>) :
  Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(children.map { context.runNode(it) })
  }
}

/** A node that dispatches [count] copies of [child] at once and emits their outputs as a list. */
private class ConcurrentDispatcher(
  override val name: String,
  private val child: Node,
  private val count: Int,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val outputs = coroutineScope {
      (1..count).map { async { context.runNode(child, nodeInput = it) } }.awaitAll()
    }
    emit(outputs)
  }
}

/**
 * Dispatches [child], fails on its first attempt, and emits the child's result on the retry its
 * retry policy runs. With [childRunId], the retry shares the child's run.
 */
private class FailsFirstAttemptDispatcher(
  override val name: String,
  private val child: Node,
  private val childInput: Any? = null,
  private val childRunId: String? = null,
  private val useAsOutput: Boolean = false,
) : Node {
  override val rerunOnResume: Boolean = true
  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val result =
      context.runNode(child, nodeInput = childInput, runId = childRunId, useAsOutput = useAsOutput)
    if (context.attemptCount == 1) throw TestNodeException("first attempt")
    emit(result)
  }
}

/**
 * Dispatches [child] through [Context.runNodeUnchecked] with [childRunId] on a sub-branch, as a
 * tool running a node per function call does; the node itself does not rerun on resume.
 */
private class UncheckedDispatcher(
  override val name: String,
  private val child: Node,
  private val childRunId: String,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(context.runNodeUnchecked(child, nodeInput = "in", runId = childRunId, useSubBranch = true))
  }
}

/** Delegates its output to [child], then emits [ownEvent]. */
private class DelegatingEventEmitter(
  override val name: String,
  private val child: Node,
  private val ownEvent: Event,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.runNode(child, useAsOutput = true)
    emit(ownEvent)
  }
}

/**
 * Delegates its output to [child], then assigns an output of its own, and emits [secondOutput] if
 * non-null.
 */
private class DelegatingAssigner(
  override val name: String,
  private val child: Node,
  private val secondOutput: Any? = null,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.runNode(child, useAsOutput = true)
    context.output = "OWN"
    if (secondOutput != null) emit(secondOutput)
  }
}

/** Sets [value] as its caller's output, as if produced by the running caller, then fails. */
private class SetCallerOutputThenFailChild(override val name: String, private val value: Any) :
  Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    checkNotNull(context.parent).output = value
    throw TestNodeException("failed before emitting its output")
  }
}

/** Emits [value] as its output, then fails. */
private class EmitThenFailChild(override val name: String, private val value: Any) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(value)
    throw TestNodeException("failed after its output")
  }
}

/** Emits [value] as its output, then cancels. */
private class EmitThenCancelChild(override val name: String, private val value: Any) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(value)
    throw CancellationException("cancelled after its output")
  }
}

/** Assigns [value] as its output, then fails before the output is emitted. */
private class AssignThenFailChild(override val name: String, private val value: Any) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.output = value
    throw TestNodeException("failed before emitting its output")
  }
}

/** Assigns an output of its own, then delegates its output to [child]. */
private class AssignThenDelegate(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.output = "OWN"
    context.runNode(child, useAsOutput = true)
  }
}

/** Dispatches [child] from its parent's context rather than its own, as an agent transfer does. */
private class ParentScopeDispatcher(override val name: String, private val child: Node) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(checkNotNull(context.parent).runNode(child))
  }
}

/** From its parent workflow's context, runs [first] and then [second], each with useAsOutput. */
private class WorkflowScopeDelegator(
  override val name: String,
  private val first: Node,
  private val second: Node,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val workflowContext = checkNotNull(context.parent)
    val firstOutput = workflowContext.runNode(first, useAsOutput = true)
    val secondOutput = workflowContext.runNode(second, useAsOutput = true)
    emit(listOf(firstOutput, secondOutput))
  }
}

/** Fails the first time it runs in a test and succeeds on every later run. */
private class FailsOnFirstCall(override val name: String) : Node {
  private var calls = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    calls += 1
    if (calls == 1) throw TestNodeException("first call")
    emit("ok")
  }
}

/** Delegates its output to [first]; if that fails, delegates it to [second] instead. */
private class RedelegatingDispatcher(
  override val name: String,
  private val first: Node,
  private val second: Node,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    try {
      context.runNode(first, useAsOutput = true)
    } catch (e: DynamicNodeFailedException) {
      context.runNode(second, useAsOutput = true)
    }
  }
}

/** Emits the session state value under [key] as its output. */
private class StateValueReader(override val name: String, private val key: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(context.state[key])
  }
}

/** A node that catches [catching] from its child's dispatch and emits [fallback] instead. */
private class FailureCatchingDispatcher(
  override val name: String,
  private val child: Node,
  private val fallback: Any?,
  private val useAsOutput: Boolean = false,
  private val catching: KClass<out Exception> = DynamicNodeFailedException::class,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val result =
      try {
        context.runNode(child, useAsOutput = useAsOutput)
      } catch (e: Exception) {
        if (!catching.isInstance(e)) throw e
        fallback
      }
    emit(result)
  }
}

/** Dispatches [child], catches its failure, and emits the failed node's path and error message. */
private class FailureReporter(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    try {
      context.runNode(child)
    } catch (e: DynamicNodeFailedException) {
      emit("${e.errorNodePath}: ${e.error.message}")
    }
  }
}

/** Asks its caller not to summarize its result, then emits [value]. */
private class SkipSummarizingChild(override val name: String, private val value: Any) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.actions.skipSummarization = true
    emit(value)
  }
}

/** Dispatches [child], then emits whether its own actions ask to skip summarization. */
private class SkipSummarizationProbe(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.runNode(child)
    emit(context.actions.skipSummarization)
  }
}

class DynamicDispatchTest {

  @Test
  fun runNode_callerDoesNotRerunOnResume_isRejected() {
    // Arrange: a dynamically scheduled child may be interrupted, so the workflow re-runs the parent
    // to collect its answer - which only works if the dispatching node reruns on resume.
    val dispatcher = Dispatcher("dispatcher", Emitter("child", "C"), rerunOnResume = false)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflow) }

    // Assert
    assertContains(error.message!!, "must set rerunOnResume = true")
  }

  @Test
  fun runNode_childNameThatCorruptsPaths_isRejected() {
    for (name in listOf("", "a/b", "a@b", "a.b")) {
      // Arrange: a name graph nodes may not have, because it would corrupt the child's paths.
      val workflow =
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, Dispatcher("dispatcher", Emitter(name, "C")))),
        )

      // Act
      val error =
        assertFailsWith<IllegalArgumentException>("name \"$name\"") { runWorkflow(workflow) }

      // Assert: the same check a graph node's name gets.
      assertContains(error.message!!, "A node name must", message = "name \"$name\"")
    }
  }

  @Test
  fun runNode_allDigitRunId_isRejected() {
    // Arrange
    val dispatcher = Dispatcher("dispatcher", Emitter("child", "C"), childRunId = "1")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalArgumentException> { runWorkflow(workflow) }

    // Assert
    assertContains(
      error.message!!,
      "runId \"1\" for node 'child' must contain a non-digit character",
    )
  }

  @Test
  fun runNode_runIdThatCorruptsPaths_isRejected() {
    for (runId in listOf("a/b", "a@b", "a.b")) {
      // Arrange: the run id becomes part of the child's node path and branch, like its name.
      val dispatcher = Dispatcher("dispatcher", Emitter("child", "C"), childRunId = runId)
      val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

      // Act
      val error =
        assertFailsWith<IllegalArgumentException>("runId \"$runId\"") { runWorkflow(workflow) }

      // Assert
      assertContains(error.message!!, "runId \"$runId\" for node 'child' must not contain")
    }
  }

  @Test
  fun runNode_secondUseAsOutputOnSameNode_isRejected() {
    // Arrange
    val dispatcher =
      DoubleDelegatingDispatcher("dispatcher", Emitter("first", "A"), Emitter("second", "B"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflow) }

    // Assert
    assertContains(error.message!!, "already delegated its output")
  }

  @Test
  fun runNode_childProducesOutput_returnsItToCaller() {
    // Arrange
    val dispatcher = Dispatcher("dispatcher", Emitter("child", "CHILD_OUT"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val outputEvent = events.single {
      it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null
    }
    assertEquals("CHILD_OUT", outputEvent.output)
    assertEquals(listOf("wf@1/dispatcher@1", "wf@1"), outputEvent.nodeInfo?.outputFor)
  }

  @Test
  fun runNode_customRunId_namesChildRunInPath() {
    // Arrange
    val dispatcher =
      Dispatcher("dispatcher", EchoChild("child", "echo"), childInput = "x", childRunId = "custom")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/child@custom" }
    assertEquals("echo:x", childEvent.output)
  }

  @Test
  fun runNode_useAsOutput_childOutputReplacesParentOutput() {
    // Arrange
    val dispatcher =
      Dispatcher(
        "dispatcher",
        Emitter("child", "CHILD_OUT"),
        useAsOutput = true,
        emitResult = false,
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the child's output event counts for the parent's and workflow's paths too, and the
    // parent emits no output event of its own.
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" }
    assertEquals("CHILD_OUT", childEvent.output)
    assertEquals(
      listOf("wf@1/dispatcher@1/child@1", "wf@1/dispatcher@1", "wf@1"),
      childEvent.nodeInfo?.outputFor,
    )
    assertEquals(0, events.count { it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null })
  }

  @Test
  fun runNode_useAsOutput_forwardsChildOutputDownstream() {
    // Arrange
    val dispatcher =
      Dispatcher(
        "dispatcher",
        Emitter("child", "CHILD_OUT"),
        useAsOutput = true,
        emitResult = false,
      )
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val afterEvent = events.single { it.nodeInfo?.path == "wf@1/after@1" }
    assertEquals("after:CHILD_OUT", afterEvent.output)
  }

  @Test
  fun runner_useAsOutputThenParentReturnsChildOutput_storesOnlyTheChildsOutputEvent() {
    // Arrange: the dispatcher emits the child's result, like an adk-python delegating function.
    val dispatcher =
      Dispatcher("dispatcher", EchoChild("child", "echo"), childInput = "in", useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: only the child's event carries the output, and the successor receives it.
    val outputEvents = session.events.filter { it.output != null }
    assertEquals(
      listOf("wf@1/dispatcher@1/child@1", "wf@1/after@1"),
      outputEvents.map { it.nodeInfo?.path },
    )
    assertEquals(
      listOf("wf@1/dispatcher@1/child@1", "wf@1/dispatcher@1"),
      outputEvents[0].nodeInfo?.outputFor,
    )
    assertEquals("after:echo:in", outputEvents[1].output)
  }

  @Test
  fun runNode_useAsOutputThenParentEmitsOutput_dropsIt() {
    // Arrange: the dispatcher delegates its output, then emits one of its own anyway.
    val dispatcher =
      Dispatcher(
        "dispatcher",
        Emitter("child", "CHILD_OUT"),
        useAsOutput = true,
        ownOutput = "DISPATCHER_OWN",
      )
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the dispatcher's output-only event is not sent; the successor gets the child's.
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/dispatcher@1" })
    assertEquals("after:CHILD_OUT", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runNode_useAsOutputCallerRetriedThenReturnsChildOutput_emitsTheSharedOutputOnce() {
    // Arrange: the retry adopts its shared delegate's output, then emits that output again.
    val dispatcher =
      FailsFirstAttemptDispatcher(
        "dispatcher",
        Emitter("child", "CHILD_OUT"),
        childRunId = "c",
        useAsOutput = true,
      )
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val outputs = events.filter { it.output != null }.map { it.nodeInfo?.path to it.output }
    assertEquals(
      listOf(
        "wf@1/dispatcher@1/child@c" to "CHILD_OUT",
        "wf@1/dispatcher@1" to "CHILD_OUT",
        "wf@1/after@1" to "after:CHILD_OUT",
      ),
      outputs,
    )
  }

  @Test
  fun runNode_useAsOutput_deferredOutputCarriesDispatcherPath() {
    // Arrange: the child assigns its output instead of emitting it, so the runtime emits it on the
    // deferred path at the end of the child's run rather than stamping an event the child sent.
    val dispatcher =
      Dispatcher(
        "dispatcher",
        OutputAssigner("child", "CHILD_OUT"),
        useAsOutput = true,
        emitResult = false,
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the deferred event counts for the child's own path, the dispatcher, and the workflow.
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" }
    assertEquals("CHILD_OUT", childEvent.output)
    assertEquals(
      listOf("wf@1/dispatcher@1/child@1", "wf@1/dispatcher@1", "wf@1"),
      childEvent.nodeInfo?.outputFor,
    )
  }

  @Test
  fun runNode_useAsOutputThroughNestedWorkflow_reachesDownstreamNode() {
    // Arrange: a silent delegator runs an inner workflow with useAsOutput = true and emits nothing
    // itself; the inner workflow's terminal node output attributes up through both and feeds the
    // downstream node.
    val step1 = Emitter("step_1", "step_1_done")
    val step2 = EchoChild("step_2", "final")
    val innerWf =
      Workflow(name = "inner_wf", edges = listOf(Edge(Start, step1), Edge(step1, step2)))
    val nodeA = Dispatcher("node_a", innerWf, useAsOutput = true, emitResult = false)
    val after = EchoChild("after", "after")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, nodeA), Edge(nodeA, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val step2Event = events.single { it.nodeInfo?.path == "wf@1/node_a@1/inner_wf@1/step_2@1" }
    assertEquals("final:step_1_done", step2Event.output)
    assertEquals(
      listOf("wf@1/node_a@1/inner_wf@1/step_2@1", "wf@1/node_a@1/inner_wf@1", "wf@1/node_a@1"),
      step2Event.nodeInfo?.outputFor,
    )
    val afterEvent = events.single { it.nodeInfo?.path == "wf@1/after@1" }
    assertEquals("after:final:step_1_done", afterEvent.output)
    assertEquals(listOf("wf@1/after@1", "wf@1"), afterEvent.nodeInfo?.outputFor)
  }

  @Test
  fun runNode_useAsOutputWorkflowWithOutputSchema_callerGetsValidatedOutput() {
    // Arrange: the terminal node emits Content, which the inner workflow's schema reads as a
    // string.
    val leaf = Emitter("leaf", Content(parts = listOf(Part(text = "hi"))))
    val innerWf =
      Workflow(
        name = "inner_wf",
        edges = listOf(Edge(Start, leaf)),
        outputSchema = Schema(type = Type.STRING),
      )
    val nodeA = Dispatcher("node_a", innerWf, useAsOutput = true, emitResult = false)
    val after = EchoChild("after", "after")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, nodeA), Edge(nodeA, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val afterEvent = events.single { it.nodeInfo?.path == "wf@1/after@1" }
    assertEquals("after:hi", afterEvent.output)
  }

  @Test
  fun runNode_childFails_failsDispatcher() {
    // Arrange
    val child = ThrowingNode("child") { TestNodeException("child boom") }
    val dispatcher = Dispatcher("dispatcher", child)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))
    val events = mutableListOf<Event>()

    // Act: the child's failure is wrapped and carried up, failing the dispatcher and the run.
    val error =
      assertFailsWith<TestNodeException> {
        runBlocking { workflow.runAsync(testInvocationContext()).collect { events.add(it) } }
      }

    // Assert: the run fails with the child's own error, reported once, at the child's path; the
    // dispatcher carries the failure up without an error event of its own.
    assertContains(error.message!!, "child boom")
    val errorEvents = events.filter { it.errorCode != null }
    assertEquals(listOf("wf@1/dispatcher@1/child@1"), errorEvents.map { it.nodeInfo?.path })
  }

  @Test
  fun runNode_dispatcherCatchesChildFailure_carriesOn() {
    // Arrange
    val child = ThrowingNode("child") { TestNodeException("child boom") }
    val dispatcher = FailureCatchingDispatcher("dispatcher", child, "RECOVERED")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the child still reports its failure, and the dispatcher completes with its fallback.
    assertEquals(
      1,
      events.count { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" && it.errorCode != null },
    )
    val outputEvent = events.single {
      it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null
    }
    assertEquals("RECOVERED", outputEvent.output)
  }

  @Test
  fun runNode_childInterrupts_leavesDispatcherWaiting() {
    // Arrange: the child asks for input, so the dispatcher inherits the interrupt and its successor
    // must not run.
    val dispatcher = Dispatcher("dispatcher", InterruptingChild("child", "ask"))
    val after = Emitter("after", "AFTER")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the child's interrupt surfaces, and the waiting dispatcher never triggers its
    // successor.
    assertContains(events.flatMap { it.longRunningToolIds }, "ask")
    assertEquals(0, events.count { it.nodeInfo?.path == "wf@1/after@1" })
  }

  @Test
  fun runNode_dispatcherCatchesExceptionsAndChildInterrupts_stillWaits() {
    // Arrange
    val dispatcher =
      FailureCatchingDispatcher(
        "dispatcher",
        InterruptingChild("child", "ask"),
        "X",
        catching = Exception::class,
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertContains(events.flatMap { it.longRunningToolIds }, "ask")
    assertEquals(0, events.count { it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null })
  }

  @Test
  fun runNode_useSubBranch_childGetsBranchBelowDispatcher() {
    // Arrange
    val dispatcher = Dispatcher("dispatcher", Emitter("child", "C"), useSubBranch = true)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the child's events sit on a sub-branch derived from its name and run id.
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" }
    assertEquals("child@1", childEvent.branch)
  }

  @Test
  fun runNode_raiseOnWaitAndNoChildOutput_abortsDispatcher() {
    // Arrange: a wait-for-output child produces nothing, and raiseOnWait makes the dispatcher treat
    // that as itself waiting, so it aborts before emitting its own output.
    val dispatcher =
      Dispatcher("dispatcher", WaitingChild("child"), raiseOnWait = true, ownOutput = "AFTER_WAIT")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the dispatcher never reached its own emit.
    assertEquals(0, events.count { it.output == "AFTER_WAIT" })
  }

  @Test
  fun runNode_raiseOnWaitAndChildAssignsNull_abortsDispatcher() {
    // Arrange
    val dispatcher =
      Dispatcher(
        "dispatcher",
        OutputAssigner("child", null, waitForOutput = true),
        raiseOnWait = true,
        ownOutput = "AFTER_WAIT",
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(0, events.count { it.output == "AFTER_WAIT" })
  }

  @Test
  fun runNode_raiseOnWaitAndWorkflowChildWithoutOutput_abortsDispatcher() {
    // Arrange: the inner workflow's only node produces no output, so the workflow has none either.
    val silent = StubNode("silent")
    val innerWf = Workflow(name = "inner_wf", edges = listOf(Edge(Start, silent)))
    val dispatcher = Dispatcher("dispatcher", innerWf, raiseOnWait = true, ownOutput = "AFTER_WAIT")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(0, events.count { it.output == "AFTER_WAIT" })
  }

  @Test
  fun runNode_waitingChildWithoutRaiseOnWait_returnsNullAndCarriesOn() {
    // Arrange
    val dispatcher = Dispatcher("dispatcher", WaitingChild("child"), ownOutput = "AFTER_WAIT")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val outputEvent = events.single {
      it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null
    }
    assertEquals("AFTER_WAIT", outputEvent.output)
  }

  @Test
  fun runNode_overrideBranch_replacesChildBranch() {
    // Arrange
    val plain = Dispatcher("plain", Emitter("child", "C"), overrideBranch = "tool.call@1")
    val sub =
      Dispatcher("sub", Emitter("child", "C"), overrideBranch = "tool.call@1", useSubBranch = true)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, plain), Edge(plain, sub)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the override replaces the dispatcher's branch, and a sub-branch derives from it.
    assertEquals(
      "tool.call@1",
      events.single { it.nodeInfo?.path == "wf@1/plain@1/child@1" }.branch,
    )
    assertEquals(
      "tool.call@1.child@1",
      events.single { it.nodeInfo?.path == "wf@1/sub@1/child@1" }.branch,
    )
  }

  @Test
  fun runNode_autoRunIds_countEachChildNameSeparately() {
    // Arrange
    val a = EchoChild("a", "a")
    val b = EchoChild("b", "b")
    val dispatcher = SequentialDispatcher("dispatcher", listOf(a, b, a))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val childPaths =
      events.mapNotNull { it.nodeInfo?.path }.filter { it.count { c -> c == '/' } == 2 }
    assertEquals(
      listOf("wf@1/dispatcher@1/a@1", "wf@1/dispatcher@1/b@1", "wf@1/dispatcher@1/a@2"),
      childPaths,
    )
  }

  @Test
  fun runNode_concurrentDispatches_getDistinctRunIds() {
    // Arrange: many children dispatched at once on a multi-threaded dispatcher all allocate from
    // the same node's run counter.
    val count = 64
    val dispatcher = ConcurrentDispatcher("dispatcher", EchoChild("child", "echo"), count)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events =
      runBlocking(Dispatchers.Default) { workflow.runAsync(testInvocationContext()).toList() }

    // Assert: every child ran under a distinct path, and each call got its own child's output back.
    val childPaths = events.mapNotNull { it.nodeInfo?.path }.filter { "/child@" in it }
    assertEquals((1..count).map { "wf@1/dispatcher@1/child@$it" }.toSet(), childPaths.toSet())
    assertEquals(count, childPaths.size)
    val outputEvent = events.single {
      it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null
    }
    assertEquals((1..count).map { "echo:$it" }, outputEvent.output)
  }

  @Test
  fun runNode_useAsOutputOnTerminalNode_attributesOutputToEveryLevel() {
    // Arrange: node_a is terminal, so the delegated output also counts for the outer workflow.
    val step1 = Emitter("step_1", "step_1_done")
    val step2 = EchoChild("step_2", "final")
    val innerWf =
      Workflow(name = "inner_wf", edges = listOf(Edge(Start, step1), Edge(step1, step2)))
    val nodeA = Dispatcher("node_a", innerWf, useAsOutput = true, emitResult = false)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, nodeA)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: step_1 stays inside the inner graph; step_2 is the only output node_a and wf report.
    val outputEvents = events.filter { it.output != null }
    assertEquals(
      listOf("wf@1/node_a@1/inner_wf@1/step_1@1", "wf@1/node_a@1/inner_wf@1/step_2@1"),
      outputEvents.map { it.nodeInfo?.path },
    )
    assertEquals(listOf("wf@1/node_a@1/inner_wf@1/step_1@1"), outputEvents[0].nodeInfo?.outputFor)
    assertEquals(
      listOf(
        "wf@1/node_a@1/inner_wf@1/step_2@1",
        "wf@1/node_a@1/inner_wf@1",
        "wf@1/node_a@1",
        "wf@1",
      ),
      outputEvents[1].nodeInfo?.outputFor,
    )
  }

  @Test
  fun runNode_childFailsUnderDispatcherRetryPolicy_isNotRetried() {
    // Arrange: the dispatcher may retry, but a dynamic child's failure is carried up, not retried.
    val child = ThrowingNode("child") { TestNodeException("child boom") }
    val retry = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    val dispatcher = Dispatcher("dispatcher", child, config = NodeConfig(retryConfig = retry))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))
    val events = mutableListOf<Event>()

    // Act
    val error =
      assertFailsWith<TestNodeException> {
        runBlocking { workflow.runAsync(testInvocationContext()).collect { events.add(it) } }
      }

    // Assert: the child ran once, and the run failed with its error.
    assertContains(error.message!!, "child boom")
    val childPaths = events.mapNotNull { it.nodeInfo?.path }.filter { "/child@" in it }.toSet()
    assertEquals(setOf("wf@1/dispatcher@1/child@1"), childPaths)
  }

  @Test
  fun runNode_useAsOutputThenParentEmitsMessageAsOutput_sendsItAsAPlainMessage() {
    // Arrange: a message-as-output event's content is the node's output.
    val content = Content(parts = listOf(Part(text = "own text")))
    val ownEvent =
      Event(author = "", content = content, nodeInfo = NodeInfo(messageAsOutput = true))
    val dispatcher = DelegatingEventEmitter("dispatcher", Emitter("child", "CHILD_OUT"), ownEvent)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the text still goes out, but not as an output, so the successor gets the child's.
    val message = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" }
    assertEquals(content, message.content)
    assertEquals(NodeInfo(path = "wf@1/dispatcher@1"), message.nodeInfo)
    assertEquals("after:CHILD_OUT", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runNode_useAsOutputThenParentWritesState_keepsStateWrite() {
    // Arrange: after delegating its output, the caller may still write state.
    val stateWrite = EventActions(stateDelta = mutableMapOf("written" to "yes"))
    val ownEvent = Event(author = "", actions = stateWrite)
    val dispatcher = DelegatingEventEmitter("dispatcher", Emitter("child", "CHILD_OUT"), ownEvent)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val dispatcherEvents = events.filter { it.nodeInfo?.path == "wf@1/dispatcher@1" }
    val stateEvent = dispatcherEvents.single { it.actions.stateDelta.isNotEmpty() }
    assertEquals(mapOf<String, Any>("written" to "yes"), stateEvent.actions.stateDelta.toMap())
    assertEquals(0, dispatcherEvents.count { it.output != null })
  }

  @Test
  fun runNode_useAsOutputThenParentEmitsOutputWithStateWrite_sendsTheStateWriteAlone() {
    // Arrange: the caller's event carries an output of its own and a state write.
    val stateWrite = EventActions(stateDelta = mutableMapOf("written" to "yes"))
    val ownEvent = Event(author = "", output = "OWN", actions = stateWrite)
    val dispatcher = DelegatingEventEmitter("dispatcher", Emitter("child", "CHILD_OUT"), ownEvent)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val dispatcherEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" }
    assertEquals(mapOf<String, Any>("written" to "yes"), dispatcherEvent.actions.stateDelta.toMap())
    assertNull(dispatcherEvent.output)
    assertEquals("after:CHILD_OUT", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runNode_useAsOutputThenParentEmitsOutputWithRoute_sendsTheRouteAlone() {
    // Arrange: the route must reach the session, where a resumed run reads it back.
    val ownEvent = Event(author = "", output = "OWN", actions = EventActions(route = listOf(yes())))
    val dispatcher = DelegatingEventEmitter("dispatcher", Emitter("child", "CHILD_OUT"), ownEvent)
    val onYes = EchoChild("on_yes", "yes")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, onYes, yes())))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val dispatcherEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" }
    assertEquals(listOf(yes()), dispatcherEvent.actions.route)
    assertNull(dispatcherEvent.output)
    assertEquals("yes:CHILD_OUT", events.single { it.nodeInfo?.path == "wf@1/on_yes@1" }.output)
  }

  @Test
  fun runNode_useAsOutputThenCallerAssignsOutput_ignoresIt() {
    // Arrange: the caller delegates its output, then assigns one of its own anyway.
    val dispatcher = DelegatingAssigner("dispatcher", Emitter("child", "CHILD_OUT"))
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertTrue(events.none { it.output == "OWN" })
    assertEquals("after:CHILD_OUT", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runNode_useAsOutputThenCallerProducesTwoOutputs_failsCaller() {
    // Arrange: the caller delegates its output, then assigns one of its own and emits another.
    val dispatcher =
      DelegatingAssigner("dispatcher", Emitter("child", "CHILD_OUT"), secondOutput = "SECOND")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflow) }

    // Assert: the dropped first output still counts, as in adk-python.
    assertContains(error.message!!, "produced a second output")
  }

  @Test
  fun runNode_callerAssignsOutputThenDelegates_failsCaller() {
    // Arrange: the caller already has an output when it asks a child for one.
    val dispatcher = AssignThenDelegate("dispatcher", Emitter("child", "CHILD_OUT"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflow) }

    // Assert: the caller can't hand over an output it already has.
    assertContains(error.message!!, "already produced an output and cannot delegate")
  }

  @Test
  fun runNode_delegateFails_callerFallsBackToItsOwnOutput() {
    // Arrange: the delegate fails, and the caller catches that and produces its own output.
    val child = ThrowingNode("child") { TestNodeException("child boom") }
    val dispatcher = FailureCatchingDispatcher("dispatcher", child, "FALLBACK", useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the failed delegation was released, so the fallback is the caller's output.
    assertEquals(
      "after:FALLBACK",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_callerOutputDroppedThenDelegateFailsBeforeEmitting_failsTheFallback() {
    // Arrange: the caller's early output is dropped; its delegate then fails, so it falls back.
    val child = SetCallerOutputThenFailChild("child", "EARLY")
    val dispatcher = FailureCatchingDispatcher("dispatcher", child, "FALLBACK", useAsOutput = true)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflow) }

    // Assert: the dropped output still counts after the release, as in adk-python.
    assertContains(error.message!!, "produced a second output")
  }

  @Test
  fun runNode_delegateNameRejected_callerFallsBackToItsOwnOutput() {
    // Arrange: the delegate never runs, since its name would corrupt the child's paths.
    val dispatcher =
      FailureCatchingDispatcher(
        "dispatcher",
        Emitter("a/b", "C"),
        "FALLBACK",
        useAsOutput = true,
        catching = IllegalArgumentException::class,
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val output = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null }
    assertEquals("FALLBACK", output.output)
  }

  @Test
  fun runNode_delegateAssignsOutputThenFails_callerFallsBackToItsOwnOutput() {
    // Arrange: the delegate's assigned output was never emitted.
    val child = AssignThenFailChild("child", "CHILD_OUT")
    val dispatcher = FailureCatchingDispatcher("dispatcher", child, "FALLBACK", useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(
      "after:FALLBACK",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
    assertEquals(0, events.count { it.output == "CHILD_OUT" })
  }

  @Test
  fun runNode_delegateFailsAfterEmittingOutput_dropsTheCallersFallback() {
    // Arrange: the delegate already emitted its output for the caller when it fails.
    val child = EmitThenFailChild("child", "CHILD_OUT")
    val dispatcher = FailureCatchingDispatcher("dispatcher", child, "FALLBACK", useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the caller's output is already the one the delegate emitted.
    assertTrue(events.none { it.output == "FALLBACK" })
    assertEquals(
      "after:CHILD_OUT",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_delegateFailsAfterEmittingOutput_successorGetsThatOutput() {
    // Arrange: the caller catches the delegate's failure and produces nothing itself.
    val child = EmitThenFailChild("child", "CHILD_OUT")
    val dispatcher = FailureCatchingDispatcher("dispatcher", child, null, useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the successor sees the output the event stream attributes to the caller, as a
    // resume would.
    assertEquals(
      "after:CHILD_OUT",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_sameNameAsGraphNode_sharesRunCounter() {
    // Arrange: coordinator runs as a graph node, then helper runs another coordinator from the
    // workflow's own context, the way an agent transferring back re-enters its parent.
    val coordinator = EchoChild("coordinator", "graph")
    val helper = ParentScopeDispatcher("helper", EchoChild("coordinator", "dynamic"))
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, coordinator), Edge(coordinator, helper)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the dynamic run continues the graph node's numbering instead of reusing its path.
    val coordinatorPaths =
      events.mapNotNull { it.nodeInfo?.path }.filter { "/coordinator@" in it }.distinct()
    assertEquals(listOf("wf@1/coordinator@1", "wf@1/coordinator@2"), coordinatorPaths)
  }

  @Test
  fun runNode_useAsOutputFromWorkflowContext_doesNotClaimDelegation() {
    // Arrange: two useAsOutput dispatches from the workflow's own context. A workflow keeps its own
    // output, so neither claims delegation; from any other node the second would be rejected.
    val helper = WorkflowScopeDelegator("helper", Emitter("first", "A"), Emitter("second", "B"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, helper)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: both dispatches ran and returned their outputs.
    val helperOutput = events.single { it.nodeInfo?.path == "wf@1/helper@1" && it.output != null }
    assertEquals(listOf("A", "B"), helperOutput.output)
  }

  @Test
  fun workflowRetry_innerNodeFails_rerunsNodesUnderSamePaths() {
    // Arrange: the inner workflow's only node fails once, and the inner workflow's own retry
    // policy runs the whole graph again.
    val flaky = FailsOnFirstCall("flaky")
    val inner =
      Workflow(
        name = "inner",
        edges = listOf(Edge(Start, flaky)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, inner)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: each run of the workflow numbers its nodes from 1 again.
    val flakyPaths = events.mapNotNull { it.nodeInfo?.path }.filter { "/flaky@" in it }
    assertEquals(listOf("wf@1/inner@1/flaky@1", "wf@1/inner@1/flaky@1"), flakyPaths)
    assertEquals(
      "ok",
      events.single { it.nodeInfo?.path == "wf@1/inner@1/flaky@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_dispatcherRetried_childrenContinueRunNumbering() {
    // Arrange: the dispatcher runs its child on both attempts and fails only the first.
    val dispatcher =
      FailsFirstAttemptDispatcher("dispatcher", EchoChild("child", "echo"), childInput = "in")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the second attempt's child is a new run, not a replay of the first attempt's path.
    val childPaths = events.mapNotNull { it.nodeInfo?.path }.filter { "/child@" in it }
    assertEquals(listOf("wf@1/dispatcher@1/child@1", "wf@1/dispatcher@1/child@2"), childPaths)
    val outputEvent = events.single {
      it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null
    }
    assertEquals("echo:in", outputEvent.output)
  }

  @Test
  fun runNodeUnchecked_callerFailsRunNodeChecks_stillRunsChild() {
    // Arrange: the dispatcher does not rerun on resume and passes an all-digit run id, both of
    // which the public runNode rejects.
    val dispatcher = UncheckedDispatcher("dispatcher", EchoChild("child", "echo"), childRunId = "7")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the child ran under the given id on its own sub-branch, and its output came back.
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/child@7" }
    assertEquals("child@7", childEvent.branch)
    val outputEvent = events.single {
      it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null
    }
    assertEquals("echo:in", outputEvent.output)
  }

  @Test
  fun runNodeUnchecked_runIdThatCorruptsPaths_isRejected() {
    // Arrange: the unchecked path skips caller policy, not path safety.
    val dispatcher =
      UncheckedDispatcher("dispatcher", EchoChild("child", "echo"), childRunId = "a/b")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val error = assertFailsWith<IllegalArgumentException> { runWorkflow(workflow) }

    // Assert
    assertContains(error.message!!, "runId \"a/b\" for node 'child' must not contain")
  }

  @Test
  fun runNode_useAsOutputWorkflowFailsAfterTerminalEmits_dropsTheCallersFallback() {
    // Arrange: the inner workflow's terminal node already emitted its output for the caller before
    // failing.
    val innerWf =
      Workflow(
        name = "inner_wf",
        edges = listOf(Edge(Start, EmitThenFailChild("term", "CHILD_OUT"))),
      )
    val dispatcher =
      FailureCatchingDispatcher("dispatcher", innerWf, "FALLBACK", useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertTrue(events.none { it.output == "FALLBACK" })
    assertEquals(
      "after:CHILD_OUT",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_useAsOutputWorkflowFailsAfterTerminalEmits_successorGetsThatOutput() {
    // Arrange: the caller catches the inner workflow's failure and produces nothing itself.
    val innerWf =
      Workflow(
        name = "inner_wf",
        edges = listOf(Edge(Start, EmitThenFailChild("term", "CHILD_OUT"))),
      )
    val dispatcher =
      FailureCatchingDispatcher("dispatcher", innerWf, fallback = null, useAsOutput = true)
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the successor sees the output the terminal node emitted for the caller.
    assertEquals(
      "after:CHILD_OUT",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_delegateCancelledAfterEmittingOutput_dropsTheCallersFallback() {
    // Arrange: the delegate cancels itself after emitting its output; the caller wrongly catches
    // that CancellationException and tries to fall back.
    val child = EmitThenCancelChild("child", "CHILD_OUT")
    val dispatcher =
      FailureCatchingDispatcher(
        "dispatcher",
        child,
        "FALLBACK",
        useAsOutput = true,
        catching = CancellationException::class,
      )
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertTrue(events.none { it.output == "FALLBACK" })
    assertEquals(
      "after:CHILD_OUT",
      events.single { it.nodeInfo?.path == "wf@1/after@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_useAsOutputChildProducesNoOutputThenParentEmits_dropsIt() {
    // Arrange: the delegation holds even though the child finishes without an output.
    val dispatcher =
      Dispatcher("dispatcher", StubNode("child"), useAsOutput = true, ownOutput = "OWN")
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: the dispatcher has no output, so its successor gets no input.
    assertTrue(events.none { it.output == "OWN" })
    assertEquals("after:null", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runNode_notANodeActivation_isRejected() {
    // Arrange
    val context = Context(testInvocationContext())

    // Act
    val error =
      assertFailsWith<IllegalStateException> {
        runBlocking { context.runNode(Emitter("child", "C")) }
      }

    // Assert
    assertContains(error.message!!, "node activation")
  }

  @Test
  fun runNode_emptyRunId_autoGeneratesRunId() {
    // Arrange
    val dispatcher = Dispatcher("dispatcher", Emitter("child", "C"), childRunId = "")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" }
    assertEquals("C", childEvent.output)
  }

  @Test
  fun runNode_delegateFailsBeforeEmitting_callerCanDelegateAgain() {
    // Arrange
    val first = ThrowingNode("first") { TestNodeException("first failed") }
    val dispatcher = RedelegatingDispatcher("dispatcher", first, Emitter("second", "SECOND"))
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals("after:SECOND", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runner_useAsOutputChild_storesItsOutputForTheCallerAndSuccessor() {
    // Arrange
    val dispatcher =
      Dispatcher(
        "dispatcher",
        EchoChild("child", "echo"),
        childInput = "in",
        useAsOutput = true,
        emitResult = false,
      )
    val after = EchoChild("after", "after")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, after)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the dispatcher stores no output event of its own; the child's counts for it.
    val outputEvents = session.events.filter { it.output != null }
    assertEquals(
      listOf("wf@1/dispatcher@1/child@1", "wf@1/after@1"),
      outputEvents.map { it.nodeInfo?.path },
    )
    assertEquals(
      listOf("wf@1/dispatcher@1/child@1", "wf@1/dispatcher@1"),
      outputEvents[0].nodeInfo?.outputFor,
    )
    assertEquals("after:echo:in", outputEvents[1].output)
  }

  @Test
  fun runner_childUpdatesState_stateIsStoredAndReachesSuccessor() {
    // Arrange
    val dispatcher = Dispatcher("dispatcher", StateWriter("writer", key = "color"))
    val reader = StateValueReader("reader", key = "color")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, reader)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals("v", session.state["color"])
    val writerEvent = session.events.single { it.nodeInfo?.path == "wf@1/dispatcher@1/writer@1" }
    assertEquals("v", writerEvent.actions.stateDelta["color"])
    val readerEvent = session.events.single { it.nodeInfo?.path == "wf@1/reader@1" }
    assertEquals("v", readerEvent.output)
  }

  @Test
  fun runner_childIsWorkflow_innerEventsAreStoredUnderTheDispatcher() {
    // Arrange
    val step1 = Emitter("step_1", "step_1_done")
    val step2 = EchoChild("step_2", "final")
    val innerWf =
      Workflow(name = "inner_wf", edges = listOf(Edge(Start, step1), Edge(step1, step2)))
    val nodeA = Dispatcher("node_a", innerWf, useAsOutput = true, emitResult = false)
    val after = EchoChild("after", "after")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, nodeA), Edge(nodeA, after)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    val outputEvents = session.events.filter { it.output != null }
    assertEquals(
      listOf(
        "wf@1/node_a@1/inner_wf@1/step_1@1",
        "wf@1/node_a@1/inner_wf@1/step_2@1",
        "wf@1/after@1",
      ),
      outputEvents.map { it.nodeInfo?.path },
    )
    assertEquals("after:final:step_1_done", outputEvents.last().output)
  }

  @Test
  fun runNode_childFails_throwsDynamicNodeFailedExceptionWithItsError() {
    // Arrange
    val child = ThrowingNode("child") { TestNodeException("child boom") }
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, FailureReporter("dispatcher", child))))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    val output = events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" && it.output != null }
    assertEquals("wf@1/dispatcher@1/child@1: child boom", output.output)
  }

  @Test
  fun runNode_childSkipsSummarization_callerInheritsIt() {
    // Arrange
    val probe = SkipSummarizationProbe("dispatcher", SkipSummarizingChild("child", "C"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, probe)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(true, events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" }.output)
  }

  @Test
  fun runNode_workflowStepSkipsSummarization_callerInheritsIt() {
    // Arrange
    val inner =
      Workflow(name = "inner", edges = listOf(Edge(Start, SkipSummarizingChild("step", "S"))))
    val probe = SkipSummarizationProbe("dispatcher", inner)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, probe)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(true, events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" }.output)
  }

  @Test
  fun runNode_workflowStepSkipsSummarizationThenFails_callerStillInheritsIt() {
    // Arrange: as in ADK Python, a step that fails still passes the flag to the workflow's caller.
    val skipsThenFails =
      object : Node {
        override val name = "step"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          context.actions.skipSummarization = true
          throw TestNodeException("broken")
        }
      }
    val inner = Workflow(name = "inner", edges = listOf(Edge(Start, skipsThenFails)))
    val probe =
      object : Node {
        override val name = "dispatcher"
        override val rerunOnResume = true

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          try {
            context.runNode(inner)
          } catch (e: DynamicNodeFailedException) {
            emit(context.actions.skipSummarization)
          }
        }
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, probe)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(true, events.single { it.nodeInfo?.path == "wf@1/dispatcher@1" }.output)
  }

  @Test
  fun runNode_fromWorkflowContextChildInterrupts_workflowPublishesNoOutput() {
    // Arrange: the child pauses on the workflow's own context, so its dispatcher completes.
    val helper = ParentScopeDispatcher("helper", InterruptingChild("child", "ask"))
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, helper), Edge(helper, Emitter("after", "AFTER"))),
      )

    // Act
    val (root, events) = runScheduled(workflow)

    // Assert: the successor still ran, but its output is not the workflow's.
    assertEquals("AFTER", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
    assertEquals(setOf("ask"), root.interruptIds)
    assertFalse(root.hasProducedOutput)
  }

  @Test
  fun runNode_fromWorkflowContextChildInterrupts_workflowEmitsNoEndOfAgent() {
    // Arrange
    val helper = ParentScopeDispatcher("helper", InterruptingChild("child", "ask"))
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, helper), Edge(helper, Emitter("after", "AFTER"))),
      )

    // Act
    val (root, events) = runScheduled(workflow, resumable = true)

    // Assert: the run is resumable, since it records checkpoints, yet it does not end the agent.
    assertTrue(events.any { it.actions.agentState != null })
    assertEquals(setOf("ask"), root.interruptIds)
    assertEquals(0, events.count { it.actions.endOfAgent })
  }

  @Test
  fun runNode_useAsOutputWorkflowReadsOutputAsNull_callerHasNoOutput() {
    // Arrange: the inner workflow's schema reads its terminal node's Content as JSON null.
    val nullText = Content(parts = listOf(Part(text = "null")))
    val innerWf =
      Workflow(
        name = "inner_wf",
        edges = listOf(Edge(Start, Emitter("leaf", nullText))),
        outputSchema = Schema(type = Type.OBJECT, nullable = true),
      )
    val nodeA = Dispatcher("node_a", innerWf, useAsOutput = true, emitResult = false)
    val after = EchoChild("after", "after")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, nodeA), Edge(nodeA, after)))

    // Act
    val events = runWorkflow(workflow)

    // Assert: as when the inner workflow is a graph node, the successor gets no input.
    assertEquals("after:null", events.single { it.nodeInfo?.path == "wf@1/after@1" }.output)
  }

  @Test
  fun runNode_fromToolCallOfRootAgent_storesChildUnderTheAgentAtRunOneBeforeTheResponse() {
    // Arrange: the tool runs a two-step workflow whose second step reads the first's state.
    val writer = StateWriter("writer", key = "color")
    val reader = StateValueReader("reader", key = "color")
    val inner =
      Workflow(name = "inner_wf", edges = listOf(Edge(Start, writer), Edge(writer, reader)))
    val tool = childRunningTool { context -> context.runNode(inner) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the child runs as run 1 under the agent, between the call and its response.
    val paths = session.events.map { it.nodeInfo?.path }
    val callIndex = session.events.indexOfFirst { e -> e.functionCalls().any { it.id == "fc_1" } }
    val writerIndex = paths.indexOf("agent@1/inner_wf@1/writer@1")
    val readerIndex = paths.indexOf("agent@1/inner_wf@1/reader@1")
    val responseIndex =
      session.events.indexOfFirst { e -> e.functionResponses().any { it.id == "fc_1" } }
    assertTrue(callIndex in 0..<writerIndex)
    assertTrue(writerIndex < readerIndex)
    assertTrue(readerIndex < responseIndex)
    assertEquals(mapOf("result" to "v"), session.singleFunctionResponse())
    assertEquals("v", session.state["color"])
  }

  @Test
  fun runNode_fromToolCallsWithoutRunId_shareAPathSoAWorkflowReplaysTheEarlierCall() {
    // Arrange: as in ADK Python, a tool call's child defaults to run 1.
    var runs = 0
    val counter = node<Any?, String>("counter") { _, _ -> "run ${++runs}" }
    val inner = Workflow(name = "inner_wf", edges = listOf(Edge(Start, counter)))
    val tool = childRunningTool { context -> context.runNode(inner) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1", "fc_2"))

    // Assert: the second call's workflow replays the step the first call finished.
    assertEquals(1, runs)
    assertEquals(
      listOf<Any?>(mapOf("result" to "run 1"), mapOf("result" to "run 1")),
      session.events.flatMap { it.functionResponses() }.map { it.response },
    )
  }

  @Test
  fun runNode_fromToolCallOfAgentStep_runsChildUnderTheStepAndOutsideItsOutput() {
    // Arrange: the child's outputs must not become the agent step's output.
    val step1 = Emitter("step_1", "step_1_done")
    val inner =
      Workflow(
        name = "inner_wf",
        edges = listOf(Edge(Start, step1), Edge(step1, EchoChild("step_2", "final"))),
      )
    val tool = childRunningTool { context -> context.runNode(inner) }
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, toolCallingAgent(tool, "fc_1"))))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertTrue(session.events.none { it.errorCode != null })
    val step2 = session.events.single { it.nodeInfo?.path == "wf@1/agent@1/inner_wf@1/step_2@1" }
    assertEquals("final:step_1_done", step2.output)
    assertEquals("inner_wf", step2.author)
    val response = session.events.single { it.functionResponses().isNotEmpty() }
    assertEquals("wf@1/agent@1", response.nodeInfo?.path)
    assertEquals(mapOf("result" to "final:step_1_done"), session.singleFunctionResponse())
    val agentOutputs =
      session.events.filter { it.nodeInfo?.path == "wf@1/agent@1" && it.output != null }
    assertTrue(agentOutputs.none { it.output == "final:step_1_done" })
  }

  @Test
  fun runNode_fromToolCallsWithSameRunId_runsChildEachTimeOnOnePath() {
    // Arrange
    var runs = 0
    val counter = node<Any?, String>("counter") { _, _ -> "run ${++runs}" }
    val tool = childRunningTool { context -> context.runNode(counter, runId = "same") }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1", "fc_2"))

    // Assert: a plain node child is not replayed itself, even on a shared path.
    assertEquals(
      listOf<Any?>(mapOf("result" to "run 1"), mapOf("result" to "run 2")),
      session.events.flatMap { it.functionResponses() }.map { it.response },
    )
    assertEquals(2, session.events.count { it.nodeInfo?.path == "agent@1/counter@same" })
  }

  @Test
  fun runNode_fromToolCallWithPathUnsafeRunId_throws() {
    // Arrange
    val tool = childRunningTool { context -> context.runNode(Emitter("child", "C"), runId = "a/b") }

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> { runNodeAsApp(toolCallingAgent(tool, "fc_1")) }

    // Assert
    assertContains(error.message!!, "must not contain '/', '@', or '.'")
  }

  @Test
  fun runNode_fromToolCallSequentialChild_singleTurnSubAgentDoesNotRunUnderTheCaller() {
    // Arrange: the tool's child must not borrow the calling agent's node context.
    val helper =
      LlmAgent(
        name = "helper",
        model =
          DummyModel.createSequential("model", listOf(LlmResponse(content = modelMessage("H")))),
        mode = AgentMode.SINGLE_TURN,
      )
    val worker =
      LlmAgent(
        name = "worker",
        model =
          DummyModel.createSequential(
            "model",
            listOf(
              modelFunctionCallResponse("helper", mapOf("request" to "go"), id = "h1"),
              LlmResponse(content = modelMessage("Done.")),
            ),
          ),
        subAgents = listOf(helper),
      )
    val tool = childRunningTool { context ->
      context.runNode(SequentialAgent(name = "seq", subAgents = listOf(worker)))
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the worker's call to the helper fails instead of running it.
    assertTrue(session.events.none { it.nodeInfo?.path.orEmpty().startsWith("agent@1/helper") })
    val h1 = session.events.flatMap { it.functionResponses() }.single { it.id == "h1" }
    assertContains(h1.response.toString(), "can only run as a tool of an agent in a workflow node")
  }

  @Test
  fun runNode_fromToolCallWithAllDigitRunId_runsTheChildUnderThatId() {
    // Arrange: as in ADK Python, only a node activation's children need a non-digit ID.
    val tool = childRunningTool { context -> context.runNode(Emitter("child", "C"), runId = "7") }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertTrue(session.events.any { it.nodeInfo?.path == "agent@1/child@7" })
    assertEquals(mapOf("result" to "C"), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolCallChildFails_recordsErrorEventAndThrowsDynamicNodeFailedException() {
    // Arrange
    var thrownToTool: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(ThrowingNode("broken") { TestNodeException("downstream 500") })
      } catch (e: DynamicNodeFailedException) {
        thrownToTool = e
        throw e
      }
    }
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, toolCallingAgent(tool, "fc_1"))))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertEquals("wf@1/agent@1/broken@1", thrownToTool?.errorNodePath)
    val cause = assertIs<TestNodeException>(run.failure)
    assertContains(cause.message!!, "downstream 500")
    assertTrue(
      run.session.events.any {
        it.nodeInfo?.path == "wf@1/agent@1/broken@1" && it.errorCode != null
      }
    )
  }

  @Test
  fun runNode_fromParallelToolCalls_storesAllChildEventsBeforeMergedResponse() {
    // Arrange
    val toolA =
      DummyTool(name = "tool_a") { context, _ ->
        mapOf("a" to context.runNode(Emitter("child_a", "A")))
      }
    val toolB =
      DummyTool(name = "tool_b") { context, _ ->
        mapOf("b" to context.runNode(Emitter("child_b", "B")))
      }
    val parallelCalls =
      modelParallelFunctionCallsResponse(
        FunctionCall(name = "tool_a", args = emptyMap(), id = "fc_a"),
        FunctionCall(name = "tool_b", args = emptyMap(), id = "fc_b"),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel.createSequential(
            "model",
            listOf(parallelCalls, LlmResponse(content = modelMessage("Done."))),
          ),
        tools = listOf(toolA, toolB),
      )

    // Act
    val session = runNodeAsApp(agent)

    // Assert
    val paths = session.events.map { it.nodeInfo?.path }
    val responseIndex = session.events.indexOfFirst { it.functionResponses().isNotEmpty() }
    assertTrue(paths.indexOf("agent@1/child_a@1") in 0..<responseIndex)
    assertTrue(paths.indexOf("agent@1/child_b@1") in 0..<responseIndex)
    assertEquals(
      listOf<Any?>(mapOf("a" to "A"), mapOf("b" to "B")),
      session.events[responseIndex].functionResponses().map { it.response },
    )
  }

  @Test
  fun runNode_fromSequentialToolCallsRunningSingleTurnAgent_doesNotLeakNodeInput() {
    // Arrange: mirrors Python's test_single_turn_node_input_does_not_leak_across_sequential_tools.
    val workerRequests = mutableListOf<LlmRequest>()
    var workerTurn = 0
    val worker =
      LlmAgent(
        name = "worker",
        model =
          DummyModel("worker_model") { req ->
            workerRequests += req
            flowOf(LlmResponse(content = modelMessage("summary-${++workerTurn}")))
          },
        mode = AgentMode.SINGLE_TURN,
      )
    val runWorker =
      node<String, Any?>("run_worker", rerunOnResume = true) { ctx, label ->
        ctx.runNode(worker, nodeInput = Content.fromText(Role.USER, "INTERNAL-$label"))
      }
    val docWf = Workflow(name = "doc_wf", edges = listOf(Edge(Start, runWorker)))
    val tool =
      DummyTool(name = "the_tool") { context, args ->
        val label = args["label"] as String
        val out = context.runNode(docWf, nodeInput = label, runId = "run-$label")
        mapOf("summary" to "done:$label:$out")
      }
    val rootRequests = mutableListOf<LlmRequest>()
    var rootTurn = 0
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel("root_model") { req ->
            rootRequests += req
            when (++rootTurn) {
              1 -> flowOf(modelFunctionCallResponse("the_tool", mapOf("label" to "a"), id = "fc_a"))
              2 -> flowOf(modelFunctionCallResponse("the_tool", mapOf("label" to "b"), id = "fc_b"))
              else -> flowOf(LlmResponse(content = modelMessage("All tools completed.")))
            }
          },
        tools = listOf(tool),
      )

    // Act
    val session = runNodeAsApp(rootAgent)

    // Assert
    assertEquals(2, workerRequests.size)
    assertTrue(workerRequests[0].contents.any { "INTERNAL-a" in it.text() })
    assertTrue(workerRequests[1].contents.any { "INTERNAL-b" in it.text() })
    assertEquals(3, rootRequests.size)
    for (req in rootRequests) {
      assertTrue(req.contents.none { "INTERNAL-" in it.text() })
    }
    // As in ADK Python, the worker's reply reaches the caller's history.
    assertTrue(rootRequests[2].contents.any { "summary-1" in it.text() })
    assertEquals(
      listOf("fc_a"),
      rootRequests[1].contents.flatMap { it.parts }.mapNotNull { it.functionResponse?.id },
    )
    assertEquals(
      listOf<Any?>(mapOf("summary" to "done:a:summary-1"), mapOf("summary" to "done:b:summary-2")),
      session.events.flatMap { it.functionResponses() }.map { it.response },
    )
  }

  @Test
  fun runNode_fromToolCallOnTaskAgent_isolatesEventsUnderChildNodePath() {
    // Arrange
    val task =
      LlmAgent(
        name = "worker",
        model =
          DummyModel.createSequential(
            "task_model",
            listOf(modelFunctionCallResponse("finish_task", mapOf("result" to "ok"), id = "ft_1")),
          ),
        mode = AgentMode.TASK,
      )
    val tool = childRunningTool { context -> context.runNode(task) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    val taskEvents = session.events.filter { it.nodeInfo?.path == "agent@1/worker@1" }
    assertTrue(taskEvents.isNotEmpty())
    assertTrue(taskEvents.all { it.isolationScope == "agent@1/worker@1" })
    assertEquals(
      mapOf("result" to mapOf("result" to "ok")),
      session.events.flatMap { it.functionResponses() }.single { it.name == "run_child" }.response,
    )
  }

  @Test
  fun runNode_fromToolCallOfAgentInsideSequentialStep_runsChildUnderTheStep() {
    // Arrange: the sequential step drives its sub-agent on the classic flow inside the node.
    val tool = childRunningTool { context -> context.runNode(Emitter("child", "C")) }
    val sequential =
      SequentialAgent(name = "seq", subAgents = listOf(toolCallingAgent(tool, "fc_1")))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sequential)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    val paths = session.events.map { it.nodeInfo?.path }
    val responseIndex = session.events.indexOfFirst { it.functionResponses().isNotEmpty() }
    assertTrue(paths.indexOf("wf@1/seq@1/child@1") in 0..<responseIndex)
    assertEquals(mapOf("result" to "C"), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolCallOfAgentStepBeforeAPause_isNotRunAgainOnResume() {
    // Arrange: the agent step's tool runs a child, then a later step pauses for input.
    var childRuns = 0
    val child = node<Any?, String>("child") { _, _ -> "child ${++childRuns}" }
    val tool = childRunningTool { context -> context.runNode(child) }
    val agent = toolCallingAgent(tool, "fc_1")
    val ask =
      node<Any?, Any?>("ask", rerunOnResume = true) { ctx, _ ->
        ctx.resumeInputs["ask_1"] ?: requestInput(interruptId = "ask_1")
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, agent), Edge(agent, ask)))
    val runner =
      InMemoryRunner(
        App(
          appName = "wf_app",
          rootNode = workflow,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    fun turn(message: Content): List<Event> = runBlocking {
      runner.runAsync(userId = "u", sessionId = "s", newMessage = message).toList()
    }
    val unused = turn(userMessage("go"))

    // Act
    val events =
      turn(userFunctionResponse(RequestInput.FUNCTION_CALL_NAME, "ask_1", mapOf("v" to 1L)))

    // Assert: the scan of `wf@1` replays the agent step, so neither it nor its child runs again.
    assertEquals(1, childRuns)
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/agent@1/child@1" })
    assertEquals(mapOf("v" to 1L), events.single { it.nodeInfo?.path == "wf@1/ask@1" }.output)
  }

  @Test
  fun runNode_fromToolCallChildPausesAndOnToolErrorRecovers_storesNoRequestAndAgentGoesOn() {
    // Arrange: a resumable agent whose error callback answers the failed call.
    val tool = childRunningTool { context -> context.runNode(InterruptingChild("asks", "ask_1")) }
    var modelCalls = 0
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { _ ->
            if (++modelCalls == 1) {
              flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
            } else {
              flowOf(LlmResponse(content = modelMessage("Recovered.")))
            }
          },
        tools = listOf(tool),
        onToolErrorCallbacks =
          listOf(OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Break(mapOf("error" to "x")) }),
      )
    val runner =
      InMemoryRunner(
        App(
          appName = "agent_app",
          rootNode = agent,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )

    // Act
    val events = runBlocking { runner.runAsync("u", "s", newMessage = userMessage("go")).toList() }

    // Assert: the pause is rejected before its request is stored, so the agent goes on.
    assertTrue(events.none { it.longRunningToolIds.isNotEmpty() })
    assertEquals(2, modelCalls)
    assertTrue(events.any { it.content?.text() == "Recovered." })
  }

  @Test
  fun runNode_fromToolCallChildEndsInvocation_callerStillAnswers() {
    // Arrange: as in ADK Python, the child runs on a copy of the caller's invocation context.
    val ender =
      node<Any?, String>("ender") { ctx, _ ->
        ctx.endInvocation()
        "ended"
      }
    val tool = childRunningTool { context -> context.runNode(ender) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(mapOf("result" to "ended"), session.singleFunctionResponse())
    assertTrue(session.events.any { it.content?.text() == "Done." })
  }

  @Test
  fun runNode_fromToolCallAfterTheToolEndsTheInvocation_skipsTheChildAgent() {
    // Arrange: as in ADK Python and in a node activation, the child keeps the caller's end flag.
    var childModelCalls = 0
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("model") {
            childModelCalls++
            flowOf(LlmResponse(content = modelMessage("Child.")))
          },
      )
    val tool = childRunningTool { context ->
      context.endInvocation()
      context.runNode(child)
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(0, childModelCalls)
    assertTrue(session.events.none { it.content?.text() == "Child." })
  }

  @Test
  fun runNode_fromToolCallChildSkipsSummarization_endsTheCallersTurnWithTheResponse() {
    // Arrange
    val skipper =
      object : Node {
        override val name = "skipper"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          context.eventActions.skipSummarization = true
          emit("final")
        }
      }
    val tool = childRunningTool { context -> context.runNode(skipper) }
    var modelCalls = 0
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { _ ->
            modelCalls++
            flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
          },
        tools = listOf(tool),
      )

    // Act
    val session = runNodeAsApp(agent)

    // Assert
    assertEquals(1, modelCalls)
    val response = session.events.single { it.functionResponses().isNotEmpty() }
    assertTrue(response.actions.skipSummarization)
  }

  @Test
  fun runNode_fromToolCallWorkflowStepSkipsSummarization_endsTheCallersTurnWithTheResponse() {
    // Arrange
    val inner =
      Workflow(name = "inner", edges = listOf(Edge(Start, SkipSummarizingChild("step", "final"))))
    val tool = childRunningTool { context -> context.runNode(inner) }
    var modelCalls = 0
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { _ ->
            if (++modelCalls == 1) {
              flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
            } else {
              flowOf(LlmResponse(content = modelMessage("Summary.")))
            }
          },
        tools = listOf(tool),
      )

    // Act
    val session = runNodeAsApp(agent)

    // Assert
    assertEquals(1, modelCalls)
    val response = session.events.single { it.functionResponses().isNotEmpty() }
    assertEquals(mapOf("result" to "final"), response.functionResponses().single().response)
    assertTrue(response.actions.skipSummarization)
  }

  @Test
  fun runNode_fromToolCallWorkflowStepSkipsSummarizationThenAnotherFails_letsTheModelAnswer() {
    // Arrange: the tool recovers from the workflow's failure, so the model still sees the response.
    val skips = SkipSummarizingChild("skips", "S")
    val fails = ThrowingNode("fails") { TestNodeException("broken") }
    val inner = Workflow(name = "inner", edges = listOf(Edge(Start, skips), Edge(skips, fails)))
    val tool = childRunningTool { context ->
      try {
        context.runNode(inner)
      } catch (e: DynamicNodeFailedException) {
        "recovered"
      }
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    val response = session.events.single { it.functionResponses().isNotEmpty() }
    assertFalse(response.actions.skipSummarization)
    assertTrue(session.events.any { it.content?.text() == "Done." })
  }

  @Test
  fun runNode_fromToolCallChildFailsAndOnToolErrorRecovers_agentAnswersWithTheRecovery() {
    // Arrange
    var seen: Throwable? = null
    val tool = childRunningTool { context ->
      context.runNode(ThrowingNode("broken") { TestNodeException("downstream 500") })
    }
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel.createSequential(
            "model",
            listOf(
              modelFunctionCallResponse("run_child", id = "fc_1"),
              LlmResponse(content = modelMessage("Done.")),
            ),
          ),
        tools = listOf(tool),
        onToolErrorCallbacks =
          listOf(
            OnToolErrorCallback { _, _, _, error ->
              seen = error
              CallbackChoice.Break(mapOf("error" to "recovered"))
            }
          ),
      )

    // Act
    val session = runNodeAsApp(agent)

    // Assert
    assertIs<TestNodeException>(assertIs<DynamicNodeFailedException>(seen).error)
    assertEquals(mapOf("error" to "recovered"), session.singleFunctionResponse())
    assertTrue(session.events.any { it.content?.text() == "Done." })
  }

  @Test
  fun runNode_fromToolCallOfClassicRootWithInvalidInput_failsAskingForTheNodePath() {
    // Arrange: the node-path check runs before the child's input is validated.
    val typed = node<Int, Int>("typed") { _, n -> n + 1 }
    val tool = childRunningTool { context -> context.runNode(typed, "not_an_int") }
    val runner =
      InMemoryRunner(App(appName = "agent_app", rootAgent = toolCallingAgent(tool, "fc_1")))

    // Act
    val error =
      assertFailsWith<IllegalStateException> {
        runBlocking { runner.runAsync("u", "s", newMessage = userMessage("go")).toList() }
      }

    // Assert
    assertContains(error.message!!, "App(rootNode = agent)")
  }

  @Test
  fun runNode_fromToolCallOfLiveRun_failsNamingTheLiveRun() {
    // Arrange: a live run answers a failed tool call with an error, so the tool records the
    // failure.
    var error: IllegalStateException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(Emitter("child", "C"))
      } catch (e: IllegalStateException) {
        error = e
        throw e
      }
    }
    val model =
      DummyLiveModel(
        steps =
          listOf(
            DummyLiveStep.Respond(modelFunctionCallResponse("run_child", id = "fc_1")),
            awaitToolResponse(),
            DummyLiveStep.EndStream,
          )
      )
    val runner =
      InMemoryRunner(
        App(
          appName = "agent_app",
          rootNode = LlmAgent(name = "agent", model = model, tools = listOf(tool)),
        )
      )

    // Act
    val unused = runBlocking { runner.runLive("u", "s", LiveRequestQueue()).toList() }

    // Assert
    assertContains(error?.message.orEmpty(), "live run")
  }

  @Test
  fun runNode_fromToolCallChildWithRetryPauses_isNotRetried() {
    // Arrange: as in ADK Python, a pause is never retried.
    var runs = 0
    val asks =
      object : Node {
        override val name = "asks"
        override val config =
          NodeConfig(RetryConfig(maxAttempts = 3, initialDelay = Duration.ZERO, jitter = 0.0))

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          runs++
          emit(Event(author = "", longRunningToolIds = setOf("ask_1")))
        }
      }
    val inner = Workflow(name = "inner_wf", edges = listOf(Edge(Start, asks)))
    var thrown: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(inner)
      } catch (e: DynamicNodeFailedException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the error names the step that paused, not the tool's child.
    assertEquals(1, runs)
    assertContains(thrown?.error?.message.orEmpty(), "'agent@1/inner_wf@1/asks@1' paused")
  }

  @Test
  fun runNode_fromToolCallInRetriedWorkflowChildEndsWithoutOutputUnderRaiseOnWait_isNotRetried() {
    // Arrange: the abort is a pause outside a node activation, so the workflow's retry skips it.
    var runs = 0
    val tool = childRunningTool { context ->
      runs++
      context.runNode(WaitingChild("waits"), raiseOnWait = true)
    }
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, toolCallingAgent(tool, "fc_1", "fc_2", "fc_3"))),
        config =
          NodeConfig(RetryConfig(maxAttempts = 3, initialDelay = Duration.ZERO, jitter = 0.0)),
      )

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertEquals(1, runs)
    assertContains(run.failure?.message.orEmpty(), "cannot pause yet")
  }

  @Test
  fun runNode_fromToolCallChildPausesAfterAStateChange_storesTheChange() {
    // Arrange
    val asks =
      object : Node {
        override val name = "asks"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          context.updateState("answered", "no")
          emit(Event(author = "", longRunningToolIds = setOf("ask_1")))
        }
      }
    val tool = childRunningTool { context ->
      try {
        context.runNode(asks)
      } catch (e: DynamicNodeFailedException) {
        "caught"
      }
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the rejected pause's state change rides the child's error event.
    assertEquals("no", session.state["answered"])
    val error = session.events.single { it.nodeInfo?.path == "agent@1/asks@1" }
    assertEquals("no", error.actions.stateDelta["answered"])
    assertTrue(error.errorCode != null)
  }

  @Test
  fun runNode_fromToolCallInRetriedWorkflow_rerunsAnInnerStepCancelledMidRun() {
    // Arrange: `flaky` fails while `slow` runs, which cancels `slow` and retries the outer
    // workflow, whose agent calls the tool again.
    var slowRuns = 0
    val inner = workflowWithCancellableSibling(onSlowRun = { ++slowRuns })
    val tool = childRunningTool { context -> context.runNode(inner) }
    val workflow =
      Workflow(
        name = "outer",
        edges = listOf(Edge(Start, toolCallingAgent(tool, "fc_1", "fc_2"))),
        config = NodeConfig(RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO)),
      )

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the retry runs the cancelled step again instead of replaying its progress.
    assertEquals(2, slowRuns)
    assertEquals(mapOf("result" to "slow_done+flaky_done"), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolCallLlmAgentChildCallsLongRunningTool_failsAndStoresNoRequest() {
    // Arrange: the child pauses the way an agent usually does, by calling a long-running tool.
    val approval = DummyTool(name = "wait_for_approval", isLongRunning = true) { _, _ -> Unit }
    val child = toolCallingAgent(approval, "wait_1", name = "child")
    var thrown: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(child)
      } catch (e: DynamicNodeFailedException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertContains(thrown?.error?.message.orEmpty(), "'agent@1/child@1' paused")
    assertTrue(session.events.none { it.longRunningToolIds.isNotEmpty() })
  }

  @Test
  fun runNode_fromToolCallChildPauses_failsTheRun() {
    // Arrange
    val tool = childRunningTool { context -> context.runNode(InterruptingChild("asks", "ask")) }

    // Act
    val error =
      assertFailsWith<IllegalStateException> { runNodeAsApp(toolCallingAgent(tool, "fc_1")) }

    // Assert: an uncaught pause fails the run.
    assertContains(error.message!!, "cannot pause yet")
  }

  @Test
  fun runNode_fromToolCallChildWhoseTaskAsksTheUser_failsTheRun() {
    // Arrange: the child delegates to a task agent that asks a question instead of finishing.
    val asker =
      LlmAgent(
        name = "asker",
        description = "Asks the user.",
        model =
          DummyModel.createSequential(
            "task_model",
            listOf(LlmResponse(content = modelMessage("Which one?"))),
          ),
        mode = AgentMode.TASK,
      )
    val lead =
      LlmAgent(
        name = "lead",
        model =
          DummyModel.createSequential(
            "lead_model",
            listOf(
              modelFunctionCallResponse("asker", mapOf("request" to "go"), id = "d1"),
              LlmResponse(content = modelMessage("Done.")),
            ),
          ),
        subAgents = listOf(asker),
        mode = AgentMode.CHAT,
      )
    val tool = childRunningTool { context -> context.runNode(lead) }

    // Act
    val error =
      assertFailsWith<IllegalStateException> { runNodeAsApp(toolCallingAgent(tool, "fc_1")) }

    // Assert: the waiting task fails the call rather than giving the tool a null result.
    assertContains(error.message!!, "cannot pause yet")
  }

  @Test
  fun runNode_fromToolCallTaskChildAsksTheUser_failsWithIllegalStateException() {
    // Arrange: the task agent asks a question instead of calling finish_task.
    val task =
      LlmAgent(
        name = "worker",
        model =
          DummyModel.createSequential(
            "task_model",
            listOf(LlmResponse(content = modelMessage("Which one?"))),
          ),
        mode = AgentMode.TASK,
      )
    var thrown: IllegalStateException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(task)
      } catch (e: IllegalStateException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertContains(thrown?.message.orEmpty(), "cannot pause yet")
  }

  @Test
  fun runNode_fromToolCallChildRequestsInput_failsWithDynamicNodeFailedException() {
    // Arrange
    var thrown: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(InterruptingChild("asks", "ask_1"))
      } catch (e: DynamicNodeFailedException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertIs<IllegalStateException>(thrown?.error)
    assertEquals("agent@1/asks@1", thrown?.errorNodePath)
  }

  @Test
  fun runNode_fromToolCallChildSkipsSummarizationThenFails_letsTheModelAnswer() {
    // Arrange: the tool recovers from the child's failure, so the model still sees the response.
    val skipperThatFails =
      object : Node {
        override val name = "skipper"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          context.eventActions.skipSummarization = true
          throw TestNodeException("broken")
        }
      }
    val tool = childRunningTool { context ->
      try {
        context.runNode(skipperThatFails)
      } catch (e: DynamicNodeFailedException) {
        "recovered"
      }
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    val response = session.events.single { it.functionResponses().isNotEmpty() }
    assertFalse(response.actions.skipSummarization)
    assertTrue(session.events.any { it.content?.text() == "Done." })
  }

  @Test
  fun runNode_fromToolCallAfterTheToolEndsTheInvocation_skipsATaskChildWithoutFailing() {
    // Arrange: a task child skipped because the invocation ended is not waiting on the user.
    var taskModelCalls = 0
    val task =
      LlmAgent(
        name = "worker",
        model =
          DummyModel("task_model") {
            taskModelCalls++
            flowOf(LlmResponse(content = modelMessage("Which one?")))
          },
        mode = AgentMode.TASK,
      )
    val tool = childRunningTool { context ->
      context.endInvocation()
      context.runNode(task)
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(0, taskModelCalls)
    assertEquals(mapOf("result" to null), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolCallWorkflowStepHandsOffOutOfTheWorkflow_runsEachHopUnderTheTool() {
    // Arrange: a step two workflows deep hands off to the calling agent, which hands back once.
    var stepModelCalls = 0
    val step =
      LlmAgent(
        name = "step",
        model =
          DummyModel("step_model") {
            stepModelCalls++
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "root")))
          },
        mode = AgentMode.CHAT,
      )
    val inner = Workflow(name = "inner_wf", edges = listOf(Edge(Start, step)))
    val outer = Workflow(name = "outer_wf", edges = listOf(Edge(Start, inner)))
    val tool = childRunningTool { context -> context.runNode(outer) }
    var rootModelCalls = 0
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel("root_model") {
            when (++rootModelCalls) {
              1 -> flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
              2 ->
                flowOf(
                  modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "step"))
                )
              3 -> flowOf(LlmResponse(content = modelMessage("Handed back.")))
              else -> flowOf(LlmResponse(content = modelMessage("Done.")))
            }
          },
        tools = listOf(tool),
        subAgents = listOf(step),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert: as in ADK Python, every hop stays inside the tool call, and a revisit runs afresh.
    assertEquals(2, stepModelCalls)
    assertEquals(4, rootModelCalls)
    assertEquals(
      listOf("root@1/outer_wf@1/inner_wf@1/step@1", "root@1/root@hop-1/step@1"),
      session.events
        .filter { it.author == "step" && it.functionCalls().isNotEmpty() }
        .map { it.nodeInfo?.path },
    )
    val handedBack = session.events.single { it.content?.text() == "Handed back." }
    assertEquals("root@1/root@hop-2", handedBack.nodeInfo?.path)
    val response =
      session.events.single { event -> event.functionResponses().any { it.name == "run_child" } }
    assertTrue(session.events.indexOf(handedBack) < session.events.indexOf(response))
    assertEquals(mapOf("result" to null), response.functionResponses().single().response)
    assertEquals("Done.", session.events.last().content?.text())
  }

  @Test
  fun runNode_fromToolCallHandoffBackToTheChild_runsItAgainWithoutReplayingItsStep() {
    // Arrange: the child runs a step on each visit, which a revisit on its first path would replay.
    var stepRuns = 0
    val step = node<Any?, String>("step") { _, _ -> "step ${++stepRuns}" }
    val child = StepThenHandOffAgent("child", step, next = "peer")
    val peer =
      LlmAgent(
        name = "peer",
        model =
          DummyModel("peer_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "child")))
          },
        mode = AgentMode.CHAT,
      )
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(child, peer),
      )
    val tool = childRunningTool { context -> context.runNode(child) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(2, stepRuns)
    assertEquals(
      listOf("agent@1/child@1/step@1", "agent@1/child@hop-1/step@1"),
      session.events.filter { it.output is String && it.author == "step" }.map { it.nodeInfo?.path },
    )
    assertEquals(mapOf("result" to "child: step 2"), session.singleFunctionResponse("run_child"))
  }

  @Test
  fun runNode_fromToolCallHandoffToATaskParentThatAsksTheUser_failsTheCall() {
    // Arrange: the child hands back to its task parent, which asks a question instead of finishing.
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("child_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "task")))
          },
        mode = AgentMode.CHAT,
      )
    val unusedTask =
      LlmAgent(
        name = "task",
        model =
          DummyModel.createSequential(
            "task_model",
            listOf(LlmResponse(content = modelMessage("Which one?"))),
          ),
        mode = AgentMode.TASK,
        subAgents = listOf(child),
      )
    var thrown: IllegalStateException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(child)
      } catch (e: IllegalStateException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: as for a task agent the tool runs itself, the call fails rather than returning null.
    assertContains(thrown?.message.orEmpty(), "'task' paused for input or ended without an output")
  }

  @Test
  fun runNode_fromToolCallWithDottedChildName_throws() {
    // Arrange
    var thrown: Exception? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(Emitter("bad.name", "x"))
      } catch (e: IllegalArgumentException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertContains(thrown?.message.orEmpty(), "bad.name")
  }

  @Test
  fun runNode_fromToolCallWithOverrideBranch_runsChildOnThatBranch() {
    // Arrange
    val where = node<Any?, String?>("where") { context, _ -> context.invocationContext.branch }
    val tool = childRunningTool { context ->
      context.runNode(where, overrideBranch = "tool_branch")
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(mapOf("result" to "tool_branch"), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolOfAgentToolInsideAgentStep_childEventsStayInTheInnerRun() {
    // Arrange: the inner agent runs in its own invocation, so its tool must not use the outer sink.
    val innerTool = childRunningTool { context -> context.runNode(Emitter("child", "C")) }
    val inner = toolCallingAgent(innerTool, "inner_fc", name = "inner", mode = AgentMode.CHAT)
    val outer =
      LlmAgent(
        name = "outer",
        model =
          DummyModel.createSequential(
            "model",
            listOf(
              modelFunctionCallResponse("inner", mapOf("request" to "go"), id = "fc_1"),
              LlmResponse(content = modelMessage("Done.")),
            ),
          ),
        tools = listOf(AgentTool(inner)),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, outer)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertTrue(session.events.none { it.nodeInfo?.path.orEmpty().endsWith("child@1") })
    assertEquals(mapOf("result" to "Done."), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolCallChildHandsOffToAPeer_runsThePeerUnderTheToolAndReturnsItsOutput() {
    // Arrange: the tool's child and its peer are both sub-agents of the calling agent.
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("child_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer")))
          },
        mode = AgentMode.CHAT,
      )
    val peer = FixedOutputAgent("peer", "peer output")
    val tool = childRunningTool { context -> context.runNode(child) }
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel.createSequential(
            "root_model",
            listOf(
              modelFunctionCallResponse("run_child", id = "fc_1"),
              LlmResponse(content = modelMessage("Done.")),
            ),
          ),
        tools = listOf(tool),
        subAgents = listOf(child, peer),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert: as in ADK Python, the peer runs under the tool, and its output answers the call.
    val peerOutput = session.events.single { it.output == "peer output" }
    assertEquals("root@1/peer@hop-1", peerOutput.nodeInfo?.path)
    assertEquals(mapOf("result" to "peer output"), session.singleFunctionResponse("run_child"))
    assertEquals("Done.", session.events.last().content?.text())
  }

  @Test
  fun runNode_fromToolCallSingleTurnChildHandsOffToSubAgent_forwardsOptionsAndReturnsReply() {
    // Arrange: the sub-agent runs on its own sub-branch and still reads the router's input.
    val helperRequests = mutableListOf<LlmRequest>()
    val helper =
      LlmAgent(
        name = "helper",
        model =
          DummyModel("helper_model") { req ->
            helperRequests += req
            flowOf(LlmResponse(content = modelMessage("Helper reply.")))
          },
        mode = AgentMode.CHAT,
      )
    val triage =
      LlmAgent(
        name = "triage",
        model =
          DummyModel.createSequential(
            "triage_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "helper"))),
          ),
        mode = AgentMode.SINGLE_TURN,
        subAgents = listOf(helper),
      )
    val tool = childRunningTool { context ->
      context.runNode(
        triage,
        nodeInput = "NEED-HELP",
        useSubBranch = true,
        overrideBranch = "tool_branch",
        overrideIsolationScope = "tool_scope",
      )
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertTrue(helperRequests.single().contents.any { "NEED-HELP" in it.text() })
    val reply = session.events.single { it.content?.text() == "Helper reply." }
    assertEquals("agent@1/triage@1/helper@1", reply.nodeInfo?.path)
    assertEquals("tool_branch.helper@1", reply.branch)
    assertEquals("tool_scope", reply.isolationScope)
    assertEquals(mapOf("result" to "Helper reply."), session.singleFunctionResponse("run_child"))
  }

  @Test
  fun runNode_fromToolCallSingleTurnChildHandsOffToPeerOnSubBranch_passesInputAndReturnsReply() {
    // Arrange: a peer runs on a sibling sub-branch, reads the router's input, and replies for it.
    val peerRequests = mutableListOf<LlmRequest>()
    val peer =
      LlmAgent(
        name = "peer",
        model =
          DummyModel("peer_model") { req ->
            peerRequests += req
            flowOf(LlmResponse(content = modelMessage("Peer reply.")))
          },
        mode = AgentMode.CHAT,
      )
    val triage =
      LlmAgent(
        name = "triage",
        model =
          DummyModel.createSequential(
            "triage_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(triage, peer),
      )
    val tool = childRunningTool { context ->
      context.runNode(triage, nodeInput = "NEED-HELP", useSubBranch = true)
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertTrue(peerRequests.single().contents.any { "NEED-HELP" in it.text() })
    val reply = session.events.single { it.content?.text() == "Peer reply." }
    assertEquals("agent@1/peer@hop-1", reply.nodeInfo?.path)
    assertEquals("peer@hop-1", reply.branch)
    assertEquals(mapOf("result" to "Peer reply."), session.singleFunctionResponse("run_child"))
  }

  @Test
  fun runNode_fromToolCallChildHandsOffToUnknownAgent_throwsIllegalArgumentException() {
    // Arrange: the child needs a transfer target so transfer_to_agent is registered as a tool.
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "child_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "missing"))),
          ),
        subAgents = listOf(FixedOutputAgent("other", "x")),
        mode = AgentMode.CHAT,
      )
    var thrown: IllegalArgumentException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(child)
      } catch (e: IllegalArgumentException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertContains(thrown?.message.orEmpty(), "not in the agent tree")
  }

  @Test
  fun runNode_fromToolCallHandoffTargetPauses_failsWithoutStoringRequest() {
    // Arrange
    val approval = DummyTool(name = "wait_for_approval", isLongRunning = true) { _, _ -> Unit }
    val helper = toolCallingAgent(approval, "wait_1", name = "helper", mode = AgentMode.CHAT)
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("child_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "helper")))
          },
        subAgents = listOf(helper),
        mode = AgentMode.CHAT,
      )
    var thrown: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(child)
      } catch (e: DynamicNodeFailedException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals("agent@1/child@1/helper@1", thrown?.errorNodePath)
    assertIs<IllegalStateException>(thrown?.error)
    assertContains(thrown?.error?.message.orEmpty(), "cannot pause yet")
    assertTrue(session.events.none { it.longRunningToolIds.isNotEmpty() })
  }

  @Test
  fun runNode_fromToolCallHandoffTargetFails_throwsDynamicNodeFailedExceptionForTheTarget() {
    // Arrange
    val broken =
      LlmAgent(
        name = "broken",
        model = DummyModel("broken_model") { throw TestNodeException("target down") },
        mode = AgentMode.CHAT,
      )
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("child_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "broken")))
          },
        subAgents = listOf(broken),
        mode = AgentMode.CHAT,
      )
    var thrown: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(child)
      } catch (e: DynamicNodeFailedException) {
        thrown = e
        "caught"
      }
    }

    // Act
    val unused = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the call fails with the error of the agent that ended the handoffs.
    assertEquals("agent@1/child@1/broken@1", thrown?.errorNodePath)
    assertContains(thrown?.error?.message.orEmpty(), "target down")
  }

  @Test
  fun runNode_fromToolCallsWithDistinctRunIds_handoffTargetsRunFreshChildrenEachTime() {
    // Arrange: two calls in one tool hand off to the same peer, which runs a child step each time.
    var stepRuns = 0
    val step = node<Any?, String>("step") { _, _ -> "step ${++stepRuns}" }
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("child_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer")))
          },
        mode = AgentMode.CHAT,
      )
    val peer = stepRunningPeer(step)
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(child, peer),
      )
    val tool = childRunningTool { context ->
      listOf(context.runNode(child, runId = "a"), context.runNode(child, runId = "b"))
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: each handoff gets a fresh run ID under the caller, so the second visit runs afresh.
    assertEquals(2, stepRuns)
    assertEquals(
      listOf("agent@1/peer@hop-1/step@1", "agent@1/peer@hop-2/step@1"),
      session.events.filter { it.output is String && it.author == "step" }.map { it.nodeInfo?.path },
    )
    assertEquals(
      mapOf("result" to listOf("peer: step 1", "peer: step 2")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromToolCallWorkflowStepEscapesThenHandsOffToSubAgent_keepsCallOptionsAndRunsFresh() {
    // Arrange: two tool calls run a workflow whose step escapes to root, which hands off to helper.
    var helperRuns = 0
    val helper =
      object : BaseAgent(name = "helper") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit("helper ${++helperRuns}")
        }
      }
    val step =
      LlmAgent(
        name = "step",
        model =
          DummyModel("step_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "root")))
          },
        mode = AgentMode.CHAT,
      )
    val inner = Workflow(name = "inner_wf", edges = listOf(Edge(Start, step)))
    val tool = childRunningTool { context ->
      listOf(
        context.runNode(
          inner,
          runId = "a",
          useSubBranch = true,
          overrideBranch = "tool_branch",
          overrideIsolationScope = "tool_scope",
        ),
        context.runNode(
          inner,
          runId = "b",
          useSubBranch = true,
          overrideBranch = "tool_branch",
          overrideIsolationScope = "tool_scope",
        ),
      )
    }
    var rootModelCalls = 0
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel("root_model") {
            when (++rootModelCalls) {
              1 -> flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
              2,
              3 ->
                flowOf(
                  modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "helper"))
                )
              else -> flowOf(LlmResponse(content = modelMessage("Done.")))
            }
          },
        tools = listOf(tool),
        subAgents = listOf(step, helper),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert: escaped child hops run fresh with the tool call's branch and scope options.
    assertEquals(2, helperRuns)
    val helperEvents = session.events.filter { it.output in listOf("helper 1", "helper 2") }
    assertEquals(
      listOf("root@1/root@hop-1/helper@1", "root@1/root@hop-2/helper@1"),
      helperEvents.map { it.nodeInfo?.path },
    )
    assertTrue(helperEvents.all { it.branch == "tool_branch.helper@1" })
    assertTrue(helperEvents.all { it.isolationScope == "tool_scope" })
    assertEquals(
      mapOf("result" to listOf("helper 1", "helper 2")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromToolCallWorkflowSingleTurnStepHandsOffOutOfWorkflow_returnsTargetsReply() {
    // Arrange: a single-turn workflow step hands off outside the workflow to the calling agent.
    val step =
      LlmAgent(
        name = "step",
        model =
          DummyModel.createSequential(
            "step_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "root"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val inner = Workflow(name = "inner_wf", edges = listOf(Edge(Start, step)))
    val tool = childRunningTool { context -> context.runNode(inner, nodeInput = "NEED-HELP") }
    var rootModelCalls = 0
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel("root_model") {
            when (++rootModelCalls) {
              1 -> flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
              2 -> flowOf(LlmResponse(content = modelMessage("Root reply.")))
              else -> flowOf(LlmResponse(content = modelMessage("Done.")))
            }
          },
        tools = listOf(tool),
        subAgents = listOf(step),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert: the target's reply answers for the single-turn step and becomes the tool's result.
    val reply = session.events.single { it.content?.text() == "Root reply." }
    assertEquals("root@1/root@hop-1", reply.nodeInfo?.path)
    assertEquals(mapOf("result" to "Root reply."), session.singleFunctionResponse("run_child"))
  }

  @Test
  fun runNode_fromActivationSingleTurnChildHandsOffToPeerOnSubBranch_passesInput() {
    // Arrange: a workflow node runs a single-turn agent on a sub-branch that hands off to a peer.
    val peerRequests = mutableListOf<LlmRequest>()
    val peer =
      LlmAgent(
        name = "peer",
        model =
          DummyModel("peer_model") { req ->
            peerRequests += req
            flowOf(LlmResponse(content = modelMessage("Peer reply.")))
          },
        mode = AgentMode.CHAT,
      )
    val triage =
      LlmAgent(
        name = "triage",
        model =
          DummyModel.createSequential(
            "triage_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(triage, peer),
      )
    val caller = Dispatcher("caller", child = triage, childInput = "NEED-HELP", useSubBranch = true)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the peer runs on its sibling sub-branch and still reads the router's input.
    assertTrue(peerRequests.single().contents.any { "NEED-HELP" in it.text() })
    val reply = session.events.single { it.content?.text() == "Peer reply." }
    assertEquals("wf@1/caller@1/peer@1", reply.nodeInfo?.path)
    assertEquals("peer@1", reply.branch)
    assertEquals(
      "Peer reply.",
      session.events.single { it.nodeInfo?.path == "wf@1/caller@1" }.output,
    )
  }

  @Test
  fun runNode_fromToolCallsAcrossResumedInvocation_handoffTargetsRunFreshAndDoNotWedge() {
    // Arrange: turn 1 hands off (step_a + step_b) then pauses; turn 2 resumes and runs step_b.
    var stepARuns = 0
    var stepBRuns = 0
    val stepA = node<Any?, String>("step_a") { _, _ -> "a${++stepARuns}" }
    val stepB = node<Any?, String>("step_b") { _, _ -> "b${++stepBRuns}" }
    val child =
      object : BaseAgent(name = "child") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit(Event(author = "", actions = EventActions(transferToAgent = "peer")))
        }
      }
    var peerVisits = 0
    val peer =
      object : BaseAgent(name = "peer") {
        override val rerunOnResume = true

        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          val out =
            if (++peerVisits == 1) "${context.runNode(stepA)}+${context.runNode(stepB)}"
            else "${context.runNode(stepB)}"
          emit("peer: $out")
        }
      }
    val runChild =
      DummyTool(name = "run_child") { context, args ->
        mapOf("result" to context.runNode(child, runId = args["id"] as String))
      }
    val approve = DummyTool(name = "approve", isLongRunning = true) { _, _ -> Unit }
    var rootTurn = 0
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel("root_model") {
            when (++rootTurn) {
              1 -> flowOf(modelFunctionCallResponse("run_child", mapOf("id" to "a"), id = "fc_1"))
              2 -> flowOf(modelFunctionCallResponse("approve", id = "lro_1"))
              3 -> flowOf(modelFunctionCallResponse("run_child", mapOf("id" to "b"), id = "fc_2"))
              else -> flowOf(LlmResponse(content = modelMessage("Done.")))
            }
          },
        tools = listOf(runChild, approve),
        subAgents = listOf(child, peer),
      )
    val runner =
      InMemoryRunner(
        App(
          appName = "wf_app",
          rootNode = root,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )

    // Act
    val session = runBlocking {
      val turn1 =
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("go")).toList()
      val invocationId = turn1.first().invocationId
      withTimeout(5.seconds) {
        runner
          .runAsync(
            userId = "u",
            sessionId = "s",
            invocationId = invocationId,
            newMessage = userFunctionResponse("approve", "lro_1", mapOf("ok" to true)),
          )
          .toList()
      }
      checkNotNull(runner.sessionService.getSession(SessionKey("wf_app", "u", "s")))
    }

    // Assert: turn 2 allocates peer@hop-2 from recorded history instead of replaying or wedging.
    assertEquals(1, stepARuns)
    assertEquals(2, stepBRuns)
    assertEquals(
      listOf("root@1/peer@hop-1/step_b@1", "root@1/peer@hop-2/step_b@1"),
      session.events.filter { it.author == "step_b" && it.output != null }.map { it.nodeInfo?.path },
    )
    assertEquals(
      listOf<Any?>(mapOf("result" to "peer: a1+b1"), mapOf("result" to "peer: b2")),
      session.events
        .flatMap { it.functionResponses() }
        .filter { it.name == "run_child" }
        .map { it.response },
    )
  }

  @Test
  fun runNode_fromToolCallsRepeatingSingleTurnDefaultRunId_handoffTargetReadsSecondInput() {
    // Arrange: call 1 replies directly on default runId "1"; call 2 transfers to a NONE target.
    val peerRequests = mutableListOf<LlmRequest>()
    val peer =
      LlmAgent(
        name = "peer",
        model =
          DummyModel("peer_model") { req ->
            peerRequests += req
            flowOf(LlmResponse(content = modelMessage("Peer reply.")))
          },
        mode = AgentMode.CHAT,
        includeContents = LlmAgent.IncludeContents.NONE,
      )
    val triage =
      LlmAgent(
        name = "triage",
        model =
          DummyModel.createSequential(
            "triage_model",
            listOf(
              LlmResponse(content = modelMessage("First direct reply.")),
              modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer")),
            ),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(triage, peer),
      )
    val tool = childRunningTool { context ->
      listOf(
        context.runNode(triage, nodeInput = "FIRST-INPUT"),
        context.runNode(triage, nodeInput = "SECOND-INPUT"),
      )
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the second call's input is restored before call 2's events, not call 1's.
    val peerTexts = peerRequests.single().contents.map { it.text() }
    assertTrue(peerTexts.any { "SECOND-INPUT" in it })
    assertTrue(peerTexts.none { "FIRST-INPUT" in it })
    assertEquals(
      mapOf("result" to listOf("First direct reply.", "Peer reply.")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromRetriedToolNodeChildEndsWithoutOutputUnderRaiseOnWait_endsTheNodeWithoutOutput() {
    // Arrange: the abort ends the tool node's run like a pause, so its retry skips it.
    var runs = 0
    val tool = childRunningTool { context ->
      runs++
      context.runNode(WaitingChild("waits"), raiseOnWait = true)
    }
    val retry = RetryConfig(maxAttempts = 3, initialDelay = Duration.ZERO, jitter = 0.0)
    val workflow = toolNodeWorkflow(tool.asNode(config = NodeConfig(retry)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertEquals(1, runs)
    assertNull(run.failure)
    assertTrue(
      run.session.events.none { it.nodeInfo?.path == "wf@1/run_child@1" && it.output != null }
    )
  }

  @Test
  fun runNode_fromToolNodeInRetriedWorkflow_rerunsAnInnerStepCancelledMidRun() {
    // Arrange: `flaky` fails while `slow` runs, which cancels `slow` and retries the outer
    // workflow.
    var slowRuns = 0
    val inner = workflowWithCancellableSibling(onSlowRun = { ++slowRuns })
    val tool = childRunningTool { context -> context.runNode(inner) }
    val source = Emitter("source", null)
    val workflow =
      Workflow(
        name = "outer",
        edges = listOf(Edge(Start, source), Edge(source, tool.asNode())),
        config = NodeConfig(RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO)),
      )

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the retry runs the cancelled step again instead of replaying its progress.
    assertEquals(2, slowRuns)
    assertEquals(
      mapOf("result" to "slow_done+flaky_done"),
      session.events.last { it.nodeInfo?.path == "outer@1/run_child@1" }.output,
    )
  }

  @Test
  fun runNode_fromToolNodeChildRequestsTransfer_followsTheHandoffUnderTheNode() {
    // Arrange
    var helperRan = false
    val helper =
      LlmAgent(
        name = "helper",
        model =
          DummyModel("model") {
            helperRan = true
            flowOf(LlmResponse(content = modelMessage("Helper.")))
          },
        mode = AgentMode.CHAT,
      )
    var childModelCalls = 0
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel("model") {
            childModelCalls++
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "helper")))
          },
        subAgents = listOf(helper),
        mode = AgentMode.CHAT,
      )
    val tool = childRunningTool { context -> context.runNode(child) }
    val workflow = toolNodeWorkflow(tool.asNode())

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert: as from a node body, a transfer to a sub-agent runs it under the agent.
    assertNull(run.failure)
    assertEquals(1, childModelCalls)
    assertTrue(helperRan)
    assertEquals(
      listOf("wf@1/run_child@1/child@1/helper@1"),
      run.session.events.mapNotNull { it.nodeInfo?.path }.filter { "helper" in it }.distinct(),
    )
  }

  @Test
  fun runNode_fromToolNodeWithoutRunIds_numbersTheChildrenUnderTheNode() {
    // Arrange: as in ADK Python, the tool runs in the tool node's activation.
    val tool = childRunningTool { context ->
      listOf(context.runNode(Emitter("leaf", "a")), context.runNode(Emitter("leaf", "b")))
    }
    val workflow = toolNodeWorkflow(tool.asNode())

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals(
      "a",
      session.events.single { it.nodeInfo?.path == "wf@1/run_child@1/leaf@1" }.output,
    )
    assertEquals(
      "b",
      session.events.single { it.nodeInfo?.path == "wf@1/run_child@1/leaf@2" }.output,
    )
    assertEquals(
      mapOf("result" to listOf("a", "b")),
      session.events.last { it.nodeInfo?.path == "wf@1/run_child@1" }.output,
    )
  }

  @Test
  fun runNode_fromToolNodeWithAllDigitRunId_failsTheNode() {
    // Arrange
    val tool = childRunningTool { context -> context.runNode(Emitter("leaf", "a"), runId = "7") }
    val workflow = toolNodeWorkflow(tool.asNode())

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertContains(run.failure?.message.orEmpty(), "must contain a non-digit character")
  }

  @Test
  fun runNode_fromToolNodeChildAsksForInput_pausesTheNodeAndReplaysFinishedChildrenOnResume() {
    // Arrange
    var firstRuns = 0
    var toolRuns = 0
    val first =
      node<Any?, String>("first") { _, _ ->
        firstRuns++
        "A"
      }
    val tool = childRunningTool { context ->
      toolRuns++
      context.updateState("tool_ran", "yes")
      listOf(
        context.runNode(first),
        context.runNode(Emitter("asks", RequestInput(interruptId = "ask", message = "Why?"))),
      )
    }
    val turn = resumableSession(toolNodeWorkflow(tool.asNode()))

    // Act
    val asked = turn(userMessage("go"))
    val answered =
      turn(userFunctionResponse(RequestInput.FUNCTION_CALL_NAME, "ask", mapOf("v" to 1L)))

    // Assert: the pause keeps the tool's state change, and the rerun replays `first`.
    assertTrue(asked.none { it.errorCode != null })
    assertTrue(asked.any { event -> event.functionCalls().any { it.id == "ask" } })
    assertTrue(asked.any { it.actions.stateDelta["tool_ran"] == "yes" })
    assertEquals(2, toolRuns)
    assertEquals(1, firstRuns)
    assertEquals(
      mapOf("result" to listOf("A", mapOf("v" to 1L))),
      answered.last { it.nodeInfo?.path == "wf@1/run_child@1" }.output,
    )
  }

  @Test
  fun runNode_fromToolNodeThatWrapsAChildsPause_stillPausesTheNode() {
    // Arrange: a Java tool that blocks on the child with `join()` gets the pause wrapped.
    val tool = childRunningTool { context ->
      try {
        context.runNode(Emitter("asks", RequestInput(interruptId = "ask", message = "Why?")))
      } catch (t: Throwable) {
        throw IllegalStateException("wrapped", t)
      }
    }
    val turn = resumableSession(toolNodeWorkflow(tool.asNode()))

    // Act
    val asked = turn(userMessage("go"))
    val answered =
      turn(userFunctionResponse(RequestInput.FUNCTION_CALL_NAME, "ask", mapOf("v" to 1L)))

    // Assert
    assertTrue(asked.none { it.errorCode != null })
    assertEquals(
      mapOf("result" to mapOf("v" to 1L)),
      answered.last { it.nodeInfo?.path == "wf@1/run_child@1" }.output,
    )
  }

  @Test
  fun runNode_fromRetriedToolNode_childrenContinueRunNumbering() {
    // Arrange: as for a node body, the retry's child is a new run, not a replay.
    val seenAttempts = mutableListOf<Int>()
    val tool = childRunningTool { context ->
      seenAttempts += context.attemptCount
      val output = context.runNode(Emitter("first", "A"))
      if (seenAttempts.size == 1) throw TestNodeException("flaky")
      output
    }
    val retry = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    val toolNode = tool.asNode(config = NodeConfig(retry))
    val workflow = toolNodeWorkflow(toolNode)

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals(listOf(1, 2), seenAttempts)
    assertEquals(
      listOf("wf@1/run_child@1/first@1", "wf@1/run_child@1/first@2"),
      session.events.mapNotNull { it.nodeInfo?.path }.filter { "/first@" in it },
    )
    assertEquals(
      mapOf("result" to "A"),
      session.events.last { it.nodeInfo?.path == "wf@1/run_child@1" }.output,
    )
  }

  @Test
  fun runNode_fromToolNodeChildWritesUndeclaredState_failsUnderTheWorkflowStateSchema() {
    // Arrange: the child is the tool node's child, so the workflow's state schema covers it.
    val child =
      node<Any?, String>("child") { context, _ ->
        context.updateState("undeclared", "x")
        "C"
      }
    val tool = childRunningTool { context -> context.runNode(child) }
    val source = Emitter("source", null)
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, source), Edge(source, tool.asNode())),
        stateSchema =
          Schema(type = Type.OBJECT, properties = mapOf("declared" to Schema(type = Type.STRING))),
      )

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertContains(run.failure?.message.orEmpty(), "not declared in the state schema")
  }

  @Test
  fun runNode_fromToolCallHandoffThenCallerHandoffToSamePeer_doesNotCollide() {
    // Arrange: tool's handoff runs peer@hop-1 under root, then root transfers to peer in turn.
    var stepRuns = 0
    val step = node<Any?, String>("step") { _, _ -> "step ${++stepRuns}" }
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "child_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"))),
          ),
        mode = AgentMode.CHAT,
      )
    val peer = stepRunningPeer(step)
    val tool = childRunningTool { context -> context.runNode(child, runId = "call_1") }
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel.createSequential(
            "root_model",
            listOf(
              modelFunctionCallResponse("run_child", id = "fc_1"),
              modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer")),
            ),
          ),
        tools = listOf(tool),
        subAgents = listOf(child, peer),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert: caller's own handoff takes peer@1 instead of colliding with tool hop peer@hop-1.
    assertEquals(2, stepRuns)
    assertEquals(
      listOf("root@1/peer@hop-1/step@1", "root@1/peer@1/step@1"),
      session.events
        .filter { it.output is String && it.nodeInfo?.path?.endsWith("/step@1") == true }
        .map { it.nodeInfo?.path },
    )
    assertEquals(mapOf("result" to "peer: step 1"), session.singleFunctionResponse("run_child"))
  }

  @Test
  fun runNode_fromToolCallSingleTurnChildHandsOffToTaskParent_passesInput() {
    // Arrange: a scoped TASK parent receives a handoff from its SINGLE_TURN sub-agent.
    val taskRequests = mutableListOf<LlmRequest>()
    val triage =
      LlmAgent(
        name = "triage",
        model =
          DummyModel.createSequential(
            "triage_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "task"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val task =
      LlmAgent(
        name = "task",
        model =
          DummyModel("task_model") { req ->
            taskRequests += req
            flowOf(modelFunctionCallResponse("finish_task", mapOf("result" to "done"), id = "ft_1"))
          },
        subAgents = listOf(triage),
        mode = AgentMode.TASK,
      )
    val tool = childRunningTool { context -> context.runNode(triage, nodeInput = "NEED-HELP") }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: the TASK parent's prompt includes the single-turn router's input.
    assertTrue(taskRequests.single().contents.any { "NEED-HELP" in it.text() })
    assertEquals(
      mapOf("result" to mapOf("result" to "done")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromToolCallHandoffToDottedRootAgent_runsUnderTheTool() {
    // Arrange: a valid dotted root agent is handed off to from its child run inside a tool.
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "child_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "my.root"))),
          ),
        mode = AgentMode.CHAT,
      )
    val tool = childRunningTool { context -> context.runNode(child) }
    val root =
      LlmAgent(
        name = "my.root",
        model =
          DummyModel.createSequential(
            "root_model",
            listOf(
              modelFunctionCallResponse("run_child", id = "fc_1"),
              LlmResponse(content = modelMessage("At dotted root.")),
              LlmResponse(content = modelMessage("Done.")),
            ),
          ),
        tools = listOf(tool),
        subAgents = listOf(child),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert
    val reply = session.events.single { it.content?.text() == "At dotted root." }
    assertEquals("my.root@1/my.root@hop-1", reply.nodeInfo?.path)
  }

  @Test
  fun runNode_fromToolCallHandoffAfterEndInvocationToTaskParent_runsTargetConsistently() {
    // Arrange: child calls endInvocation() before handing off to its TASK parent (both branches).
    var taskCalls = 0
    val child =
      object : BaseAgent(name = "child") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          context.endInvocation()
          emit(Event(author = "", actions = EventActions(transferToAgent = "task")))
        }
      }
    val task =
      LlmAgent(
        name = "task",
        model =
          DummyModel("task_model") {
            taskCalls++
            flowOf(modelFunctionCallResponse("finish_task", mapOf("result" to "done"), id = "ft_1"))
          },
        subAgents = listOf(child),
        mode = AgentMode.TASK,
      )
    val tool = childRunningTool { context ->
      listOf(
        context.runNode(child, runId = "a"),
        context.runNode(child, runId = "b", useSubBranch = true),
      )
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: endInvocation() in child stays scoped to child regardless of useSubBranch.
    assertEquals(2, taskCalls)
    assertEquals(
      mapOf("result" to listOf(mapOf("result" to "done"), mapOf("result" to "done"))),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromConcurrentToolCallsBeforeEventsStore_handoffSkipsReservedRunId() {
    // Arrange: direct runNode(peer, runId = "hop-1") starts before events store while another hops.
    val peerStarted = CompletableDeferred<Unit>()
    val releaseFirstPeer = CompletableDeferred<Unit>()
    var peerRuns = 0
    var stepRuns = 0
    val step = node<Any?, String>("step") { _, _ -> "step ${++stepRuns}" }
    val peer =
      object : BaseAgent(name = "peer") {
        override val rerunOnResume = true

        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          val visit = ++peerRuns
          if (visit == 1) {
            peerStarted.complete(Unit)
            releaseFirstPeer.await()
          }
          val out = context.runNode(step)
          if (visit > 1) releaseFirstPeer.complete(Unit)
          emit("peer $visit: $out")
        }
      }
    val child =
      object : BaseAgent(name = "child") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit(Event(author = "", actions = EventActions(transferToAgent = "peer")))
        }
      }
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(child, peer),
      )
    val tool = childRunningTool { context ->
      withTimeout(5.seconds) {
        coroutineScope {
          val first = async { context.runNode(peer, runId = "hop-1") }
          val second = async {
            peerStarted.await()
            context.runNode(child, runId = "b")
          }
          listOf(first.await(), second.await())
        }
      }
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: upfront reservation gives the concurrent handoff hop-2 instead of colliding on hop-1.
    assertEquals(2, stepRuns)
    assertEquals(
      listOf("agent@1/peer@hop-2/step@1", "agent@1/peer@hop-1/step@1"),
      session.events.filter { it.output is String && it.author == "step" }.map { it.nodeInfo?.path },
    )
    assertEquals(
      mapOf("result" to listOf("peer 1: step 2", "peer 2: step 1")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromToolCallEndInvocationInChildHop_runsSiblingConsistently() {
    // Arrange: sub1 (reached via parent != null) calls endInvocation() then hands off to sub2.
    var sub2Calls = 0
    val sub1 =
      object : BaseAgent(name = "sub1") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          context.endInvocation()
          emit(Event(author = "", actions = EventActions(transferToAgent = "sub2")))
        }
      }
    val sub2 =
      LlmAgent(
        name = "sub2",
        model =
          DummyModel("sub2_model") {
            sub2Calls++
            flowOf(LlmResponse(content = modelMessage("sub2 reply")))
          },
        mode = AgentMode.CHAT,
      )
    val lead =
      LlmAgent(
        name = "lead",
        model =
          DummyModel("lead_model") {
            flowOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "sub1")))
          },
        subAgents = listOf(sub1, sub2),
        mode = AgentMode.SINGLE_TURN,
      )
    val tool = childRunningTool { context ->
      listOf(
        context.runNode(lead, runId = "a"),
        context.runNode(lead, runId = "b", useSubBranch = true),
      )
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert: endInvocation() in sub1 stays scoped to sub1 regardless of useSubBranch.
    assertEquals(2, sub2Calls)
    assertEquals(
      mapOf("result" to listOf("sub2 reply", "sub2 reply")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromToolCallHandoffThenResumedCallerHandoffToSamePeer_doesNotCollide() {
    // Arrange: turn 1 runs tool hop peer@hop-1 then pauses; turn 2 resumes and hands to peer.
    var stepRuns = 0
    val step = node<Any?, String>("step") { _, _ -> "step ${++stepRuns}" }
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "child_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"))),
          ),
        mode = AgentMode.CHAT,
      )
    val peer = stepRunningPeer(step)
    val runChild = childRunningTool { context -> context.runNode(child, runId = "call_1") }
    val approve = DummyTool(name = "approve", isLongRunning = true) { _, _ -> Unit }
    var rootTurn = 0
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel("root_model") {
            when (++rootTurn) {
              1 -> flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
              2 -> flowOf(modelFunctionCallResponse("approve", id = "lro_1"))
              else ->
                flowOf(
                  modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"))
                )
            }
          },
        tools = listOf(runChild, approve),
        subAgents = listOf(child, peer),
      )
    val runner =
      InMemoryRunner(
        App(
          appName = "wf_app",
          rootNode = root,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )

    // Act
    val session = runBlocking {
      val turn1 =
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("go")).toList()
      val invocationId = turn1.first().invocationId
      withTimeout(5.seconds) {
        runner
          .runAsync(
            userId = "u",
            sessionId = "s",
            invocationId = invocationId,
            newMessage = userFunctionResponse("approve", "lro_1", mapOf("ok" to true)),
          )
          .toList()
      }
      checkNotNull(runner.sessionService.getSession(SessionKey("wf_app", "u", "s")))
    }

    // Assert: resumed caller gets peer@1 rather than colliding with tool hop peer@hop-1.
    assertEquals(2, stepRuns)
    assertEquals(
      listOf("root@1/peer@hop-1/step@1", "root@1/peer@1/step@1"),
      session.events
        .filter { it.output is String && it.nodeInfo?.path?.endsWith("/step@1") == true }
        .map { it.nodeInfo?.path },
    )
  }

  @Test
  fun runNode_fromToolCallHandoffThenDirectRunOfSamePeer_runsFresh() {
    // Arrange: tool calls handoff child -> peer (hop-1), then direct runNode(peer) (default "1").
    var stepRuns = 0
    val step = node<Any?, String>("step") { _, _ -> "step ${++stepRuns}" }
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "child_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer"))),
          ),
        mode = AgentMode.CHAT,
      )
    val peer = stepRunningPeer(step)
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(child, peer),
      )
    val tool = childRunningTool { context ->
      listOf(context.runNode(child, runId = "a"), context.runNode(peer))
    }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(2, stepRuns)
    assertEquals(
      listOf("agent@1/peer@hop-1/step@1", "agent@1/peer@1/step@1"),
      session.events.filter { it.output is String && it.author == "step" }.map { it.nodeInfo?.path },
    )
    assertEquals(
      mapOf("result" to listOf("peer: step 1", "peer: step 2")),
      session.singleFunctionResponse("run_child"),
    )
  }

  @Test
  fun runNode_fromToolCallRaiseOnWaitHandoffToWaitingBaseAgent_abortsCall() {
    // Arrange: single-turn router hands off to a custom waitForOutput=true BaseAgent.
    val waiter =
      object : BaseAgent(name = "waiter") {
        override val waitForOutput = true

        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {}
      }
    val triage =
      LlmAgent(
        name = "triage",
        model =
          DummyModel.createSequential(
            "triage_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "waiter"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(triage, waiter),
      )
    val tool = childRunningTool { context -> context.runNode(triage, raiseOnWait = true) }

    // Act & Assert
    val error =
      assertFailsWith<IllegalStateException> { runNodeAsApp(toolCallingAgent(tool, "fc_1")) }
    assertContains(error.message.orEmpty(), "waiter")
    assertContains(error.message.orEmpty(), "cannot pause yet")
  }

  @Test
  fun runNode_fromToolCallRaiseOnWaitHandoffCycleToChatAgent_returnsNull() {
    // Arrange: CHAT cycle child -> peer -> child ends on text without aborting raiseOnWait.
    val child =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "child_model",
            listOf(
              modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "peer")),
              LlmResponse(content = modelMessage("Back at child.")),
            ),
          ),
        mode = AgentMode.CHAT,
      )
    val peer =
      LlmAgent(
        name = "peer",
        model =
          DummyModel.createSequential(
            "peer_model",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "child"))),
          ),
        mode = AgentMode.CHAT,
      )
    val unusedLead =
      LlmAgent(
        name = "lead",
        model = DummyModel.createSequential("lead_model", emptyList()),
        subAgents = listOf(child, peer),
      )
    val tool = childRunningTool { context -> context.runNode(child, raiseOnWait = true) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(mapOf("result" to null), session.singleFunctionResponse("run_child"))
  }

  @Test
  fun runNode_fromToolCallRaiseOnWaitDirectChatAgent_abortsCall() {
    // Arrange: 0-hop CHAT agent ending on text without output still aborts raiseOnWait.
    val chat =
      LlmAgent(
        name = "chat",
        model =
          DummyModel.createSequential(
            "chat_model",
            listOf(LlmResponse(content = modelMessage("Just chatting."))),
          ),
        mode = AgentMode.CHAT,
      )
    val tool = childRunningTool { context -> context.runNode(chat, raiseOnWait = true) }

    // Act & Assert
    val error =
      assertFailsWith<IllegalStateException> { runNodeAsApp(toolCallingAgent(tool, "fc_1")) }
    assertContains(error.message.orEmpty(), "chat")
    assertContains(error.message.orEmpty(), "cannot pause yet")
  }

  private fun stepRunningPeer(step: Node): BaseAgent =
    object : BaseAgent(name = "peer") {
      override val rerunOnResume = true

      override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

      override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
        emit("peer: ${context.runNode(step)}")
      }
    }

  private fun Session.singleFunctionResponse(name: String? = null): Map<String, Any?>? =
    if (name == null) {
      events.single { it.functionResponses().isNotEmpty() }.functionResponses().single().response
    } else {
      events.flatMap { it.functionResponses() }.single { it.name == name }.response
    }

  /**
   * A workflow `wf` that runs [toolNode] after a step that outputs nothing, so it gets no input.
   */
  private fun toolNodeWorkflow(toolNode: Node): Workflow {
    val source = Emitter("source", null)
    return Workflow(name = "wf", edges = listOf(Edge(Start, source), Edge(source, toolNode)))
  }

  /** Returns a function that runs one turn of a resumable app whose root is [root]. */
  private fun resumableSession(root: Node): (Content) -> List<Event> {
    val runner =
      InMemoryRunner(
        App(
          appName = "app",
          rootNode = root,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    return { message -> runBlocking { runner.runAsync("u", "s", newMessage = message).toList() } }
  }

  /**
   * A workflow whose `flaky` step fails on its first run while `slow` is still running, so the
   * failure cancels `slow` mid-run; `join` outputs both results. [onSlowRun] counts `slow`'s runs.
   */
  private fun workflowWithCancellableSibling(onSlowRun: () -> Int): Workflow {
    val slowStarted = CompletableDeferred<Unit>()
    val slow =
      object : Node {
        override val name = "slow"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          val run = onSlowRun()
          emit(Event(content = modelMessage("progress-$run")))
          if (run == 1) {
            slowStarted.complete(Unit)
            awaitCancellation()
          }
          emit("slow_done")
        }
      }
    var flakyRuns = 0
    val flaky =
      node<Any?, String>("flaky") { _, _ ->
        if (++flakyRuns == 1) {
          slowStarted.await()
          throw TestNodeException("transient")
        }
        "flaky_done"
      }
    val join =
      object : Node {
        override val name = "join"
        override val requiresAllPredecessors = true

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          val inputs = nodeInput as Map<*, *>
          emit("${inputs["slow"]}+${inputs["flaky"]}")
        }
      }
    return Workflow(
      name = "inner_wf",
      edges = listOf(Edge(Start, slow), Edge(Start, flaky), Edge(slow, join), Edge(flaky, join)),
    )
  }

  /** Runs [workflow]'s scheduler under a root context and returns that context and its events. */
  private fun runScheduled(
    workflow: Workflow,
    resumable: Boolean = false,
  ): Pair<Context, List<Event>> = runBlocking {
    val events = mutableListOf<Event>()
    val root =
      Context(
        invocationContext =
          testInvocationContext(
            branch = "root",
            resumabilityConfig = ResumabilityConfig(isResumable = resumable),
          ),
        node = workflow,
        eventSink = { event, _ -> events.add(event) },
      )
    root.eventAuthor = workflow.name
    Scheduler(workflow, workflow.graph!!, root).run(nodeInput = null)
    root to events.toList()
  }
}
