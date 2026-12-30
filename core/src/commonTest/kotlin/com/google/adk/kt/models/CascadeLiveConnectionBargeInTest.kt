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

import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Tool
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Covers barge-in on [CascadeLiveConnection]: speech onset during a turn cancels the synthesis
 * still to come and records only what the user heard, whether the onset comes from the STT or as a
 * client activity signal. Also covers how a response to a non-blocking call schedules its turn.
 */
class CascadeLiveConnectionBargeInTest {

  private val clock = FakeClock()

  /** A timer waiting for [clock] to reach [wakeAt]. */
  private class Sleeper(
    val wakeAt: Duration,
    val wake: CompletableDeferred<Unit> = CompletableDeferred(),
  )

  /** Sleepers waiting for [clock] to reach their wake-up time, oldest first. */
  private val sleepers = mutableListOf<Sleeper>()

  /**
   * A connection driven directly, on the test's thread, with [clock] as its clock; its deferred
   * turns wait until [advance] moves [clock] far enough.
   */
  private suspend fun connect(
    reasoner: Model,
    stt: SpeechToText,
    tts: TextToSpeech?,
    request: LlmRequest = LlmRequest(),
  ) =
    CascadeLiveConnection(request, reasoner, stt, tts, currentCoroutineContext(), clock::now) {
      sleepOnClock(it)
    }

  /** Sleeps until [advance] moves [clock] [duration] past its current value. */
  private suspend fun sleepOnClock(duration: Duration) {
    if (!duration.isPositive()) return
    val sleeper = Sleeper(clock.value + duration)
    sleepers += sleeper
    try {
      sleeper.wake.await()
    } finally {
      sleepers -= sleeper
    }
  }

  /**
   * Lets this connection's pending work run, moves [clock] forward by [by], wakes the sleepers due
   * by then, and lets the work they resume run too.
   */
  private suspend fun CascadeLiveConnection.advance(by: Duration) {
    settle()
    wake(by)
    settle()
  }

  /** Moves [clock] forward by [by] and wakes the sleepers due by then, without letting them run. */
  private fun wake(by: Duration) {
    clock.value += by
    for (sleeper in sleepers.toList()) {
      if (sleeper.wakeAt <= clock.value) sleeper.wake.complete(Unit)
    }
  }

  /** Keeps the utterance alive with partial transcripts every 4 seconds for [steps] steps. */
  private suspend fun CascadeLiveConnection.speakPartials(steps: Int) {
    for (step in 1..steps) {
      advance(4.seconds)
      sendRealtime(audio(StepStt.PARTIAL + "uh".repeat(step)))
      settle()
    }
  }

  /** Keeps the utterance alive with partials until the 15-second deferral cap passes. */
  private suspend fun CascadeLiveConnection.advancePartialsToDeferralCap() {
    speakPartials(steps = 3)
    advance(3.seconds)
  }

  @Test
  fun bargeIn_interruptsAndKeepsOnlyTheHeardPrefix() =
    runBlocking<Unit> {
      val tts = SingleWordGatedTts()
      val reasoner = ScriptedReasoner(listOf(fragments("Hello ", "Hello world.")))
      val connection = connect(reasoner, BargingStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendRealtime(audio(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      // The user speaks over the agent, a full second into the chunk's playback.
      clock.value = 1.seconds
      connection.sendRealtime(audio(BargingStt.BARGE))
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.currentTurn()!!.isCancelled).isTrue()
      assertThat(tts.synthesized).containsExactly("Hello ")
      assertThat(connection.conversation().last()).isEqualTo(modelSaid("Hello "))
      // The final transcription matches history and precedes the interrupt.
      val finals = received.withIndex().filter { it.value.outputTranscription?.finished == true }
      assertThat(finals.map { it.value.outputTranscription?.text }).containsExactly("Hello ")
      assertThat(finals[0].index).isLessThan(received.indexOfFirst { it.interrupted })
      assertThat(received.none { it.turnComplete == true }).isTrue()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun userTurnRightAfterBargeIn_isAnswered() =
    runBlocking<Unit> {
      val tts = SingleWordGatedTts()
      val reasoner =
        ScriptedReasoner(listOf(fragments("Hello ", "Hello world."), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, BargingStt(), tts)
      val reader = collectInto(connection, mutableListOf())

      connection.sendRealtime(audio(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      clock.value = 1.seconds
      // The onset and the next utterance arrive back to back, while the turn is shutting down.
      connection.sendRealtime(audio(BargingStt.BARGE + "and tomorrow"))
      waitUntil { reasoner.requests.size == 2 }

      assertThat(reasoner.requests[1].contents)
        .containsExactly(user(UTTERANCE), modelSaid("Hello "), user("and tomorrow"))
        .inOrder()
      waitUntil { tts.synthesized == listOf("Hello ", ANSWER) }

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInBeforeAnyAudio_recordsNoSpeech() =
    runBlocking<Unit> {
      val reached = CompletableDeferred<Unit>()
      // Takes the first chunk, then waits without emitting audio.
      val silentTts = TextToSpeech { text ->
        flow {
          text.collect {
            reached.complete(Unit)
            awaitCancellation()
          }
        }
      }
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, FakeStt(), silentTts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { reached.await() }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation()).containsExactly(user(UTTERANCE))
      assertThat(received.none { it.outputTranscription != null }).isTrue()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInBeforeAnyAudio_withATtsThatWrapsCancellation_reportsNoFailure() =
    runBlocking<Unit> {
      val reached = CompletableDeferred<Unit>()
      // Turns its cancellation into an ordinary exception, as some HTTP clients do.
      val wrappingTts = TextToSpeech { text ->
        flow {
          text.collect {
            reached.complete(Unit)
            try {
              awaitCancellation()
            } catch (e: CancellationException) {
              throw IllegalStateException("canceled", e)
            }
          }
        }
      }
      val connection =
        connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), FakeStt(), wrappingTts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { reached.await() }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }
      withTimeout(5.seconds) { connection.currentTurn()!!.join() }

      assertThat(received.none { it.errorCode != null || it.turnComplete == true }).isTrue()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInDuringSynthesis_recordsOnlyThePlayedPrefix() =
    runBlocking<Unit> {
      val words = listOf("one ", "two ", "three ", "four ", "five ")
      // Bursts five one-second sentences, then holds its stream open: synthesis is still running.
      val tts = BurstTts(msPerSentence = 1000)
      val connection = connect(ScriptedReasoner(listOf(partialsAndFull(words))), FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.burstDone.await() }
      // "one" and "two" played in full; "three" is half heard, so its word had not finished.
      clock.value = 2.5.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(tts.synthesized).isEqualTo(words)
      assertThat(connection.conversation().last()).isEqualTo(modelSaid("one two "))

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInAfterSynthesisDuringPlayback_stillTruncates() =
    runBlocking<Unit> {
      val words = listOf("one ", "two ", "three ", "four ", "five ")
      // The stream ends after the burst; only the playback wait keeps the turn open, in real time.
      val tts = BurstTts(msPerSentence = 60_000, hold = false)
      val connection = connect(ScriptedReasoner(listOf(partialsAndFull(words))), FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.burstDone.await() }
      clock.value = 150.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("one two "))
      assertThat(received.none { it.turnComplete == true }).isTrue()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInDuringPlaybackAfterATtsFailure_interrupts() =
    runBlocking<Unit> {
      val words = listOf("one ", "two ", "three ", "four ")
      val tts = BurstTts(msPerSentence = 60_000, hold = false, failOn = "four ")
      val connection = connect(ScriptedReasoner(listOf(partialsAndFull(words))), FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      // On this single thread, the failed turn reaches its playback wait before the poll resumes.
      waitUntil { tts.failed }
      assertThat(received.none { it.turnComplete == true }).isTrue()
      // "one" played in full, "two" is still mid-word.
      clock.value = 90.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("one "))
      assertThat(received.none { it.turnComplete == true || it.errorCode != null }).isTrue()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeIn_truncatesTheStraddledSentenceToFinishedWords() =
    runBlocking<Unit> {
      val tts = BurstTts(msPerSentence = 3000)
      val reasoner = ScriptedReasoner(listOf(partialsAndFull(listOf("alpha bravo charlie"))))
      val connection = connect(reasoner, FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.burstDone.await() }
      // Two thirds of the sentence: the character budget covers "alpha bravo" but not "charlie".
      clock.value = 2.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("alpha bravo"))

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeIn_splitsWordsAtUnicodeSpaces() =
    runBlocking<Unit> {
      val tts = BurstTts(msPerSentence = 3000)
      // No-break spaces separate the words, as Python's `\s` matches them.
      val sentence = "alpha\u00a0bravo\u00a0charlie"
      val reasoner = ScriptedReasoner(listOf(partialsAndFull(listOf(sentence))))
      val connection = connect(reasoner, FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.burstDone.await() }
      clock.value = 2.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("alpha\u00a0bravo"))

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeIn_countsTheHeardShareInCodePoints() =
    runBlocking<Unit> {
      val tts = BurstTts(msPerSentence = 3000)
      // Each emoji is one code point in two chars; Python counts code points.
      val emoji = "\uD83C\uDF89".repeat(6)
      val reasoner = ScriptedReasoner(listOf(partialsAndFull(listOf("$emoji alpha bravo"))))
      val connection = connect(reasoner, FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.burstDone.await() }
      clock.value = 2.1.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("$emoji alpha"))

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInWhileTheNextSentenceStreams_keepsTheFinishedOne() =
    runBlocking<Unit> {
      // One second of "Hello there. ", then half a second of a sentence with no text yet.
      val tts = BurstTts(msPerSentence = 1000, trailingMs = 500)
      val reasoner = ScriptedReasoner(listOf(listOf(modelText("Hello there. "))))
      val connection = connect(reasoner, FakeStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.burstDone.await() }
      clock.value = 1.25.seconds
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitUntil { received.any { it.interrupted } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("Hello there. "))
      assertThat(
          received
            .filter { it.outputTranscription?.finished == true }
            .map { it.outputTranscription?.text }
        )
        .containsExactly("Hello there. ")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun completedTurn_recordsTheFullSpokenText() =
    runBlocking<Unit> {
      // The clock never advances, so only a heard-prefix cut on barge-in could drop any words.
      val reasoner = ScriptedReasoner(listOf(partialsAndFull(listOf("one ", "two ", "three "))))
      val connection = connect(reasoner, FakeStt(), FakeTts())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }

      assertThat(connection.conversation().last()).isEqualTo(modelSaid("one two three "))

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeIn_cancelsTheTurnWhenTheTtsReadsTextInItsOwnCoroutine() =
    runBlocking<Unit> {
      val synthesized = mutableListOf<String>()
      val speaking = CompletableDeferred<Unit>()
      // Reads the text from a coroutine of its own, as a TTS streaming to a socket would.
      val taskReadingTts = TextToSpeech { text ->
        channelFlow {
          val chunk = async { text.first() }.await()
          synthesized += chunk
          send(
            TtsEvent.Audio(AudioChunk(Blob(mimeType = MIME_TYPE, data = FakeTts.ttsAudio(chunk))))
          )
          send(TtsEvent.SpokenOutput(chunk))
          speaking.complete(Unit)
          awaitCancellation()
        }
      }
      val reasoner = ScriptedReasoner(listOf(fragments("Hello ", "Hello world.")))
      val connection = connect(reasoner, BargingStt(), taskReadingTts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendRealtime(audio(UTTERANCE))
      withTimeout(5.seconds) { speaking.await() }
      val turn = connection.currentTurn()!!
      clock.value = 1.seconds
      connection.sendRealtime(audio(BargingStt.BARGE))
      waitUntil { received.any { it.interrupted } }
      withTimeout(5.seconds) { turn.join() }

      assertThat(turn.isCancelled).isTrue()
      // A failed turn would have reported an error.
      assertThat(received.none { it.errorCode != null }).isTrue()
      assertThat(synthesized).containsExactly("Hello ")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun interruptingAnswer_cutsTheSpokenReplyAndReacts() =
    runBlocking<Unit> {
      val tts = SingleWordGatedTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            fragments("Hello ", "Hello world."),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, FakeStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      clock.value = 1.seconds
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      waitUntil { reasoner.requests.size == 3 }

      assertThat(received.count { it.interrupted }).isEqualTo(1)
      assertThat(reasoner.requests[2].replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:$TOOL",
          "user:$FOLLOW_UP",
          "model:Hello ",
          "response:$TOOL",
        )
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun interruptingAnswerWhileThinking_restartsTheTurnWithoutAnInterruption() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, FakeStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      waitUntil { reasoner.requests.size == 3 }

      assertThat(reasoner.canceled).isTrue()
      assertThat(received.none { it.interrupted }).isTrue()
      assertThat(reasoner.requests[2].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "user:$FOLLOW_UP", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun interruptingAnswerToAListenOnlyAgent_waitsForTheReply() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, FakeStt(), tts = null, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      connection.settle()
      val requestsBeforeTheReply = reasoner.requests.size
      reasoner.release.complete(Unit)
      waitUntil { reasoner.requests.size == 3 }

      assertThat(requestsBeforeTheReply).isEqualTo(2)
      assertThat(reasoner.canceled).isFalse()
      assertThat(received.none { it.interrupted }).isTrue()
      assertThat(reasoner.requests[2].replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:$TOOL",
          "user:$FOLLOW_UP",
          "model:$THOUGHT_OVER",
          "response:$TOOL",
        )
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerThatWaitsUntilIdle_letsTheSpokenReplyFinish() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText("Hello world.")),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, FakeStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsWhileSpeaking = reasoner.requests.size
      tts.release.complete(Unit)
      waitUntil { reasoner.requests.size == 3 }

      assertThat(requestsWhileSpeaking).isEqualTo(2)
      assertThat(received.none { it.interrupted }).isTrue()
      assertThat(reasoner.requests[2].replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:$TOOL",
          "user:$FOLLOW_UP",
          "model:Hello world.",
          "response:$TOOL",
        )
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun silentAnswer_joinsTheConversationWithoutATurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, FakeStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendContent(answer(FunctionResponseScheduling.SILENT))
      connection.settle()
      val requestsAfterTheAnswer = reasoner.requests.size
      connection.sendRealtime(audio(FOLLOW_UP))
      waitUntil { reasoner.requests.size == 2 }

      assertThat(requestsAfterTheAnswer).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun interruptingAnswerDuringAHandover_leavesTheSpokenReply() =
    runBlocking<Unit> {
      val tts = SingleWordGatedTts()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call(TOOL, emptyMap())), fragments("Hello ", "Hello world."))
        )
      val connection = connect(reasoner, FakeStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.startHandover(CompletableDeferred())
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      connection.settle()

      assertThat(received.none { it.interrupted }).isTrue()
      assertThat(connection.currentTurn()!!.isCancelled).isFalse()
      assertThat(reasoner.requests).hasSize(2)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun responsesInOneMessage_areSilentOnlyWhenAllAre() =
    runBlocking<Unit> {
      val silent = FunctionResponseScheduling.SILENT
      assertThat(requestsAfterAnswers(silent, silent)).isEqualTo(1)
      assertThat(requestsAfterAnswers(silent, FunctionResponseScheduling.WHEN_IDLE)).isEqualTo(2)
      assertThat(requestsAfterAnswers(silent, FunctionResponseScheduling.SCHEDULING_UNSPECIFIED))
        .isEqualTo(2)
      assertThat(requestsAfterAnswers(silent, null)).isEqualTo(2)
    }

  @Test
  fun responsesInOneMessage_interruptWhenAnyAsks() =
    runBlocking<Unit> {
      val tts = SingleWordGatedTts()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(twoCalls()), fragments("Hello ", "Hello world."), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, FakeStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      clock.value = 1.seconds
      connection.sendContent(
        answers(FunctionResponseScheduling.SILENT, FunctionResponseScheduling.INTERRUPT)
      )
      waitUntil { reasoner.requests.size == 3 }

      assertThat(received.count { it.interrupted }).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  /**
   * Answers two parallel calls to [TOOL] in one message using [schedulings] while nothing else is
   * running, and returns how many requests the reasoner received by then.
   */
  private suspend fun requestsAfterAnswers(vararg schedulings: FunctionResponseScheduling?): Int =
    coroutineScope {
      val reasoner = ScriptedReasoner(listOf(listOf(twoCalls()), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, FakeStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)
      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(answers(*schedulings))
      connection.settle()
      val requests = reasoner.requests.size
      connection.closeSession()
      reader.join()
      requests
    }

  /** One model turn calling [TOOL] twice in parallel, with IDs `fc-1` and `fc-2`. */
  private fun twoCalls() =
    LlmResponse(
      content =
        Content(
          role = Role.MODEL,
          parts =
            listOf("fc-1", "fc-2").map { Part(functionCall = FunctionCall(id = it, name = TOOL)) },
        )
    )

  /** One message answering the calls made by [twoCalls], in order, with [schedulings]. */
  private fun answers(vararg schedulings: FunctionResponseScheduling?) =
    Content(
      role = Role.USER,
      parts = schedulings.mapIndexed { i, scheduling -> answerPart(scheduling, "fc-${i + 1}") },
    )

  /** The response to the [TOOL] call with [id], with [scheduling]. */
  private fun answerPart(scheduling: FunctionResponseScheduling?, id: String) =
    Part(
      functionResponse =
        FunctionResponse(
          name = TOOL,
          response = mapOf("result" to ANSWER),
          id = id,
          scheduling = scheduling,
        )
    )

  @Test
  fun interruptingAnswerToACallNotDeclaredNonBlocking_waitsForTheReplyToFinish() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            fragments("Hello ", "Hello world."),
            listOf(modelText(ANSWER)),
          )
        )
      val request = LlmRequest(toolsDict = listOf(DummyTool(name = TOOL, isLongRunning = true)))
      val connection = connect(reasoner, FakeStt(), tts, request)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      connection.settle()

      assertThat(received.none { it.interrupted }).isTrue()
      assertThat(connection.currentTurn()!!.isCancelled).isFalse()
      assertThat(reasoner.requests).hasSize(2)

      // The answer still starts a turn once the reply ends.
      tts.release.complete(Unit)
      waitUntil { reasoner.requests.size == 3 }
      assertThat(reasoner.requests[2].replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:$TOOL",
          "user:$FOLLOW_UP",
          "model:Hello world.",
          "response:$TOOL",
        )
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun silentAnswerDuringASpokenReply_neitherInterruptsNorStartsATurn() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            fragments("Hello ", "Hello world."),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, FakeStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(answer(FunctionResponseScheduling.SILENT))
      connection.settle()

      assertThat(received.none { it.interrupted }).isTrue()
      assertThat(connection.currentTurn()!!.isCancelled).isFalse()

      tts.release.complete(Unit)
      // The call turn and the reply each end with turn-complete.
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.settle()
      val requestsAfterTheReply = reasoner.requests.size
      connection.sendRealtime(audio(UTTERANCE))
      waitUntil { reasoner.requests.size == 3 }

      assertThat(requestsAfterTheReply).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:$TOOL",
          "user:$FOLLOW_UP",
          "model:Hello world.",
          "response:$TOOL",
          "user:$UTTERANCE",
        )
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun historyEndingInASilentAnswerAfterTheModel_startsNoTurn() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, FakeStt(), FakeTts(), nonBlockingRequest())

      connection.sendHistory(
        listOf(user(UTTERANCE), callContent(), answer(FunctionResponseScheduling.SILENT))
      )
      connection.settle()
      val requestsAfterTheHistory = reasoner.requests.size
      connection.sendRealtime(audio(FOLLOW_UP))
      waitUntil { reasoner.requests.size == 1 }

      assertThat(requestsAfterTheHistory).isEqualTo(0)
      assertThat(reasoner.requests.single().replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
    }

  @Test
  fun historyEndingInASilentAnswerAfterTheUser_answersTheUser() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, FakeStt(), FakeTts(), nonBlockingRequest())

      connection.sendHistory(
        listOf(
          user(UTTERANCE),
          callContent(),
          user(FOLLOW_UP),
          answer(FunctionResponseScheduling.SILENT),
        )
      )
      waitUntil { reasoner.requests.size == 1 }

      assertThat(reasoner.requests.single().replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "user:$FOLLOW_UP", "response:$TOOL")
        .inOrder()

      connection.closeSession()
    }

  @Test
  fun answerMidUtterance_waitsForTheFinalTranscriptAndSharesItsTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(FOLLOW_UP))
      waitBriefly { reasoner.requests.size == 2 }
      connection.settle()

      assertThat(requestsMidUtterance).isEqualTo(1)
      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidALongUtterance_waitsWhilePartialsKeepArriving() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      // Partials keep arriving, each well within the bound, for longer than the bound.
      repeat(12) {
        connection.advance(1.seconds)
        connection.sendRealtime(audio(StepStt.PARTIAL + "and".repeat(it + 1)))
      }
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(FOLLOW_UP))
      waitBriefly { reasoner.requests.size == 2 }
      connection.settle()

      assertThat(requestsMidUtterance).isEqualTo(1)
      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidUtterance_startsItsTurnOnAnEmptyFinalTranscript() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidUtterance).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidUtterance_startsItsTurnWhenTheAudioSegmentEnds() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidUtterance).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterClientActivityStart_waitsForTheActivityEnd() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      // An open activity counts as speech however long the speech-to-text stage stays silent.
      clock.value += SPEECH_WAIT_TIMEOUT * 2
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsMidActivity = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidActivity).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDuringAnOpenActivity_waitsPastTheBoundForTheActivityEnd() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The user pauses within the activity for longer than the bound.
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()
      val requestsMidActivity = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidActivity).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDuringAnEndlessActivity_startsItsTurnAtTheCap() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      // Step across each bound; the activity stays open, so the turn waits until the 15 s cap.
      connection.advance(SPEECH_WAIT_TIMEOUT)
      connection.advance(SPEECH_WAIT_TIMEOUT)
      connection.advance(SPEECH_WAIT_TIMEOUT - 1.milliseconds)
      val requestsBeforeTheCap = reasoner.requests.size
      connection.advance(1.milliseconds)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsBeforeTheCap).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterDuplicateActivityStart_startsItsTurnWhenTheActivityEnds() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // Two ActivityStart signals without an ActivityEnd between them open only one activity.
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsMidActivity = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidActivity).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun deferralArmedDuringAnActivity_waitsAFullBoundAfterTheActivityEnds() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val stt = GatedStt(segments = 1)
      val connection = connect(reasoner, stt, FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio("uh"))
      withTimeout(5.seconds) { stt.transcribing[0].await() }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The activity ends before the armed bound would; its transcript is still pending.
      connection.advance(SPEECH_WAIT_TIMEOUT - 2.seconds)
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      connection.settle()
      connection.advance(3.seconds)
      connection.settle()
      val requestsWhileTranscribing = reasoner.requests.size
      stt.release[0].complete(Unit)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsWhileTranscribing).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterAnActivityRestartedBeforeItsEndIsRead_waitsForTheNewActivity() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val stt = GatedStt(segments = 1)
      val connection = connect(reasoner, stt, FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio("uh"))
      withTimeout(5.seconds) { stt.transcribing[0].await() }
      // The next activity starts while the first segment's end is still unread.
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      connection.sendRealtime(RealtimeInput.ActivityStart)
      stt.release[0].complete(Unit)
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsMidActivity = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidActivity).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerBeforeTheSecondActivityEnds_waitsForThatActivitysSpeech() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val stt = GatedStt(segments = 2)
      val connection = connect(reasoner, stt, FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio("uh"))
      withTimeout(5.seconds) { stt.transcribing[0].await() }
      // A second whole activity is queued while the first segment is still being transcribed.
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio("and"))
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      stt.release[0].complete(Unit)
      withTimeout(5.seconds) { stt.transcribing[1].await() }
      connection.settle()
      val requestsDuringTheSecondSegment = reasoner.requests.size
      stt.release[1].complete(Unit)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsDuringTheSecondSegment).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerQueuedBeforeAPartialDuringASpokenReply_waitsForTheUtterance() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // The answer queues a turn; then the user starts speaking without an onset event.
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendRealtime(audio(StepStt.PARTIAL + "wait"))
      connection.settle()
      tts.release.complete(Unit)
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(UTTERANCE))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$UTTERANCE")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerQueuedBeforeABargeIn_startsAfterTheUtteranceInsteadOfBeingDropped() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // A wordless barge-in cuts the reply and drops the turn the answer queued.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      val requestsAfterTheBargeIn = reasoner.requests.size
      connection.advance(SPEECH_WAIT_TIMEOUT)
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(received.any { it.interrupted }).isTrue()
      assertThat(requestsAfterTheBargeIn).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().last()).isEqualTo("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnQueuedBeforeAWordlessBargeIn_startsAfterTheUtterance() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(THOUGHT_OVER)), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(user(FOLLOW_UP))
      // The user heard the reply; a wordless barge-in drops the turn queued for the typed text.
      clock.value += 1.seconds
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(received.any { it.interrupted }).isTrue()
      assertThat(requestsMidUtterance).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("model:$THOUGHT_OVER", "user:$FOLLOW_UP")
        .inOrder()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun userTurnCutUnheardByALongUtterance_waitsPastTheCapForItsEnd() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(modelText(THOUGHT_OVER)), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendRealtime(audio(StepStt.ONSET))
      // The user keeps talking past the cap, so the cut turn waits for the final transcript.
      connection.speakPartials(steps = 5)
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(UTTERANCE))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$FOLLOW_UP", "user:$UTTERANCE")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun userTurnRestartedByTheQuietTimeout_waitsPastTheCapWhenCutAgain() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(THOUGHT_OVER)), listOf(modelText(THOUGHT_OVER))))
      val connection = connect(reasoner, StepStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      // A noisy onset with no end cuts the reply unheard, and the quiet timeout restarts the turn.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.advance(SPEECH_WAIT_TIMEOUT)
      waitBriefly { reasoner.requests.size == 2 }
      connection.settle()
      // Another onset cuts the restarted reply unheard, and the user talks past the cap.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(FOLLOW_UP))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$UTTERANCE", "user:$FOLLOW_UP")
        .inOrder()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun userTurnRestartedAfterAWordlessBargeIn_waitsPastTheCapWhenCutAgain() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(THOUGHT_OVER)), listOf(modelText(THOUGHT_OVER))))
      val connection = connect(reasoner, StepStt(), tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      // A wordless barge-in cuts the reply unheard, and the utterance's end restarts the turn.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 2 }
      connection.settle()
      // Another onset cuts the restarted reply unheard, and the user talks past the cap.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(FOLLOW_UP))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$UTTERANCE", "user:$FOLLOW_UP")
        .inOrder()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDeferredBeforeAUserTurnIsCut_startsAtItsCap() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      // The answer is deferred mid-utterance, then an onset cuts the typed turn unheard.
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)

      // The answer's cap passes mid-utterance, and the restarted turn answers both.
      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$FOLLOW_UP", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDeferredBeforeAnEndlessActivityCutsAUserTurn_startsAtItsCap() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      // The answer is deferred mid-utterance, then an activity that never ends cuts the typed turn.
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      repeat(8) { connection.advance(5.seconds) }
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$FOLLOW_UP", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnQueuedBehindAnUnheardAnswerTurn_startsAtTheAnswersCapWhenCut() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendContent(user(FOLLOW_UP))
      // An onset cuts the answer's turn unheard and drops the typed turn queued behind it.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)

      // The answer's cap passes mid-utterance, and the restarted turn answers both.
      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerJoiningACutUserTurn_startsItAtTheAnswersCap() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      // An onset cuts the typed turn unheard, and an answer joins its wait 4 seconds later.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.advance(4.seconds)
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      for (step in 2..4) {
        connection.advance(4.seconds)
        connection.sendRealtime(audio(StepStt.PARTIAL + "uh".repeat(step)))
        connection.settle()
      }
      val requestsBeforeTheCap = reasoner.requests.size
      for (step in 5..6) {
        connection.advance(4.seconds)
        connection.sendRealtime(audio(StepStt.PARTIAL + "uh".repeat(step)))
        connection.settle()
      }

      // The answer's cap, 15 seconds after it joined, passes mid-utterance.
      assertThat(requestsBeforeTheCap).isEqualTo(2)
      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$FOLLOW_UP", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDeferredAfterAnUncappedUserDeferral_stillStartsAtTheCap() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(modelText(THOUGHT_OVER)),
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      // First deferral is an uncapped user turn cut unheard.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendRealtime(audio(StepStt.END))
      waitUntil { received.any { it.turnComplete == true } }
      // Later than the first deferral, so a stale start time would cap this one early.
      connection.advance(10.seconds)
      // A later WHEN_IDLE answer starts a fresh deferral that must still be capped at 15 s.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.speakPartials(steps = 3)
      val requestsBeforeTheCap = reasoner.requests.size
      connection.advance(3.seconds)
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsBeforeTheCap).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().last()).isEqualTo("response:$TOOL")

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerSharingAUserTurnCutWhileThinking_startsAfterTheBargeIn() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      connection.settle()
      // The answer waits for the final transcript, whose turn then answers both.
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendRealtime(audio(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      // A wordless onset cuts that turn before it speaks.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerTurnQueuedBehindAReply_waitsForAPartialThatArrivesBeforeItStarts() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      val replyTurn = connection.currentTurn()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The yield lets the reply end, so the partial lands just before the answer's turn starts.
      clock.value += 1.seconds
      tts.release.complete(Unit)
      yield()
      connection.sendRealtime(audio(StepStt.PARTIAL + "wait"))
      waitUntil { received.count { it.turnComplete == true } >= 2 }
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      // The answer's turn was launched before the partial was read.
      assertThat(connection.currentTurn()).isNotSameInstanceAs(replyTurn)
      connection.sendRealtime(audio(UTTERANCE))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$UTTERANCE")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnAndPartialBeforeAnAnswerTurnStarts_keepItsCapWhenCut() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // The answer queues a turn, and typed text and then a partial land before that turn starts.
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      val typing = launch { connection.sendContent(user(FOLLOW_UP)) }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      typing.join()
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)

      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()
      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnJoiningAnAnswerTurnBeforeItStarts_startsAtTheCapWhenCut() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      val callTurn = connection.currentTurn()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The yield launches the answer's turn, so the typed text joins it before it starts.
      yield()
      assertThat(connection.currentTurn()).isNotSameInstanceAs(callTurn)
      assertThat(reasoner.requests).hasSize(1)
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendRealtime(audio(StepStt.ONSET))
      // The user keeps talking past the cap, which the cut turn keeps for its answer.
      connection.speakPartials(steps = 5)

      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()
      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerJoiningATypedTurnBeforeItStarts_startsAtItsCapWhenCut() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      val callTurn = connection.currentTurn()
      connection.sendContent(user(FOLLOW_UP))
      // The yield launches the typed turn, so the answer joins it before it starts.
      yield()
      assertThat(connection.currentTurn()).isNotSameInstanceAs(callTurn)
      assertThat(reasoner.requests).hasSize(1)
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)

      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("user:$FOLLOW_UP", "response:$TOOL")
        .inOrder()
      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDeferredBeforeAnInterruptingAnswersTurnStarts_startsAtItsCapWhenCut() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(twoCalls()), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      val callTurn = connection.currentTurn()
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      // The yield launches the interrupting answer's turn, so the next answer defers into it.
      yield()
      assertThat(connection.currentTurn()).isNotSameInstanceAs(callTurn)
      assertThat(reasoner.requests).hasSize(1)
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE, id = "fc-2"))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 5)

      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "response:$TOOL")
      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerLongAfterANoisyOnset_startsATurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // An onset that was only noise, followed by a long silence with no final transcript.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      clock.value += SPEECH_WAIT_TIMEOUT * 2
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      waitBriefly { reasoner.requests.size == 2 }

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidAnEndlessUtterance_startsItsTurnAtTheTotalCap() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // Background talk keeps sending partials, each within the bound, and never a final.
      connection.speakPartials(steps = 3)
      val requestsBeforeTheCap = reasoner.requests.size
      connection.advance(3.seconds)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsBeforeTheCap).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun turnStartedByTheCapDuringAReply_startsDespiteSpeechThatFollows() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // Partials within the bound reach the cap during the reply, then the user keeps talking.
      connection.advancePartialsToDeferralCap()
      connection.sendRealtime(audio(StepStt.PARTIAL + "still"))
      connection.settle()
      tts.release.complete(Unit)

      waitBriefly { reasoner.requests.size == 3 }

      connection.closeSession()
      reader.join()
    }

  @Test
  fun turnReleasedByAnEmptyFinalDuringAReply_waitsForSpeechThatFollows() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The utterance ends and releases the turn, then the user speaks again before it starts.
      connection.sendRealtime(audio(StepStt.END))
      connection.sendRealtime(audio(StepStt.PARTIAL + "wait"))
      connection.settle()
      tts.release.complete(Unit)
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(UTTERANCE))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun turnReleasedByTheBoundDuringAReply_waitsForSpeechThatFollows() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The bound releases the turn, then the user speaks again before it starts.
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.sendRealtime(audio(StepStt.PARTIAL + "wait"))
      connection.settle()
      tts.release.complete(Unit)
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun bargeInWhileThinkingForAnAnswer_defersThatAnswersTurn() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      withTimeout(5.seconds) { reasoner.thinking.await() }
      // A wordless onset cuts the answer's turn before it speaks.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests[2].replayed().last()).isEqualTo("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerWhileAFinishedActivityIsTranscribed_waitsForItsTranscript() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val stt = GatedStt(segments = 1)
      val connection = connect(reasoner, stt, FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio("uh"))
      withTimeout(5.seconds) { stt.transcribing[0].await() }
      // A long activity ends, and the answer arrives while its transcript is still pending.
      clock.value += SPEECH_WAIT_TIMEOUT * 2
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val requestsWhileTranscribing = reasoner.requests.size
      stt.release[0].complete(Unit)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsWhileTranscribing).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerBehindAQueuedTypedTurn_defersNoTurnOfItsOwn() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = readAsTheLiveFlow(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // The typed turn queues the next turn, which will answer the later answer too.
      connection.sendContent(user(UTTERANCE))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      waitUntil { connection.speechPending }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()

      // No deferral timer ran, so nothing ended the user's speech.
      assertThat(connection.speechPending).isTrue()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun handoverWhileATurnIsDeferred_keepsWaitingForTheSpeech() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = readAsTheLiveFlow(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      waitUntil { connection.speechPending }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      val end = CompletableDeferred<Unit>()
      connection.startHandover(end)
      connection.settle()
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()

      // The handover keeps its own wait for the speech, and no turn starts.
      assertThat(end.isCompleted).isFalse()
      assertThat(reasoner.requests).hasSize(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun handoverDuringSpeechWithinTheBound_queuesTheReplyEndAfterTheRemainingQuiet() =
    runBlocking<Unit> {
      val connection = connect(ScriptedReasoner(), StepStt(), FakeTts())
      val reader = collectInto(connection, mutableListOf())

      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      // Speech started less than SPEECH_WAIT_TIMEOUT ago; 1 second of quiet remains.
      clock.value += SPEECH_WAIT_TIMEOUT - 1.seconds
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)
      connection.settle()
      connection.advance(1.seconds - 1.milliseconds)
      val queuedBeforeQuietEnd = replyEndQueued.isCompleted
      connection.advance(1.milliseconds)
      waitBriefly { replyEndQueued.isCompleted }

      assertThat(queuedBeforeQuietEnd).isFalse()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterAHandover_defersNoTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = readAsTheLiveFlow(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      waitUntil { connection.speechPending }
      val end = CompletableDeferred<Unit>()
      connection.startHandover(end)
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()

      assertThat(end.isCompleted).isFalse()
      assertThat(reasoner.requests).hasSize(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnDuringASpokenReply_dropsTheDeferredTurn() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = readAsTheLiveFlow(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // Partials do not interrupt the reply, so the answer is deferred while it plays.
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      // The typed turn will answer the deferred answer too, so its timer must not end new speech.
      connection.sendContent(user(UTTERANCE))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      waitUntil { connection.speechPending }
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()

      assertThat(connection.speechPending).isTrue()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun cappedTurnQueuedBehindAReply_startsAfterABargeInThatCutsTheReply() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // Partials within the bound reach the cap, which queues the answer's turn behind the reply.
      connection.advancePartialsToDeferralCap()
      // A wordless barge-in cuts the reply and drops the queued turn.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(received.any { it.interrupted }).isTrue()
      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed()).contains("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun cappedTurnCutWhileThinking_startsAfterTheBargeIn() =
    runBlocking<Unit> {
      val reasoner = GatedReasoner(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER)))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The cap starts the answer's turn, and a wordless onset cuts it before it speaks.
      connection.advancePartialsToDeferralCap()
      withTimeout(5.seconds) { reasoner.thinking.await() }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(reasoner.canceled).isTrue()
      assertThat(reasoner.requests[2].replayed().last()).isEqualTo("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerTurnCutAfterItsFirstAudioButBeforeAWordPlays_startsAfterTheBargeIn() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      withTimeout(5.seconds) { tts.speaking.await() }
      // The answer's reply has audio out, but no word of it has played yet.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio(StepStt.END))
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(received.any { it.interrupted }).isTrue()
      assertThat(requestsMidUtterance).isEqualTo(2)
      assertThat(reasoner.requests[2].replayed().last()).isEqualTo("response:$TOOL")

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerTurnCutAfterTheUserHeardIt_isNotRepeated() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      withTimeout(5.seconds) { tts.speaking.await() }
      // The whole reply has played when the wordless onset cuts it.
      clock.value += 150.seconds
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendRealtime(audio(StepStt.END))
      connection.settle()

      assertThat(received.any { it.interrupted }).isTrue()
      assertThat(reasoner.requests).hasSize(2)

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun secondAnswerMidUtterance_keepsTheCapOfTheFirst() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(twoCalls()), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // Partials keep the utterance going; the second answer arrives with the first of them.
      for (step in 1..3) {
        connection.advance(4.seconds)
        connection.sendRealtime(audio(StepStt.PARTIAL + "uh".repeat(step)))
        if (step == 1) {
          connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE, id = "fc-2"))
        }
        connection.settle()
      }
      val requestsBeforeTheCap = reasoner.requests.size
      connection.advance(3.seconds)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsBeforeTheCap).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnQueuedBeforeAnAnswer_startsDespiteSpeechThatFollows() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // A typed turn and then an answer queue the next turn before the user starts speaking.
      connection.sendContent(user(UTTERANCE))
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      tts.release.complete(Unit)

      waitBriefly { reasoner.requests.size == 3 }

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerBehindAQueuedCappedTurn_defersNoTurnOfItsOwn() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(twoCalls()), listOf(modelText(THOUGHT_OVER)), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = readAsTheLiveFlow(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The cap queues the first answer's turn behind the reply.
      connection.advancePartialsToDeferralCap()
      // The queued turn will answer the second answer too.
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      waitUntil { connection.speechPending }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE, id = "fc-2"))
      connection.settle()
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()

      // No deferral timer ran, so nothing ended the user's speech.
      assertThat(connection.speechPending).isTrue()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun userTurnQueuedAsAnActivityStarts_waitsPastTheCapForTheActivityEnd() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      // On an idle connection, the typed turn queues its turn and the activity starts first.
      connection.settle()
      connection.sendContent(user(UTTERANCE))
      connection.sendRealtime(RealtimeInput.ActivityStart)
      repeat(4) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      val requestsMidActivity = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 1 }

      assertThat(requestsMidActivity).isEqualTo(0)
      assertThat(received.filter { it.interrupted }).isEmpty()
      assertThat(reasoner.requests[0].replayed()).containsExactly("user:$UTTERANCE")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnQueuedBehindAReply_waitsOutSpeechStartingAsTheReplyEnds() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val stt = GatedOnsetStt()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(THOUGHT_OVER)), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, stt, tts)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(user(FOLLOW_UP))
      connection.sendRealtime(audio("uh"))
      withTimeout(5.seconds) { stt.heard.await() }
      // The reply has played; it ends, and the onset lands before the queued turn starts.
      clock.value += 1.seconds
      tts.release.complete(Unit)
      stt.onset.complete(Unit)
      waitUntil { received.any { it.turnComplete == true } }
      connection.settle()
      val requestsMidUtterance = reasoner.requests.size
      connection.sendRealtime(audio("and"))
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidUtterance).isEqualTo(1)
      assertThat(received.filter { it.interrupted }).isEmpty()
      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("model:$THOUGHT_OVER", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun cappedTurnQueuedAsAnActivityStarts_startsWithoutWaitingAgain() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.speakPartials(steps = 3)
      // The yield lets the cap queue the answer's turn, and an activity starts before it does.
      wake(3.seconds)
      yield()
      assertThat(reasoner.requests).hasSize(1)
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(received.filter { it.interrupted }).isEmpty()
      assertThat(reasoner.requests[1].replayed().last()).isEqualTo("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun typedTurnJoiningACappedTurnAsAnActivityStarts_startsWithoutWaitingAgain() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.speakPartials(steps = 3)
      // The cap queues the answer's turn, and typed text joins it before an activity starts.
      wake(3.seconds)
      yield()
      assertThat(reasoner.requests).hasSize(1)
      connection.sendContent(user(FOLLOW_UP))
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(received.filter { it.interrupted }).isEmpty()
      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerTurnQueuedAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // The answer queues its turn, and an endless activity starts before that turn does.
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendRealtime(RealtimeInput.ActivityStart)
      repeat(2) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      val requestsBeforeTheCap = reasoner.requests.size
      repeat(2) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsBeforeTheCap).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed().last()).isEqualTo("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAndTypedTurnQueuedAsAnActivityStarts_startAtTheAnswersCap() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // An answer and typed text share a queued turn, and an endless activity starts first.
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendContent(user(FOLLOW_UP))
      connection.sendRealtime(RealtimeInput.ActivityStart)
      repeat(2) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      val requestsBeforeTheCap = reasoner.requests.size
      repeat(2) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsBeforeTheCap).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun deferredAnswerAbsorbedByATypedTurn_startsAtItsCapWhenAnActivityStartsAsTheReplyEnds() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // The answer is deferred mid-utterance, and typed text replaces that deferral with a turn.
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.sendContent(user(UTTERANCE))
      // The yield lets the reply end, and an endless activity starts before the turn does.
      clock.value += 1.seconds
      tts.release.complete(Unit)
      yield()
      connection.sendRealtime(RealtimeInput.ActivityStart)
      repeat(2) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      val requestsBeforeTheCap = reasoner.requests.size
      repeat(2) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsBeforeTheCap).isEqualTo(2)
      assertThat(received.filter { it.interrupted }).isEmpty()
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("response:$TOOL", "user:$UTTERANCE")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerJoiningAQueuedTypedTurnMidUtterance_startsAtItsCapWhenCut() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), tts, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // Typed text queues the next turn, and an answer joins it mid-utterance.
      connection.sendContent(user(UTTERANCE))
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      // The user heard the reply; an onset cuts it and drops the queued turn.
      clock.value += 1.seconds
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.speakPartials(steps = 3)
      val requestsBeforeTheCap = reasoner.requests.size
      connection.speakPartials(steps = 2)

      assertThat(received.any { it.interrupted }).isTrue()
      assertThat(requestsBeforeTheCap).isEqualTo(2)
      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("user:$UTTERANCE", "response:$TOOL")
        .inOrder()

      tts.release.complete(Unit)
      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerHeldBehindAnAwaitedCallAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val held = answer(FunctionResponseScheduling.WHEN_IDLE)

      val requests = requestsResumingATurn(held) { sendContent(user(FOLLOW_UP)) }

      assertThat(requests).containsExactly(2, 3).inOrder()
    }

  @Test
  fun answersTurnResumedByAnAwaitedAnswerAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val requests = requestsResumingATurn {
        sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      }

      assertThat(requests).containsExactly(2, 3).inOrder()
    }

  @Test
  fun cappedTurnResumedByAnAwaitedAnswerAsAnActivityStarts_startsAtANewCap() =
    runBlocking<Unit> {
      val requests = requestsResumingATurn {
        sendRealtime(RealtimeInput.ActivityStart)
        sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
        repeat(4) { advance(SPEECH_WAIT_TIMEOUT) }
        sendRealtime(RealtimeInput.ActivityEnd)
      }

      assertThat(requests).containsExactly(2, 3).inOrder()
    }

  /**
   * [requestsAnswering] for the awaited answer resuming the turn [startTurn] began, after [held].
   */
  private suspend fun CoroutineScope.requestsResumingATurn(
    held: Content? = null,
    startTurn: suspend CascadeLiveConnection.() -> Unit,
  ): List<Int> {
    val lookup = call(LOOKUP, emptyMap(), id = "lookup-1")
    val turns = listOf(call(TOOL, emptyMap()), lookup, modelText(ANSWER))
    return requestsAnswering(lookupAnswer(), turns, awaitedLookupRequest()) {
      startTurn()
      settle()
      held?.let { sendContent(it) }
    }
  }

  @Test
  fun answerJoiningAnAwaitedOneAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val requests =
        requestsWithAnAwaitedAnswer(awaitedLookupRequest(), FunctionResponseScheduling.WHEN_IDLE)

      assertThat(requests).containsExactly(1, 2).inOrder()
    }

  @Test
  fun longRunningAnswerJoiningAnAwaitedOneAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val tools = listOf(DummyTool(name = TOOL, isLongRunning = true), DummyTool(name = LOOKUP))

      val requests = requestsWithAnAwaitedAnswer(LlmRequest(toolsDict = tools), scheduling = null)

      assertThat(requests).containsExactly(1, 2).inOrder()
    }

  @Test
  fun silentAnswerJoiningAnAwaitedOneAsAnActivityStarts_addsNoCap() =
    runBlocking<Unit> {
      val requests =
        requestsWithAnAwaitedAnswer(awaitedLookupRequest(), FunctionResponseScheduling.SILENT)

      assertThat(requests).containsExactly(1, 1).inOrder()
    }

  @Test
  fun interruptingAnswerJoiningAnAwaitedOneAsAnActivityStarts_addsNoCap() =
    runBlocking<Unit> {
      val requests =
        requestsWithAnAwaitedAnswer(awaitedLookupRequest(), FunctionResponseScheduling.INTERRUPT)

      assertThat(requests).containsExactly(1, 1).inOrder()
    }

  /**
   * The model requests sent before and after the deferral cap when an answer to [TOOL] with
   * [scheduling] joins the awaited one to [LOOKUP] and an endless activity starts before their
   * turn.
   */
  private suspend fun CoroutineScope.requestsWithAnAwaitedAnswer(
    request: LlmRequest,
    scheduling: FunctionResponseScheduling?,
  ): List<Int> {
    val calls =
      listOf(FunctionCall(id = "fc-1", name = TOOL), FunctionCall(id = "lookup-1", name = LOOKUP))
    val callTurn =
      LlmResponse(
        content = Content(role = Role.MODEL, parts = calls.map { Part(functionCall = it) })
      )
    return requestsAnswering(lookupAnswer(), listOf(callTurn, modelText(ANSWER)), request) {
      sendContent(answer(scheduling))
    }
  }

  @Test
  fun answerSentWithTypedTextAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val idle = FunctionResponseScheduling.WHEN_IDLE
      val typed = user(FOLLOW_UP)
      val requests = requestsAnswering(typed.copy(parts = typed.parts + answerPart(idle, "fc-1")))

      assertThat(requests).containsExactly(1, 2).inOrder()
    }

  @Test
  fun answerSentWithAnInterruptingOneAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val requests =
        requestsAnswering(
          answers(FunctionResponseScheduling.INTERRUPT, FunctionResponseScheduling.WHEN_IDLE)
        )

      assertThat(requests).containsExactly(1, 2).inOrder()
    }

  @Test
  fun interruptingAnswerQueuedAsAnActivityStarts_waitsPastTheCap() =
    runBlocking<Unit> {
      val requests = requestsAnswering(answer(FunctionResponseScheduling.INTERRUPT))

      assertThat(requests).containsExactly(1, 1).inOrder()
    }

  @Test
  fun historyEndingInAnAnswerAndTypedTextAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val reader = collectInto(connection, mutableListOf())

      connection.sendHistory(
        listOf(
          user(UTTERANCE),
          callContent(),
          answer(FunctionResponseScheduling.WHEN_IDLE),
          user(FOLLOW_UP),
        )
      )
      val requests = connection.requestsAroundTheCap(reasoner)

      assertThat(requests).containsExactly(0, 1).inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answersTurnCutWhileThinkingByAnInterruptingOneAsAnActivityStarts_startsAtItsCap() =
    runBlocking<Unit> {
      val requests =
        requestsAnswering(answer(FunctionResponseScheduling.INTERRUPT)) {
          sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
          // Launches the answer's turn, which is cut before it sends its request.
          yield()
          assertThat(currentTurn()?.isActive).isTrue()
        }

      assertThat(requests).containsExactly(1, 2).inOrder()
    }

  @Test
  fun answersReplyCutByAnInterruptingOneAsAnActivityStarts_startsAtItsCapUnlessHeard() =
    runBlocking<Unit> {
      for ((played, requestsAfterTheCap) in listOf(Duration.ZERO to 3, 1.seconds to 2)) {
        val tts = SingleWordGatedTts()
        val requests =
          requestsAnswering(answer(FunctionResponseScheduling.INTERRUPT), tts = tts) {
            sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
            withTimeout(5.seconds) { tts.speaking.await() }
            clock.value += played
          }

        assertThat(requests).containsExactly(2, requestsAfterTheCap).inOrder()
      }
    }

  /**
   * Request counts around the cap when an endless activity starts before the turn for [input], sent
   * once the first of [turns] made its calls and [beforeInput] ran.
   */
  private suspend fun CoroutineScope.requestsAnswering(
    input: Content,
    turns: List<LlmResponse> = listOf(call(TOOL, emptyMap()), modelText(ANSWER)),
    request: LlmRequest = nonBlockingRequest(),
    tts: TextToSpeech = FakeTts(),
    beforeInput: suspend CascadeLiveConnection.() -> Unit = {},
  ): List<Int> {
    val reasoner = ScriptedReasoner(turns.map { listOf(it) })
    val connection = connect(reasoner, StepStt(), tts, request)
    val received = mutableListOf<LlmResponse>()
    val reader = collectInto(connection, received)

    connection.sendContent(user(UTTERANCE))
    waitUntil { received.any { it.hasCall() } }
    connection.beforeInput()
    connection.sendContent(input)
    val requests = connection.requestsAroundTheCap(reasoner)

    connection.closeSession()
    reader.join()
    return requests
  }

  /** Starts an endless activity; returns [reasoner]'s request counts before and after the cap. */
  private suspend fun CascadeLiveConnection.requestsAroundTheCap(
    reasoner: ScriptedReasoner
  ): List<Int> {
    sendRealtime(RealtimeInput.ActivityStart)
    repeat(2) { advance(SPEECH_WAIT_TIMEOUT) }
    val beforeTheCap = reasoner.requests.size
    repeat(2) { advance(SPEECH_WAIT_TIMEOUT) }
    return listOf(beforeTheCap, reasoner.requests.size)
  }

  @Test
  fun awaitedAnswerQueuedAsAnActivityStarts_waitsPastTheCapForTheActivityEnd() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call(LOOKUP, emptyMap(), id = "lookup-1")), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, StepStt(), FakeTts(), awaitedLookupRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      // The awaited response only resumes the user's turn, so that turn waits like typed input.
      connection.sendContent(lookupAnswer())
      connection.sendRealtime(RealtimeInput.ActivityStart)
      repeat(4) { connection.advance(SPEECH_WAIT_TIMEOUT) }
      val requestsMidActivity = reasoner.requests.size
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsMidActivity).isEqualTo(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun userTurnQueuedAsAnActivityStartsForAListenOnlyAgent_startsAtOnce() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), tts = null)
      val reader = collectInto(connection, mutableListOf())

      connection.settle()
      connection.sendContent(user(UTTERANCE))
      connection.sendRealtime(RealtimeInput.ActivityStart)
      waitBriefly { reasoner.requests.size == 1 }

      connection.closeSession()
      reader.join()
    }

  @Test
  fun onsetWhileListeningWithNoTurnQueued_neitherInterruptsNorStartsATurn() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)

      assertThat(received.filter { it.interrupted }).isEmpty()
      assertThat(reasoner.requests).hasSize(1)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterATypedTurnEndedANoisyOnset_startsATurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // An onset that was only noise, then a typed turn.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(user(FOLLOW_UP))
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()

      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidUtterance_startsItsTurnAfterTheBoundWhenNoSpeechFollows() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      // An onset that was only noise: no transcript follows.
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      connection.advance(SPEECH_WAIT_TIMEOUT - 1.milliseconds)
      connection.settle()
      val requestsWithinTheBound = reasoner.requests.size
      connection.advance(1.milliseconds)
      waitBriefly { reasoner.requests.size == 2 }

      assertThat(requestsWithinTheBound).isEqualTo(1)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterTheBoundEndedANoisyOnset_startsATurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(twoCalls()), listOf(modelText(ANSWER)), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      connection.advance(SPEECH_WAIT_TIMEOUT)
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE, id = "fc-2"))
      connection.settle()

      assertThat(reasoner.requests).hasSize(3)

      connection.closeSession()
      reader.join()
    }

  @Test
  fun deferredTurnStartedByTheBound_letsAHandoverSkipTheSpeechWait() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = readAsTheLiveFlow(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      waitUntil { connection.speechPending }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      connection.advance(SPEECH_WAIT_TIMEOUT)
      waitBriefly { reasoner.requests.size == 2 }
      val end = CompletableDeferred<Unit>()
      connection.startHandover(end)

      // Without the bound's end of the utterance, the handover would wait a full bound of its own.
      waitBriefly { end.isCompleted }

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidUtterance_deferredTurnIsDroppedWhenAnotherTurnAnswersIt() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      // A typed turn is answered at once, and its request carries the deferred answer.
      connection.sendContent(user(FOLLOW_UP))
      waitUntil { reasoner.requests.size == 2 }
      connection.advance(SPEECH_WAIT_TIMEOUT * 2)
      connection.settle()

      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL", "user:$FOLLOW_UP")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerDeferredDuringATurnThatEndsInAnAwaitedCall_waitsForThatCallsResponse() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val checking =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(text = "Let me check. "),
                  Part(functionCall = FunctionCall(id = "lookup-1", name = LOOKUP)),
                ),
            )
        )
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText("Let me check. ", partial = true), checking),
            listOf(modelText(ANSWER)),
          )
        )
      val request =
        nonBlockingRequest()
          .copy(toolsDict = listOf(DummyTool(name = TOOL), DummyTool(name = LOOKUP)))
      val connection = connect(reasoner, StepStt(), tts, request)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      // A partial transcript does not interrupt the spoken reply.
      connection.sendRealtime(audio(StepStt.PARTIAL + "uh"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()
      tts.release.complete(Unit)
      waitUntil { received.count { it.hasCall() } == 2 }
      connection.sendRealtime(audio(StepStt.END))
      connection.settle()
      val requestsWhileTheCallIsDue = reasoner.requests.size
      connection.sendContent(
        Content(
          role = Role.USER,
          parts =
            listOf(
              Part(
                functionResponse =
                  FunctionResponse(name = LOOKUP, response = mapOf(), id = "lookup-1")
              )
            ),
        )
      )
      waitBriefly { reasoner.requests.size == 3 }

      assertThat(requestsWhileTheCallIsDue).isEqualTo(2)
      assertThat(reasoner.requests[2].shortResponseTurns()).isEmpty()
      assertThat(reasoner.requests[2].replayed().takeLast(3))
        .containsExactly("call:$LOOKUP", "response:$LOOKUP", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerAfterAFinishedUtterance_startsATurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call(TOOL, emptyMap())),
            listOf(modelText(THOUGHT_OVER)),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      connection.sendRealtime(audio(FOLLOW_UP))
      waitUntil { received.count { it.turnComplete == true } == 2 }
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()

      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[2].replayed().last()).isEqualTo("response:$TOOL")

      connection.closeSession()
      reader.join()
    }

  @Test
  fun interruptingAnswerMidUtterance_startsATurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), FakeTts(), nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.INTERRUPT))
      connection.settle()

      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun awaitedAnswerMidUtterance_resumesTheTurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      // Not declared non-blocking, so the model waits for the answer.
      val request = LlmRequest(toolsDict = listOf(DummyTool(name = TOOL)))
      val connection = connect(reasoner, StepStt(), FakeTts(), request)
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.hasCall() } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()

      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly("user:$UTTERANCE", "call:$TOOL", "response:$TOOL")
        .inOrder()

      connection.closeSession()
      reader.join()
    }

  @Test
  fun answerMidUtteranceToAListenOnlyAgent_startsATurnAtOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call(TOOL, emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, StepStt(), tts = null, nonBlockingRequest())
      val received = mutableListOf<LlmResponse>()
      val reader = collectInto(connection, received)

      connection.sendContent(user(UTTERANCE))
      waitUntil { received.any { it.turnComplete == true } }
      connection.sendRealtime(audio(StepStt.ONSET))
      connection.sendRealtime(audio(StepStt.PARTIAL + "and"))
      connection.settle()
      connection.sendContent(answer(FunctionResponseScheduling.WHEN_IDLE))
      connection.settle()

      assertThat(reasoner.requests).hasSize(2)

      connection.closeSession()
      reader.join()
    }

  /** Polls like [waitUntil], but fails well before [SPEECH_WAIT_TIMEOUT] could start a turn. */
  private suspend fun waitBriefly(predicate: () -> Boolean) {
    withTimeout(1.seconds) { while (!predicate()) delay(10.milliseconds) }
  }

  /**
   * Collects [connection]'s responses into [received], reading and handling each as the live flow
   * would, which tracks the user's speech.
   */
  private fun CoroutineScope.readAsTheLiveFlow(
    connection: CascadeLiveConnection,
    received: MutableList<LlmResponse>,
  ) = launch {
    while (true) {
      var any = false
      connection.receive().collect {
        any = true
        received += it
        connection.onRead(it)
        val unused = connection.onHandled(it)
      }
      if (!any) return@launch
    }
  }

  /**
   * Holds each of its first [segments] audio segments open, signaling [transcribing] once audio
   * arrives, until [release] for that segment completes; each segment then ends with an empty final
   * transcript.
   */
  private class GatedStt(segments: Int) : SpeechToText {
    val transcribing = List(segments) { CompletableDeferred<Unit>() }
    val release = List(segments) { CompletableDeferred<Unit>() }
    private var opened = 0

    override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> = flow {
      val segment = opened++
      audio.collect {
        transcribing.getOrNull(segment)?.complete(Unit)
        release.getOrNull(segment)?.await()
      }
      emit(SttEvent.Transcript("", partial = false))
    }
  }

  /**
   * Signals [heard] at its first audio chunk and reads that chunk as speech onset once [onset]
   * completes; reads each later chunk as an empty final transcript.
   */
  private class GatedOnsetStt : SpeechToText {
    val heard = CompletableDeferred<Unit>()
    val onset = CompletableDeferred<Unit>()

    override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> = flow {
      audio.collect {
        if (heard.complete(Unit)) {
          onset.await()
          emit(SttEvent.SpeechStarted)
        } else {
          emit(SttEvent.Transcript("", partial = false))
        }
      }
    }
  }

  /**
   * Reads each audio chunk as one step of a single utterance: [ONSET] as speech onset, text after
   * [PARTIAL] as an interim transcript, [END] as an empty final transcript, and other text as the
   * final transcript.
   */
  private class StepStt : SpeechToText {
    override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> = flow {
      audio.collect { chunk ->
        val text = chunk.blob.data!!.decodeToString()
        emit(
          when {
            text == ONSET -> SttEvent.SpeechStarted
            text.startsWith(PARTIAL) ->
              SttEvent.Transcript(text.removePrefix(PARTIAL), partial = true)
            text == END -> SttEvent.Transcript("", partial = false)
            else -> SttEvent.Transcript(text, partial = false)
          }
        )
      }
    }

    companion object {
      const val ONSET = "<onset>"
      const val PARTIAL = "<partial>"
      const val END = "<end>"
    }
  }

  /** The model turn calling [TOOL], as a replayed history holds it. */
  private fun callContent() = checkNotNull(call(TOOL, emptyMap()).content)

  /** A request declaring [TOOL] as non-blocking. */
  private fun nonBlockingRequest() =
    LlmRequest(
      config =
        GenerateContentConfig(
          tools =
            listOf(
              Tool(
                functionDeclarations =
                  listOf(
                    FunctionDeclaration(
                      name = TOOL,
                      description = "",
                      behavior = Behavior.NON_BLOCKING,
                    )
                  )
              )
            )
        ),
      toolsDict = listOf(DummyTool(name = TOOL)),
    )

  /** A request declaring [TOOL] as non-blocking and [LOOKUP] as a tool the model waits for. */
  private fun awaitedLookupRequest() =
    nonBlockingRequest().copy(toolsDict = listOf(DummyTool(name = TOOL), DummyTool(name = LOOKUP)))

  /** The response to the [LOOKUP] call. */
  private fun lookupAnswer() =
    Content(
      role = Role.USER,
      parts =
        listOf(
          Part(
            functionResponse = FunctionResponse(name = LOOKUP, response = mapOf(), id = "lookup-1")
          )
        ),
    )

  /** The response, with [scheduling], to the [TOOL] call with [id]. */
  private fun answer(scheduling: FunctionResponseScheduling?, id: String = "fc-1") =
    Content(role = Role.USER, parts = listOf(answerPart(scheduling, id)))

  /**
   * Answers its first request with [first] and its third with [third]. Its second request signals
   * [thinking], replies with [THOUGHT_OVER] once [release] completes, and records whether it was
   * canceled.
   */
  private class GatedReasoner(
    private val first: List<LlmResponse>,
    private val third: List<LlmResponse>,
  ) : Model {
    override val name = "gated"
    val requests = mutableListOf<LlmRequest>()

    // Replays histories the way Gemini takes them, as ScriptedReasoner does.
    override val capabilities: LlmCapabilities
      get() = super.capabilities.copy(deferredFunctionResponses = true)

    val thinking = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    var canceled = false

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
      requests += request
      when (requests.size) {
        1 -> for (response in first) emit(response)
        2 -> {
          thinking.complete(Unit)
          try {
            release.await()
          } catch (e: CancellationException) {
            canceled = true
            throw e
          }
          emit(modelText(THOUGHT_OVER))
        }
        else -> for (response in third) emit(response)
      }
    }
  }

  /** Reads a chunk starting with [BARGE] as speech onset, and any other text as an utterance. */
  private class BargingStt : SpeechToText {
    override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> = flow {
      audio.collect { chunk ->
        var text = chunk.blob.data!!.decodeToString()
        if (text.startsWith(BARGE)) {
          emit(SttEvent.SpeechStarted)
          text = text.removePrefix(BARGE)
        }
        if (text.isNotEmpty()) emit(SttEvent.Transcript(text, partial = false))
      }
    }

    companion object {
      const val BARGE = "<barge>"
    }
  }

  /**
   * Synthesizes every sentence at once, as a real TTS outruns playback, each with [msPerSentence]
   * of audio; then holds its stream open if [hold], else ends it. [trailingMs] adds audio of a next
   * sentence that has no text yet; [failOn] throws instead of synthesizing.
   */
  private class BurstTts(
    msPerSentence: Int,
    private val hold: Boolean = true,
    private val failOn: String? = null,
    trailingMs: Int = 0,
  ) : TextToSpeech {
    val synthesized = mutableListOf<String>()
    val burstDone = CompletableDeferred<Unit>()
    var failed = false
    // 16-bit mono: two bytes per sample.
    private val sentenceBytes = msPerSentence * RATE / 1000 * 2
    private val trailingBytes = trailingMs * RATE / 1000 * 2

    override fun synthesize(text: Flow<String>): Flow<TtsEvent> = flow {
      text.collect { chunk ->
        if (chunk == failOn) {
          failed = true
          throw IllegalStateException("TTS failed")
        }
        synthesized += chunk
        emit(TtsEvent.Audio(AudioChunk(pcm(sentenceBytes))))
        emit(TtsEvent.SpokenOutput(chunk))
      }
      if (trailingBytes > 0) emit(TtsEvent.Audio(AudioChunk(pcm(trailingBytes))))
      burstDone.complete(Unit)
      if (hold) awaitCancellation()
    }

    private fun pcm(bytes: Int) = Blob(mimeType = "audio/pcm;rate=$RATE", data = ByteArray(bytes))

    companion object {
      // Not the connection's default rate, so the durations depend on reading `rate=`.
      const val RATE = 16000
    }
  }

  private fun modelSaid(text: String) =
    Content(role = Role.MODEL, parts = listOf(Part(text = text)))

  companion object {
    private const val TOOL = "slow_tool"
    private const val FOLLOW_UP = "and tomorrow"
    private const val THOUGHT_OVER = "Noted."
    private const val LOOKUP = "lookup"
  }
}
