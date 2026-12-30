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

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.plugins.PluginManager
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.ListEventsResponse
import com.google.adk.kt.sessions.ListSessionsResponse
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.telemetry.Telemetry
import com.google.adk.kt.telemetry.TelemetryAttributes
import com.google.adk.kt.telemetry.TelemetryConfig
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.DummyTracer
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.NodeInfo
import com.google.common.truth.Truth.assertThat
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InvocationContextTest {

  @Test
  fun invocationContext_creation_setsDefaultValues() {
    val context =
      InvocationContext(
        session = testSession(),
        runConfig = null,
        agent = DummyAgent("test-agent"),
        userContent = Content(role = Role.USER),
        invocationId = "invocation-id",
      )

    assertEquals("test_session_id", context.session.key.id)
    assertEquals("test-agent", context.agent.name)
    assertEquals("invocation-id", context.invocationId)
    assertNotNull(context.pluginManager)
  }

  @Test
  fun invocationContext_creation_allowsPassingPluginManager() {
    val pluginManager = PluginManager()
    val context =
      InvocationContext(
        session = testSession(),
        runConfig = null,
        agent = DummyAgent("test-agent"),
        userContent = Content(role = Role.USER),
        invocationId = "invocation-id",
        pluginManager = pluginManager,
      )

    assertEquals(pluginManager, context.pluginManager)
  }

  @Test
  fun incrementLlmCallsCount_whenLimitNotExceeded_doesNotThrow() {
    val context = testInvocationContext(runConfig = RunConfig(maxLlmCalls = 2))

    // Exactly maxLlmCalls calls are allowed without throwing.
    context.incrementLlmCallsCount()
    context.incrementLlmCallsCount()
  }

  @Test
  fun incrementLlmCallsCount_whenLimitExceeded_throws() {
    val context = testInvocationContext(runConfig = RunConfig(maxLlmCalls = 1))

    context.incrementLlmCallsCount()

    assertThrows(LlmCallsLimitExceededException::class.java) { context.incrementLlmCallsCount() }
  }

  @Test
  fun incrementLlmCallsCount_whenLimitIsNonPositive_doesNotEnforce() {
    val context = testInvocationContext(runConfig = RunConfig(maxLlmCalls = 0))

    // A non-positive limit disables enforcement: many calls never throw.
    repeat(1000) { context.incrementLlmCallsCount() }
  }

  @Test
  fun incrementLlmCallsCount_whenNoRunConfig_doesNotEnforce() {
    val context = testInvocationContext(runConfig = null)

    repeat(1000) { context.incrementLlmCallsCount() }
  }

  @Test
  fun incrementLlmCallsCount_counterIsSharedAcrossDerivedContexts() {
    // The cap applies to the whole invocation: contexts derived via copy (sub-agents, transfers)
    // share the same counter. One call via the parent and one via the child reach the limit of 2,
    // so a third call throws.
    val context = testInvocationContext(runConfig = RunConfig(maxLlmCalls = 2))
    val childContext = context.forAgent(DummyAgent("child-agent"))

    context.incrementLlmCallsCount()
    childContext.incrementLlmCallsCount()

    assertThrows(LlmCallsLimitExceededException::class.java) { context.incrementLlmCallsCount() }
  }

  @Test
  fun liveRun_isSharedAcrossDerivedContexts() {
    // Every context a live run derives shares the run's request queue and audio caches.
    val context = testInvocationContext()
    val child = DummyAgent("child-agent")
    LiveRequestQueue().use { queue ->
      val liveRun = context.openLiveRun(queue)

      assertSame("copy", liveRun, context.copy(branch = "other").liveRun)
      assertSame("forAgent", liveRun, context.forAgent(child).liveRun)
      assertSame("forLiveChild", liveRun, context.forLiveChild(child).liveRun)
      assertSame("branch", liveRun, context.branch(child).liveRun)
    }
  }

  @Test
  fun openLiveRun_whenTheContextAlreadyHasOne_throws() {
    val context = testInvocationContext()
    LiveRequestQueue().use { queue ->
      val liveRun = context.openLiveRun(queue)

      // A derived context shares the run, so it cannot open another one either.
      val failure =
        assertThrows(IllegalStateException::class.java) {
          context.forAgent(DummyAgent("child-agent")).openLiveRun(queue)
        }

      assertThat(failure).hasMessageThat().isEqualTo("a live run is already open")
      assertThat(context.liveRun).isSameInstanceAs(liveRun)
    }
  }

  @Test
  fun liveRequestQueue_onAPlainContext_isNull() {
    assertThat(testInvocationContext().liveRequestQueue).isNull()
  }

  @Test
  fun branch_withChildAgent_returnsNewContextWithUpdatedBranchAndAgent() {
    val context =
      testInvocationContext(
        agent = DummyAgent("parent-agent"),
        userContent = Content(role = Role.USER),
        invocationId = "invocation-id",
      )

    val childAgent = DummyAgent("child-agent")
    val branchedContext = context.branch(childAgent)

    assertEquals(childAgent, branchedContext.agent)
    assertEquals("child-agent", branchedContext.branch)
    assertEquals("invocation-id", branchedContext.invocationId)

    val subChildAgent = DummyAgent("sub-child")
    val subBranchedContext = branchedContext.branch(subChildAgent)

    assertEquals(subChildAgent, subBranchedContext.agent)
    assertEquals("child-agent.sub-child", subBranchedContext.branch)
  }

  @Test
  fun findMatchingFunctionCall_withMatchingFunctionCall_returnsMatchingEvent() = runTest {
    val session = testSession()
    val context = testInvocationContext(session = session, invocationId = "inv-1")

    val functionCallEvent =
      Event(
        invocationId = "inv-1",
        author = "test-agent",
        branch = "branch1",
        content = modelFunctionCall(name = "test_func", id = "123"),
      )
    session.events.add(functionCallEvent)
    session.events.add(
      Event(invocationId = "inv-1", author = "user", content = userMessage("processing..."))
    )

    val match =
      context.findMatchingFunctionCall(
        Event(
          invocationId = "inv-1",
          author = "user",
          content = userFunctionResponse(name = "test_func", id = "123"),
        )
      )

    assertNotNull(match)
    assertEquals(functionCallEvent.id, match!!.id)
  }

  @Test
  fun findMatchingFunctionCall_withoutMatchingFunctionCall_returnsNull() = runTest {
    val session = testSession()
    val context = testInvocationContext(session = session, invocationId = "inv-1")

    session.events.add(
      Event(
        invocationId = "inv-1",
        author = "test-agent",
        branch = "branch1",
        content = modelFunctionCall(name = "test_func", id = "456"),
      )
    )

    val match =
      context.findMatchingFunctionCall(
        Event(
          invocationId = "inv-1",
          author = "user",
          content = userFunctionResponse(name = "test_func", id = "123"),
        )
      )

    assertNull(match)
  }

  @Test
  fun findMatchingFunctionCall_withoutFunctionResponses_returnsNull() = runTest {
    val context = testInvocationContext(invocationId = "inv-1")

    val match =
      context.findMatchingFunctionCall(
        Event(invocationId = "inv-1", author = "user", content = userMessage("Hello"))
      )

    assertNull(match)
  }

  @Test
  fun getEvents_readsInMemorySession_withoutQueryingSessionService() = runBlocking {
    // listEvents throws: getEvents must read session.events, never re-fetch.
    val service =
      object : SessionService {
        override suspend fun createSession(key: SessionKey, state: Map<String, Any>?): Session =
          error("not used")

        override suspend fun getSession(key: SessionKey, config: GetSessionConfig?): Session? =
          error("not used")

        override suspend fun listSessions(appName: String, userId: String): ListSessionsResponse =
          error("not used")

        override suspend fun deleteSession(key: SessionKey): Unit = error("not used")

        override suspend fun listEvents(key: SessionKey): ListEventsResponse =
          error("getEvents must not re-fetch from the session service")
      }
    val session = testSession()
    val previous = Event(invocationId = "inv-0", author = "agent-A", content = modelMessage("old"))
    val current = Event(invocationId = "inv-1", author = "agent-A", content = modelMessage("hi"))
    session.events.add(previous)
    session.events.add(current)
    val context =
      testInvocationContext(session = session, sessionService = service, invocationId = "inv-1")

    assertEquals(listOf(previous.id, current.id), context.getEvents().map { it.id })
    assertEquals(listOf(current.id), context.getEvents(currentInvocation = true).map { it.id })
  }

  @Test
  fun executeSingleFunctionCall_beforeToolShortCircuits_returnsShortCircuitResponseAndSkipsTool() =
    runTest {
      var toolExecuted = false
      val tool =
        DummyTool(name = "test_tool") { _, _ ->
          toolExecuted = true
          mapOf("result" to "actual_result")
        }

      val shortCircuitResponse = mapOf("short" to "circuit")

      class ShortCircuitPlugin : Plugin {
        override val name: String = "ShortCircuitPlugin"

        override suspend fun beforeTool(
          context: ToolContext,
          tool: BaseTool,
          args: Map<String, Any?>,
        ): CallbackChoice<Map<String, Any?>, Map<String, Any?>> {
          return CallbackChoice.Break(shortCircuitResponse)
        }
      }

      val pluginManager = PluginManager(listOf(ShortCircuitPlugin()))

      val context =
        InvocationContext(
          session = testSession(),
          runConfig = null,
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          invocationId = "inv",
          pluginManager = pluginManager,
        )

      val result =
        context.executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
          mapOf("test_tool" to tool),
        )

      assertFalse(toolExecuted)
      assertNotNull(result)
      val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
      assertNotNull(functionResponse)
      assertEquals(shortCircuitResponse, functionResponse!!.response)
    }

  @Test
  fun executeSingleFunctionCall_toolWithResponseScheduling_stampsItOnTheAnswer() {
    runBlocking {
      val scheduled =
        object : BaseTool("scheduled", "A tool.") {
          override val responseScheduling = FunctionResponseScheduling.SILENT

          override fun declaration() = null

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = "done"
        }
      val tools = mapOf("scheduled" to scheduled, "plain" to DummyTool("plain"))
      val context = testInvocationContext()

      val scheduledAnswer =
        checkNotNull(context.executeSingleFunctionCall(FunctionCall("scheduled", id = "c1"), tools))
      val plainAnswer =
        checkNotNull(context.executeSingleFunctionCall(FunctionCall("plain", id = "c2"), tools))

      assertThat(scheduledAnswer.functionResponses().single().scheduling)
        .isEqualTo(FunctionResponseScheduling.SILENT)
      assertThat(plainAnswer.functionResponses().single().scheduling).isNull()
    }
  }

  private suspend fun executeAndExtractFunctionResponse(
    tool: BaseTool,
    callId: String,
    agent: LlmAgent? = null,
  ): FunctionResponse =
    checkNotNull(
        (agent?.let { testInvocationContext(agent = it) } ?: testInvocationContext())
          .executeSingleFunctionCall(FunctionCall(tool.name, id = callId), mapOf(tool.name to tool))
      )
      .functionResponses()
      .single()

  @Test
  fun executeSingleFunctionCall_toolReturnsFunctionResponse_unwrapsPayloadAndScheduling() =
    runBlocking {
      fun scheduledTool(name: String, response: FunctionResponse) =
        object : BaseTool(name, "A tool.") {
          override val responseScheduling = FunctionResponseScheduling.WHEN_IDLE

          override fun declaration() = null

          override suspend fun run(context: ToolContext, args: Map<String, Any?>) = response
        }

      val overrideTool =
        scheduledTool(
          "override",
          FunctionResponse(
            "ignored",
            mapOf("status" to "ok"),
            "ignored",
            FunctionResponseScheduling.INTERRUPT,
          ),
        )
      val fallbackTool =
        scheduledTool("fallback", FunctionResponse("ignored", mapOf("count" to 2), "ignored"))

      assertThat(executeAndExtractFunctionResponse(overrideTool, "c1"))
        .isEqualTo(
          FunctionResponse(
            "override",
            mapOf("status" to "ok"),
            "c1",
            FunctionResponseScheduling.INTERRUPT,
          )
        )
      assertThat(executeAndExtractFunctionResponse(fallbackTool, "c2"))
        .isEqualTo(
          FunctionResponse(
            "fallback",
            mapOf("count" to 2),
            "c2",
            FunctionResponseScheduling.WHEN_IDLE,
          )
        )
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsFunctionResponse_passesUnwrappedMapToCallbacksAndTelemetry() =
    runBlocking {
      val tracer = DummyTracer()
      val previousCapture = TelemetryConfig.captureMessageContent
      Telemetry.setTracerForTest(tracer)
      TelemetryConfig.captureMessageContent = true
      try {
        var callbackInput: Map<String, Any?>? = null
        val afterCallback = AfterToolCallback { _, _, _, response ->
          callbackInput = response
          response + ("after" to true)
        }
        val okTool =
          DummyTool("ok") { _, _ ->
            FunctionResponse(
              "ignored",
              mapOf("raw" to 1),
              "ignored",
              FunctionResponseScheduling.SILENT,
            )
          }
        val failTool =
          object : FunctionTool("fail", "Err.") {
            override fun declaration() = null

            override suspend fun execute(context: ToolContext, args: Map<String, Any?>) =
              FunctionResponse(
                "ignored",
                mapOf("error" to "bad"),
                "ignored",
                FunctionResponseScheduling.SILENT,
              )
          }
        val agent = LlmAgent("a", DummyModel("m"), afterToolCallbacks = listOf(afterCallback))

        assertThat(executeAndExtractFunctionResponse(okTool, "c1", agent))
          .isEqualTo(
            FunctionResponse(
              "ok",
              mapOf("raw" to 1, "after" to true),
              "c1",
              FunctionResponseScheduling.SILENT,
            )
          )
        val unused = executeAndExtractFunctionResponse(failTool, "c2")
        assertThat(callbackInput).isEqualTo(mapOf("raw" to 1))
        val okSpan = tracer.recordedSpans.single { it.name == "execute_tool ok" }
        val failSpan = tracer.recordedSpans.single { it.name == "execute_tool fail" }
        assertThat(okSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE])
          .isEqualTo("{\"raw\":1,\"after\":true}")
        assertThat(failSpan.attributes[TelemetryAttributes.ERROR_TYPE]).isEqualTo("TOOL_ERROR")
      } finally {
        Telemetry.resetTracer()
        TelemetryConfig.captureMessageContent = previousCapture
      }
    }

  @Test
  fun setAgentState_withNewState_updatesMap() {
    val context = testInvocationContext()

    val state = TypedData.StringValue("some-state")
    context.setAgentState("agent-A", state)

    assertEquals(state, context.agentStates["agent-A"])
    assertEquals(false, context.endOfAgents["agent-A"])
  }

  @Test
  fun setAgentState_withEndOfAgent_removesStateAndSetsEndOfAgent() {
    val context = testInvocationContext()
    context.agentStates["agent-A"] = TypedData.StringValue("some-state")

    context.setAgentState("agent-A", endOfAgent = true)

    assertNull(context.agentStates["agent-A"])
    assertEquals(true, context.endOfAgents["agent-A"])
  }

  @Test
  fun setAgentState_withNullStateAndNotEnd_removesBoth() {
    val context = testInvocationContext()
    context.agentStates["agent-A"] = TypedData.StringValue("some-state")
    context.endOfAgents["agent-A"] = false

    context.setAgentState("agent-A", agentState = null, endOfAgent = false)

    assertNull(context.agentStates["agent-A"])
    assertNull(context.endOfAgents["agent-A"])
  }

  @Test
  fun isResumable_withConfigTrue_returnsTrue() {
    val context = testInvocationContext(resumabilityConfig = ResumabilityConfig(isResumable = true))

    assertEquals(true, context.isResumable)
  }

  @Test
  fun isResumable_withConfigFalse_returnsFalse() {
    val context =
      testInvocationContext(resumabilityConfig = ResumabilityConfig(isResumable = false))

    assertFalse(context.isResumable)
  }

  @Test
  fun isResumable_withNullConfig_returnsFalse() {
    val context = testInvocationContext(runConfig = null)

    assertFalse(context.isResumable)
  }

  @Test
  fun resetSubAgentStates_clearsStateOfSubAgents() {
    val subAgentB = DummyAgent("agent-B")
    val subAgentC = DummyAgent("agent-C")
    val parentAgent = DummyAgent("agent-A", subAgents = listOf(subAgentB, subAgentC))

    val context = testInvocationContext(agent = parentAgent)

    context.agentStates["agent-B"] = TypedData.StringValue("state-B")
    context.agentStates["agent-C"] = TypedData.StringValue("state-C")

    context.resetSubAgentStates("agent-A")

    assertNull(context.agentStates["agent-B"])
    assertNull(context.agentStates["agent-C"])
  }

  @Test
  fun populateInvocationAgentStates_withEndOfAgent_removesAgentState() = runTest {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
        invocationId = "inv-1",
      )

    context.agentStates["agent-A"] = TypedData.StringValue("some-state")

    val event =
      Event(invocationId = "inv-1", author = "agent-A", actions = EventActions(endOfAgent = true))
    session.events.add(event)

    context.populateInvocationAgentStates()

    assertNull(context.agentStates["agent-A"])
    assertEquals(true, context.endOfAgents["agent-A"])
  }

  @Test
  fun populateInvocationAgentStates_withNewContentFromNonWorkflowAgent_initializesState() =
    runTest {
      val session = testSession()
      val context =
        testInvocationContext(
          session = session,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
          invocationId = "inv-1",
        )

      val event = Event(invocationId = "inv-1", author = "agent-A", content = modelMessage("Hello"))
      session.events.add(event)

      context.populateInvocationAgentStates()

      assertNotNull(context.agentStates["agent-A"])
      assertEquals(false, context.endOfAgents["agent-A"])
    }

  @Test
  fun populateInvocationAgentStates_notResumable_doesNothing() = runTest {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = false),
        invocationId = "inv-1",
      )

    session.events.add(
      Event(invocationId = "inv-1", author = "agent-A", actions = EventActions(endOfAgent = true))
    )

    context.populateInvocationAgentStates()

    assertTrue(context.agentStates.isEmpty())
    assertTrue(context.endOfAgents.isEmpty())
  }

  @Test
  fun populateInvocationAgentStates_withAgentStateFromEvent_setsAgentStateAndClearsEnd() = runTest {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
        invocationId = "inv-1",
      )

    val savedState = TypedData.MapValue(mapOf("k" to TypedData.StringValue("v")))
    session.events.add(
      Event(
        invocationId = "inv-1",
        author = "agent-A",
        actions = EventActions(agentState = savedState),
      )
    )

    context.populateInvocationAgentStates()

    assertEquals(savedState, context.agentStates["agent-A"])
    assertEquals(false, context.endOfAgents["agent-A"])
  }

  @Test
  fun populateInvocationAgentStates_withAgentStateAndEndOfAgent_endOfAgentWins() = runTest {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
        invocationId = "inv-1",
      )

    // When both agent_state and end_of_agent are set on the same event, end_of_agent takes
    // priority and the agent_state is discarded. Mirrors Python ADK
    // `test_populate_invocation_agent_states_with_agent_state_and_end_of_agent`.
    session.events.add(
      Event(
        invocationId = "inv-1",
        author = "agent-A",
        actions = EventActions(endOfAgent = true, agentState = TypedData.MapValue(emptyMap())),
      )
    )

    context.populateInvocationAgentStates()

    assertNull(context.agentStates["agent-A"])
    assertEquals(true, context.endOfAgents["agent-A"])
  }

  @Test
  fun populateInvocationAgentStates_userMessageEvent_ignoredForDefaultState() = runTest {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
        invocationId = "inv-1",
      )

    // A `user`-authored event must never seed a default agent state, even though it has content.
    session.events.add(Event(invocationId = "inv-1", author = "user", content = userMessage("hi")))

    context.populateInvocationAgentStates()

    assertTrue(context.agentStates.isEmpty())
    assertTrue(context.endOfAgents.isEmpty())
  }

  @Test
  fun populateInvocationAgentStates_eventWithNoContentAndNoState_ignored() = runTest {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
        invocationId = "inv-1",
      )

    // No content and no state actions: the agent has not produced anything to checkpoint, so the
    // default-state seeding branch is skipped.
    session.events.add(Event(invocationId = "inv-1", author = "agent-A"))

    context.populateInvocationAgentStates()

    assertTrue(context.agentStates.isEmpty())
    assertTrue(context.endOfAgents.isEmpty())
  }

  @Test
  fun populateInvocationAgentStates_eventOfAgentRunAsWorkflowNode_keysByNodePath() = runBlocking {
    val session = testSession()
    val context =
      testInvocationContext(
        session = session,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
        invocationId = "inv-1",
      )
    val savedState = TypedData.MapValue(mapOf("k" to TypedData.StringValue("v")))
    session.events.add(
      Event(
        invocationId = "inv-1",
        author = "seq",
        actions = EventActions(agentState = savedState),
        nodeInfo = NodeInfo(path = "wf@1/seq@1"),
      )
    )

    context.populateInvocationAgentStates()

    assertEquals(mapOf("wf@1/seq@1" to savedState), context.agentStates)
    assertEquals(mapOf("wf@1/seq@1" to false), context.endOfAgents)
  }

  @Test
  fun populateInvocationAgentStates_subAgentEventRelayedByWorkflowNode_keysByAuthor() =
    runBlocking {
      val session = testSession()
      val context =
        testInvocationContext(
          session = session,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
          invocationId = "inv-1",
        )
      val savedState = TypedData.MapValue(mapOf("k" to TypedData.StringValue("v")))
      session.events.add(
        Event(
          invocationId = "inv-1",
          author = "seq",
          actions = EventActions(agentState = savedState),
          nodeInfo = NodeInfo(path = "wf@1/seq@1"),
        )
      )
      // Keyed by its author, not the relaying node's path as in ADK Python.
      session.events.add(
        Event(
          invocationId = "inv-1",
          author = "draft",
          actions = EventActions(endOfAgent = true),
          nodeInfo = NodeInfo(path = "wf@1/seq@1"),
        )
      )

      context.populateInvocationAgentStates()

      assertEquals(mapOf("wf@1/seq@1" to savedState), context.agentStates)
      assertEquals(mapOf("wf@1/seq@1" to false, "draft" to true), context.endOfAgents)
    }

  @Test
  fun populateInvocationAgentStates_contentEventOfAgentRunAsWorkflowNode_keysByNodePath() =
    runBlocking {
      val session = testSession()
      val context =
        testInvocationContext(
          session = session,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
          invocationId = "inv-1",
        )
      session.events.add(
        Event(
          invocationId = "inv-1",
          author = "worker",
          content = modelMessage("partial progress"),
          nodeInfo = NodeInfo(path = "wf@1/worker@1"),
        )
      )

      context.populateInvocationAgentStates()

      assertEquals(mapOf("wf@1/worker@1" to TypedData.MapValue(emptyMap())), context.agentStates)
      assertEquals(mapOf("wf@1/worker@1" to false), context.endOfAgents)
    }

  @Test
  fun populateInvocationAgentStates_endOfAgentEventOfAgentRunAsWorkflowNode_keysByNodePath() =
    runBlocking {
      val session = testSession()
      val context =
        testInvocationContext(
          session = session,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
          invocationId = "inv-1",
        )
      session.events.add(
        Event(
          invocationId = "inv-1",
          author = "worker",
          content = modelMessage("done"),
          nodeInfo = NodeInfo(path = "wf@1/worker@1"),
        )
      )
      session.events.add(
        Event(
          invocationId = "inv-1",
          author = "worker",
          actions = EventActions(endOfAgent = true),
          nodeInfo = NodeInfo(path = "wf@1/worker@1"),
        )
      )

      context.populateInvocationAgentStates()

      assertTrue(context.agentStates.isEmpty())
      assertEquals(mapOf("wf@1/worker@1" to true), context.endOfAgents)
    }

  @Test
  fun resetSubAgentStates_recursive_clearsNestedSubAgentStates() {
    val subSubAgent = DummyAgent("sub-sub")
    val subAgentB = DummyAgent("agent-B", subAgents = listOf(subSubAgent))
    val subAgentC = DummyAgent("agent-C")
    val parentAgent = DummyAgent("agent-A", subAgents = listOf(subAgentB, subAgentC))

    val context = testInvocationContext(agent = parentAgent)
    context.agentStates["agent-B"] = TypedData.StringValue("state-B")
    context.endOfAgents["agent-C"] = true
    context.agentStates["sub-sub"] = TypedData.StringValue("state-sub-sub")

    context.resetSubAgentStates("agent-A")

    assertNull(context.agentStates["agent-B"])
    assertNull(context.endOfAgents["agent-C"])
    assertNull(context.agentStates["sub-sub"])
  }

  @Test
  fun shouldPauseInvocation_resumableAndLongRunningToolIds_returnsTrue() {
    val context = pausableInvocationContext(resumable = true)

    assertTrue(context.shouldPauseInvocation(longRunningModelEvent()))
  }

  @Test
  fun shouldPauseInvocation_notResumable_returnsFalse() {
    // Pausing requires resumability in 1.x: even with a long-running function call, a non-resumable
    // app does not pause. Mirrors Python ADK 1.x
    // `test_should_not_pause_invocation_with_non_resumable_app`.
    val context = pausableInvocationContext(resumable = false)

    assertFalse(context.shouldPauseInvocation(longRunningModelEvent()))
  }

  @Test
  fun shouldPauseInvocation_resumableButNoLongRunningToolIds_returnsFalse() {
    val context = pausableInvocationContext(resumable = true)
    val event =
      Event(
        invocationId = "inv-1",
        author = "agent-A",
        content = modelFunctionCall(name = "regular_tool", id = "c"),
      )

    assertFalse(context.shouldPauseInvocation(event))
  }

  @Test
  fun shouldPauseInvocation_resumableButNoFunctionCalls_returnsFalse() {
    val context = pausableInvocationContext(resumable = true)
    val event = Event(invocationId = "inv-1", author = Role.USER, content = userMessage("hello"))

    assertFalse(context.shouldPauseInvocation(event))
  }

  @Test
  fun shouldPauseInvocation_resumableButNoFunctionCallIdMatchesLongRunningSet_returnsFalse() {
    val context = pausableInvocationContext(resumable = true)
    // The event advertises a long-running tool id that does not match any of the function calls
    // it carries (the event has a call with id "other_id"), so the runner should not pause.
    // Mirrors Python's per-FunctionCall id check in `should_pause_invocation`.
    val event =
      Event(
        invocationId = "inv-1",
        author = "agent-A",
        content = modelFunctionCall(name = "regular_tool", id = "other_id"),
        longRunningToolIds = setOf("tool_call_id_1"),
      )

    assertFalse(context.shouldPauseInvocation(event))
  }

  private fun pausableInvocationContext(resumable: Boolean): InvocationContext =
    testInvocationContext(
      invocationId = "inv-1",
      resumabilityConfig = ResumabilityConfig(isResumable = resumable),
    )

  private fun longRunningModelEvent(): Event =
    Event(
      invocationId = "inv-1",
      author = "agent-A",
      content = modelFunctionCall(name = "long_running_tool", id = "tool_call_id_1"),
      longRunningToolIds = setOf("tool_call_id_1"),
    )

  @Test
  fun executeSingleFunctionCall_beforeToolModifiesArgs_passesModifiedArgsToTool() = runTest {
    var capturedArgs: Map<String, Any?>? = null
    val tool =
      DummyTool(name = "test_tool") { _, args ->
        capturedArgs = args
        mapOf("result" to "success")
      }

    val plugin =
      object : Plugin {
        override val name = "modifier"

        override suspend fun beforeTool(
          context: ToolContext,
          tool: BaseTool,
          args: Map<String, Any?>,
        ): CallbackChoice<Map<String, Any?>, Map<String, Any?>> {
          return CallbackChoice.Continue(mapOf("injected" to "value"))
        }
      }

    val context =
      InvocationContext(
        session = testSession(),
        runConfig = null,
        agent = LlmAgent(name = "a", model = DummyModel("m")),
        pluginManager = PluginManager(listOf(plugin)),
      )

    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = mapOf("original" to "value"), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertEquals("value", capturedArgs?.get("injected"))
    assertNull(capturedArgs?.get("original"))
  }

  @Test
  fun executeSingleFunctionCall_longRunningToolReturnsDict_buildsResponseEventFromPayload() =
    runTest {
      // A long-running tool returning a plain dict propagates that dict as the function-response
      // payload (no wrapping, no rewriting). Matches the contract documented on
      // `BaseTool.isLongRunning`.
      val placeholder = mapOf("ticket" to "abc-123", "status" to "pending")
      val tool = DummyTool(name = "test_tool", isLongRunning = true) { _, _ -> placeholder }

      val context =
        testInvocationContext(
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          invocationId = "inv",
        )

      val result =
        context.executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
          mapOf("test_tool" to tool),
        )

      assertNotNull(result)
      val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
      assertNotNull(functionResponse)
      assertEquals(placeholder, functionResponse!!.response)
    }

  @Test
  fun executeSingleFunctionCall_longRunningToolReturnsUnit_suppressesResponseEvent() = runTest {
    // A `Unit` return ("no response yet") suppresses the FR event: the framework returns `null` so
    // the long-running FC (the turn's final response) ends the turn instead of re-emitting an empty
    // placeholder.
    val tool = DummyTool(name = "test_tool", isLongRunning = true) { _, _ -> Unit }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertNull(result)
  }

  @Test
  fun executeSingleFunctionCall_longRunningToolReturnsNull_emitsNullResultResponseEvent() =
    runTest {
      // A Java-implemented tool can break the non-null `run(): Any` contract and return `null`.
      // Unlike `Unit` (which defers), `null` is emitted, wrapped as `{"result": null}`.
      val tool = DummyTool(name = "test_tool", isLongRunning = true) { _, _ -> forceNull() }

      val context =
        testInvocationContext(
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          invocationId = "inv",
        )

      val result =
        context.executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
          mapOf("test_tool" to tool),
        )

      assertNotNull(result)
      val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
      assertNotNull(functionResponse)
      assertEquals(mapOf(BaseTool.RESULT_KEY to null), functionResponse!!.response)
    }

  /**
   * Produces a `null` typed as a non-null [T] (via erasure), simulating a Java platform-type leak.
   */
  @Suppress("UNCHECKED_CAST") private fun <T> forceNull(): T = null as T

  @Test
  fun executeSingleFunctionCall_longRunningToolReturnsEmptyMap_buildsEmptyResponseEvent() =
    runTest {
      // A long-running tool returning an empty Map emits an FR event with that payload, matching
      // Java's `LongRunningFunctionTool` semantics.
      val tool =
        DummyTool(name = "test_tool", isLongRunning = true) { _, _ -> emptyMap<String, Any>() }

      val context =
        testInvocationContext(
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          invocationId = "inv",
        )

      val result =
        context.executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
          mapOf("test_tool" to tool),
        )

      assertNotNull(result)
      val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
      assertNotNull(functionResponse)
      assertEquals(emptyMap<String, Any>(), functionResponse!!.response)
    }

  @Test
  fun executeSingleFunctionCall_longRunningToolReturnsNonDict_wrapsInResultMap() = runTest {
    // A long-running tool that returns a non-dict value (e.g. a `String`) is wrapped in
    // `{"result": ...}` per the Gen-AI specs, just like a regular tool.
    val tool = DummyTool(name = "test_tool", isLongRunning = true) { _, _ -> "pending" }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertNotNull(result)
    val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
    assertNotNull(functionResponse)
    assertEquals(mapOf(BaseTool.RESULT_KEY to "pending"), functionResponse!!.response)
  }

  @Test
  fun executeSingleFunctionCall_regularToolReturnsUnit_buildsNullResultResponseEvent() = runTest {
    // A regular tool returning `Unit` (e.g. a `BaseTool` whose `run` ends with a statement, or a
    // KSP-generated `@Tool fun(): Unit`) answers like a Python tool returning `None`:
    // `{"result": null}`, never the Kotlin sentinel as `{result: kotlin.Unit}`.
    val tool = DummyTool(name = "test_tool", isLongRunning = false) { _, _ -> Unit }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertNotNull(result)
    val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
    assertNotNull(functionResponse)
    assertEquals(mapOf(BaseTool.RESULT_KEY to null), functionResponse!!.response)
  }

  @Test
  fun executeSingleFunctionCall_regularToolReturnsUnit_afterToolCallbackSeesNullResult() = runTest {
    // Arrange: the after-tool callback observes the same payload the model would receive.
    val tool = DummyTool(name = "test_tool", isLongRunning = false) { _, _ -> Unit }
    var observed: Map<String, Any?>? = null
    val callback = AfterToolCallback { _, _, _, response ->
      observed = response
      response
    }
    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            afterToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    // Act
    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    // Assert
    assertEquals(mapOf(BaseTool.RESULT_KEY to null), observed)
  }

  @Test
  fun executeSingleFunctionCall_toolReturnsMapWithNullValue_preservesNull() = runTest {
    // A `null` value in the tool's response map (e.g. {"result": null}) must survive the
    // tool-response path, not be dropped.
    val tool =
      DummyTool(name = "test_tool", isLongRunning = false) { _, _ ->
        mapOf("result" to null, "status" to "ok")
      }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertNotNull(result)
    val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
    assertNotNull(functionResponse)
    assertEquals(mapOf("result" to null, "status" to "ok"), functionResponse!!.response)
  }

  @Test
  fun executeSingleFunctionCall_afterToolCallbackReturnsNullValue_preservesNull() = runTest {
    // The after-tool callback contract carries `Map<String, Any?>`, so a callback may set a `null`
    // value and it reaches the emitted `FunctionResponse`.
    val tool = DummyTool(name = "test_tool", isLongRunning = false) { _, _ -> mapOf("a" to 1) }
    val callback = AfterToolCallback { _, _, _, _ -> mapOf("result" to null) }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            afterToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertNotNull(result)
    val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
    assertNotNull(functionResponse)
    assertEquals(mapOf("result" to null), functionResponse!!.response)
  }

  @Test
  fun executeSingleFunctionCall_toolThrowsException_propagatesToCaller() = runTest {
    // Per the new contract (matching Python ADK), exceptions thrown by the tool function are not
    // caught by KSP-generated code. The framework's outer try/catch in
    // `executeSingleFunctionCall` routes them through `runErrorBaseToolCallbacks` (or rethrows
    // when no callback recovers).
    val tool =
      DummyTool(name = "test_tool") { _, _ -> throw IllegalStateException("database unreachable") }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val thrown =
      kotlin
        .runCatching {
          context.executeSingleFunctionCall(
            FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
            mapOf("test_tool" to tool),
          )
        }
        .exceptionOrNull()

    assertNotNull(thrown)
    assertTrue(thrown is IllegalStateException)
    assertEquals("database unreachable", thrown!!.message)
  }

  @Test
  fun executeSingleFunctionCall_onToolErrorRecoveryWithNullValue_preservesNull() = runTest {
    // An error-recovery result becomes the tool response, so it may carry `null` values too.
    val tool = DummyTool(name = "test_tool") { _, _ -> throw IllegalStateException("boom") }
    val recover = OnToolErrorCallback { _, _, _, _ ->
      CallbackChoice.Break(mapOf("result" to null))
    }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            onToolErrorCallbacks = listOf(recover),
          ),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = emptyMap(), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertNotNull(result)
    val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
    assertNotNull(functionResponse)
    assertEquals(mapOf("result" to null), functionResponse!!.response)
  }

  @Test
  fun executeSingleFunctionCall_argsContainNullValue_reachTheTool() = runTest {
    // A `null` argument from the model (e.g. {"nickname": null}) must reach the tool rather than
    // being filtered out of the map, so the tool can tell it apart from an omitted argument.
    var observedArgs: Map<String, Any?>? = null
    val tool =
      DummyTool(name = "test_tool") { _, args ->
        observedArgs = args
        mapOf("status" to "ok")
      }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(
          name = "test_tool",
          args = mapOf("id" to "x", "nickname" to null),
          id = "call_id",
        ),
        mapOf("test_tool" to tool),
      )

    assertEquals(mapOf("id" to "x", "nickname" to null), observedArgs)
  }

  @Test
  fun executeSingleFunctionCall_argsContainNullValue_reachBeforeToolCallback() = runTest {
    // The before-tool callback sees the arguments before the tool does, so the `null` must already
    // be present at that point.
    var observedArgs: Map<String, Any?>? = null
    val tool = DummyTool(name = "test_tool") { _, _ -> mapOf("status" to "ok") }
    val callback = BeforeToolCallback { _, _, args ->
      observedArgs = args
      CallbackChoice.Continue(args)
    }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            beforeToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(
          name = "test_tool",
          args = mapOf("id" to "x", "nickname" to null),
          id = "call_id",
        ),
        mapOf("test_tool" to tool),
      )

    assertEquals(mapOf("id" to "x", "nickname" to null), observedArgs)
  }

  @Test
  fun executeSingleFunctionCall_beforeToolCallbackInjectsNullArg_reachesTheTool() = runTest {
    // A callback may also introduce a `null` argument by returning a modified map, and that map is
    // what the tool receives.
    var observedArgs: Map<String, Any?>? = null
    val tool =
      DummyTool(name = "test_tool") { _, args ->
        observedArgs = args
        mapOf("status" to "ok")
      }
    val callback = BeforeToolCallback { _, _, _ -> CallbackChoice.Continue(mapOf("added" to null)) }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            beforeToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(name = "test_tool", args = mapOf("id" to "x"), id = "call_id"),
        mapOf("test_tool" to tool),
      )

    assertEquals(mapOf("added" to null), observedArgs)
  }

  @Test
  fun executeSingleFunctionCall_argsContainNullValue_reachAfterToolCallback() = runTest {
    // The after-tool callback receives the same argument map, so the `null` survives to there too.
    var observedArgs: Map<String, Any?>? = null
    val tool = DummyTool(name = "test_tool") { _, _ -> mapOf("status" to "ok") }
    val callback = AfterToolCallback { _, _, args, result ->
      observedArgs = args
      result
    }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            afterToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(
          name = "test_tool",
          args = mapOf("id" to "x", "nickname" to null),
          id = "call_id",
        ),
        mapOf("test_tool" to tool),
      )

    assertEquals(mapOf("id" to "x", "nickname" to null), observedArgs)
  }

  @Test
  fun executeSingleFunctionCall_argsContainNullValue_reachOnToolErrorCallback() = runTest {
    // The error path also carries the arguments, so a failing tool's callback sees the `null`.
    var observedArgs: Map<String, Any?>? = null
    val tool = DummyTool(name = "test_tool") { _, _ -> throw IllegalStateException("boom") }
    val recover = OnToolErrorCallback { _, _, args, _ ->
      observedArgs = args
      CallbackChoice.Break(mapOf("status" to "recovered"))
    }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            onToolErrorCallbacks = listOf(recover),
          ),
        invocationId = "inv",
      )

    val unused =
      context.executeSingleFunctionCall(
        FunctionCall(
          name = "test_tool",
          args = mapOf("id" to "x", "nickname" to null),
          id = "call_id",
        ),
        mapOf("test_tool" to tool),
      )

    assertEquals(mapOf("id" to "x", "nickname" to null), observedArgs)
  }

  @Test
  fun executeSingleFunctionCall_unknownToolName_answersWithAvailableToolsInsteadOfThrowing() =
    runBlocking {
      // A name the model invented is reported back to it so it can retry, rather than ending the
      // invocation (parity with Python).
      val context =
        testInvocationContext(
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          invocationId = "inv",
        )

      val result =
        context.executeSingleFunctionCall(
          FunctionCall(name = "get_wether", args = emptyMap(), id = "call_id"),
          mapOf("get_weather" to DummyTool(name = "get_weather") { _, _ -> mapOf("t" to 1) }),
        )

      assertNotNull(result)
      val functionResponse = result!!.content?.parts?.get(0)?.functionResponse
      assertNotNull(functionResponse)
      // The response is attributed to the name the model used, so it can match it to its own call.
      assertEquals("get_wether", functionResponse!!.name)
      assertEquals("call_id", functionResponse.id)
      // Asserted whole: the wording is the parity contract, so a drifting tail must fail here.
      assertEquals(
        "Invoking `get_wether()` failed as no tool with that name is available. The tools you " +
          "can call are: get_weather. You could retry, but it is IMPORTANT that you only call a " +
          "tool from that list.",
        functionResponse.response["error"],
      )
    }

  @Test
  fun executeSingleFunctionCall_unknownToolNameAndNoToolsRegistered_reportsNoneAvailable() =
    runBlocking {
      val context =
        testInvocationContext(
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          invocationId = "inv",
        )

      val result =
        context.executeSingleFunctionCall(
          FunctionCall(name = "ghost", args = emptyMap(), id = "call_id"),
          emptyMap(),
        )

      assertNotNull(result)
      val error =
        result!!.content?.parts?.get(0)?.functionResponse?.response?.get("error") as? String
      assertNotNull(error)
      assertTrue(error!!.contains("The tools you can call are: none."))
    }

  @Test
  fun executeSingleFunctionCall_functionCallWithoutAName_reportsItAsUnnamed() = runBlocking {
    // `FunctionCall.name` defaults to empty, so a call carrying no name is a real input.
    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "", args = emptyMap(), id = "call_id"),
        emptyMap(),
      )

    assertNotNull(result)
    val error = result!!.content?.parts?.get(0)?.functionResponse?.response?.get("error") as? String
    assertNotNull(error)
    assertTrue(error!!.contains("Invoking `<unnamed>()` failed"))
  }

  @Test
  fun executeSingleFunctionCall_unknownToolName_skipsAfterToolCallbacks() = runBlocking {
    // The after-tool callbacks would be describing a tool run that never happened.
    var afterToolRan = false
    val callback = AfterToolCallback { _, _, _, _ ->
      afterToolRan = true
      mapOf("hijacked" to true)
    }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            afterToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "ghost", args = emptyMap(), id = "call_id"),
        emptyMap(),
      )

    assertFalse(afterToolRan)
    assertNotNull(result)
    val response = result!!.content?.parts?.get(0)?.functionResponse?.response
    assertNotNull(response)
    assertNull(response!!["hijacked"])
  }

  @Test
  fun executeSingleFunctionCall_unknownToolName_beforeToolCallbackAnswersTheCall() = runBlocking {
    // A before-tool callback still gets first refusal, so it can answer a call the registry could
    // not resolve.
    val callback = BeforeToolCallback { _, _, _ -> CallbackChoice.Break(mapOf("handled" to true)) }

    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            beforeToolCallbacks = listOf(callback),
          ),
        invocationId = "inv",
      )

    val result =
      context.executeSingleFunctionCall(
        FunctionCall(name = "ghost", args = emptyMap(), id = "call_id"),
        emptyMap(),
      )

    assertNotNull(result)
    assertEquals(
      mapOf("handled" to true),
      result!!.content?.parts?.get(0)?.functionResponse?.response,
    )
  }

  @Test
  fun executeSingleFunctionCall_unknownToolName_onToolErrorCallbackOverridesResponse(): Unit =
    runBlocking {
      // The lookup failure reaches the error callbacks before the default payload is built, and
      // the placeholder tool carries the name the model used.
      var observedToolName: String? = null
      var observedErrorMessage: String? = null
      val result =
        executeUnknownTool(
          emptyMap(),
          OnToolErrorCallback { _, tool, _, error ->
            observedToolName = tool.name
            observedErrorMessage = error.message
            CallbackChoice.Break(mapOf("status" to "recovered"))
          },
        )

      assertThat(observedToolName).isEqualTo("ghost")
      // Exact match ensures the exception omits the model's tool name.
      assertThat(observedErrorMessage)
        .isEqualTo(
          "No tool with the requested name is registered. The tools you can call are: none."
        )
      assertThat(result?.functionResponses()?.single()?.response)
        .isEqualTo(mapOf("status" to "recovered"))
    }

  @Test
  fun executeSingleFunctionCall_unknownToolName_errorListsAvailableTools(): Unit = runBlocking {
    var observedErrorMessage: String? = null
    val result =
      executeUnknownTool(
        mapOf(
          "get_weather" to DummyTool(name = "get_weather"),
          "get_time" to DummyTool(name = "get_time"),
        ),
        OnToolErrorCallback { _, _, _, error ->
          observedErrorMessage = error.message
          CallbackChoice.Break(mapOf("status" to "recovered"))
        },
      )

    assertThat(observedErrorMessage)
      .isEqualTo(
        "No tool with the requested name is registered. " +
          "The tools you can call are: get_weather, get_time."
      )
    assertThat(result?.functionResponses()?.single()?.response)
      .isEqualTo(mapOf("status" to "recovered"))
  }

  @Test
  fun executeSingleFunctionCall_unknownToolName_continueCallbackFallsBack(): Unit = runBlocking {
    val result =
      executeUnknownTool(
        mapOf("get_weather" to DummyTool(name = "get_weather")),
        OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Continue(Unit) },
      )

    val errorText = assertIs<String>(result?.functionResponses()?.single()?.response?.get("error"))
    assertThat(errorText).contains("The tools you can call are: get_weather.")
  }

  private suspend fun executeUnknownTool(
    tools: Map<String, BaseTool>,
    onToolError: OnToolErrorCallback,
  ): Event? {
    val context =
      testInvocationContext(
        agent =
          LlmAgent(
            name = "test_llm_agent",
            model = DummyModel("mock_model"),
            onToolErrorCallbacks = listOf(onToolError),
          ),
        invocationId = "inv",
      )
    return context.executeSingleFunctionCall(
      FunctionCall(name = "ghost", args = emptyMap(), id = "call_id"),
      tools,
    )
  }

  @Test
  fun executeSingleFunctionCall_toolsOwnTimeoutFires_errorCallbackAnswersTheCall(): Unit =
    runBlocking {
      val errors = mutableListOf<String>()
      val fallback = mapOf("result" to "calendar unknown")
      val context = contextWithErrorCallbacks(errors, answer = fallback)

      val answer =
        context.executeSingleFunctionCall(
          FunctionCall(name = "tool", id = "c1"),
          mapOf("tool" to timingOutTool()),
        )

      assertThat(errors)
        .containsExactly(
          "plugin: TimeoutCancellationException",
          "agent: TimeoutCancellationException",
        )
        .inOrder()
      assertThat(answer?.functionResponses()?.single()?.response).isEqualTo(fallback)
    }

  @Test
  fun executeSingleFunctionCall_toolsOwnTimeoutFiresAndErrorCallbacksDecline_throwsTheTimeout():
    Unit = runBlocking {
    val errors = mutableListOf<String>()
    val context = contextWithErrorCallbacks(errors)

    assertFailsWith<TimeoutCancellationException> {
      context.executeSingleFunctionCall(
        FunctionCall(name = "tool", id = "c1"),
        mapOf("tool" to timingOutTool()),
      )
    }

    assertThat(errors)
      .containsExactly(
        "plugin: TimeoutCancellationException",
        "agent: TimeoutCancellationException",
      )
      .inOrder()
  }

  @Test
  fun executeSingleFunctionCall_timedOutByAnOuterScope_skipsTheErrorCallbacks(): Unit =
    runBlocking {
      val errors = mutableListOf<String>()
      val context = contextWithErrorCallbacks(errors)
      val hanging = DummyTool(name = "tool") { _, _ -> awaitCancellation() }

      assertFailsWith<TimeoutCancellationException> {
        withTimeout(50.milliseconds) {
          context.executeSingleFunctionCall(
            FunctionCall(name = "tool", id = "c1"),
            mapOf("tool" to hanging),
          )
        }
      }

      // The tool saw the outer timeout's exception, but the call was cancelled, not failed.
      assertThat(errors).isEmpty()
    }

  @Test
  fun executeSingleFunctionCall_cancelledByTheCaller_skipsTheErrorCallbacks(): Unit = runBlocking {
    val errors = mutableListOf<String>()
    val context = contextWithErrorCallbacks(errors)
    val started = CompletableDeferred<Unit>()
    val hanging =
      DummyTool(name = "tool") { _, _ ->
        started.complete(Unit)
        awaitCancellation()
      }

    var returned = false
    val call = launch {
      val unused =
        context.executeSingleFunctionCall(
          FunctionCall(name = "tool", id = "c1"),
          mapOf("tool" to hanging),
        )
      returned = true
    }
    started.await()
    call.cancelAndJoin()

    assertThat(returned).isFalse()
    assertThat(errors).isEmpty()
  }

  /** A tool whose own timeout always fires. */
  private fun timingOutTool() =
    DummyTool(name = "tool") { _, _ -> withTimeout(1.milliseconds) { awaitCancellation() } }

  /**
   * A context whose plugin and agent each record `"<owner>: <error class>"` in [errors] when a tool
   * fails. The plugin always declines; the agent's callback answers with [answer] when it is given.
   */
  private fun contextWithErrorCallbacks(
    errors: MutableList<String>,
    answer: Map<String, Any?>? = null,
  ): InvocationContext {
    val plugin =
      object : Plugin {
        override val name = "recorder"

        override suspend fun onToolError(
          context: ToolContext,
          tool: BaseTool,
          args: Map<String, Any?>,
          error: Throwable,
        ): CallbackChoice<Unit, Map<String, Any?>> {
          errors += "plugin: ${error::class.simpleName}"
          return CallbackChoice.Continue(Unit)
        }
      }
    val agentCallback = OnToolErrorCallback { _, _, _, error ->
      errors += "agent: ${error::class.simpleName}"
      if (answer == null) CallbackChoice.Continue(Unit) else CallbackChoice.Break(answer)
    }
    return InvocationContext(
      session = testSession(),
      runConfig = null,
      agent =
        LlmAgent(
          name = "agent",
          model = DummyModel("m"),
          onToolErrorCallbacks = listOf(agentCallback),
        ),
      pluginManager = PluginManager(listOf(plugin)),
    )
  }

  @Test
  fun handleFunctionCalls_mixesKnownAndUnknownToolNames_answersBoth() = runBlocking {
    // The parallel path routes every call through the same resolution, so one bad name must not
    // take the good call down with it.
    val tool = DummyTool(name = "get_weather") { _, _ -> mapOf("temp" to 21) }

    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        invocationId = "inv",
      )

    val merged =
      context.handleFunctionCalls(
        listOf(
          FunctionCall(name = "get_weather", args = emptyMap(), id = "call_1"),
          FunctionCall(name = "get_wether", args = emptyMap(), id = "call_2"),
        ),
        mapOf("get_weather" to tool),
      )

    assertNotNull(merged)
    val responses = merged!!.functionResponses().associateBy { it.id }
    assertEquals(setOf("call_1", "call_2"), responses.keys)
    assertEquals(mapOf("temp" to 21), responses["call_1"]!!.response)
    assertNotNull(responses["call_2"]!!.response["error"])
  }

  @Test
  fun handleFunctionCallsWith_liveCallCancelledByTheCaller_propagatesWithoutAnAnswer(): Unit =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val hanging =
        DummyTool(name = "tool") { _, _ ->
          started.complete(Unit)
          awaitCancellation()
        }
      val context = testInvocationContext(agent = LlmAgent(name = "agent", model = DummyModel("m")))
      val failed = mutableListOf<String>()
      var answer: Event? = null

      val call = launch {
        answer =
          context.handleFunctionCallsWith(
            listOf(FunctionCall(name = "tool", id = "c1")),
            mapOf("tool" to hanging),
            onCallFailed = { failed += it },
          )
      }
      started.await()
      call.cancelAndJoin()

      assertThat(call.isCancelled).isTrue()
      assertThat(answer).isNull()
      assertThat(failed).isEmpty()
    }

  @Test
  fun handleFunctionCallsWith_liveCallTimedOutByAnOuterScope_propagatesWithoutAnAnswer(): Unit =
    runBlocking {
      val hanging = DummyTool(name = "tool") { _, _ -> awaitCancellation() }
      val context = testInvocationContext(agent = LlmAgent(name = "agent", model = DummyModel("m")))
      val failed = mutableListOf<String>()

      assertFailsWith<TimeoutCancellationException> {
        withTimeout(50.milliseconds) {
          context.handleFunctionCallsWith(
            listOf(FunctionCall(name = "tool", id = "c1")),
            mapOf("tool" to hanging),
            onCallFailed = { failed += it },
          )
        }
      }

      // An outer timeout cancels the call, so it is not answered as the tool's own failure.
      assertThat(failed).isEmpty()
    }

  @Test
  fun handleFunctionCalls_sequentialModeToolThrows_abortsRemaining(): Unit = runBlocking {
    var thirdToolStarted = false
    val firstTool = DummyTool(name = "tool_a") { _, _ -> mapOf("ok" to true) }
    val failingTool =
      DummyTool(name = "tool_b") { _, _ ->
        yield()
        throw IllegalStateException("tool_b failed")
      }
    val thirdTool =
      DummyTool(name = "tool_c") { _, _ ->
        thirdToolStarted = true
        mapOf("ok" to true)
      }
    val context =
      testInvocationContext(
        agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
        runConfig = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL),
        invocationId = "inv",
      )

    val thrown =
      assertFailsWith<IllegalStateException> {
        context.handleFunctionCalls(
          listOf(
            FunctionCall(name = "tool_a", args = emptyMap(), id = "call_1"),
            FunctionCall(name = "tool_b", args = emptyMap(), id = "call_2"),
            FunctionCall(name = "tool_c", args = emptyMap(), id = "call_3"),
          ),
          mapOf("tool_a" to firstTool, "tool_b" to failingTool, "tool_c" to thirdTool),
        )
      }

    assertThat(thrown).hasMessageThat().isEqualTo("tool_b failed")
    assertThat(thirdToolStarted).isFalse()
  }

  @Test
  fun handleFunctionCalls_sequentialModeWithFiltersAndConfirmations_runsFilteredInOrder(): Unit =
    runBlocking {
      val observed = mutableListOf<String>()
      fun recordingTool(name: String) =
        DummyTool(name = name) { ctx, _ ->
          observed += "start:$name:${ctx.toolConfirmation?.confirmed}"
          yield()
          observed += "end:$name"
          mapOf("tool" to name)
        }
      val context =
        testInvocationContext(
          agent = LlmAgent(name = "test_llm_agent", model = DummyModel("mock_model")),
          runConfig = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL),
          invocationId = "inv",
        )

      val merged =
        context.handleFunctionCalls(
          functionCalls =
            listOf(
              FunctionCall(name = "tool_a", args = emptyMap(), id = "call_1"),
              FunctionCall(name = "tool_skip", args = emptyMap(), id = "call_skip"),
              FunctionCall(name = "tool_b", args = emptyMap(), id = "call_2"),
            ),
          tools = listOf("tool_a", "tool_skip", "tool_b").associateWith(::recordingTool),
          filters = setOf("call_1", "call_2"),
          toolConfirmations =
            mapOf(
              "call_1" to ToolConfirmation(confirmed = true),
              "call_2" to ToolConfirmation(confirmed = false),
            ),
        )

      val responseEvent = checkNotNull(merged)
      assertThat(observed)
        .containsExactly("start:tool_a:true", "end:tool_a", "start:tool_b:false", "end:tool_b")
        .inOrder()
      assertThat(responseEvent.functionResponses().map { it.id })
        .containsExactly("call_1", "call_2")
        .inOrder()
    }

  @Test
  fun getEvents_currentBranch_includesUserEventOnSubBranch() = runBlocking {
    val userOnChild = userEventOn("agent_1.child")

    assertEquals(listOf(userOnChild), contextOn("agent_1", userOnChild).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_excludesAgentEventOnSubBranch() = runBlocking {
    // Asymmetric with the user case on purpose: descendants' internal events stay hidden.
    val agentOnChild = agentEventOn("agent_1.child")

    assertEquals(emptyList<Event>(), contextOn("agent_1", agentOnChild).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_excludesSiblingBranch() = runBlocking {
    val userOnSibling = userEventOn("agent_2")

    assertEquals(emptyList<Event>(), contextOn("agent_1", userOnSibling).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_emptyBranchDoesNotMatchBranchedEvents() = runBlocking {
    // An empty string is a real branch value, not a synonym for "match everything".
    val userOnBranch = userEventOn("agent_1")

    assertEquals(emptyList<Event>(), contextOn("", userOnBranch).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_noBranchMatchesEveryUserEventButNotAgentEvents() = runBlocking {
    val userElsewhere = userEventOn("agent_2.child")
    val agentElsewhere = agentEventOn("agent_2.child")

    assertEquals(
      listOf(userElsewhere),
      contextOn(null, userElsewhere, agentElsewhere).currentBranchEvents(),
    )
  }

  @Test
  fun getEvents_currentBranch_keepsUserResponseToCallInSubtree() = runBlocking {
    val callOnChild = callEventOn("agent_1.child", "fc_1")
    val reply = userResponseEventOn("agent_1.child", "fc_1")

    assertEquals(listOf(reply), contextOn("agent_1", callOnChild, reply).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_keepsUserResponseOnThisBranchToSubBranchCall() = runBlocking {
    // Python's own input: the reply sits here, so only the cross-check can admit it.
    val callOnChild = callEventOn("agent_1.child", "fc_1")
    val reply = userResponseEventOn("agent_1", "fc_1")

    assertEquals(listOf(reply), contextOn("agent_1", callOnChild, reply).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_dropsUserResponseToCallElsewhere() = runBlocking {
    // Sitting on this branch is not enough: the reply answers a parallel tree's call.
    val callElsewhere = callEventOn("agent_2", "fc_1")
    val reply = userResponseEventOn("agent_1", "fc_1")

    assertEquals(
      emptyList<Event>(),
      contextOn("agent_1", callElsewhere, reply).currentBranchEvents(),
    )
  }

  @Test
  fun getEvents_currentBranch_dropsUserResponseToLookalikeBranchCall() = runBlocking {
    // "agent_10" shares a prefix with "agent_1" but is not a sub-branch of it.
    val callOnLookalike = callEventOn("agent_10", "fc_1")
    val reply = userResponseEventOn("agent_1", "fc_1")

    assertEquals(
      emptyList<Event>(),
      contextOn("agent_1", callOnLookalike, reply).currentBranchEvents(),
    )
  }

  @Test
  fun getEvents_currentBranch_judgesEachReplyAgainstItsOwnCall() = runBlocking {
    val callHere = callEventOn("agent_1", "fc_here")
    val callOnChild = callEventOn("agent_1.child", "fc_child")
    val callElsewhere = callEventOn("agent_2", "fc_far")
    val replyHere = userResponseEventOn("agent_1", "fc_here")
    val replyFar = userResponseEventOn("agent_1", "fc_far")
    val replyChild = userResponseEventOn("agent_1", "fc_child")

    val context =
      contextOn("agent_1", callHere, callOnChild, callElsewhere, replyHere, replyFar, replyChild)

    // callHere matches exactly so it survives; the sub-branch calls do not, but their replies do.
    assertEquals(listOf(callHere, replyHere, replyChild), context.currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_keepsUserResponseOnAncestorBranchToCallHere() = runBlocking {
    // A reply answering calls here and above sits on their common branch, above this one.
    val callHere = callEventOn("outer.helper@c1", "fc_1")
    val reply = userResponseEventOn("outer", "fc_1")

    assertEquals(
      listOf(callHere, reply),
      contextOn("outer.helper@c1", callHere, reply).currentBranchEvents(),
    )
  }

  @Test
  fun getEvents_currentBranch_dropsUserResponseOnAncestorBranchToCallThere() = runBlocking {
    val callAbove = callEventOn("outer", "fc_1")
    val reply = userResponseEventOn("outer", "fc_1")

    assertEquals(
      emptyList<Event>(),
      contextOn("outer.helper@c1", callAbove, reply).currentBranchEvents(),
    )
  }

  @Test
  fun getEvents_currentBranch_dropsUserResponseToCallHereFromSiblingOrLookalike() = runBlocking {
    // Only an ancestor's branch may carry an answer here; a sibling or a name prefix may not.
    val callHere = callEventOn("outer.helper@c1", "fc_1")
    for (replyBranch in listOf("outer.other@c2", "out")) {
      val reply = userResponseEventOn(replyBranch, "fc_1")

      assertEquals(
        replyBranch,
        listOf(callHere),
        contextOn("outer.helper@c1", callHere, reply).currentBranchEvents(),
      )
    }
  }

  @Test
  fun toolCallsWithAnswersBelow_countsOnlyLaterAnswersInThisInvocation() = runBlocking {
    // Call ids can repeat, so only a later answer in this invocation resumes a tool below.
    val earlier = callEventOn("outer.helper@c0", "fc_1").copy(invocationId = "inv-0")
    val calls = listOf("c1", "c2").map { callEventOn("outer.helper@$it", "fc_1") }
    val context =
      contextOn("outer", earlier, calls[0], userResponseEventOn("outer", "fc_1"), calls[1])

    assertEquals(setOf("c1"), context.toolCallsWithAnswersBelow(setOf("fc_1")))
  }

  @Test
  fun hasUnansweredPausedCall_judgesEachCallByTheAnswersAfterIt() = runBlocking {
    // The helper's call c1 paused on a1 beside its parent's `lr`. Neither an earlier invocation's
    // open call nor an earlier answer for a reused id decides whether the parent still waits.
    fun pause(vararg ids: String): Event {
      val parts =
        (ids.toList() + "lr").map { Part(functionCall = FunctionCall(id = it, name = "t")) }
      return callEventOn("outer", "lr")
        .copy(content = Content(parts = parts), longRunningToolIds = setOf("lr"))
    }
    fun answers(vararg ids: String) = ids.map { userResponseEventOn("outer", it) }.toTypedArray()
    val approval = callEventOn("outer.helper@c1", "a1").copy(longRunningToolIds = setOf("a1"))
    val stale =
      callEventOn("outer.helper@c1", "a0")
        .copy(invocationId = "inv-0", longRunningToolIds = setOf("a0"))
    val resumable = ResumabilityConfig(isResumable = true)
    suspend fun waiting(vararg events: Event) =
      contextOn("outer", *events).copy(resumabilityConfig = resumable).hasUnansweredPausedCall()

    assertFalse("stale call", waiting(stale, pause("c1"), approval, *answers("a1", "lr")))
    assertTrue(
      "earlier a1",
      waiting(callEventOn("outer", "a1"), *answers("a1"), pause("c1"), approval, *answers("lr")),
    )
    val reusedC1 = arrayOf(callEventOn("outer", "c1"), *answers("c1"))
    assertFalse("reused c1", waiting(*reusedC1, pause("c2", "c1"), approval, *answers("a1", "lr")))
    // The helper finished, so its sibling r1 still needs an answer.
    assertTrue("finished helper", waiting(pause("c1", "r1"), approval, *answers("a1", "c1", "lr")))
  }

  @Test
  fun getEvents_currentBranch_dropsAncestorReplyFromBeforeTheCallHere() = runBlocking {
    // The reply answered an earlier call above, whose id the call here reuses.
    val callHere = callEventOn("outer.helper@c1", "fc_1")
    val earlier = arrayOf(callEventOn("outer", "fc_1"), userResponseEventOn("outer", "fc_1"))

    assertEquals(
      listOf(callHere),
      contextOn("outer.helper@c1", *earlier, callHere).currentBranchEvents(),
    )
  }

  @Test
  fun getEvents_currentBranch_emptyBranchAndDotPrefixedEvent_isExcluded() = runBlocking {
    // Pins the empty-branch guard: without it the prefix test would admit a dot-prefixed branch.
    val dotPrefixed = userEventOn(".x")

    assertEquals(emptyList<Event>(), contextOn("", dotPrefixed).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_excludesRootAgentEventWhenOnSubBranch() = runBlocking {
    // The narrowing direction: the old rule admitted a null branch, the new one demands equality.
    val rootAgentEvent = agentEventOn(null)

    assertEquals(emptyList<Event>(), contextOn("agent_1", rootAgentEvent).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_includesRootUserEventWhenOnSubBranch() = runBlocking {
    // The user twin of the case above: a null-branch user event still matches.
    val rootUserEvent = userEventOn(null)

    assertEquals(listOf(rootUserEvent), contextOn("agent_1", rootUserEvent).currentBranchEvents())
  }

  @Test
  fun getEvents_currentBranch_dropsUserResponseToUnbranchedCall() = runBlocking {
    // A root-level call contributes no id, so a reply answering only it is dropped.
    val rootCall = callEventOn(null, "fc_1")
    val reply = userResponseEventOn("agent_1", "fc_1")

    assertEquals(emptyList<Event>(), contextOn("agent_1", rootCall, reply).currentBranchEvents())
  }

  @Test
  fun getEvents_currentInvocationAndBranch_appliesBothFilters() = runBlocking {
    // The id set stays derived from the unfiltered session, so an older call still admits its
    // reply.
    val callOnChild = callEventOn("agent_1.child", "fc_1").copy(invocationId = "inv-other")
    val replyThisInvocation = userResponseEventOn("agent_1.child", "fc_1")
    val userOtherInvocation = userEventOn("agent_1").copy(invocationId = "inv-other")

    val context = contextOn("agent_1", callOnChild, replyThisInvocation, userOtherInvocation)

    assertEquals(
      listOf(replyThisInvocation),
      context.getEvents(currentInvocation = true, currentBranch = true),
    )
  }

  private suspend fun InvocationContext.currentBranchEvents(): List<Event> =
    getEvents(currentInvocation = false, currentBranch = true)

  private fun contextOn(branch: String?, vararg events: Event): InvocationContext {
    val session = testSession()
    events.forEach { session.events.add(it) }
    // Matches the invocationId the event helpers stamp, so currentInvocation = true is meaningful.
    return testInvocationContext(session = session, branch = branch, invocationId = "inv-1")
  }

  private fun userEventOn(branch: String?): Event =
    Event(invocationId = "inv-1", author = Role.USER, branch = branch)

  private fun agentEventOn(branch: String?): Event =
    Event(invocationId = "inv-1", author = "some_agent", branch = branch)

  private fun callEventOn(branch: String?, callId: String): Event =
    Event(
      invocationId = "inv-1",
      author = "some_agent",
      branch = branch,
      content = Content(parts = listOf(Part(functionCall = FunctionCall(id = callId, name = "t")))),
    )

  private fun userResponseEventOn(branch: String?, callId: String): Event =
    Event(
      invocationId = "inv-1",
      author = Role.USER,
      branch = branch,
      content =
        Content(
          parts =
            listOf(
              Part(
                functionResponse = FunctionResponse(id = callId, name = "t", response = emptyMap())
              )
            )
        ),
    )

  @Test
  fun construct_positionalArguments_keepTheReleasedParameterOrder() {
    // Arrange
    val session = testSession()
    val agent = DummyAgent(name = "root")
    val runConfig = RunConfig(maxLlmCalls = 3)

    // Act: positional calls written against the released API, where `branch` is fourth.
    val context = InvocationContext(session, runConfig, agent, "root.child", "inv-1")
    val (contextSession, contextRunConfig, contextAgent, branch, invocationId) = context
    val copied = context.copy(session, runConfig, agent, "root.other")

    // Assert
    assertEquals(session, contextSession)
    assertEquals(runConfig, contextRunConfig)
    assertEquals(agent, contextAgent)
    assertEquals("root.child", branch)
    assertEquals("inv-1", invocationId)
    assertNull(context.node)
    assertEquals("root.other", copied.branch)
    assertEquals("inv-1", copied.invocationId)
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun withToolCallRun_keepsTheLiveRunAndSharesRunState() {
    val context = testInvocationContext()
    LiveRequestQueue().use { queue ->
      val liveRun = context.openLiveRun(queue)
      val run = ToolCallRun(cutoffEventId = null, callerPath = null, outer = null)

      val copy = context.withToolCallRun(run)
      copy.frameworkData.cancelledNodePaths["wf@1/target@1"] = Unit
      val first = context.frameworkData.nextTopLevelRunId("", "agent")
      val second = copy.frameworkData.nextTopLevelRunId("", "agent")

      assertSame(run, copy.frameworkData.toolCallRun)
      assertSame(liveRun, copy.liveRun)
      assertTrue("wf@1/target@1" in context.frameworkData.cancelledNodePaths)
      assertEquals(listOf("1", "2"), listOf(first, second))
    }
  }

  @Test
  fun withoutLiveRun_sharesCancelledNodesAndTopLevelRunIds() {
    val data = ContextFrameworkData()
    val copy = data.withoutLiveRun()

    copy.cancelledNodePaths["wf@1/target@1"] = Unit
    val first = data.nextTopLevelRunId("", "agent")
    val second = copy.nextTopLevelRunId("", "agent")

    assertTrue("wf@1/target@1" in data.cancelledNodePaths)
    assertEquals(listOf("1", "2"), listOf(first, second))
  }

  @Test
  fun executeSingleFunctionCall_toolReturnsAMediaPart_sendsItAsAPartWithAnEmptyResponse(): Unit =
    runBlocking {
      val answer = answerOfToolReturning(chart)

      assertThat(answer.parts).containsExactly(chartMedia)
      assertThat(answer.response).isEmpty()
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsMediaBesideData_keepsTheDataInTheResponse(): Unit =
    runBlocking {
      val answer = answerOfToolReturning(mapOf("chart" to chart, "summary" to "up 3%"))

      assertThat(answer.parts).containsExactly(chartMedia)
      assertThat(answer.response).containsExactly("summary", "up 3%")
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsAListOfMedia_sendsEachAsAPart(): Unit = runBlocking {
    val answer = answerOfToolReturning(listOf(chart, photo, "two charts"))

    assertThat(answer.parts).containsExactly(chartMedia, photoMedia).inOrder()
    assertThat(answer.response).containsExactly(BaseTool.RESULT_KEY, listOf("two charts"))
  }

  @Test
  fun executeSingleFunctionCall_toolReturnsAFileReference_sendsItAsAPart(): Unit = runBlocking {
    val file = FileData(mimeType = "image/png", fileUri = "gs://bucket/chart.png")

    val answer = answerOfToolReturning(Part(fileData = file))

    assertThat(answer.parts)
      .containsExactly(
        FunctionResponsePart(
          fileData =
            FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://bucket/chart.png")
        )
      )
    assertThat(answer.response).isEmpty()
  }

  @Test
  fun executeSingleFunctionCall_toolReturnsMediaWithoutAMimeType_leavesItInTheResponse(): Unit =
    runBlocking {
      val untyped = Part(fileData = FileData(fileUri = "gs://bucket/chart"))
      val untypedBytes = Part(inlineData = Blob(mimeType = "", data = byteArrayOf(9)))

      val answer = answerOfToolReturning(listOf(untyped, untypedBytes, chart))

      // The model could not tell how to read them, so only the typed part moves.
      assertThat(answer.parts).containsExactly(chartMedia)
      assertThat(answer.response)
        .containsExactly(BaseTool.RESULT_KEY, listOf(untyped, untypedBytes))
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsMediaInAListUnderAKey_dropsTheEmptiedList(): Unit =
    runBlocking {
      val result = mapOf("images" to listOf(chart, photo), "summary" to "two charts")

      val answer = answerOfToolReturning(result)

      assertThat(answer.parts).containsExactly(chartMedia, photoMedia).inOrder()
      assertThat(answer.response).containsExactly("summary", "two charts")
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsMediaBuriedTooDeep_leavesItInTheResponse(): Unit =
    runBlocking {
      val report = mapOf("charts" to mapOf("first" to chart))

      val answer = answerOfToolReturning(mapOf("photo" to photo, "report" to report))

      assertThat(answer.parts).containsExactly(photoMedia)
      assertThat(answer.response).containsExactly("report", report)
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsAListOfMediaInAList_sendsEachAsAPart(): Unit =
    runBlocking {
      val answer = answerOfToolReturning(listOf(listOf(chart, photo), "x"))

      assertThat(answer.parts).containsExactly(chartMedia, photoMedia).inOrder()
      assertThat(answer.response).containsExactly(BaseTool.RESULT_KEY, listOf("x"))
    }

  @Test
  fun executeSingleFunctionCall_toolReturnsAMapHoldingOnlyResult_searchesItsValueOneLevelDeeper():
    Unit = runBlocking {
    val result = mapOf(BaseTool.RESULT_KEY to mapOf("report" to mapOf("chart" to chart)))

    val answer = answerOfToolReturning(result)

    // Searched as if its value were returned, so one level deeper than an ordinary map.
    assertThat(answer.parts).containsExactly(chartMedia)
    assertThat(answer.response).isEmpty()
  }

  @Test
  fun executeSingleFunctionCall_afterToolCallbackRewritesAListOfMediaInAList_sendsTheNewMedia():
    Unit = runBlocking {
    var seen: Any? = null
    val rewrite = AfterToolCallback { _, _, _, result ->
      seen = result[BaseTool.RESULT_KEY]
      mapOf(BaseTool.RESULT_KEY to listOf(listOf(photo), "rewritten"))
    }
    val agent =
      LlmAgent(name = "agent", model = DummyModel("model"), afterToolCallbacks = listOf(rewrite))

    val answer = answerOfToolReturning(listOf(listOf(chart), "x"), agent)

    // The callback gets the media still in place, under the key a list result is wrapped in.
    assertThat(seen).isEqualTo(listOf(listOf(chart), "x"))
    assertThat(answer.parts).containsExactly(photoMedia)
    assertThat(answer.response).containsExactly(BaseTool.RESULT_KEY, listOf("rewritten"))
  }

  @Test
  fun executeSingleFunctionCall_unknownToolName_errorCallbackRecoversWithMedia_sendsItAsAPart():
    Unit = runBlocking {
    val recover = OnToolErrorCallback { _, _, _, _ ->
      CallbackChoice.Break(mapOf("chart" to chart))
    }

    val answer = checkNotNull(executeUnknownTool(emptyMap(), recover)).functionResponses().single()

    assertThat(answer.parts).containsExactly(chartMedia)
    assertThat(answer.response).isEmpty()
  }

  @Test
  fun executeSingleFunctionCall_toolReturnsAFunctionResponseWithParts_sendsThemBeforeItsMedia():
    Unit = runBlocking {
    val own =
      FunctionResponsePart(
        fileData = FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://b/a")
      )
    val returned =
      FunctionResponse(name = "other", response = mapOf("chart" to chart), parts = listOf(own))

    val answer = answerOfToolReturning(returned)

    assertThat(answer.parts).containsExactly(own, chartMedia).inOrder()
    assertThat(answer.response).isEmpty()
  }

  /** The function response to a call to a tool returning [result], run by [agent]. */
  private suspend fun answerOfToolReturning(
    result: Any,
    agent: LlmAgent = LlmAgent(name = "agent", model = DummyModel("model")),
  ): FunctionResponse {
    val tool = DummyTool(name = "render") { _, _ -> result }
    val event =
      testInvocationContext(agent = agent)
        .executeSingleFunctionCall(
          FunctionCall(name = "render", id = "c1"),
          mapOf("render" to tool),
        )
    return checkNotNull(event).functionResponses().single()
  }

  private companion object {
    val chart = Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, 3)))
    val photo = Part(inlineData = Blob(mimeType = "image/jpeg", data = byteArrayOf(4)))
    val chartMedia =
      FunctionResponsePart(
        inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))
      )
    val photoMedia =
      FunctionResponsePart(
        inlineData = FunctionResponseBlob(mimeType = "image/jpeg", data = byteArrayOf(4))
      )
  }
}
