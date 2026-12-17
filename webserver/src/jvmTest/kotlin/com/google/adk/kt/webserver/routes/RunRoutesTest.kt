/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.webserver.routes

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.adkApiModule
import com.google.common.truth.Truth.assertThat
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.netty.Netty
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Serves the run routes from Netty instead of the test engine. Netty handles each call on a single
 * event-loop thread that a blocking tool would hold.
 */
@RunWith(JUnit4::class)
class RunRoutesTest {
  private val bothArrived = CountDownLatch(2)
  private val metTheOtherCall = CopyOnWriteArrayList<Boolean>()
  private val toolReadFailures = CopyOnWriteArrayList<String>()
  private val model = TwoParallelCallsModel()
  private val sessions = ScriptedSessionService()
  private lateinit var server: EmbeddedServer<*, *>
  private var port = 0

  @Before
  fun startAppServer() {
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(WaitForOtherCallTool()))
    startServer(AdkServerConfig.inMemory(App(appName = APP_NAME, rootAgent = agent)))
  }

  /** Serves [config] with [sessions] as its session store. */
  private fun startServer(config: AdkServerConfig) {
    server =
      embeddedServer(Netty, port = EPHEMERAL_PORT, host = LOOPBACK) {
        adkApiModule(config.copy(sessionService = sessions))
      }
    server.start(wait = false)
    port = runBlocking { server.engine.resolvedConnectors().first().port }
  }

  @After
  fun stopServer() {
    server.stop(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS)
  }

  @Test
  fun run_parallelBlockingToolCalls_runConcurrently() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response = send(post("/run", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(metTheOtherCall).containsExactly(true, true)
  }

  @Test
  fun runSse_parallelBlockingToolCalls_runConcurrently() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response = send(post("/run_sse", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(metTheOtherCall).containsExactly(true, true)
  }

  @Test
  fun run_unknownSession_answersNotFoundWithoutCallingTheModel() {
    val response = send(post("/run", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(404)
    assertThat(response.body()).isEqualTo("Session not found")
    assertThat(model.calls.get()).isEqualTo(0)
    assertThat(send(get(SESSION_PATH)).statusCode()).isEqualTo(404)
  }

  @Test
  fun runSse_unknownSession_answersNotFoundWithoutCallingTheModel() {
    val response = send(post("/run_sse", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(404)
    assertThat(response.body()).isEqualTo("Session not found")
    assertThat(model.calls.get()).isEqualTo(0)
    assertThat(send(get(SESSION_PATH)).statusCode()).isEqualTo(404)
  }

  @Test
  fun run_existingSession_readsItOnce() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)
    sessions.reads.set(0)

    val response = send(post("/run", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(sessions.reads.get()).isEqualTo(1)
  }

  @Test
  fun run_sharedStateDelta_refusedWithoutCallingTheModel() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response = send(post("/run", runBody(delta = """{"app:x":"v"}""")))

    assertThat(response.statusCode()).isEqualTo(400)
    assertThat(model.calls.get()).isEqualTo(0)
  }

  @Test
  fun runSse_sharedStateDelta_refusedWithoutCallingTheModel() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response = send(post("/run_sse", runBody(delta = """{"user:x":"v"}""")))

    assertThat(response.statusCode()).isEqualTo(400)
    assertThat(model.calls.get()).isEqualTo(0)
  }

  @Test
  fun run_sharedKeyEchoedUnchanged_isDroppedAndTheRunProceeds() {
    // The dev UI "Update state" flow sends back the state it read, shared keys included.
    runBlocking {
      val unused = sessions.createSession(SessionKey(APP_NAME, "u", "s"), mapOf("app:x" to "v"))
    }

    val response = send(post("/run", runBody(delta = """{"app:x":"v"}""")))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(model.calls.get()).isEqualTo(2)
  }

  @Test
  fun run_echoedRemovalOfAnAbsentSharedKey_isDroppedAndTheRunProceeds() {
    // The dev UI echoes a removed key as the sentinel; it is already gone, so the run proceeds.
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response =
      send(post("/run", runBody(delta = """{"app:gone": {"__ADK_SENTINEL_REMOVED__": true}}""")))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(model.calls.get()).isEqualTo(2)
  }

  @Test
  fun runRoutes_nullStateDeltaValue_removesTheKey() {
    val key = SessionKey(APP_NAME, "u", "s")
    for (path in listOf("/run", "/run_sse")) {
      runBlocking {
        val unused = sessions.createSession(key, mapOf("k" to "v"))
      }

      val response = send(post(path, runBody(delta = """{"k": null}""")))

      assertThat(response.statusCode()).isEqualTo(200)
      assertThat(runBlocking { sessions.getSession(key)?.state }).doesNotContainKey("k")
      runBlocking { sessions.deleteSession(key) }
    }
  }

  @Test
  fun updateSession_nullValue_removesTheKeyWithoutCallingTheModel() {
    val key = SessionKey(APP_NAME, "u", "s")
    runBlocking {
      val unused = sessions.createSession(key, mapOf("k" to "v"))
    }

    val response = send(patch(SESSION_PATH, """{"stateDelta": {"k": null, "j": "w"}}"""))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(runBlocking { sessions.getSession(key)?.state }).containsExactly("j", "w")
    assertThat(model.calls.get()).isEqualTo(0)
  }

  @Test
  fun createSession_sharedKeys_areDropped() {
    val created =
      send(
        post("/apps/$APP_NAME/users/u/sessions/sc", """{"state":{"app:theme":"dark","own":"a"}}""")
      )
    assertThat(created.statusCode()).isEqualTo(200)

    val fetched = send(get("/apps/$APP_NAME/users/u/sessions/sc"))

    assertThat(fetched.body()).contains("\"own\":\"a\"")
    assertThat(fetched.body()).doesNotContain("app:theme")
  }

  @Test
  fun runSse_storeFailsOnTheRunnersRead_streamsAFixedErrorAndLogsOnlyTheType() {
    sessions.failReads = true

    val (response, logs) = capturingLogs { send(post("/run_sse", RUN_BODY_WITHOUT_SESSION)) }

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).isEqualTo("data: {\"error\":\"Session could not be loaded\"}\n\n")
    assertThat(model.calls.get()).isEqualTo(0)
    assertThat(logs).contains(StoreFailure::class.simpleName)
    assertThat(logs).doesNotContain(STORE_DETAILS)
  }

  @Test
  fun runSse_sessionDeletedAfterTheCheck_failsInTheStreamWithoutRecreatingIt() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)
    sessions.deleteAfterEventlessRead = true

    val response = send(post("/run_sse", RUN_BODY))
    sessions.deleteAfterEventlessRead = false

    // Run failures are reported as SSE frames, so the stream opens with the error frame.
    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body())
      .isEqualTo("data: {\"error\":\"SessionNotFoundException: Session not found\"}\n\n")
    assertThat(model.calls.get()).isEqualTo(0)
    assertThat(send(get(SESSION_PATH)).statusCode()).isEqualTo(404)
  }

  @Test
  fun run_toolsOwnSessionReadFails_toolSeesTheStoresException() {
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)
    sessions.unreadableSessionId = OTHER_SESSION_ID

    val response = send(post("/run", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(200)
    val storeFailure = StoreFailure::class.simpleName
    assertThat(toolReadFailures).containsExactly(storeFailure, storeFailure)
  }

  @Test
  fun run_withoutSessionId_runsInNewSession() {
    val response = send(post("/run", RUN_BODY_WITHOUT_SESSION))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(model.calls.get()).isEqualTo(2)
  }

  @Test
  fun runSse_withoutSessionId_runsInNewSession() {
    val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(model.calls.get()).isEqualTo(2)
  }

  @Test
  fun run_sessionStoreFails_answersFixedErrorWithoutCallingTheModel() {
    assertSessionStoreFailureAnswersFixedError("/run")
  }

  @Test
  fun runSse_sessionStoreFails_answersFixedErrorWithoutCallingTheModel() {
    assertSessionStoreFailureAnswersFixedError("/run_sse")
  }

  @Test
  fun runSse_slowEventsPastWriteTimeout_streamsIncrementally() {
    val allowSecondEvent = CompletableDeferred<Unit>()
    val slowAgent = scriptedAgent { context ->
      delay(PAST_WRITE_TIMEOUT_MILLIS)
      emit(textEvent(context, "first"))
      allowSecondEvent.await()
      delay(PAST_WRITE_TIMEOUT_MILLIS)
      emit(textEvent(context, "second"))
    }

    withServer(slowAgent) { serverPort ->
      val response =
        httpClient.send(
          post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort),
          HttpResponse.BodyHandlers.ofInputStream(),
        )

      assertThat(response.statusCode()).isEqualTo(200)
      assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("text/event-stream")
      response.body().use { stream ->
        val firstFrame = readSseFrame(stream)
        assertThat(firstFrame).isNotNull()
        assertThat(firstFrame).startsWith("data: {")
        assertThat(firstFrame).doesNotContain("\r")
        assertThat(firstFrame).contains("first")

        // Only unblock the second event after the first frame has already arrived on the wire.
        allowSecondEvent.complete(Unit)

        val secondFrame = readSseFrame(stream)
        assertThat(secondFrame).isNotNull()
        assertThat(secondFrame).startsWith("data: {")
        assertThat(secondFrame).doesNotContain("\r")
        assertThat(secondFrame).contains("second")
        assertThat(readSseFrame(stream)).isNull()
      }
    }
  }

  @Test
  fun runSse_errorAfterWriteTimeout_streamsErrorFrame() {
    val failingAgent = scriptedAgent {
      delay(PAST_WRITE_TIMEOUT_MILLIS)
      throw IllegalStateException("slow failure")
    }

    withServer(failingAgent) { serverPort ->
      val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort))

      assertThat(response.statusCode()).isEqualTo(200)
      assertThat(response.body())
        .isEqualTo("data: {\"error\":\"IllegalStateException: slow failure\"}\n\n")
    }
  }

  @Test
  fun runSse_errorAfterFirstEvent_streamsEventThenErrorFrame() {
    val failingMidStreamAgent = scriptedAgent { context ->
      emit(textEvent(context, "first"))
      delay(PAST_WRITE_TIMEOUT_MILLIS)
      throw IllegalStateException("mid-stream failure")
    }

    withServer(failingMidStreamAgent) { serverPort ->
      val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort))

      assertThat(response.statusCode()).isEqualTo(200)
      val frames = response.body().split("\n\n").filter { it.isNotEmpty() }
      assertThat(frames).hasSize(2)
      assertThat(frames[0]).startsWith("data: {")
      assertThat(frames[0]).contains("first")
      assertThat(frames[1])
        .isEqualTo("data: {\"error\":\"IllegalStateException: mid-stream failure\"}")
    }
  }

  @Test
  fun runSse_emptyRunAfterWriteTimeout_returnsOkWithEmptyBody() {
    val emptyAgent = scriptedAgent { delay(PAST_WRITE_TIMEOUT_MILLIS) }

    withServer(emptyAgent) { serverPort ->
      val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort))

      assertThat(response.statusCode()).isEqualTo(200)
      assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("text/event-stream")
      assertThat(response.body()).isEmpty()
    }
  }

  @Test
  fun runSse_clientDisconnectsMidStream_cancelsRun() {
    val runCancelled = CountDownLatch(1)
    val streamingAgent = scriptedAgent { context ->
      try {
        var index = 0
        while (true) {
          emit(textEvent(context, "chunk-${index++}"))
          delay(50)
        }
      } catch (e: CancellationException) {
        runCancelled.countDown()
        throw e
      }
    }

    withServer(streamingAgent) { serverPort ->
      Socket(LOOPBACK, serverPort).use { socket ->
        socket.soTimeout = WAIT_MILLIS.toInt()
        socket.setSoLinger(true, 0)
        sendRawRunSsePost(socket, serverPort)

        val reader = socket.getInputStream().bufferedReader(UTF_8)
        var sawFirstChunk = false
        while (!sawFirstChunk) {
          val line = reader.readLine() ?: break
          if ("chunk-0" in line) sawFirstChunk = true
        }
        assertThat(sawFirstChunk).isTrue()
      }

      assertThat(runCancelled.await(WAIT_MILLIS, MILLISECONDS)).isTrue()
    }
  }

  @Test
  fun runSse_clientDisconnectsBeforeFirstEvent_cancelsRun() {
    val runStarted = CountDownLatch(1)
    val runCancelled = CountDownLatch(1)
    val waitingAgent = scriptedAgent {
      runStarted.countDown()
      try {
        awaitCancellation()
      } catch (e: CancellationException) {
        runCancelled.countDown()
        throw e
      }
    }

    withServer(waitingAgent) { serverPort ->
      Socket(LOOPBACK, serverPort).use { socket ->
        socket.setSoLinger(true, 0)
        sendRawRunSsePost(socket, serverPort)
        assertThat(runStarted.await(WAIT_MILLIS, MILLISECONDS)).isTrue()
      }

      assertThat(runCancelled.await(WAIT_MILLIS, MILLISECONDS)).isTrue()
    }
  }

  @Test
  fun runSse_appWideHttpRequestLifecycle_doesNotFailStartup() {
    val agent = scriptedAgent { context -> emit(textEvent(context, "ok")) }

    withServer(
      agent,
      configureApp = { install(HttpRequestLifecycle) { cancelCallOnClose = true } },
    ) { serverPort ->
      val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort))

      assertThat(response.statusCode()).isEqualTo(200)
      assertThat(response.body()).contains("ok")
    }
  }

  @Test
  fun runSse_responseSendFailsBeforeWriterRuns_cancelsProducer() {
    val runCancelled = CountDownLatch(1)
    val failedOnce = AtomicBoolean(false)
    val waitingAfterFirstEventAgent = scriptedAgent { context ->
      try {
        emit(textEvent(context, "first"))
        awaitCancellation()
      } catch (e: CancellationException) {
        runCancelled.countDown()
        throw e
      }
    }

    withServer(
      waitingAfterFirstEventAgent,
      configureApp = {
        sendPipeline.intercept(ApplicationSendPipeline.Before) {
          if (context.request.path() == "/run_sse" && failedOnce.compareAndSet(false, true)) {
            throw IllegalStateException("send failed")
          }
        }
      },
    ) { serverPort ->
      val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort))

      assertThat(response.statusCode()).isEqualTo(500)
      assertThat(runCancelled.await(WAIT_MILLIS, MILLISECONDS)).isTrue()
    }
  }

  private fun sendRawRunSsePost(socket: Socket, serverPort: Int) {
    val bodyBytes = RUN_BODY_WITHOUT_SESSION.toByteArray(UTF_8)
    val request =
      "POST /run_sse HTTP/1.1\r\n" +
        "Host: $LOOPBACK:$serverPort\r\n" +
        "Content-Type: application/json\r\n" +
        "Content-Length: ${bodyBytes.size}\r\n" +
        "Connection: close\r\n" +
        "\r\n"
    val out = socket.getOutputStream()
    out.write(request.toByteArray(UTF_8))
    out.write(bodyBytes)
    out.flush()
  }

  @Test
  fun runSse_pipelineCoroutineContext_propagatesToAgent() {
    val observedName = AtomicReference<String?>(null)
    val contextAgent = scriptedAgent { context ->
      observedName.set(currentCoroutineContext()[CoroutineName]?.name)
      emit(textEvent(context, "ok"))
    }

    withServer(
      contextAgent,
      configureApp = {
        intercept(ApplicationCallPipeline.Plugins) {
          withContext(CoroutineName("caller-plugin-context")) { proceed() }
        }
      },
    ) { serverPort ->
      val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION, serverPort))

      assertThat(response.statusCode()).isEqualTo(200)
      assertThat(observedName.get()).isEqualTo("caller-plugin-context")
    }
  }

  /** Serves [agent] on Netty with a short write timeout so timeout regressions fail fast. */
  private fun withServer(
    agent: BaseAgent,
    configureApp: Application.() -> Unit = {},
    block: (Int) -> Unit,
  ) {
    val customServer =
      embeddedServer(
        Netty,
        configure = {
          connector {
            port = EPHEMERAL_PORT
            host = LOOPBACK
          }
          responseWriteTimeoutSeconds = WRITE_TIMEOUT_SECONDS
        },
      ) {
        configureApp()
        adkApiModule(AdkServerConfig.inMemory(App(appName = APP_NAME, rootAgent = agent)))
      }
    customServer.start(wait = false)
    try {
      val customPort = runBlocking { customServer.engine.resolvedConnectors().first().port }
      block(customPort)
    } finally {
      customServer.stop(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS)
    }
  }

  private fun scriptedAgent(
    run: suspend FlowCollector<Event>.(InvocationContext) -> Unit
  ): BaseAgent =
    object : BaseAgent(name = "agent", description = "Scripted test agent") {
      override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow { run(context) }
    }

  private fun textEvent(context: InvocationContext, text: String): Event =
    Event(
      invocationId = context.invocationId,
      author = "agent",
      content = Content(role = Role.MODEL, parts = listOf(Part(text = text))),
      turnComplete = true,
    )

  /** Reads one `\n\n`-terminated SSE frame verbatim, or null at EOF before any bytes arrive. */
  private fun readSseFrame(stream: InputStream): String? {
    val buffer = ByteArrayOutputStream()
    var prev = -1
    while (true) {
      val b = stream.read()
      if (b == -1) return if (buffer.size() == 0) null else buffer.toString(UTF_8)
      buffer.write(b)
      if (prev == '\n'.code && b == '\n'.code) return buffer.toString(UTF_8)
      prev = b
    }
  }

  private fun assertSessionStoreFailureAnswersFixedError(path: String) {
    sessions.failReads = true

    val (response, logs) = capturingLogs { send(post(path, RUN_BODY)) }

    assertThat(response.statusCode()).isEqualTo(500)
    assertThat(response.body()).isEqualTo("Session could not be loaded")
    assertThat(model.calls.get()).isEqualTo(0)
    assertThat(logs).contains(StoreFailure::class.simpleName)
    assertThat(logs).doesNotContain(STORE_DETAILS)
  }

  /**
   * Runs [block] and returns its result with what was logged meanwhile, under either binding: Blaze
   * logs through `java.util.logging`, Gradle through slf4j-simple to stderr.
   */
  private fun <T> capturingLogs(block: () -> T): Pair<T, String> {
    val logs = StringBuffer()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord) {
          logs.append(SimpleFormatter().formatMessage(record))
          record.thrown?.let { logs.append(' ').append(it) }
          logs.append('\n')
        }

        override fun flush() {}

        override fun close() {}
      }
    val stderr = ByteArrayOutputStream()
    val originalStderr = System.err
    val rootLogger = Logger.getLogger("")
    rootLogger.addHandler(handler)
    System.setErr(PrintStream(stderr, true))
    val result =
      try {
        block()
      } finally {
        System.setErr(originalStderr)
        rootLogger.removeHandler(handler)
      }
    return result to "$logs$stderr"
  }

  private fun post(path: String, body: String?, targetPort: Int = port): HttpRequest =
    HttpRequest.newBuilder(URI("http://$LOOPBACK:$targetPort$path"))
      .header("Content-Type", "application/json")
      .POST(body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
      .build()

  private fun get(path: String): HttpRequest =
    HttpRequest.newBuilder(URI("http://$LOOPBACK:$port$path")).GET().build()

  private fun patch(path: String, body: String): HttpRequest =
    HttpRequest.newBuilder(URI("http://$LOOPBACK:$port$path"))
      .header("Content-Type", "application/json")
      .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
      .build()

  private fun send(request: HttpRequest): HttpResponse<String> =
    httpClient.send(request, HttpResponse.BodyHandlers.ofString())

  /** A run of session `s` carrying [delta] as its `stateDelta`. */
  private fun runBody(delta: String): String =
    """{"appName":"$APP_NAME","userId":"u","sessionId":"s","newMessage":{"role":"user","parts":[{"text":"go"}]},"stateDelta":$delta}"""

  /**
   * Keeps sessions in memory and counts reads in [reads]. Once [failReads] is set, every read
   * fails, and reads of [unreadableSessionId] always do; once [deleteAfterEventlessRead] is set, a
   * read that loads no events deletes the session after returning it, as a concurrent delete right
   * after the route's check would.
   */
  private class ScriptedSessionService(
    private val delegate: SessionService = InMemorySessionService()
  ) : SessionService by delegate {
    @Volatile var failReads = false
    @Volatile var deleteAfterEventlessRead = false
    @Volatile var unreadableSessionId: String? = null
    val reads = AtomicInteger()

    override suspend fun getSession(key: SessionKey, config: GetSessionConfig?): Session? {
      reads.incrementAndGet()
      if (failReads || key.id == unreadableSessionId) throw StoreFailure()
      val session = delegate.getSession(key, config)
      if (session != null && deleteAfterEventlessRead && config?.numRecentEvents == 0) {
        delegate.deleteSession(key)
      }
      return session
    }
  }

  /** A store failure whose message carries details a client or log must not see. */
  private class StoreFailure : IllegalStateException(STORE_DETAILS)

  /**
   * Blocks, as a synchronous tool does, until the other parallel call arrives too. First, if the
   * store has an unreadable session, reads it and records the failure's type in [toolReadFailures].
   */
  private inner class WaitForOtherCallTool :
    BaseTool(TOOL_NAME, "Waits for the other parallel call.") {
    override fun declaration() = FunctionDeclaration(name = name, description = description)

    @Suppress("SuspendBlocks") // Blocks on purpose to stand in for a synchronous tool.
    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
      sessions.unreadableSessionId?.let { id ->
        try {
          val unused =
            context.invocationContext.sessionService?.getSession(SessionKey(APP_NAME, "u", id))
        } catch (e: Exception) {
          toolReadFailures += e::class.simpleName.orEmpty()
        }
      }
      bothArrived.countDown()
      metTheOtherCall += bothArrived.await(WAIT_MILLIS, MILLISECONDS)
      return mapOf("status" to "ok")
    }
  }

  /** Calls the tool twice in one turn, then answers, counting its requests in [calls]. */
  private class TwoParallelCallsModel : Model {
    override val name = "scripted"
    val calls = AtomicInteger()

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
      flowOf(if (calls.getAndIncrement() == 0) TWO_CALLS else ANSWER)
  }

  private companion object {
    /** Port 0 binds an ephemeral port, which the engine reports once it is up. */
    const val EPHEMERAL_PORT = 0
    const val LOOPBACK = "127.0.0.1"
    const val APP_NAME = "app"
    const val SESSION_PATH = "/apps/$APP_NAME/users/u/sessions/s"
    const val OTHER_SESSION_ID = "other"
    const val TOOL_NAME = "wait_for_other"
    const val RUN_BODY =
      """{"appName":"$APP_NAME","userId":"u","sessionId":"s","newMessage":{"role":"user","parts":[{"text":"go"}]}}"""
    const val RUN_BODY_WITHOUT_SESSION =
      """{"appName":"$APP_NAME","userId":"u","newMessage":{"role":"user","parts":[{"text":"go"}]}}"""
    const val STORE_DETAILS = "jdbc://db.internal:5432 password=hunter2"
    const val WAIT_MILLIS = 5_000L
    const val WRITE_TIMEOUT_SECONDS = 1
    const val PAST_WRITE_TIMEOUT_MILLIS = 1_500L
    const val STOP_GRACE_MILLIS = 500L
    const val STOP_TIMEOUT_MILLIS = 2000L

    val httpClient: HttpClient = HttpClient.newHttpClient()

    val TWO_CALLS =
      LlmResponse(
        content =
          Content(
            role = Role.MODEL,
            parts =
              listOf(
                Part(functionCall = FunctionCall(name = TOOL_NAME, args = emptyMap(), id = "c1")),
                Part(functionCall = FunctionCall(name = TOOL_NAME, args = emptyMap(), id = "c2")),
              ),
          )
      )
    val ANSWER =
      LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = "done"))))
  }
}
