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
import com.google.adk.kt.agents.DEFERRED_HANDOFF_KEY
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.LoopAgent
import com.google.adk.kt.agents.ParallelAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.modelTransferToAgentResponse
import com.google.adk.kt.testing.textAgent
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/** Routes back for a second pass on its first run only. */
private class RepeatOnce(override val name: String) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    if (context.runId == "1") context.routes = listOf(Route.Tag("again"))
  }
}

/**
 * An agent that fails its first run, once [waitFor] completes if given, and answers on every later
 * one.
 */
private class FailsFirstRunAgent(
  name: String,
  private val waitFor: CompletableDeferred<Unit>? = null,
) : BaseAgent(name = name) {
  private var runs = 0

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
    runs++
    if (runs == 1) {
      waitFor?.await()
      throw TestNodeException("first run fails")
    }
    emit(Event(author = name, content = modelMessage("checked")))
  }
}

/** Runs [child] as a child node, and runs it again if that run fails. */
private class RunAgainOnFailure(override val name: String, private val child: Node) : Node {
  override val rerunOnResume: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    try {
      context.runNode(child)
    } catch (e: DynamicNodeFailedException) {
      context.runNode(child)
    }
  }
}

/** Runs [agent] as a node that retries a failed attempt once, at the same node path. */
private class RetriedOnce(private val agent: BaseAgent) : Node by agent {
  override val config: NodeConfig =
    NodeConfig(
      retryConfig =
        RetryConfig(
          maxAttempts = 2,
          initialDelay = Duration.ZERO,
          maxDelay = Duration.ZERO,
          jitter = 0.0,
        )
    )
}

/** Checkpoints of agents that run as workflow nodes in a resumable app. */
class AgentNodeStateTest {

  @Test
  fun runAsync_parallelAgentNodeRunTwice_runsItsSubAgentsBothTimes() = runBlocking {
    val research =
      ParallelAgent("research", subAgents = listOf(textAgent("web", "W"), textAgent("docs", "D")))
    val review = RepeatOnce("review")
    val workflow =
      workflow("wf") {
        Start then research then review
        review on "again" then research
      }

    val events =
      resumableRunner(workflow).runAsync("u", "s", newMessage = userMessage("go")).toList()

    assertEquals(
      listOf("wf@1/research@1", "wf@1/research@2"),
      events.filter { it.author == "web" && it.content != null }.map { it.nodeInfo?.path },
    )
  }

  @Test
  fun runAsync_sequentialAgentRunAgainAfterItFailed_startsAtItsFirstStep() = runBlocking {
    val steps =
      SequentialAgent(
        "steps",
        subAgents = listOf(textAgent("draft", "D"), FailsFirstRunAgent("check")),
      )
    val workflow = workflow("wf") { Start then RunAgainOnFailure("retry", steps) }

    val events =
      resumableRunner(workflow).runAsync("u", "s", newMessage = userMessage("go")).toList()

    assertEquals(
      listOf("wf@1/retry@1/steps@1", "wf@1/retry@1/steps@2"),
      events.filter { it.author == "draft" && it.content != null }.map { it.nodeInfo?.path },
    )
  }

  @Test
  fun runAsync_loopAgentRunAgainAfterItFailed_startsAtItsFirstStep() = runBlocking {
    val loop =
      LoopAgent(
        "loop",
        maxIterations = 1,
        subAgents = listOf(textAgent("draft", "D"), FailsFirstRunAgent("check")),
      )
    val workflow = workflow("wf") { Start then RunAgainOnFailure("retry", loop) }

    val events =
      resumableRunner(workflow).runAsync("u", "s", newMessage = userMessage("go")).toList()

    assertEquals(
      listOf("wf@1/retry@1/loop@1", "wf@1/retry@1/loop@2"),
      events.filter { it.author == "draft" && it.content != null }.map { it.nodeInfo?.path },
    )
  }

  @Test
  fun runAsync_retriedSequentialAgentNode_resumesAtTheFailedStep() = runBlocking {
    val steps =
      SequentialAgent(
        "steps",
        subAgents = listOf(textAgent("draft", "D"), FailsFirstRunAgent("check")),
      )
    val workflow = workflow("wf") { Start then RetriedOnce(steps) }

    val events =
      resumableRunner(workflow).runAsync("u", "s", newMessage = userMessage("go")).toList()

    assertEquals(1, events.count { it.author == "draft" && it.content != null })
    assertEquals(1, events.count { it.author == "check" && it.content != null })
  }

  @Test
  fun runAsync_retriedLoopAgentNode_resumesAtTheFailedStep() = runBlocking {
    val loop =
      LoopAgent(
        "loop",
        maxIterations = 1,
        subAgents = listOf(textAgent("draft", "D"), FailsFirstRunAgent("check")),
      )
    val workflow = workflow("wf") { Start then RetriedOnce(loop) }

    val events =
      resumableRunner(workflow).runAsync("u", "s", newMessage = userMessage("go")).toList()

    assertEquals(1, events.count { it.author == "draft" && it.content != null })
    assertEquals(1, events.count { it.author == "check" && it.content != null })
  }

  @Test
  fun runAsync_retriedParallelAgentNode_skipsTheSubAgentThatEnded() = runBlocking {
    val webEnded = CompletableDeferred<Unit>()
    val web =
      LlmAgent(
        name = "web",
        model =
          DummyModel.createSequential(
            "web-model",
            listOf(LlmResponse(content = modelMessage("W"))),
          ),
        afterAgentCallbacks =
          listOf(
            AfterAgentCallback {
              webEnded.complete(Unit)
              CallbackChoice.Continue(Unit)
            }
          ),
      )
    val research =
      ParallelAgent(
        "research",
        subAgents = listOf(web, FailsFirstRunAgent("gate", waitFor = webEnded)),
      )
    val workflow = workflow("wf") { Start then RetriedOnce(research) }

    val events =
      resumableRunner(workflow).runAsync("u", "s", newMessage = userMessage("go")).toList()

    assertEquals(1, events.count { it.author == "web" && it.content != null })
    assertEquals(1, events.count { it.author == "gate" && it.content != null })
  }

  @Test
  fun runAsync_deferredTransferAfterPausedTask_clearsAndEndsCoordinatorByNodePath() = runBlocking {
    var observedEndOfAgents: Map<String, Boolean>? = null
    var observedAgentStates: Map<String, TypedData>? = null
    val worker =
      sequentialLlm(
        "worker",
        LlmResponse(content = modelMessage("need info")),
        modelFunctionCallResponse("finish_task", mapOf("result" to "done")),
        mode = AgentMode.TASK,
      )
    val specialist = capturingSpecialist { ctx ->
      observedEndOfAgents = ctx.endOfAgents.toMap()
      observedAgentStates = ctx.agentStates.toMap()
    }
    val coordinator =
      sequentialLlm(
        "coordinator",
        modelParallelFunctionCallsResponse(
          FunctionCall("worker", mapOf("request" to "work")),
          FunctionCall("transfer_to_agent", mapOf("agent_name" to "specialist")),
        ),
        subAgents = listOf(worker, specialist),
      )
    val runner = resumableRunner(coordinator)
    val first = runner.runAsync("u", "s", newMessage = userMessage("go")).toList()

    val unused =
      runner
        .runAsync(
          "u",
          "s",
          invocationId = first.first().invocationId,
          newMessage = userMessage("ok"),
        )
        .toList()

    assertEquals(true, observedEndOfAgents?.get("coordinator@1"))
    assertFalse(observedAgentStates?.containsKey("coordinator@1") == true)
    assertNull(observedEndOfAgents?.get("coordinator"))
  }

  @Test
  fun runAsync_deferredHandoffAfterTask_endsCoordinatorByNodePath() = runBlocking {
    var observedEndOfAgents: Map<String, Boolean>? = null
    val worker = LlmAgent(name = "worker", model = DummyModel("w"), mode = AgentMode.TASK)
    val specialist = capturingSpecialist { ctx -> observedEndOfAgents = ctx.endOfAgents.toMap() }
    val coordinator =
      sequentialLlm(
        "coordinator",
        LlmResponse(content = modelMessage("unexpected")),
        subAgents = listOf(worker, specialist),
      )
    val runner = resumableRunner(coordinator)
    val session = runner.sessionService.createSession(SessionKey("app", "u", "s"))
    val unusedUser =
      runner.sessionService.appendEvent(
        session,
        Event(invocationId = "inv-1", author = "user", content = userMessage("go")),
      )
    val unusedDefer =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "inv-1",
          author = "coordinator",
          content = modelMessage("deferring"),
          customMetadata = mapOf(DEFERRED_HANDOFF_KEY to "specialist"),
          nodeInfo = NodeInfo(path = "coordinator@1"),
        ),
      )

    val unused = runner.runAsync("u", "s", invocationId = "inv-1").toList()

    assertEquals(true, observedEndOfAgents?.get("coordinator@1"))
    assertNull(observedEndOfAgents?.get("coordinator"))
  }

  @Test
  fun runAsync_taskTransfersToPeerChatWhichPauses_resumesRootCoordinator() = runBlocking {
    val specialist =
      sequentialLlm(
        "specialist",
        modelFunctionCallResponse("approve", id = "lr-1"),
        LlmResponse(content = modelMessage("specialist done")),
        tools = listOf(DummyTool("approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val worker =
      sequentialLlm("worker", modelTransferToAgentResponse("specialist"), mode = AgentMode.TASK)
    val coordinator =
      sequentialLlm(
        "coordinator",
        modelFunctionCallResponse("worker", mapOf("request" to "go"), id = "c-1"),
        LlmResponse(content = modelMessage("coordinator finished")),
        mode = AgentMode.CHAT,
        subAgents = listOf(worker, specialist),
      )
    val runner = resumableRunner(coordinator)
    val first = runner.runAsync("u", "s", newMessage = userMessage("hi")).toList()

    val resumed =
      runner
        .runAsync(
          "u",
          "s",
          invocationId = first.first().invocationId,
          newMessage = userFunctionResponse("approve", id = "lr-1", response = mapOf("ok" to true)),
        )
        .toList()

    assertTrue(
      resumed.any { it.author == "coordinator" && it.content?.text() == "coordinator finished" }
    )
  }

  @Test
  fun setupContextForResumedInvocation_rootOpenAtRun2_resumesRootAgent() = runBlocking {
    val specialist =
      LlmAgent(
        name = "specialist",
        model = DummyModel("s"),
        tools = listOf(DummyTool("approve", isLongRunning = true, onRun = { _, _ -> Unit })),
      )
    val coordinator =
      LlmAgent(
        name = "coordinator",
        mode = AgentMode.CHAT,
        model = DummyModel("c"),
        subAgents = listOf(specialist),
      )
    val runner =
      object :
        InMemoryRunner(
          app =
            App(
              appName = "app",
              rootNode = coordinator,
              resumabilityConfig = ResumabilityConfig(isResumable = true),
            )
        ) {
        suspend fun resumeCtx(sessionId: String, message: Content): InvocationContext {
          val session = checkNotNull(sessionService.getSession(SessionKey("app", "u", sessionId)))
          return setupContextForResumedInvocation(
            session,
            message,
            "inv-1",
            runConfig = null,
            stateDelta = null,
          )
        }
      }
    val session = runner.sessionService.createSession(SessionKey("app", "u", "s"))
    for (event in
      listOf(
        Event(invocationId = "inv-1", author = "user", content = userMessage("hi")),
        Event(
          invocationId = "inv-1",
          author = "coordinator",
          actions = EventActions(endOfAgent = true),
          nodeInfo = NodeInfo(path = "coordinator@1"),
        ),
        Event(
          invocationId = "inv-1",
          author = "coordinator",
          content = modelMessage("delegating"),
          nodeInfo = NodeInfo(path = "coordinator@2"),
        ),
        Event(
          invocationId = "inv-1",
          author = "specialist",
          content = modelFunctionCallResponse("approve", id = "lr-1").content,
          longRunningToolIds = setOf("lr-1"),
          nodeInfo = NodeInfo(path = "coordinator@2/specialist@1"),
        ),
      )) {
      val unused = runner.sessionService.appendEvent(session, event)
    }

    val ctx =
      runner.resumeCtx("s", userFunctionResponse("approve", id = "lr-1", mapOf("ok" to true)))

    assertEquals("coordinator", ctx.agent.name)
  }
}

/** A runner for [root] in an app with resumability on. */
private fun resumableRunner(root: Node): InMemoryRunner =
  InMemoryRunner(
    app =
      App(
        appName = "app",
        rootNode = root,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
  )

/** Builds an [LlmAgent] backed by a sequential [DummyModel] returning [responses]. */
private fun sequentialLlm(
  name: String,
  vararg responses: LlmResponse,
  mode: AgentMode? = null,
  tools: List<BaseTool> = emptyList(),
  subAgents: List<BaseAgent> = emptyList(),
): LlmAgent =
  LlmAgent(
    name = name,
    model = DummyModel.createSequential("$name-model", responses.toList()),
    mode = mode,
    tools = tools,
    subAgents = subAgents,
  )

/** Builds a `"specialist"` [LlmAgent] whose before-agent callback runs [onEnter]. */
private fun capturingSpecialist(onEnter: (InvocationContext) -> Unit): LlmAgent =
  LlmAgent(
    name = "specialist",
    model = DummyModel("specialist-model"),
    beforeAgentCallbacks =
      listOf(
        BeforeAgentCallback { cb ->
          onEnter(cb.invocationContext)
          CallbackChoice.Continue(cb.eventActions)
        }
      ),
  )
