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

package com.google.adk.kt.agents

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.ValueCoercer
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.ArtifactVersion
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.auth.signInConfig
import com.google.adk.kt.auth.storedCredential
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.memory.MemoryEntry
import com.google.adk.kt.memory.MemoryService
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.State
import com.google.adk.kt.telemetry.TelemetryContextElement
import com.google.adk.kt.tools.ReadonlyToolContext
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.workflow.BranchPath
import com.google.adk.kt.workflow.DynamicNodeFailedException
import com.google.adk.kt.workflow.EventSink
import com.google.adk.kt.workflow.FunctionNode
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeExecutionFailure
import com.google.adk.kt.workflow.NodeInterruptedException
import com.google.adk.kt.workflow.NodeRunner
import com.google.adk.kt.workflow.OutputState
import com.google.adk.kt.workflow.ReplaySequence
import com.google.adk.kt.workflow.ResumeScan
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.UnsupportedWorkflowException
import com.google.adk.kt.workflow.ValueCodec
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.followHandoffs
import com.google.adk.kt.workflow.isStandaloneRun
import com.google.adk.kt.workflow.requireJsonForm
import com.google.adk.kt.workflow.scheduledInvocationContext
import com.google.adk.kt.workflow.schemaForm
import com.google.adk.kt.workflow.unwrapParallel
import com.google.adk.kt.workflow.validateInput
import com.google.adk.kt.workflow.validateNodeName
import com.google.adk.kt.workflow.validateRunId
import com.google.errorprone.annotations.CanIgnoreReturnValue
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.Volatile
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Execution context passed to agent callbacks, model callbacks, tools, and workflow nodes during an
 * invocation.
 *
 * Provides read access to invocation metadata and session state, along with methods to record state
 * deltas, artifacts, and control-flow signals. Tool-specific operations such as
 * [requestConfirmation] require a [functionCallId], which is only populated during a tool call. The
 * node-only members (such as [output] and [routes]) throw [IllegalStateException] unless this
 * context was created for a workflow node or is the context of the tool a tool node runs, which
 * shares the node's activation; any other callback, model-callback, or tool context is not a node
 * activation and so has none of them.
 *
 * A context is created in one of two ways: the public constructor is used for callbacks and tools,
 * while the internal constructor is used for workflow node activations. A context from the public
 * constructor has no node execution state (such as [node] and [parent]), so its node-only members
 * throw. The internal constructor sets that state, and a tool node copies it onto its tool's
 * context.
 *
 * [CallbackContext] and [com.google.adk.kt.tools.ToolContext] are thin subclasses kept for backward
 * compatibility. Prefer [Context] in new code.
 *
 * This class is `open` only so those two subclasses can exist as distinct JVM types that Java
 * callers can reference. Every member is `final` so subclasses only forward constructor arguments
 * without changing behavior.
 *
 * @param toolConfirmation The tool confirmation of the current tool call.
 */
open class Context(
  val invocationContext: InvocationContext,
  actions: EventActions? = null,
  final override val functionCallId: String? = null,
  toolConfirmation: ToolConfirmation? = null,
  final override val eventId: String? = null,
) : ReadonlyContext, ReadonlyToolContext {

  /** The user's answer to the current tool call's, or node run's, confirmation request. */
  var toolConfirmation: ToolConfirmation? = toolConfirmation
    internal set

  /**
   * Creates the context of one node activation.
   *
   * The `node` and `eventSink` parameters have no counterpart on the public constructor, so this
   * constructor is what a call resolves to whenever they are supplied; that is why it needs no
   * separate marker to disambiguate it.
   *
   * @param eventSink Where this activation's events are sent; one workflow run shares a single
   *   sink.
   * @param actions Deltas this node accumulates, flushed onto the next event it emits.
   * @param useAsOutput Whether this node's output also serves as its parent's output.
   * @param childRunIds Per-name run-ID counters for this node's children.
   * @param childRuns Runs of this node's children, shared by concurrent calls and later attempts.
   */
  @OptIn(FrameworkInternalApi::class)
  internal constructor(
    invocationContext: InvocationContext,
    node: Node,
    eventSink: EventSink,
    parent: Context? = null,
    runId: String = "1",
    attemptCount: Int = 1,
    resumeInputs: Map<String, Any?> = emptyMap(),
    actions: EventActions = EventActions(),
    useAsOutput: Boolean = false,
    nodePath: String? = null,
    childRunIds: ChildRunIds = ChildRunIds(),
    childRuns: ChildRuns = ChildRuns(),
    isolationScope: String? = null,
  ) : this(invocationContext, actions) {
    this.parent = parent
    this.runId = runId
    this.attemptCount = attemptCount
    this.resumeInputs = resumeInputs
    val parentState = parent?.nodeState
    val resolvedNodePath = nodePath ?: buildNodePath(parentState?.nodePath, node.name, runId)
    val resolvedEventAuthor = parentState?.eventAuthor ?: ""
    val outputForAncestors =
      if (useAsOutput && parentState != null) {
        parentState.outputFor
      } else {
        emptyList()
      }
    this.nodeState =
      NodeExecutionState(
        node = node,
        eventSink = eventSink,
        nodePath = resolvedNodePath,
        eventAuthor = resolvedEventAuthor,
        outputParent = if (useAsOutput) parentState else null,
        outputForAncestors = outputForAncestors,
        childRunIds = childRunIds,
        childRuns = childRuns,
        // A root activation takes the invocation's scope.
        isolationScope =
          isolationScope
            ?: if (parentState != null) {
              parentState.isolationScope
            } else {
              invocationContext.frameworkData.isolationScope
            },
      )
  }

  /** The context of the node that scheduled this one, or null at the root or off-graph. */
  var parent: Context? = null
    private set

  /**
   * This activation's id within its node, counting from "1". It is a string because it forms the
   * `name@runId` segment of a node path. "1" off-graph.
   */
  var runId: String = "1"
    private set

  /** 1-based attempt number, which a retry increments. 1 off-graph. */
  var attemptCount: Int = 1
    private set

  /**
   * Answers to this node's interrupts, keyed by interrupt id. Empty off-graph. The tool a tool node
   * runs gets the node's answers, so the rerun tool can read the answer to its own request.
   */
  var resumeInputs: Map<String, Any?> = emptyMap()
    private set

  // Delegate ReadonlyContext members explicitly rather than using `by`, because Kotlin generates
  // delegated interface members as `open` and every member of this class must remain `final`.
  private val readonly = ReadonlyContextImpl(invocationContext)

  val agent: BaseAgent = invocationContext.agent

  final override val session: Session
    get() = readonly.session

  final override val runConfig: RunConfig?
    get() = readonly.runConfig

  final override val invocationId: String
    get() = readonly.invocationId

  final override val agentName: String
    get() = readonly.agentName

  final override val userId: String
    get() = readonly.userId

  final override val userContent: Content?
    get() = readonly.userContent

  final override val branch: String?
    get() = readonly.branch

  final override val artifactService: ArtifactService?
    get() = readonly.artifactService

  final override val memoryService: MemoryService?
    get() = readonly.memoryService

  final override suspend fun getEvents(
    currentInvocation: Boolean,
    currentBranch: Boolean,
  ): List<Event> = readonly.getEvents(currentInvocation, currentBranch)

  /**
   * The event actions for the current context, holding state deltas and control-flow signals to be
   * attached to emitted events.
   */
  var actions: EventActions = actions ?: EventActions()
    private set

  /** The same [EventActions] instance as [actions], under the property name used by callbacks. */
  val eventActions: EventActions
    get() = actions

  // A fresh committed-only readonly view, matching the pre-unification `ToolContext.context`. Not
  // `this`, so a caller reading `context.context.state` still sees committed session state only.
  final override val context: ReadonlyContext
    get() = invocationContext.toReadonlyContext()

  /** Per-invocation scratch data; see [ContextFrameworkData.callbackContextData]. */
  @FrameworkInternalApi
  val callbackContextData: MutableMap<String, Any>
    get() = invocationContext.frameworkData.callbackContextData

  /**
   * The delta-aware state of the current session: committed session state merged with pending
   * [actions] `stateDelta` writes, with removed keys filtered out.
   *
   * This map is read-only; modify state through [updateState].
   */
  final override val state: Map<String, Any>
    get() = buildMap {
      putAll(invocationContext.session.state.toMap())
      putAll(actions.stateDelta)
      values.removeAll { it == State.REMOVED }
    }

  /**
   * Records a state change in [actions] `stateDelta` (copy-on-write) so it appears in [state] and
   * flushes on the next event. [State.TEMP_PREFIX] keys are never stored. Under a node's state
   * schema, a key without a colon must be declared and its value must fit and have a JSON form with
   * finite numbers, unless the value is [State.REMOVED] or an [AuthCredential] under an undeclared
   * key; the checked value is stored in the JSON form a reloaded session reads back, and a typed
   * credential stays typed.
   *
   * Prefer [updateStateTyped] and [readStateTyped]. Outside a state schema, this method stores
   * [value] as is without converting it to its JSON form, so after a persistent session service
   * reloads the session, the value can be read back as a different type, such as a `Long` for an
   * `Int` or a `Map` for a class.
   *
   * @throws IllegalArgumentException under a state schema, if [key] is not declared, or [value]
   *   does not fit, has no JSON form or holds a non-finite number.
   */
  fun updateState(key: String, value: Any) {
    val stored = effectiveStateSchema?.let { validateStateEntry(it, key, value) } ?: value
    actions = actions.copy(stateDelta = (actions.stateDelta + (key to stored)).toMutableMap())
  }

  /**
   * Stores [value] under [key] in the JSON form of [T]'s serializer, so [readStateTyped] reads it
   * back as a [T], live and after a persistent session service reloads the session. [State.REMOVED]
   * removes [key]. Credentials are not stored here: save one with a `CredentialService`, and read
   * one the app sent back with [getAuthResponse]. From Java, use `TypedStates.update`.
   *
   * @throws IllegalArgumentException if [T] has no serializer, [value] has no JSON form, holds a
   *   non-finite number, or is or holds a typed [AuthCredential], [AuthConfig] or [Secret] (inside
   *   a class, one that carries a secret), or as [updateState] does under a state schema.
   */
  // typeOf<T>() is a compiler intrinsic and does not require kotlin-reflect.
  @Suppress("KotlinReflectNeeded")
  inline fun <reified T : Any> updateStateTyped(key: String, value: T) {
    updateState(key, encodeStateValue(value, key, typeOf<T>()))
  }

  /**
   * Returns the state value under [key] read as a [T], or `null` if there is none. It reads what
   * [updateStateTyped] stored and plain values such as maps, converting as a workflow node input
   * does, so it returns the same [T] live and after a persistent session service reloads the
   * session. From Java, use `TypedStates.read`. Only typed credential objects are rejected: a
   * credential that a persistent session service reloaded as plain JSON reads like any other map.
   *
   * @throws IllegalArgumentException if [T] is a credential type, or a value is stored and does not
   *   convert to [T], including when [T] has no serializer or the value holds a typed credential.
   */
  // typeOf<T>() is a compiler intrinsic and does not require kotlin-reflect.
  @Suppress("KotlinReflectNeeded")
  inline fun <reified T> readStateTyped(key: String): T? =
    decodeStateValue(rawStateValue(key), key, typeOf<T>()) as T?

  /**
   * The pending write under [key], else the committed value, read without merging the whole state;
   * can be [State.REMOVED].
   */
  @PublishedApi
  internal fun rawStateValue(key: String): Any? =
    actions.stateDelta[key] ?: invocationContext.session.state[key]

  /**
   * Checks every entry of [delta] against the state schema in force here, if there is one. Returns
   * [delta] itself when every checked value is the same object, otherwise a new map of the checked
   * values, so a value the schema checks never shares a list or map with the caller.
   */
  internal fun checkedStateDelta(delta: MutableMap<String, Any>): MutableMap<String, Any> {
    val schema = effectiveStateSchema ?: return delta
    val checked =
      delta.mapValuesTo(concurrentMutableMapOf()) { (key, value) ->
        validateStateEntry(schema, key, value)
      }
    return if (checked.all { (key, value) -> value === delta[key] }) delta else checked
  }

  /**
   * Checks one state write against [schema] and returns the value to store, in [storedForm]. Keys
   * containing a colon, [State.REMOVED], and [AuthCredential] values under undeclared keys pass
   * unchecked, so ADK's scoped state and credential stores work under a state schema.
   */
  @OptIn(ExperimentalAuthApi::class)
  private fun validateStateEntry(schema: Schema, key: String, value: Any): Any {
    if (':' in key || value === State.REMOVED) return value
    val propertySchema = schema.properties?.get(key)
    if (propertySchema == null && value is AuthCredential) return value
    val declared =
      requireNotNull(propertySchema) {
        "validation error: state key '$key' is not declared in the state schema."
      }
    val checked =
      ValueCoercer.coerceValue(value, declared, "state key '$key'", fillDefaults = false)
        .getOrThrow()
    return requireNotNull(storedForm(key, checked)) {
      "validation error: state key '$key' is null."
    }
  }

  /**
   * Returns [value] in the JSON form a reloaded session reads back, except that a typed credential
   * stays typed, so that redacting output such as `adkJson` still hides its secrets.
   */
  @OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class)
  private fun storedForm(key: String, value: Any?): Any? =
    when (value) {
      is AuthCredential,
      is AuthConfig,
      is Secret -> value
      is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to storedForm(key, v) }
      is List<*> -> value.map { storedForm(key, it) }
      else -> {
        val element =
          anyToJsonElement(value) { unsupported ->
            val type = unsupported::class.simpleName?.let { "type $it" } ?: "an unnamed type"
            throw IllegalArgumentException(
              "validation error: state key '$key' holds a value of $type, which has no JSON form."
            )
          }
        require(SchemaUtils.isStrictJson(element)) {
          "validation error: state key '$key' holds a value that is not strict JSON, such as a " +
            "non-finite number."
        }
        jsonElementToAny(element)
      }
    }

  /**
   * The state schema in force here: this node's own [Node.stateSchema], or the nearest ancestor's.
   * Off-graph it is null, so a callback or a model-called tool validates nothing.
   */
  internal val effectiveStateSchema: Schema?
    get() {
      val ns = nodeState ?: return null
      return ns.node.stateSchema ?: parent?.effectiveStateSchema
    }

  /**
   * Merges the given event actions into the current event actions, replacing [actions] with the
   * merged result, after checking their state delta against the state schema in force here, as
   * [updateState] does. Any reference to [actions] taken before the merge will not receive
   * subsequent writes.
   *
   * @throws IllegalArgumentException under a state schema, if a state delta key is not declared, or
   *   its value does not fit, has no JSON form or holds a non-finite number.
   */
  fun mergeEventActions(actions: EventActions) {
    val checked = actions.copy(stateDelta = checkedStateDelta(actions.stateDelta))
    this.actions = this.actions.mergeWith(checked)
  }

  /**
   * Sets this node's [output] to [value]'s JSON form under [T]'s serializer, or to a `Content` as
   * it is, so a successor typed [T] reads it back, live and after a session reload. Can be called
   * at most once per activation, and drops [value] if [runNode] already delegated output to a child
   * with `useAsOutput`. Use it from a custom node for a typed value, since emitting that value
   * directly fails the node.
   *
   * @throws IllegalArgumentException if [T] has no serializer or [value] has no JSON form, an
   *   `Event` included.
   * @throws IllegalStateException if an output was already produced, or if called from a `node {}`
   *   body, whose return value is its output.
   */
  // typeOf<T>() is a compiler intrinsic and does not require kotlin-reflect.
  @Suppress("KotlinReflectNeeded")
  inline fun <reified T : Any> setOutput(value: T) {
    setEncodedOutput(value, typeOf<T>())
  }

  @PublishedApi
  internal fun setEncodedOutput(value: Any, kType: KType) {
    val ns = requireNodeState()
    val node = ns.node
    check(node !is FunctionNode<*, *>) {
      "node '${node.name}' called setOutput; return the value instead."
    }
    val output = ValueCodec<Any?>(kType).schemaForm(value, "output of node '${node.name}'")
    requireJsonForm(output, node.name)
    ns.produceOutput(output)
  }

  /**
   * Requests the current LLM agent to stop after the current step completes.
   *
   * Scope is exactly this LLM agent: the per-step loop in [LlmAgent.executeTurns] exits after the
   * current step, and this agent's remaining after-agent callbacks (the checks at the end of
   * [BaseAgent.runAsync]) are skipped.
   *
   * The flag does NOT propagate to any other agent. Enclosing workflow agents ([SequentialAgent],
   * [LoopAgent], [ParallelAgent]) do not read [InvocationContext.isEndOfInvocation], and each child
   * agent runs under its own context copy produced by `InvocationContext.forAgent(...)` /
   * branching, so the mutation never reaches the parent's context. In `Sequential[A, B]`, a
   * callback or tool in `A` calling `endInvocation()` still lets `B` run. This matches Python ADK
   * (`sequential_agent.py:91-99`, `loop_agent.py:113-122`, per-agent context copy in
   * `base_agent.py:433`) and Java ADK (`LoopAgent.java:146` -> `takeUntil(hasEscalateAction)`,
   * per-agent `toBuilder()` in `InvocationContext.java:270`). To break out of a [LoopAgent], set
   * `EventActions.escalate = true` instead.
   *
   * Mirrors Python ADK's `callback_context._invocation_context.end_invocation = True` and Java
   * ADK's `EventActions.setEndInvocation(true)` / `setEndOfAgent(true)`. Tools may equivalently set
   * `actions.endOfAgent = true`; both paths cause [LlmAgent.executeTurns] to exit after the current
   * step.
   */
  fun endInvocation() {
    invocationContext.isEndOfInvocation = true
  }

  /**
   * Lists the filenames of the artifacts attached to the current session. Returns an empty list if
   * no artifact service is configured.
   */
  final override suspend fun listArtifacts(): List<String> {
    val service = invocationContext.artifactService ?: return emptyList()
    return service.listArtifactKeys(invocationContext.session.key)
  }

  /**
   * Loads an artifact attached to the current session by [name]. Returns `null` if no artifact
   * service is configured or the artifact is not found.
   *
   * @param version the version to load, or `null` for the latest.
   */
  final override suspend fun loadArtifact(name: String, version: Int?): Part? {
    val service = invocationContext.artifactService ?: return null
    return service.loadArtifact(invocationContext.session.key, name, version)
  }

  /**
   * Saves [artifact] under [name] in the current session, records the new version in [actions]'
   * `artifactDelta`, and returns the saved version number.
   *
   * @throws IllegalStateException if the invocation has no artifact service configured.
   */
  suspend fun saveArtifact(name: String, artifact: Part): Int {
    val version =
      requireArtifactService().saveArtifact(invocationContext.session.key, name, artifact)
    actions.artifactDelta[name] = version
    return version
  }

  /**
   * Saves [artifact] under [name] with [customMetadata], as the two-argument [saveArtifact] does.
   * The metadata is stored only if the artifact service supports it; see [ArtifactService].
   *
   * @throws IllegalStateException if the invocation has no artifact service configured.
   */
  suspend fun saveArtifact(name: String, artifact: Part, customMetadata: Map<String, Any?>): Int {
    val version =
      requireArtifactService()
        .saveArtifact(invocationContext.session.key, name, artifact, customMetadata)
    actions.artifactDelta[name] = version
    return version
  }

  /**
   * Gets the metadata of one version of an artifact attached to the current session, such as its
   * custom metadata and creation time. Returns `null` if no artifact service is configured or the
   * artifact or version is not found.
   *
   * A session rewind marks an artifact absent by saving an empty version without custom metadata.
   * This method returns that version, although [loadArtifact] returns `null` for it with the
   * built-in services.
   *
   * @param version the version to get, or `null` for the latest.
   * @throws UnsupportedOperationException if the artifact service does not support version
   *   metadata.
   */
  final override suspend fun getArtifactVersion(name: String, version: Int?): ArtifactVersion? {
    val service = invocationContext.artifactService ?: return null
    return service.getArtifactVersion(invocationContext.session.key, name, version)
  }

  private fun requireArtifactService(): ArtifactService =
    checkNotNull(invocationContext.artifactService) {
      "artifactService not configured on invocation; cannot save an artifact."
    }

  /**
   * Triggers memory generation for the current session.
   *
   * This saves the current session's events to the memory service, so the agent can recall
   * information from past interactions.
   *
   * @throws IllegalStateException if no memory service is configured on the invocation.
   */
  suspend fun addSessionToMemory() {
    val memoryService =
      invocationContext.memoryService
        ?: throw IllegalStateException(
          "Cannot add session to memory: memory service is not available."
        )
    memoryService.addSessionToMemory(invocationContext.session)
  }

  /**
   * Adds an explicit list of [events] to the memory service, scoped to the current session's
   * app/user/session ids.
   *
   * Unlike [addSessionToMemory], this persists only the given events (e.g. the latest turn) as an
   * incremental update rather than re-ingesting the full session.
   *
   * @param events The events to add to memory.
   * @param customMetadata Optional metadata forwarded to the configured memory service. Supported
   *   keys are implementation-specific.
   * @throws IllegalStateException if no memory service is configured on the invocation.
   */
  suspend fun addEventsToMemory(events: List<Event>, customMetadata: Map<String, Any?>? = null) {
    val memoryService =
      invocationContext.memoryService
        ?: throw IllegalStateException(
          "Cannot add events to memory: memory service is not available."
        )
    val session = invocationContext.session
    memoryService.addEventsToMemory(
      appName = session.key.appName,
      userId = session.key.userId,
      events = events,
      sessionId = session.key.id,
      customMetadata = customMetadata,
    )
  }

  /**
   * Adds explicit [memories] directly to the memory service, scoped to the current session's
   * app/user ids.
   *
   * This is for memory services that support direct memory writes, in addition to the event-based
   * generation done by [addSessionToMemory] / [addEventsToMemory].
   *
   * @param memories Explicit memory items to add.
   * @param customMetadata Optional metadata forwarded to the configured memory service. Supported
   *   keys are implementation-specific.
   * @throws IllegalStateException if no memory service is configured on the invocation.
   */
  suspend fun addMemory(memories: List<MemoryEntry>, customMetadata: Map<String, Any?>? = null) {
    val memoryService =
      invocationContext.memoryService
        ?: throw IllegalStateException("Cannot add memory: memory service is not available.")
    val session = invocationContext.session
    memoryService.addMemory(
      appName = session.key.appName,
      userId = session.key.userId,
      memories = memories,
      customMetadata = customMetadata,
    )
  }

  /**
   * Requests confirmation for the current tool call. Only a tool call has a [functionCallId], so
   * this can only be called in a tool context.
   *
   * @param hint A hint to the user on how to confirm the tool call.
   * @param payload The payload used to confirm the tool call.
   * @throws IllegalStateException if [functionCallId] is not set.
   */
  fun requestConfirmation(hint: String? = null, payload: Any? = null) {
    if (functionCallId == null) {
      throw IllegalStateException("functionCallId is not set.")
    }
    actions.requestedToolConfirmations[functionCallId] =
      ToolConfirmation(hint = hint, confirmed = false, payload = payload)
  }

  /**
   * Asks the app for the credential [authConfig] describes: when the model called the tool on a
   * turn-based run, the next event carries a sign-in request for it. A tool re-run after the app
   * answers asks for nothing, so a tool still without a credential reports that to the model rather
   * than asking again. Only a tool call has a [functionCallId], so this can only be called in a
   * tool context.
   *
   * @throws IllegalStateException if [functionCallId] is not set.
   * @throws IllegalArgumentException if an OAuth2 or OpenID Connect [authConfig] can't produce an
   *   authorization URL, as when it has no OAuth2 raw credential or client ID, asks for a code
   *   challenge method other than S256, or has only a discovery URL.
   */
  @ExperimentalAuthApi
  fun requestCredential(authConfig: AuthConfig) {
    val callId = checkNotNull(functionCallId) { "functionCallId is not set." }
    actions.requestedAuthConfigs[callId] = authConfig.signInConfig()
  }

  /**
   * Returns the credential the app sent back for [authConfig], or null if there is none yet. It is
   * read from [state] under the config's `temp:` key, then under its plain key, skipping a
   * malformed value. When [authConfig] has an OAuth2 raw credential, its client ID and secret
   * replace the stored ones; an OAuth2 authorization code is returned as is, not exchanged for a
   * token.
   */
  @ExperimentalAuthApi
  suspend fun getAuthResponse(authConfig: AuthConfig): AuthCredential? {
    // Suspends so that exchanging an authorization code for a token needs no API change.
    return authConfig.storedCredential(state)
  }

  /**
   * The live run that started this tool call's stream, set while that stream runs; null otherwise.
   */
  @Volatile internal var liveInputSource: LiveStreamingTools? = null

  /**
   * The user turn carrying this single-turn node's input when its turn ended in a handoff, which
   * the handoff puts back in the session while its targets run. A resumed turn injects none.
   */
  internal var handoffInput: Event? = null

  /**
   * Every [LiveRequest] the live run takes off its queue, caller input and tool answers alike,
   * including this tool's own, from when this flow is collected. The stream's first collection also
   * gets what the run took since the tool returned the stream, its own pending answer included,
   * unless that was over 1000 requests or 1 MiB of media and text. Each collection gets its own
   * buffered copy, which ends when the queue closes, the run ends, or this call's stream ends or is
   * stopped; it is empty unless collected while the [Flow] a streaming tool returns in a live run
   * is running, so callbacks and workflow nodes always see it empty.
   */
  val liveRequests: Flow<LiveRequest>
    get() = flow { liveInputSource?.let { emitAll(it.requests(this@Context)) } }

  /** The node this context is an activation of. */
  val node: Node
    get() = requireNodeState().node

  /** This activation's path: `name@runId` segments joined by `/`, rooted at the outermost node. */
  val nodePath: String
    get() = requireNodeState().nodePath

  /** The author stamped on events this node emits. */
  var eventAuthor: String
    get() = requireNodeState().eventAuthor
    set(value) {
      requireNodeState().eventAuthor = value
    }

  /**
   * The node's output value, or `null` if none was produced. Unlike Python's public `ctx.output`
   * setter, and like Go, node code cannot assign it: a `node {}` body outputs by returning a value,
   * a custom node by emitting one or calling [setOutput], and either can hand it to a child with
   * [runNode]'s `useAsOutput`.
   */
  var output: Any?
    get() = requireNodeState().output
    internal set(value) {
      requireNodeState().produceOutput(value)
    }

  /** Whether an output has been produced, by this node or by a `useAsOutput` delegate. */
  val hasProducedOutput: Boolean
    get() = requireNodeState().hasProducedOutput

  /** The routes this node selected, read by the scheduler to pick the outgoing edges. */
  var routes: List<Route>?
    get() = requireNodeState().selectedRoutes
    set(value) {
      requireNodeState().selectRoutes(value)
    }

  /** Interrupt IDs this node activation is waiting on. */
  val interruptIds: Set<String>
    get() = requireNodeState().interruptIds.toSet()

  /**
   * The scope that limits which session events an agent in this activation sees, or null when
   * unscoped. Inherited from the parent unless the node was started with an override.
   */
  internal val isolationScope: String?
    get() = requireNodeState().isolationScope

  /**
   * Returns the context for the tool that a tool node runs in this activation. As in ADK Python,
   * the tool shares the activation, so its [runNode] children are this node's children, and the
   * invocation context, so its [endInvocation] ends the invocation; it keeps its own [actions], so
   * the node can pick which of them to keep.
   */
  internal fun toolContextForNode(
    functionCallId: String,
    toolConfirmation: ToolConfirmation?,
  ): ToolContext {
    val toolContext =
      ToolContext(
        invocationContext,
        functionCallId = functionCallId,
        toolConfirmation = toolConfirmation,
      )
    val shared: Context = toolContext
    shared.nodeState = requireNodeState()
    shared.parent = parent
    shared.runId = runId
    shared.attemptCount = attemptCount
    shared.resumeInputs = resumeInputs
    return toolContext
  }

  /**
   * Executes [node] under the caller's node path and returns its output. In a node activation, when
   * [node] is an agent that hands off with `transfer_to_agent`, the handoffs are followed and the
   * last agent's output is returned.
   *
   * Child events are recorded under `<callerNodePath>/<node.name>@<runId>`. A tool of an agent run
   * live as `App(rootNode = agent)` has no node path, so its child is recorded at the top level, or
   * under its ancestor agents if [node] is a sub-agent. If [node] fails, this call throws
   * [DynamicNodeFailedException], which retries a calling node per its retry policy (matched
   * against the child's unwrapped [DynamicNodeFailedException.error]) or fails it unless caught. If
   * [node] pauses for input in a node activation, this call throws an internal [Throwable] that is
   * not an [Exception], so the runtime can mark this node as waiting; do not catch it with
   * `runCatching` or `catch (t: Throwable)`. Outside a node activation, as from a tool a model
   * calls, a pause fails the call instead: a request for input, such as a long-running tool call,
   * throws [DynamicNodeFailedException] whose `error` is an [IllegalStateException], and a child
   * left waiting, such as a task agent that asks the user something, throws
   * [IllegalStateException]. A [Workflow] child whose task step waits on the user still returns,
   * without an output, until tools can pause. A tool that a tool node runs is in that node's
   * activation. Outside a node activation, [node] runs turn-based even in a live run, since the
   * run's live input has one reader.
   *
   * Java callers use `InteropContextView.of(context).runNode`, which returns a `CompletableFuture`,
   * or `runNodeBlocking` in a Java `FunctionNode` body.
   *
   * @param node Child node to execute.
   * @param nodeInput Input passed to [node], or `null` if none.
   * @param runId Explicit run ID for [node]: at least one non-digit, and no `'/'`, `'@'`, or `'.'`.
   *   A child that already recorded an output under the same ID, in this activation, an earlier
   *   attempt, or an earlier turn, returns it without running again; one that finished without an
   *   output may run again. On resume, a replayed child returns only after the sibling children
   *   that first finished or paused before it. When `null` or empty, the child gets the next number
   *   for its name, which follows call order, so concurrent children need explicit IDs. A retry
   *   after an uncaught [DynamicNodeFailedException] rewinds auto-generated IDs to the start of the
   *   failed attempt so finished children replay; a retry after any other exception keeps counting.
   *   Outside a node activation, any path-safe ID is allowed, the default is `"1"`, and only
   *   finished steps inside a [Workflow] child are replayed. When a confirmation or credential
   *   request runs the tool again, [node] runs again.
   * @param useAsOutput When `true`, delegates this node's output to [node]. The first output this
   *   node produces afterwards (such as returning [node]'s result) is dropped, even if [node]
   *   produces none. A second output fails this node. The claim is released only if [node] fails
   *   before emitting an output, so a caller that catches the failure may fall back to its own
   *   output. Once [node] has emitted, its output is this node's output and successors receive it.
   *   A `node {}` outputs it encoded under its output type, as if it had returned it, and fails if
   *   it does not decode. Ignored outside a node activation.
   * @param useSubBranch When `true`, runs [node] on a sub-branch `<branch>.<node.name>@<runId>`.
   * @param overrideBranch Branch for [node] to run on instead of this node's branch.
   * @param overrideIsolationScope Isolation scope for [node] to run in instead of this node's
   *   scope. When `null`, an [AgentMode.TASK] child runs in a scope named by its own node path.
   * @param raiseOnWait When `true` and [node] is a [Workflow] or sets [Node.waitForOutput] but
   *   finishes without an output, aborts this node's run like an interrupt, without recording one:
   *   this node completes with any output it already produced, or else waits only if it sets
   *   [Node.waitForOutput]. After a handoff to another agent, the last agent is checked instead,
   *   unless [node] is single-turn or the last agent is another [LlmAgent] (neither counts as
   *   waiting).
   * @throws IllegalStateException if this node does not set `rerunOnResume = true`, if this node
   *   already produced or delegated its output and [useAsOutput] is `true`, or, outside a node
   *   activation, if the invocation is not on the node path, which needs an [LlmAgent] run as
   *   `App(rootNode = agent)` or inside a [Workflow], if [node] requests a handoff, if [node] is
   *   left waiting, or if [raiseOnWait] aborts.
   * @throws IllegalArgumentException if [node]'s name or [runId] is invalid, if [nodeInput] fails
   *   [node]'s input schema, or if a handoff can't be followed: a node that is not an agent
   *   requests one, or an agent requests one to itself, to an agent its transfer flags forbid, to a
   *   task or single-turn agent, or to an agent that is not its child, parent or peer. A
   *   [node][com.google.adk.kt.workflow.node] child's input check throws
   *   [NodeInputValidationException][com.google.adk.kt.workflow.NodeInputValidationException]
   *   instead. A [parallelNode][com.google.adk.kt.workflow.parallelNode] checks each item instead,
   *   and a rejected item fails it.
   * @throws DynamicNodeFailedException if [node] fails, or, outside a node activation, requests
   *   input or hands off out of [node]; its `error` is the child's failure.
   * @throws com.google.adk.kt.workflow.NodeExecutionException named `WorkflowInvariantException`
   *   if, on resume, [node] waits over 15 seconds for nodes or children recorded ahead of it.
   */
  @CanIgnoreReturnValue
  suspend fun runNode(
    node: Node,
    nodeInput: Any? = null,
    runId: String? = null,
    useAsOutput: Boolean = false,
    useSubBranch: Boolean = false,
    overrideBranch: String? = null,
    overrideIsolationScope: String? = null,
    raiseOnWait: Boolean = false,
  ): Any? {
    // Outside a node activation there is no node to re-run and no auto-numbered child.
    val ns =
      nodeState
        ?: return runStandaloneNode(
          node,
          nodeInput,
          runId,
          useSubBranch,
          overrideBranch,
          overrideIsolationScope,
          raiseOnWait,
        )
    check(ns.node.rerunOnResume) {
      "Node '${ns.node.name}' must set rerunOnResume = true to call runNode: a dynamically" +
        " dispatched child may be interrupted, and the workflow re-runs the caller on resume to" +
        " collect the child's output."
    }
    require(runId.isNullOrEmpty() || runId.any { !it.isDigit() }) {
      "runId \"$runId\" for node '${node.name}' must contain a non-digit character so it cannot" +
        " collide with auto-generated IDs."
    }
    return runNodeUnchecked(
      node,
      nodeInput,
      runId,
      useAsOutput = useAsOutput,
      useSubBranch = useSubBranch,
      overrideBranch = overrideBranch,
      overrideIsolationScope = overrideIsolationScope,
      raiseOnWait = raiseOnWait,
    )
  }

  /**
   * Runs [node] without the caller-policy checks of [runNode]: the caller need not set
   * [Node.rerunOnResume], and [runId] may be all digits. [node]'s name and [runId] are still
   * validated for path safety. [toolCall] is the tool call that runs [node], if any.
   */
  @CanIgnoreReturnValue
  internal suspend fun runNodeUnchecked(
    node: Node,
    nodeInput: Any? = null,
    runId: String? = null,
    useAsOutput: Boolean = false,
    useSubBranch: Boolean = false,
    overrideBranch: String? = null,
    overrideIsolationScope: String? = null,
    raiseOnWait: Boolean = false,
    toolCall: ToolContext? = null,
  ): Any? {
    val ns = requireNodeState()
    // A workflow takes its output from its terminal node, so it never claims a child's.
    val delegatesOutput = useAsOutput && ns.node !is Workflow
    if (delegatesOutput) ns.claimOutputDelegation()

    // A child that fails before emitting releases the claim, so a caller that catches the failure
    // can still produce its own output.
    val childContext =
      try {
        runNodeForContext(
          node,
          nodeInput,
          runId,
          useAsOutput = useAsOutput,
          useSubBranch = useSubBranch,
          overrideBranch = overrideBranch,
          overrideIsolationScope = overrideIsolationScope,
          toolCall = toolCall,
        )
      } catch (e: Exception) {
        if (delegatesOutput) ns.releaseOutputDelegation()
        throw e
      }
    val childState = childContext.requireNodeState()
    if (childContext.actions.skipSummarization) actions.skipSummarization = true
    // A failed child fails this node with the child's error and node path.
    childState.failure?.let {
      if (delegatesOutput) ns.releaseOutputDelegation()
      throw DynamicNodeFailedException(it.cause, it.nodePath)
    }
    // raiseOnWait: a child left without its output, or a handoff target paused on a task, waits.
    val aborted = raiseOnWait && (leftWaiting(node, childContext) || childState.isPaused)
    if (childState.interruptIds.isNotEmpty() || aborted) {
      // A paused child pauses this node; the workflow re-runs it on resume to collect the output.
      ns.addInterruptIds(childState.interruptIds)
      throw NodeInterruptedException()
    }
    // A delegate's output not yet emitted for this activation, such as a replay, is emitted here.
    val output = childState.output
    if (delegatesOutput && output != null && !ns.hasEmittedOutput) {
      ns.adoptReplayedOutput(output)
    }
    return childState.output
  }

  /**
   * Runs [node] as a child activation and returns its [Context], replaying a completed or waiting
   * child on resume. If [node] requests a `transfer_to_agent` handoff, follows the transfer loop
   * and returns the final agent's [Context]. Calls with the same run ID share one run, handoffs
   * included.
   */
  internal suspend fun runNodeForContext(
    node: Node,
    nodeInput: Any? = null,
    runId: String? = null,
    useAsOutput: Boolean = false,
    useSubBranch: Boolean = false,
    overrideBranch: String? = null,
    overrideIsolationScope: String? = null,
    toolCall: ToolContext? = null,
  ): Context {
    // A dispatched child is not in the static graph that Workflow validates, so check it here.
    validateNodeName(node.name)
    val ns = requireNodeState()
    val id =
      if (runId.isNullOrEmpty()) {
        ns.nextChildRunId(node.name)
      } else {
        validateRunId(runId, node.name)
        runId
      }
    val childKey = BranchPath.segment(node.name, id)
    // Input validation runs in the caller so a rejected input fails this node.
    val input = node.validateInput(nodeInput)
    // One run per child: concurrent calls and later attempts of this node share its outcome.
    val run = CompletableDeferred<Context>()
    while (true) {
      val shared = ns.childRuns.claim(childKey, run) ?: break
      try {
        return shared.await()
      } catch (e: CancellationException) {
        // The run's first caller was cancelled; a caller that is still active runs the child.
        currentCoroutineContext().ensureActive()
      }
    }
    try {
      // The path [node] runs at lets a resumed run find its own events before a held call event.
      val toolCallRun =
        toolCall?.functionCallId?.let { callId ->
          val runPath = buildNodePath(nodePath, node.name, id)
          NodeRunner.startToolCallRun(toolCall.invocationContext, callId, runPath)
        }
      val first =
        runDispatchedChild(
          node,
          input,
          id,
          useAsOutput,
          useSubBranch,
          overrideBranch,
          overrideIsolationScope,
          toolCallRun = toolCallRun,
        )
      val childContext =
        followTransfers(
          node,
          first,
          useAsOutput,
          useSubBranch,
          overrideBranch,
          overrideIsolationScope,
          toolCallRun,
        )
      if (!currentCoroutineContext().isActive) {
        // The child swallowed this node's cancellation and did not finish, so waiters run it.
        ns.childRuns.release(childKey, run)
        run.cancel()
        return childContext
      }
      // The first hop decides, so a handoff to a target still waiting for output keeps the run.
      if (!first.keepsItsRun() || childContext.requireNodeState().failure != null) {
        ns.childRuns.release(childKey, run)
      }
      run.complete(childContext)
      return childContext
    } catch (e: Throwable) {
      ns.childRuns.release(childKey, run)
      run.completeExceptionally(e)
      throw e
    }
  }

  /**
   * Runs the graph node [node] for the workflow scheduler, which already checked it against history
   * and worked out its [resumeInputs], then follows any `transfer_to_agent` handoff it requests and
   * returns the context of the agent that ends the loop. If [firstHop] is set, it is a finished run
   * of [node] with a recorded transfer: [node] does not run again, and the loop starts from that
   * transfer. [node] validates its own input.
   */
  internal suspend fun runGraphNode(
    node: Node,
    nodeInput: Any?,
    runId: String,
    useAsOutput: Boolean,
    useSubBranch: Boolean,
    overrideBranch: String?,
    overrideIsolationScope: String?,
    resumeInputs: Map<String, Any?>,
    openInterrupts: Set<String>,
    firstHop: Context?,
  ): Context {
    val first =
      firstHop
        ?: runChild(
          node,
          nodeInput,
          runId,
          useAsOutput,
          useSubBranch,
          overrideBranch,
          overrideIsolationScope,
          resumeInputs = resumeInputs,
          openInterrupts = openInterrupts,
          validateInput = true,
        )
    // As in ADK Python, the node's step ends before its handoff runs, so it gives up its place.
    replaySequence().advance(BranchPath.segment(node.name, runId))
    return followTransfers(
      node,
      first,
      useAsOutput,
      useSubBranch,
      overrideBranch,
      overrideIsolationScope,
    )
  }

  /**
   * Follows the `transfer_to_agent` handoffs that [first], a run of [node] under this activation,
   * requests, and returns the context of the agent that ends the loop. The agents it hands off to
   * stay in [toolCallRun], or else in the run this node is in, if any.
   */
  @OptIn(FrameworkInternalApi::class)
  private suspend fun followTransfers(
    node: Node,
    first: Context,
    useAsOutput: Boolean,
    useSubBranch: Boolean,
    overrideBranch: String?,
    overrideIsolationScope: String?,
    toolCallRun: ToolCallRun? = null,
  ): Context {
    // A single-turn node's targets reply for it, as ADK Python runs them inline in its turn.
    val singleTurn = asSingleTurnAgent(node)
    val root = generateSequence(this) { it.parent }.last()
    // In a live run they also run turn-based, and so does any hop from inside such a target, though
    // the run above it is live.
    val turnBased =
      root.invocationContext.liveRun != null &&
        (singleTurn != null || invocationContext.liveRun == null)
    // A hop from a node inside a tool call's run stays in that run, even if its parent is not.
    val hopRun = toolCallRun ?: invocationContext.frameworkData.toolCallRun
    return followHandoffs(node, first, parent = this) { agent, parent ->
      if (parent == null && root.requireNodeState().eventSink.isStandaloneRun) {
        // As ADK Python caps a handoff at the tool that ran the node, it can't leave this run.
        throw UnsupportedWorkflowException(
          "Agent '${agent.name}' is outside the node a tool ran, and a run outside a node" +
            " activation cannot follow handoffs out of it yet."
        )
      }
      if (parent == null) {
        // The top-level run checks the name as the root loop does, so a dotted root may run.
        NodeRunner.runAtTopLevel(
          agent,
          root,
          handoffOutputOf = singleTurn,
          turnBased = turnBased,
          toolCallRun = hopRun,
        )
      } else {
        validateNodeName(agent.name)
        parent.runDispatchedChild(
          node = agent,
          input = null,
          id = parent.requireNodeState().nextChildRunId(agent.name),
          // Only a run under this node can stand in for this node's output, and a single-turn
          // node's targets, however many hops on, stand in for that node's.
          useAsOutput =
            (useAsOutput && parent === this) ||
              (singleTurn != null && generateSequence(parent) { it.parent }.any { it === first }),
          useSubBranch = useSubBranch,
          overrideBranch = overrideBranch,
          overrideIsolationScope = overrideIsolationScope,
          handoffOutputOf = singleTurn,
          turnBased = turnBased,
          toolCallRun = hopRun,
        )
      }
    }
  }

  /**
   * Runs the dispatched child [node] under this activation, or replays it when history shows it
   * finished or waits. Its caller already validated [input].
   */
  private suspend fun runDispatchedChild(
    node: Node,
    input: Any?,
    id: String,
    useAsOutput: Boolean,
    useSubBranch: Boolean,
    overrideBranch: String?,
    overrideIsolationScope: String?,
    handoffOutputOf: LlmAgent? = null,
    turnBased: Boolean = false,
    toolCallRun: ToolCallRun? = null,
  ): Context {
    val childKey = BranchPath.segment(node.name, id)
    val recovered = recoveredChildren[childKey]
    val interception =
      ResumeScan.intercept(
        node,
        recovered,
        dynamic = true,
        cancelledMidRun = isCancelledMidRun(childKey),
        failedThisTurn = hasFailedThisTurn(childKey),
        outputOf = handoffOutputOf ?: node,
      )
    val childContext =
      if (!interception.shouldRun) {
        replaySequence().awaitTurn(childKey)
        val scheduled =
          scheduledInvocationContext(invocationContext, overrideBranch, useSubBranch, node.name, id)
        ResumeScan.replayContext(this, scheduled, node, id, useAsOutput, interception)
      } else {
        // A rerun produces its result live, so a place its interrupt took lets later replays go.
        replaySequence().releasePending(childKey)
        runChild(
          node,
          input,
          id,
          useAsOutput,
          useSubBranch,
          overrideBranch,
          overrideIsolationScope,
          resumeInputs = interception.resumeInputs,
          openInterrupts = interception.interrupts,
          validateInput = false,
          handoffOutputOf = handoffOutputOf,
          turnBased = turnBased,
          toolCallRun = toolCallRun,
        )
      }
    // The step ends here, before any handoff it requests; a cancelled step throws past this.
    replaySequence().advance(childKey)
    return childContext
  }

  /**
   * Runs [node] under this activation with [resumeInputs], keeping its [openInterrupts] if it ends
   * without a result. With [validateInput], as for a graph node, [node] validates [input] itself.
   */
  private suspend fun runChild(
    node: Node,
    input: Any?,
    id: String,
    useAsOutput: Boolean,
    useSubBranch: Boolean,
    overrideBranch: String?,
    overrideIsolationScope: String?,
    resumeInputs: Map<String, Any?>,
    openInterrupts: Set<String> = emptySet(),
    validateInput: Boolean,
    handoffOutputOf: LlmAgent? = null,
    turnBased: Boolean = false,
    toolCallRun: ToolCallRun? = null,
  ): Context =
    NodeRunner(
        node = node,
        parent = this,
        runId = id,
        useAsOutput = useAsOutput,
        resumeInputs = resumeInputs,
        useSubBranch = useSubBranch,
        overrideBranch = overrideBranch,
        openInterrupts = openInterrupts,
        handoffOutputOf = handoffOutputOf,
        turnBased = turnBased,
        toolCallRun = toolCallRun,
        // A task agent works in a scope of its own unless the caller picks one.
        overrideIsolationScope =
          overrideIsolationScope
            ?: buildNodePath(nodePath, node.name, id).takeIf {
              (node as? LlmAgent)?.mode == AgentMode.TASK
            },
      )
      .run(input, validateInput = validateInput)

  /**
   * Whether this finished child's run stays shared: a failed child runs again, and so does a
   * [Node.waitForOutput] child that left no output, route, transfer or interrupt.
   */
  private fun Context.keepsItsRun(): Boolean {
    val state = requireNodeState()
    if (state.failure != null) return false
    return state.interruptIds.isNotEmpty() ||
      state.hasProducedOutput ||
      routes != null ||
      actions.transferToAgent != null ||
      !state.node.waitForOutput
  }

  /** Whether this activation's child [childKey] (`name@runId`) was cancelled mid-run this turn. */
  internal fun isCancelledMidRun(childKey: String): Boolean =
    BranchPath.childNodePath(nodePath, childKey) in
      invocationContext.frameworkData.cancelledNodePaths

  /** Whether this activation's child [childKey] (`name@runId`) failed in this turn. */
  internal fun hasFailedThisTurn(childKey: String): Boolean =
    BranchPath.childNodePath(nodePath, childKey) in invocationContext.frameworkData.failedNodePaths

  /**
   * Returns the order this node's replayed children are released in, kept across its attempts. A
   * workflow's scheduler sets it for each attempt; any other node orders its direct children.
   */
  private fun replaySequence(): ReplaySequence =
    requireNodeState().childRuns.getOrPutReplaySequence {
      ReplaySequence.of(recoveredChildren, direct = true)
    }

  /**
   * Reconstructed states of this activation's children from earlier turns or earlier attempts of
   * this node, keyed by `name@runId`.
   */
  private val recoveredChildren by lazy {
    val path = requireNodeState().nodePath
    ResumeScan.scan(
      ResumeScan.invocationEvents(invocationContext),
      path,
      invocationContext.invocationId,
    )
  }

  private var nodeState: NodeExecutionState? = null

  /** The hooks of the Java body that runs with this context, or null if none runs. */
  @OptIn(ExperimentalAtomicApi::class)
  internal val javaInteropHooks: JavaInteropHooks?
    get() = nodeState?.javaInteropHooks?.load()

  /**
   * Runs [node] outside a node activation, as from a tool or a callback, under the caller's node
   * path if any, on the invocation's event sink, and returns its output. Such a run can't pause or
   * follow a handoff yet, so either fails the call.
   */
  @OptIn(FrameworkInternalApi::class)
  private suspend fun runStandaloneNode(
    node: Node,
    nodeInput: Any?,
    runId: String?,
    useSubBranch: Boolean,
    overrideBranch: String?,
    overrideIsolationScope: String?,
    raiseOnWait: Boolean,
  ): Any? {
    // A dispatched child is not in the static graph that Workflow validates, so check it here.
    validateNodeName(node.name)
    val sink =
      checkNotNull(invocationContext.frameworkData.eventSink) {
        "runNode outside a node activation needs the node path: run an LlmAgent with" +
          " App(rootNode = agent) or in a Workflow."
      }
    // As in ADK Python, the child defaults to run 1.
    val id =
      if (runId.isNullOrEmpty()) {
        "1"
      } else {
        validateRunId(runId, node.name)
        runId
      }
    val childContext =
      NodeRunner.runStandalone(
        node,
        invocationContext,
        sink.sink,
        id,
        node.validateInput(nodeInput),
        useSubBranch,
        overrideBranch,
        overrideIsolationScope,
        callId = functionCallId,
      )
    val childState = childContext.requireNodeState()
    childState.failure?.let { throw DynamicNodeFailedException(it.cause, it.nodePath) }
    if (childContext.actions.transferToAgent != null) {
      throw UnsupportedWorkflowException(
        "Node '${node.name}' requested a transfer_to_agent handoff, and a run outside a node" +
          " activation cannot follow handoffs yet."
      )
    }
    val leftWaiting = leftWaiting(node, childContext)
    // A workflow marks a task node, or a parallel node of tasks, that ends without an output as
    // waiting on the user. A task skipped because the caller ended the invocation is not waiting.
    val taskWaits =
      leftWaiting &&
        !invocationContext.isEndOfInvocation &&
        (node.unwrapParallel() as? LlmAgent)?.nodeMode(childContext.invocationContext) ==
          AgentMode.TASK
    // A request for input failed the child above; a child left waiting fails this call.
    if (childState.isPaused || taskWaits || (raiseOnWait && leftWaiting)) {
      throw UnsupportedWorkflowException(
        "Node '${node.name}' paused for input or ended without an output, and a run outside a" +
          " node activation cannot pause yet."
      )
    }
    // Only a call that succeeds passes the child's request on; a failed one is answered instead.
    if (childContext.actions.skipSummarization) actions.skipSummarization = true
    return childState.output
  }

  /** Whether [childContext], a run of [node], ended without the output it waits for. */
  private fun leftWaiting(node: Node, childContext: Context): Boolean {
    val childState = childContext.requireNodeState()
    return !childState.hasProducedOutput &&
      childContext.actions.transferToAgent == null &&
      waitsForOutput(node, childState.node)
  }

  /** Whether the run of [node] that ended on [last] should wait for an output. */
  private fun waitsForOutput(node: Node, last: Node): Boolean =
    when {
      last === node -> node is Workflow || node.waitForOutput
      // A single-turn node's transfer target runs as part of its turn.
      asSingleTurnAgent(node) != null -> false
      // Match existing behavior and ADK Python, where LlmAgent transfer targets do not wait.
      last is LlmAgent -> false
      else -> last.waitForOutput
    }

  /** Returns [node] if it is an [LlmAgent] running in [AgentMode.SINGLE_TURN] on this context. */
  private fun asSingleTurnAgent(node: Node): LlmAgent? =
    (node as? LlmAgent)?.takeIf { it.nodeMode(invocationContext) == AgentMode.SINGLE_TURN }

  internal fun requireNodeState(): NodeExecutionState =
    checkNotNull(nodeState) { "This member is available only on a node activation context." }

  /** The job of the node attempt this context belongs to, or null outside a node activation. */
  internal val activationJob: Job?
    get() = nodeState?.activationJob

  companion object {
    internal fun buildNodePath(parentPath: String?, name: String, runId: String): String =
      BranchPath.childNodePath(parentPath, BranchPath.segment(name, runId))
  }
}

/** Mutable execution state for a single node activation. */
@OptIn(ExperimentalAtomicApi::class)
internal class NodeExecutionState(
  val node: Node,
  val eventSink: EventSink,
  val nodePath: String,
  var eventAuthor: String,
  /** Parent state that delegated its output to this activation when `useAsOutput` is `true`. */
  val outputParent: NodeExecutionState? = null,
  /** Ancestor node paths this activation's output also satisfies, nearest ancestor first. */
  val outputForAncestors: List<String> = emptyList(),
  private val childRunIds: ChildRunIds = ChildRunIds(),
  val childRuns: ChildRuns = ChildRuns(),
  /** The isolation scope stamped on this activation's events; null when unscoped. */
  val isolationScope: String? = null,
) {
  /** Node paths this activation's output satisfies: [nodePath] followed by [outputForAncestors]. */
  val outputFor: List<String> = listOf(nodePath) + outputForAncestors

  private val interruptIdsRef = AtomicReference<Set<String>>(emptySet())
  private val outputStateRef = AtomicReference<OutputState>(OutputState.None)
  // Set once this activation drops its own output because a `useAsOutput` child holds the output.
  private val droppedOwnOutput = AtomicBoolean(false)

  /** Interrupt IDs this activation is waiting on. */
  val interruptIds: Set<String>
    get() = interruptIdsRef.load()

  var selectedRoutes: List<Route>? = null
  var routesEmitted: Boolean = false
  var failure: NodeExecutionFailure? = null

  /**
   * Whether a child this activation dispatched paused without an interrupt id, such as a task that
   * asked the user a question, so a transfer from the same turn waits for the next turn.
   */
  var childWaiting: Boolean = false

  /** Whether this activation stopped for input: its own interrupt ids or a waiting child. */
  val isPaused: Boolean
    get() = interruptIds.isNotEmpty() || childWaiting

  /** Whether this activation replays a recorded outcome from history instead of running. */
  var isReplay: Boolean = false

  /**
   * Parent job for work started for this activation outside its own coroutine, such as calls
   * through `InteropContextView`. The node runner sets this job for each attempt and cancels it
   * when the attempt ends, ensuring that work started for the attempt stops with it.
   */
  @Volatile var activationJob: Job? = null

  /**
   * Claimed while this activation's Java body runs, for its blocking `InteropContextView` calls.
   */
  val javaInteropHooks = AtomicReference<JavaInteropHooks?>(null)

  /** The node's output value, or `null` if none was produced. */
  val output: Any?
    get() =
      when (val s = outputStateRef.load()) {
        OutputState.None,
        OutputState.Delegated -> null
        is OutputState.Produced -> s.value
        is OutputState.Emitted -> s.value
        is OutputState.DelegateProduced -> s.value
        is OutputState.DelegateEmitted -> s.value
      }

  /** Whether an output has been produced, by this activation or by a `useAsOutput` delegate. */
  val hasProducedOutput: Boolean
    get() = outputStateRef.load().let { it !is OutputState.None && it !is OutputState.Delegated }

  /**
   * Whether the output was marked emitted; a workflow's checked output can be marked without being
   * sent.
   */
  val hasEmittedOutput: Boolean
    get() =
      outputStateRef.load().let { it is OutputState.Emitted || it is OutputState.DelegateEmitted }

  /**
   * Records this activation's output and returns true. Returns false and drops the value if a
   * `useAsOutput` child holds the output, as adk-python does. Assigning `null` before any output is
   * a no-op; a second output of its own throws [IllegalStateException], even if the first was
   * dropped.
   */
  @CanIgnoreReturnValue
  fun produceOutput(value: Any?): Boolean {
    while (true) {
      when (val current = outputStateRef.load()) {
        OutputState.None -> {
          check(!droppedOwnOutput.load()) { secondOutputMessage() }
          if (value == null) return true
          if (outputStateRef.compareAndSet(current, OutputState.Produced(value))) return true
        }
        OutputState.Delegated,
        is OutputState.DelegateProduced,
        is OutputState.DelegateEmitted -> {
          // As in adk-python, a dropped output still counts, so a later one fails as a second.
          if (value == null) {
            check(!droppedOwnOutput.load()) { secondOutputMessage() }
          } else {
            check(droppedOwnOutput.compareAndSet(false, true)) { secondOutputMessage() }
          }
          return false
        }
        is OutputState.Produced,
        is OutputState.Emitted -> error(secondOutputMessage())
      }
    }
  }

  /** Marks the produced output as emitted and records it on every delegating ancestor. */
  fun markOutputEmitted() {
    while (true) {
      val current = outputStateRef.load()
      val (value, emitted) =
        when (current) {
          is OutputState.Produced -> current.value to OutputState.Emitted(current.value)
          // It stays delegated, so an output this activation produces afterwards is still dropped.
          is OutputState.DelegateProduced ->
            current.value to OutputState.DelegateEmitted(current.value)
          is OutputState.Emitted,
          is OutputState.DelegateEmitted -> error("Node '${node.name}' output was already emitted.")
          OutputState.None,
          OutputState.Delegated -> error("Node '${node.name}' has no produced output to emit.")
        }
      if (!outputStateRef.compareAndSet(current, emitted)) continue
      var ancestor = outputParent
      while (ancestor != null) {
        ancestor.recordDelegatedOutput(value)
        ancestor = ancestor.outputParent
      }
      return
    }
  }

  /**
   * Records [value] as the output a `useAsOutput` descendant marked emitted for this activation. A
   * no-op unless this activation delegated its output; a later value (a workflow's checked output)
   * replaces its terminal node's raw one.
   */
  private fun recordDelegatedOutput(value: Any) {
    while (true) {
      val current = outputStateRef.load()
      if (current !is OutputState.Delegated && current !is OutputState.DelegateEmitted) return
      if (outputStateRef.compareAndSet(current, OutputState.DelegateEmitted(value))) return
    }
  }

  /**
   * Takes [value] from a replayed `useAsOutput` child as this activation's output, not yet emitted,
   * so [NodeRunner] emits it for this attempt.
   */
  fun adoptReplayedOutput(value: Any) {
    check(
      outputStateRef.compareAndSet(OutputState.Delegated, OutputState.DelegateProduced(value))
    ) {
      "Node '${node.name}' adopted a replayed output without a pending delegation."
    }
  }

  /**
   * Replaces a delegated output, recorded by a `useAsOutput` child or adopted on replay, with
   * [value], not yet emitted, so [NodeRunner] sends it as this activation's own output.
   */
  fun replaceDelegatedOutput(value: Any) {
    while (true) {
      val current = outputStateRef.load()
      check(current is OutputState.DelegateEmitted || current is OutputState.DelegateProduced) {
        "Node '${node.name}' has no delegated output to replace."
      }
      if (outputStateRef.compareAndSet(current, OutputState.DelegateProduced(value))) return
    }
  }

  /** Selects the outgoing routes for this activation. */
  fun selectRoutes(routes: List<Route>?) {
    selectedRoutes = routes
    routesEmitted = false
  }

  /** Adds [ids] to the set of interrupts this activation is waiting on. */
  fun addInterruptIds(ids: Collection<String>) {
    if (ids.isEmpty()) return
    while (true) {
      val current = interruptIdsRef.load()
      if (interruptIdsRef.compareAndSet(current, current + ids)) return
    }
  }

  /** Stops this activation waiting on [ids], which have been answered. */
  fun removeInterruptIds(ids: Collection<String>) {
    interruptIdsRef.mutate { it - ids }
  }

  /** Returns the next run ID for a dynamically dispatched child named [name]. */
  fun nextChildRunId(name: String): String = childRunIds.next(name)

  /** Returns the run ID [nextChildRunId] would return for [name], without taking it. */
  fun peekChildRunId(name: String): String = childRunIds.peek(name)

  /**
   * Withdraws [recorded], a descendant's output, from every delegating ancestor that still holds
   * it, as when a workflow's schema reads its terminal output as no output.
   */
  fun clearDelegatedOutput(recorded: Any) {
    var ancestor = outputParent
    while (ancestor != null) {
      ancestor.withdrawDelegatedOutput(recorded)
      ancestor = ancestor.outputParent
    }
  }

  private fun withdrawDelegatedOutput(recorded: Any) {
    while (true) {
      val current = outputStateRef.load()
      if (current !is OutputState.DelegateEmitted || current.value !== recorded) return
      if (outputStateRef.compareAndSet(current, OutputState.Delegated)) return
    }
  }

  /**
   * Claims this activation's output for a `useAsOutput` child, or throws if it is already taken.
   */
  fun claimOutputDelegation() {
    while (true) {
      when (val current = outputStateRef.load()) {
        OutputState.None -> if (outputStateRef.compareAndSet(current, OutputState.Delegated)) return
        OutputState.Delegated,
        is OutputState.DelegateProduced,
        is OutputState.DelegateEmitted ->
          error("Node '${node.name}' already delegated its output to a useAsOutput child.")
        is OutputState.Produced,
        is OutputState.Emitted ->
          error(
            "Node '${node.name}' already produced an output and cannot delegate it to a" +
              " useAsOutput child."
          )
      }
    }
  }

  /**
   * Releases the claim after a delegate failed before emitting; a no-op once the delegate's output
   * is recorded.
   */
  fun releaseOutputDelegation() {
    outputStateRef.compareAndSet(OutputState.Delegated, OutputState.None)
  }

  private fun secondOutputMessage() =
    "Node '${node.name}' produced a second output; a node produces at most one output."
}

/** Carries a running Java `FunctionNode` body's blocking `InteropContextView` calls to its node. */
internal class JavaInteropHooks(
  val emit: (Event) -> Unit,
  /** The body's coroutine elements, such as `MDCContext()`, for the children it runs. */
  val childContext: CoroutineContext,
  /** The node's telemetry, so a child started on a thread without a span stays in its trace. */
  val nodeTelemetry: TelemetryContextElement?,
)

/** Runs of a node's children keyed by `name@runId`, kept across the node's attempts. */
// The mutex guards every access to byKey, and a run's Context is read only after it completes.
@OptIn(ExperimentalAtomicApi::class)
@Suppress("UnsafeCoroutineCrossing")
internal class ChildRuns {
  private val mutex = Mutex()
  private val byKey = HashMap<String, CompletableDeferred<Context>>()
  private val sequence = AtomicReference<ReplaySequence?>(null)

  /** Sets the order the children replay in, as a workflow's scheduler does for each attempt. */
  fun setReplaySequence(replaySequence: ReplaySequence) {
    sequence.store(replaySequence)
  }

  /**
   * Returns the order the children replay in, set from [create] by the first call that needs it.
   */
  fun getOrPutReplaySequence(create: () -> ReplaySequence): ReplaySequence {
    sequence.load()?.let {
      return it
    }
    val created = create()
    return if (sequence.compareAndSet(null, created)) created else checkNotNull(sequence.load())
  }

  /** Registers [run] under [key] and returns null, or returns the run already registered. */
  suspend fun claim(key: String, run: CompletableDeferred<Context>): CompletableDeferred<Context>? =
    mutex.withLock {
      byKey.getOrPut(key) { run }.takeIf { it !== run }
    }

  /** Removes [run] from [key] if it is still the registered run, so the next call runs again. */
  suspend fun release(key: String, run: CompletableDeferred<Context>) {
    // A cancelled caller must still release its run.
    withContext(NonCancellable) {
      mutex.withLock {
        if (byKey[key] === run) {
          val unused = byKey.remove(key)
        }
      }
    }
  }
}

/** Per-child-name run-ID counters for a node activation. */
@OptIn(ExperimentalAtomicApi::class)
internal class ChildRunIds {
  private val counters = AtomicReference<Map<String, Int>>(emptyMap())

  /** Returns the next 1-based run ID for a child named [name]. */
  fun next(name: String): String {
    while (true) {
      val current = counters.load()
      val next = (current[name] ?: 0) + 1
      if (counters.compareAndSet(current, current + (name to next))) return next.toString()
    }
  }

  /** Returns the run ID [next] would return for [name], without taking it. */
  fun peek(name: String): String = ((counters.load()[name] ?: 0) + 1).toString()

  /** Returns the current counters so a failed attempt can rewind to them on retry. */
  fun snapshot(): Map<String, Int> = counters.load()

  /** Replaces the counters with [snapshot], taken when the retried attempt began. */
  fun restore(snapshot: Map<String, Int>) {
    counters.store(snapshot)
  }
}
