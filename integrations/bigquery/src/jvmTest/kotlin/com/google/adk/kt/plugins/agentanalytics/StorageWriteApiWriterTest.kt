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

import com.google.api.core.ApiFuture
import com.google.api.core.ApiFutures
import com.google.api.core.SettableApiFuture
import com.google.api.gax.core.GoogleCredentialsProvider
import com.google.api.gax.rpc.InvalidArgumentException
import com.google.api.gax.rpc.NotFoundException
import com.google.api.gax.rpc.StatusCode
import com.google.auth.Credentials
import com.google.auth.Retryable
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse
import com.google.cloud.bigquery.storage.v1.Exceptions
import com.google.cloud.bigquery.storage.v1.StorageError
import com.google.cloud.bigquery.storage.v1.StreamWriter
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mockito.kotlin.mock

class StorageWriteApiWriterTest {

  @Test
  fun write_appendsTheRowsAsJson(): Unit = runBlocking {
    val stream = FakeStream()
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result =
      writer.write(
        listOf(
          mapOf(
            "timestamp" to Instant.ofEpochSecond(1, 2_000),
            "event_type" to "LLM_REQUEST",
            "error_message" to null,
            "is_truncated" to false,
            "content_parts" to listOf(mapOf("part_index" to 0, "text" to "hi", "uri" to null)),
          )
        )
      )

    assertEquals(WriteResult.Written, result)
    assertEquals(
      JsonParser.parseString(
        """
        [{"timestamp": 1000002, "event_type": "LLM_REQUEST", "is_truncated": false,
          "content_parts": [{"part_index": 0, "text": "hi"}]}]
        """
      ),
      stream.appended.single(),
    )
  }

  @Test
  fun write_gcsReferencePart_serializesObjectRefAndDropsNullVersion(): Unit = runBlocking {
    val stream = FakeStream()
    val writer = StorageWriteApiWriter(openStream = { stream })
    val uri = "gs://my-bucket/2026-11-13/t/s_u_c0_p0.png"
    val part =
      mapOf(
        "part_index" to 0,
        "mime_type" to "image/png",
        "uri" to uri,
        "text" to "[MEDIA OFFLOADED]",
        "storage_mode" to "GCS_REFERENCE",
        "object_ref" to
          mapOf(
            "uri" to uri,
            "version" to null,
            "authorizer" to "us.conn",
            "details" to """{"gcs_metadata":{"content_type":"image/png"}}""",
          ),
      )

    val result = writer.write(listOf(mapOf("content_parts" to listOf(part))))

    assertEquals(WriteResult.Written, result)
    // `details` stays a JSON string, which the JSON column of the STRUCT expects.
    assertEquals(
      JsonParser.parseString(
        """
        [{"content_parts": [{"part_index": 0, "mime_type": "image/png", "uri": "$uri",
          "text": "[MEDIA OFFLOADED]", "storage_mode": "GCS_REFERENCE",
          "object_ref": {"uri": "$uri", "authorizer": "us.conn",
            "details": "{\"gcs_metadata\":{\"content_type\":\"image/png\"}}"}}]}]
        """
      ),
      stream.appended.single(),
    )
  }

  @Test
  fun write_failedAppend_isClassifiedByItsStatusCode(): Unit = runBlocking {
    val expected =
      mapOf(
        Status.UNAVAILABLE to WriteResult.Retryable,
        Status.INTERNAL to WriteResult.Retryable,
        Status.DEADLINE_EXCEEDED to WriteResult.Retryable,
        Status.RESOURCE_EXHAUSTED to WriteResult.Retryable,
        Status.ABORTED to WriteResult.Retryable,
        Status.PERMISSION_DENIED to WriteResult.Dropped(BatchProcessor.PERMISSION_DENIED),
        Status.NOT_FOUND to WriteResult.Dropped(BatchProcessor.NOT_FOUND),
        Status.INVALID_ARGUMENT to WriteResult.Dropped(BatchProcessor.NON_RETRYABLE),
        Status.UNAUTHENTICATED to WriteResult.Dropped(BatchProcessor.NON_RETRYABLE),
      )

    for ((status, result) in expected) {
      val stream = FakeStream { ApiFutures.immediateFailedFuture(status.asRuntimeException()) }
      val writer = StorageWriteApiWriter(openStream = { stream })

      assertEquals(result, writer.write(ROWS), status.code.name)
    }
  }

  @Test
  fun write_appendThatThrows_isClassifiedLikeAFailedAppend(): Unit = runBlocking {
    val stream = FakeStream { throw Status.UNAVAILABLE.asRuntimeException() }
    val writer = StorageWriteApiWriter(openStream = { stream })

    assertEquals(WriteResult.Retryable, writer.write(ROWS))
  }

  @Test
  fun write_rowsTheTableRejects_areDroppedAsNonRetryable(): Unit = runBlocking {
    val error =
      Exceptions.AppendSerializationError(
        Status.Code.INVALID_ARGUMENT.value(),
        "invalid rows",
        "stream",
        mapOf(0 to "bad value"),
      )
    val stream = FakeStream { ApiFutures.immediateFailedFuture(error) }
    val writer = StorageWriteApiWriter(openStream = { stream })

    assertEquals(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE), writer.write(ROWS))
  }

  @Test
  fun write_ioException_isRetryableAndLogged(): Unit = runBlocking {
    val writer = StorageWriteApiWriter(openStream = { throw IOException("connection reset") })

    val records = logRecordsDuring { assertEquals(WriteResult.Retryable, writer.write(ROWS)) }

    assertTrue(records.any { it.message?.contains("connection reset") == true })
  }

  @Test
  fun write_credentialsThatCannotBeLoaded_areDroppedAsNonRetryableWithoutLoggingTheMessage(): Unit =
    runBlocking {
      val messages =
        listOf(
          "Your default credentials were not found. To set up Application Default Credentials " +
            "for your environment, see the documentation.",
          "Error reading credential file from environment variable " +
            "GOOGLE_APPLICATION_CREDENTIALS, value '/keys/sa.json': File does not exist.",
        )
      for (message in messages) {
        val writer = StorageWriteApiWriter(openStream = { throw IOException(message) })

        val records = logRecordsDuring {
          assertEquals(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE), writer.write(ROWS))
        }

        assertTrue(records.any { it.message?.contains("IOException") == true })
        assertFalse(records.any { it.message?.contains(message) == true })
        assertFalse(records.any { it.message?.contains("sa.json") == true })
        assertTrue(records.all { it.thrown == null })
      }
    }

  @Test
  fun write_authFailureThatNoRetryFixes_isDroppedAsNonRetryableEvenInsideARetryableStatus(): Unit =
    runBlocking {
      val permanent = AuthFailure(canRetry = false)
      val wrapped = Status.UNAVAILABLE.withCause(permanent).asRuntimeException()
      for (error in listOf(permanent, wrapped)) {
        val writer = StorageWriteApiWriter(openStream = { throw error })

        assertEquals(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE), writer.write(ROWS))
      }
    }

  @Test
  fun write_authFailureThatARetryMayFix_isLeftForAnotherAttemptWithoutLoggingItsMessage(): Unit =
    runBlocking {
      val transient = AuthFailure(canRetry = true)
      val errors =
        listOf(
          transient,
          // The message of this wrapper repeats that of its cause.
          IOException(transient),
          Status.UNAVAILABLE.withCause(transient).asRuntimeException(),
        )
      for (error in errors) {
        val writer = StorageWriteApiWriter(openStream = { throw error })

        val records = logRecordsDuring { assertEquals(WriteResult.Retryable, writer.write(ROWS)) }

        assertTrue(records.any { it.level == Level.WARNING })
        assertFalse(records.any { it.message?.contains("token refresh failed") == true })
        assertTrue(records.all { it.thrown == null })
      }
    }

  @Test
  fun write_ioExceptionWhoseCausesFormACycle_isLeftForAnotherAttempt(): Unit = runBlocking {
    val first = IOException("connection reset")
    val second = IOException("broken pipe", first)
    val unused = first.initCause(second)
    val writer = StorageWriteApiWriter(openStream = { throw first })

    assertEquals(WriteResult.Retryable, writer.write(ROWS))
  }

  @Test
  fun write_unexpectedException_isLeftToTheCaller(): Unit = runBlocking {
    val stream = FakeStream { throw IllegalStateException("bug") }
    val writer = StorageWriteApiWriter(openStream = { stream })

    assertFailsWith<IllegalStateException> { writer.write(ROWS) }
  }

  @Test
  fun write_appendThatTimesOut_isLeftForAnotherAttemptOnANewStream(): Unit = runBlocking {
    val future = SettableApiFuture.create<AppendRowsResponse>()
    val streams = listOf(FakeStream { future }, FakeStream())
    var opened = 0
    val writer =
      StorageWriteApiWriter(openStream = { streams[opened++] }, appendTimeout = 50.milliseconds)

    // The stalled stream may still write the rows, so the next attempt may write them twice.
    assertEquals(WriteResult.Retryable, writer.write(ROWS))
    assertTrue(future.isCancelled)
    eventually { streams[0].isClosed }
    assertEquals(WriteResult.Written, writer.write(ROWS))
    assertEquals(listOf(1, 1), streams.map { it.appended.size })
  }

  @Test
  fun write_failureToOpenTheStream_isClassified(): Unit = runBlocking {
    val notFound =
      NotFoundException(
        RuntimeException("no table"),
        object : StatusCode {
          override fun getCode() = StatusCode.Code.NOT_FOUND

          override fun getTransportCode(): Any? = null
        },
        /* retryable= */ false,
      )
    val writer = StorageWriteApiWriter(openStream = { throw notFound })

    assertEquals(WriteResult.Dropped(BatchProcessor.NOT_FOUND), writer.write(ROWS))
  }

  @Test
  fun write_afterTheStreamCloses_opensANewOne(): Unit = runBlocking {
    val streams = listOf(FakeStream(), FakeStream())
    var opened = 0
    val writer = StorageWriteApiWriter(openStream = { streams[opened++] })
    assertEquals(WriteResult.Written, writer.write(ROWS))
    streams[0].isClosed = true

    assertEquals(WriteResult.Written, writer.write(ROWS))

    assertEquals(2, opened)
    assertEquals(listOf(1, 1), streams.map { it.appended.size })
  }

  @Test
  fun close_closesTheStreamAndReleasesTheClient(): Unit = runBlocking {
    val stream = FakeStream()
    var released = false
    val writer = StorageWriteApiWriter(openStream = { stream }, onClose = { released = true })
    assertEquals(WriteResult.Written, writer.write(ROWS))

    writer.close()

    assertTrue(stream.isClosed)
    assertTrue(released)
  }

  @Test
  fun release_closesTheStreamAndTheNextWriteOpensANewOne(): Unit = runBlocking {
    val streams = listOf(FakeStream(), FakeStream())
    var opened = 0
    val writer = StorageWriteApiWriter(openStream = { streams[opened++] })
    assertEquals(WriteResult.Written, writer.write(ROWS))

    writer.release()

    eventually { streams[0].isClosed }
    assertEquals(WriteResult.Written, writer.write(ROWS))
    assertEquals(2, opened)
  }

  @Test
  fun release_closesTheStreamOnTheCloseExecutor(): Unit = runBlocking {
    val stream = FakeStream()
    // This executor runs each close at once, on the thread that hands it over.
    val writer = StorageWriteApiWriter(openStream = { stream }, closeExecutor = { it.run() })
    assertEquals(WriteResult.Written, writer.write(ROWS))

    writer.release()

    assertSame(Thread.currentThread(), stream.closedBy)
  }

  @Test
  fun release_closeThatTheExecutorRejects_isLoggedAndTheNextWriteOpensANewStream(): Unit =
    runBlocking {
      val streams = listOf(FakeStream(), FakeStream())
      var opened = 0
      val writer =
        StorageWriteApiWriter(
          openStream = { streams[opened++] },
          closeExecutor = { throw RejectedExecutionException("full") },
        )
      assertEquals(WriteResult.Written, writer.write(ROWS))

      val records = logRecordsDuring { writer.release() }

      assertTrue(records.any { it.level == Level.WARNING })
      assertEquals(WriteResult.Written, writer.write(ROWS))
      assertEquals(listOf(1, 1), streams.map { it.appended.size })
    }

  @Test
  fun newCloseExecutor_runsFourClosesOnDaemonThreads_queuesTheNextAndRejectsTheRest() {
    val executor = newCloseExecutor("test-close")
    val started = CountDownLatch(4)
    val release = CountDownLatch(1)
    val threads = CopyOnWriteArrayList<Thread>()
    try {
      repeat(4) {
        executor.execute {
          threads += Thread.currentThread()
          started.countDown()
          release.await()
        }
      }
      assertTrue(started.await(5, TimeUnit.SECONDS))
      // Every thread is busy, so these wait in the queue and fill it.
      repeat(256) { executor.execute {} }

      assertFailsWith<RejectedExecutionException> { executor.execute {} }
      assertTrue(threads.all { it.isDaemon && it.name == "test-close" })
    } finally {
      release.countDown()
      executor.shutdown()
    }
  }

  @Test
  fun close_whileAStreamOpens_closesThatStreamAndReleasesTheClientAgain(): Unit = runBlocking {
    val stream = FakeStream()
    var clientReleases = 0
    var closeWriter: () -> Unit = {}
    val writer =
      StorageWriteApiWriter(
        openStream = {
          closeWriter()
          stream
        },
        onClose = { clientReleases++ },
      )
    closeWriter = writer::close

    assertFailsWith<IllegalStateException> { writer.write(ROWS) }
    assertTrue(stream.isClosed)
    // Once by close, before the client existed, and once after the late open created it.
    assertEquals(2, clientReleases)
  }

  @Test
  fun close_whileAStreamFailsToOpen_releasesTheClientAgain(): Unit = runBlocking {
    var clientReleases = 0
    var closeWriter: () -> Unit = {}
    val writer =
      StorageWriteApiWriter(
        openStream = {
          closeWriter()
          throw IOException("no table")
        },
        onClose = { clientReleases++ },
      )
    closeWriter = writer::close

    assertEquals(WriteResult.Retryable, writer.write(ROWS))
    // Once by close, before the client existed, and once after the failed open created it.
    assertEquals(2, clientReleases)
  }

  @Test
  fun write_failure_doesNotLogRowContent(): Unit = runBlocking {
    val stream = FakeStream {
      ApiFutures.immediateFailedFuture(
        Status.INVALID_ARGUMENT.withDescription("bad SECRET-PAYLOAD").asRuntimeException()
      )
    }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val records = logRecordsDuring {
      assertEquals(
        WriteResult.Dropped(BatchProcessor.NON_RETRYABLE),
        writer.write(listOf(mapOf("content" to "SECRET-PAYLOAD"))),
      )
    }

    assertTrue(records.isNotEmpty())
    assertFalse(records.any { it.message?.contains("SECRET-PAYLOAD") == true })
  }

  @Test
  fun write_rowOverTheRowLimit_isDroppedAsTooLargeAndTheOthersAreAppended(): Unit = runBlocking {
    val stream = FakeStream()
    val writer = StorageWriteApiWriter(openStream = { stream }, maxRowBytes = 64)
    // 30 two-byte characters make the row's JSON 69 bytes, although it has 39 characters.
    val oversized = mapOf<String, Any?>("id" to "é".repeat(30))

    val result = writer.write(listOf(row(0), oversized, row(1)))

    assertEquals(WriteResult.Partial(dropped = mapOf(BatchProcessor.ROW_TOO_LARGE to 1)), result)
    assertEquals(listOf(listOf("row-000000", "row-000001")), requestIds(stream))
  }

  @Test
  fun write_rowThatFillsTheRowLimitWithItsBrackets_isAppended(): Unit = runBlocking {
    // The row's JSON takes 19 bytes, and 21 inside the brackets of a request.
    val fitting = StorageWriteApiWriter(openStream = { FakeStream() }, maxRowBytes = 21)
    val oneByteShort = StorageWriteApiWriter(openStream = { FakeStream() }, maxRowBytes = 20)

    assertEquals(WriteResult.Written, fitting.write(listOf(row(0))))
    assertEquals(
      WriteResult.Dropped(BatchProcessor.ROW_TOO_LARGE),
      oneByteShort.write(listOf(row(0))),
    )
  }

  @Test
  fun write_rowOverTheRowLimit_logsItsSizeWithTheBracketsThatTheLimitCounts(): Unit = runBlocking {
    // The row's JSON takes 19 bytes, and 21 inside the brackets of a request.
    val writer = StorageWriteApiWriter(openStream = { FakeStream() }, maxRowBytes = 20)

    val records = logRecordsDuring {
      assertEquals(WriteResult.Dropped(BatchProcessor.ROW_TOO_LARGE), writer.write(listOf(row(0))))
    }

    assertTrue(records.any { it.message?.contains("21 bytes") == true })
  }

  @Test
  fun write_rowOverNineMebibytes_isDroppedAsTooLargeWithoutOpeningAStream(): Unit = runBlocking {
    var opened = 0
    val writer =
      StorageWriteApiWriter(
        openStream = {
          opened++
          FakeStream()
        }
      )
    val huge = mapOf<String, Any?>("content" to "SECRET-PAYLOAD".repeat(9 * 1024 * 1024 / 14 + 1))

    val records = logRecordsDuring {
      assertEquals(WriteResult.Dropped(BatchProcessor.ROW_TOO_LARGE), writer.write(listOf(huge)))
    }

    assertEquals(0, opened)
    assertTrue(records.isNotEmpty())
    assertFalse(records.any { it.message?.contains("SECRET-PAYLOAD") == true })
  }

  @Test
  fun write_rowOfNineMebibytesWithItsBrackets_isAppendedInARequestOfItsOwn(): Unit = runBlocking {
    val stream = FakeStream()
    val writer = StorageWriteApiWriter(openStream = { stream })
    // `{"content":"…"}` adds 14 bytes to the text, and the brackets of the request 2 more.
    val largest = mapOf<String, Any?>("content" to "x".repeat(9 * 1024 * 1024 - 16))

    val result = writer.write(listOf(row(0), largest))

    assertEquals(WriteResult.Written, result)
    assertEquals(listOf(1, 1), stream.appended.map { it.size() })
  }

  @Test
  fun write_rowsOverTheSoftLimitTogether_areAppendedInOrderInSeparateRequests(): Unit =
    runBlocking {
      val stream = FakeStream()
      // Each row's JSON takes 19 bytes, so three rows with their commas and brackets take 61.
      val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 61)

      val result = writer.write(List(7) { row(it) })

      assertEquals(WriteResult.Written, result)
      assertEquals(
        listOf(
          listOf("row-000000", "row-000001", "row-000002"),
          listOf("row-000003", "row-000004", "row-000005"),
          listOf("row-000006"),
        ),
        requestIds(stream),
      )
    }

  @Test
  fun write_rowThatWouldPutARequestOneByteOverTheSoftLimit_startsTheNextRequest(): Unit =
    runBlocking {
      val stream = FakeStream()
      val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 60)

      val result = writer.write(List(3) { row(it) })

      assertEquals(WriteResult.Written, result)
      assertEquals(listOf(2, 1), stream.appended.map { it.size() })
    }

  @Test
  fun write_rowsOverEightMebibytesTogether_areAppendedInSeparateRequests(): Unit = runBlocking {
    val stream = FakeStream()
    val writer = StorageWriteApiWriter(openStream = { stream })
    val threeMebibytes = "x".repeat(3 * 1024 * 1024)

    val result = writer.write(List(3) { mapOf("id" to "row-$it", "content" to threeMebibytes) })

    assertEquals(WriteResult.Written, result)
    assertEquals(listOf(2, 1), stream.appended.map { it.size() })
  }

  @Test
  fun write_requestRejectedForItsSize_isAppendedInHalvesUntilItFits(): Unit = runBlocking {
    val stream = FakeStream { request ->
      if (request.size() > 1) failed(tooLarge()) else accepted()
    }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val records = logRecordsDuring {
      assertEquals(WriteResult.Written, writer.write(List(4) { row(it) }))
    }

    assertEquals(listOf(4, 2, 1, 1, 2, 1, 1), stream.appended.map { it.size() })
    assertEquals(
      listOf("row-000000", "row-000001", "row-000002", "row-000003"),
      requestIds(stream).filter { it.size == 1 }.flatten(),
    )
    assertFalse(records.any { it.message?.contains("Max allow") == true })
  }

  @Test
  fun write_requestTheServiceRejectsForItsSize_isAppendedInHalves(): Unit = runBlocking {
    val invalidArgument =
      object : StatusCode {
        override fun getCode() = StatusCode.Code.INVALID_ARGUMENT

        override fun getTransportCode(): Any? = null
      }
    val serviceError =
      InvalidArgumentException(
        RuntimeException("AppendRows request too large: 11000000 limit 10485760"),
        invalidArgument,
        /* retryable= */ false,
      )
    val stream = FakeStream { request ->
      if (request.size() > 1) failed(serviceError) else accepted()
    }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result = writer.write(List(2) { row(it) })

    assertEquals(WriteResult.Written, result)
    assertEquals(listOf(2, 1, 1), stream.appended.map { it.size() })
  }

  @Test
  fun write_requestThatGrpcRejectsForItsSize_isAppendedInHalves(): Unit = runBlocking {
    val descriptions =
      listOf(
        "SERVER: Received message larger than max (11000000 vs. 10485760)",
        "message too large 11000000 > 10485760",
        "gRPC message exceeds maximum size 10485760: 11000000",
      )
    for (description in descriptions) {
      val overTheChannelLimit =
        Status.RESOURCE_EXHAUSTED.withDescription(description).asRuntimeException()
      val stream = FakeStream { request ->
        if (request.size() > 1) failed(overTheChannelLimit) else accepted()
      }
      val writer = StorageWriteApiWriter(openStream = { stream })

      val result = writer.write(List(2) { row(it) })

      assertEquals(WriteResult.Written, result)
      assertEquals(listOf(2, 1, 1), stream.appended.map { it.size() })
    }
  }

  @Test
  fun write_resourceExhaustedForAnotherReason_isLeftForAnotherAttemptWithoutBeingSplit(): Unit =
    runBlocking {
      val overQuota =
        Status.RESOURCE_EXHAUSTED.withDescription("The request rate is too large")
          .asRuntimeException()
      val stream = FakeStream { failed(overQuota) }
      val writer = StorageWriteApiWriter(openStream = { stream })

      val result = writer.write(List(2) { row(it) })

      assertEquals(WriteResult.Retryable, result)
      assertEquals(1, stream.appended.size)
    }

  @Test
  fun write_requestRejectedForAnotherReason_isDroppedWithoutBeingSplit(): Unit = runBlocking {
    val stream = FakeStream { failed(Status.INVALID_ARGUMENT.asRuntimeException()) }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result = writer.write(List(2) { row(it) })

    assertEquals(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE), result)
    assertEquals(1, stream.appended.size)
  }

  @Test
  fun write_rowsRejectedForTheirSizeEvenAlone_areDroppedAsTooLarge(): Unit = runBlocking {
    val stream = FakeStream { failed(tooLarge()) }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result = writer.write(List(2) { row(it) })

    assertEquals(WriteResult.Dropped(BatchProcessor.ROW_TOO_LARGE), result)
    assertEquals(listOf(2, 1, 1), stream.appended.map { it.size() })
  }

  @Test
  fun write_transientFailureOfTheFirstHalf_leavesBothHalvesForTheNextAttempt(): Unit = runBlocking {
    val unavailable = Status.UNAVAILABLE.asRuntimeException()
    val stream = FakeStream { request ->
      if (request.size() == 4) failed(tooLarge()) else failed(unavailable)
    }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result = writer.write(List(4) { row(it) })

    assertEquals(WriteResult.Retryable, result)
    // The second half is not appended once the first has failed.
    assertEquals(listOf(4, 2), stream.appended.map { it.size() })
  }

  @Test
  fun write_transientFailureOfTheSecondHalf_leavesOnlyItsRowsForTheNextAttempt(): Unit =
    runBlocking {
      val unavailable = Status.UNAVAILABLE.asRuntimeException()
      val answers = ArrayDeque(listOf(failed(tooLarge()), accepted(), failed(unavailable)))
      val stream = FakeStream { answers.removeFirst() }
      val writer = StorageWriteApiWriter(openStream = { stream })
      val rows = List(4) { row(it) }

      val result = writer.write(rows)

      val partial = assertIs<WriteResult.Partial>(result)
      assertEquals(emptyMap(), partial.dropped)
      assertEquals(2, partial.retryRows.size)
      assertSame(rows[2], partial.retryRows[0])
      assertSame(rows[3], partial.retryRows[1])
    }

  @Test
  fun write_someRowsTheTableRejects_dropsThemAndAppendsTheOthersOnceMore(): Unit = runBlocking {
    val answers = ArrayDeque(listOf(failed(invalidRows(1)), accepted()))
    val stream = FakeStream { answers.removeFirst() }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result = writer.write(List(3) { row(it) })

    assertEquals(WriteResult.Partial(dropped = mapOf(BatchProcessor.NON_RETRYABLE to 1)), result)
    assertEquals(
      listOf(listOf("row-000000", "row-000001", "row-000002"), listOf("row-000000", "row-000002")),
      requestIds(stream),
    )
  }

  @Test
  fun write_rowsTheTableRejectsAgainWithoutTheInvalidOnes_areAllDropped(): Unit = runBlocking {
    val stream = FakeStream { failed(invalidRows(0)) }
    val writer = StorageWriteApiWriter(openStream = { stream })

    val result = writer.write(List(3) { row(it) })

    assertEquals(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE), result)
    // The rows left are appended once, not once per row that is then rejected.
    assertEquals(listOf(3, 2), stream.appended.map { it.size() })
  }

  @Test
  fun write_rejectedRowsThatCannotBeToldFromTheOthers_dropTheWholeRequest(): Unit = runBlocking {
    // Every row, a row that the request does not have, and no row at all.
    for (invalid in listOf(intArrayOf(0, 1), intArrayOf(5), intArrayOf())) {
      val stream = FakeStream { failed(invalidRows(*invalid)) }
      val writer = StorageWriteApiWriter(openStream = { stream })

      val result = writer.write(List(2) { row(it) })

      assertEquals(WriteResult.Dropped(BatchProcessor.NON_RETRYABLE), result)
      assertEquals(1, stream.appended.size)
    }
  }

  @Test
  fun write_transientFailureWithoutTheInvalidRows_leavesTheOthersForTheNextAttempt(): Unit =
    runBlocking {
      val answers =
        ArrayDeque(listOf(failed(invalidRows(1)), failed(Status.UNAVAILABLE.asRuntimeException())))
      val stream = FakeStream { answers.removeFirst() }
      val writer = StorageWriteApiWriter(openStream = { stream })
      val rows = List(3) { row(it) }

      val result = writer.write(rows)

      val partial = assertIs<WriteResult.Partial>(result)
      assertEquals(mapOf(BatchProcessor.NON_RETRYABLE to 1), partial.dropped)
      assertEquals(2, partial.retryRows.size)
      assertSame(rows[0], partial.retryRows[0])
      assertSame(rows[2], partial.retryRows[1])
    }

  @Test
  fun write_transientFailureAfterAWrittenRequest_leavesOnlyTheRowsNotAppended(): Unit =
    runBlocking {
      val answers = ArrayDeque(listOf(accepted(), failed(Status.UNAVAILABLE.asRuntimeException())))
      val stream = FakeStream { answers.removeFirst() }
      // Two rows of 19 bytes fill a request with their comma and brackets.
      val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 41)
      val rows = List(5) { row(it) }

      val result = writer.write(rows)

      val partial = assertIs<WriteResult.Partial>(result)
      assertEquals(emptyMap(), partial.dropped)
      assertEquals(3, partial.retryRows.size)
      for (index in 0..2) assertSame(rows[index + 2], partial.retryRows[index])
      // The request after the failed one is left for the next attempt too.
      assertEquals(
        listOf(listOf("row-000000", "row-000001"), listOf("row-000002", "row-000003")),
        requestIds(stream),
      )
    }

  @Test
  fun write_requestThatIsDropped_doesNotStopTheRequestsAfterIt(): Unit = runBlocking {
    val invalidArgument = Status.INVALID_ARGUMENT.asRuntimeException()
    val answers = ArrayDeque(listOf(accepted(), failed(invalidArgument), accepted()))
    val stream = FakeStream { answers.removeFirst() }
    // One row per request.
    val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 21)

    val result = writer.write(List(3) { row(it) })

    assertEquals(WriteResult.Partial(dropped = mapOf(BatchProcessor.NON_RETRYABLE to 1)), result)
    assertEquals(3, stream.appended.size)
  }

  @Test
  fun write_requestThatTimesOut_leavesItAndTheRequestsAfterItForAnotherAttempt(): Unit =
    runBlocking {
      val stalled = SettableApiFuture.create<AppendRowsResponse>()
      val answers = ArrayDeque(listOf(accepted(), stalled))
      val streams = listOf(FakeStream { answers.removeFirst() }, FakeStream())
      var opened = 0
      // One row per request.
      val writer =
        StorageWriteApiWriter(
          openStream = { streams[opened++] },
          appendTimeout = 50.milliseconds,
          softMaxBatchBytes = 21,
        )
      val rows = List(3) { row(it) }

      val result = writer.write(rows)

      val partial = assertIs<WriteResult.Partial>(result)
      assertEquals(emptyMap(), partial.dropped)
      assertEquals(2, partial.retryRows.size)
      assertSame(rows[1], partial.retryRows[0])
      assertSame(rows[2], partial.retryRows[1])
      // The request after the stalled one is not appended to the stream that stalled.
      assertEquals(listOf(2, 0), streams.map { it.appended.size })
      assertEquals(WriteResult.Written, writer.write(partial.retryRows))
      assertEquals(listOf(2, 2), streams.map { it.appended.size })
    }

  @Test
  fun write_requestThatFailsTheWholeBatch_dropsTheRequestsAfterItWithoutAppendingThem(): Unit =
    runBlocking {
      val batchFailures =
        listOf(
          Status.PERMISSION_DENIED.asRuntimeException() to BatchProcessor.PERMISSION_DENIED,
          Status.NOT_FOUND.asRuntimeException() to BatchProcessor.NOT_FOUND,
          Status.UNAUTHENTICATED.asRuntimeException() to BatchProcessor.NON_RETRYABLE,
          schemaMismatch() to BatchProcessor.NON_RETRYABLE,
        )

      for ((error, reason) in batchFailures) {
        val answers = ArrayDeque(listOf(accepted(), failed(error)))
        val stream = FakeStream { answers.removeFirst() }
        // One row per request.
        val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 21)

        val result = writer.write(List(4) { row(it) })

        val failure = error::class.simpleName + " " + error.status.code
        assertEquals(WriteResult.Partial(dropped = mapOf(reason to 3)), result, failure)
        assertEquals(2, stream.appended.size, failure)
      }
    }

  @Test
  fun write_authFailureThatNoRetryFixes_dropsTheRequestsAfterItWithoutAppendingThem(): Unit =
    runBlocking {
      val answers = ArrayDeque(listOf(accepted()))
      val stream = FakeStream { answers.removeFirstOrNull() ?: throw AuthFailure(canRetry = false) }
      // One row per request.
      val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 21)

      val result = writer.write(List(4) { row(it) })

      assertEquals(WriteResult.Partial(dropped = mapOf(BatchProcessor.NON_RETRYABLE to 3)), result)
      assertEquals(2, stream.appended.size)
    }

  @Test
  fun write_unexpectedExceptionAfterAWrittenRequest_dropsOnlyTheRowsNotWritten(): Unit =
    runBlocking {
      val answers = ArrayDeque(listOf(accepted()))
      val stream = FakeStream {
        answers.removeFirstOrNull() ?: throw IllegalStateException("bug in SECRET-PAYLOAD")
      }
      // One row per request.
      val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 21)

      val records = logRecordsDuring {
        assertEquals(
          WriteResult.Partial(dropped = mapOf(BatchProcessor.UNEXPECTED_ERROR to 2)),
          writer.write(List(3) { row(it) }),
        )
      }

      // The request after the failed one is not appended.
      assertEquals(2, stream.appended.size)
      assertTrue(records.isNotEmpty())
      assertFalse(records.any { it.message?.contains("SECRET-PAYLOAD") == true })
    }

  @Test
  fun write_unexpectedExceptionAfterARowDroppedAsTooLarge_countsEachRowOnce(): Unit = runBlocking {
    val stream = FakeStream { throw IllegalStateException("bug") }
    val writer = StorageWriteApiWriter(openStream = { stream }, maxRowBytes = 64)
    // Its JSON takes 69 bytes, and that of each other row 19.
    val oversized = mapOf<String, Any?>("id" to "é".repeat(30))

    val result = writer.write(listOf(oversized, row(0), row(1)))

    assertEquals(
      WriteResult.Partial(
        dropped = mapOf(BatchProcessor.ROW_TOO_LARGE to 1, BatchProcessor.UNEXPECTED_ERROR to 2)
      ),
      result,
    )
  }

  @Test
  fun write_cancelledFutureAfterAWrittenRequest_dropsOnlyTheRowsNotWritten(): Unit = runBlocking {
    val cancelled = SettableApiFuture.create<AppendRowsResponse>()
    val unused = cancelled.cancel(false)
    val answers = ArrayDeque(listOf(accepted(), cancelled))
    val stream = FakeStream { answers.removeFirst() }
    // One row per request.
    val writer = StorageWriteApiWriter(openStream = { stream }, softMaxBatchBytes = 21)

    val result = writer.write(List(3) { row(it) })

    assertEquals(WriteResult.Partial(dropped = mapOf(BatchProcessor.UNEXPECTED_ERROR to 2)), result)
    assertEquals(2, stream.appended.size)
  }

  @Test
  fun traceId_hasTheFormTheWriteClientRequires() {
    val traceId = StorageWriteApiWriter.traceId()

    // Throws unless the id has the form "name:id".
    val unused =
      StreamWriter.newBuilder("projects/p/datasets/d/tables/t/streams/_default").setTraceId(traceId)
    assertTrue(traceId.startsWith("${BigQueryUtils.getVersionHeaderValue()}:"))
  }

  @Test
  fun clientSettings_withCredentials_usesThem() {
    val credentials = mock<Credentials>()

    val settings = StorageWriteApiWriter.clientSettings(credentials)

    assertSame(credentials, settings.credentialsProvider.credentials)
  }

  @Test
  fun clientSettings_withoutCredentials_keepsTheApplicationDefaultCredentials() {
    val settings = StorageWriteApiWriter.clientSettings(credentials = null)

    assertIs<GoogleCredentialsProvider>(settings.credentialsProvider)
  }

  private fun row(index: Int): Map<String, Any?> = mapOf("id" to "row-00000$index")

  /** Returns the ids of the rows in each request that [stream] was given. */
  private fun requestIds(stream: FakeStream): List<List<String>> =
    stream.appended.map { request -> request.map { it.asJsonObject.get("id").asString } }

  private fun accepted(): ApiFuture<AppendRowsResponse> =
    ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance())

  private fun failed(error: Throwable): ApiFuture<AppendRowsResponse> =
    ApiFutures.immediateFailedFuture(error)

  /** Returns the error with which the write client rejects a request over its size limit. */
  private fun tooLarge(): StatusRuntimeException =
    Status.INVALID_ARGUMENT.withDescription("MessageSize is too large. Max allow: 100 Actual: 200")
      .asRuntimeException()

  /** Returns the error with which BigQuery rejects the rows at [indices] of a request. */
  private fun invalidRows(vararg indices: Int): Exceptions.AppendSerializationError =
    Exceptions.AppendSerializationError(
      Status.Code.INVALID_ARGUMENT.value(),
      "invalid rows",
      "stream",
      indices.associateWith { "bad value" },
    )

  /**
   * Returns the error with which BigQuery rejects rows with fields that the table lacks, as the
   * write client builds it from the storage error in the trailers of a response.
   */
  private fun schemaMismatch(): Exceptions.SchemaMismatchedException {
    val storageError =
      StorageError.newBuilder()
        .setCode(StorageError.StorageErrorCode.SCHEMA_MISMATCH_EXTRA_FIELDS)
        .build()
        .toByteArray()
    val typeUrl = "type.googleapis.com/google.cloud.bigquery.storage.v1.StorageError".toByteArray()
    // The wire format of a google.rpc.Status whose only detail is an Any of the storage error.
    val detail =
      byteArrayOf(0x0A, typeUrl.size.toByte()) +
        typeUrl +
        byteArrayOf(0x12, storageError.size.toByte()) +
        storageError
    val code = Status.Code.INVALID_ARGUMENT.value().toByte()
    val status = byteArrayOf(0x08, code, 0x1A, detail.size.toByte()) + detail
    val detailsKey = Metadata.Key.of("grpc-status-details-bin", Metadata.BINARY_BYTE_MARSHALLER)
    val trailers = Metadata()
    trailers.put(detailsKey, status)
    val response = StatusRuntimeException(Status.INVALID_ARGUMENT, trailers)
    return Exceptions.toStorageException(response) as Exceptions.SchemaMismatchedException
  }

  /** Returns the records the writer logs while [block] runs. */
  private suspend fun logRecordsDuring(block: suspend () -> Unit): List<LogRecord> {
    val records = mutableListOf<LogRecord>()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord?) {
          if (record != null) records += record
        }

        override fun flush() {}

        override fun close() {}
      }
    val julLogger = Logger.getLogger(StorageWriteApiWriter::class.java.name)
    julLogger.addHandler(handler)
    try {
      block()
    } finally {
      julLogger.removeHandler(handler)
    }
    return records
  }

  private suspend fun eventually(condition: () -> Boolean): Unit =
    withTimeout(5.seconds) { while (!condition()) delay(5) }

  private companion object {
    val ROWS = listOf(mapOf<String, Any?>("event_type" to "LLM_REQUEST"))
  }
}

/** A [RowStream] that records each append and answers with [answer]. */
private class FakeStream(
  private val answer: (JsonArray) -> ApiFuture<AppendRowsResponse> = {
    ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance())
  }
) : RowStream {
  val appended = mutableListOf<JsonArray>()
  // The writer may close a stream on its own thread.
  @Volatile override var isClosed = false
  @Volatile var closedBy: Thread? = null

  override fun append(rows: JsonArray): ApiFuture<AppendRowsResponse> {
    appended += rows
    return answer(rows)
  }

  override fun close() {
    closedBy = Thread.currentThread()
    isClosed = true
  }
}

/** A failure to get credentials that says whether another attempt may succeed. */
private class AuthFailure(private val canRetry: Boolean) :
  IOException("token refresh failed"), Retryable {
  override fun isRetryable(): Boolean = canRetry

  override fun getRetryCount(): Int = 0
}
