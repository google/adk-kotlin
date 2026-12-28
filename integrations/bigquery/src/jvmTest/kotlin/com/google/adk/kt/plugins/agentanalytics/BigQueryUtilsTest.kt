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

import com.google.cloud.bigquery.BigQuery
import com.google.cloud.bigquery.BigQueryException
import com.google.cloud.bigquery.Field
import com.google.cloud.bigquery.FieldList
import com.google.cloud.bigquery.JobException
import com.google.cloud.bigquery.QueryJobConfiguration
import com.google.cloud.bigquery.Schema
import com.google.cloud.bigquery.StandardSQLTypeName
import com.google.cloud.bigquery.StandardTableDefinition
import com.google.cloud.bigquery.Table
import com.google.cloud.bigquery.TableDefinition
import com.google.cloud.bigquery.TableId
import com.google.cloud.bigquery.TableInfo
import com.google.cloud.bigquery.TableResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class BigQueryUtilsTest {

  private val mockBigQuery = mock<BigQuery>()

  private val config =
    BigQueryLoggerConfig(
      projectId = "test-project",
      datasetId = "test_dataset",
      tableName = "test_table",
    )

  private fun capturedViewQueries(): List<String> {
    val captor = argumentCaptor<QueryJobConfiguration>()
    verify(mockBigQuery, atLeast(1)).query(captor.capture())
    return captor.allValues.map { it.query }
  }

  // Kept out of suspend bodies, since BigQuery.query declares InterruptedException (SuspendBlocks).
  private fun stubViewQueries(answer: () -> TableResult?) {
    whenever(mockBigQuery.query(any<QueryJobConfiguration>())).thenAnswer { answer() }
  }

  private fun stubViewQueriesWithSql(answer: (String) -> TableResult?) {
    whenever(mockBigQuery.query(any<QueryJobConfiguration>())).thenAnswer { invocation ->
      answer(invocation.getArgument<QueryJobConfiguration>(0).query)
    }
  }

  /**
   * Returns the most view queries that run at once while [create] creates the views on I/O threads.
   * Each query runs until one more than [limit] have started, or else for 100 ms.
   */
  @Suppress("CheckReturnValue")
  private fun mostQueriesAtOnce(limit: Int, create: suspend () -> Unit): Int {
    val twoRunning = CountDownLatch(2)
    val overTheLimit = CountDownLatch(limit + 1)
    val running = AtomicInteger()
    val mostRunning = AtomicInteger()
    stubViewQueries {
      mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
      twoRunning.countDown()
      overTheLimit.countDown()
      // A query that runs alone waits here for a second one, which queries run in turn never get.
      twoRunning.await(5, TimeUnit.SECONDS)
      overTheLimit.await(100, TimeUnit.MILLISECONDS)
      running.decrementAndGet()
      null
    }
    runBlocking(Dispatchers.IO) { create() }
    return mostRunning.get()
  }

  @Test
  fun createAnalyticsViews_createsOneFilteredViewPerEventType(): Unit = runBlocking {
    BigQueryUtils.createAnalyticsViews(mockBigQuery, config)

    val queries = capturedViewQueries()
    val viewNames = queries.map {
      Regex("""VIEW `test-project\.test_dataset\.(\w+)`""").find(it)!!.groupValues[1]
    }
    assertEquals(23, viewNames.size)
    assertEquals(viewNames.size, viewNames.toSet().size)
    assertTrue("v_llm_request" in viewNames)
    assertTrue("v_tool_completed" in viewNames)
    for (query in queries) {
      assertTrue(Regex("""FROM\s+`test-project\.test_dataset\.test_table`""") in query, query)
      assertTrue("event_id" in query, query)
    }
    val llmRequest = queries.single { "v_llm_request`" in it }
    assertTrue("event_type = '${EventType.LLM_REQUEST}'" in llmRequest)
    assertTrue("JSON_VALUE(attributes, '$.model') AS model" in llmRequest)
  }

  @Test
  fun createAnalyticsViews_usesConfiguredViewPrefix(): Unit = runBlocking {
    BigQueryUtils.createAnalyticsViews(mockBigQuery, config.copy(viewPrefix = "adk"))

    val queries = capturedViewQueries()
    assertTrue(queries.all { "`test-project.test_dataset.adk_" in it })
  }

  @Test
  fun createAnalyticsViews_unsafeIdentifier_skipsAllViews() {
    val unsafeConfigs =
      listOf(
        config.copy(projectId = "p`; DROP TABLE x; --"),
        config.copy(projectId = "Example.com:proj"),
        config.copy(projectId = "bad/domain:proj"),
        config.copy(datasetId = "d.s"),
        config.copy(tableName = "t name"),
        config.copy(viewPrefix = "v`"),
      )

    runBlocking {
      for (unsafe in unsafeConfigs) BigQueryUtils.createAnalyticsViews(mockBigQuery, unsafe)
    }

    verify(mockBigQuery, never()).query(any<QueryJobConfiguration>())
  }

  @Test
  fun createAnalyticsViews_queryFailure_continuesWithRemainingViews(): Unit = runBlocking {
    stubViewQueries { throw BigQueryException(500, "boom") }

    BigQueryUtils.createAnalyticsViews(mockBigQuery, config)

    val queries = capturedViewQueries()
    assertTrue(queries.size > 1)
    assertTrue(queries.any { "v_tool_completed`" in it })
  }

  @Test
  fun createAnalyticsViews_interrupted_stopsAndPropagatesWithoutReinterrupting(): Unit =
    runBlocking {
      stubViewQueries { throw InterruptedException() }

      assertFailsWith<InterruptedException> {
        BigQueryUtils.createAnalyticsViews(mockBigQuery, config)
      }

      assertFalse(Thread.interrupted())
      assertEquals(1, capturedViewQueries().size)
    }

  @Test
  fun createAnalyticsViews_cancelled_stopsBeforeTheNextView(): Unit = runBlocking {
    val creating =
      launch(start = CoroutineStart.LAZY) {
        BigQueryUtils.createAnalyticsViews(mockBigQuery, config)
      }
    stubViewQueries {
      creating.cancel()
      null
    }

    creating.join()

    assertTrue(creating.isCancelled)
    assertEquals(1, capturedViewQueries().size)
  }

  @Test
  fun createAnalyticsViews_cancelled_handsItsDispatcherNoFurtherTask(): Unit = runBlocking {
    val tasks = AtomicInteger()
    // Runs each task at once, so that no view is waited for when the caller is cancelled.
    val direct = Executor { task ->
      tasks.incrementAndGet()
      task.run()
    }
    val creating =
      launch(direct.asCoroutineDispatcher(), start = CoroutineStart.LAZY) {
        BigQueryUtils.createAnalyticsViews(mockBigQuery, config)
      }
    stubViewQueries {
      creating.cancel()
      tasks.set(0)
      null
    }

    creating.join()

    assertTrue(creating.isCancelled)
    assertEquals(0, tasks.get())
  }

  @Test
  fun createAnalyticsViews_runsAsManyQueriesAtOnceAsTheLimitAllows() {
    val mostAtOnce =
      mostQueriesAtOnce(limit = 2) {
        BigQueryUtils.createAnalyticsViews(mockBigQuery, config, maxConcurrency = 2)
      }

    assertEquals(2, mostAtOnce)
    assertEquals(23, capturedViewQueries().size)
  }

  @Test
  fun createAnalyticsViews_byDefault_runsAtMostFourQueriesAtOnce() {
    val mostAtOnce =
      mostQueriesAtOnce(limit = 4) { BigQueryUtils.createAnalyticsViews(mockBigQuery, config) }

    assertTrue(mostAtOnce in 2..4, "ran $mostAtOnce queries at once")
  }

  @Test
  fun createAnalyticsViews_viewsRejectedByTheDispatcher_doNotHoldUpTheOthers(): Unit = runBlocking {
    val thread = Executors.newSingleThreadExecutor()
    val dispatches = AtomicInteger()
    // Runs the caller, then rejects the first two views, as many as may be created at once.
    val rejecting = Executor { task ->
      if (dispatches.incrementAndGet() in 2..3) throw RejectedExecutionException("rejected")
      thread.execute(task)
    }
    try {
      withTimeout(5.seconds) {
        withContext(rejecting.asCoroutineDispatcher()) {
          BigQueryUtils.createAnalyticsViews(mockBigQuery, config, maxConcurrency = 2)
        }
      }
    } finally {
      thread.shutdown()
    }

    assertEquals(23 - 2, capturedViewQueries().size)
  }

  @Test
  fun createAnalyticsViews_filtersEventTypesAndReportsOnlySucceededViews(): Unit = runBlocking {
    val requested = setOf(EventType.LLM_REQUEST, EventType.TOOL_COMPLETED, EventType.AGENT_RESPONSE)
    stubViewQueriesWithSql { sql ->
      when {
        "v_llm_request`" in sql -> throw BigQueryException(500, "boom")
        "v_tool_completed`" in sql -> throw mock<JobException>()
        else -> null
      }
    }
    val created = mutableListOf<String>()

    BigQueryUtils.createAnalyticsViews(
      mockBigQuery,
      config,
      eventTypes = requested,
      onViewCreated = { created += it },
    )

    assertEquals(3, capturedViewQueries().size)
    assertEquals(listOf(EventType.AGENT_RESPONSE), created)
  }

  @Test
  fun maybeUpgradeSchema_noDefinition_returnsTrueWithoutUpdate() {
    val table = mock<Table>()

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table))
    verify(mockBigQuery, never()).update(any<TableInfo>())
  }

  @Test
  fun maybeUpgradeSchema_schemaUpToDate_returnsTrueWithoutUpdate() {
    val table = tableWith(desiredFields())

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))
    verify(mockBigQuery, never()).update(any<TableInfo>())
  }

  @Test
  fun maybeUpgradeSchema_missingColumn_appendsItAndKeepsExistingColumns() {
    val customField = Field.of("custom_col", StandardSQLTypeName.STRING)
    val existing = desiredFields().filter { it.name != "event_id" } + customField
    val table = tableWith(existing, labels = mapOf("team" to "adk"))

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))

    verify(mockBigQuery).update(table.updated)
    val merged = table.capturedSchema().fields.map { it.name }
    assertEquals(existing.map { it.name } + "event_id", merged)
    assertEquals(
      mapOf(
        "team" to "adk",
        BigQuerySchema.SCHEMA_VERSION_LABEL_KEY to BigQuerySchema.SCHEMA_VERSION,
      ),
      table.capturedLabels(),
    )
  }

  @Test
  fun maybeUpgradeSchema_missingNestedField_mergesItIntoTheRecordInPlace() {
    val existing =
      desiredFields().map { field ->
        if (field.name != "content_parts") {
          field
        } else {
          val subFields = field.subFields.filter { it.name != "storage_mode" }
          field.toBuilder().setType(StandardSQLTypeName.STRUCT, FieldList.of(subFields)).build()
        }
      }
    val table = tableWith(existing)

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))

    val merged = table.capturedSchema().fields
    assertEquals(existing.map { it.name }, merged.map { it.name })
    val contentParts = merged.get("content_parts")
    assertEquals(Field.Mode.REPEATED, contentParts.mode)
    assertEquals("storage_mode", contentParts.subFields.last().name)
    assertEquals(
      desiredFields().single { it.name == "content_parts" }.subFields.map { it.name }.toSet(),
      contentParts.subFields.map { it.name }.toSet(),
    )
  }

  @Test
  fun maybeUpgradeSchema_columnsInAnotherCase_areMatchedAndKeepTheirCase() {
    fun upper(field: Field): Field {
      val builder = field.toBuilder().setName(field.name.uppercase())
      val subFields = field.subFields ?: return builder.build()
      return builder
        .setType(StandardSQLTypeName.STRUCT, FieldList.of(subFields.map(::upper)))
        .build()
    }
    val existing = desiredFields().filter { it.name != "event_id" }.map(::upper)
    val table = tableWith(existing)

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))

    val merged = table.capturedSchema().fields
    assertEquals(existing.map { it.name } + "event_id", merged.map { it.name })
    assertEquals(existing.single { it.name == "CONTENT_PARTS" }, merged.get("CONTENT_PARTS"))
  }

  @Test
  fun maybeUpgradeSchema_updateFails_returnsFalse() {
    val table = tableWith(desiredFields().filter { it.name != "event_id" })
    whenever(mockBigQuery.update(any<TableInfo>())).thenThrow(BigQueryException(403, "denied"))

    assertFalse(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))
  }

  @Test
  fun maybeUpgradeSchema_newerSchemaLabel_isKept() {
    val newer = mapOf(BigQuerySchema.SCHEMA_VERSION_LABEL_KEY to "99")
    val table = tableWith(desiredFields().filter { it.name != "event_id" }, labels = newer)

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))

    assertEquals(newer, table.capturedLabels())
  }

  @Test
  fun maybeUpgradeSchema_olderOrUnreadableSchemaLabel_isRaised() {
    for (label in listOf("1", "not-a-number")) {
      val labels = mapOf(BigQuerySchema.SCHEMA_VERSION_LABEL_KEY to label)
      val table = tableWith(desiredFields().filter { it.name != "event_id" }, labels = labels)

      assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))

      assertEquals(
        mapOf(BigQuerySchema.SCHEMA_VERSION_LABEL_KEY to BigQuerySchema.SCHEMA_VERSION),
        table.capturedLabels(),
      )
    }
  }

  @Test
  fun maybeUpgradeSchema_incompatibleColumns_warnsAndLeavesThemAlone() {
    val drifted =
      desiredFields().map { field ->
        when (field.name) {
          "event_type" -> field.toBuilder().setType(StandardSQLTypeName.INT64).build()
          "agent" -> field.toBuilder().setMode(Field.Mode.REPEATED).build()
          else -> field
        }
      }
    val table = tableWith(drifted)

    val warnings = warningsDuring {
      assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))
    }

    assertEquals(2, warnings.size)
    assertTrue(warnings.any { "'event_type'" in it })
    assertTrue(warnings.any { "'agent'" in it })
    verify(mockBigQuery, never()).update(any<TableInfo>())
  }

  @Test
  fun createAnalyticsViews_readTheKeysThePluginWrites(): Unit = runBlocking {
    BigQueryUtils.createAnalyticsViews(mockBigQuery, config)

    val queries = capturedViewQueries()
    for ((view, column) in
      listOf(
        "v_agent_starting" to "AS agent_instruction",
        "v_agent_response" to "JSON_VALUE(content, '$.response') AS response_text",
        "v_tool_paused" to "JSON_VALUE(attributes, '$.adk.pause_kind') AS pause_kind",
        "v_tool_completed" to
          "JSON_VALUE(attributes, '$.adk.function_call_id') AS function_call_id",
        "v_invocation_error" to "JSON_VALUE(content, '$.error_traceback') AS error_traceback",
        "v_a2a_interaction" to "AS a2a_response",
        "v_agent_error" to "JSON_VALUE(content, '$.error_traceback') AS error_traceback",
        "v_agent_transfer" to "JSON_VALUE(content, '$.to_agent') AS to_agent",
        "v_event_compaction" to "JSON_QUERY(content, '$.compacted_content') AS compacted_content",
        "v_agent_state_checkpoint" to "JSON_QUERY(content, '$.agent_state') AS agent_state",
      )) {
      assertTrue(column in queries.single { "$view`" in it }, view)
    }
  }

  @Test
  fun createAnalyticsViews_agentEventViews_selectTheirColumnsAfterTheCommonOnes(): Unit =
    runBlocking {
      BigQueryUtils.createAnalyticsViews(mockBigQuery, config)

      val queries = capturedViewQueries()
      val columnsByView =
        mapOf(
          EventType.AGENT_ERROR to
            listOf(
              "CAST(JSON_VALUE(latency_ms, '$.total_ms') AS INT64) AS total_ms",
              "JSON_VALUE(content, '$.error_traceback') AS error_traceback",
            ),
          EventType.AGENT_TRANSFER to
            listOf(
              "JSON_VALUE(content, '$.from_agent') AS from_agent",
              "JSON_VALUE(content, '$.to_agent') AS to_agent",
              "JSON_VALUE(attributes, '$.adk.source_event_id') AS source_event_id",
            ),
          EventType.EVENT_COMPACTION to
            listOf(
              "CAST(JSON_VALUE(content, '$.start_timestamp') AS FLOAT64) AS start_seconds",
              "CAST(JSON_VALUE(content, '$.end_timestamp') AS FLOAT64) AS end_seconds",
              "TIMESTAMP_MICROS(CAST(CAST(JSON_VALUE(content, '$.start_timestamp') AS FLOAT64)" +
                " * 1000000 AS INT64)) AS window_start",
              "TIMESTAMP_MICROS(CAST(CAST(JSON_VALUE(content, '$.end_timestamp') AS FLOAT64)" +
                " * 1000000 AS INT64)) AS window_end",
              "JSON_QUERY(content, '$.compacted_content') AS compacted_content",
            ),
          EventType.AGENT_STATE_CHECKPOINT to
            listOf(
              "JSON_QUERY(content, '$.agent_state') AS agent_state",
              "JSON_TYPE(JSON_QUERY(content, '$.agent_state')) AS agent_state_type",
              "SAFE_CAST(JSON_VALUE(content, '$.end_of_agent') AS BOOL) AS end_of_agent",
              "JSON_VALUE(attributes, '$.adk.source_event_id') AS source_event_id",
            ),
        )

      for ((eventType, columns) in columnsByView) {
        val view = "v_${eventType.lowercase()}"
        val query = queries.single { "$view`" in it }
        assertEquals(COMMON_VIEW_COLUMNS + columns, selectedColumns(query), view)
        assertTrue(query.trimEnd().endsWith("event_type = '$eventType'"), view)
      }
      // Fractional seconds of a compaction window survive, which TIMESTAMP_SECONDS would drop.
      assertFalse("TIMESTAMP_SECONDS" in queries.single { "v_event_compaction`" in it })
    }

  @Test
  fun createAnalyticsViews_domainScopedProjectId_createsViews(): Unit = runBlocking {
    BigQueryUtils.createAnalyticsViews(
      mockBigQuery,
      config.copy(projectId = "example.com:my-project"),
    )

    val queries = capturedViewQueries()
    assertTrue(queries.all { "`example.com:my-project.test_dataset.v_" in it })
    assertTrue(queries.all { "`example.com:my-project.test_dataset.test_table`" in it })
  }

  @Test
  fun maybeUpgradeSchema_missingRequiredAndNestedStructFields_relaxesRequiredToNullable() {
    assertEquals(Field.Mode.REQUIRED, desiredFields().single { it.name == "timestamp" }.mode)
    val desiredObjectRef =
      desiredFields()
        .single { it.name == "content_parts" }
        .subFields
        .single { it.name == "object_ref" }
    val existing =
      desiredFields()
        .filter { it.name != "timestamp" }
        .map { field ->
          if (field.name != "content_parts") {
            field
          } else {
            val subFields = field.subFields.filter { it.name != "object_ref" }
            field.toBuilder().setType(StandardSQLTypeName.STRUCT, FieldList.of(subFields)).build()
          }
        }
    val table = tableWith(existing)

    assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table))

    val merged = table.capturedSchema().fields
    assertEquals(Field.Mode.NULLABLE, merged.single { it.name == "timestamp" }.mode)
    val objectRef =
      merged.single { it.name == "content_parts" }.subFields.single { it.name == "object_ref" }
    assertEquals(StandardSQLTypeName.STRUCT, objectRef.type.standardType)
    assertEquals(Field.Mode.NULLABLE, objectRef.mode)
    assertEquals(desiredObjectRef.subFields.map { it.name }, objectRef.subFields.map { it.name })
  }

  @Test
  fun maybeUpgradeSchema_relaxesAddedFieldModeButKeepsSubfieldsOfNewStruct() {
    val existing = desiredFields()
    val requiredNote =
      Field.newBuilder("note", StandardSQLTypeName.STRING).setMode(Field.Mode.REQUIRED).build()
    val requiredUri =
      Field.newBuilder("uri", StandardSQLTypeName.STRING).setMode(Field.Mode.REQUIRED).build()
    val newStruct =
      Field.newBuilder("new_struct", StandardSQLTypeName.STRUCT, FieldList.of(requiredUri))
        .setMode(Field.Mode.REQUIRED)
        .build()
    val requiredLeaf =
      Field.newBuilder("leaf", StandardSQLTypeName.STRING).setMode(Field.Mode.REQUIRED).build()
    val requiredInner =
      Field.newBuilder("inner", StandardSQLTypeName.STRUCT, FieldList.of(requiredLeaf))
        .setMode(Field.Mode.REQUIRED)
        .build()
    val outer =
      Field.newBuilder("outer", StandardSQLTypeName.STRUCT, FieldList.of(requiredInner))
        .setMode(Field.Mode.REPEATED)
        .build()
    // note joins the existing content_parts STRUCT; new_struct and outer are new columns.
    val desired =
      FieldList.of(
        existing.map { field ->
          if (field.name != "content_parts") {
            field
          } else {
            val subFields = FieldList.of(field.subFields + requiredNote)
            field.toBuilder().setType(StandardSQLTypeName.STRUCT, subFields).build()
          }
        } + newStruct + outer
      )
    val table = tableWith(existing)

    val warnings = warningsDuring {
      assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, table.table, desired))
    }

    assertEquals(emptyList(), warnings)
    val merged = table.capturedSchema().fields
    val note = merged.single { it.name == "content_parts" }.subFields.single { it.name == "note" }
    assertEquals(Field.Mode.NULLABLE, note.mode)
    val addedStruct = merged.single { it.name == "new_struct" }
    assertEquals(Field.Mode.NULLABLE, addedStruct.mode)
    assertEquals(Field.Mode.REQUIRED, addedStruct.subFields.single().mode)
    val addedOuter = merged.single { it.name == "outer" }
    assertEquals(Field.Mode.REPEATED, addedOuter.mode)
    val addedInner = addedOuter.subFields.single()
    assertEquals(Field.Mode.REQUIRED, addedInner.mode)
    assertEquals(Field.Mode.REQUIRED, addedInner.subFields.single().mode)

    // The upgraded table has nothing left to add, and its relaxed fields are not drift.
    val upgraded = tableWith(merged.toList())
    val recheckWarnings = warningsDuring {
      assertTrue(BigQueryUtils.maybeUpgradeSchema(mockBigQuery, upgraded.table, desired))
    }

    assertEquals(emptyList(), recheckWarnings)
    verify(mockBigQuery).update(any<TableInfo>())
  }

  private fun desiredFields(): List<Field> = BigQuerySchema.getEventsSchema().fields.toList()

  // The columns that a view query selects, in order.
  private fun selectedColumns(query: String): List<String> =
    query.substringAfter("SELECT").substringBefore("FROM").split(",\n").map { it.trim() }

  /** Returns the WARNING messages [BigQueryUtils] logs while [block] runs. */
  private fun warningsDuring(block: () -> Unit): List<String> {
    val messages = mutableListOf<String>()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord?) {
          if (record?.level == Level.WARNING) messages += SimpleFormatter().formatMessage(record)
        }

        override fun flush() {}

        override fun close() {}
      }
    val julLogger = Logger.getLogger(BigQueryUtils::class.java.name)
    julLogger.addHandler(handler)
    try {
      block()
    } finally {
      julLogger.removeHandler(handler)
    }
    return messages
  }

  /** A mocked table whose builder records the definition and labels passed to it. */
  private class MockedTable(val table: Table, val builder: Table.Builder, val updated: Table) {
    fun capturedSchema(): Schema {
      val captor = argumentCaptor<TableDefinition>()
      verify(builder).setDefinition(captor.capture())
      return (captor.firstValue as StandardTableDefinition).schema!!
    }

    fun capturedLabels(): Map<String, String> {
      val captor = argumentCaptor<Map<String, String>>()
      verify(builder).setLabels(captor.capture())
      return captor.firstValue
    }
  }

  private fun tableWith(fields: List<Field>, labels: Map<String, String>? = null): MockedTable {
    val table = mock<Table>()
    val builder = mock<Table.Builder>()
    val updated = mock<Table>()
    whenever(table.getDefinition<StandardTableDefinition>())
      .thenReturn(StandardTableDefinition.of(Schema.of(fields)))
    whenever(table.labels).thenReturn(labels)
    whenever(table.tableId).thenReturn(TableId.of("test-project", "test_dataset", "test_table"))
    whenever(table.toBuilder()).thenReturn(builder)
    whenever(builder.setDefinition(any())).thenReturn(builder)
    whenever(builder.setLabels(any())).thenReturn(builder)
    whenever(builder.build()).thenReturn(updated)
    return MockedTable(table, builder, updated)
  }

  private companion object {
    val COMMON_VIEW_COLUMNS =
      listOf(
        "timestamp",
        "event_id",
        "event_type",
        "agent",
        "session_id",
        "invocation_id",
        "user_id",
        "trace_id",
        "span_id",
        "parent_span_id",
        "status",
        "error_message",
        "is_truncated",
      )
  }
}
