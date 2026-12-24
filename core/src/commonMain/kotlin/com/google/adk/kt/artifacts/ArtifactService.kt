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

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Part
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Base interface for artifact services.
 *
 * A `filename` beginning with `user:` addresses an artifact shared by every session of the same
 * user; any other filename addresses one belonging to the session named by the [SessionKey].
 * Whether a service partitions by [SessionKey.appName], what a null [SessionKey.id] means, and
 * whether it honours the given key at all are implementation-defined; see the implementation.
 */
interface ArtifactService {

  /**
   * Saves an artifact.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @param artifact the artifact
   * @return the revision ID (version) of the saved artifact.
   */
  suspend fun saveArtifact(sessionKey: SessionKey, filename: String, artifact: Part): Int

  /**
   * Saves an artifact with [customMetadata], which [listArtifactVersions] reports back as
   * [ArtifactVersion.customMetadata].
   *
   * The default ignores [customMetadata] and saves through the three-argument overload; override it
   * to store the metadata. A wrapper that delegates with `by` must override both overloads to see
   * every save.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @param artifact the artifact
   * @param customMetadata JSON-native values (strings, numbers, booleans, null, lists and maps).
   * @return the revision ID (version) of the saved artifact.
   * @throws IllegalArgumentException if the service stores metadata as JSON and a value has no JSON
   *   form, such as NaN.
   */
  suspend fun saveArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
    customMetadata: Map<String, Any?>,
  ): Int = saveArtifact(sessionKey, filename, artifact)

  /**
   * Saves an artifact and returns it with fileData if available.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @param artifact the artifact to save
   * @return the saved artifact with fileData if available.
   */
  suspend fun saveAndReloadArtifact(sessionKey: SessionKey, filename: String, artifact: Part): Part

  /**
   * Gets an artifact.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @param version Optional version number. If null, loads the latest version.
   * @return the artifact, or `null` if the artifact or version does not exist. Built-in services
   *   also return `null` for a rewind tombstone (an empty `application/octet-stream` inline blob
   *   with no `displayName`; `GcsArtifactService` does not store `displayName` and stores a `null`
   *   `mimeType` as `application/octet-stream`, so any empty `application/octet-stream` or
   *   `null`-`mimeType` blob loads as `null` there regardless of `displayName`).
   * @throws IllegalStateException if the backing store fails to read the artifact.
   */
  suspend fun loadArtifact(sessionKey: SessionKey, filename: String, version: Int? = null): Part?

  /**
   * Lists the filenames visible to a session: its own artifacts plus the user's `user:` ones.
   *
   * @param sessionKey identifies the user and session whose artifacts are listed.
   * @return the artifact filenames, with `user:` prefixes retained.
   */
  suspend fun listArtifactKeys(sessionKey: SessionKey): List<String>

  /**
   * Deletes an artifact.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   */
  suspend fun deleteArtifact(sessionKey: SessionKey, filename: String)

  /**
   * Lists all the versions (as revision IDs) of an artifact.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @return A list of integer version numbers
   */
  suspend fun listVersions(sessionKey: SessionKey, filename: String): List<Int>

  /**
   * Lists the metadata of every version of an artifact, ascending by version.
   *
   * The default throws [UnsupportedOperationException]; override it to support version metadata.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @return the metadata of each version, or an empty list if the artifact does not exist.
   */
  suspend fun listArtifactVersions(
    sessionKey: SessionKey,
    filename: String,
  ): List<ArtifactVersion> =
    throw UnsupportedOperationException("This artifact service does not support version metadata.")

  /**
   * Gets the metadata of one version of an artifact.
   *
   * The default derives it from [listArtifactVersions], so a service only needs to override that.
   *
   * @param sessionKey identifies the user and session the operation is scoped to.
   * @param filename the artifact filename; a `user:` prefix addresses the user scope instead.
   * @param version the version to get; null gets the latest.
   * @return the version's metadata, or null if the artifact or that version does not exist.
   */
  suspend fun getArtifactVersion(
    sessionKey: SessionKey,
    filename: String,
    version: Int? = null,
  ): ArtifactVersion? {
    val versions = listArtifactVersions(sessionKey, filename)
    return when (version) {
      null -> versions.maxByOrNull { it.version }
      else -> versions.firstOrNull { it.version == version }
    }
  }
}

/**
 * The part a session rewind saves to mark an artifact absent at the rewind point.
 *
 * Built-in artifact services load that version as `null`.
 */
internal val REWIND_TOMBSTONE: Part =
  Part(inlineData = Blob(mimeType = "application/octet-stream", data = ByteArray(0)))

/** Returns true when [this] is the marker saved as [REWIND_TOMBSTONE]. */
internal fun Part.isRewindTombstone(): Boolean = this == REWIND_TOMBSTONE

/**
 * Returns the JSON form of [customMetadata] for a service that stores it as JSON. Throws
 * [IllegalArgumentException], naming no key or value, for a value with no JSON form such as NaN.
 */
@OptIn(FrameworkInternalApi::class)
internal fun customMetadataToJson(customMetadata: Map<String, Any?>): Map<String, JsonElement> {
  if (customMetadata.isEmpty()) return emptyMap()
  // Serialization errors echo the values in their messages, so none is passed on.
  return try {
    val json = customMetadata.mapValues { (_, value) ->
      anyToJsonElement(value, adkJson) { unsupported ->
        val type = unsupported::class.simpleName ?: "value of an unnamed type"
        throw IllegalArgumentException("Custom metadata cannot hold a $type; use JSON values.")
      }
    }
    // Rejects non-finite numbers, which have no JSON form.
    val unused = adkJson.encodeToString(JsonObject.serializer(), JsonObject(json))
    json
  } catch (e: SerializationException) {
    throw IllegalArgumentException("Custom metadata holds a value with no JSON form, such as NaN.")
  }
}
