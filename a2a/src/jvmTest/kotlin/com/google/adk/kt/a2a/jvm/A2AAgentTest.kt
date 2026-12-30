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

package com.google.adk.kt.a2a.jvm

import com.google.adk.kt.a2a.agent.A2AAgentImpl
import com.google.adk.kt.a2a.agent.BaseRemoteA2AAgent
import com.google.adk.kt.a2a.agent.BaseRemoteA2AAgent.AgentCardResolutionError
import com.google.adk.kt.models.FileUriPolicy
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil
import org.a2aproject.sdk.spec.AgentCapabilities
import org.a2aproject.sdk.spec.AgentCard
import org.a2aproject.sdk.spec.AgentInterface
import org.a2aproject.sdk.spec.TransportProtocol
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Verifies the JVM agent-card auto-fetch: [A2AAgent] fetches and parses a card from the standard
 * `/.well-known/agent-card.json` endpoint (served here by [MockWebServer]).
 */
@RunWith(JUnit4::class)
class A2AAgentTest {

  private lateinit var server: MockWebServer

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
  }

  @After
  fun tearDown() {
    server.close()
  }

  private fun agentCard(url: String): AgentCard =
    AgentCard.builder()
      .name("remote-agent")
      .description("Remote Agent")
      .url(url)
      .version("1.0.0")
      .defaultInputModes(listOf("text"))
      .defaultOutputModes(listOf("text"))
      .skills(listOf())
      .supportedInterfaces(listOf(AgentInterface(TransportProtocol.JSONRPC.asString(), url)))
      .capabilities(AgentCapabilities.builder().streaming(false).build())
      .build()

  @Test
  fun a2aAgent_autoFetchesCard_andPopulatesDescription() = runTest {
    val baseUrl = server.url("/").toString()
    server.enqueue(MockResponse(body = JsonUtil.toJson(agentCard(baseUrl))))

    val agent = A2AAgent(name = "remote-agent", agentCardUrl = baseUrl)

    assertThat(agent.description).isEqualTo("Remote Agent")
    assertThat(recordedPath()).isEqualTo("/.well-known/agent-card.json")
  }

  @Test
  fun a2aAgent_explicitDescription_overridesCardDescription() {
    // The card's description is "Remote Agent"; an explicit description should win.
    val agent =
      A2AAgent(
        name = "remote-agent",
        agentCard = agentCard(server.url("/").toString()),
        description = "Custom Description",
      )

    assertThat(agent.description).isEqualTo("Custom Description")
  }

  // The factories build an A2AAgentImpl (internal to this module) and no public accessor exposes the
  // policy. Pins that each factory forwards it (dropping a `fileUriPolicy = ...` forwarding in
  // A2AAgent.kt would otherwise fail no test).
  private fun BaseRemoteA2AAgent.boundFileUriPolicy(): FileUriPolicy =
    (this as A2AAgentImpl).fileUriPolicy

  @Test
  fun a2aAgent_forwardsFileUriPolicy_fromDirectParamConfigAndDefault() {
    val card = agentCard(server.url("/").toString())
    val custom = FileUriPolicy.allowStandardUris()

    val direct = A2AAgent(name = "remote-agent", agentCard = card, fileUriPolicy = custom)
    assertThat(direct.boundFileUriPolicy()).isSameInstanceAs(custom)

    val viaConfig =
      A2AAgent(
        name = "remote-agent",
        agentCard = card,
        config = A2AAgentConfig(fileUriPolicy = custom),
      )
    assertThat(viaConfig.boundFileUriPolicy()).isSameInstanceAs(custom)

    val default = A2AAgent(name = "remote-agent", agentCard = card)
    assertThat(default.boundFileUriPolicy()).isSameInstanceAs(FileUriPolicy.defaultPolicy())
  }

  @Test
  fun a2aAgent_fromUrl_forwardsFileUriPolicy_fromDirectParamConfigAndDefault() = runTest {
    // The suspend (agentCardUrl) factories fetch the card, then forward the policy; each call
    // fetches
    // once. Pins the forwarding on those two overloads too.
    val baseUrl = server.url("/").toString()
    val custom = FileUriPolicy.allowStandardUris()

    server.enqueue(MockResponse(body = JsonUtil.toJson(agentCard(baseUrl))))
    val direct = A2AAgent(name = "remote-agent", agentCardUrl = baseUrl, fileUriPolicy = custom)
    assertThat(direct.boundFileUriPolicy()).isSameInstanceAs(custom)

    server.enqueue(MockResponse(body = JsonUtil.toJson(agentCard(baseUrl))))
    val viaConfig =
      A2AAgent(
        name = "remote-agent",
        agentCardUrl = baseUrl,
        config = A2AAgentConfig(fileUriPolicy = custom),
      )
    assertThat(viaConfig.boundFileUriPolicy()).isSameInstanceAs(custom)

    server.enqueue(MockResponse(body = JsonUtil.toJson(agentCard(baseUrl))))
    val default = A2AAgent(name = "remote-agent", agentCardUrl = baseUrl)
    assertThat(default.boundFileUriPolicy()).isSameInstanceAs(FileUriPolicy.defaultPolicy())
  }

  @Test
  fun a2aAgent_httpError_throwsResolutionError() = runTest {
    server.enqueue(MockResponse(code = 404))

    val error =
      runCatching { A2AAgent(name = "remote-agent", agentCardUrl = server.url("/").toString()) }
        .exceptionOrNull()

    assertThat(error).isInstanceOf(AgentCardResolutionError::class.java)
    assertThat(error).hasMessageThat().contains("HTTP 404")
  }

  @Test
  fun a2aAgent_malformedCard_throwsResolutionError() = runTest {
    server.enqueue(MockResponse(body = "{ not json"))

    val error =
      runCatching { A2AAgent(name = "remote-agent", agentCardUrl = server.url("/").toString()) }
        .exceptionOrNull()

    assertThat(error).isInstanceOf(AgentCardResolutionError::class.java)
    assertThat(error).hasMessageThat().contains("parse")
  }

  @Test
  fun a2aAgent_fetchError_throwsResolutionError() = runTest {
    val url = server.url("/").toString()
    server.close()

    val error =
      runCatching { A2AAgent(name = "remote-agent", agentCardUrl = url) }.exceptionOrNull()

    assertThat(error).isInstanceOf(AgentCardResolutionError::class.java)
    assertThat(error).hasMessageThat().contains("fetch")
  }

  @Test
  fun a2aAgent_fullWellKnownUrl_notDoubleAppended() = runTest {
    server.enqueue(MockResponse(body = JsonUtil.toJson(agentCard(server.url("/").toString()))))

    val unusedAgent =
      A2AAgent(
        name = "remote-agent",
        agentCardUrl = server.url("/.well-known/agent-card.json").toString(),
      )

    assertThat(recordedPath()).isEqualTo("/.well-known/agent-card.json")
  }

  @Test
  fun a2aAgent_cardMissingRequiredField_throwsResolutionError() = runTest {
    // A syntactically valid card JSON with the required `capabilities` field removed. Confirms a
    // missing required field (SDK record ctor's checkNotNullParam) surfaces as
    // AgentCardResolutionError rather than a raw exception.
    val cardMissingCapabilities =
      JsonUtil.toJson(agentCard(server.url("/").toString()))
        .replace(Regex("\"capabilities\":\\{[^}]*\\}"), "")
        .replace(",,", ",")
        .replace("{,", "{")
        .replace(",}", "}")
    server.enqueue(MockResponse(body = cardMissingCapabilities))

    val error =
      runCatching { A2AAgent(name = "remote-agent", agentCardUrl = server.url("/").toString()) }
        .exceptionOrNull()

    assertThat(error).isInstanceOf(AgentCardResolutionError::class.java)
  }

  @Test
  fun a2aAgent_emptyCard_throwsResolutionError() = runTest {
    // An empty body parses to a null card. We assert only the exception type, not the message: an
    // empty body either yields a null card (the "Empty…" guard) or a parse exception, and which one
    // depends on the Gson version, so both must map to AgentCardResolutionError.
    server.enqueue(MockResponse(body = ""))

    val error =
      runCatching { A2AAgent(name = "remote-agent", agentCardUrl = server.url("/").toString()) }
        .exceptionOrNull()

    assertThat(error).isInstanceOf(AgentCardResolutionError::class.java)
  }

  private fun recordedPath(): String = server.takeRequest().target
}
