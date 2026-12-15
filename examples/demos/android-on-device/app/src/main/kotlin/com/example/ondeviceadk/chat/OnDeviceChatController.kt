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

package com.example.ondeviceadk.chat

import android.content.Context
import android.os.SystemClock
import com.example.ondeviceadk.tools.OnDeviceTools
import com.example.ondeviceadk.tools.generatedTools
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.events.Event
import com.google.adk.kt.mlkit.GenaiPrompt
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.generationConfig
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Owns the on-device Gemini Nano model lifecycle, ADK [LlmAgent] + [InMemoryRunner], and reactive
 * UI/debug state for the chat screen.
 */
class OnDeviceChatController(private val appContext: Context) {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val sessionService = InMemorySessionService()
  private val deviceTools = OnDeviceTools(appContext)
  private val idCounter = AtomicLong(0L)

  private var generativeModel: GenerativeModel? = null
  private var runner: InMemoryRunner? = null
  private var sessionIndex = 1

  private val _uiState = MutableStateFlow(ChatUiState())
  val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

  fun start() {
    if (generativeModel != null || _uiState.value.diagnostics.readiness == ModelReadiness.READY) {
      return
    }
    scope.launch { initializeAgent() }
  }

  fun setStreamingEnabled(enabled: Boolean) {
    _uiState.update { it.copy(streamingEnabled = enabled) }
  }

  fun setDebugEnabled(enabled: Boolean) {
    _uiState.update { it.copy(debugEnabled = enabled) }
  }

  fun startNewSession() {
    if (_uiState.value.isGenerating) return
    sessionIndex += 1
    val nextSessionId = "session-$sessionIndex"
    _uiState.update { state ->
      state.copy(
        items = emptyList(),
        diagnostics =
          state.diagnostics.copy(
            sessionId = nextSessionId,
            turnCount = 0,
            totalToolCalls = 0,
          ),
      )
    }
  }

  fun clearSavedNotes() {
    deviceTools.noteStore.clear()
    appendSystemNotice("Cleared all locally saved notes.", isError = false)
  }

  fun sendMessage(rawText: String) {
    val text = rawText.trim()
    if (text.isEmpty()) return
    val activeRunner = runner ?: return
    val currentState = _uiState.value
    if (!currentState.inputEnabled) return

    val useStreaming = currentState.streamingEnabled
    val sessionId = currentState.diagnostics.sessionId

    _uiState.update { state ->
      state.copy(
        items = state.items + ChatItem.UserMessage(id = nextId("user"), text = text),
        isGenerating = true,
        liveStatus = "Running on-device inference…",
        diagnostics = state.diagnostics.copy(turnCount = state.diagnostics.turnCount + 1),
      )
    }

    scope.launch { executeTurn(activeRunner, sessionId, text, useStreaming) }
  }

  fun close() {
    scope.coroutineContext.job.invokeOnCompletion {
      runCatching { runner?.close() }
      runCatching { generativeModel?.close() }
    }
    scope.cancel()
  }

  private suspend fun initializeAgent() {
    val startMs = SystemClock.elapsedRealtime()
    updateStatus("Checking on-device Gemini Nano…")

    try {
      val resolved = resolveGenerativeModel()
      generativeModel = resolved.model

      val generatedTools = deviceTools.generatedTools()
      val activeTools = if (resolved.functionCallingEnabled) generatedTools else emptyList()
      val toolInfos =
        activeTools.map { tool ->
          val decl = tool.declaration()
          RegisteredToolInfo(
            name = decl?.name ?: tool.name,
            description = decl?.description ?: tool.description,
            parameters = decl?.parameters?.properties?.keys?.toList().orEmpty(),
          )
        }

      val agent =
        LlmAgent(
          name = AGENT_NAME,
          model = GenaiPrompt.create(resolved.model, name = resolved.baseModelName),
          instruction =
            Instruction(
              if (resolved.functionCallingEnabled) SYSTEM_INSTRUCTION_WITH_TOOLS
              else SYSTEM_INSTRUCTION_NO_TOOLS
            ),
          tools = activeTools,
        )

      runner = InMemoryRunner(agent = agent, appName = APP_NAME, sessionService = sessionService)

      val warmupMs = SystemClock.elapsedRealtime() - startMs
      _uiState.update { state ->
        state.copy(
          diagnostics =
            state.diagnostics.copy(
              readiness = ModelReadiness.READY,
              statusMessage =
                if (resolved.functionCallingEnabled) {
                  "On-device ready • ${resolved.baseModelName} (${resolved.releaseStage})"
                } else {
                  "On-device ready (no tool calling on ${resolved.baseModelName})"
                },
              baseModelName = resolved.baseModelName,
              releaseStage = resolved.releaseStage,
              preference = resolved.preference,
              availableFeatures = resolved.availableFeatures,
              functionCallingEnabled = resolved.functionCallingEnabled,
              registeredTools = toolInfos,
              warmupDurationMs = warmupMs,
              probeLog = resolved.probeLog,
            )
        )
      }

      if (!resolved.functionCallingEnabled) {
        appendSystemNotice(
          "Gemini Nano is ready, but this device's AICore model does not advertise " +
            "FUNCTION_CALLING. Chat works offline without tools; open Debug to inspect probed configs.",
          isError = false,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val msg = e.message ?: e::class.simpleName ?: "Unknown error"
      _uiState.update { state ->
        state.copy(
          diagnostics =
            state.diagnostics.copy(
              readiness = ModelReadiness.UNAVAILABLE,
              statusMessage = "On-device model unavailable",
              probeLog = state.diagnostics.probeLog + "Fatal: $msg",
            )
        )
      }
      appendSystemNotice("On-device Gemini Nano unavailable: $msg", isError = true)
    }
  }

  private data class ResolvedModel(
    val model: GenerativeModel,
    val baseModelName: String,
    val releaseStage: String,
    val preference: String,
    val availableFeatures: List<String>,
    val functionCallingEnabled: Boolean,
    val probeLog: List<String>,
  )

  /**
   * Probes ML Kit model configurations in order of preference (STABLE before PREVIEW, FULL before
   * FAST) to locate an on-device Gemini Nano build that supports [Feature.FUNCTION_CALLING]. Falls
   * back to the default model if no candidate advertises function calling.
   */
  @OptIn(ExperimentalGenAiApi::class)
  private suspend fun resolveGenerativeModel(): ResolvedModel {
    val probeLog = mutableListOf<String>()

    for (candidate in CANDIDATE_CONFIGS) {
      val config = generationConfig {
        modelConfig =
          ModelConfig.builder()
            .apply {
              releaseStage = candidate.releaseStage
              preference = candidate.preference
            }
            .build()
      }

      var probe: GenerativeModel? = null
      try {
        updateStatus("Probing ${candidate.label}…")
        probe = Generation.getClient(config)
        val status = probe.checkStatus()
        if (status == FeatureStatus.UNAVAILABLE || status == FeatureStatus.DOWNLOADING) {
          val label = if (status == FeatureStatus.UNAVAILABLE) "UNAVAILABLE" else "DOWNLOADING"
          probeLog.add("${candidate.label}: $label")
          runCatching { probe.close() }
          continue
        }
        if (status == FeatureStatus.DOWNLOADABLE) {
          ensureModelReady(probe)
        }
        val baseName = runCatchingNonCancellation("gemini-nano") { probe.getBaseModelName() }
        val features = runCatchingNonCancellation(emptyList()) { probe.getAvailableFeatures() }
        val featureNames = features.map { it.toString() }.sorted()
        val hasFunctionCalling = Feature.FUNCTION_CALLING in features

        probeLog.add(
          "${candidate.label}: model=$baseName, fc=$hasFunctionCalling, features=$featureNames"
        )

        if (!hasFunctionCalling) {
          runCatching { probe.close() }
          continue
        }

        updateStatus("Warming up $baseName (${candidate.label})…")
        probe.warmup()
        return ResolvedModel(
          model = probe,
          baseModelName = baseName,
          releaseStage = candidate.stageName,
          preference = candidate.prefName,
          availableFeatures = featureNames,
          functionCallingEnabled = true,
          probeLog = probeLog,
        )
      } catch (e: CancellationException) {
        runCatching { probe?.close() }
        throw e
      } catch (e: Exception) {
        probeLog.add("${candidate.label}: failed (${e.message ?: e::class.simpleName})")
        runCatching { probe?.close() }
      }
    }

    // Fallback: use the default stable client even if function calling wasn't advertised.
    updateStatus("Falling back to default Gemini Nano…")
    val defaultModel = Generation.getClient()
    return try {
      ensureModelReady(defaultModel)
      defaultModel.warmup()
      val baseName = runCatchingNonCancellation("gemini-nano") { defaultModel.getBaseModelName() }
      val features = runCatchingNonCancellation(emptyList()) { defaultModel.getAvailableFeatures() }
      val featureNames = features.map { it.toString() }.sorted()
      val hasFunctionCalling = Feature.FUNCTION_CALLING in features
      probeLog.add("DEFAULT: model=$baseName, fc=$hasFunctionCalling, features=$featureNames")

      ResolvedModel(
        model = defaultModel,
        baseModelName = baseName,
        releaseStage = "DEFAULT",
        preference = "DEFAULT",
        availableFeatures = featureNames,
        functionCallingEnabled = hasFunctionCalling,
        probeLog = probeLog,
      )
    } catch (e: Exception) {
      runCatching { defaultModel.close() }
      throw e
    }
  }

  private suspend fun executeTurn(
    activeRunner: InMemoryRunner,
    sessionId: String,
    text: String,
    useStreaming: Boolean,
  ) {
    val turnStartMs = SystemClock.elapsedRealtime()
    var firstTokenMs: Long? = null
    var streamChunkCount = 0
    var llmEventCount = 0
    var toolCallsInTurn = 0
    var lastFinishReason: String? = null
    var lastInvocationId: String? = null
    val thoughtsBuilder = StringBuilder()
    val recordedEvents = mutableListOf<VerboseEventRecord>()

    // Track timing of pending tool calls by callId (or fallback queue by tool name).
    val toolStartTimes = mutableMapOf<String, Long>()
    val pendingTraceItemIds = mutableListOf<Pair<String?, String>>() // (callId or name, itemId)

    var activeStreamingBubbleId: String? = null
    val partialReply = StringBuilder()
    var lastFinalBubbleId: String? = null

    try {
      val events =
        activeRunner.runAsync(
          userId = USER_ID,
          sessionId = sessionId,
          newMessage = Content(role = Role.USER, parts = listOf(Part(text = text))),
          runConfig =
            RunConfig(
              streamingMode = if (useStreaming) StreamingMode.SSE else StreamingMode.NONE,
              maxLlmCalls = MAX_LLM_CALLS,
            ),
        )

      events.collect { event ->
        val nowMs = SystemClock.elapsedRealtime()
        val elapsedMs = nowMs - turnStartMs
        if (event.invocationId != null) lastInvocationId = event.invocationId
        if (event.finishReason != null) lastFinishReason = event.finishReason.toString()

        if (!event.partial) {
          recordedEvents.add(event.toVerboseRecord(elapsedMs))
        }

        // Capture any model thought parts for debug visibility.
        val thoughtText = event.foldThoughtParts()
        if (thoughtText.isNotEmpty() && !event.partial) {
          if (thoughtsBuilder.isNotEmpty()) thoughtsBuilder.append("\n")
          thoughtsBuilder.append(thoughtText)
        }

        // 1. Handle tool responses (may be emitted under user or agent author depending on ADK flow).
        if (!event.partial) {
          val responses = event.functionResponses()
          if (responses.isNotEmpty()) {
            for (response in responses) {
              val matchIndex =
                pendingTraceItemIds.indexOfFirst { (key, _) ->
                  (response.id != null && key == response.id) || key == response.name
                }
              val itemId =
                if (matchIndex >= 0) pendingTraceItemIds.removeAt(matchIndex).second else null
              val startedAt =
                response.id?.let { toolStartTimes.remove(it) }
                  ?: toolStartTimes.remove(response.name)
              val durationMs = startedAt?.let { nowMs - it }
              val responseJson = formatMapAsPrettyJson(response.response)
              val isError = isToolErrorResponse(response.response)

              if (itemId != null) {
                updateToolTrace(itemId) { trace ->
                  trace.copy(
                    responseJson = responseJson,
                    durationMs = durationMs,
                    isError = isError,
                    responseEventId = event.id,
                  )
                }
              }
            }
            setLiveStatus("Synthesizing response…")
          }
        }

        if (event.author != AGENT_NAME) return@collect

        // 2. Handle model text (streaming or non-streaming).
        val visibleText = event.foldVisibleTextParts()
        if (useStreaming) {
          if (event.partial) {
            if (visibleText.isNotEmpty()) {
              streamChunkCount += 1
              if (firstTokenMs == null) firstTokenMs = elapsedMs
              partialReply.append(visibleText)
              activeStreamingBubbleId =
                upsertAgentBubble(
                  existingId = activeStreamingBubbleId,
                  text = partialReply.toString(),
                  isStreaming = true,
                )
            }
          } else {
            llmEventCount += 1
            val finalText = visibleText.ifBlank { partialReply.toString() }.trim()
            if (finalText.isNotEmpty()) {
              if (firstTokenMs == null) firstTokenMs = elapsedMs
              lastFinalBubbleId =
                upsertAgentBubble(
                  existingId = activeStreamingBubbleId,
                  text = finalText,
                  isStreaming = false,
                )
            } else {
              activeStreamingBubbleId?.let(::removeItem)
            }
            partialReply.setLength(0)
            activeStreamingBubbleId = null
          }
        } else if (!event.partial) {
          llmEventCount += 1
          val finalText = visibleText.trim()
          if (finalText.isNotEmpty()) {
            if (firstTokenMs == null) firstTokenMs = elapsedMs
            lastFinalBubbleId =
              upsertAgentBubble(existingId = null, text = finalText, isStreaming = false)
          }
        }

        // 3. Handle tool calls and model errors on final events.
        if (!event.partial) {
          event.errorMessage?.let { err ->
            appendSystemNotice("Model error: $err", isError = true)
          }

          val calls = event.functionCalls()
          if (calls.isNotEmpty()) {
            for (call in calls) {
              toolCallsInTurn += 1
              val traceId = nextId("tool")
              val trace =
                ToolCallTrace(
                  id = traceId,
                  toolName = call.name,
                  callId = call.id,
                  argumentsJson = formatMapAsPrettyJson(call.args),
                  callEventId = event.id,
                )
              toolStartTimes[call.id ?: call.name] = nowMs
              pendingTraceItemIds.add((call.id ?: call.name) to traceId)
              _uiState.update { state ->
                state.copy(
                  items = state.items + ChatItem.ToolTraceItem(id = traceId, trace = trace),
                  liveStatus = "Calling ${call.name}…",
                  diagnostics =
                    state.diagnostics.copy(
                      totalToolCalls = state.diagnostics.totalToolCalls + 1
                    ),
                )
              }
            }
          }
        }
      }

      // Attach turn metrics to the final agent message for inline debug inspection.
      val totalDurationMs = SystemClock.elapsedRealtime() - turnStartMs
      val metrics =
        TurnMetrics(
          totalDurationMs = totalDurationMs,
          firstTokenMs = firstTokenMs,
          streamingEnabled = useStreaming,
          streamChunkCount = streamChunkCount,
          llmEventCount = llmEventCount,
          toolCallCount = toolCallsInTurn,
          finishReason = lastFinishReason,
          invocationId = lastInvocationId,
          thoughts = thoughtsBuilder.toString().takeIf { it.isNotBlank() },
          events = recordedEvents.toList(),
        )
      lastFinalBubbleId?.let { bubbleId -> attachMetrics(bubbleId, metrics) }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      appendSystemNotice("Error: ${e.message ?: e::class.simpleName}", isError = true)
    } finally {
      _uiState.update { it.copy(isGenerating = false, liveStatus = null) }
    }
  }

  private fun upsertAgentBubble(existingId: String?, text: String, isStreaming: Boolean): String {
    if (existingId == null) {
      val id = nextId("agent")
      _uiState.update { state ->
        state.copy(
          items =
            state.items +
              ChatItem.AgentMessage(
                id = id,
                text = text,
                agentName = AGENT_NAME,
                isStreaming = isStreaming,
              )
        )
      }
      return id
    }
    _uiState.update { state ->
      state.copy(
        items =
          state.items.map { item ->
            if (item.id == existingId && item is ChatItem.AgentMessage) {
              item.copy(text = text, isStreaming = isStreaming)
            } else {
              item
            }
          }
      )
    }
    return existingId
  }

  private fun attachMetrics(bubbleId: String, metrics: TurnMetrics) {
    _uiState.update { state ->
      state.copy(
        items =
          state.items.map { item ->
            if (item.id == bubbleId && item is ChatItem.AgentMessage) {
              item.copy(isStreaming = false, metrics = metrics)
            } else {
              item
            }
          }
      )
    }
  }

  private fun updateToolTrace(traceItemId: String, transform: (ToolCallTrace) -> ToolCallTrace) {
    _uiState.update { state ->
      state.copy(
        items =
          state.items.map { item ->
            if (item.id == traceItemId && item is ChatItem.ToolTraceItem) {
              item.copy(trace = transform(item.trace))
            } else {
              item
            }
          }
      )
    }
  }

  private fun removeItem(itemId: String) {
    _uiState.update { state -> state.copy(items = state.items.filterNot { it.id == itemId }) }
  }

  private fun appendSystemNotice(text: String, isError: Boolean) {
    _uiState.update { state ->
      state.copy(
        items = state.items + ChatItem.SystemNotice(id = nextId("sys"), text = text, isError = isError)
      )
    }
  }

  private suspend fun ensureModelReady(model: GenerativeModel) {
    when (model.checkStatus()) {
      FeatureStatus.UNAVAILABLE ->
        throw IllegalStateException(
          "Gemini Nano is not supported on this device or AICore configuration is not ready."
        )
      FeatureStatus.DOWNLOADABLE -> {
        updateStatus("Downloading Gemini Nano on-device model…")
        model.download().collect { status ->
          when (status) {
            is DownloadStatus.DownloadStarted -> updateStatus("Downloading Gemini Nano…")
            is DownloadStatus.DownloadProgress -> {
              val mb = status.totalBytesDownloaded / (1024 * 1024)
              updateStatus("Downloading Gemini Nano… ($mb MB)")
            }
            DownloadStatus.DownloadCompleted ->
              updateStatus("Gemini Nano download complete. Warming up…")
            is DownloadStatus.DownloadFailed ->
              throw IllegalStateException(
                "Gemini Nano download failed: ${status.e.message}",
                status.e,
              )
          }
        }
      }
      FeatureStatus.DOWNLOADING ->
        throw IllegalStateException("Gemini Nano is already downloading in the background.")
      FeatureStatus.AVAILABLE -> updateStatus("Warming up Gemini Nano…")
    }
  }

  private suspend fun <T> runCatchingNonCancellation(default: T, block: suspend () -> T): T =
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      default
    }

  private fun updateStatus(message: String) {
    _uiState.update { state ->
      state.copy(diagnostics = state.diagnostics.copy(statusMessage = message))
    }
  }

  private fun setLiveStatus(status: String) {
    _uiState.update { it.copy(liveStatus = status) }
  }

  private fun nextId(prefix: String): String = "$prefix-${idCounter.incrementAndGet()}"

  private data class ModelCandidate(
    val label: String,
    val stageName: String,
    val prefName: String,
    val releaseStage: Int,
    val preference: Int,
  )

  private companion object {
    const val APP_NAME = "OnDeviceAdkDemo"
    const val USER_ID = "local-user"
    const val AGENT_NAME = "On-device Assistant"
    const val MAX_LLM_CALLS = 8

    @OptIn(ExperimentalGenAiApi::class)
    val CANDIDATE_CONFIGS =
      listOf(
        ModelCandidate("STABLE/FULL", "STABLE", "FULL", ModelReleaseStage.STABLE, ModelPreference.FULL),
        ModelCandidate("STABLE/FAST", "STABLE", "FAST", ModelReleaseStage.STABLE, ModelPreference.FAST),
        ModelCandidate("PREVIEW/FULL", "PREVIEW", "FULL", ModelReleaseStage.PREVIEW, ModelPreference.FULL),
        ModelCandidate("PREVIEW/FAST", "PREVIEW", "FAST", ModelReleaseStage.PREVIEW, ModelPreference.FAST),
      )

    const val SYSTEM_INSTRUCTION_WITH_TOOLS =
      "Your name is On-device Assistant. You are a concise, helpful assistant running locally on " +
        "this Android phone. " +
        "Always use your tools for live device facts instead of guessing: " +
        "call get_battery_status for battery/charging questions, " +
        "get_device_info for phone model/manufacturer/Android version, " +
        "get_current_time for current date or time, " +
        "get_storage_info for free or total storage, " +
        "save_note to store a note on device, and list_notes to read saved notes. " +
        "After a tool returns, answer clearly using the exact values returned."

    const val SYSTEM_INSTRUCTION_NO_TOOLS =
      "Your name is On-device Assistant. You are a concise, helpful assistant running locally on " +
        "this Android phone."
  }
}

private fun Event.foldVisibleTextParts(): String =
  content?.parts.orEmpty().filter { it.thought != true }.mapNotNull { it.text }.joinToString("")

private fun Event.foldThoughtParts(): String =
  content?.parts.orEmpty().filter { it.thought == true }.mapNotNull { it.text }.joinToString("")

private fun Event.toVerboseRecord(elapsedMs: Long): VerboseEventRecord {
  val parts = content?.parts.orEmpty()
  val summary =
    parts
      .map { part ->
        when {
          part.functionCall != null -> "call:${part.functionCall!!.name}"
          part.functionResponse != null -> "resp:${part.functionResponse!!.name}"
          part.thought == true -> "thought(${part.text?.length ?: 0}c)"
          part.text != null -> "text(${part.text!!.length}c)"
          else -> "other"
        }
      }
      .ifEmpty { listOf("empty") }
      .joinToString(", ")

  return VerboseEventRecord(
    eventId = id,
    invocationId = invocationId,
    author = author.ifEmpty { "unknown" },
    partial = partial,
    isFinalResponse = isFinalResponse,
    finishReason = finishReason?.toString(),
    errorCode = errorCode,
    errorMessage = errorMessage,
    partsSummary = summary,
    timestampMs = timestamp,
    elapsedSinceTurnStartMs = elapsedMs,
  )
}

internal fun isToolErrorResponse(response: Map<String, Any?>): Boolean =
  response.containsKey(FunctionTool.ERROR_KEY) ||
    (response[BaseTool.RESULT_KEY] as? Map<*, *>)?.containsKey(FunctionTool.ERROR_KEY) == true
