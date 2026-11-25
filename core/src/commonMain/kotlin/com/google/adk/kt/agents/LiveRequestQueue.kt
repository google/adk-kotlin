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

@file:OptIn(ExperimentalAtomicApi::class)

package com.google.adk.kt.agents

import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.models.hasFunctionResponse
import com.google.adk.kt.types.Content
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmOverloads
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A [LiveRequest] taken off a [LiveRequestQueue], paired with whether the agent queued it as its
 * own tool answer rather than the caller sending it, and whether that answer may be held.
 *
 * @property besideAnswers whether [request] is what is left of a caller's content after its answers
 *   were discarded; the session does not store it, just as it would not beside the answers.
 */
internal data class QueuedLiveRequest(
  val request: LiveRequest,
  val ownAnswer: Boolean = false,
  val holdable: Boolean = false,
  val besideAnswers: Boolean = false,
)

/**
 * The input side of a live conversation: everything the user sends reaches the agent through one of
 * these, from any thread and without suspending, so audio can be pushed from a microphone callback
 * or a UI handler without a coroutine. One live connection reads a queue at a time, so give each
 * concurrent live run its own.
 *
 * The cost is an unbounded queue: a producer faster than the agent grows it without limit, an entry
 * per audio chunk spoken.
 *
 * ADK Python makes the same trade, with an `asyncio.Queue` that sets no maximum.
 */
class LiveRequestQueue : AutoCloseable {
  /**
   * Holds a request the channel already handed to a [receiveQueued] call that was then cancelled,
   * so the next call returns it instead of losing it. That happens, for example, when a reconnect
   * or a transfer to another agent cancels the reader and starts a new one on the same queue. One
   * slot is enough because [receiving] lets only one call run at a time.
   */
  private val redelivery = AtomicReference<QueuedLiveRequest?>(null)
  private val channel =
    Channel<QueuedLiveRequest>(Channel.UNLIMITED, onUndeliveredElement = { redelivery.store(it) })

  /**
   * Lets one [receiveQueued] call run at a time, so a cancelled call's request is already in
   * [redelivery] before the next call looks there.
   */
  private val receiving = Mutex()

  /** The coroutine that last claimed this queue by reading it with an agent name. */
  private val reader = AtomicReference<Job?>(null)

  /**
   * Completed by [close], so the live flow can see the caller hang up directly rather than wait for
   * a pending receive to drain, as ADK Python reads `live_request_queue.closed`.
   */
  private val _closed = CompletableDeferred<Unit>()

  // Backs [isClosed]; [close] sets it before it closes the channel.
  private val closeRequested = AtomicBoolean(false)

  // Skips its call ids' answers and its requests until its mark, queued behind them, is received.
  private class Discard(
    val callIds: Set<String>,
    val requests: List<LiveRequest> = emptyList(),
    val mark: QueuedLiveRequest = QueuedLiveRequest(LiveRequest()),
  )

  private val discards = AtomicReference<List<Discard>>(emptyList())

  // The ids of background answer events whose answers no hold keeps from the model.
  private val unheldAnswerEvents = AtomicReference(emptySet<String>())

  /** Notes that no hold keeps the background answer [eventId] carries from the model. */
  internal fun markAnswerUnheld(eventId: String) = unheldAnswerEvents.mutate { it + eventId }

  /** Whether [markAnswerUnheld] noted [eventId] since the last [clearUnheldAnswers]. */
  internal fun isAnswerUnheld(eventId: String): Boolean = eventId in unheldAnswerEvents.load()

  /** Forgets the answers [markAnswerUnheld] noted, once the live node that read them is done. */
  internal fun clearUnheldAnswers() {
    unheldAnswerEvents.store(emptySet())
  }

  // Queued by the hold, release and drop calls, so the reader applies each in order.
  private val holdMark = QueuedLiveRequest(LiveRequest())
  private val turnHoldMark = QueuedLiveRequest(LiveRequest())
  private val releaseMark = QueuedLiveRequest(LiveRequest())
  private val dropMark = QueuedLiveRequest(LiveRequest())

  // Used only under [receiving]: whether holdable answers are held, those held, and those
  // released but not yet returned.
  private var holding = false
  private var holdEnds: TimeSource.Monotonic.ValueTimeMark? = null
  private val heldAnswers = ArrayDeque<QueuedLiveRequest>()
  private val releasedAnswers = ArrayDeque<QueuedLiveRequest>()

  /**
   * Whether the caller has closed this queue, with [close] or a [send] of a [LiveRequest.close]
   * request. Once true, it stays true.
   */
  val isClosed: Boolean
    get() = closeRequested.load()

  /** Completes when the caller closes the queue. */
  internal val closed: Deferred<Unit>
    get() = _closed

  /**
   * Whether the caller has closed the queue and every request sent before the close has been
   * received. A queued marker, such as one from [holdBackgroundAnswers], still counts as unread.
   */
  internal suspend fun isDrainedAfterClose(): Boolean =
    isClosed &&
      receiving.withLock {
        if (releasedAnswers.isNotEmpty() || redelivery.load() != null) return@withLock false
        val next = channel.tryReceive()
        // Peeked under [receiving], so the next receive still returns it first.
        next.getOrNull()?.let { redelivery.store(it) }
        next.isClosed
      }

  /** Returns the next queued item, as [receiveRequest] does, paired with its origin. */
  internal suspend fun receiveQueued(): QueuedLiveRequest? = receiving.withLock {
    nextKeptRequest()
  }

  /**
   * Returns the next queued item, as [receiveQueued] does, for the calling coroutine, this queue's
   * reader until it stops. A queue has one reader at a time, whichever run reads it: two reading at
   * once would each get part of the input, so the second one fails instead, naming its [agent].
   *
   * The reader is the calling coroutine's own [Job], so every read of one connection must come from
   * its reading coroutine itself.
   *
   * @throws IllegalStateException if another reader of this queue is still active; no request is
   *   taken.
   */
  internal suspend fun receiveQueued(agent: String): QueuedLiveRequest? {
    claimReader(agent, currentCoroutineContext().job)
    return receiveQueued()
  }

  /**
   * Returns the next request in send order, or null after [close] once every request sent before it
   * has been returned, skipping what [discardAnswersTo] and [discardRequests] dropped. Calls run
   * one at a time: a call that is already cancelled takes nothing, and a request taken by a call
   * cancelled while it waited is returned by the next one. A returned request never has
   * [LiveRequest.close] set, and one whose [LiveRequest.input] is null carries only a
   * [LiveRequest.stateDelta], which may be empty. Held answers come once released.
   */
  internal suspend fun receiveRequest(): LiveRequest? = receiveQueued()?.request

  /**
   * Fails, naming [agent], if another reader of this queue is already reading, so that case opens
   * no connection; [receiveQueued] still claims the reader.
   */
  internal suspend fun checkNoOtherReader(agent: String) {
    currentCoroutineContext().ensureActive()
    check(reader.load()?.isActive != true) { otherReaderMessage(agent) }
  }

  private fun claimReader(agent: String, job: Job) {
    // A cancelled caller stops, rather than failing as a second reader would.
    job.ensureActive()
    while (true) {
      val current = reader.load()
      if (current === job) return
      // A cancelled reader counts as gone, since the next one may start before it finishes.
      check(current == null || !current.isActive) { otherReaderMessage(agent) }
      if (reader.compareAndSet(current, job)) return
    }
  }

  private fun otherReaderMessage(agent: String) =
    "Live agent '$agent' found another reader already reading its LiveRequestQueue; " +
      "live agents that share a queue must read it one at a time."

  private suspend fun nextKeptRequest(): QueuedLiveRequest? {
    while (true) {
      // A queued request returns without suspending, so check for cancellation here.
      currentCoroutineContext().ensureActive()
      val queued =
        releasedAnswers.removeFirstOrNull() ?: redelivery.exchange(null) ?: receiveWhileHolding()
      val passed = discards.load().find { it.mark === queued }
      when {
        queued === holdMark || queued === turnHoldMark -> {
          holding = true
          holdEnds =
            if (queued === turnHoldMark) TimeSource.Monotonic.markNow() + TURN_HOLD else null
        }
        queued === releaseMark || queued === dropMark -> {
          if (queued === releaseMark) releasedAnswers += heldAnswers
          heldAnswers.clear()
          holding = false
          holdEnds = null
        }
        passed != null -> {
          // Held answers are the agent's own, never rebuilt, so the discard only drops them whole.
          heldAnswers.removeAll { withoutDiscarded(it) == null }
          discards.mutate { it - passed }
        }
        queued == null -> return null
        else -> {
          val kept = withoutDiscarded(queued) ?: continue
          if (holding && kept.holdable) heldAnswers += kept else return kept
        }
      }
    }
  }

  // A turn's hold lets its answers through at its limit, so a model that waits for them gets them.
  private suspend fun receiveWhileHolding(): QueuedLiveRequest? {
    val ends = holdEnds
    if (ends == null || heldAnswers.isEmpty()) return channel.receiveCatching().getOrNull()
    // What is already queued comes first, so a drop or close queued before the limit still applies.
    val buffered = channel.tryReceive()
    if (buffered.isSuccess || buffered.isClosed) return buffered.getOrNull()
    val result = withTimeoutOrNull(-ends.elapsedNow()) { channel.receiveCatching() }
    return if (result == null) releaseMark else result.getOrNull()
  }

  /**
   * Returns a caller's request without its answers to discarded calls, keeping its other parts and
   * its state change; null when neither is left or the request itself was discarded. The agent's
   * own answers, which the live flow tracks by identity, are only dropped whole.
   */
  private fun withoutDiscarded(queued: QueuedLiveRequest): QueuedLiveRequest? {
    val request = queued.request
    val current = discards.load()
    if (current.isEmpty()) return queued
    if (current.any { discard -> discard.requests.any { it === request } }) return null
    val input = request.input as? ContentInput ?: return queued
    val ids = current.flatMapTo(mutableSetOf()) { it.callIds }
    val parts = input.content.parts
    if (parts.none { it.functionResponse?.id in ids }) return queued
    val kept = parts.filter { it.functionResponse?.id !in ids }
    if (kept.isEmpty() && request.stateDelta.isEmpty()) return null
    if (queued.ownAnswer) return queued
    if (kept.isEmpty()) return queued.copy(request = request.copy(input = null))
    val rest = ContentInput(input.content.copy(parts = kept), input.partial)
    return queued.copy(
      request = request.copy(input = rest),
      besideAnswers = !rest.hasFunctionResponse,
    )
  }

  /**
   * Holds back the holdable answers queued from now on, so the model hears none of them until
   * [releaseHeldAnswers] or [dropHeldAnswers]; everything else still goes through.
   */
  internal fun holdBackgroundAnswers() {
    val unused = channel.trySend(holdMark)
  }

  /**
   * Holds back the holdable answers queued from now on, as [holdBackgroundAnswers] does, but for at
   * most a second, in case the model waits for them to end its turn.
   */
  internal fun holdBackgroundAnswersForTurn() {
    val unused = channel.trySend(turnHoldMark)
  }

  /** Lets the held answers through, in the order they came, and stops holding. */
  internal fun releaseHeldAnswers() {
    val unused = channel.trySend(releaseMark)
  }

  /** Drops the held answers, and stops holding. */
  internal fun dropHeldAnswers() {
    val unused = channel.trySend(dropMark)
  }

  /**
   * Removes the answers to [callIds] from the caller's already queued requests, skipping one left
   * with neither parts nor a state change, so a stopped stream reaches no connection; the agent's
   * own answers are only skipped whole. Answers sent afterwards are kept, even under a reused id.
   */
  internal fun discardAnswersTo(callIds: Collection<String>) {
    if (callIds.isNotEmpty()) skipUntilMark(Discard(callIds.toSet()))
  }

  /** Skips [requests] while still queued, by identity, so an equal request is still received. */
  internal fun discardRequests(requests: Collection<LiveRequest>) {
    if (requests.isNotEmpty()) skipUntilMark(Discard(emptySet(), requests.toList()))
  }

  private fun skipUntilMark(discard: Discard) {
    discards.mutate { it + discard }
    // Fails only once closed, when nothing new is queued, so the discard can stay.
    val unused = channel.trySend(discard.mark)
  }

  /**
   * Queues [request] itself rather than a copy, so [discardRequests] can find it; [ownAnswer] marks
   * tool answers the agent made itself rather than the caller sending them, and [holdable] those
   * [holdBackgroundAnswers] may hold, whose events the session already keeps.
   *
   * @return whether the request was queued; false only once the queue is closed.
   */
  internal fun enqueue(
    request: LiveRequest,
    ownAnswer: Boolean = false,
    holdable: Boolean = false,
  ): Boolean = channel.trySend(QueuedLiveRequest(request, ownAnswer, holdable)).isSuccess

  /**
   * Sends [content], tool answers the agent made itself, marked so the live flow can tell them from
   * the caller's: only a caller's answer stops a workflow node waiting on a long-running call.
   */
  internal fun sendOwnAnswer(content: Content) {
    val unused = enqueue(LiveRequest(ContentInput(content, partial = false)), ownAnswer = true)
  }

  /**
   * Sends [request]; a [LiveRequest.close] request delivers its [LiveRequest.stateDelta], then
   * closes the queue.
   *
   * Copies [LiveRequest.stateDelta], so later changes to the caller's map don't reach the queued
   * request.
   *
   * Use this one to attach a [LiveRequest.stateDelta]; the other senders send input without one.
   */
  fun send(request: LiveRequest) {
    val queued = request.copy(stateDelta = request.stateDelta.toMap())
    // Forward the state change before closing so it is delivered like any other request.
    if (queued.close) {
      if (queued.stateDelta.isNotEmpty()) {
        val unused = channel.trySend(QueuedLiveRequest(queued.copy(close = false)))
      }
      close()
      return
    }
    val unused = enqueue(queued)
  }

  /**
   * Sends content in turn-by-turn mode.
   *
   * Throws [IllegalArgumentException] if [content] breaks a [ContentInput] rule. A complete turn
   * with no function response is recorded in the session by the `LlmAgent` live flow; a partial one
   * is not, and one holding a function response records only answers to long-running calls a
   * workflow node waits on.
   *
   * @param partial Whether this update leaves the model's current turn open.
   */
  @JvmOverloads
  fun sendContent(content: Content, partial: Boolean = false) {
    send(LiveRequest(ContentInput(content, partial)))
  }

  /**
   * Sends a [RealtimeInput.Audio] chunk, a [RealtimeInput.Video] frame, or an activity signal in
   * realtime mode.
   */
  fun sendRealtime(input: RealtimeInput) {
    send(LiveRequest(input))
  }

  /** Marks the start of user activity, when automatic activity detection is disabled. */
  fun sendActivityStart() {
    sendRealtime(RealtimeInput.ActivityStart)
  }

  /** Marks the end of user activity, when automatic activity detection is disabled. */
  fun sendActivityEnd() {
    sendRealtime(RealtimeInput.ActivityEnd)
  }

  /** Marks the end of the audio stream, forcing the model to flush what it has. */
  fun sendAudioStreamEnd() {
    sendRealtime(RealtimeInput.AudioStreamEnd)
  }

  /**
   * Closes the queue; calling it again is harmless, and the queue cannot be reopened.
   *
   * Close is ordered: requests sent before it are still delivered, and anything sent after it is
   * silently dropped. If background tool calls are running, the live run waits up to
   * [LiveRunConfig.toolFinishTimeout] (10 seconds by default; zero skips the wait) before stopping
   * them (up to 1 second more for cancellation).
   */
  override fun close() {
    // First, so a reader that reaches the end of the requests already sees isClosed.
    closeRequested.store(true)
    // Returns false on a second close.
    val unused = channel.close()
    // Last, so its waiters find the channel closed; a second close completes nothing new.
    _closed.complete(Unit)
  }

  internal companion object {
    /** How long a turn's hold keeps answers at most, should the model wait for them. */
    val TURN_HOLD = 1.seconds
  }
}
