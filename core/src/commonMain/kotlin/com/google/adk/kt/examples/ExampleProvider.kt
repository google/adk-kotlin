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

package com.google.adk.kt.examples

/**
 * Provides the few-shot [Example]s that fit a query, such as the text of the user's message. Java
 * implementations extend `BaseFutureExampleProvider` instead.
 *
 * [com.google.adk.kt.tools.ExampleTool] calls it before every model request, so a turn with tool
 * calls asks again with the same query; cache the result if the lookup is slow.
 */
fun interface ExampleProvider {
  /** Returns the examples for [query], or an empty list if none fit. */
  suspend fun getExamples(query: String): List<Example>
}
