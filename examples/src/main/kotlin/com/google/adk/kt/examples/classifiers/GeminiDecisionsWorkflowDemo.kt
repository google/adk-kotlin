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

package com.google.adk.kt.examples.classifiers

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.classifiers.Binary
import com.google.adk.kt.classifiers.BinaryAnswer
import com.google.adk.kt.classifiers.Choice
import com.google.adk.kt.classifiers.ChoiceAnswer
import com.google.adk.kt.classifiers.Classifier
import com.google.adk.kt.classifiers.ClassifierNode
import com.google.adk.kt.classifiers.ClassifierRequest
import com.google.adk.kt.classifiers.ClassifierResponse
import com.google.adk.kt.classifiers.GeminiDecisionsClassifier
import com.google.adk.kt.classifiers.RefusalAnswer
import com.google.adk.kt.classifiers.Score
import com.google.adk.kt.classifiers.ScoreAnswer
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.emit
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.runBlocking

private const val LLM_MODEL_NAME = "gemini-4-hydrogen"
private const val URGENCY_KEY = "urgency_answer"

/**
 * Demonstrates [GeminiDecisionsClassifier] batch classification (`Choice`, `Binary`, and `Score`
 * questions in a single request) and [ClassifierNode] workflow routing.
 */
object GeminiDecisionsWorkflowDemo {

  /** Creates a [GeminiDecisionsClassifier] from API key or Vertex AI environment settings. */
  fun createClassifier(env: (String) -> String? = System::getenv): GeminiDecisionsClassifier {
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
  fun createModel(env: (String) -> String? = System::getenv): Model {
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

  /**
   * Classifies [ticket] in a single batch call asking a [Choice], a [Binary], and a [Score]
   * question together.
   */
  suspend fun classifySupportTicket(classifier: Classifier, ticket: String): ClassifierResponse {
    val questions =
      mapOf(
        "team" to
          Choice(
            instructions = "Which support team should handle this ticket?",
            criteria =
              mapOf(
                "billing" to "Invoices, refunds, or subscription charges",
                "technical" to "API errors, outages, or product bugs",
                "general" to "Account questions and anything else",
              ),
          ),
        "urgent" to
          Binary(
            instructions = "Does this ticket describe an active production outage or blocker?",
            criteria = "Production traffic is failing or core customer workflows are blocked.",
          ),
        "severity" to
          Score(
            instructions = "Rate the customer impact severity.",
            criteria =
              listOf(
                "Informational question or cosmetic issue",
                "Minor degradation with a workaround",
                "Major feature impaired for multiple users",
                "Complete production outage",
              ),
          ),
      )
    return classifier.classify(ClassifierRequest(ticket, questions))
  }

  /**
   * Builds a multi-branch [Workflow] routed by [ClassifierNode] instances backed by [classifier].
   */
  fun createWorkflow(classifier: Classifier, model: Model): Workflow {
    val triage =
      ClassifierNode(
        name = "triage",
        classifier = classifier,
        question =
          Choice(
            instructions = "Which team should handle this support ticket?",
            criteria =
              mapOf(
                "billing" to "Invoices, refunds, or subscription charges",
                "technical" to "Bugs, errors, outages, or API problems",
                "general" to "Product questions and anything else",
              ),
          ),
        answerKey = "triage_answer",
      )
    val isUrgent =
      ClassifierNode(
        name = "is_urgent",
        classifier = classifier,
        question = Binary("Is this an outage, or does it block the customer's production use?"),
        threshold = 0.7,
        answerKey = URGENCY_KEY,
      )
    return workflow("gemini_decisions_workflow") {
      chain(Start, processInput, triage).route {
        on("billing") then billingAgent(model)
        on("technical") then isUrgent
        on("general") then faqAgent(model)
      }
      isUrgent.route {
        on(true) then pageOncall
        on(false) then engQueue
      }
    }
  }

  private fun resolveApiKey(env: (String) -> String?): String? =
    env("GOOGLE_API_KEY")?.trim()?.ifEmpty { null }
      ?: env("GEMINI_API_KEY")?.trim()?.ifEmpty { null }

  private val processInput =
    node<String, Event>("process_input") { _, ticket ->
      Event(output = ticket, actions = EventActions(stateDelta = mutableMapOf("ticket" to ticket)))
    }

  private val pageOncall =
    node<String, Unit>("page_oncall") { context, ticket ->
      val answer = context.state[URGENCY_KEY] as Map<*, *>
      val urgency = NumberFormat.getPercentInstance(Locale.ROOT).format(answer["probability"])
      emit(Content.fromText(Role.MODEL, "Paged the on-call engineer (urgency $urgency): $ticket"))
    }

  private val engQueue =
    node<String, Unit>("eng_queue") { _, ticket ->
      emit(Content.fromText(Role.MODEL, "Filed in the engineering queue: $ticket"))
    }
}

private fun billingAgent(model: Model): LlmAgent =
  LlmAgent(
    name = "billing_agent",
    model = model,
    instruction = Instruction("You are a billing specialist. Reply concisely to: {ticket}"),
  )

private fun faqAgent(model: Model): LlmAgent =
  LlmAgent(
    name = "faq_agent",
    model = model,
    instruction = Instruction("You answer general product questions concisely. Reply to: {ticket}"),
  )

private fun formatBatchResponse(response: ClassifierResponse): String =
  response.answers.entries.joinToString("\n") { (questionId, answer) ->
    when (answer) {
      is ChoiceAnswer -> "  $questionId -> choice=${answer.choice} (${answer.probabilities})"
      is BinaryAnswer -> "  $questionId -> probability=${answer.probability}"
      is ScoreAnswer -> "  $questionId -> score=${answer.score}"
      is RefusalAnswer -> "  $questionId -> refused"
    }
  }

/** Runs batch classification and workflow routing on sample support tickets. */
fun main() = runBlocking {
  val classifier = GeminiDecisionsWorkflowDemo.createClassifier()
  val model = GeminiDecisionsWorkflowDemo.createModel()
  val tickets =
    listOf(
      "My invoice charged me twice this month.",
      "The checkout API returns 500 for every request and production is down.",
      "Do you offer a dark mode theme?",
    )

  println("=== Batch Classification")
  for (ticket in tickets) {
    println("Ticket: $ticket")
    val batch = GeminiDecisionsWorkflowDemo.classifySupportTicket(classifier, ticket)
    println(formatBatchResponse(batch))
  }

  println("\n=== ClassifierNode Workflow Routing")
  val workflow = GeminiDecisionsWorkflowDemo.createWorkflow(classifier, model)
  InMemoryRunner(app = App(appName = "gemini_decisions_workflow", rootNode = workflow)).use {
    runner ->
    for ((index, ticket) in tickets.withIndex()) {
      println("\n--- $ticket")
      val message = Content.fromText(Role.USER, ticket)
      runner
        .runAsync(userId = "user", sessionId = "session_$index", newMessage = message)
        .collect { event ->
          val text = event.contentText(" ")
          if (text.isNotBlank()) {
            println("[${event.author}] $text")
          }
        }
    }
  }
}
