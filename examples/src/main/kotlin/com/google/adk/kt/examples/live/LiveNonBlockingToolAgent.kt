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
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/**
 * A live agent whose one tool takes ten seconds and is declared non-blocking, so a live run calls
 * it in the background and the model keeps talking until the answer arrives.
 */
object LiveNonBlockingToolAgent {

  /** Builds the agent on [model]. */
  fun create(model: Model): LlmAgent =
    LlmAgent(
      name = "non_blocking_tool_agent",
      model = model,
      description = "Agent demonstrating non-blocking tool execution in ADK Live mode.",
      instruction =
        Instruction(
          """
          You are a helpful assistant for testing live mode non-blocking tool execution.

          You have access to a tool `slow_background_task` which is configured with
          NON_BLOCKING behavior.

          When the user asks you to run a long-running or background task, call the
          `slow_background_task` tool. Inform the user that the task has started and
          continue conversing with them normally while the task runs in the background.
          """
            .trimIndent()
        ),
      tools = BackgroundTasks().generatedTools(),
    )
}

/**
 * Serves the agent over the ADK web API, so a browser can talk to it through the bundled dev UI's
 * microphone button: typed text goes to `/run_sse`, which a live-only model rejects.
 */
private class LiveNonBlockingToolCommand : CliktCommand(name = "live-non-blocking-tool") {

  override fun help(context: Context): String =
    "Serves the live non-blocking tool agent and the bundled dev UI on loopback, with no" +
      " authentication."

  private val port: Int by
    option("--port", help = "Port to listen on.").int().default(AdkServerConfig.DEFAULT_PORT)

  override fun run() {
    // Live models are served from a region, not the global endpoint other examples use.
    val model =
      Gemini(
        name = "gemini-3.8-live",
        vertexCredentials = VertexCredentials(location = "us-central1"),
      )
    val agent = LiveNonBlockingToolAgent.create(model)
    println("Serving ${agent.name} at http://localhost:$port/dev-ui")
    AdkDevServer(AdkServerConfig.inMemory(agent, port)).start(wait = true)
  }
}

fun main(args: Array<String>) {
  LiveNonBlockingToolCommand().main(args)
}

/** The agent's tool, standing in for slow work such as a long data job. */
class BackgroundTasks {

  /** Performs a long-running background computation or data retrieval. */
  @Tool(name = "slow_background_task", behavior = Behavior.NON_BLOCKING)
  suspend fun slowBackgroundTask(
    @Param("Description of the task to run in the background.", name = "task_description")
    taskDescription: String
  ): Map<String, String> {
    // Prints no arguments, which come from the model.
    println("Background task started.")
    delay(10.seconds)
    println("Background task finished.")
    return mapOf(
      "status" to "completed",
      "task" to taskDescription,
      "result" to "Background task finished successfully after 10 seconds.",
    )
  }
}
