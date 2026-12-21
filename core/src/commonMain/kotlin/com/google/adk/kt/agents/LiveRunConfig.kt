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

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.types.AudioTranscriptionConfig
import com.google.adk.kt.types.AvatarConfig
import com.google.adk.kt.types.ContextWindowCompressionConfig
import com.google.adk.kt.types.Modality
import com.google.adk.kt.types.ProactivityConfig
import com.google.adk.kt.types.RealtimeInputConfig
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.TranslationConfig
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Settings of a live run, held in [RunConfig.live]. Only live runs read them.
 *
 * Every property but [saveLiveBlob], [toolFinishTimeout], and [handoverDelay] configures the live
 * connection, set once when it opens and not changed per turn; those three control ADK-side
 * behavior and never reach the connection.
 *
 * @property responseModalities The modalities the model may return. Empty leaves it unset, and the
 *   SDK then asks for audio on a live connection, as unset does in ADK Python. A value set here is
 *   sent as is, as in ADK Python, so a modality the model cannot answer in fails the connection.
 * @property speechConfig The speech generation configuration.
 * @property outputAudioTranscription Transcription of the audio the model returns. Enabled by
 *   default with automatic language detection; set to null to disable it.
 * @property inputAudioTranscription Transcription of the audio the user sends. Enabled by default
 *   with automatic language detection; set to null to disable it.
 * @property realtimeInputConfig How realtime input is interpreted as turns, including voice
 *   activity detection.
 * @property explicitVadSignal Whether the model sends its voice activity detection signals. Only
 *   the Vertex AI backend accepts `true`; Gemini API clients reject it.
 * @property translationConfig Real-time speech-to-speech translation. Only translation models
 *   support it.
 * @property enableAffectiveDialog Whether the model detects emotion and adapts its responses.
 * @property proactivity Whether the model may decline to respond to a prompt.
 * @property sessionResumption Configuration of the session resumption mechanism.
 * @property contextWindowCompression Keeps the session's context below a given length.
 * @property saveLiveBlob Whether to save the live input and output audio, and the caller's `image/`
 *   frames sent as [com.google.adk.kt.models.RealtimeInput.Video] (the newest 600 of each turn), as
 *   artifacts, each referenced from an event the run emits. The recordings saved when the model
 *   ends a turn are emitted before its turn-complete event, or after it when saving takes longer
 *   than 10 seconds; waiting for those turn-end saves delays the turn-complete event and further
 *   events on that connection until saving finishes or times out. An interruption that leaves the
 *   turn open goes out before the model audio it cut off. When a callback blocks the model's output
 *   or the user's speech, the turn's recordings also go out first, and any still saving after 10
 *   seconds are dropped. ADK never deletes these recordings, not even with the session, so prefer
 *   an artifact service backed by durable storage over an in-memory one for anything but short
 *   sessions. Other blobs sent as realtime input or returned by the model, such as `video/mp4`
 *   frames, are not saved, and the first of each kind logs a warning. Packing image frames runs on
 *   the collector's coroutine dispatcher, so collect on a background dispatcher to avoid work on a
 *   UI or main thread.
 * @property avatarConfig The avatar the model renders its replies as.
 * @property toolFinishTimeout How long a live run ending normally waits for running background tool
 *   calls to answer before stopping them, 10 seconds by default. [Duration.ZERO] skips the wait and
 *   stops them immediately; must not be negative.
 * @property handoverDelay How long to keep the old live connection open after writing a
 *   `transfer_to_agent` or `task_completed` response before closing, 100 milliseconds by default.
 *   The model's speech transcription is still stored meanwhile, unless a background call, a
 *   transfer to the agent itself or a callback's transfer without a call asked for the handover, or
 *   the model is a `CascadeLive`. [Duration.ZERO] closes immediately once written, closing the
 *   queue ends the pause early, and workflow handoffs and server go-away drains skip it. Must be
 *   finite and not negative; raising it gives the backend extra time before transport close, while
 *   lowering it reduces handover latency.
 */
data class LiveRunConfig
@JvmOverloads
constructor(
  val responseModalities: List<Modality> = emptyList(),
  val speechConfig: SpeechConfig? = null,
  val outputAudioTranscription: AudioTranscriptionConfig? = AudioTranscriptionConfig(),
  val inputAudioTranscription: AudioTranscriptionConfig? = AudioTranscriptionConfig(),
  val realtimeInputConfig: RealtimeInputConfig? = null,
  val explicitVadSignal: Boolean? = null,
  val translationConfig: TranslationConfig? = null,
  val enableAffectiveDialog: Boolean? = null,
  val proactivity: ProactivityConfig? = null,
  val sessionResumption: SessionResumptionConfig? = null,
  val contextWindowCompression: ContextWindowCompressionConfig? = null,
  val saveLiveBlob: Boolean = false,
  val avatarConfig: AvatarConfig? = null,
  val toolFinishTimeout: Duration = DEFAULT_TOOL_FINISH_TIMEOUT,
  val handoverDelay: Duration = DEFAULT_HANDOVER_DELAY,
) {
  init {
    require(toolFinishTimeout >= Duration.ZERO) { "toolFinishTimeout must not be negative." }
    require(handoverDelay.isFinite() && handoverDelay >= Duration.ZERO) {
      "handoverDelay must be finite and not negative, but was $handoverDelay."
    }
  }

  /** Returns [toolFinishTimeout] in whole milliseconds (its getter is mangled for Java). */
  fun toolFinishTimeoutMillis(): Long = toolFinishTimeout.inWholeMilliseconds

  /** Returns [handoverDelay] in whole milliseconds (its getter is mangled for Java). */
  fun handoverDelayMillis(): Long = handoverDelay.inWholeMilliseconds

  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .responseModalities(responseModalities)
      .speechConfig(speechConfig)
      .outputAudioTranscription(outputAudioTranscription)
      .inputAudioTranscription(inputAudioTranscription)
      .realtimeInputConfig(realtimeInputConfig)
      .explicitVadSignal(explicitVadSignal)
      .translationConfig(translationConfig)
      .enableAffectiveDialog(enableAffectiveDialog)
      .proactivity(proactivity)
      .sessionResumption(sessionResumption)
      .contextWindowCompression(contextWindowCompression)
      .saveLiveBlob(saveLiveBlob)
      .avatarConfig(avatarConfig)
      .toolFinishTimeout(toolFinishTimeout)
      .handoverDelay(handoverDelay)

  /**
   * Fluent builder for [LiveRunConfig], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var responseModalities: List<Modality> = emptyList()
    private var speechConfig: SpeechConfig? = null
    private var outputAudioTranscription: AudioTranscriptionConfig? = AudioTranscriptionConfig()
    private var inputAudioTranscription: AudioTranscriptionConfig? = AudioTranscriptionConfig()
    private var realtimeInputConfig: RealtimeInputConfig? = null
    private var explicitVadSignal: Boolean? = null
    private var translationConfig: TranslationConfig? = null
    private var enableAffectiveDialog: Boolean? = null
    private var proactivity: ProactivityConfig? = null
    private var sessionResumption: SessionResumptionConfig? = null
    private var contextWindowCompression: ContextWindowCompressionConfig? = null
    private var saveLiveBlob: Boolean = false
    private var avatarConfig: AvatarConfig? = null
    private var toolFinishTimeout: Duration = DEFAULT_TOOL_FINISH_TIMEOUT
    private var handoverDelay: Duration = DEFAULT_HANDOVER_DELAY

    fun responseModalities(responseModalities: List<Modality>): Builder = apply {
      this.responseModalities = responseModalities
    }

    fun speechConfig(speechConfig: SpeechConfig?): Builder = apply {
      this.speechConfig = speechConfig
    }

    fun outputAudioTranscription(outputAudioTranscription: AudioTranscriptionConfig?): Builder =
      apply {
        this.outputAudioTranscription = outputAudioTranscription
      }

    fun inputAudioTranscription(inputAudioTranscription: AudioTranscriptionConfig?): Builder =
      apply {
        this.inputAudioTranscription = inputAudioTranscription
      }

    fun realtimeInputConfig(realtimeInputConfig: RealtimeInputConfig?): Builder = apply {
      this.realtimeInputConfig = realtimeInputConfig
    }

    fun explicitVadSignal(explicitVadSignal: Boolean?): Builder = apply {
      this.explicitVadSignal = explicitVadSignal
    }

    fun translationConfig(translationConfig: TranslationConfig?): Builder = apply {
      this.translationConfig = translationConfig
    }

    fun enableAffectiveDialog(enableAffectiveDialog: Boolean?): Builder = apply {
      this.enableAffectiveDialog = enableAffectiveDialog
    }

    fun proactivity(proactivity: ProactivityConfig?): Builder = apply {
      this.proactivity = proactivity
    }

    fun sessionResumption(sessionResumption: SessionResumptionConfig?): Builder = apply {
      this.sessionResumption = sessionResumption
    }

    fun contextWindowCompression(
      contextWindowCompression: ContextWindowCompressionConfig?
    ): Builder = apply { this.contextWindowCompression = contextWindowCompression }

    fun saveLiveBlob(saveLiveBlob: Boolean): Builder = apply { this.saveLiveBlob = saveLiveBlob }

    fun avatarConfig(avatarConfig: AvatarConfig?): Builder = apply {
      this.avatarConfig = avatarConfig
    }

    // Lets toBuilder keep sub-millisecond precision that the millisecond setter would truncate.
    internal fun toolFinishTimeout(toolFinishTimeout: Duration): Builder = apply {
      this.toolFinishTimeout = toolFinishTimeout
    }

    /** Sets [LiveRunConfig.toolFinishTimeout] in milliseconds; `0` skips the wait. */
    fun toolFinishTimeoutMillis(toolFinishTimeoutMillis: Long): Builder = apply {
      this.toolFinishTimeout = toolFinishTimeoutMillis.milliseconds
    }

    // Lets toBuilder keep sub-millisecond precision that the millisecond setter would truncate.
    internal fun handoverDelay(handoverDelay: Duration): Builder = apply {
      this.handoverDelay = handoverDelay
    }

    /** Sets [LiveRunConfig.handoverDelay] in milliseconds; `0` closes immediately once written. */
    fun handoverDelayMillis(handoverDelayMillis: Long): Builder = apply {
      this.handoverDelay = handoverDelayMillis.milliseconds
    }

    fun build(): LiveRunConfig =
      LiveRunConfig(
        responseModalities = responseModalities,
        speechConfig = speechConfig,
        outputAudioTranscription = outputAudioTranscription,
        inputAudioTranscription = inputAudioTranscription,
        realtimeInputConfig = realtimeInputConfig,
        explicitVadSignal = explicitVadSignal,
        translationConfig = translationConfig,
        enableAffectiveDialog = enableAffectiveDialog,
        proactivity = proactivity,
        sessionResumption = sessionResumption,
        contextWindowCompression = contextWindowCompression,
        saveLiveBlob = saveLiveBlob,
        avatarConfig = avatarConfig,
        toolFinishTimeout = toolFinishTimeout,
        handoverDelay = handoverDelay,
      )
  }

  companion object {
    internal val DEFAULT_TOOL_FINISH_TIMEOUT: Duration = 10.seconds
    internal val DEFAULT_HANDOVER_DELAY: Duration = 100.milliseconds

    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
