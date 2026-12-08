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
import com.google.adk.kt.testing.capturingLogs
import com.google.adk.kt.types.Blob
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.ClientException
import java.util.logging.Level
import kotlin.test.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking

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
}
