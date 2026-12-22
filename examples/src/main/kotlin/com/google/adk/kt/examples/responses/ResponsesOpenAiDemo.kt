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

package com.google.adk.kt.examples.responses

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.models.openai.Responses

/**
 * Example agent on an OpenAI model through the Responses API. [Responses] needs `OPENAI_API_KEY`
 * unless `OPENAI_BASE_URL` points at a server that takes no key. Set `OPENAI_MODEL` for another
 * model.
 */
object ResponsesOpenAiDemo {
  private const val DEFAULT_MODEL = "gpt-4.1"

  @JvmField
  val rootAgent: LlmAgent =
    diceAgent(
      name = "openai_responses_agent",
      model = Responses(name = System.getenv("OPENAI_MODEL")?.ifBlank { null } ?: DEFAULT_MODEL),
      description =
        "A hello-world agent powered by an OpenAI model via the Responses API that rolls dice " +
          "and checks whether numbers are prime.",
    )
}
