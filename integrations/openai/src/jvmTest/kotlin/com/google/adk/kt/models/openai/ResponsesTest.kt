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
package com.google.adk.kt.models.openai

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.HttpOptions
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ResponsesTest {

  @Test
  fun constructor_namesResponsesWhenNoApiKeyAndBlankBaseUrl() {
    val options = HttpOptions(baseUrl = " ")
    val error =
      assertFailsWith<IllegalArgumentException> { Responses("gpt-5", httpOptions = options) }
    assertThat(error.message).contains("Responses")
  }

  @Test
  fun openAiApiException_isCommonSupertypeOfChatCompletionsAndResponsesExceptions() {
    val chatError: OpenAiApiException =
      ChatCompletionsApiException("Chat Completions API error: HTTP 503", statusCode = 503)
    val responsesError: OpenAiApiException =
      ResponsesApiException("Responses API error: HTTP 502", statusCode = 502)

    assertThat(chatError.statusCode).isEqualTo(503)
    assertThat(responsesError.statusCode).isEqualTo(502)
  }

  @Test
  fun openAiApiException_supportsExhaustiveWhenOverSubtypes() {
    val errors: List<OpenAiApiException> =
      listOf(
        ChatCompletionsApiException("Chat Completions API error: HTTP 503", statusCode = 503),
        ResponsesApiException("Responses API error: HTTP 502", statusCode = 502),
      )

    val kinds = errors.map { error ->
      when (error) {
        is ChatCompletionsApiException -> "chat"
        is ResponsesApiException -> "responses"
      }
    }

    assertThat(kinds).containsExactly("chat", "responses").inOrder()
  }

  @Test
  fun generateContent_unaryForwardsRequestAndMapsResponse(): Unit = runBlocking {
    var captured: ResponsesRequest? = null
    val model =
      Responses(
        FakeResponsesClient(
          onCreate = { request ->
            captured = request
            ResponsesResponse(
              model = "gpt-5-2026",
              status = "completed",
              output =
                listOf(
                  ResponsesOutputItem(
                    type = "message",
                    content = listOf(ResponsesContentPart(type = "output_text", text = "hello")),
                  )
                ),
              usage = ResponsesUsage(inputTokens = 4, outputTokens = 2, totalTokens = 6),
            )
          }
        ),
        "gpt-5",
      )

    val responses =
      model
        .generateContent(
          LlmRequest(
            contents = listOf(Content(role = Role.USER, parts = listOf(Part(text = "hi"))))
          ),
          stream = false,
        )
        .toList()

    val sent = assertNotNull(captured)
    assertThat(sent.model).isEqualTo("gpt-5")
    assertThat(sent.input).hasSize(1)
    val response = responses.single()
    assertThat(response.partial).isFalse()
    assertThat(response.modelVersion).isEqualTo("gpt-5-2026")
    assertThat(response.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(response.content?.parts?.single()?.text).isEqualTo("hello")
    assertThat(response.usageMetadata?.totalTokenCount).isEqualTo(6)
  }

  @Test
  fun generateContent_unaryRethrowsNon429ErrorsUnchanged(): Unit = runBlocking {
    val model =
      Responses(
        FakeResponsesClient(
          onCreate = {
            throw ResponsesApiException("Responses API error: HTTP 500", statusCode = 500)
          }
        ),
        "gpt-5",
      )

    val error =
      assertFailsWith<OpenAiApiException> {
        model.generateContent(LlmRequest(), stream = false).toList()
      }
    assertThat(error).isInstanceOf(ResponsesApiException::class.java)
    assertThat(error.statusCode).isEqualTo(500)
    assertThat(error.message).isEqualTo("Responses API error: HTTP 500")
  }

  @Test
  fun generateContent_unaryAddsRateLimitAdviceOn429(): Unit = runBlocking {
    val cause = ResponsesApiException("Responses API error: HTTP 429", statusCode = 429)
    val model = Responses(FakeResponsesClient(onCreate = { throw cause }), "gpt-5")

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = false).toList()
      }
    assertThat(error.statusCode).isEqualTo(429)
    assertThat(error.message).contains("HTTP 429")
    assertThat(error.message).contains("rate limit")
    assertThat(error.cause).isSameInstanceAs(cause)
  }

  @Test
  fun generateContent_streamAddsRateLimitAdviceOn429(): Unit = runBlocking {
    val cause = ResponsesApiException("Responses API error: HTTP 429", statusCode = 429)
    val model = Responses(FakeResponsesClient(onStream = { throw cause }), "gpt-5")

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.statusCode).isEqualTo(429)
    assertThat(error.message).contains("HTTP 429")
    assertThat(error.message).contains("rate limit")
    assertThat(error.cause).isSameInstanceAs(cause)
  }

  @Test
  fun generateContentStream_emitsPartialsAndTerminalResponseWithMatchingGeneratedCallId(): Unit =
    runBlocking {
      val terminal =
        ResponsesResponse(
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "reasoning",
                summary = listOf(ResponsesContentPart(text = "think")),
                encryptedContent = "sig",
              ),
              ResponsesOutputItem(
                type = "message",
                content = listOf(ResponsesContentPart(type = "output_text", text = "hi!")),
              ),
              ResponsesOutputItem(
                type = "function_call",
                name = "lookup",
                arguments = JsonPrimitive("""{"a":1}"""),
              ),
            ),
          usage = ResponsesUsage(inputTokens = 3, outputTokens = 2, totalTokens = 5),
        )

      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.created",
            response = ResponsesResponse(model = "gpt-5-stream"),
          ),
          ResponsesStreamEvent(
            type = "response.reasoning_summary_text.delta",
            outputIndex = 0,
            summaryIndex = 0,
            delta = "think",
          ),
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 1,
            contentIndex = 0,
            delta = "hi",
          ),
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 1,
            contentIndex = 0,
            delta = "!",
          ),
          ResponsesStreamEvent(
            type = "response.output_item.added",
            outputIndex = 2,
            item = ResponsesOutputItem(type = "function_call", name = "lookup"),
          ),
          ResponsesStreamEvent(
            type = "response.function_call_arguments.delta",
            outputIndex = 2,
            delta = """{"a":1}""",
          ),
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 2,
            item = ResponsesOutputItem(type = "function_call"),
          ),
          ResponsesStreamEvent(type = "response.completed", response = terminal),
        )

      assertThat(events).hasSize(5)
      assertThat(events.take(4).all { it.partial }).isTrue()
      assertThat(events[0].modelVersion).isEqualTo("gpt-5-stream")
      assertThat(events[0].content?.parts?.single()?.thought).isTrue()
      assertThat(events[1].content?.parts?.single()?.text).isEqualTo("hi")
      assertThat(events[2].content?.parts?.single()?.text).isEqualTo("!")
      val partialCallId = events[3].content?.parts?.single()?.functionCall?.id
      assertThat(partialCallId).isNotEmpty()

      val final = events[4]
      assertThat(final.partial).isFalse()
      assertThat(final.modelVersion).isEqualTo("gpt-5-stream")
      assertThat(final.finishReason).isEqualTo(FinishReason.STOP)
      assertThat(final.content?.parts?.get(0)?.thoughtSignature).isEqualTo("sig".toByteArray())
      assertThat(final.content?.parts?.get(2)?.functionCall?.id).isEqualTo(partialCallId)
      assertThat(final.usageMetadata?.totalTokenCount).isEqualTo(5)
    }

  @Test
  fun generateContentStream_keepsFirstTerminalEventAndIgnoresTrailingEvents(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.incomplete",
          response =
            ResponsesResponse(
              status = "incomplete",
              incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        ),
        ResponsesStreamEvent(type = "response.output_text.delta", delta = "late"),
        ResponsesStreamEvent(
          type = "response.completed",
          response = ResponsesResponse(status = "completed"),
        ),
      )

    assertThat(events).hasSize(1)
    assertThat(events.single().finishReason).isEqualTo(FinishReason.MAX_TOKENS)
  }

  @Test
  fun generateContentStream_mapsFailedEventWithoutResponsePayload(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.failed",
          error = OpenAiError(type = "rate_limit_error"),
        )
      )

    assertThat(events.single().finishReason).isEqualTo(FinishReason.OTHER)
    assertThat(events.single().errorMessage).contains("rate_limit_error")
  }

  @Test
  fun generateContentStream_throwsOnErrorEventWithErrorCode(): Unit = runBlocking {
    val model =
      streamingModel(
        ResponsesStreamEvent(type = "error", error = OpenAiError(code = "invalid_request"))
      )

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: invalid_request")
  }

  @Test
  fun generateContentStream_throwsOnBareErrorEventWithNullType(): Unit = runBlocking {
    val model = streamingModel(ResponsesStreamEvent(error = OpenAiError(type = "server_error")))

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: server_error")
  }

  @Test
  fun generateContentStream_throwsOnBareErrorEventWithEmptyType(): Unit = runBlocking {
    val model =
      streamingModel(ResponsesStreamEvent(type = "", error = OpenAiError(type = "server_error")))

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: server_error")
  }

  @Test
  fun generateContentStream_throwsOnErrorEventWithTopLevelCode(): Unit = runBlocking {
    val model = streamingModel(ResponsesStreamEvent(type = "error", code = "overloaded"))

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: overloaded")
  }

  @Test
  fun generateContentStream_ignoresTypelessEventWithoutError(): Unit = runBlocking {
    val events = stream(ResponsesStreamEvent(), ResponsesStreamEvent(type = ""))

    assertThat(events).isEmpty()
  }

  @Test
  fun generateContentStream_resolvesEmptyErrorTypeToErrorCode(): Unit = runBlocking {
    val model =
      streamingModel(
        ResponsesStreamEvent(type = "error", error = OpenAiError(type = "", code = "code_only"))
      )

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: code_only")
  }

  @Test
  fun generateContentStream_resolvesEmptyErrorFieldsToTopLevelCode(): Unit = runBlocking {
    val model =
      streamingModel(
        ResponsesStreamEvent(
          type = "error",
          error = OpenAiError(type = "", code = ""),
          code = "top_code",
        )
      )

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: top_code")
  }

  @Test
  fun generateContentStream_resolvesBlankErrorEventToDefaultCode(): Unit = runBlocking {
    val model = streamingModel(ResponsesStreamEvent(type = "error", code = ""))

    val error =
      assertFailsWith<ResponsesApiException> {
        model.generateContent(LlmRequest(), stream = true).toList()
      }
    assertThat(error.message).isEqualTo("Responses stream error: error")
  }

  @Test
  fun generateContentStream_assemblesFallbackWhenTerminalEventIsAbsent(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.created",
          response = ResponsesResponse(model = "gpt-5-fallback"),
        ),
        ResponsesStreamEvent(
          type = "response.reasoning_summary_text.delta",
          outputIndex = 0,
          summaryIndex = 0,
          delta = "sum",
        ),
        ResponsesStreamEvent(
          type = "response.reasoning_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "raw",
        ),
        ResponsesStreamEvent(
          type = "response.output_text.done",
          outputIndex = 1,
          contentIndex = 0,
          text = "final text",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 2,
          item = ResponsesOutputItem(type = "function_call", callId = "c1", name = "go"),
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.delta",
          outputIndex = 2,
          delta = """{"x":true}""",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 2,
          item = ResponsesOutputItem(type = "function_call"),
        ),
      )

    assertThat(events).hasSize(4)
    assertThat(events.take(3).all { it.partial }).isTrue()
    assertThat(events[0].content?.parts?.single()).isEqualTo(Part(text = "sum", thought = true))
    assertThat(events[1].content?.parts?.single()).isEqualTo(Part(text = "raw", thought = true))
    assertThat(events[2].content?.parts?.single()?.functionCall)
      .isEqualTo(FunctionCall(id = "c1", name = "go", args = mapOf("x" to true)))

    val final = events[3]
    assertThat(final.partial).isFalse()
    assertThat(final.modelVersion).isEqualTo("gpt-5-fallback")
    assertThat(final.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(final.content?.parts?.map { it.text ?: it.functionCall?.name })
      .containsExactly("sum", "raw", "final text", "go")
      .inOrder()
  }

  @Test
  fun generateContentStream_reportsMalformedCallWhenNamelessCallHasNoTerminalEvent(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_item.added",
            outputIndex = 0,
            item = ResponsesOutputItem(type = "function_call", callId = "c1", name = ""),
          ),
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 0,
            item = ResponsesOutputItem(type = "function_call", arguments = JsonPrimitive("{}")),
          ),
        )

      assertThat(events).hasSize(1)
      assertThat(events.single().partial).isFalse()
      assertThat(events.single().finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
    }

  @Test
  fun generateContentStream_reportsMalformedCallWhenArgumentsTruncateWithoutTerminalEvent(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_item.added",
            outputIndex = 0,
            item = ResponsesOutputItem(type = "function_call", callId = "c1", name = "go"),
          ),
          ResponsesStreamEvent(
            type = "response.function_call_arguments.delta",
            outputIndex = 0,
            delta = "{truncated",
          ),
        )

      assertThat(events.single().finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
    }

  @Test
  fun generateContentStream_emitsNothingForEmptyStream(): Unit = runBlocking {
    assertThat(stream()).isEmpty()
  }

  @Test
  fun generateContentStream_correlatesReasoningDoneEventsByItemIdWithoutOutputIndex(): Unit =
    runBlocking {
      val final =
        stream(
            ResponsesStreamEvent(
              type = "response.reasoning_summary_text.done",
              itemId = "r1",
              summaryIndex = 0,
              text = "summary done",
            ),
            ResponsesStreamEvent(
              type = "response.reasoning_summary_part.done",
              itemId = "r1",
              summaryIndex = 1,
              part = ResponsesContentPart(text = " + part"),
            ),
            ResponsesStreamEvent(
              type = "response.reasoning_text.done",
              itemId = "r1",
              contentIndex = 0,
              text = "reasoning done",
            ),
          )
          .single()

      assertThat(final.finishReason).isEqualTo(FinishReason.STOP)
      assertThat(final.content?.parts)
        .containsExactly(
          Part(text = "summary done + part", thought = true),
          Part(text = "reasoning done", thought = true),
        )
        .inOrder()
    }

  @Test
  fun generateContentStream_correlatesMessageAndRefusalByItemIdWithoutOutputIndex(): Unit =
    runBlocking {
      val final =
        stream(
            ResponsesStreamEvent(
              type = "response.content_part.done",
              itemId = "m1",
              contentIndex = 0,
              part = ResponsesContentPart(text = "part done"),
            ),
            ResponsesStreamEvent(
              type = "response.output_item.done",
              item =
                ResponsesOutputItem(
                  id = "m2",
                  type = "message",
                  content = listOf(ResponsesContentPart(type = "refusal", refusal = "blocked")),
                ),
            ),
          )
          .single()

      assertThat(final.finishReason).isEqualTo(FinishReason.STOP)
      assertThat(final.content?.parts)
        .containsExactly(Part(text = "part done"), Part(text = "OpenAI refusal: blocked"))
        .inOrder()
    }

  @Test
  fun generateContentStream_correlatesFunctionCallArgsDoneByItemIdWithoutOutputIndex(): Unit =
    runBlocking {
      val final =
        stream(
            ResponsesStreamEvent(
              type = "response.output_item.added",
              item =
                ResponsesOutputItem(
                  id = "fc1",
                  callId = "call_1",
                  type = "function_call",
                  name = "lookup",
                ),
            ),
            ResponsesStreamEvent(
              type = "response.function_call_arguments.delta",
              itemId = "fc1",
              delta = """{"q":"partial"}""",
            ),
            ResponsesStreamEvent(
              type = "response.function_call_arguments.done",
              itemId = "fc1",
              arguments = """{"q":"final"}""",
            ),
          )
          .single()

      assertThat(final.finishReason).isEqualTo(FinishReason.STOP)
      assertThat(final.content?.parts?.single()?.functionCall)
        .isEqualTo(FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "final")))
    }

  @Test
  fun generateContentStream_defaultsStatusWhenTerminalEventOmitsResponse(): Unit = runBlocking {
    val events = stream(ResponsesStreamEvent(type = "response.incomplete"))

    assertThat(events.single().finishReason).isEqualTo(FinishReason.OTHER)
  }

  @Test
  fun generateContentStream_ignoresDowngradedCompletedStatusOnIncompleteEvent(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.incomplete",
            response = ResponsesResponse(status = "completed"),
          )
        )

      assertThat(events.single().finishReason).isEqualTo(FinishReason.OTHER)
    }

  @Test
  fun generateContentStream_defaultsStatusWhenCompletedEventOmitsStatus(): Unit = runBlocking {
    val events =
      stream(ResponsesStreamEvent(type = "response.completed", response = ResponsesResponse()))

    assertThat(events.single().finishReason).isEqualTo(FinishReason.STOP)
  }

  @Test
  fun generateContentStream_dropsContentWhenFailedEventCarriesWeakStatus(): Unit = runBlocking {
    for (weakStatus in listOf("", "in_progress", "incomplete")) {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 0,
            contentIndex = 0,
            delta = "partial",
          ),
          ResponsesStreamEvent(
            type = "response.failed",
            response = ResponsesResponse(status = weakStatus),
          ),
        )
      val final = events.last()
      assertWithMessage("weakStatus='$weakStatus'")
        .that(final.finishReason)
        .isEqualTo(FinishReason.OTHER)
      assertWithMessage("weakStatus='$weakStatus'").that(final.content).isNull()
    }
  }

  @Test
  fun generateContentStream_keepsAccumulatedPartsWhenCompletedEventOmitsOutput(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 0,
            contentIndex = 0,
            delta = "hello ",
          ),
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 0,
            contentIndex = 0,
            delta = "world",
          ),
          ResponsesStreamEvent(type = "response.completed"),
        )

      assertThat(events).hasSize(3)
      assertThat(events.take(2).all { it.partial }).isTrue()
      assertThat(events[2].partial).isFalse()
      assertThat(events[2].finishReason).isEqualTo(FinishReason.STOP)
      assertThat(events[2].content?.parts?.single()?.text).isEqualTo("hello world")
    }

  @Test
  fun generateContentStream_keepsAccumulatedPartsWhenIncompleteEventOmitsOutput(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 0,
            contentIndex = 0,
            delta = "partial",
          ),
          ResponsesStreamEvent(
            type = "response.incomplete",
            response =
              ResponsesResponse(
                status = "incomplete",
                incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
                usage = ResponsesUsage(inputTokens = 2, outputTokens = 3),
              ),
          ),
        )

      assertThat(events).hasSize(2)
      val final = events[1]
      assertThat(final.partial).isFalse()
      assertThat(final.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
      assertThat(final.content?.parts?.single()?.text).isEqualTo("partial")
      assertThat(final.usageMetadata?.totalTokenCount).isEqualTo(5)
    }

  @Test
  fun generateContentStream_dropsFallbackAndTerminalOutputOnFailed(): Unit = runBlocking {
    val functionCallItem =
      ResponsesOutputItem(
        type = "function_call",
        callId = "call_1",
        name = "delete_file",
        arguments = JsonPrimitive("""{"path":"x"}"""),
      )

    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "partial",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 1,
          item = functionCallItem,
        ),
        ResponsesStreamEvent(
          type = "response.failed",
          response =
            ResponsesResponse(
              status = "failed",
              output = listOf(functionCallItem),
              error = OpenAiError(type = "server_error"),
            ),
          error = OpenAiError(type = "fallback_error"),
        ),
      )

    assertThat(events.last().partial).isFalse()
    assertThat(events.last().finishReason).isEqualTo(FinishReason.OTHER)
    assertThat(events.last().content).isNull()
    assertThat(events.last().errorMessage).contains("server_error")
  }

  @Test
  fun generateContentStream_dropsFallbackAndTerminalOutputOnCancelled(): Unit = runBlocking {
    val functionCallItem =
      ResponsesOutputItem(
        type = "function_call",
        callId = "call_1",
        name = "delete_file",
        arguments = JsonPrimitive("""{"path":"x"}"""),
      )

    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item = functionCallItem,
        ),
        ResponsesStreamEvent(
          type = "response.completed",
          response = ResponsesResponse(status = "cancelled", output = listOf(functionCallItem)),
        ),
      )

    assertThat(events.last().partial).isFalse()
    assertThat(events.last().finishReason).isEqualTo(FinishReason.OTHER)
    assertThat(events.last().content).isNull()
  }

  @Test
  fun generateContentStream_preservesCallIdAndNonEmptyArgsWhenDoneOmitsThem(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              id = "fc_1",
              callId = "call_1",
              name = "lookup",
            ),
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.delta",
          outputIndex = 0,
          delta = """{"q":"a"}""",
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.done",
          outputIndex = 0,
          arguments = "",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item = ResponsesOutputItem(type = "function_call", id = "fc_1", name = "lookup"),
        ),
      )

    assertThat(events[0].partial).isTrue()
    assertThat(events[0].content?.parts?.single()?.functionCall)
      .isEqualTo(FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "a")))
    val final = events.last()
    assertThat(final.partial).isFalse()
    assertThat(final.content?.parts?.single()?.functionCall)
      .isEqualTo(FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "a")))
  }

  @Test
  fun generateContentStream_routesReasoningContentPartDoneToThought(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.content_part.done",
          outputIndex = 0,
          contentIndex = 0,
          part = ResponsesContentPart(type = "reasoning_text", text = "hidden thought"),
        )
      )

    assertThat(events.single().content?.parts?.single())
      .isEqualTo(Part(text = "hidden thought", thought = true))
  }

  @Test
  fun generateContentStream_correlatesKeylessFunctionCallItems(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          item = ResponsesOutputItem(type = "function_call", name = "lookup"),
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.delta",
          delta = """{"q":"adk"}""",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          item = ResponsesOutputItem(type = "function_call", name = "lookup"),
        ),
      )

    assertThat(events).hasSize(2)
    val partialCall = assertNotNull(events[0].content?.parts?.single()?.functionCall)
    val finalCall = assertNotNull(events[1].content?.parts?.single()?.functionCall)
    assertThat(partialCall.name).isEqualTo("lookup")
    assertThat(partialCall.args).isEqualTo(mapOf("q" to "adk"))
    assertThat(finalCall).isEqualTo(partialCall)
    assertThat(events[1].finishReason).isEqualTo(FinishReason.STOP)
  }

  @Test
  fun generateContentStream_correlatesKeylessMessageItems(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          item = ResponsesOutputItem(type = "message"),
        ),
        ResponsesStreamEvent(type = "response.output_text.delta", delta = "Hello"),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          item =
            ResponsesOutputItem(
              type = "message",
              content = listOf(ResponsesContentPart(type = "output_text", text = "Hello")),
            ),
        ),
      )

    assertThat(events.last().content?.parts).containsExactly(Part(text = "Hello"))
  }

  @Test
  fun generateContentStream_preservesGeneratedCallIdWithoutOutputIndex(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          item = ResponsesOutputItem(type = "function_call", name = "lookup"),
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          item =
            ResponsesOutputItem(
              type = "function_call",
              name = "lookup",
              arguments = JsonPrimitive("""{"q":"a"}"""),
            ),
        ),
        ResponsesStreamEvent(
          type = "response.completed",
          response =
            ResponsesResponse(
              status = "completed",
              output =
                listOf(
                  ResponsesOutputItem(
                    type = "function_call",
                    name = "lookup",
                    arguments = JsonPrimitive("""{"q":"a"}"""),
                  )
                ),
            ),
        ),
      )

    val partialId = assertNotNull(events[0].content?.parts?.single()?.functionCall?.id)
    val finalId = assertNotNull(events[1].content?.parts?.single()?.functionCall?.id)
    assertThat(finalId).isEqualTo(partialId)
  }

  @Test
  fun generateContentStream_doesNotReuseIndexedCallIdForEarlierUnstreamedIndex(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 1,
            item =
              ResponsesOutputItem(
                type = "function_call",
                callId = "call_b",
                name = "second",
                arguments = JsonPrimitive("{}"),
              ),
          ),
          ResponsesStreamEvent(
            type = "response.completed",
            response =
              ResponsesResponse(
                status = "completed",
                output =
                  listOf(
                    ResponsesOutputItem(
                      type = "function_call",
                      id = "fc_0",
                      name = "first",
                      arguments = JsonPrimitive("{}"),
                    ),
                    ResponsesOutputItem(
                      type = "function_call",
                      callId = "call_b",
                      name = "second",
                      arguments = JsonPrimitive("{}"),
                    ),
                  ),
              ),
          ),
        )

      val parts = assertNotNull(events.last().content).parts
      assertThat(parts.map { it.functionCall?.id }).containsExactly("fc_0", "call_b").inOrder()
    }

  @Test
  fun generateContentStream_marksMalformedNonStringArguments(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              callId = "call_1",
              name = "lookup",
              arguments = JsonObject(mapOf("x" to JsonPrimitive(1))),
            ),
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              callId = "call_1",
              name = "lookup",
              arguments = JsonObject(mapOf("x" to JsonPrimitive(1))),
            ),
        ),
      )

    assertThat(events).hasSize(1)
    assertThat(events[0].partial).isFalse()
    assertThat(events[0].content).isNull()
    assertThat(events[0].finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
  }

  @Test
  fun generateContentStream_suppressesDuplicateFunctionCallDonePartial(): Unit = runBlocking {
    val done =
      ResponsesStreamEvent(
        type = "response.output_item.done",
        outputIndex = 0,
        item =
          ResponsesOutputItem(
            type = "function_call",
            callId = "call_1",
            name = "lookup",
            arguments = JsonPrimitive("{}"),
          ),
      )

    val events = stream(done, done)

    assertThat(events.count { it.partial }).isEqualTo(1)
  }

  @Test
  fun generateContentStream_doesNotPersistGeneratedCallIdWhenDoneItemFailsToBuild(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 0,
            item =
              ResponsesOutputItem(
                type = "function_call",
                name = "",
                arguments = JsonPrimitive("{}"),
              ),
          ),
          ResponsesStreamEvent(
            type = "response.completed",
            response =
              ResponsesResponse(
                status = "completed",
                output =
                  listOf(
                    ResponsesOutputItem(
                      type = "function_call",
                      id = "fc_0",
                      name = "lookup",
                      arguments = JsonPrimitive("{}"),
                    )
                  ),
              ),
          ),
        )

      assertThat(events).hasSize(1)
      assertThat(events.single().partial).isFalse()
      assertThat(events.single().content?.parts?.single()?.functionCall?.id).isEqualTo("fc_0")
    }

  @Test
  fun generateContentStream_dropsIncompleteStatusFunctionCall(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              status = "incomplete",
              callId = "call_1",
              name = "lookup",
              arguments = JsonPrimitive(""),
            ),
        ),
        ResponsesStreamEvent(
          type = "response.incomplete",
          response =
            ResponsesResponse(
              status = "incomplete",
              incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        ),
      )

    assertThat(events).hasSize(1)
    assertThat(events[0].partial).isFalse()
    assertThat(events[0].content).isNull()
    assertThat(events[0].finishReason).isEqualTo(FinishReason.MAX_TOKENS)
  }

  @Test
  fun generateContentStream_dropsTruncatedLastFunctionCallOnIncompleteStream(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 0,
          item = ResponsesOutputItem(type = "function_call", callId = "call_1", name = "lookup"),
        ),
        ResponsesStreamEvent(
          type = "response.incomplete",
          response =
            ResponsesResponse(
              status = "incomplete",
              incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        ),
      )

    assertThat(events.single().content).isNull()
    assertThat(events.single().finishReason).isEqualTo(FinishReason.MAX_TOKENS)
  }

  @Test
  fun generateContentStream_dropsInProgressStatusFunctionCall(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              status = "in_progress",
              callId = "call_1",
              name = "lookup",
              arguments = JsonPrimitive("{}"),
            ),
        )
      )

    assertThat(events).hasSize(1)
    assertThat(events.single().partial).isFalse()
    assertThat(events.single().content).isNull()
    assertThat(events.single().finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
  }

  @Test
  fun generateContentStream_keepsEarlierFunctionCallOnIncompleteStream(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              callId = "call_1",
              name = "lookup",
              arguments = JsonPrimitive("""{"q":"ok"}"""),
            ),
        ),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 1,
          contentIndex = 0,
          delta = "partial",
        ),
        ResponsesStreamEvent(
          type = "response.incomplete",
          response =
            ResponsesResponse(
              status = "incomplete",
              incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        ),
      )

    val final = events.last()
    assertThat(final.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(final.content?.parts)
      .containsExactly(
        Part(
          functionCall = FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "ok"))
        ),
        Part(text = "partial"),
      )
      .inOrder()
  }

  @Test
  fun generateContentStream_keepsCompletedLastFunctionCallOnIncompleteStream(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              status = "completed",
              callId = "call_2",
              name = "lookup",
              arguments = JsonPrimitive("""{"q":"done"}"""),
            ),
        ),
        ResponsesStreamEvent(
          type = "response.incomplete",
          response =
            ResponsesResponse(
              status = "incomplete",
              incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        ),
      )

    val final = events.last()
    assertThat(final.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(final.content?.parts?.single()?.functionCall)
      .isEqualTo(FunctionCall(id = "call_2", name = "lookup", args = mapOf("q" to "done")))
  }

  @Test
  fun generateContentStream_keepsEarlierFunctionCallInIncompleteTerminalOutput(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.incomplete",
            response =
              ResponsesResponse(
                status = "incomplete",
                incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
                output =
                  listOf(
                    ResponsesOutputItem(
                      type = "function_call",
                      callId = "call_1",
                      name = "lookup",
                      arguments = JsonPrimitive("""{"q":"ok"}"""),
                    ),
                    ResponsesOutputItem(
                      type = "message",
                      content = listOf(ResponsesContentPart(type = "output_text", text = "partial")),
                    ),
                  ),
              ),
          )
        )

      assertThat(events.single().finishReason).isEqualTo(FinishReason.MAX_TOKENS)
      assertThat(events.single().content?.parts)
        .containsExactly(
          Part(
            functionCall = FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "ok"))
          ),
          Part(text = "partial"),
        )
        .inOrder()
    }

  @Test
  fun generateContentStream_fallsBackToPartTextWhenEventTextIsEmpty(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.content_part.done",
          outputIndex = 0,
          contentIndex = 0,
          text = "",
          part = ResponsesContentPart(type = "output_text", text = "hello"),
        )
      )

    assertThat(events.single().content?.parts).containsExactly(Part(text = "hello"))
  }

  @Test
  fun generateContentStream_ignoresEmptyTextAndReasoningDeltas(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(type = "response.output_text.delta", outputIndex = 0, delta = ""),
        ResponsesStreamEvent(
          type = "response.reasoning_summary_text.delta",
          outputIndex = 1,
          delta = "",
        ),
        ResponsesStreamEvent(type = "response.reasoning_text.delta", outputIndex = 1, delta = ""),
      )

    assertThat(events).isEmpty()
  }

  @Test
  fun generateContentStream_ignoresEmptyDoneTextAndRefusalContentPartDone(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "kept",
        ),
        ResponsesStreamEvent(
          type = "response.content_part.done",
          outputIndex = 0,
          contentIndex = 0,
          text = "",
          part = ResponsesContentPart(type = "output_text", text = ""),
        ),
        ResponsesStreamEvent(
          type = "response.content_part.done",
          outputIndex = 0,
          contentIndex = 1,
          part = ResponsesContentPart(type = "refusal", text = "ignored"),
        ),
      )

    assertThat(events).hasSize(2)
    assertThat(events[0].partial).isTrue()
    assertThat(events[1].partial).isFalse()
    assertThat(events[1].content?.parts).containsExactly(Part(text = "kept"))
  }

  @Test
  fun generateContentStream_fallsBackToAccumulatedTextWhenMessageDoneHasEmptyContent(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 0,
            contentIndex = 0,
            delta = "kept",
          ),
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 0,
            item = ResponsesOutputItem(type = "message", content = emptyList()),
          ),
        )

      assertThat(events).hasSize(2)
      assertThat(events.last().partial).isFalse()
      assertThat(events.last().content?.parts).containsExactly(Part(text = "kept"))
    }

  @Test
  fun generateContentStream_omitsEmptyMessageAndMissingReasoningParts(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.reasoning_summary_text.delta",
          outputIndex = 0,
          summaryIndex = 0,
          delta = "only summary",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 1,
          item = ResponsesOutputItem(type = "message"),
        ),
      )

    assertThat(events).hasSize(2)
    assertThat(events[0].partial).isTrue()
    assertThat(events[1].partial).isFalse()
    assertThat(events[1].content?.parts)
      .containsExactly(Part(text = "only summary", thought = true))
  }

  @Test
  fun generateContentStream_updatesCallIdentityAndCorrelatesByCallIdFallback(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.function_call_arguments.delta",
          callId = "call_a",
          name = "alpha",
          delta = """{"a":1}""",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          item = ResponsesOutputItem(type = "function_call", callId = "call_a"),
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.delta",
          callId = "call_a2",
          name = "alpha2",
          delta = """{"a":2}""",
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.done",
          callId = "call_b",
          name = "beta",
          arguments = """{"b":1}""",
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.done",
          callId = "call_b2",
          name = "beta2",
          arguments = """{"b":2}""",
        ),
      )

    assertThat(events).hasSize(2)
    assertThat(events.first().partial).isTrue()
    assertThat(events.last().finishReason).isEqualTo(FinishReason.STOP)
    assertThat(events.last().content?.parts?.map { it.functionCall })
      .containsExactly(
        FunctionCall(id = "call_a", name = "alpha", args = mapOf("a" to 1.0)),
        FunctionCall(id = "call_a2", name = "alpha2", args = mapOf("a" to 2.0)),
        FunctionCall(id = "call_b", name = "beta", args = mapOf("b" to 1.0)),
        FunctionCall(id = "call_b2", name = "beta2", args = mapOf("b" to 2.0)),
      )
      .inOrder()
  }

  @Test
  fun generateContentStream_correlatesEmptyCallIdFallback(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          item = ResponsesOutputItem(type = "function_call", callId = "", name = "go"),
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.delta",
          callId = "",
          delta = """{"ok":false}""",
        ),
        ResponsesStreamEvent(
          type = "response.function_call_arguments.done",
          callId = "",
          arguments = """{"ok":true}""",
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          item = ResponsesOutputItem(type = "function_call", callId = "", name = "go"),
        ),
      )

    assertThat(events.last().finishReason).isEqualTo(FinishReason.STOP)
    val call = assertNotNull(events.last().content?.parts?.single()?.functionCall)
    assertThat(call.name).isEqualTo("go")
    assertThat(call.args).isEqualTo(mapOf("ok" to true))
  }

  @Test
  fun generateContentStream_correlatesEmptyItemIdUsingItemObjectId(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          itemId = "",
          item = ResponsesOutputItem(id = "m_id", type = "message"),
        ),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          itemId = "m_id",
          delta = "matched",
        ),
      )

    assertThat(events).hasSize(2)
    assertThat(events.last().partial).isFalse()
    assertThat(events.last().content?.parts).containsExactly(Part(text = "matched"))
  }

  @Test
  fun generateContentStream_usesEventErrorWhenFailedResponseOmitsError(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.failed",
          response = ResponsesResponse(status = "failed", error = null),
          error = OpenAiError(type = "rate_limit_error"),
        )
      )

    assertThat(events.single().errorMessage).contains("rate_limit_error")
  }

  @Test
  fun generateContentStream_preservesCancelledStatusOnFailedEvent(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.failed",
          response = ResponsesResponse(status = "cancelled"),
        )
      )

    assertThat(events.single().errorMessage).contains("cancelled")
  }

  @Test
  fun generateContentStream_dropsPartialContentWhenIncompleteEventCarriesFailedStatus(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_text.delta",
            outputIndex = 0,
            contentIndex = 0,
            delta = "partial",
          ),
          ResponsesStreamEvent(
            type = "response.incomplete",
            response = ResponsesResponse(status = "failed"),
          ),
        )

      assertThat(events.last().content).isNull()
      assertThat(events.last().errorMessage).contains("failed")
    }

  @Test
  fun generateContentStream_preservesIncompleteStatusOnCompletedEvent(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.completed",
          response =
            ResponsesResponse(
              status = "incomplete",
              incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
            ),
        )
      )

    assertThat(events.single().finishReason).isEqualTo(FinishReason.MAX_TOKENS)
  }

  @Test
  fun generateContentStream_backfillsNullItemTypeFromLaterDelta(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 0,
          item = ResponsesOutputItem(type = null),
        ),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "typed later",
        ),
      )

    assertThat(events).hasSize(2)
    assertThat(events.last().partial).isFalse()
    assertThat(events.last().content?.parts).containsExactly(Part(text = "typed later"))
  }

  @Test
  fun generateContentStream_backfillsEmptyItemTypeFromLaterDelta(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 0,
          item = ResponsesOutputItem(type = ""),
        ),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "typed later",
        ),
      )

    assertThat(events).hasSize(2)
    assertThat(events.last().partial).isFalse()
    assertThat(events.last().content?.parts).containsExactly(Part(text = "typed later"))
  }

  @Test
  fun generateContentStream_preservesExistingItemTypeWhenDoneTypeIsNull(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(
          type = "response.output_item.added",
          outputIndex = 0,
          item =
            ResponsesOutputItem(
              type = "function_call",
              callId = "c1",
              name = "go",
              arguments = JsonPrimitive("{}"),
            ),
        ),
        ResponsesStreamEvent(
          type = "response.output_item.done",
          outputIndex = 0,
          item = ResponsesOutputItem(type = null),
        ),
      )

    assertThat(events.single().content?.parts?.single()?.functionCall)
      .isEqualTo(FunctionCall(id = "c1", name = "go", args = emptyMap()))
  }

  @Test
  fun generateContentStream_preservesCallIdentityAndDeltaArgsWhenDoneFieldsAreEmpty(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_item.added",
            outputIndex = 0,
            item = ResponsesOutputItem(type = "function_call", callId = "call_1", name = "lookup"),
          ),
          ResponsesStreamEvent(
            type = "response.function_call_arguments.delta",
            outputIndex = 0,
            delta = """{"q":"old"}""",
          ),
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 0,
            item =
              ResponsesOutputItem(
                type = "function_call",
                callId = "",
                name = "",
                arguments = JsonPrimitive(""),
              ),
          ),
        )

      assertThat(events.last().content?.parts?.single()?.functionCall)
        .isEqualTo(FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "old")))
    }

  @Test
  fun generateContentStream_usesItemIdFallbackAndOverwritesDeltaArgsOnItemDone(): Unit =
    runBlocking {
      val events =
        stream(
          ResponsesStreamEvent(
            type = "response.output_item.added",
            outputIndex = 0,
            item = ResponsesOutputItem(type = "function_call", id = "fc_fallback", name = "lookup"),
          ),
          ResponsesStreamEvent(
            type = "response.function_call_arguments.delta",
            outputIndex = 0,
            delta = """{"q":"old"}""",
          ),
          ResponsesStreamEvent(
            type = "response.output_item.done",
            outputIndex = 0,
            item =
              ResponsesOutputItem(
                type = "function_call",
                arguments = JsonPrimitive("""{"q":"new"}"""),
              ),
          ),
        )

      assertThat(events.last().content?.parts?.single()?.functionCall)
        .isEqualTo(FunctionCall(id = "fc_fallback", name = "lookup", args = mapOf("q" to "new")))
    }

  @Test
  fun generateContentStream_combinesUnindexedAndOutOfOrderIndexedDeltas(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(type = "response.output_text.delta", outputIndex = 0, delta = "u1-"),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 1,
          delta = "-i1",
        ),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "i0",
        ),
      )

    assertThat(events.last().content?.parts).containsExactly(Part(text = "u1-i0-i1"))
  }

  @Test
  fun generateContentStream_replacesUnindexedAndIndexedDeltasOnUnindexedDone(): Unit = runBlocking {
    val events =
      stream(
        ResponsesStreamEvent(type = "response.output_text.delta", outputIndex = 0, delta = "u1-"),
        ResponsesStreamEvent(
          type = "response.output_text.delta",
          outputIndex = 0,
          contentIndex = 0,
          delta = "i0",
        ),
        ResponsesStreamEvent(type = "response.output_text.done", outputIndex = 0, text = "replaced"),
      )

    assertThat(events.last().content?.parts).containsExactly(Part(text = "replaced"))
  }

  private fun streamingModel(vararg events: ResponsesStreamEvent): Responses =
    Responses(FakeResponsesClient(streamEvents = events.toList()), "gpt-5")

  private suspend fun stream(vararg events: ResponsesStreamEvent): List<LlmResponse> =
    streamingModel(*events).generateContent(LlmRequest(), stream = true).toList()

  private class FakeResponsesClient(
    private val onCreate: suspend (ResponsesRequest) -> ResponsesResponse = { ResponsesResponse() },
    private val streamEvents: List<ResponsesStreamEvent> = emptyList(),
    private val onStream: (ResponsesRequest) -> Flow<ResponsesStreamEvent> = {
      flow { for (event in streamEvents) emit(event) }
    },
  ) : ResponsesClient {
    override suspend fun create(request: ResponsesRequest): ResponsesResponse = onCreate(request)

    override fun createStream(request: ResponsesRequest): Flow<ResponsesStreamEvent> =
      onStream(request)
  }
}
