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
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Covers barge-in on [CascadeLiveConnection]: speech onset during a turn cancels the synthesis
 * still to come and records only what the user heard, whether the onset comes from the STT or as a
 * client activity signal.
 */
class CascadeLiveConnectionBargeInTest {

  private val clock = FakeClock()

  /** A connection driven directly, on the test's thread, with [clock] as its playback clock. */
  private suspend fun connect(reasoner: Model, stt: SpeechToText, tts: TextToSpeech) =
    CascadeLiveConnection(LlmRequest(), reasoner, stt, tts, currentCoroutineContext(), clock::now)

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
}
