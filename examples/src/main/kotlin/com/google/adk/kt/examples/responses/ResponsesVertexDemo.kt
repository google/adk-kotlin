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
import com.google.adk.kt.types.HttpOptions
import com.google.auth.oauth2.GoogleCredentials

/**
 * Example agent calling Vertex AI's OpenAI-compatible Responses endpoint with Application Default
 * Credentials. Enable Grok on its Vertex AI Model Garden card, then set `GOOGLE_CLOUD_PROJECT`; the
 * model defaults to `xai/grok-4.6` (override with `RESPONSES_MODEL`).
 */
object ResponsesVertexDemo {
  private const val DEFAULT_MODEL = "xai/grok-4.6"

  private val project: String? = System.getenv("GOOGLE_CLOUD_PROJECT")?.ifBlank { null }

  private val credentials by lazy {
    GoogleCredentials.getApplicationDefault()
      .createScoped("https://www.googleapis.com/auth/cloud-platform")
  }

  @JvmField
  val rootAgent: LlmAgent =
    diceAgent(
      name = "responses_vertex_demo",
      model =
        Responses(
          name = System.getenv("RESPONSES_MODEL")?.ifBlank { null } ?: DEFAULT_MODEL,
          httpOptions =
            HttpOptions(
              baseUrl =
                "https://aiplatform.googleapis.com/v1/projects/$project/locations/global/" +
                  "endpoints/openapi"
            ),
        ) {
          // Checked on use so the agent loads without it.
          checkNotNull(project) { "Set GOOGLE_CLOUD_PROJECT." }
          credentials.refreshIfExpired()
          credentials.accessToken.tokenValue
        },
      description =
        "A hello-world agent calling a Vertex AI model via the Responses API that rolls dice and " +
          "checks whether numbers are prime.",
    )
}
