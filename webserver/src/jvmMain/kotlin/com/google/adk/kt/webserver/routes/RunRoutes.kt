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

import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.auth.CredentialRedaction
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionNotFoundException
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.webserver.loaders.ServedApps
import com.google.adk.kt.webserver.models.AgentRunRequest
import com.google.adk.kt.webserver.models.SseError
import com.google.adk.kt.webserver.routes.SessionRoutesErrors.ERR_SESSION_NOT_FOUND
import com.google.adk.kt.webserver.routes.SessionRoutesErrors.ERR_SESSION_NOT_LOADED
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.writeStringUtf8
import java.lang.invoke.MethodHandles
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass())

@OptIn(FrameworkInternalApi::class)
internal fun Route.runRoutes(
  servedApps: ServedApps,
  sessionService: SessionService,
  artifactService: ArtifactService,
  plugins: List<Plugin> = emptyList(),
) {
  route("/run") {
    post {
      val request = call.receiveRequiredBodyOrRespond<AgentRunRequest>() ?: return@post
      // The runner reads the session once and refuses a missing one, which a delete can't race.
      val runner =
        servedApps.runnerOrNull(
          request.appName,
          ReadFailureWrappingSessionService(sessionService),
          artifactService,
          plugins,
          autoCreateSession = request.sessionId == null,
        ) ?: return@post call.respond(HttpStatusCode.NotFound, "Agent not found")

      // The /run endpoint always returns the full event list; SSE is handled by /run_sse.
      val runConfig = RunConfig(streamingMode = StreamingMode.NONE)

      val sessionId = request.sessionId ?: UUID.randomUUID().toString()

      try {
        @Suppress("GlobalCoroutineDispatchers") // A blocking tool must not hold the call thread.
        val events =
          runner
            .runAsync(
              request.userId,
              sessionId,
              request.invocationId,
              request.newMessage,
              request.stateDelta,
              runConfig,
            )
            .flowOn(Dispatchers.IO)
            .toList()
        call.respond(events)
      } catch (e: SessionNotFoundException) {
        call.respond(ERR_SESSION_NOT_FOUND.code, ERR_SESSION_NOT_FOUND.message)
      } catch (e: SessionReadFailure) {
        logger.warn("Loading the session for a run failed: {}", e.cause.typeName)
        call.respond(ERR_SESSION_NOT_LOADED.code, ERR_SESSION_NOT_LOADED.message)
      }
    }
  }

  post("/run_sse") {
    val request = call.receiveRequiredBodyOrRespond<AgentRunRequest>() ?: return@post
    // A new id names no session yet; any other must name one, which the runner checks again.
    val runner =
      servedApps.runnerOrNull(
        request.appName,
        ReadFailureWrappingSessionService(sessionService),
        artifactService,
        plugins,
        autoCreateSession = request.sessionId == null,
      ) ?: return@post call.respond(HttpStatusCode.NotFound, "Agent not found")
    // Checked before the stream opens, since the status line leaves with the first byte.
    sessionError(sessionService, request)?.let { error ->
      return@post call.respond(error.code, error.message)
    }

    val runConfig =
      RunConfig(streamingMode = if (request.streaming) StreamingMode.SSE else StreamingMode.NONE)

    val sessionId = request.sessionId ?: UUID.randomUUID().toString()

    // LF frames like ADK Python (Ktor's SSE writes CRLF), via non-blocking respondBytesWriter.
    call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
      // No flowOn here, unlike /run: Ktor runs response writers on Dispatchers.IO.
      runner
        .runAsync(
          request.userId,
          sessionId,
          request.invocationId,
          request.newMessage,
          request.stateDelta,
          runConfig,
        )
        // An event that cannot be encoded is reported rather than ending the stream in silence.
        .map { event -> CredentialRedaction.encodeForOutput(event) }
        // Upstream only, so a failed write below is not reported as a failed run.
        .catch { failure ->
          // The status line left with the headers, so the caller hears about this in the stream.
          val error =
            if (failure is SessionReadFailure) {
              logger.warn("Loading the session for a run failed: {}", failure.cause.typeName)
              SseError(ERR_SESSION_NOT_LOADED.message)
            } else {
              val type = failure.typeName
              // Type only: the message can carry caller or model content, which a log must not.
              logger.warn("Run failed after the stream opened: {}", type)
              SseError("$type: ${failure.message.orEmpty()}")
            }
          writeStringUtf8("data: ${CredentialRedaction.encodeForOutput(error)}\n\n")
          flush()
        }
        .collect { data ->
          writeStringUtf8("data: $data\n\n")
          flush()
        }
    }
  }
}

/**
 * The error to answer before [request]'s stream opens: its session is missing or failed to load.
 * Null when the request can run: its session exists, or it names none and runs in a new one.
 */
private suspend fun sessionError(
  sessionService: SessionService,
  request: AgentRunRequest,
): SessionRoutesError? {
  val sessionId = request.sessionId ?: return null
  val key = SessionKey(request.appName, request.userId, sessionId)
  val session =
    try {
      sessionService.getSession(key, GetSessionConfig(numRecentEvents = 0))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      logger.warn("Loading the session for a run failed: {}", e.typeName)
      return ERR_SESSION_NOT_LOADED
    }
  return if (session == null) ERR_SESSION_NOT_FOUND else null
}
