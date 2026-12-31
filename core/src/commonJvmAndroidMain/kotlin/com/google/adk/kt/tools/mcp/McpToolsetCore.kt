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

package com.google.adk.kt.tools.mcp

import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.SetModelResponseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.ToolFilter
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.tools.TransferToAgentTool
import com.google.adk.kt.tools.isToolSelected
import com.google.adk.kt.types.FunctionCall
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * SDK-independent implementation of MCP tool discovery, filtering, caching, and tool execution.
 *
 * JVM and Android supply their own [McpClientSessionManager]; this class deliberately contains no
 * MCP SDK model, transport, or coroutine-adapter type. Optional resource tools use the same session
 * boundary when a server advertises the MCP resources capability.
 */
internal class McpToolsetCore(
  private val sessionManager: McpClientSessionManager,
  private val toolFactory: McpToolFactory,
  private val toolFilter: ToolFilter? = null,
  private val headerProvider: (suspend (ReadonlyContext) -> Map<String, String>)? = null,
  private val useMcpResources: Boolean = false,
  private val maxMcpResourceLength: Int = DEFAULT_MAX_MCP_RESOURCE_LENGTH,
  private val onResourcesUnsupported: (() -> Unit)? = null,
  private val retryDelayMs: Long = RETRY_DELAY_MS,
) : Toolset {
  // Guards static-header tool discovery (headerProvider == null) so concurrent callers populate
  // the cached tool list once, and serializes dynamic-header discovery when the platform session
  // manager does not support concurrent dynamic headers (for example, Android's single-session
  // adapter).
  private val toolsMutex = Mutex()
  private val state = AtomicReference<State>(State.Open)
  private val closeSignal = CompletableDeferred<Unit>()
  private val warnedResourcesUnsupported = AtomicBoolean(false)

  private val isClosed: Boolean
    get() = state.get() === State.Closed

  override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> {
    val loaded =
      if (headerProvider == null) {
        when (val current = state.get()) {
          is State.Cached -> current.tools
          State.Closed -> throw closedToolsetError()
          State.Open ->
            toolsMutex.withLock {
              when (val locked = state.get()) {
                is State.Cached -> locked.tools
                State.Closed -> throw closedToolsetError()
                State.Open ->
                  loadToolsWithRetries(null, emptyMap()).also { result ->
                    if (!state.compareAndSet(State.Open, State.Cached(result))) {
                      throw closedToolsetError()
                    }
                  }
              }
            }
        }
      } else {
        // A null context must stay distinguishable from a provider that deliberately returns an
        // empty map: Android retains its current credential snapshot in the former case.
        val loadDynamic: suspend () -> LoadedTools = {
          loadToolsWithRetries(readonlyContext, resolveHeaders(readonlyContext)).also {
            if (isClosed) throw closedToolsetError()
          }
        }
        if (sessionManager.supportsConcurrentDynamicHeaders) {
          loadDynamic()
        } else {
          toolsMutex.withLock { loadDynamic() }
        }
      }
    return loaded.serverTools.filter { toolFilter.isToolSelected(it, readonlyContext) } +
      loaded.resourceTools
  }

  override fun close() {
    state.set(State.Closed)
    closeSignal.complete(Unit)
    sessionManager.close()
  }

  internal suspend fun listResources(
    readonlyContext: ReadonlyContext?,
    cursor: String?,
  ): McpClientResourcePage =
    resourceCall(readonlyContext) { session -> session.listResources(cursor) }

  internal suspend fun listResourceTemplates(
    readonlyContext: ReadonlyContext?,
    cursor: String?,
  ): McpClientResourceTemplatePage =
    resourceCall(readonlyContext) { session -> session.listResourceTemplates(cursor) }

  internal suspend fun readResource(
    readonlyContext: ReadonlyContext?,
    uri: String,
  ): List<McpClientResourceContent> =
    resourceCall(readonlyContext) { session -> session.readResource(uri) }

  internal suspend fun listAllResources(
    readonlyContext: ReadonlyContext?
  ): List<McpClientResource> {
    val resources = mutableListOf<McpClientResource>()
    var cursor: String? = null
    repeat(MAX_FULL_SCAN_PAGES) {
      val page = listResources(readonlyContext, cursor)
      resources += page.resources
      cursor = page.nextCursor ?: return resources
    }
    throw McpToolException.McpToolExecutionException(
      "MCP server kept paginating resources/list past $MAX_FULL_SCAN_PAGES pages; giving up " +
        "rather than scanning forever."
    )
  }

  private suspend fun resolveHeaders(readonlyContext: ReadonlyContext?): Map<String, String>? {
    if (isClosed) throw closedToolsetError()
    return readonlyContext?.let { context -> headerProvider?.invoke(context) }
  }

  private suspend fun loadToolsWithRetries(
    readonlyContext: ReadonlyContext?,
    initialHeaders: Map<String, String>?,
  ): LoadedTools =
    withSessionRetry(
      retryCount = LOAD_RETRY_COUNT,
      readonlyContext = readonlyContext,
      initialHeaders = initialHeaders,
      retryLog = { attempt -> "Retrying MCP tool discovery, attempt ${attempt + 1}." },
      exhaustedError = { error -> McpToolsetCoreException("Unable to load MCP tools.", error) },
      rethrowIllegalArgument = true,
    ) { session, attemptHeaders ->
      // Skipped before toolFilter, as in Python: a server tool must not take ADK's own calls.
      val (reservedTools, allowedTools) =
        session.listTools().partition { it.name in RESERVED_TOOL_NAMES }
      for (tool in reservedTools) {
        // Safe to log: the name equals one of ADK's own constants.
        logger.warn {
          "Skipping MCP tool '${tool.name}' because it collides with a reserved ADK framework " +
            "tool name."
        }
      }
      val serverTools = allowedTools.map { definition ->
        val invocation = McpToolInvocation { context, arguments ->
          callTool(definition.name, context, arguments, attemptHeaders)
        }
        toolFactory.create(definition, invocation)
      }
      if (!useMcpResources) return@withSessionRetry LoadedTools(serverTools, emptyList())
      if (session !is McpResourceClientSession || !session.supportsResources) {
        if (warnedResourcesUnsupported.compareAndSet(false, true)) {
          onResourcesUnsupported?.invoke()
            ?: logger.warn {
              "useMcpResources is enabled, but the MCP server did not report the \"resources\" " +
                "capability, so resource tools are not exposed to the agent."
            }
        }
        return@withSessionRetry LoadedTools(serverTools, emptyList())
      }
      LoadedTools(
        serverTools,
        listOf(
          ListMcpResourcesCoreTool(this),
          LoadMcpResourceCoreTool(this, maxMcpResourceLength),
          ListMcpResourceTemplatesCoreTool(this),
        ),
      )
    }

  private suspend fun <T> resourceCall(
    readonlyContext: ReadonlyContext?,
    block: suspend (McpResourceClientSession) -> T,
  ): T =
    withSessionRetry(
      retryCount = LOAD_RETRY_COUNT,
      readonlyContext = readonlyContext,
      initialHeaders = resolveHeaders(readonlyContext),
      retryLog = { attempt -> "Retrying MCP resource request, attempt ${attempt + 1}." },
      exhaustedError = { error -> McpToolsetCoreException("MCP resource request failed.", error) },
      rethrowIllegalArgument = true,
      // The server answered and rejected the request, so retrying repeats an identical round trip
      // and evicting punishes everyone sharing the session.
      onServerRejected = { throw it },
    ) { session, _ ->
      val resourceSession =
        session as? McpResourceClientSession
          ?: throw McpToolsetCoreException("MCP server does not support resources.")
      block(resourceSession)
    }

  private suspend fun callTool(
    name: String,
    context: ToolContext,
    args: Map<String, Any?>,
    discoveryHeaders: Map<String, String>?,
  ): Any =
    withSessionRetry(
      retryCount = CALL_RETRY_COUNT,
      readonlyContext = context.context,
      initialHeaders = resolveHeaders(context.context) ?: discoveryHeaders,
      retryLog = { attempt -> "Retrying MCP tool call \"$name\", attempt ${attempt + 1}." },
      exhaustedError = { error ->
        McpToolsetCoreException("Unable to call MCP tool $name.", error)
      },
      onServerRejected = { error ->
        logger.warn { "MCP server rejected a tool call with code ${error.jsonRpcCode}." }
        mapOf("error" to "MCP tool execution failed: ${error.message}")
      },
    ) { session, _ ->
      val options =
        if (sessionManager.hasProgressConsumers) {
          McpToolCallOptions(context.functionCallId ?: Uuid.random(), sessionManager.onProgress)
        } else {
          McpToolCallOptions()
        }
      session.callTool(name, args, options)
    }

  private suspend fun <T> withSessionRetry(
    retryCount: Int,
    readonlyContext: ReadonlyContext?,
    initialHeaders: Map<String, String>?,
    retryLog: (attempt: Int) -> String,
    exhaustedError: (Exception) -> McpToolsetCoreException,
    rethrowIllegalArgument: Boolean = false,
    onServerRejected: ((McpServerRejectedException) -> T)? = null,
    block: suspend (McpClientSession, Map<String, String>?) -> T,
  ): T {
    var headers = initialHeaders
    var stale: McpClientSession? = null
    repeat(retryCount) { attempt ->
      if (isClosed) throw closedToolsetError()
      var failedSession: McpClientSession? = null
      try {
        val attemptHeaders = headers
        return sessionManager.withSession(attemptHeaders, stale) { session ->
          failedSession = session
          if (isClosed) {
            sessionManager.close()
            throw closedToolsetError()
          }
          block(session, attemptHeaders)
        }
      } catch (error: CancellationException) {
        throw error
      } catch (error: McpResultMappingException) {
        throw error
      } catch (error: Exception) {
        if (isClosed) {
          if (error is IllegalStateException && error.message == CLOSED_MESSAGE) throw error
          throw closedToolsetError(error)
        }
        if (rethrowIllegalArgument && error is IllegalArgumentException) {
          // The server rejected the request itself; retrying cannot repair a dead session.
          throw error
        }
        if (error is McpServerRejectedException && onServerRejected != null) {
          return onServerRejected(error)
        }
        if (attempt + 1 == retryCount) throw exhaustedError(error)
        logger.warn(error) { retryLog(attempt) }
        if (withTimeoutOrNull(retryDelayMs) { closeSignal.await() } != null || isClosed) {
          throw closedToolsetError()
        }
        // A platform manager may replace this session only when it is still active, preserving a
        // connection a concurrent caller has already recreated.
        if (sessionManager.shouldRefreshHeaders(error) && readonlyContext != null) {
          headers = headerProvider?.invoke(readonlyContext) ?: headers
        }
        stale = failedSession?.takeIf { sessionManager.shouldInvalidateSession(error) }
      }
    }
    error("MCP retry loop completed without returning or throwing.")
  }

  private fun closedToolsetError(cause: Throwable? = null): IllegalStateException =
    if (cause == null) IllegalStateException(CLOSED_MESSAGE)
    else IllegalStateException(CLOSED_MESSAGE, cause)

  private sealed interface State {
    data object Open : State

    class Cached(val tools: LoadedTools) : State

    data object Closed : State
  }

  private class LoadedTools(val serverTools: List<BaseTool>, val resourceTools: List<BaseTool>)

  private companion object {
    const val LOAD_RETRY_COUNT = 3
    const val CALL_RETRY_COUNT = 4
    const val RETRY_DELAY_MS = 100L
    const val MAX_FULL_SCAN_PAGES = 100
    const val CLOSED_MESSAGE = "McpToolset is closed."
    val logger = LoggerFactory.getLogger(McpToolsetCore::class)

    /** The tool names ADK itself puts on the wire, matching Python's `_RESERVED_TOOL_NAMES`. */
    @OptIn(FrameworkInternalApi::class)
    val RESERVED_TOOL_NAMES: Set<String> =
      FunctionCall.ADK_RESERVED_FUNCTION_NAMES +
        TransferToAgentTool.TRANSFER_TO_AGENT_TOOL_NAME +
        SetModelResponseTool.NAME
  }
}

/** Failure raised by the shared implementation after its bounded retry budget is exhausted. */
internal class McpToolsetCoreException(message: String, cause: Throwable? = null) :
  RuntimeException(message, cause)

/**
 * Local conversion from an MCP SDK result into ADK types. The server round trip already succeeded,
 * so retrying would repeat the call and, on JVM, evict a healthy session (stdio restarts the
 * server).
 */
internal class McpResultMappingException(message: String, cause: Throwable? = null) :
  RuntimeException(message, cause)
