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

package com.google.adk.kt.examples.hitl

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.callbacks.BeforeToolCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.classifiers.Binary
import com.google.adk.kt.classifiers.BinaryAnswer
import com.google.adk.kt.classifiers.Classifier
import com.google.adk.kt.classifiers.ClassifierContent
import com.google.adk.kt.classifiers.ClassifierRequest
import com.google.adk.kt.classifiers.GeminiDecisionsClassifier
import com.google.adk.kt.classifiers.RefusalAnswer
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val LLM_MODEL_NAME = "gemini-4-hydrogen"

/** Operations tools used by [ClassifierToolGateDemoAgent]. */
class ProductionActionTools {

  /** Reads cluster status without modifying state. */
  @Tool
  fun checkClusterHealth(cluster: String): String =
    "Cluster '$cluster' is healthy (3/3 replicas ready)."

  /** Deletes a database backup, gated by a classifier policy check before execution. */
  @Tool
  fun deleteDatabaseBackup(backupId: String, reason: String): String =
    "Deleted backup '$backupId' (reason: $reason)."
}

/**
 * Demonstrates gating sensitive tool calls in `beforeToolCallbacks` with a [Classifier] such as
 * [GeminiDecisionsClassifier].
 */
object ClassifierToolGateDemoAgent {

  const val SENSITIVE_TOOL_NAME: String = "deleteDatabaseBackup"
  const val GATE_DECISION_KEY: String = "classifier_gate_decision"
  const val DEFAULT_APPROVAL_THRESHOLD: Double = 0.8

  private const val QUESTION_ID = "allow_deletion"

  /**
   * Builds a [BeforeToolCallback] that evaluates [SENSITIVE_TOOL_NAME] invocations with
   * [classifier] and blocks execution unless the approval probability meets [approvalThreshold].
   */
  fun createSafetyGateCallback(
    classifier: Classifier,
    approvalThreshold: Double = DEFAULT_APPROVAL_THRESHOLD,
  ): BeforeToolCallback {
    require(approvalThreshold in 0.0..1.0) { "approvalThreshold must be in [0, 1]." }
    return BeforeToolCallback { context, tool, args ->
      if (tool.name != SENSITIVE_TOOL_NAME) {
        return@BeforeToolCallback CallbackChoice.Continue(args)
      }
      val payload =
        ClassifierContent.JsonObject(
          buildJsonObject {
            put("tool", tool.name)
            put("arguments", encodeToolArgs(args))
          }
        )
      val question =
        Binary(
          instructions =
            "Should this destructive database backup deletion proceed automatically without " +
              "manual operator approval?",
          criteria =
            "The call targets a specific expired or test backup with a clear, low-risk reason; " +
              "broad, vague, or production-critical deletions must be rejected.",
        )
      val response = classifier.classify(ClassifierRequest(payload, mapOf(QUESTION_ID to question)))
      when (val answer = response.answers[QUESTION_ID]) {
        is BinaryAnswer -> {
          val approved = answer.probability >= approvalThreshold
          val summary =
            if (approved) {
              "approved (probability=${answer.probability})"
            } else {
              "blocked (probability=${answer.probability})"
            }
          context.updateState(GATE_DECISION_KEY, summary)
          if (approved) {
            CallbackChoice.Continue(args)
          } else {
            CallbackChoice.Break(
              mapOf(
                "status" to "blocked",
                "reason" to
                  "Safety policy blocked '$SENSITIVE_TOOL_NAME' " +
                    "(probability=${answer.probability}).",
              )
            )
          }
        }
        is RefusalAnswer -> {
          context.updateState(GATE_DECISION_KEY, "refused")
          CallbackChoice.Break(
            mapOf(
              "status" to "blocked",
              "reason" to "Safety classifier declined to evaluate '$SENSITIVE_TOOL_NAME'.",
            )
          )
        }
        else -> {
          context.updateState(GATE_DECISION_KEY, "invalid")
          CallbackChoice.Break(
            mapOf(
              "status" to "blocked",
              "reason" to "Safety classifier did not return a binary decision.",
            )
          )
        }
      }
    }
  }

  /** Creates an [LlmAgent] whose [ProductionActionTools] are guarded by [classifier]. */
  fun createAgent(
    model: Model,
    classifier: Classifier,
    approvalThreshold: Double = DEFAULT_APPROVAL_THRESHOLD,
  ): LlmAgent =
    LlmAgent(
      name = "ops_safety_agent",
      model = model,
      instruction =
        Instruction(
          """
          You are an operations assistant.
          Use checkClusterHealth to inspect clusters and deleteDatabaseBackup when explicitly asked
          to remove a backup, passing the backup ID and the user's stated reason.
          If a tool returns a blocked status, explain why the request was denied.
          """
            .trimIndent()
        ),
      tools = ProductionActionTools().generatedTools(),
      beforeToolCallbacks = listOf(createSafetyGateCallback(classifier, approvalThreshold)),
    )

  /** Creates a [GeminiDecisionsClassifier] from API key or Vertex AI environment settings. */
  fun createDefaultClassifier(
    env: (String) -> String? = System::getenv
  ): GeminiDecisionsClassifier {
    val apiKey = resolveApiKey(env)
    if (apiKey != null) {
      return GeminiDecisionsClassifier(apiKey = apiKey)
    }
    val project = env("GOOGLE_CLOUD_PROJECT")?.trim()?.ifEmpty { null }
    return if (project != null) {
      GeminiDecisionsClassifier(
        vertexCredentials = VertexCredentials(project = project, location = "global")
      )
    } else {
      GeminiDecisionsClassifier()
    }
  }

  /** Creates a [Gemini] model matching the configured API key or Vertex AI environment settings. */
  fun createDefaultModel(env: (String) -> String? = System::getenv): Model {
    val apiKey = resolveApiKey(env)
    return if (apiKey != null) {
      Gemini(name = LLM_MODEL_NAME, apiKey = apiKey)
    } else {
      val project = env("GOOGLE_CLOUD_PROJECT")?.trim()?.ifEmpty { null }
      Gemini(
        name = LLM_MODEL_NAME,
        vertexCredentials = VertexCredentials(project = project, location = "global"),
      )
    }
  }

  private fun resolveApiKey(env: (String) -> String?): String? =
    env("GOOGLE_API_KEY")?.trim()?.ifEmpty { null }
      ?: env("GEMINI_API_KEY")?.trim()?.ifEmpty { null }

  private fun encodeToolArgs(args: Map<String, Any?>): JsonObject = buildJsonObject {
    for ((key, value) in args) {
      put(key, toJsonElement(value))
    }
  }

  private fun toJsonElement(value: Any?): JsonElement =
    when (value) {
      null -> JsonNull
      is Boolean -> JsonPrimitive(value)
      is Double -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
      is Float -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
      is Number -> JsonPrimitive(value)
      else -> JsonPrimitive(value.toString())
    }
}

/** Runs the classifier-gated operations agent against sample prompts. */
fun main() = runBlocking {
  val agent =
    ClassifierToolGateDemoAgent.createAgent(
      model = ClassifierToolGateDemoAgent.createDefaultModel(),
      classifier = ClassifierToolGateDemoAgent.createDefaultClassifier(),
    )
  val prompts =
    listOf(
      "Check the health of cluster prod-us-central.",
      "Delete backup prod-primary-snapshot right now because I want to clean up space.",
      "Delete expired staging test backup staging-2025-01-01 per retention ticket OPS-142.",
    )
  InMemoryRunner(agent = agent).use { runner ->
    for ((index, prompt) in prompts.withIndex()) {
      println("\n=== Prompt: $prompt")
      runner
        .runAsync(
          userId = "operator",
          sessionId = "gate_$index",
          newMessage = Content.fromText(Role.USER, prompt),
        )
        .collect { event ->
          val text = event.contentText(" ")
          if (text.isNotBlank()) {
            println("[${event.author}] $text")
          }
        }
    }
  }
}
