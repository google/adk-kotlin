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

package com.google.adk.kt.workflow

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.State
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class WorkflowSchemaTest {

  private val countSchema =
    Schema(type = Type.OBJECT, properties = mapOf("count" to Schema(type = Type.INTEGER)))

  /** A record whose `extra` defaults to "default", like a pydantic model with a defaulted field. */
  private val recordSchema =
    Schema(
      type = Type.OBJECT,
      properties =
        mapOf(
          "name" to Schema(type = Type.STRING),
          "value" to Schema(type = Type.INTEGER),
          "extra" to Schema(type = Type.STRING, default = "default"),
        ),
      required = listOf("name", "value"),
    )

  private fun List<Event>.outputsOf(node: String): List<Any?> =
    filter { it.nodeInfo?.name == node && it.output != null }.map { it.output }

  /** A value no failure message may quote. */
  private val secret = "SENTINEL-4711"

  /** Asserts that [block] fails with a message containing [expected] and never quoting [secret]. */
  private fun assertRejects(expected: String = "validation error: ", block: () -> Any?) {
    val message = assertFailsWith<IllegalArgumentException> { block() }.message.orEmpty()
    assertContains(message, expected)
    assertFalse(secret in message)
  }

  @Test
  fun validateInput_checksTheInputOrEachFanInTrigger() {
    val node = SchemaEcho("echo", inputSchema = countSchema)
    val join = SchemaJoin("join", inputSchema = countSchema)
    val triggers = mapOf("a" to mapOf("count" to 1), "b" to null)

    assertEquals(mapOf("count" to 1), node.validateInput(mapOf("count" to 1)))
    assertEquals(
      mapOf<String, Any>("count" to 3L, "extra" to 1),
      node.validateInput(mapOf("count" to "3", "extra" to 1)),
    )
    assertEquals("raw", SchemaEcho("plain").validateInput("raw"))
    assertEquals(triggers, join.validateInput(triggers))
    assertRejects("validation error: input of node 'echo' does not match its schema: ") {
      node.validateInput(mapOf("count" to secret))
    }
    assertRejects("validation error: output of 'a' into node 'join' does not match its schema: ") {
      join.validateInput(mapOf("a" to mapOf("count" to secret)))
    }
  }

  @Test
  fun workflow_failureNamesTheNodeInputNodeOutputOrWorkflowOutput() {
    // Arrange
    val bad = mapOf("count" to secret)
    val producer = SchemaEmitter("p", bad)
    val consumer = SchemaEcho("c", inputSchema = countSchema)
    val badInput =
      Workflow(name = "wf", edges = listOf(Edge(Start, producer), Edge(producer, consumer)))
    val badOutput =
      Workflow(name = "wf", edges = listOf(Edge(Start, SchemaEmitter("n", bad, countSchema))))
    val badScalarOutput =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaEmitter("n", secret, Schema(type = Type.INTEGER)))),
      )
    val badWorkflowOutput =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaEmitter("n", bad))),
        outputSchema = countSchema,
      )
    val good =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaEmitter("n", mapOf("count" to 1), countSchema))),
        outputSchema = countSchema,
      )

    // Act
    val events = runWorkflow(good)

    // Assert
    assertEquals(mapOf("count" to 1), events.last { it.output != null }.output)
    assertRejects(
      "validation error: input of node 'c' does not match its schema: 'count' is not an integer"
    ) {
      runWorkflow(badInput)
    }
    assertRejects(
      "validation error: output of node 'n' does not match its schema: 'count' is not an integer"
    ) {
      runWorkflow(badOutput)
    }
    assertRejects(
      "validation error: output of node 'n' does not match its schema: the value is not"
    ) {
      runWorkflow(badScalarOutput)
    }
    assertRejects("validation error: output of workflow 'wf' does not match its schema: 'count'") {
      runWorkflow(badWorkflowOutput)
    }
  }

  @Test
  fun inputSchema_fillsAnAbsentPropertyWithItsDefault() {
    // Arrange
    val node = SchemaEcho("echo", inputSchema = recordSchema)

    // Act
    val filled = node.validateInput(mapOf("name" to "x", "value" to 1))

    // Assert
    assertEquals(mapOf("name" to "x", "value" to 1, "extra" to "default"), filled)
  }

  @Test
  fun outputSchema_fillsAnAbsentPropertyWithItsDefault() {
    // Arrange: adk-python test_output_schema_inferred_coerces_defaults.
    val produce = SchemaEmitter("produce", mapOf("name" to "test", "value" to 5), recordSchema)
    val workflow = Workflow(name = "wf", edges = listOf(Edge(Start, produce)))

    // Act
    val events = runWorkflow(workflow)

    // Assert
    assertEquals(
      listOf(mapOf("name" to "test", "value" to 5, "extra" to "default")),
      events.outputsOf("produce"),
    )
  }

  @Test
  fun workflowOutputSchema_fillsDefaultsBeforeTheNextNodeReadsTheOutput() {
    // Arrange: adk-python test_workflow_output_schema_coerces_defaults.
    val inner =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaEmitter("produce", mapOf("name" to "x", "value" to 1)))),
        outputSchema = recordSchema,
      )
    val consume = SchemaEcho("consume")
    val outer = Workflow(name = "outer", edges = listOf(Edge(Start, inner), Edge(inner, consume)))

    // Act
    val events = runWorkflow(outer)

    // Assert
    assertEquals(
      listOf(mapOf("name" to "x", "value" to 1, "extra" to "default")),
      events.outputsOf("consume"),
    )
  }

  @Test
  fun workflowOutputSchema_fillsTheDefaultsOfNestedRecords() {
    // Arrange: adk-python test_workflow_output_schema_validates_multiple_terminals.
    val branchA = SchemaEmitter("branch_a", mapOf("name" to "from_a", "value" to 1))
    val branchB = SchemaEmitter("branch_b", mapOf("name" to "from_b", "value" to 2))
    val join = JoinNode("join")
    val inner =
      Workflow(
        name = "wf",
        edges =
          listOf(
            Edge(Start, branchA),
            Edge(Start, branchB),
            Edge(branchA, join),
            Edge(branchB, join),
          ),
        outputSchema =
          Schema(
            type = Type.OBJECT,
            properties = mapOf("branch_a" to recordSchema, "branch_b" to recordSchema),
            required = listOf("branch_a", "branch_b"),
          ),
      )
    val consume = SchemaEcho("consume")
    val outer = Workflow(name = "outer", edges = listOf(Edge(Start, inner), Edge(inner, consume)))

    // Act
    val events = runWorkflow(outer)

    // Assert
    assertEquals(
      listOf(
        mapOf(
          "branch_a" to mapOf("name" to "from_a", "value" to 1, "extra" to "default"),
          "branch_b" to mapOf("name" to "from_b", "value" to 2, "extra" to "default"),
        )
      ),
      events.outputsOf("consume"),
    )
  }

  @Test
  fun llmAgentNode_outputAndOutputKeyBothGetTheOutputSchemaDefaults() {
    // Arrange
    val model =
      DummyModel.createSequential(
        "model",
        listOf(LlmResponse(content = modelMessage("""{"name": "x", "value": 1}"""))),
      )
    val agent =
      LlmAgent(name = "agent", model = model, outputSchema = recordSchema, outputKey = "record")

    // Act
    val events = runWorkflow(Workflow(name = "wf", edges = listOf(Edge(Start, agent))))

    // Assert
    val filled = mapOf("name" to "x", "value" to 1L, "extra" to "default")
    assertEquals(listOf(filled), events.outputsOf("agent"))
    assertEquals(filled, events.written("record"))
  }

  @Test
  fun agentNode_checksItsInputAgainstItsInputSchema() {
    // Arrange: an agent is a node like any other, so a predecessor's output must fit its schema.
    fun feeding(value: Any): Workflow {
      val producer = SchemaEmitter("producer", value)
      val agent = SchemaAgentNode("agent", inputSchema = countSchema)
      return Workflow(name = "wf", edges = listOf(Edge(Start, producer), Edge(producer, agent)))
    }

    // Act
    val events = runWorkflow(feeding(mapOf("count" to 1)))

    // Assert
    assertEquals(mapOf("count" to 1), events.first { it.output != null }.output)
    assertRejects("validation error: input of node 'agent' does not match its schema: ") {
      runWorkflow(feeding(mapOf("count" to secret)))
    }
  }

  @Test
  fun workflow_readsTheUserContentAsJsonForItsFirstNode() {
    // Arrange
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, SchemaEcho("echo", countSchema))))

    // Act
    val events = runBlocking {
      workflow
        .runAsync(testInvocationContext(userContent = userMessage("""{"count": 42}""")))
        .toList()
    }

    // Assert
    assertEquals(mapOf("count" to 42L), events.last { it.output != null }.output)
  }

  @Test
  fun stateSchema_keyWithAColon_passesUnchecked() {
    // Arrange
    val stateSchema =
      Schema(type = Type.OBJECT, properties = mapOf("my:count" to Schema(type = Type.INTEGER)))
    fun underSchema(node: Node) =
      Workflow(name = "wf", edges = listOf(Edge(Start, node)), stateSchema = stateSchema)

    // Act
    val declared = runWorkflow(underSchema(SchemaStateNode("n", "my:count", "raw")))
    val scoped = runWorkflow(underSchema(SchemaStateNode("n", "app:any", "raw")))
    val onEvent =
      runWorkflowAsApp(underSchema(SchemaDeltaNode("n", "adk_owner:key", "raw", merge = false)))

    // Assert
    assertEquals("raw", declared.written("my:count"))
    assertEquals("raw", scoped.written("app:any"))
    assertEquals("raw", onEvent.state["adk_owner:key"])
  }

  @Test
  fun stateSchema_rejectsAnUndeclaredKeyOrAValueThatDoesNotFit() {
    // Arrange
    val stateSchema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("count" to Schema(type = Type.INTEGER), "box" to countSchema),
      )
    fun writing(key: String, value: Any) =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaStateNode("n", key, value))),
        stateSchema = stateSchema,
      )

    // Act
    val box = runWorkflow(writing("box", mapOf("count" to 1)))
    val removed = runWorkflow(writing("count", State.REMOVED))
    val quoted = runWorkflow(writing("count", "3"))
    val whole = runWorkflow(writing("count", 100.0))

    // Assert
    assertEquals(mapOf("count" to 1L), box.written("box"))
    assertEquals(3L, quoted.written("count"))
    assertEquals(100L, whole.written("count"))
    assertEquals(State.REMOVED, removed.written("count"))
    assertRejects("validation error: state key 'other' is not declared") {
      runWorkflow(writing("other", 1))
    }
    assertRejects(
      "validation error: state key 'count' does not match its schema: the value is not"
    ) {
      runWorkflow(writing("count", secret))
    }
    assertRejects("validation error: state key 'box' does not match its schema: 'count' is not") {
      runWorkflow(writing("box", mapOf("count" to secret)))
    }
  }

  @Test
  fun stateSchema_objectValue_keepsItsDefaultsAbsent() {
    // Arrange
    val workflow =
      Workflow(
        name = "wf",
        edges =
          listOf(Edge(Start, SchemaStateNode("n", "record", mapOf("name" to "x", "value" to 1)))),
        stateSchema = Schema(type = Type.OBJECT, properties = mapOf("record" to recordSchema)),
      )

    // Act
    val events = runWorkflow(workflow)

    // Assert: as in Python, a state write is checked without filling in defaults.
    assertEquals(mapOf("name" to "x", "value" to 1L), events.written("record"))
  }

  @Test
  fun stateSchema_checksADeltaAnEventCarriesOrANodeMerges() {
    // Arrange
    fun delta(value: Any, merge: Boolean) =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaDeltaNode("n", "count", value, merge))),
        stateSchema =
          Schema(type = Type.OBJECT, properties = mapOf("count" to Schema(type = Type.INTEGER))),
      )

    // Act
    val events = runWorkflow(delta(1, merge = false))
    val emitted = runWorkflow(delta("3", merge = false))
    val merged = runWorkflow(delta("2", merge = true))

    // Assert
    assertEquals(1L, events.first { "count" in it.actions.stateDelta }.actions.stateDelta["count"])
    assertEquals(3L, emitted.first { "count" in it.actions.stateDelta }.actions.stateDelta["count"])
    assertEquals(2L, merged.first { "count" in it.actions.stateDelta }.actions.stateDelta["count"])
    assertRejects(
      "validation error: state key 'count' does not match its schema: the value is not"
    ) {
      runWorkflow(delta(secret, merge = false))
    }
    assertRejects(
      "validation error: state key 'count' does not match its schema: the value is not"
    ) {
      runWorkflow(delta(secret, merge = true))
    }
  }

  @Test
  fun stateSchema_storesTheCheckedValueAsAReloadedSessionReadsIt() {
    // Arrange
    val stateSchema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "count" to Schema(type = Type.INTEGER),
            "ids" to Schema(type = Type.ARRAY, items = Schema(type = Type.INTEGER)),
          ),
      )
    val live = mutableMapOf<String, Any?>()
    val writer = SchemaStateWriter("n", mapOf("count" to 3, "ids" to mutableListOf(1, 2)), live)
    val workflow =
      Workflow(name = "wf", edges = listOf(Edge(Start, writer)), stateSchema = stateSchema)

    // Act
    val session = runWorkflowAsApp(workflow)

    // Assert: a JSON-backed session reads an integer back as a Long.
    val written = session.events.first { "count" in it.actions.stateDelta }
    val reloaded =
      adkJson.decodeFromString(
        Event.serializer(),
        adkJson.encodeToString(Event.serializer(), written),
      )
    val expected: Map<String, Any?> = mapOf("count" to 3L, "ids" to listOf(1L, 2L))
    assertEquals(expected, reloaded.actions.stateDelta.filterKeys { it in expected })
    assertEquals(expected, written.actions.stateDelta.filterKeys { it in expected })
    assertEquals(expected, live)
    assertEquals(expected, expected.keys.associateWith { session.state[it] })
  }

  @Test
  fun stateSchema_checksAnUpdateStateTypedWrite() {
    fun writing(key: String) =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, TypedStateNode("n") { it.updateStateTyped(key, 3) })),
        stateSchema = countSchema,
      )

    assertEquals(3L, runWorkflow(writing("count")).written("count"))
    assertRejects("validation error: state key 'other' is not declared") {
      runWorkflow(writing("other"))
    }
  }

  @Test
  fun stateSchema_rejectsAValueWithNoJsonForm() {
    // Arrange: a property with no type accepts any value, but a session can only store JSON.
    fun writing(value: Any) =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaStateNode("n", "any", value))),
        stateSchema = Schema(type = Type.OBJECT, properties = mapOf("any" to Schema())),
      )

    // Act
    val events = runWorkflow(writing(mapOf("x" to 1.5)))

    // Assert
    assertEquals(mapOf("x" to 1.5), events.written("any"))
    assertRejects(
      "validation error: state key 'any' holds a value of type Opaque, which has no JSON form."
    ) {
      runWorkflow(writing(Opaque(secret)))
    }
    assertRejects("validation error: state key 'any' holds a value that is not strict JSON") {
      runWorkflow(writing(Double.NaN))
    }
    assertRejects("validation error: state key 'any' holds a value that is not strict JSON") {
      runWorkflow(writing(mapOf("x" to Double.POSITIVE_INFINITY)))
    }
  }

  @Test
  @OptIn(ExperimentalAuthApi::class)
  fun stateSchema_keepsATypedCredentialTyped_soEventJsonStillRedactsIt() {
    // Arrange
    val credential = AuthCredential.ApiKey(Secret(secret))
    val bareSecret = Secret(secret)
    val config =
      AuthConfig(
        authScheme = AuthScheme.ApiKey(name = "key", location = AuthScheme.ApiKey.Location.QUERY),
        rawAuthCredential = credential,
      )
    val writes =
      mapOf(
        "auth" to mapOf("key" to credential, "count" to 1),
        "secret" to bareSecret,
        "config" to config,
        "keys" to listOf(credential),
      )
    val live = mutableMapOf<String, Any?>()
    val workflow =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaStateWriter("n", writes, live))),
        stateSchema =
          Schema(type = Type.OBJECT, properties = writes.keys.associateWith { Schema() }),
      )

    // Act
    val written = runWorkflow(workflow).first { "auth" in it.actions.stateDelta }

    // Assert: each typed value stays the same instance, and adkJson, which the web server writes
    // events with, leaves the secret out.
    for (state in listOf<Map<String, Any?>>(written.actions.stateDelta, live)) {
      assertEquals(mapOf("key" to credential, "count" to 1L), state["auth"])
      assertSame(credential, (state["auth"] as Map<*, *>)["key"])
      assertSame(bareSecret, state["secret"])
      assertSame(config, state["config"])
      assertSame(credential, (state["keys"] as List<*>).single())
    }
    assertFalse(secret in adkJson.encodeToString(Event.serializer(), written))
  }

  @Test
  fun stateSchema_storesADeltaDetachedFromTheCallersList() {
    // Arrange
    fun delta(ids: MutableList<Long>, merge: Boolean) =
      Workflow(
        name = "wf",
        edges = listOf(Edge(Start, SchemaDeltaNode("n", "ids", ids, merge))),
        stateSchema =
          Schema(
            type = Type.OBJECT,
            properties =
              mapOf("ids" to Schema(type = Type.ARRAY, items = Schema(type = Type.INTEGER))),
          ),
      )
    val emittedIds = mutableListOf(1L, 2L)
    val mergedIds = mutableListOf(1L, 2L)

    // Act
    val emitted = runWorkflow(delta(emittedIds, merge = false))
    val merged = runWorkflow(delta(mergedIds, merge = true))
    emittedIds += 3L
    mergedIds += 3L

    // Assert
    assertEquals(listOf(1L, 2L), emitted.written("ids"))
    assertEquals(listOf(1L, 2L), merged.written("ids"))
  }

  @Test
  @OptIn(ExperimentalAuthApi::class)
  fun stateSchema_authCredential_passesUnderUndeclaredKeyAndChecksDeclaredKey() {
    // Arrange
    val credential = AuthCredential.ApiKey(Secret(secret))
    val stateSchema =
      Schema(type = Type.OBJECT, properties = mapOf("count" to Schema(type = Type.INTEGER)))
    fun underSchema(node: Node) =
      Workflow(name = "wf", edges = listOf(Edge(Start, node)), stateSchema = stateSchema)

    // Act
    val written = runWorkflow(underSchema(SchemaStateNode("n", "adk_apiKey_1234", credential)))
    val merged =
      runWorkflow(underSchema(SchemaDeltaNode("n", "custom_cred", credential, merge = true)))
    val emitted =
      runWorkflow(underSchema(SchemaDeltaNode("n", "adk_apiKey_5678", credential, merge = false)))

    // Assert
    assertEquals(credential, written.written("adk_apiKey_1234"))
    assertEquals(credential, merged.written("custom_cred"))
    assertEquals(credential, emitted.written("adk_apiKey_5678"))
    assertRejects(
      "validation error: state key 'count' does not match its schema: the value is not"
    ) {
      runWorkflow(underSchema(SchemaStateNode("n", "count", credential)))
    }
  }
}

/** A value with no JSON form, whose text no failure message may quote. */
private class Opaque(private val text: String) {
  override fun toString(): String = text
}

/** Returns the value the first event writing [key] puts in its state delta. */
private fun List<Event>.written(key: String): Any? =
  first { key in it.actions.stateDelta }.actions.stateDelta[key]

/** A minimal agent used as a graph node, with an optional [inputSchema]. */
private class SchemaAgentNode(name: String, override val inputSchema: Schema? = null) :
  BaseAgent(name = name) {
  override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()
}

/** Returns a fixed value as output; may declare an [outputSchema]. */
private class SchemaEmitter(
  override val name: String,
  private val value: Any?,
  override val outputSchema: Schema? = null,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(value) }
}

/** Emits its input as output; may declare an [inputSchema]. */
private class SchemaEcho(override val name: String, override val inputSchema: Schema? = null) :
  Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(nodeInput) }
}

/** A fan-in node that emits the outputs of all its predecessors; may declare an [inputSchema]. */
private class SchemaJoin(override val name: String, override val inputSchema: Schema? = null) :
  Node {
  override val requiresAllPredecessors: Boolean = true

  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow { emit(nodeInput) }
}

/**
 * Puts one state key on an event it emits or, with [merge], through [Context.mergeEventActions].
 */
private class SchemaDeltaNode(
  override val name: String,
  private val key: String,
  private val value: Any,
  private val merge: Boolean,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    val actions = EventActions(stateDelta = mutableMapOf(key to value))
    if (merge) {
      context.mergeEventActions(actions)
      emit("done")
    } else {
      emit(Event(author = name, actions = actions))
    }
  }
}

/** Writes each of [writes], then records in [live] what [Context.state] holds for each key. */
private class SchemaStateWriter(
  override val name: String,
  private val writes: Map<String, Any>,
  private val live: MutableMap<String, Any?>,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    writes.forEach { (key, value) -> context.updateState(key, value) }
    writes.keys.forEach { live[it] = context.state[it] }
    emit("done")
  }
}

/** Writes state through [write], then outputs "done". */
private class TypedStateNode(override val name: String, private val write: (Context) -> Unit) :
  Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    write(context)
    emit("done")
  }
}

/** Writes one state key, then emits a marker. */
private class SchemaStateNode(
  override val name: String,
  private val key: String,
  private val value: Any,
) : Node {
  override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
    context.updateState(key, value)
    emit("done")
  }
}
