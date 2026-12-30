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

package com.google.adk.kt.tools

import com.google.adk.kt.examples.Example
import com.google.adk.kt.examples.ExampleProvider
import com.google.adk.kt.examples.convertExamplesToText
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part

/**
 * A tool that adds few-shot [Example]s to the system instruction of each model request made for a
 * user message. The model does not call it. A request without a user message, or for one with no
 * parts, is left unchanged, and so is one with no examples to add.
 */
class ExampleTool
private constructor(private val examples: List<Example>, private val provider: ExampleProvider?) :
  BaseTool(name = "example_tool", description = "Adds few-shot examples to the request") {

  /** Adds [examples] to each request. */
  constructor(examples: List<Example>) : this(examples.toList(), provider = null)

  /**
   * Adds the examples [provider] returns for the text of the user message, its non-thought text
   * parts joined with spaces. A message with no such text leaves the request unchanged without
   * calling [provider].
   */
  constructor(provider: ExampleProvider) : this(emptyList(), provider)

  override fun declaration(): FunctionDeclaration? = null

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
    throw UnsupportedOperationException("ExampleTool does not support local execution")
  }

  override suspend fun processLlmRequest(
    toolContext: ToolContext,
    llmRequest: LlmRequest,
  ): LlmRequest {
    // The context's userContent copy drops Part.thought, which the provider query must skip.
    val parts = toolContext.invocationContext.userContent?.parts
    if (parts.isNullOrEmpty()) return llmRequest
    val selected =
      if (provider == null) {
        examples
      } else {
        val query =
          parts
            .filter { it.thought != true }
            .mapNotNull { it.text?.ifEmpty { null } }
            .joinToString(" ")
        if (query.isEmpty()) return llmRequest
        provider.getExamples(query)
      }
    val text = convertExamplesToText(selected, llmRequest.model?.name)
    if (text.isEmpty()) {
      logger.debug { "No few-shot examples; nothing added to the request." }
      return llmRequest
    }
    return llmRequest.appendInstructions(Content(parts = listOf(Part(text = text))))
  }

  private companion object {
    private val logger = LoggerFactory.getLogger(ExampleTool::class)
  }
}
