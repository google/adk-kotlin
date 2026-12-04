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
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import java.util.concurrent.CompletableFuture
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmSuppressWildcards
import kotlin.jvm.JvmSynthetic
import kotlin.jvm.JvmWildcard
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.future.await
import kotlinx.coroutines.reactive.asFlow
import org.reactivestreams.Publisher

/**
 * Java-friendly base for a [BaseTool] backed by a single-result Reactive Streams [Publisher] (such
 * as a Reactor `Mono` or an RxJava `Single.toFlowable()`/`Maybe.toFlowable()`). Unlike
 * [BasePublisherTool], this tool is non-streaming: it persists its final response in the session
 * service in both turn-based and live runs, and in a live run it follows the standard non-streaming
 * path, holding the turn until its publisher completes. The publisher must emit at most one item:
 * an empty publisher returns no result (deferring the response for a [BaseTool.isLongRunning]
 * tool), and a second item cancels the subscription and fails the call.
 */
@AdkJavaInteropApi
abstract class BaseSinglePublisherTool
@JvmOverloads
constructor(
  name: String,
  description: String,
  isLongRunning: Boolean = false,
  customMetadata: Map<String, Any> = emptyMap(),
) : BaseTool(name, description, isLongRunning, customMetadata) {

  /**
   * Publisher counterpart of [run]; implement the tool's logic here. Return the publisher promptly
   * and do any blocking work inside it, not before returning it -- this runs on the engine's
   * coroutine thread. The emitted item must be JSON-native or a
   * [com.google.adk.kt.types.FunctionResponse]; any other non-[Map] value is wrapped under
   * [BaseTool.RESULT_KEY].
   */
  @JvmSuppressWildcards
  protected abstract fun runPublisher(
    context: ToolContext,
    args: Map<String, Any?>,
  ): Publisher<out @JvmWildcard Any>

  @OptIn(FrameworkInternalApi::class)
  final override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
    awaitSingleOrNullChecked(runPublisher(context, args), name) ?: Unit

  /**
   * Asynchronous counterpart of [BaseTool.processLlmRequest]; override to attach instructions,
   * artifacts, or other data to the request. Return the future promptly and do any blocking work
   * inside it, not before returning it; the default appends this tool to the request, like the
   * engine.
   */
  protected open fun processLlmRequestAsync(
    toolContext: ToolContext,
    llmRequest: LlmRequest,
  ): CompletableFuture<LlmRequest> =
    CompletableFuture.completedFuture(llmRequest.appendTools(listOf(this)))

  final override suspend fun processLlmRequest(
    toolContext: ToolContext,
    llmRequest: LlmRequest,
  ): LlmRequest = processLlmRequestAsync(toolContext, llmRequest).await()

  companion object {

    /**
     * Awaits at most one item from [publisher], cancelling the subscription immediately and
     * throwing [IllegalStateException] naming [toolName] if a second item arrives.
     */
    @FrameworkInternalApi
    @JvmSynthetic
    suspend fun <T : Any> awaitSingleOrNullChecked(
      publisher: Publisher<out T>,
      toolName: String,
    ): T? {
      var value: T? = null
      // Request 2 items so a multi-item publisher fails fast without unbounded demand.
      publisher.asFlow().buffer(2).collect { item ->
        check(value == null) {
          "Single-result publisher tool `$toolName` emitted more than one item."
        }
        value = item
      }
      return value
    }
  }
}
