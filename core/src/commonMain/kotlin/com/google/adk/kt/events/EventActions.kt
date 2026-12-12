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

package com.google.adk.kt.events

import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthConfigSerializer
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.sessions.State
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.RouteListSerializer
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

// BEGIN_GENERATED_CODE: EventActions
// Do not edit, code generation overwrites it.
/**
 * Represents the actions attached to an event.
 *
 * @property skipSummarization If true, it won't call the model to summarize the function response.
 *   Only used for a function response event.
 * @property stateDelta Indicates that the event is updating the state with the given delta.
 * @property artifactDelta Indicates that the event is updating an artifact. The key is the
 *   filename, and the value is the version.
 * @property transferToAgent If set, the event transfers to the specified agent.
 * @property escalate The agent is escalating to a higher level agent.
 * @property endOfAgent If true, the current agent has finished its current run. Note that there can
 *   be multiple events with [endOfAgent] set to `true` for the same agent within one invocation
 *   when there is a loop. The ADK workflow sets this when an agent's run completes naturally. In
 *   addition, tools and callbacks may set this on an event they produce to request the current LLM
 *   agent's per-step loop to stop after the current step, mirroring Java ADK's
 *   `EventActions.setEndInvocation(true)` / `setEndOfAgent(true)`. Note: this only stops the
 *   current LLM agent's step loop; it does not terminate an enclosing workflow agent
 *   (`SequentialAgent`, `LoopAgent`, `ParallelAgent`). To break out of a `LoopAgent`, set
 *   [escalate] instead. `CallbackContext.endInvocation()` / `ToolContext.endInvocation()` are
 *   convenience helpers for the same per-agent stop signal via
 *   [InvocationContext.isEndOfInvocation][com.google.adk.kt.agents.InvocationContext.isEndOfInvocation].
 * @property requestedToolConfirmations A map of tool confirmations requested by this event, keyed
 *   by function call ID.
 * @property rewindBeforeInvocationId The invocation id to rewind to. This is only set for rewind
 *   event.
 * @property route For a workflow node, the routes this event selects; an edge is followed when it
 *   carries one.
 * @property agentState The agent state at the current event, used for checkpoint and resume. This
 *   should only be set by ADK workflow.
 * @property compaction If set, this event carries a context-compaction summary that replaces the
 *   compacted range of events when the next LLM prompt is built. See [EventCompaction].
 * @property requestedAuthConfigs The credentials this event's tools ask the app for, keyed by
 *   function call ID. Experimental: reading it requires `@OptIn(ExperimentalAuthApi::class)`.
 */
@OptIn(ExperimentalAuthApi::class)
@Serializable
data class EventActions
@JvmOverloads
constructor(
  @JsonNames("skip_summarization") var skipSummarization: Boolean = false,
  @JsonNames("state_delta")
  val stateDelta: MutableMap<String, @Contextual Any> = concurrentMutableMapOf(),
  @JsonNames("artifact_delta")
  val artifactDelta: MutableMap<String, Int> = concurrentMutableMapOf(),
  @JsonNames("transfer_to_agent") var transferToAgent: String? = null,
  var escalate: Boolean = false,
  @JsonNames("end_of_agent") var endOfAgent: Boolean = false,
  @JsonNames("requested_tool_confirmations")
  val requestedToolConfirmations: MutableMap<String, ToolConfirmation> = concurrentMutableMapOf(),
  @JsonNames("rewind_before_invocation_id") var rewindBeforeInvocationId: String? = null,
  @Serializable(with = RouteListSerializer::class) var route: List<Route>? = null,
  @JsonNames("agent_state") var agentState: TypedData? = null,
  var compaction: EventCompaction? = null,
  @property:ExperimentalAuthApi
  @JsonNames("requested_auth_configs")
  val requestedAuthConfigs:
    MutableMap<String, @Serializable(with = AuthConfigSerializer::class) AuthConfig> =
    concurrentMutableMapOf(),
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added. The mutable maps are copied, not shared.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .skipSummarization(skipSummarization)
      .stateDelta(stateDelta)
      .artifactDelta(artifactDelta)
      .transferToAgent(transferToAgent)
      .escalate(escalate)
      .endOfAgent(endOfAgent)
      .requestedToolConfirmations(requestedToolConfirmations)
      .rewindBeforeInvocationId(rewindBeforeInvocationId)
      .route(route)
      .agentState(agentState)
      .compaction(compaction)
      .requestedAuthConfigs(requestedAuthConfigs)

  // END_GENERATED_CODE: EventActions

  /**
   * Removes a key from the state delta.
   *
   * @param key The key to remove.
   */
  fun removeStateByKey(key: String) {
    stateDelta[key] = State.REMOVED
  }

  /**
   * Deletes the `temp:`-prefixed entries from [stateDelta] in place, so they are never persisted.
   *
   * Unlike [removeStateByKey], which marks a key with [State.REMOVED], this drops the entries
   * outright; the live session still receives `temp:` values via [State.applyTempDelta].
   */
  fun removeTempKeys() {
    stateDelta.keys.removeAll { it.startsWith(State.TEMP_PREFIX) }
  }

  /**
   * Merges this [EventActions] with another one.
   *
   * @param other The other [EventActions] to merge with.
   * @return A new [EventActions] object containing the merged results.
   */
  fun mergeWith(other: EventActions): EventActions =
    copy(
      skipSummarization = this.skipSummarization || other.skipSummarization,
      stateDelta =
        concurrentMutableMapOf<String, Any>().apply {
          putAll(this@EventActions.stateDelta)
          putAll(other.stateDelta)
        },
      artifactDelta =
        concurrentMutableMapOf<String, Int>().apply {
          putAll(this@EventActions.artifactDelta)
          putAll(other.artifactDelta)
        },
      transferToAgent = other.transferToAgent ?: this.transferToAgent,
      escalate = this.escalate || other.escalate,
      endOfAgent = this.endOfAgent || other.endOfAgent,
      requestedToolConfirmations =
        concurrentMutableMapOf<String, ToolConfirmation>().apply {
          putAll(this@EventActions.requestedToolConfirmations)
          putAll(other.requestedToolConfirmations)
        },
      rewindBeforeInvocationId = other.rewindBeforeInvocationId ?: this.rewindBeforeInvocationId,
      route = other.route ?: this.route,
      agentState = other.agentState ?: this.agentState,
      compaction = other.compaction ?: this.compaction,
      requestedAuthConfigs =
        concurrentMutableMapOf<String, AuthConfig>().apply {
          putAll(this@EventActions.requestedAuthConfigs)
          putAll(other.requestedAuthConfigs)
        },
    )

  /**
   * Returns a deep copy of this object with the mutable [stateDelta], [artifactDelta],
   * [requestedToolConfirmations] and [requestedAuthConfigs] maps duplicated, so a later in-place
   * write to this object is not seen through the copy. Used to snapshot the actions onto each
   * emitted event. Only these maps are duplicated; the remaining fields are immutable or only
   * reassigned (never mutated in place), so sharing the copied reference is safe.
   */
  internal fun snapshot(): EventActions =
    copy(
      stateDelta = concurrentMutableMapOf<String, Any>().apply { putAll(stateDelta) },
      artifactDelta = concurrentMutableMapOf<String, Int>().apply { putAll(artifactDelta) },
      requestedToolConfirmations =
        concurrentMutableMapOf<String, ToolConfirmation>().apply {
          putAll(requestedToolConfirmations)
        },
      requestedAuthConfigs =
        concurrentMutableMapOf<String, AuthConfig>().apply { putAll(requestedAuthConfigs) },
    )

  // BEGIN_GENERATED_CODE: EventActions_Builder
  // Do not edit, code generation overwrites it.
  /**
   * Fluent builder for [EventActions], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor. The map setters and [build] copy the maps,
   * because the runtime writes into them: a read-only map such as Java's `Map.of(...)` works, the
   * caller's map is never changed, and each built [EventActions] has its own maps.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var skipSummarization: Boolean = false
    private var stateDelta: MutableMap<String, @Contextual Any> = concurrentMutableMapOf()
    private var artifactDelta: MutableMap<String, Int> = concurrentMutableMapOf()
    private var transferToAgent: String? = null
    private var escalate: Boolean = false
    private var endOfAgent: Boolean = false
    private var requestedToolConfirmations: MutableMap<String, ToolConfirmation> =
      concurrentMutableMapOf()
    private var rewindBeforeInvocationId: String? = null
    private var route: List<Route>? = null
    private var agentState: TypedData? = null
    private var compaction: EventCompaction? = null
    private var requestedAuthConfigs: MutableMap<String, AuthConfig> = concurrentMutableMapOf()

    fun skipSummarization(skipSummarization: Boolean): Builder = apply {
      this.skipSummarization = skipSummarization
    }

    fun stateDelta(stateDelta: MutableMap<String, @Contextual Any>): Builder = apply {
      this.stateDelta = concurrentMutableMapOf<String, Any>().apply { putAll(stateDelta) }
    }

    fun artifactDelta(artifactDelta: MutableMap<String, Int>): Builder = apply {
      this.artifactDelta = concurrentMutableMapOf<String, Int>().apply { putAll(artifactDelta) }
    }

    fun transferToAgent(transferToAgent: String?): Builder = apply {
      this.transferToAgent = transferToAgent
    }

    fun escalate(escalate: Boolean): Builder = apply { this.escalate = escalate }

    fun endOfAgent(endOfAgent: Boolean): Builder = apply { this.endOfAgent = endOfAgent }

    fun requestedToolConfirmations(
      requestedToolConfirmations: MutableMap<String, ToolConfirmation>
    ): Builder = apply {
      this.requestedToolConfirmations =
        concurrentMutableMapOf<String, ToolConfirmation>().apply {
          putAll(requestedToolConfirmations)
        }
    }

    fun rewindBeforeInvocationId(rewindBeforeInvocationId: String?): Builder = apply {
      this.rewindBeforeInvocationId = rewindBeforeInvocationId
    }

    fun route(route: List<Route>?): Builder = apply { this.route = route }

    fun agentState(agentState: TypedData?): Builder = apply { this.agentState = agentState }

    fun compaction(compaction: EventCompaction?): Builder = apply { this.compaction = compaction }

    @ExperimentalAuthApi
    fun requestedAuthConfigs(requestedAuthConfigs: MutableMap<String, AuthConfig>): Builder =
      apply {
        this.requestedAuthConfigs =
          concurrentMutableMapOf<String, AuthConfig>().apply { putAll(requestedAuthConfigs) }
      }

    fun build(): EventActions =
      EventActions(
        skipSummarization = skipSummarization,
        stateDelta = concurrentMutableMapOf<String, Any>().apply { putAll(stateDelta) },
        artifactDelta = concurrentMutableMapOf<String, Int>().apply { putAll(artifactDelta) },
        transferToAgent = transferToAgent,
        escalate = escalate,
        endOfAgent = endOfAgent,
        requestedToolConfirmations =
          concurrentMutableMapOf<String, ToolConfirmation>().apply {
            putAll(requestedToolConfirmations)
          },
        rewindBeforeInvocationId = rewindBeforeInvocationId,
        route = route,
        agentState = agentState,
        compaction = compaction,
        requestedAuthConfigs =
          concurrentMutableMapOf<String, AuthConfig>().apply { putAll(requestedAuthConfigs) },
      )
    // END_GENERATED_CODE: EventActions_Builder
  }

  // BEGIN_GENERATED_CODE: EventActions_Companion
  // Do not edit, code generation overwrites it.
  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
    // END_GENERATED_CODE: EventActions_Companion
  }
}
