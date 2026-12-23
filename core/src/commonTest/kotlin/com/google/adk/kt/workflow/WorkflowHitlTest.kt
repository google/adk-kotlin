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

@file:OptIn(FrameworkInternalApi::class)

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Asks the user for input, which suspends the graph. */
private class Ask(override val name: String, private val request: RequestInput) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(request) }
}

/** Emits a value and then, in the same activation, asks for input. */
private class EmitThenAsk(
  override val name: String,
  private val premature: Any?,
  private val request: RequestInput,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(premature)
    emit(request)
  }
}

/** Pauses on a long-running call that is not a request for input, the way a tool interrupt does. */
private class LongRunningAsk(override val name: String, private val interruptId: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(
      Event(
        content =
          Content(
            role = Role.MODEL,
            parts = listOf(Part(functionCall = FunctionCall(name = "approve", id = interruptId))),
          ),
        longRunningToolIds = setOf(interruptId),
      )
    )
  }
}

/** Dispatches [child] dynamically via [Context.runNode] and emits whatever it returns. */
private class DispatchAsk(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(context.runNode(child, runId = "c"))
  }
}

/** Emits a fixed value and counts the times it actually ran, so a replay is observable. */
private class RunCountingEmitter(
  override val name: String,
  private val value: Any?,
  override val rerunOnResume: Boolean = false,
) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    emit(value)
  }
}

/**
 * Selects [route] without emitting an output, counting its runs so a route replay is observable.
 */
private class RunCountingRouter(override val name: String, private val route: Route) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    context.routes = listOf(route)
  }
}

/** Dispatches [first] and then [second], and emits both results. */
private class DispatchPair(
  override val name: String,
  private val first: Node,
  private val second: Node,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val a = context.runNode(first, runId = "a")
    val b = context.runNode(second, runId = "b")
    emit(listOf(a, b))
  }
}

/** Delegates its output to [child]; a node that delegates produces no output of its own. */
private class DelegateToChild(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.runNode(child, runId = "c", useAsOutput = true)
  }
}

/** Emits the answers it resumed with, or dispatches [child] while it has none. */
private class ReportsResumeInputs(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    if (context.resumeInputs.isEmpty()) emit(context.runNode(child, runId = "c"))
    else emit(mapOf("resumed" to context.resumeInputs))
  }
}

/**
 * Asks for input on item 2 once items 1 and 3 have finished, and echoes any other item, counting
 * runs per item.
 */
private class AsksOnSecondItem(override val name: String) : Node {
  val runsByItem = mutableMapOf<Any?, Int>()
  private val othersFinished = mapOf(1L to CompletableDeferred<Unit>(), 3L to CompletableDeferred())

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runsByItem[nodeInput] = (runsByItem[nodeInput] ?: 0) + 1
    if (nodeInput == 2L) {
      othersFinished.values.awaitAll()
      emit(RequestInput(interruptId = "ask_2", message = "item 2?"))
    } else {
      emit("done-$nodeInput")
      othersFinished[nodeInput]?.complete(Unit)
    }
  }
}

/** Asks for input on each item in [asking] and echoes any other item, counting runs per item. */
private class AsksOnItems(override val name: String, private val asking: Set<Long>) : Node {
  val runsByItem = mutableMapOf<Any?, Int>()

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runsByItem[nodeInput] = (runsByItem[nodeInput] ?: 0) + 1
    if (nodeInput in asking) emit(RequestInput(interruptId = "ask_$nodeInput", message = "?"))
    else emit("done-$nodeInput")
  }
}

/**
 * A task agent that asks `Which one for <item>?` on each item in [asking] until the user answers
 * `more`, and finishes every other item with `done-<item>`. [calls] records the item of each model
 * call.
 */
private fun itemTask(calls: MutableList<String>, vararg asking: String) =
  LlmAgent(
    name = "worker",
    model =
      DummyModel("item_task") { request ->
        val texts = request.contents.map { it.text() }
        val item = texts.first { it in setOf("1", "2", "3") }
        calls += item
        flowOf(
          if (item in asking && "more" !in texts) {
            LlmResponse(content = modelMessage("Which one for $item?"))
          } else modelFunctionCallResponse("finish_task", mapOf("result" to "done-$item"))
        )
      },
    mode = AgentMode.TASK,
  )

/** Dispatches [child] concurrently once per input item and emits the results in input order. */
private class DispatchEachConcurrently(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val items = nodeInput as List<*>
    val outputs = coroutineScope {
      items.map { item -> async { context.runNode(child, item, runId = "item$item") } }.awaitAll()
    }
    emit(outputs)
  }
}

/** Fails its first attempt and asks for input on its retry, counting its runs. */
private class FailsOnceThenAsks(override val name: String) : Node {
  var runs = 0
    private set

  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (context.attemptCount == 1) throw TestNodeException("first attempt")
    emit(RequestInput(interruptId = "ask_1", message = "need input"))
  }
}

/** Asks for input until answered, then only writes state, counting its runs. */
private class AsksThenWritesState(override val name: String, private val interruptId: String) :
  Node {
  var runs = 0
    private set

  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (context.resumeInputs.isEmpty()) emit(RequestInput(interruptId = interruptId))
    else context.updateState(name, "done")
  }
}

/** Writes a state key and emits no output, counting its runs. */
private class WritesStateOnly(override val name: String) : Node {
  var runs = 0
    private set

  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    context.updateState(name, "done")
  }
}

/** Records each input it runs on, asking for input under [interruptId] until it gets an answer. */
private class RecordsInputThenAsks(override val name: String, private val interruptId: String) :
  Node {
  val inputs = mutableListOf<Any?>()

  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    inputs += nodeInput
    if (context.resumeInputs.isEmpty()) emit(RequestInput(interruptId = interruptId))
    else emit("done")
  }
}

@Serializable private data class HitlProfile(val id: String, val age: Int)

/** Answers with a model-style message whose content is its output. */
private class MessageOutput(
  override val name: String,
  private val text: String,
  override val outputSchema: Schema? = null,
  private val thought: Boolean? = null,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(
      Event(
        content = Content(role = Role.MODEL, parts = listOf(Part(text = text, thought = thought))),
        nodeInfo = NodeInfo(messageAsOutput = true),
      )
    )
  }
}

/** An agent whose message is its output, which is not an [LlmAgent]. */
private class MessageAgent(name: String, private val text: String) : BaseAgent(name = name) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
    emit(
      Event(
        author = name,
        invocationId = context.invocationId,
        content = modelMessage(text),
        nodeInfo = NodeInfo(messageAsOutput = true),
      )
    )
  }
}

/**
 * An agent that pauses on a long-running call and hands off to its sub-agent `other` in the same
 * event.
 */
private class TransferAfterInterrupt(name: String) :
  BaseAgent(name = name, subAgents = listOf(DummyAgent("other"))) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
    emit(
      Event(
        author = name,
        content =
          Content(
            role = Role.MODEL,
            parts = listOf(Part(functionCall = FunctionCall(name = "approve", id = "t_1"))),
          ),
        longRunningToolIds = setOf("t_1"),
        actions = EventActions(transferToAgent = "other"),
      )
    )
  }
}

/**
 * Echoes its input, declaring an integer `count`, so a caller's input is validated before it runs.
 */
private class CountEcho(override val name: String) : Node {
  override val inputSchema: Schema =
    Schema(
      type = Type.OBJECT,
      properties = mapOf("count" to Schema(type = Type.INTEGER)),
      required = listOf("count"),
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(nodeInput) }
}

/** Dispatches [child] with a fixed [input] and emits what it returns. */
private class DispatchWithInput(
  override val name: String,
  private val child: Node,
  private val input: Any?,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(context.runNode(child, nodeInput = input))
  }
}

/** Runs [child] under a numeric run ID through the internal API, then fails its first attempt. */
private class DispatchNumberedThenFailOnce(override val name: String, private val child: Node) :
  Node {
  override val rerunOnResume: Boolean = true
  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.runNodeUnchecked(child, runId = "1")
    if (context.attemptCount == 1) throw TestNodeException("first attempt")
    emit("done")
  }
}

/** Runs [child] under run ID `s` with a short timeout while a second call waits on that run. */
private class AbandonsASharedRun(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val outcomes = coroutineScope {
      val first = async {
        withTimeoutOrNull(100.milliseconds) { context.runNode(child, runId = "s") } ?: "timed out"
      }
      val second = async {
        withTimeoutOrNull(5.seconds) { context.runNode(child, runId = "s") } ?: "hung"
      }
      listOf(first.await(), second.await())
    }
    emit(outcomes)
  }
}

/** Emits a progress event and stalls on its first run, counting runs; later runs emit an output. */
private class ReportsProgressThenStallsOnFirstRun(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) {
      emit(Event(content = Content(role = Role.MODEL, parts = listOf(Part(text = "working")))))
      awaitCancellation()
    }
    emit("$name done")
  }
}

/** Emits a progress event and fails on its first run, counting runs; later runs emit [value]. */
private class ReportsProgressThenFailsFirstRun(override val name: String, private val value: Any?) :
  Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) {
      emit(Event(content = Content(role = Role.MODEL, parts = listOf(Part(text = "working")))))
      yield()
      throw TestNodeException("first run fails")
    }
    if (value != null) emit(value)
  }
}

/** Emits a progress event, then swallows the cancellation of its first run; later runs emit. */
private class ReportsProgressThenSwallowsCancellationOnFirstRun(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) {
      emit(Event(content = Content(role = Role.MODEL, parts = listOf(Part(text = "working")))))
      try {
        awaitCancellation()
      } catch (e: Exception) {}
      return@flow
    }
    emit("$name done")
  }
}

/** Emits a progress event and stalls on its first run; later runs finish without output. */
private class StallsOnceThenFinishesWithoutOutput(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) {
      emit(Event(content = Content(role = Role.MODEL, parts = listOf(Part(text = "working")))))
      awaitCancellation()
    }
  }
}

/** Fails on its first two runs, the second after a delay, and finishes without output after. */
private class FailsTwiceSecondAfterADelay(override val name: String) : Node {
  private var runs = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    yield()
    if (runs == 2) delay(100.milliseconds)
    if (runs <= 2) throw TestNodeException("run $runs fails")
  }
}

/** Calls [child] twice under run ID `s`, with both calls under one short timeout. */
private class CancelsBothCallsOfASharedRun(override val name: String, private val child: Node) :
  Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val outputs =
      withTimeoutOrNull(100.milliseconds) {
        coroutineScope { List(2) { async { context.runNode(child, runId = "s") } }.awaitAll() }
      }
    emit(outputs ?: "timed out")
  }
}

/** Suspends once and fails on its first run; later runs finish without output. */
private class YieldsThenFailsFirstRun(override val name: String) : Node {
  private var runs = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    yield()
    if (runs == 1) throw TestNodeException("first run fails")
  }
}

/** Runs a named and an anonymous child, then fails on its first attempt only; retries once. */
private class DispatchThenFailOnce(
  override val name: String,
  private val named: Node,
  private val anonymous: Node,
) : Node {
  override val rerunOnResume: Boolean = true
  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val a = context.runNode(named, runId = "n")
    val b = context.runNode(anonymous)
    if (context.attemptCount == 1) throw TestNodeException("first attempt")
    emit(listOf(a, b))
  }
}

/** Dispatches [child] as `n`, then fails the first time it ever runs, so only a retry succeeds. */
private class DispatchThenFailFirstRun(override val name: String, private val child: Node) : Node {
  private var runs = 0

  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    val result = context.runNode(child, runId = "n")
    if (runs == 1) throw TestNodeException("first run fails")
    emit(result)
  }
}

/** Waits until cancelled on its first run and emits on any later one, counting its runs. */
private class StallsOnFirstRun(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) awaitCancellation()
    emit("$name done")
  }
}

/** Swallows the cancellation of its first run and returns without output, counting its runs. */
private class SwallowsCancellationOnFirstRun(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) {
      try {
        awaitCancellation()
      } catch (e: Exception) {}
      return@flow
    }
    emit("$name done")
  }
}

/** Suspends once and then fails, counting its runs, so a concurrent caller waits on a failure. */
private class YieldsThenFails(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    yield()
    throw TestNodeException("failed")
  }
}

/** Dispatches [child] twice at once under run ID `f` and emits whether each call failed. */
private class DispatchSameRunIdConcurrentlyCatching(
  override val name: String,
  private val child: Node,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val failed = coroutineScope {
      List(2) {
          async {
            try {
              context.runNode(child, runId = "f")
              false
            } catch (e: DynamicNodeFailedException) {
              true
            }
          }
        }
        .awaitAll()
    }
    emit(failed)
  }
}

/** Fails the first time it ever runs and succeeds after, so a retry of its workflow recovers. */
private class FailsFirstRun(override val name: String) : Node {
  private var runs = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) throw TestNodeException("first run fails")
    emit("recovered")
  }
}

/** Asks for input under a fresh interrupt ID on each run, counting its runs. */
private class AsksUnderFreshId(override val name: String) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    emit(RequestInput(message = "?"))
  }
}

/** Asks for input on every run, under an interrupt id naming the run id. */
private class AsksEveryRun(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(RequestInput(interruptId = "${name}_${context.runId}", message = "?"))
  }
}

/** Routes along its `yes` edge on its first run only, so a loop through it goes round once. */
private class LoopsBackOnce(override val name: String) : Node {
  private var runs = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) context.routes = listOf(yes())
  }
}

/** Dispatches [child] twice without naming either run, and emits both results. */
private class DispatchTwice(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(listOf(context.runNode(child), context.runNode(child)))
  }
}

/** Suspends once, then asks for input under [interruptId], counting its runs. */
private class YieldsThenAsks(
  override val name: String,
  private val interruptId: String,
  override val waitForOutput: Boolean = false,
) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    yield()
    emit(RequestInput(interruptId = interruptId, message = "?"))
  }
}

/** Dispatches [child] twice in sequence under run ID `a`, catching the first call's interrupt. */
private class RedispatchAfterInterrupt(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  @Suppress("SwallowedException") // The second call must raise the same interrupt again.
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    try {
      context.runNode(child, runId = "a")
    } catch (t: Throwable) {}
    emit(context.runNode(child, runId = "a"))
  }
}

/** Suspends once before emitting [value], counting its runs, so a concurrent caller overlaps it. */
private class YieldsThenEmits(override val name: String, private val value: Any?) : Node {
  var runs = 0
    private set

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    yield()
    emit(value)
  }
}

/** Dispatches [child] twice at once under the same explicit [runId] and emits both results. */
private class DispatchSameRunIdConcurrently(
  override val name: String,
  private val child: Node,
  private val runId: String,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val results = coroutineScope {
      List(2) { async { context.runNode(child, runId = runId) } }.awaitAll()
    }
    emit(results)
  }
}

/** Dispatches [child] twice at once under one run ID, delegating its output on the second call. */
private class DispatchThenDelegateConcurrently(override val name: String, private val child: Node) :
  Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    coroutineScope {
      val first = async { context.runNode(child, runId = "f") }
      val second = async { context.runNode(child, runId = "f", useAsOutput = true) }
      awaitAll(first, second)
    }
  }
}

/** Calls [child] under run ID `f`, catches its failure, then calls it again under the same ID. */
private class RetriesAFailedChild(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    try {
      context.runNode(child, runId = "f")
    } catch (e: DynamicNodeFailedException) {}
    emit(context.runNode(child, runId = "f"))
  }
}

/** Waits for output, producing none on its first run and [value] on later runs. */
private class EmitsFromItsSecondRun(override val name: String, private val value: Any?) : Node {
  var runs = 0
    private set

  override val waitForOutput: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs > 1) emit(value)
  }
}

/** Calls [child] twice in sequence under run ID `w` and emits both results. */
private class CallsTwice(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(listOf(context.runNode(child, runId = "w"), context.runNode(child, runId = "w")))
  }
}

/** Delegates its output to [child] under run ID `c`, then dispatches [ask], counting its runs. */
private class DelegateThenDispatch(
  override val name: String,
  private val child: Node,
  private val ask: Node,
) : Node {
  var runs = 0
    private set

  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    context.runNode(child, runId = "c", useAsOutput = true)
    context.runNode(ask, runId = "a")
  }
}

/** Waits for an output but only selects a route, counting its runs. */
private class RoutesWithoutOutput(override val name: String) : Node {
  var runs = 0
    private set

  override val waitForOutput: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    context.routes = listOf(yes())
  }
}

/** Records the user content of each run, and asks under [interruptId] until it has an answer. */
private class RecordsUserContentThenAsks(
  override val name: String,
  private val interruptId: String,
) : Node {
  val userContents = mutableListOf<Content?>()

  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    userContents += context.userContent
    if (context.resumeInputs.isEmpty()) emit(RequestInput(interruptId = interruptId))
    else emit("done")
  }
}

/** Dispatches [child] under run ID `s`, with a short timeout and one retry. */
private class DispatchWithTimeout(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true
  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0),
      timeout = 1.seconds,
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(context.runNode(child, runId = "s"))
  }
}

/** Emits [value], counting its runs atomically so runs on different threads all count. */
@OptIn(ExperimentalAtomicApi::class)
private class AtomicCountingEmitter(override val name: String, private val value: Any?) : Node {
  val runs = AtomicInt(0)

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val unused = runs.addAndFetch(1)
    emit(value)
  }
}

/** Dispatches [child] from [calls] threads at once under the same explicit [runId]. */
private class DispatchSameRunIdInParallel(
  override val name: String,
  private val child: Node,
  private val runId: String,
  private val calls: Int,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val results = coroutineScope {
      List(calls) { async(Dispatchers.Default) { context.runNode(child, runId = runId) } }
        .awaitAll()
    }
    emit(results)
  }
}

/** Dispatches [child] twice under the same explicit [runId] in one activation. */
private class DispatchSameRunIdTwice(
  override val name: String,
  private val child: Node,
  private val runId: String,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val first = context.runNode(child, runId = runId)
    val second = context.runNode(child, runId = runId)
    emit(listOf(first, second))
  }
}

/**
 * Delegates its output to [child] (`useAsOutput = true`) and fails on its first attempt after
 * [child] emits, then succeeds on its retry attempt.
 */
private class DelegateThenFailOnce(override val name: String, private val child: Node) : Node {
  var runs = 0
    private set

  override val rerunOnResume: Boolean = true
  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    context.runNode(child, runId = "c", useAsOutput = true)
    if (context.attemptCount == 1) throw TestNodeException("first attempt")
  }
}

/**
 * Emits a premature output and fails on its first attempt, then succeeds on its retry attempt by
 * writing only a state key (no output, route, or transfer).
 */
private class EmitThenFailOnceThenWriteState(override val name: String, private val key: String) :
  Node {
  var runs = 0
    private set

  override val config: NodeConfig =
    NodeConfig(
      retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
    )

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (context.attemptCount == 1) {
      emit(
        Event(
          author = "",
          output = "stale_from_attempt_1",
          actions = EventActions(route = listOf(no()), transferToAgent = "stale_agent"),
        )
      )
      throw TestNodeException("first attempt")
    }
    context.updateState(key, "ok")
  }
}

/**
 * On its first run, outputs, signals [outputSent], and fails once [failWhen] completes; on later
 * runs, outputs after a short delay.
 */
private class OutputsThenFailsOnce(
  override val name: String,
  private val outputSent: CompletableDeferred<Unit>,
  private val failWhen: CompletableDeferred<Unit>,
) : Node {
  private var runs = 0

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    runs += 1
    if (runs == 1) {
      emit("first")
      outputSent.complete(Unit)
      failWhen.await()
      throw TestNodeException("fails after its output")
    }
    delay(100.milliseconds)
    emit("second")
  }
}

/**
 * An agent node that asks for input under `ask_<name>` on its first run, and once answered runs
 * [onAnswer] and outputs [value].
 */
private class AskingAgentNode(
  name: String,
  private val value: String,
  private val onAnswer: suspend () -> Unit = {},
) : BaseAgent(name = name) {
  override val rerunOnResume: Boolean = true

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    if (context.resumeInputs.isEmpty()) {
      emit(RequestInput(interruptId = "ask_$name"))
    } else {
      onAnswer()
      emit(value)
    }
  }
}

/** An agent node that outputs [value] and hands off to [target] in one event. */
private class OutputsAndHandsOff(
  name: String,
  private val value: String,
  private val target: String,
  subAgents: List<BaseAgent> = emptyList(),
) : BaseAgent(name = name, subAgents = subAgents) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(Event(output = value, actions = EventActions(transferToAgent = target)))
  }
}

/**
 * An agent node whose output is [child]'s, run through `runNode`, that then hands off to [target].
 */
private class DelegatesThenHandsOff(
  name: String,
  private val child: Node,
  private val target: String,
) : BaseAgent(name = name) {
  override val rerunOnResume: Boolean = true

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val unused = context.runNode(child, useAsOutput = true)
    emit(Event(actions = EventActions(transferToAgent = target)))
  }
}

/** Asks for input under [interruptId] once [after] completes; its answer becomes its output. */
private class AsksAfter(
  override val name: String,
  private val interruptId: String,
  private val after: CompletableDeferred<Unit>,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    after.await()
    emit(RequestInput(interruptId = interruptId, message = "?"))
  }
}

/** A chat agent that hands off to [target] on its first turn. */
private fun handsOff(
  name: String,
  target: String,
  subAgents: List<BaseAgent> = emptyList(),
): LlmAgent =
  LlmAgent(
    name = name,
    model =
      DummyModel.createSequential(
        "m",
        listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to target))),
      ),
    subAgents = subAgents,
    mode = AgentMode.CHAT,
  )

/** A chat agent that waits on a long-running `approve` call, then hands off to [target]. */
private fun approveThenTransfer(name: String, target: BaseAgent): LlmAgent =
  LlmAgent(
    name = name,
    model =
      DummyModel.createSequential(
        "m",
        listOf(
          modelFunctionCallResponse("approve"),
          modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to target.name)),
        ),
      ),
    subAgents = listOf(target),
    tools = listOf(DummyTool("approve", isLongRunning = true, onRun = { _, _ -> Unit })),
    mode = AgentMode.CHAT,
  )

/** Counts concurrent callers inside [occupy] and holds them until [waitFor] overlap. */
private class ConcurrencyGauge(private val waitFor: Int = 2) {
  private var running = 0
  private val reached = CompletableDeferred<Unit>()

  var peak = 0
    private set

  suspend fun occupy() {
    running += 1
    peak = maxOf(peak, running)
    if (running >= waitFor) reached.complete(Unit)
    try {
      reached.await()
    } finally {
      running -= 1
    }
  }
}

/** An agent node that runs [onRun] and outputs [value]. */
private class OutputAgentNode(
  name: String,
  private val value: String,
  private val onRun: () -> Unit = {},
) : BaseAgent(name = name) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    onRun()
    emit(value)
  }
}

/** An agent node that runs [child] through [Context.runNode] and outputs what it returns. */
private class DispatchingAgentNode(name: String, private val child: Node) : BaseAgent(name = name) {
  override val rerunOnResume: Boolean = true

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(context.runNode(child, runId = "c"))
  }
}

/** Calls [onOutput] with the node path of each event that carries an output. */
private class OutputListener(private val onOutput: (String) -> Unit) : Plugin {
  override val name = "output_listener"

  override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
    if (event.output != null) event.nodeInfo?.path?.let(onOutput)
    return event
  }
}

/** Calls [onCall] with each function call ID of an event, just before the session stores it. */
private class CallListener(private val onCall: (String) -> Unit) : Plugin {
  override val name = "call_listener"

  override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
    event.functionCalls().forEach { call -> call.id?.let(onCall) }
    return event
  }
}

/** One user message carrying all of [answers]. */
private fun answers(vararg answers: Content): Content =
  Content(role = Role.USER, parts = answers.flatMap { it.parts })

/** Keeps each non-partial event as its JSON form, as a persistent session store does. */
private class JsonSessionService(
  private val inner: InMemorySessionService = InMemorySessionService()
) : SessionService by inner {
  override suspend fun appendEvent(session: Session, event: Event): Event {
    if (event.partial) return inner.appendEvent(session, event)
    val stored =
      adkJson.decodeFromString(
        Event.serializer(),
        adkJson.encodeToString(Event.serializer(), event),
      )
    return inner.appendEvent(session, stored)
  }
}

/**
 * A runner over an app rooted on [root] with [plugins] and [sessionService], driven a turn at a
 * time; the app is [resumable].
 */
private class WorkflowSession(
  root: Node,
  resumable: Boolean = true,
  sessionService: SessionService = InMemorySessionService(),
  plugins: List<Plugin> = emptyList(),
) {
  private val runner =
    InMemoryRunner(
      App(
        appName = "wf_test",
        rootNode = root,
        plugins = plugins,
        resumabilityConfig = ResumabilityConfig(isResumable = resumable),
      ),
      sessionService = sessionService,
    )
  private val sessionId = "s1"
  private val userId = "u1"

  init {
    runBlocking {
      val session =
        runner.sessionService.createSession(SessionKey(runner.appName, userId, sessionId))
      check(session.key.id == sessionId)
    }
  }

  /** Drives a turn and returns its events, failing if it takes longer than [timeout]. */
  fun turn(
    message: Content,
    timeout: Duration = Duration.INFINITE,
    context: CoroutineContext = EmptyCoroutineContext,
  ): List<Event> =
    runBlocking(context) {
      withTimeout(timeout) {
        runner.runAsync(userId = userId, sessionId = sessionId, newMessage = message).toList()
      }
    }

  /** Drives a turn expected to fail, returning the events sent before the failure and the error. */
  fun failingTurn(message: Content): Pair<List<Event>, Throwable> = runBlocking {
    val events = mutableListOf<Event>()
    val error =
      runCatching {
          runner.runAsync(userId = userId, sessionId = sessionId, newMessage = message).collect {
            events.add(it)
          }
        }
        .exceptionOrNull()
    events to checkNotNull(error) { "expected the turn to fail" }
  }

  /** Drives a turn whose events the test does not examine, only its effect on the next one. */
  fun advance(message: Content) {
    val ignored = turn(message)
    check(ignored.isNotEmpty()) {
      "a turn produced no events, so the next turn has nothing to resume from"
    }
  }
}

/** A node's interrupt event as it sits in the session, recorded under [path]. */
private fun requestEvent(path: String, interruptId: String, invocationId: String = "inv") =
  RequestInput(interruptId = interruptId, message = "?")
    .toEvent()
    .copy(author = "wf", invocationId = invocationId, nodeInfo = NodeInfo(path = path))

/** The context of a node named `root` that runs on the `root` branch. */
private fun parentContext() =
  Context(
    invocationContext = testInvocationContext(branch = "root"),
    node = StubNode("root"),
    eventSink = { _, _ -> },
    nodePath = "",
  )

/** A node's output event as it sits in the session, recorded under [path]. */
private fun outputEvent(path: String, output: Any?, invocationId: String = "inv") =
  Event(
    author = "wf",
    invocationId = invocationId,
    output = output,
    nodeInfo = NodeInfo(path = path),
  )

/** The user's function-response event as it sits in the session. */
private fun answerEvent(
  interruptId: String,
  response: Map<String, Any?>,
  invocationId: String = "inv",
  branch: String? = null,
) =
  Event(
    author = Role.USER,
    invocationId = invocationId,
    branch = branch,
    content = answer(interruptId, response),
  )

private fun answer(
  interruptId: String,
  response: Map<String, Any?>,
  name: String = RequestInput.FUNCTION_CALL_NAME,
) = userFunctionResponse(name, interruptId, response)

/** An answer schema requiring an integer `age`. */
private val AGE_SCHEMA =
  Schema(
    type = Type.OBJECT,
    properties = mapOf("age" to Schema(type = Type.INTEGER)),
    required = listOf("age"),
  )

/** A session paused on `ask_1`, whose answer must match [schema] before `reply` receives it. */
private fun sessionAwaitingAnswer(schema: Schema): WorkflowSession {
  val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?", responseSchema = schema))
  val workflow =
    Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, CaptureInput("reply"))))
  return WorkflowSession(workflow).also { it.advance(userMessage("go")) }
}

@Serializable private data class RemovalTarget(val path: String)

@Serializable private data class RemovalResult(val removed: Boolean)

/** The interrupt id of `remove_file`'s confirmation request in [removalWorkflow]. */
private const val REMOVAL_CONFIRMATION_ID = "wf_tool_confirmation:wf@1/remove_file@1"

/** A workflow passing `{"path": path}` through [remove] into `reply`. */
private fun removalWorkflow(remove: Node, path: String = "/tmp/a"): Workflow =
  inputWorkflow(remove, mapOf("path" to path))

/** A workflow passing [input] through [node] into `reply`. */
private fun inputWorkflow(node: Node, input: Map<String, Any?>): Workflow {
  val emitter = Emitter("input", input)
  val reply = CaptureInput("reply")
  return Workflow(
    name = "wf",
    edges = listOf(Edge(Start, emitter), Edge(emitter, node), Edge(node, reply)),
  )
}

/** Runs [test] in a resumable app and in a non-resumable one, as Python's tool node tests do. */
private fun inBothResumabilityModes(test: (resumable: Boolean) -> Unit) {
  for (resumable in listOf(true, false)) {
    try {
      test(resumable)
    } catch (e: Throwable) {
      throw AssertionError("with resumable = $resumable: ${e.message}", e)
    }
  }
}

/**
 * A tool named `remove_file` that records each path it removes and asks for confirmation per
 * [requiresConfirmation].
 */
private class RemoveFileTool(requiresConfirmation: (Map<String, Any?>) -> Boolean = { true }) :
  FunctionTool(
    name = "remove_file",
    description = "",
    requiresConfirmation = requiresConfirmation,
  ) {
  val removed = mutableListOf<Any?>()

  override fun declaration(): FunctionDeclaration? = null

  override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
    removed += args["path"]
    return mapOf("removed" to args["path"])
  }
}

/**
 * A tool named `record_call` that counts its [runs] and returns [result], first asking for
 * confirmation when [requiresConfirmation] is true.
 */
private class RecordCallTool(
  requiresConfirmation: Boolean = false,
  private val result: () -> Any = { Unit },
) :
  FunctionTool(
    name = "record_call",
    description = "",
    requiresConfirmation = requiresConfirmation,
  ) {
  var runs = 0

  override fun declaration(): FunctionDeclaration? = null

  override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
    runs += 1
    return result()
  }
}

/** A tool named `transfer` that asks for its own confirmation and records each amount it moves. */
private class TransferTool : BaseTool(name = "transfer", description = "") {
  val transferred = mutableListOf<Any?>()

  override fun declaration(): FunctionDeclaration? = null

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
    val confirmation = context.toolConfirmation
    if (confirmation == null) {
      context.requestConfirmation(hint = "Approve the transfer?", payload = mapOf("limit" to 0L))
      return mapOf("status" to "waiting for approval")
    }
    if (!confirmation.confirmed) return mapOf("status" to "declined")
    transferred += args["amount"]
    val limit = (confirmation.payload as Map<*, *>)["limit"]
    return mapOf("transferred" to args["amount"], "limit" to limit)
  }
}

/** The interrupt id of the `transfer` tool node's confirmation request in [transferWorkflow]. */
private const val TRANSFER_CONFIRMATION_ID = "wf_tool_confirmation:wf@1/transfer@1"

/** A workflow passing `{"amount": 5}` through [transfer] into `reply`. */
private fun transferWorkflow(transfer: Node): Workflow =
  inputWorkflow(transfer, mapOf("amount" to 5L))

/** Returns null typed as [T], like a Java tool returning null to Kotlin. */
@Suppress("UNCHECKED_CAST") private fun <T> javaNull(): T = null as T

/** A workflow running [record] with no arguments, then a node that asks the user for a review. */
private fun reviewAfterWorkflow(record: Node): Workflow {
  val noArgs = Emitter("no_args", emptyMap<String, Any?>())
  val review = Ask("review", RequestInput(interruptId = "review", message = "Review?"))
  return Workflow(
    name = "wf",
    edges = listOf(Edge(Start, noArgs), Edge(noArgs, record), Edge(record, review)),
  )
}

/** The text of every part of this request's contents. */
private fun LlmRequest.text(): String =
  contents.flatMap { it.parts }.mapNotNull { it.text }.joinToString("\n")

/** What the workflow's `reply` node received in this turn. */
private fun List<Event>.replyInput(): Any? =
  (single { it.nodeInfo?.path == "wf@1/reply@1" }.output as Map<*, *>)["received"]

/** A workflow feeding items 1, 2 and 3 through [fanOut] into `reply`. */
private fun fanOutWorkflow(fanOut: Node): Workflow {
  val items = Emitter("items", listOf(1L, 2L, 3L))
  val reply = CaptureInput("reply")
  return Workflow(
    name = "wf",
    edges = listOf(Edge(Start, items), Edge(items, fanOut), Edge(fanOut, reply)),
  )
}

/** An object schema with an integer `count`. */
private val COUNT_SCHEMA =
  Schema(type = Type.OBJECT, properties = mapOf("count" to Schema(type = Type.INTEGER)))

@Serializable private data class TimeOffRequest(val days: Int, val reason: String)

@Serializable
private data class TimeOffDecision(
  val approved: Boolean,
  @SerialName("approved_days") val approvedDays: Int? = null,
)

/** The manager's answer schema, matching [TimeOffDecision]. */
private val TIME_OFF_DECISION_SCHEMA =
  Schema(
    type = Type.OBJECT,
    properties =
      mapOf(
        "approved" to Schema(type = Type.BOOLEAN),
        "approved_days" to Schema(type = Type.INTEGER, nullable = true),
      ),
    required = listOf("approved"),
  )

/**
 * A time-off workflow that approves a request of at most one day and asks a manager otherwise, then
 * reports the decision. A node stands in for the LLM agent that extracts the request.
 */
private fun timeOffWorkflow(days: Int): Workflow {
  val processRequest =
    node<Any?, TimeOffRequest>("process_request") { ctx, _ ->
      val request = TimeOffRequest(days = days, reason = "family trip")
      ctx.updateState("request", mapOf("days" to request.days, "reason" to request.reason))
      request
    }
  val evaluateRequest =
    node<TimeOffRequest, TimeOffDecision>("evaluate_request") { _, request ->
      if (request.days <= 1) {
        TimeOffDecision(approved = true)
      } else {
        requestInput(
          interruptId = "manager_approval",
          message = "Please review this time off request.",
          payload = request,
          responseSchema = TIME_OFF_DECISION_SCHEMA,
        )
      }
    }
  val processDecision =
    node<TimeOffDecision, Unit>("process_decision") { ctx, decision ->
      val requested = ((ctx.state["request"] as Map<*, *>)["days"] as Number).toInt()
      val text =
        if (decision.approved) {
          "Time Off Approved! ${decision.approvedDays ?: requested} out of $requested days granted."
        } else {
          "Time Off Denied."
        }
      emit(Content.fromText(Role.MODEL, text))
    }
  return Workflow(
    name = "wf",
    edges =
      listOf(
        Edge(Start, processRequest),
        Edge(processRequest, evaluateRequest),
        Edge(evaluateRequest, processDecision),
      ),
  )
}

/** The text of the message `process_decision` sent in [this] turn's events. */
private fun List<Event>.decisionMessage(): String? =
  singleOrNull { it.nodeInfo?.path == "wf@1/process_decision@1" && it.content != null }
    ?.content
    ?.text()

class WorkflowHitlTest {

  @Test
  fun requestInput_noInterruptId_generatesOne() {
    // Act: a caller that does not care about the id need not mint one.
    val request = RequestInput(message = "name?")

    // Assert
    assertTrue(request.interruptId.isNotBlank())
  }

  @Test
  fun requestInput_emitted_suspendsTheGraphAndCarriesTheRequest() {
    // Arrange
    val ask =
      Ask(
        "ask",
        RequestInput(
          interruptId = "ask_1",
          message = "Please provide user details.",
          payload = mapOf("fields" to "name, age"),
        ),
      )
    val reply = Emitter("reply", "done")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert
    val requestEvent = events.single { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    val call = requestEvent.functionCalls().single()
    assertEquals(RequestInput.FUNCTION_CALL_NAME, call.name)
    assertEquals("ask_1", call.id)
    assertEquals("Please provide user details.", call.args[RequestInput.MESSAGE_KEY])
    assertEquals(mapOf("fields" to "name, age"), call.args[RequestInput.PAYLOAD_KEY])
    // The interrupt event carries a model role, so the history rewriter keeps it rather than
    // dropping it as empty and orphaning the answering response.
    assertEquals(Role.MODEL, requestEvent.content?.role)
    // The graph suspends, so the node downstream of the request does not run.
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/reply@1" })
  }

  @Test
  fun resume_answeredRequest_completesTheNodeAndRunsItsSuccessor() {
    // Arrange
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))
    val details = mapOf("name" to "John", "age" to 30L)

    // Act
    val events = session.turn(answer("ask_1", details))

    // Assert
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to details), replyEvent.output)
  }

  @Test
  fun resume_answeredRequestFollowedByAnLlmAgentNode_callsTheModel() {
    // Arrange: a parentless `agent` runs as a single turn, so it gets `ask`'s answer as its input.
    val requests = mutableListOf<LlmRequest>()
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { request ->
            requests += request
            flowOf(LlmResponse(content = modelMessage("thanks")))
          },
      )
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, agent))))
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("name" to "Ada")))

    // Assert: the resumed turn calls the model once.
    assertEquals(1, requests.size)
    assertTrue(events.any { e -> e.content?.parts?.any { it.text == "thanks" } == true })
  }

  @Test
  fun resume_answeredRequestFollowedByAnAgentWithoutHistory_sendsTheAnswerToTheModel() {
    // Arrange: `agent` includes no history, so its request holds only the current turn.
    val requests = mutableListOf<LlmRequest>()
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { request ->
            requests += request
            flowOf(LlmResponse(content = modelMessage("thanks")))
          },
        includeContents = LlmAgent.IncludeContents.NONE,
      )
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, agent))))
    session.advance(userMessage("go"))

    // Act
    session.advance(answer("ask_1", mapOf("name" to "Ada")))

    // Assert: the answer reaches the model as the node input.
    assertEquals(1, requests.size)
    assertContains(requests.single().text(), "Ada")
  }

  @Test
  fun resumableWorkflow_agentWithoutHistory_sendsTheUserMessageToTheModel() {
    // Arrange: the workflow records content-less checkpoint events before `agent` runs.
    val requests = mutableListOf<LlmRequest>()
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { request ->
            requests += request
            flowOf(LlmResponse(content = modelMessage("hi")))
          },
        includeContents = LlmAgent.IncludeContents.NONE,
      )

    // Act
    WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, agent))))
      .advance(userMessage("go"))

    // Assert: a checkpoint does not start the turn, so the user's message reaches the model.
    assertContains(requests.single().text(), "go")
  }

  @Test
  fun requestInput_returnedFromABody_failsAndPointsToRequestInput() {
    // Arrange: an Any? output type would accept the request as a value.
    val ask = node<Any?, Any?>("ask") { _, _ -> RequestInput(interruptId = "ask_1") }

    // Act
    val (events, error) =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask))))
        .failingTurn(userMessage("go"))

    // Assert
    assertTrue(error is IllegalArgumentException, "expected a misuse error, got $error")
    assertContains(error.message.orEmpty(), "call requestInput(...)")
    assertTrue(events.none { e -> e.functionCalls().isNotEmpty() })
  }

  @Test
  fun requestInput_typedNode_asksAndPassesTheTypedAnswerToItsSuccessor() {
    // Arrange: three days need the manager's approval.
    val session = WorkflowSession(timeOffWorkflow(days = 3))

    // Act
    val asked = session.turn(userMessage("I need three days off for a family trip"))
    val decided =
      session.turn(answer("manager_approval", mapOf("approved" to true, "approved_days" to 2L)))

    // Assert: the first turn asks and stops; the answer then reaches process_decision as a
    // TimeOffDecision.
    val call = asked.flatMap { it.functionCalls() }.single()
    assertEquals("manager_approval", call.id)
    assertEquals("Please review this time off request.", call.args[RequestInput.MESSAGE_KEY])
    assertEquals(
      mapOf("days" to 3L, "reason" to "family trip"),
      call.args[RequestInput.PAYLOAD_KEY],
    )
    assertNotNull(call.args[RequestInput.RESPONSE_SCHEMA_KEY])
    assertNull(asked.decisionMessage())
    assertEquals("Time Off Approved! 2 out of 3 days granted.", decided.decisionMessage())
  }

  @Test
  fun requestInput_deniedAnswer_reachesTheSuccessor() {
    // Arrange
    val session = WorkflowSession(timeOffWorkflow(days = 5))
    session.advance(userMessage("I need five days off"))

    // Act
    val decided = session.turn(answer("manager_approval", mapOf("approved" to false)))

    // Assert
    assertEquals("Time Off Denied.", decided.decisionMessage())
  }

  @Test
  fun requestInput_oneDayRequest_approvesWithoutAsking() {
    // Act: one day is approved without the manager.
    val events = WorkflowSession(timeOffWorkflow(days = 1)).turn(userMessage("One day off, please"))

    // Assert
    assertTrue(events.none { e -> e.functionCalls().isNotEmpty() })
    assertEquals("Time Off Approved! 1 out of 1 days granted.", events.decisionMessage())
  }

  @Test
  fun requestInput_afterEmittedContent_sendsTheMessageThenAsks() {
    // Arrange
    val ask =
      node<Any?, String>("ask") { _, _ ->
        emit(Content.fromText(Role.MODEL, "Checking"))
        requestInput(interruptId = "ask_1", message = "Approve?")
      }
    val reply = CaptureInput("reply")

    // Act
    val events =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply))))
        .turn(userMessage("go"))

    // Assert: a message, then the request; the node outputs nothing and its successor waits.
    val askEvents = events.filter { it.nodeInfo?.path == "wf@1/ask@1" }
    assertEquals("Checking", askEvents.first().content?.text())
    assertEquals("ask_1", askEvents.last().functionCalls().single().id)
    assertTrue(askEvents.none { it.output != null })
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/reply@1" })
  }

  @Test
  fun requestInput_answerThatDoesNotDecode_failsTheSuccessorsInputCheck() {
    // Arrange: an answer with no schema, so only the successor's typed input checks it.
    val ask = node<Any?, TimeOffDecision>("ask") { _, _ -> requestInput(interruptId = "ask_1") }
    val decide = node<TimeOffDecision, Unit>("decide") { _, _ -> }
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, decide))))
    session.advance(userMessage("go"))

    // Act
    val (events, error) = session.failingTurn(answer("ask_1", mapOf("result" to "yes")))

    // Assert
    assertTrue(error is NodeInputValidationException, "expected the successor's check, got $error")
    assertEquals("wf@1/decide@1", events.single { it.errorCode != null }.nodeInfo?.path)
  }

  @Test
  fun requestInput_insideRunCatching_cancelsTheRequest() {
    // Arrange: the body swallows the throw that ends its run and returns a fallback.
    val ask =
      node<Any?, String>("ask") { _, _ ->
        val unused = runCatching { requestInput(interruptId = "ask_1") }
        "fallback"
      }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply))))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert: no request is sent, and the fallback reaches the successor.
    assertTrue(events.all { it.functionCalls().isEmpty() })
    assertEquals(
      mapOf("received" to "fallback"),
      events.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun requestInput_customNode_asksAndCompletesWithTheAnswer() {
    // Arrange: a custom node asks from its own flow.
    val ask =
      object : Node {
        override val name = "ask"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          requestInput(interruptId = "ask_c", message = "Name?")
        }
      }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply))))

    // Act
    val asked = session.turn(userMessage("go"))
    val answered = session.turn(answer("ask_c", mapOf("result" to "Ada")))

    // Assert
    val call = asked.flatMap { it.functionCalls() }.single()
    assertEquals("ask_c", call.id)
    assertEquals("Name?", call.args[RequestInput.MESSAGE_KEY])
    assertEquals(
      mapOf("received" to "Ada"),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun requestInput_insideCatchException_endsTheRunAndAsks() {
    // Arrange: the throw that ends the run is not an Exception, so this catch does not see it.
    var bodyContinued = false
    val ask =
      node<Any?, String>("ask") { _, _ ->
        try {
          requestInput(interruptId = "ask_1")
        } catch (e: Exception) {
          bodyContinued = true
          "fallback"
        }
      }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply))))

    // Act
    val asked = session.turn(userMessage("go"))
    val answered = session.turn(answer("ask_1", mapOf("result" to "yes")))

    // Assert
    assertFalse(bodyContinued)
    assertTrue(asked.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(
      mapOf("received" to "yes"),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun requestInput_parallelNodeItem_pausesAndCompletesTheListWithTheAnswer() {
    // Arrange: item 2 asks while items 1 and 3 return.
    val runs = mutableMapOf<Long, Int>()
    val worker =
      parallelNode<Long, String>("worker") { _, item ->
        runs[item] = (runs[item] ?: 0) + 1
        if (item == 2L) requestInput(interruptId = "ask_2") else "done-$item"
      }
    val session = WorkflowSession(fanOutWorkflow(worker))

    // Act
    val asked = session.turn(userMessage("go"))
    val runsBeforeAnswer = runs.toMap()
    val answered = session.turn(answer("ask_2", mapOf("result" to "two")))

    // Assert: every item runs in the first turn, the list waits for the answer, and no item body
    // runs twice.
    val requestPath = asked.single { it.functionCalls().isNotEmpty() }.nodeInfo?.path.orEmpty()
    assertTrue(requestPath.substringAfterLast('/').startsWith("worker@"), requestPath)
    assertTrue(asked.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(mapOf(1L to 1, 2L to 1, 3L to 1), runsBeforeAnswer)
    assertEquals(listOf("done-1", "two", "done-3"), answered.replyInput())
    assertEquals(mapOf(1L to 1, 2L to 1, 3L to 1), runs)
  }

  @Test
  fun requestInput_nodeWithRetryPolicy_asksWithoutRetrying() {
    // Arrange
    var runs = 0
    val ask =
      node<Any?, String>(
        "ask",
        config =
          NodeConfig(retryConfig = RetryConfig(maxAttempts = 3, initialDelay = Duration.ZERO)),
      ) { _, _ ->
        runs += 1
        requestInput(interruptId = "ask_1")
      }
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask))))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert
    assertEquals(1, runs)
    assertTrue(events.any { "ask_1" in it.longRunningToolIds })
  }

  @Test
  fun requestInput_rootNode_completesWithTheAnswer() {
    // Arrange
    val ask = node<Any?, TimeOffDecision>("ask") { _, _ -> requestInput(interruptId = "ask_1") }
    val session = WorkflowSession(ask)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("approved" to true)))

    // Assert
    assertEquals(mapOf("approved" to true), events.single { it.output != null }.output)
  }

  @Test
  fun requestInput_afterStateUpdate_requestCarriesTheStateDelta() {
    // Arrange
    val ask =
      node<Any?, String>("ask") { ctx, _ ->
        ctx.updateState("asked", true)
        requestInput(interruptId = "ask_1")
      }

    // Act
    val events =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask))))
        .turn(userMessage("go"))

    // Assert
    val request = events.single { e -> e.functionCalls().any { it.id == "ask_1" } }
    assertEquals(true, request.actions.stateDelta["asked"])
  }

  @Test
  fun requestInput_dispatchedChild_pausesTheCallerUntilAnswered() {
    // Arrange: the caller dispatches a typed node that asks.
    val child = node<Any?, String>("child") { _, _ -> requestInput(interruptId = "child_ask") }
    val caller = DispatchAsk("caller", child)
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, caller), Edge(caller, reply)))
      )

    // Act
    val asked = session.turn(userMessage("go"))
    val answered = session.turn(answer("child_ask", mapOf("result" to "yes")))

    // Assert: one request, sent by the child, not by the caller.
    val requestPath = asked.single { it.functionCalls().isNotEmpty() }.nodeInfo?.path.orEmpty()
    assertTrue(requestPath.substringAfterLast('/').startsWith("child@"), requestPath)
    assertTrue(asked.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(
      mapOf("received" to "yes"),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun requestInput_serializablePayload_sendsItsJsonFormSoTheEventPersists() {
    // Arrange
    val ask =
      node<Any?, String>("ask") { _, _ ->
        requestInput(interruptId = "ask_1", payload = TimeOffRequest(days = 2, reason = "move"))
      }

    // Act
    val asked =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask))))
        .turn(userMessage("go"))

    // Assert: the payload is plain JSON, so the request event encodes for a session service.
    val request = asked.single { it.functionCalls().isNotEmpty() }
    assertEquals(
      mapOf("days" to 2L, "reason" to "move"),
      request.functionCalls().single().args[RequestInput.PAYLOAD_KEY],
    )
    val unused = adkJson.encodeToString(Event.serializer(), request)
  }

  @Test
  fun requestInput_payloadWithNoJsonForm_failsTheAskingNode() {
    // Arrange
    val ask =
      node<Any?, String>("ask") { _, _ ->
        requestInput<Any>(interruptId = "ask_1", payload = Any())
      }

    // Act
    val (events, error) =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask))))
        .failingTurn(userMessage("go"))

    // Assert: encoding the payload fails the asking node, and no request is sent.
    assertContains(error.message.orEmpty(), "payload of requestInput")
    assertTrue(events.any { it.nodeInfo?.path == "wf@1/ask@1" && it.errorCode != null })
    assertTrue(events.none { it.functionCalls().isNotEmpty() })
  }

  @Test
  fun requestInput_requestThatCannotBeSent_failsTheAskingNode() {
    // Arrange: a schema default that is not JSON-native cannot be written into the request.
    val ask =
      node<Any?, String>("ask") { _, _ ->
        requestInput(interruptId = "ask_1", responseSchema = Schema(default = Any()))
      }

    // Act
    val (events, error) =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask))))
        .failingTurn(userMessage("go"))

    // Assert: the asking node reports the failure on its own error event.
    assertContains(error.message.orEmpty(), "AnySerializer")
    assertTrue(events.any { it.nodeInfo?.path == "wf@1/ask@1" && it.errorCode != null })
    assertTrue(events.none { it.functionCalls().isNotEmpty() })
  }

  @Test
  fun requestInput_nodeWithTimeout_waitsInsteadOfFailing() {
    // Arrange
    val ask =
      node<Any?, String>("ask", config = NodeConfig(timeout = 5000.milliseconds)) { _, _ ->
        requestInput(interruptId = "ask_1")
      }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply))))

    // Act
    val asked = session.turn(userMessage("go"))
    val answered = session.turn(answer("ask_1", mapOf("result" to "yes")))

    // Assert
    assertTrue(asked.none { it.errorCode != null })
    assertEquals(
      mapOf("received" to "yes"),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun requestInput_rerunOnResume_rerunsTheBodyWithTheAnswer() {
    // Arrange: the body asks on its first run and uses the answer when it runs again.
    val review =
      node<Any?, String>("review", rerunOnResume = true) { ctx, _ ->
        val answer =
          ctx.resumeInputs["human_review"]
            ?: requestInput(interruptId = "human_review", message = "Approve?")
        "review: $answer"
      }
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, review))))
    session.advance(userMessage("draft"))

    // Act
    val events = session.turn(answer("human_review", mapOf("result" to "approve")))

    // Assert
    assertEquals(
      "review: approve",
      events.single { it.nodeInfo?.path == "wf@1/review@1" && it.output != null }.output,
    )
  }

  /** Replays a [Content] output in its JSON form, which a rerun `Content` successor reads back. */
  @Test
  fun resume_contentOutputBeforeTheInterrupt_reachesARerunSuccessorAsContent() {
    // Arrange: review asks on its first run and reads draft's replayed output when it runs again.
    val drafted = Content.fromText(Role.MODEL, "hello")
    val draft = node<Any?, Content>("draft") { _, _ -> drafted }
    val review =
      node<Content, String>("review", rerunOnResume = true) { ctx, draftContent ->
        ctx.resumeInputs["human_review"] ?: requestInput(interruptId = "human_review")
        draftContent.text()
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, draft), Edge(draft, review)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("human_review", mapOf("result" to "approve")))

    // Assert
    assertEquals(
      "hello",
      events.firstOrNull { it.nodeInfo?.path == "wf@1/review@1" && it.output != null }?.output,
    )
  }

  @Test
  fun resume_nodeCompletedBeforeTheInterrupt_isReplayedNotRerun() {
    // Arrange
    val prep = RunCountingEmitter("prep", "prep_out")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val reply = CaptureInput("reply")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, prep), Edge(prep, ask), Edge(ask, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: prep's output is re-surfaced, but counts for no further path because it did not run.
    assertEquals(1, prep.runs)
    val prepEvent = events.single { it.nodeInfo?.path == "wf@1/prep@1" }
    assertEquals("prep_out", prepEvent.output)
    assertEquals(null, prepEvent.nodeInfo?.outputFor)
  }

  @Test
  fun resume_routingNodeCompletedBeforeTheInterrupt_replaysItsRouteWithoutRerunning() {
    // Arrange: `router` selects the `yes` edge without producing an output, then `ask` suspends.
    val router = RunCountingRouter("router", yes())
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val reply = CaptureInput("reply")
    val unreached = RunCountingEmitter("unreached", "no_out")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, router),
            Edge(router, ask, listOf(yes())),
            Edge(router, unreached, listOf(no())),
            Edge(ask, reply),
          ),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: `router` replays its `yes` route without rerunning, so `ask` and `reply` finish and
    // `unreached` never runs.
    assertEquals(1, router.runs)
    assertEquals(0, unreached.runs)
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to mapOf("v" to 1L)), replyEvent.output)
  }

  @Test
  fun resume_twoParallelInterruptsAnsweredOnSeparateTurns_waitsForBothBeforeJoining() {
    // Arrange: two branches ask in parallel on turn 1; turn 2 answers only the first.
    val askA = Ask("ask_a", RequestInput(interruptId = "a_1", message = "A?"))
    val askB = Ask("ask_b", RequestInput(interruptId = "b_1", message = "B?"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, askA), Edge(Start, askB), Edge(askA, join), Edge(askB, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val turn2 = session.turn(answer("a_1", mapOf("a" to 1L)))
    val turn3 = session.turn(answer("b_1", mapOf("b" to 2L)))

    // Assert: turn 2 keeps `ask_b` waiting so `j` does not run until turn 3 answers `b_1`.
    assertTrue(turn2.none { it.nodeInfo?.path == "wf@1/j@1" })
    val joinEvent = turn3.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("ask_a" to mapOf("a" to 1L), "ask_b" to mapOf("b" to 2L)), joinEvent.output)
  }

  @Test
  fun resume_siblingAnsweredAfterANodeAskedTheSameIdAgain_keepsThatNodeWaiting() {
    // Arrange: `review` asks again under the same id after a null answer while `ask_b` waits.
    var reviewRuns = 0
    val review =
      node<Any?, String>("review", rerunOnResume = true) { ctx, _ ->
        reviewRuns += 1
        val answer = ctx.resumeInputs["r_1"] ?: requestInput(interruptId = "r_1")
        "review: $answer"
      }
    val askB = Ask("ask_b", RequestInput(interruptId = "b_1", message = "B?"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, review), Edge(Start, askB), Edge(review, join), Edge(askB, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))
    session.advance(answer("r_1", mapOf("result" to null)))
    check(reviewRuns == 2) { "review should have asked again on the null answer" }

    // Act
    val turn3 = session.turn(answer("b_1", mapOf("b" to 1L)))
    val reviewRunsAfterTurn3 = reviewRuns
    val turn4 = session.turn(answer("r_1", mapOf("result" to "ok")))

    // Assert: the null answer doesn't count for the new ask of `r_1`, so `j` waits for turn 4.
    assertTrue(turn3.none { e -> e.functionCalls().any { it.id == "r_1" } })
    assertEquals(2, reviewRunsAfterTurn3)
    assertTrue(turn3.none { it.nodeInfo?.path == "wf@1/j@1" })
    val joinEvent = turn4.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("review" to "review: ok", "ask_b" to mapOf("b" to 1L)), joinEvent.output)
  }

  @Test
  fun resume_replayedDelegatingNode_passesItsEncodedOutputToTheJoin() {
    // Arrange: `router` finishes on turn 1 while `ask` waits, so turn 2 replays it into `j`.
    val asText = node<Any?, String>("as_text") { _, _ -> "42" }
    val router =
      node<Any?, Int?>("router", rerunOnResume = true) { ctx, _ ->
        val unused = ctx.runNode(asText, useAsOutput = true)
        null
      }
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, router), Edge(Start, ask), Edge(router, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("ok" to true)))

    // Assert: the workflow re-sends the replayed output, encoded, and the join receives it.
    val resent = events.filter { it.nodeInfo?.path == "wf@1/router@1" && it.output != null }
    assertEquals(listOf<Any?>(42L), resent.map { it.output })
    val joinOutput = events.single { it.nodeInfo?.path == "wf@1/j@1" }.output as Map<*, *>
    assertEquals(42L, joinOutput["router"])
  }

  @Test
  fun resume_delegatingNodeRerunAfterItsChild_outputsTheEncodedValue() {
    // Arrange: `router` delegates, then asks, so turn 2 reruns it and replays its child.
    val asText = node<Any?, String>("as_text") { _, _ -> "42" }
    val router =
      node<Any?, Int?>("router", rerunOnResume = true) { ctx, _ ->
        val unused = ctx.runNode(asText, useAsOutput = true)
        if (ctx.resumeInputs["ask_1"] == null) requestInput(interruptId = "ask_1")
        null
      }
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, router), Edge(router, CaptureInput("reply"))),
      )
    val session = WorkflowSession(workflow)
    val asked = session.turn(userMessage("go"))

    // Act
    val answered = session.turn(answer("ask_1", mapOf("ok" to true)))

    // Assert
    assertTrue(asked.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(
      42L,
      answered.single { it.nodeInfo?.path == "wf@1/router@1" && it.output != null }.output,
    )
    assertEquals(
      mapOf("received" to 42L),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun resume_delegatingNodeReturningItsReplayedChildsOutput_outputsItOnce() {
    // Arrange: `router` returns its delegate's result and then asks, so turn 2 reruns it.
    val child = node<Any?, String>("child") { _, _ -> "CHILD_OUT" }
    val router =
      node<Any?, String?>("router", rerunOnResume = true) { ctx, _ ->
        val result = ctx.runNode(child, useAsOutput = true) as String?
        if (ctx.resumeInputs["ask_1"] == null) requestInput(interruptId = "ask_1")
        result
      }
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, router), Edge(router, CaptureInput("reply"))),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val answered = session.turn(answer("ask_1", mapOf("ok" to true)))

    // Assert: the rerun sends the replayed output once, as its own, and the successor gets it.
    assertTrue(answered.none { it.errorCode != null }, "expected no failed node")
    assertEquals(
      listOf<Any?>("CHILD_OUT"),
      answered
        .filter { it.nodeInfo?.path == "wf@1/router@1" && it.output != null }
        .map { it.output },
    )
    assertEquals(
      mapOf("received" to "CHILD_OUT"),
      answered.single { it.nodeInfo?.path == "wf@1/reply@1" }.output,
    )
  }

  @Test
  fun resumableWorkflow_run_checkpointsEachNodeAndEndsWithEndOfAgent() {
    // Arrange
    val prep = Emitter("prep", "prep_out")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, prep)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the last checkpoint records prep as completed, with no answers kept.
    val checkpoints = events.filter { it.actions.agentState != null }
    assertTrue(checkpoints.size >= 2, "expected a checkpoint on start and on completion")
    val completedPrep = NodeState(status = NodeStatus.COMPLETED).toCheckpoint()
    assertEquals(
      TypedData.MapValue(
        mapOf(NodeState.NODES_KEY to TypedData.MapValue(mapOf("prep" to completedPrep)))
      ),
      checkpoints.last().actions.agentState,
    )
    assertTrue(events.any { it.actions.endOfAgent }, "expected an end-of-agent marker")
  }

  @Test
  fun resume_objectAnswerWithWrongType_failsNamingTheInterrupt() {
    // Arrange
    val session = sessionAwaitingAnswer(AGE_SCHEMA)

    // Act: the age arrives as a word, which no integer reading accepts.
    val error =
      assertFailsWith<IllegalArgumentException> {
        session.turn(answer("ask_1", mapOf("age" to "twenty-five")))
      }

    // Assert
    assertContains(error.message!!, "Validation failed for interrupt ask_1")
  }

  /** A quoted integer in an answer reaches the successor as the integer. */
  @Test
  fun resume_objectAnswerWithQuotedInteger_reachesTheSuccessorAsTheInteger() {
    // Arrange
    val session = sessionAwaitingAnswer(AGE_SCHEMA)

    // Act
    val events = session.turn(answer("ask_1", mapOf("age" to "25")))

    // Assert
    assertEquals(mapOf("age" to 25L), events.replyInput())
  }

  /** A null answer fails a schema with a type instead of reaching the successor. */
  @Test
  fun resume_nullAnswer_failsATypedSchema() {
    // Arrange
    val session = sessionAwaitingAnswer(AGE_SCHEMA)

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        session.turn(answer("ask_1", mapOf("result" to null)))
      }

    // Assert
    assertContains(error.message!!, "Validation failed for interrupt ask_1")
  }

  @Test
  fun resume_objectAnswerMissingRequiredProperty_failsNamingTheInterrupt() {
    // Arrange
    val session = sessionAwaitingAnswer(AGE_SCHEMA)

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        session.turn(answer("ask_1", mapOf("wrong" to 1L)))
      }

    // Assert
    assertContains(error.message!!, "Validation failed for interrupt ask_1")
  }

  @Test
  fun resume_objectAnswerWithoutOptionalProperty_isNotFilledIn() {
    // Arrange: `age` is optional.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf("name" to Schema(type = Type.STRING), "age" to Schema(type = Type.INTEGER)),
        required = listOf("name"),
      )
    val session = sessionAwaitingAnswer(schema)

    // Act
    val events = session.turn(answer("ask_1", mapOf("name" to "Ada")))

    // Assert: the omitted `age` stays absent rather than null.
    assertEquals(mapOf("name" to "Ada"), events.replyInput())
  }

  @Test
  fun resume_textAnswerWithoutSchema_isReadAsJson() {
    // Arrange
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, CaptureInput("reply"))))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("result" to """{"v": 1}""")))

    // Assert
    assertEquals(mapOf("v" to 1L), events.replyInput())
  }

  @Test
  fun resume_jsonLikeTextAnswerToStringSchema_staysText() {
    // Arrange
    val session = sessionAwaitingAnswer(Schema(type = Type.STRING))

    // Act
    val events = session.turn(answer("ask_1", mapOf("result" to "42")))

    // Assert
    assertEquals("42", events.replyInput())
  }

  @Test
  fun resume_textAnswerToAnyOfWithString_staysText() {
    // Arrange
    val schema = Schema(anyOf = listOf(Schema(type = Type.INTEGER), Schema(type = Type.STRING)))
    val session = sessionAwaitingAnswer(schema)

    // Act
    val events = session.turn(answer("ask_1", mapOf("result" to "42")))

    // Assert
    assertEquals("42", events.replyInput())
  }

  @Test
  fun resume_textAnswerToBooleanSchema_isReadAsJson() {
    // Arrange
    val session = sessionAwaitingAnswer(Schema(type = Type.BOOLEAN))

    // Act
    val events = session.turn(answer("ask_1", mapOf("result" to "true")))

    // Assert
    assertEquals(true, events.replyInput())
  }

  @Test
  fun resume_nestedWorkflow_outputsItsTerminalNodesResult() {
    // Arrange: a sub-workflow emits an intermediate output, pauses on an interrupt, and finishes
    // at its terminal node on resume.
    val step1 = Emitter("step1", "X")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val done = Emitter("done", "DONE")
    val sub =
      Workflow(name = "sub", edges = listOf(Edge(Start, step1), Edge(step1, ask), Edge(ask, done)))
    val after = CaptureInput("after")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub), Edge(sub, after)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: `after` runs on the sub-workflow's terminal output, not the intermediate "X".
    val afterEvent = events.single { it.nodeInfo?.path == "wf@1/after@1" }
    assertEquals(mapOf("received" to "DONE"), afterEvent.output)
  }

  @Test
  fun resume_scalarAnswerUnderResult_isUnwrapped() {
    // Arrange
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "name?"))
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("result" to "Ada")))

    // Assert
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to "Ada"), replyEvent.output)
  }

  @Test
  fun resume_valueEmittedBeforeTheInterrupt_isReplacedByTheAnswer() {
    // Arrange: the node emits a value and then pauses on an interrupt in one activation. On resume
    // it must complete with the answer, not the value it emitted before it asked.
    val ask =
      EmitThenAsk(
        "ask",
        premature = "stale",
        request = RequestInput(interruptId = "ask_1", message = "need input"),
      )
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the reply runs on the answer, not on the stale pre-interrupt value.
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to mapOf("v" to 1L)), replyEvent.output)
  }

  @Test
  fun resume_longRunningCallInterrupt_isRecovered() {
    // Arrange: the node pauses on a long-running call that is not a request for input, so only
    // `longRunningToolIds` marks the interrupt for the resume scan to find.
    val ask = LongRunningAsk("ask", "lr_1")
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("lr_1", mapOf("result" to "ok"), name = "approve"))

    // Assert: the answer completes the node and reaches its successor.
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to "ok"), replyEvent.output)
  }

  @Test
  fun resume_dynamicChildThatAsked_completesWithTheAnswer() {
    // Arrange: a node dispatches a child via context.runNode; the child asks for input, so the run
    // suspends. On resume the dispatcher reruns and the child completes with the answer.
    val dispatcher =
      DispatchAsk(
        "dispatch",
        Ask("child", RequestInput(interruptId = "ask_1", message = "need input")),
      )
    val reply = CaptureInput("reply")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the dispatched child completed with the answer, passed on to the successor.
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to mapOf("v" to 1L)), replyEvent.output)
  }

  @Test
  fun resume_dynamicChildFinishedEarlier_isReplayedNotRerun() {
    // Arrange: the dispatcher's first child finishes, then its second child asks for input.
    val first = RunCountingEmitter("first", "a_out")
    val dispatcher =
      DispatchPair(
        "dispatch",
        first,
        Ask("second", RequestInput(interruptId = "ask_1", message = "need input")),
      )
    val reply = CaptureInput("reply")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the rerun dispatcher gets the first child's recorded output without running it.
    assertEquals(1, first.runs)
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to listOf("a_out", mapOf("v" to 1L))), replyEvent.output)
  }

  @Test
  fun resume_delegatedChildCompletedByTheAnswer_becomesTheCallersOutput() {
    // Arrange: the caller delegates its output to a child that asks for input and does not rerun.
    val caller =
      DelegateToChild(
        "caller",
        Ask("child", RequestInput(interruptId = "ask_1", message = "need input")),
      )
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller), Edge(caller, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the answer is the caller's output, and the caller does not fail re-emitting it.
    assertTrue(events.none { it.errorCode != null }, "expected no failed node")
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to mapOf("v" to 1L)), replyEvent.output)
  }

  @Test
  fun resume_rootWorkflowWhoseTerminalNodeReplayed_sendsNoOutputOfItsOwn() {
    // Arrange: `done` finishes on turn 1 while `ask` waits, so turn 2 replays it.
    val done = RunCountingEmitter("done", "DONE")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, done), Edge(Start, ask), Edge(ask, WritesStateOnly("sink"))),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: `done` re-sends its replayed output, but the workflow sends none of its own.
    assertEquals(1, done.runs)
    val doneOutput = events.single { it.nodeInfo?.path == "wf@1/done@1" && it.output != null }
    assertEquals("DONE", doneOutput.output)
    assertTrue(events.none { it.nodeInfo?.path == "wf@1" })
  }

  @Test
  fun resume_terminalChildWorkflowWhoseTerminalNodeReplayed_sendsNoOutputOfItsOwn() {
    // Arrange: `sub` is a terminal node of `wf`; its `done` finishes on turn 1 while `ask` waits.
    val done = RunCountingEmitter("done", "DONE")
    val sub = Workflow(name = "sub", edges = listOf(Edge(Start, done)))
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, sub), Edge(Start, ask), Edge(ask, WritesStateOnly("sink"))),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: `sub` reruns with the replayed `done` but sends no output event of its own.
    assertEquals(1, done.runs)
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/sub@1" && it.output != null })
  }

  @Test
  fun resume_callerRerunOverAReplayingChildWorkflow_isReplayedOnTheNextTurn() {
    // Arrange: `caller` delegates to a child workflow and then asks, while `other` holds `j` back.
    val child =
      Workflow(name = "sub", edges = listOf(Edge(Start, RunCountingEmitter("done", "DONE"))))
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val caller = DelegateThenDispatch("caller", child, ask)
    val other = Ask("other", RequestInput(interruptId = "o_1", message = "?"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(Edge(Start, caller), Edge(Start, other), Edge(caller, join), Edge(other, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))
    session.advance(answer("ask_1", mapOf("v" to 1L)))

    // Act
    val events = session.turn(answer("o_1", mapOf("v" to 2L)))

    // Assert: the turn that reran `caller` recorded its replayed output, so this turn replays it.
    assertEquals(2, caller.runs)
    val joinOutput = events.single { it.nodeInfo?.path == "wf@1/j@1" }.output
    assertEquals(mapOf("caller" to "DONE", "other" to mapOf("v" to 2L)), joinOutput)
  }

  @Test
  fun resume_callerRerunOverANestedReplayingChildWorkflow_isReplayedOnTheNextTurn() {
    // Arrange: as in the test above, but the child's terminal node is the workflow `sub`.
    val sub =
      Workflow(name = "sub", edges = listOf(Edge(Start, RunCountingEmitter("done", "DONE"))))
    val child = Workflow(name = "outer", edges = listOf(Edge(Start, sub)))
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val caller = DelegateThenDispatch("caller", child, ask)
    val other = Ask("other", RequestInput(interruptId = "o_1", message = "?"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(Edge(Start, caller), Edge(Start, other), Edge(caller, join), Edge(other, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))
    session.advance(answer("ask_1", mapOf("v" to 1L)))

    // Act
    val events = session.turn(answer("o_1", mapOf("v" to 2L)))

    // Assert: `sub` sent replayed output for `caller` through `outer`, so this turn replays it.
    assertEquals(2, caller.runs)
    val joinOutput = events.single { it.nodeInfo?.path == "wf@1/j@1" }.output
    assertEquals(mapOf("caller" to "DONE", "other" to mapOf("v" to 2L)), joinOutput)
  }

  @Test
  fun resume_callerRerunOverAReplayingChildWorkflowWithACheckedOutput_sendsItOnce() {
    // Arrange: as in the test above, but the schema of `sub` reads "5" as 5.
    val countSchema =
      Schema(type = Type.OBJECT, properties = mapOf("count" to Schema(type = Type.INTEGER)))
    val child =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, RunCountingEmitter("done", mapOf("count" to "5")))),
        outputSchema = countSchema,
      )
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "?"))
    val caller = DelegateThenDispatch("caller", child, ask)
    val other = Ask("other", RequestInput(interruptId = "o_1", message = "?"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(Edge(Start, caller), Edge(Start, other), Edge(caller, join), Edge(other, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val rerun = session.turn(answer("ask_1", mapOf("v" to 1L)))
    val events = session.turn(answer("o_1", mapOf("v" to 2L)))

    // Assert: the turn that reran `caller` sent the checked value once; the next turn replays it.
    val subOutputs = rerun.filter {
      it.output != null && it.nodeInfo?.path.orEmpty().endsWith("/sub@c")
    }
    assertEquals(listOf<Any?>(mapOf("count" to 5L)), subOutputs.map { it.output })
    assertEquals(2, caller.runs)
    val joinOutput = events.single { it.nodeInfo?.path == "wf@1/j@1" }.output
    assertEquals(mapOf("caller" to mapOf("count" to 5L), "other" to mapOf("v" to 2L)), joinOutput)
  }

  @Test
  fun resume_interruptRaisedByADescendant_reachesTheNodesResumeInputs() {
    // Arrange: the interrupt comes from a child the node dispatched, not from the node itself.
    val node =
      ReportsResumeInputs(
        "node",
        Ask("child", RequestInput(interruptId = "ask_1", message = "need input")),
      )
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, node), Edge(node, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(
      mapOf("received" to mapOf("resumed" to mapOf("ask_1" to mapOf("v" to 1L)))),
      replyEvent.output,
    )
  }

  @Test
  fun resume_concurrentDynamicChildren_replaysFinishedOnesAndCompletesTheAnsweredOne() {
    // Arrange: item 2 asks for input after items 1 and 3 finish, which suspends the caller.
    val items = Emitter("items", listOf(1L, 2L, 3L))
    val worker = AsksOnSecondItem("worker")
    val fanOut = DispatchEachConcurrently("fan", worker)
    val reply = CaptureInput("reply")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, items), Edge(items, fanOut), Edge(fanOut, reply)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_2", mapOf("result" to "two")))

    // Assert: no item body runs twice, and the answer stands in for item 2's output.
    assertEquals(mapOf<Any?, Int>(1L to 1, 2L to 1, 3L to 1), worker.runsByItem)
    val replyEvent = events.single { it.nodeInfo?.path == "wf@1/reply@1" }
    assertEquals(mapOf("received" to listOf("done-1", "two", "done-3")), replyEvent.output)
  }

  @Test
  fun resume_parallelNodeItemAsked_replaysFinishedItemsAndCompletesTheList() {
    // Arrange: item 2 asks for input while items 1 and 3 finish.
    val worker = AsksOnItems("worker", asking = setOf(2L))
    val session = WorkflowSession(fanOutWorkflow(parallelNode(worker)))
    session.advance(userMessage("go"))
    val runsBeforeAnswer = worker.runsByItem.toMap()

    // Act
    val events = session.turn(answer("ask_2", mapOf("result" to "two")))

    // Assert: items 1 and 3 finished in the first turn and replay, and the answer stands in for
    // item 2's output.
    assertEquals(mapOf<Any?, Int>(1L to 1, 2L to 1, 3L to 1), runsBeforeAnswer)
    assertEquals(mapOf<Any?, Int>(1L to 1, 2L to 1, 3L to 1), worker.runsByItem)
    assertEquals(listOf("done-1", "two", "done-3"), events.replyInput())
  }

  @Test
  fun parallelNode_taskItemWaitingOnUser_resumesItsInvocationAndRunsTheNextNodeOnce() {
    // Arrange: item 2's task asks a question, so the parallel node waits on the user.
    val calls = mutableListOf<String>()
    val session = WorkflowSession(fanOutWorkflow(parallelNode(itemTask(calls, "2"))))
    val firstEvents = session.turn(userMessage("go"))

    // Act
    val events = session.turn(userMessage("more"))

    // Assert: the answer resumes the paused invocation, items 1 and 3 replay instead of running
    // again, and `reply` runs once with every item's result.
    val invocationId = firstEvents.single { it.content?.text() == "Which one for 2?" }.invocationId
    assertTrue(firstEvents.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(invocationId, events.single { it.nodeInfo?.path == "wf@1/reply@1" }.invocationId)
    assertEquals(listOf("1", "2", "2", "3"), calls.sorted())
    assertEquals((1..3).map { mapOf("result" to "done-$it") }, events.replyInput())
  }

  @Test
  fun parallelNode_twoTaskItemsWaitingOnUser_answerTheNewestOneEachTurn() {
    // Arrange: items 1 and 2 both ask a question, so the parallel node waits on the user.
    val calls = mutableListOf<String>()
    val session = WorkflowSession(fanOutWorkflow(parallelNode(itemTask(calls, "1", "2"))))
    val firstEvents = session.turn(userMessage("go"))

    // Act
    val secondEvents = session.turn(userMessage("more"))
    val callsAfterTheFirstAnswer = calls.toList()
    val thirdEvents = session.turn(userMessage("more"))

    // Assert: each answer reaches only the item that asked last, item 2 first, so the other item
    // replays and keeps the node waiting, and `reply` runs once both items finish.
    val questions = firstEvents.mapNotNull { it.content?.text()?.takeIf { it.startsWith("Which") } }
    assertEquals("Which one for 2?", questions.last())
    assertEquals(listOf("1", "2", "3"), callsAfterTheFirstAnswer.take(3).sorted())
    assertEquals(listOf("2"), callsAfterTheFirstAnswer.drop(3))
    assertTrue(secondEvents.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(listOf("1"), calls.drop(4))
    assertEquals((1..3).map { mapOf("result" to "done-$it") }, thirdEvents.replyInput())
  }

  @Test
  fun parallelNodeUnderCap_taskItemWaitingOnUser_startsQueuedItemsAfterTheAnswer() {
    // Arrange
    val calls = mutableListOf<String>()
    val worker = parallelNode(itemTask(calls, "1"), maxParallelWorkers = 1)
    val session = WorkflowSession(fanOutWorkflow(worker))

    // Act
    val firstEvents = session.turn(userMessage("go"))
    val callsWhileItWaited = calls.toList()
    val events = session.turn(userMessage("more"))

    // Assert: as after an interrupt, items 2 and 3 wait for item 1 instead of starting.
    assertTrue(firstEvents.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(listOf("1"), callsWhileItWaited)
    assertEquals((1..3).map { mapOf("result" to "done-$it") }, events.replyInput())
  }

  @Test
  fun parallelNodeOfParallelTaskNodes_taskItemWaitingOnUser_runsNoNextNode() {
    // Arrange: each item runs its own parallel node over the task.
    val calls = mutableListOf<String>()
    val worker = parallelNode(parallelNode(itemTask(calls, "2")))
    val session = WorkflowSession(fanOutWorkflow(worker))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert: the inner wait reaches the outer parallel node, so `reply` never runs.
    assertEquals(listOf("1", "2", "3"), calls.sorted())
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/reply@1" })
  }

  @Test
  fun parallelNode_taskItemWaitingOnUser_holdsBackQueuedNodes() {
    // Arrange: one node at a time, and `items` triggers the parallel node before `sibling`.
    var siblingRuns = 0
    val sibling =
      object : Node {
        override val name = "sibling"

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { siblingRuns++ }
      }
    val items = Emitter("items", listOf(1L))
    val worker = parallelNode(itemTask(mutableListOf(), "1"))
    val edges = listOf(Edge(Start, items), Edge(items, worker), Edge(items, sibling))
    val session = WorkflowSession(Workflow(name = "wf", edges = edges, maxConcurrency = 1))
    session.advance(userMessage("go"))
    val runsWhileTheTaskWaited = siblingRuns

    // Act
    session.advance(userMessage("more"))

    // Assert: as behind a task node, `sibling` starts only once the task is answered.
    assertEquals(0, runsWhileTheTaskWaited)
    assertEquals(1, siblingRuns)
  }

  @Test
  fun parallelNodeUnderCap_chatAgentItems_outputNullForEach() {
    // Arrange: a chat agent replies without ever producing an output.
    val chat =
      LlmAgent(
        name = "worker",
        model = DummyModel("model") { flowOf(LlmResponse(content = modelMessage("Hi."))) },
        mode = AgentMode.CHAT,
      )
    val session = WorkflowSession(fanOutWorkflow(parallelNode(chat, maxParallelWorkers = 1)))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert: chat items don't keep the parallel node waiting, so every item runs.
    assertEquals(3, events.count { it.content?.text() == "Hi." })
    assertEquals(listOf(null, null, null), events.replyInput())
  }

  @Test
  fun parallelNode_coordinatorItemsWithoutAMode_outputNullForEach() {
    // Arrange: an agent with sub-agents and no mode runs as a chat agent.
    val helper =
      LlmAgent(
        name = "helper",
        model = DummyModel("helper_model") { flowOf(LlmResponse(content = modelMessage("Ok."))) },
      )
    val coordinator =
      LlmAgent(
        name = "worker",
        model = DummyModel("model") { flowOf(LlmResponse(content = modelMessage("Hi."))) },
        subAgents = listOf(helper),
      )
    val session = WorkflowSession(fanOutWorkflow(parallelNode(coordinator)))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert
    assertEquals(listOf(null, null, null), events.replyInput())
  }

  @Test
  fun resume_parallelNodeUnderCap_runsQueuedItemsAfterTheAnswer() {
    // Arrange: with one slot, item 1 asks before items 2 and 3 start.
    val worker = AsksOnItems("worker", asking = setOf(1L))
    val session = WorkflowSession(fanOutWorkflow(parallelNode(worker, maxParallelWorkers = 1)))
    session.advance(userMessage("go"))
    val runsBeforeAnswer = worker.runsByItem.toMap()

    // Act
    val events = session.turn(answer("ask_1", mapOf("result" to "one")))

    // Assert: the queued items ran only once the answer arrived.
    assertEquals(mapOf<Any?, Int>(1L to 1), runsBeforeAnswer)
    assertEquals(mapOf<Any?, Int>(1L to 1, 2L to 1, 3L to 1), worker.runsByItem)
    assertEquals(listOf("one", "done-2", "done-3"), events.replyInput())
  }

  @Test
  fun resume_parallelNodeTwoItemsAnsweredOnSeparateTurns_completesTheList() {
    // Arrange: items 1 and 3 ask for input in the same turn.
    val worker = AsksOnItems("worker", asking = setOf(1L, 3L))
    val session = WorkflowSession(fanOutWorkflow(parallelNode(worker)))
    session.advance(userMessage("go"))

    // Act
    val firstAnswerEvents = session.turn(answer("ask_1", mapOf("result" to "one")))
    val secondAnswerEvents = session.turn(answer("ask_3", mapOf("result" to "three")))

    // Assert: the node keeps waiting until both answers are in, and no item body runs twice.
    assertTrue(firstAnswerEvents.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(listOf("one", "done-2", "three"), secondAnswerEvents.replyInput())
    assertEquals(mapOf<Any?, Int>(1L to 1, 2L to 1, 3L to 1), worker.runsByItem)
  }

  @Test
  fun retry_workflowRetriedWithinATurn_replaysChildrenThatFinishedBeforeTheFailure() {
    // Arrange: `first` finishes, then `flaky` fails once, which retries the sub-workflow.
    val first = RunCountingEmitter("first", "first_out")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, first), Edge(first, FailsFirstRun("flaky"))),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the retry replays `first` from the session and reruns only the node that failed.
    assertEquals(1, first.runs)
    assertTrue(events.any { it.output == "recovered" }, "expected the retried workflow to finish")
  }

  @Test
  fun retry_workflowRetriedWithinATurn_replaysADynamicChildOfTheFailedNode() {
    // Arrange: `d` dispatches `child` and fails once; `d` has no retry of its own, so `sub`
    // retries.
    val child = RunCountingEmitter("child", "child_out")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, DispatchThenFailFirstRun("d", child))),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the rerun of `d` finds `child`'s output in the session and replays it.
    assertEquals(1, child.runs)
    assertTrue(events.any { it.nodeInfo?.path == "wf@1/sub@1/d@1" && it.output == "child_out" })
  }

  @Test
  fun retry_nodeThatAskedBeforeANestedRetry_keepsItsFirstRequest() {
    // Arrange: `ask` asks, then `flaky` fails, which retries `sub`.
    val ask = AsksUnderFreshId("ask")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, ask), Edge(Start, FailsFirstRun("flaky"))),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, sub))))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert: the retry replays `ask` as waiting, so the turn carries a single request.
    val requests = events.filter { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    assertEquals(1, ask.runs)
    assertEquals(1, requests.size)
  }

  @Test
  fun retry_siblingCancelledMidRun_rerunsWhileAFinishedOneReplays() {
    // Arrange: `done` finishes, `stalled` is still running when `flaky` fails and cancels it.
    val done = RunCountingEmitter("done", "done_out")
    val stalled = StallsOnFirstRun("stalled")
    val flaky = FailsFirstRun("flaky")
    val join = JoinNode("j")
    val sub =
      Workflow(
        name = "sub",
        edges =
          listOf(
            Edge(Start, done),
            Edge(Start, stalled),
            Edge(Start, flaky),
            Edge(done, join),
            Edge(stalled, join),
            Edge(flaky, join),
          ),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: only the finished sibling replays; the cancelled one left nothing and runs again.
    assertEquals(1, done.runs)
    assertEquals(2, stalled.runs)
    val joined = events.single { it.nodeInfo?.path == "wf@1/sub@1/j@1" }.output
    assertEquals(
      mapOf("done" to "done_out", "stalled" to "stalled done", "flaky" to "recovered"),
      joined,
    )
  }

  @Test
  fun resume_unansweredTransferUnderAConcurrencyLimit_isAPlainReplayThatIsNotHeld() {
    // Arrange: two nodes at a time; `l` asks, then `a`'s handoff target `sub` asks.
    val lAsked = CompletableDeferred<Unit>()
    val sub =
      object : BaseAgent(name = "sub") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          lAsked.await()
          emit(RequestInput(interruptId = "ask_sub"))
        }
      }
    val a = handsOff("a", "sub", subAgents = listOf(sub))
    val l =
      node<Any?, String>("l", rerunOnResume = true) { ctx, _ ->
        if ("ask_l" !in ctx.resumeInputs) requestInput(interruptId = "ask_l", message = "?")
        "l_done"
      }
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, a), Edge(Start, l)), maxConcurrency = 2),
        plugins = listOf(CallListener { if (it == "ask_l") lAsked.complete(Unit) }),
      )
    session.advance(userMessage("go"))

    // Act: answer only `l`.
    val events = session.turn(answer("ask_l", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: `ask_sub` is still open, so `a` starts at once behind `l@1` instead of being held.
    val firstCheckpoint = events.first { it.author == "wf" && it.actions.agentState != null }
    val nodes =
      assertIs<TypedData.MapValue>(
        assertIs<TypedData.MapValue>(firstCheckpoint.actions.agentState).fields[NodeState.NODES_KEY]
      )
    val a1 = assertIs<TypedData.MapValue>(nodes.fields["a"])
    assertEquals(TypedData.IntValue(NodeStatus.RUNNING.code), a1.fields[NodeState.STATUS_KEY])
    assertTrue("l_done" in events.mapNotNull { it.output })
  }

  @Test
  fun resume_askingLoopBesideAChainUnderAConcurrencyLimit_completesWithoutExceedingTheLimit() {
    for (limit in listOf(null, 1, 2)) {
      // Arrange: `ask` asks twice in a loop, beside the chain `other0 -> other1 -> other2`.
      var running = 0
      var peak = 0
      suspend fun <T> tracked(value: T): T {
        running += 1
        peak = maxOf(peak, running)
        try {
          delay(10.milliseconds)
          return value
        } finally {
          running -= 1
        }
      }
      val start = node<Any?, Int>("start") { _, _ -> tracked(0) }
      val ask =
        node<Int, Int>("ask", rerunOnResume = true) { ctx, round ->
          if ("ask-$round" !in ctx.resumeInputs) {
            requestInput(interruptId = "ask-$round", message = "approve?")
          }
          round
        }
      val answered = node<Int, Int>("answered") { _, round -> tracked(round) }
      val again =
        object : Node {
          override val name = "again"

          override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
            val next = tracked((nodeInput as Number).toInt() + 1)
            emit(Event(output = next, actions = EventActions(route = listOf(Route.Flag(next < 2)))))
          }
        }
      val chain = List(3) { i -> node<Any?, Any?>("other$i") { _, input -> tracked(input) } }
      val join = JoinNode("join")
      val session =
        WorkflowSession(
          Workflow(
            name = "wf",
            edges =
              listOf(
                Edge(Start, start),
                Edge(Start, chain[0]),
                Edge(start, ask),
                Edge(ask, answered),
                Edge(answered, again),
                Edge(again, ask, Route.Flag(true)),
                Edge(again, join, Route.Flag(false)),
                Edge(chain[0], chain[1]),
                Edge(chain[1], chain[2]),
                Edge(chain[2], join),
              ),
            maxConcurrency = limit,
          )
        )

      // Act: answer every input request until none is left.
      val answeredIds = mutableListOf<String>()
      var pending =
        session.turn(userMessage("go")).flatMap { it.functionCalls() }.mapNotNull { it.id }
      var turns = 0
      while (pending.isNotEmpty()) {
        check(++turns <= 3) { "limit $limit still asks $pending after $turns turns" }
        answeredIds += pending
        val answers = answers(*pending.map { answer(it, mapOf("ok" to true)) }.toTypedArray())
        pending =
          session
            .turn(answers, timeout = 5.seconds)
            .flatMap { it.functionCalls() }
            .mapNotNull { it.id }
      }

      // Assert: no replay holds a slot, so the loop finishes within the limit.
      assertEquals(listOf("ask-0", "ask-1"), answeredIds, "limit $limit")
      if (limit != null) assertTrue(peak <= limit, "limit $limit peak $peak")
      if (limit == 1) assertEquals(1, peak)
    }
  }

  @Test
  fun resume_waitingTaskAgentPlacedBehindARerunningSibling_letsTheSiblingFinish() {
    // Arrange: `node_a` feeds `node_b`, which asks; task agent `worker` asks after `node_b` did.
    val bAsked = CompletableDeferred<Unit>()
    val nodeA = node<Any?, String>("node_a") { _, _ -> "a_done" }
    val nodeB =
      node<Any?, String>("node_b", rerunOnResume = true) { ctx, _ ->
        if ("int_b" !in ctx.resumeInputs) requestInput(interruptId = "int_b", message = "?")
        "b_done:${ctx.resumeInputs["int_b"]}"
      }
    val worker =
      LlmAgent(
        name = "worker",
        model =
          DummyModel("m") { _ ->
            flow {
              bAsked.await()
              emit(modelFunctionCallResponse("approve", emptyMap()))
            }
          },
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        mode = AgentMode.TASK,
      )
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, nodeA), Edge(Start, worker), Edge(nodeA, nodeB)),
        ),
        plugins = listOf(CallListener { if (it == "int_b") bAsked.complete(Unit) }),
      )
    val first = session.turn(userMessage("go"), timeout = 5.seconds)
    val workerCalls =
      first.filter { it.author == "worker" }.flatMap { it.longRunningToolIds }.toSet()

    // Act: answer only `node_b`, so `worker` still waits on its own call.
    val events = session.turn(answer("int_b", mapOf("result" to "approved")), timeout = 5.seconds)

    // Assert: `worker` replays behind `node_b@1` rather than stopping `node_b` from running.
    assertTrue("b_done:approved" in events.mapNotNull { it.output })
    val last = events.last { it.author == "wf" && it.actions.agentState != null }
    val nodes =
      assertIs<TypedData.MapValue>(
        assertIs<TypedData.MapValue>(last.actions.agentState).fields[NodeState.NODES_KEY]
      )
    assertTrue(workerCalls.isNotEmpty())
    assertTrue(nodes.fields.containsKey("worker"))
  }

  @Test
  fun resume_waitingReplayBesideALaterReplay_lastCheckpointRecordsTheReplayCompleted() {
    // Arrange: `x` asks, then `a` asks, then `b` finishes. On resume all three replay in that
    // order,
    // and `a` is still waiting when `b` finishes.
    val xAsked = CompletableDeferred<Unit>()
    val aAsked = CompletableDeferred<Unit>()
    val x = Ask("x", RequestInput(interruptId = "ask_x", message = "?"))
    val a =
      node<Any?, String>("a") { _, _ ->
        xAsked.await()
        requestInput(interruptId = "ask_a", message = "?")
      }
    val b =
      node<Any?, String>("b") { _, _ ->
        aAsked.await()
        "b_done"
      }
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, b), Edge(Start, a), Edge(Start, x))),
        plugins =
          listOf(
            CallListener {
              if (it == "ask_x") xAsked.complete(Unit)
              if (it == "ask_a") aAsked.complete(Unit)
            }
          ),
      )
    session.advance(userMessage("go"))

    // Act: answer only `x`, so `a` replays still waiting.
    val events = session.turn(answer("ask_x", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: the turn's last checkpoint has `b` completed, not still running.
    val last = events.last { it.author == "wf" && it.actions.agentState != null }
    val nodes =
      assertIs<TypedData.MapValue>(
        assertIs<TypedData.MapValue>(last.actions.agentState).fields[NodeState.NODES_KEY]
      )
    assertEquals(
      TypedData.IntValue(NodeStatus.COMPLETED.code),
      assertIs<TypedData.MapValue>(nodes.fields["b"]).fields[NodeState.STATUS_KEY],
    )
    assertEquals(
      TypedData.IntValue(NodeStatus.WAITING.code),
      assertIs<TypedData.MapValue>(nodes.fields["a"]).fields[NodeState.STATUS_KEY],
    )
  }

  @Test
  fun resume_dispatchedChildThatOutputBeforeItsOwnChildAsked_holdsALaterSiblingUntilItsRerunEnds() {
    // Arrange: `p` runs `a` and `b` at once; `a` outputs, `b` outputs, then `a`'s child asks.
    var resumed = false
    val aOutput = CompletableDeferred<Unit>()
    val bRecorded = CompletableDeferred<Unit>()
    val inner = Ask("inner", RequestInput(interruptId = "ask_inner", message = "?"))
    val a =
      object : Node {
        override val name = "a"
        override val rerunOnResume = true

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit("a_out")
          aOutput.complete(Unit)
          if (!resumed) bRecorded.await()
          val unused = context.runNode(inner)
        }
      }
    val b =
      node<Any?, String>("b") { _, _ ->
        aOutput.await()
        "b_out"
      }
    val p =
      node<Any?, List<String>>("p", rerunOnResume = true) { ctx, _ ->
        val order = mutableListOf<String>()
        coroutineScope {
          listOf(
              async {
                val unused = ctx.runNode(a, runId = "a")
                order += "a"
              },
              async {
                val unused = ctx.runNode(b, runId = "b")
                order += "b"
              },
            )
            .awaitAll()
        }
        order
      }
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, p))),
        plugins = listOf(OutputListener { if (it == "wf@1/p@1/b@b") bRecorded.complete(Unit) }),
      )
    session.advance(userMessage("go"))
    resumed = true

    // Act
    val events = session.turn(answer("ask_inner", mapOf("result" to "x")), timeout = 5.seconds)

    // Assert: only `a`'s own events place it among `p`'s children, so `b` waits for `a`'s rerun.
    assertEquals(
      listOf<Any?>(listOf("a", "b")),
      events.filter { it.nodeInfo?.path == "wf@1/p@1" }.mapNotNull { it.output },
    )
  }

  @Test
  fun resume_predecessorsOfANonJoinNode_replayInTheOrderTheyFirstFinished() {
    // Arrange: `pay_bob` finishes first, so approve@1 asks about Bob and approve@2 about Alice.
    val bobAsked = CompletableDeferred<Unit>()
    val paid = mutableListOf<String>()
    val payAlice =
      node<Any?, String>("pay_alice") { _, _ ->
        bobAsked.await()
        "alice"
      }
    val payBob = node<Any?, String>("pay_bob") { _, _ -> "bob" }
    val approve =
      node<String, String>(
        "approve",
        requireConfirmation = { _, _ ->
          bobAsked.complete(Unit)
          true
        },
      ) { _, payee ->
        paid += payee
        "paid $payee"
      }
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, payAlice),
              Edge(Start, payBob),
              Edge(payAlice, approve),
              Edge(payBob, approve),
            ),
        )
      )
    fun payee(events: List<Event>): Any? =
      (events.flatMap { it.functionCalls() }.single().args[RequestInput.PAYLOAD_KEY] as Map<*, *>)[
        "args"]
    val firstAsk = session.turn(userMessage("go"))

    // Act: reject Bob's payment, then approve the next request.
    val secondAsk =
      session.turn(answer("wf_tool_confirmation:wf@1/approve@1", mapOf("confirmed" to false)))
    session.advance(answer("wf_tool_confirmation:wf@1/approve@2", mapOf("confirmed" to true)))

    // Assert: the replay keeps approve@1 on Bob, so only Alice is paid.
    assertEquals("bob", payee(firstAsk))
    assertEquals("alice", payee(secondAsk))
    assertEquals(listOf("alice"), paid)
  }

  @Test
  fun resume_replayedPathsOfDifferentLengths_reachANonJoinNodeInTheRecordedOrder() {
    // Arrange: Bob's path has an extra step, which a replay must also wait for.
    val bobAsked = CompletableDeferred<Unit>()
    val paid = mutableListOf<String>()
    val payAlice =
      node<Any?, String>("pay_alice") { _, _ ->
        bobAsked.await()
        "alice"
      }
    val payBob = node<Any?, String>("pay_bob") { _, _ -> "bob" }
    val checkBob = node<String, String>("check_bob") { _, payee -> payee }
    val approve =
      node<String, String>(
        "approve",
        requireConfirmation = { _, _ ->
          bobAsked.complete(Unit)
          true
        },
      ) { _, payee ->
        paid += payee
        "paid $payee"
      }
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, payAlice),
              Edge(Start, payBob),
              Edge(payBob, checkBob),
              Edge(payAlice, approve),
              Edge(checkBob, approve),
            ),
        )
      )
    session.advance(userMessage("go"))

    // Act: reject Bob's payment, then approve the next request.
    session.advance(answer("wf_tool_confirmation:wf@1/approve@1", mapOf("confirmed" to false)))
    session.advance(answer("wf_tool_confirmation:wf@1/approve@2", mapOf("confirmed" to true)))

    // Assert
    assertEquals(listOf("alice"), paid)
  }

  @Test
  fun resume_concurrentDynamicChildren_replayInTheOrderTheyFirstFinished() {
    // Arrange: `source_b` finishes first, and `parent` asks for input with the first result.
    val bFinished = CompletableDeferred<Unit>()
    val executed = mutableListOf<String>()
    val winners = mutableListOf<Any?>()
    val sourceA =
      node<Any?, String>("source_a") { _, _ ->
        bFinished.await()
        executed += "source_a"
        "result_a"
      }
    val sourceB =
      node<Any?, String>("source_b") { _, _ ->
        executed += "source_b"
        "result_b"
      }
    val hitl =
      node<Any?, String>("hitl", rerunOnResume = true) { ctx, input ->
        if ("req_h" !in ctx.resumeInputs) requestInput(interruptId = "req_h", message = "input h")
        "h_$input"
      }
    val parent =
      node<Any?, Any?>("parent", rerunOnResume = true) { ctx, _ ->
        val completedOrder = mutableListOf<Any?>()
        coroutineScope {
          val a = async {
            val result = ctx.runNode(sourceA, runId = "a")
            completedOrder += result
          }
          val b = async {
            val result = ctx.runNode(sourceB, runId = "b")
            completedOrder += result
            bFinished.complete(Unit)
          }
          awaitAll(a, b)
        }
        winners += completedOrder.first()
        ctx.runNode(hitl, nodeInput = completedOrder.first(), runId = "h")
      }
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, parent))))
    session.advance(userMessage("go"))
    check(executed == listOf("source_b", "source_a")) { "source_b must finish first" }
    executed.clear()
    winners.clear()

    // Act
    session.advance(answer("req_h", mapOf("text" to "response_h")))

    // Assert: both sources replay, `source_b` first, so the winner is still its result.
    assertEquals(emptyList<String>(), executed)
    assertEquals(listOf<Any?>("result_b"), winners)
  }

  @Test
  fun resume_dispatchedChildRerunAheadOfAnAnsweredReplay_doesNotHoldItBack() {
    // Arrange: `asker` and `ask_b` both ask; one message answers `asker` first.
    val bReturned = CompletableDeferred<Unit>()
    val asker =
      node<Any?, String>("asker", rerunOnResume = true) { ctx, _ ->
        if ("ask_a" !in ctx.resumeInputs) requestInput(interruptId = "ask_a", message = "?")
        // The rerun finishes only after `ask_b` replays.
        bReturned.await()
        "asker_out"
      }
    val askB = Ask("ask_b", RequestInput(interruptId = "ask_b", message = "?"))
    val parent =
      node<Any?, List<Any?>>("parent", rerunOnResume = true) { ctx, _ ->
        var interrupted: NodeInterruptedException? = null
        coroutineScope {
          val a = async {
            try {
              ctx.runNode(asker, runId = "a")
            } catch (e: NodeInterruptedException) {
              interrupted = e
              null
            }
          }
          val b = async {
            try {
              val result = ctx.runNode(askB, runId = "b")
              bReturned.complete(Unit)
              result
            } catch (e: NodeInterruptedException) {
              interrupted = e
              null
            }
          }
          val results = listOf(b.await(), a.await())
          interrupted?.let { throw it }
          results
        }
      }
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, parent))))
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(
        answers(answer("ask_a", mapOf("result" to "a")), answer("ask_b", mapOf("result" to "b"))),
        timeout = 5.seconds,
      )

    // Assert: `ask_b` replays while `asker` runs again, instead of waiting behind it.
    assertEquals(
      listOf<Any?>(listOf("b", "asker_out")),
      events.filter { it.nodeInfo?.path == "wf@1/parent@1" }.mapNotNull { it.output },
    )
  }

  @Test
  fun resume_handoffFromADispatchedAgent_letsTheNextChildReplayWithoutWaiting() {
    // Arrange: `n` runs `first`, which hands off to `second`, then `other`, then asks via `hitl`.
    val first = handsOff("first", "second")
    val second = OutputAgentNode("second", "second_out")
    val unusedRoot = DummyAgent(subAgents = listOf(first, second))
    val other = node<Any?, String>("other") { _, _ -> "other_out" }
    val hitl =
      node<Any?, String>("hitl", rerunOnResume = true) { ctx, _ ->
        if ("ask_n" !in ctx.resumeInputs) requestInput(interruptId = "ask_n", message = "?")
        "answered"
      }
    val n =
      node<Any?, List<Any?>>("n", rerunOnResume = true) { ctx, _ ->
        listOf(ctx.runNode(first), ctx.runNode(other), ctx.runNode(hitl))
      }
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, n))))
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_n", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: each hop of the handoff releases its own place, so `other` replays at once.
    assertEquals(
      listOf<Any?>(listOf("second_out", "other_out", "answered")),
      events.filter { it.nodeInfo?.path == "wf@1/n@1" }.mapNotNull { it.output },
    )
  }

  @Test
  fun resume_replayThatOutputAndHandedOffToASiblingUnderAConcurrencyLimit_doesNotDeadlock() {
    // Arrange: one node at a time; `a` outputs and hands off to its sibling `b` in one event, then
    // `w` asks, and once answered holds the only slot until `a` replays.
    val aReplayed = CompletableDeferred<Unit>()
    var resumed = false
    val a = OutputsAndHandsOff("a", "a_out", "b")
    val b = OutputAgentNode("b", "b_out")
    val unusedRoot = DummyAgent(subAgents = listOf(a, b))
    val w =
      node<Any?, String>("w", rerunOnResume = true) { ctx, _ ->
        if ("ask_w" !in ctx.resumeInputs) requestInput(interruptId = "ask_w", message = "?")
        aReplayed.await()
        "w_done"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, w), Edge(a, join), Edge(w, join)),
          maxConcurrency = 1,
        ),
        plugins =
          listOf(OutputListener { if (resumed && it == "wf@1/b@1") aReplayed.complete(Unit) }),
      )
    session.advance(userMessage("go"))
    resumed = true

    // Act
    val events = session.turn(answer("ask_w", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: `a` replays without a slot and gives up its place before `b`'s hop waits.
    assertEquals(
      mapOf("a" to "b_out", "w" to "w_done"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_agentDelegatingItsOutputThenHandingOffToASiblingUnderAConcurrencyLimit_doesNotDeadlock() {
    // Arrange: one node at a time; `a`'s output comes from its `runNode` child, then `a` hands off
    // to its sibling `b`.
    val a = DelegatesThenHandsOff("a", node<Any?, String>("child") { _, _ -> "child_out" }, "b")
    val b = OutputAgentNode("b", "b_out")
    val unusedRoot = DummyAgent(subAgents = listOf(a, b))
    val w = Ask("w", RequestInput(interruptId = "ask_w", message = "?"))
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, w), Edge(a, join), Edge(w, join)),
          maxConcurrency = 1,
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_w", mapOf("result" to "w_out")), timeout = 5.seconds)

    // Assert: `a`'s replay starts, as its own place does not block its hop to `b`.
    assertEquals(
      mapOf("a" to "b_out", "w" to "w_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_singleTurnSubAgentHandingBackToItsParentUnderAConcurrencyLimit_doesNotDeadlock() {
    // Arrange: one node at a time; single-turn `router` hands off to its sub-agent `helper`, which
    // outputs and hands back.
    val helper =
      object : BaseAgent(name = "helper") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit("helper_out")
          emit(Event(actions = EventActions(transferToAgent = "router")))
        }
      }
    val router =
      LlmAgent(
        name = "router",
        model =
          DummyModel.createSequential(
            "m",
            listOf(
              modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "helper")),
              LlmResponse(content = modelMessage("router_again")),
            ),
          ),
        subAgents = listOf(helper),
        mode = AgentMode.SINGLE_TURN,
      )
    val w = Ask("w", RequestInput(interruptId = "ask_w", message = "?"))
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, router), Edge(Start, w), Edge(router, join), Edge(w, join)),
          maxConcurrency = 1,
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_w", mapOf("result" to "w_out")), timeout = 5.seconds)

    // Assert: `router@1` gives up its place before `router@2` runs on the workflow's context.
    assertEquals(
      mapOf("router" to "router_again", "w" to "w_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_singleTurnHandoffToASiblingWithAStricterSchemaUnderAConcurrencyLimit_replaysTheReply() {
    // Arrange: single-turn `router`, which has no output schema, hands off to its sibling
    // `billing`, whose schema the plain reply does not match; `asker` asks about `router`'s output.
    val billing =
      LlmAgent(
        name = "billing",
        model =
          DummyModel.createSequential(
            "m",
            listOf(LlmResponse(content = modelMessage("from billing"))),
          ),
        mode = AgentMode.CHAT,
        outputSchema =
          Schema(type = Type.OBJECT, properties = mapOf("a" to Schema(type = Type.STRING))),
      )
    val router =
      LlmAgent(
        name = "router",
        model =
          DummyModel.createSequential(
            "m",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "billing"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val unusedRoot = DummyAgent(subAgents = listOf(router, billing))
    val asker =
      node<Any?, String>("asker", rerunOnResume = true) { ctx, input ->
        if ("ask_a" !in ctx.resumeInputs) requestInput(interruptId = "ask_a", message = "?")
        "answered:$input"
      }
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, router), Edge(router, asker)),
          maxConcurrency = 1,
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_a", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: the hold check reads `billing`'s reply as `router`'s, which has no schema to fail.
    assertEquals(
      listOf<Any?>("answered:from billing"),
      events.filter { it.nodeInfo?.path == "wf@1/asker@1" }.mapNotNull { it.output },
    )
  }

  @Test
  fun resume_rerunWaitingOnAnEarlierReplayUnderAConcurrencyLimit_doesNotDeadlock() {
    // Arrange: one node at a time; `a` and `b` ask, and one message answers `b` ahead of `a`.
    val aReplayed = CompletableDeferred<Unit>()
    var resumed = false
    val a = Ask("a", RequestInput(interruptId = "ask_a", message = "?"))
    val b =
      node<Any?, String>("b", rerunOnResume = true) { ctx, _ ->
        if ("ask_b" !in ctx.resumeInputs) requestInput(interruptId = "ask_b", message = "?")
        // The rerun holds the only slot until `a` replays.
        aReplayed.await()
        "B"
      }
    val join = JoinNode("j")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, b), Edge(a, join), Edge(b, join)),
          maxConcurrency = 1,
        ),
        plugins =
          listOf(OutputListener { if (resumed && it == "wf@1/a@1") aReplayed.complete(Unit) }),
      )
    session.advance(userMessage("go"))
    resumed = true

    // Act
    val events =
      session.turn(
        answers(answer("ask_b", mapOf("ok" to true)), answer("ask_a", mapOf("result" to "A"))),
        timeout = 5.seconds,
      )

    // Assert
    assertEquals(
      mapOf("a" to "A", "b" to "B"),
      events.single { it.nodeInfo?.path == "wf@1/j@1" }.output,
    )
  }

  @Test
  fun retry_nodeThatFailedAfterItsOutput_holdsBackReplaysThatFinishedAfterIt() {
    // Arrange: on the first attempt `x` outputs, `y` finishes, and `x` fails once `z` starts.
    val xOutputSent = CompletableDeferred<Unit>()
    val zStarted = CompletableDeferred<Unit>()
    val x = OutputsThenFailsOnce("x", xOutputSent, failWhen = zStarted)
    val y =
      node<Any?, String>("y") { _, _ ->
        xOutputSent.await()
        "y"
      }
    val z =
      node<Any?, String>("z") { _, _ ->
        zStarted.complete(Unit)
        "z"
      }
    val join = JoinNode("j")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, x), Edge(Start, y), Edge(y, z), Edge(x, join), Edge(z, join)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, sub))))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert: on the retry, `y` replays only after `x`'s rerun completes.
    val xRerun = events.indexOfFirst {
      it.nodeInfo?.path == "wf@1/sub@1/x@1" && it.output == "second"
    }
    assertTrue(
      xRerun in
        0 until events.indexOfLast { it.nodeInfo?.path == "wf@1/sub@1/y@1" && it.output == "y" }
    )
    assertEquals(
      mapOf("x" to "second", "z" to "z"),
      events.single { it.nodeInfo?.path == "wf@1/sub@1/j@1" }.output,
    )
  }

  @Test
  fun resume_resolvedTransfersUnderAConcurrencyLimit_neitherDeadlockNorOverrunTheLimit() {
    // Arrange: one node at a time; `a1` and `a2` hand off to sub-agents that ask; `b` feeds `c`.
    var running = 0
    var peak = 0
    suspend fun occupy() {
      running += 1
      peak = maxOf(peak, running)
      delay(50.milliseconds)
      running -= 1
    }
    val a1 = approveThenTransfer("a1", AskingAgentNode("sub1", "sub1_done", onAnswer = ::occupy))
    val a2 = approveThenTransfer("a2", AskingAgentNode("sub2", "sub2_done", onAnswer = ::occupy))
    val b =
      node<Any?, String>("b", rerunOnResume = true) { ctx, _ ->
        if ("ask_b" !in ctx.resumeInputs) requestInput(interruptId = "ask_b", message = "?")
        occupy()
        "b_done"
      }
    val c =
      node<Any?, String>("c") { _, _ ->
        occupy()
        "c_done"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, a1),
              Edge(Start, a2),
              Edge(Start, b),
              Edge(b, c),
              Edge(a1, join),
              Edge(a2, join),
              Edge(c, join),
            ),
          maxConcurrency = 1,
        )
      )
    val first = session.turn(userMessage("go"))
    fun approval(author: String) =
      answer(
        checkNotNull(
          first.filter { it.author == author }.flatMap { it.functionCalls() }.single().id
        ),
        mapOf("ok" to true),
        name = "approve",
      )
    session.advance(approval("a1"))
    session.advance(approval("a2"))

    // Act: answer `b` and both sub-agents in one message.
    val events =
      session.turn(
        answers(
          answer("ask_b", mapOf("ok" to true)),
          answer("ask_sub1", mapOf("ok" to true)),
          answer("ask_sub2", mapOf("ok" to true)),
        ),
        timeout = 5.seconds,
      )

    // Assert: each resolved transfer waits for its turn, then holds the slot while its target runs.
    assertEquals(
      mapOf("a1" to "sub1_done", "a2" to "sub2_done", "c" to "c_done"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
    assertEquals(1, peak)
  }

  @Test
  fun resume_slowRerunAfterItsAnswer_doesNotHoldBackTheReplayOfALaterSibling() {
    inBothResumabilityModes { resumable ->
      // Arrange: `job` and `r` ask; one message answers `job` first, placing it ahead of `r`.
      val calls = mutableListOf<String>()
      val rReplayed = CompletableDeferred<Unit>()
      val job =
        node<Any?, String>("job", rerunOnResume = true) { ctx, _ ->
          if ("approve" !in ctx.resumeInputs) {
            requestInput(interruptId = "approve", message = "approve?")
          }
          // The rerun waits for `after_r`, which starts only after `r` replays.
          rReplayed.await()
          calls += "job"
          "job_done"
        }
      val r = Ask("r", RequestInput(interruptId = "ask_r", message = "?"))
      val afterR =
        node<Any?, String>("after_r") { _, input ->
          calls += "after_r"
          rReplayed.complete(Unit)
          "after $input"
        }
      val join = JoinNode("join")
      val session =
        WorkflowSession(
          Workflow(
            name = "wf",
            edges =
              listOf(
                Edge(Start, job),
                Edge(Start, r),
                Edge(r, afterR),
                Edge(job, join),
                Edge(afterR, join),
              ),
          ),
          resumable = resumable,
        )
      session.advance(userMessage("go"))

      // Act
      val events =
        session.turn(
          answers(
            answer("approve", mapOf("ok" to true)),
            answer("ask_r", mapOf("result" to "r_out")),
          ),
          timeout = 5.seconds,
        )

      // Assert: `job` gives up its pause place on start, so `r` replays and `after_r` unblocks it.
      assertEquals(listOf("after_r", "job"), calls)
      assertEquals(
        mapOf("job" to "job_done", "after_r" to "after r_out"),
        events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
      )
    }
  }

  @Test
  fun resume_parallelRequestsAnsweredInOneMessage_doNotDeadlock() {
    inBothResumabilityModes { resumable ->
      // Arrange: `confirm` and `approve` ask on parallel branches beside a three-step chain.
      fun passthrough(name: String) = node<Any?, Any?>(name) { _, input -> input }
      fun pause(name: String) =
        node<Any?, Any?>(name, rerunOnResume = true) { ctx, input ->
          if (name !in ctx.resumeInputs) requestInput(interruptId = name, message = "$name?")
          input
        }
      val fork = passthrough("fork")
      val prepare = passthrough("prepare")
      val approve = pause("approve")
      val confirm = pause("confirm")
      val step0 = passthrough("step0")
      val step1 = passthrough("step1")
      val step2 = passthrough("step2")
      val join = JoinNode("join")
      val session =
        WorkflowSession(
          Workflow(
            name = "wf",
            edges =
              listOf(
                Edge(Start, fork),
                Edge(fork, step0),
                Edge(fork, prepare),
                Edge(fork, confirm),
                Edge(step0, step1),
                Edge(step1, step2),
                Edge(step2, join),
                Edge(prepare, approve),
                Edge(approve, join),
                Edge(confirm, join),
              ),
          ),
          resumable = resumable,
        )
      val first = session.turn(userMessage("go"))
      val asked = first.flatMap { it.functionCalls() }.mapNotNull { it.id }.toSet()
      check(asked == setOf("approve", "confirm")) { "expected approve and confirm, got $asked" }

      // Act
      val events =
        session.turn(
          answers(answer("confirm", mapOf("ok" to true)), answer("approve", mapOf("ok" to true))),
          timeout = 5.seconds,
        )

      // Assert: nothing asks again, and the join gets all three branches.
      assertEquals(emptyList<FunctionCall>(), events.flatMap { it.functionCalls() })
      val joined = events.single { it.nodeInfo?.path == "wf@1/join@1" }.output as Map<*, *>
      assertEquals(setOf("step2", "approve", "confirm"), joined.keys)
    }
  }

  @Test
  fun resume_parallelNestedWorkflowsOneOfThemAnswered_doNotDeadlock() {
    inBothResumabilityModes { resumable ->
      // Arrange: `checks` finishes and feeds `report`, while `review` pauses on `gate`.
      fun passthrough(name: String) = node<Any?, Any?>(name) { _, input -> input }
      val gate =
        node<Any?, Any?>("gate", rerunOnResume = true) { ctx, input ->
          if ("gate" !in ctx.resumeInputs) requestInput(interruptId = "gate", message = "gate?")
          input
        }
      val lint = passthrough("lint")
      val test = passthrough("test")
      val checks = Workflow(name = "checks", edges = listOf(Edge(Start, lint), Edge(lint, test)))
      val record = passthrough("record")
      val review = Workflow(name = "review", edges = listOf(Edge(Start, gate), Edge(gate, record)))
      val fork = passthrough("fork")
      val report = passthrough("report")
      val join = JoinNode("join")
      val session =
        WorkflowSession(
          Workflow(
            name = "wf",
            edges =
              listOf(
                Edge(Start, fork),
                Edge(fork, checks),
                Edge(fork, review),
                Edge(checks, report),
                Edge(report, join),
                Edge(review, join),
              ),
          ),
          resumable = resumable,
        )
      val first = session.turn(userMessage("go"))
      val asked = first.flatMap { it.functionCalls() }.mapNotNull { it.id }
      check(asked == listOf("gate")) { "expected gate, got $asked" }

      // Act
      val events = session.turn(answer("gate", mapOf("ok" to true)), timeout = 5.seconds)

      // Assert: nothing asks again, and the join gets both branches.
      assertEquals(emptyList<FunctionCall>(), events.flatMap { it.functionCalls() })
      val joined = events.single { it.nodeInfo?.path == "wf@1/join@1" }.output as Map<*, *>
      assertEquals(setOf("report", "review"), joined.keys)
    }
  }

  @Test
  fun resume_transferTargetRunningAgainAfterItsAnswer_doesNotHoldBackALaterReplay() {
    // Arrange: `a` hands off to `sub`, which asks before `r`; one message answers `sub` first.
    val subAsked = CompletableDeferred<Unit>()
    val rReplayed = CompletableDeferred<Unit>()
    val sub = AskingAgentNode("sub", "sub_done", onAnswer = { rReplayed.await() })
    val a = handsOff("a", "sub", subAgents = listOf(sub))
    val r = AsksAfter("r", "ask_r", subAsked)
    val afterR =
      node<Any?, String>("after_r") { _, input ->
        rReplayed.complete(Unit)
        "after $input"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, a),
              Edge(Start, r),
              Edge(r, afterR),
              Edge(a, join),
              Edge(afterR, join),
            ),
        ),
        plugins = listOf(CallListener { if (it == "ask_sub") subAsked.complete(Unit) }),
      )
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(
        answers(
          answer("ask_sub", mapOf("ok" to true)),
          answer("ask_r", mapOf("result" to "r_out")),
        ),
        timeout = 5.seconds,
      )

    // Assert: `a`'s transfer replay releases its place before running `sub`, so `r` replays first.
    assertEquals(
      mapOf("a" to "sub_done", "after_r" to "after r_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_nestedWorkflowThatOutputThenPaused_doesNotHoldBackALaterReplayForItsRerun() {
    // Arrange: in `sub`, terminal `draft` outputs, then `approve` asks; `other` finishes after.
    val draftRecorded = CompletableDeferred<Unit>()
    val approveAsked = CompletableDeferred<Unit>()
    val reviewed = CompletableDeferred<Unit>()
    val draft = node<Any?, String>("draft") { _, _ -> "draft_out" }
    val approve =
      node<Any?, Unit>("approve", rerunOnResume = true) { ctx, _ ->
        if ("approve" !in ctx.resumeInputs) {
          draftRecorded.await()
          requestInput(interruptId = "approve", message = "ok?")
        }
        // The rerun waits for `review`, which starts only after `other` replays.
        reviewed.await()
      }
    val sub = Workflow(name = "sub", edges = listOf(Edge(Start, draft), Edge(Start, approve)))
    val other =
      node<Any?, String>("other") { _, _ ->
        approveAsked.await()
        "other_out"
      }
    val review =
      node<Any?, String>("review", rerunOnResume = true) { ctx, input ->
        if ("review" !in ctx.resumeInputs) requestInput(interruptId = "review", message = "ok?")
        reviewed.complete(Unit)
        "reviewed $input"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, sub),
              Edge(Start, other),
              Edge(other, review),
              Edge(sub, join),
              Edge(review, join),
            ),
        ),
        plugins =
          listOf(
            OutputListener { if (it == "wf@1/sub@1/draft@1") draftRecorded.complete(Unit) },
            CallListener { if (it == "approve") approveAsked.complete(Unit) },
          ),
      )
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(
        answers(answer("approve", mapOf("ok" to true)), answer("review", mapOf("ok" to true))),
        timeout = 5.seconds,
      )

    // Assert: `sub` gave up the place where it output, so `other` replays during its rerun.
    assertEquals(
      mapOf("sub" to "draft_out", "review" to "reviewed other_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_transferReplayUnderAConcurrencyLimit_runsItsTargetWithoutASlot() {
    // Arrange: one node at a time; `billing`, the sibling `triage` hands off to, asks; `b` asks.
    val gauge = ConcurrencyGauge()
    val triage = handsOff("triage", "billing")
    val billing = AskingAgentNode("billing", "billing_done", onAnswer = gauge::occupy)
    val unusedRoot = DummyAgent(subAgents = listOf(triage, billing))
    val b =
      node<Any?, String>("b", rerunOnResume = true) { ctx, _ ->
        if ("ask_b" !in ctx.resumeInputs) requestInput(interruptId = "ask_b", message = "?")
        gauge.occupy()
        "b_done"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, triage), Edge(Start, b), Edge(triage, join), Edge(b, join)),
          maxConcurrency = 1,
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(
        answers(answer("ask_billing", mapOf("ok" to true)), answer("ask_b", mapOf("ok" to true))),
        timeout = 5.seconds,
      )

    // Assert: `billing` runs again under `triage`'s replay beside `b`, which holds the only slot.
    assertEquals(
      mapOf("triage" to "billing_done", "b" to "b_done"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
    assertEquals(2, gauge.peak)
  }

  @Test
  fun resume_transferTargetRunningAgainBesideAReplay_reachesANonJoinSuccessorAfterIt() {
    // Arrange: `a` hands off to `sub`, which asks, and `r` asks; one message answers `sub` first.
    val received = mutableListOf<Any?>()
    val sub = AskingAgentNode("sub", "sub_done")
    val a = handsOff("a", "sub", subAgents = listOf(sub))
    val r = Ask("r", RequestInput(interruptId = "ask_r", message = "?"))
    val s =
      node<Any?, String>("s") { _, input ->
        received += input
        "s $input"
      }
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, r), Edge(a, s), Edge(r, s)),
        )
      )
    session.advance(userMessage("go"))

    // Act
    session.advance(
      answers(answer("ask_sub", mapOf("ok" to true)), answer("ask_r", mapOf("result" to "r_out")))
    )

    // Assert: `sub`'s new output reaches `s` after `r`'s replayed answer.
    assertEquals(listOf<Any?>("r_out", "sub_done"), received)
  }

  @Test
  fun resume_handoffToASiblingThatIsAlsoAGraphNode_doesNotHoldBackLaterReplays() {
    // Arrange: `triage` hands off to `billing`, a later graph node, before `report` finishes.
    val billingRecorded = CompletableDeferred<Unit>()
    val triage = handsOff("triage", "billing")
    val billing = OutputAgentNode("billing", "billing_out")
    val unusedRoot = DummyAgent(subAgents = listOf(triage, billing))
    val report =
      node<Any?, String>("report") { _, _ ->
        billingRecorded.await()
        "report_out"
      }
    val hitl =
      node<Any?, String>("hitl", rerunOnResume = true) { ctx, input ->
        if ("ask_h" !in ctx.resumeInputs) requestInput(interruptId = "ask_h", message = "?")
        "hitl $input"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, triage),
              Edge(Start, report),
              Edge(report, hitl),
              Edge(triage, join),
              Edge(hitl, join),
              Edge(join, billing),
            ),
        ),
        plugins =
          listOf(OutputListener { if (it == "wf@1/billing@1") billingRecorded.complete(Unit) }),
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_h", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: the handoff's replay releases `billing@1`, so `report` replays without waiting.
    assertEquals(
      mapOf("triage" to "billing_out", "hitl" to "hitl report_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_twoHopHandoffThroughASiblingThatIsAlsoAGraphNode_doesNotHoldBackLaterReplays() {
    // Arrange: `triage` hands off to `mid`, which hands off to `end`; a later graph node is `mid`.
    val endRecorded = CompletableDeferred<Unit>()
    val triage = handsOff("triage", "mid")
    val end = OutputAgentNode("end", "end_out")
    val unusedRoot = DummyAgent(subAgents = listOf(triage, handsOff("mid", "end"), end))
    val mid = node<Any?, String>("mid") { _, _ -> "mid_out" }
    val report =
      node<Any?, String>("report") { _, _ ->
        endRecorded.await()
        "report_out"
      }
    val hitl =
      node<Any?, String>("hitl", rerunOnResume = true) { ctx, input ->
        if ("ask_h" !in ctx.resumeInputs) requestInput(interruptId = "ask_h", message = "?")
        "hitl $input"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, triage),
              Edge(Start, report),
              Edge(report, hitl),
              Edge(triage, join),
              Edge(hitl, join),
              Edge(join, mid),
            ),
        ),
        plugins = listOf(OutputListener { if (it == "wf@1/end@1") endRecorded.complete(Unit) }),
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_h", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: each hop of the handoff replays in turn, so `report` replays without waiting.
    assertEquals(
      mapOf("triage" to "end_out", "hitl" to "hitl report_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun retry_childDispatchedFromTheWorkflowContext_waitsForAGraphNodeRecordedAheadOfIt() {
    // Arrange: `x` outputs, `helper` runs `child` on the workflow's context, then `x` fails once.
    val xOutputSent = CompletableDeferred<Unit>()
    val childDone = CompletableDeferred<Unit>()
    val x = OutputsThenFailsOnce("x", xOutputSent, failWhen = childDone)
    val child = node<Any?, String>("child") { _, _ -> "child_done" }
    var helperRuns = 0
    val helper =
      node<Any?, Any?>("helper") { ctx, _ ->
        helperRuns += 1
        xOutputSent.await()
        val result = checkNotNull(ctx.parent).runNode(child, runId = "c")
        if (helperRuns == 1) {
          childDone.complete(Unit)
          awaitCancellation()
        }
        result
      }
    val join = JoinNode("j")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, x), Edge(Start, helper), Edge(x, join), Edge(helper, join)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, sub))))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert: `child` replays only after `x`'s rerun, which finished ahead of it on the first try.
    val xRerun = events.indexOfFirst {
      it.nodeInfo?.path == "wf@1/sub@1/x@1" && it.output == "second"
    }
    val helperOutput = events.indexOfFirst {
      it.nodeInfo?.path == "wf@1/sub@1/helper@1" && it.output == "child_done"
    }
    assertTrue(xRerun in 0 until helperOutput, "x rerun at $xRerun, helper output at $helperOutput")
    assertEquals(
      mapOf("x" to "second", "helper" to "child_done"),
      events.single { it.nodeInfo?.path == "wf@1/sub@1/j@1" }.output,
    )
  }

  @Test
  fun resume_agentThatOutputAndHandedOffToASibling_doesNotWaitForItsOwnPlace() {
    // Arrange: `a` outputs and hands off to its sibling `b` in one event; `w` asks beside it.
    val a = OutputsAndHandsOff("a", "a_out", "b")
    val b = OutputAgentNode("b", "b_out")
    val unusedRoot = DummyAgent(subAgents = listOf(a, b))
    val w = Ask("w", RequestInput(interruptId = "ask_w", message = "?"))
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, w), Edge(a, join), Edge(w, join)),
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_w", mapOf("result" to "w_out")), timeout = 5.seconds)

    // Assert: `a`'s place is its own finish, which `b`'s replayed hop must not wait behind.
    assertEquals(
      mapOf("a" to "b_out", "w" to "w_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_agentDelegatingItsOutputToAChildThenHandingOffToASibling_doesNotWaitForItsOwnPlace() {
    // Arrange: `a`'s output comes from its `runNode` child, then `a` hands off to its sibling `b`.
    val a = DelegatesThenHandsOff("a", node<Any?, String>("child") { _, _ -> "child_out" }, "b")
    val b = OutputAgentNode("b", "b_out")
    val unusedRoot = DummyAgent(subAgents = listOf(a, b))
    val w = Ask("w", RequestInput(interruptId = "ask_w", message = "?"))
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, w), Edge(a, join), Edge(w, join)),
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_w", mapOf("result" to "w_out")), timeout = 5.seconds)

    // Assert: `a` gives up its place before `b`'s hop waits for its turn.
    assertEquals(
      mapOf("a" to "b_out", "w" to "w_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_agentThatOutputThenHandedOffAlongATwoHopSiblingChain_doesNotWaitForItsOwnPlace() {
    // Arrange: `a` outputs and hands off to its sibling `b`, which hands off to its sibling `c`.
    val a = OutputsAndHandsOff("a", "a_out", "b")
    val c = OutputAgentNode("c", "c_out")
    val unusedRoot = DummyAgent(subAgents = listOf(a, handsOff("b", "c"), c))
    val w = Ask("w", RequestInput(interruptId = "ask_w", message = "?"))
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, a), Edge(Start, w), Edge(a, join), Edge(w, join)),
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_w", mapOf("result" to "w_out")), timeout = 5.seconds)

    // Assert: `a` gives up its place before the first hop, and `b` before `c`'s.
    assertEquals(
      mapOf("a" to "c_out", "w" to "w_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_singleTurnSubAgentHandingBackToItsParent_doesNotWaitForTheParentsPlace() {
    // Arrange: single-turn `router` hands off to its sub-agent `helper`, which outputs and hands
    // back.
    val helper =
      object : BaseAgent(name = "helper") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
          emit("helper_out")
          emit(Event(actions = EventActions(transferToAgent = "router")))
        }
      }
    val router =
      LlmAgent(
        name = "router",
        model =
          DummyModel.createSequential(
            "m",
            listOf(
              modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "helper")),
              LlmResponse(content = modelMessage("router_again")),
            ),
          ),
        subAgents = listOf(helper),
        mode = AgentMode.SINGLE_TURN,
      )
    val w = Ask("w", RequestInput(interruptId = "ask_w", message = "?"))
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, router), Edge(Start, w), Edge(router, join), Edge(w, join)),
        )
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_w", mapOf("result" to "w_out")), timeout = 5.seconds)

    // Assert: `router@1` gives up its place before `router@2` runs on the workflow's context.
    assertEquals(
      mapOf("router" to "router_again", "w" to "w_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_singleTurnHandoffToASiblingWithAStricterSchema_replaysTheReply() {
    // Arrange: single-turn `router`, which has no output schema, hands off to its sibling
    // `billing`, whose schema the plain reply does not match; `asker` asks about `router`'s output.
    val billing =
      LlmAgent(
        name = "billing",
        model =
          DummyModel.createSequential(
            "m",
            listOf(LlmResponse(content = modelMessage("from billing"))),
          ),
        mode = AgentMode.CHAT,
        outputSchema =
          Schema(type = Type.OBJECT, properties = mapOf("a" to Schema(type = Type.STRING))),
      )
    val router =
      LlmAgent(
        name = "router",
        model =
          DummyModel.createSequential(
            "m",
            listOf(modelFunctionCallResponse("transfer_to_agent", mapOf("agent_name" to "billing"))),
          ),
        mode = AgentMode.SINGLE_TURN,
      )
    val unusedRoot = DummyAgent(subAgents = listOf(router, billing))
    val asker =
      node<Any?, String>("asker", rerunOnResume = true) { ctx, input ->
        if ("ask_a" !in ctx.resumeInputs) requestInput(interruptId = "ask_a", message = "?")
        "answered:$input"
      }
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, router), Edge(router, asker)))
      )
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_a", mapOf("ok" to true)), timeout = 5.seconds)

    // Assert: `billing`'s reply replays as `router`'s, which has no schema to fail.
    assertEquals(
      listOf<Any?>("answered:from billing"),
      events.filter { it.nodeInfo?.path == "wf@1/asker@1" }.mapNotNull { it.output },
    )
  }

  @Test
  fun resume_workflowContextChildThatPausedThroughItsChild_givesUpItsPlaceWhenItRunsAgain() {
    // Arrange: `triage` hands off to its sibling `desk`, whose child `clerk` asks before `r`.
    val clerkAsked = CompletableDeferred<Unit>()
    val rReplayed = CompletableDeferred<Unit>()
    val clerk =
      node<Any?, String>("clerk", rerunOnResume = true) { ctx, _ ->
        if ("ask_clerk" !in ctx.resumeInputs) requestInput(interruptId = "ask_clerk", message = "?")
        // The rerun waits for `after_r`, which starts only after `r` replays.
        rReplayed.await()
        "clerk_done"
      }
    val triage = handsOff("triage", "desk")
    val desk = DispatchingAgentNode("desk", clerk)
    val unusedRoot = DummyAgent(subAgents = listOf(triage, desk))
    val r = AsksAfter("r", "ask_r", clerkAsked)
    val afterR =
      node<Any?, String>("after_r") { _, input ->
        rReplayed.complete(Unit)
        "after $input"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, triage),
              Edge(Start, r),
              Edge(r, afterR),
              Edge(triage, join),
              Edge(afterR, join),
            ),
        ),
        plugins = listOf(CallListener { if (it == "ask_clerk") clerkAsked.complete(Unit) }),
      )
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(
        answers(
          answer("ask_clerk", mapOf("ok" to true)),
          answer("ask_r", mapOf("result" to "r_out")),
        ),
        timeout = 5.seconds,
      )

    // Assert: `desk` runs again without holding back `r`'s replay.
    assertEquals(
      mapOf("triage" to "clerk_done", "after_r" to "after r_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun resume_replayUnderAConcurrencyLimit_waitsWithoutASlotUntilASiblingRerunReleasesItsPlace() {
    // Arrange: one node at a time; sibling `billing` (behind `triage`) and `r` both ask.
    val rReplayed = CompletableDeferred<Unit>()
    val triage = handsOff("triage", "billing")
    val billing = AskingAgentNode("billing", "billing_done", onAnswer = { rReplayed.await() })
    val unusedRoot = DummyAgent(subAgents = listOf(triage, billing))
    val r = Ask("r", RequestInput(interruptId = "ask_r", message = "?"))
    val afterR =
      node<Any?, String>("after_r") { _, input ->
        rReplayed.complete(Unit)
        "after $input"
      }
    val join = JoinNode("join")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, triage),
              Edge(Start, r),
              Edge(r, afterR),
              Edge(triage, join),
              Edge(afterR, join),
            ),
          maxConcurrency = 1,
        )
      )
    session.advance(userMessage("go"))

    // Act: answer `billing` first, so `r` waits until `billing`'s rerun releases its place.
    val events =
      session.turn(
        answers(
          answer("ask_billing", mapOf("ok" to true)),
          answer("ask_r", mapOf("result" to "r_out")),
        ),
        timeout = 5.seconds,
      )

    // Assert: `r` waits without a slot, so `billing` reruns, and `after_r` unblocks it.
    assertEquals(
      mapOf("triage" to "billing_done", "after_r" to "after r_out"),
      events.single { it.nodeInfo?.path == "wf@1/join@1" }.output,
    )
  }

  @Test
  fun retry_dispatcherThatSkipsAReplayedChildOnItsRetry_stillReleasesTheNextOne() {
    // Arrange: on the resume, `parent`'s first attempt replays `a` and fails; its retry skips `a`.
    var failAfterA = false
    val a = node<Any?, String>("a") { _, _ -> "result_a" }
    val b = node<Any?, String>("b") { _, _ -> "result_b" }
    val hitl =
      node<Any?, String>("hitl", rerunOnResume = true) { ctx, _ ->
        if ("req_h" !in ctx.resumeInputs) requestInput(interruptId = "req_h", message = "?")
        "done"
      }
    val parent =
      node<Any?, String>(
        "parent",
        rerunOnResume = true,
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      ) { ctx, _ ->
        if (ctx.attemptCount == 1) {
          val unused = ctx.runNode(a, runId = "a")
          if (failAfterA) throw TestNodeException("fails after replaying a")
        }
        val second = ctx.runNode(b, runId = "b") as String
        val unused = ctx.runNode(hitl, runId = "h")
        second
      }
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, parent))))
    session.advance(userMessage("go"))
    failAfterA = true

    // Act
    val events = session.turn(answer("req_h", mapOf("ok" to true)))

    // Assert: `b` replays without waiting for `a`, which the first attempt already replayed.
    assertEquals(
      listOf<Any?>("result_b"),
      events.filter { it.nodeInfo?.path == "wf@1/parent@1" }.mapNotNull { it.output },
    )
  }

  @Test
  fun retry_retriedNode_replaysItsNamedChildAndRerunsAnAnonymousOne() {
    // Arrange: the dispatcher's first attempt runs both children, then fails.
    val named = RunCountingEmitter("named", "named_out")
    val anonymous = RunCountingEmitter("anonymous", "anonymous_out")
    val dispatcher = DispatchThenFailOnce("dispatch", named, anonymous)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the named child keeps its path and replays; the anonymous one gets a fresh id and
    // runs again.
    assertEquals(1, named.runs)
    assertEquals(2, anonymous.runs)
    assertTrue(events.any { it.nodeInfo?.path == "wf@1/dispatch@1/anonymous@2" })
    val dispatchOutput = events.single {
      it.nodeInfo?.path == "wf@1/dispatch@1" && it.output != null
    }
    assertEquals(listOf("named_out", "anonymous_out"), dispatchOutput.output)
  }

  @Test
  fun retry_retriedNode_replaysANamedChildThatFinishedWithoutOutput() {
    // Arrange: the dispatcher's first attempt runs both children, then fails; `named` emits
    // nothing.
    val named = RunCountingEmitter("named", null)
    val anonymous = RunCountingEmitter("anonymous", "anonymous_out")
    val dispatcher = DispatchThenFailOnce("dispatch", named, anonymous)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    WorkflowSession(workflow).advance(userMessage("go"))

    // Assert
    assertEquals(1, named.runs)
  }

  @Test
  fun runNode_sameExplicitRunIdAfterAnInterrupt_replaysTheWaitingChild() {
    // Arrange: the first call's interrupt is caught, and the node calls the same child again.
    val ask = YieldsThenAsks("ask", "ask_1")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, RedispatchAfterInterrupt("caller", ask))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the second call replays the waiting child instead of asking again.
    assertEquals(1, ask.runs)
    val requests = events.filter { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    assertEquals(1, requests.size)
  }

  @Test
  fun runNode_sameExplicitRunIdAfterAnInterruptOnAWaitForOutputChild_replaysTheWaitingChild() {
    // Arrange: `ask` waits for output, so only its interrupt keeps its run for the second call.
    val ask = YieldsThenAsks("ask", "ask_1", waitForOutput = true)
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, RedispatchAfterInterrupt("caller", ask))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the second call replays the waiting child instead of asking again.
    assertEquals(1, ask.runs)
    val requests = events.filter { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    assertEquals(1, requests.size)
  }

  @Test
  fun retry_retriedNode_replaysAChildUnderANumericRunIdThatLeftNoOutput() {
    // Arrange: `item` emits nothing, so the session events cannot show that it finished.
    val item = RunCountingEmitter("item", null)
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, DispatchNumberedThenFailOnce("caller", item))),
      )

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the retry replays `item` from the first attempt instead of running it again.
    assertEquals(1, item.runs)
    assertEquals(
      "done",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_firstCallOfASharedRunCancelled_waitingCallRunsTheChild() {
    // Arrange: the first call times out while `stalled` runs; the second call waits on that run.
    val stalled = StallsOnFirstRun("stalled")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, AbandonsASharedRun("caller", stalled))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the waiting call is still active, so it runs `stalled` itself.
    assertEquals(2, stalled.runs)
    assertEquals(
      listOf("timed out", "stalled done"),
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_firstCallOfASharedRunSwallowedItsCancellation_waitingCallRunsTheChild() {
    // Arrange: `swallower` returns without output when the first call times out.
    val swallower = SwallowsCancellationOnFirstRun("swallower")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, AbandonsASharedRun("caller", swallower))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the cut-short run is not shared, so the waiting call runs `swallower` itself.
    assertEquals(2, swallower.runs)
    assertEquals(
      listOf("timed out", "swallower done"),
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_nodeThatFailedAfterAProgressEvent_runsAgain() {
    // Arrange: `flaky` reports progress before it fails, which retries `sub`.
    val flaky = ReportsProgressThenFailsFirstRun("flaky", "flaky done")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, flaky)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: its error event marks the attempt unfinished, so the retry runs `flaky` again.
    assertEquals(2, flaky.runs)
    assertEquals(
      "flaky done",
      events.single { it.nodeInfo?.path == "wf@1/sub@1/flaky@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_parallelSiblingsThatReportedProgress_bothRunAgain() {
    // Arrange: `progress` reports progress and stalls; `flaky` reports progress, then fails.
    val progress = ReportsProgressThenStallsOnFirstRun("progress")
    val flaky = ReportsProgressThenFailsFirstRun("flaky", value = null)
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, progress), Edge(Start, flaky)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: neither attempt finished, so the retry runs both again.
    assertEquals(2, progress.runs)
    assertEquals(2, flaky.runs)
    assertEquals(
      "progress done",
      events.single { it.nodeInfo?.path == "wf@1/sub@1/progress@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_siblingThatSwallowedTheCancellationAfterAProgressEvent_runsAgain() {
    // Arrange: `progress` reports progress, then catches the cancellation `flaky`'s failure causes.
    val progress = ReportsProgressThenSwallowsCancellationOnFirstRun("progress")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, progress), Edge(Start, YieldsThenFailsFirstRun("flaky"))),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: returning after the cancellation does not count as finishing.
    assertEquals(2, progress.runs)
    assertEquals(
      "progress done",
      events.single { it.nodeInfo?.path == "wf@1/sub@1/progress@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_nodeCancelledThenFinishedOnALaterAttempt_replaysOnTheNextRetry() {
    // Arrange: `flaky` fails twice; `quiet` is cancelled on attempt 1 and finishes on attempt 2.
    val quiet = StallsOnceThenFinishesWithoutOutput("quiet")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, quiet), Edge(Start, FailsTwiceSecondAfterADelay("flaky"))),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 3, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    WorkflowSession(workflow).advance(userMessage("go"))

    // Assert: attempt 2 finished `quiet`, so attempt 3 replays it instead of running it again.
    assertEquals(2, quiet.runs)
  }

  @Test
  fun runNode_waitingCallCancelledWithTheFirst_doesNotRunTheChild() {
    // Arrange: one timeout cancels both calls while `stalled` runs.
    val stalled = StallsOnFirstRun("stalled")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, CancelsBothCallsOfASharedRun("caller", stalled))),
      )

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the cancelled waiting call stops instead of starting `stalled` again.
    assertEquals(1, stalled.runs)
    assertEquals(
      "timed out",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_siblingCancelledAfterAProgressEvent_runsAgain() {
    // Arrange: `progress` reports progress and stalls; `flaky` fails once, which retries `sub`.
    val progress = ReportsProgressThenStallsOnFirstRun("progress")
    val flaky = YieldsThenFailsFirstRun("flaky")
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, progress), Edge(Start, flaky)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the cancelled run left no result, so the retry runs `progress` again.
    assertEquals(2, progress.runs)
    assertEquals(
      "progress done",
      events.single { it.nodeInfo?.path == "wf@1/sub@1/progress@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_retriedNode_replaysASubWorkflowChildThatFinishedWithoutOutput() {
    // Arrange: `sync` ends with a state-only node; `silent` inside it leaves no event.
    val silent = RunCountingEmitter("silent", null)
    val sync =
      Workflow(
        name = "sync",
        edges = listOf(Edge(Start, silent), Edge(silent, WritesStateOnly("writer"))),
      )
    val dispatcher = DispatchThenFailOnce("dispatch", sync, RunCountingEmitter("other", "x"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    WorkflowSession(workflow).advance(userMessage("go"))

    // Assert: the retry replays `sync` whole, so `silent` does not run again.
    assertEquals(1, silent.runs)
  }

  @Test
  fun runNode_sameExplicitRunIdConcurrently_runsTheChildOnceForBoth() {
    // Arrange: both calls start before `fetch` finishes.
    val fetch = YieldsThenEmits("fetch", "fetched")
    val caller = DispatchSameRunIdConcurrently("caller", fetch, runId = "f")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the second call waits for the first and gets the same result.
    assertEquals(1, fetch.runs)
    val output = events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output
    assertEquals(listOf("fetched", "fetched"), output)
  }

  @Test
  fun retry_parallelNodeRetriedByItsWorkflow_replaysFinishedItemsAndRerunsTheFailedOne() {
    // Arrange: items run one at a time; item 2 fails once, which fails `items` and retries `sub`.
    val runs = mutableMapOf<Int, Int>()
    val items =
      parallelNode<Int, Int>("items", maxParallelWorkers = 1) { _, item ->
        runs[item] = (runs[item] ?: 0) + 1
        if (item == 2 && runs[item] == 1) throw TestNodeException("first run")
        item * 10
      }
    val input = Emitter("input", listOf(1, 2, 3))
    val sub =
      Workflow(
        name = "sub",
        edges = listOf(Edge(Start, input), Edge(input, items)),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, sub)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: item 1 replays, item 2 runs again, and item 3 runs for the first time.
    assertEquals(mapOf(1 to 1, 2 to 2, 3 to 1), runs)
    assertEquals(
      listOf(10L, 20L, 30L),
      events.single { it.nodeInfo?.path == "wf@1/sub@1/items@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_concurrentCallDelegatingASharedChild_emitsTheOutputForTheCaller() {
    // Arrange: the first call runs `fetch` without delegating; the second delegates to it.
    val fetch = YieldsThenEmits("fetch", "fetched")
    val caller = DispatchThenDelegateConcurrently("caller", fetch)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: no event carried the output for `caller`, so `caller` emits it itself.
    assertEquals(1, fetch.runs)
    assertEquals(
      "fetched",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_sameExplicitRunIdAfterAFailure_runsTheChildAgain() {
    // Arrange: `flaky` fails on its first run, and the caller catches that and calls it again.
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, RetriesAFailedChild("caller", FailsFirstRun("flaky")))),
      )

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: a failed child is not cached, so the second call runs it and gets its output.
    assertEquals(
      "recovered",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_sameExplicitRunIdAfterAWaitForOutputChildLeftNoOutput_runsTheChildAgain() {
    // Arrange: `wait` produces nothing on its first run.
    val wait = EmitsFromItsSecondRun("wait", "ready")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, CallsTwice("caller", wait))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the run that left no output is not cached, so the second call runs `wait` again.
    assertEquals(2, wait.runs)
    assertEquals(
      listOf(null, "ready"),
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_sameExplicitRunIdTwiceForAWaitingChildThatOnlyRoutes_runsItOnce() {
    // Arrange: `router` waits for an output but leaves only a route.
    val router = RoutesWithoutOutput("router")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, CallsTwice("caller", router))))

    // Act
    WorkflowSession(workflow).advance(userMessage("go"))

    // Assert: a route is an outcome, so the second call shares the first run.
    assertEquals(1, router.runs)
  }

  @Test
  fun retry_childSwallowedTheAttemptCancellation_runsTheChildAgain() {
    // Arrange: `swallower` catches the timeout's cancellation and returns without output.
    val swallower = SwallowsCancellationOnFirstRun("swallower")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, DispatchWithTimeout("caller", swallower))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the run ended by the timeout is not cached, so the retry runs `swallower` again.
    assertEquals(2, swallower.runs)
    assertEquals(
      "swallower done",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_sameExplicitRunIdConcurrentlyOnAFailingChild_failsBothCalls() {
    // Arrange: both calls start before `broken` fails.
    val broken = YieldsThenFails("broken")
    val caller = DispatchSameRunIdConcurrentlyCatching("caller", broken)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the waiting call gets the shared failure instead of an empty success.
    assertEquals(1, broken.runs)
    assertEquals(
      listOf(true, true),
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun retry_attemptTimedOutWhileItsChildRan_runsTheChildAgain() {
    // Arrange: `stalled` never finishes its first run, so the caller's first attempt times out.
    val stalled = StallsOnFirstRun("stalled")
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, DispatchWithTimeout("caller", stalled))))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the cancelled run is not cached, so the retry runs `stalled` again.
    assertEquals(2, stalled.runs)
    assertEquals(
      "stalled done",
      events.single { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null }.output,
    )
  }

  @Test
  fun runNode_sameExplicitRunIdConcurrentlyOnAnAskingChild_asksOnce() {
    // Arrange: both calls start before `ask` raises its request.
    val ask = YieldsThenAsks("ask", "ask_1")
    val caller = DispatchSameRunIdConcurrently("caller", ask, runId = "f")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller)))

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: the waiting call shares the interrupt instead of asking again.
    assertEquals(1, ask.runs)
    val requests = events.filter { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    assertEquals(1, requests.size)
  }

  @Test
  @OptIn(ExperimentalAtomicApi::class)
  fun runNode_sameExplicitRunIdFromManyThreads_runsTheChildOnce() {
    repeat(50) {
      // Arrange: eight threads race to run `fetch`, which finishes without suspending.
      val fetch = AtomicCountingEmitter("fetch", "fetched")
      val caller = DispatchSameRunIdInParallel("caller", fetch, runId = "f", calls = 8)
      val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, caller)))

      // Act
      WorkflowSession(workflow).advance(userMessage("go"))

      // Assert: the calls that lose the race share the first run instead of rerunning `fetch`.
      assertEquals(1, fetch.runs.load())
    }
  }

  @Test
  fun runNode_sameExplicitRunIdTwiceInOneActivation_replaysFirstResult() {
    // Arrange: the dispatcher calls `runNode(child, runId = "stable-id")` twice in one activation,
    // both for a value-emitting child and for a `rerunOnResume` child that emits no output.
    val child = RunCountingEmitter("child", "child_out")
    val noOutput = RunCountingEmitter("no_out", null, rerunOnResume = true)
    val dispatcher = DispatchSameRunIdTwice("dispatch", child, runId = "stable-id")
    val noOutDispatcher = DispatchSameRunIdTwice("dispatch_no_out", noOutput, runId = "stable-id")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, dispatcher), Edge(dispatcher, noOutDispatcher)),
      )

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: each second call replays the completed child instead of running it a second time.
    assertEquals(1, child.runs)
    assertEquals(1, noOutput.runs)
    val dispatchOutput = events.single {
      it.nodeInfo?.path == "wf@1/dispatch@1" && it.output != null
    }
    assertEquals(listOf("child_out", "child_out"), dispatchOutput.output)
  }

  @Test
  fun retry_nodesThatSucceedOnAttemptTwo_replayCleanlyOnResume() {
    // Arrange: on turn 1, `caller` delegates to `child@c` and fails on attempt 1 after `child@c`
    // emits, then succeeds on attempt 2 by replaying `child@c`; `writer` emits a premature output
    // and fails on attempt 1, then succeeds on attempt 2 by writing only state; `ask` suspends.
    val child = RunCountingEmitter("child", "delegated_out")
    val caller = DelegateThenFailOnce("caller", child)
    val writer = EmitThenFailOnceThenWriteState("writer", "k")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, caller),
            Edge(Start, writer),
            Edge(Start, ask),
            Edge(caller, join),
            Edge(writer, join),
            Edge(ask, join),
          ),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: neither node reruns on turn 2, `caller` emits its replayed output once, and
    // `writer`'s attempt-1 output was dropped when that attempt failed.
    assertEquals(1, child.runs)
    assertEquals(2, caller.runs)
    assertEquals(1, events.count { it.nodeInfo?.path == "wf@1/caller@1" && it.output != null })
    assertEquals(2, writer.runs)
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("caller" to "delegated_out", "writer" to null, "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  @Test
  fun resume_fannedOutNodeReplayed_preservesItsSubBranchOnReemittedEvent() {
    // Arrange: START fans out to `done` and `ask`, so `done` runs on sub-branch `done@1`.
    val done = RunCountingEmitter("done", "done_out")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, done), Edge(Start, ask), Edge(done, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the re-emitted event for `done` keeps its `done@1` sub-branch.
    assertEquals(1, done.runs)
    val reemitted = events.single { it.nodeInfo?.path == "wf@1/done@1" }
    assertEquals("done@1", reemitted.branch)
  }

  @Test
  fun resume_fannedOutRouterReplayed_keepsItsSuccessorOnItsSubBranch() {
    // Arrange: START fans out, so `router` runs on `router@1` and only picks a route for `ask`.
    val router = RunCountingRouter("router", yes())
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, router),
            Edge(Start, WritesStateOnly("other")),
            Edge(router, ask, yes()),
          ),
      )
    val session = WorkflowSession(workflow)
    val askBranch =
      session.turn(userMessage("go")).single { it.nodeInfo?.path == "wf@1/ask@1" }.branch

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: `ask` completes on the sub-branch that it paused on.
    assertEquals("router@1", askBranch)
    val output = events.single { it.nodeInfo?.path == "wf@1/ask@1" && it.output != null }
    assertEquals(askBranch, output.branch)
  }

  @Test
  fun runId_nodeReenteredAfterResume_takesTheNextRunId() {
    // Arrange: `ask` suspends the first turn; once it is answered, `again` loops back to it.
    val ask = AsksEveryRun("ask")
    val again = LoopsBackOnce("again")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, ask), Edge(ask, again), Edge(again, ask, listOf(yes()))),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the resumed run keeps @1 and the re-entry asks afresh as @2. A re-entry reusing @1
    // would replay the answered run instead, surfacing ask@1 twice.
    assertEquals(mapOf("v" to 1L), events.single { it.nodeInfo?.path == "wf@1/ask@1" }.output)
    val request = events.single { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    assertEquals("wf@1/ask@2", request.nodeInfo?.path)
    assertEquals("ask_2", request.functionCalls().single().id)
  }

  @Test
  fun runId_childDispatchedAgainAfterResume_takesTheNextRunId() {
    // Arrange: the first of two anonymous dispatches of `ask` suspends the first turn.
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, DispatchTwice("d", AsksEveryRun("ask")))))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the second dispatch asks afresh as @2, which it reaches only once the resumed @1
    // completed with its answer. A replayed dynamic child emits no event, so @1 shows only here.
    val request = events.single { e ->
      e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME }
    }
    assertEquals("wf@1/d@1/ask@2", request.nodeInfo?.path)
    assertEquals("ask_2", request.functionCalls().single().id)
  }

  @Test
  fun answersFor_interruptRaisedBelowTheNode_isIncluded() {
    // Arrange: a grandchild of `d` raised the interrupt.
    val events =
      listOf(requestEvent("wf@1/d@1/c@c", "ask_1"), answerEvent("ask_1", mapOf("v" to 1L)))

    // Act
    val forNode = ResumeScan.answersFor(events, "wf@1/d@1", "inv")
    val forSibling = ResumeScan.answersFor(events, "wf@1/e@1", "inv")

    // Assert
    assertEquals(mapOf<String, Any?>("ask_1" to mapOf("v" to 1L)), forNode)
    assertEquals(emptyMap(), forSibling)
  }

  @Test
  fun answersFor_answerFromAnotherInvocation_resolvesNothing() {
    // Arrange
    val events =
      listOf(
        requestEvent("wf@1/ask@1", "ask_1"),
        answerEvent("ask_1", mapOf("v" to 1L), invocationId = "other"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv").getValue("ask@1")

    // Assert
    assertEquals(setOf("ask_1"), recovered.unresolved)
  }

  @Test
  fun scan_outputDelegatedByAChild_leavesTheOwnersBranchUnset() {
    // Arrange: `d@1`'s child `c@c` produced the output for it, on the child's own branch.
    val delegated =
      Event(
        author = "wf",
        invocationId = "inv",
        branch = "d@1.c@c",
        output = "out",
        nodeInfo = NodeInfo(path = "wf@1/d@1/c@c", outputFor = listOf("wf@1/d@1/c@c", "wf@1/d@1")),
      )

    // Act
    val recovered = ResumeScan.scan(listOf(delegated), "wf@1", "inv").getValue("d@1")

    // Assert
    assertEquals("out", recovered.output)
    assertNull(recovered.branch)
  }

  @Test
  fun replayContext_withoutARecordedBranch_replaysOnTheScheduledBranch() {
    // Arrange
    val parent = parentContext()
    val scheduled = parent.invocationContext.copy(branch = "root.a@1")

    // Act
    val replayed =
      ResumeScan.replayContext(
        parent = parent,
        scheduled = scheduled,
        node = StubNode("a"),
        runId = "1",
        useAsOutput = false,
        interception = Interception(shouldRun = false, output = "out"),
      )

    // Assert
    assertEquals("root.a@1", replayed.invocationContext.branch)
  }

  @Test
  fun replayContext_withARecordedBranch_replaysOnThatBranch() {
    // Arrange
    val parent = parentContext()
    val scheduled = parent.invocationContext.copy(branch = "root.a@1")

    // Act
    val replayed =
      ResumeScan.replayContext(
        parent = parent,
        scheduled = scheduled,
        node = StubNode("a"),
        runId = "1",
        useAsOutput = false,
        interception = Interception(shouldRun = false, output = "out", branch = "recorded"),
      )

    // Assert
    assertEquals("recorded", replayed.invocationContext.branch)
  }

  @Test
  fun resume_nodeThatAskedAfterAFailedAttempt_completesWithTheAnswer() {
    // Arrange: `ask` fails attempt 1 and asks on attempt 2, which suspends the first turn.
    val ask = FailsOnceThenAsks("ask")
    val reply = CaptureInput("reply")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, ask), Edge(ask, reply)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the interrupt cleared attempt 1's error, so the answer completes `ask` unrun.
    assertEquals(2, ask.runs)
    assertEquals(mapOf("v" to 1L), events.replyInput())
  }

  @Test
  fun resume_rerunOnResumeNodeThatFinishedAfterItsAnswer_isNotRunAgain() {
    // Arrange: both nodes ask on turn 1; turn 2 answers `writer`, which reruns and writes state.
    val writer = AsksThenWritesState("writer", "ask_w")
    val other = Ask("other", RequestInput(interruptId = "ask_o", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(Edge(Start, writer), Edge(Start, other), Edge(writer, join), Edge(other, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))
    session.advance(answer("ask_w", mapOf("v" to 1L)))

    // Act
    val events = session.turn(answer("ask_o", mapOf("v" to 2L)))

    // Assert: `writer` finished after its answer, so turn 3 does not repeat its state write.
    assertEquals(2, writer.runs)
    assertTrue(events.any { it.nodeInfo?.path == "wf@1/j@1" }, "expected the join to run")
  }

  @Test
  fun resume_rerunOnResumeNodeThatFinishedWithoutOutput_isNotRunAgain() {
    // Arrange: `writer` finishes on turn 1 with only a state write while `ask` suspends.
    val writer = WritesStateOnly("writer")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, writer), Edge(Start, ask)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    session.advance(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    assertEquals(1, writer.runs)
  }

  @Test
  fun scan_outputOnAnEventWithAnErrorCode_replaysTheOutput() {
    // Arrange: an agent-style output rides on an event with a non-STOP error code.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          output = "cut short",
          errorCode = "MAX_TOKENS",
          nodeInfo = NodeInfo(path = "wf@1/chat@1"),
        )
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv").getValue("chat@1")
    val interception = ResumeScan.intercept(Emitter("chat", "fresh"), recovered)

    // Assert
    assertNull(recovered.errorCode)
    assertFalse(interception.shouldRun)
    assertEquals("cut short", interception.output)
  }

  @Test
  fun scan_partialEvent_isIgnored() {
    // Arrange: a partial streaming chunk arrives after an error event.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "RuntimeError",
          nodeInfo = NodeInfo(path = "wf@1/chat@1"),
        ),
        Event(
          author = "wf",
          invocationId = "inv",
          partial = true,
          content = Content(role = Role.MODEL, parts = listOf(Part(text = "partial"))),
          nodeInfo = NodeInfo(path = "wf@1/chat@1", messageAsOutput = true),
        ),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv").getValue("chat@1")

    // Assert: the partial chunk neither records output nor clears the error.
    assertNull(recovered.output)
    assertEquals("RuntimeError", recovered.errorCode)
    assertFalse(recovered.finishedAfterResume)
  }

  @Test
  fun replayOrder_childrenThatFinished_followTheOrderOfTheirEvents() {
    // Arrange
    val events = listOf(outputEvent("wf@1/child1@1", "out1"), outputEvent("wf@1/child2@1", "out2"))

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert
    assertEquals(listOf("child1@1", "child2@1"), order)
  }

  @Test
  fun replayOrder_eventsOfAnEarlierInvocation_takeNoPlace() {
    // Arrange: an earlier invocation finished; the current one paused on `beta`.
    val events =
      listOf(
        outputEvent("wf@1/finish@1", "prior_out", invocationId = "inv-1"),
        outputEvent("wf@1/alpha@1", "alpha_out", invocationId = "inv-2"),
        requestEvent("wf@1/beta@1", "clarify", invocationId = "inv-2"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv-2"))

    // Assert
    assertEquals(listOf("alpha@1", "beta@1"), order)
  }

  @Test
  fun replayOrder_reemittedOutputOfAFinishedNode_keepsItsFirstPlace() {
    // Arrange: `hitl` finished, then `revise`, then a replay re-emitted `hitl`'s output.
    val events =
      listOf(
        outputEvent("wf@1/hitl@1", "rejected_1").copy(actions = EventActions(route = listOf(no()))),
        Event(
          author = "wf",
          invocationId = "inv",
          nodeInfo = NodeInfo(path = "wf@1/revise@1"),
          actions = EventActions(route = listOf(no())),
        ),
        outputEvent("wf@1/hitl@1", "rejected_1"),
      )

    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Act + Assert
    assertEquals(listOf("hitl@1", "revise@1"), replayOrder(recovered))
    assertEquals(listOf("hitl@1", "revise@1"), replayOrder(recovered, direct = true))
  }

  @Test
  fun place_isPendingOnlyForANodePlacedByItsInterrupt() {
    // Arrange: `ask` paused, then `done` and `after` finished.
    val events =
      listOf(
        requestEvent("wf@1/ask@1", "fc-1"),
        outputEvent("wf@1/done@1", "done"),
        outputEvent("wf@1/after@1", "after"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertEquals(listOf("ask@1", "done@1", "after@1"), replayOrder(recovered))
    assertTrue(recovered.getValue("ask@1").place.isPending)
    assertFalse(recovered.getValue("done@1").place.isPending)
  }

  @Test
  fun place_pendingIsClearedByAResultAndRestoredByALaterInterrupt() {
    // Arrange: `a` and `b` paused and were answered, then `b` finished; `c` output, then paused.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        requestEvent("wf@1/b@1", "ask_b"),
        outputEvent("wf@1/c@1", "early"),
        requestEvent("wf@1/c@1", "ask_c"),
        answerEvent("ask_a", mapOf("result" to "A")),
        answerEvent("ask_b", mapOf("result" to "B")),
        outputEvent("wf@1/b@1", "b_out"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert: an answer keeps `a` at a pause, and `c` gives up the place where it output.
    assertTrue(recovered.getValue("a@1").place.isPending)
    assertFalse(recovered.getValue("b@1").place.isPending)
    assertTrue(recovered.getValue("c@1").place.isPending)
  }

  @Test
  fun replayOrder_answer_doesNotMoveANode() {
    // Arrange: `a` paused, `b` finished, then the user answered `a`.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        outputEvent("wf@1/b@1", "b_out"),
        answerEvent("ask_a", mapOf("result" to "A")),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert
    assertEquals(listOf("a@1", "b@1"), order)
  }

  @Test
  fun replayOrder_transferWithoutAResult_takesNoPlace() {
    // Arrange: `a` only hands off; `b` outputs.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          actions = EventActions(transferToAgent = "c"),
          nodeInfo = NodeInfo(path = "wf@1/a@1"),
        ),
        outputEvent("wf@1/b@1", "b_out"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert
    assertEquals(listOf("b@1"), order)
  }

  @Test
  fun replayOrder_transferAfterAnAnsweredPause_keepsThePausePlace() {
    // Arrange: `a` paused and was answered, `b` output, then `a` handed off.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        answerEvent("ask_a", mapOf("result" to "A")),
        outputEvent("wf@1/b@1", "b_out"),
        Event(
          author = "wf",
          invocationId = "inv",
          actions = EventActions(transferToAgent = "c"),
          nodeInfo = NodeInfo(path = "wf@1/a@1"),
        ),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertEquals(listOf("a@1", "b@1"), replayOrder(recovered))
    assertTrue(recovered.getValue("a@1").place.isPending)
  }

  @Test
  fun place_resultWhileAnInterruptIsOpen_completesTheNode() {
    // Arrange: `a` paused, then output while its interrupt was still open.
    val events = listOf(requestEvent("wf@1/a@1", "ask_a"), outputEvent("wf@1/a@1", "a_out"))

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertFalse(recovered.getValue("a@1").place.isPending)
    assertEquals(listOf("a@1"), replayOrder(recovered))
  }

  @Test
  fun replayOrder_errorResponseClosingTheLastInterrupt_dropsAnUnfinishedPlace() {
    // Arrange: `a` paused, `b` output, then an error answered `a`'s interrupt.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        outputEvent("wf@1/b@1", "b_out"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("ask_a", mapOf("error" to "boom")),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert
    assertEquals(listOf("b@1"), order)
  }

  @Test
  fun replayOrder_errorFromANodeClosingTheLastInterruptOfAFinishedNode_keepsItsPlace() {
    // Arrange: `a` paused and output with its interrupt still open; `b` output; then an error
    // from node `x` answered `a`'s interrupt.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        outputEvent("wf@1/a@1", "a_out"),
        outputEvent("wf@1/b@1", "b_out"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("ask_a", mapOf("error" to "boom")),
          nodeInfo = NodeInfo(path = "wf@1/x@1"),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: a node's error drops only a place that is not a result, and takes none itself.
    assertEquals(listOf("a@1", "b@1"), order)
  }

  @Test
  fun replayOrder_errorResponseToAnAnsweredInterrupt_keepsThePlace() {
    // Arrange: `a` paused and the user answered it; a later error repeats that response.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        answerEvent("ask_a", mapOf("result" to "A")),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("ask_a", mapOf("error" to "boom")),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: the answer already closed the interrupt, so the error has nothing left to close.
    assertEquals(listOf("a@1"), order)
  }

  @Test
  fun replayOrder_errorFromANodeAfterPartialOutput_dropsItsPausePlace() {
    // Arrange: `node_a` output, asked, then its own error answered the ask; `sibling` output.
    val events =
      listOf(
        outputEvent("wf@1/node_a@1", "partial work"),
        requestEvent("wf@1/node_a@1", "int-a"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("int-a", mapOf("error" to "boom")),
          nodeInfo = NodeInfo(path = "wf@1/node_a@1"),
        ),
        outputEvent("wf@1/sibling@1", "sibling_out"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: the ask un-completed `node_a`, and the error closed its last interrupt.
    assertEquals(listOf<String>("sibling@1"), order)
  }

  @Test
  fun replayOrder_errorAnsweringOneOfTwoOpenInterrupts_keepsThePlace() {
    // Arrange: two children of `worker` asked, then an error answered only the first.
    val events =
      listOf(
        requestEvent("wf@1/worker@1/sub_0@1", "sub-0"),
        requestEvent("wf@1/worker@1/sub_1@1", "sub-1"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("sub-0", mapOf("error" to "boom")),
          nodeInfo = NodeInfo(path = "wf@1/worker@1/sub_0@1"),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: `worker` still waits on `sub-1`.
    assertEquals(listOf<String>("worker@1"), order)
  }

  @Test
  fun replayOrder_errorsAnsweringEveryOpenInterrupt_dropThePlace() {
    // Arrange: two children of `worker` asked, then an error answered each.
    val events =
      listOf(
        requestEvent("wf@1/worker@1/sub_0@1", "sub-0"),
        requestEvent("wf@1/worker@1/sub_1@1", "sub-1"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("sub-0", mapOf("error" to "boom")),
          nodeInfo = NodeInfo(path = "wf@1/worker@1/sub_0@1"),
        ),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("sub-1", mapOf("error" to "boom")),
          nodeInfo = NodeInfo(path = "wf@1/worker@1/sub_1@1"),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: the last error closed `worker`'s last interrupt.
    assertEquals(listOf<String>(), order)
  }

  @Test
  fun replayOrder_pathlessAbortSeal_dropsAPausedNodeOnly() {
    // Arrange: `asker` output and asked, `sibling` and a nested `peer` output, then an abort
    // answered the ask.
    val events =
      listOf(
        outputEvent("wf@1/asker@1", "partial"),
        requestEvent("wf@1/asker@1", "int-1"),
        outputEvent("wf@1/sibling@1", "sibling_out"),
        outputEvent("wf@1/other_branch@1/peer@1", "peer_out"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("int-1", mapOf("error" to "boom")),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: the abort drops `asker`; `peer`'s output does not place `other_branch`.
    assertEquals(listOf<String>("sibling@1"), order)
  }

  @Test
  fun replayOrder_pathlessErrorClosingTheLastInterruptOfAFinishedNode_dropsItsPlace() {
    // Arrange: `a` asked and output with the ask still open; `b` output; then a pathless error
    // answered it.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        outputEvent("wf@1/a@1", "a_out"),
        outputEvent("wf@1/b@1", "b_out"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("ask_a", mapOf("error" to "boom")),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: an error from no node drops even a place that is a result.
    assertEquals(listOf<String>("b@1"), order)
  }

  @Test
  fun replayOrder_answerOnASubBranch_closesTheInterruptTheBranchNames() {
    // Arrange: `a` asked; the user answered on `a`'s sub-branch for `ask_a`; an error repeats
    // `ask_a`.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        answerEvent("resp-1", mapOf("result" to "A"), branch = "wf@1.a@ask_a"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("ask_a", mapOf("error" to "boom")),
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: the answer closed `ask_a` by its branch, so the error has nothing left to close.
    assertEquals(listOf<String>("a@1"), order)
  }

  @Test
  fun replayOrder_errorOnASubBranch_closesOnlyTheInterruptItAnswers() {
    // Arrange: `a` asked; an error on `a`'s sub-branch for `ask_a` answered another call.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "ask_a"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "TOOL_ERROR",
          content = answer("resp-1", mapOf("error" to "boom")),
          branch = "wf@1.a@ask_a",
        ),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: unlike an answer, an error closes interrupts only by ID.
    assertEquals(listOf<String>("a@1"), order)
  }

  @Test
  fun replayOrder_compositeChild_takesItsPlaceAtItsDelegatedCompletion() {
    // Arrange: an inner child of `composite` output, `sibling` output, an inner child delegated
    // `composite`'s output, then it was echoed.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          output = "out_1",
          nodeInfo =
            NodeInfo(
              path = "wf@1/composite@1/inner_1@1",
              outputFor = listOf("wf@1/composite@1/inner_1@1"),
            ),
        ),
        Event(
          author = "wf",
          invocationId = "inv",
          output = "sibling_out",
          nodeInfo = NodeInfo(path = "wf@1/sibling@1", outputFor = listOf("wf@1/sibling@1")),
        ),
        Event(
          author = "wf",
          invocationId = "inv",
          output = "composite_out",
          nodeInfo =
            NodeInfo(
              path = "wf@1/composite@1/inner_2@1",
              outputFor = listOf("wf@1/composite@1/inner_2@1", "wf@1/composite@1"),
            ),
        ),
        outputEvent("wf@1/composite@1", "composite_out"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: only the delegated output places `composite`; the echo is ignored.
    assertEquals(listOf<String>("sibling@1", "composite@1"), order)
  }

  @Test
  fun replayOrder_compositeChild_takesItsPlaceAtItsDirectCompletion() {
    // Arrange: an inner child of `composite` output, `sibling` output, then `composite` output
    // twice.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          output = "out_1",
          nodeInfo =
            NodeInfo(
              path = "wf@1/composite@1/inner_1@1",
              outputFor = listOf("wf@1/composite@1/inner_1@1"),
            ),
        ),
        Event(
          author = "wf",
          invocationId = "inv",
          output = "sibling_out",
          nodeInfo = NodeInfo(path = "wf@1/sibling@1", outputFor = listOf("wf@1/sibling@1")),
        ),
        outputEvent("wf@1/composite@1", "composite_out"),
        outputEvent("wf@1/composite@1", "composite_out"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: `composite`'s own output places it.
    assertEquals(listOf<String>("sibling@1", "composite@1"), order)
  }

  @Test
  fun replayOrder_retriedChild_takesItsPlaceWhereItSucceeded() {
    // Arrange: `flaky` failed, `steady` output, then `flaky` output.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "ValueError",
          nodeInfo = NodeInfo(path = "wf@1/flaky@1"),
        ),
        outputEvent("wf@1/steady@1", "steady_out"),
        outputEvent("wf@1/flaky@1", "flaky_out"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert: the failure took no place, so `flaky` sits where it succeeded.
    assertEquals(listOf<String>("steady@1", "flaky@1"), order)
  }

  @Test
  fun replaySequence_ofOnlyEarlierInvocationEvents_isEmptyAndDoesNotWait(): Unit = runBlocking {
    // Arrange: only an earlier invocation finished `finish`.
    val events = listOf(outputEvent("wf@1/finish@1", "prior_out", invocationId = "inv-1"))

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv-2")
    val sequence = ReplaySequence.of(recovered, direct = false)

    // Assert
    assertEquals(emptyList(), replayOrder(recovered))
    assertFalse(sequence.waitsForTurn("anything@1"))
    withTimeout(1.seconds) { sequence.awaitTurn("anything@1") }
  }

  @Test
  fun replayOrder_directOrder_ignoresADescendantsInterrupt() {
    // Arrange: child `a` output directly, `b` output, then `a`'s own child paused.
    val events =
      listOf(
        outputEvent("wf@1/p@1/a@1", "a_out"),
        outputEvent("wf@1/p@1/b@1", "b_out"),
        requestEvent("wf@1/p@1/a@1/inner@1", "ask_inner"),
      )
    val recovered = ResumeScan.scan(events, "wf@1/p@1", "inv")

    // Act + Assert: counting descendants, `a` moved to its child's pause; directly, it finished.
    assertEquals(listOf("b@1", "a@1"), replayOrder(recovered))
    assertEquals(listOf("a@1", "b@1"), replayOrder(recovered, direct = true))
  }

  @Test
  fun replaySequence_ofAScan_releasesAKeyAnInterruptPlacedOnlyOnARerun() {
    // Arrange: `a` paused, then `b` output.
    val events = listOf(requestEvent("wf@1/a@1", "ask_a"), outputEvent("wf@1/b@1", "b_out"))
    val sequence = ReplaySequence.of(ResumeScan.scan(events, "wf@1", "inv"), direct = false)

    // Act
    sequence.releasePending("b@1")
    val waitsAfterB = sequence.waitsForTurn("b@1")
    sequence.releasePending("a@1")

    // Assert: a result placed `b@1`, so only `a@1`'s rerun lets `b@1` go.
    assertTrue(waitsAfterB)
    assertFalse(sequence.waitsForTurn("b@1"))
  }

  @Test
  fun replayOrder_failure_dropsOnlyAnUnfinishedNode() {
    // Arrange: `x` finished and then failed; `z` paused, then failed without finishing.
    val events =
      listOf(
        requestEvent("wf@1/z@1", "ask_z"),
        outputEvent("wf@1/x@1", "x_out"),
        outputEvent("wf@1/y@1", "y_out"),
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "E",
          nodeInfo = NodeInfo("wf@1/x@1"),
        ),
        Event(author = "wf", invocationId = "inv", errorCode = "E", nodeInfo = NodeInfo("wf@1/z@1")),
      )

    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Act + Assert
    assertEquals(listOf("x@1", "y@1"), replayOrder(recovered))
    assertEquals(listOf("x@1", "y@1"), replayOrder(recovered, direct = true))
  }

  @Test
  fun replayOrder_outputDelegatedByADescendant_placesTheChildItIsDelegatedTo() {
    // Arrange: `sub`'s child delegates its output to `sub`, after `other` finished.
    val events =
      listOf(
        outputEvent("wf@1/other@1", "other_out"),
        outputEvent("wf@1/sub@1/leaf@1", "leaf_out")
          .copy(nodeInfo = NodeInfo(path = "wf@1/sub@1/leaf@1", outputFor = listOf("wf@1/sub@1"))),
      )
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Act + Assert: the order of children a node dispatches counts only their own events.
    assertEquals(listOf("other@1", "sub@1"), replayOrder(recovered))
    assertEquals(listOf("other@1"), replayOrder(recovered, direct = true))
  }

  @Test
  fun replayOrder_reemittedOutputOfAMessageOutputNode_keepsItsFirstPlace() {
    // Arrange: `agent` answered with a message, `step` finished, then a replay re-emitted it.
    val events =
      listOf(
        Event(
          author = "agent",
          invocationId = "inv",
          content = Content(role = Role.MODEL, parts = listOf(Part(text = "done_a"))),
          nodeInfo = NodeInfo(path = "wf@1/agent@1", messageAsOutput = true),
        ),
        outputEvent("wf@1/step@1", "done_step"),
        outputEvent("wf@1/agent@1", "done_a"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert
    assertEquals(listOf("agent@1", "step@1"), order)
  }

  @Test
  fun replayOrder_outputKeptInsideAChild_doesNotPlaceIt() {
    // Arrange: a node in `composite` finished without delegating its output, then `sibling`.
    val events =
      listOf(
        outputEvent("wf@1/composite@1/inner@1", "inner_out")
          .copy(
            nodeInfo =
              NodeInfo(
                path = "wf@1/composite@1/inner@1",
                outputFor = listOf("wf@1/composite@1/inner@1"),
              )
          ),
        outputEvent("wf@1/sibling@1", "sibling_out"),
      )

    // Act
    val order = replayOrder(ResumeScan.scan(events, "wf@1", "inv"))

    // Assert
    assertEquals(listOf("sibling@1"), order)
  }

  @Test
  fun replayOrder_longRunningCallOfADescendant_placesTheChildWhereItPaused() {
    // Arrange: a node inside `composite` paused on a long-running call, then `sibling` finished.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          longRunningToolIds = setOf("int-1"),
          nodeInfo = NodeInfo(path = "wf@1/composite@1/inner_hitl@1"),
        ),
        outputEvent("wf@1/sibling@1", "sibling_out"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertEquals(setOf("int-1"), recovered.getValue("composite@1").interruptIds)
    assertEquals(listOf("composite@1", "sibling@1"), replayOrder(recovered))
  }

  @Test
  fun replayOrder_inputRequestOfADescendant_placesTheChildWhereItPaused() {
    // Arrange: a node inside `composite` asked for input, then `sibling` finished.
    val events =
      listOf(
        requestEvent("wf@1/composite@1/inner_hitl@1", "req-1"),
        outputEvent("wf@1/sibling@1", "sibling_out"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertEquals(setOf("req-1"), recovered.getValue("composite@1").interruptIds)
    assertEquals(listOf("composite@1", "sibling@1"), replayOrder(recovered))
  }

  @Test
  fun replayOrder_errorEventThatHandsOff_keepsItsPlace() {
    // Arrange: `router` hands off on an event with an error code, then `steady` finished.
    val events =
      listOf(
        Event(
          author = "wf",
          invocationId = "inv",
          errorCode = "MAX_TOKENS",
          actions = EventActions(transferToAgent = "agent_b"),
          nodeInfo = NodeInfo(path = "wf@1/router@1"),
        ),
        outputEvent("wf@1/steady@1", "steady_out"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertNull(recovered.getValue("router@1").errorCode)
    assertEquals("agent_b", recovered.getValue("router@1").transferToAgent)
    assertEquals(listOf("router@1", "steady@1"), replayOrder(recovered))
  }

  @Test
  fun intercept_finishedNodeThatWaitsForOutput_rerunsOnlyAfterAUserMessage() {
    // Arrange
    val node =
      object : Node {
        override val name = "n"
        override val waitForOutput = true

        override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {}
      }
    val finished = RecoveredNode().apply { finishedAfterResume = true }
    val messagedAfterFinishing =
      RecoveredNode().apply {
        finishedAfterResume = true
        userMessageSinceLastEvent = true
      }

    // Act
    val withoutMessage = ResumeScan.intercept(node, finished)
    val afterMessage = ResumeScan.intercept(node, messagedAfterFinishing)

    // Assert: unlike Python, a finished turn is not run again until the user writes.
    assertFalse(withoutMessage.shouldRun)
    assertTrue(afterMessage.shouldRun)
  }

  @Test
  fun scan_userTextAfterANodeFinished_marksAUserMessage() {
    // Arrange
    val events =
      listOf(
        Event(
          author = "chat",
          invocationId = "inv",
          content = Content.fromText(Role.MODEL, "which one?"),
          nodeInfo = NodeInfo(path = "wf@1/chat@1"),
        ),
        Event(author = Role.USER, invocationId = "inv", content = Content.fromText(Role.USER, "b")),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv").getValue("chat@1")

    // Assert
    assertTrue(recovered.finishedAfterResume)
    assertTrue(recovered.userMessageSinceLastEvent)
  }

  @Test
  fun resume_nodeAfterStartThatRunsAgain_getsTheOriginalUserMessage() {
    // Arrange: `reader` asks on turn 1 and runs again with the answer on turn 2.
    val reader = RecordsInputThenAsks("reader", "ask_r")
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, reader))))
    session.advance(userMessage("go"))

    // Act
    session.advance(answer("ask_r", mapOf("v" to 1L)))

    // Assert: both runs read the message that started the invocation, not the answer.
    assertEquals(listOf("go", "go"), reader.inputs.map { (it as Content).parts.single().text })
  }

  @Test
  fun resume_nodeThatRunsAgain_seesTheOriginalUserMessageAsItsUserContent() {
    // Arrange: `reader` asks on turn 1 and runs again with the answer on turn 2.
    val reader = RecordsUserContentThenAsks("reader", "ask_r")
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, reader))))
    session.advance(userMessage("go"))

    // Act
    session.advance(answer("ask_r", mapOf("v" to 1L)))

    // Assert: both runs see the message that started the invocation, not the answer.
    assertEquals(listOf("go", "go"), reader.userContents.map { it?.parts?.single()?.text })
  }

  @Test
  fun resume_rootLlmAgentAnsweredById_seesTheOriginalUserMessageAsItsUserContent() {
    // Arrange: the root agent calls a long-running tool on turn 1, and turn 2 answers the call.
    val userContents = mutableListOf<Content?>()
    var modelCalls = 0
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { _ ->
            modelCalls += 1
            flowOf(
              if (modelCalls == 1) modelFunctionCallResponse("approve", id = "call_1")
              else LlmResponse(content = modelMessage("approved"))
            )
          },
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
        beforeModelCallbacks =
          listOf(
            BeforeModelCallback { context, request ->
              userContents += context.userContent
              CallbackChoice.Continue(request)
            }
          ),
      )
    val session = WorkflowSession(agent)
    session.advance(userMessage("go"))

    // Act
    session.advance(answer("call_1", mapOf("ok" to true), name = "approve"))

    // Assert: both model calls see the message that started the invocation, not the answer.
    assertEquals(listOf("go", "go"), userContents.map { it?.parts?.single()?.text })
  }

  @Test
  fun resume_standaloneRootNodeAnswered_completesWithTheAnswer() {
    // Arrange: the app's root is a node that asks, not a workflow.
    val session = WorkflowSession(Ask("ask", RequestInput(interruptId = "ask_1", message = "?")))
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the answer completes the node, which does not ask again.
    assertEquals(mapOf("v" to 1L), events.single { it.output != null }.output)
    assertTrue(
      events.none { e -> e.functionCalls().any { it.name == RequestInput.FUNCTION_CALL_NAME } }
    )
  }

  @Test
  fun retry_rootWorkflowRetriedWithinATurn_replaysChildrenThatFinishedBeforeTheFailure() {
    // Arrange: the root workflow retries once `flaky` fails, after `first` finished.
    val first = RunCountingEmitter("first", "first_out")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, first), Edge(first, FailsFirstRun("flaky"))),
        config =
          NodeConfig(
            retryConfig = RetryConfig(maxAttempts = 2, initialDelay = Duration.ZERO, jitter = 0.0)
          ),
      )

    // Act
    val events = WorkflowSession(workflow).turn(userMessage("go"))

    // Assert: like a nested workflow, the retry replays `first` from the session.
    assertEquals(1, first.runs)
    assertTrue(events.any { it.output == "recovered" }, "expected the retried workflow to finish")
  }

  @Test
  fun resume_llmAgentNodeAnsweredLongRunningCall_callsTheModelAgain() {
    // Arrange: the model calls a long-running tool on turn 1, which pauses the workflow.
    val requests = mutableListOf<LlmRequest>()
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { request ->
            requests += request
            val modelCalls = requests.size
            flowOf(
              if (modelCalls == 1) modelFunctionCallResponse("approve", id = "call_1")
              else LlmResponse(content = modelMessage("approved"))
            )
          },
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, agent))))
    session.advance(userMessage("go"))

    // Act
    session.advance(answer("call_1", mapOf("ok" to true), name = "approve"))

    // Assert: the agent runs again, and its second model request carries the tool's answer.
    assertEquals(2, requests.size)
    assertTrue(
      requests[1].contents.any { c -> c.parts.any { it.functionResponse?.id == "call_1" } },
      "expected the answer to call_1 in the second request",
    )
  }

  @Test
  fun resume_rolelessAnswer_reachesTheModel() {
    // Arrange: the model calls a long-running tool on turn 1, which pauses the workflow.
    val requests = mutableListOf<LlmRequest>()
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { request ->
            requests += request
            val modelCalls = requests.size
            flowOf(
              if (modelCalls == 1) modelFunctionCallResponse("approve", id = "call_1")
              else LlmResponse(content = modelMessage("approved"))
            )
          },
        tools = listOf(DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val session = WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, agent))))
    session.advance(userMessage("go"))
    val withRole = answer("call_1", mapOf("ok" to true), name = "approve")

    // Act: the answer carries no role, as some clients send it.
    session.advance(withRole.copy(role = null))

    // Assert: the answer still reaches the model as the user's turn.
    assertEquals(2, requests.size)
    assertTrue(
      requests[1].contents.any { c ->
        c.role == Role.USER && c.parts.any { it.functionResponse?.id == "call_1" }
      },
      "expected the answer to call_1 in the second request as a user turn",
    )
  }

  @Test
  fun scan_responseOwnedByAnotherInterrupt_doesNotResolveByBranchRunId() {
    // Arrange: the answer to `ask_b` arrives on a branch whose run id equals `a`'s interrupt id.
    val events =
      listOf(
        requestEvent("wf@1/a@1", "1"),
        requestEvent("wf@1/b@1", "ask_b"),
        answerEvent("ask_b", mapOf("result" to "ok"), branch = "wf@1.b@1"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertEquals(emptyMap(), recovered.getValue("a@1").resolvedResponses)
    assertEquals(mapOf<String, Any?>("ask_b" to "ok"), recovered.getValue("b@1").resolvedResponses)
  }

  @Test
  fun scan_responseOnABranchNamedAfterAnInterrupt_resolvesThatInterrupt() {
    // Arrange: the response answers a different call, made on a branch whose run id is `ask_1`.
    val events =
      listOf(
        requestEvent("wf@1/ask@1", "ask_1"),
        answerEvent("call_9", mapOf("result" to "ok"), branch = "wf@1.task@ask_1"),
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv").getValue("ask@1")

    // Assert
    assertEquals(mapOf<String, Any?>("ask_1" to "ok"), recovered.resolvedResponses)
  }

  @Test
  fun scan_replyOnACommonBranch_resolvesEachResponseByItsCallsBranch() {
    // Arrange: one reply on the shared branch answers `ask_b` and a call under `ask_1`.
    val innerCall =
      Event(
        author = "task",
        invocationId = "inv",
        branch = "wf@1.task@ask_1",
        content =
          Content(Role.MODEL, listOf(Part(functionCall = FunctionCall("f", emptyMap(), "c9")))),
      )
    val answers =
      answer("c9", mapOf("result" to "ok")).parts + answer("ask_b", mapOf("result" to "b")).parts
    val reply =
      Event(
        author = Role.USER,
        invocationId = "inv",
        branch = "wf@1",
        content = Content(Role.USER, answers),
      )
    val events =
      listOf(
        requestEvent("wf@1/ask@1", "ask_1"),
        requestEvent("wf@1/b@1", "ask_b"),
        innerCall,
        reply,
      )

    // Act
    val recovered = ResumeScan.scan(events, "wf@1", "inv")

    // Assert
    assertEquals(
      mapOf<String, Any?>("ask_1" to "ok"),
      recovered.getValue("ask@1").resolvedResponses,
    )
    assertEquals(mapOf<String, Any?>("ask_b" to "b"), recovered.getValue("b@1").resolvedResponses)
    assertTrue(recovered.getValue("ask@1").place.openInterrupts.isEmpty())
  }

  @Test
  fun intercept_nothingRecorded_rerunsADynamicNodeButSkipsAStaticOne() {
    // Arrange: history holds the node's path but no output, route or interrupt for it.
    val node = Emitter("n", "out")
    val recovered = RecoveredNode()

    // Act
    val asDynamic = ResumeScan.intercept(node, recovered, dynamic = true)
    val asStatic = ResumeScan.intercept(node, recovered)

    // Assert
    assertTrue(asDynamic.shouldRun)
    assertEquals(false, asStatic.shouldRun)
  }

  @Test
  fun runNode_inputTheChildsSchemaRejects_failsTheCallerBeforeTheChildRuns() {
    // Arrange: `count` is not an integer.
    val dispatcher =
      DispatchWithInput("dispatch", CountEcho("child"), input = mapOf("count" to "five"))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, dispatcher)))

    // Act
    val (events, error) = WorkflowSession(workflow).failingTurn(userMessage("go"))

    // Assert: the caller reports the failure, and the child never ran.
    assertTrue(error is IllegalArgumentException, "expected a validation failure, got $error")
    val failed = events.single { it.errorCode != null }
    assertEquals("wf@1/dispatch@1", failed.nodeInfo?.path)
    assertTrue(events.none { it.nodeInfo?.path?.startsWith("wf@1/dispatch@1/child") == true })
  }

  @Test
  fun runNode_functionNodeChild_checksTheInputThroughItsOwnConversion() {
    // Arrange: `sum` takes a list of integers, and the second item is not one.
    val sum =
      node("sum", inputSchema = Schema(type = Type.ARRAY, items = Schema(type = Type.INTEGER))) {
        _,
        xs: List<Int> ->
        xs.sum()
      }
    val accepted = DispatchWithInput("ok", sum, input = listOf(1, 2))
    val rejected = DispatchWithInput("bad", sum, input = listOf(1, "s3cret"))

    // Act
    val events =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, accepted))))
        .turn(userMessage("go"))
    val (_, error) =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, rejected))))
        .failingTurn(userMessage("go"))

    // Assert: the caller applies the child's own value-free input check.
    assertEquals(3L, events.single { it.nodeInfo?.path == "wf@1/ok@1" && it.output != null }.output)
    assertTrue(error is NodeInputValidationException, "expected the node's own check, got $error")
    assertFalse("s3cret" in error.message.orEmpty())
  }

  /** A replayed message node gives its successor the message it gave live, not its text. */
  @Test
  fun resume_messageOutputNode_isRehydratedToItsMessage() {
    // Arrange: the message node finishes on the first turn while its sibling asks for input.
    val chat = MessageOutput("chat", "agent said hi")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("chat" to modelMessage("agent said hi"), "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  /** A replayed thought-only message keeps its thought part, as the successor got it live. */
  @Test
  fun resume_replayedThoughtOnlyMessage_isReplayedAsTheMessage() {
    // Arrange: the message node finishes on the first turn while its sibling asks for input.
    val chat = MessageOutput("chat", "pondering", thought = true)
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    val thought =
      Content(role = Role.MODEL, parts = listOf(Part(text = "pondering", thought = true)))
    assertEquals(mapOf("chat" to thought, "ask" to mapOf("v" to 1L)), joinEvent.output)
  }

  /** A replayed message is sent again as the output, marked as a message, for the next resume. */
  @Test
  fun resume_replayedMessageOutput_isResentAsAMessageForTheNextResume() {
    // Arrange: the message node finishes on the first turn while two siblings ask for input.
    val chat = MessageOutput("chat", "agent said hi")
    val first = Ask("first", RequestInput(interruptId = "ask_1", message = "need input"))
    val second = Ask("second", RequestInput(interruptId = "ask_2", message = "need more"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, chat),
            Edge(Start, first),
            Edge(Start, second),
            Edge(chat, join),
            Edge(first, join),
            Edge(second, join),
          ),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val resumed = session.turn(answer("ask_1", mapOf("v" to 1L)))
    val final = session.turn(answer("ask_2", mapOf("v" to 2L)))

    // Assert
    val resent = resumed.single { it.nodeInfo?.path == "wf@1/chat@1" }
    assertNull(resent.content)
    assertEquals(true, resent.nodeInfo?.messageAsOutput)
    val joinEvent = final.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(modelMessage("agent said hi"), (joinEvent.output as Map<*, *>)["chat"])
  }

  /** A node's message output is marked, so a stored session reads it back as the message. */
  @Test
  fun resume_nodeOutputtingAMessage_isRehydratedToTheMessage() {
    // Arrange: the node emits a message as its output while its sibling asks for input.
    val chat = RunCountingEmitter("chat", modelMessage("agent said hi"))
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)

    // Act
    val first = session.turn(userMessage("go"))
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val live = first.single { it.nodeInfo?.path == "wf@1/chat@1" && it.output != null }
    assertEquals(true, live.nodeInfo?.messageAsOutput)
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("chat" to modelMessage("agent said hi"), "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  /** A child workflow ending in a message node outputs its checked value after a resume. */
  @Test
  fun resume_childWorkflowEndingInAMessageNode_outputsTheCheckedValue() {
    // Arrange: the child's object schema reads its terminal node's message as JSON.
    val inner =
      Workflow(
        name = "inner",
        edges = listOf(Edge(Start, MessageOutput("chat", """{"age": 3}"""))),
        outputSchema = AGE_SCHEMA,
      )
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, inner), Edge(Start, ask), Edge(inner, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("inner" to mapOf("age" to 3L), "ask" to mapOf("v" to 1L)), joinEvent.output)
  }

  /** A caller that delegates to a node outputting a message replays the message. */
  @Test
  fun resume_callerDelegatingToANodeOutputtingAMessage_isRehydratedToTheMessage() {
    // Arrange: the caller finishes on the first turn while its sibling asks for input.
    val caller = DelegateToChild("caller", RunCountingEmitter("chat", modelMessage("hi")))
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, caller), Edge(Start, ask), Edge(caller, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("caller" to modelMessage("hi"), "ask" to mapOf("v" to 1L)), joinEvent.output)
  }

  /** A caller that delegates to an agent outputs the agent's text live, and replays it too. */
  @Test
  fun resume_callerDelegatingToASingleTurnAgent_isRehydratedToTheAgentsText() {
    // Arrange: the caller finishes on the first turn while its sibling asks for input.
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { _ -> flowOf(LlmResponse(content = modelMessage("agent said hi"))) },
        mode = AgentMode.SINGLE_TURN,
      )
    val caller = DelegateToChild("caller", agent)
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, caller), Edge(Start, ask), Edge(caller, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("caller" to "agent said hi", "ask" to mapOf("v" to 1L)), joinEvent.output)
  }

  /** An event marked as a message whose output is not a message keeps that output. */
  @Test
  fun scan_eventMarkedAsAMessageWithAPlainOutput_keepsTheOutput() {
    // Arrange
    val event =
      Event(
        author = "wf",
        invocationId = "inv",
        output = "hi",
        nodeInfo = NodeInfo(path = "wf@1/chat@1", messageAsOutput = true),
      )

    // Act
    val recovered = ResumeScan.scan(listOf(event), "wf@1", "inv").getValue("chat@1")

    // Assert
    assertEquals("hi", recovered.output)
  }

  /** A message in the output field of a stored event reads back as the message. */
  @Test
  fun scan_messageInTheOutputFieldOfAStoredEvent_isReadBackAsTheMessage() {
    // Arrange: the event goes through JSON, as a stored session keeps it.
    val resent =
      Event(
        author = "wf",
        invocationId = "inv",
        output = modelMessage("hi"),
        nodeInfo = NodeInfo(path = "wf@1/chat@1", messageAsOutput = true),
      )
    val stored =
      adkJson.decodeFromString(
        Event.serializer(),
        adkJson.encodeToString(Event.serializer(), resent),
      )

    // Act
    val recovered = ResumeScan.scan(listOf(stored), "wf@1", "inv").getValue("chat@1")

    // Assert
    assertEquals(modelMessage("hi"), recovered.output)
  }

  /** An event marked as a message whose output is a map that is not a message keeps the map. */
  @Test
  fun scan_eventMarkedAsAMessageWithAMapOutput_keepsTheMap() {
    // Arrange
    val event =
      Event(
        author = "wf",
        invocationId = "inv",
        output = mapOf("v" to 1L),
        nodeInfo = NodeInfo(path = "wf@1/chat@1", messageAsOutput = true),
      )

    // Act
    val recovered = ResumeScan.scan(listOf(event), "wf@1", "inv").getValue("chat@1")

    // Assert
    assertEquals(mapOf("v" to 1L), recovered.output)
  }

  /** An event marked as a message whose map output does not convert to a message keeps it. */
  @Test
  fun scan_eventMarkedAsAMessageWithAMapThatIsNotAMessage_keepsTheMap() {
    // Arrange
    val event =
      Event(
        author = "wf",
        invocationId = "inv",
        output = mapOf("parts" to "x"),
        nodeInfo = NodeInfo(path = "wf@1/chat@1", messageAsOutput = true),
      )

    // Act
    val recovered = ResumeScan.scan(listOf(event), "wf@1", "inv").getValue("chat@1")

    // Assert
    assertEquals(mapOf("parts" to "x"), recovered.output)
  }

  /** Only an [LlmAgent] outputs its text; any other agent replays the message it output. */
  @Test
  fun resume_customAgentMessageOutput_isRehydratedToItsMessage() {
    // Arrange: the agent finishes on the first turn while its sibling asks for input.
    val agent = MessageAgent("agent", "agent said hi")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, agent), Edge(Start, ask), Edge(agent, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("agent" to modelMessage("agent said hi"), "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  /** An agent's output is its text, so a replayed agent gives the text, as it did live. */
  @Test
  fun resume_singleTurnAgentWithoutOutputSchema_isRehydratedToItsText() {
    // Arrange: the agent finishes on the first turn while its sibling asks for input.
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel("model") { _ -> flowOf(LlmResponse(content = modelMessage("agent said hi"))) },
        mode = AgentMode.SINGLE_TURN,
      )
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, agent), Edge(Start, ask), Edge(agent, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("agent" to "agent said hi", "ask" to mapOf("v" to 1L)), joinEvent.output)
  }

  /**
   * A message's JSON text reaches a typed successor that asks to confirm, also after the resume.
   */
  @Test
  fun resume_messageOutputIntoTypedNodeThatConfirms_readsTheMessageAsJson() {
    // Arrange: the typed node asks to confirm, so it reads the replayed message on the next turn.
    val chat = MessageOutput("chat", """{"id": "u1", "age": "3"}""")
    val describe =
      node<HitlProfile, String>("describe", requireConfirmation = true) { _, profile ->
        "${profile.id}:${profile.age}"
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, chat), Edge(chat, describe)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(answer("wf_tool_confirmation:wf@1/describe@1", mapOf("confirmed" to true)))

    // Assert
    assertEquals(
      "u1:3",
      events.single { it.nodeInfo?.path == "wf@1/describe@1" && it.output != null }.output,
    )
  }

  /**
   * A single event carrying both content and a message output is marked as a message output, so a
   * JSON-backed store replays the message output across resumes rather than a map.
   */
  @Test
  fun resume_eventWithContentAndMessageOutputFromJsonStore_replaysTheMessage() {
    // Arrange: one event emits both a progress message and a Content output while siblings pause.
    val chat =
      RunCountingEmitter(
        "chat",
        Event(content = modelMessage("working"), output = modelMessage("agent said hi")),
      )
    val first = Ask("first", RequestInput(interruptId = "ask_1", message = "need input"))
    val second = Ask("second", RequestInput(interruptId = "ask_2", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, chat),
            Edge(Start, first),
            Edge(Start, second),
            Edge(chat, join),
            Edge(first, join),
            Edge(second, join),
          ),
      )
    val session = WorkflowSession(workflow, sessionService = JsonSessionService())

    // Act
    val live = session.turn(userMessage("go"))
    session.advance(answer("ask_1", mapOf("v" to 1L)))
    val final = session.turn(answer("ask_2", mapOf("v" to 2L)))

    // Assert
    val chatEvent = live.single { it.nodeInfo?.path == "wf@1/chat@1" && it.output != null }
    assertEquals(true, chatEvent.nodeInfo?.messageAsOutput)
    val joinEvent = final.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf(
        "chat" to modelMessage("agent said hi"),
        "first" to mapOf("v" to 1L),
        "second" to mapOf("v" to 2L),
      ),
      joinEvent.output,
    )
  }

  /**
   * An event that already sets `messageAsOutput = true` alongside both `content` and a `Content`
   * `output` keeps its `output` field and replays that `output` after a JSON-store resume.
   */
  @Test
  fun resume_preMarkedEventWithContentAndMessageOutputFromJsonStore_keepsTheOutput() {
    // Arrange: the node emits an already-marked event with both content and a Content output.
    val chat =
      RunCountingEmitter(
        "chat",
        Event(
          content = modelMessage("working"),
          output = modelMessage("agent said hi"),
          nodeInfo = NodeInfo(messageAsOutput = true),
        ),
      )
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow, sessionService = JsonSessionService())

    // Act
    val live = session.turn(userMessage("go"))
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val chatEvent = live.single { it.nodeInfo?.path == "wf@1/chat@1" }
    assertEquals(modelMessage("agent said hi"), chatEvent.output)
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("chat" to modelMessage("agent said hi"), "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  /**
   * A typed successor that confirms after resuming from a JSON-backed store parses a Content output
   * carried alongside content on the same event.
   */
  @Test
  fun resume_eventWithContentAndMessageOutputIntoTypedNodeFromJsonStore_readsTheMessageAsJson() {
    // Arrange: one event emits both content and a JSON-bearing Content output before confirmation.
    val chat =
      RunCountingEmitter(
        "chat",
        Event(
          content = modelMessage("working"),
          output = modelMessage("""{"id": "u1", "age": "3"}"""),
        ),
      )
    val describe =
      node<HitlProfile, String>("describe", requireConfirmation = true) { _, profile ->
        "${profile.id}:${profile.age}"
      }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, chat), Edge(chat, describe)))
    val session = WorkflowSession(workflow, sessionService = JsonSessionService())
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(answer("wf_tool_confirmation:wf@1/describe@1", mapOf("confirmed" to true)))

    // Assert
    assertEquals(
      "u1:3",
      events.single { it.nodeInfo?.path == "wf@1/describe@1" && it.output != null }.output,
    )
  }

  /** An unmarked map output whose keys match Content's JSON shape stays a map on resume. */
  @Test
  fun scan_unmarkedMessageShapedMapOutput_keepsTheMap() {
    // Arrange
    val map = mapOf("role" to "model", "parts" to listOf(mapOf("text" to "hi")))
    val event =
      Event(
        author = "wf",
        invocationId = "inv",
        output = map,
        nodeInfo = NodeInfo(path = "wf@1/chat@1"),
      )

    // Act
    val recovered = ResumeScan.scan(listOf(event), "wf@1", "inv").getValue("chat@1")

    // Assert
    assertEquals(map, recovered.output)
  }

  /** A message-as-output node's JSON text reaches a typed successor as that type, live. */
  @Test
  fun messageOutput_intoTypedNode_isReadAsJson() {
    // Arrange
    val chat = MessageOutput("chat", """{"id": "u1", "age": "3"}""")
    val describe = node("describe") { _, profile: HitlProfile -> "${profile.id}:${profile.age}" }
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, chat), Edge(chat, describe)))
    val session = WorkflowSession(workflow)

    // Act
    val events = session.turn(userMessage("go"))

    // Assert
    assertEquals("u1:3", events.single { it.nodeInfo?.path == "wf@1/describe@1" }.output)
  }

  @Test
  fun resume_messageOutputNodeWithOutputSchema_isRehydratedToTheParsedValue() {
    // Arrange: the message is JSON text that the node's output schema describes.
    val schema =
      Schema(type = Type.OBJECT, properties = mapOf("city" to Schema(type = Type.STRING)))
    val chat = MessageOutput("chat", """{"city": "Paris"}""", outputSchema = schema)
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the text comes back as the object, not as a string.
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("chat" to mapOf("city" to "Paris"), "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  /** An enum output schema rehydrates a message naming a value, quoted or not, as the value. */
  @Test
  fun resume_messageOutputNodeWithEnumSchema_isRehydratedToTheEnumValue() {
    // Arrange
    val schema = Schema(type = Type.STRING, enum = listOf("LOW", "HIGH"))
    fun resumedJoin(text: String): Any? {
      val chat = MessageOutput("chat", text, outputSchema = schema)
      val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
      val join = JoinNode("j")
      val workflow =
        Workflow(
          name = "wf",
          edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
        )
      val session = WorkflowSession(workflow)
      session.advance(userMessage("go"))
      val events = session.turn(answer("ask_1", mapOf("v" to 1L)))
      return events.single { it.nodeInfo?.path == "wf@1/j@1" }.output
    }

    // Act
    val quoted = resumedJoin("\"HIGH\"")
    val plain = resumedJoin("HIGH")

    // Assert
    val expected = mapOf("chat" to "HIGH", "ask" to mapOf("v" to 1L))
    assertEquals(expected, quoted)
    assertEquals(expected, plain)
  }

  @Test
  fun resume_messageOutputNodeWithAFencedReply_isRehydratedToTheParsedValue() {
    // Arrange: adk-python test_resume_replays_schema_agent_output_as_parsed_live (fenced case).
    val schema =
      Schema(type = Type.OBJECT, properties = mapOf("city" to Schema(type = Type.STRING)))
    val chat = MessageOutput("chat", "```json\n{\"city\": \"Paris\"}\n```", outputSchema = schema)
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, chat), Edge(Start, ask), Edge(chat, join), Edge(ask, join)),
      )
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(
      mapOf("chat" to mapOf("city" to "Paris"), "ask" to mapOf("v" to 1L)),
      joinEvent.output,
    )
  }

  @Test
  fun resume_nodeThatFailedInAnEarlierTurn_reruns() {
    // Arrange: the sibling fails after the request was raised, which ends the first turn.
    val flaky = FailsFirstRun("flaky")
    val ask = Ask("ask", RequestInput(interruptId = "ask_1", message = "need input"))
    val join = JoinNode("j")
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, ask), Edge(Start, flaky), Edge(ask, join), Edge(flaky, join)),
      )
    val session = WorkflowSession(workflow)
    val (_, firstError) = session.failingTurn(userMessage("go"))

    // Act
    val events = session.turn(answer("ask_1", mapOf("v" to 1L)))

    // Assert: the failure left no result to replay, so the node ran again and succeeded.
    assertTrue(firstError is TestNodeException, "expected the first turn to fail")
    val joinEvent = events.single { it.nodeInfo?.path == "wf@1/j@1" }
    assertEquals(mapOf("ask" to mapOf("v" to 1L), "flaky" to "recovered"), joinEvent.output)
  }

  @Test
  fun resume_nodeCompletingATransfer_checkpointsLikeARealRun() {
    // Arrange
    val node = TransferAfterInterrupt("node")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, node)))
    val session = WorkflowSession(workflow)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("t_1", mapOf("result" to "ok"), name = "approve"))

    // Assert: the resumed turn announces the node as a running step, as a real run would.
    val running = NodeState(status = NodeStatus.RUNNING).toCheckpoint()
    val checkpoints = events.mapNotNull { it.actions.agentState }
    assertContains(
      checkpoints,
      TypedData.MapValue(mapOf(NodeState.NODES_KEY to TypedData.MapValue(mapOf("node" to running)))),
    )
  }

  @Test
  fun intercept_answeredNodeThatDoesNotRerun_completesWithAllAnswersAsAMap() {
    // Arrange: two answered interrupts and no recorded output.
    val recovered =
      RecoveredNode().apply {
        interruptIds += listOf("a", "b")
        resolvedResponses += mapOf("a" to 1L, "b" to 2L)
      }

    // Act
    val interception = ResumeScan.intercept(Emitter("n", "out"), recovered)

    // Assert
    assertEquals(false, interception.shouldRun)
    assertEquals(mapOf<String, Any?>("a" to 1L, "b" to 2L), interception.output)
  }

  @Test
  fun intercept_unresolvedInterruptWithPartialProgress_rerunsOnlyWhenRerunOnResumeIsTrue() {
    // Arrange: one interrupt is answered while another is still unresolved.
    val partialProgress =
      RecoveredNode().apply {
        interruptIds += listOf("a", "b")
        resolvedResponses["a"] = 1L
      }
    val noProgress = RecoveredNode().apply { interruptIds += listOf("a", "b") }
    val rerunNode = DispatchAsk("rerun", Emitter("c", "out"))
    val staticNode = Emitter("static", "out")

    // Act
    val rerunWithProgress = ResumeScan.intercept(rerunNode, partialProgress)
    val rerunWithoutProgress = ResumeScan.intercept(rerunNode, noProgress)
    val staticWithProgress = ResumeScan.intercept(staticNode, partialProgress)

    // Assert: only a `rerunOnResume` node that has at least one resolved answer runs again, free to
    // go on without the rest as in Python; the others stay waiting on the unresolved interrupt ids.
    assertTrue(rerunWithProgress.shouldRun)
    assertEquals(mapOf<String, Any?>("a" to 1L), rerunWithProgress.resumeInputs)
    assertEquals(emptySet(), rerunWithProgress.interrupts)
    assertFalse(rerunWithoutProgress.shouldRun)
    assertEquals(setOf("a", "b"), rerunWithoutProgress.interrupts)
    assertFalse(staticWithProgress.shouldRun)
    assertEquals(setOf("b"), staticWithProgress.interrupts)
  }

  @Test
  fun processRehydratedOutput_outputNoLongerFitsTheSchema_resumesUnvalidated() {
    // Arrange: the schema now requires a property the stored JSON lacks.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("city" to Schema(type = Type.STRING)),
        required = listOf("city"),
      )
    val node = MessageOutput("chat", "", outputSchema = schema)
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = """{"town": "Paris"}""")))

    // Act
    val output = ResumeScan.processRehydratedOutput(node, stored, delegated = false)

    // Assert
    assertEquals(mapOf("town" to "Paris"), output)
  }

  @Test
  fun processRehydratedOutput_fencedJson_isParsedLikeTheLivePath() {
    // adk-python test_strips_markdown_fence_like_the_live_path.
    val schema =
      Schema(type = Type.OBJECT, properties = mapOf("city" to Schema(type = Type.STRING)))
    val node = MessageOutput("chat", "", outputSchema = schema)
    val fenced = "```json\n{\"city\": \"Paris\"}\n```"
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = fenced)))

    val output = ResumeScan.processRehydratedOutput(node, stored, delegated = false)

    assertEquals(mapOf("city" to "Paris"), output)
  }

  @Test
  fun processRehydratedOutput_nonJsonOutputForObjectSchema_fails() {
    // Arrange
    val schema =
      Schema(type = Type.OBJECT, properties = mapOf("city" to Schema(type = Type.STRING)))
    val node = MessageOutput("chat", "", outputSchema = schema)
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = "not json")))

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        ResumeScan.processRehydratedOutput(node, stored, delegated = false)
      }

    // Assert
    assertContains(error.message!!, "Validation failed for rehydrated output against schema")
  }

  @Test
  fun validateAnswer_answerThatFits_isReturned() {
    // Arrange
    val response = mapOf("count" to 1)

    // Act
    val answer = validateAnswer(COUNT_SCHEMA, response, "ask_1")

    // Assert
    assertEquals(mapOf("count" to 1), answer)
  }

  @Test
  fun validateAnswer_answerWithoutADefaultedProperty_staysWithoutIt() {
    // Arrange
    val schema =
      COUNT_SCHEMA.copy(
        properties =
          COUNT_SCHEMA.properties!! + ("unit" to Schema(type = Type.STRING, default = "kg"))
      )

    // Act
    val answer = validateAnswer(schema, mapOf("count" to 1), "ask_1")

    // Assert: as in Python, a resume answer gets no defaults.
    assertEquals(mapOf("count" to 1), answer)
  }

  @Test
  fun validateAnswer_answerTheSchemaRejects_failsNamingTheInterrupt() {
    // Arrange
    val badCount = mapOf("result" to """{"count": "one"}""")
    val badBoolean = mapOf("result" to "yes")

    // Act
    val countError =
      assertFailsWith<IllegalArgumentException> { validateAnswer(COUNT_SCHEMA, badCount, "ask_1") }
    val boolError =
      assertFailsWith<IllegalArgumentException> {
        validateAnswer(Schema(type = Type.BOOLEAN), badBoolean, "a")
      }

    // Assert
    assertContains(countError.message!!, "Validation failed for interrupt ask_1: validation error")
    assertContains(boolError.message!!, "Validation failed for interrupt a")
  }

  @Test
  fun validateAnswer_textInResultEnvelope_isReadAsJsonUnlessTheSchemaTakesAString() {
    // Arrange
    val intOrString =
      Schema(anyOf = listOf(Schema(type = Type.INTEGER), Schema(type = Type.STRING)))
    fun answer(schema: Schema?, text: String) = validateAnswer(schema, mapOf("result" to text), "a")

    // Act
    val unschemed = answer(null, """{"a": 1}""")
    val forString = answer(Schema(type = Type.STRING), "42")
    val forUnion = answer(intOrString, "42")
    val forBoolean = answer(Schema(type = Type.BOOLEAN), "true")
    val forInteger = answer(Schema(type = Type.INTEGER), "25")

    // Assert
    assertEquals(mapOf("a" to 1L), unschemed)
    assertEquals("42", forString)
    assertEquals("42", forUnion)
    assertEquals(true, forBoolean)
    assertEquals(25L, forInteger)
  }

  @Test
  fun validateAnswer_enumSchemaInResultEnvelope_readsNameWithOrWithoutJsonQuotes() {
    // Arrange
    val enumSchema = Schema(type = Type.STRING, enum = listOf("LOW", "HIGH"))

    // Act
    val plain = validateAnswer(enumSchema, mapOf("result" to "HIGH"), "ask_1")
    val quoted = validateAnswer(enumSchema, mapOf("result" to "\"HIGH\""), "ask_1")
    val unknown =
      assertFailsWith<IllegalArgumentException> {
        validateAnswer(enumSchema, mapOf("result" to "\"FOO\""), "ask_1")
      }

    // Assert
    assertEquals("HIGH", plain)
    assertEquals("HIGH", quoted)
    assertContains(unknown.message.orEmpty(), "Validation failed for interrupt ask_1")
    assertContains(unknown.message.orEmpty(), "is not one of the schema's enum values")
  }

  @Test
  fun processRehydratedOutput_blankText_isNull() {
    // Arrange
    val node = MessageOutput("chat", "", outputSchema = COUNT_SCHEMA)
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = "  ")))

    // Act
    val output = ResumeScan.processRehydratedOutput(node, stored, delegated = false)

    // Assert
    assertNull(output)
  }

  @Test
  fun processRehydratedOutput_blankTextWithoutSchema_keepsTheMessage() {
    // Arrange
    val node = MessageOutput("chat", "")
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = "  ")))

    // Act
    val output = ResumeScan.processRehydratedOutput(node, stored, delegated = false)

    // Assert
    assertEquals(stored, output)
  }

  @Test
  fun processRehydratedOutput_stringSchema_keepsTheText() {
    // Arrange
    val node = MessageOutput("chat", "", outputSchema = Schema(type = Type.STRING))
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = "42")))

    // Act
    val output = ResumeScan.processRehydratedOutput(node, stored, delegated = false)

    // Assert
    assertEquals("42", output)
  }

  @Test
  fun processRehydratedOutput_enumSchemaWithQuotedNonMember_keepsRawText() {
    // Arrange
    val enumSchema = Schema(type = Type.STRING, enum = listOf("LOW", "HIGH"))
    val node = MessageOutput("chat", "", outputSchema = enumSchema)
    val unknown = Content(role = Role.MODEL, parts = listOf(Part(text = "\"FOO\"")))
    val padded = Content(role = Role.MODEL, parts = listOf(Part(text = "\" HIGH\"")))

    // Act
    val unknownOutput = ResumeScan.processRehydratedOutput(node, unknown, delegated = false)
    val paddedOutput = ResumeScan.processRehydratedOutput(node, padded, delegated = false)

    // Assert
    assertEquals("\"FOO\"", unknownOutput)
    assertEquals("\" HIGH\"", paddedOutput)
  }

  @Test
  fun validateAnswer_undeclaredKey_isKept() {
    // Arrange
    val extra = mapOf("count" to 1, "note" to "x")

    // Act
    val kept = validateAnswer(COUNT_SCHEMA, extra, "ask_1")

    // Assert
    assertEquals(extra, kept)
  }

  @Test
  fun validateAnswer_null_failsATypedSchema() {
    // Act / Assert
    assertFailsWith<IllegalArgumentException> { validateAnswer(COUNT_SCHEMA, null, "ask_1") }
  }

  @Test
  fun requestInput_toEventWithAPayloadWithNoJsonForm_throws() {
    // Arrange: a raw payload, as a custom node emits it.
    val request = RequestInput(interruptId = "ask_1", payload = Any())

    // Act
    val error = assertFailsWith<IllegalArgumentException> { request.toEvent() }

    // Assert
    assertContains(error.message.orEmpty(), "AnySerializer")
  }

  @Test
  @OptIn(AdkJavaInteropApi::class)
  fun requestInput_toBuilder_roundTripsEveryProperty() {
    // Arrange
    val request =
      RequestInput(
        interruptId = "ask_1",
        message = "age?",
        payload = mapOf("hint" to "years"),
        responseSchema = AGE_SCHEMA,
      )

    // Act
    val rebuilt = request.toBuilder().build()

    // Assert
    assertEquals(request.copy(), rebuilt)
  }

  @Test
  fun processRehydratedOutput_bareWordForObjectSchema_fails() {
    // Arrange: a lone word is not JSON, so it cannot stand in for the object.
    val node = MessageOutput("chat", "", outputSchema = AGE_SCHEMA)
    val stored = Content(role = Role.MODEL, parts = listOf(Part(text = "hello")))

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        ResumeScan.processRehydratedOutput(node, stored, delegated = false)
      }

    // Assert
    assertContains(error.message!!, "Validation failed for rehydrated output against schema")
  }

  @Test
  fun requestInput_unitNode_answerBecomesTheOutput() {
    // Arrange
    val ask = node<Any?, Unit>("ask") { _, _ -> requestInput(interruptId = "ask_u") }
    val session = WorkflowSession(Workflow("wf", listOf(Edge(Start, ask))))

    // Act
    val asked = session.turn(userMessage("go"))
    val answered = session.turn(answer("ask_u", mapOf("result" to "yes")))

    // Assert: the answer is the output as saved, though the node returns Unit.
    assertEquals("ask_u", asked.flatMap { it.functionCalls() }.single().id)
    assertEquals("yes", answered.single { it.nodeInfo?.path == "wf@1/ask@1" }.output)
  }

  // -- Confirmation --

  @Test
  fun requireConfirmation_unanswered_asksWithTheInputAndSkipsTheBody() {
    // Arrange
    var runs = 0
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { _, _ ->
        runs += 1
        RemovalResult(removed = true)
      }

    // Act
    val events = WorkflowSession(removalWorkflow(remove)).turn(userMessage("go"))

    // Assert
    val call = events.flatMap { it.functionCalls() }.single()
    assertEquals(REMOVAL_CONFIRMATION_ID, call.id)
    assertEquals(
      "Please approve or reject the tool call remove_file().",
      call.args[RequestInput.MESSAGE_KEY],
    )
    assertEquals(
      mapOf("tool_name" to "remove_file", "args" to mapOf("path" to "/tmp/a")),
      call.args[RequestInput.PAYLOAD_KEY],
    )
    assertTrue(call.args[RequestInput.RESPONSE_SCHEMA_KEY] != null)
    assertEquals(0, runs)
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/reply@1" })
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun requireConfirmation_toBuilderCopy_stillAsks() {
    // Arrange
    var runs = 0
    val always =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { _, _ ->
        runs += 1
        RemovalResult(removed = true)
      }
    val decided =
      node<RemovalTarget, RemovalResult>(
        "remove_file",
        requireConfirmation = { _, target -> target.path.startsWith("/tmp") },
      ) { _, _ ->
        runs += 1
        RemovalResult(removed = true)
      }

    // Act
    val alwaysCopy = always.toBuilder().description("copy").build()
    val decidedCopy = decided.toBuilder().description("copy").build()
    val alwaysCalls =
      WorkflowSession(removalWorkflow(alwaysCopy)).turn(userMessage("go")).flatMap {
        it.functionCalls()
      }
    val decidedCalls =
      WorkflowSession(removalWorkflow(decidedCopy)).turn(userMessage("go")).flatMap {
        it.functionCalls()
      }

    // Assert
    assertEquals(listOf(REMOVAL_CONFIRMATION_ID), alwaysCalls.map { it.id })
    assertEquals(listOf(REMOVAL_CONFIRMATION_ID), decidedCalls.map { it.id })
    assertEquals(0, runs)
  }

  @Test
  fun requireConfirmation_confirmed_runsTheBodyOnceWithTheAnswer() {
    // Arrange
    val seen = mutableListOf<ToolConfirmation?>()
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { ctx, _ ->
        seen += ctx.toolConfirmation
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val events =
      session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to true, "hint" to "ok")))

    // Assert
    assertEquals(mapOf("removed" to true), events.replyInput())
    assertEquals(listOf<ToolConfirmation?>(ToolConfirmation(confirmed = true, hint = "ok")), seen)
  }

  @Test
  fun requireConfirmation_rejected_outputsTheRejectionWithoutRunningTheBody() {
    // Arrange
    var runs = 0
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { _, _ ->
        runs += 1
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to false)))

    // Assert
    assertEquals(mapOf("error" to "This tool call is rejected."), events.replyInput())
    assertEquals(0, runs)
  }

  @Test
  fun requireConfirmation_answerWithoutConfirmed_rejectsTheRun() {
    // Arrange
    var runs = 0
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { _, _ ->
        runs += 1
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("hint" to "no")))

    // Assert
    assertEquals(mapOf("error" to "This tool call is rejected."), events.replyInput())
    assertEquals(0, runs)
  }

  @Test
  fun requireConfirmation_confirmedNodeWithNoOutput_isNotRerunWhenALaterNodeResumes() {
    // Arrange
    var runs = 0
    val remove = node<Any?, Unit>("remove_file", requireConfirmation = true) { _, _ -> runs += 1 }
    val review = Ask("review", RequestInput(interruptId = "review", message = "Review?"))
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, remove), Edge(remove, review)))
      )
    session.advance(userMessage("go"))
    session.advance(answer("wf_tool_confirmation:wf@1/remove_file@1", mapOf("confirmed" to true)))

    // Act
    session.advance(answer("review", mapOf("ok" to true)))

    // Assert
    assertEquals(1, runs)
  }

  @Test
  fun requireConfirmation_confirmedNodeThatDelegatesItsOutput_writesNoEmptyEventAndIsNotRerun() {
    // Arrange
    var runs = 0
    val child = node<Any?, String>("child") { _, _ -> "child_done" }
    val parent =
      node<Any?, String?>("parent", requireConfirmation = true) { ctx, _ ->
        runs += 1
        val unused = ctx.runNode(child, useAsOutput = true)
        null
      }
    val review = Ask("review", RequestInput(interruptId = "review", message = "Review?"))
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, parent), Edge(parent, review)))
      )
    session.advance(userMessage("go"))
    val confirmed =
      session.turn(answer("wf_tool_confirmation:wf@1/parent@1", mapOf("confirmed" to true)))

    // Act
    session.advance(answer("review", mapOf("ok" to true)))

    // Assert
    val parentEvents = confirmed.filter { it.nodeInfo?.path?.startsWith("wf@1/parent@1") == true }
    assertEquals(
      listOf<Pair<String?, Any?>>("wf@1/parent@1/child@1" to "child_done"),
      parentEvents.map { it.nodeInfo?.path to it.output },
    )
    assertEquals(1, runs)
  }

  @Test
  fun requireConfirmation_confirmedNodeWhoseOnlyOutputIsDropped_isNotRerunWhenALaterNodeResumes() {
    // Arrange: once confirmed, it delegates to a child with no output; its own fallback is dropped.
    var runs = 0
    var childRuns = 0
    val child =
      node<Any?, String?>("child") { _, _ ->
        childRuns += 1
        null
      }
    val parent =
      node<Any?, String?>("parent", requireConfirmation = true) { ctx, _ ->
        runs += 1
        val unused = ctx.runNode(child, useAsOutput = true)
        "fallback"
      }
    val review = Ask("review", RequestInput(interruptId = "review", message = "Review?"))
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, parent), Edge(parent, review)))
      )
    session.advance(userMessage("go"))
    session.advance(answer("wf_tool_confirmation:wf@1/parent@1", mapOf("confirmed" to true)))

    // Act
    session.advance(answer("review", mapOf("ok" to true)))

    // Assert
    assertEquals(1, runs)
    assertEquals(1, childRuns)
  }

  @Test
  fun requireConfirmation_parallelNode_asksForEachItemAndRunsOnlyTheConfirmedOnes() {
    // Arrange
    val runs = mutableListOf<Long>()
    val worker =
      parallelNode<Long, String>("worker", requireConfirmation = true) { _, item ->
        runs += item
        "done-$item"
      }
    val session = WorkflowSession(fanOutWorkflow(worker))

    // Act
    val asked = session.turn(userMessage("go"))
    val ids = asked.flatMap { it.functionCalls() }.mapNotNull { it.id }.sorted()
    check(ids.size == 3) { "expected one request per item" }
    session.advance(answer(ids[0], mapOf("confirmed" to true)))
    session.advance(answer(ids[1], mapOf("confirmed" to false)))
    val answered = session.turn(answer(ids[2], mapOf("confirmed" to true)))

    // Assert
    assertTrue(ids.all { it.startsWith("wf_tool_confirmation:wf@1/worker@1/") })
    assertEquals(
      listOf("done-1", mapOf("error" to "This tool call is rejected."), "done-3"),
      answered.replyInput(),
    )
    assertEquals(listOf(1L, 3L), runs)
  }

  @Test
  fun requireConfirmation_nullAnswer_failsTheResume() {
    // Arrange
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { _, _ ->
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val (events, error) =
      session.failingTurn(answer(REMOVAL_CONFIRMATION_ID, mapOf("result" to null)))

    // Assert
    assertContains(
      error.message.orEmpty(),
      "Validation failed for interrupt $REMOVAL_CONFIRMATION_ID",
    )
    assertTrue(events.none { it.functionCalls().isNotEmpty() })
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/reply@1" })
  }

  @Test
  fun requireConfirmation_dispatchedChild_parentReusesItsApprovalAndTheChildAsksSeparately() {
    // Arrange
    val calls = mutableListOf<String>()
    val child =
      node<Any?, String>("child", requireConfirmation = true) { _, _ ->
        calls += "child"
        "child_done"
      }
    val parent =
      node<Any?, Any?>("parent", requireConfirmation = true) { ctx, _ ->
        calls += "parent"
        ctx.runNode(child)
      }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, parent), Edge(parent, reply)))
      )
    session.advance(userMessage("go"))
    val childAsked =
      session.turn(answer("wf_tool_confirmation:wf@1/parent@1", mapOf("confirmed" to true)))
    val childId = childAsked.flatMap { it.functionCalls() }.mapNotNull { it.id }.single()

    // Act
    val answered = session.turn(answer(childId, mapOf("confirmed" to true)))

    // Assert
    assertEquals("wf_tool_confirmation:wf@1/parent@1/child@1", childId)
    assertEquals(listOf("parent", "parent", "child"), calls)
    assertEquals("child_done", answered.replyInput())
  }

  @Test
  fun requireConfirmation_dispatchedChildRejected_parentOutputsTheRejection() {
    // Arrange
    val calls = mutableListOf<String>()
    val child =
      node<Any?, String>("child", requireConfirmation = true) { _, _ ->
        calls += "child"
        "child_done"
      }
    val parent =
      node<Any?, Any?>("parent", requireConfirmation = true) { ctx, _ ->
        calls += "parent"
        ctx.runNode(child)
      }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, parent), Edge(parent, reply)))
      )
    session.advance(userMessage("go"))
    session.advance(answer("wf_tool_confirmation:wf@1/parent@1", mapOf("confirmed" to true)))

    // Act
    val answered =
      session.turn(
        answer("wf_tool_confirmation:wf@1/parent@1/child@1", mapOf("confirmed" to false))
      )

    // Assert
    assertEquals(listOf("parent", "parent"), calls)
    assertEquals(mapOf("error" to "This tool call is rejected."), answered.replyInput())
  }

  @Test
  fun requireConfirmation_rejectedNode_isReplayedNotRerunWhenASiblingResumes() {
    // Arrange
    var runs = 0
    val received = mutableListOf<Any?>()
    val askA = Ask("node_a", RequestInput(interruptId = "ask_a", message = "Input for A?"))
    val nodeB =
      node<Any?, String>("node_b", requireConfirmation = true) { _, _ ->
        runs += 1
        "result_b"
      }
    val downstreamB =
      node<Any?, String>("downstream_b") { _, input ->
        received += input
        "after_b"
      }
    val join = JoinNode("node_join")
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(
        Workflow(
          name = "wf",
          edges =
            listOf(
              Edge(Start, askA),
              Edge(Start, nodeB),
              Edge(nodeB, downstreamB),
              Edge(askA, join),
              Edge(downstreamB, join),
              Edge(join, reply),
            ),
        )
      )
    session.advance(userMessage("go"))
    val rejected =
      session.turn(answer("wf_tool_confirmation:wf@1/node_b@1", mapOf("confirmed" to false)))

    // Act
    val resumed = session.turn(answer("ask_a", mapOf("result" to "a_done")))

    // Assert
    assertEquals(0, runs)
    assertEquals(listOf<Any?>(mapOf("error" to "This tool call is rejected.")), received)
    assertTrue(rejected.none { it.nodeInfo?.path == "wf@1/reply@1" })
    assertEquals(mapOf("node_a" to "a_done", "downstream_b" to "after_b"), resumed.replyInput())
  }

  @Test
  fun requireConfirmationPredicate_typedInputMatches_asksOnceAndRunsTheBodyAfterApproval() {
    // Arrange
    val checked = mutableListOf<String>()
    var runs = 0
    val remove =
      node<RemovalTarget, RemovalResult>(
        "remove_file",
        requireConfirmation = { _, target ->
          checked += target.path
          target.path.startsWith("/prod")
        },
      ) { _, _ ->
        runs += 1
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove, path = "/prod/db"))

    // Act
    val asked = session.turn(userMessage("go"))
    val answered = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to true)))

    // Assert
    assertEquals(
      listOf(REMOVAL_CONFIRMATION_ID),
      asked.flatMap { it.functionCalls() }.map { it.id },
    )
    assertEquals(mapOf("removed" to true), answered.replyInput())
    assertEquals(1, runs)
    // The resumed run uses the answer without calling the predicate.
    assertEquals(listOf("/prod/db"), checked)
  }

  @Test
  fun requireConfirmationPredicate_typedInputDoesNotMatch_runsTheBodyWithoutAsking() {
    // Arrange
    val remove =
      node<RemovalTarget, RemovalResult>(
        "remove_file",
        requireConfirmation = { _, target -> target.path.startsWith("/prod") },
      ) { _, _ ->
        RemovalResult(removed = true)
      }

    // Act
    val events = WorkflowSession(removalWorkflow(remove, path = "/tmp/a")).turn(userMessage("go"))

    // Assert
    assertTrue(events.flatMap { it.functionCalls() }.isEmpty())
    assertEquals(mapOf("removed" to true), events.replyInput())
  }

  @Test
  fun requireConfirmationPredicate_rejected_outputsTheRejectionWithoutRunningTheBody() {
    // Arrange
    var runs = 0
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = { _, _ -> true }) {
        _,
        _ ->
        runs += 1
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to false)))

    // Assert
    assertEquals(mapOf("error" to "This tool call is rejected."), events.replyInput())
    assertEquals(0, runs)
  }

  @Test
  fun requireConfirmationPredicate_nullAnswer_failsWithoutDecidingAgain() {
    // Arrange
    var decisions = 0
    val remove =
      node<RemovalTarget, RemovalResult>(
        "remove_file",
        requireConfirmation = { _, _ -> (++decisions) == 1 },
      ) { _, _ ->
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val (_, error) = session.failingTurn(answer(REMOVAL_CONFIRMATION_ID, mapOf("result" to null)))

    // Assert
    assertContains(
      error.message.orEmpty(),
      "Validation failed for interrupt $REMOVAL_CONFIRMATION_ID",
    )
    assertEquals(1, decisions)
  }

  @Test
  fun requireConfirmationPredicate_confirmedNodeWithNoOutput_isNotRerunWhenALaterNodeResumes() {
    // Arrange
    var runs = 0
    val remove =
      node<Any?, Unit>("remove_file", requireConfirmation = { _, _ -> true }) { _, _ -> runs += 1 }
    val review = Ask("review", RequestInput(interruptId = "review", message = "Review?"))
    val session =
      WorkflowSession(
        Workflow(name = "wf", edges = listOf(Edge(Start, remove), Edge(remove, review)))
      )
    session.advance(userMessage("go"))
    session.advance(answer("wf_tool_confirmation:wf@1/remove_file@1", mapOf("confirmed" to true)))

    // Act
    session.advance(answer("review", mapOf("ok" to true)))

    // Assert
    assertEquals(1, runs)
  }

  @Test
  fun requireConfirmationPredicate_parallelNode_eachItemDecidesForItself() {
    // Arrange
    val runs = mutableListOf<Long>()
    val worker =
      parallelNode<Long, String>("worker", requireConfirmation = { _, item -> item > 1L }) { _, item
        ->
        runs += item
        "done-$item"
      }
    val session = WorkflowSession(fanOutWorkflow(worker))

    // Act
    val asked = session.turn(userMessage("go"))

    // Assert
    assertEquals(2, asked.flatMap { it.functionCalls() }.size)
    assertEquals(listOf(1L), runs)
  }

  @Test
  fun requireConfirmationPredicate_rerunOnResume_defaultsToTrueAndRejectsFalse() {
    // Act
    val noRerunError =
      assertFailsWith<WorkflowConfigurationException> {
        node<Any?, Any?>(
          "no_rerun",
          rerunOnResume = false,
          requireConfirmation = { _, _ -> true },
        ) { _, x ->
          x
        }
      }
    val defaulted =
      node<Any?, Any?>("defaulted", requireConfirmation = { _, _ -> true }) { _, x -> x }

    // Assert
    assertContains(noRerunError.message.orEmpty(), "must rerun on resume")
    assertTrue(defaulted.rerunOnResume)
  }

  @Test
  fun node_noConfirmationArgument_runsWithoutAskingWhileALambdaPicksThePredicateOverload() {
    // Arrange
    val plain = node<Any?, String>("plain") { _, _ -> "ran" }
    val gated =
      node<Any?, String>("gated", requireConfirmation = { _, _ -> true }) { _, _ -> "ran" }
    val reply = CaptureInput("reply")
    val session =
      WorkflowSession(Workflow(name = "wf", edges = listOf(Edge(Start, plain), Edge(plain, reply))))

    // Act
    val events = session.turn(userMessage("go"))

    // Assert
    assertEquals("ran", events.replyInput())
    assertTrue(events.none { it.functionCalls().isNotEmpty() })
    assertFalse(plain.rerunOnResume)
    assertTrue(gated.rerunOnResume)
  }

  @Test
  fun requireConfirmation_rerunOnResume_defaultsToTrueAndRejectsFalse() {
    // Arrange
    val misconfigured: List<() -> FunctionNode<*, *>> =
      listOf(
        { node<Any?, Any?>("a", rerunOnResume = false, requireConfirmation = true) { _, x -> x } },
        {
          parallelNode<Long, Long>("b", rerunOnResume = false, requireConfirmation = true) { _, x ->
            x
          }
        },
      )

    // Act
    val built = node<Any?, Any?>("remove_file", requireConfirmation = true) { _, input -> input }
    val errors = misconfigured.map { assertFailsWith<WorkflowConfigurationException> { it() } }

    // Assert
    assertTrue(built.rerunOnResume)
    for (error in errors) assertContains(error.message.orEmpty(), "must rerun on resume")
  }

  @Test
  fun requireConfirmation_answerThatIsNotAConfirmation_failsTheTurn() {
    // Arrange
    val remove =
      node<RemovalTarget, RemovalResult>("remove_file", requireConfirmation = true) { _, _ ->
        RemovalResult(removed = true)
      }
    val session = WorkflowSession(removalWorkflow(remove))
    session.advance(userMessage("go"))

    // Act
    val (_, error) =
      session.failingTurn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to "yes")))

    // Assert
    assertTrue(error is IllegalArgumentException, "expected a validation failure, got $error")
    assertContains(error.message.orEmpty(), REMOVAL_CONFIRMATION_ID)
  }

  // -- Tool nodes --

  @Test
  fun toolNode_confirmed_runsTheToolOnceAndContinues() = inBothResumabilityModes { resumable ->
    // Arrange
    val tool = RemoveFileTool()
    val session = WorkflowSession(removalWorkflow(tool.asNode()), resumable)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to true)))

    // Assert
    assertEquals(mapOf("removed" to "/tmp/a"), events.replyInput())
    assertEquals(listOf<Any?>("/tmp/a"), tool.removed)
  }

  @Test
  fun toolNode_rejected_outputsTheToolsRejectionWithoutRunningIt() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = RemoveFileTool()
      val session = WorkflowSession(removalWorkflow(tool.asNode()), resumable)
      session.advance(userMessage("go"))

      // Act
      val events = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to false)))

      // Assert
      assertEquals(mapOf("error" to "This tool call is rejected."), events.replyInput())
      assertTrue(tool.removed.isEmpty())
    }

  @Test
  fun toolNode_answerWithoutConfirmed_rejectsTheCall() = inBothResumabilityModes { resumable ->
    // Arrange
    val tool = RemoveFileTool()
    val session = WorkflowSession(removalWorkflow(tool.asNode()), resumable)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer(REMOVAL_CONFIRMATION_ID, mapOf("hint" to "no")))

    // Assert
    assertEquals(mapOf("error" to "This tool call is rejected."), events.replyInput())
    assertTrue(tool.removed.isEmpty())
  }

  @Test
  fun toolNode_confirmationNotRequiredForTheArguments_runsTheToolWithoutAsking() {
    // Arrange
    val tool = RemoveFileTool(requiresConfirmation = { args -> args["path"] != "/tmp/a" })

    // Act
    val events = WorkflowSession(removalWorkflow(tool.asNode())).turn(userMessage("go"))

    // Assert
    assertTrue(events.flatMap { it.functionCalls() }.isEmpty())
    assertEquals(mapOf("removed" to "/tmp/a"), events.replyInput())
  }

  @Test
  fun toolNode_toolRequestsConfirmation_asksWithItsHintAndPayload() {
    // Arrange
    val tool = TransferTool()

    // Act
    val events = WorkflowSession(transferWorkflow(tool.asNode())).turn(userMessage("go"))

    // Assert
    val call = events.flatMap { it.functionCalls() }.single()
    assertEquals(TRANSFER_CONFIRMATION_ID, call.id)
    assertEquals("Approve the transfer?", call.args[RequestInput.MESSAGE_KEY])
    assertEquals(
      mapOf(
        "tool_name" to "transfer",
        "args" to mapOf("amount" to 5L),
        "confirmation_payload" to mapOf("limit" to 0L),
      ),
      call.args[RequestInput.PAYLOAD_KEY],
    )
    assertTrue(tool.transferred.isEmpty())
    assertTrue(events.none { it.nodeInfo?.path == "wf@1/reply@1" })
  }

  @Test
  fun toolNode_toolRequestedConfirmationApproved_rerunsItWithTheAnswer() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = TransferTool()
      val session = WorkflowSession(transferWorkflow(tool.asNode()), resumable)
      session.advance(userMessage("go"))

      // Act
      val events =
        session.turn(
          answer(
            TRANSFER_CONFIRMATION_ID,
            mapOf("confirmed" to true, "payload" to mapOf("limit" to 10L)),
          )
        )

      // Assert
      assertEquals(mapOf("transferred" to 5L, "limit" to 10L), events.replyInput())
      assertEquals(listOf<Any?>(5L), tool.transferred)
    }

  @Test
  fun toolNode_toolRequestedConfirmationRejected_letsTheToolDecide() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = TransferTool()
      val session = WorkflowSession(transferWorkflow(tool.asNode()), resumable)
      session.advance(userMessage("go"))

      // Act
      val events = session.turn(answer(TRANSFER_CONFIRMATION_ID, mapOf("confirmed" to false)))

      // Assert
      assertEquals(mapOf("status" to "declined"), events.replyInput())
      assertTrue(tool.transferred.isEmpty())
    }

  @Test
  fun toolNode_toolRequestedInput_rerunsItWithTheAnswer() = inBothResumabilityModes { resumable ->
    // Arrange
    val forecast =
      DummyTool(name = "forecast") { context, _ ->
        val city = context.resumeInputs["city_1"]
        if (city == null) RequestInput(interruptId = "city_1", message = "Which city?")
        else "Sunny in $city"
      }
    val session = WorkflowSession(inputWorkflow(forecast.asNode(), emptyMap()), resumable)
    session.advance(userMessage("go"))

    // Act
    val events = session.turn(answer("city_1", mapOf("result" to "Paris")))

    // Assert
    assertEquals("Sunny in Paris", events.replyInput())
  }

  @Test
  fun toolNode_confirmedToolWithNoOutput_isNotRerunWhenALaterNodeResumes() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = RecordCallTool(requiresConfirmation = true)
      val session = WorkflowSession(reviewAfterWorkflow(tool.asNode()), resumable)
      session.advance(userMessage("go"))
      session.advance(answer("wf_tool_confirmation:wf@1/record_call@1", mapOf("confirmed" to true)))

      // Act
      val unused = session.turn(answer("review", mapOf("ok" to true)))

      // Assert
      assertEquals(1, tool.runs)
    }

  @Test
  fun toolNode_toolWithNoOutput_isNotRerunWhenALaterNodeResumes() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = RecordCallTool()
      val session = WorkflowSession(reviewAfterWorkflow(tool.asNode()), resumable)
      session.advance(userMessage("go"))

      // Act
      val unused = session.turn(answer("review", mapOf("ok" to true)))

      // Assert
      assertEquals(1, tool.runs)
    }

  @Test
  fun toolNode_toolReturningNull_isNotRerunWhenALaterNodeResumes() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = RecordCallTool(result = { javaNull() })
      val session = WorkflowSession(reviewAfterWorkflow(tool.asNode()), resumable)
      session.advance(userMessage("go"))

      // Act
      val unused = session.turn(answer("review", mapOf("ok" to true)))

      // Assert
      assertEquals(1, tool.runs)
    }

  @Test
  fun toolNode_dynamicToolWithNoOutput_isNotRerunWhenItsCallerResumes() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = RecordCallTool()
      val record = tool.asNode()
      val driver =
        object : Node {
          override val name = "driver"
          override val rerunOnResume = true

          override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
            context.runNode(record, nodeInput = emptyMap<String, Any?>())
            if ("review" !in context.resumeInputs) requestInput("review", "Please review")
            emit("done")
          }
        }
      val session =
        WorkflowSession(
          Workflow(
            name = "wf",
            edges = listOf(Edge(Start, driver), Edge(driver, CaptureInput("reply"))),
          ),
          resumable,
        )
      session.advance(userMessage("go"))

      // Act
      val events = session.turn(answer("review", mapOf("ok" to true)))

      // Assert
      assertEquals(1, tool.runs)
      assertEquals("done", events.replyInput())
    }

  @Test
  fun toolNode_dynamicToolAskedForConfirmation_runsItWithTheAnswerAfterItsCallerReruns() =
    inBothResumabilityModes { resumable ->
      // Arrange
      val tool = RemoveFileTool()
      val remove = tool.asNode()
      val driver =
        object : Node {
          override val name = "driver"
          override val rerunOnResume = true

          override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
            emit(context.runNode(remove, nodeInput = mapOf("path" to "/tmp/a")))
          }
        }
      val session =
        WorkflowSession(
          Workflow(
            name = "wf",
            edges = listOf(Edge(Start, driver), Edge(driver, CaptureInput("reply"))),
          ),
          resumable,
        )
      val request = session.turn(userMessage("go")).flatMap { it.functionCalls() }.single()

      // Act
      val events =
        session.turn(
          answer("wf_tool_confirmation:wf@1/driver@1/remove_file@1", mapOf("confirmed" to true))
        )

      // Assert
      assertEquals("wf_tool_confirmation:wf@1/driver@1/remove_file@1", request.id)
      assertEquals(mapOf("removed" to "/tmp/a"), events.replyInput())
      assertEquals(listOf<Any?>("/tmp/a"), tool.removed)
    }

  @Test
  fun toolNode_toolFailsAfterAskingForConfirmation_failsWithoutAsking() {
    // Arrange
    val lookup =
      DummyTool(name = "lookup") { context, _ ->
        context.requestConfirmation(hint = "Look up the file?")
        throw IllegalStateException("no data")
      }
    val session = WorkflowSession(removalWorkflow(lookup.asNode()))

    // Act
    val (events, error) = session.failingTurn(userMessage("go"))

    // Assert
    assertEquals("no data", error.message)
    assertTrue(events.none { it.functionCalls().isNotEmpty() })
  }

  @Test
  fun toolNode_answerThatIsNotAConfirmation_failsTheTurn() = inBothResumabilityModes { resumable ->
    // Arrange
    val session = WorkflowSession(removalWorkflow(RemoveFileTool().asNode()), resumable)
    session.advance(userMessage("go"))

    // Act
    val (_, error) =
      session.failingTurn(answer(REMOVAL_CONFIRMATION_ID, mapOf("confirmed" to "maybe")))

    // Assert
    assertTrue(error is IllegalArgumentException, "expected a validation failure, got $error")
    assertContains(error.message.orEmpty(), REMOVAL_CONFIRMATION_ID)
  }
}
