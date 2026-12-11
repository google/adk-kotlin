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

package com.google.adk.kt.examples.android.mlkitchat

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.examples.android.common.DeviceTools
import com.google.adk.kt.examples.android.common.ScopedExampleActivity
import com.google.adk.kt.examples.android.common.activityLines
import com.google.adk.kt.examples.android.common.foldTextParts
import com.google.adk.kt.examples.android.common.generatedTools
import com.google.adk.kt.examples.android.common.ui.AdkExamplesTheme
import com.google.adk.kt.examples.android.common.ui.ChatAuthor
import com.google.adk.kt.examples.android.common.ui.ChatMessage
import com.google.adk.kt.examples.android.common.ui.ChatScreen
import com.google.adk.kt.mlkit.GenaiPrompt
import com.google.adk.kt.mlkit.GenerativeModelHelpers
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Minimal Android example: a multi-turn chat with an on-device ADK agent backed by ML Kit's Gemini
 * Nano ([GenaiPrompt]):
 * - **Multi-turn context:** every turn reuses the same [InMemorySessionService] session (same
 *   `userId`/`sessionId`), so the agent sees prior turns as history. Ask a question, then a
 *   follow-up that depends on it ("and how tall is it?") to see the context carried over.
 * - **Streaming vs non-streaming:** the "Stream" toggle chooses the [RunConfig.streamingMode].
 *   [StreamingMode.SSE] grows the reply bubble in place from partial chunks, then replaces it with
 *   the aggregated final text; [StreamingMode.NONE] appends just the one aggregated turn.
 * - **Tool calling:** when the model supports function calling (Gemini Nano v4), the agent can call
 *   [DeviceTools] to answer battery and device questions from real device state, showing each call
 *   as a "Calling tool" line. On other models, ML Kit rejects tool requests, so the agent runs
 *   without tools; this includes devices where function calling is available only through
 *   `ModelReleaseStage.PREVIEW`, because the example uses the default stable model.
 *
 * The model runs fully on-device, so no API key or network is required (the first run may download
 * Gemini Nano). Contrast with the Skills example, which runs on cloud Gemini.
 */
class MlKitChatActivity : ScopedExampleActivity() {

  // In-memory session: the conversation lives for as long as the process does, which is all we need
  // to demonstrate multi-turn context. (The Room-session example shows how to persist it to disk.)
  private val sessionService = InMemorySessionService()

  // Created at startup once the model is ready; closed in onDestroy.
  private var generativeModel: GenerativeModel? = null
  private var runner: InMemoryRunner? = null

  private val messages = mutableStateListOf<ChatMessage>()
  // False until the model is ready, and while a turn is running.
  private var inputEnabled by mutableStateOf(false)
  private var streaming by mutableStateOf(true)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      AdkExamplesTheme {
        ChatScreen(
          title = "ML Kit chat (Gemini Nano)",
          messages = messages,
          inputEnabled = inputEnabled,
          onSend = ::sendToAgent,
          onBack = ::finish,
          streaming = streaming,
          onStreamingChange = { streaming = it },
        )
      }
    }

    addSystem("Preparing the on-device model (the first run may download Gemini Nano)…")
    startAgent()
  }

  override fun onDestroy() {
    // Release only once the scope has finished, because cancelling it does not wait and a turn may
    // still be inside ML Kit on another thread. The fields are read in the handler rather than
    // captured, so a model assigned later during startup is still closed.
    scope.coroutineContext.job.invokeOnCompletion {
      // Failures are swallowed: an uncaught one here would take the process down, and the screen
      // this belonged to is already gone.
      runCatching { runner?.close() }
      runCatching { generativeModel?.close() }
    }
    // super cancels the scope, which is what fires the handler above.
    super.onDestroy()
  }

  /**
   * Prepares the on-device model and builds the agent, adding device tools if the model supports
   * them.
   */
  private fun startAgent() {
    scope.launch {
      try {
        val model = GenerativeModelHelpers.initGenerativeModel().also { generativeModel = it }
        val canCallTools = supportsFunctionCalling(model)
        val agent =
          LlmAgent(
            name = AGENT_NAME,
            model = GenaiPrompt.create(model, name = "gemini-nano"),
            instruction =
              Instruction(
                "You are a helpful assistant. Keep replies concise." +
                  if (canCallTools) " $TOOL_GUIDANCE" else ""
              ),
            tools =
              if (canCallTools) DeviceTools(applicationContext).generatedTools() else emptyList(),
          )
        runner = InMemoryRunner(agent = agent, appName = APP_NAME, sessionService = sessionService)
        addSystem(
          "Model ready. This is a multi-turn chat — try a question and then a follow-up. " +
            "Toggle \"Stream\" to compare streaming and non-streaming replies. " +
            if (canCallTools) "Ask about the battery or what device this is to see a tool call."
            else NO_TOOLS_HINT
        )
        runOnUiThread { inputEnabled = true }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        addSystem("On-device model unavailable on this device: ${e.message}")
      }
    }
  }

  private fun sendToAgent(text: String) {
    val activeRunner = runner ?: return
    val useStreaming = streaming
    add(ChatAuthor.USER, text)
    // Lock the input for the duration of the turn so turns can't interleave in the shared session.
    runOnUiThread { inputEnabled = false }

    scope.launch {
      try {
        val events =
          activeRunner.runAsync(
            userId = USER_ID,
            sessionId = SESSION_ID,
            newMessage = Content(role = Role.USER, parts = listOf(Part(text = text))),
            runConfig =
              RunConfig(
                streamingMode = if (useStreaming) StreamingMode.SSE else StreamingMode.NONE,
                // A small model can loop on a tool, and the input stays locked for the turn.
                maxLlmCalls = MAX_LLM_CALLS,
              ),
          )

        if (useStreaming) {
          // SSE mode: grow the reply bubble from partial deltas, then replace it with the
          // authoritative aggregated text from the final (non-partial) event.
          val partialReply = StringBuilder()
          var replyIndex = -1
          events.collect { event ->
            if (event.author != AGENT_NAME) return@collect
            val replyChunk = event.foldTextParts()
            val isPartial = event.partial
            runOnUiThread {
              if (isPartial) {
                if (replyChunk.isNotEmpty()) {
                  partialReply.append(replyChunk)
                  replyIndex = upsertBubble(replyIndex, partialReply.toString())
                }
              } else {
                val finalText = replyChunk.ifBlank { partialReply.toString() }.trim()
                if (finalText.isNotEmpty()) {
                  val unused = upsertBubble(replyIndex, finalText)
                }
                // Model call complete; reset so text after a tool call starts a new bubble.
                partialReply.setLength(0)
                replyIndex = -1
                event.activityLines().forEach(::addSystem)
              }
            }
          }
        } else {
          // Non-streaming mode: one aggregated event per model call, no partial chunks.
          events.collect { event ->
            if (event.author == AGENT_NAME && !event.partial) {
              val reply = event.foldTextParts().trim()
              if (reply.isNotEmpty()) add(ChatAuthor.AGENT, reply)
              event.activityLines().forEach(::addSystem)
            }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        addSystem("Error: ${e.message ?: e::class.simpleName}")
      } finally {
        runOnUiThread { inputEnabled = true }
      }
    }
  }

  /**
   * Returns whether [model] supports function calling; ML Kit rejects tool requests otherwise. A
   * failed check returns false so the example still runs without tools.
   */
  @OptIn(ExperimentalGenAiApi::class)
  private suspend fun supportsFunctionCalling(model: GenerativeModel): Boolean =
    try {
      Feature.FUNCTION_CALLING in model.getAvailableFeatures()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      false
    }

  /**
   * Adds the streaming reply bubble on first use or updates it in place, returning its index. Must
   * run on the UI thread.
   */
  private fun upsertBubble(index: Int, text: String): Int {
    if (index < 0) {
      messages.add(ChatMessage(ChatAuthor.AGENT, text, AGENT_NAME))
      return messages.lastIndex
    }
    messages[index] = messages[index].copy(text = text)
    return index
  }

  private fun add(author: ChatAuthor, text: String) {
    runOnUiThread { messages.add(ChatMessage(author, text, labelFor(author))) }
  }

  private fun labelFor(author: ChatAuthor): String =
    if (author == ChatAuthor.AGENT) AGENT_NAME else ""

  private fun addSystem(text: String) {
    runOnUiThread { messages.add(ChatMessage(ChatAuthor.SYSTEM, text)) }
  }

  private companion object {
    const val APP_NAME = "MlKitChatExample"
    const val USER_ID = "local-user"
    const val SESSION_ID = "local-session"
    const val AGENT_NAME = "mlkit_chat_agent"
    const val MAX_LLM_CALLS = 8
    const val TOOL_GUIDANCE =
      "Call get_battery_level when the user asks about the battery, and get_device_info when " +
        "they ask what device this is, then state the exact value the tool returned."
    const val NO_TOOLS_HINT =
      "Function calling support could not be confirmed, so the agent is running without tools. " +
        "Some devices offer function calling only through ML Kit's preview release stage, which " +
        "this example does not use."
  }
}
