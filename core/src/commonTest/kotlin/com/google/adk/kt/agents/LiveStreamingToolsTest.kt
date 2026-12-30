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

package com.google.adk.kt.agents

import com.google.adk.kt.events.Event
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.FunctionResponseScheduling.INTERRUPT
import com.google.adk.kt.types.FunctionResponseScheduling.SILENT
import com.google.adk.kt.types.FunctionResponseScheduling.WHEN_IDLE
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.InNodeRun
import com.google.adk.kt.workflow.NodeInterruptedException
import com.google.adk.kt.workflow.RequestInput
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Test

class LiveStreamingToolsTest {

  /** A tool context for call [callId], on a throwaway invocation. */
  private fun streamingToolContext(callId: String) =
    ToolContext(
      invocationContext =
        InvocationContext(
          session = Session(key = SessionKey("app", "user", "s")),
          agent = LlmAgent(name = "agent", model = DummyModel("model")),
        ),
      functionCallId = callId,
    )

  /** The content a live run queues to answer call [callId] to `monitor`. */
  private fun answerTo(callId: String) =
    Content(
      Role.USER,
      listOf(
        Part(
          functionResponse =
            FunctionResponse(name = "monitor", id = callId, response = mapOf("status" to "x"))
        )
      ),
    )

  /** Starts [tool]'s stream for [callId], as a run does once the pending answer is queued. */
  private suspend fun LiveStreamingTools.startStream(tool: BaseTool, callId: String) {
    val unused = run(tool, streamingToolContext(callId), emptyMap())
    onAnswersQueued(answerTo(callId))
  }

  /** A tool named `monitor` whose answers default to [WHEN_IDLE], running [onRun]. */
  private class ScheduledTool(private val onRun: () -> Any) : BaseTool("monitor", "A tool.") {
    override val responseScheduling = WHEN_IDLE

    override fun declaration(): FunctionDeclaration? = null

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = onRun()
  }

  /** The function responses in the next [count] requests sent to the model on this queue. */
  private suspend fun LiveRequestQueue.nextAnswers(count: Int): List<FunctionResponse> =
    (1..count).flatMap {
      val request = checkNotNull(receiveRequest()) { "queue closed before answer $it" }
      (request.input as ContentInput).content.parts.mapNotNull { part -> part.functionResponse }
    }

  /** A `monitor` tool whose stream completes [started], then runs [rest]. */
  private fun startedTool(
    started: CompletableDeferred<Unit>,
    rest: suspend () -> Unit = { awaitCancellation() },
  ) =
    DummyTool(name = "monitor") { _, _ ->
      flow<String> {
        started.complete(Unit)
        rest()
      }
    }

  private val chart = Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, 3)))
  private val chartMedia =
    FunctionResponsePart(
      inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))
    )

  /** The answer a [ScheduledTool] streaming [value] for call `c1` sends the model. */
  private suspend fun relayed(value: Any): FunctionResponse {
    val queue = LiveRequestQueue()
    val tools = LiveStreamingTools(queue, "agent", "invocation", currentCoroutineContext())
    return try {
      tools.startStream(ScheduledTool { flowOf(value) }, "c1")
      queue.nextAnswers(1).single()
    } finally {
      withContext(NonCancellable) { tools.close() }
    }
  }

  @Test
  fun onAnswersQueued_handingOver_neverStartsTheStream() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      tools.handingOver = { true }
      var started = false
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { started = true } }

      val closed: List<Content>
      try {
        val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
        tools.onAnswersQueued(answerTo("c1"))
        yield()
      } finally {
        closed = withContext(NonCancellable) { tools.close().streams }
      }

      assertWithMessage("a stream answered alongside a handover should never start")
        .that(started)
        .isFalse()
      assertThat(closed.flatMap { it.parts }.map { it.functionResponse?.id }).containsExactly("c1")
    }
  }

  @Test
  fun onAnswersQueued_callerHasHungUp_neverStartsTheStream(): Unit = runBlocking {
    val queue = LiveRequestQueue().apply { close() }
    val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
    var started = false
    val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { started = true } }

    val closed: List<Content>
    try {
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))
      yield()
    } finally {
      closed = withContext(NonCancellable) { tools.close().streams }
    }

    assertWithMessage("a stream whose pending answer was dropped should never start")
      .that(started)
      .isFalse()
    // Answered as pending by `run`, so `close` still returns a final answer though it never ran.
    assertThat(closed.flatMap { it.parts }.map { it.functionResponse?.id }).containsExactly("c1")
  }

  private val early = LiveRequest(ContentInput(userMessage("early")))
  private val late = LiveRequest(ContentInput(userMessage("late")))

  @Test
  fun liveRequests_inputTakenBeforeTheStreamReads_reachesOnlyItsFirstCollection(): Unit =
    runBlocking {
      val tools = toolsFor()
      val firstHeard = CompletableDeferred<LiveRequest>()
      val secondReading = CompletableDeferred<Unit>()
      val secondHeard = CompletableDeferred<LiveRequest>()
      // Sends a value first, so reading is not the stream's first step.
      val tool =
        DummyTool(name = "monitor") { context, _ ->
          flow {
            emit("ready")
            firstHeard.complete(context.liveRequests.first())
            val second = context.liveRequests.onStart { secondReading.complete(Unit) }.first()
            secondHeard.complete(second)
          }
        }

      val heard =
        try {
          val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
          tools.copyInput(early)
          tools.onAnswersQueued(answerTo("c1"))
          withTimeout(5.seconds) { secondReading.await() }
          tools.copyInput(late)
          withTimeoutOrNull(5.seconds) { listOf(firstHeard.await(), secondHeard.await()) }
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(heard).containsExactly(early, late).inOrder()
    }

  @Test
  fun liveRequests_inputClosedBeforeTheStreamReads_deliversWhatWasTakenThenEnds(): Unit =
    runBlocking {
      val tools = toolsFor()
      val heard = CompletableDeferred<List<LiveRequest>>()
      val tool =
        DummyTool(name = "monitor") { context, _ ->
          flow<String> { heard.complete(context.liveRequests.toList()) }
        }

      val all =
        try {
          val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
          tools.copyInput(early)
          tools.closeInput()
          tools.onAnswersQueued(answerTo("c1"))
          withTimeoutOrNull(5.seconds) { heard.await() }
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(all).containsExactly(early)
    }

  /** [count] distinct caller messages, named [prefix] and an index. */
  private fun requests(prefix: String, count: Int) =
    List(count) { LiveRequest(ContentInput(userMessage("$prefix $it"))) }

  @Test
  fun liveRequests_heldUpToTheLimit_firstCollectionHearsItAndAllLaterInput(): Unit = runBlocking {
    val tools = toolsFor()
    val limit = LiveStreamingTools.HELD_INPUT_LIMIT
    val read = CompletableDeferred<Unit>()
    val reading = CompletableDeferred<Unit>()
    val heard = CompletableDeferred<List<LiveRequest>>()
    val tool =
      DummyTool(name = "monitor") { context, _ ->
        flow<String> {
          read.await()
          val all = context.liveRequests.onStart { reading.complete(Unit) }.take(2 * limit).toList()
          heard.complete(all)
        }
      }
    val held = requests("held", limit)
    // Past the limit too, which only the first collection lifts.
    val later = requests("later", limit)

    val all =
      try {
        val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
        held.forEach(tools::copyInput)
        tools.onAnswersQueued(answerTo("c1"))
        read.complete(Unit)
        withTimeout(5.seconds) { reading.await() }
        later.forEach(tools::copyInput)
        withTimeoutOrNull(5.seconds) { heard.await() }
      } finally {
        withContext(NonCancellable) { tools.close() }
      }

    assertThat(all).containsExactlyElementsIn(held + later).inOrder()
  }

  /** What a stream's first read hears when the run takes `early`, then runs [fill], then `late`. */
  private fun firstHeardAfter(fill: LiveStreamingTools.() -> Unit): LiveRequest? = runBlocking {
    val tools = toolsFor()
    val read = CompletableDeferred<Unit>()
    val reading = CompletableDeferred<Unit>()
    val heard = CompletableDeferred<LiveRequest>()
    val tool =
      DummyTool(name = "monitor") { context, _ ->
        flow<String> {
          read.await()
          heard.complete(context.liveRequests.onStart { reading.complete(Unit) }.first())
        }
      }
    try {
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.copyInput(early)
      tools.fill()
      tools.onAnswersQueued(answerTo("c1"))
      read.complete(Unit)
      withTimeout(5.seconds) { reading.await() }
      tools.copyInput(late)
      withTimeoutOrNull(5.seconds) { heard.await() }
    } finally {
      withContext(NonCancellable) { tools.close() }
    }
  }

  @Test
  fun liveRequests_moreRequestsThanTheHoldKeeps_firstReadHearsOnlyInputFromThen() {
    val first = firstHeardAfter {
      requests("filler", LiveStreamingTools.HELD_INPUT_LIMIT).forEach(::copyInput)
    }

    assertThat(first).isSameInstanceAs(late)
  }

  @Test
  fun liveRequests_moreBytesThanTheHoldKeeps_firstReadHearsOnlyInputFromThen() {
    val audio =
      Blob(mimeType = "audio/pcm", data = ByteArray(LiveStreamingTools.HELD_INPUT_BYTES.toInt()))

    val first = firstHeardAfter { copyInput(LiveRequest(RealtimeInput.Audio(audio))) }

    assertThat(first).isSameInstanceAs(late)
  }

  @Test
  fun liveRequests_moreAnswerMediaThanTheHoldKeeps_firstReadHearsOnlyInputFromThen() {
    val image =
      FunctionResponseBlob(
        mimeType = "image/png",
        data = ByteArray(LiveStreamingTools.HELD_INPUT_BYTES.toInt()),
      )
    val answer =
      FunctionResponse(name = "render", id = "r1", parts = listOf(FunctionResponsePart(image)))

    val first = firstHeardAfter {
      copyInput(
        LiveRequest(ContentInput(Content(Role.USER, listOf(Part(functionResponse = answer)))))
      )
    }

    assertThat(first).isSameInstanceAs(late)
  }

  @Test
  fun liveRequests_streamSendsAnEventBeforeItReads_stillHearsEarlierInput(): Unit = runBlocking {
    val tools = toolsFor()
    val heard = CompletableDeferred<LiveRequest>()
    val listening = Event(content = Content(Role.MODEL, listOf(Part(text = "Listening..."))))
    val tool =
      DummyTool(name = "monitor") { context, _ ->
        flow {
          emit(listening)
          heard.complete(context.liveRequests.first())
        }
      }

    val first =
      try {
        val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
        tools.copyInput(early)
        tools.onAnswersQueued(answerTo("c1"))
        withTimeout(5.seconds) { tools.nextEvent() }.handled.complete(Unit)
        withTimeoutOrNull(5.seconds) { heard.await() }
      } finally {
        withContext(NonCancellable) { tools.close() }
      }

    assertThat(first).isSameInstanceAs(early)
  }

  @Test
  fun stopRunning_stopsTheStream_stopAllStillReturnsItsFinalAnswer() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))

      tools.stopRunning()

      val stopped = tools.stopAll().streams.flatMap { it.parts }.map { it.functionResponse?.id }
      val closed = tools.close().streams

      assertThat(stopped).containsExactly("c1")
      assertThat(closed).isEmpty()
    }
  }

  @Test
  fun onCallFailed_thenStopRunning_keepsTheQueuedFailureAnswer(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
    val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
    val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())

    tools.onCallFailed("c1")
    queue.sendContent(internalErrorContent(tool, "c1"))
    tools.stopRunning()
    queue.close()

    assertThat(queue.nextAnswers(1).map { it.id }).containsExactly("c1")
    assertThat(tools.close().streams).isEmpty()
  }

  @Test
  fun onCallFailed_idOfARunningStream_leavesItRunningAndStopKeepsTheFailureAnswer(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val started = CompletableDeferred<Unit>()
      val tool = startedTool(started)
      tools.startStream(tool, "c1")
      started.await()

      // A later call that reused the id failed, not the stream already running under it.
      tools.onCallFailed("c1")
      queue.sendContent(internalErrorContent(tool, "c1"))
      val stopped = tools.stopAll().streams.flatMap { it.parts }.map { it.functionResponse?.id }
      queue.close()

      // Still running when stopped, so it owes a final answer.
      assertThat(stopped).containsExactly("c1")
      assertThat(queue.nextAnswers(1).single().response).containsKey("error")
    }

  @Test
  fun onCallFailed_idOfAStreamThatThenEnds_thenStopRunning_keepsTheQueuedFailureAnswer(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val tool = startedTool(started) { release.await() }
      tools.startStream(tool, "c1")
      started.await()

      tools.onCallFailed("c1")
      queue.sendContent(internalErrorContent(tool, "c1"))
      // The stream then ends on its own before the stop.
      release.complete(Unit)
      yield()
      tools.stopRunning()
      queue.close()

      assertThat(queue.nextAnswers(1).single().response).containsKey("error")
    }

  @Test
  fun onCallFailed_itsStreamReplacedARunningOne_thenStopRunning_keepsTheFailureAnswer(): Unit =
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val started = CompletableDeferred<Unit>()
      tools.startStream(startedTool(started), "c1")
      started.await()
      val newer = DummyTool(name = "watch") { _, _ -> flow<String> { awaitCancellation() } }

      // The newer call's stream replaces the running one, then the newer call fails.
      val unused = tools.run(newer, streamingToolContext("c1"), emptyMap())
      tools.onCallFailed("c1")
      queue.sendContent(internalErrorContent(newer, "c1"))
      yield()
      tools.stopRunning()
      queue.close()

      assertThat(queue.nextAnswers(1).single().response).containsKey("error")
    }

  @Test
  fun onCallFailed_thenANewStreamUnderTheId_stopRunningDiscardsItsValues(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
    val started = CompletableDeferred<Unit>()
    val sent = CompletableDeferred<Unit>()
    val newer =
      DummyTool(name = "watch") { _, _ ->
        flow {
          emit("tick")
          sent.complete(Unit)
          awaitCancellation()
        }
      }
    tools.startStream(startedTool(started), "c1")
    started.await()
    tools.onCallFailed("c1")

    // A newer stream under the id replaces the earlier one, and its values are not kept.
    tools.startStream(newer, "c1")
    sent.await()
    tools.stopRunning()
    queue.close()

    assertThat(queue.receiveRequest()).isNull()
  }

  @Test
  fun onBeforeConnect_cancelsAStreamThatNeverStarted_closeStillReturnsItsFinalAnswer() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }

      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onBeforeConnect()

      assertThat(tools.close().streams.flatMap { it.parts }.map { it.functionResponse?.id })
        .containsExactly("c1")
    }
  }

  @Test
  fun close_afterARefusedRepeat_returnsAFinalAnswerForTheRepeatToo() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))

      val repeat = tools.run(tool, streamingToolContext("c2"), emptyMap())

      val stopped = tools.close().streams.flatMap { it.parts }.map { it.functionResponse?.id }

      assertThat((repeat as Map<*, *>)["status"].toString()).contains("already running")
      assertThat(stopped).containsExactly("c1", "c2")
    }
  }

  @Test
  fun close_sameCallIdOwedTwice_returnsOneFinalAnswer() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onBeforeConnect()
      // Re-running the same id after onBeforeConnect owes it twice, but close answers each id once.
      val again = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))

      val stopped = tools.close().streams.flatMap { it.parts }.map { it.functionResponse?.id }

      assertThat((again as Map<*, *>)["status"].toString()).contains("pending")
      assertThat(stopped).containsExactly("c1")
    }
  }

  @Test
  fun close_repeatOfAReplacedCall_returnsAFinalAnswerForTheRepeat() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))
      val repeat = tools.run(tool, streamingToolContext("c2"), emptyMap())

      // c1 again with other arguments replaces the first, so it must inherit c2's final answer.
      val replacement = tools.run(tool, streamingToolContext("c1"), mapOf("symbol" to "silver"))
      tools.onAnswersQueued(answerTo("c1"))

      val stopped = tools.close().streams.flatMap { it.parts }.map { it.functionResponse?.id }

      assertThat((repeat as Map<*, *>)["status"].toString()).contains("already running")
      assertThat((replacement as Map<*, *>)["status"].toString()).contains("pending")
      assertThat(stopped).containsExactly("c1", "c2")
    }
  }

  @Test
  fun close_streamThatEndedOnItsOwn_returnsAFinishedAnswerForItAndItsRepeat() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val release = CompletableDeferred<Unit>()
      val tool =
        DummyTool(name = "ticker") { _, _ ->
          flow {
            release.await()
            emit("tick")
          }
        }
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))
      val repeat = tools.run(tool, streamingToolContext("c2"), emptyMap())

      release.complete(Unit)
      yield()
      val closed = tools.close().streams.flatMap { it.parts }.mapNotNull { it.functionResponse }

      assertThat((repeat as Map<*, *>)["status"].toString()).contains("already running")
      val finished = mapOf("status" to "ticker finished streaming; no more updates will arrive.")
      assertThat(closed.associate { it.id to it.response })
        .containsExactly("c1", finished, "c2", finished)
    }
  }

  @Test
  fun close_streamThatFailed_returnsAnErrorAnswerWithoutTheErrorText() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "ticker") { _, _ -> flow<String> { error("secret detail") } }
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))

      yield()
      val closed = tools.close().streams.flatMap { it.parts }.mapNotNull { it.functionResponse }

      assertThat(closed.map { it.id to it.response })
        .containsExactly(
          "c1" to
            mapOf(
              "status" to "ticker stopped streaming after an error; no more updates will arrive."
            )
        )
    }
  }

  @Test
  fun nextEvent_streamPausesItsNode_throwsThePauseAfterTheEventSentBefore() {
    runBlocking(InNodeRun) {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val streamReq = RequestInput("r2", "Second?")
      val pause = NodeInterruptedException(streamReq)
      val sending = CompletableDeferred<Unit>()
      val paused = CompletableDeferred<Unit>()
      val message = Event(content = Content(Role.MODEL, listOf(Part(text = "checking"))))
      val monitor =
        DummyTool(name = "monitor") { _, _ ->
          flow {
            sending.complete(Unit)
            emit(message)
          }
        }
      val approve =
        DummyTool(name = "approve") { _, _ ->
          flow<String> {
            try {
              throw pause
            } finally {
              paused.complete(Unit)
            }
          }
        }
      tools.startStream(monitor, "c1")
      tools.startStream(approve, "c2")
      // On this single-threaded loop, both streams have run by now: one sent, one paused.
      sending.await()
      paused.await()

      // Assert: the model gets nothing for the pause, and the caller gets the message first.
      queue.close()
      assertWithMessage("a paused stream sent an answer").that(queue.receiveRequest()).isNull()
      assertThat(tools.nextEvent().event.content?.text()).isEqualTo("checking")
      val thrown =
        assertFailsWith<NodeInterruptedException> { withTimeout(5.seconds) { tools.nextEvent() } }
      assertThat(thrown).isSameInstanceAs(pause)
      val inlineReq = RequestInput("r1", "First?")
      val combined =
        assertFailsWith<NodeInterruptedException> {
          tools.rethrowWithPauseRequests(NodeInterruptedException(inlineReq))
        }
      assertThat(combined.requests).containsExactly(inlineReq, streamReq).inOrder()
      val closed = tools.close().streams.flatMap { it.parts }.mapNotNull { it.functionResponse }
      assertThat(closed.single { it.id == "c2" }.response)
        .containsExactly(
          "status",
          "approve stopped streaming when its live session ended; no more updates will arrive.",
        )
    }
  }

  @Test
  fun stopAll_streamWhoseCleanupThrows_sendsNoErrorAnswer(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
    val stream = flow<String> { awaitCancellation() }.onCompletion { error("cleanup failed") }
    val tool = DummyTool(name = "monitor") { _, _ -> stream }
    val closed: List<Content>
    try {
      val unused = tools.run(tool, streamingToolContext("c1"), emptyMap())
      tools.onAnswersQueued(answerTo("c1"))
      yield()
    } finally {
      closed = withContext(NonCancellable) { tools.close().streams }
    }
    queue.close()

    assertWithMessage("a stream that was stopped sent an answer")
      .that(queue.receiveRequest())
      .isNull()
    // Its stop still records a final answer; only the queue must stay empty.
    assertThat(closed.flatMap { it.parts }.map { it.functionResponse?.id }).containsExactly("c1")
  }

  @Test
  fun stopAll_valuesAlreadyQueued_areNeverReceived(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
    val queued = CompletableDeferred<Unit>()
    val ended = CompletableDeferred<Unit>()
    // One stream is still running at the stop, and one has already ended.
    val running =
      DummyTool(name = "monitor") { _, _ ->
        flow {
          emit("tick")
          queued.complete(Unit)
          awaitCancellation()
        }
      }
    val finite =
      DummyTool(name = "counter") { _, _ ->
        flow { emit("last") }.onCompletion { ended.complete(Unit) }
      }
    try {
      for ((tool, id) in listOf(running to "c1", finite to "c2")) {
        val unused = tools.run(tool, streamingToolContext(id), emptyMap())
        tools.onAnswersQueued(answerTo(id))
      }
      queued.await()
      ended.await()
    } finally {
      withContext(NonCancellable) { tools.close() }
    }
    queue.close()

    assertWithMessage("a stopped stream's queued value was received")
      .that(queue.receiveRequest())
      .isNull()
  }

  private fun CoroutineScope.toolsFor(queue: LiveRequestQueue = LiveRequestQueue()) =
    LiveStreamingTools(queue, "agent", "invocation", coroutineContext)

  private fun b1Answer() =
    Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))

  @Test
  fun stopAll_backgroundAnswerStillQueued_isNeverReceived(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val tools = toolsFor(queue)
    tools.onCallFailed("b1")
    tools.runInBackground(DummyTool("lookup"), "b1", b1Answer()) { b1Answer() }
    tools.nextEvent().handled.complete(Unit)
    yield()
    val unused = tools.close()
    queue.close()

    assertWithMessage("queued answer was received").that(queue.receiveRequest()).isNull()
  }

  @Test
  fun stopRunning_keepingABackgroundAnswer_leavesOnlyItQueued() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      for (callId in listOf("b1", "b2")) {
        val answer =
          Event(invocationId = "invocation", author = "agent", content = answerTo(callId))
        tools.runInBackground(DummyTool("lookup"), callId, answer) { answer }
        // The caller stores the answer, so the call queues it for the model and finishes.
        tools.nextEvent().handled.complete(Unit)
        yield()
      }

      tools.stopRunning(keepAnswersTo = setOf("b1"))
      queue.close()

      val received = (queue.receiveRequest()?.input as? ContentInput)?.content
      assertThat(received).isEqualTo(answerTo("b1"))
      assertWithMessage("an answer not kept was received").that(queue.receiveRequest()).isNull()
    }
  }

  @Test
  fun onAnswersQueued_backgroundCallAnswersDuringAHandover_owesItNoStoppedAnswer(): Unit =
    runBlocking {
      val tools = toolsFor().apply { handingOver = { true } }
      tools.runInBackground(DummyTool("lookup"), "b1", b1Answer()) { b1Answer() }
      tools.nextEvent().handled.complete(Unit)
      yield()

      assertThat(tools.stopAll().background).isEmpty()
    }

  @Test
  fun stopAll_backgroundCallSwallowingItsCancellation_neverHandsOverItsAnswer(): Unit =
    runBlocking {
      val tools = toolsFor()
      tools.runInBackground(DummyTool("lookup"), "b1", b1Answer()) {
        try {
          awaitCancellation()
        } catch (_: CancellationException) {}
        b1Answer()
      }
      yield()

      assertThat(tools.stopAll().background).hasSize(1)
      assertThat(tools.drainEvents()).isEmpty()
    }

  @Test
  fun runInBackground_callThrowingAnError_isAnsweredWithAnError(): Unit = runBlocking {
    val tools = toolsFor()
    val started = CompletableDeferred<Unit>()
    val monitor = startedTool(started)
    tools.startStream(monitor, "c1")
    started.await()
    val err = Event(invocationId = "invocation", author = "agent")

    // Repeating monitor before failing owes b1 no final answer, and c1's stream keeps running.
    tools.runInBackground(DummyTool("lookup"), "b1", err) {
      val unused = tools.run(monitor, streamingToolContext("b1"), emptyMap())
      throw AssertionError("secret")
    }
    tools.runInBackground(monitor, "c1", err) { error("secret") }
    val delivered =
      List(2) {
        withTimeout(5.seconds) { tools.nextEvent() }.also { it.handled.complete(Unit) }.event
      }

    assertThat(delivered.flatMap { it.functionResponses() }.associate { it.id to it.response })
      .containsExactly(
        "b1",
        mapOf("error" to "Invoking `lookup()` failed with an internal error."),
        "c1",
        mapOf("error" to "Invoking `monitor()` failed with an internal error."),
      )
    assertThat(tools.close().streams.flatMap { it.parts }.map { it.functionResponse?.id })
      .containsExactly("c1")
  }

  @Test
  fun runInBackground_sequential_runsInOrderContinuesAfterErrorAndDeliversAtClose(): Unit =
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val errorEvent = Event(invocationId = "invocation", author = "agent")
      val order = mutableListOf<String>()
      fun answer(id: String) =
        Event(invocationId = "invocation", author = "agent", content = answerTo(id))
      tools.runInBackground(DummyTool("a"), "a1", errorEvent, sequential = true) {
        order += "start:a"
        delay(20.milliseconds)
        order += "end:a"
        answer("a1")
      }
      tools.runInBackground(DummyTool("b"), "b1", errorEvent, sequential = true) {
        order += "b"
        throw AssertionError("secret")
      }
      tools.runInBackground(DummyTool("c"), "c1", errorEvent, sequential = true) {
        order += "c"
        answer("c1")
      }

      // awaitRunningCalls drains without completing ToolEvent.handled, as clean close / hang-up
      // does; each call starts only once the slow caller has taken the previous answer.
      val delivered = mutableListOf<Event>()
      withTimeout(5.seconds) {
        tools.awaitRunningCalls(2.seconds) {
          delay(10.milliseconds)
          delivered += it.event
          order += "took"
          true
        }
      }
      val unused = tools.close()

      assertThat(order)
        .containsExactly("start:a", "end:a", "took", "b", "took", "c", "took")
        .inOrder()
      assertThat(delivered.flatMap { it.functionResponses() }.map { it.id to it.response.keys })
        .containsExactly("a1" to setOf("status"), "b1" to setOf("error"), "c1" to setOf("status"))
        .inOrder()
    }

  @Test
  fun runInBackground_sequential_stopOrPauseSkipsQueuedSecondCall(): Unit =
    runBlocking(InNodeRun) {
      val errorEvent = Event(invocationId = "invocation", author = "agent")
      val stopping = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val started = CompletableDeferred<Unit>()
      var ranAfterStop = false
      stopping.runInBackground(DummyTool("lookup"), "a1", errorEvent, sequential = true) {
        started.complete(Unit)
        awaitCancellation()
      }
      stopping.runInBackground(DummyTool("notify"), "a2", errorEvent, sequential = true) {
        ranAfterStop = true
        null
      }
      started.await()
      val stopped = stopping.close().background

      val pausing = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val pause = NodeInterruptedException()
      var ranAfterPause = false
      pausing.runInBackground(DummyTool("a"), "p1", errorEvent, sequential = true) { throw pause }
      pausing.runInBackground(DummyTool("b"), "p2", errorEvent, sequential = true) {
        ranAfterPause = true
        null
      }
      assertThat(assertFailsWith<NodeInterruptedException> { pausing.nextEvent() })
        .isSameInstanceAs(pause)
      val unused = pausing.close()

      assertThat(ranAfterStop).isFalse()
      assertThat(ranAfterPause).isFalse()
      assertThat(
          stopped.flatMap { it.parts }.map { it.functionResponse?.id to it.functionResponse?.name }
        )
        .containsExactly("a1" to "lookup", "a2" to "notify")
    }

  @Test
  fun runInBackground_sequentialCallStartedAfterAPause_isSkipped(): Unit =
    runBlocking(InNodeRun) {
      val errorEvent = Event(invocationId = "invocation", author = "agent")
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val pause = NodeInterruptedException()
      var ranAfterPause = false
      tools.runInBackground(DummyTool("a"), "p1", errorEvent, sequential = true) { throw pause }
      assertThat(assertFailsWith<NodeInterruptedException> { tools.nextEvent() })
        .isSameInstanceAs(pause)

      tools.runInBackground(DummyTool("b"), "p2", errorEvent, sequential = true) {
        ranAfterPause = true
        null
      }
      val stopped = tools.close()

      assertThat(ranAfterPause).isFalse()
      assertThat(stopped.background).isEmpty()
    }

  @Test
  fun runInBackground_sequentialCallAfterACallThatPauses_isSkipped(): Unit =
    runBlocking(InNodeRun) {
      val errorEvent = Event(invocationId = "invocation", author = "agent")
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      var ranAfterPause = false
      tools.runInBackground(DummyTool("a"), "p1", errorEvent) { throw NodeInterruptedException() }
      tools.runInBackground(
        DummyTool("b"),
        "p2",
        errorEvent,
        sequential = true,
        after = setOf("p1"),
      ) {
        ranAfterPause = true
        null
      }

      assertFailsWith<NodeInterruptedException> { tools.nextEvent() }
      val unused = tools.close()

      assertThat(ranAfterPause).isFalse()
    }

  @Test
  fun awaitCalls_sequentialCallBehindAnUntakenAnswer_stillRuns(): Unit = runBlocking {
    val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
    val errorEvent = Event(invocationId = "invocation", author = "agent")
    val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("a1"))
    var ranB = false
    tools.runInBackground(DummyTool("a"), "a1", errorEvent, sequential = true) { answer }
    tools.runInBackground(DummyTool("b"), "b1", errorEvent, sequential = true) {
      ranB = true
      null
    }

    // Nobody takes a1's answer, as behind a handover, yet the wait for b1 alone lets it run.
    tools.awaitCalls(setOf("b1"), 2.seconds)
    val unused = tools.close()

    assertThat(ranB).isTrue()
  }

  @Test
  fun nextEvent_backgroundCallPausesItsNode_throwsThePauseAfterTheAnswerSentBefore(): Unit =
    runBlocking(InNodeRun) {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))
      val pause = NodeInterruptedException()
      val answered = CompletableDeferred<Unit>()
      val paused = CompletableDeferred<Unit>()
      tools.runInBackground(DummyTool("lookup"), "b1", answer) {
        answered.complete(Unit)
        answer
      }
      tools.runInBackground(DummyTool("approve"), "b2", answer) {
        try {
          throw pause
        } finally {
          paused.complete(Unit)
        }
      }
      // On this single-threaded loop, both calls have run by now: one answered, one paused.
      answered.await()
      paused.await()

      // Assert: the earlier answer comes first, then the pause itself, which gets no answer.
      assertThat(tools.nextEvent().event.functionResponses().map { it.id }).containsExactly("b1")
      assertThat(assertFailsWith<NodeInterruptedException> { tools.nextEvent() })
        .isSameInstanceAs(pause)
      val unused = tools.close()
    }

  @Test
  fun discardQueuedAnswers_rightAfterTheCallerStoredTheAnswer_dropsIt() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))
      tools.runInBackground(DummyTool("lookup"), "b1", answer) { answer }
      // A restart can discard as soon as the caller has stored the answer, before the call resumes.
      tools.nextEvent().handled.complete(Unit)
      assertThat(tools.discardQueuedAnswers(setOf(answer.id))).hasSize(1)
      yield()
      queue.close()

      assertWithMessage("an answer the fresh session's history holds was received")
        .that(queue.receiveRequest())
        .isNull()
    }
  }

  @Test
  fun discardQueuedAnswers_answerOnlyALaterHistoryHolds_dropsItThen() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))
      tools.runInBackground(DummyTool("lookup"), "b1", answer) { answer }
      tools.nextEvent().handled.complete(Unit)
      yield()

      // The first fresh session's history lacks the answer; the second one's holds it.
      assertThat(tools.discardQueuedAnswers(emptySet())).isEmpty()
      assertThat(tools.discardQueuedAnswers(setOf(answer.id))).hasSize(1)
      queue.close()

      assertWithMessage("an answer the second fresh session's history holds was received")
        .that(queue.receiveRequest())
        .isNull()
    }
  }

  @Test
  fun stopRunning_beforeTheCallerStoredABackgroundAnswer_neverQueuesIt() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))
      tools.runInBackground(DummyTool("lookup"), "b1", answer) { answer }
      val delivered = tools.nextEvent()

      tools.stopRunning()
      // A handover's turn still emits the event it took, after the stop.
      delivered.handled.complete(Unit)
      queue.close()

      assertWithMessage("a stopped background call's answer was received")
        .that(queue.receiveRequest())
        .isNull()
    }
  }

  @Test
  fun stopRunning_whileHandledIsEnqueuing_waitsForEnqueueToFinish() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", Dispatchers.Default)
      val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))
      tools.runInBackground(DummyTool("lookup"), "b1", answer) { answer }
      val delivered = tools.nextEvent()

      // A suspended receiveRequest() dispatches synchronously inside queue.enqueue(), letting the
      // test hold the completion handler mid-enqueue while stopRunning() cancels the call.
      val inEnqueue = CompletableDeferred<Unit>()
      val releaseEnqueue = CompletableDeferred<Unit>()
      val intercept =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (inEnqueue.complete(Unit)) runBlocking { releaseEnqueue.await() }
            Dispatchers.Default.dispatch(context, block)
          }
        }
      val waiting =
        launch(intercept, start = CoroutineStart.UNDISPATCHED) {
          val unused = queue.receiveRequest()
        }
      val completing = launch(Dispatchers.Default) { delivered.handled.complete(Unit) }
      val stoppedEarly =
        try {
          inEnqueue.await()
          val stopping = async(Dispatchers.Default) { tools.stopRunning() }
          val early = withTimeoutOrNull(100.milliseconds) { stopping.await() } != null
          releaseEnqueue.complete(Unit)
          withTimeout(5.seconds) { stopping.await() }
          early
        } finally {
          releaseEnqueue.complete(Unit)
          queue.close()
          withContext(NonCancellable) {
            completing.join()
            waiting.join()
            tools.close()
          }
        }

      assertWithMessage("stopRunning returned before an in-flight enqueue finished")
        .that(stoppedEarly)
        .isFalse()
    }
  }

  @Test
  fun stopAll_streamRunning_leavesNoStreamToStop() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val stop = DummyTool(name = "stop_streaming") { _, _ -> "ran" }
      val stopped: List<Content>
      val closed: List<Content>

      val answer =
        try {
          tools.startStream(tool, "c1")
          stopped = tools.stopAll().streams
          tools.run(stop, streamingToolContext("s1"), mapOf("function_name" to "monitor"))
        } finally {
          closed = withContext(NonCancellable) { tools.close().streams }
        }

      assertThat(stopped).hasSize(1)
      assertThat(answer)
        .isEqualTo(mapOf("status" to "No active streaming function named monitor found"))
      assertThat(closed).isEmpty()
    }
  }

  @Test
  fun requests_inputClosedBeforeCollection_completesEmpty() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      tools.closeInput()
      try {
        assertThat(tools.requests(streamingToolContext("c1")).toList()).isEmpty()
      } finally {
        withContext(NonCancellable) { tools.close() }
      }
    }
  }

  @Test
  fun requests_ownerNotStreaming_completesEmpty() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      try {
        val heard = withTimeout(5.seconds) { tools.requests(streamingToolContext("c1")).toList() }

        assertThat(heard).isEmpty()
      } finally {
        withContext(NonCancellable) { tools.close() }
      }
    }
  }

  @Test
  fun run_stopStreaming_stopsOnlyTheNamedTool() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val monitor = DummyTool(name = "monitor") { _, _ -> flow<String> { awaitCancellation() } }
      val news = DummyTool(name = "news") { _, _ -> flow<String> { awaitCancellation() } }
      val stop = DummyTool(name = "stop_streaming") { _, _ -> "ran" }
      val closed: List<Content>

      val answer =
        try {
          tools.startStream(monitor, "c1")
          tools.startStream(news, "n1")
          tools.run(stop, streamingToolContext("s1"), mapOf("function_name" to "monitor"))
        } finally {
          closed = withContext(NonCancellable) { tools.close().streams }
        }

      assertThat(answer)
        .isEqualTo(mapOf("status" to "Successfully stopped streaming function monitor"))
      // Only news is still streaming when the run ends.
      assertThat(closed.flatMap { it.parts }.map { it.functionResponse?.id }).containsExactly("n1")
    }
  }

  @Test
  fun run_stopStreamingWithANonStringName_failsAndNamesNoTarget() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val stop = DummyTool(name = "stop_streaming") { _, _ -> "ran" }
      val args = mapOf("function_name" to 42)

      val failure =
        try {
          assertFailsWith<IllegalArgumentException> {
            tools.run(stop, streamingToolContext("s1"), args)
          }
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(failure)
        .hasMessageThat()
        .isEqualTo("stop_streaming requires a string function_name.")
      // So a live turn orders the call as an ordinary one, which then gets this failure's answer.
      assertThat(stopTargetOf("stop_streaming", args)).isNull()
    }
  }

  @Test
  fun run_stopStreamingCancelledWhileItWaits_endsAtOnce() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val started = CompletableDeferred<Unit>()
      val cancelled = CompletableDeferred<Unit>()
      // Outlasts the one-second stop timeout, so the stop is still waiting when its caller cancels.
      val stubborn =
        DummyTool(name = "monitor") { _, _ ->
          flow<String> {
            try {
              started.complete(Unit)
              awaitCancellation()
            } finally {
              cancelled.complete(Unit)
              withContext(NonCancellable) { delay(1500.milliseconds) }
            }
          }
        }
      val stop = DummyTool(name = "stop_streaming") { _, _ -> "ran" }

      val joined =
        try {
          tools.startStream(stubborn, "c1")
          started.await()
          val stopCall = async {
            tools.run(stop, streamingToolContext("s1"), mapOf("function_name" to "monitor"))
          }
          cancelled.await()
          stopCall.cancel()
          withTimeoutOrNull(500.milliseconds) { stopCall.join() }
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertWithMessage("the stop should end once its caller is cancelled").that(joined).isNotNull()
    }
  }

  @Test
  fun relay_plainValue_carriesTheToolsScheduling() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)

      val sent =
        try {
          tools.startStream(ScheduledTool { flowOf("tick") }, "c1")
          queue.nextAnswers(1)
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(sent.map { it.response to it.scheduling })
        .containsExactly(mapOf("result" to "tick") to WHEN_IDLE)
    }
  }

  @Test
  fun relay_functionResponseValue_overridesOnlyTheToolsScheduling() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val silent =
        FunctionResponse(name = "other", response = mapOf("n" to 1), id = "x", scheduling = SILENT)
      val unscheduled = FunctionResponse(name = "other", response = mapOf("n" to 2))

      val sent =
        try {
          tools.startStream(ScheduledTool { flowOf(silent, unscheduled) }, "c1")
          queue.nextAnswers(2)
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      // The call it answers stays the run's to name.
      assertThat(sent)
        .containsExactly(
          FunctionResponse(
            name = "monitor",
            response = mapOf("n" to 1),
            id = "c1",
            scheduling = SILENT,
          ),
          FunctionResponse(
            name = "monitor",
            response = mapOf("n" to 2),
            id = "c1",
            scheduling = WHEN_IDLE,
          ),
        )
        .inOrder()
    }
  }

  @Test
  fun relay_toolWithoutAScheduling_sendsEachValuesOwn() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val interrupt =
        FunctionResponse(name = "monitor", response = mapOf("n" to 1), scheduling = INTERRUPT)
      val tool = DummyTool(name = "monitor") { _, _ -> flowOf(interrupt, "tick") }

      val sent =
        try {
          tools.startStream(tool, "c1")
          queue.nextAnswers(2)
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(sent.map { it.response to it.scheduling })
        .containsExactly(mapOf("n" to 1) to INTERRUPT, mapOf("result" to "tick") to null)
        .inOrder()
    }
  }

  @Test
  fun relay_functionResponseValueWithMedia_movesItIntoPartsAndKeepsItsScheduling(): Unit =
    runBlocking {
      val value =
        FunctionResponse(
          name = "other",
          response = mapOf("caption" to "a chart", "image" to chart),
          scheduling = SILENT,
        )

      assertThat(relayed(value))
        .isEqualTo(
          FunctionResponse(
            name = "monitor",
            response = mapOf("caption" to "a chart"),
            id = "c1",
            scheduling = SILENT,
            parts = listOf(chartMedia),
          )
        )
    }

  @Test
  fun relay_valueIsAResultWrappedMediaPart_sendsItAsAPart(): Unit = runBlocking {
    // What a `@Tool` returning `Flow<Part>` emits.
    val answer = relayed(mapOf(BaseTool.RESULT_KEY to chart))

    assertThat(answer.parts).containsExactly(chartMedia)
    assertThat(answer.response).isEmpty()
  }

  @Test
  fun relay_functionResponseValueWithParts_sendsThemBeforeTheMediaInItsPayload(): Unit =
    runBlocking {
      val own =
        FunctionResponsePart(
          fileData = FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://b/a")
        )
      val value =
        FunctionResponse(name = "other", response = mapOf("image" to chart), parts = listOf(own))

      assertThat(relayed(value).parts).containsExactly(own, chartMedia).inOrder()
    }

  @Test
  fun relay_streamFails_errorAnswerCarriesTheToolsScheduling() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)

      val sent =
        try {
          tools.startStream(ScheduledTool { flow<String> { error("secret") } }, "c1")
          queue.nextAnswers(1)
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(sent.map { it.response.keys to it.scheduling })
        .containsExactly(setOf("error") to WHEN_IDLE)
    }
  }

  @Test
  fun runInBackground_callFails_errorAnswerCarriesTheToolsScheduling() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val errorEvent = Event(invocationId = "invocation", author = "agent")

      val answer =
        try {
          tools.runInBackground(ScheduledTool { "done" }, "b1", errorEvent) { error("secret") }
          tools.nextEvent().event
        } finally {
          withContext(NonCancellable) { tools.close() }
        }

      assertThat(answer.functionResponses().map { it.response.keys to it.scheduling })
        .containsExactly(setOf("error") to WHEN_IDLE)
    }
  }

  @Test
  fun close_finalAnswers_carryTheToolsScheduling() {
    runBlocking {
      val tools = LiveStreamingTools(LiveRequestQueue(), "agent", "invocation", coroutineContext)
      val tool = ScheduledTool { flow<String> { awaitCancellation() } }
      val errorEvent = Event(invocationId = "invocation", author = "agent")

      tools.startStream(tool, "c1")
      tools.runInBackground(tool, "b1", errorEvent) { awaitCancellation() }
      val closed = tools.close()

      assertThat(
          (closed.streams + closed.background)
            .flatMap { it.parts }
            .mapNotNull { it.functionResponse }
            .map { it.id to it.scheduling }
        )
        .containsExactly("c1" to WHEN_IDLE, "b1" to WHEN_IDLE)
    }
  }

  @Test
  fun relay_streamedValueAndFailureAnswer_areQueuedAsTheAgentsOwn(): Unit = runBlocking {
    val queue = LiveRequestQueue()
    val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
    val tool =
      DummyTool(name = "ticker") { _, _ ->
        flow {
          emit("tick")
          error("secret detail")
        }
      }
    val requests =
      try {
        tools.startStream(tool, "c1")
        withTimeout(10.seconds) {
          listOf(checkNotNull(queue.receiveQueued()), checkNotNull(queue.receiveQueued()))
        }
      } finally {
        withContext(NonCancellable) { tools.close() }
      }

    // Both answers carry the call's id, but neither counts as the caller answering it.
    assertThat(requests.map { it.ownAnswer }).containsExactly(true, true)
  }

  @Test
  fun backgroundCallIds_keepsACallUntilItsQueuedAnswerIsTaken() {
    runBlocking {
      val queue = LiveRequestQueue()
      val tools = LiveStreamingTools(queue, "agent", "invocation", coroutineContext)
      val release = CompletableDeferred<Unit>()
      val answer = Event(invocationId = "invocation", author = "agent", content = answerTo("b1"))

      tools.runInBackground(DummyTool("lookup"), "b1", answer) {
        release.await()
        answer
      }
      assertThat(tools.backgroundCallIds()).containsExactly("b1")
      release.complete(Unit)
      tools.nextEvent().handled.complete(Unit)
      yield()
      assertThat(tools.backgroundCallIds()).containsExactly("b1")
      val queued = checkNotNull(queue.receiveQueued())
      assertThat(queued.ownAnswer).isTrue()
      tools.onRequestWritten(queued.request)

      assertThat(tools.backgroundCallIds()).isEmpty()
      val unused = tools.close()
    }
  }

  @Test
  fun backgroundCallIds_queueClosedBeforeHandledCompletes_doesNotKeepCall() = runBlocking {
    val queue = LiveRequestQueue()
    val tools = toolsFor(queue)
    tools.runInBackground(DummyTool("lookup"), "b1", b1Answer()) { b1Answer() }
    val delivered = tools.nextEvent()
    queue.close()
    delivered.handled.complete(Unit)
    yield()

    assertThat(tools.backgroundCallIds()).isEmpty()
    val unused = tools.close()
  }
}
