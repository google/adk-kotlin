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

package com.google.adk.kt.artifacts

import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import com.google.cloud.storage.Blob as GcsBlob
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.Storage.BlobListOption
import com.google.cloud.storage.StorageException
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * An artifact service implementation using Google Cloud Storage (GCS).
 *
 * The blob name format used depends on whether the filename has a user namespace:
 * - For files with user namespace (starting with "user:"):
 *   `{appName}/{userId}/user/{filename}/{version}`
 * - For regular session-scoped files: `{appName}/{userId}/{sessionId}/{filename}/{version}`
 *
 * A session whose id is literally `user` therefore shares the user-scope prefix, and
 * [listArtifactKeys] reports its session-scoped filenames to that user's other sessions, which
 * cannot load them.
 *
 * @property bucketName The name of the GCS bucket to store artifacts in.
 * @property storageClient The configured Google Cloud Storage client.
 */
class GcsArtifactService(private val bucketName: String, private val storageClient: Storage) :
  ArtifactService {

  private val logger = LoggerFactory.getLogger(GcsArtifactService::class)

  /** Checks if the filename has a user namespace (starts with "user:"). */
  private fun fileHasUserNamespace(filename: String?): Boolean =
    filename?.startsWith("user:") == true

  /** Constructs the blob name prefix in GCS for a given artifact. */
  private fun getBlobPrefix(sessionKey: SessionKey, filename: String): String {
    val sessionId =
      requireNotNull(sessionKey.id) { "SessionKey.id is required for GCS artifact operations." }
    return if (fileHasUserNamespace(filename)) {
      "${sessionKey.appName}/${sessionKey.userId}/user/$filename/"
    } else {
      "${sessionKey.appName}/${sessionKey.userId}/$sessionId/$filename/"
    }
  }

  /** Constructs the full blob name in GCS including the version. */
  private fun getBlobName(sessionKey: SessionKey, filename: String, version: Int): String =
    "${getBlobPrefix(sessionKey, filename)}$version"

  override suspend fun saveArtifact(sessionKey: SessionKey, filename: String, artifact: Part): Int =
    saveArtifact(sessionKey, filename, artifact, emptyMap())

  /**
   * Stores [customMetadata] as blob metadata, which holds only strings, so a string value is kept
   * as is and any other value is written as JSON; every value reads back as a string. Keys that ADK
   * artifact services reserve for their own use, such as `adkDisplayName`, are dropped.
   */
  override suspend fun saveArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
    customMetadata: Map<String, Any?>,
  ): Int =
    withContext(Dispatchers.IO) {
      saveArtifactAndReturnBlob(sessionKey, filename, artifact, customMetadata).version
    }

  override suspend fun saveAndReloadArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
  ): Part =
    withContext(Dispatchers.IO) {
      val savedBlob = saveArtifactAndReturnBlob(sessionKey, filename, artifact, emptyMap()).blob
      Part(
        fileData =
          FileData(
            fileUri = "gs://${savedBlob.bucket}/${savedBlob.name}",
            mimeType =
              savedBlob.contentType ?: artifact.inlineData?.mimeType ?: "application/octet-stream",
          )
      )
    }

  private class VersionedBlob(val blob: GcsBlob, val version: Int)

  private fun saveArtifactAndReturnBlob(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
    customMetadata: Map<String, Any?>,
  ): VersionedBlob {
    requireNotNull(artifact.inlineData) { "Saveable artifact must have inline data." }
    requireNotNull(artifact.inlineData.data) { "Saveable artifact inline data must not be null." }
    // Converted before any request, so a value that is not JSON-native costs no round trip.
    val blobMetadata = toBlobMetadata(customMetadata)

    val nextVersion = (listVersionsSync(sessionKey, filename).maxOrNull() ?: -1) + 1

    val blobId = BlobId.of(bucketName, getBlobName(sessionKey, filename, nextVersion))
    val blobInfo =
      BlobInfo.newBuilder(blobId)
        .setContentType(artifact.inlineData.mimeType)
        .setMetadata(blobMetadata)
        .build()

    try {
      return VersionedBlob(
        storageClient.create(
          blobInfo,
          artifact.inlineData.data,
          // doesNotExist() ensures the write fails (throwing HTTP 412) if the version was created
          // concurrently.
          Storage.BlobTargetOption.doesNotExist(),
        ),
        nextVersion,
      )
    } catch (e: StorageException) {
      if (e.code == 412) {
        throw IllegalStateException(
          "Concurrent write collision detected while saving an artifact",
          e,
        )
      }
      throw IllegalStateException("Failed to save artifact to GCS", e)
    }
  }

  override suspend fun loadArtifact(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): Part? =
    withContext(Dispatchers.IO) {
      val versionToLoad =
        version ?: listVersionsSync(sessionKey, filename).maxOrNull() ?: return@withContext null

      try {
        val blob =
          storageClient.get(BlobId.of(bucketName, getBlobName(sessionKey, filename, versionToLoad)))
        if (blob?.exists() != true) return@withContext null
        val part = Part(inlineData = Blob(data = blob.getContent(), mimeType = blob.contentType))
        if (part.isRewindTombstone()) null else part
      } catch (e: StorageException) {
        if (e.code == 404) return@withContext null
        throw IllegalStateException("Failed to load an artifact from GCS", e)
      }
    }

  override suspend fun listArtifactKeys(sessionKey: SessionKey): List<String> =
    withContext(Dispatchers.IO) {
      val sessionId =
        requireNotNull(sessionKey.id) { "SessionKey.id is required for GCS artifact operations." }
      // A blob is {prefix}{filename}/{version}, and the filename may itself contain "/".
      fun getFilenames(prefix: String, errorMessage: String): Set<String> =
        try {
          storageClient
            .list(bucketName, BlobListOption.prefix(prefix), NAME_ONLY_FIELDS)
            .iterateAll()
            .asSequence()
            .mapNotNull { blob ->
              val rest = blob.name.removePrefix(prefix)
              val idx = rest.lastIndexOf('/')
              if (idx >= 0 && parseVersionNumber(rest.substring(idx + 1)) != null) {
                rest.substring(0, idx)
              } else {
                null
              }
            }
            .toSet()
        } catch (e: StorageException) {
          throw IllegalStateException(errorMessage, e)
        }

      coroutineScope {
        val sessionFiles = async {
          getFilenames(
            "${sessionKey.appName}/${sessionKey.userId}/$sessionId/",
            "Failed to list session artifacts from GCS",
          )
        }
        val userFiles = async {
          getFilenames(
            "${sessionKey.appName}/${sessionKey.userId}/user/",
            "Failed to list user artifacts from GCS",
          )
        }
        (sessionFiles.await() + userFiles.await()).sorted()
      }
    }

  override suspend fun deleteArtifact(sessionKey: SessionKey, filename: String): Unit =
    withContext(Dispatchers.IO) {
      val versions = listVersionsSync(sessionKey, filename)
      if (versions.isEmpty()) {
        // The filename is user-derived and must not reach the logs.
        logger.warn { "Attempted to delete an artifact that does not exist in GCS" }
        return@withContext
      }

      try {
        val unused =
          storageClient.delete(
            versions.map { BlobId.of(bucketName, getBlobName(sessionKey, filename, it)) }
          )
      } catch (e: StorageException) {
        throw IllegalStateException("Failed to delete artifact versions from GCS", e)
      }
    }

  override suspend fun listVersions(sessionKey: SessionKey, filename: String): List<Int> =
    withContext(Dispatchers.IO) { listVersionsSync(sessionKey, filename) }

  override suspend fun listArtifactVersions(
    sessionKey: SessionKey,
    filename: String,
  ): List<ArtifactVersion> =
    withContext(Dispatchers.IO) {
      listVersionBlobs(sessionKey, filename, VERSION_METADATA_FIELDS).map {
        it.blob.toArtifactVersion(it.version)
      }
    }

  override suspend fun getArtifactVersion(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): ArtifactVersion? {
    if (version == null) return listArtifactVersions(sessionKey, filename).lastOrNull()
    requireNotNull(sessionKey.id) { "SessionKey.id is required for GCS artifact operations." }
    if (version < 0) return null
    return withContext(Dispatchers.IO) {
      val blob =
        try {
          storageClient.get(BlobId.of(bucketName, getBlobName(sessionKey, filename, version)))
        } catch (e: StorageException) {
          if (e.code == 404) return@withContext null
          throw IllegalStateException("Failed to get an artifact version from GCS", e)
        }
      blob?.toArtifactVersion(version)
    }
  }

  /**
   * Only a blob named `{prefix}{digits}` holds a version: a further "/" means it belongs to an
   * artifact nested under this one, such as "a/b/3" when listing "a".
   */
  private fun parseVersion(blobName: String, prefix: String): Int? =
    parseVersionNumber(blobName.removePrefix(prefix))

  /** Returns null rather than an empty map, so a save without metadata sets none on the blob. */
  private fun toBlobMetadata(customMetadata: Map<String, Any?>): Map<String, String>? =
    customMetadataToJson(customMetadata)
      .filterKeys { it !in RESERVED_METADATA_KEYS }
      .mapValues { (_, json) ->
        if (json is JsonPrimitive && json.isString) json.content else "$json"
      }
      .ifEmpty { null }

  private fun parseVersionNumber(segment: String): Int? =
    segment.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()

  private fun GcsBlob.toArtifactVersion(version: Int): ArtifactVersion =
    ArtifactVersion(
      version = version,
      canonicalUri = "gs://$bucketName/$name",
      createTime =
        checkNotNull(createTimeOffsetDateTime) { "GCS returned a blob without a create time." }
          .toInstant()
          .toKotlinInstant(),
      mimeType = contentType,
      customMetadata = metadata.orEmpty().filterKeys { it !in RESERVED_METADATA_KEYS },
    )

  private fun listVersionsSync(sessionKey: SessionKey, filename: String): List<Int> =
    listVersionBlobs(sessionKey, filename, NAME_ONLY_FIELDS).map { it.version }

  private fun listVersionBlobs(
    sessionKey: SessionKey,
    filename: String,
    fields: BlobListOption,
  ): List<VersionedBlob> {
    val prefix = getBlobPrefix(sessionKey, filename)
    return try {
      storageClient
        .list(bucketName, BlobListOption.prefix(prefix), BlobListOption.delimiter("/"), fields)
        .iterateAll()
        .mapNotNull { blob ->
          if (blob.isDirectory) return@mapNotNull null
          parseVersion(blob.name, prefix)?.let { VersionedBlob(blob, it) }
        }
        .sortedBy { it.version }
    } catch (e: StorageException) {
      if (e.code == 404) {
        emptyList()
      } else {
        // Keep caller values out of the top-level message while preserving the cause.
        throw IllegalStateException("Failed to list artifact versions from GCS (HTTP ${e.code})", e)
      }
    }
  }

  private companion object {
    val NAME_ONLY_FIELDS = BlobListOption.fields(Storage.BlobField.NAME)
    val VERSION_METADATA_FIELDS =
      BlobListOption.fields(
        Storage.BlobField.NAME,
        Storage.BlobField.CONTENT_TYPE,
        Storage.BlobField.TIME_CREATED,
        Storage.BlobField.METADATA,
      )
  }
}

/**
 * Blob metadata keys that ADK artifact services write for their own use, not as custom metadata.
 */
private val RESERVED_METADATA_KEYS =
  setOf("adkDisplayName", "adkIsText", "adkFileUri", "adkFileMimeType", "file_uri")
