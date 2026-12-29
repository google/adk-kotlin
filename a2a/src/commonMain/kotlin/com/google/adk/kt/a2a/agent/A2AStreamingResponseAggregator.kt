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
package com.google.adk.kt.a2a.agent

import com.google.adk.kt.a2a.converters.RemoteIdKeys
import com.google.adk.kt.events.Event
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.UsageMetadata

internal const val A2A_METADATA_AGGREGATED = "a2a:aggregated"

/**
 * Custom aggregator for A2A streaming responses.
 *
 * Note: This class is not thread-safe.
 */
internal class A2AStreamingResponseAggregator(
  private val invocationId: String,
  private val agentName: String,
) {
  private class BufferedTextPart(val template: Part, val text: StringBuilder)

  private val aggregatedParts = mutableListOf<BufferedTextPart>()
  // Metadata of the chunks in aggregatedParts: the latest of each field, custom metadata merged.
  private var bufferedGrounding: GroundingMetadata? = null
  private var bufferedUsage: UsageMetadata? = null
  private var bufferedErrorCode: String? = null
  private val bufferedCustomMetadata = mutableMapOf<String, Any?>()

  fun processEvent(
    adkEvent: Event,
    isCompleted: Boolean,
    shouldBuffer: Boolean,
    shouldResetBuffer: Boolean,
    isLastChunk: Boolean = false,
    isTaskUpdate: Boolean = false,
  ): List<Event> = buildList {
    // A task update without content, such as an error code alone, leaves the streamed text alone
    // unless it ends the artifact.
    if (isTaskUpdate && adkEvent.content == null && !isCompleted && !isLastChunk) {
      add(adkEvent)
      return@buildList
    }

    if (shouldResetBuffer) {
      clearBuffer()
    }

    val hasBufferedContent = aggregatedParts.isNotEmpty()

    // Terminal event with no content: merge and return early
    if (isCompleted && hasBufferedContent && adkEvent.content?.parts.isNullOrEmpty()) {
      add(
        adkEvent.copy(
          content = Content(role = Role.MODEL, parts = buildAggregatedParts()),
          groundingMetadata = adkEvent.groundingMetadata ?: bufferedGrounding,
          usageMetadata = adkEvent.usageMetadata ?: bufferedUsage,
          errorCode = adkEvent.errorCode ?: bufferedErrorCode,
          customMetadata =
            bufferedCustomMetadata +
              adkEvent.customMetadata.orEmpty() +
              (A2A_METADATA_AGGREGATED to "true"),
        )
      )
      clearBuffer()
      return@buildList
    }

    // Emit aggregated content if needed
    if (adkEvent.partial) {
      val addedToBuffer = bufferContent(adkEvent, shouldBuffer)

      if (isLastChunk && aggregatedParts.isNotEmpty()) {
        // Emit the partial last chunk, then the merged event. A partial last chunk with no text
        // still adds its metadata.
        if (!addedToBuffer) bufferMetadata(adkEvent)
        add(adkEvent)
        add(createAggregatedEvent(flushedBy = adkEvent))
        return@buildList
      }

      if (!addedToBuffer && hasBufferedContent) {
        // Partial event with no content to buffer (e.g. tool call).
        // Flush buffer before emitting this event.
        add(createAggregatedEvent(flushedBy = adkEvent))
      }
    } else {
      // Both terminal events with content and intermediate non-partials
      // flush the buffer here if there is buffered content.
      if (hasBufferedContent) {
        add(createAggregatedEvent(flushedBy = adkEvent))
      }
    }

    // Always emit the current event
    add(adkEvent)
  }

  private fun bufferContent(event: Event, shouldBuffer: Boolean): Boolean {
    if (!shouldBuffer) return false

    var updated = false
    for (part in event.content?.parts.orEmpty()) {
      part.text?.let { text ->
        val lastPart = aggregatedParts.lastOrNull()
        if (lastPart != null && lastPart.template.thought == part.thought) {
          lastPart.text.append(text)
        } else {
          aggregatedParts.add(BufferedTextPart(template = part, text = StringBuilder(text)))
        }
        updated = true
      }
    }
    if (updated) bufferMetadata(event)
    return updated
  }

  private fun buildAggregatedParts(): List<Part> =
    aggregatedParts.map { it.template.copy(text = it.text.toString()) }

  private fun bufferMetadata(event: Event) {
    event.groundingMetadata?.let { bufferedGrounding = it }
    // Usage is cumulative, so the latest chunk's is the total.
    event.usageMetadata?.let { bufferedUsage = it }
    event.errorCode?.let { bufferedErrorCode = it }
    // Task and context IDs come from the event that ends the merge, not from the chunks.
    bufferedCustomMetadata.putAll(event.customMetadata.orEmpty() - RemoteIdKeys.ALL)
  }

  private fun clearBuffer() {
    aggregatedParts.clear()
    bufferedGrounding = null
    bufferedUsage = null
    bufferedErrorCode = null
    bufferedCustomMetadata.clear()
  }

  /**
   * Merges the buffered text and metadata into one event in the branch, task and context of
   * [flushedBy].
   */
  private fun createAggregatedEvent(flushedBy: Event): Event {
    val ids = flushedBy.customMetadata.orEmpty().filterKeys { it in RemoteIdKeys.ALL }
    val event =
      Event(
        invocationId = invocationId,
        author = agentName,
        branch = flushedBy.branch,
        content = Content(role = Role.MODEL, parts = buildAggregatedParts()),
        turnComplete = false,
        groundingMetadata = bufferedGrounding,
        usageMetadata = bufferedUsage,
        errorCode = bufferedErrorCode,
        customMetadata = bufferedCustomMetadata + ids + (A2A_METADATA_AGGREGATED to "true"),
      )
    clearBuffer()
    return event
  }
}
