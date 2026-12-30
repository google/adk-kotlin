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

package com.google.adk.kt.agents

import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.ArtifactVersion
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.artifacts.REWIND_TOMBSTONE
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.memory.MemoryEntry
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.State
import com.google.adk.kt.testing.DummyMemoryService
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Part
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CallbackContextTest {
  @Test
  fun state_mergesSessionStateAndEventActionsDelta() = runBlocking {
    val session =
      Session(
        key = SessionKey(appName = "app-name", userId = "user-id", id = "session-id"),
        state =
          State(
            concurrentMutableMapOf<String, Any>().apply {
              putAll(mapOf("key1" to "val1", "key2" to "val2"))
            }
          ),
        events = mutableListOf(),
      )
    val context = testInvocationContext(session = session)
    val eventActions =
      EventActions(
        stateDelta =
          concurrentMutableMapOf<String, Any>().apply {
            putAll(mapOf("key2" to "newVal2", "key3" to "val3"))
          }
      )
    val callbackContext = context.toCallbackContext(eventActions)

    assertEquals(
      mapOf("key1" to "val1", "key2" to "newVal2", "key3" to "val3"),
      callbackContext.state,
    )
  }

  @Test
  fun state_filtersOutRemovedState() = runBlocking {
    val session =
      Session(
        key = SessionKey(appName = "app-name", userId = "user-id", id = "session-id"),
        state =
          State(
            concurrentMutableMapOf<String, Any>().apply {
              putAll(mapOf("key1" to "val1", "key2" to "val2"))
            }
          ),
        events = mutableListOf(),
      )
    val context = testInvocationContext(session = session)
    val eventActions =
      EventActions(
        stateDelta = concurrentMutableMapOf<String, Any>().apply { put("key1", State.REMOVED) }
      )
    val callbackContext = context.toCallbackContext(eventActions)

    assertEquals(mapOf("key2" to "val2"), callbackContext.state)
  }

  @Test
  fun updateState_modifiesEventActionsDelta() = runBlocking {
    val session =
      Session(
        key = SessionKey(appName = "app-name", userId = "user-id", id = "session-id"),
        state =
          State(concurrentMutableMapOf<String, Any>().apply { putAll(mapOf("key1" to "val1")) }),
        events = mutableListOf(),
      )
    val context = testInvocationContext(session = session)
    val callbackContext = context.toCallbackContext()

    callbackContext.updateState("key2", "val2")
    callbackContext.updateState("key1", "newVal1")

    // updateState also allows removing values
    callbackContext.updateState("key3", State.REMOVED)

    assertEquals("newVal1", callbackContext.state["key1"])
    assertEquals("val2", callbackContext.state["key2"])
    assertNull(callbackContext.state["key3"])

    assertEquals("newVal1", callbackContext.eventActions.stateDelta["key1"])
    assertEquals("val2", callbackContext.eventActions.stateDelta["key2"])
    assertEquals(State.REMOVED, callbackContext.eventActions.stateDelta["key3"])
  }

  @Test
  fun addSessionToMemory_throwsWhenServiceNotAvailable() = runBlocking {
    val session = testSession()
    val context = testInvocationContext(session = session)
    val callbackContext = context.toCallbackContext()

    val exception =
      assertThrows(IllegalStateException::class.java) {
        runBlocking { callbackContext.addSessionToMemory() }
      }
    assertTrue(exception.message!!.contains("memory service is not available"))
  }

  @Test
  fun addSessionToMemory_callsMemoryService() = runBlocking {
    val session = testSession()
    val memoryService = DummyMemoryService()
    val context = testInvocationContext(session = session, memoryService = memoryService)
    val callbackContext = context.toCallbackContext()

    callbackContext.addSessionToMemory()

    assertEquals(1, memoryService.addedSessions.size)
    assertEquals(session, memoryService.addedSessions[0])
  }

  @Test
  fun addEventsToMemory_throwsWhenServiceNotAvailable() = runBlocking {
    val context = testInvocationContext(session = testSession())
    val callbackContext = context.toCallbackContext()

    val exception =
      assertThrows(IllegalStateException::class.java) {
        runBlocking { callbackContext.addEventsToMemory(listOf(Event(author = "user"))) }
      }
    assertTrue(exception.message!!.contains("memory service is not available"))
  }

  @Test
  fun addEventsToMemory_callsMemoryServiceWithSessionScope() = runBlocking {
    val session = testSession()
    val memoryService = DummyMemoryService()
    val context = testInvocationContext(session = session, memoryService = memoryService)
    val callbackContext = context.toCallbackContext()
    val events = listOf(Event(author = "user"), Event(author = "model"))

    callbackContext.addEventsToMemory(events, customMetadata = mapOf("ttl" to "1d"))

    assertEquals(1, memoryService.addedEvents.size)
    val call = memoryService.addedEvents[0]
    assertEquals(session.key.appName, call.appName)
    assertEquals(session.key.userId, call.userId)
    assertEquals(session.key.id, call.sessionId)
    assertEquals(events, call.events)
    assertEquals(mapOf("ttl" to "1d"), call.customMetadata)
  }

  @Test
  fun addMemory_throwsWhenServiceNotAvailable() = runBlocking {
    val context = testInvocationContext(session = testSession())
    val callbackContext = context.toCallbackContext()

    val exception =
      assertThrows(IllegalStateException::class.java) {
        runBlocking { callbackContext.addMemory(listOf(testMemoryEntry("a fact"))) }
      }
    assertTrue(exception.message!!.contains("memory service is not available"))
  }

  @Test
  fun addMemory_callsMemoryServiceWithSessionScope() = runBlocking {
    val session = testSession()
    val memoryService = DummyMemoryService()
    val context = testInvocationContext(session = session, memoryService = memoryService)
    val callbackContext = context.toCallbackContext()
    val memories = listOf(testMemoryEntry("first"), testMemoryEntry("second"))

    callbackContext.addMemory(memories, customMetadata = mapOf("enable_consolidation" to true))

    assertEquals(1, memoryService.addedMemories.size)
    val call = memoryService.addedMemories[0]
    assertEquals(session.key.appName, call.appName)
    assertEquals(session.key.userId, call.userId)
    assertEquals(memories, call.memories)
    assertEquals(mapOf("enable_consolidation" to true), call.customMetadata)
  }

  private fun testMemoryEntry(text: String): MemoryEntry = MemoryEntry(content = userMessage(text))

  @Test
  fun endInvocation_setsIsEndOfInvocationOnContext() = runBlocking {
    // `endInvocation()` is the supported way for a callback to terminate the invocation,
    // mirroring Python ADK's `callback_context._invocation_context.end_invocation = True` and
    // Java ADK's `EventActions.setEndInvocation(true)`.
    val context = testInvocationContext(session = testSession())
    val callbackContext = context.toCallbackContext()

    assertFalse(context.isEndOfInvocation)

    callbackContext.endInvocation()

    assertTrue(context.isEndOfInvocation)
  }

  @Test
  fun saveAndLoadArtifact_roundTrips_andRecordsDelta() = runBlocking {
    val callbackContext =
      testInvocationContext(artifactService = InMemoryArtifactService()).toCallbackContext()

    val unused = callbackContext.saveArtifact("a", Part(text = "hello"))

    assertEquals(Part(text = "hello"), callbackContext.loadArtifact("a"))
  }

  @Test
  fun saveArtifact_withCustomMetadata_storesItAndRecordsDelta() = runBlocking {
    val service = InMemoryArtifactService()
    val context = testInvocationContext(artifactService = service)
    val callbackContext = context.toCallbackContext()

    val version = callbackContext.saveArtifact("a", Part(text = "hello"), mapOf("stage" to "draft"))

    assertEquals(
      mapOf("stage" to "draft"),
      service.getArtifactVersion(context.session.key, "a", version)?.customMetadata,
    )
    assertEquals(mapOf("a" to version), callbackContext.actions.artifactDelta.toMap())
  }

  @Test
  fun saveArtifact_withoutCustomMetadata_callsThreeArgumentServiceSave() = runBlocking {
    // A wrapper overriding only the three-argument save must still see plain saves.
    val service =
      object : ArtifactService by InMemoryArtifactService() {
        override suspend fun saveArtifact(
          sessionKey: SessionKey,
          filename: String,
          artifact: Part,
        ): Int = 42
      }
    val callbackContext = testInvocationContext(artifactService = service).toCallbackContext()

    assertEquals(42, callbackContext.saveArtifact("a", Part(text = "hello")))
  }

  @Test
  fun getArtifactVersion_returnsMetadataOfTheRequestedVersion() = runBlocking {
    val callbackContext =
      testInvocationContext(artifactService = InMemoryArtifactService()).toCallbackContext()
    val first = callbackContext.saveArtifact("a", Part(text = "v0"), mapOf("stage" to "draft"))
    val latest = callbackContext.saveArtifact("a", Part(text = "v1"), mapOf("stage" to "final"))

    val firstVersion = callbackContext.getArtifactVersion("a", first)
    val latestVersion = callbackContext.getArtifactVersion("a")

    assertEquals(first, firstVersion?.version)
    assertEquals(mapOf("stage" to "draft"), firstVersion?.customMetadata)
    assertEquals(latest, latestVersion?.version)
    assertEquals(mapOf("stage" to "final"), latestVersion?.customMetadata)
  }

  @Test
  fun getArtifactVersion_returnsNullForMissingArtifactOrVersion() = runBlocking {
    val callbackContext =
      testInvocationContext(artifactService = InMemoryArtifactService()).toCallbackContext()
    val version = callbackContext.saveArtifact("a", Part(text = "hello"))

    assertNull(callbackContext.getArtifactVersion("missing"))
    assertNull(callbackContext.getArtifactVersion("a", version + 1))
  }

  @Test
  fun getArtifactVersion_returnsTheEmptyVersionARewindSaves() = runBlocking {
    val callbackContext =
      testInvocationContext(artifactService = InMemoryArtifactService()).toCallbackContext()
    val unused = callbackContext.saveArtifact("a", Part(text = "v0"), mapOf("stage" to "draft"))
    val rewound = callbackContext.saveArtifact("a", REWIND_TOMBSTONE)

    val rewoundVersion = callbackContext.getArtifactVersion("a")

    assertNull(callbackContext.loadArtifact("a"))
    assertEquals(rewound, rewoundVersion?.version)
    assertEquals(emptyMap<String, Any?>(), rewoundVersion?.customMetadata)
  }

  @Test
  fun getArtifactVersion_throwsWhenServiceLacksVersionMetadata() {
    val service =
      object : ArtifactService by InMemoryArtifactService() {
        override suspend fun getArtifactVersion(
          sessionKey: SessionKey,
          filename: String,
          version: Int?,
        ): ArtifactVersion? = throw UnsupportedOperationException("no metadata")
      }
    val callbackContext = testInvocationContext(artifactService = service).toCallbackContext()

    assertThrows(UnsupportedOperationException::class.java) {
      runBlocking { callbackContext.getArtifactVersion("a") }
    }
  }

  @Test
  fun getArtifactVersion_returnsNullWhenNoArtifactService() = runBlocking {
    val callbackContext = testInvocationContext(artifactService = null).toCallbackContext()

    assertNull(callbackContext.getArtifactVersion("missing"))
  }

  @Test
  fun listArtifacts_returnsSavedKeys() = runBlocking {
    val callbackContext =
      testInvocationContext(artifactService = InMemoryArtifactService()).toCallbackContext()
    val unused1 = callbackContext.saveArtifact("k1", Part(text = "v1"))
    val unused2 = callbackContext.saveArtifact("k2", Part(text = "v2"))

    assertEquals(listOf("k1", "k2"), callbackContext.listArtifacts().sorted())
  }

  @Test
  fun loadArtifact_returnsNullWhenNoArtifactService() = runBlocking {
    val context = testInvocationContext(artifactService = null)
    val callbackContext = context.toCallbackContext()

    assertNull(callbackContext.loadArtifact("missing"))
  }

  @Test
  fun listArtifacts_returnsEmptyWhenNoArtifactService() = runBlocking {
    val context = testInvocationContext(artifactService = null)
    val callbackContext = context.toCallbackContext()

    assertTrue(callbackContext.listArtifacts().isEmpty())
  }

  @Test
  fun saveArtifact_throwsWhenNoArtifactService() = runBlocking {
    val context = testInvocationContext(artifactService = null)
    val callbackContext = context.toCallbackContext()

    val ex =
      assertThrows(IllegalStateException::class.java) {
        runBlocking { callbackContext.saveArtifact("x", Part(text = "y")) }
      }
    assertTrue(ex.message!!.contains("artifactService not configured"))
  }
}
