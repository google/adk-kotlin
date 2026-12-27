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

import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.TaskCompletedTool.Companion.TASK_COMPLETED_TOOL_NAME
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.LiveServerSessionResumptionUpdate
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Transcription
import com.google.genai.kotlin.GenAiApiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class LlmAgentToolsetStreamingTest {

  private class CountingToolset(private val provider: (callNumber: Int) -> List<BaseTool>) :
    Toolset {
    constructor(tools: List<BaseTool>) : this({ tools })

    var getToolsCalls: Int = 0
      private set

    override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> {
      getToolsCalls++
      return provider(getToolsCalls)
    }
  }

  /** A custom [BaseTool] that does not register itself on [LlmRequest.toolsDict]. */
  private class NonRegisteringTool(
    name: String,
    private val onRun: suspend (ToolContext, Map<String, Any?>) -> Any,
  ) : BaseTool(name = name, description = "Custom tool that skips appendTools.") {
    override fun declaration(): FunctionDeclaration? = null

    override suspend fun processLlmRequest(
      toolContext: ToolContext,
      llmRequest: LlmRequest,
    ): LlmRequest = llmRequest

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
      onRun(context, args)
  }

  private fun Any.hasFunctionResponse(callId: String, expectedResult: String): Boolean {
    val content = (this as? ContentInput)?.content ?: return false
    return content.parts.any { part ->
      val response = part.functionResponse ?: return@any false
      response.id == callId && response.response["result"] == expectedResult
    }
  }

  @Test
  fun sseStreaming_doesNotRelistToolsetsOnEveryPartialChunk(): Unit = runBlocking {
    val chunkCount = 50
    val tool = DummyTool(name = "lookup", declares = true) { _, _ -> "ok" }
    val toolset = CountingToolset(listOf(tool))
    val observedStreamFlags = mutableListOf<Boolean>()

    val streamingModel =
      object : Model {
        override val name: String = "streaming-test-model"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {
            observedStreamFlags += stream
            repeat(chunkCount) { i ->
              emit(LlmResponse(content = Content.fromText(Role.MODEL, "chunk-$i "), partial = true))
            }
            emit(
              LlmResponse(
                content = Content.fromText(Role.MODEL, "done"),
                partial = false,
                finishReason = FinishReason.STOP,
              )
            )
          }
      }

    val agent =
      LlmAgent(name = "streaming_agent", model = streamingModel, toolsets = listOf(toolset))
    val events =
      InMemoryRunner(agent = agent).use { runner ->
        runner
          .runAsync(
            userId = "u",
            sessionId = "s",
            newMessage = Content.fromText(Role.USER, "hello"),
            runConfig = RunConfig(streamingMode = StreamingMode.SSE),
          )
          .toList()
      }

    assertEquals(listOf(true), observedStreamFlags)
    assertEquals(chunkCount + 1, events.size)
    assertEquals(chunkCount, events.count { it.partial })
    assertEquals("done", events.last().content?.parts?.singleOrNull()?.text)
    assertEquals(1, toolset.getToolsCalls)
  }

  @Test
  fun sseStreamingWithPartialLongRunningAndFinalToolCall_listsToolsetsOncePerTurn(): Unit =
    runBlocking {
      val partialChunksOnTurnTwo = 20
      var longRunningInvocations = 0
      var echoInvocations = 0
      val longRunningTool =
        DummyTool(name = "slow_job", isLongRunning = true, declares = true) { _, _ ->
          longRunningInvocations++
          mapOf("result" to "slow")
        }
      val echoTool =
        DummyTool(name = "echo", declares = true) { _, _ ->
          echoInvocations++
          mapOf("result" to "echoed")
        }
      val toolset = CountingToolset(listOf(longRunningTool, echoTool))
      val observedStreamFlags = mutableListOf<Boolean>()

      var modelCalls = 0
      val model =
        object : Model {
          override val name: String = "streaming-tool-model"

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {
              observedStreamFlags += stream
              val turn = ++modelCalls
              if (turn == 1) {
                emit(
                  LlmResponse(
                    content =
                      Content(
                        role = Role.MODEL,
                        parts =
                          listOf(
                            Part(
                              functionCall =
                                FunctionCall(name = "slow_job", id = "lr-1", args = emptyMap())
                            )
                          ),
                      ),
                    partial = true,
                  )
                )
                emit(
                  LlmResponse(
                    content =
                      Content(
                        role = Role.MODEL,
                        parts =
                          listOf(
                            Part(
                              functionCall =
                                FunctionCall(name = "echo", id = "echo-1", args = emptyMap())
                            )
                          ),
                      ),
                    partial = false,
                    finishReason = FinishReason.STOP,
                  )
                )
              } else {
                repeat(partialChunksOnTurnTwo) { i ->
                  emit(
                    LlmResponse(content = Content.fromText(Role.MODEL, "t2-c$i "), partial = true)
                  )
                }
                emit(
                  LlmResponse(
                    content = Content.fromText(Role.MODEL, "all done"),
                    partial = false,
                    finishReason = FinishReason.STOP,
                  )
                )
              }
            }
        }

      val agent = LlmAgent(name = "tool_agent", model = model, toolsets = listOf(toolset))
      val events =
        InMemoryRunner(agent = agent).use { runner ->
          runner
            .runAsync(
              userId = "u",
              sessionId = "s",
              newMessage = Content.fromText(Role.USER, "run echo"),
              runConfig = RunConfig(streamingMode = StreamingMode.SSE),
            )
            .toList()
        }

      assertEquals(listOf(true, true), observedStreamFlags)
      val partialLongRunningEvent = events.single { event ->
        event.partial && event.functionCalls().any { it.id == "lr-1" }
      }
      assertEquals(setOf("lr-1"), partialLongRunningEvent.longRunningToolIds)
      assertEquals(0, longRunningInvocations)
      assertEquals(1, echoInvocations)
      assertEquals(2, toolset.getToolsCalls)
    }

  @Test
  fun liveStreaming_multiTurnToolCallsAndHandleReconnect_listsToolsetsOnce(): Unit = runBlocking {
    val partialChunksPerConnection = 15
    var firstToolRuns = 0
    var secondToolRuns = 0
    val firstTool =
      DummyTool(name = "tool_one", declares = true) { _, _ ->
        firstToolRuns++
        "one"
      }
    val secondTool =
      DummyTool(name = "tool_two", declares = true) { _, _ ->
        secondToolRuns++
        "two"
      }
    val toolset = CountingToolset(listOf(firstTool, secondTool))

    val firstConnectionSteps =
      buildList<DummyLiveStep> {
        repeat(partialChunksPerConnection) { i ->
          add(
            DummyLiveStep.Respond(
              LlmResponse(content = Content.fromText(Role.MODEL, "c1-$i "), partial = true)
            )
          )
        }
        add(
          DummyLiveStep.Respond(
            LlmResponse(
              liveSessionResumptionUpdate =
                LiveServerSessionResumptionUpdate(newHandle = "h-reconnect", resumable = true)
            )
          )
        )
        add(
          DummyLiveStep.Respond(
            LlmResponse(
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(
                        functionCall =
                          FunctionCall(name = "tool_one", id = "call-1", args = emptyMap())
                      )
                    ),
                )
            )
          )
        )
        add(DummyLiveStep.AwaitSent("tool_one answer") { it.hasFunctionResponse("call-1", "one") })
        add(
          DummyLiveStep.Respond(
            LlmResponse(
              content = Content.fromText(Role.MODEL, "after-one"),
              partial = false,
              turnComplete = true,
            )
          )
        )
        add(DummyLiveStep.Fail(GenAiApiException(1006, "ConnectionClosed", "socket closed")))
      }

    val secondConnectionSteps =
      buildList<DummyLiveStep> {
        repeat(partialChunksPerConnection) { i ->
          add(
            DummyLiveStep.Respond(
              LlmResponse(content = Content.fromText(Role.MODEL, "c2-$i "), partial = true)
            )
          )
        }
        add(
          DummyLiveStep.Respond(
            LlmResponse(
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(
                        functionCall =
                          FunctionCall(name = "tool_two", id = "call-2", args = emptyMap())
                      )
                    ),
                )
            )
          )
        )
        add(DummyLiveStep.AwaitSent("tool_two answer") { it.hasFunctionResponse("call-2", "two") })
        add(
          DummyLiveStep.Respond(
            LlmResponse(
              content = Content.fromText(Role.MODEL, "live-done"),
              partial = false,
              turnComplete = true,
            )
          )
        )
      }

    val model = DummyLiveModel.perConnection(listOf(firstConnectionSteps, secondConnectionSteps))
    val queue = LiveRequestQueue()
    queue.sendContent(Content.fromText(Role.USER, "hi"))
    val agent = LlmAgent(name = "live_agent", model = model, toolsets = listOf(toolset))

    val events =
      InMemoryRunner(agent = agent).use { runner ->
        val collected = mutableListOf<Event>()
        runner.runLive("u", "s", queue).collect { event ->
          collected += event
          if (event.turnComplete && event.content?.parts?.singleOrNull()?.text == "live-done") {
            queue.close()
          }
        }
        collected
      }

    assertEquals(2, model.connectRequests.size)
    assertEquals(
      "h-reconnect",
      model.connectRequests[1].liveConnectConfig.sessionResumption?.handle,
    )
    model.connections[0].assertAllWaitsMet()
    model.connections[1].assertAllWaitsMet()
    assertEquals(1, firstToolRuns)
    assertEquals(1, secondToolRuns)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "live-done" })
    assertEquals(1, toolset.getToolsCalls)
  }

  @Test
  fun liveStreaming_ordinaryTaskCompletedFromToolset_handsOverWithSingleToolsetListing(): Unit =
    runBlocking {
      var handoverRuns = 0
      val taskCompletedTool =
        DummyTool(name = TASK_COMPLETED_TOOL_NAME, declares = true) { _, _ ->
          handoverRuns++
          "handover-ok"
        }
      val toolset = CountingToolset(listOf(taskCompletedTool))

      val steps =
        listOf(
          DummyLiveStep.Respond(
            LlmResponse(content = Content.fromText(Role.MODEL, "working "), partial = true)
          ),
          DummyLiveStep.Respond(
            LlmResponse(
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(
                        functionCall =
                          FunctionCall(
                            name = TASK_COMPLETED_TOOL_NAME,
                            id = "tc-1",
                            args = emptyMap(),
                          )
                      )
                    ),
                )
            )
          ),
          DummyLiveStep.AwaitSent("task_completed answer") {
            it.hasFunctionResponse("tc-1", "handover-ok")
          },
          DummyLiveStep.Respond(
            LlmResponse(
              content = Content.fromText(Role.MODEL, "late-output"),
              partial = false,
              turnComplete = true,
            )
          ),
        )

      val model = DummyLiveModel.perConnection(listOf(steps))
      // Queue intentionally stays open so only the task_completed handover ends the run.
      val queue = LiveRequestQueue()
      val agent = LlmAgent(name = "handover_agent", model = model, toolsets = listOf(toolset))

      val events =
        InMemoryRunner(agent = agent).use { runner -> runner.runLive("u", "s", queue).toList() }

      assertEquals(1, model.connectRequests.size)
      model.connections[0].assertAllWaitsMet()
      assertEquals(1, handoverRuns)
      assertTrue(events.none { it.content?.parts?.singleOrNull()?.text == "late-output" })
      assertEquals(1, toolset.getToolsCalls)
    }

  @Test
  fun liveStreaming_restartedTurnAfterBlockedOutput_refreshesToolsets(): Unit = runBlocking {
    var v1Runs = 0
    var v2Runs = 0
    val toolV1 =
      DummyTool(name = "tool_v1", declares = true) { _, _ ->
        v1Runs++
        "v1-ok"
      }
    val toolV2 =
      DummyTool(name = "tool_v2", declares = true) { _, _ ->
        v2Runs++
        "v2-ok"
      }
    val dynamicToolset = CountingToolset { callNumber ->
      if (callNumber == 1) listOf(toolV1) else listOf(toolV2)
    }

    val firstConnectionSteps =
      listOf(
        DummyLiveStep.Respond(LlmResponse(outputTranscription = Transcription(text = "secret"))),
        DummyLiveStep.Respond(
          LlmResponse(
            content = Content.fromText(Role.MODEL, "never-seen"),
            partial = false,
            turnComplete = true,
          )
        ),
      )

    val secondConnectionSteps =
      listOf(
        DummyLiveStep.Respond(
          LlmResponse(
            content =
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(
                      functionCall = FunctionCall(name = "tool_v2", id = "c-v2", args = emptyMap())
                    )
                  ),
              )
          )
        ),
        DummyLiveStep.AwaitSent("tool_v2 answer") { it.hasFunctionResponse("c-v2", "v2-ok") },
        DummyLiveStep.Respond(
          LlmResponse(
            content = Content.fromText(Role.MODEL, "restarted-done"),
            partial = false,
            turnComplete = true,
          )
        ),
      )

    val model = DummyLiveModel.perConnection(listOf(firstConnectionSteps, secondConnectionSteps))
    val queue = LiveRequestQueue()
    val agent =
      LlmAgent(
        name = "restart_agent",
        model = model,
        toolsets = listOf(dynamicToolset),
        afterModelCallbacks =
          listOf(
            AfterModelCallback { _, response ->
              if (response.outputTranscription?.text == "secret") {
                LlmResponse(content = Content.fromText(Role.MODEL, "redacted"))
              } else {
                response
              }
            }
          ),
      )

    val events =
      InMemoryRunner(agent = agent).use { runner ->
        val collected = mutableListOf<Event>()
        runner.runLive("u", "s", queue).collect { event ->
          collected += event
          if (
            event.turnComplete && event.content?.parts?.singleOrNull()?.text == "restarted-done"
          ) {
            queue.close()
          }
        }
        collected
      }

    assertEquals(2, model.connectRequests.size)
    model.connections[1].assertAllWaitsMet()
    assertEquals(0, v1Runs)
    assertEquals(1, v2Runs)
    assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "redacted" })
    assertTrue(events.none { it.content?.parts?.singleOrNull()?.text == "never-seen" })
    assertEquals(2, dynamicToolset.getToolsCalls)
  }

  @Test
  fun resumableReplay_unresolvedFunctionCall_listsToolsetsOnce(): Unit = runBlocking {
    var replayToolRuns = 0
    var replayCustomRuns = 0
    val replayTool =
      DummyTool(name = "replay_tool", declares = true) { _, _ ->
        replayToolRuns++
        mapOf("result" to "replayed")
      }
    val replayCustomTool =
      NonRegisteringTool("replay_custom") { _, _ ->
        replayCustomRuns++
        mapOf("result" to "replayed-custom")
      }
    val toolset = CountingToolset(listOf(replayTool, replayCustomTool))

    var modelCalls = 0
    val model =
      object : Model {
        override val name: String = "unused-replay-model"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {
            modelCalls++
            emit(LlmResponse(content = Content.fromText(Role.MODEL, "unexpected")))
          }
      }

    val agent =
      LlmAgent(name = "resumable_agent", model = model, toolsets = listOf(toolset), maxSteps = 1)
    val sessionService = InMemorySessionService()
    val session = sessionService.createSession(SessionKey("test_app", "u", "s"))
    val unresolvedCallEvent =
      Event(
        invocationId = "inv-replay-1",
        author = "resumable_agent",
        content =
          Content(
            role = Role.MODEL,
            parts =
              listOf(
                Part(
                  functionCall =
                    FunctionCall(name = "replay_tool", id = "call-replay", args = emptyMap())
                ),
                Part(
                  functionCall =
                    FunctionCall(
                      name = "replay_custom",
                      id = "call-replay-custom",
                      args = emptyMap(),
                    )
                ),
              ),
          ),
      )
    val unused = sessionService.appendEvent(session, unresolvedCallEvent)

    val context =
      InvocationContext(
        session = session,
        runConfig = null,
        agent = agent,
        invocationId = "inv-replay-1",
        sessionService = sessionService,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
    context.agentStates["resumable_agent"] = TypedData.MapValue(emptyMap())

    val events = agent.runAsync(context).toList()

    assertEquals(1, replayToolRuns)
    assertEquals(1, replayCustomRuns)
    assertEquals(0, modelCalls)
    val responsesById =
      events.flatMap { it.functionResponses() }.associate { it.id to it.response["result"] }
    assertEquals("replayed", responsesById["call-replay"])
    assertEquals("replayed-custom", responsesById["call-replay-custom"])
    assertEquals(1, toolset.getToolsCalls)
  }

  @Test
  fun resumableReplay_pausedSingleTurnToolCall_listsToolsetsOnce(): Unit = runBlocking {
    val coordinatorToolset =
      CountingToolset(listOf(DummyTool(name = "aux_tool", declares = true) { _, _ -> "ok" }))
    val approveTool = DummyTool(name = "approve", isLongRunning = true) { _, _ -> Unit }

    var helperModelCalls = 0
    val helperModel =
      object : Model {
        override val name: String = "helper-model"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {
            helperModelCalls++
            if (helperModelCalls == 1) {
              emit(
                LlmResponse(
                  content =
                    Content(
                      role = Role.MODEL,
                      parts =
                        listOf(
                          Part(
                            functionCall =
                              FunctionCall(name = "approve", id = "approve-1", args = emptyMap())
                          )
                        ),
                    ),
                  finishReason = FinishReason.STOP,
                )
              )
            } else {
              emit(
                LlmResponse(
                  content = Content.fromText(Role.MODEL, "helper-approved"),
                  finishReason = FinishReason.STOP,
                )
              )
            }
          }
      }

    var coordinatorModelCalls = 0
    val coordinatorModel =
      object : Model {
        override val name: String = "coordinator-model"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {
            coordinatorModelCalls++
            emit(
              LlmResponse(
                content =
                  Content(
                    role = Role.MODEL,
                    parts =
                      listOf(
                        Part(
                          functionCall =
                            FunctionCall(
                              name = "helper",
                              id = "helper-call-1",
                              args = mapOf("request" to "check"),
                            )
                        )
                      ),
                  ),
                finishReason = FinishReason.STOP,
              )
            )
          }
      }

    val helper =
      LlmAgent(
        name = "helper",
        description = "Single-turn helper.",
        model = helperModel,
        tools = listOf(approveTool),
        mode = AgentMode.SINGLE_TURN,
      )
    val coordinator =
      LlmAgent(
        name = "coordinator",
        model = coordinatorModel,
        subAgents = listOf(helper),
        toolsets = listOf(coordinatorToolset),
        maxSteps = 1,
      )

    val app =
      App("replay_app", rootNode = coordinator, resumabilityConfig = ResumabilityConfig(true))
    InMemoryRunner(app = app).use { runner ->
      val firstEvents =
        runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "start")).toList()
      val approveCallId =
        firstEvents.flatMap { it.functionCalls() }.single { it.name == "approve" }.id
      val callsBeforeResume = coordinatorToolset.getToolsCalls

      val resumeEvents =
        runner
          .runAsync(
            "u",
            "s",
            newMessage =
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          name = "approve",
                          id = approveCallId,
                          response = mapOf("approved" to true),
                        )
                    )
                  ),
              ),
          )
          .toList()

      assertEquals(1, callsBeforeResume)
      assertEquals(1, coordinatorModelCalls)
      assertEquals(2, helperModelCalls)
      assertTrue(
        resumeEvents.any { event ->
          event.functionResponses().any {
            it.name == "helper" && it.response["result"] == "helper-approved"
          }
        }
      )
      assertEquals(1, coordinatorToolset.getToolsCalls - callsBeforeResume)
    }
  }

  @Test
  fun beforeModelCallback_appendToolsAddsAndOverridesToolsetTool_preservesPrecedence(): Unit =
    runBlocking {
      var toolsetSharedRuns = 0
      var overrideSharedRuns = 0
      var addedRuns = 0

      val toolsetShared =
        DummyTool(name = "shared", declares = true) { _, _ ->
          toolsetSharedRuns++
          "from-toolset"
        }
      val overrideShared =
        DummyTool(name = "shared", declares = true) { _, _ ->
          overrideSharedRuns++
          "from-callback"
        }
      val addedTool =
        DummyTool(name = "extra", declares = true) { _, _ ->
          addedRuns++
          "from-extra"
        }
      val toolset = CountingToolset(listOf(toolsetShared))

      val model =
        object : Model {
          override val name: String = "override-stream-model"

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {
              emit(
                LlmResponse(
                  content =
                    Content(
                      role = Role.MODEL,
                      parts =
                        listOf(
                          Part(
                            functionCall =
                              FunctionCall(name = "shared", id = "c-shared", args = emptyMap())
                          ),
                          Part(
                            functionCall =
                              FunctionCall(name = "extra", id = "c-extra", args = emptyMap())
                          ),
                        ),
                    ),
                  partial = true,
                )
              )
              emit(
                LlmResponse(
                  content =
                    Content(
                      role = Role.MODEL,
                      parts =
                        listOf(
                          Part(
                            functionCall =
                              FunctionCall(name = "shared", id = "c-shared", args = emptyMap())
                          ),
                          Part(
                            functionCall =
                              FunctionCall(name = "extra", id = "c-extra", args = emptyMap())
                          ),
                        ),
                    ),
                  partial = false,
                  finishReason = FinishReason.STOP,
                )
              )
            }
        }

      val agent =
        LlmAgent(
          name = "callback_override_agent",
          model = model,
          toolsets = listOf(toolset),
          maxSteps = 1,
          beforeModelCallbacks =
            listOf(
              BeforeModelCallback { _, request ->
                CallbackChoice.Continue(request.appendTools(listOf(overrideShared, addedTool)))
              }
            ),
        )

      val events =
        InMemoryRunner(agent = agent).use { runner ->
          runner
            .runAsync(
              userId = "u",
              sessionId = "s",
              newMessage = Content.fromText(Role.USER, "call both"),
              runConfig = RunConfig(streamingMode = StreamingMode.SSE),
            )
            .toList()
        }

      val responsesById =
        events.flatMap { it.functionResponses() }.associate { it.id to it.response["result"] }
      assertEquals(0, toolsetSharedRuns)
      assertEquals(1, overrideSharedRuns)
      assertEquals(1, addedRuns)
      assertEquals("from-callback", responsesById["c-shared"])
      assertEquals("from-extra", responsesById["c-extra"])
      assertEquals(1, toolset.getToolsCalls)
    }

  @Test
  fun beforeModelCallback_freshLlmRequest_stillDispatchesDirectAndToolsetTools(): Unit =
    runBlocking {
      var directRuns = 0
      var toolsetRuns = 0
      val directTool =
        DummyTool(name = "direct_tool", declares = true) { _, _ ->
          directRuns++
          "direct-ok"
        }
      val toolsetTool =
        DummyTool(name = "toolset_tool", declares = true) { _, _ ->
          toolsetRuns++
          "toolset-ok"
        }
      val toolset = CountingToolset(listOf(toolsetTool))
      var observedRequestToolCount = -1

      val model =
        object : Model {
          override val name: String = "fresh-request-model"

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {
              observedRequestToolCount = request.tools.size
              emit(
                LlmResponse(
                  content =
                    Content(
                      role = Role.MODEL,
                      parts =
                        listOf(
                          Part(
                            functionCall =
                              FunctionCall(name = "direct_tool", id = "c-direct", args = emptyMap())
                          ),
                          Part(
                            functionCall =
                              FunctionCall(
                                name = "toolset_tool",
                                id = "c-toolset",
                                args = emptyMap(),
                              )
                          ),
                        ),
                    ),
                  partial = false,
                  finishReason = FinishReason.STOP,
                )
              )
            }
        }

      val agent =
        LlmAgent(
          name = "fresh_request_agent",
          model = model,
          tools = listOf(directTool),
          toolsets = listOf(toolset),
          maxSteps = 1,
          beforeModelCallbacks =
            listOf(
              BeforeModelCallback { _, request ->
                CallbackChoice.Continue(LlmRequest(contents = request.contents))
              }
            ),
        )

      val events =
        InMemoryRunner(agent = agent).use { runner ->
          runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
        }

      assertEquals(0, observedRequestToolCount)
      assertEquals(1, directRuns)
      assertEquals(1, toolsetRuns)
      val responsesById =
        events.flatMap { it.functionResponses() }.associate { it.id to it.response["result"] }
      assertEquals("direct-ok", responsesById["c-direct"])
      assertEquals("toolset-ok", responsesById["c-toolset"])
      assertEquals(1, toolset.getToolsCalls)
    }

  @Test
  fun beforeModelCallback_breakWithFunctionCall_dispatchesToolsetToolWithSingleListing(): Unit =
    runBlocking {
      var toolRuns = 0
      var customToolRuns = 0
      val toolsetTool =
        DummyTool(name = "short_circuit_tool", declares = true) { _, _ ->
          toolRuns++
          "break-ok"
        }
      val customToolsetTool =
        NonRegisteringTool("short_circuit_custom") { _, _ ->
          customToolRuns++
          "break-custom-ok"
        }
      val toolset = CountingToolset(listOf(toolsetTool, customToolsetTool))
      var observedRegisteredNames: Set<String> = emptySet()
      var modelCalls = 0
      val model =
        object : Model {
          override val name: String = "unused-break-model"

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {
              modelCalls++
              emit(LlmResponse(content = Content.fromText(Role.MODEL, "unexpected")))
            }
        }

      val agent =
        LlmAgent(
          name = "break_agent",
          model = model,
          toolsets = listOf(toolset),
          maxSteps = 1,
          beforeModelCallbacks =
            listOf(
              BeforeModelCallback { _, request ->
                observedRegisteredNames = request.tools.keys
                CallbackChoice.Break(
                  LlmResponse(
                    content =
                      Content(
                        role = Role.MODEL,
                        parts =
                          listOf(
                            Part(
                              functionCall =
                                FunctionCall(
                                  name = "short_circuit_tool",
                                  id = "c-break",
                                  args = emptyMap(),
                                )
                            ),
                            Part(
                              functionCall =
                                FunctionCall(
                                  name = "short_circuit_custom",
                                  id = "c-break-custom",
                                  args = emptyMap(),
                                )
                            ),
                          ),
                      ),
                    finishReason = FinishReason.STOP,
                  )
                )
              }
            ),
        )

      val events =
        InMemoryRunner(agent = agent).use { runner ->
          runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
        }

      assertFalse("short_circuit_custom" in observedRegisteredNames)
      assertEquals(0, modelCalls)
      assertEquals(1, toolRuns)
      assertEquals(1, customToolRuns)
      val responsesById =
        events.flatMap { it.functionResponses() }.associate { it.id to it.response["result"] }
      assertEquals("break-ok", responsesById["c-break"])
      assertEquals("break-custom-ok", responsesById["c-break-custom"])
      assertEquals(1, toolset.getToolsCalls)
    }

  @Test
  fun nonRegisteringDirectAndToolsetTools_dispatchWithSingleToolsetListing(): Unit = runBlocking {
    var directRuns = 0
    var toolsetRuns = 0
    val directCustom =
      NonRegisteringTool("direct_custom") { _, _ ->
        directRuns++
        "direct-custom-ok"
      }
    val toolsetCustom =
      NonRegisteringTool("toolset_custom") { _, _ ->
        toolsetRuns++
        "toolset-custom-ok"
      }
    val toolset = CountingToolset(listOf(toolsetCustom))
    var observedRegisteredNames: Set<String> = emptySet()

    val model =
      object : Model {
        override val name: String = "non-registering-model"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {
            observedRegisteredNames = request.tools.keys
            emit(
              LlmResponse(
                content =
                  Content(
                    role = Role.MODEL,
                    parts =
                      listOf(
                        Part(
                          functionCall =
                            FunctionCall(name = "direct_custom", id = "c-dc", args = emptyMap())
                        ),
                        Part(
                          functionCall =
                            FunctionCall(name = "toolset_custom", id = "c-tc", args = emptyMap())
                        ),
                      ),
                  ),
                partial = false,
                finishReason = FinishReason.STOP,
              )
            )
          }
      }

    val agent =
      LlmAgent(
        name = "non_registering_agent",
        model = model,
        tools = listOf(directCustom),
        toolsets = listOf(toolset),
        maxSteps = 1,
      )

    val events =
      InMemoryRunner(agent = agent).use { runner ->
        runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "go")).toList()
      }

    assertFalse("direct_custom" in observedRegisteredNames)
    assertFalse("toolset_custom" in observedRegisteredNames)
    assertEquals(1, directRuns)
    assertEquals(1, toolsetRuns)
    val responsesById =
      events.flatMap { it.functionResponses() }.associate { it.id to it.response["result"] }
    assertEquals("direct-custom-ok", responsesById["c-dc"])
    assertEquals("toolset-custom-ok", responsesById["c-tc"])
    assertEquals(1, toolset.getToolsCalls)
  }

  @Test
  fun liveStreaming_nonRegisteringDirectAndToolsetTools_dispatchWithSingleToolsetListing(): Unit =
    runBlocking {
      var directRuns = 0
      var directSharedRuns = 0
      var toolsetRuns = 0
      var toolsetSharedRuns = 0

      val directCustom =
        NonRegisteringTool("live_direct_custom") { _, _ ->
          directRuns++
          "live-direct-ok"
        }
      val directShared =
        NonRegisteringTool("live_shared_custom") { _, _ ->
          directSharedRuns++
          "live-shared-direct-ok"
        }
      val toolsetCustom =
        NonRegisteringTool("live_toolset_custom") { _, _ ->
          toolsetRuns++
          "live-toolset-ok"
        }
      val toolsetShared =
        NonRegisteringTool("live_shared_custom") { _, _ ->
          toolsetSharedRuns++
          "live-shared-toolset-ok"
        }
      val toolset = CountingToolset(listOf(toolsetCustom, toolsetShared))

      val firstConnectionSteps =
        listOf(
          DummyLiveStep.Respond(
            LlmResponse(
              liveSessionResumptionUpdate =
                LiveServerSessionResumptionUpdate(newHandle = "h-nonreg", resumable = true)
            )
          ),
          DummyLiveStep.Respond(
            LlmResponse(
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(
                        functionCall =
                          FunctionCall(
                            name = "live_direct_custom",
                            id = "c-live-direct",
                            args = emptyMap(),
                          )
                      )
                    ),
                )
            )
          ),
          DummyLiveStep.AwaitSent("live_direct_custom answer") {
            it.hasFunctionResponse("c-live-direct", "live-direct-ok")
          },
          DummyLiveStep.Respond(
            LlmResponse(
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(
                        functionCall =
                          FunctionCall(
                            name = "live_shared_custom",
                            id = "c-live-shared",
                            args = emptyMap(),
                          )
                      )
                    ),
                )
            )
          ),
          DummyLiveStep.AwaitSent("live_shared_custom answer") {
            it.hasFunctionResponse("c-live-shared", "live-shared-toolset-ok")
          },
          DummyLiveStep.Respond(
            LlmResponse(
              content = Content.fromText(Role.MODEL, "after-first-nonreg"),
              partial = false,
              turnComplete = true,
            )
          ),
          DummyLiveStep.Fail(GenAiApiException(1006, "ConnectionClosed", "socket closed")),
        )

      val secondConnectionSteps =
        listOf(
          DummyLiveStep.Respond(
            LlmResponse(
              content =
                Content(
                  role = Role.MODEL,
                  parts =
                    listOf(
                      Part(
                        functionCall =
                          FunctionCall(
                            name = "live_toolset_custom",
                            id = "c-live-toolset",
                            args = emptyMap(),
                          )
                      )
                    ),
                )
            )
          ),
          DummyLiveStep.AwaitSent("live_toolset_custom answer") {
            it.hasFunctionResponse("c-live-toolset", "live-toolset-ok")
          },
          DummyLiveStep.Respond(
            LlmResponse(
              content = Content.fromText(Role.MODEL, "live-nonreg-done"),
              partial = false,
              turnComplete = true,
            )
          ),
        )

      val model = DummyLiveModel.perConnection(listOf(firstConnectionSteps, secondConnectionSteps))
      val queue = LiveRequestQueue()
      queue.sendContent(Content.fromText(Role.USER, "run live custom tools"))
      val agent =
        LlmAgent(
          name = "live_non_registering_agent",
          model = model,
          tools = listOf(directCustom, directShared),
          toolsets = listOf(toolset),
        )

      val events =
        InMemoryRunner(agent = agent).use { runner ->
          val collected = mutableListOf<Event>()
          runner.runLive("u", "s", queue).collect { event ->
            collected += event
            if (
              event.turnComplete && event.content?.parts?.singleOrNull()?.text == "live-nonreg-done"
            ) {
              queue.close()
            }
          }
          collected
        }

      assertEquals(2, model.connectRequests.size)
      val registeredNames = model.connectRequests[0].tools.keys
      assertFalse("live_direct_custom" in registeredNames)
      assertFalse("live_toolset_custom" in registeredNames)
      assertFalse("live_shared_custom" in registeredNames)
      assertEquals("h-nonreg", model.connectRequests[1].liveConnectConfig.sessionResumption?.handle)
      model.connections[0].assertAllWaitsMet()
      model.connections[1].assertAllWaitsMet()
      assertEquals(1, directRuns)
      assertEquals(0, directSharedRuns)
      assertEquals(1, toolsetSharedRuns)
      assertEquals(1, toolsetRuns)
      assertTrue(events.any { it.content?.parts?.singleOrNull()?.text == "live-nonreg-done" })
      assertEquals(1, toolset.getToolsCalls)
    }
}
