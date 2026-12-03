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

@file:OptIn(FrameworkInternalApi::class)
@file:JvmName("ToolNodes")

package com.google.adk.kt.workflow

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.DEFAULT_TOOL_RUNNER
import com.google.adk.kt.agents.unwrapToolResult
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.interop.unwrapFutureFailure
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Content
import kotlin.jvm.JvmName
import kotlin.jvm.JvmOverloads
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Returns a workflow node that runs this tool as a fixed step: the predecessor's output becomes the
 * tool's arguments, and the tool's result becomes the node's output.
 *
 * Use it to put an existing tool into a graph, such as an MCP tool or an agent wrapped as a tool.
 *
 * **Tools that run inside the model.** Some tools, such as Google Search, URL context and Vertex AI
 * Search, work only inside a model call and have no local implementation, so running one as a node
 * fails the node. To use such a tool in a graph, give it to an
 * [LlmAgent][com.google.adk.kt.agents.LlmAgent] and use that agent as the node.
 *
 * **Input.** The node accepts:
 * - a map of arguments;
 * - a string, or a [Content], whose text is a JSON object;
 * - `null`, or a string or [Content] whose text is blank or the JSON literal `null`, which calls
 *   the tool with no arguments.
 *
 * Anything else fails the node, including plain text that is not JSON, a JSON array, and a number.
 * A required parameter that the input lacks is read from session state when state holds that key,
 * as in Python ADK.
 *
 * **Validation.** The node declares no input or output schema and checks the arguments against
 * none. The tool validates its own arguments in [BaseTool.run], as it does when a model calls it.
 *
 * **Output.** The tool's return value (or its payload map for a
 * [com.google.adk.kt.types.FunctionResponse]) is the node's output; a tool that returns nothing,
 * including a long-running tool that defers its result, gives the node no output. The tool's state
 * and artifact changes travel on the node's output event. Actions that only a model call can honor
 * are dropped: an agent transfer and the skip-summarization flag.
 *
 * **Confirmation.** A tool that asks for confirmation, such as a
 * [FunctionTool][com.google.adk.kt.tools.FunctionTool] that requires it, pauses the workflow with
 * an `adk_request_input` request instead of giving an output. Once the user answers, the node runs
 * the tool again with the answer as [Context.toolConfirmation], and a rejected call outputs what
 * the tool returns for it.
 *
 * **User input.** A tool that returns a [RequestInput] pauses the node, and on resume runs again
 * with the answer in [Context.resumeInputs] under the request's `interruptId`. The default id is
 * random, and so is the tool's function call id, so give the request one that stays the same when
 * the tool runs again.
 *
 * **Child nodes.** As in ADK Python, the tool runs in the node's activation, so a child it starts
 * with [Context.runNode] is the node's child, as if the node's body started it: a paused child
 * pauses the node, and the node's rerun once the user answers replays a child that already
 * finished.
 *
 * **Errors.** An exception the tool throws fails the node, and the retry policy in `config`
 * applies. State and artifact changes the tool made before it threw ride the node's error event. A
 * child's failure that the tool lets through as a [DynamicNodeFailedException] is different: as for
 * a node body, the retry policy matches the child's unwrapped error and, as in ADK Python, no error
 * event of the node's own is emitted, so the tool's changes are lost. Under a workflow state
 * schema, a write through [Context.updateState] that the schema rejects throws inside the tool; a
 * delta written into the tool's actions directly is checked when the node merges it. A retry runs
 * the tool again, so a tool with side effects should be safe to repeat. A tool may instead report a
 * problem, such as a missing required parameter, by returning an error map for a model to read. In
 * a graph no model reads it: the error map becomes the node's output and reaches the next node like
 * any other value. A tool that returns a [Flow] fails the node as if it had thrown.
 *
 * **Identity.** Each call returns a new node. To use one tool at several places in a graph, convert
 * it once and reuse the returned node: two conversions share the tool's name, and a graph rejects
 * two distinct nodes with the same name.
 *
 * The tool receives a function call id generated for each run, because no model call produced one.
 *
 * @param name the node's name. Defaults to the tool's name, which must then be a valid node name:
 *   no `/`, `@` or `.`.
 * @param config the node's retry policy and execution timeout.
 */
@JvmOverloads
fun BaseTool.asNode(name: String = this.name, config: NodeConfig = NodeConfig()): Node =
  ToolNode(this, name, config)

/** Runs a [BaseTool] as a workflow node. Created by [asNode], which documents its behavior. */
internal class ToolNode(internal val tool: BaseTool, name: String, config: NodeConfig) :
  BaseNode(
    name = name,
    description = tool.description,
    // Reruns on resume, so a call paused for confirmation or input runs once answered.
    rerunOnResume = true,
    config = config,
  ) {

  init {
    validateNodeName(name)
  }

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val args = argumentsFrom(nodeInput).toMutableMap()
    val state = context.state
    for (param in tool.declaration()?.parameters?.required.orEmpty()) {
      if (param !in args && param in state) args[param] = state[param]
    }
    val functionCallId = Uuid.random()
    val toolContext = context.toolContextForNode(functionCallId, context.confirmationAnswer(name))
    // As in a turn outside a live run, a returned Flow fails the node. A Java tool that overrides
    // `run` itself can return null.
    val result: Any? =
      try {
        DEFAULT_TOOL_RUNNER(tool, toolContext, args)
      } catch (thrown: Throwable) {
        // A paused child pauses this node; a Java tool may get the pause wrapped, as by `join()`.
        val pause =
          generateSequence(thrown) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .firstOrNull { it is NodeInterruptedException }
        if (pause != null) {
          mergeToolDeltas(context, toolContext.actions)
          throw pause
        }
        // A Java future may wrap a child's failure; unwrap so NodeRunner adopts it directly.
        val failure =
          thrown.unwrapFutureFailure().takeIf { it is DynamicNodeFailedException } ?: thrown
        // A failed tool's deltas ride the node's error event; a child's failure gets none.
        try {
          mergeToolDeltas(context, toolContext.actions)
        } catch (mergeError: Exception) {
          failure.addSuppressed(mergeError)
        }
        throw failure
      }
    mergeToolDeltas(context, toolContext.actions)
    val requested = toolContext.actions.requestedToolConfirmations[functionCallId]
    when {
      requested != null ->
        emit(
          confirmationRequest(context.nodePath, tool.name, args, requested.hint, requested.payload)
        )
      // An event marks a run that output nothing as finished, so a resume does not run it again.
      result == Unit || result == null -> emit(Event())
      else -> emit(unwrapToolResult(result))
    }
  }

  /**
   * Merges the tool's deltas into [context]; a node can't honor its other actions, such as a
   * transfer. Artifacts go first, so a state delta the schema rejects cannot drop them.
   */
  private fun mergeToolDeltas(context: Context, actions: EventActions) {
    context.mergeEventActions(EventActions(artifactDelta = actions.artifactDelta))
    context.mergeEventActions(EventActions(stateDelta = actions.stateDelta))
  }

  /** Reads the tool's arguments from [nodeInput]; [asNode] lists the accepted shapes. */
  private fun argumentsFrom(nodeInput: Any?): Map<String, Any?> =
    when (nodeInput) {
      null -> emptyMap()
      is Map<*, *> -> nodeInput.toArguments()
      is String -> argumentsFromText(nodeInput)
      is Content -> argumentsFromText(nodeInput.text())
      else -> throw notArguments(nodeInput::class.simpleName ?: "an unnamed type")
    }

  /** Reads arguments from [inputText]: none for blank text or JSON `null`, else a JSON object. */
  private fun argumentsFromText(inputText: String): Map<String, Any?> {
    if (inputText.isBlank()) return emptyMap()
    val json = SchemaUtils.readJson(inputText).getOrElse { throw notArguments(NOT_A_JSON_OBJECT) }
    return when (json) {
      null -> emptyMap()
      is Map<*, *> -> json.toArguments()
      else -> throw notArguments(NOT_A_JSON_OBJECT)
    }
  }

  private fun Map<*, *>.toArguments(): Map<String, Any?> = mapKeys { (key, _) -> key.toString() }

  private fun notArguments(got: String) =
    IllegalArgumentException(
      "The input to tool node '$name' must be a dictionary of tool arguments, a JSON object as" +
        " text, or null, but got $got."
    )

  companion object {
    private const val NOT_A_JSON_OBJECT = "text that is not a JSON object"

    /** How many causes the pause search follows, so a cycle of causes can't loop forever. */
    private const val MAX_CAUSE_DEPTH = 32
  }
}
