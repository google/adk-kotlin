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
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.State
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

class InMemoryMemoryServiceTest {

  private val memoryService = InMemoryMemoryService()

  @Test
  fun addSessionToMemory_addsSession() = runTest {
    val session = createSession("app-1", "user-1", "session-1", "Hello world")
    memoryService.addSessionToMemory(session)

    val response = memoryService.searchMemory("app-1", "user-1", "hello")
    assertEquals(1, response.memories.size)
    val memory = response.memories[0]
    assertEquals("Hello world", memory.content.parts[0].text)
  }

  @Test
  fun searchMemory_returnsMatchingMemories() = runTest {
    val session1 = createSession("app-1", "user-1", "session-1", "Hello world")
    val session2 = createSession("app-1", "user-1", "session-2", "Goodbye world")
    val session3 = createSession("app-1", "user-1", "session-3", "Test session")
    memoryService.addSessionToMemory(session1)
    memoryService.addSessionToMemory(session2)
    memoryService.addSessionToMemory(session3)

    val response = memoryService.searchMemory("app-1", "user-1", "hello")
    assertEquals(1, response.memories.size)
    assertEquals("Hello world", response.memories[0].content.parts[0].text)
  }

  @Test
  fun searchMemory_returnsMultipleMatchingMemories() = runTest {
    val session1 = createSession("app-1", "user-1", "session-1", "Hello world")
    val session2 = createSession("app-1", "user-1", "session-2", "Goodbye world")
    val session3 = createSession("app-1", "user-1", "session-3", "Test session")
    memoryService.addSessionToMemory(session1)
    memoryService.addSessionToMemory(session2)
    memoryService.addSessionToMemory(session3)

    val response = memoryService.searchMemory("app-1", "user-1", "world")
    assertEquals(2, response.memories.size)
  }

  @Test
  fun searchMemory_returnsTenBestMatchesAcrossEventsAndExplicitMemories() = runTest {
    val weaker = (1..10).map { "coffee coffee coffee $it" }
    val events = weaker.mapIndexed { index, text -> createEvent("event-$index", text) }
    memoryService.addEventsToMemory("app-1", "user-1", events)
    val best = "Coffee order"
    memoryService.addMemory(
      "app-1",
      "user-1",
      listOf(MemoryEntry(content = Content.fromText(Role.USER, best))),
    )

    val results = memoryService.searchMemory("app-1", "user-1", "coffee order").memories

    // The rest tie and share a timestamp, so they keep the order they were added in.
    assertEquals(listOf(best) + weaker.take(9), results.map { it.content.text() })
  }

  @Test
  fun searchMemory_equallyGoodMatches_keepsTheNewest(): Unit = runBlocking {
    for (day in 1..12) {
      memoryService.addEventsToMemory(
        "app-1",
        "user-1",
        listOf(createEvent("day-$day", "Blood pressure on day $day.", timestamp = day.toLong())),
        sessionId = "session-day-$day",
      )
    }

    val results =
      memoryService.searchMemory("app-1", "user-1", "What is my latest blood pressure?").memories

    assertEquals(
      (12 downTo 3).map { "Blood pressure on day $it." },
      results.map { it.content.text() },
    )
  }

  @Test
  fun searchMemory_equallyGoodMatches_rankByEventTimeNotIngestionOrder(): Unit = runBlocking {
    for ((day, timestamp) in listOf(2 to 2000L, 1 to 1000L, 3 to 3000L)) {
      memoryService.addEventsToMemory(
        "app-1",
        "user-1",
        listOf(createEvent("day-$day", "The address from day $day.", timestamp)),
        sessionId = "session-day-$day",
      )
    }

    val results = memoryService.searchMemory("app-1", "user-1", "address").memories

    assertEquals(
      listOf("The address from day 3.", "The address from day 2.", "The address from day 1."),
      results.map { it.content.text() },
    )
  }

  @Test
  fun searchMemory_betterMatch_ranksAboveANewerOne(): Unit = runBlocking {
    memoryService.addEventsToMemory(
      "app-1",
      "user-1",
      listOf(
        createEvent("new", "The deploy is done.", timestamp = 2000L),
        createEvent("old", "The deploy key is rotated.", timestamp = 1000L),
      ),
    )

    val results = memoryService.searchMemory("app-1", "user-1", "deploy key").memories

    assertEquals(
      listOf("The deploy key is rotated.", "The deploy is done."),
      results.map { it.content.text() },
    )
  }

  @Test
  fun searchMemory_equallyGoodExplicitMemories_rankByTheirTimestamp(): Unit = runBlocking {
    memoryService.addEventsToMemory(
      "app-1",
      "user-1",
      listOf(createEvent("event", "Parking spot from an event.", timestamp = 2000L)),
    )
    memoryService.addMemory(
      "app-1",
      "user-1",
      listOf(
        MemoryEntry(
          content = Content.fromText(Role.USER, "Parking spot with an invalid timestamp."),
          timestamp = "not a timestamp",
        ),
        MemoryEntry(content = Content.fromText(Role.USER, "Parking spot without a timestamp.")),
        MemoryEntry(
          content = Content.fromText(Role.USER, "Parking spot from a newer memory."),
          timestamp = Instant.fromEpochMilliseconds(3000L).toString(),
        ),
      ),
    )

    val results = memoryService.searchMemory("app-1", "user-1", "parking").memories

    assertEquals(
      listOf(
        "Parking spot from a newer memory.",
        "Parking spot from an event.",
        "Parking spot with an invalid timestamp.",
        "Parking spot without a timestamp.",
      ),
      results.map { it.content.text() },
    )
  }

  @Test
  fun searchMemory_neitherMatchesNorReturnsThoughtParts() = runTest {
    val thought = Part(text = "draft", thought = true)
    val answer = Part(text = "receipt", thought = false)
    val attachment = Part(fileData = FileData(fileUri = "gs://example/receipt"))
    val content = Content(role = Role.MODEL, parts = listOf(thought, answer, attachment))
    val event = Event(author = "agent", content = content)
    memoryService.addEventsToMemory("app-1", "user-1", listOf(event))
    val memory = MemoryEntry(content = content, id = "receipt", customMetadata = mapOf("page" to 1))
    memoryService.addMemory("app-1", "user-1", listOf(memory))

    assertTrue(memoryService.searchMemory("app-1", "user-1", "draft").memories.isEmpty())
    val results = memoryService.searchMemory("app-1", "user-1", "receipt").memories

    val visible = content.copy(parts = listOf(answer, attachment))
    assertEquals(listOf(visible, visible), results.map { it.content })
    assertEquals(memory.copy(content = visible), results.last())
  }

  @Test
  fun searchMemory_doesNotCountThoughtWordsTowardsTheScore() = runTest {
    val thoughtAndAnswer =
      Content(
        role = Role.MODEL,
        parts = listOf(Part(text = "draft", thought = true), Part(text = "receipt")),
      )
    val visibleOnly = Content.fromText(Role.MODEL, "draft receipt")
    memoryService.addEventsToMemory(
      "app-1",
      "user-1",
      listOf(
        Event(id = "thought", author = "agent", content = thoughtAndAnswer),
        Event(id = "visible", author = "agent", content = visibleOnly),
      ),
    )

    val results = memoryService.searchMemory("app-1", "user-1", "draft receipt").memories

    assertEquals(
      listOf("draft receipt", "receipt"),
      results.map { memory -> memory.content.parts.joinToString(" ") { it.text.orEmpty() } },
    )
  }

  @Test
  fun searchMemory_returnsEmptyForEmptyQuery() = runTest {
    memoryService.addSessionToMemory(createSession("app-1", "user-1", "session-1", "Hello world"))

    assertTrue(memoryService.searchMemory("app-1", "user-1", "").memories.isEmpty())
  }

  @Test
  fun searchMemory_returnsEmptyForNonMatchingQuery() = runTest {
    val session = createSession("app-1", "user-1", "session-1", "Hello world")
    memoryService.addSessionToMemory(session)

    val response = memoryService.searchMemory("app-1", "user-1", "foo")
    assertTrue(response.memories.isEmpty())
  }

  @Test
  fun searchMemory_returnsEmptyForUnknownUser() = runTest {
    val session = createSession("app-1", "user-1", "session-1", "Hello world")
    memoryService.addSessionToMemory(session)

    val response = memoryService.searchMemory("app-1", "user-2", "hello")
    assertTrue(response.memories.isEmpty())
  }

  @Test
  fun addEventsToMemory_withExplicitEvents_addsFilteredEvents() = runTest {
    val event = createEvent("event-1a", "The ADK is a great toolkit.")
    val ignoredEvent = Event(id = "event-1b", author = Role.USER)

    memoryService.addEventsToMemory(
      appName = "app-1",
      userId = "user-1",
      sessionId = "session-1",
      events = listOf(event, ignoredEvent),
    )

    val response = memoryService.searchMemory("app-1", "user-1", "toolkit")
    assertEquals(1, response.memories.size)
    assertEquals("The ADK is a great toolkit.", response.memories[0].content.parts[0].text)
  }

  @Test
  fun addEventsToMemory_withoutSessionId_usesDefaultBucket() = runTest {
    val event = createEvent("event-1a", "The ADK is a great toolkit.")

    memoryService.addEventsToMemory(appName = "app-1", userId = "user-1", events = listOf(event))

    val response = memoryService.searchMemory("app-1", "user-1", "toolkit")
    assertEquals(1, response.memories.size)
    assertEquals("The ADK is a great toolkit.", response.memories[0].content.parts[0].text)
  }

  @Test
  fun addEventsToMemory_appendsWithoutReplacing() = runTest {
    val session = createSession("app-1", "user-1", "session-1", "Hello world")
    memoryService.addSessionToMemory(session)

    val newEvent = createEvent("event-1d", "A new fact.")
    memoryService.addEventsToMemory(
      appName = "app-1",
      userId = "user-1",
      sessionId = "session-1",
      events = listOf(newEvent),
    )

    val response = memoryService.searchMemory("app-1", "user-1", "world fact")
    assertEquals(2, response.memories.size)
  }

  @Test
  fun addEventsToMemory_deduplicatesEventIds() = runTest {
    val session = createSession("app-1", "user-1", "session-1", "Hello world")
    val sessionEvent = session.events[0]
    memoryService.addSessionToMemory(session)

    val duplicateEvent = createEvent(sessionEvent.id, "Updated duplicate text.")
    memoryService.addEventsToMemory(
      appName = "app-1",
      userId = "user-1",
      sessionId = "session-1",
      events = listOf(duplicateEvent),
    )

    val responseUpdated = memoryService.searchMemory("app-1", "user-1", "updated")
    assertTrue(responseUpdated.memories.isEmpty())

    val responseHello = memoryService.searchMemory("app-1", "user-1", "hello")
    assertEquals(1, responseHello.memories.size)
    assertEquals("Hello world", responseHello.memories[0].content.parts[0].text)
  }

  @Test
  fun addMemory_addsExplicitMemories() = runTest {
    val memory =
      MemoryEntry(
        content = Content(role = null, parts = listOf(Part(text = "This is a direct memory.")))
      )
    memoryService.addMemory(appName = "app-1", userId = "user-1", memories = listOf(memory))

    val response = memoryService.searchMemory("app-1", "user-1", "direct")
    assertEquals(1, response.memories.size)
    assertEquals("This is a direct memory.", response.memories[0].content.parts[0].text)

    // Verify it also combines with sessionEvents
    val session = createSession("app-1", "user-1", "session-1", "Hello world from session")
    memoryService.addSessionToMemory(session)

    val responseCombined = memoryService.searchMemory("app-1", "user-1", "direct session")
    assertEquals(2, responseCombined.memories.size)
  }

  private fun createEvent(id: String, text: String, timestamp: Long = 1L): Event {
    val content = Content(role = null, parts = listOf(Part(text = text)))
    return Event(id = id, timestamp = timestamp, content = content, author = Role.USER)
  }

  private fun createSession(
    appName: String,
    userId: String,
    sessionId: String,
    text: String,
  ): Session {
    val content = Content(role = null, parts = listOf(Part(text = text)))
    val event =
      Event(
        timestamp = Clock.System.now().toEpochMilliseconds(),
        content = content,
        author = Role.USER,
      )
    return Session(
      key = SessionKey(appName = appName, userId = userId, id = sessionId),
      state = State(),
      events = mutableListOf(event),
      lastUpdateTime = Clock.System.now(),
    )
  }
}
