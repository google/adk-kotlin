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

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.CascadeLive
import com.google.adk.kt.models.CascadeLiveConnection
import com.google.adk.kt.models.FakeStt
import com.google.adk.kt.models.FakeTts
import com.google.adk.kt.models.LiveConnection
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.models.ScriptedReasoner
import com.google.adk.kt.models.SingleCollectorLiveConnection
import com.google.adk.kt.models.SpeechToText
import com.google.adk.kt.models.SttEvent
import com.google.adk.kt.models.audio
import com.google.adk.kt.models.call
import com.google.adk.kt.models.hasCall
import com.google.adk.kt.models.modelText
import com.google.adk.kt.models.replayed
import com.google.adk.kt.models.settle
import com.google.adk.kt.models.shortResponseTurns
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Covers [CascadeLive] as a workflow node: what context reaches its text model, and how a chat node
 * delegates to a task agent.
 */
class CascadeLiveWorkflowTest {

  @Test
  fun cascadeTaskNode_receivesNodeInputAndTurns() =
    runBlocking<Unit> {
      val reasoner =
        ScriptedReasoner(
          listOf(
            listOf(modelText("Opening.")),
            listOf(modelText("Reply one.")),
            listOf(finishTask()),
          )
        )

      val events = runWorkflow(buildWorkflow(cascade(reasoner)), listOf("turn one", "turn two"))

      assertThat(events.mapNotNull { it.output }.last()).isEqualTo(mapOf("result" to "voice_done"))
      assertThat(reasoner.requests.map { it.contents.summarized() })
        .containsExactly(
          // Answered before the user said anything.
          listOf(NODE_INPUT_TURN),
          listOf(NODE_INPUT_TURN, "model: Opening.", "user: turn one"),
          listOf(
            NODE_INPUT_TURN,
            "model: Opening.",
            "user: turn one",
            "model: Reply one.",
            "user: turn two",
          ),
        )
        .inOrder()
      val first = reasoner.requests.first()
      assertThat(first.contents.toString()).doesNotContain(PREP_MARKER)
      assertThat(first.config.systemInstruction.toString()).contains("Talk to the user")
      assertThat(first.toolsDict.map { it.name }).contains("finish_task")
    }

  @Test
  fun cascadeTaskNode_matchesNativeLive() =
    runBlocking<Unit> {
      val native = NativeLiveModel(listOf(modelText("Opening."), finishTask()))
      val reasoner = ScriptedReasoner(listOf(listOf(modelText("Opening.")), listOf(finishTask())))

      val nativeEvents = runWorkflow(buildWorkflow(native), listOf("hello voice"))
      val cascadeEvents = runWorkflow(buildWorkflow(cascade(reasoner)), listOf("hello voice"))

      assertThat(native.connectRequests.first().contents.summarized())
        .containsExactly(NODE_INPUT_TURN)
      assertThat(native.histories.first().summarized()).containsExactly(NODE_INPUT_TURN)
      assertThat(reasoner.requests.first().contents.summarized()).containsExactly(NODE_INPUT_TURN)
      // Both answer the node input before the user speaks: native in text, cascade in audio.
      assertThat(nativeEvents.firstVoiceReply()).isEqualTo("Opening.")
      assertThat(cascadeEvents.firstVoiceReply()).isEqualTo("Opening.")
      assertThat(reasoner.requests.first().config.systemInstruction)
        .isEqualTo(native.connectRequests.first().config.systemInstruction)
    }

  @Test
  fun cascadeChatNode_delegatingBesideALongRunningCall_takesTheCallersAnswer() =
    runBlocking<Unit> {
      val taskReasoner =
        ScriptedReasoner(listOf(listOf(call("finish_task", mapOf("result" to "booked")))))
      val chatReasoner =
        ScriptedReasoner(
          listOf(
            listOf(approveAndDelegate()),
            listOf(modelText("Checking now.")),
            listOf(modelText("All booked.")),
          )
        )
      val booker = LlmAgent(name = "booker", model = cascade(taskReasoner), mode = AgentMode.TASK)
      val planner =
        LlmAgent(
          name = "planner",
          model = cascade(chatReasoner),
          subAgents = listOf(booker),
          tools = listOf(ApproveTool()),
          mode = AgentMode.CHAT,
        )
      val workflow = Workflow("cascade_wf", listOf(Edge(Start, planner)))
      val runner = InMemoryRunner(app = App(appName = "cascade_wf", rootNode = workflow))
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio("Book a flight."))
      var approved = false

      val events =
        withTimeout(30.seconds) {
          runner
            .runLive("u", "s", queue, RunConfig(streamingMode = StreamingMode.BIDI))
            .onEach { event ->
              // The delegation answers only after its task runs, so this must not wait for it.
              val approve = event.functionCalls().firstOrNull { it.name == "approve" }
              if (approve != null && !approved) {
                approved = true
                queue.sendContent(approval(approve.id))
              }
              if (event.spokenText() == "All booked.") queue.close()
            }
            .toList()
        }

      assertThat(taskReasoner.requests).hasSize(1)
      assertThat(events.mapNotNull { it.spokenText() }).contains("All booked.")
      // Each response turn answers every call in the preceding turn, as the API requires.
      assertThat(chatReasoner.requests.map { it.replayed() }.any { "response:approve" in it })
        .isTrue()
      assertThat(chatReasoner.requests.flatMap { it.shortResponseTurns() }).isEmpty()
    }

  @Test
  fun listenOnlyCascadeTaskNode_pausedByABackgroundTool_storesTheSpeechItHeld() =
    runBlocking<Unit> {
      val secondTurnStarted = CompletableDeferred<Unit>()
      val pauseNow = CompletableDeferred<Unit>()
      val scripted =
        ScriptedReasoner(
          listOf(
            listOf(call("pausing_bg", emptyMap(), id = "fc-p")),
            listOf(modelText("Turn two.")),
          )
        )
      // The second turn never ends, so speech during it is still held when the tool pauses.
      val reasoner =
        object : Model by scripted {
          override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
            flow {
              if (scripted.requests.isNotEmpty()) {
                secondTurnStarted.complete(Unit)
                awaitCancellation()
              }
              emitAll(scripted.generateContent(request, stream))
            }
        }
      val pausingTool =
        object : BaseTool("pausing_bg", "Pauses on signal.", isLongRunning = true) {
          override val behavior = Behavior.NON_BLOCKING

          override fun declaration() = FunctionDeclaration(name, description)

          override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
            pauseNow.await()
            throw NodeInterruptedException()
          }
        }
      val heldTranscribed = CompletableDeferred<Unit>()
      // Signals once the connection has taken the transcript to hold it.
      val stt = SpeechToText { audio ->
        flow {
          audio.collect { chunk ->
            val text = chunk.blob.data!!.decodeToString()
            emit(SttEvent.Transcript(text, partial = false))
            if (text == HELD_ON_PAUSE) heldTranscribed.complete(Unit)
          }
        }
      }
      val cascade = CascadeLive(reasoner, stt, tts = null)
      lateinit var connection: CascadeLiveConnection
      val model =
        object : Model by cascade {
          override suspend fun connect(request: LlmRequest): LiveConnection =
            (cascade.connect(request) as CascadeLiveConnection).also { connection = it }
        }
      val voice =
        LlmAgent(name = "voice", model = model, mode = AgentMode.TASK, tools = listOf(pausingTool))
      val sessionService = InMemorySessionService()
      val runner =
        InMemoryRunner(
          app =
            App(appName = "wf_pause", rootNode = Workflow("wf_pause", listOf(Edge(Start, voice)))),
          sessionService = sessionService,
        )
      val queue = LiveRequestQueue()
      queue.sendRealtime(audio("first"))
      var sentSecond = false
      withTimeout(30.seconds) {
        coroutineScope {
          val unused =
            runner
              .runLive("u", "s", queue, RunConfig(streamingMode = StreamingMode.BIDI))
              .onEach { event ->
                if (!sentSecond && event.functionCalls().isNotEmpty()) {
                  sentSecond = true
                  queue.sendRealtime(audio("start second turn"))
                  launch {
                    secondTurnStarted.await()
                    queue.sendRealtime(audio(HELD_ON_PAUSE))
                    heldTranscribed.await()
                    // Allows the live flow to read the end of the held speech before the pause.
                    connection.settle()
                    pauseNow.complete(Unit)
                  }
                }
              }
              .toList()
        }
      }

      val session = sessionService.getSession(SessionKey("wf_pause", "u", "s"))!!
      assertThat(session.events.mapNotNull { it.inputTranscription?.text })
        .containsExactly("first", "start second turn", HELD_ON_PAUSE)
        .inOrder()
    }

  private fun cascade(reasoner: Model) = CascadeLive(reasoner, FakeStt(), FakeTts())

  /** `Start -> prep -> summarizer -> voice`, where `voice` is a task agent node. */
  private fun buildWorkflow(voiceModel: Model): Workflow {
    val prep = node<Any?, String>("prep") { _, _ -> "fact from prep: $PREP_MARKER" }
    val summarizer =
      LlmAgent(
        name = "summarizer",
        model = ScriptedReasoner(listOf(listOf(modelText("summary: $SUMMARY_MARKER")))),
        instruction = Instruction("Summarize the input."),
      )
    val voice =
      LlmAgent(
        name = "voice",
        model = voiceModel,
        mode = AgentMode.TASK,
        instruction = Instruction("Talk to the user about the summary."),
      )
    return Workflow(
      "cascade_wf",
      listOf(Edge(Start, prep), Edge(prep, summarizer), Edge(summarizer, voice)),
    )
  }

  /** Runs [workflow] live, sending each utterance once the previous turn has completed. */
  private suspend fun runWorkflow(workflow: Workflow, utterances: List<String>): List<Event> {
    val runner = InMemoryRunner(app = App(appName = "cascade_wf", rootNode = workflow))
    val queue = LiveRequestQueue()
    val pending = ArrayDeque(utterances)
    return withTimeout(30.seconds) {
      runner
        .runLive("u", "s", queue, RunConfig(streamingMode = StreamingMode.BIDI))
        .onEach { event ->
          if (event.turnComplete && pending.isNotEmpty()) {
            queue.sendRealtime(audio(pending.removeFirst()))
          }
        }
        .toList()
    }
  }

  /** A long-running tool, answered later by the caller. */
  private class ApproveTool :
    BaseTool("approve", "Asks the caller to approve.", isLongRunning = true) {
    override fun declaration() = FunctionDeclaration(name = name, description = description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = Unit
  }

  /** A native live model recording its connect requests and histories, answering in text. */
  private class NativeLiveModel(responses: List<LlmResponse>) : Model {
    override val name = "fake-native-live"
    val connectRequests = mutableListOf<LlmRequest>()
    val histories = mutableListOf<List<Content>>()
    private val pending = ArrayDeque(responses)

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
      error("runs only live")
    }

    override suspend fun connect(request: LlmRequest): LiveConnection {
      connectRequests += request
      return object : SingleCollectorLiveConnection() {
        private val out = Channel<LlmResponse>(Channel.UNLIMITED)

        override fun responses(): Flow<LlmResponse> =
          out.receiveAsFlow().transformWhile {
            emit(it)
            it.turnComplete != true
          }

        override suspend fun sendHistory(history: List<Content>) {
          histories += history
          // Like Gemini Live, answer a history that ends with a user turn.
          if (history.lastOrNull()?.role == "user") respond()
        }

        override suspend fun sendContent(content: Content, partial: Boolean) {}

        override suspend fun sendRealtime(input: RealtimeInput) {
          if (input is RealtimeInput.Audio) respond()
        }

        override suspend fun closeSession() {
          out.close()
        }

        private fun respond() {
          val response = pending.removeFirstOrNull() ?: return
          val unused = out.trySend(response.copy(turnComplete = !response.hasCall()))
        }
      }
    }
  }

  companion object {
    private const val PREP_MARKER = "PREP_PAPAYA_17"
    private const val HELD_ON_PAUSE = "said while the tool pauses"
    private const val SUMMARY_MARKER = "SUMMARY_MANGO_42"

    /** A task node sees only its own node input as the leading user turn, not earlier nodes'. */
    private const val NODE_INPUT_TURN = "user: summary: $SUMMARY_MARKER"

    private fun finishTask() = call("finish_task", mapOf("result" to "voice_done"))

    /** One turn calling the long-running tool `approve` and delegating to task agent `booker`. */
    private fun approveAndDelegate() =
      LlmResponse(
        content =
          Content(
            role = Role.MODEL,
            parts =
              listOf(
                Part(functionCall = FunctionCall(id = "fc-approve", name = "approve")),
                Part(
                  functionCall =
                    FunctionCall(
                      id = "fc-booker",
                      name = "booker",
                      args = mapOf("request" to "a flight"),
                    )
                ),
              ),
          )
      )

    private fun approval(id: String?) =
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              functionResponse =
                FunctionResponse(name = "approve", response = mapOf("approved" to true), id = id)
            )
          ),
      )

    private fun Event.spokenText(): String? =
      outputTranscription?.takeIf { it.finished == true }?.text

    /** One readable line per part. */
    private fun List<Content>.summarized(): List<String> = flatMap { content ->
      content.parts.map { part ->
        when {
          part.text != null -> "${content.role}: ${part.text}"
          part.functionCall != null -> "${content.role}: call ${part.functionCall?.name}"
          part.functionResponse != null ->
            "${content.role}: response ${part.functionResponse?.name}"
          else -> "${content.role}: <other part>"
        }
      }
    }

    private fun List<Event>.firstVoiceReply(): String? =
      filter { it.author == "voice" }
        .firstNotNullOfOrNull { event ->
          event.outputTranscription?.takeIf { it.finished == true }?.text
            ?: event.content?.parts?.firstOrNull()?.text
        }
  }
}
