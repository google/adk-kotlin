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

package com.google.adk.kt.tools

import com.google.adk.kt.ValueCoercer
import com.google.adk.kt.acceptsNull
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalNodeToolApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.workflow.BranchPath
import com.google.adk.kt.workflow.DynamicNodeFailedException
import com.google.adk.kt.workflow.FunctionNode
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeInputValidationException
import com.google.adk.kt.workflow.ParallelWorkerNode
import com.google.adk.kt.workflow.ToolNode
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.validateInput
import com.google.adk.kt.workflow.validateNodeName
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * A tool that runs a workflow [Node], such as a [Workflow], on the model's arguments and answers
 * with the node's output. It works only for an agent on the node path, such as an app's root node
 * or a workflow step, live or not. Each call runs the node under that agent's path (at the top
 * level when the agent runs live as an app's root), on a `<tool>@<callId>` branch that keeps the
 * node's messages out of the model's history.
 *
 * @property node the node to run. It needs an input schema, except a [FunctionNode] whose input
 *   type is `Unit`, and a [Workflow] without one, which takes the schema its entry nodes agree on
 * @param name the tool's name; when null or empty, the node's name
 * @param description the tool's description; when null or empty, the node's description, or a
 *   generated one if that is empty too
 * @property behavior how a live run declares this tool to the model, as [BaseTool.behavior]
 *   describes
 * @property responseScheduling when a live model reacts to this tool's responses, as
 *   [BaseTool.responseScheduling] describes
 * @constructor throws [IllegalArgumentException] if [node] is an agent or a parallel node, lacks a
 *   required input schema, or is a [FunctionNode] taking a message or event, or if its name or
 *   [name] has '/', '@' or '.'
 */
@ExperimentalNodeToolApi
class NodeTool
@JvmOverloads
constructor(
  val node: Node,
  name: String? = null,
  description: String? = null,
  override val behavior: Behavior? = null,
  override val responseScheduling: FunctionResponseScheduling? = null,
) :
  BaseTool(
    name = name?.ifEmpty { null } ?: node.name,
    description =
      description?.ifEmpty { null }
        ?: node.description.ifEmpty { "Executes the node: ${node.name}" },
  ) {

  /** The schema of the model's arguments, or null when [node] takes no arguments. */
  private val inputSchema: Schema?

  /** The inferred schema [checkInput] enforces, or null when [node] owns validation. */
  private val validatedInferredSchema: Schema?

  init {
    require(node !is BaseAgent) {
      "Agent '${node.name}' cannot be wrapped as a NodeTool. Agents should be invoked as" +
        " sub-agents instead."
    }
    validateNodeName(node.name)
    validateNodeName(this.name)
    require(itemNodeOf(node) == null) {
      "NodeTool cannot wrap node '${node.name}': it is a parallel node, which declares no input" +
        " schema of its own. Wrap it in a Workflow instead."
    }
    require(node !is FunctionNode<*, *> || !node.takesFrameworkInput) {
      "NodeTool cannot wrap node '${node.name}': its input type is Content or Event, and tool" +
        " arguments are JSON data that cannot become a message or an event. Give the node a data" +
        " input type instead."
    }
    // As in ADK Python, only a function node or a workflow goes without an explicit schema.
    val resolved =
      if (node is FunctionNode<*, *> || node is Workflow) resolveInputSchema(node)
      else node.inputSchema?.let { ToolInput(it) }
    requireNotNull(resolved) {
      "Node '${node.name}' does not have an inputSchema defined. NodeTool requires an explicit" +
        " inputSchema on the wrapped node."
    }
    inputSchema = resolved.schema
    validatedInferredSchema = if (node.inputSchema == null) resolved.validationSchema else null
  }

  override fun declaration(): FunctionDeclaration =
    FunctionDeclaration(
      name = name,
      description = description,
      parameters = inputSchema?.let(::asObjectParameters),
      // Vertex rejects a response schema holding anyOf, failing every request, so it is left out.
      response = node.outputSchema?.takeUnless { it.containsAnyOf() },
    )

  /**
   * Runs [node] on [args] and answers with its output, or with an `error` the model can retry on if
   * the node rejects them. A request to skip summarization, from the node or one of its workflow
   * steps, reaches the calling agent. If the node fails, this rethrows its exception.
   *
   * @throws IllegalStateException if the calling agent is not on the node path, if this tool runs
   *   as a workflow step through `asNode`, if the node pauses for input or hands off with
   *   `transfer_to_agent`, or if a workflow or `waitForOutput` node ends without an output.
   */
  @OptIn(FrameworkInternalApi::class)
  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
    // The node decodes the arguments itself; this check only turns bad ones into an error answer.
    val nodeInput =
      try {
        readInput(args).also { checkInput(node, it, inferredSchema = validatedInferredSchema) }
      } catch (e: IllegalArgumentException) {
        return InternalToolHelpers.argumentValidationError(name, e.message)
      } catch (e: NodeInputValidationException) {
        return InternalToolHelpers.argumentValidationError(name, e.message)
      }
    val output = plainJsonKeepingParts(runNodeInToolContext(nodeInput, context))
    return output ?: mapOf(RESULT_KEY to null)
  }

  /**
   * Returns [value] as plain JSON, as a tool result must be, but keeps each [Part] in it, so its
   * media can move into the function response's parts.
   */
  @OptIn(FrameworkInternalApi::class)
  private fun plainJsonKeepingParts(value: Any?): Any? =
    when (value) {
      is Part -> value
      is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to plainJsonKeepingParts(v) }
      is List<*> -> value.map(::plainJsonKeepingParts)
      else -> jsonElementToAny(anyToJsonElement(value))
    }

  override fun detectErrorInResponse(response: Any?): String? =
    InternalToolHelpers.errorEntryFailure(response)

  /** Reads the node's input from [args], undoing [asObjectParameters]. */
  private fun readInput(args: Map<String, Any?>): Any? {
    val schema = inputSchema
    return when {
      // init leaves no schema only for a node that takes no arguments.
      schema == null -> null
      schema.type != Type.OBJECT -> {
        require(AgentTool.REQUEST_KEY in args) {
          "Missing required argument \"${AgentTool.REQUEST_KEY}\"."
        }
        args[AgentTool.REQUEST_KEY]
      }
      else -> args
    }
  }

  /**
   * Runs [node] on this call's own branch and returns its output, throwing the node's own error if
   * it fails so tool error callbacks see the real cause.
   */
  private suspend fun runNodeInToolContext(nodeInput: Any?, context: ToolContext): Any? {
    val callId = context.functionCallId?.takeIf { it.isNotEmpty() } ?: Uuid.random()
    // The branch keeps the raw call ID, as in ADK Python, so one with '.' or '@' stays in history.
    val toolBranch = BranchPath.subBranch(context.branch, name, callId)
    // A call ID that isn't path-safe gets a fresh run ID, so calls never share one.
    val runId = callId.takeIf { '/' !in it && '@' !in it && '.' !in it } ?: Uuid.random()

    return try {
      context.runNode(
        node,
        nodeInput,
        runId = runId,
        overrideBranch = toolBranch,
        raiseOnWait = true,
      )
    } catch (e: DynamicNodeFailedException) {
      throw e.error
    }
  }

  /**
   * Fluent builder for [NodeTool], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var node: Node? = null
    private var name: String? = null
    private var description: String? = null
    private var behavior: Behavior? = null
    private var responseScheduling: FunctionResponseScheduling? = null

    fun node(node: Node): Builder = apply { this.node = node }

    fun name(name: String?): Builder = apply { this.name = name }

    fun description(description: String?): Builder = apply { this.description = description }

    fun behavior(behavior: Behavior?): Builder = apply { this.behavior = behavior }

    fun responseScheduling(responseScheduling: FunctionResponseScheduling?): Builder = apply {
      this.responseScheduling = responseScheduling
    }

    fun build(): NodeTool =
      NodeTool(
        node = checkNotNull(node) { "NodeTool.Builder requires node to be set." },
        name = name,
        description = description,
        behavior = behavior,
        responseScheduling = responseScheduling,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}

/** The node [node] runs on each item of its input if it is a parallel node, else null. */
private fun itemNodeOf(node: Node): Node? =
  when (node) {
    is ParallelWorkerNode -> node.node
    is FunctionNode<*, *> -> node.itemNode
    else -> null
  }

/**
 * A tool input schema; [schema] is null when the node takes no arguments, and [validationSchema] is
 * the schema [checkInput] enforces (such as an unconstrained `OBJECT` for a tool node, leaving its
 * fields to [ToolNode]).
 */
private class ToolInput(val schema: Schema?, val validationSchema: Schema? = schema)

/**
 * Resolves the tool input schema of [node] as ADK Python does: its own schema, else one inferred
 * from its kind. Returns null when the schema is missing, or when a workflow's entry nodes give
 * none or disagree.
 */
private fun resolveInputSchema(node: Node): ToolInput? {
  // Tool arguments cannot become a message or an event, as for a node wrapped directly.
  if (node is FunctionNode<*, *> && node.takesFrameworkInput) return null
  val ownSchema = node.inputSchema
  if (ownSchema != null) return ToolInput(ownSchema)
  val itemNode = itemNodeOf(node)
  if (itemNode != null) {
    val item = resolveInputSchema(itemNode) ?: return null
    val items = item.schema ?: return null
    return ToolInput(
      schema = Schema(type = Type.ARRAY, items = items),
      validationSchema = Schema(type = Type.ARRAY, items = item.validationSchema),
    )
  }
  return when (node) {
    is FunctionNode<*, *> ->
      if (node.inputType?.classifier == Unit::class) ToolInput(null) else null
    // Check only that arguments form an object, leaving fields and state fallback to ToolNode.
    is ToolNode ->
      node.tool.declaration()?.let { decl ->
        ToolInput(
          decl.parameters,
          validationSchema = decl.parameters?.let { Schema(type = Type.OBJECT) },
        )
      }
    is LlmAgent -> ToolInput(Schema(type = Type.STRING))
    is Workflow -> {
      val entries = node.entryNodes
      if (entries.isEmpty()) return null
      val inputs = entries.mapNotNull { entry ->
        (resolveInputSchema(entry) ?: return null).takeIf { it.schema != null }
      }
      when {
        inputs.isEmpty() -> ToolInput(null)
        inputs.all { it.schema == inputs.first().schema } -> {
          val schema = inputs.first().schema
          val validationSchema =
            if (inputs.any { it.validationSchema == schema }) schema
            else inputs.firstNotNullOfOrNull { it.validationSchema }
          ToolInput(schema, validationSchema)
        }
        else -> null
      }
    }
    else -> null
  }
}

/**
 * Validates [input] for [node], against [inferredSchema] too when given, and for each node it
 * passes the input to: a workflow's entry nodes (START successors that don't wait for all
 * predecessors), and a parallel node's item node, once per item. Throws the first validation error.
 */
private fun checkInput(node: Node, input: Any?, inferredSchema: Schema? = null) {
  // The schema check lets null through, so a schema that rejects null is checked here.
  if (input == null) {
    (node.inputSchema ?: inferredSchema)?.let {
      require(it.acceptsNull()) { "Node '${node.name}' takes no null input." }
    }
  } else {
    // Nodes check only an explicit schema, and Jackson reads a missing field as null.
    val uncheckedSchema =
      inferredSchema
        ?: node.inputSchema.takeIf {
          node is FunctionNode<*, *> && node.explicitInputSchema == null
        }
    if (uncheckedSchema != null) {
      val what = "input of node '${node.name}'"
      ValueCoercer.coerceValue(
          input,
          uncheckedSchema.allowingUndeclaredKeys(),
          what,
          fillDefaults = false,
        )
        .onFailure { throw NodeInputValidationException(it.message.orEmpty(), it) }
    }
  }
  val checked = node.validateInput(input)
  if (node is Workflow) {
    for (entry in node.entryNodes) checkInput(entry, checked)
  }
  itemNodeOf(node)?.let { itemNode ->
    // A parallel node runs a non-list input as one item.
    val items = checked as? List<*> ?: listOf(checked)
    for (item in items) checkInput(itemNode, item)
  }
}

/**
 * Returns [schema] unchanged when it is already an object, else wraps it under a single
 * [AgentTool.REQUEST_KEY], because a function declaration's parameters must be an object schema.
 */
private fun asObjectParameters(schema: Schema): Schema =
  if (schema.type == Type.OBJECT) {
    schema
  } else {
    Schema(
      type = Type.OBJECT,
      properties = mapOf(AgentTool.REQUEST_KEY to schema),
      required = listOf(AgentTool.REQUEST_KEY),
    )
  }

/** Whether this schema or one nested in its properties or items has an `anyOf`. */
private fun Schema.containsAnyOf(): Boolean =
  anyOf != null ||
    items?.containsAnyOf() == true ||
    properties?.values?.any { it.containsAnyOf() } == true

/** This schema with undeclared keys allowed at every level, since tool declarations ignore them. */
private fun Schema.allowingUndeclaredKeys(): Schema =
  copy(
    properties = properties?.mapValues { it.value.allowingUndeclaredKeys() },
    items = items?.allowingUndeclaredKeys(),
    anyOf = anyOf?.map { it.allowingUndeclaredKeys() },
    additionalProperties = additionalProperties.takeUnless { it == false },
  )
