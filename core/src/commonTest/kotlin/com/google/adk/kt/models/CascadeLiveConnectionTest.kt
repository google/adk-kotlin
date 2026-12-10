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

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LiveRunConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.nonBlockingTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Modality
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.adk.kt.types.Tool
import com.google.common.truth.Truth.assertThat
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
    tts: TextToSpeech,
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
  private fun childAgent(reasoner: Model) =
    LlmAgent(
      name = "child",
      description = "Answers follow-ups.",
      model = CascadeLive(reasoner, FakeStt(), FakeTts()),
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
      assertThat(received.none { it.interrupted == true }).isTrue()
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
      assertThat(received.none { it.interrupted == true }).isTrue()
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
  fun userTurnWhileANonBlockingCallIsPending_followsTheResponse() =
    runBlocking<Unit> { assertFollowUpWaitsForTheResponse(nonBlockingWeatherRequest()) }

  /**
   * Checks that [FOLLOW_UP], spoken while the `get_weather` call offered by [request] awaits its
   * response, does not start a turn and then follows the response.
   */
  private suspend fun assertFollowUpWaitsForTheResponse(request: LlmRequest) {
    val reasoner = ScriptedReasoner(listOf(listOf(call("get_weather", emptyMap()))))
    val connection = connect(reasoner, request = request)

    connection.sendContent(user(UTTERANCE))
    val callId = connection.drainTurn().callId()
    connection.sendRealtime(audio(FOLLOW_UP))
    connection.settle()
    val requestsBeforeTheResponse = reasoner.requests.size
    connection.sendContent(Content(role = Role.USER, parts = listOf(weatherResponse(callId))))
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
  fun speechDuringABackgroundTool_followsTheToolsAnswer() =
    runBlocking<Unit> { assertSpeechDuringASlowCallFollowsItsAnswer(behavior = null) }

  @Test
  fun speechDuringANonBlockingTool_followsTheToolsAnswer() =
    runBlocking<Unit> { assertSpeechDuringASlowCallFollowsItsAnswer(Behavior.NON_BLOCKING) }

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

  /**
   * Says [FOLLOW_UP] through `Runner.runLive` while `slow_tool`, declared with [behavior], runs in
   * the background, and verifies that the speech starts no turn and is handled after the tool's
   * answer.
   */
  private suspend fun assertSpeechDuringASlowCallFollowsItsAnswer(behavior: Behavior?) {
    val slow = GatedTool("slow_tool", behavior)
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

      assertThat(run.events.none { it.interrupted }).isTrue()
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
    tts: TextToSpeech = FakeTts(),
    request: LlmRequest = LlmRequest(),
  ): CascadeLiveConnection =
    CascadeLiveConnection(request, reasoner, stt, tts, currentCoroutineContext())

  /** The id of the function call that ended the turn captured in these responses. */
  private fun List<LlmResponse>.callId(): String =
    checkNotNull(last().content?.parts?.firstNotNullOfOrNull { it.functionCall?.id })

  private fun weatherResponse(id: String? = null) =
    Part(
      functionResponse =
        FunctionResponse(name = "get_weather", response = mapOf("result" to ANSWER), id = id)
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
    private const val CALL_THE_TOOL = "call the tool"
    private const val WHAT_IS_IT = "what is it"
    private const val TRANSFERRING = "Transferring."
    private const val HOLD_ON = "Hold on."
    private const val TRANSFER_ME = "transfer me"
    /** Audio that the test speech-to-text reads as speech onset and two partial transcripts. */
    private const val PARTIALS = "<partials>"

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

    private fun Content?.hasMedia(): Boolean =
      this?.parts?.any { it.fileData != null || it.inlineData != null } == true
  }
}
