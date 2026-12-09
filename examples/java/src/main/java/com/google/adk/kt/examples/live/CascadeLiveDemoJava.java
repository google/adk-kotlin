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

package com.google.adk.kt.examples.live;

import com.google.adk.kt.agents.BaseAgent;
import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.CascadeLive;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.GeminiStt;
import com.google.adk.kt.models.GeminiTts;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.types.GenerateContentConfig;
import com.google.adk.kt.types.ThinkingConfig;
import com.google.adk.kt.types.ThinkingLevel;

/**
 * Holds the same spoken conversation as {@code LiveAgentDemoJava}, but with a text model: {@link
 * CascadeLive} transcribes speech with {@link GeminiStt} and speaks replies with {@link GeminiTts}.
 * Talking over the agent interrupts its reply. Use headphones because there is no echo
 * cancellation.
 */
public final class CascadeLiveDemoJava {

  public static void main(String[] args) {
    // The text model and both speech stages are served from the global endpoint.
    VertexCredentials vertex = VertexCredentials.builder().location("global").build();
    BaseAgent agent =
        LlmAgent.builder()
            .name("cascade_assistant")
            .model(
                CascadeLive.builder()
                    .model(new Gemini("gemini-4-hydrogen", vertex))
                    .stt(new GeminiStt(new Gemini("gemini-3.5-transcribe-live", vertex)))
                    .tts(new GeminiTts(new Gemini("gemini-3.8-flash-lite-tts", vertex)))
                    .build())
            .instruction(
                "You are a friendly assistant in a voice conversation. Keep replies short. Call"
                    + " getWeather for any question about the weather.")
            // The default HIGH thinking would delay every spoken reply.
            .generateContentConfig(
                GenerateContentConfig.builder()
                    .thinkingConfig(
                        ThinkingConfig.builder().thinkingLevel(ThinkingLevel.LOW).build())
                    .build())
            .tools(ReflectiveTools.fromMethod(new LiveAgentDemoJava.WeatherTools(), "getWeather"))
            .build();
    // The model clients' HTTP threads would otherwise keep the JVM up for about a minute.
    System.exit(LiveAgentDemoJava.converse(agent, "cascade_live_demo"));
  }

  private CascadeLiveDemoJava() {}
}
