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

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.BeforeAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.plugins.PluginManager
import com.google.adk.kt.telemetry.Telemetry
import com.google.adk.kt.telemetry.TelemetryAttributes
import com.google.adk.kt.testing.DummyTracer
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testHttpBearerConfig
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.workflow.NodeInterruptedException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Tests for [BaseAgent] name validation, its resumability state helpers, the events its agent
 * callbacks produce, and its live entry point.
 */
class BaseAgentTest {

  @Test
  fun loadAgentState_stateNotInContext_returnsMapperResultForNull() {
    val agent = StateTestAgent()
    val context = testInvocationContext(agent = agent)

    val state = agent.loadState(context)

    assertNull(state)
  }

  @Test
  fun loadAgentState_stateInContext_returnsMappedState() {
    val agent = StateTestAgent()
    val context =
      testInvocationContext(
        agent = agent,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
    context.agentStates[agent.name] = TestAgentState(testField = "resumed").toStateValue()

    val state = agent.loadState(context)

    assertEquals(TestAgentState(testField = "resumed"), state)
  }

  /** Mirrors Python's `test_set_and_load_agent_state_keyed_by_node_path`. */
  @Test
  fun loadAgentState_sameAgentInTwoWorkflowNodes_keepsEachNodesState() {
    val agent = StateTestAgent(name = "helper")
    val context =
      testInvocationContext(
        agent = agent,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
    val first = context.inNode("wf@1/helper@1")
    val second = context.inNode("wf@1/helper@2")
    val firstState = TestAgentState(testField = "step 1")

    first.setAgentState("helper", firstState.toStateValue())
    second.setAgentState("helper", endOfAgent = true)

    assertEquals<Map<String, TypedData>>(
      mapOf("wf@1/helper@1" to firstState.toStateValue()),
      context.agentStates,
    )
    assertEquals(mapOf("wf@1/helper@1" to false, "wf@1/helper@2" to true), context.endOfAgents)
    assertEquals(firstState, agent.loadState(first))
    assertNull(agent.loadState(second))
  }

  @Test
  fun loadAgentState_inWorkflowNodeWithStateUnderItsName_loadsThatState() {
    val agent = StateTestAgent(name = "helper")
    val context = testInvocationContext(agent = agent).inNode("wf@1/helper@1")
    context.agentStates["helper"] = TestAgentState(testField = "by name").toStateValue()

    val state = agent.loadState(context)

    assertEquals(TestAgentState(testField = "by name"), state)
  }

  @Test
  fun loadAgentState_inEndedWorkflowNodeWithStateUnderItsName_returnsNull() {
    val agent = StateTestAgent(name = "helper")
    val context = testInvocationContext(agent = agent).inNode("wf@1/helper@1")
    context.agentStates["helper"] = TestAgentState(testField = "stale").toStateValue()
    context.setAgentState("helper", endOfAgent = true)

    val state = agent.loadState(context)

    assertNull(state)
  }

  @Test
  fun setAgentState_nullInWorkflowNode_clearsNodePathEntry() {
    val agent = StateTestAgent(name = "helper")
    val context =
      testInvocationContext(
        agent = agent,
        resumabilityConfig = ResumabilityConfig(isResumable = true),
      )
    val node = context.inNode("wf@1/helper@1")
    node.setAgentState("helper", TestAgentState(testField = "step 1").toStateValue())

    node.setAgentState("helper")

    assertNull(context.agentStates["wf@1/helper@1"])
    assertNull(context.endOfAgents["wf@1/helper@1"])
  }

  @Test
  fun createStateEvent_populatesInvocationIdAuthorBranchAndAgentState() {
    val agent = StateTestAgent()
    val context = testInvocationContext(agent = agent, branch = "test_branch")
    val state = TestAgentState(testField = "checkpoint")

    val event = agent.createState(context, state)

    assertEquals(context.invocationId, event.invocationId)
    assertEquals(agent.name, event.author)
    assertEquals("test_branch", event.branch)
    assertEquals(state.toStateValue(), event.actions.agentState)
  }

  @Test
  fun construct_nameWithHyphen_isAccepted() {
    val agent = StateTestAgent(name = "my-agent")

    assertEquals("my-agent", agent.name)
  }

  @Test
  fun construct_nameWithSpace_isAccepted() {
    val agent = StateTestAgent(name = "my agent")

    assertEquals("my agent", agent.name)
  }

  @Test
  fun construct_nameWithDot_isAccepted() {
    val agent = StateTestAgent(name = "my.agent")

    assertEquals("my.agent", agent.name)
  }

  @Test
  fun construct_nameStartingWithUnderscore_isAccepted() {
    val agent = StateTestAgent(name = "_agent")

    assertEquals("_agent", agent.name)
  }

  @Test
  fun construct_emptyName_throwsIllegalArgumentException() {
    assertFailsWith<IllegalArgumentException> { StateTestAgent(name = "") }
  }

  @Test
  fun construct_nameWithTrailingHyphen_throwsIllegalArgumentException() {
    assertFailsWith<IllegalArgumentException> { StateTestAgent(name = "agent-") }
  }

  @Test
  fun construct_nameWithUnsupportedCharacter_throwsIllegalArgumentException() {
    assertFailsWith<IllegalArgumentException> { StateTestAgent(name = "my@agent") }
  }

  @Test
  fun construct_reservedNameUser_throwsIllegalArgumentException() {
    assertFailsWith<IllegalArgumentException> { StateTestAgent(name = "user") }
  }

  @Test
  fun construct_reservedNameIsCaseSensitive_acceptsCapitalizedUser() {
    val agent = StateTestAgent(name = "User")

    assertEquals("User", agent.name)
  }

  @Test
  fun runLiveImpl_agentWithoutLiveSupport_throwsWhenCollectedNotWhenCalled(): Unit = runBlocking {
    val agent = StateTestAgent()
    val work = agent.liveWork(testInvocationContext(agent = agent))

    assertFailsWith<UnsupportedOperationException> { work.toList() }
  }

  @Test
  fun runLive_beforeAgentCallbackBreaks_skipsTheLiveWork() = runBlocking {
    val skipped = modelMessage("skipped")
    val agent =
      LiveTestAgent(
        beforeAgentCallbacks = listOf(BeforeAgentCallback { CallbackChoice.Break(skipped) })
      )

    val events = agent.runLive(testInvocationContext(agent = agent)).toList()

    assertEquals(listOf<Content?>(skipped), events.map { it.content })
    assertEquals(0, agent.liveRuns)
  }

  @Test
  fun runLive_afterAgentCallbackBreaks_appendsItsContentAfterTheLiveEvents() = runBlocking {
    val after = modelMessage("after")
    val agent =
      LiveTestAgent(
        afterAgentCallbacks = listOf(AfterAgentCallback { CallbackChoice.Break(after) })
      )

    val events = agent.runLive(testInvocationContext(agent = agent)).toList()

    assertEquals(listOf<Content?>(LiveTestAgent.SPOKEN, after), events.map { it.content })
  }

  @OptIn(ExperimentalAuthApi::class)
  @Test
  fun runAsync_afterAgentCallbackRequestsCredential_emitsAnEventWithTheRequest() = runBlocking {
    val config = testHttpBearerConfig()
    val agent =
      LiveTestAgent(
        afterAgentCallbacks =
          listOf(
            AfterAgentCallback { context ->
              context.eventActions.requestedAuthConfigs["call_1"] = config
              CallbackChoice.Continue(Unit)
            }
          )
      )

    val events = agent.runAsync(testInvocationContext(agent = agent)).toList()

    assertEquals(mapOf("call_1" to config), events.single().actions.requestedAuthConfigs)
  }

  @Test
  fun runLive_tracesAnInvokeAgentSpan() = runBlocking {
    val tracer = DummyTracer()
    Telemetry.setTracerForTest(tracer)
    try {
      val agent = LiveTestAgent()

      agent.runLive(testInvocationContext(agent = agent)).toList()

      val span = tracer.recordedSpans.single { it.name == "invoke_agent live_agent" }
      assertEquals("invoke_agent", span.attributes[TelemetryAttributes.GEN_AI_OPERATION_NAME])
    } finally {
      Telemetry.resetTracer()
    }
  }

  @Test
  fun runAsync_whenAgentFails_notifiesOnAgentErrorThenReRaises() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val failure = IllegalStateException("agent crashed")
    val agent = CrashingAgent(crashError = failure)

    val thrown =
      assertFailsWith<RuntimeException> { agent.runAsync(contextWith(agent, plugin)).toList() }

    assertSame(failure, thrown)
    assertEquals(1, plugin.agentErrors.size)
    assertEquals("crash_agent", plugin.agentErrors[0].first)
    assertSame(failure, plugin.agentErrors[0].second)
  }

  @Test
  fun runAsync_whenAgentFails_skipsAfterAgent() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = CrashingAgent(crashError = IllegalStateException("agent crashed"))

    assertFailsWith<RuntimeException> { agent.runAsync(contextWith(agent, plugin)).toList() }

    assertFalse(plugin.afterAgentCalled)
  }

  @Test
  fun runAsync_whenBeforeAgentCallbackFails_notifiesOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent =
      object :
        BaseAgent(
          name = "good_agent",
          beforeAgentCallbacks =
            listOf(BeforeAgentCallback { throw IllegalStateException("before boom") }),
        ) {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()
      }

    val thrown =
      assertFailsWith<RuntimeException> { agent.runAsync(contextWith(agent, plugin)).toList() }

    assertEquals("before boom", thrown.message)
    assertEquals(1, plugin.agentErrors.size)
    assertEquals("good_agent", plugin.agentErrors[0].first)
    assertFalse(plugin.afterAgentCalled)
  }

  @Test
  fun runAsync_whenAfterAgentCallbackFails_notifiesOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent =
      object :
        BaseAgent(
          name = "good_agent",
          afterAgentCallbacks =
            listOf(AfterAgentCallback { throw IllegalStateException("after boom") }),
        ) {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()
      }

    val thrown =
      assertFailsWith<RuntimeException> { agent.runAsync(contextWith(agent, plugin)).toList() }

    assertEquals("after boom", thrown.message)
    assertEquals(1, plugin.agentErrors.size)
    assertEquals("good_agent", plugin.agentErrors[0].first)
  }

  @Test
  fun runAsync_whenAgentSucceeds_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = SuccessEmittingAgent()

    val events = agent.runAsync(contextWith(agent, plugin)).toList()

    assertTrue(events.isNotEmpty())
    assertTrue(plugin.agentErrors.isEmpty())
    assertTrue(plugin.afterAgentCalled)
  }

  @Test
  fun runAsync_whenAgentCancels_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = CrashingAgent(crashError = CancellationException("cancelled"))

    assertFailsWith<CancellationException> { agent.runAsync(contextWith(agent, plugin)).toList() }

    assertTrue(plugin.agentErrors.isEmpty())
  }

  @Test
  fun runAsync_whenAgentTimesOut_notifiesOnAgentError(): Unit = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent =
      object : BaseAgent(name = "timing_out") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          withTimeout(1.milliseconds) { awaitCancellation() }
        }
      }

    assertFailsWith<TimeoutCancellationException> {
      agent.runAsync(contextWith(agent, plugin)).toList()
    }

    assertEquals("timing_out", plugin.agentErrors.single().first)
    assertIs<TimeoutCancellationException>(plugin.agentErrors.single().second)
  }

  @Test
  fun runAsync_whenTimedOutByAnOuterScope_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    var entered = false
    val agent =
      object : BaseAgent(name = "hanging") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          entered = true
          awaitCancellation()
        }
      }
    val context = contextWith(agent, plugin)

    assertFailsWith<TimeoutCancellationException> {
      withTimeout(50.milliseconds) { agent.runAsync(context).toList() }
    }

    assertTrue(entered)
    assertEquals(emptyList(), plugin.agentErrors)
  }

  @Test
  fun runAsync_whenTeardownTimesOutAfterCancel_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    var entered = false
    var teardownTimedOut = false
    val agent =
      object : BaseAgent(name = "timing_out_on_cancel") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          try {
            entered = true
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              try {
                withTimeout(1.milliseconds) { awaitCancellation() }
              } catch (e: TimeoutCancellationException) {
                teardownTimedOut = true
                throw e
              }
            }
          }
        }
      }
    val context = contextWith(agent, plugin)

    assertFailsWith<TimeoutCancellationException> {
      withTimeout(50.milliseconds) { agent.runAsync(context).toList() }
    }

    assertTrue(entered)
    assertTrue(teardownTimedOut)
    assertEquals(emptyList(), plugin.agentErrors)
  }

  @Test
  fun runAsync_whenCleanupFailsAfterCancel_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent =
      object : BaseAgent(name = "failing_cleanup") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> =
          flow<Event> { awaitCancellation() }.onCompletion { error("cleanup") }
      }
    val thrown =
      assertFailsWith<IllegalStateException> {
        withTimeout(50.milliseconds) { agent.runAsync(contextWith(agent, plugin)).toList() }
      }
    assertEquals("cleanup", thrown.message)
    assertEquals(emptyList(), plugin.agentErrors)
  }

  @Test
  fun runAsync_whenCollectorTimesOut_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = SuccessEmittingAgent()

    assertFailsWith<TimeoutCancellationException> {
      agent.runAsync(contextWith(agent, plugin)).collect {
        withTimeout(1.milliseconds) { awaitCancellation() }
      }
    }

    assertTrue(plugin.agentErrors.isEmpty())
  }

  @Test
  fun runLive_whenAgentFails_notifiesOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = CrashingAgent(crashError = IllegalStateException("agent crashed"))

    assertFailsWith<RuntimeException> { agent.runLive(contextWith(agent, plugin)).toList() }

    assertEquals(1, plugin.agentErrors.size)
    assertEquals("crash_agent", plugin.agentErrors[0].first)
  }

  @Test
  fun runAsync_whenOnAgentErrorPluginThrows_notifiesLaterPluginsAndRethrowsAgentError() =
    runBlocking {
      val failure = IllegalStateException("boom")
      val agent = CrashingAgent(crashError = failure)
      val calls = mutableListOf<String>()
      val throwingPlugin =
        object : Plugin {
          override val name = "throwing_on_agent_error"

          override suspend fun onAgentError(context: CallbackContext, error: Throwable) {
            calls.add("throwing")
            throw IllegalStateException("plugin failed")
          }
        }
      var secondPluginSaw: Throwable? = null
      val recordingPlugin =
        object : Plugin {
          override val name = "recording_on_agent_error"

          override suspend fun onAgentError(context: CallbackContext, error: Throwable) {
            calls.add("recording")
            secondPluginSaw = error
          }
        }
      val thrown =
        assertFailsWith<IllegalStateException> {
          agent.runAsync(contextWith(agent, throwingPlugin, recordingPlugin)).toList()
        }

      assertEquals("boom", thrown.message)
      assertEquals(listOf("throwing", "recording"), calls)
      assertSame(failure, secondPluginSaw)
    }

  @Test
  fun runAsync_whenDownstreamCollectorThrows_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = SuccessEmittingAgent()
    val collectorFailure = IllegalStateException("collector boom")

    val thrown =
      assertFailsWith<IllegalStateException> {
        agent.runAsync(contextWith(agent, plugin)).collect { throw collectorFailure }
      }

    assertSame(collectorFailure, thrown)
    assertTrue(plugin.agentErrors.isEmpty())
  }

  @Test
  fun runAsync_whenAgentPausesForInput_doesNotNotifyOnAgentError() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val agent = CrashingAgent(crashError = NodeInterruptedException())

    assertFailsWith<NodeInterruptedException> {
      agent.runAsync(contextWith(agent, plugin)).toList()
    }

    assertTrue(plugin.agentErrors.isEmpty())
  }

  @Test
  fun runAsync_whenCleanupThrowsAfterAnEarlyStop_notifiesOnAgentErrorOnce() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val cleanupFailure = IllegalStateException("cleanup")
    val agent =
      object : BaseAgent(name = "cleanup_agent") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          try {
            emit(Event(author = name, invocationId = context.invocationId))
            emit(Event(author = name, invocationId = context.invocationId))
          } finally {
            throw cleanupFailure
          }
        }
      }

    val thrown =
      assertFailsWith<IllegalStateException> { agent.runAsync(contextWith(agent, plugin)).first() }

    assertSame(cleanupFailure, thrown)
    assertEquals(1, plugin.agentErrors.size)
    assertSame(cleanupFailure, plugin.agentErrors[0].second)
  }

  @Test
  fun runAsync_whenASubAgentFails_notifiesOnAgentErrorForEachEnclosingAgent() = runBlocking {
    val plugin = AgentErrorTrackingPlugin()
    val failure = IllegalStateException("agent crashed")
    val sequential =
      SequentialAgent(name = "seq", subAgents = listOf(CrashingAgent(crashError = failure)))

    val thrown =
      assertFailsWith<RuntimeException> {
        sequential.runAsync(contextWith(sequential, plugin)).toList()
      }

    assertSame(failure, thrown)
    assertEquals(listOf("crash_agent", "seq"), plugin.agentErrors.map { it.first })
    assertSame(failure, plugin.agentErrors[0].second)
    assertSame(failure, plugin.agentErrors[1].second)
  }

  @Test
  fun runAsync_whenAgentRethrowsACopyOfTheCollectorsException_doesNotNotifyOnAgentError() =
    runBlocking {
      val plugin = AgentErrorTrackingPlugin()
      val agent =
        object : BaseAgent(name = "copier") {
          override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
            try {
              emit(Event(author = name, invocationId = context.invocationId))
            } catch (e: IllegalStateException) {
              // A same-class copy caused by the original, as kotlinx's stack-trace recovery makes.
              throw IllegalStateException(e.message, e)
            }
          }
        }

      assertFailsWith<IllegalStateException> {
        agent.runAsync(contextWith(agent, plugin)).collect {
          throw IllegalStateException("collector boom")
        }
      }

      assertTrue(plugin.agentErrors.isEmpty())
    }
}

/** Builds a [testInvocationContext] whose plugin manager holds [plugins]. */
private fun contextWith(agent: BaseAgent, vararg plugins: Plugin): InvocationContext =
  testInvocationContext(agent = agent).copy(pluginManager = PluginManager(plugins.toList()))

/** An agent whose async and live work both raise [crashError]. */
private class CrashingAgent(private val crashError: Throwable) : BaseAgent(name = "crash_agent") {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow { throw crashError }

  override fun runLiveImpl(context: InvocationContext): Flow<Event> = flow { throw crashError }
}

/** An agent that emits one event and completes successfully. */
private class SuccessEmittingAgent : BaseAgent(name = "good_agent") {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
    emit(Event(author = name, invocationId = context.invocationId))
  }
}

/** Records the agents reported to [onAgentError], then yields, and whether [afterAgent] ran. */
private class AgentErrorTrackingPlugin : Plugin {
  override val name = "agent_error_tracker"
  val agentErrors = mutableListOf<Pair<String, Throwable>>()
  var afterAgentCalled = false

  override suspend fun onAgentError(context: CallbackContext, error: Throwable) {
    agentErrors.add(context.agent.name to error)
    yield()
  }

  override suspend fun afterAgent(context: CallbackContext): CallbackChoice<Unit, Content> {
    afterAgentCalled = true
    return CallbackChoice.Continue(Unit)
  }
}

/** A minimal [AgentState] with a single string field, mirroring Python's `_TestAgentState`. */
private data class TestAgentState(val testField: String = "") : AgentState {
  override fun toStateValue(): TypedData.MapValue =
    TypedData.MapValue(mapOf(TEST_FIELD_KEY to TypedData.StringValue(testField)))

  companion object {
    private const val TEST_FIELD_KEY = "test_field"

    fun fromValue(value: TypedData?): TestAgentState? {
      val fields = (value as? TypedData.MapValue)?.fields ?: return null
      return TestAgentState((fields[TEST_FIELD_KEY] as? TypedData.StringValue)?.value ?: "")
    }
  }
}

/** A [BaseAgent] that exposes the protected resumability helpers for testing. */
private class StateTestAgent(name: String = "test_agent") : BaseAgent(name = name) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()

  fun loadState(context: InvocationContext): TestAgentState? =
    loadAgentState(context) { TestAgentState.fromValue(it) }

  fun createState(context: InvocationContext, state: AgentState): Event =
    createStateEvent(context, state)

  fun liveWork(context: InvocationContext): Flow<Event> = runLiveImpl(context)
}

/** A [BaseAgent] whose live work emits one event and counts its runs. */
private class LiveTestAgent(
  beforeAgentCallbacks: List<BeforeAgentCallback> = emptyList(),
  afterAgentCallbacks: List<AfterAgentCallback> = emptyList(),
) :
  BaseAgent(
    name = "live_agent",
    beforeAgentCallbacks = beforeAgentCallbacks,
    afterAgentCallbacks = afterAgentCallbacks,
  ) {
  var liveRuns = 0

  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()

  override fun runLiveImpl(context: InvocationContext): Flow<Event> = flow {
    liveRuns++
    emit(Event(author = name, content = SPOKEN))
  }

  companion object {
    val SPOKEN = modelMessage("spoken")
  }
}

/** Returns a copy of this context for an agent that runs as the workflow node at [nodePath]. */
@OptIn(FrameworkInternalApi::class)
private fun InvocationContext.inNode(nodePath: String): InvocationContext =
  copy(frameworkData = frameworkData.copy(nodePath = nodePath))
