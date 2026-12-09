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
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.testing.capturingLogs
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.ClientException
import java.util.logging.Level
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Covers what [CascadeLiveConnection] logs. */
class CascadeLiveConnectionLoggingTest {

  @Test
  fun droppedVideoFrames_areLoggedOncePerMimeType() {
    val frame = Blob(mimeType = "image/jpeg", data = byteArrayOf(-1, -40))

    val (_, warnings) =
      capturingLogs(CascadeLiveConnection::class.qualifiedName!!, Level.WARNING) {
        runBlocking {
          val connection =
            CascadeLiveConnection(
              LlmRequest(),
              ScriptedReasoner(),
              FakeStt(),
              FakeTts(),
              currentCoroutineContext(),
            )
          connection.sendRealtime(RealtimeInput.Video(frame))
          connection.sendRealtime(RealtimeInput.Video(frame))
          connection.closeSession()
        }
      }

    assertThat(warnings.map { it.message }.filter { "image/jpeg" in it }).hasSize(1)
  }

  @Test
  fun closingWhileTheSttWrapsItsCancellation_logsNoFailure() {
    val listening = CompletableDeferred<Unit>()
    // Reports its cancellation as an ordinary failure.
    val wrappingStt = SpeechToText { audio ->
      flow {
        try {
          audio.collect {
            listening.complete(Unit)
            awaitCancellation()
          }
        } catch (e: CancellationException) {
          throw IllegalStateException("The STT stopped.", e)
        }
      }
    }

    val (_, warnings) =
      capturingLogs(CascadeLiveConnection::class.qualifiedName!!, Level.WARNING) {
        runBlocking {
          val connection =
            CascadeLiveConnection(
              LlmRequest(),
              ScriptedReasoner(),
              wrappingStt,
              FakeTts(),
              currentCoroutineContext(),
            )
          connection.sendRealtime(audio(UTTERANCE))
          listening.await()
          connection.closeSession()
        }
      }

    assertThat(warnings.map { it.message }.filter { "speech-to-text failed" in it }).isEmpty()
  }

  @Test
  fun failedTurn_logsTheApiStatusButNotTheMessage() {
    val apiFailure = ClientException(404, "NOT_FOUND", "Model secret-model was not found.")
    val throwing =
      object : Model by ScriptedReasoner() {
        override fun generateContent(request: LlmRequest, stream: Boolean) =
          flow<LlmResponse> { throw IllegalStateException("The stream failed.", apiFailure) }
      }

    val (_, warnings) =
      capturingLogs(CascadeLiveConnection::class.qualifiedName!!, Level.WARNING) {
        runBlocking {
          val connection =
            CascadeLiveConnection(
              LlmRequest(),
              throwing,
              FakeStt(),
              FakeTts(),
              currentCoroutineContext(),
            )
          connection.sendContent(user(UTTERANCE))
          connection.awaitTurn()
          connection.closeSession()
        }
      }

    val messages = warnings.map { it.message }
    assertThat(messages)
      .contains("Cascade reasoning turn failed with IllegalStateException (404 NOT_FOUND).")
    assertThat(messages.joinToString()).doesNotContain("secret")
  }

  @Test
  fun sttFailureWhileATransferSettles_logsNoExceptionMessage() {
    val stt = SpeechToText { audio ->
      flow {
        audio.collect { chunk ->
          val text = chunk.blob.data!!.decodeToString()
          if (text == STT_FAILS) throw IllegalStateException(SECRET)
          emit(SttEvent.Transcript(text, partial = false))
        }
      }
    }
    val transfer = listOf(call("transfer_to_agent", mapOf("agent_name" to "child")))
    val child =
      LlmAgent(
        name = "child",
        description = "Answers follow-ups.",
        model =
          CascadeLive(ScriptedReasoner(listOf(listOf(modelText(ANSWER)))), FakeStt(), FakeTts()),
      )
    val root =
      LlmAgent(
        name = "root_agent",
        model = CascadeLive(ScriptedReasoner(listOf(transfer)), stt, FakeTts()),
        subAgents = listOf(child),
      )
    val queue = LiveRequestQueue()
    queue.sendRealtime(audio(UTTERANCE))
    // The settle pause gives the failing speech-to-text time to close the connection.
    val config =
      RunConfig(streamingMode = StreamingMode.BIDI, live = LiveRunConfig(handoverDelay = 2.seconds))
    var sentFailure = false

    val (childTurn, warnings) =
      capturingLogs("com.google.adk.kt", Level.WARNING) {
        runBlocking {
          withTimeout(TIMEOUT) {
            InMemoryRunner(agent = root, appName = "app")
              .runLive("u", "s", queue, config)
              .firstOrNull { event ->
                if (!sentFailure && event.actions.transferToAgent == "child") {
                  sentFailure = true
                  queue.sendRealtime(audio(STT_FAILS))
                }
                event.author == "child" && event.turnComplete
              }
          }
        }
      }

    assertThat(childTurn).isNotNull()
    assertThat(warnings.map { it.message })
      .contains("Cascade speech-to-text failed with IllegalStateException; closing the connection.")
    val logged = warnings.flatMap { record ->
      listOf(record.message) + generateSequence(record.thrown) { it.cause }.map { it.message }
    }
    assertThat(logged.joinToString()).doesNotContain(SECRET)
  }

  private companion object {
    const val STT_FAILS = "<stt fails>"
    const val SECRET = "secret transcript"
  }
}
