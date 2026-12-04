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

@file:OptIn(AdkJavaInteropApi::class)

package com.google.adk.kt.interop

import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.FunctionResponseScheduling.INTERRUPT
import com.google.adk.kt.types.FunctionResponseScheduling.SILENT
import com.google.adk.kt.types.FunctionResponseScheduling.WHEN_IDLE
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

class BaseSinglePublisherToolTest {

  private fun singleTool(
    isLongRunning: Boolean = false,
    scheduling: FunctionResponseScheduling? = null,
    onRequest: (Subscriber<in Any>, Long) -> Unit = { _, _ -> },
    onCancel: () -> Unit = {},
    pub: (() -> Publisher<out Any>)? = null,
  ) =
    object : BaseSinglePublisherTool(TOOL, "Returns one value.", isLongRunning) {
      override val responseScheduling: FunctionResponseScheduling? = scheduling

      override fun declaration() = FunctionDeclaration(name, description)

      override fun runPublisher(context: ToolContext, args: Map<String, Any?>): Publisher<out Any> =
        pub?.invoke() ?: Publisher { s -> s.onSubscribe(sub({ onRequest(s, it) }, onCancel)) }
    }

  private fun pubTool(block: (Subscriber<in Any>) -> Unit) = singleTool { Publisher(block) }

  private fun sub(onReq: (Long) -> Unit = {}, onCancel: () -> Unit = {}) =
    object : Subscription {
      override fun request(n: Long) = onReq(n)

      override fun cancel() = onCancel()
    }

  private suspend fun runDirect(tool: BaseTool) =
    tool.run(ToolContext(testInvocationContext()), emptyMap())

  private suspend fun runCall(tool: BaseTool, agent: LlmAgent? = null) =
    (agent?.let { testInvocationContext(agent = it) } ?: testInvocationContext())
      .executeSingleFunctionCall(FunctionCall(TOOL, id = CALL_ID), mapOf(TOOL to tool))

  private fun resp(
    payload: Map<String, Any?>,
    scheduling: FunctionResponseScheduling? = null,
    name: String = "ignored",
    id: String = "ignored",
  ) = FunctionResponse(name, payload, id, scheduling)

  private fun runner(model: Model, tool: BaseTool, sessionService: InMemorySessionService) =
    InMemoryRunner(
      LlmAgent("a", model, tools = listOf(tool)),
      "app",
      sessionService = sessionService,
    )

  private suspend fun stored(sessions: InMemorySessionService) =
    sessions.getSession(SessionKey("app", "u", "s"))?.events.orEmpty().flatMap {
      it.functionResponses()
    }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun isStreaming_alwaysFalse() {
    val tool = singleTool { emptyFlow<Any>().asPublisher() }
    assertThat(tool.isStreaming).isFalse()
  }

  @Test
  fun run_emptyPublisher_returnsUnitAndMapsToNullResult() = runBlocking {
    val empty = singleTool { emptyFlow<Any>().asPublisher() }
    assertThat(runDirect(empty)).isEqualTo(Unit)
    assertThat(assertNotNull(runCall(empty)).functionResponses().single().response)
      .isEqualTo(mapOf(BaseTool.RESULT_KEY to null))
  }

  @Test
  fun run_longRunningEmptyPublisher_defersResponse() = runBlocking {
    val tool = singleTool(isLongRunning = true) { emptyFlow<Any>().asPublisher() }
    assertThat(runCall(tool)).isNull()
  }

  @Test
  fun run_singleItem_returnsEmittedValue() = runBlocking {
    val payload = mapOf("price" to 42)
    val custom = resp(mapOf("status" to "ready"), SILENT, id = "")
    assertThat(runDirect(singleTool { flowOf(payload).asPublisher() })).isEqualTo(payload)
    assertThat(runDirect(singleTool { flowOf("hello").asPublisher() })).isEqualTo("hello")
    assertThat(runDirect(singleTool { flowOf(custom).asPublisher() })).isEqualTo(custom)
  }

  @Test
  fun run_multipleItems_cancelsSubscriptionWithoutExtraDemandAndFails() = runBlocking {
    val items = listOf("a", "b", "c")
    var emitted = 0
    var req = 0L
    var cancelled = false
    val multi =
      singleTool(
        onRequest = { s, n ->
          req += n
          val limit = minOf(items.size, emitted + n.toInt())
          while (emitted < limit && !cancelled) {
            s.onNext(items[emitted++])
          }
          if (emitted == items.size && !cancelled) {
            s.onComplete()
          }
        },
        onCancel = { cancelled = true },
      )
    assertThat(assertFailsWith<IllegalStateException> { runDirect(multi) }.message).contains(TOOL)
    assertThat(cancelled).isTrue()
    assertThat(req).isEqualTo(2L)
  }

  @Test
  fun run_publisherErrorsAfterItem_propagatesToErrorCallback() = runBlocking {
    val errTool =
      singleTool(
        onRequest = { s, _ ->
          s.onNext("a")
          s.onError(IllegalStateException("upstream failed"))
        }
      )
    var seen: Throwable? = null
    val onErr = OnToolErrorCallback { _, _, _, e ->
      seen = e
      CallbackChoice.Break(mapOf("recovered" to true))
    }
    val agent =
      LlmAgent("a", DummyModel("m"), tools = listOf(errTool), onToolErrorCallbacks = listOf(onErr))
    val event = assertNotNull(runCall(errTool, agent))
    assertThat(seen).isInstanceOf(IllegalStateException::class.java)
    assertThat(seen).hasMessageThat().isEqualTo("upstream failed")
    assertThat(event.functionResponses().single().response).isEqualTo(mapOf("recovered" to true))
  }

  @Test
  fun run_coroutineCancelled_cancelsSubscription() = runBlocking {
    val subscribed = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    var caught: Throwable? = null
    val active =
      singleTool(
        onRequest = { _, _ -> subscribed.complete(Unit) },
        onCancel = { cancelled.complete(Unit) },
      )
    val job = launch {
      try {
        val unused = runDirect(active)
      } catch (e: CancellationException) {
        caught = e
        throw e
      }
    }
    withTimeout(5.seconds) { subscribed.await() }
    job.cancelAndJoin()
    withTimeout(5.seconds) { cancelled.await() }
    assertThat(caught).isInstanceOf(CancellationException::class.java)
  }

  @Test
  fun run_subscribeThrows_propagatesError() = runBlocking {
    val throwing = pubTool { throw IllegalStateException("subscribe failed") }
    assertThat(assertFailsWith<IllegalStateException> { runDirect(throwing) }.message)
      .isEqualTo("subscribe failed")
  }

  @Test
  fun processLlmRequest_customProcessLlmRequestAsync_appliesOverride() = runBlocking {
    val tool =
      object : BaseSinglePublisherTool(TOOL, "Returns one value.") {
        override fun declaration() = FunctionDeclaration(name, description)

        override fun runPublisher(context: ToolContext, args: Map<String, Any?>) =
          flowOf("ok").asPublisher()

        override fun processLlmRequestAsync(toolContext: ToolContext, llmRequest: LlmRequest) =
          CompletableFuture.completedFuture(
            llmRequest.appendTools(listOf(this)).appendInstructions(userMessage("custom note"))
          )
      }
    val updated = tool.processLlmRequest(ToolContext(testInvocationContext()), LlmRequest())
    assertThat(updated.toolsDict).contains(tool)
    assertThat(updated.config.systemInstruction?.parts?.mapNotNull { it.text })
      .contains("custom note")
  }

  @Test
  fun runAsync_singlePublisherTool_persistsFinalFunctionResponse(): Unit = runBlocking {
    val sessions = InMemorySessionService()
    val payload = mapOf("quote" to 42)
    val tool = singleTool { flowOf(resp(payload, WHEN_IDLE)).asPublisher() }
    val model =
      DummyModel.createSequential(
        "m",
        listOf(modelFunctionCallResponse(TOOL, id = CALL_ID), LlmResponse(modelMessage("Done."))),
      )
    val unused =
      runner(model, tool, sessions).runAsync("u", "s", newMessage = userMessage("go")).toList()
    assertThat(stored(sessions)).containsExactly(resp(payload, WHEN_IDLE, TOOL, CALL_ID))
  }

  @Test
  fun runLive_nonBlockingSinglePublisherTool_declaresNonBlockingAndPersistsSchedulingOverride() =
    runBlocking {
      val sessions = InMemorySessionService()
      val payload = mapOf("quote" to 99)
      val expected = resp(payload, INTERRUPT, TOOL, CALL_ID)
      val tool =
        singleTool(scheduling = WHEN_IDLE) { flowOf(resp(payload, INTERRUPT)).asPublisher() }
      val model =
        DummyLiveModel(
          listOf(
            Respond(modelFunctionCallResponse(TOOL, id = CALL_ID)),
            AwaitSent("answer") { m ->
              m is ContentInput && m.content.parts.any { it.functionResponse == expected }
            },
            Respond(LlmResponse(turnComplete = true)),
          )
        )
      val queue = LiveRequestQueue()
      val unused =
        runner(model, tool, sessions)
          .runLive("u", "s", queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .onEach { if (it.turnComplete) queue.close() }
          .toList()
      val declarations =
        model.connectRequests.single().config.tools.orEmpty().flatMap {
          it.functionDeclarations.orEmpty()
        }
      assertThat(declarations.single().behavior).isEqualTo(Behavior.NON_BLOCKING)
      assertThat(stored(sessions)).containsExactly(expected)
      model.connections.single().assertAllWaitsMet()
    }

  private companion object {
    const val TOOL = "lookup_quote"
    const val CALL_ID = "c1"
  }
}
