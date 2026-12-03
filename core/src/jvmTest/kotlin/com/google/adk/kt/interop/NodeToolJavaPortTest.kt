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

@file:OptIn(AdkJavaInteropApi::class, ExperimentalNodeToolApi::class)

package com.google.adk.kt.interop

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.interop.JavaPortTypes.Ticket
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.NodeTool
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class NodeToolJavaPortTest {

  @Test
  fun agentCall_argumentsMissAJavaRecordsRequiredFields_answerAValidationError() = runBlocking {
    var ran = false
    val ticket =
      FunctionNodes.of("open_ticket", Ticket::class.java, String::class.java) { _, ticket ->
        ran = true
        "opened ${ticket.id()}"
      }
    val model =
      DummyModel.createSequential(
        "model",
        listOf(
          modelFunctionCallResponse("open_ticket", mapOf("id" to "T-1"), id = "fc_1"),
          LlmResponse(content = modelMessage("Done.")),
        ),
      )
    val agent = LlmAgent(name = "parent_agent", model = model, tools = listOf(NodeTool(ticket)))

    val events =
      InMemoryRunner(App(appName = "app", rootNode = agent))
        .runAsync(userId = "u", sessionId = "s", newMessage = userMessage("go"))
        .toList()

    // Jackson reads absent fields as null or zero, so the declared schema has to turn them away.
    val response = events.flatMap { it.functionResponses() }.single().response
    assertContains(response["error"] as String, "lacks required 'priority'")
    assertFalse(ran)
  }
}
