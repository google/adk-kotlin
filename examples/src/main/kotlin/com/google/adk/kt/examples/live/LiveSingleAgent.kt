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
import com.github.ajalt.clikt.core.Context as CliktContext
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.apps.App
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.HarmBlockThreshold
import com.google.adk.kt.types.HarmCategory
import com.google.adk.kt.types.SafetySetting
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import kotlin.math.sqrt

/**
 * A live voice agent that rolls dice and checks which numbers are prime, calling a tool for each.
 * Every roll is kept in the session state under `rolls`.
 */
object LiveSingleAgent {

  /** Builds the agent on [model]. */
  fun create(model: Model): LlmAgent =
    LlmAgent(
      name = "roll_dice_agent",
      model = model,
      description = "hello world agent that can roll a dice of 6 sides and check prime numbers.",
      instruction =
        Instruction(
          """
          You roll dice and answer questions about the outcome of the dice rolls.
          You can roll dice of different sizes. When the user doesn't specify the number of
          sides, you should assume 6 sides.
          You can use multiple tools in parallel by calling functions in parallel (in one
          request and in one round).
          It is ok to discuss previous dice rolls, and comment on the dice rolls.
          When you are asked to roll a die, you must call the roll_die tool with the number of
          sides. Be sure to pass in an integer. Do not pass in a string.
          You should never roll a die on your own.
          When checking prime numbers, call the check_prime tool with a list of integers. Be
          sure to pass in a list of integers. You should never pass in a string.
          You should not check prime numbers before calling the tool.
          When you are asked to roll a die and check prime numbers, you should always make the
          following two function calls:
          1. You should first call the roll_die tool to get a roll. Wait for the function
             response before calling the check_prime tool.
          2. After you get the function response from roll_die tool, you should call the
             check_prime tool with the roll_die result.
            2.1 If user asks you to check primes based on previous rolls, make sure you include
                the previous rolls in the list.
          3. When you respond, you must include the roll_die result from step 1.
          You should always perform the previous 3 steps when asking for a roll and checking
          prime numbers.
          You should not rely on the previous history on prime results.
          """
            .trimIndent()
        ),
      tools = DiceTools().generatedTools(),
      generateContentConfig =
        GenerateContentConfig(
          safetySettings =
            listOf(
              // Avoids false alarms about rolling dice.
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
private class LiveSingleAgentCommand : CliktCommand(name = "live-single-agent") {

  override fun help(context: CliktContext): String =
    "Serves the live dice agent and the bundled dev UI on loopback, with no authentication."

  private val port: Int by
    option("--port", help = "Port to listen on.").int().default(AdkServerConfig.DEFAULT_PORT)

  override fun run() {
    // Live models are served from a region, not the global endpoint other examples use.
    val model =
      Gemini(
        name = "gemini-3.8-live",
        vertexCredentials = VertexCredentials(location = "us-central1"),
      )
    val app = App(appName = "single_agent", rootAgent = LiveSingleAgent.create(model))
    println("Serving ${app.appName} at http://localhost:$port/dev-ui")
    AdkDevServer(AdkServerConfig.inMemory(app, port)).start(wait = true)
  }
}

fun main(args: Array<String>) {
  LiveSingleAgentCommand().main(args)
}

/** The dice agent's tools. */
class DiceTools {

  /** Rolls a die and returns the rolled result. */
  @Tool(name = "roll_die")
  fun rollDie(
    context: Context,
    @Param("The integer number of sides the die has.") sides: Int,
  ): Int {
    val result = (1..sides).random()
    val rolls = context.state["rolls"] as? List<*> ?: emptyList<Any>()
    context.updateState("rolls", rolls + result)
    return result
  }

  /** Checks which of the given numbers are prime. */
  @Tool(name = "check_prime")
  fun checkPrime(@Param("The list of numbers to check.") nums: List<Int>): String {
    val primes =
      nums.distinct().filter { n -> n > 1 && (2..sqrt(n.toDouble()).toInt()).none { n % it == 0 } }
    if (primes.isEmpty()) return "No prime numbers found."
    return "${primes.joinToString()} are prime numbers."
  }
}
