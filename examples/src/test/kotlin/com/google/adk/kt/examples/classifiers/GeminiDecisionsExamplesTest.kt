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

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.classifiers.Answer
import com.google.adk.kt.classifiers.BinaryAnswer
import com.google.adk.kt.classifiers.Choice
import com.google.adk.kt.classifiers.ChoiceAnswer
import com.google.adk.kt.classifiers.Classifier
import com.google.adk.kt.classifiers.ClassifierRequest
import com.google.adk.kt.classifiers.ClassifierResponse
import com.google.adk.kt.classifiers.RefusalAnswer
import com.google.adk.kt.classifiers.ScoreAnswer
import com.google.adk.kt.examples.hitl.ClassifierToolGateDemoAgent
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.NodeExecutionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class GeminiDecisionsExamplesTest {

  @Test
  fun demoFactoryMethodsResolveApiKeyAndVertexSettings() {
    val apiKeyClassifier =
      GeminiDecisionsWorkflowDemo.createClassifier(mapOf("GOOGLE_API_KEY" to "k1")::get)
    assertNull(apiKeyClassifier.vertexCredentials)

    val vertexClassifier =
      GeminiDecisionsWorkflowDemo.createClassifier(mapOf("GOOGLE_CLOUD_PROJECT" to "p1")::get)
    assertEquals("p1", vertexClassifier.vertexCredentials?.project)
    assertEquals("global", vertexClassifier.vertexCredentials?.location)

    val gateClassifier =
      ClassifierToolGateDemoAgent.createDefaultClassifier(mapOf("GEMINI_API_KEY" to "k2")::get)
    assertNull(gateClassifier.vertexCredentials)

    val workflowModel =
      GeminiDecisionsWorkflowDemo.createModel(mapOf("GOOGLE_API_KEY" to "k1")::get)
    assertTrue(workflowModel.name.isNotBlank())

    val gateModel =
      ClassifierToolGateDemoAgent.createDefaultModel(mapOf("GEMINI_API_KEY" to "k2")::get)
    assertTrue(gateModel.name.isNotBlank())
  }

  @Test
  fun classifySupportTicketHandlesBatchAnswersAndRefusals() = runBlocking<Unit> {
    val classifier = FakeClassifier { request ->
      assertEquals(setOf("team", "urgent", "severity"), request.questions.keys)
      ClassifierResponse(
        answers =
          mapOf(
            "team" to
              ChoiceAnswer(
                choice = "billing",
                probabilities = mapOf("billing" to 0.9, "technical" to 0.05, "general" to 0.05),
              ),
            "urgent" to BinaryAnswer(probability = 0.2),
            "severity" to
              ScoreAnswer(
                score = 1.0,
                probabilities = mapOf(0 to 0.2, 1 to 0.6, 2 to 0.2, 3 to 0.0),
              ),
          )
      )
    }

    val batch = GeminiDecisionsWorkflowDemo.classifySupportTicket(classifier, "Duplicate charge")
    assertEquals("billing", assertIs<ChoiceAnswer>(batch.answers["team"]).choice)
    assertEquals(0.2, assertIs<BinaryAnswer>(batch.answers["urgent"]).probability)
    assertEquals(1.0, assertIs<ScoreAnswer>(batch.answers["severity"]).score)

    val refusalClassifier = FakeClassifier { request ->
      ClassifierResponse(answers = request.questions.keys.associateWith { RefusalAnswer })
    }
    val refused = GeminiDecisionsWorkflowDemo.classifySupportTicket(refusalClassifier, "Blocked")
    assertTrue(refused.answers.values.all { it is RefusalAnswer })
  }

  @Test
  fun workflowRoutesBillingTechnicalUrgentNonUrgentAndGeneralBranches() = runBlocking<Unit> {
    val model = TextReplyModel("Handled by specialist")

    val billingEvents =
      runWorkflow(
        classifier = routingClassifier(team = "billing", urgency = 0.1),
        model = model,
        ticket = "Refund my duplicate invoice",
      )
    assertTrue(
      billingEvents.any {
        it.author == "billing_agent" && it.contentText().contains("Handled by specialist")
      }
    )

    val urgentEvents =
      runWorkflow(
        classifier = routingClassifier(team = "technical", urgency = 0.85),
        model = model,
        ticket = "Production checkout API returns 500",
      )
    assertTrue(
      urgentEvents.any {
        it.contentText().contains("Paged the on-call engineer") && it.contentText().contains("85%")
      }
    )

    val queueEvents =
      runWorkflow(
        classifier = routingClassifier(team = "technical", urgency = 0.4),
        model = model,
        ticket = "Minor typo in error log",
      )
    assertTrue(queueEvents.any { it.contentText().contains("Filed in the engineering queue") })

    val generalEvents =
      runWorkflow(
        classifier = routingClassifier(team = "general", urgency = 0.1),
        model = model,
        ticket = "Do you support dark mode?",
      )
    assertTrue(
      generalEvents.any {
        it.author == "faq_agent" && it.contentText().contains("Handled by specialist")
      }
    )
  }

  @Test
  fun workflowRefusalRaisesNodeExecutionException() = runBlocking<Unit> {
    val refusalClassifier = FakeClassifier { request ->
      ClassifierResponse(answers = request.questions.keys.associateWith { RefusalAnswer })
    }
    assertFailsWith<NodeExecutionException> {
      runWorkflow(
        classifier = refusalClassifier,
        model = TextReplyModel("unused"),
        ticket = "Refused input",
      )
    }
  }

  @Test
  fun toolGateAllowsNonSensitiveAndApprovedSensitiveTools() = runBlocking<Unit> {
    var classifierCalls = 0
    val neverBlockClassifier = FakeClassifier {
      classifierCalls++
      ClassifierResponse(answers = mapOf("allow_deletion" to BinaryAnswer(0.95)))
    }
    val readModel =
      SingleToolCallModel(
        toolName = "checkClusterHealth",
        args = mapOf("cluster" to "prod-us-central"),
      )
    InMemoryRunner(
        agent = ClassifierToolGateDemoAgent.createAgent(readModel, neverBlockClassifier)
      )
      .use { runner ->
        val events =
          runner
            .runAsync(
              userId = "op",
              sessionId = "s_read",
              newMessage = Content.fromText(Role.USER, "Check cluster"),
            )
            .toList()
        val toolOutput = readModel.lastToolResponse.toString()
        assertTrue(toolOutput.contains("prod-us-central"))
        assertTrue(events.any { it.contentText().contains("Final answer") })
      }
    assertEquals(0, classifierCalls)

    val deleteModel =
      SingleToolCallModel(
        toolName = ClassifierToolGateDemoAgent.SENSITIVE_TOOL_NAME,
        args = mapOf("backupId" to "staging-2025-01-01", "reason" to "Expired test backup"),
      )
    InMemoryRunner(
        agent = ClassifierToolGateDemoAgent.createAgent(deleteModel, neverBlockClassifier)
      )
      .use { runner ->
        runner
          .runAsync(
            userId = "op",
            sessionId = "s_allow",
            newMessage = Content.fromText(Role.USER, "Delete staging backup"),
          )
          .toList()
        assertTrue(deleteModel.lastToolResponse.toString().contains("Deleted backup"))
        val session =
          runner.sessionService.getSession(
            SessionKey(appName = "InMemoryRunner", userId = "op", id = "s_allow")
          )
        assertNotNull(session)
        assertTrue(
          session.state[ClassifierToolGateDemoAgent.GATE_DECISION_KEY]
            .toString()
            .startsWith("approved")
        )
      }
    assertEquals(1, classifierCalls)
  }

  @Test
  fun toolGateBlocksLowProbabilityRefusalAndUnexpectedAnswers() = runBlocking<Unit> {
    val cases: List<Pair<Answer, String>> =
      listOf(
        BinaryAnswer(0.2) to "blocked",
        RefusalAnswer to "refused",
        ChoiceAnswer("yes", mapOf("yes" to 0.5, "no" to 0.5)) to "invalid",
      )

    for ((index, case) in cases.withIndex()) {
      val (answer, expectedStatePrefix) = case
      val classifier = FakeClassifier {
        ClassifierResponse(answers = mapOf("allow_deletion" to answer))
      }
      val model =
        SingleToolCallModel(
          toolName = ClassifierToolGateDemoAgent.SENSITIVE_TOOL_NAME,
          args = mapOf("backupId" to "prod-primary", "reason" to "cleanup"),
        )
      InMemoryRunner(agent = ClassifierToolGateDemoAgent.createAgent(model, classifier)).use {
        runner ->
        val sessionId = "s_block_$index"
        runner
          .runAsync(
            userId = "op",
            sessionId = sessionId,
            newMessage = Content.fromText(Role.USER, "Delete prod backup"),
          )
          .toList()
        val responseMap = model.lastToolResponse
        assertNotNull(responseMap)
        assertEquals("blocked", responseMap["status"])
        val session =
          runner.sessionService.getSession(
            SessionKey(appName = "InMemoryRunner", userId = "op", id = sessionId)
          )
        assertNotNull(session)
        assertTrue(
          session.state[ClassifierToolGateDemoAgent.GATE_DECISION_KEY]
            .toString()
            .startsWith(expectedStatePrefix)
        )
      }
    }
  }

  private suspend fun runWorkflow(
    classifier: Classifier,
    model: Model,
    ticket: String,
  ) =
    InMemoryRunner(
        app =
          App(
            appName = "gemini_decisions_workflow",
            rootNode = GeminiDecisionsWorkflowDemo.createWorkflow(classifier, model),
          )
      )
      .use { runner ->
        runner
          .runAsync(
            userId = "user",
            sessionId = "s1",
            newMessage = Content.fromText(Role.USER, ticket),
          )
          .toList()
      }

  private fun routingClassifier(team: String, urgency: Double): Classifier =
    FakeClassifier { request ->
    val (questionId, question) = request.questions.entries.single()
    val answer =
      if (question is Choice) {
        val probs = question.criteria.keys.associateWith { if (it == team) 0.9 else 0.05 }
        ChoiceAnswer(choice = team, probabilities = probs)
      } else {
        BinaryAnswer(probability = urgency)
      }
    ClassifierResponse(answers = mapOf(questionId to answer))
  }

  private class FakeClassifier(
    private val responder: suspend (ClassifierRequest) -> ClassifierResponse
  ) : Classifier {
    override val name: String = "fake-decisions"

    override suspend fun classify(request: ClassifierRequest): ClassifierResponse =
      responder(request)
  }

  private class TextReplyModel(private val reply: String) : Model {
    override val name: String = "fake-llm"

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
      flowOf(LlmResponse(content = Content.fromText(Role.MODEL, reply)))
  }

  private class SingleToolCallModel(
    private val toolName: String,
    private val args: Map<String, Any?>,
  ) : Model {
    override val name: String = "fake-tool-llm"
    var lastToolResponse: Map<String, Any?>? = null

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
      val toolResponse =
        request.contents
          .flatMap { it.parts }
          .mapNotNull { it.functionResponse }
          .lastOrNull()
      return if (toolResponse == null) {
        flowOf(
          LlmResponse(
            content =
              Content(
                role = Role.MODEL,
                parts = listOf(Part(functionCall = FunctionCall(name = toolName, args = args))),
              )
          )
        )
      } else {
        lastToolResponse = toolResponse.response
        flowOf(LlmResponse(content = Content.fromText(Role.MODEL, "Final answer")))
      }
    }
  }
}
