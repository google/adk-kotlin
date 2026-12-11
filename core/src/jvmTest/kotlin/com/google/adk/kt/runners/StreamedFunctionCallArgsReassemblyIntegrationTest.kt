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

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Candidate
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionCallingConfig
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GenerateContentResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartialArg
import com.google.adk.kt.types.PartialArgValue
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ToolConfig
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.Client
import java.util.Collections
import kotlin.test.Test
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Runner-level regressions for streamed function-call arguments driven through the real [Gemini]
 * aggregator: calls whose arguments arrive as `partialArgs` with `willContinue` must be reassembled
 * with their own args (no drop, no arg bleed), keep one id across partials, the final event and the
 * function response, and run each tool exactly once.
 *
 * Complements [StreamingPartialFunctionCallsIntegrationTest], which covers the post-aggregator
 * parallel-partial-event contract; this one exercises the aggregator itself end-to-end.
 *
 * JVM-only: it builds a GenAI SDK `Client`, which the SDK rejects on Android.
 */
class StreamedFunctionCallArgsReassemblyIntegrationTest {

  @Test
  fun runAsync_streamedFunctionCallArgs_reassembledAndToolsExecuted(): Unit = runBlocking {
    // Arrange: two multi-arg calls, each ended by a standalone empty willContinue=false marker.
    val models =
      RecordingGeminiModels(
        fcChunk(FunctionCall(name = "getTemperature", willContinue = true)),
        fcChunk(partialArg("\$.city", "Krak")),
        fcChunk(partialArg("\$.city", "ow")),
        fcChunk(partialArg("\$.unit", "C")),
        fcChunk(FunctionCall(willContinue = false)),
        fcChunk(FunctionCall(name = "getCondition", willContinue = true)),
        fcChunk(partialArg("\$.city", "Warsaw")),
        fcChunk(partialArg("\$.unit", "F")),
        fcChunk(FunctionCall(willContinue = false), finishReason = FinishReason.STOP),
      )

    // Act
    val turn = runToolTurn(models)

    // Assert: both calls are reassembled with their own args (no drop, no arg bleed) and run.
    assertThat(turn.toolRuns)
      .containsExactly(
        ToolRun("getTemperature", mapOf("city" to "Krakow", "unit" to "C")),
        ToolRun("getCondition", mapOf("city" to "Warsaw", "unit" to "F")),
      )
  }

  @Test
  fun runAsync_streamedSetModelResponseWithAnArrayField_endsTheTurnWithTheJson(): Unit =
    runBlocking {
      // Arrange: the model streams `set_model_response` with array elements as `$.tags[i]`.
      val fakeModels =
        object : Gemini.GeminiModels {
          override fun generateContentStream(
            model: String,
            contents: List<Content>,
            config: GenerateContentConfig,
          ): Flow<GenerateContentResponse> =
            flowOf(
              fcChunk(FunctionCall(name = "set_model_response", willContinue = true)),
              fcChunk(partialArg("\$.tags[0]", "red")),
              fcChunk(partialArg("\$.tags[1]", "blue")),
              fcChunk(
                FunctionCall(
                  partialArgs =
                    listOf(
                      PartialArg(value = PartialArgValue.NumberValue(2.0), jsonPath = "\$.count")
                    ),
                  willContinue = true,
                )
              ),
              fcChunk(FunctionCall(willContinue = false), finishReason = FinishReason.STOP),
            )

          override suspend fun generateContent(
            model: String,
            contents: List<Content>,
            config: GenerateContentConfig,
          ): GenerateContentResponse = throw UnsupportedOperationException("stream only")
        }
      val agent =
        LlmAgent(
          name = "test-agent",
          model = Gemini(Client(apiKey = "fake"), "gemini-2.5-flash", models = fakeModels),
          tools = listOf(DummyTool(name = "lookup", declares = true)),
          outputSchema =
            Schema(
              type = Type.OBJECT,
              properties =
                mapOf(
                  "tags" to Schema(type = Type.ARRAY, items = Schema(type = Type.STRING)),
                  "count" to Schema(type = Type.INTEGER),
                ),
            ),
          generateContentConfig =
            GenerateContentConfig(
              toolConfig =
                ToolConfig(
                  functionCallingConfig = FunctionCallingConfig(streamFunctionCallArguments = true)
                )
            ),
        )
      val runner = InMemoryRunner(agent = agent)

      // Act
      val events =
        runner
          .runAsync(
            userId = "user1",
            sessionId = "session1",
            newMessage = userMessage("Pick colors."),
            runConfig = RunConfig(streamingMode = StreamingMode.SSE),
          )
          .toList()

      // Assert
      val finalEvent = events.last()
      assertThat(finalEvent.isFinalResponse).isTrue()
      assertThat(finalEvent.content?.parts?.single()?.text)
        .isEqualTo("""{"tags":["red","blue"],"count":2}""")
    }

  @Test
  fun runAsync_streamedCallWithModelId_partialsFinalAndNextRequestCarryTheModelId(): Unit =
    runBlocking {
      // Arrange: Gemini 3 sends its id only on the opening chunk and ends the call with an empty
      // one.
      val models =
        RecordingGeminiModels(
          fcChunk(FunctionCall(name = "getTemperature", id = "model-id", willContinue = true)),
          fcChunk(partialArg("\$.city", "Krak")),
          fcChunk(partialArg("\$.city", "ow")),
          fcChunk(FunctionCall(), finishReason = FinishReason.STOP),
        )

      // Act
      val turn = runToolTurn(models)

      // Assert: every chunk, including the empty end marker, emits a partial with the model's id.
      assertThat(turn.partialCallIds)
        .containsExactly("model-id", "model-id", "model-id", "model-id")
      assertThat(turn.finalCallIds).containsExactly("model-id")
      assertThat(turn.responseIds).containsExactly("model-id")
      val nextRequestParts = models.requests[1].flatMap { it.parts }
      assertThat(nextRequestParts.mapNotNull { it.functionCall?.id }).containsExactly("model-id")
      assertThat(nextRequestParts.mapNotNull { it.functionResponse?.id })
        .containsExactly("model-id")
    }

  @Test
  fun runAsync_streamedCallWithoutModelId_partialsAndFinalShareOneId(): Unit = runBlocking {
    // Arrange
    val models =
      RecordingGeminiModels(
        fcChunk(FunctionCall(name = "getTemperature", willContinue = true)),
        fcChunk(partialArg("\$.city", "Krak")),
        fcChunk(partialArg("\$.city", "ow")),
        fcChunk(FunctionCall(), finishReason = FinishReason.STOP),
      )

    // Act
    val turn = runToolTurn(models)

    // Assert
    val callId = turn.finalCallIds.single()
    assertThat(callId).startsWith(FunctionCall.ADK_FUNCTION_CALL_ID_PREFIX)
    assertThat(turn.partialCallIds).containsExactly(callId, callId, callId, callId)
    assertThat(turn.responseIds).containsExactly(callId)
  }

  @Test
  fun runAsync_twoNamedStreamedCallsWithoutEndMarker_runEachToolWithItsOwnArgs(): Unit =
    runBlocking {
      // Arrange: the second call starts while the first is still open.
      val models =
        RecordingGeminiModels(
          fcChunk(partialArg("\$.city", "Krakow", name = "getTemperature")),
          fcChunk(partialArg("\$.city", "Warsaw", name = "getCondition")),
          fcChunk(FunctionCall(), finishReason = FinishReason.STOP),
        )

      // Act
      val turn = runToolTurn(models)

      // Assert
      assertThat(turn.toolRuns)
        .containsExactly(
          ToolRun("getTemperature", mapOf("city" to "Krakow")),
          ToolRun("getCondition", mapOf("city" to "Warsaw")),
        )
    }

  @Test
  fun runAsync_sameNameAndAnotherIdWithoutArgs_runsTheToolOnceWithItsArgs(): Unit = runBlocking {
    // Arrange: the closing chunk repeats the name with its own id and no args.
    val models =
      RecordingGeminiModels(
        fcChunk(partialArg("\$.city", "Paris", name = "getTemperature", id = "call-1")),
        fcChunk(FunctionCall(name = "getTemperature", id = "call-2"), FinishReason.STOP),
      )

    // Act
    val turn = runToolTurn(models)

    // Assert
    assertThat(turn.toolRuns).containsExactly(ToolRun("getTemperature", mapOf("city" to "Paris")))
    assertThat(turn.finalCallIds).containsExactly("call-1")
  }

  @Test
  fun runAsync_namelessChunkBeforeStreamedCall_runsTheToolWithOnlyItsArgs(): Unit = runBlocking {
    // Arrange: a nameless chunk that closes at once comes before the real call.
    val models =
      RecordingGeminiModels(
        fcChunk(partialArg("\$.unit", "C", willContinue = false)),
        fcChunk(partialArg("\$.city", "Paris", name = "getTemperature")),
        fcChunk(FunctionCall(), finishReason = FinishReason.STOP),
      )

    // Act
    val turn = runToolTurn(models)

    // Assert
    assertThat(turn.toolRuns).containsExactly(ToolRun("getTemperature", mapOf("city" to "Paris")))
  }

  @Test
  fun runAsync_textAroundStreamedCall_keepsTheCallBetweenTheTexts(): Unit = runBlocking {
    // Arrange: the model writes text before the streamed call and more while it is open.
    val models =
      RecordingGeminiModels(
        textChunk("Checking the weather.", finishReason = null),
        fcChunk(partialArg("\$.city", "Paris", name = "getTemperature")),
        textChunk(" One moment.", finishReason = null),
        fcChunk(FunctionCall(), finishReason = FinishReason.STOP),
      )

    // Act
    val turn = runToolTurn(models)

    // Assert: the session event and the model turn sent back keep the parts in model order.
    val expected = listOf("Checking the weather.", "getTemperature", " One moment.")
    assertThat(turn.toolRuns).containsExactly(ToolRun("getTemperature", mapOf("city" to "Paris")))
    assertThat(turn.finalCallEventParts.describe()).containsExactlyElementsIn(expected).inOrder()
    val modelTurn =
      models.requests[1].single { content -> content.parts.any { it.functionCall != null } }
    assertThat(modelTurn.parts.describe()).containsExactlyElementsIn(expected).inOrder()
  }

  @Test
  fun runAsync_callRepeatingAStreamedCallsModelId_runsTheToolOnce(): Unit = runBlocking {
    // Arrange: the model streams a call, then sends it again whole under the same model id.
    val models =
      RecordingGeminiModels(
        fcChunk(partialArg("\$.city", "Paris", name = "getTemperature", id = "call-1")),
        fcChunk(FunctionCall()),
        fcChunk(
          FunctionCall(name = "getTemperature", args = mapOf("city" to "Rome"), id = "call-1"),
          FinishReason.STOP,
        ),
      )

    // Act
    val turn = runToolTurn(models)

    // Assert: the first call wins; the tool runs once and the model gets one call back.
    assertThat(turn.toolRuns).containsExactly(ToolRun("getTemperature", mapOf("city" to "Paris")))
    assertThat(turn.finalCallIds).containsExactly("call-1")
    assertThat(turn.responseIds).containsExactly("call-1")
    assertThat(models.requests[1].flatMap { it.parts }.mapNotNull { it.functionCall?.id })
      .containsExactly("call-1")
  }

  /** What a tool turn left in the event stream, plus each tool run with its args. */
  private class ToolTurn(
    val partialCallIds: List<String?>,
    val finalCallIds: List<String?>,
    val responseIds: List<String?>,
    val toolRuns: List<ToolRun>,
    val finalCallEventParts: List<Part>,
  )

  private data class ToolRun(val name: String, val args: Map<String, Any?>)

  /** Streams [firstTurn] on the first model call and a final text after it, recording requests. */
  private inner class RecordingGeminiModels(private vararg val firstTurn: GenerateContentResponse) :
    Gemini.GeminiModels {
    val requests = mutableListOf<List<Content>>()

    override fun generateContentStream(
      model: String,
      contents: List<Content>,
      config: GenerateContentConfig,
    ): Flow<GenerateContentResponse> {
      requests += contents
      return if (requests.size == 1) flowOf(*firstTurn) else flowOf(textChunk("Done."))
    }

    override suspend fun generateContent(
      model: String,
      contents: List<Content>,
      config: GenerateContentConfig,
    ): GenerateContentResponse = throw UnsupportedOperationException("stream only")
  }

  /** Runs one SSE turn of an agent with `getTemperature` and `getCondition` tools over [models]. */
  private suspend fun runToolTurn(models: Gemini.GeminiModels): ToolTurn {
    val toolRuns = Collections.synchronizedList(mutableListOf<ToolRun>())
    val tools =
      listOf("getTemperature", "getCondition").map { name ->
        DummyTool(
          name = name,
          onRun = { _, args ->
            toolRuns += ToolRun(name, args)
            mapOf("result" to "ok")
          },
        )
      }
    val agent =
      LlmAgent(
        name = "test-agent",
        model = Gemini(Client(apiKey = "fake"), "gemini-3.1-flash-preview", models = models),
        tools = tools,
        generateContentConfig =
          GenerateContentConfig(
            toolConfig =
              ToolConfig(
                functionCallingConfig = FunctionCallingConfig(streamFunctionCallArguments = true)
              )
          ),
      )
    val events =
      InMemoryRunner(agent = agent)
        .runAsync(
          userId = "user1",
          sessionId = "session1",
          newMessage = userMessage("Weather in Krakow?"),
          runConfig = RunConfig(streamingMode = StreamingMode.SSE),
        )
        .toList()
    return ToolTurn(
      partialCallIds = events.filter { it.partial }.flatMap { it.functionCalls() }.map { it.id },
      finalCallIds = events.filterNot { it.partial }.flatMap { it.functionCalls() }.map { it.id },
      responseIds = events.flatMap { it.functionResponses() }.map { it.id },
      toolRuns = toolRuns,
      finalCallEventParts =
        events
          .filterNot { it.partial }
          .firstOrNull { it.functionCalls().isNotEmpty() }
          ?.content
          ?.parts
          .orEmpty(),
    )
  }

  private fun partialArg(
    jsonPath: String,
    value: String,
    name: String = "",
    id: String? = null,
    willContinue: Boolean = true,
  ): FunctionCall =
    FunctionCall(
      name = name,
      id = id,
      partialArgs =
        listOf(PartialArg(value = PartialArgValue.StringValue(value), jsonPath = jsonPath)),
      willContinue = willContinue,
    )

  private fun fcChunk(
    functionCall: FunctionCall,
    finishReason: FinishReason? = null,
  ): GenerateContentResponse =
    GenerateContentResponse(
      candidates =
        listOf(
          Candidate(
            content = modelMessage(Part(functionCall = functionCall)),
            finishReason = finishReason,
          )
        )
    )

  private fun textChunk(
    text: String,
    finishReason: FinishReason? = FinishReason.STOP,
  ): GenerateContentResponse =
    GenerateContentResponse(
      candidates = listOf(Candidate(content = modelMessage(text), finishReason = finishReason))
    )

  /** Each part as its text or its call's name. */
  private fun List<Part>.describe(): List<String?> = map { it.functionCall?.name ?: it.text }
}
