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

package com.google.adk.kt.telemetry

import com.google.adk.kt.workflow.NodeInterruptedException
import com.google.genai.kotlin.GenAiApiException
import kotlinx.coroutines.CancellationException

/** Whether [e] escaping a span is a failure: a cancellation or a node pausing for input is not. */
internal fun isFailure(e: Throwable): Boolean =
  e !is CancellationException && e !is NodeInterruptedException

/**
 * Whether this, escaping a flow whose collector threw [stop], is the collector's failure: [stop],
 * an exception wrapping it, or a same-class copy kotlinx made of it. Anything else is the flow's
 * own, such as a run's failure rethrown with [stop] suppressed.
 */
internal fun Throwable.isCollectorFailure(stop: Throwable?): Boolean =
  stop != null &&
    (this === stop ||
      cause === stop ||
      (this::class == stop::class && stop.cause != null && cause === stop.cause))

/**
 * Records [e] on this span with its `error.type` and an ERROR status. The message can carry user or
 * tool data, so the exception event and [statusDescription] (evaluated only when capture is on) are
 * recorded only when [TelemetryConfig.captureMessageContent] is enabled; otherwise the status names
 * [errorType].
 */
internal fun Span.recordFailure(
  e: Throwable,
  statusDescription: (Throwable) -> String = ::failureDescription,
) {
  val capture = TelemetryConfig.captureMessageContent
  val type = errorType(e)
  if (capture) recordException(e)
  this[TelemetryAttributes.ERROR_TYPE] = type
  setErrorStatus(if (capture) statusDescription(e) else type)
}

/** Describes [e] for an ERROR status as OpenTelemetry does: `<class name>: <message>`. */
internal fun failureDescription(e: Throwable): String =
  "${e::class.simpleName ?: "Exception"}: ${e.message.orEmpty()}"

/**
 * Returns the `error.type` for [e]: the HTTP status code of a GenAI API error, since the SDK raises
 * one class for every 4xx, else the class name.
 */
internal fun errorType(e: Throwable): String =
  (e as? GenAiApiException)?.code?.toString() ?: e::class.simpleName ?: "Exception"
