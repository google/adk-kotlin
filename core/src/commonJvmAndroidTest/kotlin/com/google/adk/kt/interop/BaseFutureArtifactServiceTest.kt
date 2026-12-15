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
import com.google.adk.kt.artifacts.ArtifactVersion
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@OptIn(AdkJavaInteropApi::class)
@RunWith(JUnit4::class)
class BaseFutureArtifactServiceTest {

  @Test
  fun listArtifactVersions_hooksNotOverridden_throwsUnsupportedOperation(): Unit = runBlocking {
    val service = TestService()

    assertFailsWith<UnsupportedOperationException> { service.listArtifactVersions(KEY, "f") }
  }

  @Test
  fun getArtifactVersion_hooksNotOverridden_throwsUnsupportedOperation(): Unit = runBlocking {
    val service = TestService()

    assertFailsWith<UnsupportedOperationException> { service.getArtifactVersion(KEY, "f") }
  }

  @Test
  fun listArtifactVersionsAsync_default_returnsFailedFuture() {
    val service =
      object : TestService() {
        fun callDefaultListArtifactVersionsAsync(): CompletableFuture<List<ArtifactVersion>> =
          super.listArtifactVersionsAsync(KEY, "f")
      }

    val future = service.callDefaultListArtifactVersionsAsync()

    assertThat(future.isCompletedExceptionally).isTrue()
    val error = assertFailsWith<ExecutionException> { future.get() }
    assertThat(error).hasCauseThat().isInstanceOf(UnsupportedOperationException::class.java)
  }

  @Test
  fun getArtifactVersionAsync_default_returnsFailedFuture() {
    val service =
      object : TestService() {
        fun callDefaultGetArtifactVersionAsync(): CompletableFuture<ArtifactVersion?> =
          super.getArtifactVersionAsync(KEY, "f", null)
      }

    val future = service.callDefaultGetArtifactVersionAsync()

    assertThat(future.isCompletedExceptionally).isTrue()
    val error = assertFailsWith<ExecutionException> { future.get() }
    assertThat(error).hasCauseThat().isInstanceOf(UnsupportedOperationException::class.java)
  }

  @Test
  fun listArtifactVersions_hookOverridden_returnsItsResult(): Unit = runBlocking {
    val service =
      object : TestService() {
        override fun listArtifactVersionsAsync(
          sessionKey: SessionKey,
          filename: String,
        ): CompletableFuture<List<ArtifactVersion>> = CompletableFuture.completedFuture(VERSIONS)
      }

    assertThat(service.listArtifactVersions(KEY, "f")).isEqualTo(VERSIONS)
  }

  @Test
  fun getArtifactVersion_listHookOverridden_derivesFromList(): Unit = runBlocking {
    val service =
      object : TestService() {
        override fun listArtifactVersionsAsync(
          sessionKey: SessionKey,
          filename: String,
        ): CompletableFuture<List<ArtifactVersion>> = CompletableFuture.completedFuture(VERSIONS)
      }

    assertThat(service.getArtifactVersion(KEY, "f")).isEqualTo(VERSIONS[1])
    assertThat(service.getArtifactVersion(KEY, "f", 0)).isEqualTo(VERSIONS[0])
    assertThat(service.getArtifactVersion(KEY, "f", 1)).isNull()
  }

  @Test
  fun getArtifactVersion_listHookReturnsEmpty_returnsNull(): Unit = runBlocking {
    val service = listingService(CompletableFuture.completedFuture(emptyList()))

    assertThat(service.getArtifactVersion(KEY, "f")).isNull()
    assertThat(service.getArtifactVersion(KEY, "f", 0)).isNull()
  }

  @Test
  fun getArtifactVersion_listHookFails_throwsTheCauseUnwrapped(): Unit = runBlocking {
    val listing = CompletableFuture<List<ArtifactVersion>>()
    listing.completeExceptionally(IOException("listing failed"))
    val service = listingService(listing)

    val error = assertFailsWith<IOException> { service.getArtifactVersion(KEY, "f") }

    assertThat(error).hasMessageThat().isEqualTo("listing failed")
  }

  @Test
  fun getArtifactVersion_cancelled_cancelsTheListFuture(): Unit = runBlocking {
    val listing = CompletableFuture<List<ArtifactVersion>>()
    val service = listingService(listing)
    val call =
      launch(start = CoroutineStart.UNDISPATCHED) {
        val unused = service.getArtifactVersion(KEY, "f")
      }

    call.cancelAndJoin()

    assertThat(listing.isCancelled).isTrue()
  }

  @Test
  fun getArtifactVersion_getHookOverridden_returnsItsResult(): Unit = runBlocking {
    val requested = mutableListOf<Int?>()
    val service =
      object : TestService() {
        override fun getArtifactVersionAsync(
          sessionKey: SessionKey,
          filename: String,
          version: Int?,
        ): CompletableFuture<ArtifactVersion?> {
          requested.add(version)
          return CompletableFuture.completedFuture(VERSIONS[0])
        }
      }

    assertThat(service.getArtifactVersion(KEY, "f", 7)).isEqualTo(VERSIONS[0])
    assertThat(requested).containsExactly(7)
  }

  private fun listingService(listing: CompletableFuture<List<ArtifactVersion>>): TestService =
    object : TestService() {
      override fun listArtifactVersionsAsync(
        sessionKey: SessionKey,
        filename: String,
      ): CompletableFuture<List<ArtifactVersion>> = listing
    }

  /** A [BaseFutureArtifactService] whose required hooks are never called by these tests. */
  private open class TestService : BaseFutureArtifactService() {
    override fun saveArtifactAsync(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
    ): CompletableFuture<Int> = notCalled()

    override fun loadArtifactAsync(
      sessionKey: SessionKey,
      filename: String,
      version: Int?,
    ): CompletableFuture<Part?> = notCalled()

    override fun listArtifactKeysAsync(sessionKey: SessionKey): CompletableFuture<List<String>> =
      notCalled()

    override fun deleteArtifactAsync(
      sessionKey: SessionKey,
      filename: String,
    ): CompletableFuture<Void?> = notCalled()

    override fun listVersionsAsync(
      sessionKey: SessionKey,
      filename: String,
    ): CompletableFuture<List<Int>> = notCalled()

    override fun saveAndReloadArtifactAsync(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
    ): CompletableFuture<Part> = notCalled()

    private fun <T> notCalled(): CompletableFuture<T> = error("Not called by these tests")
  }

  companion object {
    private val KEY = SessionKey("app", "user", "session")
    private val VERSIONS =
      listOf(0, 2).map { ArtifactVersion(it, "test://$it", Instant.fromEpochSeconds(it.toLong())) }
  }
}
