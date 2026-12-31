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

import com.google.adk.kt.clients.NonShutdownExecutorService
import com.google.adk.kt.clients.createStandaloneDaemonExecutor
import com.google.common.truth.Truth.assertThat
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher as MockWebServerDispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/** Tests for the HTTP clients that [GoogleApiClient] builds and shares. */
@RunWith(JUnit4::class)
class GoogleApiClientTest {

  private val server = MockWebServer()
  private val client = GoogleApiClient.defaultHttpClient()

  @Before
  fun setUp() {
    server.start()
  }

  @After
  fun tearDown() {
    client.close()
    server.close()
    // Evict idle sockets for the closed MockWebServer port so later GET tests on the same JVM
    // cannot pick up a stale CLOSE_WAIT socket on ephemeral port reuse (OkHttp skips extensive
    // health checks for GET and retryOnConnectionFailure is false).
    GoogleApiClient.sharedConnectionPool.evictAll()
  }

  @Test
  fun defaultHttpClient_closesTheConnectionOfACancelledCall() {
    // A raw socket, since the test has to see the client close the connection.
    ServerSocket(0).use { listener ->
      val requestReceived = CompletableFuture<Socket>()
      val closed = CompletableFuture<Unit>()
      thread(isDaemon = true) {
        runCatching {
          listener.accept().use { socket ->
            // Never answers, so the call is still waiting when it is cancelled.
            readHead(socket.getInputStream())
            requestReceived.complete(socket)
            // Returns, or fails with a reset, once either side closes the connection.
            runCatching {
              val unused = socket.getInputStream().readAllBytes()
            }
          }
        }
        closed.complete(Unit)
      }

      runBlocking {
        val call = launch {
          // Cancelling closes the socket, so the call can end with a SocketException instead.
          val unusedResult = runCatching { client.get("http://localhost:${listener.localPort}/") }
        }
        val unused = withTimeout(5.seconds) { requestReceived.await() }
        withTimeout(5.seconds) { call.cancelAndJoin() }
      }

      // The Java engine left the connection open until the server answered.
      val closedByClient = runCatching { closed.get(5, TimeUnit.SECONDS) }.isSuccess
      requestReceived.getNow(null)?.close()
      assertThat(closedByClient).isTrue()
    }
  }

  @Test
  fun defaultHttpClient_leavesNoThreadThatKeepsTheJvmAlive() {
    server.enqueue(MockResponse())
    val before = nonDaemonThreads()

    val unused = runBlocking { client.get(server.url("/").toString()) }

    // OkHttp's default dispatcher threads would hold the JVM open for a minute after the call.
    val added = (nonDaemonThreads() - before).map { it.name }
    assertThat(added.filter { it.startsWith("OkHttp") || it.startsWith("ADK") }).isEmpty()
  }

  @Test
  fun defaultHttpClient_doesNotResendAPostTheServerRead() {
    val url = server.url("/").toString()
    server.enqueue(MockResponse())
    // Reads the whole POST on the reused connection, then drops it without answering.
    server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
    server.enqueue(MockResponse())

    runBlocking {
      // Leaves the first connection in the pool for the POST to reuse.
      val unused = client.get(url)
      val unusedResult = runCatching { client.post(url) { setBody("{}") } }
    }

    // The POST has to reuse the pooled connection, the path where OkHttp resent it.
    val get = server.takeRequest()
    assertThat(server.takeRequest().connectionIndex).isEqualTo(get.connectionIndex)
    // A resend would run the same write twice.
    assertThat(server.requestCount).isEqualTo(2)
  }

  @Test
  fun sharedHttpClient_configuresTimeoutsConcurrencyRetryAndIsolatedPool() {
    val okHttpClient =
      OkHttpClient.Builder().apply(GoogleApiClient::configureSharedHttpClient).build()

    assertThat(okHttpClient.connectTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.readTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.writeTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.retryOnConnectionFailure).isFalse()
    assertThat(okHttpClient.dispatcher).isSameInstanceAs(GoogleApiClient.sharedDispatcher)
    assertThat(okHttpClient.dispatcher.executorService)
      .isInstanceOf(NonShutdownExecutorService::class.java)
    assertThat(okHttpClient.dispatcher.maxRequests)
      .isEqualTo(GoogleApiClient.SHARED_HTTP_MAX_REQUESTS)
    assertThat(okHttpClient.dispatcher.maxRequestsPerHost)
      .isEqualTo(GoogleApiClient.SHARED_HTTP_MAX_REQUESTS_PER_HOST)
    assertThat(okHttpClient.connectionPool).isSameInstanceAs(GoogleApiClient.sharedConnectionPool)
  }

  @Test
  fun sharedRagReadHttpClient_usesDedicatedRagReadDispatcherAndTenMinuteReadTimeout() {
    val okHttpClient =
      OkHttpClient.Builder().apply(GoogleApiClient::configureSharedRagReadHttpClient).build()

    assertRagReadOkHttpConfig(okHttpClient)

    // Inspect the actual live sharedRagReadHttpClient.engine config (not just a scratch builder)
    // so rewiring sharedRagReadHttpClient to configureSharedHttpClient fails this test.
    val liveEngineConfig = GoogleApiClient.sharedRagReadHttpClient.engine.config as OkHttpConfig
    @Suppress("UNCHECKED_CAST")
    val configureFn =
      OkHttpConfig::class.java.getMethod("getConfig\$ktor_client_okhttp").invoke(liveEngineConfig)
        as (OkHttpClient.Builder) -> Unit
    val liveOkHttpClient = OkHttpClient.Builder().apply(configureFn).build()
    assertRagReadOkHttpConfig(liveOkHttpClient)

    assertThat(GoogleApiClient.sharedRagReadHttpClient)
      .isNotSameInstanceAs(GoogleApiClient.sharedHttpClient)
    assertThat(GoogleApiClient.sharedRagReadHttpClient)
      .isNotSameInstanceAs(GoogleApiClient.sharedUploadHttpClient)
    assertThat(GoogleApiClient.sharedRagReadDispatcher)
      .isNotSameInstanceAs(GoogleApiClient.sharedDispatcher)
    assertThat(GoogleApiClient.sharedRagReadDispatcher)
      .isNotSameInstanceAs(GoogleApiClient.sharedUploadDispatcher)

    // Verify at runtime that live requests on sharedRagReadHttpClient execute on
    // sharedRagReadDispatcher without occupying sharedDispatcher or blocking sharedHttpClient.
    val readArrived = CountDownLatch(1)
    val releaseRead = CountDownLatch(1)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          if (request.target == "/rag-read") {
            readArrived.countDown()
            releaseRead.await(5, TimeUnit.SECONDS)
          }
          return MockResponse(code = 200)
        }
      }

    val readStatus = runBlocking {
      val readCall =
        async(Dispatchers.IO) {
          GoogleApiClient.sharedRagReadHttpClient.get(server.url("/rag-read").toString())
        }
      try {
        assertThat(readArrived.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(GoogleApiClient.sharedRagReadDispatcher.runningCallsCount()).isAtLeast(1)
        assertThat(GoogleApiClient.sharedDispatcher.runningCallsCount()).isEqualTo(0)
        assertThat(GoogleApiClient.sharedUploadDispatcher.runningCallsCount()).isEqualTo(0)
        val regularStatus =
          GoogleApiClient.sharedHttpClient.get(server.url("/regular").toString()).status.value
        assertThat(regularStatus).isEqualTo(200)
      } finally {
        releaseRead.countDown()
        val unused = runCatching { readCall.await() }
      }
      readCall.await().status.value
    }
    assertThat(readStatus).isEqualTo(200)
  }

  private fun assertRagReadOkHttpConfig(okHttpClient: OkHttpClient) {
    assertThat(okHttpClient.connectTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.readTimeoutMillis).isEqualTo(600_000)
    assertThat(okHttpClient.writeTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.retryOnConnectionFailure).isFalse()
    assertThat(okHttpClient.dispatcher).isSameInstanceAs(GoogleApiClient.sharedRagReadDispatcher)
    assertThat(okHttpClient.dispatcher).isNotSameInstanceAs(GoogleApiClient.sharedDispatcher)
    assertThat(okHttpClient.dispatcher).isNotSameInstanceAs(GoogleApiClient.sharedUploadDispatcher)
    assertThat(okHttpClient.dispatcher.executorService)
      .isInstanceOf(NonShutdownExecutorService::class.java)
    assertThat(okHttpClient.dispatcher.executorService)
      .isSameInstanceAs(GoogleApiClient.sharedDispatcher.executorService)
    assertThat(okHttpClient.dispatcher.maxRequests)
      .isEqualTo(GoogleApiClient.SHARED_RAG_READ_MAX_REQUESTS)
    assertThat(okHttpClient.dispatcher.maxRequestsPerHost)
      .isEqualTo(GoogleApiClient.SHARED_RAG_READ_MAX_REQUESTS_PER_HOST)
    assertThat(okHttpClient.connectionPool).isSameInstanceAs(GoogleApiClient.sharedConnectionPool)
  }

  @Test
  fun sharedUploadHttpClient_usesDedicatedUploadDispatcherAndTenMinuteReadTimeout() {
    val okHttpClient =
      OkHttpClient.Builder().apply(GoogleApiClient::configureSharedUploadHttpClient).build()

    assertThat(okHttpClient.connectTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.readTimeoutMillis).isEqualTo(600_000)
    assertThat(okHttpClient.writeTimeoutMillis).isEqualTo(10_000)
    assertThat(okHttpClient.retryOnConnectionFailure).isFalse()
    assertThat(okHttpClient.dispatcher).isSameInstanceAs(GoogleApiClient.sharedUploadDispatcher)
    assertThat(okHttpClient.dispatcher).isNotSameInstanceAs(GoogleApiClient.sharedDispatcher)
    assertThat(okHttpClient.dispatcher.executorService)
      .isInstanceOf(NonShutdownExecutorService::class.java)
    assertThat(okHttpClient.dispatcher.maxRequests)
      .isEqualTo(GoogleApiClient.SHARED_UPLOAD_MAX_REQUESTS)
    assertThat(okHttpClient.dispatcher.maxRequestsPerHost)
      .isEqualTo(GoogleApiClient.SHARED_UPLOAD_MAX_REQUESTS_PER_HOST)
    assertThat(okHttpClient.connectionPool).isSameInstanceAs(GoogleApiClient.sharedConnectionPool)

    // Verify at runtime that live requests on sharedUploadHttpClient execute on
    // sharedUploadDispatcher rather than sharedDispatcher.
    val uploadArrived = CountDownLatch(1)
    val releaseUpload = CountDownLatch(1)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          if (request.target == "/upload") {
            uploadArrived.countDown()
            releaseUpload.await(5, TimeUnit.SECONDS)
          }
          return MockResponse(code = 200)
        }
      }

    runBlocking {
      val uploadCall =
        async(Dispatchers.IO) {
          GoogleApiClient.sharedUploadHttpClient.get(server.url("/upload").toString())
        }
      try {
        assertThat(uploadArrived.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(GoogleApiClient.sharedUploadDispatcher.runningCallsCount()).isAtLeast(1)
        val regularStatus =
          GoogleApiClient.sharedHttpClient.get(server.url("/regular").toString()).status.value
        assertThat(regularStatus).isEqualTo(200)
      } finally {
        releaseUpload.countDown()
        val unused = uploadCall.await()
      }
    }
  }

  @Test
  fun sharedHttpClient_closesTheConnectionOfACancelledCall() {
    ServerSocket(0).use { listener ->
      val requestReceived = CompletableFuture<Socket>()
      val closed = CompletableFuture<Unit>()
      thread(isDaemon = true) {
        runCatching {
          listener.accept().use { socket ->
            readHead(socket.getInputStream())
            requestReceived.complete(socket)
            runCatching {
              val unused = socket.getInputStream().readAllBytes()
            }
          }
        }
        closed.complete(Unit)
      }

      runBlocking {
        val call = launch {
          val unusedResult = runCatching {
            GoogleApiClient.sharedHttpClient.get("http://localhost:${listener.localPort}/")
          }
        }
        val unused = withTimeout(5.seconds) { requestReceived.await() }
        withTimeout(5.seconds) { call.cancelAndJoin() }
      }

      val closedByClient = runCatching { closed.get(5, TimeUnit.SECONDS) }.isSuccess
      requestReceived.getNow(null)?.close()
      assertThat(closedByClient).isTrue()
    }
  }

  @Test
  fun sharedHttpClient_doesNotResendAPostTheServerRead() {
    val url = server.url("/").toString()
    server.enqueue(MockResponse())
    server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
    server.enqueue(MockResponse())

    runBlocking {
      val unused = GoogleApiClient.sharedHttpClient.get(url)
      val unusedResult = runCatching {
        GoogleApiClient.sharedHttpClient.post(url) { setBody("{}") }
      }
    }

    val get = server.takeRequest()
    assertThat(server.takeRequest().connectionIndex).isEqualTo(get.connectionIndex)
    assertThat(server.requestCount).isEqualTo(2)
  }

  @Test
  fun sharedRagReadHttpClient_doesNotResendAPostTheServerRead() {
    val url = server.url("/").toString()
    server.enqueue(MockResponse())
    server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
    server.enqueue(MockResponse())

    runBlocking {
      val unused = GoogleApiClient.sharedRagReadHttpClient.get(url)
      val unusedResult = runCatching {
        GoogleApiClient.sharedRagReadHttpClient.post(url) { setBody("{}") }
      }
    }

    val get = server.takeRequest()
    assertThat(server.takeRequest().connectionIndex).isEqualTo(get.connectionIndex)
    assertThat(server.requestCount).isEqualTo(2)
  }

  @Test
  fun sharedUploadHttpClient_doesNotResendAPostTheServerRead() {
    val url = server.url("/").toString()
    server.enqueue(MockResponse())
    server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
    server.enqueue(MockResponse())

    runBlocking {
      val unused = GoogleApiClient.sharedUploadHttpClient.get(url)
      val unusedResult = runCatching {
        GoogleApiClient.sharedUploadHttpClient.post(url) { setBody("{}") }
      }
    }

    val get = server.takeRequest()
    assertThat(server.takeRequest().connectionIndex).isEqualTo(get.connectionIndex)
    assertThat(server.requestCount).isEqualTo(2)
  }

  @Test
  fun defaultHttpClient_appliesCustomReadTimeoutThroughKtorOkHttpEngine() {
    val shortTimeoutClient = GoogleApiClient.defaultHttpClient(readTimeout = Duration.ofMillis(150))
    val releaseServer = CountDownLatch(1)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          releaseServer.await(2, TimeUnit.SECONDS)
          return MockResponse(code = 200)
        }
      }

    try {
      assertFailsWith<SocketTimeoutException> {
        runBlocking { shortTimeoutClient.get(server.url("/slow").toString()) }
      }
    } finally {
      releaseServer.countDown()
      shortTimeoutClient.close()
    }
  }

  @Test
  fun sharedHttpClient_isolatedFromUnrelatedOkHttpClientClose() {
    val url = server.url("/").toString()
    repeat(5) { server.enqueue(MockResponse()) }

    // Leave unrelated and control on Ktor's global okHttpClientPrototype.connectionPool so
    // closing unrelated evicts that prototype pool; give unrelated a captured executor so we can
    // await OkHttpEngine's async close coroutine strictly after evictAll() runs.
    val unrelatedExecutor = createStandaloneDaemonExecutor("test-unrelated-okhttp")
    val unrelated =
      HttpClient(OkHttp) { engine { config { dispatcher(Dispatcher(unrelatedExecutor)) } } }
    val control = HttpClient(OkHttp)

    try {
      runBlocking {
        val unusedShared1 = GoogleApiClient.sharedHttpClient.get(url)
        val sharedFirst = server.takeRequest().connectionIndex

        val unusedControl1 = control.get(url)
        val controlFirst = server.takeRequest().connectionIndex

        val unusedUnrelated = unrelated.get(url)
        val unusedReq = server.takeRequest()

        unrelated.close()
        assertThat(unrelatedExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue()

        // Proves unrelated.close() actually evicted Ktor's global prototype connection pool.
        val unusedControl2 = control.get(url)
        val controlSecond = server.takeRequest().connectionIndex
        assertThat(controlSecond).isNotEqualTo(controlFirst)

        // ADK's shared pool is isolated, so its warm TCP connection stays pooled and is reused.
        val unusedShared2 = GoogleApiClient.sharedHttpClient.get(url)
        val sharedSecond = server.takeRequest().connectionIndex
        assertThat(sharedSecond).isEqualTo(sharedFirst)
      }
    } finally {
      unrelated.close()
      control.close()
    }
  }

  @Test
  fun sharedHttpClient_runsMoreThanFiveConcurrentCallsToSameHost() {
    val concurrency = 8
    val allArrived = CountDownLatch(concurrency)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          allArrived.countDown()
          val reached = allArrived.await(5, TimeUnit.SECONDS)
          return MockResponse(code = if (reached) 200 else 504)
        }
      }

    val statuses = runBlocking {
      withTimeout(10.seconds) {
        (1..concurrency)
          .map {
            async(Dispatchers.IO) {
              GoogleApiClient.sharedHttpClient
                .get(server.url("/concurrent/$it").toString())
                .status
                .value
            }
          }
          .awaitAll()
      }
    }

    assertThat(statuses).containsExactlyElementsIn(List(concurrency) { 200 })
  }

  @Test
  fun defaultHttpClient_isolatedFromUnrelatedOkHttpClientCloseAndSharedPool() {
    val url = server.url("/").toString()
    repeat(7) { server.enqueue(MockResponse()) }

    val standalone = GoogleApiClient.defaultHttpClient()
    val unrelatedExecutor = createStandaloneDaemonExecutor("test-unrelated-default")
    val unrelated =
      HttpClient(OkHttp) { engine { config { dispatcher(Dispatcher(unrelatedExecutor)) } } }
    val control = HttpClient(OkHttp)

    try {
      runBlocking {
        val unusedShared1 = GoogleApiClient.sharedHttpClient.get(url)
        val sharedFirst = server.takeRequest().connectionIndex

        val unusedStandalone1 = standalone.get(url)
        val standaloneFirst = server.takeRequest().connectionIndex
        assertThat(standaloneFirst).isNotEqualTo(sharedFirst)

        val unusedControl1 = control.get(url)
        val controlFirst = server.takeRequest().connectionIndex

        val unusedUnrelated = unrelated.get(url)
        val unusedReq = server.takeRequest()

        unrelated.close()
        assertThat(unrelatedExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue()

        // Proves unrelated.close() actually evicted Ktor's global prototype connection pool.
        val unusedControl2 = control.get(url)
        val controlSecond = server.takeRequest().connectionIndex
        assertThat(controlSecond).isNotEqualTo(controlFirst)

        // Standalone defaultHttpClient has its own isolated ConnectionPool, so its socket survives.
        val unusedStandalone2 = standalone.get(url)
        val standaloneSecond = server.takeRequest().connectionIndex
        assertThat(standaloneSecond).isEqualTo(standaloneFirst)

        // Closing standalone defaultHttpClient must never evict ADK's shared pool.
        standalone.close()
        withTimeout(5.seconds) { standalone.engine.coroutineContext[Job]?.join() }
        val unusedShared2 = GoogleApiClient.sharedHttpClient.get(url)
        val sharedSecond = server.takeRequest().connectionIndex
        assertThat(sharedSecond).isEqualTo(sharedFirst)
      }
    } finally {
      standalone.close()
      unrelated.close()
      control.close()
    }
  }

  @Test
  fun nonShutdownExecutorService_ignoresShutdownAndCloseAndKeepsRunningTasks() {
    val delegate = createStandaloneDaemonExecutor("test-non-shutdown")
    val wrapper = NonShutdownExecutorService(delegate)
    try {
      wrapper.shutdown()
      assertThat(wrapper.isShutdown).isFalse()
      assertThat(wrapper.isTerminated).isFalse()
      assertThat(wrapper.submit<String> { "after-shutdown" }.get(5, TimeUnit.SECONDS))
        .isEqualTo("after-shutdown")

      assertThat(wrapper.shutdownNow()).isEmpty()
      assertThat(wrapper.isShutdown).isFalse()
      assertThat(wrapper.isTerminated).isFalse()
      assertThat(wrapper.submit<String> { "after-shutdown-now" }.get(5, TimeUnit.SECONDS))
        .isEqualTo("after-shutdown-now")

      // Explicit AutoCloseable.close() must also be a no-op (never terminating delegate on JDK 19+
      // or hanging in ExecutorService.close()'s awaitTermination loop).
      wrapper.close()
      assertThat(delegate.isShutdown).isFalse()
      assertThat(wrapper.isShutdown).isFalse()
      assertThat(wrapper.isTerminated).isFalse()
      assertThat(wrapper.submit<String> { "after-close" }.get(5, TimeUnit.SECONDS))
        .isEqualTo("after-close")
    } finally {
      delegate.shutdownNow()
    }
  }

  /** Reads a request up to the blank line that ends its headers. */
  private fun readHead(input: InputStream) {
    val reader = input.bufferedReader()
    while (reader.readLine()?.isNotEmpty() == true) {}
  }

  private fun nonDaemonThreads(): Set<Thread> =
    Thread.getAllStackTraces().keys.filter { it.isAlive && !it.isDaemon }.toSet()
}
