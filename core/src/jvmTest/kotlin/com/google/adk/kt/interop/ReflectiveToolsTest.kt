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

@file:OptIn(AdkJavaInteropApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.interop

import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.LiveRequest
import com.google.adk.kt.agents.LiveRequestQueue
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Requiredness
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.models.ContentInput
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyLiveModel
import com.google.adk.kt.testing.DummyLiveStep
import com.google.adk.kt.testing.DummyLiveStep.AwaitSent
import com.google.adk.kt.testing.DummyLiveStep.Respond
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testToolContext
import com.google.adk.kt.testing.userFunctionResponse
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Type
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.runBlocking
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

enum class Style {
  FORMAL,
  CASUAL,
}

/** A data class param: the KSP path maps it to a nested object; [ReflectiveTools] does not. */
data class Point(val x: Int, val y: Int)

/**
 * Stands in for a Java caller. [ReflectiveTools] reads only the [Tool]/[Param] annotations, never
 * Kotlin parameter names, so the reflection path it exercises is the same one a `.java` source
 * hits. The methods use return types supported by the KSP path because this source is also
 * KSP-processed under Gradle's `jvmTest`.
 */
class Fixture {
  var lastContext: ToolContext? = null
  var lastThread: Thread? = null
  var lastRequestId: String? = null
  var orders = 0

  /** Stands in for MDC: thread-local state a caller carries into a tool through its context. */
  val requestId = ThreadLocal<String?>()

  @Tool(name = "current_time", description = "Returns the current time.")
  fun currentTime(): String = "noon"

  @Tool(description = "Declared non-blocking in a live run.", behavior = Behavior.NON_BLOCKING)
  fun slowTask(): String = "done"

  @Tool(
    description = "Answered silently in a live run.",
    responseScheduling = FunctionResponseScheduling.SILENT,
  )
  fun silentTask(): String = "done"

  @Tool(description = "Records the thread it runs on and that thread's request id.")
  fun recordCaller(): String {
    lastThread = Thread.currentThread()
    lastRequestId = requestId.get()
    return "ok"
  }

  @Tool(description = "Adds two numbers.")
  fun addNumbers(
    @Param(name = "a", description = "first addend") a: Int,
    @Param(name = "b") b: Int,
  ): String = (a + b).toString()

  @Tool(description = "Echoes the text back in a map.")
  fun echo(@Param(name = "text") text: String): Map<String, String> = mapOf("text" to text)

  @Tool(description = "Renders two charts.")
  fun renderCharts(): Map<String, Any> =
    mapOf(
      "images" to
        listOf(
          Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
          Part(inlineData = Blob(mimeType = "image/jpeg", data = byteArrayOf(2))),
        ),
      "summary" to "two charts",
    )

  @Tool(description = "Reads session state.")
  fun readState(context: ToolContext): String {
    lastContext = context
    return "ok"
  }

  @Tool(description = "Takes the merged base Context instead of the ToolContext subclass.")
  fun readBaseContext(context: Context, @Param(name = "key") key: String): String {
    lastContext = context as ToolContext
    return "base:$key"
  }

  @Tool(description = "Uses a ToolContext alongside a value parameter.")
  fun readValue(context: ToolContext, @Param(name = "key") key: String): String {
    lastContext = context
    return "value:$key"
  }

  @Tool(description = "Scales a number, exercising Double and Float coercion.")
  fun scale(@Param(name = "factor") factor: Double, @Param(name = "ratio") ratio: Float): String =
    "$factor:$ratio"

  @Tool(description = "Greets in a given style.")
  fun greet(@Param(name = "style") style: Style): String = style.name

  @Tool(description = "Adds an optional note.")
  fun withOptional(@Param(name = "note", required = Requiredness.OPTIONAL) note: String?): String =
    note ?: "none"

  @Tool(description = "Collects items and metadata.")
  fun collect(
    @Param(name = "items") items: List<String>,
    @Param(name = "meta") meta: Map<String, String>,
  ): String = "${items.size}:${meta.size}"

  @Tool(description = "Always fails.") fun boom(): String = throw IllegalStateException("boom")

  @Tool(description = "Places an order once the user approves it.", requireConfirmation = true)
  fun placeOrder(@Param(name = "item") item: String): String {
    orders += 1
    return "ordered $item"
  }

  @Tool(description = "Starts a job that answers later.", isLongRunning = true)
  fun startJob(): String = "started"

  @Tool(description = "Returns null.") fun returnsNull(): String? = null

  @Tool(description = "Returns nothing.") fun returnsVoid() {}

  @Tool(description = "Returns a nullable Unit.") fun returnsNullableUnit(): Unit? = null

  @Tool(description = "Has an unmapped parameter type.")
  fun unmapped(@Param(name = "p") p: Point): String = p.toString()

  @Tool(description = "Missing a @Param.") fun missingParam(x: String): String = x

  fun overloaded(a: String): String = a

  fun overloaded(a: Int): String = a.toString()

  @Tool(description = "The annotated overload.")
  fun annotatedOverload(@Param(name = "text") text: String): String = "text:$text"

  fun annotatedOverload(count: Int): String = "count:$count"

  // Two JVM overloads of one name, both @Tool. @JvmName gives them a shared JVM name while their
  // distinct Kotlin names keep the KSP-generated tool classes from colliding; a metadata consumer
  // re-resolves the method by name, so ReflectiveTools must reject building a tool from either.
  @Tool(description = "First ambiguous overload.")
  @JvmName("ambiguousTool")
  fun ambiguousToolText(@Param(name = "text") text: String): String = text

  @Tool(description = "Second ambiguous overload.")
  @JvmName("ambiguousTool")
  fun ambiguousToolCount(@Param(name = "count") count: Int): String = count.toString()

  fun notATool(): String = ""
}

/** Tools whose results stream, for the live-run tests. */
class StreamingFixture {
  @Tool(description = "Streams two prices.")
  fun prices(): Publisher<String> = flowOf("300", "400").asPublisher()

  @Tool(description = "Echoes what the user says.")
  fun echoLive(input: Publisher<LiveRequest>): Publisher<String> =
    input
      .asFlow()
      .mapNotNull { request ->
        (request.input as? ContentInput)?.content?.parts?.firstNotNullOfOrNull { it.text }
      }
      .map { "heard $it" }
      .asPublisher()

  @Tool(description = "Takes the live input through a wildcard.")
  fun echoOut(input: Publisher<out LiveRequest>): Publisher<String> =
    input.asFlow().map { "heard" }.asPublisher()
}

class ReflectiveToolsTest {

  private val fixture = Fixture()

  @Test
  fun fromMethod_usesExplicitNameAndDescription() {
    val tool = ReflectiveTools.fromMethod(fixture, "currentTime")

    assertEquals("current_time", tool.name)
    assertEquals("Returns the current time.", tool.description)
  }

  @Test
  fun fromMethod_defaultsNameToMethodName() {
    val tool = ReflectiveTools.fromMethod(fixture, "addNumbers")

    assertEquals("addNumbers", tool.name)
  }

  @Test
  fun fromMethod_recordsSourceClassAndMethodInCustomMetadata() {
    val tool = ReflectiveTools.fromMethod(fixture, "currentTime")

    // The recorded class + method names let a metadata consumer re-resolve the method and read its
    // annotations, the way a FunctionTool consumer reads them off func().
    assertEquals(
      Fixture::class.java.name,
      tool.customMetadata[FunctionTool.SOURCE_CLASS_METADATA_KEY],
    )
    assertEquals("currentTime", tool.customMetadata[FunctionTool.SOURCE_METHOD_METADATA_KEY])
  }

  @Test
  fun declaration_buildsSchemaFromParams() {
    val declaration = ReflectiveTools.fromMethod(fixture, "addNumbers").declaration()!!

    assertEquals("addNumbers", declaration.name)
    val parameters = declaration.parameters!!
    assertEquals(Type.OBJECT, parameters.type)
    val properties = parameters.properties!!
    assertEquals(Type.INTEGER, properties["a"]!!.type)
    assertEquals("first addend", properties["a"]!!.description)
    assertNull(properties["b"]!!.description)
    assertEquals(listOf("a", "b"), parameters.required)
  }

  @Test
  fun declaration_noParams_hasNoParameters() {
    val declaration = ReflectiveTools.fromMethod(fixture, "currentTime").declaration()!!

    assertNull(declaration.parameters)
  }

  @Test
  fun declaration_optionalParam_isNotRequired() {
    val parameters =
      ReflectiveTools.fromMethod(fixture, "withOptional").declaration()!!.parameters!!

    assertTrue(parameters.properties!!.containsKey("note"))
    assertNull(parameters.required)
  }

  @Test
  fun declaration_enumParam_isStringWithEnumValues() {
    val schema =
      ReflectiveTools.fromMethod(fixture, "greet").declaration()!!.parameters!!.properties!![
        "style"]!!

    assertEquals(Type.STRING, schema.type)
    assertEquals(listOf("FORMAL", "CASUAL"), schema.enum)
  }

  @Test
  fun declaration_listOrMapParam_fails() {
    // List/Map are unsupported: erased generics hide the element type needed for items/properties.
    val tool = ReflectiveTools.fromMethod(fixture, "collect")

    assertFailsWith<IllegalArgumentException> { tool.declaration() }
  }

  @Test
  fun run_invokesMethodAndReturnsResult() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "currentTime")

    assertEquals(mapOf("result" to "noon"), tool.run(testToolContext(), emptyMap()))
  }

  @Test
  fun run_invokesTheMethodInTheCallersCoroutine() =
    runBlocking(fixture.requestId.asContextElement("request-1")) {
      val tool = ReflectiveTools.fromMethod(fixture, "recordCaller")

      val unused = tool.run(testToolContext(), emptyMap())

      assertSame(Thread.currentThread(), fixture.lastThread)
      assertEquals("request-1", fixture.lastRequestId)
    }

  @Test
  fun run_mapReturn_isWrappedUnderResultKey() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "echo")

    assertEquals(
      mapOf("result" to mapOf("text" to "hi")),
      tool.run(testToolContext(), mapOf("text" to "hi")),
    )
  }

  @Test
  fun run_coercesJsonNumbersToDeclaredType() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "addNumbers")

    // JSON numbers arrive as Double; the Int params must be coerced before the reflective call.
    assertEquals(mapOf("result" to "5"), tool.run(testToolContext(), mapOf("a" to 2.0, "b" to 3.0)))
  }

  @Test
  fun run_coercesEnumFromName() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "greet")

    assertEquals(
      mapOf("result" to "CASUAL"),
      tool.run(testToolContext(), mapOf("style" to "CASUAL")),
    )
  }

  @Test
  fun run_unknownEnumValue_fails() {
    val tool = ReflectiveTools.fromMethod(fixture, "greet")

    assertFailsWith<IllegalArgumentException> {
      runBlocking { tool.run(testToolContext(), mapOf("style" to "SASSY")) }
    }
  }

  @Test
  fun run_injectsToolContext() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "readState")
    val context = testToolContext()

    val unused = tool.run(context, emptyMap())

    assertSame(context, fixture.lastContext)
  }

  @Test
  fun run_injectsToolContextAlongsideValueParam() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "readValue")
    val context = testToolContext()

    val result = tool.run(context, mapOf("key" to "k"))

    assertEquals(mapOf("result" to "value:k"), result)
    assertSame(context, fixture.lastContext)
  }

  @Test
  fun run_injectsTheMergedBaseContext() = runBlocking {
    // Verify that a parameter declared as the base Context type is injected rather than treated
    // as a @Param argument.
    val tool = ReflectiveTools.fromMethod(fixture, "readBaseContext")
    val context = testToolContext()

    val result = tool.run(context, mapOf("key" to "k"))

    assertEquals(mapOf("result" to "base:k"), result)
    assertSame(context, fixture.lastContext)
  }

  @Test
  fun run_coercesDoubleAndFloatFromJsonNumbers() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "scale")

    // JSON numbers arrive as Int/Double; Double and Float params must be coerced.
    assertEquals(
      mapOf("result" to "2.0:3.0"),
      tool.run(testToolContext(), mapOf("factor" to 2, "ratio" to 3)),
    )
  }

  @Test
  fun run_omittedOptionalArgument_usesMethodDefault() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "withOptional")

    assertEquals(mapOf("result" to "none"), tool.run(testToolContext(), emptyMap()))
  }

  @Test
  fun run_nullReturn_isWrappedAsNullResult() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "returnsNull")

    assertEquals(mapOf("result" to null), tool.run(testToolContext(), emptyMap()))
  }

  @Test
  fun run_voidMethod_returnsUnit() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "returnsVoid")

    assertEquals(Unit, tool.run(testToolContext(), emptyMap()))
  }

  @Test
  fun run_nullableUnitMethod_returnsUnit() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "returnsNullableUnit")

    assertEquals(Unit, tool.run(testToolContext(), emptyMap()))
  }

  @Test
  fun run_missingRequiredArgument_fails() {
    val tool = ReflectiveTools.fromMethod(fixture, "addNumbers")

    assertFailsWith<IllegalArgumentException> {
      runBlocking { tool.run(testToolContext(), mapOf("a" to 1)) }
    }
  }

  @Test
  fun run_requireConfirmation_noConfirmationYet_requestsItWithoutInvokingTheMethod() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "placeOrder")
    val context = testToolContext(functionCallId = "fc1")

    val result = tool.run(context, mapOf("item" to "pizza"))

    assertEquals(mapOf(FunctionTool.ERROR_KEY to FunctionTool.CONFIRMATION_REQUIRED_ERROR), result)
    assertEquals(0, fixture.orders)
    assertTrue(context.actions.requestedToolConfirmations.containsKey("fc1"))
    assertEquals(true, context.actions.skipSummarization)
  }

  @Test
  fun run_requireConfirmation_confirmed_invokesTheMethod() = runBlocking {
    val tool = ReflectiveTools.fromMethod(fixture, "placeOrder")
    val context =
      testToolContext(functionCallId = "fc1", toolConfirmation = ToolConfirmation(confirmed = true))

    val result = tool.run(context, mapOf("item" to "pizza"))

    assertEquals(mapOf("result" to "ordered pizza"), result)
    assertEquals(1, fixture.orders)
  }

  @Test
  fun run_requireConfirmation_rejected_answersWithTheRejectionWithoutInvokingTheMethod() =
    runBlocking {
      val tool = ReflectiveTools.fromMethod(fixture, "placeOrder")
      val context =
        testToolContext(
          functionCallId = "fc1",
          toolConfirmation = ToolConfirmation(confirmed = false),
        )

      val result = tool.run(context, mapOf("item" to "pizza"))

      assertEquals(mapOf(FunctionTool.ERROR_KEY to FunctionTool.REJECTED_ERROR), result)
      assertEquals(0, fixture.orders)
    }

  @Test
  fun runAsync_requireConfirmation_userApproves_runsTheMethodOnce(): Unit = runBlocking {
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel.createSequential(
            "model",
            listOf(
              modelFunctionCallResponse("placeOrder", args = mapOf("item" to "pizza"), id = "c1"),
              LlmResponse(content = modelMessage("done")),
            ),
          ),
        tools = listOf(ReflectiveTools.fromMethod(fixture, "placeOrder")),
      )
    val runner = InMemoryRunner(agent = agent)

    val asked =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("order")).toList()
    val ordersBeforeApproval = fixture.orders
    val confirmationId =
      asked
        .flatMap { it.functionCalls() }
        .first { it.name == FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME }
        .id
    val approval =
      userFunctionResponse(
        name = FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
        id = confirmationId,
        response = mapOf(ToolConfirmation.CONFIRMED_KEY to true),
      )
    val resumed = runner.runAsync(userId = "u", sessionId = "s", newMessage = approval).toList()

    assertEquals(0, ordersBeforeApproval)
    assertEquals(1, fixture.orders)
    assertEquals(
      mapOf("result" to "ordered pizza"),
      resumed.flatMap { it.functionResponses() }.first { it.name == "placeOrder" }.response,
    )
  }

  @Test
  fun runAsync_methodReturningAMapWithAListOfParts_sendsThemAsMedia(): Unit = runBlocking {
    val agent =
      LlmAgent(
        name = "agent",
        model =
          DummyModel.createSequential(
            "model",
            listOf(
              modelFunctionCallResponse("renderCharts", id = "c1"),
              LlmResponse(content = modelMessage("done")),
            ),
          ),
        tools = listOf(ReflectiveTools.fromMethod(fixture, "renderCharts")),
      )

    val runner = InMemoryRunner(agent = agent)

    val events =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("draw")).toList()

    val answer = events.flatMap { it.functionResponses() }.single()
    assertEquals(mapOf("result" to mapOf("summary" to "two charts")), answer.response)
    assertEquals(listOf("image/png", "image/jpeg"), answer.parts.map { it.inlineData?.mimeType })
  }

  @Test
  fun fromMethod_longRunning_fails() {
    assertFailsWith<IllegalArgumentException> { ReflectiveTools.fromMethod(fixture, "startJob") }
  }

  @Test
  fun run_propagatesMethodException() {
    val tool = ReflectiveTools.fromMethod(fixture, "boom")

    assertFailsWith<IllegalStateException> {
      runBlocking { tool.run(testToolContext(), emptyMap()) }
    }
  }

  @Test
  fun declaration_unmappedParamType_fails() {
    val tool = ReflectiveTools.fromMethod(fixture, "unmapped")

    assertFailsWith<IllegalArgumentException> { tool.declaration() }
  }

  @Test
  fun fromMethod_missingParamAnnotation_fails() {
    assertFailsWith<IllegalArgumentException> {
      ReflectiveTools.fromMethod(fixture, "missingParam")
    }
  }

  @Test
  fun fromMethod_overloadedMethodWithoutTool_fails() {
    // Overloads with no @Tool at all cannot be resolved to a single tool method.
    assertFailsWith<IllegalArgumentException> { ReflectiveTools.fromMethod(fixture, "overloaded") }
  }

  @Test
  fun fromMethod_overloadWithSingleAnnotatedOverload_resolvesAnnotatedOne() {
    // Overloaded names are allowed as long as exactly one overload carries @Tool.
    val tool = ReflectiveTools.fromMethod(fixture, "annotatedOverload")

    assertEquals("annotatedOverload", tool.name)
    assertEquals("annotatedOverload", tool.customMetadata[FunctionTool.SOURCE_METHOD_METADATA_KEY])
  }

  @Test
  fun fromMethod_multipleAnnotatedOverloads_fails() {
    // The name-based fromMethod rejects this earlier, so pass a Method directly to exercise the
    // Method overload's "sole @Tool overload" guard.
    val method = fixture.javaClass.methods.first { it.name == "ambiguousTool" }

    val exception =
      assertFailsWith<IllegalArgumentException> { ReflectiveTools.fromMethod(fixture, method) }
    // Pin the sole-overload guard so the test can't pass on an unrelated argument failure.
    assertTrue(exception.message!!.contains("sole @Tool-annotated"))
  }

  @Test
  fun fromMethod_unknownMethod_fails() {
    assertFailsWith<IllegalArgumentException> { ReflectiveTools.fromMethod(fixture, "nope") }
  }

  @Test
  fun fromMethod_notAnnotated_fails() {
    assertFailsWith<IllegalArgumentException> { ReflectiveTools.fromMethod(fixture, "notATool") }
  }

  private fun answers(callId: String, response: Map<String, Any?>): (Any) -> Boolean = { message ->
    message is ContentInput &&
      message.content.parts.any {
        it.functionResponse?.id == callId && it.functionResponse.response == response
      }
  }

  /**
   * Runs [tool] live against [script] until the turn completes, then checks every gate was met.
   * With [ping], the caller says `ping(n)` for n = 1, 2, ... every 20 ms (real time: the tool
   * starts listening asynchronously, so it repeats until heard).
   */
  private suspend fun runLive(
    script: List<DummyLiveStep>,
    tool: BaseTool,
    ping: ((Int) -> String)? = null,
    extraTools: List<BaseTool> = emptyList(),
    sessions: InMemorySessionService = InMemorySessionService(),
  ) {
    coroutineScope {
      val model = DummyLiveModel(script)
      val agent = LlmAgent(name = "agent", model = model, tools = listOf(tool) + extraTools)
      val queue = LiveRequestQueue()
      val pinger = launch {
        var n = 0
        while (ping != null) {
          queue.sendContent(Content(Role.USER, listOf(Part(text = ping(++n)))))
          delay(20.milliseconds)
        }
      }
      try {
        InMemoryRunner(agent = agent, appName = "app", sessionService = sessions)
          .runLive("u", "s", queue, RunConfig(streamingMode = StreamingMode.BIDI))
          .onEach { if (it.turnComplete) queue.close() }
          .collect()
        model.connections.single().assertAllWaitsMet()
      } finally {
        pinger.cancel()
      }
    }
  }

  private fun pricesScript() =
    listOf(
      Respond(modelFunctionCallResponse("prices", id = CALL_ID)),
      AwaitSent("the pending answer", answers(CALL_ID, PENDING)),
      AwaitSent("the first price", answers(CALL_ID, mapOf("result" to "300"))),
      AwaitSent("the second price", answers(CALL_ID, mapOf("result" to "400"))),
      Respond(LlmResponse(turnComplete = true)),
    )

  /** The n of a "ping n" message, or null. */
  private fun pingNumber(content: Content?): Int? =
    content?.parts?.firstNotNullOfOrNull { it.text }?.removePrefix("ping ")?.toIntOrNull()

  @Test
  fun fromMethod_methodReturningAPublisher_streamsUnderALiveRun() {
    runBlocking {
      runLive(pricesScript(), ReflectiveTools.fromMethod(StreamingFixture(), "prices"))
    }
  }

  @Test
  fun fromMethod_methodReturningAPublisherOfMaps_wrapsEachLikeASingleResult() {
    runBlocking {
      // Local, so KSP, which processes this source set in Gradle, never sees this tool.
      class QuotesFixture {
        @Tool(description = "Streams a quote.")
        fun quotes(): Publisher<Map<String, Any>> =
          flowOf<Map<String, Any>>(mapOf("price" to 300)).asPublisher()
      }

      val script =
        listOf(
          Respond(modelFunctionCallResponse("quotes", id = CALL_ID)),
          AwaitSent("the pending answer", answers(CALL_ID, PENDING)),
          AwaitSent("the quote", answers(CALL_ID, mapOf("result" to mapOf("price" to 300)))),
          Respond(LlmResponse(turnComplete = true)),
        )

      runLive(script, ReflectiveTools.fromMethod(QuotesFixture(), "quotes"))
    }
  }

  @Test
  fun run_publisherOfObject_passesItsValuesThroughUnwrapped() {
    runBlocking {
      // Local, so KSP, which processes this source set in Gradle, never sees this tool.
      class MixedFixture {
        @Tool(description = "Publishes a map as is.")
        fun mixed(): Publisher<Any> = flowOf<Any>(mapOf("price" to 300)).asPublisher()
      }
      val tool = ReflectiveTools.fromMethod(MixedFixture(), "mixed")

      assertEquals(
        listOf(mapOf("price" to 300)),
        (tool.run(testToolContext(), emptyMap()) as Flow<*>).toList(),
      )
    }
  }

  @Test
  fun run_publisherSubtypeWithAnUnrelatedTypeParameter_wrapsItsValues() {
    runBlocking {
      // Local, so KSP, which processes this source set in Gradle, never sees these.
      class QuoteStream<K> :
        Publisher<Map<String, Any>> by flowOf<Map<String, Any>>(mapOf("price" to 300)).asPublisher()
      class QuoteFixture {
        @Tool(description = "Publishes a quote through a subtype.")
        fun quotes(): QuoteStream<Any> = QuoteStream()
      }
      val tool = ReflectiveTools.fromMethod(QuoteFixture(), "quotes")

      assertEquals(
        listOf(mapOf("result" to mapOf("price" to 300))),
        (tool.run(testToolContext(), emptyMap()) as Flow<*>).toList(),
      )
    }
  }

  @Test
  fun fromMethod_methodReturningAPublisher_isStreaming() {
    assertTrue(ReflectiveTools.fromMethod(StreamingFixture(), "prices").isStreaming)
  }

  @Test
  fun fromMethod_methodReturningAValue_isNotStreaming() {
    assertFalse(ReflectiveTools.fromMethod(fixture, "currentTime").isStreaming)
  }

  @Test
  fun fromMethod_toolWithABehavior_overridesIt() {
    assertEquals(Behavior.NON_BLOCKING, ReflectiveTools.fromMethod(fixture, "slowTask").behavior)
    assertNull(ReflectiveTools.fromMethod(fixture, "currentTime").behavior)
  }

  @Test
  fun fromMethod_toolWithAResponseScheduling_overridesIt() {
    assertEquals(
      FunctionResponseScheduling.SILENT,
      ReflectiveTools.fromMethod(fixture, "silentTask").responseScheduling,
    )
    assertNull(ReflectiveTools.fromMethod(fixture, "currentTime").responseScheduling)
  }

  @Test
  fun fromMethod_publisherOfLiveRequestsParameter_receivesWhatTheUserSays() {
    runBlocking {
      val tool = ReflectiveTools.fromMethod(StreamingFixture(), "echoLive")
      val script =
        listOf(
          Respond(modelFunctionCallResponse("echoLive", id = CALL_ID)),
          AwaitSent("an echo", answers(CALL_ID, mapOf("result" to "heard ping"))),
          Respond(LlmResponse(turnComplete = true)),
        )

      runLive(script, tool, ping = { "ping" })
    }
  }

  @Test
  fun fromMethod_publisherOfLiveRequestsParameter_isNotAModelParameter() {
    val tool = ReflectiveTools.fromMethod(StreamingFixture(), "echoLive")

    assertNull(tool.declaration()?.parameters, "the live input should not be a model parameter")
  }

  @Test
  fun fromMethod_subscriberBesideTheReturnedStream_endsWhenTheStreamStops() {
    val ended = CountDownLatch(1)
    val subscriber =
      object : Subscriber<LiveRequest> {
        override fun onSubscribe(subscription: Subscription) {
          subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(request: LiveRequest) {}

        override fun onError(t: Throwable) {
          ended.countDown()
        }

        override fun onComplete() {
          ended.countDown()
        }
      }

    // Local, so KSP, which processes this source set in Gradle, never sees this tool.
    class SideListener {
      @Tool(description = "Listens to the user beside the stream it returns.")
      fun listen(input: Publisher<LiveRequest>): Publisher<String> =
        flow {
            input.subscribe(subscriber)
            emit("listening")
            awaitCancellation()
          }
          .asPublisher()
    }

    val stopStreaming =
      object : BaseTool("stop_streaming", "Stops a streaming tool.") {
        override fun declaration(): FunctionDeclaration? = null

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = "ran"
      }

    val script =
      listOf(
        Respond(modelFunctionCallResponse("listen", id = CALL_ID)),
        AwaitSent("the first value", answers(CALL_ID, mapOf("result" to "listening"))),
        Respond(
          modelFunctionCallResponse("stop_streaming", mapOf("function_name" to "listen"), id = "c2")
        ),
        AwaitSent(
          "the stop answer",
          answers("c2", mapOf("status" to "Successfully stopped streaming function listen")),
        ),
        // The run still goes on, so only the stopped stream can have ended the subscriber.
        AwaitSent("a ping after the subscriber ended") { it is ContentInput && ended.count == 0L },
        Respond(LlmResponse(turnComplete = true)),
      )

    runBlocking(Dispatchers.Default) {
      runLive(
        script,
        ReflectiveTools.fromMethod(SideListener(), "listen"),
        ping = { "ping $it" },
        extraTools = listOf(stopStreaming),
      )
    }
  }

  @Test
  fun fromMethod_subscriberBlockingOnTheLiveInput_doesNotHoldBackTheSends() {
    // The n of the first "ping n" the subscriber gets; its onNext blocks until the test ends.
    val blockedOn = AtomicInteger()
    val release = CountDownLatch(1)
    val subscriber =
      object : Subscriber<LiveRequest> {
        override fun onSubscribe(subscription: Subscription) {
          subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(request: LiveRequest) {
          val ping = pingNumber((request.input as? ContentInput)?.content) ?: return
          blockedOn.compareAndSet(0, ping)
          // Bounded, so a stalled send loop fails the script's wait instead of hanging the test.
          release.await(10, TimeUnit.SECONDS)
        }

        override fun onError(t: Throwable) {}

        override fun onComplete() {}
      }

    // Local, so KSP, which processes this source set in Gradle, never sees this tool.
    class SlowListener {
      @Tool(description = "Listens to the user with a subscriber that blocks.")
      fun listen(input: Publisher<LiveRequest>): Publisher<String> =
        flow<String> {
            input.subscribe(subscriber)
            awaitCancellation()
          }
          .asPublisher()
    }

    val script =
      listOf(
        Respond(modelFunctionCallResponse("listen", id = CALL_ID)),
        // Only the blocked ping or a later one: an earlier one may be checked after the block.
        AwaitSent("a ping sent while the subscriber blocks") { message ->
          val sent = pingNumber((message as? ContentInput)?.content)
          sent != null && blockedOn.get() in 1..sent
        },
        Respond(LlmResponse(turnComplete = true)),
      )

    try {
      // Multi-threaded, so a blocked sender cannot also stall the script's timeout.
      runBlocking(Dispatchers.Default) {
        runLive(script, ReflectiveTools.fromMethod(SlowListener(), "listen"), ping = { "ping $it" })
      }
    } finally {
      release.countDown()
    }
  }

  @Test
  fun fromMethod_publisherOfALiveRequestWildcard_takesTheLiveInput() {
    val tool = ReflectiveTools.fromMethod(StreamingFixture(), "echoOut")

    assertNull(tool.declaration()?.parameters, "the live input should not be a model parameter")
  }

  @Test
  fun fromMethod_publisherOfAnything_fails() {
    // Local, so KSP, which processes this source set in Gradle, never sees this invalid tool.
    class BadStreamingFixture {
      @Tool(description = "Takes a Publisher of anything.")
      fun anything(input: Publisher<*>): String = "x"
    }

    assertFailsWith<IllegalArgumentException> {
      ReflectiveTools.fromMethod(BadStreamingFixture(), "anything")
    }
  }

  @Test
  fun fromMethod_publisherOfStrings_fails() {
    // Local, so KSP, which processes this source set in Gradle, never sees this invalid tool.
    class BadStreamingFixture {
      @Tool(description = "Takes a Publisher of strings.")
      fun strings(input: Publisher<String>): String = "x"
    }

    assertFailsWith<IllegalArgumentException> {
      ReflectiveTools.fromMethod(BadStreamingFixture(), "strings")
    }
  }

  @Test
  fun fromMethod_liveInputWithANonPublisherReturn_fails() {
    // Local, so KSP, which processes this source set in Gradle, never sees this invalid tool.
    class BadStreamingFixture {
      @Tool(description = "Takes the live input but answers once.")
      fun plain(input: Publisher<LiveRequest>): String = "x"
    }

    val failure =
      assertFailsWith<IllegalArgumentException> {
        ReflectiveTools.fromMethod(BadStreamingFixture(), "plain")
      }

    assertEquals("plain takes the live input, so it must return a Publisher.", failure.message)
  }

  @Test
  fun fromMethod_liveInputWithAnObjectReturn_fails() {
    // Local, so KSP, which processes this source set in Gradle, never sees this invalid tool.
    class BadStreamingFixture {
      @Tool(description = "Takes the live input but declares an Object return.")
      fun anything(input: Publisher<LiveRequest>): Any = input
    }

    val failure =
      assertFailsWith<IllegalArgumentException> {
        ReflectiveTools.fromMethod(BadStreamingFixture(), "anything")
      }

    assertEquals("anything takes the live input, so it must return a Publisher.", failure.message)
  }

  @Test
  fun fromMethod_twoPublisherParameters_fails() {
    // Local, so KSP, which processes this source set in Gradle, never sees this invalid tool.
    class BadStreamingFixture {
      @Tool(description = "Takes two live inputs.")
      fun two(first: Publisher<LiveRequest>, second: Publisher<LiveRequest>): String = "x"
    }

    val failure =
      assertFailsWith<IllegalArgumentException> {
        ReflectiveTools.fromMethod(BadStreamingFixture(), "two")
      }

    assertEquals(
      "two may take at most one Publisher parameter, for the live input.",
      failure.message,
    )
  }

  @Test
  fun fromMethod_publisherSubtypeParameter_fails() {
    // Local, so KSP, which processes this source set in Gradle, never sees this invalid tool.
    abstract class LivePublisher<T> : Publisher<T>

    class BadStreamingFixture {
      @Tool(description = "Takes a Publisher subtype.")
      fun subtype(input: LivePublisher<LiveRequest>): String = "x"
    }

    val failure =
      assertFailsWith<IllegalArgumentException> {
        ReflectiveTools.fromMethod(BadStreamingFixture(), "subtype")
      }

    assertEquals(
      "A Publisher parameter of subtype must be a Publisher<LiveRequest>.",
      failure.message,
    )
  }

  @Test
  fun run_singleResultPublisherAndCompletionStage_handlesResultsAndErrors() = runBlocking {
    val scheduled =
      FunctionResponse("x", mapOf("k" to 1), "x", FunctionResponseScheduling.INTERRUPT)
    fun <T> cf(v: T): CompletableFuture<T> = CompletableFuture.completedFuture(v)
    fun <T : Any> pub(vararg v: T): Publisher<T> = flowOf(*v).asPublisher()
    class AsyncSingleFixture {
      @Tool(description = "d") @SingleResult fun empty(): Publisher<String> = pub()

      @Tool(description = "d") @SingleResult fun one(): Publisher<String> = pub("ok")

      @Tool(description = "d")
      @SingleResult
      fun mapVal(): Publisher<Map<String, Int>> = pub(mapOf("a" to 1))

      @Tool(description = "d")
      @SingleResult
      fun resp(): Publisher<FunctionResponse> = pub(scheduled)

      @Tool(description = "d") @SingleResult fun two(): Publisher<String> = pub("a", "b")

      @Tool(description = "d") @SingleResult fun unitVal(): Publisher<Unit> = pub(Unit)

      @Tool(description = "d") @SingleResult fun nullPub(): Publisher<String>? = null

      @Tool(description = "d") fun plainResp(): FunctionResponse = scheduled

      @Tool(description = "d") fun nullResp(): FunctionResponse? = null

      @Tool(description = "d") fun stageScalar(): CompletionStage<String> = cf("hi")

      @Tool(description = "d") fun stageNull(): CompletableFuture<String?> = cf(null)

      @Tool(description = "d") fun stageUnit(): CompletionStage<Unit> = cf(Unit)

      @Tool(description = "d")
      fun stageMap(): CompletableFuture<Map<String, Int>> = cf(mapOf("k" to 2))

      @Tool(description = "d")
      fun stageIntMap(): CompletionStage<Map<Int, String>> = cf(mapOf(1 to "a"))

      @Tool(description = "d") fun stageResp(): CompletionStage<FunctionResponse> = cf(scheduled)

      @Tool(description = "d")
      fun stageFail(): CompletionStage<String> =
        CompletableFuture.failedFuture(IllegalStateException("stage boom"))

      @Tool(description = "d") fun nullStage(): CompletionStage<String>? = null
    }
    val f = AsyncSingleFixture()
    assertFalse(ReflectiveTools.fromMethod(f, "one").isStreaming)
    assertFalse(ReflectiveTools.fromMethod(f, "stageScalar").isStreaming)
    val cases =
      mapOf(
        "empty" to Unit,
        "unitVal" to Unit,
        "one" to mapOf("result" to "ok"),
        "mapVal" to mapOf("result" to mapOf("a" to 1)),
        "resp" to scheduled,
        "plainResp" to scheduled,
        "nullResp" to Unit,
        "stageScalar" to mapOf("result" to "hi"),
        "stageNull" to Unit,
        "stageUnit" to Unit,
        "stageMap" to mapOf("result" to mapOf("k" to 2)),
        "stageIntMap" to mapOf("result" to mapOf(1 to "a")),
        "stageResp" to scheduled,
      )
    for ((m, expected) in cases) {
      assertEquals(expected, ReflectiveTools.fromMethod(f, m).run(testToolContext(), emptyMap()))
    }
    val errors =
      mapOf(
        "two" to "two",
        "stageFail" to "stage boom",
        "nullPub" to "@SingleResult tool 'nullPub' returned null instead of a Publisher.",
        "nullStage" to
          "CompletionStage tool 'nullStage' returned null instead of a CompletionStage.",
      )
    for ((m, expectedMsg) in errors) {
      assertTrue(
        assertFailsWith<IllegalStateException> {
            ReflectiveTools.fromMethod(f, m).run(testToolContext(), emptyMap())
          }
          .message!!
          .contains(expectedMsg)
      )
    }
  }

  @Test
  fun run_pendingCompletionStage_suspendsAndCancelsFuture() = runBlocking {
    var pending = CompletableFuture<String>()
    var invoked = false
    class PendingStageFixture {
      @Tool(description = "d")
      fun pendingStage(): CompletionStage<String> {
        invoked = true
        return pending
      }
    }
    val tool = ReflectiveTools.fromMethod(PendingStageFixture(), "pendingStage")
    val deferred =
      async(start = CoroutineStart.UNDISPATCHED) { tool.run(testToolContext(), emptyMap()) }
    assertTrue(invoked)
    assertFalse(deferred.isCompleted)
    pending.complete("later")
    assertEquals(mapOf("result" to "later"), deferred.await())

    pending = CompletableFuture()
    val job = async(start = CoroutineStart.UNDISPATCHED) { tool.run(testToolContext(), emptyMap()) }
    job.cancelAndJoin()
    assertTrue(pending.isCancelled)
  }

  @Test
  fun fromMethod_invalidSingleResultOrLiveInputOnNonStreaming_fails() {
    class BadFixture {
      @Tool(description = "Bad.") @SingleResult fun badSingle(): String = "x"

      @Tool(description = "Bad.")
      @SingleResult
      fun singleLive(input: Publisher<LiveRequest>): Publisher<String> = flowOf("x").asPublisher()

      @Tool(description = "Bad.")
      fun stageLive(input: Publisher<LiveRequest>): CompletionStage<String> =
        CompletableFuture.completedFuture("x")
    }
    val f = BadFixture()
    val expected =
      mapOf(
        "badSingle" to "@SingleResult on badSingle requires a Publisher return type.",
        "singleLive" to
          "singleLive takes the live input, so it cannot be annotated with @SingleResult.",
        "stageLive" to "stageLive takes the live input, so it must return a Publisher.",
      )
    for ((name, msg) in expected) {
      assertEquals(
        msg,
        assertFailsWith<IllegalArgumentException> { ReflectiveTools.fromMethod(f, name) }.message,
      )
    }
  }

  @Test
  fun runLiveAndRunAsync_singleResultPublisherAndCompletionStage_persistFinalFunctionResponse() =
    runBlocking {
      val pubResp =
        FunctionResponse("x", mapOf("p" to 1), "x", FunctionResponseScheduling.INTERRUPT)
      val stageResp =
        FunctionResponse("x", mapOf("s" to 2), "x", FunctionResponseScheduling.WHEN_IDLE)
      class AsyncFixture {
        @Tool(description = "Pub.")
        @SingleResult
        fun pubQuote(): Publisher<FunctionResponse> = flowOf(pubResp).asPublisher()

        @Tool(description = "Stage.")
        fun stageQuote(): CompletionStage<FunctionResponse> =
          CompletableFuture.completedFuture(stageResp)

        @Tool(description = "IntMap.")
        fun intMap(): CompletionStage<Map<Int, String>> =
          CompletableFuture.completedFuture(mapOf(1 to "a"))
      }
      val f = AsyncFixture()
      val pubTool = ReflectiveTools.fromMethod(f, "pubQuote")
      val stageTool = ReflectiveTools.fromMethod(f, "stageQuote")
      val intMapTool = ReflectiveTools.fromMethod(f, "intMap")
      val expected =
        listOf(
          pubResp.copy(name = "pubQuote", id = "c1"),
          stageResp.copy(name = "stageQuote", id = "c2"),
        )
      suspend fun stored(s: InMemorySessionService) =
        s.getSession(SessionKey("app", "u", "s"))?.events.orEmpty().flatMap {
          it.functionResponses()
        }

      val liveSessions = InMemorySessionService()
      runLive(
        listOf(
          Respond(modelFunctionCallResponse("pubQuote", id = "c1")),
          AwaitSent("pub", answers("c1", mapOf("p" to 1))),
          Respond(modelFunctionCallResponse("stageQuote", id = "c2")),
          AwaitSent("stage", answers("c2", mapOf("s" to 2))),
          Respond(LlmResponse(turnComplete = true)),
        ),
        pubTool,
        extraTools = listOf(stageTool),
        sessions = liveSessions,
      )
      assertEquals(expected, stored(liveSessions))

      val asyncSessions = InMemorySessionService()
      val asyncModel =
        DummyModel.createSequential(
          "m",
          listOf(
            modelFunctionCallResponse("pubQuote", id = "c1"),
            modelFunctionCallResponse("stageQuote", id = "c2"),
            modelFunctionCallResponse("intMap", id = "c3"),
            LlmResponse(content = modelMessage("done")),
          ),
        )
      val unused =
        InMemoryRunner(
            LlmAgent("a", asyncModel, tools = listOf(pubTool, stageTool, intMapTool)),
            "app",
            sessionService = asyncSessions,
          )
          .runAsync(userId = "u", sessionId = "s", newMessage = userMessage("go"))
          .toList()
      assertEquals(
        expected + FunctionResponse("intMap", mapOf("result" to mapOf(1 to "a")), "c3"),
        stored(asyncSessions),
      )
    }

  companion object {
    private val PENDING =
      mapOf("status" to "The function is running asynchronously and the results are pending.")

    /** The id the scripted model gives each tool call. */
    private const val CALL_ID = "c1"
  }
}
