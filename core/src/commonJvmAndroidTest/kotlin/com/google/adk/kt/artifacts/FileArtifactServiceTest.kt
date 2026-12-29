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

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.State
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Part
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

/** Unit tests for [FileArtifactService]. */
class FileArtifactServiceTest {

  private lateinit var baseDir: File
  private lateinit var service: FileArtifactService

  @BeforeTest
  fun setUp() {
    baseDir = Files.createTempDirectory("file-artifacts").toFile()
    service = FileArtifactService(baseDir.path)
  }

  @AfterTest
  fun tearDown() {
    baseDir.deleteRecursively()
  }

  @Test
  fun saveArtifact_firstVersion_returnsZero() = runTest {
    val version = service.saveArtifact(SESSION_KEY, FILENAME, part("hello"))
    assertEquals(0, version)
  }

  @Test
  fun saveArtifact_successiveVersions_increment() = runTest {
    val v0 = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    val v1 = service.saveArtifact(SESSION_KEY, FILENAME, part("b"))
    assertEquals(0, v0)
    assertEquals(1, v1)
  }

  @Test
  fun loadArtifact_noVersion_loadsLatest() = runTest {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("content 1"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("content 2"))

    val loaded = service.loadArtifact(SESSION_KEY, FILENAME)

    assertEquals(part("content 2"), loaded)
  }

  @Test
  fun loadArtifact_explicitVersion_loadsThatVersion() = runTest {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("content 1"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("content 2"))

    val loaded = service.loadArtifact(SESSION_KEY, FILENAME, version = 0)

    assertEquals(part("content 1"), loaded)
  }

  @Test
  fun loadArtifact_preservesMimeType() = runTest {
    val unused =
      service.saveArtifact(
        SESSION_KEY,
        FILENAME,
        Part(inlineData = Blob(data = "x".toByteArray(), mimeType = "image/png")),
      )

    val loaded = service.loadArtifact(SESSION_KEY, FILENAME)

    assertEquals("image/png", loaded?.inlineData?.mimeType)
  }

  @Test
  fun loadArtifact_nullMimeType_roundTripsToNull() = runTest {
    val unused =
      service.saveArtifact(
        SESSION_KEY,
        FILENAME,
        Part(inlineData = Blob(data = "x".toByteArray(), mimeType = null)),
      )

    val loaded = service.loadArtifact(SESSION_KEY, FILENAME)

    assertNull(loaded?.inlineData?.mimeType)
    assertContentEquals("x".toByteArray(), loaded?.inlineData?.data)
  }

  @Test
  fun loadArtifact_preservesDisplayName() = runTest {
    val unused =
      service.saveArtifact(
        SESSION_KEY,
        FILENAME,
        Part(
          inlineData =
            Blob(data = "x".toByteArray(), mimeType = "text/plain", displayName = "My Report")
        ),
      )

    val loaded = service.loadArtifact(SESSION_KEY, FILENAME)

    assertEquals("My Report", loaded?.inlineData?.displayName)
  }

  @Test
  fun loadArtifact_unknownArtifact_returnsNull() = runTest {
    assertNull(service.loadArtifact(SESSION_KEY, "missing.txt"))
  }

  @Test
  fun loadArtifact_unknownVersion_returnsNull() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    assertNull(service.loadArtifact(SESSION_KEY, FILENAME, version = 99))
  }

  @Test
  fun loadArtifact_payloadFileMissing_returnsNull() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    val payload =
      File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/$FILENAME/versions/0/$FILENAME")
    assertTrue(payload.delete())

    assertNull(service.loadArtifact(SESSION_KEY, FILENAME))
  }

  @Test
  fun saveArtifact_withoutInlineData_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, FILENAME, Part(text = "not an artifact"))
    }
  }

  @Test
  fun saveArtifact_nullData_throws(): Unit = runBlocking {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, FILENAME, Part(inlineData = Blob(data = null)))
    }
  }

  @Test
  fun saveAndLoad_emptyNonTombstoneBlob_roundTrips(): Unit = runBlocking {
    val empty = Part(inlineData = Blob(mimeType = "text/plain", data = ByteArray(0)))

    assertEquals(0, service.saveArtifact(SESSION_KEY, FILENAME, empty))

    assertEquals(empty, service.loadArtifact(SESSION_KEY, FILENAME))
  }

  @Test
  fun saveAndLoad_emptyOctetStreamWithDisplayName_roundTrips(): Unit = runBlocking {
    val named =
      Part(
        inlineData =
          Blob(
            mimeType = "application/octet-stream",
            data = ByteArray(0),
            displayName = "empty.bin",
          )
      )

    assertEquals(0, service.saveArtifact(SESSION_KEY, FILENAME, named))

    assertEquals(named, service.loadArtifact(SESSION_KEY, FILENAME))
  }

  @Test
  fun saveArtifact_reservedMetadataBasenames_areRejectedBeforeWriting() = runBlocking {
    val filenames =
      listOf(
        "metadata.json",
        "Metadata.Json",
        "METADATA.JSON",
        "nested/metadata.json",
        "nested\\metadata.json",
        "nested/../metadata.json",
        "metadata.json/child/..",
        "user:metadata.json",
        "user:nested/Metadata.Json",
        "metadata.json.",
        "metadata.json...",
        "metadata.json . . ",
      )

    for (key in listOf(SESSION_KEY, SESSION_KEY.copy(id = null))) {
      for (filename in filenames) {
        val context = "filename=$filename, session=${key.id}"
        val failure =
          assertFailsWith<IllegalArgumentException>(context) {
            service.saveArtifact(key, filename, part("user payload"))
          }
        assertContains(failure.message.orEmpty(), "reserved", message = context)
        assertContentEquals(emptyList(), baseDir.listFiles().orEmpty().toList(), context)
      }
    }
  }

  @Test
  fun saveArtifact_reservedVersionsPathComponents_areRejectedBeforeWriting() = runBlocking {
    val filenames =
      listOf(
        "report/versions/0/x.txt",
        "versions",
        "VERSIONS",
        "versions/x.txt",
        "report/Versions/x.txt",
        "report/versions./x.txt",
        "report/versions . ./x.txt",
        "versions . . ",
        "report\\versions\\0\\x.txt",
        "user:versions/x.txt",
        "user:report/Versions/x.txt",
        "nested/../versions/x.txt",
        "report/child/../versions/x.txt",
      )

    for (key in listOf(SESSION_KEY, SESSION_KEY.copy(id = null))) {
      for (filename in filenames) {
        val context = "filename=$filename, session=${key.id}"
        val failure =
          assertFailsWith<IllegalArgumentException>(context) {
            service.saveArtifact(key, filename, part("user payload"))
          }
        assertContains(failure.message.orEmpty(), "reserved", message = context)
        assertContentEquals(emptyList(), baseDir.listFiles().orEmpty().toList(), context)
      }
    }
  }

  @Test
  fun saveArtifact_reservedNames_omitCallerFilenameFromErrors() = runBlocking {
    for (filename in listOf("private-name/metadata.json", "private-name/versions/x.txt")) {
      val failure =
        assertFailsWith<IllegalArgumentException>("filename=$filename") {
          service.saveArtifact(SESSION_KEY, filename, part("user payload"))
        }
      assertContains(failure.message.orEmpty(), "reserved", message = "filename=$filename")
      assertFalse("private-name" in failure.message.orEmpty(), "filename=$filename")
    }
  }

  @Test
  fun saveAndReloadArtifact_reservedNames_areRejectedBeforeWriting() = runBlocking {
    for (filename in listOf("metadata.json", "report/versions/0/x.txt")) {
      assertFailsWith<IllegalArgumentException>("filename=$filename") {
        service.saveAndReloadArtifact(SESSION_KEY, filename, part("user payload"))
      }
      assertContentEquals(emptyList(), baseDir.listFiles().orEmpty().toList(), "filename=$filename")
    }
  }

  @Test
  fun saveArtifact_similarNamesAndMetadataParentDirectory_roundTrip() = runBlocking {
    for (filename in
      listOf(
        "report.json",
        "metadata.json.bak",
        "metadata.json/report.txt",
        "versions.txt",
        "myversions/report.txt",
        "versions/../normalized.txt",
      )) {
      assertEquals(0, service.saveArtifact(SESSION_KEY, filename, part("user payload")), filename)
      assertEquals(part("user payload"), service.loadArtifact(SESSION_KEY, filename), filename)
      assertContains(service.listArtifactKeys(SESSION_KEY), filename, filename)
    }
  }

  @Test
  fun saveArtifact_versionsInStorageRootAndScopeIdentifiers_roundTrip() = runBlocking {
    val scopedService = FileArtifactService(File(baseDir, "versions").path)
    val key = SESSION_KEY.copy(userId = "versions", id = "versions")

    assertEquals(0, scopedService.saveArtifact(key, FILENAME, part("user payload")))
    assertEquals(part("user payload"), scopedService.loadArtifact(key, FILENAME))
    assertEquals(listOf(FILENAME), scopedService.listArtifactKeys(key))
  }

  @Test
  fun existingMetadataNamedArtifact_remainsReadableAndDeletable() = runBlocking {
    val artifactDir = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/metadata.json")
    val versionDir = File(artifactDir, "versions/0")
    assertTrue(versionDir.mkdirs())
    val metadata =
      """
      {"version":0,"fileName":"metadata.json","canonicalUri":"file:///legacy",
       "createTime":0.0,"mimeType":"application/json"}
      """
        .trimIndent()
        .toByteArray()
    File(versionDir, "metadata.json").writeBytes(metadata)

    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, "metadata.json", part("replacement"))
    }
    assertContentEquals(
      metadata,
      service.loadArtifact(SESSION_KEY, "metadata.json")?.inlineData?.data,
    )
    assertEquals(listOf(0), service.listVersions(SESSION_KEY, "metadata.json"))
    assertEquals(listOf("metadata.json"), service.listArtifactKeys(SESSION_KEY))

    service.deleteArtifact(SESSION_KEY, "metadata.json")

    assertFalse(artifactDir.exists())
    assertNull(service.loadArtifact(SESSION_KEY, "metadata.json"))
  }

  @Test
  fun existingVersionsPathArtifact_remainsReadableAndDeletable() = runBlocking {
    val filename = "report/versions/0/x.txt"
    val artifactDir = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/$filename")
    val versionDir = File(artifactDir, "versions/0")
    assertTrue(versionDir.mkdirs())
    File(versionDir, "x.txt").writeText("legacy payload")
    File(versionDir, "metadata.json")
      .writeText(
        """
        {"version":0,"fileName":"$filename","canonicalUri":"file:///legacy",
         "createTime":0.0,"mimeType":"text/plain"}
        """
          .trimIndent()
      )

    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, filename, part("replacement"))
    }
    assertEquals(part("legacy payload"), service.loadArtifact(SESSION_KEY, filename))
    assertEquals(listOf(0), service.listVersions(SESSION_KEY, filename))

    service.deleteArtifact(SESSION_KEY, filename)

    assertFalse(artifactDir.exists())
    assertNull(service.loadArtifact(SESSION_KEY, filename))
  }

  @Test
  fun saveArtifact_traversalFilename_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, "../../escape.txt", part("x"))
    }
  }

  @Test
  fun saveArtifact_posixAbsoluteFilename_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, "/etc/passwd", part("x"))
    }
  }

  @Test
  fun saveArtifact_windowsRootedAbsoluteFilename_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, """C:\\etc\\passwd""", part("x"))
    }
  }

  @Test
  fun saveArtifact_windowsRootRelativeFilename_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, """\etc\passwd""", part("x"))
    }
  }

  @Test
  fun saveArtifact_windowsDriveRelativeFilename_throws() = runTest {
    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(SESSION_KEY, """C:etc\passwd""", part("x"))
    }
  }

  @Test
  fun saveArtifact_emptyUserId_throws() = runTest {
    val key = SESSION_KEY.copy(userId = "")
    assertFailsWith<IllegalArgumentException> { service.saveArtifact(key, FILENAME, part("x")) }
  }

  @Test
  fun saveArtifact_userIdWithSeparator_throws() = runTest {
    val key = SESSION_KEY.copy(userId = "bad/user")
    assertFailsWith<IllegalArgumentException> { service.saveArtifact(key, FILENAME, part("x")) }
  }

  @Test
  fun saveArtifact_sessionIdTraversalSegment_throws() = runTest {
    val key = SESSION_KEY.copy(id = "..")
    assertFailsWith<IllegalArgumentException> { service.saveArtifact(key, FILENAME, part("x")) }
  }

  @Test
  fun saveArtifact_userIdWithNullByte_throws() = runTest {
    val key = SESSION_KEY.copy(userId = "bad\u0000user")
    assertFailsWith<IllegalArgumentException> { service.saveArtifact(key, FILENAME, part("x")) }
  }

  @Test
  fun saveAndReloadArtifact_returnsFileUriAndMimeType() = runTest {
    val reloaded =
      service.saveAndReloadArtifact(
        SESSION_KEY,
        FILENAME,
        Part(inlineData = Blob(data = "bytes".toByteArray(), mimeType = "text/plain")),
      )

    assertEquals("text/plain", reloaded.fileData?.mimeType)
    assertTrue(reloaded.fileData?.fileUri?.startsWith("file:") == true)
  }

  @Test
  fun saveAndReloadArtifact_nullMimeType_defaultsToOctetStream() = runTest {
    val reloaded =
      service.saveAndReloadArtifact(
        SESSION_KEY,
        FILENAME,
        Part(inlineData = Blob(data = "bytes".toByteArray(), mimeType = null)),
      )

    assertEquals("application/octet-stream", reloaded.fileData?.mimeType)
  }

  @Test
  fun listArtifactKeys_returnsSortedSessionFilenames() = runTest {
    val unused0 = service.saveArtifact(SESSION_KEY, "b.txt", part("x"))
    val unused1 = service.saveArtifact(SESSION_KEY, "a.txt", part("x"))

    assertContentEquals(listOf("a.txt", "b.txt"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun listVersions_returnsAllVersionsSorted() = runTest {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("b"))
    val unused2 = service.saveArtifact(SESSION_KEY, FILENAME, part("c"))

    assertContentEquals(listOf(0, 1, 2), service.listVersions(SESSION_KEY, FILENAME))
  }

  @Test
  fun deleteArtifact_removesArtifact() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))

    service.deleteArtifact(SESSION_KEY, FILENAME)

    assertNull(service.loadArtifact(SESSION_KEY, FILENAME))
    assertContentEquals(emptyList(), service.listVersions(SESSION_KEY, FILENAME))
  }

  @Test
  fun deleteArtifact_missingArtifact_isNoOp() = runTest {
    service.deleteArtifact(SESSION_KEY, "never-saved.txt")

    assertNull(service.loadArtifact(SESSION_KEY, "never-saved.txt"))
  }

  @Test
  fun deleteArtifact_parentOfNestedArtifact_keepsNested(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val unused1 = service.saveArtifact(SESSION_KEY, "doc/nested", part("child"))

    service.deleteArtifact(SESSION_KEY, "doc")

    assertNull(service.loadArtifact(SESSION_KEY, "doc"))
    assertEquals(part("child"), service.loadArtifact(SESSION_KEY, "doc/nested"))
    assertContentEquals(listOf("doc/nested"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun deleteArtifact_parentMissingWithNestedPresent_keepsNested(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, "doc/nested", part("child"))

    service.deleteArtifact(SESSION_KEY, "doc")

    assertEquals(part("child"), service.loadArtifact(SESSION_KEY, "doc/nested"))
    assertContentEquals(listOf("doc/nested"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun deleteArtifact_parentThenNested_prunesEmptyParentDir(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val unused1 = service.saveArtifact(SESSION_KEY, "doc/nested", part("child"))
    val sessionRoot = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts")

    service.deleteArtifact(SESSION_KEY, "doc")
    assertEquals(part("child"), service.loadArtifact(SESSION_KEY, "doc/nested"))

    service.deleteArtifact(SESSION_KEY, "doc/nested")
    assertFalse(File(sessionRoot, "doc").exists())
  }

  @Test
  fun deleteArtifact_nested_prunesEmptyParentsUpToScopeRoot(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val unused1 = service.saveArtifact(SESSION_KEY, "doc/a/b", part("child"))
    val sessionRoot = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts")

    service.deleteArtifact(SESSION_KEY, "doc/a/b")

    assertFalse(File(sessionRoot, "doc/a").exists())
    assertEquals(part("parent"), service.loadArtifact(SESSION_KEY, "doc"))

    service.deleteArtifact(SESSION_KEY, "doc")

    assertContentEquals(emptyArray<String>(), sessionRoot.list())
  }

  @Test
  fun deleteArtifact_symlinkedParentHoldingSibling_keepsSymlinkAndSibling(): Unit = runBlocking {
    val sessionRoot = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts")
    assertTrue(sessionRoot.mkdirs())
    val externalDir = Files.createTempDirectory("external-artifacts").toFile()
    val link = File(sessionRoot, "big").toPath()
    try {
      Files.createSymbolicLink(link, externalDir.toPath())
      val unused0 = service.saveArtifact(SESSION_KEY, "big/a", part("first"))
      val unused1 = service.saveArtifact(SESSION_KEY, "big/b", part("second"))

      service.deleteArtifact(SESSION_KEY, "big/a")

      assertTrue(Files.isSymbolicLink(link))
      assertNull(service.loadArtifact(SESSION_KEY, "big/a"))
      assertEquals(part("second"), service.loadArtifact(SESSION_KEY, "big/b"))
    } finally {
      Files.deleteIfExists(link)
      externalDir.deleteRecursively()
    }
  }

  @Test
  fun userScope_parentAndNestedArtifact_listsBothAndPrunesToUserRoot(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "user:doc", part("parent"))
    val unused1 = service.saveArtifact(SESSION_KEY, "user:doc/nested", part("child"))
    val userRoot = File(baseDir, "users/$USER_ID/artifacts")

    assertContentEquals(
      listOf("user:doc", "user:doc/nested"),
      service.listArtifactKeys(SESSION_KEY),
    )

    service.deleteArtifact(SESSION_KEY, "user:doc/nested")
    service.deleteArtifact(SESSION_KEY, "user:doc")

    assertTrue(userRoot.exists())
    assertContentEquals(emptyArray<String>(), userRoot.list())
  }

  @Test
  fun listVersions_andSave_parentAndNested_areVersionIsolated(): Unit = runBlocking {
    assertEquals(0, service.saveArtifact(SESSION_KEY, "doc", part("parent-v0")))
    assertEquals(0, service.saveArtifact(SESSION_KEY, "doc/nested", part("child-v0")))
    assertEquals(1, service.saveArtifact(SESSION_KEY, "doc/nested", part("child-v1")))

    assertContentEquals(listOf(0), service.listVersions(SESSION_KEY, "doc"))
    assertContentEquals(listOf(0, 1), service.listVersions(SESSION_KEY, "doc/nested"))
    assertEquals(1, service.saveArtifact(SESSION_KEY, "doc", part("parent-v1")))
  }

  @Test
  fun saveArtifact_siblingDeletePrunesNewParent_retriesAndSaves(): Unit = runBlocking {
    val sessionRoot = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts")
    var pruned = false
    // Simulate losing the race inside mkdirs(): the chain is gone after the attempt.
    val service =
      FileArtifactService.withStagingHook(baseDir.path) {
        if (!pruned) {
          pruned = true
          assertTrue(File(sessionRoot, "doc").deleteRecursively())
        }
      }

    val version = service.saveArtifact(SESSION_KEY, "doc/other", part("x"))

    assertTrue(pruned)
    assertEquals(0, version)
    assertEquals(part("x"), service.loadArtifact(SESSION_KEY, "doc/other"))
  }

  @Test
  fun saveArtifact_stagingDirKeepsVanishing_throwsWithoutTheFilename(): Unit = runBlocking {
    val artifactDir = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/$FILENAME")
    val service =
      FileArtifactService.withStagingHook(baseDir.path) {
        assertTrue(artifactDir.deleteRecursively())
      }

    val error =
      assertFailsWith<IOException> { service.saveArtifact(SESSION_KEY, FILENAME, part("x")) }

    assertEquals(IOException::class, error::class)
    assertFalse(FILENAME in error.message.orEmpty())
  }

  @Test
  fun userNamespacedArtifact_isVisibleAcrossSessionsForSameUser() = runTest {
    val userFile = "user:profile.json"
    val unused = service.saveArtifact(SESSION_KEY, userFile, part("shared"))

    val otherSession = SESSION_KEY.copy(id = "another-session")
    val loaded = service.loadArtifact(otherSession, userFile)

    assertEquals(part("shared"), loaded)
  }

  @Test
  fun nullSessionId_isTreatedAsUserScoped() = runTest {
    val key = SESSION_KEY.copy(id = null)
    val unused = service.saveArtifact(key, "doc.txt", part("scoped-to-user"))

    val loaded = service.loadArtifact(key, "doc.txt")

    assertEquals(part("scoped-to-user"), loaded)
  }

  @Test
  fun sessionIdEqualsUser_doesNotCollideWithUserScope() = runTest {
    val key = SESSION_KEY.copy(id = "user")
    val unused0 = service.saveArtifact(key, "report.txt", part("session-data"))
    val unused1 = service.saveArtifact(key, "user:report.txt", part("user-data"))

    assertEquals(part("session-data"), service.loadArtifact(key, "report.txt"))
    assertEquals(part("user-data"), service.loadArtifact(key, "user:report.txt"))
  }

  @Test
  fun nestedFilename_roundTrips() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, "images/photo.png", part("pixels"))

    assertEquals(part("pixels"), service.loadArtifact(SESSION_KEY, "images/photo.png"))
  }

  @Test
  fun listArtifactKeys_includesUserNamespacedKeysWithPrefix() = runTest {
    val unused0 = service.saveArtifact(SESSION_KEY, "session.txt", part("x"))
    val unused1 = service.saveArtifact(SESSION_KEY, "user:global.txt", part("x"))

    assertContentEquals(
      listOf("session.txt", "user:global.txt"),
      service.listArtifactKeys(SESSION_KEY),
    )
  }

  @Test
  fun listArtifactKeys_returnsOriginalFilenameFromMetadata() = runTest {
    // The stored fileName (the caller's original) differs from the normalized on-disk path
    // ("report.txt"), so this pins that listing reports metadata.fileName, not the reconstructed
    // path.
    val unused = service.saveArtifact(SESSION_KEY, "sub/../report.txt", part("x"))

    assertContentEquals(listOf("sub/../report.txt"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun listArtifactKeys_parentAndNestedArtifact_listsBoth(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val unused1 = service.saveArtifact(SESSION_KEY, "doc/nested", part("child"))

    assertContentEquals(listOf("doc", "doc/nested"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun listArtifactKeys_strayDirInsideVersions_isIgnored(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val stray =
      File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/doc/versions/0/sub/versions/0")
    assertTrue(stray.mkdirs())

    assertContentEquals(listOf("doc"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun listArtifactKeys_emptyVersionsDir_isOmitted(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val emptyVersions =
      File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/aborted/versions")
    assertTrue(emptyVersions.mkdirs())

    assertContentEquals(listOf("doc"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun listArtifactKeys_symlinkDirectory_isSkipped(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "doc", part("parent"))
    val sessionRoot = File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts")
    val externalDir = Files.createTempDirectory("external-artifacts").toFile()
    val link = File(sessionRoot, "linked").toPath()
    try {
      val unused1 =
        FileArtifactService(externalDir.path).saveArtifact(SESSION_KEY, "secret", part("outside"))
      Files.createSymbolicLink(link, externalDir.toPath())

      assertContentEquals(listOf("doc"), service.listArtifactKeys(SESSION_KEY))
    } finally {
      Files.deleteIfExists(link)
      externalDir.deleteRecursively()
    }
  }

  @Test
  fun saveArtifact_sessionScoped_usesCrossLanguageLayout() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))

    val payload =
      File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/$FILENAME/versions/0/$FILENAME")
    val metadata =
      File(
        baseDir,
        "users/$USER_ID/sessions/$SESSION_ID/artifacts/$FILENAME/versions/0/metadata.json",
      )
    assertTrue(payload.exists())
    assertTrue(metadata.exists())
  }

  @Test
  fun saveArtifact_userScoped_stripsPrefixAndOmitsSessionFromLayout() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, "user:global.txt", part("a"))

    val payload = File(baseDir, "users/$USER_ID/artifacts/global.txt/versions/0/global.txt")
    assertTrue(payload.exists())
  }

  @Test
  fun artifacts_persistAcrossServiceInstancesOnSameDir() = runTest {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("durable"))

    val reopened = FileArtifactService(baseDir.path)

    assertEquals(part("durable"), reopened.loadArtifact(SESSION_KEY, FILENAME))
  }

  @Test
  fun listArtifactVersions_sessionScoped_returnsAscendingVersionsWithPayloadUris(): Unit =
    runBlocking {
      val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
      val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("b"))

      val versions = service.listArtifactVersions(SESSION_KEY, FILENAME)

      assertEquals(listOf(0, 1), versions.map { it.version })
      assertEquals(listOf(sessionUri(0), sessionUri(1)), versions.map { it.canonicalUri })
      assertEquals(listOf("text/plain", "text/plain"), versions.map { it.mimeType })
      assertTrue(versions.all { it.customMetadata.isEmpty() })
    }

  @Test
  fun saveArtifact_customMetadata_roundTripsThroughTheSidecar(): Unit = runBlocking {
    val metadata =
      mapOf(
        "type" to "video_frame_sequence",
        "frameCount" to 2,
        "estimatedFps" to 1.5,
        "offset" to -3,
        "large" to 1e10,
        "byte" to 1.toByte(),
        "short" to 2.toShort(),
        "long" to 3L,
        "float" to 0.5f,
        "complete" to true,
        "tags" to listOf("a", null),
        "source" to mapOf("kind" to "camera"),
      )
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("a"), metadata)
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("b"))

    val versions = FileArtifactService(baseDir.path).listArtifactVersions(SESSION_KEY, FILENAME)

    // JSON keeps no integer width, so integers read back as Long.
    assertEquals(
      listOf(
        metadata +
          mapOf("frameCount" to 2L, "offset" to -3L, "byte" to 1L, "short" to 2L, "float" to 0.5),
        emptyMap(),
      ),
      versions.map { it.customMetadata },
    )
    assertContains(sidecar(0).readText(), "\"customMetadata\":{\"type\":\"video_frame_sequence\"")
    assertFalse(sidecar(1).readText().contains("customMetadata"))
    assertEquals(part("a"), service.loadArtifact(SESSION_KEY, FILENAME, 0))
  }

  @Test
  fun saveArtifact_customMetadataShapedLikeTheRemovalMarker_readsBackAsAMap(): Unit = runBlocking {
    val metadata = mapOf("source" to mapOf("__ADK_SENTINEL_REMOVED__" to true))
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"), metadata)

    assertEquals(metadata, service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata)
  }

  @Test
  @OptIn(ExperimentalAuthApi::class)
  fun saveArtifact_customMetadataNotJsonNative_throwsBeforeWriting(): Unit = runBlocking {
    val values =
      listOf(
        Clock.System,
        Double.NaN,
        Float.NaN,
        listOf(Double.POSITIVE_INFINITY),
        Part(text = "secret"),
        AuthCredential.ApiKey.of("secret"),
        State.REMOVED,
        mapOf(1 to "secret"),
      )
    for (value in values) {
      val metadata = mapOf("secret-key" to "secret-value", "secret-bad" to value)
      val error =
        assertFailsWith<IllegalArgumentException> {
          service.saveArtifact(SESSION_KEY, FILENAME, part("a"), metadata)
        }

      // Coroutine stack-trace recovery may wrap the error in a copy of itself, so check the chain.
      val chain = generateSequence<Throwable>(error) { it.cause }.toList()
      val type = value::class.simpleName
      assertTrue(chain.all { it::class == IllegalArgumentException::class }, "value: $type")
      assertTrue(chain.none { it.message.orEmpty().contains("secret") }, "value: $type")
    }
    assertFalse(File(baseDir, "users").exists())
  }

  @Test
  fun getArtifactVersion_sidecarWithCustomMetadata_readsIt(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    sidecar(0)
      .writeText(
        """{"version":0,"canonicalUri":"x","customMetadata":{"frameCount":2,"type":"zip"},""" +
          """"createTime":1.5,"mimeType":"text/plain","fileName":"$FILENAME"}"""
      )

    assertEquals(
      mapOf("frameCount" to 2L, "type" to "zip"),
      service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata,
    )
  }

  @Test
  fun listArtifactVersions_userScoped_returnsUserUri(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, "user:global.txt", part("a"))
    val expected =
      File(baseDir, "users/$USER_ID/artifacts/global.txt/versions/0/global.txt").toURI().toString()

    val versions = service.listArtifactVersions(SESSION_KEY.copy(id = null), "user:global.txt")

    assertEquals(listOf(expected), versions.map { it.canonicalUri })
  }

  @Test
  fun listArtifactVersions_missingArtifact_returnsEmpty(): Unit = runBlocking {
    assertContentEquals(emptyList(), service.listArtifactVersions(SESSION_KEY, FILENAME))
  }

  @Test
  fun getArtifactVersion_twoVersions_returnsLatestRequestedOrNull(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("b"))
    val all = service.listArtifactVersions(SESSION_KEY, FILENAME)

    assertEquals(all[1], service.getArtifactVersion(SESSION_KEY, FILENAME))
    assertEquals(all[0], service.getArtifactVersion(SESSION_KEY, FILENAME, 0))
    assertNull(service.getArtifactVersion(SESSION_KEY, FILENAME, 2))
    assertNull(service.getArtifactVersion(SESSION_KEY, FILENAME, -1))
    assertNull(service.getArtifactVersion(SESSION_KEY, "missing.txt"))
  }

  @Test
  fun getArtifactVersion_tamperedSidecar_takesVersionAndUriFromLayout(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    sidecar(0)
      .writeText(
        """{"version":7,"fileName":"x","canonicalUri":"file:///elsewhere","createTime":1.5,""" +
          """"mimeType":"image/png"}"""
      )

    val version = assertNotNull(service.getArtifactVersion(SESSION_KEY, FILENAME))

    assertEquals(
      ArtifactVersion(
        version = 0,
        canonicalUri = sessionUri(0),
        createTime = Instant.fromEpochMilliseconds(1_500),
        mimeType = "image/png",
      ),
      version,
    )
  }

  @Test
  fun getArtifactVersion_missingSidecar_usesNowAndNoMimeType(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"))
    assertTrue(sidecar(0).delete())

    val before = Clock.System.now()
    val version = assertNotNull(service.getArtifactVersion(SESSION_KEY, FILENAME, 0))
    val after = Clock.System.now()

    assertEquals(sessionUri(0), version.canonicalUri)
    assertTrue(version.createTime in before..after)
    assertNull(version.mimeType)
  }

  @Test
  fun loadArtifact_rewindTombstone_returnsNullWhileEarlierVersionRemainsReadable(): Unit =
    runBlocking {
      val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("hello"))
      val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, TOMBSTONE)

      assertNull(service.loadArtifact(SESSION_KEY, FILENAME))
      assertNull(service.loadArtifact(SESSION_KEY, FILENAME, 1))
      assertEquals(part("hello"), service.loadArtifact(SESSION_KEY, FILENAME, 0))
      assertEquals(listOf(0, 1), service.listVersions(SESSION_KEY, FILENAME))
      assertEquals(
        listOf(0, 1),
        service.listArtifactVersions(SESSION_KEY, FILENAME).map { it.version },
      )
    }

  @Test
  fun rewindAsync_artifactCreatedAfterRewindPoint_succeedsAndLoadsNull(): Unit = runBlocking {
    val runner = InMemoryRunner(agent = DummyAgent(), appName = APP_NAME, artifactService = service)
    val session = runner.sessionService.createSession(SESSION_KEY)
    val f1 = part("f1")
    val f2 = part("f2")
    val unusedF1 = service.saveArtifact(SESSION_KEY, "f1", f1)
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "inv1",
          author = "agent",
          content = modelMessage("e1"),
          actions = EventActions(artifactDelta = mutableMapOf("f1" to 0)),
        ),
      )
    val unusedF2 = service.saveArtifact(SESSION_KEY, "f2", f2)
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "inv2",
          author = "agent",
          content = modelMessage("e2"),
          actions = EventActions(artifactDelta = mutableMapOf("f2" to 0)),
        ),
      )

    runner.rewindAsync(USER_ID, SESSION_ID, rewindBeforeInvocationId = "inv2")

    val rewound = assertNotNull(runner.sessionService.getSession(SESSION_KEY))
    assertEquals("inv2", rewound.events.last().actions.rewindBeforeInvocationId)
    assertNull(service.loadArtifact(SESSION_KEY, "f2"))
    assertEquals(f2, service.loadArtifact(SESSION_KEY, "f2", 0))
    assertEquals(f1, service.loadArtifact(SESSION_KEY, "f1"))
  }

  private fun versionDir(version: Int): File =
    File(baseDir, "users/$USER_ID/sessions/$SESSION_ID/artifacts/$FILENAME/versions/$version")

  private fun sessionUri(version: Int): String =
    File(versionDir(version), FILENAME).toURI().toString()

  private fun sidecar(version: Int): File = File(versionDir(version), "metadata.json")

  private fun part(content: String): Part =
    Part(inlineData = Blob(data = content.toByteArray(), mimeType = "text/plain"))

  companion object {
    private const val APP_NAME = "test-app"
    private const val USER_ID = "test-user"
    private const val SESSION_ID = "test-session"
    private const val FILENAME = "test-file.txt"
    private val SESSION_KEY = SessionKey(appName = APP_NAME, userId = USER_ID, id = SESSION_ID)
    private val TOMBSTONE =
      Part(inlineData = Blob(mimeType = "application/octet-stream", data = ByteArray(0)))
  }
}
