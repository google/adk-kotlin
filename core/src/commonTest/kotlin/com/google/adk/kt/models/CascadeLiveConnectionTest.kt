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

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LiveRunConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.agents.TaskAgentTool
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.backgroundTool
import com.google.adk.kt.testing.nonBlockingTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Modality
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.UsageMetadata
import com.google.common.truth.Truth.assertThat
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Covers [CascadeLiveConnection] with all three stages faked: client audio reaches the STT, its
 * transcript reaches the agent's text model as an ordinary user turn, and the model's text comes
 * back to the client as the audio the TTS synthesized.
 */
class CascadeLiveConnectionTest {

  /**
   * Sends each utterance in turn through `Runner.runLive`, as audio unless [send] says otherwise,
   * returning once the last turn completes, with what the client saw and the session as stored
   * afterwards.
   */
  private suspend fun runCascade(
    reasoner: Model,
    stt: SpeechToText,
    tts: TextToSpeech?,
    utterances: List<String> = listOf(UTTERANCE),
    tools: List<BaseTool> = emptyList(),
    send: LiveRequestQueue.(String) -> Unit = { sendRealtime(audio(it)) },
  ): CascadeRun {
    val queue = LiveRequestQueue()
    val pending = ArrayDeque(utterances)
    queue.send(pending.removeFirst())
    var count = 0
    return runCascadeLive(CascadeLive(reasoner, stt, tts), queue, tools, audioConfig()) { event ->
      if (++count > MAX_EVENTS) fail("The run exceeded $MAX_EVENTS events.")
      val lastTurnDone = event.turnComplete && pending.isEmpty()
      if (event.turnComplete && !lastTurnDone) queue.send(pending.removeFirst())
      !lastTurnDone
    }
  }

  /** A `get_weather` tool that records the arguments of each call. */
  private fun weatherTool(calledWith: MutableList<Map<String, Any?>> = mutableListOf()) =
    DummyTool(name = "get_weather", declares = true) { _, args ->
      calledWith += args
      ANSWER
    }

  @Test
  fun cascade_reasonsInTextBetweenSttAndTts() =
    runBlocking<Unit> {
      val stt = FakeStt()
      val tts = FakeTts()
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))

      val run = runCascade(reasoner, stt, tts)

      assertThat(stt.heard).containsExactly(UTTERANCE)
      // One request for the one turn: the reasoner is called as a text model, never connected.
      assertThat(reasoner.requests).hasSize(1)
      assertThat(reasoner.requests[0].contents.last()).isEqualTo(user(UTTERANCE))
      assertThat(tts.synthesized).containsExactly(ANSWER)
      assertThat(run.events.audioParts()).containsExactly("<tts>$ANSWER")
      assertThat(run.events.mapNotNull { it.inputTranscription?.text }).containsExactly(UTTERANCE)
      assertThat(run.events.outputTranscriptions())
        .containsExactly(Triple(ANSWER, false, true), Triple(ANSWER, true, false))
        .inOrder()
      assertThat(run.events.last().turnComplete).isTrue()
    }

  @Test
  fun streamedFragments_areSpokenOnce() =
    runBlocking<Unit> {
      val stt = FakeStt()
      val tts = FakeTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              modelText("Hello ", partial = true),
              modelText("world.", partial = true),
              modelText("Hello world."),
            ),
            listOf(modelText(ANSWER)),
          )
        )

      val run = runCascade(reasoner, stt, tts, utterances = listOf(UTTERANCE, "and tomorrow"))

      assertThat(tts.synthesized).containsExactly("Hello ", "world.", ANSWER).inOrder()
      assertThat(run.events.audioParts().take(2)).containsExactly("<tts>Hello ", "<tts>world.")
      // A partial transcription per sentence, then the turn's final one, which alone is stored.
      assertThat(run.events.outputTranscriptions())
        .containsExactly(
          Triple("Hello ", false, true),
          Triple("world.", false, true),
          Triple("Hello world.", true, false),
          Triple(ANSWER, false, true),
          Triple(ANSWER, true, false),
        )
        .inOrder()
      assertThat(run.session.events.mapNotNull { it.outputTranscription?.text })
        .containsExactly("Hello world.", ANSWER)
        .inOrder()
      // History records the turn once, not once per fragment plus the repeat.
      assertThat(
          reasoner.requests
            .last()
            .contents
            .filter { it.role == Role.MODEL }
            .flatMap { content -> content.parts.mapNotNull { it.text } }
        )
        .containsExactly("Hello world.")
    }

  @Test
  fun functionCall_isTakenFromTheAggregateNotAFragment() =
    runBlocking<Unit> {
      val calledWith = mutableListOf<Map<String, Any?>>()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              call("get_weather", emptyMap(), partial = true),
              call("get_weather", mapOf("city" to "Tokyo")),
            ),
            listOf(modelText(ANSWER)),
          )
        )

      val run = runCascade(reasoner, FakeStt(), FakeTts(), tools = listOf(weatherTool(calledWith)))

      assertThat(calledWith).containsExactly(mapOf("city" to "Tokyo"))
      val callEvents = run.events.filter { it.functionCalls().isNotEmpty() }
      assertThat(callEvents).hasSize(1)
      assertThat(callEvents[0].partial).isFalse()
      assertThat(callEvents[0].functionCalls()[0].args).isEqualTo(mapOf("city" to "Tokyo"))
      // The session holds the call its response answers.
      assertThat(run.session.events.flatMap { it.functionCalls() }.map { it.name })
        .containsExactly("get_weather")
      assertThat(run.session.events.flatMap { it.functionResponses() }.map { it.name })
        .containsExactly("get_weather")
    }

  @Test
  fun thoughts_areNotSpoken() =
    runBlocking<Unit> {
      val tts = FakeTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              LlmResponse(
                content =
                  Content(
                    role = Role.MODEL,
                    parts =
                      listOf(
                        Part(text = "The user wants the weather.", thought = true),
                        Part(text = ANSWER),
                      ),
                  )
              )
            )
          )
        )

      val run = runCascade(reasoner, FakeStt(), tts)

      assertThat(tts.synthesized).containsExactly(ANSWER)
      assertThat(run.events.audioParts()).containsExactly("<tts>$ANSWER")
      assertThat(run.events.spoken()).isEqualTo(ANSWER)
    }

  @Test
  fun mixedTextAndCall_isRecordedOnceAndInOrder() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              modelText("Let me check. ", partial = true),
              textAndCall("Let me check. ", "get_weather", mapOf("city" to "Tokyo")),
            ),
            listOf(modelText(ANSWER)),
            listOf(modelText("Also sunny.")),
          )
        )

      val run =
        runCascade(
          reasoner,
          FakeStt(),
          FakeTts(),
          utterances = listOf(UTTERANCE, "and tomorrow"),
          tools = listOf(weatherTool()),
        )

      assertThat(run.events.last().turnComplete).isTrue()
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "model:Let me check. ",
          "call:get_weather",
          "response:get_weather",
          "model:$ANSWER",
          "user:and tomorrow",
        )
        .inOrder()
    }

  @Test
  fun unstreamedTextBesideACall_isSpokenThenRecorded() =
    runBlocking<Unit> {
      val tts = FakeTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(textAndCall("Let me check. ", "get_weather", mapOf("city" to "Tokyo"))),
            listOf(modelText(ANSWER)),
            listOf(modelText("Also sunny.")),
          )
        )

      val run =
        runCascade(
          reasoner,
          FakeStt(),
          tts,
          utterances = listOf(UTTERANCE, "and tomorrow"),
          tools = listOf(weatherTool()),
        )

      assertThat(tts.synthesized).containsExactly("Let me check. ", ANSWER, "Also sunny.").inOrder()
      assertThat(run.events.audioParts().first()).isEqualTo("<tts>Let me check. ")
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "model:Let me check. ",
          "call:get_weather",
          "response:get_weather",
          "model:$ANSWER",
          "user:and tomorrow",
        )
        .inOrder()
    }

  @Test
  fun functionCallResponse_carriesOnlyTheCall() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              textAndCall(
                "Let me check. ",
                "get_weather",
                mapOf("city" to "Tokyo"),
                thought = "The user wants the weather.",
              )
            ),
            listOf(modelText(ANSWER)),
          )
        )

      val run = runCascade(reasoner, FakeStt(), FakeTts(), tools = listOf(weatherTool()))

      val callEvents = run.events.filter { it.functionCalls().isNotEmpty() }
      assertThat(callEvents).hasSize(1)
      assertThat(callEvents[0].content!!.parts.all { it.functionCall != null }).isTrue()
      assertThat(run.events.spoken()).doesNotContain("wants the weather")
      assertThat(reasoner.requests.last().replayed().filter { "wants the weather" in it }).isEmpty()
      // The spoken preamble is stored once, as the turn's final transcription.
      assertThat(
          run.session.events
            .filter { it.author == "root_agent" }
            .flatMap { it.content?.parts.orEmpty() }
            .mapNotNull { it.text }
        )
        .isEmpty()
      assertThat(run.session.events.mapNotNull { it.outputTranscription?.text })
        .containsExactly("Let me check. ", ANSWER)
        .inOrder()
    }

  @Test
  fun callOnlyTurn_stillRecordsTheCall() =
    runBlocking<Unit> {
      val tts = FakeTts()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", mapOf("city" to "Tokyo"))),
            listOf(modelText(ANSWER)),
            listOf(modelText("Also sunny.")),
          )
        )

      val run =
        runCascade(
          reasoner,
          FakeStt(),
          tts,
          utterances = listOf(UTTERANCE, "and tomorrow"),
          tools = listOf(weatherTool()),
        )

      assertThat(run.events.last().turnComplete).isTrue()
      assertThat(tts.synthesized).containsExactly(ANSWER, "Also sunny.").inOrder()
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "response:get_weather",
          "model:$ANSWER",
          "user:and tomorrow",
        )
        .inOrder()
    }

  @Test
  fun partialClientContent_isNotRecorded() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText("Also sunny."))))

      val unused =
        runCascade(
          reasoner,
          FakeStt(),
          FakeTts(),
          utterances = listOf(UTTERANCE, FOLLOW_UP),
          // Typed: a prefix still being written, then the whole turn.
          send = { text ->
            sendContent(user(text.take(4)), partial = true)
            sendContent(user(text))
          },
        )

      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:$ANSWER", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun savedLiveAudio_isNotReplayedToTheReasoner_throughSendHistory() =
    runBlocking<Unit> { checkSavedAudioIsNotReplayed(resumptionHandle = null) }

  @Test
  fun savedLiveAudio_isNotReplayedToTheReasoner_throughTheConnectRequest() =
    runBlocking<Unit> { checkSavedAudioIsNotReplayed(resumptionHandle = "client-handle") }

  /**
   * Asks two questions in two connections with `saveLiveBlob`, as when a user comes back to a
   * session, and checks the second request replays the transcripts but not the saved audio.
   */
  private suspend fun checkSavedAudioIsNotReplayed(resumptionHandle: String?) {
    val reasoner =
      ScriptedReasoner(
        listOf(listOf(modelText("First answer.")), listOf(modelText("Second answer.")))
      )
    val model = HistoryCountingModel(CascadeLive(reasoner, FakeStt(), FakeTts()))
    val sessionService = InMemorySessionService()
    val runner =
      InMemoryRunner(
        agent = LlmAgent(name = "root_agent", model = model),
        appName = APP,
        sessionService = sessionService,
      )

    suspend fun ask(utterance: String, handle: String?) {
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(utterance))
      val live =
        LiveRunConfig(
          responseModalities = listOf(Modality.AUDIO),
          saveLiveBlob = true,
          sessionResumption = handle?.let { SessionResumptionConfig(handle = it) },
        )
      // Hangs up after the turn, so the run saves its recordings before it ends.
      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI, live = live))
          .onEach { if (it.turnComplete) queue.close() }
          .toList()
      }
    }
    ask("first question", handle = null)
    ask("second question", resumptionHandle)

    // The first connection has no history to send; the second sends it unless resuming.
    assertThat(model.historiesSent).isEqualTo(if (resumptionHandle == null) 1 else 0)
    val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!
    assertThat(stored.events.any { it.content.hasMedia() }).isTrue()
    // A history ending with the model's answer starts no turn of its own.
    assertThat(reasoner.requests).hasSize(2)
    val second = reasoner.requests[1]
    assertThat(second.replayed())
      .containsExactly("user:first question", "model:First answer.", "user:second question")
      .inOrder()
    assertThat(second.contents.any { it.hasMedia() }).isFalse()
  }

  @Test
  fun ttsReturningEarly_closesTheModelStream() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              modelText("One.", partial = true),
              modelText(" Two.", partial = true),
              modelText("One. Two."),
            )
          )
        )
      val firstSentenceTts = TextToSpeech { text ->
        flow { emit(TtsEvent.SpokenOutput(text.first())) }
      }
      val connection = connect(reasoner, tts = firstSentenceTts)
      val closedAtTurnComplete = mutableListOf<Int>()

      connection.sendContent(user(UTTERANCE))
      connection
        .receive()
        .transformWhile { response ->
          if (response.turnComplete == true) closedAtTurnComplete += reasoner.closedStreams
          emit(response)
          response.turnComplete != true
        }
        .toList()
      connection.closeSession()

      assertThat(closedAtTurnComplete).containsExactly(1)
    }

  @Test
  fun ttsFailureBeforeACall_dropsTheCall() =
    runBlocking<Unit> {
      val calledWith = mutableListOf<Map<String, Any?>>()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(textAndCall("Let me check. ", "get_weather", mapOf("city" to "Tokyo"))),
            listOf(modelText(ANSWER)),
          )
        )

      val run =
        runCascade(
          reasoner,
          FakeStt(),
          FakeTts(failOn = "Let me check. "),
          utterances = listOf(UTTERANCE, FOLLOW_UP),
          tools = listOf(weatherTool(calledWith)),
        )

      assertThat(run.events.mapNotNull { it.errorCode }).containsExactly("CASCADE_TURN_FAILED")
      assertThat(run.events.flatMap { it.functionCalls() }).isEmpty()
      assertThat(calledWith).isEmpty()
      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun ttsFailure_keepsSentencesAlreadySpoken() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(fragments("First. ", "First. Second."), listOf(modelText(ANSWER))))

      val run =
        runCascade(
          reasoner,
          FakeStt(),
          FakeTts(failOn = "Second."),
          utterances = listOf(UTTERANCE, FOLLOW_UP),
        )

      assertThat(run.events.outputTranscriptions().take(2))
        .containsExactly(Triple("First. ", false, true), Triple("First. ", true, false))
        .inOrder()
      assertThat(run.events.mapNotNull { it.errorCode }).containsExactly("CASCADE_TURN_FAILED")
      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:First. ", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun reasonerErrorResponse_isForwardedThenTheTurnCompletes() =
    runBlocking<Unit> {
      val error = LlmResponse(errorCode = "SAFETY", errorMessage = "blocked")
      val tts = FakeTts()

      val run = runCascade(ScriptedReasoner(listOf(listOf(error))), FakeStt(), tts)

      assertThat(run.events.mapNotNull { it.errorCode }).containsExactly("SAFETY")
      assertThat(run.events.single { it.errorCode != null }.errorMessage).isEqualTo("blocked")
      assertThat(run.events.last().turnComplete).isTrue()
      assertThat(tts.synthesized).isEmpty()
    }

  @Test
  fun timeoutInsideTheTts_failsTheTurn() =
    runBlocking<Unit> {
      // A timeout is a cancellation exception, but not of the turn, so it must not end it silently.
      val timingOutTts = TextToSpeech { text ->
        flow { text.collect { withTimeout(1.milliseconds) { awaitCancellation() } } }
      }

      val run =
        runCascade(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), FakeStt(), timingOutTts)

      assertThat(run.events.last().errorCode).isEqualTo("CASCADE_TURN_FAILED")
      assertThat(run.events.last().turnComplete).isTrue()
    }

  @Test
  fun cascade_runsOnAMultiThreadedDispatcher() =
    runBlocking<Unit> {
      val tts = FakeTts()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText("Also sunny."))))

      val run =
        withContext(Dispatchers.Default) {
          runCascade(reasoner, FakeStt(), tts, utterances = listOf(UTTERANCE, "and tomorrow"))
        }

      assertThat(tts.synthesized).containsExactly(ANSWER, "Also sunny.").inOrder()
      assertThat(run.session.events.mapNotNull { it.outputTranscription?.text })
        .containsExactly(ANSWER, "Also sunny.")
        .inOrder()
    }

  @Test
  fun audioWithoutMimeType_reachesTheSttAsDefaultPcm() =
    runBlocking<Unit> {
      val mimeTypes = mutableListOf<String?>()
      val recordingStt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            mimeTypes += chunk.blob.mimeType
            emit(SttEvent.Transcript(chunk.blob.data!!.decodeToString(), partial = false))
          }
        }
      }

      val unused =
        runCascade(
          ScriptedReasoner(listOf(listOf(modelText(ANSWER)))),
          recordingStt,
          FakeTts(),
          send = { sendRealtime(RealtimeInput.Audio(Blob(data = it.encodeToByteArray()))) },
        )

      assertThat(mimeTypes).containsExactly("audio/pcm;rate=16000")
    }

  @Test
  fun partialTranscripts_areForwardedAsFullHypotheses() =
    runBlocking<Unit> {
      val partialStt = SpeechToText { audio ->
        flow {
          audio.collect {
            emit(SttEvent.Transcript("what", partial = true))
            emit(SttEvent.Transcript("what is", partial = true))
            emit(SttEvent.Transcript(UTTERANCE, partial = false))
          }
        }
      }
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))

      val run = runCascade(reasoner, partialStt, FakeTts())

      assertThat(
          run.events.mapNotNull { event ->
            event.inputTranscription?.let { Triple(it.text, it.finished, event.partial) }
          }
        )
        .containsExactly(
          Triple("what", false, true),
          Triple("what is", false, true),
          Triple(UTTERANCE, true, false),
        )
        .inOrder()
      // Only the final transcript becomes the user's turn.
      assertThat(reasoner.requests.single().contents.last()).isEqualTo(user(UTTERANCE))
    }

  @Test
  fun emptyFinalTranscript_isNeitherStoredNorAnswered() =
    runBlocking<Unit> {
      // The STT drops an utterance after an interim transcript, then transcribes the next.
      val droppingStt = SpeechToText { audio ->
        flow {
          audio.collect {
            emit(SttEvent.Transcript("uh", partial = true))
            emit(SttEvent.Transcript("", partial = false))
            emit(SttEvent.Transcript(UTTERANCE, partial = false))
          }
        }
      }
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))

      val run = runCascade(reasoner, droppingStt, FakeTts())

      assertThat(
          run.events.mapNotNull { event ->
            event.inputTranscription?.let { Triple(it.text, it.finished, event.partial) }
          }
        )
        .containsExactly(Triple("uh", false, true), Triple(UTTERANCE, true, false))
        .inOrder()
      // The connection forwards the empty final only to mark the utterance end; it is not stored.
      assertThat(run.session.events.mapNotNull { it.inputTranscription?.text }).doesNotContain("")
      // The empty final did not start a turn; the only request is for the next utterance.
      assertThat(reasoner.requests.single().replayed()).containsExactly("user:$UTTERANCE")
    }

  @Test
  fun partialTranscriptsDuringATool_areNotStoredBeforeTheNextCall() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            // The model makes a second call while the user's speech is still unfinished.
            listOf(call("get_weather", emptyMap(), id = "fc-2")),
            listOf(modelText(ANSWER)),
            listOf(modelText("Yes.")),
          )
        )
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var turnsCompleted = 0

      val run =
        runCascadeLive(
          CascadeLive(reasoner, partialsStt(partialsQueued), FakeTts()),
          queue,
          listOf(toolHeldForPartials(queue, partialsQueued)),
        ) { event ->
          if (event.turnComplete && ++turnsCompleted == 1) queue.sendRealtime(audio(WHAT_IS_IT))
          turnsCompleted < 2
        }

      assertThat(
          run.events.mapNotNull { event ->
            event.inputTranscription?.takeIf { event.partial }?.text
          }
        )
        .containsExactly("what", "what is")
        .inOrder()
      assertThat(run.session.events.mapNotNull { it.inputTranscription?.text })
        .containsExactly(CALL_THE_TOOL, WHAT_IS_IT)
        .inOrder()
      val secondAnswer =
        run.session.events.indexOfFirst { event ->
          event.functionResponses().any { it.id == "fc-2" }
        }
      assertThat(secondAnswer).isAtLeast(0)
      assertThat(run.session.events.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
        .isGreaterThan(secondAnswer)
    }

  @Test
  fun callbackTransferDuringPartialTranscripts_waitsForTheFinishedSpeech() =
    runBlocking<Unit> { assertTransferWaitsForTheFinishedSpeech(screensInput = true) }

  @Test
  fun callbackTransferDuringPartialTranscriptsWithoutABeforeModelCallback_waitsForTheSpeech() =
    runBlocking<Unit> { assertTransferWaitsForTheFinishedSpeech(screensInput = false) }

  /**
   * Runs a turn whose after-model callback transfers to a sub-agent while the user is still
   * speaking, with a pass-through before-model callback when [screensInput] is true. Checks that
   * the transfer follows the user's finished speech and that the sub-agent then reads that speech.
   */
  private suspend fun assertTransferWaitsForTheFinishedSpeech(screensInput: Boolean) {
    val queue = LiveRequestQueue()
    val partialsQueued = CompletableDeferred<Unit>()
    val reasoner =
      ScriptedReasoner(
        listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(TRANSFERRING)))
      )
    val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
    val passThrough = BeforeModelCallback { _, request -> CallbackChoice.Continue(request) }
    val sessionService = InMemorySessionService()
    val root =
      LlmAgent(
        name = "root_agent",
        // The turn completes after its words; that completion must not end the user's speech.
        model = CascadeLive(reasoner, partialsStt(partialsQueued), FakeTts()),
        tools = listOf(toolHeldForPartials(queue, partialsQueued)),
        subAgents = listOf(childAgent(childReasoner)),
        afterModelCallbacks = listOf(transferToChildOnTransferring()),
        beforeModelCallbacks = if (screensInput) listOf(passThrough) else emptyList(),
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(CALL_THE_TOOL))
    var sentFinal = false

    withTimeout(TIMEOUT) {
      runner
        .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
        .transformWhile { event ->
          emit(event)
          // The callback has already set the transfer, so the user finishes the sentence afterward.
          if (!sentFinal && event.outputTranscription?.text == TRANSFERRING) {
            sentFinal = true
            queue.sendRealtime(audio(WHAT_IS_IT))
          }
          !(event.author == "child" && event.turnComplete)
        }
        .toList()
    }

    val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
    assertThat(stored.mapNotNull { it.inputTranscription?.text })
      .containsExactly(CALL_THE_TOOL, WHAT_IS_IT)
      .inOrder()
    assertThat(stored.indexOfFirst { it.actions.transferToAgent == "child" })
      .isGreaterThan(stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
    assertThat(childReasoner.requests.single().replayed().last()).isEqualTo("user:$WHAT_IS_IT")
    // The transferring agent does not start a turn for the speech it waited for.
    assertThat(reasoner.requests).hasSize(2)
  }

  @Test
  fun typedTurnBehindAnUnreadPartial_letsItsTransferRunAtOnce() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val secondPartialQueued = CompletableDeferred<Unit>()
      // Each audio chunk produces only a partial transcript of its text.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            emit(SttEvent.Transcript(text, partial = true))
            if (text == "what is") secondPartialQueued.complete(Unit)
          }
        }
      }
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("transfer_to_agent", mapOf("agent_name" to "child")))))
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, FakeTts()),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner =
        InMemoryRunner(agent = root, appName = APP, sessionService = InMemorySessionService())
      queue.sendRealtime(audio("what"))
      var typed = false
      val timer = HandoverTimer()

      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            // While this partial's event is held, the next queues unread and the user types.
            if (!typed && event.inputTranscription?.text == "what") {
              typed = true
              queue.sendRealtime(audio("what is"))
              secondPartialQueued.await()
              timer.speechEnded()
              queue.sendContent(user(TRANSFER_ME))
              waitUntil { reasoner.requests.isNotEmpty() }
            }
            if (event.author == "child") timer.handedOver()
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }

      timer.assertHandedOverPromptly()
      assertThat(childReasoner.requests.single().replayed()).contains("user:$TRANSFER_ME")
    }

  @Test
  fun callbackTransferWaitingForSpeech_waitsForTheFinalWhenTheUserResumesAfterAPause() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(TRANSFERRING)))
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val resumed = "resumed"
      // A second onset signals speech resuming after a pause, as GeminiStt does.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            when (val text = chunk.blob.data!!.decodeToString()) {
              PARTIALS -> {
                emit(SttEvent.SpeechStarted)
                emit(SttEvent.Transcript("what", partial = true))
                emit(SttEvent.Transcript("what is", partial = true))
                partialsQueued.complete(Unit)
              }
              resumed -> emit(SttEvent.SpeechStarted)
              else -> emit(SttEvent.Transcript(text, partial = false))
            }
          }
        }
      }
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          // The agent continues speaking, so the resumed speech interrupts it.
          model = CascadeLive(reasoner, stt, HeldTts()),
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var sentResumed = false
      var sentFinal = false

      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            // The user pauses mid-sentence while the agent speaks, then resumes before finishing.
            if (!sentResumed && event.outputTranscription?.text == TRANSFERRING) {
              sentResumed = true
              queue.sendRealtime(audio(resumed))
            }
            if (!sentFinal && event.interrupted) {
              sentFinal = true
              queue.sendRealtime(audio(WHAT_IS_IT))
            }
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }

      assertThat(sentFinal).isTrue()
      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      val finalAt = stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT }
      assertThat(finalAt).isAtLeast(0)
      assertThat(stored.indexOfFirst { it.actions.transferToAgent == "child" })
        .isGreaterThan(finalAt)
      assertThat(childReasoner.requests.single().replayed().last()).isEqualTo("user:$WHAT_IS_IT")
    }

  /**
   * Leaves user speech during a tool call with only partial transcripts, then sends a typed turn
   * when the next turn completes. Verifies that a callback transfer in a later turn runs
   * immediately.
   */
  @Test
  fun partialTranscriptsWithoutAFinal_endAtATypedTurnSoALaterTransferRunsAtOnce() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(modelText(HOLD_ON)),
            listOf(modelText(TRANSFERRING)),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      // The turn saying TRANSFERRING stays open; only the transfer ends it.
      val tts = TextToSpeech { text ->
        flow {
          var hold = false
          text.collect { chunk ->
            emit(
              TtsEvent.Audio(AudioChunk(Blob(mimeType = MIME_TYPE, data = FakeTts.ttsAudio(chunk))))
            )
            emit(TtsEvent.SpokenOutput(chunk))
            if (chunk == TRANSFERRING) hold = true
          }
          if (hold) awaitCancellation()
        }
      }
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, partialsStt(partialsQueued), tts),
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var askedForTransfer = false
      val timer = HandoverTimer()

      val events =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              if (event.turnComplete && !askedForTransfer) {
                askedForTransfer = true
                timer.speechEnded()
                queue.sendContent(user(TRANSFER_ME))
              }
              if (event.actions.transferToAgent != null) timer.handedOver()
              !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }

      timer.assertHandedOverPromptly()
      assertThat(events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(stored.mapNotNull { it.inputTranscription?.text }).containsExactly(CALL_THE_TOOL)
      assertThat(childReasoner.requests.single().replayed().last()).isEqualTo("user:$TRANSFER_ME")
    }

  @Test
  fun transferToolCallDuringPartialTranscripts_waitsForTheFinishedSpeech() =
    runBlocking<Unit> { assertToolHandoverWaitsForSpeech(inBackground = false, WaitEnd.FINAL) }

  @Test
  fun backgroundTransferDuringPartialTranscripts_waitsForTheFinishedSpeech() =
    runBlocking<Unit> { assertToolHandoverWaitsForSpeech(inBackground = true, WaitEnd.FINAL) }

  @Test
  fun transferToolCallDuringPartialTranscriptsWithoutAFinal_runsWhenTheSegmentEnds() =
    runBlocking<Unit> {
      assertToolHandoverWaitsForSpeech(inBackground = false, WaitEnd.SEGMENT_END)
    }

  @Test
  fun backgroundTransferDuringPartialTranscriptsWithoutAFinal_runsWhenTheSegmentEnds() =
    runBlocking<Unit> { assertToolHandoverWaitsForSpeech(inBackground = true, WaitEnd.SEGMENT_END) }

  @Test
  fun transferToolCallDuringPartialTranscripts_runsAfterATypedTurn() =
    runBlocking<Unit> { assertToolHandoverWaitsForSpeech(inBackground = false, WaitEnd.TYPED) }

  @Test
  fun backgroundTransferDuringPartialTranscripts_runsWhenTheServerCloses() =
    runBlocking<Unit> {
      assertToolHandoverWaitsForSpeech(inBackground = true, WaitEnd.SERVER_CLOSE)
    }

  /** How the user's speech or the session proceeds while a handover waits for that speech. */
  private enum class WaitEnd {
    FINAL,
    SEGMENT_END,
    TYPED,
    SERVER_CLOSE,
  }

  /**
   * While the user is still speaking, has the model call `transfer_to_agent` (or, when
   * [inBackground] is true, a non-blocking tool whose answer triggers the transfer), then ends the
   * speech as specified by [end]. Checks that the handover waits for that end: finished speech is
   * stored before the sub-agent runs and appears at the end of its first request, while any other
   * end hands over well before [SPEECH_WAIT_TIMEOUT].
   */
  private suspend fun assertToolHandoverWaitsForSpeech(inBackground: Boolean, end: WaitEnd) {
    val queue = LiveRequestQueue()
    val partialsQueued = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val firstCall =
      if (inBackground) {
        call("route", emptyMap())
      } else {
        call("transfer_to_agent", mapOf("agent_name" to "child"), id = "fc-2")
      }
    val reasoner =
      ScriptedReasoner(
        listOfNotNull(
          listOf(call("get_weather", emptyMap())).takeUnless { inBackground },
          listOf(firstCall),
          listOf(modelText(HOLD_ON)),
        )
      )
    val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
    val tools =
      if (inBackground) {
        listOf(nonBlockingTool("route", transferTo = "child") { release.await() })
      } else {
        listOf(toolHeldForPartials(queue, partialsQueued))
      }
    val cascade = CascadeLive(reasoner, partialsStt(partialsQueued), FakeTts())
    var rootConnection: LiveConnection? = null
    val model =
      object : Model by cascade {
        override suspend fun connect(request: LlmRequest): LiveConnection =
          cascade.connect(request).also { rootConnection = it }
      }
    val sessionService = InMemorySessionService()
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        tools = tools,
        subAgents = listOf(childAgent(childReasoner)),
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(CALL_THE_TOOL))
    var ended = false
    val timer = HandoverTimer()

    val unused =
      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            // The user starts speaking while the background call runs; the call answers afterward.
            if (inBackground && event.content?.parts?.any { it.functionCall != null } == true) {
              queue.sendRealtime(audio(PARTIALS))
            }
            if (event.partial && event.inputTranscription?.text == "what is") release.complete(Unit)
            // The handover is already recorded, so the speech ends afterward.
            if (!ended && event.actions.transferToAgent == "child") {
              ended = true
              timer.speechEnded()
              when (end) {
                WaitEnd.FINAL -> queue.sendRealtime(audio(WHAT_IS_IT))
                WaitEnd.SEGMENT_END -> queue.sendRealtime(RealtimeInput.ActivityEnd)
                WaitEnd.TYPED -> queue.sendContent(user(TRANSFER_ME))
                WaitEnd.SERVER_CLOSE -> rootConnection!!.closeSession()
              }
            }
            if (event.author == "child") timer.handedOver()
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }

    // Without a final transcript, only a release well within the wait bound counts.
    if (end != WaitEnd.FINAL) timer.assertHandedOverPromptly()

    val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
    val transfer = stored.indexOfFirst { it.actions.transferToAgent == "child" }
    val childStart = stored.indexOfFirst { it.author == "child" }
    assertThat(transfer).isIn(0 until childStart)
    // While a handover waits, nothing the transferring agent says is stored.
    assertThat(stored.drop(transfer + 1).filter { it.author == "root_agent" }).isEmpty()
    // The handover answer and later speech do not start a turn, so HOLD_ON is never requested.
    assertThat(reasoner.requests).hasSize(if (inBackground) 1 else 2)
    assertThat(childReasoner.requests).hasSize(1)
    val childRequest = childReasoner.requests.single().replayed()
    if (end == WaitEnd.FINAL) {
      assertThat(stored.mapNotNull { it.inputTranscription?.text })
        .containsExactly(CALL_THE_TOOL, WHAT_IS_IT)
        .inOrder()
      assertThat(stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
        .isIn(transfer + 1 until childStart)
      assertThat(childRequest.last()).isEqualTo("user:$WHAT_IS_IT")
    } else {
      // Neither partials nor wordless ends of speech are stored.
      assertThat(stored.mapNotNull { it.inputTranscription?.text }).containsExactly(CALL_THE_TOOL)
    }
    if (end == WaitEnd.TYPED) assertThat(childRequest.last()).isEqualTo("user:$TRANSFER_ME")
  }

  @Test
  fun callbackTransferWaitingForSpeech_dropsTheAgentsLaterCallsWithoutRunningThem() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      var sideEffectRuns = 0
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            // The turn requesting the transfer continues with a call after its text.
            listOf(modelText(TRANSFERRING), call("side_effect", emptyMap(), id = "fc-side")),
          )
        )
      val secondTurn = CompletableDeferred<Unit>()
      val model =
        ConnectionCapturingModel(
          CascadeLive(
            signalingSecondTurn(reasoner, secondTurn),
            partialsStt(partialsQueued),
            FakeTts(),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools =
            listOf(
              toolHeldForPartials(queue, partialsQueued),
              DummyTool("side_effect", declares = true) { _, _ ->
                sideEffectRuns++
                "ran"
              },
            ),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      val timer = HandoverTimer()

      withTimeout(TIMEOUT) {
        val finisher = launch {
          awaitSecondTurnEnd(secondTurn, model)
          timer.speechEnded()
          queue.sendRealtime(audio(WHAT_IS_IT))
        }
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            if (event.author == "child") timer.handedOver()
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
        finisher.cancel()
      }

      // The dropped call stays unanswered, but the handover still proceeds when speech ends.
      timer.assertHandedOverPromptly()

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(sideEffectRuns).isEqualTo(0)
      assertThat(
          stored.flatMap { it.content?.parts.orEmpty() }.mapNotNull { it.functionCall?.name }
        )
        .containsExactly("get_weather")
      assertThat(stored.indexOfFirst { it.actions.transferToAgent == "child" })
        .isGreaterThan(stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
      assertThat(childReasoner.requests.single().replayed().last()).isEqualTo("user:$WHAT_IS_IT")
    }

  @Test
  fun callbackTransferWaitingForSpeech_dropsTheAgentsFailedTurn() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(TRANSFERRING)))
        )
      // The turn requesting the transfer fails after its text; the failure does not end speech.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            emitAll(scripted.generateContent(request, stream))
            if (scripted.requests.size >= 2) throw IllegalStateException("model unavailable")
          }
        }
      val secondTurn = CompletableDeferred<Unit>()
      val model =
        ConnectionCapturingModel(
          CascadeLive(
            signalingSecondTurn(reasoner, secondTurn),
            partialsStt(partialsQueued),
            FakeTts(),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      val timer = HandoverTimer()

      withTimeout(TIMEOUT) {
        val finisher = launch {
          awaitSecondTurnEnd(secondTurn, model)
          timer.speechEnded()
          queue.sendRealtime(audio(WHAT_IS_IT))
        }
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            if (event.author == "child") timer.handedOver()
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
        finisher.cancel()
      }

      timer.assertHandedOverPromptly()

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(stored.mapNotNull { it.errorCode }).isEmpty()
      // The handover waited past the failed turn for the finished speech, which the child reads.
      assertThat(stored.indexOfFirst { it.actions.transferToAgent == "child" })
        .isGreaterThan(stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
      assertThat(childReasoner.requests.single().replayed().last()).isEqualTo("user:$WHAT_IS_IT")
    }

  /** A model wrapping [reasoner] that completes [second] when its second turn starts. */
  private fun signalingSecondTurn(reasoner: Model, second: CompletableDeferred<Unit>): Model {
    var turns = 0
    return object : Model by reasoner {
      override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
        if (++turns == 2) second.complete(Unit)
        emitAll(reasoner.generateContent(request, stream))
      }
    }
  }

  /**
   * Waits until the second turn signaled by [second] ends on [model]'s connection. Because a turn
   * queues its calls or error before ending, the live flow reads them before any speech sent
   * afterward.
   */
  private suspend fun awaitSecondTurnEnd(
    second: CompletableDeferred<Unit>,
    model: ConnectionCapturingModel,
  ) {
    second.await()
    model.connection.currentTurn()?.join()
  }

  @Test
  fun typedTurnAfterAbandonedPartials_letsALaterTransferRunAtOnce() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      // Each frame produces only a partial transcript; no final transcript or segment end follows.
      val stt = SpeechToText { audio ->
        flow { audio.collect { emit(SttEvent.Transcript("what", partial = true)) } }
      }
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("transfer_to_agent", mapOf("agent_name" to "child")))))
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, FakeTts()),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio("what"))
      var typed = false
      val timer = HandoverTimer()

      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            // The user abandons the sentence and types instead before the model transfers.
            if (!typed && event.partial && event.inputTranscription?.text == "what") {
              typed = true
              timer.speechEnded()
              queue.sendContent(user(TRANSFER_ME))
            }
            if (event.author == "child") timer.handedOver()
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }

      // The typed turn ended speech, so the transfer happens immediately, not after the wait limit.
      timer.assertHandedOverPromptly()

      assertThat(reasoner.requests.first().replayed().last()).isEqualTo("user:$TRANSFER_ME")
      assertThat(childReasoner.requests.single().replayed()).contains("user:$TRANSFER_ME")
    }

  @Test
  fun partialsThatTheSttEndsWithAnEmptyFinal_letALaterTransferRunAtOnce() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val dropped = CompletableDeferred<Unit>()
      // The STT drops the utterance heard during the tool, ending its partials with no words.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            if (text == PARTIALS) {
              emit(SttEvent.Transcript("uh", partial = true))
              emit(SttEvent.Transcript("", partial = false))
              dropped.complete(Unit)
            } else {
              emit(SttEvent.Transcript(text, partial = false))
            }
          }
        }
      }
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(call("transfer_to_agent", mapOf("agent_name" to "child"), id = "fc-2")),
            listOf(modelText(HOLD_ON)),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, FakeTts()),
          tools = listOf(toolHeldForPartials(queue, dropped)),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      val timer = HandoverTimer()

      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            // The tool answers once the STT has dropped the utterance.
            if (event.functionResponses().any { it.name == "get_weather" }) timer.speechEnded()
            if (event.author == "child") timer.handedOver()
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }

      timer.assertHandedOverPromptly()
      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(stored.mapNotNull { it.inputTranscription?.text }).containsExactly(CALL_THE_TOOL)
      // The empty final never reaches the reasoner as the user's turn.
      assertThat(reasoner.requests.flatMap { it.replayed() }).doesNotContain("user:")
      // The handover answer and later speech do not start a turn, so HOLD_ON is never requested.
      assertThat(reasoner.requests).hasSize(2)
    }

  @Test
  fun taskCompletedDuringPartialTranscripts_waitsForTheFinishedSpeechBeforeTheNextStep() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val firstReasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(call("task_completed", emptyMap(), id = "fc-2")),
          )
        )
      val secondReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val first =
        LlmAgent(
          name = "first",
          model = CascadeLive(firstReasoner, partialsStt(partialsQueued), FakeTts()),
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
        )
      val second =
        LlmAgent(name = "second", model = CascadeLive(secondReasoner, FakeStt(), FakeTts()))
      val sessionService = InMemorySessionService()
      val runner =
        InMemoryRunner(
          agent = SequentialAgent(name = "steps", subAgents = listOf(first, second)),
          appName = APP,
          sessionService = sessionService,
        )
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var sentFinal = false

      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .transformWhile { event ->
            emit(event)
            // The step has already completed, so the user finishes the sentence afterward.
            if (!sentFinal && event.functionResponses().any { it.name == "task_completed" }) {
              sentFinal = true
              queue.sendRealtime(audio(WHAT_IS_IT))
            }
            !(event.author == "second" && event.turnComplete)
          }
          .toList()
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(stored.mapNotNull { it.inputTranscription?.text })
        .containsExactly(CALL_THE_TOOL, WHAT_IS_IT)
        .inOrder()
      assertThat(stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
        .isIn(
          stored.indexOfFirst { e -> e.functionResponses().any { it.name == "task_completed" } } +
            1 until stored.indexOfFirst { it.author == "second" }
        )
      assertThat(secondReasoner.requests.single().replayed().last()).isEqualTo("user:$WHAT_IS_IT")
    }

  @Test
  fun backgroundTaskCompletedWhileTheStepSpeaks_startsTheNextStepAfterTheReply() =
    runBlocking<Unit> { assertTaskCompletedLetsTheReplyFinish(FakeTts()) }

  @Test
  fun noTts_backgroundTaskCompletedWhileTheStepReplies_startsTheNextStepAfterTheReply() =
    runBlocking<Unit> { assertTaskCompletedLetsTheReplyFinish(tts = null) }

  /**
   * Asserts that a background `task_completed` arriving while the step on [tts] has streamed part
   * of its reply lets the reply finish before the next step starts.
   */
  private suspend fun assertTaskCompletedLetsTheReplyFinish(tts: TextToSpeech?): Unit =
    coroutineScope {
      val queue = LiveRequestQueue()
      val replying = CompletableDeferred<Unit>()
      val finishReply = CompletableDeferred<Unit>()
      val finish = CompletableDeferred<Unit>()
      val firstReasoner =
        object : Model {
          override val name = "replying"
          var requests = 0

          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (requests++ == 0) {
              emit(call("task_completed", emptyMap(), id = "fc-1"))
              return@flow
            }
            emit(modelText("Rain ", partial = true))
            replying.complete(Unit)
            finishReply.await()
            emit(modelText("on both.", partial = true))
          }
        }
      val secondReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val first =
        LlmAgent(
          name = "first",
          model = CascadeLive(firstReasoner, FakeStt(), tts),
          tools = listOf(nonBlockingTool("task_completed") { finish.await() }),
        )
      val second =
        LlmAgent(name = "second", model = CascadeLive(secondReasoner, FakeStt(), FakeTts()))
      val sessionService = InMemorySessionService()
      val runner =
        InMemoryRunner(
          agent = SequentialAgent(name = "steps", subAgents = listOf(first, second)),
          appName = APP,
          sessionService = sessionService,
        )
      queue.sendRealtime(audio(UTTERANCE))
      var sentFollowUp = false

      val events =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
                sentFollowUp = true
                queue.sendRealtime(audio(FOLLOW_UP))
                // The step completes while it streams its reply to the follow-up.
                launch {
                  replying.await()
                  finish.complete(Unit)
                }
              }
              if (event.functionResponses().any { it.name == "task_completed" }) {
                finishReply.complete(Unit)
              }
              !(event.author == "second" && event.turnComplete)
            }
            .toList()
        }

      val replyAt = events.indexOfFirst {
        it.author == "first" &&
          it.outputTranscription?.finished == true &&
          it.outputTranscription.text == SECOND_ANSWER
      }
      val turnEndAt = events.indexOfLast { it.author == "first" && it.turnComplete }
      // The reply ends on its own rather than being cut off at the handover.
      assertThat(events.filter { it.author == "first" && it.interrupted }).isEmpty()
      assertThat(replyAt).isAtLeast(0)
      assertThat(turnEndAt).isGreaterThan(replyAt)
      assertThat(events.indexOfFirst { it.author == "second" }).isGreaterThan(turnEndAt)
      assertThat(sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored())
        .containsAtLeast("response:task_completed", "out:$SECOND_ANSWER", "out:$ANSWER")
        .inOrder()
    }

  /** Measures the time from the end of the user's speech to the handover that waited for it. */
  private class HandoverTimer {
    private var speechEnd: TimeMark? = null
    private var handoverAfter: Duration? = null

    /** Marks the end of the user's speech; later calls are ignored. */
    fun speechEnded() {
      if (speechEnd == null) speechEnd = TimeSource.Monotonic.markNow()
    }

    /** Marks the handover once the speech has ended; later calls are ignored. */
    fun handedOver() {
      if (handoverAfter == null) handoverAfter = speechEnd?.elapsedNow()
    }

    /**
     * Asserts that the handover occurred well within [SPEECH_WAIT_TIMEOUT] of the end of speech.
     */
    fun assertHandedOverPromptly() {
      assertThat(handoverAfter).isLessThan(SPEECH_WAIT_TIMEOUT - 1.seconds)
    }
  }

  /** Returns a sub-agent named `child` whose cascade reasons with [reasoner]. */
  private fun childAgent(
    reasoner: Model,
    includeContents: LlmAgent.IncludeContents = LlmAgent.IncludeContents.DEFAULT,
  ) =
    LlmAgent(
      name = "child",
      description = "Answers follow-ups.",
      model = CascadeLive(reasoner, FakeStt(), FakeTts()),
      includeContents = includeContents,
    )

  /** After-model callback that transfers to `child` when the model says [TRANSFERRING]. */
  private fun transferToChildOnTransferring() = AfterModelCallback { context, response ->
    if (response.outputTranscription?.text == TRANSFERRING) {
      context.actions.transferToAgent = "child"
    }
    response
  }

  /**
   * A `get_weather` tool whose first call sends [PARTIALS] on [queue] and answers once
   * [partialsQueued] completes; later calls answer immediately.
   */
  private fun toolHeldForPartials(
    queue: LiveRequestQueue,
    partialsQueued: CompletableDeferred<Unit>,
  ): DummyTool {
    var calls = 0
    return DummyTool(name = "get_weather", declares = true) { _, _ ->
      // The user starts speaking during the first call, which answers after the partials.
      if (calls++ == 0) {
        queue.sendRealtime(audio(PARTIALS))
        partialsQueued.await()
      }
      ANSWER
    }
  }

  /**
   * Interprets [PARTIALS] as speech onset and two partial transcripts, then completes
   * [partialsQueued]; interprets any other audio as a final transcript of its bytes.
   */
  private fun partialsStt(partialsQueued: CompletableDeferred<Unit>) = SpeechToText { audio ->
    flow {
      audio.collect { chunk ->
        val text = chunk.blob.data!!.decodeToString()
        if (text == PARTIALS) {
          emit(SttEvent.SpeechStarted)
          emit(SttEvent.Transcript("what", partial = true))
          emit(SttEvent.Transcript("what is", partial = true))
          partialsQueued.complete(Unit)
        } else {
          emit(SttEvent.Transcript(text, partial = false))
        }
      }
    }
  }

  @Test
  fun typedTurnWithNoOpenSpeech_queuesNoEmptyResponse() =
    runBlocking<Unit> {
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))))

      connection.sendContent(user(UTTERANCE))
      val responses = withTimeout(TIMEOUT) { connection.receive().toList() }
      connection.closeSession()

      // Only a typed turn after an open partial transcript needs a speech-end marker.
      assertThat(responses).doesNotContain(LlmResponse())
      assertThat(responses.last().turnComplete).isTrue()
    }

  @Test
  fun answerBeforeTextAfterAnOpenPartial_queuesTheSpeechEnd() =
    runBlocking<Unit> {
      val stt = SpeechToText { audio ->
        flow { audio.collect { emit(SttEvent.Transcript("what", partial = true)) } }
      }
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), stt = stt)

      connection.sendRealtime(audio("what"))
      connection.settle()
      connection.sendContent(Content(parts = listOf(weatherResponse(), Part(text = FOLLOW_UP))))
      val responses = withTimeout(TIMEOUT) { connection.receive().toList() }
      connection.closeSession()

      // Text beside a tool answer is a typed turn, so it ends the open partial with the marker.
      assertThat(responses).contains(LlmResponse())
    }

  @Test
  fun typedTurnAfterFinishedSpeech_queuesNoEmptyResponse() =
    runBlocking<Unit> {
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            emit(SttEvent.Transcript(text, partial = text == "what"))
          }
        }
      }
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, stt = stt)

      connection.sendRealtime(audio("what"))
      connection.sendRealtime(audio(UTTERANCE))
      val spokenTurn = withTimeout(TIMEOUT) { connection.receive().toList() }
      connection.sendContent(user(FOLLOW_UP))
      val typedTurn = withTimeout(TIMEOUT) { connection.receive().toList() }
      connection.closeSession()

      // The final transcript closed the partial, so the typed turn has no open speech to end.
      assertThat(spokenTurn + typedTurn).doesNotContain(LlmResponse())
      assertThat(typedTurn.last().turnComplete).isTrue()
    }

  @Test
  fun roleLessFunctionResponse_reachesTheReasonerAsTheUsers() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner)

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      // The live flow sends tool answers to a live connection without a role.
      connection.sendContent(Content(parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.last().contents.last().role).isEqualTo(Role.USER)
    }

  @Test
  fun finishedSpeechReceivedByACollectorCancelledBeforeItsBodyRuns_isDrained() =
    runBlocking<Unit> {
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))))
      connection.sendRealtime(audio(UTTERANCE))
      connection.settle()

      // Cancelled before the speech arrives, as if cancelled between its receipt and the reader.
      val received = mutableListOf<LlmResponse>()
      val reader =
        launch(start = CoroutineStart.UNDISPATCHED) {
          coroutineContext.job.cancel()
          connection.receive().collect { received += it }
        }
      reader.join()

      assertThat(received).isEmpty()
      assertThat(
          connection
            .drainFinishedSpeech {
              connection.closeSession()
              true
            }
            .map { it.text }
        )
        .containsExactly(UTTERANCE)
    }

  @Test
  fun userTurnWhileACallAwaitsItsResponse_followsTheResponse() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.settle()
      val requestsBeforeTheResponse = reasoner.requests.size
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheResponse).isEqualTo(1)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "response:get_weather",
          "user:$FOLLOW_UP",
        )
        .inOrder()
    }

  @Test
  fun handoverAnswer_isRecordedWithHeldInputWithoutStartingATurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("transfer_to_agent", emptyMap())), listOf(modelText(ANSWER)))
        )
      val transfer = DummyTool(name = "transfer_to_agent", declares = true)
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(transfer)))
      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()

      connection.sendContent(user(FOLLOW_UP))
      val response = FunctionResponse(name = "transfer_to_agent", response = emptyMap())
      connection.recordHandoverAnswer(
        Content(role = Role.USER, parts = listOf(Part(functionResponse = response)))
      )

      assertThat(LlmRequest(contents = connection.conversation()).replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:transfer_to_agent",
          "response:transfer_to_agent",
          "user:$FOLLOW_UP",
        )
        .inOrder()
      connection.settle()
      val requests = reasoner.requests.size
      connection.closeSession()
      assertThat(requests).isEqualTo(1)
    }

  @Test
  fun inputAfterTheHandoverAnswer_isRecordedWithoutStartingATurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("transfer_to_agent", emptyMap())), listOf(modelText(ANSWER)))
        )
      val transfer = DummyTool(name = "transfer_to_agent", declares = true)
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(transfer)))
      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      val response = FunctionResponse(name = "transfer_to_agent", response = emptyMap())
      connection.recordHandoverAnswer(
        Content(role = Role.USER, parts = listOf(Part(functionResponse = response)))
      )

      // Sent during the handover pause while the connection is still open.
      connection.sendContent(user(FOLLOW_UP))
      connection.sendRealtime(audio(SPOKEN_FOLLOW_UP))
      connection.settle()

      val requests = reasoner.requests.size
      val conversation = LlmRequest(contents = connection.conversation()).replayed()
      connection.closeSession()
      assertThat(requests).isEqualTo(1)
      // Only in the connection's history; the session gets the typed follow-up, not the spoken one.
      assertThat(conversation)
        .containsExactly(
          "user:$UTTERANCE",
          "call:transfer_to_agent",
          "response:transfer_to_agent",
          "user:$FOLLOW_UP",
          "user:$SPOKEN_FOLLOW_UP",
        )
        .inOrder()
    }

  @Test
  fun handoverWhileListening_queuesTheReplyEndAtOnce() =
    runBlocking<Unit> {
      val connection = connect(ScriptedReasoner())
      val replyEndQueued = CompletableDeferred<Unit>()

      connection.startHandover(CompletableDeferred(), replyEndQueued)
      val first = withTimeout(TIMEOUT) { connection.receive().first() }
      connection.closeSession()

      assertThat(replyEndQueued.isCompleted).isTrue()
      assertThat(connection.endsSpokenReply(first)).isTrue()
    }

  @Test
  fun handoverWhileThinking_queuesTheReplyEndAtOnceAndCancelsTheTurn() =
    runBlocking<Unit> {
      val thinking =
        object : Model {
          override val name = "thinking"

          override fun generateContent(request: LlmRequest, stream: Boolean) =
            flow<LlmResponse> { awaitCancellation() }
        }
      val connection = connect(thinking)
      connection.sendContent(user(UTTERANCE))
      connection.settle()
      val turn = checkNotNull(connection.currentTurn())
      val replyEndQueued = CompletableDeferred<Unit>()

      connection.startHandover(CompletableDeferred(), replyEndQueued)
      val first = withTimeout(TIMEOUT) { connection.receive().first() }
      connection.closeSession()

      assertThat(replyEndQueued.isCompleted).isTrue()
      assertThat(connection.endsSpokenReply(first)).isTrue()
      assertThat(turn.isCancelled).isTrue()
    }

  @Test
  fun noTts_handoverWhileTheReplyStreams_queuesTheReplyEndAfterTheWholeReply() =
    runBlocking<Unit> { assertListenOnlyHandoverMidReply(hangs = false) }

  @Test
  fun noTts_handoverWhileTheReplyHangs_cutsItAtTheBoundKeepingItsTextAndHeldSpeech() =
    runBlocking<Unit> { assertListenOnlyHandoverMidReply(hangs = true) }

  /**
   * Asserts that a handover during a listen-only reply whose first words have streamed waits for
   * the reply, which finishes as [SECOND_ANSWER] or, if it [hangs], is cut at the bound with only
   * those words kept. [FOLLOW_UP], finished during the reply, follows it and precedes its end.
   */
  private suspend fun assertListenOnlyHandoverMidReply(hangs: Boolean): Unit = coroutineScope {
    val replying = CompletableDeferred<Unit>()
    val finishReply = CompletableDeferred<Unit>()
    val reasoner =
      object : Model {
        override val name = "replying"

        override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
          emit(modelText("Rain ", partial = true))
          replying.complete(Unit)
          if (hangs) awaitCancellation()
          finishReply.await()
          emit(modelText("on both.", partial = true))
          emit(modelText(SECOND_ANSWER))
        }
      }
    val connection = connect(reasoner, tts = null)
    val received = mutableListOf<LlmResponse>()
    val collector = collectInto(connection, received)
    connection.sendContent(user(UTTERANCE))
    withTimeout(TIMEOUT) { replying.await() }
    // Speech onset never cuts a listen-only reply, even one that has streamed text.
    connection.sendRealtime(RealtimeInput.ActivityStart)
    connection.sendRealtime(audio(FOLLOW_UP))
    connection.sendRealtime(RealtimeInput.ActivityEnd)
    connection.settle()
    val replyEndQueued = CompletableDeferred<Unit>()

    val start = TimeSource.Monotonic.markNow()
    connection.startHandover(CompletableDeferred(), replyEndQueued)
    connection.settle()
    val queuedMidReply = replyEndQueued.isCompleted
    finishReply.complete(Unit)
    withTimeout(TIMEOUT) { replyEndQueued.await() }
    val queuedAfter = start.elapsedNow()
    connection.settle()
    connection.closeSession()
    collector.join()

    assertThat(queuedMidReply).isFalse()
    if (hangs) {
      assertThat(queuedAfter).isAtLeast(SPOKEN_REPLY_WAIT_TIMEOUT)
    } else {
      assertThat(queuedAfter).isLessThan(SPOKEN_REPLY_WAIT_TIMEOUT)
      assertThat(received.filter { it.interrupted }).isEmpty()
    }
    val replies = received.mapNotNull { it.outputTranscription?.takeIf { t -> t.finished == true } }
    assertThat(replies.map { it.text }).containsExactly(if (hangs) "Rain " else SECOND_ANSWER)
    val replyAt = received.indexOfFirst { it.outputTranscription?.finished == true }
    val speechAt = received.indexOfFirst { it.inputTranscription?.text == FOLLOW_UP }
    val turnEndAt = received.indexOfFirst { if (hangs) it.interrupted else it.turnComplete == true }
    val replyEndAt = received.indexOfFirst(connection::endsSpokenReply)
    assertThat(listOf(replyAt, speechAt, turnEndAt, replyEndAt)).isInStrictOrder()
  }

  @Test
  fun readerCancelledWhileHandingOverSpeech_drainsItWholeOnlyIfTheCallerNeverTookIt() =
    runBlocking<Unit> {
      assertThat(drainAfterACancelledHandOver(claimed = true).single().screenOnly).isFalse()
      assertThat(drainAfterACancelledHandOver(claimed = false).single().screenOnly).isTrue()
    }

  @Test
  fun readerCancelledWhileHandingOverTheEventAfterSpeech_screensTheSpeechOnlyIfNeverTaken() =
    runBlocking<Unit> {
      val neverTaken = drainAfterACancelledHandOver(claimed = true, afterTheSpeech = true)
      assertThat(neverTaken.single().screenOnly).isTrue()
      assertThat(drainAfterACancelledHandOver(claimed = false, afterTheSpeech = true)).isEmpty()
    }

  /**
   * Cancels the reader while it hands [FOLLOW_UP]'s finished speech, or with [afterTheSpeech] the
   * turn end after it, to the caller, who never took it if [claimed]. Returns what is drained.
   */
  private suspend fun drainAfterACancelledHandOver(
    claimed: Boolean,
    afterTheSpeech: Boolean = false,
  ): List<DrainedSpeech> = coroutineScope {
    val connection = connect(ScriptedReasoner())
    val handingOver = CompletableDeferred<Unit>()
    val reader = launch {
      connection.receive().collect { response ->
        val speech = response.inputTranscription?.text == FOLLOW_UP
        if (speech == afterTheSpeech) {
          // Hands the speech over in full before the turn end that answers it.
          if (speech) connection.handOverRead({ false }) {}
          return@collect
        }
        connection.handOverRead({ claimed }) {
          handingOver.complete(Unit)
          awaitCancellation()
        }
      }
    }
    connection.sendRealtime(audio(FOLLOW_UP))
    withTimeout(TIMEOUT) { handingOver.await() }
    reader.cancelAndJoin()

    connection.drainFinishedSpeech {
      connection.closeSession()
      true
    }
  }

  @Test
  fun handoverWhileSpeaking_queuesTheReplyEndAfterTheReply() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), tts = tts)
      connection.sendContent(user(UTTERANCE))
      withTimeout(TIMEOUT) { tts.speaking.await() }
      val received = mutableListOf<LlmResponse>()
      val collector = collectInto(connection, received)

      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)
      connection.settle()
      val queuedWhileSpeaking = replyEndQueued.isCompleted
      tts.release.complete(Unit)
      waitUntil { received.any(connection::endsSpokenReply) }
      connection.closeSession()
      collector.join()

      assertThat(queuedWhileSpeaking).isFalse()
      assertThat(replyEndQueued.isCompleted).isTrue()
      val ended = received.indexOfFirst(connection::endsSpokenReply)
      val before = received.subList(0, ended)
      assertThat(
          before.single { it.outputTranscription?.finished == true }.outputTranscription?.text
        )
        .isEqualTo(ANSWER)
      assertThat(before.last().turnComplete).isTrue()
      assertThat(received.filter { it.interrupted }).isEmpty()
    }

  @Test
  fun handoverAfterAStaleNoiseOnset_queuesTheReplyEndAtOnce() =
    runBlocking<Unit> {
      val onsetSent = CompletableDeferred<Unit>()
      // Noise: a speech onset with no transcript, in a segment that stays open.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect {
            emit(SttEvent.SpeechStarted)
            onsetSent.complete(Unit)
          }
        }
      }
      val clock = FakeClock()
      val connection =
        CascadeLiveConnection(
          LlmRequest(),
          ScriptedReasoner(),
          stt,
          FakeTts(),
          currentCoroutineContext(),
          clock::now,
        )
      connection.sendRealtime(audio("noise"))
      withTimeout(TIMEOUT) { onsetSent.await() }
      connection.settle()
      // No speech has followed the onset for longer than the speech-wait bound.
      clock.value = SPEECH_WAIT_TIMEOUT + 1.seconds
      val replyEndQueued = CompletableDeferred<Unit>()

      connection.startHandover(CompletableDeferred(), replyEndQueued)
      // Well under the bound, so a wait for the noise's utterance would fail this.
      val queued = withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT / 2) { replyEndQueued.await() }
      connection.closeSession()

      assertThat(queued).isNotNull()
    }

  @Test
  fun handoverAfterAPartialEndedByATypedTurn_queuesTheReplyEndAtOnce() =
    runBlocking<Unit> {
      val onsetSent = CompletableDeferred<Unit>()
      // An abandoned partial transcript, in a segment that stays open.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect {
            emit(SttEvent.Transcript("what", partial = true))
            onsetSent.complete(Unit)
          }
        }
      }
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), stt = stt)
      connection.sendRealtime(audio("noise"))
      withTimeout(TIMEOUT) { onsetSent.await() }
      connection.settle()
      connection.sendContent(user(UTTERANCE))
      val replyEndQueued = CompletableDeferred<Unit>()

      connection.startHandover(CompletableDeferred(), replyEndQueued)
      // Well under the bound, so a wait for the abandoned utterance would fail this.
      val queued = withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT / 2) { replyEndQueued.await() }
      connection.closeSession()

      assertThat(queued).isNotNull()
    }

  /**
   * Asserts that a client activity starting during a handover's reply wait, while the STT still
   * finalizes the previous segment, holds the reply end until its own utterance ends. The previous
   * segment's final comes before the STT reads that segment's end if [finalBeforeItsEnd].
   */
  private suspend fun assertActivityStartOutlivesTheLastSegment(finalBeforeItsEnd: Boolean): Unit =
    coroutineScope {
      val tts = HeldTts()
      val firstSegmentAudio = CompletableDeferred<Unit>()
      val finishFirstSegment = CompletableDeferred<Unit>()
      // Each segment's final comes after its audio; the first one's only once released.
      var sessions = 0
      val stt = SpeechToText { audio ->
        flow {
          val session = ++sessions
          var heard = ""
          audio.collect { chunk ->
            heard = chunk.blob.data!!.decodeToString()
            emit(SttEvent.Transcript(heard, partial = true))
            if (session == 1) {
              firstSegmentAudio.complete(Unit)
              if (finalBeforeItsEnd) {
                finishFirstSegment.await()
                emit(SttEvent.Transcript(heard, partial = false))
              }
            }
          }
          if (session == 1 && !finalBeforeItsEnd) finishFirstSegment.await()
          if (session != 1 || !finalBeforeItsEnd) emit(SttEvent.Transcript(heard, partial = false))
        }
      }
      val connection =
        connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), stt = stt, tts = tts)
      connection.sendContent(user(UTTERANCE))
      withTimeout(TIMEOUT) { tts.speaking.await() }
      val received = mutableListOf<LlmResponse>()
      val collector = collectInto(connection, received)
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)

      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      withTimeout(TIMEOUT) { firstSegmentAudio.await() }
      // A new barge-in starts before the first segment's session has finished.
      connection.sendRealtime(RealtimeInput.ActivityStart)
      finishFirstSegment.complete(Unit)
      connection.settle()
      val queuedDuringTheNewUtterance = replyEndQueued.isCompleted
      connection.sendRealtime(audio(NEW_FINAL))
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      withTimeout(TIMEOUT) { replyEndQueued.await() }
      waitUntil { received.any(connection::endsSpokenReply) }
      connection.closeSession()
      collector.join()

      assertThat(queuedDuringTheNewUtterance).isFalse()
      val utterance = received.indexOfFirst { it.inputTranscription?.text == NEW_FINAL }
      assertThat(utterance).isAtLeast(0)
      assertThat(received.indexOfFirst(connection::endsSpokenReply)).isGreaterThan(utterance)
    }

  @Test
  fun activityStartWhileTheLastSegmentFinalizes_queuesTheReplyEndAfterTheNewUtterance() =
    runBlocking<Unit> { assertActivityStartOutlivesTheLastSegment(finalBeforeItsEnd = false) }

  @Test
  fun activityStartBeforeTheLastSegmentsFinal_queuesTheReplyEndAfterTheNewUtterance() =
    runBlocking<Unit> { assertActivityStartOutlivesTheLastSegment(finalBeforeItsEnd = true) }

  @Test
  fun typedTurnDuringTheUtteranceWait_queuesTheReplyEndAtOnce() =
    runBlocking<Unit> {
      val partialSent = CompletableDeferred<Unit>()
      val stt = SpeechToText { audio ->
        flow {
          audio.collect {
            emit(SttEvent.Transcript("what", partial = true))
            partialSent.complete(Unit)
          }
        }
      }
      // Speech-wait timers never fire, so only the end of the utterance ends the wait.
      val connection =
        CascadeLiveConnection(
          LlmRequest(),
          ScriptedReasoner(),
          stt,
          FakeTts(),
          currentCoroutineContext(),
          FakeClock()::now,
          sleep = { awaitCancellation() },
        )
      connection.sendRealtime(audio("what"))
      withTimeout(TIMEOUT) { partialSent.await() }
      connection.settle()
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)
      connection.settle()
      val queuedWhileSpeaking = replyEndQueued.isCompleted

      connection.sendContent(user(FOLLOW_UP))
      // Well under the bound, so a wait the typed turn did not end would fail this.
      val queued = withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT / 2) { replyEndQueued.await() }
      connection.closeSession()

      assertThat(queuedWhileSpeaking).isFalse()
      assertThat(queued).isNotNull()
    }

  @Test
  fun handoverDuringALongOpenActivity_queuesTheReplyEndAfterTheActivityEnds() =
    runBlocking<Unit> {
      val clock = FakeClock()
      val connection =
        CascadeLiveConnection(
          LlmRequest(),
          ScriptedReasoner(),
          FakeStt(),
          FakeTts(),
          currentCoroutineContext(),
          clock::now,
        )
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      // The client's activity stays open past the speech-wait bound without any audio.
      clock.value = SPEECH_WAIT_TIMEOUT + 1.seconds
      val replyEndQueued = CompletableDeferred<Unit>()

      connection.startHandover(CompletableDeferred(), replyEndQueued)
      connection.settle()
      val queuedDuringTheActivity = replyEndQueued.isCompleted
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      // Well under the bound, so a wait that outlived the activity would fail this.
      val queued = withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT / 2) { replyEndQueued.await() }
      connection.closeSession()

      assertThat(queuedDuringTheActivity).isFalse()
      assertThat(queued).isNotNull()
    }

  @Test
  fun activityStartWithinAnOpenSegment_waitsForTheActivityEnd() =
    runBlocking<Unit> {
      val tts = HeldTts()
      // The earlier audio's final comes late, after the client activity started in the segment.
      val stt = SpeechToText { audio ->
        flow {
          var heard = ""
          audio.collect { chunk ->
            if (heard.isNotEmpty()) emit(SttEvent.Transcript(heard, partial = false))
            heard = chunk.blob.data!!.decodeToString()
            emit(SttEvent.Transcript(heard, partial = true))
          }
          emit(SttEvent.Transcript(heard, partial = false))
        }
      }
      val connection =
        connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), stt = stt, tts = tts)
      connection.sendContent(user(UTTERANCE))
      withTimeout(TIMEOUT) { tts.speaking.await() }
      val received = mutableListOf<LlmResponse>()
      val collector = collectInto(connection, received)
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)

      // Audio opens the segment before the client activity starts within it.
      connection.sendRealtime(audio(UTTERANCE))
      connection.settle()
      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(audio(FOLLOW_UP))
      waitUntil { received.any { it.inputTranscription?.text == UTTERANCE && !it.partial } }
      connection.settle()
      val queuedDuringTheActivity = replyEndQueued.isCompleted
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      // Well under the bound, so a wait that outlived the activity would fail this.
      val queued = withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT / 2) { replyEndQueued.await() }
      waitUntil { received.any(connection::endsSpokenReply) }
      connection.closeSession()
      collector.join()

      assertThat(queuedDuringTheActivity).isFalse()
      assertThat(queued).isNotNull()
      val followUp = received.indexOfFirst {
        it.inputTranscription?.text == FOLLOW_UP && !it.partial
      }
      assertThat(followUp).isAtLeast(0)
      assertThat(received.indexOfFirst(connection::endsSpokenReply)).isGreaterThan(followUp)
    }

  @Test
  fun activityStartDuringTheReplyWait_queuesTheReplyEndAfterTheUtterance() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), tts = tts)
      connection.sendContent(user(UTTERANCE))
      withTimeout(TIMEOUT) { tts.speaking.await() }
      val received = mutableListOf<LlmResponse>()
      val collector = collectInto(connection, received)
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)

      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.settle()
      val queuedBeforeTheUtterance = replyEndQueued.isCompleted
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      withTimeout(TIMEOUT) { replyEndQueued.await() }
      waitUntil { received.any(connection::endsSpokenReply) }
      connection.closeSession()
      collector.join()

      assertThat(queuedBeforeTheUtterance).isFalse()
      assertThat(received.any { it.interrupted }).isTrue()
      val utterance = received.indexOfFirst { it.inputTranscription?.text == FOLLOW_UP }
      assertThat(utterance).isAtLeast(0)
      assertThat(received.indexOfFirst(connection::endsSpokenReply)).isGreaterThan(utterance)
    }

  @Test
  fun activityWithoutAudioDuringTheReplyWait_queuesTheReplyEndAtOnce() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), tts = tts)
      connection.sendContent(user(UTTERANCE))
      withTimeout(TIMEOUT) { tts.speaking.await() }
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)

      connection.sendRealtime(RealtimeInput.ActivityStart)
      connection.sendRealtime(RealtimeInput.ActivityEnd)
      // Well under the bound, so an activity left open would fail this.
      val queued = withTimeoutOrNull(SPOKEN_REPLY_WAIT_TIMEOUT / 2) { replyEndQueued.await() }
      connection.closeSession()

      assertThat(queued).isNotNull()
    }

  @Test
  fun closeWhileTheReplyIsSpoken_endsTheReplyWait() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), tts = tts)
      connection.sendContent(user(UTTERANCE))
      withTimeout(TIMEOUT) { tts.speaking.await() }
      val replyEndQueued = CompletableDeferred<Unit>()
      connection.startHandover(CompletableDeferred(), replyEndQueued)
      connection.settle()
      val queuedWhileSpeaking = replyEndQueued.isCompleted

      connection.closeSession()

      assertThat(queuedWhileSpeaking).isFalse()
      assertThat(replyEndQueued.isCompleted).isTrue()
    }

  @Test
  fun inputQueuedRightBeforeTheHandoverAnswer_startsNoTurnAfterIt() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("route", emptyMap())), listOf(modelText(ANSWER))))
      // Long-running so the follow-up is not held waiting for the call's response.
      val route = DummyTool(name = "route", isLongRunning = true, declares = true)
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(route)))
      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      val response = FunctionResponse(name = "route", response = emptyMap())

      // Both reach the connection before the turn signaled by the follow-up can start.
      val followUp = launch { connection.sendContent(user(FOLLOW_UP)) }
      val answer = launch {
        connection.recordHandoverAnswer(
          Content(role = Role.USER, parts = listOf(Part(functionResponse = response)))
        )
      }
      followUp.join()
      answer.join()
      connection.settle()

      val requests = reasoner.requests.size
      connection.closeSession()
      assertThat(requests).isEqualTo(1)
    }

  @Test
  fun speechOnsetAfterAHandoverWithAQueuedTurn_reportsNoInterruption() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("route", emptyMap())), listOf(modelText(ANSWER))))
      // Long-running so the follow-up is not held waiting for the call's response.
      val route = DummyTool(name = "route", isLongRunning = true, declares = true)
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(route)))
      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      val received = mutableListOf<LlmResponse>()
      val collector = collectInto(connection, received)
      val response = FunctionResponse(name = "route", response = emptyMap())

      // The follow-up signals a turn that resumes only after the handover answer and speech onset.
      val followUp = launch { connection.sendContent(user(FOLLOW_UP)) }
      val answer = launch {
        connection.recordHandoverAnswer(
          Content(role = Role.USER, parts = listOf(Part(functionResponse = response)))
        )
      }
      followUp.join()
      connection.sendRealtime(RealtimeInput.ActivityStart)
      answer.join()
      connection.settle()

      val requests = reasoner.requests.size
      connection.closeSession()
      collector.join()
      assertThat(requests).isEqualTo(1)
      assertThat(received.filter { it.interrupted == true }).isEmpty()
    }

  @Test
  fun speechOnsetAfterAHandoverBeforeTheLaunchedTurnStarts_reportsNoInterruption() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("route", emptyMap())), listOf(modelText(ANSWER))))
      // Long-running so the follow-up is not held waiting for the call's response.
      val route = DummyTool(name = "route", isLongRunning = true, declares = true)
      val loop = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
      val connection =
        CascadeLiveConnection(
          LlmRequest(toolsDict = listOf(route)),
          reasoner,
          FakeStt(),
          FakeTts(),
          OneStepPerDispatch(loop),
        )
      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      val received = mutableListOf<LlmResponse>()
      val collector = collectInto(connection, received)
      connection.settle()
      val response = FunctionResponse(name = "route", response = emptyMap())

      // The loop runs these steps in order: (1) follow-up, (2) answer and onset sends,
      // (3) turn loop launching the follow-up's turn, (4) answer, (5) onset, and (6) that turn.
      val followUp =
        launch(start = CoroutineStart.UNDISPATCHED) { connection.sendContent(user(FOLLOW_UP)) }
      val answer = launch {
        connection.recordHandoverAnswer(
          Content(role = Role.USER, parts = listOf(Part(functionResponse = response)))
        )
      }
      val onset = launch { connection.sendRealtime(RealtimeInput.ActivityStart) }
      joinAll(followUp, answer, onset)
      connection.settle()

      val requests = reasoner.requests.size
      // The answer cancelled the launched follow-up turn, proving the steps hit the window above.
      val launchedTurnCancelled = connection.currentTurn()!!.isCancelled
      connection.closeSession()
      collector.join()
      assertThat(requests).isEqualTo(1)
      assertThat(launchedTurnCancelled).isTrue()
      assertThat(received.filter { it.interrupted == true }).isEmpty()
    }

  @Test
  fun userTurnWhileALongRunningCallIsPending_isAnsweredRightAway() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("start_job", emptyMap())), listOf(modelText(ANSWER))))
      val longRunning = DummyTool(name = "start_job", isLongRunning = true)
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(longRunning)))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "call:start_job", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun userTurnWhileANonBlockingCallIsPending_isAnsweredRightAway() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
          )
        )
      val connection = connect(reasoner, request = nonBlockingWeatherRequest())

      connection.sendContent(user(UTTERANCE))
      val callId = connection.drainTurn().callId()
      val callTurnEnd = connection.drainTurn()
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.awaitTurn()
      val requestsBeforeTheResponse = reasoner.requests.size
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse(callId))))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(callTurnEnd.single().turnComplete).isTrue()
      assertThat(requestsBeforeTheResponse).isEqualTo(2)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "user:$FOLLOW_UP",
          "model:$ANSWER",
          "response:get_weather",
        )
        .inOrder()
    }

  @Test
  fun nonBlockingAnswerBeforeTheBlockingOne_joinsItsTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "get_time")), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, request = weatherAndTimeRequest("get_time"))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(timeResponse(FunctionResponseScheduling.SILENT)))
      )
      connection.settle()
      val requestsBeforeTheBlockingAnswer = reasoner.requests.size
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheBlockingAnswer).isEqualTo(1)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "call:get_time",
          "response:get_time",
          "response:get_weather",
        )
        .inOrder()
    }

  @Test
  fun silentNonBlockingAnswerAfterTheBlockingOne_startsNoTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "get_time")), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, request = weatherAndTimeRequest("get_time"))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(timeResponse(FunctionResponseScheduling.SILENT)))
      )
      connection.settle()
      val conversation = connection.conversation()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
      assertThat(LlmRequest(contents = conversation).replayed().last())
        .isEqualTo("response:get_time")
    }

  @Test
  fun parallelNonBlockingAnswersApart_joinTheConversationAsTheyArrive() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(parallelCalls("get_weather", "get_time")),
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
            listOf(modelText(HOLD_ON)),
          )
        )
      val connection = connect(reasoner, request = weatherAndTimeRequest("get_weather", "get_time"))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      // A turn ending only in non-blocking calls ends with turn-complete.
      assertThat(connection.drainTurn().single().turnComplete).isTrue()
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(timeResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(4)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "call:get_time",
          "user:$FOLLOW_UP",
          "model:$ANSWER",
          "response:get_weather",
          "model:$SECOND_ANSWER",
          "response:get_time",
        )
        .inOrder()
      assertThat(reasoner.requests.flatMap { it.shortResponseTurns() }).isEmpty()
    }

  @Test
  fun callTurnMixingNonBlockingAndLongRunningCalls_omitsTurnComplete() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("start_job", "get_time")), listOf(modelText(ANSWER)))
        )
      val time =
        FunctionDeclaration(name = "get_time", description = "", behavior = Behavior.NON_BLOCKING)
      val request =
        LlmRequest(
          config = GenerateContentConfig(tools = listOf(Tool(functionDeclarations = listOf(time)))),
          toolsDict =
            listOf(
              DummyTool(name = "start_job", isLongRunning = true),
              DummyTool(name = "get_time"),
            ),
        )
      val connection = connect(reasoner, request = request)

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(user(FOLLOW_UP))
      val nextTurn = connection.drainTurn()
      connection.closeSession()

      // A turn-complete from the call turn would end this drain before the reply.
      assertThat(nextTurn.first().turnComplete).isNotEqualTo(true)
      assertThat(nextTurn.last().turnComplete).isTrue()
      assertThat(reasoner.requests).hasSize(2)
    }

  /**
   * A request offering `get_weather` and `get_time`, declaring the [nonBlocking] ones non-blocking.
   */
  private fun weatherAndTimeRequest(vararg nonBlocking: String): LlmRequest {
    val declarations = nonBlocking.map {
      FunctionDeclaration(name = it, description = "", behavior = Behavior.NON_BLOCKING)
    }
    return LlmRequest(
      config = GenerateContentConfig(tools = listOf(Tool(functionDeclarations = declarations))),
      toolsDict = listOf(weatherTool(), DummyTool(name = "get_time")),
    )
  }

  /** The response to the `get_time` call that [parallelCalls] makes second, with [scheduling]. */
  private fun timeResponse(scheduling: FunctionResponseScheduling? = null) =
    Part(
      functionResponse =
        FunctionResponse(
          name = "get_time",
          response = mapOf("result" to "noon"),
          id = "fc-2",
          scheduling = scheduling,
        )
    )

  @Test
  fun strictModel_speechWhileANonBlockingCallRuns_getsAPendingResponseThenTheResultAsText() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
          ),
          deferredFunctionResponses = false,
        )
      val connection = connect(reasoner, request = nonBlockingWeatherRequest())

      connection.sendContent(user(UTTERANCE))
      val callId = connection.drainTurn().callId()
      connection.awaitTurn()
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse(callId))))
      connection.awaitTurn()
      connection.closeSession()

      val (_, beforeTheResult, afterTheResult) = reasoner.requests
      assertThat(beforeTheResult.replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "response:get_weather",
          "user:$FOLLOW_UP",
        )
        .inOrder()
      assertThat(beforeTheResult.contents[2].parts.single().functionResponse)
        .isEqualTo(FunctionResponse(name = "get_weather", response = PENDING_RESULT, id = callId))
      // The earlier turns are sent unchanged, so a cached prompt prefix still applies.
      assertThat(afterTheResult.contents.take(4)).isEqualTo(beforeTheResult.contents)
      assertThat(afterTheResult.replayed().drop(4))
        .containsExactly(
          "model:$ANSWER",
          "user:`get_weather` tool (call $callId) returned result: {\"result\":\"$ANSWER\"}",
        )
        .inOrder()
      assertThat(reasoner.requests.filterNot { it.pairsEveryCall() }).isEmpty()
    }

  @Test
  fun strictModel_userTurnWhileBackgroundCallsRun_answersEachWithAPendingResponse() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(parallelCalls("get_weather", "start_job", "delegate")),
            listOf(modelText(ANSWER)),
          ),
          deferredFunctionResponses = false,
        )
      val task = LlmAgent("delegate", ScriptedReasoner(), mode = AgentMode.TASK)
      val longRunning = DummyTool(name = "start_job", isLongRunning = true)
      val request =
        nonBlockingWeatherRequest()
          .copy(toolsDict = listOf(weatherTool(), longRunning, TaskAgentTool(task)))
      val connection = connect(reasoner, request = request)

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(user(FOLLOW_UP))
      connection.awaitTurn()
      connection.closeSession()

      val replayed = reasoner.requests.last()
      assertThat(replayed.contents[2].parts.map { it.functionResponse?.id })
        .containsExactly("fc-1", "fc-2", "fc-3")
        .inOrder()
      assertThat(replayed.contents[2].parts.map { it.functionResponse?.response })
        .containsExactly(PENDING_RESULT, PENDING_RESULT, PENDING_RESULT)
      assertThat(replayed.replayed().last()).isEqualTo("user:$FOLLOW_UP")
      assertThat(replayed.pairsEveryCall()).isTrue()
    }

  @Test
  fun strictModel_resultRightAfterItsCall_isSentWithoutAPendingResponse() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))),
          deferredFunctionResponses = false,
        )
      val connection = connect(reasoner, request = nonBlockingWeatherRequest())

      connection.sendContent(user(UTTERANCE))
      val callId = connection.drainTurn().callId()
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse(callId))))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.last().contents.drop(2))
        .containsExactly(Content(role = Role.USER, parts = listOf(weatherResponse(callId))))
    }

  @Test
  fun strictModel_blockingAndNonBlockingCalls_pairTheUnansweredOneWithTheBlockingAnswer() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(parallelCalls("get_weather", "get_time")),
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
          ),
          deferredFunctionResponses = false,
        )
      val connection = connect(reasoner, request = weatherAndTimeRequest("get_time"))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(timeResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests[1].contents[2].parts.map { it.functionResponse?.response })
        .containsExactly(mapOf("result" to ANSWER), PENDING_RESULT)
        .inOrder()
      assertThat(reasoner.requests.last().replayed().drop(5))
        .containsExactly(
          "model:$ANSWER",
          "user:`get_time` tool (call fc-2) returned result: {\"result\":\"noon\"}",
        )
        .inOrder()
      assertThat(reasoner.requests.filterNot { it.pairsEveryCall() }).isEmpty()
    }

  @Test
  fun strictModel_history_answersEachCallOnceInTheNextTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER))), deferredFunctionResponses = false)
      val connection = connect(reasoner)
      val calls = parallelCalls("get_weather", "get_weather", "get_time").content!!
      val image = FunctionResponsePart(FunctionResponseBlob("image/png", data = byteArrayOf(1)))
      val idLess = Part(functionResponse = FunctionResponse("get_weather", mapOf("result" to 1)))
      val time =
        Part(
          functionResponse =
            FunctionResponse("get_time", mapOf("result" to 3), "fc-3", parts = listOf(image))
        )
      val wrongId = Part(functionResponse = FunctionResponse("get_weather", emptyMap(), "fc-9"))
      val late =
        Part(
          functionResponse =
            FunctionResponse("get_time", mapOf("result" to 2), parts = listOf(image))
        )

      connection.sendHistory(
        listOf(
          user(UTTERANCE),
          calls,
          // Response turns with nothing between them answer the calls together.
          Content(role = Role.USER, parts = listOf(idLess)),
          Content(role = Role.USER, parts = listOf(time, wrongId)),
          call("start_job", emptyMap(), id = "fc-4").content!!,
          Content(role = Role.MODEL, parts = listOf(Part(text = HOLD_ON))),
          Content(role = Role.USER, parts = listOf(late)),
          user(FOLLOW_UP),
        )
      )
      connection.awaitTurn()
      connection.closeSession()

      val sent = reasoner.requests.single()
      assertThat(sent.contents[2].parts)
        .containsExactly(
          Part(functionResponse = idLess.functionResponse!!.copy(id = "fc-1")),
          time,
          Part(functionResponse = FunctionResponse("get_weather", PENDING_RESULT, "fc-2")),
          Part(text = "`get_weather` tool (call fc-9) returned result: {}"),
        )
        .inOrder()
      // The pending response gets a user turn of its own, ahead of the model turn after the call.
      assertThat(sent.contents[4])
        .isEqualTo(
          Content(
            role = Role.USER,
            parts =
              listOf(Part(functionResponse = FunctionResponse("start_job", PENDING_RESULT, "fc-4"))),
          )
        )
      assertThat(sent.replayed().drop(10))
        .containsExactly(
          "model:$HOLD_ON",
          "user:`get_time` tool returned result: {\"result\":2}",
          "user:$FOLLOW_UP",
        )
        .inOrder()
      // A response answered in place keeps its media; the late result's text leaves it out.
      assertThat(
          sent.contents.flatMap { it.parts }.filter { it.functionResponse?.parts?.any() == true }
        )
        .containsExactly(time)
      assertThat(sent.contents[6].parts)
        .containsExactly(Part(text = "`get_time` tool returned result: {\"result\":2}"))
      assertThat(sent.pairsEveryCall()).isTrue()
    }

  @Test
  fun strictModel_idLessResponseBeforeOneWithAnId_takesTheCallLeftOver() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER))), deferredFunctionResponses = false)
      val connection = connect(reasoner)
      val idLess = FunctionResponse("get_weather", mapOf("result" to 2))
      val first = FunctionResponse("get_weather", mapOf("result" to 1), "fc-1")

      connection.sendHistory(
        listOf(
          user(UTTERANCE),
          parallelCalls("get_weather", "get_weather").content!!,
          Content(
            role = Role.USER,
            parts = listOf(Part(functionResponse = idLess), Part(functionResponse = first)),
          ),
          user(FOLLOW_UP),
        )
      )
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.single().contents[2].parts)
        .containsExactly(
          Part(functionResponse = idLess.copy(id = "fc-2")),
          Part(functionResponse = first),
        )
        .inOrder()
    }

  /**
   * Whether each call is answered once in the next turn, and each response answers the turn before.
   */
  private fun LlmRequest.pairsEveryCall(): Boolean {
    val calls = contents.map { content ->
      content.parts.mapNotNull { it.functionCall }.map { it.id.orEmpty() }.sorted()
    }
    val responses = contents.map { content ->
      content.parts.mapNotNull { it.functionResponse }.map { it.id.orEmpty() }.sorted()
    }
    return contents.indices.all { i ->
      val answered = calls[i].isEmpty() || responses.getOrNull(i + 1) == calls[i]
      answered && (responses[i].isEmpty() || calls.getOrNull(i - 1) == responses[i])
    }
  }

  @Test
  fun silentAnswerToABlockingCall_stillResumesTheTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      val callId = connection.drainTurn().callId()
      val silent = weatherResponse(callId, FunctionResponseScheduling.SILENT)
      connection.sendContent(Content(role = Role.USER, parts = listOf(silent)))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
    }

  @Test
  fun silentAnswerToALongRunningCall_startsATurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("start_job", emptyMap())), listOf(modelText(ANSWER))))
      val longRunning = DummyTool(name = "start_job", isLongRunning = true)
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(longRunning)))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      // Scheduling applies only to calls declared non-blocking, which this one is not.
      val silent =
        FunctionResponse(
          name = "start_job",
          response = mapOf("status" to "done"),
          scheduling = FunctionResponseScheduling.SILENT,
        )
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(Part(functionResponse = silent)))
      )
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
    }

  @Test
  fun speechDuringABackgroundTool_followsTheToolsAnswer() =
    runBlocking<Unit> {
      val slow = GatedTool("slow_tool")
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("slow_tool", emptyMap())), listOf(modelText(ANSWER))))

      runLiveWith(reasoner, listOf(slow)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { slow.started.await() }
        say(FOLLOW_UP)
        val requestsBeforeTheAnswer = reasoner.requests.size
        slow.release.complete(Unit)
        val unused = awaitSent()
        awaitSpoken(ANSWER)

        assertThat(requestsBeforeTheAnswer).isEqualTo(1)
        assertThat(reasoner.requests).hasSize(2)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:slow_tool",
            "response:slow_tool",
            "user:$FOLLOW_UP",
          )
          .inOrder()
      }
    }

  @Test
  fun speechDuringANonBlockingTool_isAnsweredBeforeTheToolsAnswer() =
    runBlocking<Unit> {
      val slow = GatedTool("slow_tool", Behavior.NON_BLOCKING)
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("slow_tool", emptyMap())),
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
          )
        )

      runLiveWith(reasoner, listOf(slow)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { slow.started.await() }
        say(FOLLOW_UP)
        awaitSpoken(ANSWER)
        val requestsBeforeTheAnswer = reasoner.requests.size
        slow.release.complete(Unit)
        val unused = awaitSent()
        awaitSpoken(SECOND_ANSWER)

        assertThat(requestsBeforeTheAnswer).isEqualTo(2)
        assertThat(reasoner.requests).hasSize(3)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:slow_tool",
            "user:$FOLLOW_UP",
            "model:$ANSWER",
            "response:slow_tool",
          )
          .inOrder()
      }
    }

  @Test
  fun silentAnswerToANonBlockingTool_startsNoTurnAndReachesTheNextOne() =
    runBlocking<Unit> {
      val slow = GatedTool("slow_tool", responseScheduling = FunctionResponseScheduling.SILENT)
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("slow_tool", emptyMap())), listOf(modelText(ANSWER))))

      runLiveWith(reasoner, listOf(slow)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { slow.started.await() }
        slow.release.complete(Unit)
        val answer = awaitSent()
        val requestsAfterTheAnswer = reasoner.requests.size
        say(FOLLOW_UP)
        awaitSpoken(ANSWER)

        assertThat(answer.parts.single().functionResponse?.scheduling)
          .isEqualTo(FunctionResponseScheduling.SILENT)
        assertThat(requestsAfterTheAnswer).isEqualTo(1)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:slow_tool",
            "response:slow_tool",
            "user:$FOLLOW_UP",
          )
          .inOrder()
      }
    }

  @Test
  fun toolWithOnlyAResponseScheduling_letsTheCascadeAnswerSpeechWhileItRuns() =
    runBlocking<Unit> {
      val slow = GatedTool("slow_tool", responseScheduling = FunctionResponseScheduling.SILENT)
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("slow_tool", emptyMap())), listOf(modelText(SECOND_ANSWER)))
        )

      runLiveWith(reasoner, listOf(slow)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { slow.started.await() }
        say(FOLLOW_UP)
        awaitSpoken(SECOND_ANSWER)
        slow.release.complete(Unit)

        assertThat(reasoner.requests.last().replayed())
          .containsExactly("user:$UTTERANCE", "call:slow_tool", "user:$FOLLOW_UP")
          .inOrder()
      }
    }

  @Test
  fun liveToolBehaviors_areNotSentToTheReasoner() =
    runBlocking<Unit> {
      val tools =
        listOf(
          GatedTool("non_blocking_tool", Behavior.NON_BLOCKING),
          GatedTool("scheduled_tool", responseScheduling = FunctionResponseScheduling.WHEN_IDLE),
          GatedTool("blocking_tool", Behavior.BLOCKING),
        )
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))

      runLiveWith(reasoner, tools) {
        say(UTTERANCE)
        awaitSpoken(ANSWER)
      }

      val declarations =
        reasoner.requests.single().config.tools.orEmpty().flatMap {
          it.functionDeclarations.orEmpty()
        }
      assertThat(declarations.map { it.name })
        .containsExactly("non_blocking_tool", "scheduled_tool", "blocking_tool")
      assertThat(declarations.map { it.behavior }).containsExactly(null, null, null)
    }

  @Test
  fun whenIdleAnswerMidUtteranceInLiveRun_defersUntilBoundAndExpiresSpeechBeforeHandover() =
    runBlocking<Unit> {
      val clock = FakeClock()
      val sleepStarted = CompletableDeferred<Unit>()
      val releaseSleep = CompletableDeferred<Unit>()
      var deferredFor: Duration? = null
      val slowTool =
        GatedTool(
          "slow_tool",
          behavior = Behavior.NON_BLOCKING,
          responseScheduling = FunctionResponseScheduling.WHEN_IDLE,
        )
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("slow_tool", emptyMap())),
            listOf(call("transfer_to_agent", mapOf("agent_name" to "child"), id = "fc-2")),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      lateinit var rootConnection: CascadeLiveConnection
      val model =
        object : Model by reasoner {
          override suspend fun connect(request: LlmRequest): LiveConnection =
            CascadeLiveConnection(
                request,
                reasoner,
                partialsStt(CompletableDeferred()),
                FakeTts(),
                currentCoroutineContext(),
                clock::now,
              ) { duration ->
                deferredFor = duration
                sleepStarted.complete(Unit)
                releaseSleep.await()
              }
              .also { rootConnection = it }
        }
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools = listOf(slowTool),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      val queue = LiveRequestQueue()
      val events = Channel<Event>(Channel.UNLIMITED)
      val run = launch {
        try {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .collect { events.send(it) }
        } finally {
          events.close()
        }
      }

      queue.sendRealtime(audio(UTTERANCE))
      withTimeout(TIMEOUT) { slowTool.started.await() }
      // The user starts speaking; the live flow reads the partial transcript.
      queue.sendRealtime(audio(PARTIALS))
      withTimeout(TIMEOUT) {
        while (true) {
          val event = events.receive()
          if (event.partial && event.inputTranscription?.text == "what is") break
        }
      }
      // The WHEN_IDLE answer arrives mid-utterance and must wait for the speech bound.
      slowTool.release.complete(Unit)
      withTimeout(TIMEOUT) { sleepStarted.await() }
      rootConnection.settle()
      val requestsMidUtterance = reasoner.requests.size

      val timer = HandoverTimer()
      timer.speechEnded()
      clock.value += SPEECH_WAIT_TIMEOUT
      releaseSleep.complete(Unit)
      val afterDeferral = mutableListOf<Event>()
      withTimeout(TIMEOUT) {
        while (true) {
          val event = events.receive()
          afterDeferral += event
          if (event.author == "child") timer.handedOver()
          if (event.author == "child" && event.turnComplete) break
        }
      }
      queue.close()
      withTimeout(TIMEOUT) { run.join() }

      assertThat(deferredFor).isEqualTo(SPEECH_WAIT_TIMEOUT)
      assertThat(requestsMidUtterance).isEqualTo(1)
      timer.assertHandedOverPromptly()
      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests[1].replayed()).contains("response:slow_tool")
      assertThat(
          afterDeferral
            .filter { it.author == "child" }
            .mapNotNull { it.outputTranscription?.takeIf { t -> t.finished == true }?.text }
        )
        .containsExactly(ANSWER)
    }

  /** A request declaring `get_weather` as non-blocking, as a live run does. */
  private fun nonBlockingWeatherRequest(): LlmRequest {
    val declaration =
      FunctionDeclaration(name = "get_weather", description = "", behavior = Behavior.NON_BLOCKING)
    return LlmRequest(
      config =
        GenerateContentConfig(tools = listOf(Tool(functionDeclarations = listOf(declaration)))),
      toolsDict = listOf(weatherTool()),
    )
  }

  @Test
  fun streamingNonBlockingTool_answersItsPendingAnswerAndEachUpdate() =
    runBlocking<Unit> {
      val watch = StreamingTool()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("watch", emptyMap())),
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
          )
        )

      runLiveWith(reasoner, listOf(watch)) {
        say(UTTERANCE)
        val pending = awaitSent()
        awaitSpoken(ANSWER)
        val requestsAfterThePendingAnswer = reasoner.requests.size
        watch.release.complete(Unit)
        awaitSpoken(SECOND_ANSWER)

        assertThat(pending.responseNames()).containsExactly("watch")
        assertThat(requestsAfterThePendingAnswer).isEqualTo(2)
        assertThat(reasoner.requests).hasSize(3)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:watch",
            "response:watch",
            "model:$ANSWER",
            "response:watch",
          )
          .inOrder()
      }
    }

  @Test
  fun silentStreamingTool_startsNoTurnForItsPendingAnswerOrUpdates() =
    runBlocking<Unit> {
      val watch = StreamingTool(FunctionResponseScheduling.SILENT)
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("watch", emptyMap())), listOf(modelText(ANSWER))))

      runLiveWith(reasoner, listOf(watch)) {
        say(UTTERANCE)
        val unused = awaitSent()
        watch.release.complete(Unit)
        withTimeout(TIMEOUT) { while (recordedAnswers().size < 2) delay(10) }
        val requestsBeforeTheFollowUp = reasoner.requests.size
        say(FOLLOW_UP)
        awaitSpoken(ANSWER)

        assertThat(requestsBeforeTheFollowUp).isEqualTo(1)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:watch",
            "response:watch",
            "response:watch",
            "user:$FOLLOW_UP",
          )
          .inOrder()
      }
    }

  /**
   * A non-blocking `watch` tool whose call is answered as pending and which then streams one update
   * once [release] completes, with [responseScheduling].
   */
  private class StreamingTool(override val responseScheduling: FunctionResponseScheduling? = null) :
    BaseTool("watch", "Streams updates.") {
    override val behavior = Behavior.NON_BLOCKING
    val release = CompletableDeferred<Unit>()

    override fun declaration() = FunctionDeclaration(name = name, description = description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = flow {
      release.await()
      emit(ANSWER)
    }
  }

  @Test
  fun parallelBackgroundCallsAnsweredApart_startOneTurnOnceBothAnswered() =
    runBlocking<Unit> {
      val weather = GatedTool("get_weather")
      val time = GatedTool("get_time")
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "get_time")), listOf(modelText(ANSWER)))
        )

      runLiveWith(reasoner, listOf(weather, time)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { listOf(weather.started, time.started).awaitAll() }
        weather.release.complete(Unit)
        val first = awaitSent()
        val requestsBetweenTheAnswers = reasoner.requests.size
        time.release.complete(Unit)
        val second = awaitSent()
        awaitSpoken(ANSWER)

        // Each background answer reaches the connection in its own message.
        assertThat(first.responseNames()).containsExactly("get_weather")
        assertThat(second.responseNames()).containsExactly("get_time")
        assertThat(requestsBetweenTheAnswers).isEqualTo(1)
        assertThat(reasoner.requests).hasSize(2)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:get_weather",
            "call:get_time",
            "response:get_weather",
            "response:get_time",
          )
          .inOrder()
        assertThat(reasoner.requests.last().shortResponseTurns()).isEmpty()
      }
    }

  @Test
  fun speechBetweenTwoBackgroundAnswers_followsBoth() =
    runBlocking<Unit> {
      val weather = GatedTool("get_weather")
      val time = GatedTool("get_time")
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "get_time")), listOf(modelText(ANSWER)))
        )

      runLiveWith(reasoner, listOf(weather, time)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { listOf(weather.started, time.started).awaitAll() }
        weather.release.complete(Unit)
        val first = awaitSent()
        say(FOLLOW_UP)
        val requestsBeforeTheLastAnswer = reasoner.requests.size
        time.release.complete(Unit)
        val second = awaitSent()
        awaitSpoken(ANSWER)

        assertThat(first.responseNames()).containsExactly("get_weather")
        assertThat(second.responseNames()).containsExactly("get_time")
        assertThat(requestsBeforeTheLastAnswer).isEqualTo(1)
        assertThat(reasoner.requests).hasSize(2)
        assertThat(reasoner.requests.last().replayed())
          .containsExactly(
            "user:$UTTERANCE",
            "call:get_weather",
            "call:get_time",
            "response:get_weather",
            "response:get_time",
            "user:$FOLLOW_UP",
          )
          .inOrder()
        assertThat(reasoner.requests.last().shortResponseTurns()).isEmpty()
      }
    }

  @Test
  fun longRunningAnswerBeforeTheAwaitedOne_joinsItAheadOfHeldSpeech() =
    runBlocking<Unit> {
      val weather = GatedTool("get_weather")
      val job = GatedTool("start_job", isLongRunning = true)
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "start_job")), listOf(modelText(ANSWER)))
        )

      runLiveWith(reasoner, listOf(weather, job)) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { listOf(weather.started, job.started).awaitAll() }
        job.release.complete(Unit)
        val first = awaitSent()
        say(FOLLOW_UP)
        val requestsBeforeTheAwaitedAnswer = reasoner.requests.size
        weather.release.complete(Unit)
        val unused = awaitSent()
        awaitSpoken(ANSWER)

        assertThat(first.responseNames()).containsExactly("start_job")
        assertThat(requestsBeforeTheAwaitedAnswer).isEqualTo(1)
        assertThat(reasoner.requests).hasSize(2)
        assertThat(reasoner.requests.last().contents.map { it.replayedParts() })
          .containsExactly(
            listOf("user:$UTTERANCE"),
            listOf("call:get_weather", "call:start_job"),
            listOf("response:start_job", "response:get_weather"),
            listOf("user:$FOLLOW_UP"),
          )
          .inOrder()
      }
    }

  @Test
  fun transferBesideAnOrdinaryCall_stillHandsOver() =
    runBlocking<Unit> {
      val transfer = FunctionCall(id = "fc-2", name = "transfer_to_agent")
      val calls =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(functionCall = FunctionCall(id = "fc-1", name = "get_weather")),
                  Part(functionCall = transfer.copy(args = mapOf("agent_name" to "helper"))),
                ),
            )
        )
      val rootReasoner = ScriptedReasoner(listOf(listOf(calls)))
      val helperReasoner = ScriptedReasoner(listOf(listOf(modelText("Helper here."))))
      val helper =
        LlmAgent(name = "helper", model = CascadeLive(helperReasoner, FakeStt(), FakeTts()))

      val sessionService = InMemorySessionService()
      runLiveWith(
        rootReasoner,
        listOf(weatherTool()),
        sessionService = sessionService,
        subAgents = listOf(helper),
      ) {
        say(UTTERANCE)
        awaitSpoken("Helper here.", author = "helper")
        // The stored answer event is the message the live flow sent to the connection.
        val answers =
          sessionService
            .getSession(SessionKey(APP, USER, SESSION))!!
            .events
            .mapNotNull { it.content }
            .single { content -> content.parts.any { it.functionResponse != null } }

        // Alongside a handover, the ordinary call is answered in the turn, in the same message.
        assertThat(answers.responseNames()).containsExactly("get_weather", "transfer_to_agent")
        // Both answers reached the root's connection and were recorded without starting a turn.
        assertThat(recordedAnswers()).containsExactly("get_weather", "transfer_to_agent")
        // The handover's answer is recorded, so the root starts no turn for it.
        assertThat(rootReasoner.requests).hasSize(1)
        val replayed = helperReasoner.requests.single().replayed()
        assertThat(replayed.first()).isEqualTo("user:$UTTERANCE")
        assertThat(replayed.last()).contains("transfer_to_agent")
        assertThat(helperReasoner.requests.single().shortResponseTurns()).isEmpty()
      }
    }

  @Test
  fun backgroundCallUnansweredAtTheRunsEnd_neitherHangsNorBreaksTheNextHistory() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("slow_tool", emptyMap())),
            listOf(modelText(ANSWER)),
            listOf(modelText("Also sunny.")),
          )
        )
      val sessionService = InMemorySessionService()
      val live = LiveRunConfig(toolFinishTimeout = 10.milliseconds)
      val slow = GatedTool("slow_tool")

      // The tool is never released, so the run ends while its call is unanswered.
      runLiveWith(reasoner, listOf(slow), live, sessionService) {
        say(UTTERANCE)
        withTimeout(TIMEOUT) { slow.started.await() }
        say(FOLLOW_UP)
      }
      val requestsInTheFirstRun = reasoner.requests.size
      runLiveWith(reasoner, listOf(GatedTool("slow_tool")), live, sessionService) {
        say("and Friday")
        awaitSpoken("Also sunny.")
      }

      assertThat(requestsInTheFirstRun).isEqualTo(1)
      // The next connection answers the held turn at the end of its history, then the new turn.
      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests[1].replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:slow_tool",
          "response:slow_tool",
          "user:$FOLLOW_UP",
        )
        .inOrder()
      assertThat(reasoner.requests[2].replayed().takeLast(2))
        .containsExactly("model:$ANSWER", "user:and Friday")
        .inOrder()
      assertThat(reasoner.requests.flatMap { it.shortResponseTurns() }).isEmpty()
    }

  /**
   * A tool that signals [started] when called, then responds with [ANSWER] once [release]
   * completes.
   */
  private class GatedTool(
    name: String,
    override val behavior: Behavior? = null,
    override val responseScheduling: FunctionResponseScheduling? = null,
    isLongRunning: Boolean = false,
  ) : BaseTool(name, "Answers once released.", isLongRunning = isLongRunning) {
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    override fun declaration() = FunctionDeclaration(name = name, description = description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
      started.complete(Unit)
      release.await()
      return ANSWER
    }
  }

  /** Drives a live run started by [runLiveWith], step by step. */
  private class LiveRun(
    private val model: ConnectionCapturingModel,
    private val queue: LiveRequestQueue,
    private val events: Channel<Event>,
  ) {
    /**
     * Sends [text] as audio and returns once the connection has accepted it and any turn it started
     * has sent its request.
     */
    suspend fun say(text: String) {
      queue.sendRealtime(audio(text))
      // The connection emits a final transcript as it accepts the user's turn.
      awaitEvent {
        it.inputTranscription?.let { t -> t.text == text && t.finished == true } == true
      }
      model.connection.settle()
    }

    /**
     * Returns the content of the next function-response event once the connection has processed all
     * input sent so far and any resulting turn has sent its request. The live flow sends each
     * function-response event to the connection as a single message.
     */
    suspend fun awaitSent(): Content {
      var content: Content? = null
      awaitEvent { event ->
        content = event.content?.takeIf { c -> c.parts.any { it.functionResponse != null } }
        content != null
      }
      model.connection.settle()
      return checkNotNull(content)
    }

    /** Names of the function responses recorded in the connection's conversation. */
    suspend fun recordedAnswers(): List<String> =
      model.connection.conversation().flatMap { it.parts }.mapNotNull { it.functionResponse?.name }

    /** Waits until [author] has finished saying [text]. */
    suspend fun awaitSpoken(text: String, author: String = "root_agent") {
      awaitEvent {
        it.author == author &&
          it.outputTranscription?.let { t -> t.text == text && t.finished == true } == true
      }
    }

    private suspend fun awaitEvent(predicate: (Event) -> Boolean) {
      withTimeout(TIMEOUT) { while (!predicate(events.receive())) continue }
    }
  }

  /**
   * Starts `Runner.runLive` with a root agent on a [CascadeLive] using [reasoner] and [tools],
   * executes [steps], then ends the run and waits for it to finish.
   */
  private suspend fun runLiveWith(
    reasoner: Model,
    tools: List<BaseTool>,
    live: LiveRunConfig = LiveRunConfig(),
    sessionService: InMemorySessionService = InMemorySessionService(),
    subAgents: List<BaseAgent> = emptyList(),
    steps: suspend LiveRun.() -> Unit,
  ) = coroutineScope {
    val model = ConnectionCapturingModel(CascadeLive(reasoner, FakeStt(), FakeTts()))
    val agent = LlmAgent(name = "root_agent", model = model, tools = tools, subAgents = subAgents)
    val runner = InMemoryRunner(agent = agent, appName = APP, sessionService = sessionService)
    val queue = LiveRequestQueue()
    val events = Channel<Event>(Channel.UNLIMITED)
    val run = launch {
      try {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI, live = live))
          .collect { events.send(it) }
      } finally {
        events.close()
      }
    }
    LiveRun(model, queue, events).steps()
    queue.close()
    withTimeout(TIMEOUT) { run.join() }
  }

  private fun Content.responseNames(): List<String> = parts.mapNotNull { it.functionResponse?.name }

  @Test
  fun functionResponseWithAnEmptyId_answersTheDueCall() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      // An empty id is treated as absent, so the response matches the call by name.
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse(id = ""))))
      connection.settle()
      val requestsAfterTheResponse = reasoner.requests.size
      connection.closeSession()

      assertThat(requestsAfterTheResponse).isEqualTo(2)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "call:get_weather", "response:get_weather")
        .inOrder()
    }

  @Test
  fun userTurnWhileACallToAnUnknownToolIsPending_isAnsweredRightAway() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      // The request names no tools, so nothing says the call gets a response.
      val connection = connect(reasoner)

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendRealtime(audio(FOLLOW_UP))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "call:get_weather", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun heldUserTurn_joinsTheConversationOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(call("get_weather", emptyMap())),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(user(FOLLOW_UP))
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.last().replayed().count { it == "user:$FOLLOW_UP" }).isEqualTo(1)
    }

  @Test
  fun userTurnWhileTheAgentAnswers_followsTheAnswer() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText("Sure."))))
      val tts = HeldTts()
      val connection = connect(reasoner, tts = tts)

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(user(FOLLOW_UP))
      tts.release.complete(Unit)
      connection.awaitTurn()
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:$ANSWER", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun functionResponseWhileTheAgentAnswers_followsTheAnswer() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("start_job", emptyMap())),
            listOf(modelText(ANSWER)),
            listOf(modelText("Done.")),
          )
        )
      val tts = HeldTts()
      val longRunning = DummyTool(name = "start_job", isLongRunning = true)
      val connection =
        connect(reasoner, tts = tts, request = LlmRequest(toolsDict = listOf(longRunning)))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(user(FOLLOW_UP))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(Content(role = Role.USER, parts = listOf(jobResponse())))
      tts.release.complete(Unit)
      connection.awaitTurn()
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:start_job",
          "user:$FOLLOW_UP",
          "model:$ANSWER",
          "response:start_job",
        )
        .inOrder()
    }

  @Test
  fun userTurnDuringATurnEndingInACall_followsTheResponse() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(
              modelText("Let me check. ", partial = true),
              textAndCall("Let me check. ", "get_weather", mapOf("city" to "Tokyo")),
            ),
            listOf(modelText(ANSWER)),
          )
        )
      val tts = HeldTts()
      val connection =
        connect(reasoner, tts = tts, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      withTimeout(5.seconds) { tts.speaking.await() }
      connection.sendContent(user(FOLLOW_UP))
      tts.release.complete(Unit)
      connection.awaitTurn()
      connection.settle()
      val requestsBeforeTheResponse = reasoner.requests.size
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheResponse).isEqualTo(1)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "model:Let me check. ",
          "call:get_weather",
          "response:get_weather",
          "user:$FOLLOW_UP",
        )
        .inOrder()
    }

  @Test
  fun otherFunctionResponseWhileACallAwaitsItsResponse_followsTheResponse() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(jobResponse())))
      connection.settle()
      val requestsBeforeTheResponse = reasoner.requests.size
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheResponse).isEqualTo(1)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "response:get_weather",
          "response:start_job",
        )
        .inOrder()
    }

  @Test
  fun parallelCalls_startTheNextTurnOnlyOnceEveryResponseArrived() =
    runBlocking<Unit> {
      val calls =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(functionCall = FunctionCall(id = "fc-1", name = "get_weather")),
                  Part(functionCall = FunctionCall(id = "fc-2", name = "get_weather")),
                  Part(functionCall = FunctionCall(id = "fc-3", name = "get_time")),
                ),
            )
        )
      val reasoner = ScriptedReasoner(listOf(listOf(calls), listOf(modelText(ANSWER))))
      val tools = listOf(weatherTool(), DummyTool(name = "get_time"))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = tools))
      val timeResponse = FunctionResponse(name = "get_time", response = mapOf("result" to "noon"))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      // Each response comes on its own; the two to one tool, without ids, each answer one call.
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.settle()
      val requestsBeforeTheLastResponse = reasoner.requests.size
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(Part(functionResponse = timeResponse)))
      )
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheLastResponse).isEqualTo(1)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "call:get_weather",
          "call:get_time",
          "response:get_weather",
          "response:get_weather",
          "response:get_time",
        )
        .inOrder()
      // The API takes a call turn's responses only together, in one turn.
      assertThat(reasoner.requests.last().contents.last().parts).hasSize(3)
    }

  @Test
  fun parallelCallsAnsweredInOneContent_startTheNextTurn() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "get_weather")), listOf(modelText(ANSWER)))
        )
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      // Calls kept in the turn by the live flow, such as those beside a handover, answer together.
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"), weatherResponse("fc-2")))
      )
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "call:get_weather",
          "response:get_weather",
          "response:get_weather",
        )
        .inOrder()
    }

  @Test
  fun parallelCallsMixingALongRunningOne_neverSendFewerResponsesThanCalls() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(parallelCalls("get_weather", "start_job")),
            listOf(modelText(ANSWER)),
            listOf(modelText("Done.")),
          )
        )
      val tools = listOf(weatherTool(), DummyTool(name = "start_job", isLongRunning = true))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = tools))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(jobResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(3)
      assertThat(reasoner.requests.flatMap { it.shortResponseTurns() }).isEmpty()
      // Split into one call per turn so the single response answers the preceding call.
      assertThat(reasoner.requests[1].contents.map { it.replayedParts() })
        .containsExactly(
          listOf("user:$UTTERANCE"),
          listOf("call:get_weather"),
          listOf("call:start_job"),
          listOf("response:get_weather"),
        )
        .inOrder()
      // The connection's own history keeps the call turn whole.
      assertThat(connection.conversation()[1].parts).hasSize(2)
    }

  @Test
  fun batchedAnswersWithARepeat_holdTheRepeatAfterTheCallTurnsAnswers() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "start_job")), listOf(modelText(ANSWER)))
        )
      val tools = listOf(weatherTool(), DummyTool(name = "start_job", isLongRunning = true))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = tools))
      val jobAnswer =
        Part(
          functionResponse =
            FunctionResponse(name = "start_job", response = mapOf("status" to "done"), id = "fc-2")
        )

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(jobAnswer, jobAnswer, weatherResponse("fc-1")))
      )
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
      val turns =
        reasoner.requests.last().contents.map { content ->
          content.parts.mapNotNull { part ->
            part.functionCall?.let { "call:${it.id}" }
              ?: part.functionResponse?.let { "response:${it.id}" }
          }
        }
      // Only the parts answering a due call join the call turn's answers; the repeat follows them.
      assertThat(turns.takeLast(3))
        .containsExactly(
          listOf("call:fc-1", "call:fc-2"),
          listOf("response:fc-2", "response:fc-1"),
          listOf("response:fc-2"),
        )
        .inOrder()
    }

  @Test
  fun repeatedAnswerToALongRunningCall_joinsItsCallTurnOnce() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("get_weather", "start_job")), listOf(modelText(ANSWER)))
        )
      val tools = listOf(weatherTool(), DummyTool(name = "start_job", isLongRunning = true))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = tools))
      val jobAnswer =
        Content(
          role = Role.USER,
          parts =
            listOf(
              Part(
                functionResponse =
                  FunctionResponse(
                    name = "start_job",
                    response = mapOf("status" to "done"),
                    id = "fc-2",
                  )
              )
            ),
        )

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(jobAnswer)
      connection.sendContent(jobAnswer)
      connection.settle()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(2)
      val turns =
        reasoner.requests.last().contents.map { content ->
          content.parts.mapNotNull { part ->
            part.functionCall?.let { "call:${it.id}" }
              ?: part.functionResponse?.let { "response:${it.id}" }
          }
        }
      // The first answer joins the call turn's answers; the repeated one follows them.
      assertThat(turns.takeLast(3))
        .containsExactly(
          listOf("call:fc-1", "call:fc-2"),
          listOf("response:fc-2", "response:fc-1"),
          listOf("response:fc-2"),
        )
        .inOrder()
    }

  @Test
  fun longRunningAnswerFromACallTurnWithNoAwaitedCall_joinsNoLaterCallTurn() =
    runBlocking<Unit> {
      fun callTurn(id: String, name: String) =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts = listOf(Part(functionCall = FunctionCall(id = id, name = name))),
            )
        )
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(callTurn("fc-1", "start_job")),
            listOf(callTurn("fc-2", "get_weather")),
            listOf(modelText(ANSWER)),
          )
        )
      val tools = listOf(weatherTool(), DummyTool(name = "start_job", isLongRunning = true))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = tools))
      val lateJobAnswer =
        FunctionResponse(name = "start_job", response = mapOf("status" to "done"), id = "fc-1")

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(user(FOLLOW_UP))
      connection.awaitTurn()
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(Part(functionResponse = lateJobAnswer)))
      )
      connection.settle()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-2"))))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(3)
      val turns =
        reasoner.requests.last().contents.map { content ->
          content.parts.mapNotNull { part ->
            part.functionCall?.let { "call:${it.id}" }
              ?: part.functionResponse?.let { "response:${it.id}" }
          }
        }
      // Call turns without awaited calls track no IDs; the late answer won't join later turns.
      assertThat(turns.takeLast(3))
        .containsExactly(listOf("call:fc-2"), listOf("response:fc-2"), listOf("response:fc-1"))
        .inOrder()
    }

  @Test
  fun longRunningAnswerAfterItsCallTurnResumed_joinsNoLaterCallTurn() =
    runBlocking<Unit> {
      val nextCall =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts = listOf(Part(functionCall = FunctionCall(id = "fc-3", name = "get_weather"))),
            )
        )
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(parallelCalls("get_weather", "start_job")),
            listOf(nextCall),
            listOf(modelText(ANSWER)),
          )
        )
      val tools = listOf(weatherTool(), DummyTool(name = "start_job", isLongRunning = true))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = tools))
      val lateJobAnswer =
        FunctionResponse(name = "start_job", response = mapOf("status" to "done"), id = "fc-2")

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))))
      connection.awaitTurn()
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(Part(functionResponse = lateJobAnswer)))
      )
      connection.settle()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-3"))))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(3)
      assertThat(
          reasoner.requests.last().contents.map { content ->
            content.parts.mapNotNull { part ->
              part.functionCall?.let { "call:${it.id}" }
                ?: part.functionResponse?.let { "response:${it.id}" }
            }
          }
        )
        .containsExactly(
          emptyList<String>(),
          listOf("call:fc-1"),
          listOf("call:fc-2"),
          listOf("response:fc-1"),
          listOf("call:fc-3"),
          listOf("response:fc-3"),
          listOf("response:fc-2"),
        )
        .inOrder()
    }

  @Test
  fun splitCallTurn_putsThoughtsAndTextInOneTurnAheadOfTheSignedCalls() =
    runBlocking<Unit> {
      val thought = Part(text = "Plan.", thought = true)
      val text = Part(text = "Checking.")
      val (unsigned, second) = checkNotNull(parallelCalls("get_weather", "start_job").content).parts
      // Matches Gemini 3 responses: the signature is on the first call, not on the thought.
      val first = unsigned.copy(thoughtSignature = byteArrayOf(1, 2))

      val replayed = replayedCallTurn(listOf(thought, text, first, second))

      assertThat(replayed)
        .containsExactly(
          Content(role = Role.MODEL, parts = listOf(thought, text)),
          Content(role = Role.MODEL, parts = listOf(first)),
          Content(role = Role.MODEL, parts = listOf(second)),
        )
        .inOrder()
    }

  @Test
  fun splitCallTurn_movesTrailingTextAheadOfTheCalls() =
    runBlocking<Unit> {
      val text = Part(text = "Checking.")
      val (first, second) = checkNotNull(parallelCalls("get_weather", "start_job").content).parts

      val replayed = replayedCallTurn(listOf(first, second, text))

      assertThat(replayed)
        .containsExactly(
          Content(role = Role.MODEL, parts = listOf(text)),
          Content(role = Role.MODEL, parts = listOf(first)),
          Content(role = Role.MODEL, parts = listOf(second)),
        )
        .inOrder()
    }

  /**
   * Replays a history whose model turn has [callTurnParts] with only its first call answered, and
   * returns the model turns the reasoner receives.
   */
  private suspend fun replayedCallTurn(callTurnParts: List<Part>): List<Content> {
    val history =
      listOf(
        user(UTTERANCE),
        Content(role = Role.MODEL, parts = callTurnParts),
        Content(role = Role.USER, parts = listOf(weatherResponse("fc-1"))),
      )
    val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
    val tools = listOf(weatherTool(), DummyTool(name = "start_job", isLongRunning = true))
    val connection = connect(reasoner, request = LlmRequest(contents = history, toolsDict = tools))

    connection.sendContent(user(FOLLOW_UP))
    connection.awaitTurn()
    connection.closeSession()

    val contents = reasoner.requests.single().contents
    assertThat(contents.first()).isEqualTo(user(UTTERANCE))
    assertThat(contents.last()).isEqualTo(user(FOLLOW_UP))
    return contents.filter { it.role == Role.MODEL }
  }

  @Test
  fun lateResponseToAnEarlierCall_answersNoNewerCallToTheSameTool() =
    runBlocking<Unit> {
      fun weatherCall(id: String) =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts = listOf(Part(functionCall = FunctionCall(id = id, name = "get_weather"))),
            )
        )
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(weatherCall("fc-paris")),
            listOf(weatherCall("fc-london")),
            listOf(modelText(ANSWER)),
          )
        )
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      connection.awaitTurn()
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-paris"))))
      connection.awaitTurn()
      // Another response to the first call, such as a streaming tool update.
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse("fc-paris"))))
      connection.settle()
      val requestsBeforeTheAnswer = reasoner.requests.size
      connection.sendContent(
        Content(role = Role.USER, parts = listOf(weatherResponse("fc-london")))
      )
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheAnswer).isEqualTo(2)
      assertThat(
          reasoner.requests.last().contents.map { content ->
            content.parts.mapNotNull { part ->
              part.functionCall?.let { "call:${it.id}" }
                ?: part.functionResponse?.let { "response:${it.id}" }
            }
          }
        )
        .containsExactly(
          emptyList<String>(),
          listOf("call:fc-paris"),
          listOf("response:fc-paris"),
          listOf("call:fc-london"),
          listOf("response:fc-london"),
          listOf("response:fc-paris"),
        )
        .inOrder()
    }

  @Test
  fun lateResponseToAnEarlierCallWithoutAnId_answersNoNewerCall() =
    runBlocking<Unit> {
      // A reasoner that leaves call ids unset; the connection gives each call its own.
      val call =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts = listOf(Part(functionCall = FunctionCall(name = "get_weather"))),
            )
        )
      val reasoner = ScriptedReasoner(listOf(listOf(call), listOf(call), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))
      fun answer(id: String) = Content(role = Role.USER, parts = listOf(weatherResponse(id)))

      connection.sendContent(user(UTTERANCE))
      val first = connection.drainTurn().callId()
      connection.sendContent(answer(first))
      val second = connection.drainTurn().callId()
      connection.sendContent(answer(first))
      connection.settle()
      val requestsBeforeTheAnswer = reasoner.requests.size
      connection.sendContent(answer(second))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(first).startsWith(FunctionCall.ADK_FUNCTION_CALL_ID_PREFIX)
      assertThat(second).isNotEqualTo(first)
      assertThat(requestsBeforeTheAnswer).isEqualTo(2)
    }

  @Test
  fun inputJustAfterATurnStarts_isAnsweredByThatTurnAlone() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText("Sure."))))
      val connection = connect(reasoner)

      connection.sendContent(user(UTTERANCE))
      // Lets the turn take its signal, so the next input lands before the turn reads the history.
      yield()
      connection.sendContent(user(FOLLOW_UP))
      connection.awaitTurn()
      connection.settle()
      connection.closeSession()

      assertThat(reasoner.requests).hasSize(1)
      assertThat(reasoner.requests.single().replayed())
        .containsExactly("user:$UTTERANCE", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun inputJustAfterATurnStarts_startsNoTurnBeforeADueResponse() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(ANSWER))))
      val connection = connect(reasoner, request = LlmRequest(toolsDict = listOf(weatherTool())))

      connection.sendContent(user(UTTERANCE))
      yield()
      connection.sendContent(user(FOLLOW_UP))
      connection.awaitTurn()
      connection.settle()
      val requestsBeforeTheResponse = reasoner.requests.size
      connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse())))
      connection.awaitTurn()
      connection.closeSession()

      assertThat(requestsBeforeTheResponse).isEqualTo(1)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "user:$FOLLOW_UP",
          "call:get_weather",
          "response:get_weather",
        )
        .inOrder()
    }

  @Test
  fun sendContextUpdate_isUnsupported() =
    runBlocking<Unit> {
      val connection = connect(ScriptedReasoner())

      // ADK Python ignores it; throwing makes PrewarmingLiveModel open new connections instead.
      assertFailsWith<UnsupportedOperationException> {
        connection.sendContextUpdate(tools = emptyList())
      }
      connection.closeSession()
    }

  @Test
  fun videoFrames_areDroppedNotSentToStt() =
    runBlocking<Unit> {
      val stt = FakeStt()
      val reasoner =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText("Also sunny."))))
      val frame = Blob(mimeType = "image/jpeg", data = byteArrayOf(-1, -40))

      val unused =
        runCascade(
          reasoner,
          stt,
          FakeTts(),
          utterances = listOf(UTTERANCE, FOLLOW_UP),
          send = { text ->
            sendRealtime(RealtimeInput.Video(frame))
            // An audio arm carrying a non-audio blob is dropped too.
            sendRealtime(RealtimeInput.Audio(frame))
            sendRealtime(audio(text))
          },
        )

      assertThat(stt.heard).containsExactly(UTTERANCE, FOLLOW_UP).inOrder()
      assertThat(stt.sessions).isEqualTo(1)
      assertThat(reasoner.requests).hasSize(2)
    }

  @Test
  fun segmentEnds_endTheSttSessionAndOpenANewOneOnlyForAudio() =
    runBlocking<Unit> {
      val stt = FakeStt()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(modelText(ANSWER)),
            listOf(modelText("Also sunny.")),
            listOf(modelText("Rain.")),
          )
        )
      // The first ends a segment with no audio, which opens no session.
      val segmentEnds =
        ArrayDeque(
          listOf(RealtimeInput.ActivityEnd, RealtimeInput.ActivityEnd, RealtimeInput.AudioStreamEnd)
        )

      val unused =
        runCascade(
          reasoner,
          stt,
          FakeTts(),
          utterances = listOf(UTTERANCE, FOLLOW_UP, "and Friday"),
          send = { text ->
            sendRealtime(segmentEnds.removeFirst())
            sendRealtime(audio(text))
          },
        )

      assertThat(stt.heard).containsExactly(UTTERANCE, FOLLOW_UP, "and Friday").inOrder()
      assertThat(stt.sessions).isEqualTo(3)
    }

  @Test
  fun speechOnsetWhileIdle_isNotABargeIn() =
    runBlocking<Unit> {
      val run =
        runCascade(
          ScriptedReasoner(listOf(listOf(modelText(ANSWER)))),
          FakeStt(),
          FakeTts(),
          send = { text ->
            sendRealtime(RealtimeInput.ActivityStart)
            sendRealtime(audio(text))
          },
        )

      assertThat(run.events.filter { it.interrupted }).isEmpty()
      assertThat(run.events.last().turnComplete).isTrue()
    }

  @Test
  fun reasonerThrowingAnError_closesTheConnectionWithIt() =
    runBlocking<Unit> {
      val failing =
        object : Model {
          override val name = "failing"

          override fun generateContent(request: LlmRequest, stream: Boolean) =
            flow<LlmResponse> { throw NotImplementedError("not wired") }
        }
      val connection = connect(failing)

      connection.sendContent(user(UTTERANCE))

      val error =
        assertFailsWith<NotImplementedError> {
          withTimeout(5.seconds) { connection.receive().toList() }
        }
      assertThat(error).hasMessageThat().isEqualTo("not wired")
      connection.closeSession()
    }

  @Test
  fun noTts_answersWithAStoredOutputTranscriptionAndNoAudio() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(fragments("Sunny ", ANSWER)))

      val run = runCascade(reasoner, FakeStt(), tts = null)

      assertThat(run.events.audioParts()).isEmpty()
      assertThat(run.events.outputTranscriptions())
        .containsExactly(
          Triple("Sunny ", false, true),
          Triple("and 70.", false, true),
          Triple(ANSWER, true, false),
        )
        .inOrder()
      assertThat(run.session.events.mapNotNull { it.outputTranscription?.text })
        .containsExactly(ANSWER)
      assertThat(run.session.events.filter { it.content.hasMedia() }).isEmpty()
      assertThat(run.events.last().turnComplete).isTrue()
    }

  @Test
  fun noTts_speechDuringAThinkingTurn_isAnsweredByTheNextTurnWithoutAnInterruption() =
    runBlocking<Unit> {
      val run = speakWhileThinking(tts = null, clientOnset = false, turns = 2)

      assertThat(run.events.filter { it.interrupted }).isEmpty()
      assertThat(run.requests).hasSize(2)
      assertThat(run.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:$ANSWER", "user:$FOLLOW_UP", "user:$AND_FRIDAY")
        .inOrder()
      // Speech finished during a reply is stored after the reply, in the order the reasoner reads.
      assertThat(run.session.stored())
        .containsExactly(
          "in:$UTTERANCE",
          "out:$ANSWER",
          "in:$FOLLOW_UP",
          "in:$AND_FRIDAY",
          "out:$SECOND_ANSWER",
        )
        .inOrder()
    }

  @Test
  fun noTts_clientActivityStartDuringAThinkingTurn_doesNotInterruptIt() =
    runBlocking<Unit> {
      val run = speakWhileThinking(tts = null, clientOnset = true, turns = 2)

      assertThat(run.events.filter { it.interrupted }).isEmpty()
      assertThat(run.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:$ANSWER", "user:$FOLLOW_UP", "user:$AND_FRIDAY")
        .inOrder()
      assertThat(run.session.stored())
        .containsExactly(
          "in:$UTTERANCE",
          "out:$ANSWER",
          "in:$FOLLOW_UP",
          "in:$AND_FRIDAY",
          "out:$SECOND_ANSWER",
        )
        .inOrder()
    }

  @Test
  fun withTts_speechDuringAThinkingTurn_interruptsIt() =
    runBlocking<Unit> {
      val run = speakWhileThinking(tts = FakeTts(), clientOnset = false, turns = 1)

      assertThat(run.events.any { it.interrupted }).isTrue()
      // The interrupted turn recorded nothing, so the follow-ups come right after the question.
      assertThat(run.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "user:$FOLLOW_UP", "user:$AND_FRIDAY")
        .inOrder()
    }

  @Test
  fun noTts_speechDuringATurnEndingInACall_followsTheResponse() =
    runBlocking<Unit> {
      val run =
        speakWhileThinking(
          tts = null,
          clientOnset = false,
          turns = 1,
          firstTurn = listOf(call("get_weather", emptyMap())),
          tools = listOf(weatherTool()),
        )

      assertThat(run.events.filter { it.interrupted }).isEmpty()
      assertThat(run.requests).hasSize(2)
      assertThat(run.requests.last().replayed())
        .containsExactly(
          "user:$UTTERANCE",
          "call:get_weather",
          "response:get_weather",
          "user:$FOLLOW_UP",
          "user:$AND_FRIDAY",
        )
        .inOrder()
      assertThat(run.session.stored())
        .containsExactly(
          "in:$UTTERANCE",
          "call:get_weather",
          "response:get_weather",
          "in:$FOLLOW_UP",
          "in:$AND_FRIDAY",
          "out:$SECOND_ANSWER",
        )
        .inOrder()
    }

  /** Result of [speakWhileThinking]: the run and every request the reasoner received. */
  private class ThinkingRun(
    val events: List<Event>,
    val session: Session,
    val requests: List<LlmRequest>,
  )

  /**
   * Runs `Runner.runLive` and says [FOLLOW_UP] and [AND_FRIDAY] while the reasoner's first turn
   * (scripted as [firstTurn]) is held before answering. Each utterance begins with speech onset
   * from the STT, or from the client when [clientOnset] is true. Returns after [turns]
   * turn-completes.
   */
  private suspend fun speakWhileThinking(
    tts: TextToSpeech?,
    clientOnset: Boolean,
    turns: Int,
    firstTurn: List<LlmResponse> = listOf(modelText(ANSWER)),
    tools: List<BaseTool> = emptyList(),
  ): ThinkingRun = coroutineScope {
    val thinking = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val reasoner = ScriptedReasoner(listOf(firstTurn, listOf(modelText(SECOND_ANSWER))))
    val heldReasoner =
      object : Model by reasoner {
        override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
          if (reasoner.requests.isEmpty()) {
            thinking.complete(Unit)
            release.await()
          }
          emitAll(reasoner.generateContent(request, stream))
        }
      }
    val lastHeard = CompletableDeferred<Unit>()
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          val text = chunk.blob.data!!.decodeToString()
          if (!clientOnset) emit(SttEvent.SpeechStarted)
          emit(SttEvent.Transcript(text, partial = false))
          if (text == AND_FRIDAY) lastHeard.complete(Unit)
        }
      }
    }
    val model = ConnectionCapturingModel(CascadeLive(heldReasoner, stt, tts))
    val queue = LiveRequestQueue()
    queue.sendRealtime(audio(UTTERANCE))
    launch {
      withTimeout(TIMEOUT) { thinking.await() }
      for (text in listOf(FOLLOW_UP, AND_FRIDAY)) {
        if (clientOnset) queue.sendRealtime(RealtimeInput.ActivityStart)
        queue.sendRealtime(audio(text))
      }
      withTimeout(TIMEOUT) { lastHeard.await() }
      model.connection.settle()
      release.complete(Unit)
    }
    var completed = 0
    val run =
      runCascadeLive(model, queue, tools, audioConfig()) { event ->
        !(event.turnComplete && ++completed == turns)
      }
    ThinkingRun(run.events, run.session, reasoner.requests.toList())
  }

  @Test
  fun noTts_speechDuringATextReply_isStoredAfterItSoALaterHistoryKeepsTheTurnsApart() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          listOf(modelText(ANSWER)),
          laterTurns = listOf(listOf(call("transfer_to_agent", mapOf("agent_name" to "child")))),
        )

      assertThat(run.session.stored().take(3))
        .containsExactly("in:$UTTERANCE", "out:$ANSWER", "in:$FOLLOW_UP")
        .inOrder()
      // Each turn remains a separate content, without merging user or model turns.
      assertThat(run.childRequests.single().replayed().take(4))
        .containsExactly(
          "user:$UTTERANCE",
          "user:For context:",
          "user:[root_agent] said: $ANSWER",
          "user:$FOLLOW_UP",
        )
        .inOrder()
    }

  @Test
  fun noTts_twoUtterancesDuringATurnEndingInACallbackTransfer_bothReachTheSubAgent() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          listOf(modelText(TRANSFERRING)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          followUps = listOf(FOLLOW_UP, AND_FRIDAY),
        )

      assertThat(run.session.stored())
        .containsExactly("in:$UTTERANCE", "in:$FOLLOW_UP", "in:$AND_FRIDAY", "out:$ANSWER")
        .inOrder()
      assertThat(run.childRequests.single().replayed().single())
        .isEqualTo("user:$UTTERANCE$FOLLOW_UP$AND_FRIDAY")
    }

  @Test
  fun noTts_speechDuringATurnEndingInALongRunningCall_isStoredAfterTheCall() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          listOf(call("start_job", emptyMap())),
          laterTurns = listOf(listOf(modelText(SECOND_ANSWER))),
          tools = listOf(DummyTool(name = "start_job", isLongRunning = true)),
          until = { it.outputTranscription?.text == SECOND_ANSWER && !it.partial },
        )

      assertThat(run.session.stored())
        .containsAtLeast("in:$UTTERANCE", "call:start_job", "in:$FOLLOW_UP", "out:$SECOND_ANSWER")
        .inOrder()
    }

  @Test
  fun noTts_speechDuringATurnThatTheCallerCloses_isStored() =
    runBlocking<Unit> {
      val run = speakWhileRootThinks(firstTurn = null)

      assertThat(run.session.stored()).containsExactly("in:$UTTERANCE", "in:$FOLLOW_UP").inOrder()
      assertThat(run.childRequests).isEmpty()
    }

  @Test
  fun noTts_speechDuringAFailingTurn_isStoredBeforeTheError() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          firstTurn = emptyList(),
          failure = IllegalStateException("model unavailable"),
          until = { it.errorCode != null },
        )

      assertThat(run.session.stored()).containsExactly("in:$UTTERANCE", "in:$FOLLOW_UP").inOrder()
      assertThat(run.events.indexOfFirst { it.errorCode == "CASCADE_TURN_FAILED" })
        .isGreaterThan(run.events.indexOfFirst { it.inputTranscription?.text == FOLLOW_UP })
    }

  @Test
  fun noTts_heldSpeechThenAPartialOnlySegment_isStoredBeforeABackgroundTransfer() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val release = CompletableDeferred<Unit>()
      val partialsQueued = CompletableDeferred<Unit>()
      val reasoner = ScriptedReasoner(listOf(listOf(call("route", emptyMap()))))
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, partialsStt(partialsQueued), tts = null),
          tools =
            listOf(
              backgroundTool("route", transferTo = "child") {
                release.await()
                ANSWER
              }
            ),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(UTTERANCE))
      var sentFollowUp = false
      coroutineScope {
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
              if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
                sentFollowUp = true
                // Held while the background call is due, followed by a segment with only partials.
                queue.sendRealtime(audio(FOLLOW_UP))
                queue.sendRealtime(RealtimeInput.ActivityEnd)
                queue.sendRealtime(audio(PARTIALS))
                launch {
                  partialsQueued.await()
                  queue.sendRealtime(RealtimeInput.ActivityEnd)
                  release.complete(Unit)
                }
              }
              event.author == "child" && event.turnComplete
            }
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).contains("in:$FOLLOW_UP")
      assertThat(stored.indexOf("in:$FOLLOW_UP")).isLessThan(stored.indexOf("out:$ANSWER"))
      assertThat(childReasoner.requests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_heldSpeechDuringALongTurn_isStoredAtOnceWhenABackgroundTransferArrives() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val release = CompletableDeferred<Unit>()
      val secondTurnStarted = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(listOf(call("route", emptyMap())), listOf(modelText(SECOND_ANSWER)))
        )
      // The second turn outlasts the speech wait bound, so only a release that ignores it counts.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (scripted.requests.isNotEmpty()) {
              secondTurnStarted.complete(Unit)
              awaitCancellation()
            }
            emitAll(scripted.generateContent(request, stream))
          }
        }
      val route =
        object : BaseTool("route", "A tool.", isLongRunning = true) {
          override val behavior = Behavior.NON_BLOCKING

          override fun declaration() = FunctionDeclaration(name, description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            context.actions.transferToAgent = "child"
            release.await()
            return ANSWER
          }
        }
      val stt = FakeStt()
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, tts = null),
          tools = listOf(route),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(UTTERANCE))
      var sentFollowUp = false
      var released: TimeSource.Monotonic.ValueTimeMark? = null
      var handedOverAfter: Duration? = null
      coroutineScope {
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
              if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
                sentFollowUp = true
                queue.sendRealtime(audio(FOLLOW_UP))
                launch {
                  secondTurnStarted.await()
                  queue.sendRealtime(audio(AND_FRIDAY))
                  waitUntil { AND_FRIDAY in stt.heard }
                  released = TimeSource.Monotonic.markNow()
                  release.complete(Unit)
                }
              }
              // The child's first event, not the tool's transfer event, marks the handover.
              if (event.author == "child" && handedOverAfter == null) {
                handedOverAfter = released!!.elapsedNow()
              }
              event.author == "child" && event.turnComplete
            }
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).containsAtLeast("in:$FOLLOW_UP", "in:$AND_FRIDAY")
      assertThat(childReasoner.requests.single().replayed()).contains("user:$AND_FRIDAY")
      assertThat(handedOverAfter!!).isLessThan(SPEECH_WAIT_TIMEOUT - 1.seconds)
    }

  @Test
  fun noTts_heldSpeechThenAPartialOnlySegment_isStoredBeforeATransferCall() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          listOf(call("transfer_to_agent", mapOf("agent_name" to "child"))),
          followUps = listOf(FOLLOW_UP, PARTIAL_ONLY),
        )

      assertThat(run.session.stored())
        .containsExactly(
          "in:$UTTERANCE",
          "call:transfer_to_agent",
          "response:transfer_to_agent",
          "in:$FOLLOW_UP",
          "out:$ANSWER",
        )
        .inOrder()
      assertThat(run.childRequests.single().replayed().last()).isEqualTo("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_heldSpeechThenAPartialOnlySegment_isStoredBeforeACallbackTransfer() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          listOf(modelText(TRANSFERRING)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          followUps = listOf(FOLLOW_UP, PARTIAL_ONLY),
        )

      assertThat(run.session.stored())
        .containsExactly("in:$UTTERANCE", "in:$FOLLOW_UP", "out:$ANSWER")
        .inOrder()
      // With no reply stored between them, the sub-agent's history merges the two user turns.
      assertThat(run.childRequests.single().replayed().single())
        .isEqualTo("user:$UTTERANCE$FOLLOW_UP")
    }

  @Test
  fun noTts_heldSpeechThenAPartialOnlySegment_isStoredBeforeABlockedTurnRestarts() =
    runBlocking<Unit> {
      val run =
        speakWhileRootThinks(
          listOf(modelText(BAD_WORDS)),
          laterTurns = listOf(listOf(modelText(ANSWER)), listOf(modelText(ANSWER))),
          afterModelCallbacks = listOf(blockBadWords()),
          followUps = listOf(FOLLOW_UP, PARTIAL_ONLY),
          until = {
            it.outputTranscription?.text == ANSWER && it.outputTranscription.finished == true
          },
        )

      assertThat(run.session.stored())
        .containsExactly("in:$UTTERANCE", "out:$BLOCKED", "in:$FOLLOW_UP", "out:$ANSWER")
        .inOrder()
      assertThat(run.rootRequests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:$BLOCKED", "user:$FOLLOW_UP")
        .inOrder()
    }

  @Test
  fun noTts_heldSpeechWhileABackgroundCallStaysDue_isStoredBeforeAParallelTransfer() =
    runBlocking<Unit> {
      val slowStarted = CompletableDeferred<Unit>()
      val releaseRoute = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(parallelCalls("slow_bg", "route")), listOf(modelText(HOLD_ON)))
        )
      val heard = CompletableDeferred<Unit>()
      // Partials come first, so the live flow sees speech in progress until the held final ends it.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect {
            val text = it.blob.data!!.decodeToString()
            emit(SttEvent.Transcript("and", partial = true))
            emit(SttEvent.Transcript(text, partial = false))
            if (text == FOLLOW_UP) heard.complete(Unit)
          }
        }
      }
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, tts = null),
          tools =
            listOf(
              backgroundTool("slow_bg") {
                slowStarted.complete(Unit)
                awaitCancellation()
              },
              backgroundTool("route", transferTo = "child") { releaseRoute.await() },
            ),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(UTTERANCE))
      var released: TimeSource.Monotonic.ValueTimeMark? = null
      var handedOverAfter: Duration? = null
      coroutineScope {
        launch {
          withTimeout(TIMEOUT) { slowStarted.await() }
          // Held while both calls are due; `slow_bg` stays due past the speech wait bound.
          queue.sendRealtime(audio(FOLLOW_UP))
          withTimeout(TIMEOUT) { heard.await() }
          released = TimeSource.Monotonic.markNow()
          releaseRoute.complete(Unit)
        }
        val config = audioConfig().copy(live = LiveRunConfig(toolFinishTimeout = 100.milliseconds))
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, config).firstOrNull {
              if (it.author == "child" && handedOverAfter == null) {
                handedOverAfter = released!!.elapsedNow()
              }
              it.author == "child" && it.turnComplete
            }
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).contains("in:$FOLLOW_UP")
      assertThat(childReasoner.requests.single().replayed()).contains("user:$FOLLOW_UP")
      // The held final ends the speech, so the handover does not wait for the bound.
      assertThat(handedOverAfter!!).isLessThan(SPEECH_WAIT_TIMEOUT - 1.seconds)
    }

  @Test
  fun noTts_heldSpeechWhenATypedTurnReleasesATransferCall_isStoredBeforeTheTransfer() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      // The user types just before the transfer's answer is written, which ends the speech wait.
      val typeBeforeAnswer = BeforeToolCallback { _, tool, args ->
        if (tool.name == "transfer_to_agent") queue.sendContent(user(TRANSFER_ME))
        CallbackChoice.Continue(args)
      }

      val run =
        speakWhileRootThinks(
          listOf(call("transfer_to_agent", mapOf("agent_name" to "child"))),
          laterTurns = listOf(listOf(modelText(HOLD_ON))),
          beforeToolCallbacks = listOf(typeBeforeAnswer),
          queue = queue,
        )

      assertThat(run.session.stored()).contains("in:$FOLLOW_UP")
      assertThat(run.childRequests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_heldSpeechAfterPartials_doesNotMakeATransferCallWaitForTheBound() =
    runBlocking<Unit> {
      val started = TimeSource.Monotonic.markNow()

      val run =
        speakWhileRootThinks(
          listOf(call("transfer_to_agent", mapOf("agent_name" to "child"))),
          followUps = listOf(PARTIAL_THEN_FINAL),
        )

      assertThat(run.session.stored()).contains("in:$FOLLOW_UP")
      assertThat(run.childRequests.single().replayed().last()).isEqualTo("user:$FOLLOW_UP")
      // The held final ends the speech the partials started, so the handover does not need to wait.
      assertThat(started.elapsedNow()).isLessThan(SPEECH_WAIT_TIMEOUT - 1.seconds)
    }

  @Test
  fun noTts_heldSpeechReleasedWhileABackgroundTransferIsEmitted_reachesTheSubAgent() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val releaseRoute = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("route", emptyMap())), listOf(modelText(SECOND_ANSWER)))
        )
      val stt = FakeStt()
      val model = ConnectionCapturingModel(CascadeLive(reasoner, stt, tts = null))
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools = listOf(backgroundTool("route", transferTo = "child") { releaseRoute.await() }),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(UTTERANCE))
      var sentFollowUp = false
      coroutineScope {
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
              if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
                sentFollowUp = true
                queue.sendRealtime(audio(FOLLOW_UP))
                launch {
                  waitUntil { FOLLOW_UP in stt.heard }
                  releaseRoute.complete(Unit)
                }
              }
              event.author == "child" && event.turnComplete
            }
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).contains("in:$FOLLOW_UP")
      assertThat(childReasoner.requests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_speechDuringANonBlockingTransferTool_isAnsweredAndReachesTheSubAgent() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val releaseRoute = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("route", emptyMap())), listOf(modelText(SECOND_ANSWER)))
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, FakeStt(), tts = null),
          tools = listOf(nonBlockingTool("route", transferTo = "child") { releaseRoute.await() }),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(UTTERANCE))
      var sentFollowUp = false
      var requestsBeforeTheTransfer = 0
      withTimeout(TIMEOUT) {
        val unused =
          runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
            if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
              sentFollowUp = true
              queue.sendRealtime(audio(FOLLOW_UP))
            }
            // The root answers the speech while the tool runs; then the tool transfers.
            if (event.author == "root_agent" && event.outputTranscription?.text == SECOND_ANSWER) {
              requestsBeforeTheTransfer = reasoner.requests.size
              releaseRoute.complete(Unit)
            }
            event.author == "child" && event.turnComplete
          }
      }

      assertThat(requestsBeforeTheTransfer).isEqualTo(2)
      assertThat(reasoner.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "call:route", "user:$FOLLOW_UP")
        .inOrder()
      assertThat(childReasoner.requests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun nonBlockingTransferToolReturningWhileTheRootSpeaks_letsTheReplyFinishFirst() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val releaseRoute = CompletableDeferred<Unit>()

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          tts,
          releaseWhen = { tts.speaking.await() },
          onEvent = { event, _ -> if (event.isTransfer()) tts.release.complete(Unit) },
        )

      run.assertRootReplyPrecedesTheChild(SECOND_ANSWER)
      assertThat(run.events.filter { it.interrupted }).isEmpty()
    }

  @Test
  fun transferToolReturningWhileTheRootSpeaks_toAChildWithoutContents_keepsTheUsersRequest() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val releaseRoute = CompletableDeferred<Unit>()

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          tts,
          releaseWhen = { tts.speaking.await() },
          onEvent = { event, _ -> if (event.isTransfer()) tts.release.complete(Unit) },
          childIncludeContents = LlmAgent.IncludeContents.NONE,
        )

      run.assertRootReplyPrecedesTheChild(SECOND_ANSWER)
      // The turn the child answers still starts at the user's request, not the root's reply.
      val replayed = run.childRequests.single().replayed()
      assertThat(replayed.first()).isEqualTo("user:$FOLLOW_UP")
      assertThat(replayed.any { SECOND_ANSWER in it }).isTrue()
    }

  @Test
  fun longRunningTransferToolReturningWhileTheRootSpeaks_letsTheReplyFinishFirst() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val releaseRoute = CompletableDeferred<Unit>()
      val route =
        object : BaseTool("route", "A tool.", isLongRunning = true) {
          override fun declaration() = FunctionDeclaration(name, description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            context.actions.transferToAgent = "child"
            releaseRoute.await()
            // A long-running tool's Unit defers its answer, so return a result.
            return "routed"
          }
        }

      val run =
        transferWhileTheRootSpeaks(
          route,
          releaseRoute,
          tts,
          releaseWhen = { tts.speaking.await() },
          onEvent = { event, _ -> if (event.isTransfer()) tts.release.complete(Unit) },
        )

      run.assertRootReplyPrecedesTheChild(SECOND_ANSWER)
      assertThat(run.events.filter { it.interrupted }).isEmpty()
    }

  @Test
  fun transferAfterTheReplyFinishedButBeforeItsEndIsRead_keepsTheReply() =
    runBlocking<Unit> {
      val releaseRoute = CompletableDeferred<Unit>()
      val readerHeld = CompletableDeferred<Unit>()

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          FakeTts(),
          releaseWhen = { connection -> connection.awaitConversationEntry("model:$SECOND_ANSWER") },
          onEvent = { event, _ -> if (event.isTransfer()) readerHeld.complete(Unit) },
          afterModelCallbacks = listOf(holdReaderOnOutput(SECOND_ANSWER, readerHeld)),
        )

      run.assertRootReplyPrecedesTheChild(SECOND_ANSWER)
      assertThat(run.events.filter { it.interrupted }).isEmpty()
    }

  @Test
  fun transferAfterAReplyEndingInACallFinished_keepsTheWordsAndRunsNoCall() =
    runBlocking<Unit> {
      val releaseRoute = CompletableDeferred<Unit>()
      val readerHeld = CompletableDeferred<Unit>()
      var lookedUp = false

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          FakeTts(),
          releaseWhen = { connection -> connection.awaitConversationEntry("call:lookup") },
          onEvent = { event, _ -> if (event.isTransfer()) readerHeld.complete(Unit) },
          reply = callingReply(),
          tools = listOf(DummyTool(name = "lookup", declares = true) { _, _ -> lookedUp = true }),
          afterModelCallbacks = listOf(holdReaderOnOutput(LET_ME_CHECK, readerHeld)),
        )

      // The call awaits its answer, so the turn has no end; the next agent answers instead.
      run.assertRootReplyPrecedesTheChild(LET_ME_CHECK, endsTurn = false)
      assertThat(lookedUp).isFalse()
      assertThat(run.session.stored()).doesNotContain("call:lookup")
      // Stripping the call leaves no contentless event carrying its finish reason.
      val stray: (Event) -> Boolean = { it.author == "root_agent" && it.finishReason != null }
      assertThat(run.events.filter(stray)).isEmpty()
      assertThat(run.session.events.filter(stray)).isEmpty()
    }

  @Test
  fun transferWhileTheRootSpeaksAReplyEndingInACall_completesTheTurnWithoutTheCall() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val releaseRoute = CompletableDeferred<Unit>()
      var lookedUp = false

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          tts,
          releaseWhen = { tts.speaking.await() },
          onEvent = { event, _ -> if (event.isTransfer()) tts.release.complete(Unit) },
          reply = callingReply(),
          tools = listOf(DummyTool(name = "lookup", declares = true) { _, _ -> lookedUp = true }),
        )

      run.assertRootReplyPrecedesTheChild(LET_ME_CHECK)
      assertThat(run.events.filter { it.interrupted }).isEmpty()
      assertThat(lookedUp).isFalse()
      assertThat(run.session.stored()).doesNotContain("call:lookup")
    }

  @Test
  fun bargeInDuringTheReplyWait_reachesTheSessionAndTheSubAgent() =
    runBlocking<Unit> {
      val tts = HeldTts()
      val releaseRoute = CompletableDeferred<Unit>()
      val finishBargeIn = CompletableDeferred<Unit>()
      // Far past the reply's audio, so the barge-in finds all of it heard.
      val clock = FakeClock()
      // Only the onset comes at once; the final transcript comes a while after the reply is cut.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            if (text == BARGE_IN) {
              emit(SttEvent.SpeechStarted)
              finishBargeIn.await()
              delay(300.milliseconds)
              emit(SttEvent.Transcript(NEW_FINAL, partial = false))
            } else {
              emit(SttEvent.Transcript(text, partial = false))
            }
          }
        }
      }

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          tts,
          releaseWhen = { tts.speaking.await() },
          onEvent = { event, queue ->
            if (event.isTransfer()) {
              clock.value = 1.hours
              queue.sendRealtime(audio(BARGE_IN))
            }
            if (event.author == "root_agent" && event.interrupted) finishBargeIn.complete(Unit)
          },
          stt = stt,
          now = clock::now,
        )

      assertThat(run.session.stored())
        .containsAtLeast("response:route", "out:$SECOND_ANSWER", "in:$NEW_FINAL", "out:$ANSWER")
        .inOrder()
      assertThat(run.childRequests.single().replayed()).contains("user:$NEW_FINAL")
    }

  @Test
  fun noTts_outputQueuedBeforeABackgroundTransferIsRead_isKeptWithTheRestOfTheReply() =
    runBlocking<Unit> {
      val releaseRoute = CompletableDeferred<Unit>()
      val readerHeld = CompletableDeferred<Unit>()
      val secondWordQueued = CompletableDeferred<Unit>()
      // The reply's turn streams two words and finishes once the transfer reaches the caller.
      val reasoner =
        object : Model {
          override val name = "replying"
          var requests = 0

          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (requests++ == 0) {
              emit(call("route", emptyMap()))
              return@flow
            }
            emit(modelText("Rain ", partial = true))
            emit(modelText("on ", partial = true))
            secondWordQueued.complete(Unit)
            readerHeld.await()
            emit(modelText("both.", partial = true))
          }
        }

      val run =
        transferWhileTheRootSpeaks(
          nonBlockingTool("route", transferTo = "child") { releaseRoute.await() },
          releaseRoute,
          tts = null,
          releaseWhen = { secondWordQueued.await() },
          onEvent = { event, _ -> if (event.isTransfer()) readerHeld.complete(Unit) },
          reasoner = reasoner,
          afterModelCallbacks = listOf(holdReaderOnOutput("Rain ", readerHeld)),
        )

      // A turn that had streamed text is the reply, so the handover lets it finish.
      run.assertRootReplyPrecedesTheChild(SECOND_ANSWER)
      assertThat(run.events.filter { it.outputTranscription?.text == "on " }).isNotEmpty()
      assertThat(run.events.filter { it.interrupted }).isEmpty()
    }

  /** What [transferWhileTheRootSpeaks] showed the client, stored, and sent to the child's model. */
  private class SpokenReplyRun(
    val events: List<Event>,
    val session: Session,
    val childRequests: List<LlmRequest>,
  ) {
    /**
     * Asserts that the root's finished [reply], and its turn end when it [endsTurn], reached the
     * client before the child, and the session and the child's request after the route's answer.
     */
    fun assertRootReplyPrecedesTheChild(reply: String, endsTurn: Boolean = true) {
      val replyAt = events.indexOfFirst {
        it.author == "root_agent" &&
          it.outputTranscription?.finished == true &&
          it.outputTranscription.text == reply
      }
      val childAt = events.indexOfFirst { it.author == "child" }
      assertThat(replyAt).isAtLeast(0)
      assertThat(childAt).isGreaterThan(replyAt)
      if (endsTurn) {
        val turnEnds =
          events.subList(replyAt, childAt).filter { it.author == "root_agent" && it.turnComplete }
        assertThat(turnEnds).isNotEmpty()
      }
      assertThat(session.stored())
        .containsAtLeast("response:route", "out:$reply", "out:$ANSWER")
        .inOrder()
      assertThat(childRequests.single().replayed().any { reply in it }).isTrue()
    }
  }

  /** The root's reply to the follow-up: [LET_ME_CHECK], then a call to `lookup` that ends it. */
  private fun callingReply() =
    listOf(
      modelText(LET_ME_CHECK, partial = true),
      textAndCall(LET_ME_CHECK, "lookup", emptyMap())
        .copy(finishReason = FinishReason.STOP, usageMetadata = UsageMetadata(totalTokenCount = 7)),
    )

  /** An after-model callback that holds the live flow's reader on [output] until [release]. */
  private fun holdReaderOnOutput(output: String, release: CompletableDeferred<Unit>) =
    AfterModelCallback { _, response ->
      if (response.outputTranscription?.text == output) release.await()
      response
    }

  /** Waits until this connection's conversation has [entry], as [replayed] renders it. */
  private suspend fun CascadeLiveConnection.awaitConversationEntry(entry: String) {
    withTimeout(5.seconds) {
      while (entry !in LlmRequest(contents = conversation()).replayed()) delay(10)
    }
  }

  private fun Event.isTransfer() = actions.transferToAgent == "child"

  /**
   * Runs a root on [reasoner] and [tts] whose `route` tool transfers to `child`. After the
   * follow-up, it completes [releaseRoute] once [releaseWhen] returns and calls [onEvent] for each
   * event until the child's turn completes.
   */
  private suspend fun transferWhileTheRootSpeaks(
    route: BaseTool,
    releaseRoute: CompletableDeferred<Unit>,
    tts: TextToSpeech?,
    releaseWhen: suspend (CascadeLiveConnection) -> Unit,
    onEvent: (Event, LiveRequestQueue) -> Unit,
    reply: List<LlmResponse> = listOf(modelText(SECOND_ANSWER)),
    reasoner: Model = ScriptedReasoner(listOf(listOf(call("route", emptyMap())), reply)),
    stt: SpeechToText = FakeStt(),
    tools: List<BaseTool> = emptyList(),
    afterModelCallbacks: List<AfterModelCallback> = emptyList(),
    now: (() -> Duration)? = null,
    childIncludeContents: LlmAgent.IncludeContents = LlmAgent.IncludeContents.DEFAULT,
  ): SpokenReplyRun {
    val queue = LiveRequestQueue()
    val cascade =
      if (now == null) CascadeLive(reasoner, stt, tts)
      else ClockedCascadeLive(reasoner, stt, tts, now)
    val model = ConnectionCapturingModel(cascade)
    val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
    val sessionService = InMemorySessionService()
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        tools = listOf(route) + tools,
        subAgents = listOf(childAgent(childReasoner, childIncludeContents)),
        afterModelCallbacks = afterModelCallbacks,
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(UTTERANCE))
    var sentFollowUp = false
    val events = coroutineScope {
      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, audioConfig())
          .transformWhile { event ->
            emit(event)
            if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
              sentFollowUp = true
              queue.sendRealtime(audio(FOLLOW_UP))
              launch {
                releaseWhen(model.connection)
                releaseRoute.complete(Unit)
              }
            }
            onEvent(event, queue)
            !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }
    }
    return SpokenReplyRun(
      events,
      sessionService.getSession(SessionKey(APP, USER, SESSION))!!,
      childReasoner.requests,
    )
  }

  @Test
  fun noTts_speechFinishedWhileABackgroundTransferIsEmitted_reachesTheSubAgent() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val releaseRoute = CompletableDeferred<String>()
      val reasoner = ScriptedReasoner(listOf(listOf(call("route", emptyMap()))))
      // Long-running, so no response is due and speech after the call turn is not held.
      val route =
        object : BaseTool("route", "A tool.", isLongRunning = true) {
          override val behavior = Behavior.NON_BLOCKING

          override fun declaration() = FunctionDeclaration(name, description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            context.actions.transferToAgent = "child"
            return releaseRoute.await()
          }
        }
      val stt = FakeStt()
      val model = ConnectionCapturingModel(CascadeLive(reasoner, stt, tts = null))
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools = listOf(route),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(UTTERANCE))
      var released = false
      coroutineScope {
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
              if (!released && event.functionCalls().isNotEmpty()) {
                released = true
                launch {
                  model.connection.settle()
                  releaseRoute.complete(ANSWER)
                }
              }
              // The speech finishes while the recorded handover event is still being handled.
              if (
                event.actions.transferToAgent == "child" && event.functionResponses().isNotEmpty()
              ) {
                queue.sendRealtime(audio(FOLLOW_UP))
                waitUntil { FOLLOW_UP in stt.heard }
                model.connection.settle()
              }
              event.author == "child" && event.turnComplete
            }
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).contains("in:$FOLLOW_UP")
      assertThat(childReasoner.requests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_speechQueuedBehindABackgroundTransferAndARecording_isStoredOnce() =
    runBlocking<Unit> {
      val run = runSpeechQueuedBehindABackgroundTransfer(recordingBetween = true)

      assertThat(run.session.stored().count { it == "in:$FOLLOW_UP" }).isEqualTo(1)
      assertThat(run.childRequests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_speechTakenJustBeforeABackgroundTransferIsRead_isStoredOnce() =
    runBlocking<Unit> {
      val run = runSpeechQueuedBehindABackgroundTransfer(recordingBetween = false)

      assertThat(run.session.stored().count { it == "in:$FOLLOW_UP" }).isEqualTo(1)
      assertThat(run.childRequests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun noTts_speechTakenJustBeforeABackgroundTransferIsRead_isScreenedOnce() =
    runBlocking<Unit> {
      val run =
        runSpeechQueuedBehindABackgroundTransfer(recordingBetween = false, blockSpeech = true)

      assertThat(run.session.stored().count { it == "in:$FOLLOW_UP" }).isEqualTo(1)
      // One blocked reply for the typed turn and one for the speech.
      assertThat(run.events.count { it.content?.parts?.any { p -> p.text == BLOCKED } == true })
        .isEqualTo(2)
    }

  @Test
  fun noTts_blockedReplyQueuedBehindABackgroundTransferAfterItsSpeech_stillReachesTheCaller() =
    runBlocking<Unit> {
      val run =
        runSpeechQueuedBehindABackgroundTransfer(
          recordingBetween = false,
          blockSpeech = true,
          answerAfterSpeech = true,
        )

      assertThat(run.session.stored().count { it == "in:$FOLLOW_UP" }).isEqualTo(1)
      // One blocked reply for the typed turn and one for the speech.
      assertThat(run.events.count { it.content?.parts?.any { p -> p.text == BLOCKED } == true })
        .isEqualTo(2)
    }

  /**
   * While the caller holds a blocked typed turn's reply, queues a background transfer answer,
   * followed by a saved recording when [recordingBetween] is true, and then the finished
   * [FOLLOW_UP]. The transfer's handover then starts while the reader still waits to hand over
   * [FOLLOW_UP] if a recording is in between, or just after the emitter takes it otherwise. With
   * [blockSpeech], a callback also blocks [FOLLOW_UP]; with [answerAfterSpeech], the answer and the
   * typed turn are queued instead while the caller handles [FOLLOW_UP].
   */
  private suspend fun runSpeechQueuedBehindABackgroundTransfer(
    recordingBetween: Boolean,
    blockSpeech: Boolean = false,
    answerAfterSpeech: Boolean = false,
  ): RootRun = coroutineScope {
    val queue = LiveRequestQueue()
    val releaseRoute = CompletableDeferred<String>()
    val saveGate = CompletableDeferred<Unit>()
    val sttGate = CompletableDeferred<Unit>()
    val reasoner =
      ScriptedReasoner(
        listOf(
          listOf(modelText(ANSWER)),
          listOf(call("route", emptyMap())),
          listOf(modelText(SECOND_ANSWER)),
        )
      )
    // Long-running, so no response is due and speech after the call turn is not held.
    val route =
      object : BaseTool("route", "A tool.", isLongRunning = true) {
        override val behavior = Behavior.NON_BLOCKING

        override fun declaration() = FunctionDeclaration(name, description)

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
          context.actions.transferToAgent = "child"
          return releaseRoute.await()
        }
      }
    val heard = mutableListOf<String>()
    // Final-only, so speech never stays pending; FOLLOW_UP waits for its gate.
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          val text = chunk.blob.data!!.decodeToString()
          heard += text
          if (text == FOLLOW_UP) sttGate.await()
          emit(SttEvent.Transcript(text, partial = false))
        }
      }
    }
    val inner = InMemoryArtifactService()
    val artifacts =
      object : ArtifactService by inner {
        override suspend fun saveArtifact(
          sessionKey: SessionKey,
          filename: String,
          artifact: Part,
        ): Int {
          saveGate.await()
          return inner.saveArtifact(sessionKey, filename, artifact)
        }
      }
    val model = ConnectionCapturingModel(CascadeLive(reasoner, stt, tts = null))
    val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
    val sessionService = InMemorySessionService()
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        tools = listOf(route),
        subAgents = listOf(childAgent(childReasoner)),
        beforeModelCallbacks =
          listOf(blockInput(WHAT_IS_IT)) +
            listOfNotNull(blockInput(FOLLOW_UP).takeIf { blockSpeech }),
      )
    val runner =
      InMemoryRunner(
        agent = root,
        appName = APP,
        sessionService = sessionService,
        artifactService = artifacts,
      )
    val config =
      RunConfig(
        streamingMode = StreamingMode.BIDI,
        live =
          LiveRunConfig(
            responseModalities = listOf(Modality.AUDIO),
            saveLiveBlob = recordingBetween,
          ),
      )
    queue.sendRealtime(audio(UTTERANCE))
    var answered = false
    var called = false
    var held = false
    var recorded = false
    val events = mutableListOf<Event>()
    withTimeout(TIMEOUT) {
      val unused =
        runner.runLive(USER, SESSION, queue, config).firstOrNull { event ->
          events += event
          // With `recordingBetween`, the first turn's end starts a gated recording save.
          if (!answered && event.turnComplete) {
            answered = true
            queue.sendRealtime(audio(CALL_THE_TOOL))
          }
          if (!called && event.functionCalls().isNotEmpty()) {
            called = true
            queue.sendRealtime(audio(FOLLOW_UP))
            if (answerAfterSpeech) sttGate.complete(Unit) else queue.sendContent(user(WHAT_IS_IT))
          }
          // The answer and then a typed turn's blocked reply queue ahead of the speech's reply.
          if (answerAfterSpeech && event.inputTranscription?.text == FOLLOW_UP) {
            releaseRoute.complete(ANSWER)
            model.connection.settle()
            queue.sendContent(user(WHAT_IS_IT))
            model.connection.settle()
          }
          // Holding the typed reply lets the handover start mid-send of the speech's reply.
          if (
            answerAfterSpeech && !held && event.content?.parts?.any { it.text == BLOCKED } == true
          ) {
            held = true
            yield()
          }
          // Each producer queues behind this reply in turn.
          if (
            !answerAfterSpeech && !held && event.content?.parts?.any { it.text == BLOCKED } == true
          ) {
            held = true
            releaseRoute.complete(ANSWER)
            model.connection.settle()
            if (recordingBetween) {
              saveGate.complete(Unit)
              model.connection.settle()
            }
            sttGate.complete(Unit)
            waitUntil { FOLLOW_UP in heard }
            model.connection.settle()
          }
          // Lets the transfer's handover run while the recording is being handled.
          if (!recorded && event.content.hasMedia()) {
            recorded = true
            yield()
          }
          event.author == "child" && event.turnComplete
        }
    }
    RootRun(
      events,
      sessionService.getSession(SessionKey(APP, USER, SESSION))!!,
      reasoner.requests,
      childReasoner.requests,
    )
  }

  @Test
  fun noTts_heldSpeechThenATypedTurn_storesTheTypedTurnFirst() =
    runBlocking<Unit> {
      val thinking = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText(SECOND_ANSWER))))
      val held =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (scripted.requests.isEmpty()) {
              thinking.complete(Unit)
              release.await()
            }
            emitAll(scripted.generateContent(request, stream))
          }
        }
      val stt = FakeStt()
      val model = ConnectionCapturingModel(CascadeLive(held, stt, tts = null))
      val sessionService = InMemorySessionService()
      val runner =
        InMemoryRunner(
          agent = LlmAgent(name = "root_agent", model = model),
          appName = APP,
          sessionService = sessionService,
        )
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(UTTERANCE))
      coroutineScope {
        launch {
          withTimeout(TIMEOUT) { thinking.await() }
          queue.sendRealtime(audio(FOLLOW_UP))
          waitUntil { FOLLOW_UP in stt.heard }
          model.connection.settle()
          queue.sendContent(user(TRANSFER_ME))
          withTimeout(TIMEOUT) {
            while (
              model.connection.conversation().none { it.parts.any { p -> p.text == TRANSFER_ME } }
            ) {
              delay(10)
            }
          }
          model.connection.settle()
          release.complete(Unit)
        }
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull {
              it.outputTranscription?.text == SECOND_ANSWER &&
                it.outputTranscription.finished == true
            }
        }
      }

      val events = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      val userTurns = events.mapNotNull { event ->
        event.inputTranscription?.takeIf { it.finished == true }?.let { "in:${it.text}" }
          ?: event.content
            ?.takeIf { it.role == Role.USER }
            ?.parts
            ?.firstNotNullOfOrNull { it.text }
            ?.let { "typed:$it" }
      }
      // Known limitation: the typed turn is stored on arrival, before speech held earlier.
      assertThat(userTurns)
        .containsExactly("in:$UTTERANCE", "typed:$TRANSFER_ME", "in:$FOLLOW_UP")
        .inOrder()
      assertThat(scripted.requests.last().replayed())
        .containsExactly("user:$UTTERANCE", "model:$ANSWER", "user:$FOLLOW_UP", "user:$TRANSFER_ME")
        .inOrder()
    }

  @Test
  fun speechWaitCutWhileTheCallerHoldsABlockedReply_storesAndScreensTheFinalSpeech() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val replyHeld = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(call("transfer_to_agent", mapOf("agent_name" to "child"), id = "fc-2")),
            listOf(modelText(HOLD_ON)),
          )
        )
      val emitter = CompletableDeferred<Unit>()
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val screened = mutableListOf<String>()
      // Blocks the typed turn and records every user input the callbacks screen.
      val screen = BeforeModelCallback { _, request ->
        val text = request.contents.singleOrNull()?.parts?.firstNotNullOfOrNull { it.text }
        if (text != null) screened += text
        if (text == TRANSFER_ME) {
          CallbackChoice.Break(
            LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = BLOCKED))))
          )
        } else {
          CallbackChoice.Continue(request)
        }
      }
      // Releases the held reply after the speech-wait bound has passed.
      launch {
        replyHeld.await()
        delay(SPEECH_WAIT_TIMEOUT + 1.seconds)
        emitter.complete(Unit)
      }
      // The final speech arrives only after the caller holds the blocked reply.
      val partials = partialsStt(partialsQueued)
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            if (chunk.blob.data!!.decodeToString() == WHAT_IS_IT) {
              replyHeld.await()
              emit(SttEvent.Transcript(WHAT_IS_IT, partial = false))
            } else {
              emitAll(partials.transcribe(flowOf(chunk)))
            }
          }
        }
      }
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, FakeTts()),
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          beforeModelCallbacks = listOf(screen),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var typed = false

      withTimeout(TIMEOUT + SPEECH_WAIT_TIMEOUT) {
        val unused =
          runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
            // The transfer waits for the speech the partials started; the user speaks, then types.
            if (!typed && event.actions.transferToAgent == "child") {
              typed = true
              queue.sendRealtime(audio(WHAT_IS_IT))
              queue.sendContent(user(TRANSFER_ME))
            }
            // The held reply keeps the receiver sending final speech until the bound cancels it.
            if (
              event.content?.parts?.any { it.text == BLOCKED } == true && !replyHeld.isCompleted
            ) {
              replyHeld.complete(Unit)
              emitter.await()
            }
            event.author == "child" && event.turnComplete
          }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(stored.mapNotNull { it.inputTranscription?.text }).contains(WHAT_IS_IT)
      assertThat(childReasoner.requests.single().replayed()).contains("user:$WHAT_IS_IT")
      assertThat(screened).contains(WHAT_IS_IT)
    }

  @Test
  fun backgroundTransferWhileABlockingCallOutlastsTheSpeechWait_storesSpeechFinishedInTheWait() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialQueued = CompletableDeferred<Unit>()
      val lookupStarted = CompletableDeferred<Unit>()
      val finalQueued = CompletableDeferred<Unit>()
      var finalQueuedBeforeTheBound: Boolean? = null
      val calls =
        listOf(
          Part(functionCall = FunctionCall(id = "fc-1", name = "route", args = emptyMap())),
          Part(functionCall = FunctionCall(id = "fc-2", name = "lookup", args = emptyMap())),
          Part(
            functionCall =
              FunctionCall(
                id = "fc-3",
                name = "transfer_to_agent",
                args = mapOf("agent_name" to "child"),
              )
          ),
        )
      val reasoner =
        ScriptedReasoner(listOf(listOf(LlmResponse(content = Content(Role.MODEL, calls)))))
      // The calls are emitted after the unfinished speech, so the flow reads it first.
      val gatedReasoner =
        object : Model by reasoner {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            partialQueued.await()
            emitAll(reasoner.generateContent(request, stream))
          }
        }
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            if (text == PARTIALS) {
              emit(SttEvent.Transcript("what is", partial = true))
              partialQueued.complete(Unit)
            } else {
              emit(SttEvent.Transcript(text, partial = false))
              if (text == WHAT_IS_IT) finalQueued.complete(Unit)
            }
          }
        }
      }
      // A same-turn transfer call keeps this tool in the turn, where it blocks the reader.
      val lookup =
        DummyTool(name = "lookup", declares = true) { _, _ ->
          lookupStarted.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            finalQueuedBeforeTheBound = finalQueued.isCompleted
          }
        }
      val route = nonBlockingTool("route", transferTo = "child") { lookupStarted.await() }
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(gatedReasoner, stt, FakeTts()),
          tools = listOf(route, lookup),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      queue.sendRealtime(audio(PARTIALS))
      var spoke = false

      withTimeout(TIMEOUT + SPEECH_WAIT_TIMEOUT) {
        val unused =
          runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
            // The handover waits for the speech, which finishes while `lookup` blocks the reader.
            if (!spoke && event.actions.transferToAgent == "child") {
              spoke = true
              queue.sendRealtime(audio(WHAT_IS_IT))
            }
            event.author == "child" && event.turnComplete
          }
      }

      // The final speech was queued before the bound cancelled the reader inside `lookup`.
      assertThat(finalQueuedBeforeTheBound).isTrue()
      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat(
          stored.mapNotNull { it.inputTranscription?.takeIf { t -> t.finished == true }?.text }
        )
        .containsExactly(CALL_THE_TOOL, WHAT_IS_IT)
        .inOrder()
      val transfer = stored.indexOfFirst { it.actions.transferToAgent == "child" }
      val childStart = stored.indexOfFirst { it.author == "child" }
      assertThat(stored.indexOfFirst { it.inputTranscription?.text == WHAT_IS_IT })
        .isIn(transfer + 1 until childStart)
      assertThat(childReasoner.requests.single().replayed().last()).isEqualTo("user:$WHAT_IS_IT")
    }

  @Test
  fun noTts_speechReleasedByABackgroundTransferThenLaterSpeech_isStoredInOrder() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val releaseRoute = CompletableDeferred<String>()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("route", emptyMap())), listOf(modelText(SECOND_ANSWER)))
        )
      val stt = FakeStt()
      val model = ConnectionCapturingModel(CascadeLive(reasoner, stt, tts = null))
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools = listOf(backgroundTool("route", transferTo = "child") { releaseRoute.await() }),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(UTTERANCE))
      var sentFollowUp = false
      var saidFriday = false
      // The settle pause leaves time to speak again after the reader stops.
      val config = audioConfig().copy(live = LiveRunConfig(handoverDelay = 300.milliseconds))
      coroutineScope {
        withTimeout(TIMEOUT) {
          val unused =
            runner.runLive(USER, SESSION, queue, config).firstOrNull { event ->
              if (!sentFollowUp && event.functionCalls().isNotEmpty()) {
                sentFollowUp = true
                queue.sendRealtime(audio(FOLLOW_UP))
                launch {
                  waitUntil { FOLLOW_UP in stt.heard }
                  model.connection.settle()
                  releaseRoute.complete(ANSWER)
                }
              }
              // The answer releases FOLLOW_UP before the handover; AND_FRIDAY follows it.
              if (!saidFriday && event.actions.transferToAgent == "child") {
                saidFriday = true
                queue.sendRealtime(audio(AND_FRIDAY))
              }
              event.author == "child" && event.turnComplete
            }
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).containsAtLeast("in:$FOLLOW_UP", "in:$AND_FRIDAY").inOrder()
    }

  @Test
  fun sttFailureWhileATransferSettles_stillHandsOver() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val reasoner =
        ScriptedReasoner(listOf(listOf(call("transfer_to_agent", mapOf("agent_name" to "child")))))
      var sttFailed = false
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            if (text == STT_FAILS) {
              sttFailed = true
              throw IllegalStateException("stt down")
            }
            emit(SttEvent.Transcript(text, partial = false))
          }
        }
      }
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, FakeTts()),
          subAgents = listOf(childAgent(childReasoner)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio(UTTERANCE))
      // The settle pause gives the failing speech-to-text time to close the connection.
      val config =
        RunConfig(
          streamingMode = StreamingMode.BIDI,
          live = LiveRunConfig(handoverDelay = 2.seconds),
        )
      var sentFailure = false

      val childTurn =
        withTimeout(TIMEOUT) {
          runner.runLive(USER, SESSION, queue, config).firstOrNull { event ->
            if (!sentFailure && event.actions.transferToAgent == "child") {
              sentFailure = true
              queue.sendRealtime(audio(STT_FAILS))
            }
            event.author == "child" && event.turnComplete
          }
        }

      assertThat(sttFailed).isTrue()
      assertThat(childTurn).isNotNull()
    }

  @Test
  fun speechFinishedWhileATransferSettles_failsTheRunWhenItsScreeningThrows() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(modelText(ANSWER)),
            listOf(call("transfer_to_agent", mapOf("agent_name" to "child"))),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val savedRecordings = mutableListOf<Int>()
      val inner = InMemoryArtifactService()
      // The first recording is still saving on drain failure; it is stored only once saves finish.
      val artifacts =
        object : ArtifactService by inner {
          var saves = 0

          override suspend fun saveArtifact(
            sessionKey: SessionKey,
            filename: String,
            artifact: Part,
          ): Int {
            val index = saves++
            if (index == 0) delay(4.seconds)
            return inner.saveArtifact(sessionKey, filename, artifact).also {
              savedRecordings += index
            }
          }
        }
      // Throws while screening speech drained after reading stopped.
      val screen = BeforeModelCallback { _, request ->
        val text = request.contents.singleOrNull()?.parts?.firstNotNullOfOrNull { it.text }
        if (text == FOLLOW_UP) throw IllegalStateException(SCREENING_FAILED)
        CallbackChoice.Continue(request)
      }
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, FakeStt(), FakeTts()),
          subAgents = listOf(childAgent(childReasoner)),
          beforeModelCallbacks = listOf(screen),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, artifactService = artifacts)
      queue.sendRealtime(audio(UTTERANCE))
      // The settle pause leaves time to speak again after the reading stops.
      val config =
        RunConfig(
          streamingMode = StreamingMode.BIDI,
          live =
            LiveRunConfig(
              handoverDelay = 2.seconds,
              responseModalities = listOf(Modality.AUDIO),
              saveLiveBlob = true,
            ),
        )
      var asked = false
      var spoke = false

      val failure =
        assertFailsWith<IllegalStateException> {
          withTimeout(TIMEOUT) {
            runner.runLive(USER, SESSION, queue, config).firstOrNull { event ->
              if (!asked && event.turnComplete) {
                asked = true
                queue.sendRealtime(audio(TRANSFER_ME))
              }
              if (!spoke && event.actions.transferToAgent == "child") {
                spoke = true
                queue.sendRealtime(audio(FOLLOW_UP))
              }
              event.author == "child" && event.turnComplete
            }
          }
        }

      assertThat(failure).hasMessageThat().isEqualTo(SCREENING_FAILED)
      assertThat(childReasoner.requests).isEmpty()
      assertThat(savedRecordings).contains(0)
    }

  @Test
  fun noTts_callbackTransferWaitingForHeldSpeech_isDroppedWhenThatSpeechIsBlocked() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(modelText(TRANSFERRING)),
            listOf(modelText(SECOND_ANSWER)),
          )
        )
      // The second turn stays open after emitting text, so the user's finished speech is held.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            emitAll(scripted.generateContent(request, stream))
            if (scripted.requests.size == 2) awaitCancellation()
          }
        }
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val sessionService = InMemorySessionService()
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, partialsStt(partialsQueued), tts = null),
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          beforeModelCallbacks = listOf(blockInput(WHAT_IS_IT)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var spoke = false
      var typed = false

      val events =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              // The callback already set the transfer, so the user finishes the sentence now.
              if (!spoke && event.outputTranscription?.text == TRANSFERRING) {
                spoke = true
                queue.sendRealtime(audio(WHAT_IS_IT))
              }
              // Whichever agent runs after the block answers this typed turn.
              if (!typed && event.content?.parts?.any { it.text == BLOCKED } == true) {
                typed = true
                queue.sendContent(user(TRANSFER_ME))
              }
              val answered = event.outputTranscription?.text == SECOND_ANSWER && !event.partial
              !answered && !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.events
      assertThat((events + stored).mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(childReasoner.requests).isEmpty()
      assertThat(stored.mapNotNull { it.inputTranscription?.text })
        .containsExactly(CALL_THE_TOOL, WHAT_IS_IT)
        .inOrder()
      assertThat(events.last().author).isEqualTo("root_agent")
    }

  @Test
  fun noTts_callbackTransferDroppedForBlockedHeldSpeech_leavesABackgroundCallRunning() =
    runBlocking<Unit> {
      val run = runHeldSpeechTransferBesideABackgroundJob(blocksTheSpeech = true)

      assertThat(run.jobCancelled).isFalse()
      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.rootRequests.last().replayed()).contains("response:start_job")
    }

  @Test
  fun noTts_callbackTransferAfterHeldSpeech_letsTheTurnsBackgroundCallFinishFirst() =
    runBlocking<Unit> {
      val run = runHeldSpeechTransferBesideABackgroundJob(blocksTheSpeech = false)

      assertThat(run.jobCancelled).isFalse()
      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
    }

  /** Result of [runHeldSpeechTransferBesideABackgroundJob]. */
  private class JobRun(
    val events: List<Event>,
    val jobCancelled: Boolean,
    val rootRequests: List<LlmRequest>,
  )

  /**
   * Runs a listen-only `root_agent` whose first turn starts the background `start_job` call, then
   * has a callback transfer wait for the user's speech (held by the connection). When
   * [blocksTheSpeech] is true, a callback blocks that speech and the job is released at the block;
   * otherwise the job finishes shortly after the speech, before the transfer.
   */
  private suspend fun runHeldSpeechTransferBesideABackgroundJob(blocksTheSpeech: Boolean): JobRun =
    coroutineScope {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(
            listOf(parallelCalls("start_job", "get_weather")),
            listOf(modelText(TRANSFERRING)),
            listOf(modelText(SECOND_ANSWER)),
          )
        )
      // The second turn stays open after emitting text, so the user's finished speech is held.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            emitAll(scripted.generateContent(request, stream))
            if (scripted.requests.size == 2) awaitCancellation()
          }
        }
      val releaseJob = CompletableDeferred<Unit>()
      val jobCancelled = CompletableDeferred<Unit>()
      // Runs in the background until released; the cascade does not wait for it.
      val job =
        object : BaseTool("start_job", "Runs a job.", isLongRunning = true) {
          override val behavior = Behavior.NON_BLOCKING

          override fun declaration() = FunctionDeclaration(name = name, description = description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            try {
              releaseJob.await()
            } catch (e: CancellationException) {
              jobCancelled.complete(Unit)
              throw e
            }
            return mapOf("status" to "done")
          }
        }
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, partialsStt(partialsQueued), tts = null),
          tools = listOf(job, toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))))),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          beforeModelCallbacks =
            if (blocksTheSpeech) listOf(blockInput(WHAT_IS_IT)) else emptyList(),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      var spoke = false
      // A cancelled job never answers, so the caller hangs up instead of waiting out the timeout.
      val hangUpOnCancel = launch {
        jobCancelled.await()
        queue.close()
      }

      val events =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              if (!spoke && event.outputTranscription?.text == TRANSFERRING) {
                spoke = true
                queue.sendRealtime(audio(WHAT_IS_IT))
              }
              // Unblocked: the drain emits this after the settle pause, which the job outlasts.
              if (!blocksTheSpeech && event.inputTranscription?.text == WHAT_IS_IT) {
                releaseJob.complete(Unit)
              }
              // Still running at the block, the job answers the restarted root.
              if (event.content?.parts?.any { it.text == BLOCKED } == true)
                releaseJob.complete(Unit)
              val answered = event.outputTranscription?.text == SECOND_ANSWER && !event.partial
              !answered && !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }
      hangUpOnCancel.cancel()
      JobRun(events, jobCancelled.isCompleted, scripted.requests.toList())
    }

  @Test
  fun callbackTransferCutByTheSpeechWait_isDroppedWhenTheSpeechItAwaitedIsBlocked() =
    runBlocking<Unit> {
      val run = runCallbackTransferCutByTheSpeechWait(blocked = WHAT_IS_IT)

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
    }

  @Test
  fun callbackTransferCutByTheSpeechWait_survivesALaterDrainedSpeechBeingBlocked() =
    runBlocking<Unit> {
      val run = runCallbackTransferCutByTheSpeechWait(blocked = FOLLOW_UP)

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
      assertThat(run.childRequests).isNotEmpty()
    }

  @Test
  fun callbackTransferCutByTheSpeechWait_survivesWhenItsSpeechEndsWordlessBeforeABlockedOne() =
    runBlocking<Unit> {
      val run = runCallbackTransferCutByTheSpeechWait(blocked = FOLLOW_UP, awaitedWordless = true)

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
      assertThat(run.childRequests).isNotEmpty()
    }

  /**
   * Runs a callback transfer waiting for speech; its final [WHAT_IS_IT] (empty with
   * [awaitedWordless]) and then [FOLLOW_UP] arrive after the speech wait cuts the wait short, so
   * the connection drains both during the settle pause. The delays keep wall-clock margins: 1
   * second past [SPEECH_WAIT_TIMEOUT] and 1.5 seconds before the 3-second pause ends. A callback
   * blocks [blocked], and a typed turn after the block ends the run.
   */
  private suspend fun runCallbackTransferCutByTheSpeechWait(
    blocked: String,
    awaitedWordless: Boolean = false,
  ): RootRun {
    val queue = LiveRequestQueue()
    val partialsQueued = CompletableDeferred<Unit>()
    val reasoner =
      ScriptedReasoner(
        listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(TRANSFERRING))) +
          // Each drained final also starts a turn on the closing connection.
          List(3) { listOf(modelText(SECOND_ANSWER)) }
      )
    val childReasoner = ScriptedReasoner(List(2) { listOf(modelText(ANSWER)) })
    // The final speech arrives only after the speech wait has cut short the transfer's wait.
    val partials = partialsStt(partialsQueued)
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          val text = chunk.blob.data!!.decodeToString()
          when (text) {
            WHAT_IS_IT -> delay(SPEECH_WAIT_TIMEOUT + 1.seconds)
            FOLLOW_UP -> delay(500.milliseconds)
            else -> return@collect emitAll(partials.transcribe(flowOf(chunk)))
          }
          val final = if (awaitedWordless && text == WHAT_IS_IT) "" else text
          emit(SttEvent.Transcript(final, partial = false))
        }
      }
    }
    val sessionService = InMemorySessionService()
    val root =
      LlmAgent(
        name = "root_agent",
        model = CascadeLive(reasoner, stt, FakeTts()),
        tools = listOf(toolHeldForPartials(queue, partialsQueued)),
        subAgents = listOf(childAgent(childReasoner)),
        afterModelCallbacks = listOf(transferToChildOnTransferring()),
        beforeModelCallbacks = listOf(blockInput(blocked)),
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(CALL_THE_TOOL))
    // The settle pause outlasts the delayed finals, so the connection drains them.
    val config =
      RunConfig(streamingMode = StreamingMode.BIDI, live = LiveRunConfig(handoverDelay = 3.seconds))
    var spoke = false
    var typed = false

    val events =
      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, config)
          .transformWhile { event ->
            emit(event)
            if (!spoke && event.outputTranscription?.text == TRANSFERRING) {
              spoke = true
              queue.sendRealtime(audio(WHAT_IS_IT))
              queue.sendRealtime(audio(FOLLOW_UP))
            }
            // Whichever agent runs after the block answers this typed turn.
            if (!typed && event.content?.parts?.any { it.text == BLOCKED } == true) {
              typed = true
              queue.sendContent(user(TRANSFER_ME))
            }
            val answered =
              typed && event.outputTranscription?.text == SECOND_ANSWER && !event.partial
            !answered && !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }
    assertThat(typed).isTrue()
    return RootRun(
      events,
      sessionService.getSession(SessionKey(APP, USER, SESSION))!!,
      reasoner.requests.toList(),
      childReasoner.requests.toList(),
    )
  }

  @Test
  fun callbackTransferWhoseWaitTimesOutWhileAResponseIsHandled_isDroppedForBlockedSpeech() =
    runBlocking<Unit> {
      val run = runCallbackTransferWhoseWaitEndsWhileHandling { _, _ ->
        delay(SPEECH_WAIT_TIMEOUT + 1.seconds)
      }

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
    }

  @Test
  fun callbackTransferWhoseWaitATypedTurnEndsWhileAResponseIsHandled_isDroppedForBlockedSpeech() =
    runBlocking<Unit> {
      val run = runCallbackTransferWhoseWaitEndsWhileHandling { queue, connection ->
        queue.sendContent(user(TRANSFER_ME))
        // The connection queues the typed turn's end marker before adding the turn.
        withTimeout(TIMEOUT) {
          while (connection.conversation().none { it.parts.any { p -> p.text == TRANSFER_ME } }) {
            delay(10)
          }
        }
      }

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
    }

  /**
   * Runs a callback transfer waiting for the user's speech, then holds the caller on a partial
   * transcript so the receiver is still handling it while [endWait] ends the wait; an [endWait]
   * that outlasts [SPEECH_WAIT_TIMEOUT] by a second has that second as its wall-clock margin. The
   * final speech, [WHAT_IS_IT], is blocked and arrives during the 3-second settle pause. A typed
   * turn after the block ends the run.
   */
  private suspend fun runCallbackTransferWhoseWaitEndsWhileHandling(
    endWait: suspend (LiveRequestQueue, CascadeLiveConnection) -> Unit
  ): RootRun {
    val queue = LiveRequestQueue()
    val partialsQueued = CompletableDeferred<Unit>()
    val reasoner =
      ScriptedReasoner(
        listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(TRANSFERRING))) +
          // A typed turn or the drained final also starts a turn on the closing connection.
          List(4) { listOf(modelText(SECOND_ANSWER)) }
      )
    val childReasoner = ScriptedReasoner(List(2) { listOf(modelText(ANSWER)) })
    val partials = partialsStt(partialsQueued)
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          if (chunk.blob.data!!.decodeToString() == MORE_PARTIALS) {
            emit(SttEvent.Transcript(MORE_PARTIAL_TEXT, partial = true))
          } else {
            emitAll(partials.transcribe(flowOf(chunk)))
          }
        }
      }
    }
    val sessionService = InMemorySessionService()
    val model = ConnectionCapturingModel(CascadeLive(reasoner, stt, FakeTts()))
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        tools = listOf(toolHeldForPartials(queue, partialsQueued)),
        subAgents = listOf(childAgent(childReasoner)),
        afterModelCallbacks = listOf(transferToChildOnTransferring()),
        beforeModelCallbacks = listOf(blockInput(WHAT_IS_IT)),
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(CALL_THE_TOOL))
    // The settle pause outlasts the final transcript, which the connection then drains.
    val config =
      RunConfig(streamingMode = StreamingMode.BIDI, live = LiveRunConfig(handoverDelay = 3.seconds))
    var spoke = false
    var held = false
    var typed = false

    val events =
      withTimeout(TIMEOUT + SPEECH_WAIT_TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, config)
          .transformWhile { event ->
            emit(event)
            if (!spoke && event.outputTranscription?.text == TRANSFERRING) {
              spoke = true
              queue.sendRealtime(audio(MORE_PARTIALS))
            }
            // The receiver pauses until the caller takes this partial while the wait ends.
            if (!held && event.inputTranscription?.text == MORE_PARTIAL_TEXT) {
              held = true
              endWait(queue, model.connection)
              queue.sendRealtime(audio(WHAT_IS_IT))
            }
            // Whichever agent runs after the block answers this typed turn.
            if (!typed && event.content?.parts?.any { it.text == BLOCKED } == true) {
              typed = true
              queue.sendContent(user(TRANSFER_ME))
            }
            val answered =
              typed && event.outputTranscription?.text == SECOND_ANSWER && !event.partial
            !answered && !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }
    assertThat(typed).isTrue()
    return RootRun(
      events,
      sessionService.getSession(SessionKey(APP, USER, SESSION))!!,
      reasoner.requests.toList(),
      childReasoner.requests.toList(),
    )
  }

  @Test
  fun noTts_heldSpeechReleasedMidUtterance_doesNotEndThatUtterancesWait() =
    runBlocking<Unit> {
      val run =
        runHeldSpeechReleasedWhileATransferWaits(blockInput(NEW_FINAL), typeAfterBlock = true)

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
      assertThat(run.session.stored()).containsAtLeast("in:$HELD_FIRST", "in:$NEW_FINAL").inOrder()
    }

  @Test
  fun noTts_typedTurnAfterAReleaseMidUtterance_endsThatSpeechBeforeItsReplyTransfers() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val turnStarted = CompletableDeferred<Unit>()
      val speak = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
            listOf(modelText(TRANSFERRING)),
          ) + List(3) { listOf(modelText(SECOND_ANSWER)) }
        )
      // The first turn replies once the user is mid-utterance; its end releases held speech.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (scripted.requests.isEmpty()) {
              turnStarted.complete(Unit)
              speak.await()
            }
            emitAll(scripted.generateContent(request, stream))
          }
        }
      val childReasoner = ScriptedReasoner(List(2) { listOf(modelText(ANSWER)) })
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, partialTextStt(), tts = null),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          beforeModelCallbacks = listOf(blockInput(NEW_FINAL)),
        )
      queue.sendRealtime(audio(UTTERANCE))
      var typed = false
      var spoke = false
      var retyped = false

      val events = coroutineScope {
        launch {
          turnStarted.await()
          queue.sendRealtime(audio(HELD_FIRST))
          queue.sendRealtime(audio(NEW_PARTIAL))
        }
        withTimeout(TIMEOUT) {
          InMemoryRunner(agent = root, appName = APP)
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              if (event.inputTranscription?.text == NEW_PARTIAL) speak.complete(Unit)
              val reply = event.outputTranscription?.text.takeIf { !event.partial }
              // The held speech is answered while the newer utterance is still open.
              if (!typed && reply == SECOND_ANSWER) {
                typed = true
                queue.sendContent(user(TRANSFER_ME))
              }
              if (!spoke && event.outputTranscription?.text == TRANSFERRING) {
                spoke = true
                queue.sendRealtime(audio(NEW_FINAL))
              }
              // Whichever agent runs after the block answers this typed turn.
              if (!retyped && event.content?.parts?.any { it.text == BLOCKED } == true) {
                retyped = true
                queue.sendContent(user(TRANSFER_ME))
              }
              !(retyped && reply == SECOND_ANSWER) &&
                !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }
      }

      // The typed turn ended the newer utterance, so its blocked final does not drop the transfer.
      assertThat(events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
      assertThat(childReasoner.requests).isNotEmpty()
    }

  @Test
  fun noTts_speechHeldBeforeACallbackTransfer_isNotTheAwaitedSpeechWhenItsReleaseIsBlocked() =
    runBlocking<Unit> {
      val run = runHeldSpeechReleasedWhileATransferWaits(blockInput(HELD_FIRST))

      val finalSpeech = run.events.indexOfFirst { it.inputTranscription?.text == NEW_FINAL }
      val transfer = run.events.indexOfFirst { it.actions.transferToAgent == "child" }
      assertThat(run.events.any { it.content?.parts?.any { p -> p.text == BLOCKED } == true })
        .isTrue()
      assertThat(finalSpeech).isAtLeast(0)
      assertThat(transfer).isGreaterThan(finalSpeech)
    }

  @Test
  fun noTts_speechHeldBeforeACallbackTransfer_isNotTheAwaitedSpeechWhenDrained() =
    runBlocking<Unit> {
      val run =
        runHeldSpeechReleasedWhileATransferWaits(blockContaining(HELD_FIRST), turnStaysOpen = true)

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
      assertThat(run.session.stored()).containsAtLeast("in:$HELD_FIRST", "in:$NEW_FINAL").inOrder()
    }

  @Test
  fun noTts_awaitedSpeechDrainedBehindEarlierHeldSpeech_dropsTheTransferWhenBlocked() =
    runBlocking<Unit> {
      val run =
        runHeldSpeechReleasedWhileATransferWaits(
          blockContaining(NEW_FINAL),
          turnStaysOpen = true,
          cutAt = { it.outputTranscription?.text == TRANSFERRING },
          typeAfterBlock = true,
        )

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
    }

  @Test
  fun noTts_drainedSpeechBlockedTwiceInARunThatRecords_getsEveryBlockedTurn() =
    runBlocking<Unit> {
      val blockBoth = BeforeModelCallback { _, request ->
        val input = request.contents.singleOrNull()?.parts?.firstNotNullOfOrNull { it.text }
        if (input != null && (HELD_FIRST in input || NEW_FINAL in input)) {
          CallbackChoice.Break(
            LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = BLOCKED))))
          )
        } else {
          CallbackChoice.Continue(request)
        }
      }
      suspend fun blockedTurns(records: Boolean) =
        runHeldSpeechReleasedWhileATransferWaits(
            blockBoth,
            turnStaysOpen = true,
            cutAt = { it.outputTranscription?.text == TRANSFERRING },
            typeAfterBlock = true,
            records = records,
          )
          .events
          .count { it.content?.parts?.any { p -> p.text == BLOCKED } == true }

      val unrecorded = blockedTurns(false)
      assertThat(unrecorded).isAtLeast(2)
      assertThat(blockedTurns(true)).isEqualTo(unrecorded)
    }

  @Test
  fun noTts_awaitedSpeechDrainedAfterEarlierHeldSpeechWasRead_dropsTheTransferWhenBlocked() =
    runBlocking<Unit> {
      // The earlier speech is released and read in the flow before the typed turn ends the wait.
      val run =
        runHeldSpeechReleasedWhileATransferWaits(
          blockContaining(NEW_FINAL),
          cutAt = { it.inputTranscription?.text == HELD_FIRST },
          typeAfterBlock = true,
        )

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
    }

  @Test
  fun noTts_emptyFinalBeforeACallbackTransfer_isNotCountedAsHeldSpeech() =
    runBlocking<Unit> {
      val run =
        runHeldSpeechReleasedWhileATransferWaits(
          blockContaining(NEW_FINAL),
          turnStaysOpen = true,
          typeAfterBlock = true,
          heldFirst = EMPTY_FINAL,
        )

      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.childRequests).isEmpty()
    }

  @Test
  fun noTts_hangUpWhileAwaitedHeldSpeechIsDrainedAndBlocked_endsWithoutARestart() =
    runBlocking<Unit> {
      val run = runHangUpDuringTheSettlePause(senderBusy = false)

      // The drain blocks the awaited speech and drops the transfer; the hang-up then ends the run.
      assertThat(run.events.any { it.content?.parts?.any { p -> p.text == BLOCKED } == true })
        .isTrue()
      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.connects).isEqualTo(1)
    }

  @Test
  fun noTts_hangUpWhileTheSenderIsBusyDuringTheSettlePause_endsWithoutARestart() =
    runBlocking<Unit> {
      val run = runHangUpDuringTheSettlePause(senderBusy = true)

      assertThat(run.events.any { it.content?.parts?.any { p -> p.text == BLOCKED } == true })
        .isTrue()
      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.connects).isEqualTo(1)
    }

  @Test
  fun noTts_hangUpJustBeforeTheSettlePauseWhileTheSenderIsBusy_endsWithoutARestart() =
    runBlocking<Unit> {
      val run = runHangUpDuringTheSettlePause(senderBusy = true, closeBeforeThePause = true)

      assertThat(run.speechPendingAtClose).isTrue()
      assertThat(run.events.any { it.content?.parts?.any { p -> p.text == BLOCKED } == true })
        .isTrue()
      assertThat(run.events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(run.connects).isEqualTo(1)
    }

  @Test
  fun noTts_hangUpWithInputStillQueuedBeforeTheSettlePause_restartsToSendIt() =
    runBlocking<Unit> {
      val run =
        runHangUpDuringTheSettlePause(
          senderBusy = true,
          closeBeforeThePause = true,
          inputQueued = true,
        )

      assertThat(run.speechPendingAtClose).isTrue()
      assertThat(run.connects).isEqualTo(2)
    }

  /**
   * Result of [runHangUpDuringTheSettlePause]: the run's events, its connection count, and whether
   * the speech was still pending when the caller hung up.
   */
  private class HangUpRun(
    val events: List<Event>,
    val connects: Int,
    val speechPendingAtClose: Boolean,
  )

  /**
   * Runs a listen-only `root_agent` whose callback transfer waits for speech held by the
   * connection, with its final [NEW_FINAL] blocked. The caller hangs up during the transfer's
   * settle pause; with [senderBusy], this occurs while a callback screening a typed turn keeps the
   * sender busy. With [closeBeforeThePause], the caller hangs up before the reader ends the speech,
   * after queuing [WHAT_IS_IT] if [inputQueued].
   */
  private suspend fun runHangUpDuringTheSettlePause(
    senderBusy: Boolean,
    closeBeforeThePause: Boolean = false,
    inputQueued: Boolean = false,
  ): HangUpRun = coroutineScope {
    val queue = LiveRequestQueue()
    val turnStarted = CompletableDeferred<Unit>()
    val speak = CompletableDeferred<Unit>()
    val screeningTyped = CompletableDeferred<Unit>()
    val scripted =
      ScriptedReasoner(
        listOf(listOf(modelText(TRANSFERRING))) + List(3) { listOf(modelText(SECOND_ANSWER)) }
      )
    // The first turn speaks once the user is mid-utterance, then stays open so speech is held.
    val reasoner =
      object : Model by scripted {
        override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
          val first = scripted.requests.isEmpty()
          if (first) {
            turnStarted.complete(Unit)
            speak.await()
          }
          emitAll(scripted.generateContent(request, stream))
          if (first) awaitCancellation()
        }
      }
    // Holds the sender once during the typed turn's screening until it is cancelled.
    val holdTyped = BeforeModelCallback { _, request ->
      val text = request.contents.singleOrNull()?.parts?.firstNotNullOfOrNull { it.text }
      if (text == TRANSFER_ME && screeningTyped.complete(Unit)) awaitCancellation()
      CallbackChoice.Continue(request)
    }
    val finalHeard = CompletableDeferred<Unit>()
    val stt = partialTextStt { if (it == NEW_FINAL) finalHeard.complete(Unit) }
    val cascade = CascadeLive(reasoner, stt, tts = null)
    var connects = 0
    var speechPendingAtClose = false
    lateinit var connection: CascadeLiveConnection
    val model =
      object : Model by cascade {
        override suspend fun connect(request: LlmRequest): LiveConnection {
          connects++
          return (cascade.connect(request) as CascadeLiveConnection).also { connection = it }
        }
      }
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        subAgents = listOf(childAgent(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))))),
        afterModelCallbacks = listOf(transferToChildOnTransferring()),
        beforeModelCallbacks = listOf(blockInput(NEW_FINAL), holdTyped),
      )
    queue.sendRealtime(audio(UTTERANCE))
    // The awaited speech is held, so the transfer settles; the caller hangs up during the pause.
    val config =
      RunConfig(streamingMode = StreamingMode.BIDI, live = LiveRunConfig(handoverDelay = TIMEOUT))
    launch {
      turnStarted.await()
      queue.sendRealtime(audio(NEW_PARTIAL))
    }

    val events =
      withTimeout(TIMEOUT) {
        InMemoryRunner(agent = root, appName = APP)
          .runLive(USER, SESSION, queue, config)
          .onEach { event ->
            if (event.inputTranscription?.text == NEW_PARTIAL) speak.complete(Unit)
            if (event.outputTranscription?.text == TRANSFERRING) {
              queue.sendRealtime(audio(NEW_FINAL))
              if (closeBeforeThePause) {
                // Holding this event keeps the reader from ending the speech until the hang-up.
                finalHeard.await()
                if (senderBusy) {
                  queue.sendContent(user(TRANSFER_ME))
                  screeningTyped.await()
                }
                if (inputQueued) queue.sendContent(user(WHAT_IS_IT))
                speechPendingAtClose = connection.speechPending
                queue.close()
              } else {
                launch {
                  finalHeard.await()
                  // The reader marks the speech ended just before it enters the settle pause.
                  waitUntil { !connection.speechPending }
                  if (senderBusy) {
                    queue.sendContent(user(TRANSFER_ME))
                    screeningTyped.await()
                  }
                  queue.close()
                }
              }
            }
          }
          .toList()
      }
    HangUpRun(events, connects, speechPendingAtClose)
  }

  @Test
  fun noTts_heldSpeech_isStoredBeforeTheReplyThatAnswersIt() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val turnStarted = CompletableDeferred<Unit>()
      val speak = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(
            listOf(modelText(ANSWER)),
            listOf(modelText(SECOND_ANSWER)),
            listOf(modelText(ANSWER)),
          )
        )
      // The first turn replies only once the user is mid-utterance.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (scripted.requests.isEmpty()) {
              turnStarted.complete(Unit)
              speak.await()
            }
            emitAll(scripted.generateContent(request, stream))
          }
        }
      val sessionService = InMemorySessionService()
      val runner =
        InMemoryRunner(
          agent =
            LlmAgent(
              name = "root_agent",
              model = CascadeLive(reasoner, partialTextStt(), tts = null),
            ),
          appName = APP,
          sessionService = sessionService,
        )
      queue.sendRealtime(audio(UTTERANCE))
      var finished = false

      coroutineScope {
        launch {
          turnStarted.await()
          queue.sendRealtime(audio(HELD_FIRST))
          queue.sendRealtime(audio(NEW_PARTIAL))
        }
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              if (event.inputTranscription?.text == NEW_PARTIAL) speak.complete(Unit)
              val reply = event.outputTranscription?.text.takeIf { !event.partial }
              // The second reply answers the held speech, and then the newer utterance finishes.
              if (!finished && reply == SECOND_ANSWER) {
                finished = true
                queue.sendRealtime(audio(NEW_FINAL))
              }
              !(finished && reply == ANSWER)
            }
            .toList()
        }
      }

      assertThat(sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored())
        .containsExactly(
          "in:$UTTERANCE",
          "out:$ANSWER",
          "in:$HELD_FIRST",
          "out:$SECOND_ANSWER",
          "in:$NEW_FINAL",
          "out:$ANSWER",
        )
        .inOrder()
    }

  @Test
  fun noTts_releasedHeldSpeech_startsNoSpeechWait() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val turnStarted = CompletableDeferred<Unit>()
      val heard = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(listOf(listOf(modelText(ANSWER)), listOf(modelText(TRANSFERRING))))
      // The first turn replies once the user's speech is held, so ending the turn releases it.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            if (scripted.requests.isEmpty()) {
              turnStarted.complete(Unit)
              heard.await()
            }
            emitAll(scripted.generateContent(request, stream))
          }
        }
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            emit(SttEvent.Transcript(text, partial = false))
            if (text == HELD_FIRST) heard.complete(Unit)
          }
        }
      }
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, tts = null),
          subAgents = listOf(childAgent(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))))),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio(UTTERANCE))
      var transferring: TimeSource.Monotonic.ValueTimeMark? = null

      coroutineScope {
        launch {
          turnStarted.await()
          queue.sendRealtime(audio(HELD_FIRST))
        }
        withTimeout(TIMEOUT) {
          val unused =
            runner
              .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
              .firstOrNull { event ->
                if (event.outputTranscription?.text == TRANSFERRING) {
                  transferring = transferring ?: TimeSource.Monotonic.markNow()
                }
                event.actions.transferToAgent == "child"
              }
        }
      }

      // No speech is in progress, so the transfer does not block on the speech wait.
      assertThat(transferring!!.elapsedNow()).isLessThan(SPEECH_WAIT_TIMEOUT / 2)
    }

  @Test
  fun callbackTransferRecordedAfterATypedTurnEndedTheSpeech_isDroppedForBlockedSpeech() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(listOf(call("get_weather", emptyMap())), listOf(modelText(TRANSFERRING))) +
            // The typed turn and drained final also start turns on the closing connection.
            List(4) { listOf(modelText(SECOND_ANSWER)) }
        )
      val childReasoner = ScriptedReasoner(List(2) { listOf(modelText(ANSWER)) })
      val inCallback = CompletableDeferred<Unit>()
      val typed = CompletableDeferred<Unit>()
      // The user types while the callback runs, before the callback records the transfer.
      val transferAfterTyping = AfterModelCallback { context, response ->
        if (response.outputTranscription?.text == TRANSFERRING) {
          inCallback.complete(Unit)
          typed.await()
          context.actions.transferToAgent = "child"
        }
        response
      }
      val model =
        ConnectionCapturingModel(CascadeLive(reasoner, partialsStt(partialsQueued), FakeTts()))
      val root =
        LlmAgent(
          name = "root_agent",
          model = model,
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferAfterTyping),
          beforeModelCallbacks = listOf(blockInput(WHAT_IS_IT)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      // The settle pause outlasts the final transcript, which the connection then drains.
      val config =
        RunConfig(
          streamingMode = StreamingMode.BIDI,
          live = LiveRunConfig(handoverDelay = 3.seconds),
        )
      var answeredBlock = false

      val events = coroutineScope {
        launch {
          inCallback.await()
          queue.sendContent(user(TRANSFER_ME))
          // The connection queues the typed turn's end marker before adding the turn.
          withTimeout(TIMEOUT) {
            while (
              model.connection.conversation().none { it.parts.any { p -> p.text == TRANSFER_ME } }
            ) {
              delay(10)
            }
          }
          typed.complete(Unit)
          queue.sendRealtime(audio(WHAT_IS_IT))
        }
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, config)
            .transformWhile { event ->
              emit(event)
              // Whichever agent runs after the block answers this typed turn.
              if (!answeredBlock && event.content?.parts?.any { it.text == BLOCKED } == true) {
                answeredBlock = true
                queue.sendContent(user(TRANSFER_ME))
              }
              val answered =
                answeredBlock && event.outputTranscription?.text == SECOND_ANSWER && !event.partial
              !answered && !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }
      }

      assertThat(events.mapNotNull { it.actions.transferToAgent }).isEmpty()
      assertThat(childReasoner.requests).isEmpty()
    }

  /**
   * Runs a listen-only `root_agent` that holds [heldFirst] during its first turn, then replies with
   * [TRANSFERRING] after a newer utterance starts so a callback transfer waits for that utterance.
   * The turn then ends and releases the held speech, or stays open if [turnStaysOpen]. [NEW_FINAL]
   * ends that utterance once the handled release leaves it in progress (or once the transfer is
   * read, if [turnStaysOpen]); with [cutAt], that happens only after a typed turn sent at the first
   * matching event ends the wait, and [NEW_FINAL] must arrive within the 2-second settle pause to
   * be drained. With [records], the run saves its audio.
   */
  private suspend fun runHeldSpeechReleasedWhileATransferWaits(
    screen: BeforeModelCallback,
    turnStaysOpen: Boolean = false,
    cutAt: ((Event) -> Boolean)? = null,
    typeAfterBlock: Boolean = false,
    heldFirst: String = HELD_FIRST,
    records: Boolean = false,
  ): RootRun = coroutineScope {
    val queue = LiveRequestQueue()
    val turnStarted = CompletableDeferred<Unit>()
    val speak = CompletableDeferred<Unit>()
    val scripted =
      ScriptedReasoner(
        // The closing connection also answers the held input, newer utterance, and typed turn.
        listOf(listOf(modelText(TRANSFERRING))) + List(6) { listOf(modelText(SECOND_ANSWER)) }
      )
    // The first turn replies only after the user is mid-utterance.
    val reasoner =
      object : Model by scripted {
        override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
          val first = scripted.requests.isEmpty()
          if (first) {
            turnStarted.complete(Unit)
            speak.await()
          }
          emitAll(scripted.generateContent(request, stream))
          if (first && turnStaysOpen) awaitCancellation()
        }
      }
    val childReasoner = ScriptedReasoner(List(2) { listOf(modelText(ANSWER)) })
    val sessionService = InMemorySessionService()
    val model = ConnectionCapturingModel(CascadeLive(reasoner, partialTextStt(), tts = null))
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        subAgents = listOf(childAgent(childReasoner)),
        afterModelCallbacks = listOf(transferToChildOnTransferring()),
        beforeModelCallbacks = listOf(screen),
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(UTTERANCE))
    // The settle pause outlasts the final transcript, which the connection then drains.
    val live =
      LiveRunConfig(
        handoverDelay = if (cutAt != null) 2.seconds else 100.milliseconds,
        saveLiveBlob = records,
      )
    val finalAt: (Event) -> Boolean =
      if (turnStaysOpen) { event -> event.outputTranscription?.text == TRANSFERRING }
      else { event -> event.inputTranscription?.text == heldFirst }
    var cut = false
    var spoke = false
    var typed = false
    // During the open turn, an utterance is held and then a newer one starts.
    launch {
      turnStarted.await()
      queue.sendRealtime(audio(heldFirst))
      queue.sendRealtime(audio(NEW_PARTIAL))
    }

    val events =
      withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI, live = live))
          .transformWhile { event ->
            emit(event)
            if (event.inputTranscription?.text == NEW_PARTIAL) speak.complete(Unit)
            if (!cut && cutAt?.invoke(event) == true) {
              cut = true
              spoke = true
              queue.sendContent(user(TRANSFER_ME))
              launch {
                // Wait until the typed turn ends the speech the transfer awaited.
                waitUntil { !model.connection.speechPending }
                queue.sendRealtime(audio(NEW_FINAL))
              }
            }
            if (!spoke && finalAt(event)) {
              spoke = true
              if (turnStaysOpen) {
                queue.sendRealtime(audio(NEW_FINAL))
              } else {
                launch {
                  // Speaks only if the handled release left the newer utterance in progress.
                  model.connection.settle()
                  if (model.connection.speechPending) queue.sendRealtime(audio(NEW_FINAL))
                }
              }
            }
            // A typed turn receives a reply from whichever agent runs once the wait ends.
            val blockEnded =
              typeAfterBlock && event.content?.parts?.any { it.text == BLOCKED } == true
            if (!typed && (blockEnded || event.actions.transferToAgent == "child")) {
              typed = true
              queue.sendContent(user(TRANSFER_ME))
            }
            val answered =
              typed && event.outputTranscription?.text == SECOND_ANSWER && !event.partial
            !answered && !(event.author == "child" && event.turnComplete)
          }
          .toList()
      }
    RootRun(
      events,
      sessionService.getSession(SessionKey(APP, USER, SESSION))!!,
      scripted.requests.toList(),
      childReasoner.requests.toList(),
    )
  }

  /** Before-model callback that blocks with [BLOCKED] whenever user input contains [text]. */
  private fun blockContaining(text: String) = BeforeModelCallback { _, request ->
    val input = request.contents.singleOrNull()?.parts?.firstNotNullOfOrNull { it.text }
    if (input?.contains(text) == true) {
      CallbackChoice.Break(
        LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = BLOCKED))))
      )
    } else {
      CallbackChoice.Continue(request)
    }
  }

  /** Speech-to-text that reports [NEW_PARTIAL] as partial and all other transcripts as final. */
  private fun partialTextStt(emitted: (String) -> Unit = {}) = SpeechToText { audio ->
    flow {
      audio.collect { chunk ->
        val text = chunk.blob.data!!.decodeToString()
        emit(
          SttEvent.Transcript(text.takeUnless { it == EMPTY_FINAL }.orEmpty(), text == NEW_PARTIAL)
        )
        emitted(text)
      }
    }
  }

  @Test
  fun noTts_heldSpeechWhenTheCallerHangsUpMidUtterance_isStoredInOrder() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val turnStarted = CompletableDeferred<Unit>()
      val speak = CompletableDeferred<Unit>()
      val scripted = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      // The first turn answers once the user has started a newer utterance that never finishes.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            turnStarted.complete(Unit)
            speak.await()
            emitAll(scripted.generateContent(request, stream))
          }
        }
      val sessionService = InMemorySessionService()
      val runner =
        InMemoryRunner(
          agent =
            LlmAgent(
              name = "root_agent",
              model = CascadeLive(reasoner, partialTextStt(), tts = null),
            ),
          appName = APP,
          sessionService = sessionService,
        )
      queue.sendRealtime(audio(UTTERANCE))

      coroutineScope {
        launch {
          turnStarted.await()
          queue.sendRealtime(audio(HELD_FIRST))
          queue.sendRealtime(audio(NEW_PARTIAL))
        }
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .onEach { event ->
              if (event.inputTranscription?.text == NEW_PARTIAL) speak.complete(Unit)
              // Ending the turn released the held speech; the caller hangs up mid-utterance.
              if (event.outputTranscription?.text == ANSWER && !event.partial) queue.close()
            }
            .toList()
        }
      }

      val stored = sessionService.getSession(SessionKey(APP, USER, SESSION))!!.stored()
      assertThat(stored).containsAtLeast("in:$UTTERANCE", "out:$ANSWER", "in:$HELD_FIRST").inOrder()
    }

  @Test
  fun noTts_speechHeldBeforeACallbackTransfer_doesNotDropItWhenAPartialOnlySegmentEnds() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val turnStarted = CompletableDeferred<Unit>()
      val speak = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(listOf(modelText(TRANSFERRING))) + List(3) { listOf(modelText(SECOND_ANSWER)) }
        )
      // The first turn speaks once the user is mid-utterance, then stays open so speech is held.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
            val first = scripted.requests.isEmpty()
            if (first) {
              turnStarted.complete(Unit)
              speak.await()
            }
            emitAll(scripted.generateContent(request, stream))
            if (first) awaitCancellation()
          }
        }
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            emit(
              SttEvent.Transcript(if (text == PARTIAL_ONLY) "wait" else text, text == PARTIAL_ONLY)
            )
          }
        }
      }
      val childReasoner = ScriptedReasoner(List(2) { listOf(modelText(ANSWER)) })
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, stt, tts = null),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          beforeModelCallbacks = listOf(blockInput(HELD_FIRST)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio(UTTERANCE))
      var ended = false
      var typed = false

      val events = coroutineScope {
        // The held speech precedes the transfer; the speech the transfer awaits has no words.
        launch {
          turnStarted.await()
          queue.sendRealtime(audio(HELD_FIRST))
          queue.sendRealtime(RealtimeInput.ActivityEnd)
          queue.sendRealtime(audio(PARTIAL_ONLY))
        }
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .transformWhile { event ->
              emit(event)
              if (event.inputTranscription?.text == "wait") speak.complete(Unit)
              if (!ended && event.outputTranscription?.text == TRANSFERRING) {
                ended = true
                queue.sendRealtime(RealtimeInput.ActivityEnd)
              }
              // Whichever agent runs after the block answers this typed turn.
              if (!typed && event.content?.parts?.any { it.text == BLOCKED } == true) {
                typed = true
                queue.sendContent(user(TRANSFER_ME))
              }
              val answered =
                typed && event.outputTranscription?.text == SECOND_ANSWER && !event.partial
              !answered && !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }
      }

      assertThat(events.any { it.content?.parts?.any { p -> p.text == BLOCKED } == true }).isTrue()
      assertThat(events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
    }

  @Test
  fun callbackTransferWhoseSpeechPassed_survivesSpeechBlockedDuringTheSettlePause() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      val partialsQueued = CompletableDeferred<Unit>()
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(call("get_weather", emptyMap())),
            listOf(modelText(TRANSFERRING)),
            listOf(modelText(SECOND_ANSWER)),
          )
        )
      val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(reasoner, partialsStt(partialsQueued), FakeTts()),
          tools = listOf(toolHeldForPartials(queue, partialsQueued)),
          subAgents = listOf(childAgent(childReasoner)),
          afterModelCallbacks = listOf(transferToChildOnTransferring()),
          beforeModelCallbacks = listOf(blockInput(FOLLOW_UP)),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      queue.sendRealtime(audio(CALL_THE_TOOL))
      // The settle pause leaves time to speak again after the reading stops.
      val config =
        RunConfig(
          streamingMode = StreamingMode.BIDI,
          live = LiveRunConfig(handoverDelay = 2.seconds),
        )
      var sentFinal = false
      var spoke = false
      var typed = false

      val events =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, config)
            .transformWhile { event ->
              emit(event)
              if (!sentFinal && event.outputTranscription?.text == TRANSFERRING) {
                sentFinal = true
                queue.sendRealtime(audio(WHAT_IS_IT))
              }
              // The speech the transfer awaited passed, so this arrives during the settle pause.
              if (!spoke && event.inputTranscription?.text == WHAT_IS_IT) {
                spoke = true
                queue.sendRealtime(audio(FOLLOW_UP))
              }
              // Whichever agent runs after the block answers this typed turn.
              if (!typed && event.content?.parts?.any { it.text == BLOCKED } == true) {
                typed = true
                queue.sendContent(user(TRANSFER_ME))
              }
              val answered = event.outputTranscription?.text == SECOND_ANSWER && !event.partial
              !answered && !(event.author == "child" && event.turnComplete)
            }
            .toList()
        }

      assertThat(events.any { it.content?.parts?.any { p -> p.text == BLOCKED } == true }).isTrue()
      assertThat(events.mapNotNull { it.actions.transferToAgent }).containsExactly("child")
      assertThat(childReasoner.requests).isNotEmpty()
    }

  /** Before-model callback that blocks the user input [text] with the reply [BLOCKED]. */
  private fun blockInput(text: String) = BeforeModelCallback { _, request ->
    if (request.contents.singleOrNull()?.parts?.firstNotNullOfOrNull { it.text } == text) {
      CallbackChoice.Break(
        LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = BLOCKED))))
      )
    } else {
      CallbackChoice.Continue(request)
    }
  }

  /** After-model callback that replaces the output [BAD_WORDS] with [BLOCKED]. */
  private fun blockBadWords() = AfterModelCallback { _, response ->
    if (response.outputTranscription?.text == BAD_WORDS) {
      response.copy(outputTranscription = Transcription(text = BLOCKED, finished = true))
    } else {
      response
    }
  }

  /** Result of [speakWhileRootThinks]: the run and the requests each agent's reasoner received. */
  private class RootRun(
    val events: List<Event>,
    val session: Session,
    val rootRequests: List<LlmRequest>,
    val childRequests: List<LlmRequest>,
  )

  /**
   * Runs a listen-only `root_agent` with a `child` sub-agent through `Runner.runLive`, speaking
   * [followUps] while the root's first turn is held before answering (with no speech onset and with
   * partials only for [PARTIAL_ONLY] or [PARTIAL_THEN_FINAL]). The first turn then answers with
   * [firstTurn] or fails with [failure], and later turns answer with [laterTurns]; the root offers
   * [tools], and the run ends at the first event accepted by [until]. When [firstTurn] is null, the
   * caller closes the queue instead.
   */
  private suspend fun speakWhileRootThinks(
    firstTurn: List<LlmResponse>?,
    laterTurns: List<List<LlmResponse>> = emptyList(),
    afterModelCallbacks: List<AfterModelCallback> = emptyList(),
    followUps: List<String> = listOf(FOLLOW_UP),
    failure: Exception? = null,
    tools: List<BaseTool> = emptyList(),
    beforeToolCallbacks: List<BeforeToolCallback> = emptyList(),
    queue: LiveRequestQueue = LiveRequestQueue(),
    until: (Event) -> Boolean = { it.author == "child" && it.turnComplete },
  ): RootRun = coroutineScope {
    val thinking = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val reasoner = ScriptedReasoner(listOfNotNull(firstTurn) + laterTurns)
    val heldReasoner =
      object : Model by reasoner {
        override fun generateContent(request: LlmRequest, stream: Boolean) = flow {
          val first = reasoner.requests.isEmpty()
          thinking.complete(Unit)
          release.await()
          if (first && failure != null) throw failure
          emitAll(reasoner.generateContent(request, stream))
        }
      }
    val followUpsHeard = CompletableDeferred<Unit>()
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          val text = chunk.blob.data!!.decodeToString()
          if (text == PARTIAL_ONLY) {
            emit(SttEvent.Transcript("wait", partial = true))
          } else if (text == PARTIAL_THEN_FINAL) {
            emit(SttEvent.Transcript("and", partial = true))
            emit(SttEvent.Transcript(FOLLOW_UP, partial = false))
          } else {
            emit(SttEvent.Transcript(text, partial = false))
          }
          if (text == followUps.last()) followUpsHeard.complete(Unit)
        }
      }
    }
    val model = ConnectionCapturingModel(CascadeLive(heldReasoner, stt, tts = null))
    val childReasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
    val sessionService = InMemorySessionService()
    val root =
      LlmAgent(
        name = "root_agent",
        model = model,
        tools = tools,
        subAgents = listOf(childAgent(childReasoner)),
        afterModelCallbacks = afterModelCallbacks,
        beforeToolCallbacks = beforeToolCallbacks,
      )
    val runner = InMemoryRunner(agent = root, appName = APP, sessionService = sessionService)
    queue.sendRealtime(audio(UTTERANCE))
    launch {
      withTimeout(TIMEOUT) { thinking.await() }
      // Each follow-up is its own segment, so a partial-only follow-up ends with its segment.
      for (followUp in followUps) {
        queue.sendRealtime(audio(followUp))
        queue.sendRealtime(RealtimeInput.ActivityEnd)
      }
      withTimeout(TIMEOUT) { followUpsHeard.await() }
      model.connection.settle()
      if (firstTurn == null) queue.close() else release.complete(Unit)
    }
    val events = mutableListOf<Event>()
    withTimeout(TIMEOUT) {
      val unused =
        runner.runLive(USER, SESSION, queue, audioConfig()).firstOrNull { event ->
          events += event
          until(event)
        }
    }
    RootRun(
      events,
      sessionService.getSession(SessionKey(APP, USER, SESSION))!!,
      reasoner.requests.toList(),
      childReasoner.requests.toList(),
    )
  }

  @Test
  fun receive_reportsCloseInsteadOfSpinning() =
    runBlocking<Unit> {
      val connection = connect(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))))

      connection.closeSession()

      // An empty collection is how a connection reports its end; it must stay that way.
      withTimeout(2.seconds) { repeat(3) { assertThat(connection.receive().toList()).isEmpty() } }
    }

  @Test
  fun sttFailure_isRaisedFromRunLive() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      // Fails on the first audio, as an STT rejecting a bad API key does.
      val failingStt = SpeechToText { audio ->
        flow { audio.collect { throw IllegalStateException("invalid API key") } }
      }
      val agent =
        LlmAgent(name = "root_agent", model = CascadeLive(reasoner, failingStt, FakeTts()))
      val runner = InMemoryRunner(agent = agent, appName = APP)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(UTTERANCE))

      val error =
        assertFailsWith<IllegalStateException> {
          withTimeout(TIMEOUT) { runner.runLive(USER, SESSION, queue, audioConfig()).toList() }
        }

      assertThat(error).hasMessageThat().isEqualTo("invalid API key")
      assertThat(reasoner.requests).isEmpty()
    }

  @Test
  fun timeoutInsideTheStt_isRaisedFromRunLive() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      // A timeout is a cancellation, but not the connection's, so it must not end the run cleanly.
      val timingOutStt = SpeechToText { audio ->
        flow { audio.collect { withTimeout(1.milliseconds) { awaitCancellation() } } }
      }
      val agent =
        LlmAgent(name = "root_agent", model = CascadeLive(reasoner, timingOutStt, FakeTts()))
      val runner = InMemoryRunner(agent = agent, appName = APP)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(UTTERANCE))

      val error =
        assertFailsWith<IllegalStateException> {
          withTimeout(TIMEOUT) { runner.runLive(USER, SESSION, queue, audioConfig()).toList() }
        }

      assertThat(error).hasMessageThat().isEqualTo("The speech-to-text stage was cancelled.")
      assertThat(reasoner.requests).isEmpty()
    }

  @Test
  fun subAgent_repliesRightAfterAnAgentTransfer() =
    runBlocking<Unit> {
      val rootReasoner =
        ScriptedReasoner(listOf(listOf(call("transfer_to_agent", mapOf("agent_name" to "helper")))))
      val helperReasoner = ScriptedReasoner(listOf(listOf(modelText("Helper here."))))
      val helper =
        LlmAgent(name = "helper", model = CascadeLive(helperReasoner, FakeStt(), FakeTts()))
      val root =
        LlmAgent(
          name = "root_agent",
          model = CascadeLive(rootReasoner, FakeStt(), FakeTts()),
          subAgents = listOf(helper),
        )
      val runner = InMemoryRunner(agent = root, appName = APP)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(UTTERANCE))

      val helperEvents =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, audioConfig())
            .transformWhile { event ->
              if (event.author == "helper") emit(event)
              !(event.author == "helper" && event.turnComplete)
            }
            .toList()
        }

      assertThat(helperEvents.spoken()).isEqualTo("Helper here.")
      // One request, before the user said anything else, ending with the quoted transfer.
      val replayed = helperReasoner.requests.single().replayed()
      assertThat(replayed.first()).isEqualTo("user:$UTTERANCE")
      assertThat(replayed.last()).startsWith("user:")
      assertThat(replayed.last()).contains("transfer_to_agent")
    }

  @Test
  fun agentTransfer_startsNoReasoningTurnForTheTransfersAnswer() =
    runBlocking<Unit> {
      val root = TransferRoot(call("transfer_to_agent", mapOf("agent_name" to "helper")))

      val events = root.runUntil { it.author == "helper" && it.turnComplete }

      root.assertHandedOverWithoutReplying(events)
    }

  @Test
  fun followUpTypedDuringATransfer_isAnsweredByTheNextAgentOnly() =
    runBlocking<Unit> {
      val queue = LiveRequestQueue()
      // Queued while the transfer runs, so the root's connection receives it before the answer.
      val typeFollowUp = BeforeToolCallback { _, tool, args ->
        if (tool.name == "transfer_to_agent") queue.sendContent(user(FOLLOW_UP))
        CallbackChoice.Continue(args)
      }
      val root =
        TransferRoot(
          call("transfer_to_agent", mapOf("agent_name" to "helper")),
          beforeToolCallbacks = listOf(typeFollowUp),
          queue = queue,
        )

      val events = root.runUntil { it.author == "helper" && it.turnComplete }

      root.assertHandedOverWithoutReplying(events)
      assertThat(root.helperReasoner.requests.single().replayed()).contains("user:$FOLLOW_UP")
    }

  @Test
  fun transferBesideAnotherCall_startsNoReasoningTurnForTheAnswers() =
    runBlocking<Unit> {
      val calls =
        LlmResponse(
          content =
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(functionCall = FunctionCall(id = "fc-1", name = "get_weather")),
                  Part(
                    functionCall =
                      FunctionCall(
                        id = "fc-2",
                        name = "transfer_to_agent",
                        args = mapOf("agent_name" to "helper"),
                      )
                  ),
                ),
            )
        )
      val root = TransferRoot(calls, tools = listOf(weatherTool()))

      val events = root.runUntil { it.author == "helper" && it.turnComplete }

      root.assertHandedOverWithoutReplying(events)
    }

  @Test
  fun customToolTransfer_startsNoReasoningTurnForItsAnswer() =
    runBlocking<Unit> {
      val route =
        DummyTool(name = "route", declares = true) { context, _ ->
          context.actions.transferToAgent = "helper"
          "routed"
        }
      val root = TransferRoot(call("route", emptyMap()), tools = listOf(route))

      val events = root.runUntil { it.author == "helper" && it.turnComplete }

      root.assertHandedOverWithoutReplying(events)
    }

  @Test
  fun longRunningToolTransfer_startsNoReasoningTurnForItsAnswer() =
    runBlocking<Unit> {
      val route =
        DummyTool(name = "route", isLongRunning = true, declares = true) { context, _ ->
          context.actions.transferToAgent = "helper"
          "routed"
        }
      val root = TransferRoot(call("route", emptyMap()), tools = listOf(route))

      val events = root.runUntil { it.author == "helper" && it.turnComplete }

      root.assertHandedOverWithoutReplying(events)
    }

  @Test
  fun transferRefusedByCallback_isAnswered() =
    runBlocking<Unit> {
      val refuse = BeforeToolCallback { _, tool, args ->
        if (tool.name == "transfer_to_agent") CallbackChoice.Break(mapOf("error" to "not allowed"))
        else CallbackChoice.Continue(args)
      }
      val root =
        TransferRoot(
          call("transfer_to_agent", mapOf("agent_name" to "helper")),
          beforeToolCallbacks = listOf(refuse),
        )

      val events = root.runUntil { it.author == "root_agent" && it.turnComplete }

      assertThat(events.spoken()).isEqualTo(TransferRoot.REPLY)
      assertThat(root.helperReasoner.requests).isEmpty()
    }

  @Test
  fun transferWithoutAgentName_isAnswered() =
    runBlocking<Unit> {
      val root = TransferRoot(call("transfer_to_agent", emptyMap()))

      val events = root.runUntil { it.author == "root_agent" && it.turnComplete }

      assertThat(events.spoken()).isEqualTo(TransferRoot.REPLY)
      assertThat(root.helperReasoner.requests).isEmpty()
    }

  @Test
  fun taskCompleted_startsNoReasoningTurnForItsAnswer() =
    runBlocking<Unit> {
      val firstReasoner =
        ScriptedReasoner(
          listOf(listOf(call("task_completed", emptyMap())), listOf(modelText("Wasted speech.")))
        )
      val firstTts = FakeTts()
      val secondReasoner = ScriptedReasoner(listOf(listOf(modelText("Step two."))))
      val steps =
        SequentialAgent(
          name = "steps",
          subAgents =
            listOf(
              LlmAgent(name = "first", model = CascadeLive(firstReasoner, FakeStt(), firstTts)),
              LlmAgent(name = "second", model = CascadeLive(secondReasoner, FakeStt(), FakeTts())),
            ),
        )
      val runner = InMemoryRunner(agent = steps, appName = APP)
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio(UTTERANCE))

      val events =
        withTimeout(TIMEOUT) {
          runner
            .runLive(USER, SESSION, queue, audioConfig())
            .transformWhile { event ->
              emit(event)
              !(event.author == "second" && event.turnComplete)
            }
            .toList()
        }

      assertThat(firstReasoner.requests).hasSize(1)
      assertThat(firstTts.synthesized).isEmpty()
      assertThat(events.filter { it.author == "second" }.spoken()).isEqualTo("Step two.")
    }

  /** A connection driven directly, its coroutines on the test's thread. */
  private suspend fun connect(
    reasoner: Model,
    stt: SpeechToText = FakeStt(),
    tts: TextToSpeech? = FakeTts(),
    request: LlmRequest = LlmRequest(),
  ): CascadeLiveConnection =
    CascadeLiveConnection(request, reasoner, stt, tts, currentCoroutineContext())

  /** The id of the function call that ended the turn captured in these responses. */
  private fun List<LlmResponse>.callId(): String =
    checkNotNull(last().content?.parts?.firstNotNullOfOrNull { it.functionCall?.id })

  private fun weatherResponse(id: String? = null, scheduling: FunctionResponseScheduling? = null) =
    Part(
      functionResponse =
        FunctionResponse(
          name = "get_weather",
          response = mapOf("result" to ANSWER),
          id = id,
          scheduling = scheduling,
        )
    )

  /** One model turn calling each of [names] in parallel, with ids `fc-1`, `fc-2`, and so on. */
  private fun parallelCalls(vararg names: String) =
    LlmResponse(
      content =
        Content(
          role = Role.MODEL,
          parts =
            names.mapIndexed { i, name ->
              Part(functionCall = FunctionCall(id = "fc-${i + 1}", name = name))
            },
        )
    )

  private fun Content.replayedParts(): List<String> = LlmRequest(contents = listOf(this)).replayed()

  private fun jobResponse() =
    Part(
      functionResponse = FunctionResponse(name = "start_job", response = mapOf("status" to "done"))
    )

  /**
   * Wraps a [CascadeLive] and retains its last connection, returning it unwrapped so the live flow
   * recognizes it.
   */
  private class ConnectionCapturingModel(private val delegate: Model) : Model by delegate {
    lateinit var connection: CascadeLiveConnection

    override suspend fun connect(request: LlmRequest): LiveConnection =
      (delegate.connect(request) as CascadeLiveConnection).also { connection = it }
  }

  /** Wraps a [CascadeLive], counting the histories its connections are seeded with. */
  private class HistoryCountingModel(private val delegate: Model) : Model by delegate {
    var historiesSent = 0

    override suspend fun connect(request: LlmRequest): LiveConnection {
      val connection = delegate.connect(request)
      return object : LiveConnection by connection {
        override suspend fun sendHistory(history: List<Content>) {
          historiesSent++
          connection.sendHistory(history)
        }
      }
    }
  }

  /**
   * Forwards each dispatch to [loop], a single-threaded event loop, and returns itself from
   * [limitedParallelism] so the connection's serial dispatcher runs each step as a separate task.
   * This lets tests queue other steps in between.
   */
  private class OneStepPerDispatch(private val loop: CoroutineDispatcher) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) =
      loop.dispatch(context, block)

    override fun limitedParallelism(parallelism: Int, name: String?): CoroutineDispatcher = this
  }

  /**
   * A `root_agent` on CascadeLive with a `helper` sub-agent. The root's model ends its first turn
   * with [calls] and would return [REPLY] if called again.
   */
  private class TransferRoot(
    calls: LlmResponse,
    tools: List<BaseTool> = emptyList(),
    beforeToolCallbacks: List<BeforeToolCallback> = emptyList(),
    private val queue: LiveRequestQueue = LiveRequestQueue(),
  ) {
    val rootReasoner = ScriptedReasoner(listOf(listOf(calls), listOf(modelText(REPLY))))
    val rootTts = FakeTts()
    val helperReasoner = ScriptedReasoner(listOf(listOf(modelText(HELPER_REPLY))))
    private val runner =
      InMemoryRunner(
        agent =
          LlmAgent(
            name = "root_agent",
            model = CascadeLive(rootReasoner, FakeStt(), rootTts),
            tools = tools,
            beforeToolCallbacks = beforeToolCallbacks,
            subAgents =
              listOf(
                LlmAgent(name = "helper", model = CascadeLive(helperReasoner, FakeStt(), FakeTts()))
              ),
          ),
        appName = APP,
      )

    /** Runs the user's utterance through `Runner.runLive` up to the first event matching [end]. */
    suspend fun runUntil(end: (Event) -> Boolean): List<Event> {
      queue.sendRealtime(audio(UTTERANCE))
      return withTimeout(TIMEOUT) {
        runner
          .runLive(USER, SESSION, queue, audioConfig())
          .transformWhile { event ->
            emit(event)
            !end(event)
          }
          .toList()
      }
    }

    /**
     * Asserts that the helper replied, the root's model received one request, and its TTS
     * synthesized nothing.
     */
    fun assertHandedOverWithoutReplying(events: List<Event>) {
      // The handover pause has elapsed, so a turn for the handover's answer would have started.
      assertThat(rootReasoner.requests).hasSize(1)
      assertThat(rootTts.synthesized).isEmpty()
      assertThat(events.filter { it.author == "helper" }.spoken()).isEqualTo(HELPER_REPLY)
    }

    companion object {
      const val REPLY = "I cannot transfer you."
      const val HELPER_REPLY = "Helper here."
    }
  }

  companion object {
    private const val APP = "app"
    private const val USER = "u"
    private const val SESSION = "s"
    private const val MAX_EVENTS = 20
    private const val FOLLOW_UP = "and tomorrow"
    private const val SPOKEN_FOLLOW_UP = "and the day after"
    private const val AND_FRIDAY = "and Friday"
    private const val BAD_WORDS = "Bad words."
    private const val BLOCKED = "Blocked."
    /** Audio that the root's test speech-to-text reads as a single partial transcript only. */
    private const val PARTIAL_ONLY = "<partial only>"
    /** Audio that makes the test speech-to-text fail. */
    private const val STT_FAILS = "<stt fails>"
    /**
     * Audio that the root's test speech-to-text reads as a partial transcript, then [FOLLOW_UP] as
     * final.
     */
    private const val PARTIAL_THEN_FINAL = "<partial then final>"
    private const val SECOND_ANSWER = "Rain on both."
    /** What a model that requires every call answered at once gets for a call still running. */
    private val PENDING_RESULT = mapOf("status" to "pending")
    private const val CALL_THE_TOOL = "call the tool"
    private const val WHAT_IS_IT = "what is it"
    private const val TRANSFERRING = "Transferring."
    private const val HOLD_ON = "Hold on."
    private const val LET_ME_CHECK = "Let me check. "
    /** Audio that the barge-in test's speech-to-text reads as speech onset, then a final. */
    private const val BARGE_IN = "<barge in>"
    private const val TRANSFER_ME = "transfer me"
    private const val SCREENING_FAILED = "screening failed"
    /** Audio that the test speech-to-text reads as speech onset and two partial transcripts. */
    private const val PARTIALS = "<partials>"
    private const val MORE_PARTIALS = "<more partials>"
    private const val MORE_PARTIAL_TEXT = "what is i"
    private const val HELD_FIRST = "it is cold"
    private const val NEW_PARTIAL = "and"
    private const val NEW_FINAL = "and on Friday"
    private const val EMPTY_FINAL = "<empty final>"

    private fun audioConfig() =
      RunConfig(
        streamingMode = StreamingMode.BIDI,
        live = LiveRunConfig(responseModalities = listOf(Modality.AUDIO)),
      )

    /** The audio payloads a client would have played, as text. */
    private fun List<Event>.audioParts(): List<String> =
      flatMap { it.content?.parts.orEmpty() }.mapNotNull { it.inlineData?.data?.decodeToString() }

    /** Everything the TTS voiced, from the partial per-sentence transcriptions. */
    private fun List<Event>.spoken(): String =
      filter { it.outputTranscription != null && it.partial }
        .joinToString("") { it.outputTranscription?.text.orEmpty() }

    /** Each output transcription as (text, finished, partial). */
    private fun List<Event>.outputTranscriptions(): List<Triple<String?, Boolean?, Boolean>> =
      mapNotNull { event ->
        event.outputTranscription?.let { Triple(it.text, it.finished, event.partial) }
      }

    /** The stored session as input and output transcriptions, calls, and responses, in order. */
    private fun Session.stored(): List<String> = events.flatMap { event ->
      listOfNotNull(
        event.inputTranscription?.takeIf { it.finished == true }?.let { "in:${it.text}" },
        event.outputTranscription?.takeIf { it.finished == true }?.let { "out:${it.text}" },
      ) +
        event.functionCalls().map { "call:${it.name}" } +
        event.functionResponses().map { "response:${it.name}" }
    }

    private fun Content?.hasMedia(): Boolean =
      this?.parts?.any { it.fileData != null || it.inlineData != null } == true
  }
}
