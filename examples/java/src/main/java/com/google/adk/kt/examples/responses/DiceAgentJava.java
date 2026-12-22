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
import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.examples.chatcompletions.ChatCompletionsOpenAiDemoJava;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.Model;

/**
 * Dice and prime-checking agent shared by the Responses Java demos, with tools built by {@link
 * ReflectiveTools}; only the model differs.
 */
final class DiceAgentJava {

  static BaseAgent diceAgent(String name, Model model, String description) {
    ChatCompletionsOpenAiDemoJava.DiceTools tools = new ChatCompletionsOpenAiDemoJava.DiceTools();
    return LlmAgent.builder()
        .name(name)
        .model(model)
        .description(description)
        .instruction(
            """
            You are a helpful assistant that can roll dice and check whether numbers are prime.
            When asked to roll a die, call the rollDie tool with the integer number of sides. Never
            roll a die yourself.
            When asked to check primes, call the checkPrime tool once for each number. Never
            decide primality yourself.
            When asked to roll a die and then check the result, first call rollDie, wait for its
            result, then call checkPrime with that result. Always report the number you rolled.\
            """)
        .tools(
            ReflectiveTools.fromMethod(tools, "rollDie"),
            ReflectiveTools.fromMethod(tools, "checkPrime"))
        .build();
  }

  private DiceAgentJava() {}
}
