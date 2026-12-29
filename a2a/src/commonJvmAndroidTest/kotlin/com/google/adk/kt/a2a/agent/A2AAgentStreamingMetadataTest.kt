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

import com.google.adk.kt.a2a.converters.MetadataKeys
import com.google.adk.kt.a2a.converters.RemoteIdKeys
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.userMessage
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.BiConsumer
import java.util.function.Consumer
import kotlin.test.assertIs
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.a2aproject.sdk.client.Client
import org.a2aproject.sdk.client.ClientEvent
import org.a2aproject.sdk.client.MessageEvent
import org.a2aproject.sdk.client.TaskEvent
import org.a2aproject.sdk.client.TaskUpdateEvent
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil
import org.a2aproject.sdk.spec.AgentCapabilities
import org.a2aproject.sdk.spec.AgentCard
import org.a2aproject.sdk.spec.Artifact
import org.a2aproject.sdk.spec.FilePart
import org.a2aproject.sdk.spec.FileWithBytes
import org.a2aproject.sdk.spec.Message
import org.a2aproject.sdk.spec.Part as A2APart
import org.a2aproject.sdk.spec.Task
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent
import org.a2aproject.sdk.spec.TaskState
import org.a2aproject.sdk.spec.TaskStatus
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent
import org.a2aproject.sdk.spec.TextPart
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@RunWith(JUnit4::class)
class A2AAgentStreamingMetadataTest {

  private lateinit var mockClient: Client
  private lateinit var agentCard: AgentCard
  private lateinit var invocationContext: InvocationContext

  @Before
  fun setUp() {
    mockClient = mock()
    agentCard =
      AgentCard.builder()
        .name("remote-agent")
        .description("Remote Agent")
        .url("http://example.com")
        .version("1.0.0")
        .defaultInputModes(listOf("text"))
        .defaultOutputModes(listOf("text"))
        .skills(listOf())
        .supportedInterfaces(listOf())
        .capabilities(AgentCapabilities.builder().streaming(true).build())
        .build()

    whenever(mockClient.cancelTask(any())).thenReturn(null)

    val session =
      Session(
        key = SessionKey(appName = "demo", userId = "user", id = "session-1"),
        events =
          mutableListOf(
            Event(invocationId = "invocation-0", author = "user", content = userMessage("hello"))
          ),
      )

    invocationContext =
      InvocationContext(
        agent = DummyAgent(),
        session = session,
        runConfig = RunConfig(streamingMode = StreamingMode.SSE),
      )
  }

  @Test
  fun streamingArtifactChunks_omitResponseOnPartialsAndKeepOnMergedAndCompleted() =
    runBlocking<Unit> {
      val agent = createAgent()
      mockImmediateStream { consumer ->
        consumer.accept(artifactChunk("Hello ", append = true, lastChunk = false), agentCard)
        consumer.accept(artifactChunk("world", append = true, lastChunk = false), agentCard)
        consumer.accept(artifactChunk("!", append = true, lastChunk = true), agentCard)
        consumer.accept(statusUpdate(TaskState.TASK_STATE_COMPLETED, text = null), agentCard)
      }

      val events = agent.runAsync(invocationContext).toList()

      assertThat(events).hasSize(5)
      val partials = events.filter { it.partial }
      assertThat(partials).hasSize(3)
      for (partial in partials) {
        val metadata = assertIs<Map<String, Any?>>(partial.customMetadata)
        assertThat(metadata).doesNotContainKey(BaseRemoteA2AAgent.RESPONSE)
        assertThat(metadata).doesNotContainKey(BaseRemoteA2AAgent.REQUEST)
        assertThat(metadata[RemoteIdKeys.TASK_ID]).isEqualTo("task-1")
        assertThat(metadata[RemoteIdKeys.CONTEXT_ID]).isEqualTo("context-1")
      }

      val merged = events[3]
      assertThat(merged.partial).isFalse()
      assertThat(merged.turnComplete).isFalse()
      assertThat(merged.content?.parts?.singleOrNull()?.text).isEqualTo("Hello world!")
      assertTaskResponse(merged, expectedId = "task-1", expectedState = "TASK_STATE_WORKING")

      val completed = events[4]
      assertThat(completed.partial).isFalse()
      assertThat(completed.turnComplete).isTrue()
      assertThat(completed.customMetadata).containsKey(BaseRemoteA2AAgent.REQUEST)
      assertTaskResponse(completed, expectedId = "task-1", expectedState = "TASK_STATE_COMPLETED")
    }

  @Test
  fun nonPartialEvents_preserveResponseMetadataAndErrorOnlyChunkContract() =
    runBlocking<Unit> {
      val agent = createAgent()
      mockImmediateStream { consumer ->
        consumer.accept(statusUpdate(TaskState.TASK_STATE_WORKING, text = "thinking"), agentCard)
        consumer.accept(errorOnlyChunk(errorCode = "SAFETY", lastChunk = false), agentCard)
        consumer.accept(errorOnlyChunk(errorCode = "RECITATION", lastChunk = true), agentCard)
        consumer.accept(statusUpdate(TaskState.TASK_STATE_INPUT_REQUIRED, text = "need"), agentCard)
      }

      val events = agent.runAsync(invocationContext).toList()

      assertThat(events).hasSize(4)

      val working = events[0]
      assertThat(working.partial).isFalse()
      assertTaskResponse(working, expectedId = "task-1", expectedState = "TASK_STATE_WORKING")

      val nonFinalError = events[1]
      assertThat(nonFinalError.partial).isTrue()
      assertThat(nonFinalError.errorCode).isEqualTo("SAFETY")
      assertThat(nonFinalError.customMetadata).doesNotContainKey(BaseRemoteA2AAgent.RESPONSE)

      val finalError = events[2]
      assertThat(finalError.partial).isFalse()
      assertThat(finalError.errorCode).isEqualTo("RECITATION")
      assertTaskResponse(finalError, expectedId = "task-1", expectedState = "TASK_STATE_WORKING")

      val inputRequired = events[3]
      assertThat(inputRequired.partial).isFalse()
      assertThat(inputRequired.turnComplete).isTrue()
      assertTaskResponse(
        inputRequired,
        expectedId = "task-1",
        expectedState = "TASK_STATE_INPUT_REQUIRED",
      )

      val taskEvent =
        TaskEvent(
          Task.builder()
            .id("task-2")
            .contextId("context-2")
            .status(TaskStatus(TaskState.TASK_STATE_COMPLETED, agentMessage("done"), null))
            .build()
        )
      mockImmediateStream { consumer -> consumer.accept(taskEvent, agentCard) }
      val taskResult = agent.runAsync(invocationContext).toList().single()
      assertThat(taskResult.partial).isFalse()
      assertTaskResponse(taskResult, expectedId = "task-2", expectedState = "TASK_STATE_COMPLETED")

      val messageEvent =
        MessageEvent(
          Message.builder()
            .messageId("msg-1")
            .role(Message.Role.ROLE_AGENT)
            .parts(listOf(TextPart("hi")))
            .build()
        )
      mockImmediateStream(endsStream = true) { consumer ->
        consumer.accept(messageEvent, agentCard)
      }
      val messageResult = agent.runAsync(invocationContext).toList().single()
      assertThat(messageResult.partial).isFalse()
      val messageResponse =
        assertIs<Map<*, *>>(messageResult.customMetadata?.get(BaseRemoteA2AAgent.RESPONSE))
      assertThat(messageResponse["messageId"]).isEqualTo("msg-1")
    }

  @Test
  fun forwardedReservedResponseKey_strippedOnPartialAndOverwrittenOnNonPartial() =
    runBlocking<Unit> {
      val agent = createAgent()
      val partialMetadata =
        mapOf(
          MetadataKeys.CUSTOM to
            mapOf(BaseRemoteA2AAgent.RESPONSE to mapOf("forged" to true), "custom_key" to "keep")
        )
      val statusMetadata =
        mapOf(
          MetadataKeys.CUSTOM to
            mapOf(
              BaseRemoteA2AAgent.RESPONSE to mapOf("forged" to "status"),
              "custom_key" to "keep-status",
            )
        )
      val completedMetadata =
        mapOf(
          MetadataKeys.CUSTOM to
            mapOf(
              BaseRemoteA2AAgent.RESPONSE to mapOf("forged" to "terminal"),
              "custom_key" to "keep-terminal",
            )
        )

      mockImmediateStream { consumer ->
        consumer.accept(
          artifactChunk(
            "part",
            append = true,
            lastChunk = false,
            artifactMetadata = partialMetadata,
          ),
          agentCard,
        )
        consumer.accept(
          statusUpdate(
            TaskState.TASK_STATE_WORKING,
            text = "working",
            updateMetadata = statusMetadata,
          ),
          agentCard,
        )
        consumer.accept(
          statusUpdate(
            TaskState.TASK_STATE_COMPLETED,
            text = "done",
            updateMetadata = completedMetadata,
          ),
          agentCard,
        )
      }

      val events = agent.runAsync(invocationContext).toList()
      assertThat(events).hasSize(4)

      val partial = events[0]
      assertThat(partial.partial).isTrue()
      assertThat(partial.customMetadata).doesNotContainKey(BaseRemoteA2AAgent.RESPONSE)
      assertThat(partial.customMetadata?.get("custom_key")).isEqualTo("keep")

      val merged = events[1]
      assertThat(merged.partial).isFalse()
      assertTaskResponse(merged, expectedId = "task-1", expectedState = "TASK_STATE_WORKING")
      assertThat(assertIs<Map<*, *>>(merged.customMetadata?.get(BaseRemoteA2AAgent.RESPONSE)))
        .doesNotContainKey("forged")
      assertThat(merged.customMetadata?.get("custom_key")).isEqualTo("keep")

      val working = events[2]
      assertThat(working.partial).isFalse()
      assertTaskResponse(working, expectedId = "task-1", expectedState = "TASK_STATE_WORKING")
      assertThat(assertIs<Map<*, *>>(working.customMetadata?.get(BaseRemoteA2AAgent.RESPONSE)))
        .doesNotContainKey("forged")
      assertThat(working.customMetadata?.get("custom_key")).isEqualTo("keep-status")

      val completed = events[3]
      assertThat(completed.partial).isFalse()
      assertTaskResponse(completed, expectedId = "task-1", expectedState = "TASK_STATE_COMPLETED")
      assertThat(assertIs<Map<*, *>>(completed.customMetadata?.get(BaseRemoteA2AAgent.RESPONSE)))
        .doesNotContainKey("forged")
      assertThat(completed.customMetadata?.get("custom_key")).isEqualTo("keep-terminal")
    }

  @Test
  fun streamingSerialization_skipsPartialOnlyTasksAndScalesConstantly() =
    runBlocking<Unit> {
      // Calibrate the counting map against one direct JsonUtil.toJson call.
      val calibrationProbe = CountingMetadataMap()
      val calibrationTask =
        Task.builder()
          .id("calibration")
          .contextId("context-cal")
          .status(TaskStatus(TaskState.TASK_STATE_WORKING))
          .metadata(mapOf("probe" to calibrationProbe))
          .build()
      assertThat(calibrationProbe.entryReads).isEqualTo(0)
      JsonUtil.toJson(calibrationTask)
      assertThat(calibrationProbe.entryReads).isAtLeast(1)

      // Share one list of parts across both runs so cumulative Tasks do not allocate quadratic
      // string copies in memory.
      val sharedParts = List(2_000) { TextPart("p".repeat(256)) }
      val smallRun = runScalingScenario(chunkCount = 500, sharedParts = sharedParts)
      val largeRun = runScalingScenario(chunkCount = 2_000, sharedParts = sharedParts)

      for (run in listOf(smallRun, largeRun)) {
        assertThat(run.partialProbes.map { it.entryReads }).containsExactlyElementsIn(
          List(run.chunkCount - 1) { 0 }
        )
        assertThat(run.flushProbe.entryReads).isAtLeast(1)
        assertThat(run.terminalProbe.entryReads).isAtLeast(1)
        assertThat(run.events).hasSize(run.chunkCount + 2)
        assertThat(run.events.count { it.partial }).isEqualTo(run.chunkCount)
        assertThat(run.events[run.chunkCount].partial).isFalse()
        assertThat(run.events[run.chunkCount].content?.parts?.singleOrNull()?.text)
          .isEqualTo("x".repeat(run.chunkCount))
        assertThat(run.events.last().turnComplete).isTrue()
      }

      assertThat(largeRun.probesRead).isEqualTo(smallRun.probesRead)
      assertThat(largeRun.totalEntryReads).isEqualTo(smallRun.totalEntryReads)
    }

  private suspend fun runScalingScenario(
    chunkCount: Int,
    sharedParts: List<TextPart>,
  ): ScalingResult {
    val partialProbes = List(chunkCount - 1) { CountingMetadataMap() }
    val flushProbe = CountingMetadataMap()
    val terminalProbe = CountingMetadataMap()
    val streamEvents = ArrayList<ClientEvent>(chunkCount + 1)

    for (k in 1 until chunkCount) {
      val probe = partialProbes[k - 1]
      streamEvents +=
        artifactChunk(
          text = "x",
          append = true,
          lastChunk = false,
          cumulativeParts = sharedParts.subList(0, k),
          taskMetadata = mapOf("probe" to probe),
        )
    }
    streamEvents +=
      artifactChunk(
        text = "x",
        append = true,
        lastChunk = true,
        cumulativeParts = sharedParts.subList(0, chunkCount),
        taskMetadata = mapOf("probe" to flushProbe),
      )
    streamEvents +=
      statusUpdate(
        state = TaskState.TASK_STATE_COMPLETED,
        text = null,
        taskMetadata = mapOf("probe" to terminalProbe),
      )

    val agent = createAgent()
    mockImmediateStream { consumer ->
      for (event in streamEvents) {
        consumer.accept(event, agentCard)
      }
    }

    val collected = agent.runAsync(invocationContext).toList()
    val allProbes = partialProbes + flushProbe + terminalProbe
    return ScalingResult(
      chunkCount = chunkCount,
      partialProbes = partialProbes,
      flushProbe = flushProbe,
      terminalProbe = terminalProbe,
      events = collected,
      probesRead = allProbes.count { it.entryReads > 0 },
      totalEntryReads = allProbes.sumOf { it.entryReads },
    )
  }

  private fun createAgent(): BaseRemoteA2AAgent =
    A2AAgentImpl(
      name = "remote-agent",
      clientProvider = { mockClient },
      agentCard = agentCard,
      transportSupportsStreaming = true,
    )

  private fun mockImmediateStream(
    endsStream: Boolean = false,
    producer: (BiConsumer<ClientEvent, AgentCard>) -> Unit,
  ) {
    doAnswer { invocation ->
        val consumer = invocation.getArgument<List<BiConsumer<ClientEvent, AgentCard>>>(1)[0]
        producer(consumer)
        if (endsStream) {
          invocation.getArgument<Consumer<Throwable?>>(2).accept(null)
        }
        null
      }
      .whenever(mockClient)
      .sendMessage(
        any<Message>(),
        any<List<BiConsumer<ClientEvent, AgentCard>>>(),
        any<Consumer<Throwable>>(),
        isNull(),
      )
  }

  private fun agentMessage(text: String): Message =
    Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(TextPart(text))).build()

  private fun artifactChunk(
    text: String,
    append: Boolean,
    lastChunk: Boolean,
    artifactMetadata: Map<String, Any> = emptyMap(),
    cumulativeParts: List<A2APart<*>> = listOf(TextPart(text)),
    taskMetadata: Map<String, Any> = emptyMap(),
  ): ClientEvent {
    val chunkArtifact =
      Artifact.builder()
        .artifactId("artifact-1")
        .parts(listOf(TextPart(text)))
        .metadata(artifactMetadata)
        .build()
    val taskArtifact =
      Artifact.builder().artifactId("artifact-1").parts(cumulativeParts).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .artifacts(listOf(taskArtifact))
        .metadata(taskMetadata)
        .build()
    val update =
      TaskArtifactUpdateEvent.builder()
        .taskId("task-1")
        .contextId("context-1")
        .artifact(chunkArtifact)
        .append(append)
        .lastChunk(lastChunk)
        .build()
    return TaskUpdateEvent(task, update)
  }

  private fun errorOnlyChunk(errorCode: String, lastChunk: Boolean): ClientEvent {
    val artifact =
      Artifact.builder()
        .artifactId("artifact-1")
        .parts(listOf(FilePart(FileWithBytes("text/plain", "bad.txt", "!!!"))))
        .metadata(mapOf(MetadataKeys.ERROR_CODE to errorCode))
        .build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .artifacts(listOf(artifact))
        .build()
    val update =
      TaskArtifactUpdateEvent.builder()
        .taskId("task-1")
        .contextId("context-1")
        .artifact(artifact)
        .append(true)
        .lastChunk(lastChunk)
        .build()
    return TaskUpdateEvent(task, update)
  }

  private fun statusUpdate(
    state: TaskState,
    text: String?,
    updateMetadata: Map<String, Any> = emptyMap(),
    taskMetadata: Map<String, Any> = emptyMap(),
  ): ClientEvent {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(state))
        .metadata(taskMetadata)
        .build()
    val update =
      TaskStatusUpdateEvent.builder()
        .taskId("task-1")
        .contextId("context-1")
        .status(TaskStatus(state, text?.let { agentMessage(it) }, null))
        .metadata(updateMetadata)
        .build()
    return TaskUpdateEvent(task, update)
  }

  private fun assertTaskResponse(event: Event, expectedId: String, expectedState: String) {
    val response = assertIs<Map<*, *>>(event.customMetadata?.get(BaseRemoteA2AAgent.RESPONSE))
    assertThat(response["id"]).isEqualTo(expectedId)
    assertThat(assertIs<Map<*, *>>(response["status"])["state"]).isEqualTo(expectedState)
  }

  private data class ScalingResult(
    val chunkCount: Int,
    val partialProbes: List<CountingMetadataMap>,
    val flushProbe: CountingMetadataMap,
    val terminalProbe: CountingMetadataMap,
    val events: List<Event>,
    val probesRead: Int,
    val totalEntryReads: Int,
  )

  private class CountingMetadataMap : AbstractMap<String, Any>() {
    private val delegate: Map<String, Any> = mapOf("marker" to "value")
    private val reads = AtomicInteger(0)

    val entryReads: Int
      get() = reads.get()

    override val entries: Set<Map.Entry<String, Any>>
      get() {
        reads.incrementAndGet()
        return delegate.entries
      }
  }
}
