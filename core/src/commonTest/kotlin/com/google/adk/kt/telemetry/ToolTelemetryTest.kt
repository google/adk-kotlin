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

package com.google.adk.kt.telemetry

import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummySpan
import com.google.adk.kt.testing.DummyTracer
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.genai.kotlin.ClientException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

class ToolTelemetryTest {

  private val fakeTracer = DummyTracer()

  @BeforeTest
  fun setUp() {
    Telemetry.setTracerForTest(fakeTracer)
    TelemetryConfig.captureMessageContent = false
  }

  @AfterTest
  fun tearDown() {
    Telemetry.resetTracer()
    TelemetryConfig.captureMessageContent = false
  }

  @Test
  fun executeSingleFunctionCall_recordsSpanWithAttributes() = runTest {
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "value"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )

    assertEquals(1, fakeTracer.recordedSpans.size)
    val span = fakeTracer.recordedSpans[0]
    assertEquals("execute_tool test_tool", span.name)
    assertEquals("test_tool", span.attributes[TelemetryAttributes.GEN_AI_TOOL_NAME])
    assertEquals("TestFunctionTool", span.attributes[TelemetryAttributes.GEN_AI_TOOL_TYPE])
    // Empty placeholders are emitted on tool spans for ADK Dev UI trace-view compatibility.
    assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST])
    assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE])
  }

  @Test
  fun executeSingleFunctionCall_capturesArgsWhenConfigured() = runTest {
    TelemetryConfig.captureMessageContent = true
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "value"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )

    assertEquals(1, fakeTracer.recordedSpans.size)
    val span = fakeTracer.recordedSpans[0]
    assertEquals(
      "{\"param\":\"value\"}",
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS],
    )
  }

  @Test
  fun executeSingleFunctionCall_usesEmptyPlaceholdersWhenCaptureDisabled() = runTest {
    TelemetryConfig.captureMessageContent = false
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "value"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )

    assertEquals(1, fakeTracer.recordedSpans.size)
    val span = fakeTracer.recordedSpans[0]
    // Payloads are emitted as "{}" (not omitted) so the ADK Dev UI can JSON.parse them.
    assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS])
    assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE])
  }

  // ---------------------------------------------------------------------------
  // Python parity: these mirror the Python suite
  // tests/unittests/telemetry/test_spans.py::test_trace_tool_call* and
  // ::test_trace_merged_tool_calls.
  // ---------------------------------------------------------------------------

  @Test
  fun executeSingleFunctionCall_setsExecuteToolOperation() = runTest {
    val span = recordSingleToolSpan()

    assertEquals("execute_tool", span.attributes[TelemetryAttributes.GEN_AI_OPERATION_NAME])
  }

  @Test
  fun executeSingleFunctionCall_setsToolDescription() = runTest {
    val span = recordSingleToolSpan()

    assertEquals("A test tool", span.attributes[TelemetryAttributes.GEN_AI_TOOL_DESCRIPTION])
  }

  @Test
  fun executeSingleFunctionCall_setsTheCallingAgentsName() = runBlocking {
    val span = recordSingleToolSpan()

    assertEquals("test_agent", span.attributes[TelemetryAttributes.GEN_AI_AGENT_NAME])
  }

  @Test
  fun executeSingleFunctionCall_setsToolCallId() = runTest {
    val span = recordSingleToolSpan()

    assertEquals("call_1", span.attributes[TelemetryAttributes.GEN_AI_TOOL_CALL_ID])
  }

  @Test
  fun executeSingleFunctionCall_emittedEventIdMatchesSpanEventId() = runBlocking {
    val event =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "value"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )

    assertNotNull(event)
    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool test_tool" }
    assertEquals(event.id, span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID])
  }

  @Test
  fun handleFunctionCalls_parallelCalls_mergedEventIdDiffersFromToolSpanEventIds() = runBlocking {
    val merged =
      createInvocationContext()
        .handleFunctionCalls(
          listOf(
            FunctionCall(name = "tool_a", args = emptyMap(), id = "call_a"),
            FunctionCall(name = "tool_b", args = emptyMap(), id = "call_b"),
          ),
          mapOf("tool_a" to NamedFunctionTool("tool_a"), "tool_b" to NamedFunctionTool("tool_b")),
        )

    assertNotNull(merged)
    val toolSpanEventIds =
      fakeTracer.recordedSpans
        .filter { it.name == "execute_tool tool_a" || it.name == "execute_tool tool_b" }
        .map { it.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID] }
    assertEquals(2, toolSpanEventIds.toSet().size)
    assertFalse(merged.id in toolSpanEventIds)
  }

  @Test
  fun executeSingleFunctionCall_beforeToolCallbackBreaks_stillRecordsToolSpan() = runBlocking {
    TelemetryConfig.captureMessageContent = true
    val agent =
      LlmAgent(
        name = "test_agent",
        model = DummyModel("mock_model"),
        beforeToolCallbacks =
          listOf(
            BeforeToolCallback { _, _, args ->
              CallbackChoice.Continue(args + ("param" to "edited"))
            },
            BeforeToolCallback { _, _, _ -> CallbackChoice.Break(mapOf("output" to "cached")) },
          ),
        afterToolCallbacks =
          listOf(AfterToolCallback { _, _, _, result -> result + ("after" to "yes") }),
      )

    val event =
      testInvocationContext(agent = agent)
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "orig"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )

    assertNotNull(event)
    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool test_tool" }
    assertEquals(event.id, span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID])
    assertEquals(
      "{\"param\":\"edited\"}",
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS],
    )
    assertEquals(
      "{\"output\":\"cached\",\"after\":\"yes\"}",
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE],
    )
  }

  @Test
  fun executeSingleFunctionCall_beforeToolCallbackBreaksForUnregisteredTool_recordsToolSpan() =
    runBlocking {
      TelemetryConfig.captureMessageContent = true
      val agent =
        LlmAgent(
          name = "test_agent",
          model = DummyModel("mock_model"),
          beforeToolCallbacks =
            listOf(
              BeforeToolCallback { _, _, _ -> CallbackChoice.Break(mapOf("output" to "cached")) }
            ),
        )

      val event =
        testInvocationContext(agent = agent)
          .executeSingleFunctionCall(
            FunctionCall(name = "missing_tool", args = emptyMap(), id = "call_1"),
            emptyMap(),
          )

      assertNotNull(event)
      val span = fakeTracer.recordedSpans.single { it.name == "execute_tool missing_tool" }
      assertEquals(event.id, span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID])
      assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
      assertEquals(
        "{\"output\":\"cached\"}",
        span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE],
      )
    }

  @Test
  fun executeSingleFunctionCall_capturesToolResponseWhenEnabled() = runTest {
    TelemetryConfig.captureMessageContent = true

    val span = recordSingleToolSpan()

    val toolResponse =
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE] as? String
    assertNotNull(toolResponse)
    assertNotEquals("{}", toolResponse)
    assertContains(toolResponse, "success")
  }

  @Test
  fun executeSingleFunctionCall_toolReturnsMedia_capturesTheResponseWithoutIt() = runBlocking {
    TelemetryConfig.captureMessageContent = true

    val span = recordToolSpan(ResponseBaseTool(chartAndSummary))

    assertEquals(
      """{"summary":"up"}""",
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE],
    )
  }

  @Test
  fun executeSingleFunctionCall_mediaLeftInTheResponse_capturesItWithoutBytes() = runBlocking {
    TelemetryConfig.captureMessageContent = true

    val span = recordToolSpan(ResponseBaseTool(leftoverMedia))

    assertEquals(
      """{"untyped":{"inlineData":{}},"reply":{"parts":[{"inlineData":{}}]},"nested":""" +
        """[[{"inlineData":{"mimeType":"image/png"}}]]}""",
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE],
    )
  }

  @Test
  fun executeSingleFunctionCall_toolThrows_marksTheSpanFailed() = runTest {
    TelemetryConfig.captureMessageContent = true
    assertFailsWith<IllegalStateException> {
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "throwing_tool", args = emptyMap(), id = "call_err"),
          mapOf("throwing_tool" to ThrowingFunctionTool()),
        )
    }

    assertEquals(1, fakeTracer.recordedSpans.size)
    val span = fakeTracer.recordedSpans[0]
    assertEquals("IllegalStateException", span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertEquals(listOf("boom"), span.recordedExceptions.map { it.message })
    assertEquals("IllegalStateException: boom", span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_toolThrowsWithCaptureOff_omitsExceptionAndMessage() = runBlocking {
    val canary = "secret-canary-tool-exec"
    val tool = ResponseBaseTool(Unit, detect = { null }, failure = IllegalStateException(canary))

    assertFailsWith<IllegalStateException> { recordToolSpan(tool) }

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool ${tool.name}" }
    assertTrue(span.recordedExceptions.isEmpty())
    assertEquals("IllegalStateException", span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertEquals("IllegalStateException", span.errorStatus)
    assertTrue(canary !in span.errorStatus.orEmpty())
  }

  /**
   * The static attributes match Python's. Python records no event id and placeholders for the call
   * id and response; Kotlin records the call id, an event id it never emits, and no response.
   */
  @Test
  fun executeSingleFunctionCall_beforeToolCallbackThrows_recordsAFailedToolSpan() = runBlocking {
    TelemetryConfig.captureMessageContent = true
    val agent =
      LlmAgent(
        name = "test_agent",
        model = DummyModel("mock_model"),
        beforeToolCallbacks =
          listOf(BeforeToolCallback { _, _, _ -> throw IllegalStateException("boom") }),
      )

    assertFailsWith<IllegalStateException> {
      testInvocationContext(agent = agent)
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "value"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )
    }

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool test_tool" }
    assertEquals("execute_tool", span.attributes[TelemetryAttributes.GEN_AI_OPERATION_NAME])
    assertEquals("test_tool", span.attributes[TelemetryAttributes.GEN_AI_TOOL_NAME])
    assertEquals("A test tool", span.attributes[TelemetryAttributes.GEN_AI_TOOL_DESCRIPTION])
    assertEquals("TestFunctionTool", span.attributes[TelemetryAttributes.GEN_AI_TOOL_TYPE])
    assertEquals("test_agent", span.attributes[TelemetryAttributes.GEN_AI_AGENT_NAME])
    assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST])
    assertEquals("{}", span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE])
    assertEquals(
      "{\"param\":\"value\"}",
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS],
    )
    assertEquals("IllegalStateException", span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertEquals("IllegalStateException: boom", span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_toolSucceeds_recordsNoFailure() = runBlocking {
    val span = recordSingleToolSpan()

    assertTrue(span.recordedExceptions.isEmpty())
    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_toolThrowsGenAiApiError_setsItsHttpStatusAsErrorType() =
    runBlocking {
      val tool =
        object : FunctionTool("genai_tool", "A tool calling the GenAI API") {
          override fun declaration() = null

          override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
            throw ClientException(code = 429, status = "RESOURCE_EXHAUSTED", message = "Slow down.")
        }

      assertFailsWith<ClientException> {
        createInvocationContext()
          .executeSingleFunctionCall(
            FunctionCall(name = "genai_tool", args = emptyMap(), id = "call_1"),
            mapOf("genai_tool" to tool),
          )
      }

      val span = fakeTracer.recordedSpans.single { it.name == "execute_tool genai_tool" }
      assertEquals("429", span.attributes[TelemetryAttributes.ERROR_TYPE])
    }

  @Test
  fun executeSingleFunctionCall_unregisteredToolUnanswered_marksTheSpanFailedAndAnswersTheModel() =
    runBlocking {
      val event =
        createInvocationContext()
          .executeSingleFunctionCall(
            FunctionCall(name = "missing_tool", args = emptyMap(), id = "call_1"),
            emptyMap(),
          )

      assertNotNull(event)
      val span = fakeTracer.recordedSpans.single { it.name == "execute_tool missing_tool" }
      assertEquals("IllegalArgumentException", span.attributes[TelemetryAttributes.ERROR_TYPE])
      assertEquals("IllegalArgumentException", span.errorStatus)
      assertEquals("Tool not found", span.attributes[TelemetryAttributes.GEN_AI_TOOL_DESCRIPTION])
      assertEquals(event.id, span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID])
    }

  @Test
  fun executeSingleFunctionCall_unregisteredToolAnsweredByErrorCallback_stillMarksTheSpanFailed() =
    runBlocking {
      val agent =
        LlmAgent(
          name = "test_agent",
          model = DummyModel("mock_model"),
          onToolErrorCallbacks =
            listOf(
              OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Break(mapOf("fallback" to "ok")) }
            ),
        )

      val event =
        testInvocationContext(agent = agent)
          .executeSingleFunctionCall(
            FunctionCall(name = "missing_tool", args = emptyMap(), id = "call_1"),
            emptyMap(),
          )

      assertEquals(
        mapOf("fallback" to "ok"),
        event?.content?.parts?.single()?.functionResponse?.response,
      )
      val span = fakeTracer.recordedSpans.single { it.name == "execute_tool missing_tool" }
      assertEquals("IllegalArgumentException", span.attributes[TelemetryAttributes.ERROR_TYPE])
      assertEquals("IllegalArgumentException", span.errorStatus)
    }

  @Test
  fun executeSingleFunctionCall_unregisteredToolErrorCallbackCancelled_leavesTheSpanUnset() =
    runBlocking {
      val agent =
        LlmAgent(
          name = "test_agent",
          model = DummyModel("mock_model"),
          onToolErrorCallbacks =
            listOf(OnToolErrorCallback { _, _, _, _ -> throw CancellationException("stop") }),
        )

      assertFailsWith<CancellationException> {
        testInvocationContext(agent = agent)
          .executeSingleFunctionCall(
            FunctionCall(name = "missing_tool", args = emptyMap(), id = "call_1"),
            emptyMap(),
          )
      }

      val span = fakeTracer.recordedSpans.single { it.name == "execute_tool missing_tool" }
      assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
      assertNull(span.errorStatus)
    }

  @Test
  fun handleFunctionCalls_parallelCalls_recordsMergedToolSpan() = runTest {
    TelemetryConfig.captureMessageContent = true

    val merged =
      createInvocationContext()
        .handleFunctionCalls(
          listOf(
            FunctionCall(name = "tool_a", args = emptyMap(), id = "call_a"),
            FunctionCall(name = "tool_b", args = emptyMap(), id = "call_b"),
          ),
          mapOf("tool_a" to NamedFunctionTool("tool_a"), "tool_b" to NamedFunctionTool("tool_b")),
        )
    assertNotNull(merged)

    val mergedSpan = fakeTracer.recordedSpans.find { it.name == "execute_tool (merged)" }
    assertNotNull(mergedSpan)
    assertEquals("execute_tool", mergedSpan.attributes[TelemetryAttributes.GEN_AI_OPERATION_NAME])
    assertEquals("(merged tools)", mergedSpan.attributes[TelemetryAttributes.GEN_AI_TOOL_NAME])
    assertEquals(
      "(merged tools)",
      mergedSpan.attributes[TelemetryAttributes.GEN_AI_TOOL_DESCRIPTION],
    )
    assertEquals("N/A", mergedSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_CALL_ARGS])
    assertEquals("{}", mergedSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_REQUEST])
    assertEquals("{}", mergedSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_LLM_RESPONSE])
    assertEquals(merged.id, mergedSpan.attributes[TelemetryAttributes.GEN_AI_TOOL_CALL_ID])
    assertEquals(merged.id, mergedSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_EVENT_ID])
    assertNotNull(mergedSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE])
  }

  @Test
  fun executeSingleFunctionCall_scalarResult_capturesScalarToolResponse() = runTest {
    TelemetryConfig.captureMessageContent = true

    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "scalar_tool", args = emptyMap(), id = "call_scalar"),
          mapOf("scalar_tool" to ScalarFunctionTool()),
        )

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool scalar_tool" }
    val toolResponse =
      span.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE] as? String
    assertNotNull(toolResponse)
    assertNotEquals("{}", toolResponse)
    assertContains(toolResponse, "scalar-result-value")
  }

  @Test
  fun handleFunctionCalls_parallelCallsCaptureDisabled_mergedSpanHasEmptyToolResponse() = runTest {
    TelemetryConfig.captureMessageContent = false

    val merged =
      createInvocationContext()
        .handleFunctionCalls(
          listOf(
            FunctionCall(name = "tool_a", args = emptyMap(), id = "call_a"),
            FunctionCall(name = "tool_b", args = emptyMap(), id = "call_b"),
          ),
          mapOf("tool_a" to NamedFunctionTool("tool_a"), "tool_b" to NamedFunctionTool("tool_b")),
        )
    assertNotNull(merged)

    val mergedSpan = fakeTracer.recordedSpans.single { it.name == "execute_tool (merged)" }
    assertEquals("{}", mergedSpan.attributes[TelemetryAttributes.GCP_VERTEX_AGENT_TOOL_RESPONSE])
  }

  @Test
  fun executeSingleFunctionCall_toolThrowsIllegalArgument_setsErrorType() = runTest {
    assertFailsWith<IllegalArgumentException> {
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "arg_throwing_tool", args = emptyMap(), id = "call_arg_err"),
          mapOf("arg_throwing_tool" to ArgThrowingFunctionTool()),
        )
    }

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool arg_throwing_tool" }
    assertEquals("IllegalArgumentException", span.attributes[TelemetryAttributes.ERROR_TYPE])
  }

  @Test
  fun executeSingleFunctionCall_withDestinationId_setsMcpDestinationAttribute() = runTest {
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "mcp_tool", args = emptyMap(), id = "call_1"),
          mapOf("mcp_tool" to DestinationIdFunctionTool("my-destination")),
        )

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool mcp_tool" }
    assertEquals(
      "my-destination",
      span.attributes[TelemetryAttributes.GCP_MCP_SERVER_DESTINATION_ID],
    )
  }

  @Test
  fun executeSingleFunctionCall_withoutDestinationId_omitsMcpDestinationAttribute() = runTest {
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "other_meta_tool", args = emptyMap(), id = "call_1"),
          mapOf("other_meta_tool" to OtherMetadataFunctionTool()),
        )

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool other_meta_tool" }
    assertNull(span.attributes[TelemetryAttributes.GCP_MCP_SERVER_DESTINATION_ID])
  }

  @Test
  fun executeSingleFunctionCall_emptyCustomMetadata_omitsMcpDestinationAttribute() = runTest {
    val span = recordSingleToolSpan()

    assertNull(span.attributes[TelemetryAttributes.GCP_MCP_SERVER_DESTINATION_ID])
  }

  // ---------------------------------------------------------------------------
  // A failure the tool reports in its response:
  // test_error_handler.py::test_detect_error_type_for_telemetry_*,
  // test_spans.py::test_trace_tool_call_with_dict_error_marks_span_as_failed and
  // test_functions_simple.py's telemetry error-classification tests.
  // ---------------------------------------------------------------------------

  @Test
  fun executeSingleFunctionCall_toolReportsErrorInResponse_marksTheSpanFailedWithoutAnException() =
    runBlocking {
      val span =
        recordToolSpan(ResponseFunctionTool(mapOf("error" to "Internal component timeout")))

      assertEquals("TOOL_ERROR", span.attributes[TelemetryAttributes.ERROR_TYPE])
      assertEquals("TOOL_ERROR", span.errorStatus)
      assertTrue(span.recordedExceptions.isEmpty())
    }

  @Test
  fun executeSingleFunctionCall_toolReportsSuccessInResponse_recordsNoFailure() = runBlocking {
    val span = recordToolSpan(ResponseFunctionTool(mapOf("result" to "Execution succeeded")))

    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_toolWithoutFailureCheck_recordsNoFailure() = runBlocking {
    val span = recordToolSpan(ResponseBaseTool(mapOf("error" to "failed")))

    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_toolWithFailureCheck_recordsTheTypeItReports() = runBlocking {
    val failing = ResponseBaseTool(mapOf("error" to "failed"), detect = { "CustomError" })
    val span = recordToolSpan(failing)

    assertEquals("CustomError", span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertEquals("CustomError", span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_failureCheckCancelled_staysCancelled() =
    runBlocking<Unit> {
      val tool =
        ResponseBaseTool(mapOf("result" to "ok"), detect = { throw CancellationException("stop") })

      assertFailsWith<CancellationException> {
        createInvocationContext()
          .executeSingleFunctionCall(
            FunctionCall(name = tool.name, args = emptyMap(), id = "call_1"),
            mapOf(tool.name to tool),
          )
      }
    }

  @Test
  fun executeSingleFunctionCall_failureCheckThrows_recordsNoFailureAndAnswersTheModel() =
    runBlocking {
      val tool = ResponseBaseTool(mapOf("result" to "ok"), detect = { error("detection exploded") })

      val event =
        createInvocationContext()
          .executeSingleFunctionCall(
            FunctionCall(name = tool.name, args = emptyMap(), id = "call_1"),
            mapOf(tool.name to tool),
          )

      assertEquals(
        mapOf("result" to "ok"),
        event?.content?.parts?.single()?.functionResponse?.response,
      )
      val span = fakeTracer.recordedSpans.single { it.name == "execute_tool ${tool.name}" }
      assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
      assertNull(span.errorStatus)
    }

  @Test
  fun executeSingleFunctionCall_toolRequestsConfirmation_recordsNoFailure() = runBlocking {
    val gated =
      object : FunctionTool("gated_tool", "A gated tool", requiresConfirmation = true) {
        override fun declaration() = null

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
          mapOf("output" to "success")
      }

    val span = recordToolSpan(gated)

    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @OptIn(ExperimentalAuthApi::class)
  @Test
  fun executeSingleFunctionCall_toolRequestsCredential_recordsNoFailure() = runBlocking {
    val signIn =
      ResponseFunctionTool(mapOf("error" to "Please complete OAuth setup.")) { context ->
        context.actions.requestedAuthConfigs["call_1"] = AuthConfig(AuthScheme.Http.bearer())
      }

    val span = recordToolSpan(signIn)

    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_afterToolCallbackClearsTheError_recordsNoFailure() = runBlocking {
    val agent =
      LlmAgent(
        name = "test_agent",
        model = DummyModel("mock_model"),
        afterToolCallbacks = listOf(AfterToolCallback { _, _, _, _ -> mapOf("output" to "fixed") }),
      )
    val tool = ResponseFunctionTool(mapOf("error" to "failed"))

    val unused =
      testInvocationContext(agent = agent)
        .executeSingleFunctionCall(
          FunctionCall(name = tool.name, args = emptyMap(), id = "call_1"),
          mapOf(tool.name to tool),
        )

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool ${tool.name}" }
    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_longRunningToolDefers_recordsNoFailure() = runBlocking {
    val deferring = ResponseBaseTool(Unit, isLongRunning = true, detect = { "CustomError" })

    val span = recordToolSpan(deferring)

    assertNull(span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertNull(span.errorStatus)
  }

  @Test
  fun executeSingleFunctionCall_toolThrows_recordsTheExceptionNotAReportedFailure() = runBlocking {
    TelemetryConfig.captureMessageContent = true
    val tool = ResponseBaseTool(Unit, detect = { "CustomError" }, failure = IllegalStateException())

    assertFailsWith<IllegalStateException> { recordToolSpan(tool) }

    val span = fakeTracer.recordedSpans.single { it.name == "execute_tool ${tool.name}" }
    assertEquals("IllegalStateException", span.attributes[TelemetryAttributes.ERROR_TYPE])
    assertEquals(1, span.recordedExceptions.size)
  }

  private suspend fun recordToolSpan(tool: BaseTool): DummySpan {
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = tool.name, args = emptyMap(), id = "call_1"),
          mapOf(tool.name to tool),
        )
    return fakeTracer.recordedSpans.single { it.name == "execute_tool ${tool.name}" }
  }

  private suspend fun recordSingleToolSpan(): DummySpan {
    val unused =
      createInvocationContext()
        .executeSingleFunctionCall(
          FunctionCall(name = "test_tool", args = mapOf("param" to "value"), id = "call_1"),
          mapOf("test_tool" to TestFunctionTool()),
        )
    return fakeTracer.recordedSpans.single { it.name == "execute_tool test_tool" }
  }

  private fun createInvocationContext(): InvocationContext =
    testInvocationContext(agent = LlmAgent(name = "test_agent", model = DummyModel("mock_model")))

  private class TestFunctionTool : FunctionTool("test_tool", "A test tool") {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      mapOf("output" to "success")
  }

  /** A function tool that answers with [response], after running [onRun]. */
  private class ResponseFunctionTool(
    private val response: Any,
    private val onRun: (ToolContext) -> Unit = {},
  ) : FunctionTool("response_tool", "A tool with a fixed response") {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
      onRun(context)
      return response
    }
  }

  /** A tool that answers with [response] or throws [failure], and checks it with [detect]. */
  private class ResponseBaseTool(
    private val response: Any,
    isLongRunning: Boolean = false,
    private val detect: ((Any?) -> String?)? = null,
    private val failure: Exception? = null,
  ) : BaseTool("base_tool", "A tool with a fixed response", isLongRunning) {
    override fun declaration() = null

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
      failure?.let { throw it } ?: response

    override fun detectErrorInResponse(response: Any?): String? =
      detect?.invoke(response) ?: super.detectErrorInResponse(response)
  }

  private class NamedFunctionTool(name: String) : FunctionTool(name, "A test tool") {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      mapOf("output" to "success")
  }

  private class ThrowingFunctionTool : FunctionTool("throwing_tool", "A throwing tool") {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      throw IllegalStateException("boom")
  }

  private class ScalarFunctionTool : FunctionTool("scalar_tool", "A scalar tool") {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      "scalar-result-value"
  }

  private class ArgThrowingFunctionTool : FunctionTool("arg_throwing_tool", "A throwing tool") {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      throw IllegalArgumentException("bad arg")
  }

  private class DestinationIdFunctionTool(destinationId: String) :
    FunctionTool(
      "mcp_tool",
      "An MCP tool",
      customMetadata = mapOf(TelemetryAttributes.GCP_MCP_SERVER_DESTINATION_ID to destinationId),
    ) {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      mapOf("output" to "success")
  }

  private class OtherMetadataFunctionTool :
    FunctionTool(
      "other_meta_tool",
      "A tool with unrelated metadata",
      customMetadata = mapOf("k" to "v"),
    ) {
    override fun declaration() = null

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
      mapOf("output" to "success")
  }

  private companion object {
    val chartAndSummary =
      mapOf(
        "chart" to Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
        "summary" to "up",
      )

    /** Media that stays in the response: untyped, in a [Content], or nested too deep to search. */
    val leftoverMedia =
      mapOf(
        "untyped" to Part(inlineData = Blob(data = byteArrayOf(1))),
        "reply" to Content(parts = listOf(Part(inlineData = Blob(data = byteArrayOf(1))))),
        "nested" to
          listOf(listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))))),
      )
  }
}
