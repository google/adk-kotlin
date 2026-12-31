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

package com.google.adk.kt.workflow

import com.google.adk.kt.events.Event
import kotlinx.coroutines.CancellationException

/** Destination for events emitted during a workflow execution. */
internal fun interface EventSink {
  /**
   * Sends [event]; [nodeFailure] is set when [event] is the error event of a node that failed with
   * it, so a sink that cannot deliver the event can still report the failure.
   */
  suspend fun send(event: Event, nodeFailure: Exception?)

  suspend fun send(event: Event) = send(event, nodeFailure = null)

  /** Suspends until every event already enqueued into this sink has been processed. */
  suspend fun drain() {}
}

/**
 * Thrown by a run's event sink once the run's caller stopped collecting, so a live tool that still
 * sends then stops with the run instead of failing; [cause] is what reported the closed sink, if
 * anything did.
 */
internal class EventSinkClosedException(override val cause: Throwable? = null) :
  CancellationException("The run's caller stopped collecting its events.")
