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

package com.google.adk.kt.examples.live

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A live agent whose streaming tool talks to two audiences: each [Event] it emits goes straight to
 * the caller, and each other value goes to the model as a result. The model stops it by calling
 * `stopStreaming`.
 */
object LiveStreamingToolEvents {

  /** Builds the agent on the live [model]. */
  fun create(model: Model): LlmAgent =
    LlmAgent(
      name = "streaming_tool_events_agent",
      model = model,
      instruction =
        Instruction(
          """
          You are a monitoring agent. You can monitor a stock price using
          monitorStockPrice.
          CRITICAL: Only call monitorStockPrice at most once per request. Once
          called, it runs continuously in the background. Do NOT call it again to
          "poll" or "check" for updates. Simply wait for it to stream a new price
          alert to you, and then report that alert to the user.
          If you need to stop the monitor, call stopStreaming.
          Don't ask too many questions. Don't be too talkative.
          """
            .trimIndent()
        ),
      tools = StockFeedTools().generatedTools(),
    )
}

/** Serves the agent over the ADK web API, so a browser can talk to it. */
private class LiveStreamingToolEventsCommand : CliktCommand(name = "live-streaming-tool-events") {

  override fun help(context: Context): String =
    "Serves the live stock monitoring agent and the bundled dev UI on loopback, with no " +
      "authentication."

  private val port: Int by
    option("--port", help = "Port to listen on.").int().default(AdkServerConfig.DEFAULT_PORT)

  override fun run() {
    // Live models are served from a region, not the global endpoint other examples use.
    val model =
      Gemini(
        name = "gemini-3.8-live",
        vertexCredentials = VertexCredentials(location = "us-central1"),
      )
    val app =
      App(appName = "streaming_tool_events", rootAgent = LiveStreamingToolEvents.create(model))
    println("Serving ${app.appName} at http://localhost:$port/dev-ui")
    AdkDevServer(AdkServerConfig.inMemory(app, port)).start(wait = true)
  }
}

fun main(args: Array<String>) {
  LiveStreamingToolEventsCommand().main(args)
}

/** The agent's tools. */
class StockFeedTools {

  /**
   * Starts a background monitor for the price of the given stock, which streams price alerts. Call
   * it only once: it keeps running, so do not call it again to check for updates.
   */
  @Tool(name = "monitorStockPrice")
  fun monitorStockFeed(@Param("The stock symbol to monitor.") stockSymbol: String): Flow<Any> =
    flow {
      // An Event skips the model, so status chatter costs no model turn and cannot derail it.
      emit(message("Connected to the $stockSymbol price feed."))

      // Any other value reaches the model as a function response, and the model reports it.
      delay(4.seconds)
      emit("the price for $stockSymbol is 300")

      emit(message("Trading is getting busy, prices are moving fast."))

      delay(4.seconds)
      emit("the price for $stockSymbol is 400")

      // Each value has one audience, so narrating and reporting at the same moment is two emits.
      delay(10.seconds)
      emit("the price for $stockSymbol is 900")
      emit(message("That is my last $stockSymbol update for now."))
    }

  /** Stops the streaming function with the given name. */
  @Tool(name = "stopStreaming")
  fun stopStockFeed(@Param("The name of the streaming function to stop.") functionName: String) {
    // A live run intercepts stopStreaming and stops the named tool, so this body never runs.
  }

  /**
   * An event carrying only [text]; a live run delivers it to the caller alone, filling in its
   * author, branch, and invocation id.
   */
  private fun message(text: String): Event = Event(content = Content.fromText(Role.USER, text))
}
