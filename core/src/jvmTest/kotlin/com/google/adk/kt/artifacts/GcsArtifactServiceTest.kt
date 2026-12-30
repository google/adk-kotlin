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
import com.google.adk.kt.testing.simplifyEvents
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.api.gax.paging.Page
import com.google.cloud.storage.Blob as GcsBlob
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.Storage.BlobListOption
import com.google.cloud.storage.StorageException
import com.google.common.truth.Truth.assertThat
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.mockito.kotlin.any
import org.mockito.kotlin.anyVararg
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions

class GcsArtifactServiceTest {

  private lateinit var service: GcsArtifactService
  private lateinit var storage: Storage

  private val bucketName = "test-bucket"

  @BeforeTest
  fun setUp() {
    storage = mock()
    service = GcsArtifactService(bucketName, storage)
  }

  @Test
  fun saveArtifact_assignsInitialVersion_returnsVersionZero() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))

    val mockPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn emptyList() }
    val mockBlob = mock<GcsBlob>()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doReturn mockPage
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doReturn
        mockBlob
    }

    val version = service.saveArtifact(SESSION_KEY, FILENAME, artifact)

    assertThat(version).isEqualTo(0)
  }

  @Test
  fun saveArtifact_withExistingVersions_incrementsVersion() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))

    val prefix = "$APP_NAME/$USER_ID/$SESSION_ID/$FILENAME"
    val existingBlob = mock<GcsBlob> { on { name } doReturn "$prefix/4" }
    val mockPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(existingBlob) }
    val mockBlob = mock<GcsBlob>()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doReturn mockPage
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doReturn
        mockBlob
    }

    val version = service.saveArtifact(SESSION_KEY, FILENAME, artifact)

    assertThat(version).isEqualTo(5)
  }

  @Test
  fun saveArtifact_nestedArtifactBlob_doesNotBumpVersion(): Unit = runBlocking {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))
    stubList(blob("$PREFIX/0"), blob("$PREFIX/nested/3"))
    val savedBlob = mock<GcsBlob>()
    storage.stub {
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doReturn
        savedBlob
    }

    assertThat(service.saveArtifact(SESSION_KEY, FILENAME, artifact)).isEqualTo(1)
  }

  @Test
  fun saveArtifact_customMetadata_isStoredAsStringsWithoutReservedKeys(): Unit = runBlocking {
    stubList()
    val savedBlob = mock<GcsBlob>()
    storage.stub {
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doReturn
        savedBlob
    }
    val metadata =
      mapOf(
        "type" to "video_frame_sequence",
        "frameCount" to 2,
        "estimatedFps" to 1.5,
        "complete" to true,
        "note" to null,
        "tags" to listOf("a"),
        "source" to mapOf("kind" to "camera"),
      ) + RESERVED_KEYS.associateWith { "spoofed" }

    val unused0 = service.saveArtifact(SESSION_KEY, FILENAME, part("a"), metadata)
    val unused1 = service.saveArtifact(SESSION_KEY, FILENAME, part("b"))
    val reservedOnly = RESERVED_KEYS.associateWith { "spoofed" }
    val unused2 = service.saveArtifact(SESSION_KEY, FILENAME, part("c"), reservedOnly)

    val infos = argumentCaptor<BlobInfo>()
    verify(storage, times(3))
      .create(infos.capture(), any<ByteArray>(), any<Storage.BlobTargetOption>())
    assertThat(infos.firstValue.metadata)
      .containsExactly(
        "type",
        "video_frame_sequence",
        "frameCount",
        "2",
        "estimatedFps",
        "1.5",
        "complete",
        "true",
        "note",
        "null",
        "tags",
        "[\"a\"]",
        "source",
        "{\"kind\":\"camera\"}",
      )
    assertThat(infos.secondValue.metadata).isNull()
    assertThat(infos.thirdValue.metadata).isNull()
  }

  @Test
  fun listArtifactVersions_blobMetadata_isReportedWithoutReservedKeys(): Unit = runBlocking {
    val metadata = mapOf("frameCount" to "2") + RESERVED_KEYS.associateWith { "x" }
    // Built before stubbing: Mockito rejects creating a mock inside another mock's stubbing.
    val listed = blob("$PREFIX/0", metadata = metadata)
    val fetched = blob("$PREFIX/0", metadata = metadata)
    stubList(listed)
    storage.stub { on { get(BlobId.of(bucketName, "$PREFIX/0")) } doReturn fetched }

    assertThat(service.listArtifactVersions(SESSION_KEY, FILENAME).single().customMetadata)
      .containsExactly("frameCount", "2")
    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME, 0)?.customMetadata)
      .containsExactly("frameCount", "2")
  }

  @Test
  fun saveArtifact_jsonElementCustomMetadata_isStoredAsJson(): Unit = runBlocking {
    stubList()
    val savedBlob = mock<GcsBlob>()
    storage.stub {
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doReturn
        savedBlob
    }
    val metadata =
      mapOf(
        "null" to JsonNull,
        "flag" to JsonPrimitive(true),
        "off" to JsonPrimitive(false),
        "count" to JsonPrimitive(2),
        "text" to JsonPrimitive("a"),
        "obj" to JsonObject(mapOf("kind" to JsonPrimitive("camera"))),
        "arr" to JsonArray(listOf(JsonPrimitive(1))),
      )

    val unused = service.saveArtifact(SESSION_KEY, FILENAME, part("a"), metadata)

    val info = argumentCaptor<BlobInfo>()
    verify(storage).create(info.capture(), any<ByteArray>(), any<Storage.BlobTargetOption>())
    assertThat(info.firstValue.metadata)
      .containsExactly(
        "null",
        "null",
        "flag",
        "true",
        "off",
        "false",
        "count",
        "2",
        "text",
        "a",
        "obj",
        "{\"kind\":\"camera\"}",
        "arr",
        "[1]",
      )
  }

  @Test
  @OptIn(ExperimentalAuthApi::class)
  fun saveArtifact_customMetadataNotJsonNative_throwsBeforeAnyRequest(): Unit = runBlocking {
    val values =
      listOf(
        Double.NaN,
        JsonPrimitive(Double.NaN),
        // Unquoted literals that are no JSON value, as lenient parsing produces.
        lenientLiteral("secret"),
        lenientLiteral("1f"),
        lenientLiteral("0x1p0"),
        lenientLiteral("TRUE"),
        lenientLiteral("01"),
        lenientLiteral("1e400"),
        JsonObject(mapOf("n" to JsonPrimitive(Double.POSITIVE_INFINITY))),
        Part(text = "secret"),
        AuthCredential.ApiKey.of("secret"),
        State.REMOVED,
        mapOf(1 to "secret"),
      )
    // Rejected under a reserved key too, before that key is dropped.
    for (value in values) for (key in listOf("secret", "adkDisplayName")) {
      val error =
        assertFailsWith<IllegalArgumentException> {
          service.saveArtifact(SESSION_KEY, FILENAME, part("a"), mapOf(key to value))
        }

      // Coroutine stack-trace recovery may wrap the error in a copy of itself, so check the chain.
      val chain = generateSequence<Throwable>(error) { it.cause }.toList()
      assertThat(chain.map { it::class }.distinct())
        .containsExactly(IllegalArgumentException::class)
      assertThat(chain.none { it.message.orEmpty().contains("secret") }).isTrue()
    }
    verifyNoInteractions(storage)
  }

  @Test
  fun listArtifactKeys_returnsOnlyUniqueFilenames(): Unit = runBlocking {
    stubList(
      "$SESSION_SCOPE/",
      blob("$SESSION_SCOPE/file1.txt/0"),
      blob("$SESSION_SCOPE/file1.txt/1"),
      blob("$SESSION_SCOPE/file2.txt/0"),
    )
    stubList("$USER_SCOPE/")

    val filenames = service.listArtifactKeys(SESSION_KEY)

    assertThat(filenames).containsExactly("file1.txt", "file2.txt")
  }

  @Test
  fun listArtifactKeys_nestedNames_listsFullNames(): Unit = runBlocking {
    stubList("$SESSION_SCOPE/", blob("$SESSION_SCOPE/a/0"), blob("$SESSION_SCOPE/a/b/3"))
    stubList("$USER_SCOPE/", blob("$USER_SCOPE/user:c/d/0"))

    assertThat(service.listArtifactKeys(SESSION_KEY))
      .containsExactly("a", "a/b", "user:c/d")
      .inOrder()
  }

  @Test
  fun listArtifactKeys_emptyNameAndBlobWithoutVersion_listsOnlyTheEmptyName(): Unit = runBlocking {
    stubList(
      "$SESSION_SCOPE/",
      blob("$SESSION_SCOPE//0"),
      blob("$SESSION_SCOPE/dangling"),
      blob("$SESSION_SCOPE/a/latest"),
      blob("$SESSION_SCOPE/a/b/"),
    )
    stubList("$USER_SCOPE/")

    assertThat(service.listArtifactKeys(SESSION_KEY)).containsExactly("")
  }

  @Test
  fun listVersions_nestedArtifactBlob_isSkipped(): Unit = runBlocking {
    stubList(blob("$PREFIX/0"), blob("$PREFIX/nested/3"))

    assertThat(service.listVersions(SESSION_KEY, FILENAME)).containsExactly(0)
  }

  @Test
  fun loadArtifact_latest_skipsNestedArtifactBlob(): Unit = runBlocking {
    stubList(blob("$PREFIX/0"), blob("$PREFIX/nested/3"))
    val storedBlob =
      mock<GcsBlob> {
        on { exists() } doReturn true
        on { getContent() } doReturn "version 0".toByteArray()
      }
    storage.stub { on { get(BlobId.of(bucketName, "$PREFIX/0")) } doReturn storedBlob }

    val loaded = service.loadArtifact(SESSION_KEY, FILENAME)

    assertThat(loaded?.inlineData?.data?.decodeToString()).isEqualTo("version 0")
  }

  @Test
  fun deleteArtifact_parentOfNestedArtifact_keepsNested(): Unit = runBlocking {
    stubList(blob("$PREFIX/0"), blob("$PREFIX/nested/3"))

    service.deleteArtifact(SESSION_KEY, FILENAME)

    verify(storage).delete(listOf(BlobId.of(bucketName, "$PREFIX/0")))
  }

  @Test
  fun listArtifactVersions_sortsVersionsAndSkipsOtherBlobs(): Unit = runBlocking {
    stubList(
      blob("$PREFIX/9", Instant.fromEpochSeconds(90)),
      blob("$PREFIX/1", Instant.fromEpochMilliseconds(20_250)),
      blob("$PREFIX/0", Instant.fromEpochSeconds(10)),
      // A version of the nested artifact "test-file.txt/nested", not of this one.
      blob("$PREFIX/nested/3"),
      blob("$PREFIX/latest"),
      blob("$PREFIX/-1"),
      blob("$PREFIX/+1"),
    )

    assertThat(service.listArtifactVersions(SESSION_KEY, FILENAME))
      .containsExactly(
        ArtifactVersion(
          version = 0,
          canonicalUri = "gs://$bucketName/$PREFIX/0",
          createTime = Instant.fromEpochSeconds(10),
          mimeType = "text/plain",
        ),
        ArtifactVersion(
          version = 1,
          canonicalUri = "gs://$bucketName/$PREFIX/1",
          createTime = Instant.fromEpochMilliseconds(20_250),
          mimeType = "text/plain",
        ),
        ArtifactVersion(
          version = 9,
          canonicalUri = "gs://$bucketName/$PREFIX/9",
          createTime = Instant.fromEpochSeconds(90),
          mimeType = "text/plain",
        ),
      )
      .inOrder()
  }

  @Test
  fun listArtifactVersions_userScoped_readsTheUserPrefix(): Unit = runBlocking {
    val userBlob = "$APP_NAME/$USER_ID/user/user:doc.txt/0"
    stubList(blob(userBlob))

    val versions = service.listArtifactVersions(SESSION_KEY, "user:doc.txt")

    assertThat(versions.map { it.canonicalUri }).containsExactly("gs://$bucketName/$userBlob")
  }

  @Test
  fun listArtifactVersions_missingArtifact_returnsEmpty(): Unit = runBlocking {
    stubList()

    assertThat(service.listArtifactVersions(SESSION_KEY, FILENAME)).isEmpty()
  }

  @Test
  fun getArtifactVersion_missingArtifact_returnsNull(): Unit = runBlocking {
    stubList()

    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME)).isNull()
  }

  @Test
  fun getArtifactVersion_noVersion_returnsLatestListed(): Unit = runBlocking {
    stubList(blob("$PREFIX/2"), blob("$PREFIX/0"))

    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME)?.version).isEqualTo(2)
  }

  @Test
  fun getArtifactVersion_explicitVersion_getsThatBlobOrNull(): Unit = runBlocking {
    val created = Instant.fromEpochSeconds(30)
    // Built before stubbing: Mockito rejects creating a mock inside another mock's stubbing.
    val storedBlob = blob("$PREFIX/1", created)
    storage.stub { on { get(BlobId.of(bucketName, "$PREFIX/1")) } doReturn storedBlob }

    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME, 1))
      .isEqualTo(
        ArtifactVersion(
          version = 1,
          canonicalUri = "gs://$bucketName/$PREFIX/1",
          createTime = created,
          mimeType = "text/plain",
        )
      )
    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME, 2)).isNull()
  }

  @Test
  fun listArtifactVersions_storageFailure_throwsWithoutTheFilename(): Unit = runBlocking {
    val storageException = listFailure()
    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow storageException
    }

    val error =
      assertFailsWith<IllegalStateException> { service.listArtifactVersions(SESSION_KEY, FILENAME) }

    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
  }

  @Test
  fun getArtifactVersion_storageFailure_throwsWithoutTheFilename(): Unit = runBlocking {
    val storageException = listFailure()
    storage.stub { on { get(any<BlobId>()) } doThrow storageException }

    val error =
      assertFailsWith<IllegalStateException> {
        service.getArtifactVersion(SESSION_KEY, FILENAME, 0)
      }

    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
  }

  @Test
  fun getArtifactVersion_blobNotFound_returnsNull(): Unit = runBlocking {
    storage.stub { on { get(any<BlobId>()) } doThrow StorageException(404, "Not Found") }

    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME, 0)).isNull()
  }

  @Test
  fun getArtifactVersion_negativeVersion_returnsNull(): Unit = runBlocking {
    assertThat(service.getArtifactVersion(SESSION_KEY, FILENAME, -1)).isNull()
    verifyNoInteractions(storage)
  }

  @Test
  fun getArtifactVersion_explicitVersionWithoutSessionId_throws(): Unit = runBlocking {
    val noSession = SESSION_KEY.copy(id = null)

    val unused0 =
      assertFailsWith<IllegalArgumentException> {
        service.getArtifactVersion(noSession, FILENAME, -1)
      }
    val unused1 =
      assertFailsWith<IllegalArgumentException> {
        service.getArtifactVersion(noSession, FILENAME, 0)
      }
    verifyNoInteractions(storage)
  }

  @Test
  fun listArtifactVersions_blobWithoutCreateTime_throws(): Unit = runBlocking {
    stubList(mock<GcsBlob> { on { name } doReturn "$PREFIX/0" })

    val error =
      assertFailsWith<IllegalStateException> { service.listArtifactVersions(SESSION_KEY, FILENAME) }

    assertThat(error.message).doesNotContain(FILENAME)
  }

  @Test
  fun agentContext_withGcsArtifactService_savesArtifact() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "agent dataset".toByteArray(), mimeType = "text/plain"))

    val mockBlob =
      mock<GcsBlob> {
        on { bucket } doReturn bucketName
        on { name } doReturn "$APP_NAME/$USER_ID/$SESSION_ID/$FILENAME/0"
        on { contentType } doReturn "text/plain"
      }

    val mockPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn emptyList() }

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doReturn mockPage
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doReturn
        mockBlob
    }

    val agent =
      DummyAgent(
        name = "artifact-agent",
        onRunAsync = { ctx ->
          val artifactService = ctx.artifactService
          assertThat(artifactService).isNotNull()
          val unused = artifactService!!.saveArtifact(SESSION_KEY, FILENAME, artifact)
          emit(Event(author = Role.MODEL, content = modelMessage("Saved tracking output")))
        },
      )

    val runner = InMemoryRunner(agent = agent, artifactService = service)
    val events =
      runner
        .runAsync(userId = USER_ID, sessionId = SESSION_ID, newMessage = userMessage("Execute run"))
        .toList()

    assertThat(simplifyEvents(events)).containsExactly(Role.MODEL to "Saved tracking output")
    verify(storage).create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>())
  }

  @Test
  fun saveArtifact_concurrentWrite_throwsException() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))

    val mockPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn emptyList() }

    val storageException = StorageException(412, "Precondition Failed: $FILENAME")

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doReturn mockPage
      on { create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>()) } doThrow
        storageException
    }

    val error =
      assertFailsWith<IllegalStateException> {
        service.saveArtifact(SESSION_KEY, FILENAME, artifact)
      }
    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertCausedBy(error, storageException)
  }

  @Test
  fun saveArtifact_listFailsWithNon404_propagatesError() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))
    val storageException = listFailure()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow storageException
    }

    val error =
      assertFailsWith<IllegalStateException> {
        service.saveArtifact(SESSION_KEY, FILENAME, artifact)
      }
    assertThat(error).hasMessageThat().contains("HTTP 500")
    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
    verify(storage, never())
      .create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>())
  }

  @Test
  fun loadArtifact_listFailsWithNon404_propagatesError() = runTest {
    val storageException = listFailure()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow storageException
    }

    val error =
      assertFailsWith<IllegalStateException> {
        service.loadArtifact(SESSION_KEY, FILENAME, version = null)
      }
    assertThat(error).hasMessageThat().contains("HTTP 500")
    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
  }

  @Test
  fun loadArtifact_storageFailure_throwsWithoutTheFilename(): Unit = runBlocking {
    val storageException = listFailure()
    storage.stub { on { get(any<BlobId>()) } doThrow storageException }

    val error =
      assertFailsWith<IllegalStateException> { service.loadArtifact(SESSION_KEY, FILENAME, 0) }

    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
  }

  @Test
  fun loadArtifact_getContentNotFound_returnsNull(): Unit = runBlocking {
    val storedBlob =
      mock<GcsBlob> {
        on { exists() } doReturn true
        on { getContent() } doThrow StorageException(404, "Not Found")
      }
    storage.stub { on { get(any<BlobId>()) } doReturn storedBlob }

    assertThat(service.loadArtifact(SESSION_KEY, FILENAME, 0)).isNull()
  }

  @Test
  fun loadArtifact_getContentStorageFailure_throwsWithoutTheFilename(): Unit = runBlocking {
    val storageException =
      StorageException(503, "Service Unavailable: $USER_ID/$SESSION_ID/$FILENAME")
    val storedBlob =
      mock<GcsBlob> {
        on { exists() } doReturn true
        on { getContent() } doThrow storageException
      }
    storage.stub { on { get(any<BlobId>()) } doReturn storedBlob }

    val error =
      assertFailsWith<IllegalStateException> { service.loadArtifact(SESSION_KEY, FILENAME, 0) }

    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
  }

  @Test
  fun loadArtifact_rewindTombstone_returnsNull(): Unit = runBlocking {
    fun stored(version: Int, type: String?, content: ByteArray) {
      val storedBlob =
        mock<GcsBlob> {
          on { exists() } doReturn true
          on { contentType } doReturn type
          on { getContent() } doReturn content
        }
      storage.stub { on { get(BlobId.of(bucketName, "$PREFIX/$version")) } doReturn storedBlob }
    }
    stored(0, "application/octet-stream", ByteArray(0))
    stored(1, "text/plain", ByteArray(0))
    stored(2, "application/octet-stream", byteArrayOf(1))
    stored(3, null, ByteArray(0))

    assertThat(service.loadArtifact(SESSION_KEY, FILENAME, 0)).isNull()
    assertThat(service.loadArtifact(SESSION_KEY, FILENAME, 1))
      .isEqualTo(Part(inlineData = Blob(mimeType = "text/plain", data = ByteArray(0))))
    assertThat(service.loadArtifact(SESSION_KEY, FILENAME, 2))
      .isEqualTo(
        Part(inlineData = Blob(mimeType = "application/octet-stream", data = byteArrayOf(1)))
      )
    assertThat(service.loadArtifact(SESSION_KEY, FILENAME, 3))
      .isEqualTo(Part(inlineData = Blob(mimeType = null, data = ByteArray(0))))
  }

  @Test
  fun loadArtifact_latestIsRewindTombstone_returnsNullWhileEarlierVersionLoads(): Unit =
    runBlocking {
      val v0 =
        mock<GcsBlob> {
          on { name } doReturn "$PREFIX/0"
          on { exists() } doReturn true
          on { contentType } doReturn "text/plain"
          on { getContent() } doReturn "hello".toByteArray()
        }
      val v1 =
        mock<GcsBlob> {
          on { name } doReturn "$PREFIX/1"
          on { exists() } doReturn true
          on { contentType } doReturn "application/octet-stream"
          on { getContent() } doReturn ByteArray(0)
        }
      stubList(v0, v1)
      storage.stub {
        on { get(BlobId.of(bucketName, "$PREFIX/0")) } doReturn v0
        on { get(BlobId.of(bucketName, "$PREFIX/1")) } doReturn v1
      }

      assertThat(service.loadArtifact(SESSION_KEY, FILENAME, version = null)).isNull()
      assertThat(service.loadArtifact(SESSION_KEY, FILENAME, version = 0))
        .isEqualTo(Part(inlineData = Blob(mimeType = "text/plain", data = "hello".toByteArray())))
    }

  @Test
  fun rewindAsync_gcsLoadFailure_propagatesAndAppendsNoEvent(): Unit = runBlocking {
    val storageException = StorageException(503, "Service Unavailable")
    val storedBlob =
      mock<GcsBlob> {
        on { exists() } doReturn true
        on { getContent() } doThrow storageException
      }
    storage.stub { on { get(BlobId.of(bucketName, "$PREFIX/0")) } doReturn storedBlob }

    val runner = InMemoryRunner(agent = DummyAgent(), appName = APP_NAME, artifactService = service)
    val session = runner.sessionService.createSession(SESSION_KEY)
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "inv1",
          author = Role.MODEL,
          content = modelMessage("saved v0"),
          actions = EventActions(artifactDelta = mutableMapOf(FILENAME to 0)),
        ),
      )
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "inv2",
          author = Role.MODEL,
          content = modelMessage("saved v1"),
          actions = EventActions(artifactDelta = mutableMapOf(FILENAME to 1)),
        ),
      )

    val error =
      assertFailsWith<IllegalStateException> {
        runner.rewindAsync(USER_ID, SESSION_ID, rewindBeforeInvocationId = "inv2")
      }

    assertCausedBy(error, storageException)
    verify(storage, never())
      .create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>())
    assertThat(runner.sessionService.getSession(SESSION_KEY)!!.events).hasSize(2)
  }

  @Test
  fun deleteArtifact_listFailsWithNon404_propagatesError() = runTest {
    val storageException = listFailure()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow storageException
    }

    val error =
      assertFailsWith<IllegalStateException> { service.deleteArtifact(SESSION_KEY, FILENAME) }
    assertThat(error).hasMessageThat().contains("HTTP 500")
    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    assertCausedBy(error, storageException)
    verify(storage, never()).delete(any<Iterable<BlobId>>())
  }

  @Test
  fun listVersions_listFailsWith404_returnsEmptyList() = runTest {
    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow
        StorageException(404, "Not Found")
    }

    val versions = service.listVersions(SESSION_KEY, FILENAME)

    assertThat(versions).isEmpty()
  }

  @Test
  fun listVersions_listFailsWithNon404_propagatesError() = runTest {
    val storageException = listFailure()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow storageException
    }

    val error =
      assertFailsWith<IllegalStateException> { service.listVersions(SESSION_KEY, FILENAME) }
    assertThat(error).hasMessageThat().contains("HTTP 500")
    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    // Coroutine stack trace recovery adds a different number of wrappers on different JDKs.
    assertCausedBy(error, storageException)
  }

  @Test
  fun saveAndReloadArtifact_listFailsWithNon404_propagatesError() = runTest {
    val artifact =
      Part(inlineData = Blob(data = "test content".toByteArray(), mimeType = "text/plain"))
    val storageException = listFailure()

    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doThrow storageException
    }

    val error =
      assertFailsWith<IllegalStateException> {
        service.saveAndReloadArtifact(SESSION_KEY, FILENAME, artifact)
      }
    assertThat(error).hasMessageThat().contains("HTTP 500")
    assertThat(error).hasMessageThat().doesNotContain(FILENAME)
    assertThat(error).hasMessageThat().doesNotContain(USER_ID)
    assertThat(error).hasMessageThat().doesNotContain(SESSION_ID)
    // Coroutine stack trace recovery adds a different number of wrappers on different JDKs.
    assertCausedBy(error, storageException)
    verify(storage, never())
      .create(any<BlobInfo>(), any<ByteArray>(), any<Storage.BlobTargetOption>())
  }

  @Test
  fun listArtifactKeys_passesPrefixAndNameFieldsWithoutDelimiter(): Unit = runBlocking {
    val capturedOptions = Collections.synchronizedList(mutableListOf<List<BlobListOption>>())
    val sessionBlob = blob("$SESSION_SCOPE/dir/sub/file.txt/0")
    val userBlob = blob("$USER_SCOPE/user:dir/doc.txt/0")
    val sessionPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(sessionBlob) }
    val userPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(userBlob) }
    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doAnswer
        { invocation ->
          val options = invocation.arguments.drop(1).map { it as BlobListOption }
          capturedOptions.add(options)
          if (BlobListOption.prefix("$USER_SCOPE/") in options) userPage else sessionPage
        }
    }

    val keys = service.listArtifactKeys(SESSION_KEY)

    assertThat(keys).containsExactly("dir/sub/file.txt", "user:dir/doc.txt").inOrder()
    val expectedNameFields = BlobListOption.fields(Storage.BlobField.NAME)
    assertThat(capturedOptions).hasSize(2)
    val byPrefix =
      capturedOptions.associateBy { options ->
        options.single {
          it == BlobListOption.prefix("$SESSION_SCOPE/") ||
            it == BlobListOption.prefix("$USER_SCOPE/")
        }
      }
    assertThat(byPrefix[BlobListOption.prefix("$SESSION_SCOPE/")])
      .containsExactly(BlobListOption.prefix("$SESSION_SCOPE/"), expectedNameFields)
    assertThat(byPrefix[BlobListOption.prefix("$USER_SCOPE/")])
      .containsExactly(BlobListOption.prefix("$USER_SCOPE/"), expectedNameFields)
    capturedOptions.forEach { options ->
      assertThat(options).doesNotContain(BlobListOption.delimiter("/"))
    }
  }

  @Test
  fun listArtifactKeys_listsSessionAndUserScopesConcurrently(): Unit = runBlocking {
    val bothStarted = CountDownLatch(2)
    val overlapped = AtomicBoolean(true)
    val sessionBlob = blob("$SESSION_SCOPE/s.txt/0")
    val userBlob = blob("$USER_SCOPE/user:u.txt/0")
    val sessionPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(sessionBlob) }
    val userPage = mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(userBlob) }
    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doAnswer
        { invocation ->
          bothStarted.countDown()
          if (!bothStarted.await(5, TimeUnit.SECONDS)) {
            overlapped.set(false)
          }
          val options = invocation.arguments.drop(1).map { it as BlobListOption }
          if (BlobListOption.prefix("$USER_SCOPE/") in options) userPage else sessionPage
        }
    }

    val keys = service.listArtifactKeys(SESSION_KEY)

    assertThat(overlapped.get()).isTrue()
    assertThat(keys).containsExactly("s.txt", "user:u.txt").inOrder()
  }

  @Test
  fun listVersions_passesDelimiterAndNameFields_andSkipsDirectories(): Unit = runBlocking {
    val capturedOptions = mutableListOf<List<BlobListOption>>()
    val nestedDir =
      mock<GcsBlob> {
        on { isDirectory } doReturn true
        on { name } doReturn "$PREFIX/nested/"
      }
    // Digit-named directory blob ensures isDirectory is checked rather than only trailing slash.
    val numericDir =
      mock<GcsBlob> {
        on { isDirectory } doReturn true
        on { name } doReturn "$PREFIX/2"
      }
    val v0 = blob("$PREFIX/0")
    val v1 = blob("$PREFIX/1")
    val page =
      mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(v0, v1, nestedDir, numericDir) }
    storage.stub {
      on { list(eq(bucketName), anyVararg<BlobListOption>()) } doAnswer
        { invocation ->
          capturedOptions.add(invocation.arguments.drop(1).map { it as BlobListOption })
          page
        }
    }

    val versions = service.listVersions(SESSION_KEY, FILENAME)

    assertThat(versions).containsExactly(0, 1).inOrder()
    assertThat(capturedOptions).hasSize(1)
    assertThat(capturedOptions.single())
      .containsExactly(
        BlobListOption.prefix("$PREFIX/"),
        BlobListOption.delimiter("/"),
        BlobListOption.fields(Storage.BlobField.NAME),
      )
  }

  @Test
  fun listArtifactVersions_passesDelimiterAndMetadataFields_andSkipsDirectories(): Unit =
    runBlocking {
      val capturedOptions = mutableListOf<List<BlobListOption>>()
      val created = Instant.fromEpochSeconds(42)
      val nestedDir =
        mock<GcsBlob> {
          on { isDirectory } doReturn true
          on { name } doReturn "$PREFIX/nested/"
        }
      val numericDir =
        mock<GcsBlob> {
          on { isDirectory } doReturn true
          on { name } doReturn "$PREFIX/2"
        }
      val v0 = blob("$PREFIX/0", created)
      val page =
        mock<Page<GcsBlob>> { on { iterateAll() } doReturn listOf(v0, nestedDir, numericDir) }
      storage.stub {
        on { list(eq(bucketName), anyVararg<BlobListOption>()) } doAnswer
          { invocation ->
            capturedOptions.add(invocation.arguments.drop(1).map { it as BlobListOption })
            page
          }
      }

      val versions = service.listArtifactVersions(SESSION_KEY, FILENAME)

      assertThat(versions)
        .containsExactly(
          ArtifactVersion(
            version = 0,
            canonicalUri = "gs://$bucketName/$PREFIX/0",
            createTime = created,
            mimeType = "text/plain",
          )
        )
      assertThat(capturedOptions).hasSize(1)
      assertThat(capturedOptions.single())
        .containsExactly(
          BlobListOption.prefix("$PREFIX/"),
          BlobListOption.delimiter("/"),
          BlobListOption.fields(
            Storage.BlobField.NAME,
            Storage.BlobField.CONTENT_TYPE,
            Storage.BlobField.TIME_CREATED,
            Storage.BlobField.METADATA,
          ),
        )
    }

  private fun listFailure(): StorageException =
    StorageException(500, "Internal Server Error: $USER_ID/$SESSION_ID/$FILENAME")

  private fun assertCausedBy(error: Throwable, expected: Throwable) {
    var cause = error.cause
    while (cause != null && cause !== expected) {
      cause = cause.cause
    }
    assertThat(cause).isSameInstanceAs(expected)
  }

  private fun stubList(vararg blobs: GcsBlob) {
    val page = mock<Page<GcsBlob>> { on { iterateAll() } doReturn blobs.toList() }
    storage.stub { on { list(eq(bucketName), anyVararg<BlobListOption>()) } doReturn page }
  }

  private fun stubList(prefix: String, vararg blobs: GcsBlob) {
    val page = mock<Page<GcsBlob>> { on { iterateAll() } doReturn blobs.toList() }
    storage.stub {
      on { list(eq(bucketName), eq(BlobListOption.prefix(prefix)), anyVararg<BlobListOption>()) }
        .doReturn(page)
    }
  }

  private fun blob(
    blobName: String,
    created: Instant = Instant.fromEpochSeconds(0),
    metadata: Map<String, String>? = null,
  ): GcsBlob = mock {
    on { name } doReturn blobName
    on { contentType } doReturn "text/plain"
    on { createTimeOffsetDateTime } doReturn
      OffsetDateTime.ofInstant(created.toJavaInstant(), ZoneOffset.UTC)
    on { this.metadata } doReturn metadata
  }

  private fun lenientLiteral(content: String) =
    Json { isLenient = true }.parseToJsonElement("{\"v\":$content}").jsonObject.getValue("v")

  private fun part(content: String): Part =
    Part(inlineData = Blob(data = content.toByteArray(), mimeType = "text/plain"))

  private companion object {
    const val APP_NAME = "test-app"
    const val USER_ID = "test-user"
    const val SESSION_ID = "test-session"
    const val FILENAME = "test-file.txt"
    const val SESSION_SCOPE = "$APP_NAME/$USER_ID/$SESSION_ID"
    const val PREFIX = "$SESSION_SCOPE/$FILENAME"
    const val USER_SCOPE = "$APP_NAME/$USER_ID/user"
    val SESSION_KEY = SessionKey(appName = APP_NAME, userId = USER_ID, id = SESSION_ID)
    val RESERVED_KEYS =
      listOf("adkDisplayName", "adkIsText", "adkFileUri", "adkFileMimeType", "file_uri")
  }
}
