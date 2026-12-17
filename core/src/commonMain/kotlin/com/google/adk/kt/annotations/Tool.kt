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

package com.google.adk.kt.annotations

import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.FunctionResponseScheduling

/**
 * Annotates a function to be exposed as an executable tool by the Google ADK Kotlin. KSP will
 * generate a corresponding [com.google.adk.kt.tools.FunctionTool] wrapper for annotated functions.
 *
 * The generated wrapper converts the function's return value into a JSON-native [Map]: data
 * classes, enums, lists, maps, and nested structures are translated at compile time. A function may
 * therefore return a data class directly, unlike a hand-written [com.google.adk.kt.tools.BaseTool],
 * whose result must already be JSON-native. A returned `Part` with inline data or a file URI and a
 * MIME type, also from inside the returned list, map or data class or one level inside it, reaches
 * the model as media if the model's backend can send it. A deeper `Part` stays in the response.
 * Returning a [com.google.adk.kt.types.FunctionResponse] directly from a non-streaming tool unwraps
 * its payload map, per-call `scheduling` and `parts`, which go ahead of any media found. On JVM
 * and Android, a method may also return a `CompletionStage<T>` (such as `CompletableFuture<T>`) or
 * a `@SingleResult` `Publisher<T>` to run non-streaming and persist its final `FunctionResponse`
 * (a `FunctionResponse` passes through; `null`/`Unit`/`Void` maps to `Unit`; other values wrap
 * under [com.google.adk.kt.tools.BaseTool.RESULT_KEY]). It may also return a
 * [kotlinx.coroutines.flow.Flow] or a streaming Reactive Streams `Publisher`; a `Flow` or
 * `Publisher` of `Event`, `FunctionResponse` (whose `scheduling`, when set, overrides
 * [responseScheduling] for that value) or `Any` passes its values through unconverted. A connected
 * live run streams each value to the model, except an `Event`, which goes to the caller; anywhere
 * else, the call fails (see [com.google.adk.kt.tools.BaseTool.run]), so return a value instead.
 *
 * A streaming tool may take one `Publisher<LiveRequest>` for the run's input. The input is set only
 * while the returned stream runs, so subscribe to it from inside that stream; outside it, the input
 * is empty. A `Publisher` return or input needs `kotlinx-coroutines-reactive` on the classpath.
 *
 * Note: this annotation shares its simple name with [com.google.adk.kt.types.Tool], the GenAI tool
 * definition data class. Files that need to reference both should use an import alias.
 *
 * Retained at runtime so the JVM-only `ReflectiveTools` can read it via reflection to build tools
 * from Java methods, which the KSP path cannot process without the Kotlin compiler.
 *
 * @property name An optional explicit name for the tool. If not provided, the function name is
 *   used.
 * @property description An optional explicit description. If not provided, the KDoc summary is
 *   used.
 * @property requireConfirmation If true, the tool execution requires user confirmation.
 * @property isLongRunning If true, indicates the tool returns a Pending state and resumes later.
 * @property behavior How a live run declares the tool to the model: [Behavior.NON_BLOCKING] lets
 *   the model keep the conversation going while a call is pending, and [Behavior.BLOCKING] makes it
 *   wait for the response. Only live runs use it; non-streaming calls run in the background except
 *   ordinary calls beside a handover or `finish_task`. A function that returns a Flow or a
 *   streaming Publisher is always declared non-blocking.
 * @property responseScheduling Controls when a live model reacts to the tool's responses:
 *   [FunctionResponseScheduling.SILENT] only adds them to the model's context,
 *   [FunctionResponseScheduling.WHEN_IDLE] waits until the model is idle to react, and
 *   [FunctionResponseScheduling.INTERRUPT] reacts immediately. Setting any of these declares the
 *   tool non-blocking unless [behavior] specifies otherwise. The default,
 *   [FunctionResponseScheduling.SCHEDULING_UNSPECIFIED], sets no scheduling.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class Tool(
  val name: String = "",
  val description: String = "",
  val requireConfirmation: Boolean = false,
  val isLongRunning: Boolean = false,
  val behavior: Behavior = Behavior.UNSPECIFIED,
  val responseScheduling: FunctionResponseScheduling =
    FunctionResponseScheduling.SCHEDULING_UNSPECIFIED,
)
