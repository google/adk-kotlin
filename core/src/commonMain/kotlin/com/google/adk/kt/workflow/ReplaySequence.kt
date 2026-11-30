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

import com.google.adk.kt.annotations.ExperimentalWorkflowApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Releases a node's replayed children in their recorded order, given as `name@runId` keys in
 * [order], as ADK Python's replay sequence barrier does. [pending] are the keys an interrupt placed
 * rather than a result. Safe to call from concurrent coroutines.
 */
@OptIn(ExperimentalWorkflowApi::class)
internal class ReplaySequence(
  order: List<String>,
  private val pending: Set<String> = emptySet(),
  private val timeout: Duration = DEFAULT_TIMEOUT,
) {
  private val indexByKey = buildMap {
    for (key in order) {
      if (key !in this) put(key, size)
    }
  }
  private val done = List(indexByKey.size) { CompletableDeferred<Unit>() }

  /**
   * Suspends until every child ahead of [key] in the order has completed. Throws
   * [WorkflowInvariantException] after [timeout], when the run no longer follows the recorded one.
   */
  suspend fun awaitTurn(key: String) {
    val index = indexByKey[key] ?: return
    withTimeoutOrNull(timeout) { for (i in 0 until index) done[i].await() }
      ?: throw WorkflowInvariantException(
        "Replay divergence detected: Timed out waiting for sequence key '$key' to be unblocked."
      )
  }

  /** Whether [key] is in the order and a child ahead of it has not completed yet. */
  fun waitsForTurn(key: String): Boolean {
    val index = indexByKey[key] ?: return false
    return (0 until index).any { !done[it].isCompleted }
  }

  /** Records that the child [key] completed, releasing the children it was holding back. */
  fun advance(key: String) {
    indexByKey[key]?.let { done[it].complete(Unit) }
  }

  /** Advances past [key] if an interrupt placed it, as a rerun produces its result live. */
  fun releasePending(key: String) {
    if (key in pending) advance(key)
  }

  companion object {
    val DEFAULT_TIMEOUT: Duration = 15.seconds

    /**
     * Orders [recovered] children by their place: counting descendants' interrupts and delegated
     * outputs, as a workflow orders its nodes, or with [direct] only their own events.
     */
    fun of(
      recovered: Map<String, RecoveredNode>,
      direct: Boolean,
      timeout: Duration = DEFAULT_TIMEOUT,
    ): ReplaySequence {
      val order = replayOrder(recovered, direct)
      val pending =
        order.filterTo(mutableSetOf()) { recovered.getValue(it).place(direct).isPending }
      return ReplaySequence(order, pending, timeout)
    }
  }
}
