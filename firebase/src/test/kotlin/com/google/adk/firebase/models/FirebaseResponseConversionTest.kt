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

package com.google.adk.firebase.models

import com.google.adk.firebase.utils.Conversions
import com.google.adk.kt.logging.Level
import com.google.adk.kt.logging.SafeLogger
import com.google.adk.kt.types.Citation
import com.google.adk.kt.types.CitationMetadata
import com.google.adk.kt.types.Content as AdkContent
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.UsageMetadata
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.firebase.ai.type.BlockReason
import com.google.firebase.ai.type.Candidate
import com.google.firebase.ai.type.Citation as FirebaseCitation
import com.google.firebase.ai.type.CitationMetadata as FirebaseCitationMetadata
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FinishReason as FirebaseFinishReason
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.GroundingMetadata as FirebaseGroundingMetadata
import com.google.firebase.ai.type.Part as FirebasePart
import com.google.firebase.ai.type.PromptBlockedException
import com.google.firebase.ai.type.PromptFeedback
import com.google.firebase.ai.type.ResponseStoppedException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.UsageMetadata as FirebaseUsageMetadata
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock

/**
 * Tests how Firebase responses are converted to ADK responses, both individually and when streamed.
 *
 * firebase-ai keeps the response constructors internal, so these tests mock the final response
 * classes, which requires Mockito's inline mock maker.
 */
@RunWith(JUnit4::class)
class FirebaseResponseConversionTest {

  /** An empty response (no candidate) is not flagged as an error. */
  @Test
  fun convertResponse_noCandidate_hasNoError() {
    val llmResponse = Conversions().convertResponse(emptyResponse())

    assertThat(llmResponse.errorCode).isNull()
    assertThat(llmResponse.errorMessage).isNull()
  }

  /**
   * A blocked response with no candidate derives a finish reason and error from the block reason.
   */
  @Test
  fun convertResponse_blockedNoCandidate_hasError() {
    val llmResponse = Conversions().convertResponse(blockedResponse())

    assertThat(llmResponse.finishReason).isEqualTo(FinishReason.SAFETY)
    assertThat(llmResponse.errorCode).isEqualTo(FinishReason.SAFETY.name)
    assertThat(llmResponse.errorMessage).isEqualTo("blocked")
  }

  /**
   * A prompt-block chunk is emitted as a partial, then a terminal response flagged with the error.
   */
  @Test
  fun blockFeedbackChunk_emitsPartialThenErrorTerminal() {
    val responses = runBlocking { streamToLlmResponses(flowOf(blockedResponse())).toList() }

    assertThat(responses).hasSize(2)

    // First: the block chunk itself, surfaced as a partial.
    assertThat(responses[0].partial).isTrue()
    assertThat(responses[0].errorCode).isEqualTo(FinishReason.SAFETY.name)

    // Then: the aggregated terminal response, carrying the block as a non-partial error.
    val terminal = responses[1]
    assertThat(terminal.partial).isFalse()
    assertThat(terminal.finishReason).isEqualTo(FinishReason.SAFETY)
    assertThat(terminal.errorCode).isEqualTo(FinishReason.SAFETY.name)
    assertThat(terminal.errorMessage).isEqualTo("blocked")
  }

  /** An empty chunk yields an empty partial, then an empty, error-free final response. */
  @Test
  fun contentlessChunk_emitsPartialThenEmptyTerminal() {
    val responses = runBlocking { streamToLlmResponses(flowOf(emptyResponse())).toList() }

    assertThat(responses).hasSize(2)

    // First: the contentless chunk, surfaced as a partial.
    assertThat(responses[0].partial).isTrue()
    assertThat(responses[0].errorCode).isNull()

    // Then: the aggregated non-partial terminal frame — empty and error-free.
    val terminal = responses[1]
    assertThat(terminal.partial).isFalse()
    assertThat(terminal.content).isNull()
    assertThat(terminal.finishReason).isNull()
    assertThat(terminal.errorCode).isNull()
    assertThat(terminal.errorMessage).isNull()
  }

  /** Calls that repeat a model-provided ID run once: the final keeps the first. */
  @Test
  fun repeatedModelIdChunks_finalKeepsTheFirstCall() {
    val responses = runBlocking {
      streamToLlmResponses(
          flowOf(
            callResponse("get_weather", id = "call-1"),
            callResponse("get_time", id = "call-1"),
          )
        )
        .toList()
    }

    assertThat(responses.last().content?.parts?.map { it.functionCall?.name })
      .containsExactly("get_weather")
  }

  /**
   * Non-streaming and streaming exception recovery produce identical non-partial terminal
   * responses for all cases with stable function-call IDs and non-empty single model text (or
   * null/empty-parts error content). `STOP` with empty parts is exempt and tested separately below.
   */
  @Test
  fun exceptionRecovery_streamingMatchesNonStreaming(): Unit = runBlocking {
    val usage = usageMetadata(prompt = 10, candidates = 5, total = 15)
    val expectedUsage = expectedUsageMetadata(prompt = 10, candidates = 5, total = 15)
    val citation = citationMetadata(title = "Doc", uri = "https://example.com")
    val expectedCitation =
      CitationMetadata(
        citationSources =
          listOf(Citation(title = "Doc", uri = "https://example.com", startIndex = 0, endIndex = 0))
      )
    val grounding = groundingMetadata("adk kotlin")
    val expectedGrounding = GroundingMetadata(webSearchQueries = listOf("adk kotlin"))

    val cases =
      listOf(
        ParityCase(
          name = "stopped_safety_with_message_text_and_metadata",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = textContent("hi"),
                      finishReason = FirebaseFinishReason.SAFETY,
                      finishMessage = "msg",
                      citationMetadata = citation,
                      groundingMetadata = grounding,
                    )
                  ),
                usageMetadata = usage,
              )
            ),
          expectedFinishReason = FinishReason.SAFETY,
          expectedErrorCode = "SAFETY",
          expectedErrorMessage = "msg",
          expectedContent = AdkContent(role = "model", parts = listOf(Part(text = "hi"))),
          expectedUsage = expectedUsage,
          expectedCitation = expectedCitation,
          expectedGrounding = expectedGrounding,
        ),
        ParityCase(
          name = "stopped_max_tokens_no_messages",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = textContent("cut"),
                      finishReason = FirebaseFinishReason.MAX_TOKENS,
                    )
                  )
              )
            ),
          expectedFinishReason = FinishReason.MAX_TOKENS,
          expectedErrorCode = "MAX_TOKENS",
          expectedErrorMessage = "Unknown error.",
          expectedContent = AdkContent(role = "model", parts = listOf(Part(text = "cut"))),
        ),
        ParityCase(
          name = "stopped_max_tokens_falls_back_to_block_reason_message",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = textContent("cut"),
                      finishReason = FirebaseFinishReason.MAX_TOKENS,
                    )
                  ),
                promptFeedback = feedback(blockReason = null, blockReasonMessage = "bm"),
              )
            ),
          expectedFinishReason = FinishReason.MAX_TOKENS,
          expectedErrorCode = "MAX_TOKENS",
          expectedErrorMessage = "bm",
          expectedContent = AdkContent(role = "model", parts = listOf(Part(text = "cut"))),
        ),
        ParityCase(
          name = "stopped_safety_empty_content_shell_normalized_to_null",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = Content("model", emptyList()),
                      finishReason = FirebaseFinishReason.SAFETY,
                      finishMessage = "blocked",
                    )
                  )
              )
            ),
          expectedFinishReason = FinishReason.SAFETY,
          expectedErrorCode = "SAFETY",
          expectedErrorMessage = "blocked",
          expectedContent = null,
        ),
        ParityCase(
          name = "stopped_unknown_normalized_to_other_prefers_fallback_message",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = Content("model", emptyList()),
                      finishReason = FirebaseFinishReason.UNKNOWN,
                    )
                  )
              ),
              message = "Content generation stopped. Reason: IMAGE_SAFETY",
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "Content generation stopped. Reason: IMAGE_SAFETY",
          expectedContent = null,
        ),
        ParityCase(
          name = "stopped_unknown_normalized_to_other_all_messages_null",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = Content("model", emptyList()),
                      finishReason = FirebaseFinishReason.UNKNOWN,
                    )
                  )
              ),
              message = null,
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "Unknown error.",
          expectedContent = null,
        ),
        ParityCase(
          name = "stopped_unknown_normalized_to_other_prefers_finish_message",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = Content("model", emptyList()),
                      finishReason = FirebaseFinishReason.UNKNOWN,
                      finishMessage = "explicit reason",
                    )
                  )
              ),
              message = "Content generation stopped. Reason: IMAGE_SAFETY",
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "explicit reason",
          expectedContent = null,
        ),
        ParityCase(
          name = "stopped_mixed_stop_then_safety_returns_first_candidate_success",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = textContent("ok"),
                      finishReason = FirebaseFinishReason.STOP,
                    ),
                    candidate(
                      content = Content("model", emptyList()),
                      finishReason = FirebaseFinishReason.SAFETY,
                    ),
                  )
              )
            ),
          expectedFinishReason = FinishReason.STOP,
          expectedErrorCode = null,
          expectedErrorMessage = null,
          expectedContent = AdkContent(role = "model", parts = listOf(Part(text = "ok"))),
        ),
        ParityCase(
          name = "stopped_mixed_null_then_max_tokens_reports_other_candidate_reason",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(content = textContent("part"), finishReason = null),
                    candidate(
                      content = textContent("other"),
                      finishReason = FirebaseFinishReason.MAX_TOKENS,
                    ),
                  )
              ),
              message = "Content generation stopped. Reason: null",
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage =
            "Generation stopped before the first candidate finished (another candidate " +
              "stopped with reason: MAX_TOKENS).",
          expectedContent = AdkContent(role = "model", parts = listOf(Part(text = "part"))),
        ),
        ParityCase(
          name = "stopped_safety_preserves_complete_function_call",
          error =
            stoppedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content =
                        Content("model", listOf(FunctionCallPart("get_weather", emptyMap(), "c1"))),
                      finishReason = FirebaseFinishReason.SAFETY,
                      finishMessage = "stopped",
                    )
                  )
              )
            ),
          expectedFinishReason = FinishReason.SAFETY,
          expectedErrorCode = "SAFETY",
          expectedErrorMessage = "stopped",
          expectedContent =
            AdkContent(
              role = "model",
              parts = listOf(Part(functionCall = FunctionCall(name = "get_weather", id = "c1"))),
            ),
        ),
        ParityCase(
          name = "blocked_prohibited_content_clears_content",
          error =
            blockedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = textContent("secret"),
                      finishReason = FirebaseFinishReason.STOP,
                    )
                  ),
                promptFeedback =
                  feedback(
                    blockReason = BlockReason.PROHIBITED_CONTENT,
                    blockReasonMessage = "nope",
                  ),
                usageMetadata = usage,
              )
            ),
          expectedFinishReason = FinishReason.PROHIBITED_CONTENT,
          expectedErrorCode = "PROHIBITED_CONTENT",
          expectedErrorMessage = "nope",
          expectedContent = null,
          expectedUsage = expectedUsage,
        ),
        ParityCase(
          name = "blocked_safety_null_message",
          error =
            blockedException(
              response(
                candidates = emptyList(),
                promptFeedback =
                  feedback(blockReason = BlockReason.SAFETY, blockReasonMessage = null),
              )
            ),
          expectedFinishReason = FinishReason.SAFETY,
          expectedErrorCode = "SAFETY",
          expectedErrorMessage = "Unknown error.",
          expectedContent = null,
        ),
        ParityCase(
          name = "blocked_unknown_maps_to_other",
          error =
            blockedException(
              response(
                candidates = emptyList(),
                promptFeedback =
                  feedback(blockReason = BlockReason.UNKNOWN, blockReasonMessage = "armor"),
              )
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "armor",
          expectedContent = null,
        ),
        ParityCase(
          name = "blocked_safety_overrides_stop_candidate_with_call",
          error =
            blockedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content =
                        Content("model", listOf(FunctionCallPart("get_weather", emptyMap(), "c1"))),
                      finishReason = FirebaseFinishReason.STOP,
                    )
                  ),
                promptFeedback =
                  feedback(blockReason = BlockReason.SAFETY, blockReasonMessage = "blocked"),
              )
            ),
          expectedFinishReason = FinishReason.SAFETY,
          expectedErrorCode = "SAFETY",
          expectedErrorMessage = "blocked",
          expectedContent = null,
        ),
        ParityCase(
          name = "blocked_null_feedback_falls_back_to_candidate_reason",
          error =
            blockedException(
              response(
                candidates =
                  listOf(
                    candidate(
                      content = textContent("secret"),
                      finishReason = FirebaseFinishReason.SAFETY,
                      finishMessage = "cand",
                    )
                  ),
                promptFeedback = null,
              )
            ),
          expectedFinishReason = FinishReason.SAFETY,
          expectedErrorCode = "SAFETY",
          expectedErrorMessage = "cand",
          expectedContent = null,
        ),
        ParityCase(
          name = "blocked_null_reason_uses_block_reason_message",
          error =
            blockedException(
              response(
                candidates = emptyList(),
                promptFeedback = feedback(blockReason = null, blockReasonMessage = "custom"),
              )
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "custom",
          expectedContent = null,
        ),
        ParityCase(
          name = "blocked_null_response_uses_exception_message",
          error = blockedException(response = null, message = "The prompt could not be submitted"),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "The prompt could not be submitted",
          expectedContent = null,
        ),
        // Defensive mock-only cases.
        ParityCase(
          name = "stopped_empty_candidates_uses_fallback_message",
          error =
            stoppedException(
              response(candidates = emptyList(), usageMetadata = usage),
              message = "fallback",
            ),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "fallback",
          expectedContent = null,
          expectedUsage = expectedUsage,
        ),
        ParityCase(
          name = "blocked_null_response_and_null_message",
          error = blockedException(response = null, message = null),
          expectedFinishReason = FinishReason.OTHER,
          expectedErrorCode = "OTHER",
          expectedErrorMessage = "Unknown error.",
          expectedContent = null,
        ),
      )

    for (case in cases) {
      val nonStreaming = generateToLlmResponse(Conversions(RecordingLogger())) { throw case.error }
      val streaming =
        streamToLlmResponses(flow { throw case.error }, Conversions(RecordingLogger())).single()

      assertWithMessage("case=${case.name} streaming == nonStreaming")
        .that(streaming)
        .isEqualTo(nonStreaming)
      assertWithMessage("case=${case.name} partial").that(nonStreaming.partial).isFalse()
      assertWithMessage("case=${case.name} turnComplete").that(nonStreaming.turnComplete).isNull()
      assertWithMessage("case=${case.name} finishReason")
        .that(nonStreaming.finishReason)
        .isEqualTo(case.expectedFinishReason)
      assertWithMessage("case=${case.name} errorCode")
        .that(nonStreaming.errorCode)
        .isEqualTo(case.expectedErrorCode)
      assertWithMessage("case=${case.name} errorMessage")
        .that(nonStreaming.errorMessage)
        .isEqualTo(case.expectedErrorMessage)
      assertWithMessage("case=${case.name} content")
        .that(nonStreaming.content)
        .isEqualTo(case.expectedContent)
      assertWithMessage("case=${case.name} usageMetadata")
        .that(nonStreaming.usageMetadata)
        .isEqualTo(case.expectedUsage)
      assertWithMessage("case=${case.name} citationMetadata")
        .that(nonStreaming.citationMetadata)
        .isEqualTo(case.expectedCitation)
      assertWithMessage("case=${case.name} groundingMetadata")
        .that(nonStreaming.groundingMetadata)
        .isEqualTo(case.expectedGrounding)
    }
  }

  /**
   * When candidate 0 finished with `STOP` and empty parts, unary preserves the empty content shell
   * while streaming's aggregator normalizes empty parts to `null`.
   */
  @Test
  fun responseStopped_stopFirstCandidateWithEmptyParts_differsOnlyInEmptyContent(): Unit =
    runBlocking {
      val error =
        stoppedException(
          response(
            candidates =
              listOf(
                candidate(
                  content = Content("model", emptyList()),
                  finishReason = FirebaseFinishReason.STOP,
                ),
                candidate(
                  content = Content("model", emptyList()),
                  finishReason = FirebaseFinishReason.SAFETY,
                ),
              )
          )
        )

      val nonStreaming = generateToLlmResponse(Conversions(RecordingLogger())) { throw error }
      val streaming =
        streamToLlmResponses(flow { throw error }, Conversions(RecordingLogger())).single()

      assertThat(nonStreaming.finishReason).isEqualTo(FinishReason.STOP)
      assertThat(nonStreaming.errorCode).isNull()
      assertThat(nonStreaming.content).isEqualTo(AdkContent(role = "model", parts = emptyList()))
      assertThat(streaming).isEqualTo(nonStreaming.copy(content = null))
    }

  /** Prompt blocks do not convert candidate content, so unsupported parts cannot throw. */
  @Test
  fun promptBlocked_doesNotConvertCandidateContent(): Unit = runBlocking {
    val unsupportedPart = mock<FirebasePart>()
    val error =
      blockedException(
        response(
          candidates =
            listOf(
              candidate(
                content = Content("model", listOf(unsupportedPart)),
                finishReason = FirebaseFinishReason.SAFETY,
              )
            ),
          promptFeedback = feedback(blockReason = BlockReason.SAFETY, blockReasonMessage = "nope"),
        )
      )

    val nonStreaming = generateToLlmResponse { throw error }
    val streaming = streamToLlmResponses(flow { throw error }).single()

    assertThat(nonStreaming.content).isNull()
    assertThat(nonStreaming.finishReason).isEqualTo(FinishReason.SAFETY)
    assertThat(streaming).isEqualTo(nonStreaming)
  }

  @Test
  fun generateToLlmResponse_success_returnsConvertedResponse(): Unit = runBlocking {
    val ok =
      response(
        candidates =
          listOf(
            candidate(content = textContent("hello"), finishReason = FirebaseFinishReason.STOP)
          )
      )

    val result = generateToLlmResponse { ok }

    assertThat(result.partial).isFalse()
    assertThat(result.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(result.errorCode).isNull()
    assertThat(result.content)
      .isEqualTo(AdkContent(role = "model", parts = listOf(Part(text = "hello"))))
  }

  @Test
  fun streamToLlmResponses_responseStoppedAfterPartial_mergesTextAndMetadata(): Unit = runBlocking {
    val firstChunk =
      response(
        candidates =
          listOf(
            candidate(
              content = textContent("Hello "),
              citationMetadata = citationMetadata(title = "C1", uri = "https://example.com/1"),
              groundingMetadata = groundingMetadata("q1"),
            )
          ),
        usageMetadata = usageMetadata(prompt = 1, candidates = 2, total = 3),
      )
    val error =
      stoppedException(
        response(
          candidates =
            listOf(
              candidate(
                content = textContent("world"),
                finishReason = FirebaseFinishReason.MAX_TOKENS,
              )
            ),
          usageMetadata = usageMetadata(prompt = 1, candidates = 5, total = 6),
        )
      )

    val responses =
      streamToLlmResponses(
          flow {
            emit(firstChunk)
            throw error
          }
        )
        .toList()

    assertThat(responses).hasSize(2)
    assertThat(responses[0].partial).isTrue()
    assertThat(responses[0].content?.parts?.single()?.text).isEqualTo("Hello ")

    val terminal = responses[1]
    assertThat(terminal.partial).isFalse()
    assertThat(terminal.content)
      .isEqualTo(AdkContent(role = "model", parts = listOf(Part(text = "Hello world"))))
    assertThat(terminal.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(terminal.errorCode).isEqualTo("MAX_TOKENS")
    assertThat(terminal.usageMetadata)
      .isEqualTo(expectedUsageMetadata(prompt = 1, candidates = 5, total = 6))
    assertThat(terminal.citationMetadata)
      .isEqualTo(
        CitationMetadata(
          citationSources =
            listOf(
              Citation(title = "C1", uri = "https://example.com/1", startIndex = 0, endIndex = 0)
            )
        )
      )
    assertThat(terminal.groundingMetadata)
      .isEqualTo(GroundingMetadata(webSearchQueries = listOf("q1")))
  }

  @Test
  fun streamToLlmResponses_responseStoppedWithEmptyPartsAfterPartial_keepsPriorText(): Unit =
    runBlocking {
      val firstChunk = response(candidates = listOf(candidate(content = textContent("Hello"))))
      val error =
        stoppedException(
          response(
            candidates =
              listOf(
                candidate(
                  content = Content("model", emptyList()),
                  finishReason = FirebaseFinishReason.SAFETY,
                )
              )
          )
        )

      val responses =
        streamToLlmResponses(
            flow {
              emit(firstChunk)
              throw error
            }
          )
          .toList()

      assertThat(responses).hasSize(2)
      assertThat(responses[0].partial).isTrue()
      assertThat(responses[1].partial).isFalse()
      assertThat(responses[1].content)
        .isEqualTo(AdkContent(role = "model", parts = listOf(Part(text = "Hello"))))
      assertThat(responses[1].finishReason).isEqualTo(FinishReason.SAFETY)
    }

  @Test
  fun streamToLlmResponses_promptBlockedAfterPriorCall_clearsContentAndKeepsMetadata(): Unit =
    runBlocking {
      val firstChunk =
        response(
          candidates =
            listOf(
              candidate(
                content =
                  Content("model", listOf(FunctionCallPart("get_weather", emptyMap(), "call-1")))
              )
            ),
          usageMetadata = usageMetadata(prompt = 4, candidates = 2, total = 6),
        )
      val error = blockedException(response = null, message = "blocked")

      val responses =
        streamToLlmResponses(
            flow {
              emit(firstChunk)
              throw error
            }
          )
          .toList()

      assertThat(responses).hasSize(2)
      assertThat(responses[0].partial).isTrue()
      val terminal = responses[1]
      assertThat(terminal.partial).isFalse()
      assertThat(terminal.content).isNull()
      assertThat(terminal.usageMetadata)
        .isEqualTo(expectedUsageMetadata(prompt = 4, candidates = 2, total = 6))
      assertThat(terminal.finishReason).isEqualTo(FinishReason.OTHER)
      assertThat(terminal.errorCode).isEqualTo("OTHER")
      assertThat(terminal.errorMessage).isEqualTo("blocked")
    }

  @Test
  fun exceptionPropagation_cancellationAndOtherExceptions_areRethrown(): Unit = runBlocking {
    val cancellation = CancellationException("cancelled")
    val illegalState = IllegalStateException("boom")
    val serverError = mock<ServerException> { on { message } doReturn "server down" }

    for (error in listOf(cancellation, illegalState, serverError)) {
      val unaryCaught = assertFailsWith<Throwable> { generateToLlmResponse { throw error } }
      assertThat(unaryCaught).isSameInstanceAs(error)

      val streamCaught =
        assertFailsWith<Throwable> { streamToLlmResponses(flow { throw error }).toList() }
      assertThat(streamCaught).isSameInstanceAs(error)
    }
  }

  @Test
  fun streamToLlmResponses_downstreamCollectorThrowsFirebaseException_propagatesIdenticalInstance():
    Unit = runBlocking {
    val chunk = response(candidates = listOf(candidate(content = textContent("hi"))))
    val errors =
      listOf(
        stoppedException(emptyResponse()),
        blockedException(response = null, message = "blocked"),
      )

    for (error in errors) {
      val seen = mutableListOf<Any>()
      val caught =
        assertFailsWith<Throwable> {
          streamToLlmResponses(flowOf(chunk)).collect { item ->
            seen += item
            throw error
          }
        }
      assertThat(caught).isSameInstanceAs(error)
      assertThat(seen).hasSize(1)
    }
  }

  @Test
  fun generateToLlmResponse_conversionThrows_isNotCaught(): Unit = runBlocking {
    val error = stoppedException(emptyResponse())
    val poisoned = mock<GenerateContentResponse> { on { candidates } doThrow error }

    val caught = assertFailsWith<ResponseStoppedException> { generateToLlmResponse { poisoned } }

    assertThat(caught).isSameInstanceAs(error)
  }

  @Test
  fun convertResponse_multipleCandidates_usesFirstAndWarnsOnce() {
    val logger = RecordingLogger()
    val resp =
      response(
        candidates =
          listOf(candidate(content = textContent("first")), candidate(content = textContent("two")))
      )

    val result = Conversions(logger).convertResponse(resp)

    assertThat(result.content?.parts?.single()?.text).isEqualTo("first")
    assertThat(logger.warnings).hasSize(1)
    assertThat(logger.warnings.single()).contains("2")
  }

  @Test
  fun generateToLlmResponse_multipleCandidatesAcrossCalls_warnsOncePerCall(): Unit = runBlocking {
    val logger = RecordingLogger()
    val conversions = Conversions(logger)
    val resp =
      response(
        candidates =
          listOf(candidate(content = textContent("a")), candidate(content = textContent("b")))
      )

    generateToLlmResponse(conversions) { resp }
    generateToLlmResponse(conversions) { resp }

    assertThat(logger.warnings).hasSize(2)
  }

  @Test
  fun streamToLlmResponses_multipleCandidatesAcrossChunks_warnsOncePerStream(): Unit = runBlocking {
    val logger = RecordingLogger()
    val one = response(candidates = listOf(candidate(content = textContent("a"))))
    val two =
      response(
        candidates =
          listOf(candidate(content = textContent("b")), candidate(content = textContent("x")))
      )
    val three =
      response(
        candidates =
          listOf(
            candidate(content = textContent("c")),
            candidate(content = textContent("y")),
            candidate(content = textContent("z")),
          )
      )

    val responses = streamToLlmResponses(flowOf(one, two, three), Conversions(logger)).toList()

    assertThat(responses.last().content?.parts?.single()?.text).isEqualTo("abc")
    assertThat(logger.warnings).hasSize(1)
    assertThat(logger.warnings.single()).contains("2")

    // Multi-candidate chunk followed by multi-candidate terminating exception still warns once.
    val loggerWithError = RecordingLogger()
    val error =
      stoppedException(
        response(
          candidates =
            listOf(
              candidate(finishReason = FirebaseFinishReason.MAX_TOKENS),
              candidate(finishReason = FirebaseFinishReason.SAFETY),
            )
        )
      )
    streamToLlmResponses(
        flow {
          emit(two)
          throw error
        },
        Conversions(loggerWithError),
      )
      .toList()

    assertThat(loggerWithError.warnings).hasSize(1)
  }

  @Test
  fun streamToLlmResponses_multipleCandidatesFirstOnTerminatingException_warnsOnce(): Unit =
    runBlocking {
      val logger = RecordingLogger()
      val one = response(candidates = listOf(candidate(content = textContent("a"))))
      val error =
        stoppedException(
          response(
            candidates =
              listOf(
                candidate(finishReason = FirebaseFinishReason.MAX_TOKENS),
                candidate(finishReason = FirebaseFinishReason.SAFETY),
              )
          )
        )

      streamToLlmResponses(
          flow {
            emit(one)
            throw error
          },
          Conversions(logger),
        )
        .toList()

      assertThat(logger.warnings).hasSize(1)
    }

  @Test
  fun streamToLlmResponses_recollectedFlow_warnsOncePerCollection(): Unit = runBlocking {
    val logger = RecordingLogger()
    val two =
      response(
        candidates =
          listOf(candidate(content = textContent("a")), candidate(content = textContent("b")))
      )
    val stream = streamToLlmResponses(flowOf(two), Conversions(logger))

    stream.toList()
    stream.toList()

    assertThat(logger.warnings).hasSize(2)
  }

  private data class ParityCase(
    val name: String,
    val error: Throwable,
    val expectedFinishReason: FinishReason,
    val expectedErrorCode: String?,
    val expectedErrorMessage: String?,
    val expectedContent: AdkContent?,
    val expectedUsage: UsageMetadata? = null,
    val expectedCitation: CitationMetadata? = null,
    val expectedGrounding: GroundingMetadata? = null,
  )

  private fun textContent(text: String): Content = Content("model", listOf(TextPart(text)))

  private fun candidate(
    content: Content = Content("model", emptyList()),
    finishReason: FirebaseFinishReason? = null,
    finishMessage: String? = null,
    citationMetadata: FirebaseCitationMetadata? = null,
    groundingMetadata: FirebaseGroundingMetadata? = null,
  ): Candidate = mock {
    on { this.content } doReturn content
    on { this.finishReason } doReturn finishReason
    on { this.finishMessage } doReturn finishMessage
    on { this.citationMetadata } doReturn citationMetadata
    on { this.groundingMetadata } doReturn groundingMetadata
  }

  private fun response(
    candidates: List<Candidate>,
    promptFeedback: PromptFeedback? = null,
    usageMetadata: FirebaseUsageMetadata? = null,
  ): GenerateContentResponse = mock {
    on { this.candidates } doReturn candidates
    on { this.promptFeedback } doReturn promptFeedback
    on { this.usageMetadata } doReturn usageMetadata
  }

  private fun feedback(blockReason: BlockReason?, blockReasonMessage: String?): PromptFeedback =
    mock {
      on { this.blockReason } doReturn blockReason
      on { this.blockReasonMessage } doReturn blockReasonMessage
    }

  private fun stoppedException(
    response: GenerateContentResponse,
    message: String? = "Content generation stopped.",
  ): ResponseStoppedException = mock {
    on { this.response } doReturn response
    on { this.message } doReturn message
  }

  private fun blockedException(
    response: GenerateContentResponse?,
    message: String? = "Prompt was blocked.",
  ): PromptBlockedException = mock {
    on { this.response } doReturn response
    on { this.message } doReturn message
  }

  private fun usageMetadata(prompt: Int, candidates: Int, total: Int): FirebaseUsageMetadata =
    mock {
      on { promptTokenCount } doReturn prompt
      on { candidatesTokenCount } doReturn candidates
      on { totalTokenCount } doReturn total
      on { thoughtsTokenCount } doReturn 0
      on { toolUsePromptTokenCount } doReturn 0
    }

  private fun expectedUsageMetadata(prompt: Int, candidates: Int, total: Int): UsageMetadata =
    UsageMetadata(
      promptTokenCount = prompt,
      candidatesTokenCount = candidates,
      totalTokenCount = total,
      thoughtsTokenCount = 0,
      toolUsePromptTokenCount = 0,
    )

  private fun citationMetadata(title: String, uri: String): FirebaseCitationMetadata {
    val citation =
      mock<FirebaseCitation> {
        on { this.title } doReturn title
        on { this.uri } doReturn uri
        on { startIndex } doReturn 0
        on { endIndex } doReturn 0
      }
    return mock { on { citations } doReturn listOf(citation) }
  }

  private fun groundingMetadata(vararg queries: String): FirebaseGroundingMetadata = mock {
    on { webSearchQueries } doReturn queries.toList()
  }

  /** Records logged warnings so tests avoid Android Log stubs and verify warning counts. */
  private class RecordingLogger : SafeLogger() {
    override val name = "RecordingLogger"
    val warnings = mutableListOf<String>()

    override fun doLog(level: Level, cause: Throwable?, msg: () -> String) {
      if (level == Level.WARN) warnings += msg()
    }
  }

  /** A response with no candidate and no prompt feedback. */
  private fun emptyResponse(): GenerateContentResponse = mock {
    on { candidates } doReturn emptyList()
  }

  /** A response whose only candidate holds one function call. */
  private fun callResponse(name: String, id: String): GenerateContentResponse {
    val candidate =
      mock<Candidate> {
        on { content } doReturn Content("model", listOf(FunctionCallPart(name, emptyMap(), id)))
      }
    return mock { on { candidates } doReturn listOf(candidate) }
  }

  /**
   * A response with no candidate whose prompt was blocked for safety with the message "blocked".
   */
  private fun blockedResponse(): GenerateContentResponse {
    val feedback =
      mock<PromptFeedback> {
        on { blockReason } doReturn BlockReason.SAFETY
        on { blockReasonMessage } doReturn "blocked"
      }
    return mock {
      on { candidates } doReturn emptyList()
      on { promptFeedback } doReturn feedback
    }
  }
}
