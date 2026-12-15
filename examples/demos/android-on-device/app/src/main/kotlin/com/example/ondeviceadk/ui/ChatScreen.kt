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

package com.example.ondeviceadk.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ondeviceadk.chat.ChatItem
import com.example.ondeviceadk.chat.ChatUiState
import com.example.ondeviceadk.chat.ModelDiagnostics
import com.example.ondeviceadk.chat.ModelReadiness

private val DEMO_PROMPTS =
  listOf(
    "What's my battery level and charging status?",
    "What phone model and Android version is this?",
    "What time is it and how much storage is free?",
    "Save a note titled Demo with 'On-device ADK works offline'",
    "List all my saved notes",
  )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
  state: ChatUiState,
  onSend: (String) -> Unit,
  onStreamingChange: (Boolean) -> Unit,
  onDebugChange: (Boolean) -> Unit,
  onNewSession: () -> Unit,
  onClearNotes: () -> Unit,
) {
  Scaffold(
    topBar = {
      TopAppBar(
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
          ),
        title = {
          Column {
            Text(
              text = "On-Device ADK",
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            StatusSubtitle(state.diagnostics)
          }
        },
        actions = {
          FilterChip(
            selected = state.debugEnabled,
            onClick = { onDebugChange(!state.debugEnabled) },
            label = { Text("Debug", style = MaterialTheme.typography.labelMedium) },
            leadingIcon = {
              Icon(
                imageVector = Icons.Filled.BugReport,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
              )
            },
            colors =
              FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                selectedLeadingIconColor = MaterialTheme.colorScheme.onTertiaryContainer,
              ),
          )
          IconButton(
            onClick = onNewSession,
            enabled = !state.isGenerating && state.items.isNotEmpty(),
          ) {
            Icon(Icons.Filled.Refresh, contentDescription = "New session")
          }
        },
      )
    }
  ) { innerPadding ->
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(innerPadding)
          .consumeWindowInsets(innerPadding)
          .imePadding()
    ) {
      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

      AnimatedVisibility(visible = state.debugEnabled) {
        DebugStatusHeader(diagnostics = state.diagnostics, onClearNotes = onClearNotes)
      }

      if (state.items.isEmpty()) {
        WelcomePane(
          diagnostics = state.diagnostics,
          inputEnabled = state.inputEnabled,
          onSelectPrompt = onSend,
          modifier = Modifier.weight(1f),
        )
      } else {
        ChatTranscript(
          items = state.items,
          debugEnabled = state.debugEnabled,
          liveStatus = state.liveStatus,
          modifier = Modifier.weight(1f),
        )
      }

      ComposerBar(
        inputEnabled = state.inputEnabled,
        streamingEnabled = state.streamingEnabled,
        functionCallingEnabled = state.diagnostics.functionCallingEnabled,
        onStreamingChange = onStreamingChange,
        onSend = onSend,
      )
    }
  }
}

@Composable
private fun StatusSubtitle(diagnostics: ModelDiagnostics) {
  val dotColor =
    when (diagnostics.readiness) {
      ModelReadiness.READY -> Color(0xFF22C55E)
      ModelReadiness.INITIALIZING -> Color(0xFFF59E0B)
      ModelReadiness.UNAVAILABLE -> MaterialTheme.colorScheme.error
    }
  val label =
    when (diagnostics.readiness) {
      ModelReadiness.READY ->
        if (diagnostics.functionCallingEnabled) "Gemini Nano • Offline • ${diagnostics.registeredTools.size} tools"
        else "Gemini Nano • Offline"
      ModelReadiness.INITIALIZING -> diagnostics.statusMessage
      ModelReadiness.UNAVAILABLE -> "Gemini Nano unavailable"
    }

  Row(verticalAlignment = Alignment.CenterVertically) {
    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
    Spacer(Modifier.width(6.dp))
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WelcomePane(
  diagnostics: ModelDiagnostics,
  inputEnabled: Boolean,
  onSelectPrompt: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Surface(
      shape = CircleShape,
      color = MaterialTheme.colorScheme.primaryContainer,
      modifier = Modifier.size(64.dp),
    ) {
      Box(contentAlignment = Alignment.Center) {
        Icon(
          imageVector = Icons.Filled.AutoAwesome,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onPrimaryContainer,
          modifier = Modifier.size(30.dp),
        )
      }
    }

    Spacer(Modifier.height(16.dp))
    Text(
      text = "On-Device Agent Chat",
      style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
      textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(6.dp))
    Text(
      text =
        "Google ADK Kotlin + ML Kit Gemini Nano.\nInference and tool calls run locally on your phone.",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )

    Spacer(Modifier.height(20.dp))

    when (diagnostics.readiness) {
      ModelReadiness.INITIALIZING -> {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text(
              text = diagnostics.statusMessage,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      ModelReadiness.UNAVAILABLE -> {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = MaterialTheme.colorScheme.errorContainer,
        ) {
          Text(
            text = "Gemini Nano is unavailable on this device. Toggle Debug above for probe details.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(14.dp),
          )
        }
      }

      ModelReadiness.READY -> {
        Text(
          text = "TRY AN ON-DEVICE TOOL PROMPT",
          style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
          color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(10.dp))
        FlowRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          DEMO_PROMPTS.forEach { prompt ->
            AssistChip(
              onClick = { onSelectPrompt(prompt) },
              enabled = inputEnabled,
              label = {
                Text(
                  text = prompt,
                  style = MaterialTheme.typography.bodySmall,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )
              },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ChatTranscript(
  items: List<ChatItem>,
  debugEnabled: Boolean,
  liveStatus: String?,
  modifier: Modifier = Modifier,
) {
  val listState = rememberLazyListState()
  val lastItemTextLength = (items.lastOrNull() as? ChatItem.AgentMessage)?.text?.length ?: 0

  LaunchedEffect(items.size, lastItemTextLength, liveStatus) {
    val targetIndex = (items.size + if (liveStatus != null) 1 else 0) - 1
    if (targetIndex >= 0) {
      listState.animateScrollToItem(targetIndex)
    }
  }

  LazyColumn(
    state = listState,
    modifier = modifier.fillMaxWidth(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    items(items = items, key = { it.id }) { item ->
      when (item) {
        is ChatItem.UserMessage -> UserBubble(item)
        is ChatItem.AgentMessage -> AgentBubble(item, debugEnabled)
        is ChatItem.ToolTraceItem -> ToolTraceCard(item.trace, debugEnabled)
        is ChatItem.SystemNotice -> SystemNoticeRow(item)
      }
    }

    if (liveStatus != null) {
      item(key = "live-status") {
        Row(
          modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
          Spacer(Modifier.width(8.dp))
          Text(
            text = liveStatus,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

@Composable
private fun UserBubble(message: ChatItem.UserMessage) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
    Surface(
      color = MaterialTheme.colorScheme.primary,
      contentColor = MaterialTheme.colorScheme.onPrimary,
      shape = RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp),
    ) {
      Text(
        text = message.text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.widthIn(max = 310.dp).padding(horizontal = 14.dp, vertical = 10.dp),
      )
    }
  }
}

@Composable
private fun AgentBubble(message: ChatItem.AgentMessage, debugEnabled: Boolean) {
  Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
    Surface(
      color = MaterialTheme.colorScheme.surfaceContainerHigh,
      contentColor = MaterialTheme.colorScheme.onSurface,
      shape = RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp),
      border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
      Column(Modifier.widthIn(max = 330.dp).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(
            imageVector = Icons.Filled.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(13.dp),
          )
          Spacer(Modifier.width(5.dp))
          Text(
            text = message.agentName,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary,
          )
          if (message.isStreaming) {
            Spacer(Modifier.width(6.dp))
            Text(
              text = "streaming…",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        Spacer(Modifier.height(4.dp))
        MarkdownText(
          markdown = message.text,
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
    }

    if (debugEnabled && message.metrics != null) {
      TurnMetricsFooter(metrics = message.metrics)
    }
  }
}

@Composable
private fun SystemNoticeRow(notice: ChatItem.SystemNotice) {
  val bg =
    if (notice.isError) MaterialTheme.colorScheme.errorContainer
    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
  val fg =
    if (notice.isError) MaterialTheme.colorScheme.onErrorContainer
    else MaterialTheme.colorScheme.onSurfaceVariant

  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    Surface(shape = RoundedCornerShape(10.dp), color = bg) {
      Text(
        text = notice.text,
        style = MaterialTheme.typography.bodySmall,
        color = fg,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
      )
    }
  }
}

@Composable
private fun ComposerBar(
  inputEnabled: Boolean,
  streamingEnabled: Boolean,
  functionCallingEnabled: Boolean,
  onStreamingChange: (Boolean) -> Unit,
  onSend: (String) -> Unit,
) {
  var text by rememberSaveable { mutableStateOf("") }
  val submit = {
    val trimmed = text.trim()
    if (trimmed.isNotEmpty() && inputEnabled) {
      onSend(trimmed)
      text = ""
    }
  }

  Surface(
    tonalElevation = 3.dp,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Filled.PhoneAndroid,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
          text = if (functionCallingEnabled) "Local inference + Device tools" else "Local inference only",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.weight(1f),
        )
        Text(
          text = "Stream",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(4.dp))
        Switch(
          checked = streamingEnabled,
          onCheckedChange = onStreamingChange,
          modifier = Modifier.scale(0.8f),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.Bottom,
      ) {
        OutlinedTextField(
          value = text,
          onValueChange = { text = it },
          modifier = Modifier.weight(1f),
          placeholder = {
            Text(
              if (inputEnabled) "Ask On-device Assistant or invoke a device tool…"
              else "Waiting for on-device model…"
            )
          },
          enabled = inputEnabled,
          maxLines = 4,
          shape = RoundedCornerShape(24.dp),
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
          keyboardActions = KeyboardActions(onSend = { submit() }),
        )
        Spacer(Modifier.width(8.dp))
        FilledIconButton(
          onClick = submit,
          enabled = inputEnabled && text.isNotBlank(),
          modifier = Modifier.padding(bottom = 4.dp),
        ) {
          Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
        }
      }
    }
  }
}
