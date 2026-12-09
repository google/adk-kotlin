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

@file:OptIn(ExperimentalCascadeLiveApi::class)

package com.google.adk.kt.examples.live

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.models.CascadeLive
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.GeminiStt
import com.google.adk.kt.models.GeminiTts
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ThinkingLevel
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

/**
 * Holds the same spoken conversation as `LiveAgentDemo`, but with a text model: [CascadeLive]
 * transcribes speech with [GeminiStt] and speaks replies with [GeminiTts]. Talking over the agent
 * interrupts its reply. Use headphones because there is no echo cancellation.
 */
fun main(): Unit = runBlocking {
  // The text model and both speech stages are served from the global endpoint.
  val vertex = VertexCredentials(location = "global")
  val agent =
    LlmAgent(
      name = "cascade_assistant",
      model =
        CascadeLive(
          model = Gemini(name = "gemini-4-hydrogen", vertexCredentials = vertex),
          stt = GeminiStt(Gemini(name = "gemini-3.5-transcribe-live", vertexCredentials = vertex)),
          tts = GeminiTts(Gemini(name = "gemini-3.8-flash-lite-tts", vertexCredentials = vertex)),
        ),
      instruction =
        Instruction(
          "You are a friendly assistant in a voice conversation. Keep replies short. Call " +
            "getWeather for any question about the weather."
        ),
      tools = WeatherTools().generatedTools(),
      // The default HIGH thinking would delay every spoken reply.
      generateContentConfig =
        GenerateContentConfig(thinkingConfig = ThinkingConfig(thinkingLevel = ThinkingLevel.LOW)),
    )
  // The model clients' HTTP threads would otherwise keep the JVM up for about a minute.
  exitProcess(holdVoiceConversation(agent, appName = "cascade_live_demo"))
}
