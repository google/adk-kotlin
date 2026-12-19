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

@file:OptIn(com.google.adk.kt.annotations.ExperimentalContextCachingFeature::class)

package com.google.adk.kt.runners

import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.ContextCacheConfig
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.CredentialKey
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.auth.toSignInResponse
import com.google.adk.kt.callbacks.AfterAgentCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.EventCompaction
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionNotFoundException
import com.google.adk.kt.sessions.State
import com.google.adk.kt.summarizer.EventSummarizer
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.summarizer.isCompactionEvent
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.MonotonicTimestampSessionService
import com.google.adk.kt.testing.compactionEvent
import com.google.adk.kt.testing.modelEvent
import com.google.adk.kt.testing.modelFunctionCall
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.modelParallelFunctionCallsResponse
import com.google.adk.kt.testing.modelTransferToAgentResponse
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.RequestInputTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.workflow.Edge
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class AbstractRunnerTest {

  class TestRunner(agent: BaseAgent, resumable: Boolean = true) :
    InMemoryRunner(
      App(
        appName = "InMemoryRunner",
        rootAgent = agent,
        resumabilityConfig = ResumabilityConfig(isResumable = resumable),
      )
    ) {
    suspend fun callFindAgentToRun(context: InvocationContext, rootAgent: BaseAgent): BaseAgent {
      return findAgentToRun(context, rootAgent)
    }

    suspend fun callCreateInvocationContext(
      session: Session,
      invocationId: String?,
      newMessage: Content?,
    ): InvocationContext =
      createInvocationContext(
        session,
        invocationId,
        newMessage,
        stateDelta = null,
        runConfig = null,
      )
  }

  @Test
  fun findAgentToRun_withFunctionResponse_returnsTargetAgent() = runTest {
    val subAgent = DummyAgent("sub")
    val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val callId = "call-123"
    val callEvent =
      Event(
        author = "sub",
        content = modelFunctionCall("tool", id = callId),
        invocationId = "inv-1",
      )
    val responseEvent =
      Event(
        author = Role.USER,
        content = userFunctionResponse(name = "tool", id = callId),
        invocationId = "inv-1",
      )

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, callEvent)
    val unused2 = runner.sessionService.appendEvent(session, responseEvent)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("sub", result.name)
  }

  @Test
  fun findAgentToRun_functionResponse_nonTransferableCallingAgent_returnsThatAgent() = runTest {
    // Function-response routing returns the agent that issued the call regardless of its
    // transferability -- the response belongs to that agent. Mirrors Python ADK 1.x
    // `_find_agent_to_run` (unconditional `find_agent(event.author)` for a function response).
    val subAgent = DummyAgent("specialist", disallowTransferToParent = true)
    val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val callId = "call-nt"
    val callEvent =
      Event(
        author = "specialist",
        content = modelFunctionCall("tool", id = callId),
        invocationId = "inv-1",
      )
    val responseEvent =
      Event(
        author = Role.USER,
        content = userFunctionResponse(name = "tool", id = callId),
        invocationId = "inv-1",
      )

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, callEvent)
    val unused2 = runner.sessionService.appendEvent(session, responseEvent)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("specialist", result.name)
  }

  @Test
  fun runAsync_whenRunFails_notifiesOnRunErrorThenReRaises() = runTest {
    val failure = IllegalStateException("boom")
    val throwingAgent =
      object : BaseAgent(name = "thrower") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow { throw failure }
      }
    var captured: Throwable? = null
    val recordingPlugin =
      object : Plugin {
        override val name = "error_recording_plugin"

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          captured = error
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = throwingAgent, plugins = listOf(recordingPlugin))
      )

    val thrown =
      assertFailsWith<IllegalStateException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      }

    // The original error is re-raised unchanged, and the plugin was notified with that same error.
    assertEquals("boom", thrown.message)
    assertSame(failure, captured)
  }

  @Test
  fun runAsync_onRunError_isBestEffortAndNeverMasksTheOriginalError() = runTest {
    // Parity with ADK Python (source of truth): every plugin is notified even when an earlier one
    // throws from onRunError, and that plugin failure never masks the original run error.
    val failure = IllegalStateException("boom")
    val throwingAgent =
      object : BaseAgent(name = "thrower") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow { throw failure }
      }
    val throwingPlugin =
      object : Plugin {
        override val name = "throwing_on_run_error"

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          throw RuntimeException("plugin failed")
        }
      }
    var secondPluginSaw: Throwable? = null
    val recordingPlugin =
      object : Plugin {
        override val name = "recording_on_run_error"

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          secondPluginSaw = error
        }
      }
    val runner =
      InMemoryRunner(
        App(
          appName = "app",
          rootAgent = throwingAgent,
          plugins = listOf(throwingPlugin, recordingPlugin),
        )
      )

    val thrown =
      assertFailsWith<IllegalStateException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      }

    // The original error propagates (not the plugin's "plugin failed"), and the later plugin was
    // still notified despite the earlier one throwing.
    assertEquals("boom", thrown.message)
    assertSame(failure, secondPluginSaw)
  }

  @Test
  fun runAsync_downstreamCollectorFailure_doesNotNotifyOnRunError() = runTest {
    // Parity with ADK Python (source of truth): onRunError covers the run itself, not a failure in
    // the caller's collector. A downstream collector exception must propagate without being
    // reported to plugins as a run error.
    val emittingAgent =
      object : BaseAgent(name = "emitter") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          emit(Event(invocationId = context.invocationId, author = name))
        }
      }
    var notified = false
    val recordingPlugin =
      object : Plugin {
        override val name = "error_recording_plugin"

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          notified = true
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = emittingAgent, plugins = listOf(recordingPlugin))
      )
    val collectorFailure = IllegalStateException("collector boom")

    val thrown =
      assertFailsWith<IllegalStateException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).collect {
          throw collectorFailure
        }
      }

    assertSame(collectorFailure, thrown)
    assertFalse(notified, "a downstream collector failure must not trigger onRunError")
  }

  @Test
  fun runAsync_whenAgentFails_notifiesOnAgentErrorOnceBeforeOnRunError() = runBlocking {
    val failure = IllegalStateException("boom")
    val throwingAgent =
      object : BaseAgent(name = "thrower") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow { throw failure }
      }
    val calls = mutableListOf<Pair<String, Throwable>>()
    val recordingPlugin =
      object : Plugin {
        override val name = "error_order_plugin"

        override suspend fun onAgentError(context: CallbackContext, error: Throwable) {
          calls.add("onAgentError" to error)
        }

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          calls.add("onRunError" to error)
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = throwingAgent, plugins = listOf(recordingPlugin))
      )

    val thrown =
      assertFailsWith<IllegalStateException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      }

    assertEquals(listOf("onAgentError", "onRunError"), calls.map { it.first })
    assertSame(failure, calls[0].second)
    assertSame(failure, calls[1].second)
    assertSame(failure, thrown)
  }

  @Test
  fun runAsync_whenOnEventPluginThrows_doesNotNotifyOnAgentError() = runBlocking {
    // onEvent runs downstream of the agent, so only onRunError sees its failure.
    val failure = IllegalStateException("onEvent boom")
    val emittingAgent =
      object : BaseAgent(name = "emitter") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          emit(Event(invocationId = context.invocationId, author = name))
        }
      }
    var agentErrorNotified = false
    var runErrorSaw: Throwable? = null
    val plugin =
      object : Plugin {
        override val name = "on_event_thrower"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event =
          throw failure

        override suspend fun onAgentError(context: CallbackContext, error: Throwable) {
          agentErrorNotified = true
        }

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          runErrorSaw = error
        }
      }
    val runner =
      InMemoryRunner(App(appName = "app", rootAgent = emittingAgent, plugins = listOf(plugin)))

    assertFailsWith<IllegalStateException> {
      runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
    }

    assertFalse(agentErrorNotified)
    assertSame(failure, runErrorSaw)
  }

  @Test
  fun runAsync_whenBeforeRunPluginThrows_notifiesOnRunError() = runTest {
    // beforeRun runs inside runAgentWithPlugins, so a failure there is caught and reported to
    // onRunError, matching Python covering the before_run stage.
    val failure = IllegalStateException("before boom")
    var captured: Throwable? = null
    val plugin =
      object : Plugin {
        override val name = "before_run_plugin"

        override suspend fun beforeRun(
          invocationContext: InvocationContext
        ): CallbackChoice<Unit, Content> = throw failure

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          captured = error
        }
      }
    val runner =
      InMemoryRunner(App(appName = "app", rootAgent = DummyAgent("root"), plugins = listOf(plugin)))

    val thrown =
      assertFailsWith<IllegalStateException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      }

    // The original error is re-raised unchanged, and the plugin was notified with that same error.
    assertEquals("before boom", thrown.message)
    assertSame(failure, captured)
  }

  @Test
  fun runAsync_whenAfterRunPluginThrows_notifiesOnRunError() = runTest {
    // afterRun also runs inside runAgentWithPlugins (after the agent completes), so a failure there
    // is caught and reported to onRunError; moving it outside the flow would drop this
    // notification.
    val failure = IllegalStateException("after boom")
    val emittingAgent =
      object : BaseAgent(name = "emitter") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          emit(Event(invocationId = context.invocationId, author = name))
        }
      }
    var captured: Throwable? = null
    val plugin =
      object : Plugin {
        override val name = "after_run_plugin"

        override suspend fun afterRun(invocationContext: InvocationContext) {
          throw failure
        }

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          captured = error
        }
      }
    val runner =
      InMemoryRunner(App(appName = "app", rootAgent = emittingAgent, plugins = listOf(plugin)))

    val thrown =
      assertFailsWith<IllegalStateException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      }

    assertEquals("after boom", thrown.message)
    assertSame(failure, captured)
  }

  @Test
  fun runAsync_completes_runsAfterRunOnce() = runBlocking {
    val plugin = AfterRunRecorder()

    val events =
      runnerWith(emitter(), plugin).runAsync("user", "s", newMessage = userMessage("go")).toList()

    assertEquals(3, events.size)
    assertEquals(1, plugin.afterRuns)
  }

  @Test
  fun runAsync_collectorTakesTheFirstEvent_runsAfterRunOnce() = runBlocking {
    val plugin = AfterRunRecorder()

    val first =
      runnerWith(emitter(), plugin).runAsync("user", "s", newMessage = userMessage("go")).first()

    assertEquals("e0", first.content?.parts?.single()?.text)
    assertEquals(1, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_collectorTakesSomeEvents_runsAfterRunOnce() = runBlocking {
    val plugin = AfterRunRecorder()

    val events =
      runnerWith(emitter(), plugin)
        .runAsync("user", "s", newMessage = userMessage("go"))
        .take(2)
        .toList()

    assertEquals(2, events.size)
    assertEquals(1, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_collectorThrows_runsAfterRunOnceAndRethrows() = runBlocking {
    val plugin = AfterRunRecorder()
    val collectorFailure = IllegalStateException("collector boom")

    val thrown =
      assertFailsWith<IllegalStateException> {
        runnerWith(emitter(), plugin)
          .runAsync("user", "s", newMessage = userMessage("go"))
          .collect { throw collectorFailure }
      }

    assertSame(collectorFailure, thrown)
    assertEquals(1, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_collectingScopeCanceled_skipsAfterRun() = runBlocking {
    val plugin = AfterRunRecorder()
    val runner = runnerWith(emitter(), plugin)

    // yield() throws the cancellation out of emit while the caller's job is no longer active.
    launch {
        runner.runAsync("user", "s", newMessage = userMessage("go")).collect {
          cancel()
          yield()
        }
      }
      .join()

    assertEquals(0, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_agentFails_skipsAfterRunAndNotifiesOnRunError() = runBlocking {
    val failure = IllegalStateException("agent boom")
    val plugin = AfterRunRecorder()
    val agent =
      DummyAgent("emitter") { context ->
        emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
        throw failure
      }

    assertFailsWith<IllegalStateException> {
      runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).toList()
    }

    assertEquals(0, plugin.afterRuns)
    assertEquals(listOf<Throwable>(failure), plugin.runErrors)
  }

  @Test
  fun runAsync_afterRunFailsAfterAnEarlyStop_notifiesOnRunErrorWithoutThrowing() = runBlocking {
    val failure = IllegalStateException("after boom")
    val plugin = AfterRunRecorder(afterRunFailure = failure)

    val first =
      runnerWith(emitter(), plugin).runAsync("user", "s", newMessage = userMessage("go")).first()

    assertEquals("e0", first.content?.parts?.single()?.text)
    assertEquals(listOf<Throwable>(failure), plugin.runErrors)
  }

  @Test
  fun runAsync_afterRunThrowsAnErrorAfterAnEarlyStop_notifiesOnRunErrorAndThrowsIt() = runBlocking {
    val failure = NotImplementedError("after boom")
    val plugin = AfterRunRecorder(afterRunFailure = failure)

    val thrown =
      assertFailsWith<NotImplementedError> {
        runnerWith(emitter(), plugin).runAsync("user", "s", newMessage = userMessage("go")).first()
      }

    assertSame(failure, thrown)
    assertEquals(listOf<Throwable>(failure), plugin.runErrors)
  }

  @Test
  fun runAsync_agentCleanupFailsAfterAnEarlyStop_skipsAfterRunAndNotifiesOnRunError() =
    runBlocking {
      val cleanupFailure = IllegalStateException("cleanup boom")
      val plugin = AfterRunRecorder()
      val agent =
        DummyAgent("emitter") { context ->
          try {
            emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
            emit(modelEvent("e1", invocationId = context.invocationId, author = "emitter"))
          } finally {
            throw cleanupFailure
          }
        }

      val thrown =
        assertFailsWith<IllegalStateException> {
          runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).first()
        }

      assertSame(cleanupFailure, thrown)
      assertEquals(0, plugin.afterRuns)
      assertEquals(listOf<Throwable>(cleanupFailure), plugin.runErrors)
    }

  @Test
  fun runAsync_collectorThrowsThroughAChannelInTheAgent_runsAfterRunOnce() = runBlocking {
    // Crossing the agent's channel, coroutines may rethrow a copy of the caller's exception.
    val plugin = AfterRunRecorder()
    val agent =
      DummyAgent("emitter") { context ->
        emitAll(
          channelFlow {
            repeat(3) { i ->
              send(modelEvent("e$i", invocationId = context.invocationId, author = "emitter"))
            }
          }
        )
      }

    val thrown =
      assertFailsWith<IllegalStateException> {
        runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).collect {
          throw IllegalStateException("caller boom", IllegalStateException("inner"))
        }
      }

    assertEquals("caller boom", thrown.message)
    assertEquals(1, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_agentRethrowsACopyOfTheCallersException_runsAfterRunOnce() = runBlocking {
    // Stands in for the copy stack-trace recovery makes: same class, caused by the original.
    val plugin = AfterRunRecorder()
    val agent = copyingAgent { IllegalStateException(it.message, it) }

    assertFailsWith<IllegalStateException> {
      runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).collect {
        throw IllegalStateException("caller boom")
      }
    }

    assertEquals(1, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_agentRethrowsACopyOfACopiedCallerException_runsAfterRunOnce() = runBlocking {
    // Recovery copies the original again, not the copy the caller threw, so both share a cause.
    val plugin = AfterRunRecorder()
    val agent = copyingAgent { IllegalStateException(it.message, it.cause) }

    assertFailsWith<IllegalStateException> {
      runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).collect {
        throw IllegalStateException("caller boom", IllegalStateException("original"))
      }
    }

    assertEquals(1, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_afterRunThrowsItsOwnCancellationAfterAnEarlyStop_doesNotNotifyOnRunError() =
    runBlocking {
      // As after a full run, a cancellation from afterRun is not a failure.
      val plugin = AfterRunRecorder(afterRunFailure = CancellationException("plugin timeout"))

      val first =
        runnerWith(emitter(), plugin).runAsync("user", "s", newMessage = userMessage("go")).first()

      assertEquals("e0", first.content?.parts?.single()?.text)
      assertEquals(emptyList(), plugin.runErrors)
    }

  @Test
  fun runAsync_afterRunThrowsItsOwnCancellationAfterACollectorThrows_keepsTheCallersException() =
    runBlocking {
      val plugin = AfterRunRecorder(afterRunFailure = CancellationException("plugin timeout"))
      val collectorFailure = IllegalStateException("collector boom")

      val thrown =
        assertFailsWith<IllegalStateException> {
          runnerWith(emitter(), plugin)
            .runAsync("user", "s", newMessage = userMessage("go"))
            .collect { throw collectorFailure }
        }

      assertSame(collectorFailure, thrown)
      assertEquals(emptyList(), plugin.runErrors)
    }

  @Test
  fun runAsync_scopeCanceledWhileTheAgentUnwindsAfterAnEarlyStop_skipsAfterRun() = runBlocking {
    val plugin = AfterRunRecorder()
    val agent =
      DummyAgent("emitter") { context ->
        val job = currentCoroutineContext().job
        try {
          emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
          emit(modelEvent("e1", invocationId = context.invocationId, author = "emitter"))
        } finally {
          job.cancel()
        }
      }

    launch {
        runCatching {
          runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).first()
        }
      }
      .join()

    assertEquals(0, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAgentWithPlugins_agentFails_notifiesOnRunErrorOnce() = runBlocking {
    val failure = IllegalStateException("agent boom")
    val plugin = AfterRunRecorder()
    val agent = DummyAgent("failing") { throw failure }
    val runner =
      ProtectedCallRunner(App(appName = "app", rootAgent = agent, plugins = listOf(plugin)))

    assertFailsWith<IllegalStateException> {
      runner.runWithPlugins(testInvocationContext(agent = agent)).toList()
    }

    assertEquals(listOf<Throwable>(failure), plugin.runErrors)
  }

  @Test
  fun runAsync_agentWrapsTheCallersExceptionInAnotherClass_notifiesOnRunError() = runBlocking {
    val plugin = AfterRunRecorder()
    val agent = copyingAgent { AgentError(it.message, it) }

    val thrown =
      assertFailsWith<AgentError> {
        runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).collect {
          throw IllegalStateException("caller boom")
        }
      }

    assertEquals(0, plugin.afterRuns)
    assertEquals(listOf<Throwable>(thrown), plugin.runErrors)
  }

  @Test
  fun runAsync_agentCancelsItself_skipsAfterRun() = runBlocking {
    val plugin = AfterRunRecorder()
    val agent =
      DummyAgent("emitter") { context ->
        emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
        throw CancellationException("agent cancel")
      }

    assertFailsWith<CancellationException> {
      runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).toList()
    }

    assertEquals(0, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_agentCancelsAfterAnEarlyStop_skipsAfterRun() = runBlocking {
    val plugin = AfterRunRecorder()
    val agent =
      DummyAgent("emitter") { context ->
        try {
          emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
          emit(modelEvent("e1", invocationId = context.invocationId, author = "emitter"))
        } finally {
          throw CancellationException("agent cancel")
        }
      }

    val first =
      runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).first()

    assertEquals("e0", first.content?.parts?.single()?.text)
    assertEquals(0, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun runAsync_collectorTakesTheFirstEvent_doesNotCompact() = runBlocking {
    // Compaction waits for a later turn, so first() does not wait for a summarizer call.
    val summarizer = RecordingSummarizer(returning = compactionEvent(startTs = 0L, endTs = 0L))
    val config =
      EventsCompactionConfig(compactionInterval = 1, overlapSize = 0, summarizer = summarizer)
    val runner =
      InMemoryRunner(App(appName = "app", rootAgent = emitter(), eventsCompactionConfig = config))

    runner.runAsync("user", "s", newMessage = userMessage("go")).first()

    assertTrue(summarizer.calls.isEmpty())
  }

  @Test
  fun runAsync_whenRunCancelled_doesNotNotifyOnRunError() = runTest {
    // The run's error catch explicitly excludes CancellationException, so a cancelled run
    // propagates unchanged and never reaches onRunError, which is for genuine run failures only.
    val cancellingAgent =
      object : BaseAgent(name = "canceller") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          throw CancellationException("run cancelled")
        }
      }
    var notified = false
    val recordingPlugin =
      object : Plugin {
        override val name = "error_recording_plugin"

        override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
          notified = true
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = cancellingAgent, plugins = listOf(recordingPlugin))
      )

    val thrown =
      assertFailsWith<CancellationException> {
        runner.runAsync("user", "session", newMessage = userMessage("go")).toList()
      }

    assertEquals("run cancelled", thrown.message)
    assertFalse(notified, "a cancelled run must not trigger onRunError")
  }

  @Test
  fun runAsync_runTimesOut_skipsAfterRunAndNotifiesOnRunError(): Unit = runBlocking {
    val plugin = AfterRunRecorder()
    val agent =
      DummyAgent("emitter") { context ->
        emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
        withTimeout(1.milliseconds) { awaitCancellation() }
      }

    val thrown =
      assertFailsWith<TimeoutCancellationException> {
        runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).toList()
      }

    assertEquals(0, plugin.afterRuns)
    val reported = plugin.runErrors.single()
    assertTrue(reported is TimeoutCancellationException)
    assertEquals(thrown.message, reported.message)
  }

  @Test
  fun runAsync_timedOutByAnOuterScope_doesNotNotifyOnRunError(): Unit = runBlocking {
    val plugin = AfterRunRecorder()
    val hanging = DummyAgent("hanging") { awaitCancellation() }
    val timingOutOnCancel =
      DummyAgent("timing_out_on_cancel") {
        try {
          awaitCancellation()
        } finally {
          // A teardown timeout in a cancelled run must not be reported as a run error either.
          withContext(NonCancellable) { withTimeout(1.milliseconds) { awaitCancellation() } }
        }
      }

    for (agent in listOf(hanging, timingOutOnCancel)) {
      assertFailsWith<TimeoutCancellationException> {
        withTimeout(50.milliseconds) {
          runnerWith(agent, plugin).runAsync("user", "s", newMessage = userMessage("go")).toList()
        }
      }
    }

    assertEquals(0, plugin.afterRuns)
    assertEquals(emptyList(), plugin.runErrors)
  }

  @Test
  fun findAgentToRun_functionCallAuthorNotAnAgent_fallsBackToRoot() = runTest {
    // The matching function-call event is authored by "user" (not an agent in the hierarchy), so
    // function-response routing is skipped and the backward scan finds no agent event, leaving the
    // root agent as the fallback.
    val subAgent = DummyAgent("sub")
    val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val callId = "call-unknown"
    val callEvent =
      Event(
        author = Role.USER,
        content = modelFunctionCall("tool", id = callId),
        invocationId = "inv-1",
      )
    val responseEvent =
      Event(
        author = Role.USER,
        content = userFunctionResponse(name = "tool", id = callId),
        invocationId = "inv-1",
      )

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, callEvent)
    val unused2 = runner.sessionService.appendEvent(session, responseEvent)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("root", result.name)
  }

  @Test
  fun findAgentToRun_staleFunctionCallAuthor_fallsBackToRoot() = runTest {
    // The matching function-call event is authored by an agent that is not in the current
    // hierarchy (e.g. carried over from a previous session). `findAgent` returns null and the
    // routing falls back to the root agent instead of propagating a null.
    val subAgent = DummyAgent("sub")
    val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val callId = "call-stale"
    val callEvent =
      Event(
        author = "agent_from_a_previous_session",
        content = modelFunctionCall("tool", id = callId),
        invocationId = "inv-1",
      )
    val responseEvent =
      Event(
        author = Role.USER,
        content = userFunctionResponse(name = "tool", id = callId),
        invocationId = "inv-1",
      )

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, callEvent)
    val unused2 = runner.sessionService.appendEvent(session, responseEvent)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("root", result.name)
  }

  /** A call author gone from the tree falls through to the history scan, as in Python. */
  @Test
  fun findAgentToRun_staleCallAuthorWithTransferableAgentInHistory_returnsThatAgent() =
    runBlocking {
      val subAgent = LlmAgent(name = "sub", model = DummyModel("model"))
      val rootAgent =
        LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(subAgent))
      val runner = TestRunner(rootAgent, resumable = false)
      val events =
        listOf(
          Event(author = "sub", content = modelMessage("Hello"), invocationId = "inv-0"),
          Event(
            author = "renamed_agent",
            content = modelFunctionCall("tool", id = "call-1"),
            invocationId = "inv-1",
          ),
          Event(
            author = Role.USER,
            content = userFunctionResponse(name = "tool", id = "call-1"),
            invocationId = "inv-2",
          ),
        )

      val result =
        runner.callFindAgentToRun(contextWith(runner, rootAgent, events, "inv-2"), rootAgent)

      assertEquals("sub", result.name)
    }

  /** A response to a rewound call falls back to the history scan, which returns the root here. */
  @Test
  fun findAgentToRun_responseToRewoundCall_isNotRoutedToTheCallAuthor() = runBlocking {
    val subAgent = DummyAgent("sub")
    val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent, resumable = false)
    val events =
      listOf(
        Event(
          author = "sub",
          content = modelFunctionCall("tool", id = "call-1"),
          invocationId = "inv-1",
        ),
        Event(
          author = Role.USER,
          actions = EventActions(rewindBeforeInvocationId = "inv-1"),
          invocationId = "inv-2",
        ),
        Event(
          author = Role.USER,
          content = userFunctionResponse(name = "tool", id = "call-1"),
          invocationId = "inv-3",
        ),
      )

    val result =
      runner.callFindAgentToRun(contextWith(runner, rootAgent, events, "inv-3"), rootAgent)

    assertEquals("root", result.name)
  }

  /** The current-invocation fallback must not revive a rewound call either. */
  @Test
  fun findAgentToRun_responseToRewoundCallInCurrentInvocation_isNotRoutedToTheCallAuthor() =
    runBlocking {
      val subAgent = DummyAgent("sub")
      val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
      val runner = TestRunner(rootAgent, resumable = false)
      val events =
        listOf(
          Event(
            author = "sub",
            content = modelFunctionCall("tool", id = "call-1"),
            invocationId = "inv-1",
          ),
          Event(
            author = Role.USER,
            actions = EventActions(rewindBeforeInvocationId = "inv-1"),
            invocationId = "inv-2",
          ),
          Event(
            author = Role.USER,
            content = userFunctionResponse(name = "tool", id = "call-1"),
            invocationId = "inv-1",
          ),
        )

      val result =
        runner.callFindAgentToRun(contextWith(runner, rootAgent, events, "inv-1"), rootAgent)

      assertEquals("root", result.name)
    }

  @Test
  fun findAgentToRun_noFunctionResponse_returnsMostRecentTransferableAgent() = runTest {
    // isTransferableAcrossAgentTree requires every ancestor to be an LlmAgent (mirroring Python's
    // _is_transferable_across_agent_tree hasattr check), so root and sub must be LlmAgents.
    val subAgent = LlmAgent(name = "sub", model = DummyModel("model"))
    val rootAgent =
      LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val event1 = Event(author = "sub", content = modelMessage("Hello"), invocationId = "inv-1")
    val event2 = Event(author = Role.USER, content = userMessage("Hi"), invocationId = "inv-1")

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, event1)
    val unused2 = runner.sessionService.appendEvent(session, event2)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("sub", result.name)
  }

  @Test
  fun findAgentToRun_untransferableAgent_returnsRoot() = runTest {
    val subAgent = DummyAgent("sub", disallowTransferToParent = true)
    val rootAgent = DummyAgent("root", subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val event1 = Event(author = "sub", content = modelMessage("Hello"), invocationId = "inv-1")
    val event2 = Event(author = Role.USER, content = userMessage("Hi"), invocationId = "inv-1")

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, event1)
    val unused2 = runner.sessionService.appendEvent(session, event2)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("root", result.name)
  }

  @Test
  fun findAgentToRun_withStateEvents_skipsStateEvents() = runTest {
    // isTransferableAcrossAgentTree requires LlmAgent ancestry (see
    // findAgentToRun_noFunctionResponse_*).
    val subAgent = LlmAgent(name = "sub", model = DummyModel("model"))
    val rootAgent =
      LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(subAgent))
    val runner = TestRunner(rootAgent)

    val event1 = Event(author = "sub", content = modelMessage("Hello"), invocationId = "inv-1")
    val event2 =
      Event(author = "sub", actions = EventActions(endOfAgent = true), invocationId = "inv-1")
    val event3 = Event(author = Role.USER, content = userMessage("Hi"), invocationId = "inv-1")

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, event1)
    val unused2 = runner.sessionService.appendEvent(session, event2)
    val unused3 = runner.sessionService.appendEvent(session, event3)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("sub", result.name)
  }

  @Test
  fun findAgentToRun_candidateUnderWorkflowAgent_fallsBackToRoot() = runTest {
    // root (LlmAgent) -> seq (SequentialAgent) -> leaf (LlmAgent). The leaf authored the last
    // (non-function-response) event, but it is nested under a workflow agent, so
    // isTransferableAcrossAgentTree must reject it (a SequentialAgent ancestor is not an LlmAgent,
    // mirroring Python's _is_transferable_across_agent_tree hasattr check). Expect fallback to
    // root.
    val leaf = LlmAgent(name = "leaf", model = DummyModel("model"))
    val seq = SequentialAgent(name = "seq", subAgents = listOf(leaf))
    val rootAgent = LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(seq))
    val runner = TestRunner(rootAgent)

    val event1 = Event(author = "leaf", content = modelMessage("Hello"), invocationId = "inv-1")
    val event2 = Event(author = Role.USER, content = userMessage("Hi"), invocationId = "inv-1")

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, event1)
    val unused2 = runner.sessionService.appendEvent(session, event2)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("root", result.name)
  }

  @Test
  fun findAgentToRun_leafNotTransferable_returnsNearestTransferableAncestor() = runTest {
    // root (LlmAgent) -> mid (LlmAgent, transferable) -> leaf (LlmAgent, disallowTransferToParent).
    // The leaf authored the last event but cannot host the next turn, so the runner walks up and
    // routes to the nearest transferable ancestor -- the intermediate `mid` -- rather than all the
    // way to root. Mirrors Python ADK's
    // tests/unittests/workflow/test_agent_transfer.py::test_auto_to_auto_to_single (the middle
    // agent
    // handles the second turn).
    val leaf =
      LlmAgent(
        name = "leaf",
        model = DummyModel("model"),
        disallowTransferToParent = true,
        disallowTransferToPeers = true,
      )
    val mid = LlmAgent(name = "mid", model = DummyModel("model"), subAgents = listOf(leaf))
    val rootAgent = LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(mid))
    val runner = TestRunner(rootAgent)

    // mid acted (transferable), then leaf produced the last model event, then the user replied.
    val event1 = Event(author = "mid", content = modelMessage("mid"), invocationId = "inv-1")
    val event2 = Event(author = "leaf", content = modelMessage("leaf"), invocationId = "inv-1")
    val event3 = Event(author = Role.USER, content = userMessage("Hi"), invocationId = "inv-1")

    val session =
      runner.sessionService.createSession(SessionKey("InMemoryRunner", "user", "session"))
    val unused1 = runner.sessionService.appendEvent(session, event1)
    val unused2 = runner.sessionService.appendEvent(session, event2)
    val unused3 = runner.sessionService.appendEvent(session, event3)

    val updatedSession =
      runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))!!
    val context =
      InvocationContext(
        session = updatedSession,
        runConfig = null,
        agent = rootAgent,
        invocationId = "inv-1",
        sessionService = runner.sessionService,
      )
    val result = runner.callFindAgentToRun(context, rootAgent)

    assertEquals("mid", result.name)
  }

  /**
   * A peer transfer that `disallowTransferToPeers` rejected stays in history; the next turn still
   * goes to the agent that tried it, as in Python, which has no such check when picking the agent.
   */
  @Test
  fun findAgentToRun_afterRejectedPeerTransfer_returnsTheTransferringAgent() = runBlocking {
    val sub1 = LlmAgent(name = "sub1", model = DummyModel("model"), disallowTransferToPeers = true)
    val sub2 = LlmAgent(name = "sub2", model = DummyModel("model"))
    val rootAgent =
      LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(sub1, sub2))
    val runner = TestRunner(rootAgent)

    val events =
      listOf(
        Event(
          author = "sub1",
          actions = EventActions(transferToAgent = "sub2"),
          invocationId = "inv-1",
        ),
        Event(author = Role.USER, content = userMessage("Hi"), invocationId = "inv-1"),
      )

    val result =
      runner.callFindAgentToRun(contextWith(runner, rootAgent, events, "inv-1"), rootAgent)

    assertEquals("sub1", result.name)
  }

  @Test
  fun createInvocationContext_firstFunctionResponseWithoutId_throws() = runBlocking {
    // Arrange
    val runner = TestRunner(DummyAgent("root"))
    val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1"))

    // Act
    val exception =
      assertFailsWith<IllegalArgumentException> {
        runner.callCreateInvocationContext(session, null, functionResponses(null, "call-1"))
      }

    // Assert
    assertEquals("Function response id is required to resume an invocation.", exception.message)
  }

  @Test
  fun createInvocationContext_parallelResponsesToOneInvocation_resolvesThatInvocation() =
    runBlocking {
      // Arrange
      val runner = TestRunner(DummyAgent("root"))
      val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1", "call-2"))

      // Act
      val context =
        runner.callCreateInvocationContext(session, null, functionResponses("call-1", "call-2"))

      // Assert
      assertEquals("inv-1", context.invocationId)
    }

  @Test
  fun createInvocationContext_callerInvocationIdAndFunctionResponse_usesResponseInvocation() =
    runBlocking {
      // Arrange
      val runner = TestRunner(DummyAgent("root"))
      val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1"))

      // Act
      val context =
        runner.callCreateInvocationContext(session, "caller-supplied", functionResponses("call-1"))

      // Assert
      assertEquals("inv-1", context.invocationId)
    }

  @Test
  fun createInvocationContext_responsesToDifferentInvocations_throws() = runBlocking {
    // Arrange
    val runner = TestRunner(DummyAgent("root"))
    val session =
      runner.sessionWithEvents(
        functionCallEvent("inv-1", "call-1"),
        functionCallEvent("inv-2", "call-2"),
      )

    // Act
    val exception =
      assertFailsWith<IllegalArgumentException> {
        runner.callCreateInvocationContext(session, null, functionResponses("call-1", "call-2"))
      }

    // Assert
    assertEquals(
      "Function responses resolve to multiple invocations (2). All function responses in a " +
        "single message must belong to the same invocation.",
      exception.message,
    )
  }

  @Test
  fun createInvocationContext_responseIdMatchesNoCall_throws() = runBlocking {
    // Arrange
    val runner = TestRunner(DummyAgent("root"))
    val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1"))

    // Act
    val exception =
      assertFailsWith<IllegalArgumentException> {
        runner.callCreateInvocationContext(session, null, functionResponses("call-unknown"))
      }

    // Assert
    assertEquals(
      "Function call not found for 1 function response id(s). Ensure each function response ID " +
        "matches an existing function call in the session history.",
      exception.message,
    )
  }

  @Test
  fun createInvocationContext_responseToRewoundCall_throws() = runBlocking {
    // Arrange
    val runner = TestRunner(DummyAgent("root"))
    val rewind =
      Event(
        author = Role.USER,
        invocationId = "inv-2",
        actions = EventActions(rewindBeforeInvocationId = "inv-1"),
      )
    val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1"), rewind)

    // Act
    val exception =
      assertFailsWith<IllegalArgumentException> {
        runner.callCreateInvocationContext(session, null, functionResponses("call-1"))
      }

    // Assert
    assertEquals(
      "Function call not found for 1 function response id(s). Ensure each function response ID " +
        "matches an existing function call in the session history.",
      exception.message,
    )
  }

  @Test
  fun createInvocationContext_secondResponseIdMatchesNoCall_throws() = runBlocking {
    // Arrange
    val runner = TestRunner(DummyAgent("root"))
    val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1"))

    // Act
    val exception =
      assertFailsWith<IllegalArgumentException> {
        runner.callCreateInvocationContext(
          session,
          null,
          functionResponses("call-1", "call-unknown"),
        )
      }

    // Assert
    assertEquals(
      "Function call not found for 1 function response id(s). Ensure each function response ID " +
        "matches an existing function call in the session history.",
      exception.message,
    )
  }

  @Test
  fun createInvocationContext_functionResponseOnNonResumableAgentRoot_startsFreshInvocation() =
    runBlocking {
      // Arrange
      val runner = TestRunner(DummyAgent("root"), resumable = false)
      val session = runner.sessionWithEvents(functionCallEvent("inv-1", "call-1"))

      // Act
      val context = runner.callCreateInvocationContext(session, null, functionResponses("call-1"))

      // Assert
      assertNotEquals("inv-1", context.invocationId)
    }

  /** Returns session `s` after appending [events] to it. */
  private suspend fun TestRunner.sessionWithEvents(vararg events: Event): Session {
    val key = SessionKey("InMemoryRunner", "user", "s")
    val session = sessionService.createSession(key)
    for (event in events) {
      val unused = sessionService.appendEvent(session, event)
    }
    return checkNotNull(sessionService.getSession(key))
  }

  /** A model event in [invocationId] issuing one `tool` call per id in [callIds]. */
  private fun functionCallEvent(invocationId: String, vararg callIds: String): Event =
    Event(
      author = "root",
      invocationId = invocationId,
      content =
        Content(
          Role.MODEL,
          callIds.map { Part(functionCall = FunctionCall("tool", emptyMap(), it)) },
        ),
    )

  /** A user message answering one `tool` call per id in [ids]; a null id omits it. */
  private fun functionResponses(vararg ids: String?): Content =
    Content(
      Role.USER,
      ids.map { Part(functionResponse = FunctionResponse(name = "tool", id = it)) },
    )

  @Test
  fun rewindAsync_withStateAndArtifacts_restoresBoth() = runTest {
    val runner = InMemoryRunner(agent = DummyAgent())
    val key = SessionKey("InMemoryRunner", "user", "session")
    val artifactService = runner.artifactService!!

    val session = runner.sessionService.createSession(key)

    // invocation1: write f1 v0, set k1=v1
    val f1v0 = Part(text = "f1v0")
    val f1v0Version = artifactService.saveArtifact(session.key, "f1", f1v0)
    assertEquals(0, f1v0Version)
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation1",
          author = "agent",
          content = modelMessage("event1"),
          actions =
            EventActions(
              stateDelta = mutableMapOf("k1" to "v1"),
              artifactDelta = mutableMapOf("f1" to 0),
            ),
        ),
      )

    // invocation2: write f1 v1 and f2 v0, set k1=v2 and k2=v2
    val f1v1 = Part(text = "f1v1")
    val unusedF1v1 = artifactService.saveArtifact(session.key, "f1", f1v1)
    val f2v0 = Part(text = "f2v0")
    val unusedF2v0 = artifactService.saveArtifact(session.key, "f2", f2v0)
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation2",
          author = "agent",
          content = modelMessage("event2"),
          actions =
            EventActions(
              stateDelta = mutableMapOf("k1" to "v2", "k2" to "v2"),
              artifactDelta = mutableMapOf("f1" to 1, "f2" to 0),
            ),
        ),
      )

    // invocation3: set k2=v3 (no artifact change)
    val unused3 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation3",
          author = "agent",
          content = modelMessage("event3"),
          actions = EventActions(stateDelta = mutableMapOf("k2" to "v3")),
        ),
      )

    runner.rewindAsync(
      userId = "user",
      sessionId = "session",
      rewindBeforeInvocationId = "invocation2",
    )

    val rewound = runner.sessionService.getSession(key)!!
    assertEquals("v1", rewound.state["k1"])
    assertNull(rewound.state["k2"])
    assertEquals(f1v0, artifactService.loadArtifact(rewound.key, "f1"))
    // f2 did not exist at invocation2, so its latest version loads as absent.
    assertNull(artifactService.loadArtifact(rewound.key, "f2"))
    assertEquals(f2v0, artifactService.loadArtifact(rewound.key, "f2", version = 0))
  }

  @Test
  fun rewindAsync_notFirstInvocation_restoresStateAndArtifactsAtThatPoint() = runTest {
    val runner = InMemoryRunner(agent = DummyAgent())
    val key = SessionKey("InMemoryRunner", "user", "session")
    val artifactService = runner.artifactService!!

    val session = runner.sessionService.createSession(key)

    val f1v0 = Part(text = "f1v0")
    val unusedF1v0 = artifactService.saveArtifact(session.key, "f1", f1v0)
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation1",
          author = "agent",
          content = modelMessage("event1"),
          actions =
            EventActions(
              stateDelta = mutableMapOf("k1" to "v1"),
              artifactDelta = mutableMapOf("f1" to 0),
            ),
        ),
      )

    val f1v1 = Part(text = "f1v1")
    val unusedF1v1 = artifactService.saveArtifact(session.key, "f1", f1v1)
    val f2v0 = Part(text = "f2v0")
    val unusedF2v0 = artifactService.saveArtifact(session.key, "f2", f2v0)
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation2",
          author = "agent",
          content = modelMessage("event2"),
          actions =
            EventActions(
              stateDelta = mutableMapOf("k1" to "v2", "k2" to "v2"),
              artifactDelta = mutableMapOf("f1" to 1, "f2" to 0),
            ),
        ),
      )

    val unused3 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation3",
          author = "agent",
          content = modelMessage("event3"),
          actions = EventActions(stateDelta = mutableMapOf("k2" to "v3")),
        ),
      )

    runner.rewindAsync(
      userId = "user",
      sessionId = "session",
      rewindBeforeInvocationId = "invocation3",
    )

    val rewound = runner.sessionService.getSession(key)!!
    assertEquals("v2", rewound.state["k1"])
    assertEquals("v2", rewound.state["k2"])
    assertEquals(f1v1, artifactService.loadArtifact(rewound.key, "f1"))
    assertEquals(f2v0, artifactService.loadArtifact(rewound.key, "f2"))
  }

  @Test
  fun rewindAsync_unknownInvocationId_throws() = runTest {
    val runner = InMemoryRunner(agent = DummyAgent())
    val key = SessionKey("InMemoryRunner", "user", "session")

    val session = runner.sessionService.createSession(key)
    val unused =
      runner.sessionService.appendEvent(
        session,
        Event(invocationId = "invocation1", author = "agent", content = modelMessage("event1")),
      )

    assertFailsWith<IllegalArgumentException> {
        runner.rewindAsync(
          userId = "user",
          sessionId = "session",
          rewindBeforeInvocationId = "ghost",
        )
      }
      .also { assertEquals("Invocation ID not found: ghost", it.message) }
  }

  @Test
  fun rewindAsync_unknownSessionId_throwsWithoutCreatingIt(): Unit = runBlocking {
    // Unlike a run, a rewind never creates a missing session, even when the runner would.
    val runner = InMemoryRunner(agent = DummyAgent())

    assertFailsWith<SessionNotFoundException> {
        runner.rewindAsync(
          userId = "user",
          sessionId = "ghost-session",
          rewindBeforeInvocationId = "any",
        )
      }
      .also { assertEquals("Session not found", it.message) }
    assertNull(
      runner.sessionService.getSession(SessionKey(runner.appName, "user", "ghost-session"))
    )
  }

  @Test
  fun rewindAsync_autoCreateSessionOff_unknownSessionId_throws(): Unit = runBlocking {
    val runner = InMemoryRunner(agent = DummyAgent(), autoCreateSession = false)

    assertFailsWith<SessionNotFoundException> {
        runner.rewindAsync(
          userId = "user",
          sessionId = "ghost-session",
          rewindBeforeInvocationId = "any",
        )
      }
      .also { assertEquals("Session not found", it.message) }
    assertNull(
      runner.sessionService.getSession(SessionKey(runner.appName, "user", "ghost-session"))
    )
  }

  @Test
  fun rewindAsync_artifactServiceRejectingFileData_restoresViaInlineData() = runTest {
    val artifactService = NoFileDataArtifactService()
    val runner = InMemoryRunner(agent = DummyAgent(), artifactService = artifactService)
    val key = SessionKey("InMemoryRunner", "user", "session")

    val session = runner.sessionService.createSession(key)

    val f1v0 = Part(text = "f1v0")
    val unusedF1v0 = artifactService.saveArtifact(session.key, "f1", f1v0)
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation1",
          author = "agent",
          content = modelMessage("e1"),
          actions =
            EventActions(
              stateDelta = mutableMapOf("k1" to "v1"),
              artifactDelta = mutableMapOf("f1" to 0),
            ),
        ),
      )

    val f1v1 = Part(text = "f1v1")
    val unusedF1v1 = artifactService.saveArtifact(session.key, "f1", f1v1)
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation2",
          author = "agent",
          content = modelMessage("e2"),
          actions = EventActions(artifactDelta = mutableMapOf("f1" to 1)),
        ),
      )

    // Would throw UnsupportedOperationException if rewind constructed a fileData part.
    runner.rewindAsync(
      userId = "user",
      sessionId = "session",
      rewindBeforeInvocationId = "invocation2",
    )

    val rewound = runner.sessionService.getSession(key)!!
    assertEquals(f1v0, artifactService.loadArtifact(rewound.key, "f1"))
  }

  @Test
  fun rewindAsync_preRewindStateRemovedSentinel_dropsFromSnapshot() = runTest {
    val runner = InMemoryRunner(agent = DummyAgent())
    val key = SessionKey("InMemoryRunner", "user", "session")
    val session = runner.sessionService.createSession(key)

    // invocation1 sets k=v1; invocation2 deletes k via State.REMOVED. Both are before the rewind
    // target, so the snapshot at rewind point should treat k as absent.
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation1",
          author = "agent",
          content = modelMessage("e1"),
          actions = EventActions(stateDelta = mutableMapOf("k" to "v1")),
        ),
      )
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation2",
          author = "agent",
          content = modelMessage("e2"),
          actions = EventActions(stateDelta = mutableMapOf("k" to State.REMOVED)),
        ),
      )
    val unused3 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation3",
          author = "agent",
          content = modelMessage("e3"),
          actions = EventActions(stateDelta = mutableMapOf("k" to "v3")),
        ),
      )

    runner.rewindAsync(
      userId = "user",
      sessionId = "session",
      rewindBeforeInvocationId = "invocation3",
    )

    // k did not exist at the rewind point, so it should be removed from the current state.
    val rewound = runner.sessionService.getSession(key)!!
    assertNull(rewound.state["k"])
  }

  @Test
  fun rewindAsync_artifactLoadReturnsNull_fallsBackToEmptyPlaceholder() = runTest {
    val artifactService = MissingVersionedArtifactService()
    val runner = InMemoryRunner(agent = DummyAgent(), artifactService = artifactService)
    val key = SessionKey("InMemoryRunner", "user", "session")

    val session = runner.sessionService.createSession(key)

    // invocation1 records f1 v0 in the delta but the artifact service cannot serve version 0.
    val unused1 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation1",
          author = "agent",
          content = modelMessage("e1"),
          actions = EventActions(artifactDelta = mutableMapOf("f1" to 0)),
        ),
      )
    val unused2 =
      runner.sessionService.appendEvent(
        session,
        Event(
          invocationId = "invocation2",
          author = "agent",
          content = modelMessage("e2"),
          actions = EventActions(artifactDelta = mutableMapOf("f1" to 1)),
        ),
      )

    runner.rewindAsync(
      userId = "user",
      sessionId = "session",
      rewindBeforeInvocationId = "invocation2",
    )

    // Latest f1 is the empty placeholder saved by the rewind fallback path.
    assertEquals(
      Part(inlineData = Blob(mimeType = "application/octet-stream", data = ByteArray(0))),
      artifactService.lastSavedArtifact("f1"),
    )
  }

  @Test
  fun rewindAsync_unrecordedArtifactSaveAheadOfSession_recordsSavedVersionOnRestore(): Unit =
    runBlocking {
      val runner = InMemoryRunner(agent = DummyAgent())
      val key = SessionKey("InMemoryRunner", "user", "session")
      val artifactService = runner.artifactService!!

      val session = runner.sessionService.createSession(key)

      val f1v0 = Part(text = "f1v0")
      assertEquals(0, artifactService.saveArtifact(session.key, "f1", f1v0))
      val unused1 =
        runner.sessionService.appendEvent(
          session,
          Event(
            invocationId = "invocation1",
            author = "agent",
            content = modelMessage("e1"),
            actions = EventActions(artifactDelta = mutableMapOf("f1" to 0)),
          ),
        )

      val f1v1 = Part(text = "f1v1")
      assertEquals(1, artifactService.saveArtifact(session.key, "f1", f1v1))
      val unused2 =
        runner.sessionService.appendEvent(
          session,
          Event(
            invocationId = "invocation2",
            author = "agent",
            content = modelMessage("e2"),
            actions = EventActions(artifactDelta = mutableMapOf("f1" to 1)),
          ),
        )

      // Advance the artifact store without recording an event in the session.
      assertEquals(2, artifactService.saveArtifact(session.key, "f1", Part(text = "f1v2")))

      runner.rewindAsync(
        userId = "user",
        sessionId = "session",
        rewindBeforeInvocationId = "invocation2",
      )

      val rewound = runner.sessionService.getSession(key)!!
      val rewindEvent = rewound.events.last()
      assertEquals(3, rewindEvent.actions.artifactDelta["f1"])
      assertEquals(f1v0, artifactService.loadArtifact(rewound.key, "f1", version = 3))
    }

  @Test
  fun rewindAsync_unrecordedArtifactSaveAheadOfSession_recordsSavedVersionOnInaccessible(): Unit =
    runBlocking {
      val runner = InMemoryRunner(agent = DummyAgent())
      val key = SessionKey("InMemoryRunner", "user", "session")
      val artifactService = runner.artifactService!!

      val session = runner.sessionService.createSession(key)

      val unused1 =
        runner.sessionService.appendEvent(
          session,
          Event(invocationId = "invocation1", author = "agent", content = modelMessage("e1")),
        )

      val f2v0 = Part(text = "f2v0")
      assertEquals(0, artifactService.saveArtifact(session.key, "f2", f2v0))
      val unused2 =
        runner.sessionService.appendEvent(
          session,
          Event(
            invocationId = "invocation2",
            author = "agent",
            content = modelMessage("e2"),
            actions = EventActions(artifactDelta = mutableMapOf("f2" to 0)),
          ),
        )

      // Advance the artifact store without recording an event in the session.
      assertEquals(1, artifactService.saveArtifact(session.key, "f2", Part(text = "f2v1")))

      runner.rewindAsync(
        userId = "user",
        sessionId = "session",
        rewindBeforeInvocationId = "invocation2",
      )

      val rewound = runner.sessionService.getSession(key)!!
      val rewindEvent = rewound.events.last()
      assertEquals(2, rewindEvent.actions.artifactDelta["f2"])
      assertNull(artifactService.loadArtifact(rewound.key, "f2", version = 2))
    }

  @Test
  fun runAsync_slidingWindowConfigured_compactsAfterInterval() = runTest {
    val summarizer = RecordingSummarizer(returning = compactionEvent(startTs = 0L, endTs = 0L))
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = echoAgent(),
            eventsCompactionConfig =
              EventsCompactionConfig(
                compactionInterval = 2,
                overlapSize = 0,
                summarizer = summarizer,
              ),
          )
      )

    // First invocation: only one completed invocation, below the interval.
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()
    assertTrue(summarizer.calls.isEmpty())

    // Second invocation: the interval is reached, so compaction fires exactly once over the four
    // raw events (user + model per invocation) from the two completed invocations.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi again"))
      .toList()
    assertEquals(1, summarizer.calls.size)
    assertEquals(4, summarizer.calls.single().size)

    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertEquals(1, events.count { it.actions.compaction != null })
  }

  @Test
  fun runAsync_belowCompactionInterval_doesNotCompact() = runTest {
    val summarizer = RecordingSummarizer(returning = compactionEvent(startTs = 0L, endTs = 0L))
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = echoAgent(),
            eventsCompactionConfig =
              EventsCompactionConfig(
                compactionInterval = 3,
                overlapSize = 0,
                summarizer = summarizer,
              ),
          )
      )

    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("a")).toList()
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("b")).toList()

    assertTrue(summarizer.calls.isEmpty())
    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertTrue(events.none { it.actions.compaction != null })
    // Two invocations, each appending a user and a model event, and no compaction event added.
    assertEquals(4, events.size)
  }

  @Test
  fun runAsync_threadsEventsCompactionConfigIntoInvocationContext() = runTest {
    // A token-threshold-only config (no sliding-window fields) must reach the InvocationContext so
    // intra-invocation request processors can read it.
    val summarizer = RecordingSummarizer()
    val config =
      EventsCompactionConfig(tokenThreshold = 100, eventRetentionSize = 2, summarizer = summarizer)
    var captured: EventsCompactionConfig? = null
    val agent =
      DummyAgent(name = "agent") { context ->
        captured = context.eventsCompactionConfig
        emit(
          Event(
            author = Role.MODEL,
            invocationId = context.invocationId,
            content = modelMessage("resp"),
          )
        )
      }
    val runner =
      InMemoryRunner(
        app = App(appName = "test_app", rootAgent = agent, eventsCompactionConfig = config)
      )

    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()

    assertEquals(config, captured)
  }

  @Test
  fun runAsync_noCompactionConfig_doesNotCompact() = runTest {
    val runner = InMemoryRunner(agent = echoAgent())

    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("a")).toList()
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("b")).toList()

    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertTrue(events.none { it.actions.compaction != null })
  }

  @Test
  fun construct_slidingWindowWithoutSummarizerAndNonLlmAgentRoot_throws() {
    assertFailsWith<IllegalArgumentException> {
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = DummyAgent(),
            eventsCompactionConfig = EventsCompactionConfig(compactionInterval = 2, overlapSize = 0),
          )
      )
    }
  }

  @Test
  fun construct_compactionConfigWithoutStrategyAndNonLlmAgentRoot_throws() {
    // A summarizer is resolved for any compaction config (not only sliding-window), so even a
    // strategy-less config requires a model and fails fast when the root is not an LlmAgent.
    assertFailsWith<IllegalArgumentException> {
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = DummyAgent(),
            eventsCompactionConfig = EventsCompactionConfig(),
          )
      )
    }
  }

  // ----- Context cache config propagation -----

  @Test
  fun runAsync_appWithContextCacheConfig_propagatesToInvocationContext() = runTest {
    val cacheConfig = ContextCacheConfig(cacheIntervals = 5)
    var capturedConfig: ContextCacheConfig? = null
    val agent =
      DummyAgent(name = "agent") { context ->
        capturedConfig = context.contextCacheConfig
        emit(
          Event(
            author = Role.MODEL,
            invocationId = context.invocationId,
            content = modelMessage("resp"),
          )
        )
      }
    val runner =
      InMemoryRunner(
        app = App(appName = "test_app", rootAgent = agent, contextCacheConfig = cacheConfig)
      )

    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()

    assertEquals(cacheConfig, capturedConfig)
  }

  @Test
  fun runAsync_appWithoutContextCacheConfig_invocationContextConfigIsNull() = runTest {
    // Sentinel non-null so the assertion meaningfully verifies the runner left it unset.
    var capturedConfig: ContextCacheConfig? = ContextCacheConfig()
    val agent =
      DummyAgent(name = "agent") { context ->
        capturedConfig = context.contextCacheConfig
        emit(
          Event(
            author = Role.MODEL,
            invocationId = context.invocationId,
            content = modelMessage("resp"),
          )
        )
      }
    val runner = InMemoryRunner(app = App(appName = "test_app", rootAgent = agent))

    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()

    assertNull(capturedConfig)
  }

  @Test
  fun runAsync_defaultSummarizerUsesRootLlmAgentModel() = runTest {
    // No summarizer supplied: the runner must build a default LlmEventSummarizer from the root
    // LlmAgent's model, so the compaction summary content comes from that model.
    val model = DummyModel(name = "model") { flowOf(LlmResponse(content = modelMessage("OK"))) }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = LlmAgent(name = "agent", model = model),
            eventsCompactionConfig = EventsCompactionConfig(compactionInterval = 2, overlapSize = 0),
          )
      )

    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi again"))
      .toList()

    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    val compaction = events.single { it.actions.compaction != null }
    assertEquals("OK", compaction.actions.compaction?.compactedContent?.parts?.firstOrNull()?.text)
  }

  @Test
  fun runAsync_initialStateDelta_visibleToOnUserMessageAndAgent() = runTest {
    val stateSeenByPlugin = mutableMapOf<String, Any?>()
    val stateSeenByAgent = mutableMapOf<String, Any?>()

    val plugin =
      object : Plugin {
        override val name = "state-observer"

        override suspend fun onUserMessage(
          invocationContext: InvocationContext,
          userMessage: Content,
        ): Content {
          stateSeenByPlugin["k"] = invocationContext.session.state["k"]
          return userMessage
        }
      }

    val agent =
      DummyAgent(
        name = "agent",
        onRunAsync = { context -> stateSeenByAgent["k"] = context.session.state["k"] },
      )

    val runner =
      InMemoryRunner(
        app = App(appName = "state_delta_app", rootAgent = agent, plugins = listOf(plugin))
      )

    runner
      .runAsync(
        userId = "user",
        sessionId = "session",
        newMessage = userMessage("hi"),
        stateDelta = mapOf("k" to "v"),
      )
      .toList()

    assertEquals("v", stateSeenByPlugin["k"])
    assertEquals("v", stateSeenByAgent["k"])

    // And the delta is still persisted to the session afterwards.
    val session =
      runner.sessionService.getSession(SessionKey("state_delta_app", "user", "session"))!!
    assertEquals("v", session.state["k"])
  }

  @Test
  fun runAsync_tokenThresholdConfigured_compactsWhenPromptExceedsThreshold() = runTest {
    val summarizer = RecordingSummarizer(returning = compactionEvent(startTs = 0L, endTs = 0L))
    // The model reports a prompt token count of 200 on every call, exceeding the threshold of 100.
    val model =
      DummyModel(name = "model") {
        flowOf(
          LlmResponse(
            content = modelMessage("resp"),
            usageMetadata = UsageMetadata(promptTokenCount = 200),
          )
        )
      }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = LlmAgent(name = "agent", model = model),
            eventsCompactionConfig =
              EventsCompactionConfig(
                tokenThreshold = 100,
                eventRetentionSize = 1,
                summarizer = summarizer,
              ),
          ),
        // Deterministic, strictly-increasing timestamps so the retention boundary never lands on a
        // same-millisecond wall-clock tie (which would empty the window and skip compaction).
        sessionService = MonotonicTimestampSessionService(),
      )

    // First turn: no prior usage metadata, the char estimate is tiny, so no compaction fires.
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()
    assertTrue(summarizer.calls.isEmpty())

    // Second turn: the prior model response reported 200 prompt tokens (>= 100), so the compaction
    // request processor fires before the model call of this turn.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi again"))
      .toList()

    assertEquals(1, summarizer.calls.size)
    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertEquals(1, events.count { it.actions.compaction != null })
  }

  @Test
  fun runAsync_bothStrategiesConfigured_tokenCompactionSuppressesSlidingWindow() = runTest {
    // Records calls and produces a realistic compaction range from the window.
    val summarizer =
      object : EventSummarizer {
        val calls: MutableList<List<Event>> = mutableListOf()

        override suspend fun summarizeEvents(events: List<Event>): Event {
          calls.add(events.toList())
          return compactionEvent(
            startTs = events.first().timestamp,
            endTs = events.last().timestamp,
          )
        }
      }
    // Reports a prompt token count over the threshold, enabling intra-invocation compaction.
    val model =
      DummyModel(name = "model") {
        flowOf(
          LlmResponse(
            content = modelMessage("resp"),
            usageMetadata = UsageMetadata(promptTokenCount = 200),
          )
        )
      }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = LlmAgent(name = "agent", model = model),
            // Both strategies on: sliding-window (post-invocation) and token-threshold
            // (intra-invocation).
            eventsCompactionConfig =
              EventsCompactionConfig(
                compactionInterval = 2,
                overlapSize = 0,
                tokenThreshold = 100,
                eventRetentionSize = 1,
                summarizer = summarizer,
              ),
          ),
        // Deterministic, strictly-increasing timestamps so the token-threshold retention boundary
        // does not land on a same-millisecond wall-clock tie (which would retain "resp" too).
        sessionService = MonotonicTimestampSessionService(),
      )

    // Turn 1: neither fires yet -- no reported token count, and below the sliding interval.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("first"))
      .toList()
    assertTrue(summarizer.calls.isEmpty())

    // Turn 2: token-threshold fires before the model call and advances the compaction boundary, so
    // the post-invocation sliding-window sees only one new invocation (< interval) and is
    // suppressed.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("second"))
      .toList()

    // Exactly one compaction fired, and it was token-threshold's: its window is the tail-retention
    // selection (older events, "second" kept raw). A sliding-window compaction would instead have
    // used an invocation window that includes "second".
    val windowTexts =
      summarizer.calls.single().flatMap { it.content?.parts.orEmpty() }.mapNotNull { it.text }
    assertEquals(listOf("first", "resp"), windowTexts)

    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertEquals(1, events.count { it.actions.compaction != null })
  }

  @Test
  fun runAsync_tokenThreshold_firesMidInvocationInToolLoopAndFoldsPriorSummary() = runTest {
    // Records each compaction window and returns a summary tagged with the call index, so a
    // folded-in prior summary is identifiable by its text.
    val summarizer =
      object : EventSummarizer {
        val calls: MutableList<List<Event>> = mutableListOf()

        override suspend fun summarizeEvents(events: List<Event>): Event {
          calls.add(events.toList())
          return compactionEvent(
            startTs = events.first().timestamp,
            endTs = events.last().timestamp,
            summary = "SUMMARY_${calls.size}",
          )
        }
      }
    // Model calls in order: turn 1 (text), turn 2 call 1 (function call), turn 2 call 2 (final
    // text). The first two report a prompt token count over the threshold so the pre-call
    // token-threshold compaction fires before the model calls that follow them.
    var modelCalls = 0
    val model =
      DummyModel(name = "model") { _ ->
        modelCalls++
        when (modelCalls) {
          1 ->
            flowOf(
              LlmResponse(
                content = modelMessage("answer-1"),
                usageMetadata = UsageMetadata(promptTokenCount = 200),
              )
            )
          2 ->
            flowOf(
              LlmResponse(
                content = modelFunctionCall("dummy_tool", id = "call_1"),
                usageMetadata = UsageMetadata(promptTokenCount = 200),
              )
            )
          else -> flowOf(LlmResponse(content = modelMessage("answer-2")))
        }
      }
    var toolCalls = 0
    val tool =
      DummyTool(name = "dummy_tool") { _, _ ->
        toolCalls++
        mapOf("status" to "done")
      }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "test_app",
            rootAgent = LlmAgent(name = "agent", model = model, tools = listOf(tool)),
            // Token-threshold only, so the post-invocation sliding window stays out of the way.
            eventsCompactionConfig =
              EventsCompactionConfig(
                tokenThreshold = 100,
                eventRetentionSize = 1,
                summarizer = summarizer,
              ),
          ),
        // Strictly increasing timestamps keep the compaction boundary deterministic across
        // platforms (Robolectric freezes the wall clock).
        sessionService = MonotonicTimestampSessionService(),
      )

    // Turn 1: seeds a reported prompt token count; nothing to compact yet.
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi")).toList()
    assertTrue(summarizer.calls.isEmpty())

    // Turn 2: a single invocation with a tool-call loop => two model calls. Token-threshold
    // compaction fires before each: once at invocation start, then again mid-invocation before the
    // post-tool model call.
    runner
      .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi2"))
      .toList()

    // Two model calls happened in the single turn-2 invocation, and the tool ran once.
    assertEquals(3, modelCalls)
    assertEquals(1, toolCalls)

    // Compaction fired twice in turn 2: at invocation start and again mid-invocation (before the
    // post-tool model call).
    assertEquals(2, summarizer.calls.size)

    // The mid-invocation compaction folded in the prior summary: its window starts with the first
    // compaction's summary followed by the turn-2 user message (older events are compacted; the
    // function-call/response tail is kept raw).
    val secondWindowTexts =
      summarizer.calls[1].flatMap { it.content?.parts.orEmpty() }.mapNotNull { it.text }
    assertEquals(listOf("SUMMARY_1", "hi2"), secondWindowTexts)

    // Both summaries are persisted to the session.
    val events =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertEquals(2, events.count { it.actions.compaction != null })
  }

  @Test
  fun runAsync_onEventPluginMutatesEvents_persistsStreamedFinalEventOnly() = runBlocking {
    // Guards two behaviors: the session stores the onEvent output (not the raw event), and the
    // partial == false gate keeps a streamed partial event out of history.
    val plugin =
      object : Plugin {
        override val name = "event-mutator"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event =
          if (event.author == Role.MODEL) event.copy(content = modelMessage("mutated")) else event
      }

    val agent =
      DummyAgent(name = "agent") { context ->
        emit(
          Event(
            author = Role.MODEL,
            invocationId = context.invocationId,
            content = modelMessage("partial"),
            partial = true,
          )
        )
        emit(
          Event(
            author = Role.MODEL,
            invocationId = context.invocationId,
            content = modelMessage("original"),
          )
        )
      }

    val runner =
      InMemoryRunner(
        app = App(appName = "on_event_app", rootAgent = agent, plugins = listOf(plugin))
      )

    val streamed =
      runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
        .toList()

    val streamedModelEvents = streamed.filter { it.author == Role.MODEL }
    assertEquals(2, streamedModelEvents.size)
    assertTrue(streamedModelEvents.any { it.partial })
    assertTrue(streamedModelEvents.all { it.content?.parts?.firstOrNull()?.text == "mutated" })
    val streamedFinalEvent = streamedModelEvents.single { !it.partial }

    val persisted =
      assertNotNull(runner.sessionService.getSession(SessionKey("on_event_app", "user", "session")))
        .events
    val persistedModelEvent = persisted.single { it.author == Role.MODEL }
    // The persisted event is the mutated final one; before the fix it was the raw "original".
    assertEquals("mutated", persistedModelEvent.content?.parts?.firstOrNull()?.text)
    assertEquals(streamedFinalEvent.id, persistedModelEvent.id)
  }

  @Test
  fun runAsync_onEventPluginRebuildsStreamedEvents_keepsTheirIdentity() = runBlocking {
    // Clients group a streamed reply's chunks by event id, so a rebuilt event must keep its id.
    val seenByPlugin = mutableListOf<Event>()
    val plugin =
      object : Plugin {
        override val name = "event-rebuilder"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
          seenByPlugin.add(event)
          // A fixed timestamp, so the timestamp check fails unless the runner restores it.
          return Event(content = event.content, partial = event.partial, timestamp = 0L)
        }
      }
    val runner =
      InMemoryRunner(
        app = App(appName = "rebuild_app", rootAgent = streamingAgent(), plugins = listOf(plugin))
      )

    val streamed = runner.streamReply(userId = "user", sessionId = "session")

    assertEquals(listOf(true, true, false), streamed.map { it.partial })
    assertEquals(1, streamed.map { it.id }.toSet().size)
    assertEquals(seenByPlugin.map { it.id }, streamed.map { it.id })
    assertEquals(seenByPlugin.map { it.invocationId }, streamed.map { it.invocationId })
    assertEquals(seenByPlugin.map { it.timestamp }, streamed.map { it.timestamp })
    assertEquals(seenByPlugin.map { it.author }, streamed.map { it.author })
    val persisted =
      assertNotNull(runner.sessionService.getSession(SessionKey(runner.appName, "user", "session")))
        .events
    assertEquals(streamed.last().id, persisted.single { it.author == "agent" }.id)
  }

  @Test
  fun runAsync_chainedOnEventPlugins_laterPluginSeesTheOriginalIdentity() = runBlocking {
    val seenByRebuilder = mutableListOf<Event>()
    val seenByRecorder = mutableListOf<Event>()
    val rebuilder =
      object : Plugin {
        override val name = "event-rebuilder"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
          seenByRebuilder.add(event)
          return Event(
            author = "rewriter",
            content = event.content,
            partial = event.partial,
            timestamp = 0L,
          )
        }
      }
    val recorder =
      object : Plugin {
        override val name = "event-recorder"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
          seenByRecorder.add(event)
          return event
        }
      }
    val runner =
      InMemoryRunner(
        app =
          App(
            appName = "chain_app",
            rootAgent = streamingAgent(),
            plugins = listOf(rebuilder, recorder),
          )
      )

    val streamed = runner.streamReply(userId = "user", sessionId = "session")

    assertEquals(seenByRebuilder.map { it.id }, seenByRecorder.map { it.id })
    assertEquals(seenByRebuilder.map { it.invocationId }, seenByRecorder.map { it.invocationId })
    assertEquals(seenByRebuilder.map { it.timestamp }, seenByRecorder.map { it.timestamp })
    assertEquals(seenByRecorder.map { it.id }, streamed.map { it.id })
    // A plugin may still set the author.
    assertEquals(listOf("rewriter", "rewriter", "rewriter"), streamed.map { it.author })
  }

  @Test
  fun runAsync_beforeRunBreakEarlyExitEventPassesThroughOnEventBeforePersistence() = runBlocking {
    // Arrange: mirrors Python test_runner_processes_before_run_early_exit_with_event_callback.
    val haltedContent = modelMessage("halted by beforeRun")
    val metadataSeenByOnEvent = mutableListOf<Map<String, Any?>?>()
    val plugin =
      object : Plugin {
        override val name: String = "halt_and_tag"

        override suspend fun beforeRun(
          invocationContext: InvocationContext
        ): CallbackChoice<Unit, Content> = CallbackChoice.Break(haltedContent)

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
          metadataSeenByOnEvent.add(event.customMetadata)
          return event.copy(customMetadata = mapOf("tagged_by" to "onEvent"))
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "early_exit_app", rootAgent = echoAgent(), plugins = listOf(plugin))
      )

    // Act
    val streamed =
      runner
        .runAsync(
          userId = "user",
          sessionId = "session",
          newMessage = userMessage("hi"),
          runConfig = RunConfig(customMetadata = mapOf("run_key" to "run_val")),
        )
        .toList()
    val persisted =
      assertNotNull(
          runner.sessionService.getSession(SessionKey("early_exit_app", "user", "session"))
        )
        .events

    // Assert: onEvent saw the run metadata, and the run metadata survives its replacement.
    val streamedEarlyExit = streamed.single()
    assertEquals(listOf<Map<String, Any?>?>(mapOf("run_key" to "run_val")), metadataSeenByOnEvent)
    assertEquals(haltedContent, streamedEarlyExit.content)
    assertEquals(
      mapOf("run_key" to "run_val", "tagged_by" to "onEvent"),
      streamedEarlyExit.customMetadata,
    )
    assertEquals(streamedEarlyExit, persisted.single { it.author == Role.MODEL })
  }

  @Test
  fun runAsync_plainRootLlmAgent_staysOnTheClassicFlow() = runBlocking {
    // Arrange: a root with no mode and no task or single-turn sub-agents does not opt in.
    val agent =
      LlmAgent(
        name = "assistant",
        model = DummyModel.createSequential("m", listOf(LlmResponse(content = modelMessage("hi")))),
      )
    val runner = InMemoryRunner(agent = agent)

    // Act
    val events = runner.runAsync("u", "s", newMessage = userMessage("hello")).toList()

    // Assert: the classic flow stamps no node path.
    assertTrue(events.isNotEmpty())
    assertTrue(events.all { it.nodeInfo == null })
  }

  @Test
  fun runAsync_plainLlmAgentPassedAsNode_runsOnTheNodePath() = runBlocking {
    // Arrange
    val agent =
      LlmAgent(
        name = "assistant",
        model = DummyModel.createSequential("m", listOf(LlmResponse(content = modelMessage("hi")))),
      )

    // Act
    val events = nodeRunner(agent).runAsync("u", "s", newMessage = userMessage("hello")).toList()

    // Assert
    assertEquals(listOf("assistant@1"), events.mapNotNull { it.nodeInfo?.path }.distinct())
  }

  @Test
  fun constructor_modeInAgentRootTree_isRejected() {
    // Arrange: a chat agent under a sequential root that is passed as an agent, not as a node.
    val agent = LlmAgent(name = "a", mode = AgentMode.CHAT, model = DummyModel("m"))
    val root = SequentialAgent(name = "pipeline", subAgents = listOf(agent))

    // Act
    val error = assertFailsWith<IllegalArgumentException> { InMemoryRunner(agent = root) }

    // Assert
    assertContains(error.message.orEmpty(), "Agents [a] set a mode")
  }

  @Test
  fun runAsync_chatRootLlmAgent_stampsNodePathAndPersistsErrorEventOnFailure() = runBlocking {
    // Arrange
    var calls = 0
    val agent =
      LlmAgent(
        name = "assistant",
        mode = AgentMode.CHAT,
        model =
          DummyModel("m") {
            calls += 1
            if (calls == 1) {
              flowOf(LlmResponse(content = modelMessage("hello")))
            } else {
              flow { error("model boom") }
            }
          },
      )
    val runner = nodeRunner(agent)

    // Act
    val firstTurn =
      runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
        .toList()
    val error =
      assertFailsWith<IllegalStateException> {
        runner
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("again"))
          .toList()
      }
    val session =
      assertNotNull(
        runner.sessionService.getSession(SessionKey("InMemoryRunner", "user", "session"))
      )

    // Assert
    assertEquals("assistant@1", firstTurn.single().nodeInfo?.path)
    assertEquals("model boom", error.message)
    val errorEvent = session.events.last()
    assertEquals("assistant", errorEvent.author)
    assertEquals("assistant@1", errorEvent.nodeInfo?.path)
    assertEquals("IllegalStateException", errorEvent.errorCode)
    assertEquals("model boom", errorEvent.errorMessage)
  }

  @Test
  fun runAsync_functionResponseMixedWithText_throwsBeforeCallingModel() = runBlocking {
    // Arrange
    var calls = 0
    val approve = DummyTool(name = "approve", isLongRunning = true, onRun = { _, _ -> Unit })
    val agent =
      LlmAgent(
        name = "assistant",
        mode = AgentMode.CHAT,
        model =
          DummyModel("m") {
            calls += 1
            flowOf(modelFunctionCallResponse("approve", id = "call-1"))
          },
        tools = listOf(approve),
      )
    val runner = nodeRunner(agent)
    runner.runAsync(userId = "user", sessionId = "session", newMessage = userMessage("go")).toList()
    val mixed =
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              functionResponse =
                FunctionResponse(
                  id = "call-1",
                  name = "approve",
                  response = mapOf("status" to "approved"),
                )
            ),
            Part(text = "and thanks"),
          ),
      )

    // Act
    val error =
      assertFailsWith<IllegalArgumentException> {
        runner.runAsync(userId = "user", sessionId = "session", newMessage = mixed).toList()
      }

    // Assert
    assertEquals(
      "Message cannot contain both function responses and text. Function responses resume an" +
        " existing invocation while text starts a new one.",
      error.message,
    )
    assertEquals(1, calls)
  }

  @Test
  fun runAsync_chatRootAnswerOffItsRequestSchema_reachesTheModel() = runBlocking {
    // Arrange: the agent asks for an integer and the user answers with text.
    var calls = 0
    val agent =
      LlmAgent(
        name = "assistant",
        mode = AgentMode.CHAT,
        model =
          DummyModel("m") {
            calls += 1
            if (calls == 1) {
              flowOf(
                modelFunctionCallResponse(
                  FunctionCall.REQUEST_INPUT_FUNCTION_CALL_NAME,
                  mapOf(
                    "message" to "How old are you?",
                    "response_schema" to mapOf("type" to "INTEGER"),
                  ),
                  id = "ask-1",
                )
              )
            } else {
              flowOf(LlmResponse(content = modelMessage("Thanks.")))
            }
          },
        tools = listOf(RequestInputTool()),
      )
    val runner =
      InMemoryRunner(
        App(
          appName = "app",
          rootNode = agent,
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    val first =
      runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
        .toList()

    // Act
    val second =
      runner
        .runAsync(
          userId = "user",
          sessionId = "session",
          invocationId = first.first().invocationId,
          newMessage =
            userFunctionResponse(
              FunctionCall.REQUEST_INPUT_FUNCTION_CALL_NAME,
              "ask-1",
              mapOf("result" to "old"),
            ),
        )
        .toList()

    // Assert: the agent reads the answer itself, so the run goes on to the model.
    assertEquals(2, calls)
    assertTrue(second.any { event -> event.content?.parts.orEmpty().any { it.text == "Thanks." } })
  }

  @Test
  fun runAsync_dottedRootLlmAgentName_runsOnNodePath() = runBlocking {
    // Arrange
    val sub =
      LlmAgent(
        name = "sub_1",
        model =
          DummyModel.createSequential("ms", listOf(modelTransferToAgentResponse("support.bot"))),
      )
    val agent =
      LlmAgent(
        name = "support.bot",
        mode = AgentMode.CHAT,
        model =
          DummyModel.createSequential(
            "m",
            listOf(
              modelTransferToAgentResponse("sub_1"),
              LlmResponse(content = modelMessage("ready")),
            ),
          ),
        subAgents = listOf(sub),
      )
    val dottedSub =
      LlmAgent(
        name = "billing.desk",
        model = DummyModel("mb") { flowOf(LlmResponse(content = modelMessage("unused"))) },
      )
    var rootCalls = 0
    val rootWithDottedSub =
      LlmAgent(
        name = "root",
        mode = AgentMode.CHAT,
        model =
          DummyModel("mr") {
            rootCalls += 1
            flowOf(modelTransferToAgentResponse("billing.desk"))
          },
        subAgents = listOf(dottedSub),
      )

    // Act
    val events =
      nodeRunner(agent)
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
        .toList()
    val childError =
      assertFailsWith<IllegalArgumentException> {
        nodeRunner(rootWithDottedSub)
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
          .toList()
      }

    // Assert
    assertEquals(
      listOf("support.bot@1", "support.bot@1/sub_1@1", "support.bot@2"),
      events.mapNotNull { it.nodeInfo?.path }.distinct(),
    )
    assertContains(childError.message.orEmpty(), "[billing.desk]")
    assertEquals(0, rootCalls)
  }

  @Test
  fun runAsync_chatRootFollowUpAtSubAgent_rebuildsAncestorPathForEachHop() = runBlocking {
    // Arrange: the first turn hands off to sub_1, so the next turn starts there and hops on.
    fun runnerWhereSub1Then(secondTurn: LlmResponse): InMemoryRunner {
      val sub1 =
        LlmAgent(
          name = "sub_1",
          model =
            DummyModel.createSequential(
              "m1",
              listOf(LlmResponse(content = modelMessage("hi from sub_1")), secondTurn),
            ),
        )
      val sub2 =
        LlmAgent(
          name = "sub_2",
          model =
            DummyModel.createSequential("m2", listOf(LlmResponse(content = modelMessage("sub_2")))),
        )
      val root =
        LlmAgent(
          name = "root",
          mode = AgentMode.CHAT,
          model =
            DummyModel.createSequential(
              "m0",
              listOf(
                modelTransferToAgentResponse("sub_1"),
                LlmResponse(content = modelMessage("root again")),
              ),
            ),
          subAgents = listOf(sub1, sub2),
        )
      return nodeRunner(root)
    }
    suspend fun secondTurnPaths(runner: InMemoryRunner): List<String> {
      runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
        .toList()
      return runner
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("more"))
        .toList()
        .mapNotNull { it.nodeInfo?.path }
        .distinct()
    }

    // Act
    val toSibling = secondTurnPaths(runnerWhereSub1Then(modelTransferToAgentResponse("sub_2")))
    val toParent = secondTurnPaths(runnerWhereSub1Then(modelTransferToAgentResponse("root")))

    // Assert
    assertEquals(listOf("root@1/sub_1@1", "root@1/sub_2@1"), toSibling)
    assertEquals(listOf("root@1/sub_1@1", "root@2"), toParent)
  }

  @Test
  fun constructor_rootWithDottedAgentUnderSequentialAgent_isRejected() {
    // Arrange: any agent in the tree of a root passed as a node can start a later turn as a node.
    val step = LlmAgent(name = "x.y", model = DummyModel("ms"))
    val root =
      LlmAgent(
        name = "root",
        mode = AgentMode.CHAT,
        model = DummyModel("mr"),
        subAgents = listOf(SequentialAgent(name = "pipeline", subAgents = listOf(step))),
      )

    // Act
    val error = assertFailsWith<IllegalArgumentException> { nodeRunner(root) }

    // Assert
    assertContains(error.message.orEmpty(), "[x.y]")
  }

  @Test
  fun runAsync_chatRootAnswerToCustomSubAgent_runsSubAgentOnNodePath() = runBlocking {
    // Arrange: the root hands off to a custom agent that waits on a long-running call.
    val custom =
      object : BaseAgent(name = "custom") {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {
          val answered =
            context.session.events.any { e -> e.functionResponses().any { it.id == "call-1" } }
          val content =
            if (answered) modelMessage("approved") else modelFunctionCall("approve", id = "call-1")
          val longRunning = if (answered) emptySet() else setOf("call-1")
          emit(
            Event(
              invocationId = context.invocationId,
              author = name,
              content = content,
              longRunningToolIds = longRunning,
            )
          )
        }
      }
    val root =
      LlmAgent(
        name = "root",
        mode = AgentMode.CHAT,
        model = DummyModel.createSequential("mr", listOf(modelTransferToAgentResponse("custom"))),
        subAgents = listOf(custom),
      )
    val runner = nodeRunner(root)
    val unused = runner.runAsync("user", "session", newMessage = userMessage("hi")).toList()

    // Act
    val events =
      runner
        .runAsync("user", "session", newMessage = userFunctionResponse("approve", id = "call-1"))
        .toList()

    // Assert: the answer resumes the custom agent as a node under the root.
    val reply = events.single { it.author == "custom" && it.content != null }
    assertEquals("approved", reply.content?.parts?.single()?.text)
    assertEquals("root@1/custom@1", reply.nodeInfo?.path)
  }

  @Test
  fun runAsync_chatRootTransferChain_runsEachHopAsNodeAndRejectsSelfOrUnrelated() = runBlocking {
    // Arrange: cyclic transfer chain root -> sub_1 -> sub_2 -> root.
    var rootAfterCallbacks = 0
    val sub2 =
      LlmAgent(
        name = "sub_2",
        model = DummyModel.createSequential("m2", listOf(modelTransferToAgentResponse("root"))),
      )
    val sub1 =
      LlmAgent(
        name = "sub_1",
        model = DummyModel.createSequential("m1", listOf(modelTransferToAgentResponse("sub_2"))),
      )
    val root =
      LlmAgent(
        name = "root",
        mode = AgentMode.CHAT,
        model =
          DummyModel.createSequential(
            "m0",
            listOf(
              modelTransferToAgentResponse("sub_1"),
              LlmResponse(content = modelMessage("done")),
            ),
          ),
        subAgents = listOf(sub1, sub2),
        inputSchema = Schema(type = Type.OBJECT),
        afterAgentCallbacks =
          listOf(
            AfterAgentCallback {
              rootAfterCallbacks += 1
              CallbackChoice.Continue(Unit)
            }
          ),
      )
    val selfTarget =
      LlmAgent(
        name = "sub_1",
        model = DummyModel.createSequential("ms", listOf(modelTransferToAgentResponse("sub_1"))),
      )
    val selfRoot =
      LlmAgent(
        name = "root",
        mode = AgentMode.CHAT,
        model = DummyModel.createSequential("mr", listOf(modelTransferToAgentResponse("sub_1"))),
        subAgents = listOf(selfTarget),
      )
    val grandchild =
      LlmAgent(
        name = "sub_1_1",
        model = DummyModel.createSequential("mg", listOf(modelTransferToAgentResponse("sub_2"))),
      )
    val unrelatedRoot =
      LlmAgent(
        name = "root",
        mode = AgentMode.CHAT,
        model = DummyModel.createSequential("mu", listOf(modelTransferToAgentResponse("sub_1"))),
        subAgents =
          listOf(
            LlmAgent(
              name = "sub_1",
              model =
                DummyModel.createSequential("m1", listOf(modelTransferToAgentResponse("sub_1_1"))),
              subAgents = listOf(grandchild),
            ),
            LlmAgent(name = "sub_2", model = DummyModel("m2")),
          ),
      )

    // Act
    val events =
      nodeRunner(root)
        .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
        .toList()
    val selfError =
      assertFailsWith<IllegalArgumentException> {
        nodeRunner(selfRoot)
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
          .toList()
      }
    val unrelatedError =
      assertFailsWith<IllegalArgumentException> {
        nodeRunner(unrelatedRoot)
          .runAsync(userId = "user", sessionId = "session", newMessage = userMessage("hi"))
          .toList()
      }

    // Assert
    assertEquals(
      listOf("root@1", "root@1/sub_1@1", "root@1/sub_2@1", "root@2"),
      events.mapNotNull { it.nodeInfo?.path }.distinct(),
    )
    assertEquals(2, rootAfterCallbacks)
    assertEquals("Agent 'sub_1' cannot transfer to itself.", selfError.message)
    assertContains(
      unrelatedError.message.orEmpty(),
      "Cannot transfer from 'sub_1_1' to unrelated agent 'sub_2'.",
    )
  }

  // -- A canceled run is sealed, as in ADK Python -------------------------------------------------

  @Test
  fun runAsync_canceledAfterAToolCall_answersItWithAnAbortError() = runBlocking {
    for (asWorkflow in listOf(false, true)) {
      // Arrange
      val plugin = AfterRunRecorder()
      val agent = toolAgent(slowTool())
      val root: Node = if (asWorkflow) Workflow("wf", listOf(Edge(Start, agent))) else agent
      val runner = InMemoryRunner(App(appName = "app", rootNode = root, plugins = listOf(plugin)))

      // Act
      cancelRunAt(runner) { it.functionCalls().isNotEmpty() }

      // Assert
      val seal = runner.storedEvents().filter { it.errorCode == INVOCATION_ABORTED }
      assertEquals(listOf("tool_agent"), seal.map { it.author }, "workflow=$asWorkflow")
      val response = seal.single().functionResponses().single()
      assertEquals("slow" to mapOf("error" to ABORTED), response.name to response.response)
      assertEquals(0, plugin.afterRuns)
    }
  }

  @Test
  fun runAsync_turnAfterACanceledTool_showsTheModelTheAbortError() = runBlocking {
    // Arrange
    val requests = mutableListOf<LlmRequest>()
    val responses =
      listOf(modelFunctionCallResponse("slow"), LlmResponse(content = modelMessage("Recovered")))
    val model =
      DummyModel("m") { request -> flowOf(responses[requests.size]).also { requests += request } }
    val runner = InMemoryRunner(App(appName = "app", rootAgent = toolAgent(slowTool(), model)))
    cancelRunAt(runner) { it.functionCalls().isNotEmpty() }

    // Act
    val events = runner.runAsync("user", "s", newMessage = userMessage("Next question")).toList()

    // Assert
    assertEquals(listOf("Recovered"), events.mapNotNull { it.content?.parts?.firstOrNull()?.text })
    val answers = requests.last().contents.flatMap { it.parts }.mapNotNull { it.functionResponse }
    assertEquals(listOf(mapOf("error" to ABORTED)), answers.map { it.response })
  }

  @Test
  fun runAsync_canceledWithNoOpenCall_storesOneContentLessEventFromTheRoot() = runBlocking {
    // Arrange
    val agent =
      DummyAgent("text_agent") { context ->
        emit(modelEvent("Generating", invocationId = context.invocationId, author = "text_agent"))
        awaitCancellation()
      }
    val runner = InMemoryRunner(App(appName = "app", rootAgent = agent))

    // Act
    cancelRunAt(runner) { it.author == "text_agent" }

    // Assert
    val seal = runner.storedEvents().single { it.errorCode == INVOCATION_ABORTED }
    assertEquals("text_agent" to ABORTED, seal.author to seal.errorMessage)
    assertNull(seal.content)
  }

  @Test
  fun runAsync_canceled_sealGoesThroughOnEventWithTheRunConfigMetadata() = runBlocking {
    // Arrange
    val seenByPlugin = mutableListOf<Event>()
    val plugin =
      object : Plugin {
        override val name = "abort_recorder"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
          if (event.errorCode == INVOCATION_ABORTED) seenByPlugin += event
          return event
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = toolAgent(slowTool()), plugins = listOf(plugin))
      )

    // Act
    cancelRunAt(runner, RunConfig(customMetadata = mapOf("label" to "value"))) {
      it.functionCalls().isNotEmpty()
    }

    // Assert
    assertEquals(mapOf<String, Any?>("label" to "value"), seenByPlugin.single().customMetadata)
    val seal = runner.storedEvents().single { it.errorCode == INVOCATION_ABORTED }
    assertEquals(mapOf<String, Any?>("label" to "value"), seal.customMetadata)
  }

  @Test
  fun runAsync_canceledDuringALongRunningCall_leavesItOpen() = runBlocking {
    // Arrange
    val job = DummyTool("job", isLongRunning = true, onRun = { _, _ -> awaitCancellation() })
    val runner =
      InMemoryRunner(App(appName = "app", rootAgent = toolAgent(job, callNames = listOf("job"))))

    // Act
    cancelRunAt(runner) { it.functionCalls().isNotEmpty() }

    // Assert
    val events = runner.storedEvents()
    assertTrue(events.none { it.errorCode == INVOCATION_ABORTED })
    assertTrue(events.none { it.functionResponses().isNotEmpty() })
  }

  @Test
  fun runAsync_canceledBesideALongRunningCall_sealsOnlyTheOrdinaryCall() = runBlocking {
    // Arrange
    val job =
      DummyTool("job", isLongRunning = true, onRun = { _, _ -> mapOf("status" to "pending") })
    val agent =
      LlmAgent(
        name = "tool_agent",
        model =
          DummyModel.createSequential(
            "m",
            listOf(
              modelParallelFunctionCallsResponse(
                FunctionCall("job", emptyMap(), "job_1"),
                FunctionCall("slow", emptyMap(), "slow_1"),
              )
            ),
          ),
        tools = listOf(job, slowTool()),
      )
    val runner = InMemoryRunner(App(appName = "app", rootAgent = agent))

    // Act
    cancelRunAt(runner) { it.functionCalls().isNotEmpty() }

    // Assert
    val sealed =
      runner
        .storedEvents()
        .filter { it.errorCode == INVOCATION_ABORTED }
        .flatMap { it.functionResponses() }
    assertEquals(listOf("slow"), sealed.map { it.name })
  }

  @Test
  fun runAsync_canceledAtAConfirmation_sealsNothingAndTheApprovalRunsTheTool() = runBlocking {
    // Arrange
    var paid = 0
    val pay =
      object : FunctionTool(name = "pay", description = "Pays.", requiresConfirmation = true) {
        override fun declaration(): FunctionDeclaration? = null

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
          paid++
          return mapOf("paid" to 5L)
        }
      }
    val runner =
      InMemoryRunner(
        App(
          appName = "app",
          rootAgent =
            toolAgent(
              pay,
              callNames = listOf("pay"),
              reply = LlmResponse(content = modelMessage("Paid")),
            ),
        )
      )
    // Canceled as the turn pauses: the request and the call's stand-in answer are stored.
    cancelRunAt(runner) { event -> event.functionResponses().any { it.name == "pay" } }
    val confirmationId =
      runner
        .storedEvents()
        .flatMap { it.functionCalls() }
        .single { it.name == FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME }
        .id

    // Act
    val unused =
      runner
        .runAsync(
          "user",
          "s",
          newMessage =
            userFunctionResponse(
              FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
              id = confirmationId,
              response = mapOf("confirmed" to true),
            ),
        )
        .toList()

    // Assert
    assertEquals(1, paid)
    assertTrue(runner.storedEvents().none { it.errorCode == INVOCATION_ABORTED })
  }

  @Test
  fun runAsync_canceledWhileASingleTurnHelperWaits_leavesTheCallToItOpen() = runBlocking {
    // Arrange: the helper, called as a tool, waits on a long-running call.
    val approve = DummyTool("approve", isLongRunning = true, onRun = { _, _ -> Unit })
    val helper =
      LlmAgent(
        name = "helper",
        model = DummyModel.createSequential("h", listOf(modelFunctionCallResponse("approve"))),
        description = "Helps.",
        tools = listOf(approve),
        mode = AgentMode.SINGLE_TURN,
      )
    val root =
      LlmAgent(
        name = "root_agent",
        model =
          DummyModel.createSequential(
            "r",
            listOf(modelFunctionCallResponse("helper", mapOf("request" to "approve"))),
          ),
        subAgents = listOf(helper),
      )
    val runner = InMemoryRunner(App(appName = "app", rootNode = root))

    // Act
    cancelRunAt(runner) { event -> event.functionCalls().any { it.name == "approve" } }

    // Assert
    val events = runner.storedEvents()
    assertEquals(listOf("helper", "approve"), events.flatMap { it.functionCalls() }.map { it.name })
    assertTrue(events.none { it.functionResponses().isNotEmpty() })
  }

  @Test
  fun runAsync_callerStopsEarly_sealsNothing() = runBlocking {
    // Arrange
    val runner = InMemoryRunner(App(appName = "app", rootAgent = toolAgent(slowTool())))

    // Act: first() stops at the call event, which is no cancel of the run.
    val unused = runner.runAsync("user", "s", newMessage = userMessage("go")).first()

    // Assert
    val events = runner.storedEvents()
    assertTrue(events.none { it.errorCode == INVOCATION_ABORTED })
    assertTrue(events.none { it.functionResponses().isNotEmpty() })
  }

  @Test
  fun runAsync_resumingACanceledInvocation_goesOnWithoutRunningTheToolAgain() = runBlocking {
    // Arrange
    var runs = 0
    val counted =
      DummyTool(
        "slow",
        onRun = { _, _ ->
          runs++
          mapOf("done" to true)
        },
      )
    val reply = LlmResponse(content = modelMessage("Recovered"))
    val runner =
      InMemoryRunner(
        App(
          appName = "app",
          rootAgent = toolAgent(counted, reply = reply),
          resumabilityConfig = ResumabilityConfig(isResumable = true),
        )
      )
    cancelRunAt(runner) { it.functionCalls().isNotEmpty() }
    val invocationId = runner.storedEvents().first().invocationId

    // Act
    val resumed = runner.runAsync("user", "s", invocationId = invocationId).toList()

    // Assert: the cancel came before the tool ran, and the resume does not run it.
    assertEquals(0, runs)
    assertEquals(listOf("Recovered"), resumed.mapNotNull { it.content?.parts?.firstOrNull()?.text })
  }

  @Test
  fun findAgentToRun_contentLessSealFromTheRoot_keepsTheSubAgentThatReplied() = runBlocking {
    // Arrange
    val sub = LlmAgent(name = "sub", model = DummyModel("model"))
    val rootAgent = LlmAgent(name = "root", model = DummyModel("model"), subAgents = listOf(sub))
    val runner = TestRunner(rootAgent)
    val reply =
      Event(author = "sub", content = modelMessage("Sub response"), invocationId = "inv-1")
    val seal =
      buildAbortEvents(listOf(reply), "inv-1", "root", branch = null, keepOpen = emptySet())

    // Act
    val result =
      runner.callFindAgentToRun(
        contextWith(runner, rootAgent, listOf(reply) + seal, "inv-2"),
        rootAgent,
      )

    // Assert
    assertEquals("sub", result.name)
  }

  @Test
  fun findAgentToRun_answerToASealedCall_isNotRoutedToItsAgent() = runBlocking {
    // Arrange
    val specialist = DummyAgent("specialist", disallowTransferToParent = true)
    val rootAgent = DummyAgent("root", subAgents = listOf(specialist))
    val runner = TestRunner(rootAgent)
    val call =
      Event(
        author = "specialist",
        content = modelFunctionCall("tool", id = "c1"),
        invocationId = "inv-1",
      )
    val seal = buildAbortEvents(listOf(call), "inv-1", "root", branch = null, keepOpen = emptySet())
    val answer =
      Event(
        author = Role.USER,
        content = userFunctionResponse("tool", id = "c1"),
        invocationId = "inv-2",
      )

    // Act
    val result =
      runner.callFindAgentToRun(
        contextWith(runner, rootAgent, listOf(call) + seal + answer, "inv-2"),
        rootAgent,
      )

    // Assert
    assertEquals("root", result.name)
  }

  @Test
  fun runAsync_sealInALaterInvocation_leavesAnEarlierPausedTaskWaiting() = runBlocking {
    for (sealedInvocation in listOf("inv-1", "inv-2")) {
      // Arrange: a task paused in inv-1; a seal in the same scope closes only its own invocation.
      val runner = TestRunner(echoAgent())
      val question =
        Event(
          author = "task_agent",
          invocationId = "inv-1",
          isolationScope = "shared",
          content = modelMessage("Which one?"),
        )
      val seal =
        Event(
          author = "task_agent",
          invocationId = sealedInvocation,
          isolationScope = "shared",
          errorCode = INVOCATION_ABORTED,
        )
      val key = SessionKey("InMemoryRunner", "user", "session")
      val session = runner.sessionService.createSession(key)
      for (event in listOf(question, seal)) {
        val unused = runner.sessionService.appendEvent(session, event)
      }

      // Act
      val unused =
        runner.runAsync("user", "session", newMessage = userMessage("the first")).toList()

      // Assert
      val userEvent =
        checkNotNull(runner.sessionService.getSession(key)).events.single { it.author == Role.USER }
      val expected = if (sealedInvocation == "inv-2") "shared" else null
      assertEquals(expected, userEvent.isolationScope, "sealed=$sealedInvocation")
    }
  }

  @Test
  fun runAsync_taskCompactedThenCanceled_nextMessageReachesTheCoordinator() = runBlocking {
    // Arrange: token compaction runs inside the task, under an invocation id of its own.
    val summarizer =
      object : EventSummarizer {
        override suspend fun summarizeEvents(events: List<Event>): Event =
          Event(
            invocationId = "summary_run",
            author = Role.USER,
            actions =
              EventActions(
                compaction =
                  EventCompaction(
                    startTimestamp = events.first().timestamp,
                    endTimestamp = events.last().timestamp,
                    compactedContent = modelMessage("summary"),
                  )
              ),
          )
      }
    val tokens = UsageMetadata(promptTokenCount = 100)
    val worker =
      LlmAgent(
        name = "task_worker",
        model =
          DummyModel.createSequential(
            "w",
            listOf(
              modelFunctionCallResponse("fast").copy(usageMetadata = tokens),
              modelFunctionCallResponse("fast").copy(usageMetadata = tokens),
              modelFunctionCallResponse("slow").copy(usageMetadata = tokens),
              LlmResponse(content = modelMessage("Worker resumed")),
            ),
          ),
        description = "Works.",
        tools = listOf(DummyTool("fast", onRun = { _, _ -> mapOf("ok" to true) }), slowTool()),
        mode = AgentMode.TASK,
      )
    val requests = mutableListOf<LlmRequest>()
    val responses =
      listOf(
        modelFunctionCallResponse("task_worker", mapOf("request" to "go")),
        LlmResponse(content = modelMessage("Coordinator reply")),
      )
    val coordinator =
      LlmAgent(
        name = "coordinator",
        model =
          DummyModel("c") { request ->
            flowOf(responses[requests.size]).also { requests += request }
          },
        subAgents = listOf(worker),
      )
    val runner =
      InMemoryRunner(
        App(
          appName = "app",
          rootNode = coordinator,
          eventsCompactionConfig =
            EventsCompactionConfig(
              tokenThreshold = 10,
              eventRetentionSize = 0,
              summarizer = summarizer,
            ),
        )
      )
    cancelRunAt(runner) { event ->
      event.author == "task_worker" && event.functionCalls().any { it.name == "slow" }
    }
    assertTrue(
      runner.storedEvents().any { it.isCompactionEvent() && it.isolationScope != null },
      "the task was not compacted",
    )

    // Act
    val events = runner.runAsync("user", "s", newMessage = userMessage("Follow up")).toList()

    // Assert: the message is outside the task's scope, and the coordinator answers it.
    val followUp =
      runner.storedEvents().single { it.author == Role.USER && it.contentText() == "Follow up" }
    assertNull(followUp.isolationScope)
    assertEquals(
      listOf("coordinator" to "Coordinator reply"),
      events.mapNotNull { event ->
        event.content?.parts?.firstOrNull()?.text?.let { event.author to it }
      },
    )
  }

  @Test
  @OptIn(ExperimentalAuthApi::class)
  fun runAsync_canceledAtACredentialRequest_sealsNothingAndSignInRunsTheTool() = runBlocking {
    // Arrange
    val ran = mutableListOf<String>()
    val config =
      AuthConfig(
        authScheme =
          AuthScheme.ApiKey(name = "X-Api-Key", location = AuthScheme.ApiKey.Location.HEADER),
        credentialKey = CredentialKey("shared"),
      )
    fun fetchTool(name: String) =
      object : FunctionTool(name = name, description = name) {
        override fun declaration(): FunctionDeclaration? = null

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
          if (context.getAuthResponse(config) == null) {
            context.requestCredential(config)
            return mapOf("status" to "pending")
          }
          ran += name
          return mapOf("result" to name)
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = toolAgent(fetchTool("fetch"), callNames = listOf("fetch")))
      )
    cancelRunAt(runner) { event ->
      event.functionCalls().any { it.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME }
    }
    val request =
      runner
        .storedEvents()
        .flatMap { it.functionCalls() }
        .single { it.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME }
    val signedIn = config.copy(exchangedAuthCredential = AuthCredential.ApiKey(Secret("secret")))

    // Act
    val unused =
      runner
        .runAsync(
          "user",
          "s",
          newMessage =
            userFunctionResponse(
              FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME,
              id = request.id,
              response = signedIn.toSignInResponse(),
            ),
        )
        .toList()

    // Assert
    assertTrue(runner.storedEvents().none { it.errorCode == INVOCATION_ABORTED })
    assertEquals(listOf("fetch"), ran)
  }

  @Test
  fun runAsync_modelCallTimesOut_sealsNothing() = runBlocking {
    // Arrange: the model's own call times out while nobody cancels the run.
    val model =
      DummyModel("m") { _ -> flow<LlmResponse> { withTimeout(1) { awaitCancellation() } } }
    val runner = InMemoryRunner(App(appName = "app", rootAgent = toolAgent(slowTool(), model)))

    // Act
    val error =
      runCatching { runner.runAsync("user", "s", newMessage = userMessage("go")).toList() }
        .exceptionOrNull()

    // Assert
    assertTrue(error is TimeoutCancellationException, "error=$error")
    assertTrue(runner.storedEvents().none { it.errorCode == INVOCATION_ABORTED })
  }

  @Test
  fun runAsync_sealFails_theCancelStillEndsTheRun() = runBlocking {
    // Arrange: a plugin fails on the seal.
    val plugin =
      object : Plugin {
        override val name = "failing_on_seal"

        override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
          check(event.errorCode != INVOCATION_ABORTED) { "seal failed" }
          return event
        }
      }
    val runner =
      InMemoryRunner(
        App(appName = "app", rootAgent = toolAgent(slowTool()), plugins = listOf(plugin))
      )

    // Act: cancelRunAt throws anything the canceled run ends with, other than the cancellation.
    cancelRunAt(runner) { it.functionCalls().isNotEmpty() }

    // Assert
    assertTrue(runner.storedEvents().none { it.errorCode == INVOCATION_ABORTED })
  }

  /** Counts afterRun calls, which throw [afterRunFailure] if set, and records onRunError errors. */
  private class AfterRunRecorder(private val afterRunFailure: Throwable? = null) : Plugin {
    override val name = "after_run_recorder"
    var afterRuns = 0
    val runErrors = mutableListOf<Throwable>()

    override suspend fun afterRun(invocationContext: InvocationContext) {
      afterRuns++
      if (afterRunFailure != null) throw afterRunFailure
    }

    override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
      runErrors += error
    }
  }

  /** Exposes the protected [runAgentWithPlugins] to tests. */
  private class ProtectedCallRunner(app: App) : InMemoryRunner(app) {
    fun runWithPlugins(context: InvocationContext) = runAgentWithPlugins(context)
  }

  /** An agent's own failure type, unlike anything a caller throws. */
  private class AgentError(message: String?, cause: Throwable) : RuntimeException(message, cause)

  /** An agent that emits "e0" and rethrows what the caller threw as [copy] makes it. */
  private fun copyingAgent(copy: (IllegalStateException) -> Throwable) =
    DummyAgent("emitter") { context ->
      try {
        emit(modelEvent("e0", invocationId = context.invocationId, author = "emitter"))
      } catch (e: IllegalStateException) {
        throw copy(e)
      }
    }

  /** An agent that emits "e0", "e1" and "e2". */
  private fun emitter() =
    DummyAgent("emitter") { context ->
      repeat(3) { i ->
        emit(modelEvent("e$i", invocationId = context.invocationId, author = "emitter"))
      }
    }

  private fun runnerWith(agent: BaseAgent, plugin: Plugin) =
    InMemoryRunner(App(appName = "app", rootAgent = agent, plugins = listOf(plugin)))
}

/** A runner whose root [agent] is passed as a node, so it runs on the node path with its modes. */
private fun nodeRunner(agent: LlmAgent) =
  InMemoryRunner(App(appName = "InMemoryRunner", rootNode = agent))

/** A [DummyAgent] that emits one model [Event] tagged with the current invocation id per turn. */
private fun echoAgent(name: String = "agent"): DummyAgent =
  DummyAgent(name = name) { context ->
    emit(
      Event(
        author = Role.MODEL,
        invocationId = context.invocationId,
        content = modelMessage("resp"),
      )
    )
  }

/** An [LlmAgent] named "agent" whose model streams the chunks "a" and "b", then the reply "ab". */
private fun streamingAgent(): LlmAgent =
  LlmAgent(
    name = "agent",
    model =
      DummyModel(
        "streaming-model",
        listOf(
          flowOf(
            LlmResponse(content = modelMessage("a"), partial = true),
            LlmResponse(content = modelMessage("b"), partial = true),
            LlmResponse(content = modelMessage("ab")),
          )
        ),
      ),
  )

/** Sends "hi" from [userId] in [sessionId] in streaming mode and returns the emitted events. */
private suspend fun InMemoryRunner.streamReply(userId: String, sessionId: String): List<Event> =
  runAsync(
      userId = userId,
      sessionId = sessionId,
      newMessage = userMessage("hi"),
      runConfig = RunConfig(streamingMode = StreamingMode.SSE),
    )
    .toList()

/**
 * An [EventSummarizer] that records every event list passed to [summarizeEvents] in [calls] and
 * returns the preconfigured [returning] event.
 */
private class RecordingSummarizer(private val returning: Event? = null) : EventSummarizer {
  val calls: MutableList<List<Event>> = mutableListOf()

  override suspend fun summarizeEvents(events: List<Event>): Event? {
    calls.add(events.toList())
    return returning
  }
}

/** Artifact service that rejects `fileData` parts, mirroring GCS/file-backed services. */
private class NoFileDataArtifactService(
  private val delegate: InMemoryArtifactService = InMemoryArtifactService()
) : ArtifactService by delegate {
  override suspend fun saveArtifact(sessionKey: SessionKey, filename: String, artifact: Part): Int {
    if (artifact.fileData != null) {
      throw UnsupportedOperationException("Saving artifact with fileData is not supported.")
    }
    return delegate.saveArtifact(sessionKey, filename, artifact)
  }
}

/**
 * Artifact service that records saves but returns `null` from versioned [loadArtifact] calls,
 * mirroring a backend where the in-delta version is no longer retrievable. Exercises the rewind
 * fallback path.
 */
private class MissingVersionedArtifactService(
  private val delegate: InMemoryArtifactService = InMemoryArtifactService()
) : ArtifactService by delegate {
  private val lastSaved = mutableMapOf<String, Part>()

  override suspend fun saveArtifact(sessionKey: SessionKey, filename: String, artifact: Part): Int {
    lastSaved[filename] = artifact
    return delegate.saveArtifact(sessionKey, filename, artifact)
  }

  override suspend fun loadArtifact(
    sessionKey: SessionKey,
    filename: String,
    version: Int?,
  ): Part? {
    if (version != null) return null
    return delegate.loadArtifact(sessionKey, filename, version)
  }

  fun lastSavedArtifact(filename: String): Part? = lastSaved[filename]
}

/** A context for [rootAgent] over a fresh session holding [events]. */
private suspend fun contextWith(
  runner: AbstractRunnerTest.TestRunner,
  rootAgent: BaseAgent,
  events: List<Event>,
  invocationId: String,
): InvocationContext {
  val key = SessionKey("InMemoryRunner", "user", "session")
  val session = runner.sessionService.createSession(key)
  for (event in events) {
    val unused = runner.sessionService.appendEvent(session, event)
  }
  return InvocationContext(
    session = runner.sessionService.getSession(key)!!,
    runConfig = null,
    agent = rootAgent,
    invocationId = invocationId,
    sessionService = runner.sessionService,
  )
}

private const val ABORTED = "Invocation was aborted by client."

/** A tool named `slow` that runs until it is canceled. */
private fun slowTool() = DummyTool("slow", onRun = { _, _ -> awaitCancellation() })

/** An agent named `tool_agent` whose model calls each of [callNames] in turn, then replies. */
private fun toolAgent(
  tool: BaseTool,
  model: Model? = null,
  callNames: List<String> = listOf("slow"),
  reply: LlmResponse = LlmResponse(content = modelMessage("done")),
) =
  LlmAgent(
    name = "tool_agent",
    model =
      model
        ?: DummyModel.createSequential(
          "m",
          callNames.map { modelFunctionCallResponse(it) } + reply,
        ),
    tools = listOf(tool),
  )

/** Sends "go" to session `s` of [runner] and cancels the run once an event matches [cancelAt]. */
private suspend fun cancelRunAt(
  runner: InMemoryRunner,
  runConfig: RunConfig? = null,
  cancelAt: (Event) -> Boolean,
) = coroutineScope {
  launch {
      runner.runAsync("user", "s", newMessage = userMessage("go"), runConfig = runConfig).collect {
        // yield() throws the cancellation out of emit while the caller's job is no longer active.
        if (cancelAt(it)) {
          cancel()
          yield()
        }
      }
    }
    .join()
}

/** The events stored in session `s` of app `app`. */
private suspend fun InMemoryRunner.storedEvents(): List<Event> =
  checkNotNull(sessionService.getSession(SessionKey("app", "user", "s"))).events
