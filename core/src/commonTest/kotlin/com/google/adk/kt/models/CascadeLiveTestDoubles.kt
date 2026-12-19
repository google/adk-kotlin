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
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

internal const val MIME_TYPE = "audio/pcm"

/** What the user says, and what the model is primed to answer. */
internal const val UTTERANCE = "what is the weather"
internal const val ANSWER = "Sunny and 70."

/** Treats each audio chunk as one complete utterance of its bytes. */
internal class FakeStt : SpeechToText {
  val heard = mutableListOf<String>()
  var sessions = 0

  override fun transcribe(audio: Flow<AudioChunk>): Flow<SttEvent> = flow {
    sessions++
    audio.collect { chunk ->
      val text = chunk.blob.data!!.decodeToString()
      heard += text
      emit(SttEvent.Transcript(text, partial = false))
    }
  }
}

/** Synthesizes by prefixing, so output is traceable; throws instead on [failOn]. */
internal class FakeTts(private val failOn: String? = null) : TextToSpeech {
  val synthesized = mutableListOf<String>()

  override fun synthesize(text: Flow<String>): Flow<TtsEvent> = flow {
    text.collect { chunk ->
      if (chunk == failOn) throw IllegalStateException("TTS failed")
      synthesized += chunk
      emit(TtsEvent.Audio(AudioChunk(Blob(mimeType = MIME_TYPE, data = ttsAudio(chunk)))))
      emit(TtsEvent.SpokenOutput(chunk))
    }
  }

  companion object {
    const val PREFIX = "<tts>"

    fun ttsAudio(chunk: String): ByteArray = (PREFIX + chunk).encodeToByteArray()
  }
}

/**
 * A text model that replays one scripted response list per request, in order, and records its
 * requests and whether each response stream was closed. Unless told otherwise, it reports
 * [LlmCapabilities.deferredFunctionResponses], as Gemini does.
 */
internal class ScriptedReasoner(
  private val turns: List<List<LlmResponse>> = emptyList(),
  override val name: String = "scripted",
  private val deferredFunctionResponses: Boolean = true,
) : Model {
  val requests = mutableListOf<LlmRequest>()
  var closedStreams = 0

  override val capabilities: LlmCapabilities
    get() = super.capabilities.copy(deferredFunctionResponses = deferredFunctionResponses)

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
    requests += request
    try {
      for (response in turns.getOrNull(requests.size - 1).orEmpty()) emit(response)
    } finally {
      closedStreams++
    }
  }
}

/** A settable clock for the connection's playback estimate. */
internal class FakeClock(var value: Duration = Duration.ZERO) {
  fun now(): Duration = value
}

internal fun modelText(text: String, partial: Boolean = false) =
  LlmResponse(
    content = Content(role = Role.MODEL, parts = listOf(Part(text = text))),
    partial = partial,
  )

/** A response carrying one function call. */
internal fun call(
  name: String,
  args: Map<String, Any?>,
  partial: Boolean = false,
  id: String = "fc-1",
) =
  LlmResponse(
    content =
      Content(
        role = Role.MODEL,
        parts = listOf(Part(functionCall = FunctionCall(id = id, name = name, args = args))),
      ),
    partial = partial,
  )

/** The aggregate that closes a turn mixing speech with a tool call: its text, then the call. */
internal fun textAndCall(
  text: String,
  name: String,
  args: Map<String, Any?>,
  thought: String = "",
) =
  LlmResponse(
    content =
      Content(
        role = Role.MODEL,
        parts =
          listOfNotNull(
            Part(text = thought, thought = true).takeIf { thought.isNotEmpty() },
            Part(text = text),
            Part(functionCall = FunctionCall(id = "fc-1", name = name, args = args)),
          ),
      )
  )

/** Two streamed fragments, [text] and the rest of [whole], plus the aggregate repeating them. */
internal fun fragments(text: String, whole: String) =
  listOf(
    modelText(text, partial = true),
    modelText(whole.substring(text.length), partial = true),
    modelText(whole),
  )

/** Each word streamed as its own fragment, then the aggregate repeating them. */
internal fun partialsAndFull(words: List<String>) =
  words.map { modelText(it, partial = true) } + modelText(words.joinToString(""))

internal fun user(text: String) = Content(role = Role.USER, parts = listOf(Part(text = text)))

/** One frame of client audio, whose payload [FakeStt] reads back as text. */
internal fun audio(text: String) =
  RealtimeInput.Audio(Blob(mimeType = MIME_TYPE, data = text.encodeToByteArray()))

/** The request's history as the reasoner sees it: one entry per part, in order. */
internal fun LlmRequest.replayed(): List<String> = contents.flatMap { content ->
  content.parts.mapNotNull { part ->
    when {
      part.text != null -> "${content.role}:${part.text}"
      part.functionCall != null -> "call:${part.functionCall.name}"
      part.functionResponse != null -> "response:${part.functionResponse.name}"
      else -> null
    }
  }
}

/**
 * Returns the indices of response turns with fewer function responses than calls in the preceding
 * call turn, which the Vertex AI API rejects.
 */
internal fun LlmRequest.shortResponseTurns(): List<Int> =
  contents.indices.filter { i ->
    val responses = contents[i].parts.count { it.functionResponse != null }
    val calls = contents.getOrNull(i - 1)?.parts.orEmpty().count { it.functionCall != null }
    responses in 1 until calls
  }

internal fun LlmResponse.hasCall(): Boolean =
  content?.parts?.any { it.functionCall != null } == true

/**
 * Reads one turn off a directly driven connection, as the live flow would: up to its completion or
 * its function call, which pauses the turn until the function response arrives.
 */
internal suspend fun CascadeLiveConnection.drainTurn(): List<LlmResponse> =
  withTimeout(TIMEOUT) {
    receive()
      .transformWhile { response ->
        emit(response)
        response.turnComplete != true && !response.hasCall()
      }
      .toList()
  }

/** Reads one turn off the connection, as [drainTurn] does, when the responses do not matter. */
internal suspend fun CascadeLiveConnection.awaitTurn() {
  val unused = drainTurn()
}

/** Reads every response into [received] in the background, until the connection ends. */
internal fun CoroutineScope.collectInto(
  connection: LiveConnection,
  received: MutableList<LlmResponse>,
): Job = launch {
  while (true) {
    var any = false
    connection.receive().collect {
      any = true
      received += it
    }
    if (!any) return@launch
  }
}

/**
 * Waits until the connection has handled previously sent input and any turn started by that input
 * has sent its request. Each pass runs after already-queued work, which may queue another step.
 * [yield] covers a connection on the caller's event loop, and [CascadeLiveConnection.currentTurn]
 * covers one on its own serial dispatcher.
 */
internal suspend fun CascadeLiveConnection.settle() {
  repeat(SETTLE_PASSES) {
    yield()
    val unused = currentTurn()
  }
}

/** More [settle] passes than the longest chain of steps from audio to a turn's request. */
private const val SETTLE_PASSES = 8

/** Polls until [predicate] holds, failing after a timeout rather than hanging. */
internal suspend fun waitUntil(predicate: () -> Boolean) {
  withTimeout(5.seconds) { while (!predicate()) delay(10) }
}

/** A CascadeLive-style model whose connections read playback time from [now]. */
internal class ClockedCascadeLive(
  private val model: Model,
  private val stt: SpeechToText,
  private val tts: TextToSpeech?,
  private val now: () -> Duration,
) : Model by model {
  override suspend fun connect(request: LlmRequest): LiveConnection =
    CascadeLiveConnection(request, model, stt, tts, currentCoroutineContext(), now)
}

/**
 * Speaks its first chunk, as [audio] of 24 kHz PCM if set, signals [speaking], then waits to be
 * cancelled.
 */
internal class SingleWordGatedTts(private val audio: Duration? = null) : TextToSpeech {
  val synthesized = mutableListOf<String>()
  val speaking = CompletableDeferred<Unit>()

  override fun synthesize(text: Flow<String>): Flow<TtsEvent> = flow {
    text.collect { chunk ->
      synthesized += chunk
      val bytes = audio?.let { ByteArray((it.inWholeMilliseconds * 48).toInt()) }
      val data = bytes ?: FakeTts.ttsAudio(chunk)
      emit(TtsEvent.Audio(AudioChunk(Blob(mimeType = MIME_TYPE, data = data))))
      emit(TtsEvent.SpokenOutput(chunk))
      speaking.complete(Unit)
      awaitCancellation()
    }
  }
}

/** Speaks each chunk, signalling [speaking], then holds a turn that spoke open until [release]. */
internal class HeldTts : TextToSpeech {
  val speaking = CompletableDeferred<Unit>()
  val release = CompletableDeferred<Unit>()

  override fun synthesize(text: Flow<String>): Flow<TtsEvent> = flow {
    var spoke = false
    text.collect { chunk ->
      emit(TtsEvent.Audio(AudioChunk(Blob(mimeType = MIME_TYPE, data = FakeTts.ttsAudio(chunk)))))
      emit(TtsEvent.SpokenOutput(chunk))
      spoke = true
      speaking.complete(Unit)
    }
    if (spoke) release.await()
  }
}

internal val TIMEOUT = 60.seconds

/** Captures what a live run showed the client and the resulting stored session. */
internal class CascadeRun(val events: List<Event>, val session: Session)

/**
 * Runs an agent on [model] using [tools] through `Runner.runLive` with [queue] and [runConfig]
 * while [keepGoing] holds.
 */
internal suspend fun runCascadeLive(
  model: Model,
  queue: LiveRequestQueue,
  tools: List<BaseTool> = emptyList(),
  runConfig: RunConfig = RunConfig(streamingMode = StreamingMode.BIDI),
  keepGoing: suspend (Event) -> Boolean,
): CascadeRun {
  val sessionService = InMemorySessionService()
  val agent = LlmAgent(name = "root_agent", model = model, tools = tools)
  val runner = InMemoryRunner(agent = agent, appName = "app", sessionService = sessionService)
  val events =
    withTimeout(TIMEOUT) {
      runner
        .runLive("u", "s", queue, runConfig)
        .transformWhile {
          emit(it)
          keepGoing(it)
        }
        .toList()
    }
  return CascadeRun(events, sessionService.getSession(SessionKey("app", "u", "s"))!!)
}
