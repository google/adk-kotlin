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
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.PrebuiltVoiceConfig
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.VoiceConfig
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A [TextToSpeech] that speaks with a Gemini text-to-speech [model].
 *
 * It splits the streamed text into segments of one or more sentences and synthesizes each with a
 * streaming request, starting the next segments while the current one plays and retrying a request
 * that fails transiently before returning audio. On Vertex AI, the Gemini 3.8 TTS models are served
 * only from the `global` location.
 *
 * @param model The TTS model (such as `gemini-3.8-flash-lite-tts`), which provides client settings
 *   and credentials for requests. Each request makes one attempt if [Gemini] built the client, or
 *   follows the retry options of a passed-in client. This class retries transient failures on top
 *   of either.
 * @param speechConfig Voice and language configuration; defaults to the prebuilt voice `Kore`. When
 *   null, requests omit the config and the server chooses a voice per segment, which can cause a
 *   reply to switch voices. A custom config without a voice (for example,
 *   `SpeechConfig(languageCode = "es-ES")`) also sends no voice name, so set `voiceConfig` too.
 * @param minSegmentChars How long a segment after the first must be before it may end at a sentence
 *   boundary; a shorter sentence is synthesized with the text after it, for context.
 * @param maxSegmentChars How long a segment with no sentence boundary may grow before it is cut.
 * @param prefetchSegments How many segments after the one being delivered may be synthesized ahead;
 *   0 synthesizes one at a time.
 */
@ExperimentalCascadeLiveApi
class GeminiTts
@JvmOverloads
constructor(
  private val model: Gemini,
  private val speechConfig: SpeechConfig? = DEFAULT_SPEECH_CONFIG,
  private val minSegmentChars: Int = DEFAULT_MIN_SEGMENT_CHARS,
  private val maxSegmentChars: Int = DEFAULT_MAX_SEGMENT_CHARS,
  private val prefetchSegments: Int = DEFAULT_PREFETCH_SEGMENTS,
) : TextToSpeech {

  init {
    require(prefetchSegments >= 0) { "prefetchSegments must not be negative." }
    require(maxSegmentChars >= 1) { "maxSegmentChars must be positive." }
    require(minSegmentChars >= 0) { "minSegmentChars must not be negative." }
  }

  /** The delays before each retry of a failed request; tests shorten them. */
  internal var retryDelays: List<Duration> = SYNTHESIS_RETRY_DELAYS

  /** Longest a synthesis request waits for the warm-up's connection; tests shorten it. */
  internal var maxWarmUpWait: Duration = MAX_WARM_UP_WAIT

  /** Set once a reply has started the warm-up, which only the first reply does. */
  private val warmUpStarted = AtomicBoolean(false)

  /** Speaks [text], emitting each segment's audio and then the segment as spoken output. */
  // Children share only channels, which are thread safe, and settings fixed at construction.
  @Suppress("UnsafeCoroutineCrossing")
  override fun synthesize(text: Flow<String>): Flow<TtsEvent> = flow {
    // Emitted here, so each event is taken before synthesis goes on and no failure drops it.
    coroutineScope {
      val speech = model.speech
      // Set once a synthesis request is sent, after which the warm-up is no longer needed.
      val synthesisStarted = AtomicBoolean(false)
      // Opens the client's connection while the model is still writing the first sentence.
      val warmUp =
        if (warmUpStarted.compareAndSet(expectedValue = false, newValue = true)) {
          launch { warmUp(speech) }
            .also { job ->
              // If canceled before a synthesis request, even if unstarted, the next reply warms up.
              val unused = job.invokeOnCompletion {
                if (it is CancellationException && !synthesisStarted.load()) {
                  warmUpStarted.store(false)
                }
              }
            }
        } else {
          null
        }
      val segments = Channel<Segment>(Channel.UNLIMITED)
      // Segments started and not yet delivered, which bounds the work an interruption wastes.
      val slots = Semaphore(minOf(prefetchSegments, Int.MAX_VALUE - 1) + 1)

      suspend fun start(piece: String) {
        slots.acquire()
        val segment = Segment(piece)
        launch { synthesizeInto(speech, segment, warmUp, synthesisStarted) }
        segments.send(segment)
      }

      launch {
        try {
          var buffer = ""
          // Bare line breaks, carried into the next segment so the spoken text keeps them.
          var whitespace = ""
          // The first segment ends as early as it can; later ones wait until long enough.
          var minChars = 0
          text.collect { delta ->
            buffer += delta
            while (true) {
              val (piece, rest) = splitSegment(buffer, maxSegmentChars, minChars)
              buffer = rest
              if (piece == null) break
              if (piece.isBlank()) {
                whitespace += piece
                continue
              }
              minChars = minSegmentChars
              start(whitespace + piece)
              whitespace = ""
            }
          }
          if (buffer.isNotBlank()) start(whitespace + buffer)
          segments.close()
        } catch (e: Exception) {
          segments.close(e.unlessOwnCancellation("The reply's text stream was cancelled."))
        }
      }

      for (segment in segments) {
        var producedAudio = false
        for (blob in segment.audio) {
          producedAudio = true
          emit(TtsEvent.Audio(AudioChunk(blob)))
        }
        slots.release()
        if (!producedAudio) {
          logger.warn { "Gemini TTS returned no audio for a segment; it is not spoken." }
          continue
        }
        // With the whitespace that followed it, so the spoken segments join into the text.
        emit(TtsEvent.SpokenOutput(segment.text))
      }
      warmUp?.cancel()
    }
  }

  private suspend fun warmUp(speech: Gemini.GeminiSpeech) {
    try {
      speech.warmUp(model.name)
    } catch (e: Exception) {
      if (e is CancellationException) throw e
      // Only a warm-up: synthesis reports any real problem.
      logger.debug { "Gemini TTS warm-up failed with ${e::class.simpleName}." }
    }
  }

  /** Streams [segment]'s audio into its channel, retrying a transient failure before any audio. */
  private suspend fun synthesizeInto(
    speech: Gemini.GeminiSpeech,
    segment: Segment,
    warmUp: Job?,
    synthesisStarted: AtomicBoolean,
  ) {
    try {
      // Reuses the connection the warm-up is opening rather than opening a second one.
      if (warmUp != null && !synthesisStarted.load()) {
        val joined = withTimeoutOrNull(maxWarmUpWait) { warmUp.join() }
        if (joined == null) {
          // Gives up on a stalled warm-up once, so later segments do not wait for it again.
          synthesisStarted.store(true)
          warmUp.cancel()
        }
      }
      synthesisStarted.store(true)
      var hasAudio = false
      var retries = 0
      while (true) {
        try {
          speech.synthesize(model.name, segment.text.trim(), speechConfig).collect { blob ->
            if (blob.data?.isNotEmpty() == true) {
              hasAudio = true
              segment.audio.send(asPcm(blob))
            }
          }
          break
        } catch (e: Exception) {
          currentCoroutineContext().ensureActive()
          // Audio already delivered cannot be taken back, so only a request with none is resent.
          if (hasAudio || retries == retryDelays.size || !e.isTransientHttpFailure()) {
            throw e
          }
          logger.warn { "Gemini TTS request failed with ${e::class.simpleName}; retrying." }
          delay(retryDelays[retries])
          retries++
        }
      }
      segment.audio.close()
    } catch (e: Exception) {
      segment.audio.close(e.unlessOwnCancellation("Gemini TTS synthesis was cancelled."))
    }
  }

  /** A piece of the reply and the audio synthesized for it so far. */
  private class Segment(val text: String) {
    val audio = Channel<Blob>(Channel.UNLIMITED)
  }

  /**
   * This failure, to hand to the reply: rethrown if it is this coroutine's own cancellation, else
   * returned, with a cancellation from below wrapped so it fails the reply instead of ending it.
   */
  private suspend fun Exception.unlessOwnCancellation(message: String): Exception {
    if (this !is CancellationException) return this
    currentCoroutineContext().ensureActive()
    return IllegalStateException(message, this)
  }

  /**
   * Fluent builder for [GeminiTts], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @ExperimentalCascadeLiveApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var model: Gemini? = null
    private var speechConfig: SpeechConfig? = DEFAULT_SPEECH_CONFIG
    private var minSegmentChars: Int = DEFAULT_MIN_SEGMENT_CHARS
    private var maxSegmentChars: Int = DEFAULT_MAX_SEGMENT_CHARS
    private var prefetchSegments: Int = DEFAULT_PREFETCH_SEGMENTS

    fun model(model: Gemini): Builder = apply { this.model = model }

    fun speechConfig(speechConfig: SpeechConfig?): Builder = apply {
      this.speechConfig = speechConfig
    }

    fun minSegmentChars(minSegmentChars: Int): Builder = apply {
      this.minSegmentChars = minSegmentChars
    }

    fun maxSegmentChars(maxSegmentChars: Int): Builder = apply {
      this.maxSegmentChars = maxSegmentChars
    }

    fun prefetchSegments(prefetchSegments: Int): Builder = apply {
      this.prefetchSegments = prefetchSegments
    }

    fun build(): GeminiTts =
      GeminiTts(
        model = checkNotNull(model) { "model is required." },
        speechConfig = speechConfig,
        minSegmentChars = minSegmentChars,
        maxSegmentChars = maxSegmentChars,
        prefetchSegments = prefetchSegments,
      )
  }

  companion object {
    /**
     * Default voice used for every request unless overridden, matching ADK Python so all segments
     * share one voice.
     */
    private val DEFAULT_SPEECH_CONFIG =
      SpeechConfig(
        voiceConfig = VoiceConfig(prebuiltVoiceConfig = PrebuiltVoiceConfig(voiceName = "Kore"))
      )

    /** How long a segment after the first must be before it may end at a sentence boundary. */
    private const val DEFAULT_MIN_SEGMENT_CHARS = 50

    /** How long a segment with no sentence boundary may grow before it is cut. */
    private const val DEFAULT_MAX_SEGMENT_CHARS = 240

    /** How many segments after the one being delivered may be synthesized ahead. */
    private const val DEFAULT_PREFETCH_SEGMENTS = 1

    /** Longest a synthesis request waits for the warm-up's connection by default. */
    private val MAX_WARM_UP_WAIT = 2.seconds

    /** The delays before resending a failed synthesis request, one per retry. */
    private val SYNTHESIS_RETRY_DELAYS = listOf(100.milliseconds, 300.milliseconds)

    private val logger = LoggerFactory.getLogger(GeminiTts::class)

    @AdkJavaInteropApi @ExperimentalCascadeLiveApi @JvmStatic fun builder(): Builder = Builder()
  }
}

/**
 * The whitespace Python's `\s` matches in text, Unicode spaces included, for a character class:
 * Kotlin's `\s` matches only ASCII, and the flag that would widen it is not supported on Android.
 */
internal const val UNICODE_SPACES =
  "\\s\\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000"

/** Whitespace as Python's `\s` matches it in text, Unicode spaces included. */
private const val WHITESPACE = "[$UNICODE_SPACES]"

/** The sample rate of streamed Gemini TTS audio, 16-bit mono PCM. */
private const val TTS_SAMPLE_RATE = 24000

/**
 * A sentence end: Latin or Devanagari terminal punctuation followed by whitespace, CJK full-width
 * terminal punctuation (with no space after it), or line breaks. Closing quotes and brackets stay
 * with their sentence.
 */
private val SENTENCE_END =
  Regex(
    "[.!?\\u2026\\u0964][\"'\\u201d\\u2019)\\]]*$WHITESPACE+" +
      "|[\\u3002\\uff01\\uff1f][\"'\\u201d\\u2019)\\]\\u300d\\u300f\\uff09]*$WHITESPACE*" +
      "|\\n+"
  )

/** Where an over-long segment with no whitespace may be cut. */
private val CJK_CLAUSE_END = Regex("[\\uff0c\\u3001\\uff1b\\uff1a]")

/**
 * The leading segment of a buffer (with the whitespace following it, or null if none is complete)
 * and the text after it.
 */
internal data class SegmentSplit(val segment: String?, val rest: String)

/**
 * Splits the leading segment from [buffer], or returns null and [buffer] if none is complete. A
 * segment ends at the first sentence end at least [minChars] in. Without one, text is cut at
 * [maxChars]: at the last space before it, or else after the last CJK clause punctuation.
 */
internal fun splitSegment(buffer: String, maxChars: Int, minChars: Int = 0): SegmentSplit {
  // Lengths count code points, as Python does, so a cut never splits a surrogate pair.
  SENTENCE_END.findAll(buffer)
    .firstOrNull { buffer.codePointLength(it.range.last + 1) >= minChars }
    ?.let { end ->
      return buffer.splitAt(end.range.last + 1)
    }
  if (buffer.codePointLength() < maxChars) return SegmentSplit(segment = null, rest = buffer)
  val maxEnd = buffer.indexAfterCodePoints(maxChars)
  val head = buffer.substring(0, maxEnd)
  val space = head.lastIndexOf(' ')
  if (space > 0) return buffer.splitAt(space + 1)
  CJK_CLAUSE_END.findAll(head).lastOrNull()?.let { clause ->
    return buffer.splitAt(clause.range.last + 1)
  }
  return buffer.splitAt(maxEnd)
}

private fun String.splitAt(index: Int) = SegmentSplit(substring(0, index), substring(index))

/**
 * Relabels streamed Gemini audio, labeled `audio/l16; rate=24000; channels=1` or
 * `audio/L16;codec=pcm;rate=24000` depending on the backend, as `audio/pcm;rate=N`, which clients
 * play; any other audio is returned unchanged.
 */
internal fun asPcm(blob: Blob): Blob {
  val mediaType = blob.mimeType.orEmpty().substringBefore(';').trim().lowercase()
  if (mediaType != "audio/l16" && mediaType != "audio/pcm") return blob
  val rate = blob.pcmSampleRate() ?: TTS_SAMPLE_RATE
  return Blob(mimeType = "audio/pcm;rate=$rate", data = blob.data)
}

/** How many code points the first [end] chars of this text hold, as Python counts characters. */
internal fun String.codePointLength(end: Int = length): Int {
  var count = 0
  var index = 0
  while (index < end) {
    index += codePointCharsAt(index)
    count++
  }
  return count
}

/**
 * The char index just past this text's first [count] code points, or its length if it has fewer.
 */
private fun String.indexAfterCodePoints(count: Int): Int {
  var index = 0
  repeat(count) {
    if (index >= length) return length
    index += codePointCharsAt(index)
  }
  return index
}

/** How many chars the code point at [index] takes: 2 for a surrogate pair, else 1. */
private fun String.codePointCharsAt(index: Int): Int =
  if (this[index].isHighSurrogate() && index + 1 < length && this[index + 1].isLowSurrogate()) 2
  else 1
