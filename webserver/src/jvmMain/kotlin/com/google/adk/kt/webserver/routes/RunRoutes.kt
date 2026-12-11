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
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionNotFoundException
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.webserver.loaders.ServedApps
import com.google.adk.kt.webserver.models.AgentRunRequest
import com.google.adk.kt.webserver.models.SseError
import com.google.adk.kt.webserver.routes.SessionRoutesErrors.ERR_SESSION_NOT_FOUND
import com.google.adk.kt.webserver.routes.SessionRoutesErrors.ERR_SESSION_NOT_LOADED
import com.google.adk.kt.webserver.routes.SessionRoutesErrors.ERR_SHARED_STATE_DELTA
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.pluginOrNull
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.writeStringUtf8
import java.lang.invoke.MethodHandles
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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
      // The runner reads the session and refuses a missing one, which a delete can't race.
      val runner =
        servedApps.runnerOrNull(
          request.appName,
          ReadFailureWrappingSessionService(sessionService),
          artifactService,
          plugins,
          autoCreateSession = request.sessionId == null,
        ) ?: return@post call.respond(HttpStatusCode.NotFound, "Agent not found")
      // Only a delta with a shared key needs the session's state, so only that one reads it here.
      val stored =
        if (request.stateDelta.writesSharedState()) {
          when (val read = readSessionState(sessionService, request)) {
            is SessionStateRead.Read -> read.state
            is SessionStateRead.Failed ->
              return@post call.respond(read.error.code, read.error.message)
          }
        } else {
          emptyMap()
        }
      // Drop unchanged shared-key echoes; refuse any other shared-state write before the run.
      val stateDelta = request.stateDelta?.withoutEchoedSharedKeys(stored)
      if (stateDelta.writesSharedState()) {
        return@post call.respond(ERR_SHARED_STATE_DELTA.code, ERR_SHARED_STATE_DELTA.message)
      }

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
              stateDelta,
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

  route("/run_sse") {
    // Cancel waiting runs if the client closes before the first event leaves. Skip when the
    // embedder already installed HttpRequestLifecycle app-wide, which Ktor rejects on a route.
    if (application.pluginOrNull(HttpRequestLifecycle) == null) {
      install(HttpRequestLifecycle) { cancelCallOnClose = true }
    }
    post {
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
      val stored =
        when (val read = readSessionState(sessionService, request)) {
          is SessionStateRead.Read -> read.state
          is SessionStateRead.Failed ->
            return@post call.respond(read.error.code, read.error.message)
        }
      // Drop unchanged shared-key echoes; refuse any other shared-state write before the run.
      val stateDelta = request.stateDelta?.withoutEchoedSharedKeys(stored)
      if (stateDelta.writesSharedState()) {
        return@post call.respond(ERR_SHARED_STATE_DELTA.code, ERR_SHARED_STATE_DELTA.message)
      }

      val runConfig =
        RunConfig(streamingMode = if (request.streaming) StreamingMode.SSE else StreamingMode.NONE)

      val sessionId = request.sessionId ?: UUID.randomUUID().toString()

      // Wait for the first frame before opening respondBytesWriter so Netty's response write
      // timeout (10 s by default) does not expire on an unflushed header while the run produces it.
      // LF frames like ADK Python (Ktor's SSE writes CRLF), via non-blocking respondBytesWriter.
      val sseFrames =
        runner
          .runAsync(
            request.userId,
            sessionId,
            request.invocationId,
            request.newMessage,
            stateDelta,
            runConfig,
          )
          // An event that cannot be encoded is reported rather than ending the stream in silence.
          .map { event -> "data: ${adkJson.encodeToString(event)}\n\n" }
          // Upstream only, so a failed send is not reported as a failed run.
          .catch { failure ->
            // Reported in the stream so /run_sse callers always receive run failures as SSE.
            val error =
              if (failure is SessionReadFailure) {
                logger.warn("Loading the session for a run failed: {}", failure.cause.typeName)
                SseError(ERR_SESSION_NOT_LOADED.message)
              } else {
                val type = failure.typeName
                // Type only: the message can carry caller or model content, which a log must not.
                logger.warn("SSE run failed: {}", type)
                SseError("$type: ${failure.message.orEmpty()}")
              }
            emit("data: ${adkJson.encodeToString(error)}\n\n")
          }

      val frames = Channel<String>(Channel.RENDEZVOUS)
      @Suppress("GlobalCoroutineDispatchers") // A blocking tool must not hold the call thread.
      val producer =
        call.launch(currentCoroutineContext().minusKey(Job) + Dispatchers.IO) {
          try {
            sseFrames.collect { frame -> frames.send(frame) }
            // Explicit cause: no-arg close() fails to link against kotlinx-coroutines < 1.11.
            val unused = frames.close(cause = null)
          } catch (e: CancellationException) {
            val unused = frames.close(cause = e)
            throw e
          } catch (e: Throwable) {
            val unused = frames.close(cause = e)
          }
        }

      var writerStarted = false
      try {
        val first = frames.receiveCatching()
        // Rethrow cancellations or errors that escaped .catch instead of answering 200 empty.
        first.exceptionOrNull()?.let { throw it }
        val firstFrame = first.getOrNull()

        if (firstFrame == null) {
          call.respondBytesWriter(contentType = ContentType.Text.EventStream) {}
          return@post
        }

        // Engines like TestApplicationEngine run the writer block asynchronously after
        // respondBytesWriter returns, so transfer cleanup ownership to the writer block.
        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
          try {
            writeStringUtf8(firstFrame)
            flush()
            for (frame in frames) {
              writeStringUtf8(frame)
              flush()
            }
          } finally {
            // Explicit cause: no-arg cancel() fails to link against kotlinx-coroutines < 1.11.
            producer.cancel(cause = null)
          }
        }
        writerStarted = true
      } finally {
        if (!writerStarted) {
          // Explicit cause: no-arg cancel() fails to link against kotlinx-coroutines < 1.11.
          producer.cancel(cause = null)
        }
      }
    }
  }
}

/** What reading a run's session found: its state, or the error to answer instead. */
private sealed interface SessionStateRead {
  data class Read(val state: Map<String, Any>) : SessionStateRead

  data class Failed(val error: SessionRoutesError) : SessionStateRead
}

/**
 * Reads [request]'s session without its events: [SessionStateRead.Failed] when it is missing or
 * failed to load, else its state, which is empty when the request names no session and runs in a
 * new one.
 */
private suspend fun readSessionState(
  sessionService: SessionService,
  request: AgentRunRequest,
): SessionStateRead {
  val sessionId = request.sessionId ?: return SessionStateRead.Read(emptyMap())
  val key = SessionKey(request.appName, request.userId, sessionId)
  val session =
    try {
      sessionService.getSession(key, GetSessionConfig(numRecentEvents = 0))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      logger.warn("Loading the session for a run failed: {}", e.typeName)
      return SessionStateRead.Failed(ERR_SESSION_NOT_LOADED)
    }
  return if (session == null) SessionStateRead.Failed(ERR_SESSION_NOT_FOUND)
  else SessionStateRead.Read(session.state)
}
