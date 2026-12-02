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

@file:OptIn(ExperimentalLiveApi::class)

package com.google.adk.kt.examples.live

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalLiveApi
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.apps.App
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.RealtimeInput
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull

/**
 * A live agent with two streaming tools: one streams price alerts for a stock, the other watches
 * the caller's camera and reports when the number of people in view changes. The model stops either
 * one by calling `stopStreaming`.
 */
object LiveToolsAgent {

  /** Builds the agent on the live [model], counting people with the non-live [visionModel]. */
  fun create(model: Model, visionModel: Model): LlmAgent =
    LlmAgent(
      name = "video_streaming_agent",
      model = model,
      instruction =
        Instruction(
          """
          You are a monitoring agent. You can do video monitoring and stock price monitoring
          using the provided tools/functions.
          When users want to monitor a video stream, you can use monitorVideoStream to do
          that. When monitorVideoStream returns the alert, you should tell the users.
          When users want to monitor a stock price, you can use monitorStockPrice.
          CRITICAL: Only call the monitor tools (monitorVideoStream, monitorStockPrice) at
          most once per request. Once called, these tools run continuously in the
          background. Do NOT call them again to "poll" or "check" for updates. Instead,
          simply wait for the background tool to stream a new message/alert to you, and
          then report that alert to the user.
          If you need to stop a monitor, call stopStreaming. Only after stopping can you
          call the monitor tool again if needed.
          Don't ask too many questions. Don't be too talkative.
          """
            .trimIndent()
        ),
      tools = MonitorTools(visionModel).generatedTools(),
    )
}

/** Serves the agent over the ADK web API, so a browser can talk to it and share its camera. */
private class LiveToolsAgentCommand : CliktCommand(name = "live-tools-agent") {

  override fun help(context: Context): String =
    "Serves the live monitoring agent and the bundled dev UI on loopback, with no authentication."

  private val port: Int by
    option("--port", help = "Port to listen on.").int().default(AdkServerConfig.DEFAULT_PORT)

  override fun run() {
    // Live models are served from a region, not the global endpoint other examples use.
    val model =
      Gemini(
        name = "gemini-3.8-live",
        vertexCredentials = VertexCredentials(location = "us-central1"),
      )
    val visionModel =
      Gemini(name = "gemini-3.8-flash", vertexCredentials = VertexCredentials(location = "global"))
    val app = App(appName = "tools_agent", rootAgent = LiveToolsAgent.create(model, visionModel))
    println("Serving ${app.appName} at http://localhost:$port/dev-ui")
    AdkDevServer(AdkServerConfig.inMemory(app, port)).start(wait = true)
  }
}

fun main(args: Array<String>) {
  LiveToolsAgentCommand().main(args)
}

/** The agent's tools. In a live run, a tool that returns a Flow streams each value to the model. */
class MonitorTools(private val visionModel: Model) {

  /**
   * Starts a background monitor for the price of the given stock, which streams price alerts. Call
   * it only once: it keeps running, so do not call it again to check for updates.
   */
  @Tool
  fun monitorStockPrice(@Param("The stock symbol to monitor.") stockSymbol: String): Flow<String> =
    flow {
      // Mocked price changes: how long to wait, then the new price.
      for ((wait, price) in listOf(4 to 300, 4 to 400, 20 to 900, 20 to 500)) {
        delay(wait.seconds)
        emit("the price for $stockSymbol is $price")
      }
    }

  /**
   * Starts a background monitor for the video stream, which reports whenever the number of people
   * in view changes. Call it only once: it keeps running, so do not call it again to check for
   * updates.
   */
  @Tool
  fun monitorVideoStream(context: ToolContext): Flow<String> =
    context.liveRequests
      .mapNotNull { (it.input as? RealtimeInput.Video)?.blob }
      .filter { it.mimeType == "image/jpeg" }
      // Counting takes longer than the camera's frame interval, so count only the newest frame.
      .conflate()
      .map { countPeople(it) }
      // The first count is the starting point; after that, only a change is reported.
      .distinctUntilChanged()
      .drop(1)

  /** Stops the streaming function with the given name. */
  @Tool
  fun stopStreaming(@Param("The name of the streaming function to stop.") functionName: String) {
    // A live run handles this call itself, stopping the named tool, so this body never runs.
  }

  private suspend fun countPeople(frame: Blob): String {
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = Role.USER, parts = listOf(Part(inlineData = frame), COUNT_PROMPT))),
        config = GenerateContentConfig(systemInstruction = COUNT_INSTRUCTION),
      )
    return visionModel.generateContent(request, stream = false).last().content?.text()?.trim() ?: ""
  }

  companion object {
    private val COUNT_PROMPT =
      Part(text = "Count the number of people in this image. Just respond with a numeric number.")
    private val COUNT_INSTRUCTION =
      Content.fromText(
        Role.USER,
        "You are a helpful video analysis assistant. You can count the number of people in this " +
          "image or video. Just respond with a numeric number.",
      )
  }
}
