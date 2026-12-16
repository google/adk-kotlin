/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.webserver.routes

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.ArtifactVersion
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.time.Instant
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@OptIn(FrameworkInternalApi::class)
@RunWith(JUnit4::class)
class ArtifactRoutesTest {

  class FakeArtifactService(
    val onListArtifactKeys: suspend (SessionKey) -> List<String> = { emptyList() },
    val onLoadArtifact: suspend (SessionKey, String, Int?) -> Part? = { _, _, _ -> null },
    val onListVersions: suspend (SessionKey, String) -> List<Int> = { _, _ -> emptyList() },
    // Null falls back to the interface default.
    val onListArtifactVersions: (suspend (SessionKey, String) -> List<ArtifactVersion>)? = null,
    val onGetArtifactVersion: (suspend (SessionKey, String, Int?) -> ArtifactVersion?)? = null,
  ) : ArtifactService {
    override suspend fun saveArtifact(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
    ): Int = 0

    override suspend fun saveAndReloadArtifact(
      sessionKey: SessionKey,
      filename: String,
      artifact: Part,
    ): Part = artifact

    override suspend fun loadArtifact(
      sessionKey: SessionKey,
      filename: String,
      version: Int?,
    ): Part? = onLoadArtifact(sessionKey, filename, version)

    override suspend fun listArtifactKeys(sessionKey: SessionKey): List<String> =
      onListArtifactKeys(sessionKey)

    override suspend fun deleteArtifact(sessionKey: SessionKey, filename: String) {}

    override suspend fun listVersions(sessionKey: SessionKey, filename: String): List<Int> =
      onListVersions(sessionKey, filename)

    override suspend fun listArtifactVersions(
      sessionKey: SessionKey,
      filename: String,
    ): List<ArtifactVersion> =
      when (val handler = onListArtifactVersions) {
        null -> super.listArtifactVersions(sessionKey, filename)
        else -> handler(sessionKey, filename)
      }

    override suspend fun getArtifactVersion(
      sessionKey: SessionKey,
      filename: String,
      version: Int?,
    ): ArtifactVersion? =
      when (val handler = onGetArtifactVersion) {
        null -> super.getArtifactVersion(sessionKey, filename, version)
        else -> handler(sessionKey, filename, version)
      }
  }

  // Version routes. An unrouted path also answers 404, so these tests check the body too.

  @Test
  fun listVersions_existing_returnsVersionList() = testApplication {
    var seenKey: SessionKey? = null
    var seenName: String? = null
    val service =
      FakeArtifactService(
        onListVersions = { key, name ->
          seenKey = key
          seenName = name
          listOf(0, 1, 2)
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response =
      client.get("/apps/testApp/users/testUser/sessions/testSession/artifacts/report.txt/versions")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo("[0,1,2]")
    assertThat(seenKey).isEqualTo(SessionKey("testApp", "testUser", "testSession"))
    assertThat(seenName).isEqualTo("report.txt")
  }

  @Test
  fun listVersions_unknownArtifact_returnsEmptyListNotNotFound() = testApplication {
    val service = FakeArtifactService(onListVersions = { _, _ -> emptyList() })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response =
      client.get("/apps/testApp/users/testUser/sessions/testSession/artifacts/nope.txt/versions")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo("[]")
  }

  @Test
  fun loadVersion_numericId_passesThatVersionToTheService() = testApplication {
    var seenKey: SessionKey? = null
    var seenName: String? = null
    var seenVersion: Int? = -1
    val service =
      FakeArtifactService(
        onLoadArtifact = { key, name, version ->
          seenKey = key
          seenName = name
          seenVersion = version
          Part(text = "v$version")
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response =
      client.get(
        "/apps/testApp/users/testUser/sessions/testSession/artifacts/report.txt/versions/2"
      )

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(seenKey).isEqualTo(SessionKey("testApp", "testUser", "testSession"))
    assertThat(seenName).isEqualTo("report.txt")
    assertThat(seenVersion).isEqualTo(2)
    assertThat(response.bodyAsText()).contains("v2")
  }

  @Test
  fun loadVersion_latest_passesNullVersion() = testApplication {
    var seenVersion: Int? = -1
    val service =
      FakeArtifactService(
        onLoadArtifact = { _, _, version ->
          seenVersion = version
          Part(text = "newest")
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response =
      client.get(
        "/apps/testApp/users/testUser/sessions/testSession/artifacts/report.txt/versions/latest"
      )

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(seenVersion).isNull()
  }

  @Test
  fun loadVersion_nonNumericId_returnsUnprocessableEntity() = testApplication {
    var called = false
    val service =
      FakeArtifactService(
        onLoadArtifact = { _, _, _ ->
          called = true
          Part(text = "should not be reached")
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response =
      client.get(
        "/apps/testApp/users/testUser/sessions/testSession/artifacts/report.txt/versions/banana"
      )

    assertThat(response.status).isEqualTo(HttpStatusCode.UnprocessableEntity)
    assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    assertThat(response.bodyAsText()).isEqualTo("""{"detail":"Invalid version ID"}""")
    assertThat(called).isFalse()
  }

  @Test
  fun loadVersion_missingArtifact_returnsNotFoundFromHandler() = testApplication {
    val service = FakeArtifactService(onLoadArtifact = { _, _, _ -> null })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response =
      client.get(
        "/apps/testApp/users/testUser/sessions/testSession/artifacts/report.txt/versions/7"
      )

    assertThat(response.status).isEqualTo(HttpStatusCode.NotFound)
    assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    assertThat(response.bodyAsText()).isEqualTo("""{"detail":"Artifact not found"}""")
  }

  @Test
  fun listVersionMetadata_existing_returnsEveryVersionAsJson() = testApplication {
    var seenKey: SessionKey? = null
    var seenName: String? = null
    val service =
      FakeArtifactService(
        onListArtifactVersions = { key, name ->
          seenKey = key
          seenName = name
          listOf(TEXT_VERSION, BARE_VERSION)
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo("[$TEXT_VERSION_JSON,$BARE_VERSION_JSON]")
    assertThat(seenKey).isEqualTo(SessionKey("testApp", "testUser", "testSession"))
    assertThat(seenName).isEqualTo("report.txt")
  }

  @Test
  fun listVersionMetadata_unknownArtifact_returnsEmptyList() = testApplication {
    val service = FakeArtifactService(onListArtifactVersions = { _, _ -> emptyList() })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/metadata")

    // `{versionId}` would answer 422 here, so this also shows the literal segment wins.
    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo("[]")
  }

  @Test
  fun getVersionMetadata_numericId_returnsThatVersionAsJson() = testApplication {
    var seenKey: SessionKey? = null
    var seenName: String? = null
    var seenVersion: Int? = -1
    val service =
      FakeArtifactService(
        onGetArtifactVersion = { key, name, version ->
          seenKey = key
          seenName = name
          seenVersion = version
          TEXT_VERSION
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/2/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo(TEXT_VERSION_JSON)
    assertThat(seenKey).isEqualTo(SessionKey("testApp", "testUser", "testSession"))
    assertThat(seenName).isEqualTo("report.txt")
    assertThat(seenVersion).isEqualTo(2)
  }

  @Test
  fun getVersionMetadata_latest_passesNullVersion() = testApplication {
    var seenVersion: Int? = -1
    val service =
      FakeArtifactService(
        onGetArtifactVersion = { _, _, version ->
          seenVersion = version
          BARE_VERSION
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/latest/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo(BARE_VERSION_JSON)
    assertThat(seenVersion).isNull()
  }

  @Test
  fun getVersionMetadata_nonNumericId_returnsUnprocessableEntity() = testApplication {
    var called = false
    val service =
      FakeArtifactService(
        onGetArtifactVersion = { _, _, _ ->
          called = true
          TEXT_VERSION
        }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/banana/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.UnprocessableEntity)
    assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    assertThat(response.bodyAsText()).isEqualTo("""{"detail":"Invalid version ID"}""")
    assertThat(called).isFalse()
  }

  @Test
  fun getVersionMetadata_missingVersion_returnsNotFoundFromHandler() = testApplication {
    val service = FakeArtifactService(onGetArtifactVersion = { _, _, _ -> null })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/7/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.NotFound)
    assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    assertThat(response.bodyAsText()).isEqualTo("""{"detail":"Artifact version not found"}""")
  }

  // Without metadata handlers, FakeArtifactService keeps the interface defaults, which throw.

  @Test
  fun listVersionMetadata_serviceWithoutMetadata_returnsNotImplemented() = testApplication {
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(FakeArtifactService()) }
    }

    val response = client.get("$VERSIONS_PATH/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.NotImplemented)
    assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    assertThat(response.bodyAsText())
      .isEqualTo("""{"detail":"Artifact version metadata is not supported"}""")
  }

  @Test
  fun getVersionMetadata_serviceWithoutMetadata_returnsNotImplemented() = testApplication {
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(FakeArtifactService()) }
    }

    val response = client.get("$VERSIONS_PATH/2/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.NotImplemented)
    assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    assertThat(response.bodyAsText())
      .isEqualTo("""{"detail":"Artifact version metadata is not supported"}""")
  }

  @Test
  fun listVersionMetadata_otherServiceFailure_returnsInternalServerError() = testApplication {
    val service =
      FakeArtifactService(
        onListArtifactVersions = { _, _ -> throw IllegalStateException("storage failed") }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/metadata")

    // No StatusPages is installed, so non-UOE failures answer 500 instead of 501.
    assertThat(response.status).isEqualTo(HttpStatusCode.InternalServerError)
  }

  @Test
  fun getVersionMetadata_otherServiceFailure_returnsInternalServerError() = testApplication {
    val service =
      FakeArtifactService(
        onGetArtifactVersion = { _, _, _ -> throw IllegalStateException("storage failed") }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/2/metadata")

    assertThat(response.status).isEqualTo(HttpStatusCode.InternalServerError)
  }

  @Test
  fun getVersionMetadata_realisticTimestamp_emitsNumericJsonAndParsesBack() = testApplication {
    val version =
      ArtifactVersion(
        version = 3,
        canonicalUri = "test://3",
        createTime = Instant.fromEpochSeconds(1_765_987_200L, 125_000_000),
      )
    val service = FakeArtifactService(onGetArtifactVersion = { _, _, _ -> version })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(service) }
    }

    val response = client.get("$VERSIONS_PATH/3/metadata")
    val body = response.bodyAsText()

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(body)
      .isEqualTo(
        """{"version":3,"canonicalUri":"test://3","customMetadata":{},"createTime":1.765987200125E9}"""
      )
    val createTime = Json.parseToJsonElement(body).jsonObject["createTime"]!!.jsonPrimitive.double
    assertThat(createTime).isEqualTo(1_765_987_200.125)
  }

  @Test
  fun listArtifacts_empty_returnsEmptyList() = testApplication {
    val dummyService = FakeArtifactService(onListArtifactKeys = { emptyList() })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response = client.get("/apps/testApp/users/testUser/sessions/testSession/artifacts")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).isEqualTo("[]")
  }

  @Test
  fun listArtifacts_notEmpty_returnsFilenames() = testApplication {
    val dummyService =
      FakeArtifactService(onListArtifactKeys = { listOf("file1.txt", "file2.txt") })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response = client.get("/apps/testApp/users/testUser/sessions/testSession/artifacts")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    val body = response.bodyAsText()
    assertThat(body).contains("file1.txt")
    assertThat(body).contains("file2.txt")
  }

  @Test
  fun loadArtifact_existing_returnsArtifact() = testApplication {
    val testPart = Part(text = "test content")
    val dummyService =
      FakeArtifactService(
        onLoadArtifact = { _, filename, _ -> if (filename == "test.txt") testPart else null }
      )
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response =
      client.get("/apps/testApp/users/testUser/sessions/testSession/artifacts/test.txt")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(response.bodyAsText()).contains("test content")
  }

  @Test
  fun loadArtifact_notFound_returnsNotFound() = testApplication {
    val dummyService = FakeArtifactService(onLoadArtifact = { _, _, _ -> null })
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response =
      client.get("/apps/testApp/users/testUser/sessions/testSession/artifacts/missing.txt")

    assertThat(response.status).isEqualTo(HttpStatusCode.NotFound)
  }

  @Test
  fun deleteArtifact_existing_returnsNoContent() = testApplication {
    var deleteCalledWithSession: SessionKey? = null
    var deleteCalledWithFilename: String? = null
    val dummyService =
      object : ArtifactService by FakeArtifactService() {
        override suspend fun deleteArtifact(sessionKey: SessionKey, filename: String) {
          deleteCalledWithSession = sessionKey
          deleteCalledWithFilename = filename
        }
      }
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response =
      client.delete("/apps/testApp/users/testUser/sessions/testSession/artifacts/test.txt")

    assertThat(response.status).isEqualTo(HttpStatusCode.NoContent)
    assertThat(deleteCalledWithFilename).isEqualTo("test.txt")
    assertThat(deleteCalledWithSession)
      .isEqualTo(SessionKey(appName = "testApp", userId = "testUser", id = "testSession"))
  }

  @Test
  fun extractArtifactParams_allPresent_returnsSuccess() {
    val params =
      io.ktor.http.parametersOf(
        "appName" to listOf("testApp"),
        "userId" to listOf("testUser"),
        "sessionId" to listOf("testSession"),
        "artifactName" to listOf("testArtifact"),
      )
    val result = extractArtifactParams(params)
    assertThat(result).isInstanceOf(ArtifactRoutesResult.Success::class.java)
    val success = result as ArtifactRoutesResult.Success
    assertThat(success.params.appName).isEqualTo("testApp")
    assertThat(success.params.userId).isEqualTo("testUser")
    assertThat(success.params.sessionId).isEqualTo("testSession")
    assertThat(success.params.artifactName).isEqualTo("testArtifact")
  }

  @Test
  fun extractArtifactParams_missingAppName_returnsError() {
    val params =
      io.ktor.http.parametersOf(
        "userId" to listOf("testUser"),
        "sessionId" to listOf("testSession"),
      )
    val result = extractArtifactParams(params)
    assertThat(result).isInstanceOf(ArtifactRoutesResult.Error::class.java)
    val error = result as ArtifactRoutesResult.Error
    assertThat(error.error).isEqualTo(ArtifactRoutesErrors.ERR_MISSING_APP_NAME)
  }

  @Test
  fun extractArtifactParams_missingArtifactName_whenRequired_returnsError() {
    val params =
      io.ktor.http.parametersOf(
        "appName" to listOf("testApp"),
        "userId" to listOf("testUser"),
        "sessionId" to listOf("testSession"),
      )
    val result = extractArtifactParams(params, requireArtifactName = true)
    assertThat(result).isInstanceOf(ArtifactRoutesResult.Error::class.java)
    val error = result as ArtifactRoutesResult.Error
    assertThat(error.error).isEqualTo(ArtifactRoutesErrors.ERR_MISSING_ARTIFACT_NAME)
  }

  @Test
  fun saveArtifact_withFileDataDisplayName_returnsSavedPart() = testApplication {
    val testPart = Part(fileData = FileData(displayName = "test.txt"))
    var savedFilename: String? = null
    val dummyService =
      object : ArtifactService by FakeArtifactService() {
        override suspend fun saveAndReloadArtifact(
          sessionKey: SessionKey,
          filename: String,
          artifact: Part,
        ): Part {
          savedFilename = filename
          return artifact
        }
      }
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response =
      client.post("/apps/testApp/users/testUser/sessions/testSession/artifacts") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        setBody(adkJson.encodeToString(testPart))
      }

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(savedFilename).isEqualTo("test.txt")
    val responsePart = adkJson.decodeFromString<Part>(response.bodyAsText())
    assertThat(responsePart.fileData?.displayName).isEqualTo("test.txt")
  }

  @Test
  fun saveArtifact_withInlineDataDisplayName_returnsSavedPart() = testApplication {
    val testPart = Part(inlineData = Blob(displayName = "inline.png", data = byteArrayOf(1, 2)))
    var savedFilename: String? = null
    val dummyService =
      object : ArtifactService by FakeArtifactService() {
        override suspend fun saveAndReloadArtifact(
          sessionKey: SessionKey,
          filename: String,
          artifact: Part,
        ): Part {
          savedFilename = filename
          return artifact
        }
      }
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response =
      client.post("/apps/testApp/users/testUser/sessions/testSession/artifacts") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        setBody(adkJson.encodeToString(testPart))
      }

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(savedFilename).isEqualTo("inline.png")
  }

  @Test
  fun saveArtifact_missingFilename_returnsUnprocessableEntity() = testApplication {
    val testPart = Part(text = "no filename")
    val dummyService = FakeArtifactService()
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing { artifactRoutes(dummyService) }
    }

    val response =
      client.post("/apps/testApp/users/testUser/sessions/testSession/artifacts") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        setBody(adkJson.encodeToString(testPart))
      }

    assertThat(response.status).isEqualTo(HttpStatusCode.UnprocessableEntity)
  }

  private companion object {
    const val VERSIONS_PATH =
      "/apps/testApp/users/testUser/sessions/testSession/artifacts/report.txt/versions"

    // A null inside customMetadata is a value, so it stays in the JSON.
    val TEXT_VERSION =
      ArtifactVersion(
        version = 0,
        canonicalUri = "test://0",
        createTime = Instant.fromEpochMilliseconds(1_500),
        mimeType = "text/plain",
        customMetadata = mapOf("owner" to "ada", "note" to null),
      )
    const val TEXT_VERSION_JSON =
      """{"version":0,"canonicalUri":"test://0","customMetadata":{"owner":"ada","note":null},""" +
        """"createTime":1.5,"mimeType":"text/plain"}"""

    val BARE_VERSION =
      ArtifactVersion(
        version = 1,
        canonicalUri = "test://1",
        createTime = Instant.fromEpochMilliseconds(2_250),
      )
    const val BARE_VERSION_JSON =
      """{"version":1,"canonicalUri":"test://1","customMetadata":{},"createTime":2.25}"""
  }
}
