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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ondeviceadk.chat.ModelDiagnostics
import com.example.ondeviceadk.chat.ToolCallTrace
import com.example.ondeviceadk.chat.TurnMetrics

/**
 * Compact collapsible engine & session inspector pinned below the top bar when Debug mode is ON.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DebugStatusHeader(
  diagnostics: ModelDiagnostics,
  onClearNotes: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var expanded by rememberSaveable { mutableStateOf(false) }

  Surface(
    modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    shape = RoundedCornerShape(14.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Filled.Memory,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
          text = diagnostics.baseModelName,
          style =
            MaterialTheme.typography.labelMedium.copy(
              fontFamily = FontFamily.Monospace,
              fontWeight = FontWeight.SemiBold,
            ),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        DebugBadge(
          text = if (diagnostics.functionCallingEnabled) "TOOLS ON" else "TOOLS OFF",
          highlighted = diagnostics.functionCallingEnabled,
        )
        Spacer(Modifier.width(6.dp))
        DebugBadge(text = "${diagnostics.releaseStage}/${diagnostics.preference}", highlighted = false)
        Spacer(Modifier.width(4.dp))
        Icon(
          imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
          contentDescription = if (expanded) "Collapse diagnostics" else "Expand diagnostics",
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(18.dp),
        )
      }

      Spacer(Modifier.height(4.dp))
      val warmup = diagnostics.warmupDurationMs?.let { "${it}ms" } ?: "—"
      Text(
        text =
          "session=${diagnostics.sessionId}  •  turns=${diagnostics.turnCount}  •  " +
            "tools=${diagnostics.totalToolCalls}  •  init=$warmup",
        style =
          MaterialTheme.typography.labelSmall.copy(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
          ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      AnimatedVisibility(visible = expanded) {
        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
          HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
          Spacer(Modifier.height(8.dp))

          if (diagnostics.availableFeatures.isNotEmpty()) {
            DebugSectionLabel("ML KIT FEATURES")
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              diagnostics.availableFeatures.forEach { feature ->
                DebugBadge(text = feature, highlighted = feature.contains("FUNCTION_CALLING"))
              }
            }
            Spacer(Modifier.height(8.dp))
          }

          DebugSectionLabel("REGISTERED @TOOL FUNCTIONS (${diagnostics.registeredTools.size})")
          if (diagnostics.registeredTools.isEmpty()) {
            Text(
              text = "No tools attached to agent.",
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          } else {
            diagnostics.registeredTools.forEach { tool ->
              val sig =
                if (tool.parameters.isEmpty()) "${tool.name}()"
                else "${tool.name}(${tool.parameters.joinToString(", ")})"
              Text(
                text = "• $sig",
                style =
                  MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                  ),
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
          }

          if (diagnostics.probeLog.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            DebugSectionLabel("STARTUP MODEL PROBE LOG")
            CodeBlock(diagnostics.probeLog.joinToString("\n"))
          }

          Spacer(Modifier.height(6.dp))
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onClearNotes) {
              Icon(
                imageVector = Icons.Filled.DeleteOutline,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
              )
              Spacer(Modifier.width(4.dp))
              Text("Clear Saved Notes")
            }
          }
        }
      }
    }
  }
}

/**
 * Inline tool execution item.
 *
 * When [debugEnabled] is false, renders a sleek minimal status pill ("Used get_battery_status")
 * that can still be tapped to peek at details. When [debugEnabled] is true, renders a full
 * expandable trace card with pretty-printed JSON arguments, return payload, timing, and event IDs.
 */
@Composable
fun ToolTraceCard(
  trace: ToolCallTrace,
  debugEnabled: Boolean,
  modifier: Modifier = Modifier,
) {
  var expanded by rememberSaveable(trace.id, debugEnabled) { mutableStateOf(debugEnabled) }
  val isRunning = trace.responseJson == null

  if (!debugEnabled && !expanded) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
      Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
        modifier = Modifier.clickable { expanded = true },
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          if (isRunning) {
            CircularProgressIndicator(
              modifier = Modifier.size(13.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
          } else {
            Icon(
              imageVector = if (trace.isError) Icons.Filled.ErrorOutline else Icons.Filled.Build,
              contentDescription = null,
              tint =
                if (trace.isError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.size(14.dp),
            )
          }
          Spacer(Modifier.width(6.dp))
          Text(
            text =
              if (isRunning) "Calling ${trace.toolName}…"
              else "Used ${trace.toolName}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
          )
          trace.durationMs?.let { ms ->
            Spacer(Modifier.width(6.dp))
            Text(
              text = "${ms}ms",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f),
            )
          }
        }
      }
    }
    return
  }

  val borderColor =
    if (trace.isError) MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
    else MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)

  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(14.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, borderColor),
  ) {
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (isRunning) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        } else {
          Icon(
            imageVector =
              if (trace.isError) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
            contentDescription = null,
            tint =
              if (trace.isError) MaterialTheme.colorScheme.error
              else MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(16.dp),
          )
        }
        Spacer(Modifier.width(8.dp))
        Text(
          text = trace.toolName,
          style =
            MaterialTheme.typography.labelLarge.copy(
              fontFamily = FontFamily.Monospace,
              fontWeight = FontWeight.Bold,
            ),
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.weight(1f),
        )
        DebugBadge(
          text =
            when {
              isRunning -> "RUNNING"
              trace.isError -> "ERROR"
              else -> trace.durationMs?.let { "${it}ms" } ?: "OK"
            },
          highlighted = !isRunning && !trace.isError,
        )
        Spacer(Modifier.width(4.dp))
        Icon(
          imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(18.dp),
        )
      }

      AnimatedVisibility(visible = expanded) {
        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
          DebugSectionLabel("TOOL CALL ARGUMENTS")
          CodeBlock(trace.argumentsJson)

          Spacer(Modifier.height(8.dp))
          DebugSectionLabel("TOOL RESPONSE")
          CodeBlock(trace.responseJson ?: "Executing on-device tool…")

          Spacer(Modifier.height(8.dp))
          val metaParts =
            listOfNotNull(
              trace.callId?.let { "callId=$it" },
              trace.callEventId?.let { "callEvt=${it.take(8)}" },
              trace.responseEventId?.let { "respEvt=${it.take(8)}" },
            )
          if (metaParts.isNotEmpty()) {
            Text(
              text = metaParts.joinToString("  •  "),
              style =
                MaterialTheme.typography.labelSmall.copy(
                  fontFamily = FontFamily.Monospace,
                  fontSize = 10.sp,
                ),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }
  }
}

/**
 * Verbose metrics and raw ADK event inspector rendered directly beneath an agent bubble when Debug
 * mode is ON.
 */
@Composable
fun TurnMetricsFooter(metrics: TurnMetrics, modifier: Modifier = Modifier) {
  var expanded by rememberSaveable(metrics.invocationId, metrics.totalDurationMs) {
    mutableStateOf(false)
  }

  Surface(
    modifier = modifier.fillMaxWidth().padding(top = 6.dp),
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Filled.Terminal,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.tertiary,
          modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(6.dp))
        val summary =
          buildList {
              add("${metrics.totalDurationMs}ms")
              metrics.firstTokenMs?.let { add("TTFT ${it}ms") }
              if (metrics.streamingEnabled) add("${metrics.streamChunkCount} chunks")
              else add("non-stream")
              metrics.finishReason?.let { add(it) }
              if (metrics.toolCallCount > 0) add("${metrics.toolCallCount} tool")
              add("${metrics.events.size} events")
            }
            .joinToString(" • ")
        Text(
          text = summary,
          style =
            MaterialTheme.typography.labelSmall.copy(
              fontFamily = FontFamily.Monospace,
              fontSize = 11.sp,
            ),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Icon(
          imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(16.dp),
        )
      }

      AnimatedVisibility(visible = expanded) {
        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
          HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
          Spacer(Modifier.height(6.dp))

          metrics.invocationId?.let { inv ->
            Text(
              text = "invocationId: $inv",
              style =
                MaterialTheme.typography.labelSmall.copy(
                  fontFamily = FontFamily.Monospace,
                  fontSize = 10.sp,
                ),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
          }

          metrics.thoughts?.let { thoughts ->
            DebugSectionLabel("MODEL THOUGHTS")
            CodeBlock(thoughts)
            Spacer(Modifier.height(8.dp))
          }

          DebugSectionLabel("ADK EVENT TIMELINE (${metrics.events.size})")
          val logText =
            metrics.events.joinToString("\n") { evt ->
              val flags =
                buildList {
                    if (evt.isFinalResponse) add("FINAL")
                    evt.finishReason?.let { add(it) }
                    evt.errorCode?.let { add("ERR:$it") }
                  }
                  .joinToString(",")
              val flagSuffix = if (flags.isNotEmpty()) " [$flags]" else ""
              "+${evt.elapsedSinceTurnStartMs}ms | ${evt.author} | ${evt.partsSummary}$flagSuffix (id=${evt.eventId.take(8)})"
            }
          CodeBlock(logText.ifEmpty { "No non-partial events recorded." })
        }
      }
    }
  }
}

@Composable
private fun DebugSectionLabel(text: String) {
  Text(
    text = text,
    style =
      MaterialTheme.typography.labelSmall.copy(
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.6.sp,
        fontSize = 10.sp,
      ),
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(bottom = 4.dp),
  )
}

@Composable
private fun DebugBadge(text: String, highlighted: Boolean) {
  Surface(
    shape = RoundedCornerShape(6.dp),
    color =
      if (highlighted) MaterialTheme.colorScheme.secondaryContainer
      else MaterialTheme.colorScheme.surfaceVariant,
  ) {
    Text(
      text = text,
      style =
        MaterialTheme.typography.labelSmall.copy(
          fontFamily = FontFamily.Monospace,
          fontWeight = FontWeight.Medium,
          fontSize = 10.sp,
        ),
      color =
        if (highlighted) MaterialTheme.colorScheme.onSecondaryContainer
        else MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
    )
  }
}

@Composable
private fun CodeBlock(text: String) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(8.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHighest,
  ) {
    Text(
      text = text,
      style =
        MaterialTheme.typography.bodySmall.copy(
          fontFamily = FontFamily.Monospace,
          fontSize = 11.sp,
          lineHeight = 16.sp,
        ),
      color = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.horizontalScroll(rememberScrollState()).padding(8.dp),
    )
  }
}
