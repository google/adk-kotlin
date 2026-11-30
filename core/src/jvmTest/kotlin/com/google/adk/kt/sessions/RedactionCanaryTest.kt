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

package com.google.adk.kt.sessions

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.CredentialRedaction
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.telemetry.TelemetryConfig
import com.google.adk.kt.telemetry.capturedJson
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.toGenaiSdk
import com.google.common.truth.Truth.assertThat
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Checks that a canary secret survives Vertex AI session reload where ADK reads it back, while wire
 * output, GenAI SDK conversion, and captured telemetry JSON leave it out.
 */
@OptIn(FrameworkInternalApi::class)
@RunWith(JUnit4::class)
class RedactionCanaryTest {

  private val client = FakeVertexAiSessionsClient()
  private val sessions =
    VertexAiSessionService(client, project = "p", location = "l", reasoningEngineId = "123")
  private val key = SessionKey(APP, USER, SESSION)

  @After
  fun resetTelemetry() {
    TelemetryConfig.captureMessageContent = false
  }

  @Test
  fun storage_toolCallArgsHoldingAPlainCredential_keepTheSecretAcrossAReload(): Unit = runBlocking {
    val args = mapOf("credential" to mapOf("authType" to "apiKey", "apiKey" to CANARY))
    val unused = sessions.createSession(key, state = null)
    runAgent(ScriptedModel(FunctionCall(name = TOOL, args = args, id = "c1")), RecordingTool())

    val reloaded = assertNotNull(sessions.getSession(key))
    val storedArgs = reloaded.events.flatMap { it.functionCalls() }.single().args

    // A confirmation or a sign-in re-runs the call from these args, so they must still work.
    assertThat(storedArgs).isEqualTo(args)
  }

  @Test
  fun wire_plainAuthConfig_losesItsCredentialSecretsAndKeepsItsKey() {
    val config =
      mapOf(
        "authScheme" to mapOf("type" to "apiKey", "name" to "X-Key", "in" to "header"),
        "rawAuthCredential" to mapOf("authType" to "apiKey", "apiKey" to CANARY),
        "exchangedAuthCredential" to mapOf("authType" to "apiKey", "apiKey" to CANARY),
        "credentialKey" to "my-key",
      )
    val event =
      Event(
        author = "agent",
        content =
          Content(
            role = Role.MODEL,
            parts =
              listOf(Part(functionResponse = FunctionResponse(name = TOOL, response = config))),
          ),
      )

    val wire = CredentialRedaction.encodeForOutput(event)

    assertThat(wire).doesNotContain(CANARY)
    assertThat(wire).contains("\"rawAuthCredential\":{\"authType\":\"apiKey\"}")
    assertThat(wire).contains("\"credentialKey\":\"my-key\"")
  }

  @Test
  fun genaiWire_signInResponseResult_redactsCanarySecret() {
    val response = FunctionResponse(name = SIGN_IN, response = mapOf("result" to CANARY))

    val wire = response.toGenaiSdk().response.toString()

    assertThat(wire).contains("<redacted>")
    assertThat(wire).doesNotContain(CANARY)
  }

  @Test
  fun telemetry_plainCredentialAndOAuthStateKey_leaveCanaryOut() {
    TelemetryConfig.captureMessageContent = true
    val payload =
      Json.parseToJsonElement(
        """{"credential": {"authType": "apiKey", "apiKey": "$CANARY"},
          "adk_oauth_state:req-1": "$CANARY"}"""
      )

    val captured = capturedJson { payload }

    assertThat(captured).contains("\"authType\":\"apiKey\"")
    assertThat(captured).contains("\"adk_oauth_state:req-1\":\"<redacted>\"")
    assertThat(captured).doesNotContain(CANARY)
  }

  private suspend fun runAgent(model: Model, tool: BaseTool) {
    val agent = LlmAgent(name = "agent", model = model, tools = listOf(tool))
    val runner = InMemoryRunner(agent, appName = APP, sessionService = sessions)
    val unused =
      runner
        .runAsync(
          USER,
          SESSION,
          newMessage = Content(role = Role.USER, parts = listOf(Part(text = "go"))),
        )
        .toList()
  }

  /** Makes [call] on its first request, if given, then answers. */
  private class ScriptedModel(private val call: FunctionCall? = null) : Model {
    override val name = "scripted"

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
      val answered = request.contents.any { c -> c.parts.any { it.functionResponse != null } }
      val part = if (call == null || answered) Part(text = "done") else Part(functionCall = call)
      return flowOf(LlmResponse(content = Content(role = Role.MODEL, parts = listOf(part))))
    }
  }

  private class RecordingTool : BaseTool(TOOL, "A tool.") {
    override fun declaration() = FunctionDeclaration(name = name, description = description)

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
      mapOf("status" to "ok")
  }

  companion object {
    private const val APP = "123"
    private const val USER = "user"
    private const val SESSION = "s1"
    private const val TOOL = "use_key"
    private const val SIGN_IN = "adk_request_credential"
    private const val CANARY = "canary-secret-7f3a"
  }
}
