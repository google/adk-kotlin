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

package com.google.adk.kt.agents

import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Bounds a receive whose failure mode is a hang. */
private val GUARD_TIMEOUT = 10.seconds

/** Covers ordering, the end of the requests on close, and the unbounded buffer. */
class LiveRequestQueueTest {

  @Test
  fun receiveRequest_deliversInSendOrder() = runBlocking {
    val queue = LiveRequestQueue()

    queue.sendContent(userMessage("one"))
    queue.sendRealtime(
      RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1)))
    )
    queue.sendActivityEnd()
    queue.close()

    val requests = queue.receiveAll()

    assertEquals(3, requests.size)
    val first = assertIs<ContentInput>(requests[0].input)
    assertEquals("one", first.content.parts.single().text)
    assertFalse(first.partial, "sendContent defaults to a complete turn")
    assertIs<RealtimeInput.Audio>(requests[1].input)
    assertEquals(RealtimeInput.ActivityEnd, requests[2].input)
    assertTrue(requests.none { it.close })
  }

  @Test
  fun use_blockCompletes_closesTheQueue() = runBlocking {
    val queue = LiveRequestQueue()

    queue.use { it.sendContent(userMessage("inside use")) }

    val requests = withTimeout(GUARD_TIMEOUT) { queue.receiveAll() }

    assertEquals(
      "inside use",
      assertIs<ContentInput>(requests.single().input).content.parts.single().text,
    )
  }

  @Test
  fun close_makesReceiveRequestReturnNull() = runBlocking {
    val queue = LiveRequestQueue()
    queue.close()

    // receiveAll() returning at all is the assertion: an unclosed channel would hang here.
    assertEquals(0, queue.receiveAll().size)
  }

  @Test
  fun isDrainedAfterClose_withARequestStillQueued_isFalseAndKeepsTheRequest() = runBlocking {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("still queued"))
    queue.close()

    assertFalse(queue.isDrainedAfterClose())
    val request = assertNotNull(queue.receiveRequest(), "the checked request was lost")
    assertEquals("still queued", assertIs<ContentInput>(request.input).content.parts.single().text)
    assertNull(queue.receiveRequest())
    assertTrue(queue.isDrainedAfterClose())
  }

  @Test
  fun isDrainedAfterClose_beforeTheClose_isFalse() = runBlocking {
    val queue = LiveRequestQueue()

    assertFalse(queue.isDrainedAfterClose())
  }

  @Test
  fun close_calledTwice_isHarmless() = runBlocking {
    val queue = LiveRequestQueue()

    queue.close()
    queue.close()

    assertEquals(0, queue.receiveAll().size)
  }

  @Test
  fun send_afterClose_isDropped() = runBlocking {
    val queue = LiveRequestQueue()

    queue.close()
    queue.sendContent(userMessage("too late"))

    assertTrue(queue.receiveAll().isEmpty())
  }

  @Test
  fun senders_calledOutsideACoroutine_bufferEveryChunkWithoutDropping() {
    // Non-suspension is compiler-enforced here; this test pins the unbounded buffer instead.
    val queue = LiveRequestQueue()

    repeat(1_000) {
      queue.sendRealtime(
        RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1)))
      )
    }
    queue.close()

    val requests = runBlocking { queue.receiveAll() }

    assertEquals(1_000, requests.size, "1000 chunks, none dropped")
  }

  @Test
  fun send_closeRequestCarryingAPayload_deliversThePayloadBeforeClosing() = runBlocking {
    val queue = LiveRequestQueue()

    queue.send(LiveRequest(close = true, stateDelta = mapOf("key" to "value")))

    val requests = queue.receiveAll()

    assertEquals(1, requests.size)
    assertEquals(mapOf("key" to "value"), requests[0].stateDelta)
    assertFalse(requests[0].close, "the forwarded payload must not carry the close flag")
  }

  @Test
  fun send_stateDeltaMutatedAfterSending_deliversTheMapAsSent() = runBlocking {
    val queue = LiveRequestQueue()
    val stateDelta = mutableMapOf<String, Any>("k" to "v1")

    queue.send(LiveRequest(stateDelta = stateDelta))
    stateDelta["k"] = "v2"
    queue.close()

    assertEquals(mapOf("k" to "v1"), queue.receiveAll().first().stateDelta)
  }

  @Test
  fun send_closeRequestWithStateDeltaMutatedAfterSending_forwardsTheMapAsSent() = runBlocking {
    val queue = LiveRequestQueue()
    val stateDelta = mutableMapOf<String, Any>("k" to "v1")

    queue.send(LiveRequest(close = true, stateDelta = stateDelta))
    stateDelta["k"] = "v2"

    val requests = queue.receiveAll()

    assertEquals(1, requests.size)
    assertEquals(mapOf("k" to "v1"), requests[0].stateDelta)
    assertFalse(requests[0].close, "the forwarded payload must not carry the close flag")
  }

  @Test
  fun send_closeRequest_closesTheQueueAndDropsLaterSends() = runBlocking {
    val queue = LiveRequestQueue()

    queue.send(LiveRequest(close = true))
    queue.send(LiveRequest(ContentInput(userMessage("after the close"))))

    assertTrue(queue.receiveAll().isEmpty())
  }

  @Test
  fun isClosed_newQueue_isFalse() {
    assertFalse(LiveRequestQueue().isClosed)
  }

  @Test
  fun isClosed_afterClose_staysTrueOnceTheReaderHasReceivedEverything() = runBlocking {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("before the close"))

    queue.close()

    assertTrue(queue.isClosed)
    assertEquals(listOf("before the close"), queue.receiveAll().map { it.text() })
    assertTrue(queue.isClosed, "reading to the end must not reopen the queue")
  }

  @Test
  fun isClosed_whenCloseWakesAWaitingReader_isAlreadyTrue() = runBlocking {
    val queue = LiveRequestQueue()
    var closedAtTheEnd = false
    // Unconfined, so close() resumes the waiting reader inline, before close() returns.
    val reader =
      launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        assertNull(queue.receiveRequest())
        closedAtTheEnd = queue.isClosed
      }

    queue.close()
    reader.join()

    assertTrue(closedAtTheEnd, "the reader saw the end of the requests before isClosed")
  }

  @Test
  fun isDrainedAfterClose_whenCloseWakesAClosedAwaiter_isTrue() = runBlocking {
    val queue = LiveRequestQueue()
    var drained = false
    // Unconfined, so close() resumes the waiter on closed inline, before close() returns.
    val waiter =
      launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        queue.closed.await()
        drained = queue.isDrainedAfterClose()
      }

    queue.close()
    waiter.join()

    assertTrue(drained, "a waiter on closed found the channel still open")
  }

  @Test
  fun isClosed_afterSendingACloseRequest_isTrue() {
    val queue = LiveRequestQueue()

    queue.send(LiveRequest(close = true))

    assertTrue(queue.isClosed)
  }

  @Test
  fun isClosed_afterSendingACloseRequestCarryingAStateDelta_isTrueWhileTheDeltaIsQueued() =
    runBlocking {
      val queue = LiveRequestQueue()

      queue.send(LiveRequest(close = true, stateDelta = mapOf("key" to "value")))

      assertTrue(queue.isClosed)
      assertEquals(mapOf("key" to "value"), queue.receiveAll().single().stateDelta)
    }

  @Test
  fun isClosed_afterSendingWithoutClose_isFalse() {
    val queue = LiveRequestQueue()

    queue.send(LiveRequest(ContentInput(userMessage("still talking"))))

    assertFalse(queue.isClosed)
  }

  @Test
  fun sendContent_functionCallContent_throwsAtTheCallSiteAndEnqueuesNothing() = runBlocking {
    val queue = LiveRequestQueue()
    val functionCall = userMessage(Part(functionCall = FunctionCall(name = "doIt")))

    assertFailsWith<IllegalArgumentException> { queue.sendContent(functionCall) }
    queue.close()

    assertTrue(withTimeout(GUARD_TIMEOUT) { queue.receiveAll() }.isEmpty())
  }

  @Test
  fun sendContent_partial_marksTheTurnIncomplete() = runBlocking {
    val queue = LiveRequestQueue()

    queue.sendContent(userMessage("half a thought"), partial = true)
    queue.close()

    val request = queue.receiveAll().first()

    assertTrue(assertIs<ContentInput>(request.input).partial)
  }

  @Test
  fun sendRealtime_carriesEachInputKind() = runBlocking {
    val queue = LiveRequestQueue()
    val blob = Blob(mimeType = "image/jpeg", data = byteArrayOf(7))

    queue.sendRealtime(RealtimeInput.Video(blob))
    queue.sendActivityStart()
    queue.sendAudioStreamEnd()
    queue.close()

    val inputs = queue.receiveAll().mapNotNull { it.input }

    assertEquals(
      listOf(RealtimeInput.Video(blob), RealtimeInput.ActivityStart, RealtimeInput.AudioStreamEnd),
      inputs,
    )
  }

  @Test
  fun send_stateDeltaWithoutContent_isDelivered() = runBlocking {
    val queue = LiveRequestQueue()

    queue.send(LiveRequest(stateDelta = mapOf("key" to "value")))
    queue.close()

    assertEquals(mapOf("key" to "value"), queue.receiveAll().first().stateDelta)
  }

  @Test
  fun receiveRequest_calledAgainAfterTheEnd_returnsNull() = runBlocking {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("first pass"))
    queue.close()

    val firstPass = queue.receiveAll()
    assertEquals(
      "first pass",
      assertIs<ContentInput>(firstPass.single().input).content.parts.single().text,
    )

    assertTrue(queue.receiveAll().isEmpty())
  }

  @Test
  fun receiveRequest_calledAgainAfterCancellation_returnsLaterRequests() = runBlocking {
    val queue = LiveRequestQueue()
    val firstReceived = CompletableDeferred<Unit>()
    val first = launch { while (queue.receiveRequest() != null) firstReceived.complete(Unit) }

    queue.sendContent(userMessage("before cancelling"))
    firstReceived.await()
    first.cancelAndJoin()

    queue.sendContent(userMessage("after cancelling"))
    queue.close()

    val second = queue.receiveAll()
    assertTrue(
      second.any {
        (it.input as? ContentInput)?.content?.parts?.single()?.text == "after cancelling"
      }
    )
    assertTrue(second.none { it.close }, "no close sentinel")
  }

  @Test
  fun receiveRequest_receiverCancelledAfterARequestWasHandedToIt_returnsItOnTheNextCall() =
    runBlocking {
      val queue = LiveRequestQueue()
      // Undispatched, so the receiver is already suspended on the empty queue when we send.
      val receiver =
        launch(start = CoroutineStart.UNDISPATCHED) {
          val unused = queue.receiveRequest()
        }

      queue.sendContent(userMessage("handed over"))
      // The receiver got the request but hasn't run yet; cancelling now calls onUndeliveredElement.
      receiver.cancelAndJoin()
      queue.close()

      assertTrue(receiver.isCancelled)
      val request = assertNotNull(queue.receiveRequest(), "the handed-over request was lost")
      assertEquals("handed over", assertIs<ContentInput>(request.input).content.parts.single().text)
      assertNull(queue.receiveRequest(), "delivered once, then the end")
    }

  // Below, the next receiver starts before the cancelled one has run and handed its request back.

  @Test
  fun receiveRequest_nextReceiverStartsBeforeTheCancelledOneRuns_keepsSendOrder() = runBlocking {
    val queue = LiveRequestQueue()
    val first =
      launch(start = CoroutineStart.UNDISPATCHED) {
        val unused = queue.receiveRequest()
      }
    queue.sendContent(userMessage("handed over"))
    first.cancel()
    queue.sendContent(userMessage("sent later"))

    val next = async(start = CoroutineStart.UNDISPATCHED) { queue.receiveRequest() }
    first.join()
    val received = listOf(next.await(), queue.receiveRequest())

    assertEquals(listOf("handed over", "sent later"), received.map { it?.text() })
  }

  @Test
  fun receiveRequest_nextReceiverStartsBeforeTheCancelledOneRunsAfterClose_returnsTheRequest() =
    runBlocking {
      val queue = LiveRequestQueue()
      val first =
        launch(start = CoroutineStart.UNDISPATCHED) {
          val unused = queue.receiveRequest()
        }
      queue.sendContent(userMessage("handed over"))
      first.cancel()
      queue.close()

      val next = async(start = CoroutineStart.UNDISPATCHED) { queue.receiveRequest() }

      val request = assertNotNull(next.await(), "the handed-over request was lost")
      assertEquals("handed over", request.text())
      assertNull(queue.receiveRequest(), "delivered once, then the end")
    }

  @Test
  fun receiveRequest_twoReceiversCancelledBeforeEitherRuns_returnsBothRequests() = runBlocking {
    val queue = LiveRequestQueue()
    val first =
      launch(start = CoroutineStart.UNDISPATCHED) {
        val unused = queue.receiveRequest()
      }
    queue.sendContent(userMessage("one"))
    first.cancel()
    val second =
      launch(start = CoroutineStart.UNDISPATCHED) {
        val unused = queue.receiveRequest()
      }
    queue.sendContent(userMessage("two"))
    second.cancel()
    joinAll(first, second)
    queue.close()

    assertEquals(listOf("one", "two"), queue.receiveAll().map { it.text() })
  }

  @Test
  fun receiveRequest_calledByACancelledReceiver_leavesTheRequestForTheNextOne() = runBlocking {
    val queue = LiveRequestQueue()
    queue.sendContent(userMessage("queued"))

    // A queued request is returned without suspending, so only a check stops this receiver.
    val receiver = launch {
      cancel()
      assertFailsWith<CancellationException> { queue.receiveRequest() }
    }
    receiver.join()
    queue.close()

    assertEquals(listOf("queued"), queue.receiveAll().map { it.text() })
  }

  @Test
  fun send_emptyStateDeltaMutatedAfterSending_deliversItEmpty() = runBlocking {
    val queue = LiveRequestQueue()
    val stateDelta = mutableMapOf<String, Any>()

    queue.send(LiveRequest(stateDelta = stateDelta))
    stateDelta["k"] = "v"
    queue.close()

    assertEquals(emptyMap(), queue.receiveAll().single().stateDelta)
  }

  @Test
  fun discardAnswersTo_sameIdAnsweredAfterTheStop_isStillReceived(): Unit = runBlocking {
    val queue = LiveRequestQueue()

    queue.sendContent(userFunctionResponse("monitor", "c1", mapOf("n" to 1)))
    queue.discardAnswersTo(listOf("c1"))
    queue.sendContent(userFunctionResponse("monitor", "c1", mapOf("n" to 2)))
    queue.close()

    val received = queue.receiveAll().map { assertIs<ContentInput>(it.input).content }
    assertEquals(listOf(userFunctionResponse("monitor", "c1", mapOf("n" to 2))), received)
  }

  @Test
  fun discardAnswersTo_answerBesideText_keepsTheOtherParts(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val stale = userFunctionResponse("monitor", "c1", mapOf("n" to 1)).parts.single()
    val kept = userFunctionResponse("approve", "c2", mapOf("ok" to true)).parts.single()

    queue.send(
      LiveRequest(
        ContentInput(userMessage(stale, kept, Part(text = "hello"))),
        stateDelta = mapOf("k" to "v"),
      )
    )
    queue.discardAnswersTo(listOf("c1"))
    queue.close()

    val received = assertNotNull(queue.receiveQueued())
    assertEquals(
      userMessage(kept, Part(text = "hello")),
      assertIs<ContentInput>(received.request.input).content,
    )
    assertEquals(mapOf("k" to "v"), received.request.stateDelta)
    // A kept answer leaves the rest mixed, so the usual rules for mixed content still apply.
    assertFalse(received.besideAnswers)
  }

  @Test
  fun discardAnswersTo_answerBesideText_marksTheTextAsSentBesideAnswers(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val stale = userFunctionResponse("monitor", "c1", mapOf("n" to 1)).parts.single()

    queue.sendContent(userMessage(stale, Part(text = "hello")))
    queue.discardAnswersTo(listOf("c1"))
    queue.close()

    val received = assertNotNull(queue.receiveQueued())
    assertEquals(userMessage("hello"), assertIs<ContentInput>(received.request.input).content)
    assertTrue(received.besideAnswers)
  }

  @Test
  fun discardAnswersTo_onlyAnswersWithAStateDelta_keepsTheDeltaAlone(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val stale = userFunctionResponse("monitor", "c1", mapOf("n" to 1))

    queue.send(LiveRequest(ContentInput(stale), stateDelta = mapOf("k" to "v")))
    queue.discardAnswersTo(listOf("c1"))
    queue.close()

    val received = queue.receiveAll().single()
    assertNull(received.input)
    assertEquals(mapOf("k" to "v"), received.stateDelta)
  }

  @Test
  fun discardAnswersTo_ownAnswerWithAKeptAnswerToo_isReceivedAsQueued(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val stale = userFunctionResponse("monitor", "c1", mapOf("n" to 1)).parts.single()
    val kept = userFunctionResponse("approve", "c2", mapOf("ok" to true)).parts.single()
    val request = LiveRequest(ContentInput(userMessage(stale, kept)))

    assertTrue(queue.enqueue(request, ownAnswer = true))
    queue.discardAnswersTo(listOf("c1"))
    queue.close()

    // The live flow tracks its own answers by identity, so one is never rebuilt.
    assertSame(request, assertNotNull(queue.receiveQueued()).request)
  }

  @Test
  fun receiveQueued_callersEqualAnswerAndOwnAnswer_carriesEachOrigin() = runBlocking {
    val queue = LiveRequestQueue()
    val answer = userFunctionResponse("approve", "c1", mapOf("ok" to true))

    queue.sendContent(answer)
    queue.sendOwnAnswer(answer)
    queue.close()
    val callers = assertNotNull(queue.receiveQueued())
    val own = assertNotNull(queue.receiveQueued())

    assertFalse(callers.ownAnswer)
    assertTrue(own.ownAnswer)
    assertEquals(answer, assertIs<ContentInput>(own.request.input).content)
  }

  @Test
  fun receiveQueued_receiverCancelledAfterOwnAnswerHandedToIt_redeliversWithOrigin() = runBlocking {
    val queue = LiveRequestQueue()
    val receiver =
      launch(start = CoroutineStart.UNDISPATCHED) {
        val unused = queue.receiveQueued()
      }

    queue.sendOwnAnswer(userFunctionResponse("approve", "c1", mapOf("status" to "pending")))
    receiver.cancelAndJoin()
    queue.close()

    val redelivered = assertNotNull(queue.receiveQueued())
    assertTrue(redelivered.ownAnswer)
    assertNull(queue.receiveQueued())
  }

  @Test
  fun discardAnswersTo_ownAnswerQueuedBeforeTheDiscard_isSkipped() = runBlocking {
    val queue = LiveRequestQueue()
    val kept = userFunctionResponse("approve", "c2", mapOf("status" to "pending"))

    queue.sendOwnAnswer(userFunctionResponse("approve", "c1", mapOf("status" to "pending")))
    queue.sendOwnAnswer(kept)
    queue.discardAnswersTo(listOf("c1"))
    queue.close()

    val received = assertNotNull(queue.receiveQueued())
    assertTrue(received.ownAnswer)
    assertEquals(kept, assertIs<ContentInput>(received.request.input).content)
    assertNull(queue.receiveQueued())
  }

  @Test
  fun sendOwnAnswer_afterClose_isDropped() = runBlocking {
    val queue = LiveRequestQueue()
    queue.close()

    queue.sendOwnAnswer(userFunctionResponse("approve", "c1", mapOf("status" to "pending")))

    assertNull(queue.receiveQueued())
  }

  @Test
  fun discardRequests_anEqualRequestQueuedEarlier_isStillReceived() {
    runBlocking {
      val queue = LiveRequestQueue()
      val earlier = LiveRequest(ContentInput(userFunctionResponse("lookup", "c1", mapOf("n" to 1))))
      val answer = earlier.copy()

      assertTrue(queue.enqueue(earlier))
      assertTrue(queue.enqueue(answer))
      queue.discardRequests(listOf(answer))
      queue.close()

      assertSame(earlier, queue.receiveAll().single())
    }
  }

  @Test
  fun holdBackgroundAnswers_untilReleased_passesOtherInputAndKeepsHoldableAnswersInOrder() =
    runBlocking {
      val queue = LiveRequestQueue()
      queue.holdBackgroundAnswers()

      assertTrue(queue.sendHoldable("lookup", "c1"))
      queue.sendContent(userFunctionResponse("approve", "c2", mapOf("ok" to true)))
      queue.sendOwnAnswer(userFunctionResponse("ticker", "c3", mapOf("tick" to 1)))
      assertTrue(queue.sendHoldable("notify", "c4"))
      queue.sendContent(userMessage("hello"))
      queue.releaseHeldAnswers()
      queue.close()

      val received = queue.receiveAll().map { it.answerIdOrText() }
      assertEquals(listOf("c2", "c3", "hello", "c1", "c4"), received)
    }

  @Test
  fun holdBackgroundAnswers_dropOrDiscard_dropsHeldAnswers() = runBlocking {
    val queue = LiveRequestQueue()
    queue.holdBackgroundAnswers()
    val notify = LiveRequest(ContentInput(userFunctionResponse("notify", "c2", mapOf("n" to 2))))
    assertTrue(queue.sendHoldable("lookup", "c1"))
    assertTrue(queue.enqueue(notify, ownAnswer = true, holdable = true))
    assertTrue(queue.sendHoldable("cache", "c3"))
    queue.sendContent(userMessage("hello"))
    // Reading the caller's turn first leaves the three answers held when the discards come.
    assertEquals("hello", queue.receiveRequest()?.text())

    queue.discardAnswersTo(listOf("c1"))
    queue.discardRequests(listOf(notify))
    queue.releaseHeldAnswers()
    queue.holdBackgroundAnswers()
    assertTrue(queue.sendHoldable("watch", "c4"))
    queue.dropHeldAnswers()
    assertTrue(queue.sendHoldable("ping", "c5"))
    queue.close()

    assertEquals(listOf("c3", "c5"), queue.receiveAll().map { it.answerIdOrText() })
  }

  @Test
  fun holdBackgroundAnswersForTurn_withNothingElseQueued_releasesThemAtItsLimit() = runBlocking {
    val queue = LiveRequestQueue()
    queue.holdBackgroundAnswersForTurn()
    assertTrue(queue.sendHoldable("lookup", "c1"))

    assertNull(withTimeoutOrNull(500.milliseconds) { queue.receiveRequest() })
    assertEquals("c1", withTimeout(2.seconds) { queue.receiveRequest() }?.answerIdOrText())
  }

  @Test
  fun holdBackgroundAnswersForTurn_thenAStepHold_keepsThemPastItsLimit() = runBlocking {
    val queue = LiveRequestQueue()
    queue.holdBackgroundAnswersForTurn()
    assertTrue(queue.sendHoldable("lookup", "c1"))
    queue.holdBackgroundAnswers()
    queue.sendContent(userMessage("hello"))
    assertEquals("hello", queue.receiveRequest()?.text())

    assertNull(withTimeoutOrNull(1500.milliseconds) { queue.receiveRequest() })
    queue.releaseHeldAnswers()
    assertEquals("c1", queue.receiveRequest()?.answerIdOrText())
  }

  @Test
  fun holdBackgroundAnswersForTurn_dropQueuedBeforeItsLimit_dropsThem() = runBlocking {
    val queue = LiveRequestQueue()
    queue.holdBackgroundAnswersForTurn()
    assertTrue(queue.sendHoldable("lookup", "c1"))
    queue.sendContent(userMessage("first"))
    assertEquals("first", queue.receiveRequest()?.text())
    queue.dropHeldAnswers()
    queue.sendContent(userMessage("hello"))

    delay(1100.milliseconds)

    assertEquals("hello", queue.receiveRequest()?.text())
  }

  @Test
  fun holdBackgroundAnswers_closedWhileHolding_dropsTheHeldAnswers() = runBlocking {
    val queue = LiveRequestQueue()
    queue.holdBackgroundAnswers()
    assertTrue(queue.sendHoldable("lookup", "c1"))
    queue.sendContent(userMessage("hello"))
    queue.close()

    val queued = queue.sendHoldable("notify", "c2")
    queue.releaseHeldAnswers()

    assertFalse(queued)
    assertEquals(listOf("hello"), queue.receiveAll().map { it.answerIdOrText() })
  }
}

private fun LiveRequest.text(): String? = (input as? ContentInput)?.content?.parts?.single()?.text

/** The id of the call this request answers, or else its text. */
private fun LiveRequest.answerIdOrText(): String? =
  (input as? ContentInput)?.content?.parts?.single()?.functionResponse?.id ?: text()

/** Receives until the queue ends, as the live flow's sender does. */
private suspend fun LiveRequestQueue.receiveAll(): List<LiveRequest> {
  val requests = mutableListOf<LiveRequest>()
  while (true) requests += receiveRequest() ?: break
  return requests
}

/**
 * Queues the agent's own answer to [id] / [name] as one [LiveRequestQueue.holdBackgroundAnswers]
 * holds.
 */
private fun LiveRequestQueue.sendHoldable(name: String, id: String): Boolean =
  enqueue(
    LiveRequest(ContentInput(userFunctionResponse(name, id, mapOf("n" to id)))),
    ownAnswer = true,
    holdable = true,
  )
