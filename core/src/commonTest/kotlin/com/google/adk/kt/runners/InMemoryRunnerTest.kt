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

package com.google.adk.kt.runners

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionNotFoundException
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.sessions.State
import com.google.adk.kt.summarizer.EventSummarizer
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.summarizer.LlmEventSummarizer
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.MonotonicTimestampSessionService
import com.google.adk.kt.testing.compactionEvent
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.simplifyEvents
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.NodeTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.workflow.Edge
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.asNode
import com.google.adk.kt.workflow.parallelNode
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Test

class InMemoryRunnerTest {

  private val dummyAgent = DummyAgent(name = "dummy-agent")

  @Test
  fun runAsync_constructedFromApp_usesAppNameAndRootAgent() = runTest {
    val app =
      App(
        appName = "dummy_app",
        rootAgent =
          DummyAgent(
            name = "dummy_agent",
            onRunAsync = { emit(Event(author = Role.MODEL, content = modelMessage("hello"))) },
          ),
      )
    val runner = InMemoryRunner(app = app)

    val events =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
        .toList()

    assertThat(runner.appName).isEqualTo("dummy_app")
    assertThat(events.map { it.content?.parts?.firstOrNull()?.text }).containsExactly("hello")
    val sessionEvents =
      runner.sessionService.getSession(SessionKey("dummy_app", "user1", "session1"))!!.events
    assertThat(sessionEvents.map { it.author }).containsExactly(Role.USER, Role.MODEL).inOrder()
  }

  @Test
  fun constructedFromApp_appliesPluginsFromApp() {
    val plugin =
      object : Plugin {
        override val name = "app-plugin"
      }
    val app = App(appName = "dummy_app", rootAgent = dummyAgent, plugins = listOf(plugin))

    val runner = InMemoryRunner(app = app)

    assertThat(runner.pluginManager.getPlugin("app-plugin")).isSameInstanceAs(plugin)
  }

  @Test
  fun constructedFromAgent_appliesPlugins() {
    val plugin =
      object : Plugin {
        override val name = "agent-plugin"
      }

    val runner = InMemoryRunner(agent = dummyAgent, plugins = listOf(plugin))

    assertThat(runner.pluginManager.getPlugin("agent-plugin")).isSameInstanceAs(plugin)
  }

  /**
   * Agent names allow dots, spaces and a leading underscore, none of which [App] accepts as an app
   * name. The dev server derives the app name from the request, so it needs plugins on a runner
   * whose app name is taken as given.
   */
  @Test
  fun constructedFromAgent_withPlugins_keepsAppNameAppWouldReject() {
    val plugin =
      object : Plugin {
        override val name = "agent-plugin"
      }

    val runner =
      InMemoryRunner(agent = dummyAgent, appName = "my.dummy agent", plugins = listOf(plugin))

    assertThat(runner.appName).isEqualTo("my.dummy agent")
    assertThat(runner.pluginManager.getPlugin("agent-plugin")).isSameInstanceAs(plugin)
    assertFailsWith<IllegalArgumentException> {
      App(appName = "my.dummy agent", rootAgent = dummyAgent, plugins = listOf(plugin))
    }
  }

  @Test
  fun close_closesPluginsOwnedByRunner() {
    var closed = false
    val plugin =
      object : Plugin {
        override val name = "closeable-plugin"

        override fun close() {
          closed = true
        }
      }
    val app = App(appName = "dummy_app", rootAgent = dummyAgent, plugins = listOf(plugin))
    val runner = InMemoryRunner(app = app)

    runner.close()

    assertThat(closed).isTrue()
  }

  @Test
  fun close_closesToolsAndToolsetsAcrossAgentTree() {
    val rootTool = RecordingTool("root-tool")
    val rootToolset = RecordingToolset()
    val childTool = RecordingTool("child-tool")
    val childToolset = RecordingToolset()
    // The grandchild sits two levels down, so closing must recurse past the first level.
    val grandchildTool = RecordingTool("grandchild-tool")
    val grandchild = llmAgent(name = "grandchild", tools = listOf(grandchildTool))
    val child =
      llmAgent(
        name = "child",
        tools = listOf(childTool),
        toolsets = listOf(childToolset),
        subAgents = listOf(grandchild),
      )
    val root =
      llmAgent(
        name = "root",
        tools = listOf(rootTool),
        toolsets = listOf(rootToolset),
        subAgents = listOf(child),
      )
    val runner = InMemoryRunner(agent = root)

    runner.close()

    assertThat(rootTool.closeCount).isEqualTo(1)
    assertThat(rootToolset.closeCount).isEqualTo(1)
    assertThat(childTool.closeCount).isEqualTo(1)
    assertThat(childToolset.closeCount).isEqualTo(1)
    assertThat(grandchildTool.closeCount).isEqualTo(1)
  }

  @Test
  fun close_withToolSharedBetweenAgents_closesItOnce() {
    val shared = RecordingTool("shared-tool")
    val child = llmAgent(name = "child", tools = listOf(shared))
    val root = llmAgent(name = "root", tools = listOf(shared), subAgents = listOf(child))
    val runner = InMemoryRunner(agent = root)

    runner.close()

    assertThat(shared.closeCount).isEqualTo(1)
  }

  @Test
  fun close_whenToolThrows_stillClosesRemainingResourcesAndRethrows() {
    val failing = ThrowingTool("failing-tool", IllegalStateException("boom"))
    val healthy = RecordingTool("healthy-tool")
    val toolset = RecordingToolset()
    var pluginClosed = false
    val plugin =
      object : Plugin {
        override val name = "plugin"

        override fun close() {
          pluginClosed = true
        }
      }
    val root = llmAgent(name = "root", tools = listOf(failing, healthy), toolsets = listOf(toolset))
    val runner =
      InMemoryRunner(app = App(appName = "app", rootAgent = root, plugins = listOf(plugin)))

    val thrown = assertFailsWith<IllegalStateException> { runner.close() }

    assertThat(thrown.message).isEqualTo("boom")
    // A failure closing one resource must not prevent the others from being released.
    assertThat(healthy.closeCount).isEqualTo(1)
    assertThat(toolset.closeCount).isEqualTo(1)
    assertThat(pluginClosed).isTrue()
  }

  @Test
  fun close_whenSeveralResourcesThrow_rethrowsFirstWithRestSuppressed() {
    val first = IllegalStateException("first")
    val second = IllegalArgumentException("second")
    val root =
      llmAgent(
        name = "root",
        tools = listOf(ThrowingTool("tool-a", first), ThrowingTool("tool-b", second)),
      )
    val runner = InMemoryRunner(agent = root)

    val thrown = assertFailsWith<IllegalStateException> { runner.close() }

    // The first failure is reported as-is (type and message preserved), rather than being
    // replaced by a synthetic wrapper, and later failures ride along as suppressed.
    assertThat(thrown).isSameInstanceAs(first)
    assertThat(thrown.suppressed.toList()).containsExactly(second)
  }

  @Test
  fun close_withNonLlmAgentInTree_closesToolsOfNestedLlmAgents() {
    val nestedTool = RecordingTool("nested-tool")
    val nested = llmAgent(name = "nested", tools = listOf(nestedTool))
    // A non-LlmAgent carries no tools itself, but must still be traversed.
    val root = DummyAgent(name = "plain-root", subAgents = listOf(nested))
    val runner = InMemoryRunner(agent = root)

    runner.close()

    assertThat(nestedTool.closeCount).isEqualTo(1)
  }

  @Test
  fun close_llmAgentInWorkflowRoot_closesItsToolsAndToolsets() {
    // Arrange
    val tool = RecordingTool("tool")
    val toolset = RecordingToolset()
    val subAgentTool = RecordingTool("sub-agent-tool")
    val subAgent = llmAgent(name = "sub", tools = listOf(subAgentTool))
    val agent =
      llmAgent(
        name = "graph-agent",
        tools = listOf(tool),
        toolsets = listOf(toolset),
        subAgents = listOf(subAgent),
      )
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, agent)))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = workflow))

    // Act
    runner.close()

    // Assert
    assertThat(tool.closeCount).isEqualTo(1)
    assertThat(toolset.closeCount).isEqualTo(1)
    assertThat(subAgentTool.closeCount).isEqualTo(1)
  }

  @Test
  fun close_toolNodeInWorkflowRoot_closesItsTool() {
    // Arrange
    val tool = RecordingTool("tool")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, tool.asNode())))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = workflow))

    // Act
    runner.close()

    // Assert
    assertThat(tool.closeCount).isEqualTo(1)
  }

  @Test
  fun close_nestedWorkflow_closesToolsInTheInnerGraph() {
    // Arrange
    val tool = RecordingTool("tool")
    val inner = Workflow(name = "inner", edges = listOf(Edge(Start, tool.asNode())))
    val outer = Workflow(name = "outer", edges = listOf(Edge(Start, inner)))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = outer))

    // Act
    runner.close()

    // Assert
    assertThat(tool.closeCount).isEqualTo(1)
  }

  @Test
  fun close_parallelNodeInWorkflowRoot_closesItsAgentToolsAndToolsets() {
    // Arrange
    val tool = RecordingTool("tool")
    val toolset = RecordingToolset()
    val agent = llmAgent(name = "worker", tools = listOf(tool), toolsets = listOf(toolset))
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, parallelNode(agent))))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = workflow))

    // Act
    runner.close()

    // Assert
    assertThat(tool.closeCount).isEqualTo(1)
    assertThat(toolset.closeCount).isEqualTo(1)
  }

  @Test
  fun close_parallelNodeAroundNestedWorkflow_closesToolsInTheInnerGraph() {
    // Arrange
    val tool = RecordingTool("tool")
    val inner = Workflow(name = "inner", edges = listOf(Edge(Start, tool.asNode())))
    val outer = Workflow(name = "outer", edges = listOf(Edge(Start, parallelNode(inner))))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = outer))

    // Act
    runner.close()

    // Assert
    assertThat(tool.closeCount).isEqualTo(1)
  }

  @Test
  fun close_toolReachedThroughAgentAndToolNode_closesItOnce() {
    // Arrange
    val shared = RecordingTool("shared")
    val agent = llmAgent(name = "graph-agent", tools = listOf(shared))
    val toolNode = shared.asNode(name = "shared-node")
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, agent), Edge(agent, toolNode)))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = workflow))

    // Act
    runner.close()

    // Assert
    assertThat(shared.closeCount).isEqualTo(1)
  }

  @OptIn(ExperimentalNodeToolApi::class)
  @Test
  fun close_nodeToolOverWorkflow_closesToolsInsideIt() {
    // Arrange: the workflow reaches its tools only through the NodeTool, not the agent tree.
    val agentTool = RecordingTool("agent-tool")
    val agentToolset = RecordingToolset()
    val nodeTool = RecordingTool("node-tool")
    val innerAgent =
      llmAgent(name = "inner", tools = listOf(agentTool), toolsets = listOf(agentToolset))
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, innerAgent), Edge(innerAgent, nodeTool.asNode())),
        inputSchema = Schema(type = Type.OBJECT),
      )
    val root = llmAgent(name = "root", tools = listOf(NodeTool(workflow)))
    val runner = InMemoryRunner(agent = root)

    // Act
    runner.close()

    // Assert
    assertThat(agentTool.closeCount).isEqualTo(1)
    assertThat(agentToolset.closeCount).isEqualTo(1)
    assertThat(nodeTool.closeCount).isEqualTo(1)
  }

  @OptIn(ExperimentalNodeToolApi::class)
  @Test
  fun close_nodeToolRunAsWorkflowStep_closesToolsInsideIt() {
    // Arrange: the inner tool is reached only through the ToolNode that runs the NodeTool.
    val innerTool = RecordingTool("inner-tool")
    val inner =
      Workflow(
        name = "inner",
        edges = listOf(Edge(Start, innerTool.asNode())),
        inputSchema = Schema(type = Type.OBJECT),
      )
    val outer = Workflow(name = "outer", edges = listOf(Edge(Start, NodeTool(inner).asNode())))
    val runner = InMemoryRunner(app = App(appName = "app", rootNode = outer))

    // Act
    runner.close()

    // Assert
    assertThat(innerTool.closeCount).isEqualTo(1)
  }

  @Test
  fun constructedFromApp_appliesResumabilityConfigFromApp() {
    val app =
      App(
        appName = "dummy_app",
        rootAgent = dummyAgent,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )

    val runner = InMemoryRunner(app = app)

    assertThat(runner.resumabilityConfig.isResumable).isTrue()
  }

  @Test
  fun runAsync_constructedFromApp_wiresCompactionConfig() = runTest {
    val summarizer = RecordingEventSummarizer()
    val app =
      App(
        appName = "compaction_app",
        rootAgent = DummyAgent(name = "agent"),
        eventsCompactionConfig =
          EventsCompactionConfig(compactionInterval = 1, overlapSize = 0, summarizer = summarizer),
      )
    val runner = InMemoryRunner(app = app)

    runner
      .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
      .toList()

    assertThat(runner.appName).isEqualTo("compaction_app")
    assertThat(summarizer.calls).hasSize(1)
    val events =
      runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))!!.events
    assertThat(events.any { it.actions.compaction != null }).isTrue()
  }

  /**
   * Full end-to-end of sliding-window compaction through [InMemoryRunner.runAsync]: turn 1 triggers
   * post-invocation compaction, and turn 2's prompt to the LLM shows the resulting summary in place
   * of turn 1's raw messages. Uses [MonotonicTimestampSessionService] so event ordering doesn't
   * depend on the wall clock (see that class for why the Android variant needs it).
   */
  @Test
  fun runAsync_compactionEndToEnd_summaryFromTurnOneReplacesHistoryInNextPrompt() = runTest {
    val agentPrompts = mutableListOf<LlmRequest>()
    // The agent's model records every prompt it receives and returns a canned answer.
    val agentModel =
      DummyModel(name = "agent-model") { request ->
        agentPrompts += request
        flowOf(LlmResponse(content = modelMessage("answer")))
      }
    // The compaction summarizer's model returns a recognizable summary sentinel.
    val summarizerModel =
      DummyModel(name = "summarizer-model") {
        flowOf(LlmResponse(content = modelMessage("SUMMARY_OF_EARLIER_TURNS")))
      }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "compaction_app",
            rootAgent = LlmAgent(name = "agent", model = agentModel),
            eventsCompactionConfig =
              EventsCompactionConfig(
                compactionInterval = 1,
                overlapSize = 0,
                summarizer = LlmEventSummarizer(summarizerModel),
              ),
          ),
        sessionService = MonotonicTimestampSessionService(),
      )

    // Turn 1: post-invocation compaction fires and summarizes this turn.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("first question"))
      .toList()
    // Turn 2: its prompt should now show the summary instead of turn 1's raw messages.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("second question"))
      .toList()

    val turn2Prompt =
      agentPrompts.last().contents.flatMap { it.parts }.mapNotNull { it.text }.joinToString("\n")
    assertThat(turn2Prompt).contains("SUMMARY_OF_EARLIER_TURNS")
    assertThat(turn2Prompt).contains("second question")
    assertThat(turn2Prompt).doesNotContain("first question")
  }

  @Test
  fun runAsync_constructedFromApp_wiresTokenThresholdCompactionConfig() = runTest {
    val summarizer = RecordingEventSummarizer()
    // The model reports a prompt token count above the threshold on every call.
    val model =
      DummyModel(name = "model") {
        flowOf(
          LlmResponse(
            content = modelMessage("answer"),
            usageMetadata = UsageMetadata(promptTokenCount = 200),
          )
        )
      }
    val app =
      App(
        appName = "compaction_app",
        rootAgent = LlmAgent(name = "agent", model = model),
        eventsCompactionConfig =
          EventsCompactionConfig(
            tokenThreshold = 100,
            eventRetentionSize = 1,
            summarizer = summarizer,
          ),
      )
    // Monotonic timestamps so the retention boundary never lands on a same-millisecond tie, which
    // would empty the window and skip compaction (see MonotonicTimestampSessionService).
    val runner = InMemoryRunner(app = app, sessionService = MonotonicTimestampSessionService())

    // Turn 1 records a prompt token count; turn 2's pre-call token-threshold compaction then fires.
    runner
      .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
      .toList()
    runner
      .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi again"))
      .toList()

    assertThat(runner.appName).isEqualTo("compaction_app")
    assertThat(summarizer.calls).isNotEmpty()
    val events =
      runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))!!.events
    assertThat(events.any { it.actions.compaction != null }).isTrue()
  }

  /**
   * Full end-to-end of token-threshold compaction through [InMemoryRunner.runAsync]: turn 1's model
   * reports a prompt token count over the threshold, so before turn 2's model call the compaction
   * request processor summarizes the earlier turn; turn 2's prompt then shows the summary in place
   * of turn 1's raw messages. Uses [MonotonicTimestampSessionService] so event ordering doesn't
   * depend on the wall clock.
   */
  @Test
  fun runAsync_tokenThresholdCompactionEndToEnd_summaryReplacesHistoryInNextPrompt() = runTest {
    val agentPrompts = mutableListOf<LlmRequest>()
    // The agent's model records every prompt and reports a prompt token count over the threshold.
    val agentModel =
      DummyModel(name = "agent-model") { request ->
        agentPrompts += request
        flowOf(
          LlmResponse(
            content = modelMessage("answer"),
            usageMetadata = UsageMetadata(promptTokenCount = 200),
          )
        )
      }
    // The compaction summarizer's model returns a recognizable summary sentinel.
    val summarizerModel =
      DummyModel(name = "summarizer-model") {
        flowOf(LlmResponse(content = modelMessage("SUMMARY_OF_EARLIER_TURNS")))
      }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "compaction_app",
            rootAgent = LlmAgent(name = "agent", model = agentModel),
            eventsCompactionConfig =
              EventsCompactionConfig(
                tokenThreshold = 100,
                eventRetentionSize = 1,
                summarizer = LlmEventSummarizer(summarizerModel),
              ),
          ),
        sessionService = MonotonicTimestampSessionService(),
      )

    // Turn 1: no prior reported count on entry, so no compaction; the model then reports one.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("first question"))
      .toList()
    // Turn 2: before its model call, token-threshold compaction summarizes turn 1.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("second question"))
      .toList()

    val turn2Prompt =
      agentPrompts.last().contents.flatMap { it.parts }.mapNotNull { it.text }.joinToString("\n")
    assertThat(turn2Prompt).contains("SUMMARY_OF_EARLIER_TURNS")
    assertThat(turn2Prompt).contains("second question")
    assertThat(turn2Prompt).doesNotContain("first question")
  }

  @Test
  fun runAsync_withoutFunctionResponse_usesProvidedInvocationId() = runTest {
    val runner = InMemoryRunner(agent = dummyAgent)

    val events =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          invocationId = "custom-inv-999",
          newMessage = userMessage("Hello"),
        )
        .toList()

    assertThat(events.size).isEqualTo(0)
    assertThat(
        runner.sessionService
          .getSession(SessionKey(runner.appName, "user1", "session1"))!!
          .events
          .last()
          .invocationId
      )
      .isEqualTo("custom-inv-999")
  }

  @Test
  fun runAsync_withFunctionResponse_copiesBranchFromFunctionCall() = runTest {
    val runner = InMemoryRunner(agent = dummyAgent)
    val session =
      runner.sessionService.createSession(SessionKey(runner.appName, "user1", "session1"), State())

    val unused =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "test-inv",
          author = dummyAgent.name,
          branch = "my_special_branch",
          content = modelFunctionCall(name = "test_func", id = "call_abc"),
        ),
      )

    runner
      .runAsync(
        userId = "user1",
        sessionId = "session1",
        invocationId = "test-inv",
        newMessage =
          userFunctionResponse(
            name = "test_func",
            id = "call_abc",
            response = mapOf("result" to "ok"),
          ),
      )
      .toList()

    assertThat(
        runner.sessionService
          .getSession(SessionKey(runner.appName, "user1", "session1"))!!
          .events
          .last { it.author == "user" }
          .branch
      )
      .isEqualTo("my_special_branch")
  }

  @Test
  fun runAsync_withResponsesToCallsOnTwoBranches_takesTheirCommonBranch() = runBlocking {
    // Arrange: calls on two sibling branches, answered after an unmatched or null id.
    val calls =
      listOf(Triple("parent.a@1", "call_a", "task_scope_1"), Triple("parent.b@2", "call_b", null))
    for (ids in listOf(listOf("unknown", "call_b", "call_a"), listOf(null, "call_b", "call_a"))) {
      // Act
      val reply = storedReply(calls, ids)

      // Assert: the message sits where both branches read it, in the scope of the call with one.
      assertWithMessage("$ids").that(reply.branch).isEqualTo("parent")
      assertWithMessage("$ids").that(reply.isolationScope).isEqualTo("task_scope_1")
    }
  }

  @Test
  fun runAsync_withResponseToAReusedCallId_takesTheLatestCallsBranch() = runBlocking {
    // Arrange: the same id is asked again on another branch, without a scope.
    val calls =
      listOf(Triple("parent.a@1", "ask", "task_scope_1"), Triple("parent.b@2", "ask", null))

    // Act
    val reply = storedReply(calls, listOf("ask"))

    // Assert
    assertThat(reply.branch).isEqualTo("parent.b@2")
    assertThat(reply.isolationScope).isNull()
  }

  /** Stores [calls] as `(branch, id, scope)` call events, answers [ids], and returns the reply. */
  private suspend fun storedReply(
    calls: List<Triple<String, String, String?>>,
    ids: List<String?>,
  ): Event {
    val runner = InMemoryRunner(agent = dummyAgent)
    val key = SessionKey(runner.appName, "user1", "session1")
    val session = runner.sessionService.createSession(key, State())
    for ((branch, id, scope) in calls) {
      val call = modelFunctionCall(name = "test_func", id = id)
      val event =
        Event(
          invocationId = "test-inv",
          author = dummyAgent.name,
          branch = branch,
          isolationScope = scope,
          content = call,
        )
      val unused = runner.sessionService.appendEvent(session, event)
    }
    val answers = ids.map { Part(functionResponse = FunctionResponse(name = "test_func", id = it)) }
    val message = Content(Role.USER, answers)
    runner.runAsync("user1", "session1", invocationId = "test-inv", newMessage = message).toList()
    return assertNotNull(runner.sessionService.getSession(key)).events.last { it.author == "user" }
  }

  @Test
  fun runAsync_messageWithoutARole_reachesTheModelAsAUserTurn() = runBlocking {
    // Arrange: an app that is not resumable.
    val requests = mutableListOf<LlmRequest>()
    val runner = InMemoryRunner(agent = recordingAgent(requests))

    // Act
    val unused =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = Content(parts = listOf(Part(text = "hello"))),
        )
        .toList()

    // Assert: the message is stored and sent as the user's turn.
    val session = runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))
    assertThat(session!!.events.first().content?.role).isEqualTo(Role.USER)
    assertThat(
        requests.single().contents.any { c ->
          c.role == Role.USER && c.parts.any { it.text == "hello" }
        }
      )
      .isTrue()
  }

  @Test
  fun runAsync_messageWithAModelRole_reachesTheModelAsAUserTurn() = runBlocking {
    // Arrange
    val requests = mutableListOf<LlmRequest>()
    val runner = InMemoryRunner(agent = recordingAgent(requests))

    // Act
    val unused =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = modelMessage("hello"))
        .toList()

    // Assert: the message is stored and sent as the user's turn, not as the model's.
    val session = runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))
    assertThat(session!!.events.first().content?.role).isEqualTo(Role.USER)
    assertThat(
        requests.single().contents.any { c ->
          c.role == Role.USER && c.parts.any { it.text == "hello" }
        }
      )
      .isTrue()
  }

  @Test
  fun runAsync_toolReturnsMedia_sendsItToTheModelAsFunctionResponseParts(): Unit = runBlocking {
    val chart = Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, 3)))
    val replies =
      listOf(
        modelFunctionCallResponse("render", id = "c1"),
        LlmResponse(content = modelMessage("ok")),
      )
    val requests = mutableListOf<LlmRequest>()
    val model =
      DummyModel(name = "model") { request ->
        requests += request
        flowOf(replies[requests.size - 1])
      }
    val tool = DummyTool(name = "render", declares = true) { _, _ -> chart }
    val runner =
      InMemoryRunner(agent = LlmAgent(name = "agent", model = model, tools = listOf(tool)))

    val unused =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("draw")).toList()

    val sent = requests.last().contents.last().parts.single().functionResponse
    assertThat(sent?.parts)
      .containsExactly(
        FunctionResponsePart(
          inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))
        )
      )
    assertThat(sent?.response).isEmpty()
  }

  @Test
  fun runAsync_withRunConfigCustomMetadata_appliesToAllEvents() = runTest {
    val runner =
      InMemoryRunner(
        agent =
          DummyAgent(
            name = "test-agent",
            onRunAsync = { emit(Event(author = Role.MODEL, content = modelMessage("hello"))) },
          )
      )

    val events =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(customMetadata = mapOf("testKey" to "testValue")),
        )
        .toList()

    assertThat(events.size).isEqualTo(1)
    assertThat(events[0].customMetadata?.get("testKey")).isEqualTo("testValue")

    val allSessionEvents =
      runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))!!.events
    assertThat(allSessionEvents.size).isEqualTo(2)
    assertThat(allSessionEvents[0].author).isEqualTo(Role.USER)
    assertThat(allSessionEvents[0].customMetadata?.get("testKey")).isEqualTo("testValue")
    assertThat(allSessionEvents[1].author).isEqualTo(Role.MODEL)
    assertThat(allSessionEvents[1].customMetadata?.get("testKey")).isEqualTo("testValue")
  }

  @Test
  fun runAsync_withRunConfigCustomMetadata_existingMetadataTakesPrecedence() = runTest {
    val runner =
      InMemoryRunner(
        agent =
          DummyAgent(
            name = "test-agent",
            onRunAsync = {
              emit(
                Event(
                  author = Role.MODEL,
                  content = modelMessage("hello"),
                  customMetadata = mapOf("sharedKey" to "agentValue"),
                )
              )
            },
          )
      )

    val events =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(customMetadata = mapOf("sharedKey" to "configValue")),
        )
        .toList()

    assertThat(events.size).isEqualTo(1)
    assertThat(events[0].customMetadata).isEqualTo(mapOf("sharedKey" to "agentValue"))

    val allSessionEvents =
      runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))!!.events
    assertThat(allSessionEvents.size).isEqualTo(2)
    assertThat(allSessionEvents[0].customMetadata).isEqualTo(mapOf("sharedKey" to "configValue"))
    assertThat(allSessionEvents[1].customMetadata).isEqualTo(mapOf("sharedKey" to "agentValue"))
  }

  @Test
  fun runAsync_withLlmAgentAndProviderInstruction_interpolatesState() = runTest {
    var capturedSystemInstruction: String? = null
    val runner =
      InMemoryRunner(
        agent =
          LlmAgent(
            name = "test-agent",
            model =
              DummyModel(name = "test-model") { request ->
                capturedSystemInstruction =
                  request.config.systemInstruction?.parts?.firstOrNull()?.text
                flowOf(LlmResponse(content = modelMessage("OK")))
              },
            instruction = Instruction("Hello {user_name}!"),
          )
      )
    val unused =
      runner.sessionService.createSession(
        SessionKey(runner.appName, "user1", "session1"),
        State().apply { this["user_name"] = "Alice" },
      )

    runner
      .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
      .toList()

    assertThat(capturedSystemInstruction).isEqualTo("Hello Alice!")
  }

  @Test
  fun applyStateDelta_mergesStateDeltaIntoEventActions() = runTest {
    val runner = InMemoryRunner(agent = dummyAgent)
    val event = Event(author = Role.USER, content = userMessage("hello"))
    val stateDelta = mapOf("key1" to "value1", "key2" to 42)

    runner.applyStateDelta(event, stateDelta)

    assertThat(event.actions.stateDelta).isEqualTo(stateDelta)
  }

  @Test
  fun runAsync_withResumability_restoresAgentState() = runTest {
    val testAgent = DummyAgent { context ->
      val state = context.agentStates["test-agent"]
      emit(
        Event(
          author = "test-agent",
          content = Content(parts = listOf(Part(text = "State is $state"))),
        )
      )
    }

    val runner =
      InMemoryRunner(
        App(
          appName = "InMemoryRunner",
          rootAgent = testAgent,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    val session =
      runner.sessionService.createSession(SessionKey(runner.appName, "user1", "session1"), State())

    // Append initial user message
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "test-inv",
          author = "user",
          content = Content(parts = listOf(Part(text = "hi"))),
        ),
      )

    // Append event with agent state
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "test-inv",
          author = "test-agent",
          actions = EventActions(agentState = TypedData.StringValue("saved_state")),
          content = Content(parts = listOf(Part(text = "previous response"))),
        ),
      )

    val events =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          invocationId = "test-inv",
          newMessage = null,
        )
        .toList()

    assertThat(simplifyEvents(events))
      .containsExactly("test-agent" to "State is StringValue(value=saved_state)")
  }

  @Test
  fun runAsync_withResumability_andNewMessage_handlesNewUserContent() = runTest {
    val testAgent = DummyAgent(name = "test-agent")
    val runner =
      InMemoryRunner(
        App(
          appName = "InMemoryRunner",
          rootAgent = testAgent,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    val session =
      runner.sessionService.createSession(SessionKey(runner.appName, "user1", "session1"), State())

    // Append initial user message to make it look like a resumed session
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "test-inv",
          author = "user",
          content = Content(parts = listOf(Part(text = "hi"))),
        ),
      )

    runner
      .runAsync(
        userId = "user1",
        sessionId = "session1",
        invocationId = "test-inv",
        newMessage = userMessage("New message"),
      )
      .toList()

    val allSessionEvents =
      runner.sessionService.getSession(SessionKey(runner.appName, "user1", "session1"))!!.events

    assertThat(allSessionEvents.size).isEqualTo(2)
    assertThat(allSessionEvents.last().content?.parts?.get(0)?.text).isEqualTo("New message")
  }

  // A content-free STOP turn concludes in one model call and persists one final event.
  @Test
  fun runAsync_contentFreeStopTurn_concludesInOneCallAndPersistsOneEvent() = runBlocking {
    var modelCalls = 0
    val model =
      DummyModel("content-free-model") {
        modelCalls++
        flowOf(LlmResponse(content = null, finishReason = FinishReason.STOP))
      }
    val runner = InMemoryRunner(agent = LlmAgent(name = "content-free-agent", model = model))

    val unused =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(streamingMode = StreamingMode.SSE, maxLlmCalls = 5),
        )
        .toList()

    assertThat(modelCalls).isEqualTo(1)

    val agentEvents =
      runner.sessionService
        .getSession(SessionKey(runner.appName, "user1", "session1"))!!
        .events
        .filter { it.author == "content-free-agent" }
    assertThat(agentEvents).hasSize(1)
    val finalEvent = agentEvents.single()
    assertThat(finalEvent.partial).isFalse()
    assertThat(finalEvent.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(finalEvent.content).isNull()
  }

  @Test
  fun runAsync_autoCreateSessionOff_missingSession_throwsWithoutRunningOrCreatingIt(): Unit =
    runBlocking {
      val requests = mutableListOf<LlmRequest>()
      val runner = InMemoryRunner(agent = recordingAgent(requests), autoCreateSession = false)

      assertFailsWith<SessionNotFoundException> {
        runner
          .runAsync(userId = "u", sessionId = "missing", newMessage = userMessage("hi"))
          .toList()
      }

      assertThat(requests).isEmpty()
      assertThat(runner.sessionService.getSession(SessionKey(runner.appName, "u", "missing")))
        .isNull()
    }

  @Test
  fun runAsync_autoCreateSessionOff_existingSession_runs(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val runner = InMemoryRunner(agent = recordingAgent(requests), autoCreateSession = false)
    val unused = runner.sessionService.createSession(SessionKey(runner.appName, "u", "s"))

    val events =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

    assertThat(requests).hasSize(1)
    assertThat(events.map { it.content?.parts?.single()?.text }).containsExactly("hi")
  }

  @Test
  fun runAsync_byDefault_createsMissingSession(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val runner = InMemoryRunner(agent = recordingAgent(requests))

    val unused =
      runner.runAsync(userId = "u", sessionId = "new", newMessage = userMessage("hi")).toList()

    assertThat(requests).hasSize(1)
    assertThat(runner.sessionService.getSession(SessionKey(runner.appName, "u", "new"))).isNotNull()
  }

  @Test
  fun runAsync_constructedFromAppWithAutoCreateSessionOff_missingSession_throws(): Unit =
    runBlocking {
      val requests = mutableListOf<LlmRequest>()
      val app = App(appName = "app", rootAgent = recordingAgent(requests))
      val runner = InMemoryRunner(app = app, autoCreateSession = false)

      assertFailsWith<SessionNotFoundException> {
        runner
          .runAsync(userId = "u", sessionId = "missing", newMessage = userMessage("hi"))
          .toList()
      }

      assertThat(requests).isEmpty()
    }

  @Test
  fun runAsync_nodeRootedWithAutoCreateSessionOff_missingSession_throws(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val app = App(appName = "app", rootNode = recordingAgent(requests))
    val runner = InMemoryRunner(app = app, autoCreateSession = false)

    assertFailsWith<SessionNotFoundException> {
      runner.runAsync(userId = "u", sessionId = "missing", newMessage = userMessage("hi")).toList()
    }

    assertThat(requests).isEmpty()
    assertThat(runner.sessionService.getSession(SessionKey(runner.appName, "u", "missing")))
      .isNull()
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_agentWithAutoCreateSessionOff_missingSession_throws(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val runner =
      InMemoryRunner.builder().agent(recordingAgent(requests)).autoCreateSession(false).build()

    assertFailsWith<SessionNotFoundException> {
      runner.runAsync(userId = "u", sessionId = "missing", newMessage = userMessage("hi")).toList()
    }

    assertThat(requests).isEmpty()
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_appWithAutoCreateSessionOff_missingSession_throws(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val runner =
      InMemoryRunner.builder()
        .app(App(appName = "app", rootAgent = recordingAgent(requests)))
        .autoCreateSession(false)
        .build()

    assertFailsWith<SessionNotFoundException> {
      runner.runAsync(userId = "u", sessionId = "missing", newMessage = userMessage("hi")).toList()
    }

    assertThat(requests).isEmpty()
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_byDefault_createsMissingSession(): Unit = runBlocking {
    val runner = InMemoryRunner.builder().agent(recordingAgent(mutableListOf())).build()

    val unused =
      runner.runAsync(userId = "u", sessionId = "new", newMessage = userMessage("hi")).toList()

    assertThat(runner.sessionService.getSession(SessionKey(runner.appName, "u", "new"))).isNotNull()
  }

  @Test
  fun runAsync_sessionLoadConfig_modelSeesOnlyTheSelectedEvents(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val sessionService = ConfigRecordingSessionService()
    val runner = InMemoryRunner(agent = recordingAgent(requests), sessionService = sessionService)
    val session = sessionService.createSession(SessionKey(runner.appName, "u", "s"))
    for (text in listOf("one", "two", "three")) {
      val unused =
        sessionService.appendEvent(session, Event(author = Role.USER, content = userMessage(text)))
    }
    val sessionLoadConfig = GetSessionConfig(numRecentEvents = 1)

    val unused =
      runner
        .runAsync(
          userId = "u",
          sessionId = "s",
          newMessage = userMessage("four"),
          runConfig = RunConfig(sessionLoadConfig = sessionLoadConfig),
        )
        .toList()

    assertThat(sessionService.configs).containsExactly(sessionLoadConfig)
    assertThat(requests.single().contents.flatMap { it.parts }.map { it.text })
      .containsExactly("three", "four")
      .inOrder()
    // The config narrows only what the run reads; the session still stores every event.
    val stored = sessionService.delegate.getSession(session.key)!!.events
    assertThat(stored.map { it.content?.parts?.single()?.text })
      .containsExactly("one", "two", "three", "four", "hi")
      .inOrder()
  }

  @Test
  fun runAsync_noSessionLoadConfig_passesNoConfig(): Unit = runBlocking {
    val sessionService = ConfigRecordingSessionService()
    val runner =
      InMemoryRunner(agent = recordingAgent(mutableListOf()), sessionService = sessionService)

    val unused =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

    assertThat(sessionService.configs).isEqualTo(listOf<GetSessionConfig?>(null))
  }

  @Test
  fun runAsync_resumeWithSessionLoadConfig_modelSeesOnlyThePausedInvocation(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val responses =
      listOf(
        LlmResponse(content = modelMessage("first answer")),
        LlmResponse(content = modelFunctionCall(name = "pending_tool", id = "call-1")),
        LlmResponse(content = modelMessage("done")),
      )
    val model =
      DummyModel(name = "model") { request ->
        requests += request
        flowOf(responses[requests.size - 1])
      }
    val pendingTool =
      DummyTool(name = "pending_tool", isLongRunning = true, onRun = { _, _ -> Unit })
    val runner =
      InMemoryRunner(
        App(
          appName = "InMemoryRunner",
          rootAgent = LlmAgent(name = "agent", model = model, tools = listOf(pendingTool)),
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    val unused = runner.runAsync("u", "s", newMessage = userMessage("earlier question")).toList()
    val paused = runner.runAsync("u", "s", newMessage = userMessage("use the tool")).toList()
    val events = runner.sessionService.getSession(SessionKey(runner.appName, "u", "s"))!!.events
    // The window starts at the paused invocation's first event, so it holds all of it.
    val window =
      events.size - events.indexOfFirst { it.invocationId == paused.first().invocationId }
    val callId = paused.flatMap { it.functionCalls() }.single().id!!

    val resumed =
      runner
        .runAsync(
          userId = "u",
          sessionId = "s",
          newMessage =
            userFunctionResponse(name = "pending_tool", id = callId, response = mapOf("r" to "ok")),
          runConfig = RunConfig(sessionLoadConfig = GetSessionConfig(numRecentEvents = window)),
        )
        .toList()

    assertThat(resumed.mapNotNull { it.content?.parts?.firstOrNull()?.text }).contains("done")
    assertThat(requests.last().contents.flatMap { it.parts }.mapNotNull { it.text })
      .containsExactly("use the tool")
  }

  @Test
  fun runAsync_sessionLoadConfigStrandsAnAnswerWhoseIdALaterCallReuses_dropsTheStaleAnswer(): Unit =
    runBlocking {
      val requests = mutableListOf<LlmRequest>()
      val runner = InMemoryRunner(agent = recordingAgent(requests))
      val session = runner.sessionService.createSession(SessionKey(runner.appName, "u", "s"))
      val history =
        listOf(
          Event(
            author = "agent",
            content = modelFunctionCall(name = "site_posture", id = "call_807"),
          ),
          Event(
            author = "agent",
            content =
              userFunctionResponse(
                name = "site_posture",
                id = "call_807",
                response = mapOf("status" to "old-site"),
              ),
          ),
          Event(author = "agent", content = modelMessage("Turn 1 done")),
          Event(author = Role.USER, content = userMessage("Turn 2")),
          Event(
            author = "agent",
            content = modelFunctionCall(name = "fleet_summary", id = "call_807"),
          ),
        )
      for (event in history) {
        val unused = runner.sessionService.appendEvent(session, event)
      }

      val unused =
        runner
          .runAsync(
            userId = "u",
            sessionId = "s",
            newMessage = userMessage("Cancel that"),
            // Leaves out the site_posture call but keeps its answer.
            runConfig = RunConfig(sessionLoadConfig = GetSessionConfig(numRecentEvents = 4)),
          )
          .toList()

      val parts = requests.single().contents.flatMap { it.parts }
      assertThat(parts.map { it.text ?: it.functionCall?.name ?: it.functionResponse?.name })
        .containsExactly("Turn 1 done", "Turn 2", "Cancel that")
        .inOrder()
    }
}

/** Forwards to [delegate] and records the config each [getSession] call passes. */
private class ConfigRecordingSessionService(
  val delegate: SessionService = InMemorySessionService()
) : SessionService by delegate {
  val configs = mutableListOf<GetSessionConfig?>()

  override suspend fun getSession(key: SessionKey, config: GetSessionConfig?): Session? {
    configs += config
    return delegate.getSession(key, config)
  }
}

/** Builds an [LlmAgent] with a stub model, so tests can focus on the tool/toolset wiring. */
private fun llmAgent(
  name: String,
  tools: List<BaseTool> = emptyList(),
  toolsets: List<Toolset> = emptyList(),
  subAgents: List<BaseAgent> = emptyList(),
) =
  LlmAgent(
    name = name,
    model = DummyModel(name = "$name-model") { flowOf(LlmResponse()) },
    tools = tools,
    toolsets = toolsets,
    subAgents = subAgents,
  )

/** An [LlmAgent] whose model records each request in [requests] and answers "hi". */
private fun recordingAgent(requests: MutableList<LlmRequest>) =
  LlmAgent(
    name = "agent",
    model =
      DummyModel(name = "model") { request ->
        requests += request
        flowOf(LlmResponse(content = modelMessage("hi")))
      },
  )

/** A [BaseTool] that counts how many times it was closed. */
private class RecordingTool(name: String) : BaseTool(name = name, description = "") {
  var closeCount: Int = 0
    private set

  override fun declaration(): FunctionDeclaration? = null

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
    emptyMap<String, Any>()

  override fun close() {
    closeCount++
  }
}

/** A [BaseTool] whose [close] always throws [failure]. */
private class ThrowingTool(name: String, private val failure: RuntimeException) :
  BaseTool(name = name, description = "") {
  override fun declaration(): FunctionDeclaration? = null

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
    emptyMap<String, Any>()

  override fun close(): Unit = throw failure
}

/** A [Toolset] that counts how many times it was closed. */
private class RecordingToolset : Toolset {
  var closeCount: Int = 0
    private set

  override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> = emptyList()

  override fun close() {
    closeCount++
  }
}

/**
 * An [EventSummarizer] that records every event list passed to [summarizeEvents] in [calls] and
 * returns a fixed compaction [Event].
 */
private class RecordingEventSummarizer(
  private val returning: Event = compactionEvent(startTs = 0L, endTs = 0L)
) : EventSummarizer {
  val calls: MutableList<List<Event>> = mutableListOf()

  override suspend fun summarizeEvents(events: List<Event>): Event {
    calls.add(events.toList())
    return returning
  }
}
