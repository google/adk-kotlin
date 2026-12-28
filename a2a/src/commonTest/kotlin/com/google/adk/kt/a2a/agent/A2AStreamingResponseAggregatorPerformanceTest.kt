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

import com.google.adk.kt.events.Event
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

class A2AStreamingResponseAggregatorPerformanceTest {

  private fun aggregateChunks(chunkCount: Int, chunkText: String): String {
    val aggregator = A2AStreamingResponseAggregator("inv-1", "remote-agent")
    val chunkEvent =
      Event(
        author = "remote-agent",
        invocationId = "inv-1",
        partial = true,
        content = modelMessage(chunkText),
      )
    repeat(chunkCount) {
      aggregator.processEvent(
        adkEvent = chunkEvent,
        isCompleted = false,
        shouldBuffer = true,
        shouldResetBuffer = false,
      )
    }
    val finalEvents =
      aggregator.processEvent(
        adkEvent = Event(author = "remote-agent", invocationId = "inv-1"),
        isCompleted = true,
        shouldBuffer = false,
        shouldResetBuffer = false,
      )
    return finalEvents.single().content!!.parts.single().text!!
  }

  @Test
  fun streamingTextAggregation_scalesLinearly() {
    val chunk = "0123456789abcdefghij"
    // Warm up JIT before measuring.
    repeat(3) { assertEquals(2_000 * chunk.length, aggregateChunks(2_000, chunk).length) }

    val smallCount = 8_000
    val largeCount = smallCount * 4
    val smallSamplesNs = mutableListOf<Long>()
    val largeSamplesNs = mutableListOf<Long>()
    var lastAggregated = ""

    // Interleave small and 4x runs to cancel out GC/thermal drift, then compare medians.
    repeat(5) {
      smallSamplesNs.add(
        measureTime {
            val res = aggregateChunks(smallCount, chunk)
            assertEquals(smallCount * chunk.length, res.length)
          }
          .inWholeNanoseconds
      )
      largeSamplesNs.add(
        measureTime {
            lastAggregated = aggregateChunks(largeCount, chunk)
            assertEquals(largeCount * chunk.length, lastAggregated.length)
          }
          .inWholeNanoseconds
      )
    }

    assertTrue(lastAggregated.startsWith(chunk) && lastAggregated.endsWith(chunk))
    val medianSmallNs = smallSamplesNs.sorted()[smallSamplesNs.size / 2].coerceAtLeast(1L)
    val medianLargeNs = largeSamplesNs.sorted()[largeSamplesNs.size / 2]
    val scalingRatio = medianLargeNs.toDouble() / medianSmallNs.toDouble()
    // 4x input scales ~4x for O(N) StringBuilder vs ~16x+ for O(N^2) String concatenation.
    assertTrue(
      scalingRatio < 10.0,
      "Expected near-linear scaling (ratio < 10.0 for 4x chunks), but median(${largeCount})=" +
        "${medianLargeNs / 1_000_000.0}ms vs median(${smallCount})=" +
        "${medianSmallNs / 1_000_000.0}ms (ratio=$scalingRatio).",
    )
  }

  @Test
  fun streamingTextAggregation_preservesDistinctThoughtAndAnswerRuns() {
    val aggregator = A2AStreamingResponseAggregator("inv-1", "remote-agent")
    val thoughtEvent =
      Event(
        author = "remote-agent",
        invocationId = "inv-1",
        partial = true,
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "t", thought = true))),
      )
    val answerEvent =
      Event(
        author = "remote-agent",
        invocationId = "inv-1",
        partial = true,
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "a", thought = false))),
      )

    repeat(100) {
      aggregator.processEvent(
        thoughtEvent,
        isCompleted = false,
        shouldBuffer = true,
        shouldResetBuffer = false,
      )
    }
    repeat(200) {
      aggregator.processEvent(
        answerEvent,
        isCompleted = false,
        shouldBuffer = true,
        shouldResetBuffer = false,
      )
    }
    val finalEvents =
      aggregator.processEvent(
        adkEvent = Event(author = "remote-agent", invocationId = "inv-1"),
        isCompleted = true,
        shouldBuffer = false,
        shouldResetBuffer = false,
      )

    val parts = finalEvents.single().content!!.parts
    assertEquals(2, parts.size)
    assertEquals(true, parts[0].thought)
    assertEquals("t".repeat(100), parts[0].text)
    assertEquals(false, parts[1].thought)
    assertEquals("a".repeat(200), parts[1].text)
  }

  @Test
  fun singlePartialLastChunk_flushesNonPartialAggregatedEvent() {
    val aggregator = A2AStreamingResponseAggregator("inv-1", "remote-agent")
    val singleChunk =
      Event(
        author = "remote-agent",
        invocationId = "inv-1",
        partial = true,
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "only-chunk"))),
      )

    val emitted =
      aggregator.processEvent(
        adkEvent = singleChunk,
        isCompleted = false,
        shouldBuffer = true,
        shouldResetBuffer = false,
        isLastChunk = true,
        isTaskUpdate = true,
      )

    assertEquals(2, emitted.size)
    assertEquals(true, emitted[0].partial)
    assertEquals(false, emitted[1].partial)
    assertEquals("only-chunk", emitted[1].content?.parts?.single()?.text)
    assertEquals("true", emitted[1].customMetadata?.get(A2A_METADATA_AGGREGATED))
  }
}
