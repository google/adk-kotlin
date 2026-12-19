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

package com.google.adk.kt.agents

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.applyRewinds
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.normalizeBySchema
import com.google.adk.kt.processors.OUT_OF_TURN_ANSWER_KEY
import com.google.adk.kt.tools.AgentTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.TransferToAgentTool
import com.google.adk.kt.tools.agentToolDeclaration
import com.google.adk.kt.tools.inputSchemaOf
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.workflow.BranchPath
import com.google.adk.kt.workflow.DynamicNodeFailedException
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.ResumeScan
import kotlinx.coroutines.CancellationException

/**
 * Ends a [AgentMode.TASK] agent's task. A call whose arguments match the agent's output schema is
 * answered with [SUCCESS_RESULT]; any other call gets a validation error so the model can retry.
 */
internal class FinishTaskTool(taskAgent: LlmAgent) :
  BaseTool(
    name = NAME,
    description =
      if (taskAgent.outputSchema != null)
        "$DESCRIPTION Pass the required output data in the parameters."
      else DESCRIPTION,
  ) {

  /** The schema the task output must match. */
  private val outputSchema: Schema = taskAgent.outputSchema ?: DEFAULT_OUTPUT_SCHEMA

  /**
   * The argument that carries a non-object output, as function arguments are always an object, or
   * `null` when the output schema is an object and the arguments are the output itself.
   */
  private val resultKey: String? = BaseTool.RESULT_KEY.takeIf { outputSchema.type != Type.OBJECT }

  /** Names the checked value in a validation error. */
  private val argumentsLabel = resultKey?.let { "$NAME argument '$it'" } ?: "$NAME arguments"

  override fun declaration(): FunctionDeclaration =
    FunctionDeclaration(
      name = name,
      description = description,
      parameters =
        resultKey?.let {
          Schema(type = Type.OBJECT, properties = mapOf(it to outputSchema), required = listOf(it))
        } ?: outputSchema,
    )

  override suspend fun processLlmRequest(
    toolContext: ToolContext,
    llmRequest: LlmRequest,
  ): LlmRequest =
    super.processLlmRequest(toolContext, llmRequest)
      .appendInstructions(Content(parts = listOf(Part(text = INSTRUCTION))))

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
    // validateForNode accepts null, so require the result unless its schema is nullable.
    if (resultKey != null && args[resultKey] == null && outputSchema.nullable != true) {
      return validationError("$NAME args does not contain required $resultKey")
    }
    return SchemaUtils.validateForNode(taskOutput(args), outputSchema, argumentsLabel)
      .fold(onSuccess = { SUCCESS_RESULT }, onFailure = { validationError(it.message) })
  }

  private fun validationError(message: String?): Map<String, String> =
    mapOf("error" to "Invoking `$name()` failed due to validation errors:\n$message\n$RETRY_HINT")

  /**
   * Returns the task's output from a `finish_task` call's [args]: the result argument for a
   * non-object output schema, or all the arguments for an object one, with whole-number doubles in
   * integer fields as [Long]. Defaults stay unfilled, as in Python, which saves the raw arguments
   * to `outputKey`.
   */
  fun taskOutput(args: Map<String, Any?>): Any? =
    normalizeBySchema(
      if (resultKey == null) args else args[resultKey],
      outputSchema,
      fillDefaults = false,
    )

  companion object {
    const val NAME = "finish_task"
    const val SUCCESS_RESULT = "Task completed."
    const val ERROR_RESULT = "Task failed."

    /** The response to a `finish_task` call made in the same turn as a task delegation. */
    val REJECTED_RESPONSE: Map<String, Any?> =
      mapOf(
        "error" to
          "finish_task was ignored because a task delegation was sent in the same turn. Call" +
            " finish_task by itself once the delegated result is available."
      )

    private const val DESCRIPTION =
      "Signal that this agent has completed its delegated task. Call this when you have finished" +
        " your delegated task."
    private const val RETRY_HINT =
      "You could retry calling this tool, but it is IMPORTANT for you to provide all the" +
        " mandatory parameters with correct types."
    private const val INSTRUCTION =
      "Do NOT call `finish_task` prematurely. Use your available tools to\n" +
        "fully complete every aspect of the delegated task first. If the\n" +
        "task is unclear, ask the user for clarification before proceeding.\n" +
        "Once the task is fully complete, call `finish_task` by itself with\n" +
        "no accompanying text output.\n" +
        "Never call `finish_task` in the same reply as another tool call: it\n" +
        "would end the task before that call answers, and cancel the call at once\n" +
        "if it runs in the background. `finish_task` also cancels any earlier tool\n" +
        "call still running in the background, even one whose answer is silent.\n" +
        "If you still need such a call's result or its work, wait for its answer\n" +
        "first; if you no longer need it, finishing stops it."
    private val DEFAULT_OUTPUT_SCHEMA =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to
              Schema(
                type = Type.STRING,
                description = "A brief summary of what the agent accomplished.",
              )
          ),
        required = listOf("result"),
      )

    /** Whether [event] answers `finish_task` with a result that ends the task. */
    fun isTerminalResponse(event: Event): Boolean {
      val response = event.functionResponses().firstOrNull { it.name == NAME } ?: return false
      return response.response[BaseTool.RESULT_KEY] in TERMINAL_RESULTS
    }

    private val TERMINAL_RESULTS = setOf(SUCCESS_RESULT, ERROR_RESULT)
  }
}

/**
 * Offers a [AgentMode.TASK] sub-agent to its parent as a tool. The call marks the delegation so the
 * parent runs the task agent and answers the call with the task's output; a parent that does not
 * run as a chat or task node gets an error instead.
 */
internal class TaskAgentTool(private val agent: BaseAgent) :
  BaseTool(agent.name, agent.description) {

  override fun declaration(): FunctionDeclaration =
    FunctionDeclaration(
      name = name,
      description = "$description$TASK_TOOL_SUFFIX".trim(),
      parameters = inputSchemaOf(agent) ?: DEFAULT_TASK_INPUT_SCHEMA,
    )

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
    val caller = context.invocationContext.agent
    // Only a chat or task node runs the delegation; any other caller would never get an answer.
    return when (context.invocationContext.frameworkData.modeOverrideFor(caller)) {
      AgentMode.CHAT,
      AgentMode.TASK -> Unit
      else ->
        "Error running sub-agent: Task agent '${agent.name}' can only run as a tool of a chat or" +
          " task agent in a workflow node."
    }
  }

  private companion object {
    const val TASK_TOOL_SUFFIX =
      "\nIMPORTANT: This tool delegates execution to a specialized agent. Do NOT call this tool in" +
        " parallel with any other tools."
    val DEFAULT_TASK_INPUT_SCHEMA =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            AgentTool.REQUEST_KEY to
              Schema(
                type = Type.STRING,
                description = "Detailed instructions or context for the task sub-agent.",
              )
          ),
        required = listOf(AgentTool.REQUEST_KEY),
      )
  }
}

/**
 * Offers a [AgentMode.SINGLE_TURN] sub-agent to its parent as a tool: the call runs the sub-agent
 * as a child node of the parent's node on its own sub-branch and answers with its output.
 */
internal class SingleTurnAgentTool(private val agent: BaseAgent) :
  BaseTool(agent.name, agent.description) {

  private val inputSchema: Schema? by lazy { inputSchemaOf(agent) }

  override fun declaration(): FunctionDeclaration = agentToolDeclaration(inputSchema)

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
    val nodeInput =
      when (val schema = inputSchema) {
        null -> args[AgentTool.REQUEST_KEY]
        else ->
          SchemaUtils.validateValue(args, schema).getOrElse { e ->
            return "Error validating input: ${e.message}"
          }
      }
    // The tool runs inside its parent's node, which is where the sub-agent runs as a child.
    val parentNode =
      context.invocationContext.frameworkData.nodeContext
        ?: return "Error running sub-agent: single-turn agent '${agent.name}' can only run as a" +
          " tool of an agent in a workflow node."
    return try {
      parentNode.runNodeUnchecked(
        agent,
        nodeInput = nodeInput,
        runId = context.functionCallId,
        useSubBranch = true,
        // The sub-agent does not read what its parent records after this call.
        toolCall = context,
      ) ?: mapOf(BaseTool.RESULT_KEY to null)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val cause = (e as? DynamicNodeFailedException)?.error ?: e
      "Error running sub-agent: ${cause.message}"
    }
  }
}

/**
 * Returns the task delegations in [event]. A task delegation is the model's call to a task
 * sub-agent's tool ([TaskAgentTool]): the agent hands the task off, runs the task agent as a child
 * node, and answers the call with the task's output. A partial event yields none, since its
 * arguments may still be arriving.
 */
internal fun taskDelegationsIn(event: Event, tools: Map<String, BaseTool>): List<FunctionCall> {
  if (event.partial) return emptyList()
  return event.functionCalls().filter { !it.id.isNullOrEmpty() && tools[it.name] is TaskAgentTool }
}

/**
 * Returns this event with any `finish_task` response replaced by an error: a round that delegated
 * has not finished its task yet, so the model calls `finish_task` again later.
 */
internal fun Event.withFinishTaskRejected(): Event {
  val content = content ?: return this
  if (content.parts.none { it.functionResponse?.name == FinishTaskTool.NAME }) return this
  val parts =
    content.parts.map { part ->
      val response = part.functionResponse
      if (response?.name != FinishTaskTool.NAME) part
      else part.copy(functionResponse = response.copy(response = FinishTaskTool.REJECTED_RESPONSE))
    }
  return copy(content = content.copy(parts = parts))
}

/**
 * Returns the ids of [event]'s calls that its model step waits for: every call but a
 * [TaskAgentTool] delegation, whether it answers in the step, from the background or through the
 * caller, including toolset tools and `transfer_to_agent`, which [tools] does not hold.
 */
internal fun waitedCallIds(event: Event, tools: Map<String, BaseTool>): Set<String> =
  event
    .functionCalls()
    .filter { tools[it.name] !is TaskAgentTool }
    .mapNotNullTo(mutableSetOf()) { it.id }

/**
 * Returns the task delegations [owner] made that have no function response yet, across the live
 * [events] left after rewinds. Without a [scope] the scan ignores isolation scopes, because a
 * coordinator's delegation from an earlier turn sits in that turn's scope. A task agent that may
 * run in several scopes passes its own, which limits the calls but not the responses that answer
 * them.
 */
internal fun unresolvedTaskDelegations(
  events: List<Event>,
  owner: String,
  tools: Map<String, BaseTool>,
  scope: String? = null,
): List<FunctionCall> {
  val callsById = linkedMapOf<String, FunctionCall>()
  val answeredIds = mutableSetOf<String>()
  for (event in applyRewinds(events)) {
    if (event.author != owner && event.author != Role.USER) continue
    val callInScope = scope == null || event.isolationScope == scope
    for (part in event.content?.parts.orEmpty()) {
      val call = part.functionCall
      val callId = call?.id
      if (
        callInScope && call != null && !callId.isNullOrEmpty() && tools[call.name] is TaskAgentTool
      ) {
        callsById[callId] = call
      }
      part.functionResponse?.id?.let(answeredIds::add)
    }
  }
  return callsById.filterKeys { it !in answeredIds }.values.toList()
}

/**
 * Returns the `transfer_to_agent` call beside the task delegations of [event], which waits until
 * those tasks answer, as in Python; null when [event] delegates nothing or does not transfer.
 */
internal fun deferredTransferIn(event: Event, tools: Map<String, BaseTool>): FunctionCall? =
  event
    .functionCalls()
    .firstOrNull { it.name == TransferToAgentTool.TRANSFER_TO_AGENT_TOOL_NAME }
    ?.takeIf { taskDelegationsIn(event, tools).isNotEmpty() }

/**
 * Returns the deferred `transfer_to_agent` call [owner] made beside task delegations that no
 * response has answered yet, across the live [events]. A [scope] limits the calls as in
 * [unresolvedTaskDelegations].
 */
internal fun unansweredDeferredTransfer(
  events: List<Event>,
  owner: String,
  tools: Map<String, BaseTool>,
  scope: String? = null,
): FunctionCall? {
  val live = applyRewinds(events)
  val answeredIds = live.flatMap { it.functionResponses() }.mapNotNullTo(mutableSetOf()) { it.id }
  return live
    .filter { it.author == owner && (scope == null || it.isolationScope == scope) }
    .mapNotNull { deferredTransferIn(it, tools) }
    .lastOrNull { !it.id.isNullOrEmpty() && it.id !in answeredIds }
}

/**
 * The [Event.customMetadata] key under which a live step records the handoff target a callback set
 * beside its task delegations, so a resume hands off once those tasks answer.
 */
internal const val DEFERRED_HANDOFF_KEY = "adk_deferred_handoff"

/**
 * Returns the handoff target [owner]'s latest step recorded under [DEFERRED_HANDOFF_KEY], across
 * the live [events]; null once a later handoff of [owner] follows it, or, in a turn-based run, a
 * later model turn (live model audio has no role). A [scope] limits the events as in
 * [unresolvedTaskDelegations].
 */
internal fun pendingDeferredHandoff(
  events: List<Event>,
  owner: String,
  scope: String? = null,
): String? {
  var pending: String? = null
  for (event in applyRewinds(events)) {
    if (event.author != owner || (scope != null && event.isolationScope != scope)) continue
    val recorded = event.customMetadata?.get(DEFERRED_HANDOFF_KEY) as? String
    pending =
      when {
        recorded != null -> recorded
        event.actions.transferToAgent != null || event.content?.role == Role.MODEL -> null
        else -> pending
      }
  }
  return pending
}

/** Returns [event] without its `transfer_to_agent` responses and handoff, which wait for tasks. */
internal fun withoutTransferResponses(event: Event): Event {
  val content = event.content ?: return event
  val isTransfer = { part: Part ->
    part.functionResponse?.name == TransferToAgentTool.TRANSFER_TO_AGENT_TOOL_NAME
  }
  if (content.parts.none(isTransfer)) return event
  return event.copy(
    content = content.copy(parts = content.parts.filterNot(isTransfer)),
    actions = event.actions.copy(transferToAgent = null),
  )
}

/** Builds the response that answers a deferred transfer [call] and hands off to its target. */
internal fun transferResponseEvent(author: String, call: FunctionCall): Event =
  Event(
    author = author,
    content =
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              functionResponse =
                FunctionResponse(id = call.id, name = call.name, response = mapOf("result" to null))
            )
          ),
      ),
    actions = EventActions(transferToAgent = call.args["agent_name"] as? String),
  )

/**
 * Whether the task a delegation [call] started is still open in an invocation other than
 * [invocationId]: its scope, named by the call id, has events in [liveEvents], the session events
 * left after rewinds, and the latest is from elsewhere.
 */
internal fun taskWaitsInAnotherInvocation(
  liveEvents: List<Event>,
  call: FunctionCall,
  invocationId: String,
): Boolean {
  val callId = call.id ?: return false
  val latest = latestTaskEvent(liveEvents, callId) ?: return false
  // A finished task replays its output even if its answer was never recorded.
  return latest.invocationId != invocationId && !FinishTaskTool.isTerminalResponse(latest)
}

/**
 * Returns the recorded output of the task [call] started on [task] when it finished in an
 * invocation other than [invocationId] without its caller storing the answer, so the next run does
 * not run it twice. Returns null when the task must run: it lives in this invocation, did not
 * produce an output, failed, handed off, or left an open interrupt.
 */
internal fun finishedTaskOutput(
  liveEvents: List<Event>,
  call: FunctionCall,
  task: Node,
  invocationId: String,
): Any? {
  val callId = call.id ?: return null
  val latest = latestTaskEvent(liveEvents, callId) ?: return null
  // A task in this invocation already replays from its own history.
  val finishedIn = latest.invocationId?.takeIf { it != invocationId } ?: return null
  val finish =
    liveEvents.lastOrNull {
      it.invocationId == finishedIn &&
        it.isolationScope == callId &&
        FinishTaskTool.isTerminalResponse(it)
    } ?: return null
  // The task ran as `name@callId` under its delegating node, whose path may differ by invocation.
  val segment = BranchPath.segment(task.name, callId)
  val path = finish.nodeInfo?.path?.split('/') ?: return null
  val at = path.indexOf(segment).takeIf { it >= 0 } ?: return null
  val recovered =
    ResumeScan.scan(liveEvents, path.take(at).joinToString("/"), finishedIn)[segment] ?: return null
  return ResumeScan.intercept(task, recovered, dynamic = true)
    .takeIf {
      !it.shouldRun && it.output != null && it.interrupts.isEmpty() && it.transferToAgent == null
    }
    ?.output
}

/**
 * Latest in-turn event recorded in [callId]'s task scope. Out-of-turn answers can follow a task's
 * `finish_task` answer and are skipped.
 */
private fun latestTaskEvent(liveEvents: List<Event>, callId: String): Event? =
  liveEvents.lastOrNull {
    it.isolationScope == callId && it.customMetadata?.get(OUT_OF_TURN_ANSWER_KEY) != true
  }

/**
 * Builds the user-authored function response that answers a task delegation [call] with the task's
 * [output]: a map output is the response itself, anything else is wrapped under `output`.
 */
internal fun taskResponseEvent(call: FunctionCall, output: Any?): Event {
  val response = (output as? Map<*, *>)?.mapKeys { it.key.toString() } ?: mapOf("output" to output)
  return Event(
    author = Role.USER,
    content =
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              functionResponse =
                FunctionResponse(id = call.id, name = call.name, response = response)
            )
          ),
      ),
  )
}
