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
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Covers [CascadeLiveConnection] run from an immediate main dispatcher, as from Android's
 * `viewModelScope`, which resumes a coroutine in place when already on its thread.
 */
class CascadeLiveConnectionImmediateMainJvmTest {

  private val clock = FakeClock()
  private val main = ImmediateMain()

  @AfterTest
  fun stopMain() {
    main.shutdown()
  }

  @Test
  fun bargeIn_dropsInputQueuedDuringTheTurn() =
    runBlocking<Unit>(main) { checkBargeInDropsQueuedInput(connectedOn = main) }

  @Test
  fun bargeIn_dropsInputQueuedDuringTheTurn_whenConnectedFromAnotherThread() =
    runBlocking<Unit>(main) { checkBargeInDropsQueuedInput(connectedOn = Dispatchers.Default) }

  private suspend fun checkBargeInDropsQueuedInput(connectedOn: CoroutineContext) = coroutineScope {
    val tts = SingleWordGatedTts()
    val reasoner =
      ScriptedReasoner(listOf(fragments("Hello ", "Hello world."), listOf(modelText(ANSWER))))
    val connection =
      withContext(connectedOn) {
        CascadeLiveConnection(LlmRequest(), reasoner, FakeStt(), tts, main, clock::now)
      }
    val received = mutableListOf<LlmResponse>()
    val reader = collectInto(connection, received)

    connection.sendContent(user(UTTERANCE))
    withTimeout(5.seconds) { tts.speaking.await() }
    // Typed while the agent speaks, so it waits for the turn to end.
    connection.sendContent(user("typed meanwhile"))
    clock.value = 1.seconds
    // Back on the main thread through a real dispatch, as after a wake-up from another thread.
    withContext(Dispatchers.Default) { delay(10.milliseconds) }
    connection.sendRealtime(RealtimeInput.ActivityStart)
    waitUntil { received.any { it.interrupted } }
    connection.settle()

    assertThat(reasoner.requests).hasSize(1)
    // What the user heard comes before what they typed while hearing it.
    assertThat(connection.conversation().takeLast(2))
      .containsExactly(
        Content(role = Role.MODEL, parts = listOf(Part(text = "Hello "))),
        user("typed meanwhile"),
      )
      .inOrder()
    connection.closeSession()
    reader.join()
  }

  /** Like `Dispatchers.Main.immediate`: runs a coroutine in place when already on its thread. */
  private class ImmediateMain : MainCoroutineDispatcher() {
    @Volatile private var thread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "fake-main").also {
        it.isDaemon = true
        thread = it
      }
    }

    override val immediate: MainCoroutineDispatcher
      get() = this

    override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== thread

    override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

    fun shutdown() {
      executor.shutdownNow()
    }
  }
}
