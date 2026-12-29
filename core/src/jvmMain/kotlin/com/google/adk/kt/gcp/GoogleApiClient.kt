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

package com.google.adk.kt.gcp

import com.google.adk.kt.clients.createSharedDaemonExecutor
import com.google.adk.kt.clients.createStandaloneDaemonExecutor
import com.google.auth.oauth2.GoogleCredentials
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * A thin authenticated transport for Google Cloud REST APIs.
 *
 * It uses the ktor [HttpClient] (without taking ownership or closing it) and the OAuth
 * [GoogleCredentials], injecting a fresh bearer token (plus the `x-goog-user-project` quota-project
 * header when the credentials declare one) into every request. It is service-agnostic: callers
 * configure the full request (URL, method, body) through [execute], so a single instance can back
 * any Google Cloud API (e.g. Vertex AI sessions or RAG).
 *
 * @property httpClient The underlying ktor [HttpClient].
 * @property credentials The Google credentials used for authentication.
 */
internal class GoogleApiClient(
  private val httpClient: HttpClient = sharedHttpClient,
  private val credentials: GoogleCredentials = defaultCredentials(),
) {

  /**
   * Executes a request configured by [block] after adding the `Authorization` bearer token and,
   * when present, the `x-goog-user-project` quota-project header. The token refresh (which may
   * block) runs on the IO dispatcher; the request itself is non-blocking.
   */
  suspend fun execute(block: HttpRequestBuilder.() -> Unit): HttpResponse {
    val token =
      withContext(Dispatchers.IO) {
        credentials.refreshIfExpired()
        credentials.accessToken.tokenValue
      }
    val quotaProject = credentials.quotaProjectId
    return httpClient.request {
      header(HttpHeaders.Authorization, "Bearer $token")
      if (quotaProject != null) {
        header(QUOTA_PROJECT_HEADER, quotaProject)
      }
      block()
    }
  }

  companion object {
    private const val QUOTA_PROJECT_HEADER = "x-goog-user-project"
    private const val MAX_SHARED_IDLE_CONNECTIONS = 32
    private const val IDLE_CONNECTION_KEEP_ALIVE_MINUTES = 5L

    /** Safety-valve concurrency ceiling for shared Vertex AI REST API calls. */
    internal const val SHARED_HTTP_MAX_REQUESTS = 256

    /** Per-host concurrency ceiling for shared Vertex AI REST API calls. */
    internal const val SHARED_HTTP_MAX_REQUESTS_PER_HOST = 256

    /**
     * Separate concurrency ceiling for long-running RAG read calls (`retrieveContexts`), matching
     * [SHARED_UPLOAD_MAX_REQUESTS], so stalled 10-minute reads cannot exhaust request slots needed
     * by 10-second Vertex AI REST calls on [sharedDispatcher] or RAG uploads on
     * [sharedUploadDispatcher].
     */
    internal const val SHARED_RAG_READ_MAX_REQUESTS = 64

    /** Per-host concurrency ceiling for shared RAG read calls. */
    internal const val SHARED_RAG_READ_MAX_REQUESTS_PER_HOST = 64

    /**
     * Separate concurrency ceiling for slow multipart RAG uploads so they cannot exhaust request
     * slots needed by session, memory bank, example store, or RAG search calls.
     */
    internal const val SHARED_UPLOAD_MAX_REQUESTS = 64

    /** Per-host concurrency ceiling for shared RAG uploads. */
    internal const val SHARED_UPLOAD_MAX_REQUESTS_PER_HOST = 64

    /** A 3.5 MB upload took 76 seconds in a live test; Python's client sets no limit. */
    internal val UPLOAD_READ_TIMEOUT: Duration = Duration.ofMinutes(10)

    /**
     * Preserves the 10-minute read timeout for RAG `retrieveContexts` calls against large or cold
     * corpora.
     */
    internal val RAG_READ_TIMEOUT: Duration = Duration.ofMinutes(10)

    private val sharedExecutor: ExecutorService by lazy {
      createSharedDaemonExecutor("ADK Google API client")
    }

    /** Isolated connection pool shared by ADK's default Vertex AI HTTP clients. */
    internal val sharedConnectionPool: ConnectionPool by lazy {
      ConnectionPool(
        MAX_SHARED_IDLE_CONNECTIONS,
        IDLE_CONNECTION_KEEP_ALIVE_MINUTES,
        TimeUnit.MINUTES,
      )
    }

    /** Shared daemon dispatcher for standard Vertex AI REST API calls. */
    internal val sharedDispatcher: Dispatcher by lazy {
      Dispatcher(sharedExecutor).apply {
        maxRequests = SHARED_HTTP_MAX_REQUESTS
        maxRequestsPerHost = SHARED_HTTP_MAX_REQUESTS_PER_HOST
      }
    }

    /**
     * Dedicated daemon dispatcher bulkhead for long-running RAG read calls, sharing
     * [sharedExecutor] (zero extra thread pools) so slow 10-minute reads cannot starve 10-second
     * Vertex AI REST calls on [sharedDispatcher] or slow uploads on [sharedUploadDispatcher].
     */
    internal val sharedRagReadDispatcher: Dispatcher by lazy {
      Dispatcher(sharedExecutor).apply {
        maxRequests = SHARED_RAG_READ_MAX_REQUESTS
        maxRequestsPerHost = SHARED_RAG_READ_MAX_REQUESTS_PER_HOST
      }
    }

    /** Dedicated daemon dispatcher for slow RAG uploads, sharing [sharedExecutor]. */
    internal val sharedUploadDispatcher: Dispatcher by lazy {
      Dispatcher(sharedExecutor).apply {
        maxRequests = SHARED_UPLOAD_MAX_REQUESTS
        maxRequestsPerHost = SHARED_UPLOAD_MAX_REQUESTS_PER_HOST
      }
    }

    /** Applies ADK's shared Vertex AI OkHttp settings to [builder]. */
    internal fun configureSharedClient(
      builder: OkHttpClient.Builder,
      dispatcher: Dispatcher,
      readTimeout: Duration? = null,
    ) {
      builder.dispatcher(dispatcher)
      builder.connectionPool(sharedConnectionPool)
      readTimeout?.let { builder.readTimeout(it) }
      // OkHttp would resend a POST the server already read, so a write could run twice.
      builder.retryOnConnectionFailure(false)
    }

    /** Applies ADK's standard Vertex AI REST settings to [builder]. */
    internal fun configureSharedHttpClient(builder: OkHttpClient.Builder) {
      configureSharedClient(builder, sharedDispatcher)
    }

    /** Applies ADK's long-running RAG read settings to [builder]. */
    internal fun configureSharedRagReadHttpClient(builder: OkHttpClient.Builder) {
      configureSharedClient(builder, sharedRagReadDispatcher, readTimeout = RAG_READ_TIMEOUT)
    }

    /** Applies ADK's long-running RAG upload settings to [builder]. */
    internal fun configureSharedUploadHttpClient(builder: OkHttpClient.Builder) {
      configureSharedClient(builder, sharedUploadDispatcher, readTimeout = UPLOAD_READ_TIMEOUT)
    }

    private fun createSharedClient(configure: OkHttpClient.Builder.() -> Unit): HttpClient =
      HttpClient(OkHttp.create { config { configure() } }) {}

    /**
     * Process-shared Ktor client on an isolated OkHttp connection pool and daemon thread pool,
     * using OkHttp's default 10-second timeouts and disabling automatic retries on connection
     * failure. Used by default for Vertex AI session, memory bank, and example store services.
     */
    internal val sharedHttpClient: HttpClient by lazy {
      createSharedClient(::configureSharedHttpClient)
    }

    /**
     * Process-shared Ktor client for RAG read calls (`retrieveContexts`), sharing [sharedExecutor]
     * and [sharedConnectionPool] on a dedicated [sharedRagReadDispatcher] bulkhead (64 slots) with
     * a 10-minute [RAG_READ_TIMEOUT] while preserving OkHttp's 10-second connect and write
     * timeouts.
     *
     * All three shared clients ([sharedHttpClient], [sharedRagReadHttpClient], and
     * [sharedUploadHttpClient]) reuse [sharedExecutor] and [sharedConnectionPool], adding zero
     * extra thread pools or connection pools. Giving RAG reads their own [sharedRagReadDispatcher]
     * bulkhead (64 slots, matching [sharedUploadDispatcher]) ensures stalled 10-minute reads
     * against large or cold corpora cannot starve 10-second `VertexAiSessionService`,
     * `VertexAiMemoryBankService`, or `VertexAiExampleStore` calls on [sharedDispatcher], while
     * keeping reads isolated from slow multipart imports on [sharedUploadDispatcher]. A separate
     * client is required because OkHttp configures `readTimeout` per `OkHttpClient`, whereas Ktor's
     * `HttpTimeout.socketTimeoutMillis` couples `readTimeout` and `writeTimeout` together (raising
     * `writeTimeout` too) and relies on a 10-entry LRU client cache.
     */
    internal val sharedRagReadHttpClient: HttpClient by lazy {
      createSharedClient(::configureSharedRagReadHttpClient)
    }

    /**
     * Process-shared Ktor client for long-running RAG file uploads, sharing [sharedExecutor] and
     * [sharedConnectionPool] on a dedicated [sharedUploadDispatcher] with a 10-minute read timeout
     * while preserving OkHttp's 10-second connect and write timeouts.
     */
    internal val sharedUploadHttpClient: HttpClient by lazy {
      createSharedClient(::configureSharedUploadHttpClient)
    }

    /** Application-default credentials scoped for Google Cloud Platform. */
    fun defaultCredentials(): GoogleCredentials =
      GoogleCredentials.getApplicationDefault()
        .createScoped("https://www.googleapis.com/auth/cloud-platform")

    /**
     * Builds a standalone, caller-owned closeable Ktor client on the OkHttp engine with its own
     * daemon thread pool and isolated [ConnectionPool] (used for standalone lifecycle testing;
     * production Vertex AI services default to [sharedHttpClient], [sharedRagReadHttpClient], or
     * [sharedUploadHttpClient]). Closing it never evicts Ktor's global prototype pool or ADK's
     * shared pools.
     */
    fun defaultHttpClient(readTimeout: Duration? = null): HttpClient {
      // Hoist Dispatcher and ConnectionPool outside config {} so OkHttpEngine's client cache
      // reuses one isolated pool and executor per client instead of allocating on cache misses or
      // inheriting Ktor's JVM-wide okHttpClientPrototype.connectionPool.
      val clientDispatcher = Dispatcher(createStandaloneDaemonExecutor("ADK Google API client"))
      val clientConnectionPool = ConnectionPool()
      return HttpClient(OkHttp) {
        engine {
          config {
            dispatcher(clientDispatcher)
            connectionPool(clientConnectionPool)
            readTimeout?.let { this.readTimeout(it) }
            // OkHttp would resend a POST the server already read, so a write could run twice.
            retryOnConnectionFailure(false)
          }
        }
      }
    }
  }
}
