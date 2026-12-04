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
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.HarmBlockThreshold
import com.google.adk.kt.types.HarmCategory
import com.google.adk.kt.types.PrebuiltVoiceConfig
import com.google.adk.kt.types.SafetySetting
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.VoiceConfig
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import kotlin.math.sqrt

/**
 * A live root agent that answers weather questions itself and hands the call over to `roll_agent`
 * for dice and to `prime_agent` for prime numbers. Each agent has its own voice, so a hand-over
 * changes the voice you hear.
 */
object LiveMultiAgent {

  /** Builds the root agent with its two sub-agents. */
  fun create(): LlmAgent =
    LlmAgent(
      name = "root_agent",
      model = liveModel(voiceName = "Zephyr"),
      instruction =
        withPersona(
          """
          You are a helpful assistant that can check the weather, roll dice and check if numbers
          are prime.
          You can check the weather on your own.
          You delegate rolling dice tasks to the roll_agent and prime checking tasks to the
          prime_agent.
          Follow these steps:
          1. If the user asks to roll a die, delegate to the roll_agent.
          2. If the user asks to check primes, delegate to the prime_agent.
          3. If the user asks to roll a die and then check if the result is prime, call
             roll_agent first, then pass the result to prime_agent.
          Always clarify the results before proceeding.
          """
        ),
      subAgents = listOf(rollAgent(), primeAgent()),
      tools = RootAgentTools().generatedTools(),
      generateContentConfig = safetyConfig(),
    )
}

/**
 * Serves the agents over the ADK web API, so a browser can talk to them through the bundled dev
 * UI's microphone button: typed text goes to `/run_sse`, which a live-only model rejects.
 */
private class LiveMultiAgentCommand : CliktCommand(name = "live-multi-agent") {

  override fun help(context: Context): String =
    "Serves the live multi-agent app and the bundled dev UI on loopback, with no authentication."

  private val port: Int by
    option("--port", help = "Port to listen on.").int().default(AdkServerConfig.DEFAULT_PORT)

  override fun run() {
    val app = App(appName = "multi_agent", rootAgent = LiveMultiAgent.create())
    println("Serving ${app.appName} at http://localhost:$port/dev-ui")
    AdkDevServer(AdkServerConfig.inMemory(app, port)).start(wait = true)
  }
}

fun main(args: Array<String>) {
  LiveMultiAgentCommand().main(args)
}

/** The root agent's tool. */
class RootAgentTools {

  /** Returns the current weather. */
  @Tool(name = "get_current_weather")
  fun getCurrentWeather(@Param("The city to get the weather for.") location: String): String =
    if (location == "New York") "Sunny" else "Raining"
}

// KSP names a tool class after its function; LiveSingleAgent has rollDie and checkPrime.
/** The roll agent's tool. */
class RollAgentTools {

  /** Rolls a die and returns the rolled result. */
  @Tool(name = "roll_die")
  fun roll(@Param("The integer number of sides the die has.") sides: Int): Int = (1..sides).random()
}

/** The prime agent's tool. */
class PrimeAgentTools {

  /** Checks which of the given numbers are prime. */
  @Tool(name = "check_prime")
  fun checkPrimes(@Param("The list of numbers to check.") nums: List<Int>): String {
    val primes =
      nums.distinct().filter { n -> n > 1 && (2..sqrt(n.toDouble()).toInt()).none { n % it == 0 } }
    if (primes.isEmpty()) return "No prime numbers found."
    return "${primes.joinToString()} are prime numbers."
  }
}

private fun rollAgent(): LlmAgent =
  LlmAgent(
    name = "roll_agent",
    model = liveModel(voiceName = "Kore"),
    description = "Handles rolling dice of different sizes.",
    instruction =
      withPersona(
        """
        You are responsible for rolling dice based on the user's request.
        When asked to roll a die, you must call the roll_die tool with the number of sides as an
        integer.
        """
      ),
    tools = RollAgentTools().generatedTools(),
    generateContentConfig = safetyConfig(),
  )

private fun primeAgent(): LlmAgent =
  LlmAgent(
    name = "prime_agent",
    model = liveModel(voiceName = "Puck"),
    description = "Handles checking if numbers are prime.",
    instruction =
      withPersona(
        """
        You are responsible for checking whether numbers are prime.
        When asked to check primes, you must call the check_prime tool with a list of integers.
        Never attempt to determine prime numbers manually.
        Return the prime number results to the root agent.
        """
      ),
    tools = PrimeAgentTools().generatedTools(),
    generateContentConfig = safetyConfig(),
  )

/** A live model that speaks in the prebuilt voice [voiceName] on each connection it opens. */
private fun liveModel(voiceName: String): Gemini =
  Gemini(
    name = "gemini-3.8-live",
    // Live models are served from a region, not the global endpoint other examples use.
    vertexCredentials = VertexCredentials(location = "us-central1"),
    speechConfig =
      SpeechConfig(voiceConfig = VoiceConfig(prebuiltVoiceConfig = PrebuiltVoiceConfig(voiceName))),
  )

/** Starts [instruction] with the persona: no app-wide instruction reaches a live connection. */
private fun withPersona(instruction: String): Instruction =
  Instruction(
    "You are DicePrimeBot, ready to roll dice and check prime numbers.\n\n" +
      instruction.trimIndent()
  )

/** Turns off blocking for dangerous content, which dice rolls can falsely trigger. */
private fun safetyConfig(): GenerateContentConfig =
  GenerateContentConfig(
    safetySettings =
      listOf(
        SafetySetting(
          category = HarmCategory.HARM_CATEGORY_DANGEROUS_CONTENT,
          threshold = HarmBlockThreshold.OFF,
        )
      )
  )
