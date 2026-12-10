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

@file:OptIn(ExperimentalGenAiApi::class)

package com.google.adk.kt.mlkit

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Tool
import com.google.common.truth.Truth.assertThat
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

@RunWith(AndroidJUnit4::class)
class GenaiPromptToolCallingTest {

  /**
   * Tools are sent to every model; a model without function calling receives them too, and ML Kit
   * rejects the request as it does for any other caller.
   */
  @Test
  fun modelWithoutFunctionCalling_stillGetsTools() {
    val model =
      mock<GenerativeModel> {
        on { generateContentStream(any<GenerateContentRequest>()) } doReturn emptyFlow()
        onBlocking { getAvailableFeatures() } doReturn listOf(Feature.SYSTEM_PROMPT)
      }
    val request =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Weather?")))),
        config =
          GenerateContentConfig(
            tools =
              listOf(
                Tool(
                  functionDeclarations =
                    listOf(FunctionDeclaration(name = "get_weather", description = "Weather."))
                )
              )
          ),
      )

    val unused = runBlocking {
      GenaiPrompt.create(model).generateContent(request, stream = true).toList()
    }

    val captor = argumentCaptor<GenerateContentRequest>()
    verify(model).generateContentStream(captor.capture())
    assertThat(captor.firstValue.dynamicTools?.map { it.name }).containsExactly("get_weather")
  }
}
