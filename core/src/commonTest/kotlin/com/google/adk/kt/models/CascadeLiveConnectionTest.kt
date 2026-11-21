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
import com.google.adk.kt.agents.LiveRunConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Modality
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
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
          audio.collect { blob ->
            mimeTypes += blob.mimeType
            emit(SttEvent.Transcript(blob.data!!.decodeToString(), partial = false))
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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
      // Long enough for a started turn to reach the reasoner.
      delay(100.milliseconds)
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

  private fun jobResponse() =
    Part(
      functionResponse = FunctionResponse(name = "start_job", response = mapOf("status" to "done"))
    )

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

  companion object {
    private const val APP = "app"
    private const val USER = "u"
    private const val SESSION = "s"
    private const val MAX_EVENTS = 20
    private const val FOLLOW_UP = "and tomorrow"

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
