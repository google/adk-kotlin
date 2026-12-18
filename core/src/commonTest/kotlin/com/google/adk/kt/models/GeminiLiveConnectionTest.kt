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

import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Transcription
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.types.ActivityEnd as SdkActivityEnd
import com.google.genai.kotlin.types.ActivityStart as SdkActivityStart
import com.google.genai.kotlin.types.Blob as SdkBlob
import com.google.genai.kotlin.types.Content as SdkContent
import com.google.genai.kotlin.types.FunctionResponse as SdkFunctionResponse
import com.google.genai.kotlin.types.GroundingChunk as SdkGroundingChunk
import com.google.genai.kotlin.types.GroundingChunkWeb as SdkGroundingChunkWeb
import com.google.genai.kotlin.types.GroundingMetadata as SdkGroundingMetadata
import com.google.genai.kotlin.types.GroundingMetadataSourceFlaggingUri as SdkGroundingMetadataSourceFlaggingUri
import com.google.genai.kotlin.types.GroundingSupport as SdkGroundingSupport
import com.google.genai.kotlin.types.LiveClientContextUpdate as SdkLiveClientContextUpdate
import com.google.genai.kotlin.types.LiveServerContent as SdkLiveServerContent
import com.google.genai.kotlin.types.LiveServerGoAway as SdkLiveServerGoAway
import com.google.genai.kotlin.types.LiveServerMessage as SdkLiveServerMessage
import com.google.genai.kotlin.types.LiveServerSessionResumptionUpdate as SdkSessionResumptionUpdate
import com.google.genai.kotlin.types.LiveServerSetupComplete as SdkLiveServerSetupComplete
import com.google.genai.kotlin.types.Part as SdkPart
import com.google.genai.kotlin.types.Transcription as SdkTranscription
import com.google.genai.kotlin.types.UsageMetadata as SdkLiveUsageMetadata
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

private const val GEMINI_3_8_LIVE = "gemini-3.8-live"

private val FINAL_INPUT_TRANSCRIPTION = LlmCapabilities(liveFinalInputTranscription = true)

private val MEDIA_BY_MIME_TYPE = LlmCapabilities(liveMediaByMimeType = true)

private val REALTIME_TEXT = LlmCapabilities(liveRealtimeText = true)

/** Covers the send translation, frame fan-out and close behavior of [GeminiLiveConnection]. */
class GeminiLiveConnectionTest {

  /** Records what reached the session, and replays a scripted frame sequence. */
  private class RecordingSessionHandle(
    private val frames: List<SdkLiveServerMessage> = emptyList()
  ) : LiveSessionHandle {
    val clientContents = mutableListOf<Pair<List<SdkContent>, Boolean>>()
    val realtimeInputs = mutableListOf<String>()
    val toolResponses = mutableListOf<List<SdkFunctionResponse>>()
    var closeCount = 0
      private set

    var cancelCount = 0
      private set

    /**
     * Advances across collections, as a real websocket does: a second collection resumes at the
     * first frame the previous one did not consume, rather than replaying from the start.
     */
    private var cursor = 0

    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      while (cursor < frames.size) emit(frames[cursor++])
    }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {
      clientContents.add(turns to turnComplete)
    }

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {
      realtimeInputs.add(
        when {
          audio != null -> "audio:${audio.mimeType}"
          video != null -> "video:${video.mimeType}"
          audioStreamEnd != null -> "audioStreamEnd:$audioStreamEnd"
          text != null -> "text:$text"
          activityStart != null -> "activityStart"
          activityEnd != null -> "activityEnd"
          else -> "none"
        }
      )
    }

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {
      toolResponses.add(functionResponses)
    }

    override fun cancelSession() {
      cancelCount++
    }

    override suspend fun closeSession() {
      closeCount++
    }
  }

  /** Delivers [frame], then fails the way a dropped socket does. */
  private class FailingReceiveHandle(private val frame: SdkLiveServerMessage) :
    LiveSessionHandle by RecordingSessionHandle() {
    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      emit(frame)
      throw IllegalStateException("socket dropped")
    }
  }

  /** Delivers [frame], then fails the way the SDK reports a close with [code]. */
  private class ClosingWithCodeHandle(
    private val frame: SdkLiveServerMessage,
    private val code: Int,
  ) : LiveSessionHandle by RecordingSessionHandle() {
    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      emit(frame)
      throw GenAiApiException(code, "ConnectionClosed", "closed")
    }
  }

  /** Delivers one frame, then fails the way a cancelled SDK websocket job does. */
  private class ForeignCancelReceiveHandle : LiveSessionHandle by RecordingSessionHandle() {
    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      emit(
        SdkLiveServerMessage(
          serverContent =
            SdkLiveServerContent(
              modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "x")))
            )
        )
      )
      throw CancellationException("transport gone")
    }
  }

  private fun connection(
    handle: LiveSessionHandle,
    modelVersion: String? = "gemini-live",
    vertexAi: Boolean = false,
    capabilities: LlmCapabilities = LlmCapabilities(),
  ) = GeminiLiveConnection(handle, modelVersion, vertexAi = vertexAi, capabilities = capabilities)

  @Test
  fun sendContentAndHistory_vertexAi_dropsPartMetadata() = runBlocking {
    val handle = RecordingSessionHandle()
    val connection = connection(handle, vertexAi = true)
    val content = userMessage(Part(text = "hello", partMetadata = mapOf("meta" to "data")))

    connection.sendHistory(listOf(content))
    connection.sendContent(content)

    val sentParts =
      handle.clientContents.flatMap { (turns, _) -> turns.flatMap { it.parts.orEmpty() } }
    assertEquals(listOf("hello", "hello"), sentParts.map { it.text })
    assertTrue(sentParts.all { it.partMetadata == null })
  }

  @Test
  fun sendContent_geminiApi_keepsPartMetadata() =
    runBlocking<Unit> {
      val handle = RecordingSessionHandle()

      connection(handle)
        .sendContent(userMessage(Part(text = "hello", partMetadata = mapOf("meta" to "data"))))

      assertNotNull(handle.clientContents.single().first.single().parts?.single()?.partMetadata)
    }

  @Test
  fun sendContent_plainText_goesAsClientContentCompletingTheTurn() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle).sendContent(userMessage("hello"))

    assertEquals(1, handle.clientContents.size)
    assertEquals(true, handle.clientContents.single().second)
    assertEquals("hello", handle.clientContents.single().first.single().parts?.single()?.text)
    assertTrue(handle.toolResponses.isEmpty())
  }

  @Test
  fun sendContent_partial_leavesTheTurnOpen() = runBlocking {
    // Hardcoding turnComplete would make the model answer an unfinished turn.
    val handle = RecordingSessionHandle()

    connection(handle).sendContent(userMessage("half a thought"), partial = true)

    assertEquals(false, handle.clientContents.single().second)
  }

  @Test
  fun sendContent_notPartial_completesTheTurn() = runBlocking {
    // The control that gives the case above its meaning: same call, flag absent.
    val handle = RecordingSessionHandle()

    connection(handle).sendContent(userMessage("a whole thought"))

    assertEquals(true, handle.clientContents.single().second)
  }

  @Test
  fun sendContent_allFunctionResponses_goesAsAToolResponse() = runBlocking {
    // Content made only of function responses is a tool response, not client content.
    val handle = RecordingSessionHandle()
    val content =
      Content(
        role = "user",
        parts =
          listOf(
            Part(
              functionResponse = FunctionResponse(name = "f", response = mapOf("x" to 1), id = "1")
            ),
            Part(
              functionResponse = FunctionResponse(name = "g", response = mapOf("y" to 2), id = "2")
            ),
          ),
      )

    connection(handle).sendContent(content)

    assertEquals(listOf("1", "2"), handle.toolResponses.single().map { it.id })
    assertTrue(handle.clientContents.isEmpty())
  }

  @Test
  fun sendContent_functionCall_throwsAndSendsNothing() = runBlocking {
    val handle = RecordingSessionHandle()

    assertFailsWith<IllegalArgumentException> {
      connection(handle).sendContent(userMessage(Part(functionCall = FunctionCall(name = "doIt"))))
    }

    assertTrue(handle.clientContents.isEmpty())
    assertTrue(handle.toolResponses.isEmpty())
  }

  @Test
  fun sendContent_partialFunctionResponses_throwsAndSendsNothing() = runBlocking {
    val handle = RecordingSessionHandle()
    val content =
      userMessage(
        Part(functionResponse = FunctionResponse(name = "f", response = mapOf("x" to 1), id = "1"))
      )

    assertFailsWith<IllegalArgumentException> {
      connection(handle).sendContent(content, partial = true)
    }

    assertTrue(handle.toolResponses.isEmpty())
    assertTrue(handle.clientContents.isEmpty())
  }

  @Test
  fun sendHistory_endingWithUser_completesTheTurn() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle).sendHistory(listOf(modelMessage("hi"), userMessage("and you?")))

    assertEquals(true, handle.clientContents.single().second)
  }

  @Test
  fun sendHistory_endingWithModel_leavesTheTurnOpen() = runBlocking {
    // The model should wait for new user input rather than answering itself.
    val handle = RecordingSessionHandle()

    connection(handle).sendHistory(listOf(userMessage("hello"), modelMessage("hi")))

    assertEquals(false, handle.clientContents.single().second)
  }

  @Test
  fun sendHistory_endingWithFunctionResponse_completesTheTurnAsClientContent() = runBlocking {
    // A function response has the user role, so the model answers it, as in ADK Python.
    val handle = RecordingSessionHandle()
    val response =
      Content(
        role = "user",
        parts =
          listOf(
            Part(
              functionResponse = FunctionResponse(name = "f", response = mapOf("x" to 1), id = "1")
            )
          ),
      )

    connection(handle).sendHistory(listOf(userMessage("hi"), response))

    val (turns, turnComplete) = handle.clientContents.single()
    assertEquals(true, turnComplete)
    assertEquals(2, turns.size)
    assertEquals("1", turns.last().parts?.single()?.functionResponse?.id)
    assertTrue(handle.toolResponses.isEmpty())
  }

  @Test
  fun sendHistory_dropsAudioParts() = runBlocking {
    // Replaying audio into a live session corrupts it, and the audio is already transcribed.
    val handle = RecordingSessionHandle()
    val withAudio =
      Content(
        role = "user",
        parts =
          listOf(
            Part(inlineData = Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1))),
            Part(text = "keep me"),
          ),
      )

    connection(handle).sendHistory(listOf(withAudio))

    val parts = handle.clientContents.single().first.single().parts
    assertEquals(1, parts?.size)
    assertEquals("keep me", parts?.single()?.text)
  }

  @Test
  fun sentMessages_countsEachMessageSent() = runBlocking {
    // A resumption handle's consumed index numbers these messages, so the count must match it.
    val audio = Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1))
    val answer = FunctionResponse(name = "f", response = mapOf("x" to 1), id = "1")
    val withHistory = connection(RecordingSessionHandle())
    val audioHistoryOnly = connection(RecordingSessionHandle())
    val updated =
      connection(
        object : LiveSessionHandle by RecordingSessionHandle() {
          override suspend fun sendContextUpdate(contextUpdate: SdkLiveClientContextUpdate) {}
        }
      )

    withHistory.sendHistory(listOf(userMessage("earlier")))
    updated.sendContextUpdate(tools = emptyList())
    audioHistoryOnly.sendHistory(
      listOf(Content(role = "user", parts = listOf(Part(inlineData = audio))))
    )
    audioHistoryOnly.sendContent(userMessage("hi"))
    audioHistoryOnly.sendContent(
      Content(role = "user", parts = listOf(Part(functionResponse = answer)))
    )
    // Mixed content goes as two messages: the function responses, then the rest.
    audioHistoryOnly.sendContent(
      Content(role = "user", parts = listOf(Part(functionResponse = answer), Part(text = "and")))
    )
    audioHistoryOnly.sendRealtime(RealtimeInput.Audio(audio))
    val byMimeType =
      connection(
        RecordingSessionHandle(),
        capabilities = LlmCapabilities(liveRealtimeText = true, liveMediaByMimeType = true),
      )
    byMimeType.sendContent(userMessage("typed"))
    byMimeType.sendRealtime(
      RealtimeInput.Video(Blob(mimeType = "video/mp4", data = byteArrayOf(1)))
    )

    assertEquals(1L, byMimeType.sentMessages)
    assertEquals(1L, withHistory.sentMessages)
    assertEquals(5L, audioHistoryOnly.sentMessages)
    assertEquals(1L, updated.sentMessages)
  }

  @Test
  fun sendHistory_onlyAudio_sendsNothing() = runBlocking {
    // Dropping every part must not leave an empty content on the wire.
    val handle = RecordingSessionHandle()
    val audioOnly =
      Content(
        role = "user",
        parts =
          listOf(Part(inlineData = Blob(mimeType = "audio/pcm;rate=16000", data = byteArrayOf(1)))),
      )

    connection(handle).sendHistory(listOf(audioOnly))

    assertTrue(handle.clientContents.isEmpty())
  }

  @Test
  fun sendHistory_dropsFileDataAudioParts() = runBlocking {
    // Audio referenced by file corrupts a replayed session exactly as inline audio does.
    val handle = RecordingSessionHandle()
    val withAudio =
      Content(
        role = "user",
        parts =
          listOf(
            Part(fileData = FileData(mimeType = "audio/pcm", fileUri = "gs://bucket/clip.pcm")),
            Part(text = "keep me"),
          ),
      )

    connection(handle).sendHistory(listOf(withAudio))

    val parts = handle.clientContents.single().first.single().parts
    assertEquals(1, parts?.size)
    assertEquals("keep me", parts?.single()?.text)
  }

  @Test
  fun sendRealtime_mapsEachArmOntoItsOwnWireField() = runBlocking {
    val handle = RecordingSessionHandle()
    val live = connection(handle)

    live.sendRealtime(RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000")))
    live.sendRealtime(RealtimeInput.Video(Blob(mimeType = "image/jpeg")))
    live.sendRealtime(RealtimeInput.AudioStreamEnd)
    live.sendRealtime(RealtimeInput.ActivityStart)
    live.sendRealtime(RealtimeInput.ActivityEnd)

    assertEquals(
      listOf(
        "audio:audio/pcm;rate=16000",
        "video:image/jpeg",
        "audioStreamEnd:true",
        "activityStart",
        "activityEnd",
      ),
      handle.realtimeInputs,
    )
  }

  @Test
  fun sendRealtime_mediaByMimeType_sendsAudioAsAudioAndImagesAsVideo() = runBlocking {
    val handle = RecordingSessionHandle()
    val live = connection(handle, capabilities = MEDIA_BY_MIME_TYPE)

    live.sendRealtime(RealtimeInput.Audio(Blob(mimeType = "audio/pcm;rate=16000")))
    live.sendRealtime(RealtimeInput.Video(Blob(mimeType = "image/jpeg")))
    live.sendRealtime(RealtimeInput.Audio(Blob(data = "pcm".encodeToByteArray())))

    // Audio with no mime type gets the default input format before it is routed.
    assertEquals(
      listOf("audio:audio/pcm;rate=16000", "video:image/jpeg", "audio:audio/pcm;rate=16000"),
      handle.realtimeInputs,
    )
  }

  @Test
  fun sendRealtime_mediaByMimeTypeAudioCarryingAnImage_sendsItAsVideo() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle, capabilities = MEDIA_BY_MIME_TYPE)
      .sendRealtime(RealtimeInput.Audio(Blob(mimeType = "image/jpeg")))

    assertEquals(listOf("video:image/jpeg"), handle.realtimeInputs)
  }

  @Test
  fun sendRealtime_mediaByMimeTypeVideoThatIsNotAnImage_sendsNothing() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle, capabilities = MEDIA_BY_MIME_TYPE)
      .sendRealtime(RealtimeInput.Video(Blob(mimeType = "video/mp4")))

    assertEquals(emptyList(), handle.realtimeInputs)
  }

  @Test
  fun sendRealtime_defaultCapabilitiesVideoThatIsNotAnImage_stillSendsItAsVideo() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle).sendRealtime(RealtimeInput.Video(Blob(mimeType = "video/mp4")))

    assertEquals(listOf("video:video/mp4"), handle.realtimeInputs)
  }

  @Test
  fun sendContent_realtimeTextSingleText_goesAsRealtimeText() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle, capabilities = REALTIME_TEXT).sendContent(userMessage("hello"))

    assertEquals(listOf("text:hello"), handle.realtimeInputs)
    assertTrue(handle.clientContents.isEmpty())
  }

  @Test
  fun sendContent_realtimeTextOtherContent_keepsItsUsualFrames() = runBlocking {
    val handle = RecordingSessionHandle()
    val live = connection(handle, capabilities = REALTIME_TEXT)

    live.sendContent(userMessage("half a thought"), partial = true)
    live.sendContent(userMessage(Part(text = "one"), Part(text = "two")))
    live.sendContent(userMessage(""))
    live.sendContent(
      userMessage(Part(inlineData = Blob(mimeType = "image/jpeg", data = ByteArray(4))))
    )
    live.sendContent(
      userMessage(
        Part(functionResponse = FunctionResponse(name = "f", response = mapOf("x" to 1), id = "1"))
      )
    )

    assertEquals(listOf(false, true, true, true), handle.clientContents.map { it.second })
    assertEquals(listOf("1"), handle.toolResponses.single().map { it.id })
    assertTrue(handle.realtimeInputs.isEmpty())
  }

  @Test
  fun sendContent_defaultCapabilitiesSingleText_goesAsClientContent() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle).sendContent(userMessage("hello"))

    assertEquals(listOf(true), handle.clientContents.map { it.second })
    assertTrue(handle.realtimeInputs.isEmpty())
  }

  @Test
  fun receive_oneFrameCarryingSeveralSignals_fansOutToSeveralResponses() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent = SdkLiveServerContent(turnComplete = true),
            usageMetadata = SdkLiveUsageMetadata(responseTokenCount = 5),
          )
        )
      )

    val responses = connection(handle).receive().toList()

    assertEquals(2, responses.size)
    assertEquals(5, responses[0].usageMetadata?.candidatesTokenCount)
    assertEquals(true, responses[1].turnComplete)
  }

  @Test
  fun receive_stampsModelVersionAndTheSessionIdFromSetupComplete() = runBlocking {
    // The SDK does not retain the session id, so it is read off setup-complete.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(setupComplete = SdkLiveServerSetupComplete(sessionId = "sess-1")),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "hi")))
              )
          ),
        )
      )

    val responses = connection(handle).receive().toList()

    // setupComplete itself produces no response.
    assertEquals(1, responses.size)
    assertEquals("sess-1", responses.single().liveSessionId)
    assertEquals("gemini-live", responses.single().modelVersion)
  }

  @Test
  fun receive_emptyServerContentFrames_produceNoResponses() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(setupComplete = SdkLiveServerSetupComplete()),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent()),
        )
      )

    assertEquals(emptyList(), connection(handle).receive().toList())
  }

  @Test
  fun receive_endsTheCollectionAtTurnComplete() = runBlocking {
    // One turn per collection, mirroring Python's break after turn-complete.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "hi")))
              )
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "next turn")))
              )
          ),
        )
      )

    val firstTurn = connection(handle).receive().toList()

    // The streamed chunk, then the aggregated full text, then turn-complete.
    assertEquals(3, firstTurn.size)
    assertEquals("hi", firstTurn[0].content?.parts?.single()?.text)
    assertEquals(true, firstTurn[0].partial)
    assertEquals("hi", firstTurn[1].content?.parts?.single()?.text)
    assertEquals(false, firstTurn[1].partial)
    assertEquals(true, firstTurn[2].turnComplete)
  }

  @Test
  fun receive_collectedAgain_resumesAfterTheTurnBoundary() = runBlocking {
    // The trailing sessionResumptionUpdate arrives after turn-complete, in its own frame.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
          SdkLiveServerMessage(
            sessionResumptionUpdate = SdkSessionResumptionUpdate(newHandle = "handle-1")
          ),
        )
      )
    val live = connection(handle)

    val firstTurn = live.receive().toList()
    val afterTurn = live.receive().toList()

    assertEquals(true, firstTurn.single().turnComplete)
    assertEquals("handle-1", afterTurn.single().liveSessionResumptionUpdate?.newHandle)
    // Ending a turn must not end the session.
    assertEquals(0, handle.closeCount)
  }

  @Test
  fun receive_transcriptionChunks_arePartialThenFlushedAsOneAggregate() = runBlocking {
    // The server does not mark a transcription's last piece, so the aggregate flushes at turn end.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "ba"))
          ),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "nana"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    val responses = connection(handle).receive().toList()

    val chunks = responses.filter { it.partial }.mapNotNull { it.outputTranscription?.text }
    assertEquals(listOf("ba", "nana"), chunks)
    val aggregate = responses.single { it.outputTranscription?.finished == true }
    assertEquals("banana", aggregate.outputTranscription?.text)
    assertEquals(false, aggregate.partial)
  }

  @Test
  fun receive_transcriptionFlush_landsBeforeTheTurnCompleteResponse() = runBlocking {
    // Turn-complete ends the collection, so an aggregate after it never reaches the caller.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "hi"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    val responses = connection(handle).receive().toList()

    val flushIndex = responses.indexOfFirst { it.outputTranscription?.finished == true }
    val turnCompleteIndex = responses.indexOfFirst { it.turnComplete == true }
    assertTrue(
      flushIndex in 0 until turnCompleteIndex,
      "flush=$flushIndex turnComplete=$turnCompleteIndex",
    )
  }

  @Test
  fun receive_inputTranscription_isDeliveredAsPartialChunksThenOneAggregate() = runBlocking {
    // Input transcription streams as partial chunks, flushed once at turn end.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(inputTranscription = SdkTranscription(text = "what "))
          ),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(inputTranscription = SdkTranscription(text = "is up"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    val responses = connection(handle, modelVersion = "gemini-3.0-flash-live").receive().toList()

    assertTrue(
      responses.any { it.inputTranscription?.finished == false && it.partial },
      "expected a partial input-transcription chunk",
    )
    assertEquals(
      "what is up",
      responses.single { it.inputTranscription?.finished == true }.inputTranscription?.text,
    )
  }

  /** The user's "hello", then the model's "Hi", then turn-complete, with no finished marks. */
  private fun heardThenAnswered() =
    RecordingSessionHandle(
      listOf(
        SdkLiveServerMessage(
          serverContent =
            SdkLiveServerContent(inputTranscription = SdkTranscription(text = "hello"))
        ),
        SdkLiveServerMessage(
          serverContent =
            SdkLiveServerContent(
              modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "Hi")))
            )
        ),
        SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
      )
    )

  private fun modelText(text: String, partial: Boolean, modelVersion: String) =
    LlmResponse(
      content = Content(role = "model", parts = listOf(Part(text = text))),
      partial = partial,
      modelVersion = modelVersion,
    )

  private fun heard(text: String, finished: Boolean, modelVersion: String) =
    LlmResponse(
      inputTranscription = Transcription(text = text, finished = finished),
      partial = !finished,
      modelVersion = modelVersion,
    )

  @Test
  fun receive_finalInputTranscription_isDeliveredFinishedAtOnce() = runBlocking {
    val responses =
      connection(heardThenAnswered(), GEMINI_3_8_LIVE, capabilities = FINAL_INPUT_TRANSCRIPTION)
        .receive()
        .toList()

    // Finished before the reply, and not repeated as an aggregate at turn end.
    assertEquals(
      listOf(
        heard("hello", finished = true, GEMINI_3_8_LIVE),
        modelText("Hi", partial = true, GEMINI_3_8_LIVE),
        modelText("Hi", partial = false, GEMINI_3_8_LIVE),
        LlmResponse(turnComplete = true, modelVersion = GEMINI_3_8_LIVE),
      ),
      responses,
    )
  }

  @Test
  fun receive_finalInputTranscriptionWithoutATurn_isDeliveredFinished() = runBlocking {
    // A listener that never answers gets no turn boundary, so nothing would ever flush a join.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(inputTranscription = SdkTranscription(text = "Good morning."))
          ),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(inputTranscription = SdkTranscription(text = "How are you?"))
          ),
        )
      )

    val responses =
      connection(handle, GEMINI_3_8_LIVE, capabilities = FINAL_INPUT_TRANSCRIPTION)
        .receive()
        .toList()

    assertEquals(
      listOf(
        heard("Good morning.", finished = true, GEMINI_3_8_LIVE),
        heard("How are you?", finished = true, GEMINI_3_8_LIVE),
      ),
      responses,
    )
  }

  @Test
  fun receive_finalInputTranscription_keepsItsLanguageAndSpeaker() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                inputTranscription =
                  SdkTranscription(text = "Hola.", languageCode = "es-ES", speakerLabel = "spk_2")
              )
          )
        )
      )

    val responses =
      connection(handle, GEMINI_3_8_LIVE, capabilities = FINAL_INPUT_TRANSCRIPTION)
        .receive()
        .toList()

    assertEquals(
      listOf(
        Transcription(
          text = "Hola.",
          finished = true,
          languageCode = "es-ES",
          speakerLabel = "spk_2",
        )
      ),
      responses.map { it.inputTranscription },
    )
  }

  @Test
  fun receive_defaultCapabilitiesInputTranscription_isJoinedAtTurnEnd() = runBlocking {
    val model = "gemini-live-2.5-flash"

    val responses = connection(heardThenAnswered(), model).receive().toList()

    assertEquals(
      listOf(
        heard("hello", finished = false, model),
        modelText("Hi", partial = true, model),
        heard("hello", finished = true, model),
        modelText("Hi", partial = false, model),
        LlmResponse(turnComplete = true, modelVersion = model),
      ),
      responses,
    )
  }

  @Test
  fun receive_finalInputTranscriptionOutput_isStillStreamedThenJoined() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(inputTranscription = SdkTranscription(text = "Hello"))
          ),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "Hi "))
          ),
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "there!"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    val responses =
      connection(handle, GEMINI_3_8_LIVE, capabilities = FINAL_INPUT_TRANSCRIPTION)
        .receive()
        .toList()

    // Only input is delivered finished at once; output keeps its chunks and its aggregate.
    assertEquals(
      listOf(
        heard("Hello", finished = true, GEMINI_3_8_LIVE),
        LlmResponse(
          outputTranscription = Transcription(text = "Hi ", finished = false),
          partial = true,
          modelVersion = GEMINI_3_8_LIVE,
        ),
        LlmResponse(
          outputTranscription = Transcription(text = "there!", finished = false),
          partial = true,
          modelVersion = GEMINI_3_8_LIVE,
        ),
        LlmResponse(
          outputTranscription = Transcription(text = "Hi there!", finished = true),
          partial = false,
          modelVersion = GEMINI_3_8_LIVE,
        ),
        LlmResponse(turnComplete = true, modelVersion = GEMINI_3_8_LIVE),
      ),
      responses,
    )
  }

  @Test
  fun receive_finalInputTranscriptionWithoutText_emitsNothing() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                inputTranscription = SdkTranscription(text = "", finished = true)
              )
          ),
          SdkLiveServerMessage(
            serverContent = SdkLiveServerContent(inputTranscription = SdkTranscription())
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    val responses =
      connection(handle, GEMINI_3_8_LIVE, capabilities = FINAL_INPUT_TRANSCRIPTION)
        .receive()
        .toList()

    assertEquals(
      listOf(LlmResponse(turnComplete = true, modelVersion = GEMINI_3_8_LIVE)),
      responses,
    )
  }

  @Test
  fun receive_generationCompleteAlone_flushesTheTranscription() = runBlocking {
    // generationComplete produces no response of its own but must still flush.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(inputTranscription = SdkTranscription(text = "what is"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(generationComplete = true)),
        )
      )

    val responses = connection(handle).receive().toList()

    assertEquals(
      "what is",
      responses.single { it.inputTranscription?.finished == true }.inputTranscription?.text,
    )
  }

  @Test
  fun receive_interrupted_flushesTheTranscription() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "half a sen"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(interrupted = true)),
        )
      )

    val responses = connection(handle).receive().toList()

    assertEquals(
      "half a sen",
      responses.single { it.outputTranscription?.finished == true }.outputTranscription?.text,
    )
  }

  /** The user's unfinished "hi", then a frame that interrupts the model with [interrupting]. */
  private fun heardThenInterrupted(interrupting: SdkLiveServerContent) =
    RecordingSessionHandle(
      listOf(
        SdkLiveServerMessage(
          serverContent = SdkLiveServerContent(inputTranscription = SdkTranscription(text = "hi"))
        ),
        SdkLiveServerMessage(serverContent = interrupting),
      )
    )

  // LlmAgentTurn.receiveTurns relies on this order to skip the finished copy of stored speech.
  @Test
  fun receive_interruptedWithModelContent_emitsTheContentBeforeTheFlushedTranscription() =
    runBlocking {
      val audio = SdkPart(inlineData = SdkBlob(mimeType = "audio/pcm", data = ByteArray(8)))
      val handle =
        heardThenInterrupted(
          SdkLiveServerContent(
            modelTurn = SdkContent(role = "model", parts = listOf(audio)),
            interrupted = true,
          )
        )

      val responses = connection(handle).receive().toList()

      val cutOff = responses.indexOfFirst { it.content != null && it.interrupted }
      val flushed = responses.indexOfFirst { it.inputTranscription?.finished == true }
      assertTrue(cutOff in 0 until flushed, "cut-off reply at $cutOff, flush at $flushed")
    }

  @Test
  fun receive_interruptedWithGrounding_emitsTheGroundingBeforeTheFlushedTranscription() =
    runBlocking {
      val grounding =
        SdkGroundingMetadata(
          groundingChunks = listOf(SdkGroundingChunk(web = SdkGroundingChunkWeb(title = "t"))),
          groundingSupports = listOf(SdkGroundingSupport(groundingChunkIndices = listOf(0))),
        )
      val handle =
        heardThenInterrupted(
          SdkLiveServerContent(groundingMetadata = grounding, interrupted = true)
        )

      val responses = connection(handle).receive().toList()

      val grounded = responses.indexOfFirst { it.groundingMetadata != null }
      val flushed = responses.indexOfFirst { it.inputTranscription?.finished == true }
      assertTrue(grounded in 0 until flushed, "grounding at $grounded, flush at $flushed")
    }

  @Test
  fun receive_bareInterruption_emitsTheMarkerAfterTheFlushedTranscription() = runBlocking {
    val handle = heardThenInterrupted(SdkLiveServerContent(interrupted = true))

    val responses = connection(handle).receive().toList()

    val flushed = responses.indexOfFirst { it.inputTranscription?.finished == true }
    val marker = responses.indexOfFirst {
      it.interrupted && it.content == null && it.inputTranscription == null
    }
    assertTrue(flushed in 0 until marker, "flush at $flushed, marker at $marker")
  }

  @Test
  fun receive_serverMarksTheChunkFinished_flushesWithoutWaiting() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                inputTranscription = SdkTranscription(text = "done", finished = true)
              )
          )
        )
      )

    val responses = connection(handle).receive().toList()

    assertEquals("done", responses.single { !it.partial }.inputTranscription?.text)
    // Only the aggregate is finished; a chunk marked finished would read as the whole transcript.
    assertEquals(false, responses.single { it.partial }.inputTranscription?.finished)
  }

  @Test
  fun receive_serverMarksTheOutputChunkFinished_flushesWithoutWaiting() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                outputTranscription = SdkTranscription(text = "done", finished = true)
              )
          )
        )
      )

    val responses = connection(handle).receive().toList()

    assertEquals("done", responses.single { !it.partial }.outputTranscription?.text)
    assertEquals(false, responses.single { it.partial }.outputTranscription?.finished)
  }

  @Test
  fun receive_transcriptionFlushedOnce_doesNotRepeatOnTheNextTurn() = runBlocking {
    // A cleared buffer must not resurface, or the second turn reports the first turn's speech.
    val handle =
      RecordingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(outputTranscription = SdkTranscription(text = "one"))
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )
    val live = connection(handle)

    live.receive().toList()
    val secondTurn = live.receive().toList()

    assertTrue(
      secondTurn.none { it.outputTranscription != null },
      "the first turn's transcription came back: $secondTurn",
    )
  }

  @Test
  fun receive_sessionFails_rethrowsTheFailure() = runBlocking {
    val handle =
      FailingReceiveHandle(
        SdkLiveServerMessage(
          serverContent =
            SdkLiveServerContent(inputTranscription = SdkTranscription(text = "partial"))
        )
      )
    val seen = mutableListOf<LlmResponse>()

    val failure =
      runCatching { connection(handle).receive().collect { seen.add(it) } }.exceptionOrNull()

    assertEquals(1, seen.size)
    assertEquals("socket dropped", (failure as? IllegalStateException)?.message)
  }

  @Test
  fun sendContent_contentWithoutParts_throwsAndSendsNothing() = runBlocking {
    val handle = RecordingSessionHandle()

    assertFailsWith<IllegalArgumentException> {
      connection(handle).sendContent(Content(role = "user", parts = emptyList()))
    }

    assertTrue(handle.clientContents.isEmpty())
  }

  @Test
  fun close_onOpenConnection_performsGracefulTeardown() = runBlocking {
    // The blocking bridge must reach closeSession()'s graceful path, not the SDK's abrupt cancel.
    val handle = RecordingSessionHandle()

    connection(handle).close()

    assertEquals(1, handle.closeCount, "close() must reach the graceful session close")
    assertEquals(0, handle.cancelCount, "close() must not fall back to the abrupt cancel")
  }

  @Test
  fun close_afterCloseSession_doesNothing() = runBlocking {
    // Idempotent via closeSession()'s CAS - a second close neither closes nor cancels again.
    val handle = RecordingSessionHandle()
    val connection = connection(handle)
    connection.closeSession()
    val closesAfterFirst = handle.closeCount

    connection.close()

    assertEquals(1, closesAfterFirst, "the first closeSession() closes exactly once")
    assertEquals(closesAfterFirst, handle.closeCount, "close() after closeSession() is a no-op")
    assertEquals(0, handle.cancelCount, "no abrupt cancel on either teardown")
  }

  @Test
  fun receive_afterOurOwnCloseSession_completesEmptyWithoutThrowing(): Unit = runBlocking {
    // A receive() collected after our own closeSession() must end empty, not throw.
    val connection = connection(ParkingSessionHandle(emptyList()))
    connection.closeSession()

    val responses = withTimeout(5.seconds) { connection.receive().toList() }

    assertEquals(emptyList<LlmResponse>(), responses)
  }

  @Test
  fun receive_inFlightWhenClosedFromAnotherCoroutine_endsWithoutThrowing(): Unit = runBlocking {
    // A collection in flight when closeSession() runs from another coroutine ends cleanly.
    val handle =
      ParkingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "hi")))
              )
          )
        )
      )
    val connection = connection(handle)
    val firstFrameSeen = CompletableDeferred<Unit>()
    val seen = mutableListOf<LlmResponse>()

    val collector = launch {
      connection.receive().collect {
        seen.add(it)
        firstFrameSeen.complete(Unit)
      }
    }
    firstFrameSeen.await()
    connection.closeSession()

    withTimeout(5.seconds) { collector.join() }
    assertTrue(seen.isNotEmpty(), "the in-flight collection saw no frames")
  }

  @Test
  fun receive_sessionFlowThrowsForeignCancellation_surfacesAsFailureNotQuietEnd(): Unit =
    runBlocking {
      // The SDK's own websocket job, cancelled under us, rethrows a CancellationException; the
      // collector must see a failure, not a normal close.
      val connection = connection(ForeignCancelReceiveHandle())

      val error =
        runCatching { withTimeout(5.seconds) { connection.receive().toList() } }.exceptionOrNull()

      assertTrue(
        error is IllegalStateException,
        "receive() must fail when the session is cancelled under us; got $error",
      )
    }

  @Test
  fun closeSession_closesTheSessionGracefully() = runBlocking {
    val handle = RecordingSessionHandle()

    connection(handle).closeSession()

    assertEquals(1, handle.closeCount)
    // The graceful close answered, so the forceful drop must not also run.
    assertEquals(0, handle.cancelCount)
  }

  // The suppressed lint names the hazard under test: closing from a cancelled `finally`.
  @Suppress("SuspendInFinally")
  @Test
  fun closeSession_calledFromACancelledCoroutine_stillClosesTheSession() = runBlocking {
    // Without an uninterruptible teardown the suspending close abandons itself here.
    val handle = SuspendingCloseSessionHandle()
    val liveConnection = connection(handle)
    val started = CompletableDeferred<Unit>()

    val job = launch {
      try {
        started.complete(Unit)
        awaitCancellation()
      } finally {
        liveConnection.closeSession()
      }
    }
    started.await()
    job.cancelAndJoin()

    assertTrue(handle.closed)
  }

  @Test
  fun closeSession_whenTheGracefulCloseFails_stillStopsTheReader(): Unit = runBlocking {
    // A throwing close is likeliest on the dropped connection this cleanup exists for.
    val handle = FailingCloseSessionHandle()
    val failing = connection(handle)
    // Without this the pump may not have started, and the assertion below would misfire.
    handle.started.await()

    assertFailsWith<IllegalStateException> { failing.closeSession() }

    // `isCompleted`, not `await()`: the reader must ALREADY have unwound when close returned.
    assertTrue(handle.unwound.isCompleted)
    // The graceful close did not complete, so the socket is dropped on this path too.
    assertTrue(handle.cancelled)
  }

  @Test
  fun closeSession_whenTheGracefulCloseNeverAnswers_givesUpAndStopsTheReader(): Unit = runBlocking {
    // The teardown is uninterruptible, so a peer that never answers would hang the run.
    val handle = HangingCloseSessionHandle()
    val liveConnection =
      GeminiLiveConnection(handle, "gemini-live", closeTimeout = 100.milliseconds)
    handle.started.await()

    assertNotNull(withTimeoutOrNull(60.seconds) { liveConnection.closeSession() })
    // The close never answered, so the socket is dropped and the reader must have unwound.
    assertTrue(handle.cancelled)
    assertTrue(handle.unwound.isCompleted)
  }

  /** Long enough that a missing `pump.join()` is observable, short enough to cost nothing. */
  private companion object {
    val UNWIND_DELAY = 200.milliseconds
  }

  /** A session whose graceful close never returns, as one to a dead peer does. */
  private class HangingCloseSessionHandle : LiveSessionHandle {
    @Volatile var cancelled = false
    /** Completed once the reader is parked, so a test can close only after the pump has started. */
    val started = CompletableDeferred<Unit>()
    /** Completed when the reader unwinds; `isCompleted` is what pins closeSession()'s join. */
    val unwound = CompletableDeferred<Unit>()

    override fun cancelSession() {
      cancelled = true
    }

    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      try {
        started.complete(Unit)
        awaitCancellation()
      } finally {
        // Unwinding takes a moment, under NonCancellable, so the assertion can detect the join.
        withContext(NonCancellable) { delay(UNWIND_DELAY) }
        unwound.complete(Unit)
      }
    }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {
      awaitCancellation()
    }
  }

  /** A session whose graceful close suspends, as a real websocket handshake does. */
  private class SuspendingCloseSessionHandle : LiveSessionHandle {
    var closed = false

    override fun receive(): Flow<SdkLiveServerMessage> = flow { awaitCancellation() }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {
      yield()
      closed = true
    }
  }

  /** A session whose graceful close fails, as one on a dropped socket does. */
  private class FailingCloseSessionHandle : LiveSessionHandle {
    @Volatile var cancelled = false
    /** Completed once the reader is parked, so a test can close only after the pump has started. */
    val started = CompletableDeferred<Unit>()
    /** Completed when the reader unwinds; `isCompleted` is what pins closeSession()'s join. */
    val unwound = CompletableDeferred<Unit>()

    override fun cancelSession() {
      cancelled = true
    }

    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      try {
        started.complete(Unit)
        awaitCancellation()
      } finally {
        // Unwinding takes a moment, under NonCancellable, so the assertion can detect the join.
        withContext(NonCancellable) { delay(UNWIND_DELAY) }
        unwound.complete(Unit)
      }
    }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {
      throw IllegalStateException("socket already gone")
    }
  }

  @Test
  fun receive_nullModelVersion_leavesItUnset() = runBlocking {
    val handle =
      RecordingSessionHandle(
        listOf(SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)))
      )

    assertNull(connection(handle, modelVersion = null).receive().single().modelVersion)
  }

  private suspend fun Flow<LlmResponse>.single(): LlmResponse = toList().single()

  @Test
  fun receive_readFailsDuringOurCloseSession_endsTheCollectorNormally() = runBlocking {
    // A read error after our own closeSession must not reach the collector.
    val parked = CompletableDeferred<Unit>()
    val handle =
      object : LiveSessionHandle {
        override fun receive(): Flow<SdkLiveServerMessage> = flow {
          parked.complete(Unit)
          try {
            awaitCancellation()
          } catch (e: Exception) {
            // Models the SDK turning the closed read into an API error rather than a clean end.
            throw IllegalStateException("ConnectionClosed: abnormal reason after our close", e)
          }
        }

        override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

        override suspend fun sendRealtimeInput(
          audio: SdkBlob?,
          video: SdkBlob?,
          audioStreamEnd: Boolean?,
          text: String?,
          activityStart: SdkActivityStart?,
          activityEnd: SdkActivityEnd?,
        ) {}

        override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

        override suspend fun closeSession() {}
      }
    val connection = connection(handle)
    val caught = CompletableDeferred<Throwable?>()
    val collector = launch {
      caught.complete(runCatching { connection.receive().collect {} }.exceptionOrNull())
    }
    withTimeoutOrNull(5.seconds) { parked.await() } ?: error("the pump never parked in receive()")
    withContext(NonCancellable) { connection.closeSession() }
    collector.join()
    assertNull(caught.await(), "a read error after our own close reached the collector")
  }

  /**
   * A session that delivers its frames and then stays open, the way a socket does.
   *
   * [RecordingSessionHandle] completes when its frames run out, so tests using it check that the
   * SCRIPT ended rather than that the TURN did, and a connection that never ends a collection
   * passes them. A real server does not oblige: the frames arrive, the read parks, and a caller
   * that expected its turn back never gets one.
   */
  private class ParkingSessionHandle(private val frames: List<SdkLiveServerMessage>) :
    LiveSessionHandle {
    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      for (frame in frames) emit(frame)
      awaitCancellation()
    }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {}
  }

  /**
   * Models the SDK's own receive loop, which catches Exception and then awaits the close reason.
   *
   * CancellationException IS an Exception in Kotlin, so an operator that stops early has its
   * cancellation swallowed by that catch, and the handler then suspends on a close that has not
   * happened. See google_genai Live.kt: `catch (e: Exception) { session.closeReason.await() }`.
   */
  private class SdkShapedSessionHandle(private val frames: List<SdkLiveServerMessage>) :
    LiveSessionHandle {
    private val closeReason = CompletableDeferred<Unit>()

    override fun receive(): Flow<SdkLiveServerMessage> = flow {
      try {
        for (frame in frames) emit(frame)
        awaitCancellation()
      } catch (e: Exception) {
        closeReason.await()
        throw e
      }
    }

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {
      closeReason.complete(Unit)
    }
  }

  @Test
  fun receive_turnCompleteAgainstAnSdkShapedStream_endsTheCollection() = runBlocking {
    val handle =
      SdkShapedSessionHandle(
        listOf(SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)))
      )

    val seen = mutableListOf<LlmResponse>()
    val liveConnection = connection(handle)
    val ended =
      try {
        withTimeoutOrNull(5.seconds) {
          liveConnection.receive().collect { seen.add(it) }
          true
        } ?: false
      } finally {
        withContext(NonCancellable) { liveConnection.closeSession() }
      }

    assertTrue(ended, "the collection never ended; ${seen.size} responses arrived first")
  }

  @Test
  fun serverEnding_openSession_completesOnAGoAwayOnly() = runBlocking {
    val handle =
      ChannelSessionHandle(
        listOf(SdkLiveServerMessage(setupComplete = SdkLiveServerSetupComplete()))
      )
    val connection = connection(handle)
    connection.awaitSetup()
    val endedBeforeGoAway = connection.serverEnding.isCompleted

    handle.send(SdkLiveServerMessage(goAway = SdkLiveServerGoAway()))

    withTimeout(10.seconds) { connection.serverEnding.join() }
    assertFalse(endedBeforeGoAway)
    connection.closeSession()
  }

  @Test
  fun refusedContextUpdate_sessionClosedWith1007_isTrue() = runBlocking {
    val connection =
      connection(
        ClosingWithCodeHandle(
          SdkLiveServerMessage(setupComplete = SdkLiveServerSetupComplete()),
          1007,
        )
      )

    withTimeout(10.seconds) { connection.serverEnding.join() }

    assertTrue(connection.refusedContextUpdate)
    connection.closeSession()
  }

  @Test
  fun refusedContextUpdate_sessionClosedWithAnotherCode_isFalse() = runBlocking {
    val connection =
      connection(
        ClosingWithCodeHandle(
          SdkLiveServerMessage(setupComplete = SdkLiveServerSetupComplete()),
          1011,
        )
      )

    withTimeout(10.seconds) { connection.serverEnding.join() }

    assertFalse(connection.refusedContextUpdate)
    connection.closeSession()
  }

  @Test
  fun serverEnding_streamEnds_completes() = runBlocking {
    val connection = connection(RecordingSessionHandle())

    withTimeout(10.seconds) { connection.serverEnding.join() }
  }

  /** The same, but channel-backed, which is the shape the SDK's session actually exposes. */
  private class ChannelSessionHandle(frames: List<SdkLiveServerMessage>) : LiveSessionHandle {
    private val incoming = Channel<SdkLiveServerMessage>(Channel.UNLIMITED)

    init {
      for (frame in frames) check(incoming.trySend(frame).isSuccess)
    }

    /** Delivers [frame] after the frames given at construction, leaving the session open. */
    fun send(frame: SdkLiveServerMessage) = check(incoming.trySend(frame).isSuccess)

    override fun receive(): Flow<SdkLiveServerMessage> = incoming.receiveAsFlow()

    override suspend fun sendClientContent(turns: List<SdkContent>, turnComplete: Boolean) {}

    override suspend fun sendRealtimeInput(
      audio: SdkBlob?,
      video: SdkBlob?,
      audioStreamEnd: Boolean?,
      text: String?,
      activityStart: SdkActivityStart?,
      activityEnd: SdkActivityEnd?,
    ) {}

    override suspend fun sendToolResponse(functionResponses: List<SdkFunctionResponse>) {}

    override suspend fun closeSession() {}
  }

  @Test
  fun receive_turnCompleteOnAnOpenChannel_endsTheCollection() = runBlocking {
    val handle =
      ChannelSessionHandle(
        listOf(SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)))
      )

    val seen = mutableListOf<LlmResponse>()
    val liveConnection = connection(handle)
    val ended =
      try {
        withTimeoutOrNull(5.seconds) {
          liveConnection.receive().collect { seen.add(it) }
          true
        } ?: false
      } finally {
        withContext(NonCancellable) { liveConnection.closeSession() }
      }

    assertTrue(ended, "the collection never ended; ${seen.size} responses arrived first")
  }

  @Test
  fun receive_turnCompleteOnAStreamThatStaysOpen_endsTheCollection() = runBlocking {
    // Multi-turn: if the collection does not end, there is no second turn.
    val handle =
      ParkingSessionHandle(
        listOf(
          SdkLiveServerMessage(
            serverContent =
              SdkLiveServerContent(
                modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = "hi")))
              )
          ),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    // Collected into a list this test owns, so a timeout still reports what arrived.
    val seen = mutableListOf<LlmResponse>()
    val liveConnection = connection(handle)
    val ended =
      try {
        withTimeoutOrNull(5.seconds) {
          liveConnection.receive().collect { seen.add(it) }
          true
        } ?: false
      } finally {
        withContext(NonCancellable) { liveConnection.closeSession() }
      }

    assertTrue(ended, "the collection never ended; ${seen.size} responses arrived first")
    assertTrue(
      seen.any { it.turnComplete == true },
      "expected turn completion among ${seen.size} responses",
    )
  }

  @Test
  fun receive_groundingOnEarlierFrames_landsOnTheFullTextWithRebasedIndices() = runBlocking {
    // The turn's grounding is delivered on the aggregated full-text response, not duplicated on
    // turn-complete. Chunk indices are frame-local, so the second frame's [0] becomes [1] once
    // merged. Mirrors ADK Python's receive() in gemini_llm_connection.py.
    val handle =
      ParkingSessionHandle(
        listOf(
          groundedFrame("Paris", "atlas"),
          groundedFrame(" is the capital.", "almanac"),
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true)),
        )
      )

    val seen = mutableListOf<LlmResponse>()
    val liveConnection = connection(handle)
    try {
      withTimeoutOrNull(5.seconds) { liveConnection.receive().collect { seen.add(it) } }
    } finally {
      withContext(NonCancellable) { liveConnection.closeSession() }
    }

    val fullText = seen.single {
      !it.partial && it.content?.parts?.any { p -> p.text != null } == true
    }
    val merged = assertNotNull(fullText.groundingMetadata)
    val chunks = assertNotNull(merged.groundingChunks)
    val supports = assertNotNull(merged.groundingSupports)
    // Resolved through the indices: a count would pass even with every citation mis-pointed.
    assertEquals(
      listOf("atlas", "almanac"),
      supports.map { chunks[it.groundingChunkIndices!!.single()].web?.title },
    )
    // Turn-complete carries no grounding once the full text has taken it.
    assertNull(seen.single { it.turnComplete == true }.groundingMetadata)
  }

  @Test
  fun receive_mapsFieldsOnTheFirstFrame_landOnTheFullText() = runBlocking {
    val fullText =
      receiveFullText(
        mapsFrame("Cafe", token = "widget-token", sourceId = "places/1"),
        groundedFrame(" is open.", "atlas"),
      )

    val grounding = assertNotNull(fullText.groundingMetadata)
    assertEquals("widget-token", grounding.googleMapsWidgetContextToken)
    assertEquals(listOf("places/1"), grounding.sourceFlaggingUris?.map { it.sourceId })
    assertEquals(listOf("atlas"), grounding.groundingChunks?.map { it.web?.title })
  }

  @Test
  fun receive_mapsFieldsOnSeveralFrames_theLatestLandOnTheFullText() = runBlocking {
    val fullText =
      receiveFullText(
        mapsFrame("Cafe", token = "first-token", sourceId = "places/1"),
        groundedFrame(" or", "atlas"),
        mapsFrame(" bakery.", token = "second-token", sourceId = "places/2"),
      )

    val grounding = assertNotNull(fullText.groundingMetadata)
    assertEquals("second-token", grounding.googleMapsWidgetContextToken)
    assertEquals(listOf("places/2"), grounding.sourceFlaggingUris?.map { it.sourceId })
  }

  /** Receives one turn of [frames] then turn-complete, returning its aggregated full text. */
  private suspend fun receiveFullText(vararg frames: SdkLiveServerMessage): LlmResponse {
    val handle =
      ParkingSessionHandle(
        frames.toList() +
          SdkLiveServerMessage(serverContent = SdkLiveServerContent(turnComplete = true))
      )
    val seen = mutableListOf<LlmResponse>()
    val liveConnection = connection(handle)
    try {
      withTimeoutOrNull(5.seconds) { liveConnection.receive().collect { seen.add(it) } }
    } finally {
      withContext(NonCancellable) { liveConnection.closeSession() }
    }
    return seen.single { !it.partial && it.content?.parts?.any { p -> p.text != null } == true }
  }

  private fun mapsFrame(text: String, token: String, sourceId: String) =
    SdkLiveServerMessage(
      serverContent =
        SdkLiveServerContent(
          modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = text))),
          groundingMetadata =
            SdkGroundingMetadata(
              googleMapsWidgetContextToken = token,
              sourceFlaggingUris =
                listOf(SdkGroundingMetadataSourceFlaggingUri(sourceId = sourceId)),
            ),
        )
    )

  private fun groundedFrame(text: String, title: String) =
    SdkLiveServerMessage(
      serverContent =
        SdkLiveServerContent(
          modelTurn = SdkContent(role = "model", parts = listOf(SdkPart(text = text))),
          groundingMetadata =
            SdkGroundingMetadata(
              groundingChunks =
                listOf(SdkGroundingChunk(web = SdkGroundingChunkWeb(title = title))),
              groundingSupports = listOf(SdkGroundingSupport(groundingChunkIndices = listOf(0))),
            ),
        )
    )
}
