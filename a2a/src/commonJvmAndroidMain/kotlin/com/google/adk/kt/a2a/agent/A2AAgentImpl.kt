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

package com.google.adk.kt.a2a.agent

import com.google.adk.kt.a2a.converters.isCompleted
import com.google.adk.kt.a2a.converters.isFinalState
import com.google.adk.kt.a2a.converters.isInterruptedState
import com.google.adk.kt.a2a.converters.isLastChunk
import com.google.adk.kt.a2a.converters.remoteAgentEvent
import com.google.adk.kt.a2a.converters.remoteIdsMetadata
import com.google.adk.kt.a2a.converters.shouldBuffer
import com.google.adk.kt.a2a.converters.shouldResetBuffer
import com.google.adk.kt.a2a.converters.toA2aMessage
import com.google.adk.kt.a2a.converters.toAdkEvent
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.logging.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiConsumer
import java.util.function.Consumer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.a2aproject.sdk.client.Client
import org.a2aproject.sdk.client.ClientEvent
import org.a2aproject.sdk.client.MessageEvent
import org.a2aproject.sdk.client.TaskEvent
import org.a2aproject.sdk.client.TaskUpdateEvent
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil
import org.a2aproject.sdk.spec.A2AClientHTTPError
import org.a2aproject.sdk.spec.AgentCard
import org.a2aproject.sdk.spec.CancelTaskParams
import org.a2aproject.sdk.spec.Message
import org.a2aproject.sdk.spec.Task
import org.a2aproject.sdk.spec.TaskState

/**
 * Agent that communicates with a remote A2A agent. [clientProvider] builds an SDK [Client] for the
 * streaming mode chosen per invocation from the run's `RunConfig`, so the client is built per turn
 * rather than injected once. [transportSupportsStreaming] is false for transports that only do
 * blocking `message/send`.
 */
internal class A2AAgentImpl(
  name: String,
  private val userDescription: String? = null,
  private val clientProvider: (streaming: Boolean) -> Client,
  private val agentCard: AgentCard,
  private val transportSupportsStreaming: Boolean,
  subAgents: List<BaseAgent> = emptyList(),
  beforeAgentCallbacks: List<BeforeAgentCallback> = emptyList(),
  afterAgentCallbacks: List<AfterAgentCallback> = emptyList(),
  @Suppress("GlobalCoroutineDispatchers")
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val cancelTaskTimeout: Duration = DEFAULT_CANCEL_TASK_TIMEOUT,
  private val closeDispatcher: CoroutineDispatcher = defaultCloseDispatcherFor(ioDispatcher),
  private val cancelDispatcher: CoroutineDispatcher = defaultCancelDispatcherFor(ioDispatcher),
  private val sendDispatcher: CoroutineDispatcher = defaultSendDispatcherFor(ioDispatcher),
  private val sendSemaphore: Semaphore? = defaultSendSemaphoreFor(ioDispatcher),
) :
  BaseRemoteA2AAgent(
    name = name,
    description = userDescription ?: "",
    subAgents = subAgents,
    beforeAgentCallbacks = beforeAgentCallbacks,
    afterAgentCallbacks = afterAgentCallbacks,
  ) {
  private sealed interface TaskOutcome {
    data object Empty : TaskOutcome

    data class Observed(val task: Task) : TaskOutcome

    data object Released : TaskOutcome
  }

  private val logger = LoggerFactory.getLogger(A2AAgentImpl::class)

  init {
    require(cancelTaskTimeout.isPositive() && cancelTaskTimeout.isFinite()) {
      "cancelTaskTimeout must be positive and finite, was $cancelTaskTimeout"
    }
  }

  override val description: String
    get() = userDescription ?: agentCard.description() ?: ""

  // Whether streaming is possible at all: the transport supports it and the remote advertises it.
  // The actual per-turn mode also depends on the invocation's RunConfig -- see
  // createA2aCallbackFlow.
  override val isStreamingEnabled: Boolean by lazy {
    transportSupportsStreaming && agentCard.capabilities().streaming()
  }

  override fun createA2aCallbackFlow(
    context: InvocationContext,
    outboundEvent: Event,
  ): Flow<Event> = channelFlow {
    val message = outboundEvent.toA2aMessage()
    val debugRequest = serializeMessageToJson(message)

    // Per-invocation streaming: RunConfig SSE, only if streaming is possible (isStreamingEnabled).
    val streaming = isStreamingEnabled && context.runConfig?.streamingMode == StreamingMode.SSE
    val a2aClient =
      try {
        clientProvider(streaming)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        send(reportFailure(context, "Failed to initialize remote A2A agent", e, request = null))
        return@channelFlow
      }

    // Bridges non-suspendable SDK callbacks into this coroutine. UNLIMITED because local
    // processing outpaces remote A2A network responses and callbacks must not block or drop.
    val responses = Channel<ClientEvent>(Channel.UNLIMITED)
    val taskOutcome = AtomicReference<TaskOutcome>(TaskOutcome.Empty)
    val sdkCancellation = AtomicReference<CancellationException?>(null)
    var lastTask: Task? = null
    runPreservingPrimaryFailure(
      block = {
        // Returns only once sendMessage() has returned, so teardown below never races it.
        // A transport that ignores interrupts, or a stream whose SDK never reports its end,
        // waits here.
        coroutineScope {
          val scopeJob = coroutineContext[Job]
          val streamEnded = AtomicBoolean(false)
          @Suppress("UnsafeCoroutineCrossing")
          val sendJob =
            launch(CoroutineName("a2a-send")) {
              sendMessage(
                a2aClient,
                message,
                responses,
                streaming,
                taskOutcome,
                sdkCancellation,
                scopeJob,
                streamEnded,
              )
            }

          val a2aAggregator = A2AStreamingResponseAggregator(context.invocationId, name)
          try {
            for (responseEvent in responses) {
              responseEvent.taskOrNull?.let { lastTask = it }
              val result = processClientEvent(responseEvent, context, a2aAggregator)

              // After aggregation, so a merged event also records the response that flushed it.
              val debugResponse by lazy { serializeResponse(responseEvent) }
              for (event in result.eventsToEmit) {
                send(addA2AMetadata(event, debugRequest, debugResponse))
              }

              if (result.shouldClose) {
                break
              }
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            streamEnded.set(true)
            sendJob.cancel()
            send(reportFailure(context, "A2A request failed", e, debugRequest))
            return@coroutineScope
          } finally {
            if (streaming) {
              streamEnded.set(true)
              sendJob.cancel()
            }
          }

          // Report an unfinished task as ADK Python does, but keep its context for the next turn.
          val unfinishedTask = lastTask?.takeUnless { isTerminal(it.status.state()) }
          if (unfinishedTask != null) {
            val errorMessage = "A2A response ended before the remote task reached a terminal state"
            send(failedTurnEvent(context, errorMessage, debugRequest, unfinishedTask.contextId))
          }
        }
        sdkCancellation.get()?.let { throw it }
      },
      cleanup = {
        responses.cancel()
        release(a2aClient, taskOutcome, coroutineContext)
      },
    )
  }

  /**
   * Runs the blocking SDK send on [sendDispatcher] and always closes [responses] when it ends:
   * normally once a blocking send returns (its response is already queued), or with the failure. A
   * streaming send only opens the stream; the SDK's error handler closes [responses] when it ends.
   */
  private suspend fun sendMessage(
    a2aClient: Client,
    message: Message,
    responses: SendChannel<ClientEvent>,
    streaming: Boolean,
    taskOutcome: AtomicReference<TaskOutcome>,
    sdkCancellation: AtomicReference<CancellationException?>,
    scopeJob: Job?,
    streamEnded: AtomicBoolean,
  ) {
    val sendJob = currentCoroutineContext()[Job]
    val handler =
      BiConsumer<ClientEvent, AgentCard> { responseEvent, _ ->
        responseEvent.taskOrNull?.let { task ->
          taskOutcome.updateAndGet { prev ->
            when (prev) {
              TaskOutcome.Released -> prev
              TaskOutcome.Empty -> TaskOutcome.Observed(task)
              is TaskOutcome.Observed ->
                // Sticky once terminal (final or INPUT_REQUIRED/AUTH_REQUIRED): each message/send
                // tracks a single task, so trailing callbacks after a terminal or paused state
                // cannot reopen remote cancellation.
                if (isTerminal(prev.task.status.state())) {
                  prev
                } else {
                  TaskOutcome.Observed(task)
                }
            }
          }
        }
        val isTerminalStreamEvent = streaming && responseEvent.isCompleted()
        if (isTerminalStreamEvent) {
          // Mark before trySend so a concurrent errorHandler cannot record a trailing
          // CancellationException if the consumer exits or sendJob already completed.
          streamEnded.set(true)
        }
        // UNLIMITED channel: trySend only fails once closed/cancelled; dropping a late event is
        // fine.
        responses.trySend(responseEvent)
        if (isTerminalStreamEvent) {
          sendJob?.cancel()
        }
      }
    val errorHandler =
      Consumer<Throwable> { ex ->
        val e: Throwable? = ex
        if (
          e is CancellationException &&
            !streamEnded.get() &&
            scopeJob?.isCancelled != true &&
            sendJob?.isCancelled != true
        ) {
          // Record genuine callback-delivered cancellation so it still propagates even if the
          // consumer broke out on a terminal event and will not read responses' close cause.
          sdkCancellation.compareAndSet(null, e)
        }
        responses.close(e)
        if (streaming) {
          streamEnded.set(true)
          sendJob?.cancel()
        }
      }

    try {
      // runInterruptible converts every InterruptedException into CancellationException. Return it
      // instead so an interrupt we did not cause is reported as a failure, as on main.
      val interrupted =
        if (sendSemaphore != null) {
          sendSemaphore.withPermit {
            runInterruptibleSend(a2aClient, message, handler, errorHandler)
          }
        } else {
          runInterruptibleSend(a2aClient, message, handler, errorHandler)
        }
      if (interrupted != null) throw interrupted
      // A blocking send hands its one response to the handler before it returns.
      if (!streaming) responses.close()
    } catch (e: CancellationException) {
      if (streamEnded.get()) {
        // Deliberate stream-end stop; responses already carries the terminal event or error cause.
        throw e
      }
      if (currentCoroutineContext().isActive) {
        // Genuine CancellationException thrown by the SDK while sendJob itself was not cancelled.
        sdkCancellation.compareAndSet(null, e)
      }
      // Wake the reader if the SDK itself threw CancellationException; harmless if we are already
      // cancelling.
      responses.close(e)
      throw e
    } catch (e: Exception) {
      if (streamEnded.get()) {
        // Transport wrapped an interrupt from our deliberate stream-end stop (e.g.
        // A2AClientException).
        throw CancellationException("Streaming send stopped after stream end", e)
      }
      // Real transports (e.g. JSONRPCTransport) catch InterruptedException from HttpClient.send
      // and wrap it in A2AClientException. When cancelled, rethrow cancellation instead of
      // emitting a spurious A2A error event.
      currentCoroutineContext().ensureActive()
      responses.close(e)
    }
  }

  private fun processClientEvent(
    responseEvent: ClientEvent,
    context: InvocationContext,
    a2aAggregator: A2AStreamingResponseAggregator,
  ): EventProcessResult {
    val task = responseEvent.taskOrNull
    val events = mutableListOf<Event>()
    val adkEvent = responseEvent.toAdkEvent(context)
    if (adkEvent != null) {
      events.addAll(
        a2aAggregator.processEvent(
          adkEvent = adkEvent,
          isCompleted = responseEvent.isCompleted(),
          shouldBuffer = responseEvent.shouldBuffer(),
          shouldResetBuffer = responseEvent.shouldResetBuffer(),
          isLastChunk = responseEvent.isLastChunk(),
          isTaskUpdate = responseEvent is TaskUpdateEvent,
        )
      )
    }

    return EventProcessResult(
      eventsToEmit = events,
      taskId = task?.id,
      isTerminal = if (task != null) isTerminal(task.status.state()) else null,
      shouldClose = responseEvent.isCompleted(),
    )
  }

  /** Returns an error event that records [request] as failed in [contextId]. */
  private fun failedTurnEvent(
    context: InvocationContext,
    errorMessage: String,
    request: Result<String>,
    contextId: String,
  ): Event =
    remoteAgentEvent(context)
      .copy(
        errorMessage = errorMessage,
        customMetadata =
          buildMap {
            putAll(remoteIdsMetadata(taskId = null, contextId))
            putRequest(request)
          },
      )

  /**
   * Logs and returns an error event whose message is [summary], [error]'s class name and any HTTP
   * status, but not [error]'s message, which can hold URLs or credentials. A null [request] means
   * nothing was sent, so the event has no metadata; otherwise it records the request, `a2a:error`
   * and any `a2a:status_code`, as ADK Python does.
   */
  private fun reportFailure(
    context: InvocationContext,
    summary: String,
    error: Exception,
    request: Result<String>?,
  ): Event {
    val statusCode = httpStatusCode(error)
    val status = if (statusCode != null) ", HTTP $statusCode" else ""
    val errorMessage = "$summary (${error::class.simpleName}$status)"
    logger.error { errorMessage }
    return remoteAgentEvent(context)
      .copy(
        errorMessage = errorMessage,
        customMetadata =
          buildMap {
            if (request != null) {
              putRequest(request)
              put(A2AMetadata.ERROR, errorMessage)
              if (statusCode != null) put(A2AMetadata.STATUS_CODE, statusCode.toString())
            }
          },
      )
  }

  // The SDK puts an HTTP failure's status on an A2AClientHTTPError cause; take() bounds a cycle.
  private fun httpStatusCode(error: Throwable): Int? =
    generateSequence(error, Throwable::cause)
      .take(10)
      .filterIsInstance<A2AClientHTTPError>()
      .firstOrNull()
      ?.code

  /**
   * Releases [a2aClient] after the send has exited. Normally closes it on [closeDispatcher] before
   * the flow finishes; if [taskOutcome] holds an unfinished remote task (neither final nor paused
   * in `INPUT_REQUIRED`/`AUTH_REQUIRED`), detaches cancellation and close onto [callerContext]
   * without its [Job] so both calls outlive a cancelled flow while preserving caller context such
   * as MDC.
   *
   * Because `a2a-java-sdk` 1.3.2 exposes no handler-unsubscribe API and `JSONRPCTransport.close()`
   * is a no-op, once [taskOutcome] transitions to `TaskOutcome.Released` immediately before
   * `cancelTask()` or `close()`, any late callback arriving after release is best-effort and cannot
   * be cancelled through the closed client. Tasks that transition to `INPUT_REQUIRED` or
   * `AUTH_REQUIRED` before cleanup claims release are intentionally left uncancelled so the user
   * can resume them.
   */
  private suspend fun release(
    a2aClient: Client,
    taskOutcome: AtomicReference<TaskOutcome>,
    callerContext: CoroutineContext,
  ) {
    val initialTask = (taskOutcome.get() as? TaskOutcome.Observed)?.task
    val needsRemoteCancel = initialTask != null && !isTerminal(initialTask.status.state())
    if (!needsRemoteCancel) {
      val sawLateWorking =
        withContext(NonCancellable) {
          withContext(closeDispatcher) {
            val prev = taskOutcome.getAndUpdate { cur ->
              val t = (cur as? TaskOutcome.Observed)?.task
              if (t != null && !isTerminal(t.status.state())) {
                cur // keep Observed so detached cleanup can still observe a late terminal state
              } else {
                TaskOutcome.Released
              }
            }
            val lateTask =
              (prev as? TaskOutcome.Observed)?.task?.takeUnless { isTerminal(it.status.state()) }
            if (lateTask != null) {
              true
            } else {
              closeQuietly(a2aClient)
              false
            }
          }
        }
      if (sawLateWorking) {
        launchDetachedCancelAndClose(a2aClient, taskOutcome, callerContext)
      }
      return
    }

    launchDetachedCancelAndClose(a2aClient, taskOutcome, callerContext)
  }

  private suspend fun runInterruptibleSend(
    a2aClient: Client,
    message: Message,
    handler: BiConsumer<ClientEvent, AgentCard>,
    errorHandler: Consumer<Throwable>,
  ): InterruptedException? =
    runInterruptible(sendDispatcher) {
      try {
        a2aClient.sendMessage(message, listOf(handler), errorHandler, null)
        null
      } catch (e: InterruptedException) {
        e
      }
    }

  private fun launchDetachedCancelAndClose(
    a2aClient: Client,
    taskOutcome: AtomicReference<TaskOutcome>,
    callerContext: CoroutineContext,
  ) {
    @Suppress("UnsafeCoroutineCrossing")
    val unusedJob =
      CoroutineScope(callerContext.minusKey(Job) + cancelDispatcher).launch {
        runPreservingPrimaryFailure(
          block = {
            // Atomically claim cancellation immediately before the RPC so a late terminal or
            // paused callback (e.g. INPUT_REQUIRED or COMPLETED) arriving while this coroutine was
            // queued prevents cancelling a resumable or completed task.
            val claimed = taskOutcome.getAndSet(TaskOutcome.Released)
            val taskIdToCancel =
              (claimed as? TaskOutcome.Observed)
                ?.task
                ?.takeUnless { isTerminal(it.status.state()) }
                ?.id
            if (taskIdToCancel != null) {
              cancelTaskBounded(a2aClient, taskIdToCancel)
            }
          },
          cleanup = { closeQuietly(a2aClient) },
        )
      }
  }

  private inline fun runPreservingPrimaryFailure(block: () -> Unit, cleanup: () -> Unit) {
    var primaryFailure: Throwable? = null
    try {
      block()
    } catch (t: Throwable) {
      primaryFailure = t
      throw t
    } finally {
      try {
        cleanup()
      } catch (t: Throwable) {
        val primary = primaryFailure
        when {
          primary == null -> throw t
          t === primary -> Unit
          primary is CancellationException && t !is CancellationException -> {
            t.addSuppressed(primary)
            throw t
          }
          else -> primary.addSuppressed(t)
        }
      }
    }
  }

  private suspend fun cancelTaskBounded(a2aClient: Client, taskId: String) {
    try {
      // JdkA2AHttpClient has no default request timeout; bound best-effort cancelTask (for
      // transports that honor interrupts) so a stalled remote endpoint cannot pin an IO thread
      // indefinitely.
      val completed =
        withTimeoutOrNull(cancelTaskTimeout) {
          try {
            runInterruptible {
              a2aClient.cancelTask(CancelTaskParams(taskId))
              Unit
            }
          } catch (e: CancellationException) {
            // runInterruptible converts raw InterruptedException into a plain
            // CancellationException; ensureActive() rethrows TimeoutCancellationException
            // when timed out so withTimeoutOrNull returns null.
            currentCoroutineContext().ensureActive()
            throw e
          } catch (e: Exception) {
            // Real transports (e.g. JSONRPCTransport) wrap InterruptedException in
            // A2AClientException; rethrow timeout cancellation so withTimeoutOrNull returns
            // null instead of misreporting a timeout as a generic cancel failure.
            currentCoroutineContext().ensureActive()
            throw e
          }
        }
      if (completed == null) {
        logger.warn { "Timed out after $cancelTaskTimeout cancelling task $taskId" }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      logger.warn { "Failed to cancel task $taskId (${e::class.simpleName})" }
    }
  }

  private fun closeQuietly(a2aClient: Client) {
    try {
      a2aClient.close()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      logger.warn { "Failed to close A2A client (${e::class.simpleName})" }
    }
  }

  // Debug metadata via the SDK's reflection-free JsonUtil so it also works under Android R8.
  private fun serializeMessageToJson(message: Message): Result<String> =
    runCatching { JsonUtil.toJson(message) }
      .onFailure { e -> logger.warn(e) { "Failed to serialize request" } }

  // Unwraps to the underlying spec type, which JsonUtil can serialize (unlike the client wrapper).
  private fun serializeResponse(responseEvent: ClientEvent): Result<String> =
    runCatching {
        when (responseEvent) {
          is MessageEvent -> JsonUtil.toJson(responseEvent.message)
          is TaskEvent -> JsonUtil.toJson(responseEvent.task)
          is TaskUpdateEvent -> JsonUtil.toJson(responseEvent.task)
        }
      }
      .onFailure { e -> logger.warn(e) { "Failed to serialize response metadata" } }

  private fun isTerminal(state: TaskState): Boolean =
    state.isFinalState() || state.isInterruptedState()

  private val ClientEvent.taskOrNull: Task?
    get() =
      when (this) {
        is MessageEvent -> null
        is TaskEvent -> task
        is TaskUpdateEvent -> task
      }

  companion object {
    private val DEFAULT_CANCEL_TASK_TIMEOUT: Duration = 5.seconds
    private const val DEFAULT_CLOSE_PARALLELISM = 64
    private const val DEFAULT_SEND_PARALLELISM = 64

    // Elastic view independent of Dispatchers.IO's default parallelism so synchronous client closes
    // cannot starve behind unrelated blocked sendMessage() calls.
    @Suppress("GlobalCoroutineDispatchers")
    private val DEFAULT_CLOSE_DISPATCHER: CoroutineDispatcher =
      Dispatchers.IO.limitedParallelism(DEFAULT_CLOSE_PARALLELISM)

    // Separate elastic view from DEFAULT_CLOSE_DISPATCHER so bounded 5s cancelTask() RPCs cannot
    // starve fast synchronous client closes or queue behind blocked sendMessage() calls.
    @Suppress("GlobalCoroutineDispatchers")
    private val DEFAULT_CANCEL_DISPATCHER: CoroutineDispatcher =
      Dispatchers.IO.limitedParallelism(DEFAULT_CLOSE_PARALLELISM)

    // Dedicated view paired with DEFAULT_SEND_SEMAPHORE so at most DEFAULT_SEND_PARALLELISM sends
    // enter runInterruptible concurrently; excess callers suspend cancellably before dispatching.
    @Suppress("GlobalCoroutineDispatchers")
    private val DEFAULT_SEND_DISPATCHER: CoroutineDispatcher =
      Dispatchers.IO.limitedParallelism(DEFAULT_SEND_PARALLELISM)

    private val DEFAULT_SEND_SEMAPHORE: Semaphore = Semaphore(DEFAULT_SEND_PARALLELISM)

    @Suppress("GlobalCoroutineDispatchers")
    internal fun defaultCloseDispatcherFor(ioDispatcher: CoroutineDispatcher): CoroutineDispatcher =
      if (ioDispatcher === Dispatchers.IO) DEFAULT_CLOSE_DISPATCHER else ioDispatcher

    @Suppress("GlobalCoroutineDispatchers")
    internal fun defaultCancelDispatcherFor(
      ioDispatcher: CoroutineDispatcher
    ): CoroutineDispatcher =
      if (ioDispatcher === Dispatchers.IO) DEFAULT_CANCEL_DISPATCHER else ioDispatcher

    @Suppress("GlobalCoroutineDispatchers")
    internal fun defaultSendDispatcherFor(ioDispatcher: CoroutineDispatcher): CoroutineDispatcher =
      if (ioDispatcher === Dispatchers.IO) DEFAULT_SEND_DISPATCHER else ioDispatcher

    @Suppress("GlobalCoroutineDispatchers")
    internal fun defaultSendSemaphoreFor(ioDispatcher: CoroutineDispatcher): Semaphore? =
      if (ioDispatcher === Dispatchers.IO) DEFAULT_SEND_SEMAPHORE else null
  }
}
