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

package com.google.adk.kt.tools

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.examples.Example
import com.google.adk.kt.examples.ExampleProvider
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testToolContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class ExampleToolTest {

  @Test
  fun declaration_returnsNull() {
    assertThat(ExampleTool(listOf(EXAMPLE)).declaration()).isNull()
  }

  @Test
  fun run_throwsUnsupportedOperation(): Unit = runBlocking {
    val tool = ExampleTool(listOf(EXAMPLE))

    assertFailsWith<UnsupportedOperationException> { tool.run(testToolContext(), emptyMap()) }
  }

  @Test
  fun processLlmRequest_withoutUserContent_leavesRequestUnchanged(): Unit = runBlocking {
    val request = LlmRequest(model = DummyModel(GEMINI))

    val updated = ExampleTool(listOf(EXAMPLE)).processLlmRequest(contextWith(null), request)

    assertThat(updated).isEqualTo(request)
  }

  @Test
  fun processLlmRequest_emptyParts_leavesRequestUnchanged(): Unit = runBlocking {
    val request = LlmRequest(model = DummyModel(GEMINI))

    val updated =
      ExampleTool(listOf(EXAMPLE))
        .processLlmRequest(contextWith(Content(role = "user", parts = emptyList())), request)

    assertThat(updated).isEqualTo(request)
  }

  @Test
  fun processLlmRequest_textMessage_appendsExamplesToSystemInstruction(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(EXAMPLE))
        .processLlmRequest(contextWith(userMessage("hi")), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_existingInstruction_appendsAfterIt(): Unit = runBlocking {
    val request =
      LlmRequest(
        model = DummyModel(GEMINI),
        config = GenerateContentConfig(systemInstruction = Content.fromText("user", "Be brief.")),
      )

    val updated =
      ExampleTool(listOf(EXAMPLE)).processLlmRequest(contextWith(userMessage("hi")), request)

    assertThat(updated.config.systemInstruction?.text()).isEqualTo("Be brief.\n\n$EXAMPLES_TEXT")
  }

  @Test
  fun processLlmRequest_leadingNonTextPart_appendsExamples(): Unit = runBlocking {
    val message = userMessage(IMAGE, Part(text = "Summarize this document"))

    val updated =
      ExampleTool(listOf(EXAMPLE))
        .processLlmRequest(contextWith(message), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_nonTextMessage_appendsExamples(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(EXAMPLE))
        .processLlmRequest(contextWith(userMessage(IMAGE)), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_emptyTextMessage_appendsExamples(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(EXAMPLE))
        .processLlmRequest(contextWith(userMessage("")), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_listChangedAfterConstruction_usesTheOriginalExamples(): Unit = runBlocking {
    val examples = mutableListOf(EXAMPLE)
    val tool = ExampleTool(examples)
    examples.clear()

    val updated =
      tool.processLlmRequest(contextWith(userMessage("hi")), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_noExamples_leavesRequestUnchanged(): Unit = runBlocking {
    val request = LlmRequest(model = DummyModel(GEMINI))

    val updated =
      ExampleTool(emptyList()).processLlmRequest(contextWith(userMessage("hi")), request)

    assertThat(updated).isEqualTo(request)
  }

  @Test
  fun processLlmRequest_requestWithoutModel_usesPlainFence(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(CALL_EXAMPLE))
        .processLlmRequest(contextWith(userMessage("hi")), LlmRequest())

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(callExampleText("```\n"))
  }

  @Test
  fun processLlmRequest_geminiModel_usesPlainFence(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(CALL_EXAMPLE))
        .processLlmRequest(contextWith(userMessage("hi")), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.systemInstruction?.text()).isEqualTo(callExampleText("```\n"))
  }

  @Test
  fun processLlmRequest_nonGeminiModel_usesToolCodeFence(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(CALL_EXAMPLE))
        .processLlmRequest(
          contextWith(userMessage("hi")),
          LlmRequest(model = DummyModel("llama3_vertex_agent")),
        )

    assertThat(updated.config.systemInstruction?.text())
      .isEqualTo(callExampleText("```tool_code\n"))
  }

  @Test
  fun processLlmRequest_addsNoFunctionDeclaration(): Unit = runBlocking {
    val updated =
      ExampleTool(listOf(EXAMPLE))
        .processLlmRequest(contextWith(userMessage("hi")), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(updated.config.tools).isNull()
    assertThat(updated.toolsDict).isEmpty()
  }

  @Test
  fun processLlmRequest_providerAndLeadingNonTextPart_queriesWithTheText(): Unit = runBlocking {
    val provider = RecordingProvider(listOf(EXAMPLE))
    val message = userMessage(IMAGE, Part(text = "Summarize this document"))

    val updated =
      ExampleTool(provider)
        .processLlmRequest(contextWith(message), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(provider.queries).containsExactly("Summarize this document")
    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_providerAndSeveralTextParts_joinsThemWithSpaces(): Unit = runBlocking {
    val provider = RecordingProvider(listOf(EXAMPLE))
    val message =
      userMessage(
        Part(text = "[Attachment]"),
        IMAGE,
        Part(text = ""),
        Part(text = "What error is shown?"),
      )

    val updated =
      ExampleTool(provider)
        .processLlmRequest(contextWith(message), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(provider.queries).containsExactly("[Attachment] What error is shown?")
    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_providerAndThoughtPart_leavesTheThoughtOutOfTheQuery(): Unit = runBlocking {
    val provider = RecordingProvider(listOf(EXAMPLE))
    val message =
      userMessage(
        Part(text = "internal reasoning", thought = true),
        Part(text = "What error is shown?"),
      )

    val updated =
      ExampleTool(provider)
        .processLlmRequest(contextWith(message), LlmRequest(model = DummyModel(GEMINI)))

    assertThat(provider.queries).containsExactly("What error is shown?")
    assertThat(updated.config.systemInstruction?.text()).isEqualTo(EXAMPLES_TEXT)
  }

  @Test
  fun processLlmRequest_providerAndNoText_leavesRequestUnchanged(): Unit = runBlocking {
    val provider = RecordingProvider(listOf(EXAMPLE))
    val request = LlmRequest(model = DummyModel(GEMINI))
    val message = userMessage(Part(text = ""), IMAGE, Part(text = "thinking", thought = true))

    val updated = ExampleTool(provider).processLlmRequest(contextWith(message), request)

    assertThat(updated).isEqualTo(request)
    assertThat(provider.queries).isEmpty()
  }

  @Test
  fun processLlmRequest_providerReturnsNoExamples_leavesRequestUnchanged(): Unit = runBlocking {
    val provider = RecordingProvider(emptyList())
    val request = LlmRequest(model = DummyModel(GEMINI))

    val updated = ExampleTool(provider).processLlmRequest(contextWith(userMessage("hi")), request)

    assertThat(updated).isEqualTo(request)
    assertThat(provider.queries).containsExactly("hi")
  }

  @Test
  fun processLlmRequest_providerWithoutUserContent_leavesRequestUnchanged(): Unit = runBlocking {
    val provider = RecordingProvider(listOf(EXAMPLE))
    val request = LlmRequest(model = DummyModel(GEMINI))

    val updated = ExampleTool(provider).processLlmRequest(contextWith(null), request)

    assertThat(updated).isEqualTo(request)
    assertThat(provider.queries).isEmpty()
  }

  @Test
  fun processLlmRequest_providerThrows_propagatesTheError(): Unit = runBlocking {
    val tool = ExampleTool { error("store unavailable") }

    val thrown =
      assertFailsWith<IllegalStateException> {
        tool.processLlmRequest(contextWith(userMessage("hi")), LlmRequest())
      }

    assertThat(thrown).hasMessageThat().isEqualTo("store unavailable")
  }

  @Test
  fun runAsync_agentWithExampleTool_sendsExamplesInFirstModelRequest(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val model =
      DummyModel(GEMINI) { request ->
        requests += request
        flowOf(LlmResponse(content = modelMessage("ok")))
      }
    val agent =
      LlmAgent(name = "test_agent", model = model, tools = listOf(ExampleTool(listOf(EXAMPLE))))

    InMemoryRunner(agent = agent)
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
      .toList()

    val instruction = requests.first().config.systemInstruction?.text().orEmpty()
    assertThat(instruction).endsWith(EXAMPLES_TEXT)
    assertThat(instruction.split("<EXAMPLES>").size - 1).isEqualTo(2)
    assertThat(requests.first().config.tools).isNull()
  }

  @Test
  fun runAsync_agentWithExampleProvider_queriesWithTheMessageText(): Unit = runBlocking {
    val requests = mutableListOf<LlmRequest>()
    val model =
      DummyModel(GEMINI) { request ->
        requests += request
        flowOf(LlmResponse(content = modelMessage("ok")))
      }
    val provider = RecordingProvider(listOf(EXAMPLE))
    val agent = LlmAgent(name = "test_agent", model = model, tools = listOf(ExampleTool(provider)))
    val message =
      userMessage(
        Part(text = "internal reasoning", thought = true),
        IMAGE,
        Part(text = "What error is shown?"),
      )

    InMemoryRunner(agent = agent)
      .runAsync(userId = "user", sessionId = "session", newMessage = message)
      .toList()

    assertThat(provider.queries).containsExactly("What error is shown?")
    assertThat(requests.first().config.systemInstruction?.text()).endsWith(EXAMPLES_TEXT)
  }

  @Test
  fun runAsync_agentWithEmptyExampleTool_sendsTheSameInstructionAsWithoutIt(): Unit = runBlocking {
    val withTool = firstSystemInstruction(tools = listOf(ExampleTool(emptyList())))
    val withoutTool = firstSystemInstruction(tools = emptyList())

    assertThat(withTool).isEqualTo(withoutTool)
  }

  private suspend fun firstSystemInstruction(tools: List<BaseTool>): Content? {
    val requests = mutableListOf<LlmRequest>()
    val model =
      DummyModel(GEMINI) { request ->
        requests += request
        flowOf(LlmResponse(content = modelMessage("ok")))
      }
    val agent =
      LlmAgent(
        name = "test_agent",
        model = model,
        instruction = Instruction("Be brief."),
        tools = tools,
      )
    InMemoryRunner(agent = agent)
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
      .toList()
    return requests.first().config.systemInstruction
  }

  private fun contextWith(userContent: Content?) =
    testToolContext(testInvocationContext(userContent = userContent))

  private fun callExampleText(fence: String) =
    INTRO +
      "EXAMPLE 1:\nBegin example\n[user]\nroll\n[model]\n${fence}roll_die(sides=6)\n```\n" +
      "End example\n\n" +
      END

  private class RecordingProvider(private val examples: List<Example>) : ExampleProvider {
    val queries = mutableListOf<String>()

    override suspend fun getExamples(query: String): List<Example> {
      queries += query
      return examples
    }
  }

  companion object {
    private const val GEMINI = "gemini-2.5-flash"
    private const val INTRO =
      "<EXAMPLES>\nBegin few-shot\nThe following are examples of user queries and model " +
        "responses using the available tools.\n\n"
    private const val END = "End few-shot\n<EXAMPLES>"
    private const val EXAMPLES_TEXT =
      INTRO + "EXAMPLE 1:\nBegin example\n[user]\nhello\n[model]\nhi there\nEnd example\n\n" + END

    private val EXAMPLE =
      Example(input = userMessage("hello"), output = listOf(modelMessage("hi there")))
    private val CALL_EXAMPLE =
      Example(
        input = userMessage("roll"),
        output =
          listOf(modelMessage(Part(functionCall = FunctionCall("roll_die", mapOf("sides" to 6))))),
      )
    private val IMAGE = Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))
  }
}
