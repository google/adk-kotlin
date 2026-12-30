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

import com.google.adk.kt.artifacts.isAdkLiveArtifact
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.fromGenaiSdk
import com.google.adk.kt.types.isThoughtOrEmpty
import com.google.adk.kt.types.toGenaiSdk
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.LiveSession
import com.google.genai.kotlin.types.ActivityEnd as GenAiActivityEnd
import com.google.genai.kotlin.types.ActivityStart as GenAiActivityStart
import com.google.genai.kotlin.types.Blob as GenAiBlob
import com.google.genai.kotlin.types.Content as GenAiContent
import com.google.genai.kotlin.types.FunctionResponse as GenAiFunctionResponse
import com.google.genai.kotlin.types.LiveClientContextUpdate as GenAiLiveClientContextUpdate
import com.google.genai.kotlin.types.LiveClientContextUpdateTools as GenAiLiveClientContextUpdateTools
import com.google.genai.kotlin.types.LiveServerMessage as GenAiLiveServerMessage
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The operations [GeminiLiveConnection] needs from an open live session.
 *
 * The SDK's `LiveSession` is final and can only be obtained by opening a real websocket, so the
 * connection talks to this instead and tests supply their own implementation. It mirrors
 * [Gemini.GeminiModels], which exists for the same reason on the unary path.
 */
internal interface LiveSessionHandle {
  fun receive(): Flow<GenAiLiveServerMessage>

  suspend fun sendClientContent(turns: List<GenAiContent>, turnComplete: Boolean)

  suspend fun sendRealtimeInput(
    audio: GenAiBlob? = null,
    video: GenAiBlob? = null,
    audioStreamEnd: Boolean? = null,
    text: String? = null,
    activityStart: GenAiActivityStart? = null,
    activityEnd: GenAiActivityEnd? = null,
  )

  suspend fun sendToolResponse(functionResponses: List<GenAiFunctionResponse>)

  /** Defaults to throwing, so a test handle that does not expect an update fails loudly on one. */
  suspend fun sendContextUpdate(contextUpdate: GenAiLiveClientContextUpdate) {
    error("This session handle does not send context updates.")
  }

  suspend fun closeSession()

  /**
   * Drops the transport without a close frame, for when [closeSession] cannot send one.
   *
   * Defaults to doing nothing, which is right for a handle that owns no socket.
   */
  fun cancelSession() {}
}

/** The real [LiveSessionHandle], delegating to an open SDK session. */
internal class SdkLiveSessionHandle(private val session: LiveSession) : LiveSessionHandle {
  override fun receive(): Flow<GenAiLiveServerMessage> = session.receive()

  override fun cancelSession() {
    session.close()
  }

  override suspend fun sendClientContent(turns: List<GenAiContent>, turnComplete: Boolean) {
    session.sendClientContent(turns = turns, turnComplete = turnComplete)
  }

  override suspend fun sendRealtimeInput(
    audio: GenAiBlob?,
    video: GenAiBlob?,
    audioStreamEnd: Boolean?,
    text: String?,
    activityStart: GenAiActivityStart?,
    activityEnd: GenAiActivityEnd?,
  ) {
    session.sendRealtimeInput(
      audio = audio,
      video = video,
      audioStreamEnd = audioStreamEnd,
      text = text,
      activityStart = activityStart,
      activityEnd = activityEnd,
    )
  }

  override suspend fun sendToolResponse(functionResponses: List<GenAiFunctionResponse>) {
    session.sendToolResponse(functionResponses)
  }

  override suspend fun sendContextUpdate(contextUpdate: GenAiLiveClientContextUpdate) {
    session.sendContextUpdate(contextUpdate)
  }

  override suspend fun closeSession() {
    session.closeSession()
  }
}

/**
 * A [LiveConnection] over an open Gemini live session.
 *
 * Frames are mapped one at a time by [toLlmResponses]; transcriptions and the model's text are
 * aggregated across frames into non-partial responses alongside the streamed pieces, except input
 * transcription from a model whose [LlmCapabilities.liveFinalInputTranscription] says it arrives
 * final, while grounding is carried forward and tool calls are delivered as they arrive.
 *
 * A normal close ends [receive] quietly; a socket failure throws out of it unwrapped, and a
 * cancellation not caused by [closeSession] throws [IllegalStateException].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class GeminiLiveConnection(
  private val session: LiveSessionHandle,
  private val modelVersion: String?,
  private val closeTimeout: Duration = CLOSE_SESSION_TIMEOUT,
  // The collector's context; its Job is dropped so the pump keeps its own lifecycle.
  pumpContext: CoroutineContext = EmptyCoroutineContext,
  // Whether the session runs on Vertex AI, where sent contents must not carry part metadata.
  private val vertexAi: Boolean = false,
  // What the model supports, which decides how input is sent and its transcription delivered.
  private val capabilities: LlmCapabilities = LlmCapabilities(),
  override val reportsConsumedIndex: Boolean = false,
) : SingleCollectorLiveConnection(), ContextUpdateRefusalSignal, SentMessageCount {

  private val serverEnded = CompletableDeferred<Unit>()

  override val serverEnding: Job
    get() = serverEnded

  /** The code of the error the session closed with, if it closed with one. */
  private val closeCode = AtomicReference<Int?>(null)

  override val refusedContextUpdate: Boolean
    get() = closeCode.load() == CONTEXT_UPDATE_REFUSED_CLOSE_CODE

  /**
   * The id the server assigns this session, learned from the first setup-complete frame.
   *
   * It is stamped on every response so a consumer can attribute one to a session. It is
   * deliberately read from the stream rather than from the session object: the SDK does not retain
   * it.
   */
  private val liveSessionId = AtomicReference<String?>(null)

  /** Completed by [pump] on the first setup-complete frame; [awaitSetup] suspends on it. */
  private val setup = CompletableDeferred<Unit>()

  /** Makes [closeSession] run its teardown once. */
  private val closed = AtomicBoolean(false)

  /** The messages sent so far, each counted once its send returns. */
  private val sent = AtomicLong(0)

  override val sentMessages: Long
    get() = sent.load()

  /**
   * True for native-audio models on Vertex AI, where a turn completed after a tool response draws a
   * second reply. False on the Gemini API, which holds an open turn until one completes, and if any
   * answer is silent, even for a blocking call, since the tool response may then start no reply.
   */
  override fun sendsAnswersLast(content: Content): Boolean =
    vertexAi &&
      !capabilities.liveRealtimeText &&
      isGeminiLiveNativeAudio(modelVersion) &&
      content.parts.none { it.functionResponse?.scheduling == FunctionResponseScheduling.SILENT }

  private fun countSent() {
    val unused = sent.addAndFetch(1)
  }

  /**
   * Frames read off the session by [pump], buffered so a turn boundary never touches the socket.
   *
   * The session is read once for as long as it is open, so ending one turn's collection of [frames]
   * leaves the socket open for the next turn.
   */
  // The default buffer absorbs consumer jitter; `send` suspends when full, so no frame is dropped.
  private val frames = Channel<GenAiLiveServerMessage>(Channel.BUFFERED)

  /** Scope for [pump], tied to this connection and so to the one session it wraps. */
  private val pumpScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Default + pumpContext.minusKey(Job))

  /**
   * Reads the session into [frames] for the lifetime of the connection.
   *
   * Started eagerly, so frames arriving before the first collection are buffered rather than
   * missed, as they would be on a real socket.
   */
  // The lint cannot see the one-reader/serialized-writes guarantee this transport gives.
  @Suppress("UnsafeCoroutineCrossing")
  private val pump = pumpScope.launch {
    try {
      session.receive().collect { frame ->
        // A go-away means the server will close the session soon.
        if (frame.goAway != null) serverEnded.complete(Unit)
        frame.setupComplete?.let { ack ->
          ack.sessionId?.let { liveSessionId.store(it) }
          // complete() returns true only the first time, so this logs once per connection.
          if (setup.complete(Unit)) logger.info { "Live session established on $modelVersion." }
        }
        frames.send(frame)
      }
      // A stream that ends before setup must fail connect rather than leave it waiting.
      setup.completeExceptionally(IllegalStateException("The live session closed before setup."))
      frames.close()
    } catch (e: CancellationException) {
      setup.completeExceptionally(e)
      if (closed.load() || !isActive) {
        // A cancellation we asked for: close quietly so the collector sees a normal end.
        frames.close()
      } else {
        // The SDK's own job was cancelled under us; the collector must not mistake it for a close.
        frames.close(IllegalStateException("The live session ended unexpectedly.", e))
      }
      throw e
    } catch (e: Throwable) {
      // Recorded before the session counts as ended, so a watcher of serverEnding sees it.
      (e as? GenAiApiException)?.let { closeCode.store(it.code) }
      // After our own close the collector ends normally; otherwise it re-throws the real failure.
      setup.completeExceptionally(e)
      if (closed.load()) frames.close() else frames.close(e)
    }
  }

  init {
    pump.invokeOnCompletion { serverEnded.complete(Unit) }
  }

  /**
   * Suspends until the server confirms setup, throwing if the session is refused or closes first.
   *
   * [Gemini.connect] calls it before handing the connection over; a caller that constructs this
   * directly need not, since nothing else awaits [setup]. Closes the session on failure.
   */
  internal suspend fun awaitSetup() {
    try {
      setup.await()
    } catch (e: CancellationException) {
      closeSession()
      throw e
    } catch (e: Throwable) {
      closeSession()
      throw IllegalStateException("The live session failed to open.", e)
    }
  }

  /**
   * Input transcription chunks seen since the last flush; [outputTranscript] is its output twin.
   *
   * The server sends a transcription in pieces and does not reliably mark the last one, so the
   * aggregate is rebuilt here and flushed on a signal that the turn is over; the output aggregate
   * is also flushed at a tool call. Touched only from the receive path, which the single-collector
   * contract keeps to one coroutine at a time.
   */
  private var inputTranscript = StringBuilder()
  private var outputTranscript = StringBuilder()

  /**
   * Grounding accumulated across one collection's frames, reset when the collection ends.
   *
   * The frame that completes a turn usually carries none of its own, so citations are carried
   * forward to the full-text, tool-call or turn-complete response. Lives for one collection, as ADK
   * Python keeps it local to `receive`.
   */
  private var turnGrounding: GroundingMetadata? = null

  /**
   * The model's streamed text, aggregated across one collection's frames into non-partial full-text
   * responses. Mirrors ADK Python's `text`/`is_thought` locals in `receive`; touched only from the
   * receive path, like the aggregates above.
   */
  private var modelText = StringBuilder()
  private var modelTextIsThought = false

  /**
   * Ends the collection once the model completes a turn, so a caller reads one turn per collection
   * and the connection stays open for the next one. Mirrors ADK Python's
   * `GeminiLlmConnection.receive` (`models/gemini_llm_connection.py`), which breaks out of its
   * receive loop immediately after yielding turn-complete.
   */
  override fun responses(): Flow<LlmResponse> =
    turnResponses().onCompletion {
      // Reset per collection; the receive-path aggregates are kept local to one collection.
      turnGrounding = null
      modelText = StringBuilder()
      modelTextIsThought = false
    }

  /** One turn's responses: every frame up to and including the turn boundary, then the end. */
  private fun turnResponses(): Flow<LlmResponse> =
    frames.receiveAsFlow().transformWhile { message ->
      val content = message.serverContent
      // Any of these three ends transcription; the server does not mark the final chunk.
      val endOfSpeech =
        content?.interrupted == true ||
          content?.turnComplete == true ||
          content?.generationComplete == true

      // Merged first, so whichever response carries the turn's grounding has this frame's.
      val frameGrounding = content?.groundingMetadata?.fromGenaiSdk()
      frameGrounding?.let { turnGrounding = mergeGroundingMetadata(turnGrounding, it) }

      var flushed = false
      var heldInterrupted: LlmResponse? = null
      var bareInterruptMarker: LlmResponse? = null
      // A turn-ending or interrupting frame flushes its text, not the chunk.
      val willFlush = content?.turnComplete == true || content?.interrupted == true
      for (response in
        message.toLlmResponses(modelVersion = modelVersion, liveSessionId = liveSessionId.load())) {
        // The aggregate must reach the caller before turn-complete ends the collection.
        if (response.turnComplete == true && !flushed) {
          flushTranscripts { emit(it) }
          // The turn's grounding is decided before the full text clears it, so the warning sees it.
          warnOnIncompleteGrounding(frameGrounding ?: turnGrounding)
          // The aggregated text, with the turn's grounding, precedes turn-complete.
          if (modelText.isNotEmpty()) {
            emit(buildFullTextResponse(interrupted = response.interrupted == true))
          }
          flushed = true
        }
        when {
          // The model sends each utterance's transcription once and final, so none is joined.
          response.inputTranscription != null && capabilities.liveFinalInputTranscription -> {
            if (!response.inputTranscription.text.isNullOrEmpty()) {
              emit(
                response.copy(
                  inputTranscription = response.inputTranscription.copy(finished = true),
                  partial = false,
                )
              )
            }
          }
          response.inputTranscription != null -> {
            inputTranscript.append(response.inputTranscription.text.orEmpty())
            // Python guards its chunk yield on text; an end marker alone is not a chunk.
            if (!response.inputTranscription.text.isNullOrEmpty()) {
              emit(
                response.copy(
                  inputTranscription = response.inputTranscription.copy(finished = false),
                  partial = true,
                )
              )
            }
            if (response.inputTranscription.finished == true) {
              emit(inputTranscriptResponse())
            }
          }
          response.outputTranscription != null -> {
            outputTranscript.append(response.outputTranscription.text.orEmpty())
            if (!response.outputTranscription.text.isNullOrEmpty()) {
              emit(
                response.copy(
                  outputTranscription = response.outputTranscription.copy(finished = false),
                  partial = true,
                )
              )
            }
            if (response.outputTranscription.finished == true && outputTranscript.isNotEmpty()) {
              emit(outputTranscriptResponse())
            }
          }
          response.turnComplete == true -> {
            // This frame's grounding, else what the turn collected, else none.
            emit(response.copy(groundingMetadata = frameGrounding ?: turnGrounding))
            turnGrounding = null
          }
          response.content == null &&
            response.groundingMetadata == null &&
            response.interrupted &&
            response.turnComplete != true -> {
            // Converter's bare interruption marker; handled after the loop, with grounding.
            bareInterruptMarker = response
          }
          response.content != null && response.turnComplete != true -> {
            // A streamed model turn: accumulate its text; a flushing frame drops the chunk.
            val modelTurn = response.content
            val flushedText = mutableListOf<Part>()
            val pending = mutableListOf<Part>()
            for (part in modelTurn.parts) {
              val partText = part.text
              when {
                !partText.isNullOrEmpty() -> {
                  val isThought = part.thought == true
                  if (modelText.isNotEmpty() && isThought != modelTextIsThought) {
                    emit(buildFullTextResponse(withGrounding = false))
                    flushedText += pending
                    pending.clear()
                  }
                  modelText.append(partText)
                  modelTextIsThought = isThought
                  pending += part
                }
                modelText.isNotEmpty() && part.inlineData == null -> {
                  emit(buildFullTextResponse())
                  flushedText += pending
                  pending.clear()
                }
              }
            }
            if (willFlush) flushedText += pending
            // Strip by identity, as in ADK Python, so a repeated text part is not dropped.
            val kept = modelTurn.parts.filterNot { part -> flushedText.any { it === part } }
            if (kept.isNotEmpty()) emit(response.copy(content = modelTurn.copy(parts = kept)))
          }
          else -> emit(response)
        }
      }
      // A frame that only signals the end still has to flush.
      if (endOfSpeech && !flushed) {
        flushTranscripts { emit(it) }
      }
      // Interrupt: pending text to an interrupted full text; else a bare marker (audio: neither).
      if (content?.interrupted == true && content.turnComplete != true) {
        heldInterrupted =
          when {
            modelText.isNotEmpty() -> buildFullTextResponse(interrupted = true)
            bareInterruptMarker != null ->
              bareInterruptMarker.copy(groundingMetadata = turnGrounding).also {
                turnGrounding = null
              }
            else -> null
          }
      }
      // Python flushes transcripts before the interrupted response, so emit it after the flush.
      heldInterrupted?.let { emit(it) }
      // Emitted after the loop so usage leads; the call carries and clears the turn's grounding.
      message.toolCall?.functionCalls?.let { calls ->
        // Finished before the call, transcript last, so the user's speech can still go first.
        if (modelText.isNotEmpty()) emit(buildFullTextResponse())
        if (outputTranscript.isNotEmpty()) emit(outputTranscriptResponse())
        emit(
          LlmResponse(
            content =
              Content(
                role = Role.MODEL,
                parts = calls.map { Part(functionCall = it.fromGenaiSdk()) },
              ),
            groundingMetadata = turnGrounding,
            modelVersion = modelVersion,
            liveSessionId = liveSessionId.load(),
          )
        )
        turnGrounding = null
      }

      content?.turnComplete != true
    }

  /** Logs ADK Python's warning for a final grounding that has retrieval queries but no chunks. */
  private fun warnOnIncompleteGrounding(grounding: GroundingMetadata?) {
    if (
      grounding?.retrievalQueries?.isNotEmpty() == true && grounding.groundingChunks.isNullOrEmpty()
    ) {
      logger.warn {
        "Grounding metadata has ${grounding.retrievalQueries.size} retrieval queries but no " +
          "grounding chunks."
      }
    }
  }

  /**
   * Builds the turn's aggregated text as one non-partial response and clears the aggregate.
   *
   * [withGrounding] carries and then clears the turn's grounding, so a later response does not
   * duplicate it; a thought-switch flush passes it false, keeping grounding for the real turn end.
   */
  private fun buildFullTextResponse(
    interrupted: Boolean = false,
    withGrounding: Boolean = true,
  ): LlmResponse {
    val aggregated = modelText.toString()
    val isThought = modelTextIsThought
    modelText = StringBuilder()
    modelTextIsThought = false
    val grounding = if (withGrounding) turnGrounding else null
    if (withGrounding) turnGrounding = null
    return LlmResponse(
      content =
        Content(
          role = Role.MODEL,
          parts = listOf(Part(text = aggregated, thought = isThought.takeIf { it })),
        ),
      groundingMetadata = grounding,
      interrupted = interrupted,
      partial = false,
      modelVersion = modelVersion,
      liveSessionId = liveSessionId.load(),
    )
  }

  /** Emits the aggregated transcriptions built up since the last flush, and clears them. */
  private suspend fun flushTranscripts(emit: suspend (LlmResponse) -> Unit) {
    if (inputTranscript.isNotEmpty()) emit(inputTranscriptResponse())
    if (outputTranscript.isNotEmpty()) emit(outputTranscriptResponse())
  }

  private fun inputTranscriptResponse(): LlmResponse {
    val aggregated = inputTranscript.toString()
    inputTranscript = StringBuilder()
    return LlmResponse(
      inputTranscription = Transcription(text = aggregated, finished = true),
      partial = false,
      modelVersion = modelVersion,
      liveSessionId = liveSessionId.load(),
    )
  }

  private fun outputTranscriptResponse(): LlmResponse {
    val aggregated = outputTranscript.toString()
    outputTranscript = StringBuilder()
    return LlmResponse(
      outputTranscription = Transcription(text = aggregated, finished = true),
      partial = false,
      modelVersion = modelVersion,
      liveSessionId = liveSessionId.load(),
    )
  }

  override suspend fun sendHistory(history: List<Content>) {
    val contents = history.map { it.forLiveReplay().forBackend() }.filter { it.parts.isNotEmpty() }
    if (contents.isEmpty()) {
      logger.debug { "No history left to send after filtering it for live replay." }
      return
    }
    // Answered only if history ends with a user-role turn (function responses are user-role too).
    val turnComplete = contents.last().role == Role.USER
    // turnComplete starts the model's reply; an extra "." after it made models reply twice.
    session.sendClientContent(contents.map { it.toGenaiSdk() }, turnComplete)
    countSent()
  }

  override suspend fun sendContent(content: Content, partial: Boolean) {
    // Enforces the LiveConnection contract: invalid content throws before anything is sent.
    val input = ContentInput(content, partial)
    val answers = input.content.parts.mapNotNull { it.functionResponse }
    val rest = input.content.parts.filter { it.functionResponse == null }
    when {
      answers.isEmpty() -> sendTurn(input.content, input.partial)
      rest.isEmpty() -> sendAnswers(answers.map { it.toGenaiSdk() })
      sendsAnswersLast(input.content) -> {
        // The tool response refuses an answer without an id, so check before the turn goes out.
        require(answers.all { it.id != null }) { "A function response must have an id." }
        val toolResponse = answers.map { it.toGenaiSdk() }
        // Left open, the turn is answered in the reply the tool response starts.
        sendTurn(input.content.copy(parts = rest), partial = true)
        sendAnswers(toolResponse)
      }
      else -> {
        // Sent after the answers, the completed turn is answered too.
        sendAnswers(answers.map { it.toGenaiSdk() })
        sendTurn(input.content.copy(parts = rest), partial = false)
      }
    }
  }

  /** Sends [answers] as a tool response, the only frame that answers a call on every model. */
  private suspend fun sendAnswers(answers: List<GenAiFunctionResponse>) {
    session.sendToolResponse(answers)
    countSent()
  }

  /** Sends [content], which holds no function responses, as one user turn. */
  private suspend fun sendTurn(content: Content, partial: Boolean) {
    val text = content.parts.singleOrNull()?.text
    if (capabilities.liveRealtimeText && !partial && !text.isNullOrEmpty()) {
      // The model takes typed text as realtime input; client content there only seeds context.
      session.sendRealtimeInput(text = text)
      countSent()
      return
    }
    session.sendClientContent(
      listOf(content.copy(role = content.role ?: Role.USER).forBackend().toGenaiSdk()),
      turnComplete = !partial,
    )
    countSent()
  }

  private fun Content.forBackend(): Content = if (vertexAi) withoutPartMetadata() else this

  override suspend fun sendRealtime(input: RealtimeInput) {
    when (input) {
      is RealtimeInput.Audio -> {
        // Gemini closes the session on audio with no mime type, so default to its input format.
        val blob =
          input.blob.takeUnless { it.mimeType.isNullOrBlank() }
            ?: input.blob.copy(mimeType = DEFAULT_AUDIO_INPUT_MIME_TYPE)
        if (capabilities.liveMediaByMimeType) {
          if (!sendByMimeType(blob)) return
        } else {
          session.sendRealtimeInput(audio = blob.toGenaiSdk())
        }
      }
      is RealtimeInput.Video -> {
        if (capabilities.liveMediaByMimeType) {
          if (!sendByMimeType(input.blob)) return
        } else {
          session.sendRealtimeInput(video = input.blob.toGenaiSdk())
        }
      }
      RealtimeInput.AudioStreamEnd -> session.sendRealtimeInput(audioStreamEnd = true)
      RealtimeInput.ActivityStart -> session.sendRealtimeInput(activityStart = GenAiActivityStart())
      RealtimeInput.ActivityEnd -> session.sendRealtimeInput(activityEnd = GenAiActivityEnd())
    }
    countSent()
  }

  /** Sends audio as audio and images as video, or drops other media and returns false. */
  private suspend fun sendByMimeType(blob: Blob): Boolean {
    val mimeType = blob.mimeType.orEmpty()
    when {
      mimeType.startsWith("audio/") -> session.sendRealtimeInput(audio = blob.toGenaiSdk())
      mimeType.startsWith("image/") -> session.sendRealtimeInput(video = blob.toGenaiSdk())
      else -> {
        logger.warn { "Dropped realtime media of unsupported mime type '$mimeType'." }
        return false
      }
    }
    return true
  }

  override suspend fun sendContextUpdate(systemInstruction: Content?, tools: List<Tool>?) {
    // A model without context updates closes the session on one, so refuse it here.
    if (!capabilities.liveContextUpdates) {
      throw UnsupportedOperationException("$modelVersion takes no context updates.")
    }
    require(systemInstruction != null || tools != null) {
      "A context update needs a system instruction or tools."
    }
    session.sendContextUpdate(
      GenAiLiveClientContextUpdate(
        // The system role, as the instruction set up at connect time has.
        systemInstruction = systemInstruction?.copy(role = Role.SYSTEM)?.forBackend()?.toGenaiSdk(),
        // The wrapper is what tells "no tools" apart from "keep the current tools".
        tools = tools?.let { GenAiLiveClientContextUpdateTools(it.map(Tool::toGenaiSdk)) },
      )
    )
    countSent()
  }

  /** The observable close: the caller ended the conversation, or the run handed the agent over. */
  // Suspends in a finally, but inside NonCancellable and with both waits bounded.
  @Suppress("SuspendInFinally")
  override suspend fun closeSession() {
    // Idempotent per the LiveConnection contract: a second call is expected.
    if (!closed.compareAndSet(false, true)) return
    // NonCancellable: closeSession often runs while the caller is being cancelled.
    withContext(NonCancellable) {
      try {
        // Bounded here rather than by the caller: this block is uninterruptible.
        closeOrDrop(session, closeTimeout)
      } finally {
        // Cancelled after the session close, or the SDK reports a clean shutdown as an error.
        pumpScope.cancel()
        // Joined, so the postcondition is that the reader has stopped, not been asked to.
        withTimeoutOrNull(PUMP_JOIN_TIMEOUT) { pump.join() }
        frames.close()
      }
    }
  }

  internal companion object {
    /**
     * How long the graceful close waits for the SDK to queue and flush the close frame before the
     * socket is dropped anyway.
     *
     * Generous, because flushing the close frame takes milliseconds; the peer does not acknowledge
     * it, and the bound exists only so a stuck flush cannot make the enclosing run uncancellable.
     */
    private val CLOSE_SESSION_TIMEOUT = 10.seconds

    /** Closes [session] within [timeout], and drops its socket if the close did not complete. */
    internal suspend fun closeOrDrop(
      session: LiveSessionHandle,
      timeout: Duration = CLOSE_SESSION_TIMEOUT,
    ) {
      var closedGracefully = false
      try {
        closedGracefully =
          withTimeoutOrNull(timeout) {
            session.closeSession()
            true
          } == true
      } finally {
        if (!closedGracefully) {
          // The close frame was not flushed in time, so drop the SDK's socket or it stays open.
          logger.info { "Live session did not close cleanly; dropping the socket." }
          session.cancelSession()
        }
      }
    }

    /** How long teardown waits for the reader to unwind after it has been cancelled. */
    private val PUMP_JOIN_TIMEOUT = 5.seconds

    private val logger = LoggerFactory.getLogger(GeminiLiveConnection::class)
  }
}

/** Drops audio and internal `_adk_live` artifact references, which the model can't resolve. */
internal fun Content.withoutReplayOnlyParts(): Content =
  copy(parts = parts.filterNot { it.isAudio() || it.isAdkLiveArtifact() })

/**
 * Drops replay-only parts (see [withoutReplayOnlyParts]) and strips all thought signatures, which
 * live models reject when replayed from another model. A signed part left with only a thought, or
 * nothing, is dropped too.
 */
private fun Content.forLiveReplay(): Content =
  withoutReplayOnlyParts().let { content ->
    content.copy(
      parts =
        content.parts.mapNotNull { part ->
          if (part.thoughtSignature == null) {
            part
          } else {
            part.copy(thoughtSignature = null).takeUnless { it.isThoughtOrEmpty() }
          }
        }
    )
  }

/** Matches Python's `is_audio_part`: an `audio/` mime type on either binary field. */
private fun Part.isAudio(): Boolean =
  inlineData?.mimeType?.startsWith("audio/") == true ||
    fileData?.mimeType?.startsWith("audio/") == true

/**
 * A live connection that reports how many client messages it has sent, the setup excluded, which is
 * how the server numbers them in a resumption handle's last consumed index, and in what order it
 * splits mixed content into them.
 */
internal interface SentMessageCount {
  val sentMessages: Long

  /** Whether the session asked for transparent resumption, so its handles carry that index. */
  val reportsConsumedIndex: Boolean

  /** Whether mixed [content] goes as its other parts before its function responses. */
  fun sendsAnswersLast(content: Content): Boolean
}
