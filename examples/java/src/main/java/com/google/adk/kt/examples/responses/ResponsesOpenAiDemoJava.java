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

package com.google.adk.kt.examples.responses;

import com.google.adk.kt.agents.BaseAgent;
import com.google.adk.kt.models.openai.Responses;

/**
 * Java port of the Responses OpenAI demo. {@link Responses} needs {@code OPENAI_API_KEY} unless
 * {@code OPENAI_BASE_URL} points at a server that takes no key; set {@code OPENAI_MODEL} for
 * another model.
 */
public final class ResponsesOpenAiDemoJava {

  private static final String DEFAULT_MODEL = "gpt-4.1";

  public static final BaseAgent rootAgent = rootAgent();

  private static BaseAgent rootAgent() {
    String model = System.getenv("OPENAI_MODEL");
    return DiceAgentJava.diceAgent(
        "openai_responses_agent",
        new Responses(model == null || model.isBlank() ? DEFAULT_MODEL : model),
        "A hello-world agent powered by an OpenAI model via the Responses API that rolls dice and"
            + " checks whether numbers are prime.");
  }

  private ResponsesOpenAiDemoJava() {}
}
