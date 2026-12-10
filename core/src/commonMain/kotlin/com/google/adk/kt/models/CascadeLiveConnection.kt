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
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Transcription
import com.google.genai.kotlin.GenAiApiException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A [LiveConnection] that can record a tool answer for a handover without replying to it. */
internal interface HandoverAnswerRecorder {
  /**
   * Records [answer] (the function responses preceding a transfer or `task_completed` handover) in
   * the conversation without starting a model turn, because the handover closes this connection.
   * Input waiting for [answer] or arriving after it is also recorded without starting one; the
   * agent or step taking over reads typed input and tool answers from the session.
   */
  suspend fun recordHandoverAnswer(answer: Content)
}

/**
 * The [LiveConnection] of a [CascadeLive] model: [stt] recognizes the user's turns, [model] answers
 * each with a streamed request over the conversation so far, and [tts] speaks the answer.
 *
 * The conversation records the model's text only as [tts] reports it spoken, and on an interruption
 * only the part the user heard. Each turn's responses end with turn-complete, with two exceptions:
 * a turn that ends in function calls resumes once their responses arrive through [sendContent] (or
 * does not resume if a handover follows), and a turn interrupted by the user ends with
 * `interrupted`.
 */
internal class CascadeLiveConnection(
  private val request: LlmRequest,
  private val model: Model,
  private val stt: SpeechToText,
  private val tts: TextToSpeech,
  callerContext: CoroutineContext = EmptyCoroutineContext,
  // Time since an arbitrary start, for the playback estimate; tests substitute a settable clock.
  private val now: () -> Duration =
    TimeSource.Monotonic.markNow().let { start -> start::elapsedNow },
) : SingleCollectorLiveConnection(), HandoverAnswerRecorder {

  /**
   * Runs every coroutine that reads or writes the state below, one at a time, so the state needs no
   * lock; see [serialDispatcherFor].
   */
  private val serial: CoroutineDispatcher = serialDispatcherFor(callerContext)

  /** Scope for the speech-to-text pump and the turns; the caller's context without its Job. */
  private val scope = CoroutineScope(callerContext.minusKey(Job) + Job() + serial)

  /**
   * The conversation replayed to [model] on every turn: completed turns only, with the model's text
   * as [tts] spoke it. Audio and saved live blobs are dropped, as [GeminiLiveConnection] drops
   * them.
   */
  private var contents: MutableList<Content> = request.contents.withoutMedia().toMutableList()

  /**
   * The config from [request] for [model], without the tool behaviors that only live connections
   * support.
   */
  private val reasoningConfig = request.config.withoutToolBehaviors()

  /** Client audio for [stt]; [AudioItem.SegmentEnd] ends the current segment. Never full. */
  private val audioIn = Channel<AudioItem>(Channel.UNLIMITED)

  /** Non-audio MIME types already logged as dropped, so each is logged once. */
  private val droppedMimeTypes = mutableSetOf<String?>()

  /** What [receive] yields; closed, with the fatal failure if any, when the connection ends. */
  private val out = Channel<LlmResponse>(Channel.UNLIMITED)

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
   * Whether [recordHandoverAnswer] has run; once set, the connection starts no more model turns.
   */
  private var handedOver = false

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
      // A history ending with the user, such as a workflow node's input, is answered right away.
      if (contents.lastOrNull()?.role == Role.USER) startReasoning()
    }

  /**
   * Appends function responses or a user turn and, unless the connection has handed over, starts a
   * model turn; partial content is dropped. While a function response is due, other input is held
   * until that response arrives and is then appended after it. For handover answers, use
   * [recordHandoverAnswer] instead; it does not start a model turn.
   */
  override suspend fun sendContent(content: Content, partial: Boolean) {
    val input = ContentInput(content, partial)
    // A partial is a prefix of a turn still being typed, which the session never records either.
    if (input.partial) return
    withContext(serial) { addInput(input.content.withUserRole()) }
  }

  override suspend fun recordHandoverAnswer(answer: Content) {
    withContext(serial) {
      handedOver = true
      // Input received before the answer may have queued a turn; the next agent answers it.
      val unused = inputReady.tryReceive()
      // Cancel a turn that has not spoken yet: its output would be discarded,
      // and a speech onset would report it as interrupted.
      if (state == TurnState.THINKING) {
        turn?.cancel()
        state = TurnState.LISTENING
      }
      addInput(answer.withUserRole())
    }
  }

  /**
   * Appends [input] (a user turn or function responses) and starts a model turn once no function
   * response is due, unless the connection has handed over. Anything between a function call and
   * its responses breaks the reasoner's history, so other input is held until all due responses
   * arrive and is then appended after them.
   */
  private fun addInput(input: Content) {
    if (awaitedCalls.isEmpty()) {
      contents += input
      startReasoning()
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
    dueAnswers.clear()
    unawaitedCallIds.clear()
    contents += heldInput
    heldInput.clear()
    startReasoning()
  }

  // The live flow sends tool answers without a role; the reasoner reads them as the user's.
  private fun Content.withUserRole(): Content = if (role == null) copy(role = Role.USER) else this

  /**
   * Removes the first call in [awaitedCalls] answered by [response] and returns whether a call
   * matched. IDs are compared when [response] has a non-empty ID, so a late response to an earlier
   * call does not answer a newer one.
   */
  private fun takeAwaitedCall(response: FunctionResponse): Boolean {
    val index = awaitedCalls.indexOfFirst {
      it.name == response.name && (response.id.isNullOrEmpty() || it.id == response.id)
    }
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
        RealtimeInput.ActivityStart -> onSpeechStarted()
        // Either ends the segment, so the STT finalizes it; the next audio opens a new session.
        RealtimeInput.ActivityEnd,
        RealtimeInput.AudioStreamEnd -> {
          val unused = audioIn.trySend(AudioItem.SegmentEnd)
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
      emit(response)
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
        // A segment end with no audio before it opens no session.
        val first = audioIn.receive() as? AudioItem.Frame ?: continue
        stt.transcribe(audioSegment(first.blob)).collect { onSttEvent(it) }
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

  /** One audio segment: [first], then every frame until the next segment end. */
  private fun audioSegment(first: Blob): Flow<AudioChunk> = flow {
    emit(AudioChunk(first))
    while (true) {
      val item = audioIn.receive()
      if (item !is AudioItem.Frame) return@flow
      emit(AudioChunk(item.blob))
    }
  }

  private fun onSttEvent(event: SttEvent) {
    when (event) {
      is SttEvent.Transcript -> {
        // An empty final marks a dropped utterance with nothing to show or answer.
        if (!event.partial && event.text.isEmpty()) return
        // A partial one is the whole hypothesis so far, unlike GeminiLiveConnection's deltas.
        respond(
          LlmResponse(
            inputTranscription = Transcription(text = event.text, finished = !event.partial),
            partial = event.partial,
          )
        )
        if (!event.partial) {
          addInput(Content(role = Role.USER, parts = listOf(Part(text = event.text))))
        }
      }
      SttEvent.SpeechStarted -> onSpeechStarted()
    }
  }

  /** Interrupts the turn in progress; speech onset while listening only starts a new turn. */
  private fun onSpeechStarted() {
    if (state == TurnState.LISTENING) return
    turn?.cancel()
    // Input that arrived during the interrupted turn is answered by the next one, if any.
    val unused = inputReady.tryReceive()
    // Record what the user heard before reporting the interrupt, which flushes the client's audio.
    recordSpoken(heardOnly = true)
    state = TurnState.LISTENING
    respond(LlmResponse(interrupted = true))
  }

  // ---------------------------------------------------------------------------------------------
  // Reasoning and text to speech.
  // ---------------------------------------------------------------------------------------------

  private fun startReasoning() {
    // After a handover, the next agent reads typed input and tool answers from the session.
    if (closed || handedOver) return
    val unused = inputReady.trySend(Unit)
  }

  /**
   * Returns whether a call to [name] receives its response soon. This is true for a known tool
   * unless it is long-running or a task delegation, since those may respond much later or never.
   */
  private fun answersSoon(name: String): Boolean =
    request.toolsDict.any { it.name == name && !it.isLongRunning && it !is TaskAgentTool }

  /**
   * Moves input that came during the turn behind the due function responses, as if it had arrived
   * after the call, and drops the turn it queued: the responses start the next one.
   */
  private fun holdInputFromTurn() {
    val unused = inputReady.tryReceive()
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
      state = TurnState.THINKING
      val job = scope.launch { runTurn() }
      turn = job
      job.join()
    }
  }

  /** Runs one turn: streams [model]'s text into [tts] and emits the audio and transcriptions. */
  private suspend fun runTurn() {
    // Per turn, so a call from a failed or interrupted turn can never run in a later one.
    val pendingCall = PendingCall()
    spokenMarks.clear()
    turnAudioMs = 0.0
    sentenceStartMs = 0.0
    playbackStart = null
    // Input appended from here on came during the turn, which did not answer it.
    turnOutputAt = contents.size
    // Input appended before now is in this turn's request, so its signal starts no other turn.
    val unused = inputReady.tryReceive()
    try {
      // Cold flows: a TTS that stops reading early also cancels the model's stream.
      tts
        .synthesize(
          streamText(
            request.copy(
              model = model,
              config = reasoningConfig,
              contents = contents.withCallTurnsSplit(),
            ),
            pendingCall,
          )
        )
        .collect { event ->
          // An interrupted turn records nothing more, even from a TTS that never suspends.
          currentCoroutineContext().ensureActive()
          onTtsEvent(event)
        }
      currentCoroutineContext().ensureActive()
      // Synthesis runs ahead of playback, so the turn stays interruptible until the audio ends.
      awaitPlayback()
      recordSpoken(heardOnly = false)
      val call = pendingCall.response
      state = TurnState.LISTENING
      if (call != null) {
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
        // No turn-complete: the turn resumes when the function response arrives.
        respond(call.copy(content = functionCalls))
        return
      }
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
      recordSpoken(heardOnly = false)
      state = TurnState.LISTENING
      respond(
        LlmResponse(
          errorCode = TURN_FAILED_ERROR_CODE,
          errorMessage = "Cascaded reasoning turn encountered an error.",
          turnComplete = true,
        )
      )
    }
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
   * came during the turn, and emits it as the turn's final output transcription. On an interruption
   * ([heardOnly]) it keeps only the sentences and whole words whose audio had played by now.
   */
  private fun recordSpoken(heardOnly: Boolean) {
    val start = playbackStart
    val texts =
      when {
        !heardOnly -> spokenMarks.map { it.text }
        // Interrupted before any audio played: nothing was heard.
        start == null -> emptyList()
        else -> heardSentences((now() - start).toDouble(DurationUnit.MILLISECONDS))
      }
    spokenMarks.clear()
    if (texts.isEmpty()) return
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

  /** Queues [response] for [receive], unless the connection has closed. */
  private fun respond(response: LlmResponse) {
    if (closed) return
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

  private sealed interface AudioItem {
    data class Frame(val blob: Blob) : AudioItem

    data object SegmentEnd : AudioItem
  }

  companion object {
    /** The error code of the turn-complete response that ends a failed turn. */
    private const val TURN_FAILED_ERROR_CODE = "CASCADE_TURN_FAILED"

    /** How long [closeSession] waits for the cancelled coroutines to finish. */
    private val TEARDOWN_TIMEOUT = 5.seconds

    private val logger = LoggerFactory.getLogger(CascadeLiveConnection::class)
  }
}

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
