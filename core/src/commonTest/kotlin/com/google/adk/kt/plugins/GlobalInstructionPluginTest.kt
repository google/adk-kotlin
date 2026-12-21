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

package com.google.adk.kt.plugins

import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LiveRequest
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.toCallbackContext
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.State
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.EndStream
import com.google.adk.kt.testing.DummyLiveStep.Fail
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.connectionDrop
import com.google.adk.kt.testing.handleUpdate
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelTransferToAgentResponse
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.testing.wholeText
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.fail
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class GlobalInstructionPluginTest {

  @Test
  fun constructor_defaultName() {
    assertEquals("global_instruction", GlobalInstructionPlugin("Be brief.").name)
  }

  @Test
  fun constructor_textWithName_usesThatName() {
    assertEquals("custom", GlobalInstructionPlugin("Be brief.", name = "custom").name)
  }

  @Test
  fun constructor_providerWithName_usesThatName() {
    assertEquals("custom", GlobalInstructionPlugin({ "Be brief." }, name = "custom").name)
  }

  @Test
  fun constructor_providerValue_usesTheDefaultName() {
    val provider: suspend (ReadonlyContext) -> String? = { "Be brief." }

    assertEquals("global_instruction", GlobalInstructionPlugin(provider).name)
  }

  @Test
  fun beforeModel_noSystemInstruction_setsTheGlobalInstruction() = runBlocking {
    val request = GlobalInstructionPlugin("Be brief.").prepare(LlmRequest())

    assertEquals(
      Content(parts = listOf(Part(text = "Be brief."))),
      request.config.systemInstruction,
    )
  }

  @Test
  fun beforeModel_existingSystemInstruction_putsTheGlobalInstructionFirst() = runBlocking {
    val existing =
      Content(role = Role.SYSTEM, parts = listOf(Part(text = "First."), Part(text = "\n\nSecond.")))

    val request = GlobalInstructionPlugin("Be brief.").prepare(requestWith(existing))

    assertEquals(
      Content(
        role = Role.SYSTEM,
        parts =
          listOf(Part(text = "Be brief.\n\n"), Part(text = "First."), Part(text = "\n\nSecond.")),
      ),
      request.config.systemInstruction,
    )
  }

  @Test
  fun beforeModel_systemInstructionWithoutParts_getsOnlyTheGlobalInstruction() = runBlocking {
    val request =
      GlobalInstructionPlugin("Be brief.").prepare(requestWith(Content(role = Role.SYSTEM)))

    assertEquals(
      Content(role = Role.SYSTEM, parts = listOf(Part(text = "Be brief."))),
      request.config.systemInstruction,
    )
  }

  @Test
  fun beforeModel_emptyInstruction_leavesTheRequestUnchanged() = runBlocking {
    val original = requestWith(Content(parts = listOf(Part(text = "Agent instruction."))))

    assertSame(original, GlobalInstructionPlugin("").prepare(original))
  }

  @Test
  fun beforeModel_instructionResolvesToEmpty_leavesTheRequestUnchanged() = runBlocking {
    val original = LlmRequest()

    assertSame(original, GlobalInstructionPlugin("{nickname?}").prepare(original))
  }

  @Test
  fun beforeModel_fillsInSessionStatePlaceholders() = runBlocking {
    val session = sessionWithState("user_name" to "Alice")

    val request =
      GlobalInstructionPlugin("Address {user_name} by name.{nickname?}")
        .prepare(LlmRequest(), session)

    assertEquals("Address Alice by name.", request.config.systemInstruction?.text())
  }

  @Test
  fun beforeModel_dollarEscapedPlaceholders_keepsDollarBraceLiteralOnlyWhenSet() = runBlocking {
    val session = sessionWithState("price" to "9.99")
    val plugin = GlobalInstructionPlugin("Price: ${'$'}{price}")

    val byDefault = plugin.prepare(LlmRequest(), session)
    val keepEscaped =
      plugin.prepare(LlmRequest(), session, RunConfig(dollarEscapedPlaceholders = true))

    assertEquals("Price: ${'$'}9.99", byDefault.config.systemInstruction?.text())
    assertEquals("Price: ${'$'}{price}", keepEscaped.config.systemInstruction?.text())
  }

  @Test
  fun beforeModel_missingStateVariable_throws() = runBlocking {
    val plugin = GlobalInstructionPlugin("Address {user_name} by name.")

    val thrown = assertFailsWith<IllegalArgumentException> { plugin.prepare(LlmRequest()) }

    assertEquals("Context variable not found: `user_name`.", thrown.message)
  }

  @Test
  fun beforeModel_provider_appliesTheInstructionAsIs() = runBlocking {
    val plugin = GlobalInstructionPlugin({ context -> "Help {user_name}, id ${context.userId}." })

    val request = plugin.prepare(LlmRequest(), sessionWithState("user_name" to "Alice"))

    assertEquals("Help {user_name}, id test_user_id.", request.config.systemInstruction?.text())
  }

  @Test
  fun beforeModel_providerReturnsNull_leavesTheRequestUnchanged() = runBlocking {
    val original = LlmRequest()

    assertSame(original, GlobalInstructionPlugin({ null }).prepare(original))
  }

  @Test
  fun runAsync_everyAgentGetsTheGlobalInstructionFirst() = runBlocking {
    val systemInstructions = mutableMapOf<String, Content?>()
    fun model(agentName: String, response: LlmResponse) =
      DummyModel("mock-model") { request ->
        systemInstructions[agentName] = request.config.systemInstruction
        flowOf(response)
      }
    val helperAgent =
      LlmAgent(
        name = "helper",
        model = model("helper", LlmResponse(content = modelMessage("Done."))),
        instruction = Instruction("Helper instruction."),
      )
    val rootAgent =
      LlmAgent(
        name = "root",
        model = model("root", modelTransferToAgentResponse("helper")),
        instruction = Instruction("Root instruction."),
        subAgents = listOf(helperAgent),
      )

    val events =
      InMemoryRunner(
          agent = rootAgent,
          plugins = listOf(GlobalInstructionPlugin("You work for Acme.")),
        )
        .runAsync(userId = "user1", sessionId = "session1", newMessage = userMessage("Hi"))
        .toList()

    assertEquals("Done.", events.last().content?.text())
    val root = systemInstructions.getValue("root")
    assertEquals(Part(text = "You work for Acme.\n\n"), root?.parts?.first())
    assertContains(root?.text().orEmpty(), "Root instruction.")
    val helper = systemInstructions.getValue("helper")
    assertEquals(Part(text = "You work for Acme.\n\n"), helper?.parts?.first())
    assertContains(helper?.text().orEmpty(), "Helper instruction.")
  }

  @Test
  fun runLive_connectionOpensWithTheGlobalInstructionsFirst() = runBlocking {
    val model = DummyLiveModel(listOf(wholeText("Hi."), EndStream))
    val agent =
      LlmAgent(name = "root", model = model, instruction = Instruction("Root instruction."))
    val plugins =
      listOf(
        GlobalInstructionPlugin("You work for Acme."),
        GlobalInstructionPlugin({ "Be brief." }, name = "rules"),
      )

    val unusedEvents =
      InMemoryRunner(agent = agent, plugins = plugins)
        .runLive("user1", "session1", LiveRequestQueue())
        .toList()

    val instruction = model.connectRequests.single().config.systemInstruction
    // Each plugin prepends in turn, as their before-model callbacks do on a model call.
    assertEquals(
      listOf(Part(text = "Be brief.\n\n"), Part(text = "You work for Acme.\n\n")),
      instruction?.parts?.take(2),
    )
    assertContains(instruction?.text().orEmpty(), "Root instruction.")
  }

  @Test
  fun runLive_transfer_eachAgentConnectsWithItsGlobalInstruction() = runBlocking {
    val childModel = DummyLiveModel(listOf(wholeText("Sunny."), EndStream))
    val child =
      LlmAgent(
        name = "weather_agent",
        model = childModel,
        instruction = Instruction("Report the weather."),
      )
    val parentModel =
      DummyLiveModel(listOf(Respond(modelTransferToAgentResponse("weather_agent")), EndStream))
    val parent =
      LlmAgent(
        name = "router",
        model = parentModel,
        instruction = Instruction("Route the user."),
        subAgents = listOf(child),
      )
    val plugin = GlobalInstructionPlugin({ context -> "You speak for ${context.agentName}." })

    val unusedEvents =
      InMemoryRunner(agent = parent, plugins = listOf(plugin))
        .runLive("user1", "session1", LiveRequestQueue())
        .toList()

    val parentInstruction = parentModel.connectRequests.single().config.systemInstruction
    assertEquals(Part(text = "You speak for router.\n\n"), parentInstruction?.parts?.first())
    val childInstruction = childModel.connectRequests.single().config.systemInstruction
    assertEquals(Part(text = "You speak for weather_agent.\n\n"), childInstruction?.parts?.first())
    assertContains(childInstruction?.text().orEmpty(), "Report the weather.")
  }

  @Test
  fun runLive_resumedConnection_opensWithTheGlobalInstructionOnce() = runBlocking {
    val model =
      DummyLiveModel.perConnection(
        listOf(
          listOf(Respond(handleUpdate("h1")), Fail(connectionDrop())),
          listOf(wholeText("Back."), EndStream),
        )
      )
    val agent = LlmAgent(name = "root", model = model)
    val queue = LiveRequestQueue()

    val unusedEvents =
      InMemoryRunner(agent = agent, plugins = listOf(GlobalInstructionPlugin("You work for Acme.")))
        .runLive("user1", "session1", queue)
        .closingAfter(queue, "Back.")
        .toList()

    val requests = model.connectRequests
    assertEquals("h1", requests.last().liveConnectConfig.sessionResumption?.handle)
    assertEquals(
      listOf(1, 1),
      requests.map { it.config.systemInstruction.timesSaying("You work for Acme.") },
    )
  }

  @Test
  fun runLive_screenedInput_getsTheGlobalInstructionOnceAndConnectingRunsNoCallback() =
    runBlocking {
      val screened = mutableListOf<LlmRequest>()
      val recorder =
        object : Plugin {
          override val name = "recorder"

          override suspend fun beforeModel(
            context: CallbackContext,
            request: LlmRequest,
          ): CallbackChoice<LlmRequest, LlmResponse> {
            screened += request
            return CallbackChoice.Continue(request)
          }
        }
      val model =
        DummyLiveModel(
          listOf(
            AwaitSent("the user's question") { it is ContentInput && it.content.text() == "Hi?" },
            wholeText("Hello."),
            EndStream,
          )
        )
      val agent = LlmAgent(name = "root", model = model)
      val queue = LiveRequestQueue().apply { sendContent(userMessage("Hi?")) }
      val plugins = listOf(GlobalInstructionPlugin("You work for Acme."), recorder)

      val unusedEvents =
        InMemoryRunner(agent = agent, plugins = plugins)
          .runLive("user1", "session1", queue)
          .toList()

      // Only the user's input reaches the before-model callbacks, never the connection's request.
      val request = screened.single()
      assertEquals("Hi?", request.contents.single().text())
      assertEquals(1, request.config.systemInstruction.timesSaying("You work for Acme."))
      assertEquals(
        1,
        model.connectRequests.single().config.systemInstruction.timesSaying("You work for Acme."),
      )
    }

  @Test
  fun runLive_missingStateVariable_failsBeforeConnecting() = runBlocking {
    val model = DummyLiveModel(listOf(wholeText("Hi."), EndStream))
    val plugin = GlobalInstructionPlugin("Address {user_name} by name.")
    val runner =
      InMemoryRunner(agent = LlmAgent(name = "root", model = model), plugins = listOf(plugin))

    val thrown =
      assertFailsWith<IllegalArgumentException> {
        runner.runLive("user1", "session1", LiveRequestQueue()).toList()
      }

    assertEquals("Context variable not found: `user_name`.", thrown.message)
    assertEquals(emptyList(), model.connectRequests)
  }

  @Test
  fun runLive_stateChangedBeforeResume_resumesWithTheInstructionsItOpenedWith() = runBlocking {
    val model = droppingAfterTheUserAudio()
    val runner = modeRunner(model)
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(audio, stateDelta = mapOf("mode" to "beta")))

    val unusedEvents =
      runner.runLive("user1", "session1", queue).closingAfter(queue, "Back.").toList()

    val (opened, resumed) = model.connectRequests
    assertEquals("h1", resumed.liveConnectConfig.sessionResumption?.handle)
    assertEquals(opened.config.systemInstruction, resumed.config.systemInstruction)
    assertContains(resumed.config.systemInstruction?.text().orEmpty(), "Global knows alpha.")
    assertContains(resumed.config.systemInstruction?.text().orEmpty(), "Agent knows alpha.")
  }

  @Test
  fun runLive_stateKeyRemovedBeforeResume_stillResumes() = runBlocking {
    val model = droppingAfterTheUserAudio()
    val runner = modeRunner(model)
    val queue = LiveRequestQueue()
    queue.send(LiveRequest(audio, stateDelta = mapOf("mode" to State.REMOVED)))

    val events = runner.runLive("user1", "session1", queue).closingAfter(queue, "Back.").toList()

    assertEquals(2, model.connectRequests.size)
    assertContains(events.mapNotNull { it.content?.text() }, "Back.")
  }

  @Test
  fun runLive_failedReopens_resolveTheGlobalInstructionOnce() = runBlocking {
    var globalCalls = 0
    var agentCalls = 0
    val live =
      DummyLiveModel.perConnection(
        listOf(
          listOf(Respond(handleUpdate("h1")), Fail(connectionDrop())),
          listOf(wholeText("Back."), EndStream),
        )
      )
    val model = FailingOpensModel(live, failingOpens = setOf(2, 3))
    val agent =
      LlmAgent(
        name = "root",
        model = model,
        instruction =
          Instruction {
            agentCalls++
            Content(parts = listOf(Part(text = "Agent.")))
          },
      )
    val plugin =
      GlobalInstructionPlugin({
        globalCalls++
        "Global."
      })
    val queue = LiveRequestQueue()

    val unusedEvents =
      InMemoryRunner(agent = agent, plugins = listOf(plugin))
        .runLive("user1", "session1", queue)
        .closingAfter(queue, "Back.")
        .toList()

    assertEquals(4, model.opens)
    assertEquals(1, agentCalls)
    assertEquals(1, globalCalls)
  }

  /** A live model whose first connection hands out a handle and drops after the user's audio. */
  private fun droppingAfterTheUserAudio(): DummyLiveModel =
    DummyLiveModel.perConnection(
      listOf(
        listOf(
          Respond(handleUpdate("h1")),
          AwaitSent("the user's audio") { it is RealtimeInput },
          Fail(connectionDrop()),
        ),
        listOf(wholeText("Back."), EndStream),
      )
    )

  /** A runner whose global and agent instructions both read `mode`, which starts as `alpha`. */
  private suspend fun modeRunner(model: DummyLiveModel): InMemoryRunner {
    val agent =
      LlmAgent(name = "root", model = model, instruction = Instruction("Agent knows {mode}."))
    val runner =
      InMemoryRunner(
        agent = agent,
        plugins = listOf(GlobalInstructionPlugin("Global knows {mode}.")),
      )
    val unusedSession =
      runner.sessionService.createSession(
        SessionKey(runner.appName, "user1", "session1"),
        mapOf("mode" to "alpha"),
      )
    return runner
  }

  /** Closes [queue] once the model says [text], so a run that still holds a handle ends. */
  private fun Flow<Event>.closingAfter(queue: LiveRequestQueue, text: String): Flow<Event> =
    onEach {
      if (it.content?.text() == text) queue.close()
    }

  /** Fails the opens numbered in [failingOpens], counting from 1, with a dropped socket. */
  private class FailingOpensModel(
    private val live: DummyLiveModel,
    private val failingOpens: Set<Int>,
  ) : Model {
    override val name = "failing-opens"

    var opens = 0
      private set

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flowOf()

    override suspend fun connect(request: LlmRequest): LiveConnection {
      opens++
      if (opens in failingOpens) throw connectionDrop()
      return live.connect(request)
    }
  }

  private fun Content?.timesSaying(text: String): Int = this?.text().orEmpty().split(text).size - 1

  private fun requestWith(systemInstruction: Content): LlmRequest =
    LlmRequest(config = GenerateContentConfig(systemInstruction = systemInstruction))

  private fun sessionWithState(vararg entries: Pair<String, Any>): Session =
    testSession().copy(state = State(mapOf(*entries)))

  private suspend fun GlobalInstructionPlugin.prepare(
    request: LlmRequest,
    session: Session = testSession(),
    runConfig: RunConfig? = RunConfig(),
  ): LlmRequest {
    val context =
      testInvocationContext(session = session, runConfig = runConfig).toCallbackContext()
    return when (val choice = beforeModel(context, request)) {
      is CallbackChoice.Continue -> choice.value
      is CallbackChoice.Break -> fail("Expected the plugin to let the model call proceed.")
    }
  }

  companion object {
    // Audio, unlike text, is not screened, so only the resume reads the changed state.
    private val audio = RealtimeInput.Audio(Blob(mimeType = "audio/pcm", data = byteArrayOf(7)))
  }
}
