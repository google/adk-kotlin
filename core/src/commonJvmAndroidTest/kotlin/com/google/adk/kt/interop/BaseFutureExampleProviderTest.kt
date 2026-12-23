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

package com.google.adk.kt.interop

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.examples.Example
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testToolContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.ExampleTool
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@OptIn(AdkJavaInteropApi::class)
@RunWith(JUnit4::class)
class BaseFutureExampleProviderTest {

  @Test
  fun getExamples_callerCanceled_cancelsTheFuture(): Unit = runBlocking {
    val pending = CompletableFuture<List<Example>>()
    val provider =
      object : BaseFutureExampleProvider() {
        override fun getExamplesAsync(query: String) = pending
      }

    async(start = CoroutineStart.UNDISPATCHED) { provider.getExamples("roll") }.cancelAndJoin()

    assertThat(pending.isCancelled).isTrue()
  }

  @Test
  fun exampleTool_futureProvider_addsTheExamplesForTheMessage(): Unit = runBlocking {
    val provider =
      object : BaseFutureExampleProvider() {
        override fun getExamplesAsync(query: String) =
          CompletableFuture.completedFuture(
            listOf(Example(input = userMessage(query), output = listOf(modelMessage("It's a 4."))))
          )
      }
    val context = testToolContext(testInvocationContext(userContent = userMessage("Roll a die")))

    val updated = ExampleTool(provider).processLlmRequest(context, LlmRequest())

    assertThat(updated.config.systemInstruction?.text())
      .contains("[user]\nRoll a die\n[model]\nIt's a 4.\n")
  }
}
