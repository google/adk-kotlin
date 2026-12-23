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
import com.google.adk.kt.examples.ExampleProvider
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.future.await

/**
 * Java-friendly base for implementing an [ExampleProvider]: a Java subclass overrides
 * [getExamplesAsync] to return a [CompletableFuture], which [getExamples] awaits. Canceling the
 * calling coroutine cancels the future from [getExamplesAsync]; fail the future rather than cancel
 * it when the lookup fails, since a canceled future raises `CancellationException` in
 * [getExamples].
 */
@AdkJavaInteropApi
abstract class BaseFutureExampleProvider : ExampleProvider {

  /**
   * Asynchronous counterpart of [getExamples]; return the future promptly and run any blocking work
   * inside it. Complete it with an empty list, not null, when no example fits [query].
   */
  protected abstract fun getExamplesAsync(query: String): CompletableFuture<List<Example>>

  final override suspend fun getExamples(query: String): List<Example> {
    // A Java future can complete with null, which would fail later where the examples are rendered.
    val examples: List<Example>? = getExamplesAsync(query).await()
    return checkNotNull(examples) {
      "getExamplesAsync completed with null; return an empty list instead."
    }
  }
}
