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

@file:OptIn(com.google.adk.kt.annotations.ExperimentalContextCachingFeature::class)

package com.google.adk.kt.models

import com.google.adk.kt.agents.ContextCacheConfig
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Type
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class GeminiContextCacheManagerPerformanceTest {

  private fun largeRequest(
    cacheMetadata: CacheMetadata?,
    tokenCount: Int = 20_000,
    extraContents: List<Content> = emptyList(),
  ): LlmRequest {
    val largeChunk = "context-payload-segment-".repeat(200)
    val contents = buildList {
      repeat(20) { i ->
        add(Content.fromText(Role.USER, "user-$i: $largeChunk"))
        add(Content.fromText(Role.MODEL, "model-$i: $largeChunk"))
      }
      addAll(extraContents)
      add(Content.fromText(Role.USER, "latest user question"))
    }
    val declarations =
      List(20) { i ->
        FunctionDeclaration(
          name = "tool_$i",
          description = "Performs structured operation $i across enterprise data sources.",
          parameters =
            Schema(
              type = Type.OBJECT,
              properties =
                mapOf(
                  "query" to Schema(type = Type.STRING, description = "Search query string"),
                  "limit" to Schema(type = Type.INTEGER, description = "Maximum items"),
                ),
              required = listOf("query"),
            ),
        )
      }
    return LlmRequest(
      contents = contents,
      config =
        GenerateContentConfig(
          systemInstruction = Content.fromText(Role.USER, "System instructions. ".repeat(50)),
          tools = listOf(Tool(functionDeclarations = declarations)),
        ),
      cacheConfig = ContextCacheConfig(minTokens = 1000, ttl = 10.minutes, cacheIntervals = 5),
      cacheMetadata = cacheMetadata,
      cacheableContentsTokenCount = tokenCount,
    )
  }

  private val instantClient =
    object : GeminiContextCacheManager.CacheClient {
      override suspend fun create(
        request: GeminiContextCacheManager.CacheCreateRequest
      ): GeminiContextCacheManager.CreatedCache =
        GeminiContextCacheManager.CreatedCache(
          name = "cachedContents/new",
          expireTime = Clock.System.now() + 10.minutes,
        )

      override suspend fun delete(name: String) {}
    }

  @Test
  fun expiredCacheRefresh_overlapsDeleteAndCreate(): Unit = runBlocking {
    val deleteEntered = CompletableDeferred<Unit>()
    val createEntered = CompletableDeferred<Unit>()
    var activeOps = 0
    var maxConcurrentOps = 0
    var deleteCount = 0
    var createCount = 0

    // Deterministic rendezvous: delete() and create() each await the other's entry, which can only
    // succeed when both run concurrently.
    val rendezvousClient =
      object : GeminiContextCacheManager.CacheClient {
        override suspend fun create(
          request: GeminiContextCacheManager.CacheCreateRequest
        ): GeminiContextCacheManager.CreatedCache {
          createCount++
          activeOps++
          if (activeOps > maxConcurrentOps) maxConcurrentOps = activeOps
          try {
            createEntered.complete(Unit)
            deleteEntered.await()
            return GeminiContextCacheManager.CreatedCache(
              name = "cachedContents/new-cache",
              expireTime = Clock.System.now() + 10.minutes,
            )
          } finally {
            activeOps--
          }
        }

        override suspend fun delete(name: String) {
          deleteCount++
          activeOps++
          if (activeOps > maxConcurrentOps) maxConcurrentOps = activeOps
          try {
            deleteEntered.complete(Unit)
            createEntered.await()
          } finally {
            activeOps--
          }
        }
      }

    val manager = GeminiContextCacheManager("gemini-2.5-pro", rendezvousClient)
    val seedMeta = manager.handleContextCaching(largeRequest(cacheMetadata = null)).cacheMetadata!!

    val expiredMeta =
      CacheMetadata(
        fingerprint = seedMeta.fingerprint,
        contentsCount = seedMeta.contentsCount,
        cacheName = "cachedContents/stale-cache",
        expireTime = Clock.System.now().toEpochMilliseconds() - 10_000L,
        invocationsUsed = 1,
        createdAt = Clock.System.now().toEpochMilliseconds() - 600_000L,
      )

    val result =
      withTimeout(5.seconds) {
        manager.handleContextCaching(largeRequest(cacheMetadata = expiredMeta))
      }

    assertNotNull(result.cacheMetadata?.cacheName)
    assertEquals(1, deleteCount)
    assertEquals(1, createCount)
    assertEquals(2, maxConcurrentOps)
  }

  @Test
  fun expiredCacheRefresh_cancelledDuringStaleDelete_cancelsPromptlyWithoutFurtherDeletes(): Unit =
    runBlocking {
      val createFinished = CompletableDeferred<Unit>()
      val deleteStarted = CompletableDeferred<Unit>()
      val deletedNames = mutableListOf<String>()

      val client =
        object : GeminiContextCacheManager.CacheClient {
          override suspend fun create(
            request: GeminiContextCacheManager.CacheCreateRequest
          ): GeminiContextCacheManager.CreatedCache {
            createFinished.complete(Unit)
            return GeminiContextCacheManager.CreatedCache(
              name = "cachedContents/new",
              expireTime = Clock.System.now() + 10.minutes,
            )
          }

          override suspend fun delete(name: String) {
            deletedNames.add(name)
            deleteStarted.complete(Unit)
            // The stale delete never answers on its own; only cancellation ends it.
            CompletableDeferred<Unit>().await()
          }
        }

      val manager = GeminiContextCacheManager("gemini-2.5-pro", client)
      val seedMeta =
        manager.handleContextCaching(largeRequest(cacheMetadata = null)).cacheMetadata!!
      val expiredMeta =
        CacheMetadata(
          fingerprint = seedMeta.fingerprint,
          contentsCount = seedMeta.contentsCount,
          cacheName = "cachedContents/stale",
          expireTime = Clock.System.now().toEpochMilliseconds() - 10_000L,
          invocationsUsed = 1,
          createdAt = Clock.System.now().toEpochMilliseconds() - 600_000L,
        )

      val refreshJob = launch {
        manager.handleContextCaching(largeRequest(cacheMetadata = expiredMeta))
      }
      withTimeout(5.seconds) {
        createFinished.await()
        deleteStarted.await()
        refreshJob.cancelAndJoin()
      }

      assertTrue(refreshJob.isCancelled)
      // No cleanup that outlives cancellation: the replacement expires with its TTL instead.
      assertEquals(listOf("cachedContents/stale"), deletedNames)

      // When not cancelled, a stalled stale delete is cut off by deleteTimeout and the newly
      // created cache is still returned.
      val boundedManager =
        GeminiContextCacheManager("gemini-2.5-pro", client, deleteTimeout = 100.milliseconds)
      val boundedResult =
        withTimeout(5.seconds) {
          boundedManager.handleContextCaching(largeRequest(cacheMetadata = expiredMeta))
        }
      assertEquals("cachedContents/new", boundedResult.cacheMetadata?.cacheName)
    }

  @Test
  fun handleContextCaching_memoizesFingerprintsAcrossValidationRefreshAndMismatch(): Unit =
    runBlocking {
      val manager = GeminiContextCacheManager("gemini-2.5-pro", instantClient)
      val baseReq = largeRequest(cacheMetadata = null)
      val seedMeta = manager.handleContextCaching(baseReq).cacheMetadata!!

      // Expired cache with unchanged prefix count: should compute fingerprint once (not 3x).
      val expiredMeta =
        CacheMetadata(
          fingerprint = seedMeta.fingerprint,
          contentsCount = seedMeta.contentsCount,
          cacheName = "cachedContents/stale",
          expireTime = Clock.System.now().toEpochMilliseconds() - 10_000L,
          invocationsUsed = 1,
          createdAt = Clock.System.now().toEpochMilliseconds() - 600_000L,
        )
      val beforeExpired = manager.fingerprintComputations
      val refreshed = manager.handleContextCaching(largeRequest(cacheMetadata = expiredMeta))
      assertEquals(1, manager.fingerprintComputations - beforeExpired)
      assertEquals(seedMeta.fingerprint, refreshed.cacheMetadata?.fingerprint)

      // Expired cache with grown prefix: should compute once for old count and once for new count.
      val beforeGrown = manager.fingerprintComputations
      val grown =
        manager.handleContextCaching(
          largeRequest(
            cacheMetadata = expiredMeta,
            extraContents =
              listOf(
                Content.fromText(Role.USER, "follow-up user"),
                Content.fromText(Role.MODEL, "follow-up model"),
              ),
          )
        )
      assertEquals(2, manager.fingerprintComputations - beforeGrown)
      assertEquals(seedMeta.contentsCount + 2, grown.cacheMetadata?.contentsCount)

      // Mismatched fingerprint with unchanged prefix count: computes the fingerprint once, not 3x.
      val mismatchedMeta =
        CacheMetadata(
          fingerprint = "0000000000000000",
          contentsCount = seedMeta.contentsCount,
          cacheName = "cachedContents/mismatched",
          expireTime = Clock.System.now().toEpochMilliseconds() + 600_000L,
          invocationsUsed = 1,
          createdAt = Clock.System.now().toEpochMilliseconds(),
        )
      val beforeMismatch = manager.fingerprintComputations
      val mismatched = manager.handleContextCaching(largeRequest(cacheMetadata = mismatchedMeta))
      assertEquals(1, manager.fingerprintComputations - beforeMismatch)
      assertEquals(seedMeta.fingerprint, mismatched.cacheMetadata?.fingerprint)

      // Shrunk contents (previous count > current size) still clamps and reuses the same key.
      val shrunkReq =
        baseReq.copy(
          contents = listOf(Content.fromText(Role.MODEL, "only model content")),
          cacheMetadata = mismatchedMeta.copy(contentsCount = 99),
        )
      val beforeShrunk = manager.fingerprintComputations
      val shrunk = manager.handleContextCaching(shrunkReq)
      assertEquals(1, manager.fingerprintComputations - beforeShrunk)
      assertEquals(1, shrunk.cacheMetadata?.contentsCount)
    }

  @Test
  fun handleContextCaching_rethrowsCancellationExceptionFromCreateAndDelete(): Unit = runBlocking {
    val cancellingCreateClient =
      object : GeminiContextCacheManager.CacheClient {
        override suspend fun create(
          request: GeminiContextCacheManager.CacheCreateRequest
        ): GeminiContextCacheManager.CreatedCache {
          throw CancellationException("create cancelled")
        }

        override suspend fun delete(name: String) {}
      }
    val createManager = GeminiContextCacheManager("gemini-2.5-pro", cancellingCreateClient)
    val seedMeta =
      createManager.handleContextCaching(largeRequest(cacheMetadata = null)).cacheMetadata!!
    assertFailsWith<CancellationException> {
      createManager.handleContextCaching(largeRequest(cacheMetadata = seedMeta))
    }

    // Inline mismatch delete: caller cancellation rethrows CancellationException, whereas a
    // callee-originated CancellationException on an active caller is logged without aborting.
    val deleteEntered = CompletableDeferred<Unit>()
    val blockingDeleteClient =
      object : GeminiContextCacheManager.CacheClient {
        override suspend fun create(
          request: GeminiContextCacheManager.CacheCreateRequest
        ): GeminiContextCacheManager.CreatedCache = instantClient.create(request)

        override suspend fun delete(name: String) {
          deleteEntered.complete(Unit)
          CompletableDeferred<Unit>().await()
        }
      }
    val mismatchedMeta =
      CacheMetadata(
        fingerprint = "0000000000000000",
        contentsCount = seedMeta.contentsCount,
        cacheName = "cachedContents/stale",
        expireTime = Clock.System.now().toEpochMilliseconds() + 600_000L,
        invocationsUsed = 1,
        createdAt = Clock.System.now().toEpochMilliseconds(),
      )
    val deleteManager = GeminiContextCacheManager("gemini-2.5-pro", blockingDeleteClient)
    var caughtCancellation = false
    var returnedNormally = false
    val inlineJob = launch {
      try {
        deleteManager.handleContextCaching(largeRequest(cacheMetadata = mismatchedMeta))
        returnedNormally = true
      } catch (e: CancellationException) {
        caughtCancellation = true
        throw e
      }
    }
    withTimeout(5.seconds) {
      deleteEntered.await()
      inlineJob.cancelAndJoin()
    }
    assertTrue(caughtCancellation)
    assertFalse(returnedNormally)
    assertTrue(inlineJob.isCancelled)

    val calleeCancelDeleteClient =
      object : GeminiContextCacheManager.CacheClient {
        override suspend fun create(
          request: GeminiContextCacheManager.CacheCreateRequest
        ): GeminiContextCacheManager.CreatedCache = instantClient.create(request)

        override suspend fun delete(name: String) {
          throw CancellationException("callee delete cancelled")
        }
      }
    val activeCallerManager = GeminiContextCacheManager("gemini-2.5-pro", calleeCancelDeleteClient)
    val mismatchResult =
      activeCallerManager.handleContextCaching(largeRequest(cacheMetadata = mismatchedMeta))
    assertEquals(seedMeta.fingerprint, mismatchResult.cacheMetadata?.fingerprint)
  }
}
