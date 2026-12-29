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

import com.google.adk.kt.logging.LoggerFactory
import io.modelcontextprotocol.client.McpAsyncClient
import io.modelcontextprotocol.json.TypeRef
import io.modelcontextprotocol.spec.McpClientTransport
import io.modelcontextprotocol.spec.McpSchema
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import java.util.function.Function
import reactor.core.CoreSubscriber
import reactor.core.publisher.Mono
import reactor.core.publisher.Operators

/**
 * Pool key for an MCP session.
 *
 * Stdio ignores headers and always maps to [Stdio]. SSE and Streamable HTTP map to [Http] using a
 * case-insensitive header map without string delimiter ambiguity. [Http.toString] omits header
 * values so credentials cannot leak into logs.
 */
internal sealed interface SessionKey {
  data object Stdio : SessionKey

  data class Http(val normalized: Map<String, String>) : SessionKey {
    override fun toString(): String = "Http(keys=${normalized.keys})"
  }
}

/**
 * Merges [base] and [overrides] into a fresh immutable snapshot using case-insensitive last-wins
 * deduplication matching [sessionKeyFor], preventing caller mutation of a `MutableMap` or
 * case-colliding duplicate keys from leaking across sessions.
 */
internal fun mergeHeaders(
  base: Map<String, String>,
  overrides: Map<String, String>,
): Map<String, String> {
  if (base.isEmpty() && overrides.isEmpty()) return emptyMap()
  val byLower = LinkedHashMap<String, Pair<String, String>>(base.size + overrides.size)
  for ((name, value) in base) {
    byLower[name.lowercase(Locale.ROOT)] = name to value
  }
  for ((name, value) in overrides) {
    byLower[name.lowercase(Locale.ROOT)] = name to value
  }
  return buildMap(byLower.size) {
    for ((_, entry) in byLower) {
      put(entry.first, entry.second)
    }
  }
}

internal fun sessionKeyFor(
  connectionParams: McpConnectionParameters,
  headersSnapshot: Map<String, String>,
): SessionKey =
  when (connectionParams) {
    is McpConnectionParameters.Stdio -> SessionKey.Stdio
    is McpConnectionParameters.Sse,
    is McpConnectionParameters.StreamableHttp ->
      SessionKey.Http(
        buildMap(headersSnapshot.size) {
          for ((name, value) in headersSnapshot) {
            put(name.lowercase(Locale.ROOT), value)
          }
        }
      )
  }

/**
 * Wraps an [McpAsyncClient] alongside its [McpClientTransport] to isolate `mcp-core 2.0.0` teardown
 * quirks from pool concurrency logic.
 *
 * In `mcp-core 2.0.0`, [McpAsyncClient.close] invokes `DefaultInitialization.close()` before
 * `transport.close()`, which throws [NullPointerException] if `close()` races mid-connect and skips
 * transport teardown. [closeQuietly] falls back to closing [transport] directly.
 */
internal class SafeMcpClient(
  val client: McpAsyncClient,
  private val transport: McpClientTransport? = null,
) {
  private val closed = AtomicBoolean(false)

  fun closeQuietly() {
    if (!closed.compareAndSet(false, true)) return
    try {
      client.close()
    } catch (e: Exception) {
      if (transport != null) {
        logger.debug(e) {
          "McpAsyncClient.close() failed (${e.javaClass.simpleName}); closing transport directly."
        }
        try {
          transport.close()
        } catch (transportError: Exception) {
          logger.warn(transportError) {
            "Failed to close MCP transport fallback: ${transportError.message}"
          }
        }
      } else {
        logger.warn(e) { "Failed to close McpAsyncClient session: ${e.message}" }
      }
    }
  }

  private companion object {
    val logger = LoggerFactory.getLogger(SafeMcpClient::class)
  }
}

/**
 * Guards an [McpClientTransport] against late startup, post-close sends, and async `connect()`
 * leaks (such as `StdioClientTransport` spawning a child process on `Schedulers.boundedElastic()`
 * after [close] has already returned).
 */
internal class SafeMcpClientTransport(private val delegate: McpClientTransport) :
  McpClientTransport {
  private val closed = AtomicBoolean(false)
  private val inSyncClose = ThreadLocal.withInitial { false }

  override fun connect(
    handler: Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>
  ): Mono<Void> =
    object : Mono<Void>() {
      override fun subscribe(actual: CoreSubscriber<in Void>) {
        if (closed.get()) {
          Operators.error(actual, closedTransportError())
          return
        }
        val closedInFinally = AtomicBoolean(false)
        try {
          delegate
            .connect(handler)
            .doFinally {
              if (closed.get()) {
                closedInFinally.set(true)
                closeDelegateQuietly()
              }
            }
            .subscribe(actual)
        } finally {
          // Close the TOCTOU window where close() runs after the initial closed check above but
          // before delegate.connect(handler) registers a long-lived subscription (e.g. SSE GET)
          // whose Mono may never complete on a stalled endpoint.
          if (closed.get() && !closedInFinally.get()) {
            closeDelegateQuietly()
          }
        }
      }
    }

  override fun sendMessage(message: McpSchema.JSONRPCMessage): Mono<Void> = Mono.defer {
    if (closed.get()) return@defer Mono.error(closedTransportError())
    delegate.sendMessage(message)
  }

  override fun setExceptionHandler(handler: Consumer<Throwable>) =
    delegate.setExceptionHandler(handler)

  override fun <T> unmarshalFrom(data: Any, typeRef: TypeRef<T>): T =
    delegate.unmarshalFrom(data, typeRef)

  override fun protocolVersions(): List<String> = delegate.protocolVersions()

  override fun close() {
    closed.set(true)
    closeDelegateQuietly()
  }

  override fun closeGracefully(): Mono<Void> =
    object : Mono<Void>() {
      override fun subscribe(actual: CoreSubscriber<in Void>) {
        closed.set(true)
        if (inSyncClose.get()) {
          Operators.complete(actual)
          return
        }
        inSyncClose.set(true)
        try {
          delegate.closeGracefully().subscribe(actual)
        } finally {
          inSyncClose.remove()
        }
      }
    }

  private fun closeDelegateQuietly() {
    if (inSyncClose.get()) return
    inSyncClose.set(true)
    try {
      delegate.close()
    } catch (e: Exception) {
      logger.warn(e) { "Failed to close MCP transport: ${e.message}" }
    } finally {
      inSyncClose.remove()
    }
  }

  private companion object {
    val logger = LoggerFactory.getLogger(SafeMcpClientTransport::class)

    fun closedTransportError(): IllegalStateException =
      IllegalStateException("MCP transport is closed.")
  }
}
