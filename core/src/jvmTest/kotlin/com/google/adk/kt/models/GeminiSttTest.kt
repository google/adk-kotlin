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

import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.types.AudioTranscriptionConfig
import com.google.adk.kt.types.AutomaticActivityDetection
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.StartSensitivity
import com.google.adk.kt.types.toGenaiSdk
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.ClientException
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.ServerException
import com.google.genai.kotlin.types.ActivityEnd as GenAiActivityEnd
import com.google.genai.kotlin.types.ActivityStart as GenAiActivityStart
import com.google.genai.kotlin.types.Blob as GenAiBlob
import com.google.genai.kotlin.types.Content as GenAiContent
import com.google.genai.kotlin.types.FunctionResponse as GenAiFunctionResponse
import com.google.genai.kotlin.types.HttpOptions
import com.google.genai.kotlin.types.LiveConnectConfig as GenAiLiveConnectConfig
import com.google.genai.kotlin.types.LiveServerContent as GenAiLiveServerContent
import com.google.genai.kotlin.types.LiveServerGoAway as GenAiLiveServerGoAway
import com.google.genai.kotlin.types.LiveServerMessage as GenAiLiveServerMessage
import com.google.genai.kotlin.types.LiveServerSetupComplete as GenAiLiveServerSetupComplete
import com.google.genai.kotlin.types.Transcription as GenAiTranscription
import com.google.genai.kotlin.types.VoiceActivity as GenAiVoiceActivity
import com.google.genai.kotlin.types.VoiceActivityType as GenAiVoiceActivityType
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Covers [GeminiStt] with the Live API faked by sessions whose server messages each test scripts in
 * response to what the transform sends. Each audio frame is 10 ms of 16 kHz audio marked with its
 * index, so the frames a session got read back as indices.
 *
 * The Runner-level tests cover the plain end-to-end path through `CascadeLive` and
 * `InMemoryRunner`, so the other tests here focus on the stage's own behavior.
 */
class GeminiSttTest {

  private val live = FakeLive()

  private fun stt(
    audioTranscriptionConfig: AudioTranscriptionConfig? = null,
    activityDetection: AutomaticActivityDetection? = null,
    maxReplay: Duration = 10.seconds,
    flushTimeout: Duration = 5.seconds,
  ): GeminiStt =
    GeminiStt(
        Gemini(name = "stt-test", apiKey = "fake-key-for-test").apply {
          live = this@GeminiSttTest.live
        },
        audioTranscriptionConfig,
        activityDetection,
        maxReplay,
      )
      .apply {
        flushQuiet = 10.milliseconds
        this.flushTimeout = flushTimeout
      }

  private suspend fun GeminiStt.transcribeAll(audio: Flow<AudioChunk>): List<SttEvent> =
    withTimeout(10.seconds) { transcribe(audio).toList() }

  /** Transcribes [audio] when only what the sessions got matters. */
  private suspend fun GeminiStt.runOver(audio: Flow<AudioChunk>) {
    withTimeout(10.seconds) { transcribe(audio).collect {} }
  }

  @Test
  fun audio_reachesTheServerInOrder() =
    runBlocking<Unit> {
      stt().runOver(frames(3))

      assertThat(live.sessions[0].audio.take(3)).containsExactly(1, 2, 3).inOrder()
      assertThat(live.sessions[0].sent[0].audio?.mimeType).isEqualTo(MIME_TYPE_16K)
    }

  @Test
  fun segmentEnd_finalizesTheSpeechInProgress() =
    runBlocking<Unit> {
      stt().runOver(frames(1))

      val (streamEnd, silence) = live.sessions[0].sent.takeLast(2)
      assertThat(streamEnd.kind).isEqualTo("audio_stream_end")
      // The 500 ms silence duration plus a 200 ms margin, at 16 kHz.
      assertThat(silence.audio?.data?.size).isEqualTo(16000 * 700 / 1000 * 2)
      assertThat(silence.audio?.data?.all { it == 0.toByte() }).isTrue()
      assertThat(silence.audio?.mimeType).isEqualTo(MIME_TYPE_16K)
    }

  @Test
  fun segmentEnd_whenTheSdkRefusesAudioStreamEnd_isEndedBySilence() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session.audio == listOf(1)) session.reply(activity(START), interim("hi"))
        // As GenAI SDK versions that do not send audioStreamEnd to Vertex AI do.
        if (sent.kind == "audio_stream_end") throw IllegalArgumentException("not supported")
        if (sent.kind == "audio" && session.audio.last() == 0) {
          session.reply(final("Hi."), GENERATION_COMPLETE, activity(END))
        }
      }
      val stt = stt()

      val first = stt.transcribeAll(frames(1))
      val second = stt.transcribeAll(frames(1))

      for (events in listOf(first, second)) {
        assertThat(events.userTurns().map { it.text }).containsExactly("Hi.")
      }
      // Once refused, it is not sent again.
      assertThat(live.sessions[1].sent.map { it.kind }).doesNotContain("audio_stream_end")
    }

  @Test
  fun turn_endsAfterHalfASecondOfSilenceByDefault() =
    runBlocking<Unit> {
      stt().runOver(frames(1))

      val detection = live.configs[0].realtimeInputConfig?.automaticActivityDetection
      assertThat(detection?.silenceDurationMs).isEqualTo(500)
      assertThat(live.configs[0].responseModalities?.map { it.value }).containsExactly("TEXT")
      assertThat(live.models).containsExactly("stt-test")
    }

  @Test
  fun sessionSettings_areSentToTheServer() =
    runBlocking<Unit> {
      val detection =
        AutomaticActivityDetection(
          silenceDurationMs = 300,
          startOfSpeechSensitivity = StartSensitivity.START_SENSITIVITY_HIGH,
        )
      val transcription =
        AudioTranscriptionConfig(languageCodes = listOf("en-US"), customVocabulary = listOf("ADK"))

      stt(audioTranscriptionConfig = transcription, activityDetection = detection)
        .runOver(frames(1))

      assertThat(live.configs[0].realtimeInputConfig?.automaticActivityDetection)
        .isEqualTo(detection.toGenaiSdk())
      assertThat(live.configs[0].inputAudioTranscription).isEqualTo(transcription.toGenaiSdk())
    }

  @Test
  fun sessions_carryTheModelsRequestOptions() =
    runBlocking<Unit> {
      Client(apiKey = "fake-key-for-test").use { client ->
        val model =
          Gemini(
              client,
              "stt-test",
              requestHttpOptions = HttpOptions(headers = mapOf("x-stt-test" to "custom")),
            )
            .apply { live = this@GeminiSttTest.live }

        GeminiStt(model).apply { flushQuiet = 10.milliseconds }.runOver(frames(1))
      }

      val httpOptions = live.configs[0].httpOptions
      assertThat(httpOptions?.headers).containsEntry("x-stt-test", "custom")
      assertThat(httpOptions?.apiVersion).isEqualTo("v1beta")
    }

  @Test
  fun clientTurnDetection_bracketsEachSegment() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (sent.kind == "activity_start") session.reply(activity(START))
        if (sent.kind == "activity_end")
          session.reply(final("Hello."), GENERATION_COMPLETE, activity(END))
      }

      val events = stt(activityDetection = CLIENT_VAD).transcribeAll(frames(2))

      assertThat(live.sessions[0].sent.map { it.kind })
        .containsExactly("activity_start", "audio", "audio", "activity_end")
        .inOrder()
      assertThat(events).containsExactly(SttEvent.SpeechStarted, userTurn("Hello.")).inOrder()
    }

  @Test
  fun sessionError_failsTheTranscriptionWhileAudioIsAwaited() =
    runBlocking<Unit> {
      live.script = { session, _ -> session.reply(IllegalStateException("session failed")) }

      val error =
        assertFailsWith<IllegalStateException> { stt().runOver(frames(1, endless = true)) }

      assertThat(error).hasMessageThat().isEqualTo("session failed")
      assertThat(live.sessions).hasSize(1)
    }

  @Test
  fun goAway_replacesTheSessionRightAway() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("what is"))
          if (session === live.sessions[0]) session.reply(GO_AWAY)
        }
        if (sent.kind == "audio_stream_end")
          session.reply(final("What is the weather?"), GENERATION_COMPLETE)
      }

      val events = stt().transcribeAll(frames(6))

      val (first, second) = live.sessions
      assertThat(first.audio.size).isLessThan(6)
      assertThat(second.audio.take(6)).containsExactly(1, 2, 3, 4, 5, 6).inOrder()
      assertThat(events.count { it == SttEvent.SpeechStarted }).isEqualTo(1)
      assertThat(events.userTurns()).containsExactly(userTurn("What is the weather?"))
    }

  @Test
  fun oldSession_isReplacedBetweenUtterances() =
    runBlocking<Unit> {
      val stt = stt().apply { sessionRotation = Duration.ZERO }

      stt.runOver(frames(3))

      // Nobody speaks, so the session is replaced right after its first frame.
      assertThat(live.sessions[0].audio.filter { it > 0 }).containsExactly(1)
      assertThat(live.sessions.size).isAtLeast(2)
    }

  @Test
  fun oldSession_isNotReplacedMidUtterance() =
    runBlocking<Unit> {
      // The user is already speaking when the first frame is sent.
      live.onOpen = { session -> session.reply(activity(START)) }
      live.script = { session, sent ->
        if (sent.kind == "audio_stream_end") session.reply(final("Hi."), GENERATION_COMPLETE)
      }
      val stt = stt().apply { sessionRotation = Duration.ZERO }

      stt.runOver(frames(3))

      assertThat(live.sessions).hasSize(1)
      assertThat(live.sessions[0].audio.take(3)).containsExactly(1, 2, 3).inOrder()
    }

  @Test
  fun clientTurnDetection_isNotReplacedByAge() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (sent.kind == "activity_end")
          session.reply(final("Hello."), GENERATION_COMPLETE, activity(END))
      }
      val stt = stt(activityDetection = CLIENT_VAD).apply { sessionRotation = Duration.ZERO }

      stt.runOver(frames(3))

      assertThat(live.sessions).hasSize(1)
      assertThat(live.sessions[0].sent.map { it.kind })
        .containsExactly("activity_start", "audio", "audio", "audio", "activity_end")
        .inOrder()
    }

  @Test
  fun pcmSampleRate_isTheFirstValidRateParameter() {
    fun rateOf(mimeType: String?) = Blob(mimeType = mimeType, data = ByteArray(0)).pcmSampleRate()

    assertThat(rateOf("audio/pcm;rate=24000")).isEqualTo(24000)
    assertThat(rateOf("audio/L16; RATE = 16000; channels=1")).isEqualTo(16000)
    assertThat(rateOf("audio/pcm;rate=fast;rate=0;rate=8000;rate=16000")).isEqualTo(8000)
    assertThat(rateOf("audio/pcm")).isNull()
    assertThat(rateOf(null)).isNull()
  }

  @Test
  fun replacingSession_getsTheAudioSinceTheLastFinal() =
    runBlocking<Unit> {
      // Session 1 finalizes at frame 70 and gets GoAway at frame 80.
      live.script = { session, _ ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1) session.reply(activity(START))
          if (session.audio.size == 70)
            session.reply(final("Hi."), GENERATION_COMPLETE, activity(END))
          if (session.audio.size == 80) session.reply(GO_AWAY)
        }
      }

      stt().runOver(frames(100))

      val (first, second) = live.sessions
      // 500 ms before the final transcript, so from frame 21, then every later frame.
      val handedOver = first.audio.size - 20
      assertThat(second.audio.take(handedOver)).isEqualTo(first.audio.drop(20))
      assertThat(second.audio[handedOver]).isEqualTo(first.audio.size + 1)
    }

  @Test
  fun shortSilence_keepsLessAudioAfterAFinal() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session === live.sessions[0]) {
          if (session.audio.size in setOf(1, 80)) session.reply(activity(START))
          if (session.audio.size == 70) session.reply(final("First."))
          if (session.audio.size == 90) session.reply(DROP)
        } else if (sent.kind == "audio_stream_end") {
          session.reply(final("Second."), GENERATION_COMPLETE)
        }
      }

      stt(activityDetection = AutomaticActivityDetection(silenceDurationMs = 200))
        .runOver(frames(95))

      // 200 ms before the final transcript, so none of the finalized speech is sent again.
      assertThat(live.sessions[1].audio[0]).isEqualTo(51)
    }

  @Test
  fun droppedSession_isReopenedWithTheUnfinishedUtterance() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        val first = session === live.sessions[0]
        if (session.audio.size == 1 && sent.kind == "audio") {
          if (first) session.reply(activity(START), interim("what is"), interim("what is "))
          else session.reply(activity(START), interim("what is the"))
        }
        if (first && session.audio.size == 3) session.reply(DROP)
        if (!first && sent.kind == "audio_stream_end") {
          session.reply(final(" What is the weather? "), GENERATION_COMPLETE)
        }
      }

      val events = stt().transcribeAll(frames(5))

      assertThat(live.sessions).hasSize(2)
      assertThat(live.sessions[1].audio.take(5)).containsExactly(1, 2, 3, 4, 5).inOrder()
      // The reopened session hears the speech start again, but it is one utterance.
      assertThat(events.count { it == SttEvent.SpeechStarted }).isEqualTo(1)
      assertThat(events.first()).isEqualTo(SttEvent.SpeechStarted)
      // Each interim is the full hypothesis so far; server repeats produce no duplicate.
      assertThat(events.filterIsInstance<SttEvent.Transcript>().filter { it.partial })
        .containsExactly(
          SttEvent.Transcript("what is", partial = true),
          SttEvent.Transcript("what is the", partial = true),
        )
        .inOrder()
      assertThat(events.userTurns()).containsExactly(userTurn("What is the weather?"))
    }

  @Test
  fun unfinishedInterimAtTheActivityEnd_keepsTheUtterancePendingUntilItsFinal() = runTest {
    // The server ends the activity before the final transcript, which arrives after a quiet period.
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("hi"), activity(END))
      }
      if (sent.kind == "audio_stream_end") {
        launch {
          delay(1.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events = stt().transcribeAll(frames(2))

    assertThat(events.userTurns()).containsExactly(userTurn("Hi."))
  }

  @Test
  fun interimWithoutAnActivityStart_startsTheSpeech() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session.audio.size == 1 && sent.kind == "audio") session.reply(interim("what is"))
        if (sent.kind == "audio_stream_end") {
          session.reply(final("What is it?"), GENERATION_COMPLETE)
        }
      }

      val events = stt().transcribeAll(frames(2))

      assertThat(events)
        .containsExactly(
          SttEvent.SpeechStarted,
          SttEvent.Transcript("what is", partial = true),
          userTurn("What is it?"),
        )
        .inOrder()
    }

  @Test
  fun interimThatTheServerFinishesWithoutAFinal_endsWithAnEmptyFinal() =
    runBlocking<Unit> {
      // With server turn detection, the server drops the utterance without a final transcript.
      live.script = { session, sent ->
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("uh"), GENERATION_COMPLETE)
        }
      }

      // The audio stream stays open, so only generationComplete can end the hypothesis.
      val events =
        withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

      assertThat(events)
        .containsExactly(
          SttEvent.SpeechStarted,
          SttEvent.Transcript("uh", partial = true),
          SttEvent.Transcript("", partial = false),
        )
        .inOrder()
    }

  @Test
  fun interimThatAReopenedSessionFinishesWithoutAFinal_endsWithAnEmptyFinal() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1 && sent.kind == "audio") {
            session.reply(activity(START), interim("uh"))
          }
          if (session.audio.size == 2 && sent.kind == "audio") session.reply(DROP)
        } else if (session.audio.size == 1 && sent.kind == "audio") {
          // The reopened session drops the replayed utterance with no interim or final transcript.
          session.reply(GENERATION_COMPLETE)
        }
      }

      val events =
        withTimeout(10.seconds) { stt().transcribe(frames(2, endless = true)).take(3).toList() }

      assertThat(live.sessions).hasSize(2)
      assertThat(events)
        .containsExactly(
          SttEvent.SpeechStarted,
          SttEvent.Transcript("uh", partial = true),
          SttEvent.Transcript("", partial = false),
        )
        .inOrder()
    }

  @Test
  fun interimThatTheServerEndsWithAnActivityEnd_endsWithAnEmptyFinalAfterAQuietPeriod() = runTest {
    // The server drops the utterance: it ends the activity with no final or generationComplete.
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("sag"), activity(END))
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("sag", partial = true),
        SttEvent.Transcript("", partial = false),
      )
      .inOrder()
    // The stage waits exactly emptyFinalDelay (100 ms) in case a final still arrives.
    assertThat(testScheduler.currentTime).isEqualTo(100)
  }

  @Test
  fun finalAfterTheEmptyFinalDelay_stillFollowsTheEmptyFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("hi"), activity(END))
        // Slower than any final seen live; live finals arrived with the activity end.
        launch {
          delay(3.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(4).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        SttEvent.Transcript("", partial = false),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun finalWithinTheEmptyFinalDelay_endsWithoutAnEmptyFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("hi"), activity(END))
        launch {
          delay(50.milliseconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }
    val audio = flow {
      emit(chunk(1))
      // Keeps the segment open past the delay, so only the final can stop the empty final.
      delay(5.seconds)
    }

    val events = stt().transcribeAll(audio)

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun generationCompleteAfterTheEmptyFinal_sendsNoSecondEmptyFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("uh"), activity(END))
        launch {
          delay(3.seconds)
          session.reply(GENERATION_COMPLETE)
          session.reply(activity(START), interim("hi"), final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(6).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("uh", partial = true),
        SttEvent.Transcript("", partial = false),
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun activityEndInAReplacementSession_endsWithAnEmptyFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        if (session === live.sessions[0]) {
          session.reply(DROP)
        } else {
          session.reply(activity(START), interim("hi"), activity(END))
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

    assertThat(live.sessions).hasSize(2)
    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        SttEvent.Transcript("", partial = false),
      )
      .inOrder()
  }

  @Test
  fun activityEndFollowedByMoreSpeech_endsWithoutAnEmptyFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        // Speech continues right after the activity end, and its final arrives later.
        session.reply(activity(START), interim("sag"), activity(END), interim("sag ich"))
        launch {
          delay(3.seconds)
          session.reply(final("Sag ich."), GENERATION_COMPLETE)
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(5).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("sag", partial = true),
        SttEvent.SpeechStarted,
        SttEvent.Transcript("sag ich", partial = true),
        userTurn("Sag ich."),
      )
      .inOrder()
  }

  @Test
  fun activityEndThenADroppedSession_waitsForTheReopenedSessionsFinal() = runTest {
    // Reopening takes longer than the stage's emptyFinalDelay, as a real handshake can.
    live.openDelay = { index -> if (index == 1) 3.seconds else Duration.ZERO }
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"), activity(END), DROP)
        }
      } else if (session.audio.size == 1 && sent.kind == "audio") {
        launch {
          delay(1.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun activityEndThenGoAway_waitsForTheReopenedSessionsFinal() = runTest {
    live.openDelay = { index -> if (index == 1) 3.seconds else Duration.ZERO }
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"), activity(END), GO_AWAY)
        }
      } else if (session.audio.size == 1 && sent.kind == "audio") {
        launch {
          delay(1.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun goAwayWhileNoAudioArrives_opensTheReplacementSessionAtOnce() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        if (session === live.sessions[0]) {
          session.reply(activity(START), interim("hi"), activity(END), GO_AWAY)
        } else {
          // The replacement session hears the utterance again and drops it too.
          session.reply(activity(START), activity(END))
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

    assertThat(live.sessions).hasSize(2)
    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        SttEvent.Transcript("", partial = false),
      )
      .inOrder()
    // The replacement opens at once, so its empty final arrives after only emptyFinalDelay.
    assertThat(testScheduler.currentTime).isEqualTo(100)
  }

  @Test
  fun activityEndThenGoAwayAndAPauseInTheAudio_waitsForTheReopenedSessionsFinal() = runTest {
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"), activity(END), GO_AWAY)
        }
      } else if (sent.audio?.data?.let(::frameIndex) == 2) {
        session.reply(final("Hi."), GENERATION_COMPLETE)
      }
    }
    val audio = flow {
      emit(chunk(1))
      // Exceeds the stage's emptyFinalDelay; GoAway, not this frame, replaces the session.
      delay(3.seconds)
      emit(chunk(2))
      awaitCancellation()
    }

    val events = withTimeout(10.seconds) { stt().transcribe(audio).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
    // The read that GoAway interrupted delivers the next frame to the replacement session.
    assertThat(live.sessions[1].audio.take(2)).containsExactly(1, 2).inOrder()
  }

  @Test
  fun goAwayBeforeTheNextRead_sendsNoMoreFramesToThatSession() = runTest {
    live.openDelay = { index -> if (index == 1) 1.seconds else Duration.ZERO }
    // Send GoAway to the second session at setup, after frame 2 is already read.
    live.onOpen = { session -> if (live.sessions.size == 2) session.reply(GO_AWAY) }
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"), activity(END), GO_AWAY)
        }
      } else if (
        session === live.sessions.getOrNull(2) && sent.audio?.data?.let(::frameIndex) == 2
      ) {
        session.reply(final("Hi."), GENERATION_COMPLETE)
      }
    }
    val audio = flow {
      emit(chunk(1))
      delay(500.milliseconds)
      emit(chunk(2))
      awaitCancellation()
    }

    val events = withTimeout(10.seconds) { stt().transcribe(audio).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
    assertThat(live.sessions[1].audio).containsExactly(1)
    assertThat(live.sessions[2].audio.take(2)).containsExactly(1, 2).inOrder()
  }

  @Test
  fun activityEndThenGoAwayDuringASlowSend_waitsForTheReopenedSessionsFinal() = runTest {
    live.onOpen = { session ->
      // Sending the second frame outlasts the stage's emptyFinalDelay, so no read is waiting.
      if (live.sessions.size == 1) {
        session.sendHold = { if (session.audio.size == 2) 3.seconds else Duration.ZERO }
      }
    }
    live.script = { session, sent ->
      if (session === live.sessions[0] && sent.kind == "audio") {
        if (session.audio.size == 1) session.reply(activity(START), interim("hi"))
        if (session.audio.size == 2) session.reply(activity(END), GO_AWAY)
      } else if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(final("Hi."), GENERATION_COMPLETE)
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(2, endless = true)).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun activityEndThenAGoAwayWhileReceivingStopsSlowly_waitsForTheReopenedSessionsFinal() = runTest {
    // Receiving does not stop until after the stage's emptyFinalDelay.
    live.onOpen = { session -> if (live.sessions.size == 1) session.stopDelay = 3.seconds }
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"), activity(END), GO_AWAY)
        }
      } else if (session.audio.size == 1 && sent.kind == "audio") {
        launch {
          delay(1.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }
    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(1, endless = true)).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun activityEndThenASendOnAClosedSession_waitsForTheReopenedSessionsFinal() = runTest {
    // Receiving does not stop until after the stage's emptyFinalDelay would have elapsed.
    live.onOpen = { session -> if (live.sessions.size == 1) session.stopDelay = 3.seconds }
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"), activity(END))
        }
        // The send fails immediately, and the receiver drains before the session is replaced.
        if (session.audio.size == 2) throw ClosedSendChannelException("closed")
      } else if (session.audio.size == 1 && sent.kind == "audio") {
        launch {
          delay(1.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val audio = flow {
      emit(chunk(1))
      // The send fails after the wait for a final starts and before it ends.
      delay(5.milliseconds)
      emit(chunk(2))
      awaitCancellation()
    }

    val events = withTimeout(10.seconds) { stt().transcribe(audio).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun activityEndReadWhileAFailedSessionDrains_waitsForTheReopenedSessionsFinal() = runTest {
    live.onOpen = { session -> if (live.sessions.size == 1) session.stopDelay = 3.seconds }
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("hi"))
        }
        if (session.audio.size == 2) {
          // The receiver reads this activity end only while the failed session drains.
          session.reply(activity(END))
          throw ClosedSendChannelException("closed")
        }
      } else if (session.audio.size == 1 && sent.kind == "audio") {
        launch {
          delay(1.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events =
      withTimeout(10.seconds) { stt().transcribe(frames(2, endless = true)).take(3).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun interimAfterAnActivityEndDroppedIt_isEmittedAgainWhenRepeated() = runTest {
    live.script = { session, sent ->
      if (sent.kind == "audio") {
        when (session.audio.size) {
          1 -> session.reply(activity(START), interim("uh"), activity(END))
          2 -> session.reply(activity(START), interim("uh"), final("Uh."), GENERATION_COMPLETE)
        }
      }
    }
    val audio = flow {
      emit(chunk(1))
      // Exceeds the stage's emptyFinalDelay so the first utterance ends with an empty final.
      delay(3.seconds)
      emit(chunk(2))
      awaitCancellation()
    }

    val events = withTimeout(10.seconds) { stt().transcribe(audio).take(6).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("uh", partial = true),
        SttEvent.Transcript("", partial = false),
        SttEvent.SpeechStarted,
        SttEvent.Transcript("uh", partial = true),
        userTurn("Uh."),
      )
      .inOrder()
  }

  @Test
  fun segmentEndAfterAnActivityEndDroppedTheUtterance_endsWithAnEmptyFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("uh"), activity(END))
      }
    }
    val audio = flow {
      emit(chunk(1))
      delay(50.milliseconds)
    }

    val events = stt().transcribeAll(audio)

    // The segment ends before the empty-final delay; flush closes the hypothesis instead.
    assertThat(events.userTurns()).containsExactly(userTurn(""))
    // The interim keeps the utterance pending, so flush waits out `flushTimeout`.
    assertThat(testScheduler.currentTime).isAtLeast(5_000)
  }

  @Test
  fun clientDetectedSegmentEndingWithoutAFinal_endsWithAnEmptyFinal() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (sent.kind == "audio" && session.audio.size == 1) session.reply(interim("hi"))
        // The server ends the activity but drops the utterance.
        if (sent.kind == "activity_end") session.reply(activity(END))
      }

      val events = stt(activityDetection = CLIENT_VAD).transcribeAll(frames(2))

      assertThat(events)
        .containsExactly(
          SttEvent.SpeechStarted,
          SttEvent.Transcript("hi", partial = true),
          SttEvent.Transcript("", partial = false),
        )
        .inOrder()
    }

  @Test
  fun replacementAfterTheEmptyFinal_replaysTheDroppedUtterance() = runTest {
    live.script = { session, sent ->
      if (session === live.sessions[0] && sent.kind == "audio") {
        if (session.audio.size == 1) session.reply(activity(START), interim("uh"))
        // 800 ms of speech exceeds the audio kept before a final.
        if (session.audio.size == 80) session.reply(activity(END))
        if (session.audio.size == 81) session.reply(DROP)
      }
    }
    val audio = flow {
      for (index in 1..80) {
        yield()
        emit(chunk(index))
      }
      // Exceeds the stage's emptyFinalDelay so the utterance ends with an empty final first.
      delay(3.seconds)
      emit(chunk(81))
      waitUntil { live.sessions.size == 2 }
    }

    val events = stt().transcribeAll(audio)

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("uh", partial = true),
        SttEvent.Transcript("", partial = false),
      )
      .inOrder()
    // The empty final keeps the utterance pending, so the new session hears all of it.
    assertThat(live.sessions[1].audio.take(81)).isEqualTo((1..81).toList())
  }

  @Test
  fun replacementAfterTheEmptyFinal_reportsTheNextSpeechStart() = runTest {
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("uh"), activity(END))
        }
        if (session.audio.size == 2 && sent.kind == "audio") session.reply(DROP)
      } else if (sent.audio?.data?.let(::frameIndex) == 3) {
        session.reply(activity(START), interim("hi"), final("Hi."), GENERATION_COMPLETE)
      }
    }
    val audio = flow {
      emit(chunk(1))
      // Exceeds the stage's emptyFinalDelay so the first utterance ends with an empty final.
      delay(3.seconds)
      emit(chunk(2))
      waitUntil { live.sessions.size == 2 }
      emit(chunk(3))
      awaitCancellation()
    }

    val events = withTimeout(10.seconds) { stt().transcribe(audio).take(6).toList() }

    assertThat(events)
      .containsExactly(
        SttEvent.SpeechStarted,
        SttEvent.Transcript("uh", partial = true),
        SttEvent.Transcript("", partial = false),
        SttEvent.SpeechStarted,
        SttEvent.Transcript("hi", partial = true),
        userTurn("Hi."),
      )
      .inOrder()
  }

  @Test
  fun activityEndWhileTheSegmentEnds_waitsForTheLateFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("hi"))
      }
      if (sent.kind == "audio_stream_end") {
        // The client ended the segment, so this activity end leaves the utterance open.
        session.reply(activity(END))
        launch {
          delay(3.seconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }

    val events = stt().transcribeAll(frames(2))

    assertThat(events.userTurns()).containsExactly(userTurn("Hi."))
  }

  @Test
  fun activityEndJustBeforeTheSegmentEnds_waitsForTheLateFinal() = runTest {
    live.script = { session, sent ->
      if (session.audio.size == 1 && sent.kind == "audio") {
        session.reply(activity(START), interim("hi"), activity(END))
      }
      if (sent.kind == "audio_stream_end") {
        // The final arrives more than the stage's emptyFinalDelay after the activity end.
        launch {
          delay(150.milliseconds)
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
    }
    val audio = flow {
      emit(chunk(1))
      // The segment ends before the stage's emptyFinalDelay elapses.
      delay(50.milliseconds)
    }

    val events = stt().transcribeAll(audio)

    assertThat(events.userTurns()).containsExactly(userTurn("Hi."))
  }

  @Test
  fun finishedUtterance_endsWithoutAnEmptyFinal() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session.audio.size == 1 && sent.kind == "audio") {
          session.reply(activity(START), interim("what is"))
        }
        if (session.audio.size == 2 && sent.kind == "audio") {
          session.reply(final("What is it?"), GENERATION_COMPLETE, activity(END))
        }
      }

      val events = stt().transcribeAll(frames(2))

      assertThat(events)
        .containsExactly(
          SttEvent.SpeechStarted,
          SttEvent.Transcript("what is", partial = true),
          userTurn("What is it?"),
        )
        .inOrder()
    }

  @Test
  fun sessionsThatKeepDropping_failTheTranscription() =
    runBlocking<Unit> {
      val raised = mutableListOf<Exception>()
      live.script = { session, _ ->
        if (session.audio.size == 1) {
          raised += GenAiApiException(1011, "ConnectionClosed", "internal error")
          session.reply(raised.last())
        }
      }

      val error = assertFailsWith<GenAiApiException> { stt().runOver(frames(1, endless = true)) }

      assertThat(error).isSameInstanceAs(raised.last())
      // The first session and two reopened ones.
      assertThat(live.sessions).hasSize(3)
    }

  @Test
  fun cleanlyClosedSession_isReopened() =
    runBlocking<Unit> {
      // The SDK ends receive() without an error on a normal close, which is a drop here.
      live.script = { session, sent ->
        if (session === live.sessions[0] && session.audio.size == 1) session.closeFromServer()
        if (session !== live.sessions[0] && sent.kind == "audio_stream_end") {
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }

      val events = stt().transcribeAll(frames(3))

      assertThat(live.sessions).hasSize(2)
      assertThat(events).contains(userTurn("Hi."))
    }

  @Test
  fun sessionDroppedWhileFinalizing_isReopened() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1 && sent.kind == "audio") {
            session.reply(activity(START), interim("what is"))
          }
          if (sent.kind == "audio_stream_end") session.reply(DROP)
        } else if (sent.kind == "audio_stream_end") {
          session.reply(final("What is the weather?"), GENERATION_COMPLETE)
        }
      }

      val events = stt().transcribeAll(frames(2))

      assertThat(live.sessions[1].audio.take(2)).containsExactly(1, 2).inOrder()
      assertThat(events.userTurns()).containsExactly(userTurn("What is the weather?"))
    }

  @Test
  fun reopenedSession_skipsAnUtteranceAlreadyFinalized() =
    runBlocking<Unit> {
      checkReopenedSessionSkipsFinalizedSpeech(
        finalization = listOf(final("First.")),
        expectedTurns = listOf("First.", "Second."),
      )
    }

  @Test
  fun reopenedSession_skipsAnUtteranceWithNoWords() =
    runBlocking<Unit> {
      checkReopenedSessionSkipsFinalizedSpeech(
        finalization = listOf(GENERATION_COMPLETE),
        expectedTurns = listOf("Second."),
      )
    }

  /**
   * The first session finalizes an utterance at frame 70, hears new speech at frame 80 and drops at
   * frame 90; the reopened session starts 500 ms before the end of the finalized utterance.
   */
  private suspend fun checkReopenedSessionSkipsFinalizedSpeech(
    finalization: List<GenAiLiveServerMessage>,
    expectedTurns: List<String>,
  ) {
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size in setOf(1, 80)) session.reply(activity(START))
        if (session.audio.size == 70) session.reply(*finalization.toTypedArray())
        if (session.audio.size == 90) session.reply(DROP)
      } else if (sent.kind == "audio" && session.audio.size == 1) {
        // The replayed audio holds speech, so the flush waits for its final.
        session.reply(activity(START))
      } else if (sent.kind == "audio_stream_end") {
        session.reply(final("Second."), GENERATION_COMPLETE)
      }
    }

    val events = stt().transcribeAll(frames(95))

    val second = live.sessions[1]
    assertThat(second.audio[0]).isEqualTo(21)
    assertThat(second.audio).contains(90)
    assertThat(events.userTurns().map { it.text })
      .containsExactlyElementsIn(expectedTurns)
      .inOrder()
  }

  @Test
  fun dropWhileWaitingForAudio_keepsTheSegmentOpen() =
    runBlocking<Unit> {
      live.script = { session, _ ->
        if (session === live.sessions[0] && session.audio.size == 1) session.reply(DROP)
      }
      val audio = flow {
        emit(chunk(1))
        // Frame 2 arrives only once the session is reopened.
        while (live.sessions.size < 2) yield()
        emit(chunk(2))
        emit(chunk(3))
      }

      stt().runOver(audio)

      assertThat(live.sessions).hasSize(2)
      val second = live.sessions[1]
      assertThat(second.audio.take(3)).containsExactly(1, 2, 3).inOrder()
      assertThat(second.sent.count { it.kind == "audio_stream_end" }).isEqualTo(1)
    }

  @Test
  fun stoppingTheTranscription_stopsReadingTheAudio() =
    runBlocking<Unit> {
      val stopped = CompletableDeferred<Unit>()
      val audio = flow {
        try {
          emit(chunk(1))
          awaitCancellation()
        } finally {
          stopped.complete(Unit)
        }
      }

      val reading = launch { stt().transcribe(audio).collect {} }
      waitUntil { live.sessions.isNotEmpty() && live.sessions[0].audio.isNotEmpty() }
      reading.cancel()
      reading.join()

      assertThat(stopped.isCompleted).isTrue()
    }

  @Test
  fun clientTurnDetection_newSessionAfterADropStartsTheActivityFirst() =
    runBlocking<Unit> { checkClientTurnDetectionNewSession(DROP) }

  @Test
  fun clientTurnDetection_newSessionAfterGoAwayStartsTheActivityFirst() =
    runBlocking<Unit> { checkClientTurnDetectionNewSession(GO_AWAY) }

  /**
   * The first session drops, or sends GoAway, after frame 2; the new one gets the whole segment.
   */
  private suspend fun checkClientTurnDetectionNewSession(trigger: Any) {
    live.script = { session, sent ->
      if (session === live.sessions[0]) {
        if (session.audio.size == 2 && sent.kind == "audio") session.reply(trigger)
      } else if (sent.kind == "activity_end") {
        session.reply(final("Hello."), GENERATION_COMPLETE, activity(END))
      }
    }

    val events = stt(activityDetection = CLIENT_VAD).transcribeAll(frames(4))

    val (first, second) = live.sessions
    assertThat(first.sent.map { it.kind }).doesNotContain("activity_end")
    assertThat(second.sent.first().kind).isEqualTo("activity_start")
    assertThat(second.audio.take(4)).containsExactly(1, 2, 3, 4).inOrder()
    assertThat(second.sent.last().kind).isEqualTo("activity_end")
    assertThat(events).contains(userTurn("Hello."))
  }

  @Test
  fun finalArrivingAfterAQuietSpell_isStillReported() =
    runBlocking<Unit> {
      // The final comes 50 ms after stream end, past the 10 ms quiet spell, but speech is pending.
      live.script = { session, sent ->
        if (session.audio.size == 1 && sent.kind == "audio") session.reply(activity(START))
        if (sent.kind == "audio_stream_end") {
          launch {
            delay(50.milliseconds)
            session.reply(final("Hi."), GENERATION_COMPLETE)
          }
        }
      }

      val events = stt().transcribeAll(frames(2))

      assertThat(events).contains(userTurn("Hi."))
    }

  @Test
  fun sendCancelledByTheTransport_reopensTheSession() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session === live.sessions[0] && session.audio.size == 2) {
          throw CancellationException("outgoing channel cancelled")
        }
        if (session !== live.sessions[0] && sent.kind == "audio_stream_end") {
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }

      val events = stt().transcribeAll(frames(3))

      assertThat(live.sessions).hasSize(2)
      assertThat(events).contains(userTurn("Hi."))
    }

  @Test
  fun receiveCancelledByTheTransportWhileFinalizing_reopensTheSession() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1 && sent.kind == "audio") session.reply(activity(START))
          if (sent.kind == "audio_stream_end")
            session.reply(CancellationException("socket job cancelled"))
        } else if (sent.kind == "audio_stream_end") {
          session.reply(final("What is the weather?"), GENERATION_COMPLETE)
        }
      }

      val events = stt().transcribeAll(frames(2))

      assertThat(live.sessions).hasSize(2)
      assertThat(events).contains(userTurn("What is the weather?"))
    }

  @Test
  fun transportCancellationsThatKeepComing_failTheTranscription() =
    runBlocking<Unit> {
      live.script = { session, _ ->
        if (session.audio.size == 1) throw CancellationException("outgoing channel cancelled")
      }

      // Fails, rather than ending as if the collector had been cancelled.
      val error =
        assertFailsWith<SessionClosedException> { stt().runOver(frames(1, endless = true)) }

      assertThat(error).isInstanceOf(IllegalStateException::class.java)
      assertThat(error.cause).isNotNull()
      assertThat(live.sessions).hasSize(3)
    }

  @Test
  fun failureToCloseASession_masksNeitherItsErrorNorItsResult() =
    runBlocking<Unit> {
      val refusal = GenAiApiException(1008, "ConnectionClosed", "policy violation")
      live.onOpen = { session -> session.closeFails = true }
      live.script = { session, _ -> if (session.audio.size == 1) session.reply(refusal) }

      val error = assertFailsWith<GenAiApiException> { stt().runOver(frames(1, endless = true)) }

      assertThat(error).isSameInstanceAs(refusal)
      assertThat(live.sessions).hasSize(1)
    }

  @Test
  fun unlimitedMaxReplay_keepsTheUnfinishedSpeech() =
    runBlocking<Unit> {
      // An unlimited replay of 48 kHz audio overflows an Int byte count.
      live.script = { session, _ ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1) session.reply(activity(START))
          if (session.audio.size == 50) session.reply(DROP)
        }
      }

      stt(maxReplay = Duration.INFINITE).runOver(frames(55, mimeType = "audio/pcm;rate=48000"))

      val (first, second) = live.sessions
      assertThat(second.audio.take(first.audio.size)).isEqualTo(first.audio)
    }

  @Test
  fun maxReplay_limitsTheSpeechSentAgain() =
    runBlocking<Unit> {
      live.script = { session, _ ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1) session.reply(activity(START))
          if (session.audio.size == 50) session.reply(DROP)
        }
      }

      stt(maxReplay = 200.milliseconds).runOver(frames(55))

      val (first, second) = live.sessions
      // Each frame is 10 ms.
      assertThat(second.audio.take(20)).isEqualTo(first.audio.takeLast(20))
      assertThat(second.audio[20]).isEqualTo(first.audio.size + 1)
    }

  @Test
  fun negativeMaxReplay_isRejected() {
    val error = assertFailsWith<IllegalArgumentException> { stt(maxReplay = (-1).milliseconds) }

    assertThat(error).hasMessageThat().contains("maxReplay")
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_passesEveryParameter() =
    runBlocking<Unit> {
      val transcription = AudioTranscriptionConfig(languageCodes = listOf("en-US"))
      val detection = AutomaticActivityDetection(silenceDurationMs = 300)
      val model =
        Gemini(name = "stt-test", apiKey = "fake-key-for-test").apply {
          live = this@GeminiSttTest.live
        }

      GeminiStt.builder()
        .model(model)
        .audioTranscriptionConfig(transcription)
        .activityDetection(detection)
        .build()
        .apply { flushQuiet = 10.milliseconds }
        .runOver(frames(1))

      assertThat(live.configs[0].inputAudioTranscription).isEqualTo(transcription.toGenaiSdk())
      assertThat(live.configs[0].realtimeInputConfig?.automaticActivityDetection)
        .isEqualTo(detection.toGenaiSdk())
      // The constructor's check sees the replay limit the builder was given, either way.
      val error =
        assertFailsWith<IllegalArgumentException> {
          GeminiStt.builder().model(model).maxReplayMillis(-1).build()
        }
      assertThat(error).hasMessageThat().contains("-1ms")
      val durationError =
        assertFailsWith<IllegalArgumentException> {
          GeminiStt.builder().model(model).maxReplay((-2).seconds).build()
        }
      assertThat(durationError).hasMessageThat().contains("-2s")
    }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_withoutAModel_throwsIllegalStateException() {
    assertFailsWith<IllegalStateException> { GeminiStt.builder().build() }
  }

  @Test
  fun reopenedSessionThatHearsNoSpeech_endsPromptly() =
    runBlocking<Unit> {
      live.script = { session, _ ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1) session.reply(activity(START))
          if (session.audio.size == 3) session.reply(DROP)
        }
      }
      // Longer than runOver's timeout, so waiting for it fails the test.
      val stt = stt(flushTimeout = 1.minutes)

      // Speech the old session heard is not left pending on the new one until the flush times out.
      stt.runOver(frames(5))

      assertThat(live.sessions).hasSize(2)
    }

  @Test
  fun reopenedSession_getsAtMostTenSecondsAgain() =
    runBlocking<Unit> {
      live.script = { session, _ ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1) session.reply(activity(START))
          if (session.audio.size == 1100) session.reply(DROP)
        }
      }

      stt().runOver(frames(1105))

      val (first, second) = live.sessions
      assertThat(first.audio.size).isAtLeast(1100)
      // Each frame is 10 ms.
      assertThat(second.audio.take(1000)).isEqualTo(first.audio.takeLast(1000))
    }

  @Test
  fun failureToOpenAReopenedSession_countsAsADrop() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (session === live.sessions[0] && session.audio.size == 1) {
          session.reply(DROP)
        } else if (sent.kind == "audio_stream_end") {
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
      live.connectErrors += listOf(null, DROP)

      val events = stt().transcribeAll(frames(3))

      assertThat(events).contains(userTurn("Hi."))
      assertThat(live.connectAttempts).isEqualTo(3)
    }

  @Test
  fun nonTransientFailureToOpen_isNotRetried() =
    runBlocking<Unit> {
      live.connectErrors += ClientException(403, "PERMISSION_DENIED", "denied")

      assertFailsWith<ClientException> { stt().runOver(frames(1)) }

      assertThat(live.connectAttempts).isEqualTo(1)
    }

  @Test
  fun transientFailureToOpenTheFirstSession_isRetried() =
    runBlocking<Unit> {
      live.script = { _, sent ->
        if (sent.kind == "audio_stream_end")
          live.sessions.last().reply(final("Hi."), GENERATION_COMPLETE)
      }
      live.connectErrors += ServerException(503, "UNAVAILABLE", "try again")

      val events = stt().transcribeAll(frames(2))

      assertThat(events).contains(userTurn("Hi."))
      assertThat(live.connectAttempts).isEqualTo(2)
      assertThat(live.sessions[0].audio.take(2)).containsExactly(1, 2).inOrder()
    }

  @Test
  fun transientFailures_areToldApart() {
    val transient =
      listOf(
        GenAiApiException(1011, "ConnectionClosed", "internal error"),
        GenAiApiException(1006, "ConnectionClosed", "abnormal closure"),
        GenAiApiException(1001, "ConnectionClosed", "going away"),
        ServerException(500, "INTERNAL", "failed"),
        ServerException(502, "BAD_GATEWAY", "failed"),
        ServerException(503, "UNAVAILABLE", "failed"),
        ServerException(504, "DEADLINE_EXCEEDED", "failed"),
        ClientException(408, "REQUEST_TIMEOUT", "failed"),
        ClientException(429, "RESOURCE_EXHAUSTED", "failed"),
        SessionClosedException(),
        ClosedSendChannelException("closed"),
        IOException("connection reset"),
        SocketTimeoutException("timed out"),
        ProtocolException("Expected HTTP 101 response but was '503 Service Unavailable'"),
      )
    val permanent =
      listOf(
        GenAiApiException(1008, "ConnectionClosed", "policy violation"),
        ClientException(403, "PERMISSION_DENIED", "failed"),
        ProtocolException("Expected HTTP 101 response but was '403 Forbidden'"),
        IllegalStateException("bug"),
      )

    for (error in transient) assertThat(error.isTransientSttFailure()).isTrue()
    for (error in permanent) assertThat(error.isTransientSttFailure()).isFalse()
  }

  @Test
  fun sessionsThatRanStably_resetTheReconnectLimit() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (live.sessions.size <= 4 && session.audio.size == 1) {
          session.reply(DROP)
        } else if (sent.kind == "audio_stream_end") {
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
      val stt = stt().apply { stableSession = Duration.ZERO }

      val events = stt.transcribeAll(frames(10))

      assertThat(live.sessions).hasSize(5)
      assertThat(events).contains(userTurn("Hi."))
    }

  @Test
  fun setupStallsBeforeTransientFailures_stopAfterTheReconnectLimit() = runTest {
    live.confirmSetup = false
    val raised = mutableListOf<Exception>()
    // Each session waits past the stable-session duration without accepting setup, then drops.
    live.onOpen = { session ->
      launch {
        delay(2.seconds)
        raised += GenAiApiException(1011, "ConnectionClosed", "internal error")
        session.reply(raised.last())
      }
    }
    val stt =
      stt().apply {
        stableSession = 1.seconds
        timeSource = testScheduler.timeSource
      }

    val error = assertFailsWith<GenAiApiException> { stt.runOver(frames(1, endless = true)) }

    assertThat(error).isSameInstanceAs(raised.last())
    // The first session and two reopened ones.
    assertThat(live.connectAttempts).isEqualTo(3)
  }

  @Test
  fun goAwaysRightAfterSetup_stopAfterTheReconnectLimit() =
    runBlocking<Unit> {
      // A draining server; the permanent error ends the test if the loop does not stop.
      live.onOpen = { session ->
        if (live.connectAttempts < 20) {
          session.reply(GO_AWAY)
        } else {
          session.reply(GenAiApiException(1008, "ConnectionClosed", "policy violation"))
        }
      }

      assertFailsWith<SessionClosedException> { stt().runOver(frames(1, endless = true)) }

      // The first session and two reopened ones.
      assertThat(live.connectAttempts).isEqualTo(3)
    }

  @Test
  fun cancellationWhileTheLastEarlyGoAwaySessionCloses_propagates() =
    runBlocking<Unit> {
      val closing = CompletableDeferred<Unit>()
      val closed = CompletableDeferred<Unit>()
      live.onOpen = { session ->
        session.reply(GO_AWAY)
        if (live.connectAttempts == 3) {
          session.onClose = {
            closing.complete(Unit)
            closed.await()
          }
        }
      }
      var outcome: Throwable? = null
      val transcription = launch {
        try {
          stt().runOver(frames(1, endless = true))
        } catch (e: Throwable) {
          outcome = e
          if (e is CancellationException) throw e
        }
      }

      closing.await()
      transcription.cancel()
      closed.complete(Unit)
      transcription.join()

      assertThat(outcome).isInstanceOf(CancellationException::class.java)
      assertThat(live.connectAttempts).isEqualTo(3)
    }

  @Test
  fun earlyGoAwaysAndDrops_shareTheReconnectLimit() =
    runBlocking<Unit> {
      // GoAway, drop, GoAway; the permanent error ends the test if the loop continues.
      live.onOpen = { session ->
        when (live.connectAttempts) {
          1,
          3 -> session.reply(GO_AWAY)
          2 -> session.reply(DROP)
          else -> session.reply(GenAiApiException(1008, "ConnectionClosed", "policy violation"))
        }
      }

      assertFailsWith<SessionClosedException> { stt().runOver(frames(1, endless = true)) }

      assertThat(live.connectAttempts).isEqualTo(3)
    }

  @Test
  fun goAwayAfterAStableSession_resetsTheReconnectLimit() = runTest {
    val sixthOpened = CompletableDeferred<Unit>()
    // Sessions 1, 2, 4 and 5 get GoAway at setup; session 3 gets it after running stably.
    live.onOpen = { session ->
      when (live.sessions.size) {
        3 ->
          launch {
            delay(2.seconds)
            session.reply(GO_AWAY)
          }
        6 -> sixthOpened.complete(Unit)
        else -> session.reply(GO_AWAY)
      }
    }
    live.script = { session, sent ->
      if (sent.kind == "audio_stream_end") session.reply(final("Hi."), GENERATION_COMPLETE)
    }
    val audio = flow {
      emit(chunk(1))
      sixthOpened.await()
      emit(chunk(2))
    }
    val stt =
      stt().apply {
        stableSession = 1.seconds
        timeSource = testScheduler.timeSource
      }

    val events = stt.transcribeAll(audio)

    assertThat(live.sessions).hasSize(6)
    assertThat(events).contains(userTurn("Hi."))
  }

  @Test
  fun speechNeverFinalized_endsTheSegmentAfterAWait() =
    runBlocking<Unit> {
      live.script = { session, _ -> if (session.audio.size == 1) session.reply(activity(START)) }

      val stt = stt(flushTimeout = 50.milliseconds)
      val started = TimeSource.Monotonic.markNow()

      val events = stt.transcribeAll(frames(2))

      assertThat(events).containsExactly(SttEvent.SpeechStarted)
      // It waited the whole flush timeout for the transcript.
      assertThat(started.elapsedNow()).isAtLeast(50.milliseconds)
    }

  @Test
  fun emptyAudioFrames_areNotSent() =
    runBlocking<Unit> {
      val audio = flow {
        emit(chunk(1))
        emit(AudioChunk(Blob(mimeType = MIME_TYPE_16K, data = ByteArray(0))))
        emit(chunk(2))
      }

      stt().runOver(audio)

      assertThat(live.sessions[0].audio.take(2)).containsExactly(1, 2).inOrder()
      assertThat(live.sessions[0].sent.none { it.audio?.data?.isEmpty() == true }).isTrue()
    }

  @Test
  fun trailingSilence_withNoRateOrSilenceDuration_usesTheDefaults() =
    runBlocking<Unit> {
      stt(activityDetection = AutomaticActivityDetection(silenceDurationMs = 0))
        .runOver(frames(1, mimeType = "audio/pcm"))

      // As in Python, the server is sent 0 but the trailing silence assumes the default 500 ms.
      assertThat(live.configs[0].realtimeInputConfig?.automaticActivityDetection?.silenceDurationMs)
        .isEqualTo(0)
      // Audio without a rate in its MIME type is treated as 16 kHz.
      val silence = live.sessions[0].sent.last().audio
      assertThat(silence?.data?.size).isEqualTo(16000 * 700 / 1000 * 2)
      assertThat(silence?.mimeType).isEqualTo("audio/pcm")
    }

  @Test
  fun trailingSilence_afterAudioWithABlankMimeType_isDefaultPcm() =
    runBlocking<Unit> {
      stt().runOver(frames(1, mimeType = ""))

      assertThat(live.sessions[0].sent.last().audio?.mimeType).isEqualTo(MIME_TYPE_16K)
    }

  @Test
  fun trailingSilence_afterAudioWithNoMimeType_keepsTheEarlierRate() =
    runBlocking<Unit> {
      val audio = flow {
        emit(chunk(1, mimeType = "audio/pcm;rate=24000"))
        emit(chunk(2, mimeType = ""))
      }

      stt().runOver(audio)

      val silence = live.sessions[0].sent.last().audio
      assertThat(silence?.mimeType).isEqualTo("audio/pcm;rate=24000")
      assertThat(silence?.data?.size).isEqualTo(24000 * 700 / 1000 * 2)
    }

  @Test
  fun audioFlowTimingOut_failsWithoutReopeningTheSession() =
    runBlocking<Unit> {
      // A timeout is a cancellation exception, but not of the transcription.
      val audio = flow {
        emit(chunk(1))
        withTimeout(1.milliseconds) { awaitCancellation() }
      }

      val error = assertFailsWith<IllegalStateException> { stt().runOver(audio) }

      assertThat(error).hasMessageThat().contains("cancelled")
      // The root cause, since coroutine debug mode can wrap the error in a recovered copy.
      assertThat(generateSequence<Throwable>(error) { it.cause }.last())
        .isInstanceOf(CancellationException::class.java)
      assertThat(live.connectAttempts).isEqualTo(1)
    }

  @Test
  fun clientTurnDetection_stopsWaitingForTheActivityEnd() =
    runBlocking<Unit> {
      val stt = stt(activityDetection = CLIENT_VAD, flushTimeout = 50.milliseconds)
      val started = TimeSource.Monotonic.markNow()

      val events = stt.transcribeAll(frames(1))

      assertThat(events).isEmpty()
      // It waited the whole flush timeout for the server to end the activity.
      assertThat(started.elapsedNow()).isAtLeast(50.milliseconds)
    }

  @Test
  fun shortSegment_waitsForTheServerToAcceptTheSetup() =
    runBlocking<Unit> {
      live.confirmSetup = false
      var accepted = false
      // The server ignores what it gets before it accepts the setup.
      live.script = { session, sent ->
        if (accepted && sent.kind == "audio_stream_end") {
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
      launch {
        waitUntil { live.sessions.isNotEmpty() }
        // Longer than the quiet spell that ends the flush.
        delay(50.milliseconds)
        accepted = true
        live.sessions[0].reply(SETUP_COMPLETE)
      }

      val events = stt().transcribeAll(frames(1))

      assertThat(events.userTurns()).containsExactly(userTurn("Hi."))
      assertThat(live.sessions[0].audio.take(1)).containsExactly(1)
    }

  @Test
  fun setupRefusedAfterTheSegmentEnded_failsTheTranscription() =
    runBlocking<Unit> {
      live.confirmSetup = false
      val refusal = GenAiApiException(1008, "ConnectionClosed", "invalid setup")
      launch {
        waitUntil { live.sessions.isNotEmpty() }
        delay(50.milliseconds)
        live.sessions[0].reply(refusal)
      }

      val error = assertFailsWith<GenAiApiException> { stt().runOver(frames(1)) }

      assertThat(error).isSameInstanceAs(refusal)
      assertThat(live.sessions[0].sent).isEmpty()
    }

  @Test
  fun transportCancellingTheOpen_reopensTheSession() =
    runBlocking<Unit> {
      live.script = { session, sent ->
        if (sent.kind == "audio_stream_end") session.reply(final("Hi."), GENERATION_COMPLETE)
      }
      live.connectErrors += CancellationException("connect cancelled")

      val events = stt().transcribeAll(frames(2))

      assertThat(events).contains(userTurn("Hi."))
      assertThat(live.connectAttempts).isEqualTo(2)
    }

  @Test
  fun sendFailingOnAClosedSession_failsWithTheServersCloseCode() =
    runBlocking<Unit> {
      val refusal = GenAiApiException(1008, "ConnectionClosed", "policy violation")
      // The server closes the session for good while a frame is being sent.
      live.script = { session, _ ->
        if (session.audio.size == 1) {
          session.reply(refusal)
          throw ClosedSendChannelException("closed")
        }
      }

      val error = assertFailsWith<GenAiApiException> { stt().runOver(frames(1, endless = true)) }

      assertThat(error).isSameInstanceAs(refusal)
      assertThat(live.sessions).hasSize(1)
    }

  @Test
  fun sendCancelledByAServerClose_failsWithTheServersCloseCode() =
    runBlocking<Unit> {
      val refusal = GenAiApiException(1008, "ConnectionClosed", "policy violation")
      // After a server close, ktor's OkHttp session fails each send with a CancellationException.
      live.script = { session, _ ->
        if (session.audio.size == 1) {
          session.reply(refusal)
          throw CancellationException("WebSocket session closed with code 1008.")
        }
      }

      val error = assertFailsWith<GenAiApiException> { stt().runOver(frames(1, endless = true)) }

      assertThat(error).isSameInstanceAs(refusal)
      assertThat(live.sessions).hasSize(1)
    }

  @Test
  fun audioWithNoMimeType_isSentAndSentAgainWithTheEarlierOne() =
    runBlocking<Unit> {
      live.script = { session, _ ->
        if (session === live.sessions[0]) {
          if (session.audio.size == 1) session.reply(activity(START))
          if (session.audio.size == 3) session.reply(DROP)
        }
      }
      val audio = flow {
        emit(chunk(1, mimeType = "audio/pcm;rate=24000"))
        yield()
        emit(chunk(2, mimeType = ""))
        yield()
        emit(chunk(3, mimeType = null))
      }

      stt().runOver(audio)

      assertThat(live.sessions).hasSize(2)
      // The second session gets the first session's frames again.
      assertThat(live.sessions[1].audio.take(3)).containsExactly(1, 2, 3).inOrder()
      for (session in live.sessions) {
        assertThat(session.sent.mapNotNull { it.audio }.map { it.mimeType }.distinct())
          .containsExactly("audio/pcm;rate=24000")
      }
    }

  @Test
  fun sessionsDroppingBackToBack_reportTheSpeechStartOnce() =
    runBlocking<Unit> {
      // Session 1 hears speech and drops, session 2 drops before hearing it, session 3 ends it.
      live.script = { session, sent ->
        when (live.sessions.indexOf(session)) {
          0 -> {
            if (session.audio.size == 1) session.reply(activity(START), interim("what is"))
            if (session.audio.size == 2) session.reply(DROP)
          }
          1 -> if (session.audio.size == 1) session.reply(DROP)
          else -> {
            if (session.audio.size == 1 && sent.kind == "audio") session.reply(activity(START))
            if (sent.kind == "audio_stream_end") {
              session.reply(final("What is it?"), GENERATION_COMPLETE)
            }
          }
        }
      }

      val events = stt().transcribeAll(frames(4))

      assertThat(live.sessions).hasSize(3)
      assertThat(events.count { it == SttEvent.SpeechStarted }).isEqualTo(1)
      assertThat(events.userTurns()).containsExactly(userTurn("What is it?"))
    }

  @Test
  fun cleanReplacementOfAStableSession_resetsTheReconnectLimit() =
    runBlocking<Unit> {
      // Sessions 1, 2 and 4 drop at once; session 3 runs stably until GoAway replaces it.
      live.script = { session, sent ->
        val index = live.sessions.indexOf(session)
        if (index in setOf(0, 1, 3) && session.audio.size == 1) session.reply(DROP)
        if (index == 2 && sent.audio?.data?.let(::frameIndex) == 3) session.reply(GO_AWAY)
        if (index == 4 && sent.kind == "audio_stream_end") {
          session.reply(final("Hi."), GENERATION_COMPLETE)
        }
      }
      val audio = flow {
        emit(chunk(1))
        emit(chunk(2))
        while (live.sessions.size < 3) yield()
        // Session 3 outlives the stable session time before it gets frame 3.
        delay(600.milliseconds)
        for (index in 3..6) {
          yield()
          emit(chunk(index))
        }
      }
      val stt = stt().apply { stableSession = 500.milliseconds }

      val events = stt.transcribeAll(audio)

      assertThat(live.sessions).hasSize(5)
      assertThat(events).contains(userTurn("Hi."))
    }

  @Test
  fun speechNeverFinalized_onAVirtualClock_waitsTheFlushTimeoutOnce() = runTest {
    live.script = { session, _ -> if (session.audio.size == 1) session.reply(activity(START)) }

    val events = stt().transcribeAll(frames(2))

    assertThat(events).containsExactly(SttEvent.SpeechStarted)
    // The 5-second flush timeout, in virtual time.
    assertThat(testScheduler.currentTime).isAtLeast(5_000)
    assertThat(testScheduler.currentTime).isLessThan(6_000)
  }

  @Test
  fun cascade_answersASpokenQuestion() =
    runBlocking<Unit> {
      live.script = ::answersOneQuestion
      val reasoner = ScriptedReasoner(listOf(listOf(modelText("It is sunny."))))
      val echoTts = TextToSpeech { text ->
        flow {
          val reply = text.toList().joinToString("")
          emit(
            TtsEvent.Audio(
              AudioChunk(Blob(mimeType = "audio/pcm", data = reply.encodeToByteArray()))
            )
          )
          emit(TtsEvent.SpokenOutput(reply))
        }
      }
      val queue = LiveRequestQueue()
      queue.sendRealtime(RealtimeInput.Audio(chunk(1).blob))
      queue.sendRealtime(RealtimeInput.Audio(chunk(2).blob))
      queue.sendRealtime(RealtimeInput.ActivityEnd)

      val events =
        runCascadeLive(CascadeLive(reasoner, stt(), echoTts), queue) { !it.turnComplete }.events

      assertThat(reasoner.requests[0].contents.last())
        .isEqualTo(Content(role = Role.USER, parts = listOf(Part(text = "What is the weather?"))))
      assertThat(
          events.mapNotNull { event -> event.inputTranscription?.let { it.text to it.finished } }
        )
        .containsExactly(
          "what is" to false,
          "what is the weather" to false,
          "What is the weather?" to true,
        )
        .inOrder()
      assertThat(
          events.mapNotNull { it.content?.parts?.firstOrNull()?.inlineData?.data?.decodeToString() }
        )
        .containsExactly("It is sunny.")
    }

  @Test
  fun speechOverTheAgent_interruptsIt() =
    runBlocking<Unit> {
      // The server finalizes a question at frame 2 and hears new speech at frame 3.
      live.script = { session, sent ->
        if (sent.kind == "audio") {
          when (session.audio.size) {
            1 -> session.reply(activity(START), interim("what is the weather"))
            2 -> session.reply(final("What is the weather?"), GENERATION_COMPLETE, activity(END))
            3 -> session.reply(activity(START))
          }
        }
      }
      val speaking = CompletableDeferred<Unit>()
      // One second of audio, so the reply is still playing at frame 3.
      val waitingTts = TextToSpeech { text ->
        flow {
          text.collect {}
          emit(
            TtsEvent.Audio(
              AudioChunk(Blob(mimeType = "audio/pcm;rate=24000", data = ByteArray(48000)))
            )
          )
          speaking.complete(Unit)
          awaitCancellation()
        }
      }
      val cascade =
        CascadeLive(ScriptedReasoner(listOf(listOf(modelText("It is sunny.")))), stt(), waitingTts)
      val queue = LiveRequestQueue()
      queue.sendRealtime(RealtimeInput.Audio(chunk(1).blob))
      queue.sendRealtime(RealtimeInput.Audio(chunk(2).blob))

      val events = coroutineScope {
        launch {
          speaking.await()
          queue.sendRealtime(RealtimeInput.Audio(chunk(3).blob))
        }
        runCascadeLive(cascade, queue) { !it.interrupted }.events
      }

      assertThat(events.last().interrupted).isTrue()
      assertThat(events.none { it.turnComplete }).isTrue()
    }

  /** What the transform sent: one realtime input. */
  private class Sent(
    val audio: GenAiBlob? = null,
    val audioStreamEnd: Boolean? = null,
    val activityStart: GenAiActivityStart? = null,
    val activityEnd: GenAiActivityEnd? = null,
  ) {
    val kind: String =
      when {
        audio != null -> "audio"
        audioStreamEnd == true -> "audio_stream_end"
        activityStart != null -> "activity_start"
        activityEnd != null -> "activity_end"
        else -> "other"
      }
  }

  /** A Live API session; its script answers each realtime input. */
  private class FakeSession(private val script: (FakeSession, Sent) -> Unit) : LiveSessionHandle {
    val sent = mutableListOf<Sent>()
    private val messages = Channel<Any>(Channel.UNLIMITED)

    /** The indices of the frames sent, 0 for silence. */
    val audio: List<Int>
      get() = sent.mapNotNull { it.audio?.data?.let(::frameIndex) }

    fun reply(vararg replies: Any) {
      for (reply in replies) messages.trySend(reply)
    }

    /** Closes the session normally, which ends receive() without an error. */
    fun closeFromServer() {
      messages.close()
    }

    /** How long receiving takes to stop once canceled, like a transport closing its stream. */
    var stopDelay = Duration.ZERO

    override fun receive(): Flow<GenAiLiveServerMessage> = flow {
      try {
        for (message in messages) {
          if (message is Exception) throw message
          emit(message as GenAiLiveServerMessage)
        }
      } finally {
        if (stopDelay > Duration.ZERO) withContext(NonCancellable) { delay(stopDelay) }
      }
    }

    override suspend fun sendRealtimeInput(
      audio: GenAiBlob?,
      video: GenAiBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: GenAiActivityStart?,
      activityEnd: GenAiActivityEnd?,
    ) {
      val input = Sent(audio, audioStreamEnd, activityStart, activityEnd)
      sent += input
      script(this, input)
      delay(sendHold(input))
    }

    /** Duration to hold each send after the script answers it, modeling transport back-pressure. */
    var sendHold: (Sent) -> Duration = { Duration.ZERO }

    override suspend fun sendClientContent(turns: List<GenAiContent>, turnComplete: Boolean) {}

    override suspend fun sendToolResponse(functionResponses: List<GenAiFunctionResponse>) {}

    /** Makes closing this session fail, as on a dropped connection. */
    var closeFails = false

    /** Runs when this session closes so tests can pause closing. */
    var onClose: suspend () -> Unit = {}

    override suspend fun closeSession() {
      onClose()
      if (closeFails) throw IOException("socket closed")
    }
  }

  /** Stands in for the Gemini live client, recording each session it opens. */
  private class FakeLive : Gemini.GeminiLive {
    var script: (FakeSession, Sent) -> Unit = { _, _ -> }
    /** Runs as each session opens, before the transform sends anything. */
    var onOpen: (FakeSession) -> Unit = {}
    /** Whether each session confirms its setup as it opens, as the server does in time. */
    var confirmSetup = true
    val sessions = mutableListOf<FakeSession>()
    val configs = mutableListOf<GenAiLiveConnectConfig>()
    val models = mutableListOf<String>()
    /** Thrown, in order, by the next attempts to open a session; null lets that one succeed. */
    val connectErrors = mutableListOf<Exception?>()
    var connectAttempts = 0
    /** How long it takes to open the session at the given index, as in a real handshake. */
    var openDelay: (Int) -> Duration = { Duration.ZERO }

    override suspend fun connect(model: String, config: GenAiLiveConnectConfig): LiveSessionHandle {
      connectAttempts++
      connectErrors.removeFirstOrNull()?.let { throw it }
      delay(openDelay(sessions.size))
      val session = FakeSession { session, sent -> script(session, sent) }
      sessions += session
      if (confirmSetup) session.reply(SETUP_COMPLETE)
      onOpen(session)
      configs += config
      models += model
      return session
    }
  }

  companion object {
    private const val MIME_TYPE_16K = "audio/pcm;rate=16000"

    /** Polls until [predicate] holds, failing after a timeout rather than hanging. */
    private suspend fun waitUntil(predicate: () -> Boolean) {
      withTimeout(5.seconds) { while (!predicate()) delay(10) }
    }

    private val START = GenAiVoiceActivityType.ACTIVITY_START
    private val END = GenAiVoiceActivityType.ACTIVITY_END
    private val CLIENT_VAD = AutomaticActivityDetection(disabled = true)

    /** A dropped connection, as the SDK reports an abnormal close. */
    private val DROP = GenAiApiException(1006, "ConnectionClosed", "abnormal closure")

    private val GENERATION_COMPLETE =
      GenAiLiveServerMessage(serverContent = GenAiLiveServerContent(generationComplete = true))
    private val GO_AWAY = GenAiLiveServerMessage(goAway = GenAiLiveServerGoAway())
    private val SETUP_COMPLETE =
      GenAiLiveServerMessage(setupComplete = GenAiLiveServerSetupComplete())

    private fun activity(type: GenAiVoiceActivityType) =
      GenAiLiveServerMessage(voiceActivity = GenAiVoiceActivity(voiceActivityType = type))

    private fun interim(text: String) =
      GenAiLiveServerMessage(
        serverContent =
          GenAiLiveServerContent(interimInputTranscription = GenAiTranscription(text = text))
      )

    private fun final(text: String) =
      GenAiLiveServerMessage(
        serverContent = GenAiLiveServerContent(inputTranscription = GenAiTranscription(text = text))
      )

    private fun userTurn(text: String) = SttEvent.Transcript(text, partial = false)

    private fun List<SttEvent>.userTurns() =
      filterIsInstance<SttEvent.Transcript>().filterNot { it.partial }

    /** 10 ms of 16 kHz audio, marked with its index. */
    private fun chunk(index: Int, mimeType: String? = MIME_TYPE_16K) =
      AudioChunk(
        Blob(
          mimeType = mimeType,
          data =
            ByteArray(320) {
              if (it % 2 == 0) (index and 0xFF).toByte() else (index shr 8).toByte()
            },
        )
      )

    private fun frameIndex(data: ByteArray): Int =
      if (data.size < 2) 0 else (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)

    private fun frames(count: Int, mimeType: String = MIME_TYPE_16K, endless: Boolean = false) =
      flow {
        for (index in 1..count) {
          // Lets the session's messages be handled between frames, as with a real microphone.
          yield()
          emit(chunk(index, mimeType))
        }
        // The microphone stays open without sending more audio.
        if (endless) awaitCancellation()
      }

    /** A server that hears speech in the first frame and finalizes it at the end of the stream. */
    private fun answersOneQuestion(session: FakeSession, sent: Sent) {
      if (session.audio == listOf(1)) {
        session.reply(
          activity(START),
          interim("what is"),
          interim("what is"),
          interim("what is the weather"),
        )
      }
      if (sent.kind == "audio_stream_end") {
        session.reply(final(" What is the weather? "), GENERATION_COMPLETE, activity(END))
      }
    }
  }
}
