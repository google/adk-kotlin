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
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.Fail
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.capturingLogs
import com.google.adk.kt.testing.connectionDrop
import com.google.adk.kt.testing.goAway
import com.google.adk.kt.testing.handleUpdate
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.turnComplete
import com.google.adk.kt.testing.turnCompleteStep
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.workflow.Edge
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.node
import com.google.genai.kotlin.GenAiApiException
import java.util.logging.Level
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class LlmAgentLoggingTest {

  @Test
  fun runLive_idleReconnectsBetweenRefusals_logTheActiveCount() = runTest {
    // Arrange: connects 1, 2, 4, 7, 8 and 10 open and drop with no turn; the rest are refused.
    val opens = setOf(1, 2, 4, 7, 8, 10)
    val opener =
      DummyLiveModel.perConnection(
        listOf(listOf(Respond(handleUpdate("h-1")), Fail(connectionDrop()))),
        afterScripts = listOf(Fail(connectionDrop())),
      )
    var connects = 0
    val model =
      object : Model {
        override val name = "refuses-some-connects"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
          flow {}

        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          if (connects !in opens) {
            throw IllegalStateException("The live session failed to open.", connectionDrop())
          }
          return opener.connect(request)
        }
      }
    val runner = InMemoryRunner(LlmAgent(name = "live_agent", model = model))

    // Act
    val (failure, records) =
      capturingLogs(LlmAgentTurn::class.java.name, Level.INFO) {
        assertFailsWith<GenAiApiException> { runner.runLive("u", "s", LiveRequestQueue()).toList() }
      }

    // Assert: connect 10 is the fifth idle reconnect, so its drop ends the run.
    assertEquals(1006, failure.code)
    assertEquals(10, connects)
    // A refusal after an idle reconnect counts attempts again rather than repeat an idle number.
    val counts =
      listOf(
        "attempt 1",
        "idle reconnect 2",
        "attempt 2",
        "idle reconnect 3",
        "attempt 2",
        "attempt 3",
        "idle reconnect 4",
        "idle reconnect 5",
        "attempt 2",
      )
    assertEquals(
      counts.map { "Reconnecting the live session ($it of 5). Close code 1006." },
      records.map { it.message.orEmpty() }.filter { it.startsWith("Reconnecting") },
    )
  }

  @Test
  fun runAsync_outputSchemaMismatch_logsWithoutModelOutput() = runBlocking {
    // Arrange: a schema error on this valid JSON would quote the value.
    val secret = "private-model-text"
    val rawOutput = """{"n": "$secret"}"""
    val schema = Schema(type = Type.OBJECT, properties = mapOf("n" to Schema(type = Type.INTEGER)))
    val model =
      DummyModel.createSequential(
        "gemini-2.0-flash",
        listOf(LlmResponse(content = modelMessage(rawOutput))),
      )
    val agent =
      LlmAgent(name = "test-agent", model = model, outputSchema = schema, outputKey = "result")
    val session = InMemorySessionService().createSession(SessionKey("app", "user", "session"))
    val context = InvocationContext(agent = agent, session = session, runConfig = null)

    // Act
    val (events, records) =
      capturingLogs(LlmAgent::class.java.name, Level.SEVERE) { agent.runAsync(context).toList() }

    // Assert: the raw text is still saved and the mismatch still logged, without the model's text.
    assertEquals(rawOutput, events.single().actions.stateDelta["result"])
    assertTrue(records.isNotEmpty())
    for (record in records) {
      assertFalse(secret in record.message.orEmpty())
      assertFalse(
        generateSequence(record.thrown) { it.cause }.any { secret in it.message.orEmpty() }
      )
    }
  }

  @Test
  fun runLive_outputSchema_warnsThatLiveModeDoesNotSupportIt() {
    val agent =
      LlmAgent(name = "reporter", model = DummyLiveModel(emptyList()), outputSchema = REPORT)

    assertEquals(listOf(OUTPUT_SCHEMA_WARNING), liveRunWarnings(agent))
  }

  @Test
  fun runLive_outputSchemaAcrossARestartedSession_warnsOnce() {
    // A go-away without a resumption handle restarts the session, which prepares its request again.
    val model =
      DummyLiveModel.perConnection(listOf(listOf(Respond(goAway())), listOf(turnCompleteStep())))
    val agent = LlmAgent(name = "reporter", model = model, outputSchema = REPORT)

    val warnings = liveRunWarnings(agent, LiveRequestQueue())

    assertEquals(2, model.connections.size)
    assertEquals(listOf(OUTPUT_SCHEMA_WARNING), warnings)
  }

  @Test
  fun runLive_taskNodeWithOutputSchema_doesNotWarn() {
    // A task agent reports its structured output through finish_task, which works live too.
    val finish = modelFunctionCallResponse("finish_task", mapOf("answer" to "42"))
    val model = DummyLiveModel(listOf(Respond(finish)))
    val writer =
      LlmAgent(name = "writer", model = model, outputSchema = REPORT, mode = AgentMode.TASK)
    val starter =
      node<Any?, Any?>("starter", rerunOnResume = true) { context, _ -> context.runNode(writer) }
    val app =
      App(appName = "app", rootNode = Workflow(name = "wf", edges = listOf(Edge(Start, starter))))

    val (events, records) =
      capturingLogs(LlmAgent::class.java.name, Level.WARNING) {
        runBlocking {
          withTimeout(5.seconds) {
            InMemoryRunner(app = app).runLive("u", "s", LiveRequestQueue()).toList()
          }
        }
      }

    assertEquals(1, model.connections.size)
    assertTrue(events.any { it.output == mapOf("answer" to "42") })
    assertEquals(emptyList(), records.map { it.message })
  }

  @Test
  fun runLive_noOutputSchema_doesNotWarn() {
    val agent = LlmAgent(name = "replier", model = DummyLiveModel(emptyList()))

    assertEquals(emptyList(), liveRunWarnings(agent))
  }

  @Test
  fun runLive_requestPreparationEndsInvocation_doesNotWarn() {
    val stopper =
      object : BaseTool(name = "stopper", description = "ends the invocation") {
        override fun declaration(): FunctionDeclaration? = null

        override suspend fun processLlmRequest(
          toolContext: ToolContext,
          llmRequest: LlmRequest,
        ): LlmRequest {
          toolContext.endInvocation()
          return llmRequest
        }

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
          emptyMap<String, Any?>()
      }
    val model = DummyLiveModel(emptyList())
    val agent =
      LlmAgent(name = "reporter", model = model, tools = listOf(stopper), outputSchema = REPORT)

    val warnings = liveRunWarnings(agent, LiveRequestQueue())

    assertEquals(0, model.connections.size)
    assertEquals(emptyList(), warnings)
  }

  @Test
  fun runLive_saveLiveBlobWithUnsavedBlobs_warnsOncePerKindAcrossARestart(): Unit = runBlocking {
    // Arrange: both sides send video; a go-away with no handle restarts the turn and its manager.
    val queue = LiveRequestQueue()
    val frame = RealtimeInput.Video(Blob(mimeType = "video/mp4", data = byteArrayOf(1)))
    val video = Blob(mimeType = "video/mp4", data = byteArrayOf(2))
    fun connection(end: LlmResponse) =
      listOf(
        AwaitSent("the caller's frame") { it is RealtimeInput.Video },
        Respond(LlmResponse(content = modelMessage(Part(inlineData = video)))),
        Respond(end),
      )
    val model =
      DummyLiveModel.perConnection(
        listOf(connection(goAway()), connection(turnComplete())),
        onConnect = { queue.sendRealtime(frame) },
      )
    val runner = InMemoryRunner(agent = LlmAgent(name = "agent", model = model))

    // Act
    val (_, records) =
      capturingLogs(AudioCacheManager::class.java.name, Level.WARNING) {
        withTimeout(5.seconds) {
          runner
            .runLive("u", "s", queue, RunConfig(live = LiveRunConfig(saveLiveBlob = true)))
            .onEach { if (it.turnComplete) queue.close() }
            .toList()
        }
      }

    // Assert: the restart opened a second connection, which repeated neither warning.
    assertEquals(2, model.connections.size)
    assertEquals(
      listOf(
        "Not saving RealtimeInput.Video live blobs of media type video",
        "Not saving model live blobs of media type video",
      ),
      records.map { it.message.orEmpty().substringBefore(':') },
    )
  }

  /** The warnings [agent] logs on a live run that hangs up on [queue] once a turn completes. */
  private fun liveRunWarnings(
    agent: LlmAgent,
    queue: LiveRequestQueue = LiveRequestQueue().apply { close() },
  ): List<String?> {
    val (_, records) =
      capturingLogs(LlmAgent::class.java.name, Level.WARNING) {
        runBlocking {
          withTimeout(5.seconds) {
            InMemoryRunner(agent = agent)
              .runLive("u", "s", queue)
              .onEach { if (it.turnComplete) queue.close() }
              .toList()
          }
        }
      }
    return records.map { it.message }
  }

  private companion object {
    val REPORT =
      Schema(type = Type.OBJECT, properties = mapOf("answer" to Schema(type = Type.STRING)))

    const val OUTPUT_SCHEMA_WARNING =
      "Agent reporter sets outputSchema, which is not supported in live mode. To capture " +
        "structured data during a live session, give the agent a tool that writes it to session " +
        "state."
  }
}
