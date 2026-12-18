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
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.ArtifactVersion
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyArtifactService
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@OptIn(AdkJavaInteropApi::class)
@RunWith(JUnit4::class)
class CompletableFutureArtifactServiceTest {

  private val key = SessionKey("app", "user", "session")
  private val artifacts = CompletableFutureArtifactService.of(InMemoryArtifactService())

  @After
  fun closeWrapper() {
    artifacts.close()
  }

  @Test
  fun saveArtifact_completesWithEachNewVersion() {
    val first = artifacts.saveArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)
    val second = artifacts.saveArtifact(key, "report.txt", Part(text = "final")).get(5, SECONDS)

    assertThat(first).isEqualTo(0)
    assertThat(second).isEqualTo(1)
    assertThat(artifacts.listVersions(key, "report.txt").get(5, SECONDS))
      .containsExactly(0, 1)
      .inOrder()
  }

  @Test
  fun loadArtifact_withoutVersion_loadsTheLatestVersion() {
    artifacts.saveArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)
    artifacts.saveArtifact(key, "report.txt", Part(text = "final")).get(5, SECONDS)

    assertThat(artifacts.loadArtifact(key, "report.txt").get(5, SECONDS)?.text).isEqualTo("final")
    assertThat(artifacts.loadArtifact(key, "report.txt", 0).get(5, SECONDS)?.text)
      .isEqualTo("draft")
  }

  @Test
  fun loadArtifact_missingArtifact_completesWithNull() {
    assertThat(artifacts.loadArtifact(key, "missing.txt").get(5, SECONDS)).isNull()
  }

  @Test
  fun saveAndReloadArtifact_completesWithTheSavedArtifact() {
    val reloaded =
      artifacts.saveAndReloadArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)

    assertThat(reloaded.text).isEqualTo("draft")
    assertThat(artifacts.listArtifactKeys(key).get(5, SECONDS)).containsExactly("report.txt")
  }

  @Test
  fun deleteArtifact_removesTheArtifact() {
    artifacts.saveArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)

    artifacts.deleteArtifact(key, "report.txt").get(5, SECONDS)

    assertThat(artifacts.listArtifactKeys(key).get(5, SECONDS)).isEmpty()
  }

  @Test
  fun listArtifactVersions_completesWithEveryVersionInOrder() {
    artifacts.saveArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)
    artifacts.saveArtifact(key, "report.txt", Part(text = "final")).get(5, SECONDS)

    val versions = artifacts.listArtifactVersions(key, "report.txt").get(5, SECONDS)

    assertThat(versions.map { it.version }).containsExactly(0, 1).inOrder()
    assertThat(versions)
      .isEqualTo(
        runBlocking { artifacts.asKotlinArtifactService().listArtifactVersions(key, "report.txt") }
      )
  }

  @Test
  fun listArtifactVersions_missingArtifact_completesWithEmptyList() {
    assertThat(artifacts.listArtifactVersions(key, "missing.txt").get(5, SECONDS)).isEmpty()
  }

  @Test
  fun listArtifactVersions_serviceWithoutVersionMetadata_failsTheFuture() {
    CompletableFutureArtifactService.of(DummyArtifactService()).use { wrapper ->
      val failure =
        assertFailsWith<ExecutionException> {
          wrapper.listArtifactVersions(key, "report.txt").get(5, SECONDS)
        }

      assertThat(failure).hasCauseThat().isInstanceOf(UnsupportedOperationException::class.java)
    }
  }

  @Test
  fun getArtifactVersion_withoutVersion_getsTheLatestVersion() {
    artifacts.saveArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)
    artifacts.saveArtifact(key, "report.txt", Part(text = "final")).get(5, SECONDS)

    assertThat(artifacts.getArtifactVersion(key, "report.txt").get(5, SECONDS)?.version)
      .isEqualTo(1)
    assertThat(artifacts.getArtifactVersion(key, "report.txt", 0).get(5, SECONDS)?.version)
      .isEqualTo(0)
  }

  @Test
  fun getArtifactVersion_missingVersion_completesWithNull() {
    artifacts.saveArtifact(key, "report.txt", Part(text = "draft")).get(5, SECONDS)

    assertThat(artifacts.getArtifactVersion(key, "report.txt", 1).get(5, SECONDS)).isNull()
    assertThat(artifacts.getArtifactVersion(key, "missing.txt").get(5, SECONDS)).isNull()
  }

  @Test
  fun getArtifactVersion_serviceWithoutVersionMetadata_failsTheFuture() {
    CompletableFutureArtifactService.of(DummyArtifactService()).use { wrapper ->
      val failure =
        assertFailsWith<ExecutionException> {
          wrapper.getArtifactVersion(key, "report.txt").get(5, SECONDS)
        }

      assertThat(failure).hasCauseThat().isInstanceOf(UnsupportedOperationException::class.java)
    }
  }

  @Test
  fun close_cancelsCallsInFlightAndLaterCalls() {
    val hanging = HangingArtifactService()
    CompletableFutureArtifactService.of(hanging).use { wrapper ->
      val inFlight = wrapper.listArtifactKeys(key)
      runBlocking { hanging.started.await() }

      wrapper.close()
      val later = wrapper.listArtifactKeys(key)

      runBlocking { withTimeout(5.seconds) { hanging.canceled.await() } }
      assertFailsWith<CancellationException> { inFlight.get(5, SECONDS) }
      assertFailsWith<CancellationException> { later.get(5, SECONDS) }
      assertThat(hanging.calls.get()).isEqualTo(1)
    }
  }

  @Test
  fun asKotlinArtifactService_returnsTheWrappedService() {
    val service = InMemoryArtifactService()

    CompletableFutureArtifactService.of(service).use {
      assertThat(it.asKotlinArtifactService()).isSameInstanceAs(service)
    }
  }

  @Test
  fun close_autoCloseableService_closesTheService() {
    var closed = false
    val closeable =
      object : ArtifactService by InMemoryArtifactService(), AutoCloseable {
        override fun close() {
          closed = true
        }
      }

    CompletableFutureArtifactService.of(closeable).close()

    assertThat(closed).isTrue()
  }

  @Test
  fun listArtifactKeys_callerHasATraceContext_runsInIt() {
    val recorder = ContextRecordingArtifactService()

    CompletableFutureArtifactService.of(recorder).use { recorded ->
      CallerTrace.CONTEXT.makeCurrent().use { recorded.listArtifactKeys(key).get(5, SECONDS) }
    }

    assertThat(recorder.seen).containsExactly("caller/null")
  }

  @Test
  fun everyMethod_withCoroutineContext_runsInItAndTheCallersTraceContext() {
    val recorder = ContextRecordingArtifactService()
    val name = CoroutineName("call")
    val draft = Part(text = "draft")

    CompletableFutureArtifactService.of(recorder).use { recorded ->
      CallerTrace.CONTEXT.makeCurrent().use {
        recorded.saveArtifact(key, "report.txt", draft, name).get(5, SECONDS)
        recorded
          .saveArtifact(key, "report.txt", draft, mapOf("stage" to "draft"), name)
          .get(5, SECONDS)
        recorded.saveAndReloadArtifact(key, "report.txt", draft, name).get(5, SECONDS)
        recorded.loadArtifact(key, "report.txt", null, name).get(5, SECONDS)
        recorded.listArtifactKeys(key, name).get(5, SECONDS)
        recorded.listVersions(key, "report.txt", name).get(5, SECONDS)
        recorded.listArtifactVersions(key, "report.txt", name).get(5, SECONDS)
        recorded.getArtifactVersion(key, "report.txt", null, name).get(5, SECONDS)
        recorded.deleteArtifact(key, "report.txt", name).get(5, SECONDS)
      }
    }

    assertThat(recorder.seen).containsExactlyElementsIn(List(9) { "caller/call" })
  }

  /** Records the trace value and coroutine name of each call as `trace/name`. */
  private class ContextRecordingArtifactService(
    private val delegate: ArtifactService = InMemoryArtifactService()
  ) : ArtifactService by delegate {
    val seen = ConcurrentLinkedQueue<String>()

    private suspend fun record() {
      seen += CallerTrace.traceAndName()
    }

    override suspend fun saveArtifact(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
    ): Int {
      record()
      return delegate.saveArtifact(sessionKey, filename, artifact)
    }

    override suspend fun saveArtifact(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
      customMetadata: Map<String, Any?>,
    ): Int {
      record()
      return delegate.saveArtifact(sessionKey, filename, artifact, customMetadata)
    }

    override suspend fun saveAndReloadArtifact(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
    ): Part {
      record()
      return delegate.saveAndReloadArtifact(sessionKey, filename, artifact)
    }

    override suspend fun loadArtifact(
      sessionKey: SessionKey,
      filename: String,
      version: Int?,
    ): Part? {
      record()
      return delegate.loadArtifact(sessionKey, filename, version)
    }

    override suspend fun listArtifactKeys(sessionKey: SessionKey): List<String> {
      record()
      return delegate.listArtifactKeys(sessionKey)
    }

    override suspend fun deleteArtifact(sessionKey: SessionKey, filename: String) {
      record()
      delegate.deleteArtifact(sessionKey, filename)
    }

    override suspend fun listVersions(sessionKey: SessionKey, filename: String): List<Int> {
      record()
      return delegate.listVersions(sessionKey, filename)
    }

    override suspend fun listArtifactVersions(
      sessionKey: SessionKey,
      filename: String,
    ): List<ArtifactVersion> {
      record()
      return delegate.listArtifactVersions(sessionKey, filename)
    }

    override suspend fun getArtifactVersion(
      sessionKey: SessionKey,
      filename: String,
      version: Int?,
    ): ArtifactVersion? {
      record()
      return delegate.getArtifactVersion(sessionKey, filename, version)
    }
  }

  /** An artifact service whose [listArtifactKeys] suspends until it is canceled. */
  private class HangingArtifactService : ArtifactService by InMemoryArtifactService() {
    val calls = AtomicInteger()
    val started = CompletableDeferred<Unit>()
    val canceled = CompletableDeferred<Unit>()

    override suspend fun listArtifactKeys(sessionKey: SessionKey): List<String> {
      calls.incrementAndGet()
      started.complete(Unit)
      try {
        awaitCancellation()
      } finally {
        canceled.complete(Unit)
      }
    }
  }
}
