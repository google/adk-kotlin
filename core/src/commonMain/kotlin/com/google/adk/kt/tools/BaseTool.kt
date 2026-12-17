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

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponseScheduling

/**
 * Abstract base class for defining and executing tools.
 *
 * @property name The name of the tool.
 * @property description The description of the tool.
 * @property isLongRunning Whether the tool's final result will be delivered out-of-band. When
 *   `true`, the framework marks the call as long-running and uses the tool's return value as the
 *   function-response payload. Returning `Unit` means "no response yet": the FR event is suppressed
 *   so the function-call event (which carries the call id in `longRunningToolIds` and is thus the
 *   turn's final response) ends the turn without re-invoking the model. A non-`Unit` return --
 *   including an explicit empty `Map` -- is treated as a real response and emitted. (`Unit`
 *   suppression aligns with Python; Java instead always emits `{}`.) The `longRunningToolIds` id
 *   also drives the resumable-mode pause gate so the invocation can be resumed later via a
 *   user-injected function-response.
 * @property customMetadata The custom metadata of the tool.
 */
abstract class BaseTool(
  val name: String,
  val description: String,
  val isLongRunning: Boolean = false,
  val customMetadata: Map<String, Any> = emptyMap(),
) : AutoCloseable {
  /**
   * Overridden by the framework's generated, reflective and publisher-based tools, which always
   * stream in a live run, so a live run can declare them non-blocking before they run. For
   * framework use only; it may change without notice.
   */
  @FrameworkInternalApi open val isStreaming: Boolean = false

  /**
   * How a live run declares this tool to the model: [Behavior.NON_BLOCKING] lets the model keep the
   * conversation going while a call is pending, [Behavior.BLOCKING] makes it wait for the response,
   * and [Behavior.UNSPECIFIED], or `null` without a [responseScheduling], leaves the tool's
   * declaration as it is. A live run runs non-streaming calls in the background (ordinary calls
   * beside a handover or `finish_task` still answer in their turn, and a live workflow chat node
   * with tasks holds their answers for up to a second while the model's turn is open, and, once a
   * turn sent in several messages delegates, until only the caller's calls are left), and a
   * returned Flow still streams. A [com.google.adk.kt.annotations.Tool] function returning a Flow
   * or Publisher, or a `BasePublisherTool`, is declared non-blocking without it and streams from
   * its own turn.
   */
  open val behavior: Behavior? = null

  /**
   * When a live model reacts to this tool's responses: [FunctionResponseScheduling.SILENT] only
   * adds them to its context, [FunctionResponseScheduling.WHEN_IDLE] reacts once the model is idle,
   * and [FunctionResponseScheduling.INTERRUPT] reacts at once. With a `null` [behavior], setting
   * this property to a non-null value declares the tool [Behavior.NON_BLOCKING] in a live run (Java
   * subclasses override `getResponseScheduling()` or `getBehavior()`). A non-blocking tool can
   * override scheduling for one response by returning (or, when streaming, emitting) a
   * [com.google.adk.kt.types.FunctionResponse] that sets `scheduling`; returning one does not
   * itself make a blocking tool non-blocking.
   */
  open val responseScheduling: FunctionResponseScheduling? = null

  /** Returns the underlying function declaration. */
  abstract fun declaration(): FunctionDeclaration?

  /**
   * Executes the tool and returns its result.
   *
   * The result must be JSON-native (a [Map], [List], [String], number, [Boolean], or `null`), a
   * [com.google.adk.kt.types.Part] holding typed media, or a
   * [com.google.adk.kt.types.FunctionResponse] (whose payload map, optional `scheduling` and
   * `parts` are unwrapped while the framework stamps `name` and `id`); any other non-[Map] result
   * is wrapped under [RESULT_KEY], with a regular tool's `Unit` (no result) sent as `null`. Media
   * is found alone, or in the returned map or list or a map or list inside it, and reaches the
   * model beside the result if the model's backend can send it. Returning another non-JSON type
   * such as a Kotlin data class throws when the resulting event is persisted. To return structured
   * data, return a [Map], or expose the function via [com.google.adk.kt.annotations.Tool], which
   * converts data classes (and enums, lists, and nested structures) into Maps automatically.
   *
   * In a live run, a returned [kotlinx.coroutines.flow.Flow] streams: the call is answered as
   * pending at once, each value then reaches the model as it arrives, and each emitted
   * [com.google.adk.kt.events.Event] goes to the caller only; the model stops the stream by calling
   * a `stop_streaming(function_name)` or `stopStreaming(functionName)` tool you declare, whose body
   * never runs. If the model makes a new call with the same arguments while the first flow is still
   * streaming, that call is answered as already running and starts no second stream. Returning a
   * flow anywhere else, including when a live run resumes an approved call before connecting, fails
   * the call.
   *
   * To have a live run declare a tool that returns a flow non-blocking, so the model can keep the
   * conversation going while results arrive, override [behavior] with [Behavior.NON_BLOCKING];
   * making [declaration] return a [FunctionDeclaration] whose `behavior` is `Behavior.NON_BLOCKING`
   * works too.
   */
  abstract suspend fun run(context: ToolContext, args: Map<String, Any?>): Any

  /**
   * Processes the LLM request before it is sent.
   *
   * Tools can override this to attach instructions, artifacts, or other data to the request. By
   * default, this implementation appends the tool itself to the [LlmRequest], making it available
   * for use by the LLM.
   */
  open suspend fun processLlmRequest(toolContext: ToolContext, llmRequest: LlmRequest): LlmRequest {
    return llmRequest.appendTools(listOf(this))
  }

  /**
   * Returns the `error.type` for a failure this tool reports in its final [response] instead of
   * throwing, or null when it reports none. The `execute_tool` span is then marked failed with it.
   */
  internal open fun detectErrorInResponse(response: Any?): String? = null

  override fun close() {}

  companion object {
    const val RESULT_KEY = "result"
  }
}
