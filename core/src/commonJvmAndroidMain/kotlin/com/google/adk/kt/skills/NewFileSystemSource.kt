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

package com.google.adk.kt.skills

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.streams.asSequence
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Filesystem-backed [SkillSource] rooted at the configured base directory.
 *
 * All `suspend` methods are main-safe: blocking filesystem I/O and YAML parsing run on
 * [Dispatchers.IO], with interrupt requests on cancellation and cooperative checks between scan
 * entries.
 */
class NewFileSystemSource
private constructor(
  private val skillsBaseDir: String,
  private val ioDispatcher: CoroutineDispatcher,
  private val onScanEntry: () -> Unit,
) : SkillSource {

  @Suppress("GlobalCoroutineDispatchers") // Blocking filesystem I/O must run on Dispatchers.IO.
  constructor(skillsBaseDir: String) : this(skillsBaseDir, Dispatchers.IO, {})

  internal companion object {
    @JvmSynthetic
    internal fun createForTest(
      skillsBaseDir: String,
      ioDispatcher: CoroutineDispatcher,
      onScanEntry: () -> Unit = {},
    ): NewFileSystemSource = NewFileSystemSource(skillsBaseDir, ioDispatcher, onScanEntry)
  }

  override suspend fun listFrontmatters(): Result<List<Frontmatter>> =
    sourceRunCatchingIo(ioDispatcher) { checkCancelled ->
      val baseDirPath = Paths.get(skillsBaseDir)
      val baseDirStream =
        try {
          Files.list(baseDirPath)
        } catch (e: java.nio.file.NoSuchFileException) {
          throw SkillSourceException("Configured skills base directory does not exist.", e)
        } catch (e: java.nio.file.NotDirectoryException) {
          throw SkillSourceException("Configured skills base path is not a directory.", e)
        }
      baseDirStream.use { stream ->
        Sequence { stream.iterator() }
          .onEach {
            checkCancelled()
            onScanEntry()
          }
          .filter { Files.isDirectory(it) }
          .map { skillDir ->
            try {
              parseSkillFromDir(skillDir).first
            } catch (e: SkillSourceException) {
              throw SkillSourceException("One of the skills is invalid: ${e.message}", e)
            }
          }
          .toList()
      }
    }

  override suspend fun listResources(
    skillName: String,
    resourceDirectoryPath: String,
  ): Result<List<String>> =
    sourceRunCatchingIo(ioDispatcher) { checkCancelled ->
      validateBaseDir()
      val skillDirPath = resolveSkillDir(skillName)
      // Validates the skill.
      val unused = parseSkillFromDir(skillDirPath)

      val normalizedPath = Paths.get(resourceDirectoryPath).normalize()
      if (normalizedPath.isAbsolute || normalizedPath.startsWith(Paths.get(".."))) {
        throw SkillSourceException("Invalid resource path: $resourceDirectoryPath")
      }

      val isRoot = normalizedPath.toString().isEmpty()
      if (!isRoot && normalizedPath.getName(0).toString() !in SkillSource.VALID_RESOURCE_DIRS) {
        throw SkillSourceException(
          "$resourceDirectoryPath must be empty, root (.), or within 'references/', 'assets/', or 'scripts/'"
        )
      }

      val fullResourceDirPath = if (isRoot) skillDirPath else skillDirPath.resolve(normalizedPath)
      if (!Files.exists(fullResourceDirPath)) {
        throw SkillSourceException("Resource not found: $resourceDirectoryPath")
      }

      val targets =
        if (isRoot) SkillSource.VALID_RESOURCE_DIRS else listOf(normalizedPath.toString())
      buildList {
        for (target in targets) {
          checkCancelled()
          val targetPath = skillDirPath.resolve(target)
          if (Files.exists(targetPath)) {
            Files.walk(targetPath).use { stream ->
              stream
                .asSequence()
                .onEach {
                  checkCancelled()
                  onScanEntry()
                }
                .filter { Files.isRegularFile(it) }
                .map { skillDirPath.relativize(it).toString().replace(java.io.File.separator, "/") }
                .forEach { add(it) }
            }
          }
        }
      }
    }

  override suspend fun loadFrontmatter(skillName: String): Result<Frontmatter> =
    sourceRunCatchingIo(ioDispatcher) {
      validateBaseDir()
      parseSkillFromDir(resolveSkillDir(skillName)).first
    }

  override suspend fun loadInstructions(skillName: String): Result<String> =
    sourceRunCatchingIo(ioDispatcher) {
      validateBaseDir()
      parseSkillFromDir(resolveSkillDir(skillName)).second
    }

  override suspend fun loadResource(skillName: String, resourcePath: String): Result<ByteArray> =
    sourceRunCatchingIo(ioDispatcher) {
      validateBaseDir()
      val skillDirPath = resolveSkillDir(skillName)
      // Validates the skill.
      val unused = parseSkillFromDir(skillDirPath)

      val normalizedPath = Paths.get(resourcePath).normalize()
      if (normalizedPath.startsWith(Paths.get("..")) || normalizedPath.isAbsolute) {
        throw SkillSourceException("Invalid resource path: $resourcePath")
      }
      if (
        normalizedPath.nameCount > 0 &&
          normalizedPath.getName(0).toString() !in SkillSource.VALID_RESOURCE_DIRS
      ) {
        throw SkillSourceException(
          "Invalid resource path: $resourcePath must be within 'references/', 'assets/', or 'scripts/'"
        )
      }

      val fullResourcePath = skillDirPath.resolve(normalizedPath)
      if (!Files.exists(fullResourcePath) || !Files.isRegularFile(fullResourcePath)) {
        throw SkillSourceException("Resource $resourcePath not found in skill $skillName")
      }
      try {
        Files.readAllBytes(fullResourcePath)
      } catch (e: java.io.IOException) {
        throw SkillSourceException(
          "Failed to read resource $resourcePath in skill $skillName: ${e.message}",
          e,
        )
      }
    }

  /**
   * Resolves [skillName] to a directory directly under the skills base directory.
   *
   * Rejects names that are not a single path segment and any lexical path that escapes the base
   * directory. Symbolic links are followed, matching ADK Java and ADK Python: an operator may
   * intentionally link a shared skill directory into the skills root, and the model only controls
   * [skillName].
   */
  private fun resolveSkillDir(skillName: String): Path {
    if (!isSingleSegmentSkillName(skillName)) {
      throw SkillSourceException("Invalid skill name: $skillName")
    }
    val baseDirPath = Paths.get(skillsBaseDir).toAbsolutePath().normalize()
    val skillDirPath =
      try {
        baseDirPath.resolve(skillName).normalize()
      } catch (e: java.nio.file.InvalidPathException) {
        throw SkillSourceException("Invalid skill name: $skillName", e)
      }
    if (skillDirPath.parent != baseDirPath) {
      throw SkillSourceException("Invalid skill name: $skillName")
    }
    return skillDirPath
  }

  /**
   * Verifies that [skillsBaseDir] points to an existing directory, throwing [SkillSourceException]
   * otherwise.
   */
  private fun validateBaseDir() {
    val baseDirPath = Paths.get(skillsBaseDir)
    if (!baseDirPath.exists()) {
      throw SkillSourceException("Configured skills base directory does not exist.")
    }
    if (!baseDirPath.isDirectory()) {
      throw SkillSourceException("Configured skills base path is not a directory.")
    }
  }
}

private fun parseSkillFromDir(skillDirPath: Path): Pair<Frontmatter, String> {
  val skillName = skillDirPath.name
  if (!skillDirPath.exists() || !skillDirPath.isDirectory()) {
    throw SkillSourceException("Skill $skillName not found.")
  }

  val skillMdPath = skillDirPath.resolve(SKILL_FILE_NAME)
  if (!skillMdPath.exists()) {
    throw SkillSourceException("Skill $skillName is malformed: missing $SKILL_FILE_NAME.")
  }
  val content =
    try {
      skillMdPath.readText()
    } catch (e: java.io.IOException) {
      throw SkillSourceException(
        "Failed to read $SKILL_FILE_NAME for skill $skillName: ${e.message}",
        e,
      )
    }
  return parseSkillMd(skillName, content)
}
