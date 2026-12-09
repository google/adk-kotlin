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

package com.google.adk.kt.plugins.agentanalytics

import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.tools.ToolContext
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.HexFormat
import java.util.IdentityHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.collections.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job

/**
 * Tracks the span tree this plugin logs, separately for each run.
 *
 * Concurrent and nested runs that share a plugin never see each other's spans, even when they share
 * an invocation id. Within a run, span records are kept in per-branch stacks keyed by
 * [InvocationContext.branch].
 */
internal class TraceManager(private val maxTrackedInvocations: Int = MAX_TRACKED_INVOCATIONS) {

  internal class SpanRecord(
    val spanId: String,
    val kind: String,
    val operationId: String?,
    val parentSpanId: String?,
  ) {
    val startTime: Instant = Instant.now()
    val firstTokenTime = AtomicReference<Instant?>(null)
  }

  internal data class RecordData(
    val spanId: String,
    val parentSpanId: String?,
    val duration: Duration,
  )

  internal data class SpanIds(val spanId: String?, val parentSpanId: String?)

  // Accessed only while holding the lock.
  private class InvocationState(
    val invocationId: String,
    val rootAgentName: String,
    // The `agentStates` map that the contexts of the run share.
    val identity: Any,
  ) {
    val stacksByBranch = mutableMapOf<String, ArrayDeque<SpanRecord>>()
    // Identity-keyed: a ToolContext without a function call id is one call, however it compares.
    val toolCallIds = IdentityHashMap<ToolContext, String>()
    // Calls whose error row is logged, so that a recovered call logs no second closing row.
    val failedToolCalls: MutableSet<ToolContext> = Collections.newSetFromMap(IdentityHashMap())
    val failedModelCalls: MutableSet<CallbackContext> = Collections.newSetFromMap(IdentityHashMap())
    var traceId: String? = null
    var isEnded = false
    var isCancellationWatched = false
    var cancellationHandle: DisposableHandle? = null
  }

  /** A weak reference that equals any other to the same object, as a set of identities needs. */
  private class WeakIdentity(referent: Any, queue: ReferenceQueue<Any>? = null) :
    WeakReference<Any>(referent, queue) {
    private val hash = System.identityHashCode(referent)

    override fun hashCode(): Int = hash

    // A reference whose object is collected equals only itself, which removes it from a set.
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      val referent = get()
      return referent != null && other is WeakIdentity && referent === other.get()
    }
  }

  private val lock = Any()

  // Guarded by lock. The contexts of a run are copies that share one `agentStates` map.
  private val statesByIdentity = IdentityHashMap<Any, InvocationState>()
  private val statesByInvocationId = mutableMapOf<String, MutableList<InvocationState>>()

  // The `agentStates` maps of ended runs, held weakly, whose contexts find no other run's state.
  private val endedIdentities = HashSet<WeakIdentity>()
  private val collectedIdentities = ReferenceQueue<Any>()

  // LRU eviction, since a run that is abandoned without being cancelled reaches no cleanup.
  private val recentStates =
    object : LinkedHashMap<InvocationState, Unit>(16, 0.75f, /* accessOrder= */ true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<InvocationState, Unit>
      ): Boolean {
        if (size <= maxTrackedInvocations) return false
        untrack(eldest.key)
        return true
      }
    }

  // Trace ids of paused invocations, each kept for the run that resumes it; LRU-bounded.
  private val pausedTraceIds =
    object : LinkedHashMap<String, String>(16, 0.75f, /* accessOrder= */ true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean =
        size > maxTrackedInvocations
    }

  // Cancellation handles of ended states, which [locked] disposes once it releases the lock.
  private val releasedHandles = mutableListOf<DisposableHandle>()

  /** Returns the name of the agent the run started with, for `root_agent_name`. */
  fun getRootAgentName(context: InvocationContext): String =
    locked { findState(context)?.rootAgentName } ?: context.agent.name

  /**
   * Returns the trace id of [context]'s rows, which is 32 lowercase hexadecimal characters.
   *
   * It is the run's own, else the ambient span's, else the one the invocation paused with, else one
   * derived from the invocation id.
   */
  fun getTraceId(context: InvocationContext): String = locked { traceIdOf(context) }

  /**
   * Starts tracking the run of [context] and pushes its root span unless the run already has spans.
   *
   * The run never joins the state of another, even one with its invocation id. If [job] is
   * cancelled, the state is dropped, since a cancelled run reaches no closing callback.
   */
  fun openInvocation(context: InvocationContext, job: Job? = null) {
    val unwatched = locked {
      val state = statesByIdentity[context.agentStates]?.let(::touched) ?: newState(context)
      if (state.stacksByBranch.values.none { it.isNotEmpty() }) pushRootSpan(state, context)
      // Claimed under the lock, so that concurrent callers register one handler between them.
      state
        .takeIf { job != null && !it.isCancellationWatched }
        ?.also { it.isCancellationWatched = true }
    }
    if (unwatched != null && job != null) watchCancellation(unwatched, job)
  }

  /** Pushes the run's root span unless the run already has spans. */
  fun ensureInvocationSpan(context: InvocationContext) {
    openInvocation(context)
  }

  /** Remembers the trace id of [context]'s pausing invocation for the run that resumes it. */
  fun recordPausedInvocation(context: InvocationContext) {
    locked { pausedTraceIds[context.invocationId] = traceIdOf(context) }
  }

  /** Returns the id that pairs the tool call of [toolContext] with its span until released. */
  fun acquireToolCallId(toolContext: ToolContext): String = locked {
    getOrCreateState(toolContext.invocationContext).toolCallIds.getOrPut(toolContext) {
      "tool-ctx-${UUID.randomUUID()}"
    }
  }

  /** Forgets the id [acquireToolCallId] returned, or returns null if there is none. */
  fun releaseToolCallId(toolContext: ToolContext): String? = locked {
    findState(toolContext.invocationContext)?.toolCallIds?.remove(toolContext)
  }

  /** Forgets an error recorded for the call of [toolContext], whose context a new call may use. */
  fun clearToolErrorRecorded(toolContext: ToolContext) {
    locked {
      val unused = findState(toolContext.invocationContext)?.failedToolCalls?.remove(toolContext)
    }
  }

  /** Records that the error row of [toolContext]'s call is logged. */
  fun markToolErrorRecorded(toolContext: ToolContext) {
    locked {
      val unused = getOrCreateState(toolContext.invocationContext).failedToolCalls.add(toolContext)
    }
  }

  /** Returns whether the error row of [toolContext]'s call is logged, and forgets that it is. */
  fun consumeToolErrorRecorded(toolContext: ToolContext): Boolean = locked {
    findState(toolContext.invocationContext)?.failedToolCalls?.remove(toolContext) == true
  }

  /** Forgets an error recorded for the model call of [context], which a new call may use. */
  fun clearModelErrorRecorded(context: CallbackContext) {
    locked {
      val unused = findState(context.invocationContext)?.failedModelCalls?.remove(context)
    }
  }

  /** Records that the error row of [context]'s model call is logged. */
  fun markModelErrorRecorded(context: CallbackContext) {
    locked {
      val unused = getOrCreateState(context.invocationContext).failedModelCalls.add(context)
    }
  }

  /** Returns whether the error row of [context]'s model call is logged, and forgets that it is. */
  fun consumeModelErrorRecorded(context: CallbackContext): Boolean = locked {
    findState(context.invocationContext)?.failedModelCalls?.remove(context) == true
  }

  fun pushSpan(context: InvocationContext, kind: String): String {
    return pushSpanRecord(context, kind, null).spanId
  }

  fun pushSpanRecord(
    context: InvocationContext,
    kind: String,
    operationId: String? = null,
  ): SpanRecord = locked {
    val state = getOrCreateState(context)
    val branch = branchKey(context)
    val parentSpanId = state.findParentSpanId(branch, if (operationId != null) kind else null)
    val record = SpanRecord(newSpanId(), kind, operationId, parentSpanId)
    state.stackFor(branch).addLast(record)
    record
  }

  /**
   * Pops the newest span of [kind] on the context's branch.
   *
   * Without [operationId] only the top of the stack is eligible, so a caller never pops a span it
   * does not own.
   */
  fun popSpan(context: InvocationContext, kind: String, operationId: String? = null): RecordData? =
    locked {
      val stack = findState(context)?.stacksByBranch?.get(branchKey(context)) ?: return@locked null
      val index =
        when {
          operationId != null ->
            stack.indexOfLast { it.kind == kind && it.operationId == operationId }
          stack.lastOrNull()?.kind == kind -> stack.lastIndex
          else -> -1
        }
      if (index < 0) {
        logger.debug { "No span of kind '$kind' to pop." }
        return@locked null
      }
      stack.removeAt(index).toRecordData()
    }

  /**
   * Pops the newest span of [kind] on the context's branch, together with every span above it.
   *
   * Those are spans whose closing callback never ran, such as a model call that a before-model
   * callback short-circuited. Enclosing branches are searched too: a resumed run can open its
   * invocation on the root branch and close it on a sub-agent branch.
   */
  fun unwindSpan(context: InvocationContext, kind: String): RecordData? = locked {
    val state = findState(context) ?: return@locked null
    for (stack in state.branchChain(branchKey(context))) {
      val index = stack.indexOfLast { it.kind == kind }
      if (index < 0) continue
      val record = stack[index]
      while (stack.size > index) stack.removeLast()
      return@locked record.toRecordData()
    }
    logger.debug { "No span of kind '$kind' to unwind." }
    null
  }

  fun getCurrentSpanAndParent(context: InvocationContext): SpanIds = locked {
    val noSpans = SpanIds(spanId = null, parentSpanId = null)
    val state = findState(context) ?: return@locked noSpans
    val chain = state.branchChain(branchKey(context)).filter { it.isNotEmpty() }
    val currentStack = chain.firstOrNull() ?: return@locked noSpans
    val parent = currentStack.getOrNull(currentStack.lastIndex - 1) ?: chain.getOrNull(1)?.last()
    SpanIds(currentStack.last().spanId, parent?.spanId)
  }

  fun getCurrentSpanId(context: InvocationContext): String? =
    getCurrentSpanAndParent(context).spanId

  fun recordFirstToken(context: InvocationContext, spanId: String) {
    findSpanRecord(context, spanId)?.firstTokenTime?.compareAndSet(null, Instant.now())
  }

  /** Returns the time from the start of span [spanId] to its first token, if one was recorded. */
  fun timeToFirstToken(context: InvocationContext, spanId: String): Duration? {
    val record = findSpanRecord(context, spanId) ?: return null
    val firstTokenTime = record.firstTokenTime.get() ?: return null
    return Duration.between(record.startTime, firstTokenTime)
  }

  /** Returns the time since span [spanId] started, if it is still open. */
  fun elapsed(context: InvocationContext, spanId: String): Duration? {
    val record = findSpanRecord(context, spanId) ?: return null
    return Duration.between(record.startTime, Instant.now())
  }

  /** Drops all span and tool-call state of the context's run. */
  fun endInvocation(context: InvocationContext) {
    locked { findState(context)?.let(::end) }
  }

  /** Drops the state of every run, but not the trace ids that paused invocations resume with. */
  fun clear() {
    locked { for (state in recentStates.keys.toList()) end(state) }
  }

  // Runs [block] under the lock, then disposes the handles of the states that it ended.
  private inline fun <T> locked(block: () -> T): T {
    var released = emptyList<DisposableHandle>()
    try {
      return synchronized(lock) {
        try {
          block()
        } finally {
          if (releasedHandles.isNotEmpty()) {
            released = releasedHandles.toList()
            releasedHandles.clear()
          }
        }
      }
    } finally {
      // Disposed without the lock, so that it is never held while a job runs its handlers.
      for (handle in released) handle.dispose()
    }
  }

  // Drops [state] once [job] is cancelled. Registers without the lock: the handler may run at once.
  private fun watchCancellation(state: InvocationState, job: Job) {
    val handle = job.invokeOnCompletion { cause ->
      if (cause is CancellationException) locked { end(state) }
    }
    val isStale = locked { state.isEnded.also { if (!it) state.cancellationHandle = handle } }
    if (isStale) handle.dispose()
  }

  // The state of the context's run, else of the only run of its invocation.
  private fun findState(context: InvocationContext): InvocationState? {
    val identity = context.agentStates
    val own = statesByIdentity[identity]
    if (own != null) return touched(own)
    val onlyRun = statesByInvocationId[context.invocationId]?.singleOrNull() ?: return null
    // A context of a run that ended finds no state, rather than that of another run.
    if (WeakIdentity(identity) in endedIdentities) return null
    return touched(onlyRun)
  }

  private fun getOrCreateState(context: InvocationContext): InvocationState =
    findState(context) ?: newState(context)

  private fun newState(context: InvocationContext): InvocationState {
    val identity = context.agentStates
    val state = InvocationState(context.invocationId, context.agent.name, identity)
    statesByIdentity[identity] = state
    // A context that is used again once its run ended starts a run of its own.
    endedIdentities.remove(WeakIdentity(identity))
    statesByInvocationId.getOrPut(context.invocationId) { mutableListOf() }.add(state)
    recentStates[state] = Unit
    return state
  }

  // Marks [state] as the most recently used, which a read of the access-ordered map does.
  private fun touched(state: InvocationState): InvocationState {
    val unused = recentStates[state]
    return state
  }

  private fun end(state: InvocationState) {
    if (state.isEnded) return
    untrack(state)
    recentStates.remove(state)
  }

  // Ends [state] but leaves it in recentStates, which is evicting it.
  private fun untrack(state: InvocationState) {
    state.isEnded = true
    statesByIdentity.remove(state.identity)
    rememberEnded(state.identity)
    val sameInvocation = statesByInvocationId[state.invocationId]
    if (sameInvocation != null) {
      sameInvocation.remove(state)
      if (sameInvocation.isEmpty()) statesByInvocationId.remove(state.invocationId)
    }
    state.cancellationHandle?.let { releasedHandles.add(it) }
    state.cancellationHandle = null
  }

  // Remembers that the run of [identity] ended, and forgets the runs that are garbage collected.
  private fun rememberEnded(identity: Any) {
    while (true) {
      val collected = collectedIdentities.poll() ?: break
      endedIdentities.remove(collected)
    }
    endedIdentities.add(WeakIdentity(identity, collectedIdentities))
  }

  private fun pushRootSpan(state: InvocationState, context: InvocationContext) {
    // Reuse a valid ambient span (e.g. the runner's invocation span) without owning it.
    val ambient = ambientSpanContext()
    // The run resumes its invocation if that paused, whichever trace the run then continues.
    val pausedTraceId = pausedTraceIds.remove(context.invocationId)
    state.traceId = ambient?.traceId ?: pausedTraceId ?: newTraceId()
    val spanId = ambient?.spanId ?: newSpanId()
    state
      .stackFor(branchKey(context))
      .addLast(SpanRecord(spanId, INVOCATION_KIND, operationId = null, parentSpanId = null))
  }

  private fun traceIdOf(context: InvocationContext): String =
    findState(context)?.traceId
      ?: ambientSpanContext()?.traceId
      ?: pausedTraceIds[context.invocationId]
      ?: fallbackTraceId(context.invocationId)

  private fun findSpanRecord(context: InvocationContext, spanId: String): SpanRecord? = locked {
    findState(context)?.stacksByBranch?.values?.firstNotNullOfOrNull { stack ->
      stack.lastOrNull { it.spanId == spanId }
    }
  }

  private fun SpanRecord.toRecordData(): RecordData =
    RecordData(spanId, parentSpanId, Duration.between(startTime, Instant.now()))

  private fun InvocationState.stackFor(branch: String): ArrayDeque<SpanRecord> {
    return stacksByBranch.getOrPut(branch) { ArrayDeque() }
  }

  private fun InvocationState.findParentSpanId(
    branch: String,
    skipConcurrentKind: String?,
  ): String? {
    for (stack in branchChain(branch)) {
      for (record in stack.asReversed()) {
        if (
          skipConcurrentKind != null &&
            record.kind == skipConcurrentKind &&
            record.operationId != null
        ) {
          continue
        }
        return record.spanId
      }
    }
    return null
  }

  private fun InvocationState.branchChain(branch: String): List<ArrayDeque<SpanRecord>> =
    buildList {
      var key = branch
      while (true) {
        stacksByBranch[key]?.let { add(it) }
        if (key.isEmpty()) break
        val lastDot = key.lastIndexOf('.')
        key = if (lastDot >= 0) key.substring(0, lastDot) else ROOT_BRANCH
      }
    }

  companion object {
    const val INVOCATION_KIND = "invocation"
    private const val MAX_TRACKED_INVOCATIONS = 10_000
    private const val ROOT_BRANCH = ""
    private const val TRACE_ID_HEX_CHARS = 32
    // Starts the invocation ids that a runner mints, before their UUID.
    private const val MINTED_INVOCATION_ID_PREFIX = "e-"
    private val logger = LoggerFactory.getLogger(TraceManager::class)

    private fun newSpanId(): String {
      return UUID.randomUUID().toString().replace("-", "").substring(0, 16)
    }

    // 32 hex characters.
    private fun newTraceId(): String = UUID.randomUUID().toString().replace("-", "")

    // The UUID of an invocation id that a runner minted, else a UUID derived from the id.
    private fun fallbackTraceId(invocationId: String): String {
      val hex = invocationId.removePrefix(MINTED_INVOCATION_ID_PREFIX).replace("-", "")
      if (hex.length == TRACE_ID_HEX_CHARS && hex.all { HexFormat.isHexDigit(it.code) }) {
        return hex.lowercase(Locale.ROOT)
      }
      val derived = UUID.nameUUIDFromBytes(invocationId.toByteArray(Charsets.UTF_8))
      return derived.toString().replace("-", "")
    }

    private fun ambientSpanContext(): SpanContext? =
      Span.current().spanContext.takeIf { it.isValid }

    private fun branchKey(context: InvocationContext): String = context.branch ?: ROOT_BRANCH
  }
}
