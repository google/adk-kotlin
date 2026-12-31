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

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.testToolContext
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import io.modelcontextprotocol.client.McpAsyncClient
import io.modelcontextprotocol.client.transport.ServerParameters
import io.modelcontextprotocol.json.TypeRef
import io.modelcontextprotocol.spec.McpClientTransport
import io.modelcontextprotocol.spec.McpSchema
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.time.Duration
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

class McpSessionPoolAndLockingTest {

  private val sseParams = McpConnectionParameters.Sse(url = "http://localhost:1234")

  // --- Layer 1: SafeMcpClient, SafeMcpClientTransport, Headers & SessionKey ---

  @Test
  fun safeTransport_guardsPostCloseConnectAndSend_andCleansUpLateAsyncConnect(): Unit =
    runBlocking {
      // 1) After close(), both connect() and sendMessage() reject without invoking delegate.
      val delegateConnects = AtomicInteger(0)
      val delegateSends = AtomicInteger(0)
      val delegateCloses = AtomicInteger(0)
      val guarded =
        SafeMcpClientTransport(
          hangingTransport(
            onConnect = {
              delegateConnects.incrementAndGet()
              Mono.empty()
            },
            onSend = {
              delegateSends.incrementAndGet()
              Mono.empty()
            },
            onClose = { delegateCloses.incrementAndGet() },
          )
        )
      guarded.close()
      assertFailsWith<IllegalStateException> { guarded.connect { it }.awaitSingleOrNull() }
      assertFailsWith<IllegalStateException> {
        guarded
          .sendMessage(McpSchema.JSONRPCNotification("2.0", "notifications/initialized", null))
          .awaitSingleOrNull()
      }
      assertEquals(0, delegateConnects.get())
      assertEquals(0, delegateSends.get())
      assertEquals(1, delegateCloses.get())

      // 2) Slow async connect() finishing AFTER close() still triggers delegate teardown via
      //    doFinally (covers StdioClientTransport >100ms ProcessBuilder.start()).
      val slowConnectSink = CompletableDeferred<reactor.core.publisher.MonoSink<Void>>()
      val slowConnectFinished = AtomicBoolean(false)
      val closedAfterSlowConnect = AtomicBoolean(false)
      val slowManager =
        McpSessionManager(
          sseParams,
          transportBuilder =
            transportBuilder {
              hangingTransport(
                onConnect = {
                  Mono.create<Void> { sink -> slowConnectSink.complete(sink) }
                    .doOnTerminate { slowConnectFinished.set(true) }
                },
                onClose = { if (slowConnectFinished.get()) closedAfterSlowConnect.set(true) },
              )
            },
        )
      withTimeout(5.seconds) {
        val leader =
          async(Dispatchers.Default) { runCatching { slowManager.getSession(authHeaders("slow")) } }
        val sink = slowConnectSink.await()
        slowManager.close()
        assertClosedStateError(leader.await().exceptionOrNull())
        sink.success()
        assertTrue(
          closedAfterSlowConnect.get(),
          "Expected SafeMcpClientTransport.doFinally to close delegate after slow connect finishes.",
        )
      }

      // 3) Synchronous re-entrant close() and closeGracefully() -> doFinally do not
      //    stack-overflow or double-close.
      val reentrantSink = Sinks.empty<Void>()
      val reentrantCloseCount = AtomicInteger(0)
      val reentrantTransport =
        SafeMcpClientTransport(
          hangingTransport(
            onConnect = { reentrantSink.asMono() },
            onClose = {
              reentrantCloseCount.incrementAndGet()
              reentrantSink.tryEmitEmpty()
            },
          )
        )
      val sub = reentrantTransport.connect { it }.subscribe()
      reentrantTransport.close()
      sub.dispose()
      assertEquals(1, reentrantCloseCount.get())

      val reentrantGracefulSink = Sinks.empty<Void>()
      val reentrantGracefulCloseCount = AtomicInteger(0)
      val reentrantGracefulTransport =
        SafeMcpClientTransport(
          hangingTransport(
            onConnect = { reentrantGracefulSink.asMono() },
            onClose = {
              reentrantGracefulCloseCount.incrementAndGet()
              reentrantGracefulSink.tryEmitEmpty()
            },
          )
        )
      val gracefulSub = reentrantGracefulTransport.connect { it }.subscribe()
      reentrantGracefulTransport.closeGracefully().awaitSingleOrNull()
      gracefulSub.dispose()
      assertEquals(1, reentrantGracefulCloseCount.get())

      // 4) SSE-style TOCTOU: close() fires after connect() passes its initial closed check but
      //    before delegate.connect() finishes registering a stalled long-lived subscription.
      val sseRegistered = AtomicBoolean(false)
      val sseClosedAfterRegister = AtomicBoolean(false)
      lateinit var sseGuarded: SafeMcpClientTransport
      sseGuarded =
        SafeMcpClientTransport(
          hangingTransport(
            onConnect = {
              Mono.create<Void> {
                // Simulate close() winning on another thread before sseSubscription is stored.
                sseGuarded.close()
                sseRegistered.set(true)
                // Never completes (stalled SSE endpoint).
              }
            },
            onClose = { if (sseRegistered.get()) sseClosedAfterRegister.set(true) },
          )
        )
      val sseSub = sseGuarded.connect { it }.subscribe()
      try {
        assertTrue(
          sseClosedAfterRegister.get(),
          "Expected post-subscribe closed check to tear down stalled SSE registration.",
        )
      } finally {
        sseSub.dispose()
      }

      // 5) SafeMcpClient.closeQuietly() is idempotent across sequential and concurrent calls.
      val singleCloseCount = AtomicInteger(0)
      val safeClient = SafeMcpClient(countingClient(singleCloseCount))
      val closeJobs = List(8) { async(Dispatchers.Default) { safeClient.closeQuietly() } }
      closeJobs.awaitAll()
      safeClient.closeQuietly()
      assertEquals(1, singleCloseCount.get())
    }

  @Test
  fun midConnectNpeFallback_closesTransportDirectlyWhileDefaultInitializationMcpSessionIsNull():
    Unit = runBlocking {
    // Block synchronously inside connect() BEFORE McpClientSession constructor returns so
    // LifecycleInitializer$DefaultInitialization.mcpSession() is genuinely null when close() runs.
    // McpAsyncClient.close() throws NullPointerException and skips transport.close(), proving
    // SafeMcpClient.closeQuietly()'s direct transport fallback is exercised (non-vacuous).
    val enteredSyncConnect = CountDownLatch(1)
    val releaseSyncConnect = CountDownLatch(1)
    val transportClosed = CountDownLatch(1)
    val transportCloseCount = AtomicInteger(0)
    val manager =
      McpSessionManager(
        sseParams,
        transportBuilder =
          transportBuilder {
            hangingTransport(
              onConnect = {
                enteredSyncConnect.countDown()
                assertTrue(releaseSyncConnect.await(5, TimeUnit.SECONDS))
                Mono.never()
              },
              onClose = {
                transportCloseCount.incrementAndGet()
                transportClosed.countDown()
              },
            )
          },
      )

    withTimeout(5.seconds) {
      val leader =
        async(Dispatchers.IO) { runCatching { manager.getSession(authHeaders("mid-connect")) } }
      assertTrue(enteredSyncConnect.await(5, TimeUnit.SECONDS))
      // close() runs while connect() is still blocked (mcpSession() == null -> NPE in
      // client.close).
      manager.close()
      assertTrue(
        transportClosed.await(2, TimeUnit.SECONDS),
        "SafeMcpClient fallback must close transport directly while connect() is still blocked.",
      )
      assertTrue(transportCloseCount.get() >= 1)
      releaseSyncConnect.countDown()
      assertClosedStateError(leader.await().exceptionOrNull())
    }
  }

  @Test
  fun headers_snapshotAtEntry_deduplicateCaseCollidingKeys_andRedactToString(): Unit = runBlocking {
    // 1) Delimiter collision and case-insensitive key matching.
    val (c1, c2) = List(2) { mock<McpAsyncClient>() }
    val keyManager = managerWithClients(clients = arrayOf(c1, c2))
    val spoofed = keyManager.getSession(mapOf("A" to "1, B=2"))
    val legitimate = keyManager.getSession(mapOf("A" to "1", "B" to "2"))
    assertNotSame(spoofed, legitimate)
    assertSame(legitimate, keyManager.getSession(mapOf("a" to "1", "b" to "2")))
    keyManager.close()

    // 2) SessionKey.Http.toString() omits secret values.
    val secretKey =
      sessionKeyFor(sseParams, mapOf("Authorization" to "Bearer top-secret-token-xyz"))
    assertTrue(secretKey.toString().contains("authorization"))
    assertFalse(secretKey.toString().contains("top-secret-token-xyz"))

    // 3) createAsyncSession snapshots mutable overrides and deduplicates case-colliding keys
    //    across both base connection params and dynamic overrides.
    var capturedParams: McpConnectionParameters.Sse? = null
    val baseWithAuth =
      sseParams.copy(headers = mapOf("Authorization" to "Bearer base-token", "X-Base" to "keep"))
    val createManager =
      McpSessionManager(
        baseWithAuth,
        transportBuilder =
          transportBuilder { params ->
            capturedParams = params as McpConnectionParameters.Sse
            hangingTransport(onClose = {})
          },
      )
    val callerHeaders =
      linkedMapOf("Authorization" to "Bearer user-A", "authorization" to "Bearer user-1")
    val client = createManager.createAsyncSession(callerHeaders)
    callerHeaders["authorization"] = "Bearer user-2"
    callerHeaders["X-Extra"] = "mutated"

    val captured = checkNotNull(capturedParams).headers
    assertNotSame(callerHeaders, captured)
    assertEquals(mapOf("authorization" to "Bearer user-1", "X-Base" to "keep"), captured)
    client.close()
    createManager.close()

    // 4) Mutating caller's MutableMap between getSession() entry and open cannot poison pool key.
    val openEntered = CompletableDeferred<Unit>()
    val releaseOpen = CompletableDeferred<Unit>()
    val openedHeaders = mutableListOf<Map<String, String>>()
    val toctouManager =
      McpSessionManager(
        sseParams,
        sessionOpener = { headers ->
          openEntered.complete(Unit)
          releaseOpen.await()
          openedHeaders += headers
          mock<McpAsyncClient>()
        },
      )
    val mutableHeaders = mutableMapOf("Authorization" to "Bearer user-1")
    withTimeout(5.seconds) {
      val pending = async(Dispatchers.Default) { toctouManager.getSession(mutableHeaders) }
      openEntered.await()
      mutableHeaders["Authorization"] = "Bearer user-2"
      releaseOpen.complete(Unit)
      pending.await()
    }
    assertEquals(listOf(mapOf("Authorization" to "Bearer user-1")), openedHeaders)
    toctouManager.close()
  }

  // --- Layer 2: Bounded LRU, Active Leasing, Single-Flight, Cancellation, Real Transports ---

  @Test
  fun rotatingAuthHeaders_evictsLeastRecentlyUsedSessionsAtPoolCap(): Unit = runBlocking {
    val uniqueTokens = 250
    val opened = AtomicInteger(0)
    val closedDuringRun = AtomicInteger(0)
    val manager =
      McpSessionManager(
        sseParams,
        sessionOpener = {
          opened.incrementAndGet()
          countingClient(closedDuringRun)
        },
      )

    repeat(uniqueTokens) { i -> manager.getSession(authHeaders("rotating-token-$i")) }

    val evictedDuringRun = closedDuringRun.get()
    val liveRetained = opened.get() - evictedDuringRun
    val beforeClose = manager.snapshotForDebug()
    assertEquals(McpSessionManager.DEFAULT_MAX_SESSIONS, beforeClose.open)
    assertEquals(0, beforeClose.opening)
    assertEquals(0, beforeClose.retiring)
    assertEquals(0, beforeClose.totalLeases)

    manager.close()
    assertEquals(uniqueTokens - McpSessionManager.DEFAULT_MAX_SESSIONS, evictedDuringRun)
    assertEquals(McpSessionManager.DEFAULT_MAX_SESSIONS, liveRetained)
    assertEquals(uniqueTokens, closedDuringRun.get())
    assertEquals(0, manager.snapshotForDebug().open)
  }

  @Test
  fun lruEviction_preservesRecentlyAccessedAndActiveLeasedSessionsOverIdle(): Unit = runBlocking {
    val (clientA, clientB, clientC) = List(3) { mock<McpAsyncClient>() }
    val manager = managerWithClients(maxSessions = 2, clientA, clientB, clientC)

    assertSame(clientA, manager.getSession(authHeaders("A")))
    assertSame(clientB, manager.getSession(authHeaders("B")))
    assertSame(clientA, manager.getSession(authHeaders("A")))
    assertSame(clientC, manager.getSession(authHeaders("C")))

    verify(clientB, times(1)).close()
    verify(clientA, never()).close()
    verify(clientC, never()).close()
    assertSame(clientA, manager.getSession(authHeaders("A")))
    manager.close()

    // Idle-first LRU: even when leased A is older than idle B, opening C evicts idle B first.
    val (leasedA, idleB, incomingC) = List(3) { mock<McpAsyncClient>() }
    val idleFirst = managerWithClients(maxSessions = 2, leasedA, idleB, incomingC)
    val leaseAStarted = CompletableDeferred<Unit>()
    val releaseLeaseA = CompletableDeferred<Unit>()
    withTimeout(5.seconds) {
      val leaseAJob =
        launch(Dispatchers.Default) {
          idleFirst.withSession(authHeaders("A")) { client ->
            assertSame(leasedA, client)
            leaseAStarted.complete(Unit)
            releaseLeaseA.await()
          }
        }
      leaseAStarted.await()
      assertSame(idleB, idleFirst.getSession(authHeaders("B")))
      assertSame(incomingC, idleFirst.getSession(authHeaders("C")))

      verify(idleB, times(1)).close()
      verify(leasedA, never()).close()
      assertSame(leasedA, idleFirst.getSession(authHeaders("A")))
      releaseLeaseA.complete(Unit)
      leaseAJob.join()
    }
    idleFirst.close()
  }

  @Test
  fun activeLease_defersClosingEvictedAndStaleSessionsUntilAllRpcsComplete(): Unit = runBlocking {
    // 1) Capacity overflow skips leased sessions and trims idle overflow on lease release.
    val (clientA, clientB, clientC) = List(3) { mock<McpAsyncClient>() }
    val manager = managerWithClients(maxSessions = 2, clientA, clientB, clientC)
    val leaseAStarted = CompletableDeferred<Unit>()
    val leaseBStarted = CompletableDeferred<Unit>()
    val releaseA = CompletableDeferred<Unit>()
    val releaseB = CompletableDeferred<Unit>()

    withTimeout(5.seconds) {
      val jobA =
        launch(Dispatchers.Default) {
          manager.withSession(authHeaders("A")) {
            leaseAStarted.complete(Unit)
            releaseA.await()
          }
        }
      leaseAStarted.await()
      val jobB =
        launch(Dispatchers.Default) {
          manager.withSession(authHeaders("B")) {
            leaseBStarted.complete(Unit)
            releaseB.await()
          }
        }
      leaseBStarted.await()

      // Opening C exceeds maxSessions = 2 while A and B are both leased; A stays OPEN in pool.
      assertSame(clientC, manager.getSession(authHeaders("C")))
      verify(clientA, never()).close()
      val overflow = manager.snapshotForDebug()
      assertEquals(3, overflow.open)
      assertEquals(0, overflow.retiring)
      assertEquals(2, overflow.totalLeases)

      // Releasing LRU lease A trims idle overflow back to maxSessions = 2 and closes A.
      releaseA.complete(Unit)
      jobA.join()
      verify(clientA, times(1)).close()
      val afterA = manager.snapshotForDebug()
      assertEquals(2, afterA.open)
      assertEquals(0, afterA.retiring)

      releaseB.complete(Unit)
      jobB.join()
      verify(clientB, never()).close()
    }
    manager.close()
    verify(clientB, times(1)).close()
    verify(clientC, times(1)).close()

    // 2) Stale replacement of a leased session defers closing the stale client until active RPC
    // exits.
    val (staleClient, replacementClient) = List(2) { mock<McpAsyncClient>() }
    val staleMgr = managerWithClients(maxSessions = 2, staleClient, replacementClient)
    val rpcStarted = CompletableDeferred<Unit>()
    val releaseRpc = CompletableDeferred<Unit>()
    withTimeout(5.seconds) {
      val rpcJob =
        launch(Dispatchers.Default) {
          staleMgr.withSession(authHeaders("shared")) { client ->
            assertSame(staleClient, client)
            rpcStarted.complete(Unit)
            releaseRpc.await()
          }
        }
      rpcStarted.await()
      assertSame(replacementClient, staleMgr.getSession(authHeaders("shared"), stale = staleClient))
      verify(staleClient, never()).close()
      assertEquals(1, staleMgr.snapshotForDebug().retiring)

      releaseRpc.complete(Unit)
      rpcJob.join()
      verify(staleClient, times(1)).close()
      assertEquals(0, staleMgr.snapshotForDebug().retiring)
    }
    staleMgr.close()

    // 3) Multiple concurrent leases on an overflow slot: close is deferred until the LAST active
    //    lease exits (activeLeases: 2 -> 1 -> 0).
    val (sharedA, clientB2) = List(2) { mock<McpAsyncClient>() }
    val multiLeaseMgr = managerWithClients(maxSessions = 1, sharedA, clientB2)
    val lease1Entered = CompletableDeferred<Unit>()
    val lease2Entered = CompletableDeferred<Unit>()
    val releaseLease1 = CompletableDeferred<Unit>()
    val releaseLease2 = CompletableDeferred<Unit>()
    withTimeout(5.seconds) {
      val job1 =
        launch(Dispatchers.Default) {
          multiLeaseMgr.withSession(authHeaders("A")) { client ->
            assertSame(sharedA, client)
            lease1Entered.complete(Unit)
            releaseLease1.await()
          }
        }
      lease1Entered.await()
      val job2 =
        launch(Dispatchers.Default) {
          multiLeaseMgr.withSession(authHeaders("A")) { client ->
            assertSame(sharedA, client)
            lease2Entered.complete(Unit)
            releaseLease2.await()
          }
        }
      lease2Entered.await()
      assertEquals(2, multiLeaseMgr.snapshotForDebug().totalLeases)

      // Opening B exceeds maxSessions = 1 while A holds 2 leases -> A stays OPEN with 2 leases.
      assertSame(clientB2, multiLeaseMgr.getSession(authHeaders("B")))
      verify(sharedA, never()).close()
      val bothLeased = multiLeaseMgr.snapshotForDebug()
      assertEquals(2, bothLeased.open)
      assertEquals(0, bothLeased.retiring)
      assertEquals(2, bothLeased.totalLeases)

      // First lease exits: activeLeases drops 2 -> 1, must NOT close yet.
      releaseLease1.complete(Unit)
      job1.join()
      verify(sharedA, never()).close()
      val oneLease = multiLeaseMgr.snapshotForDebug()
      assertEquals(2, oneLease.open)
      assertEquals(0, oneLease.retiring)
      assertEquals(1, oneLease.totalLeases)

      // Second lease exits: activeLeases drops 1 -> 0, idle overflow trims and closes strictly
      // once.
      releaseLease2.complete(Unit)
      job2.join()
      verify(sharedA, times(1)).close()
      val drained = multiLeaseMgr.snapshotForDebug()
      assertEquals(1, drained.open)
      assertEquals(0, drained.retiring)
      assertEquals(0, drained.totalLeases)
    }
    multiLeaseMgr.close()
  }

  @Test
  fun distinctHeaderKeys_initializeConcurrentlyWithoutHeadOfLineBlocking(): Unit = runBlocking {
    val userAEntered = CompletableDeferred<Unit>()
    val userBFinished = CompletableDeferred<Unit>()
    val totalOpens = AtomicInteger(0)
    val activeOpens = AtomicInteger(0)
    val maxConcurrentOpens = AtomicInteger(0)
    val manager =
      McpSessionManager(
        sseParams,
        maxSessions = 2,
        sessionOpener = { headers ->
          totalOpens.incrementAndGet()
          val current = activeOpens.incrementAndGet()
          maxConcurrentOpens.accumulateAndGet(current, ::maxOf)
          try {
            if (headers["Authorization"] == "Bearer user-A") {
              userAEntered.complete(Unit)
              userBFinished.await()
            }
            mock<McpAsyncClient>()
          } finally {
            activeOpens.decrementAndGet()
          }
        },
      )

    withTimeout(5.seconds) {
      val userAJob = launch(Dispatchers.Default) { manager.getSession(authHeaders("user-A")) }
      userAEntered.await()
      // Open user-B, user-C, and user-D while user-A is still OPENING at the LRU head
      // (maxSessions = 2): eviction must skip OPENING user-A and evict OPEN user-B instead.
      val clientB = manager.getSession(authHeaders("user-B"))
      manager.getSession(authHeaders("user-C"))
      manager.getSession(authHeaders("user-D"))
      verify(clientB, times(1)).close()
      userBFinished.complete(Unit)
      userAJob.join()
    }
    assertEquals(2, manager.snapshotForDebug().open)
    assertEquals(4, totalOpens.get(), "Eviction must skip still-opening user-A.")
    manager.close()
    assertTrue(maxConcurrentOpens.get() >= 2, "Expected distinct keys to open concurrently.")
  }

  @Test
  fun sameKeyConcurrentCallers_deduplicateSingleFlightOpen(): Unit = runBlocking {
    val openEntered = CompletableDeferred<Unit>()
    val releaseOpen = CompletableDeferred<Unit>()
    val opens = AtomicInteger(0)
    val sharedClient = mock<McpAsyncClient>()
    val manager =
      McpSessionManager(
        sseParams,
        sessionOpener = {
          opens.incrementAndGet()
          openEntered.complete(Unit)
          releaseOpen.await()
          sharedClient
        },
      )

    val headers = authHeaders("same-user")
    val first = async(Dispatchers.Default) { manager.getSession(headers) }
    openEntered.await()
    val second =
      async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        manager.getSession(headers)
      }
    val third =
      async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        manager.getSession(headers)
      }
    releaseOpen.complete(Unit)

    val results = awaitAll(first, second, third)
    manager.close()
    assertEquals(1, opens.get())
    results.forEach { assertSame(sharedClient, it) }
  }

  @Test
  fun waiterCancellation_keepsOpenAliveForSiblingWaiter_andAbortsWhenLastWaiterCancels(): Unit =
    runBlocking {
      // Sub-case A: Caller A cancels while Caller B is waiting -> single-flight open continues
      // uninterrupted (1 open total, zero wasted reconnect).
      val openEntered = CompletableDeferred<Unit>()
      val releaseOpen = CompletableDeferred<Unit>()
      val openAttempts = AtomicInteger(0)
      val sharedClient = mock<McpAsyncClient>()
      val siblingManager =
        McpSessionManager(
          sseParams,
          sessionOpener = {
            openAttempts.incrementAndGet()
            openEntered.complete(Unit)
            releaseOpen.await()
            sharedClient
          },
        )
      val headers = authHeaders("shared-user")
      withTimeout(5.seconds) {
        val callerA = launch(Dispatchers.Default) { siblingManager.getSession(headers) }
        openEntered.await()
        val callerB =
          async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            siblingManager.getSession(headers)
          }
        callerA.cancelAndJoin()
        releaseOpen.complete(Unit)
        assertSame(sharedClient, callerB.await())
      }
      assertEquals(1, openAttempts.get())
      siblingManager.close()

      // Sub-case B: Sole waiter cancels mid-open -> openJob is cancelled and transport is closed
      // immediately; a later caller opens a fresh session cleanly.
      val sendEntered = CompletableDeferred<Unit>()
      val transportClosed = CompletableDeferred<Unit>()
      val abortManager =
        McpSessionManager(
          sseParams,
          transportBuilder =
            transportBuilder {
              hangingTransport(
                onSend = {
                  sendEntered.complete(Unit)
                  Mono.never()
                },
                onClose = { transportClosed.complete(Unit) },
              )
            },
        )
      withTimeout(5.seconds) {
        val soleCaller =
          launch(Dispatchers.Default) { abortManager.getSession(authHeaders("solo")) }
        sendEntered.await()
        soleCaller.cancelAndJoin()
        transportClosed.await()
        assertEquals(0, abortManager.snapshotForDebug().opening)
        assertEquals(0, abortManager.snapshotForDebug().open)
      }
      abortManager.close()
    }

  @Test
  fun leaderCancelRacingClose_neverOpensPostCloseSession(): Unit = runBlocking {
    val closedAfterReturn = AtomicBoolean(false)
    val openedAfterClose = AtomicInteger(0)

    repeat(200) {
      closedAfterReturn.set(false)
      val leaderEntered = CompletableDeferred<Unit>()
      val releaseAfterClose = CompletableDeferred<Unit>()
      val manager =
        McpSessionManager(
          sseParams,
          sessionOpener = {
            if (closedAfterReturn.get()) openedAfterClose.incrementAndGet()
            leaderEntered.complete(Unit)
            releaseAfterClose.await()
            mock<McpAsyncClient>()
          },
        )
      val headers = authHeaders("race-user")
      withTimeout(5.seconds) {
        val leader = launch(Dispatchers.Default) { runCatching { manager.getSession(headers) } }
        leaderEntered.await()
        // Alternate between sole-waiter abort racing close() and multi-waiter joiners racing
        // close().
        val joiners =
          if (openedAfterClose.get() == 0 && (leader.hashCode() and 1) == 0) {
            emptyList()
          } else {
            List(2) {
              async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                runCatching { manager.getSession(headers) }
              }
            }
          }
        val cancelTask = launch(Dispatchers.Default) { leader.cancel() }
        val closeTask =
          launch(Dispatchers.Default) {
            manager.close()
            closedAfterReturn.set(true)
          }
        cancelTask.join()
        closeTask.join()
        releaseAfterClose.complete(Unit)
        leader.join()
        joiners.forEach { assertClosedStateError(it.await().exceptionOrNull()) }
      }
      manager.close()
    }
    assertEquals(0, openedAfterClose.get(), "Waiters must not open sessions after close() returns.")
  }

  @Test
  fun openFailure_clearsSlotAndAllowsSubsequentRecovery(): Unit = runBlocking {
    val openEntered = CompletableDeferred<Unit>()
    val releaseFailure = CompletableDeferred<Unit>()
    val attempts = AtomicInteger(0)
    val recoveredClient = mock<McpAsyncClient>()
    val manager =
      McpSessionManager(
        sseParams,
        sessionOpener = {
          if (attempts.incrementAndGet() == 1) {
            openEntered.complete(Unit)
            releaseFailure.await()
            throw IOException("transient handshake failure")
          } else {
            recoveredClient
          }
        },
      )

    val headers = authHeaders("flaky-user")
    withTimeout(5.seconds) {
      val leader = async(Dispatchers.Default) { runCatching { manager.getSession(headers) } }
      openEntered.await()
      val joiner =
        async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
          runCatching { manager.getSession(headers) }
        }
      releaseFailure.complete(Unit)

      assertTrue(leader.await().exceptionOrNull() is IOException)
      assertTrue(joiner.await().exceptionOrNull() is IOException)
      assertEquals(0, manager.snapshotForDebug().opening)
      assertSame(recoveredClient, manager.getSession(headers))
    }
    assertEquals(2, attempts.get())
    manager.close()

    // 2) Real transport initialize() failure closes the newly-created transport immediately.
    val failedTransportCloses = AtomicInteger(0)
    val initFailManager =
      McpSessionManager(
        sseParams,
        transportBuilder =
          transportBuilder {
            hangingTransport(
              onSend = { Mono.error(IOException("initialize send failed")) },
              onClose = { failedTransportCloses.incrementAndGet() },
            )
          },
      )
    val thrown =
      runCatching { initFailManager.getSession(authHeaders("init-fail")) }.exceptionOrNull()
    assertTrue(thrown != null)
    assertEquals(
      1,
      failedTransportCloses.get(),
      "Failed initialize() must close created transport.",
    )
    assertEquals(0, initFailManager.snapshotForDebug().opening)
    assertEquals(0, initFailManager.snapshotForDebug().open)
    initFailManager.close()
  }

  @Test
  fun close_unblocksInFlightOpensAcrossHangingSendRealHttpAndStdioTransports(): Unit = runBlocking {
    // 1) Hanging sendMessage: close() fails both leader and joiner immediately.
    val sendEntered = CompletableDeferred<Unit>()
    val sendClosed = AtomicBoolean(false)
    val sendManager =
      McpSessionManager(
        sseParams,
        transportBuilder =
          transportBuilder {
            hangingTransport(
              onSend = {
                sendEntered.complete(Unit)
                Mono.never()
              },
              onClose = { sendClosed.set(true) },
            )
          },
      )
    withTimeout(5.seconds) {
      val headers = authHeaders("hung-send")
      val leader = async(Dispatchers.Default) { runCatching { sendManager.getSession(headers) } }
      sendEntered.await()
      val joiner =
        async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
          runCatching { sendManager.getSession(headers) }
        }
      sendManager.close()
      assertClosedStateError(leader.await().exceptionOrNull())
      assertClosedStateError(joiner.await().exceptionOrNull())
      assertTrue(sendClosed.get())
    }

    // 2) Real HttpClientSseClientTransport & HttpClientStreamableHttpTransport close() races
    //    with an isolated blackhole ServerSocket per case (prevents cross-case accept leakage).
    val defaultBuilder = DefaultMcpTransportBuilder()
    for (kind in listOf("SSE", "StreamableHttp")) {
      for (waitForAccept in listOf(false, true)) {
        withIsolatedBlackholeServer { port, accepted ->
          val params =
            if (kind == "SSE") {
              McpConnectionParameters.Sse(
                url = "http://127.0.0.1:$port/sse",
                timeout = Duration.ofSeconds(30),
                sseReadTimeout = Duration.ofSeconds(30),
              )
            } else {
              McpConnectionParameters.StreamableHttp(
                url = "http://127.0.0.1:$port/mcp",
                timeout = Duration.ofSeconds(30),
                readTimeout = Duration.ofSeconds(30),
              )
            }
          val built = CompletableDeferred<Unit>()
          val realManager =
            McpSessionManager(
              params,
              transportBuilder =
                transportBuilder { p ->
                  built.complete(Unit)
                  defaultBuilder.build(p)
                },
            )
          withTimeout(10.seconds) {
            val leader =
              async(Dispatchers.Default) {
                runCatching { realManager.getSession(authHeaders("real-$kind-$waitForAccept")) }
              }
            built.await()
            if (waitForAccept) {
              leader.invokeOnCompletion {
                if (!accepted.isCompleted) {
                  accepted.completeExceptionally(
                    IllegalStateException("Leader finished before TCP accept ($kind)")
                  )
                }
              }
              accepted.await()
            }
            val closeStartNanos = System.nanoTime()
            realManager.close()
            assertClosedStateError(leader.await().exceptionOrNull())
            val closeAndUnblockMs = (System.nanoTime() - closeStartNanos) / 1_000_000
            assertTrue(
              closeAndUnblockMs < 3_000,
              "Expected close() + unblock for $kind (waitForAccept=$waitForAccept) < 3000ms, got ${closeAndUnblockMs}ms",
            )
          }
        }
      }
    }

    // 3) Real StdioClientTransport close() unblocks hung handshake and terminates spawned /bin/cat.
    if (File("/bin/cat").canExecute()) {
      val beforePids = ProcessHandle.current().children().map { it.pid() }.toList().toSet()
      val stdioParams =
        McpConnectionParameters.Stdio(
          serverParameters = ServerParameters.builder("/bin/cat").build(),
          timeoutDuration = Duration.ofSeconds(30),
        )
      val stdioManager = McpSessionManager(stdioParams)
      try {
        withTimeout(5.seconds) {
          val leader = async(Dispatchers.Default) { runCatching { stdioManager.getSession() } }
          var spawned: ProcessHandle? = null
          while (spawned == null) {
            spawned =
              ProcessHandle.current()
                .children()
                .filter {
                  it.pid() !in beforePids && it.info().command().orElse("").endsWith("/cat")
                }
                .findFirst()
                .orElse(null)
            if (spawned == null) delay(10)
          }
          stdioManager.close()
          assertClosedStateError(leader.await().exceptionOrNull())
          spawned.onExit().get(2, TimeUnit.SECONDS)
          assertFalse(
            spawned.isAlive,
            "Expected spawned /bin/cat subprocess to exit after close().",
          )
        }
      } finally {
        stdioManager.close()
      }
    }
  }

  @Test
  fun waiterResumingAfterEvictionOrClose_neverReturnsClosedClient(): Unit = runBlocking {
    suspend fun runGatedJoin(
      maxSessions: Int = McpSessionManager.DEFAULT_MAX_SESSIONS,
      extraClients: List<McpAsyncClient> = emptyList(),
      whilePaused: suspend (McpSessionManager, McpAsyncClient) -> Unit,
    ): Pair<McpAsyncClient, Result<McpAsyncClient>> {
      val closedA = AtomicInteger(0)
      val clientA = countingClient(closedA)
      val entered = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val queue = ArrayDeque(listOf(clientA) + extraClients)
      val manager =
        McpSessionManager(
          sseParams,
          maxSessions = maxSessions,
          sessionOpener = {
            val next = queue.removeFirst()
            if (next === clientA) {
              entered.complete(Unit)
              release.await()
            }
            next
          },
        )
      val gate = GateDispatcher()
      return try {
        withTimeout(5.seconds) {
          val leader = async(Dispatchers.Default) { manager.getSession(authHeaders("A")) }
          entered.await()
          val joiner =
            async(gate, start = CoroutineStart.UNDISPATCHED) {
              runCatching { manager.getSession(authHeaders("A")) }
            }
          gate.holdNext = true
          release.complete(Unit)
          assertSame(clientA, leader.await())
          whilePaused(manager, clientA)
          assertEquals(1, closedA.get())
          gate.releaseAll()
          clientA to joiner.await()
        }
      } finally {
        manager.close()
      }
    }

    // Sub-case 1: stale replacement closes clientA before paused waiter resumes -> retries to
    // clientB without returning the closed client.
    val clientB = mock<McpAsyncClient>()
    val (replacedA, staleResult) =
      runGatedJoin(maxSessions = 2, extraClients = listOf(clientB)) { manager, clientA ->
        manager.getSession(authHeaders("A"), stale = clientA)
      }
    assertNotSame(replacedA, staleResult.getOrThrow())
    assertSame(clientB, staleResult.getOrThrow())

    // Sub-case 2: manager.close() closes clientA before paused waiter resumes ->
    // IllegalStateException.
    val (_, closeResult) = runGatedJoin { manager, _ -> manager.close() }
    assertClosedStateError(closeResult.exceptionOrNull())

    // Sub-case 3: stale replacement closes clientA AND THEN manager.close() runs before paused
    // waiter resumes -> closeCount detects the close and rejects without reopening a post-close
    // session.
    val (clientB2, shouldNeverOpen) = List(2) { mock<McpAsyncClient>() }
    val (_, replaceThenCloseResult) =
      runGatedJoin(maxSessions = 2, extraClients = listOf(clientB2, shouldNeverOpen)) {
        manager,
        clientA ->
        manager.getSession(authHeaders("A"), stale = clientA)
        manager.close()
      }
    assertClosedStateError(replaceThenCloseResult.exceptionOrNull())
    verify(shouldNeverOpen, never()).close()
  }

  @Test
  fun inFlightOpenFinishingAfterClose_closesLateClientAndNeverPools(): Unit = runBlocking {
    val openEntered = CompletableDeferred<Unit>()
    val releaseOpen = CountDownLatch(1)
    val lateClientClosed = AtomicInteger(0)
    val lateClient = countingClient(lateClientClosed)
    val postCloseClient = mock<McpAsyncClient>()
    val callCount = AtomicInteger(0)
    val manager =
      McpSessionManager(
        sseParams,
        sessionOpener = {
          if (callCount.incrementAndGet() == 1) {
            openEntered.complete(Unit)
            // Blocking wait ignores coroutine cancellation, simulating a late-returning SDK open.
            assertTrue(releaseOpen.await(5, TimeUnit.SECONDS))
            lateClient
          } else {
            postCloseClient
          }
        },
      )

    val headers = authHeaders("user-1")
    withTimeout(5.seconds) {
      val inFlight = async(Dispatchers.IO) { runCatching { manager.getSession(headers) } }
      openEntered.await()
      manager.close()
      assertTrue(inFlight.await().isFailure)
      releaseOpen.countDown()
      // Wait deterministically for the late opener to unwind and close lateClient.
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
      while (lateClientClosed.get() == 0 && System.nanoTime() < deadline) {
        delay(5)
      }
      assertEquals(1, lateClientClosed.get())
      assertSame(postCloseClient, manager.getSession(headers))
    }
    manager.close()

    // With closeIsTerminal = true (toolset-owned pool), post-close getSession() never opens again.
    val terminalOpens = AtomicInteger(0)
    val terminalManager =
      McpSessionManager(
        sseParams,
        closeIsTerminal = true,
        sessionOpener = {
          terminalOpens.incrementAndGet()
          mock<McpAsyncClient>()
        },
      )
    terminalManager.close()
    assertFailsWith<IllegalStateException> { terminalManager.getSession(headers) }
    assertEquals(0, terminalOpens.get())
  }

  // --- Layer 3: Heavy Multithreaded Stress Test ---

  @Test
  fun multithreadedStress_mixedOpensLeasesEvictionsStaleCancelsAndClose_zeroLeaksOrUseAfterClose():
    Unit = runBlocking {
    val maxSessions = 4
    val keySpace = 16

    repeat(5) { round ->
      val openedClients = ConcurrentHashMap.newKeySet<TrackedClient>()
      val totalOpened = AtomicInteger(0)
      val totalClosed = AtomicInteger(0)
      val useAfterCloseBeforeShutdown = AtomicInteger(0)
      val doubleClosed = AtomicInteger(0)
      val maxObservedOpen = AtomicInteger(0)
      val shuttingDown = AtomicBoolean(false)

      val manager =
        McpSessionManager(
          sseParams,
          maxSessions = maxSessions,
          closeIsTerminal = true,
          sessionOpener = { headers ->
            val rnd = Random(headers.hashCode().toLong() xor System.nanoTime())
            delay(rnd.nextInt(4).toLong())
            if (rnd.nextInt(12) == 0) {
              throw IOException("simulated transient open failure")
            }
            val tracked = TrackedClient()
            val client =
              mock<McpAsyncClient> {
                on { close() } doAnswer
                  {
                    if (tracked.closedCount.incrementAndGet() > 1) {
                      doubleClosed.incrementAndGet()
                    } else {
                      totalClosed.incrementAndGet()
                    }
                    if (!shuttingDown.get() && tracked.activeRpcs.get() > 0) {
                      useAfterCloseBeforeShutdown.incrementAndGet()
                    }
                    Unit
                  }
              }
            tracked.client = client
            openedClients.add(tracked)
            totalOpened.incrementAndGet()
            client
          },
        )
      val clientToTracked = ConcurrentHashMap<McpAsyncClient, TrackedClient>()

      withTimeout(15.seconds) {
        val workers =
          List(16) { workerId ->
            launch(if (workerId % 2 == 0) Dispatchers.Default else Dispatchers.IO) {
              val rnd = Random((round * 1000 + workerId).toLong())
              var lastClient: McpAsyncClient? = null
              repeat(40) { step ->
                val userKey = authHeaders("u-${rnd.nextInt(keySpace)}")
                val subJob = launch {
                  runCatching {
                    manager.withSession(
                      headers = userKey,
                      stale = if (rnd.nextInt(8) == 0) lastClient else null,
                    ) { client ->
                      lastClient = client
                      val tracked =
                        clientToTracked.computeIfAbsent(client) { c ->
                          openedClients.first { it.client === c }
                        }
                      tracked.activeRpcs.incrementAndGet()
                      try {
                        if (!shuttingDown.get() && tracked.closedCount.get() > 0) {
                          useAfterCloseBeforeShutdown.incrementAndGet()
                        }
                        maxObservedOpen.accumulateAndGet(manager.snapshotForDebug().open, ::maxOf)
                        delay(rnd.nextInt(3).toLong())
                        if (!shuttingDown.get() && tracked.closedCount.get() > 0) {
                          useAfterCloseBeforeShutdown.incrementAndGet()
                        }
                      } finally {
                        tracked.activeRpcs.decrementAndGet()
                      }
                    }
                  }
                  // Occasionally trigger stale invalidation on the client we just used.
                  if (lastClient != null && rnd.nextInt(6) == 0) {
                    runCatching {
                      manager.withSession(headers = userKey, stale = lastClient) { delay(1) }
                    }
                  }
                }
                // Randomly cancel some in-flight calls mid-open or mid-RPC.
                if ((step + workerId) % 7 == 0) {
                  delay(rnd.nextInt(3).toLong())
                  subJob.cancel()
                }
                subJob.join()
              }
            }
          }

        // Let half the chaos run, then race close() while workers are still active on the last
        // round; on earlier rounds let workers finish first to assert steady-state pool bounds.
        if (round == 4) {
          delay(40)
          shuttingDown.set(true)
          manager.close()
          workers.forEach { it.join() }
        } else {
          workers.forEach { it.join() }
          val steady = manager.snapshotForDebug()
          assertTrue(
            steady.open <= maxSessions,
            "Round $round: steady open ${steady.open} > $maxSessions",
          )
          assertEquals(0, steady.opening, "Round $round: leaked opening slots")
          assertEquals(0, steady.retiring, "Round $round: leaked retiring slots")
          assertEquals(0, steady.totalLeases, "Round $round: leaked active leases")
          shuttingDown.set(true)
          manager.close()
        }
      }

      // Wait briefly for any in-flight cancelled opener coroutine to unwind and close its client.
      val settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
      while (totalClosed.get() < totalOpened.get() && System.nanoTime() < settleDeadline) {
        delay(5)
      }

      assertEquals(
        0,
        useAfterCloseBeforeShutdown.get(),
        "Round $round: evicted/stale client was closed while an RPC was still active!",
      )
      assertEquals(0, doubleClosed.get(), "Round $round: client.close() was called more than once!")
      assertEquals(
        totalOpened.get(),
        totalClosed.get(),
        "Round $round: leaked MCP clients (opened=${totalOpened.get()}, closed=${totalClosed.get()})",
      )
      // Live open sessions may temporarily exceed maxSessions while > maxSessions distinct keys
      // hold active leases (steady-state open <= maxSessions is asserted above once workers exit).
      assertTrue(
        maxObservedOpen.get() <= keySpace,
        "Round $round: open pool exceeded distinct keys (${maxObservedOpen.get()} > $keySpace)",
      )
      val finalState = manager.snapshotForDebug()
      assertEquals(
        McpSessionManager.PoolDebugSnapshot(
          opening = 0,
          open = 0,
          retiring = 0,
          totalLeases = 0,
          closed = true,
        ),
        finalState,
      )
    }
  }

  // --- Layer 4: McpToolsetCore & McpToolset End-to-End Contracts ---

  @Test
  fun toolsetCore_closeDuringInFlightRpcOrAcquire_rejectsWithoutRetryOrLeak(): Unit = runBlocking {
    suspend fun verifyCloseDuringInFlight(
      headerProvider: (suspend (com.google.adk.kt.agents.ReadonlyContext) -> Map<String, String>)? =
        null,
      setup:
        suspend (McpToolsetCore, CompletableDeferred<Unit>, CompletableDeferred<Unit>) -> suspend (
          ) -> Any?,
      buildSession:
        suspend (CompletableDeferred<Unit>, CompletableDeferred<Unit>) -> McpClientSession,
    ) {
      val entered = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val opens = AtomicInteger(0)
      val closes = AtomicInteger(0)
      val toolset =
        McpToolsetCore(
          sessionManager =
            stubClientSessionManager(opens = opens, closes = closes) {
              buildSession(entered, release)
            },
          toolFactory = stubToolFactory(),
          headerProvider = headerProvider,
        )
      val action = setup(toolset, entered, release)
      withTimeout(5.seconds) {
        val pending = async(Dispatchers.Default) { runCatching { action() } }
        entered.await()
        toolset.close()
        release.complete(Unit)
        assertClosedStateError(pending.await().exceptionOrNull())
      }
      assertEquals(opens.get(), closes.get())
      assertFailsWith<IllegalStateException> { action() }
    }

    // 1) In-flight static getTools() failing after close(): no retry, no leaked session.
    verifyCloseDuringInFlight(
      setup = { toolset, _, _ -> { toolset.getTools() } },
      buildSession = { entered, release ->
        stubClientSession(
          onListTools = {
            entered.complete(Unit)
            release.await()
            throw IOException("connection closed")
          }
        )
      },
    )

    // 2) In-flight static getTools() succeeding after close(): cachedTools is never populated.
    verifyCloseDuringInFlight(
      setup = { toolset, _, _ -> { toolset.getTools() } },
      buildSession = { entered, release ->
        stubClientSession(
          onListTools = {
            entered.complete(Unit)
            release.await()
            listOf(McpToolDefinition("echo", "Echoes input"))
          }
        )
      },
    )

    // 3) In-flight dynamic getTools() succeeding after close(): rejects instead of returning tools,
    //    and subsequent post-close calls short-circuit before invoking headerProvider.
    val dynamicHeaderCalls = AtomicInteger(0)
    verifyCloseDuringInFlight(
      headerProvider = {
        dynamicHeaderCalls.incrementAndGet()
        authHeaders("dyn")
      },
      setup = { toolset, _, _ -> { toolset.getTools(testToolContext().context) } },
      buildSession = { entered, release ->
        stubClientSession(
          onListTools = {
            entered.complete(Unit)
            release.await()
            listOf(McpToolDefinition("echo", "Echoes input"))
          }
        )
      },
    )
    assertEquals(
      1,
      dynamicHeaderCalls.get(),
      "Post-close getTools() must short-circuit before invoking headerProvider.",
    )

    // 4) In-flight callTool() (IOException and McpServerRejectedException) and resourceCall()
    //    failing after close(): throws IllegalStateException, never fake map.
    for (failure in
      listOf(
        IOException("connection closed"),
        McpServerRejectedException("CONNECTION_CLOSED", null, -32000),
      )) {
      verifyCloseDuringInFlight(
        setup = { toolset, _, _ ->
          val tool = toolset.getTools().single()
          val invokeTool: suspend () -> Any? = { tool.run(testToolContext(), emptyMap()) }
          invokeTool
        },
        buildSession = { entered, release ->
          stubClientSession(
            onCallTool = {
              entered.complete(Unit)
              release.await()
              throw failure
            }
          )
        },
      )
    }
    verifyCloseDuringInFlight(
      setup = { toolset, _, _ -> { toolset.listResources(readonlyContext = null, cursor = null) } },
      buildSession = { entered, release ->
        stubClientSession(
          onListResources = {
            entered.complete(Unit)
            release.await()
            throw IOException("connection closed")
          }
        )
      },
    )

    // 5) close() racing while getSession() suspends on a non-terminal manager: swept cleanly.
    val rpcInvoked = AtomicBoolean(false)
    verifyCloseDuringInFlight(
      setup = { toolset, _, _ -> { toolset.getTools() } },
      buildSession = { entered, release ->
        entered.complete(Unit)
        release.await()
        stubClientSession(
          onListTools = {
            rpcInvoked.set(true)
            emptyList()
          }
        )
      },
    )
    assertFalse(rpcInvoked.get(), "RPC must not execute on a session acquired after close().")

    // 6) close() while sleeping in retry backoff wakes closeSignal immediately without waiting out
    //    the backoff or starting a second attempt.
    val attempt1Finished = CompletableDeferred<Unit>()
    val backoffAttempts = AtomicInteger(0)
    val backoffRefreshChecks = AtomicInteger(0)
    val backoffToolset =
      McpToolsetCore(
        sessionManager =
          object : McpClientSessionManager {
            override suspend fun getSession(
              headers: Map<String, String>?,
              stale: McpClientSession?,
            ): McpClientSession = error("McpToolsetCore must use withSession.")

            override suspend fun <T> withSession(
              headers: Map<String, String>?,
              stale: McpClientSession?,
              block: suspend (McpClientSession) -> T,
            ): T =
              try {
                block(
                  stubClientSession(
                    onListTools = {
                      backoffAttempts.incrementAndGet()
                      throw IOException("transient failure before backoff")
                    }
                  )
                )
              } finally {
                attempt1Finished.complete(Unit)
              }

            override fun shouldRefreshHeaders(error: Throwable): Boolean {
              backoffRefreshChecks.incrementAndGet()
              return true
            }

            override fun close() {}
          },
        toolFactory = stubToolFactory(),
        retryDelayMs = 5_000L,
      )
    withTimeout(1.seconds) {
      val pending = async(Dispatchers.Default) { runCatching { backoffToolset.getTools() } }
      attempt1Finished.await()
      delay(20)
      backoffToolset.close()
      assertClosedStateError(pending.await().exceptionOrNull())
    }
    assertEquals(1, backoffAttempts.get())
    assertEquals(0, backoffRefreshChecks.get())
  }

  @Test
  fun withSessionRetry_releasesFailedLeaseBeforeBackoffAndProtectsActiveToolsetRpc(): Unit =
    runBlocking {
      // 1) Failed RPC releases its withSession lease before retry backoff runs.
      val activeLeases = AtomicInteger(0)
      val leasesObservedBeforeRetry = AtomicInteger(-1)
      val attempts = AtomicInteger(0)
      val manager =
        object : McpClientSessionManager {
          override suspend fun getSession(
            headers: Map<String, String>?,
            stale: McpClientSession?,
          ): McpClientSession = error("McpToolsetCore must use withSession.")

          override suspend fun <T> withSession(
            headers: Map<String, String>?,
            stale: McpClientSession?,
            block: suspend (McpClientSession) -> T,
          ): T {
            activeLeases.incrementAndGet()
            return try {
              val session =
                stubClientSession(
                  onListTools = {
                    if (attempts.incrementAndGet() == 1) {
                      throw IOException("transient failure")
                    }
                    listOf(McpToolDefinition("echo", "Echoes input"))
                  }
                )
              block(session)
            } finally {
              activeLeases.decrementAndGet()
            }
          }

          override fun shouldRefreshHeaders(error: Throwable): Boolean {
            leasesObservedBeforeRetry.set(activeLeases.get())
            return false
          }

          override fun close() {}
        }

      val coreToolset = McpToolsetCore(sessionManager = manager, toolFactory = stubToolFactory())
      assertEquals(1, coreToolset.getTools().size)
      assertEquals(
        0,
        leasesObservedBeforeRetry.get(),
        "Failed lease must be released before retry backoff.",
      )
      assertEquals(0, activeLeases.get())
      coreToolset.close()

      // 2) End-to-end McpToolset + JvmMcpClientSessionManager + McpSessionManager active-lease
      //    protection: an in-flight callTool() keeps A open across overflow; idle B is trimmed when
      //    its shorter getTools() lease exits.
      val callStarted = CompletableDeferred<Unit>()
      val callSink = Sinks.one<McpSchema.CallToolResult>()
      val toolDef =
        McpSchema.Tool.builder("echo", mapOf("type" to "object")).description("echo").build()
      val listResult = McpSchema.ListToolsResult(listOf(toolDef), null, null)
      val clientA =
        mock<McpAsyncClient> {
          on { listTools() } doAnswer { Mono.just(listResult) }
          on { callTool(any()) } doAnswer
            {
              callStarted.complete(Unit)
              callSink.asMono()
            }
        }
      val clientB = mock<McpAsyncClient> { on { listTools() } doAnswer { Mono.just(listResult) } }
      val clients = ArrayDeque(listOf(clientA, clientB))
      val pool =
        McpSessionManager(sseParams, maxSessions = 1, sessionOpener = { clients.removeFirst() })
      var currentUser = "A"
      val toolset = McpToolset(pool, headerProvider = { authHeaders(currentUser) })
      val toolA = toolset.getTools(testToolContext().context).single()

      withTimeout(5.seconds) {
        val inFlightCall = async(Dispatchers.Default) { toolA.run(testToolContext(), emptyMap()) }
        callStarted.await()
        // Opening B exceeds maxSessions = 1; A stays open while callTool is in flight, and when
        // B's getTools() lease releases while A is still leased, idle B is trimmed back to cap.
        currentUser = "B"
        toolset.getTools(testToolContext().context)
        verify(clientA, never()).close()
        verify(clientB, times(1)).close()
        assertEquals(1, pool.snapshotForDebug().open)

        callSink.tryEmitValue(McpSchema.CallToolResult.builder().addTextContent("ok").build())
        inFlightCall.await()
      }
      verify(clientA, never()).close()
      assertEquals(1, pool.snapshotForDebug().open)
      toolset.close()
      verify(clientA, times(1)).close()
    }

  @Test
  fun toolsetCore_concurrentDynamicHeaders_runInParallelWithoutSerializing(): Unit = runBlocking {
    val arrived = AtomicInteger(0)
    val allArrived = CompletableDeferred<Unit>()
    val stubSession = stubClientSession()
    val toolset =
      McpToolsetCore(
        sessionManager = stubClientSessionManager(supportsConcurrentDynamicHeaders = true) {
          stubSession
        },
        toolFactory = stubToolFactory(),
        headerProvider = {
          val n = arrived.incrementAndGet()
          if (n == 4) allArrived.complete(Unit)
          allArrived.await()
          authHeaders("user-$n")
        },
      )

    withTimeout(5.seconds) {
      val jobs =
        List(4) { async(Dispatchers.Default) { toolset.getTools(testToolContext().context) } }
      jobs.awaitAll()
    }
    toolset.close()
  }

  @Test
  fun toolsetMultithreadedStress_mixedGetToolsCallsRetriesMcpErrorsCancelsAndClose_zeroLeaksOrUseAfterClose():
    Unit = runBlocking {
    val maxSessions = 3
    val toolDef =
      McpSchema.Tool.builder("echo", mapOf("type" to "object")).description("echo").build()
    val listResult = McpSchema.ListToolsResult(listOf(toolDef), null, null)
    val okCallResult = McpSchema.CallToolResult.builder().addTextContent("ok").build()

    repeat(3) { round ->
      val totalOpened = AtomicInteger(0)
      val totalClosed = AtomicInteger(0)
      val doubleClosed = AtomicInteger(0)
      val useAfterCloseBeforeShutdown = AtomicInteger(0)
      val shuttingDown = AtomicBoolean(false)

      val pool =
        McpSessionManager(
          sseParams,
          maxSessions = maxSessions,
          closeIsTerminal = true,
          sessionOpener = { headers ->
            val rnd = Random(headers.hashCode().toLong() xor System.nanoTime())
            delay(rnd.nextInt(3).toLong())
            val tracked = TrackedClient()
            val client =
              mock<McpAsyncClient> {
                on { listTools() } doAnswer
                  {
                    Mono.defer {
                      val finished = AtomicBoolean(false)
                      fun endRpc() {
                        if (finished.compareAndSet(false, true)) {
                          tracked.activeRpcs.decrementAndGet()
                        }
                      }
                      tracked.activeRpcs.incrementAndGet()
                      if (!shuttingDown.get() && tracked.closedCount.get() > 0) {
                        useAfterCloseBeforeShutdown.incrementAndGet()
                      }
                      Mono.just(listResult)
                        .delayElement(Duration.ofMillis(rnd.nextInt(3).toLong()))
                        .doOnNext { endRpc() }
                        .doOnError { endRpc() }
                        .doOnTerminate(::endRpc)
                        .doOnCancel(::endRpc)
                    }
                  }
                on { callTool(any()) } doAnswer
                  {
                    Mono.defer {
                      val finished = AtomicBoolean(false)
                      fun endRpc() {
                        if (finished.compareAndSet(false, true)) {
                          tracked.activeRpcs.decrementAndGet()
                        }
                      }
                      tracked.activeRpcs.incrementAndGet()
                      if (!shuttingDown.get() && tracked.closedCount.get() > 0) {
                        useAfterCloseBeforeShutdown.incrementAndGet()
                      }
                      val roll = rnd.nextInt(10)
                      val response: Mono<McpSchema.CallToolResult> =
                        when {
                          roll == 0 -> Mono.error(IOException("transient rpc error"))
                          roll == 1 ->
                            Mono.error(
                              io.modelcontextprotocol.spec.McpError(
                                McpSchema.JSONRPCResponse.JSONRPCError(
                                  -32602,
                                  "invalid params",
                                  null,
                                )
                              )
                            )
                          else ->
                            Mono.just(okCallResult)
                              .delayElement(Duration.ofMillis(rnd.nextInt(3).toLong()))
                        }
                      response
                        .doOnNext { endRpc() }
                        .doOnError { endRpc() }
                        .doOnTerminate(::endRpc)
                        .doOnCancel(::endRpc)
                    }
                  }
                on { close() } doAnswer
                  {
                    if (tracked.closedCount.incrementAndGet() > 1) {
                      doubleClosed.incrementAndGet()
                    } else {
                      totalClosed.incrementAndGet()
                    }
                    if (!shuttingDown.get() && tracked.activeRpcs.get() > 0) {
                      useAfterCloseBeforeShutdown.incrementAndGet()
                    }
                    Unit
                  }
              }
            tracked.client = client
            totalOpened.incrementAndGet()
            client
          },
        )

      val toolset =
        McpToolset(pool, headerProvider = { ctx -> authHeaders("tenant-${ctx.userId}") })

      withTimeout(20.seconds) {
        val workers =
          List(12) { workerId ->
            launch(if (workerId % 2 == 0) Dispatchers.Default else Dispatchers.IO) {
              val rnd = Random((round * 100 + workerId).toLong())
              repeat(20) { step ->
                val tenantId = "t-${rnd.nextInt(10)}"
                val toolCtx =
                  testToolContext(
                    invocationContext =
                      testInvocationContext(session = testSession(userId = tenantId))
                  )
                val job = launch {
                  val tools = runCatching { toolset.getTools(toolCtx.context) }.getOrNull()
                  if (!tools.isNullOrEmpty()) {
                    runCatching { tools.single().run(toolCtx, mapOf("step" to step)) }
                  }
                }
                if ((step + workerId) % 6 == 0) {
                  delay(rnd.nextInt(3).toLong())
                  job.cancel()
                }
                job.join()
              }
            }
          }

        if (round == 2) {
          delay(40)
          shuttingDown.set(true)
          toolset.close()
          workers.forEach { it.join() }
        } else {
          workers.forEach { it.join() }
          val steady = pool.snapshotForDebug()
          assertTrue(steady.open <= maxSessions, "Round $round: open ${steady.open} > $maxSessions")
          assertEquals(0, steady.opening)
          assertEquals(0, steady.retiring)
          assertEquals(0, steady.totalLeases)
          shuttingDown.set(true)
          toolset.close()
        }
      }

      val settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
      while (totalClosed.get() < totalOpened.get() && System.nanoTime() < settleDeadline) {
        delay(5)
      }

      val openedBeforePostClose = totalOpened.get()
      assertFailsWith<IllegalStateException> {
        toolset.getTools(
          testToolContext(
              invocationContext =
                testInvocationContext(session = testSession(userId = "after-close"))
            )
            .context
        )
      }
      assertEquals(openedBeforePostClose, totalOpened.get())
      assertEquals(0, useAfterCloseBeforeShutdown.get(), "Round $round: use-after-close detected")
      assertEquals(0, doubleClosed.get(), "Round $round: double close detected")
      assertEquals(totalOpened.get(), totalClosed.get(), "Round $round: leaked clients")
      assertEquals(
        McpSessionManager.PoolDebugSnapshot(
          opening = 0,
          open = 0,
          retiring = 0,
          totalLeases = 0,
          closed = true,
        ),
        pool.snapshotForDebug(),
      )
    }
  }

  @Test
  @OptIn(AdkJavaInteropApi::class)
  fun toolsetConfig_exposesConfigurableMaxSessionsViaConstructorAndBuilder(): Unit = runBlocking {
    val defaultConfig = McpToolset.McpToolsetConfig(sseConnectionParams = sseParams)
    assertEquals(McpSessionManager.DEFAULT_MAX_SESSIONS, defaultConfig.maxSessions)

    val built =
      McpToolset.McpToolsetConfig.builder().sseConnectionParams(sseParams).maxSessions(32).build()
    assertEquals(32, built.maxSessions)
    assertEquals(32, built.toBuilder().build().maxSessions)
    assertFailsWith<IllegalArgumentException> {
      McpToolset.McpToolsetConfig(sseConnectionParams = sseParams, maxSessions = 0)
    }
    assertFailsWith<IllegalArgumentException> { McpSessionManager(sseParams, maxSessions = 0) }

    // toToolset() wires terminal close(): post-close getTools() rejects immediately without I/O.
    val toolset = built.toToolset()
    toolset.close()
    assertFailsWith<IllegalStateException> { toolset.getTools() }
  }

  @Test
  fun distinctHeaderKeys_boundsConcurrentOpens_andSkipsCancelledQueuedCaller(): Unit = runBlocking {
    val activeOpens = AtomicInteger(0)
    val maxConcurrentOpens = AtomicInteger(0)
    val openedKeys = ConcurrentHashMap.newKeySet<String>()
    val firstTwoEntered = CompletableDeferred<Unit>()
    val releaseFirstTwo = CompletableDeferred<Unit>()
    val manager =
      McpSessionManager(
        sseParams,
        maxSessions = 2,
        sessionOpener = { headers ->
          val token = checkNotNull(headers["Authorization"])
          openedKeys.add(token)
          val current = activeOpens.incrementAndGet()
          maxConcurrentOpens.accumulateAndGet(current, ::maxOf)
          try {
            if (token == "Bearer user-0" || token == "Bearer user-1") {
              if (current == 2) firstTwoEntered.complete(Unit)
              releaseFirstTwo.await()
            }
            mock<McpAsyncClient>()
          } finally {
            activeOpens.decrementAndGet()
          }
        },
      )

    try {
      withTimeout(5.seconds) {
        val jobs =
          MutableList(2) { i ->
            async(Dispatchers.Default) { manager.getSession(authHeaders("user-$i")) }
          }
        firstTwoEntered.await()
        for (i in 2 until 6) {
          jobs += async(Dispatchers.Default) { manager.getSession(authHeaders("user-$i")) }
        }
        while (manager.snapshotForDebug().opening < 6) {
          delay(10)
        }
        assertEquals(2, openedKeys.size)
        assertEquals(2, maxConcurrentOpens.get())

        jobs[5].cancelAndJoin()
        while (manager.snapshotForDebug().opening > 5) {
          delay(10)
        }
        releaseFirstTwo.complete(Unit)
        jobs.subList(0, 5).awaitAll()
      }
      assertTrue(maxConcurrentOpens.get() <= 2)
      assertFalse(openedKeys.contains("Bearer user-5"))
    } finally {
      manager.close()
    }
  }

  @Test
  fun toolsetCore_nonConcurrentDynamicHeaders_serializesDiscovery(): Unit = runBlocking {
    val active = AtomicInteger(0)
    val maxActive = AtomicInteger(0)
    suspend fun <T> trackConcurrency(block: suspend () -> T): T {
      val current = active.incrementAndGet()
      maxActive.accumulateAndGet(current, ::maxOf)
      return try {
        delay(30)
        block()
      } finally {
        active.decrementAndGet()
      }
    }

    val stubSession =
      stubClientSession(
        onListTools = { trackConcurrency { listOf(McpToolDefinition("echo", "Echoes input")) } }
      )
    val toolset =
      McpToolsetCore(
        sessionManager = stubClientSessionManager { stubSession },
        toolFactory = stubToolFactory(),
        headerProvider = { trackConcurrency { authHeaders("user") } },
      )

    withTimeout(5.seconds) {
      List(4) { async(Dispatchers.Default) { toolset.getTools(testToolContext().context) } }
        .awaitAll()
    }
    toolset.close()
    assertEquals(1, maxActive.get())
  }

  @Test
  fun dispatcherRejection_failsPromptlyWithRejectedExecutionException_andAllowsRecovery(): Unit =
    runBlocking {
      val executor = Executors.newSingleThreadExecutor()
      val shutdownDispatcher = executor.asCoroutineDispatcher()
      executor.shutdown()
      val rejectFirst = AtomicBoolean(true)
      val rejectOnceDispatcher =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (rejectFirst.compareAndSet(true, false)) {
              shutdownDispatcher.dispatch(context, block)
            } else {
              Dispatchers.Default.dispatch(context, block)
            }
          }
        }
      val recoveredClient = mock<McpAsyncClient>()
      val manager = McpSessionManager(sseParams, sessionOpener = { recoveredClient })
      val headers = authHeaders("rejected-key")

      try {
        withTimeout(5.seconds) {
          val rejected =
            async(rejectOnceDispatcher, start = CoroutineStart.UNDISPATCHED) {
              runCatching { manager.withSession(headers) { it } }
            }
          val error = rejected.await().exceptionOrNull()
          assertTrue(
            error is RejectedExecutionException,
            "Expected RejectedExecutionException, got $error",
          )
          val recovered =
            async(Dispatchers.Default) { manager.withSession(headers) { it } }.await()
          assertSame(recoveredClient, recovered)
          val snapshot = manager.snapshotForDebug()
          assertEquals(0, snapshot.opening)
          assertEquals(1, snapshot.open)
        }
      } finally {
        manager.close()
        shutdownDispatcher.close()
      }
    }

  @Test
  fun overflowActiveLeases_keepsLeasedSessionsReusable_andTrimsIdleOnRelease(): Unit = runBlocking {
    val (clientA, clientB, clientC) = List(3) { mock<McpAsyncClient>() }
    val opens = AtomicInteger(0)
    val clients = ArrayDeque(listOf(clientA, clientB, clientC))
    val manager =
      McpSessionManager(
        sseParams,
        maxSessions = 2,
        sessionOpener = {
          opens.incrementAndGet()
          clients.removeFirst()
        },
      )
    val leaseA1Entered = CompletableDeferred<Unit>()
    val leaseA2Entered = CompletableDeferred<Unit>()
    val leaseBEntered = CompletableDeferred<Unit>()
    val leaseCEntered = CompletableDeferred<Unit>()
    val releaseA1 = CompletableDeferred<Unit>()
    val releaseA2 = CompletableDeferred<Unit>()
    val releaseB = CompletableDeferred<Unit>()
    val releaseC = CompletableDeferred<Unit>()

    try {
      withTimeout(5.seconds) {
        val jobA1 =
          launch(Dispatchers.Default) {
            manager.withSession(authHeaders("A")) { client ->
              assertSame(clientA, client)
              leaseA1Entered.complete(Unit)
              releaseA1.await()
            }
          }
        leaseA1Entered.await()

        val jobB =
          launch(Dispatchers.Default) {
            manager.withSession(authHeaders("B")) { client ->
              assertSame(clientB, client)
              leaseBEntered.complete(Unit)
              releaseB.await()
            }
          }
        leaseBEntered.await()

        // Opening C while A and B are leased leaves 3 live open sessions with no eviction.
        val jobC =
          launch(Dispatchers.Default) {
            manager.withSession(authHeaders("C")) { client ->
              assertSame(clientC, client)
              leaseCEntered.complete(Unit)
              releaseC.await()
            }
          }
        leaseCEntered.await()

        verify(clientA, never()).close()
        verify(clientB, never()).close()
        assertEquals(3, opens.get())
        val afterC = manager.snapshotForDebug()
        assertEquals(3, afterC.open)
        assertEquals(0, afterC.retiring)
        assertEquals(3, afterC.totalLeases)

        // A second concurrent request for A reuses clientA (no duplicate open) and touches A to
        // MRU (LRU order is now B, C, A).
        val jobA2 =
          launch(Dispatchers.Default) {
            manager.withSession(authHeaders("A")) { client ->
              assertSame(clientA, client)
              leaseA2Entered.complete(Unit)
              releaseA2.await()
            }
          }
        leaseA2Entered.await()
        assertEquals(3, opens.get())
        assertEquals(4, manager.snapshotForDebug().totalLeases)

        // Releasing one of A's two leases leaves A leased; nothing is closed yet.
        releaseA2.complete(Unit)
        jobA2.join()
        verify(clientA, never()).close()
        verify(clientB, never()).close()
        verify(clientC, never()).close()

        // Releasing B (now LRU) makes it idle and trims overflow back to maxSessions = 2.
        releaseB.complete(Unit)
        jobB.join()
        verify(clientB, times(1)).close()
        verify(clientA, never()).close()
        verify(clientC, never()).close()
        assertEquals(2, manager.snapshotForDebug().open)

        // Releasing A and C leaves 2 idle sessions open at the pool cap.
        releaseA1.complete(Unit)
        releaseC.complete(Unit)
        jobA1.join()
        jobC.join()
        verify(clientA, never()).close()
        verify(clientC, never()).close()
        val steady = manager.snapshotForDebug()
        assertEquals(2, steady.open)
        assertEquals(0, steady.retiring)
        assertEquals(0, steady.totalLeases)
      }
    } finally {
      manager.close()
    }
    verify(clientA, times(1)).close()
    verify(clientC, times(1)).close()
    assertEquals(0, manager.snapshotForDebug().open)
  }

  // --- Test helpers ---

  private class TrackedClient {
    lateinit var client: McpAsyncClient
    val activeRpcs = AtomicInteger(0)
    val closedCount = AtomicInteger(0)
  }

  private fun authHeaders(token: String): Map<String, String> =
    mapOf("Authorization" to "Bearer $token")

  private fun countingClient(closed: AtomicInteger): McpAsyncClient = mock {
    on { close() } doAnswer
      {
        closed.incrementAndGet()
        Unit
      }
  }

  private fun managerWithClients(
    maxSessions: Int = McpSessionManager.DEFAULT_MAX_SESSIONS,
    vararg clients: McpAsyncClient,
  ): McpSessionManager {
    val queue = ArrayDeque(clients.toList())
    return McpSessionManager(
      sseParams,
      maxSessions = maxSessions,
      sessionOpener = { queue.removeFirst() },
    )
  }

  private fun transportBuilder(
    buildTransport: (McpConnectionParameters) -> McpClientTransport
  ): McpTransportBuilder =
    object : McpTransportBuilder {
      override fun build(connectionParams: McpConnectionParameters): McpClientTransport =
        buildTransport(connectionParams)
    }

  private fun hangingTransport(
    onConnect: () -> Mono<Void> = { Mono.empty() },
    onSend: () -> Mono<Void> = { Mono.never() },
    onClose: () -> Unit,
  ): McpClientTransport =
    object : McpClientTransport {
      override fun connect(
        handler: Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>
      ): Mono<Void> = onConnect()

      override fun sendMessage(message: McpSchema.JSONRPCMessage): Mono<Void> = onSend()

      override fun <T> unmarshalFrom(data: Any, typeRef: TypeRef<T>): T =
        throw UnsupportedOperationException()

      override fun closeGracefully(): Mono<Void> {
        onClose()
        return Mono.empty()
      }
    }

  private fun stubToolFactory(): McpToolFactory = McpToolFactory { definition, invocation ->
    object : BaseTool(definition.name, definition.description) {
      override fun declaration(): FunctionDeclaration =
        FunctionDeclaration(name = definition.name, description = definition.description)

      override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any =
        invocation.invoke(context, args)
    }
  }

  private fun stubClientSession(
    onListTools: suspend () -> List<McpToolDefinition> = {
      listOf(McpToolDefinition("echo", "Echoes input"))
    },
    onCallTool: suspend () -> Map<String, Any?> = { emptyMap() },
    onListResources: suspend () -> McpClientResourcePage = {
      McpClientResourcePage(emptyList(), null)
    },
  ): McpClientSession =
    object : McpResourceClientSession {
      override val supportsResources: Boolean = true

      override suspend fun listTools(): List<McpToolDefinition> = onListTools()

      override suspend fun callTool(
        name: String,
        arguments: Map<String, Any?>,
        options: McpToolCallOptions,
      ): Map<String, Any?> = onCallTool()

      override suspend fun listResources(cursor: String?): McpClientResourcePage = onListResources()

      override suspend fun listResourceTemplates(cursor: String?): McpClientResourceTemplatePage =
        McpClientResourceTemplatePage(emptyList(), null)

      override suspend fun readResource(uri: String): List<McpClientResourceContent> = emptyList()

      override suspend fun close() {}
    }

  private fun assertClosedStateError(error: Throwable?) {
    assertTrue(
      error is IllegalStateException && error !is CancellationException,
      "Expected non-cancellation IllegalStateException, got $error",
    )
  }

  private fun stubClientSessionManager(
    opens: AtomicInteger? = null,
    closes: AtomicInteger? = null,
    supportsConcurrentDynamicHeaders: Boolean = false,
    sessionFactory: suspend () -> McpClientSession,
  ): McpClientSessionManager {
    val active = ConcurrentLinkedQueue<McpClientSession>()
    return object : McpClientSessionManager {
      override val supportsConcurrentDynamicHeaders: Boolean = supportsConcurrentDynamicHeaders
      override suspend fun getSession(
        headers: Map<String, String>?,
        stale: McpClientSession?,
      ): McpClientSession {
        opens?.incrementAndGet()
        return sessionFactory().also { if (closes != null) active.add(it) }
      }

      override fun close() {
        while (active.poll() != null) {
          closes?.incrementAndGet()
        }
      }
    }
  }

  private suspend fun withIsolatedBlackholeServer(
    block: suspend (port: Int, accepted: CompletableDeferred<Unit>) -> Unit
  ) {
    val server = ServerSocket(0)
    val accepted = CompletableDeferred<Unit>()
    val sockets = ConcurrentLinkedQueue<java.net.Socket>()
    val acceptThread =
      Thread {
          while (!server.isClosed) {
            try {
              sockets.add(server.accept())
              accepted.complete(Unit)
            } catch (_: IOException) {
              break
            }
          }
        }
        .apply {
          isDaemon = true
          start()
        }
    try {
      block(server.localPort, accepted)
    } finally {
      server.close()
      while (true) {
        val socket = sockets.poll() ?: break
        runCatching { socket.close() }
      }
      acceptThread.join(1000)
    }
  }

  private class GateDispatcher : CoroutineDispatcher() {
    @Volatile var holdNext: Boolean = false
    private val queued = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
      if (holdNext) queued.add(block) else Dispatchers.Default.dispatch(context, block)
    }

    fun releaseAll() {
      holdNext = false
      while (true) {
        val next = queued.poll() ?: break
        Dispatchers.Default.dispatch(Dispatchers.Default, next)
      }
    }
  }
}
