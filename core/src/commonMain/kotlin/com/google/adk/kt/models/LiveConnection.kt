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

package com.google.adk.kt.models

import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Tool
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex

/**
 * An open bidirectional (live) connection to a model, obtained from [Model.connect].
 *
 * A connection outlives a single turn: opened once, carrying many turns, closed when the
 * conversation ends.
 *
 * Send methods are called by one writer at a time, but [closeSession] must be safe to call while a
 * send is in flight.
 */
interface LiveConnection : AutoCloseable {
  /**
   * Seeds the session with prior conversation; [Model.connect] does not call it, so the caller
   * invokes it at most once, right after connecting and before any other send. The model responds
   * only if the last content is from the user, and otherwise waits for new input.
   *
   * Implementations must drop audio parts: they have already been transcribed, and replaying them
   * corrupts the session rather than failing outright.
   */
  suspend fun sendHistory(history: List<Content>)

  /**
   * Sends user content: its function responses answer the model's calls, and its other parts, if
   * any, are one turn, which completes unless [partial] is true.
   *
   * Implementations reject [content] that breaks [ContentInput]'s rules with
   * [IllegalArgumentException]. An implementation may send the function responses and the other
   * parts as separate messages, in either order, so a retry after a failure between them can send
   * the first message again.
   */
  suspend fun sendContent(content: Content, partial: Boolean = false)

  /**
   * Sends realtime input: a chunk of media, or a signal marking the edge of user activity.
   *
   * The model need not respond to each one; with automatic activity detection enabled it decides
   * for itself when a turn has ended.
   */
  suspend fun sendRealtime(input: RealtimeInput)

  /**
   * Replaces the session's system instruction or tools for the rest of this connection: a null
   * [systemInstruction] keeps the current one while one with no parts removes it, and null [tools]
   * keep the current tools while an empty list removes them. Gemini connections throw
   * [UnsupportedOperationException] when [LlmCapabilities.liveContextUpdates] is false, the default
   * implementation always does, and otherwise implementations reject an update that sets neither
   * with [IllegalArgumentException]. An update can invalidate the model's prefix cache, and a model
   * that does not accept one can end the session, which [receive] reports.
   */
  suspend fun sendContextUpdate(systemInstruction: Content? = null, tools: List<Tool>? = null) {
    throw UnsupportedOperationException(CONTEXT_UPDATES_UNSUPPORTED_MESSAGE)
  }

  /**
   * The model's responses for the current turn, completing when the turn ends; collect it again for
   * the next turn. A collection that completes with no response means the connection has ended.
   * Unlike [Model.generateContent], where each collection makes its own request, every collection
   * here reads the same open connection, so only one is allowed at a time: implementations reject a
   * concurrent one with [IllegalStateException].
   */
  fun receive(): Flow<LlmResponse>

  /**
   * Completes when the session ends or the server announces that it will end the session (a
   * go-away), without consuming any response from [receive]; returns the same job on every read, or
   * null (the default) if the connection cannot tell. [PrewarmingLiveModel] waits on this job to
   * drop ended spares, and keeps a spare whose connection provides none until the spare is taken or
   * reaches its maximum age. Callers should only observe this job, since canceling it would look
   * like a server end to every observer.
   */
  val serverEnding: Job?
    get() = null

  /**
   * Closes the connection; collectors of [receive] complete normally.
   *
   * Calling it again is safe and does nothing.
   */
  suspend fun closeSession()

  /**
   * Blocking [AutoCloseable] bridge to [closeSession], for callers outside a coroutine.
   *
   * Coroutine code must call [closeSession] instead, typically in a `finally`, and nothing should
   * call this from a main thread, because it blocks until the graceful close finishes. Unlike the
   * GenAI SDK's `LiveSession.close()`, which cancels the socket abruptly, this closes gracefully.
   */
  override fun close() = runBlocking { closeSession() }
}

internal const val CONCURRENT_COLLECTION_MESSAGE =
  "LiveConnection.receive() allows one collector at a time, because the underlying transport is " +
    "a single channel of frames: a second concurrent collector would take an arbitrary " +
    "subset of them from the first."

internal const val CONTEXT_UPDATES_UNSUPPORTED_MESSAGE =
  "This live connection does not support context updates."

/**
 * Base for [LiveConnection] implementations that enforces the single-collector contract of
 * [LiveConnection.receive].
 *
 * Holds the guard per connection instance because a [Flow] operator inside `receive()` would
 * allocate a fresh guard per call.
 */
internal abstract class SingleCollectorLiveConnection : LiveConnection {
  private val collecting = Mutex()

  /** The responses to expose, collected at most once at a time by [receive]. */
  protected abstract fun responses(): Flow<LlmResponse>

  final override fun receive(): Flow<LlmResponse> =
    singleCollectorFlow(collecting, CONCURRENT_COLLECTION_MESSAGE) { responses() }
}

/**
 * Wraps [source] so only one collection runs at a time; collecting while another is active throws
 * [IllegalStateException] with [message], and collecting again after one ends is allowed.
 *
 * [guard] belongs to the caller because it must outlive any one returned flow: a caller handing out
 * a fresh flow per call would otherwise get a fresh guard with it and protect nothing.
 *
 * [source] is a lambda so that each collection builds its own upstream rather than sharing one.
 */
internal fun <T> singleCollectorFlow(
  guard: Mutex,
  message: String,
  source: () -> Flow<T>,
): Flow<T> = flow {
  check(guard.tryLock()) { message }
  try {
    emitAll(source())
  } finally {
    guard.unlock()
  }
}

/**
 * Returns this response with model output, errors, and turn signals removed, leaving only the
 * user's speech. Keeps a bare interruption because it carries no model output and lets the client
 * stop playback.
 */
internal fun LlmResponse.withoutModelOutput(): LlmResponse =
  copy(
    content = content?.takeIf { it.role == Role.USER },
    errorCode = null,
    errorMessage = null,
    outputTranscription = null,
    usageMetadata = null,
    finishReason = null,
    groundingMetadata = null,
    citationMetadata = null,
    interrupted = interrupted && content == null && groundingMetadata == null,
    turnComplete = null,
    turnCompleteReason = null,
  )
