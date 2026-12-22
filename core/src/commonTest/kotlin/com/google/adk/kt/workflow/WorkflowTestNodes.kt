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
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Content
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Test node helpers shared across the workflow test suites. Kept in one file so the open-source
 * build - which compiles the whole test source set together - sees a single definition of each.
 */

/** A tool named `run_child` that answers with `{"result": <what [runChild] returns>}`. */
internal fun childRunningTool(runChild: suspend (Context) -> Any?) =
  DummyTool(name = "run_child") { context, _ -> mapOf("result" to runChild(context)) }

/** An agent whose model calls [tool] once per id in [callIds], then says done. */
internal fun toolCallingAgent(
  tool: BaseTool,
  vararg callIds: String,
  name: String = "agent",
  mode: AgentMode? = null,
) =
  LlmAgent(
    name = name,
    model =
      DummyModel.createSequential(
        "model",
        callIds.map { modelFunctionCallResponse(tool.name, id = it) } +
          LlmResponse(content = modelMessage("Done.")),
      ),
    tools = listOf(tool),
    mode = mode,
  )

/** A failure thrown only by test nodes, so tests never mistake it for one raised by the runtime. */
internal class TestNodeException(message: String) : RuntimeException(message)

/** A live object with no JSON form, as a custom node might emit it. */
internal data class LiveOrder(val id: String)

/** A node that emits a fixed value as its output. */
internal class Emitter(override val name: String, private val value: Any?) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(value) }
}

/** A node that echoes the input it received, for asserting what a predecessor passed to it. */
internal class CaptureInput(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    emit(mapOf("received" to nodeInput))
  }
}

/** A bare node that emits a fixed value (null by default), for graph topology tests. */
internal class StubNode(override val name: String, private val value: Any? = null) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(value) }
}

/** Reports its output by assigning each of [values] in turn rather than by emitting an event. */
internal class OutputAssigner(
  override val name: String,
  private vararg val values: Any?,
  override val waitForOutput: Boolean = false,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    for (value in values) context.output = value
  }
}

/** Throws whatever [error] builds, so a runner's failure path can be observed. */
internal class ThrowingNode(override val name: String, private val error: () -> Throwable) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { throw error() }
}

/** Writes one state key, so where the delta lands is observable. */
internal class StateWriter(override val name: String, private val key: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.updateState(key, "v")
    emit("done")
  }
}

/** Records a state change, then throws, so the failure path's delta handling can be observed. */
internal class StateThenFailNode(
  override val name: String,
  private val key: String,
  private val value: Any,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.updateState(key, value)
    throw IllegalStateException("node failed")
  }
}

/**
 * Runs [child] through [Context.runNode], optionally in [scope], on [childInput] or, with
 * [forwardInput], on this node's own input, and emits what it returned.
 */
internal class ScopedDispatcher(
  override val name: String,
  private val child: Node,
  private val scope: String? = null,
  private val childInput: Any? = null,
  private val forwardInput: Boolean = false,
) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val input = if (forwardInput) nodeInput else childInput
    emit(context.runNode(child, nodeInput = input, overrideIsolationScope = scope))
  }
}

/** The `yes` tag route, for routing tests. */
internal fun yes() = Route.Tag("yes")

/** The `no` tag route, for routing tests. */
internal fun no() = Route.Tag("no")

/** The opening of the note that tells a single-turn agent no user reply will follow. */
internal const val NO_REPLY_NUDGE = "You will not receive any user replies"

/** The texts of this content's parts. */
internal fun Content.texts(): List<String> = parts.mapNotNull { it.text }

/** Runs [workflow] as an invocation root and collects the events it emits. */
internal fun runWorkflow(workflow: Workflow): List<Event> = runBlocking {
  workflow.runAsync(testInvocationContext()).toList()
}

/**
 * This exception's suppressed exceptions, plus those of the original when coroutine stack-trace
 * recovery rethrew a copy that carries it as its cause.
 */
internal val Throwable.allSuppressed: List<Throwable>
  get() = suppressedExceptions + cause?.suppressedExceptions.orEmpty()

/**
 * Runs [workflow] as an app's root node through [InMemoryRunner] and returns the stored session.
 */
internal fun runWorkflowAsApp(workflow: Workflow): Session = runNodeAsApp(workflow)

/** Runs [root], such as an LlmAgent, as an app's root node and returns the stored session. */
internal fun runNodeAsApp(root: Node): Session = runBlocking {
  val runner = InMemoryRunner(app = App(appName = "workflow_app", rootNode = root))
  runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go")).toList()
  checkNotNull(runner.sessionService.getSession(SessionKey("workflow_app", "user", "session")))
}

/** The session a run left, and what the run threw, if anything. */
internal data class AppRun(val session: Session, val failure: Throwable?)

/** Runs [workflow] like [runWorkflowAsApp], but returns a failed run instead of throwing. */
internal fun runWorkflowAsAppCatching(workflow: Workflow): AppRun = runBlocking {
  val runner = InMemoryRunner(app = App(appName = "workflow_app", rootNode = workflow))
  val failure =
    runCatching {
        runner
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go"))
          .toList()
      }
      .exceptionOrNull()
  val session = runner.sessionService.getSession(SessionKey("workflow_app", "user", "session"))
  AppRun(checkNotNull(session), failure)
}
