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
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Part
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.future.await

/**
 * Java-friendly base for implementing an [ArtifactService]: the engine's methods are `suspend`, and
 * a Java subclass returns [CompletableFuture]s instead. Optional hooks: the four-argument
 * [saveArtifactAsync] drops custom metadata by default, [listArtifactVersionsAsync] returns a
 * failed future unless overridden, and [getArtifactVersionAsync] derives from it. Return each
 * future promptly and do any blocking work inside it, not before returning it.
 */
@AdkJavaInteropApi
abstract class BaseFutureArtifactService : ArtifactService {

  final override suspend fun saveArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
  ): Int = saveArtifactAsync(sessionKey, filename, artifact).await()

  final override suspend fun saveArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
    customMetadata: Map<String, Any?>,
  ): Int = saveArtifactAsync(sessionKey, filename, artifact, customMetadata).await()

  final override suspend fun saveAndReloadArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
  ): Part = saveAndReloadArtifactAsync(sessionKey, filename, artifact).await()

  final override suspend fun loadArtifact(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): Part? = loadArtifactAsync(sessionKey, filename, version).await()

  final override suspend fun listArtifactKeys(sessionKey: SessionKey): List<String> =
    listArtifactKeysAsync(sessionKey).await()

  final override suspend fun deleteArtifact(sessionKey: SessionKey, filename: String) {
    deleteArtifactAsync(sessionKey, filename).await()
  }

  final override suspend fun listVersions(sessionKey: SessionKey, filename: String): List<Int> =
    listVersionsAsync(sessionKey, filename).await()

  final override suspend fun listArtifactVersions(
    sessionKey: SessionKey,
    filename: String,
  ): List<ArtifactVersion> = listArtifactVersionsAsync(sessionKey, filename).await()

  final override suspend fun getArtifactVersion(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): ArtifactVersion? = getArtifactVersionAsync(sessionKey, filename, version).await()

  protected abstract fun saveArtifactAsync(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
  ): CompletableFuture<Int>

  protected abstract fun loadArtifactAsync(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): CompletableFuture<Part?>

  protected abstract fun listArtifactKeysAsync(
    sessionKey: SessionKey
  ): CompletableFuture<List<String>>

  protected abstract fun deleteArtifactAsync(
    sessionKey: SessionKey,
    filename: String,
  ): CompletableFuture<Void?>

  protected abstract fun listVersionsAsync(
    sessionKey: SessionKey,
    filename: String,
  ): CompletableFuture<List<Int>>

  /** Saves an artifact and returns it, with `fileData` populated if the store provides it. */
  protected abstract fun saveAndReloadArtifactAsync(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
  ): CompletableFuture<Part>

  /**
   * Override to store [customMetadata] with the saved version; the default ignores it and calls the
   * three-argument [saveArtifactAsync].
   */
  protected open fun saveArtifactAsync(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
    customMetadata: Map<String, @JvmSuppressWildcards Any?>,
  ): CompletableFuture<Int> = saveArtifactAsync(sessionKey, filename, artifact)

  /**
   * Override to support version metadata; the default returns a failed future with
   * [UnsupportedOperationException]. The future completes with every version in ascending order, or
   * an empty list if the artifact does not exist.
   */
  protected open fun listArtifactVersionsAsync(
    sessionKey: SessionKey,
    filename: String,
  ): CompletableFuture<List<ArtifactVersion>> =
    CompletableFuture<List<ArtifactVersion>>().apply {
      completeExceptionally(
        UnsupportedOperationException("This artifact service does not support version metadata.")
      )
    }

  /**
   * Override to look up one version directly; the default picks it from
   * [listArtifactVersionsAsync]. The future completes with null if the version does not exist; a
   * null [version] means the latest.
   */
  protected open fun getArtifactVersionAsync(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): CompletableFuture<ArtifactVersion?> {
    val versionsFuture = listArtifactVersionsAsync(sessionKey, filename)
    val result = versionsFuture.thenApply { versions ->
      when (version) {
        null -> versions.maxByOrNull { it.version }
        else -> versions.firstOrNull { it.version == version }
      }
    }
    // A derived future does not cancel its source, so forward cancellation to the listing.
    result.whenComplete { _, _ -> if (result.isCancelled) versionsFuture.cancel(false) }
    return result
  }
}
