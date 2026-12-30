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
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.ResumableEvents.END_OF_AGENT
import com.google.adk.kt.testing.TRANSFER_TO_AGENT_RESPONSE_PART
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.simplifyResumableEvents
import com.google.adk.kt.testing.transferToAgentCallPart
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

/**
 * Tests that a resumable [LlmAgent] resumes from the correct point given a context pre-populated
 * with a previous invocation's events and agent states. Ported from Python ADK 1.x
 * `v1/tests/unittests/agents/test_resumable_llm_agent.py`.
 *
 * Each test builds an [InvocationContext] holding the prior events, seeds the agent state(s) (the
 * checkpoint a real run would have persisted), then calls `agent.runAsync(context)` directly and
 * asserts the resumed event stream via [simplifyResumableEvents].
 */
class ResumableLlmAgentTest {

  @Test
  fun resumeFromTransferCall_runsTransferredSubAgent() = runTest {
    val subAgent1 = llmAgent("sub_agent_1", "response from sub_agent_1")
    val rootAgent = llmAgent("root_agent", "response from root", subAgents = listOf(subAgent1))
    val ctx =
      resumableContext(
        rootAgent,
        listOf(modelEvent("root_agent", transferToAgentCallPart("sub_agent_1"))),
      )
    ctx.agentStates["root_agent"] = baseAgentState()

    assertEquals(
      listOf(
        "root_agent" to TRANSFER_TO_AGENT_RESPONSE_PART,
        "root_agent" to END_OF_AGENT,
        "sub_agent_1" to "response from sub_agent_1",
        "sub_agent_1" to END_OF_AGENT,
      ),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @Test
  fun resumeFromTransferResponse_runsTransferredSubAgent() = runTest {
    val subAgent1 = llmAgent("sub_agent_1", "response from sub_agent_1")
    val rootAgent = llmAgent("root_agent", "response from root", subAgents = listOf(subAgent1))
    val ctx =
      resumableContext(
        rootAgent,
        listOf(
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content = modelMessage(TRANSFER_TO_AGENT_RESPONSE_PART),
            actions = EventActions(transferToAgent = "sub_agent_1"),
          )
        ),
      )
    ctx.agentStates["root_agent"] = baseAgentState()

    assertEquals(
      listOf(
        "sub_agent_1" to "response from sub_agent_1",
        "sub_agent_1" to END_OF_AGENT,
        "root_agent" to END_OF_AGENT,
      ),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun resumeFromTransferResponse_inWorkflowNode_readsAndEndsNodePathState() = runBlocking {
    val subAgent1 = llmAgent("sub_agent_1", "response from sub_agent_1")
    val rootAgent = llmAgent("root_agent", "response from root", subAgents = listOf(subAgent1))
    val base =
      resumableContext(
        rootAgent,
        listOf(
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content = modelMessage(TRANSFER_TO_AGENT_RESPONSE_PART),
            actions = EventActions(transferToAgent = "sub_agent_1"),
          )
        ),
      )
    val ctx = base.copy(frameworkData = base.frameworkData.copy(nodePath = "wf@1/root_agent@1"))
    ctx.agentStates["wf@1/root_agent@1"] = baseAgentState()

    assertEquals(
      listOf(
        "sub_agent_1" to "response from sub_agent_1",
        "sub_agent_1" to END_OF_AGENT,
        "root_agent" to END_OF_AGENT,
      ),
      resumeAndSimplify(rootAgent, ctx),
    )
    assertEquals(true, ctx.endOfAgents["wf@1/root_agent@1"])
    assertNull(ctx.endOfAgents["root_agent"])
  }

  @Test
  fun resumeFromTransfer_toPeerAgent_runsTransferredPeer() = runTest {
    val rootAgent =
      llmAgent(
        "root_agent",
        "response from root",
        subAgents =
          listOf(
            llmAgent("agent_a", "response from agent_a"),
            llmAgent("agent_b", "response from agent_b"),
          ),
      )
    // agent_a transferred to its peer agent_b (not a descendant), then the invocation paused.
    val agentA = checkNotNull(rootAgent.findAgent("agent_a"))
    val ctx =
      resumableContext(
        agentA,
        listOf(
          Event(
            author = "agent_a",
            invocationId = INVOCATION_ID,
            content = modelMessage(TRANSFER_TO_AGENT_RESPONSE_PART),
            actions = EventActions(transferToAgent = "agent_b"),
          )
        ),
      )
    ctx.agentStates["agent_a"] = baseAgentState()

    assertEquals(
      listOf(
        "agent_b" to "response from agent_b",
        "agent_b" to END_OF_AGENT,
        "agent_a" to END_OF_AGENT,
      ),
      resumeAndSimplify(agentA, ctx),
    )
  }

  @Test
  fun resumeFromModelResponse_noTransfer_continuesRootAgent() = runTest {
    val rootAgent = llmAgent("root_agent", "second response from root")
    val ctx =
      resumableContext(
        rootAgent,
        listOf(modelEvent("root_agent", Part(text = "initial response from root"))),
      )
    ctx.agentStates["root_agent"] = baseAgentState()

    assertEquals(
      listOf("root_agent" to "second response from root", "root_agent" to END_OF_AGENT),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @Test
  fun resumeFromToolCall_executesToolThenContinues() = runTest {
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model = sequentialModel("root", "response after tool call"),
        tools = listOf(someTool()),
      )
    val ctx =
      resumableContext(rootAgent, listOf(modelEvent("root_agent", toolCallPart("some_tool"))))
    ctx.agentStates["root_agent"] = baseAgentState()

    assertEquals(
      listOf(
        "root_agent" to toolResponsePart("some_tool"),
        "root_agent" to "response after tool call",
        "root_agent" to END_OF_AGENT,
      ),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @Test
  fun resumeAfterToolResponse_continuesRootAgent() = runTest {
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model = sequentialModel("root", "response after tool call"),
        tools = listOf(someTool()),
      )
    val ctx =
      resumableContext(
        rootAgent,
        listOf(
          modelEvent("root_agent", toolCallPart("some_tool")),
          modelEvent("root_agent", toolResponsePartWithId("some_tool")),
        ),
      )
    ctx.agentStates["root_agent"] = baseAgentState()

    assertEquals(
      listOf("root_agent" to "response after tool call", "root_agent" to END_OF_AGENT),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @Test
  fun resumeRootAgent_onUserProvidedFunctionResponseToRootTool() = runTest {
    val subAgent1 =
      LlmAgent(
        name = "sub_agent_1",
        model = sequentialModel("sub", "response from sub_agent_1 after tool call"),
        tools = listOf(someTool("sub_agent_tool")),
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model = sequentialModel("root", "response from root after tool call"),
        subAgents = listOf(subAgent1),
        tools = listOf(someTool()),
      )
    val ctx =
      resumableContext(
        rootAgent,
        listOf(
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            actions = EventActions(transferToAgent = "sub_agent_1"),
          ),
          modelEvent("root_agent", transferToAgentCallPart("sub_agent_1")),
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content = modelMessage(TRANSFER_TO_AGENT_RESPONSE_PART),
            actions = EventActions(transferToAgent = "sub_agent_1"),
          ),
          modelEvent("root_agent", toolCallPart("some_tool")),
          modelEvent("sub_agent_1", toolCallPart("sub_agent_tool")),
          Event(
            author = Role.USER,
            invocationId = INVOCATION_ID,
            content = userMessage(toolResponsePartWithId("some_tool")),
          ),
        ),
      )
    ctx.agentStates["root_agent"] = baseAgentState()
    ctx.agentStates["sub_agent_1"] = baseAgentState()

    assertEquals(
      listOf("root_agent" to "response from root after tool call", "root_agent" to END_OF_AGENT),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @Test
  fun resumeSubAgent_onUserProvidedFunctionResponseToSubAgentTool() = runTest {
    val subAgent1 =
      LlmAgent(
        name = "sub_agent_1",
        model = sequentialModel("sub", "response from sub_agent_1 after tool call"),
        tools = listOf(someTool("sub_agent_tool")),
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model = sequentialModel("root", "response from root after tool call"),
        subAgents = listOf(subAgent1),
      )
    val ctx =
      resumableContext(
        rootAgent,
        listOf(
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            actions = EventActions(transferToAgent = "sub_agent_1"),
          ),
          modelEvent("root_agent", transferToAgentCallPart("sub_agent_1")),
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content = modelMessage(TRANSFER_TO_AGENT_RESPONSE_PART),
            actions = EventActions(transferToAgent = "sub_agent_1"),
          ),
          modelEvent("sub_agent_1", toolCallPart("sub_agent_tool")),
          Event(
            author = Role.USER,
            invocationId = INVOCATION_ID,
            content = userMessage(toolResponsePartWithId("sub_agent_tool")),
          ),
        ),
      )
    ctx.agentStates["root_agent"] = baseAgentState()
    ctx.agentStates["sub_agent_1"] = baseAgentState()

    assertEquals(
      listOf(
        "sub_agent_1" to "response from sub_agent_1 after tool call",
        "sub_agent_1" to END_OF_AGENT,
        "root_agent" to END_OF_AGENT,
      ),
      resumeAndSimplify(rootAgent, ctx),
    )
  }

  @Test
  fun resumeFromTransferResponse_subAgentRePauses_doesNotEndRootAgent() = runTest {
    // When a resumed sub-agent re-pauses on an unanswered long-running call, the root agent must
    // not emit end-of-agent so a subsequent turn can resume the pause.
    val subAgent1 =
      LlmAgent(
        name = "sub_agent_1",
        model =
          DummyModel.createSequential(
            "sub",
            listOf(modelFunctionCallResponse("long_tool", id = "long_tool_id")),
          ),
        tools = listOf(longRunningTool("long_tool")),
      )
    val rootAgent = llmAgent("root_agent", "response from root", subAgents = listOf(subAgent1))
    val ctx =
      resumableContext(
        rootAgent,
        listOf(
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content = modelMessage(TRANSFER_TO_AGENT_RESPONSE_PART),
            actions = EventActions(transferToAgent = "sub_agent_1"),
          )
        ),
      )
    ctx.agentStates["root_agent"] = baseAgentState()

    val simplified = resumeAndSimplify(rootAgent, ctx)

    // Neither agent ends while the resumed sub-agent remains paused.
    assertFalse(
      simplified.contains("root_agent" to END_OF_AGENT),
      "root_agent must not end while the resumed sub-agent re-paused: $simplified",
    )
    assertFalse(
      simplified.contains("sub_agent_1" to END_OF_AGENT),
      "sub_agent_1 re-paused, so it must not end: $simplified",
    )
  }

  @Test
  fun resumePausedOnTwoLongRunningCalls_onlyOneAnswered_doesNotReinvokeModel() = runTest {
    // Partially answering parallel long-running calls must not re-invoke the model. The extra
    // history pushes the pause event beyond the latest two events, ensuring
    // hasUnansweredPausedCall scans full branch history.
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model = sequentialModel("root", "summary after tools"),
        tools = listOf(longRunningTool("tool_one"), longRunningTool("tool_two")),
      )
    val ctx =
      resumableContext(
        rootAgent,
        listOf(
          // The pause point: a single model event that requested two long-running calls.
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content =
              modelMessage(
                Part(
                  functionCall =
                    FunctionCall(name = "tool_one", args = emptyMap(), id = "tool_one_id")
                ),
                Part(
                  functionCall =
                    FunctionCall(name = "tool_two", args = emptyMap(), id = "tool_two_id")
                ),
              ),
            longRunningToolIds = setOf("tool_one_id", "tool_two_id"),
          ),
          // A placeholder response for tool_one (tool_two is still deferred).
          Event(
            author = "root_agent",
            invocationId = INVOCATION_ID,
            content =
              userFunctionResponse(
                name = "tool_one",
                id = "tool_one_id",
                response = mapOf("status" to "pending"),
              ),
          ),
          // The resume answers tool_one only; tool_two remains unanswered.
          Event(
            author = Role.USER,
            invocationId = INVOCATION_ID,
            content =
              userFunctionResponse(
                name = "tool_one",
                id = "tool_one_id",
                response = mapOf("result" to "ok"),
              ),
          ),
        ),
      )
    ctx.agentStates["root_agent"] = baseAgentState()

    val simplified = resumeAndSimplify(rootAgent, ctx)

    // The model must not be re-invoked while a paused call is unanswered (no post-tool summary).
    assertFalse(
      simplified.any { it.second == "summary after tools" },
      "the model must not be re-invoked while a paused call is unanswered: $simplified",
    )
  }

  // -- Helpers -----------------------------------------------------------------------------------

  private companion object {
    const val INVOCATION_ID = "test_invocation"

    fun llmAgent(
      name: String,
      vararg textResponses: String,
      subAgents: List<BaseAgent> = emptyList(),
    ): LlmAgent =
      LlmAgent(name = name, model = sequentialModel(name, *textResponses), subAgents = subAgents)

    fun sequentialModel(tag: String, vararg textResponses: String): DummyModel =
      DummyModel.createSequential(
        "model-$tag",
        textResponses.map { LlmResponse(content = modelMessage(it)) },
      )

    /** A regular (non-long-running) tool returning `{"result": "ok"}`. */
    fun someTool(name: String = "some_tool"): DummyTool =
      DummyTool(name = name, onRun = { _, _ -> mapOf("result" to "ok") })

    /**
     * A long-running tool that returns `Unit` ("no response yet"), so its function-response event
     * is suppressed and the invocation pauses on the function-call event alone.
     */
    fun longRunningTool(name: String): DummyTool =
      DummyTool(name = name, isLongRunning = true, onRun = { _, _ -> Unit })

    fun baseAgentState(): TypedData.MapValue = TypedData.MapValue(emptyMap())

    fun modelEvent(author: String, part: Part): Event =
      Event(author = author, invocationId = INVOCATION_ID, content = modelMessage(part))

    /** A function call part with the conventional `<tool>_id` id. */
    fun toolCallPart(toolName: String): Part =
      Part(functionCall = FunctionCall(name = toolName, args = emptyMap(), id = "${toolName}_id"))

    /** The simplified (id-stripped) function response part used in expectations. */
    fun toolResponsePart(toolName: String): Part =
      Part(functionResponse = FunctionResponse(name = toolName, response = mapOf("result" to "ok")))

    /** A function response part carrying the matching `<tool>_id` id, for building past events. */
    fun toolResponsePartWithId(toolName: String): Part =
      Part(
        functionResponse =
          FunctionResponse(
            name = toolName,
            id = "${toolName}_id",
            response = mapOf("result" to "ok"),
          )
      )

    suspend fun resumableContext(agent: BaseAgent, pastEvents: List<Event>): InvocationContext {
      val sessionService = InMemorySessionService()
      val key = SessionKey("test_app", "test_user", "test_session")
      val session = sessionService.createSession(key)
      for (event in pastEvents) {
        val unused = sessionService.appendEvent(session, event)
      }
      return InvocationContext(
        // `appendEvent` updates the passed `session` object (see SessionService.appendEvent), so it
        // already reflects the past events -- no need to re-fetch via getSession.
        session = session,
        runConfig = null,
        agent = agent,
        invocationId = INVOCATION_ID,
        sessionService = sessionService,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
    }

    suspend fun resumeAndSimplify(
      agent: BaseAgent,
      context: InvocationContext,
    ): List<Pair<String, Any>> {
      val sessionService =
        checkNotNull(context.sessionService) { "test InvocationContext must have a sessionService" }
      val events = mutableListOf<Event>()
      agent.runAsync(context).collect { event ->
        val unused = sessionService.appendEvent(context.session, event)
        events.add(event)
      }
      return simplifyResumableEvents(events)
    }
  }
}
