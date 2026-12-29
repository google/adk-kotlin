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

import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Unit tests for [InMemoryArtifactService]. */
class InMemoryArtifactServiceTest {

  private lateinit var service: InMemoryArtifactService

  @BeforeTest
  fun setUp() {
    service = InMemoryArtifactService()
  }

  @Test
  fun saveArtifact_savesAndReturnsVersion() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))
    val version = service.saveArtifact(SESSION_KEY, FILENAME, artifact)
    assertEquals(0, version)
  }

  @Test
  fun loadArtifact_loadsLatest() = runTest {
    val artifact1 =
      Part(inlineData = Blob(data = "content 1".toByteArray(), mimeType = "text/plain"))
    val artifact2 =
      Part(inlineData = Blob(data = "content 2".toByteArray(), mimeType = "text/plain"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, artifact1)
    val unused2 = service.saveArtifact(SESSION_KEY, FILENAME, artifact2)

    val result = service.loadArtifact(SESSION_KEY, FILENAME)
    assertEquals(artifact2, result)
  }

  @Test
  fun loadArtifact_loadsByVersion() = runTest {
    val artifact1 =
      Part(inlineData = Blob(data = "content 1".toByteArray(), mimeType = "text/plain"))
    val artifact2 =
      Part(inlineData = Blob(data = "content 2".toByteArray(), mimeType = "text/plain"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, artifact1)
    val unused2 = service.saveArtifact(SESSION_KEY, FILENAME, artifact2)

    val result = service.loadArtifact(SESSION_KEY, FILENAME, 0)
    assertEquals(artifact1, result)
  }

  @Test
  fun saveAndReloadArtifact_reloadsArtifact() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))
    val result = service.saveAndReloadArtifact(SESSION_KEY, FILENAME, artifact)
    assertEquals(artifact, result)
  }

  @Test
  fun listArtifactKeys_returnsFilenames() = runTest {
    val artifact = Part(inlineData = Blob(data = "content".toByteArray(), mimeType = "text/plain"))
    val unused1 = service.saveArtifact(SESSION_KEY, "file1.txt", artifact)
    val unused2 = service.saveArtifact(SESSION_KEY, "file2.txt", artifact)

    val response = service.listArtifactKeys(SESSION_KEY)
    assertContentEquals(listOf("file1.txt", "file2.txt"), response)
  }

  @Test
  fun deleteArtifact_removesArtifact() = runTest {
    val artifact = Part(inlineData = Blob(data = "content".toByteArray(), mimeType = "text/plain"))
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, artifact)

    service.deleteArtifact(SESSION_KEY, FILENAME)

    val result = service.loadArtifact(SESSION_KEY, FILENAME)
    assertNull(result)
  }

  @Test
  fun userNamespacedArtifact_isVisibleAcrossSessionsForSameUser() = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("shared"))

    val loaded = service.loadArtifact(OTHER_SESSION_KEY, USER_FILENAME)

    assertEquals(part("shared"), loaded)
  }

  @Test
  fun listArtifactKeys_includesUserKeysSavedFromAnotherSession() = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "session.txt", part("x"))
    val unused1 = service.saveArtifact(OTHER_SESSION_KEY, "user:global.txt", part("x"))

    assertContentEquals(
      listOf("session.txt", "user:global.txt"),
      service.listArtifactKeys(SESSION_KEY),
    )
    // The saving session has nothing of its own, so this also covers the empty-session-store case.
    assertContentEquals(listOf("user:global.txt"), service.listArtifactKeys(OTHER_SESSION_KEY))
  }

  @Test
  fun listVersions_userScoped_accumulatesAcrossSessions() = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("first"))
    val unused1 = service.saveArtifact(OTHER_SESSION_KEY, USER_FILENAME, part("second"))

    assertContentEquals(listOf(0, 1), service.listVersions(THIRD_SESSION_KEY, USER_FILENAME))
  }

  @Test
  fun saveArtifact_userScoped_versionsAccumulateAcrossSessions() = runBlocking {
    assertEquals(0, service.saveArtifact(SESSION_KEY, USER_FILENAME, part("first")))
    assertEquals(1, service.saveArtifact(OTHER_SESSION_KEY, USER_FILENAME, part("second")))
  }

  @Test
  fun loadArtifact_userScoped_byExplicitVersionFromAnotherSession() = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("first"))
    val unused1 = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("second"))

    assertEquals(part("first"), service.loadArtifact(OTHER_SESSION_KEY, USER_FILENAME, 0))
  }

  @Test
  fun saveAndReloadArtifact_userScoped_isVisibleAcrossSessions() = runBlocking {
    val unused = service.saveAndReloadArtifact(SESSION_KEY, USER_FILENAME, part("shared"))

    assertEquals(part("shared"), service.loadArtifact(OTHER_SESSION_KEY, USER_FILENAME))
  }

  @Test
  fun deleteArtifact_userScoped_fromAnotherSession() = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("shared"))

    service.deleteArtifact(OTHER_SESSION_KEY, USER_FILENAME)

    assertNull(service.loadArtifact(SESSION_KEY, USER_FILENAME))
    assertContentEquals(emptyList(), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun nullSessionId_userScopedArtifact_reachesSharedUserScope() = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY.copy(id = null), USER_FILENAME, part("shared"))

    assertEquals(part("shared"), service.loadArtifact(SESSION_KEY, USER_FILENAME))
  }

  @Test
  fun nullSessionId_sessionScopedName_isRejected() = runBlocking {
    val noSession = SESSION_KEY.copy(id = null)

    assertFailsWith<IllegalArgumentException> {
      service.saveArtifact(noSession, FILENAME, part("x"))
    }
    assertFailsWith<IllegalArgumentException> { service.loadArtifact(noSession, FILENAME) }
    assertFailsWith<IllegalArgumentException> { service.deleteArtifact(noSession, FILENAME) }
    val unused =
      assertFailsWith<IllegalArgumentException> { service.listVersions(noSession, FILENAME) }
    val unused1 =
      assertFailsWith<IllegalArgumentException> {
        service.listArtifactVersions(noSession, FILENAME)
      }
    val unused2 =
      assertFailsWith<IllegalArgumentException> { service.getArtifactVersion(noSession, FILENAME) }
  }

  @Test
  fun nullSessionId_listArtifactKeys_returnsUserScopeOnly() = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("session"))
    val unused1 = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("user"))

    assertContentEquals(
      listOf(USER_FILENAME),
      service.listArtifactKeys(SESSION_KEY.copy(id = null)),
    )
  }

  @Test
  fun listArtifactKeys_isSorted() = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "b.txt", part("x"))
    val unused1 = service.saveArtifact(SESSION_KEY, "a.txt", part("x"))

    assertContentEquals(listOf("a.txt", "b.txt"), service.listArtifactKeys(SESSION_KEY))
  }

  @Test
  fun userScopedArtifact_isScopedToAppAndUser() = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("shared"))
    val otherUser = SESSION_KEY.copy(userId = "other-user")
    val otherApp = SESSION_KEY.copy(appName = "other-app")

    assertNull(service.loadArtifact(otherUser, USER_FILENAME))
    assertNull(service.loadArtifact(otherApp, USER_FILENAME))
    assertContentEquals(emptyList(), service.listArtifactKeys(otherUser))
    assertContentEquals(emptyList(), service.listArtifactKeys(otherApp))
  }

  @Test
  fun sessionNamedUser_artifactsStayPrivateToThatSession() = runBlocking {
    // A session may legitimately be named "user"; its artifacts must not reach the user scope.
    val sessionNamedUser = SESSION_KEY.copy(id = "user")
    val unused = service.saveArtifact(sessionNamedUser, "report.txt", part("private"))

    assertNull(service.loadArtifact(OTHER_SESSION_KEY, "report.txt"))
    assertContentEquals(emptyList(), service.listArtifactKeys(OTHER_SESSION_KEY))
  }

  @Test
  fun deleteArtifact_userScoped_leavesSessionScopedNameIntact() = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, "x.txt", part("session"))
    val unused1 = service.saveArtifact(SESSION_KEY, "user:x.txt", part("user"))

    service.deleteArtifact(SESSION_KEY, "user:x.txt")

    assertEquals(part("session"), service.loadArtifact(SESSION_KEY, "x.txt"))
    assertNull(service.loadArtifact(SESSION_KEY, "user:x.txt"))
  }

  @Test
  fun listArtifactKeys_failedUserScopedReads_doNotCreatePhantomKeys() = runBlocking {
    // Reads must not materialize the store they miss in, or the miss shows up as a key.
    assertNull(service.loadArtifact(SESSION_KEY, USER_FILENAME))
    assertContentEquals(emptyList(), service.listVersions(SESSION_KEY, USER_FILENAME))
    service.deleteArtifact(SESSION_KEY, USER_FILENAME)

    assertContentEquals(emptyList(), service.listArtifactKeys(OTHER_SESSION_KEY))
  }

  @Test
  fun sessionScopedArtifact_staysPrivateToItsSession() = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("private"))

    assertNull(service.loadArtifact(OTHER_SESSION_KEY, FILENAME))
  }

  @Test
  fun listArtifactVersions_sessionScoped_returnsSessionUris(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("first"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("second"))

    val versions = service.listArtifactVersions(SESSION_KEY, FILENAME)

    assertEquals(listOf(0, 1), versions.map { it.version })
    assertEquals(
      listOf("$SESSION_URI/$FILENAME/versions/0", "$SESSION_URI/$FILENAME/versions/1"),
      versions.map { it.canonicalUri },
    )
    assertTrue(versions.all { it.customMetadata.isEmpty() })
  }

  @Test
  fun saveArtifact_customMetadata_isReportedOnlyForItsVersion(): Unit = runBlocking {
    val metadata = mapOf("stage" to "draft", "pages" to 3, "tags" to listOf("a"), "empty" to null)
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("first"), metadata)
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("second"))

    val versions = service.listArtifactVersions(SESSION_KEY, FILENAME)

    assertEquals(listOf(metadata, emptyMap()), versions.map { it.customMetadata })
    assertEquals(metadata, service.getArtifactVersion(SESSION_KEY, FILENAME, 0)?.customMetadata)
    assertEquals(part("first"), service.loadArtifact(SESSION_KEY, FILENAME, 0))
  }

  @Test
  fun saveArtifact_customMetadata_isCopiedAtSave(): Unit = runBlocking {
    val tags = mutableListOf("a")
    val source = mutableMapOf<String, Any?>("kind" to "camera")
    val metadata = mutableMapOf<String, Any?>("tags" to tags, "source" to source)
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("x"), metadata)

    tags += "b"
    source["kind"] = "screen"
    metadata["late"] = true

    assertEquals(
      mapOf("tags" to listOf("a"), "source" to mapOf("kind" to "camera")),
      service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata,
    )
  }

  @Test
  fun getArtifactVersion_changingReturnedCustomMetadata_leavesTheStoredVersion(): Unit =
    runBlocking {
      val metadata = mapOf("tags" to listOf("a"), "stage" to "draft")
      val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("x"), metadata)

      mutate(service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata)

      assertEquals(metadata, service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata)
    }

  @Test
  fun listArtifactVersions_changingReturnedCustomMetadata_leavesTheStoredVersion(): Unit =
    runBlocking {
      val metadata = mapOf("tags" to listOf("a"), "stage" to "draft")
      val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("x"), metadata)

      mutate(service.listArtifactVersions(SESSION_KEY, FILENAME).single().customMetadata)

      assertEquals(metadata, service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata)
    }

  @Test
  fun saveArtifact_jsonElementCustomMetadata_preservesRuntimeType(): Unit = runBlocking {
    val obj = JsonObject(mapOf("a" to JsonPrimitive(1)))
    val arr = JsonArray(listOf(JsonPrimitive("x")))
    val nested = mapOf("obj" to obj, "arr" to arr)
    val unused =
      service.saveArtifact(
        SESSION_KEY,
        FILENAME,
        part("x"),
        mapOf("obj" to obj, "arr" to arr, "nested" to nested),
      )

    val fromGet = service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata
    val fromList = service.listArtifactVersions(SESSION_KEY, FILENAME).single().customMetadata

    assertEquals(obj, fromGet?.get("obj") as JsonObject)
    assertEquals(arr, fromGet["arr"] as JsonArray)
    assertEquals(obj, (fromGet["nested"] as Map<*, *>)["obj"] as JsonObject)
    assertEquals(arr, (fromGet["nested"] as Map<*, *>)["arr"] as JsonArray)
    assertEquals(obj, fromList["obj"] as JsonObject)
    assertEquals(arr, fromList["arr"] as JsonArray)
  }

  @Test
  fun saveArtifact_jsonObjectOverAMutableMap_isCopiedAtSave(): Unit = runBlocking {
    val content = mutableMapOf<String, JsonElement>("a" to JsonPrimitive(1))
    val items = mutableListOf<JsonElement>(JsonPrimitive("x"))
    val unused =
      service.saveArtifact(
        SESSION_KEY,
        FILENAME,
        part("x"),
        mapOf("obj" to JsonObject(content), "arr" to JsonArray(items)),
      )

    content["a"] = JsonPrimitive(2)
    items += JsonPrimitive("y")

    assertEquals(
      mapOf(
        "obj" to JsonObject(mapOf("a" to JsonPrimitive(1))),
        "arr" to JsonArray(listOf(JsonPrimitive("x"))),
      ),
      service.getArtifactVersion(SESSION_KEY, FILENAME)?.customMetadata,
    )
  }

  /** Changes [customMetadata] as a Java caller can, since Java sees a mutable `java.util.Map`. */
  @Suppress("UNCHECKED_CAST")
  private fun mutate(customMetadata: Map<String, Any?>?) {
    val returned = customMetadata as MutableMap<String, Any?>
    (returned["tags"] as MutableList<Any?>) += "b"
    returned["stage"] = "final"
  }

  @Test
  fun listArtifactVersions_userScoped_returnsUserUrisFromAnySession(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, USER_FILENAME, part("first"))
    val unused1 = service.saveArtifact(OTHER_SESSION_KEY, USER_FILENAME, part("second"))

    assertEquals(
      listOf("$USER_URI/$USER_FILENAME/versions/0", "$USER_URI/$USER_FILENAME/versions/1"),
      service.listArtifactVersions(SESSION_KEY.copy(id = null), USER_FILENAME).map {
        it.canonicalUri
      },
    )
  }

  @Test
  fun listArtifactVersions_mimeType_followsThePartKind(): Unit = runBlocking {
    val parts =
      listOf(
        Part(inlineData = Blob(data = byteArrayOf(1), mimeType = "image/png")),
        Part(text = "hello"),
        Part(fileData = FileData(mimeType = "application/pdf", fileUri = "gs://b/doc.pdf")),
        // Inline data decides even without a type of its own.
        Part(text = "hello", inlineData = Blob(data = byteArrayOf(1))),
        Part(),
      )
    for (part in parts) {
      val unused = service.saveArtifact(SESSION_KEY, FILENAME, part)
    }

    assertEquals(
      listOf("image/png", "text/plain", "application/pdf", null, null),
      service.listArtifactVersions(SESSION_KEY, FILENAME).map { it.mimeType },
    )
  }

  @Test
  fun getArtifactVersion_createTime_isTakenAtSave(): Unit = runBlocking {
    val saveTime = Instant.fromEpochMilliseconds(1_700_000_000_123L)
    val fixedClock =
      object : Clock {
        override fun now(): Instant = saveTime
      }
    val service = InMemoryArtifactService(fixedClock)
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("x"))

    val createTime = assertNotNull(service.getArtifactVersion(SESSION_KEY, FILENAME)).createTime
    assertEquals(saveTime, createTime)
  }

  @Test
  fun getArtifactVersion_twoSavedVersions_returnsLatestRequestedOrNull(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("first"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("second"))
    val all = service.listArtifactVersions(SESSION_KEY, FILENAME)

    assertEquals(all[1], service.getArtifactVersion(SESSION_KEY, FILENAME))
    assertEquals(all[0], service.getArtifactVersion(SESSION_KEY, FILENAME, 0))
    assertNull(service.getArtifactVersion(SESSION_KEY, FILENAME, 2))
    assertNull(service.getArtifactVersion(SESSION_KEY, FILENAME, -1))
  }

  @Test
  fun listArtifactVersions_missingArtifact_returnsEmpty(): Unit = runBlocking {
    assertContentEquals(emptyList(), service.listArtifactVersions(SESSION_KEY, FILENAME))
  }

  @Test
  fun getArtifactVersion_missingArtifact_returnsNull(): Unit = runBlocking {
    assertNull(service.getArtifactVersion(SESSION_KEY, USER_FILENAME))
  }

  @Test
  fun deleteArtifact_removesVersionMetadata(): Unit = runBlocking {
    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("x"))

    service.deleteArtifact(SESSION_KEY, FILENAME)

    assertContentEquals(emptyList(), service.listArtifactVersions(SESSION_KEY, FILENAME))
    assertNull(service.getArtifactVersion(SESSION_KEY, FILENAME))
  }

  @Test
  fun deleteArtifact_thenSave_restartsVersionsAtZero(): Unit = runBlocking {
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("first"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("second"))
    service.deleteArtifact(SESSION_KEY, FILENAME)

    assertEquals(0, service.saveArtifact(SESSION_KEY, FILENAME, part("again")))
    val versions = service.listArtifactVersions(SESSION_KEY, FILENAME)
    assertEquals(listOf(0), versions.map { it.version })
    assertEquals("$SESSION_URI/$FILENAME/versions/0", versions.single().canonicalUri)
    assertEquals(versions.single(), service.getArtifactVersion(SESSION_KEY, FILENAME))
  }

  @Test
  fun interfaceDelegate_forwardsVersionMetadataCalls(): Unit = runBlocking {
    val delegating = object : ArtifactService by service {}
    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("first"))
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("second"))
    val expected = service.listArtifactVersions(SESSION_KEY, FILENAME)

    assertEquals(expected, delegating.listArtifactVersions(SESSION_KEY, FILENAME))
    assertEquals(expected[1], delegating.getArtifactVersion(SESSION_KEY, FILENAME))
    assertEquals(expected[0], delegating.getArtifactVersion(SESSION_KEY, FILENAME, 0))
  }

  @Test
  fun loadArtifact_rewindTombstone_returnsNullWhileEarlierVersionRemainsReadable(): Unit =
    runBlocking {
      val tombstone =
        Part(inlineData = Blob(mimeType = "application/octet-stream", data = ByteArray(0)))
      val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("hello"))
      val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, tombstone)

      assertNull(service.loadArtifact(SESSION_KEY, FILENAME))
      assertNull(service.loadArtifact(SESSION_KEY, FILENAME, 1))
      assertEquals(part("hello"), service.loadArtifact(SESSION_KEY, FILENAME, 0))
      assertEquals(listOf(0, 1), service.listVersions(SESSION_KEY, FILENAME))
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

  private fun part(content: String): Part =
    Part(inlineData = Blob(data = content.toByteArray(), mimeType = "text/plain"))

  companion object {
    private const val APP_NAME = "test-app"
    private const val USER_ID = "test-user"
    private const val SESSION_ID = "test-session"
    private const val FILENAME = "test-file.txt"
    private const val USER_FILENAME = "user:profile.json"
    private val SESSION_KEY = SessionKey(appName = APP_NAME, userId = USER_ID, id = SESSION_ID)
    private val OTHER_SESSION_KEY = SESSION_KEY.copy(id = "another-session")
    private val THIRD_SESSION_KEY = SESSION_KEY.copy(id = "third-session")
    private const val USER_URI = "memory://apps/$APP_NAME/users/$USER_ID/artifacts"
    private const val SESSION_URI =
      "memory://apps/$APP_NAME/users/$USER_ID/sessions/$SESSION_ID/artifacts"
  }
}
