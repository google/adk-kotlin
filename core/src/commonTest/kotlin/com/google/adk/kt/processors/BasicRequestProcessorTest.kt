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

package com.google.adk.kt.processors

import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LiveRunConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.LoopAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.agents.openLiveRun
import com.google.adk.kt.models.LlmCapabilities
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.Model
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.types.ActivityHandling
import com.google.adk.kt.types.AudioTranscriptionConfig
import com.google.adk.kt.types.AvatarConfig
import com.google.adk.kt.types.ContextWindowCompressionConfig
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.LiveConnectConfig
import com.google.adk.kt.types.MediaResolution
import com.google.adk.kt.types.Modality
import com.google.adk.kt.types.ProactivityConfig
import com.google.adk.kt.types.RealtimeInputConfig
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.TranslationConfig
import com.google.adk.kt.types.Type
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.Test

private const val MODEL = "gemini-live-test"

class BasicRequestProcessorTest {

  private val outputSchema =
    Schema(type = Type.OBJECT, properties = mapOf("answer" to Schema(type = Type.STRING)))

  @Test
  fun run_withAgentFields_setsModelAndConfigOnRequest() = runBlocking {
    val model = DummyModel("gemini")
    val config = GenerateContentConfig()
    val agent = LlmAgent(name = "test", model = model, generateContentConfig = config)
    val session = testSession()
    val context = InvocationContext(session = session, runConfig = null, agent = agent)
    var request = LlmRequest()

    val processor = BasicRequestProcessor()
    request = processor.process(context, request)

    assertEquals(model, request.model)
    assertEquals(config, request.config)
  }

  @Test
  fun run_withOutputSchemaAndNoTools_setsResponseSchema() = runBlocking {
    val agent =
      LlmAgent(name = "test", model = DummyModel("gemini-2.0-flash"), outputSchema = outputSchema)
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertEquals(outputSchema, request.config.responseSchema)
    assertEquals("application/json", request.config.responseMimeType)
  }

  @Test
  fun run_withOutputSchemaAndTools_gemini2Model_doesNotSetResponseSchema() = runBlocking {
    // Gemini 2.x cannot use a response schema together with tools, so the schema is left for the
    // OutputSchemaProcessor workaround instead of being set on the request config here.
    val agent =
      LlmAgent(
        name = "test",
        model = DummyModel("gemini-2.0-flash"),
        tools = listOf(DummyTool("my_tool")),
        outputSchema = outputSchema,
      )
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertNull(request.config.responseSchema)
    assertNull(request.config.responseMimeType)
  }

  @Test
  fun run_withOutputSchemaAndTools_supportedModel_setsResponseSchema() = runBlocking {
    // Gemini 3.x supports a response schema together with tools, so the schema is applied directly.
    val agent =
      LlmAgent(
        name = "test",
        model = DummyModel("gemini-3.0-pro"),
        tools = listOf(DummyTool("my_tool")),
        outputSchema = outputSchema,
      )
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertEquals(outputSchema, request.config.responseSchema)
    assertEquals("application/json", request.config.responseMimeType)
  }

  @Test
  fun run_withOutputSchemaAndSubAgents_gemini2Model_doesNotSetResponseSchema() = runBlocking {
    // An agent with sub-agents gets a `transfer_to_agent` tool injected later by
    // AgentTransferProcessor. On Gemini 2.x that tool is incompatible with a response schema, so
    // the
    // schema must be left for the OutputSchemaProcessor workaround even though no explicit tools
    // are
    // declared.
    val agent =
      LlmAgent(
        name = "parent",
        model = DummyModel("gemini-2.0-flash"),
        outputSchema = outputSchema,
        subAgents = listOf(LlmAgent(name = "child", model = DummyModel("gemini-2.0-flash"))),
      )
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertNull(request.config.responseSchema)
    assertNull(request.config.responseMimeType)
  }

  @Test
  fun run_withOutputSchemaAndSubAgents_gemini2ModelOnALiveRun_doesNotSetResponseSchema() =
    runBlocking {
      // Live runs offer transfer_to_agent too, which Gemini 2.x can't combine with a schema.
      val agent =
        LlmAgent(
          name = "parent",
          model = DummyModel("gemini-2.0-flash"),
          outputSchema = outputSchema,
          subAgents = listOf(LlmAgent(name = "child", model = DummyModel("gemini-2.0-flash"))),
        )
      val context =
        InvocationContext(session = testSession(), runConfig = null, agent = agent).apply {
          openLiveRun(LiveRequestQueue())
        }

      val request = BasicRequestProcessor().process(context, LlmRequest())

      assertNull(request.config.responseSchema)
      assertNull(request.config.responseMimeType)
    }

  @Test
  fun run_withOutputSchemaAndAWorkflowSubAgentOnALiveRun_setsResponseSchema() = runBlocking {
    // A LoopAgent has no live run, so it is not offered and the schema applies directly.
    val agent =
      LlmAgent(
        name = "parent",
        model = DummyModel("gemini-2.0-flash"),
        outputSchema = outputSchema,
        subAgents =
          listOf(
            LoopAgent(
              name = "workflow",
              subAgents = listOf(LlmAgent(name = "step", model = DummyModel("gemini-2.0-flash"))),
            )
          ),
      )
    val context =
      InvocationContext(session = testSession(), runConfig = null, agent = agent).apply {
        openLiveRun(LiveRequestQueue())
      }

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertEquals(outputSchema, request.config.responseSchema)
    assertEquals("application/json", request.config.responseMimeType)
  }

  @Test
  fun run_withOutputSchemaOnALiveSequentialStep_doesNotSetResponseSchema() = runBlocking {
    // A live step is offered task_completed, which Gemini 2.x can't combine with a response schema.
    val step =
      LlmAgent(name = "step", model = DummyModel("gemini-2.0-flash"), outputSchema = outputSchema)
    val unused = SequentialAgent(name = "workflow", subAgents = listOf(step))
    val context =
      InvocationContext(session = testSession(), runConfig = null, agent = step).apply {
        openLiveRun(LiveRequestQueue())
      }

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertNull(request.config.responseSchema)
    assertNull(request.config.responseMimeType)
  }

  @Test
  fun run_withOutputSchemaAndSubAgents_supportedModel_setsResponseSchema() = runBlocking {
    // Gemini 3.x supports a response schema together with tools (including transfer_to_agent), so
    // the schema is applied directly even though sub-agents are present.
    val agent =
      LlmAgent(
        name = "parent",
        model = DummyModel("gemini-3.0-pro"),
        outputSchema = outputSchema,
        subAgents = listOf(LlmAgent(name = "child", model = DummyModel("gemini-3.0-pro"))),
      )
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertEquals(outputSchema, request.config.responseSchema)
    assertEquals("application/json", request.config.responseMimeType)
  }

  @Test
  fun run_withDefaultRunConfig_deliversTranscriptionToLiveConnectConfig() = runBlocking {
    // Asserts arrival, not the default's value: without the copy it never reaches the connection.
    val agent = LlmAgent(name = "test", model = DummyModel("gemini-2.0-flash-live"))
    val context = InvocationContext(session = testSession(), runConfig = RunConfig(), agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertEquals(AudioTranscriptionConfig(), request.liveConnectConfig.outputAudioTranscription)
    assertEquals(AudioTranscriptionConfig(), request.liveConnectConfig.inputAudioTranscription)
  }

  @Test
  fun run_withPopulatedRunConfig_copiesEveryLiveField() = runBlocking {
    val settings =
      LiveRunConfig(
        responseModalities = listOf(Modality.AUDIO),
        speechConfig = SpeechConfig(languageCode = "en-US"),
        outputAudioTranscription = AudioTranscriptionConfig(languageCodes = listOf("en-US")),
        inputAudioTranscription = AudioTranscriptionConfig(languageCodes = listOf("fr-FR")),
        realtimeInputConfig =
          RealtimeInputConfig(activityHandling = ActivityHandling.NO_INTERRUPTION),
        explicitVadSignal = true,
        translationConfig = TranslationConfig(targetLanguageCode = "es"),
        enableAffectiveDialog = true,
        proactivity = ProactivityConfig(proactiveAudio = true),
        sessionResumption = SessionResumptionConfig(handle = "resumption-handle"),
        contextWindowCompression = ContextWindowCompressionConfig(triggerTokens = 1024L),
        avatarConfig = AvatarConfig(avatarName = "avatar-1"),
      )
    val runConfig = RunConfig(live = settings)
    val agent = LlmAgent(name = "test", model = DummyModel("gemini-2.0-flash-live"))
    val context = InvocationContext(session = testSession(), runConfig = runConfig, agent = agent)

    val live = BasicRequestProcessor().process(context, LlmRequest()).liveConnectConfig

    assertEquals(settings.responseModalities, live.responseModalities)
    assertEquals(settings.speechConfig, live.speechConfig)
    assertEquals(settings.outputAudioTranscription, live.outputAudioTranscription)
    assertEquals(settings.inputAudioTranscription, live.inputAudioTranscription)
    assertEquals(settings.realtimeInputConfig, live.realtimeInputConfig)
    assertEquals(settings.explicitVadSignal, live.explicitVadSignal)
    assertEquals(settings.translationConfig, live.translationConfig)
    assertEquals(settings.enableAffectiveDialog, live.enableAffectiveDialog)
    assertEquals(settings.proactivity, live.proactivity)
    assertEquals(settings.sessionResumption, live.sessionResumption)
    assertEquals(settings.contextWindowCompression, live.contextWindowCompression)
    assertEquals(settings.avatarConfig, live.avatarConfig)
  }

  @Test
  fun run_customModelWithoutAffectiveDialogAndProactivity_leavesThemUnset() = runBlocking {
    // The model's capabilities decide, so an alias can opt out of what its setup would refuse.
    val model =
      object : Model by DummyModel("my-live-alias") {
        override val capabilities = LlmCapabilities(liveAffectiveDialogAndProactivity = false)
      }

    val live = liveConnectConfigWithDialogSettings(model)

    assertNull(live.enableAffectiveDialog)
    assertNull(live.proactivity)
  }

  @Test
  fun run_gemini3LiveNameWithDefaultCapabilities_passesAffectiveDialogAndProactivityThrough() =
    runBlocking {
      // Only the capabilities are read, so a name that would derive false changes nothing here.
      val model =
        object : Model by DummyModel("gemini-3.8-live") {
          override val capabilities = LlmCapabilities()
        }

      val live = liveConnectConfigWithDialogSettings(model)

      assertEquals(true, live.enableAffectiveDialog)
      assertEquals(ProactivityConfig(proactiveAudio = true), live.proactivity)
    }

  /**
   * Builds the live config of an agent on [model] that asks for affective dialog and proactivity.
   */
  private suspend fun liveConnectConfigWithDialogSettings(model: Model): LiveConnectConfig {
    val runConfig =
      RunConfig(
        live =
          LiveRunConfig(
            enableAffectiveDialog = true,
            proactivity = ProactivityConfig(proactiveAudio = true),
          )
      )
    val agent = LlmAgent(name = "test", model = model)
    val context = InvocationContext(session = testSession(), runConfig = runConfig, agent = agent)
    return BasicRequestProcessor().process(context, LlmRequest()).liveConnectConfig
  }

  @Test
  fun run_withAnyLiveModel_passesRequestedResponseModalitiesThrough() = runBlocking {
    // As in ADK Python: the list is passed through on every model, so a model that cannot answer in
    // text refuses the setup instead of silently answering in audio.
    val runConfig = RunConfig(live = LiveRunConfig(responseModalities = listOf(Modality.TEXT)))
    val agent = LlmAgent(name = "test", model = DummyModel(MODEL))
    val context = InvocationContext(session = testSession(), runConfig = runConfig, agent = agent)

    val live = BasicRequestProcessor().process(context, LlmRequest()).liveConnectConfig

    assertEquals(listOf(Modality.TEXT), live.responseModalities)
  }

  @Test
  fun run_withNullRunConfig_appliesNoRunConfigSettings() = runBlocking {
    val agent = LlmAgent(name = "test", model = DummyModel("gemini-2.0-flash-live"))
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val request = BasicRequestProcessor().process(context, LlmRequest())

    assertEquals(LiveConnectConfig(), request.liveConnectConfig)
  }

  @Test
  fun run_withAnyLiveModel_leavesEmptyResponseModalitiesUnset() = runBlocking {
    // Empty means no preference, so it stays unset; the server's audio default applies.
    val runConfig = RunConfig(live = LiveRunConfig(responseModalities = emptyList()))
    val agent = LlmAgent(name = "test", model = DummyModel("gemini-3.0-flash-live-preview"))
    val context = InvocationContext(session = testSession(), runConfig = runConfig, agent = agent)

    val live = BasicRequestProcessor().process(context, LlmRequest()).liveConnectConfig

    assertNull(live.responseModalities)
  }

  @Test
  fun run_withAgentSampling_foldsItIntoLiveConnectConfig() = runBlocking {
    // Folded in like ADK Python: the agent's values are used when the live config has none.
    val config =
      GenerateContentConfig(
        temperature = 0.25f,
        topP = 0.9f,
        topK = 40,
        maxOutputTokens = 256,
        mediaResolution = MediaResolution.MEDIA_RESOLUTION_LOW,
        seed = 7,
      )
    val agent =
      LlmAgent(
        name = "test",
        model = DummyModel("gemini-2.0-flash-live"),
        generateContentConfig = config,
      )
    val context = InvocationContext(session = testSession(), runConfig = RunConfig(), agent = agent)

    val live = BasicRequestProcessor().process(context, LlmRequest()).liveConnectConfig

    assertEquals(0.25f, live.temperature)
    assertEquals(0.9f, live.topP)
    assertEquals(40, live.topK)
    assertEquals(256, live.maxOutputTokens)
    assertEquals(MediaResolution.MEDIA_RESOLUTION_LOW, live.mediaResolution)
    assertEquals(7, live.seed)
  }

  @Test
  fun run_withSamplingOnTheLiveConnectConfig_keepsItOverTheAgents() = runBlocking {
    // Every field the rule covers, not a sample: the live config's own value wins.
    val config =
      GenerateContentConfig(
        temperature = 0.9f,
        topP = 0.8f,
        topK = 99,
        maxOutputTokens = 4096,
        mediaResolution = MediaResolution.MEDIA_RESOLUTION_HIGH,
        seed = 1,
      )
    val agent =
      LlmAgent(
        name = "test",
        model = DummyModel("gemini-2.0-flash-live"),
        generateContentConfig = config,
      )
    val context = InvocationContext(session = testSession(), runConfig = RunConfig(), agent = agent)
    val request =
      LlmRequest()
        .copy(
          liveConnectConfig =
            LiveConnectConfig(
              temperature = 0.1f,
              topP = 0.2f,
              topK = 1,
              maxOutputTokens = 16,
              mediaResolution = MediaResolution.MEDIA_RESOLUTION_LOW,
              seed = 2,
            )
        )

    val live = BasicRequestProcessor().process(context, request).liveConnectConfig

    assertEquals(0.1f, live.temperature)
    assertEquals(0.2f, live.topP)
    assertEquals(1, live.topK)
    assertEquals(16, live.maxOutputTokens)
    assertEquals(MediaResolution.MEDIA_RESOLUTION_LOW, live.mediaResolution)
    assertEquals(2, live.seed)
  }

  @Test
  fun run_withNullRunConfigAndAgentSampling_stillFoldsSampling() = runBlocking {
    // The fold is unconditional, as in ADK Python, so a null run config still gets it.
    val agent =
      LlmAgent(
        name = "test",
        model = DummyModel("gemini-2.0-flash-live"),
        generateContentConfig = GenerateContentConfig(seed = 7),
      )
    val context = InvocationContext(session = testSession(), runConfig = null, agent = agent)

    val live = BasicRequestProcessor().process(context, LlmRequest()).liveConnectConfig

    assertEquals(7, live.seed)
  }
}
