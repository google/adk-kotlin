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
import com.google.adk.kt.agents.matchesToolCallCaller
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.artifacts.isAdkLiveArtifact
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.applyRewinds
import com.google.adk.kt.events.functionCallIds
import com.google.adk.kt.events.isToolBranch
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.tools.TransferToAgentTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.isThoughtOrEmpty
import com.google.adk.kt.workflow.BranchPath
import com.google.adk.kt.workflow.NodeInfo

/**
 * Rewrites history events to be suitable for LLM context.
 *
 * Handles:
 * - Filtering "invisible" parts (pure thoughts).
 * - Rearranging/merging function response events (parallel calls).
 * - Dropping function calls that no response answers.
 * - Merging stored live transcriptions into `user` and `model` text turns.
 * - Keeping only the events stamped with the agent's isolation scope, and opening a scoped history
 *   with the task the agent was given.
 */
internal class HistoryRewriterProcessor {
  fun rewrite(
    events: List<Event>,
    agentName: String,
    currentBranch: String?,
    includeContents: IncludeContents = IncludeContents.DEFAULT,
    nodePath: String? = null,
    singleTurnNode: Boolean = false,
    isolationScope: String? = null,
    userContent: Content? = null,
    handoffInputId: String? = null,
    // The node run a tool call started, which does not read what its caller recorded after it.
    toolCallRun: ToolCallRun? = null,
    // Collects the ids of the events whose function responses are kept, narrated or not.
    answerIds: MutableSet<String> = mutableSetOf(),
    // Calls kept without a response, because their answers may still arrive.
    keptCallIds: Set<String> = emptySet(),
    // Keeps answered same-turn trailing calls after an earlier live delegation/call.
    keepLaterSplitTurnCalls: Boolean = false,
  ): List<Content> {
    // A handoff target reads its router's input as its own, as ADK Python runs it inline.
    val events =
      if (handoffInputId == null) events
      else
        events.map {
          if (it.id == handoffInputId) it.copy(nodeInfo = NodeInfo(nodePath.orEmpty())) else it
        }
    // A tool's own messages sit on a `<tool>@<call id>` branch named by a recorded call id.
    val toolCallIds = events.functionCallIds()
    val visibleEvents =
      withoutCallerEventsAfterCall(events.map(::withoutFrameworkAnswersBesideOthers), toolCallRun)
    val workingEvents =
      when (includeContents) {
        IncludeContents.DEFAULT -> visibleEvents
        IncludeContents.NONE ->
          getCurrentTurnEvents(
            filterSingleTurnNodeEvents(visibleEvents, currentBranch, nodePath, singleTurnNode),
            agentName,
            currentBranch,
            nodePath,
            isolationScope,
            toolCallIds,
          )
      }
    // No current turn means no contents at all, not even a scoped agent's task input.
    if (workingEvents.isEmpty() && includeContents == IncludeContents.NONE) return emptyList()

    val rewindFilteredEvents =
      filterSingleTurnNodeEvents(
        applyRewinds(workingEvents),
        currentBranch,
        nodePath,
        singleTurnNode,
        keepAncestors = true,
      )

    // Filter raw events
    val rawFilteredEvents = rewindFilteredEvents.filter {
      shouldIncludeEventInContext(
        currentBranch,
        it,
        agentName,
        toolCallIds,
        nodePath,
        isolationScope,
      )
    }

    // Replace each compaction event with its summary, drop the raw events it covers, and recover
    // any compacted function_call whose response survived outside the compacted range.
    val recoveredEvents =
      if (rawFilteredEvents.any { it.actions.compaction != null }) {
        val eventsWithCompactionApplied = processCompactionEvents(rawFilteredEvents, agentName)
        recoverCompactedFunctionCalls(eventsWithCompactionApplied, rawFilteredEvents)
      } else {
        rawFilteredEvents
      }

    // A result goes with its call when the call is presented as context, or it pairs with nothing.
    val narratedCallIds = mutableSetOf<String>()
    // Rearranging can merge answers into one event but reuses their parts, mapped to their events.
    val answerEvents = mutableMapOf<PartRef, String>()
    // A narrated answer counts as kept only if its narration survives the rearranging below.
    val narratedAnswers = mutableMapOf<EventRef, String>()
    val filteredEvents = buildList {
      for (event in mergeTranscriptions(recoveredEvents)) {
        if (event.content == null) continue
        val narrate =
          isOtherAgentReply(agentName, event) ||
            event.functionResponses().any { it.id in narratedCallIds }
        if (!narrate) {
          add(event)
          event.content.parts
            .filter { it.functionResponse != null }
            .associateTo(answerEvents) { PartRef(it) to event.id }
          continue
        }
        event.functionCalls().mapNotNullTo(narratedCallIds) { it.id }
        val narrated = presentOtherAgentMessage(event) ?: continue
        add(narrated)
        if (event.functionResponses().isNotEmpty()) {
          narratedAnswers[EventRef(narrated)] = event.id
        }
      }
    }

    // Rearrange for latest function response (merge scenarios) and async function responses
    val contents =
      filteredEvents
        // A loaded window or a node filter can hide the call a response answers.
        .let { dropOrphanedFunctionResponses(it) }
        .let { rearrangeEventsForLatestFunctionResponse(it, keepLaterSplitTurnCalls) }
        .let { rearrangeEventsForAsyncFunctionResponsesInHistory(it) }
        // Last, so a dropped trailing call never makes an earlier answer the one to rearrange.
        .let { dropOrphanedFunctionCalls(it, keptCallIds) }
        .mapNotNull { event ->
          val content = event.content ?: return@mapNotNull null
          content.parts.mapNotNullTo(answerIds) { answerEvents[PartRef(it)] }
          narratedAnswers[EventRef(event)]?.let(answerIds::add)
          stripClientFunctionCallIds(content)
        }
    // The unscoped delegating call was filtered out, so restate the task as the opening turn.
    val taskInput = isolationScope?.let {
      buildTaskInputContent(workingEvents, it, nodePath, singleTurnNode, userContent)
    }
    return if (taskInput != null) listOf(taskInput) + contents else contents
  }

  /**
   * Returns the task a scoped agent was given, as a user turn, or null when there is none to add.
   * The task is the arguments of the function call whose id is [isolationScope], with a note to a
   * single-turn agent that no reply will follow. Without that call, the task is [userContent],
   * unless a single-turn agent's input is already a user turn on [nodePath].
   */
  private fun buildTaskInputContent(
    events: List<Event>,
    isolationScope: String,
    nodePath: String?,
    singleTurnNode: Boolean,
    userContent: Content?,
  ): Content? {
    val delegatingCall = events.firstNotNullOfOrNull { event ->
      event.functionCalls().firstOrNull { it.id == isolationScope && it.args.isNotEmpty() }
    }
    val parts =
      when {
        delegatingCall != null ->
          buildList {
            add(Part(text = taskArgsText(delegatingCall.args)))
            if (singleTurnNode) add(Part(text = SINGLE_TURN_NUDGE))
          }
        // A resume does not inject the input again, so it then opens from userContent.
        singleTurnNode && events.any { it.author == Role.USER && it.nodeInfo?.path == nodePath } ->
          return null
        userContent != null && userContent.parts.isNotEmpty() -> userContent.parts
        else -> return null
      }
    return Content(role = Role.USER, parts = parts)
  }

  /** Renders task arguments as JSON, or as their text when a value has no JSON form. */
  @OptIn(FrameworkInternalApi::class)
  private fun taskArgsText(args: Map<String, Any?>): String =
    runCatching { anyToJsonElement(args).toString() }.getOrElse { args.toString() }

  /**
   * Merges each run of transcription events without visible content into one text event, input
   * transcriptions as a `user` turn and output transcriptions as a `model` turn, so later
   * invocations on the session replay what was said. A run is one author's consecutive chunks of
   * one kind, and a blank run is dropped. It runs before the other-agent rewrite, so another
   * agent's speech is narrated as context just like text.
   */
  private fun mergeTranscriptions(events: List<Event>): List<Event> {
    val merged = mutableListOf<Event>()
    val text = StringBuilder()
    events.forEachIndexed { i, event ->
      val kind = transcriptionKind(event)
      if (kind == null) {
        merged += event
        return@forEachIndexed
      }
      text.append(kind.textOf(event))
      if (!continuesTranscriptionRun(event, events.getOrNull(i + 1))) {
        // Blankness is judged per run, so a lone space chunk still separates words.
        if (text.isNotBlank()) merged += kind.toTextEvent(event, text.toString())
        text.clear()
      }
    }
    return merged
  }

  /** Whether [next] continues [event]'s run: same kind, same author, no visible content. */
  private fun continuesTranscriptionRun(event: Event, next: Event?): Boolean {
    val kind = transcriptionKind(event) ?: return false
    return next != null && next.author == event.author && transcriptionKind(next) == kind
  }

  /** The kind of transcription [event] is merged as, or null if it has visible content or none. */
  private fun transcriptionKind(event: Event): TranscriptionKind? =
    when {
      hasContent(event) -> null
      !event.inputTranscription?.text.isNullOrEmpty() -> TranscriptionKind.INPUT
      !event.outputTranscription?.text.isNullOrEmpty() -> TranscriptionKind.OUTPUT
      else -> null
    }

  private enum class TranscriptionKind {
    INPUT,
    OUTPUT;

    fun textOf(event: Event): String =
      when (this) {
        INPUT -> event.inputTranscription?.text
        OUTPUT -> event.outputTranscription?.text
      }.orEmpty()

    /**
     * The run's last [event], carrying the run's [text] as content instead of a transcription. It
     * drops the live session id, so the agent's own speech stays a model turn.
     */
    fun toTextEvent(event: Event, text: String): Event =
      when (this) {
        INPUT ->
          event.copy(
            content = Content(Role.USER, listOf(Part(text = text))),
            inputTranscription = null,
            liveSessionId = null,
          )
        OUTPUT ->
          event.copy(
            content = Content(Role.MODEL, listOf(Part(text = text))),
            outputTranscription = null,
            liveSessionId = null,
          )
      }
  }

  /**
   * Processes events by applying compaction. Identifies compacted ranges and filters out events
   * that are covered by compaction summaries.
   *
   * @param events The list of events to process.
   * @param agentName The current agent, which authors each summary.
   * @return The list of events with compaction applied.
   */
  private fun processCompactionEvents(events: List<Event>, agentName: String): List<Event> {
    // Extract all compaction ranges from the events.
    val compactionRanges = events.mapIndexedNotNull { index, event ->
      event.actions.compaction?.let { CompactionRange(index, it.startTimestamp, it.endTimestamp) }
    }
    val coveredIndices = coveredCompactionRangeIndices(compactionRanges)
    val keptCompactionRanges = compactionRanges.filter { it.index !in coveredIndices }

    data class Item(val timestamp: Long, val index: Int, val event: Event)

    val finalItems = mutableListOf<Item>()

    // Pass 1: append all kept compaction events.
    for (range in keptCompactionRanges) {
      val compaction = events[range.index].actions.compaction!!
      finalItems.add(
        Item(
          compaction.endTimestamp,
          range.index,
          events[range.index].copy(
            // The agent's own, so the other-agent rewrite does not narrate it.
            author = agentName.ifEmpty { Role.MODEL },
            content = compaction.compactedContent,
            timestamp = compaction.endTimestamp,
          ),
        )
      )
    }

    // Pass 2: append raw (non-compaction) events that don't fall into a kept compaction range. A
    // raw event is only covered by a compaction that appears after it in the stream (`index <
    // it.index`).
    finalItems +=
      events
        .withIndex()
        .filter { (_, event) -> event.actions.compaction == null }
        .filter { (index, event) ->
          keptCompactionRanges.none { index < it.index && event.timestamp in it.start..it.end }
        }
        .map { (index, event) -> Item(event.timestamp, index, event) }

    return finalItems.sortedWith(compareBy({ it.timestamp }, { it.index })).map { it.event }
  }

  /**
   * Returns the indices of [ranges] that are fully contained by another range. When two ranges are
   * identical only the later one is kept; partially overlapping ranges (neither containing the
   * other) are both kept.
   */
  private fun coveredCompactionRangeIndices(ranges: List<CompactionRange>): Set<Int> =
    ranges.filter { range -> ranges.any { it.covers(range) } }.map { it.index }.toSet()

  private data class CompactionRange(val index: Int, val start: Long, val end: Long) {
    /**
     * True if this range fully contains [other] -- strictly larger on at least one side, or
     * identical but appearing later (so equal ranges keep only the most recent).
     */
    fun covers(other: CompactionRange): Boolean =
      index != other.index &&
        start <= other.start &&
        end >= other.end &&
        (start < other.start || end > other.end || index > other.index)
  }

  /**
   * Re-injects function-call events that compaction removed but whose responses came later.
   *
   * The canonical case is a paused long-running or confirmation-gated tool call: the call and its
   * intermediate placeholder response are compacted, then the real result arrives on resume -- a
   * later event not covered by the summary. That surviving response would be orphaned, and
   * [dropOrphanedFunctionResponses] would drop it, losing the resumed result.
   *
   * For each response whose owning call is no longer present, the original call event is restored
   * from [sourceEvents] (the pre-compaction list, paired by event identity with the latest
   * preceding call of the same ID) and inserted immediately before the first surviving response
   * that references it. The whole call event is recovered so parallel calls stay intact; for every
   * call in that event whose response was *also* compacted away, the freshest (latest) response for
   * that call is re-injected too in [sourceEvents] order, so a parallel sibling is not surfaced as
   * a phantom pending call. A recovered call gets back only its own answers, so a response event
   * that also answers another call is split between them.
   *
   * A response whose call is absent from [sourceEvents] entirely is left unrecovered, so
   * [dropOrphanedFunctionResponses] discards a genuinely unmatched response.
   *
   * @param events The post-compaction events being assembled into request contents. Surviving raw
   *   events must be the same [Event] instances as in [sourceEvents] (matched by reference
   *   identity).
   * @param sourceEvents The pre-compaction events to recover missing calls (and responses) from.
   * @return [events] with recovered call events re-injected; the same list is returned when nothing
   *   needs recovery.
   */
  private fun recoverCompactedFunctionCalls(
    events: List<Event>,
    sourceEvents: List<Event>,
  ): List<Event> {
    if (events === sourceEvents || events.none { it.functionResponses().isNotEmpty() }) {
      return events
    }

    val presentEvents = events.mapTo(mutableSetOf()) { EventRef(it) }

    // Walk sourceEvents in order to pair each FunctionResponse with the latest preceding
    // FunctionCall of the same ID, and record the freshest response per call for each owning
    // call event.
    val latestCallById = mutableMapOf<String, EventRef>()
    // The call each response id in a response event answers.
    val callsByResponse = mutableMapOf<EventRef, MutableMap<String, EventRef>>()
    val responseByCall = mutableMapOf<EventRef, MutableMap<String, EventRef>>()
    val survivingResponses = mutableMapOf<EventRef, MutableSet<String>>()

    for (event in sourceEvents) {
      val eventRef = EventRef(event)
      for (call in event.functionCalls()) {
        val id = call.id?.takeIf { it.isNotEmpty() } ?: continue
        latestCallById[id] = eventRef
      }
      for (response in event.functionResponses()) {
        val responseId = response.id?.takeIf { it.isNotEmpty() } ?: continue
        val callRef = latestCallById[responseId] ?: continue
        callsByResponse.getOrPut(eventRef) { mutableMapOf() }[responseId] = callRef
        if (eventRef in presentEvents) {
          survivingResponses.getOrPut(callRef) { mutableSetOf() }.add(responseId)
        }
        val responsesForCall = responseByCall.getOrPut(callRef) { mutableMapOf() }
        val existing = responsesForCall[responseId]
        if (existing == null || event.timestamp >= existing.event.timestamp) {
          responsesForCall[responseId] = eventRef
        }
      }
    }

    val result = mutableListOf<Event>()
    val reinjectedCalls = mutableSetOf<EventRef>()
    val reinjectedParts = mutableSetOf<PartRef>()
    for (event in events) {
      val eventRef = EventRef(event)
      for (callRef in callsByResponse[eventRef].orEmpty().values) {
        if (callRef in presentEvents || !reinjectedCalls.add(callRef)) continue
        result.add(callRef.event)

        // Restore the final response for any sibling call whose response was also compacted
        // away, in sourceEvents order, so the sibling is not left looking like a pending call.
        val survivingForCall = survivingResponses[callRef].orEmpty()
        val responsesForCall = responseByCall[callRef].orEmpty()
        val siblingResponsesToAdd = mutableSetOf<EventRef>()
        for (siblingCall in callRef.event.functionCalls()) {
          val siblingId = siblingCall.id?.takeIf { it.isNotEmpty() } ?: continue
          if (siblingId !in survivingForCall) {
            responsesForCall[siblingId]?.let(siblingResponsesToAdd::add)
          }
        }
        if (siblingResponsesToAdd.isNotEmpty()) {
          for (sourceEvent in sourceEvents) {
            val sourceRef = EventRef(sourceEvent)
            if (sourceRef !in siblingResponsesToAdd) continue
            val content = sourceEvent.content ?: continue
            val callsById = callsByResponse[sourceRef].orEmpty()
            // Only this call's compacted answers, and any other part once.
            val parts =
              content.parts.filter { part ->
                val id = part.functionResponse?.id
                val call = id?.let(callsById::get)
                (call == null || (call == callRef && id !in survivingForCall)) &&
                  reinjectedParts.add(PartRef(part))
              }
            if (parts.isEmpty()) continue
            result.add(
              if (parts.size == content.parts.size) sourceEvent
              else sourceEvent.copy(content = content.copy(parts = parts))
            )
          }
        }
      }
      result.add(event)
    }
    return if (reinjectedCalls.isEmpty()) events else result
  }

  /** Wraps an [Event] so sets and map keys compare by reference identity (`===`). */
  private class EventRef(val event: Event) {
    override fun equals(other: Any?): Boolean = other is EventRef && event === other.event

    override fun hashCode(): Int = event.id.hashCode()
  }

  /** Wraps a function-response [Part] so map keys compare by reference identity (`===`). */
  private class PartRef(val part: Part) {
    override fun equals(other: Any?): Boolean = other is PartRef && part === other.part

    override fun hashCode(): Int = part.functionResponse?.id.hashCode()
  }

  /**
   * Returns the suffix of [events] that belongs to the current turn under [IncludeContents.NONE],
   * as ADK Python's `_get_current_turn_contents` does. The turn starts at the latest user input or
   * event presented as another agent's reply, skipping transfers, the speech around them, and
   * posted-back results, and reaching back to the call such a result answers. Returns an empty list
   * if nothing can start it.
   */
  private fun getCurrentTurnEvents(
    events: List<Event>,
    agentName: String,
    currentBranch: String?,
    nodePath: String?,
    isolationScope: String?,
    // All calls in the history, so tool messages stay hidden even if their call was filtered.
    toolCallIds: Set<String>,
  ): List<Event> {
    // Only a call left in [events] can take a posted-back result's turn back to it.
    val visibleCallIds = events.functionCallIds()
    // A posted-back result continues its call's turn, so the turn reaches back to that call.
    val unmatchedResultIds = mutableSetOf<String>()
    for (i in events.indices.reversed()) {
      unmatchedResultIds.removeAll(events[i].functionCalls().mapNotNull { it.id })
      val isSubmittedResult = isSubmittedToolResult(events[i])
      if (isSubmittedResult) {
        events[i].functionResponses().mapNotNullTo(unmatchedResultIds) {
          it.id?.takeIf { id -> id in visibleCallIds }
        }
      }
      if (
        unmatchedResultIds.isNotEmpty() ||
          isSubmittedResult ||
          isDirectTransfer(events[i]) ||
          isOutOfTurnAnswer(events[i]) ||
          isSpeechBeforeOwnTransfer(events, i) ||
          isSpeechAfterOwnTransfer(events, i) {
            shouldIncludeEventInContext(
              currentBranch,
              it,
              agentName,
              toolCallIds,
              nodePath,
              isolationScope,
            )
          }
      ) {
        continue
      }
      if (
        !isCurrentTurnBoundary(
          events[i],
          agentName,
          currentBranch,
          toolCallIds,
          nodePath,
          isolationScope,
        )
      )
        continue
      val start =
        runStart(events, i, agentName, currentBranch, toolCallIds, nodePath, isolationScope)
      // A blank spoken run is dropped by the merge, so it cannot start the turn.
      val kind = transcriptionKind(events[i])
      if (
        kind != null &&
          runText(
              events,
              start,
              i,
              kind,
              agentName,
              currentBranch,
              toolCallIds,
              nodePath,
              isolationScope,
            )
            .isBlank()
      ) {
        continue
      }
      val turn = events.subList(start, events.size)
      // An out-of-turn answer to a call made before the turn has nothing in it to answer.
      val turnCallIds = turn.functionCallIds()
      return turn.filter { event ->
        !isOutOfTurnAnswer(event) || event.functionResponses().any { it.id in turnCallIds }
      }
    }
    return emptyList()
  }

  /**
   * Whether [event] is a result the caller posted back for a long-running call. It continues the
   * call's turn, so a turn started on it would cut the history above the call.
   */
  private fun isSubmittedToolResult(event: Event): Boolean =
    event.author == Role.USER && event.functionResponses().isNotEmpty()

  /**
   * Whether [event] is an answer marked with [OUT_OF_TURN_ANSWER_KEY]. It answers the call where
   * the call stands rather than continuing a turn.
   */
  private fun isOutOfTurnAnswer(event: Event): Boolean =
    event.customMetadata?.get(OUT_OF_TURN_ANSWER_KEY) == true &&
      event.functionResponses().isNotEmpty()

  /**
   * Whether [event] is a `transfer_to_agent` call or response. A turn started on one would drop the
   * user input that led to the transfer, so the turn starts before it, as in ADK Python.
   */
  private fun isDirectTransfer(event: Event): Boolean =
    event.actions.transferToAgent != null ||
      event.functionCalls().any { it.name == TransferToAgentTool.TRANSFER_TO_AGENT_TOOL_NAME }

  /**
   * Whether the event at [index] is speech its author gave right before their own
   * `transfer_to_agent` call. A live agent's words are stored apart from that call, and a turn
   * started on them would drop the user input that led to the transfer, as one started on the call
   * would.
   */
  private fun isSpeechBeforeOwnTransfer(events: List<Event>, index: Int): Boolean {
    val event = events[index]
    if (transcriptionKind(event) != TranscriptionKind.OUTPUT) return false
    val next =
      events.subList(index + 1, events.size).firstOrNull {
        it.author == event.author && (it.functionCalls().isNotEmpty() || hasContent(it))
      } ?: return false
    return isDirectTransfer(next)
  }

  /**
   * Whether the event at [index] is speech or another message without calls its author gave after
   * their own transfer, such as a callback's replacement for blocked speech, with no other agent
   * [visible] in between. A live agent may finish speaking after its transfer, and a turn started
   * on those words would drop the user input that led to the transfer.
   */
  private fun isSpeechAfterOwnTransfer(
    events: List<Event>,
    index: Int,
    visible: (Event) -> Boolean,
  ): Boolean {
    val event = events[index]
    val ownMessage =
      event.author != Role.USER && event.functionCalls().isEmpty() && hasContent(event)
    if (transcriptionKind(event) != TranscriptionKind.OUTPUT && !ownMessage) return false
    for (i in index - 1 downTo 0) {
      val earlier = events[i]
      if (earlier.author == Role.USER) continue
      if (isOwnTransfer(earlier, event)) return true
      // An event this agent's context leaves out, such as another branch's, is not in between.
      if (!visible(earlier)) continue
      if (earlier.author != event.author) return false
      if (earlier.functionCalls().isNotEmpty() || hasContent(earlier)) return false
    }
    return false
  }

  /** Whether [transfer] is one [speech]'s author made on the same branch and in its scope. */
  private fun isOwnTransfer(transfer: Event, speech: Event): Boolean =
    transfer.author == speech.author &&
      transfer.branch == speech.branch &&
      transfer.isolationScope == speech.isolationScope &&
      isDirectTransfer(transfer)

  /**
   * Returns where the transcription run that ends at [end] starts, so the current turn keeps all of
   * a spoken turn rather than its last chunk. Events left out of the context do not break the run.
   */
  private fun runStart(
    events: List<Event>,
    end: Int,
    agentName: String,
    currentBranch: String?,
    toolCallIds: Set<String>,
    nodePath: String?,
    isolationScope: String?,
  ): Int {
    var start = end
    for (i in end - 1 downTo 0) {
      if (
        !shouldIncludeEventInContext(
          currentBranch,
          events[i],
          agentName,
          toolCallIds,
          nodePath,
          isolationScope,
        )
      )
        continue
      if (!continuesTranscriptionRun(events[i], events[start])) break
      start = i
    }
    return start
  }

  /** The text the merge would give the [kind] run from [start] to [end]. */
  private fun runText(
    events: List<Event>,
    start: Int,
    end: Int,
    kind: TranscriptionKind,
    agentName: String,
    currentBranch: String?,
    toolCallIds: Set<String>,
    nodePath: String?,
    isolationScope: String?,
  ): String =
    (start..end)
      .map { events[it] }
      .filter {
        shouldIncludeEventInContext(
          currentBranch,
          it,
          agentName,
          toolCallIds,
          nodePath,
          isolationScope,
        )
      }
      .joinToString("") { kind.textOf(it) }

  /**
   * Returns whether [event] qualifies as the start of the current turn for [agentName] on
   * [currentBranch]: it must be visible in this agent's context, and it must be a user input or an
   * event presented as another agent's reply (see [isOtherAgentReply]), not an internal/auth/etc.
   * event.
   *
   * An other-agent reply also has to survive [presentOtherAgentMessage], unless it is a spoken
   * chunk, which is narrated once the merge gives it content. Signature and server-side tool parts
   * are visible but have nothing to narrate, so a turn started on one would truncate the history at
   * an event that then contributes nothing, leaving the request with no contents at all.
   */
  private fun isCurrentTurnBoundary(
    event: Event,
    agentName: String,
    currentBranch: String?,
    toolCallIds: Set<String>,
    nodePath: String?,
    isolationScope: String?,
  ): Boolean {
    if (
      !shouldIncludeEventInContext(
        currentBranch,
        event,
        agentName,
        toolCallIds,
        nodePath,
        isolationScope,
      )
    )
      return false
    if (event.author == Role.USER) return true
    return isOtherAgentReply(agentName, event) &&
      (transcriptionKind(event) != null || presentOtherAgentMessage(event) != null)
  }

  /**
   * Whether [event] is presented to the model as another agent's reply. Every event from a live
   * session counts unless the user wrote it, this agent's own included, since the Live API takes
   * anything after a function response as the model's turn and can stay silent. A spoken chunk is
   * still judged by author, as ADK Python stores speech without a session id.
   */
  private fun isOtherAgentReply(currentAgentName: String, event: Event): Boolean {
    if (event.liveSessionId != null && transcriptionKind(event) == null) {
      return event.author != Role.USER
    }
    return currentAgentName.isNotEmpty() &&
      event.author != currentAgentName &&
      event.author != Role.USER
  }

  /**
   * Presents another agent's message as user context for the current agent.
   *
   * Reformats the event with role='user' and adds an `[agent_name] said:` prefix to provide context
   * without confusion about authorship.
   *
   * @param event The event from another agent to present as context.
   * @return Event reformatted as user-role context with agent attribution, or None if no meaningful
   *   content remains after filtering.
   */
  private fun presentOtherAgentMessage(event: Event): Event? {
    if (event.content == null || event.content.parts.isEmpty()) {
      return event
    }

    val newParts = mutableListOf<Part>()
    newParts.add(Part(text = "For context:"))

    for (part in event.content.parts) {
      if (part.thought == true) {
        // Exclude thoughts from the context.
        continue
      }
      // Not narrated: a bare "said:" would pollute the prompt and keep the event alive on nothing.
      part.text
        ?.takeIf { it.isNotBlank() }
        ?.let { text -> newParts.add(Part(text = "[${event.author}] said: $text")) }
      part.functionCall?.let { functionCall ->
        newParts.add(
          Part(
            text =
              "[${event.author}] called tool `${functionCall.name}`" +
                " with parameters: ${Json.toJsonString(functionCall.args)}"
          )
        )
      }
      part.functionResponse?.let { functionResponse ->
        newParts.add(
          Part(
            text =
              "[${event.author}] `${functionResponse.name}` tool" +
                " returned result: ${Json.toJsonString(functionResponse.response)}"
          )
        )
      }
      val isRelayableMedia =
        (part.inlineData != null || part.fileData != null) && !part.isAdkLiveArtifact()
      if (isRelayableMedia || part.executableCode != null || part.codeExecutionResult != null) {
        newParts.add(part)
      }
    }

    if (newParts.size == 1) { // Only "For context:" added
      return null
    }

    return event.copy(content = Content(role = Role.USER, parts = newParts))
  }

  /**
   * Determines if an event should be included in the LLM context.
   *
   * This filters out events that are considered empty (e.g., no text, function calls, or
   * transcriptions), do not belong to the current agent's branch, are user turns that another
   * workflow node injected, or are internal events like authentication or confirmation requests.
   *
   * Note: `adk_request_input` events are kept. Unlike credential/confirmation requests (whose
   * outcome the framework applies itself), request_input carries a free-form answer the model must
   * read to continue. Matches Python, Java, and Go ADK.
   */
  private fun shouldIncludeEventInContext(
    currentBranch: String?,
    event: Event,
    agentName: String,
    toolCallIds: Set<String>,
    nodePath: String?,
    isolationScope: String?,
  ): Boolean {
    if (event.isolationScope != isolationScope) return false
    return !(containsEmptyContent(event) ||
      !isEventBelongsToBranch(currentBranch, event) ||
      isToolSubBranchEvent(currentBranch, event, agentName, toolCallIds) ||
      isOtherNodeInput(event, nodePath) ||
      isAdkFrameworkEvent(event) ||
      isAuthEvent(event) ||
      isRequestConfirmationEvent(event))
  }

  /**
   * Whether [event] is a user turn that a workflow node other than [nodePath] injected. What a live
   * node heard the user say is the user's own turn, so an agent the node transfers to keeps it.
   */
  private fun isOtherNodeInput(event: Event, nodePath: String?): Boolean {
    val path = event.nodeInfo?.path
    return event.author == Role.USER &&
      event.inputTranscription == null &&
      event.functionResponses().isEmpty() &&
      !path.isNullOrEmpty() &&
      path != nodePath
  }

  /**
   * Drops what the caller of [run], and of each run it is nested in, recorded after that run's
   * call. A live agent keeps talking while its tool runs a node, and neither the user's words nor
   * the agent's speech are that node's turn. A compaction summary stays, and so do the user's
   * answers to the calls the run itself made, posted back when a paused run resumes.
   */
  private fun withoutCallerEventsAfterCall(events: List<Event>, run: ToolCallRun?): List<Event> {
    // Each run's cutoff index in [events] and the run itself; -1 when it started on no events.
    val cutoffs =
      generateSequence(run) { it.outer }
        .mapNotNull { toolRun ->
          val id = toolRun.cutoffEventId ?: return@mapNotNull -1 to toolRun
          events.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { it to toolRun }
        }
        .toList()
    if (cutoffs.isEmpty()) return events
    fun isCallerEvent(i: Int, event: Event): Boolean = cutoffs.any { (cutoff, toolRun) ->
      i > cutoff && event.matchesToolCallCaller(toolRun.callerPath, toolRun.callerScope)
    }
    // Where each call id was last made by other than a caller, so far; a caller's call replaces it.
    val lastRunCall = mutableMapOf<String, Int>()
    return events.mapIndexedNotNull { i, event ->
      val callerEvent = isCallerEvent(i, event)
      for (id in event.functionCalls().mapNotNull { it.id }) {
        if (callerEvent) lastRunCall.remove(id) else lastRunCall[id] = i
      }
      when {
        event.actions.compaction != null || !callerEvent -> event
        event.author != Role.USER -> null
        else -> {
          // A run's calls follow the latest cutoff before this reply.
          val cutoff = cutoffs.filter { it.first < i }.maxOf { it.first }
          event.withOnlyAnswersTo { id -> (lastRunCall[id] ?: -1) > cutoff }
        }
      }
    }
  }

  /**
   * This event with only its answers to the calls [isRunCall] accepts, or `null` if it has none.
   * One reply may also answer the caller's own calls, which stay hidden.
   */
  private fun Event.withOnlyAnswersTo(isRunCall: (String) -> Boolean): Event? {
    val parts =
      content?.parts.orEmpty().filter { part -> part.functionResponse?.id?.let(isRunCall) == true }
    return if (parts.isEmpty()) null else copy(content = content?.copy(parts = parts))
  }

  /**
   * For a single-turn node, keeps only the events of [currentBranch], and of those only root events
   * and the events of [nodePath] and its descendants, and with [keepAncestors] those of its
   * ancestors, so it does not see other branches' or other nodes' turns.
   */
  private fun filterSingleTurnNodeEvents(
    events: List<Event>,
    currentBranch: String?,
    nodePath: String?,
    singleTurnNode: Boolean,
    keepAncestors: Boolean = false,
  ): List<Event> {
    if (!singleTurnNode) return events
    val branchEvents = events.filter { isEventBelongsToBranch(currentBranch, it) }
    if (nodePath == null) return branchEvents
    return branchEvents.filter { event ->
      val path = event.nodeInfo?.path
      path.isNullOrEmpty() ||
        path == nodePath ||
        path.startsWith("$nodePath/") ||
        (keepAncestors && nodePath.startsWith("$path/"))
    }
  }

  /**
   * Drops function responses that answer no earlier call in [events], and any event left with
   * nothing visible. A later call with the same id is another call, and a response without an id
   * answers none, since later steps pair by id.
   */
  private fun dropOrphanedFunctionResponses(events: List<Event>): List<Event> {
    val callIds = mutableSetOf<String>()
    var dropped = 0
    val result = events.mapNotNull { event ->
      val content = event.content
      val kept =
        if (content == null || event.functionResponses().isEmpty()) {
          event
        } else {
          val parts =
            content.parts.filter { part ->
              val response = part.functionResponse ?: return@filter true
              response.id in callIds
            }
          dropped += content.parts.size - parts.size
          when {
            parts.size == content.parts.size -> event
            parts.all(::isPartInvisible) -> null
            else -> event.copy(content = content.copy(parts = parts))
          }
        }
      event.functionCalls().mapNotNullTo(callIds) { it.id }
      kept
    }
    // Only the count: response ids and names come from the model, tools and the caller.
    if (dropped > 0) {
      logger.warn { "Dropped $dropped function response(s) with no matching call from history." }
    }
    return result
  }

  /**
   * Drops the function calls that no response in [events] answers, such as those of a run cut off
   * mid-tool, since a model can reject a call left unanswered. Calls without an id, long-running
   * calls and [keptCallIds] stay, and an event left with nothing visible goes too. A dropped call's
   * thought signature moves to the next call kept, since Gemini signs only the first call of a
   * parallel turn and rejects the turn if that call has none.
   */
  private fun dropOrphanedFunctionCalls(
    events: List<Event>,
    keptCallIds: Set<String>,
  ): List<Event> {
    val answeredIds = buildSet {
      for (event in events) {
        event.functionResponses().mapNotNullTo(this) { it.id }
        addAll(event.longRunningToolIds)
      }
    }
    var dropped = 0
    val kept = events.mapNotNull { event ->
      val content = event.content
      if (content == null || event.functionCalls().isEmpty()) return@mapNotNull event
      var signature: ByteArray? = null
      val parts = buildList {
        for (part in content.parts) {
          val id = part.functionCall?.id
          when {
            part.functionCall == null -> add(part)
            id.isNullOrEmpty() || id in answeredIds || id in keptCallIds -> {
              val carried = signature
              val existing = part.thoughtSignature?.takeIf { it.isNotEmpty() }
              add(
                if (carried != null && existing == null) {
                  part.copy(thoughtSignature = carried)
                } else {
                  part
                }
              )
              signature = null
            }
            signature == null -> signature = part.thoughtSignature?.takeIf { it.isNotEmpty() }
          }
        }
      }
      dropped += content.parts.size - parts.size
      when {
        parts.size == content.parts.size -> event
        parts.all(::isPartInvisible) -> null
        else -> event.copy(content = content.copy(parts = parts))
      }
    }
    // Only the count: call ids and names come from the model.
    if (dropped > 0) logger.debug { "Dropped $dropped unanswered function call(s) from history." }
    return kept
  }

  /**
   * Check if an event should be skipped due to missing or empty content, such as an event that only
   * changed session state. It is empty when it has no visible content (see [hasContent]) and no
   * transcription has text.
   */
  private fun containsEmptyContent(event: Event): Boolean {
    // Compaction events carry their summary in actions.compaction rather than content; keep them so
    // processCompactionEvents can expand them into summary content.
    if (event.actions.compaction != null) return false

    return !hasContent(event) &&
      event.inputTranscription?.text.isNullOrEmpty() &&
      event.outputTranscription?.text.isNullOrEmpty()
  }

  /** Whether [event] has a role and at least one part that is visible in the LLM context. */
  private fun hasContent(event: Event): Boolean =
    event.content != null &&
      event.content.role != null &&
      event.content.parts.isNotEmpty() &&
      !event.content.parts.all { isPartInvisible(it) }

  /**
   * Returns whether a part is invisible for LLM context.
   *
   * A part is invisible if:
   * - It has no meaningful content (text, inline_data, file_data, function_call, function_response,
   *   tool_call, tool_response, executable_code or code_execution_result), OR
   * - It is marked as a thought and has no function_call, function_response, tool_call,
   *   tool_response or thought_signature.
   *
   * Function calls and responses are never invisible, even if marked as thought, because they
   * represent actions that need to be executed or results that need to be processed. Parts carrying
   * a thought signature, and server-side tool calls and responses, are never invisible either,
   * because the caller is required to echo them back on the next request.
   */
  private fun isPartInvisible(part: Part): Boolean {
    // Function calls and responses are never invisible, even if marked as thought
    if (part.functionCall != null || part.functionResponse != null) {
      return false
    }

    // A saveLiveBlob recording is an artifact:// reference that no model can resolve.
    if (part.isAdkLiveArtifact()) {
      return true
    }

    // A thought signature is opaque state to hand back verbatim, and it routinely arrives on a part
    // with nothing else in it, so it has to be checked before the emptiness test below.
    if (part.thoughtSignature?.isNotEmpty() == true) {
      return false
    }

    return part.isThoughtOrEmpty()
  }

  /** Checks if the event is an ADK framework event. */
  private fun isAdkFrameworkEvent(event: Event): Boolean =
    isFunctionCallEvent(event, "adk_framework")

  /** Checks if the event is an authentication event. */
  private fun isAuthEvent(event: Event): Boolean =
    isFunctionCallEvent(event, FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME)

  /** Checks if the event is a request confirmation event. */
  private fun isRequestConfirmationEvent(event: Event): Boolean =
    isFunctionCallEvent(event, FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)

  /** Checks if an event is a function call/response for a given function name. */
  private fun isFunctionCallEvent(event: Event, functionName: String): Boolean {
    return event.content?.parts?.any { part ->
      part.functionCall?.name == functionName || part.functionResponse?.name == functionName
    } ?: false
  }

  /**
   * Drops the answers to credential and confirmation requests from a user reply that also answers
   * other calls. The framework applies those answers itself, and [shouldIncludeEventInContext]
   * would otherwise drop the whole reply, other answers included.
   */
  private fun withoutFrameworkAnswersBesideOthers(event: Event): Event {
    val content = event.content
    if (event.author != Role.USER || content == null) return event
    val parts = content.parts.filterNot { it.functionResponse?.name in FRAMEWORK_ANSWER_NAMES }
    if (parts.size == content.parts.size || parts.none { it.functionResponse != null }) return event
    return event.copy(content = content.copy(parts = parts))
  }

  /**
   * Whether [event] sits on a `<tool>@<call id>` branch below [currentBranch] for a call in
   * [toolCallIds], excluding [agentName]'s own branch when run as a tool. The caller sees these
   * events, while the model receives only the tool's response.
   */
  private fun isToolSubBranchEvent(
    currentBranch: String?,
    event: Event,
    agentName: String,
    toolCallIds: Set<String>,
  ): Boolean =
    BranchPath.segmentsBelow(event.branch, currentBranch).any {
      isToolBranch(it, agentName, toolCallIds)
    }

  /**
   * Check if an event belongs to the current branch.
   *
   * This is for event context segregation between agents. E.g. agent A shouldn't see output of
   * agent B.
   */
  private fun isEventBelongsToBranch(invocationBranch: String?, event: Event): Boolean {
    if (invocationBranch.isNullOrEmpty() || event.branch.isNullOrEmpty()) {
      return true
    }
    // We use dot to delimit branch nodes. To avoid simple prefix match
    // (e.g. agent_0 unexpectedly matching agent_00), require either perfect branch
    // match, or match prefix with an additional explicit '.'
    return invocationBranch == event.branch || invocationBranch.startsWith("${event.branch}.")
  }

  private fun findMatchingFunctionCallEvent(
    events: List<Event>,
    currentFunctionResponseIds: Set<String>,
    searchFromIndex: Int = events.size - 2,
  ): Int {
    // Find the historical Event that contains the FunctionCalls corresponding to the
    // FunctionResponses in our current (last) Event.
    //
    // An Event is considered a match if any of the FunctionCalls it contains share an ID with
    // the FunctionResponses we are processing.
    //
    // If it finds an imperfect match (where not all FunctionResponse IDs were contained in that
    // Event's calls), it throws an exception.
    return (searchFromIndex downTo 0).firstOrNull { index ->
      val requestedCallIds = events[index].functionCalls().mapNotNull { it.id }.toSet()
      if (requestedCallIds.isEmpty()) return@firstOrNull false

      // Does this historical event contain requests for the tools we are currently responding to?
      val isMatchingEvent = currentFunctionResponseIds.any { it in requestedCallIds }

      if (isMatchingEvent) {
        // Sanity check: verify that this event requested all the tools we are currently
        // responding
        // to.
        val missingRequests = currentFunctionResponseIds - requestedCallIds
        if (missingRequests.isNotEmpty()) {
          throw IllegalStateException(
            "Unexpected mismatch in IDs: Function Responses: $missingRequests were not requested by any of the Function Calls: $requestedCallIds"
          )
        }
      }
      isMatchingEvent
    }
      // Identified by shape only: the events themselves hold model text and tool payloads.
      ?: throw IllegalStateException(
        "No function call event found for function response ids: $currentFunctionResponseIds " +
          "among ${events.size} events searched from index $searchFromIndex"
      )
  }

  /**
   * Rearranges events to ensure that function responses are grouped with their corresponding
   * function calls.
   *
   * @param events The list of events to rearrange.
   * @return The rearranged list of events.
   */
  fun rearrangeEventsForLatestFunctionResponse(
    events: List<Event>,
    keepLaterSplitTurnCalls: Boolean = false,
  ): List<Event> {
    if (events.size < 2) return events

    val lastEvent = events.last()
    val functionResponses = lastEvent.functionResponses()
    if (functionResponses.isEmpty()) return events

    val currentFunctionResponseIds = functionResponses.mapNotNull { it.id }.toSet()

    // An out-of-turn answer goes where its call stands.
    if (isOutOfTurnAnswer(lastEvent)) return events

    // Fast-path (parity with Java/Python): if the immediately-preceding event already contains a
    // matching function_call for the latest function_response, the history is already in the
    // canonical [..., model(function_call), function_response] shape, so return as-is. This
    // preserves the [user, model_fc, tool_fr] shape required when replaying out-of-band
    // long-running tool results, and prevents the merge logic from collapsing unrelated
    // intermediate events into the response.
    val penultimateCallIds = events[events.size - 2].functionCalls().mapNotNull { it.id }.toSet()
    if (currentFunctionResponseIds.any { it in penultimateCallIds }) {
      return events
    }

    // Otherwise scan backwards starting from the third-to-last event (skip the penultimate event
    // which we already know does not match).
    val functionCallEventIndex =
      findMatchingFunctionCallEvent(
        events,
        currentFunctionResponseIds,
        searchFromIndex = events.size - 3,
      )

    // Collect all events containing matching function responses between the function call event
    // and
    // now.
    val functionCallIds =
      events[functionCallEventIndex].functionCalls().mapNotNull { it.id }.toSet()
    val functionResponseEvents =
      events.subList(functionCallEventIndex + 1, events.size).filter { event ->
        val responses = event.functionResponses()
        responses.isNotEmpty() && responses.any { it.id in functionCallIds }
      }

    // An answer to an earlier call that came in meanwhile stays for the async step to pair.
    val earlierCallIds = events.subList(0, functionCallEventIndex).functionCallIds()
    val between = events.subList(functionCallEventIndex + 1, events.size - 1)
    val earlierCallResponses = mutableListOf<Event>()
    val laterCallEvents = mutableListOf<Event>()
    if (!keepLaterSplitTurnCalls) {
      between.filterTo(earlierCallResponses) { event ->
        val responses = event.functionResponses()
        responses.isNotEmpty() && responses.all { it.id in earlierCallIds }
      }
    } else {
      val activeEarlierCallIds = earlierCallIds.toMutableSet()
      val seenBetweenCallIds = mutableSetOf<String>()
      val activeBetweenCallIds = mutableSetOf<String>()
      var sawUserTurn = false
      for ((offset, event) in between.withIndex()) {
        val calls = event.functionCalls()
        if (calls.isNotEmpty()) {
          val ids = calls.mapNotNull { it.id }.toSet()
          val kept =
            !sawUserTurn &&
              ids.size == calls.size &&
              calls.all { call ->
                val id = call.id ?: return@all false
                id !in functionCallIds &&
                  id !in activeEarlierCallIds &&
                  id !in seenBetweenCallIds &&
                  between.subList(offset + 1, between.size).any { next ->
                    if (next.functionCalls().any { it.id == id }) return@all false
                    val r = next.functionResponses()
                    r.any { it.id == id && it.name == call.name } &&
                      r.all { it.id in ids || it.id in activeBetweenCallIds }
                  }
              }
          seenBetweenCallIds += ids
          if (kept) {
            activeBetweenCallIds += ids
            laterCallEvents += event
          } else {
            activeBetweenCallIds -= ids
            activeEarlierCallIds -= ids
          }
          continue
        }
        val responses = event.functionResponses()
        if (responses.isEmpty()) {
          if (event.content?.role == Role.USER) sawUserTurn = true
          continue
        }
        if (responses.all { it.id in activeBetweenCallIds }) {
          laterCallEvents += event
        } else if (responses.all { it.id in activeEarlierCallIds }) {
          earlierCallResponses += event
        }
      }
    }

    return events.subList(0, functionCallEventIndex + 1) +
      earlierCallResponses +
      mergeFunctionResponseEvents(functionResponseEvents) +
      laterCallEvents
  }

  /**
   * Merges a list of function_response events into one event.
   *
   * The key goal is to ensure:
   * 1. function_call and function_response are always of the same number.
   * 2. The function_call and function_response are consecutively in the content.
   *
   * @param responseEvents A list of function_response events. NOTE: responseEvents must fulfill
   *   these requirements:
   * 1. The list is in increasing order of timestamp;
   * 2. the first event is the initial function_response event;
   * 3. all later events should contain at least one function_response part that related to the
   *    function_call event. Caveat: This implementation doesn't support when a parallel
   *    function_call event contains async function_call of the same name.
   *
   * @return A merged event, that is
   * 1. All later function_response will replace function_response part in the initial
   *    function_response event.
   * 2. All non-function_response parts will be appended to the part list of the initial
   *    function_response event.
   */
  private fun mergeFunctionResponseEvents(responseEvents: List<Event>): Event {
    if (responseEvents.isEmpty()) {
      throw IllegalArgumentException("responseEvents cannot be empty")
    }

    // Base event is the first one (Python: function_response_events[0])
    // We start with a deep copy of it (conceptually, in Kotlin we copy and modify)
    val baseEvent = responseEvents[0]
    val mergedParts =
      baseEvent.content?.parts?.toMutableList()
        ?: throw IllegalArgumentException(
          "There should be at least one function_response part in the first event."
        )

    if (mergedParts.isEmpty()) {
      throw IllegalArgumentException(
        "There should be at least one function_response part in the first event."
      )
    }

    // Index existing function responses in the base event by ID
    val partIndicesInMergedEvent = mutableMapOf<String, Int>()
    mergedParts.forEachIndexed { index, part ->
      val id = part.functionResponse?.id
      if (id != null) {
        partIndicesInMergedEvent[id] = index
      }
    }

    // Iterate through subsequent events
    for (event in responseEvents.drop(1)) {
      val parts =
        event.content?.parts
          ?: throw IllegalArgumentException("There should be at least one function_response part.")

      if (parts.isEmpty()) {
        throw IllegalArgumentException("There should be at least one function_response part.")
      }

      for (part in parts) {
        val functionResponse = part.functionResponse
        if (functionResponse != null) {
          val id =
            functionResponse.id
              ?: throw IllegalArgumentException("Function response ID cannot be null.")
          if (id in partIndicesInMergedEvent) {
            // Replace existing part (last-write-wins for same ID)
            mergedParts[partIndicesInMergedEvent[id]!!] = part
          } else {
            // Append new part and update index for future replacements if this ID appears again
            mergedParts.add(part)
            partIndicesInMergedEvent[id] = mergedParts.size - 1
          }
        } else {
          // Non-function response parts are just appended
          mergedParts.add(part)
        }
      }
    }

    // Return copy of baseEvent with updated content.
    return baseEvent.copy(content = Content(role = baseEvent.content.role, parts = mergedParts))
  }

  /** Rearrange the async function_response events in the history. */
  private fun rearrangeEventsForAsyncFunctionResponsesInHistory(events: List<Event>): List<Event> {
    // 1. Pair each response with the latest preceding call of that ID, keeping the last update.
    val callEventIndicesById = mutableMapOf<String, MutableList<Int>>()
    events.forEachIndexed { index, event ->
      if (event.functionResponses().isNotEmpty()) return@forEachIndexed
      for (call in event.functionCalls()) {
        val id = call.id ?: continue
        callEventIndicesById.getOrPut(id) { mutableListOf() }.add(index)
      }
    }

    val responseEventIndexByCall = mutableMapOf<Int, MutableMap<String, Int>>()
    events.forEachIndexed { responseIndex, event ->
      for (response in event.functionResponses()) {
        val functionCallId = response.id ?: continue
        val callIndices = callEventIndicesById[functionCallId] ?: continue
        val owningCallIndex = callIndices.lastOrNull { it < responseIndex } ?: callIndices.first()
        responseEventIndexByCall.getOrPut(owningCallIndex) { mutableMapOf() }[functionCallId] =
          responseIndex
      }
    }

    // 2. Process events
    val processedResponseIndices = mutableSetOf<Int>()
    return buildList {
      events.forEachIndexed { index, event ->
        if (event.functionResponses().isNotEmpty()) {
          // Function responses are handled when processing their corresponding function calls
          return@forEachIndexed
        }

        add(event)

        val functionCalls = event.functionCalls()
        if (functionCalls.isNotEmpty()) {
          val responsesForCall = responseEventIndexByCall[index].orEmpty()
          val functionResponseEventIndices =
            functionCalls
              .mapNotNull { call -> call.id?.let { responsesForCall[it] } }
              .distinct()
              .sorted()
              .filter { processedResponseIndices.add(it) }

          if (functionResponseEventIndices.isNotEmpty()) {
            if (functionResponseEventIndices.size == 1) {
              add(events[functionResponseEventIndices.first()])
            } else {
              // Merge all async function responses as one response event
              val responsesToMerge = functionResponseEventIndices.map { events[it] }
              add(mergeFunctionResponseEvents(responsesToMerge))
            }
          }
        }
      }
    }
  }

  // Helper to actually remove IDs, returning new Content if changed
  private fun stripClientFunctionCallIds(content: Content): Content {
    val parts = content.parts
    if (parts.isEmpty()) return content

    val newParts = parts.map { part ->
      val functionCall = part.functionCall
      val functionResponse = part.functionResponse

      when {
        functionCall?.id?.startsWith(AF_FUNCTION_CALL_ID_PREFIX) == true -> {
          part.copy(functionCall = functionCall.copy(id = null))
        }
        functionResponse?.id?.startsWith(AF_FUNCTION_CALL_ID_PREFIX) == true -> {
          part.copy(functionResponse = functionResponse.copy(id = null))
        }
        else -> part
      }
    }
    return Content(role = content.role, parts = newParts)
  }

  companion object {
    private val logger = LoggerFactory.getLogger(HistoryRewriterProcessor::class)
    private const val AF_FUNCTION_CALL_ID_PREFIX = "adk-"
    private val FRAMEWORK_ANSWER_NAMES =
      setOf(
        FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME,
        FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
      )
    private const val SINGLE_TURN_NUDGE =
      "Important: You will not receive any user replies or clarifications." +
        " Complete the task using only the information provided above."
  }
}

/**
 * The [Event.customMetadata] key that marks an answer a live run records out of its call's turn: a
 * stream's final answer, once the stream stops or ends, or a background call's answer. Its value
 * predates background calls and is kept because stored sessions carry it.
 */
internal const val OUT_OF_TURN_ANSWER_KEY = "adk_stream_final_answer"
