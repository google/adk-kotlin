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

@file:OptIn(com.google.adk.kt.annotations.FrameworkInternalApi::class)

package com.google.adk.kt.tools.mcp

import com.google.adk.kt.tools.InternalToolHelpers

/**
 * SDK-neutral view of an MCP tool advertised by a server.
 *
 * The Java and Kotlin MCP SDKs use different client and schema types. Keeping that difference
 * behind this internal model lets the ADK toolset behavior be shared by JVM and Android without
 * exposing either SDK from the common source set.
 */
internal data class McpToolDefinition(
  val name: String,
  val description: String,
  val annotations: McpToolAnnotations? = null,
  val meta: Map<String, Any?>? = null,
  /** Platform SDK object retained only for an internal platform [McpToolFactory]. */
  val platformTool: Any? = null,
)

/** Creates a platform-compatible ADK tool while the core owns discovery and caching. */
internal fun interface McpToolFactory {
  fun create(
    definition: McpToolDefinition,
    invocation: McpToolInvocation,
  ): com.google.adk.kt.tools.BaseTool
}

/** Shared execution callback supplied to a platform-created MCP tool. */
internal fun interface McpToolInvocation {
  suspend fun invoke(
    context: com.google.adk.kt.tools.ToolContext,
    arguments: Map<String, Any?>,
  ): Any
}

/**
 * Returns `MCP_TOOL_ERROR` when [response], a call result as a map, sets `isError`, or `is_error`
 * as some SDKs spell it; else null.
 */
internal fun mcpResultFailure(response: Any?): String? {
  if (response !is Map<*, *>) return null
  val isError =
    InternalToolHelpers.isTruthy(response["isError"]) ||
      InternalToolHelpers.isTruthy(response["is_error"])
  return if (isError) "MCP_TOOL_ERROR" else null
}

/** Per-invocation protocol options shared by the platform client adapters. */
internal data class McpToolCallOptions(
  val progressToken: String? = null,
  val onProgress: ((McpProgressUpdate) -> Unit)? = null,
)

/**
 * A connected MCP client session, independent of the SDK used to implement it.
 *
 * Platform adapters own conversion between their MCP SDK types and the ADK-owned values here.
 */
internal interface McpClientSession {
  val supportsResources: Boolean

  suspend fun listTools(): List<McpToolDefinition>

  suspend fun callTool(
    name: String,
    arguments: Map<String, Any?>,
    options: McpToolCallOptions = McpToolCallOptions(),
  ): Map<String, Any?>

  suspend fun close()
}

/**
 * Owns SDK-neutral MCP sessions for a toolset.
 *
 * The `stale` identity lets a caller invalidate only the connection that failed, rather than a
 * concurrently created replacement. Each platform adapter keeps its own pooling and transport
 * lifecycle details behind this boundary.
 */
internal interface McpClientSessionManager {
  /** Whether this platform session manager has listeners that require an MCP progress token. */
  val hasProgressConsumers: Boolean
    get() = false

  /**
   * Whether concurrent dynamic-header discovery calls may run without external serialization.
   *
   * Defaults to `false` so single-session adapters (such as Android) serialize dynamic-header
   * discovery instead of racing on shared session headers.
   */
  val supportsConcurrentDynamicHeaders: Boolean
    get() = false

  /** Listener a platform adapter should receive for progress emitted by the current invocation. */
  val onProgress: ((McpProgressUpdate) -> Unit)?
    get() = null

  suspend fun getSession(
    /** Null means that the caller has no new dynamic-header snapshot to apply. */
    headers: Map<String, String>? = null,
    stale: McpClientSession? = null,
  ): McpClientSession

  /**
   * Executes [block] with a session for [headers], allowing pooled implementations to hold an
   * active-use lease for the duration of the RPC and release it automatically in `finally`.
   */
  suspend fun <T> withSession(
    headers: Map<String, String>? = null,
    stale: McpClientSession? = null,
    block: suspend (McpClientSession) -> T,
  ): T = block(getSession(headers, stale))

  /** Whether a failed operation makes its [McpClientSession] unsafe to reuse on the next retry. */
  fun shouldInvalidateSession(error: Throwable): Boolean = true

  /** Whether an authentication failure should resolve [McpToolsetCore]'s header provider again. */
  fun shouldRefreshHeaders(error: Throwable): Boolean = false

  fun close()
}
