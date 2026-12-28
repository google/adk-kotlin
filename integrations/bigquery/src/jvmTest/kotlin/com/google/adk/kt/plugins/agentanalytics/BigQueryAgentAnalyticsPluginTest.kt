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

package com.google.adk.kt.plugins.agentanalytics

import com.fasterxml.jackson.databind.JsonNode
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnModelErrorCallback
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.EventCompaction
import com.google.adk.kt.models.CacheMetadata
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.tools.AgentTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema as AdkSchema
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UsageMetadata
import com.google.auth.Credentials
import com.google.cloud.bigquery.BigQuery
import com.google.cloud.bigquery.BigQueryException
import com.google.cloud.bigquery.BigQueryOptions
import com.google.cloud.bigquery.Field
import com.google.cloud.bigquery.QueryJobConfiguration
import com.google.cloud.bigquery.Schema
import com.google.cloud.bigquery.StandardSQLTypeName
import com.google.cloud.bigquery.StandardTableDefinition
import com.google.cloud.bigquery.Table
import com.google.cloud.bigquery.TableId
import com.google.cloud.bigquery.TableInfo
import com.google.cloud.bigquery.TableResult
import com.google.cloud.bigquery.TimePartitioning
import java.io.IOException
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration as KotlinDuration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.measureTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.mockito.kotlin.any
import org.mockito.kotlin.check
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class BigQueryAgentAnalyticsPluginTest {

  private val mockBigQuery = mock<BigQuery>()
  private val mockTable = mock<Table>()

  private val config =
    BigQueryLoggerConfig(
      projectId = "test-project",
      datasetId = "test-dataset",
      tableName = "test-table",
    )

  private val plugins = mutableListOf<BigQueryAgentAnalyticsPlugin>()
  private val rowWriter = RecordingRowWriter()
  private val plugin = newPlugin()
  private val mockAgent = DummyAgent("test_agent")
  private val invocationContext = testInvocationContext(agent = mockAgent)

  @AfterTest
  fun closePlugins() {
    for (plugin in plugins) plugin.close()
  }

  @Test
  fun beforeRun_ensuresTableAndLogsEvent(): Unit = runBlocking {
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenReturn(mockTable)

    val result = plugin.beforeRun(invocationContext)

    assertEquals(CallbackChoice.Continue(Unit), result)
    val row = capturedRows().single()
    verify(mockBigQuery).getTable(tableId)
    assertEquals("INVOCATION_STARTING", row["event_type"])
    assertEquals("test_agent", row["agent"])
    assertEquals("test_user_id", row["user_id"])
    assertEquals("test-invocation-id", row["invocation_id"])
    assertEquals("OK", row["status"])
    assertNull(row["content"])
  }

  @Test
  fun beforeRun_createsTableWhenMissing(): Unit = runBlocking {
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenReturn(null)

    val result = plugin.beforeRun(invocationContext)

    assertEquals(CallbackChoice.Continue(Unit), result)
    val row = capturedRows().single()
    verify(mockBigQuery).getTable(tableId)
    verify(mockBigQuery)
      .create(
        check<TableInfo> { tableInfo ->
          assertEquals(
            BigQuerySchema.SCHEMA_VERSION,
            tableInfo.labels[BigQuerySchema.SCHEMA_VERSION_LABEL_KEY],
          )
          val definition = tableInfo.getDefinition<StandardTableDefinition>()
          assertEquals(BigQuerySchema.getEventsSchema(), definition.schema)
          assertEquals("timestamp", definition.timePartitioning?.field)
          assertEquals(TimePartitioning.Type.DAY, definition.timePartitioning?.type)
          assertEquals(BigQuerySchema.getDefaultClusteringFields(), definition.clustering?.fields)
        }
      )
    assertEquals("INVOCATION_STARTING", row["event_type"])
    assertEquals("test_agent", row["agent"])
    assertEquals("test_user_id", row["user_id"])
    assertEquals("test-invocation-id", row["invocation_id"])
  }

  @Test
  fun afterRun_logsEvent(): Unit = runBlocking {
    plugin.afterRun(invocationContext)

    val row = capturedRows().single()
    assertEquals("INVOCATION_COMPLETED", row["event_type"])
    assertEquals("test_agent", row["agent"])
    assertEquals("test_user_id", row["user_id"])
    assertEquals("test-invocation-id", row["invocation_id"])
    assertNull(row["content"])
  }

  @Test
  fun onUserMessage_logsUserMessageReceived(): Unit = runBlocking {
    val userMessage = Content(role = "user", parts = listOf(Part(text = "Hello")))
    val result = plugin.onUserMessage(invocationContext, userMessage)

    assertEquals(userMessage, result)
    val row = capturedRows().single()
    assertEquals("USER_MESSAGE_RECEIVED", row["event_type"])
    assertEquals("test_agent", row["agent"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeAgent_and_afterAgent_logsLifecycleEvents(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    plugin.beforeAgent(callbackContext)
    plugin.afterAgent(callbackContext)

    val rows = capturedRows()
    assertEquals(listOf<Any?>("AGENT_STARTING", "AGENT_COMPLETED"), rows.map { it["event_type"] })
    assertNull(rows.ofType("AGENT_COMPLETED")["content"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModel_and_afterModel_logsModelEvents(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val llmRequest = LlmRequest(contents = listOf(Content(parts = listOf(Part(text = "Prompt")))))
    val llmResponse =
      LlmResponse(
        content = Content(parts = listOf(Part(text = "Response"))),
        usageMetadata =
          UsageMetadata(promptTokenCount = 10, candidatesTokenCount = 20, totalTokenCount = 30),
      )

    plugin.beforeModel(callbackContext, llmRequest)
    plugin.afterModel(callbackContext, llmResponse)

    val rows = capturedRows()
    val request = rows.ofType("LLM_REQUEST")
    val response = rows.ofType("LLM_RESPONSE")
    assertEquals("Prompt", contentOf(request).at("/prompt/0/content").asText())
    assertEquals("text: 'Response'", contentOf(response).get("response").asText())
    assertEquals(emptyList<Any>(), response["content_parts"])
    assertEquals(30, contentOf(response).at("/usage/total").asInt())
    assertEquals(request["span_id"], response["span_id"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModel_logsStructuredFunctionCallArgumentsInContentParts(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val call = FunctionCall(name = "get_weather", args = mapOf("city" to "Paris"), id = "call-1")
    val earlierReply =
      Content(role = "model", parts = listOf(Part(text = "One moment."), Part(functionCall = call)))
    val llmRequest = LlmRequest(contents = listOf(userText("Weather in Paris?"), earlierReply))

    plugin.beforeModel(callbackContext, llmRequest)

    val request = capturedRows().ofType("LLM_REQUEST")
    fun tree(json: String): JsonNode = JsonFormatter.mapper.readTree(json)
    @Suppress("UNCHECKED_CAST") val parts = request["content_parts"] as List<Map<String, Any?>>
    assertEquals(
      listOf(
        tree("{}"),
        tree("{}"),
        tree(
          """{"function_name":"get_weather","function_call":""" +
            """{"name":"get_weather","args":{"city":"Paris"},"id":"call-1"}}"""
        ),
      ),
      parts.map { tree(it["part_attributes"] as String) },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeTool_and_afterTool_logsToolEvents(): Unit = runBlocking {
    val dummyTool = DummyTool("my_tool")
    val toolContext =
      ToolContext(invocationContext = invocationContext, functionCallId = "call-123")
    val args = mapOf<String, Any?>("param" to "val")
    val res = mapOf<String, Any?>("output" to "ok")

    plugin.beforeTool(toolContext, dummyTool, args)
    plugin.afterTool(toolContext, dummyTool, args, res)

    assertEquals(
      listOf<Any?>("TOOL_STARTING", "TOOL_COMPLETED"),
      capturedRows().map { it["event_type"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onToolError_logsToolError(): Unit = runBlocking {
    val dummyTool = DummyTool("my_tool")
    val toolContext =
      ToolContext(invocationContext = invocationContext, functionCallId = "call-123")
    val args = mapOf<String, Any?>("param" to "val")
    val error = RuntimeException("Tool failed")

    plugin.onToolError(toolContext, dummyTool, args, error)

    val row = capturedRows().single()
    assertEquals("TOOL_ERROR", row["event_type"])
    assertEquals("ERROR", row["status"])
    assertEquals("Tool failed", row["error_message"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onModelError_logsModelError(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val llmRequest = LlmRequest()
    val error = RuntimeException("LLM failed")

    plugin.onModelError(callbackContext, llmRequest, error)

    val row = capturedRows().single()
    assertEquals("LLM_ERROR", row["event_type"])
    assertEquals("ERROR", row["status"])
    assertEquals("LLM failed", row["error_message"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_stateDelta_logsOnlyTheDelta(): Unit = runBlocking {
    val actions = EventActions(stateDelta = mutableMapOf("key" to "value"))
    val event = Event(author = "test_agent", content = modelText("answer"), actions = actions)

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().ofType("STATE_DELTA")
    assertNull(row["content"])
    val attributes = attributesOf(row)
    assertEquals("value", attributes.at("/state_delta/key").asText())
    assertFalse(attributes.has("author"))
    assertEquals(event.id, attributes.at("/adk/source_event_id").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun logEvent_stampsEventIdAndAdkEnvelope(): Unit = runBlocking {
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)

    plugin.beforeRun(invocationContext)

    val row = capturedRows().single()
    assertTrue(Regex("[0-9a-f]{32}").matches(row["event_id"] as String))
    val adk = attributesOf(row).get(BigQuerySchema.ADK_ATTRIBUTE_KEY)
    assertEquals(BigQuerySchema.ADK_ENVELOPE_SCHEMA_VERSION, adk.get("schema_version").asText())
    assertEquals("test_app_name", adk.get("app_name").asText())
    assertFalse(adk.has("source_event_id"))
    assertFalse(adk.has("branch"))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun logEvent_assignsADistinctEventIdPerRow(): Unit = runBlocking {
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)

    plugin.beforeRun(invocationContext)
    plugin.beforeRun(invocationContext)

    val eventIds = capturedRows().map { it["event_id"] as String }
    assertEquals(2, eventIds.size)
    assertEquals(2, eventIds.toSet().size)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun ensureTableExistsOnce_calledOnlyOnce(): Unit = runBlocking {
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenReturn(mockTable)

    plugin.beforeRun(invocationContext)
    plugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { plugin.flush() }

    verify(mockBigQuery, times(1)).getTable(tableId)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun logEvent_whenDisabled_doesNothing(): Unit = runBlocking {
    val disabledConfig = config.copy(enabled = false)
    val disabledPlugin = newPlugin(disabledConfig)

    disabledPlugin.beforeRun(invocationContext)

    assertTrue(capturedRows(disabledPlugin).isEmpty())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeRun_getTableThrows_failsSafe(): Unit = runBlocking {
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenThrow(RuntimeException("Bq Error"))

    plugin.beforeRun(invocationContext)

    assertTrue(capturedRows().isEmpty())
    verify(mockBigQuery).getTable(tableId)
  }

  @Test
  fun schema_hasCorrectFields() {
    val schema = BigQuerySchema.getEventsSchema()
    val fields = schema.fields

    assertEquals(17, fields.size)

    // Verify timestamp field
    val timestampField = fields.find { it.name == "timestamp" }
    assertNotNull(timestampField)
    assertEquals(StandardSQLTypeName.TIMESTAMP, timestampField.type.standardType)
    assertEquals(Field.Mode.REQUIRED, timestampField.mode)

    // Verify a subset of other fields to ensure types are correct
    val eventIdField = fields.find { it.name == "event_id" }
    assertNotNull(eventIdField)
    assertEquals(StandardSQLTypeName.STRING, eventIdField.type.standardType)
    assertEquals(Field.Mode.NULLABLE, eventIdField.mode)

    val eventTypeField = fields.find { it.name == "event_type" }
    assertNotNull(eventTypeField)
    assertEquals(StandardSQLTypeName.STRING, eventTypeField.type.standardType)
    assertEquals(Field.Mode.NULLABLE, eventTypeField.mode)

    val contentField = fields.find { it.name == "content" }
    assertNotNull(contentField)
    assertEquals(StandardSQLTypeName.JSON, contentField.type.standardType)
    assertEquals(Field.Mode.NULLABLE, contentField.mode)

    val isTruncatedField = fields.find { it.name == "is_truncated" }
    assertNotNull(isTruncatedField)
    assertEquals(StandardSQLTypeName.BOOL, isTruncatedField.type.standardType)
    assertEquals(Field.Mode.NULLABLE, isTruncatedField.mode)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun ensureTableExistsOnce_concurrentCalls_calledOnlyOnce(): Unit = runBlocking {
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenReturn(mockTable)

    val jobs = List(10) { launch(Dispatchers.Default) { plugin.beforeRun(invocationContext) } }
    jobs.joinAll()
    withTimeout(5.seconds) { plugin.flush() }

    verify(mockBigQuery, times(1)).getTable(tableId)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun ensureTableExistsOnce_retryInsideWindow_doesNotCallGetTable(): Unit = runBlocking {
    val testTimeSource = TestTimeSource()
    val testPlugin = newPlugin(timeSource = testTimeSource)
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenThrow(RuntimeException("Bq Error"))

    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }

    clearInvocations(mockBigQuery)
    testTimeSource += 5.seconds

    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }

    verify(mockBigQuery, never()).getTable(any())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun ensureTableExistsOnce_retryAfterWindow_callsGetTable(): Unit = runBlocking {
    val testTimeSource = TestTimeSource()
    val testPlugin = newPlugin(timeSource = testTimeSource)
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenThrow(RuntimeException("Bq Error"))

    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }

    clearInvocations(mockBigQuery)
    testTimeSource += 11.seconds

    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }

    verify(mockBigQuery, times(1)).getTable(tableId)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun failedSetup_dropsRowsLoggedBeforeItsRetryWithoutUploadingTheirParts(): Unit = runBlocking {
    val offloader = TestOffloader()
    val offloadPlugin =
      newPlugin(config.copy(gcsBucketName = "my-bucket"), createOffloader = { offloader })
    whenever(mockBigQuery.getTable(any<TableId>())).thenThrow(BigQueryException(503, "unavailable"))
    val imageMessage =
      Content(
        role = "user",
        parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))),
      )
    offloadPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { offloadPlugin.flush() }

    offloadPlugin.onUserMessage(invocationContext, imageMessage)

    assertTrue(capturedRows(offloadPlugin).isEmpty())
    assertEquals(emptyList(), offloader.paths)
    assertEquals(mapOf("setup_unavailable" to 2L), offloadPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeRun_returnsImmediatelyWhileTableSetupBlocks(): Unit = runBlocking {
    val setupStarted = CountDownLatch(1)
    val releaseSetup = CountDownLatch(1)
    whenever(mockBigQuery.getTable(any<TableId>())).thenAnswer {
      setupStarted.countDown()
      releaseSetup.await()
      mockTable
    }
    val writer = RecordingRowWriter()
    val backgroundPlugin = newPlugin(writer = writer, ioContext = Dispatchers.IO)

    val callback = launch(Dispatchers.Default) { backgroundPlugin.beforeRun(invocationContext) }
    try {
      eventually { setupStarted.count == 0L }
      // The callback returns although the table setup that its row waits for is still blocked.
      withTimeout(5.seconds) { callback.join() }
      assertTrue(writer.rows.isEmpty())
    } finally {
      releaseSetup.countDown()
    }

    assertEquals(
      listOf<Any?>("INVOCATION_STARTING"),
      capturedRows(backgroundPlugin, writer).map { it["event_type"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_longRunningTool_logsToolPaused(): Unit = runBlocking {
    val functionCall =
      FunctionCall(name = "my_lr_tool", args = mapOf("param" to "val"), id = "call-lr-1")
    val event =
      Event(
        author = "test_agent",
        content = Content(role = "model", parts = listOf(Part(functionCall = functionCall))),
        longRunningToolIds = setOf("call-lr-1"),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("TOOL_PAUSED", row["event_type"])
    assertEquals("test_agent", row["agent"])
    val adk = attributesOf(row).get(BigQuerySchema.ADK_ATTRIBUTE_KEY)
    assertEquals("tool", adk.get("pause_kind").asText())
    assertEquals("call-lr-1", adk.get("function_call_id").asText())
    assertEquals(event.id, adk.get("source_event_id").asText())
    assertTrue(adk.path("branch").isNull)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_finalResponse_logsAgentResponse(): Unit = runBlocking {
    val event =
      Event(
        id = "event-123",
        author = "test_agent",
        branch = "root.sub",
        content =
          Content(role = "model", parts = listOf(Part(text = "Final answer", thought = false))),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("AGENT_RESPONSE", row["event_type"])
    assertEquals("test_agent", row["agent"])
    val attributes = attributesOf(row)
    assertEquals("event-123", attributes.get("source_event_id").asText())
    assertEquals("root.sub", attributes.get("source_event_branch").asText())
    val adk = attributes.get(BigQuerySchema.ADK_ATTRIBUTE_KEY)
    assertEquals("event-123", adk.get("source_event_id").asText())
    assertEquals("root.sub", adk.get("branch").asText())
    assertEquals("text: 'Final answer'", contentOf(row).get("response").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_finalResponseWithCredentials_preservesClosingQuotes(): Unit = runBlocking {
    val event =
      Event(
        id = "event-cred",
        author = "test_agent",
        content =
          Content(
            role = "model",
            parts =
              listOf(
                Part(text = "bearer x", thought = false),
                Part(text = "api_key=secret", thought = false),
                Part(text = "Authorization: Bearer secret", thought = false),
              ),
          ),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("AGENT_RESPONSE", row["event_type"])
    assertEquals(
      "text: 'bearer [REDACTED]' | text: 'api_key=[REDACTED]' | text: 'Authorization: [REDACTED]'",
      contentOf(row).get("response").asText(),
    )
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_hitlConfirmationRequest_logsHitlEvent(): Unit = runBlocking {
    val functionCall =
      FunctionCall(
        name = "adk_request_confirmation",
        args = mapOf("prompt" to "confirm?"),
        id = "c1",
      )
    val event =
      Event(
        author = "test_agent",
        content = Content(role = "model", parts = listOf(Part(functionCall = functionCall))),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("HITL_CONFIRMATION_REQUEST", row["event_type"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_hitlFunctionResponse_logsHitlCompleted(): Unit = runBlocking {
    val functionResponse =
      FunctionResponse(
        name = "adk_request_confirmation",
        id = "c1",
        response = mapOf("confirmed" to true),
      )
    val event =
      Event(
        author = "test_agent",
        content = Content(role = "user", parts = listOf(Part(functionResponse = functionResponse))),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("HITL_CONFIRMATION_REQUEST_COMPLETED", row["event_type"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_a2aMetadata_logsA2AInteraction(): Unit = runBlocking {
    val event =
      Event(
        author = "test_agent",
        customMetadata =
          mapOf(
            BigQueryUtils.A2A_REQUEST_KEY to mapOf("task" to "do something"),
            BigQueryUtils.A2A_RESPONSE_KEY to mapOf("status" to "completed"),
          ),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("A2A_INTERACTION", row["event_type"])
    val metadata = attributesOf(row).get("a2a_metadata")
    assertEquals("do something", metadata.get(BigQueryUtils.A2A_REQUEST_KEY).get("task").asText())
    assertEquals("completed", metadata.get(BigQueryUtils.A2A_RESPONSE_KEY).get("status").asText())
    assertEquals("completed", contentOf(row).get("status").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun interleavedInvocations_eachCloseTheirOwnSpans(): Unit = runBlocking {
    val first = testInvocationContext(agent = DummyAgent("agent_a"), invocationId = "inv-a")
    val second = testInvocationContext(agent = DummyAgent("agent_b"), invocationId = "inv-b")

    plugin.beforeRun(first)
    plugin.beforeAgent(CallbackContext(invocationContext = first))
    plugin.beforeRun(second)
    plugin.beforeAgent(CallbackContext(invocationContext = second))
    plugin.afterAgent(CallbackContext(invocationContext = first))
    plugin.afterRun(first)
    plugin.afterAgent(CallbackContext(invocationContext = second))
    plugin.afterRun(second)

    val rows = capturedRows()
    for (invocationId in listOf("inv-a", "inv-b")) {
      assertCompletionsCloseTheirStartingSpans(rows.filter { it["invocation_id"] == invocationId })
    }
  }

  @Test
  fun concurrentRuns_eachCloseTheirOwnSpans(): Unit = runBlocking {
    val agent =
      DummyAgent(
        "test_agent",
        onRunAsync = { emit(Event(author = "test_agent", content = modelText("done"))) },
      )

    InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
      (1..10)
        .map { i ->
          launch(Dispatchers.Default) {
            runner.runAsync(userId = "u", sessionId = "s$i", newMessage = userText("hi")).toList()
          }
        }
        .joinAll()
    }

    val rowsByInvocation = capturedRows().groupBy { it["invocation_id"] }
    assertEquals(10, rowsByInvocation.size)
    for (rows in rowsByInvocation.values) {
      assertCompletionsCloseTheirStartingSpans(rows)
    }
  }

  @Test
  fun nestedAgentToolRun_keepsTheParentsSpans(): Unit = runBlocking {
    val child =
      LlmAgent(
        name = "child",
        model = ScriptedModel("child-model", modelResponse(modelText("child answer"))),
      )
    val callChild = FunctionCall(name = "child", args = mapOf("request" to "go"), id = "call-child")
    val parent =
      LlmAgent(
        name = "parent",
        model =
          ScriptedModel(
            "parent-model",
            modelResponse(Content(role = "model", parts = listOf(Part(functionCall = callChild)))),
            modelResponse(modelText("parent answer")),
          ),
        tools = listOf(AgentTool(child)),
      )

    InMemoryRunner(parent, plugins = listOf(plugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
    }

    val rows = capturedRows()
    // The parent's user message is the first row; the child run has its own invocation id.
    val (parentRows, childRows) =
      rows.partition { it["invocation_id"] == rows.first()["invocation_id"] }
    assertCompletionsCloseTheirStartingSpans(parentRows)
    assertEquals(
      parentRows.ofType("TOOL_STARTING")["span_id"],
      parentRows.ofType("TOOL_COMPLETED")["span_id"],
    )
    assertNotNull(parentRows.ofType("TOOL_COMPLETED")["latency_ms"])
    assertEquals("child", childRows.ofType("AGENT_STARTING")["agent"])
    assertCompletionsCloseTheirStartingSpans(childRows)
  }

  @Test
  fun parallelToolCalls_eachCloseTheirOwnSpan(): Unit = runBlocking {
    // Each tool waits for the other to start, so both calls are in flight at once.
    val bothStarted = CompletableDeferred<Unit>()
    val started = AtomicInteger()
    fun barrierTool(name: String) =
      DummyTool(name) { _, _ ->
        if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
        bothStarted.await()
        mapOf("tool" to name)
      }
    val calls =
      Content(
        role = "model",
        parts =
          listOf(
            Part(functionCall = FunctionCall(name = "tool_a", id = "call-a")),
            Part(functionCall = FunctionCall(name = "tool_b", id = "call-b")),
          ),
      )
    val agent =
      LlmAgent(
        name = "test_agent",
        model = ScriptedModel("model", modelResponse(calls), modelResponse(modelText("done"))),
        tools = listOf(barrierTool("tool_a"), barrierTool("tool_b")),
      )

    InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
      withContext(Dispatchers.Default) {
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
      }
    }

    val rows = capturedRows()
    val agentSpan = rows.ofType("AGENT_STARTING")["span_id"]
    for (tool in listOf("tool_a", "tool_b")) {
      val starting = rows.single { it["event_type"] == "TOOL_STARTING" && toolOf(it) == tool }
      val completed = rows.single { it["event_type"] == "TOOL_COMPLETED" && toolOf(it) == tool }
      assertEquals(starting["span_id"], completed["span_id"])
      assertEquals(agentSpan, starting["parent_span_id"])
      assertEquals(agentSpan, completed["parent_span_id"])
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun toolCallsWithoutFunctionCallId_eachCloseTheirOwnSpan(): Unit = runBlocking {
    val tool = DummyTool("my_tool")
    val first = ToolContext(invocationContext = invocationContext)
    val second = ToolContext(invocationContext = invocationContext)

    plugin.beforeTool(first, tool, emptyMap())
    plugin.beforeTool(second, tool, emptyMap())
    plugin.afterTool(first, tool, emptyMap(), emptyMap())
    plugin.onToolError(second, tool, emptyMap(), RuntimeException("failed"))

    val rows = capturedRows()
    val startingSpans = rows.filter { it["event_type"] == "TOOL_STARTING" }.map { it["span_id"] }
    assertEquals(2, startingSpans.toSet().size)
    assertEquals(startingSpans[0], rows.ofType("TOOL_COMPLETED")["span_id"])
    assertEquals(startingSpans[1], rows.ofType("TOOL_ERROR")["span_id"])
  }

  @Test
  fun failedRun_logsInvocationErrorAndTheNextRunCompletes(): Unit = runBlocking {
    var runs = 0
    val agent =
      DummyAgent(
        "flaky_agent",
        onRunAsync = {
          if (runs++ == 0) throw IllegalStateException("upstream rejected Bearer ya29.secret")
          emit(Event(author = "flaky_agent", content = modelText("done")))
        },
      )

    InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
      assertFailsWith<IllegalStateException> {
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
      }
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("again")).toList()
    }

    val rows = capturedRows()
    val error = rows.ofType("INVOCATION_ERROR")
    assertEquals("ERROR", error["status"])
    assertEquals("upstream rejected Bearer [REDACTED]", error["error_message"])
    assertEquals(true, error["is_truncated"])
    val traceback = contentOf(error).get("error_traceback").asText()
    assertTrue(
      traceback.startsWith("java.lang.IllegalStateException: upstream rejected Bearer [REDACTED]")
    )
    val completed = rows.ofType("INVOCATION_COMPLETED")
    assertEquals("OK", completed["status"])
    assertNotEquals(error["invocation_id"], completed["invocation_id"])
  }

  @Test
  fun analyticsFailure_neverFailsTheRun(): Unit = runBlocking {
    // Every write fails; the background writer drops the rows, and the run never sees the failure.
    val writer = RecordingRowWriter(failure = IOException("connection reset"))
    val failingPlugin = newPlugin(writer = writer)
    val agent =
      DummyAgent(
        "test_agent",
        onRunAsync = { emit(Event(author = "test_agent", content = modelText("done"))) },
      )

    val events =
      InMemoryRunner(agent, plugins = listOf(failingPlugin)).use { runner ->
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
      }

    assertEquals("done", events.single().content?.parts?.single()?.text)
    val rows = capturedRows(failingPlugin, writer)
    assertTrue(rows.isNotEmpty())
    assertEquals(
      mapOf(BatchProcessor.UNEXPECTED_ERROR to rows.size.toLong()),
      failingPlugin.getDropStats().nonZero(),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onToolError_redactsCredentialsInTheErrorMessage(): Unit = runBlocking {
    val toolContext =
      ToolContext(invocationContext = invocationContext, functionCallId = "call-123")
    val error = RuntimeException("401 from upstream: Bearer ya29.secret-token")

    plugin.onToolError(toolContext, DummyTool("my_tool"), emptyMap(), error)

    val row = capturedRows().single()
    assertEquals("401 from upstream: Bearer [REDACTED]", row["error_message"])
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onModelError_boundsALongErrorMessage(): Unit = runBlocking {
    val boundedPlugin = newPlugin(config.copy(maxContentLength = 64))
    val callbackContext = CallbackContext(invocationContext = invocationContext)

    boundedPlugin.onModelError(callbackContext, LlmRequest(), RuntimeException("x".repeat(1_000)))

    val row = capturedRows(boundedPlugin).single()
    val message = row["error_message"] as String
    assertEquals(64, message.length)
    assertTrue(message.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_oversizedStateDelta_isBoundedAndFlagged(): Unit = runBlocking {
    val boundedPlugin = newPlugin(config.copy(maxContentLength = 100))
    val event =
      Event(
        author = "test_agent",
        actions = EventActions(stateDelta = mutableMapOf("notes" to "n".repeat(1_000))),
      )

    boundedPlugin.onEvent(invocationContext, event)

    val row = capturedRows(boundedPlugin).single()
    val notes = attributesOf(row).at("/state_delta/notes").asText()
    assertEquals(100, notes.length)
    assertTrue(notes.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeAgent_logsTheInstructionAndAgentShape(): Unit = runBlocking {
    val agent =
      LlmAgent(
        name = "planner",
        model = ScriptedModel("fake-model"),
        description = "Plans trips",
        subAgents = listOf(DummyAgent("booker")),
        instruction = Instruction("Be brief."),
        staticInstruction = Content(parts = listOf(Part(text = "You are a planner."))),
      )

    plugin.beforeAgent(CallbackContext(invocationContext = testInvocationContext(agent = agent)))

    val row = capturedRows().single()
    assertEquals("AGENT_STARTING", row["event_type"])
    assertEquals("Be brief.", contentOf(row).asText())
    val attributes = attributesOf(row)
    assertEquals("fake-model", attributes.get("model").asText())
    assertEquals("Plans trips", attributes.get("agent_description").asText())
    assertEquals("You are a planner.", attributes.get("static_instruction").asText())
    assertEquals(listOf("booker"), attributes.get("sub_agents").map { it.asText() })
    assertFalse(attributes.has("instruction_source"))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeAgent_structuredInstruction_logsItsText(): Unit = runBlocking {
    val instruction = Content(parts = listOf(Part(text = "Line 1"), Part(text = "Line 2")))
    val agent =
      LlmAgent(name = "a", model = ScriptedModel("m"), instruction = Instruction(instruction))

    plugin.beforeAgent(CallbackContext(invocationContext = testInvocationContext(agent = agent)))

    assertEquals("Line 1\nLine 2", contentOf(capturedRows().single()).asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeAgent_instructionProvider_logsItsSourceButNoInstruction(): Unit = runBlocking {
    val agent =
      LlmAgent(
        name = "a",
        model = ScriptedModel("m"),
        instruction = Instruction { _ -> Content(parts = listOf(Part(text = "dynamic"))) },
      )

    plugin.beforeAgent(CallbackContext(invocationContext = testInvocationContext(agent = agent)))

    val row = capturedRows().single()
    assertNull(row["content"])
    assertEquals("provider", attributesOf(row).get("instruction_source").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_pausedForALongRunningTool_logsNoAgentResponse(): Unit = runBlocking {
    val event =
      Event(
        author = "test_agent",
        content =
          Content(
            role = "model",
            parts =
              listOf(
                Part(text = "Starting the job."),
                Part(functionCall = FunctionCall(name = "start_job", id = "call-lr-2")),
              ),
          ),
        longRunningToolIds = setOf("call-lr-2"),
      )

    plugin.onEvent(invocationContext, event)

    assertEquals(listOf<Any?>("TOOL_PAUSED"), capturedRows().map { it["event_type"] })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_longRunningConfirmationRequest_pausesWithItsHitlKind(): Unit = runBlocking {
    val functionCall = FunctionCall(name = "adk_request_confirmation", id = "c2")
    val event =
      Event(
        author = "test_agent",
        content = Content(role = "model", parts = listOf(Part(functionCall = functionCall))),
        longRunningToolIds = setOf("c2"),
      )

    plugin.onEvent(invocationContext, event)

    val rows = capturedRows()
    assertEquals(
      listOf<Any?>("HITL_CONFIRMATION_REQUEST", "TOOL_PAUSED"),
      rows.map { it["event_type"] },
    )
    val adk = attributesOf(rows.ofType("TOOL_PAUSED")).get(BigQuerySchema.ADK_ATTRIBUTE_KEY)
    assertEquals("hitl_confirmation", adk.get("pause_kind").asText())
    assertEquals("c2", adk.get("function_call_id").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onUserMessage_longRunningToolResult_logsPairKeysUnderAdk(): Unit = runBlocking {
    val result =
      FunctionResponse(name = "my_lr_tool", id = "call-lr-1", response = mapOf("status" to "done"))
    val message = Content(role = "user", parts = listOf(Part(functionResponse = result)))

    plugin.onUserMessage(invocationContext, message)

    val adk =
      attributesOf(capturedRows().ofType("TOOL_COMPLETED")).get(BigQuerySchema.ADK_ATTRIBUTE_KEY)
    assertEquals("tool", adk.get("pause_kind").asText())
    assertEquals("call-lr-1", adk.get("function_call_id").asText())
    assertEquals(BigQuerySchema.ADK_ENVELOPE_SCHEMA_VERSION, adk.get("schema_version").asText())
    assertFalse(adk.has("source_event_id"))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun contentFormatterFailure_logsAMarkerInsteadOfTheContent(): Unit = runBlocking {
    val failingConfig =
      config.copy(contentFormatter = { content, _ -> error("cannot format $content") })
    val failingPlugin = newPlugin(failingConfig)
    val toolContext =
      ToolContext(invocationContext = invocationContext, functionCallId = "call-123")
    val args = mapOf<String, Any?>("ssn" to "123-45-6789")

    val logs = logRecordsDuring {
      failingPlugin.onToolError(toolContext, DummyTool("my_tool"), args, RuntimeException("failed"))
    }

    val row = capturedRows(failingPlugin).single()
    assertEquals("[FORMATTER_FAILED]", contentOf(row).asText())
    assertEquals("failed; content_formatter raised IllegalStateException", row["error_message"])
    assertEquals("ERROR", row["status"])
    val messages = logs.map { SimpleFormatter().formatMessage(it) }
    assertTrue(messages.any { "IllegalStateException" in it })
    assertTrue(messages.none { "123-45-6789" in it })
    assertTrue(logs.all { it.thrown == null })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun unlimitedMaxContentLength_logsTheWholeValue(): Unit = runBlocking {
    val unlimitedPlugin = newPlugin(config.copy(maxContentLength = -1))
    val notes = "n".repeat(1_000)
    val event =
      Event(
        author = "test_agent",
        actions = EventActions(stateDelta = mutableMapOf("notes" to notes)),
      )

    unlimitedPlugin.onEvent(invocationContext, event)

    val row = capturedRows(unlimitedPlugin).single()
    assertEquals(notes, attributesOf(row).at("/state_delta/notes").asText())
    assertEquals(false, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun failedSchemaUpgrade_dropsRowsAndRetriesAfterTheInterval(): Unit = runBlocking {
    val testTimeSource = TestTimeSource()
    val testPlugin = newPlugin(timeSource = testTimeSource)
    val outdatedFields = BigQuerySchema.getEventsSchema().fields.filter { it.name != "event_id" }
    val tableBuilder = mock<Table.Builder>()
    whenever(mockTable.getDefinition<StandardTableDefinition>())
      .thenReturn(StandardTableDefinition.of(Schema.of(outdatedFields)))
    whenever(mockTable.toBuilder()).thenReturn(tableBuilder)
    whenever(tableBuilder.setDefinition(any())).thenReturn(tableBuilder)
    whenever(tableBuilder.setLabels(any())).thenReturn(tableBuilder)
    whenever(tableBuilder.build()).thenReturn(mock<Table>())
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    whenever(mockBigQuery.update(any<TableInfo>())).thenThrow(BigQueryException(403, "denied"))

    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }
    testTimeSource += 11.seconds
    testPlugin.beforeRun(invocationContext)

    assertTrue(capturedRows(testPlugin).isEmpty())
    verify(mockBigQuery, times(2)).update(any<TableInfo>())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun cancelledViewCreation_dropsNoRowAndIsResumedByTheNextPipeline(): Unit = runBlocking {
    val writer = RecordingRowWriter()
    val viewsConfig = config.copy(createViews = true, shutdownTimeout = Duration.ofMillis(100))
    // The close cancels the view creation's own job; a job in the context must not shield it.
    val callerJob = Job()
    val testPlugin = newPlugin(viewsConfig, writer, ioContext = Dispatchers.IO + callerJob)
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    val viewsStarted = AtomicInteger()
    val createdViews = CopyOnWriteArrayList<String>()
    val releaseViews = CountDownLatch(1)
    stubViewQueriesWithSql { sql ->
      viewsStarted.incrementAndGet()
      releaseViews.await()
      createdViews.add(Regex("""VIEW `[^`]+\.(\w+)`""").find(sql)!!.groupValues[1])
      null
    }
    testPlugin.beforeRun(invocationContext)
    try {
      // As many views as are created at once.
      eventually { viewsStarted.get() == 4 }
      // The row is written without them, and the close gives up on them after its timeout.
      assertEquals(1, capturedRows(testPlugin, writer).size)
      val logs = logRecordsDuring { testPlugin.close() }
      assertTrue(logs.any { it.level == Level.WARNING })
      testPlugin.beforeRun(invocationContext)
      assertEquals(2, capturedRows(testPlugin, writer).size)
      // The next pipeline's view creation waits for the cancelled one, whose queries still run.
      assertNull(withTimeoutOrNull(200.milliseconds) { eventually { viewsStarted.get() > 4 } })
    } finally {
      releaseViews.countDown()
    }

    // The cancelled creation finished its first four views; the next creates only the remaining 19.
    eventually { createdViews.size == 23 }
    assertEquals(23, createdViews.toSet().size)
    verifyViewQueries(count = 23)
    verify(mockBigQuery, times(1)).getTable(any<TableId>())
    assertEquals(emptyMap(), testPlugin.getDropStats().nonZero())
    assertTrue(callerJob.isActive)
  }

  @Test
  fun closeAfterARunThatDoesNotFlush_writesItsRowsBeforeItWaitsForTheViews(): Unit = runBlocking {
    val writer = RecordingRowWriter()
    // Nothing writes the rows of the run before the close: no full batch, no flush at its end.
    val queueingConfig =
      config.copy(
        createViews = true,
        flushOnRunEnd = false,
        batchSize = 100,
        batchFlushInterval = Duration.ofMinutes(1),
      )
    val testPlugin = newPlugin(queueingConfig, writer, ioContext = Dispatchers.IO)
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    val releaseViews = CountDownLatch(1)
    stubViewQueries {
      releaseViews.await()
      null
    }
    val agent =
      DummyAgent(
        "test_agent",
        onRunAsync = { emit(Event(author = "test_agent", content = modelText("done"))) },
      )
    val runner = InMemoryRunner(agent, plugins = listOf(testPlugin))
    runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).collect()

    // Closing the runner closes the plugin.
    val closing = thread { runner.close() }
    try {
      // Every row of the run is written although no view can be created yet.
      eventually { writer.rows.any { it["event_type"] == "INVOCATION_COMPLETED" } }
      // With the writer closed, the close gives the views the time that it has left.
      eventually { writer.closeCount.get() == 1 && closing.state == Thread.State.TIMED_WAITING }
    } finally {
      releaseViews.countDown()
    }
    eventually { !closing.isAlive }

    verifyViewQueries(count = 23)
    assertEquals(emptyMap(), testPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_interruptedWhileItWaitsForTheViews_returnsAndStaysInterrupted(): Unit = runBlocking {
    val writer = RecordingRowWriter()
    val testPlugin = newPlugin(config.copy(createViews = true), writer, ioContext = Dispatchers.IO)
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    val releaseViews = CountDownLatch(1)
    stubViewQueries {
      releaseViews.await()
      null
    }
    testPlugin.beforeRun(invocationContext)
    val interruptedAfterClose = CompletableDeferred<Boolean>()
    val closing = thread {
      testPlugin.close()
      interruptedAfterClose.complete(Thread.currentThread().isInterrupted)
    }
    try {
      // With the writer closed, the close waits for the views, for which it has 10 s left.
      eventually { writer.closeCount.get() == 1 && closing.state == Thread.State.TIMED_WAITING }
      closing.interrupt()

      assertTrue(withTimeout(5.seconds) { interruptedAfterClose.await() })
    } finally {
      releaseViews.countDown()
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_writerAndViewsThatBlock_returnsWithinOneShutdownTimeout(): Unit = runBlocking {
    val closeBlocker = CountDownLatch(1)
    val writer = RecordingRowWriter(closeBlocker = closeBlocker)
    val viewsConfig = config.copy(createViews = true, shutdownTimeout = Duration.ofSeconds(1))
    val testPlugin = newPlugin(viewsConfig, writer, ioContext = Dispatchers.IO)
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    val releaseViews = CountDownLatch(1)
    stubViewQueries {
      releaseViews.await()
      null
    }
    testPlugin.beforeRun(invocationContext)
    try {
      val logs = logRecordsDuring {
        val elapsed = measureTime { testPlugin.close() }
        // One deadline for the writer and the views: a second for each would make it two.
        assertTrue(elapsed < 1800.milliseconds, "took $elapsed")
      }

      assertTrue(logs.any { it.level == Level.WARNING })
    } finally {
      closeBlocker.countDown()
      releaseViews.countDown()
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_whenTheTableCouldNotBeSetUp_neitherCreatesTheViewsNorWaitsForThem(): Unit =
    runBlocking {
      val viewsPlugin = newPlugin(config.copy(createViews = true))
      whenever(mockBigQuery.getTable(any<TableId>()))
        .thenThrow(BigQueryException(503, "unavailable"))
      viewsPlugin.beforeRun(invocationContext)

      val elapsed = measureTime { viewsPlugin.close() }

      // A view creation that never starts never ends, and the close has 10 s to wait for one.
      assertTrue(elapsed < 5.seconds, "took $elapsed")
      verifyViewQueries(count = 0)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun closedPlugin_onTheNextRow_setsUpNeitherTheTableNorTheViewsAgain(): Unit = runBlocking {
    val viewsPlugin = newPlugin(config.copy(createViews = true))
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    viewsPlugin.beforeRun(invocationContext)
    viewsPlugin.close()

    viewsPlugin.beforeRun(invocationContext)

    assertEquals(2, capturedRows(viewsPlugin).size)
    verify(mockBigQuery, times(1)).getTable(any<TableId>())
    verifyViewQueries(count = 23)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun failedViewCreation_isLoggedAndRedoneByTheNextPipeline(): Unit = runBlocking {
    val viewsPlugin = newPlugin(config.copy(createViews = true))
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    val failuresLeft = AtomicInteger(1)
    // Unlike an error of BigQuery, which fails one view, this one fails the whole creation.
    stubViewQueries {
      if (failuresLeft.getAndDecrement() > 0) throw IllegalStateException("boom")
      null
    }

    val logs = logRecordsDuring { viewsPlugin.beforeRun(invocationContext) }

    // Only the class of the failure is logged, since its message may hold what logs must not.
    val warning = logs.single { it.level == Level.WARNING }
    val message = assertNotNull(warning.message)
    assertTrue(message.contains("IllegalStateException"))
    assertFalse(message.contains("boom"))
    assertNull(warning.thrown)
    viewsPlugin.close()
    clearInvocations(mockBigQuery)
    viewsPlugin.beforeRun(invocationContext)
    // Neither row waited for the views, which the second pipeline creates.
    assertEquals(2, capturedRows(viewsPlugin).size)
    assertEquals(emptyMap(), viewsPlugin.getDropStats().nonZero())
    verifyViewQueries(count = 23)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun shortClose_cancelsInFlightViews_nextPipelineResumesOnlyRemainingViews(): Unit = runBlocking {
    val viewsConfig = config.copy(createViews = true, shutdownTimeout = Duration.ofMillis(200))
    val viewsPlugin = newPlugin(viewsConfig, ioContext = Dispatchers.IO)
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    val trailingViews = setOf("v_agent_transfer", "v_event_compaction", "v_agent_state_checkpoint")
    val createdInLaunch1 = CopyOnWriteArrayList<String>()
    val createdInLaunch2 = CopyOnWriteArrayList<String>()
    val activeBucket = AtomicReference(createdInLaunch1)
    val blockTrailing = AtomicBoolean(true)
    val nonTrailingDone = CountDownLatch(23 - trailingViews.size)
    val trailingStarted = CountDownLatch(trailingViews.size)
    val releaseTrailing = CountDownLatch(1)
    stubViewQueriesWithSql { sql ->
      val viewName = Regex("""VIEW `[^`]+\.(\w+)`""").find(sql)!!.groupValues[1]
      if (blockTrailing.get() && viewName in trailingViews) {
        trailingStarted.countDown()
        releaseTrailing.await()
        // Fail the stalled views after close() gives up on them so the next pass must create them.
        throw BigQueryException(503, "unavailable")
      }
      activeBucket.get().add(viewName)
      nonTrailingDone.countDown()
      null
    }

    try {
      // Launch 1 finishes 20 views, then blocks on the trailing 3 until close() cancels views.
      viewsPlugin.beforeRun(invocationContext)
      eventually { nonTrailingDone.count == 0L }
      eventually { trailingStarted.count == 0L }
      viewsPlugin.close()
    } finally {
      blockTrailing.set(false)
      releaseTrailing.countDown()
    }

    assertEquals(20, createdInLaunch1.size)

    // Launch 2 resumes only the remaining 3 views and finishes all 23.
    activeBucket.set(createdInLaunch2)
    viewsPlugin.beforeRun(invocationContext)
    viewsPlugin.flush()
    eventually { createdInLaunch2.size == trailingViews.size }
    viewsPlugin.close()

    assertEquals(trailingViews, createdInLaunch2.toSet())
    assertEquals(3, createdInLaunch2.size)
    assertEquals(23, (createdInLaunch1 + createdInLaunch2).toSet().size)

    // Launch 3 runs no further view queries because every view is already created.
    clearInvocations(mockBigQuery)
    viewsPlugin.beforeRun(invocationContext)
    viewsPlugin.close()

    verifyViewQueries(count = 0)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun singleViewBigQueryFailure_inCompletedPass_isNotRetriedByNextPipeline(): Unit = runBlocking {
    val viewsPlugin = newPlugin(config.copy(createViews = true))
    whenever(mockBigQuery.getTable(any<TableId>())).thenReturn(mockTable)
    stubViewQueriesWithSql { sql ->
      if ("v_llm_request`" in sql) throw BigQueryException(500, "boom")
      null
    }

    viewsPlugin.beforeRun(invocationContext)
    viewsPlugin.close()
    clearInvocations(mockBigQuery)

    viewsPlugin.beforeRun(invocationContext)
    viewsPlugin.close()

    verifyViewQueries(count = 0)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun setupLeftRunningByAClose_keepsTheNextPipelinesSetupWaiting(): Unit = runBlocking {
    val lookups = AtomicInteger()
    val releaseFirstLookup = CountDownLatch(1)
    whenever(mockBigQuery.getTable(any<TableId>())).thenAnswer {
      if (lookups.incrementAndGet() == 1) releaseFirstLookup.await()
      mockTable
    }
    val writer = RecordingRowWriter()
    val quickCloseConfig = config.copy(shutdownTimeout = Duration.ofMillis(100))
    val testPlugin = newPlugin(quickCloseConfig, writer, ioContext = Dispatchers.IO)
    try {
      testPlugin.beforeRun(invocationContext)
      eventually { lookups.get() == 1 }
      // The close gives up on the setup, which keeps the setup lock while its lookup blocks.
      testPlugin.close()
      testPlugin.beforeRun(invocationContext)

      // The setup of the new pipeline waits for that lock, and so does its row.
      assertNull(withTimeoutOrNull(200.milliseconds) { testPlugin.flush() })
      assertEquals(1, lookups.get())
    } finally {
      releaseFirstLookup.countDown()
    }

    assertEquals(1, capturedRows(testPlugin, writer).size)
    assertEquals(mapOf(BatchProcessor.SHUTDOWN_TIMEOUT to 1L), testPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun setupAttempt_afterACloseGaveUpOnItsWriter_makesNoCall(): Unit = runBlocking {
    val callbackThread = Thread.currentThread()
    val attemptIsNext = CountDownLatch(1)
    val releaseAttempt = CountDownLatch(1)
    // On this clock the retry interval is always over; a writer reads it right before an attempt.
    val clock =
      object : TimeSource {
        override fun markNow(): TimeMark =
          object : TimeMark {
            override fun elapsedNow(): KotlinDuration {
              if (Thread.currentThread() !== callbackThread) {
                attemptIsNext.countDown()
                releaseAttempt.await()
              }
              return 11.seconds
            }
          }
      }
    val quickCloseConfig = config.copy(shutdownTimeout = Duration.ofMillis(100))
    val testPlugin = newPlugin(quickCloseConfig, timeSource = clock, ioContext = Dispatchers.IO)
    whenever(mockBigQuery.getTable(any<TableId>())).thenThrow(BigQueryException(503, "unavailable"))
    // Only an attempt that follows a failed one reads the clock.
    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }

    testPlugin.beforeRun(invocationContext)
    try {
      eventually { attemptIsNext.count == 0L }
      // The close gives up on the writer, which holds the setup lock but has made no call yet.
      testPlugin.close()
    } finally {
      releaseAttempt.countDown()
    }
    // The next writer's attempt waits for the setup lock, so it comes after the cancelled one.
    testPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { testPlugin.flush() }

    // The first attempt and the last one; the writer that the close gave up on made none.
    verify(mockBigQuery, times(2)).getTable(any<TableId>())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeRun_jobOfTheIoContextCancelled_stillWritesTheRowAndCreatesTheViews(): Unit =
    runBlocking {
      val callerJob = Job()
      val writer = RecordingRowWriter()
      val viewsConfig = config.copy(createViews = true)
      val testPlugin =
        newPlugin(viewsConfig, writer, ioContext = Dispatchers.Unconfined + callerJob)
      callerJob.cancel()

      testPlugin.beforeRun(invocationContext)

      // The writer and the view creation run in jobs of their own, which the cancelled one spares.
      assertEquals(1, capturedRows(testPlugin, writer).size)
      assertEquals(emptyMap(), testPlugin.getDropStats().nonZero())
      verifyViewQueries(count = 23)
    }

  @Test
  fun shortCircuitedModelCall_closesTheAgentAndInvocationSpans(): Unit = runBlocking {
    val cached = BeforeModelCallback { _, _ ->
      CallbackChoice.Break(modelResponse(modelText("hit")))
    }
    val agent =
      LlmAgent(
        name = "test_agent",
        model = ScriptedModel("model"),
        beforeModelCallbacks = listOf(cached),
      )

    InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
    }

    val rows = capturedRows()
    assertCompletionsCloseTheirStartingSpans(rows)
    assertEquals(rows.ofType("AGENT_STARTING")["span_id"], rows.ofType("AGENT_RESPONSE")["span_id"])
  }

  @Test
  fun longRunningToolCall_closesTheAgentAndInvocationSpans(): Unit = runBlocking {
    val startJob = FunctionCall(name = "start_job", id = "call-lr")
    val agent =
      LlmAgent(
        name = "test_agent",
        model =
          ScriptedModel(
            "model",
            modelResponse(Content(role = "model", parts = listOf(Part(functionCall = startJob)))),
          ),
        tools = listOf(DummyTool("start_job", isLongRunning = true) { _, _ -> Unit }),
      )

    InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
    }

    assertCompletionsCloseTheirStartingSpans(capturedRows())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModelWithoutAfterModel_parentsTheNextRequestOnTheAgent(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)

    plugin.beforeAgent(callbackContext)
    plugin.beforeModel(callbackContext, LlmRequest())
    plugin.beforeModel(callbackContext, LlmRequest())

    val rows = capturedRows()
    val agentSpan = rows.ofType("AGENT_STARTING")["span_id"]
    assertEquals(
      listOf(agentSpan, agentSpan),
      rows.filter { it["event_type"] == "LLM_REQUEST" }.map { it["parent_span_id"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModel_logsTheModelConfigLabelsAndTools(): Unit = runBlocking {
    val weather =
      FunctionDeclaration(
        name = "get_weather",
        description = "Looks up the weather.",
        parameters =
          AdkSchema(
            type = Type.OBJECT,
            properties = mapOf("city" to AdkSchema(type = Type.STRING)),
            required = listOf("city"),
          ),
      )
    val time = FunctionDeclaration(name = "get_time", description = "")
    val request =
      LlmRequest(
        model = ScriptedModel("fake-model"),
        config =
          GenerateContentConfig(
            tools = listOf(Tool(functionDeclarations = listOf(weather, time))),
            labels = mapOf("team" to "search"),
            temperature = 0.5f,
            seed = 7,
            responseLogprobs = true,
          ),
      )

    plugin.beforeModel(CallbackContext(invocationContext = invocationContext), request)

    val attributes = attributesOf(capturedRows().single())
    assertEquals("fake-model", attributes.get("model").asText())
    val llmConfig = attributes.get("llm_config")
    assertEquals(0.5, llmConfig.get("temperature").asDouble())
    assertEquals(7, llmConfig.get("seed").asInt())
    assertTrue(llmConfig.get("response_logprobs").asBoolean())
    assertFalse(llmConfig.has("top_p"))
    assertEquals("search", attributes.at("/labels/team").asText())
    assertEquals(
      listOf(
        mapOf(
          "name" to "get_weather",
          "description" to "Looks up the weather.",
          "parameters" to
            mapOf(
              "type" to "OBJECT",
              "properties" to mapOf("city" to mapOf("type" to "STRING")),
              "required" to listOf("city"),
            ),
        ),
        mapOf("name" to "get_time"),
      ),
      JsonFormatter.toKotlinObject(attributes.get("tools")),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModel_toolParametersThatDoNotSerialize_areLeftOff(): Unit = runBlocking {
    val tool =
      FunctionDeclaration(
        name = "lookup",
        description = "Looks something up.",
        parameters = AdkSchema(type = Type.STRING, default = Any()),
      )
    val request =
      LlmRequest(
        config = GenerateContentConfig(tools = listOf(Tool(functionDeclarations = listOf(tool))))
      )

    plugin.beforeModel(CallbackContext(invocationContext = invocationContext), request)

    val attributes = attributesOf(capturedRows().single())
    assertEquals(
      listOf(mapOf("name" to "lookup", "description" to "Looks something up.")),
      JsonFormatter.toKotlinObject(attributes.get("tools")),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModel_withoutAModelNameOrFunctionDeclarations_logsNeither(): Unit = runBlocking {
    val request =
      LlmRequest(model = ScriptedModel(""), config = GenerateContentConfig(tools = listOf(Tool())))

    plugin.beforeModel(CallbackContext(invocationContext = invocationContext), request)

    val attributes = attributesOf(capturedRows().single())
    assertFalse(attributes.has("model"))
    assertFalse(attributes.has("tools"))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_logsUsageFinishReasonCacheAndError(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val cache =
      CacheMetadata(
        fingerprint = "abc123",
        contentsCount = 2,
        cacheName = "cachedContents/42",
        expireTime = 1_700_000_060_000,
        invocationsUsed = 1,
        createdAt = 1_700_000_000_000,
      )
    val response =
      LlmResponse(
        content = modelText("Partial answer"),
        usageMetadata =
          UsageMetadata(
            promptTokenCount = 10,
            candidatesTokenCount = 20,
            totalTokenCount = 38,
            thoughtsTokenCount = 5,
            toolUsePromptTokenCount = 3,
            cachedContentTokenCount = 8,
            trafficType = "ON_DEMAND",
          ),
        finishReason = FinishReason.MAX_TOKENS,
        errorMessage = "Output was cut off",
        modelVersion = "fake-model-001",
        cacheMetadata = cache,
      )

    plugin.beforeModel(callbackContext, LlmRequest())
    plugin.afterModel(callbackContext, response)

    val row = capturedRows().ofType("LLM_RESPONSE")
    assertEquals("OK", row["status"])
    assertEquals("Output was cut off", row["error_message"])
    assertNotNull(row["latency_ms"])
    val attributes = attributesOf(row)
    assertEquals(
      mapOf(
        "prompt_token_count" to 10,
        "candidates_token_count" to 20,
        "total_token_count" to 38,
        "cached_content_token_count" to 8,
        "thoughts_token_count" to 5,
        "tool_use_prompt_token_count" to 3,
        "traffic_type" to "ON_DEMAND",
      ),
      JsonFormatter.toKotlinObject(attributes.get("usage_metadata")),
    )
    assertEquals("MAX_TOKENS", attributes.get("finish_reason").asText())
    assertEquals("fake-model-001", attributes.get("model_version").asText())
    assertEquals("explicit", attributes.get("cache_type").asText())
    assertEquals(
      mapOf(
        "cache_name" to "cachedContents/42",
        "expire_time" to 1_700_000_060.0,
        "fingerprint" to "abc123",
        "invocations_used" to 1,
        "contents_count" to 2,
        "created_at" to 1_700_000_000.0,
      ),
      JsonFormatter.toKotlinObject(attributes.get("cache_metadata")),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_cacheType_followsTheCachedTokenCount(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val fingerprintOnly = CacheMetadata(fingerprint = "abc123", contentsCount = 2)

    plugin.afterModel(callbackContext, LlmResponse())
    plugin.afterModel(
      callbackContext,
      LlmResponse(
        usageMetadata = UsageMetadata(cachedContentTokenCount = 0),
        cacheMetadata = fingerprintOnly,
      ),
    )
    plugin.afterModel(
      callbackContext,
      LlmResponse(usageMetadata = UsageMetadata(cachedContentTokenCount = 4)),
    )

    assertEquals(
      listOf("none", "none", "implicit"),
      capturedRows().map { attributesOf(it).get("cache_type").asText() },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_streamedResponse_logsEachChunkAndTimesTheFirstToken(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)

    plugin.beforeModel(callbackContext, LlmRequest())
    plugin.afterModel(callbackContext, LlmResponse(content = modelText("Hel"), partial = true))
    delay(50)
    plugin.afterModel(callbackContext, LlmResponse(content = modelText("Hello")))

    val responses = capturedRows().filter { it["event_type"] == "LLM_RESPONSE" }
    assertEquals(2, responses.size)
    val latency = JsonFormatter.mapper.readTree(responses.last()["latency_ms"] as String)
    val firstTokenMs = latency.get("time_to_first_token_ms").asLong()
    assertTrue(latency.get("total_ms").asLong() - firstTokenMs >= 40)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_partialChunk_logsAResponseAndKeepsTheRequestSpanOpen(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val chunk =
      LlmResponse(
        content = modelText("Hel"),
        usageMetadata = UsageMetadata(promptTokenCount = 10, totalTokenCount = 12),
        partial = true,
        modelVersion = "fake-model-001",
        errorMessage = "not final yet",
        finishReason = FinishReason.STOP,
      )

    plugin.beforeModel(callbackContext, LlmRequest())
    plugin.afterModel(callbackContext, chunk)
    plugin.afterModel(
      callbackContext,
      LlmResponse(content = modelText("Hello"), finishReason = FinishReason.STOP),
    )

    val rows = capturedRows()
    val requestSpan = rows.ofType("LLM_REQUEST")["span_id"]
    val responses = rows.filter { it["event_type"] == "LLM_RESPONSE" }
    assertEquals(2, responses.size)
    val (chunkRow, finalRow) = responses
    assertEquals(requestSpan, chunkRow["span_id"])
    assertNull(chunkRow["error_message"])
    val chunkLatency = JsonFormatter.mapper.readTree(chunkRow["latency_ms"] as String)
    assertTrue(chunkLatency.has("total_ms"))
    assertTrue(chunkLatency.has("time_to_first_token_ms"))
    val chunkAttributes = attributesOf(chunkRow)
    assertEquals(12, chunkAttributes.at("/usage_metadata/total_token_count").asInt())
    assertEquals("fake-model-001", chunkAttributes.get("model_version").asText())
    assertFalse(chunkAttributes.has("finish_reason"))
    assertFalse(chunkAttributes.has("cache_type"))
    assertEquals("text: 'Hel'", contentOf(chunkRow).get("response").asText())
    assertEquals(requestSpan, finalRow["span_id"])
    val finalAttributes = attributesOf(finalRow)
    assertEquals("STOP", finalAttributes.get("finish_reason").asText())
    assertEquals("none", finalAttributes.get("cache_type").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeTool_logsTheToolOrigin(): Unit = runBlocking {
    val localTool =
      object : FunctionTool("local_tool", "A local tool.") {
        override fun declaration(): FunctionDeclaration? = null

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any = Unit
      }
    // No MCP case: McpTool is final and only core can construct it.
    val tools =
      listOf(
        localTool,
        AgentTool(DummyAgent("helper")),
        DummyTool("transfer_to_agent"),
        DummyTool("other_tool"),
      )

    for ((index, tool) in tools.withIndex()) {
      val toolContext =
        ToolContext(invocationContext = invocationContext, functionCallId = "call-$index")
      plugin.beforeTool(toolContext, tool, emptyMap())
    }

    assertEquals(
      listOf("LOCAL", "SUB_AGENT", "TRANSFER_AGENT", "UNKNOWN"),
      capturedRows().map { contentOf(it).get("tool_origin").asText() },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun toolEvents_giveTheFormatterRedactedAndBoundedPlainValues(): Unit = runBlocking {
    val formatted = mutableMapOf<String, Any>()
    val formattingConfig =
      config.copy(
        maxContentLength = 32,
        contentFormatter = { content, eventType ->
          formatted[eventType] = content
          content
        },
      )
    val formattingPlugin = newPlugin(formattingConfig)
    val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "call-1")
    val args = mapOf<String, Any?>("api_key" to "secret", "query" to "q".repeat(100))

    formattingPlugin.beforeTool(toolContext, DummyTool("search"), args)
    formattingPlugin.afterTool(toolContext, DummyTool("search"), args, mapOf("hits" to 3))

    val startingArgs = (formatted.getValue("TOOL_STARTING") as Map<*, *>)["args"] as Map<*, *>
    assertEquals("[REDACTED]", startingArgs["api_key"])
    assertEquals(32, (startingArgs["query"] as String).length)
    assertEquals(true, capturedRows(formattingPlugin).ofType("TOOL_STARTING")["is_truncated"])
    assertEquals(mapOf("hits" to 3), (formatted.getValue("TOOL_COMPLETED") as Map<*, *>)["result"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun everyRow_carriesTheRootAgentSessionAndCustomTags(): Unit = runBlocking {
    val taggedPlugin = newPlugin(config.copy(customTags = mapOf("env" to "test")))
    val subAgentContext = testInvocationContext(agent = DummyAgent("sub_agent"))

    taggedPlugin.beforeRun(invocationContext)
    taggedPlugin.beforeAgent(CallbackContext(invocationContext = subAgentContext))

    val rows = capturedRows(taggedPlugin)
    assertEquals(2, rows.size)
    for (row in rows) {
      val attributes = attributesOf(row)
      assertEquals("test_agent", attributes.get("root_agent_name").asText())
      assertEquals("test_session_id", attributes.at("/session_metadata/session_id").asText())
      assertEquals("test", attributes.at("/custom_tags/env").asText())
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun resumedRun_closesTheInvocationSpanOnASubAgentBranch(): Unit = runBlocking {
    val resumedContext =
      invocationContext.copy(agent = DummyAgent("sub"), branch = "test_agent.sub")

    plugin.onUserMessage(invocationContext, userText("approve"))
    plugin.beforeRun(resumedContext)
    plugin.afterRun(resumedContext)

    val rows = capturedRows()
    val completed = rows.ofType("INVOCATION_COMPLETED")
    assertEquals(rows.ofType("INVOCATION_STARTING")["span_id"], completed["span_id"])
    assertNotNull(completed["latency_ms"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun hitlCompletions_logNoPairKeys(): Unit = runBlocking {
    val confirmation =
      FunctionResponse(
        name = "adk_request_confirmation",
        id = "c1",
        response = mapOf("confirmed" to true),
      )
    val message = Content(role = "user", parts = listOf(Part(functionResponse = confirmation)))

    plugin.onUserMessage(invocationContext, message)
    plugin.onEvent(invocationContext, Event(author = "user", content = message))

    val completions =
      capturedRows().filter { it["event_type"] == "HITL_CONFIRMATION_REQUEST_COMPLETED" }
    assertEquals(2, completions.size)
    for (row in completions) {
      assertFalse(attributesOf(row).get(BigQuerySchema.ADK_ATTRIBUTE_KEY).has("pause_kind"))
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeRun_whenCreateThrows409_refetchesUpgradesAndCreatesViews(): Unit = runBlocking {
    stubViewQueries { null }
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    val outdatedFields = BigQuerySchema.getEventsSchema().fields.filter { it.name != "event_id" }
    val tableBuilder = mock<Table.Builder>()
    whenever(mockTable.getDefinition<StandardTableDefinition>())
      .thenReturn(StandardTableDefinition.of(Schema.of(outdatedFields)))
    whenever(mockTable.toBuilder()).thenReturn(tableBuilder)
    whenever(tableBuilder.setDefinition(any())).thenReturn(tableBuilder)
    whenever(tableBuilder.setLabels(any())).thenReturn(tableBuilder)
    whenever(tableBuilder.build()).thenReturn(mock<Table>())
    whenever(mockBigQuery.getTable(tableId)).thenReturn(null, mockTable)
    whenever(mockBigQuery.create(any<TableInfo>()))
      .thenThrow(BigQueryException(409, "Already Exists"))

    val viewsPlugin = newPlugin(config.copy(createViews = true, autoSchemaUpgrade = true))

    viewsPlugin.beforeRun(invocationContext)

    assertEquals(1, capturedRows(viewsPlugin).size)
    verify(mockBigQuery, times(2)).getTable(tableId)
    verify(mockBigQuery).update(any<TableInfo>())
    verifyViewQueries(count = 23)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun config_eventAllowlistAndDenylist_filterLoggedEvents(): Unit = runBlocking {
    val filteredPlugin =
      newPlugin(
        config.copy(
          eventAllowlist = setOf("INVOCATION_STARTING", "INVOCATION_COMPLETED"),
          eventDenylist = setOf("INVOCATION_COMPLETED"),
        )
      )

    filteredPlugin.beforeRun(invocationContext)
    filteredPlugin.beforeAgent(CallbackContext(invocationContext = invocationContext))
    filteredPlugin.afterRun(invocationContext)

    assertEquals(
      listOf<Any?>("INVOCATION_STARTING"),
      capturedRows(filteredPlugin).map { it["event_type"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun config_logMultiModalContentAndSessionMetadataFalse_omitsBoth(): Unit = runBlocking {
    val minimalPlugin =
      newPlugin(config.copy(logMultiModalContent = false, logSessionMetadata = false))

    minimalPlugin.onUserMessage(invocationContext, userText("Hello"))

    val row = capturedRows(minimalPlugin).single()
    assertEquals(emptyList<Any>(), row["content_parts"])
    assertFalse(attributesOf(row).has("session_metadata"))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun config_customClusteringAndAutoSchemaUpgradeFalse_areRespected(): Unit = runBlocking {
    val tableId = TableId.of("test-project", "test-dataset", "test-table")
    whenever(mockBigQuery.getTable(tableId)).thenReturn(null)
    val customClusterPlugin = newPlugin(config.copy(clusteringFields = listOf("event_type")))

    customClusterPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { customClusterPlugin.flush() }

    verify(mockBigQuery)
      .create(
        check<TableInfo> { tableInfo ->
          val definition = tableInfo.getDefinition<StandardTableDefinition>()
          assertEquals(listOf("event_type"), definition.clustering?.fields)
        }
      )

    clearInvocations(mockBigQuery)
    val outdatedFields = BigQuerySchema.getEventsSchema().fields.filter { it.name != "event_id" }
    whenever(mockTable.getDefinition<StandardTableDefinition>())
      .thenReturn(StandardTableDefinition.of(Schema.of(outdatedFields)))
    whenever(mockBigQuery.getTable(tableId)).thenReturn(mockTable)
    val noUpgradeWriter = RecordingRowWriter()
    val noUpgradePlugin = newPlugin(config.copy(autoSchemaUpgrade = false), noUpgradeWriter)

    noUpgradePlugin.beforeRun(invocationContext)

    assertEquals(1, capturedRows(noUpgradePlugin, noUpgradeWriter).size)
    verify(mockBigQuery, never()).update(any<TableInfo>())
  }

  @Test
  fun afterRun_flushOnRunEnd_waitsForTheRowsToBeWritten(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val gatedPlugin = newPlugin(writer = writer)

    val run = launch { gatedPlugin.afterRun(invocationContext) }
    eventually { writer.rows.isNotEmpty() }
    assertFalse(run.isCompleted)
    gate.complete(Unit)

    withTimeout(5.seconds) { run.join() }
    assertEquals(listOf<Any?>("INVOCATION_COMPLETED"), writer.rows.map { it["event_type"] })
  }

  @Test
  fun afterRun_flushOnRunEndFalse_returnsWithoutWaitingForTheWrite(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val noFlushPlugin = newPlugin(config.copy(flushOnRunEnd = false), writer)

    withTimeout(5.seconds) { noFlushPlugin.afterRun(invocationContext) }

    // The writer has the row, and the gate still holds its write.
    assertEquals(listOf<Any?>("INVOCATION_COMPLETED"), writer.rows.map { it["event_type"] })
    gate.complete(Unit)
    withTimeout(5.seconds) { noFlushPlugin.flush() }
  }

  @Test
  fun onRunError_flushOnRunEnd_waitsForTheRowsToBeWritten(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val gatedPlugin = newPlugin(writer = writer)

    val run = launch { gatedPlugin.onRunError(invocationContext, IllegalStateException("failed")) }
    eventually { writer.rows.isNotEmpty() }
    assertFalse(run.isCompleted)
    gate.complete(Unit)

    withTimeout(5.seconds) { run.join() }
    assertEquals(listOf<Any?>("INVOCATION_ERROR"), writer.rows.map { it["event_type"] })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterRun_queueFull_takesASlotKeptForRowsThatCloseAnInvocation(): Unit = runBlocking {
    val writer = RecordingRowWriter()
    // 2 of the 3 slots are kept for rows that close an invocation; rows wait for the run-end flush.
    val queueingConfig =
      config.copy(queueMaxSize = 3, batchSize = 100, batchFlushInterval = Duration.ofMinutes(1))
    val queueingPlugin = newPlugin(queueingConfig, writer)

    queueingPlugin.beforeRun(invocationContext)
    queueingPlugin.beforeAgent(CallbackContext(invocationContext = invocationContext))
    withTimeout(5.seconds) { queueingPlugin.afterRun(invocationContext) }

    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "INVOCATION_COMPLETED"),
      writer.rows.map { it["event_type"] },
    )
    assertEquals(mapOf(BatchProcessor.QUEUE_FULL to 1L), queueingPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onRunError_queueFull_takesASlotKeptForRowsThatCloseAnInvocation(): Unit = runBlocking {
    val writer = RecordingRowWriter()
    // 2 of the 3 slots are kept for rows that close an invocation; rows wait for the run-end flush.
    val queueingConfig =
      config.copy(queueMaxSize = 3, batchSize = 100, batchFlushInterval = Duration.ofMinutes(1))
    val queueingPlugin = newPlugin(queueingConfig, writer)

    queueingPlugin.beforeRun(invocationContext)
    queueingPlugin.beforeAgent(CallbackContext(invocationContext = invocationContext))
    withTimeout(5.seconds) {
      queueingPlugin.onRunError(invocationContext, IllegalStateException("failed"))
    }

    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "INVOCATION_ERROR"),
      writer.rows.map { it["event_type"] },
    )
    assertEquals(mapOf(BatchProcessor.QUEUE_FULL to 1L), queueingPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_writesTheQueuedRows_andTheNextRowStartsANewWriter(): Unit = runBlocking {
    val writers = listOf(RecordingRowWriter(), RecordingRowWriter())
    var created = 0
    // A batch that never fills and a long interval keep the rows queued until close.
    val batchingConfig = config.copy(batchSize = 100, batchFlushInterval = Duration.ofMinutes(1))
    val batchingPlugin = newPlugin(batchingConfig, createRowWriter = { writers[created++] })
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    batchingPlugin.beforeRun(invocationContext)
    batchingPlugin.beforeAgent(callbackContext)
    assertTrue(writers[0].rows.isEmpty())

    batchingPlugin.close()
    batchingPlugin.close()

    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "AGENT_STARTING"),
      writers[0].rows.map { it["event_type"] },
    )
    assertEquals(1, writers[0].closeCount.get())
    // Like Python ADK, a row logged after close starts a new writer.
    batchingPlugin.afterAgent(callbackContext)
    withTimeout(5.seconds) { batchingPlugin.flush() }
    assertEquals(listOf<Any?>("AGENT_COMPLETED"), writers[1].rows.map { it["event_type"] })
    assertEquals(emptyMap(), batchingPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_rowLoggedWhileItRuns_isDroppedAsCancelled(): Unit = runBlocking {
    val closeBlocker = CountDownLatch(1)
    val writer = RecordingRowWriter(closeBlocker = closeBlocker)
    val closingPlugin = newPlugin(writer = writer)
    closingPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { closingPlugin.flush() }
    val closing = thread { closingPlugin.close() }
    eventually { writer.closeCount.get() == 1 }

    closingPlugin.beforeRun(invocationContext)
    closeBlocker.countDown()
    eventually { !closing.isAlive }

    assertEquals(1, writer.rows.size)
    assertEquals(
      mapOf(BatchProcessor.SHUTDOWN_CANCELLED to 1L),
      closingPlugin.getDropStats().nonZero(),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_writerThatBlocksOnClose_returnsWithinTheShutdownTimeout(): Unit = runBlocking {
    val closeBlocker = CountDownLatch(1)
    val writer = RecordingRowWriter(closeBlocker = closeBlocker)
    val blockingPlugin = newPlugin(config.copy(shutdownTimeout = Duration.ofMillis(200)), writer)
    blockingPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { blockingPlugin.flush() }

    val closing = thread { blockingPlugin.close() }

    // close() stops waiting for the writer after the shutdown timeout.
    eventually { !closing.isAlive }
    eventually { writer.closeCount.get() == 1 }
    closeBlocker.countDown()
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_whenCloseExecutorRejects_doesNotThrow(): Unit = runBlocking {
    val rejecting = Executors.newSingleThreadExecutor().apply { shutdown() }
    val writer = RecordingRowWriter()
    // Built directly, since no other test replaces the executor that closes the writer.
    val rejectedPlugin =
      BigQueryAgentAnalyticsPlugin(
          config,
          mockBigQuery,
          Dispatchers.Unconfined,
          TimeSource.Monotonic,
          createRowWriter = { writer },
          closeExecutor = rejecting,
        )
        .also { plugins += it }
    rejectedPlugin.beforeRun(invocationContext)

    val logs = logRecordsDuring { rejectedPlugin.close() }

    // The close still writes the row; only the writer stays open.
    assertEquals(1, writer.rows.size)
    assertEquals(0, writer.closeCount.get())
    assertTrue(logs.any { it.level == Level.WARNING })
    assertEquals(emptyMap(), rejectedPlugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun flush_whileCloseWaitsForAWrite_waitsForTheRowsToBeWritten(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val closingPlugin = newPlugin(writer = writer)
    closingPlugin.beforeRun(invocationContext)
    eventually { writer.rows.isNotEmpty() }
    val closing = thread { closingPlugin.close() }
    awaitCloseStarted(closingPlugin)

    val flush = launch { closingPlugin.flush() }
    // The flush runs on this event loop until it waits for the gated write.
    yield()
    assertFalse(flush.isCompleted)
    gate.complete(Unit)

    withTimeout(5.seconds) { flush.join() }
    eventually { !closing.isAlive }
    assertEquals(
      mapOf(BatchProcessor.SHUTDOWN_CANCELLED to 1L),
      closingPlugin.getDropStats().nonZero(),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun close_whileAnotherCloseWaitsForAWrite_waitsAndClosesTheWriterOnce(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val closingPlugin = newPlugin(writer = writer)
    closingPlugin.beforeRun(invocationContext)
    eventually { writer.rows.isNotEmpty() }
    val first = thread { closingPlugin.close() }
    val second: Thread
    try {
      awaitCloseStarted(closingPlugin)
      // Such as the JVM shutdown hook racing the app's own close.
      second = thread { closingPlugin.close() }
      eventually { second.state == Thread.State.BLOCKED }
      assertEquals(0, writer.closeCount.get())
    } finally {
      gate.complete(Unit)
    }

    eventually { !first.isAlive && !second.isAlive }
    assertEquals(1, writer.closeCount.get())
    assertEquals(0L, closingPlugin.getDropStats().getValue(BatchProcessor.SHUTDOWN_TIMEOUT))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun closeOpenPlugins_closesEachPluginOnceAndInParallel(): Unit = runBlocking {
    val closeBlocker = CountDownLatch(1)
    val writers = List(2) { RecordingRowWriter(closeBlocker = closeBlocker) }
    // Rows stay queued until close, and each close outlasts `eventually` if the closes run in turn.
    val batchingConfig =
      config.copy(
        batchSize = 100,
        batchFlushInterval = Duration.ofMinutes(1),
        shutdownTimeout = Duration.ofMinutes(1),
      )
    for (writer in writers) newPlugin(batchingConfig, writer).beforeRun(invocationContext)

    val closing = thread { BigQueryAgentAnalyticsPlugin.closeOpenPlugins() }
    try {
      // Each writer's close waits on the blocker, so both start only if the closes run in parallel.
      eventually { writers.all { it.closeCount.get() == 1 } }
    } finally {
      closeBlocker.countDown()
    }
    eventually { !closing.isAlive }
    BigQueryAgentAnalyticsPlugin.closeOpenPlugins()

    assertEquals(listOf(1, 1), writers.map { it.rows.size })
    assertEquals(listOf(1, 1), writers.map { it.closeCount.get() })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterRun_executorShutDownAfterStartup_dropsTheRowWithoutHanging(): Unit = runBlocking {
    val executor = Executors.newSingleThreadExecutor()
    val writer = RecordingRowWriter()
    val executorPlugin = newPlugin(writer = writer, ioContext = executor.asCoroutineDispatcher())
    executorPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { executorPlugin.flush() }
    executor.shutdown()
    eventually { executor.isTerminated }

    withTimeout(5.seconds) { executorPlugin.afterRun(invocationContext) }

    assertEquals(1, writer.rows.size)
    assertEquals(
      mapOf(BatchProcessor.UNEXPECTED_ERROR to 1L),
      executorPlugin.getDropStats().nonZero(),
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun rows_areWrittenWithTheCredentialsOfTheBigQueryClient(): Unit = runBlocking {
    val bigQueryOptions = mock<BigQueryOptions> { on { scopedCredentials } doReturn mock() }
    mockBigQuery.stub { on { options } doReturn bigQueryOptions }
    val clientCredentials = bigQueryOptions.scopedCredentials
    var writerCredentials: Any? = null
    val credentialsPlugin =
      newPlugin(
        createRowWriter = { credentials ->
          writerCredentials = credentials
          rowWriter
        }
      )

    credentialsPlugin.beforeRun(invocationContext)

    assertSame(clientCredentials, writerCredentials)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun getDropStats_keepsItsCountsAcrossAClose(): Unit = runBlocking {
    val writer = RecordingRowWriter(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE))
    val restartingPlugin = newPlugin(writer = writer)
    restartingPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { restartingPlugin.flush() }
    restartingPlugin.close()

    restartingPlugin.beforeRun(invocationContext)
    withTimeout(5.seconds) { restartingPlugin.flush() }

    assertEquals(2, writer.rows.size)
    assertEquals(
      mapOf(BatchProcessor.NON_RETRYABLE to 1L),
      restartingPlugin.getDropStats().nonZero(),
    )
  }

  @Test
  fun getDropStats_listsEveryReasonBeforeAnyDrop() {
    val reasons =
      listOf(
        "non_retryable",
        "not_found",
        "permission_denied",
        "queue_full",
        "retry_exhausted",
        "row_too_large",
        "setup_unavailable",
        "shutdown_cancelled",
        "shutdown_timeout",
        "unexpected_error",
      )

    assertEquals(reasons.associateWith { 0L }, plugin.getDropStats())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun getDropStats_tableCannotBeCreated_countsTheRowsAsSetupUnavailable(): Unit = runBlocking {
    whenever(mockBigQuery.getTable(any<TableId>())).thenThrow(BigQueryException(503, "unavailable"))

    plugin.beforeRun(invocationContext)
    plugin.afterRun(invocationContext)

    assertTrue(capturedRows().isEmpty())
    assertEquals(mapOf("setup_unavailable" to 2L), plugin.getDropStats().nonZero())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun logEvent_stampsTheRowWithTheCurrentInstant(): Unit = runBlocking {
    val before = Instant.now()
    plugin.beforeRun(invocationContext)
    val after = Instant.now()

    val timestamp = assertIs<Instant>(capturedRows().single()["timestamp"])
    assertTrue(timestamp in before..after)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun gcsOffload_writesGcsReferenceObjectRefAndReusesOffloaderAfterClose(): Unit = runBlocking {
    val unscopedCredentials = mock<Credentials>()
    val bqOptions = mock<BigQueryOptions> { on { credentials } doReturn unscopedCredentials }
    mockBigQuery.stub { on { options } doReturn bqOptions }
    val seenCredentials = mutableListOf<Credentials?>()
    val offloaders = mutableListOf<TestOffloader>()
    val offloadConfig = config.copy(gcsBucketName = "my-bucket", connectionId = "us.conn")
    val offloadPlugin =
      newPlugin(
        offloadConfig,
        createOffloader = { creds ->
          seenCredentials += creds
          TestOffloader().also { offloaders += it }
        },
      )
    val imageMessage =
      Content(
        role = "user",
        parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, 3)))),
      )

    offloadPlugin.onUserMessage(invocationContext, imageMessage)
    val firstRow = capturedRows(offloadPlugin).single()
    @Suppress("UNCHECKED_CAST")
    val firstPart = (firstRow["content_parts"] as List<Map<String, Any?>>).single()
    val uploadedPath = offloaders.single().paths.single()
    assertTrue("${firstRow["trace_id"]}/${firstRow["span_id"]}_" in uploadedPath)
    val expectedUri = "gs://my-bucket/$uploadedPath"
    assertEquals("GCS_REFERENCE", firstPart["storage_mode"])
    assertEquals(expectedUri, firstPart["uri"])
    assertEquals("[MEDIA OFFLOADED]", firstPart["text"])
    assertEquals(
      mapOf(
        "uri" to expectedUri,
        "version" to null,
        "authorizer" to "us.conn",
        "details" to """{"gcs_metadata":{"content_type":"image/png"}}""",
      ),
      firstPart["object_ref"],
    )
    assertSame(unscopedCredentials, seenCredentials.single())

    offloadPlugin.close()
    offloadPlugin.onUserMessage(invocationContext, imageMessage)
    val allRows = capturedRows(offloadPlugin)
    assertEquals(1, offloaders.size)
    @Suppress("UNCHECKED_CAST")
    val secondPart = (allRows.last()["content_parts"] as List<Map<String, Any?>>).single()
    assertEquals("GCS_REFERENCE", secondPart["storage_mode"])
    assertEquals("gs://my-bucket/${offloaders.single().paths[1]}", secondPart["uri"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun gcsOffload_whenLogMultiModalContentIsFalse_bypassesOffloaderAndWarns(): Unit = runBlocking {
    val quietLogs = logRecordsDuring {
      val unusedNoBucket =
        newPlugin(config.copy(gcsBucketName = null, logMultiModalContent = false))
      val unusedDisabled =
        newPlugin(
          config.copy(enabled = false, gcsBucketName = "my-bucket", logMultiModalContent = false)
        )
    }
    assertTrue(quietLogs.isEmpty())

    val created = AtomicInteger()
    val logs = logRecordsDuring {
      val bypassedPlugin =
        newPlugin(
          config.copy(gcsBucketName = "my-bucket", logMultiModalContent = false),
          createOffloader = {
            created.incrementAndGet()
            TestOffloader()
          },
        )
      val multiModal =
        Content(
          role = "user",
          parts =
            listOf(
              Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
              Part(text = "x".repeat(40_000)),
            ),
        )
      bypassedPlugin.onUserMessage(invocationContext, multiModal)
      val row = capturedRows(bypassedPlugin).single()
      assertEquals(emptyList<Any>(), row["content_parts"])
    }

    assertEquals(0, created.get())
    assertTrue(
      logs.any {
        "GCS offload disabled: logMultiModalContent is false" in SimpleFormatter().formatMessage(it)
      }
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun gcsOffload_defaultOffloaderFactory_createsGcsOffloaderWithClientCredentials(): Unit =
    runBlocking {
      val credentials =
        mock<Credentials> { on { universeDomain } doThrow IllegalStateException("offline") }
      val bqOptions = mock<BigQueryOptions> { on { this.credentials } doReturn credentials }
      mockBigQuery.stub { on { options } doReturn bqOptions }
      // Built directly, so that it keeps the default offloader factory.
      val defaultOffloadPlugin =
        BigQueryAgentAnalyticsPlugin(
            config.copy(gcsBucketName = "my-bucket"),
            mockBigQuery,
            Dispatchers.Unconfined,
            TimeSource.Monotonic,
            createRowWriter = { rowWriter },
          )
          .also { plugins += it }

      defaultOffloadPlugin.onUserMessage(
        invocationContext,
        Content(
          role = "user",
          parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))),
        ),
      )

      val row = capturedRows(defaultOffloadPlugin).single()
      val part = (row["content_parts"] as List<*>).single() as Map<*, *>
      assertEquals("[UPLOAD FAILED]", part["text"])
      verify(credentials).universeDomain
    }

  @Test
  @Suppress("CheckReturnValue")
  fun disabledPlugin_doesNotCreateBigQueryClientOrOffloader(): Unit = runBlocking {
    val disabledConfig =
      BigQueryLoggerConfig("p", "d", enabled = false, gcsBucketName = "my-bucket")
    val disabledPlugin =
      BigQueryAgentAnalyticsPlugin(
        disabledConfig,
        explicitBigQuery = null,
        ioContext = Dispatchers.Unconfined,
        timeSource = TimeSource.Monotonic,
        createRowWriter = { fail("disabled plugin created a row writer") },
        createOffloader = { fail("disabled plugin created an offloader") },
        createBigQuery = { fail("disabled plugin created a BigQuery client") },
      )

    disabledPlugin.use {
      it.beforeRun(invocationContext)
      it.onUserMessage(invocationContext, userText("hi"))
      it.onAgentError(CallbackContext(invocationContext = invocationContext), RuntimeException("x"))
      it.afterRun(invocationContext)
      assertEquals(emptyMap(), it.getDropStats().nonZero())
    }
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  @Suppress("CheckReturnValue")
  fun disabledPlugin_publicConstructorAndBuilder_areNoOps(): Unit = runBlocking {
    val disabledConfig =
      BigQueryLoggerConfig("p", "d", enabled = false, gcsBucketName = "my-bucket")
    val disabledPlugins =
      listOf(
        BigQueryAgentAnalyticsPlugin(disabledConfig),
        BigQueryAgentAnalyticsPlugin.builder().config(disabledConfig).bigQuery(null).build(),
      )

    for (disabled in disabledPlugins) {
      disabled.use {
        it.beforeRun(invocationContext)
        it.onUserMessage(invocationContext, userText("hi"))
        it.afterRun(invocationContext)
        assertEquals(emptyMap(), it.getDropStats().nonZero())
      }
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun enabledPlugin_withoutExplicitClient_createsOneClientFromTheConfig(): Unit = runBlocking {
    val enabledConfig = BigQueryLoggerConfig("p", "d")
    val createdFrom = mutableListOf<BigQueryLoggerConfig>()
    val offlineBigQuery = mock<BigQuery>()
    whenever(offlineBigQuery.getTable(any<TableId>())).thenThrow(BigQueryException(503, "offline"))

    BigQueryAgentAnalyticsPlugin(
        enabledConfig,
        explicitBigQuery = null,
        ioContext = Dispatchers.Unconfined,
        timeSource = TimeSource.Monotonic,
        createRowWriter = { rowWriter },
        createBigQuery = { config ->
          createdFrom += config
          offlineBigQuery
        },
      )
      .use {
        assertEquals(listOf(enabledConfig), createdFrom)
        it.beforeRun(invocationContext)
        withTimeout(5.seconds) { it.flush() }
        assertEquals(mapOf("setup_unavailable" to 1L), it.getDropStats().nonZero())
      }
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  @Suppress("CheckReturnValue")
  fun enabledPlugin_withExplicitClient_usesItWithoutCreatingAnother(): Unit = runBlocking {
    whenever(mockBigQuery.getTable(any<TableId>())).thenThrow(BigQueryException(503, "offline"))
    val explicitPlugins =
      listOf(
        BigQueryAgentAnalyticsPlugin(
          config,
          explicitBigQuery = mockBigQuery,
          ioContext = Dispatchers.Unconfined,
          timeSource = TimeSource.Monotonic,
          createRowWriter = { rowWriter },
          createBigQuery = { fail("explicit client was replaced") },
        ),
        BigQueryAgentAnalyticsPlugin.builder().config(config).bigQuery(mockBigQuery).build(),
      )

    for (explicit in explicitPlugins) {
      explicit.use {
        it.beforeRun(invocationContext)
        withTimeout(5.seconds) { it.flush() }
        assertEquals(mapOf("setup_unavailable" to 1L), it.getDropStats().nonZero())
      }
    }
    verify(mockBigQuery, times(2)).getTable(any<TableId>())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun enabledPlugin_withoutExplicitClient_passesCreatedClientCredentialsToOffloader(): Unit =
    runBlocking {
      val createdCredentials = mock<Credentials>()
      val createdOptions = mock<BigQueryOptions> { on { credentials } doReturn createdCredentials }
      val createdBigQuery = mock<BigQuery> { on { options } doReturn createdOptions }
      val offloaderCredentials = mutableListOf<Credentials?>()
      val offloadingPlugin =
        BigQueryAgentAnalyticsPlugin(
          config.copy(gcsBucketName = "my-bucket"),
          explicitBigQuery = null,
          ioContext = Dispatchers.Unconfined,
          timeSource = TimeSource.Monotonic,
          createRowWriter = { rowWriter },
          createOffloader = { credentials ->
            offloaderCredentials += credentials
            TestOffloader()
          },
          createBigQuery = { createdBigQuery },
        )
      val imageMessage =
        Content(
          role = "user",
          parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))),
        )

      offloadingPlugin.use { it.onUserMessage(invocationContext, imageMessage) }

      assertSame(createdCredentials, offloaderCredentials.single())
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onToolError_nullOrEmptyExceptionMessage_fallsBackToClassName(): Unit = runBlocking {
    class BrokenMessageException : RuntimeException() {
      override val message: String
        get() = throw IllegalStateException("broken getter")
    }
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")

    plugin.onRunError(invocationContext, NullPointerException())
    plugin.onModelError(callbackContext, LlmRequest(), NullPointerException())
    plugin.onToolError(toolContext, DummyTool("t"), emptyMap(), NullPointerException())
    plugin.onToolError(toolContext, DummyTool("t"), emptyMap(), IllegalArgumentException(""))
    plugin.onToolError(toolContext, DummyTool("t"), emptyMap(), BrokenMessageException())

    val rows = capturedRows()
    assertEquals("NullPointerException", rows.ofType("INVOCATION_ERROR")["error_message"])
    // Model errors keep the message as is, so a missing one stays null.
    assertNull(rows.ofType("LLM_ERROR")["error_message"])
    assertEquals(
      listOf("NullPointerException", "IllegalArgumentException", "BrokenMessageException"),
      rows.filter { it["event_type"] == "TOOL_ERROR" }.map { it["error_message"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun gcsOffload_withAPathPrefix_namesTheUploadedObjectsUnderIt(): Unit = runBlocking {
    val offloader = TestOffloader()
    val prefixedConfig =
      config.copy(gcsBucketName = "my-bucket", gcsPathPrefix = "/exports//agents/")
    val prefixedPlugin = newPlugin(prefixedConfig, createOffloader = { offloader })
    val imageMessage =
      Content(
        role = "user",
        parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))),
      )

    prefixedPlugin.onUserMessage(invocationContext, imageMessage)

    val row = capturedRows(prefixedPlugin).single()
    val objectName =
      Regex("exports/agents/\\d{4}-\\d{2}-\\d{2}/${row["trace_id"]}/${row["span_id"]}_.+")
    assertTrue(objectName.matches(offloader.paths.single()))
  }

  @Test
  @Suppress("CheckReturnValue")
  fun runsSharingAnInvocationId_eachCloseTheirOwnSpans(): Unit = runBlocking {
    val first = testInvocationContext(agent = DummyAgent("agent_a"), invocationId = "inv-shared")
    val second = testInvocationContext(agent = DummyAgent("agent_b"), invocationId = "inv-shared")

    plugin.beforeRun(first)
    plugin.beforeAgent(CallbackContext(invocationContext = first))
    plugin.beforeRun(second)
    plugin.beforeAgent(CallbackContext(invocationContext = second))
    plugin.afterAgent(CallbackContext(invocationContext = first))
    plugin.afterRun(first)
    plugin.afterAgent(CallbackContext(invocationContext = second))
    plugin.afterRun(second)

    val rowsByAgent = capturedRows().groupBy { it["agent"] }
    assertEquals(setOf<Any?>("agent_a", "agent_b"), rowsByAgent.keys)
    for (rows in rowsByAgent.values) assertCompletionsCloseTheirStartingSpans(rows)
    assertNotEquals(
      rowsByAgent.getValue("agent_a").first()["trace_id"],
      rowsByAgent.getValue("agent_b").first()["trace_id"],
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterTool_onAnotherContextOfItsRun_closesTheSpanOfItsCall(): Unit = runBlocking {
    // A context of the run that is no copy of the one it started with.
    val sibling = testInvocationContext(agent = mockAgent)
    val tool = DummyTool("my_tool")
    val startingContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
    val closingContext = ToolContext(invocationContext = sibling, functionCallId = "c1")
    plugin.beforeRun(invocationContext)
    plugin.beforeTool(startingContext, tool, emptyMap())

    plugin.afterTool(closingContext, tool, emptyMap(), emptyMap())

    val rows = capturedRows()
    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "TOOL_STARTING", "TOOL_COMPLETED"),
      rows.map { it["event_type"] },
    )
    assertClosesItsCall(starting = rows[1], closing = rows[2])
    assertEquals(rows[1]["trace_id"], rows[2]["trace_id"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun runResumingAPausedInvocation_startsItsOwnTrace(): Unit = runBlocking {
    val request = FunctionCall(name = "adk_request_confirmation", id = "c1")
    val pausing =
      Event(
        author = "test_agent",
        content = Content(role = "model", parts = listOf(Part(functionCall = request))),
        longRunningToolIds = setOf("c1"),
      )
    val pausedRun = testInvocationContext(agent = mockAgent, invocationId = "inv-resumed")
    val resumingRun = testInvocationContext(agent = mockAgent, invocationId = "inv-resumed")
    plugin.beforeRun(pausedRun)
    plugin.onEvent(pausedRun, pausing)
    plugin.afterRun(pausedRun)

    plugin.beforeRun(resumingRun)
    plugin.afterRun(resumingRun)

    val rows = capturedRows()
    assertEquals(
      listOf<Any?>(
        "INVOCATION_STARTING",
        "HITL_CONFIRMATION_REQUEST",
        "TOOL_PAUSED",
        "INVOCATION_COMPLETED",
        "INVOCATION_STARTING",
        "INVOCATION_COMPLETED",
      ),
      rows.map { it["event_type"] },
    )
    val traceIds = rows.map { it["trace_id"] }
    assertEquals(1, traceIds.take(4).toSet().size)
    assertEquals(1, traceIds.drop(4).toSet().size)
    assertNotEquals(traceIds.first(), traceIds.last())
  }

  @Test
  fun resumedInvocation_logsEachOfItsRunsUnderItsOwnTrace(): Unit = runBlocking {
    val startJob = FunctionCall(name = "start_job", id = "call-lr")
    val agent =
      LlmAgent(
        name = "test_agent",
        model =
          ScriptedModel(
            "model",
            modelResponse(Content(role = "model", parts = listOf(Part(functionCall = startJob)))),
            modelResponse(modelText("done")),
          ),
        tools = listOf(DummyTool("start_job", isLongRunning = true) { _, _ -> Unit }),
      )
    val app =
      App(
        appName = "test_app",
        rootAgent = agent,
        plugins = listOf(plugin),
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
    val jobResult =
      FunctionResponse(name = "start_job", id = "call-lr", response = mapOf("status" to "done"))
    val answer = Content(role = "user", parts = listOf(Part(functionResponse = jobResult)))

    InMemoryRunner(app).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).collect()
      runner.runAsync(userId = "u", sessionId = "s", newMessage = answer).collect()
    }

    val rows = capturedRows()
    val resumeStart = rows.indexOfLast { it["event_type"] == "USER_MESSAGE_RECEIVED" }
    val pausedRun = rows.take(resumeStart)
    val resumedRun = rows.drop(resumeStart)
    assertTrue(pausedRun.any { it["event_type"] == "TOOL_PAUSED" })
    // The runner resumes the invocation rather than starting another.
    assertEquals(pausedRun.first()["invocation_id"], resumedRun.first()["invocation_id"])
    assertNotEquals(pausedRun.first()["trace_id"], resumedRun.first()["trace_id"])
    assertCompletionsCloseTheirStartingSpans(pausedRun)
    assertCompletionsCloseTheirStartingSpans(resumedRun)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun rowLoggedOutsideARun_carriesTheUuidOfItsInvocationIdAsItsTraceId(): Unit = runBlocking {
    val minted =
      testInvocationContext(
        agent = mockAgent,
        invocationId = "e-0AF76519-16CD-43DD-8448-EB211C80319C",
      )

    plugin.onEvent(minted, Event(author = "test_agent", content = modelText("answer")))

    assertEquals("0af7651916cd43dd8448eb211c80319c", capturedRows().single()["trace_id"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun cancelledRun_leavesNoSpansToTheNextRunOnItsContext(): Unit = runBlocking {
    val agentStarted = CompletableDeferred<Unit>()
    val run = launch {
      plugin.beforeRun(invocationContext)
      plugin.beforeAgent(CallbackContext(invocationContext = invocationContext))
      agentStarted.complete(Unit)
      awaitCancellation()
    }
    agentStarted.await()

    run.cancelAndJoin()
    plugin.beforeRun(invocationContext)

    val starts = capturedRows().filter { it["event_type"] == "INVOCATION_STARTING" }
    assertEquals(2, starts.size)
    // A run that found the spans of the cancelled one would start under its agent span.
    assertNull(starts[1]["parent_span_id"])
    assertNotEquals(starts[0]["trace_id"], starts[1]["trace_id"])
  }

  @Test
  fun afterRun_cancelledWhileItWaitsForTheRowsToBeWritten_isCancelledToo(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val gatedPlugin = newPlugin(writer = writer)
    var returned = false
    val run = launch {
      gatedPlugin.afterRun(invocationContext)
      returned = true
    }
    eventually { writer.rows.isNotEmpty() }

    withTimeout(5.seconds) { run.cancelAndJoin() }

    // The wait is guarded against failures, but not against the cancellation of the run.
    assertFalse(returned)
    gate.complete(Unit)
  }

  @Test
  fun onRunError_cancelledWhileItWaitsForTheRowsToBeWritten_isCancelledToo(): Unit = runBlocking {
    val gate = CompletableDeferred<Unit>()
    val writer = RecordingRowWriter(gate = gate)
    val gatedPlugin = newPlugin(writer = writer)
    var returned = false
    val run = launch {
      gatedPlugin.onRunError(invocationContext, IllegalStateException("failed"))
      returned = true
    }
    eventually { writer.rows.isNotEmpty() }

    withTimeout(5.seconds) { run.cancelAndJoin() }

    assertFalse(returned)
    gate.complete(Unit)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun contentFormatterFailure_boundsTheErrorMessageTogetherWithItsNote(): Unit = runBlocking {
    val failingConfig =
      config.copy(maxContentLength = 64, contentFormatter = { _, _ -> error("cannot format") })
    val failingPlugin = newPlugin(failingConfig)
    val toolContext =
      ToolContext(invocationContext = invocationContext, functionCallId = "call-123")
    val longError = RuntimeException("x".repeat(1_000))

    failingPlugin.onToolError(toolContext, DummyTool("my_tool"), emptyMap(), longError)

    val row = capturedRows(failingPlugin).single()
    val message = row["error_message"] as String
    assertEquals(64, message.length)
    assertTrue(message.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun contentFormatterFailure_noteThatOverflowsAnUncutErrorMessage_flagsTheRowAsTruncated(): Unit =
    runBlocking {
      val failingConfig =
        config.copy(maxContentLength = 60, contentFormatter = { _, _ -> error("cannot format") })
      val failingPlugin = newPlugin(failingConfig)
      val tool = DummyTool("my_tool")
      val firstCall = ToolContext(invocationContext = invocationContext, functionCallId = "call-1")
      val secondCall = ToolContext(invocationContext = invocationContext, functionCallId = "call-2")

      failingPlugin.onToolError(firstCall, tool, emptyMap(), RuntimeException("failed"))
      failingPlugin.onToolError(secondCall, tool, emptyMap(), RuntimeException("e".repeat(20)))

      val (fitting, overflowing) = capturedRows(failingPlugin)
      assertEquals(
        "failed; content_formatter raised IllegalStateException",
        fitting["error_message"],
      )
      assertEquals(false, fitting["is_truncated"])
      assertEquals(
        "e".repeat(20) + "; content_formatter raised...[TRUNCATED]",
        overflowing["error_message"],
      )
      assertEquals(true, overflowing["is_truncated"])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterTool_resultThatAnswersALoggedError_isReturnedAsIsWithoutACompletionRow(): Unit =
    runBlocking {
      val tool = DummyTool("my_tool")
      val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
      val answer = mapOf<String, Any?>("status" to "recovered")
      plugin.beforeTool(toolContext, tool, emptyMap())
      plugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))

      val returned = plugin.afterTool(toolContext, tool, emptyMap(), answer)

      assertSame(answer, returned)
      assertEquals(
        listOf<Any?>("TOOL_STARTING", "TOOL_ERROR"),
        capturedRows().map { it["event_type"] },
      )
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterTool_secondResultAfterALoggedError_logsItsCompletion(): Unit = runBlocking {
    val tool = DummyTool("my_tool")
    val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
    plugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))
    plugin.afterTool(toolContext, tool, emptyMap(), mapOf("status" to "recovered"))

    plugin.afterTool(toolContext, tool, emptyMap(), mapOf("status" to "done"))

    assertEquals(
      listOf<Any?>("TOOL_ERROR", "TOOL_COMPLETED"),
      capturedRows().map { it["event_type"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeTool_onAContextWhoseLastCallFailed_letsTheNewCallLogItsCompletion(): Unit =
    runBlocking {
      val tool = DummyTool("my_tool")
      val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
      plugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))

      plugin.beforeTool(toolContext, tool, emptyMap())
      plugin.afterTool(toolContext, tool, emptyMap(), emptyMap())

      assertEquals(
        listOf<Any?>("TOOL_ERROR", "TOOL_STARTING", "TOOL_COMPLETED"),
        capturedRows().map { it["event_type"] },
      )
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterTool_resultThatAnswersAnErrorTheAllowlistLeavesOut_logsItsCompletion(): Unit =
    runBlocking {
      val allowlist = setOf("TOOL_STARTING", "TOOL_COMPLETED")
      val filteringPlugin = newPlugin(config.copy(eventAllowlist = allowlist))
      val tool = DummyTool("my_tool")
      val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
      filteringPlugin.beforeRun(invocationContext)
      filteringPlugin.beforeTool(toolContext, tool, emptyMap())
      filteringPlugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))

      filteringPlugin.afterTool(toolContext, tool, emptyMap(), mapOf("status" to "recovered"))

      val rows = capturedRows(filteringPlugin)
      assertEquals(listOf<Any?>("TOOL_STARTING", "TOOL_COMPLETED"), rows.map { it["event_type"] })
      assertClosesItsCall(starting = rows[0], closing = rows[1])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterTool_resultThatAnswersAnErrorOnTheDenylist_logsItsCompletion(): Unit = runBlocking {
    val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("TOOL_ERROR")))
    val tool = DummyTool("my_tool")
    val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
    filteringPlugin.beforeRun(invocationContext)
    filteringPlugin.beforeTool(toolContext, tool, emptyMap())
    filteringPlugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))

    filteringPlugin.afterTool(toolContext, tool, emptyMap(), mapOf("status" to "recovered"))

    val rows = capturedRows(filteringPlugin)
    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "TOOL_STARTING", "TOOL_COMPLETED"),
      rows.map { it["event_type"] },
    )
    assertClosesItsCall(starting = rows[1], closing = rows[2])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterTool_resultThatAnswersAnErrorWhoseRowFailsToBeLogged_logsNoRow(): Unit = runBlocking {
    var isClientDown = true
    val flakyPlugin =
      newPlugin(createRowWriter = { if (isClientDown) throw IOException("down") else rowWriter })
    val tool = DummyTool("my_tool")
    val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
    flakyPlugin.beforeRun(invocationContext)
    flakyPlugin.beforeTool(toolContext, tool, emptyMap())
    flakyPlugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))
    isClientDown = false

    flakyPlugin.afterTool(toolContext, tool, emptyMap(), mapOf("status" to "recovered"))
    flakyPlugin.afterRun(invocationContext)

    // The error row closed the call, so a completion could only go on the enclosing span.
    assertEquals(
      listOf<Any?>("INVOCATION_COMPLETED"),
      capturedRows(flakyPlugin).map { it["event_type"] },
    )
  }

  @Test
  fun toolErrorThatACallbackAnswers_logsTheErrorButNoCompletion(): Unit = runBlocking {
    val callTool = FunctionCall(name = "flaky_tool", id = "call-flaky")
    val answer = mapOf<String, Any?>("status" to "recovered")
    val agent =
      LlmAgent(
        name = "test_agent",
        model =
          ScriptedModel(
            "model",
            modelResponse(Content(role = "model", parts = listOf(Part(functionCall = callTool)))),
            modelResponse(modelText("done")),
          ),
        tools = listOf(DummyTool("flaky_tool") { _, _ -> throw IllegalStateException("down") }),
        onToolErrorCallbacks =
          listOf(OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Break(answer) }),
      )

    val events =
      InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
      }

    val toolRows = capturedRows().filter { (it["event_type"] as String).startsWith("TOOL_") }
    assertEquals(listOf<Any?>("TOOL_STARTING", "TOOL_ERROR"), toolRows.map { it["event_type"] })
    assertEquals(answer, events.flatMap { it.functionResponses() }.single().response)
  }

  @Test
  fun filteredToolErrorThatACallbackAnswers_logsACompletionThatClosesTheCall(): Unit = runBlocking {
    val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("TOOL_ERROR")))
    val callTool = FunctionCall(name = "flaky_tool", id = "call-flaky")
    val answerError = OnToolErrorCallback { _, _, _, _ ->
      CallbackChoice.Break(mapOf("status" to "recovered"))
    }
    val flakyTool =
      DummyTool("flaky_tool") { _, _ ->
        delay(50)
        throw IllegalStateException("down")
      }
    val agent =
      LlmAgent(
        name = "test_agent",
        model =
          ScriptedModel(
            "model",
            modelResponse(Content(role = "model", parts = listOf(Part(functionCall = callTool)))),
            modelResponse(modelText("done")),
          ),
        tools = listOf(flakyTool),
        onToolErrorCallbacks = listOf(answerError),
      )

    InMemoryRunner(agent, plugins = listOf(filteringPlugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).collect()
    }

    val rows = capturedRows(filteringPlugin)
    val toolRows = rows.filter { (it["event_type"] as String).startsWith("TOOL_") }
    assertEquals(listOf<Any?>("TOOL_STARTING", "TOOL_COMPLETED"), toolRows.map { it["event_type"] })
    assertClosesItsCall(starting = toolRows[0], closing = toolRows[1])
    // The time is that since the tool started, not since its error.
    val totalMs = latencyMs(toolRows[1], "total_ms")
    assertTrue(totalMs >= 40, "completed after $totalMs ms")
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_responseThatAnswersALoggedError_isReturnedAsIsAndLoggedOnTheSpanOfTheCall(): Unit =
    runBlocking {
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      val answer = fallbackResponse()
      plugin.beforeRun(invocationContext)
      plugin.beforeModel(callbackContext, LlmRequest())
      plugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))

      val returned = plugin.afterModel(callbackContext, answer)

      assertSame(answer, returned)
      val rows = capturedRows()
      assertEquals(
        listOf<Any?>("INVOCATION_STARTING", "LLM_REQUEST", "LLM_ERROR", "LLM_RESPONSE"),
        rows.map { it["event_type"] },
      )
      assertIsTheFallbackOnTheSpanOfItsCall(request = rows[1], response = rows[3])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_responseThatAnswersAnErrorWhoseRowIsLost_isLoggedOnTheSpanOfTheCall(): Unit =
    runBlocking {
      val unreadable =
        object : RuntimeException() {
          override val message: String
            get() = throw IllegalStateException("broken getter")
        }
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      plugin.beforeRun(invocationContext)
      plugin.beforeModel(callbackContext, LlmRequest())
      plugin.onModelError(callbackContext, LlmRequest(), unreadable)

      plugin.afterModel(callbackContext, LlmResponse(content = modelText("fallback")))

      val rows = capturedRows()
      assertEquals(
        listOf<Any?>("INVOCATION_STARTING", "LLM_REQUEST", "LLM_RESPONSE"),
        rows.map { it["event_type"] },
      )
      assertClosesItsCall(starting = rows[1], closing = rows[2])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun beforeModel_onAContextWhoseLastCallFailed_letsTheNewCallLogItsResponseOnItsOwnSpan(): Unit =
    runBlocking {
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      plugin.beforeRun(invocationContext)
      plugin.beforeModel(callbackContext, LlmRequest())
      plugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))

      plugin.beforeModel(callbackContext, LlmRequest())
      plugin.afterModel(callbackContext, LlmResponse(content = modelText("answer")))

      val rows = capturedRows()
      assertEquals(
        listOf<Any?>(
          "INVOCATION_STARTING",
          "LLM_REQUEST",
          "LLM_ERROR",
          "LLM_REQUEST",
          "LLM_RESPONSE",
        ),
        rows.map { it["event_type"] },
      )
      // The response closes the new call, not the one that failed.
      assertClosesItsCall(starting = rows[3], closing = rows[4])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_responseThatAnswersAnErrorTheAllowlistLeavesOut_logsItsResponse(): Unit =
    runBlocking {
      val allowlist = setOf("LLM_REQUEST", "LLM_RESPONSE")
      val filteringPlugin = newPlugin(config.copy(eventAllowlist = allowlist))
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      filteringPlugin.beforeRun(invocationContext)
      filteringPlugin.beforeModel(callbackContext, LlmRequest())
      filteringPlugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))

      filteringPlugin.afterModel(callbackContext, LlmResponse(content = modelText("fallback")))

      val rows = capturedRows(filteringPlugin)
      assertEquals(listOf<Any?>("LLM_REQUEST", "LLM_RESPONSE"), rows.map { it["event_type"] })
      assertClosesItsCall(starting = rows[0], closing = rows[1])
      assertTrue(latencyMs(rows[1], "time_to_first_token_ms") >= 0)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_responseThatAnswersAnErrorOnTheDenylist_logsItsResponse(): Unit = runBlocking {
    val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("LLM_ERROR")))
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    filteringPlugin.beforeRun(invocationContext)
    filteringPlugin.beforeModel(callbackContext, LlmRequest())
    filteringPlugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))

    filteringPlugin.afterModel(callbackContext, LlmResponse(content = modelText("fallback")))

    val rows = capturedRows(filteringPlugin)
    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "LLM_REQUEST", "LLM_RESPONSE"),
      rows.map { it["event_type"] },
    )
    assertClosesItsCall(starting = rows[1], closing = rows[2])
    assertTrue(latencyMs(rows[2], "time_to_first_token_ms") >= 0)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_chunksThatAnswerAFilteredError_areTimedFromTheStartOfTheModelCall(): Unit =
    runBlocking {
      val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("LLM_ERROR")))
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      filteringPlugin.beforeAgent(callbackContext)
      delay(50)
      filteringPlugin.beforeModel(callbackContext, LlmRequest())
      delay(50)
      filteringPlugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))

      filteringPlugin.afterModel(
        callbackContext,
        LlmResponse(content = modelText("fall"), partial = true),
      )
      delay(50)
      filteringPlugin.afterModel(callbackContext, LlmResponse(content = modelText("fallback")))
      filteringPlugin.afterAgent(callbackContext)

      val rows = capturedRows(filteringPlugin)
      val request = rows.ofType("LLM_REQUEST")
      val responses = rows.filter { it["event_type"] == "LLM_RESPONSE" }
      assertEquals(2, responses.size)
      for (response in responses) assertClosesItsCall(starting = request, closing = response)
      val (chunkRow, finalRow) = responses
      val firstTokenMs = latencyMs(finalRow, "time_to_first_token_ms")
      val totalMs = latencyMs(finalRow, "total_ms")
      val agentTotalMs = latencyMs(rows.ofType("AGENT_COMPLETED"), "total_ms")
      // The times are those since the model call started, not since its error or its agent's start.
      assertTrue(firstTokenMs >= 40, "first token after $firstTokenMs ms")
      assertTrue(agentTotalMs - totalMs >= 40, "call took $totalMs of the agent's $agentTotalMs ms")
      // The final chunk keeps the time that the first one took to come.
      assertEquals(latencyMs(chunkRow, "time_to_first_token_ms"), firstTokenMs)
      assertTrue(totalMs - firstTokenMs >= 40, "first token after $firstTokenMs of $totalMs ms")
    }

  @Test
  @Suppress("CheckReturnValue")
  fun afterModel_responseThatAnswersAFilteredErrorAfterAChunk_keepsTheTimeOfThatChunk(): Unit =
    runBlocking {
      val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("LLM_ERROR")))
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      filteringPlugin.beforeRun(invocationContext)
      filteringPlugin.beforeModel(callbackContext, LlmRequest())
      filteringPlugin.afterModel(
        callbackContext,
        LlmResponse(content = modelText("Hel"), partial = true),
      )
      delay(50)
      filteringPlugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))

      filteringPlugin.afterModel(callbackContext, LlmResponse(content = modelText("fallback")))

      val rows = capturedRows(filteringPlugin)
      val responses = rows.filter { it["event_type"] == "LLM_RESPONSE" }
      assertEquals(2, responses.size)
      val (chunkRow, finalRow) = responses
      assertClosesItsCall(starting = rows.ofType("LLM_REQUEST"), closing = finalRow)
      val firstTokenMs = latencyMs(finalRow, "time_to_first_token_ms")
      val totalMs = latencyMs(finalRow, "total_ms")
      assertEquals(latencyMs(chunkRow, "time_to_first_token_ms"), firstTokenMs)
      assertTrue(totalMs - firstTokenMs >= 40, "first token after $firstTokenMs of $totalMs ms")
    }

  @Test
  @Suppress("CheckReturnValue")
  fun failedCallsWhoseErrorRowsAreFilteredOut_leaveTheNextCallsUnderTheAgentSpan(): Unit =
    runBlocking {
      val denylist = setOf("LLM_ERROR", "TOOL_ERROR")
      val filteringPlugin = newPlugin(config.copy(eventDenylist = denylist))
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
      val tool = DummyTool("my_tool")
      filteringPlugin.beforeAgent(callbackContext)
      filteringPlugin.beforeModel(callbackContext, LlmRequest())
      filteringPlugin.onModelError(callbackContext, LlmRequest(), RuntimeException("LLM failed"))
      filteringPlugin.beforeTool(toolContext, tool, emptyMap())
      filteringPlugin.onToolError(toolContext, tool, emptyMap(), RuntimeException("failed"))
      filteringPlugin.beforeModel(callbackContext, LlmRequest())

      filteringPlugin.afterAgent(callbackContext)

      val rows = capturedRows(filteringPlugin)
      val agentSpan = assertNotNull(rows.ofType("AGENT_STARTING")["span_id"])
      // No failed call left its span open for the call after it to start under.
      assertEquals(agentSpan, rows.ofType("TOOL_STARTING")["parent_span_id"])
      assertEquals(agentSpan, rows.last { it["event_type"] == "LLM_REQUEST" }["parent_span_id"])
      val completed = rows.ofType("AGENT_COMPLETED")
      assertEquals(agentSpan, completed["span_id"])
      assertTrue(latencyMs(completed, "total_ms") >= 0)
    }

  @Test
  fun modelErrorThatACallbackAnswers_logsTheErrorAndTheAnswerOnTheSpanOfTheCall(): Unit =
    runBlocking {
      val answerError = OnModelErrorCallback { _, _, _ -> CallbackChoice.Break(fallbackResponse()) }
      val agent =
        LlmAgent(
          name = "test_agent",
          model = FailingModel("model"),
          onModelErrorCallbacks = listOf(answerError),
        )

      val events =
        InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
          runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
        }

      val rows = capturedRows()
      val modelRows = rows.filter { (it["event_type"] as String).startsWith("LLM_") }
      assertEquals(
        listOf<Any?>("LLM_REQUEST", "LLM_ERROR", "LLM_RESPONSE"),
        modelRows.map { it["event_type"] },
      )
      assertIsTheFallbackOnTheSpanOfItsCall(request = modelRows[0], response = modelRows[2])
      assertEquals("fallback", events.single().content?.parts?.single()?.text)
      assertCompletionsCloseTheirStartingSpans(rows)
    }

  @Test
  fun filteredModelErrorThatACallbackAnswers_logsAResponseThatClosesTheCall(): Unit = runBlocking {
    val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("LLM_ERROR")))
    val answerError = OnModelErrorCallback { _, _, _ ->
      CallbackChoice.Break(modelResponse(modelText("fallback")))
    }
    val agent =
      LlmAgent(
        name = "test_agent",
        model = FailingModel("model"),
        onModelErrorCallbacks = listOf(answerError),
      )

    InMemoryRunner(agent, plugins = listOf(filteringPlugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).collect()
    }

    val rows = capturedRows(filteringPlugin)
    val modelRows = rows.filter { (it["event_type"] as String).startsWith("LLM_") }
    assertEquals(listOf<Any?>("LLM_REQUEST", "LLM_RESPONSE"), modelRows.map { it["event_type"] })
    assertClosesItsCall(starting = modelRows[0], closing = modelRows[1])
    assertCompletionsCloseTheirStartingSpans(rows)
  }

  @Test
  fun filteredModelErrorAfterAChunkThatACallbackAnswers_keepsTheTimeOfThatChunk(): Unit =
    runBlocking {
      val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("LLM_ERROR")))
      val failingAfterAChunk =
        object : Model {
          override val name = "model"

          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {
              emit(LlmResponse(content = modelText("Hel"), partial = true))
              delay(50)
              throw IllegalStateException("model unavailable")
            }
        }
      val answerError = OnModelErrorCallback { _, _, _ ->
        CallbackChoice.Break(modelResponse(modelText("fallback")))
      }
      val agent =
        LlmAgent(
          name = "test_agent",
          model = failingAfterAChunk,
          onModelErrorCallbacks = listOf(answerError),
        )

      InMemoryRunner(agent, plugins = listOf(filteringPlugin)).use { runner ->
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).collect()
      }

      val rows = capturedRows(filteringPlugin)
      val request = rows.ofType("LLM_REQUEST")
      val responses = rows.filter { it["event_type"] == "LLM_RESPONSE" }
      assertEquals(2, responses.size)
      for (response in responses) assertClosesItsCall(starting = request, closing = response)
      val (chunkRow, finalRow) = responses
      val firstTokenMs = latencyMs(finalRow, "time_to_first_token_ms")
      val totalMs = latencyMs(finalRow, "total_ms")
      assertEquals(latencyMs(chunkRow, "time_to_first_token_ms"), firstTokenMs)
      assertTrue(totalMs - firstTokenMs >= 40, "first token after $firstTokenMs of $totalMs ms")
      assertCompletionsCloseTheirStartingSpans(rows)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_logsAnErrorRowThatClosesTheAgentSpanAndTheSpansLeftAboveIt(): Unit =
    runBlocking {
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
      plugin.beforeRun(invocationContext)
      plugin.beforeAgent(callbackContext)
      // Calls that the failure leaves open.
      plugin.beforeModel(callbackContext, LlmRequest())
      plugin.beforeTool(toolContext, DummyTool("my_tool"), emptyMap())

      plugin.onAgentError(callbackContext, RuntimeException("Agent crashed"))
      plugin.onRunError(invocationContext, RuntimeException("Agent crashed"))

      val rows = capturedRows()
      val invocationSpan = rows.ofType("INVOCATION_STARTING")["span_id"]
      val error = rows.ofType("AGENT_ERROR")
      assertEquals("test_agent", error["agent"])
      assertEquals("ERROR", error["status"])
      assertEquals("Agent crashed", error["error_message"])
      assertEquals(rows.ofType("AGENT_STARTING")["span_id"], error["span_id"])
      assertEquals(invocationSpan, error["parent_span_id"])
      assertTrue(latencyMs(error, "total_ms") >= 0)
      val traceback = contentOf(error).get("error_traceback").asText()
      assertTrue(traceback.startsWith("java.lang.RuntimeException: Agent crashed\n"))
      val invocationError = rows.ofType("INVOCATION_ERROR")
      assertEquals(invocationSpan, invocationError["span_id"])
      assertTrue(latencyMs(invocationError, "total_ms") >= 0)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_ofAnAgentWithoutASpanOfItsOwn_leavesTheEnclosingSpansOpen(): Unit = runBlocking {
    val outer = CallbackContext(invocationContext = invocationContext)
    // An inner agent whose span a failing earlier callback never let this plugin push.
    val inner =
      CallbackContext(invocationContext = invocationContext.copy(agent = DummyAgent("inner")))
    val tool = DummyTool("outer_tool")
    val toolContext = ToolContext(invocationContext = invocationContext, functionCallId = "c1")
    val failure = RuntimeException("inner before-agent callback failed")
    plugin.beforeRun(invocationContext)
    plugin.beforeAgent(outer)
    plugin.beforeTool(toolContext, tool, mapOf("q" to "x"))

    plugin.onAgentError(inner, failure)
    plugin.onToolError(toolContext, tool, mapOf("q" to "x"), failure)
    plugin.onAgentError(outer, failure)
    plugin.onRunError(invocationContext, failure)

    val rows = capturedRows()
    val invocationSpan = rows.ofType("INVOCATION_STARTING")["span_id"]
    val agentSpan = rows.ofType("AGENT_STARTING")["span_id"]
    val toolStarting = rows.ofType("TOOL_STARTING")
    val errors = rows.filter { it["event_type"] == "AGENT_ERROR" }
    assertEquals(listOf<Any?>("inner", "test_agent"), errors.map { it["agent"] })
    val (innerError, outerError) = errors
    // The inner agent's row goes on the open tool call, which stays open for its own row.
    assertEquals(toolStarting["span_id"], innerError["span_id"])
    assertEquals(agentSpan, innerError["parent_span_id"])
    assertNull(innerError["latency_ms"])
    assertClosesItsCall(starting = toolStarting, closing = rows.ofType("TOOL_ERROR"))
    assertEquals(agentSpan, outerError["span_id"])
    assertEquals(invocationSpan, outerError["parent_span_id"])
    assertTrue(latencyMs(outerError, "total_ms") >= 0)
    assertEquals(invocationSpan, rows.ofType("INVOCATION_ERROR")["span_id"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_ofAnInnerRunOfTheSameAgentThatPushedNoSpan_closesNoOtherSpan(): Unit =
    runBlocking {
      val outer = CallbackContext(invocationContext = invocationContext)
      // An inner run of the same agent, as a recursive agent has, that pushed no span.
      val inner = CallbackContext(invocationContext = invocationContext.copy())
      val failure = IllegalStateException("inner before-agent callback failed")
      plugin.beforeRun(invocationContext)
      plugin.beforeAgent(outer)

      plugin.onAgentError(inner, failure)
      plugin.onAgentError(outer, failure)

      val rows = capturedRows()
      val outerSpan = rows.ofType("AGENT_STARTING")["span_id"]
      val (innerError, outerError) = rows.filter { it["event_type"] == "AGENT_ERROR" }
      assertEquals(outerSpan, innerError["span_id"])
      assertNull(innerError["latency_ms"])
      assertEquals(outerSpan, outerError["span_id"])
      assertEquals(rows.ofType("INVOCATION_STARTING")["span_id"], outerError["parent_span_id"])
      assertTrue(latencyMs(outerError, "total_ms") >= 0)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_ofAnInnerRunOfTheSameAgentWhoseSpanIsClosed_closesNoOtherSpan(): Unit =
    runBlocking {
      val outer = CallbackContext(invocationContext = invocationContext)
      val inner = CallbackContext(invocationContext = invocationContext.copy())
      val failure = IllegalStateException("after-agent callback failed")
      plugin.beforeRun(invocationContext)
      plugin.beforeAgent(outer)
      plugin.beforeAgent(inner)
      plugin.afterAgent(inner)

      // A callback that runs after this plugin's fails the inner run.
      plugin.onAgentError(inner, failure)
      plugin.onAgentError(outer, failure)

      val rows = capturedRows()
      val (outerStarting, innerStarting) = rows.filter { it["event_type"] == "AGENT_STARTING" }
      val completed = rows.ofType("AGENT_COMPLETED")
      assertEquals(innerStarting["span_id"], completed["span_id"])
      assertEquals(outerStarting["span_id"], completed["parent_span_id"])
      val (innerError, outerError) = rows.filter { it["event_type"] == "AGENT_ERROR" }
      assertEquals(outerStarting["span_id"], innerError["span_id"])
      assertNull(innerError["latency_ms"])
      assertEquals(outerStarting["span_id"], outerError["span_id"])
      assertTrue(latencyMs(outerError, "total_ms") >= 0)
    }

  @Test
  fun onAgentError_redactsCredentialsInTheMessageAndTheTraceback(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)

    plugin.onAgentError(callbackContext, IllegalStateException("upstream rejected Bearer ya29.x"))
    // Only the traceback, which also prints the cause, holds this credential.
    plugin.onAgentError(
      callbackContext,
      IllegalStateException("failed", RuntimeException("token=t")),
    )

    val (messageError, causeError) = capturedRows()
    assertEquals("upstream rejected Bearer [REDACTED]", messageError["error_message"])
    val messageTraceback = contentOf(messageError).get("error_traceback").asText()
    assertTrue(messageTraceback.startsWith("java.lang.IllegalStateException: upstream rejected"))
    assertFalse("ya29.x" in messageError["content"] as String)
    assertEquals(true, messageError["is_truncated"])
    assertEquals("failed", causeError["error_message"])
    val causeTraceback = contentOf(causeError).get("error_traceback").asText()
    assertTrue("Caused by: java.lang.RuntimeException: token=[REDACTED]" in causeTraceback)
    assertEquals(true, causeError["is_truncated"])
  }

  @Test
  fun onAgentError_boundsALongTracebackUnlessContentIsUnlimited(): Unit = runBlocking {
    val boundedPlugin = newPlugin(config.copy(maxContentLength = 64))
    val unlimitedWriter = RecordingRowWriter()
    val unlimitedPlugin = newPlugin(config.copy(maxContentLength = -1), unlimitedWriter)
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val error = RuntimeException("x".repeat(2_000))

    boundedPlugin.onAgentError(callbackContext, error)
    unlimitedPlugin.onAgentError(callbackContext, error)

    val bounded = capturedRows(boundedPlugin).single()
    val boundedTraceback = contentOf(bounded).get("error_traceback").asText()
    assertEquals(64, boundedTraceback.length)
    assertTrue(boundedTraceback.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    assertEquals(true, bounded["is_truncated"])
    val unlimited = capturedRows(unlimitedPlugin, unlimitedWriter).single()
    val unlimitedTraceback = contentOf(unlimited).get("error_traceback").asText()
    assertTrue("x".repeat(2_000) in unlimitedTraceback)
    assertFalse(unlimitedTraceback.contains(JsonFormatter.TRUNCATION_SUFFIX))
  }

  @Test
  fun onAgentError_errorWithoutAMessage_isNamedByItsClass(): Unit = runBlocking {
    val callbackContext = CallbackContext(invocationContext = invocationContext)

    plugin.onAgentError(callbackContext, NullPointerException())
    plugin.onAgentError(callbackContext, IllegalArgumentException(""))

    assertEquals(
      listOf<Any?>("NullPointerException", "IllegalArgumentException"),
      capturedRows().map { it["error_message"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_errorWhoseMessageThrows_isLoggedUnderItsClassNameAndClosesTheSpan(): Unit =
    runBlocking {
      class UnreadableException : RuntimeException() {
        override val message: String
          get() = throw IllegalStateException("broken getter")
      }
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      plugin.beforeRun(invocationContext)
      plugin.beforeAgent(callbackContext)

      plugin.onAgentError(callbackContext, UnreadableException())

      val rows = capturedRows()
      val error = rows.ofType("AGENT_ERROR")
      assertEquals("UnreadableException", error["error_message"])
      assertEquals("UnreadableException", contentOf(error).get("error_traceback").asText())
      assertEquals(rows.ofType("AGENT_STARTING")["span_id"], error["span_id"])
      assertEquals(rows.ofType("INVOCATION_STARTING")["span_id"], error["parent_span_id"])
      assertTrue(latencyMs(error, "total_ms") >= 0)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_errorThatCannotBePrinted_logsItsMessageButOnlyItsClassAsTheTraceback(): Unit =
    runBlocking {
      class UnprintableException : RuntimeException("safe msg") {
        override fun toString(): String = throw IllegalStateException("broken toString")
      }
      val callbackContext = CallbackContext(invocationContext = invocationContext)
      plugin.beforeRun(invocationContext)
      plugin.beforeAgent(callbackContext)

      plugin.onAgentError(callbackContext, UnprintableException())

      val rows = capturedRows()
      val error = rows.ofType("AGENT_ERROR")
      assertEquals("safe msg", error["error_message"])
      assertEquals("UnprintableException", contentOf(error).get("error_traceback").asText())
      assertEquals(rows.ofType("AGENT_STARTING")["span_id"], error["span_id"])
      assertTrue(latencyMs(error, "total_ms") >= 0)
    }

  @Test
  fun onAgentError_tracebackThatOpensLikeJson_isLoggedAsItIs(): Unit = runBlocking {
    val bracketed =
      object : RuntimeException("timeout") {
        override fun toString(): String = "[ERR-503] timeout"
      }
    val braced =
      object : RuntimeException("failed") {
        override fun toString(): String = "{code=500} failed"
      }
    val callbackContext = CallbackContext(invocationContext = invocationContext)

    plugin.onAgentError(callbackContext, bracketed)
    plugin.onAgentError(callbackContext, braced)

    val rows = capturedRows()
    val tracebacks = rows.map { contentOf(it).get("error_traceback").asText() }
    assertTrue(tracebacks[0].startsWith("[ERR-503] timeout\n\tat "))
    assertTrue(tracebacks[1].startsWith("{code=500} failed\n\tat "))
    assertEquals(listOf<Any?>(false, false), rows.map { it["is_truncated"] })
  }

  @Test
  fun onRunError_tracebackThatOpensLikeJson_isLoggedAsItIs(): Unit = runBlocking {
    val bracketed =
      object : RuntimeException("timeout") {
        override fun toString(): String = "[ERR-503] timeout"
      }
    val braced =
      object : RuntimeException("failed") {
        override fun toString(): String = "{code=500} failed"
      }

    plugin.onRunError(invocationContext, bracketed)
    plugin.onRunError(invocationContext, braced)

    val rows = capturedRows()
    val tracebacks = rows.map { contentOf(it).get("error_traceback").asText() }
    assertTrue(tracebacks[0].startsWith("[ERR-503] timeout\n\tat "))
    assertTrue(tracebacks[1].startsWith("{code=500} failed\n\tat "))
    assertEquals(listOf<Any?>(false, false), rows.map { it["is_truncated"] })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onRunError_errorWhoseMessageThrows_isLoggedUnderItsClassNameAndClosesTheSpan(): Unit =
    runBlocking {
      class UnreadableException : RuntimeException() {
        override val message: String
          get() = throw IllegalStateException("broken getter")
      }
      plugin.beforeRun(invocationContext)

      plugin.onRunError(invocationContext, UnreadableException())

      val rows = capturedRows()
      val error = rows.ofType("INVOCATION_ERROR")
      assertEquals("UnreadableException", error["error_message"])
      assertEquals("UnreadableException", contentOf(error).get("error_traceback").asText())
      assertEquals(rows.ofType("INVOCATION_STARTING")["span_id"], error["span_id"])
      assertTrue(latencyMs(error, "total_ms") >= 0)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onAgentError_rowThatTheDenylistLeavesOut_stillClosesTheAgentSpan(): Unit = runBlocking {
    val filteringPlugin = newPlugin(config.copy(eventDenylist = setOf("AGENT_ERROR")))
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    val stateChange = EventActions(stateDelta = mutableMapOf("key" to "value"))
    filteringPlugin.beforeRun(invocationContext)
    filteringPlugin.beforeAgent(callbackContext)

    filteringPlugin.onAgentError(callbackContext, RuntimeException("failed"))
    filteringPlugin.onEvent(invocationContext, Event(author = "test_agent", actions = stateChange))

    val rows = capturedRows(filteringPlugin)
    assertEquals(
      listOf<Any?>("INVOCATION_STARTING", "AGENT_STARTING", "STATE_DELTA"),
      rows.map { it["event_type"] },
    )
    // A row after the failure goes on the invocation span, not on the failed agent's.
    assertEquals(rows[0]["span_id"], rows[2]["span_id"])
  }

  @Test
  fun failingSubAgent_logsAnAgentErrorForItAndForEachEnclosingAgent(): Unit = runBlocking {
    val child =
      DummyAgent(
        "child",
        onRunAsync = { throw IllegalStateException("child rejected Bearer ya29.secret") },
      )
    val parent =
      DummyAgent(
        "parent",
        subAgents = listOf(child),
        onRunAsync = { context -> child.runAsync(context).collect { emit(it) } },
      )

    InMemoryRunner(parent, plugins = listOf(plugin)).use { runner ->
      assertFailsWith<IllegalStateException> {
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
      }
    }

    val rows = capturedRows()
    assertEquals(
      listOf<Any?>(
        "USER_MESSAGE_RECEIVED",
        "INVOCATION_STARTING",
        "AGENT_STARTING",
        "AGENT_STARTING",
        "AGENT_ERROR",
        "AGENT_ERROR",
        "INVOCATION_ERROR",
      ),
      rows.map { it["event_type"] },
    )
    val invocationSpan = rows.ofType("INVOCATION_STARTING")["span_id"]
    val (parentStarting, childStarting) = rows.filter { it["event_type"] == "AGENT_STARTING" }
    val (childError, parentError) = rows.filter { it["event_type"] == "AGENT_ERROR" }
    assertEquals(listOf<Any?>("child", "parent"), listOf(childError["agent"], parentError["agent"]))
    assertEquals(childStarting["span_id"], childError["span_id"])
    assertEquals(parentStarting["span_id"], childError["parent_span_id"])
    assertEquals(parentStarting["span_id"], parentError["span_id"])
    assertEquals(invocationSpan, parentError["parent_span_id"])
    for (error in listOf(childError, parentError)) {
      assertEquals("ERROR", error["status"])
      assertEquals("child rejected Bearer [REDACTED]", error["error_message"])
      assertTrue(latencyMs(error, "total_ms") >= 0)
      assertFalse("ya29.secret" in error["content"] as String)
    }
    assertEquals(invocationSpan, rows.ofType("INVOCATION_ERROR")["span_id"])
    assertEquals(1, rows.map { it["trace_id"] }.toSet().size)
  }

  @Test
  fun innerRunOfAnAgentOfTheSameNameThatAnEarlierPluginFails_closesOnlyTheOuterRunsSpan(): Unit =
    runBlocking {
      val beforeAgentCalls = AtomicInteger()
      // Runs before the analytics plugin, so it fails the inner run before that pushes a span.
      val failingPlugin =
        object : Plugin {
          override val name = "failing_before_agent"

          override suspend fun beforeAgent(
            context: CallbackContext
          ): CallbackChoice<EventActions, Content> {
            if (beforeAgentCalls.incrementAndGet() == 2) error("inner run rejected")
            return CallbackChoice.Continue(EventActions())
          }
        }
      val inner = DummyAgent("worker")
      val outer =
        DummyAgent(
          "worker",
          onRunAsync = { context -> inner.runAsync(context).collect { emit(it) } },
        )

      InMemoryRunner(outer, plugins = listOf(failingPlugin, plugin)).use { runner ->
        assertFailsWith<IllegalStateException> {
          runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
        }
      }

      val rows = capturedRows()
      val invocationSpan = rows.ofType("INVOCATION_STARTING")["span_id"]
      val outerSpan = rows.ofType("AGENT_STARTING")["span_id"]
      val (innerError, outerError) = rows.filter { it["event_type"] == "AGENT_ERROR" }
      // The inner run's row goes on the outer run's span, which it leaves open.
      assertEquals(outerSpan, innerError["span_id"])
      assertNull(innerError["latency_ms"])
      assertEquals(outerSpan, outerError["span_id"])
      assertEquals(invocationSpan, outerError["parent_span_id"])
      assertTrue(latencyMs(outerError, "total_ms") >= 0)
      assertEquals(invocationSpan, rows.ofType("INVOCATION_ERROR")["span_id"])
    }

  @Test
  fun innerRunOfAnAgentOfTheSameNameWhoseAfterAgentCallbackFails_closesOnlyTheOuterRunsSpan():
    Unit = runBlocking {
    // Runs after the analytics plugin's callback, which has closed the inner run's span.
    val failingAfterAgent = AfterAgentCallback { error("after-agent callback failed") }
    val inner = DummyAgent("worker", afterAgentCallbacks = listOf(failingAfterAgent))
    val outer =
      DummyAgent("worker", onRunAsync = { context -> inner.runAsync(context).collect { emit(it) } })

    InMemoryRunner(outer, plugins = listOf(plugin)).use { runner ->
      assertFailsWith<IllegalStateException> {
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
      }
    }

    val rows = capturedRows()
    val (outerStarting, innerStarting) = rows.filter { it["event_type"] == "AGENT_STARTING" }
    assertEquals(innerStarting["span_id"], rows.ofType("AGENT_COMPLETED")["span_id"])
    val (innerError, outerError) = rows.filter { it["event_type"] == "AGENT_ERROR" }
    assertEquals(outerStarting["span_id"], innerError["span_id"])
    assertNull(innerError["latency_ms"])
    assertEquals(outerStarting["span_id"], outerError["span_id"])
    assertTrue(latencyMs(outerError, "total_ms") >= 0)
    val invocationError = rows.ofType("INVOCATION_ERROR")
    assertEquals(rows.ofType("INVOCATION_STARTING")["span_id"], invocationError["span_id"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun afterAgent_onAnotherContextOfTheRun_closesTheAgentSpan(): Unit = runBlocking {
    val stateChange = EventActions(stateDelta = mutableMapOf("key" to "value"))
    plugin.beforeRun(invocationContext)
    plugin.beforeAgent(CallbackContext(invocationContext = invocationContext))

    // A copy of the context that started the agent, which pushed no span of its own.
    plugin.afterAgent(CallbackContext(invocationContext = invocationContext.copy()))
    plugin.onEvent(invocationContext, Event(author = "test_agent", actions = stateChange))

    val rows = capturedRows()
    val invocationSpan = rows.ofType("INVOCATION_STARTING")["span_id"]
    val completed = rows.ofType("AGENT_COMPLETED")
    assertEquals(rows.ofType("AGENT_STARTING")["span_id"], completed["span_id"])
    assertTrue(latencyMs(completed, "total_ms") >= 0)
    // The agent span is closed, so a row after it goes on the invocation span.
    assertEquals(invocationSpan, rows.ofType("STATE_DELTA")["span_id"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_transferToAgent_logsAnAgentTransferFromItsAuthor(): Unit = runBlocking {
    val event =
      Event(
        author = "root_agent",
        branch = "root_agent",
        actions = EventActions(transferToAgent = "specialist_agent"),
      )

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("AGENT_TRANSFER", row["event_type"])
    assertEquals("""{"from_agent":"root_agent","to_agent":"specialist_agent"}""", row["content"])
    assertEquals(false, row["is_truncated"])
    val adk = attributesOf(row).get(BigQuerySchema.ADK_ATTRIBUTE_KEY)
    assertEquals(event.id, adk.get("source_event_id").asText())
    assertEquals("root_agent", adk.get("branch").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_withoutATransferTargetCompactionOrState_logsNoRowForThem(): Unit = runBlocking {
    plugin.onEvent(invocationContext, Event(author = "a", actions = EventActions()))
    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(transferToAgent = "")),
    )

    assertTrue(capturedRows().isEmpty())
  }

  @Test
  fun llmAgentTransfer_logsAnAgentTransferFromTheAgentToItsSubAgent(): Unit = runBlocking {
    val helper =
      LlmAgent(
        name = "helper",
        model = ScriptedModel("helper-model", modelResponse(modelText("helper answer"))),
      )
    val transfer =
      FunctionCall(name = "transfer_to_agent", args = mapOf("agent_name" to "helper"), id = "t1")
    val router =
      LlmAgent(
        name = "router",
        model =
          ScriptedModel(
            "router-model",
            modelResponse(Content(role = "model", parts = listOf(Part(functionCall = transfer)))),
          ),
        subAgents = listOf(helper),
      )

    InMemoryRunner(router, plugins = listOf(plugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
    }

    val rows = capturedRows()
    val transferRow = rows.ofType("AGENT_TRANSFER")
    assertEquals(
      mapOf("from_agent" to "router", "to_agent" to "helper"),
      JsonFormatter.toKotlinObject(contentOf(transferRow)),
    )
    assertTrue(attributesOf(transferRow).at("/adk/source_event_id").asText().isNotEmpty())
    val helperStart = rows.indexOfFirst {
      it["event_type"] == "AGENT_STARTING" && it["agent"] == "helper"
    }
    assertTrue(rows.indexOf(transferRow) in 0 until helperStart)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compaction_logsItsWindowInEpochSecondsAndItsFormattedContent(): Unit = runBlocking {
    val lookup = FunctionCall(name = "lookup", id = "c1")
    val summary =
      Content(role = "model", parts = listOf(Part(text = "summary"), Part(functionCall = lookup)))
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = summary,
      )
    val event = Event(author = "test_agent", actions = EventActions(compaction = compaction))

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("EVENT_COMPACTION", row["event_type"])
    assertEquals(
      """{"start_timestamp":1700000000.125,"end_timestamp":1700000003.875,""" +
        """"compacted_content":"text: 'summary' | call: lookup"}""",
      row["content"],
    )
    assertEquals(false, row["is_truncated"])
    assertEquals(event.id, attributesOf(row).at("/adk/source_event_id").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compactionOnWholeSeconds_logsItsWindowAsPlainNumbers(): Unit = runBlocking {
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_000,
        endTimestamp = 1_700_000_060_000,
        compactedContent = modelText("summary"),
      )

    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(compaction = compaction)),
    )

    // Not 1.7E+9, as a decimal whose trailing zeros are stripped is written.
    assertEquals(
      """{"start_timestamp":1700000000.000,"end_timestamp":1700000060.000,""" +
        """"compacted_content":"text: 'summary'"}""",
      capturedRows().single()["content"],
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compactionAroundTheEpoch_logsItsWindowAsPlainNumbers(): Unit = runBlocking {
    val compaction =
      EventCompaction(
        startTimestamp = -1,
        endTimestamp = 0,
        compactedContent = modelText("summary"),
      )

    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(compaction = compaction)),
    )

    assertEquals(
      """{"start_timestamp":-0.001,"end_timestamp":0.000,""" +
        """"compacted_content":"text: 'summary'"}""",
      capturedRows().single()["content"],
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compactionWithACredential_redactsItAndFlagsTheRow(): Unit = runBlocking {
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("api_key=secret-123"),
      )

    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(compaction = compaction)),
    )

    val row = capturedRows().single()
    assertEquals("text: 'api_key=[REDACTED]'", contentOf(row).get("compacted_content").asText())
    assertFalse("secret-123" in row["content"] as String)
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_longCompaction_isTruncatedToTheBudgetAndFlagged(): Unit = runBlocking {
    val boundedPlugin = newPlugin(config.copy(maxContentLength = 64))
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("s".repeat(1_000)),
      )

    val event = Event(author = "a", actions = EventActions(compaction = compaction))
    boundedPlugin.onEvent(invocationContext, event)

    val row = capturedRows(boundedPlugin).single()
    val compacted = contentOf(row).get("compacted_content").asText()
    assertEquals(64, compacted.length)
    assertTrue(compacted.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compactionWithCredentialsInFunctionNames_redactsThemAndFlagsTheRow(): Unit =
    runBlocking {
      val summary =
        Content(
          role = "model",
          parts =
            listOf(
              Part(functionCall = FunctionCall(name = "api_key=secret-123")),
              Part(functionResponse = FunctionResponse(name = "Bearer ya29.secret-456")),
            ),
        )
      val compaction =
        EventCompaction(
          startTimestamp = 1_700_000_000_125,
          endTimestamp = 1_700_000_003_875,
          compactedContent = summary,
        )

      plugin.onEvent(
        invocationContext,
        Event(author = "a", actions = EventActions(compaction = compaction)),
      )

      val row = capturedRows().single()
      assertEquals(
        "call: api_key=[REDACTED] | resp: Bearer [REDACTED]",
        contentOf(row).get("compacted_content").asText(),
      )
      assertFalse("secret" in row["content"] as String)
      assertEquals(true, row["is_truncated"])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compactionWithOverlongFunctionNames_redactsThemBeforeCuttingToTheBudget(): Unit =
    runBlocking {
      val boundedPlugin = newPlugin(config.copy(maxContentLength = 64))
      val summary =
        Content(
          role = "model",
          parts =
            listOf(
              // Longer than the budget, so a cut alone would log the start of the secret.
              Part(functionCall = FunctionCall(name = "api_key=" + "s".repeat(1_000))),
              Part(functionResponse = FunctionResponse(name = "r".repeat(1_000))),
            ),
        )
      val compaction =
        EventCompaction(
          startTimestamp = 1_700_000_000_125,
          endTimestamp = 1_700_000_003_875,
          compactedContent = summary,
        )

      boundedPlugin.onEvent(
        invocationContext,
        Event(author = "a", actions = EventActions(compaction = compaction)),
      )

      val row = capturedRows(boundedPlugin).single()
      val compacted = contentOf(row).get("compacted_content").asText()
      assertEquals(64, compacted.length)
      assertTrue(compacted.startsWith("call: api_key=[REDACTED] | resp: rrr"))
      assertTrue(compacted.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
      assertEquals(true, row["is_truncated"])
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_compactionWithoutParts_logsNoneAsItsContent(): Unit = runBlocking {
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = Content(role = "model", parts = emptyList()),
      )

    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(compaction = compaction)),
    )

    val row = capturedRows().single()
    assertEquals("None", contentOf(row).get("compacted_content").asText())
    assertEquals(false, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_contentFormatterThatEditsACompactionInPlace_failsClosed(): Unit = runBlocking {
    // Adds a secret to the content it gets, and returns that same content.
    val editingPlugin =
      newPlugin(
        config.copy(
          contentFormatter = { content, _ ->
            @Suppress("UNCHECKED_CAST") val fields = content as MutableMap<String, Any?>
            fields["compacted_content"] = "api_key=secret-789"
            content
          }
        )
      )
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("summary"),
      )

    editingPlugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(compaction = compaction)),
    )

    val row = capturedRows(editingPlugin).single()
    assertEquals("[FORMATTER_FAILED]", contentOf(row).asText())
    assertEquals("content_formatter raised UnsupportedOperationException", row["error_message"])
    assertTrue(row.values.none { "secret-789" in it.toString() })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentState_logsACheckpointWithThePlainState(): Unit = runBlocking {
    val state =
      TypedData.MapValue(
        mapOf("step" to TypedData.IntValue(3), "ctx" to TypedData.StringValue("abc"))
      )
    val event = Event(author = "test_agent", actions = EventActions(agentState = state))

    plugin.onEvent(invocationContext, event)

    val row = capturedRows().single()
    assertEquals("AGENT_STATE_CHECKPOINT", row["event_type"])
    assertEquals("""{"agent_state":{"step":3,"ctx":"abc"},"end_of_agent":false}""", row["content"])
    assertEquals(false, row["is_truncated"])
    assertEquals(event.id, attributesOf(row).at("/adk/source_event_id").asText())
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_endOfAgentOrANullState_logsACheckpointWithANullState(): Unit = runBlocking {
    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(endOfAgent = true)),
    )
    val nullState = EventActions(agentState = TypedData.NullValue)
    plugin.onEvent(invocationContext, Event(author = "a", actions = nullState))

    assertEquals(
      listOf<Any?>(
        """{"agent_state":null,"end_of_agent":true}""",
        """{"agent_state":null,"end_of_agent":false}""",
      ),
      capturedRows().map { it["content"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentStateOfEveryKind_keepsTheTypeOfEachValue(): Unit = runBlocking {
    val state =
      TypedData.MapValue(
        mapOf(
          "int" to TypedData.IntValue(7),
          "long" to TypedData.LongValue(9_000_000_000),
          "double" to TypedData.DoubleValue(2.5),
          "flag" to TypedData.BooleanValue(true),
          "text" to TypedData.StringValue("hi"),
          "list" to TypedData.ListValue(listOf(TypedData.IntValue(1), TypedData.NullValue)),
          "nested" to TypedData.MapValue(mapOf("inner" to TypedData.StringValue("x"))),
          "none" to TypedData.NullValue,
          // JSON has no such numbers, so they are written as strings.
          "nan" to TypedData.DoubleValue(Double.NaN),
          "infinity" to TypedData.DoubleValue(Double.POSITIVE_INFINITY),
          "negative_infinity" to TypedData.DoubleValue(Double.NEGATIVE_INFINITY),
        )
      )

    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(agentState = state)),
    )

    assertEquals(
      """{"agent_state":{"int":7,"long":9000000000,"double":2.5,"flag":true,"text":"hi",""" +
        """"list":[1,null],"nested":{"inner":"x"},"none":null,"nan":"NaN",""" +
        """"infinity":"Infinity","negative_infinity":"-Infinity"},"end_of_agent":false}""",
      capturedRows().single()["content"],
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentStateWithCredentials_redactsThem(): Unit = runBlocking {
    val state =
      TypedData.MapValue(
        mapOf(
          "api_key" to TypedData.StringValue("secret-123"),
          "note" to TypedData.StringValue("retry with token=abc"),
          "nested" to TypedData.MapValue(mapOf("password" to TypedData.IntValue(1234))),
        )
      )

    plugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(agentState = state)),
    )

    val content = capturedRows().single()["content"] as String
    assertEquals(
      """{"agent_state":{"api_key":"[REDACTED]","note":"retry with token=[REDACTED]",""" +
        """"nested":{"password":"[REDACTED]"}},"end_of_agent":false}""",
      content,
    )
    assertFalse("secret-123" in content)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_longAgentState_isTruncatedToTheBudgetAndFlagged(): Unit = runBlocking {
    val boundedPlugin = newPlugin(config.copy(maxContentLength = 32))
    val state = TypedData.MapValue(mapOf("notes" to TypedData.StringValue("n".repeat(1_000))))

    boundedPlugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(agentState = state)),
    )

    val row = capturedRows(boundedPlugin).single()
    val notes = contentOf(row).at("/agent_state/notes").asText()
    assertEquals(32, notes.length)
    assertTrue(notes.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentState_reachesTheContentFormatterRedactedAndBounded(): Unit = runBlocking {
    val formatterInputs = mutableListOf<Any>()
    // Renames every key, so that the row can redact nothing that the formatter got unredacted.
    val renamingPlugin =
      newPlugin(
        config.copy(
          maxContentLength = 32,
          contentFormatter = { content, _ ->
            formatterInputs += content
            val state = (content as Map<*, *>)["agent_state"] as Map<*, *>
            mapOf("state" to state.mapKeys { (key, _) -> "field_$key" })
          },
        )
      )
    val state =
      TypedData.MapValue(
        mapOf(
          "api_key" to TypedData.StringValue("secret-123"),
          "notes" to TypedData.StringValue("n".repeat(1_000)),
        )
      )

    renamingPlugin.onEvent(
      invocationContext,
      Event(author = "a", actions = EventActions(agentState = state)),
    )

    val formattedState = (formatterInputs.single() as Map<*, *>)["agent_state"] as Map<*, *>
    assertEquals("[REDACTED]", formattedState["api_key"])
    val notes = formattedState["notes"] as String
    assertEquals(32, notes.length)
    assertTrue(notes.endsWith(JsonFormatter.TRUNCATION_SUFFIX))
    val row = capturedRows(renamingPlugin).single()
    assertEquals("[REDACTED]", contentOf(row).at("/state/field_api_key").asText())
    assertFalse("secret-123" in row["content"] as String)
    assertEquals(true, row["is_truncated"])
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_contentFormatterThatEditsTheAgentStateInPlace_hasItsEditsRedacted(): Unit =
    runBlocking {
      // Adds a secret to the agent state it gets, and returns the same content.
      val editingPlugin =
        newPlugin(
          config.copy(
            contentFormatter = { content, _ ->
              @Suppress("UNCHECKED_CAST")
              val agentState = (content as Map<*, *>)["agent_state"] as MutableMap<String, Any?>
              agentState["api_key"] = "secret-456"
              content
            }
          )
        )
      val state = TypedData.MapValue(mapOf("notes" to TypedData.StringValue("kept")))

      editingPlugin.onEvent(
        invocationContext,
        Event(author = "a", actions = EventActions(agentState = state)),
      )

      val row = capturedRows(editingPlugin).single()
      val loggedState = contentOf(row).get("agent_state")
      assertEquals("[REDACTED]", loggedState.get("api_key").asText())
      assertEquals("kept", loggedState.get("notes").asText())
      assertFalse("secret-456" in row["content"] as String)
    }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentStateNestedToTheDepthLimit_isLoggedWhole(): Unit = runBlocking {
    // The row holds the state one level down, so this is the deepest state it logs whole.
    for (state in listOf(nestedMaps(levels = 199), nestedLists(levels = 199))) {
      plugin.onEvent(
        invocationContext,
        Event(author = "a", actions = EventActions(agentState = state)),
      )
    }

    val rows = capturedRows()
    assertEquals(2, rows.size)
    for (row in rows) {
      assertEquals(199 to "leaf", innermostOf(contentOf(row).get("agent_state")))
      assertEquals(false, row["is_truncated"])
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentStateOneLevelTooDeepForTheRow_isCutOffThereAndFlagged(): Unit = runBlocking {
    // Within the limit before the formatter, but one level too deep once the row nests it.
    for (state in listOf(nestedMaps(levels = 200), nestedLists(levels = 200))) {
      plugin.onEvent(
        invocationContext,
        Event(author = "a", actions = EventActions(agentState = state)),
      )
    }

    val rows = capturedRows()
    assertEquals(2, rows.size)
    for (row in rows) {
      assertEquals(200 to "[MAX_DEPTH_EXCEEDED]", innermostOf(contentOf(row).get("agent_state")))
      assertEquals(true, row["is_truncated"])
    }
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_agentStateNestedPastTheDepthLimit_isCutOffThereAndFlagged(): Unit = runBlocking {
    val formatterInputs = mutableListOf<Any>()
    // Returns a string, so that the row's flag comes only from the cut before the formatter.
    val recordingPlugin =
      newPlugin(
        config.copy(
          contentFormatter = { content, _ ->
            formatterInputs += content
            "ok"
          }
        )
      )
    // One level too deep, and too deep to convert one level per stack frame.
    val states = listOf(201, 100_000).flatMap { listOf(nestedMaps(it), nestedLists(it)) }
    for (state in states) {
      recordingPlugin.onEvent(
        invocationContext,
        Event(author = "a", actions = EventActions(agentState = state)),
      )
    }

    assertEquals(4, formatterInputs.size)
    for (input in formatterInputs) {
      val state = JsonFormatter.mapper.valueToTree<JsonNode>((input as Map<*, *>)["agent_state"])
      assertEquals(201 to "[MAX_DEPTH_EXCEEDED]", innermostOf(state))
    }
    assertEquals(List(4) { true }, capturedRows(recordingPlugin).map { it["is_truncated"] })
  }

  @Test
  @Suppress("CheckReturnValue")
  fun onEvent_eventWithSeveralActions_logsARowForEachInOrder(): Unit = runBlocking {
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("summary"),
      )
    val finalEvent =
      Event(
        author = "test_agent",
        content = modelText("done"),
        customMetadata = mapOf(BigQueryUtils.A2A_RESPONSE_KEY to mapOf("status" to "completed")),
        actions =
          EventActions(
            stateDelta = mutableMapOf("key" to "value"),
            transferToAgent = "specialist_agent",
            endOfAgent = true,
            agentState = TypedData.MapValue(mapOf("step" to TypedData.IntValue(3))),
            compaction = compaction,
          ),
      )
    val confirmation = FunctionCall(name = "adk_request_confirmation", id = "c1")
    val pausingEvent =
      Event(
        author = "test_agent",
        content = Content(role = "model", parts = listOf(Part(functionCall = confirmation))),
        longRunningToolIds = setOf("c1"),
        actions = EventActions(transferToAgent = "specialist_agent"),
      )

    plugin.onEvent(invocationContext, finalEvent)
    plugin.onEvent(invocationContext, pausingEvent)

    val rows = capturedRows()
    assertEquals(
      listOf<Any?>(
        "STATE_DELTA",
        "AGENT_TRANSFER",
        "EVENT_COMPACTION",
        "AGENT_STATE_CHECKPOINT",
        "A2A_INTERACTION",
        "AGENT_RESPONSE",
        "AGENT_TRANSFER",
        "HITL_CONFIRMATION_REQUEST",
        "TOOL_PAUSED",
      ),
      rows.map { it["event_type"] },
    )
    assertEquals(
      List(6) { finalEvent.id } + List(3) { pausingEvent.id },
      rows.map { attributesOf(it).at("/adk/source_event_id").asText() },
    )
  }

  @Test
  fun agentEventsThroughARunner_areLoggedOnTheAgentSpan(): Unit = runBlocking {
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("summary"),
      )
    val agent =
      DummyAgent(
        "test_agent",
        onRunAsync = { context ->
          val actions =
            EventActions(
              compaction = compaction,
              agentState = TypedData.MapValue(mapOf("step" to TypedData.IntValue(3))),
              endOfAgent = true,
            )
          emit(Event(invocationId = context.invocationId, author = "test_agent", actions = actions))
        },
      )

    InMemoryRunner(agent, plugins = listOf(plugin)).use { runner ->
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userText("hi")).toList()
    }

    val rows = capturedRows()
    assertEquals(
      listOf<Any?>(
        "USER_MESSAGE_RECEIVED",
        "INVOCATION_STARTING",
        "AGENT_STARTING",
        "EVENT_COMPACTION",
        "AGENT_STATE_CHECKPOINT",
        "AGENT_COMPLETED",
        "INVOCATION_COMPLETED",
      ),
      rows.map { it["event_type"] },
    )
    val agentSpan = rows.ofType("AGENT_STARTING")["span_id"]
    for (eventType in listOf("EVENT_COMPACTION", "AGENT_STATE_CHECKPOINT")) {
      assertEquals(agentSpan, rows.ofType(eventType)["span_id"], eventType)
    }
    assertEquals(
      """{"agent_state":{"step":3},"end_of_agent":true}""",
      rows.ofType("AGENT_STATE_CHECKPOINT")["content"],
    )
    assertCompletionsCloseTheirStartingSpans(rows)
  }

  @Test
  @Suppress("CheckReturnValue")
  fun config_eventAllowlistAndDenylist_filterTheAgentEventRows(): Unit = runBlocking {
    val filteredPlugin =
      newPlugin(
        config.copy(
          eventAllowlist =
            setOf("AGENT_ERROR", "AGENT_TRANSFER", "EVENT_COMPACTION", "AGENT_STATE_CHECKPOINT"),
          eventDenylist = setOf("AGENT_ERROR", "EVENT_COMPACTION"),
        )
      )
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("summary"),
      )
    val actions =
      EventActions(
        stateDelta = mutableMapOf("key" to "value"),
        transferToAgent = "helper",
        endOfAgent = true,
        compaction = compaction,
      )

    filteredPlugin.onEvent(invocationContext, Event(author = "a", actions = actions))
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    filteredPlugin.onAgentError(callbackContext, RuntimeException("failed"))

    assertEquals(
      listOf<Any?>("AGENT_TRANSFER", "AGENT_STATE_CHECKPOINT"),
      capturedRows(filteredPlugin).map { it["event_type"] },
    )
  }

  @Test
  @Suppress("CheckReturnValue")
  fun contentFormatter_getsPlainValuesForTheAgentEventRowsAndReplacesThem(): Unit = runBlocking {
    val formatted = mutableMapOf<String, Any>()
    val formattingPlugin =
      newPlugin(
        config.copy(
          contentFormatter = { content, eventType ->
            formatted[eventType] = content
            if (eventType == EventType.AGENT_TRANSFER) mapOf("to_agent" to "hidden") else content
          }
        )
      )
    val compaction =
      EventCompaction(
        startTimestamp = 1_700_000_000_125,
        endTimestamp = 1_700_000_003_875,
        compactedContent = modelText("summary"),
      )
    val actions =
      EventActions(
        transferToAgent = "helper",
        agentState = TypedData.MapValue(mapOf("step" to TypedData.IntValue(3))),
        compaction = compaction,
      )

    formattingPlugin.onEvent(invocationContext, Event(author = "root_agent", actions = actions))
    val callbackContext = CallbackContext(invocationContext = invocationContext)
    formattingPlugin.onAgentError(callbackContext, RuntimeException("Agent crashed"))

    assertEquals(
      mapOf("from_agent" to "root_agent", "to_agent" to "helper"),
      formatted["AGENT_TRANSFER"],
    )
    assertEquals(
      mapOf(
        "start_timestamp" to BigDecimal("1700000000.125"),
        "end_timestamp" to BigDecimal("1700000003.875"),
        "compacted_content" to "text: 'summary'",
      ),
      formatted["EVENT_COMPACTION"],
    )
    assertEquals(
      mapOf("agent_state" to mapOf("step" to 3), "end_of_agent" to false),
      formatted["AGENT_STATE_CHECKPOINT"],
    )
    val agentError = formatted.getValue("AGENT_ERROR") as Map<*, *>
    val traceback = agentError["error_traceback"] as String
    assertTrue(traceback.startsWith("java.lang.RuntimeException: Agent crashed"))
    val rows = capturedRows(formattingPlugin)
    assertEquals("""{"to_agent":"hidden"}""", rows.ofType("AGENT_TRANSFER")["content"])
  }

  /** Returns a plugin whose writers come from [createRowWriter], by default [writer]. */
  private fun newPlugin(
    config: BigQueryLoggerConfig = this.config,
    writer: RecordingRowWriter = rowWriter,
    timeSource: TimeSource = TimeSource.Monotonic,
    ioContext: CoroutineContext = Dispatchers.Unconfined,
    createRowWriter: (Credentials?) -> RowWriter = { writer },
    createOffloader: (Credentials?) -> ContentOffloader = { TestOffloader() },
  ) =
    BigQueryAgentAnalyticsPlugin(
        config,
        mockBigQuery,
        ioContext,
        timeSource,
        createRowWriter,
        createOffloader,
      )
      .also { plugins += it }

  // Kept out of suspend bodies, since BigQuery.query declares InterruptedException (SuspendBlocks).
  private fun stubViewQueries(answer: () -> TableResult?) {
    whenever(mockBigQuery.query(any<QueryJobConfiguration>())).thenAnswer { answer() }
  }

  private fun stubViewQueriesWithSql(answer: (String) -> TableResult?) {
    whenever(mockBigQuery.query(any<QueryJobConfiguration>())).thenAnswer { invocation ->
      answer(invocation.getArgument<QueryJobConfiguration>(0).query)
    }
  }

  private fun verifyViewQueries(count: Int) {
    verify(mockBigQuery, times(count)).query(any<QueryJobConfiguration>())
  }

  /** Returns the records the plugin logs while [block] runs. */
  private suspend fun logRecordsDuring(block: suspend () -> Unit): List<LogRecord> {
    val records = mutableListOf<LogRecord>()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord?) {
          record?.let { records += it }
        }

        override fun flush() {}

        override fun close() {}
      }
    val julLogger = Logger.getLogger(BigQueryAgentAnalyticsPlugin::class.java.name)
    julLogger.addHandler(handler)
    try {
      block()
    } finally {
      julLogger.removeHandler(handler)
    }
    return records
  }

  /** Flushes [plugin] and returns the rows [writer] was given. */
  private suspend fun capturedRows(
    plugin: BigQueryAgentAnalyticsPlugin = this.plugin,
    writer: RecordingRowWriter = rowWriter,
  ): List<Map<String, Any?>> {
    withTimeout(5.seconds) { plugin.flush() }
    return writer.rows.toList()
  }

  private suspend fun eventually(condition: () -> Boolean): Unit =
    withTimeout(5.seconds) { while (!condition()) delay(5) }

  // A row dropped as cancelled shows that a close has stopped taking rows.
  private suspend fun awaitCloseStarted(plugin: BigQueryAgentAnalyticsPlugin): Unit =
    withTimeout(5.seconds) {
      while (plugin.getDropStats().getValue(BatchProcessor.SHUTDOWN_CANCELLED) == 0L) {
        val unused = plugin.beforeRun(invocationContext)
        delay(5)
      }
    }

  private fun Map<String, Long>.nonZero(): Map<String, Long> = filterValues { it > 0 }

  private fun List<Map<String, Any?>>.ofType(eventType: String): Map<String, Any?> = single {
    it["event_type"] == eventType
  }

  private fun attributesOf(row: Map<String, Any?>): JsonNode =
    JsonFormatter.mapper.readTree(row["attributes"] as String)

  private fun contentOf(row: Map<String, Any?>): JsonNode =
    JsonFormatter.mapper.readTree(row["content"] as String)

  /** Returns the value of [key] in the `latency_ms` of [row], which must have it. */
  private fun latencyMs(row: Map<String, Any?>, key: String): Long {
    val latency = JsonFormatter.mapper.readTree(assertNotNull(row["latency_ms"]) as String)
    return assertNotNull(latency.get(key), key).asLong()
  }

  private fun toolOf(row: Map<String, Any?>): String = contentOf(row).get("tool").asText()

  /** Returns [levels] maps, each holding the next as its `child`, around a `leaf` string. */
  private fun nestedMaps(levels: Int): TypedData =
    (1..levels).fold<Int, TypedData>(TypedData.StringValue("leaf")) { child, _ ->
      TypedData.MapValue(mapOf("child" to child))
    }

  /** Returns [levels] lists, each holding only the next, around a `leaf` string. */
  private fun nestedLists(levels: Int): TypedData =
    (1..levels).fold<Int, TypedData>(TypedData.StringValue("leaf")) { child, _ ->
      TypedData.ListValue(listOf(child))
    }

  /** Returns how deep [node] nests through its only `child` or element, and the text at the end. */
  private fun innermostOf(node: JsonNode): Pair<Int, String> {
    var current = node
    var depth = 0
    while (current.isContainerNode) {
      current = if (current.isObject) current.get("child") else current.get(0)
      depth++
    }
    return depth to current.asText()
  }

  private fun userText(text: String) = Content(role = "user", parts = listOf(Part(text = text)))

  private fun modelText(text: String) = Content(role = "model", parts = listOf(Part(text = text)))

  private fun modelResponse(content: Content) = LlmResponse(content = content)

  /** Returns the response with which a callback answers a failed model call. */
  private fun fallbackResponse() =
    LlmResponse(
      content = modelText("fallback"),
      usageMetadata =
        UsageMetadata(promptTokenCount = 3, candidatesTokenCount = 4, totalTokenCount = 7),
      finishReason = FinishReason.STOP,
      modelVersion = "fallback-model-001",
    )

  /** Asserts that each completion row of one invocation closes the span its starting row opened. */
  private fun assertCompletionsCloseTheirStartingSpans(rows: List<Map<String, Any?>>) {
    for ((starting, completed) in
      listOf(
        "INVOCATION_STARTING" to "INVOCATION_COMPLETED",
        "AGENT_STARTING" to "AGENT_COMPLETED",
      )) {
      assertEquals(rows.ofType(starting)["span_id"], rows.ofType(completed)["span_id"])
      assertNotNull(rows.ofType(completed)["latency_ms"])
    }
    assertEquals(1, rows.map { it["trace_id"] }.toSet().size)
  }

  /**
   * Asserts that [closing] closes the call that [starting] opened under a parent span: it has the
   * span and the parent of the call, and the time that the call took.
   */
  private fun assertClosesItsCall(starting: Map<String, Any?>, closing: Map<String, Any?>) {
    assertEquals(starting["span_id"], closing["span_id"])
    assertNotNull(starting["parent_span_id"])
    assertEquals(starting["parent_span_id"], closing["parent_span_id"])
    assertTrue(latencyMs(closing, "total_ms") >= 0)
  }

  /**
   * Asserts that [response], an `LLM_RESPONSE` row, holds what [fallbackResponse] does and is
   * logged on the span of the call that [request], its `LLM_REQUEST` row, opened.
   */
  private fun assertIsTheFallbackOnTheSpanOfItsCall(
    request: Map<String, Any?>,
    response: Map<String, Any?>,
  ) {
    assertClosesItsCall(starting = request, closing = response)
    assertTrue(latencyMs(response, "time_to_first_token_ms") >= 0)
    assertEquals("text: 'fallback'", contentOf(response).get("response").asText())
    val attributes = attributesOf(response)
    assertEquals(7, attributes.at("/usage_metadata/total_token_count").asInt())
    assertEquals("STOP", attributes.get("finish_reason").asText())
    assertEquals("fallback-model-001", attributes.get("model_version").asText())
  }
}

/** A model that replays one scripted response per call. */
private class ScriptedModel(override val name: String, vararg responses: LlmResponse) : Model {
  private val script = ArrayDeque(responses.toList())

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
    flowOf(synchronized(script) { script.removeFirst() })
}

/** A model whose every call fails. */
private class FailingModel(override val name: String) : Model {
  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
    throw IllegalStateException("model unavailable")
  }
}

/**
 * A [RowWriter] that records every row it is given and answers with [results], then with success.
 * Each write first waits for [gate], if given, then throws [failure], if given; [close] waits for
 * [closeBlocker], if given.
 */
private class RecordingRowWriter(
  vararg results: WriteResult,
  private val gate: CompletableDeferred<Unit>? = null,
  private val failure: Exception? = null,
  private val closeBlocker: CountDownLatch? = null,
) : RowWriter {
  val rows = CopyOnWriteArrayList<Map<String, Any?>>()
  val closeCount = AtomicInteger()
  private val script = ArrayDeque(results.toList())

  override suspend fun write(rows: List<Map<String, Any?>>): WriteResult {
    this.rows += rows
    gate?.await()
    if (failure != null) throw failure
    return synchronized(script) { script.removeFirstOrNull() } ?: WriteResult.Written
  }

  override fun release() {}

  override fun close() {
    closeCount.incrementAndGet()
    closeBlocker?.await()
  }
}

private class TestOffloader(private val bucket: String = "my-bucket") : ContentOffloader {
  val paths = CopyOnWriteArrayList<String>()

  override suspend fun uploadContent(data: ByteArray, contentType: String, path: String): String {
    paths += path
    return "gs://$bucket/$path"
  }
}
