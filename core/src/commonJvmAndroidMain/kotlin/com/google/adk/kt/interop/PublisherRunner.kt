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

package com.google.adk.kt.interop

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.runners.Runner
import com.google.adk.kt.types.Content
import com.google.errorprone.annotations.CheckReturnValue
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import kotlinx.coroutines.reactive.asPublisher
import org.reactivestreams.Publisher

/**
 * Java-friendly wrapper around a [Runner]. A run is exposed as a Reactive Streams [Publisher] of
 * events, so Java callers never touch `Flow`; collect it with `AsyncJavaHelpers.collect`/`forEach`
 * or any Reactive Streams consumer. Session management is not a runner concern: to call the session
 * service from Java, create it wrapped in a [CompletableFutureSessionService] and build the runner
 * with the wrapper's `asKotlinSessionService()`.
 */
@AdkJavaInteropApi
class PublisherRunner private constructor(private val delegate: Runner) : AutoCloseable {

  // Bridges the engine's `suspend` rewind to a CompletableFuture; cancelled by close().
  @Suppress("GlobalCoroutineDispatchers")
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  /** The wrapped engine runner, for code that has dropped into Kotlin. */
  fun asKotlinRunner(): Runner = delegate

  val appName: String
    get() = delegate.appName

  /**
   * Runs the agent, streaming its events; set [invocationId] to resume an interrupted invocation.
   * The run, including tool calls and the subscriber's `onNext`, executes on [Dispatchers.IO] in
   * the OpenTelemetry context current at this call, with [coroutineContext] added: pass
   * `MDCContext()` from kotlinx-coroutines-slf4j to carry the caller's MDC, or a dispatcher to use
   * instead of IO. A `Job` in [coroutineContext] has no effect, so cancel the run through its
   * subscription. A canceled run stores `INVOCATION_ABORTED` responses as [Runner.runAsync]
   * describes, but `Subscription.cancel()` returns before they are stored.
   */
  @JvmOverloads
  // Not Unconfined (blocking tools take turns) or Default (blocking holds a CPU thread).
  @Suppress("GlobalCoroutineDispatchers")
  fun runAsync(
    userId: String,
    sessionId: String,
    invocationId: String? = null,
    newMessage: Content? = null,
    stateDelta: Map<String, Any>? = null,
    runConfig: RunConfig? = null,
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
  ): Publisher<Event> =
    delegate
      .runAsync(
        userId = userId,
        sessionId = sessionId,
        invocationId = invocationId,
        newMessage = newMessage,
        stateDelta = stateDelta,
        runConfig = runConfig,
      )
      .asPublisher(Dispatchers.IO + callerContext(coroutineContext))

  /**
   * Runs the root agent or node live, streaming the whole run's events (see [Runner.runLive]). Each
   * subscription starts its own run, which ends as [Runner.runLive] describes, and a second one
   * reading the same queue at once fails; cancelling the subscription closes any connection and
   * leaves the queue open. As in [runAsync], the run and `onNext` execute on [Dispatchers.IO], not
   * on the thread that sends to the queue, in the OpenTelemetry context current at this call, with
   * [coroutineContext] added; hand slow work in `onNext` to your own executor.
   */
  @CheckReturnValue
  @JvmOverloads
  // Not Unconfined (uses the sending thread) or Default (blocking holds a CPU thread).
  @Suppress("GlobalCoroutineDispatchers")
  fun runLive(
    userId: String,
    sessionId: String,
    liveRequestQueue: LiveRequestQueue,
    runConfig: RunConfig? = null,
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
  ): Publisher<Event> =
    delegate
      .runLive(
        userId = userId,
        sessionId = sessionId,
        liveRequestQueue = liveRequestQueue,
        runConfig = runConfig,
      )
      .asPublisher(Dispatchers.IO + callerContext(coroutineContext))

  /**
   * Rewinds the session to before [rewindBeforeInvocationId]; see [Runner.rewindAsync]. The
   * returned future completes once the rewind has been applied. The rewind runs in the caller's
   * OpenTelemetry context and in [coroutineContext], as in [runAsync].
   */
  @JvmOverloads
  fun rewindAsync(
    userId: String,
    sessionId: String,
    rewindBeforeInvocationId: String,
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
  ): CompletableFuture<Void?> =
    scope.future(callerContext(coroutineContext)) {
      delegate.rewindAsync(userId, sessionId, rewindBeforeInvocationId)
      null
    }

  /**
   * Closes the runner and cancels pending rewinds, but not runs in flight; cancel their
   * subscriptions first.
   */
  override fun close() {
    scope.cancel()
    delegate.close()
  }

  companion object {
    /** Wraps an existing engine [Runner]. */
    @JvmStatic fun of(runner: Runner): PublisherRunner = PublisherRunner(runner)

    /** An in-memory runner over [agent], with in-memory session, artifact and memory services. */
    @JvmStatic
    @JvmOverloads
    fun inMemory(
      agent: BaseAgent,
      appName: String = "InMemoryRunner",
      plugins: List<Plugin> = emptyList(),
    ): PublisherRunner =
      PublisherRunner(InMemoryRunner(agent = agent, appName = appName, plugins = plugins))

    /** An in-memory runner over an [App], the way to configure plugins and resumability. */
    @JvmStatic
    fun inMemory(app: App): PublisherRunner {
      return PublisherRunner(InMemoryRunner(app))
    }
  }
}
