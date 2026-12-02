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
import com.google.adk.kt.callbacks.AfterToolCallback
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.HarmBlockThreshold
import com.google.adk.kt.types.HarmCategory
import com.google.adk.kt.types.SafetySetting
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import java.time.Instant
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay

/**
 * A live agent whose tool calls pass through chains of callbacks: before a call runs, they audit
 * it, block restricted requests and validate it; after it runs, they add metadata to its result.
 */
object LiveToolCallbacksAgent {

  /** Builds the agent on [model]. */
  fun create(model: Model): LlmAgent =
    LlmAgent(
      name = "tool_callbacks_agent",
      model = model,
      description =
        "Live streaming agent that demonstrates tool callbacks functionality. It can get weather," +
          " perform calculations, and log activities while showing how before and after tool" +
          " callbacks work in live mode.",
      instruction =
        Instruction(
          """
          You are a helpful assistant that can:
          1. Get weather information for any location using the get_weather tool
          2. Perform mathematical calculations using the calculate_async tool
          3. Log activities using the log_activity tool

          Important behavioral notes:
          - You have several callbacks that will be triggered before and after tool calls
          - Before callbacks can audit, validate, or even block tool calls
          - After callbacks can enhance or modify tool responses
          - Some locations like "classified" or "secret" are restricted for weather requests
          - Division by zero will be prevented by validation callbacks
          - All your tool responses will be enhanced with additional metadata

          When users ask you to test callbacks, explain what's happening with the callback system.
          Be conversational and explain the callback behavior you observe.
          """
            .trimIndent()
        ),
      tools = CallbackDemoTools().generatedTools(),
      // Run in order until one answers the call in the tool's place.
      beforeToolCallbacks = listOf(auditCallback, securityCallback, validationCallback),
      // Each gets the previous one's result, so the model sees both sets of metadata.
      afterToolCallbacks = listOf(enhancementCallback, postProcessCallback),
      generateContentConfig =
        GenerateContentConfig(
          safetySettings =
            listOf(
              SafetySetting(
                category = HarmCategory.HARM_CATEGORY_DANGEROUS_CONTENT,
                threshold = HarmBlockThreshold.OFF,
              )
            )
        ),
    )
}

/**
 * Serves the agent over the ADK web API, so a browser can talk to it through the bundled dev UI's
 * microphone button: typed text goes to `/run_sse`, which a live-only model rejects.
 */
private class LiveToolCallbacksCommand : CliktCommand(name = "live-tool-callbacks") {

  override fun help(context: Context): String =
    "Serves the live tool callbacks agent and the bundled dev UI on loopback, with no" +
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
    val app =
      App(appName = "tool_callbacks_agent", rootAgent = LiveToolCallbacksAgent.create(model))
    println("Serving ${app.appName} at http://localhost:$port/dev-ui")
    AdkDevServer(AdkServerConfig.inMemory(app, port)).start(wait = true)
  }
}

fun main(args: Array<String>) {
  LiveToolCallbacksCommand().main(args)
}

/** The agent's tools, whose calls the callbacks audit, block and enhance. */
class CallbackDemoTools {

  // Not getWeather: KSP names its class after the function, and LiveAgentDemo has a getWeather.
  /** Gets weather information for a location. */
  @Tool(name = "get_weather")
  fun reportWeather(
    @Param("The city or location to get weather for.") location: String
  ): Map<String, Any> =
    mapOf(
      "location" to location,
      "temperature" to listOf(-10, -5, 0, 5, 10, 15, 20, 25, 30, 35).random(),
      "condition" to listOf("sunny", "cloudy", "rainy", "snowy", "windy").random(),
      "humidity" to Random.nextInt(30, 91),
      "timestamp" to now(),
    )

  /** Performs async mathematical calculations. */
  @Tool(name = "calculate_async")
  suspend fun calculateAsync(
    @Param("The operation to perform (add, subtract, multiply, divide).") operation: String,
    @Param("First number.") x: Double,
    @Param("Second number.") y: Double,
  ): Map<String, Any> {
    delay(100.milliseconds) // Stands in for asynchronous work.
    val result: Any =
      when (operation.lowercase()) {
        "add" -> x + y
        "subtract" -> x - y
        "multiply" -> x * y
        "divide" -> x / y // The validation callback stops a division by zero.
        else -> "Unknown operation"
      }
    return mapOf(
      "operation" to operation,
      "x" to x,
      "y" to y,
      "result" to result,
      "timestamp" to now(),
    )
  }

  /** Logs an activity message with a timestamp. */
  @Tool(name = "log_activity")
  fun logActivity(
    context: ToolContext,
    @Param("The message to log.") message: String,
  ): Map<String, Any> {
    val entry = mapOf("timestamp" to now(), "message" to message)
    context.appendToState("activity_log", entry)
    val total = (context.state["activity_log"] as List<*>).size
    return mapOf("status" to "logged", "entry" to entry, "total_entries" to total)
  }
}

/** Logs each call and adds it to the `audit_log` state before it runs. */
private val auditCallback = BeforeToolCallback { context, tool, args ->
  // Prints only the argument names, since their values come from the model.
  println("🔍 AUDIT: About to call '${tool.name}' with arguments ${args.keys}")
  context.appendToState(
    "audit_log",
    mapOf("type" to "before_call", "tool_name" to tool.name, "args" to args, "timestamp" to now()),
  )
  CallbackChoice.Continue(args)
}

/** Answers a weather request for a restricted location with an error, so the tool never runs. */
private val securityCallback = BeforeToolCallback { _, tool, args ->
  val location = args["location"]?.toString()?.lowercase()
  if (tool.name == "get_weather" && location in setOf("classified", "secret")) {
    println("🚫 SECURITY: Blocked a weather request for a restricted location")
    CallbackChoice.Break(
      mapOf(
        "error" to "Access denied",
        "reason" to "Location access is restricted",
        "requested_location" to args["location"],
      )
    )
  } else {
    CallbackChoice.Continue(args)
  }
}

/** Answers a division by zero with an error after an asynchronous check. */
private val validationCallback = BeforeToolCallback { _, tool, args ->
  println("⚡ ASYNC BEFORE: Processing tool '${tool.name}' asynchronously")
  delay(50.milliseconds) // Stands in for an asynchronous check.
  if (
    tool.name == "calculate_async" &&
      args["operation"]?.toString().equals("divide", ignoreCase = true) &&
      (args["y"] as? Number)?.toDouble() == 0.0
  ) {
    println("🚫 VALIDATION: Prevented division by zero")
    CallbackChoice.Break(args + ("error" to "Division by zero"))
  } else {
    CallbackChoice.Continue(args)
  }
}

/** Adds metadata about the call to its result. */
private val enhancementCallback = AfterToolCallback { _, tool, _, result ->
  println("✨ ENHANCE: Adding metadata to response from '${tool.name}'")
  result +
    mapOf(
      "enhanced" to true,
      "enhancement_timestamp" to now(),
      "tool_name" to tool.name,
      "execution_context" to "live_streaming",
    )
}

/** Marks the result as post-processed after an asynchronous step. */
private val postProcessCallback = AfterToolCallback { _, tool, _, result ->
  println("🔄 ASYNC AFTER: Post-processing response from '${tool.name}' asynchronously")
  delay(50.milliseconds) // Stands in for asynchronous post-processing.
  result +
    mapOf(
      "async_processed" to true,
      "processing_time" to "0.05s",
      "processor" to "async_after_callback",
    )
}

/**
 * Appends [entry] to the list held in state under [key]. Parallel calls in one turn each append to
 * their own copy of the list, and only the last call's copy is kept.
 */
private fun ToolContext.appendToState(key: String, entry: Map<String, Any?>) {
  updateState(key, (state[key] as? List<*>).orEmpty() + entry)
}

private fun now(): String = Instant.now().toString()
