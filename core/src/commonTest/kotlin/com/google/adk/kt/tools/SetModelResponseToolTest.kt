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
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.testing.DummyTool
import com.google.adk.kt.testing.modelFunctionCallResponse
import com.google.adk.kt.testing.testToolContext
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class SetModelResponseToolTest {

  private val outputSchema =
    Schema(
      type = Type.OBJECT,
      properties =
        mapOf("name" to Schema(type = Type.STRING), "city" to Schema(type = Type.STRING)),
      required = listOf("name"),
    )

  @Test
  fun declaration_exposesOutputSchemaAsParameters() {
    val declaration = SetModelResponseTool(outputSchema).declaration()

    assertEquals(SetModelResponseTool.NAME, declaration.name)
    assertEquals(outputSchema, declaration.parameters)
  }

  @Test
  fun run_validArgs_returnsArgsUnchanged() = runBlocking {
    val tool = SetModelResponseTool(outputSchema)
    val args = mapOf<String, Any>("name" to "John", "city" to "NYC")

    val result = tool.run(testToolContext(), args)

    assertEquals(args, result)
  }

  @Test
  fun run_argsWithoutADefaultedField_returnsAndRecordsTheDefault() = runBlocking {
    val schema =
      outputSchema.copy(
        properties =
          outputSchema.properties!! + ("city" to Schema(type = Type.STRING, default = "NYC"))
      )
    val tool = SetModelResponseTool(schema)

    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("name" to "John"))

    assertEquals(mapOf("name" to "John", "city" to "NYC"), result)
    assertEquals("""{"name":"John","city":"NYC"}""", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_nullForANullableDefaultedField_dropsItWithoutTheDefault() = runBlocking {
    // As in Python, a default stands in only for a field the model leaves out, not one it sends as
    // null when the schema accepts null; the null is then dropped like any optional null. LlmAgent
    // still fills the default into outputKey when it re-parses the recorded answer, as Python does.
    val city = Schema(type = Type.STRING, nullable = true, default = "NYC")
    val state =
      Schema(anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.NULL)), default = "NY")
    val home = Schema(type = Type.OBJECT, properties = mapOf("city" to city))
    val schema =
      outputSchema.copy(
        properties =
          outputSchema.properties!! +
            ("city" to city) +
            ("state" to state) +
            ("home" to home) +
            ("homes" to Schema(type = Type.ARRAY, items = home))
      )
    val tool = SetModelResponseTool(schema)

    val result =
      tool.run(
        testToolContext(functionCallId = "call_1"),
        mapOf(
          "name" to "John",
          "city" to null,
          "state" to null,
          "home" to mapOf("city" to null),
          "homes" to listOf(mapOf("city" to null)),
        ),
      )

    val empty = emptyMap<String, Any>()
    assertEquals(mapOf("name" to "John", "home" to empty, "homes" to listOf(empty)), result)
    assertEquals("""{"name":"John","home":{},"homes":[{}]}""", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_nullForANonNullableDefaultedField_getsTheDefault() = runBlocking {
    // When the schema rejects null for an optional field, the tool treats null as omitted and
    // applies the default, matching what LlmAgent stores in outputKey when it parses the recorded
    // answer.
    val city = Schema(type = Type.STRING, default = "NYC")
    val home = Schema(type = Type.OBJECT, properties = mapOf("city" to city))
    val schema =
      outputSchema.copy(
        properties =
          outputSchema.properties!! +
            ("city" to city) +
            ("home" to home) +
            ("homes" to Schema(type = Type.ARRAY, items = home))
      )
    val tool = SetModelResponseTool(schema)

    val result =
      tool.run(
        testToolContext(functionCallId = "call_1"),
        mapOf(
          "name" to "John",
          "city" to null,
          "home" to mapOf("city" to null),
          "homes" to listOf(mapOf("city" to null)),
        ),
      )

    val nyc = mapOf("city" to "NYC")
    assertEquals(
      mapOf("name" to "John", "city" to "NYC", "home" to nyc, "homes" to listOf(nyc)),
      result,
    )
    assertEquals(
      """{"name":"John","home":{"city":"NYC"},"homes":[{"city":"NYC"}],"city":"NYC"}""",
      tool.validatedResponseJson("call_1"),
    )
  }

  @Test
  fun run_argsMissingRequiredField_returnsFeedbackAndRecordsNothing() = runBlocking {
    val tool = SetModelResponseTool(outputSchema)

    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("city" to "NYC"))

    assertThat(result)
      .isEqualTo(
        mapOf(
          "error" to
            "Validation Error found:\nOutput args does not contain required name\nRecall the " +
              "set_model_response function correctly, fix the errors, and call it again with " +
              "all required fields using the correct types."
        )
      )
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_argsWithUnknownField_returnsFeedbackWithoutTheSchemaDump() = runBlocking {
    val tool = SetModelResponseTool(outputSchema)

    val result = tool.run(testToolContext(), mapOf("name" to "John", "unknown" to "x"))

    assertThat(result["error"] as String)
      .startsWith("Validation Error found:\nOutput arg: unknown doesn't exist in output schema\n")
  }

  @Test
  fun run_nestedMismatch_feedbackNamesTheNestedCause() = runBlocking {
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to
              Schema(
                type = Type.OBJECT,
                properties = mapOf("answer" to Schema(type = Type.STRING)),
                required = listOf("answer"),
              )
          ),
      )
    val tool = SetModelResponseTool(schema)

    val result = tool.run(testToolContext(), mapOf("result" to emptyMap<String, Any?>()))

    assertThat(result["error"] as String)
      .startsWith(
        "Validation Error found:\nOutput arg: result type does not match output schema\n" +
          "Output args does not contain required answer\n"
      )
  }

  @Test
  fun declaration_untypedSchemaWithProperties_declaresAnObject() {
    // Arrange
    val untyped = Schema(properties = mapOf("answer" to Schema(type = Type.STRING)))

    // Act
    val parameters = SetModelResponseTool(untyped).declaration().parameters

    // Assert
    assertEquals(untyped.copy(type = Type.OBJECT), parameters)
  }

  @Test
  fun declaration_objectWithAnyOfOfObjects_keepsItAsParameters() {
    // Arrange: the object's own properties type its fields; its `anyOf` only says which to send.
    val oneOfTheseFields =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.INTEGER), "b" to Schema(type = Type.STRING)),
        anyOf = listOf(Schema(required = listOf("a")), Schema(required = listOf("b"))),
      )

    // Act
    val parameters = SetModelResponseTool(oneOfTheseFields).declaration().parameters

    // Assert
    assertEquals(oneOfTheseFields, parameters)
  }

  @Test
  fun declaration_schemaNotLimitedToObjects_wrapsItInAResponseParameter() {
    // Arrange
    val schemas =
      listOf(
        Schema(type = Type.ARRAY, items = Schema(type = Type.STRING)),
        Schema(type = Type.STRING),
        Schema(anyOf = listOf(Schema(type = Type.INTEGER), Schema(type = Type.STRING))),
        Schema(
          anyOf = listOf(Schema(items = Schema(type = Type.STRING)), Schema(type = Type.STRING))
        ),
        Schema(anyOf = listOf(outputSchema, Schema(type = Type.STRING))),
        Schema(anyOf = listOf(outputSchema, Schema(type = Type.NULL))),
        outputSchema.copy(
          anyOf = listOf(Schema(required = listOf("city")), Schema(type = Type.NULL))
        ),
        Schema(anyOf = listOf(outputSchema, Schema(type = Type.OBJECT))),
        outputSchema.copy(nullable = true),
        Schema(
          properties = mapOf("x" to Schema(type = Type.STRING)),
          anyOf = listOf(Schema(required = listOf("x")), Schema(type = Type.NULL)),
        ),
        Schema(items = Schema(type = Type.INTEGER), anyOf = listOf(Schema(type = Type.STRING))),
        Schema(),
      )

    for (schema in schemas) {
      // Act
      val parameters = SetModelResponseTool(schema).declaration().parameters

      // Assert
      val wrapped =
        Schema(
          type = Type.OBJECT,
          properties = mapOf("response" to schema),
          required = listOf("response"),
        )
      assertEquals(wrapped, parameters, "for $schema")
    }
  }

  @Test
  fun declaration_untypedEnumSchema_wrapsItAsAString() {
    // Arrange
    val untypedEnum = Schema(enum = listOf("a", "b"))

    // Act
    val parameters = SetModelResponseTool(untypedEnum).declaration().parameters

    // Assert
    assertEquals(
      Schema(
        type = Type.OBJECT,
        properties = mapOf("response" to untypedEnum.copy(type = Type.STRING)),
        required = listOf("response"),
      ),
      parameters,
    )
  }

  @Test
  fun declaration_untypedListSchema_wrapsItAsAnArray() {
    // Arrange
    val untypedList = Schema(items = Schema(type = Type.INTEGER))

    // Act
    val parameters = SetModelResponseTool(untypedList).declaration().parameters

    // Assert
    assertEquals(
      Schema(
        type = Type.OBJECT,
        properties = mapOf("response" to untypedList.copy(type = Type.ARRAY)),
        required = listOf("response"),
      ),
      parameters,
    )
  }

  @Test
  fun run_untypedListSchemaWithAWrongItem_returnsFeedbackAndRecordsNothing() = runBlocking {
    // Arrange
    val tool = SetModelResponseTool(Schema(items = Schema(type = Type.INTEGER)))

    // Act
    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("response" to listOf("x")))

    // Assert
    assertThat(result.keys).containsExactly("error")
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_untypedObjectOrNullSchema_recordsANull() = runBlocking {
    // Arrange: a type on the wrapped schema would rule out its NULL branch.
    val objectOrNull =
      Schema(
        properties = mapOf("x" to Schema(type = Type.STRING)),
        anyOf = listOf(Schema(required = listOf("x")), Schema(type = Type.NULL)),
      )
    val tool = SetModelResponseTool(objectOrNull)

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("response" to null))

    // Assert
    assertEquals(mapOf("result" to null), result)
    assertEquals("null", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_wrappedSchema_recordsTheValueAndAnswersWithAResult() = runBlocking {
    // Arrange
    val tool = SetModelResponseTool(Schema(type = Type.ARRAY, items = Schema(type = Type.INTEGER)))

    // Act
    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("response" to listOf(1.0, 2.0)))

    // Assert: whole numbers come back as integers, in the function response and the final JSON.
    assertEquals(mapOf("result" to listOf(1L, 2L)), result)
    assertEquals("[1,2]", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_wrappedArrayWithOptionalNull_dropsTheNull() = runBlocking {
    // Arrange: `city` is optional in each item, and models often send null for it.
    val tool = SetModelResponseTool(Schema(type = Type.ARRAY, items = outputSchema))

    // Act
    val result =
      tool.run(
        testToolContext(functionCallId = "call_1"),
        mapOf("response" to listOf(mapOf("name" to "x", "city" to null))),
      )

    // Assert
    assertEquals(mapOf("result" to listOf(mapOf("name" to "x"))), result)
    assertEquals("""[{"name":"x"}]""", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_wrappedSchemaMismatch_returnsFeedbackAndRecordsNothing() = runBlocking {
    // Arrange
    val tool = SetModelResponseTool(Schema(type = Type.ARRAY, items = Schema(type = Type.STRING)))

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("x" to "y"))

    // Assert
    assertThat(result.keys).containsExactly("error")
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_valueOutsideTheEnum_returnsFeedbackAndRecordsNothing() = runBlocking {
    // Arrange
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("answer" to Schema(type = Type.STRING, enum = listOf("YES", "NO"))),
        required = listOf("answer"),
      )
    val tool = SetModelResponseTool(schema)

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("answer" to "MAYBE"))

    // Assert: the feedback names the rule but not the value.
    val error = result["error"] as String
    assertThat(error).contains("'answer' is not one of the schema's enum values")
    assertThat(error).doesNotContain("MAYBE")
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_wrappedValueOutsideTheEnum_returnsFeedbackAndRecordsNothing() = runBlocking {
    // Arrange
    val tool = SetModelResponseTool(Schema(enum = listOf("YES", "NO")))

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("response" to "MAYBE"))

    // Assert
    val error = result["error"] as String
    assertThat(error).contains("is not one of the schema's enum values")
    assertThat(error).doesNotContain("MAYBE")
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_omittedFieldWithADefaultOutsideTheEnum_returnsFeedbackAndRecordsNothing() = runBlocking {
    // Arrange: the default the node would fill in for an omitted `answer` is not an enum value.
    val answer = Schema(type = Type.STRING, enum = listOf("YES", "NO"), default = "MAYBE")
    val tool =
      SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("answer" to answer)))

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), emptyMap())

    // Assert
    assertThat(result["error"] as String)
      .contains("'answer' is not one of the schema's enum values")
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_branchDefaultOutsideTheEnum_returnsFeedbackAndRecordsNothing() = runBlocking {
    // Arrange: the node's output check fills the branch's default "A" before checking the enum.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("answer" to Schema(type = Type.STRING, enum = listOf("YES", "NO"))),
        anyOf =
          listOf(Schema(properties = mapOf("answer" to Schema(type = Type.STRING, default = "A")))),
      )
    val tool = SetModelResponseTool(schema)

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), emptyMap())

    // Assert
    assertThat(result["error"] as String).contains("is not one of the schema's enum values")
    assertThat(tool.validatedResponseJson("call_1")).isNull()
  }

  @Test
  fun run_enumDecidesTheUnionBranchThatNeedsANull_recordsTheRawArgs() = runBlocking {
    // Arrange: only the `kind` enum tells the branches apart, and branch A requires a null `a`.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "kind" to Schema(type = Type.STRING),
            "a" to Schema(type = Type.STRING, nullable = true),
          ),
        anyOf =
          listOf(
            Schema(
              properties =
                mapOf(
                  "kind" to Schema(type = Type.STRING, enum = listOf("A")),
                  "a" to Schema(type = Type.STRING, nullable = true),
                ),
              required = listOf("kind", "a"),
            ),
            Schema(
              properties = mapOf("kind" to Schema(type = Type.STRING, enum = listOf("B"))),
              required = listOf("kind"),
            ),
          ),
      )
    val tool = SetModelResponseTool(schema)

    // Act
    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("kind" to "A", "a" to null))

    // Assert
    assertThat(result).isEqualTo(mapOf("kind" to "A", "a" to null))
    assertThat(tool.validatedResponseJson("call_1")).isEqualTo("""{"kind":"A","a":null}""")
  }

  @Test
  fun run_anyOfBranchOmittingAParentKey_recordsTheAnswer() = runBlocking {
    // Arrange: the branch picks `kind` and needs `a`, and leaves `note` to the parent.
    val text = Schema(type = Type.STRING)
    val branch =
      Schema(
        properties = mapOf("kind" to Schema(type = Type.STRING, enum = listOf("A")), "a" to text),
        required = listOf("kind", "a"),
      )
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("kind" to text, "a" to text, "note" to text),
        anyOf = listOf(branch),
      )
    val tool = SetModelResponseTool(schema)
    val answer = mapOf("kind" to "A", "a" to "x", "note" to "hi")

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), answer)

    // Assert
    assertThat(result).isEqualTo(answer)
    assertThat(tool.validatedResponseJson("call_1"))
      .isEqualTo("""{"kind":"A","a":"x","note":"hi"}""")
  }

  @Test
  fun run_enumTooComplexToCheck_throws() =
    runBlocking<Unit> {
      // Arrange: validation passes the first leaf, but the enum check tries every branch.
      var nested = Schema(type = Type.STRING, enum = listOf("YES", "NO"))
      repeat(24) { nested = Schema(anyOf = listOf(nested, nested)) }
      val tool = SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("x" to nested)))

      // Act
      val failure =
        assertFailsWith<SchemaUtils.SchemaTooComplexException> {
          tool.run(testToolContext(), mapOf("x" to "MAYBE"))
        }

      // Assert
      assertThat(failure).hasMessageThat().contains("union alternatives")
    }

  @Test
  fun runAsync_arraySchema_endsTurnWithTheArrayAndSavesIt() = runBlocking {
    // Arrange
    val model =
      DummyModel.createSequential(
        "gemini-2.5-flash",
        listOf(
          modelFunctionCallResponse(
            SetModelResponseTool.NAME,
            mapOf("response" to listOf("a", "b")),
            id = "call_1",
          )
        ),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool("lookup", declares = true)),
        outputSchema = Schema(type = Type.ARRAY, items = Schema(type = Type.STRING)),
        outputKey = "out",
      )
    val runner = InMemoryRunner(agent = agent)

    // Act
    val events =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

    // Assert
    val toolResponse = events.flatMap { it.functionResponses() }.single()
    assertThat(toolResponse.response).isEqualTo(mapOf("result" to listOf("a", "b")))
    val finalEvent = events.last()
    assertThat(finalEvent.isFinalResponse).isTrue()
    assertThat(finalEvent.content?.parts?.single()?.text).isEqualTo("""["a","b"]""")
    assertThat(finalEvent.actions.stateDelta["out"]).isEqualTo(listOf("a", "b"))
  }

  @Test
  fun run_schemaTooComplexToValidate_throws() =
    runBlocking<Unit> {
      // Each level reuses one child on both branches, so validation gives up.
      var nested = Schema(type = Type.STRING)
      repeat(24) { nested = Schema(anyOf = listOf(nested, nested)) }
      val tool = SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("x" to nested)))

      val failure =
        assertFailsWith<IllegalArgumentException> { tool.run(testToolContext(), mapOf("x" to 42)) }
      assertThat(failure).hasMessageThat().contains("too complex to validate")
    }

  @Test
  fun run_rawArgsTooComplexToValidate_returnsTheFixableError() =
    runBlocking<Unit> {
      // Arrange: without the null `x`, `y` fails as a type mismatch; with it, validation gives up.
      var nested = Schema(type = Type.STRING)
      repeat(24) { nested = Schema(anyOf = listOf(nested, nested)) }
      val schema =
        Schema(
          type = Type.OBJECT,
          properties = mapOf("x" to nested, "y" to Schema(type = Type.STRING)),
        )
      val tool = SetModelResponseTool(schema)

      // Act
      val result = tool.run(testToolContext(), mapOf("x" to null, "y" to 5))

      // Assert: the model can fix `y`, so it gets that error instead of a throw.
      assertThat(result["error"] as String).contains("y")
      assertThat(result["error"] as String).doesNotContain("too complex")
    }

  @Test
  fun run_topLevelUnionOfObjectsMatchingNoBranch_returnsAnError() = runBlocking {
    // Arrange: the model can fix an answer that matches neither object.
    val withA =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.STRING)),
        required = listOf("a"),
      )
    val withB =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("b" to Schema(type = Type.STRING)),
        required = listOf("b"),
      )
    val tool = SetModelResponseTool(Schema(anyOf = listOf(withA, withB)))

    // Act
    val result = tool.run(testToolContext(), mapOf("response" to mapOf("c" to "x")))

    // Assert
    assertThat(result["error"] as String).startsWith("Validation Error found:")
  }

  @Test
  fun run_untypedObjectSchemaMissingARequiredField_returnsAnError() = runBlocking {
    // Arrange: a schema with properties but no type describes an object.
    val schema =
      Schema(
        properties = mapOf("answer" to Schema(type = Type.STRING)),
        required = listOf("answer"),
      )
    val tool = SetModelResponseTool(schema)

    // Act
    val result = tool.run(testToolContext(), emptyMap())

    // Assert
    assertThat(result["error"] as String).contains("required answer")
  }

  @Test
  fun run_nullOptionalFields_dropsThemAtEveryDepth() = runBlocking {
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to
              Schema(
                type = Type.OBJECT,
                properties =
                  mapOf(
                    "answer" to Schema(type = Type.STRING),
                    "note" to Schema(type = Type.STRING),
                  ),
              ),
            "error" to Schema(type = Type.OBJECT),
          ),
      )
    val tool = SetModelResponseTool(schema)

    val result =
      tool.run(
        testToolContext(),
        mapOf("result" to mapOf("answer" to "42", "note" to null), "error" to null),
      )

    assertThat(result).isEqualTo(mapOf("result" to mapOf("answer" to "42")))
  }

  @Test
  fun run_validArgsWithOptionalNull_recordsThemWithoutIt() = runBlocking {
    // The nullable `note` lets the arguments pass as sent.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "answer" to Schema(type = Type.STRING),
            "note" to Schema(type = Type.STRING, nullable = true),
          ),
        required = listOf("answer"),
      )
    val tool = SetModelResponseTool(schema)

    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("answer" to "42", "note" to null))

    assertThat(result).isEqualTo(mapOf("answer" to "42"))
    assertThat(tool.validatedResponseJson("call_1")).isEqualTo("""{"answer":"42"}""")
  }

  @Test
  fun run_nullThatOnlyTheRawArgsSatisfy_recordsTheRawArgs() = runBlocking {
    // Dropping the optional null `a` would leave a value that matches neither union branch.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "kind" to Schema(type = Type.STRING),
            "a" to Schema(type = Type.STRING, nullable = true),
            "b" to Schema(type = Type.STRING),
          ),
        anyOf =
          listOf(Schema(required = listOf("kind", "a")), Schema(required = listOf("kind", "b"))),
      )
    val tool = SetModelResponseTool(schema)

    val result = tool.run(testToolContext(), mapOf("kind" to "x", "a" to null))

    assertThat(result).isEqualTo(mapOf("kind" to "x", "a" to null))
  }

  @Test
  fun run_nullRequiredNullableField_keepsIt() = runBlocking {
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("answer" to Schema(type = Type.STRING, nullable = true)),
        required = listOf("answer"),
      )
    val tool = SetModelResponseTool(schema)

    val result = tool.run(testToolContext(), mapOf("answer" to null))

    assertThat(result).isEqualTo(mapOf("answer" to null))
  }

  @Test
  fun run_nullRequiredFieldThatAcceptsNull_keepsIt() = runBlocking {
    // Neither field is marked nullable, but each accepts null: one is untyped, one a union.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "untyped" to Schema(),
            "union" to Schema(anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.NULL))),
          ),
        required = listOf("untyped", "union"),
      )
    val tool = SetModelResponseTool(schema)

    val result = tool.run(testToolContext(), mapOf("untyped" to null, "union" to null))

    assertThat(result).isEqualTo(mapOf("untyped" to null, "union" to null))
  }

  @Test
  fun run_nullThatANestedUnionBranchRequires_keepsIt() = runBlocking {
    // Only the union's object branch requires `a`; the null `error` rules out the raw arguments.
    val branch =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.STRING, nullable = true)),
        required = listOf("a"),
      )
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to Schema(anyOf = listOf(branch, Schema(type = Type.NULL))),
            "error" to Schema(type = Type.OBJECT),
          ),
      )
    val tool = SetModelResponseTool(schema)

    val result = tool.run(testToolContext(), mapOf("result" to mapOf("a" to null), "error" to null))

    assertThat(result).isEqualTo(mapOf("result" to mapOf("a" to null)))
  }

  @Test
  fun run_nullOptionalFieldInAListOfObjects_dropsItFromEachItem() = runBlocking {
    // `note` is optional and not nullable, so only the arguments without it validate.
    val item =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf("name" to Schema(type = Type.STRING), "note" to Schema(type = Type.STRING)),
      )
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("items" to Schema(type = Type.ARRAY, items = item)),
      )
    val tool = SetModelResponseTool(schema)

    val result =
      tool.run(testToolContext(), mapOf("items" to listOf(mapOf("name" to "a", "note" to null))))

    assertThat(result).isEqualTo(mapOf("items" to listOf(mapOf("name" to "a"))))
  }

  @Test
  fun run_requiredNullUnderAdditionalProperties_keepsIt() = runBlocking {
    // Arrange: each undeclared key's value requires `a`, which may be null.
    val value =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.STRING, nullable = true)),
        required = listOf("a"),
      )
    val tool = SetModelResponseTool(Schema(type = Type.OBJECT, additionalProperties = value))

    // Act
    val result = tool.run(testToolContext(), mapOf("k" to mapOf("a" to null)))

    // Assert
    assertThat(result).isEqualTo(mapOf("k" to mapOf("a" to null)))
  }

  @Test
  fun run_nullOptionalFieldInANestedOneOfTheseFieldsObject_dropsIt() = runBlocking {
    // Arrange: `outcome` types its own fields; its `anyOf` only says which one to send.
    val outcome =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.INTEGER), "b" to Schema(type = Type.STRING)),
        anyOf = listOf(Schema(required = listOf("a")), Schema(required = listOf("b"))),
      )
    val tool =
      SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("outcome" to outcome)))

    // Act
    val result = tool.run(testToolContext(), mapOf("outcome" to mapOf("a" to 1L, "b" to null)))

    // Assert
    assertThat(result).isEqualTo(mapOf("outcome" to mapOf("a" to 1L)))
  }

  @Test
  fun run_requiredNullOfAParentWithANullBranch_keepsIt() = runBlocking {
    // Arrange: `outcome` requires the nullable `note` itself; its one non-NULL branch does not.
    val outcome =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "a" to Schema(type = Type.INTEGER),
            "note" to Schema(type = Type.STRING, nullable = true),
          ),
        required = listOf("note"),
        anyOf = listOf(Schema(required = listOf("a")), Schema(type = Type.NULL)),
      )
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("outcome" to outcome, "error" to Schema(type = Type.OBJECT)),
      )
    val tool = SetModelResponseTool(schema)

    // Act: the null `error` rules out the raw arguments, so `note` must survive the drop.
    val result =
      tool.run(
        testToolContext(),
        mapOf("outcome" to mapOf("a" to 1L, "note" to null), "error" to null),
      )

    // Assert
    assertThat(result).isEqualTo(mapOf("outcome" to mapOf("a" to 1L, "note" to null)))
  }

  @Test
  fun run_nullInsideAFreeFormObject_keepsIt() = runBlocking {
    // Arrange: `error` declares no properties, so its keys are data, as in a pydantic dict field.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf("answer" to Schema(type = Type.STRING), "error" to Schema(type = Type.OBJECT)),
      )
    val tool = SetModelResponseTool(schema)

    // Act
    val result =
      tool.run(testToolContext(), mapOf("answer" to "42", "error" to mapOf("code" to null)))

    // Assert
    assertThat(result).isEqualTo(mapOf("answer" to "42", "error" to mapOf("code" to null)))
  }

  @Test
  fun run_nullInsideAUnionOfSeveralObjects_keepsIt() = runBlocking {
    // The union names no single branch, so `note` stays; the null `error` rules out raw args.
    val withNote =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "a" to Schema(type = Type.STRING),
            "note" to Schema(type = Type.STRING, nullable = true),
          ),
        required = listOf("a", "note"),
      )
    val withB =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("b" to Schema(type = Type.STRING)),
        required = listOf("b"),
      )
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to Schema(anyOf = listOf(withNote, withB)),
            "error" to Schema(type = Type.OBJECT),
          ),
      )
    val tool = SetModelResponseTool(schema)

    val result =
      tool.run(
        testToolContext(),
        mapOf("result" to mapOf("a" to "x", "note" to null), "error" to null),
      )

    assertThat(result).isEqualTo(mapOf("result" to mapOf("a" to "x", "note" to null)))
  }

  @Test
  fun runAsync_requiredNullField_keepsItInFinalTextAndState() = runBlocking {
    // Arrange: the null `error` rules out the raw arguments, so `answer` must survive the drop.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "answer" to Schema(type = Type.STRING, nullable = true),
            "error" to Schema(type = Type.OBJECT),
          ),
        required = listOf("answer"),
      )
    val model =
      DummyModel.createSequential(
        "gemini-2.5-flash",
        listOf(
          modelFunctionCallResponse(
            SetModelResponseTool.NAME,
            mapOf("answer" to null, "error" to null),
            id = "call_1",
          )
        ),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool("lookup", declares = true)),
        outputSchema = schema,
        outputKey = "result",
      )
    val runner = InMemoryRunner(agent = agent)
    val unused = runner.sessionService.createSession(SessionKey(runner.appName, "u", "s"))

    // Act
    val events =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

    // Assert
    val finalEvent = events.last()
    assertThat(finalEvent.content?.parts?.single()?.text).isEqualTo("""{"answer":null}""")
    assertThat(finalEvent.actions.stateDelta["result"]).isEqualTo(mapOf("answer" to null))
  }

  @Test
  fun run_nullRequiredField_returnsFeedback() =
    runBlocking<Unit> {
      val tool = SetModelResponseTool(outputSchema)

      val result = tool.run(testToolContext(), mapOf("name" to null, "city" to "NYC"))

      assertThat(result.keys).containsExactly("error")
    }

  @Test
  fun runAsync_setModelResponseWithNullErrorBranch_endsTurnWithResult() = runBlocking {
    // Arrange: the model fills the result branch and sends null for the unused error branch.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "result" to
              Schema(
                type = Type.OBJECT,
                properties = mapOf("answer" to Schema(type = Type.STRING)),
              ),
            "error" to
              Schema(type = Type.OBJECT, properties = mapOf("code" to Schema(type = Type.STRING))),
          ),
      )
    val model =
      DummyModel.createSequential(
        "gemini-2.5-flash",
        listOf(
          modelFunctionCallResponse(
            SetModelResponseTool.NAME,
            mapOf("result" to mapOf("answer" to "42"), "error" to null),
            id = "call_1",
          )
        ),
      )
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool("lookup", declares = true)),
        outputSchema = schema,
        outputKey = "result",
      )
    val runner = InMemoryRunner(agent = agent)
    val unused = runner.sessionService.createSession(SessionKey(runner.appName, "u", "s"))

    // Act
    val events =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

    // Assert
    val finalEvent = events.last()
    assertThat(finalEvent.isFinalResponse).isTrue()
    assertThat(finalEvent.content?.parts?.single()?.text)
      .isEqualTo("""{"result":{"answer":"42"}}""")
    assertThat(finalEvent.actions.stateDelta["result"])
      .isEqualTo(mapOf("result" to mapOf("answer" to "42")))
  }

  @Test
  fun run_wholeNumberDoubleForInteger_recordsItAsLong() = runBlocking {
    // Arrange: Gson-based decoders read the JSON number 1 as 1.0.
    val optionalInt = Schema(anyOf = listOf(Schema(type = Type.INTEGER), Schema(type = Type.NULL)))
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "n" to Schema(type = Type.INTEGER),
            "items" to Schema(type = Type.ARRAY, items = Schema(type = Type.INTEGER)),
            "maybe" to optionalInt,
          ),
      )
    val tool = SetModelResponseTool(schema)

    // Act
    val result =
      tool.run(
        testToolContext(functionCallId = "call_1"),
        mapOf("n" to 1.0, "items" to listOf(2.0), "maybe" to 3.0),
      )

    // Assert
    assertEquals(mapOf("n" to 1L, "items" to listOf(2L), "maybe" to 3L), result)
    assertEquals("""{"n":1,"items":[2],"maybe":3}""", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_wholeNumberDoubleUnderIntegerAdditionalProperties_recordsItAsLong() = runBlocking {
    // Arrange
    val counts = Schema(type = Type.OBJECT, additionalProperties = Schema(type = Type.INTEGER))
    val tool =
      SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("counts" to counts)))

    // Act
    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("counts" to mapOf("a" to 1.0)))

    // Assert
    assertEquals(mapOf("counts" to mapOf("a" to 1L)), result)
    assertEquals("""{"counts":{"a":1}}""", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun run_wholeNumberDoubleInOneOfTheseFieldsSchema_recordsItAsLong() = runBlocking {
    // Arrange: the object's own properties type `a`; its `anyOf` only says which field to send.
    val outcome =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.INTEGER), "b" to Schema(type = Type.STRING)),
        anyOf = listOf(Schema(required = listOf("a")), Schema(required = listOf("b"))),
      )
    val tool =
      SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("outcome" to outcome)))

    // Act
    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("outcome" to mapOf("a" to 1.0)))

    // Assert
    assertEquals(mapOf("outcome" to mapOf("a" to 1L)), result)
  }

  @Test
  fun run_wholeNumberDoubleWithOwnPropertiesAndANullBranch_recordsItAsLong() = runBlocking {
    // Arrange: the one non-NULL branch declares no properties, so the object's own ones apply.
    val outcome =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("a" to Schema(type = Type.INTEGER)),
        anyOf = listOf(Schema(required = listOf("a")), Schema(type = Type.NULL)),
      )
    val tool =
      SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("outcome" to outcome)))

    // Act
    val result =
      tool.run(testToolContext(functionCallId = "call_1"), mapOf("outcome" to mapOf("a" to 1.0)))

    // Assert
    assertEquals(mapOf("outcome" to mapOf("a" to 1L)), result)
  }

  @Test
  fun run_wholeNumberDoubleInIntegerOrStringUnion_recordsItAsLong() = runBlocking {
    // Arrange: no NUMBER branch, so the whole double can only have matched INTEGER.
    val id = Schema(anyOf = listOf(Schema(type = Type.INTEGER), Schema(type = Type.STRING)))
    val tool = SetModelResponseTool(Schema(type = Type.OBJECT, properties = mapOf("id" to id)))

    // Act
    val result = tool.run(testToolContext(functionCallId = "call_1"), mapOf("id" to 7.0))

    // Assert
    assertEquals(mapOf("id" to 7L), result)
    assertEquals("""{"id":7}""", tool.validatedResponseJson("call_1"))
  }

  @Test
  fun runAsync_invalidSetModelResponse_modelGetsFeedbackAndRetries() = runBlocking {
    // Arrange: the first call misses the required field, the second one is valid.
    val schema =
      Schema(
        type = Type.OBJECT,
        properties = mapOf("answer" to Schema(type = Type.STRING)),
        required = listOf("answer"),
      )
    val name = SetModelResponseTool.NAME
    val responses =
      listOf(
        modelFunctionCallResponse(name, mapOf("wrong" to "x"), id = "call_1"),
        modelFunctionCallResponse(name, mapOf("answer" to "42"), id = "call_2"),
      )
    val requests = mutableListOf<LlmRequest>()
    val model =
      DummyModel("gemini-2.5-flash") { request ->
        requests += request
        flowOf(responses[requests.size - 1])
      }
    val agent =
      LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(DummyTool("lookup", declares = true)),
        outputSchema = schema,
        outputKey = "result",
      )
    val runner = InMemoryRunner(agent = agent)
    val unused = runner.sessionService.createSession(SessionKey(runner.appName, "u", "s"))

    // Act
    val events =
      runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

    // Assert
    val feedback =
      requests[1].contents.flatMap { it.parts }.mapNotNull { it.functionResponse }.single()
    assertThat(feedback.name).isEqualTo(SetModelResponseTool.NAME)
    assertThat(feedback.response["error"] as String).startsWith("Validation Error found:")
    // The invalid first call ended neither the turn nor the output.
    assertThat(events.count { it.isFinalResponse }).isEqualTo(1)
    assertThat(events.count { it.actions.stateDelta.containsKey("result") }).isEqualTo(1)
    val finalEvent = events.last()
    assertThat(finalEvent.isFinalResponse).isTrue()
    assertThat(finalEvent.content?.parts?.single()?.text).isEqualTo("""{"answer":"42"}""")
    assertThat(finalEvent.actions.stateDelta["result"]).isEqualTo(mapOf("answer" to "42"))
  }

  @Test
  fun runAsync_untypedSchemaWithProperties_declaresSetModelResponseParametersAsObject() =
    runBlocking {
      // Arrange: the output schema lists fields but no type.
      val untyped = Schema(properties = mapOf("answer" to Schema(type = Type.STRING)))
      val requests = mutableListOf<LlmRequest>()
      val model =
        DummyModel("gemini-2.5-flash") { request ->
          requests += request
          flowOf(
            modelFunctionCallResponse(SetModelResponseTool.NAME, mapOf("answer" to "42"), "call_1")
          )
        }
      val agent =
        LlmAgent(
          name = "agent",
          model = model,
          tools = listOf(DummyTool("lookup", declares = true)),
          outputSchema = untyped,
        )
      val runner = InMemoryRunner(agent = agent)
      val unused = runner.sessionService.createSession(SessionKey(runner.appName, "u", "s"))

      // Act
      val unusedEvents =
        runner.runAsync(userId = "u", sessionId = "s", newMessage = userMessage("hi")).toList()

      // Assert
      val declaration =
        requests
          .first()
          .config
          .tools
          .orEmpty()
          .flatMap { it.functionDeclarations.orEmpty() }
          .single { it.name == SetModelResponseTool.NAME }
      assertEquals(untyped.copy(type = Type.OBJECT), declaration.parameters)
    }
}
