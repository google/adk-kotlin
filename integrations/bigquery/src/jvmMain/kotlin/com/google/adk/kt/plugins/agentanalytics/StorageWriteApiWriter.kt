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

import com.google.adk.kt.logging.LoggerFactory
import com.google.api.core.ApiFuture
import com.google.api.core.ApiFutureCallback
import com.google.api.core.ApiFutures
import com.google.api.gax.batching.FlowControlSettings
import com.google.api.gax.batching.FlowController
import com.google.api.gax.core.FixedCredentialsProvider
import com.google.api.gax.rpc.ApiException
import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.auth.Credentials
import com.google.auth.Retryable
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse
import com.google.cloud.bigquery.storage.v1.BigQueryWriteClient
import com.google.cloud.bigquery.storage.v1.BigQueryWriteSettings
import com.google.cloud.bigquery.storage.v1.Exceptions
import com.google.cloud.bigquery.storage.v1.JsonStreamWriter
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** An open stream that appends JSON rows to the events table. */
internal interface RowStream : AutoCloseable {
  /** Whether the stream can no longer append, so that a new one has to be opened. */
  val isClosed: Boolean

  fun append(rows: JsonArray): ApiFuture<AppendRowsResponse>
}

/**
 * Writes rows to the events table's default stream with the BigQuery Storage Write API, packing
 * them into requests of [softMaxBatchBytes] of JSON and dropping a row over [maxRowBytes].
 *
 * [openStream] opens a stream, blocking on network calls, and is called again once a stream closes.
 * [onClose] releases what the streams share, such as their client, and may run more than once;
 * [closeExecutor] runs the closes of released streams, which can block for minutes.
 */
internal class StorageWriteApiWriter(
  private val openStream: () -> RowStream,
  private val onClose: () -> Unit = {},
  private val appendTimeout: Duration = APPEND_TIMEOUT,
  private val softMaxBatchBytes: Int = SOFT_MAX_BATCH_BYTES,
  private val maxRowBytes: Int = MAX_ROW_BYTES,
  private val closeExecutor: Executor = STREAM_CLOSE_EXECUTOR,
) : RowWriter {
  private val lock = Any()
  // Written by the batch writer and by close.
  @Volatile private var stream: RowStream? = null
  @Volatile private var closed = false

  /** A row, its JSON form and the size of that form in UTF-8 bytes. */
  private class SerializedRow(val row: Map<String, Any?>, val json: JsonElement, val bytes: Int)

  /** How the rows of a batch of [batchSize] end: written, dropped or left for another attempt. */
  private class BatchOutcome(private val batchSize: Int) {
    private val dropped = mutableMapOf<String, Int>()
    private val retryRows = mutableListOf<Map<String, Any?>>()
    private var written = 0
    // Whether a failure that the later requests would meet too has ended the batch.
    private var isEnded = false
    // Why the rows not appended by then are dropped, or null if they wait for another attempt.
    private var restDropReason: String? = null

    /** The number of rows that have not ended yet. */
    val unsettled: Int
      get() = batchSize - written - dropped.values.sum() - retryRows.size

    /** Whether no row has ended yet. */
    val isUntouched: Boolean
      get() = unsettled == batchSize

    fun markWritten(count: Int) {
      written += count
    }

    fun drop(reason: String, count: Int) {
      dropped[reason] = (dropped[reason] ?: 0) + count
    }

    /**
     * Ends the batch with a failure of [rows] that the rows not appended yet would meet too: all
     * are dropped for [dropReason] or, if it is null, left for another attempt.
     */
    fun end(rows: List<SerializedRow>, dropReason: String?) {
      isEnded = true
      restDropReason = dropReason
      settle(rows)
    }

    /** Ends [rows] as the failure that ended the batch says, or returns false if none has. */
    fun settleIfEnded(rows: List<SerializedRow>): Boolean {
      if (!isEnded) return false
      settle(rows)
      return true
    }

    private fun settle(rows: List<SerializedRow>) {
      val reason = restDropReason
      if (reason == null) for (row in rows) retryRows.add(row.row) else drop(reason, rows.size)
    }

    /** Returns the result of the batch, partial only if its rows end differently. */
    fun toWriteResult(): WriteResult =
      when {
        dropped.isEmpty() && retryRows.isEmpty() -> WriteResult.Written
        dropped.isEmpty() && retryRows.size == batchSize -> WriteResult.Retryable
        retryRows.isEmpty() && dropped.size == 1 && dropped.values.single() == batchSize ->
          WriteResult.Dropped(dropped.keys.single())
        else -> WriteResult.Partial(dropped.toMap(), retryRows.toList())
      }
  }

  override suspend fun write(rows: List<Map<String, Any?>>): WriteResult {
    val outcome = BatchOutcome(rows.size)
    for (request in packRequests(serialize(rows, outcome))) {
      appendRequest(request, allowRowIsolation = true, outcome)
    }
    return outcome.toWriteResult()
  }

  // Closing waits for any request the stream still holds, which can take minutes.
  override fun release() {
    val idle = takeStream() ?: return
    try {
      closeExecutor.execute { idle.closeQuietly() }
    } catch (e: RejectedExecutionException) {
      logger.warn { "Too many BigQuery write streams are closing; left one open." }
    }
  }

  // Blocks, unlike release(), so that callers decide how long to wait for in-flight rows.
  override fun close() {
    closed = true
    takeStream()?.closeQuietly()
    onClose()
  }

  // Serializes each row once and drops the rows that no request can hold.
  private fun serialize(rows: List<Map<String, Any?>>, outcome: BatchOutcome): List<SerializedRow> {
    val serialized = ArrayList<SerializedRow>(rows.size)
    var tooLarge = 0
    var largestBytes = 0L
    for (row in rows) {
      val json = toJson(row)
      val bytes = utf8ByteLength(json.toString())
      // The limit bounds a request that holds the row alone, so the brackets count.
      val requestBytes = bytes.toLong() + ARRAY_BRACKET_BYTES
      if (requestBytes > maxRowBytes) {
        tooLarge++
        largestBytes = max(largestBytes, requestBytes)
      } else {
        serialized.add(SerializedRow(row, json, bytes))
      }
    }
    if (tooLarge > 0) {
      outcome.drop(BatchProcessor.ROW_TOO_LARGE, tooLarge)
      logger.error {
        "Dropped $tooLarge BigQuery analytics row(s) over the row limit of $maxRowBytes bytes; " +
          "the largest takes $largestBytes bytes."
      }
    }
    return serialized
  }

  // Packs the rows in order into JSON arrays of at most softMaxBatchBytes; a larger row is alone.
  private fun packRequests(rows: List<SerializedRow>): List<List<SerializedRow>> {
    val requests = mutableListOf<List<SerializedRow>>()
    var request = mutableListOf<SerializedRow>()
    var requestBytes = ARRAY_BRACKET_BYTES.toLong()
    for (row in rows) {
      // A comma separates the row from the one before it.
      if (request.isNotEmpty() && requestBytes + 1 + row.bytes > softMaxBatchBytes) {
        requests.add(request)
        request = mutableListOf()
        requestBytes = ARRAY_BRACKET_BYTES.toLong()
      }
      requestBytes += row.bytes + if (request.isEmpty()) 0 else 1
      request.add(row)
    }
    if (request.isNotEmpty()) requests.add(request)
    return requests
  }

  /**
   * Appends [rows] in one request and records in [outcome] how they end, unless a failure of an
   * earlier request already ended the batch for them.
   *
   * A request that is rejected for its size is appended as two, and one that is rejected for rows
   * it names is, if [allowRowIsolation], appended once more without them.
   */
  private suspend fun appendRequest(
    rows: List<SerializedRow>,
    allowRowIsolation: Boolean,
    outcome: BatchOutcome,
  ) {
    if (outcome.settleIfEnded(rows)) return
    val response =
      try {
        val future = currentStream().append(toJsonArray(rows))
        withTimeoutOrNull(appendTimeout) { future.await() }
      } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        recover(e, rows, allowRowIsolation, outcome)
        return
      } catch (e: Exception) {
        recover(e, rows, allowRowIsolation, outcome)
        return
      }
    if (response != null) {
      outcome.markWritten(rows.size)
      return
    }
    // The stalled stream may still write the rows, which the next attempt appends to a new one.
    release()
    logger.warn {
      "BigQuery append of ${rows.size} row(s) timed out after $appendTimeout; left them for " +
        "another attempt."
    }
    outcome.end(rows, dropReason = null)
  }

  // Handles the failed append of [rows] as [appendRequest] describes, without logging the message.
  private suspend fun recover(
    error: Exception,
    rows: List<SerializedRow>,
    allowRowIsolation: Boolean,
    outcome: BatchOutcome,
  ) {
    if (error is Exceptions.AppendSerializationError) {
      val invalid = error.rowIndexToErrorMessage.keys
      val canIsolate =
        invalid.isNotEmpty() && invalid.size < rows.size && invalid.all { it in rows.indices }
      if (allowRowIsolation && canIsolate) {
        logger.error {
          "BigQuery rejected ${invalid.size} of ${rows.size} row(s) that do not match the table " +
            "schema; dropped them and appended the others again."
        }
        outcome.drop(BatchProcessor.NON_RETRYABLE, invalid.size)
        val valid = rows.filterIndexed { index, _ -> index !in invalid }
        appendRequest(valid, allowRowIsolation = false, outcome)
        return
      }
    } else if (isOversizedRequest(error)) {
      if (rows.size == 1) {
        val bytes = rows.single().bytes
        logger.error { "BigQuery rejected a row of $bytes bytes of JSON for its size; dropped it." }
        outcome.drop(BatchProcessor.ROW_TOO_LARGE, 1)
        return
      }
      logger.warn {
        "BigQuery rejected a request of ${rows.size} row(s) for its size; appending it as two."
      }
      val half = rows.size / 2
      appendRequest(rows.subList(0, half), allowRowIsolation, outcome)
      appendRequest(rows.subList(half, rows.size), allowRowIsolation, outcome)
      return
    }
    // Such a failure meets the rows not appended yet too, so it counts them as dropped.
    val isBatchFailure = isBatchFailure(error)
    val reason = dropReason(error, if (isBatchFailure) outcome.unsettled else rows.size)
    when {
      // The next attempt appends the rest of the batch after these rows, in their order.
      reason == null -> outcome.end(rows, dropReason = null)
      reason == BatchProcessor.UNEXPECTED_ERROR -> {
        // Left to the caller while it can still count the whole batch as failed.
        if (outcome.isUntouched) throw error
        logger.error {
          "BigQuery write failed (${error::class.simpleName}); dropped the ${outcome.unsettled} " +
            "row(s) of the batch that were not written."
        }
        outcome.end(rows, reason)
      }
      isBatchFailure -> outcome.end(rows, reason)
      else -> outcome.drop(reason, rows.size)
    }
  }

  private fun currentStream(): RowStream {
    val open = stream
    if (open != null && !open.isClosed) return open
    takeStream()?.closeQuietly()
    check(!closed) { "The BigQuery writer is closed." }
    val opened =
      try {
        openStream()
      } catch (e: Exception) {
        // Close may have run while the open created the client.
        if (closed) onClose()
        throw e
      }
    // A stream opened while close runs must not stay open, nor the client it may have created.
    synchronized(lock) {
      if (!closed) {
        stream = opened
        return opened
      }
    }
    opened.closeQuietly()
    onClose()
    error("The BigQuery writer is closed.")
  }

  // Takes the stream under the lock, so that each stream is closed once.
  private fun takeStream(): RowStream? =
    synchronized(lock) {
      val taken = stream
      stream = null
      taken
    }

  private fun RowStream.closeQuietly() {
    try {
      close()
    } catch (e: Exception) {
      logger.debug { "Closing a BigQuery write stream failed: ${e::class.simpleName}" }
    }
  }

  companion object {
    // Bounds one append or stream open, so that a stalled connection cannot hold up the writer.
    private val APPEND_TIMEOUT = 30.seconds

    // Bounds on the JSON of a request and of a row, kept under the size of request the API takes.
    private const val SOFT_MAX_BATCH_BYTES = 8 * 1024 * 1024
    private const val MAX_ROW_BYTES = 9 * 1024 * 1024
    // The brackets of the JSON array that holds the rows of a request.
    private const val ARRAY_BRACKET_BYTES = 2

    // Substrings of gRPC RESOURCE_EXHAUSTED errors caused by a request over the size limit.
    private val GRPC_OVERSIZED_MARKERS =
      listOf("larger than max", "message too large", "exceeds maximum size")
    // Substrings of client and service INVALID_ARGUMENT errors caused by a request over the limit.
    private val OVERSIZED_REQUEST_MARKERS = listOf("too large", "larger than max")

    // Failures that every request of a batch would meet, such as a missing table or credentials.
    private val BATCH_FAILURE_CODES =
      setOf(Status.Code.PERMISSION_DENIED, Status.Code.NOT_FOUND, Status.Code.UNAUTHENTICATED)

    private val RETRYABLE_CODES =
      setOf(
        Status.Code.ABORTED,
        Status.Code.DEADLINE_EXCEEDED,
        Status.Code.INTERNAL,
        Status.Code.UNAVAILABLE,
        Status.Code.RESOURCE_EXHAUSTED,
      )

    // Substrings of the I/O errors raised when no credentials can be loaded, which no retry fixes.
    private val PERMANENT_CREDENTIAL_MARKERS =
      listOf("default credentials were not found", "error reading credential file")
    // Bounds the walk of an error's causes, which may form a cycle.
    private const val MAX_CAUSE_DEPTH = 16

    // Closes released streams; apart from the closes of writers, so that it cannot hold those up.
    private val STREAM_CLOSE_EXECUTOR: Executor =
      newCloseExecutor("bigquery-analytics-stream-close")

    private val logger = LoggerFactory.getLogger(StorageWriteApiWriter::class)

    /**
     * Returns a writer to [config]'s table that creates its client on the first write, with
     * [credentials] or, if they are null, Application Default Credentials.
     */
    fun create(config: BigQueryLoggerConfig, credentials: Credentials?): StorageWriteApiWriter {
      val streamName =
        "projects/${config.projectId}/datasets/${config.datasetId}/tables/${config.tableName}" +
          "/streams/_default"
      val client = lazy { BigQueryWriteClient.create(clientSettings(credentials)) }
      return StorageWriteApiWriter(
        openStream = { JsonRowStream(createJsonStreamWriter(streamName, client.value)) },
        onClose = { if (client.isInitialized()) client.value.close() },
      )
    }

    /**
     * Returns the trace id that identifies this plugin as the writer, in the `name:id` form the
     * client requires. Visible for tests.
     */
    fun traceId(): String = "${BigQueryUtils.getVersionHeaderValue()}:${UUID.randomUUID()}"

    /**
     * Returns why [error] drops the rows, or null if another attempt may write them; an error that
     * is no failure of a write drops them as unexpected. Logs codes, counts and I/O messages, never
     * row content or the message of a credential failure.
     */
    private fun dropReason(error: Throwable, rowCount: Int): String? {
      val code = statusCode(error)
      return when {
        error is Exceptions.AppendSerializationError -> {
          logger.error {
            "BigQuery rejected ${error.rowIndexToErrorMessage.size} of $rowCount row(s) that do " +
              "not match the table schema; dropped all of them."
          }
          BatchProcessor.NON_RETRYABLE
        }
        error is Exceptions.SchemaMismatchedException -> {
          logger.error {
            "BigQuery schema mismatch: the table lacks columns this plugin writes. Turn on " +
              "autoSchemaUpgrade or add the columns; dropped $rowCount row(s)."
          }
          BatchProcessor.NON_RETRYABLE
        }
        // The next attempt opens a new stream.
        error is Exceptions.StreamWriterClosedException -> null
        // Checked before the status and the I/O failure that may wrap it.
        isPermanentAuthFailure(error) -> {
          // The message may name a credential file, so only the class is logged.
          logger.error {
            "BigQuery write failed for credentials that no retry can fix " +
              "(${error::class.simpleName}); dropped $rowCount row(s)."
          }
          BatchProcessor.NON_RETRYABLE
        }
        code != null -> fromStatus(code, rowCount)
        // Such as a connection that fails while a write client is created.
        error is IOException -> {
          if (hasAuthCause(error)) {
            // The message may name an account or a credential file, so only the class is logged.
            logger.warn {
              "BigQuery write of $rowCount row(s) failed for credentials " +
                "(${error::class.simpleName}); left them for another attempt."
            }
          } else {
            logger.warn { "BigQuery write of $rowCount row(s) failed: $error" }
          }
          null
        }
        // Such as a closed writer; the caller logs it, or leaves it to its own caller.
        else -> BatchProcessor.UNEXPECTED_ERROR
      }
    }

    private fun statusCode(error: Throwable): Status.Code? =
      when (error) {
        is StatusRuntimeException -> error.status.code
        is ApiException -> Status.Code.valueOf(error.statusCode.code.name)
        else -> null
      }

    // Whether [error] rejects a request for its size, which fewer rows per request can fix.
    private fun isOversizedRequest(error: Throwable): Boolean {
      val message = error.message?.lowercase(Locale.ROOT) ?: return false
      return when (statusCode(error)) {
        Status.Code.INVALID_ARGUMENT -> OVERSIZED_REQUEST_MARKERS.any { it in message }
        // Any other exhausted resource, such as quota, is worth another attempt.
        Status.Code.RESOURCE_EXHAUSTED -> GRPC_OVERSIZED_MARKERS.any { it in message }
        else -> false
      }
    }

    // Whether the request of [error] fails for a reason that fails the rest of the batch too.
    private fun isBatchFailure(error: Throwable): Boolean =
      error is Exceptions.SchemaMismatchedException ||
        statusCode(error) in BATCH_FAILURE_CODES ||
        isPermanentAuthFailure(error)

    // Whether [error], or one of its causes, is a failure to get credentials that no retry fixes.
    private fun isPermanentAuthFailure(error: Throwable): Boolean =
      causes(error).any(::isPermanentAuthCause)

    // Whether [error], or one of its causes, is a failure that the auth library raised.
    private fun hasAuthCause(error: Throwable): Boolean = causes(error).any { it is Retryable }

    // Returns [error] and then its causes, as far as MAX_CAUSE_DEPTH.
    private fun causes(error: Throwable): Sequence<Throwable> =
      generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH)

    private fun isPermanentAuthCause(cause: Throwable): Boolean {
      if (cause is Retryable && !cause.isRetryable) return true
      if (cause !is IOException) return false
      val message = cause.message?.lowercase(Locale.ROOT) ?: return false
      return PERMANENT_CREDENTIAL_MARKERS.any { it in message }
    }

    private fun toJsonArray(rows: List<SerializedRow>): JsonArray =
      JsonArray(rows.size).apply { for (row in rows) add(row.json) }

    // Writes timestamps in epoch microseconds and leaves out null values.
    private fun toJson(value: Any?): JsonElement =
      when (value) {
        null -> JsonNull.INSTANCE
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Instant -> JsonPrimitive(ChronoUnit.MICROS.between(Instant.EPOCH, value))
        is Map<*, *> ->
          JsonObject().apply {
            for ((key, item) in value) if (item != null) add(key.toString(), toJson(item))
          }
        is Iterable<*> -> JsonArray().apply { for (item in value) add(toJson(item)) }
        else -> JsonPrimitive(value.toString())
      }

    // Returns why a failure with [code] drops the rows, or null if another attempt may write them.
    private fun fromStatus(code: Status.Code, rowCount: Int): String? =
      when (code) {
        in RETRYABLE_CODES -> {
          logger.warn { "BigQuery Write API returned $code for $rowCount row(s)." }
          null
        }
        Status.Code.PERMISSION_DENIED -> {
          logger.error {
            "BigQuery Write API denied permission, or the table does not exist; dropped " +
              "$rowCount row(s). The credentials need bigquery.tables.get and " +
              "bigquery.tables.updateData on the table."
          }
          BatchProcessor.PERMISSION_DENIED
        }
        Status.Code.NOT_FOUND -> {
          logger.error {
            "BigQuery Write API did not find the table or stream; dropped $rowCount row(s)."
          }
          BatchProcessor.NOT_FOUND
        }
        else -> {
          logger.error { "BigQuery Write API returned $code; dropped $rowCount row(s)." }
          BatchProcessor.NON_RETRYABLE
        }
      }

    /**
     * Returns the write client's settings, with [credentials] or, if they are null, Application
     * Default Credentials. Visible for tests.
     */
    fun clientSettings(credentials: Credentials?): BigQueryWriteSettings {
      val settings =
        BigQueryWriteSettings.newBuilder()
          .setHeaderProvider(
            FixedHeaderProvider.create(mapOf("user-agent" to BigQueryUtils.getVersionHeaderValue()))
          )
      // GetWriteStream would retry for minutes on open; the batch writer retries instead.
      val unused =
        settings.writeStreamSettings.setSimpleTimeoutNoRetriesDuration(
          APPEND_TIMEOUT.toJavaDuration()
        )
      if (credentials != null) {
        settings.setCredentialsProvider(FixedCredentialsProvider.create(credentials))
      }
      return settings.build()
    }

    // The location comes from the stream; setting it as well fails on any spelling difference.
    private fun createJsonStreamWriter(
      streamName: String,
      client: BigQueryWriteClient,
    ): JsonStreamWriter =
      JsonStreamWriter.newBuilder(streamName, client)
        .setTraceId(traceId())
        // Fails an append over the in-flight limit rather than blocking the batch writer.
        .setFlowControlSettings(
          FlowControlSettings.newBuilder()
            .setLimitExceededBehavior(FlowController.LimitExceededBehavior.ThrowException)
            .build()
        )
        .build()
  }
}

private class JsonRowStream(private val writer: JsonStreamWriter) : RowStream {
  override val isClosed: Boolean
    get() = writer.isClosed

  override fun append(rows: JsonArray): ApiFuture<AppendRowsResponse> = writer.append(rows)

  override fun close() {
    writer.close()
  }
}

private const val CLOSE_THREADS = 4
private const val CLOSE_QUEUE_SIZE = 256
private const val CLOSE_THREAD_IDLE_SECONDS = 30L

/**
 * Returns an executor of daemon threads named [threadName] for closes that can block for minutes.
 * It runs [CLOSE_THREADS] closes at once and keeps [CLOSE_QUEUE_SIZE] waiting; it rejects the rest.
 */
internal fun newCloseExecutor(threadName: String): ExecutorService {
  val executor =
    ThreadPoolExecutor(
      CLOSE_THREADS,
      CLOSE_THREADS,
      CLOSE_THREAD_IDLE_SECONDS,
      TimeUnit.SECONDS,
      ArrayBlockingQueue(CLOSE_QUEUE_SIZE),
    ) { task ->
      Thread(task, threadName).apply { isDaemon = true }
    }
  // Idle threads end, so that an executor with nothing to close holds none.
  executor.allowCoreThreadTimeOut(true)
  return executor
}

private suspend fun <T> ApiFuture<T>.await(): T = suspendCancellableCoroutine { continuation ->
  ApiFutures.addCallback(
    this,
    object : ApiFutureCallback<T> {
      override fun onSuccess(result: T) {
        continuation.resume(result)
      }

      override fun onFailure(t: Throwable) {
        continuation.resumeWithException(t)
      }
    },
    Runnable::run,
  )
  continuation.invokeOnCancellation { this@await.cancel(/* mayInterruptIfRunning= */ false) }
}
