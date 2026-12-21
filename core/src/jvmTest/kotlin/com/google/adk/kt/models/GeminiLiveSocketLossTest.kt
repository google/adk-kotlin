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

package com.google.adk.kt.models

import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LiveRunConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SessionResumptionConfig
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.genai.kotlin.types.ActivityEnd as SdkActivityEnd
import com.google.genai.kotlin.types.ActivityStart as SdkActivityStart
import com.google.genai.kotlin.types.Blob as SdkBlob
import com.google.genai.kotlin.types.Content as SdkContent
import com.google.genai.kotlin.types.FunctionCall as SdkFunctionCall
import com.google.genai.kotlin.types.FunctionResponse as SdkFunctionResponse
import com.google.genai.kotlin.types.LiveConnectConfig as GenAiLiveConnectConfig
import com.google.genai.kotlin.types.LiveServerContent as SdkLiveServerContent
import com.google.genai.kotlin.types.LiveServerMessage as SdkLiveServerMessage
import com.google.genai.kotlin.types.LiveServerSessionResumptionUpdate as SdkSessionResumptionUpdate
import com.google.genai.kotlin.types.LiveServerSetupComplete as SdkLiveServerSetupComplete
import com.google.genai.kotlin.types.LiveServerToolCall as SdkLiveServerToolCall
import com.google.genai.kotlin.types.Part as SdkPart
import com.google.genai.kotlin.types.Transcription as SdkTranscription
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

/**
 * Covers a live socket lost without a close frame, which the SDK raises as a raw IO error rather
 * than as a websocket close.
 */
class GeminiLiveSocketLossTest {

  /** Sends [frames] and then fails with [failure], or stays open when there is none. */
  private class ScriptedHandle(
    private val frames: List<SdkLiveServerMessage>,
    private val failure: Throwable? = null,
    private val onSendClientContent: (List<SdkContent>) -> Unit = {},
    private val afterSetup: CompletableDeferred<Unit>? = null,
  ) : LiveSessionHandle {
    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      for ((index, frame) in frames.withIndex()) {
        // Frames after the setup wait for the gate, so a test can order them after a send.
        if (index == 1) afterSetup?.await()
        emit(frame)
      }
      failure?.let { throw it }
      awaitCancellation()
    }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {
      onSendClientContent(turns)
    }

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {}
  }

  /** Runs the next of [attempts] on each connect, recording the config each was opened with. */
  private class ScriptedLive(private vararg val attempts: () -> LiveSessionHandle) :
    Gemini.GeminiLive {
    val configs = mutableListOf<GenAiLiveConnectConfig>()
    val handles: List<String?>
      get() = configs.map { it.sessionResumption?.handle }

    override suspend fun connect(model: String, config: GenAiLiveConnectConfig): LiveSessionHandle {
      configs += config
      val index = configs.size - 1
      if (index >= attempts.size) {
        throw AssertionError(
          "Unexpected connect attempt #${index + 1} (scripted ${attempts.size})."
        )
      }
      return attempts[index]()
    }
  }

  /** Fails storing the user's turn with [failure], as an unreachable remote store would. */
  private class FailingUserAppendSessionService(
    private val failure: Throwable,
    private val delegate: SessionService = InMemorySessionService(),
  ) : SessionService by delegate {
    override suspend fun appendEvent(session: Session, event: Event): Event {
      if (event.author == "user") throw failure
      return delegate.appendEvent(session, event)
    }
  }

  private fun gemini(live: ScriptedLive) =
    Gemini(name = "gemini-live-2.5-flash", apiKey = "fake-key-for-test").apply { this.live = live }

  private fun vertexGemini(live: ScriptedLive) =
    Gemini(
        name = "gemini-live-test",
        vertexCredentials =
          VertexCredentials(
            project = "test-project",
            location = "us-central1",
            credentials =
              GoogleCredentials.newBuilder()
                .setAccessToken(
                  AccessToken(
                    "fake-token",
                    Date(Instant.now().plus(1, ChronoUnit.DAYS).toEpochMilli()),
                  )
                )
                .build(),
          ),
      )
      .apply { this.live = live }

  private fun runner(
    live: ScriptedLive,
    sessionService: SessionService = InMemorySessionService(),
    afterModelCallbacks: List<AfterModelCallback> = emptyList(),
    model: Gemini = gemini(live),
  ) =
    InMemoryRunner(
      agent =
        LlmAgent(name = "live_agent", model = model, afterModelCallbacks = afterModelCallbacks),
      sessionService = sessionService,
    )

  private fun failingConnect(failure: Throwable): () -> LiveSessionHandle = { throw failure }

  private fun droppingAfterAHandle(failure: Throwable): () -> LiveSessionHandle = {
    ScriptedHandle(listOf(SETUP_COMPLETE, handleUpdate("h-1")), failure)
  }

  private fun answering(onSend: (List<SdkContent>) -> Unit = {}): () -> LiveSessionHandle = {
    ScriptedHandle(listOf(SETUP_COMPLETE, modelTurn(ANSWER)), onSendClientContent = onSend)
  }

  private suspend fun awaitTheAnswer(
    live: ScriptedLive,
    model: Gemini = gemini(live),
    config: RunConfig? = null,
  ) {
    withTimeout(10.seconds) {
      runner(live, model = model).runLive("u", "s", LiveRequestQueue(), config).first { event ->
        event.content?.parts?.any { it.text == ANSWER } == true
      }
    }
  }

  /** Queues `"hi"` once the `"ready"` turn arrives, then waits for [ANSWER] or a failure. */
  private suspend fun sendHiOnceReady(
    live: ScriptedLive,
    sessionService: SessionService = InMemorySessionService(),
  ) {
    val queue = LiveRequestQueue()
    runner(live, sessionService).runLive("u", "s", queue).first { event ->
      val texts = event.content?.parts.orEmpty().mapNotNull { it.text }
      if ("ready" in texts) {
        queue.sendContent(Content(role = Role.USER, parts = listOf(Part(text = "hi"))))
      }
      ANSWER in texts
    }
  }

  @Test
  fun receive_socketLost_throwsTheIoErrorUnchanged() = runBlocking {
    val cause = EOFException("peer closed")
    val connection = gemini(ScriptedLive(droppingAfterAHandle(cause))).connect(LlmRequest())

    val failure = assertFailsWith<EOFException> { connection.receive().toList() }

    assertThat(failure).hasMessageThat().isEqualTo("peer closed")
  }

  @Test
  fun runLive_socketLostWithoutHandle_rethrowsTheIoErrorUnchanged() = runBlocking {
    val live = ScriptedLive({ ScriptedHandle(listOf(SETUP_COMPLETE), EOFException("peer closed")) })

    val failure = assertFailsWith<EOFException> { awaitTheAnswer(live) }

    assertThat(failure).hasMessageThat().isEqualTo("peer closed")
    assertThat(live.configs).hasSize(1)
  }

  @Test
  fun runLive_socketLostMidSession_reconnectsAndCarriesOn() = runBlocking {
    for (loss in listOf(EOFException(), SocketException("Connection reset"))) {
      val live = ScriptedLive(droppingAfterAHandle(loss), answering())

      awaitTheAnswer(live)

      assertThat(live.handles).containsExactly(null, "h-1").inOrder()
    }
  }

  @Test
  fun runLive_socketLostOnVertexAi_resumesWithTheCallersTransparentSetting() = runBlocking {
    val configured =
      listOf(
        null,
        SessionResumptionConfig(),
        SessionResumptionConfig(transparent = false),
        SessionResumptionConfig(transparent = true),
      )
    for (resumption in configured) {
      val live = ScriptedLive(droppingAfterAHandle(EOFException()), answering())
      val config = RunConfig(live = LiveRunConfig(sessionResumption = resumption))

      awaitTheAnswer(live, vertexGemini(live), config)

      assertThat(live.handles).containsExactly(null, "h-1").inOrder()
      assertWithMessage("resuming with %s", resumption)
        .that(live.configs.map { it.sessionResumption?.transparent })
        .containsExactly(resumption?.transparent, resumption?.transparent)
        .inOrder()
    }
  }

  @Test
  fun runLive_socketLostBeforeSetup_reconnectsAgain() = runBlocking {
    val lostBeforeSetup: () -> LiveSessionHandle = { ScriptedHandle(emptyList(), EOFException()) }
    val live = ScriptedLive(droppingAfterAHandle(EOFException()), lostBeforeSetup, answering())

    awaitTheAnswer(live)

    assertThat(live.handles).containsExactly(null, "h-1", "h-1").inOrder()
  }

  @Test
  fun runLive_connectThrowsSocketLossWhileReopening_reconnectsAgain() = runBlocking {
    val live =
      ScriptedLive(
        droppingAfterAHandle(EOFException()),
        failingConnect(ConnectException("Connection refused")),
        failingConnect(SocketTimeoutException("connect timed out")),
        answering(),
      )

    awaitTheAnswer(live)

    assertThat(live.handles).containsExactly(null, "h-1", "h-1", "h-1").inOrder()
  }

  @Test
  fun runLive_failureANewConnectionWouldRepeatWhileReopening_isNotRetried() = runBlocking {
    val permanentFailures =
      listOf(
        SSLHandshakeException("handshake"),
        UnknownHostException(),
        ProtocolException("Expected HTTP 101 response but was '403 Forbidden'"),
        // How an auth token refresh reports an HTTP error, such as missing scopes.
        IOException("Error getting access token: 404"),
      )
    for (expected in permanentFailures) {
      val live = ScriptedLive(droppingAfterAHandle(EOFException()), failingConnect(expected))

      val failure = assertFailsWith(expected::class) { awaitTheAnswer(live) }

      assertThat(failure).hasMessageThat().isEqualTo(expected.message)
      assertThat(live.handles).containsExactly(null, "h-1").inOrder()
    }
  }

  @Test
  fun runLive_socketErrorFromTheSessionService_isNotTakenForALostSocket() = runBlocking {
    // The connection is healthy and holds a handle; only storing the user's turn fails.
    val live =
      ScriptedLive({
        ScriptedHandle(listOf(SETUP_COMPLETE, handleUpdate("h-1"), modelTurn("ready")))
      })
    val store = FailingUserAppendSessionService(SocketException("store unreachable"))

    val failure =
      assertFailsWith<SocketException> { withTimeout(10.seconds) { sendHiOnceReady(live, store) } }

    assertThat(failure).hasMessageThat().isEqualTo("store unreachable")
    assertThat(live.configs).hasSize(1)
  }

  @Test
  fun runLive_socketErrorFromACallback_isNotTakenForALostSocket() = runBlocking {
    // The callback screens the model's speech while the connection is healthy and holds a handle.
    val live =
      ScriptedLive({
        ScriptedHandle(listOf(SETUP_COMPLETE, handleUpdate("h-1"), outputTranscription("hello")))
      })
    val failingCallback = AfterModelCallback { _, _ -> throw SocketException("callback") }

    val failure =
      assertFailsWith<SocketException> {
        withTimeout(10.seconds) {
          runner(live, afterModelCallbacks = listOf(failingCallback))
            .runLive("u", "s", LiveRequestQueue())
            .toList()
        }
      }

    assertThat(failure).hasMessageThat().isEqualTo("callback")
    assertThat(live.configs).hasSize(1)
  }

  // Uses runTest so virtual time skips the reconnect waits.
  @Test
  fun runLive_socketKeepsFailingToReopen_rethrowsTheLastIoErrorUnchanged() = runTest {
    val stillDown = List(5) { failingConnect(ConnectException("still down")) }
    val live = ScriptedLive(droppingAfterAHandle(EOFException("first")), *stillDown.toTypedArray())

    val failure = assertFailsWith<ConnectException> { awaitTheAnswer(live) }

    assertThat(failure).hasMessageThat().isEqualTo("still down")
    assertThat(live.configs).hasSize(6)
  }

  // Uses runTest so virtual time skips the 10 s CONNECTION_TEARDOWN_TIMEOUT.
  @Test
  fun runLive_outlivedWriteSocketLoss_reconnectsAndReplaysTheTurn() = runTest {
    val replayedTexts = mutableListOf<String>()
    val first =
      ScriptedHandle(
        frames = listOf(SETUP_COMPLETE, handleUpdate("h-1"), modelTurn("ready")),
        onSendClientContent = { throw SocketException("Broken pipe") },
      )
    // The answer waits for the replay, so receiving it shows the replay already went out.
    val replayed = CompletableDeferred<Unit>()
    val second: () -> LiveSessionHandle = {
      ScriptedHandle(
        frames = listOf(SETUP_COMPLETE, modelTurn(ANSWER)),
        onSendClientContent = { turns ->
          replayedTexts += turns.flatMap { it.parts.orEmpty() }.mapNotNull { it.text }
          replayed.complete(Unit)
        },
        afterSetup = replayed,
      )
    }
    val live = ScriptedLive({ first }, second)

    sendHiOnceReady(live)

    assertThat(live.handles).containsExactly(null, "h-1").inOrder()
    assertThat(replayedTexts).containsExactly("hi")
  }

  // Uses runTest so virtual time skips the 10 s CONNECTION_TEARDOWN_TIMEOUT.
  @Test
  fun runLive_outlivedWriteFailureThatIsNotASocketLoss_failsWithoutRetrying() = runTest {
    val first =
      ScriptedHandle(
        frames = listOf(SETUP_COMPLETE, handleUpdate("h-1"), modelTurn("ready")),
        onSendClientContent = { throw ProtocolException("bad frame") },
      )
    val live = ScriptedLive({ first })

    assertFailsWith<ProtocolException> { sendHiOnceReady(live) }

    assertThat(live.configs).hasSize(1)
  }

  // Uses runTest so virtual time skips the 10 s CONNECTION_TEARDOWN_TIMEOUT.
  @Test
  fun runLive_outlivedWriteSocketLossWithoutHandle_rethrowsTheIoErrorUnchanged() = runTest {
    val first =
      ScriptedHandle(
        frames = listOf(SETUP_COMPLETE, modelTurn("ready")),
        onSendClientContent = { throw SocketException("Broken pipe") },
      )
    val live = ScriptedLive({ first })

    val failure = assertFailsWith<SocketException> { sendHiOnceReady(live) }

    assertThat(failure).hasMessageThat().isEqualTo("Broken pipe")
    assertThat(live.configs).hasSize(1)
  }

  // Uses runTest so virtual time shows whether the loss cut the handover pause short.
  @Test
  fun runLive_socketLostDuringTheHandoverPause_keepsTheSpeechAndTransfersAtOnce() = runTest {
    val router =
      ScriptedLive({
        ScriptedHandle(
          listOf(
            SETUP_COMPLETE,
            handleUpdate("h-1"),
            transferCall("helper"),
            outputTranscription("One moment."),
          ),
          EOFException("peer closed"),
        )
      })
    val helper =
      LlmAgent(name = "helper", description = "h", model = gemini(ScriptedLive(answering())))
    val agent = LlmAgent(name = "router", model = gemini(router), subAgents = listOf(helper))
    val runConfig = RunConfig(live = LiveRunConfig(handoverDelay = 1.minutes))
    val events = mutableListOf<Event>()

    InMemoryRunner(agent = agent).runLive("u", "s", LiveRequestQueue(), runConfig).first { event ->
      events += event
      event.content?.parts?.any { it.text == ANSWER } == true
    }

    assertThat(router.configs).hasSize(1)
    val spoken = events.mapNotNull { it.outputTranscription?.takeIf { t -> t.finished == true } }
    assertThat(spoken.map { it.text }).containsExactly("One moment.")
    assertThat(testScheduler.currentTime).isLessThan(1.minutes.inWholeMilliseconds)
  }

  companion object {
    private const val ANSWER = "after the loss"
    private val SETUP_COMPLETE = SdkLiveServerMessage(setupComplete = SdkLiveServerSetupComplete())

    private fun outputTranscription(text: String) =
      SdkLiveServerMessage(
        serverContent = SdkLiveServerContent(outputTranscription = SdkTranscription(text = text))
      )

    private fun transferCall(agentName: String) =
      SdkLiveServerMessage(
        toolCall =
          SdkLiveServerToolCall(
            functionCalls =
              listOf(
                SdkFunctionCall(
                  id = "t1",
                  name = "transfer_to_agent",
                  args = mapOf("agent_name" to JsonPrimitive(agentName)),
                )
              )
          )
      )

    private fun handleUpdate(handle: String) =
      SdkLiveServerMessage(sessionResumptionUpdate = SdkSessionResumptionUpdate(newHandle = handle))

    private fun modelTurn(text: String) =
      SdkLiveServerMessage(
        serverContent =
          SdkLiveServerContent(
            modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = text))),
            turnComplete = true,
          )
      )
  }
}
