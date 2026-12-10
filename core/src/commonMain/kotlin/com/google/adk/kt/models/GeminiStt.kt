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
@file:OptIn(ExperimentalCascadeLiveApi::class, ExperimentalAtomicApi::class)

package com.google.adk.kt.models

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.types.AudioTranscriptionConfig
import com.google.adk.kt.types.AutomaticActivityDetection
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.toGenaiSdk
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.types.ActivityEnd as GenAiActivityEnd
import com.google.genai.kotlin.types.ActivityStart as GenAiActivityStart
import com.google.genai.kotlin.types.LiveConnectConfig as GenAiLiveConnectConfig
import com.google.genai.kotlin.types.LiveServerMessage as GenAiLiveServerMessage
import com.google.genai.kotlin.types.Modality as GenAiModality
import com.google.genai.kotlin.types.RealtimeInputConfig as GenAiRealtimeInputConfig
import com.google.genai.kotlin.types.VoiceActivityType as GenAiVoiceActivityType
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A [SpeechToText] that transcribes with a Gemini streaming transcription [model] over the Live API
 * while the user speaks.
 *
 * The server detects speech, reports interim transcripts as partial [SttEvent.Transcript]s, and
 * finalizes each utterance after [silence][AutomaticActivityDetection.silenceDurationMs], or at
 * once when the client ends its activity or audio stream. Sessions are replaced before the Live
 * API's time limit and on GoAway, and reopened after a transient failure, each new one first sent
 * the speech the last had not finalized.
 *
 * @param model The transcription model, whose client settings and credentials the sessions use. On
 *   Vertex AI it is served from the `global`, `us` and `eu` locations.
 * @param audioTranscriptionConfig Transcription settings such as language codes and custom
 *   vocabulary; by default the language is detected.
 * @param activityDetection The server's voice activity detection, with 500 ms of silence ending a
 *   turn unless set; `disabled = true` leaves turn detection to the client's activity signals.
 * @param maxReplay The most speech sent again to a session that replaces another mid-utterance, 10
 *   seconds by default; it is kept in memory, 32 KB per second at 16 kHz.
 */
@ExperimentalCascadeLiveApi
class GeminiStt
@JvmOverloads
constructor(
  private val model: Gemini,
  audioTranscriptionConfig: AudioTranscriptionConfig? = null,
  activityDetection: AutomaticActivityDetection? = null,
  private val maxReplay: Duration = DEFAULT_MAX_REPLAY,
) : SpeechToText {

  init {
    require(!maxReplay.isNegative()) { "maxReplay must not be negative, was $maxReplay." }
  }

  /** Whether the client marks each utterance with activity signals, with server detection off. */
  private val clientVad = activityDetection?.disabled == true

  private val detection =
    (activityDetection ?: AutomaticActivityDetection()).let {
      if (!clientVad && it.silenceDurationMs == null) {
        it.copy(silenceDurationMs = DEFAULT_SILENCE_DURATION_MS)
      } else {
        it
      }
    }

  // As in Python, 0 counts as unset here, though the server is still sent 0.
  private val silenceDurationMs =
    detection.silenceDurationMs?.takeIf { it > 0 } ?: DEFAULT_SILENCE_DURATION_MS

  /** The transcription-only session config. */
  private val config =
    GenAiLiveConnectConfig(
      responseModalities = listOf(GenAiModality.TEXT),
      inputAudioTranscription =
        (audioTranscriptionConfig ?: AudioTranscriptionConfig()).toGenaiSdk(),
      realtimeInputConfig =
        GenAiRealtimeInputConfig(automaticActivityDetection = detection.toGenaiSdk()),
    )

  /** Whether the GenAI SDK refused `audioStreamEnd`, as versions without it for Vertex AI do. */
  private val streamEndRefused = AtomicBoolean(false)

  // Timings, settable so tests need not wait for them.
  internal var flushTimeout: Duration = 5.seconds
  internal var flushQuiet: Duration = 500.milliseconds
  // In live tests, every final arrived with the activity end, so a short wait is enough.
  internal var emptyFinalDelay: Duration = 100.milliseconds
  internal var sessionRotation: Duration = 480.seconds
  internal var stableSession: Duration = 30.seconds
  internal var timeSource: TimeSource = TimeSource.Monotonic

  /**
   * Transcribes [audio], emitting speech starts, interim transcripts, and finished user turns. If
   * interim transcripts receive no final, this stage emits an empty final transcript when the
   * server completes the utterance, 100 ms after the server ends the activity, or when the segment
   * ends. After the 100 ms wait, the utterance's final transcript can still follow the empty one.
   */
  override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> =
    channelFlow {
        val events = this
        // One coroutine at a time, as in Python's event loop, so the shared state needs no lock.
        withContext(serialDispatcherFor(currentCoroutineContext())) {
          // Read once for every session, so a read in progress outlives a failed session.
          val frames = audio.map { it.blob }.buffer(Channel.RENDEZVOUS).produceIn(this)
          val stream =
            AudioStream(
              frames,
              this,
              tailMs = minOf(REPLAY_MS, silenceDurationMs),
              // Capped at Int.MAX_VALUE ms, about 24 days, which also covers an infinite limit.
              maxMs = maxReplay.inWholeMilliseconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
          val state =
            TranscriptionState(
              emit = {
                val unused = events.trySend(it)
              },
              onFinalized = stream::markFinalized,
              scope = this,
              endWait = emptyFinalDelay,
            )
          runSessions(stream, state)
        }
      }
      // Never full, so the server's messages are never held up by a slow collector.
      .buffer(Channel.UNLIMITED)

  /**
   * Runs sessions until the audio segment is transcribed, replacing one before its time limit and
   * reopening one after a transient failure; any other failure is thrown unchanged. A GoAway before
   * a session runs stably counts as a failure, so repeated early GoAways throw
   * [SessionClosedException].
   */
  private suspend fun runSessions(stream: AudioStream, state: TranscriptionState) {
    var failures = 0
    while (true) {
      // Marked once the server accepts setup, so a stalled connection or setup never counts.
      var setUp: TimeMark? = null
      val ranStably = { setUp?.let { it.elapsedNow() >= stableSession } == true }
      try {
        if (runSession(stream, state) { setUp = timeSource.markNow() }) return
      } catch (caught: Exception) {
        // This coroutine's own cancellation propagates, even when it races a session failure.
        currentCoroutineContext().ensureActive()
        // One from the transport is a drop; wrapped, so it fails the flow rather than ending it.
        val e = if (caught is CancellationException) SessionClosedException(caught) else caught
        if (!e.isTransientSttFailure()) throw e
        if (ranStably()) failures = 0
        failures++
        if (failures > MAX_RECONNECTS) throw e
        logger.warn {
          "The Gemini transcription session failed with ${e::class.simpleName}; reopening it."
        }
        continue
      }
      // Let cancellation during session close propagate instead of throwing below.
      currentCoroutineContext().ensureActive()
      if (ranStably()) {
        failures = 0
      } else if (state.goAway.isCompleted) {
        // Count a GoAway before the session runs stably so a draining server cannot loop forever.
        if (++failures > MAX_RECONNECTS) throw SessionClosedException()
      }
      logger.debug { "Replacing the Gemini transcription session." }
    }
  }

  /**
   * Transcribes on one session, returning true once the segment has ended and been transcribed, or
   * false when the session must be replaced. Calls [onSetUp] once the server accepts setup.
   */
  // The lint cannot see that the receiver runs on the transcription's serial dispatcher too.
  @Suppress("UnsafeCoroutineCrossing")
  private suspend fun runSession(
    stream: AudioStream,
    state: TranscriptionState,
    onSetUp: () -> Unit,
  ): Boolean {
    val session = model.openLiveSession(config)
    try {
      state.startSession()
      return coroutineScope {
        // A failing receiver fails this scope, so its error surfaces even while audio is awaited.
        val receiver = launch { receive(session, state) }
        // As in Python, nothing is sent until the server accepts the setup or refuses it.
        state.setupComplete.first { it }
        onSetUp()
        val ended =
          try {
            val ended = send(session, stream, state)
            if (ended) flush(session, stream, state, receiver)
            ended
          } catch (e: Exception) {
            state.endSession()
            // A send fails once the server closes the session; the close code decides the outcome.
            val closed = e is ClosedSendChannelException || e is CancellationException
            if (closed && currentCoroutineContext().isActive) {
              withTimeoutOrNull(flushQuiet) { receiver.join() }
            }
            throw e
          }
        state.endSession()
        receiver.cancel()
        ended
      }
    } finally {
      // Before closing and opening the next session, which can take longer than the wait.
      state.endSession()
      withContext(NonCancellable) {
        try {
          GeminiLiveConnection.closeOrDrop(session)
        } catch (e: Exception) {
          // Likeliest on a dropped connection; the session's own outcome is what matters.
          logger.debug {
            "Closing a Gemini transcription session failed with ${e::class.simpleName}."
          }
        }
      }
    }
  }

  /**
   * Streams audio to [session]: first the activity start when the client detects turns, then the
   * audio kept from earlier sessions, then each new frame. Returns true once the client ended the
   * segment, or false right after GoAway or, between utterances, once the session is old.
   */
  private suspend fun send(
    session: LiveSessionHandle,
    stream: AudioStream,
    state: TranscriptionState,
  ): Boolean {
    if (clientVad) session.sendRealtimeInput(activityStart = GenAiActivityStart())
    for (replayed in stream.replay()) session.sendRealtimeInput(audio = replayed.toGenaiSdk())
    val started = timeSource.markNow()
    while (true) {
      // GoAway ends the wait for a frame, so a silent client still gets a new session.
      val blob = stream.next(stop = state.goAway) ?: return stream.ended
      session.sendRealtimeInput(audio = blob.toGenaiSdk())
      // An utterance the client detects lasts the whole segment, so only GoAway splits it.
      val rotate = !clientVad && !state.pending && started.elapsedNow() >= sessionRotation
      if (state.goAway.isCompleted || rotate) return false
    }
  }

  /** Dispatches server messages until the session closes, which a clean close also counts as. */
  private suspend fun receive(session: LiveSessionHandle, state: TranscriptionState) {
    try {
      session.receive().collect { state.onMessage(it) }
    } catch (e: CancellationException) {
      // A transport cancellation ends the session; failing the scope keeps the drop noticed.
      currentCoroutineContext().ensureActive()
      throw SessionClosedException(e)
    }
    throw SessionClosedException()
  }

  /** Finalizes speech left at audio segment end, closing an open hypothesis with an empty final. */
  private suspend fun flush(
    session: LiveSessionHandle,
    stream: AudioStream,
    state: TranscriptionState,
    receiver: Job,
  ) {
    state.endSegment()
    if (clientVad) {
      session.sendRealtimeInput(activityEnd = GenAiActivityEnd())
      if (withTimeoutOrNull(flushTimeout) { state.activityEnded.first { it } } == null) {
        logger.warn {
          "Gemini transcription did not end the activity within $flushTimeout; the last" +
            " utterance may be lost."
        }
      }
      state.endOpenHypothesis()
      return
    }
    // Ends speech in progress at once; the trailing silence ends speech the server has not reached.
    if (!streamEndRefused.load()) {
      try {
        session.sendRealtimeInput(audioStreamEnd = true)
      } catch (e: IllegalArgumentException) {
        streamEndRefused.store(true)
        logger.warn { "The GenAI SDK refused audioStreamEnd; trailing silence ends each segment." }
      }
    }
    val silence = ByteArray(stream.bytesFor(silenceDurationMs + FLUSH_SILENCE_MARGIN_MS).toInt())
    session.sendRealtimeInput(audio = Blob(mimeType = stream.mimeType, data = silence).toGenaiSdk())
    // Done once nothing is pending and the server was quiet for [flushQuiet], timed from now.
    withTimeoutOrNull(flushTimeout) {
      while (receiver.isActive) {
        val seen = state.messages.value
        val quiet = withTimeoutOrNull(flushQuiet) { state.messages.first { it != seen } } == null
        if (quiet && !state.pending) break
      }
    }
    if (state.pending) {
      logger.warn {
        "Gemini transcription returned no transcript for the end of the audio segment within" +
          " $flushTimeout; the last utterance was dropped."
      }
    }
    state.endOpenHypothesis()
  }

  /**
   * Fluent builder for [GeminiStt], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @ExperimentalCascadeLiveApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var model: Gemini? = null
    private var audioTranscriptionConfig: AudioTranscriptionConfig? = null
    private var activityDetection: AutomaticActivityDetection? = null
    private var maxReplay: Duration = DEFAULT_MAX_REPLAY

    fun model(model: Gemini): Builder = apply { this.model = model }

    fun audioTranscriptionConfig(audioTranscriptionConfig: AudioTranscriptionConfig?): Builder =
      apply {
        this.audioTranscriptionConfig = audioTranscriptionConfig
      }

    fun activityDetection(activityDetection: AutomaticActivityDetection?): Builder = apply {
      this.activityDetection = activityDetection
    }

    fun maxReplay(maxReplay: Duration): Builder = apply { this.maxReplay = maxReplay }

    /**
     * Sets [maxReplay] in milliseconds. Java cannot call [maxReplay], whose JVM name is mangled
     * because [Duration] is a value class.
     */
    fun maxReplayMillis(maxReplayMillis: Long): Builder = apply {
      this.maxReplay = maxReplayMillis.milliseconds
    }

    fun build(): GeminiStt =
      GeminiStt(
        model = checkNotNull(model) { "model is required." },
        audioTranscriptionConfig = audioTranscriptionConfig,
        activityDetection = activityDetection,
        maxReplay = maxReplay,
      )
  }

  companion object {
    private val logger = LoggerFactory.getLogger(GeminiStt::class)

    @AdkJavaInteropApi @ExperimentalCascadeLiveApi @JvmStatic fun builder(): Builder = Builder()
  }
}

/** Silence that ends the user's turn unless the activity detection sets it. */
private const val DEFAULT_SILENCE_DURATION_MS = 500

/** The most speech sent again to a new session unless set. */
private val DEFAULT_MAX_REPLAY = 10.seconds

/** The sample rate assumed for PCM audio whose MIME type has no `rate`. */
private const val DEFAULT_SAMPLE_RATE = 16000

/** 16-bit mono, so two bytes per sample. */
private const val BYTES_PER_SAMPLE = 2

/** Silence sent after the stream end beyond the silence duration, to end unprocessed speech. */
private const val FLUSH_SILENCE_MARGIN_MS = 200

/**
 * Audio before a final transcript that a new session still gets, so speech that began just before
 * the switch keeps its first syllable; at most the silence duration, so no finalized speech
 * repeats.
 */
private const val REPLAY_MS = 500

/**
 * Maximum consecutive sessions reopened after a failure or an early GoAway, unless a session runs
 * stably for a while.
 */
private const val MAX_RECONNECTS = 2

/**
 * WebSocket close codes after which a new session may succeed: going away, abnormal closure,
 * internal error, service restart, try again later and bad gateway. A normal closure (1000) ends
 * the SDK's receive without an error, which [SessionClosedException] stands for.
 */
private val TRANSIENT_CLOSE_CODES = setOf(1001, 1006, 1011, 1012, 1013, 1014)

/** A session that closed while it still had audio to transcribe. */
internal class SessionClosedException(cause: Throwable? = null) :
  IllegalStateException("The Gemini transcription session closed.", cause)

/** Whether a failed session may succeed if opened again. */
internal fun Throwable.isTransientSttFailure(): Boolean =
  when (this) {
    is SessionClosedException,
    is ClosedSendChannelException -> true
    is GenAiApiException -> code in TRANSIENT_CLOSE_CODES || code.isTransientHttpErrorCode()
    // A refused handshake is an IOException too; like Python, only its status decides.
    else -> refusedHandshakeStatus()?.isTransientHttpErrorCode() ?: isIoException()
  }

/** The HTTP status of a WebSocket handshake the server refused, from OkHttp's error, or null. */
private fun Throwable.refusedHandshakeStatus(): Int? =
  REFUSED_HANDSHAKE.find(message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

/** OkHttp's error for a WebSocket handshake answered without a 101, naming the status it got. */
private val REFUSED_HANDSHAKE = Regex("""^Expected HTTP 101 response but was '(\d{3})""")

/**
 * The client's audio, read once for every session of a segment, with what a new session needs
 * again: the audio since the last final transcript, at most [maxMs] of it, plus the last [tailMs]
 * before that transcript.
 */
private class AudioStream(
  private val frames: ReceiveChannel<Blob>,
  private val scope: CoroutineScope,
  private val tailMs: Int,
  private val maxMs: Int,
) {
  var ended = false
    private set

  /** The read of the next frame, kept when the session waiting for it stops. */
  private var read: Deferred<ChannelResult<Blob>>? = null

  var mimeType = "audio/pcm;rate=$DEFAULT_SAMPLE_RATE"
    private set

  private var sampleRate = DEFAULT_SAMPLE_RATE
  private val unfinalized = ArrayDeque<Blob>()
  private var unfinalizedBytes = 0L

  /** The next frame with audio, or null once the segment has ended or [stop] completes. */
  @Suppress("UnsafeCoroutineCrossing") // The read runs on [scope]'s serial dispatcher, like this.
  suspend fun next(stop: Deferred<Unit>): Blob? {
    while (!ended) {
      // If GoAway arrived first, leave even an already-read frame for the next session.
      if (stop.isCompleted) return null
      // In [scope], not the session's, so a session that stops waiting leaves the read running.
      val pending = read ?: scope.async { frames.receiveCatching() }.also { read = it }
      val result =
        select<ChannelResult<Blob>?> {
          pending.onAwait { it }
          stop.onAwait { null }
        } ?: return null
      read = null
      val blob = result.getOrNull()
      if (blob == null) {
        result.exceptionOrNull()?.let { e ->
          // An audio-flow cancellation, such as its timeout, fails rather than retrying.
          currentCoroutineContext().ensureActive()
          throw if (e is CancellationException) {
            IllegalStateException("The audio stream was cancelled.", e)
          } else {
            e
          }
        }
        ended = true
        break
      }
      val data = blob.data
      if (data == null || data.isEmpty()) continue
      // A frame without a MIME type is sent, and sent again, with that of the frames before it.
      val frameMimeType = blob.mimeType
      val frame =
        if (frameMimeType.isNullOrBlank()) {
          blob.copy(mimeType = mimeType)
        } else {
          mimeType = frameMimeType
          sampleRate = blob.pcmSampleRate() ?: DEFAULT_SAMPLE_RATE
          blob
        }
      unfinalized.addLast(frame)
      unfinalizedBytes += data.size
      trim(bytesFor(maxMs))
      return frame
    }
    return null
  }

  /** Forgets the audio of the utterance just finalized, but its last [tailMs]. */
  fun markFinalized() = trim(bytesFor(tailMs))

  /** The audio to send again to a new session, oldest first. */
  fun replay(): List<Blob> = unfinalized.toList()

  /** The size of [durationMs] of audio at the current rate. */
  // In Long: a long replay limit at a high rate overflows an Int.
  fun bytesFor(durationMs: Int): Long = sampleRate.toLong() * durationMs / 1000 * BYTES_PER_SAMPLE

  /** Drops the oldest audio while at least [limit] bytes would remain. */
  private fun trim(limit: Long) {
    while (unfinalized.isNotEmpty() && unfinalizedBytes - unfinalized.first().size() >= limit) {
      unfinalizedBytes -= unfinalized.removeFirst().size()
    }
  }

  private fun Blob.size() = data?.size ?: 0
}

/**
 * What the sessions of one audio segment have reported. A session that replaces another mid-
 * utterance hears that utterance again, so the speech start it reports is not reported twice.
 */
private class TranscriptionState(
  private val emit: (SttEvent) -> Unit,
  /** Called once the server is done with an utterance. */
  private val onFinalized: () -> Unit,
  /** Used to wait after an activity end leaves interim transcripts without a final. */
  private val scope: CoroutineScope,
  /** How long to wait for a final after an activity end. */
  private val endWait: Duration,
) {
  /** Between the server detecting speech and it ending. */
  private var speaking = false

  /** The latest interim transcript of the utterance not yet finalized. */
  private var partial = ""

  /** Set when this session replaced one mid-utterance whose start was already reported. */
  private var resumed = false

  /**
   * Set while an interim transcript has no final transcript yet; kept when a session is replaced.
   */
  private var hypothesisOpen = false

  /** Completes when the server asks the client to reconnect; each session gets a new one. */
  var goAway = CompletableDeferred<Unit>()
    private set

  /** Set once the client ends the segment; activity end can precede the final transcript. */
  private var segmentEnding = false

  /** Ends the open hypothesis [endWait] after activity end if nothing else does; see [deferEnd]. */
  private var deferredEnd: Job? = null

  /** Set when this session is ending so an activity end does not schedule an empty final. */
  private var sessionEnding = false

  /** Whether the server accepted this session's setup. */
  val setupComplete = MutableStateFlow(false)

  /** Whether the server confirmed the end of the user's activity. */
  val activityEnded = MutableStateFlow(false)

  /** Counts server messages, for waiting until the server goes quiet. */
  val messages = MutableStateFlow(0L)

  /** Whether an utterance is in progress or awaits its final transcript. */
  val pending: Boolean
    get() = speaking || partial.isNotEmpty()

  /** Starts over for a new session, which first hears the audio sent again. */
  fun startSession() {
    deferredEnd?.cancel()
    sessionEnding = false
    // Kept across repeated drops; an empty final does not set it, but the utterance stays pending.
    resumed = resumed || speaking || hypothesisOpen
    speaking = false
    partial = ""
    goAway = CompletableDeferred()
    activityEnded.value = false
    setupComplete.value = false
  }

  /** Turns one server message into STT events. */
  fun onMessage(message: GenAiLiveServerMessage) {
    messages.value++
    if (message.setupComplete != null) setupComplete.value = true
    if (message.goAway != null) {
      goAway.complete(Unit)
      // The replacement session hears the utterance again, so this session stops trying to end it.
      endSession()
    }
    when (message.voiceActivity?.voiceActivityType) {
      GenAiVoiceActivityType.ACTIVITY_START -> startSpeech()
      GenAiVoiceActivityType.ACTIVITY_END -> {
        speaking = false
        activityEnded.value = true
        // The server can end an activity without a final for its interim transcripts.
        if (hypothesisOpen && !segmentEnding && !sessionEnding) deferEnd()
      }
      else -> {}
    }
    val content = message.serverContent ?: return
    content.interimInputTranscription
      ?.text
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?.let { text ->
        startSpeech()
        // After an empty final, even the same text opens a new hypothesis.
        if (text != partial || !hypothesisOpen) {
          partial = text
          hypothesisOpen = true
          // The full hypothesis so far, which replaces the previous one.
          emit(SttEvent.Transcript(text, partial = true))
        }
      }
    content.inputTranscription
      ?.text
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?.let { text ->
        finalize()
        hypothesisOpen = false
        emit(SttEvent.Transcript(text, partial = false))
      }
    // The server is done with the utterance, whether or not it had words.
    if (content.generationComplete == true) {
      finalize()
      endOpenHypothesis()
    }
  }

  /** Emits an empty final for interim transcripts with no final, so nothing keeps waiting. */
  fun endOpenHypothesis() {
    if (!hypothesisOpen) return
    hypothesisOpen = false
    emit(SttEvent.Transcript("", partial = false))
  }

  /**
   * Ends the open hypothesis after [endWait] unless a speech start, interim or final transcript,
   * segment end, or session end occurs first. Unlike `generationComplete`, this keeps the utterance
   * pending, so the stage still replays its audio and its final can still follow.
   */
  // The lint cannot see that `scope` runs on the transcription's serial dispatcher too.
  @Suppress("UnsafeCoroutineCrossing")
  private fun deferEnd() {
    deferredEnd?.cancel()
    deferredEnd = scope.launch {
      delay(endWait)
      deferredEnd = null
      endOpenHypothesis()
    }
  }

  /** Stops waiting to end the open hypothesis, which the next session may still finalize. */
  fun endSession() {
    sessionEnding = true
    deferredEnd?.cancel()
  }

  /** Marks the end of the segment, after which an activity end can precede the final. */
  fun endSegment() {
    segmentEnding = true
    deferredEnd?.cancel()
  }

  private fun startSpeech() {
    deferredEnd?.cancel()
    if (speaking) return
    speaking = true
    activityEnded.value = false
    if (resumed) resumed = false else emit(SttEvent.SpeechStarted)
  }

  /** Forgets the utterance the server is done with. */
  private fun finalize() {
    deferredEnd?.cancel()
    speaking = false
    partial = ""
    resumed = false
    onFinalized()
  }
}

/**
 * The sample rate from this PCM blob's MIME type, such as 24000 for `audio/pcm;rate=24000`, or null
 * if no `rate` parameter has a positive integer value. Parameter names match case-insensitively,
 * and the first valid `rate` is used.
 */
internal fun Blob.pcmSampleRate(): Int? =
  mimeType.orEmpty().split(';').drop(1).firstNotNullOfOrNull { parameter ->
    val name = parameter.substringBefore('=').trim()
    val value = parameter.substringAfter('=', missingDelimiterValue = "").trim()
    value.toIntOrNull()?.takeIf { name.equals("rate", ignoreCase = true) && it > 0 }
  }
