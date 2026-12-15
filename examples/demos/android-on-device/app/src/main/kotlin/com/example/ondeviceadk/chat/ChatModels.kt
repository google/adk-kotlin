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

enum class ModelReadiness {
  INITIALIZING,
  READY,
  UNAVAILABLE,
}

data class RegisteredToolInfo(
  val name: String,
  val description: String,
  val parameters: List<String>,
)

data class ModelDiagnostics(
  val readiness: ModelReadiness = ModelReadiness.INITIALIZING,
  val statusMessage: String = "Preparing on-device Gemini Nano…",
  val baseModelName: String = "—",
  val releaseStage: String = "—",
  val preference: String = "—",
  val availableFeatures: List<String> = emptyList(),
  val functionCallingEnabled: Boolean = false,
  val registeredTools: List<RegisteredToolInfo> = emptyList(),
  val warmupDurationMs: Long? = null,
  val probeLog: List<String> = emptyList(),
  val sessionId: String = "session-1",
  val turnCount: Int = 0,
  val totalToolCalls: Int = 0,
)

data class ToolCallTrace(
  val id: String,
  val toolName: String,
  val callId: String?,
  val argumentsJson: String,
  val responseJson: String? = null,
  val durationMs: Long? = null,
  val isError: Boolean = false,
  val callEventId: String? = null,
  val responseEventId: String? = null,
  val timestampMs: Long = System.currentTimeMillis(),
)

data class VerboseEventRecord(
  val eventId: String,
  val invocationId: String?,
  val author: String,
  val partial: Boolean,
  val isFinalResponse: Boolean,
  val finishReason: String?,
  val errorCode: String?,
  val errorMessage: String?,
  val partsSummary: String,
  val timestampMs: Long,
  val elapsedSinceTurnStartMs: Long,
)

data class TurnMetrics(
  val totalDurationMs: Long,
  val firstTokenMs: Long?,
  val streamingEnabled: Boolean,
  val streamChunkCount: Int,
  val llmEventCount: Int,
  val toolCallCount: Int,
  val finishReason: String?,
  val invocationId: String?,
  val thoughts: String?,
  val events: List<VerboseEventRecord>,
)

sealed interface ChatItem {
  val id: String
  val timestampMs: Long

  data class UserMessage(
    override val id: String,
    val text: String,
    override val timestampMs: Long = System.currentTimeMillis(),
  ) : ChatItem

  data class ToolTraceItem(
    override val id: String,
    val trace: ToolCallTrace,
    override val timestampMs: Long = trace.timestampMs,
  ) : ChatItem

  data class AgentMessage(
    override val id: String,
    val text: String,
    val agentName: String,
    val isStreaming: Boolean = false,
    val metrics: TurnMetrics? = null,
    override val timestampMs: Long = System.currentTimeMillis(),
  ) : ChatItem

  data class SystemNotice(
    override val id: String,
    val text: String,
    val isError: Boolean = false,
    override val timestampMs: Long = System.currentTimeMillis(),
  ) : ChatItem
}

data class ChatUiState(
  val items: List<ChatItem> = emptyList(),
  val diagnostics: ModelDiagnostics = ModelDiagnostics(),
  val isGenerating: Boolean = false,
  val liveStatus: String? = null,
  val streamingEnabled: Boolean = true,
  val debugEnabled: Boolean = false,
) {
  val inputEnabled: Boolean
    get() = diagnostics.readiness == ModelReadiness.READY && !isGenerating
}
