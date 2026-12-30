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
@file:OptIn(ExperimentalCascadeLiveApi::class)

package com.google.adk.kt.models

import com.google.adk.kt.agents.TaskAgentTool
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Transcription
import com.google.genai.kotlin.GenAiApiException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The [LiveConnection] of a [CascadeLive] model: [stt] recognizes the user's turns, [model] answers
 * each with a streamed request over the conversation so far, and [tts], if set, speaks the answer;
 * without it, the answer's text counts as spoken as it streams, and only a reply that outlasts a
 * background handover's wait is cut off.
 *
 * The conversation records the model's text only once spoken, and on an interruption only the part
 * the user heard, or without a TTS the text streamed so far. Each turn's responses end with
 * turn-complete, with two exceptions: a turn ending in calls that are not all non-blocking omits it
 * and resumes when responses to its calls arrive through [sendContent] (unless a handover follows);
 * and a turn cut off by the user, or cut off while speaking by a function response or a handover,
 * ends with `interrupted` (a turn cut off before it speaks by a function response or a handover
 * ends with neither).
 */
@OptIn(ExperimentalAtomicApi::class)
internal class CascadeLiveConnection(
  private val request: LlmRequest,
  private val model: Model,
  private val stt: SpeechToText,
  private val tts: TextToSpeech?,
  callerContext: CoroutineContext = EmptyCoroutineContext,
  // Time since an arbitrary start, for playback and speech waits; tests use a fake clock.
  private val now: () -> Duration =
    TimeSource.Monotonic.markNow().let { start -> start::elapsedNow },
  // Times speech waits, a deferred turn's and a handover's; tests drive it by their clock.
  private val sleep: suspend (Duration) -> Unit = { delay(it) },
) : SingleCollectorLiveConnection() {

  /**
   * Runs every coroutine that reads or writes the state below, one at a time, so the state needs no
   * lock; see [serialDispatcherFor].
   */
  private val serial: CoroutineDispatcher = serialDispatcherFor(callerContext)

  /** Scope for the speech-to-text pump and the turns; the caller's context without its Job. */
  private val scope = CoroutineScope(callerContext.minusKey(Job) + Job() + serial)

  /**
   * Tracks the user's speech as read by the live flow; markers that end a wait are sent through
   * [respond].
   */
  private val speech = FinishedInputSpeech(scope, ::respond)

  /**
   * The conversation replayed to [model] on every turn: completed turns only, with the model's text
   * as spoken. Audio and saved live blobs are dropped, as [GeminiLiveConnection] drops them.
   */
  private var contents: MutableList<Content> = request.contents.withoutMedia().toMutableList()

  /**
   * The config from [request] for [model], without the tool behaviors that only live connections
   * support.
   */
  private val reasoningConfig = request.config.withoutToolBehaviors()

  /**
   * Whether [model] takes a call followed by other turns before its response; if not, each request
   * answers every call in the turn right after it.
   */
  private val takesDeferredResponses = model.resolvedCapabilities.deferredFunctionResponses

  /**
   * Names of functions that [request] declares as [Behavior.NON_BLOCKING], as a live run does for
   * non-blocking and streaming tools.
   */
  private val nonBlockingTools: Set<String> =
    request.config.tools
      .orEmpty()
      .flatMap { it.functionDeclarations.orEmpty() }
      .filter { it.behavior == Behavior.NON_BLOCKING }
      .mapTo(mutableSetOf()) { it.name }

  /** Client audio for [stt]; [AudioItem.SegmentEnd] ends the current segment. Never full. */
  private val audioIn = Channel<AudioItem>(Channel.UNLIMITED)

  /** Non-audio MIME types already logged as dropped, so each is logged once. */
  private val droppedMimeTypes = mutableSetOf<String?>()

  /** What [receive] yields; closed, with the fatal failure if any, when the connection ends. */
  // A reader cancelled mid-receive drops the response; the drain can still collect its speech.
  private val out = Channel<LlmResponse>(Channel.UNLIMITED, onUndeliveredElement = ::keepUnread)

  /** Signals that new input needs a turn; [runTurns] starts it once the current one has ended. */
  private val inputReady = Channel<Unit>(Channel.CONFLATED)

  private var state = TurnState.LISTENING

  /** The current turn's spoken sentences, each with the offset of its audio in the turn. */
  private val spokenMarks = mutableListOf<SpokenMark>()

  /** Total audio synthesized in the current turn, in milliseconds. */
  private var turnAudioMs = 0.0

  /** Where the sentence being synthesized starts in the turn's audio, in milliseconds. */
  private var sentenceStartMs = 0.0

  /** When the current turn's first audio chunk was emitted, by [now]; null before any audio. */
  private var playbackStart: Duration? = null

  /** Calls whose responses must arrive before other input is added to [contents]. */
  private val awaitedCalls = mutableListOf<AwaitedCall>()

  /**
   * Finished speech held during a listen-only turn, emitted after the turn's reply so the session
   * stores it in the same order as [contents]. A typed turn sent in the meantime, or an answer to a
   * call the model does not wait for, is stored on arrival, so the session can record it before
   * this speech while [contents] has the speech first.
   */
  private val heldSpeech = mutableListOf<String>()

  /**
   * Whether finished speech is currently held. True from the start of a listen-only turn until its
   * reply, or the due responses to its calls, have been sent.
   */
  private var holdsSpeech = false

  /**
   * The last response handed to the live flow, held until the caller takes its event or the
   * response is handled.
   */
  private val inFlight = AtomicReference<LlmResponse?>(null)

  /** Finished transcriptions dropped by a reader cancelled while receiving them, in order. */
  private val unread = AtomicReference(emptyList<LlmResponse>())

  /**
   * Finished speech whose event the caller took before its screening's outcome reached the caller.
   * A reader cancelled before then leaves it set, so the speech drain screens the speech again.
   */
  private val unscreened = AtomicReference<LlmResponse?>(null)

  /** Input that arrived while [awaitedCalls] was not empty, in order. */
  private val heldInput = mutableListOf<Content>()

  /** The parts of the responses to the due calls so far, which join [contents] as one turn. */
  private val dueAnswers = mutableListOf<Part>()

  /**
   * IDs of calls in the current call turn that are not in [awaitedCalls]. The turn does not wait
   * for these calls, but a response to one of them is added to [dueAnswers] if it arrives before
   * all awaited calls are answered.
   */
  private val unawaitedCallIds = mutableSetOf<String>()

  /**
   * Where the current turn's model content goes in [contents], before input that came during it.
   */
  private var turnOutputAt = 0

  private var turn: Job? = null
  private var closed = false

  /**
   * Whether a handover has been recorded via [startHandover] or [recordHandoverAnswer]. Once set,
   * the connection starts no further model turns.
   */
  private var handedOver = false

  // Speech signals set the tracker; utterance ends, typed turns and the bound clear it.

  /**
   * When [stt] or the client last signaled the user's speech, by [now]; null unless the user is
   * mid-utterance, as read from [stt]'s events and client activity signals.
   */
  private var lastSpeechAt: Duration? = null

  /** Whether the client signaled activity start and has not yet ended that activity. */
  private var clientActivityOpen = false

  /** Client activities started whose segment [stt] has not finished, including an open one. */
  private var clientActivities = 0

  /** The timer of a handover waiting out the user's utterance, which [endUserSpeech] cancels. */
  private var utteranceWaiter: Job? = null

  // Turns that wait while the user is mid-utterance.

  /**
   * Starts the turn deferred while the user was mid-utterance once [SPEECH_WAIT_TIMEOUT] passes
   * without speech, unless the utterance ends or another turn starts.
   */
  private var deferredTurn: Job? = null

  /** When the pending [deferredTurn] was deferred, or an answer joined it, by [now]. */
  private var deferredSince = Duration.ZERO

  /**
   * What the pending [deferredTurn] is for: [TurnKind.WAITABLE] if it holds an answer that can
   * wait, else [TurnKind.OTHER], such as a user turn cut by a barge-in, which has no
   * [MAX_SPEECH_DEFERRAL] cap and waits until the user stops speaking.
   */
  private var deferredKind = TurnKind.WAITABLE

  /**
   * What the turns queued since [runTurns] last took one are for, merged with
   * [TurnKind.mergedWith]; null if none is queued, which also voids a signal already handed to
   * [runTurns].
   */
  private var queuedTurn: TurnKind? = null

  /** What the running turn is for, or the last one, since answers to its calls resume it. */
  private var runningTurn = TurnKind.OTHER

  /** Queued once a handover's spoken reply has ended; matched by identity. */
  private val replyEndMarker = LlmResponse()

  init {
    start()
  }

  // The lint cannot see that every coroutine touching this state runs on `serial`.
  @Suppress("UnsafeCoroutineCrossing")
  private fun start() {
    scope.launch { runTurns() }
    scope.launch { pumpSpeechToText() }
  }

  override suspend fun sendHistory(history: List<Content>) =
    withContext(serial) {
      contents = history.withoutMedia().toMutableList()
      // A history ending with the user, past any silent answers to non-blocking calls, is answered.
      val last = contents.lastOrNull { it.scheduling() != FunctionResponseScheduling.SILENT }
      if (last?.role == Role.USER) {
        val unanswered = contents.takeLastWhile { it.role == Role.USER }
        startReasoning(turnKind(unanswered.flatMap { it.parts }))
      }
    }

  /**
   * Appends function responses or a user turn and, unless the connection has handed over, starts a
   * model turn as scheduled by responses to non-blocking calls, deferring a turn for responses that
   * wait until idle while the user is mid-utterance; partial content is dropped. While a response
   * the model is waiting for is due, other input is held until those responses arrive and is then
   * appended after them. For handover answers, use [recordHandoverAnswer], which starts no turn.
   */
  override suspend fun sendContent(content: Content, partial: Boolean) {
    val input = ContentInput(content, partial)
    // A partial is a prefix of a turn still being typed, which the session never records either.
    if (input.partial) return
    withContext(serial) {
      // Before the input, so a wait ended by this typed turn finishes before the turn's reply.
      speech.onSent(input.content)
      // A typed turn ends the user's speech too, so later answers do not wait for it.
      if (input.content.scheduling() == null) endUserSpeech()
      addInput(input.content.withUserRole())
    }
  }

  /** Whether the user is mid-utterance based on the speech the live flow has handled so far. */
  internal val speechPending: Boolean
    get() = speech.speechPending

  /**
   * Records a handover that closes this connection, so later input starts no turn, and completes
   * [speechEnd] when the live flow reads the end of the in-progress utterance, or at once if none
   * is in progress. With [replyEndQueued], the reply being spoken and any utterance begun by then
   * may finish first, and [replyEndQueued] completes once [endsSpokenReply]'s marker is queued.
   */
  // The linter cannot detect that `scope` runs the launched block on `serial`.
  @Suppress("UnsafeCoroutineCrossing")
  internal fun startHandover(
    speechEnd: CompletableDeferred<Unit>,
    replyEndQueued: CompletableDeferred<Unit>? = null,
  ) {
    val handingOver = scope.launch {
      // Read in the handover's serial step, so no turn can start speaking in between.
      val speaking = turn.takeIf { state == TurnState.AGENT_SPEAKING }
      markHandedOver()
      if (replyEndQueued != null) {
        finishSpokenReply(speaking)
        replyEndQueued.complete(Unit)
      }
    }
    // A closed connection queues nothing more.
    if (replyEndQueued != null) {
      handingOver.invokeOnCompletion { if (it != null) replyEndQueued.complete(Unit) }
    }
    speech.awaitSpeechEnd(speechEnd)
  }

  /**
   * Lets [speaking], the turn speaking at a handover if any, finish and then the user's utterance
   * in progress end, both within [SPOKEN_REPLY_WAIT_TIMEOUT]. At the bound, a reply still in
   * progress is cut off by [cutSpokenTurn]. Then queues [replyEndMarker] behind every earlier
   * response.
   */
  private suspend fun finishSpokenReply(speaking: Job?) {
    // Coroutine time bounds the whole wait; the inner noise bound reads [now] and [sleep].
    val finished =
      withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT) {
        speaking?.join()
        // Speech that cut off or followed the reply reaches the live flow before the marker.
        awaitUtteranceEnd()
        true
      } ?: false
    if (!finished && turn === speaking && state == TurnState.AGENT_SPEAKING) {
      val unused = cutSpokenTurn()
    }
    respond(replyEndMarker)
  }

  /**
   * Waits for the end of the utterance the user is in, if any. An onset with no speech since counts
   * only until [SPEECH_WAIT_TIMEOUT] after the last speech, while an open client activity lasts
   * until the client ends it.
   */
  // The linter cannot detect that the timer runs on `serial`, like its caller.
  @Suppress("UnsafeCoroutineCrossing")
  private suspend fun awaitUtteranceEnd() {
    while (true) {
      val quietFor = (lastSpeech() ?: return) + SPEECH_WAIT_TIMEOUT - now()
      if (!quietFor.isPositive()) return
      // Returns once the timer sleeps out or the utterance's end cancels it.
      coroutineScope { utteranceWaiter = launch { sleep(quietFor) } }
    }
  }

  /**
   * When the user last spoke, by [now], with an open client activity counting as speech now; null
   * unless the user is mid-utterance.
   */
  private fun lastSpeech(): Duration? = lastSpeechAt?.let { if (clientActivityOpen) now() else it }

  /** Whether [response] follows the last response of the reply a handover let finish. */
  internal fun endsSpokenReply(response: LlmResponse): Boolean = response === replyEndMarker

  /**
   * Whether [response] only signals the end of the user's speech, so the live flow stores nothing
   * for it.
   */
  internal fun isSpeechSignal(response: LlmResponse): Boolean = response.isWordlessFinishedInput()

  /**
   * Called when the live flow reads [response], before emitting it; records the start of the user's
   * speech.
   */
  internal fun onRead(response: LlmResponse) = speech.onRead(response)

  /**
   * Runs [handOver] to deliver an event to the caller from the response the live flow is reading.
   * Finished speech whose event the caller takes stays unscreened until [onHandled] or until the
   * caller takes its blocked reply. If the caller never takes either, meaning [claim] succeeds, the
   * speech drain keeps the speech.
   */
  internal suspend fun handOverRead(claim: () -> Boolean, handOver: suspend () -> Unit) {
    val read = inFlight.load()?.takeIf { it.inputTranscription?.finished == true }
    try {
      handOver()
    } catch (e: CancellationException) {
      // Claims only speech or its blocked reply, so any other event still reaches the caller.
      if ((read == null && unscreened.load() == null) || !claim()) takenFrom(read)
      throw e
    }
    takenFrom(read)
  }

  /**
   * Records that the caller has the event the live flow handed over: the speech in [read], which
   * stays unscreened, or another event, such as a blocked reply, that ends any pending screening.
   */
  private fun takenFrom(read: LlmResponse?) {
    inFlight.store(null)
    unscreened.store(read)
  }

  /**
   * Records the end of the speech in [response]; call after the live flow emits and screens it.
   * Returns true when [response] releases held speech whose end was read earlier.
   */
  internal fun onHandled(response: LlmResponse): Boolean {
    // A speech signal emits no event, so handling it is the only way to keep it from the drain.
    inFlight.compareAndSet(response, null)
    unscreened.compareAndSet(response, null)
    return speech.onHandled(response)
  }

  /** Whether the last handover's wait ended before the live flow could screen its speech. */
  internal val awaitsUnscreenedSpeech: Boolean
    get() = speech.awaitsUnscreened

  /**
   * Call after the live flow stops reading. Closes this connection with [close], then returns the
   * finished speech the flow did not handle, in order, including speech held for a reply.
   */
  internal suspend fun drainFinishedSpeech(close: suspend () -> Boolean): List<DrainedSpeech> {
    // closeSession runs shutdown first, so even a failed close has usually queued held speech.
    val unused = close()
    val emitted = unscreened.exchange(null)
    // Cancelled readers dropped these before shutdown queued the held speech, so they go first.
    val dropped =
      listOfNotNull(emitted) + unread.exchange(emptyList()) + listOfNotNull(inFlight.exchange(null))
    // Reading a closed queue never waits or throws; a failure that closed it is already logged.
    val unhandled = dropped.asSequence() + generateSequence { out.tryReceive().getOrNull() }
    return speech.drained(unhandled, emitted)
  }

  /**
   * Records [answer] (the function responses preceding a transfer or `task_completed` handover) in
   * the conversation without starting a model turn, because the handover closes this connection.
   * Input waiting for [answer] or arriving after it is also recorded without starting one; the
   * agent or step taking over reads typed input and tool answers from the session.
   */
  internal suspend fun recordHandoverAnswer(answer: Content) {
    withContext(serial) {
      markHandedOver()
      addInput(answer.withUserRole())
    }
  }

  /**
   * Records on [serial] that a handover is closing this connection. No further model turns start
   * afterward, and any turn still thinking is cancelled while a speaking turn continues.
   */
  private fun markHandedOver() {
    handedOver = true
    // Input received before the handover may have queued a turn; the next agent answers it.
    val unused = dropQueuedTurn()
    cancelDeferredTurn()
    // Cancel a turn that has not spoken yet: its output would be discarded,
    // and a speech onset would report it as interrupted.
    if (state == TurnState.THINKING) {
      turn?.cancel()
      state = TurnState.LISTENING
    }
  }

  /**
   * Appends [input] (a user turn or function responses) and starts a model turn once no function
   * responses are due, first cutting off the current turn for a response with
   * [FunctionResponseScheduling.INTERRUPT], and deferring one for other responses arriving when
   * none are due while the user is mid-utterance. No turn starts if the connection has handed over
   * or if [input] only answers non-blocking calls with [FunctionResponseScheduling.SILENT]. While
   * function responses are due, other input is held until they all arrive and then appended after
   * them, because the reasoner waits for those responses.
   */
  private fun addInput(input: Content) {
    if (awaitedCalls.isEmpty()) {
      contents += input
      when (input.scheduling()) {
        FunctionResponseScheduling.SILENT -> {}
        FunctionResponseScheduling.INTERRUPT -> {
          val unheard = interruptForAnswer()
          startReasoning(turnKind(input.parts, unheard))
        }
        null -> startReasoning(turnKind(input.parts))
        else -> startReasoningAfterUtterance()
      }
      return
    }
    // Each response in the input answers its own call; any other part waits like other input.
    val (due, other) =
      input.parts.partition { part ->
        val response = part.functionResponse ?: return@partition false
        takeAwaitedCall(response) || response.id?.let(unawaitedCallIds::remove) == true
      }
    if (other.isNotEmpty()) heldInput += input.copy(parts = other)
    if (due.isEmpty()) return
    dueAnswers += due
    if (awaitedCalls.isNotEmpty()) return
    // One turn: the API rejects a call turn whose responses are split across turns.
    contents += Content(role = Role.USER, parts = dueAnswers.toList())
    // The resumed turn also answers the earlier turn's input, so an answer there gets a new cap.
    val kind = turnKind(dueAnswers + heldInput.flatMap { it.parts }, runningTurn)
    dueAnswers.clear()
    unawaitedCallIds.clear()
    contents += heldInput
    heldInput.clear()
    releaseHeldSpeech()
    // The responses resume the turn that made the calls, so speech in progress does not defer it.
    startReasoning(kind)
  }

  /**
   * Starts a model turn for function responses, deferring it while the user is mid-utterance so a
   * spoken reply does not talk over the user. A listen-only agent answers at once, since speech
   * onset never cuts off its turns either.
   */
  private fun startReasoningAfterUtterance() {
    if (waitsForSpeech(TurnKind.WAITABLE)) deferTurn() else startReasoning(TurnKind.WAITABLE)
  }

  /** Whether a turn for [kind] of input waits because the user is mid-utterance. */
  private fun waitsForSpeech(kind: TurnKind): Boolean =
    kind == TurnKind.WAITABLE && lastSpeechAt != null && tts != null

  /**
   * Defers a turn for [kind] of input until the user's utterance ends, unless the connection has
   * handed over or a queued turn will answer the input anyway. A deferral holding an answer keeps
   * its [MAX_SPEECH_DEFERRAL] cap, and an answer joining one for other input adds the cap.
   */
  private fun deferTurn(kind: TurnKind = TurnKind.WAITABLE) {
    if (handedOver) return
    val queued = queuedTurn
    if (queued != null && queued != TurnKind.WAITABLE) {
      // The queued turn answers this input too, so it keeps the input's cap if deferred.
      queuedTurn = queued.mergedWith(kind)
      return
    }
    if (deferredTurn != null && (kind == TurnKind.OTHER || deferredKind != TurnKind.OTHER)) return
    deferredSince = now()
    deferredKind = if (kind == TurnKind.OTHER) TurnKind.OTHER else TurnKind.WAITABLE
    armDeferredTurn()
  }

  /** Records speech activity, which restarts the wait of any deferred turn. */
  private fun onUserSpeech() {
    lastSpeechAt = now()
    if (deferredTurn != null) armDeferredTurn()
  }

  /**
   * (Re)starts the deferred turn's timer. Once [SPEECH_WAIT_TIMEOUT] passes without speech, the
   * utterance counts as ended, since an onset that was only noise may never get a final; an open
   * client activity counts as speech throughout. Unless [deferredKind] is [TurnKind.OTHER], the
   * turn starts [MAX_SPEECH_DEFERRAL] after it was deferred even if the user is still speaking.
   */
  // The linter cannot detect that `scope` runs the launched block on `serial`.
  @Suppress("UnsafeCoroutineCrossing")
  private fun armDeferredTurn() {
    deferredTurn?.cancel()
    // With no speech recorded, as after a typed turn ends the utterance, wait from now.
    val spokeAt = lastSpeech() ?: now()
    val cap = deferredSince + MAX_SPEECH_DEFERRAL
    val capped = deferredKind != TurnKind.OTHER && cap <= spokeAt + SPEECH_WAIT_TIMEOUT
    val wait = (if (capped) cap else spokeAt + SPEECH_WAIT_TIMEOUT) - now()
    deferredTurn = scope.launch {
      sleep(wait)
      // Cleared first, so re-arming below does not cancel this coroutine.
      deferredTurn = null
      // An open client activity ends with its own signal, not with silence.
      if (clientActivityOpen && !capped) return@launch armDeferredTurn()
      endUserSpeech()
      // A handover issued by the deferred turn then does not wait for this utterance again.
      speech.expire()
      startReasoning(if (capped) TurnKind.CAPPED else deferredKind)
    }
  }

  private fun cancelDeferredTurn() {
    deferredTurn?.cancel()
    deferredTurn = null
  }

  /**
   * Records the end of the user's utterance and starts any turn deferred until then. An end read
   * from an earlier segment does not end a later client activity that [stt] has not finished.
   */
  private fun onUtteranceEnd() {
    if (clientActivities > 0) return
    endUserSpeech()
    if (deferredTurn != null) startReasoning(deferredKind)
  }

  /** Records that the user is no longer mid-utterance, waking a handover waiting for that. */
  private fun endUserSpeech() {
    lastSpeechAt = null
    utteranceWaiter?.cancel()
  }

  // The live flow sends tool answers without a role; the reasoner reads them as the user's.
  private fun Content.withUserRole(): Content = if (role == null) copy(role = Role.USER) else this

  /**
   * Returns when the model should react to this input, or null unless it holds only function
   * responses. Only responses to non-blocking calls have scheduling; the input resolves to
   * interrupt if any of them requests it, silent if all responses are silent, and when idle
   * otherwise.
   */
  private fun Content.scheduling(): FunctionResponseScheduling? {
    if (!holdsOnlyResponses()) return null
    val schedulings = parts.map { part ->
      part.functionResponse?.takeIf { it.name in nonBlockingTools }?.scheduling
    }
    return when {
      FunctionResponseScheduling.INTERRUPT in schedulings -> FunctionResponseScheduling.INTERRUPT
      schedulings.all { it == FunctionResponseScheduling.SILENT } ->
        FunctionResponseScheduling.SILENT
      else -> FunctionResponseScheduling.WHEN_IDLE
    }
  }

  /**
   * The kind of a turn that starts without waiting to answer [parts] and what an earlier turn for
   * [unanswered] left. If either holds an answer that waits until idle, a deferral is capped.
   */
  private fun turnKind(parts: List<Part>, unanswered: TurnKind = TurnKind.OTHER): TurnKind {
    val capped = unanswered != TurnKind.OTHER || parts.any { it.answersWhenIdle() }
    return if (capped) TurnKind.MIXED else TurnKind.OTHER
  }

  /** Whether this part answers a call the model does not wait for, and waits until idle. */
  private fun Part.answersWhenIdle(): Boolean {
    val response = functionResponse ?: return false
    return !answersSoon(response.name) &&
      Content(parts = listOf(this)).scheduling() == FunctionResponseScheduling.WHEN_IDLE
  }

  /**
   * Interrupts the current turn when a response requests it: a spoken reply keeps only what the
   * user heard, as when the user starts speaking, and a turn still thinking ends unheard.
   * Listen-only turns are never interrupted, nor are turns during a handover, which no turn would
   * follow. Returns what a turn cut unheard was for, else [TurnKind.OTHER].
   */
  private fun interruptForAnswer(): TurnKind {
    if (tts == null || handedOver || state == TurnState.LISTENING) return TurnKind.OTHER
    if (state == TurnState.AGENT_SPEAKING) {
      if (cutSpokenTurn()) return TurnKind.OTHER
    } else {
      turn?.cancel()
      state = TurnState.LISTENING
    }
    return runningTurn
  }

  /**
   * Cuts off the speaking turn, keeping only what the user heard, or all its text so far without a
   * TTS, then emits any speech held during it and reports `interrupted`. Returns whether it kept
   * any text.
   */
  private fun cutSpokenTurn(): Boolean {
    turn?.cancel()
    state = TurnState.LISTENING
    val heard = recordSpoken(heardOnly = tts != null)
    releaseHeldSpeech()
    respond(LlmResponse(interrupted = true))
    return heard
  }

  /**
   * Removes the first call in [awaitedCalls] answered by [response] and returns whether a call
   * matched. IDs are compared when [response] has a non-empty ID, so a late response to an earlier
   * call does not answer a newer one.
   */
  private fun takeAwaitedCall(response: FunctionResponse): Boolean {
    val index = awaitedCalls.indexOfFirst { response.answers(it.name, it.id) }
    if (index < 0) return false
    awaitedCalls.removeAt(index)
    return true
  }

  /**
   * This part if it is a function call, or null otherwise. If the call has no id, it gets an id
   * like the one the live flow would assign so its responses can be told apart.
   */
  private fun Part.withCallId(): Part? {
    val call = functionCall ?: return null
    if (!call.id.isNullOrEmpty()) return this
    return copy(functionCall = call.copy(id = FunctionCall.generateId()))
  }

  override suspend fun sendRealtime(input: RealtimeInput) =
    withContext(serial) {
      if (closed) return@withContext
      when (input) {
        RealtimeInput.ActivityStart -> {
          if (!clientActivityOpen) clientActivities++
          clientActivityOpen = true
          onUserSpeech()
          onSpeechStarted()
        }
        // Either ends the segment, so the STT finalizes it; the next audio opens a new session.
        RealtimeInput.ActivityEnd,
        RealtimeInput.AudioStreamEnd -> {
          val closesActivity = clientActivityOpen
          val unused = audioIn.trySend(AudioItem.SegmentEnd(closesActivity))
          clientActivityOpen = false
          // The activity's speech lasted until now, though its transcript may come later.
          if (closesActivity) onUserSpeech()
        }
        is RealtimeInput.Audio ->
          if (input.blob.mimeType.isNullOrBlank()) {
            // The STT needs the sample rate, so assume the format the Audio arm documents.
            val blob = input.blob.copy(mimeType = DEFAULT_AUDIO_INPUT_MIME_TYPE)
            val unused = audioIn.trySend(AudioItem.Frame(blob))
          } else if (input.blob.mimeType.startsWith("audio/")) {
            val unused = audioIn.trySend(AudioItem.Frame(input.blob))
          } else {
            dropNonAudio(input.blob.mimeType)
          }
        is RealtimeInput.Video -> dropNonAudio(input.blob.mimeType)
      }
      Unit
    }

  private fun dropNonAudio(mimeType: String?) {
    if (droppedMimeTypes.add(mimeType)) {
      logger.warn { "CascadeLive accepts only audio input; dropping $mimeType blobs." }
    }
  }

  override fun responses(): Flow<LlmResponse> =
    out.receiveAsFlow().transformWhile { response ->
      // A cancellation after receipt but before the reader runs skips onUndeliveredElement.
      inFlight.store(response)
      emit(response)
      inFlight.compareAndSet(response, null)
      response.turnComplete != true
    }

  // Suspends in NonCancellable, with the wait bounded, so a cancelled caller still tears down.
  @Suppress("SuspendInFinally")
  override suspend fun closeSession() {
    withContext(serial + NonCancellable) { shutdown(error = null) }
    // Joined outside `serial`, which the cancelled coroutines need in order to finish.
    withContext(NonCancellable) {
      withTimeoutOrNull(TEARDOWN_TIMEOUT) { scope.coroutineContext.job.join() }
    }
  }

  /** Stops every coroutine and ends [receive], with [error] if the connection failed. */
  private fun shutdown(error: Throwable?) {
    if (closed) return
    // Held speech still reaches the caller, which reads until the end.
    releaseHeldSpeech()
    closed = true
    scope.cancel()
    audioIn.close()
    out.close(error)
  }

  /** The conversation the next turn sends to [model], for tests. */
  internal suspend fun conversation(): List<Content> = withContext(serial) { contents.toList() }

  /** The coroutine running the current turn, for tests. */
  @Suppress("UnsafeCoroutineCrossing") // Read on `serial`, like every other access.
  internal suspend fun currentTurn(): Job? = withContext(serial) { turn }

  // ---------------------------------------------------------------------------------------------
  // Speech to text.
  // ---------------------------------------------------------------------------------------------

  /** Runs one [stt] session per audio segment until the connection closes or [stt] fails. */
  private suspend fun pumpSpeechToText() {
    try {
      while (true) {
        val first =
          when (val item = audioIn.receive()) {
            is AudioItem.Frame -> item
            // A segment end with no audio before it opens no session.
            is AudioItem.SegmentEnd -> {
              onSegmentEnd(item)
              continue
            }
          }
        // Set by the audio flow, which a custom STT may collect on another thread.
        val end = AtomicReference<AudioItem.SegmentEnd?>(null)
        var unfinished = false
        stt.transcribe(audioSegment(first.blob, end)).collect { event ->
          if (event is SttEvent.Transcript) unfinished = event.partial
          onSttEvent(event)
        }
        // Partials with no final still end with the segment, so the live flow stops waiting.
        if (unfinished)
          respond(LlmResponse(inputTranscription = Transcription("", finished = true)))
        // An STT that stopped reading early leaves the end queued, to be read as the next item.
        onSegmentEnd(end.load())
      }
    } catch (e: Throwable) {
      // The connection's own cancellation propagates even if the STT wrapped it; the rest fail it.
      currentCoroutineContext().ensureActive()
      logger.warn {
        "Cascade speech-to-text failed with ${e::class.simpleName}; closing the connection."
      }
      // receive() rethrows it; a bare cancellation would end the run like a normal close.
      shutdown(
        if (e is CancellationException) {
          IllegalStateException("The speech-to-text stage was cancelled.", e)
        } else {
          e
        }
      )
    }
  }

  /** Ends any utterance in the segment that [end] ended, with or without a final transcript. */
  private fun onSegmentEnd(end: AudioItem.SegmentEnd?) {
    if (end?.closesActivity == true) clientActivities--
    onUtteranceEnd()
  }

  /** One audio segment: [first], then every frame until the next segment end, stored in [end]. */
  private fun audioSegment(
    first: Blob,
    end: AtomicReference<AudioItem.SegmentEnd?>,
  ): Flow<AudioChunk> = flow {
    emit(AudioChunk(first))
    while (true) {
      when (val item = audioIn.receive()) {
        is AudioItem.Frame -> emit(AudioChunk(item.blob))
        is AudioItem.SegmentEnd -> {
          end.store(item)
          return@flow
        }
      }
    }
  }

  private fun onSttEvent(event: SttEvent) {
    when (event) {
      is SttEvent.Transcript -> {
        if (holdsSpeech && !event.partial && event.text.isNotEmpty()) {
          // Only the end marker is queued here; the speech follows the reply, as in `contents`.
          heldSpeech += event.text
          speech.endHeld()
        } else {
          // A partial one is the whole hypothesis so far, unlike GeminiLiveConnection's deltas.
          respond(
            LlmResponse(
              inputTranscription = Transcription(text = event.text, finished = !event.partial),
              partial = event.partial,
            )
          )
        }
        if (!event.partial) onUtteranceEnd() else if (event.text.isNotEmpty()) onUserSpeech()
        // An empty final only ends the utterance, so it does not start a turn.
        if (!event.partial && event.text.isNotEmpty()) {
          addInput(Content(role = Role.USER, parts = listOf(Part(text = event.text))))
        }
      }
      SttEvent.SpeechStarted -> {
        onUserSpeech()
        onSpeechStarted()
      }
    }
  }

  /**
   * Interrupts a turn in progress unless the agent is listen-only; a listen-only agent instead
   * answers speech arriving during a turn afterward. While listening, speech onset defers a queued
   * turn that has not started, unless it holds an answer whose deferral already reached its cap.
   */
  private fun onSpeechStarted() {
    if (tts == null) return
    if (state == TurnState.LISTENING) {
      if (queuedTurn != TurnKind.CAPPED) dropQueuedTurn()?.let { deferTurn(it) }
      return
    }
    turn?.cancel()
    // Record what the user heard before reporting the interrupt, which flushes the client's audio.
    val heard = recordSpoken(heardOnly = true)
    // Queued or unheard-cut input waits out this utterance; drop first, as deferTurn skips a queue.
    val dropped = dropQueuedTurn()
    val cut = if (heard) null else runningTurn
    // The least kind wins, so an answer among them keeps its cap.
    listOfNotNull(dropped, cut).minOrNull()?.let { deferTurn(it) }
    state = TurnState.LISTENING
    respond(LlmResponse(interrupted = true))
  }

  // ---------------------------------------------------------------------------------------------
  // Reasoning and text to speech.
  // ---------------------------------------------------------------------------------------------

  /**
   * Queues a model turn for [kind] of input, which replaces any deferred turn. If that turn held an
   * answer, the queued one is capped too, but deferring it starts a new [MAX_SPEECH_DEFERRAL] wait.
   * A [TurnKind.WAITABLE] turn is deferred instead if the user is speaking when it would start.
   */
  private fun startReasoning(kind: TurnKind) {
    val merged = if (deferredTurn != null) kind.mergedWith(deferredKind) else kind
    cancelDeferredTurn()
    // After a handover, the next agent reads typed input and tool answers from the session.
    if (closed || handedOver) return
    queuedTurn = queuedTurn?.mergedWith(merged) ?: merged
    val unused = inputReady.trySend(Unit)
  }

  /** Drops a queued turn; returns what it was for, or null if none was queued. */
  private fun dropQueuedTurn(): TurnKind? {
    val unused = inputReady.tryReceive()
    val dropped = queuedTurn
    queuedTurn = null
    return dropped
  }

  /**
   * Returns whether a call to [name] receives its response soon. This is true for a known tool
   * unless it is long-running, non-blocking, or a task delegation, because the model does not wait
   * for those.
   */
  private fun answersSoon(name: String): Boolean =
    name !in nonBlockingTools &&
      request.toolsDict.any { it.name == name && !it.isLongRunning && it !is TaskAgentTool }

  /**
   * Moves input that came during the turn behind the due function responses, as if it had arrived
   * after the call, and drops the turn it queued: the responses start the next one.
   */
  private fun holdInputFromTurn() {
    val unused = dropQueuedTurn()
    // The held input now waits for the due responses too.
    cancelDeferredTurn()
    val arrived = contents.subList(turnOutputAt, contents.size)
    heldInput += arrived
    arrived.clear()
  }

  /** Runs one turn at a time, each once the previous one has ended or been interrupted. */
  @Suppress("UnsafeCoroutineCrossing") // The turn runs on `serial`, like this loop.
  private suspend fun runTurns() {
    for (unused in inputReady) {
      // Do not leave the listening state for a turn signaled just before the handover answer.
      if (handedOver) break
      // Null if the turn was dropped after its signal reached this loop.
      val kind = queuedTurn ?: continue
      queuedTurn = null
      // The user may have started speaking after the answers queued this turn.
      if (waitsForSpeech(kind)) {
        deferTurn()
        continue
      }
      runningTurn = kind
      state = TurnState.THINKING
      val job = scope.launch { runTurn() }
      turn = job
      job.join()
    }
  }

  /**
   * Runs one turn: streams [model]'s text into [tts], if set, and emits the transcriptions and
   * audio.
   */
  private suspend fun runTurn() {
    // Speech since runTurns checked defers the turn too, unless queued input would start one.
    if (waitsForSpeech(runningTurn) && (queuedTurn == null || queuedTurn == TurnKind.WAITABLE)) {
      state = TurnState.LISTENING
      deferTurn()
      return
    }
    // Per turn, so a call from a failed or interrupted turn can never run in a later one.
    val pendingCall = PendingCall()
    spokenMarks.clear()
    turnAudioMs = 0.0
    sentenceStartMs = 0.0
    playbackStart = null
    // Input appended from here on came during the turn, which did not answer it.
    turnOutputAt = contents.size
    holdsSpeech = tts == null
    // Input already in this request starts no other turn; if cut, an answer in it keeps its cap.
    dropQueuedTurn()?.let { runningTurn = minOf(runningTurn, it) }
    if (deferredTurn != null) runningTurn = minOf(runningTurn, deferredKind)
    cancelDeferredTurn()
    try {
      val text =
        streamText(
          request.copy(
            model = model,
            config = reasoningConfig,
            contents =
              if (takesDeferredResponses) {
                contents.withCallTurnsSplit()
              } else {
                contents.withDeferredResponsesPaired()
              },
          ),
          pendingCall,
        )
      // Cold flows: a TTS that stops reading early also cancels the model's stream.
      (tts?.synthesize(text) ?: text.map { TtsEvent.SpokenOutput(it) }).collect { event ->
        // An interrupted turn records nothing more, even from a TTS that never suspends.
        currentCoroutineContext().ensureActive()
        onTtsEvent(event)
      }
      currentCoroutineContext().ensureActive()
      // Synthesis runs ahead of playback, so the turn stays interruptible until the audio ends.
      awaitPlayback()
      val unused = recordSpoken(heardOnly = false)
      val call = pendingCall.response
      state = TurnState.LISTENING
      // After a handover the next agent answers, so the turn's calls are dropped and it completes.
      if (call != null && !handedOver) {
        // Text reaches history and the client only as spoken output, and thoughts never do.
        val functionCalls =
          Content(
            role = Role.MODEL,
            parts = call.content?.parts.orEmpty().mapNotNull { it.withCallId() },
          )
        contents.add(turnOutputAt++, functionCalls)
        awaitedCalls +=
          functionCalls.parts
            .mapNotNull { it.functionCall?.takeIf { call -> answersSoon(call.name) } }
            // withCallId gave every call a non-empty id.
            .map { AwaitedCall(checkNotNull(it.id), it.name) }
        if (awaitedCalls.isNotEmpty()) {
          unawaitedCallIds +=
            functionCalls.parts.mapNotNull { part ->
              part.functionCall?.takeUnless { answersSoon(it.name) }?.id
            }
          holdInputFromTurn()
        }
        respond(call.copy(content = functionCalls))
        // While responses are due, held speech follows them and the turn resumes once they arrive.
        if (awaitedCalls.isNotEmpty()) return
        releaseHeldSpeech()
        // As in Gemini Live, a turn ending only in non-blocking calls is complete.
        if (functionCalls.parts.all { it.functionCall?.name in nonBlockingTools }) {
          respond(LlmResponse(turnComplete = true))
        }
        return
      }
      releaseHeldSpeech()
      respond(LlmResponse(turnComplete = true))
    } catch (e: Throwable) {
      // This turn's own cancellation propagates; a timeout inside the TTS or model fails the turn.
      currentCoroutineContext().ensureActive()
      if (e !is Exception) {
        logger.warn {
          "Cascade reasoning turn failed with ${e::class.simpleName}; closing the connection."
        }
        shutdown(e)
        return
      }
      // The API status names the cause; the message may quote the conversation, so it stays out.
      val api = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<GenAiApiException>()
      val status = api.firstOrNull()?.let { " (${it.code} ${it.status})" }.orEmpty()
      logger.warn { "Cascade reasoning turn failed with ${e::class.simpleName}$status." }
      // Audio sent before the failure is still playing, so an interruption must still land.
      awaitPlayback()
      // Keep the sentences the user already heard.
      val unused = recordSpoken(heardOnly = false)
      state = TurnState.LISTENING
      releaseHeldSpeech()
      respond(
        LlmResponse(
          errorCode = TURN_FAILED_ERROR_CODE,
          errorMessage = "Cascaded reasoning turn encountered an error.",
          turnComplete = true,
        )
      )
    }
  }

  /**
   * Emits each utterance held during the turn as its own finished transcription so the session
   * stores it as a separate user turn, as in [contents].
   */
  private fun releaseHeldSpeech() {
    holdsSpeech = false
    heldSpeech.forEach(speech::release)
    heldSpeech.clear()
  }

  private fun onTtsEvent(event: TtsEvent) {
    when (event) {
      is TtsEvent.Audio -> {
        state = TurnState.AGENT_SPEAKING
        if (playbackStart == null) playbackStart = now()
        turnAudioMs += pcmDurationMs(event.chunk.blob)
        respond(
          LlmResponse(
            content =
              Content(role = Role.MODEL, parts = listOf(Part(inlineData = event.chunk.blob)))
          )
        )
      }
      is TtsEvent.SpokenOutput -> {
        // Without a TTS the streamed text is the reply, so a background handover lets it finish.
        if (tts == null) state = TurnState.AGENT_SPEAKING
        // A sentence's audio precedes its text, so it spans [sentenceStartMs, turnAudioMs).
        spokenMarks += SpokenMark(sentenceStartMs, event.text)
        sentenceStartMs = turnAudioMs
        respond(
          LlmResponse(
            outputTranscription = Transcription(text = event.text, finished = false),
            partial = true,
          )
        )
      }
    }
  }

  /**
   * Suspends until the turn's audio would have finished playing, estimated from the time since its
   * first chunk; an interruption or close cancels the wait.
   */
  private suspend fun awaitPlayback() {
    currentCoroutineContext().ensureActive()
    val start = playbackStart ?: return
    val remaining = start + turnAudioMs.milliseconds - now()
    if (remaining.isPositive()) delay(remaining)
    currentCoroutineContext().ensureActive()
  }

  /**
   * Records the turn's spoken text in the conversation, at most once per turn and before input that
   * came during the turn, and emits it as the turn's final output transcription. With [heardOnly],
   * as on an interruption with a TTS, it keeps only the sentences and whole words whose audio had
   * played by now. Returns whether it recorded any text.
   */
  private fun recordSpoken(heardOnly: Boolean): Boolean {
    val start = playbackStart
    val texts =
      when {
        !heardOnly -> spokenMarks.map { it.text }
        // Interrupted before any audio played: nothing was heard.
        start == null -> emptyList()
        else -> heardSentences((now() - start).toDouble(DurationUnit.MILLISECONDS))
      }
    spokenMarks.clear()
    if (texts.isEmpty()) return false
    val spokenText = texts.joinToString("")
    contents.add(
      turnOutputAt++,
      Content(role = Role.MODEL, parts = listOf(Part(text = spokenText))),
    )
    respond(
      LlmResponse(
        outputTranscription = Transcription(text = spokenText, finished = true),
        partial = false,
      )
    )
    return true
  }

  /**
   * The text heard in the first [elapsedMs] of playback: each sentence ends where the next starts,
   * the last at [sentenceStartMs], and the one the interruption lands in keeps its played words.
   */
  private fun heardSentences(elapsedMs: Double): List<String> = buildList {
    for ((i, mark) in spokenMarks.withIndex()) {
      // This sentence had not started, nor has any later one.
      if (mark.startMs >= elapsedMs) break
      val endMs = spokenMarks.getOrNull(i + 1)?.startMs ?: sentenceStartMs
      if (endMs <= elapsedMs) {
        add(mark.text)
      } else {
        val prefix = playedPrefix(mark.text, (elapsedMs - mark.startMs) / (endMs - mark.startMs))
        if (prefix.isNotEmpty()) add(prefix)
        break
      }
    }
  }

  /** [model]'s non-thought text for one turn, diverting its function call to [runTurn]. */
  private fun streamText(turnRequest: LlmRequest, pendingCall: PendingCall): Flow<String> = flow {
    var streamed = false
    val texts =
      generateReply(turnRequest).transformWhile { response ->
        if (!response.errorCode.isNullOrEmpty()) {
          // On `serial`, since the TTS may read the text on a dispatcher of its own.
          withContext(serial) { respond(response) }
          return@transformWhile false
        }
        val parts = response.content?.parts.orEmpty()
        when {
          parts.isEmpty() -> true
          parts.any { it.functionCall != null } -> {
            // A fragment's call may have incomplete arguments; act on the final aggregate only.
            if (response.partial) return@transformWhile true
            // Stashed before the text is handed on, so it survives a TTS that stops reading.
            withContext(serial) { pendingCall.response = response }
            // The aggregate's text was not streamed before, so speak it now.
            if (!streamed) {
              for (part in parts) part.spokenText()?.let { emit(it) }
            }
            false
          }
          // The final aggregate repeats every fragment already spoken.
          streamed && !response.partial -> true
          else -> {
            for (part in parts) {
              val text = part.spokenText() ?: continue
              streamed = true
              emit(text)
            }
            true
          }
        }
      }
    emitAll(texts)
  }

  /**
   * [model]'s streamed reply to [turnRequest]. A [Gemini] gets [TrackingHeaders.CASCADE_LIVE_TAG]
   * on this call only, so the calls [stt] and [tts] make through it stay untagged.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun generateReply(turnRequest: LlmRequest): Flow<LlmResponse> =
    if (model is Gemini) {
      model.generateContent(turnRequest, stream = true, TrackingHeaders.CASCADE_LIVE_TAG)
    } else {
      model.generateContent(turnRequest, stream = true)
    }

  /** Keeps [response] for [drainFinishedSpeech] when a cancelled reader dropped it. */
  private fun keepUnread(response: LlmResponse) {
    if (response.inputTranscription?.finished != true) return
    while (true) {
      val current = unread.load()
      if (unread.compareAndSet(current, current + response)) return
    }
  }

  /** Queues [response] for [receive], unless the connection has closed. */
  private fun respond(response: LlmResponse) {
    if (closed) return
    speech.onQueued(response)
    val unused = out.trySend(response)
  }

  private enum class TurnState {
    LISTENING,
    THINKING,
    AGENT_SPEAKING,
  }

  private data class SpokenMark(val startMs: Double, val text: String)

  /** A call awaiting a response, matched by [id] when the response has a non-empty ID. */
  private class AwaitedCall(val id: String, val name: String)

  /** The function call that ends a turn, emitted once the turn's speech has played. */
  private class PendingCall {
    var response: LlmResponse? = null
  }

  /**
   * What a turn is for. Queued input merges with [mergedWith], so its turn starts unless all of it
   * can wait; cut or absorbed input merges with `minOf`, so an answer among it keeps its cap.
   */
  private enum class TurnKind {
    /** Only answers that wait while the user is mid-utterance. */
    WAITABLE,
    /** Such answers with other input, which start without waiting but keep the cap if deferred. */
    MIXED,
    /** Answers past the deferral cap, with any other input, which start without waiting again. */
    CAPPED,
    /** Other input, such as a user turn or an answer that interrupts. */
    OTHER;

    /** This kind and [other] queued for one turn, which keeps the cap of any answer among them. */
    fun mergedWith(other: TurnKind): TurnKind =
      when {
        this == other -> this
        this == CAPPED || other == CAPPED -> CAPPED
        else -> MIXED
      }
  }

  private sealed interface AudioItem {
    data class Frame(val blob: Blob) : AudioItem

    /**
     * Ends a segment, at the client's activity end or audio stream end; [closesActivity] when it
     * ended an open client activity.
     */
    data class SegmentEnd(val closesActivity: Boolean) : AudioItem
  }

  companion object {
    /** The error code of the turn-complete response that ends a failed turn. */
    private const val TURN_FAILED_ERROR_CODE = "CASCADE_TURN_FAILED"

    /** How long [closeSession] waits for the cancelled coroutines to finish. */
    private val TEARDOWN_TIMEOUT = 5.seconds

    /** How long a deferred turn for answers waits for the user's utterance to end at most. */
    private val MAX_SPEECH_DEFERRAL = 15.seconds

    private val logger = LoggerFactory.getLogger(CascadeLiveConnection::class)
  }
}

/**
 * Tracks user speech read by the live flow from a [CascadeLiveConnection] so a handover can wait
 * for the speech to end. Either a typed turn after an open partial transcript or
 * [SPEECH_WAIT_TIMEOUT] ends the wait by queuing a marker through [inject], ensuring the live flow
 * reads all earlier responses first.
 */
@OptIn(ExperimentalAtomicApi::class)
private class FinishedInputSpeech(
  private val scope: CoroutineScope,
  private val inject: (LlmResponse) -> Unit,
) {
  private val state = AtomicReference(State())

  /** Marker queued by [expire], matched by identity. */
  private val typedTurnEnd = LlmResponse()

  /** Marker queued by [endHeld] for an utterance whose text [release] queues later. */
  private val heldEnd = LlmResponse(inputTranscription = Transcription("", finished = true))

  /** Responses queued by [release] that the live flow has not handled, matched by identity. */
  private val releases = AtomicReference(emptyList<LlmResponse>())

  /**
   * Whether a partial transcript is open, meaning the most recent speech queued for the live flow
   * (excluding releases) is unfinished. Accessed only on `serial`.
   */
  private var openSpeechQueued = false

  val speechPending: Boolean
    get() = state.load().pending

  val awaitsUnscreened: Boolean
    get() = state.load().awaited != null

  // Both the marker and deferred are only read or completed, which is thread-safe.
  @Suppress("UnsafeCoroutineCrossing")
  fun awaitSpeechEnd(end: CompletableDeferred<Unit>) {
    if (end.isCompleted) return
    val wait = Wait(end)
    while (true) {
      val current = state.load()
      if (!current.pending) {
        end.complete(Unit)
        return
      }
      // The utterance in progress is the next one to end.
      if (state.compareAndSet(current, current.copy(wait = wait, awaited = current.ends))) break
    }
    val timer = scope.launch {
      delay(SPEECH_WAIT_TIMEOUT)
      if (!end.isCompleted) inject(wait.cut)
    }
    // Stop the timer however the wait ends, even if it ended before the timer started.
    end.invokeOnCompletion { timer.cancel() }
  }

  fun onRead(response: LlmResponse) {
    val transcription = response.inputTranscription ?: return
    if (transcription.finished == true || transcription.text.isNullOrEmpty()) return
    while (true) {
      val current = state.load()
      if (current.pending || state.compareAndSet(current, current.copy(pending = true))) return
    }
  }

  fun onHandled(response: LlmResponse): Boolean {
    val released = takeRelease(response)
    while (true) {
      val current = state.load()
      val wait = current.wait
      val next =
        when {
          // Speech whose end was read earlier is screened here; it does not end any speech.
          released -> current.copy(held = current.held.drop(1)).screened(current.held.firstOrNull())
          // The wait ended unread; the speech itself may still be in progress.
          response === wait?.cut -> current.copy(wait = null)
          // A typed turn ends the user's speech after any earlier queued speech.
          response === typedTurnEnd -> current.copy(pending = false, wait = null)
          // A bare interruption only means the user resumed speaking; it does not end the speech.
          response.inputTranscription?.finished == true -> {
            val ended = current.copy(pending = false, wait = null, ends = current.ends + 1)
            // Held speech is screened when released; any other speech was just screened.
            if (response === heldEnd) ended.copy(held = current.held + current.ends)
            else ended.screened(current.ends)
          }
          else -> return false
        }
      if (!state.compareAndSet(current, next)) continue
      if (wait != null && next.wait == null) wait.end.complete(Unit)
      return released
    }
  }

  /** Queues the end of an utterance whose text [release] queues later. */
  fun endHeld() = inject(heldEnd)

  /** Queues [text] as a finished transcription for an utterance whose end [endHeld] queued. */
  fun release(text: String) {
    val response =
      LlmResponse(inputTranscription = Transcription(text = text, finished = true), partial = false)
    // Recorded before queuing so the live flow recognizes the response when it reads it.
    while (true) {
      val current = releases.load()
      if (releases.compareAndSet(current, current + response)) break
    }
    inject(response)
  }

  /** Whether [response] came from [release]; a match is consumed, so it is checked only once. */
  private fun takeRelease(response: LlmResponse): Boolean {
    while (true) {
      val current = releases.load()
      if (current.none { it === response }) return false
      if (releases.compareAndSet(current, current.filterNot { it === response })) return true
    }
  }

  /**
   * Returns the speech in [unhandled] (the responses the live flow did not handle) in order. Marks
   * the speech of the utterance the last wait awaited, unless the live flow already screened it,
   * and marks [emitted], whose event the caller already has, to be screened only.
   */
  fun drained(unhandled: Sequence<LlmResponse>, emitted: LlmResponse?): List<DrainedSpeech> {
    val current = state.load()
    var ends = current.ends
    val held = current.held.toMutableList()
    // Reading has ended, so no release will be matched again.
    val releases = releases.exchange(emptyList())
    return unhandled
      .mapNotNull { response ->
        val transcription = response.inputTranscription?.takeIf { it.finished == true }
        val utterance =
          when {
            transcription == null -> return@mapNotNull null
            releases.any { it === response } -> held.removeFirstOrNull()
            response === heldEnd -> {
              held += ends++
              return@mapNotNull null
            }
            else -> ends++
          }
        // A wordless end still counts as an utterance, so a later one cannot take its place.
        val text = transcription.text?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val awaited = utterance != null && utterance == current.awaited
        DrainedSpeech(text, awaited, screenOnly = response === emitted)
      }
      .toList()
  }

  /**
   * Ends the user's speech for a typed turn [content] by queuing a marker behind an open partial
   * transcript so that speech is read first. Does nothing when no partial transcript is open, and
   * ignores content made only of tool responses.
   */
  fun onSent(content: Content) {
    if (content.holdsOnlyResponses()) return
    expire()
  }

  /**
   * Ends the user's speech for a typed turn, or for an utterance a deferred turn stopped waiting
   * for, so a handover does not wait for it again. Does nothing when no partial transcript is open.
   */
  fun expire() {
    if (openSpeechQueued) inject(typedTurnEnd)
  }

  /**
   * Called on `serial` for each response queued for the live flow to track whether an unfinished
   * partial transcript is open.
   */
  fun onQueued(response: LlmResponse) {
    // A release follows its own utterance's end, so it does not end a newer open partial.
    if (releases.load().any { it === response }) return
    val transcription = response.inputTranscription
    when {
      response === typedTurnEnd || transcription?.finished == true -> openSpeechQueued = false
      !transcription?.text.isNullOrEmpty() -> openSpeechQueued = true
    }
  }

  /**
   * Represents a handover waiting for the user's speech to end; [cut] is the identity-matched
   * marker that ends the wait unread.
   */
  private class Wait(val end: CompletableDeferred<Unit>) {
    val cut = LlmResponse()
  }

  /**
   * The user's speech as the live flow has handled it.
   *
   * @property ends the count of utterance ends the live flow has handled, which numbers the next
   *   utterance.
   * @property held the numbers of utterances whose held end the live flow has handled, but not
   *   their release.
   * @property awaited the utterance the last wait awaited, until the live flow screens its speech.
   */
  private data class State(
    val pending: Boolean = false,
    val wait: Wait? = null,
    val ends: Int = 0,
    val held: List<Int> = emptyList(),
    val awaited: Int? = null,
  ) {
    /** Returns this state after the live flow has screened [utterance]'s speech. */
    fun screened(utterance: Int?): State = if (utterance == awaited) copy(awaited = null) else this
  }
}

/**
 * Finished speech that the live flow did not handle before a [CascadeLiveConnection] closed.
 *
 * @property text the speech's text.
 * @property awaited whether this is the speech the last handover's wait awaited.
 * @property screenOnly whether the caller already has the speech's event, so it is only screened.
 */
internal class DrainedSpeech(val text: String, val awaited: Boolean, val screenOnly: Boolean)

/**
 * Maximum duration a handover waits for unfinished user speech to end on a [CascadeLiveConnection],
 * and a deferred turn waits for more speech. Speech-to-text ends an utterance within a second or
 * two of silence, so this bound only covers cases where no end arrives; on a handover, speech after
 * the timeout reaches the next agent.
 */
internal val SPEECH_WAIT_TIMEOUT = 5.seconds

/**
 * Maximum duration a background handover waits for the reply being spoken, and on a
 * [CascadeLiveConnection] for the user's utterance in progress; a reply still being spoken is then
 * cut off, keeping what the user heard, or on a [CascadeLiveConnection] without a TTS the text
 * streamed so far.
 */
internal val SPOKEN_REPLY_WAIT_TIMEOUT = 5.seconds

/** Whether this response is only a finished input transcription without words. */
private fun LlmResponse.isWordlessFinishedInput(): Boolean =
  inputTranscription?.finished == true &&
    inputTranscription.text.isNullOrEmpty() &&
    copy(inputTranscription = null) == LlmResponse()

/** The sample rate assumed for PCM audio whose MIME type has no `rate=`. */
private const val DEFAULT_PCM_RATE = 24000

private val WORD = Regex("[^$UNICODE_SPACES]+")

/** Playback duration in milliseconds of a 16-bit mono PCM [blob]. */
private fun pcmDurationMs(blob: Blob): Double {
  val rate = blob.pcmSampleRate() ?: DEFAULT_PCM_RATE
  return (blob.data?.size ?: 0) / 2.0 / rate * 1000.0
}

/**
 * The prefix of [text] made of whole words whose audio had played by fraction [frac], estimated by
 * character count; the word in progress is dropped, and punctuation and spacing are kept.
 */
private fun playedPrefix(text: String, frac: Double): String {
  // Counted in code points, as Python counts characters.
  val budget = frac.coerceIn(0.0, 1.0) * text.codePointLength()
  var cut = 0
  for (match in WORD.findAll(text)) {
    val end = match.range.last + 1
    if (text.codePointLength(end) > budget) break
    cut = end
  }
  return text.substring(0, cut)
}

/** The part's text if it is to be spoken: non-empty and not a thought. */
private fun Part.spokenText(): String? = text?.takeIf { it.isNotEmpty() && thought != true }

/**
 * Returns [this] with each call turn split into one turn per call, in order, when the following
 * turn has fewer function responses than calls, because the API rejects a response turn with fewer
 * parts than the preceding call turn. Any other parts from that turn, such as thoughts, are placed
 * together in a separate turn before the calls. Vertex AI skips the signature check on any turn
 * containing a thought part, so a thought left in the first call's turn would hide that call's
 * signature and Vertex AI would reject the next call as missing one.
 */
private fun List<Content>.withCallTurnsSplit(): List<Content> =
  withIndex().flatMap { (i, content) ->
    val responses = getOrNull(i + 1)?.parts.orEmpty().count { it.functionResponse != null }
    val calls = content.parts.count { it.functionCall != null }
    if (responses == 0 || calls <= responses) {
      listOf(content)
    } else {
      val (callParts, otherParts) = content.parts.partition { it.functionCall != null }
      val others =
        if (otherParts.isEmpty()) emptyList() else listOf(content.copy(parts = otherParts))
      others + callParts.map { content.copy(parts = listOf(it)) }
    }
  }

/**
 * Returns [this] with every call answered once in the turn right after it, for a model that
 * requires that: a call not answered there gets a pending response, and every other response goes
 * as user text. Response-only turns with nothing between them count as one.
 */
private fun List<Content>.withDeferredResponsesPaired(): List<Content> {
  val turns = withResponseTurnsJoined()
  return turns.withIndex().flatMap { (i, content) ->
    val unanswered =
      turns.getOrNull(i - 1)?.parts.orEmpty().mapNotNull { it.functionCall }.toMutableList()
    val answered = content.parts.answeredCalls(unanswered)
    val answers = mutableListOf<Part>()
    val others = mutableListOf<Part>()
    for ((part, call) in content.parts.zip(answered)) {
      val response = part.functionResponse
      when {
        response == null -> others += part
        call == null -> others += response.asLateResult()
        // An ID-less response takes its call's ID, by which backends pair the two.
        else -> answers += part.copy(functionResponse = response.copy(id = call.id))
      }
    }
    val pending = unanswered.map { call ->
      Part(
        functionResponse =
          FunctionResponse(name = call.name, response = PENDING_RESPONSE, id = call.id)
      )
    }
    if (answers.isEmpty() && pending.isNotEmpty()) {
      listOf(Content(role = Role.USER, parts = pending), content.copy(parts = others))
    } else {
      listOf(content.copy(parts = answers + pending + others))
    }
  }
}

/**
 * Returns the call each of these parts answers, removed from [unanswered], or null for a part that
 * answers none. Responses with an ID match first, so an ID-less one cannot take a call that a later
 * response names.
 */
private fun List<Part>.answeredCalls(unanswered: MutableList<FunctionCall>): List<FunctionCall?> {
  val calls = MutableList<FunctionCall?>(size) { null }
  for (i in indices.sortedBy { this[it].functionResponse?.id.isNullOrEmpty() }) {
    val response = this[i].functionResponse ?: continue
    val index = unanswered.indexOfFirst { response.answers(it.name, it.id) }
    if (index >= 0) calls[i] = unanswered.removeAt(index)
  }
  return calls
}

/**
 * Returns [this] with each run of turns holding only function responses joined into one, so
 * responses that arrive apart with no other turn between them still answer the calls before them.
 */
private fun List<Content>.withResponseTurnsJoined(): List<Content> = buildList {
  for (content in this@withResponseTurnsJoined) {
    val last = lastOrNull()
    if (last != null && last.holdsOnlyResponses() && content.holdsOnlyResponses()) {
      set(lastIndex, last.copy(parts = last.parts + content.parts))
    } else {
      add(content)
    }
  }
}

private fun Content.holdsOnlyResponses(): Boolean =
  parts.isNotEmpty() && parts.all { it.functionResponse != null }

/** Whether this response answers the call to [name] with [id]: by name, and by ID if it has one. */
private fun FunctionResponse.answers(name: String, id: String?): Boolean =
  this.name == name && (this.id.isNullOrEmpty() || this.id == id)

/** What stands in for the response to a call still running. */
private val PENDING_RESPONSE = mapOf("status" to "pending")

/**
 * This response as user text naming its tool and call, for one with no call to answer. Media in its
 * parts is left out, because backends reject some media in user turns that they take in responses.
 */
private fun FunctionResponse.asLateResult(): Part {
  val callSuffix = if (id.isNullOrEmpty()) "" else " (call $id)"
  return Part(text = "`$name` tool$callSuffix returned result: ${Json.toJsonString(response)}")
}

/**
 * Returns [this] without function declaration behaviors, which only live connections support. The
 * Gemini API rejects a `generateContent` request that declares a non-blocking function.
 */
private fun GenerateContentConfig.withoutToolBehaviors(): GenerateContentConfig {
  val declarations = tools.orEmpty().flatMap { it.functionDeclarations.orEmpty() }
  if (declarations.none { it.behavior != null }) return this
  return copy(
    tools =
      tools?.map { tool ->
        tool.copy(
          functionDeclarations = tool.functionDeclarations?.map { it.copy(behavior = null) }
        )
      }
  )
}

/** [this] without audio or saved live blobs, leaving out contents with no parts left. */
private fun List<Content>.withoutMedia(): List<Content> =
  map { it.withoutReplayOnlyParts() }.filter { it.parts.isNotEmpty() }
