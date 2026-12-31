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
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.spec.McpClientTransport
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpSchema.ClientCapabilities
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal const val DEFAULT_MAX_MCP_SESSIONS = 128

/**
 * Owns and manages an LRU pool of MCP client sessions.
 *
 * Each pooled entry is represented by a single [SessionSlot] whose state moves monotonically
 * forward under [lock]: `OPENING -> OPEN -> RETIRING -> CLOSED` (or `OPENING -> CLOSED`).
 * `RETIRING` is used for stale-replaced slots that still hold active leases. Network `initialize()`
 * calls run outside [lock] on a pool-owned [SupervisorJob] using the caller's dispatcher, so
 * distinct header keys initialize concurrently up to [maxSessions] in-flight handshakes, concurrent
 * callers for the same key share one handshake, caller cancellation does not disrupt sibling
 * waiters, and [close] returns without blocking on in-flight handshakes.
 *
 * [maxSessions] bounds the retained idle session pool size and caps concurrent in-flight
 * `initialize()` handshakes. Live open sessions can temporarily exceed [maxSessions] while more
 * than [maxSessions] distinct keys hold active in-flight leases or handshakes; idle overflow is
 * trimmed in LRU order as leases and waiters release.
 */
internal class McpSessionManager(
  private val connectionParams: McpConnectionParameters,
  private val transportBuilder: McpTransportBuilder = DefaultMcpTransportBuilder(),
  private val progressConsumers: List<(McpSchema.ProgressNotification) -> Unit> = emptyList(),
  // Test seam: builds and initializes a ready-to-use session for the given headers. Defaults to the
  // real transport-backed client; unit tests inject a fake to exercise pooling without a server.
  private val sessionOpener: (suspend (Map<String, String>) -> McpAsyncClient)? = null,
  private val maxSessions: Int = DEFAULT_MAX_SESSIONS,
  private val closeIsTerminal: Boolean = false,
) : SessionManager {

  init {
    require(maxSessions > 0) { "maxSessions must be positive, got $maxSessions" }
  }

  override val hasProgressConsumers: Boolean
    get() = progressConsumers.isNotEmpty()

  internal data class PoolDebugSnapshot(
    val opening: Int,
    val open: Int,
    val retiring: Int,
    val totalLeases: Int,
    val closed: Boolean,
  )

  private enum class SlotState {
    OPENING,
    OPEN,
    RETIRING,
    CLOSED,
  }

  /**
   * Single-owner lifecycle state for one pooled session. All mutable fields are guarded by [lock];
   * [activeClient] is also `@Volatile` so teardown outside [lock] always observes the latest
   * published client.
   */
  private class SessionSlot(
    val id: Long,
    val key: SessionKey,
    val ready: CompletableDeferred<SafeMcpClient> = CompletableDeferred(),
  ) {
    var state: SlotState = SlotState.OPENING
    var waiters: Int = 0
    var activeLeases: Int = 0
    var closedByManager: Boolean = false
    var openJob: Job? = null
    @Volatile var activeClient: SafeMcpClient? = null

    fun closeClientQuietly() {
      activeClient?.closeQuietly()
    }
  }

  private sealed interface AcquireStep {
    data class Ready(val slot: SessionSlot, val client: McpAsyncClient) : AcquireStep

    data class Await(val slot: SessionSlot) : AcquireStep

    data class StartOpen(val slot: SessionSlot, val parentJob: Job) : AcquireStep
  }

  private data class AcquiredSession(val slot: SessionSlot, val client: McpAsyncClient)

  // Short-lived leaf monitor: never held across network I/O, coroutine suspension, or close().
  private val lock = Any()
  private val openSemaphore = Semaphore(maxSessions)
  private val pool = LinkedHashMap<SessionKey, SessionSlot>(16, 0.75f, /* accessOrder= */ true)
  private val retiring: MutableSet<SessionSlot> = Collections.newSetFromMap(IdentityHashMap())
  private var poolJob: CompletableJob = SupervisorJob()
  private var closeCount: Long = 0L
  private var nextSlotId: Long = 1L
  private var permanentlyClosed: Boolean = false

  override suspend fun getSession(
    headers: Map<String, String>,
    stale: McpAsyncClient?,
  ): McpAsyncClient = acquireSlot(headers, stale, lease = false).client

  /**
   * Runs [block] with an active-use lease on the pooled session for [headers]. Leased healthy
   * sessions remain open and reusable in the pool across capacity overflow; idle overflow is
   * trimmed in LRU order as leases release. Stale replacement moves a leased session into
   * `RETIRING` and defers closing it until all in-flight [withSession] blocks finish (or [close]
   * forces shutdown).
   */
  internal suspend fun <T> withSession(
    headers: Map<String, String> = emptyMap(),
    stale: McpAsyncClient? = null,
    block: suspend (McpAsyncClient) -> T,
  ): T {
    val acquired = acquireSlot(headers, stale, lease = true)
    return try {
      block(acquired.client)
    } finally {
      releaseLease(acquired.slot)
    }
  }

  internal fun snapshotForDebug(): PoolDebugSnapshot =
    synchronized(lock) {
      var opening = 0
      var open = 0
      var totalLeases = 0
      for (slot in pool.values) {
        when (slot.state) {
          SlotState.OPENING -> opening++
          SlotState.OPEN -> {
            open++
            totalLeases += slot.activeLeases
          }
          SlotState.RETIRING,
          SlotState.CLOSED -> {}
        }
      }
      for (slot in retiring) {
        totalLeases += slot.activeLeases
      }
      PoolDebugSnapshot(
        opening = opening,
        open = open,
        retiring = retiring.size,
        totalLeases = totalLeases,
        closed = permanentlyClosed,
      )
    }

  private suspend fun acquireSlot(
    headers: Map<String, String>,
    stale: McpAsyncClient?,
    lease: Boolean,
  ): AcquiredSession {
    currentCoroutineContext().ensureActive()
    val headersSnapshot =
      if (connectionParams is McpConnectionParameters.Stdio) emptyMap()
      else mergeHeaders(emptyMap(), headers)
    val key = sessionKeyFor(connectionParams, headersSnapshot)
    var pendingStale = stale
    var callCloseCount = -1L

    while (true) {
      currentCoroutineContext().ensureActive()
      val staleToClose = mutableListOf<SessionSlot>()
      val step =
        synchronized(lock) {
          if (permanentlyClosed) throw closedSessionError(duringOpen = false)
          if (callCloseCount == -1L) {
            callCloseCount = closeCount
          } else if (closeCount != callCloseCount) {
            throw closedSessionError(duringOpen = true)
          }

          if (pendingStale != null) {
            val current = pool[key]
            if (
              current != null &&
                current.state == SlotState.OPEN &&
                current.activeClient?.client === pendingStale
            ) {
              pool.remove(key)
              retireOpenSlotLocked(current, reason = "stale", staleToClose)
            }
            pendingStale = null
          }

          when (val existing = pool[key]) {
            null -> {
              val slot = SessionSlot(id = nextSlotId++, key = key).also { it.waiters = 1 }
              pool[key] = slot
              AcquireStep.StartOpen(slot, poolJob)
            }
            else ->
              when (existing.state) {
                SlotState.OPEN -> {
                  if (lease) existing.activeLeases++
                  AcquireStep.Ready(existing, checkNotNull(existing.activeClient).client)
                }
                SlotState.OPENING -> {
                  existing.waiters++
                  AcquireStep.Await(existing)
                }
                SlotState.RETIRING,
                SlotState.CLOSED -> {
                  pool.remove(key, existing)
                  val slot = SessionSlot(id = nextSlotId++, key = key).also { it.waiters = 1 }
                  pool[key] = slot
                  AcquireStep.StartOpen(slot, poolJob)
                }
              }
          }
        }

      staleToClose.forEach { it.closeClientQuietly() }

      when (step) {
        is AcquireStep.Ready -> return AcquiredSession(step.slot, step.client)
        is AcquireStep.StartOpen -> {
          val acquired = startAndAwaitSlot(step.slot, step.parentJob, headersSnapshot, lease)
          if (acquired != null) return acquired
        }
        is AcquireStep.Await -> {
          val acquired = awaitSlotAndAcquire(step.slot, lease)
          if (acquired != null) return acquired
        }
      }
    }
  }

  private suspend fun startAndAwaitSlot(
    slot: SessionSlot,
    parentJob: Job,
    headersSnapshot: Map<String, String>,
    lease: Boolean,
  ): AcquiredSession? {
    val opened =
      try {
        val openContext = parentJob + currentCoroutineContext().minusKey(Job)
        val job =
          CoroutineScope(openContext).launch(start = CoroutineStart.LAZY) {
            runSlotOpen(slot, headersSnapshot)
          }
        job.invokeOnCompletion { cause ->
          if (!slot.ready.isCompleted) {
            var clientToClose: SafeMcpClient? = null
            var closedByMgr = false
            synchronized(lock) {
              pool.remove(slot.key, slot)
              if (slot.state == SlotState.OPENING) {
                slot.state = SlotState.CLOSED
              }
              clientToClose = slot.activeClient
              closedByMgr = slot.closedByManager
            }
            clientToClose?.closeQuietly()
            val failure =
              when {
                cause is Error -> cause
                closedByMgr -> closedSessionError(duringOpen = true)
                else -> unwrapOpenFailure(cause)
              }
            slot.ready.completeExceptionally(failure)
          }
        }
        val shouldStart =
          synchronized(lock) {
            if (slot.state == SlotState.OPENING) {
              slot.openJob = job
              true
            } else {
              false
            }
          }
        if (shouldStart) {
          job.start()
        } else {
          job.cancel()
        }
        slot.ready.await()
      } catch (t: Throwable) {
        releaseWaiter(slot)
        throw t
      }
    return acquireOpenedSlot(slot, opened, lease)
  }

  private suspend fun awaitSlotAndAcquire(slot: SessionSlot, lease: Boolean): AcquiredSession? {
    val opened =
      try {
        slot.ready.await()
      } catch (t: Throwable) {
        releaseWaiter(slot)
        throw t
      }
    return acquireOpenedSlot(slot, opened, lease)
  }

  private fun acquireOpenedSlot(
    slot: SessionSlot,
    opened: SafeMcpClient,
    lease: Boolean,
  ): AcquiredSession? {
    val evictedToClose = mutableListOf<SessionSlot>()
    val result =
      synchronized(lock) {
        if (slot.waiters > 0) slot.waiters--
        when (slot.state) {
          SlotState.OPEN -> {
            if (lease) {
              slot.activeLeases++
            } else if (slot.waiters == 0 && slot.activeLeases == 0) {
              evictOverflowLocked(keepKey = slot.key, toClose = evictedToClose)
            }
            AcquiredSession(slot, opened.client)
          }
          SlotState.RETIRING,
          SlotState.CLOSED -> {
            if (slot.closedByManager || permanentlyClosed) {
              throw closedSessionError(duringOpen = true)
            }
            // Replaced as stale between open completion and acquisition; retry.
            null
          }
          SlotState.OPENING -> error("SessionSlot #${slot.id} ready completed while still OPENING.")
        }
      }
    evictedToClose.forEach { it.closeClientQuietly() }
    return result
  }

  private fun releaseWaiter(slot: SessionSlot) {
    var jobToCancel: Job? = null
    var abortClient: SafeMcpClient? = null
    val evictedToClose = mutableListOf<SessionSlot>()
    synchronized(lock) {
      if (slot.waiters > 0) slot.waiters--
      if (slot.waiters == 0 && slot.state == SlotState.OPENING) {
        pool.remove(slot.key, slot)
        slot.state = SlotState.CLOSED
        jobToCancel = slot.openJob
        abortClient = slot.activeClient
        logger.debug {
          "Session #${slot.id} [${slot.key}]: OPENING -> CLOSED (reason=all_waiters_cancelled)"
        }
      } else if (slot.waiters == 0 && slot.activeLeases == 0 && slot.state == SlotState.OPEN) {
        evictOverflowLocked(keepKey = null, toClose = evictedToClose)
      }
    }
    abortClient?.closeQuietly()
    jobToCancel?.cancel()
    evictedToClose.forEach { it.closeClientQuietly() }
  }

  private suspend fun runSlotOpen(slot: SessionSlot, headers: Map<String, String>) {
    var opened: SafeMcpClient? = null
    val evictedToClose = mutableListOf<SessionSlot>()
    var published = false
    try {
      openSemaphore.withPermit {
        if (synchronized(lock) { slot.state != SlotState.OPENING }) {
          return
        }
        opened =
          if (sessionOpener != null) {
            SafeMcpClient(sessionOpener.invoke(headers))
          } else {
            val (client, transport) = createAsyncSessionWithTransport(headers)
            SafeMcpClient(client, transport)
          }

        val stillOpening =
          synchronized(lock) {
            if (slot.state == SlotState.OPENING) {
              slot.activeClient = opened
              true
            } else {
              false
            }
          }
        if (!stillOpening) {
          opened.closeQuietly()
          val err =
            if (synchronized(lock) { slot.closedByManager }) {
              closedSessionError(duringOpen = true)
            } else {
              CancellationException("MCP session open was aborted.")
            }
          slot.ready.completeExceptionally(err)
          return
        }

        if (sessionOpener == null) {
          val initResult = opened.client.initialize().awaitSingle()
          logger.debug {
            "Initialized pooled McpAsyncClient (#${slot.id} ${slot.key}): $initResult"
          }
        }

        var closedByMgr = false
        synchronized(lock) {
          if (slot.state == SlotState.OPENING && pool[slot.key] === slot) {
            slot.state = SlotState.OPEN
            // Touch key so accessOrder reflects completion recency.
            pool[slot.key]
            published = true
            val remainingOpen = evictOverflowLocked(keepKey = slot.key, toClose = evictedToClose)
            logger.debug {
              "Session #${slot.id} [${slot.key}]: OPENING -> OPEN " +
                "(open=$remainingOpen/$maxSessions, total=${pool.size})"
            }
          } else {
            closedByMgr = slot.closedByManager
          }
        }

        if (!published) {
          opened.closeQuietly()
          val err =
            if (closedByMgr) closedSessionError(duringOpen = true)
            else CancellationException("MCP session open was aborted.")
          slot.ready.completeExceptionally(err)
          return
        }
      }
    } catch (t: Throwable) {
      if (!published) {
        val closedByMgr =
          synchronized(lock) {
            pool.remove(slot.key, slot)
            val wasClosedByMgr = slot.closedByManager
            slot.state = SlotState.CLOSED
            wasClosedByMgr
          }
        opened?.closeQuietly()
        val effectiveError =
          when {
            t is Error -> t
            closedByMgr -> closedSessionError(duringOpen = true)
            else -> unwrapOpenFailure(t)
          }
        slot.ready.completeExceptionally(effectiveError)
      }
      if (t is CancellationException || t is Error) throw t
      return
    }

    // Outside the open-failure try/catch: close evicted idle sessions before resuming waiters
    // (SDK transport.close() is async/non-blocking, and closing first prevents a subsequent
    // manager.close() from returning before evicted sessions are torn down).
    try {
      evictedToClose.forEach { it.closeClientQuietly() }
    } finally {
      slot.ready.complete(checkNotNull(opened))
    }
  }

  private fun releaseLease(slot: SessionSlot) {
    val toClose = mutableListOf<SessionSlot>()
    synchronized(lock) {
      if (slot.activeLeases > 0) slot.activeLeases--
      if (slot.activeLeases == 0) {
        when (slot.state) {
          SlotState.RETIRING -> {
            retiring.remove(slot)
            slot.state = SlotState.CLOSED
            logger.debug { "Session #${slot.id} [${slot.key}]: RETIRING -> CLOSED" }
            toClose += slot
          }
          SlotState.OPEN -> {
            if (slot.waiters == 0) {
              evictOverflowLocked(keepKey = null, toClose = toClose)
            }
          }
          SlotState.OPENING,
          SlotState.CLOSED -> {}
        }
      }
    }
    toClose.forEach { it.closeClientQuietly() }
  }

  private fun evictOverflowLocked(keepKey: SessionKey?, toClose: MutableList<SessionSlot>): Int {
    var openCount = openCountLocked()
    if (openCount <= maxSessions) return openCount
    val iterator = pool.entries.iterator()
    while (openCount > maxSessions && iterator.hasNext()) {
      val entry = iterator.next()
      val slot = entry.value
      if (
        entry.key != keepKey &&
          slot.state == SlotState.OPEN &&
          slot.activeLeases == 0 &&
          slot.waiters == 0
      ) {
        iterator.remove()
        openCount--
        retireOpenSlotLocked(slot, reason = "lru_evict", toClose = toClose)
      }
    }
    return openCount
  }

  private fun openCountLocked(): Int {
    var count = 0
    for (slot in pool.values) {
      if (slot.state == SlotState.OPEN) count++
    }
    return count
  }

  private fun retireOpenSlotLocked(
    slot: SessionSlot,
    reason: String,
    toClose: MutableList<SessionSlot>,
  ) {
    if (slot.activeLeases == 0) {
      slot.state = SlotState.CLOSED
      toClose += slot
      logger.debug { "Session #${slot.id} [${slot.key}]: OPEN -> CLOSED (reason=$reason)" }
    } else {
      slot.state = SlotState.RETIRING
      retiring += slot
      logger.debug {
        "Session #${slot.id} [${slot.key}]: OPEN -> RETIRING (reason=$reason, activeLeases=${slot.activeLeases})"
      }
    }
  }

  override fun close() {
    val oldPoolJob: CompletableJob
    val slotsToClose: MutableSet<SessionSlot> = Collections.newSetFromMap(IdentityHashMap())
    synchronized(lock) {
      if (closeIsTerminal) permanentlyClosed = true
      closeCount++
      oldPoolJob = poolJob
      if (!closeIsTerminal) poolJob = SupervisorJob()
      for (slot in pool.values) {
        slot.closedByManager = true
        slot.state = SlotState.CLOSED
        slotsToClose += slot
      }
      pool.clear()
      for (slot in retiring) {
        slot.closedByManager = true
        slot.state = SlotState.CLOSED
        slotsToClose += slot
      }
      retiring.clear()
    }
    val closedError = closedSessionError(duringOpen = true)
    for (slot in slotsToClose) {
      slot.closeClientQuietly()
    }
    oldPoolJob.cancel()
    for (slot in slotsToClose) {
      slot.ready.completeExceptionally(closedError)
    }
  }

  /**
   * Builds (but does not initialize) a client for [headers], merging them into the base params.
   *
   * Not part of [SessionManager]: callers must go through [getSession] or [withSession] so sessions
   * stay pooled and owned. Exposed within the module only so unit tests can assert transport and
   * timeout configuration.
   */
  fun createAsyncSession(headers: Map<String, String> = emptyMap()): McpAsyncClient =
    createAsyncSessionWithTransport(headers).first

  private fun createAsyncSessionWithTransport(
    headers: Map<String, String>
  ): Pair<McpAsyncClient, McpClientTransport> {
    val params =
      when (connectionParams) {
        is McpConnectionParameters.Sse ->
          connectionParams.copy(headers = mergeHeaders(connectionParams.headers, headers))
        is McpConnectionParameters.StreamableHttp ->
          connectionParams.copy(headers = mergeHeaders(connectionParams.headers, headers))
        is McpConnectionParameters.Stdio -> connectionParams
      }
    return buildAsyncSessionWithTransport(params, transportBuilder, progressConsumers)
  }

  companion object {
    internal const val DEFAULT_MAX_SESSIONS = DEFAULT_MAX_MCP_SESSIONS

    /**
     * Initializes an asynchronous MCP client session.
     *
     * @param connectionParams The parameters for the MCP connection.
     * @param transportBuilder The builder for the MCP transport.
     * @param progressConsumers The progress consumers for the MCP client.
     * @return An initialized McpAsyncClient.
     */
    @JvmStatic
    fun initializeAsyncSession(
      connectionParams: McpConnectionParameters,
      transportBuilder: McpTransportBuilder = DefaultMcpTransportBuilder(),
      progressConsumers: List<(McpSchema.ProgressNotification) -> Unit> = emptyList(),
    ): McpAsyncClient =
      buildAsyncSessionWithTransport(connectionParams, transportBuilder, progressConsumers).first

    private fun buildAsyncSessionWithTransport(
      connectionParams: McpConnectionParameters,
      transportBuilder: McpTransportBuilder,
      progressConsumers: List<(McpSchema.ProgressNotification) -> Unit>,
    ): Pair<McpAsyncClient, McpClientTransport> {
      val (initializationTimeout: Duration?, requestTimeout: Duration?) =
        when (connectionParams) {
          is McpConnectionParameters.Stdio -> null to connectionParams.timeoutDuration
          is McpConnectionParameters.Sse ->
            connectionParams.timeout to connectionParams.sseReadTimeout
          is McpConnectionParameters.StreamableHttp ->
            connectionParams.timeout to connectionParams.readTimeout
        }

      val transport: McpClientTransport =
        SafeMcpClientTransport(transportBuilder.build(connectionParams))
      val builder =
        McpClient.async(transport)
          .initializationTimeout(initializationTimeout ?: Duration.ofMinutes(5))
          .requestTimeout(requestTimeout ?: Duration.ofMinutes(5))
          .capabilities(ClientCapabilities.builder().build())
          .loggingConsumer { notification ->
            mono {
                val data = notification.data()
                when (notification.level()) {
                  McpSchema.LoggingLevel.DEBUG -> logger.debug { data.toString() }
                  McpSchema.LoggingLevel.INFO,
                  McpSchema.LoggingLevel.NOTICE -> logger.info { data.toString() }
                  McpSchema.LoggingLevel.WARNING -> logger.warn { data.toString() }
                  McpSchema.LoggingLevel.ERROR,
                  McpSchema.LoggingLevel.CRITICAL,
                  McpSchema.LoggingLevel.ALERT,
                  McpSchema.LoggingLevel.EMERGENCY -> logger.error { data.toString() }
                  null -> logger.info { data.toString() }
                }
                null
              }
              .then()
          }

      for (consumer in progressConsumers) {
        builder.progressConsumer { notification -> mono { consumer(notification) }.then() }
      }
      return builder.build() to transport
    }

    private val logger = LoggerFactory.getLogger(McpSessionManager::class)

    private fun closedSessionError(duringOpen: Boolean): IllegalStateException =
      IllegalStateException(
        if (duringOpen) "McpSessionManager was closed while opening session."
        else "McpSessionManager is closed."
      )

    private fun unwrapOpenFailure(t: Throwable?): Throwable {
      var cur = t
      while (cur is CancellationException && cur.cause != null && cur.cause !== cur) {
        cur = cur.cause
      }
      return cur ?: IllegalStateException("MCP session open job completed without a result.")
    }
  }
}
