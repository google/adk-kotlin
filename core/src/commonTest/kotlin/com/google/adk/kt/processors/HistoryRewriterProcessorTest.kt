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
package com.google.adk.kt.processors

import com.google.adk.kt.agents.LlmAgent.IncludeContents
import com.google.adk.kt.agents.ToolCallRun
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.testing.compactionEvent
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.userEvent
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Language
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.ToolType
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.workflow.NodeInfo
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryRewriterProcessorTest {

  @Test
  fun rewrite_laterEventSharingCompactionEndTimestamp_isKept() {
    // Forward same-millisecond tie: a summary covers [100, 200], and a later raw event shares the
    // summary's endTimestamp (200). Because it appears after the summary in the stream it is not
    // covered by it, so it must survive in the rebuilt context -- while the earlier event it does
    // cover is replaced by the summary.
    val events =
      listOf(
        userEvent("covered", timestamp = 100L),
        compactionEvent(startTs = 100L, endTs = 200L, summary = "SUM"),
        userEvent("later", timestamp = 200L),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)
    val texts = contents.flatMap { it.parts }.mapNotNull { it.text }

    assertEquals(listOf("SUM", "later"), texts)
  }

  @Test
  fun rewrite_retainedEventsAboveSummaryRange_areKept() {
    // Token-threshold tail-retention layout: the summary is appended last, after the retained tail,
    // and covers only [100, 100]. The retained events (200) precede the summary in the stream but
    // sit above its range, so they must be kept, and the summary is placed at its endTimestamp.
    val events =
      listOf(
        userEvent("covered", timestamp = 100L),
        userEvent("a", timestamp = 200L),
        userEvent("b", timestamp = 200L),
        compactionEvent(startTs = 100L, endTs = 100L, summary = "SUM"),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)
    val texts = contents.flatMap { it.parts }.mapNotNull { it.text }

    assertEquals(listOf("SUM", "a", "b"), texts)
  }

  @Test
  fun rewrite_multipleSummaries_keepBothAndDropCoveredEvents() {
    // Two summaries with a forward tie: S1 covers [100, 200] and S2 covers [200, 300]. The event at
    // 200 that follows S1 ties S1's endTimestamp but is covered by S2 (not S1). Both summaries are
    // kept and every covered raw event is dropped.
    val events =
      listOf(
        userEvent("u1", timestamp = 100L),
        userEvent("u2", timestamp = 200L),
        compactionEvent(startTs = 100L, endTs = 200L, summary = "S1"),
        userEvent("u3", timestamp = 200L),
        userEvent("u4", timestamp = 300L),
        compactionEvent(startTs = 200L, endTs = 300L, summary = "S2"),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)
    val texts = contents.flatMap { it.parts }.mapNotNull { it.text }

    assertEquals(listOf("S1", "S2"), texts)
  }

  // On models that return a signature for every part, it arrives on parts holding nothing else.
  // Dropping those as "empty" loses the reasoning the model expects back on the next turn.
  @Test
  fun rewrite_contentFreeThoughtSignatureEvent_isKept() {
    val signature = byteArrayOf(7, 7, 7)
    val events =
      listOf(userEvent("Summarize the video."), modelPartEvent(Part(thoughtSignature = signature)))

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(2, contents.size)
    assertNotNull(contents[1].parts[0].thoughtSignature)
  }

  // A thought part carrying a signature is kept for the same reason, though a bare thought is not.
  @Test
  fun rewrite_thoughtWithSignatureEvent_isKept() {
    val events =
      listOf(
        userEvent("Summarize the video."),
        modelPartEvent(
          Part(thought = true, text = "Checking 0:05.", thoughtSignature = byteArrayOf(1, 2, 3))
        ),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(2, contents.size)
    assertNotNull(contents[1].parts[0].thoughtSignature)
  }

  // The model runs server-side tools itself and requires the caller to echo the parts back on the
  // next request. Dropping them as "empty" makes the model redo the work, or fail because a call
  // has no matching response.
  @Test
  fun rewrite_serverSideToolCallAndResponseEvents_areKept() {
    val events =
      listOf(
        userEvent("Summarize the linked page."),
        modelPartEvent(
          Part(
            toolCall =
              ToolCall(
                id = "tc1",
                toolType = ToolType.URL_CONTEXT,
                args = mapOf("url" to "https://example.com"),
              )
          )
        ),
        modelPartEvent(
          Part(
            toolResponse =
              ToolResponse(
                id = "tc1",
                toolType = ToolType.URL_CONTEXT,
                response = mapOf("content" to "page text"),
              )
          )
        ),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(3, contents.size)
    assertEquals("tc1", contents[1].parts[0].toolCall?.id)
    val toolResponse = contents[2].parts[0].toolResponse
    assertNotNull(toolResponse)
    assertEquals("tc1", toolResponse.id)
    assertEquals(mapOf("content" to "page text"), toolResponse.response)
  }

  // The echo-back contract holds regardless of how the model labels the part, so a thought marking
  // must not drop it.
  @Test
  fun rewrite_serverSideToolCallMarkedAsThought_isKept() {
    val events =
      listOf(
        userEvent("Summarize the linked page."),
        modelPartEvent(
          Part(thought = true, toolCall = ToolCall(id = "tc1", toolType = ToolType.URL_CONTEXT))
        ),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(2, contents.size)
    assertEquals("tc1", contents[1].parts[0].toolCall?.id)
  }

  // A server-side call belongs to the model instance that made it, so the other-agent path keeps
  // dropping it rather than claiming the call on this agent's behalf.
  @Test
  fun rewrite_serverSideToolCallFromOtherAgent_isDropped() {
    val events =
      listOf(
        userEvent("Summarize the linked page."),
        Event(
          author = "other_agent",
          content =
            // The text keeps the event past the visibility filter, so the assertions below are
            // about the narration refusing the call, not about the event vanishing.
            modelMessage(
              Part(text = "Here is the summary."),
              Part(toolCall = ToolCall(id = "tc1", toolType = ToolType.URL_CONTEXT)),
            ),
        ),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(2, contents.size)
    assertEquals(
      listOf("For context:", "[other_agent] said: Here is the summary."),
      contents[1].parts.map { it.text },
    )
    assertTrue(contents[1].parts.none { it.toolCall != null })
  }

  // Unlike a server-side tool call, code and its output are context a later agent can read, so they
  // are relayed on their own part types, as ADK Python does.
  @Test
  fun rewrite_codeExecutionFromOtherAgent_isRelayed() {
    val code = Part(executableCode = ExecutableCode(code = "print(1)", language = Language.PYTHON))
    val result =
      Part(codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "1"))
    val events =
      listOf(
        userEvent("Run it."),
        Event(author = "other_agent", content = modelMessage(code, result)),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(2, contents.size)
    assertEquals(listOf(Part(text = "For context:"), code, result), contents[1].parts)
  }

  // A summarizer often runs without history, so another agent's code-only event must start its
  // turn rather than be skipped for the user's request before it.
  @Test
  fun rewrite_includeContentsNone_startsTheTurnOnOtherAgentCode() {
    val code = Part(executableCode = ExecutableCode(code = "print(1)", language = Language.PYTHON))
    val result =
      Part(codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "1"))
    val events =
      listOf(
        userEvent("Run it."),
        Event(author = "other_agent", content = modelMessage(code, result)),
      )

    val contents =
      HistoryRewriterProcessor()
        .rewrite(
          events,
          agentName = "agent",
          currentBranch = null,
          includeContents = IncludeContents.NONE,
        )

    assertEquals(1, contents.size)
    assertEquals(listOf(Part(text = "For context:"), code, result), contents[0].parts)
  }

  // The model needs its own code and its result back on the next request, so each counts as
  // content even when it is the only part of its event.
  @Test
  fun rewrite_ownCodeExecution_isKept() {
    val code = Part(executableCode = ExecutableCode(code = "print(1)", language = Language.PYTHON))
    val result =
      Part(codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "1"))
    val events = listOf(userEvent("Run it."), modelPartEvent(code), modelPartEvent(result))

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(listOf(code, result), contents.drop(1).flatMap { it.parts })
  }

  // A signature carrier is visible but has nothing to narrate, so it must not start the current
  // turn: doing so truncates history at an event that then contributes nothing, leaving no request.
  @Test
  fun rewrite_includeContentsNone_doesNotStartTheTurnOnASignatureOnlyEvent() {
    val events =
      listOf(
        userEvent("Real question."),
        modelPartEvent(Part(thoughtSignature = byteArrayOf(7, 7, 7)), author = "other_agent"),
      )

    val contents =
      HistoryRewriterProcessor()
        .rewrite(
          events,
          agentName = "agent",
          currentBranch = null,
          includeContents = IncludeContents.NONE,
        )

    assertEquals(1, contents.size)
    assertEquals("Real question.", contents[0].parts[0].text)
  }

  // A saveLiveBlob recording is an internal artifact:// reference that no model can resolve.
  @Test
  fun rewrite_liveRecordingReferences_areLeftOut() {
    fun recording(file: String, mimeType: String = "audio/pcm") =
      Part(
        fileData =
          FileData(fileUri = "artifact://app/user/session/_adk_live/$file#0", mimeType = mimeType)
      )
    fun user(part: Part) =
      Event(author = "user", content = Content(role = Role.USER, parts = listOf(part)))
    val events =
      listOf(
        userEvent("Book a table."),
        user(recording("adk_live_audio_storage_input_1.pcm")),
        user(recording("adk_live_visual_storage_input_visual_1.zip", "application/zip")),
        modelPartEvent(recording("adk_live_audio_storage_output_1.pcm"), "other_agent"),
        modelPartEvent(recording("adk_live_audio_storage_output_1.pcm"), "agent"),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(
      listOf("Book a table."),
      contents.flatMap { content -> content.parts.map { it.text } },
    )
  }

  // The signature carrier the aggregator emits carries no text to attribute, so the other-agent
  // path must not narrate a bare "said:" for it and keep the event alive on that alone.
  @Test
  fun rewrite_emptyTextSignaturePartFromOtherAgent_isNotNarrated() {
    val events =
      listOf(
        userEvent("Summarize the video."),
        modelPartEvent(Part(text = "", thoughtSignature = byteArrayOf(7, 7, 7)), "other_agent"),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(1, contents.size)
    assertEquals("Summarize the video.", contents[0].parts[0].text)
  }

  @Test
  fun rewrite_whitespaceOnlyTextFromCurrentAgent_isKept() {
    val events = listOf(userEvent("a"), modelPartEvent(Part(text = "   ")), userEvent("b"))

    assertEquals(listOf("user" to "a", "model" to "   ", "user" to "b"), turns(rewrite(events)))
  }

  // Whitespace-only text has nothing to attribute, so the carrier is not narrated as "said:".
  @Test
  fun rewrite_blankTextSignaturePartFromOtherAgent_isNotNarrated() {
    val events =
      listOf(
        userEvent("Summarize the video."),
        modelPartEvent(Part(text = "   ", thoughtSignature = byteArrayOf(7, 7, 7)), "other_agent"),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(1, contents.size)
    assertEquals("Summarize the video.", contents[0].parts[0].text)
  }

  // Another agent's reasoning belongs to that agent and is never narrated: only the answer text
  // beside it may be attributed.
  @Test
  fun rewrite_thoughtTextFromOtherAgent_isNotNarrated() {
    val events =
      listOf(
        userEvent("Where is it?"),
        Event(
          author = "other_agent",
          content =
            modelMessage(
              Part(text = "Let me check the map.", thought = true),
              Part(text = "Paris."),
            ),
        ),
      )

    val contents =
      HistoryRewriterProcessor().rewrite(events, agentName = "agent", currentBranch = null)

    assertEquals(2, contents.size)
    assertEquals(
      listOf("For context:", "[other_agent] said: Paris."),
      contents[1].parts.map { it.text },
    )
  }

  // A live session stores what was said as transcriptions only, and a new session replays them.
  @Test
  fun rewrite_transcriptionOnlyEvents_becomeUserAndModelText() {
    val events = listOf(heard("My name "), heard("is Ada."), spoken("Hi "), spoken("Ada!"))

    assertEquals(listOf("user" to "My name is Ada.", "model" to "Hi Ada!"), turns(rewrite(events)))
  }

  @Test
  fun rewrite_typedAndSpokenTurns_keepTheirOrder() {
    val events =
      listOf(
        userEvent("Hello."),
        modelPartEvent(Part(text = "Hi, who is this?")),
        heard("It is Ada."),
        spoken("Nice to meet you, "),
        spoken("Ada."),
        userEvent("What is my name?"),
      )

    assertEquals(
      listOf(
        "user" to "Hello.",
        "model" to "Hi, who is this?",
        "user" to "It is Ada.",
        "model" to "Nice to meet you, Ada.",
        "user" to "What is my name?",
      ),
      turns(rewrite(events)),
    )
  }

  @Test
  fun rewrite_alternatingSpokenTurns_staySeparate() {
    val events = listOf(heard("a"), spoken("b"), heard("c"), spoken("d"))

    assertEquals(
      listOf("user" to "a", "model" to "b", "user" to "c", "model" to "d"),
      turns(rewrite(events)),
    )
  }

  @Test
  fun rewrite_inputThenOutputChunkFromOneAuthor_stayApart() {
    val events =
      listOf(heard("a"), Event(author = "user", outputTranscription = Transcription("b")))

    assertEquals(listOf("user" to "a", "model" to "b"), turns(rewrite(events)))
  }

  @Test
  fun rewrite_spokenRunsSplitByATypedTurn_stayApart() {
    val events = listOf(heard("a"), userEvent("typed"), heard("b"))

    assertEquals(listOf("user" to "a", "user" to "typed", "user" to "b"), turns(rewrite(events)))
  }

  @Test
  fun rewrite_runBeforeAnEventWithContent_isFlushedFirst() {
    // The event with content is kept as is, so the run before it must not carry over past it.
    val typed =
      Event(
        author = "user",
        content = userMessage("typed"),
        inputTranscription = Transcription("x"),
      )
    val events = listOf(heard("a"), typed, heard("b"))

    assertEquals(listOf("user" to "a", "user" to "typed", "user" to "b"), turns(rewrite(events)))
  }

  @Test
  fun rewrite_eventWithContentAndTranscription_keepsOnlyItsContent() {
    val event =
      Event(
        author = "user",
        content = userMessage("typed"),
        inputTranscription = Transcription("x"),
      )

    assertEquals(listOf("user" to "typed"), turns(rewrite(listOf(event))))
  }

  @Test
  fun rewrite_emptyChunkInsideRun_doesNotSplitIt() {
    val noText = Event(author = "user", inputTranscription = Transcription())
    val events = listOf(heard("My "), heard(""), noText, heard("name."))

    assertEquals(listOf("user" to "My name."), turns(rewrite(events)))
  }

  @Test
  fun rewrite_emptyTranscription_isDropped() {
    val events = listOf(heard(""), userEvent("Hello."))

    assertEquals(listOf("user" to "Hello."), turns(rewrite(events)))
  }

  @Test
  fun rewrite_otherAgentsSpokenReply_isPresentedAsContext() {
    val events =
      listOf(
        heard("Is it sunny?"),
        spoken("Yes, ", author = "weather_agent"),
        spoken("sunny.", author = "weather_agent"),
      )

    val contents = rewrite(events, agentName = "router")

    assertEquals(
      listOf(
        "user" to listOf("Is it sunny?"),
        "user" to listOf("For context:", "[weather_agent] said: Yes, sunny."),
      ),
      contents.map { content -> content.role to content.parts.map { it.text } },
    )
  }

  @Test
  fun rewrite_spokenRepliesFromTwoAgents_stayAttributedToEach() {
    val events =
      listOf(
        heard("Weather and time?"),
        spoken("Sunny.", author = "weather_agent"),
        spoken("Noon.", author = "clock_agent"),
      )

    val contents = rewrite(events, agentName = "router")

    assertEquals(
      listOf(
        listOf("Weather and time?"),
        listOf("For context:", "[weather_agent] said: Sunny."),
        listOf("For context:", "[clock_agent] said: Noon."),
      ),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_keepsTheWholeSpokenRun() {
    val events =
      listOf(
        userEvent("Earlier question."),
        modelPartEvent(Part(text = "Earlier answer.")),
        heard("My name "),
        heard("is Ada."),
      )

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "My name is Ada."), turns(contents))
  }

  @Test
  fun rewrite_includeContentsNone_keepsAnotherAgentsWholeSpokenRun() {
    val events =
      listOf(
        userEvent("Is it sunny?"),
        spoken("Yes, ", author = "weather_agent"),
        spoken("sunny.", author = "weather_agent"),
      )

    val contents = rewrite(events, agentName = "router", includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(listOf("For context:", "[weather_agent] said: Yes, sunny.")),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_otherAgentsSpokenRunWithThoughts_startsTheTurn() {
    fun chunk(text: String) =
      Event(
        author = "weather_agent",
        content = modelMessage(Part(text = "Look it up.", thought = true)),
        outputTranscription = Transcription(text),
      )
    val events = listOf(userEvent("Is it sunny?"), chunk("Yes, "), chunk("sunny."))

    val contents = rewrite(events, agentName = "router", includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(listOf("For context:", "[weather_agent] said: Yes, sunny.")),
      texts(contents),
    )
  }

  // Call ids come from the whole session, so an earlier call still hides its tool's messages.
  @Test
  fun rewrite_includeContentsNone_toolEventWhoseCallCameBeforeTheTurn_staysOut() {
    val events =
      listOf(
        userEvent("Watch GOOG."),
        Event(author = "agent", content = modelFunctionCall("monitor", id = "c1")),
        userEvent("And AAPL?"),
        Event(author = "agent", branch = "monitor@c1", content = userMessage("watching")),
      )

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "And AAPL?"), turns(contents))
  }

  @Test
  fun rewrite_includeContentsNone_trailingEmptyChunk_keepsTheTurn() {
    val events = listOf(heard("Hello."), heard(""))

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "Hello."), turns(contents))
  }

  @Test
  fun rewrite_compactionEndingInsideASpokenRun_keepsOnlyTheUncoveredChunks() {
    val events =
      listOf(
        heard("one ", timestamp = 100L),
        heard("two", timestamp = 200L),
        compactionEvent(startTs = 100L, endTs = 150L, summary = "SUM"),
      )

    assertEquals(listOf("model" to "SUM", "user" to "two"), turns(rewrite(events)))
  }

  @Test
  fun rewrite_otherAgentsCompactedLongRunningCall_isRecoveredAndNarrated() {
    val call =
      Event(
        author = "weather_agent",
        content = modelFunctionCall("lookup", id = "c1"),
        longRunningToolIds = setOf("c1"),
        timestamp = 100L,
      )
    val response =
      Event(
        author = "weather_agent",
        content = userFunctionResponse("lookup", "c1"),
        timestamp = 200L,
      )
    val events =
      listOf(call, compactionEvent(startTs = 100L, endTs = 150L, summary = "SUM"), response)

    val contents = rewrite(events, agentName = "router")

    assertEquals(
      listOf(
        listOf("SUM"),
        listOf("For context:", "[weather_agent] called tool `lookup` with parameters: {}"),
        listOf("For context:", "[weather_agent] `lookup` tool returned result: {}"),
      ),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_consecutiveUserTurns_keepsOnlyTheLast() {
    val events = listOf(userEvent("Turn 1"), userEvent("Turn 2"))

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "Turn 2"), turns(contents))
  }

  @Test
  fun rewrite_includeContentsNone_otherAgentsTextReplies_keepsOnlyTheLast() {
    val events =
      listOf(
        userEvent("Is it sunny?"),
        modelPartEvent(Part(text = "Checking."), "weather_agent"),
        modelPartEvent(Part(text = "Sunny."), "weather_agent"),
      )

    val contents = rewrite(events, agentName = "router", includeContents = IncludeContents.NONE)

    assertEquals(listOf(listOf("For context:", "[weather_agent] said: Sunny.")), texts(contents))
  }

  @Test
  fun rewrite_includeContentsNone_runWithAnExcludedChunk_staysWhole() {
    val events = listOf(userEvent("Earlier question."), heard("My "), heard(""), heard("name."))

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "My name."), turns(contents))
  }

  @Test
  fun rewrite_emptyContentWithTranscription_isMergedAsTranscription() {
    val event =
      Event(
        author = "user",
        content = Content(role = "user", parts = emptyList()),
        inputTranscription = Transcription(text = "Hi."),
      )

    assertEquals(listOf("user" to "Hi."), turns(rewrite(listOf(event))))
  }

  @Test
  fun rewrite_thoughtOnlyContentWithTranscription_isMergedAsTranscription() {
    val event =
      Event(
        author = "agent",
        content = modelMessage(Part(text = "Greet them.", thought = true)),
        outputTranscription = Transcription(text = "Hello."),
      )

    assertEquals(listOf("model" to "Hello."), turns(rewrite(listOf(event))))
  }

  @Test
  fun rewrite_whitespaceOnlyContentWithTranscription_keepsOnlyItsContent() {
    val event =
      Event(
        author = "agent",
        content = modelMessage(Part(text = "   ")),
        outputTranscription = Transcription(text = "Hello."),
      )

    assertEquals(listOf("model" to "   "), turns(rewrite(listOf(event))))
  }

  @Test
  fun rewrite_spaceChunkBetweenWords_isKept() {
    val events = listOf(heard("Hello"), heard(" "), heard("world."))

    assertEquals(listOf("user" to "Hello world."), turns(rewrite(events)))
  }

  @Test
  fun rewrite_blankSpokenRun_isDropped() {
    val events = listOf(heard("Hi."), spoken(" "), spoken("  "))

    assertEquals(listOf("user" to "Hi."), turns(rewrite(events)))
  }

  @Test
  fun rewrite_includeContentsNone_blankSpokenRun_doesNotBlankTheTurn() {
    val events = listOf(userEvent("Is it sunny?"), spoken("   ", author = "weather_agent"))

    val contents = rewrite(events, agentName = "router", includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "Is it sunny?"), turns(contents))
  }

  // The Live API reads anything after a function response as the model's turn and can stay silent.
  @Test
  fun rewrite_ownLiveToolCallAndResponse_areNarratedAsContext() {
    val events =
      listOf(
        Event(author = "user", content = userMessage("Book a table."), liveSessionId = "s1"),
        Event(
          author = "agent",
          content = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "b"), "c1"),
          liveSessionId = "s1",
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("transfer_to_agent", "c1"),
          liveSessionId = "s1",
        ),
      )

    assertEquals(
      listOf(
        "user" to listOf("Book a table."),
        "user" to
          listOf(
            "For context:",
            "[agent] called tool `transfer_to_agent` with parameters: {\"agent_name\":\"b\"}",
          ),
        "user" to listOf("For context:", "[agent] `transfer_to_agent` tool returned result: {}"),
      ),
      rewrite(events).map { content -> content.role to content.parts.map { it.text } },
    )
  }

  @Test
  fun rewrite_ownToolCallOutsideALiveSession_staysAFunctionCall() {
    val call = Event(author = "agent", content = modelFunctionCall("get_weather", id = "c1"))
    val answer = Event(author = "user", content = userFunctionResponse("get_weather", "c1"))

    val content = rewrite(listOf(call, answer)).first()

    assertEquals(
      "model" to "get_weather",
      content.role to content.parts.single().functionCall?.name,
    )
  }

  @Test
  fun rewrite_ownLiveSpokenTurn_staysModelText() {
    val events =
      listOf(
        Event(author = "user", inputTranscription = Transcription("Hi."), liveSessionId = "s1"),
        Event(author = "agent", outputTranscription = Transcription("Hey."), liveSessionId = "s1"),
      )

    assertEquals(listOf("user" to "Hi.", "model" to "Hey."), turns(rewrite(events)))
  }

  @Test
  fun rewrite_includeContentsNone_ownLiveSpokenTurn_doesNotStartTheTurn() {
    val events =
      listOf(
        Event(author = "user", content = userMessage("Book a table."), liveSessionId = "s1"),
        Event(author = "agent", outputTranscription = Transcription("Sure."), liveSessionId = "s1"),
      )

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("user" to "Book a table.", "model" to "Sure."), turns(contents))
  }

  @Test
  fun rewrite_otherAgentsLiveSpokenReply_isPresentedAsContext() {
    val events =
      listOf(
        Event(author = "user", inputTranscription = Transcription("Sunny?"), liveSessionId = "s1"),
        Event(author = "bot", outputTranscription = Transcription("Yes."), liveSessionId = "s1"),
      )

    assertEquals(
      listOf(listOf("Sunny?"), listOf("For context:", "[bot] said: Yes.")),
      texts(rewrite(events, agentName = "router")),
    )
  }

  // Narrating a call must take its result along, or the result is left with nothing to pair with.
  @Test
  fun rewrite_resultForANarratedLiveCall_isNarratedToo() {
    val events =
      listOf(
        userEvent("Look it up."),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", id = "c1"),
          longRunningToolIds = setOf("c1"),
          liveSessionId = "s1",
        ),
        Event(author = "user", content = userFunctionResponse("lookup", "c1")),
      )

    assertEquals(
      listOf(
        listOf("Look it up."),
        listOf("For context:", "[agent] called tool `lookup` with parameters: {}"),
        listOf("For context:", "[user] `lookup` tool returned result: {}"),
      ),
      texts(rewrite(events)),
    )
  }

  @Test
  fun rewrite_userResultForAnotherAgentsCall_isNarrated() {
    val events =
      listOf(
        userEvent("Look it up."),
        Event(author = "weather", content = modelFunctionCall("lookup", id = "c1")),
        Event(author = "user", content = userFunctionResponse("lookup", "c1")),
      )

    assertEquals(
      listOf(
        listOf("Look it up."),
        listOf("For context:", "[weather] called tool `lookup` with parameters: {}"),
        listOf("For context:", "[user] `lookup` tool returned result: {}"),
      ),
      texts(rewrite(events, agentName = "router")),
    )
  }

  @Test
  fun rewrite_includeContentsNone_ownLiveTransfer_doesNotStartTheTurn() {
    val events =
      listOf(
        Event(author = "user", content = userMessage("Book a table."), liveSessionId = "s1"),
        Event(
          author = "agent",
          content = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "b"), "t1"),
          liveSessionId = "s1",
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("transfer_to_agent", "t1"),
          actions = EventActions(transferToAgent = "b"),
          liveSessionId = "s1",
        ),
      )

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(
        listOf("Book a table."),
        listOf(
          "For context:",
          "[agent] called tool `transfer_to_agent` with parameters: {\"agent_name\":\"b\"}",
        ),
        listOf("For context:", "[agent] `transfer_to_agent` tool returned result: {}"),
      ),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_otherAgentsTransfer_doesNotStartTheTurn() {
    val call = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "booking"), "t1")
    val events =
      listOf(
        userEvent("Book a table."),
        Event(author = "router", content = call),
        Event(
          author = "router",
          content = userFunctionResponse("transfer_to_agent", "t1"),
          actions = EventActions(transferToAgent = "booking"),
        ),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(
        listOf("Book a table."),
        listOf(
          "For context:",
          "[router] called tool `transfer_to_agent` with parameters: {\"agent_name\":\"booking\"}",
        ),
        listOf("For context:", "[router] `transfer_to_agent` tool returned result: {}"),
      ),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_otherAgentsSpeechBeforeItsTransfer_doesNotStartTheTurn() {
    val call = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "booking"), "t1")
    val events =
      listOf(
        heard("Book a table."),
        spoken("One moment.", author = "router"),
        Event(author = "router", content = call),
        Event(
          author = "router",
          content = userFunctionResponse("transfer_to_agent", "t1"),
          actions = EventActions(transferToAgent = "booking"),
        ),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(
        listOf("Book a table."),
        listOf("For context:", "[router] said: One moment."),
        listOf(
          "For context:",
          "[router] called tool `transfer_to_agent` with parameters: {\"agent_name\":\"booking\"}",
        ),
        listOf("For context:", "[router] `transfer_to_agent` tool returned result: {}"),
      ),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_otherAgentsSpeechAfterItsTransfer_doesNotStartTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", content = modelFunctionCall("route", id = "r1")),
        heard("For two."),
        Event(
          author = "router",
          content = userFunctionResponse("route", "r1"),
          actions = EventActions(transferToAgent = "booking"),
        ),
        spoken("Sure, one moment.", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf("For two."), texts(contents).first())
    assertEquals(listOf("For context:", "[router] said: Sure, one moment."), texts(contents).last())
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterAContentlessTransfer_doesNotStartTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", actions = EventActions(transferToAgent = "booking")),
        spoken("Sure, one moment.", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf("Book a table."), texts(contents).first())
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterATransferAndAnotherBranchsEvent_doesNotStartTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", content = modelFunctionCall("monitor", id = "c1")),
        heard("For two."),
        Event(author = "router", actions = EventActions(transferToAgent = "booking")),
        // A background tool's own event, which the booking agent's context leaves out.
        Event(author = "monitor_node", branch = "monitor@c1", content = userMessage("watching")),
        spoken("Sure, one moment.", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf("For two."), texts(contents).first())
    assertEquals(listOf("For context:", "[router] said: Sure, one moment."), texts(contents).last())
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterATransferAndUserInput_doesNotStartTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", content = modelFunctionCall("route", id = "r1")),
        Event(
          author = "router",
          content = userFunctionResponse("route", "r1"),
          actions = EventActions(transferToAgent = "booking"),
        ),
        heard("Hurry."),
        spoken("Sure, one moment.", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf("Hurry."), texts(contents).first())
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterItsOwnContentFollowsATransfer_startsTheTurn() {
    val call = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "booking"), "t1")
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", content = call),
        // The transfer failed, so the router answers on its own.
        Event(author = "router", content = userFunctionResponse("transfer_to_agent", "t1")),
        spoken("Sorry, I cannot book that.", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(listOf("For context:", "[router] said: Sorry, I cannot book that.")),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterATransferInAnotherScope_startsTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        // A same-named agent's transfer in another isolation scope, not the speaker's own.
        Event(
          author = "router",
          actions = EventActions(transferToAgent = "booking"),
          isolationScope = "job-1",
        ),
        spoken("Anything else?", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf(listOf("For context:", "[router] said: Anything else?")), texts(contents))
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterATransferOnAnotherBranch_startsTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        // A same-named agent's transfer on another branch, not the speaker's own.
        Event(
          author = "router",
          actions = EventActions(transferToAgent = "booking"),
          branch = "flow.router",
        ),
        spoken("Anything else?", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf(listOf("For context:", "[router] said: Anything else?")), texts(contents))
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterAnotherAgentFollowsATransfer_startsTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", actions = EventActions(transferToAgent = "booking")),
        spoken("Booked.", author = "booking"),
        spoken("Anything else?", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf(listOf("For context:", "[router] said: Anything else?")), texts(contents))
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterAContentlessTransferBack_startsTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", actions = EventActions(transferToAgent = "booking")),
        // A callback hands control back with no content.
        Event(author = "booking", actions = EventActions(transferToAgent = "router")),
        spoken("Anything else?", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf(listOf("For context:", "[router] said: Anything else?")), texts(contents))
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterItsTransferIsPassedOn_doesNotStartTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", actions = EventActions(transferToAgent = "booking")),
        // The booking agent passes control on with no content, not back to the router.
        Event(author = "booking", actions = EventActions(transferToAgent = "billing")),
        spoken("One moment.", author = "router"),
      )

    val contents = rewrite(events, agentName = "billing", includeContents = IncludeContents.NONE)

    assertEquals(listOf("Book a table."), texts(contents).first())
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterAnUnansweredTransferCall_startsTheTurn() {
    val call = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "booking"), "t1")
    val events =
      listOf(
        heard("Book a table."),
        // No response answers the call, so no transfer happened.
        Event(author = "router", content = call),
        spoken("Sorry, I cannot book that.", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(listOf("For context:", "[router] said: Sorry, I cannot book that.")),
      texts(contents),
    )
  }

  @Test
  fun rewrite_includeContentsNone_speechAfterItsOwnContentFollowsACompletedTransfer_startsTheTurn() {
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", actions = EventActions(transferToAgent = "booking")),
        // The router replies on its own after the transfer, so its later speech is a new reply.
        Event(author = "router", content = modelMessage("We are closed today.")),
        spoken("Anything else?", author = "router"),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf(listOf("For context:", "[router] said: Anything else?")), texts(contents))
  }

  @Test
  fun rewrite_includeContentsNone_speechBetweenItsTransferCallAndResponse_doesNotStartTheTurn() {
    val call = modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "booking"), "t1")
    val events =
      listOf(
        heard("Book a table."),
        Event(author = "router", content = call),
        spoken("One moment.", author = "router"),
        Event(
          author = "router",
          content = userFunctionResponse("transfer_to_agent", "t1"),
          actions = EventActions(transferToAgent = "booking"),
        ),
      )

    val contents = rewrite(events, agentName = "booking", includeContents = IncludeContents.NONE)

    assertEquals(listOf("Book a table."), texts(contents).first())
  }

  // A posted-back result continues its call's turn, even across a later user message.
  @Test
  fun rewrite_includeContentsNone_submittedResult_reachesBackToItsCall() {
    val events =
      listOf(
        userEvent("Look it up."),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", id = "c1"),
          longRunningToolIds = setOf("c1"),
        ),
        userEvent("Any news?"),
        Event(author = "user", content = userFunctionResponse("lookup", "c1")),
      )

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(
      listOf(
        "user" to listOf("Look it up."),
        "model" to listOf("lookup"),
        "user" to listOf("lookup"),
      ),
      contents.map { content ->
        content.role to
          content.parts.map { it.text ?: it.functionCall?.name ?: it.functionResponse?.name }
      },
    )
  }

  // A live stream's final answer is recorded long after the call's first answer.
  @Test
  fun rewrite_streamsFinalAnswer_replacesTheFirstAnswerAndKeepsTheTurnsAfter() {
    val contents = rewrite(callAnsweredAgainAtTheEnd())

    assertEquals(
      listOf("monitor", "stopped", "Watching.", "Tell me a joke.", "Why did the chicken cross?"),
      summaries(contents),
    )
  }

  // As a child after a transfer sees its parent's record, which would otherwise start the turn.
  @Test
  fun rewrite_includeContentsNone_otherAgentsFinalAnswer_doesNotStartTheTurn() {
    val events = callAnsweredAgainAtTheEnd(recordAuthor = "router")

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("Tell me a joke.", "Why did the chicken cross?"), summaries(contents))
  }

  @Test
  fun rewrite_includeContentsNone_finalAnswerToACallInTheTurn_replacesItsAnswer() {
    val events =
      listOf(
        userEvent("Watch gold."),
        Event(author = "agent", content = modelFunctionCall("monitor", id = "c1")),
        Event(author = "agent", content = userFunctionResponse("monitor", "c1", status("pending"))),
        Event(author = "agent", content = modelMessage("Watching.")),
        finalAnswer("monitor", "c1"),
      )

    val contents = rewrite(events, includeContents = IncludeContents.NONE)

    assertEquals(listOf("Watch gold.", "monitor", "stopped", "Watching."), summaries(contents))
  }

  // An unmarked later answer, such as a long-running tool's closing update, continues the call's
  // turn, so the turns in between are dropped.
  @Test
  fun rewrite_unmarkedLaterAnswerToAnAnsweredCall_continuesTheCallsTurn() {
    val contents = rewrite(callAnsweredAgainAtTheEnd(marked = false))

    assertEquals(listOf("monitor", "stopped"), summaries(contents))
  }

  // The kept answers' event ids decide which queued answers a fresh live session drops.
  @Test
  fun rewrite_narratedAnswerALaterAnswerDrops_isNotCollected() {
    val events =
      listOf(
        Event(author = "agent", content = modelFunctionCall("monitor", id = "c1")),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", id = "b1"),
          liveSessionId = "s1",
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("lookup", "b1"),
          liveSessionId = "s1",
        ),
        Event(author = "agent", content = userFunctionResponse("monitor", "c1", status("done"))),
      )
    val answerIds = mutableSetOf<String>()

    val contents =
      HistoryRewriterProcessor()
        .rewrite(events, agentName = "agent", currentBranch = null, answerIds = answerIds)

    assertEquals(listOf("monitor", "done"), summaries(contents))
    assertEquals(setOf(events[3].id), answerIds)
  }

  @Test
  fun rewrite_reusedCallIdWhoseLaterNarratedAnswerIsDropped_collectsOnlyTheKeptAnswers() {
    val events =
      listOf(
        Event(author = "agent", content = modelFunctionCall("old", id = "c1")),
        Event(author = "agent", content = userFunctionResponse("old", "c1", status("earlier"))),
        Event(author = "agent", content = modelFunctionCall("monitor", id = "c2")),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", id = "c1"),
          liveSessionId = "s1",
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("lookup", "c1"),
          liveSessionId = "s1",
        ),
        Event(author = "agent", content = userFunctionResponse("monitor", "c2", status("done"))),
      )
    val answerIds = mutableSetOf<String>()

    val contents =
      HistoryRewriterProcessor()
        .rewrite(events, agentName = "agent", currentBranch = null, answerIds = answerIds)

    assertEquals(listOf("old", "earlier", "monitor", "done"), summaries(contents))
    assertEquals(setOf(events[1].id, events[5].id), answerIds)
  }

  @Test
  fun rewrite_answersMergedIntoOneEvent_collectsEachAnswersEvent() {
    val parallelCall =
      modelMessage(
        Part(functionCall = FunctionCall(name = "first", id = "c1")),
        Part(functionCall = FunctionCall(name = "second", id = "c2")),
      )
    val events =
      listOf(
        Event(author = "agent", content = parallelCall),
        Event(author = "agent", content = userFunctionResponse("first", "c1", status("one"))),
        Event(author = "agent", content = userFunctionResponse("second", "c2", status("two"))),
      )
    val answerIds = mutableSetOf<String>()

    val contents =
      HistoryRewriterProcessor()
        .rewrite(events, agentName = "agent", currentBranch = null, answerIds = answerIds)

    assertEquals(
      listOf("first", "second"),
      contents.last().parts.mapNotNull { it.functionResponse?.name },
    )
    assertEquals(setOf(events[1].id, events[2].id), answerIds)
  }

  private fun callAnsweredAgainAtTheEnd(
    recordAuthor: String = "agent",
    marked: Boolean = true,
  ): List<Event> =
    listOf(
      Event(author = "agent", content = modelFunctionCall("monitor", id = "c1")),
      Event(author = "agent", content = userFunctionResponse("monitor", "c1", status("pending"))),
      Event(author = "agent", content = modelMessage("Watching.")),
      userEvent("Tell me a joke."),
      Event(author = "agent", content = modelMessage("Why did the chicken cross?")),
      finalAnswer("monitor", "c1", author = recordAuthor, marked = marked),
    )

  private fun status(value: String): Map<String, Any?> = mapOf("status" to value)

  /**
   * A live stream's final answer to [id], marked as a live run records it unless [marked] is false.
   */
  private fun finalAnswer(
    name: String,
    id: String,
    author: String = "agent",
    marked: Boolean = true,
  ): Event =
    Event(
      author = author,
      content = userFunctionResponse(name, id, status("stopped")),
      customMetadata = mapOf(OUT_OF_TURN_ANSWER_KEY to true).takeIf { marked },
    )

  /** Each content's single part: its text, called function's name, or answer's status. */
  private fun summaries(contents: List<Content>): List<Any?> = contents.map { content ->
    val part = content.parts.single()
    part.text ?: part.functionCall?.name ?: part.functionResponse?.response?.get("status")
  }

  @Test
  fun rewrite_nodeRun_keepsWhatAnotherLiveNodeHeardButNotTheInputItWasGiven() {
    val otherNode = NodeInfo(path = "wf@1/task@1")
    val heard = Transcription("Heard.")
    val events =
      listOf(
        Event(author = "user", content = userMessage("Given."), nodeInfo = otherNode),
        Event(
          author = "user",
          content = userMessage("Heard."),
          inputTranscription = heard,
          nodeInfo = otherNode,
        ),
      )

    assertEquals(listOf("Heard."), partNames(rewriteAtNode(events)))
  }

  @Test
  fun rewrite_nodeRun_dropsAResponseWithoutAnId() {
    val events =
      listOf(
        userEvent("Look it up."),
        Event(author = "agent", content = modelFunctionCall("lookup")),
        Event(author = "user", content = userFunctionResponse("lookup", id = null)),
      )

    val contents = rewriteAtNode(events)

    assertEquals(listOf("Look it up.", "lookup"), partNames(contents))
  }

  @Test
  fun rewrite_nodeRun_dropsOnlyTheOrphanedResponseOfAnEvent() {
    val answered = Part(functionResponse = FunctionResponse(name = "lookup", id = "c1"))
    val orphaned = Part(functionResponse = FunctionResponse(name = "stale", id = "c2"))
    val events =
      listOf(
        userEvent("Look it up."),
        Event(author = "agent", content = modelFunctionCall("lookup", id = "c1")),
        Event(author = "user", content = userMessage(answered, orphaned)),
      )

    val contents = rewriteAtNode(events)

    assertEquals(listOf("Look it up.", "lookup", "lookup"), partNames(contents))
  }

  @Test
  fun rewrite_emptyCallAndResponseIds_stayPaired() {
    val events =
      listOf(
        userEvent("Start"),
        Event(author = "agent", content = modelFunctionCall("lookup", id = "")),
        Event(author = "user", content = userFunctionResponse("lookup", "")),
      )

    assertEquals(listOf("Start", "lookup", "lookup"), partNames(rewrite(events)))
  }

  @Test
  fun rewrite_unansweredCall_isDroppedButAnsweredAndIdlessCallsStay() {
    val events =
      listOf(
        userEvent("Look it up."),
        Event(author = "agent", content = modelFunctionCall("lookup", id = "c1")),
        Event(author = "user", content = userFunctionResponse("lookup", "c1")),
        Event(author = "agent", content = modelFunctionCall("ghost", id = "c2")),
        Event(author = "agent", content = modelFunctionCall("legacy")),
      )

    assertEquals(listOf("Look it up.", "lookup", "lookup", "legacy"), partNames(rewrite(events)))
  }

  @Test
  fun rewrite_unansweredCallMidHistory_isDropped() {
    val events =
      listOf(
        userEvent("Run slow tool"),
        Event(author = "agent", content = modelFunctionCall("slow_tool", id = "c1")),
        userEvent("Never mind, do this instead"),
      )

    assertEquals(
      listOf("user" to "Run slow tool", "user" to "Never mind, do this instead"),
      turns(rewrite(events)),
    )
  }

  @Test
  fun rewrite_unansweredCallBesideText_keepsTheText() {
    val events =
      listOf(
        userEvent("Hello"),
        modelPartsEvent(Part(text = "Thinking about this..."), callPart("failing_tool", "c1")),
        userEvent("Cancel"),
      )

    assertEquals(
      listOf("user" to "Hello", "model" to "Thinking about this...", "user" to "Cancel"),
      turns(rewrite(events)),
    )
  }

  // A thought alone is never sent, but a signed one is handed back.
  @Test
  fun rewrite_unansweredCallBesideAThought_dropsTheEventUnlessTheThoughtIsSigned() {
    val signed = Part(text = "Signed.", thought = true, thoughtSignature = byteArrayOf(1))
    val events =
      listOf(
        userEvent("Go."),
        modelPartsEvent(Part(text = "Pondering.", thought = true), callPart("a", "c1")),
        modelPartsEvent(signed, callPart("b", "c2")),
      )

    assertEquals(listOf("Go.", "Signed."), partNames(rewrite(events)))
  }

  @Test
  fun rewrite_parallelCalls_dropOnlyTheUnansweredOne() {
    val events =
      listOf(
        userEvent("Check both."),
        modelPartsEvent(callPart("weather", "c1"), callPart("news", "c2")),
        Event(author = "user", content = userFunctionResponse("weather", "c1")),
      )

    assertEquals(listOf("Check both.", "weather", "weather"), partNames(rewrite(events)))
  }

  // Gemini signs only the first call of a parallel turn and rejects the turn without that
  // signature.
  @Test
  fun rewrite_droppedFirstCallOfAParallelTurn_handsItsSignatureToTheNextCallKept() {
    val signature = byteArrayOf(1, 2, 3)
    val signedCall =
      Part(
        functionCall = FunctionCall(name = "check", args = emptyMap(), id = "c1"),
        thoughtSignature = signature,
      )
    val answers =
      userFunctionResponse("ship", "c2").parts + userFunctionResponse("track", "c3").parts
    val events =
      listOf(
        userEvent("Check and ship."),
        modelPartsEvent(
          signedCall,
          Part(text = "Checking."),
          callPart("ship", "c2"),
          callPart("track", "c3"),
        ),
        Event(author = "user", content = Content(role = Role.USER, parts = answers)),
      )

    val parts = rewrite(events).flatMap { it.parts }
    val calls = parts.filter { it.functionCall != null }

    assertNull(parts.single { it.text == "Checking." }.thoughtSignature)
    assertEquals(listOf("ship", "track"), calls.map { it.functionCall?.name })
    assertContentEquals(signature, calls[0].thoughtSignature)
    assertNull(calls[1].thoughtSignature)
  }

  @Test
  fun rewrite_droppedSignedCalls_carryOnlyTheFirstSignatureAndKeepAKeptCallsOwn() {
    val first = byteArrayOf(1)
    val own = byteArrayOf(2)
    fun signedCall(name: String, id: String, signature: ByteArray) =
      Part(
        functionCall = FunctionCall(name = name, args = emptyMap(), id = id),
        thoughtSignature = signature,
      )
    val events =
      listOf(
        userEvent("Go."),
        modelPartsEvent(
          signedCall("empty", "c0", byteArrayOf()),
          signedCall("a", "c1", first),
          signedCall("b", "c2", byteArrayOf(3)),
          callPart("u", "c3"),
          signedCall("c", "c4", byteArrayOf()),
        ),
        Event(author = "user", content = userFunctionResponse("c", "c4")),
        modelPartsEvent(signedCall("d", "c5", first), signedCall("e", "c6", own)),
        Event(author = "user", content = userFunctionResponse("e", "c6")),
      )

    val calls = rewrite(events).flatMap { it.parts }.filter { it.functionCall != null }

    assertEquals(listOf("c", "e"), calls.map { it.functionCall?.name })
    assertContentEquals(first, calls[0].thoughtSignature)
    assertContentEquals(own, calls[1].thoughtSignature)
  }

  @Test
  fun rewrite_pendingLongRunningCalls_stayWhileAnUnansweredOneIsDropped() {
    val events =
      listOf(
        longRunningCall("long_tool", "lr_1"),
        longRunningCall("request_euc", "auth_1"),
        longRunningCall("request_confirmation", "confirm_1"),
        Event(author = "agent", content = modelFunctionCall("ghost", id = "orphan_99")),
        userEvent("interleaved message"),
      )

    assertEquals(
      listOf("long_tool", "request_euc", "request_confirmation", "interleaved message"),
      partNames(rewrite(events)),
    )
  }

  // Dropped before the rearranging, the trailing call would leave c1's answer last to be moved.
  @Test
  fun rewrite_trailingUnansweredCall_keepsTheTurnsBeforeTheLatestAnswer() {
    val events =
      listOf(
        userEvent("start async tool"),
        Event(author = "agent", content = modelFunctionCall("async_tool", id = "c1")),
        userEvent("while waiting, tell me a joke"),
        Event(author = "agent", content = modelMessage("Why did the chicken cross the road?")),
        Event(author = "user", content = userFunctionResponse("async_tool", "c1", status("done"))),
        Event(author = "agent", content = modelFunctionCall("interrupted_tool", id = "c2")),
      )

    assertEquals(
      listOf(
        "start async tool",
        "async_tool",
        "done",
        "while waiting, tell me a joke",
        "Why did the chicken cross the road?",
      ),
      summaries(rewrite(events)),
    )
  }

  @Test
  fun rewrite_compactedHistoryWithAnUnansweredCall_dropsTheCall() {
    val call = modelFunctionCall("tool", id = "unanswered-call-1")
    val events =
      listOf(
        userEvent("e1", timestamp = 1L),
        Event(author = "agent", content = call, timestamp = 2L),
        userEvent("e3", timestamp = 3L),
        compactionEvent(startTs = 1L, endTs = 1L, summary = "Summary safe prefix"),
      )

    assertEquals(listOf("Summary safe prefix", "e3"), partNames(rewrite(events)))
  }

  // Narration comes first, so a live session's call is context, not a call left unanswered.
  @Test
  fun rewrite_unansweredCallFromALiveSession_staysNarrated() {
    val events =
      listOf(
        userEvent("Look it up."),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", id = "c1"),
          liveSessionId = "s1",
        ),
      )

    assertEquals(
      listOf(
        listOf("Look it up."),
        listOf("For context:", "[agent] called tool `lookup` with parameters: {}"),
      ),
      texts(rewrite(events)),
    )
  }

  // A live run's background call may still be answered; a call stopped with it never will be.
  @Test
  fun rewrite_keptCallIds_keepOnlyTheirOwnUnansweredCalls() {
    val events =
      listOf(
        userEvent("Look both up."),
        modelPartsEvent(callPart("running", "b1"), callPart("stopped", "b2")),
      )

    val contents =
      HistoryRewriterProcessor()
        .rewrite(events, agentName = "agent", currentBranch = null, keptCallIds = setOf("b1"))

    assertEquals(listOf("Look both up.", "running"), partNames(contents))
  }

  @Test
  fun rewrite_outOfTurnAnswerAfterLaterTurns_keepsItsCall() {
    val events =
      listOf(
        Event(author = "agent", content = modelFunctionCall("monitor", id = "c1")),
        userEvent("Tell me a joke."),
        Event(author = "agent", content = modelMessage("Why did the chicken cross?")),
        finalAnswer("monitor", "c1"),
      )

    assertEquals(
      listOf("monitor", "stopped", "Tell me a joke.", "Why did the chicken cross?"),
      summaries(rewrite(events)),
    )
  }

  @Test
  fun rewrite_answerToAnEarlierCallBeforeTheLatestAnswer_staysWithItsCall() {
    val events =
      listOf(
        userEvent("Approve it."),
        Event(author = "agent", content = modelFunctionCall("approve", id = "c1")),
        userEvent("Now the task."),
        Event(author = "agent", content = modelFunctionCall("worker", id = "c2")),
        Event(author = "user", content = userFunctionResponse("approve", "c1")),
        Event(author = "user", content = userFunctionResponse("worker", "c2")),
      )

    val contents = rewrite(events)

    assertEquals(
      listOf("Approve it.", "approve", "approve", "Now the task.", "worker", "worker"),
      partNames(contents),
    )
  }

  @Test
  fun rewrite_reusedCallIdWithoutCompaction_pairsEachCallWithItsOwnResponse() {
    val events =
      listOf(
        userEvent("Turn 1"),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", args = mapOf("step" to 1), id = "call_807"),
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("lookup", "call_807", status("turn-1")),
        ),
        Event(author = "agent", content = modelMessage("Done 1.")),
        userEvent("Turn 2"),
        Event(
          author = "agent",
          content = modelFunctionCall("lookup", args = mapOf("step" to 2), id = "call_807"),
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("lookup", "call_807", status("turn-2")),
        ),
        Event(author = "agent", content = modelMessage("Done 2.")),
      )

    val contents = rewrite(events)

    assertEquals(
      listOf("Turn 1", "lookup", "turn-1", "Done 1.", "Turn 2", "lookup", "turn-2", "Done 2."),
      summaries(contents),
    )
    assertEquals(mapOf("step" to 1), contents[1].parts.single().functionCall?.args)
    assertEquals(mapOf("step" to 2), contents[5].parts.single().functionCall?.args)
  }

  @Test
  fun rewrite_reusedCallIdWithoutCompaction_keepsLastUpdatePerCall() {
    val events =
      listOf(
        userEvent("Turn 1"),
        Event(author = "agent", content = modelFunctionCall("monitor", id = "call_807")),
        Event(
          author = "agent",
          content = userFunctionResponse("monitor", "call_807", status("pending-1")),
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("monitor", "call_807", status("done-1")),
        ),
        userEvent("Turn 2"),
        Event(author = "agent", content = modelFunctionCall("monitor", id = "call_807")),
        Event(
          author = "agent",
          content = userFunctionResponse("monitor", "call_807", status("pending-2")),
        ),
        Event(
          author = "agent",
          content = userFunctionResponse("monitor", "call_807", status("done-2")),
        ),
        userEvent("Turn 3"),
      )

    val contents = rewrite(events)

    assertEquals(
      listOf("Turn 1", "monitor", "done-1", "Turn 2", "monitor", "done-2", "Turn 3"),
      summaries(contents),
    )
  }

  @Test
  fun rewrite_responsePrecedingItsCall_dropsTheResponseAndTheUnansweredCall() {
    val events =
      listOf(
        userEvent("Start"),
        Event(
          author = "agent",
          content = userFunctionResponse("lookup", "call_807", status("early")),
        ),
        Event(author = "agent", content = modelFunctionCall("lookup", id = "call_807")),
        userEvent("Follow up"),
      )

    val contents = rewrite(events)

    assertEquals(listOf("Start", "Follow up"), summaries(contents))
  }

  @Test
  fun rewrite_strandedAnswerWhoseIdALaterCallReuses_isDroppedOnEveryPath() {
    val events =
      windowWithStrandedAnswer(
        Event(author = "agent", content = modelFunctionCall("fleet_summary", id = "call_807")),
        userEvent("Cancel that"),
      )

    val expected = listOf("Turn 1 done", "Turn 2", "Cancel that")
    assertEquals(expected, partNames(rewrite(events)))
    assertEquals(expected, partNames(rewriteAtNode(events)))
  }

  @Test
  fun rewrite_strandedAnswer_pendingLongRunningCallReusingItsIdStaysUnanswered() {
    val events = windowWithStrandedAnswer(longRunningCall("fleet_summary", "call_807"))

    val expected = listOf("Turn 1 done", "Turn 2", "fleet_summary")
    assertEquals(expected, partNames(rewrite(events)))
    assertEquals(expected, partNames(rewriteAtNode(events)))
  }

  @Test
  fun rewrite_strandedAnswer_laterCallReusingItsIdKeepsItsOwnAnswer() {
    val events =
      windowWithStrandedAnswer(
        Event(author = "agent", content = modelFunctionCall("fleet_summary", id = "call_807")),
        Event(
          author = "agent",
          content = userFunctionResponse("fleet_summary", "call_807", status("fleet-ok")),
        ),
      )

    val expected = listOf("Turn 1 done", "Turn 2", "fleet_summary", "fleet-ok")
    assertEquals(expected, summaries(rewrite(events)))
    assertEquals(expected, summaries(rewriteAtNode(events)))
  }

  /**
   * A loaded window whose first event answers `site_posture` call `call_807`, which the window
   * leaves out, followed by [rest].
   */
  private fun windowWithStrandedAnswer(vararg rest: Event): List<Event> =
    listOf(
      Event(
        author = "agent",
        content = userFunctionResponse("site_posture", "call_807", status("old-site")),
      ),
      Event(author = "agent", content = modelMessage("Turn 1 done")),
      userEvent("Turn 2"),
    ) + rest

  @Test
  fun rewrite_compaction_reusedCallIdAcrossTurns_pairsWithLatestPrecedingCall() {
    val call1 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(
              functionCall =
                FunctionCall(name = "lookup", args = mapOf("turn" to 1), id = "call_1"),
              thoughtSignature = "sig-1".encodeToByteArray(),
            )
          ),
        longRunningToolIds = setOf("call_1"),
        timestamp = 100L,
      )
    val response1 =
      Event(
        author = "agent",
        content = userFunctionResponse("lookup", "call_1", status("turn-1-done")),
        timestamp = 110L,
      )
    val call2 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(
              functionCall =
                FunctionCall(name = "lookup", args = mapOf("turn" to 2), id = "call_1"),
              thoughtSignature = "sig-2".encodeToByteArray(),
            )
          ),
        longRunningToolIds = setOf("call_1"),
        timestamp = 120L,
      )
    val response2Pending =
      Event(
        author = "agent",
        content = userFunctionResponse("lookup", "call_1", status("pending")),
        timestamp = 130L,
      )
    val compaction = compactionEvent(startTs = 100L, endTs = 130L, summary = "SUM")
    val response2Final =
      Event(
        author = "user",
        content = userFunctionResponse("lookup", "call_1", status("turn-2-done")),
        timestamp = 200L,
      )

    val contents =
      rewrite(listOf(call1, response1, call2, response2Pending, compaction, response2Final))

    assertEquals(listOf("SUM", "lookup", "turn-2-done"), summaries(contents))
    val recoveredCallPart = contents[1].parts.single()
    assertEquals(mapOf("turn" to 2), recoveredCallPart.functionCall?.args)
    assertContentEquals("sig-2".encodeToByteArray(), recoveredCallPart.thoughtSignature)
  }

  @Test
  fun rewrite_compaction_reusedCallIdWhenOlderCallSurvivesCompaction_recoversCompactedCall() {
    val call1 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(
              functionCall =
                FunctionCall(name = "lookup", args = mapOf("turn" to 1), id = "call_1"),
              thoughtSignature = "sig-1".encodeToByteArray(),
            )
          ),
        longRunningToolIds = setOf("call_1"),
        timestamp = 100L,
      )
    val response1 =
      Event(
        author = "agent",
        content = userFunctionResponse("lookup", "call_1", status("turn-1-done")),
        timestamp = 110L,
      )
    val call2 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(
              functionCall =
                FunctionCall(name = "lookup", args = mapOf("turn" to 2), id = "call_1"),
              thoughtSignature = "sig-2".encodeToByteArray(),
            )
          ),
        longRunningToolIds = setOf("call_1"),
        timestamp = 120L,
      )
    val response2Pending =
      Event(
        author = "agent",
        content = userFunctionResponse("lookup", "call_1", status("pending")),
        timestamp = 130L,
      )
    // Compaction starts at 120L so call1 and response1 survive outside the compacted range.
    val compaction = compactionEvent(startTs = 120L, endTs = 130L, summary = "SUM")
    val response2Final =
      Event(
        author = "user",
        content = userFunctionResponse("lookup", "call_1", status("turn-2-done")),
        timestamp = 200L,
      )

    val contents =
      rewrite(listOf(call1, response1, call2, response2Pending, compaction, response2Final))

    assertEquals(
      listOf("lookup", "turn-1-done", "SUM", "lookup", "turn-2-done"),
      summaries(contents),
    )
    assertEquals(mapOf("turn" to 1), contents[0].parts.single().functionCall?.args)
    val recoveredCallPart = contents[3].parts.single()
    assertEquals(mapOf("turn" to 2), recoveredCallPart.functionCall?.args)
    assertContentEquals("sig-2".encodeToByteArray(), recoveredCallPart.thoughtSignature)
  }

  @Test
  fun rewrite_compaction_orphanedResponseWithNoCallInHistory_isDropped() {
    val compaction = compactionEvent(startTs = 100L, endTs = 120L, summary = "SUM")
    val orphanedResponse =
      Event(
        author = "user",
        content = userFunctionResponse("ghost_tool", "ghost_1", status("done")),
        timestamp = 200L,
      )

    val contents = rewrite(listOf(compaction, orphanedResponse))

    assertEquals(listOf("SUM"), summaries(contents))
    assertTrue(contents.flatMap { it.parts }.none { it.functionResponse != null })
  }

  @Test
  fun rewrite_orphanedResponseWithAThoughtPart_dropsTheEvent() {
    val events =
      listOf(
        userEvent("Start"),
        Event(
          author = "user",
          content =
            userMessage(
              Part(text = "Thinking.", thought = true),
              Part(functionResponse = FunctionResponse(name = "ghost", id = "ghost_1")),
            ),
        ),
      )

    assertEquals(listOf("Start"), summaries(rewrite(events)))
  }

  @Test
  fun rewrite_compaction_recoveredParallelCallKeepsItsOwnSiblingResultWhenIdReused() {
    val parallelCall1 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(functionCall = FunctionCall(name = "sibling", id = "sib_1")),
            Part(
              functionCall = FunctionCall(name = "lr_tool", id = "lr_1"),
              thoughtSignature = "lr-sig".encodeToByteArray(),
            ),
          ),
        longRunningToolIds = setOf("lr_1"),
        timestamp = 100L,
      )
    val sib1Response =
      Event(
        author = "agent",
        content = userFunctionResponse("sibling", "sib_1", status("turn-1-sib")),
        timestamp = 110L,
      )
    val lr1Pending =
      Event(
        author = "agent",
        content = userFunctionResponse("lr_tool", "lr_1", status("pending")),
        timestamp = 120L,
      )
    val call2ReusingSiblingId =
      Event(
        author = "agent",
        content = modelFunctionCall("sibling", id = "sib_1"),
        timestamp = 130L,
      )
    val sib2Response =
      Event(
        author = "agent",
        content = userFunctionResponse("sibling", "sib_1", status("turn-2-sib")),
        timestamp = 140L,
      )
    val compaction = compactionEvent(startTs = 100L, endTs = 140L, summary = "SUM")
    val lr1Final =
      Event(
        author = "user",
        content = userFunctionResponse("lr_tool", "lr_1", status("lr-done")),
        timestamp = 200L,
      )

    val contents =
      rewrite(
        listOf(
          parallelCall1,
          sib1Response,
          lr1Pending,
          call2ReusingSiblingId,
          sib2Response,
          compaction,
          lr1Final,
        )
      )

    assertEquals(3, contents.size)
    assertEquals("SUM", contents[0].parts.single().text)
    assertEquals(listOf("sib_1", "lr_1"), contents[1].parts.mapNotNull { it.functionCall?.id })
    assertContentEquals(
      "lr-sig".encodeToByteArray(),
      contents[1].parts.first { it.functionCall?.id == "lr_1" }.thoughtSignature,
    )
    assertEquals(
      listOf("sib_1" to "turn-1-sib", "lr_1" to "lr-done"),
      contents[2].parts.mapNotNull { part ->
        part.functionResponse?.let { it.id to it.response["status"] }
      },
    )
  }

  @Test
  fun rewrite_compaction_deduplicatesAndOrdersMergedSiblingResponses() {
    val parallelCall =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(functionCall = FunctionCall(name = "sib_a", id = "sib_a")),
            Part(functionCall = FunctionCall(name = "sib_b", id = "sib_b")),
            Part(functionCall = FunctionCall(name = "lr_tool", id = "lr_1")),
          ),
        longRunningToolIds = setOf("lr_1"),
        timestamp = 100L,
      )
    // Both siblings start pending in one event, then sib_a finishes in a later event. Re-injecting
    // in sourceEvents order keeps sibAResponse after siblingsPending so the real result wins.
    val siblingsPending =
      Event(
        author = "agent",
        content =
          userMessage(
            Part(
              functionResponse =
                FunctionResponse(name = "sib_a", id = "sib_a", response = status("pending"))
            ),
            Part(
              functionResponse =
                FunctionResponse(name = "sib_b", id = "sib_b", response = status("pending"))
            ),
          ),
        timestamp = 110L,
      )
    val sibAResponse =
      Event(
        author = "agent",
        content = userFunctionResponse("sib_a", "sib_a", status("a-done")),
        timestamp = 120L,
      )
    val compaction = compactionEvent(startTs = 100L, endTs = 120L, summary = "SUM")
    val lr1Final =
      Event(
        author = "user",
        content = userFunctionResponse("lr_tool", "lr_1", status("lr-done")),
        timestamp = 200L,
      )

    val contents =
      rewrite(listOf(parallelCall, siblingsPending, sibAResponse, compaction, lr1Final))

    assertEquals(3, contents.size)
    assertEquals(
      listOf("sib_a" to "a-done", "sib_b" to "pending", "lr_1" to "lr-done"),
      contents[2].parts.mapNotNull { part ->
        part.functionResponse?.let { it.id to it.response["status"] }
      },
    )
  }

  @Test
  fun rewrite_compaction_sharedCompactedSiblingResponseAcrossTwoRecoveredCalls_reinjectedOnce() {
    val call1 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(functionCall = FunctionCall(name = "sib_1", id = "sib_1")),
            Part(functionCall = FunctionCall(name = "lr_1", id = "lr_1")),
          ),
        longRunningToolIds = setOf("lr_1"),
        timestamp = 100L,
      )
    val call2 =
      Event(
        author = "agent",
        content =
          modelMessage(
            Part(functionCall = FunctionCall(name = "sib_2", id = "sib_2")),
            Part(functionCall = FunctionCall(name = "lr_2", id = "lr_2")),
          ),
        longRunningToolIds = setOf("lr_2"),
        timestamp = 110L,
      )
    val sharedSiblingResponse =
      Event(
        author = "agent",
        content =
          userMessage(
            Part(
              functionResponse =
                FunctionResponse(name = "sib_1", id = "sib_1", response = status("sib-1-ok"))
            ),
            Part(
              functionResponse =
                FunctionResponse(name = "sib_2", id = "sib_2", response = status("sib-2-ok"))
            ),
          ),
        timestamp = 120L,
      )
    val compaction = compactionEvent(startTs = 100L, endTs = 120L, summary = "SUM")
    val resumeLr1 =
      Event(
        author = "user",
        content = userFunctionResponse("lr_1", "lr_1", status("lr-1-ok")),
        timestamp = 200L,
      )
    val resumeLr2 =
      Event(
        author = "user",
        content = userFunctionResponse("lr_2", "lr_2", status("lr-2-ok")),
        timestamp = 210L,
      )

    val contents =
      rewrite(listOf(call1, call2, sharedSiblingResponse, compaction, resumeLr1, resumeLr2))

    // The shared response is split, so each sibling's answer follows its own call.
    assertEquals(5, contents.size)
    assertEquals("SUM", contents[0].parts.single().text)
    assertEquals(listOf("sib_1", "lr_1"), contents[1].parts.mapNotNull { it.functionCall?.id })
    assertEquals(listOf("sib_1", "lr_1"), contents[2].parts.mapNotNull { it.functionResponse?.id })
    assertEquals(listOf("sib_2", "lr_2"), contents[3].parts.mapNotNull { it.functionCall?.id })
    assertEquals(listOf("sib_2", "lr_2"), contents[4].parts.mapNotNull { it.functionResponse?.id })
  }

  @Test
  fun rewrite_compaction_staleAnswerInASharedSiblingResponse_isNotReinjectedWithAnotherCall() {
    // sib_1 is "pending" in the shared response and "final" in the resume that survived.
    val call1 = parallelCallEvent("sib_1", "lr_1", timestamp = 100L)
    val call2 = parallelCallEvent("sib_2", "lr_2", timestamp = 110L)
    val shared = answersEvent("sib_1" to "pending", "sib_2" to "ok", timestamp = 120L)
    val compaction = compactionEvent(startTs = 100L, endTs = 120L, summary = "SUM")
    val resumeCall1 = answersEvent("sib_1" to "final", "lr_1" to "lr-1-ok", timestamp = 200L)
    val resumeLr2 = answersEvent("lr_2" to "lr-2-ok", timestamp = 210L)

    val contents = rewrite(listOf(call1, call2, shared, compaction, resumeCall1, resumeLr2))

    assertEquals(
      listOf(
        listOf("SUM"),
        listOf("sib_1", "lr_1"),
        listOf("sib_1=final", "lr_1=lr-1-ok"),
        listOf("sib_2", "lr_2"),
        listOf("sib_2=ok", "lr_2=lr-2-ok"),
      ),
      contents.map { content ->
        content.parts.map { part ->
          part.text
            ?: part.functionCall?.id
            ?: part.functionResponse?.let { "${it.id}=${it.response["status"]}" }
        }
      },
    )
  }

  /** A model event calling [siblingId] and the long-running [longRunningId] in parallel. */
  private fun parallelCallEvent(siblingId: String, longRunningId: String, timestamp: Long): Event =
    Event(
      author = "agent",
      content =
        modelMessage(callPart(siblingId, siblingId), callPart(longRunningId, longRunningId)),
      longRunningToolIds = setOf(longRunningId),
      timestamp = timestamp,
    )

  /** A user event answering each call id in [answers] with its status. */
  private fun answersEvent(vararg answers: Pair<String, String>, timestamp: Long): Event =
    Event(
      author = "user",
      content =
        Content(
          role = Role.USER,
          parts =
            answers.map { (id, value) ->
              Part(
                functionResponse = FunctionResponse(name = id, id = id, response = status(value))
              )
            },
        ),
      timestamp = timestamp,
    )

  @Test
  fun rewrite_nonLiveTrailingCallAfterLongRunningPlaceholder_truncatesToResumedAnswer() {
    val events =
      listOf(
        userEvent("start"),
        Event(author = "agent", content = modelFunctionCall("job", id = "lr1")),
        Event(author = "agent", content = userFunctionResponse("job", "lr1", status("pending"))),
        Event(author = "agent", content = modelFunctionCall("helper", id = "h1")),
        Event(author = "agent", content = userFunctionResponse("helper", "h1", status("ok"))),
        Event(author = "agent", content = modelMessage("waiting")),
        Event(author = "user", content = userFunctionResponse("job", "lr1", status("done"))),
      )
    assertEquals(listOf("start", "job", "job"), partNames(rewrite(events)))
  }

  @Test
  fun rewrite_reusedCallIdAcrossUserTurn_truncatesNonLiveAndAvoidsCrossPairingLive() {
    val events =
      listOf(
        userEvent("u1"),
        Event(author = "agent", content = modelFunctionCall("lr", id = "lr1")),
        Event(author = "agent", content = modelFunctionCall("toolA", id = "c1")),
        Event(author = "agent", content = userFunctionResponse("toolA", "c1", status("A"))),
        userEvent("u2"),
        Event(author = "agent", content = modelFunctionCall("toolB", id = "c1")),
        Event(author = "agent", content = userFunctionResponse("toolB", "c1", status("B"))),
        Event(author = "user", content = userFunctionResponse("lr", "lr1", status("done"))),
      )
    assertEquals(listOf("u1", "lr", "lr"), partNames(rewrite(events)))
    val live =
      HistoryRewriterProcessor().rewrite(events, "agent", null, keepLaterSplitTurnCalls = true)
    assertEquals(listOf("u1", "lr", "done", "toolA", "A"), summaries(live))
  }

  private fun rewrite(
    events: List<Event>,
    agentName: String = "agent",
    includeContents: IncludeContents = IncludeContents.DEFAULT,
  ): List<Content> =
    HistoryRewriterProcessor().rewrite(events, agentName, currentBranch = null, includeContents)

  private fun turns(contents: List<Content>): List<Pair<String?, String?>> = contents.map {
    it.role to it.parts.single().text
  }

  @Test
  fun rewrite_toolCallRun_dropsWhatTheCallerRecordedAfterTheCall() {
    // Arrange: the caller speaks before and after the call that started the run.
    val events = listOf(heard("before"), callEvent(), heard("during"), runInput("input"))

    // Act
    val names =
      partNames(rewriteInRun(events, ToolCallRun("call", callerPath = null, outer = null)))

    // Assert
    assertTrue("before" in names && "input" in names)
    assertTrue("during" !in names)
  }

  @Test
  fun rewrite_toolCallRun_dropsOnlyTheCallersPathAfterTheCall() {
    // Arrange: after the call, the caller step, its workflow and the root each record something.
    val events =
      listOf(
        callEvent(),
        Event(author = "user", content = userMessage("step"), nodeInfo = NodeInfo("wf@1/voice@1")),
        Event(author = "wf", content = modelMessage("workflow"), nodeInfo = NodeInfo("wf@1")),
        heard("root"),
        runInput("input"),
      )

    // Act
    val run = ToolCallRun("call", callerPath = "wf@1/voice@1", outer = null)
    val names = partNames(rewriteInRun(events, run))

    // Assert
    assertTrue("input" in names && names.any { it?.contains("workflow") == true })
    assertTrue("step" !in names && "root" !in names)
  }

  @Test
  fun rewrite_toolCallRunStartedOnAnEmptySession_dropsEveryCallerEvent() {
    // Arrange
    val events = listOf(heard("speech"), runInput("input"))

    // Act
    val names = partNames(rewriteInRun(events, ToolCallRun(null, callerPath = null, outer = null)))

    // Assert
    assertEquals(listOf<String?>("input"), names)
  }

  @Test
  fun rewrite_toolCallRunWhoseCutoffIsGone_dropsNothing() {
    // Arrange
    val events = listOf(callEvent(), heard("speech"), runInput("input"))

    // Act
    val names =
      partNames(rewriteInRun(events, ToolCallRun("gone", callerPath = null, outer = null)))

    // Assert
    assertTrue("speech" in names)
  }

  @Test
  fun rewrite_toolCallRun_keepsACompactionSummaryRecordedAfterTheCall() {
    // Arrange: the run's own request compacted the history before the call.
    val events =
      listOf(
        heard("old", timestamp = 100L),
        callEvent(),
        runInput("input"),
        compactionEvent(startTs = 100L, endTs = 100L, summary = "SUM"),
      )

    // Act
    val names =
      partNames(rewriteInRun(events, ToolCallRun("call", callerPath = null, outer = null)))

    // Assert
    assertTrue("SUM" in names && "input" in names)
    assertTrue("old" !in names)
  }

  @Test
  fun rewrite_nestedToolCallRun_alsoAppliesTheOuterRunsCutoff() {
    // Arrange: the root's caller speaks between the outer call and the inner call.
    val events =
      listOf(
        callEvent(),
        heard("between"),
        Event(
          id = "inner",
          author = "outer",
          content = modelFunctionCall("inner_tool", id = "o1"),
          nodeInfo = NodeInfo("order_status@fc_1/outer@1"),
        ),
        runInput("input"),
      )

    // Act
    val outer = ToolCallRun("call", callerPath = null, outer = null)
    val run = ToolCallRun("inner", callerPath = "order_status@fc_1/outer@1", outer = outer)
    val names = partNames(rewriteInRun(events, run))

    // Assert
    assertTrue("between" !in names)
  }

  @Test
  fun rewrite_toolCallRun_keepsOnlyTheAnswersToTheRunsOwnCallsFromACallersReply() {
    // Arrange: the caller called `confirm` before the run's call, and one reply, with text, answers
    // both it and the run's own `approve`.
    val answers =
      listOf("approve" to "a1", "confirm" to "c1").map { (name, id) ->
        Part(functionResponse = FunctionResponse(id = id, name = name, response = emptyMap()))
      }
    val reply = Content(Role.USER, answers + Part(text = "thanks"))
    val events =
      listOf(
        Event(author = "agent", content = modelFunctionCall("confirm", id = "c1")),
        callEvent(),
        runInput("input"),
        Event(
          author = "step",
          content = modelFunctionCall("approve", id = "a1"),
          nodeInfo = NodeInfo(RUN_PATH),
        ),
        Event(author = "user", content = reply),
      )

    // Act
    val names =
      partNames(rewriteInRun(events, ToolCallRun("call", callerPath = null, outer = null)))

    // Assert: `approve` keeps its call and answer; `confirm` loses its answer, and so its call.
    assertEquals(2, names.count { it == "approve" })
    assertEquals(0, names.count { it == "confirm" })
    assertFalse("thanks" in names)
  }

  @Test
  fun rewrite_toolCallRunOfAScopedCaller_dropsTheCallersScopedWordsAfterTheCall() {
    // Arrange: the caller runs in scope `t1`, and its user typed in that scope after the call.
    val events =
      listOf(
        Event(
          id = "call",
          author = "agent",
          content = modelFunctionCall("order_status", id = "fc_1"),
          isolationScope = "t1",
        ),
        Event(author = "user", content = userMessage("caller words"), isolationScope = "t1"),
      )
    val run = ToolCallRun("call", callerPath = null, outer = null, callerScope = "t1")

    // Act
    val contents =
      HistoryRewriterProcessor()
        .rewrite(
          events,
          agentName = "step",
          currentBranch = null,
          includeContents = IncludeContents.DEFAULT,
          nodePath = RUN_PATH,
          isolationScope = "t1",
          toolCallRun = run,
        )

    // Assert
    assertFalse("caller words" in partNames(contents))
  }

  @Test
  fun rewrite_toolCallRun_callersCallReusesARunCallId_dropsTheUsersAnswerToIt() {
    // Arrange: the caller reused the id of the run's earlier `lookup` for its own `confirm`.
    val events =
      listOf(
        callEvent(),
        runInput("input"),
        Event(
          author = "step",
          content = modelFunctionCall("lookup", id = "1"),
          nodeInfo = NodeInfo(RUN_PATH),
        ),
        Event(author = "agent", content = modelFunctionCall("confirm", id = "1")),
        Event(author = "user", content = userFunctionResponse("confirm", id = "1")),
      )

    // Act
    val names =
      partNames(rewriteInRun(events, ToolCallRun("call", callerPath = null, outer = null)))

    // Assert
    assertEquals(0, names.count { it == "confirm" })
  }

  @Test
  fun rewrite_toolCallRun_keepsAUserReplyInATasksScope() {
    // Arrange: a task the run delegated to, in scope `w1`, asked the user something.
    val events =
      listOf(
        callEvent(),
        Event(author = "step", content = modelMessage("which one?"), isolationScope = "w1"),
        Event(author = "user", content = userMessage("the second one"), isolationScope = "w1"),
      )

    // Act: the task reads its history in its scope.
    val contents =
      HistoryRewriterProcessor()
        .rewrite(
          events,
          agentName = "step",
          currentBranch = null,
          includeContents = IncludeContents.DEFAULT,
          nodePath = RUN_PATH,
          isolationScope = "w1",
          toolCallRun = ToolCallRun("call", callerPath = null, outer = null),
        )

    // Assert
    assertTrue("the second one" in partNames(contents))
  }

  @Test
  fun rewrite_nestedToolCallRun_keepsTheUsersAnswerToTheOuterRunsCallBeforeItsOwn() {
    // Arrange: the step paused on `approve` and resumed with its answer before it called `inner`.
    val events =
      listOf(
        callEvent(),
        runInput("input"),
        Event(
          author = "step",
          content = modelFunctionCall("approve", id = "a1"),
          nodeInfo = NodeInfo(RUN_PATH),
        ),
        Event(author = "user", content = userFunctionResponse("approve", id = "a1")),
        Event(
          id = "inner",
          author = "step",
          content = modelFunctionCall("inner", id = "i1"),
          nodeInfo = NodeInfo(RUN_PATH),
        ),
      )
    val outer = ToolCallRun("call", callerPath = null, outer = null)

    // Act: the step's sub-agent runs nested in both runs.
    val run = ToolCallRun("inner", RUN_PATH, outer)
    val names = partNames(rewriteInRun(events, run))

    // Assert
    assertEquals(2, names.count { it == "approve" })
  }

  @Test
  fun rewrite_toolCallRunChatWithoutHistory_siblingToolsMessagesAfterItsAnswer_keepsItsTurn() {
    // Arrange: after the child's answer, the root calls `notes`, which posts on its own branch.
    val events =
      listOf(
        callEvent(),
        Event(
          author = "step",
          content = modelFunctionCall("slow_lookup", id = "x1"),
          nodeInfo = NodeInfo(RUN_PATH),
        ),
        Event(
          author = "step",
          content = userFunctionResponse("slow_lookup", id = "x1"),
          nodeInfo = NodeInfo(RUN_PATH),
        ),
        Event(author = "agent", content = modelFunctionCall("notes", id = "fc_2")),
        Event(
          author = "note",
          content = modelMessage("sibling"),
          branch = "notes@fc_2",
          nodeInfo = NodeInfo("notes@fc_2/note@1"),
        ),
      )

    // Act
    val run = ToolCallRun("call", callerPath = null, outer = null)
    val names = partNames(rewriteInRun(events, run, IncludeContents.NONE))

    // Assert: the sibling's message starts no turn, so the child keeps its call and answer.
    assertEquals(2, names.count { it == "slow_lookup" })
    assertTrue(names.none { it?.contains("sibling") == true })
  }

  /** The root agent's call `fc_1`, stored as event `call`, that starts a run at [RUN_PATH]. */
  private fun callEvent(): Event =
    Event(id = "call", author = "agent", content = modelFunctionCall("order_status", id = "fc_1"))

  /** The input of the step at [RUN_PATH]. */
  private fun runInput(text: String): Event =
    Event(author = "user", content = userMessage(text), nodeInfo = NodeInfo(RUN_PATH))

  /** Rewrites [events] for the chat step `step` at [RUN_PATH] that [run] started. */
  private fun rewriteInRun(
    events: List<Event>,
    run: ToolCallRun,
    includeContents: IncludeContents = IncludeContents.DEFAULT,
  ): List<Content> =
    HistoryRewriterProcessor()
      .rewrite(
        events,
        agentName = "step",
        currentBranch = null,
        includeContents = includeContents,
        nodePath = RUN_PATH,
        toolCallRun = run,
      )

  private fun modelPartEvent(part: Part, author: String = "agent"): Event =
    Event(author = author, content = modelMessage(part))

  private fun modelPartsEvent(vararg parts: Part): Event =
    Event(author = "agent", content = Content(role = Role.MODEL, parts = parts.toList()))

  private fun callPart(name: String, id: String): Part =
    Part(functionCall = FunctionCall(name = name, args = emptyMap(), id = id))

  private fun longRunningCall(name: String, id: String): Event =
    Event(
      author = "agent",
      content = modelFunctionCall(name, id = id),
      longRunningToolIds = setOf(id),
    )

  /** A stored transcription of the user's speech. */
  private fun heard(text: String, timestamp: Long = 0L): Event =
    Event(author = "user", inputTranscription = Transcription(text), timestamp = timestamp)

  /** A stored transcription of an agent's speech. */
  private fun spoken(text: String, author: String = "agent"): Event =
    Event(author = author, outputTranscription = Transcription(text))

  private fun texts(contents: List<Content>): List<List<String?>> = contents.map { content ->
    content.parts.map { it.text }
  }

  private fun rewriteAtNode(events: List<Event>): List<Content> =
    HistoryRewriterProcessor()
      .rewrite(events, agentName = "agent", currentBranch = null, nodePath = "wf@1/agent@1")

  private fun partNames(contents: List<Content>): List<String?> = contents.flatMap { content ->
    content.parts.map { it.text ?: it.functionCall?.name ?: it.functionResponse?.name }
  }

  private companion object {
    const val RUN_PATH = "order_status@fc_1/step@1"
  }
}
