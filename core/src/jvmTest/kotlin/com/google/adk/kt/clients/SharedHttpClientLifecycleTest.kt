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

package com.google.adk.kt.clients

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.examples.VertexAiExampleStore
import com.google.adk.kt.gcp.GoogleApiClient
import com.google.adk.kt.interop.CompletableFutureSessionService
import com.google.adk.kt.memory.VertexAiMemoryBankService
import com.google.adk.kt.memory.VertexAiRagClient
import com.google.adk.kt.memory.VertexAiRagMemoryService
import com.google.adk.kt.memory.dto.RagQueryDto
import com.google.adk.kt.memory.dto.RagResourceDto
import com.google.adk.kt.memory.dto.RetrieveContextsRequestDto
import com.google.adk.kt.memory.dto.VertexRagStoreDto
import com.google.adk.kt.models.BoundedWebSocketFactory
import com.google.adk.kt.models.GEMINI_HTTP_MAX_REQUESTS
import com.google.adk.kt.models.GEMINI_HTTP_MAX_REQUESTS_PER_HOST
import com.google.adk.kt.models.GEMINI_LIVE_CONNECT_TIMEOUT
import com.google.adk.kt.models.GEMINI_LIVE_DISPATCHER_HEADROOM
import com.google.adk.kt.models.GEMINI_LIVE_HANDSHAKE_CALL_TIMEOUT
import com.google.adk.kt.models.GEMINI_LIVE_MAX_REQUESTS
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.models.configureGenAiHttpClient
import com.google.adk.kt.models.configureGenAiWebSocketClient
import com.google.adk.kt.models.defaultGenAiClientOptions
import com.google.adk.kt.models.sharedGenAiConnectionPool
import com.google.adk.kt.models.sharedGenAiHttpDispatcher
import com.google.adk.kt.models.sharedGenAiWebSocketClient
import com.google.adk.kt.models.sharedGenAiWebSocketDispatcher
import com.google.adk.kt.models.sharedGenAiWebSocketFactory
import com.google.adk.kt.sessions.BufferedSessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.VertexAiSessionService
import com.google.adk.kt.sessions.VertexAiSessionsClient
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.GenerateContentConfig
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.types.ClientOptions
import com.google.genai.kotlin.types.HttpOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.request.get
import io.ktor.client.request.url
import io.ktor.http.HttpMethod
import java.io.IOException
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher as MockWebServerDispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Lifecycle, pooling, isolation, and concurrency tests for ADK's shared daemon HTTP resources
 * backing [Gemini], [VertexAiSessionService], [VertexAiMemoryBankService],
 * [VertexAiRagMemoryService], and [VertexAiExampleStore].
 */
@RunWith(JUnit4::class)
class SharedHttpClientLifecycleTest {

  private lateinit var server: MockWebServer

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
  }

  @After
  fun tearDown() {
    server.close()
    GoogleApiClient.sharedConnectionPool.evictAll()
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun gemini_manyDefaultInstances_spawnNoNonDaemonThreadsAndReuseTcpConnection() {
    val baseUrl = server.url("/").toString()
    val instanceCount = 20
    repeat(instanceCount) { server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE)) }
    val before = nonDaemonThreads()

    // Exercise the public apiKey, vertexCredentials, and Builder constructors too.
    val unusedApiKey = Gemini(name = "gemini-test", apiKey = "key-public")
    val unusedVertex = Gemini(name = "gemini-test", vertexCredentials = fakeVertexCredentials())
    val unusedBuilder = Gemini.builder().name("gemini-test").apiKey("key-builder").build()

    // Send real HTTP requests through 20 distinct ADK-constructed Gemini instances without closing.
    val connectionIndices = mutableSetOf<Int>()
    runBlocking {
      repeat(instanceCount) { i ->
        val model = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-$i", baseUrl = baseUrl)
        val unused = model.generateContent(simpleRequest(), stream = false).toList()
        val recorded = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        connectionIndices += recorded.connectionIndex
        assertThat(recorded.headers["x-goog-api-key"]).isEqualTo("key-$i")
      }
    }

    // All 20 distinct Gemini instances share one underlying TCP connection without leaking keys.
    assertThat(connectionIndices).hasSize(1)

    val addedNonDaemon = (nonDaemonThreads() - before).map { it.name }
    assertThat(addedNonDaemon.filter { it.startsWith("OkHttp") || it.startsWith("ADK") }).isEmpty()
  }

  @Test
  fun gemini_vertexCredentials_usesSharedPoolAndSpawnsNoNonDaemonThreads() {
    val baseUrl = server.url("/").toString()
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))
    val before = nonDaemonThreads()

    val apiKeyModel = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-1", baseUrl = baseUrl)
    val vertexModel =
      Gemini.withVertexBaseUrl(
        name = "gemini-test",
        vertexCredentials = fakeVertexCredentials(),
        baseUrl = baseUrl,
      )
    assertThat(vertexModel.client.enterprise).isTrue()

    runBlocking {
      val unusedApi = apiKeyModel.generateContent(simpleRequest(), stream = false).toList()
      val unusedVertex = vertexModel.generateContent(simpleRequest(), stream = false).toList()
    }

    val apiReq = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    val vertexReq = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    assertThat(vertexReq.url.encodedPath).contains("/projects/test-project/locations/us-central1/")
    assertThat(vertexReq.headers["Authorization"]).isEqualTo("Bearer fake-vertex-token")
    // Reusing the TCP connection warmed by apiKeyModel proves the vertexCredentials branch of
    // createAdkClient wires defaultGenAiClientOptions() and shares sharedGenAiConnectionPool.
    assertThat(vertexReq.connectionIndex).isEqualTo(apiReq.connectionIndex)

    val addedNonDaemon = (nonDaemonThreads() - before).map { it.name }
    assertThat(addedNonDaemon.filter { it.startsWith("OkHttp") || it.startsWith("ADK") }).isEmpty()
  }

  @Test
  fun gemini_defaultClientOptions_createsFreshUnparentedEnginePerClient() {
    val options1 = checkNotNull(defaultGenAiClientOptions())
    val options2 = checkNotNull(defaultGenAiClientOptions())
    val engine1 = checkNotNull(options1.customHttpClient)
    val engine2 = checkNotNull(options2.customHttpClient)

    // Sharing one static OkHttpEngine would attach 2N Ktor HttpClient child Jobs to a static root.
    assertThat(engine1).isNotSameInstanceAs(engine2)
    assertThat(engine1.coroutineContext[Job]).isNotSameInstanceAs(engine2.coroutineContext[Job])

    val client1 = Client(apiKey = "k1", clientOptions = options1)
    assertThat(engine1.coroutineContext[Job]!!.children.toList()).isNotEmpty()
    assertThat(engine2.coroutineContext[Job]!!.children.toList()).isEmpty()

    // Because Client sets ownsEngine = false when customHttpClient is provided, closing Client
    // must never close or cancel engine1.
    client1.close()
    assertThat(engine1.coroutineContext[Job]!!.isActive).isTrue()
  }

  @Test
  fun gemini_httpAndWebSocketConfigs_enforceBudgetsTimeoutsAndRedirectPolicy() {
    val httpClient = OkHttpClient.Builder().apply(::configureGenAiHttpClient).build()

    assertThat(httpClient.dispatcher).isSameInstanceAs(sharedGenAiHttpDispatcher)
    assertThat(httpClient.dispatcher.executorService)
      .isInstanceOf(NonShutdownExecutorService::class.java)
    assertThat(httpClient.dispatcher.maxRequests).isEqualTo(GEMINI_HTTP_MAX_REQUESTS)
    assertThat(httpClient.dispatcher.maxRequestsPerHost)
      .isEqualTo(GEMINI_HTTP_MAX_REQUESTS_PER_HOST)
    assertThat(httpClient.connectionPool).isSameInstanceAs(sharedGenAiConnectionPool)

    val wsFactory =
      (defaultGenAiClientOptions()!!.customHttpClient!!.config as OkHttpConfig).webSocketFactory
    assertThat(wsFactory).isSameInstanceAs(sharedGenAiWebSocketFactory)
    assertThat(sharedGenAiWebSocketFactory.maxConcurrentSockets).isEqualTo(GEMINI_LIVE_MAX_REQUESTS)

    val wsClient = sharedGenAiWebSocketClient
    assertThat(wsClient.dispatcher).isSameInstanceAs(sharedGenAiWebSocketDispatcher)
    assertThat(wsClient.dispatcher).isNotSameInstanceAs(sharedGenAiHttpDispatcher)
    assertThat(wsClient.dispatcher.executorService)
      .isInstanceOf(NonShutdownExecutorService::class.java)
    assertThat(wsClient.dispatcher.maxRequests)
      .isEqualTo(GEMINI_LIVE_MAX_REQUESTS + GEMINI_LIVE_DISPATCHER_HEADROOM)
    assertThat(wsClient.connectionPool).isSameInstanceAs(sharedGenAiConnectionPool)
    assertThat(wsClient.connectTimeoutMillis)
      .isEqualTo(GEMINI_LIVE_CONNECT_TIMEOUT.toMillis().toInt())
    assertThat(wsClient.callTimeoutMillis)
      .isEqualTo(GEMINI_LIVE_HANDSHAKE_CALL_TIMEOUT.toMillis().toInt())
    assertThat(wsClient.readTimeoutMillis).isEqualTo(0)
    assertThat(wsClient.writeTimeoutMillis).isEqualTo(0)
    assertThat(wsClient.followRedirects).isFalse()
    assertThat(wsClient.followSslRedirects).isFalse()
  }

  @Test
  fun gemini_isolatedFromUnrelatedOkHttpClientClose() {
    val baseUrl = server.url("/").toString()
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))
    server.enqueue(MockResponse())
    server.enqueue(MockResponse())
    server.enqueue(MockResponse())
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))

    val unrelatedExecutor = createStandaloneDaemonExecutor("test-unrelated-gemini")
    val unrelated =
      HttpClient(OkHttp) { engine { config { dispatcher(Dispatcher(unrelatedExecutor)) } } }
    val control = HttpClient(OkHttp)

    try {
      runBlocking {
        val gemini1 = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-1", baseUrl = baseUrl)
        val unused1 = gemini1.generateContent(simpleRequest(), stream = false).toList()
        val geminiFirst = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).connectionIndex

        val unusedControl1 = control.get(baseUrl)
        val controlFirst = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).connectionIndex

        val unusedUnrelated = unrelated.get(baseUrl)
        val unusedReq = server.takeRequest(5, TimeUnit.SECONDS)

        unrelated.close()
        assertThat(unrelatedExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue()

        // Proves unrelated.close() actually evicted Ktor's global prototype connection pool.
        val unusedControl2 = control.get(baseUrl)
        val controlSecond = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).connectionIndex
        assertThat(controlSecond).isNotEqualTo(controlFirst)

        // A sibling Gemini instance still reuses ADK's isolated warm TCP connection.
        val gemini2 = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-2", baseUrl = baseUrl)
        val unused2 = gemini2.generateContent(simpleRequest(), stream = false).toList()
        val geminiSecond = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).connectionIndex
        assertThat(geminiSecond).isEqualTo(geminiFirst)
      }
    } finally {
      unrelated.close()
      control.close()
    }
  }

  @Test
  fun gemini_closingOneClient_doesNotDisruptSiblingGeminiInstance() {
    val baseUrl = server.url("/").toString()
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))

    val first = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-1", baseUrl = baseUrl)
    val second = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-2", baseUrl = baseUrl)

    runBlocking {
      val unusedFirst = first.generateContent(simpleRequest(), stream = false).toList()
      first.client.close()
      val secondResponses = second.generateContent(simpleRequest(), stream = false).toList()
      assertThat(secondResponses).hasSize(1)
    }

    val req1 = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    val req2 = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    assertThat(req2.connectionIndex).isEqualTo(req1.connectionIndex)
  }

  @Test
  fun gemini_callerSuppliedClient_isUsedVerbatim() {
    val baseUrl = server.url("/").toString()
    server.enqueue(jsonResponse(GENERATE_CONTENT_RESPONSE))

    Client(apiKey = "caller-key", httpOptions = HttpOptions(baseUrl = baseUrl)).use { callerClient
      ->
      val model = Gemini(callerClient, "gemini-test")
      assertThat(model.client).isSameInstanceAs(callerClient)

      runBlocking {
        val responses = model.generateContent(simpleRequest(), stream = false).toList()
        assertThat(responses).hasSize(1)
      }
    }

    val req = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    assertThat(req.headers["x-goog-api-key"]).isEqualTo("caller-key")
  }

  @Test
  fun gemini_concurrentHttpCalls_exceedOkHttpFivePerHostDefault() {
    val concurrency = 8
    val allArrived = CountDownLatch(concurrency)
    val releaseResponses = CountDownLatch(1)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          allArrived.countDown()
          val reached = allArrived.await(5, TimeUnit.SECONDS)
          releaseResponses.await(5, TimeUnit.SECONDS)
          // Return non-retryable 400 on failure so SDK retries cannot mask a 5/host cap.
          return if (reached) {
            jsonResponse(GENERATE_CONTENT_RESPONSE)
          } else {
            MockResponse(code = 400)
          }
        }
      }

    val baseUrl = server.url("/").toString()
    // Reuse a single Gemini instance so 8 private 5/host dispatchers cannot pass this test.
    val model =
      Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-concurrent", baseUrl = baseUrl)
    val results = runBlocking {
      withTimeout(10.seconds) {
        val calls =
          (1..concurrency).map {
            async(Dispatchers.IO) {
              model.generateContent(simpleRequest(), stream = false).toList()
            }
          }
        try {
          assertThat(allArrived.await(5, TimeUnit.SECONDS)).isTrue()
          assertThat(sharedGenAiHttpDispatcher.runningCallsCount()).isAtLeast(concurrency)
        } finally {
          releaseResponses.countDown()
        }
        calls.awaitAll()
      }
    }

    assertThat(server.requestCount).isEqualTo(concurrency)
    assertThat(results).hasSize(concurrency)
    results.forEach { assertThat(it).hasSize(1) }
  }

  @Test
  fun gemini_liveWebSocket_usesDedicatedDispatcherAndDoesNotStarveHttp() {
    val baseUrl = server.url("/").toString()
    val before = nonDaemonThreads()
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          if (request.headers["Upgrade"].equals("websocket", ignoreCase = true)) {
            MockResponse.Builder().webSocketUpgrade(AnswerLiveSetup).build()
          } else {
            jsonResponse(GENERATE_CONTENT_RESPONSE)
          }
      }

    val liveModel =
      Gemini.withBaseUrl(name = "gemini-live-test", apiKey = "key-live", baseUrl = baseUrl)
    val httpModel = Gemini.withBaseUrl(name = "gemini-test", apiKey = "key-http", baseUrl = baseUrl)

    runBlocking {
      val connection = liveModel.connect(LlmRequest())
      try {
        // RealWebSocket runs its reader loop on sharedGenAiWebSocketDispatcher while connected.
        assertThat(sharedGenAiWebSocketDispatcher.runningCallsCount()).isAtLeast(1)

        // Sibling HTTP calls proceed cleanly while the Live WebSocket stays open.
        val duringLive = httpModel.generateContent(simpleRequest(), stream = false).toList()
        assertThat(duringLive).hasSize(1)
      } finally {
        connection.closeSession()
      }

      // Sibling HTTP calls continue working after the Live WebSocket closes.
      val afterClose = httpModel.generateContent(simpleRequest(), stream = false).toList()
      assertThat(afterClose).hasSize(1)
    }

    val addedNonDaemon = (nonDaemonThreads() - before).map { it.name }
    assertThat(addedNonDaemon.filter { it.startsWith("OkHttp") || it.startsWith("ADK") }).isEmpty()
  }

  @Test
  fun boundedWebSocketFactory_capacityOne_failsFastOnOverflowAndRecoversAfterClose() {
    val baseUrl = server.url("/").toString()
    val upgradeRequests = AtomicInteger(0)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          upgradeRequests.incrementAndGet()
          return MockResponse.Builder().webSocketUpgrade(AnswerLiveSetup).build()
        }
      }

    val boundedFactory =
      BoundedWebSocketFactory(sharedGenAiWebSocketClient, maxConcurrentSockets = 1)
    fun newBoundedGemini(): Gemini {
      val engine = OkHttp.create {
        webSocketFactory = boundedFactory
        config { configureGenAiHttpClient(this) }
      }
      val client =
        Client(
          apiKey = "key-bounded",
          httpOptions = HttpOptions(baseUrl = baseUrl),
          clientOptions = ClientOptions(customHttpClient = engine),
        )
      return Gemini(client, "gemini-live-test")
    }

    runBlocking {
      val conn1 = newBoundedGemini().connect(LlmRequest())
      try {
        assertThat(boundedFactory.availablePermits).isEqualTo(0)
        assertThat(upgradeRequests.get()).isEqualTo(1)

        // Overflow must fail fast without queueing an upgrade behind the open socket.
        val thrown =
          withTimeout(5.seconds) {
            assertFailsWith<IOException> { newBoundedGemini().connect(LlmRequest()) }
          }
        assertThat(thrown).hasMessageThat().contains("limit (1)")
        assertThat(upgradeRequests.get()).isEqualTo(1)
        assertThat(boundedFactory.availablePermits).isEqualTo(0)
      } finally {
        conn1.closeSession()
      }

      // Wait for the close handshake callback to release the permit.
      withTimeout(5.seconds) {
        while (boundedFactory.availablePermits < 1) {
          delay(10)
        }
      }
      // No stale upgrade from the rejected attempt may fire after the slot frees up.
      assertThat(upgradeRequests.get()).isEqualTo(1)

      // A new valid connection succeeds cleanly once the previous session closes.
      val conn2 = newBoundedGemini().connect(LlmRequest())
      try {
        assertThat(upgradeRequests.get()).isEqualTo(2)
        assertThat(boundedFactory.availablePermits).isEqualTo(0)
      } finally {
        conn2.closeSession()
      }
      withTimeout(5.seconds) {
        while (boundedFactory.availablePermits < 1) {
          delay(10)
        }
      }
      assertThat(boundedFactory.availablePermits).isEqualTo(1)
    }
  }

  @Test
  fun boundedWebSocketFactory_stalledUpgradeTimesOutAndEstablishedSessionOutlivesCallTimeout() {
    val shortTimeoutWsClient =
      OkHttpClient.Builder()
        .apply {
          configureGenAiWebSocketClient(
            this,
            connectTimeout = Duration.ofMillis(250),
            handshakeCallTimeout = Duration.ofMillis(250),
          )
        }
        .build()
    val boundedFactory = BoundedWebSocketFactory(shortTimeoutWsClient, maxConcurrentSockets = 1)
    fun newGeminiForUrl(baseUrl: String): Gemini {
      val engine = OkHttp.create {
        webSocketFactory = boundedFactory
        config { configureGenAiHttpClient(this) }
      }
      val client =
        Client(
          apiKey = "key-timeout",
          httpOptions = HttpOptions(baseUrl = baseUrl),
          clientOptions = ClientOptions(customHttpClient = engine),
        )
      return Gemini(client, "gemini-live-test")
    }

    // Part 1: A stalled HTTP 101 upgrade must time out via handshakeCallTimeout and release its
    // permit rather than permanently exhausting the shared Live pool.
    ServerSocket(0).use { blackhole ->
      val accepted = CountDownLatch(1)
      val releaseBlackhole = CountDownLatch(1)
      val acceptThread =
        thread(isDaemon = true) {
          runCatching {
            blackhole.accept().use { socket ->
              val reader = socket.getInputStream().bufferedReader()
              while (reader.readLine()?.isNotEmpty() == true) {}
              accepted.countDown()
              // Stay blocked strictly past the 5-second test timeout so only handshakeCallTimeout
              // can fail the upgrade.
              releaseBlackhole.await(15, TimeUnit.SECONDS)
            }
          }
        }
      try {
        runBlocking {
          withTimeout(5.seconds) {
            assertFailsWith<IOException> {
              newGeminiForUrl("http://localhost:${blackhole.localPort}/").connect(LlmRequest())
            }
          }
          assertThat(accepted.await(5, TimeUnit.SECONDS)).isTrue()
          withTimeout(5.seconds) {
            while (boundedFactory.availablePermits < 1) {
              delay(10)
            }
          }
          assertThat(boundedFactory.availablePermits).isEqualTo(1)
        }
      } finally {
        releaseBlackhole.countDown()
        acceptThread.join(2_000)
      }
    }

    // Part 2: Once upgraded to HTTP 101, OkHttp clears callTimeout (timeoutEarlyExit), so an
    // established Live session stays open well past a 1-second handshakeCallTimeout. Give the
    // loopback handshake a full 1s budget so loaded CI hosts never flake on upgrade.
    val part2WsClient =
      OkHttpClient.Builder()
        .apply {
          configureGenAiWebSocketClient(
            this,
            connectTimeout = Duration.ofSeconds(1),
            handshakeCallTimeout = Duration.ofSeconds(1),
          )
        }
        .build()
    val part2Factory = BoundedWebSocketFactory(part2WsClient, maxConcurrentSockets = 1)
    val receivedMessages = CountDownLatch(1)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          MockResponse.Builder()
            .webSocketUpgrade(
              object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                  if ("\"setup\"" in text) {
                    webSocket.send("""{"setupComplete":{}}""")
                  } else {
                    receivedMessages.countDown()
                  }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                  webSocket.close(code, null)
                }
              }
            )
            .build()
      }

    runBlocking {
      val engine = OkHttp.create {
        webSocketFactory = part2Factory
        config { configureGenAiHttpClient(this) }
      }
      val client =
        Client(
          apiKey = "key-timeout-part2",
          httpOptions = HttpOptions(baseUrl = server.url("/").toString()),
          clientOptions = ClientOptions(customHttpClient = engine),
        )
      val connection = Gemini(client, "gemini-live-test").connect(LlmRequest())
      try {
        // Hold idle longer than handshakeCallTimeout (1s), then send a frame.
        delay(1_300)
        connection.sendContent(userMessage("still alive"))
        assertThat(receivedMessages.await(5, TimeUnit.SECONDS)).isTrue()
      } finally {
        connection.closeSession()
      }
      withTimeout(5.seconds) {
        while (part2Factory.availablePermits < 1) {
          delay(10)
        }
      }
      assertThat(part2Factory.availablePermits).isEqualTo(1)
    }
  }

  @Test
  fun boundedWebSocketFactory_callbackError_releasesPermitWithoutLeaking() {
    // Mimics OkHttp RealWebSocket.loopReader invoking listener callbacks asynchronously after
    // newWebSocket() has returned, catching only Exception (not Error) and exiting without calling
    // onFailure/onClosed when a listener throws a fatal Error.
    var capturedListener: WebSocketListener? = null
    var capturedSocket: WebSocket? = null
    val fakeDelegate = WebSocket.Factory { request, listener ->
      capturedListener = listener
      object : WebSocket {
          override fun request(): Request = request

          override fun queueSize(): Long = 0L

          override fun send(text: String): Boolean = false

          override fun send(bytes: ByteString): Boolean = false

          override fun close(code: Int, reason: String?): Boolean = false

          override fun cancel() {}
        }
        .also { capturedSocket = it }
    }
    val factory = BoundedWebSocketFactory(fakeDelegate, maxConcurrentSockets = 1)
    val request = Request.Builder().url("http://localhost/").build()
    val response =
      Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(101)
        .message("Switching Protocols")
        .build()

    val unusedSocket =
      factory.newWebSocket(
        request,
        object : WebSocketListener() {
          override fun onOpen(webSocket: WebSocket, response: Response) {
            throw AssertionError("fatal callback error")
          }
        },
      )
    assertThat(factory.availablePermits).isEqualTo(0)

    // Invoke onOpen after newWebSocket() returns, outside newWebSocket's own try/catch.
    assertFailsWith<AssertionError> {
      checkNotNull(capturedListener).onOpen(checkNotNull(capturedSocket), response)
    }
    assertThat(factory.availablePermits).isEqualTo(1)
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun vertexServices_defaultAndBuilder_wireSharedHttpClients() {
    val creds = fakeCredentials("token-shared")

    val sessionCtor = VertexAiSessionService("p", "us-central1", "123", credentials = creds)
    val sessionBuilder =
      VertexAiSessionService.builder()
        .project("p")
        .location("us-central1")
        .reasoningEngineId("123")
        .credentials(creds)
        .build()

    val memoryBankCtor = VertexAiMemoryBankService("p", "us-central1", "123", credentials = creds)
    val memoryBankBuilder =
      VertexAiMemoryBankService.builder()
        .project("p")
        .location("us-central1")
        .agentEngineId("123")
        .credentials(creds)
        .build()

    val ragCtor = VertexAiRagMemoryService("p", "us-central1", "corpus-1", credentials = creds)
    val ragBuilder =
      VertexAiRagMemoryService.builder()
        .project("p")
        .location("us-central1")
        .ragCorpus("corpus-1")
        .credentials(creds)
        .build()

    val customClient = GoogleApiClient.defaultHttpClient()
    val ragCustom =
      VertexAiRagMemoryService(
        "p",
        "us-central1",
        "corpus-1",
        credentials = creds,
        httpClient = customClient,
      )

    try {
      assertThat(extractServiceHttpClient(sessionCtor))
        .isSameInstanceAs(GoogleApiClient.sharedHttpClient)
      assertThat(extractServiceHttpClient(sessionBuilder))
        .isSameInstanceAs(GoogleApiClient.sharedHttpClient)
      assertThat(extractServiceHttpClient(memoryBankCtor))
        .isSameInstanceAs(GoogleApiClient.sharedHttpClient)
      assertThat(extractServiceHttpClient(memoryBankBuilder))
        .isSameInstanceAs(GoogleApiClient.sharedHttpClient)

      // Default RAG routes reads onto sharedRagReadHttpClient and uploads onto
      // sharedUploadHttpClient.
      assertThat(extractServiceHttpClient(ragCtor))
        .isSameInstanceAs(GoogleApiClient.sharedRagReadHttpClient)
      assertThat(extractRagUploadHttpClient(ragCtor))
        .isSameInstanceAs(GoogleApiClient.sharedUploadHttpClient)
      assertThat(extractServiceHttpClient(ragBuilder))
        .isSameInstanceAs(GoogleApiClient.sharedRagReadHttpClient)
      assertThat(extractRagUploadHttpClient(ragBuilder))
        .isSameInstanceAs(GoogleApiClient.sharedUploadHttpClient)

      // Caller-supplied HttpClient is honored for both reads and uploads.
      assertThat(extractServiceHttpClient(ragCustom)).isSameInstanceAs(customClient)
      assertThat(extractRagUploadHttpClient(ragCustom)).isSameInstanceAs(customClient)

      // Verify VertexAiExampleStore's default factory wires GoogleApiClient.sharedHttpClient.
      assertThat(extractApiClientHttpClient(VertexAiExampleStore.defaultApiClient(creds)))
        .isSameInstanceAs(GoogleApiClient.sharedHttpClient)
    } finally {
      customClient.close()
    }
  }

  @Test
  fun vertexRagClient_routesReadsToRagReadDispatcherAndUploadsToUploadDispatcher() {
    val uploadArrived = CountDownLatch(1)
    val releaseUpload = CountDownLatch(1)
    val searchArrived = CountDownLatch(1)
    val releaseSearch = CountDownLatch(1)
    server.dispatcher =
      object : MockWebServerDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          if (request.target.startsWith("/upload/")) {
            uploadArrived.countDown()
            releaseUpload.await(5, TimeUnit.SECONDS)
            return jsonResponse("{}")
          }
          searchArrived.countDown()
          releaseSearch.await(5, TimeUnit.SECONDS)
          return jsonResponse("""{"contexts":{"contexts":[]}}""")
        }
      }

    val creds = fakeCredentials("token-rag-split")
    val ragClient =
      VertexAiRagClient(
        apiClient = GoogleApiClient(GoogleApiClient.sharedRagReadHttpClient, creds),
        project = "p",
        location = "us-central1",
        baseUrlOverride = server.url("/").toString(),
        uploadApiClient = GoogleApiClient(GoogleApiClient.sharedUploadHttpClient, creds),
      )
    val ragService =
      VertexAiRagMemoryService(
        client = ragClient,
        corpusName = "projects/p/locations/us-central1/ragCorpora/c",
        similarityTopK = 3,
        vectorDistanceThreshold = 10.0,
      )

    val searchMemories = runBlocking {
      val uploadJob =
        async(Dispatchers.IO) {
          ragService.addSessionToMemory(
            Session(
              key = SessionKey("app", "user", "s1"),
              events = mutableListOf(Event(author = "user", content = userMessage("hello"))),
            )
          )
        }
      val searchJob = async(Dispatchers.IO) { ragService.searchMemory("app", "user", "hello") }
      try {
        assertThat(uploadArrived.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(searchArrived.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(GoogleApiClient.sharedUploadDispatcher.runningCallsCount()).isAtLeast(1)
        assertThat(GoogleApiClient.sharedRagReadDispatcher.runningCallsCount()).isAtLeast(1)
        assertThat(GoogleApiClient.sharedDispatcher.runningCallsCount()).isEqualTo(0)
      } finally {
        releaseSearch.countDown()
        releaseUpload.countDown()
        val unusedSearch = runCatching { searchJob.await() }
        val unusedUpload = runCatching { uploadJob.await() }
      }
      uploadJob.await()
      searchJob.await().memories
    }
    assertThat(searchMemories).isEmpty()
  }

  @Test
  fun vertexServices_interleavedMultiTenantHeaders_reuseSharedPoolWithoutCrossContamination() {
    val baseUrl = server.url("/").toString()
    server.enqueue(jsonResponse("{}"))
    server.enqueue(jsonResponse("{}"))
    server.enqueue(jsonResponse("{}"))
    server.enqueue(jsonResponse("""{"contexts":{"contexts":[]}}"""))

    val tenantA =
      GoogleApiClient(
        httpClient = GoogleApiClient.sharedHttpClient,
        credentials = fakeCredentials("token-A", quotaProject = "quota-A"),
      )
    val tenantB =
      GoogleApiClient(
        httpClient = GoogleApiClient.sharedHttpClient,
        credentials = fakeCredentials("token-B", quotaProject = "quota-B"),
      )
    val exampleStore =
      VertexAiExampleStore(
        searchUrl = server.url("/example-search").toString(),
        apiClient =
          GoogleApiClient(
            httpClient = GoogleApiClient.sharedHttpClient,
            credentials = fakeCredentials("token-example", quotaProject = null),
          ),
      )
    val ragClient =
      VertexAiRagClient(
        apiClient =
          GoogleApiClient(
            httpClient = GoogleApiClient.sharedRagReadHttpClient,
            credentials = fakeCredentials("token-rag", quotaProject = "quota-rag"),
          ),
        project = "p",
        location = "us-central1",
        baseUrlOverride = baseUrl,
        uploadApiClient =
          GoogleApiClient(
            httpClient = GoogleApiClient.sharedUploadHttpClient,
            credentials = fakeCredentials("token-rag", quotaProject = "quota-rag"),
          ),
      )

    runBlocking {
      val unusedA = tenantA.execute {
        method = HttpMethod.Get
        url(server.url("/tenant-a").toString())
      }
      val unusedB = tenantB.execute {
        method = HttpMethod.Get
        url(server.url("/tenant-b").toString())
      }
      val unusedExamples = exampleStore.getExamples("hello")
      val unusedRag =
        ragClient
          .retrieveContexts(
            RetrieveContextsRequestDto(
              vertexRagStore =
                VertexRagStoreDto(
                  ragResources =
                    listOf(RagResourceDto("projects/p/locations/us-central1/ragCorpora/c")),
                  vectorDistanceThreshold = 10.0,
                ),
              query = RagQueryDto(text = "q", similarityTopK = 3),
            )
          )
          .getOrThrow()
    }

    val reqA = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    val reqB = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    val reqExample = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    val reqRag = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))

    // All Vertex services reuse the exact same shared ConnectionPool.
    assertThat(reqB.connectionIndex).isEqualTo(reqA.connectionIndex)
    assertThat(reqExample.connectionIndex).isEqualTo(reqA.connectionIndex)
    assertThat(reqRag.connectionIndex).isEqualTo(reqA.connectionIndex)

    assertThat(reqA.headers["Authorization"]).isEqualTo("Bearer token-A")
    assertThat(reqA.headers["x-goog-user-project"]).isEqualTo("quota-A")

    assertThat(reqB.headers["Authorization"]).isEqualTo("Bearer token-B")
    assertThat(reqB.headers["x-goog-user-project"]).isEqualTo("quota-B")

    assertThat(reqExample.headers["Authorization"]).isEqualTo("Bearer token-example")
    assertThat(reqExample.headers["x-goog-user-project"]).isNull()

    assertThat(reqRag.headers["Authorization"]).isEqualTo("Bearer token-rag")
    assertThat(reqRag.headers["x-goog-user-project"]).isEqualTo("quota-rag")
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun vertexSessionService_completableFutureClose_doesNotDisruptSiblingBufferedSessionService() {
    val sessionsClient =
      VertexAiSessionsClient(
        apiClient = GoogleApiClient(GoogleApiClient.sharedHttpClient, fakeCredentials("token-s")),
        baseUrlOverride = server.url("/").toString(),
      )
    val vertex = VertexAiSessionService(sessionsClient, "p", "us-central1", "123")
    assertThat(vertex).isNotInstanceOf(AutoCloseable::class.java)

    val futureWrapper = CompletableFutureSessionService.of(vertex)
    val buffered = BufferedSessionService(vertex, Dispatchers.IO)

    try {
      futureWrapper.close()
      assertThat(GoogleApiClient.sharedHttpClient.isActive).isTrue()

      server.enqueue(
        jsonResponse(
          """{"name":"projects/p/locations/us-central1/reasoningEngines/123/sessions/s1","userId":"u1"}"""
        )
      )
      server.enqueue(jsonResponse("""{"sessionEvents":[]}"""))

      val session = runBlocking { buffered.getSession(SessionKey("app", "u1", "s1")) }
      assertThat(session).isNotNull()
      assertThat(session!!.key.id).isEqualTo("s1")
    } finally {
      buffered.close()
    }
  }

  @Test
  fun vertexServices_invalidConstructorArgs_leaveSharedAndCallerClientsActive() {
    val creds = fakeCredentials("token-invalid")
    val callerClient = GoogleApiClient.defaultHttpClient()
    try {
      assertFailsWith<IllegalArgumentException> {
        VertexAiSessionService("p", "us-central1", "not-numeric", credentials = creds)
      }
      assertFailsWith<IllegalArgumentException> {
        VertexAiSessionService(
          "p",
          "us-central1",
          "not-numeric",
          credentials = creds,
          httpClient = callerClient,
        )
      }
      assertFailsWith<IllegalArgumentException> {
        VertexAiMemoryBankService("p", "us-central1", "not-numeric", credentials = creds)
      }
      assertFailsWith<IllegalArgumentException> {
        VertexAiMemoryBankService(
          "p",
          "us-central1",
          "not-numeric",
          credentials = creds,
          httpClient = callerClient,
        )
      }
      assertFailsWith<IllegalArgumentException> {
        VertexAiRagMemoryService(
          "p",
          "us-central1",
          "projects/p/locations/us-central1/ragCorpora/c",
          credentials = creds,
        )
      }
      assertFailsWith<IllegalArgumentException> {
        VertexAiRagMemoryService(
          "p",
          "us-central1",
          "projects/p/locations/us-central1/ragCorpora/c",
          credentials = creds,
          httpClient = callerClient,
        )
      }

      assertThat(GoogleApiClient.sharedHttpClient.isActive).isTrue()
      assertThat(GoogleApiClient.sharedRagReadHttpClient.isActive).isTrue()
      assertThat(GoogleApiClient.sharedUploadHttpClient.isActive).isTrue()
      assertThat(callerClient.isActive).isTrue()
    } finally {
      callerClient.close()
    }
  }

  private fun extractServiceHttpClient(service: Any): HttpClient {
    val restClient = getField(service, "client")
    val apiClient = getField(restClient, "apiClient") as GoogleApiClient
    return extractApiClientHttpClient(apiClient)
  }

  private fun extractRagUploadHttpClient(service: VertexAiRagMemoryService): HttpClient {
    val restClient = getField(service, "client")
    val uploadApiClient = getField(restClient, "uploadApiClient") as GoogleApiClient
    return extractApiClientHttpClient(uploadApiClient)
  }

  private fun extractApiClientHttpClient(apiClient: GoogleApiClient): HttpClient =
    getField(apiClient, "httpClient") as HttpClient

  private fun getField(target: Any, name: String): Any =
    target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

  private object AnswerLiveSetup : WebSocketListener() {
    override fun onMessage(webSocket: WebSocket, text: String) {
      webSocket.send("""{"setupComplete":{}}""")
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
      webSocket.close(code, null)
    }
  }

  private companion object {
    const val GENERATE_CONTENT_RESPONSE =
      """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""

    fun simpleRequest(): LlmRequest =
      LlmRequest(contents = listOf(userMessage("Hello")), config = GenerateContentConfig())

    fun jsonResponse(body: String): MockResponse =
      MockResponse(headers = Headers.headersOf("Content-Type", "application/json"), body = body)

    fun fakeCredentials(token: String, quotaProject: String? = null): GoogleCredentials {
      val expiry = Date(Instant.now().plus(1, ChronoUnit.DAYS).toEpochMilli())
      return GoogleCredentials.newBuilder()
        .setAccessToken(AccessToken(token, expiry))
        .apply { quotaProject?.let(::setQuotaProjectId) }
        .build()
    }

    fun fakeVertexCredentials(): VertexCredentials =
      VertexCredentials(
        project = "test-project",
        location = "us-central1",
        credentials = fakeCredentials("fake-vertex-token"),
      )

    fun nonDaemonThreads(): Set<Thread> =
      Thread.getAllStackTraces().keys.filter { it.isAlive && !it.isDaemon }.toSet()
  }
}
