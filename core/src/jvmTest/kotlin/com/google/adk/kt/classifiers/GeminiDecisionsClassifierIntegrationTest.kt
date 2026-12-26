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

@file:OptIn(ExperimentalClassifierApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.models.VertexCredentials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue

class GeminiDecisionsClassifierIntegrationTest {

  private fun batchRequest(): ClassifierRequest =
    ClassifierRequest(
      input =
        ClassifierContent.JsonObject(
          buildJsonObject {
            put("subject", "Unauthorized charge on my credit card")
            put("body", "I see two duplicate charges from yesterday. Please refund one.")
          }
        ),
      questions =
        mapOf(
          "department" to
            Choice(
              instructions = "Pick the support department.",
              criteria =
                mapOf(
                  "billing" to "Charges, refunds, invoices, or payment errors.",
                  "technical" to "App crashes, login issues, or bugs.",
                ),
            ),
          "urgent" to
            Binary(
              instructions = "Does this involve unauthorized or duplicate billing?",
              criteria = "True when money was charged unexpectedly or duplicated.",
            ),
          "severity" to
            Score(
              instructions = "Rate customer impact severity.",
              criteria =
                listOf(
                  "Minor inconvenience with no financial impact.",
                  "Moderate issue requiring follow-up.",
                  "High impact involving unexpected billing or service loss.",
                ),
            ),
        ),
    )

  @Test
  fun liveDeveloperApiClassifiesBatchQuestions() = runBlocking<Unit> {
    val apiKey =
      System.getenv("GOOGLE_API_KEY")?.trim()?.ifEmpty { null }
        ?: System.getenv("GEMINI_API_KEY")?.trim()?.ifEmpty { null }
    assumeTrue("GOOGLE_API_KEY or GEMINI_API_KEY must be set", apiKey != null)

    val classifier = GeminiDecisionsClassifier(apiKey = apiKey)
    val response = classifier.classify(batchRequest())
    assertValidBatchResponse(response)
  }

  @Test
  fun liveVertexAiClassifiesBatchQuestions() = runBlocking<Unit> {
    val project = System.getenv("GOOGLE_CLOUD_PROJECT")?.trim()?.ifEmpty { null }
    val enterprise =
      System.getenv("GOOGLE_GENAI_USE_ENTERPRISE")?.trim()?.equals("true", ignoreCase = true) ==
        true ||
        System.getenv("GOOGLE_GENAI_USE_VERTEXAI")?.trim()?.equals("true", ignoreCase = true) ==
          true
    assumeTrue(
      "GOOGLE_CLOUD_PROJECT and enterprise mode must be set",
      project != null && enterprise,
    )

    val classifier =
      GeminiDecisionsClassifier(
        vertexCredentials = VertexCredentials(project = project, location = "global")
      )
    val response = classifier.classify(batchRequest())
    assertValidBatchResponse(response)
  }

  private fun assertValidBatchResponse(response: ClassifierResponse) {
    assertEquals(setOf("department", "urgent", "severity"), response.answers.keys)

    val choice = assertIs<ChoiceAnswer>(response.answers["department"])
    assertTrue(choice.choice in setOf("billing", "technical"))
    assertEquals(setOf("billing", "technical"), choice.probabilities.keys)
    assertTrue(choice.probabilities.values.all { it in 0.0..1.0 })
    choice.confidence?.let { assertTrue(it in 0.0..1.0) }

    val binary = assertIs<BinaryAnswer>(response.answers["urgent"])
    assertTrue(binary.probability in 0.0..1.0)
    binary.confidence?.let { assertTrue(it in 0.0..1.0) }

    val score = assertIs<ScoreAnswer>(response.answers["severity"])
    assertTrue(score.score in 0.0..2.0)
    assertEquals(setOf(0, 1, 2), score.probabilities.keys)
    assertTrue(score.probabilities.values.all { it in 0.0..1.0 })
    score.confidence?.let { assertTrue(it in 0.0..1.0) }
  }
}
