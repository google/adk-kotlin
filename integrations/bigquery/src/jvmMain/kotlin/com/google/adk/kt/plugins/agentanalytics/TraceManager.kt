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

    /** Returns the span's ids and the time since it started. */
    fun toRecordData(): RecordData =
      RecordData(spanId, parentSpanId, Duration.between(startTime, Instant.now()))

    /**
     * Records a response that arrives now, which sets the time to the first token unless an earlier
     * chunk has, and returns the span's ids and times.
     */
    fun recordResponse(): ModelSpanData {
      val now = Instant.now()
      val firstToken = firstTokenTime.updateAndGet { it ?: now } ?: now
      return ModelSpanData(
        spanId,
        parentSpanId,
        duration = Duration.between(startTime, now),
        timeToFirstToken = Duration.between(startTime, firstToken),
      )
    }
  }

  internal data class RecordData(
    val spanId: String,
    val parentSpanId: String?,
    val duration: Duration,
  )

  /** The ids of a model call's span, the time since it started and the time to its first token. */
  internal data class ModelSpanData(
    val spanId: String,
    val parentSpanId: String?,
    val duration: Duration,
    val timeToFirstToken: Duration,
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
    // The agent span each context pushed, weakly keyed so a dropped context is not kept alive.
    val agentSpans = HashMap<WeakIdentity, SpanRecord>()
    // Where the keys of agentSpans go once their contexts are garbage collected.
    val collectedAgentContexts = ReferenceQueue<Any>()
    // Identity-keyed: a ToolContext without a function call id is one call, however it compares.
    val toolCallIds = IdentityHashMap<ToolContext, String>()
    // Tool calls closed by their error row, so that a recovered call logs no second closing row.
    val failedToolCalls: MutableSet<ToolContext> = Collections.newSetFromMap(IdentityHashMap())
    // Spans of failed tool calls whose error row is filtered out, each kept for a result to close.
    val stashedToolSpans = IdentityHashMap<ToolContext, SpanRecord>()
    // Spans of failed model calls, each kept for the rows of a response that answers the failure.
    val stashedModelSpans = IdentityHashMap<CallbackContext, SpanRecord>()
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

  // LRU eviction, since a run abandoned without being cancelled or failing reaches no cleanup.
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

  // Cancellation handles of ended states, which [locked] disposes once it releases the lock.
  private val releasedHandles = mutableListOf<DisposableHandle>()

  /** Returns the name of the agent the run started with, for `root_agent_name`. */
  fun getRootAgentName(context: InvocationContext): String =
    locked { findState(context)?.rootAgentName } ?: context.agent.name

  /**
   * Returns the trace id of [context]'s rows, which is 32 lowercase hexadecimal characters.
   *
   * It is the run's own, else the ambient span's, else one derived from the invocation id.
   */
  fun getTraceId(context: InvocationContext): String = locked {
    findState(context)?.traceId
      ?: ambientSpanContext()?.traceId
      ?: fallbackTraceId(context.invocationId)
  }

  /**
   * Starts tracking the run of [context] and pushes its root span unless the run already has spans.
   *
   * The run never joins the state of another, even one with its invocation id. If [job] is
   * cancelled or fails, the state is dropped, since such a run may reach no closing callback.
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

  /**
   * Pushes the root span of the context's run unless the run already has spans.
   *
   * The run is the context's own, else the only one of its invocation, else a new one.
   */
  fun ensureInvocationSpan(context: InvocationContext) {
    locked {
      val state = getOrCreateState(context)
      if (state.stacksByBranch.values.none { it.isNotEmpty() }) pushRootSpan(state, context)
    }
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

  /**
   * Forgets the error recorded and the span stashed for the call of [toolContext], whose context a
   * new call may use.
   */
  fun clearToolErrorRecorded(toolContext: ToolContext) {
    locked {
      val state = findState(toolContext.invocationContext) ?: return@locked
      val unusedSpan = state.stashedToolSpans.remove(toolContext)
      val unused = state.failedToolCalls.remove(toolContext)
    }
  }

  /** Records that the error row of [toolContext]'s call closes the call's span. */
  fun markToolErrorRecorded(toolContext: ToolContext) {
    locked {
      val state = getOrCreateState(toolContext.invocationContext)
      val unusedSpan = state.stashedToolSpans.remove(toolContext)
      val unused = state.failedToolCalls.add(toolContext)
    }
  }

  /** Returns whether the error row of [toolContext]'s call closes its span, and forgets that. */
  fun consumeToolErrorRecorded(toolContext: ToolContext): Boolean = locked {
    findState(toolContext.invocationContext)?.failedToolCalls?.remove(toolContext) == true
  }

  /**
   * Keeps [record], the span of [toolContext]'s failed call whose error row is filtered out, so
   * that the row of a result that answers the error can close it.
   */
  fun stashFilteredToolSpan(toolContext: ToolContext, record: SpanRecord) {
    locked {
      // A run that ended meanwhile logs no such row.
      val state = findState(toolContext.invocationContext) ?: return@locked
      state.stashedToolSpans[toolContext] = record
    }
  }

  /** Returns the span stashed for [toolContext]'s call with the time it took, and forgets it. */
  fun consumeStashedToolSpan(toolContext: ToolContext): RecordData? =
    locked { findState(toolContext.invocationContext)?.stashedToolSpans?.remove(toolContext) }
      ?.toRecordData()

  /** Forgets the span stashed for the model call of [context], which a new call may use. */
  fun clearStashedModelSpan(context: CallbackContext) {
    locked {
      val unused = findState(context.invocationContext)?.stashedModelSpans?.remove(context)
    }
  }

  /**
   * Keeps [record], the span of [context]'s failed model call, for the rows of a response that
   * answers the failure, which carry the span's ids and times.
   */
  fun stashModelSpan(context: CallbackContext, record: SpanRecord) {
    locked {
      // A run that ended meanwhile logs no such row.
      val state = findState(context.invocationContext) ?: return@locked
      state.stashedModelSpans[context] = record
    }
  }

  /**
   * Records a response to [context]'s model call and returns the ids and times of the span stashed
   * for the call, or null if none is. A [partial] response leaves the span stashed for the chunks
   * after it, and a final one forgets it.
   */
  fun recordStashedModelResponse(context: CallbackContext, partial: Boolean): ModelSpanData? =
    locked {
        val spans = findState(context.invocationContext)?.stashedModelSpans
        if (partial) spans?.get(context) else spans?.remove(context)
      }
      ?.recordResponse()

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
   * Pushes an agent span of [kind] that [context] owns and returns its id.
   *
   * The span nests under the newest span on the branch, even that of an agent of the same name.
   */
  fun pushAgentSpan(context: InvocationContext, kind: String): String = locked {
    val state = getOrCreateState(context)
    state.forgetCollectedAgentContexts()
    val branch = branchKey(context)
    val parentSpanId = state.findParentSpanId(branch, skipConcurrentKind = null)
    val record = SpanRecord(newSpanId(), kind, operationId = null, parentSpanId)
    state.stackFor(branch).addLast(record)
    state.agentSpans[WeakIdentity(context, state.collectedAgentContexts)] = record
    record.spanId
  }

  /**
   * Pops the agent span that [context] pushed, together with every span above it, or returns null
   * if that span was already unwound with an enclosing one.
   *
   * A context that pushed no span pops nothing if [requireOwned], and otherwise unwinds the newest
   * span of [kind] as [unwindSpan] does.
   */
  fun unwindAgentSpan(
    context: InvocationContext,
    kind: String,
    requireOwned: Boolean = false,
  ): RecordData? = locked {
    val state = findState(context) ?: return@locked null
    state.forgetCollectedAgentContexts()
    val branch = branchKey(context)
    val owned = state.agentSpans.remove(WeakIdentity(context))
    if (owned == null) {
      return@locked if (requireOwned) null else state.unwindKind(branch, kind)
    }
    for (stack in state.branchChain(branch)) {
      val index = stack.indexOfLast { it === owned }
      if (index < 0) continue
      while (stack.size > index) stack.removeLast()
      return@locked owned.toRecordData()
    }
    logger.debug { "Agent span of kind '$kind' was already unwound." }
    null
  }

  /**
   * Pops the newest span of [kind] on the context's branch.
   *
   * Without [operationId] only the top of the stack is eligible, so a caller never pops a span it
   * does not own.
   */
  fun popSpan(context: InvocationContext, kind: String, operationId: String? = null): RecordData? =
    popSpanRecord(context, kind, operationId)?.toRecordData()

  /** Pops the span that [popSpan] would, and returns its record, which a caller may stash. */
  fun popSpanRecord(
    context: InvocationContext,
    kind: String,
    operationId: String? = null,
  ): SpanRecord? = locked {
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
    stack.removeAt(index)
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
    state.unwindKind(branchKey(context), kind)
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

  /** Drops the state of every run. */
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

  // Drops [state] once [job] is cancelled or fails.
  private fun watchCancellation(state: InvocationState, job: Job) {
    // Registered without the lock, since the handler may run at once.
    val handle = job.invokeOnCompletion { cause -> if (cause != null) locked { end(state) } }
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
    state.traceId = ambient?.traceId ?: newTraceId()
    val spanId = ambient?.spanId ?: newSpanId()
    state
      .stackFor(branchKey(context))
      .addLast(SpanRecord(spanId, INVOCATION_KIND, operationId = null, parentSpanId = null))
  }

  private fun findSpanRecord(context: InvocationContext, spanId: String): SpanRecord? = locked {
    findState(context)?.stacksByBranch?.values?.firstNotNullOfOrNull { stack ->
      stack.lastOrNull { it.spanId == spanId }
    }
  }

  private fun InvocationState.stackFor(branch: String): ArrayDeque<SpanRecord> {
    return stacksByBranch.getOrPut(branch) { ArrayDeque() }
  }

  // Forgets the agent spans of the contexts that are garbage collected.
  private fun InvocationState.forgetCollectedAgentContexts() {
    while (true) {
      val collected = collectedAgentContexts.poll() ?: break
      agentSpans.remove(collected)
    }
  }

  // Pops the newest span of [kind] on [branch] or an enclosing branch, with every span above it.
  private fun InvocationState.unwindKind(branch: String, kind: String): RecordData? {
    for (stack in branchChain(branch)) {
      val index = stack.indexOfLast { it.kind == kind }
      if (index < 0) continue
      val record = stack[index]
      while (stack.size > index) stack.removeLast()
      return record.toRecordData()
    }
    logger.debug { "No span of kind '$kind' to unwind." }
    return null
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

    /**
     * Returns the UUID of an invocation id that a runner minted, else a UUID derived from the id.
     *
     * A row logged outside a tracked run thus still has the 32 hex digits of a W3C trace id.
     */
    private fun fallbackTraceId(invocationId: String): String {
      val hex = invocationId.removePrefix(MINTED_INVOCATION_ID_PREFIX).replace("-", "")
      // All zeros is no valid trace id, so such an invocation id gets a derived UUID.
      if (
        hex.length == TRACE_ID_HEX_CHARS &&
          hex.all { HexFormat.isHexDigit(it.code) } &&
          hex.any { it != '0' }
      ) {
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
