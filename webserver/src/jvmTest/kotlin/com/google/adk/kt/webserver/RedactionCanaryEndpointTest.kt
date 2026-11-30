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

@file:OptIn(ExperimentalNodeToolApi::class)

package com.google.adk.kt.webserver

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.NodeTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.node
import com.google.common.truth.Truth.assertThat
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.TextContent
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Puts one canary secret where a client or a tool can put a credential and checks every server exit
 * for it.
 */
@RunWith(JUnit4::class)
class RedactionCanaryEndpointTest {
  private var server: EmbeddedServer<*, *>? = null
  private var port = 0

  private fun startServer(tool: BaseTool, extraRoutes: Routing.() -> Unit = {}) {
    startServerWithAgent(
      LlmAgent(name = "agent", model = CallOnceModel(), tools = listOf(tool)),
      extraRoutes,
    )
  }

  private fun startServerWithAgent(agent: BaseAgent, extraRoutes: Routing.() -> Unit = {}) {
    startServerWithApp(App(appName = APP, rootAgent = agent), extraRoutes)
  }

  private fun startServerWithApp(app: App, extraRoutes: Routing.() -> Unit = {}) {
    val config = AdkServerConfig.inMemory(app)
    val started =
      embeddedServer(Netty, port = 0, host = LOOPBACK) {
        adkApiModule(config)
        routing(extraRoutes)
      }
    started.start(wait = false)
    server = started
    port = runBlocking { started.engine.resolvedConnectors().first().port }
  }

  @After
  fun stopServer() {
    server?.stop(500L, 2000L)
  }

  @Test
  fun customRouteOutsideAdk_plainCredentialInAMap_isLeftUntouched() {
    startServer(ReturningTool(PLAIN_CREDENTIAL_RESULT)) {
      get("/custom") { call.respond(PLAIN_CREDENTIAL_RESULT) }
    }

    val response = send(get("/custom"))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains(CANARY)
  }

  @Test
  fun redactingPlugin_jsonByteArrayContent_leavesSecretOut() {
    startServer(ReturningTool(PLAIN_CREDENTIAL_RESULT)) {
      route("/redacted-bytes") {
        install(jsonResponseRedactionPlugin)
        get {
          call.respond(
            ByteArrayContent(
              """{"credential":{"authType":"apiKey","apiKey":"$CANARY"}}""".encodeToByteArray(),
              ContentType.Application.Json,
            )
          )
        }
      }
    }

    val response = send(get("/redacted-bytes"))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains(CREDENTIAL_WITHOUT_SECRET)
    assertThat(response.body()).doesNotContain(CANARY)
  }

  @Test
  fun redactingPlugin_nonJsonBodyWithJsonContentType_passesThroughWithoutCrashing() {
    startServer(ReturningTool(PLAIN_CREDENTIAL_RESULT)) {
      route("/redacted-non-json") {
        install(jsonResponseRedactionPlugin)
        get {
          call.respond(
            TextContent(
              "Internal Server Error",
              ContentType.Application.Json,
              HttpStatusCode.InternalServerError,
            )
          )
        }
      }
    }

    val response = send(get("/redacted-non-json"))

    assertThat(response.statusCode()).isEqualTo(500)
    assertThat(response.body()).isEqualTo("Internal Server Error")
  }

  @Test
  fun run_toolReturnsBareTokenUnderADerivedCredentialKey_redactsIt() {
    startServer(ReturningTool(mapOf(CREDENTIAL_KEY to CANARY)))
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response = send(post("/run", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains("\"$CREDENTIAL_KEY\":\"<redacted>\"")
    assertThat(response.body()).doesNotContain(CANARY)
  }

  @Test
  fun getSession_toolReturnedAPlainCredential_leavesTheSecretOut() {
    startServer(ReturningTool(PLAIN_CREDENTIAL_RESULT))
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)
    assertThat(send(post("/run", RUN_BODY)).statusCode()).isEqualTo(200)

    val response = send(get(SESSION_PATH))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains(CREDENTIAL_WITHOUT_SECRET)
    assertThat(response.body()).doesNotContain(CANARY)
  }

  @Test
  fun listSessions_sessionStateHoldsPlainCredential_leavesTheSecretOut() {
    startServer(StateWritingTool("credential", mapOf("authType" to "apiKey", "apiKey" to CANARY)))
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)
    assertThat(send(post("/run", RUN_BODY)).statusCode()).isEqualTo(200)

    val response = send(get("/apps/$APP/users/u/sessions"))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains("\"id\":\"s\"")
    assertThat(response.body()).contains(CREDENTIAL_WITHOUT_SECRET)
    assertThat(response.body()).doesNotContain(CANARY)
  }

  @Test
  fun runSse_agentEmitsBareTokenUnderATempCredentialKey_redactsLiveStateDelta() {
    startServerWithAgent(TempStateDeltaAgent("temp:$CREDENTIAL_KEY", CANARY))

    val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains("\"temp:$CREDENTIAL_KEY\":\"<redacted>\"")
    assertThat(response.body()).doesNotContain(CANARY)
  }

  @Test
  fun runSse_toolReturnsAPlainCredential_leavesTheSecretOut() {
    startServer(ReturningTool(PLAIN_CREDENTIAL_RESULT))

    val response = send(post("/run_sse", RUN_BODY_WITHOUT_SESSION))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains(CREDENTIAL_WITHOUT_SECRET)
    assertThat(response.body()).doesNotContain(CANARY)
  }

  @Test
  fun runAndGetSession_nodeToolSkipsSummarizationWithPlainCredential_leavesTheSecretOut() {
    val node =
      node<String, Map<String, Any?>>(TOOL) { context, _ ->
        context.actions.skipSummarization = true
        PLAIN_CREDENTIAL_RESULT
      }
    // A NodeTool runs its node only under an agent on the node path, such as the app's root node.
    startServerWithApp(
      App(
        appName = APP,
        rootNode =
          LlmAgent(
            name = "agent",
            model = CallOnceModel(args = mapOf("request" to "go")),
            tools = listOf(NodeTool(node)),
          ),
      )
    )
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val run = send(post("/run", RUN_BODY))
    val session = send(get(SESSION_PATH))

    assertThat(run.statusCode()).isEqualTo(200)
    assertThat(session.statusCode()).isEqualTo(200)
    for (body in listOf(run.body(), session.body())) {
      assertThat(body).contains(""""text":"{\"credential\":{\"authType\":\"apiKey\"}}"""")
      assertThat(body).doesNotContain(CANARY)
    }
  }

  @Test
  fun run_toolReturnsAPlainCredential_leavesTheSecretOut() {
    startServer(ReturningTool(PLAIN_CREDENTIAL_RESULT))
    assertThat(send(post(SESSION_PATH, body = null)).statusCode()).isEqualTo(200)

    val response = send(post("/run", RUN_BODY))

    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).contains(CREDENTIAL_WITHOUT_SECRET)
    assertThat(response.body()).doesNotContain(CANARY)
  }

  private fun post(path: String, body: String?): HttpRequest =
    HttpRequest.newBuilder(URI("http://$LOOPBACK:$port$path"))
      .header("Content-Type", "application/json")
      .POST(body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
      .build()

  private fun get(path: String): HttpRequest =
    HttpRequest.newBuilder(URI("http://$LOOPBACK:$port$path")).GET().build()

  private fun send(request: HttpRequest): HttpResponse<String> =
    HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())

  private class ReturningTool(private val result: Any) : BaseTool(TOOL, "Returns a value.") {
    override fun declaration() = FunctionDeclaration(name = name, description = description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = result
  }

  private class StateWritingTool(private val key: String, private val value: Any) :
    BaseTool(TOOL, "Writes state.") {
    override fun declaration() = FunctionDeclaration(name = name, description = description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
      context.updateState(key, value)
      return mapOf("status" to "ok")
    }
  }

  /** Emits a partial event carrying a live `temp:` stateDelta before finishing. */
  private class TempStateDeltaAgent(private val key: String, private val value: Any) :
    BaseAgent(name = "agent", description = "Emits a temp state delta.") {
    override fun runAsyncImpl(context: InvocationContext): Flow<Event> =
      flowOf(
        Event(
          invocationId = context.invocationId,
          author = name,
          partial = true,
          actions = EventActions(stateDelta = mutableMapOf(key to value)),
        ),
        Event(
          invocationId = context.invocationId,
          author = name,
          content = Content(role = Role.MODEL, parts = listOf(Part(text = "done"))),
        ),
      )
  }

  /** Calls [TOOL] once with [args], then answers. */
  private class CallOnceModel(private val args: Map<String, Any?> = emptyMap()) : Model {
    override val name = "scripted"

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
      val answered = request.contents.any { c -> c.parts.any { it.functionResponse != null } }
      val part =
        if (answered) Part(text = "done")
        else Part(functionCall = FunctionCall(name = TOOL, args = args, id = "c1"))
      return flowOf(LlmResponse(content = Content(role = Role.MODEL, parts = listOf(part))))
    }
  }

  companion object {
    private const val LOOPBACK = "127.0.0.1"
    private const val APP = "app"
    private const val TOOL = "use_key"
    private const val CANARY = "canary-secret-7f3a"
    private const val CREDENTIAL_KEY = "adk_apiKey_0123456789abcdef_"
    private const val CREDENTIAL_WITHOUT_SECRET = """"credential":{"authType":"apiKey"}"""
    private val PLAIN_CREDENTIAL_RESULT =
      mapOf("credential" to mapOf("authType" to "apiKey", "apiKey" to CANARY))
    private const val SESSION_PATH = "/apps/$APP/users/u/sessions/s"
    private const val RUN_BODY =
      """{"appName":"$APP","userId":"u","sessionId":"s",""" +
        """"newMessage":{"role":"user","parts":[{"text":"go"}]}}"""
    private const val RUN_BODY_WITHOUT_SESSION =
      """{"appName":"$APP","userId":"u","newMessage":{"role":"user","parts":[{"text":"go"}]}}"""
  }
}
