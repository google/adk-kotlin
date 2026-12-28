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

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.CacheMetadata
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.mapper
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.smartTruncate
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.tools.AgentTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.mcp.McpTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.UsageMetadata
import com.google.auth.Credentials
import com.google.cloud.bigquery.BigQuery
import com.google.cloud.bigquery.BigQueryException
import com.google.cloud.bigquery.BigQueryOptions
import com.google.cloud.bigquery.Clustering
import com.google.cloud.bigquery.StandardTableDefinition
import com.google.cloud.bigquery.TableId
import com.google.cloud.bigquery.TableInfo
import com.google.cloud.bigquery.TimePartitioning
import java.math.BigDecimal
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An ADK [Plugin] that records agent execution events to a BigQuery table. If the destination table
 * does not exist, the plugin automatically creates and configures the partitioned table on first
 * use. Rows are queued and written in the background in batches with the BigQuery Storage Write
 * API; call [close] when done to write the rows still queued.
 */
class BigQueryAgentAnalyticsPlugin
internal constructor(
  private val config: BigQueryLoggerConfig,
  explicitBigQuery: BigQuery?,
  private val ioContext: CoroutineContext,
  private val timeSource: TimeSource,
  private val createRowWriter: (Credentials?) -> RowWriter,
  private val createOffloader: (Credentials?) -> ContentOffloader = { credentials ->
    GcsOffloader.create(config, credentials, ioContext)
  },
  createBigQuery: (BigQueryLoggerConfig) -> BigQuery = Companion::createBigQuery,
  private val closeExecutor: ExecutorService = WRITER_CLOSE_EXECUTOR,
) : Plugin {

  override val name: String = "bigquery_agent_analytics"

  // Null for a disabled plugin, which never looks up credentials.
  private val bigQuery: BigQuery? =
    explicitBigQuery ?: if (config.enabled) createBigQuery(config) else null

  @Volatile private var tableEnsured = false
  private val mutex = Mutex()
  // Written under the mutex by the table setup, and read without it by the callbacks.
  @Volatile private var lastCheckTime: TimeMark? = null
  // The views have a lock of their own, since they are created apart from the table and the rows.
  private val viewsMutex = Mutex()
  // Views left to create; cleared once a pass completes, updated as each view succeeds.
  private val remainingViews: MutableSet<String> =
    ConcurrentHashMap.newKeySet<String>().apply {
      if (config.createViews) addAll(BigQueryUtils.EVENT_VIEW_TYPES)
    }
  private val traceManager = TraceManager()
  // -1 means unlimited.
  private val maxContentLength =
    if (config.maxContentLength == -1) Int.MAX_VALUE else config.maxContentLength
  private val parser = Parser(maxContentLength, config.connectionId, config.gcsPathPrefix)
  // Shared by every pipeline, so counts outlive a close.
  private val drops = DropCounter()
  private val pipelineLock = Any()
  // Guarded by pipelineLock.
  private var pipeline: Pipeline? = null
  // Null unless parts can be offloaded, since only content_parts references an upload.
  private val offloader: ContentOffloader? by lazy {
    if (!config.enabled || config.gcsBucketName == null || !config.logMultiModalContent) {
      null
    } else {
      // Uploads use the identity that creates the table, unscoped so that GCS adds its own scopes.
      createOffloader(bigQuery?.options?.credentials)
    }
  }
  // Callers of close wait for one in progress, so that the shutdown hook does not end it early.
  private val closeLock = Any()

  init {
    // An upload is referenced only from content_parts, which is not logged.
    if (config.enabled && config.gcsBucketName != null && !config.logMultiModalContent) {
      logger.warn {
        "GCS offload disabled: logMultiModalContent is false, so content_parts, which would " +
          "reference the uploads, is not logged; long text is truncated inline and binary " +
          "parts are not stored."
      }
    }
  }

  /**
   * Creates a plugin that logs to the table [config] names.
   *
   * @param config Where and what to log.
   * @param bigQuery Client that creates and upgrades the table and its views; the Storage Write API
   *   writes the rows, and parts are uploaded to [BigQueryLoggerConfig.gcsBucketName], with this
   *   client's credentials. If `null`, a client is created from [config] unless it disables the
   *   plugin.
   * @param ioContext Context that blocking BigQuery calls and the background writer run in.
   * @param timeSource Clock for the interval between attempts to create the table.
   */
  constructor(
    config: BigQueryLoggerConfig,
    bigQuery: BigQuery? = null,
    @Suppress("GlobalCoroutineDispatchers") ioContext: CoroutineContext = Dispatchers.IO,
    timeSource: TimeSource = TimeSource.Monotonic,
  ) : this(
    config,
    bigQuery,
    ioContext,
    timeSource,
    createRowWriter = { credentials -> StorageWriteApiWriter.create(config, credentials) },
  )

  override suspend fun onUserMessage(
    invocationContext: InvocationContext,
    userMessage: Content,
  ): Content {
    if (!config.enabled) return userMessage
    guarded("onUserMessage") {
      val job = currentCoroutineContext()[Job]
      traceManager.openInvocation(invocationContext, job)
      logEvent(EventType.USER_MESSAGE_RECEIVED, invocationContext, userMessage)

      for (part in userMessage.parts) {
        val functionResponse = part.functionResponse ?: continue
        val responseName = functionResponse.name
        val hitlEvent = HITL_EVENT_TYPES[responseName]
        val result = smartTruncate(functionResponse.response, maxContentLength)
        logEvent(
          eventType =
            if (hitlEvent != null) hitlEvent + EventType.COMPLETED_SUFFIX
            else EventType.TOOL_COMPLETED,
          invocationContext = invocationContext,
          content = mapOf("tool" to responseName, "result" to result.toPlainValue()),
          isContentTruncated = result.isTruncated,
          // Only a resumed long-running tool gets the pair keys.
          eventData =
            EventData(
              adkExtras =
                if (hitlEvent == null) pairKeys(responseName, functionResponse.id) else emptyMap()
            ),
        )
      }
    }
    return userMessage
  }

  override suspend fun beforeRun(
    invocationContext: InvocationContext
  ): CallbackChoice<Unit, Content> {
    if (!config.enabled) return CallbackChoice.Continue(Unit)
    guarded("beforeRun") {
      val job = currentCoroutineContext()[Job]
      traceManager.openInvocation(invocationContext, job)
      logEvent(EventType.INVOCATION_STARTING, invocationContext)
    }
    return CallbackChoice.Continue(Unit)
  }

  /**
   * Logs the rows of an event that an agent yields, such as for its state delta or compaction.
   *
   * The built-in compactors append their compactions straight to the session, where no plugin sees
   * them, so those compactions get no `EVENT_COMPACTION` row and stay out of its view.
   */
  override suspend fun onEvent(invocationContext: InvocationContext, event: Event): Event {
    if (!config.enabled) return event
    guarded("onEvent") { logEventRows(invocationContext, event) }
    return event
  }

  private suspend fun logEventRows(invocationContext: InvocationContext, event: Event) {
    // Short-circuited model call skips afterModel, so its span closes here.
    if (!event.partial) {
      val unusedClosed = traceManager.popSpan(invocationContext, LLM_REQUEST_KIND)
    }
    if (event.actions.stateDelta.isNotEmpty()) {
      logEvent(
        eventType = EventType.STATE_DELTA,
        invocationContext = invocationContext,
        eventData =
          EventData(
            extraAttributes = mapOf("state_delta" to event.actions.stateDelta),
            sourceEvent = event,
          ),
      )
    }

    // Each action below gets a row of its own, besides any other row of the same event.
    val transferTarget = event.actions.transferToAgent
    if (!transferTarget.isNullOrEmpty()) {
      logEvent(
        eventType = EventType.AGENT_TRANSFER,
        invocationContext = invocationContext,
        content = mapOf("from_agent" to event.author, "to_agent" to transferTarget),
        eventData = EventData(sourceEvent = event),
      )
    }
    event.actions.compaction?.let { compaction ->
      val formatted = parser.formatContent(compaction.compactedContent)
      logEvent(
        eventType = EventType.EVENT_COMPACTION,
        invocationContext = invocationContext,
        // Epoch seconds, exact to the millisecond.
        content =
          Collections.unmodifiableMap(
            mapOf(
              "start_timestamp" to BigDecimal.valueOf(compaction.startTimestamp, 3),
              "end_timestamp" to BigDecimal.valueOf(compaction.endTimestamp, 3),
              "compacted_content" to formatted.text,
            )
          ),
        isContentTruncated = formatted.isChanged,
        // The content is read-only, so no formatter's edit in place skips the parser.
        isContentPreformatted = true,
        eventData = EventData(sourceEvent = event),
      )
    }
    val agentState = event.actions.agentState
    val endOfAgent = event.actions.endOfAgent
    if (agentState != null || endOfAgent) {
      // Redacted and bounded before a content formatter sees it.
      val truncatedState = agentState?.let { smartTruncate(typedDataToPlain(it), maxContentLength) }
      logEvent(
        eventType = EventType.AGENT_STATE_CHECKPOINT,
        invocationContext = invocationContext,
        content =
          mapOf("agent_state" to truncatedState?.toPlainValue(), "end_of_agent" to endOfAgent),
        isContentTruncated = truncatedState?.isTruncated ?: false,
        eventData = EventData(sourceEvent = event),
      )
    }

    event.content?.parts?.let { parts ->
      val longRunningIds = event.longRunningToolIds
      for (part in parts) {
        val functionCall = part.functionCall
        if (functionCall != null) {
          val callName = functionCall.name
          val hitlEvent = HITL_EVENT_TYPES[callName]
          if (hitlEvent != null) {
            val truncatedResult = smartTruncate(functionCall.args, maxContentLength)
            logEvent(
              eventType = hitlEvent,
              invocationContext = invocationContext,
              content = mapOf("tool" to callName, "args" to truncatedResult.toPlainValue()),
              isContentTruncated = truncatedResult.isTruncated,
              eventData = EventData(sourceEvent = event),
            )
          }
          if (functionCall.id != null && longRunningIds.contains(functionCall.id)) {
            val truncatedResult = smartTruncate(functionCall.args, maxContentLength)
            logEvent(
              eventType = EventType.TOOL_PAUSED,
              invocationContext = invocationContext,
              content = mapOf("tool" to callName, "args" to truncatedResult.toPlainValue()),
              isContentTruncated = truncatedResult.isTruncated,
              eventData =
                EventData(adkExtras = pairKeys(callName, functionCall.id), sourceEvent = event),
            )
          }
        }
        val functionResponse = part.functionResponse ?: continue
        val hitlEvent = HITL_EVENT_TYPES[functionResponse.name] ?: continue
        val truncatedResult = smartTruncate(functionResponse.response, maxContentLength)
        logEvent(
          eventType = hitlEvent + EventType.COMPLETED_SUFFIX,
          invocationContext = invocationContext,
          content =
            mapOf("tool" to functionResponse.name, "result" to truncatedResult.toPlainValue()),
          isContentTruncated = truncatedResult.isTruncated,
          eventData = EventData(sourceEvent = event),
        )
      }
    }

    event.customMetadata?.let { meta ->
      val a2aKeys = meta.filterKeys { it.startsWith(BigQueryUtils.A2A_PREFIX) }
      val responsePayload = a2aKeys[BigQueryUtils.A2A_RESPONSE_KEY]
      if (a2aKeys[BigQueryUtils.A2A_REQUEST_KEY] != null || responsePayload != null) {
        val response =
          if (responsePayload != null) smartTruncate(responsePayload, maxContentLength) else null
        val a2aMetadata = smartTruncate(a2aKeys, maxContentLength)
        logEvent(
          eventType = EventType.A2A_INTERACTION,
          invocationContext = invocationContext,
          content = response?.toPlainValue(),
          isContentTruncated = a2aMetadata.isTruncated || response?.isTruncated == true,
          eventData =
            EventData(
              extraAttributes = mapOf("a2a_metadata" to a2aMetadata.toPlainValue()),
              sourceEvent = event,
            ),
        )
      }
    }

    // Partial, function-call-containing, and long-running tool events are not responses.
    if (
      event.isFinalResponse &&
        !event.partial &&
        event.functionCalls().isEmpty() &&
        event.functionResponses().isEmpty() &&
        event.longRunningToolIds.isEmpty()
    ) {
      val visibleTexts =
        event.content
          ?.parts
          .orEmpty()
          .filter { it.thought != true }
          .mapNotNull { it.text?.ifEmpty { null } }
      if (visibleTexts.isNotEmpty()) {
        val formatted = parser.formatText(visibleTexts)
        val extraAttributes =
          mapOf(
            "source_event_id" to event.id,
            "source_event_author" to event.author,
            "source_event_branch" to event.branch,
          )
        logEvent(
          eventType = EventType.AGENT_RESPONSE,
          invocationContext = invocationContext,
          content = mapOf("response" to formatted.text),
          isContentTruncated = formatted.isChanged,
          isContentPreformatted = true,
          eventData = EventData(extraAttributes = extraAttributes, sourceEvent = event),
        )
      }
    }
  }

  override suspend fun afterRun(invocationContext: InvocationContext) {
    if (!config.enabled) return
    try {
      guarded("afterRun") {
        logEvent(
          eventType = EventType.INVOCATION_COMPLETED,
          invocationContext = invocationContext,
          eventData = closeSpan(invocationContext, TraceManager.INVOCATION_KIND),
        )
      }
    } finally {
      traceManager.endInvocation(invocationContext)
    }
    if (config.flushOnRunEnd) guarded("afterRun") { flush() }
  }

  override suspend fun onRunError(invocationContext: InvocationContext, error: Throwable) {
    if (!config.enabled) return
    try {
      guarded("onRunError") {
        val completedData = closeSpan(invocationContext, TraceManager.INVOCATION_KIND)
        val traceback = JsonFormatter.sanitizeText(formatTraceback(error), maxContentLength)
        logEvent(
          eventType = EventType.INVOCATION_ERROR,
          invocationContext = invocationContext,
          content = mapOf("error_traceback" to traceback.text),
          isContentTruncated = traceback.isChanged,
          // Redacted and cut already; the parser would turn a bracket-led traceback into a marker.
          isContentPreformatted = true,
          eventData =
            completedData.copy(status = STATUS_ERROR, errorMessage = formatErrorMessage(error)),
        )
      }
    } finally {
      traceManager.endInvocation(invocationContext)
    }
    if (config.flushOnRunEnd) guarded("onRunError") { flush() }
  }

  override suspend fun beforeAgent(
    context: CallbackContext
  ): CallbackChoice<EventActions, Content> {
    if (!config.enabled) return CallbackChoice.Continue(EventActions())
    guarded("beforeAgent") {
      val invocationContext = context.invocationContext
      val agent = invocationContext.agent
      val unusedSpanId = traceManager.pushAgentSpan(invocationContext, agentSpanKind(agent))
      val llmAgent = agent as? LlmAgent
      logEvent(
        EventType.AGENT_STARTING,
        invocationContext,
        content = instructionText(llmAgent?.instruction),
        eventData =
          EventData(
            model = llmAgent?.model?.name,
            extraAttributes = agentStartingAttributes(agent, llmAgent),
          ),
      )
    }
    return CallbackChoice.Continue(EventActions())
  }

  override suspend fun afterAgent(context: CallbackContext): CallbackChoice<Unit, Content> {
    if (!config.enabled) return CallbackChoice.Continue(Unit)
    guarded("afterAgent") {
      val invocationContext = context.invocationContext
      val completedData = closeAgentSpan(invocationContext, requireOwned = false)
      logEvent(EventType.AGENT_COMPLETED, invocationContext, eventData = completedData)
    }
    return CallbackChoice.Continue(Unit)
  }

  override suspend fun onAgentError(context: CallbackContext, error: Throwable) {
    if (!config.enabled) return
    guarded("onAgentError") {
      val invocationContext = context.invocationContext
      // Pops only a span this agent pushed: it can fail before the push or after the pop.
      val completedData = closeAgentSpan(invocationContext, requireOwned = true)
      val traceback = JsonFormatter.sanitizeText(formatTraceback(error), maxContentLength)
      logEvent(
        eventType = EventType.AGENT_ERROR,
        invocationContext = invocationContext,
        content = mapOf("error_traceback" to traceback.text),
        isContentTruncated = traceback.isChanged,
        // Redacted and cut already; the parser would replace a bracket-led traceback with a marker.
        isContentPreformatted = true,
        eventData =
          completedData.copy(status = STATUS_ERROR, errorMessage = formatErrorMessage(error)),
      )
    }
  }

  override suspend fun beforeModel(
    context: CallbackContext,
    request: LlmRequest,
  ): CallbackChoice<LlmRequest, LlmResponse> {
    if (!config.enabled) return CallbackChoice.Continue(request)
    guarded("beforeModel") {
      traceManager.clearStashedModelSpan(context)
      val generationConfig = request.config
      val llmConfig =
        mapOf(
            "temperature" to generationConfig.temperature,
            "top_p" to generationConfig.topP,
            "top_k" to generationConfig.topK,
            "candidate_count" to generationConfig.candidateCount,
            "max_output_tokens" to generationConfig.maxOutputTokens,
            "stop_sequences" to generationConfig.stopSequences,
            "presence_penalty" to generationConfig.presencePenalty,
            "frequency_penalty" to generationConfig.frequencyPenalty,
            "response_mime_type" to generationConfig.responseMimeType,
            "response_schema" to generationConfig.responseSchema,
            "seed" to generationConfig.seed,
            "response_logprobs" to generationConfig.responseLogprobs,
          )
          .filterValues { it != null }
      val tools =
        generationConfig.tools
          .orEmpty()
          .flatMap { it.functionDeclarations.orEmpty() }
          .map(::toolDeclaration)
      val attributes = buildMap {
        if (llmConfig.isNotEmpty()) put("llm_config", llmConfig)
        val labels = generationConfig.labels
        if (!labels.isNullOrEmpty()) put("labels", labels)
        if (tools.isNotEmpty()) put("tools", tools)
      }

      // Closes a short-circuited request whose response event was never seen.
      val unusedStale = traceManager.popSpan(context.invocationContext, LLM_REQUEST_KIND)
      val unusedSpanId = traceManager.pushSpan(context.invocationContext, LLM_REQUEST_KIND)
      logEvent(
        EventType.LLM_REQUEST,
        context.invocationContext,
        content = request,
        eventData = EventData(model = request.model?.name, extraAttributes = attributes),
      )
    }
    return CallbackChoice.Continue(request)
  }

  override suspend fun afterModel(context: CallbackContext, response: LlmResponse): LlmResponse {
    if (!config.enabled) return response
    guarded("afterModel") {
      val invocationContext = context.invocationContext
      // The response answers a failed call, so its rows go on the span that the failure stashed.
      val stashed = traceManager.recordStashedModelResponse(context, response.partial)
      if (stashed != null) {
        logEvent(
          EventType.LLM_RESPONSE,
          invocationContext,
          content = response,
          eventData = recoveredResponseData(stashed, response),
        )
        return@guarded
      }
      val spanId = traceManager.getCurrentSpanId(invocationContext)
      if (spanId != null) traceManager.recordFirstToken(invocationContext, spanId)
      // Read before popSpan drops the record that holds the first-token time.
      val timeToFirstToken =
        if (spanId != null) traceManager.timeToFirstToken(invocationContext, spanId) else null
      // A streaming chunk leaves the model call's span open.
      val popped =
        if (response.partial) null else traceManager.popSpan(invocationContext, LLM_REQUEST_KIND)
      val eventData =
        EventData(
          errorMessage = if (response.partial) null else response.errorMessage,
          latency =
            when {
              !response.partial -> popped?.duration
              spanId != null -> traceManager.elapsed(invocationContext, spanId)
              else -> null
            },
          timeToFirstToken = timeToFirstToken,
          modelVersion = response.modelVersion,
          spanIdOverride = popped?.spanId,
          parentSpanIdOverride = popped?.parentSpanId,
          extraAttributes = llmResponseAttributes(response),
        )
      logEvent(EventType.LLM_RESPONSE, invocationContext, content = response, eventData = eventData)
    }
    return response
  }

  override suspend fun onModelError(
    context: CallbackContext,
    request: LlmRequest,
    error: Throwable,
  ): CallbackChoice<Unit, LlmResponse> {
    if (!config.enabled) return CallbackChoice.Continue(Unit)
    guarded("onModelError") {
      val invocationContext = context.invocationContext
      val span = traceManager.popSpanRecord(invocationContext, LLM_REQUEST_KIND)
      // Stashed before the error row is logged, so that a response finds it even if that fails.
      if (span != null) traceManager.stashModelSpan(context, span)
      val popped = span?.toRecordData()
      val eventData =
        EventData(
          status = STATUS_ERROR,
          errorMessage = error.message,
          latency = popped?.duration,
          spanIdOverride = popped?.spanId,
          parentSpanIdOverride =
            popped?.parentSpanId ?: traceManager.getCurrentSpanId(invocationContext),
        )
      logEvent(EventType.LLM_ERROR, invocationContext, content = null, eventData = eventData)
    }
    return CallbackChoice.Continue(Unit)
  }

  override suspend fun beforeTool(
    context: ToolContext,
    tool: BaseTool,
    args: Map<String, Any?>,
  ): CallbackChoice<Map<String, Any?>, Map<String, Any?>> {
    if (!config.enabled) return CallbackChoice.Continue(args)
    guarded("beforeTool") {
      traceManager.clearToolErrorRecorded(context)
      val opId = toolOperationId(context)
      val truncatedArgs = smartTruncate(args, maxContentLength)
      val contentMap =
        mapOf(
          "tool" to tool.name,
          "args" to truncatedArgs.toPlainValue(),
          "tool_origin" to getToolOrigin(tool),
        )
      val toolSpan = traceManager.pushSpanRecord(context.invocationContext, TOOL_KIND, opId)
      val startingData =
        EventData(spanIdOverride = toolSpan.spanId, parentSpanIdOverride = toolSpan.parentSpanId)
      logEvent(
        EventType.TOOL_STARTING,
        context.invocationContext,
        content = contentMap,
        isContentTruncated = truncatedArgs.isTruncated,
        eventData = startingData,
      )
    }
    return CallbackChoice.Continue(args)
  }

  override suspend fun afterTool(
    context: ToolContext,
    tool: BaseTool,
    args: Map<String, Any?>,
    result: Map<String, Any?>,
  ): Map<String, Any?> {
    if (!config.enabled) return result
    guarded("afterTool") {
      // The result answers an error whose row already closed the call, so it gets no row.
      if (traceManager.consumeToolErrorRecorded(context)) return@guarded
      val invocationContext = context.invocationContext
      traceManager.ensureInvocationSpan(invocationContext)
      // A filtered-out error row left the call's span stashed for this row to close.
      val popped =
        traceManager.consumeStashedToolSpan(context)
          ?: releaseToolOperationId(context)?.let {
            traceManager.popSpan(invocationContext, TOOL_KIND, it)
          }
      val truncationResult = smartTruncate(result, maxContentLength)
      val contentMap =
        mapOf(
          "tool" to tool.name,
          "result" to truncationResult.toPlainValue(),
          "tool_origin" to getToolOrigin(tool),
        )
      val eventData =
        EventData(
          latency = popped?.duration,
          spanIdOverride = popped?.spanId,
          parentSpanIdOverride = popped?.parentSpanId,
        )
      logEvent(
        eventType = EventType.TOOL_COMPLETED,
        invocationContext = invocationContext,
        content = contentMap,
        isContentTruncated = truncationResult.isTruncated,
        eventData = eventData,
      )
    }
    return result
  }

  override suspend fun onToolError(
    context: ToolContext,
    tool: BaseTool,
    args: Map<String, Any?>,
    error: Throwable,
  ): CallbackChoice<Unit, Map<String, Any?>> {
    if (!config.enabled) return CallbackChoice.Continue(Unit)
    guarded("onToolError") {
      val invocationContext = context.invocationContext
      traceManager.ensureInvocationSpan(invocationContext)
      val span =
        releaseToolOperationId(context)?.let {
          traceManager.popSpanRecord(invocationContext, TOOL_KIND, it)
        }
      val popped = span?.toRecordData()
      val truncationResult = smartTruncate(args, maxContentLength)
      val contentMap =
        mapOf(
          "tool" to tool.name,
          "args" to truncationResult.toPlainValue(),
          "tool_origin" to getToolOrigin(tool),
        )
      val eventData =
        EventData(
          status = STATUS_ERROR,
          errorMessage = formatErrorMessage(error),
          latency = popped?.duration,
          spanIdOverride = popped?.spanId,
          parentSpanIdOverride = popped?.parentSpanId,
        )
      // Recorded before the error row is logged, so that a result finds it even if that fails.
      if (isLogged(EventType.TOOL_ERROR)) {
        traceManager.markToolErrorRecorded(context)
      } else if (span != null) {
        traceManager.stashFilteredToolSpan(context, span)
      }
      logEvent(
        eventType = EventType.TOOL_ERROR,
        invocationContext = invocationContext,
        content = contentMap,
        isContentTruncated = truncationResult.isTruncated,
        eventData = eventData,
      )
    }
    return CallbackChoice.Continue(Unit)
  }

  /**
   * Waits until every row logged before the call is written to BigQuery or dropped.
   *
   * While it waits, queued rows are written without waiting for their batch to fill.
   */
  suspend fun flush() {
    synchronized(pipelineLock) { pipeline?.processor }?.flush()
  }

  /**
   * Returns how many rows were dropped so far for each reason, such as `queue_full` or
   * `retry_exhausted`. Every reason is listed, even one with no drops.
   */
  fun getDropStats(): Map<String, Long> = drops.snapshot()

  /**
   * Writes the rows still queued, waiting up to [BigQueryLoggerConfig.shutdownTimeout], and
   * releases the write client; the next row logged starts a new one. Views still being created get
   * the rest of that time, and any that are left are created once this plugin logs a row again.
   */
  override fun close() {
    synchronized(closeLock) {
      // Kept until shutdown returns, so that a flush meanwhile waits for the rows to be written.
      val stopping = synchronized(pipelineLock) { pipeline }
      if (stopping != null) {
        try {
          val timeout = config.shutdownTimeout.toKotlinDuration()
          val start = TimeSource.Monotonic.markNow()
          stopping.processor.shutdown(timeout)
          closeWriter(stopping.writer, within = timeout - start.elapsedNow())
          stopping.views?.let { closeViews(it, within = timeout - start.elapsedNow()) }
        } finally {
          openPlugins.remove(this)
          synchronized(pipelineLock) { pipeline = null }
        }
      }
      traceManager.clear()
    }
  }

  // The first row after a close starts a new pipeline.
  private fun getOrStartProcessor(): BatchProcessor =
    synchronized(pipelineLock) { (pipeline ?: startPipeline().also { pipeline = it }).processor }

  private fun startPipeline(): Pipeline {
    // Rows are written as the same identity that creates the table.
    val writer = createRowWriter(bigQuery?.options?.scopedCredentials)
    val views = if (config.createViews) newViewCreation() else null
    val processor =
      BatchProcessor(
        writer = writer,
        batchSize = config.batchSize,
        flushInterval = config.batchFlushInterval.toKotlinDuration(),
        queueMaxSize = config.queueMaxSize,
        retryConfig = config.retryConfig,
        context = ioContext,
        drops = drops,
        // The table is set up by the writer's coroutine, so that no callback waits for it.
        prepare = { prepareForWrite(views) },
      )
    try {
      registerShutdownHook()
    } catch (e: IllegalStateException) {
      logger.debug { "JVM is shutting down; rows logged now are written only if close runs." }
    }
    openPlugins.add(this)
    return Pipeline(processor, writer, views)
  }

  // Returns the view creation of a pipeline, which starts it once the table is ready.
  @Suppress("UnsafeCoroutineCrossing") // It shares immutable state and what viewsMutex guards.
  private fun newViewCreation(): Job {
    // Its own job, so that only the close of the pipeline cancels it, whatever job ioContext has.
    val scope = CoroutineScope(ioContext + Job() + CoroutineName("bigquery-analytics-views"))
    return scope.launch(start = CoroutineStart.LAZY) { ensureViewsOnce() }
  }

  // Gives the view creation the time that the close has left, then cancels it.
  private fun closeViews(views: Job, within: Duration) {
    try {
      // One that never started, for want of the table, would never end.
      if (views.isActive) {
        val done = CountDownLatch(1)
        views.invokeOnCompletion { done.countDown() }
        if (!done.await(within.inWholeNanoseconds, TimeUnit.NANOSECONDS)) {
          logger.warn {
            "The close stopped the creation of the BigQuery analytics views; the next row " +
              "logged starts it again."
          }
        }
      }
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    } finally {
      views.cancel()
    }
  }

  // The client can wait minutes for writes still in flight, so it closes on another thread.
  private fun closeWriter(writer: RowWriter, within: Duration) {
    val closing =
      try {
        closeExecutor.submit(
          Runnable {
            try {
              writer.close()
            } catch (e: Exception) {
              logger.warn { "Closing the BigQuery write client failed: ${e::class.simpleName}" }
            }
          }
        )
      } catch (e: RejectedExecutionException) {
        logger.warn { "Too many BigQuery write clients are closing; left one open." }
        return
      }
    try {
      val unused = closing.get(within.inWholeNanoseconds.coerceAtLeast(1), TimeUnit.NANOSECONDS)
    } catch (e: TimeoutException) {
      // The close is not cancelled, so that it still ends the writes in flight.
    } catch (e: ExecutionException) {
      val failure = e.cause?.let { it::class.simpleName }
      logger.warn { "Closing the BigQuery write client failed: $failure" }
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }

  // Exceptions without a message, or whose message getter throws, are named by their class.
  private fun formatErrorMessage(error: Throwable): String {
    val message =
      try {
        error.message
      } catch (e: Exception) {
        null
      }
    return message?.ifEmpty { null } ?: error::class.simpleName ?: error.javaClass.name
  }

  // The error's stack trace, or only its class name if printing fails, as when its message throws.
  private fun formatTraceback(error: Throwable): String =
    try {
      error.stackTraceToString()
    } catch (e: Exception) {
      error::class.simpleName ?: error.javaClass.name
    }

  // Appends [note] to [error], which is already cut to the budget, and cuts the two to it again.
  private fun withFormatterNote(
    error: JsonFormatter.SanitizedText?,
    note: String,
  ): JsonFormatter.SanitizedText {
    val combined = if (error == null || error.text.isEmpty()) note else "${error.text}; $note"
    val text = JsonFormatter.truncate(combined, maxContentLength)
    return JsonFormatter.SanitizedText(text, error?.isChanged == true || text != combined)
  }

  // Whether the allowlist and the denylist let rows of [eventType] be logged.
  private fun isLogged(eventType: String): Boolean =
    (config.eventAllowlist.isEmpty() || eventType in config.eventAllowlist) &&
      eventType !in config.eventDenylist

  private suspend fun logEvent(
    eventType: String,
    invocationContext: InvocationContext,
    content: Any? = null,
    isContentTruncated: Boolean = false,
    isContentPreformatted: Boolean = false,
    eventData: EventData = EventData(),
  ) {
    if (!isLogged(eventType)) return

    val errorMessage =
      eventData.errorMessage?.let { JsonFormatter.sanitizeText(it, maxContentLength) }
    var formattedContent = content
    var formatterNote: String? = null
    if (config.contentFormatter != null && content != null) {
      try {
        formattedContent = config.contentFormatter.invoke(content, eventType)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // The formatter is a redaction boundary.
        val failure = e::class.simpleName ?: "<unknown class>"
        logger.warn { "Content formatter failed for $eventType: $failure" }
        formattedContent = FORMATTER_FAILED
        formatterNote = "content_formatter raised $failure"
      }
    }
    val loggedError =
      if (formatterNote == null) errorMessage else withFormatterNote(errorMessage, formatterNote)

    // Until a failed setup is tried again, rows are dropped here, before their parts are uploaded.
    if (isInSetupRetryWindow()) {
      drops.add(BatchProcessor.SETUP_UNAVAILABLE)
      logger.debug { "Table is not created, skipping event logging" }
      return
    }

    val currentSpans = traceManager.getCurrentSpanAndParent(invocationContext)
    val traceId = traceManager.getTraceId(invocationContext)
    val spanId = eventData.spanIdOverride ?: currentSpans.spanId
    val latencyMap = extractLatency(eventData)
    val attributes = smartTruncate(getAttributes(eventData, invocationContext), maxContentLength)
    val parsed =
      if (isContentPreformatted && formattedContent === content) {
        Parser.ParsedContent(
          emptyList(),
          EXACT_DECIMAL_MAPPER.valueToTree(formattedContent),
          isTruncated = false,
        )
      } else {
        parser.parse(formattedContent, traceId, spanId.orEmpty(), offloader)
      }

    val row =
      mapOf<String, Any?>(
        "timestamp" to Instant.now(),
        "event_id" to UUID.randomUUID().toString().replace("-", ""),
        "event_type" to eventType,
        "agent" to invocationContext.agent.name,
        "session_id" to invocationContext.session.key.id,
        "invocation_id" to invocationContext.invocationId,
        "user_id" to invocationContext.session.key.userId,
        "trace_id" to traceId,
        "span_id" to spanId,
        "parent_span_id" to (eventData.parentSpanIdOverride ?: currentSpans.parentSpanId),
        "status" to (eventData.status ?: STATUS_OK),
        "error_message" to loggedError?.text,
        "latency_ms" to if (latencyMap != null) mapper.writeValueAsString(latencyMap) else null,
        "attributes" to mapper.writeValueAsString(attributes.node),
        "content_parts" to
          if (config.logMultiModalContent) {
            parsed.parts.mapNotNull { JsonFormatter.toKotlinObject(it) }
          } else {
            emptyList<Any>()
          },
        "content" to if (parsed.content.isNull) null else mapper.writeValueAsString(parsed.content),
        "is_truncated" to
          (isContentTruncated ||
            parsed.isTruncated ||
            loggedError?.isChanged == true ||
            attributes.isTruncated),
      )

    getOrStartProcessor().append(row, isTerminal = eventType in TERMINAL_EVENT_TYPES)
  }

  // Whether the table is ready for rows; once it is, the views start, and no row waits for them.
  private suspend fun prepareForWrite(views: Job?): Boolean {
    if (!ensureTableExistsOnce()) return false
    views?.start()
    return true
  }

  private suspend fun ensureTableExistsOnce(): Boolean {
    if (tableEnsured) return true

    mutex.withLock {
      if (tableEnsured) return true
      if (isInSetupRetryWindow()) return false

      if (ensureTableExists()) {
        tableEnsured = true
        return true
      }
      // Only a failed attempt starts the retry interval; a cancelled one throws before this.
      lastCheckTime = timeSource.markNow()
      return false
    }
  }

  // Whether the table setup failed so recently that it is not attempted again yet.
  private fun isInSetupRetryWindow(): Boolean {
    if (tableEnsured) return false
    val elapsed = lastCheckTime?.elapsedNow() ?: return false
    return elapsed < TABLE_CREATION_RETRY_INTERVAL
  }

  // Stays in the writer's coroutine: under a job of ioContext, a close could not cancel it.
  private suspend fun ensureTableExists(): Boolean {
    // The setup lock can be taken without suspending, so a cancelled writer is stopped here.
    currentCoroutineContext().ensureActive()
    val tableId = TableId.of(config.projectId, config.datasetId, config.tableName)
    try {
      val bigQuery = checkNotNull(bigQuery) { "Only a disabled plugin has no BigQuery client." }
      val table = bigQuery.getTable(tableId)
      when {
        table == null -> {
          logger.info { "Creating BigQuery table: $tableId" }
          val schema = BigQuerySchema.getEventsSchema()
          val tableDefinitionBuilder =
            StandardTableDefinition.newBuilder()
              .setSchema(schema)
              .setTimePartitioning(
                TimePartitioning.newBuilder(TimePartitioning.Type.DAY).setField("timestamp").build()
              )
          if (config.clusteringFields.isNotEmpty()) {
            tableDefinitionBuilder.setClustering(
              Clustering.newBuilder().setFields(config.clusteringFields).build()
            )
          }
          val tableInfo =
            TableInfo.newBuilder(tableId, tableDefinitionBuilder.build())
              .setLabels(
                mapOf(BigQuerySchema.SCHEMA_VERSION_LABEL_KEY to BigQuerySchema.SCHEMA_VERSION)
              )
              .build()
          try {
            bigQuery.create(tableInfo)
            logger.info { "Table created: $tableId" }
          } catch (e: BigQueryException) {
            if (e.code != 409) throw e
            logger.info { "Table was created concurrently: $tableId" }
            if (config.autoSchemaUpgrade) {
              val existing = bigQuery.getTable(tableId) ?: return false
              if (!BigQueryUtils.maybeUpgradeSchema(bigQuery, existing)) return false
            }
          }
        }
        config.autoSchemaUpgrade ->
          if (!BigQueryUtils.maybeUpgradeSchema(bigQuery, table)) return false
        else -> logger.info { "Table already exists: $tableId" }
      }
      return true
    } catch (e: RuntimeException) {
      logger.error(e) { "Failed to ensure BigQuery table exists" }
      return false
    }
  }

  // Creates the views not yet created by an earlier pipeline; a pass cut short leaves the rest.
  private suspend fun ensureViewsOnce() {
    viewsMutex.withLock {
      if (remainingViews.isEmpty()) return
      val pending = remainingViews.toSet()
      try {
        val bigQuery = checkNotNull(bigQuery) { "Only a disabled plugin has no BigQuery client." }
        BigQueryUtils.createAnalyticsViews(
          bigQuery,
          config,
          eventTypes = pending,
          onViewCreated = { remainingViews.remove(it) },
        )
        remainingViews.clear()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logger.warn {
          "Failed to create or update the BigQuery analytics views: ${e::class.simpleName}"
        }
      }
    }
  }

  private fun toolOperationId(toolContext: ToolContext): String =
    toolContext.functionCallId?.ifEmpty { null } ?: traceManager.acquireToolCallId(toolContext)

  private fun releaseToolOperationId(toolContext: ToolContext): String? =
    toolContext.functionCallId?.ifEmpty { null } ?: traceManager.releaseToolCallId(toolContext)

  // A callback is guarded against exceptions, which are logged but never thrown into the run.
  private inline fun guarded(callback: String, block: () -> Unit) {
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      logger.warn { "BigQuery analytics callback $callback failed: ${e::class.simpleName}" }
    }
  }

  // A provider is resolved per turn.
  private fun instructionText(instruction: Instruction?): String? =
    when (instruction) {
      is Instruction.Text -> instruction.text.ifEmpty { null }
      is Instruction.Structured -> joinedText(instruction.content)
      is Instruction.Provider,
      null -> null
    }

  private fun agentSpanKind(agent: BaseAgent): String = "agent:${agent.name}"

  private fun agentStartingAttributes(agent: BaseAgent, llmAgent: LlmAgent?): Map<String, Any?> =
    buildMap {
      if (llmAgent?.instruction is Instruction.Provider) put("instruction_source", "provider")
      joinedText(llmAgent?.staticInstruction)?.let { put("static_instruction", it) }
      if (agent.description.isNotEmpty()) put("agent_description", agent.description)
      if (agent.subAgents.isNotEmpty()) put("sub_agents", agent.subAgents.map { it.name })
    }

  // Joins the non-empty text parts.
  private fun joinedText(content: Content?): String? =
    content?.parts?.mapNotNull { it.text?.ifEmpty { null } }?.joinToString("\n")?.ifEmpty { null }

  // Parameters that fail to serialize are left off.
  private fun toolDeclaration(declaration: FunctionDeclaration): Map<String, Any?> = buildMap {
    put("name", declaration.name)
    if (declaration.description.isNotEmpty()) put("description", declaration.description)
    val parameters = declaration.parameters
    if (parameters != null) {
      try {
        put("parameters", mapper.valueToTree<JsonNode>(parameters).also(::removeNullFields))
      } catch (e: IllegalArgumentException) {
        logger.debug { "Tool parameters not logged: ${e::class.simpleName}" }
      }
    }
  }

  private fun removeNullFields(node: JsonNode) {
    if (node is ObjectNode) node.remove(node.properties().filter { it.value.isNull }.map { it.key })
    node.forEach(::removeNullFields)
  }

  // A streaming chunk has no finish reason or cache type yet.
  private fun llmResponseAttributes(response: LlmResponse): Map<String, Any?> = buildMap {
    val usage = response.usageMetadata
    if (usage != null) put("usage_metadata", usageAttributes(usage))
    if (!response.partial) {
      response.finishReason?.let { put("finish_reason", it.name) }
      // Attached cache metadata means ADK's explicit cache served the tokens.
      put(
        "cache_type",
        when {
          (usage?.cachedContentTokenCount ?: 0) <= 0 -> "none"
          response.cacheMetadata != null -> "explicit"
          else -> "implicit"
        },
      )
    }
    response.cacheMetadata?.let { put("cache_metadata", cacheMetadataAttributes(it)) }
  }

  // Snake_case keys, without the per-modality token details.
  private fun usageAttributes(usage: UsageMetadata): Map<String, Any?> =
    mapOf(
        "prompt_token_count" to usage.promptTokenCount,
        "candidates_token_count" to usage.candidatesTokenCount,
        "total_token_count" to usage.totalTokenCount,
        "cached_content_token_count" to usage.cachedContentTokenCount,
        "thoughts_token_count" to usage.thoughtsTokenCount,
        "tool_use_prompt_token_count" to usage.toolUsePromptTokenCount,
        "traffic_type" to usage.trafficType,
      )
      .filterValues { it != null }

  // Snake_case keys, with times in epoch seconds.
  private fun cacheMetadataAttributes(cache: CacheMetadata): Map<String, Any?> =
    mapOf(
        "cache_name" to cache.cacheName,
        "expire_time" to cache.expireTime?.let { it / 1000.0 },
        "fingerprint" to cache.fingerprint,
        "invocations_used" to cache.invocationsUsed,
        "contents_count" to cache.contentsCount,
        "created_at" to cache.createdAt?.let { it / 1000.0 },
      )
      .filterValues { it != null }

  private fun extractLatency(eventData: EventData): Map<String, Any?>? =
    mapOf(
        "total_ms" to eventData.latency?.toMillis(),
        "time_to_first_token_ms" to eventData.timeToFirstToken?.toMillis(),
      )
      .filterValues { it != null }
      .ifEmpty { null }

  private fun getAttributes(
    eventData: EventData,
    invocationContext: InvocationContext,
  ): Map<String, Any?> = buildMap {
    putAll(eventData.extraAttributes)
    // The envelope's own keys win over adkExtras.
    put(
      BigQuerySchema.ADK_ATTRIBUTE_KEY,
      eventData.adkExtras + adkEnvelope(invocationContext, eventData.sourceEvent),
    )
    put("root_agent_name", traceManager.getRootAgentName(invocationContext))
    if (!eventData.model.isNullOrEmpty()) put("model", eventData.model)
    if (!eventData.modelVersion.isNullOrEmpty()) put("model_version", eventData.modelVersion)

    if (config.logSessionMetadata) {
      try {
        put("session_metadata", sessionMetadata(invocationContext.session))
      } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        logger.warn { "Failed to log session metadata: ${e::class.simpleName}" }
      }
    }

    if (config.customTags.isNotEmpty()) put("custom_tags", config.customTags)
  }

  private fun sessionMetadata(session: Session): Map<String, Any?> = buildMap {
    put("session_id", session.key.id)
    put("user_id", session.key.userId)
    put("app_name", session.key.appName)
    if (session.state.isNotEmpty()) put("state", session.state.toMap())
  }

  // Only a row built from a runner event gets the event keys.
  private fun adkEnvelope(
    invocationContext: InvocationContext,
    sourceEvent: Event?,
  ): Map<String, Any?> = buildMap {
    put("schema_version", BigQuerySchema.ADK_ENVELOPE_SCHEMA_VERSION)
    put("app_name", invocationContext.session.key.appName)
    if (sourceEvent != null) {
      if (sourceEvent.id.isNotEmpty()) put("source_event_id", sourceEvent.id)
      put("branch", sourceEvent.branch)
    }
  }

  private fun closeSpan(invocationContext: InvocationContext, kind: String): EventData =
    closedSpanData(invocationContext, traceManager.unwindSpan(invocationContext, kind))

  private fun closeAgentSpan(
    invocationContext: InvocationContext,
    requireOwned: Boolean,
  ): EventData {
    val kind = agentSpanKind(invocationContext.agent)
    val popped = traceManager.unwindAgentSpan(invocationContext, kind, requireOwned)
    return closedSpanData(invocationContext, popped)
  }

  // The span of a row that closes [popped], or the current span if nothing was popped.
  private fun closedSpanData(
    invocationContext: InvocationContext,
    popped: TraceManager.RecordData?,
  ): EventData {
    if (popped == null) return EventData()
    return EventData(
      latency = popped.duration,
      spanIdOverride = popped.spanId,
      parentSpanIdOverride = popped.parentSpanId ?: traceManager.getCurrentSpanId(invocationContext),
    )
  }

  // The data of a response row for [span], the stashed span of a failed model call.
  private fun recoveredResponseData(
    span: TraceManager.ModelSpanData,
    response: LlmResponse,
  ): EventData =
    EventData(
      errorMessage = if (response.partial) null else response.errorMessage,
      latency = span.duration,
      timeToFirstToken = span.timeToFirstToken,
      modelVersion = response.modelVersion,
      spanIdOverride = span.spanId,
      parentSpanIdOverride = span.parentSpanId,
      extraAttributes = llmResponseAttributes(response),
    )

  private fun getToolOrigin(tool: BaseTool): String =
    when {
      tool is McpTool -> "MCP"
      tool.name == "transfer_to_agent" -> "TRANSFER_AGENT"
      tool is AgentTool -> "SUB_AGENT"
      tool is FunctionTool -> "LOCAL"
      else -> "UNKNOWN"
    }

  private fun pairKeys(toolName: String, functionCallId: String?): Map<String, Any?> = buildMap {
    put("pause_kind", HITL_PAUSE_KIND_MAP[toolName] ?: "tool")
    if (!functionCallId.isNullOrEmpty()) put("function_call_id", functionCallId)
  }

  // [views] creates the analytics views, once the table is ready; null if none are wanted.
  private class Pipeline(val processor: BatchProcessor, val writer: RowWriter, val views: Job?)

  /**
   * Fluent builder for [BigQueryAgentAnalyticsPlugin], provided primarily for Java callers. Any
   * property left unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var config: BigQueryLoggerConfig? = null
    private var bigQuery: BigQuery? = null

    @Suppress("GlobalCoroutineDispatchers") private var ioContext: CoroutineContext = Dispatchers.IO

    private var timeSource: TimeSource = TimeSource.Monotonic

    fun config(config: BigQueryLoggerConfig): Builder = apply { this.config = config }

    fun bigQuery(bigQuery: BigQuery?): Builder = apply { this.bigQuery = bigQuery }

    fun ioContext(ioContext: CoroutineContext): Builder = apply { this.ioContext = ioContext }

    fun timeSource(timeSource: TimeSource): Builder = apply { this.timeSource = timeSource }

    fun build(): BigQueryAgentAnalyticsPlugin {
      val config = checkNotNull(config) { "BigQueryAgentAnalyticsPlugin.Builder requires config." }
      return BigQueryAgentAnalyticsPlugin(
        config = config,
        bigQuery = bigQuery,
        ioContext = ioContext,
        timeSource = timeSource,
      )
    }
  }

  companion object {
    private val TABLE_CREATION_RETRY_INTERVAL = 10.seconds
    private val logger = LoggerFactory.getLogger(BigQueryAgentAnalyticsPlugin::class)
    private const val STATUS_OK = "OK"
    private const val STATUS_ERROR = "ERROR"
    private const val FORMATTER_FAILED = "[FORMATTER_FAILED]"
    private const val LLM_REQUEST_KIND = "llm_request"
    private const val TOOL_KIND = "tool"

    // Deeper state lies past where smartTruncate cuts the state off, so it is never logged.
    private const val MAX_AGENT_STATE_DEPTH = JsonFormatter.MAX_TRUNCATE_DEPTH + 1

    // Keeps the trailing zeros of a decimal, so that 1700000000.000 is not written as 1.7E+9.
    private val EXACT_DECIMAL_MAPPER: ObjectMapper =
      mapper.copy().configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)

    // Closes write clients; apart from the stream closes, so that those cannot hold these up.
    private val WRITER_CLOSE_EXECUTOR: ExecutorService =
      newCloseExecutor("bigquery-analytics-writer-close")

    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()

    // Rows that close an invocation, which may take the queue slots kept for them.
    private val TERMINAL_EVENT_TYPES =
      setOf(EventType.INVOCATION_COMPLETED, EventType.INVOCATION_ERROR)

    // Plugins that may hold rows; weak, so that a plugin dropped without close can be collected.
    private val openPlugins: MutableSet<BigQueryAgentAnalyticsPlugin> =
      Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val shutdownHookRegistered = AtomicBoolean(false)

    // One hook for every plugin: it writes the rows still queued when the JVM exits.
    private fun registerShutdownHook() {
      if (shutdownHookRegistered.compareAndSet(false, true)) {
        Runtime.getRuntime().addShutdownHook(Thread(::closeOpenPlugins, "bigquery-analytics-exit"))
      }
    }

    // Internal for tests; closes in parallel, so exit waits only for the slowest close.
    internal fun closeOpenPlugins() {
      // Unlike toList, this copy does not throw if the GC clears an entry mid-copy.
      val plugins = synchronized(openPlugins) { openPlugins.toMutableList() }
      val closers = plugins.map { plugin ->
        thread(name = "bigquery-analytics-exit-close") { plugin.close() }
      }
      for (closer in closers) closer.join()
    }

    private val HITL_EVENT_TYPES =
      mapOf(
        "adk_request_credential" to EventType.HITL_CREDENTIAL_REQUEST,
        "adk_request_confirmation" to EventType.HITL_CONFIRMATION_REQUEST,
        "adk_request_input" to EventType.HITL_INPUT_REQUEST,
      )

    private val HITL_PAUSE_KIND_MAP =
      mapOf(
        "adk_request_credential" to "hitl_credential",
        "adk_request_confirmation" to "hitl_confirmation",
        "adk_request_input" to "hitl_input",
      )

    // Converts [data] to plain values, which smartTruncate then redacts and bounds.
    private fun typedDataToPlain(data: TypedData, depth: Int = 0): Any? {
      if (depth > MAX_AGENT_STATE_DEPTH) return null
      return when (data) {
        TypedData.NullValue -> null
        is TypedData.IntValue -> data.value
        is TypedData.LongValue -> data.value
        is TypedData.DoubleValue -> data.value
        is TypedData.BooleanValue -> data.value
        is TypedData.StringValue -> data.value
        is TypedData.ListValue -> data.elements.map { typedDataToPlain(it, depth + 1) }
        is TypedData.MapValue ->
          data.fields.mapValues { (_, value) -> typedDataToPlain(value, depth + 1) }
      }
    }

    /**
     * Creates a [BigQuery] client instance from [config].
     *
     * Uses GCP default auth unless specific credentials are provided in [config].
     */
    private fun createBigQuery(config: BigQueryLoggerConfig): BigQuery {
      val builder = BigQueryOptions.newBuilder()
      if (config.credentials != null) {
        builder.setCredentials(config.credentials)
      }
      return builder.setLocation(config.location).setProjectId(config.projectId).build().service
    }
  }
}
