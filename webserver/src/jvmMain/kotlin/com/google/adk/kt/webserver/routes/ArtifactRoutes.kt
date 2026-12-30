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
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Part
import com.google.adk.kt.webserver.models.ArtifactVersionDto
import com.google.adk.kt.webserver.models.SaveArtifactRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.lang.invoke.MethodHandles
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass())

internal data class ArtifactRoutesError(val message: String, val code: HttpStatusCode)

internal object ArtifactRoutesErrors {
  val ERR_MISSING_APP_NAME = ArtifactRoutesError("Missing appName", HttpStatusCode.BadRequest)
  val ERR_MISSING_USER_ID = ArtifactRoutesError("Missing userId", HttpStatusCode.BadRequest)
  val ERR_MISSING_SESSION_ID = ArtifactRoutesError("Missing sessionId", HttpStatusCode.BadRequest)
  val ERR_MISSING_ARTIFACT_NAME =
    ArtifactRoutesError("Missing artifactName", HttpStatusCode.BadRequest)
  val ERR_ARTIFACT_NOT_FOUND = ArtifactRoutesError("Artifact not found", HttpStatusCode.NotFound)
  val ERR_INVALID_VERSION_ID =
    ArtifactRoutesError("Invalid version ID", HttpStatusCode.UnprocessableEntity)
  val ERR_ARTIFACT_VERSION_NOT_FOUND =
    ArtifactRoutesError("Artifact version not found", HttpStatusCode.NotFound)
  // A fixed body, because a third-party service's exception message could quote caller data.
  val ERR_VERSION_METADATA_UNSUPPORTED =
    ArtifactRoutesError("Artifact version metadata is not supported", HttpStatusCode.NotImplemented)
  // Fixed too: a service's rejection message could quote the filename or metadata.
  val ERR_INVALID_ARTIFACT = ArtifactRoutesError("Invalid artifact", HttpStatusCode.BadRequest)
  val ERR_SAVE_FAILED =
    ArtifactRoutesError("Failed to save artifact", HttpStatusCode.InternalServerError)
  val ERR_ARTIFACT_METADATA_UNAVAILABLE =
    ArtifactRoutesError("Artifact metadata unavailable", HttpStatusCode.InternalServerError)
}

/** The version id meaning "no preference", which the artifact service spells as a null version. */
private const val LATEST_VERSION = "latest"

/**
 * Parses a `{versionId}` segment: null for [LATEST_VERSION], otherwise the integer, and calls
 * [onInvalid] for anything else. Callers answer that with 422, not 404, because a malformed id is
 * the client's mistake.
 */
private inline fun parseVersionId(versionId: String, onInvalid: () -> Nothing): Int? =
  when (versionId) {
    LATEST_VERSION -> null
    else -> versionId.toIntOrNull() ?: onInvalid()
  }

internal data class ArtifactParams(
  val appName: String,
  val userId: String,
  val sessionId: String,
  val artifactName: String? = null,
)

internal sealed class ArtifactRoutesResult {
  data class Success(val params: ArtifactParams) : ArtifactRoutesResult()

  data class Error(val error: ArtifactRoutesError) : ArtifactRoutesResult()
}

internal fun extractArtifactParams(
  parameters: io.ktor.http.Parameters,
  requireArtifactName: Boolean = false,
): ArtifactRoutesResult {
  val appName =
    parameters["appName"]
      ?: return ArtifactRoutesResult.Error(ArtifactRoutesErrors.ERR_MISSING_APP_NAME)
  val userId =
    parameters["userId"]
      ?: return ArtifactRoutesResult.Error(ArtifactRoutesErrors.ERR_MISSING_USER_ID)
  val sessionId =
    parameters["sessionId"]
      ?: return ArtifactRoutesResult.Error(ArtifactRoutesErrors.ERR_MISSING_SESSION_ID)
  val artifactName = parameters["artifactName"]
  if (requireArtifactName && artifactName == null) {
    return ArtifactRoutesResult.Error(ArtifactRoutesErrors.ERR_MISSING_ARTIFACT_NAME)
  }
  return ArtifactRoutesResult.Success(ArtifactParams(appName, userId, sessionId, artifactName))
}

private fun ArtifactVersion.toDto() =
  ArtifactVersionDto(
    version = version,
    canonicalUri = canonicalUri,
    customMetadata = customMetadata,
    createTimeEpochSeconds = createTime.epochSeconds + createTime.nanosecondsOfSecond / 1e9,
    mimeType = mimeType,
  )

private suspend fun ApplicationCall.respondDetail(error: ArtifactRoutesError) {
  respond(error.code, mapOf("detail" to error.message))
}

private suspend inline fun <T> ApplicationCall.withMetadataSupport(
  onUnsupported: () -> Nothing,
  block: () -> T,
): T =
  try {
    block()
  } catch (e: UnsupportedOperationException) {
    // Broad catch is intentional because custom services may throw their own message.
    logger.debug("Artifact version metadata unsupported: {}", e.typeName)
    respondDetail(ArtifactRoutesErrors.ERR_VERSION_METADATA_UNSUPPORTED)
    onUnsupported()
  }

/**
 * Runs [save]. If it fails, answers with a fixed error, logs only the exception's type because its
 * message could quote caller data, and calls [onFailed].
 */
private suspend inline fun <T> ApplicationCall.withSaveErrors(
  onFailed: () -> Nothing,
  save: () -> T,
): T =
  try {
    save()
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    // SerializationException is an IllegalArgumentException, but means encoding failed.
    if (e is IllegalArgumentException && e !is SerializationException) {
      logger.debug("Artifact save rejected: {}", e.typeName)
      respondDetail(ArtifactRoutesErrors.ERR_INVALID_ARTIFACT)
    } else {
      logger.warn("Saving an artifact failed: {}", e.typeName)
      respondDetail(ArtifactRoutesErrors.ERR_SAVE_FAILED)
    }
    onFailed()
  }

/** Deeper metadata is rejected, so no later recursive copy or encoding can exhaust the stack. */
private const val MAX_CUSTOM_METADATA_DEPTH = 200

/** A JSON number literal, which has no plus sign, extra leading zero, whitespace or suffix. */
private val JSON_NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

/**
 * Returns [element] as the plain value an [ArtifactService] stores. Throws
 * [IllegalArgumentException], naming no value, for nesting deeper than [MAX_CUSTOM_METADATA_DEPTH],
 * a non-finite number, or an unquoted literal other than `true`, `false` or a JSON number.
 */
@OptIn(FrameworkInternalApi::class)
private fun customMetadataValue(element: JsonElement, depth: Int = 1): Any? =
  when (element) {
    // jsonElementToAny would read a map shaped like the state removal marker as State.REMOVED.
    is JsonObject -> {
      require(depth <= MAX_CUSTOM_METADATA_DEPTH) { "Custom metadata nests too deeply." }
      element.mapValues { customMetadataValue(it.value, depth + 1) }
    }
    is JsonArray -> {
      require(depth <= MAX_CUSTOM_METADATA_DEPTH) { "Custom metadata nests too deeply." }
      element.map { customMetadataValue(it, depth + 1) }
    }
    is JsonPrimitive -> {
      require(
        element is JsonNull ||
          element.isString ||
          element.content.toBooleanStrictOrNull() != null ||
          (JSON_NUMBER.matches(element.content) && element.doubleOrNull?.isFinite() == true)
      ) {
        "Custom metadata holds a non-finite number or an unquoted literal."
      }
      jsonElementToAny(element)
    }
  }

/**
 * Saves [request]'s artifact and answers with the saved version's metadata. A request with no
 * custom metadata takes the three-argument save, so a wrapper that overrides only that one sees it.
 */
private suspend fun ApplicationCall.saveAndRespondVersion(
  artifactService: ArtifactService,
  sessionKey: SessionKey,
  request: SaveArtifactRequest,
) {
  val customMetadata = request.customMetadata
  val version =
    withSaveErrors(
      onFailed = {
        return
      }
    ) {
      if (customMetadata.isNullOrEmpty()) {
        artifactService.saveArtifact(sessionKey, request.filename, request.artifact)
      } else {
        artifactService.saveArtifact(
          sessionKey,
          request.filename,
          request.artifact,
          customMetadata.mapValues { customMetadataValue(it.value) },
        )
      }
    }
  val artifactVersion =
    withMetadataSupport(
      onUnsupported = {
        return
      }
    ) {
      try {
        artifactService.getArtifactVersion(sessionKey, request.filename, version)
      } catch (e: CancellationException) {
        throw e
      } catch (e: UnsupportedOperationException) {
        throw e
      } catch (e: Exception) {
        logger.warn("Reading a saved artifact's metadata failed: {}", e.typeName)
        null
      }
    } ?: return respondDetail(ArtifactRoutesErrors.ERR_ARTIFACT_METADATA_UNAVAILABLE)
  respond(artifactVersion.toDto())
}

internal fun Route.artifactRoutes(artifactService: ArtifactService) {

  route("/apps/{appName}/users/{userId}/sessions/{sessionId}/artifacts") {
    get {
      val result = extractArtifactParams(call.parameters)
      val params =
        when (result) {
          is ArtifactRoutesResult.Success -> result.params
          is ArtifactRoutesResult.Error -> {
            return@get call.respond(result.error.code, result.error.message)
          }
        }
      val appName = params.appName
      val userId = params.userId
      val sessionId = params.sessionId

      call.respond(artifactService.listArtifactKeys(SessionKey(appName, userId, sessionId)))
    }

    post {
      val result = extractArtifactParams(call.parameters)
      val params =
        when (result) {
          is ArtifactRoutesResult.Success -> result.params
          is ArtifactRoutesResult.Error -> {
            return@post call.respond(result.error.code, result.error.message)
          }
        }
      val sessionKey = SessionKey(params.appName, params.userId, params.sessionId)

      // Both keys select the request shape, so a bare part with one stray key still saves.
      val json = call.receiveRequiredJson()
      if (json is JsonObject && "filename" in json && "artifact" in json) {
        val request = call.decodeBodyOrRespond<SaveArtifactRequest>(json) ?: return@post
        return@post call.saveAndRespondVersion(artifactService, sessionKey, request)
      }
      val part = call.decodeBodyOrRespond<Part>(json) ?: return@post
      val artifactName =
        part.fileData?.displayName
          ?: part.inlineData?.displayName
          ?: part.fileData?.fileUri?.substringAfterLast('/')
      if (artifactName == null) {
        // The part decoded, but doesn't pass the validation, hence 422 instead of 400.
        call.respond(HttpStatusCode.UnprocessableEntity, "Artifact name not found in part")
        return@post
      }

      val savedPart =
        call.withSaveErrors(
          onFailed = {
            return@post
          }
        ) {
          artifactService.saveAndReloadArtifact(sessionKey, artifactName, part)
        }
      call.respond(HttpStatusCode.OK, savedPart)
    }

    route("/{artifactName}") {
      get {
        val result = extractArtifactParams(call.parameters, requireArtifactName = true)
        val params =
          when (result) {
            is ArtifactRoutesResult.Success -> result.params
            is ArtifactRoutesResult.Error -> {
              return@get call.respond(result.error.code, result.error.message)
            }
          }
        val appName = params.appName
        val userId = params.userId
        val sessionId = params.sessionId
        val artifactName = params.artifactName ?: return@get

        val part =
          artifactService.loadArtifact(SessionKey(appName, userId, sessionId), artifactName)
            ?: return@get call.respond(
              ArtifactRoutesErrors.ERR_ARTIFACT_NOT_FOUND.code,
              ArtifactRoutesErrors.ERR_ARTIFACT_NOT_FOUND.message,
            )
        call.respond(part)
      }

      delete {
        val result = extractArtifactParams(call.parameters, requireArtifactName = true)
        val params =
          when (result) {
            is ArtifactRoutesResult.Success -> result.params
            is ArtifactRoutesResult.Error -> {
              return@delete call.respond(result.error.code, result.error.message)
            }
          }
        val appName = params.appName
        val userId = params.userId
        val sessionId = params.sessionId
        val artifactName = params.artifactName ?: return@delete

        artifactService.deleteArtifact(SessionKey(appName, userId, sessionId), artifactName)
        call.respond(HttpStatusCode.NoContent)
      }

      // Lists an artifact's saved versions and serves one by number, or the newest for `latest`,
      // as content or as version metadata.
      route("/versions") {
        get {
          val result = extractArtifactParams(call.parameters, requireArtifactName = true)
          val params =
            when (result) {
              is ArtifactRoutesResult.Success -> result.params
              is ArtifactRoutesResult.Error -> {
                return@get call.respond(result.error.code, result.error.message)
              }
            }
          val artifactName = params.artifactName ?: return@get

          // An artifact nobody saved has no versions, so the answer is an empty list, not a 404.
          call.respond(
            artifactService.listVersions(
              SessionKey(params.appName, params.userId, params.sessionId),
              artifactName,
            )
          )
        }

        get("/{versionId}") {
          val result = extractArtifactParams(call.parameters, requireArtifactName = true)
          val params =
            when (result) {
              is ArtifactRoutesResult.Success -> result.params
              is ArtifactRoutesResult.Error -> {
                return@get call.respond(result.error.code, result.error.message)
              }
            }
          val artifactName = params.artifactName ?: return@get
          val versionId = call.parameters["versionId"] ?: return@get
          val version =
            parseVersionId(versionId) {
              return@get call.respond(
                ArtifactRoutesErrors.ERR_INVALID_VERSION_ID.code,
                mapOf("detail" to ArtifactRoutesErrors.ERR_INVALID_VERSION_ID.message),
              )
            }

          val part =
            artifactService.loadArtifact(
              SessionKey(params.appName, params.userId, params.sessionId),
              artifactName,
              version,
            )
              ?: return@get call.respond(
                ArtifactRoutesErrors.ERR_ARTIFACT_NOT_FOUND.code,
                mapOf("detail" to ArtifactRoutesErrors.ERR_ARTIFACT_NOT_FOUND.message),
              )
          call.respond(part)
        }

        get("/metadata") {
          val result = extractArtifactParams(call.parameters, requireArtifactName = true)
          val params =
            when (result) {
              is ArtifactRoutesResult.Success -> result.params
              is ArtifactRoutesResult.Error -> {
                return@get call.respondDetail(result.error)
              }
            }
          val artifactName = params.artifactName ?: return@get

          val versions =
            call.withMetadataSupport(
              onUnsupported = {
                return@get
              }
            ) {
              artifactService.listArtifactVersions(
                SessionKey(params.appName, params.userId, params.sessionId),
                artifactName,
              )
            }
          call.respond(versions.map { it.toDto() })
        }

        get("/{versionId}/metadata") {
          val result = extractArtifactParams(call.parameters, requireArtifactName = true)
          val params =
            when (result) {
              is ArtifactRoutesResult.Success -> result.params
              is ArtifactRoutesResult.Error -> {
                return@get call.respondDetail(result.error)
              }
            }
          val artifactName = params.artifactName ?: return@get
          val versionId = call.parameters["versionId"] ?: return@get
          val version =
            parseVersionId(versionId) {
              return@get call.respondDetail(ArtifactRoutesErrors.ERR_INVALID_VERSION_ID)
            }

          val artifactVersion =
            call.withMetadataSupport(
              onUnsupported = {
                return@get
              }
            ) {
              artifactService.getArtifactVersion(
                SessionKey(params.appName, params.userId, params.sessionId),
                artifactName,
                version,
              )
            }
          if (artifactVersion == null) {
            return@get call.respondDetail(ArtifactRoutesErrors.ERR_ARTIFACT_VERSION_NOT_FOUND)
          }
          call.respond(artifactVersion.toDto())
        }
      }
    }
  }
}
