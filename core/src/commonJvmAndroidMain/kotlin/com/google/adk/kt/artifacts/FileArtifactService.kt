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
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement

/**
 * An [ArtifactService] that persists artifacts on the local filesystem.
 *
 * The on-disk layout mirrors the other ADK file-backed artifact services so the same directory can
 * be opened interchangeably across language ports. Each artifact version is a directory holding the
 * raw payload (named after the artifact's basename) plus a `metadata.json` sidecar:
 * ```
 * <baseDir>/users/<userId>/sessions/<sessionId>/artifacts/<artifactPath>/versions/<v>/<basename>
 * <baseDir>/users/<userId>/sessions/<sessionId>/artifacts/<artifactPath>/versions/<v>/metadata.json
 * <baseDir>/users/<userId>/artifacts/<artifactPath>/versions/<v>/<basename>            # user-scoped
 * ```
 *
 * The sidecar stores a version's custom metadata as JSON, so whole numbers in it read back as
 * [Long].
 *
 * An artifact is user-scoped when the session id is `null` or the filename starts with `user:` (the
 * prefix is stripped from the path and preserved in metadata). `<artifactPath>` is derived from the
 * filename, so nested names such as `images/photo.png` create nested directories; absolute paths
 * and names that traverse outside the storage scope (e.g. `../secret`) are rejected.
 *
 * Saving an artifact whose final path segment is `metadata.json` or whose scope-relative path
 * contains a `versions` segment is rejected in any casing, including trailing dots or spaces.
 * Existing artifacts with these names remain readable and deletable.
 *
 * Versions are 0-based and increase monotonically. A version is published atomically by staging its
 * payload and metadata in a temporary directory and renaming it into place, so concurrent readers
 * only ever observe complete versions (payload and metadata together). Writes to the same artifact
 * are additionally serialized by an in-process per-artifact lock; this does not coordinate across
 * separate OS processes.
 *
 * This impl lives in `commonJvmAndroidMain` because it only needs [java.io.File], so the same code
 * serves both Android and the JVM. On Android, prefer the `fromContext` factory (in the
 * `androidMain` source set) which roots `baseDir` at the app-specific external files directory.
 */
@OptIn(FrameworkInternalApi::class)
class FileArtifactService
private constructor(
  private val baseDir: String,
  // Test hook, run after each attempt to create a staging directory.
  private val afterStagingDirAttempt: () -> Unit,
) : ArtifactService {

  /**
   * Creates a [FileArtifactService] rooted at [baseDir].
   *
   * @param baseDir path to the root directory under which all artifacts are stored.
   */
  constructor(baseDir: String) : this(baseDir, {})

  private val logger = LoggerFactory.getLogger(FileArtifactService::class)

  /**
   * Per-artifact write locks, keyed by the resolved artifact directory path. Entries are never
   * evicted; the map is bounded by the number of distinct artifacts a process touches, which is
   * small in practice. [ConcurrentHashMap.computeIfAbsent] guarantees a single [Mutex] instance per
   * key even under concurrent first access.
   */
  private val locks = ConcurrentHashMap<String, Mutex>()

  private fun lockFor(artifactDir: File): Mutex =
    locks.computeIfAbsent(artifactDir.path) { Mutex() }

  override suspend fun saveArtifact(sessionKey: SessionKey, filename: String, artifact: Part): Int =
    saveArtifact(sessionKey, filename, artifact, emptyMap())

  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun saveArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
    customMetadata: Map<String, Any?>,
  ): Int =
    withContext(Dispatchers.IO) {
      val inlineData =
        requireNotNull(artifact.inlineData) { "Saveable artifact must have inline data." }
      val data =
        requireNotNull(inlineData.data) { "Saveable artifact inline data must not be null." }
      // Converted before anything is written, so a value with no JSON form leaves no version.
      val customJson = customMetadataToJson(customMetadata)

      val scopeRoot = artifactScopeRoot(sessionKey, filename)
      val artifactDir = resolveScopedArtifactDir(scopeRoot, filename)
      // Case-insensitive filesystems alias casing; Windows also strips trailing dots and spaces.
      require(!artifactDir.name.trimEnd(' ', '.').equals(METADATA_FILE_NAME, ignoreCase = true)) {
        "Artifact filename is reserved for the metadata document."
      }
      val relativePath = scopeRoot.toPath().relativize(artifactDir.toPath())
      require(
        relativePath.none {
          it.toString().trimEnd(' ', '.').equals(VERSIONS_DIR_NAME, ignoreCase = true)
        }
      ) {
        "Artifact filename contains a reserved versions directory."
      }
      lockFor(artifactDir).withLock {
        val versionsDir = versionsDir(artifactDir)
        val nextVersion = (listVersionsOnDisk(artifactDir).lastOrNull() ?: -1) + 1
        val basename = artifactDir.name
        val finalVersionDir = File(versionsDir, nextVersion.toString())

        // Stage payload + metadata in a temp dir, then publish with a single atomic move so a
        // reader never sees a version missing either file.
        val staging = File(versionsDir, ".staging-$nextVersion-${System.nanoTime()}")
        createStagingDir(staging)
        try {
          File(staging, basename).writeBytes(data)
          val metadata =
            FileArtifactMetadata(
              version = nextVersion,
              fileName = filename,
              canonicalUri = canonicalUri(artifactDir, nextVersion),
              createTime = System.currentTimeMillis() / 1000.0,
              mimeType = inlineData.mimeType,
              displayName = inlineData.displayName,
              customMetadata = customJson.ifEmpty { null },
            )
          File(staging, METADATA_FILE_NAME)
            .writeText(adkJson.encodeToString(FileArtifactMetadata.serializer(), metadata))

          Files.move(staging.toPath(), finalVersionDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
          // No-op on success (already moved away); cleans up a half-written stage on failure.
          if (staging.exists()) staging.deleteRecursively()
        }

        logger.debug { "Saved artifact version $nextVersion." }
        nextVersion
      }
    }

  @Suppress("GlobalCoroutineDispatchers") // File.toURI() stats the filesystem; run off-thread.
  override suspend fun saveAndReloadArtifact(
    sessionKey: SessionKey,
    filename: String,
    artifact: Part,
  ): Part {
    val version = saveArtifact(sessionKey, filename, artifact)
    val uri =
      withContext(Dispatchers.IO) {
        canonicalUri(resolveArtifactDir(sessionKey, filename), version)
      }
    return Part(
      fileData =
        FileData(fileUri = uri, mimeType = artifact.inlineData?.mimeType ?: DEFAULT_MIME_TYPE)
    )
  }

  /**
   * Returns `null` if the artifact or version is missing, holds a rewind tombstone, or fails to
   * read with an [IOException].
   */
  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun loadArtifact(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): Part? =
    withContext(Dispatchers.IO) {
      val artifactDir = resolveArtifactDir(sessionKey, filename)
      val versions = listVersionsOnDisk(artifactDir)
      if (versions.isEmpty()) return@withContext null

      val versionToLoad =
        when (version) {
          null -> versions.last()
          else -> if (version in versions) version else return@withContext null
        }

      val versionDir = versionDir(artifactDir, versionToLoad)
      val payload = File(versionDir, artifactDir.name)
      val metadata = readMetadata(File(versionDir, METADATA_FILE_NAME))
      try {
        if (!payload.exists()) {
          logger.warn { "Artifact payload missing for version $versionToLoad." }
          return@withContext null
        }
        val part =
          Part(
            inlineData =
              Blob(
                data = payload.readBytes(),
                mimeType = metadata?.mimeType,
                displayName = metadata?.displayName,
              )
          )
        if (part.isRewindTombstone()) null else part
      } catch (e: IOException) {
        // The payload may be deleted or become unreadable between the existence check and the read
        // (e.g. a concurrent deleteArtifact). Treat that as a cache miss rather than propagating.
        // Log only the exception type, not the throwable: java.io messages embed the absolute path
        // (and thus userId/filename), which must not reach the logs.
        logger.warn {
          "Failed to read artifact payload for version $versionToLoad (${e::class.simpleName})."
        }
        null
      }
    }

  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun listArtifactKeys(sessionKey: SessionKey): List<String> =
    withContext(Dispatchers.IO) {
      val base = baseRoot(sessionKey.userId)
      val keys = mutableSetOf<String>()

      val sessionId = sessionKey.id
      if (sessionId != null) {
        val sessionRoot = sessionArtifactsDir(base, sessionId)
        for (dir in iterArtifactDirs(sessionRoot)) {
          keys.add(latestMetadata(dir)?.fileName ?: relativePosix(sessionRoot, dir))
        }
      }

      val userRoot = userArtifactsDir(base)
      for (dir in iterArtifactDirs(userRoot)) {
        keys.add(
          latestMetadata(dir)?.fileName ?: "$USER_NAMESPACE_PREFIX${relativePosix(userRoot, dir)}"
        )
      }

      keys.sorted()
    }

  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun deleteArtifact(sessionKey: SessionKey, filename: String): Unit =
    withContext(Dispatchers.IO) {
      val scopeRoot = artifactScopeRoot(sessionKey, filename)
      val artifactDir = resolveScopedArtifactDir(scopeRoot, filename)
      lockFor(artifactDir).withLock {
        val versionsDir = versionsDir(artifactDir)
        if (versionsDir.exists()) {
          // Delete only the versions: the artifact's directory may also hold nested artifacts.
          val deleted = versionsDir.deleteRecursively()
          pruneEmptyDirs(artifactDir, scopeRoot)
          logger.debug { "Deleted artifact (success=$deleted)." }
        } else {
          logger.debug { "Delete requested for missing artifact; nothing to do." }
        }
      }
    }

  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun listVersions(sessionKey: SessionKey, filename: String): List<Int> =
    withContext(Dispatchers.IO) { listVersionsOnDisk(resolveArtifactDir(sessionKey, filename)) }

  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun listArtifactVersions(
    sessionKey: SessionKey,
    filename: String,
  ): List<ArtifactVersion> =
    withContext(Dispatchers.IO) {
      val artifactDir = resolveArtifactDir(sessionKey, filename)
      listVersionsOnDisk(artifactDir).map { readArtifactVersion(artifactDir, it) }
    }

  @Suppress("GlobalCoroutineDispatchers") // Blocking java.io must run off the caller's thread.
  override suspend fun getArtifactVersion(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): ArtifactVersion? =
    withContext(Dispatchers.IO) {
      val artifactDir = resolveArtifactDir(sessionKey, filename)
      val versions = listVersionsOnDisk(artifactDir)
      val versionToRead =
        when (version) {
          null -> versions.lastOrNull()
          in versions -> version
          else -> null
        } ?: return@withContext null
      readArtifactVersion(artifactDir, versionToRead)
    }

  // ---------------------------------------------------------------------------------------------
  // Path resolution
  // ---------------------------------------------------------------------------------------------

  /** Returns the per-user artifacts root, validating the user id as a single path segment. */
  private fun baseRoot(userId: String): File {
    validatePathSegment(userId, "userId")
    return File(baseDir, "users/$userId")
  }

  private fun userArtifactsDir(base: File): File = File(base, "artifacts")

  private fun sessionArtifactsDir(base: File, sessionId: String): File {
    validatePathSegment(sessionId, "sessionId")
    return File(base, "sessions/$sessionId/artifacts")
  }

  /** An artifact is user-scoped when there is no session or the filename opts in via `user:`. */
  private fun isUserScoped(sessionId: String?, filename: String): Boolean =
    sessionId == null || filename.startsWith(USER_NAMESPACE_PREFIX)

  /** Returns the user or session storage scope for an artifact filename. */
  private fun artifactScopeRoot(sessionKey: SessionKey, filename: String): File {
    val base = baseRoot(sessionKey.userId)
    return if (isUserScoped(sessionKey.id, filename)) {
      userArtifactsDir(base)
    } else {
      sessionArtifactsDir(base, requireNotNull(sessionKey.id))
    }
  }

  /** Resolves the directory that holds all versions of a given artifact. */
  private fun resolveArtifactDir(sessionKey: SessionKey, filename: String): File =
    resolveScopedArtifactDir(artifactScopeRoot(sessionKey, filename), filename)

  /**
   * Joins [filename] under [scopeRoot], rejecting absolute paths or paths that escape the scope.
   * Empty names resolve to a stable `artifact` directory, matching the other ADK ports.
   */
  private fun resolveScopedArtifactDir(scopeRoot: File, filename: String): File {
    // Normalize Windows separators so the same name resolves identically on every platform.
    val stripped = stripUserNamespace(filename).trim().replace('\\', '/')
    val relative = Paths.get(stripped).normalize()
    require(
      !stripped.startsWith("/") &&
        !relative.isAbsolute &&
        !relative.startsWith(Paths.get("..")) &&
        !Regex("^[A-Za-z]:").containsMatchIn(stripped)
    ) {
      "Artifact filename '$filename' must be relative to the storage scope and must not traverse " +
        "outside it."
    }
    val relativeString = relative.toString()
    return if (relativeString.isEmpty()) {
      File(scopeRoot, "artifact")
    } else {
      File(scopeRoot, relativeString)
    }
  }

  /** Rejects identifiers that could alter the constructed filesystem path. */
  private fun validatePathSegment(value: String, fieldName: String) {
    require(value.isNotEmpty()) { "$fieldName must not be empty." }
    require(!value.contains('\u0000')) { "$fieldName must not contain null bytes." }
    require(!value.contains('/') && !value.contains('\\')) {
      "$fieldName '$value' must not contain path separators."
    }
    require(value != "." && value != "..") {
      "$fieldName '$value' must not be a traversal segment."
    }
  }

  private fun stripUserNamespace(filename: String): String =
    if (filename.startsWith(USER_NAMESPACE_PREFIX)) {
      filename.substring(USER_NAMESPACE_PREFIX.length)
    } else {
      filename
    }

  // ---------------------------------------------------------------------------------------------
  // On-disk helpers
  // ---------------------------------------------------------------------------------------------

  private fun versionsDir(artifactDir: File): File = File(artifactDir, VERSIONS_DIR_NAME)

  private fun versionDir(artifactDir: File, version: Int): File =
    File(versionsDir(artifactDir), version.toString())

  /** The `file:` URI of a version's payload. [File.toURI] stats the path, so call it off-thread. */
  private fun canonicalUri(artifactDir: File, version: Int): String =
    File(versionDir(artifactDir, version), artifactDir.name).toURI().toString()

  /**
   * Reads the metadata of one version from its directory and `metadata.json` sidecar. The version
   * and URI come from the layout, never the sidecar, so a tampered sidecar cannot redirect callers.
   * Without a readable sidecar the time is now and the MIME type unknown.
   */
  private fun readArtifactVersion(artifactDir: File, version: Int): ArtifactVersion {
    val metadata = readMetadata(File(versionDir(artifactDir, version), METADATA_FILE_NAME))
    return ArtifactVersion(
      version = version,
      canonicalUri = canonicalUri(artifactDir, version),
      createTime =
        if (metadata != null) {
          Instant.fromEpochSeconds(0) + metadata.createTime.seconds
        } else {
          Clock.System.now()
        },
      mimeType = metadata?.mimeType,
      customMetadata = metadata?.customMetadata?.mapValues { jsonElementToAny(it.value) }.orEmpty(),
    )
  }

  /** Lists the published version numbers under an artifact, sorted ascending. */
  private fun listVersionsOnDisk(artifactDir: File): List<Int> =
    versionsDir(artifactDir)
      .listFiles()
      ?.filter { it.isDirectory }
      ?.mapNotNull { it.name.toIntOrNull() }
      ?.sorted() ?: emptyList()

  /** Walks [root], returning every directory that has at least one published version. */
  private fun iterArtifactDirs(root: File): List<File> {
    if (!root.exists()) return emptyList()
    val result = mutableListOf<File>()
    fun walk(dir: File) {
      if (listVersionsOnDisk(dir).isNotEmpty()) result.add(dir)
      // Keep walking past an artifact: its directory may also hold nested ones ("doc/nested").
      dir.listFiles()?.forEach {
        if (it.isDirectory && it.name != VERSIONS_DIR_NAME && !Files.isSymbolicLink(it.toPath())) {
          walk(it)
        }
      }
    }
    walk(root)
    return result
  }

  /**
   * Creates [staging] and its missing parents, making up to [STAGING_DIR_ATTEMPTS] attempts before
   * throwing [IOException]. Deleting a sibling artifact can prune an empty parent this save just
   * created, while once [staging] exists its parents are non-empty and pruning leaves them alone.
   */
  private fun createStagingDir(staging: File) {
    repeat(STAGING_DIR_ATTEMPTS) {
      staging.mkdirs()
      afterStagingDirAttempt()
      if (staging.isDirectory) return
    }
    // No path in the message: it would carry the user, session and filename.
    throw IOException("Failed to create a staging directory for an artifact.")
  }

  /**
   * Deletes [leaf] if empty and each empty parent up to [scopeRoot], stopping at [scopeRoot] or any
   * symbolic link so unlinking a symlink cannot orphan non-empty targets.
   */
  private fun pruneEmptyDirs(leaf: File, scopeRoot: File) {
    val stop = scopeRoot.toPath()
    var dir = leaf.toPath()
    // File.delete removes symlinks even to non-empty directories, so stop before unlinking one.
    while (
      dir != stop && dir.startsWith(stop) && !Files.isSymbolicLink(dir) && dir.toFile().delete()
    ) {
      dir = dir.parent ?: break
    }
  }

  private fun latestMetadata(artifactDir: File): FileArtifactMetadata? {
    val latest = listVersionsOnDisk(artifactDir).lastOrNull() ?: return null
    return readMetadata(File(versionDir(artifactDir, latest), METADATA_FILE_NAME))
  }

  private fun readMetadata(file: File): FileArtifactMetadata? {
    if (!file.exists()) return null
    return try {
      adkJson.decodeFromString(FileArtifactMetadata.serializer(), file.readText())
    } catch (e: SerializationException) {
      // Log only the exception type: the throwable can echo metadata.json content (e.g. fileName).
      logger.warn { "Failed to parse artifact metadata (${e::class.simpleName})." }
      null
    } catch (e: IOException) {
      // Log only the exception type: java.io messages embed the absolute path.
      logger.warn { "Failed to read artifact metadata (${e::class.simpleName})." }
      null
    }
  }

  /** Returns [dir]'s path relative to [root] using POSIX separators. */
  private fun relativePosix(root: File, dir: File): String =
    root.toPath().relativize(dir.toPath()).joinToString("/")

  companion object {
    /** Default sub-directory of the Android storage root under which artifacts are stored. */
    const val DEFAULT_ARTIFACTS_SUBDIR: String = "adk/artifacts"

    private const val USER_NAMESPACE_PREFIX: String = "user:"
    private const val METADATA_FILE_NAME: String = "metadata.json"
    private const val VERSIONS_DIR_NAME: String = "versions"
    private const val STAGING_DIR_ATTEMPTS: Int = 3
    private const val DEFAULT_MIME_TYPE: String = "application/octet-stream"

    @JvmSynthetic
    internal fun withStagingHook(
      baseDir: String,
      afterStagingDirAttempt: () -> Unit,
    ): FileArtifactService = FileArtifactService(baseDir, afterStagingDirAttempt)
  }
}

/**
 * On-disk metadata sidecar for a single artifact version.
 *
 * The field names are the JSON keys and intentionally match the camelCase schema written by the
 * other ADK file-backed artifact services, so versions written by one port are readable by another.
 * Unknown keys are ignored on read via [adkJson]; null optional fields and empty custom metadata
 * are omitted on write.
 */
@Serializable
internal data class FileArtifactMetadata(
  val version: Int,
  val fileName: String,
  val canonicalUri: String,
  val createTime: Double,
  val mimeType: String? = null,
  val displayName: String? = null,
  val customMetadata: Map<String, JsonElement>? = null,
)
