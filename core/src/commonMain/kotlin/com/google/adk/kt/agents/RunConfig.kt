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

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.sessions.GetSessionConfig
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Streaming modes for agent execution.
 *
 * This enum defines different streaming behaviors for how the agent returns events as model
 * response.
 */
enum class StreamingMode {
  /**
   * Non-streaming mode (default).
   *
   * In this mode:
   * - The runner returns one single content in a turn (one user / model interaction).
   * - No partial/intermediate events are produced
   * - Suitable for: CLI tools, batch processing, synchronous workflows
   */
  NONE,

  /**
   * Server-Sent Events (SSE) streaming mode.
   *
   * In this mode:
   * - The runner yields events progressively as the LLM generates responses
   * - Both partial events (streaming chunks) and aggregated events are yielded
   * - Suitable for: real-time display with typewriter effects in Web UIs, chat applications,
   *   interactive displays
   */
  SSE,

  /**
   * Bidirectional (live) streaming over one open connection.
   *
   * Marks the run as live; it does not open a live connection by itself, as in ADK Python.
   */
  BIDI,
}

/** Execution mode when the model calls multiple tools in a single turn. */
enum class ToolExecutionMode {
  /** Runs tool calls concurrently (default). */
  PARALLEL,

  /**
   * Runs tool calls one after another in request order, awaiting each before starting the next.
   *
   * This orders external side effects and callbacks across calls; in a turn-based run, `stateDelta`
   * writes stay isolated per call and merge into the session at the end of the turn. A live run
   * orders blocking calls across messages too, each after the previous answer is stored, while
   * streams, handovers and non-blocking calls run concurrently.
   */
  SEQUENTIAL,
}

/**
 * Configs for runtime behavior of agents.
 *
 * @property streamingMode Streaming mode, NONE, SSE or BIDI.
 * @property maxLlmCalls Limit on the total number of LLM calls per run. A positive value is
 *   enforced, except by a live run, which ignores it; a value <= 0 means unbounded.
 * @property customMetadata Custom metadata for the current invocation.
 * @property live Settings that only a live run reads.
 * @property toolExecutionMode How multiple tool calls in a single turn run,
 *   [ToolExecutionMode.PARALLEL] or [ToolExecutionMode.SEQUENTIAL].
 * @property sessionLoadConfig Limits the session events a run loads through
 *   [com.google.adk.kt.sessions.SessionService.getSession]; null loads every event. The window must
 *   hold the whole in-progress invocation, the latest compaction event and any active rewind
 *   target. Compaction and [Context.addSessionToMemory] see only the loaded events, and with
 *   [com.google.adk.kt.sessions.BufferedSessionService] a non-null value bypasses its cache.
 * @property dollarEscapedPlaceholders Whether an instruction placeholder right after `$` or `\`,
 *   such as `${key}` or `\{key}`, is left as written instead of being resolved, as adk-python does.
 *   The default, false, resolves it and keeps the character before it, so `${key}` with `key` set
 *   to `9.99` becomes `$9.99`.
 */
data class RunConfig
@JvmOverloads
constructor(
  val streamingMode: StreamingMode = StreamingMode.NONE,
  val maxLlmCalls: Int = 500,
  val customMetadata: Map<String, Any>? = null,
  val live: LiveRunConfig = LiveRunConfig(),
  val toolExecutionMode: ToolExecutionMode = ToolExecutionMode.PARALLEL,
  val sessionLoadConfig: GetSessionConfig? = null,
  val dollarEscapedPlaceholders: Boolean = false,
) {
  init {
    require(maxLlmCalls != Int.MAX_VALUE) { "maxLlmCalls should be less than Int.MAX_VALUE." }
    if (maxLlmCalls <= 0) {
      logger.warn {
        "maxLlmCalls <= 0 disables the LLM-call limit, risking never-ending agent loops."
      }
    }
  }

  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .streamingMode(streamingMode)
      .maxLlmCalls(maxLlmCalls)
      .customMetadata(customMetadata)
      .live(live)
      .toolExecutionMode(toolExecutionMode)
      .sessionLoadConfig(sessionLoadConfig)
      .dollarEscapedPlaceholders(dollarEscapedPlaceholders)

  /**
   * Fluent builder for [RunConfig], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var streamingMode: StreamingMode = StreamingMode.NONE
    private var maxLlmCalls: Int = 500
    private var customMetadata: Map<String, Any>? = null
    private var live: LiveRunConfig = LiveRunConfig()
    private var toolExecutionMode: ToolExecutionMode = ToolExecutionMode.PARALLEL
    private var sessionLoadConfig: GetSessionConfig? = null
    private var dollarEscapedPlaceholders: Boolean = false

    fun streamingMode(streamingMode: StreamingMode): Builder = apply {
      this.streamingMode = streamingMode
    }

    fun maxLlmCalls(maxLlmCalls: Int): Builder = apply { this.maxLlmCalls = maxLlmCalls }

    fun customMetadata(customMetadata: Map<String, Any>?): Builder = apply {
      this.customMetadata = customMetadata
    }

    fun live(live: LiveRunConfig): Builder = apply { this.live = live }

    fun toolExecutionMode(toolExecutionMode: ToolExecutionMode): Builder = apply {
      this.toolExecutionMode = toolExecutionMode
    }

    fun sessionLoadConfig(sessionLoadConfig: GetSessionConfig?): Builder = apply {
      this.sessionLoadConfig = sessionLoadConfig
    }

    fun dollarEscapedPlaceholders(dollarEscapedPlaceholders: Boolean): Builder = apply {
      this.dollarEscapedPlaceholders = dollarEscapedPlaceholders
    }

    fun build(): RunConfig =
      RunConfig(
        streamingMode = streamingMode,
        maxLlmCalls = maxLlmCalls,
        customMetadata = customMetadata,
        live = live,
        toolExecutionMode = toolExecutionMode,
        sessionLoadConfig = sessionLoadConfig,
        dollarEscapedPlaceholders = dollarEscapedPlaceholders,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()

    private val logger = LoggerFactory.getLogger(RunConfig::class)
  }
}
