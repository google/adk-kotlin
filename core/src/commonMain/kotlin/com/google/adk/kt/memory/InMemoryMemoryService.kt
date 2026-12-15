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

package com.google.adk.kt.memory

import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.types.Content
import kotlin.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val UNKNOWN_SESSION_ID = "__unknown_session_id__"

/**
 * An in-memory memory service for prototyping purposes only.
 *
 * Returns up to ten memories sharing the most distinct words with the query. Thought parts are
 * excluded from matching and from the returned content.
 */
class InMemoryMemoryService : MemoryService {

  private val mutex = Mutex()
  private val sessionEvents = mutableMapOf<UserKey, MutableMap<String, List<Event>>>()
  private val memories = mutableMapOf<UserKey, List<MemoryEntry>>()

  override suspend fun addSessionToMemory(session: Session) = mutex.withLock {
    val key = UserKey(session.key.appName, session.key.userId)
    val userSessions = sessionEvents.getOrPut(key) { mutableMapOf() }

    val nonEmptyEvents =
      session.events.filter { event ->
        event.content?.parts?.any { part -> !part.text.isNullOrEmpty() } ?: false
      }

    userSessions[session.key.id!!] = nonEmptyEvents
  }

  override suspend fun addEventsToMemory(
    appName: String,
    userId: String,
    events: List<Event>,
    sessionId: String?,
    customMetadata: Map<String, Any?>?,
  ) = mutex.withLock {
    val key = UserKey(appName, userId)
    val userSessions = sessionEvents.getOrPut(key) { mutableMapOf() }
    val scopedSessionId = sessionId ?: UNKNOWN_SESSION_ID

    val eventsToAdd = events.filter { event ->
      event.content?.parts?.any { part -> !part.text.isNullOrEmpty() } ?: false
    }

    val existingEvents = userSessions[scopedSessionId]?.toMutableList() ?: mutableListOf()
    val existingIds = existingEvents.map { it.id }.toMutableSet()

    for (event in eventsToAdd) {
      if (event.id !in existingIds) {
        existingEvents.add(event)
        existingIds.add(event.id)
      }
    }

    userSessions[scopedSessionId] = existingEvents
  }

  override suspend fun addMemory(
    appName: String,
    userId: String,
    memories: List<MemoryEntry>,
    customMetadata: Map<String, Any?>?,
  ) = mutex.withLock {
    val key = UserKey(appName, userId)
    val currentMemories = this.memories[key] ?: emptyList()
    this.memories[key] = currentMemories + memories
  }

  override suspend fun searchMemory(
    appName: String,
    userId: String,
    query: String,
  ): SearchMemoryResponse = mutex.withLock {
    val key = UserKey(appName, userId)
    val userSessions = sessionEvents[key] ?: emptyMap()
    val explicitMemoriesList = this.memories[key] ?: emptyList()

    val wordsInQuery = words(query).toSet()
    if (wordsInQuery.isEmpty()) return@withLock SearchMemoryResponse(memories = emptyList())

    val matches = mutableListOf<Pair<Int, MemoryEntry>>()

    fun addMatch(content: Content, entry: (Content) -> MemoryEntry) {
      val visibleWords =
        content.parts
          .asSequence()
          .filterNot { it.thought == true }
          .mapNotNull { it.text }
          .flatMap(::words)
          .toSet()
      val score = wordsInQuery.count { it in visibleWords }
      if (score > 0) {
        val visibleParts = content.parts.filterNot { it.thought == true }
        matches.add(score to entry(content.copy(parts = visibleParts)))
      }
    }

    for (event in userSessions.values.asSequence().flatten()) {
      addMatch(event.content ?: continue) { visible ->
        MemoryEntry(
          content = visible,
          author = event.author,
          timestamp = formatTimestamp(event.timestamp),
        )
      }
    }

    for (memory in explicitMemoriesList) {
      addMatch(memory.content) { visible -> memory.copy(content = visible) }
    }

    matches.sortByDescending { it.first }
    SearchMemoryResponse(memories = matches.take(MAX_SEARCH_RESULTS).map { it.second })
  }

  private fun words(text: String): Sequence<String> =
    WORD_PATTERN.findAll(text).map { it.value.lowercase() }

  private fun formatTimestamp(timestamp: Long): String =
    Instant.fromEpochMilliseconds(timestamp).toString()

  private data class UserKey(val appName: String, val userId: String)

  companion object {
    private const val MAX_SEARCH_RESULTS = 10
    private val WORD_PATTERN = Regex("[A-Za-z]+")
  }
}
