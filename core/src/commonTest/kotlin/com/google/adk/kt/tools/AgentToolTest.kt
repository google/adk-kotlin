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

package com.google.adk.kt.tools

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.agents.ToolExecutionMode
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.ArtifactVersion
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.simplifyEvents
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testToolContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Language
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class AgentToolTest {

  @Test
  fun declaration_withInputSchema_buildsCorrectParameters() {
    val inputSchema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("query" to Schema(type = Type.STRING)),
        required = listOf("query"),
      )
    val agent =
      LlmAgent(name = "inner-agent", model = DummyModel("test"), inputSchema = inputSchema)
    val tool = AgentTool(agent)

    val declaration = tool.declaration()

    assertNotNull(declaration)
    assertEquals("inner-agent", declaration.name)
    assertEquals(inputSchema, declaration.parameters)
  }

  @Test
  fun declaration_withoutInputSchema_fallsBackToRequest() {
    val agent = LlmAgent(name = "inner-agent", model = DummyModel("test"))
    val tool = AgentTool(agent)

    val declaration = tool.declaration()

    assertNotNull(declaration)
    assertEquals("inner-agent", declaration.name)
    val parameters = declaration.parameters
    assertNotNull(parameters)
    assertEquals(Type.OBJECT, parameters.type)
    assertEquals(1, parameters.properties?.size)
    assertEquals(Type.STRING, parameters.properties?.get("request")?.type)
  }

  @Test
  fun run_executesInnerAgent_returnsResult() = runTest {
    val responseContent = modelMessage("Response from inner agent")
    val model = DummyModel("test") { flowOf(LlmResponse(content = responseContent)) }
    val agent = LlmAgent(name = "inner-agent", model = model)
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    val result = tool.run(context, mapOf("request" to "Hello"))

    assertEquals("Response from inner agent", result)
  }

  @Test
  fun run_agentEndsWithErrorEvent_returnsErrorMessage(): Unit = runBlocking {
    val result = runWithEvents(Event(author = "inner-agent", errorMessage = "Remote failed"))

    assertEquals("Remote failed", result)
  }

  @Test
  fun run_agentRecoversAfterErrorEvent_returnsItsText(): Unit = runBlocking {
    val result =
      runWithEvents(
        Event(author = "inner-agent", errorMessage = "Retrying"),
        Event(author = "inner-agent", content = modelMessage("Done")),
      )

    assertEquals("Done", result)
  }

  @Test
  fun run_agentFailsAfterParallelToolCalls_returnsErrorMessage(): Unit = runBlocking {
    val calls =
      modelParallelFunctionCallsResponse(
        FunctionCall(name = "tool_a", id = "call_a"),
        FunctionCall(name = "tool_b", id = "call_b"),
      )
    val result =
      runWithEvents(
        Event(author = "inner-agent", content = calls.content),
        Event(author = "inner-agent", errorMessage = "Model failed"),
      )

    assertEquals("Model failed", result)
  }

  @Test
  fun run_agentAnswersAfterErrorThenEmitsEventWithoutContent_returnsAnswer(): Unit = runBlocking {
    val result =
      runWithEvents(
        Event(author = "inner-agent", errorMessage = "Retrying"),
        Event(author = "inner-agent", content = modelMessage("Done")),
        // Like the state-only event an after-agent callback adds.
        Event(author = "inner-agent", actions = EventActions(stateDelta = mutableMapOf("k" to "v"))),
      )

    assertEquals("Done", result)
  }

  @Test
  fun run_agentChangesStateBeforeItsLastEvent_forwardsEveryChange(): Unit = runBlocking {
    val agent =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = {
          // Not stored, but ADK Python forwards its state changes too.
          emit(
            Event(
              author = "inner-agent",
              partial = true,
              actions = EventActions(stateDelta = mutableMapOf("draft" to 1)),
            )
          )
          emit(
            Event(
              author = "inner-agent",
              actions = EventActions(stateDelta = mutableMapOf("a" to 1, "b" to 1)),
            )
          )
          emit(
            Event(
              author = "inner-agent",
              actions = EventActions(stateDelta = mutableMapOf("b" to 2)),
            )
          )
          // Like a model's answer after its tool changed state: no state changes of its own.
          emit(Event(author = "inner-agent", content = modelMessage("Done")))
        },
      )
    val context = testToolContext(testInvocationContext(agent = agent))

    val result = AgentTool(agent).run(context, mapOf("request" to "Hello"))

    assertEquals("Done", result)
    assertEquals(
      mapOf<String, Any>("draft" to 1, "a" to 1, "b" to 2),
      context.actions.stateDelta.toMap(),
    )
  }

  @Test
  fun run_agentAnswersWithCodeExecutionOnly_returnsCodeAndOutput(): Unit = runBlocking {
    val result = runWithFinalParts(executableCodePart("print(2 ** 10)"), codeResultPart("1024\n"))

    assertEquals("print(2 ** 10)\n1024", result)
  }

  @Test
  fun run_agentAnswersWithTextAndCodeExecution_joinsThemInOrder(): Unit = runBlocking {
    val result =
      runWithFinalParts(
        Part(text = "Here is the answer:"),
        executableCodePart("print(2 ** 10)"),
        codeResultPart("1024\n"),
      )

    assertEquals("Here is the answer:\nprint(2 ** 10)\n1024", result)
  }

  @Test
  fun run_agentAnswersWithExecutableCodeOnly_returnsCode(): Unit = runBlocking {
    val result = runWithFinalParts(executableCodePart("print(\"hi\")"))

    assertEquals("print(\"hi\")", result)
  }

  @Test
  fun run_agentAnswersWithThoughtAndCodeOutput_skipsThought(): Unit = runBlocking {
    val result =
      runWithFinalParts(Part(text = "thinking out loud", thought = true), codeResultPart("42\n"))

    assertEquals("42", result)
  }

  @Test
  fun run_agentAnswersWithEmptyPartThenText_returnsText(): Unit = runBlocking {
    val emptyParts =
      listOf(
        Part(executableCode = ExecutableCode(code = "")),
        Part(codeExecutionResult = CodeExecutionResult(output = "")),
        Part(),
      )
    for (emptyPart in emptyParts) {
      assertEquals("after", runWithFinalParts(emptyPart, Part(text = "after")), "$emptyPart")
    }
  }

  @Test
  fun run_agentFailsAfterOnlyThoughts_returnsErrorMessage(): Unit = runBlocking {
    val result =
      runWithEvents(
        Event(author = "inner-agent", content = thoughtMessage("thinking")),
        Event(author = "inner-agent", errorMessage = "Remote failed"),
      )

    assertEquals("Remote failed", result)
  }

  @Test
  fun run_agentAnswersWithOnlyThoughts_returnsEmptyString(): Unit = runBlocking {
    val result = runWithEvents(Event(author = "inner-agent", content = thoughtMessage("thinking")))

    assertEquals("", result)
  }

  @Test
  fun run_wrappedTreeWithATaskAgent_runsTheTaskAndReturnsTheReply() = runBlocking {
    // Arrange: the wrapped coordinator delegates to a task agent, which needs the node path.
    val worker =
      LlmAgent(
        name = "worker",
        model =
          DummyModel.createSequential(
            "w",
            listOf(modelFunctionCallResponse("finish_task", mapOf("result" to "worked"))),
          ),
        description = "Does the work.",
        mode = AgentMode.TASK,
      )
    val coordinator =
      LlmAgent(
        name = "coordinator",
        model =
          DummyModel.createSequential(
            "c",
            listOf(
              modelFunctionCallResponse("worker", mapOf("request" to "do it")),
              LlmResponse(content = modelMessage("coordinator done")),
            ),
          ),
        subAgents = listOf(worker),
      )
    val tool = AgentTool(coordinator)
    val context = testToolContext(testInvocationContext(agent = coordinator))

    // Act
    val result = tool.run(context, mapOf("request" to "go"))

    // Assert
    assertEquals("coordinator done", result)
  }

  @Test
  fun run_wrappedClassicAgentRequiresConfirmation_returnsErrorAndClearsSkipSummarization(): Unit =
    runBlocking {
      // Ported from ADK Python's test_run_async_reports_error_when_llm_agent_requires_confirmation.
      var called = false
      val deleteItem =
        object : FunctionTool("delete_item", "Deletes items.", requiresConfirmation = true) {
          override fun declaration(): FunctionDeclaration? = null

          override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            called = true
            return mapOf("result" to "deleted ${args["item_id"]}")
          }
        }
      val inner =
        LlmAgent(
          name = "inner_agent",
          description = "Deletes items",
          model =
            DummyModel.createSequential(
              "inner_model",
              listOf(modelFunctionCallResponse("delete_item", mapOf("item_id" to "42"))),
            ),
          tools = listOf(deleteItem),
        )
      val root =
        LlmAgent(
          name = "root_agent",
          model =
            DummyModel.createSequential(
              "root_model",
              listOf(
                modelFunctionCallResponse("inner_agent", mapOf("request" to "delete 42")),
                LlmResponse(
                  content = modelMessage("Could not delete item because confirmation is required.")
                ),
              ),
            ),
          tools = listOf(AgentTool(inner, skipSummarization = true)),
        )
      val runner = InMemoryRunner(App(appName = "app", rootAgent = root))

      val events =
        runner.runAsync("user", "session", newMessage = userMessage("please delete 42")).toList()

      assertFalse(called)
      val response =
        events.flatMap { it.functionResponses() }.single { it.name == "inner_agent" }.response
      assertContains(
        response["result"].toString(),
        "Error: agent 'inner_agent' stopped waiting on unresolved long-running tool call(s)",
      )
      assertTrue(
        events.any {
          it.author == "root_agent" &&
            it.content?.text() == "Could not delete item because confirmation is required."
        }
      )
    }

  @Test
  fun run_wrappedAgentResolvesLongRunningCall_returnsAgentsReply(): Unit = runBlocking {
    // Arrange: a long-running tool that answers synchronously resolves its pending id.
    val immediateLro =
      DummyTool(name = "quick_lro", isLongRunning = true) { _, _ -> mapOf("ok" to true) }
    val inner =
      LlmAgent(
        name = "inner",
        model =
          DummyModel.createSequential(
            "m",
            listOf(
              modelFunctionCallResponse("quick_lro", emptyMap(), id = "lro_1"),
              LlmResponse(content = modelMessage("All finished.")),
            ),
          ),
        tools = listOf(immediateLro),
        mode = AgentMode.CHAT,
      )
    val tool = AgentTool(inner)
    val context = testToolContext(testInvocationContext(agent = inner))

    // Act
    val result = tool.run(context, mapOf("request" to "go"))

    // Assert
    assertEquals("All finished.", result)
  }

  @Test
  fun run_wrappedAgentPausesWithMultiplePendingIds_returnsExactSortedErrorAndClearsSkipSummarization():
    Unit = runBlocking {
    // Ported from ADK Python's test_run_async_reports_error_when_wrapped_agent_pauses.
    val inner =
      DummyAgent(
        name = "inner_agent",
        onRunAsync = {
          emit(
            Event(
              author = "inner_agent",
              content = Content.fromText(Role.MODEL, "Waiting..."),
              longRunningToolIds = setOf("call_b", "call_a"),
            )
          )
        },
      )
    val tool = AgentTool(inner, skipSummarization = true)
    val context = testToolContext(testInvocationContext(agent = inner))

    val result = tool.run(context, mapOf("request" to "go"))

    assertEquals(
      "Error: agent 'inner_agent' stopped waiting on unresolved long-running tool call(s)" +
        " (pending call ids: [call_a, call_b]), which AgentTool cannot resume.",
      result,
    )
    assertFalse(context.actions.skipSummarization)
  }

  @Test
  fun run_wrappedAgentResolvesLongRunningCallOnSameEvent_returnsAgentsReply(): Unit = runBlocking {
    // Ported from ADK Python's test_agent_tool.py same-event longRunningToolIds + FunctionResponse.
    val inner =
      DummyAgent(
        name = "inner_agent",
        onRunAsync = {
          emit(
            Event(
              author = "inner_agent",
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(functionCall = FunctionCall(name = "a2a_tool", id = "call_1")),
                      Part(
                        functionResponse =
                          FunctionResponse(
                            name = "a2a_tool",
                            id = "call_1",
                            response = mapOf("ok" to true),
                          )
                      ),
                      Part(text = "Done on one event."),
                    ),
                ),
              longRunningToolIds = setOf("call_1"),
            )
          )
        },
      )
    val tool = AgentTool(inner, skipSummarization = true)
    val context = testToolContext(testInvocationContext(agent = inner))

    val result = tool.run(context, mapOf("request" to "go"))

    assertEquals("Done on one event.", result)
    assertTrue(context.actions.skipSummarization)
  }

  @Test
  fun constructor_nonLlmAgentWithAModeBelow_throws() {
    // Arrange: only an LlmAgent root can run its tree's modes as a node.
    val worker = LlmAgent(name = "worker", model = DummyModel("w"), mode = AgentMode.TASK)
    val steps = SequentialAgent(name = "steps", subAgents = listOf(worker))

    // Act
    val error = assertFailsWith<IllegalArgumentException> { AgentTool(steps) }

    // Assert
    assertEquals(
      "AgentTool runs agent modes only under an LlmAgent, but 'steps' is not one.",
      error.message,
    )
  }

  @Test
  fun constructor_singleTurnAgent_throws() {
    // Arrange: a mode puts the tree on the node path, whose runner rejects a single-turn root.
    val agent = LlmAgent(name = "single", model = DummyModel("s"), mode = AgentMode.SINGLE_TURN)

    // Act
    val error = assertFailsWith<IllegalArgumentException> { AgentTool(agent) }

    // Assert
    assertEquals("AgentTool can't run the single-turn agent 'single' as a root.", error.message)
  }

  @Test
  fun constructor_taskAgent_throws() {
    // Arrange: a task's output is a finish_task response, which AgentTool's text result loses.
    val agent = LlmAgent(name = "task", model = DummyModel("t"), mode = AgentMode.TASK)

    // Act
    val error = assertFailsWith<IllegalArgumentException> { AgentTool(agent) }

    // Assert
    assertEquals(
      "AgentTool can't run the task agent 'task'; add it to a chat agent's subAgents.",
      error.message,
    )
  }

  @Test
  fun run_executesInnerAgent_setsUserRoleOnContent() = runTest {
    var capturedRole: String? = null
    val model =
      DummyModel("test") { request ->
        capturedRole = request.contents.firstOrNull()?.role
        flowOf(LlmResponse(content = modelMessage("Response")))
      }
    val agent = LlmAgent(name = "inner-agent", model = model)
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    val result = tool.run(context, mapOf("request" to "Hello"))
    assertEquals("Response", result)
    assertEquals(Role.USER, capturedRole)
  }

  /**
   * Parent [ToolContext] must see the wrapped agent's state changes (its events' `stateDelta`) and
   * any artifacts the wrapped agent saved via the forwarding artifact service (recorded in
   * `actions.artifactDelta` per save).
   */
  @Test
  fun run_executesInnerAgent_propagatesActions() = runTest {
    val responseContent = modelMessage("Response from inner agent")
    val eventActions = EventActions(stateDelta = mutableMapOf("testStateKey" to "testStateValue"))
    val artifactPart = Part(text = "artifact-bytes")
    val agent =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = { ctx ->
          // Drive an artifact save through the child's artifact service, which is
          // [ForwardingArtifactService] when invoked via [AgentTool].
          val service =
            ctx.artifactService
              ?: error("expected child invocation to have a (forwarding) artifact service")
          val unused = service.saveArtifact(ctx.session.key, "testArtifactKey", artifactPart)
          emit(Event(author = "inner-agent", content = responseContent, actions = eventActions))
        },
      )
    val tool = AgentTool(agent)
    val parentArtifactService = InMemoryArtifactService()
    val context =
      testToolContext(testInvocationContext(agent = agent, artifactService = parentArtifactService))

    val result = tool.run(context, mapOf("request" to "Hello"))

    assertEquals("Response from inner agent", result)
    assertEquals("testStateValue", context.actions.stateDelta["testStateKey"])
    // The forwarding service must record the save into the parent's actions.artifactDelta...
    assertEquals(0, context.actions.artifactDelta["testArtifactKey"])
    // ...and the artifact bytes must land on the parent's artifact service.
    assertEquals(
      artifactPart,
      parentArtifactService.loadArtifact(context.invocationContext.session.key, "testArtifactKey"),
    )
  }

  /**
   * The agent wrapped by an [AgentTool] runs in a separate runner/invocation, so it starts on a
   * fresh (null) branch regardless of the caller's branch -- AgentTool isolates via its own runner,
   * not via the branch field. Mirrors Python ADK 1.x.
   */
  @Test
  fun run_wrappedAgent_runsOnFreshBranch() = runTest {
    val branches = mutableListOf<String?>()
    val inner =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = { ctx ->
          branches.add(ctx.branch)
          emit(Event(author = "inner-agent", content = modelMessage("done")))
        },
      )
    val tool = AgentTool(inner)
    // The caller runs on a non-null branch; the wrapped agent must still start fresh.
    val context = testToolContext(testInvocationContext(agent = inner, branch = "caller.branch"))

    val unused = tool.run(context, mapOf("request" to "Hello"))

    assertEquals(listOf<String?>(null), branches)
  }

  /**
   * The wrapped agent must run in an isolated session: it must not see the parent's history events,
   * and it must observe a different session id than the parent. Mirrors Python ADK 1.x.
   */
  @Test
  fun run_wrappedAgent_runsInIsolatedSession() = runTest {
    var observedSession: Session? = null
    val parentEvent =
      Event(author = "user", content = modelMessage("parent history that should not leak"))
    val parentSessionService = InMemorySessionService()
    val parentSession =
      parentSessionService.createSession(
        key = com.google.adk.kt.sessions.SessionKey("parentApp", "user1", "parent-session"),
        state = null,
      )
    parentSession.events.add(parentEvent)

    val inner =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = { ctx ->
          observedSession = ctx.session
          emit(Event(author = "inner-agent", content = modelMessage("done")))
        },
      )
    val tool = AgentTool(inner)
    val context =
      testToolContext(
        testInvocationContext(
          agent = inner,
          session = parentSession,
          sessionService = parentSessionService,
        )
      )

    val unused = tool.run(context, mapOf("request" to "Hello"))

    val childSession = assertNotNull(observedSession)
    // Child must have a fresh session id, different from the parent's.
    assertEquals(true, childSession.key.id != parentSession.key.id)
    // Child must not see the parent's history events.
    assertEquals(false, childSession.events.any { it === parentEvent })
    // Parent session must not be appended to by the child run.
    assertEquals(listOf(parentEvent), parentSession.events)
  }

  /**
   * The child session must be seeded from the parent session's merged state (not the current tool
   * call's empty `actions.stateDelta`), with ADK-internal (`_adk`) and temporary (`temp:`) keys
   * excluded.
   */
  @Test
  fun run_wrappedAgent_seedsChildFromParentSessionState() = runTest {
    var observedState: Map<String, Any>? = null
    val inner =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = { ctx ->
          observedState = ctx.session.state
          emit(Event(author = "inner-agent", content = modelMessage("done")))
        },
      )
    val tool = AgentTool(inner)
    val parentSession =
      Session(
        key = com.google.adk.kt.sessions.SessionKey("parentApp", "user1", "parent-session"),
        state =
          com.google.adk.kt.sessions.State(
            initialState =
              mapOf(
                "userKey" to "userValue",
                "_adkInternal" to "should-not-leak",
                "temp:ephemeral" to "should-not-cross",
              )
          ),
      )
    val context = testToolContext(testInvocationContext(agent = inner, session = parentSession))
    // The buggy path seeded from actions.stateDelta; ensure that path is not the source.
    context.actions.stateDelta["fromDelta"] = "should-not-be-used"

    val unused = tool.run(context, mapOf("request" to "Hello"))

    val state = assertNotNull(observedState)
    assertEquals("userValue", state["userKey"])
    assertEquals(false, state.containsKey("_adkInternal"))
    assertEquals(false, state.containsKey("temp:ephemeral"))
    assertEquals(false, state.containsKey("fromDelta"))
  }

  @Test
  fun run_withSkipSummarization_setsFlagInContext() = runTest {
    val responseContent = modelMessage("Response")
    val model = DummyModel("test") { flowOf(LlmResponse(content = responseContent)) }
    val agent = LlmAgent(name = "inner-agent", model = model)
    val tool = AgentTool(agent, skipSummarization = true)
    val context = testToolContext(testInvocationContext(agent = agent))

    val unused = tool.run(context, mapOf("request" to "Hello"))

    assertEquals(true, context.actions.skipSummarization)
  }

  @Test
  fun declaration_returnsCorrectTool() {
    val agent = LlmAgent(name = "inner-agent", model = DummyModel("test"))
    val tool = AgentTool(agent)

    val declaration = tool.declaration()

    assertNotNull(declaration)
    assertEquals("inner-agent", declaration.name)
  }

  @Test
  fun declaration_withNonLlmAgent_resolvesSubAgentSchema() {
    val inputSchema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("query" to Schema(type = Type.STRING)),
        required = listOf("query"),
      )
    val inner =
      LlmAgent(name = "inner-agent", model = DummyModel("test"), inputSchema = inputSchema)
    val wrapper =
      com.google.adk.kt.testing.DummyAgent(name = "wrapper-agent", subAgents = listOf(inner))
    val tool = AgentTool(wrapper)

    val declaration = tool.declaration()

    assertNotNull(declaration)
    assertEquals("wrapper-agent", declaration.name)
    assertEquals(inputSchema, declaration.parameters)
  }

  @Test
  fun declaration_withNonLlmAgentNoSubAgents_fallsBackToRequest() {
    val wrapper = com.google.adk.kt.testing.DummyAgent(name = "wrapper-agent")
    val tool = AgentTool(wrapper)

    val declaration = tool.declaration()

    assertNotNull(declaration)
    assertEquals("wrapper-agent", declaration.name)
    val parameters = declaration.parameters
    assertNotNull(parameters)
    assertEquals(Type.OBJECT, parameters.type)
    assertEquals(1, parameters.properties?.size)
    assertEquals(Type.STRING, parameters.properties?.get("request")?.type)
  }

  @Test
  fun run_throughInMemoryRunner_executesSuccessfully() = runTest {
    val agentTool =
      AgentTool(
        LlmAgent(
          name = "inner-agent",
          model =
            DummyModel("inner-model") {
              flowOf(LlmResponse(content = modelMessage("Response from inner agent")))
            },
        )
      )
    val mainModel =
      DummyModel(
        name = "main-model",
        flows =
          listOf(
            flowOf(
              modelFunctionCallResponse(
                name = "inner-agent",
                args = mapOf("request" to "Hello inner"),
              )
            ),
            flowOf(LlmResponse(content = modelMessage("Final Answer"))),
          ),
      )
    val mainAgent = LlmAgent(name = "main-agent", model = mainModel, tools = listOf(agentTool))
    val runner = InMemoryRunner(agent = mainAgent)

    val events =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
        .toList()

    assertEquals(
      listOf(
        "main-agent" to
          Part(
            functionCall = FunctionCall("inner-agent", args = mapOf("request" to "Hello inner"))
          ),
        "main-agent" to
          Part(
            functionResponse =
              FunctionResponse(
                "inner-agent",
                response = mapOf("result" to "Response from inner agent"),
              )
          ),
        "main-agent" to "Final Answer",
      ),
      simplifyEvents(events),
    )
  }

  @Test
  fun run_wrappedAgentsToolGetsArtifactVersionWithoutArtifactService_getsNull() = runBlocking {
    assertEquals(listOf<ArtifactVersion?>(null), artifactVersionsSeenByWrappedAgent(null))
  }

  @Test
  fun run_wrappedAgentsToolGetsArtifactVersion_getsTheParentSessionsVersion() = runBlocking {
    val service = InMemoryArtifactService()
    val parentKey = SessionKey("InMemoryRunner", "user1", "session1")
    val version =
      service.saveArtifact(parentKey, "notes", Part(text = "x"), mapOf("stage" to "draft"))

    val seen = artifactVersionsSeenByWrappedAgent(service).single()

    assertEquals(version, seen?.version)
    assertEquals(mapOf("stage" to "draft"), seen?.customMetadata)
  }

  /** Returns what `getArtifactVersion` gives a tool of an agent that [AgentTool] wraps. */
  private suspend fun artifactVersionsSeenByWrappedAgent(
    artifactService: ArtifactService?
  ): List<ArtifactVersion?> {
    val seen = mutableListOf<ArtifactVersion?>()
    val readVersion =
      DummyTool(name = "read_version") { context, _ ->
        seen += context.getArtifactVersion("notes")
        "done"
      }
    val inner =
      LlmAgent(
        name = "inner-agent",
        model =
          DummyModel.createSequential(
            "inner-model",
            listOf(
              modelFunctionCallResponse("read_version"),
              LlmResponse(content = modelMessage("read")),
            ),
          ),
        tools = listOf(readVersion),
      )
    val mainAgent =
      LlmAgent(
        name = "main-agent",
        model =
          DummyModel.createSequential(
            "main-model",
            listOf(
              modelFunctionCallResponse("inner-agent", mapOf("request" to "go")),
              LlmResponse(content = modelMessage("done")),
            ),
          ),
        tools = listOf(AgentTool(inner)),
      )
    val unused =
      InMemoryRunner(agent = mainAgent, artifactService = artifactService)
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
        .toList()
    return seen
  }

  @Test
  fun run_throughInMemoryRunner_wholeNumberDoubleForIntegerInput_reachesTheAgentAsAnInteger() =
    runTest {
      // Arrange: the parent model sends 1.0, as Gson decodes the JSON number 1 on the JVM.
      val received = mutableListOf<String>()
      val inner =
        LlmAgent(
          name = "inner-agent",
          model =
            DummyModel("inner-model") { request ->
              received += request.contents.last().parts.single().text.orEmpty()
              flowOf(LlmResponse(content = modelMessage("done")))
            },
          inputSchema =
            Schema(type = Type.OBJECT, properties = mapOf("n" to Schema(type = Type.INTEGER))),
        )
      val mainModel =
        DummyModel(
          name = "main-model",
          flows =
            listOf(
              flowOf(modelFunctionCallResponse(name = "inner-agent", args = mapOf("n" to 1.0))),
              flowOf(LlmResponse(content = modelMessage("Final Answer"))),
            ),
        )
      val mainAgent =
        LlmAgent(name = "main-agent", model = mainModel, tools = listOf(AgentTool(inner)))
      val runner = InMemoryRunner(agent = mainAgent)

      // Act
      val unused =
        runner
          .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
          .toList()

      // Assert
      assertEquals(listOf("""{"n":1}"""), received)
    }

  @Test
  fun run_throughInMemoryRunner_absentInputWithADefault_reachesTheAgentWithTheDefault(): Unit =
    runBlocking {
      // Arrange: adk-python test_input_schema_sends_defaults_and_drops_none_defaults, whose
      // dropped-None half has no Kotlin form: a null default means no default.
      val received = mutableListOf<String>()
      val inner =
        LlmAgent(
          name = "inner-agent",
          model =
            DummyModel("inner-model") { request ->
              received += request.contents.last().parts.single().text.orEmpty()
              flowOf(LlmResponse(content = modelMessage("done")))
            },
          inputSchema =
            Schema(
              type = Type.OBJECT,
              properties =
                mapOf(
                  "city" to Schema(type = Type.STRING),
                  "num_days" to Schema(type = Type.INTEGER, default = 3),
                ),
              required = listOf("city"),
            ),
        )
      val mainModel =
        DummyModel(
          name = "main-model",
          flows =
            listOf(
              flowOf(
                modelFunctionCallResponse(name = "inner-agent", args = mapOf("city" to "Paris"))
              ),
              flowOf(LlmResponse(content = modelMessage("Final Answer"))),
            ),
        )
      val mainAgent =
        LlmAgent(name = "main-agent", model = mainModel, tools = listOf(AgentTool(inner)))
      val runner = InMemoryRunner(agent = mainAgent)

      // Act
      val unused =
        runner
          .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
          .toList()

      // Assert: compared as parsed JSON, since key order and number types vary by platform.
      val sent = Json.fromJsonToMap(received.single())
      assertEquals(setOf("city", "num_days"), sent.keys)
      assertEquals("Paris", sent["city"])
      assertEquals(3L, assertIs<Number>(sent["num_days"]).toLong())
    }

  @Test
  fun run_withValidInputSchema_executesInnerAgent() = runTest {
    val inputSchema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf("name" to Schema(type = Type.STRING), "age" to Schema(type = Type.INTEGER)),
        required = listOf("name"),
      )
    val responseContent = modelMessage("Hello John")
    val model = DummyModel("test") { flowOf(LlmResponse(content = responseContent)) }
    val agent = LlmAgent(name = "inner-agent", model = model, inputSchema = inputSchema)
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    val result = tool.run(context, mapOf("name" to "John", "age" to 30L))

    assertEquals("Hello John", result)
  }

  @Test
  fun run_withInvalidInputSchema_throwsIllegalArgumentException() = runTest {
    val inputSchema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("age" to Schema(type = Type.INTEGER)),
        required = listOf("age"),
      )
    val agent =
      LlmAgent(name = "inner-agent", model = DummyModel("test"), inputSchema = inputSchema)
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    assertFailsWith<IllegalArgumentException> { tool.run(context, mapOf("age" to "not-a-number")) }
  }

  @Test
  fun run_withMissingRequiredArg_throwsIllegalArgumentException() = runTest {
    val inputSchema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("name" to Schema(type = Type.STRING)),
        required = listOf("name"),
      )
    val agent =
      LlmAgent(name = "inner-agent", model = DummyModel("test"), inputSchema = inputSchema)
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    assertFailsWith<IllegalArgumentException> { tool.run(context, emptyMap()) }
  }

  @Test
  fun run_withExtraArgNotInSchema_throwsIllegalArgumentException() = runTest {
    val inputSchema =
      Schema(type = Type.OBJECT, properties = mapOf("name" to Schema(type = Type.STRING)))
    val agent =
      LlmAgent(name = "inner-agent", model = DummyModel("test"), inputSchema = inputSchema)
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    assertFailsWith<IllegalArgumentException> {
      tool.run(context, mapOf("name" to "John", "unexpected" to "value"))
    }
  }

  /** Plugin that counts [beforeAgent] invocations per agent name. */
  private class TrackingPlugin(override val name: String = "tracking") : Plugin {
    val beforeAgentCalls = mutableMapOf<String, Int>()

    override suspend fun beforeAgent(
      context: CallbackContext
    ): CallbackChoice<EventActions, com.google.adk.kt.types.Content> {
      val agentName = context.agent.name
      beforeAgentCalls[agentName] = (beforeAgentCalls[agentName] ?: 0) + 1
      return CallbackChoice.Continue(EventActions())
    }
  }

  /**
   * Parent runner plugins must propagate to the wrapped agent's runner by default. Mirrors Python
   * ADK 1.x `test_include_plugins_default_true`.
   */
  @Test
  fun run_throughInMemoryRunner_includePluginsDefaultTrue_propagatesParentPlugins() = runTest {
    val plugin = TrackingPlugin()
    val toolAgent =
      LlmAgent(
        name = "tool_agent",
        model =
          DummyModel("inner-model") {
            flowOf(LlmResponse(content = modelMessage("Response from inner agent")))
          },
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel(
            name = "root-model",
            flows =
              listOf(
                flowOf(
                  modelFunctionCallResponse(
                    name = "tool_agent",
                    args = mapOf("request" to "Hello inner"),
                  )
                ),
                flowOf(LlmResponse(content = modelMessage("Final Answer"))),
              ),
          ),
        tools = listOf(AgentTool(toolAgent)),
      )
    val runner =
      InMemoryRunner(App(appName = "test_app", rootAgent = rootAgent, plugins = listOf(plugin)))

    val unused =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
        .toList()

    // beforeAgent must fire for both root_agent and tool_agent.
    assertEquals(1, plugin.beforeAgentCalls["root_agent"])
    assertEquals(1, plugin.beforeAgentCalls["tool_agent"])
  }

  /** Mirrors Python `test_include_plugins_explicit_true`. */
  @Test
  fun run_throughInMemoryRunner_includePluginsExplicitTrue_propagatesParentPlugins() = runTest {
    val plugin = TrackingPlugin()
    val toolAgent =
      LlmAgent(
        name = "tool_agent",
        model = DummyModel("inner-model") { flowOf(LlmResponse(content = modelMessage("ok"))) },
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel(
            name = "root-model",
            flows =
              listOf(
                flowOf(
                  modelFunctionCallResponse(
                    name = "tool_agent",
                    args = mapOf("request" to "Hello inner"),
                  )
                ),
                flowOf(LlmResponse(content = modelMessage("Final Answer"))),
              ),
          ),
        tools = listOf(AgentTool(toolAgent, includePlugins = true)),
      )
    val runner =
      InMemoryRunner(App(appName = "test_app", rootAgent = rootAgent, plugins = listOf(plugin)))

    val unused =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
        .toList()

    assertEquals(1, plugin.beforeAgentCalls["root_agent"])
    assertEquals(1, plugin.beforeAgentCalls["tool_agent"])
  }

  /** Mirrors Python `test_include_plugins_false`. */
  @Test
  fun run_throughInMemoryRunner_includePluginsFalse_doesNotPropagateParentPlugins() = runTest {
    val plugin = TrackingPlugin()
    val toolAgent =
      LlmAgent(
        name = "tool_agent",
        model = DummyModel("inner-model") { flowOf(LlmResponse(content = modelMessage("ok"))) },
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel(
            name = "root-model",
            flows =
              listOf(
                flowOf(
                  modelFunctionCallResponse(
                    name = "tool_agent",
                    args = mapOf("request" to "Hello inner"),
                  )
                ),
                flowOf(LlmResponse(content = modelMessage("Final Answer"))),
              ),
          ),
        tools = listOf(AgentTool(toolAgent, includePlugins = false)),
      )
    val runner =
      InMemoryRunner(App(appName = "test_app", rootAgent = rootAgent, plugins = listOf(plugin)))

    val unused =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("hi"))
        .toList()

    // Plugin only fires for root_agent; the wrapped agent runs without parent plugins.
    assertEquals(1, plugin.beforeAgentCalls["root_agent"])
    assertEquals(null, plugin.beforeAgentCalls["tool_agent"])
  }

  /**
   * Artifacts must flow bidirectionally between the parent and the wrapped agent: the parent writes
   * `artifact_1`; the wrapped agent reads it and writes `artifact_2`; the parent then reads
   * `artifact_2` and writes `artifact_3`. Mirrors Python ADK 1.x `test_update_artifacts`.
   */
  @Test
  fun run_throughInMemoryRunner_forwardsArtifactsBetweenParentAndChild() = runTest {
    val toolAgent =
      LlmAgent(
        name = "tool_agent",
        model = DummyModel("inner-model") { flowOf(LlmResponse(content = modelMessage("ok"))) },
        beforeAgentCallbacks =
          listOf(
            BeforeAgentCallback { cb ->
              val a1 = cb.loadArtifact("artifact_1")
              assertNotNull(a1)
              assertEquals("test", a1.text)
              val unused = cb.saveArtifact("artifact_2", Part(text = a1.text + " 2"))
              CallbackChoice.Continue(EventActions())
            }
          ),
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel(
            name = "root-model",
            flows =
              listOf(
                flowOf(
                  modelFunctionCallResponse(
                    name = "tool_agent",
                    args = mapOf("request" to "Hello inner"),
                  )
                ),
                flowOf(LlmResponse(content = modelMessage("Final Answer"))),
              ),
          ),
        tools = listOf(AgentTool(toolAgent)),
        beforeAgentCallbacks =
          listOf(
            BeforeAgentCallback { cb ->
              val unused = cb.saveArtifact("artifact_1", Part(text = "test"))
              CallbackChoice.Continue(EventActions())
            }
          ),
        afterAgentCallbacks =
          listOf(
            AfterAgentCallback { cb ->
              val a2 = cb.loadArtifact("artifact_2")
              assertNotNull(a2)
              assertEquals("test 2", a2.text)
              val unused = cb.saveArtifact("artifact_3", Part(text = a2.text + " 3"))
              CallbackChoice.Continue(Unit)
            }
          ),
      )
    val parentArtifactService = InMemoryArtifactService()
    val sessionService = InMemorySessionService()
    val app = App(appName = "test_app", rootAgent = rootAgent)
    val runner =
      InMemoryRunner(
        app = app,
        sessionService = sessionService,
        artifactService = parentArtifactService,
      )
    val parentSession =
      sessionService.createSession(
        key = com.google.adk.kt.sessions.SessionKey("test_app", "test_user", "test_session"),
        state = null,
      )

    val unused =
      runner
        .runAsync(
          userId = parentSession.key.userId,
          sessionId = parentSession.key.id!!,
          newMessage = userMessage("hi"),
        )
        .toList()

    // All three artifacts must land on the parent's artifact service under the parent session.
    val keys = parentArtifactService.listArtifactKeys(parentSession.key).sorted()
    assertEquals(listOf("artifact_1", "artifact_2", "artifact_3"), keys)
    assertEquals(
      Part(text = "test"),
      parentArtifactService.loadArtifact(parentSession.key, "artifact_1"),
    )
    assertEquals(
      Part(text = "test 2"),
      parentArtifactService.loadArtifact(parentSession.key, "artifact_2"),
    )
    assertEquals(
      Part(text = "test 2 3"),
      parentArtifactService.loadArtifact(parentSession.key, "artifact_3"),
    )
  }

  /**
   * A state change the wrapped agent makes before its answer reaches its own instruction and the
   * caller's session. Mirrors Python `test_update_state`.
   */
  @Test
  fun run_throughInMemoryRunner_childChangesStateBeforeAnswering_updatesCallerState(): Unit =
    runBlocking {
      val childInstructions = mutableListOf<String>()
      val toolAgent =
        LlmAgent(
          name = "tool_agent",
          model =
            DummyModel("inner-model") { request ->
              childInstructions += request.config.systemInstruction?.text().orEmpty()
              flowOf(LlmResponse(content = modelMessage("response1")))
            },
          instruction = Instruction("input: {state_1}"),
          beforeAgentCallbacks =
            listOf(
              BeforeAgentCallback { cb ->
                cb.updateState("state_1", "changed_value")
                CallbackChoice.Continue(EventActions())
              }
            ),
        )
      val rootAgent =
        LlmAgent(
          name = "root_agent",
          model =
            DummyModel.createSequential(
              "root-model",
              listOf(
                modelFunctionCallResponse(name = "tool_agent", args = mapOf("request" to "go")),
                LlmResponse(content = modelMessage("response2")),
              ),
            ),
          tools = listOf(AgentTool(toolAgent)),
        )
      val sessionService = InMemorySessionService()
      val sessionKey = com.google.adk.kt.sessions.SessionKey("InMemoryRunner", "user1", "session1")
      val unusedSession =
        sessionService.createSession(sessionKey, state = mapOf("state_1" to "state1_value"))
      val runner = InMemoryRunner(agent = rootAgent, sessionService = sessionService)

      val unused =
        runner
          .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("test1"))
          .toList()

      assertContains(childInstructions.single(), "input: changed_value")
      assertEquals("changed_value", sessionService.getSession(sessionKey)?.state?.get("state_1"))
    }

  /**
   * `temp:` state the wrapped agent writes stays in its own run: the caller's tool call records
   * none of it, and the caller's own `temp:` value is unchanged. Mirrors Python
   * `test_agent_tool_temp_state_is_not_copied_back_to_caller`, except that the wrapped agent writes
   * new `temp:` keys rather than editing the caller's, since Kotlin does not pass the caller's
   * `temp:` state to it.
   */
  @Test
  fun run_throughInMemoryRunner_childWritesTempState_doesNotReachCaller(): Unit = runBlocking {
    val childScratch = mutableListOf<Any?>()
    val editTempState =
      DummyTool(name = "edit_temp_state") { context, _ ->
        context.updateState("temp:ticket", "changed")
        context.updateState("temp:scratch", "child")
        childScratch += context.state["temp:scratch"]
        "edited"
      }
    val toolAgent =
      LlmAgent(
        name = "tool_agent",
        model =
          DummyModel.createSequential(
            "inner-model",
            listOf(
              modelFunctionCallResponse(name = "edit_temp_state"),
              LlmResponse(content = modelMessage("response1")),
            ),
          ),
        tools = listOf(editTempState),
      )
    val callerDeltas = mutableListOf<Map<String, Any>>()
    val callerTickets = mutableListOf<Any?>()
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel.createSequential(
            "root-model",
            listOf(
              modelFunctionCallResponse(name = "tool_agent", args = mapOf("request" to "go")),
              LlmResponse(content = modelMessage("response2")),
            ),
          ),
        tools = listOf(AgentTool(toolAgent)),
        beforeAgentCallbacks =
          listOf(
            BeforeAgentCallback { cb ->
              cb.updateState("temp:ticket", "T-42")
              CallbackChoice.Continue(EventActions())
            }
          ),
        afterToolCallbacks =
          listOf(
            AfterToolCallback { context, _, _, result ->
              callerDeltas += context.actions.stateDelta.toMap()
              callerTickets += context.state["temp:ticket"]
              result
            }
          ),
      )
    val runner = InMemoryRunner(agent = rootAgent)

    val unused =
      runner
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("test1"))
        .toList()

    assertEquals(listOf<Any?>("child"), childScratch)
    assertEquals(1, callerDeltas.size)
    assertEquals(emptySet(), callerDeltas.single().keys.filter { it.startsWith("temp:") }.toSet())
    assertEquals(listOf<Any?>("T-42"), callerTickets)
  }

  @Test
  fun run_withPropagateGroundingMetadata_propagatesToParentState() = runTest {
    val grounding = GroundingMetadata()
    val agent =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = {
          emit(
            Event(
              author = "inner-agent",
              content = modelMessage("done"),
              groundingMetadata = grounding,
            )
          )
        },
      )
    val tool = AgentTool(agent, propagateGroundingMetadata = true)
    val context = testToolContext(testInvocationContext(agent = agent))

    val unused = tool.run(context, mapOf("request" to "Hello"))

    assertEquals(grounding, context.actions.stateDelta["temp:_adk_grounding_metadata"])
  }

  @Test
  fun run_withPropagateGroundingMetadata_answerThenEventWithoutContent_propagatesAnswersGrounding():
    Unit = runBlocking {
    val grounding = GroundingMetadata()
    val agent =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = {
          emit(
            Event(
              author = "inner-agent",
              content = modelMessage("done"),
              groundingMetadata = grounding,
            )
          )
          emit(
            Event(
              author = "inner-agent",
              actions = EventActions(stateDelta = mutableMapOf("k" to "v")),
            )
          )
        },
      )
    val tool = AgentTool(agent, propagateGroundingMetadata = true)
    val context = testToolContext(testInvocationContext(agent = agent))

    val unused = tool.run(context, mapOf("request" to "Hello"))

    assertEquals(grounding, context.actions.stateDelta["temp:_adk_grounding_metadata"])
  }

  @Test
  fun run_withoutPropagateGroundingMetadata_doesNotPropagate() = runTest {
    val agent =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = {
          emit(
            Event(
              author = "inner-agent",
              content = modelMessage("done"),
              groundingMetadata = GroundingMetadata(),
            )
          )
        },
      )
    val tool = AgentTool(agent)
    val context = testToolContext(testInvocationContext(agent = agent))

    val unused = tool.run(context, mapOf("request" to "Hello"))

    assertEquals(null, context.actions.stateDelta["temp:_adk_grounding_metadata"])
  }

  @Test
  fun run_propagatesCallerRunConfig(): Unit = runBlocking {
    var capturedRunConfig: RunConfig? = null
    val agent =
      DummyAgent(
        name = "inner-agent",
        onRunAsync = { context ->
          capturedRunConfig = context.runConfig
          emit(Event(author = "inner-agent", content = modelMessage("done")))
        },
      )
    val tool = AgentTool(agent)
    val runConfig =
      RunConfig(
        toolExecutionMode = ToolExecutionMode.SEQUENTIAL,
        maxLlmCalls = 7,
        customMetadata = mapOf("tier" to "x"),
      )
    val context = testToolContext(testInvocationContext(agent = agent, runConfig = runConfig))

    val unused = tool.run(context, mapOf("request" to "Hello"))

    assertEquals(runConfig, capturedRunConfig)
  }

  @Test
  fun run_withStreamingRunConfig_runsAgentWithoutStreaming(): Unit = runBlocking {
    for (streamingMode in listOf(StreamingMode.SSE, StreamingMode.BIDI)) {
      var capturedRunConfig: RunConfig? = null
      val agent =
        DummyAgent(
          name = "inner-agent",
          onRunAsync = { context ->
            capturedRunConfig = context.runConfig
            emit(Event(author = "inner-agent", content = modelMessage("done")))
          },
        )
      val runConfig =
        RunConfig(
          streamingMode = streamingMode,
          maxLlmCalls = 7,
          toolExecutionMode = ToolExecutionMode.SEQUENTIAL,
        )
      val tool = AgentTool(agent)
      val context = testToolContext(testInvocationContext(agent = agent, runConfig = runConfig))

      val unused = tool.run(context, mapOf("request" to "Hello"))

      assertEquals(
        RunConfig(
          streamingMode = StreamingMode.NONE,
          maxLlmCalls = 7,
          toolExecutionMode = ToolExecutionMode.SEQUENTIAL,
        ),
        capturedRunConfig,
      )
    }
  }

  @Test
  fun run_throughInMemoryRunnerWithSequentialToolExecutionMode_runsWrappedAgentToolsSerially():
    Unit = runBlocking {
    val executionOrder = mutableListOf<String>()
    fun recordingTool(name: String) =
      DummyTool(name = name) { _, _ ->
        executionOrder += "start:$name"
        yield()
        executionOrder += "end:$name"
        mapOf("tool" to name)
      }
    val toolAgent =
      LlmAgent(
        name = "tool_agent",
        model =
          DummyModel.createSequential(
            "inner-model",
            listOf(
              modelParallelFunctionCallsResponse(
                FunctionCall(name = "tool_a", id = "call_a"),
                FunctionCall(name = "tool_b", id = "call_b"),
              ),
              LlmResponse(content = modelMessage("inner done")),
            ),
          ),
        tools = listOf(recordingTool("tool_a"), recordingTool("tool_b")),
      )
    val rootAgent =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel.createSequential(
            "root-model",
            listOf(
              modelFunctionCallResponse(name = "tool_agent", args = mapOf("request" to "run both")),
              LlmResponse(content = modelMessage("root done")),
            ),
          ),
        tools = listOf(AgentTool(toolAgent)),
      )
    val runner = InMemoryRunner(agent = rootAgent)

    val unused =
      runner
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("go"),
          runConfig = RunConfig(toolExecutionMode = ToolExecutionMode.SEQUENTIAL),
        )
        .toList()

    assertEquals(listOf("start:tool_a", "end:tool_a", "start:tool_b", "end:tool_b"), executionOrder)
  }

  /** Runs an [AgentTool] whose wrapped agent emits [events], and returns its result. */
  private suspend fun runWithEvents(vararg events: Event): String {
    val agent = DummyAgent(name = "inner-agent", onRunAsync = { events.forEach { emit(it) } })
    val context = testToolContext(testInvocationContext(agent = agent))
    return AgentTool(agent).run(context, mapOf("request" to "Hello"))
  }

  private suspend fun runWithFinalParts(vararg parts: Part): String =
    runWithEvents(
      Event(author = "inner-agent", content = Content(role = Role.MODEL, parts = parts.toList()))
    )

  private fun thoughtMessage(text: String) =
    Content(role = Role.MODEL, parts = listOf(Part(text = text, thought = true)))

  private fun executableCodePart(code: String) =
    Part(executableCode = ExecutableCode(code = code, language = Language.PYTHON))

  private fun codeResultPart(output: String) =
    Part(codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = output))
}
