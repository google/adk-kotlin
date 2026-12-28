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

package com.google.adk.kt.plugins.agentanalytics

import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testToolContext
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceId
import io.opentelemetry.api.trace.TraceState
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class TraceManagerTest {

  private val traceManager = TraceManager()
  private val context =
    testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")

  @Test
  fun ensureInvocationSpan_reusesAValidAmbientSpan() {
    val ambient =
      SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault())

    Span.wrap(ambient).makeCurrent().use { traceManager.ensureInvocationSpan(context) }

    assertEquals(TRACE_ID, traceManager.getTraceId(context))
    assertEquals(SPAN_ID, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun ensureInvocationSpan_withoutAnAmbientSpan_mintsATraceIdPerInvocation() {
    val other = testInvocationContext(agent = DummyAgent("other_agent"), invocationId = "inv-2")
    traceManager.ensureInvocationSpan(context)
    traceManager.ensureInvocationSpan(other)
    val traceId = traceManager.getTraceId(context)

    val agentSpan = traceManager.pushSpanRecord(context, "agent:root_agent")

    assertNotNull(agentSpan.parentSpanId)
    assertTrue(traceId.matches(Regex("[0-9a-f]{32}")))
    assertEquals(traceId, traceManager.getTraceId(context))
    assertNotEquals(traceId, traceManager.getTraceId(other))
  }

  @Test
  fun ensureInvocationSpan_keepsTheSpansAnInvocationAlreadyHas() {
    traceManager.ensureInvocationSpan(context)
    val agentSpan = traceManager.pushSpan(context, "agent:root_agent")

    traceManager.ensureInvocationSpan(context)

    assertEquals(agentSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun ensureInvocationSpan_onAnotherContextOfTheOnlyRunOfItsInvocation_joinsThatRun() {
    // A context of the run that is no copy of the one it started with.
    val sibling = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    traceManager.openInvocation(context)
    val traceId = traceManager.getTraceId(context)
    val toolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")

    traceManager.ensureInvocationSpan(sibling)

    assertEquals(traceId, traceManager.getTraceId(sibling))
    assertSame(toolSpan, traceManager.popSpanRecord(sibling, "tool", "call-1"))
  }

  @Test
  fun popSpan_withOperationId_removesOnlyTheMatchingSpan() {
    traceManager.ensureInvocationSpan(context)
    val first = traceManager.pushSpanRecord(context, "tool", "call-1")
    val second = traceManager.pushSpanRecord(context, "tool", "call-2")

    assertEquals(first.spanId, traceManager.popSpan(context, "tool", "call-1")?.spanId)
    assertNull(traceManager.popSpan(context, "tool", "call-1"))
    assertEquals(second.spanId, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun popSpan_withOperationId_matchesTheKindToo() {
    traceManager.ensureInvocationSpan(context)
    val toolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")
    val otherSpan = traceManager.pushSpanRecord(context, "other", "call-1")

    assertEquals(toolSpan.spanId, traceManager.popSpan(context, "tool", "call-1")?.spanId)
    assertEquals(otherSpan.spanId, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun popSpan_withoutOperationId_popsOnlyTheTopSpan() {
    traceManager.ensureInvocationSpan(context)
    val llmSpan = traceManager.pushSpan(context, "llm_request")
    val toolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")

    assertNull(traceManager.popSpan(context, "llm_request"))
    assertEquals(toolSpan.spanId, traceManager.popSpan(context, "tool", "call-1")?.spanId)
    assertEquals(llmSpan, traceManager.popSpan(context, "llm_request")?.spanId)
  }

  @Test
  fun popSpanRecord_returnsTheRecordPushedAndLeavesTheSpanUnderIt() {
    traceManager.ensureInvocationSpan(context)
    val rootSpan = traceManager.getCurrentSpanId(context)
    val toolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")

    val popped = traceManager.popSpanRecord(context, "tool", "call-1")

    assertSame(toolSpan, popped)
    assertEquals(rootSpan, traceManager.getCurrentSpanId(context))
    assertNull(traceManager.popSpanRecord(context, "tool", "call-1"))
  }

  @Test
  fun unwindSpan_popsTheSpanAndEverySpanLeftAboveIt() {
    traceManager.ensureInvocationSpan(context)
    val invocationSpan = traceManager.getCurrentSpanId(context)
    val agentSpan = traceManager.pushSpan(context, "agent:root_agent")
    val unusedLlmSpan = traceManager.pushSpan(context, "llm_request")
    val unusedToolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")

    val unwound = traceManager.unwindSpan(context, "agent:root_agent")

    assertEquals(agentSpan, unwound?.spanId)
    assertEquals(invocationSpan, unwound?.parentSpanId)
    assertEquals(invocationSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun unwindSpan_matchesTheKindExactly() {
    traceManager.ensureInvocationSpan(context)
    val rootSpan = traceManager.pushSpan(context, "agent:root_agent")
    val unusedChildSpan = traceManager.pushSpan(context, "agent:root_agent_child")

    assertNull(traceManager.unwindSpan(context, "agent:root"))
    assertEquals(rootSpan, traceManager.unwindSpan(context, "agent:root_agent")?.spanId)
  }

  @Test
  fun unwindSpan_findsTheSpanOnAnEnclosingBranch() {
    traceManager.ensureInvocationSpan(context)
    val invocationSpan = traceManager.getCurrentSpanId(context)
    val child =
      testInvocationContext(
        agent = DummyAgent("child"),
        invocationId = "inv-1",
        branch = "root_agent.child",
      )

    val unwound = traceManager.unwindSpan(child, TraceManager.INVOCATION_KIND)

    assertEquals(invocationSpan, unwound?.spanId)
    assertNull(traceManager.getCurrentSpanId(context))
  }

  @Test
  fun pushAgentSpan_nestsUnderAnEnclosingAgentOfTheSameName() {
    traceManager.ensureInvocationSpan(context)
    // A context of the run for an inner run of the same agent, as a recursive agent has.
    val inner = context.copy()
    val outerSpan = traceManager.pushAgentSpan(context, "agent:root_agent")

    val innerSpan = traceManager.pushAgentSpan(inner, "agent:root_agent")

    assertEquals(
      TraceManager.SpanIds(innerSpan, outerSpan),
      traceManager.getCurrentSpanAndParent(inner),
    )
  }

  @Test
  fun unwindAgentSpan_popsTheSpanOfItsContextAndTheSpansLeftAboveIt() {
    traceManager.ensureInvocationSpan(context)
    val invocationSpan = traceManager.getCurrentSpanId(context)
    val agentSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val unusedLlmSpan = traceManager.pushSpan(context, "llm_request")
    val unusedToolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")

    val unwound = traceManager.unwindAgentSpan(context, "agent:root_agent", requireOwned = true)

    assertEquals(agentSpan, unwound?.spanId)
    assertEquals(invocationSpan, unwound?.parentSpanId)
    assertEquals(invocationSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun unwindAgentSpan_innerAgentOfTheSameName_popsItsOwnSpanAndLeavesTheOuterOne() {
    traceManager.ensureInvocationSpan(context)
    val inner = context.copy()
    val outerSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val innerSpan = traceManager.pushAgentSpan(inner, "agent:root_agent")
    val unusedToolSpan = traceManager.pushSpanRecord(inner, "tool", "call-1")

    val unwound = traceManager.unwindAgentSpan(inner, "agent:root_agent", requireOwned = true)

    assertEquals(innerSpan, unwound?.spanId)
    assertEquals(outerSpan, unwound?.parentSpanId)
    assertEquals(outerSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun unwindAgentSpan_requireOwnedOnAContextThatPushedNone_popsNothing() {
    traceManager.ensureInvocationSpan(context)
    val agentSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val toolSpan = traceManager.pushSpanRecord(context, "tool", "call-1")
    // An inner run of the same agent, whose span a failing earlier callback never let it push.
    val inner = context.copy()

    val unwound = traceManager.unwindAgentSpan(inner, "agent:root_agent", requireOwned = true)

    assertNull(unwound)
    assertEquals(
      TraceManager.SpanIds(toolSpan.spanId, agentSpan),
      traceManager.getCurrentSpanAndParent(context),
    )
  }

  @Test
  fun unwindAgentSpan_requireOwnedOnAContextWhoseSpanWasPopped_popsNothing() {
    traceManager.ensureInvocationSpan(context)
    val inner = context.copy()
    val outerSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val innerSpan = traceManager.pushAgentSpan(inner, "agent:root_agent")
    // The inner run's span is closed, and then a later callback for that run fails.
    assertEquals(innerSpan, traceManager.unwindAgentSpan(inner, "agent:root_agent")?.spanId)

    val unwound = traceManager.unwindAgentSpan(inner, "agent:root_agent", requireOwned = true)

    assertNull(unwound)
    assertEquals(outerSpan, traceManager.getCurrentSpanId(context))
    val outer = traceManager.unwindAgentSpan(context, "agent:root_agent", requireOwned = true)
    assertEquals(outerSpan, outer?.spanId)
  }

  @Test
  fun unwindAgentSpan_onAContextThatPushedNone_unwindsTheNewestSpanOfTheKind() {
    traceManager.ensureInvocationSpan(context)
    val invocationSpan = traceManager.getCurrentSpanId(context)
    val agentSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val unusedLlmSpan = traceManager.pushSpan(context, "llm_request")
    // Another context of the run, such as one that a test builds for each callback.
    val sibling = context.copy()

    val unwound = traceManager.unwindAgentSpan(sibling, "agent:root_agent")

    assertEquals(agentSpan, unwound?.spanId)
    assertEquals(invocationSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun unwindAgentSpan_ofASpanUnwoundWithAnEnclosingOne_returnsNullAndPopsNothing() {
    traceManager.ensureInvocationSpan(context)
    val inner = context.copy()
    val outerSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val innerSpan = traceManager.pushAgentSpan(inner, "agent:root_agent")
    // Unwinding by kind, as for a context that pushed no span, takes the newest: the inner one.
    assertEquals(innerSpan, traceManager.unwindSpan(context, "agent:root_agent")?.spanId)

    val unwound = traceManager.unwindAgentSpan(inner, "agent:root_agent")

    assertNull(unwound)
    assertEquals(outerSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun pushAgentSpan_afterADroppedContextIsCollected_forgetsTheSpanItNeverClosed() {
    val dropped = dropAContextWithItsSpanUnclosed()
    awaitCollected(dropped.context)
    // Only the record of the span each context owns still holds the dropped context's span.
    assertNotNull(dropped.spanId.get())

    awaitCollected(dropped.spanId) {
      val unusedSpanId = traceManager.pushAgentSpan(context, "agent:root_agent")
    }
  }

  @Test
  fun unwindAgentSpan_afterADroppedContextIsCollected_forgetsTheSpanItNeverClosed() {
    val dropped = dropAContextWithItsSpanUnclosed()
    awaitCollected(dropped.context)
    // Only the record of the span each context owns still holds the dropped context's span.
    assertNotNull(dropped.spanId.get())

    awaitCollected(dropped.spanId) {
      assertNull(traceManager.unwindAgentSpan(context, "agent:root_agent", requireOwned = true))
    }
  }

  @Test
  fun unwindAgentSpan_onAnotherBranch_leavesTheSpansOfThatBranch() {
    traceManager.ensureInvocationSpan(context)
    val parentSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val branchA =
      testInvocationContext(
        agent = DummyAgent("a"),
        invocationId = "inv-1",
        branch = "root_agent.a",
      )
    val branchB =
      testInvocationContext(
        agent = DummyAgent("b"),
        invocationId = "inv-1",
        branch = "root_agent.b",
      )
    val agentA = traceManager.pushAgentSpan(branchA, "agent:a")
    val agentB = traceManager.pushAgentSpan(branchB, "agent:b")

    val unwound = traceManager.unwindAgentSpan(branchA, "agent:a", requireOwned = true)

    assertEquals(agentA, unwound?.spanId)
    assertEquals(parentSpan, unwound?.parentSpanId)
    assertEquals(
      TraceManager.SpanIds(agentB, parentSpan),
      traceManager.getCurrentSpanAndParent(branchB),
    )
  }

  @Test
  fun pushSpanRecord_concurrentToolCallsShareTheEnclosingParent() {
    traceManager.ensureInvocationSpan(context)
    val agentSpan = traceManager.pushSpan(context, "agent:root_agent")

    val first = traceManager.pushSpanRecord(context, "tool", "call-1")
    val second = traceManager.pushSpanRecord(context, "tool", "call-2")

    assertEquals(agentSpan, first.parentSpanId)
    assertEquals(agentSpan, second.parentSpanId)
  }

  @Test
  fun getCurrentSpanAndParent_childBranchFallsBackToItsEnclosingBranch() {
    traceManager.ensureInvocationSpan(context)
    val agentSpan = traceManager.pushSpan(context, "agent:root_agent")
    val child =
      testInvocationContext(
        agent = DummyAgent("child"),
        invocationId = "inv-1",
        branch = "root_agent.child",
      )

    val childSpan = traceManager.pushSpanRecord(child, "agent:child")

    assertEquals(agentSpan, childSpan.parentSpanId)
    assertEquals(
      TraceManager.SpanIds(childSpan.spanId, agentSpan),
      traceManager.getCurrentSpanAndParent(child),
    )
    assertEquals(agentSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun siblingBranches_neverCloseEachOthersSpans() {
    traceManager.ensureInvocationSpan(context)
    val parentSpan = traceManager.pushSpan(context, "agent:root_agent")
    val branchA =
      testInvocationContext(
        agent = DummyAgent("a"),
        invocationId = "inv-1",
        branch = "root_agent.a",
      )
    val branchB =
      testInvocationContext(
        agent = DummyAgent("b"),
        invocationId = "inv-1",
        branch = "root_agent.b",
      )
    val agentA = traceManager.pushSpan(branchA, "agent:a")
    val llmA = traceManager.pushSpan(branchA, "llm_request")
    val agentB = traceManager.pushSpan(branchB, "agent:b")

    assertNull(traceManager.popSpan(branchB, "llm_request"))
    assertEquals(TraceManager.SpanIds(llmA, agentA), traceManager.getCurrentSpanAndParent(branchA))
    assertEquals(agentA, traceManager.unwindSpan(branchA, "agent:a")?.spanId)
    assertEquals(
      TraceManager.SpanIds(agentB, parentSpan),
      traceManager.getCurrentSpanAndParent(branchB),
    )
  }

  @Test
  fun timeToFirstToken_keepsTheFirstTokenRecorded() {
    val spanId = traceManager.pushSpan(context, "llm_request")
    assertNull(traceManager.timeToFirstToken(context, spanId))

    traceManager.recordFirstToken(context, spanId)
    val timeToFirstToken = traceManager.timeToFirstToken(context, spanId)
    traceManager.recordFirstToken(context, spanId)

    assertNotNull(timeToFirstToken)
    assertEquals(timeToFirstToken, traceManager.timeToFirstToken(context, spanId))
  }

  @Test
  fun elapsed_isTheTimeSinceAnOpenSpanStarted() {
    val spanId = traceManager.pushSpan(context, "llm_request")
    Thread.sleep(50)

    val elapsed = traceManager.elapsed(context, spanId)
    assertNotNull(elapsed)
    assertTrue(elapsed.toMillis() >= 40, "elapsed $elapsed")
    assertNotNull(traceManager.popSpan(context, "llm_request"))

    assertNull(traceManager.elapsed(context, spanId))
  }

  @Test
  fun invocationsNeverSeeEachOthersSpans() {
    val other = testInvocationContext(agent = DummyAgent("other_agent"), invocationId = "inv-2")
    traceManager.ensureInvocationSpan(context)
    val agentSpan = traceManager.pushSpan(context, "agent:root_agent")

    traceManager.ensureInvocationSpan(other)
    val otherSpan = traceManager.pushSpan(other, "agent:other_agent")
    traceManager.endInvocation(other)

    assertNotEquals(agentSpan, otherSpan)
    assertEquals(agentSpan, traceManager.getCurrentSpanId(context))
    assertNull(traceManager.getCurrentSpanId(other))
  }

  @Test
  fun getRootAgentName_isTheAgentEachInvocationStartedWith() {
    traceManager.ensureInvocationSpan(context)
    val subAgentContext =
      testInvocationContext(agent = DummyAgent("sub_agent"), invocationId = "inv-1")
    val other = testInvocationContext(agent = DummyAgent("other_agent"), invocationId = "inv-2")
    traceManager.ensureInvocationSpan(other)

    assertEquals("root_agent", traceManager.getRootAgentName(subAgentContext))
    assertEquals("other_agent", traceManager.getRootAgentName(other))
  }

  @Test
  fun acquireToolCallId_isStableForOneCallUntilReleased() {
    val toolContext = testToolContext(invocationContext = context)
    val otherCall = testToolContext(invocationContext = context)

    val id = traceManager.acquireToolCallId(toolContext)

    assertEquals(id, traceManager.acquireToolCallId(toolContext))
    assertNotEquals(id, traceManager.acquireToolCallId(otherCall))
    assertEquals(id, traceManager.releaseToolCallId(toolContext))
    assertNull(traceManager.releaseToolCallId(toolContext))
  }

  @Test
  fun endInvocation_dropsItsToolCallIds() {
    val toolContext = testToolContext(invocationContext = context)
    val id = traceManager.acquireToolCallId(toolContext)

    traceManager.endInvocation(context)

    assertNull(traceManager.releaseToolCallId(toolContext))
    assertNotEquals(id, traceManager.acquireToolCallId(toolContext))
  }

  @Test
  fun trackingMoreInvocationsThanTheCap_evictsTheLeastRecentlyUsed() {
    val capped = TraceManager(maxTrackedInvocations = 2)
    val contexts =
      (1..3).map {
        testInvocationContext(agent = DummyAgent("agent_$it"), invocationId = "inv-$it")
      }

    for (invocation in listOf(contexts[0], contexts[1], contexts[0], contexts[2])) {
      val unusedSpanId = capped.pushSpan(invocation, "agent:x")
    }

    assertNotNull(capped.getCurrentSpanId(contexts[0]))
    assertNull(capped.getCurrentSpanId(contexts[1]))
    assertNotNull(capped.getCurrentSpanId(contexts[2]))
  }

  @Test
  fun concurrentInvocations_eachPopTheirOwnSpans(): Unit = runBlocking {
    val allPopped =
      (1..20)
        .map { i ->
          async(Dispatchers.Default) {
            val invocation =
              testInvocationContext(agent = DummyAgent("agent_$i"), invocationId = "inv-$i")
            traceManager.ensureInvocationSpan(invocation)
            val spans = (1..50).map { traceManager.pushSpanRecord(invocation, "tool", "call-$it") }
            spans.withIndex().all { (index, span) ->
              traceManager.popSpan(invocation, "tool", "call-${index + 1}")?.spanId == span.spanId
            }
          }
        }
        .awaitAll()

    assertTrue(allPopped.all { it })
  }

  @Test
  fun parallelToolCallsInOneInvocation_eachPopTheirOwnSpan(): Unit = runBlocking {
    traceManager.ensureInvocationSpan(context)
    val invocationSpan = traceManager.getCurrentSpanId(context)

    val allPopped =
      (1..100)
        .map { i ->
          async(Dispatchers.Default) {
            val span = traceManager.pushSpanRecord(context, "tool", "call-$i")
            traceManager.popSpan(context, "tool", "call-$i")?.spanId == span.spanId
          }
        }
        .awaitAll()

    assertTrue(allPopped.all { it })
    assertEquals(invocationSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun openInvocation_runsSharingAnInvocationId_keepTheirSpansApart() {
    val first = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    val second = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    traceManager.openInvocation(first)
    traceManager.openInvocation(second)
    val secondRoot = traceManager.getCurrentSpanId(second)
    // The contexts of a run are copies of the one it started with.
    val firstCopy = first.copy(agent = DummyAgent("child"))

    val firstAgentSpan = traceManager.pushSpan(firstCopy, "agent:child")

    assertEquals(firstAgentSpan, traceManager.getCurrentSpanId(first))
    assertEquals(secondRoot, traceManager.getCurrentSpanId(second))
    assertNotEquals(traceManager.getTraceId(first), traceManager.getTraceId(second))
  }

  @Test
  fun endInvocation_ofARun_keepsTheSpansOfAnotherRunWithItsInvocationId() {
    val first = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    val second = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    traceManager.openInvocation(first)
    traceManager.openInvocation(second)
    val secondRoot = traceManager.getCurrentSpanId(second)

    traceManager.endInvocation(first)

    assertNotNull(secondRoot)
    assertEquals(secondRoot, traceManager.getCurrentSpanId(second))
  }

  @Test
  fun endedRun_findsNoStateRatherThanThatOfAnotherRunOfItsInvocation() {
    val first = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    val second = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    traceManager.openInvocation(first)
    traceManager.openInvocation(second)
    val secondRoot = traceManager.getCurrentSpanId(second)
    traceManager.endInvocation(first)
    // A late callback of the ended run comes with a copy of its context.
    val lateContext = first.copy(agent = DummyAgent("child"))

    val lateSpans = traceManager.getCurrentSpanAndParent(lateContext)
    traceManager.endInvocation(lateContext)

    assertEquals(TraceManager.SpanIds(spanId = null, parentSpanId = null), lateSpans)
    assertNotNull(secondRoot)
    assertEquals(secondRoot, traceManager.getCurrentSpanId(second))
  }

  @Test
  fun evictedRun_findsNoStateRatherThanThatOfAnotherRunOfItsInvocation() {
    val capped = TraceManager(maxTrackedInvocations = 1)
    val first = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    val second = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    capped.openInvocation(first)

    capped.openInvocation(second)

    assertNull(capped.getCurrentSpanId(first))
    assertNotNull(capped.getCurrentSpanId(second))
  }

  @Test
  fun contextOfNoRun_findsNoStateWhileSeveralRunsShareItsInvocation() {
    val first = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    val second = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")
    traceManager.openInvocation(first)
    traceManager.openInvocation(second)
    val unrelated = testInvocationContext(agent = DummyAgent("root_agent"), invocationId = "inv-1")

    assertNull(traceManager.getCurrentSpanId(unrelated))
  }

  @Test
  fun getTraceId_withoutARun_isTheUuidOfAnInvocationIdARunnerMinted() {
    val minted = testInvocationContext(invocationId = "e-0AF76519-16CD-43DD-8448-EB211C80319C")

    assertEquals(TRACE_ID, traceManager.getTraceId(minted))
  }

  @Test
  fun getTraceId_withoutARun_isDerivedFromAnyOtherInvocationId() {
    // The name-based UUID of "inv-1".
    assertEquals("a1dc238ac7743d3da41bf32dce1112ce", traceManager.getTraceId(context))
  }

  @Test
  fun getTraceId_withoutARun_isDerivedFromAnInvocationIdOfAllZeros() {
    // All zeros is no valid trace id, so each id maps to its name-based UUID.
    val derivedIds =
      mapOf(
        "00000000-0000-0000-0000-000000000000" to "9f89c84a559f3736b6a47ff8daed0d33",
        "e-00000000-0000-0000-0000-000000000000" to "23d43a106fd93d5692c5d28ec3cd28a7",
      )

    for ((invocationId, derivedId) in derivedIds) {
      val traceId = traceManager.getTraceId(testInvocationContext(invocationId = invocationId))

      assertTrue(TraceId.isValid(traceId), "trace id of $invocationId")
      assertEquals(derivedId, traceId)
    }
  }

  @Test
  fun getTraceId_withoutARun_prefersTheAmbientSpan() {
    val ambient =
      SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault())

    val traceId = Span.wrap(ambient).makeCurrent().use { traceManager.getTraceId(context) }

    assertEquals(TRACE_ID, traceId)
  }

  @Test
  fun clear_dropsTheStateOfEveryRun() {
    val other = testInvocationContext(agent = DummyAgent("other_agent"), invocationId = "inv-2")
    traceManager.openInvocation(context)
    traceManager.openInvocation(other)

    traceManager.clear()

    assertNull(traceManager.getCurrentSpanId(context))
    assertNull(traceManager.getCurrentSpanId(other))
  }

  @Test
  fun openInvocation_jobThatIsCancelled_dropsTheRunsState() {
    val job = Job()
    traceManager.openInvocation(context, job)

    job.cancel()

    assertNull(traceManager.getCurrentSpanId(context))
  }

  @Test
  fun openInvocation_jobThatFails_dropsTheRunsState() {
    val job = Job()
    traceManager.openInvocation(context, job)

    assertTrue(job.completeExceptionally(IllegalStateException("failed")))

    assertNull(traceManager.getCurrentSpanId(context))
  }

  @Test
  fun openInvocation_jobThatCompletes_keepsTheRunsState() {
    val job = Job()
    traceManager.openInvocation(context, job)
    val rootSpan = traceManager.getCurrentSpanId(context)

    assertTrue(job.complete())

    assertNotNull(rootSpan)
    assertEquals(rootSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun openInvocation_jobAlreadyCancelled_dropsTheRunsStateAtOnce() {
    val job = Job().apply { cancel() }

    traceManager.openInvocation(context, job)

    assertNull(traceManager.getCurrentSpanId(context))
  }

  @Test
  fun openInvocation_cancelledJobOfARunThatEnded_leavesTheNextRunItsState() {
    val job = Job()
    traceManager.openInvocation(context, job)
    traceManager.endInvocation(context)
    traceManager.openInvocation(context)
    val rootSpan = traceManager.getCurrentSpanId(context)

    job.cancel()

    assertNotNull(rootSpan)
    assertEquals(rootSpan, traceManager.getCurrentSpanId(context))
  }

  @Test
  fun cancelledRuns_dropTheirStatesWhileOthersAreCancelled(): Unit = runBlocking {
    val contexts =
      (1..20).map {
        testInvocationContext(agent = DummyAgent("agent_$it"), invocationId = "inv-$it")
      }
    val opened = contexts.map { CompletableDeferred<Unit>() }
    val runs = contexts.mapIndexed { index, invocation ->
      launch(Dispatchers.Default) {
        traceManager.openInvocation(invocation, coroutineContext[Job])
        assertTrue(opened[index].complete(Unit))
        awaitCancellation()
      }
    }
    for (signal in opened) signal.await()
    val openSpans = contexts.map { traceManager.getCurrentSpanId(it) }

    for (run in runs) run.cancel()
    runs.joinAll()

    assertTrue(openSpans.none { it == null })
    // A job runs its completion handlers once it is complete, which a join does not wait for.
    eventually { contexts.all { traceManager.getCurrentSpanId(it) == null } }
  }

  @Test
  fun toolErrorRecorded_isConsumedOnceAndOnlyByItsOwnCall() {
    val failedCall = testToolContext(invocationContext = context, functionCallId = "call-1")
    val callWithItsId = testToolContext(invocationContext = context, functionCallId = "call-1")
    traceManager.markToolErrorRecorded(failedCall)

    assertFalse(traceManager.consumeToolErrorRecorded(callWithItsId))
    assertTrue(traceManager.consumeToolErrorRecorded(failedCall))
    assertFalse(traceManager.consumeToolErrorRecorded(failedCall))
  }

  @Test
  fun clearToolErrorRecorded_forgetsTheError() {
    val toolContext = testToolContext(invocationContext = context)
    traceManager.markToolErrorRecorded(toolContext)

    traceManager.clearToolErrorRecorded(toolContext)

    assertFalse(traceManager.consumeToolErrorRecorded(toolContext))
  }

  @Test
  fun endInvocation_dropsTheErrorsRecorded() {
    val toolContext = testToolContext(invocationContext = context)
    traceManager.markToolErrorRecorded(toolContext)

    traceManager.endInvocation(context)

    assertFalse(traceManager.consumeToolErrorRecorded(toolContext))
  }

  @Test
  fun stashedToolSpan_isConsumedOnceAndOnlyByItsOwnCall() {
    val failedCall = testToolContext(invocationContext = context, functionCallId = "call-1")
    val callWithItsId = testToolContext(invocationContext = context, functionCallId = "call-1")
    val span = poppedSpan("tool")
    traceManager.stashFilteredToolSpan(failedCall, span)

    assertNull(traceManager.consumeStashedToolSpan(callWithItsId))
    assertEquals(span.spanId, traceManager.consumeStashedToolSpan(failedCall)?.spanId)
    assertNull(traceManager.consumeStashedToolSpan(failedCall))
  }

  @Test
  fun consumeStashedToolSpan_returnsTheIdsOfTheSpanAndTheTimeSinceItStarted() {
    traceManager.ensureInvocationSpan(context)
    val rootSpan = traceManager.getCurrentSpanId(context)
    val toolContext = testToolContext(invocationContext = context)
    val span = poppedSpan("tool")
    traceManager.stashFilteredToolSpan(toolContext, span)
    Thread.sleep(50)

    val consumed = traceManager.consumeStashedToolSpan(toolContext)

    assertNotNull(consumed)
    assertEquals(span.spanId, consumed.spanId)
    assertNotNull(rootSpan)
    assertEquals(rootSpan, consumed.parentSpanId)
    // The time runs until the span is consumed, not only until it was popped.
    assertTrue(consumed.duration.toMillis() >= 40, "duration ${consumed.duration}")
  }

  @Test
  fun recordStashedModelResponse_keepsTheSpanForTheChunksOfItsCallUntilAFinalResponse() {
    val failedCall = CallbackContext(invocationContext = context)
    val otherCall = CallbackContext(invocationContext = context)
    val span = poppedSpan("llm_request")
    traceManager.stashModelSpan(failedCall, span)

    val otherCallData = traceManager.recordStashedModelResponse(otherCall, partial = false)
    val chunkData = List(2) { traceManager.recordStashedModelResponse(failedCall, partial = true) }
    val finalData = traceManager.recordStashedModelResponse(failedCall, partial = false)
    val laterData = traceManager.recordStashedModelResponse(failedCall, partial = true)

    assertNull(otherCallData)
    assertEquals(List(3) { span.spanId }, (chunkData + finalData).map { it?.spanId })
    assertNull(laterData)
  }

  @Test
  fun recordStashedModelResponse_returnsTheIdsOfTheSpanAndKeepsTheTimeOfTheFirstResponse() {
    traceManager.ensureInvocationSpan(context)
    val rootSpan = traceManager.getCurrentSpanId(context)
    val callbackContext = CallbackContext(invocationContext = context)
    val span = poppedSpan("llm_request")
    traceManager.stashModelSpan(callbackContext, span)

    val chunkData = traceManager.recordStashedModelResponse(callbackContext, partial = true)
    Thread.sleep(50)
    val finalData = traceManager.recordStashedModelResponse(callbackContext, partial = false)

    assertNotNull(chunkData)
    assertNotNull(finalData)
    assertEquals(span.spanId, finalData.spanId)
    assertNotNull(rootSpan)
    assertEquals(rootSpan, finalData.parentSpanId)
    // The first response sets the time to the first token, which the final one keeps.
    assertEquals(chunkData.duration, chunkData.timeToFirstToken)
    assertEquals(chunkData.timeToFirstToken, finalData.timeToFirstToken)
    assertTrue(finalData.duration.toMillis() >= 40, "duration ${finalData.duration}")
  }

  @Test
  fun clearToolErrorRecorded_dropsTheSpanStashed() {
    val toolContext = testToolContext(invocationContext = context)
    traceManager.stashFilteredToolSpan(toolContext, poppedSpan("tool"))

    traceManager.clearToolErrorRecorded(toolContext)

    assertNull(traceManager.consumeStashedToolSpan(toolContext))
  }

  @Test
  fun clearStashedModelSpan_forgetsTheSpan() {
    val callbackContext = CallbackContext(invocationContext = context)
    traceManager.stashModelSpan(callbackContext, poppedSpan("llm_request"))

    traceManager.clearStashedModelSpan(callbackContext)

    assertNull(traceManager.recordStashedModelResponse(callbackContext, partial = true))
  }

  @Test
  fun markToolErrorRecorded_dropsTheSpanStashed() {
    val toolContext = testToolContext(invocationContext = context)
    traceManager.stashFilteredToolSpan(toolContext, poppedSpan("tool"))

    traceManager.markToolErrorRecorded(toolContext)

    assertNull(traceManager.consumeStashedToolSpan(toolContext))
    assertTrue(traceManager.consumeToolErrorRecorded(toolContext))
  }

  @Test
  fun endInvocation_dropsTheSpansStashed() {
    val toolContext = testToolContext(invocationContext = context)
    val callbackContext = CallbackContext(invocationContext = context)
    traceManager.stashFilteredToolSpan(toolContext, poppedSpan("tool"))
    traceManager.stashModelSpan(callbackContext, poppedSpan("llm_request"))

    traceManager.endInvocation(context)

    assertNull(traceManager.consumeStashedToolSpan(toolContext))
    assertNull(traceManager.recordStashedModelResponse(callbackContext, partial = false))
  }

  /** Returns the record of a span of [kind] that is pushed for [context] and popped again. */
  private fun poppedSpan(kind: String): TraceManager.SpanRecord {
    val unusedSpanId = traceManager.pushSpan(context, kind)
    return assertNotNull(traceManager.popSpanRecord(context, kind))
  }

  /** Weak references to a dropped context and to the id of the agent span it never closed. */
  private class DroppedSpan(
    val context: WeakReference<InvocationContext>,
    val spanId: WeakReference<String>,
  )

  /**
   * Pushes agent spans for [context] and an inner copy of it, then closes only [context]'s span.
   *
   * That pops both spans, and the copy is dropped without ever closing its own.
   */
  private fun dropAContextWithItsSpanUnclosed(): DroppedSpan {
    traceManager.ensureInvocationSpan(context)
    val outerSpan = traceManager.pushAgentSpan(context, "agent:root_agent")
    val inner = context.copy()
    val innerSpan = traceManager.pushAgentSpan(inner, "agent:root_agent")
    assertEquals(outerSpan, traceManager.unwindAgentSpan(context, "agent:root_agent")?.spanId)
    return DroppedSpan(WeakReference(inner), WeakReference(innerSpan))
  }

  /** Runs [beforeEachCollection] and collects garbage until [reference] is cleared. */
  private fun awaitCollected(reference: WeakReference<*>, beforeEachCollection: () -> Unit = {}) {
    val deadline = TimeSource.Monotonic.markNow() + 10.seconds
    while (reference.get() != null) {
      assertTrue(deadline.hasNotPassedNow(), "The referent was not garbage collected.")
      beforeEachCollection()
      System.gc()
      Thread.sleep(10)
    }
  }

  private suspend fun eventually(condition: () -> Boolean): Unit =
    withTimeout(5.seconds) { while (!condition()) delay(5) }

  private companion object {
    const val TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
    const val SPAN_ID = "b7ad6b7169203331"
  }
}
