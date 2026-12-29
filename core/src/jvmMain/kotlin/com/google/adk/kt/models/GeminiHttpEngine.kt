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

import com.google.adk.kt.clients.createSharedDaemonExecutor
import com.google.genai.kotlin.types.ClientOptions
import io.ktor.client.engine.okhttp.OkHttp
import java.io.IOException
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

private const val MAX_SHARED_IDLE_CONNECTIONS = 32
private const val IDLE_CONNECTION_KEEP_ALIVE_MINUTES = 5L

/** Safety-valve concurrency ceiling for shared Gemini HTTP and SSE request dispatch. */
internal const val GEMINI_HTTP_MAX_REQUESTS = 256

/** Per-host concurrency ceiling for shared Gemini HTTP and SSE request dispatch. */
internal const val GEMINI_HTTP_MAX_REQUESTS_PER_HOST = 256

/**
 * Dedicated concurrency ceiling for long-lived Gemini Live WebSocket upgrades and open sessions so
 * Live sockets cannot starve Gemini HTTP/SSE calls or vice versa, while keeping total thread usage
 * bounded in PID-constrained containers.
 */
internal const val GEMINI_LIVE_MAX_REQUESTS = 256

/**
 * Extra dispatcher headroom above [GEMINI_LIVE_MAX_REQUESTS] to reduce transient queueing when a
 * new upgrade is admitted right after `BoundedWebSocketFactory` releases a permit while OkHttp is
 * still retiring the exiting reader thread's dispatcher slot.
 */
internal const val GEMINI_LIVE_DISPATCHER_HEADROOM = 16

/** TCP connect timeout for Gemini Live WebSocket handshakes. */
internal val GEMINI_LIVE_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)

/**
 * Handshake call timeout (TCP, TLS, and HTTP 101 upgrade) for Gemini Live WebSockets.
 *
 * OkHttp's `RealCall.upgradeToSocket()` exits the call timeout immediately upon HTTP 101 upgrade,
 * so this bounds stalled or caller-cancelled upgrades (preventing permanent permit exhaustion in
 * [BoundedWebSocketFactory]) without timing out an established Live session.
 */
internal val GEMINI_LIVE_HANDSHAKE_CALL_TIMEOUT: Duration = Duration.ofSeconds(60)

/** Isolated connection pool shared by ADK-constructed [Gemini] clients on the JVM. */
internal val sharedGenAiConnectionPool: ConnectionPool by lazy {
  ConnectionPool(MAX_SHARED_IDLE_CONNECTIONS, IDLE_CONNECTION_KEEP_ALIVE_MINUTES, TimeUnit.MINUTES)
}

/** Daemon HTTP/SSE dispatcher shared by ADK-constructed [Gemini] clients on the JVM. */
internal val sharedGenAiHttpDispatcher: Dispatcher by lazy {
  Dispatcher(createSharedDaemonExecutor("ADK Gemini")).apply {
    maxRequests = GEMINI_HTTP_MAX_REQUESTS
    maxRequestsPerHost = GEMINI_HTTP_MAX_REQUESTS_PER_HOST
  }
}

/**
 * Dedicated daemon dispatcher for Gemini Live WebSockets.
 *
 * OkHttp's [Dispatcher] skips `maxRequestsPerHost` for WebSocket calls (`forWebSocket == true`), so
 * only `maxRequests` applies here. Admission is enforced fail-fast at [GEMINI_LIVE_MAX_REQUESTS] by
 * [sharedGenAiWebSocketFactory].
 */
internal val sharedGenAiWebSocketDispatcher: Dispatcher by lazy {
  Dispatcher(createSharedDaemonExecutor("ADK Gemini Live")).apply {
    maxRequests = GEMINI_LIVE_MAX_REQUESTS + GEMINI_LIVE_DISPATCHER_HEADROOM
  }
}

/** Applies ADK's shared HTTP dispatcher and isolated connection pool to [builder]. */
internal fun configureGenAiHttpClient(builder: OkHttpClient.Builder) {
  builder.dispatcher(sharedGenAiHttpDispatcher)
  builder.connectionPool(sharedGenAiConnectionPool)
}

/**
 * Applies ADK's dedicated Live WebSocket dispatcher, handshake timeouts, infinite steady-state
 * socket timeouts, and redirect policy to [builder].
 */
internal fun configureGenAiWebSocketClient(
  builder: OkHttpClient.Builder,
  connectTimeout: Duration = GEMINI_LIVE_CONNECT_TIMEOUT,
  handshakeCallTimeout: Duration = GEMINI_LIVE_HANDSHAKE_CALL_TIMEOUT,
) {
  builder.dispatcher(sharedGenAiWebSocketDispatcher)
  builder.connectionPool(sharedGenAiConnectionPool)
  // Bound stalled TCP/TLS/101 upgrades so detached Gemini.openHandle() attempts cannot hold Live
  // permits indefinitely; OkHttp exits callTimeout immediately upon 101 upgrade, while ZERO read
  // and write timeouts preserve long-lived established Live sessions.
  builder.connectTimeout(connectTimeout)
  builder.callTimeout(handshakeCallTimeout)
  builder.readTimeout(Duration.ZERO)
  builder.writeTimeout(Duration.ZERO)
  // OkHttpEngine bypasses config {} when webSocketFactory is set, so disabling redirects here
  // preserves Ktor's OkHttpConfig policy and prevents upgrade redirects from forwarding auth or
  // API-key headers to another origin.
  builder.followRedirects(false)
  builder.followSslRedirects(false)
}

/** Shared OkHttp client backing ADK-constructed [Gemini] Live WebSocket sessions. */
internal val sharedGenAiWebSocketClient: OkHttpClient by lazy {
  OkHttpClient.Builder().apply { configureGenAiWebSocketClient(this) }.build()
}

/**
 * [WebSocket.Factory] wrapper that enforces a fail-fast limit on concurrent WebSocket upgrades and
 * open sessions.
 *
 * Without admission control, calls past [maxConcurrentSockets] queue inside OkHttp's [Dispatcher]
 * while existing Live reader loops hold all slots; because [Gemini]'s Live opener detaches from
 * caller cancellation to close late-opening sockets, timed-out or retried callers would otherwise
 * leave queued upgrades and closer coroutines parked indefinitely and open stale sessions once
 * capacity returns.
 */
internal class BoundedWebSocketFactory(
  private val delegate: WebSocket.Factory,
  internal val maxConcurrentSockets: Int,
) : WebSocket.Factory {
  private val permits = Semaphore(maxConcurrentSockets)

  internal val availablePermits: Int
    get() = permits.availablePermits()

  override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
    if (!permits.tryAcquire()) {
      val rejected = RejectedWebSocket(request)
      listener.onFailure(
        rejected,
        IOException(
          "Shared Gemini Live WebSocket limit ($maxConcurrentSockets) reached; pass your own " +
            "GenAI Client for additional concurrent Live sessions."
        ),
        null,
      )
      return rejected
    }
    val released = AtomicBoolean(false)
    val releaseOnce = {
      if (released.compareAndSet(false, true)) {
        permits.release()
      }
    }
    val wrappedListener =
      object : WebSocketListener() {
        private inline fun releaseOnNonExceptionThrowable(block: () -> Unit) {
          try {
            block()
          } catch (t: Throwable) {
            // OkHttp's RealWebSocket.loopReader catches Exception (routing it to onFailure), not
            // Error. Release here so a fatal callback Error cannot permanently leak a permit.
            if (t !is Exception) releaseOnce()
            throw t
          }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
          releaseOnNonExceptionThrowable { listener.onOpen(webSocket, response) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          releaseOnNonExceptionThrowable { listener.onMessage(webSocket, text) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
          releaseOnNonExceptionThrowable { listener.onMessage(webSocket, bytes) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          releaseOnNonExceptionThrowable { listener.onClosing(webSocket, code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          // Release before notifying the listener so a caller waking up on close sees the freed
          // slot immediately; sharedGenAiWebSocketDispatcher includes headroom for the brief
          // reader-thread exit overlap.
          releaseOnce()
          listener.onClosed(webSocket, code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          releaseOnce()
          listener.onFailure(webSocket, t, response)
        }
      }
    return try {
      delegate.newWebSocket(request, wrappedListener)
    } catch (t: Throwable) {
      releaseOnce()
      throw t
    }
  }

  private class RejectedWebSocket(private val originalRequest: Request) : WebSocket {
    override fun request(): Request = originalRequest

    override fun queueSize(): Long = 0L

    override fun send(text: String): Boolean = false

    override fun send(bytes: ByteString): Boolean = false

    override fun close(code: Int, reason: String?): Boolean = false

    override fun cancel() {}
  }
}

/** Fail-fast bounded WebSocket factory shared by ADK-constructed [Gemini] Live sessions. */
internal val sharedGenAiWebSocketFactory: BoundedWebSocketFactory by lazy {
  BoundedWebSocketFactory(sharedGenAiWebSocketClient, GEMINI_LIVE_MAX_REQUESTS)
}

/**
 * Returns [ClientOptions] backed by a fresh, unparented Ktor [OkHttp] engine that shares ADK's
 * isolated daemon dispatchers, connection pool, and bounded Live WebSocket factory.
 *
 * Constructing a fresh engine per GenAI SDK `Client` (rather than sharing one static
 * `OkHttpEngine`) avoids rooting Ktor `HttpClient` child `Job`s onto a process-wide engine while
 * still allocating zero threads or connection pools per [Gemini] instance. Because the GenAI SDK
 * sets `ownsEngine = false` when `customHttpClient` is provided, calling `Client.close()` never
 * closes the shared pools, and discarding a [Gemini] instance lets its engine and child jobs be
 * garbage-collected immediately.
 */
internal actual fun defaultGenAiClientOptions(): ClientOptions? =
  ClientOptions(
    customHttpClient =
      OkHttp.create {
        webSocketFactory = sharedGenAiWebSocketFactory
        config { configureGenAiHttpClient(this) }
      }
  )
