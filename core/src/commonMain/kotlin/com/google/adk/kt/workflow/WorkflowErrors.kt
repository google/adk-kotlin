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
import kotlin.jvm.JvmOverloads
import kotlin.time.Duration

/**
 * Base class for node failures raised by the workflow runtime, such as [NodeTimeoutException]. A
 * node can also throw this class or a subclass it defines; error events and
 * [RetryConfig.exceptions] name each failure by its simple class name. List it in
 * [RetryConfig.exceptionClasses] to retry this class and every subclass.
 */
open class NodeExecutionException
@JvmOverloads
constructor(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Encapsulates the failure of a node activation along with the node path where it occurred. */
internal data class NodeExecutionFailure(val cause: Throwable, val nodePath: String)

/**
 * A node exceeded its configured timeout. An ordinary exception, so a timed-out node is still
 * eligible for retry.
 */
class NodeTimeoutException(val nodeName: String, val timeout: Duration, cause: Throwable? = null) :
  NodeExecutionException("Node '$nodeName' timed out after $timeout.", cause) {

  /** Returns [timeout] in whole milliseconds. Java cannot read [timeout] (mangled). */
  fun timeoutMillis(): Long = timeout.inWholeMilliseconds
}

/** Raised when a node's runtime input fails validation. */
class NodeInputValidationException
@JvmOverloads
constructor(message: String, cause: Throwable? = null) : NodeExecutionException(message, cause)

/**
 * The runtime reached a state it should prevent, such as a replay that no longer follows history.
 */
internal class WorkflowInvariantException(message: String) : NodeExecutionException(message)

/** A workflow graph failed validation. Raised when the graph is built, not when it runs. */
class GraphValidationException(message: String) : IllegalArgumentException(message)

/** Thrown when a workflow or node configuration is invalid. */
class WorkflowConfigurationException(message: String) : IllegalArgumentException(message)

/**
 * Thrown when a node run outside a node activation, such as under a tool a model calls, does what
 * such a run can't support: it pauses off its tool call's branch or in a live run, is left waiting
 * on the user without a request for input, ends without an output under `raiseOnWait`, or requests
 * a `transfer_to_agent` handoff or hands off out of the run. Like [WorkflowConfigurationException],
 * it is never retried.
 */
internal class UnsupportedWorkflowException(message: String) : IllegalStateException(message)

/**
 * Ends a node's run while it waits for input: thrown by [requestInput] with its [requests], when a
 * dispatched child pauses, or out of a tool whose child paused, with that child's [interruptIds]
 * and the [keptResponses] of the calls that finished beside it. Extends [Throwable] rather than
 * [Exception] so `catch (Exception)` in user code does not swallow it.
 */
internal class NodeInterruptedException(
  val requests: List<RequestInput> = emptyList(),
  val interruptIds: Set<String> = emptySet(),
  val keptResponses: Event? = null,
) : Throwable("Node interrupted.") {
  constructor(request: RequestInput) : this(listOf(request))
}

/** Returns the first [NodeInterruptedException] in this cause chain (e.g. under `get()`). */
internal fun Throwable.findNodeInterruptedException(): NodeInterruptedException? =
  generateSequence(this) { it.cause }.take(32).firstOrNull { it is NodeInterruptedException }
    as? NodeInterruptedException

/**
 * Thrown by [com.google.adk.kt.agents.Context.runNode] when the dispatched child fails: [error] is
 * the child's failure and [errorNodePath] the path of the node that failed.
 */
class DynamicNodeFailedException
internal constructor(val error: Throwable, val errorNodePath: String) :
  RuntimeException("Dynamic node failed.", error)
