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

package com.google.adk.kt.litertlm

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.StreamingResponseAggregator
import com.google.adk.kt.types.Content as AdkContent
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall as AdkFunctionCall
import com.google.adk.kt.types.Part as AdkPart
import com.google.ai.edge.litertlm.Content as LiteRtLmContent
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message as LiteRtLmMessage
import com.google.ai.edge.litertlm.MessageCallback
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A [Model] implementation that uses the LiteRT-LM runtime to generate content.
 *
 * When this model owns its [Engine] (via [LiteRtLmModel.create] taking an [EngineConfig]), callers
 * must not invoke `model.engine.initialize()` directly concurrently with [close]; the model
 * initializes the engine lazily on the first [generateContent] call.
 *
 * @param engine The [Engine] to use for generation.
 * @param ownsEngine Whether this model owns the engine and should close it when closed.
 * @param name The name of the model.
 * @param coroutineContext The coroutine context used for blocking LiteRT-LM native calls
 *   (initialization, conversation creation, inference, and teardown). Defaults to [Dispatchers.IO]
 *   because LiteRT-LM JNI calls block OS threads, and is injectable so virtual-time tests can pass
 *   [kotlin.coroutines.EmptyCoroutineContext] (for test fakes only; do not combine
 *   [kotlin.coroutines.EmptyCoroutineContext] with a [Dispatchers.Unconfined] collector on a real
 *   native engine).
 */
class LiteRtLmModel
private constructor(
  val engine: LiteRtLmEngine,
  private val ownsEngine: Boolean = false,
  override val name: String = "LiteRtLmModel",
  // LiteRT-LM JNI calls block OS threads; default to Dispatchers.IO (matching SpringAiModel).
  @Suppress("GlobalCoroutineDispatchers") coroutineContext: CoroutineContext = Dispatchers.IO,
) : Model, AutoCloseable {

  /**
   * Ownership state for the single in-flight turn (serialized by [conversationMutex]).
   * [cancelLock] serializes [LiteRtLmConversation.cancelProcess] (non-blocking `tryLock()`) against
   * [released] / [LiteRtLmConversation.close] (blocking `lock()` on [blockingContext]).
   */
  private class Turn(
    val conversation: LiteRtLmConversation,
    val originalDto: LiteRtLmConversationDto,
  ) {
    var job: Job? = null
    val sendState = AtomicInteger(SEND_NOT_STARTED)
    val done = CompletableDeferred<Unit>()
    val closeCancelFinished = CompletableDeferred<Unit>()
    val cancelLock = ReentrantLock()
    var released: Boolean = false
    val cancelledByClose = AtomicBoolean(false)

    val started: Boolean
      get() = sendState.get() == SEND_STARTED
  }

  // Strip any caller Job so switching to blockingContext never breaks structured concurrency or
  // overrides NonCancellable during cleanup.
  private val blockingContext: CoroutineContext = coroutineContext.minusKey(Job)

  // Guards closed, activeOps, engineClosed, activeTurn, and activeConversation. Never held across
  // blocking JNI, Job.cancel(), or coroutine suspension. A conversation lives in either
  // activeConversation (unowned, quiescent) or activeTurn (owned by the active turn), never both.
  private val stateLock = Any()

  private var closed: Boolean = false

  private var activeOps: Int = 0

  private var engineClosed: Boolean = false

  private var activeTurn: Turn? = null

  private val activeConversation = ActiveLiteRtLmConversation()

  private val conversationMutex = Mutex()

  /** The media kinds the engine takes, known only for a [DefaultLiteRtLmEngine]; others get all. */
  internal val media: MediaSupport =
    (engine as? DefaultLiteRtLmEngine)?.engineConfig?.let {
      MediaSupport(images = it.visionBackend != null, audio = it.audioBackend != null)
    } ?: MediaSupport()

  companion object {
    private val logger = LoggerFactory.getLogger(LiteRtLmModel::class)

    private const val CLOSED_MESSAGE = "LiteRtLmModel is closed."

    private const val SEND_NOT_STARTED = 0
    private const val SEND_STARTED = 1
    private const val SEND_CANCELLED_BEFORE_START = 2

    private const val START_OK = 0
    private const val START_CLOSED = 1
    private const val START_CANCELLED = 2

    private const val CANCEL_SUCCEEDED = 0
    private const val CANCEL_FAILED = 1
    private const val CANCEL_CONTENDED = 2

    private const val NON_STICKY_CANCEL_RETRY_INITIAL_MS = 50L
    private const val NON_STICKY_CANCEL_RETRY_MAX_MS = 200L
    private const val MAX_CANCEL_FAILURE_ATTEMPTS = 8
    private const val MAX_NON_STICKY_CANCEL_ATTEMPTS = 20

    /**
     * Creates a [LiteRtLmModel] instance with a pre-created [Engine]. The caller is responsible for
     * closing the [Engine] after any active [generateContent] flows have completed or been
     * cancelled, since [close] defers native conversation teardown while a turn is in flight.
     *
     * @param engine The pre-created [Engine] to wrap.
     * @param name The name of the model.
     */
    @JvmOverloads
    fun create(engine: Engine, name: String = "LiteRtLmModel"): LiteRtLmModel =
      @Suppress("GlobalCoroutineDispatchers")
      create(engine, name = name, coroutineContext = Dispatchers.IO)

    /**
     * Creates a [LiteRtLmModel] instance with a pre-created [Engine] and an explicit
     * [coroutineContext] for blocking native calls.
     *
     * @param engine The pre-created [Engine] to wrap.
     * @param name The name of the model.
     * @param coroutineContext The coroutine context used for blocking native calls.
     */
    fun create(
      engine: Engine,
      name: String = "LiteRtLmModel",
      coroutineContext: CoroutineContext,
    ): LiteRtLmModel =
      LiteRtLmModel(
        DefaultLiteRtLmEngine(engine),
        ownsEngine = false,
        name = name,
        coroutineContext = coroutineContext,
      )

    /**
     * Creates a [LiteRtLmModel] instance with a custom [LiteRtLmEngine]. Used primarily for
     * testing. The caller is responsible for closing the [LiteRtLmEngine] after any active
     * [generateContent] flows have completed or been cancelled.
     *
     * @param engine The [LiteRtLmEngine] to wrap.
     * @param name The name of the model.
     */
    @JvmOverloads
    fun create(engine: LiteRtLmEngine, name: String = "LiteRtLmModel"): LiteRtLmModel =
      @Suppress("GlobalCoroutineDispatchers")
      create(engine, name = name, coroutineContext = Dispatchers.IO)

    /**
     * Creates a [LiteRtLmModel] instance with a custom [LiteRtLmEngine] and an explicit
     * [coroutineContext] for blocking native calls. Pass [kotlin.coroutines.EmptyCoroutineContext]
     * in virtual-time tests.
     *
     * @param engine The [LiteRtLmEngine] to wrap.
     * @param name The name of the model.
     * @param coroutineContext The coroutine context used for blocking native calls.
     */
    fun create(
      engine: LiteRtLmEngine,
      name: String = "LiteRtLmModel",
      coroutineContext: CoroutineContext,
    ): LiteRtLmModel =
      LiteRtLmModel(
        engine,
        ownsEngine = false,
        name = name,
        coroutineContext = coroutineContext,
      )

    /**
     * Creates a [LiteRtLmModel] instance that owns the [Engine]. The [Engine] will be closed when
     * this model is closed (deferred until any in-flight turn exits).
     *
     * @param config The [EngineConfig] used to construct the owned [Engine].
     * @param name The name of the model.
     */
    @JvmOverloads
    fun create(config: EngineConfig, name: String = "LiteRtLmModel"): LiteRtLmModel =
      @Suppress("GlobalCoroutineDispatchers")
      create(config, name = name, coroutineContext = Dispatchers.IO)

    /**
     * Creates a [LiteRtLmModel] instance that owns the [Engine] with an explicit [coroutineContext]
     * for blocking native calls.
     *
     * @param config The [EngineConfig] used to construct the owned [Engine].
     * @param name The name of the model.
     * @param coroutineContext The coroutine context used for blocking native calls.
     */
    fun create(
      config: EngineConfig,
      name: String = "LiteRtLmModel",
      coroutineContext: CoroutineContext,
    ): LiteRtLmModel =
      LiteRtLmModel(
        DefaultLiteRtLmEngine(Engine(config)),
        ownsEngine = true,
        name = name,
        coroutineContext = coroutineContext,
      )

    /** Internal factory for testing owned-engine lifecycle races with a fake [LiteRtLmEngine]. */
    internal fun createOwnedForTest(
      engine: LiteRtLmEngine,
      name: String = "LiteRtLmModel",
      @Suppress("GlobalCoroutineDispatchers") coroutineContext: CoroutineContext = Dispatchers.IO,
    ): LiteRtLmModel =
      LiteRtLmModel(engine, ownsEngine = true, name = name, coroutineContext = coroutineContext)
  }

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
    // Log only non-sensitive metadata; the request carries user prompts and system instructions
    // which must not reach the logs.
    logger.trace { "generateContent: ${request.contents.size} content(s), stream: $stream" }

    return if (stream) generateContentStreaming(request) else generateContentNonStreaming(request)
  }

  /**
   * Streams responses through the shared [StreamingResponseAggregator]: every chunk is emitted as a
   * partial [LlmResponse], followed by a single aggregated final response.
   *
   * On success the conversation cache is committed from the aggregated response; a content-free
   * turn discards it. A generation error or cancellation propagates to the collector, so the
   * agent's error handling runs, discarding the incomplete conversation on the way out.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun generateContentStreaming(request: LlmRequest): Flow<LlmResponse> = flow {
    // The lock is released before the final response, the only one that triggers tool dispatch,
    // so a tool re-entering this model can take the lock instead of deadlocking. Partials are
    // emitted under the lock; one that precedes an error still reaches the caller.
    val finalResponse = conversationMutex.withLock {
      withEngineOp {
        withCheckedOutTurn(request) { turn, liteRtLmLastMessage ->
          val aggregator = StreamingResponseAggregator()
          var downstreamFailed = false
          try {
            rawStreamingResponses(turn, liteRtLmLastMessage)
              .map { aggregator.processResponse(it) }
              .collect { response ->
                try {
                  emit(response)
                } catch (t: Throwable) {
                  downstreamFailed = true
                  throw t
                }
              }
          } catch (e: Exception) {
            // Preserve downstream collector failures (including AbortFlowException from
            // .first() / .take()) verbatim without rewriting them on concurrent close().
            if (downstreamFailed) throw e
            // Concurrent collector cancellation always takes precedence over closed-model ISE.
            currentCoroutineContext().ensureActive()
            if (isClosed()) {
              if (e is IllegalStateException && e.message == CLOSED_MESSAGE) throw e
              throw IllegalStateException(CLOSED_MESSAGE, e)
            }
            throw e
          }

          // If close() cancelled producerJob in a race with onDone(), BufferedChannel may have
          // dropped unread buffered chunks while still returning normal EOF; never emit a silently
          // truncated STOP response.
          if (turn.cancelledByClose.get()) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException(CLOSED_MESSAGE)
          }

          // LiteRT-LM reports completion through onDone and errors through onError, so a turn that
          // finishes always stops normally. Report STOP on the aggregated final, as the other
          // backends do, so Event.finishReason and the call_llm span are populated.
          val finalResponse = aggregator.aggregate()?.copy(finishReason = FinishReason.STOP)
          val modelResponseContent = finalResponse?.content
          val committedDto =
            if (modelResponseContent != null) {
              // Commit the aggregated turn as the next turn's cache key. Built outside stateLock,
              // since translating tools to their description JSON should not happen under it.
              request.toConversationDto(request.contents + modelResponseContent, media)
            } else {
              null
            }
          Pair(finalResponse, committedDto)
        }
      }
    }
    finalResponse?.let { emit(it) }
  }

  /** Generates a single non-streaming response, committing or discarding the conversation cache. */
  private fun generateContentNonStreaming(request: LlmRequest): Flow<LlmResponse> = flow {
    // Emit after releasing the lock, so a tool re-entering this model can take it instead of
    // deadlocking. Emitting outside the try also preserves the original exception if the caller
    // throws while consuming the response.
    val response = conversationMutex.withLock {
      withEngineOp {
        withCheckedOutTurn(request) { turn, liteRtLmLastMessage ->
          val rawResponse =
            try {
              // Offload blocking native inference to blockingContext. Native C++ sendMessage()
              // ignores JVM Thread.interrupt(), so on cancellation or close() we explicitly invoke
              // cancelProcess() on the turn's coroutine (off blockingContext to avoid deadlocking a
              // single-threaded blockingContext), retry with bounded backoff for non-sticky
              // pre-enqueue misses, and await sendMessage() exit before closing the conversation.
              coroutineScope {
                val scopeJob = coroutineContext[Job]!!
                synchronized(stateLock) {
                  scopeJob.ensureActive()
                  check(!closed) { CLOSED_MESSAGE }
                  turn.job = scopeJob
                }
                val sendDeferred =
                  async(blockingContext) {
                    var nonCancelInterrupt: InterruptedException? = null
                    try {
                      runInterruptible {
                        val startStatus =
                          synchronized(stateLock) {
                            when {
                              !scopeJob.isActive || turn.sendState.get() != SEND_NOT_STARTED -> {
                                turn.sendState.compareAndSet(
                                  SEND_NOT_STARTED,
                                  SEND_CANCELLED_BEFORE_START,
                                )
                                START_CANCELLED
                              }
                              closed -> {
                                turn.sendState.compareAndSet(
                                  SEND_NOT_STARTED,
                                  SEND_CANCELLED_BEFORE_START,
                                )
                                START_CLOSED
                              }
                              turn.sendState.compareAndSet(SEND_NOT_STARTED, SEND_STARTED) ->
                                START_OK
                              else -> START_CANCELLED
                            }
                          }
                        when (startStatus) {
                          START_CLOSED -> throw IllegalStateException(CLOSED_MESSAGE)
                          START_CANCELLED ->
                            throw CancellationException("Cancelled before sendMessage started.")
                        }
                        try {
                          turn.conversation.sendMessage(liteRtLmLastMessage)
                        } catch (ie: InterruptedException) {
                          if (scopeJob.isActive && !isClosed()) nonCancelInterrupt = ie
                          throw ie
                        } finally {
                          turn.done.complete(Unit)
                        }
                      }
                    } catch (e: CancellationException) {
                      if (scopeJob.isActive && isClosed()) {
                        throw IllegalStateException(CLOSED_MESSAGE, e)
                      }
                      if (scopeJob.isActive) {
                        nonCancelInterrupt?.let { throw it }
                      }
                      throw e
                    } catch (e: Exception) {
                      // When cancelProcess() aborts native sendMessage() after cancellation, the
                      // SDK throws a native exception; translate it to CancellationException so
                      // coroutineScope does not replace cancellation with a spurious error.
                      if (!scopeJob.isActive) {
                        throw CancellationException("Cancelled during sendMessage.", e)
                      }
                      if (isClosed()) {
                        if (e is IllegalStateException && e.message == CLOSED_MESSAGE) throw e
                        throw IllegalStateException(CLOSED_MESSAGE, e)
                      }
                      throw e
                    }
                  }
                try {
                  sendDeferred.await()
                } catch (e: CancellationException) {
                  withContext(NonCancellable) {
                    if (
                      !turn.sendState.compareAndSet(SEND_NOT_STARTED, SEND_CANCELLED_BEFORE_START)
                    ) {
                      cancelUntilDone(turn, exitOnFirstSuccess = false)
                    }
                    sendDeferred.join()
                  }
                  throw e
                }
              }
            } catch (e: CancellationException) {
              if (currentCoroutineContext().isActive && isClosed()) {
                throw IllegalStateException(CLOSED_MESSAGE, e)
              }
              throw e
            } catch (e: IllegalStateException) {
              if (isClosed()) {
                currentCoroutineContext().ensureActive()
              }
              throw e
            }

          // A returned message is a normal completion (errors throw instead), so report STOP, as
          // the other backends do, to populate Event.finishReason and the call_llm span.
          val modelResponse =
            rawResponse.toLlmResponse(partial = false).copy(finishReason = FinishReason.STOP)
          val modelResponseContent =
            if (!modelResponse.isContentFree()) modelResponse.content else null
          val committedDto =
            if (modelResponseContent != null) {
              request.toConversationDto(request.contents + modelResponseContent, media)
            } else {
              null
            }
          Pair(modelResponse, committedDto)
        }
      }
    }
    emit(response)
  }

  /**
   * Bridges the callback-based [LiteRtLmConversation.sendMessageAsync] into a cold flow of raw,
   * un-aggregated partial responses.
   *
   * This must be a [callbackFlow] rather than a plain [flow]: LiteRT-LM invokes [MessageCallback]
   * on a native/JNI thread, which cannot call a `flow` builder's suspending `emit`, whereas the
   * channel's `trySend` is safe to call from any thread. The channel is buffered
   * [Channel.UNLIMITED] so a slow collector never causes a chunk to be dropped.
   *
   * A content-free chunk carries no text and no tool call, so it has nothing to aggregate and is
   * dropped here rather than surfaced to the caller as an empty partial response (see
   * [isContentFree]).
   */
  private fun rawStreamingResponses(
    turn: Turn,
    message: LiteRtLmMessage,
  ): Flow<LlmResponse> =
    callbackFlow {
        val producerScope = this@callbackFlow
        val producerJob = coroutineContext[Job]!!
        synchronized(stateLock) {
          producerJob.ensureActive()
          check(!closed) { CLOSED_MESSAGE }
          turn.job = producerJob
        }
        withContext(blockingContext) {
          val canStart =
            synchronized(stateLock) {
              ensureActive()
              if (closed) {
                false
              } else {
                turn.sendState.set(SEND_STARTED)
                true
              }
            }
          if (!canStart) {
            throw IllegalStateException(CLOSED_MESSAGE)
          }
          try {
            turn.conversation.sendMessageAsync(
              message,
              object : MessageCallback {
                override fun onMessage(message: LiteRtLmMessage) {
                  try {
                    val response = message.toLlmResponse(partial = true)
                    if (!response.isContentFree()) {
                      val unused = trySend(response)
                    }
                  } catch (t: Throwable) {
                    channel.close(t)
                  }
                }

                override fun onDone() {
                  turn.done.complete(Unit)
                  channel.close()
                }

                override fun onError(throwable: Throwable) {
                  turn.done.complete(Unit)
                  val effective =
                    if (throwable is Exception && isClosed() && producerScope.isActive) {
                      if (
                        throwable is IllegalStateException && throwable.message == CLOSED_MESSAGE
                      ) {
                        throwable
                      } else {
                        IllegalStateException(CLOSED_MESSAGE, throwable)
                      }
                    } else {
                      throwable
                    }
                  channel.close(effective)
                }
              },
            )
          } catch (e: Exception) {
            turn.done.complete(Unit)
            // When producerScope is already cancelled (caller cancel, close(), or downstream
            // .first() / .take() abort), translate non-CE exceptions to CancellationException so
            // ChannelFlow's coroutineScope does not override cancellation or AbortFlowException.
            if (!producerScope.isActive && e !is CancellationException) {
              throw CancellationException("Cancelled during sendMessageAsync.", e)
            }
            if (isClosed() && producerScope.isActive) {
              if (e is IllegalStateException && e.message == CLOSED_MESSAGE) throw e
              throw IllegalStateException(CLOSED_MESSAGE, e)
            }
            throw e
          } catch (t: Throwable) {
            turn.done.complete(Unit)
            throw t
          }
        }
        awaitClose {}
      }
      .buffer(Channel.UNLIMITED)

  /**
   * Checks out a [Turn] owning the conversation for [request], runs [block], and guarantees that
   * the conversation is either committed, restored (on pre-start failure/cancel while open), or
   * cancelled and closed before returning.
   */
  private suspend fun <T> withCheckedOutTurn(
    request: LlmRequest,
    block: suspend (Turn, LiteRtLmMessage) -> Pair<T, LiteRtLmConversationDto?>,
  ): T {
    var turn: Turn? = null
    var committedDto: LiteRtLmConversationDto? = null
    var completedNormally = false
    try {
      val (checkedOut, message) = checkoutTurn(request)
      turn = checkedOut
      val (result, dto) = block(checkedOut, message)
      committedDto = dto
      completedNormally = true
      return result
    } finally {
      val active = turn ?: synchronized(stateLock) { activeTurn }
      if (active != null) {
        finishTurn(
          active,
          completedNormally = completedNormally,
          committedDto = committedDto,
          releaseEvenIfUnstarted = turn == null,
        )
      }
    }
  }

  private suspend fun checkoutTurn(request: LlmRequest): Pair<Turn, LiteRtLmMessage> {
    if (!engine.isInitialized()) {
      currentCoroutineContext().ensureActive()
      withContext(blockingContext) {
        ensureActive()
        if (isClosed()) {
          ensureActive()
          throw IllegalStateException(CLOSED_MESSAGE)
        }
        if (!engine.isInitialized()) {
          engine.initialize()
        }
      }
      currentCoroutineContext().ensureActive()
      if (isClosed()) {
        throw IllegalStateException(CLOSED_MESSAGE)
      }
    }

    val (dto, liteRtLmLastMessage) = request.toConversationTurn(media)

    // Release any mismatched cached conversation outside stateLock and off the caller thread.
    val mismatched =
      synchronized(stateLock) {
        if (!closed && !activeConversation.matches(dto)) activeConversation.detach() else null
      }
    if (mismatched != null) {
      runCleanupOffloaded { releaseConversation(mismatched) }
    }

    val callerContext = currentCoroutineContext()
    val cachedTurn =
      synchronized(stateLock) {
        callerContext.ensureActive()
        check(!closed) { CLOSED_MESSAGE }
        if (activeConversation.matches(dto)) {
          val originalDto = activeConversation.dto!!
          val conv = activeConversation.detach()!!
          Turn(conv, originalDto).also { activeTurn = it }
        } else {
          null
        }
      }
    if (cachedTurn != null) {
      return Pair(cachedTurn, liteRtLmLastMessage)
    }

    callerContext.ensureActive()
    val parentJob = callerContext[Job]
    val config = dto.toConversationConfig()
    // Run createConversation AND its ownership/cleanup decision inside NonCancellable: if the
    // caller is cancelled while native creation is running, withContext would otherwise throw
    // CancellationException upon returning and drop the native handle unclosed. If cancellation
    // lands in the cross-dispatcher handoff after activeTurn is published, withCheckedOutTurn's
    // finally recovers and releases activeTurn.
    val createdTurn =
      withContext(blockingContext + NonCancellable) {
        if (parentJob?.isActive == false || isClosed()) return@withContext null
        val created = engine.createConversation(config)
        val turn =
          if (parentJob?.isActive != false) {
            synchronized(stateLock) {
              if (closed) null else Turn(created, dto).also { activeTurn = it }
            }
          } else {
            null
          }
        if (turn == null) {
          releaseConversation(created)
          null
        } else {
          turn
        }
      }
    if (createdTurn == null) {
      currentCoroutineContext().ensureActive()
      throw IllegalStateException(CLOSED_MESSAGE)
    }
    return Pair(createdTurn, liteRtLmLastMessage)
  }

  private suspend fun finishTurn(
    turn: Turn,
    completedNormally: Boolean,
    committedDto: LiteRtLmConversationDto?,
    releaseEvenIfUnstarted: Boolean = false,
  ) {
    withContext(NonCancellable) {
      if (turn.started && !turn.done.isCompleted) {
        cancelUntilDone(turn, exitOnFirstSuccess = true)
      }
      val shouldRelease =
        synchronized(stateLock) {
          if (activeTurn === turn) {
            activeTurn = null
          }
          when {
            closed -> true
            completedNormally && committedDto != null -> {
              activeConversation.update(turn.conversation, committedDto)
              false
            }
            !completedNormally && !turn.started && !releaseEvenIfUnstarted -> {
              activeConversation.update(turn.conversation, turn.originalDto)
              false
            }
            else -> true
          }
        }
      if (shouldRelease) {
        runCleanupOffloaded {
          turn.cancelLock.lock()
          try {
            turn.released = true
          } finally {
            turn.cancelLock.unlock()
          }
          releaseConversation(turn.conversation)
        }
      }
    }
  }

  /**
   * Repeatedly invokes [LiteRtLmConversation.cancelProcess] (serialized against [Turn.released])
   * with bounded backoff and a retry cap until the native call finishes ([Turn.done]) or, when
   * [exitOnFirstSuccess] is true (post-enqueue streaming), until one
   * [LiteRtLmConversation.cancelProcess] call succeeds or the failure cap is reached.
   */
  private suspend fun cancelUntilDone(turn: Turn, exitOnFirstSuccess: Boolean) {
    if (!turn.started || turn.done.isCompleted) return
    var waitMs = NON_STICKY_CANCEL_RETRY_INITIAL_MS
    var totalAttempts = 0
    var consecutiveFailures = 0
    while (!turn.done.isCompleted) {
      val result =
        tryCancelOnce(turn, "Cancelling generation failed; retrying before closing conversation.")
      when (result) {
        CANCEL_SUCCEEDED -> {
          totalAttempts++
          consecutiveFailures = 0
          if (turn.done.isCompleted || exitOnFirstSuccess) return
        }
        CANCEL_FAILED -> {
          totalAttempts++
          consecutiveFailures++
          if (turn.done.isCompleted) return
          if (consecutiveFailures >= MAX_CANCEL_FAILURE_ATTEMPTS) {
            logger.warn {
              "Giving up on cancelProcess() after $consecutiveFailures consecutive failures."
            }
            if (!exitOnFirstSuccess) {
              turn.done.await()
            }
            return
          }
        }
        CANCEL_CONTENDED -> {
          // Only close() can hold cancelLock concurrently (at most once per turn). Suspend until
          // its attempt finishes, then retry immediately without virtual-time spin, failure-budget
          // burn, or dispatching onto a potentially occupied single-threaded blockingContext.
          if (!turn.closeCancelFinished.isCompleted) {
            turn.closeCancelFinished.await()
          } else {
            totalAttempts++
          }
          if (turn.done.isCompleted) return
          if (totalAttempts >= MAX_NON_STICKY_CANCEL_ATTEMPTS) {
            if (!exitOnFirstSuccess) turn.done.await()
            return
          }
          continue
        }
      }
      if (!exitOnFirstSuccess && totalAttempts >= MAX_NON_STICKY_CANCEL_ATTEMPTS) {
        turn.done.await()
        return
      }
      withTimeoutOrNull(waitMs) { turn.done.await() }
      waitMs = (waitMs * 2).coerceAtMost(NON_STICKY_CANCEL_RETRY_MAX_MS)
    }
  }

  private fun tryCancelOnce(turn: Turn, logMessage: String): Int {
    if (!turn.cancelLock.tryLock()) return CANCEL_CONTENDED
    try {
      if (!turn.started || turn.done.isCompleted || turn.released) return CANCEL_SUCCEEDED
      return try {
        turn.conversation.cancelProcess()
        CANCEL_SUCCEEDED
      } catch (e: Exception) {
        logger.warn(e) { logMessage }
        CANCEL_FAILED
      }
    } finally {
      turn.cancelLock.unlock()
    }
  }

  /**
   * Marks this model closed and releases native resources.
   *
   * If no [generateContent] turn is currently active, any cached conversation and (when owned by
   * this model) the underlying [Engine] are closed synchronously. If a turn is in flight, this
   * method cancels active generation and returns without blocking for the turn to unwind; the
   * conversation and any owned [Engine] are closed automatically once the in-flight operation
   * exits. Callers that supplied an externally owned [Engine] must wait for active
   * [generateContent] collections to finish or cancel before closing that [Engine].
   */
  override fun close() {
    val unownedToClose: LiteRtLmConversation?
    val shouldCloseEngineNow: Boolean
    val turnToCancel: Turn?
    val jobToCancel: Job?
    synchronized(stateLock) {
      if (closed) return
      closed = true
      if (activeOps > 0) {
        // Leave activeConversation untouched; the last activeOps lease closes it before the engine.
        unownedToClose = null
        shouldCloseEngineNow = false
        turnToCancel = activeTurn
        jobToCancel = turnToCancel?.takeUnless { it.done.isCompleted }?.job
      } else {
        unownedToClose = activeConversation.detach()
        turnToCancel = null
        jobToCancel = null
        shouldCloseEngineNow =
          if (ownsEngine && !engineClosed) {
            engineClosed = true
            true
          } else {
            false
          }
      }
    }
    if (turnToCancel != null) {
      // Cancel outside stateLock (avoiding Unconfined synchronous execution under stateLock) and
      // only while native work is still incomplete. Mark cancelledByClose first so if onDone()
      // races jobToCancel.cancel(), generateContentStreaming throws closed ISE instead of emitting
      // a silently truncated STOP response.
      if (!turnToCancel.done.isCompleted) {
        if (jobToCancel != null) {
          turnToCancel.cancelledByClose.set(true)
          jobToCancel.cancel(CancellationException(CLOSED_MESSAGE))
        }
        try {
          tryCancelOnce(turnToCancel, "Cancelling active generation during close() failed.")
        } finally {
          turnToCancel.closeCancelFinished.complete(Unit)
        }
      } else {
        turnToCancel.closeCancelFinished.complete(Unit)
      }
    } else {
      try {
        unownedToClose?.let { releaseConversation(it) }
      } finally {
        if (shouldCloseEngineNow) {
          closeEngineSafely()
        }
      }
    }
  }

  /**
   * Executes [block] while holding an active native-operation lease so [close] never destroys the
   * owned [Engine] or an unowned cached [LiteRtLmConversation] underneath an in-flight
   * `initialize()`, `createConversation()`, or turn. If [close] runs concurrently, the last active
   * lease holder to exit closes any remaining cached conversation and then the owned [Engine].
   */
  private suspend inline fun <T> withEngineOp(block: () -> T): T {
    val callerContext = currentCoroutineContext()
    synchronized(stateLock) {
      callerContext.ensureActive()
      check(!closed) { CLOSED_MESSAGE }
      activeOps++
    }
    try {
      return block()
    } finally {
      val (conversationToClose, shouldCloseEngine) = releaseActiveOpLocked()
      if (conversationToClose != null || shouldCloseEngine) {
        runCleanupOffloaded {
          try {
            conversationToClose?.let { releaseConversation(it) }
          } finally {
            if (shouldCloseEngine) {
              closeEngineSafely()
            }
          }
        }
      }
    }
  }

  private fun releaseActiveOpLocked(): Pair<LiteRtLmConversation?, Boolean> =
    synchronized(stateLock) {
      activeOps--
      if (closed && activeOps == 0) {
        val conversationToClose = activeConversation.detach()
        val shouldCloseEngine =
          if (ownsEngine && !engineClosed) {
            engineClosed = true
            true
          } else {
            false
          }
        Pair(conversationToClose, shouldCloseEngine)
      } else {
        Pair(null, false)
      }
    }

  private fun isClosed(): Boolean = synchronized(stateLock) { closed }

  /**
   * Executes native cleanup off the caller thread under [NonCancellable]. The outer
   * [NonCancellable] ensures cross-dispatcher resumption back to a cancelled caller never throws
   * [CancellationException] and masks an in-flight exception. If [blockingContext] rejects dispatch
   * (for example, a custom `ExecutorCoroutineDispatcher` that was shut down), falls back to inline
   * execution so native resources are always closed.
   */
  private suspend fun runCleanupOffloaded(block: () -> Unit) {
    withContext(NonCancellable) {
      var ran = false
      try {
        withContext(blockingContext) {
          ran = true
          block()
        }
      } catch (e: Exception) {
        if (!ran) {
          logger.warn(e) { "Offloaded cleanup failed on blockingContext; running inline." }
          block()
        } else {
          throw e
        }
      }
    }
  }

  private fun releaseConversation(conversation: LiteRtLmConversation) {
    try {
      conversation.close()
    } catch (e: Exception) {
      logger.warn(e) { "Closing the conversation failed." }
    }
  }

  private fun closeEngineSafely() {
    try {
      engine.close()
    } catch (e: IllegalStateException) {
      if (engine.isInitialized()) {
        logger.warn(e) { "Closing the engine failed." }
      } else {
        logger.debug { "Engine is not initialized; nothing to close." }
      }
    } catch (e: Exception) {
      logger.warn(e) { "Closing the engine failed." }
    }
  }
}

// --- LiteRT-LM response mapping ---

private fun LiteRtLmMessage.toLlmResponse(partial: Boolean = false): LlmResponse {
  val adkParts =
    this.contents.contents
      .map { liteRtLmContent ->
        when (liteRtLmContent) {
          is LiteRtLmContent.Text -> AdkPart(text = liteRtLmContent.text)
          is LiteRtLmContent.ImageBytes -> AdkPart(text = "[Image Bytes]")
          is LiteRtLmContent.ImageFile ->
            AdkPart(text = "[Image File: ${liteRtLmContent.absolutePath}]")
          is LiteRtLmContent.AudioBytes -> AdkPart(text = "[Audio Bytes]")
          is LiteRtLmContent.AudioFile ->
            AdkPart(text = "[Audio File: ${liteRtLmContent.absolutePath}]")
          is LiteRtLmContent.ToolResponse ->
            AdkPart(text = "[Tool Response: ${liteRtLmContent.name}]")
          // Handle Content subclasses added in newer LiteRT-LM releases without referencing
          // symbols absent from the published Maven artifact pinned in libs.versions.toml.
          else -> AdkPart(text = "[Unsupported Content]")
        }
      }
      .toMutableList()

  if (this.toolCalls.isNotEmpty()) {
    for (toolCall in this.toolCalls) {
      adkParts.add(
        AdkPart(functionCall = AdkFunctionCall(name = toolCall.name, args = toolCall.arguments))
      )
    }
  }

  return LlmResponse(content = AdkContent(role = "model", parts = adkParts), partial = partial)
}

/**
 * True if there is nothing to aggregate: no function call and no non-empty text. Dropping such a
 * chunk loses nothing because [toLlmResponse] populates only content, never a finish reason, usage,
 * or error.
 */
private fun LlmResponse.isContentFree(): Boolean =
  content?.parts?.none { it.functionCall != null || !it.text.isNullOrEmpty() } ?: true
