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

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.agents.AgentMode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.artifacts.ForwardingArtifactService
import com.google.adk.kt.events.Event
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.normalizedBySchema
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.State
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.jvm.JvmStatic

/**
 * A tool that wraps a [BaseAgent].
 *
 * This tool allows an agent to be called as a tool within a larger application. The agent's input
 * schema is used to define the tool's input parameters, and the agent's output is returned as the
 * tool's result: the text, code and code output of its last event with content or, if that has
 * none, the last error message it reported. If the agent pauses on an unresolved long-running call,
 * the tool returns an error message and does not skip summarization, since its nested session can't
 * resume. An [LlmAgent] whose tree sets an agent mode runs as a workflow node; any other agent
 * keeps the classic flow, so its tree may not set a mode. The agent itself can't be a single-turn
 * or task agent.
 *
 * @property agent The agent to wrap.
 * @property skipSummarization Whether to skip summarization of the agent output in the parent
 *   agent, unless the agent paused on an unresolved long-running call.
 * @property includePlugins Whether the parent runner's plugins should be propagated to the wrapped
 *   agent's runner. When `true` (the default), the wrapped agent observes the same plugins as the
 *   parent (their plugin callbacks fire for the child invocation). When `false`, the wrapped agent
 *   runs with no plugins.
 * @property propagateGroundingMetadata Whether grounding metadata produced by the wrapped agent
 *   should be propagated back to the parent invocation. Used by the built-in-tool workaround (e.g.
 *   [GoogleSearchAgentTool]) so the parent still surfaces the sub-agent's grounding metadata.
 */
open class AgentTool(
  val agent: BaseAgent,
  val skipSummarization: Boolean = false,
  val includePlugins: Boolean = true,
  val propagateGroundingMetadata: Boolean = false,
) : BaseTool(name = agent.name, description = agent.description) {

  init {
    require(agent is LlmAgent || !setsMode(agent)) {
      "AgentTool runs agent modes only under an LlmAgent, but '${agent.name}' is not one."
    }
    // A tree with modes runs on the node path, whose runner rejects a single-turn root.
    require(!isSingleTurn(agent)) {
      "AgentTool can't run the single-turn agent '${agent.name}' as a root."
    }
    // A task ends in a finish_task response with no text, so its output would be lost.
    require(!isTask(agent)) {
      "AgentTool can't run the task agent '${agent.name}'; add it to a chat agent's subAgents."
    }
  }

  private val inputSchema: Schema? by lazy { inputSchemaOf(agent) }

  override fun declaration(): FunctionDeclaration = agentToolDeclaration(inputSchema)

  override suspend fun run(context: ToolContext, args: Map<String, Any?>): String {
    if (skipSummarization) {
      context.actions.skipSummarization = true
    }

    val content =
      if (inputSchema != null) {
        val schema = inputSchema!!
        SchemaUtils.validateMapOnSchema(args, schema, argsName = "Input").getOrThrow()
        val text = Json.toJsonString(args.normalizedBySchema(schema))
        Content(role = Role.USER, parts = listOf(Part(text = text)))
      } else {
        val request =
          args[REQUEST_KEY] ?: throw IllegalArgumentException("Missing '$REQUEST_KEY' argument")
        Content(role = Role.USER, parts = listOf(Part(text = request.toString())))
      }

    // Run the wrapped agent in an isolated session so that it does not see the
    // parent's history and does not append its events to the parent session.
    val childAppName = context.invocationContext.session.key.appName
    val childSessionService = InMemorySessionService()
    // When [includePlugins] is true (the default), reuse the parent's plugins so the wrapped
    // agent's runner fires the same plugin callbacks as the parent.
    val childPlugins =
      if (includePlugins) context.invocationContext.pluginManager.plugins else emptyList()
    // A tree with modes runs as a node, as Python's AgentTool runs a root LlmAgent.
    val app =
      if (agent is LlmAgent && setsMode(agent)) {
        App(appName = childAppName, rootNode = agent, plugins = childPlugins)
      } else {
        App(appName = childAppName, rootAgent = agent, plugins = childPlugins)
      }
    val runner =
      InMemoryRunner(
        app = app,
        sessionService = childSessionService,
        // Share artifacts bidirectionally with the parent invocation: the wrapped agent reads
        // and writes through the parent's [ArtifactService], and each save is recorded into the
        // parent [ToolContext]'s `actions.artifactDelta`. Mirrors Python ADK 1.x
        // `ForwardingArtifactService(tool_context)`.
        artifactService = ForwardingArtifactService(context),
        skipClosingPlugins = includePlugins && childPlugins.isNotEmpty(),
      )

    // Seed the child session from the parent's merged session state, excluding ADK-internal
    // ("_adk") and temporary ("temp:") keys. Temp state is invocation-scoped and must not cross
    // into the child session.
    val parentState =
      context.context.state
        .filterKeys { key -> !key.startsWith("_adk") && !key.startsWith(State.TEMP_PREFIX) }
        .takeIf { it.isNotEmpty() }

    val childSession =
      childSessionService.createSession(
        key =
          SessionKey(
            appName = childAppName,
            userId = context.invocationContext.session.key.userId,
            id = null,
          ),
        state = parentState,
      )

    // As in ADK Python, text and grounding come from the last event with content, not a later one.
    var lastContentEvent: Event? = null
    var lastErrorMessage: String? = null
    val pendingToolIds = mutableSetOf<String>()
    runner
      .runAsync(
        userId = childSession.key.userId,
        sessionId = childSession.key.id!!,
        newMessage = content,
        runConfig = createChildRunConfig(context.invocationContext.runConfig),
      )
      .collect {
        pendingToolIds.addAll(it.longRunningToolIds)
        for (response in it.functionResponses()) {
          response.id?.let(pendingToolIds::remove)
        }
        if (it.content != null) lastContentEvent = it
        if (!it.errorMessage.isNullOrEmpty()) lastErrorMessage = it.errorMessage
        // Every event's state changes reach the caller, as in ADK Python; artifacts go per save.
        context.actions.stateDelta.putAll(it.actions.stateDelta)
      }

    // AgentTool discards its nested session, so an unresolved pause can't resume (Python parity).
    if (pendingToolIds.isNotEmpty()) {
      context.actions.skipSummarization = false
      logger.warn {
        "Agent '${agent.name}' paused with ${pendingToolIds.size} unresolved long-running tool" +
          " call(s), which AgentTool cannot resume because its nested session is discarded." +
          " Add it to a chat agent's subAgents if it needs to pause and resume."
      }
      return "Error: agent '${agent.name}' stopped waiting on unresolved long-running tool" +
        " call(s) (pending call ids: ${pendingToolIds.sorted()}), which AgentTool cannot resume."
    }

    if (propagateGroundingMetadata) {
      lastContentEvent?.groundingMetadata?.let {
        context.actions.stateDelta[GROUNDING_METADATA_TEMP_KEY] = it
      }
    }

    // Skips parts with no visible text, such as tool calls, so they can't hide the error message.
    val text =
      lastContentEvent
        ?.content
        ?.parts
        ?.filter { it.thought != true }
        ?.mapNotNull { it.visibleText().ifEmpty { null } }
        ?.joinToString("\n")
        .orEmpty()

    return text.ifEmpty { lastErrorMessage.orEmpty() }
  }

  /** Follows [callerRunConfig] but runs unary, as partial chunks would not be the final answer. */
  private fun createChildRunConfig(callerRunConfig: RunConfig?): RunConfig? =
    if (callerRunConfig == null || callerRunConfig.streamingMode == StreamingMode.NONE) {
      callerRunConfig
    } else {
      callerRunConfig.copy(streamingMode = StreamingMode.NONE)
    }

  /** Whether [agent] is a single-turn [LlmAgent]. */
  private fun isSingleTurn(agent: BaseAgent): Boolean =
    (agent as? LlmAgent)?.mode == AgentMode.SINGLE_TURN

  /** Whether [agent] is a task-mode [LlmAgent]. */
  private fun isTask(agent: BaseAgent): Boolean = (agent as? LlmAgent)?.mode == AgentMode.TASK

  /** Whether [agent] or any agent below it sets an agent mode. */
  private fun setsMode(agent: BaseAgent): Boolean =
    (agent as? LlmAgent)?.mode != null || agent.subAgents.any(::setsMode)

  /**
   * Fluent builder for [AgentTool], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var agent: BaseAgent? = null
    private var skipSummarization: Boolean = false
    private var includePlugins: Boolean = true
    private var propagateGroundingMetadata: Boolean = false

    fun agent(agent: BaseAgent): Builder = apply { this.agent = agent }

    fun skipSummarization(skipSummarization: Boolean): Builder = apply {
      this.skipSummarization = skipSummarization
    }

    fun includePlugins(includePlugins: Boolean): Builder = apply {
      this.includePlugins = includePlugins
    }

    fun propagateGroundingMetadata(propagateGroundingMetadata: Boolean): Builder = apply {
      this.propagateGroundingMetadata = propagateGroundingMetadata
    }

    fun build(): AgentTool =
      AgentTool(
        agent = checkNotNull(agent) { "AgentTool.Builder requires agent to be set." },
        skipSummarization = skipSummarization,
        includePlugins = includePlugins,
        propagateGroundingMetadata = propagateGroundingMetadata,
      )
  }

  companion object {
    private val logger = LoggerFactory.getLogger(AgentTool::class)

    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()

    internal const val REQUEST_KEY = "request"

    /** Temp state key under which propagated grounding metadata is stored. */
    private const val GROUNDING_METADATA_TEMP_KEY = "temp:_adk_grounding_metadata"
  }
}

/** Returns the text a user sees in this part: its text, code execution output, or code. */
private fun Part.visibleText(): String =
  text?.ifEmpty { null }
    ?: codeExecutionResult?.output?.ifEmpty { null }?.trimEnd('\n')
    ?: executableCode?.code.orEmpty()

/**
 * Returns the declaration of a tool that runs an agent: [inputSchema] as its parameters, or a
 * single required string `request` when the agent has none.
 */
internal fun BaseTool.agentToolDeclaration(inputSchema: Schema?): FunctionDeclaration =
  FunctionDeclaration(
    name = name,
    description = description,
    parameters =
      inputSchema
        ?: Schema(
          type = Type.OBJECT,
          properties = mapOf(AgentTool.REQUEST_KEY to Schema(type = Type.STRING)),
          required = listOf(AgentTool.REQUEST_KEY),
        ),
  )

/**
 * Finds the input schema of the first [LlmAgent] in a depth-first walk of [agent] and its first
 * sub-agent at each level, or null when there is none.
 */
internal fun inputSchemaOf(agent: BaseAgent): Schema? =
  when {
    agent is LlmAgent -> agent.inputSchema
    agent.subAgents.isNotEmpty() -> inputSchemaOf(agent.subAgents.first())
    else -> null
  }
