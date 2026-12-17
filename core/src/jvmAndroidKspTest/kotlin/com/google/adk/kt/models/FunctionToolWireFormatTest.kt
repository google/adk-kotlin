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

package com.google.adk.kt.models

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.toGenaiSdk
import com.google.genai.kotlin.types.FunctionResponse as GenAiFunctionResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Verifies the JSON wire format of the `functionResponse` Gemini receives for a [FunctionTool]'s
 * return value, using real `@Tool` functions whose `FunctionTool` subclasses are KSP-generated.
 * Each calls the tool through the runtime's function-call path, converts the response via
 * `toGenaiSdk`, and asserts the payload.
 *
 * The checked payload is the converted `response` map (`Map<String, JsonElement>`) -- exactly what
 * the SDK puts on the wire -- so primitives keep their JSON type and `null` entries survive as JSON
 * `null`, verified without a live model call.
 */
class FunctionToolWireFormatTest {

  @Test
  fun toolReturningInt_emitsJsonNumberInResponseMap() = runTest {
    assertWireResponse(ReturnsIntTool(), expected = """{"result":42}""")
  }

  @Test
  fun toolReturningString_emitsJsonStringInResponseMap() = runTest {
    assertWireResponse(ReturnsStringTool(), expected = """{"result":"hello"}""")
  }

  @Test
  fun toolReturningBoolean_emitsJsonBooleanInResponseMap() = runTest {
    assertWireResponse(ReturnsBooleanTool(), expected = """{"result":true}""")
  }

  @Test
  fun toolReturningDouble_emitsJsonNumberInResponseMap() = runTest {
    assertWireResponse(ReturnsDoubleTool(), expected = """{"result":3.14}""")
  }

  @Test
  fun toolReturningListOfInts_emitsJsonArrayOfNumbersInResponseMap() = runTest {
    assertWireResponse(ReturnsListOfIntsTool(), expected = """{"result":[1,2,3]}""")
  }

  @Test
  fun toolReturningMapOfStringToInt_emitsNestedJsonObjectOfNumbers() = runTest {
    assertWireResponse(
      ReturnsScoreboardTool(),
      expected = """{"result":{"alice":100,"bob":87,"carol":42}}""",
    )
  }

  @Test
  fun toolReturningDataClass_emitsJsonObjectInResponseMap() = runTest {
    // The processor decomposes a data-class return field-by-field into a JSON object.
    assertWireResponse(
      ReturnsPlayerTool(),
      expected = """{"result":{"name":"alice","score":100}}""",
    )
  }

  @Test
  fun toolReturningNestedDataClass_emitsRecursivelyDecomposedJsonObject() = runTest {
    // A data class with a nested data class, a list, and a map is decomposed recursively.
    assertWireResponse(
      ReturnsProfileTool(),
      expected =
        """
        {
          "result": {
            "name": "alice",
            "address": {"city": "NYC", "zip": "10001"},
            "tags": ["a", "b"],
            "scores": {"x": 1, "y": 2}
          }
        }
        """
          .trimIndent(),
    )
  }

  @Test
  fun toolReturningUnit_emitsNullResult() = runTest {
    // The generated tool returns the `Unit` singleton; the runtime answers a regular tool's `Unit`
    // with a `null` result, as Python does for a tool returning `None`.
    assertWireResponse(ReturnsUnitTool(), expected = """{"result":null}""")
  }

  @Test
  fun toolCalledWithMissingRequiredArg_emitsErrorMap() = runTest {
    // The generated tool validates required parameters; when the LLM omits `name` it returns an
    // `error` payload directly (no `result` wrapper).
    assertWireResponse(
      RequiresNameTool(),
      args = emptyMap(),
      expected =
        errorResponse(
          "Invoking `requiresName()` failed as the following mandatory input parameters are not " +
            "present:\nname\nYou could retry calling this tool, but it is IMPORTANT for you to " +
            "provide all the mandatory parameters."
        ),
    )
  }

  @Test
  fun toolCalledWithSeveralRequiredArgsMissing_namesEachInOneError() = runBlocking {
    assertWireResponse(
      RequiresNameAndAgeTool(),
      args = emptyMap(),
      expected =
        errorResponse(
          "Invoking `requiresNameAndAge()` failed as the following mandatory input parameters " +
            "are not present:\nname\nage\nYou could retry calling this tool, but it is " +
            "IMPORTANT for you to provide all the mandatory parameters."
        ),
    )
  }

  @Test
  fun toolCalledWithWrongTypeForRequiredArg_namesItInValidationError() = runBlocking {
    assertWireResponse(
      RequiresNameAndAgeTool(),
      args = mapOf("name" to "Bob", "age" to "ten"),
      expected =
        errorResponse(
          "Invoking `requiresNameAndAge()` failed due to argument validation errors:\n" +
            "Parameter 'age': expected type 'Int'\nYou could retry calling this tool with " +
            "corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithExplicitNullForRequiredArg_namesItInValidationError() = runBlocking {
    assertWireResponse(
      RequiresNameAndAgeTool(),
      args = mapOf("name" to "Bob", "age" to null),
      expected =
        errorResponse(
          "Invoking `requiresNameAndAge()` failed due to argument validation errors:\n" +
            "Parameter 'age': expected type 'Int'\nYou could retry calling this tool with " +
            "corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithBadFieldInMapValue_namesTheKeyInValidationError() = runBlocking {
    assertWireResponse(
      RequiresAddressesTool(),
      args = mapOf("addresses" to mapOf("home" to mapOf("city" to "NYC"))),
      expected =
        errorResponse(
          "Invoking `requiresAddresses()` failed due to argument validation errors:\n" +
            "Parameter 'addresses[\"home\"].zip': expected type 'String'\nYou could retry " +
            "calling this tool with corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithNonObjectMapValue_namesTheKey() = runBlocking {
    assertWireResponse(
      RequiresNotesTool(),
      args = mapOf("notes" to mapOf("todo" to "buy milk")),
      expected = errorResponse("Missing or invalid value in map notes for key todo"),
    )
  }

  @Test
  fun toolCalledWithWrongTypeForDataClassArg_namesItInValidationError() = runBlocking {
    assertWireResponse(
      RequiresProfileTool(),
      args = mapOf("profile" to "alice"),
      expected =
        errorResponse(
          "Invoking `requiresProfile()` failed due to argument validation errors:\n" +
            "Parameter 'profile': expected type 'Profile'\nYou could retry calling this tool " +
            "with corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithNestedRequiredFieldMissing_namesItInValidationError() = runBlocking {
    assertWireResponse(
      RequiresProfileTool(),
      args =
        mapOf(
          "profile" to
            mapOf("name" to "alice", "tags" to listOf<String>(), "scores" to mapOf<String, Int>())
        ),
      expected =
        errorResponse(
          "Invoking `requiresProfile()` failed due to argument validation errors:\n" +
            "Parameter 'profile.address': expected type 'Address'\nYou could retry calling this " +
            "tool with corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithNestedFieldOfWrongType_namesItInValidationError() = runBlocking {
    assertWireResponse(
      RequiresProfileTool(),
      args =
        mapOf(
          "profile" to
            mapOf(
              "name" to 123,
              "address" to mapOf("city" to "NYC", "zip" to "10001"),
              "tags" to listOf<String>(),
              "scores" to mapOf<String, Int>(),
            )
        ),
      expected =
        errorResponse(
          "Invoking `requiresProfile()` failed due to argument validation errors:\n" +
            "Parameter 'profile.name': expected type 'String'\nYou could retry calling this tool " +
            "with corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithSeveralNestedFieldsMissing_namesTheFirstInValidationError() = runBlocking {
    assertWireResponse(
      RequiresProfileTool(),
      args = mapOf("profile" to mapOf("tags" to listOf<String>())),
      expected =
        errorResponse(
          "Invoking `requiresProfile()` failed due to argument validation errors:\n" +
            "Parameter 'profile.name': expected type 'String'\nYou could retry calling this tool " +
            "with corrected argument types."
        ),
    )
  }

  @Test
  fun toolCalledWithRequiredArg_emitsResultInResponseMap() = runTest {
    // Supplying the required `name` exercises the tool body and yields a normal `result` payload.
    assertWireResponse(
      RequiresNameTool(),
      args = mapOf("name" to "world"),
      expected = """{"result":"hello, world"}""",
    )
  }

  @Test
  fun toolReturningMapStringAny_mixedValueTypes_emitsJsonObjectPreservingNativeTypes() = runTest {
    assertWireResponse(
      ReturnsStockPriceTool(),
      expected = """{"result":{"symbol":"GOOG","price":123.45,"volume":1000}}""",
    )
  }

  @Test
  fun toolReturningListAny_mixedElementTypes_emitsJsonArrayPreservingNativeTypes() = runTest {
    assertWireResponse(ReturnsStockHistoryTool(), expected = """{"result":["GOOG",123.45,1000]}""")
  }

  @Test
  fun toolReturningDeeplyNestedMapStringAny_mapListMap_emitsNestedJson() = runTest {
    assertWireResponse(
      ReturnsNestedDataTool(),
      expected =
        """
        {
          "result": {
            "outer": {
              "middle": [
                {"leaf": 1, "label": "first"},
                {"leaf": 2, "label": "second"}
              ],
              "scalar": "value"
            }
          }
        }
        """
          .trimIndent(),
    )
  }

  @Test
  fun toolReturningNestedMapWithNulls_emitsRecursivelyFlattenedJsonWithNullsPreserved() = runTest {
    // A `null` entry (here: `label`) reaches the wire as JSON `null`, so Gemini can tell it apart
    // from a field the tool omitted entirely.
    assertWireResponse(
      ReturnsKitchenSinkTool(),
      expected =
        """
        {
          "result": {
            "name": "the answer",
            "value": 42,
            "ratio": 0.5,
            "active": true,
            "label": null,
            "status": "READY",
            "tags": ["alpha", "beta"],
            "items": [
              {"id": 1, "label": "first"},
              {"id": 2, "label": "second"}
            ],
            "scores": {"alice": 100, "bob": 87}
          }
        }
        """
          .trimIndent(),
    )
  }

  @Test
  fun toolReturningAPart_sendsItAsMediaWithAnEmptyResponse(): Unit = runBlocking {
    val functionResponse = wireFunctionResponse(RenderChartTool())

    assertEquals(JsonObject(emptyMap()), JsonObject(functionResponse.response ?: emptyMap()))
    assertEquals(listOf("image/png"), functionResponse.parts?.map { it.inlineData?.mimeType })
  }

  @Test
  fun toolReturningAMapWithAListOfParts_sendsThePartsAsMedia(): Unit = runBlocking {
    val functionResponse = wireFunctionResponse(RenderChartsTool())

    assertEquals(
      Json.parseToJsonElement("""{"result":{"summary":"two charts"}}"""),
      JsonObject(functionResponse.response ?: emptyMap()),
    )
    assertEquals(
      listOf("image/png", "image/jpeg"),
      functionResponse.parts?.map { it.inlineData?.mimeType },
    )
  }

  // -- Helpers -----------------------------------------------------------------------------------

  /**
   * Asserts that [tool]'s wire response to [args] has its name, id and the [expected] response map.
   */
  private suspend fun assertWireResponse(
    tool: FunctionTool,
    args: Map<String, Any?> = emptyMap(),
    expected: String,
  ) {
    val functionResponse = wireFunctionResponse(tool, args)
    assertEquals(tool.name, functionResponse.name)
    assertEquals("${tool.name}-call", functionResponse.id)
    assertEquals(
      Json.parseToJsonElement(expected),
      JsonObject(functionResponse.response ?: emptyMap()),
    )
  }

  /**
   * Calls [tool] with [args] through the runtime's function-call path and returns the function
   * response converted through the real ADK -> GenAI SDK converter.
   */
  private suspend fun wireFunctionResponse(
    tool: FunctionTool,
    args: Map<String, Any?> = emptyMap(),
  ): GenAiFunctionResponse {
    val event =
      checkNotNull(
        dummyInvocationContext()
          .executeSingleFunctionCall(
            FunctionCall(name = tool.name, args = args, id = "${tool.name}-call"),
            mapOf(tool.name to tool),
          )
      )
    return checkNotNull(event.content).toGenaiSdk().parts!!.single().functionResponse!!
  }

  /** The JSON of a response that carries only [message] as its error. */
  private fun errorResponse(message: String): String =
    buildJsonObject { put("error", message) }.toString()

  private fun dummyInvocationContext(): InvocationContext =
    InvocationContext(
      session = Session(key = SessionKey("app", "user", "session")),
      runConfig = null,
      agent = NoOpAgent(),
    )

  private class NoOpAgent : BaseAgent(name = "wire-format-test-agent") {
    override fun runAsyncImpl(context: InvocationContext): Flow<Event> = flow {}
  }
}
