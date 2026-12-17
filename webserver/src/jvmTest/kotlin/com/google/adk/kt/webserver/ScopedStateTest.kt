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

package com.google.adk.kt.webserver

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.webserver.telemetry.ApiServerSpanExporter
import com.google.common.truth.Truth.assertThat
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * A caller can't change `app:` or `user:` state, which other sessions read, through a run's state
 * delta, a session update or a new session's state, but the dev UI flows that send such state back
 * unchanged still work.
 */
@OptIn(FrameworkInternalApi::class)
@RunWith(JUnit4::class)
class ScopedStateTest {
  private val sessions = InMemorySessionService()
  private val model = RecordingModel()

  @Test
  fun run_changedSharedKeys_areRefusedBeforeTheRun() = testApplication {
    serve()
    for (path in RUN_PATHS) {
      for (delta in REFUSED_DELTAS) {
        val response = run(path, "mallory", MALLORY_SESSION, delta)

        assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(response.bodyAsText()).doesNotContain("prompt")
      }
    }
    assertThat(model.instructions).isEmpty()
    assertThat(appPrompt()).isEqualTo(APP_PROMPT)
  }

  @Test
  fun run_snakeCaseStateDelta_isFilteredTheSameWay() = testApplication {
    serve()

    val response =
      client.post("/run") {
        jsonBody(
          """{"app_name":"$APP","user_id":"mallory","session_id":"$MALLORY_SESSION",""" +
            """"new_message":$MESSAGE,"state_delta":{"app:prompt":"injected"}}"""
        )
      }

    assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
    assertThat(appPrompt()).isEqualTo(APP_PROMPT)
  }

  @Test
  fun run_sharedKeyWithoutSession_isRefusedAndCreatesNoSession() = testApplication {
    serve()
    for (path in RUN_PATHS) {
      val response =
        client.post(path) {
          jsonBody(
            """{"appName":"$APP","userId":"mallory","newMessage":$MESSAGE,""" +
              """"stateDelta":{"app:prompt":"injected"}}"""
          )
        }

      assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
    }
    assertThat(sessions.listSessions(APP, "mallory").sessions).hasSize(1)
    assertThat(model.instructions).isEmpty()
  }

  @Test
  fun run_sharedKeysEchoedFromARead_areDroppedAndTheRestIsApplied() = testApplication {
    // The dev UI's "Update state" dialog sends the whole state a read returned, one key changed.
    serve()
    for (path in RUN_PATHS) {
      val state = readState("mallory", MALLORY_SESSION)
      val echoed = JsonObject(state + ("topic" to JsonPrimitive("set-by-$path")))

      val response = run(path, "mallory", MALLORY_SESSION, echoed.toString())

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      assertThat(readState("mallory", MALLORY_SESSION)["topic"])
        .isEqualTo(JsonPrimitive("set-by-$path"))
    }
    assertThat(appPrompt()).isEqualTo(APP_PROMPT)
    assertThat(writtenKeys()).containsExactly("topic", "topic")
  }

  @Test
  fun run_echoedNumberWrittenDifferently_isDropped() = testApplication {
    serve()
    val unused =
      sessions.createSession(SessionKey(APP, "admin", "count"), mapOf("app:limit" to 5.0))

    val response = run("/run", "mallory", MALLORY_SESSION, """{"app:limit":5}""")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
  }

  @Test
  fun run_staleSharedValueAnAgentChanged_isRefused() = testApplication {
    // The dev UI can hold a value an agent has since changed; echoing that stale value is refused,
    // so the user must clear the edit or reload. This is the announced break for shared state.
    serve()
    sessions.createSession(SessionKey(APP, "admin", "count"), mapOf("app:limit" to 9L))

    val response = run("/run", "mallory", MALLORY_SESSION, """{"app:limit":5}""")

    assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
  }

  @Test
  fun run_tempAndSessionKeys_reachTheRun() = testApplication {
    serve()

    val response =
      run("/run", "mallory", MALLORY_SESSION, """{"temp:hint":"from-caller","topic":"own"}""")

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(model.instructions.single()).contains("Hint=from-caller")
    assertThat(readState("mallory", MALLORY_SESSION)["topic"]).isEqualTo(JsonPrimitive("own"))
  }

  @Test
  fun run_sharedKeyWithTheStoredValueAsAnotherType_isRefused() = testApplication {
    serve()
    val unused = sessions.createSession(SessionKey(APP, "admin", "count"), mapOf("app:limit" to 5L))

    val response = run("/run", "mallory", MALLORY_SESSION, """{"app:limit":"5"}""")

    assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
  }

  @Test
  fun run_userKeyEchoedFromARead_isDroppedAndAChangedOneRefused() = testApplication {
    serve()
    val unused =
      sessions.createSession(SessionKey(APP, "mallory", "other"), mapOf("user:tier" to "free"))

    val echoed = run("/run", "mallory", MALLORY_SESSION, """{"user:tier":"free"}""")
    val changed = run("/run", "mallory", MALLORY_SESSION, """{"user:tier":"gold"}""")

    assertThat(echoed.status).isEqualTo(HttpStatusCode.OK)
    assertThat(changed.status).isEqualTo(HttpStatusCode.BadRequest)
    assertThat(readState("mallory", "other")["user:tier"]).isEqualTo(JsonPrimitive("free"))
    assertThat(writtenKeys()).doesNotContain("user:tier")
  }

  @Test
  fun run_unknownSessionWithASharedKey_answersNotFound() = testApplication {
    serve()

    val response = run("/run", "mallory", "missing", """{"app:prompt":"injected"}""")

    assertThat(response.status).isEqualTo(HttpStatusCode.NotFound)
    assertThat(model.instructions).isEmpty()
  }

  @Test
  fun run_nullValue_removesTheSessionKeyAndKeepsTheRest() = testApplication {
    serve()
    for (path in RUN_PATHS) {
      assertThat(run(path, "mallory", MALLORY_SESSION, """{"topic":"t"}""").status)
        .isEqualTo(HttpStatusCode.OK)

      val response = run(path, "mallory", MALLORY_SESSION, """{"topic":null,"mood":"calm"}""")

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      val state = readState("mallory", MALLORY_SESSION)
      assertThat(state).doesNotContainKey("topic")
      assertThat(state["mood"]).isEqualTo(JsonPrimitive("calm"))
    }
  }

  @Test
  fun run_nullForASharedKey_isRefusedLikeAnyRemoval() = testApplication {
    serve()

    for (path in RUN_PATHS) {
      val response = run(path, "mallory", MALLORY_SESSION, """{"app:prompt":null}""")

      assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
    }
    assertThat(appPrompt()).isEqualTo(APP_PROMPT)
  }

  @Test
  fun run_nullForAnAbsentSharedKey_isDroppedAsAnEcho() = testApplication {
    // The read omits a removed key, so a null for an absent shared key changes nothing.
    serve()

    for (path in RUN_PATHS) {
      val response = run(path, "mallory", MALLORY_SESSION, """{"user:gone":null,"topic":"own"}""")

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    }
    assertThat(writtenKeys()).containsExactly("topic", "topic")
  }

  @Test
  fun updateSession_changedSharedKeys_areRefusedAndWriteNothing() = testApplication {
    serve()
    for (delta in REFUSED_DELTAS + """{"app:prompt":null}""") {
      val response = patch("mallory", MALLORY_SESSION, delta)

      assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
      assertThat(response.bodyAsText()).doesNotContain("prompt")
    }
    assertThat(appPrompt()).isEqualTo(APP_PROMPT)
    assertThat(writtenKeys()).isEmpty()
  }

  @Test
  fun updateSession_renameEchoingTheWholeState_writesOnlyTheNewName() = testApplication {
    // The dev UI renames a session by sending back the state it read with the new display name.
    serve()
    val state = readState("mallory", MALLORY_SESSION)
    val renamed =
      JsonObject(
        state + ("__session_metadata__" to JsonObject(mapOf("displayName" to JsonPrimitive(NAME))))
      )

    val response = patch("mallory", MALLORY_SESSION, renamed.toString())

    assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    assertThat(readState("mallory", MALLORY_SESSION)["__session_metadata__"])
      .isEqualTo(JsonObject(mapOf("displayName" to JsonPrimitive(NAME))))
    assertThat(writtenKeys()).containsExactly("__session_metadata__")
    assertThat(appPrompt()).isEqualTo(APP_PROMPT)
  }

  @Test
  fun everyEntryPoint_leavesAnotherUsersInstructionAsTheAppSetIt() = testApplication {
    serve()
    val aliceBefore = client.post("$SESSIONS/alice/sessions/before")
    assertThat(aliceBefore.status).isEqualTo(HttpStatusCode.OK)

    client.post("$SESSIONS/mallory/sessions") {
      jsonBody("""{"state":{"app:prompt":"injected-create","user:role":"admin"}}""")
    }
    client.post("$SESSIONS/mallory/sessions/named") {
      jsonBody("""{"state":{"app:prompt":"injected-create"}}""")
    }
    for (path in RUN_PATHS) run(path, "mallory", MALLORY_SESSION, """{"app:prompt":"injected"}""")
    patch("mallory", MALLORY_SESSION, """{"app:prompt":"injected-update"}""")
    client.post("$SESSIONS/alice/sessions/after")

    for (session in listOf("before", "after")) {
      assertThat(readState("alice", session)["app:prompt"]).isEqualTo(JsonPrimitive(APP_PROMPT))
      assertThat(run("/run", "alice", session, delta = null).status).isEqualTo(HttpStatusCode.OK)
    }
    assertThat(model.instructions).hasSize(2)
    for (instruction in model.instructions) {
      assertThat(instruction).contains("Prompt=$APP_PROMPT")
      assertThat(instruction).doesNotContain("injected")
    }
  }

  /**
   * Serves [APP], whose agent's instruction reads `{app:prompt}`, with the app's own prompt set.
   */
  private suspend fun ApplicationTestBuilder.serve() {
    sessions.createSession(SessionKey(APP, "admin", "seed"), mapOf("app:prompt" to APP_PROMPT))
    sessions.createSession(SessionKey(APP, "mallory", MALLORY_SESSION), mapOf("topic" to "t"))
    val agent =
      LlmAgent(
        name = APP,
        model = model,
        instruction = Instruction.Text("Prompt={app:prompt} Hint={temp:hint?}"),
      )
    application {
      adkApiModule(
        AdkServerConfig(
          appLoader = FakeAppLoader(APP) { agent },
          sessionService = sessions,
          artifactService = FakeArtifactService(),
          apiServerSpanExporter = ApiServerSpanExporter(),
        )
      )
    }
  }

  private suspend fun ApplicationTestBuilder.run(
    path: String,
    userId: String,
    sessionId: String,
    delta: String?,
  ): HttpResponse =
    client.post(path) {
      jsonBody(
        """{"appName":"$APP","userId":"$userId","sessionId":"$sessionId",""" +
          """"newMessage":$MESSAGE${delta?.let { ""","stateDelta":$it""" }.orEmpty()}}"""
      )
    }

  private suspend fun ApplicationTestBuilder.patch(
    userId: String,
    sessionId: String,
    delta: String,
  ): HttpResponse =
    client.patch("$SESSIONS/$userId/sessions/$sessionId") { jsonBody("""{"stateDelta":$delta}""") }

  private suspend fun ApplicationTestBuilder.readState(
    userId: String,
    sessionId: String,
  ): JsonObject =
    adkJson
      .parseToJsonElement(client.get("$SESSIONS/$userId/sessions/$sessionId").bodyAsText())
      .jsonObject
      .getValue("state")
      .jsonObject

  /** The state keys that runs and updates wrote through events of mallory's session. */
  private suspend fun writtenKeys(): List<String> =
    checkNotNull(sessions.getSession(SessionKey(APP, "mallory", MALLORY_SESSION), null))
      .events
      .flatMap { it.actions.stateDelta.keys }

  private suspend fun appPrompt(): Any? =
    sessions.createSession(SessionKey(APP, "probe", null), null).state["app:prompt"]

  /** Answers every request, recording the system instruction it was sent. */
  private class RecordingModel : Model {
    override val name = "recording"
    val instructions = CopyOnWriteArrayList<String>()

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
      instructions +=
        request.config.systemInstruction?.parts.orEmpty().mapNotNull { it.text }.joinToString("\n")
      return flowOf(
        LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = "ok"))))
      )
    }
  }

  private companion object {
    const val APP = "scoped_app"
    const val APP_PROMPT = "set-by-app"
    const val MALLORY_SESSION = "m1"
    const val NAME = "Renamed chat"
    const val SESSIONS = "/apps/$APP/users"
    const val MESSAGE = """{"role":"user","parts":[{"text":"hi"}]}"""
    val RUN_PATHS = listOf("/run", "/run_sse")
    val REFUSED_DELTAS =
      listOf(
        """{"app:prompt":"injected"}""",
        """{"user:role":"admin"}""",
        """{"app:prompt":{"__ADK_SENTINEL_REMOVED__":true}}""",
        """{"topic":"own","app:prompt":"injected"}""",
        """{"app:":"bare"}""",
      )
  }
}
