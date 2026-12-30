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

import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Tool
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.genai.kotlin.types.ActivityEnd as SdkActivityEnd
import com.google.genai.kotlin.types.ActivityStart as SdkActivityStart
import com.google.genai.kotlin.types.Blob as SdkBlob
import com.google.genai.kotlin.types.Content as SdkContent
import com.google.genai.kotlin.types.FunctionDeclaration as SdkFunctionDeclaration
import com.google.genai.kotlin.types.FunctionResponse as SdkFunctionResponse
import com.google.genai.kotlin.types.FunctionResponseScheduling as SdkFunctionResponseScheduling
import com.google.genai.kotlin.types.LiveClientContextUpdate as SdkLiveClientContextUpdate
import com.google.genai.kotlin.types.LiveClientContextUpdateTools as SdkLiveClientContextUpdateTools
import com.google.genai.kotlin.types.LiveServerMessage as SdkLiveServerMessage
import com.google.genai.kotlin.types.Part as SdkPart
import com.google.genai.kotlin.types.Tool as SdkTool
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking

private const val MODEL = "gemini-live-test"
private const val NATIVE_AUDIO_MODEL = "gemini-live-2.5-flash-native-audio"

/** Tests a live connection's send path. */
class GeminiLiveSendTest {

  /** Records what reached the session, in order, so a test can assert which call was used. */
  private class RecordingSession : LiveSessionHandle {
    val calls = mutableListOf<String>()
    val sentTurns = mutableListOf<List<SdkContent>>()
    val sentAudio = mutableListOf<SdkBlob>()
    val sentSchedulings = mutableListOf<SdkFunctionResponseScheduling?>()
    val sentContextUpdates = mutableListOf<SdkLiveClientContextUpdate>()
    var failContextUpdates: Throwable? = null

    override fun receive(): Flow<SdkLiveServerMessage> = emptyFlow()

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {
      sentTurns.add(turns)
      calls.add("clientContent(turnComplete=$turnComplete)")
    }

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {
      audio?.let { sentAudio.add(it) }
      calls.add("realtimeText($text)")
    }

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {
      sentSchedulings.addAll(functionResponses.map { it.scheduling })
      // Names and ids tell responses apart; results are user data, so they are not recorded.
      calls.add(
        "toolResponse(${functionResponses.joinToString { "${it.name}#${it.id ?: "no-id"}" }})"
      )
    }

    override suspend fun sendContextUpdate(contextUpdate: SdkLiveClientContextUpdate) {
      failContextUpdates?.let { throw it }
      sentContextUpdates.add(contextUpdate)
      calls.add("contextUpdate")
    }

    override suspend fun closeSession() {
      calls.add("close")
    }
  }

  private fun connectionOn(
    model: String,
    capabilities: LlmCapabilities = LlmCapabilities(),
    vertexAi: Boolean = false,
  ): Pair<GeminiLiveConnection, RecordingSession> {
    val session = RecordingSession()
    return GeminiLiveConnection(
      session,
      modelVersion = model,
      capabilities = capabilities,
      vertexAi = vertexAi,
    ) to session
  }

  @Test
  fun sendHistory_endingWithFunctionResponse_completesTheTurnWithoutANudge(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)
    val response =
      Content(
        role = "user",
        parts =
          listOf(Part(functionResponse = FunctionResponse(name = "GetWeather", id = "call-1"))),
      )

    connection.sendHistory(listOf(response))

    // A function response is user-role, so it completes the turn.
    assertThat(session.calls).containsExactly("clientContent(turnComplete=true)")
  }

  @Test
  fun sendHistory_endingWithCapitalizedUserRole_doesNotCompleteTheTurn(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    // Case-sensitive like ADK Python (`role == "user"`): "User" is not "user", so no turn-complete.
    connection.sendHistory(listOf(Content(role = "User", parts = listOf(Part(text = "hello")))))

    assertThat(session.calls).containsExactly("clientContent(turnComplete=false)")
  }

  @Test
  fun sendHistory_dropsAdkLiveArtifactParts_keepsTextAndExternalFileData(): Unit = runBlocking {
    // Parity with ADK Python's `_filter_media_parts`: internal `_adk_live` artifact references
    // (any MIME) are dropped from replayed history, while external fileData is kept.
    val (connection, session) = connectionOn(MODEL)
    val adkLiveUri = "artifact://app/u/s/_adk_live/img.png#1"
    val gcsUri = "gs://b/img.png"
    val mixed =
      Content(
        role = "user",
        parts =
          listOf(
            Part(text = "look at these"),
            Part(fileData = FileData(fileUri = adkLiveUri, mimeType = "image/png")),
            Part(fileData = FileData(fileUri = gcsUri, mimeType = "image/png")),
          ),
      )
    val onlyAdkLive =
      Content(
        role = "user",
        parts = listOf(Part(fileData = FileData(fileUri = adkLiveUri, mimeType = "image/png"))),
      )

    connection.sendHistory(listOf(mixed, onlyAdkLive))

    // `onlyAdkLive` is dropped entirely; `mixed` keeps the text and the gs:// part.
    val turns = session.sentTurns.single()
    assertThat(turns).hasSize(1)
    val parts = turns.single().parts.orEmpty()
    assertThat(parts.mapNotNull { it.text }).containsExactly("look at these")
    assertThat(parts.mapNotNull { it.fileData?.fileUri }).containsExactly(gcsUri)
  }

  @Test
  fun sendHistory_signedCallAndText_goWithoutSignaturesOnBothBackends(): Unit = runBlocking {
    for (vertexAi in listOf(false, true)) {
      val (connection, session) = connectionOn(MODEL, vertexAi = vertexAi)
      val signature = "minted-by-another-model".encodeToByteArray()

      connection.sendHistory(
        listOf(
          userMessage("Where is my order?"),
          Content(
            role = "model",
            parts =
              listOf(
                Part(
                  functionCall = FunctionCall(name = "lookup_order", id = "call-1"),
                  thoughtSignature = signature,
                )
              ),
          ),
          Content(
            role = "user",
            parts =
              listOf(
                Part(functionResponse = FunctionResponse(name = "lookup_order", id = "call-1"))
              ),
          ),
          Content(
            role = "model",
            parts = listOf(Part(text = "It shipped.", thoughtSignature = signature)),
          ),
        )
      )

      // A live model closes the session on a signature it didn't mint, so none is sent.
      val parts = session.sentTurns.single().flatMap { it.parts.orEmpty() }
      val backend = "vertexAi=$vertexAi"
      assertWithMessage(backend)
        .that(parts.map { it.thoughtSignature })
        .containsExactly(null, null, null, null)
      assertWithMessage(backend)
        .that(parts.mapNotNull { it.functionCall?.id })
        .containsExactly("call-1")
      assertWithMessage(backend)
        .that(parts.mapNotNull { it.text })
        .containsExactly("Where is my order?", "It shipped.")
        .inOrder()
    }
  }

  @Test
  fun sendHistory_signedPartLeftEmptyOrAThought_isDropped(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)
    val signature = "minted-by-another-model".encodeToByteArray()

    connection.sendHistory(
      listOf(
        Content(
          role = "model",
          parts =
            listOf(
              Part(text = "", thoughtSignature = signature),
              Part(thoughtSignature = signature),
            ),
        ),
        Content(
          role = "model",
          parts =
            listOf(
              Part(text = "Planning the lookup.", thought = true, thoughtSignature = signature),
              Part(
                functionCall = FunctionCall(name = "lookup_order", id = "call-2"),
                thought = true,
                thoughtSignature = signature,
              ),
              Part(text = "Unsigned thought.", thought = true),
              Part(text = "Hi."),
            ),
        ),
        userMessage("hello"),
      )
    )

    // Only signed parts change: a call stays, while an emptied part or a thought goes.
    val turns = session.sentTurns.single()
    assertThat(turns.map { turn -> turn.parts.orEmpty().map { it.text ?: it.functionCall?.id } })
      .containsExactly(listOf("call-2", "Unsigned thought.", "Hi."), listOf("hello"))
      .inOrder()
  }

  @Test
  fun sendRealtime_audioWithoutMimeType_goesAsSixteenKilohertzPcm(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    connection.sendRealtime(RealtimeInput.Audio(Blob(data = "pcm".encodeToByteArray())))

    // Gemini closes the session on audio with no mime type, so it gets the default input format.
    assertThat(session.sentAudio.single().mimeType).isEqualTo("audio/pcm;rate=16000")
  }

  @Test
  fun sendContent_multiPart_goesAsClientContent(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    connection.sendContent(userMessage(Part(text = "one"), Part(text = "two")))

    assertThat(session.calls).containsExactly("clientContent(turnComplete=true)")
  }

  @Test
  fun sendContent_toolResponseWithText_stillGoesAsAToolResponse(): Unit = runBlocking {
    // A tool response carrying text is still sent as a tool response: pins tool response over
    // client content.
    val (connection, session) = connectionOn(MODEL)

    connection.sendContent(
      Content(
        role = "user",
        parts =
          listOf(
            Part(
              text = "done",
              functionResponse = FunctionResponse(name = "GetWeather", id = "call-1"),
            )
          ),
      )
    )

    // Name and id, not a count: the assertion pins which frame the content went out as.
    assertThat(session.calls).containsExactly("toolResponse(GetWeather#call-1)")
  }

  @Test
  fun sendContent_functionResponseBesideTextOnVertex_goesAsOpenTurnThenToolResponse(): Unit =
    runBlocking {
      // The tool response starts the reply, so completing the turn after it would draw a second.
      val (connection, session) = connectionOn(NATIVE_AUDIO_MODEL, vertexAi = true)
      val answer = FunctionResponse(name = "GetWeather", id = "call-1")

      connection.sendContent(
        Content(
          parts =
            listOf(Part(text = "first"), Part(functionResponse = answer), Part(text = "second"))
        )
      )

      assertThat(session.calls)
        .containsExactly("clientContent(turnComplete=false)", "toolResponse(GetWeather#call-1)")
        .inOrder()
      assertThat(session.sentTurns.single().single().parts?.map { it.text })
        .containsExactly("first", "second")
        .inOrder()
      assertThat(session.sentTurns.single().single().role).isEqualTo("user")
    }

  @Test
  fun sendContent_functionResponseBesideTextOnGeminiApi_goesAsToolResponseThenOneTurn(): Unit =
    runBlocking {
      // The Gemini API holds an open turn until one completes, so the turn goes last there.
      val (connection, session) = connectionOn(NATIVE_AUDIO_MODEL)
      val answer = FunctionResponse(name = "GetWeather", id = "call-1")

      connection.sendContent(
        Content(parts = listOf(Part(functionResponse = answer), Part(text = "hello")))
      )

      assertThat(session.calls)
        .containsExactly("toolResponse(GetWeather#call-1)", "clientContent(turnComplete=true)")
        .inOrder()
    }

  @Test
  fun sendContent_functionResponseBesideTextOnOtherVertexModel_goesAsToolResponseThenOneTurn():
    Unit = runBlocking {
    // Only native-audio models were seen drawing a second reply, so others keep this order.
    val (connection, session) = connectionOn(MODEL, vertexAi = true)
    val answer = FunctionResponse(name = "GetWeather", id = "call-1")

    connection.sendContent(
      Content(parts = listOf(Part(functionResponse = answer), Part(text = "hello")))
    )

    assertThat(session.calls)
      .containsExactly("toolResponse(GetWeather#call-1)", "clientContent(turnComplete=true)")
      .inOrder()
  }

  @Test
  fun sendContent_functionResponseWithoutIdBesideTextOnVertex_throwsBeforeSendingAnything(): Unit =
    runBlocking {
      val (connection, session) = connectionOn(NATIVE_AUDIO_MODEL, vertexAi = true)
      val answer = FunctionResponse(name = "GetWeather")

      assertFailsWith<IllegalArgumentException> {
        connection.sendContent(
          Content(parts = listOf(Part(text = "hello"), Part(functionResponse = answer)))
        )
      }

      assertThat(session.calls).isEmpty()
      assertThat(connection.sentMessages).isEqualTo(0L)
    }

  @Test
  fun sendContent_functionResponseBesideTwoTextsOnRealtimeTextModel_goesAsToolResponseThenOneTurn():
    Unit = runBlocking {
    val (connection, session) =
      connectionOn(NATIVE_AUDIO_MODEL, LlmCapabilities(liveRealtimeText = true), vertexAi = true)
    val answer = FunctionResponse(name = "GetWeather", id = "call-1")

    connection.sendContent(
      Content(
        parts = listOf(Part(functionResponse = answer), Part(text = "one"), Part(text = "two"))
      )
    )

    assertThat(session.calls)
      .containsExactly("toolResponse(GetWeather#call-1)", "clientContent(turnComplete=true)")
      .inOrder()
    assertThat(session.sentTurns.single().single().parts?.map { it.text })
      .containsExactly("one", "two")
      .inOrder()
    assertThat(session.sentTurns.single().single().role).isEqualTo("user")
  }

  @Test
  fun sendContent_silentFunctionResponseBesideTextOnVertex_goesAsToolResponseThenOneTurn(): Unit =
    runBlocking {
      // A silent answer may start no reply, so the turn after it must complete.
      val (connection, session) = connectionOn(NATIVE_AUDIO_MODEL, vertexAi = true)
      val answer =
        FunctionResponse(
          name = "GetWeather",
          id = "call-1",
          scheduling = FunctionResponseScheduling.SILENT,
        )

      connection.sendContent(
        Content(parts = listOf(Part(functionResponse = answer), Part(text = "hello")))
      )

      assertThat(session.calls)
        .containsExactly("toolResponse(GetWeather#call-1)", "clientContent(turnComplete=true)")
        .inOrder()
    }

  @Test
  fun sendContent_functionResponseBesideTextOnRealtimeTextModel_goesAsToolResponseThenText(): Unit =
    runBlocking {
      val (connection, session) =
        connectionOn(NATIVE_AUDIO_MODEL, LlmCapabilities(liveRealtimeText = true), vertexAi = true)
      val answer = FunctionResponse(name = "GetWeather", id = "call-1")

      connection.sendContent(
        Content(parts = listOf(Part(functionResponse = answer), Part(text = "hello")))
      )

      assertThat(session.calls)
        .containsExactly("toolResponse(GetWeather#call-1)", "realtimeText(hello)")
        .inOrder()
    }

  @Test
  fun sendsAnswersLast_onlyForNativeAudioOnVertexWithoutSilentAnswers() {
    // The replay buffer keeps mixed content in this order, so it must match what sendContent does.
    fun mixed(scheduling: FunctionResponseScheduling?) =
      Content(
        parts =
          listOf(
            Part(functionResponse = FunctionResponse(name = "GetWeather", scheduling = scheduling)),
            Part(text = "hello"),
          )
      )
    val (withoutRealtimeText, _) = connectionOn(NATIVE_AUDIO_MODEL, vertexAi = true)
    val (realtimeText, _) =
      connectionOn(NATIVE_AUDIO_MODEL, LlmCapabilities(liveRealtimeText = true), vertexAi = true)
    val (geminiApi, _) = connectionOn(NATIVE_AUDIO_MODEL)
    val (otherVertexModel, _) = connectionOn(MODEL, vertexAi = true)

    assertThat(withoutRealtimeText.sendsAnswersLast(mixed(scheduling = null))).isTrue()
    assertThat(withoutRealtimeText.sendsAnswersLast(mixed(FunctionResponseScheduling.WHEN_IDLE)))
      .isTrue()
    assertThat(withoutRealtimeText.sendsAnswersLast(mixed(FunctionResponseScheduling.SILENT)))
      .isFalse()
    val silentAndNot =
      mixed(FunctionResponseScheduling.SILENT).let {
        it.copy(
          parts = listOf(Part(functionResponse = FunctionResponse(name = "Other"))) + it.parts
        )
      }
    assertThat(withoutRealtimeText.sendsAnswersLast(silentAndNot)).isFalse()
    assertThat(realtimeText.sendsAnswersLast(mixed(scheduling = null))).isFalse()
    assertThat(geminiApi.sendsAnswersLast(mixed(scheduling = null))).isFalse()
    assertThat(otherVertexModel.sendsAnswersLast(mixed(scheduling = null))).isFalse()
  }

  @Test
  fun sendContextUpdate_instruction_sendsItAsSystemContent(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    connection.sendContextUpdate(
      systemInstruction = Content(parts = listOf(Part(text = "Be brief.")))
    )

    assertThat(session.sentContextUpdates)
      .containsExactly(
        SdkLiveClientContextUpdate(
          systemInstruction =
            SdkContent(role = "system", parts = listOf(SdkPart(text = "Be brief.")))
        )
      )
  }

  @Test
  fun sendContextUpdate_instructionWithAFile_sendsEveryPartAsSystemContent(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)
    val rules =
      Part(fileData = FileData(fileUri = "gs://b/rules.pdf", mimeType = "application/pdf"))

    connection.sendContextUpdate(
      systemInstruction =
        Content(role = "user", parts = listOf(Part(text = "Follow these."), rules))
    )

    val sent = session.sentContextUpdates.single().systemInstruction
    assertThat(sent?.role).isEqualTo("system")
    assertThat(sent?.parts.orEmpty().map { it.text ?: it.fileData?.fileUri })
      .containsExactly("Follow these.", "gs://b/rules.pdf")
      .inOrder()
  }

  @Test
  fun sendContextUpdate_instructionWithNoParts_sendsItWithNoParts(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    connection.sendContextUpdate(systemInstruction = Content())

    assertThat(session.sentContextUpdates)
      .containsExactly(
        SdkLiveClientContextUpdate(
          systemInstruction = SdkContent(role = "system", parts = listOf())
        )
      )
  }

  @Test
  fun sendContextUpdate_vertexAi_dropsPartMetadata(): Unit = runBlocking {
    val session = RecordingSession()
    val connection = GeminiLiveConnection(session, modelVersion = MODEL, vertexAi = true)

    connection.sendContextUpdate(
      systemInstruction =
        Content(parts = listOf(Part(text = "Be brief.", partMetadata = mapOf("meta" to "data"))))
    )

    assertThat(session.sentContextUpdates)
      .containsExactly(
        SdkLiveClientContextUpdate(
          systemInstruction =
            SdkContent(role = "system", parts = listOf(SdkPart(text = "Be brief.")))
        )
      )
  }

  @Test
  fun sendContextUpdate_instructionAndTools_sendsBothInOneUpdate(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)
    val lookup = FunctionDeclaration(name = "lookup", description = "Looks up a value.")

    connection.sendContextUpdate(
      systemInstruction = Content(parts = listOf(Part(text = "Be brief."))),
      tools = listOf(Tool(functionDeclarations = listOf(lookup))),
    )

    assertThat(session.sentContextUpdates)
      .containsExactly(
        SdkLiveClientContextUpdate(
          systemInstruction =
            SdkContent(role = "system", parts = listOf(SdkPart(text = "Be brief."))),
          tools =
            SdkLiveClientContextUpdateTools(
              listOf(
                SdkTool(
                  functionDeclarations =
                    listOf(
                      SdkFunctionDeclaration(name = "lookup", description = "Looks up a value.")
                    )
                )
              )
            ),
        )
      )
  }

  @Test
  fun sendContextUpdate_emptyTools_sendsAnEmptyListThatRemovesTheTools(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    connection.sendContextUpdate(tools = emptyList())

    assertThat(session.sentContextUpdates)
      .containsExactly(
        SdkLiveClientContextUpdate(tools = SdkLiveClientContextUpdateTools(emptyList()))
      )
  }

  @Test
  fun sendContextUpdate_nothingToChange_throwsWithoutSending(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)

    assertFailsWith<IllegalArgumentException> { connection.sendContextUpdate() }

    assertThat(session.calls).isEmpty()
  }

  @Test
  fun sendContextUpdate_modelThatTakesNoUpdates_throwsWithoutSending(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL, LlmCapabilities(liveContextUpdates = false))

    val error =
      assertFailsWith<UnsupportedOperationException> {
        connection.sendContextUpdate(tools = emptyList())
      }

    // Checked before the arguments, so an empty update is refused the same way.
    assertFailsWith<UnsupportedOperationException> { connection.sendContextUpdate() }
    assertThat(error).hasMessageThat().contains(MODEL)
    assertThat(session.calls).isEmpty()
  }

  @Test
  fun sendContextUpdate_anyModelName_isLeftToTheServer(): Unit = runBlocking {
    // Only capabilities are read, so any name with default capabilities sends the update.
    val (connection, session) = connectionOn("gemini-2.5-flash-native-audio")

    connection.sendContextUpdate(tools = emptyList())

    assertThat(session.calls).containsExactly("contextUpdate")
  }

  @Test
  fun sendContextUpdate_sessionFails_throwsTheSessionsError(): Unit = runBlocking {
    val (connection, session) = connectionOn(MODEL)
    val closed = IllegalStateException("connection closed")
    session.failContextUpdates = closed

    val error =
      assertFailsWith<IllegalStateException> { connection.sendContextUpdate(tools = emptyList()) }

    assertThat(error).isSameInstanceAs(closed)
  }

  @Test
  fun sendContent_toolResponses_carryTheirScheduling() {
    runBlocking {
      val (connection, session) = connectionOn(MODEL)
      val silent =
        FunctionResponse(name = "f", id = "c1", scheduling = FunctionResponseScheduling.SILENT)

      connection.sendContent(
        Content(
          role = "user",
          parts =
            listOf(
              Part(functionResponse = silent),
              Part(functionResponse = FunctionResponse(name = "g", id = "c2")),
            ),
        )
      )

      assertThat(session.sentSchedulings)
        .containsExactly(SdkFunctionResponseScheduling.SILENT, null)
        .inOrder()
    }
  }
}
