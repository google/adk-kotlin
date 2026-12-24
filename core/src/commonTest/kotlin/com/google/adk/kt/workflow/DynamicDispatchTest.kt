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
import com.google.adk.kt.agents.CallbackContext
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
import com.google.adk.kt.models.Model
import com.google.adk.kt.plugins.Plugin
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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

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
  fun runNode_raiseOnWaitAndParallelNodeOfATaskThatAsks_abortsDispatcher() {
    // Arrange: the item's task asks the user instead of finishing.
    val task =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "task_model",
            listOf(LlmResponse(content = modelMessage("Which one?"))),
          ),
        mode = AgentMode.TASK,
      )
    val dispatcher =
      Dispatcher(
        "dispatcher",
        parallelNode(task),
        childInput = listOf("a"),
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
  fun runNode_parallelNodeOfATaskThatAsksWithoutRaiseOnWait_returnsNullAndCarriesOn() {
    // Arrange: the item's task asks the user instead of finishing.
    val task =
      LlmAgent(
        name = "child",
        model =
          DummyModel.createSequential(
            "task_model",
            listOf(LlmResponse(content = modelMessage("Which one?"))),
          ),
        mode = AgentMode.TASK,
      )
    var result: Any? = "unset"
    val dispatcher =
      object : Node {
        override val name = "dispatcher"
        override val rerunOnResume = true

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          result = context.runNode(parallelNode(task), listOf("a"))
          emit("AFTER_WAIT")
        }
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertTrue(events.any { it.content?.text() == "Which one?" })
    assertNull(result)
    assertTrue(events.any { it.output == "AFTER_WAIT" })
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
  fun runNode_childFailsUnderDispatcherRetryPolicy_retriesAndReplaysFinishedChildren() {
    // Arrange: `flaky` fails on its first two runs, each time after `completed` finished.
    var completedRuns = 0
    var flakyRuns = 0
    val completed =
      node<Any?, String>("completed") { _, _ ->
        completedRuns++
        "step1_ok"
      }
    val flaky =
      node<Any?, String>("flaky") { _, _ ->
        flakyRuns++
        if (flakyRuns < 3) throw TestNodeException("flaky failed")
        "step2_recovered"
      }
    val dispatcher =
      node<Any?, String>(
        "dispatcher",
        rerunOnResume = true,
        config = retrying(maxAttempts = 3, exceptions = listOf("TestNodeException")),
      ) { context, _ ->
        "${context.runNode(completed)}:${context.runNode(flaky)}"
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: each retry replays `completed` and runs `flaky` again under the same path.
    assertEquals(1, completedRuns)
    assertEquals(3, flakyRuns)
    assertEquals(listOf("wf@1/dispatcher@1/flaky@1"), session.pathsWith("/flaky@"))
    assertEquals("step1_ok:step2_recovered", session.outputAt("wf@1/dispatcher@1"))
  }

  @Test
  fun runNode_nodeInsideWorkflowChildFails_dispatcherRetryReplaysTheRecordedRoute() {
    // Arrange: the inner workflow routes to `flaky_b`, which fails on its first run.
    var routerRuns = 0
    var flakyRuns = 0
    var otherRuns = 0
    val router =
      node<Any?, String>("router") { context, _ ->
        routerRuns++
        context.routes = listOf(Route.Tag("go_b"))
        "routed"
      }
    val flakyB =
      node<Any?, String>("flaky_b") { _, _ ->
        flakyRuns++
        if (flakyRuns == 1) throw TestNodeException("flaky_b failed")
        "b_done"
      }
    val nodeC =
      node<Any?, String>("node_c") { _, _ ->
        otherRuns++
        "c_done"
      }
    val inner =
      Workflow(
        name = "inner_wf",
        edges =
          listOf(
            Edge(Start, router),
            Edge(router, flakyB, Route.Tag("go_b")),
            Edge(router, nodeC, Route.Tag("go_c")),
          ),
      )
    val driver = Dispatcher("driver", inner, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "outer_wf", edges = listOf(Edge(Start, driver)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the retry reruns the inner workflow, which replays `router` and its route.
    assertEquals(listOf(1, 2, 0), listOf(routerRuns, flakyRuns, otherRuns))
    assertEquals("b_done", session.outputAt("outer_wf@1/driver@1"))
  }

  @Test
  fun runNode_childFailsAfterTheDispatcherRejectedItsResult_runsTheChildAgain() {
    // Arrange: attempt 1 rejects `fetch_1`, attempt 2 fails inside `fetch`, and attempt 3 must run
    // `fetch` again rather than replay the result attempt 1 rejected.
    var fetchRuns = 0
    val fetch =
      node<Any?, String>("fetch") { _, _ ->
        fetchRuns++
        if (fetchRuns == 2) throw TestNodeException("fetch failed")
        "fetch_$fetchRuns"
      }
    val dispatcher =
      node<Any?, String>("dispatcher", rerunOnResume = true, config = retrying(maxAttempts = 3)) {
        context,
        _ ->
        val result = context.runNode(fetch) as String
        if (result == "fetch_1") throw TestNodeException("rejected the first result")
        result
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the run that failed keeps its path for the retry; the rejected one does not.
    assertEquals(3, fetchRuns)
    assertEquals(
      listOf("wf@1/dispatcher@1/fetch@1", "wf@1/dispatcher@1/fetch@2"),
      session.pathsWith("/fetch@"),
    )
    assertEquals("fetch_3", session.outputAt("wf@1/dispatcher@1"))
  }

  @Test
  fun runNode_childFailsAfterItsOwnChildFinished_dispatcherRetryReplaysTheGrandchild() {
    // Arrange: `child` has no retry policy and fails once, after `grandchild` finished.
    var grandchildRuns = 0
    var childRuns = 0
    val grandchild =
      node<Any?, String>("grandchild") { _, _ ->
        grandchildRuns++
        "grandchild_done"
      }
    val child =
      node<Any?, String>("child", rerunOnResume = true) { context, _ ->
        childRuns++
        val result = context.runNode(grandchild)
        if (childRuns == 1) throw TestNodeException("child failed after its grandchild")
        "child:$result"
      }
    val parent = Dispatcher("parent", child, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, parent)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals(listOf(1, 2), listOf(grandchildRuns, childRuns))
    assertEquals("child:grandchild_done", session.outputAt("wf@1/parent@1"))
  }

  @Test
  fun runNode_parallelNodeItemFailsUnderDispatcherRetryPolicy_rerunsOnlyThatItem() {
    // Arrange: one item at a time, so `ok1` finishes before `fails` fails and `ok2` never starts.
    val runs = mutableMapOf<String, Int>()
    val worker =
      node<String, String>("worker") { _, item ->
        val run = (runs[item] ?: 0) + 1
        runs[item] = run
        if (item == "fails" && run == 1) throw TestNodeException("fails on its first run")
        "${item}_done"
      }
    val driver =
      Dispatcher(
        "driver",
        parallelNode(worker, maxParallelWorkers = 1),
        childInput = listOf("ok1", "fails", "ok2"),
        config = retrying(maxAttempts = 2),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, driver)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the retry reruns the parallel node, which replays `ok1` instead of running it again.
    assertEquals(mapOf("ok1" to 1, "fails" to 2, "ok2" to 1), runs)
    assertEquals(listOf("ok1_done", "fails_done", "ok2_done"), session.outputAt("wf@1/driver@1"))
  }

  @OptIn(ExperimentalAtomicApi::class)
  @Test
  fun runNode_parallelNodeItemCancelledByAFailure_dispatcherRetryReplaysItsFinishedWork() =
    runBlocking {
      // Arrange: `slow` runs `grandchild` and then waits; `bad` then fails once, cancelling `slow`.
      withTimeout(10.seconds) {
        val grandchildRuns = AtomicInt(0)
        val slowRuns = AtomicInt(0)
        val badRuns = AtomicInt(0)
        val slowParked = CompletableDeferred<Unit>()
        val grandchild =
          node<Any?, String>("grandchild") { _, _ ->
            val unused = grandchildRuns.incrementAndFetch()
            "grandchild_done"
          }
        val worker =
          node<String, String>("worker", rerunOnResume = true) { context, item ->
            if (item == "slow") {
              val run = slowRuns.incrementAndFetch()
              val result = context.runNode(grandchild)
              if (run == 1) {
                slowParked.complete(Unit)
                awaitCancellation()
              }
              "slow:$result"
            } else {
              if (badRuns.incrementAndFetch() == 1) {
                slowParked.await()
                throw TestNodeException("bad fails on its first run")
              }
              "bad_done"
            }
          }
        val driver =
          Dispatcher(
            "driver",
            parallelNode(worker),
            childInput = listOf("slow", "bad"),
            config = retrying(maxAttempts = 2),
          )
        val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, driver)))

        // Act
        val session = runAppSession(workflow)

        // Assert: retry runs `slow` again, replaying `grandchild` instead of running it again.
        assertEquals(
          listOf(1, 2, 2),
          listOf(grandchildRuns.load(), slowRuns.load(), badRuns.load()),
        )
        assertEquals(listOf("slow:grandchild_done", "bad_done"), session.outputAt("wf@1/driver@1"))
      }
    }

  @Test
  fun runNode_childFailureTheRetryPolicyDoesNotList_failsTheDispatcher() {
    // Arrange: the policy retries only TestNodeException, matched against the child's own error.
    val child = ThrowingNode("child") { IllegalStateException("child boom") }
    val config = retrying(maxAttempts = 2, exceptions = listOf("TestNodeException"))
    val dispatcher = Dispatcher("dispatcher", child, config = config)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert: the child ran once, and the run failed with its error.
    assertIs<IllegalStateException>(run.failure)
    assertEquals(1, run.session.events.count { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" })
  }

  @Test
  fun runNode_childFailsWithAConfigurationError_failsTheDispatcherWithoutRetry() {
    // Arrange: a retry can't fix a configuration error, even under a policy that retries anything.
    val child = ThrowingNode("child") { WorkflowConfigurationException("bad config") }
    val dispatcher = Dispatcher("dispatcher", child, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertIs<WorkflowConfigurationException>(run.failure)
    assertEquals(1, run.session.events.count { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" })
  }

  @Test
  fun runNode_childPausesUnderDispatcherRetryPolicy_waitsWithoutRetry() {
    // Arrange: a pause is not a failure, so the retry policy does not apply to it.
    val child = InterruptingChild("child", interruptId = "ask-1")
    val dispatcher = Dispatcher("dispatcher", child, config = retrying(maxAttempts = 3))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: the child asked once, and nothing failed or produced an output.
    val childEvents = session.events.filter { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" }
    assertEquals(listOf(setOf("ask-1")), childEvents.map { it.longRunningToolIds })
    assertTrue(session.events.none { it.errorCode != null || it.output != null })
  }

  @Test
  fun runNode_childExhaustsDispatcherRetryBudget_failsWithChildErrorAndNoDispatcherErrorEvent() {
    // Arrange: the child always fails, exhausting the dispatcher's retry budget of 2.
    var childRuns = 0
    val child =
      node<Any?, String>("child") { _, _ ->
        childRuns++
        throw TestNodeException("child boom")
      }
    val dispatcher = Dispatcher("dispatcher", child, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert: child ran twice under one path; dispatcher emitted no error event.
    val error = assertIs<TestNodeException>(run.failure)
    assertContains(error.message!!, "child boom")
    assertEquals(2, childRuns)
    val errorPaths = run.session.events.filter { it.errorCode != null }.map { it.nodeInfo?.path }
    assertEquals(listOf("wf@1/dispatcher@1/child@1", "wf@1/dispatcher@1/child@1"), errorPaths)
  }

  @Test
  fun runNode_childFailsWithInvariantErrorEvenWhenListed_failsWithoutRetry() {
    // Arrange: WorkflowInvariantException is never retried, even when listed in exceptions.
    val child = ThrowingNode("child") { WorkflowInvariantException("replay diverged") }
    val config = retrying(maxAttempts = 3, exceptions = listOf("WorkflowInvariantException"))
    val dispatcher = Dispatcher("dispatcher", child, config = config)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertIs<WorkflowInvariantException>(run.failure)
    assertEquals(1, run.session.events.count { it.nodeInfo?.path == "wf@1/dispatcher@1/child@1" })
  }

  @Test
  fun runNode_outerCancellationWhileChildRuns_cancelsWithoutRetry() = runBlocking {
    // Arrange: cancelling the collector while the child is suspended must not trigger a retry.
    withTimeout(10.seconds) {
      var childRuns = 0
      val childStarted = CompletableDeferred<Unit>()
      val child =
        node<Any?, String>("child") { _, _ ->
          childRuns++
          childStarted.complete(Unit)
          awaitCancellation()
        }
      val dispatcher = Dispatcher("dispatcher", child, config = retrying(maxAttempts = 3))
      val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))
      val runner = InMemoryRunner(app = App(appName = "workflow_app", rootNode = workflow))

      // Act
      val job = launch {
        runner
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
          .toList()
      }
      childStarted.await()
      job.cancel()
      job.join()

      // Assert
      assertEquals(1, childRuns)
    }
  }

  @Test
  fun runNode_subWorkflowChildFails_dispatcherRetryForwardsReplayedOutput() {
    // Arrange: linear sub-workflow where `inner_ok` finishes once and `inner_flaky` fails twice.
    var innerOkRuns = 0
    var innerFlakyRuns = 0
    val innerOk =
      node<Any?, String>("inner_ok") { _, _ ->
        innerOkRuns++
        "inner_ok"
      }
    val innerFlaky =
      node<String, String>("inner_flaky") { _, input ->
        innerFlakyRuns++
        if (innerFlakyRuns < 3) throw TestNodeException("inner failed")
        "$input+inner_recovered"
      }
    val subWf =
      Workflow(name = "sub_wf", edges = listOf(Edge(Start, innerOk), Edge(innerOk, innerFlaky)))
    val dispatcher =
      Dispatcher(
        "dispatcher",
        subWf,
        config = retrying(maxAttempts = 3, exceptions = listOf("TestNodeException")),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals(1, innerOkRuns)
    assertEquals(3, innerFlakyRuns)
    assertEquals("inner_ok+inner_recovered", session.outputAt("wf@1/dispatcher@1"))
  }

  @Test
  fun runNode_childEmitsThenFailsViaGrandchild_dispatcherRetryRerunsChildAndReplaysGrandchild() {
    // Arrange: `child` delegates an output and emits a direct event before `flaky` fails, leaving
    // no error event on `child`'s own path.
    var doneRuns = 0
    var flakyRuns = 0
    var childRuns = 0
    val done =
      node<Any?, String>("done") { _, _ ->
        doneRuns++
        "delegated_ok"
      }
    val flaky =
      node<Any?, String>("flaky") { _, _ ->
        flakyRuns++
        if (flakyRuns == 1) throw TestNodeException("grandchild failed")
        "flaky_ok"
      }
    val child =
      node<Any?, String>("child", rerunOnResume = true) { context, _ ->
        childRuns++
        emit(Event(author = "", content = Content(parts = listOf(Part(text = "progress")))))
        val first = context.runNode(done, useAsOutput = true) as String
        context.runNode(flaky)
        first
      }
    val parent = Dispatcher("parent", child, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, parent)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: `child` reran (not replayed as succeeded) while `done` replayed once.
    assertEquals(listOf(1, 2, 2), listOf(doneRuns, flakyRuns, childRuns))
    assertEquals("delegated_ok", session.outputAt("wf@1/parent@1"))
  }

  @Test
  fun runNode_staticChildInsideWorkflowEmitsThenFailsViaGrandchild_dispatcherRetryRerunsIt() {
    // Arrange: static `step` inside a dynamic sub-workflow emits a message before its grandchild
    // fails, leaving no error event on `step`'s own path.
    var flakyRuns = 0
    var stepRuns = 0
    val flaky =
      node<Any?, String>("flaky") { _, _ ->
        flakyRuns++
        if (flakyRuns == 1) throw TestNodeException("grandchild failed")
        "ok"
      }
    val step =
      node<Any?, String>("step", rerunOnResume = true) { context, _ ->
        stepRuns++
        emit(Event(author = "", content = Content(parts = listOf(Part(text = "progress")))))
        context.runNode(flaky) as String
      }
    val subWf = Workflow(name = "sub_wf", edges = listOf(Edge(Start, step)))
    val parent = Dispatcher("parent", subWf, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, parent)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals(listOf(2, 2), listOf(flakyRuns, stepRuns))
    assertEquals("ok", session.outputAt("wf@1/parent@1"))
  }

  @Test
  fun runNode_parallelNodeOneItemPausesAndSiblingFails_dispatcherRetryReplaysWaitAndRetriesFailure() =
    runBlocking {
      // Arrange: `asker` pauses with an interrupt before `flaky` fails once; retry must rerun
      // `flaky` and replay `asker`'s pause without duplicating the interrupt event.
      withTimeout(10.seconds) {
        var askerRuns = 0
        var flakyRuns = 0
        val askerPaused = CompletableDeferred<Unit>()
        val worker =
          object : Node {
            override val name: String = "worker"

            override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
              if (nodeInput == "ask") {
                askerRuns++
                emit(Event(author = "", longRunningToolIds = setOf("ask-1")))
                askerPaused.complete(Unit)
              } else {
                flakyRuns++
                if (flakyRuns == 1) {
                  askerPaused.await()
                  throw TestNodeException("flaky failed")
                }
                emit("flaky_done")
              }
            }
          }
        val driver =
          Dispatcher(
            "driver",
            parallelNode(worker),
            childInput = listOf("ask", "flaky"),
            config = retrying(maxAttempts = 2),
          )
        val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, driver)))

        // Act
        val session = runAppSession(workflow)

        // Assert
        assertEquals(listOf(1, 2), listOf(askerRuns, flakyRuns))
        val interruptEvents = session.events.filter { "ask-1" in it.longRunningToolIds }
        assertEquals(1, interruptEvents.size)
        assertEquals("flaky_done", session.outputAt("wf@1/driver@1/worker@1/worker@2"))
      }
    }

  @Test
  fun runNode_siblingOutputQueuedBehindFailure_dispatcherRetryDrainsAndReplaysIt() = runBlocking {
    // Arrange: `slow` queues its output right behind `bad`'s error event, then gets cancelled while
    // waiting for persistence; the plugin yields before `slow`'s output is appended so a retry
    // without a drain barrier would rescan too early and rerun `slow`.
    withTimeout(10.seconds) {
      var slowRuns = 0
      var badRuns = 0
      val badErrorInPlugin = CompletableDeferred<Unit>()
      val slowReadyToEmit = CompletableDeferred<Unit>()
      val plugin =
        object : Plugin {
          override val name: String = "delay_sibling_append"

          override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
            if (event.errorCode != null) {
              badErrorInPlugin.complete(Unit)
              slowReadyToEmit.await()
              repeat(5) { yield() }
            } else if (event.output == "slow_done") {
              repeat(10) { yield() }
            }
            return event
          }
        }
      val worker =
        node<String, String>("worker") { _, item ->
          if (item == "slow") {
            slowRuns++
            if (slowRuns == 1) {
              badErrorInPlugin.await()
              slowReadyToEmit.complete(Unit)
            }
            "slow_done"
          } else {
            badRuns++
            if (badRuns == 1) throw TestNodeException("bad failed")
            "bad_done"
          }
        }
      val driver =
        Dispatcher(
          "driver",
          parallelNode(worker),
          childInput = listOf("slow", "bad"),
          config = retrying(maxAttempts = 2),
        )
      val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, driver)))

      // Act
      val session = runAppSession(workflow, plugins = listOf(plugin))

      // Assert: `slow` ran once because the retry waited for its queued output to persist.
      assertEquals(listOf(1, 2), listOf(slowRuns, badRuns))
      assertEquals(listOf("slow_done", "bad_done"), session.outputAt("wf@1/driver@1"))
    }
  }

  @Test
  fun runNode_parallelNodeItemFailsThenCancelledWithQueuedOutput_replaysQueuedOutput() =
    runBlocking {
      // Arrange: `a` fails attempt 1, queues `a_done` behind `b`'s attempt-2 error before being
      // cancelled, so attempt 3 must clear the stale failure record and replay `a_done`.
      withTimeout(10.seconds) {
        var aRuns = 0
        var bRuns = 0
        val bErrorInPlugin = CompletableDeferred<Unit>()
        val aReadyToEmit = CompletableDeferred<Unit>()
        val plugin =
          object : Plugin {
            override val name: String = "delay_attempt2_sibling"

            override suspend fun onEvent(
              invocationContext: InvocationContext,
              event: Event,
            ): Event {
              if (event.errorCode != null && event.nodeInfo?.path?.endsWith("/worker@2") == true) {
                bErrorInPlugin.complete(Unit)
                aReadyToEmit.await()
                repeat(5) { yield() }
              } else if (event.output == "a_done") {
                repeat(5) { yield() }
              }
              return event
            }
          }
        val worker =
          node<String, String>("worker") { _, item ->
            if (item == "a") {
              aRuns++
              if (aRuns == 1) throw TestNodeException("a fails attempt 1")
              if (aRuns == 2) {
                bErrorInPlugin.await()
                aReadyToEmit.complete(Unit)
              }
              "a_done"
            } else {
              bRuns++
              if (bRuns == 1) awaitCancellation()
              if (bRuns == 2) throw TestNodeException("b fails attempt 2")
              "b_done"
            }
          }
        val driver =
          Dispatcher(
            "driver",
            parallelNode(worker),
            childInput = listOf("a", "b"),
            config = retrying(maxAttempts = 3),
          )
        val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, driver)))

        // Act
        val session = runAppSession(workflow, plugins = listOf(plugin))

        // Assert
        assertEquals(listOf(2, 3), listOf(aRuns, bRuns))
        assertEquals(1, session.events.count { it.output == "a_done" })
        assertEquals(listOf("a_done", "b_done"), session.outputAt("wf@1/driver@1"))
      }
    }

  @Test
  fun runNode_staticNodeRecoveredByOwnRetryWithDelegatedOutput_outerRetryReplaysIt() {
    // Arrange: `x` fails once, recovers via a `useAsOutput` child (no direct event on `x`), then
    // `y` fails once; the outer retry must see `x`'s cleared failure record and replay `x`.
    var doneRuns = 0
    var xRuns = 0
    var yRuns = 0
    val done =
      node<Any?, String>("done") { _, _ ->
        doneRuns++
        "x_ok"
      }
    val x =
      node<Any?, String>("x", rerunOnResume = true, config = retrying(maxAttempts = 2)) { context, _
        ->
        xRuns++
        if (xRuns == 1) throw TestNodeException("x fails once")
        context.runNode(done, useAsOutput = true) as String
      }
    val y =
      node<String, String>("y") { _, input ->
        yRuns++
        if (yRuns == 1) throw TestNodeException("y fails once")
        "$input+y"
      }
    val subWf = Workflow(name = "sub_wf", edges = listOf(Edge(Start, x), Edge(x, y)))
    val driver = Dispatcher("driver", subWf, config = retrying(maxAttempts = 2))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, driver)))

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert
    assertEquals(listOf(1, 2, 2), listOf(doneRuns, xRuns, yRuns))
    assertEquals("x_ok+y", session.outputAt("wf@1/driver@1"))
  }

  @Test
  fun runNode_resumedStaticLlmAgentWithOpenCallRetriedAfterFailure_keepsWaiting() = runBlocking {
    // Arrange: Turn 1 pauses on two long-running calls; Turn 2 answers one and fails once before
    // the workflow retries the agent.
    withTimeout(10.seconds) {
      var agentEntries = 0
      val failOnceOnResume =
        object : Plugin {
          override val name: String = "fail_once_on_resume"

          override suspend fun beforeAgent(
            context: CallbackContext
          ): CallbackChoice<EventActions, Content> {
            if (context.agentName == "agent" && ++agentEntries == 2) {
              throw TestNodeException("transient resume failure")
            }
            return CallbackChoice.Continue(EventActions())
          }
        }
      val agent =
        LlmAgent(
          name = "agent",
          model =
            scriptedModel(
              { modelCalls("approve_a" to emptyMap(), "approve_b" to emptyMap()) },
              { Content(Role.MODEL, listOf(Part(text = "all done"))) },
            ),
          tools =
            listOf(
              DummyTool("approve_a", isLongRunning = true) { _, _ -> Unit },
              DummyTool("approve_b", isLongRunning = true) { _, _ -> Unit },
            ),
        )
      var afterRuns = 0
      val after =
        node<Any?, String>("after") { _, _ ->
          afterRuns++
          "after_done"
        }
      val wf =
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, agent), Edge(agent, after)),
          config = retrying(maxAttempts = 2),
        )
      val runner =
        InMemoryRunner(
          app =
            App(
              appName = "workflow_app",
              rootNode = wf,
              resumabilityConfig = ResumabilityConfig(isResumable = true),
              plugins = listOf(failOnceOnResume),
            )
        )

      // Act
      val turn1 = runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      val callIds = turn1.flatMap { it.functionCalls() }.associate { it.name to it.id }
      val turn2 =
        runner
          .runAsync(
            "user",
            "session",
            newMessage =
              userFunctionResponse("approve_a", callIds["approve_a"], mapOf("ok" to true)),
          )
          .toList()

      // Assert: `approve_b` stays open, so `after` does not run and `wf` does not finish.
      assertEquals(0, afterRuns)
      assertTrue(turn2.none { it.author == "wf" && it.actions.endOfAgent })
    }
  }

  @Test
  fun runNode_resumedDynamicLlmAgentWithOpenCallRetriedAfterFailure_keepsWaiting() = runBlocking {
    // Arrange: dynamic `agent` opens a long-running call and a task sub-agent; Turn 2 replies to
    // the task sub-agent, which fails once before the dispatcher retries `agent`.
    withTimeout(10.seconds) {
      var workerCalls = 0
      val worker =
        LlmAgent(
          name = "worker",
          description = "Task worker.",
          mode = AgentMode.TASK,
          model =
            scriptedModel(
              {
                workerCalls++
                Content(Role.MODEL, listOf(Part(text = "which one?")))
              },
              {
                workerCalls++
                throw TestNodeException("transient worker failure")
              },
              {
                workerCalls++
                modelCalls("finish_task" to mapOf("result" to "done"))
              },
            ),
        )
      val agent =
        LlmAgent(
          name = "agent",
          subAgents = listOf(worker),
          tools = listOf(DummyTool("approve", isLongRunning = true) { _, _ -> Unit }),
          model =
            scriptedModel(
              { modelCalls("approve" to emptyMap(), "worker" to mapOf("request" to "do it")) },
              { Content(Role.MODEL, listOf(Part(text = "all done"))) },
            ),
        )
      var afterRuns = 0
      val after =
        node<Any?, String>("after") { _, _ ->
          afterRuns++
          "after_done"
        }
      val driver = Dispatcher("driver", agent, config = retrying(maxAttempts = 2))
      val wf = Workflow(name = "wf", edges = listOf(Edge(Start, driver), Edge(driver, after)))
      val runner =
        InMemoryRunner(
          app =
            App(
              appName = "workflow_app",
              rootNode = wf,
              resumabilityConfig = ResumabilityConfig(isResumable = true),
            )
        )

      // Act
      val turn1 = runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      assertTrue(turn1.flatMap { it.functionCalls() }.any { it.name == "approve" })
      val turn2 =
        runner.runAsync("user", "session", newMessage = userMessage("the second one")).toList()

      // Assert: `worker` retried, while `approve` stayed open so `after` did not run.
      assertEquals(3, workerCalls)
      assertEquals(0, afterRuns)
      assertTrue(turn2.none { it.author == "wf" && it.actions.endOfAgent })
    }
  }

  @Test
  fun runNode_childEmitsOutputConcurrentlyWithFailingGrandchild_dispatcherRetryRerunsChild() =
    runBlocking {
      // Arrange: `flaky`'s error queues before `child`'s concurrent output; retry still reruns it.
      withTimeout(10.seconds) {
        var childRuns = 0
        var flakyRuns = 0
        val flakyErrorInPlugin = CompletableDeferred<Unit>()
        val childReadyToEmit = CompletableDeferred<Unit>()
        val plugin =
          object : Plugin {
            override val name: String = "order_concurrent_output"

            override suspend fun onEvent(
              invocationContext: InvocationContext,
              event: Event,
            ): Event {
              if (event.errorCode != null) {
                flakyErrorInPlugin.complete(Unit)
                childReadyToEmit.await()
                repeat(5) { yield() }
              } else if (event.output == "child_out_1") {
                repeat(5) { yield() }
              }
              return event
            }
          }
        val flaky =
          node<Any?, String>("flaky") { _, _ ->
            flakyRuns++
            if (flakyRuns == 1) throw TestNodeException("flaky failed")
            "flaky_ok"
          }
        val child =
          object : Node {
            override val name: String = "child"
            override val rerunOnResume: Boolean = true

            override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
              val run = ++childRuns
              coroutineScope {
                val childJob = launch { context.runNode(flaky) }
                if (run == 1) {
                  flakyErrorInPlugin.await()
                  childReadyToEmit.complete(Unit)
                }
                emit("child_out_$run")
                childJob.join()
              }
            }
          }
        val driver = Dispatcher("driver", child, config = retrying(maxAttempts = 2))
        val session =
          runAppSession(Workflow("wf", listOf(Edge(Start, driver))), plugins = listOf(plugin))

        assertEquals(listOf(2, 2), listOf(childRuns, flakyRuns))
        assertEquals("child_out_2", session.outputAt("wf@1/driver@1"))
      }
    }

  @Test
  fun runNode_parallelNodeItemFailsThenCancelledWithDelegatedOutput_replaysDelegatedOutput() =
    runBlocking {
      // Arrange: `a` fails attempt 1, delegates `a_done` on attempt 2 behind `b`'s error, cancels.
      withTimeout(10.seconds) {
        var aRuns = 0
        var bRuns = 0
        var doneRuns = 0
        val bErrorInPlugin = CompletableDeferred<Unit>()
        val doneReady = CompletableDeferred<Unit>()
        val plugin =
          object : Plugin {
            override val name: String = "gate_delegated_output"

            override suspend fun onEvent(
              invocationContext: InvocationContext,
              event: Event,
            ): Event {
              if (event.errorCode != null && event.nodeInfo?.path?.endsWith("/worker@2") == true) {
                bErrorInPlugin.complete(Unit)
                doneReady.await()
                repeat(5) { yield() }
              } else if (event.output == "a_done") {
                repeat(5) { yield() }
              }
              return event
            }
          }
        val done =
          node<Any?, String>("done") { _, _ ->
            doneRuns++
            bErrorInPlugin.await()
            doneReady.complete(Unit)
            "a_done"
          }
        val worker =
          node<String, String>("worker", rerunOnResume = true) { context, item ->
            if (item == "a") {
              if (++aRuns == 1) throw TestNodeException("a fails attempt 1")
              context.runNode(done, useAsOutput = true) as String
            } else {
              bRuns++
              if (bRuns == 1) awaitCancellation()
              if (bRuns == 2) throw TestNodeException("b fails attempt 2")
              "b_done"
            }
          }
        val driver =
          Dispatcher(
            "driver",
            parallelNode(worker),
            childInput = listOf("a", "b"),
            config = retrying(maxAttempts = 3),
          )
        val session =
          runAppSession(Workflow("wf", listOf(Edge(Start, driver))), plugins = listOf(plugin))

        assertEquals(listOf(2, 3, 1), listOf(aRuns, bRuns, doneRuns))
        assertEquals(1, session.events.count { it.output == "a_done" })
        assertEquals(listOf("a_done", "b_done"), session.outputAt("wf@1/driver@1"))
      }
    }

  @Test
  fun runNode_staticNodeInterruptsThenThrowsUnderWorkflowRetry_keepsWaitingOnInterrupt() {
    // Arrange: a static node with an unresolved interrupt stays waiting on workflow retry.
    var runs = 0
    val step =
      object : Node {
        override val name: String = "step"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          runs++
          emit(Event(author = "", longRunningToolIds = setOf("ask-1")))
          if (runs == 1) throw TestNodeException("boom after interrupt")
          emit("step_done")
        }
      }
    val wf = Workflow("wf", listOf(Edge(Start, step)), config = retrying(maxAttempts = 2))

    val session = runWorkflowAsApp(wf)

    assertEquals(1, runs)
    assertTrue(session.events.none { it.output != null })
    assertEquals(1, session.events.count { "ask-1" in it.longRunningToolIds })
  }

  @Test
  fun runNode_resumedChildFailsViaGrandchild_dispatcherRetryPreservesResumeInputs() = runBlocking {
    // Arrange: dynamic child asks on Turn 1; on Turn 2 fails via grandchild once before succeeding.
    withTimeout(10.seconds) {
      var flakyRuns = 0
      val seenAnswers = mutableListOf<Any?>()
      val flaky =
        node<Any?, String>("flaky") { _, _ ->
          if (++flakyRuns == 1) throw TestNodeException("transient")
          "ok"
        }
      val child =
        object : Node {
          override val name: String = "child"
          override val rerunOnResume: Boolean = true

          override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
            val answer = context.resumeInputs["ask-1"]
            if (answer == null) {
              emit(RequestInput(interruptId = "ask-1").toEvent())
              return@flow
            }
            seenAnswers.add(answer)
            context.runNode(flaky)
            emit("answered:$answer")
          }
        }
      val driver = Dispatcher("driver", child, config = retrying(maxAttempts = 2))
      val wf = Workflow("wf", listOf(Edge(Start, driver)))
      val runner =
        InMemoryRunner(
          App("workflow_app", rootNode = wf, resumabilityConfig = ResumabilityConfig(true))
        )

      runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      val turn2 =
        runner
          .runAsync(
            "user",
            "session",
            newMessage =
              userFunctionResponse(RequestInput.FUNCTION_CALL_NAME, "ask-1", mapOf("v" to "yes")),
          )
          .toList()

      assertEquals(2, flakyRuns)
      assertEquals(listOf<Any?>(mapOf("v" to "yes"), mapOf("v" to "yes")), seenAnswers)
      assertEquals(
        "answered:{v=yes}",
        turn2.single { it.nodeInfo?.path == "wf@1/driver@1" && it.output != null }.output,
      )
    }
  }

  @Test
  fun runNode_parallelItemFailsThenCancelledFlushingAfterPause_replaysQueuedOutput() = runBlocking {
    // Arrange: `a` fails attempt 1, assigns output, pauses via raiseOnWait, cancels on flush.
    withTimeout(10.seconds) {
      var aRuns = 0
      var bRuns = 0
      val bErrorInPlugin = CompletableDeferred<Unit>()
      val aReadyToFlush = CompletableDeferred<Unit>()
      val plugin =
        object : Plugin {
          override val name: String = "gate_flush_after_pause"

          override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
            if (event.errorCode != null && event.nodeInfo?.path?.endsWith("/worker@2") == true) {
              bErrorInPlugin.complete(Unit)
              aReadyToFlush.await()
              repeat(5) { yield() }
            } else if (event.output == "a_done") {
              repeat(5) { yield() }
            }
            return event
          }
        }
      val worker =
        object : Node {
          override val name: String = "worker"
          override val rerunOnResume: Boolean = true

          override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
            if (nodeInput == "a") {
              if (++aRuns == 1) throw TestNodeException("a fails attempt 1")
              context.output = "a_done"
              bErrorInPlugin.await()
              aReadyToFlush.complete(Unit)
              context.runNode(WaitingChild("waiter"), raiseOnWait = true)
            } else {
              bRuns++
              if (bRuns == 1) awaitCancellation()
              if (bRuns == 2) throw TestNodeException("b fails attempt 2")
              emit("b_done")
            }
          }
        }
      val driver =
        Dispatcher(
          "driver",
          parallelNode(worker),
          childInput = listOf("a", "b"),
          config = retrying(maxAttempts = 3),
        )
      val session =
        runAppSession(Workflow("wf", listOf(Edge(Start, driver))), plugins = listOf(plugin))

      assertEquals(listOf(2, 3), listOf(aRuns, bRuns))
      assertEquals(1, session.events.count { it.output == "a_done" })
      assertEquals(listOf("a_done", "b_done"), session.outputAt("wf@1/driver@1"))
    }
  }

  @Test
  fun intercept_staticNodeWithTransferAndFailedThisTurn_clearsTransferToAgent() {
    val events =
      listOf(
        Event(
          author = "step",
          invocationId = "inv",
          nodeInfo = NodeInfo(path = "wf@1/step@1"),
          actions = EventActions(transferToAgent = "peer"),
        )
      )
    val recovered = ResumeScan.scan(events, basePath = "wf@1", invocationId = "inv")["step@1"]

    val interception =
      ResumeScan.intercept(StubNode("step"), recovered, dynamic = false, failedThisTurn = true)

    assertTrue(interception.shouldRun)
    assertNull(interception.transferToAgent)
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
  fun runNode_fromToolCallParallelNodeWithAnItemWithoutOutput_returnsNullForIt() {
    // Arrange: item 2 returns null, which is no output.
    val worker =
      parallelNode<Long, String?>("worker", waitForOutput = true) { _, item ->
        if (item == 2L) null else "done-$item"
      }
    val tool = childRunningTool { context -> context.runNode(worker, listOf(1L, 2L)) }

    // Act
    val session = runNodeAsApp(toolCallingAgent(tool, "fc_1"))

    // Assert
    assertEquals(mapOf("result" to listOf("done-1", null)), session.singleFunctionResponse())
  }

  @Test
  fun runNode_fromToolCallParallelNodeOfATaskThatAsks_failsTheRun() {
    // Arrange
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
    val tool = childRunningTool { context -> context.runNode(parallelNode(task)) }

    // Act
    val error =
      assertFailsWith<IllegalStateException> { runNodeAsApp(toolCallingAgent(tool, "fc_1")) }

    // Assert: as for the task run on its own.
    assertContains(error.message!!, "cannot pause yet")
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
  fun runNode_fromToolCallOfLiveClassicRoot_failsAskingForTheNodePath() {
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
          rootAgent = LlmAgent(name = "agent", model = model, tools = listOf(tool)),
        )
      )

    // Act
    val unused = runBlocking {
      withTimeout(10.seconds) { runner.runLive("u", "s", LiveRequestQueue()).toList() }
    }

    // Assert
    assertContains(error?.message.orEmpty(), "App(rootNode = agent)")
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
  fun runNode_fromToolCallWorkflowStepHandsOffOutOfTheWorkflow_failsTheCall() {
    // Arrange: a step of the tool's workflow hands off to the calling agent, outside the workflow.
    var rootModelCalls = 0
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
    var thrown: DynamicNodeFailedException? = null
    val tool = childRunningTool { context ->
      try {
        context.runNode(inner)
      } catch (e: DynamicNodeFailedException) {
        thrown = e
        "caught"
      }
    }
    val root =
      LlmAgent(
        name = "root",
        model =
          DummyModel("root_model") {
            rootModelCalls++
            if (rootModelCalls == 1) flowOf(modelFunctionCallResponse("run_child", id = "fc_1"))
            else flowOf(LlmResponse(content = modelMessage("Done.")))
          },
        tools = listOf(tool),
        subAgents = listOf(step),
      )

    // Act
    val session = runNodeAsApp(root)

    // Assert: the calling agent doesn't run again inside its own tool call.
    assertEquals(2, rootModelCalls)
    assertContains(thrown?.error?.message.orEmpty(), "cannot follow handoffs out of it yet")
    assertEquals(
      mapOf("result" to "caught"),
      session.events.flatMap { it.functionResponses() }.single { it.name == "run_child" }.response,
    )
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
  fun runNode_fromToolCallInRetriedWorkflowChildRequestsTransfer_failsWithoutRetry() {
    // Arrange: as with a pause, a retrying workflow must not run the child again.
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
    assertEquals(1, childModelCalls)
    assertFalse(helperRan)
    assertIs<IllegalStateException>(run.failure)
    assertContains(run.failure.message.orEmpty(), "cannot follow handoffs yet")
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

  private fun Session.singleFunctionResponse(): Map<String, Any?>? =
    events.single { it.functionResponses().isNotEmpty() }.functionResponses().single().response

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

  /** Returns a model that serves each handler in turn, repeating the last one. */
  private fun scriptedModel(vararg handlers: () -> Content): Model =
    object : Model {
      override val name: String = "scripted-model"
      private var calls = 0

      override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
        val handler = handlers.getOrElse(calls++) { handlers.last() }
        return flow { emit(LlmResponse(content = handler())) }
      }
    }

  private fun modelCalls(vararg calls: Pair<String, Map<String, Any?>>): Content =
    Content(Role.MODEL, calls.map { (name, args) -> Part(functionCall = FunctionCall(name, args)) })

  /**
   * Runs [workflow] through [InMemoryRunner] inside an existing coroutine and returns the session.
   */
  private suspend fun runAppSession(
    workflow: Workflow,
    plugins: List<Plugin> = emptyList(),
  ): Session {
    val runner =
      InMemoryRunner(app = App(appName = "workflow_app", rootNode = workflow, plugins = plugins))
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go")).toList()
    return checkNotNull(
      runner.sessionService.getSession(SessionKey("workflow_app", "user", "session"))
    )
  }

  /** Retries up to [maxAttempts] times without delay, on any failure or only on [exceptions]. */
  private fun retrying(maxAttempts: Int, exceptions: List<String>? = null) =
    NodeConfig(
      RetryConfig(
        maxAttempts = maxAttempts,
        initialDelay = Duration.ZERO,
        jitter = 0.0,
        exceptions = exceptions,
      )
    )

  /** The output the node at [path] stored in this session. */
  private fun Session.outputAt(path: String): Any? =
    events.single { it.nodeInfo?.path == path && it.output != null }.output

  /** The distinct node paths containing [segment] that this session's events carry, in order. */
  private fun Session.pathsWith(segment: String): List<String> =
    events.mapNotNull { it.nodeInfo?.path }.filter { segment in it }.distinct()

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
