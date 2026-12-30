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

@file:OptIn(AdkJavaInteropApi::class, ExperimentalAuthApi::class)

package com.google.adk.kt.interop

import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.memory.MemoryEntry
import com.google.adk.kt.memory.MemoryService
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyMemoryService
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.signInResponseStateKey
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.CaptureInput
import com.google.adk.kt.workflow.Edge
import com.google.adk.kt.workflow.Emitter
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeBody
import com.google.adk.kt.workflow.NodeConfig
import com.google.adk.kt.workflow.NodeExecutionException
import com.google.adk.kt.workflow.NodeTimeoutException
import com.google.adk.kt.workflow.OutputAssigner
import com.google.adk.kt.workflow.RequestInput
import com.google.adk.kt.workflow.RetryConfig
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.StubNode
import com.google.adk.kt.workflow.TestNodeException
import com.google.adk.kt.workflow.ThrowingNode
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.asNode
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.runNodeAsApp
import com.google.adk.kt.workflow.runWorkflow
import com.google.adk.kt.workflow.runWorkflowAsAppCatching
import com.google.adk.kt.workflow.toolCallingAgent
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.reactivestreams.Publisher

/** Publishes [future]'s value and unwraps its failure, as Reactor's `Mono.fromFuture` does. */
private fun fromFuture(future: CompletableFuture<Any?>): Publisher<Any> =
  AsyncJavaHelpers.asPublisher(flow { future.await()?.let { emit(it) } })

/**
 * Publishes [future]'s value and passes its failure on unchanged, as RxJava's
 * `Maybe.fromCompletionStage` does.
 */
private fun fromCompletionStage(future: CompletableFuture<Any?>): Publisher<Any> =
  AsyncJavaHelpers.asPublisher(
    flow {
      val value = suspendCancellableCoroutine { continuation ->
        future.whenComplete { result, error ->
          if (error == null) {
            continuation.resume(result)
          } else {
            continuation.resumeWithException(error)
          }
        }
      }
      value?.let { emit(it) }
    }
  )

/**
 * Publishes [future]'s value through a blocking `get()`, which wraps any failure in an
 * `ExecutionException` just as Reactor's `Mono.fromCallable(future::get)` does.
 */
@Suppress("GlobalCoroutineDispatchers")
private fun fromBlockingGet(future: CompletableFuture<Any?>): Publisher<Any> =
  AsyncJavaHelpers.asPublisher(
    flow { withContext(Dispatchers.IO) { future.get(5, TimeUnit.SECONDS) }?.let { emit(it) } }
  )

/** Runs [dispatch] on a view of its context and publishes the future's result with [publish]. */
private class JavaDispatcher(
  name: String,
  config: NodeConfig = NodeConfig(),
  rerunOnResume: Boolean = true,
  private val coroutineContext: CoroutineContext = EmptyCoroutineContext,
  private val publish: (CompletableFuture<Any?>) -> Publisher<Any> = ::fromFuture,
  private val dispatch: (InteropContextView) -> CompletableFuture<Any?>,
) : BasePublisherNode(name, rerunOnResume = rerunOnResume, config = config) {
  override fun runNodeJava(context: Context, nodeInput: Any?): Publisher<Any> =
    publish(dispatch(InteropContextView.of(context, coroutineContext)))
}

/**
 * A Java-style tool that runs [child] through a view of its context and answers with its output.
 */
private class JavaChildRunningTool(private val child: Node) :
  BaseFutureTool(name = "run_child", description = "Runs a child node.") {
  override fun declaration(): FunctionDeclaration? = null

  override fun runAsync(context: ToolContext, args: Map<String, Any?>): CompletableFuture<Any> =
    InteropContextView.of(context).runNode(child).thenApply { mapOf("result" to it) }
}

/** Like [JavaChildRunningTool], but blocks on the child with `get()`, which wraps its failure. */
private class BlockingJavaChildRunningTool(private val child: Node) :
  BaseFutureTool(name = "run_child", description = "Runs a child node.") {
  override fun declaration(): FunctionDeclaration? = null

  override fun runAsync(context: ToolContext, args: Map<String, Any?>): CompletableFuture<Any> =
    CompletableFuture.supplyAsync {
      mapOf("result" to InteropContextView.of(context).runNode(child).get(5, TimeUnit.SECONDS))
    }
}

/** Counts its runs and produces no output. */
private class SilentNode(override val name: String) : Node {
  var runs = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { runs++ }
}

/**
 * Records where it runs once it has suspended, then outputs that as `<coroutine name>@<thread>`.
 */
private class WhereNode(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    delay(10.milliseconds)
    // Coroutine debug mode appends " @<coroutine>" to the thread name.
    val thread = Thread.currentThread().name.substringBefore(" @")
    emit("${currentCoroutineContext()[CoroutineName]?.name}@$thread")
  }
}

/** Outputs the dispatcher it runs on. */
private class DispatcherNode(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(currentCoroutineContext()[ContinuationInterceptor].toString())
  }
}

/** Completes [started], then suspends until cancelled, which completes [cancelled]. */
private class HangingNode(override val name: String) : Node {
  val started = CompletableDeferred<Unit>()
  val cancelled = CompletableDeferred<Unit>()

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    started.complete(Unit)
    try {
      awaitCancellation()
    } finally {
      cancelled.complete(Unit)
    }
  }
}

/**
 * Completes [started] in [addSessionToMemory], suspends there until cancelled, and then completes
 * [cancelled].
 */
private class HangingMemoryService : MemoryService by DummyMemoryService() {
  val started = CompletableDeferred<Unit>()
  val cancelled = CompletableDeferred<Unit>()

  override suspend fun addSessionToMemory(session: Session) {
    started.complete(Unit)
    try {
      awaitCancellation()
    } finally {
      cancelled.complete(Unit)
    }
  }
}

/**
 * A Java-style tool that starts saving the session to memory and answers with the future [answer]
 * returns for that save.
 */
private class SessionSavingTool(
  private val answer: (save: CompletableFuture<Void?>) -> CompletableFuture<Any>
) : BaseFutureTool(name = "save_session", description = "Saves the session to memory.") {
  lateinit var save: CompletableFuture<Void?>

  override fun declaration(): FunctionDeclaration? = null

  override fun runAsync(context: ToolContext, args: Map<String, Any?>): CompletableFuture<Any> {
    save = InteropContextView.of(context).addSessionToMemory()
    return answer(save)
  }
}

/** A tool that blocks its thread on [child]'s run, as a synchronous Java tool method does. */
private class BlockingChildRunningTool(
  private val child: Node,
  private val awaitChild: (CompletableFuture<Any?>) -> Any? = { it.join() },
) : BaseTool(name = "run_child", description = "Runs a child node.") {
  override fun declaration(): FunctionDeclaration? = null

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
    mapOf("result" to awaitChild(InteropContextView.of(context).runNode(child)))
}

class InteropContextViewTest {

  @Test
  fun runNode_fromJavaToolOfNodeRootAgent_storesChildEventsBeforeTheResponse() {
    // Arrange
    val step1 = Emitter("step_1", "C")
    val inner =
      Workflow(
        name = "inner_wf",
        edges = listOf(Edge(Start, step1), Edge(step1, CaptureInput("step_2"))),
      )
    val agent = toolCallingAgent(JavaChildRunningTool(inner), "fc_1")

    // Act
    val session = runNodeAsApp(agent)

    // Assert
    val paths = session.events.map { it.nodeInfo?.path }
    val step2Index = paths.indexOf("agent@1/inner_wf@1/step_2@1")
    val responseIndex = session.events.indexOfFirst { it.functionResponses().isNotEmpty() }
    assertTrue(step2Index in 0..<responseIndex)
    assertEquals(
      mapOf("result" to mapOf("received" to "C")),
      session.events[responseIndex].functionResponses().single().response,
    )
  }

  @Test
  fun runNode_fromJavaToolOfToolNode_childAsksForInput_nodeWaitsThenOutputsTheAnswer() {
    // Arrange
    val child = Emitter("child", RequestInput(interruptId = "ask", message = "need input"))
    val runner =
      resumableRunner(
        Emitter("source", null),
        JavaChildRunningTool(child).asNode(),
        CaptureInput("reply"),
      )

    // Act
    val asked = runner.turn(userMessage("go"))
    val answered = runner.turn(answerTo("ask"))

    // Assert
    assertTrue(asked.none { it.errorCode != null })
    assertTrue(asked.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(
      mapOf("received" to mapOf("result" to mapOf("v" to 1L))),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun runNode_fromJavaToolOfRetriedToolNode_childFailsUnderGet_failsWithoutRetry() {
    // Arrange: `get()` wraps the child's failure, which must still skip the node's retry.
    var childRuns = 0
    val child =
      ThrowingNode("broken") {
        childRuns++
        TestNodeException("downstream 500")
      }
    val retry = RetryConfig(maxAttempts = 3, initialDelay = 0.milliseconds, jitter = 0.0)
    val source = Emitter("source", null)
    val toolNode = BlockingJavaChildRunningTool(child).asNode(config = NodeConfig(retry))
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, source), Edge(source, toolNode)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertEquals(1, childRuns)
    assertIs<TestNodeException>(run.failure)
  }

  @Test
  fun runNode_childOutputIsPublishedAsTheCallersOutput() {
    // Arrange
    val caller = JavaDispatcher("caller") { view -> view.runNode(CaptureInput("child"), "in") }

    // Act
    val outputs =
      runWorkflow(workflowOf(caller))
        .filter { it.output != null }
        .map { it.nodeInfo?.path to it.output }

    // Assert
    val childOutput = mapOf("received" to "in")
    assertEquals(
      listOf("wf@1/caller@1/child@1" to childOutput, "wf@1/caller@1" to childOutput),
      outputs,
    )
  }

  @Test
  fun runNode_childWithoutOutput_completesWithNull() {
    // Arrange
    val child = SilentNode("child")
    val caller = JavaDispatcher("caller") { view -> view.runNode(child) }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    assertEquals(1, child.runs)
    assertTrue(events.none { it.output != null })
  }

  @Test
  fun runNode_runIdAndUseSubBranch_reachTheChildsRun() {
    // Arrange
    val config = RunNodeConfig(runId = "custom", useSubBranch = true)
    val caller =
      JavaDispatcher("caller") { view -> view.runNode(CaptureInput("child"), "in", config) }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/caller@1/child@custom" }
    assertEquals(mapOf("received" to "in"), childEvent.output)
    assertEquals("child@custom", childEvent.branch)
  }

  @Test
  fun runNode_overrideBranchAndIsolationScope_reachTheChildsRun() {
    // Arrange
    val config = RunNodeConfig(overrideBranch = "elsewhere", overrideIsolationScope = "scope")
    val caller =
      JavaDispatcher("caller") { view -> view.runNode(Emitter("child", "C"), null, config) }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    val childEvent = events.single { it.nodeInfo?.path == "wf@1/caller@1/child@1" }
    assertEquals("elsewhere", childEvent.branch)
    assertEquals("scope", childEvent.isolationScope)
  }

  @Test
  fun runNode_useAsOutput_makesTheChildsOutputTheCallers() {
    // Arrange: the caller also publishes the child's output, which the delegation drops.
    val caller =
      JavaDispatcher("caller") { view ->
        view.runNode(Emitter("child", "C"), null, RunNodeConfig(useAsOutput = true))
      }
    val after = CaptureInput("after")

    // Act
    val events = runWorkflow(workflowOf(caller, after))

    // Assert
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null })
    assertEquals(
      mapOf("received" to "C"),
      events.single { it.nodeInfo?.path == "wf@1/after@1" }.output,
    )
  }

  @Test
  fun runNode_raiseOnWait_endsTheCallersRunWhenTheChildLeavesNoOutput() {
    // Arrange: without raiseOnWait, a null result would let the caller publish its fallback.
    val config = RunNodeConfig(raiseOnWait = true)
    val child = OutputAssigner("child", waitForOutput = true)
    val caller =
      JavaDispatcher("caller") { view ->
        view.runNode(child, null, config).thenApply { it ?: "fallback" }
      }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    assertTrue(events.none { it.output != null })
  }

  @Test
  fun runNode_runsOnDispatchersIoByDefault() {
    // Arrange
    val caller = JavaDispatcher("caller") { view -> view.runNode(DispatcherNode("child")) }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    assertEquals(
      "Dispatchers.IO",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun coroutineContext_givenToOf_reachesTheCall() {
    // Arrange
    val executor = Executors.newSingleThreadExecutor { Thread(it, "java-thread") }
    val events =
      executor.asCoroutineDispatcher().use { dispatcher ->
        val caller =
          JavaDispatcher("caller", coroutineContext = CoroutineName("java-call") + dispatcher) {
            view ->
            view.runNode(WhereNode("child"))
          }

        // Act
        runWorkflow(workflowOf(caller))
      }

    // Assert
    assertEquals(
      "java-call@java-thread",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_unawaitedCalls_takeRunIdsInCallOrder() {
    // Arrange: a held single-thread executor that runs queued calls newest first.
    val held = CountDownLatch(1)
    val executor = newestFirstExecutor()
    executor.execute { held.await() }
    val events =
      executor.asCoroutineDispatcher().use { dispatcher ->
        val caller =
          JavaDispatcher("caller", coroutineContext = dispatcher) { view ->
            val first = view.runNode(CaptureInput("child"), "x")
            val second = view.runNode(CaptureInput("child"), "y")
            held.countDown()
            first.thenCombine(second) { _, _ -> null }
          }

        // Act
        runWorkflow(workflowOf(caller))
      }

    // Assert
    assertEquals(
      mapOf<String?, Any?>(
        "wf@1/caller@1/child@1" to mapOf("received" to "x"),
        "wf@1/caller@1/child@2" to mapOf("received" to "y"),
      ),
      events
        .filter { it.output != null && it.nodeInfo?.path != "wf@1/caller@1" }
        .associate { it.nodeInfo?.path to it.output },
    )
  }

  @Test
  fun emit_fromAKotlinNodeBody_failsAndNamesTheSuspendingEmit() {
    // Arrange
    val count =
      node<Any?, Int>("count") { context, _ ->
        InteropContextView.of(context).emit(Content.fromText(Role.MODEL, "counting"))
        3
      }

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflowOf(count)) }

    // Assert
    assertContains(error.message.orEmpty(), "A Kotlin node body calls its suspending emit")
  }

  @Test
  fun runNodeBlocking_fromAKotlinNodeBody_failsAndNamesTheSuspendingRunNode() {
    // Arrange
    val caller =
      node<Any?, Any?>("caller", rerunOnResume = true) { context, _ ->
        InteropContextView.of(context).runNodeBlocking(StubNode("child", "C"), null)
      }

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflowOf(caller)) }

    // Assert
    assertContains(error.message.orEmpty(), "A Kotlin node body calls the suspending runNode")
  }

  @Test
  fun runNode_callerWithoutRerunOnResume_failsTheRun() {
    // Arrange
    val caller =
      JavaDispatcher("caller", rerunOnResume = false) { view ->
        view.runNode(StubNode("child", "C"))
      }

    // Act
    val error = assertFailsWith<IllegalStateException> { runWorkflow(workflowOf(caller)) }

    // Assert
    assertContains(error.message!!, "must set rerunOnResume = true")
  }

  @Test
  fun runNode_childFails_failsTheRunWithTheChildsError() {
    // Arrange
    val child = ThrowingNode("child") { NodeExecutionException("child boom") }
    val caller = JavaDispatcher("caller") { view -> view.runNode(child) }
    val events = mutableListOf<Event>()

    // Act
    val error =
      assertFailsWith<NodeExecutionException> {
        runBlocking {
          workflowOf(caller).runAsync(testInvocationContext()).collect { events.add(it) }
        }
      }

    // Assert: the failure crosses the future unchanged, so only the child reports it.
    assertContains(error.message!!, "child boom")
    assertEquals(
      listOf("wf@1/caller@1/child@1"),
      events.filter { it.errorCode != null }.map { it.nodeInfo?.path },
    )
  }

  @Test
  fun runNode_childAsksForInput_callerWaitsThenPublishesTheAnswer() {
    // Arrange
    val child = Emitter("child", RequestInput(interruptId = "ask", message = "need input"))
    val caller = JavaDispatcher("caller") { view -> view.runNode(child) }
    val runner = resumableRunner(caller, CaptureInput("reply"))

    // Act
    val asked = runner.turn(userMessage("go"))
    val answered = runner.turn(answerTo("ask"))

    // Assert
    assertTrue(asked.any { event -> event.functionCalls().any { it.id == "ask" } })
    assertTrue(asked.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(
      mapOf("received" to mapOf("v" to 1L)),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun runNode_pauseWrappedByAComposedFuture_stillMakesTheCallerWait() {
    // Arrange: thenApply wraps the pause in a CompletionException, which RxJava passes on as is.
    val child = Emitter("child", RequestInput(interruptId = "ask", message = "need input"))
    val caller =
      JavaDispatcher("caller", publish = ::fromCompletionStage) { view ->
        view.runNode(child).thenApply { it }
      }
    val runner = resumableRunner(caller, CaptureInput("reply"))

    // Act
    val asked = runner.turn(userMessage("go"))
    val answered = runner.turn(answerTo("ask"))

    // Assert
    assertTrue(asked.none { it.errorCode != null })
    assertEquals(
      mapOf("received" to mapOf("v" to 1L)),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun runNode_pauseWrappedInAnExecutionException_stillMakesTheCallerWait() {
    // Arrange
    val child = Emitter("child", RequestInput(interruptId = "ask", message = "need input"))
    val caller =
      JavaDispatcher("caller", publish = ::fromBlockingGet) { view -> view.runNode(child) }
    val runner = resumableRunner(caller, CaptureInput("reply"))

    // Act
    val asked = runner.turn(userMessage("go"))
    val answered = runner.turn(answerTo("ask"))

    // Assert
    assertTrue(asked.none { it.errorCode != null })
    assertEquals(
      mapOf("received" to mapOf("v" to 1L)),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun runNode_childFailureWrappedByAComposedFuture_failsTheRunWithTheChildsError() {
    // Arrange
    val child = ThrowingNode("child") { NodeExecutionException("child boom") }
    val caller =
      JavaDispatcher("caller", publish = ::fromCompletionStage) { view ->
        view.runNode(child).thenApply { it }
      }
    val events = mutableListOf<Event>()

    // Act
    val error =
      assertFailsWith<NodeExecutionException> {
        runBlocking {
          workflowOf(caller).runAsync(testInvocationContext()).collect { events.add(it) }
        }
      }

    // Assert: unwrapped, the failure stays the child's alone.
    assertContains(error.message!!, "child boom")
    assertEquals(
      listOf("wf@1/caller@1/child@1"),
      events.filter { it.errorCode != null }.map { it.nodeInfo?.path },
    )
  }

  @Test
  fun composedFutureFailure_failsTheCallerWithTheWrappedCause() {
    // Arrange: thenApply wraps the IOException in a CompletionException that RxJava passes on.
    val caller =
      JavaDispatcher("caller", publish = ::fromCompletionStage) { view ->
        view.getEvents().thenApply { throw IOException("disk full") }
      }
    val events = mutableListOf<Event>()

    // Act
    val error =
      assertFailsWith<IOException> {
        runBlocking {
          workflowOf(caller).runAsync(testInvocationContext()).collect { events.add(it) }
        }
      }

    // Assert: retry policies and the error event see the IOException, not its wrapper.
    assertEquals("disk full", error.message)
    assertEquals(listOf("IOException"), events.mapNotNull { it.errorCode })
  }

  @Test
  fun composedFutureCancellation_failsTheCallerInsteadOfCancellingIt() {
    // Arrange: thenApply wraps the cancellation in a CompletionException.
    val caller =
      JavaDispatcher("caller", publish = ::fromCompletionStage) { _ ->
        CompletableFuture<Any?>().apply { cancel(false) }.thenApply { it }
      }
    val events = mutableListOf<Event>()

    // Act
    val error =
      assertFailsWith<CompletionException> {
        runBlocking {
          workflowOf(caller).runAsync(testInvocationContext()).collect { events.add(it) }
        }
      }

    // Assert: the node fails with an error event instead of ending as canceled.
    assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is CancellationException })
    assertEquals(listOf("CompletionException"), events.mapNotNull { it.errorCode })
  }

  @Test
  fun cancelledFuture_failsTheCallerInsteadOfCancellingIt() {
    // Arrange: Mono.fromFuture rethrows the cancellation unwrapped.
    val caller = JavaDispatcher("caller") { _ -> CompletableFuture<Any?>().apply { cancel(false) } }
    val events = mutableListOf<Event>()

    // Act
    val error =
      assertFailsWith<CompletionException> {
        runBlocking {
          workflowOf(caller).runAsync(testInvocationContext()).collect { events.add(it) }
        }
      }

    // Assert: the node fails with an error event instead of ending as canceled.
    assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is CancellationException })
    assertEquals(listOf("CompletionException"), events.mapNotNull { it.errorCode })
  }

  @Test
  fun runNode_callerTimesOut_cancelsTheChild() {
    // Arrange
    val child = HangingNode("child")
    val caller =
      JavaDispatcher("caller", NodeConfig(timeout = 500.milliseconds)) { view ->
        view.runNode(child)
      }

    // Act
    assertFailsWith<NodeTimeoutException> { runWorkflow(workflowOf(caller)) }

    // Assert
    assertTrue(child.started.isCompleted)
    runBlocking { withTimeout(5.seconds) { child.cancelled.await() } }
  }

  @Test
  fun runNode_callerTimesOutWhileAComposedFutureWaits_cancelsTheChild() {
    // Arrange: fromCompletionStage only detaches, and thenApply hides the child's future anyway.
    val child = HangingNode("child")
    val caller =
      JavaDispatcher(
        "caller",
        NodeConfig(timeout = 500.milliseconds),
        publish = ::fromCompletionStage,
      ) { view ->
        view.runNode(child).thenApply { it }
      }

    // Act
    assertFailsWith<NodeTimeoutException> { runWorkflow(workflowOf(caller)) }

    // Assert
    assertTrue(child.started.isCompleted)
    runBlocking { withTimeout(5.seconds) { child.cancelled.await() } }
  }

  @Test
  fun runNode_childStillRunningWhenTheCallerFinishes_isCancelled() {
    // Arrange: the caller publishes without waiting for the child.
    val child = HangingNode("child")
    lateinit var childCall: CompletableFuture<Any?>
    val caller =
      JavaDispatcher("caller") { view ->
        childCall = view.runNode(child)
        CompletableFuture.completedFuture("done")
      }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    assertEquals(
      "done",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
    runBlocking { withTimeout(5.seconds) { child.cancelled.await() } }
    assertTrue(childCall.isCancelled)
  }

  @Test
  fun runNode_afterTheCallersRunEnded_doesNotStartTheChild() {
    // Arrange
    lateinit var lateView: InteropContextView
    val caller =
      JavaDispatcher("caller") { view ->
        lateView = view
        CompletableFuture.completedFuture("done")
      }
    val events = runWorkflow(workflowOf(caller))
    val child = HangingNode("child")

    // Act
    val call = lateView.runNode(child)

    // Assert
    assertEquals(
      "done",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
    assertTrue(call.isCancelled)
    assertFalse(child.started.isCompleted)
  }

  @Test
  fun runNode_fromJavaToolWhoseRunIsCancelled_cancelsTheChild(): Unit = runBlocking {
    // Arrange: thenApply hides the child's future from the tool call that awaits the result.
    val child = HangingNode("child")
    val agent = toolCallingAgent(JavaChildRunningTool(child), "fc_1")
    val runner = InMemoryRunner(App(appName = "app", rootNode = agent))
    val run = launch {
      runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
        .toList()
    }
    withTimeout(5.seconds) { child.started.await() }

    // Act
    run.cancelAndJoin()

    // Assert
    withTimeout(5.seconds) { child.cancelled.await() }
  }

  @Test
  fun runNode_fromJavaToolOnUnconfinedDispatcherWhoseRunIsCancelled_cancelsTheChild(): Unit =
    runBlocking {
      // Arrange: unconfined resume runs finally before deferred child-job cancellation propagates.
      val child = HangingNode("child")
      val agent = toolCallingAgent(JavaChildRunningTool(child), "fc_1")
      val runner = InMemoryRunner(App(appName = "app", rootNode = agent))
      val run =
        launch(Dispatchers.Unconfined) {
          runner
            .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
            .toList()
        }
      withTimeout(5.seconds) { child.started.await() }

      // Act
      run.cancelAndJoin()

      // Assert
      withTimeout(5.seconds) { child.cancelled.await() }
    }

  @Test
  fun runNode_fromJavaToolWhoseRunFails_cancelsTheChild() {
    // Arrange: a step beside the agent fails the run once the tool's child has started.
    val child = HangingNode("child")
    val agent = toolCallingAgent(JavaChildRunningTool(child), "fc_1")
    val failing =
      node<Any?, Unit>("failing") { _, _ ->
        child.started.await()
        throw TestNodeException("step failed")
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, agent), Edge(Start, failing)))

    // Act
    val run = runWorkflowAsAppCatching(workflow)

    // Assert
    assertIs<TestNodeException>(run.failure)
    runBlocking { withTimeout(5.seconds) { child.cancelled.await() } }
  }

  @Suppress("GlobalCoroutineDispatchers")
  @Test
  fun runNode_fromBlockingToolWhoseRunIsCancelled_cancelsTheChildAndEndsTheRun(): Unit =
    runBlocking {
      // Arrange: the tool blocks its thread in join() until the child ends.
      val child = HangingNode("child")
      val agent = toolCallingAgent(BlockingChildRunningTool(child), "fc_1")
      val runner = InMemoryRunner(App(appName = "app", rootNode = agent))
      // Not runBlocking's child, so a run stuck on the blocked thread fails the test, not hangs it.
      val run =
        CoroutineScope(Dispatchers.IO).launch {
          runner
            .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
            .toList()
        }
      withTimeout(5.seconds) { child.started.await() }

      // Act
      run.cancel()

      // Assert
      withTimeout(5.seconds) {
        child.cancelled.await()
        run.join()
      }
    }

  @Suppress("GlobalCoroutineDispatchers")
  @Test
  fun runNode_fromBlockingToolWithDerivedFutureWhoseRunIsCancelled_skipsErrorCallbacks(): Unit =
    runBlocking {
      // Arrange: thenApply().join() wraps the child's cancellation in CompletionException.
      val child = HangingNode("child")
      val tool = BlockingChildRunningTool(child) { it.thenApply { out -> "w:$out" }.join() }
      val seenError = AtomicReference<Throwable?>()
      val seenAfter = AtomicReference<Any?>()
      val model =
        DummyModel.createSequential(
          "model",
          listOf(
            modelFunctionCallResponse(tool.name, id = "fc_1"),
            LlmResponse(content = modelMessage("Done.")),
          ),
        )
      val agent =
        LlmAgent(
          name = "agent",
          model = model,
          tools = listOf(tool),
          onToolErrorCallbacks =
            listOf(
              OnToolErrorCallback { _, _, _, error ->
                seenError.set(error)
                CallbackChoice.Break(mapOf("recovered" to true))
              }
            ),
          afterToolCallbacks =
            listOf(
              AfterToolCallback { _, _, _, response ->
                seenAfter.set(response)
                response
              }
            ),
        )
      val runner = InMemoryRunner(App(appName = "app", rootNode = agent))
      val run =
        CoroutineScope(Dispatchers.IO).launch {
          runner
            .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
            .toList()
        }
      withTimeout(5.seconds) { child.started.await() }

      // Act
      run.cancel()

      // Assert
      withTimeout(5.seconds) {
        child.cancelled.await()
        run.join()
      }
      assertNull(seenError.get())
      assertNull(seenAfter.get())
    }

  @Suppress("GlobalCoroutineDispatchers")
  @Test
  fun runNode_fromBlockingToolThatRecoversFromCancellation_skipsAfterToolCallbacks(): Unit =
    runBlocking {
      // Arrange: exceptionally().join() turns the child's cancellation into a normal return.
      val child = HangingNode("child")
      val tool = BlockingChildRunningTool(child) { it.exceptionally { "fallback" }.join() }
      val seenAfter = AtomicReference<Any?>()
      val model =
        DummyModel.createSequential(
          "model",
          listOf(
            modelFunctionCallResponse(tool.name, id = "fc_1"),
            LlmResponse(content = modelMessage("Done.")),
          ),
        )
      val agent =
        LlmAgent(
          name = "agent",
          model = model,
          tools = listOf(tool),
          afterToolCallbacks =
            listOf(
              AfterToolCallback { _, _, _, response ->
                seenAfter.set(response)
                response
              }
            ),
        )
      val runner = InMemoryRunner(App(appName = "app", rootNode = agent))
      val run =
        CoroutineScope(Dispatchers.IO).launch {
          runner
            .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
            .toList()
        }
      withTimeout(5.seconds) { child.started.await() }

      // Act
      run.cancel()

      // Assert
      withTimeout(5.seconds) {
        child.cancelled.await()
        run.join()
      }
      assertNull(seenAfter.get())
    }

  @Suppress("GlobalCoroutineDispatchers")
  @Test
  fun call_fromBlockingToolInToolNodeThatTimesOut_failsWithNodeTimeoutException(): Unit =
    runBlocking {
      // Arrange
      val memoryService = HangingMemoryService()
      val tool =
        object : BaseTool("save_mem", "Saves memory.") {
          override fun declaration(): FunctionDeclaration? = null

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            InteropContextView.of(context).addSessionToMemory().thenApply { "ok" }.join()
            return mapOf("ok" to true)
          }
        }
      val toolNode = tool.asNode(config = NodeConfig(timeout = 200.milliseconds))
      val runner =
        InMemoryRunner(
          App(appName = "app", rootNode = workflowOf(toolNode)),
          memoryService = memoryService,
        )
      val failure = AtomicReference<Throwable?>()

      // Act
      val run =
        CoroutineScope(Dispatchers.IO).launch {
          failure.set(
            runCatching {
                runner
                  .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("{}"))
                  .toList()
              }
              .exceptionOrNull()
          )
        }

      // Assert
      withTimeout(5.seconds) {
        memoryService.cancelled.await()
        run.join()
      }
      assertIs<NodeTimeoutException>(failure.get())
    }

  @Test
  fun unawaitedCall_fromJavaTool_keepsRunningAfterTheRunEnds(): Unit = runBlocking {
    // Arrange
    val memoryService = HangingMemoryService()
    val tool = SessionSavingTool { CompletableFuture.completedFuture("saving") }
    val runner = InMemoryRunner(toolCallingAgent(tool, "fc_1"), memoryService = memoryService)

    // Act: the run ends although the save it started never does.
    val events =
      withTimeout(5.seconds) {
        runner
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
          .toList()
      }

    // Assert
    assertEquals(
      mapOf("result" to "saving"),
      events.flatMap { it.functionResponses() }.single().response,
    )
    assertFalse(tool.save.isDone)
    tool.save.cancel(false)
    withTimeout(5.seconds) { memoryService.cancelled.await() }
  }

  @Test
  fun call_fromLiveJavaToolWhoseRunIsCancelled_isCancelled(): Unit = runBlocking {
    // Arrange: thenApply hides the save's future from the live tool call that awaits the result.
    val memoryService = HangingMemoryService()
    val tool = SessionSavingTool { save -> save.thenApply { "saved" } }
    val model = DummyLiveModel(listOf(Respond(modelFunctionCallResponse(tool.name, id = "fc_1"))))
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(tool))
    val runner = InMemoryRunner(agent, memoryService = memoryService)
    val run = launch { runner.runLive("user", "session", LiveRequestQueue()).toList() }
    withTimeout(5.seconds) { memoryService.started.await() }

    // Act
    run.cancelAndJoin()

    // Assert
    withTimeout(5.seconds) { memoryService.cancelled.await() }
  }

  @Test
  fun unawaitedCall_fromLiveJavaToolWhoseOwnFutureIsCancelled_keepsRunning(): Unit = runBlocking {
    // Arrange: the cancelled answer fails only the call, which the live run answers with an error.
    val memoryService = HangingMemoryService()
    val tool = SessionSavingTool { CompletableFuture<Any>().apply { cancel(false) } }
    val answersTheCall = { sent: Any ->
      sent is ContentInput && sent.content.parts.any { it.functionResponse?.id == "fc_1" }
    }
    val model =
      DummyLiveModel(
        listOf(
          Respond(modelFunctionCallResponse(tool.name, id = "fc_1")),
          AwaitSent("the call's error answer", answersTheCall),
          Respond(LlmResponse(turnComplete = true)),
        )
      )
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(tool))
    val queue = LiveRequestQueue()

    // Act
    val unused =
      withTimeout(5.seconds) {
        InMemoryRunner(agent, memoryService = memoryService)
          .runLive("user", "session", queue)
          .onEach { if (it.turnComplete) queue.close() }
          .toList()
      }

    // Assert
    model.connections.single().assertAllWaitsMet()
    assertFalse(tool.save.isDone)
    tool.save.cancel(false)
    withTimeout(5.seconds) { memoryService.cancelled.await() }
  }

  @Test
  fun jobGivenToOf_cancelsTheCall(): Unit = runBlocking {
    // Arrange
    val memoryService = HangingMemoryService()
    val job = Job()
    val view =
      InteropContextView.of(Context(testInvocationContext(memoryService = memoryService)), job)
    val call = view.addSessionToMemory()

    // Act
    job.cancel()

    // Assert
    withTimeout(5.seconds) { memoryService.cancelled.await() }
    assertFailsWith<CancellationException> { call.await() }
  }

  @Test
  fun jobGivenToOf_insideJavaTool_overridesToolCallJob(): Unit = runBlocking {
    // Arrange
    val memoryService = HangingMemoryService()
    val customJob = Job()
    lateinit var save: CompletableFuture<Void?>
    val tool =
      object : BaseFutureTool(name = "save_session", description = "Saves the session to memory.") {
        override fun declaration(): FunctionDeclaration? = null

        override fun runAsync(
          context: ToolContext,
          args: Map<String, Any?>,
        ): CompletableFuture<Any> {
          save = InteropContextView.of(context, customJob).addSessionToMemory()
          return save.thenApply { "saved" }
        }
      }
    val runner = InMemoryRunner(toolCallingAgent(tool, "fc_1"), memoryService = memoryService)
    val run = launch {
      runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
        .toList()
    }
    withTimeout(5.seconds) { memoryService.started.await() }

    // Act
    run.cancelAndJoin()

    // Assert: cancelling the tool call does not cancel the call tied to customJob.
    assertFalse(save.isDone)
    assertFalse(memoryService.cancelled.isCompleted)
    customJob.cancel()
    withTimeout(5.seconds) { memoryService.cancelled.await() }
  }

  @Test
  fun failedCall_leavesTheJobGivenToOfActive() = runBlocking {
    // Arrange: without an artifact service, saving fails.
    val job = Job()
    val view = InteropContextView.of(Context(testInvocationContext()), job)

    // Act
    val result = view.saveArtifact("notes.txt", Part(text = "hello"))

    // Assert
    assertFailsWith<IllegalStateException> { result.await() }
    assertTrue(job.isActive)
  }

  @Test
  fun failedCall_leavesTheRunsOtherCallsRunning() {
    // Arrange: without an artifact service, the save fails before the child starts.
    val caller =
      JavaDispatcher("caller") { view ->
        val failedSave = view.saveArtifact("notes.txt", Part(text = "hello")).exceptionally { -1 }
        view.runNode(CaptureInput("child"), "in").thenCombine(failedSave) { output, _ -> output }
      }

    // Act
    val events = runWorkflow(workflowOf(caller))

    // Assert
    assertEquals(
      mapOf("received" to "in"),
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun artifactCalls_reachTheArtifactService() = runBlocking {
    // Arrange
    val context = Context(testInvocationContext(artifactService = InMemoryArtifactService()))
    val view = InteropContextView.of(context)

    // Act
    val version = view.saveArtifact("notes.txt", Part(text = "hello")).await()
    val names = view.listArtifacts().await()
    val loaded = view.loadArtifact("notes.txt").await()

    // Assert
    assertEquals(0, version)
    assertEquals(listOf("notes.txt"), names)
    assertEquals("hello", loaded?.text)
    assertEquals(mapOf("notes.txt" to 0), context.actions.artifactDelta.toMap())
  }

  @Test
  fun saveArtifact_withCustomMetadata_storesItWithTheVersion() = runBlocking {
    // Arrange
    val service = InMemoryArtifactService()
    val context = Context(testInvocationContext(artifactService = service))
    val view = InteropContextView.of(context)

    // Act
    val version =
      view.saveArtifact("notes.txt", Part(text = "hello"), mapOf("stage" to "draft")).await()

    // Assert
    assertEquals(0, version)
    assertEquals(
      mapOf("stage" to "draft"),
      service.getArtifactVersion(context.invocationContext.session.key, "notes.txt")?.customMetadata,
    )
    assertEquals(mapOf("notes.txt" to 0), context.actions.artifactDelta.toMap())
  }

  @Test
  fun loadArtifact_withVersion_loadsThatVersion() = runBlocking {
    // Arrange
    val view =
      InteropContextView.of(
        Context(testInvocationContext(artifactService = InMemoryArtifactService()))
      )
    val firstVersion = view.saveArtifact("notes.txt", Part(text = "first")).await()
    val latestVersion = view.saveArtifact("notes.txt", Part(text = "second")).await()

    // Act
    val loaded = view.loadArtifact("notes.txt", firstVersion).await()

    // Assert
    assertTrue(latestVersion > firstVersion)
    assertEquals("first", loaded?.text)
  }

  @Test
  fun saveArtifact_withoutArtifactService_failsTheFuture() {
    // Arrange
    val view = InteropContextView.of(Context(testInvocationContext()))

    // Act
    val result = view.saveArtifact("notes.txt", Part(text = "hello"))

    // Assert
    val error = assertFailsWith<IllegalStateException> { runBlocking { result.await() } }
    assertContains(error.message!!, "artifactService not configured")
  }

  @Test
  fun memoryCalls_reachTheMemoryService() = runBlocking {
    // Arrange
    val memoryService = DummyMemoryService()
    val view = InteropContextView.of(Context(testInvocationContext(memoryService = memoryService)))
    val event = Event(id = "e1", content = Content.fromText(Role.USER, "hi"))
    val eventsMetadata = mapOf("source" to "test")
    val memoryMetadata = mapOf("kind" to "fact")

    // Act
    view.addSessionToMemory().await()
    view.addEventsToMemory(listOf(event), eventsMetadata).await()
    view
      .addMemory(listOf(MemoryEntry(content = event.content!!, id = "m1")), memoryMetadata)
      .await()

    // Assert
    assertEquals(listOf("test_session_id"), memoryService.addedSessions.map { it.key.id })
    val eventsCall = memoryService.addedEvents.single()
    assertEquals(listOf("e1"), eventsCall.events.map { it.id })
    assertEquals("test_session_id", eventsCall.sessionId)
    assertEquals(eventsMetadata, eventsCall.customMetadata)
    val memoryCall = memoryService.addedMemories.single()
    assertEquals(listOf("m1"), memoryCall.memories.map { it.id })
    assertEquals(memoryMetadata, memoryCall.customMetadata)
  }

  @Test
  fun getEvents_returnsTheSessionsEvents() = runBlocking {
    // Arrange
    val event = Event(id = "e1", content = Content.fromText(Role.USER, "hi"))
    val session = testSession().copy(events = mutableListOf(event))
    val view = InteropContextView.of(Context(testInvocationContext(session = session)))

    // Act
    val events = view.getEvents().await()

    // Assert
    assertEquals(listOf("e1"), events.map { it.id })
  }

  @Test
  fun getEvents_forwardsBothFilters() = runBlocking {
    // Arrange: swapped flags would keep e2 and drop e3 instead.
    val current = Event(id = "e1", invocationId = "test-invocation-id", author = "agent")
    val earlier = Event(id = "e2", invocationId = "earlier", author = "agent")
    val elsewhere =
      Event(id = "e3", invocationId = "test-invocation-id", author = "agent", branch = "other")
    val session = testSession().copy(events = mutableListOf(current, earlier, elsewhere))
    val view = InteropContextView.of(Context(testInvocationContext(session = session)))

    // Act
    val events = view.getEvents(currentInvocation = true, currentBranch = false).await()

    // Assert
    assertEquals(listOf("e1", "e3"), events.map { it.id })
  }

  @Test
  fun getAuthResponse_completesWithTheCredentialOnceTheAppSendsItBack() = runBlocking {
    // Arrange
    val authConfig =
      AuthConfig(
        AuthScheme.ApiKey(name = "X-Key", location = AuthScheme.ApiKey.Location.HEADER),
        AuthCredential.ApiKey(Secret("sk-123")),
      )
    val context = Context(testInvocationContext())
    val view = InteropContextView.of(context)

    // Act
    val beforeResponse = view.getAuthResponse(authConfig).await()
    context.updateState(authConfig.signInResponseStateKey, "sk-response")
    val afterResponse = view.getAuthResponse(authConfig).await()

    // Assert
    assertNull(beforeResponse)
    assertEquals(AuthCredential.ApiKey(Secret("sk-response")), afterResponse)
  }

  @Test
  fun emit_hooksCapturedBeforeBodyReturned_rejectsCallsOnceBodyEnds() {
    // Arrange: a helper reads javaInteropHooks before the body returns, then calls emit after the
    // body's worker task finishes while the run's single thread stays blocked ahead of
    // invokeOnCompletion.
    val bodyFinished = CountDownLatch(1)
    val helperCalled = CountDownLatch(1)
    val runThreadUnblocked = AtomicBoolean(false)
    val helperFuture = AtomicReference<CompletableFuture<Void?>?>()
    val partialError = AtomicReference<Throwable?>()
    val storedError = AtomicReference<Throwable?>()
    val runThread = Executors.newSingleThreadExecutor()
    try {
      val bodyPool = Executors.newSingleThreadExecutor()
      try {
        val bodyExecutor = Executor { task ->
          bodyPool.execute {
            try {
              task.run()
            } finally {
              bodyFinished.countDown()
            }
          }
        }
        val late =
          node<Any?, String>("late") { _, _ -> "" }
            .toBuilder()
            .bodyDispatcher(bodyExecutor.asCoroutineDispatcher())
            .body(
              NodeBody { context, _ ->
                val hooks = checkNotNull(context.javaInteropHooks)
                runThread.execute {
                  try {
                    runThreadUnblocked.set(helperCalled.await(5, TimeUnit.SECONDS))
                  } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                  }
                }
                helperFuture.set(
                  CompletableFuture.runAsync {
                    try {
                      assertTrue(bodyFinished.await(5, TimeUnit.SECONDS))
                      partialError.set(
                        runCatching {
                            hooks.emit(
                              Event(partial = true, content = Content.fromText(Role.MODEL, "part"))
                            )
                          }
                          .exceptionOrNull()
                      )
                      storedError.set(
                        runCatching {
                            hooks.emit(Event(content = Content.fromText(Role.MODEL, "stored")))
                          }
                          .exceptionOrNull()
                      )
                    } finally {
                      helperCalled.countDown()
                    }
                  }
                )
                "out"
              }
            )
            .build()

        // Act
        val events = runBlocking {
          withTimeout(30.seconds) {
            withContext(runThread.asCoroutineDispatcher()) {
              val runner =
                InMemoryRunner(app = App(appName = "late_hooks_wf", rootNode = workflowOf(late)))
              runner
                .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
                .toList()
            }
          }
        }
        checkNotNull(helperFuture.get()).get(5, TimeUnit.SECONDS)

        // Assert: both partial and non-partial calls fail immediately from the closed emitter.
        assertTrue(runThreadUnblocked.get())
        assertContains(
          assertIs<IllegalStateException>(partialError.get()).message.orEmpty(),
          "after its Java FunctionNode body ended",
        )
        assertContains(
          assertIs<IllegalStateException>(storedError.get()).message.orEmpty(),
          "after its Java FunctionNode body ended",
        )
        assertTrue(events.none { it.content?.text() in setOf("part", "stored") })
      } finally {
        bodyPool.shutdownNow()
      }
    } finally {
      runThread.shutdownNow()
    }
  }

  @Test
  fun runNodeConfigToBuilder_keepsEveryProperty() {
    val config =
      RunNodeConfig(
        runId = "run",
        useAsOutput = true,
        useSubBranch = true,
        overrideBranch = "branch",
        overrideIsolationScope = "scope",
        raiseOnWait = true,
      )

    assertEquals(config.copy(), config.toBuilder().build())
  }

  @Test
  fun runNodeConfigBuilder_defaultsMatchTheConstructor() {
    assertEquals(RunNodeConfig(), RunNodeConfig.builder().build())
  }
}

/** A workflow named `wf` that runs [nodes] one after another. */
private fun workflowOf(vararg nodes: Node): Workflow =
  Workflow(
    name = "wf",
    edges = (listOf<Node>(Start) + nodes).zipWithNext { from, to -> Edge(from, to) },
  )

/** A runner for a resumable app whose root is [workflowOf] over [nodes]. */
private fun resumableRunner(vararg nodes: Node): InMemoryRunner =
  InMemoryRunner(
    App(
      appName = "app",
      rootNode = workflowOf(*nodes),
      resumabilityConfig = ResumabilityConfig(isResumable = true),
    )
  )

/** The user's answer to the [RequestInput] with [interruptId]. */
private fun answerTo(interruptId: String): Content =
  userFunctionResponse(RequestInput.FUNCTION_CALL_NAME, interruptId, mapOf("v" to 1L))

/** A single-thread executor that runs queued tasks newest first to expose order dependence. */
private fun newestFirstExecutor(): ThreadPoolExecutor =
  ThreadPoolExecutor(
    1,
    1,
    0,
    TimeUnit.MILLISECONDS,
    object : LinkedBlockingDeque<Runnable>() {
      override fun offer(task: Runnable): Boolean = offerFirst(task)
    },
  )

private fun InMemoryRunner.turn(message: Content): List<Event> = runBlocking {
  runAsync(userId = "user", sessionId = "session", newMessage = message).toList()
}
