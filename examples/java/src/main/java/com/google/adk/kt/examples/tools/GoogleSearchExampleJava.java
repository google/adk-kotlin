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

package com.google.adk.kt.examples.tools;

import com.google.adk.kt.agents.BaseAgent;
import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.tools.GoogleSearchTool;

/** Example agent that answers factual questions with the {@code google_search} tool. */
public final class GoogleSearchExampleJava {

  public static final BaseAgent rootAgent =
      LlmAgent.builder()
          .name("google_search_example")
          .model(
              new Gemini(
                  "gemini-4-hydrogen", VertexCredentials.builder().location("global").build()))
          .instruction(
              "You are a helpful assistant. Use the google_search tool to answer factual or"
                  + " time-sensitive questions.")
          .tools(GoogleSearchTool.builder().build())
          .build();

  private GoogleSearchExampleJava() {}
}
