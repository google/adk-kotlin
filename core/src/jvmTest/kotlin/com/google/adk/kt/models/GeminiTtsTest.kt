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
import com.google.adk.kt.events.Event
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.PrebuiltVoiceConfig
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.VoiceConfig
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.ClientException
import com.google.genai.kotlin.ServerException
import com.google.genai.kotlin.types.Blob as GenAiBlob
import com.google.genai.kotlin.types.Candidate as GenAiCandidate
import com.google.genai.kotlin.types.Content as GenAiContent
import com.google.genai.kotlin.types.GenerateContentResponse as GenAiGenerateContentResponse
import com.google.genai.kotlin.types.Part as GenAiPart
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Covers [GeminiTts] with the Gemini API faked: each segment is "synthesized" as its UTF-8 bytes,
 * so the audio shows which text was synthesized and in what order it was delivered.
 *
 * The Runner-level tests cover the plain end-to-end path through `CascadeLive` and
 * `InMemoryRunner`, so the other tests here focus on the stage's own behavior.
 */
class GeminiTtsTest {

  private val speech = FakeSpeech()

  private fun tts(minSegmentChars: Int = 50, prefetchSegments: Int = 1): GeminiTts {
    val model =
      Gemini(name = "tts-test", apiKey = "fake-key-for-test").apply {
        speech = this@GeminiTtsTest.speech
      }
    return GeminiTts(model, minSegmentChars = minSegmentChars, prefetchSegments = prefetchSegments)
      .apply {
        retryDelays = listOf(Duration.ZERO, Duration.ZERO)
        maxWarmUpWait = 10.milliseconds
      }
  }

  private suspend fun GeminiTts.speak(vararg deltas: String): List<TtsEvent> =
    synthesize(flowOf(*deltas)).toList()

  @Test
  fun reply_isSpokenSentenceBySentence() =
    runBlocking<Unit> {
      // A sentence split across text deltas, as streamed by models.
      val events = tts().speak("Hello there. How ", "are you?")

      assertThat(speech.texts).containsExactly("Hello there.", "How are you?").inOrder()
      assertThat(events)
        .containsExactly(
          audio("Hello there."),
          TtsEvent.SpokenOutput("Hello there. "),
          audio("How are you?"),
          TtsEvent.SpokenOutput("How are you?"),
        )
        .inOrder()
    }

  @Test
  fun audio_keepsReplyOrderWhenALaterSegmentIsReadyFirst() =
    runBlocking<Unit> {
      speech.held["One."] = CompletableDeferred()
      val speaking = async { tts().speak("One. Two.") }
      waitUntil { "Two." in speech.closed }

      speech.held.getValue("One.").complete(Unit)

      assertThat(speaking.await())
        .containsExactly(
          audio("One."),
          TtsEvent.SpokenOutput("One. "),
          audio("Two."),
          TtsEvent.SpokenOutput("Two."),
        )
        .inOrder()
    }

  @Test
  fun prefetch_boundsTheSegmentsSynthesizedAhead() =
    runBlocking<Unit> {
      speech.held["One."] = CompletableDeferred()
      val speaking = async {
        tts(minSegmentChars = 0, prefetchSegments = 1).speak("One. Two. Three.")
      }
      waitUntil { speech.texts.size == 2 }
      repeat(10) { yield() }

      assertThat(speech.texts).containsExactly("One.", "Two.").inOrder()
      speech.held.getValue("One.").complete(Unit)
      speaking.await()
      assertThat(speech.texts).containsExactly("One.", "Two.", "Three.").inOrder()
    }

  @Test
  fun noPrefetch_synthesizesOneSegmentAtATime() =
    runBlocking<Unit> {
      speech.held["One."] = CompletableDeferred()
      val speaking = async { tts(prefetchSegments = 0).speak("One. Two.") }
      waitUntil { speech.texts == listOf("One.") }
      repeat(10) { yield() }

      assertThat(speech.texts).containsExactly("One.")
      speech.held.getValue("One.").complete(Unit)
      speaking.await()
      assertThat(speech.texts).containsExactly("One.", "Two.").inOrder()
    }

  @Test
  fun largestPrefetch_stillSpeaks() =
    runBlocking<Unit> {
      val events = tts(minSegmentChars = 0, prefetchSegments = Int.MAX_VALUE).speak("One. Two.")

      assertThat(speech.texts).containsExactly("One.", "Two.").inOrder()
      assertThat(events.filterIsInstance<TtsEvent.SpokenOutput>()).hasSize(2)
    }

  @Test
  fun cancellingBetweenChunks_dropsTheRestOfTheReply() =
    runBlocking<Unit> {
      speech.preamble += l16("Start.")
      speech.held["Two."] = CompletableDeferred()
      val events = mutableListOf<TtsEvent>()

      // Cancels on the first chunk while this segment has audio left and the next synthesizes.
      val reading = launch {
        tts().synthesize(flowOf("One. Two.")).collect {
          events += it
          waitUntil { "Two." in speech.texts }
          this@launch.cancel()
        }
      }
      reading.join()

      assertThat(events).containsExactly(audio("Start."))
      assertThat(speech.closed).contains("Two.")
    }

  @Test
  fun stoppingEarly_alsoStopsReadingTheText() =
    runBlocking<Unit> {
      val textStopped = CompletableDeferred<Unit>()
      val text = flow {
        try {
          emit("One. ")
          awaitCancellation()
        } finally {
          textStopped.complete(Unit)
        }
      }

      tts().synthesize(text).first { it is TtsEvent.SpokenOutput }

      assertThat(textStopped.isCompleted).isTrue()
    }

  @Test
  fun shortSentencesAfterTheFirst_areSynthesizedTogether() =
    runBlocking<Unit> {
      val events = tts(minSegmentChars = 20).speak("Hi. Yellow. Y. E. L. L. O. W. Done.")

      assertThat(speech.texts)
        .containsExactly("Hi.", "Yellow. Y. E. L. L.", "O. W. Done.")
        .inOrder()
      assertThat(events.spoken()).isEqualTo("Hi. Yellow. Y. E. L. L. O. W. Done.")
    }

  @Test
  fun segmentWithoutAudio_isNotRecordedAsSpoken() =
    runBlocking<Unit> {
      speech.silent += "One."
      // Audio without data is skipped, so it does not count as audio for the segment.
      speech.preamble += Blob(mimeType = "audio/l16; rate=24000; channels=1", data = ByteArray(0))

      val events = tts().speak("One. Two.")

      assertThat(events).containsExactly(audio("Two."), TtsEvent.SpokenOutput("Two.")).inOrder()
    }

  @Test
  fun leadingLineBreak_isKeptInTheSpokenText() =
    runBlocking<Unit> {
      val events = tts().speak("\n", "Hello.")

      assertThat(speech.texts).containsExactly("Hello.")
      assertThat(events.last()).isEqualTo(TtsEvent.SpokenOutput("\nHello."))
    }

  @Test
  fun firstReply_warmsUpTheClientOnce() =
    runBlocking<Unit> {
      val tts = tts()

      assertThat(tts.speak("One.")).isNotEmpty()
      assertThat(tts.speak("Two.")).isNotEmpty()

      assertThat(speech.metadataRequests).isEqualTo(1)
    }

  @Test
  fun transientError_isRetriedBeforeAnyAudio() =
    runBlocking<Unit> {
      speech.requestErrors["One."] = mutableListOf(apiError(503))

      val events = tts().speak("One.")

      assertThat(speech.texts).containsExactly("One.", "One.")
      assertThat(events).containsExactly(audio("One."), TtsEvent.SpokenOutput("One.")).inOrder()
    }

  @Test
  fun errorAfterAudio_isNotRetried() =
    runBlocking<Unit> {
      speech.errorsAfterAudio["One."] = apiError(503)
      val events = mutableListOf<TtsEvent>()

      assertFailsWith<ServerException> { tts().synthesize(flowOf("One.")).collect { events += it } }

      assertThat(speech.texts).containsExactly("One.")
      assertThat(events).containsExactly(audio("One."))
    }

  @Test
  fun persistentTransientError_failsTheReply() =
    runBlocking<Unit> {
      speech.requestErrors["One."] = MutableList(3) { apiError(429) }

      assertFailsWith<ClientException> { tts().speak("One.") }

      assertThat(speech.texts).containsExactly("One.", "One.", "One.")
    }

  @Test
  fun nonTransientError_isNotRetried() =
    runBlocking<Unit> {
      speech.requestErrors["One."] = mutableListOf(apiError(400))

      assertFailsWith<ClientException> { tts().speak("One.") }

      assertThat(speech.texts).containsExactly("One.")
    }

  @Test
  fun reasonerFailure_failsTheReply() =
    runBlocking<Unit> {
      val text = flow {
        emit("One. ")
        throw IllegalStateException("reasoner failed")
      }

      val error = assertFailsWith<IllegalStateException> { tts().synthesize(text).toList() }

      assertThat(error).hasMessageThat().isEqualTo("reasoner failed")
    }

  @Test
  fun failedWarmUp_doesNotBlockSynthesis() =
    runBlocking<Unit> {
      speech.metadataError = IllegalStateException("metadata unavailable")

      val events = tts().speak("One.")

      assertThat(events).containsExactly(audio("One."), TtsEvent.SpokenOutput("One.")).inOrder()
    }

  @Test
  fun responsesWithoutAudio_yieldNoBlobs() {
    val audio = GenAiBlob(mimeType = "audio/l16; rate=24000", data = byteArrayOf(1, 2))

    assertThat(GenAiGenerateContentResponse(candidates = emptyList()).inlineAudio()).isEmpty()
    assertThat(
        GenAiGenerateContentResponse(
            candidates =
              listOf(
                GenAiCandidate(
                  content =
                    GenAiContent(role = "model", parts = listOf(GenAiPart(text = "not audio")))
                )
              )
          )
          .inlineAudio()
      )
      .isEmpty()
    val blobs =
      GenAiGenerateContentResponse(
          candidates =
            listOf(
              GenAiCandidate(
                content =
                  GenAiContent(role = "model", parts = listOf(GenAiPart(inlineData = audio)))
              )
            )
        )
        .inlineAudio()
    assertThat(blobs.map { it.mimeType }).containsExactly("audio/l16; rate=24000")
  }

  @Test
  fun invalidSettings_areRejected() {
    val model = Gemini(name = "tts-test", apiKey = "fake-key-for-test")

    assertThat(
        assertFailsWith<IllegalArgumentException> { GeminiTts(model, prefetchSegments = -1) }
      )
      .hasMessageThat()
      .contains("prefetchSegments")
    assertThat(assertFailsWith<IllegalArgumentException> { GeminiTts(model, maxSegmentChars = 0) })
      .hasMessageThat()
      .contains("maxSegmentChars")
    assertThat(assertFailsWith<IllegalArgumentException> { GeminiTts(model, minSegmentChars = -1) })
      .hasMessageThat()
      .contains("minSegmentChars")
  }

  @Test
  fun requests_useTheModelAndTheVoice() =
    runBlocking<Unit> {
      val puck =
        SpeechConfig(
          voiceConfig = VoiceConfig(prebuiltVoiceConfig = PrebuiltVoiceConfig(voiceName = "Puck")),
          languageCode = "en-GB",
        )
      val model =
        Gemini(name = "tts-test", apiKey = "fake-key-for-test").apply {
          speech = this@GeminiTtsTest.speech
        }

      assertThat(tts().speak("One.")).isNotEmpty()
      assertThat(GeminiTts(model, speechConfig = puck).speak("Two.")).isNotEmpty()
      assertThat(GeminiTts(model, speechConfig = null).speak("Three.")).isNotEmpty()

      assertThat(speech.models.toSet()).containsExactly("tts-test")
      assertThat(speech.speechConfigs).hasSize(3)
      val (default, configured, omitted) = speech.speechConfigs
      // Without a speech config, requests name the default voice, Kore.
      assertThat(default).isEqualTo(KORE)
      assertThat(configured).isEqualTo(puck)
      // An explicit null omits the voice.
      assertThat(omitted).isNull()
    }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_passesEveryParameter() =
    runBlocking<Unit> {
      val puck =
        SpeechConfig(
          voiceConfig = VoiceConfig(prebuiltVoiceConfig = PrebuiltVoiceConfig(voiceName = "Puck"))
        )
      val model =
        Gemini(name = "tts-test", apiKey = "fake-key-for-test").apply {
          speech = this@GeminiTtsTest.speech
        }
      fun builder() = GeminiTts.builder().model(model)

      assertThat(builder().speechConfig(puck).build().speak("One.")).isNotEmpty()
      assertThat(builder().build().speak("Two.")).isNotEmpty()
      assertThat(builder().speechConfig(puck).speechConfig(null).build().speak("Three."))
        .isNotEmpty()

      assertThat(speech.speechConfigs).containsExactly(puck, KORE, null).inOrder()
      // The constructor's checks see each limit the builder was given.
      assertThat(
          assertFailsWith<IllegalArgumentException> { builder().minSegmentChars(-1).build() }
        )
        .hasMessageThat()
        .contains("minSegmentChars")
      assertThat(assertFailsWith<IllegalArgumentException> { builder().maxSegmentChars(0).build() })
        .hasMessageThat()
        .contains("maxSegmentChars")
      assertThat(
          assertFailsWith<IllegalArgumentException> { builder().prefetchSegments(-1).build() }
        )
        .hasMessageThat()
        .contains("prefetchSegments")
    }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_withoutAModel_throwsIllegalStateException() {
    assertFailsWith<IllegalStateException> { GeminiTts.builder().build() }
  }

  @Test
  fun warmUpCutShortAfterSynthesis_isNotStartedAgain() =
    runBlocking<Unit> {
      speech.warmUpHangs = true
      val tts = tts()

      assertThat(tts.speak("One.")).isNotEmpty()
      assertThat(tts.speak("Two.")).isNotEmpty()

      // The first reply's synthesis already opened the connection, so the next does not wait.
      assertThat(speech.metadataRequests).isEqualTo(1)
    }

  @Test
  fun stalledWarmUp_isWaitedForOnlyOnce() = runTest {
    speech.warmUpHangs = true
    val tts = tts(minSegmentChars = 0, prefetchSegments = 0).apply { maxWarmUpWait = 2.seconds }

    val events = tts.speak("One. Two. Three.")

    assertThat(events.spoken()).isEqualTo("One. Two. Three.")
    // On the virtual clock, the first segment waits out the warm-up; later segments do not.
    assertThat(testScheduler.currentTime).isEqualTo(2.seconds.inWholeMilliseconds)
  }

  @Test
  fun warmUpCancelledBeforeItStarts_isStartedByTheNextReply() =
    runBlocking<Unit> {
      val tts = tts()
      // Runs the reply up to its first suspension, so its warm-up is launched but not yet started.
      val first =
        launch(start = CoroutineStart.UNDISPATCHED) {
          val unused = tts.speak()
        }

      first.cancelAndJoin()
      assertThat(tts.speak("Two.")).isNotEmpty()

      assertThat(speech.metadataRequests).isEqualTo(1)
    }

  @Test
  fun textStreamCancelledFromBelow_failsTheReplyInsteadOfHanging() =
    runBlocking<Unit> {
      // As a withTimeout inside the model ends its stream.
      val text =
        flow<String> {
          emit("One. ")
          throw CancellationException("timed out")
        }

      val error =
        assertFailsWith<IllegalStateException> {
          withTimeout(5.seconds) { tts().synthesize(text).toList() }
        }

      assertThat(error.causes().any { it is CancellationException }).isTrue()
    }

  @Test
  fun synthesisCancelledFromBelow_failsTheReplyInsteadOfHanging() =
    runBlocking<Unit> {
      speech.requestErrors["One."] = mutableListOf(CancellationException("socket cancelled"))

      val error =
        assertFailsWith<IllegalStateException> { withTimeout(5.seconds) { tts().speak("One.") } }

      assertThat(error.causes().any { it is CancellationException }).isTrue()
      assertThat(speech.texts).containsExactly("One.")
    }

  // --- Through CascadeLive and the Runner ---

  @Test
  fun cascade_speaksTheReplySentenceBySentence() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              modelText("Hello there. How ", partial = true),
              modelText("are you?", partial = true),
              modelText("Hello there. How are you?"),
            )
          )
        )
      val queue = LiveRequestQueue()
      queue.sendRealtime(said("hi"))

      val run =
        runCascadeLive(CascadeLive(reasoner, ScriptedStt(), tts()), queue) { event ->
          !event.turnComplete
        }

      assertThat(speech.texts).containsExactly("Hello there.", "How are you?").inOrder()
      // Each sentence's audio, then its text as spoken; the full reply is stored once.
      assertThat(run.events.mapNotNull { it.speechStep() })
        .containsExactly(
          "audio/pcm;rate=24000: Hello there.",
          "spoken: Hello there. ",
          "audio/pcm;rate=24000: How are you?",
          "spoken: How are you?",
          "final: Hello there. How are you?",
        )
        .inOrder()
      assertThat(run.session.events.mapNotNull { it.outputTranscription?.text })
        .containsExactly("Hello there. How are you?")
    }

  @Test
  fun cascade_bargeIn_cancelsTheSynthesisInProgress() =
    runBlocking<Unit> {
      speech.held["Two."] = CompletableDeferred()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText("One. Two.")), listOf(modelText("Sure."))))
      val queue = LiveRequestQueue()
      queue.sendRealtime(said("hi"))

      val run =
        runCascadeLive(CascadeLive(reasoner, ScriptedStt(), tts()), queue) { event ->
          if (event.partial && event.outputTranscription?.text == "One. ") {
            // The user speaks while the second sentence is still being synthesized.
            waitUntil { "Two." in speech.texts }
            queue.sendRealtime(said(SPEECH_ONSET))
          }
          if (event.interrupted) queue.sendRealtime(said("and tomorrow"))
          !event.turnComplete
        }

      assertThat(speech.closed).contains("Two.")
      assertThat(run.events.mapNotNull { it.speechStep() })
        .containsExactly(
          "audio/pcm;rate=24000: One.",
          "spoken: One. ",
          "final: One. ",
          "interrupted",
          "audio/pcm;rate=24000: Sure.",
          "spoken: Sure.",
          "final: Sure.",
        )
        .inOrder()
      // History keeps only the sentence that was spoken.
      assertThat(
          reasoner.requests[1]
            .contents
            .filter { it.role == Role.MODEL }
            .flatMap { content -> content.parts.mapNotNull { it.text } }
        )
        .containsExactly("One. ")
    }

  /** A client audio frame that [ScriptedStt] reads as [text]. */
  private fun said(text: String) =
    RealtimeInput.Audio(Blob(mimeType = "audio/pcm", data = text.encodeToByteArray()))

  /** What this event plays or records: an audio chunk, a spoken sentence, or the interruption. */
  private fun Event.speechStep(): String? {
    val audio = content?.parts?.firstNotNullOfOrNull { it.inlineData }
    val transcription = outputTranscription
    return when {
      audio != null -> "${audio.mimeType}: ${audio.data?.decodeToString()}"
      transcription != null -> "${if (partial) "spoken" else "final"}: ${transcription.text}"
      interrupted -> "interrupted"
      else -> null
    }
  }

  /** Reads [SPEECH_ONSET] as speech onset and any other audio frame as a finished user turn. */
  private class ScriptedStt : SpeechToText {
    override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> = audio.map { chunk ->
      val text = chunk.blob.data!!.decodeToString()
      if (text == SPEECH_ONSET) SttEvent.SpeechStarted
      else SttEvent.Transcript(text, partial = false)
    }
  }

  // --- Relabeling the audio ---

  @Test
  fun onlyLinearPcm_isRelabeledAsPcmWithItsRate() {
    val data = byteArrayOf(1, 2)
    val mp3 = Blob(mimeType = "audio/mpeg", data = byteArrayOf(1))

    assertThat(asPcm(Blob(mimeType = "audio/l16; rate=24000; channels=1", data = data)).mimeType)
      .isEqualTo("audio/pcm;rate=24000")
    assertThat(asPcm(Blob(mimeType = "audio/L16;codec=pcm;rate=16000", data = data)).mimeType)
      .isEqualTo("audio/pcm;rate=16000")
    assertThat(asPcm(Blob(mimeType = "audio/l16", data = data)).mimeType)
      .isEqualTo("audio/pcm;rate=24000")
    // Read as the cascade reads the rate for its playback estimate: the first valid one counts.
    assertThat(asPcm(Blob(mimeType = "audio/L16; RATE = 16000; rate=8000", data = data)).mimeType)
      .isEqualTo("audio/pcm;rate=16000")
    assertThat(asPcm(mp3)).isSameInstanceAs(mp3)
  }

  // --- Splitting the reply into segments ---

  @Test
  fun sentenceEnd_splitsOffTheSentenceWithItsWhitespace() {
    assertThat(splitSegment("Hello world! How are you?", maxChars = 100))
      .isEqualTo(SegmentSplit("Hello world! ", "How are you?"))
    assertThat(splitSegment("Done.\u00a0Next", maxChars = 100))
      .isEqualTo(SegmentSplit("Done.\u00a0", "Next"))
    assertThat(splitSegment("Done.\u3000Next", maxChars = 100))
      .isEqualTo(SegmentSplit("Done.\u3000", "Next"))
    // A closing quote stays with its sentence.
    assertThat(splitSegment("He said \"stop.\" Then", maxChars = 100))
      .isEqualTo(SegmentSplit("He said \"stop.\" ", "Then"))
    // A CJK sentence ends without a space.
    assertThat(splitSegment("今天天气很好。明天下雨", maxChars = 100))
      .isEqualTo(SegmentSplit("今天天气很好。", "明天下雨"))
  }

  @Test
  fun textWithoutASentenceEnd_isNotSplit() {
    assertThat(splitSegment("Hello world", maxChars = 100))
      .isEqualTo(SegmentSplit(null, "Hello world"))
    assertThat(splitSegment("It is 3.5 degrees", maxChars = 100))
      .isEqualTo(SegmentSplit(null, "It is 3.5 degrees"))
    assertThat(splitSegment("For October in Paris, you", maxChars = 100))
      .isEqualTo(SegmentSplit(null, "For October in Paris, you"))
  }

  @Test
  fun shortSentences_stayWithTheTextAfterThem() {
    assertThat(splitSegment("Yellow. Y. E. L. L. O. W. Next one. ", maxChars = 240, minChars = 20))
      .isEqualTo(SegmentSplit("Yellow. Y. E. L. L. ", "O. W. Next one. "))
    assertThat(splitSegment("Dr. Smith is here. Then", maxChars = 240, minChars = 15))
      .isEqualTo(SegmentSplit("Dr. Smith is here. ", "Then"))
    assertThat(splitSegment("Dr. Smith is in", maxChars = 240, minChars = 15))
      .isEqualTo(SegmentSplit(null, "Dr. Smith is in"))
    // Five code points in eight chars: the first sentence is still too short for minChars = 6.
    assertThat(splitSegment(EMOJI.repeat(3) + ". Next. Rest", maxChars = 100, minChars = 6))
      .isEqualTo(SegmentSplit(EMOJI.repeat(3) + ". Next. ", "Rest"))
  }

  @Test
  fun longTextWithoutBoundary_isCutAtASpaceACjkClauseOrMaxChars() {
    assertThat(splitSegment("one two three four five", maxChars = 12))
      .isEqualTo(SegmentSplit("one two ", "three four five"))
    assertThat(splitSegment("一二三，四五六七八九", maxChars = 8)).isEqualTo(SegmentSplit("一二三，", "四五六七八九"))
    assertThat(splitSegment("abcdefghij", maxChars = 4)).isEqualTo(SegmentSplit("abcd", "efghij"))
    // Lengths count code points, as in Python, and a cut never splits a surrogate pair.
    val text = "a" + EMOJI.repeat(120)
    assertThat(splitSegment(text, maxChars = 240)).isEqualTo(SegmentSplit(null, text))
    assertThat(splitSegment(EMOJI.repeat(250), maxChars = 240))
      .isEqualTo(SegmentSplit(EMOJI.repeat(240), EMOJI.repeat(10)))
  }

  /** Stands in for the Gemini API's streaming synthesis and model metadata calls. */
  private class FakeSpeech : Gemini.GeminiSpeech {
    val texts = mutableListOf<String>()
    val models = mutableListOf<String>()
    val speechConfigs = mutableListOf<SpeechConfig?>()
    /** Texts whose audio streams only once their deferred completes. */
    val held = mutableMapOf<String, CompletableDeferred<Unit>>()
    /** Texts whose stream ended, finished or not. */
    val closed = mutableListOf<String>()
    val silent = mutableSetOf<String>()
    /** Thrown, in order, by the next requests for a text, before any audio. */
    val requestErrors = mutableMapOf<String, MutableList<Exception>>()
    /** Thrown by the stream of a text after its audio. */
    val errorsAfterAudio = mutableMapOf<String, Exception>()
    /** Streamed before the audio of every text. */
    val preamble = mutableListOf<Blob>()
    var metadataError: Exception? = null
    var metadataRequests = 0
    /** Makes the warm-up wait until cancelled, as a slow connection does. */
    var warmUpHangs = false

    override fun synthesize(model: String, text: String, speechConfig: SpeechConfig?): Flow<Blob> =
      flow {
        texts += text
        models += model
        speechConfigs += speechConfig
        requestErrors[text]?.takeIf { it.isNotEmpty() }?.let { throw it.removeAt(0) }
        try {
          held[text]?.await()
          preamble.forEach { emit(it) }
          if (text !in silent) emit(l16(text))
          errorsAfterAudio[text]?.let { throw it }
        } finally {
          closed += text
        }
      }

    override suspend fun warmUp(model: String) {
      metadataRequests++
      models += model
      metadataError?.let { throw it }
      if (warmUpHangs) awaitCancellation()
    }
  }

  companion object {
    /** An emoji outside the Basic Multilingual Plane: one code point, a surrogate pair of chars. */
    private const val EMOJI = "\uD83D\uDE00"

    /** The audio [ScriptedStt] reads as the user starting to speak. */
    private const val SPEECH_ONSET = "<speech onset>"

    /** The voice ADK Python's GeminiTTS uses by default. */
    private val KORE =
      SpeechConfig(
        voiceConfig = VoiceConfig(prebuiltVoiceConfig = PrebuiltVoiceConfig(voiceName = "Kore"))
      )

    private fun l16(text: String) =
      Blob(mimeType = "audio/l16; rate=24000; channels=1", data = text.encodeToByteArray())

    /** The chunk the TTS emits for [text]'s audio, relabeled as PCM. */
    private fun audio(text: String) =
      TtsEvent.Audio(
        AudioChunk(Blob(mimeType = "audio/pcm;rate=24000", data = text.encodeToByteArray()))
      )

    private fun apiError(code: Int) =
      if (code >= 500) ServerException(code, "ERROR", "failed")
      else ClientException(code, "ERROR", "failed")

    /** The causes of this failure, outermost first; Gradle's coroutines may wrap the original. */
    private fun Throwable.causes() = generateSequence(cause) { it.cause }

    private fun List<TtsEvent>.spoken() =
      filterIsInstance<TtsEvent.SpokenOutput>().joinToString("") { it.text }

    /** Polls until [predicate] holds, failing after a timeout rather than hanging. */
    private suspend fun waitUntil(predicate: () -> Boolean) {
      withTimeout(5.seconds) { while (!predicate()) delay(10) }
    }
  }
}
