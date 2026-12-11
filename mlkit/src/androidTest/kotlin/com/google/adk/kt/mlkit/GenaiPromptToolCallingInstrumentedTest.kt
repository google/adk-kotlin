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

@file:OptIn(ExperimentalGenAiApi::class)

package com.google.adk.kt.mlkit

import android.util.Log
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.events.Event
import com.google.adk.kt.memory.InMemoryMemoryService
import com.google.adk.kt.memory.MemoryEntry
import com.google.adk.kt.memory.MemoryService
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.LoadMemoryTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.generationConfig
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device tool (function) calling tests for [GenaiPrompt], driving the real Gemini Nano model
 * through the full ADK agent loop.
 *
 * Each tool returns a value the model cannot know, so a final answer containing it proves the whole
 * round trip: declaration -> function call -> tool execution -> function response -> final answer.
 *
 * Needs a device whose model advertises function calling; [functionCallingModel] checks that up
 * front. Some devices reach such a model (Gemini Nano v4) only through [ModelReleaseStage.PREVIEW],
 * and it is not accelerated on every device - where it is only a CPU build, AICore cannot prepare
 * it.
 *
 * Run with a device attached:
 * ```
 * ./gradlew :google-adk-kotlin-mlkit:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=com.google.adk.kt.mlkit.GenaiPromptToolCallingInstrumentedTest
 * ```
 */
@RunWith(AndroidJUnit4::class)
class GenaiPromptToolCallingInstrumentedTest {

  // AICore refuses inference from a background process, so a foreground activity is needed.
  @get:Rule val rule = createComposeRule()

  private lateinit var temperatureTool: RecordingTool
  private lateinit var populationTool: RecordingTool

  /** A [BaseTool] that records the arguments it was called with. */
  private class RecordingTool(
    name: String,
    description: String,
    private val parameters: Schema,
    private val result: (Map<String, Any?>) -> Map<String, Any?>,
  ) : BaseTool(name = name, description = description) {

    val invocations = mutableListOf<Map<String, Any?>>()

    override fun declaration(): FunctionDeclaration =
      FunctionDeclaration(name = name, description = description, parameters = parameters)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
      invocations.add(args)
      Log.d(TAG, "tool '$name' invoked with args: $args")
      return result(args)
    }
  }

  private fun buildRunner(
    vararg tools: BaseTool,
    memoryService: MemoryService = InMemoryMemoryService(),
  ): Pair<LlmAgent, InMemoryRunner> = runBlocking {
    val generativeModel = functionCallingModel()
    val agent =
      LlmAgent(
        name = "on_device_tool_agent",
        model = GenaiPrompt.create(generativeModel, name = "gemini-nano"),
        instruction =
          Instruction(
            "You are a helpful assistant. You must use the provided tools to answer questions " +
              "about facts you do not know. Answer in one or two sentences."
          ),
        tools = tools.toList(),
      )
    agent to InMemoryRunner(agent = agent, appName = APP_NAME, memoryService = memoryService)
  }

  /**
   * The first on-device model that is Gemini Nano v4 or newer, advertises
   * [Feature.FUNCTION_CALLING] **and** can actually run a prompt.
   *
   * Advertising the capability is not the same as being runnable: some devices offer only CPU
   * builds of the nano-v4 variants and AICore cannot run the larger one, so candidates are probed
   * rather than assumed. Resolved once per process, since the probe costs an inference.
   */
  private suspend fun functionCallingModel(): GenerativeModel {
    resolvedModel?.let {
      return it
    }
    val attempts = mutableListOf<String>()
    for ((label, releaseStage, preference) in CANDIDATE_CONFIGS) {
      val config = generationConfig {
        modelConfig =
          ModelConfig.builder()
            .apply {
              this.releaseStage = releaseStage
              this.preference = preference
            }
            .build()
      }
      try {
        val probe = Generation.getClient(config)
        if (probe.checkStatus() == FeatureStatus.DOWNLOADABLE) probe.download().collect {}
        // Both need no prepared inference engine, so they report the truth even for a model this
        // device cannot run.
        val baseModelName = probe.getBaseModelName()
        val features = probe.getAvailableFeatures()
        Log.i(TAG, "$label -> baseModelName='$baseModelName', availableFeatures=$features")
        val nanoVersion =
          Regex("nano-v(\\d+)").find(baseModelName)?.groupValues?.get(1)?.toInt() ?: 0
        if (nanoVersion < 4 || !features.contains(Feature.FUNCTION_CALLING)) {
          attempts.add("$label -> $baseModelName, features=$features")
          continue
        }
        val model = GenerativeModelHelpers.initGenerativeModel(config)
        // A trivial prompt separates "advertises it" from "can run it".
        val unused = model.generateContent("Say ok.")
        resolvedModel = model
        return model
      } catch (e: Exception) {
        Log.w(TAG, "$label: unusable", e)
        attempts.add("$label -> unusable: ${e.message}")
      }
    }
    throw AssertionError(
      "No on-device model here is Gemini Nano v4+ with function calling and able to run a prompt. " +
        "Use a device where Gemini Nano v4 is accelerated (such as Pixel 10 or 11). Attempts:" +
        "\n  " +
        attempts.joinToString("\n  ")
    )
  }

  @Before
  fun setUp() {
    temperatureTool =
      RecordingTool(
        name = "get_current_temperature",
        description = "Returns the current temperature in degrees Celsius for a given city.",
        parameters =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf(
                "city" to
                  Schema(type = Type.STRING, description = "The city name, for example 'London'.")
              ),
            required = listOf("city"),
          ),
      ) { args ->
        mapOf("city" to args["city"], "temperature_celsius" to TEMPERATURE)
      }

    populationTool =
      RecordingTool(
        name = "get_population",
        description = "Returns the number of inhabitants of a given city.",
        parameters =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf(
                "city" to
                  Schema(type = Type.STRING, description = "The city name, for example 'London'.")
              ),
            required = listOf("city"),
          ),
      ) { args ->
        mapOf("city" to args["city"], "population" to POPULATION)
      }
  }

  /** Baseline: same model and agent, no tools. Isolates tool failures from model failures. */
  @Test
  fun llmAgent_withoutTools_answersPlainQuestion() {
    val (agent, runner) = buildRunner()

    val events = runner.runToCompletion("Tell me something about planet Earth.", "tools-baseline")
    logEvents(events)

    assertNoErrors(events)
    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
  }

  @Test
  fun llmAgent_callsTool_nonStreaming_usesToolResultInFinalAnswer() {
    val (agent, runner) = buildRunner(temperatureTool)

    val events = runner.runToCompletion(TEMPERATURE_QUESTION, "tools-non-streaming")
    logEvents(events)

    assertNoErrors(events)
    // Non-streaming mode emits no partial chunks.
    assertThat(events.filter { it.partial && it.author == agent.name }).isEmpty()

    assertToolRoundTrip(events, temperatureTool, "get_current_temperature")

    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
    assertThat(finalText).contains(TEMPERATURE.toString())
  }

  @Test
  fun llmAgent_callsTool_streaming_usesToolResultInFinalAnswer() {
    val (agent, runner) = buildRunner(temperatureTool)

    val events = runner.runToCompletion(TEMPERATURE_QUESTION, "tools-streaming", StreamingMode.SSE)
    logEvents(events)

    assertNoErrors(events)
    // Streaming mode emits incremental partial chunks before the final response.
    assertThat(events.filter { it.partial && it.author == agent.name }).isNotEmpty()

    // Only the aggregated (non-partial) event drives execution, so the tool runs exactly once.
    assertToolRoundTrip(events, temperatureTool, "get_current_temperature")

    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
    assertThat(finalText).contains(TEMPERATURE.toString())
  }

  @Test
  fun llmAgent_callsToolWithMixedArgumentTypes_roundTripsEveryType() {
    val forecastTool =
      RecordingTool(
        name = "get_forecast",
        description =
          "Returns the weather forecast for a city over a number of days, optionally including " +
            "the humidity.",
        parameters =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf(
                "city" to Schema(type = Type.STRING, description = "The city name."),
                "days" to
                  Schema(type = Type.INTEGER, description = "How many days to forecast, 1 to 7."),
                "include_humidity" to
                  Schema(
                    type = Type.BOOLEAN,
                    description = "Whether the humidity should be included.",
                  ),
              ),
            required = listOf("city", "days", "include_humidity"),
          ),
      ) { _ ->
        mapOf("summary" to FORECAST_SUMMARY)
      }

    val (agent, runner) = buildRunner(forecastTool)

    val events =
      runner.runToCompletion(
        "Give me the 3 day forecast for Zurich, including humidity.",
        "tools-mixed-args",
      )
    logEvents(events)

    assertNoErrors(events)
    assertToolRoundTrip(events, forecastTool, "get_forecast")

    // FunctionArgValue -> ADK conversion preserved the Kotlin type of every parameter.
    val args = forecastTool.invocations.single()
    assertThat(args["city"]).isInstanceOf(String::class.java)
    assertThat(args["days"]).isInstanceOf(Number::class.java)
    assertThat(args["include_humidity"]).isInstanceOf(Boolean::class.java)

    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
  }

  @Test
  fun llmAgent_callsToolWithArrayParameter_passesListArgument() {
    val totalPopulationTool =
      RecordingTool(
        name = "get_total_population",
        description = "Returns the combined number of inhabitants of the given cities.",
        parameters =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf(
                "cities" to
                  Schema(
                    type = Type.ARRAY,
                    description = "The city names to sum populations for.",
                    items = Schema(type = Type.STRING),
                  )
              ),
            required = listOf("cities"),
          ),
      ) { _ ->
        mapOf("total_population" to TOTAL_POPULATION)
      }

    val (agent, runner) = buildRunner(totalPopulationTool)

    val events =
      runner.runToCompletion(
        "What is the combined population of Zurich and Geneva?",
        "tools-array-arg",
      )
    logEvents(events)

    assertNoErrors(events)
    assertToolRoundTrip(events, totalPopulationTool, "get_total_population")
    // The array parameter round-trips as a Kotlin List.
    assertThat(totalPopulationTool.invocations.single()["cities"]).isInstanceOf(List::class.java)

    // Round trip is proven above; the model may reformat the large number, so only check non-empty.
    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
  }

  @Test
  fun llmAgent_callsToolWithEnumParameter_picksAllowedValue() {
    val scaleTool =
      RecordingTool(
        name = "get_temperature_in_scale",
        description = "Returns the current temperature of a city in the requested scale.",
        parameters =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf(
                "city" to Schema(type = Type.STRING, description = "The city name."),
                "scale" to
                  Schema(
                    type = Type.STRING,
                    description = "The temperature scale to use.",
                    enum = listOf("CELSIUS", "FAHRENHEIT"),
                  ),
              ),
            required = listOf("city", "scale"),
          ),
      ) { _ ->
        mapOf("temperature" to TEMPERATURE)
      }

    val (agent, runner) = buildRunner(scaleTool)

    val events =
      runner.runToCompletion("What is the temperature in Zurich in Fahrenheit?", "tools-enum-arg")
    logEvents(events)

    assertNoErrors(events)
    assertToolRoundTrip(events, scaleTool, "get_temperature_in_scale")
    // The model chose one of the values the enum allows.
    assertThat(listOf("CELSIUS", "FAHRENHEIT")).contains(scaleTool.invocations.single()["scale"])

    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
    assertThat(finalText).contains(TEMPERATURE.toString())
  }

  @Test
  fun llmAgent_callsToolWithAnyOfParameter_roundTrips() {
    // The `order_id` parameter declares no type, only `anyOf`, so it reaches the model as an
    // UNSPECIFIED type beside the union. Confirms AICore accepts that shape and still calls the
    // tool.
    val lookupTool =
      RecordingTool(
        name = "lookup_order",
        description = "Looks up an order by its id, which may be an integer or a string code.",
        parameters =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf(
                "order_id" to
                  Schema(
                    description = "The order id: an integer or a string code.",
                    anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.INTEGER)),
                  )
              ),
            required = listOf("order_id"),
          ),
      ) { _ ->
        mapOf("status" to ORDER_STATUS)
      }

    val (agent, runner) = buildRunner(lookupTool)

    val events = runner.runToCompletion("What is the status of order 12345?", "tools-anyof-arg")
    logEvents(events)

    assertNoErrors(events)
    assertToolRoundTrip(events, lookupTool, "lookup_order")

    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
    assertThat(finalText.lowercase()).contains(ORDER_STATUS)
  }

  @Test
  fun llmAgent_withTwoTools_callsOnlyTheMatchingOne() {
    val (agent, runner) = buildRunner(temperatureTool, populationTool)

    val events = runner.runToCompletion("How many people live in Zurich?", "tools-selection")
    logEvents(events)

    assertNoErrors(events)
    assertToolRoundTrip(events, populationTool, "get_population")
    assertThat(temperatureTool.invocations).isEmpty()

    val finalText = finalResponseText(events, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
  }

  @Test
  fun llmAgent_followUpTurn_nonStreaming_replaysFunctionCallAndResponseHistory() {
    assertFollowUpTurnReplaysHistory(StreamingMode.NONE, "tools-multi-turn-non-streaming")
  }

  @Test
  fun llmAgent_followUpTurn_streaming_replaysFunctionCallAndResponseHistory() {
    assertFollowUpTurnReplaysHistory(StreamingMode.SSE, "tools-multi-turn-streaming")
  }

  /**
   * A two-turn conversation where turn 1 runs a full tool round trip and turn 2 answers only from
   * the replayed call/response history. Parameterized by [streamingMode] so both transports are
   * covered.
   */
  private fun assertFollowUpTurnReplaysHistory(streamingMode: StreamingMode, sessionId: String) {
    val (agent, runner) = buildRunner(temperatureTool)

    // Turn 1 does a full round trip; its call/response parts stay in the session history.
    val firstTurn = runner.runToCompletion(TEMPERATURE_QUESTION, sessionId, streamingMode)
    logEvents(firstTurn)
    assertNoErrors(firstTurn)
    assertToolRoundTrip(firstTurn, temperatureTool, "get_current_temperature")

    // Turn 2 replays that history, which the adapter must re-encode as ML Kit
    // FunctionCallPart/FunctionResponsePart entries.
    val secondTurn =
      runner.runToCompletion(
        "What was the temperature you just looked up?",
        sessionId,
        streamingMode,
      )
    logEvents(secondTurn)
    assertNoErrors(secondTurn)

    // Streaming must emit incremental partial chunks on the history-replaying turn too.
    if (streamingMode == StreamingMode.SSE) {
      assertThat(secondTurn.filter { it.partial && it.author == agent.name }).isNotEmpty()
    }

    val finalText = finalResponseText(secondTurn, agent)
    Log.d(TAG, "final response text: $finalText")
    assertThat(finalText).isNotEmpty()
    // The model can only know the value from the replayed function-response history.
    assertThat(finalText).contains(TEMPERATURE.toString())
  }

  @Test
  fun loadMemory_storedMemory_onDeviceModelAnswersFromIt() {
    val memoryService = InMemoryMemoryService()
    runBlocking {
      memoryService.addMemory(
        APP_NAME,
        USER_ID,
        listOf(
          MemoryEntry(
            content = Content(role = Role.USER, parts = listOf(Part(text = FAVOURITE_CITY))),
            author = Role.USER,
          )
        ),
      )
    }
    val (agent, runner) = buildRunner(LoadMemoryTool(), memoryService = memoryService)

    val events = runner.runToCompletion(FAVOURITE_CITY_QUESTION, "load-memory-session")

    logEvents(events)
    assertNoErrors(events)
    assertThat(events.flatMap { it.functionCalls() }.mapNotNull { it.name }).contains("load_memory")
    // Catches function-response serialization bugs; contains allows repeated lookups by the model.
    assertThat(memoryTextsReturnedIn(events)).contains(FAVOURITE_CITY)
    // The city is only in the stored memory, so echoing it proves the payload reached the model.
    assertThat(finalResponseText(events, agent)).ignoringCase().contains("reykjavik")
  }

  /** Runs one user turn to completion and returns every emitted event. */
  private fun InMemoryRunner.runToCompletion(
    question: String,
    sessionId: String,
    streamingMode: StreamingMode = StreamingMode.NONE,
  ): List<Event> = runBlocking {
    runAsync(
        userId = USER_ID,
        sessionId = sessionId,
        newMessage = Content(role = Role.USER, parts = listOf(Part(text = question))),
        runConfig = RunConfig(streamingMode = streamingMode),
      )
      .toList()
  }

  /**
   * Asserts the model asked for [toolName], [tool] ran once, and the response reuses the call id.
   */
  private fun assertToolRoundTrip(events: List<Event>, tool: RecordingTool, toolName: String) {
    val functionCalls =
      events.filterNot { it.partial }.flatMap { it.functionCalls() }.filter { it.name == toolName }
    assertThat(functionCalls).hasSize(1)

    // ADK fills in a client-side id when the model supplies none.
    val callId = functionCalls.single().id
    assertThat(callId).isNotNull()

    assertThat(tool.invocations).hasSize(1)

    val functionResponses = events.flatMap { it.functionResponses() }.filter { it.name == toolName }
    assertThat(functionResponses).hasSize(1)
    assertThat(functionResponses.single().id).isEqualTo(callId)
  }

  private fun assertNoErrors(events: List<Event>) {
    assertThat(events).isNotEmpty()
    assertThat(events.mapNotNull { it.errorCode }).isEmpty()
    assertThat(events.mapNotNull { it.errorMessage }).isEmpty()
  }

  /** The text of every memory a `load_memory` response carried back, across [events]. */
  private fun memoryTextsReturnedIn(events: List<Event>): List<String?> =
    events
      .flatMap { it.functionResponses() }
      .filter { it.name == "load_memory" }
      .flatMap { response ->
        val result =
          checkNotNull(response.response[BaseTool.RESULT_KEY] as? Map<*, *>) {
            "load_memory response had keys ${response.response.keys}"
          }
        checkNotNull(result["memories"] as? List<*>) {
          "load_memory result had keys ${result.keys}"
        }
      }
      .map { entry ->
        val content = (entry as Map<*, *>)["content"] as Map<*, *>
        ((content["parts"] as List<*>).single() as Map<*, *>)["text"] as String?
      }

  /** The agent's aggregated final answer: every final-response part it authored, concatenated. */
  private fun finalResponseText(events: List<Event>, agent: LlmAgent): String =
    events
      .filter { it.isFinalResponse && it.author == agent.name }
      .flatMap { it.content?.parts.orEmpty() }
      .mapNotNull { it.text }
      .joinToString(separator = " ")
      .trim()

  private fun logEvents(events: List<Event>) {
    for (event in events) {
      Log.d(
        TAG,
        "event author=${event.author} partial=${event.partial} " +
          "text=${event.content?.parts?.joinToString { it.text ?: "" }} " +
          "functionCalls=${event.functionCalls().map { it.name to it.args }} " +
          "functionResponses=${event.functionResponses().map { it.name to it.response }} " +
          "errorCode=${event.errorCode} errorMessage=${event.errorMessage}",
      )
    }
  }

  private companion object {
    const val TAG = "GenaiPromptToolInstrTest"

    /**
     * Every ModelConfig ML Kit offers. Function calling needs Gemini Nano v4, the model that lists
     * [Feature.FUNCTION_CALLING], and some devices reach it only through the preview stage; a
     * pre-v4 model answers a tool question with plain ```tool_code``` text and no structured call.
     */
    val CANDIDATE_CONFIGS =
      listOf(
        Triple("PREVIEW/FULL", ModelReleaseStage.PREVIEW, ModelPreference.FULL),
        Triple("PREVIEW/FAST", ModelReleaseStage.PREVIEW, ModelPreference.FAST),
        Triple("STABLE/FULL", ModelReleaseStage.STABLE, ModelPreference.FULL),
        Triple("STABLE/FAST", ModelReleaseStage.STABLE, ModelPreference.FAST),
      )

    /** Resolved once per process; the probe in [functionCallingModel] costs an inference. */
    @Volatile private var resolvedModel: GenerativeModel? = null

    const val TEMPERATURE_QUESTION = "What is the current temperature in Zurich?"
    // Values the model cannot know, so echoing them proves the tool result reached the model.
    const val TEMPERATURE = 42
    const val POPULATION = 1234567
    const val TOTAL_POPULATION = 7654321
    const val ORDER_STATUS = "shipped"
    const val FORECAST_SUMMARY = "purple fog with a chance of glitter"
    const val APP_NAME = "GenaiPromptToolCallingTestApp"
    const val USER_ID = "test-user"
    const val FAVOURITE_CITY = "My favourite city is Reykjavik."
    const val FAVOURITE_CITY_QUESTION = "What is my favourite city? Look it up in your memory."
  }
}
