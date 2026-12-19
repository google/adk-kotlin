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

package com.google.adk.kt.examples

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class ExampleTextTest {

  @Test
  fun convertExamplesToText_contentWithoutParts_rendersEmptyUserAndModelSections() {
    val sample = Example(input = Content(role = "user"), output = listOf(Content(role = "model")))

    val text = convertExamplesToText(listOf(sample), model = null)

    assertThat(text).isEqualTo(INTRO + example(1, "[user]\n[model]\n") + END)
  }

  @Test
  fun convertExamplesToText_textOnly_rendersTheSameForEveryModel() {
    val rendered = renderForModels(listOf(BASIC_EXAMPLE))

    assertThat(rendered)
      .containsExactlyEntriesIn(sameForModels(withBasicInput("[model]\ntest_output\n")))
  }

  @Test
  fun convertExamplesToText_multiPartText_rendersEachTextOnItsOwnLine() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            Content(
              role = "model",
              parts =
                listOf(
                  Part(text = "test_output_1"),
                  Part(text = "test_output_2"),
                  Part(text = "test_output_3"),
                ),
            )
          )
      )

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        sameForModels(withBasicInput("[model]\ntest_output_1\ntest_output_2\ntest_output_3\n"))
      )
  }

  @Test
  fun convertExamplesToText_alternatingRoles_writeARoleLineForEachChange() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            Content.fromText("model", "test_output_1"),
            Content.fromText("user", "test_output_2"),
            Content.fromText("model", "test_output_3"),
          )
      )

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        sameForModels(
          withBasicInput("[model]\ntest_output_1\n[user]\ntest_output_2\n[model]\ntest_output_3\n")
        )
      )
  }

  @Test
  fun convertExamplesToText_repeatedRoles_shareOneRoleLine() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            Content.fromText("model", "test_output_1"),
            Content.fromText("model", "test_output_2"),
            Content.fromText("user", "test_output_3"),
            Content.fromText("user", "test_output_4"),
          )
      )

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        sameForModels(
          withBasicInput(
            "[model]\ntest_output_1\ntest_output_2\n[user]\ntest_output_3\ntest_output_4\n"
          )
        )
      )
  }

  @Test
  fun convertExamplesToText_noExamples_rendersOnlyTheIntroAndTheEnd() {
    val rendered = renderForModels(emptyList())

    assertThat(rendered).containsExactlyEntriesIn(sameForModels(INTRO + END))
  }

  @Test
  fun convertExamplesToText_functionCall_usesPlainFenceForGeminiAndToolCodeOtherwise() {
    val sample = BASIC_EXAMPLE.copy(output = listOf(modelContent(Part(functionCall = TEST_CALL))))

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        byFence(
          gemini = withBasicInput("[model]\n```\n$CALL_TEXT\n```\n"),
          other = withBasicInput("[model]\n```tool_code\n$CALL_TEXT\n```\n"),
        )
      )
  }

  @Test
  fun convertExamplesToText_functionResponse_usesPlainFenceForGeminiAndToolOutputsOtherwise() {
    val sample =
      BASIC_EXAMPLE.copy(output = listOf(modelContent(Part(functionResponse = TEST_RESPONSE))))

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        byFence(
          gemini = withBasicInput("[model]\n```\n$RESPONSE_JSON\n```\n"),
          other = withBasicInput("[model]\n```tool_outputs\n$RESPONSE_JSON\n```\n"),
        )
      )
  }

  @Test
  fun convertExamplesToText_functionCallAndResponse_renderInOrder() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            modelContent(Part(functionCall = TEST_CALL), Part(functionResponse = TEST_RESPONSE))
          )
      )

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        byFence(
          gemini = withBasicInput("[model]\n```\n$CALL_TEXT\n```\n```\n$RESPONSE_JSON\n```\n"),
          other =
            withBasicInput(
              "[model]\n```tool_code\n$CALL_TEXT\n```\n```tool_outputs\n$RESPONSE_JSON\n```\n"
            ),
        )
      )
  }

  @Test
  fun convertExamplesToText_textFunctionCallAndResponse_renderInOrder() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            modelContent(
              Part(text = "test_output"),
              Part(functionCall = TEST_CALL),
              Part(functionResponse = TEST_RESPONSE),
            )
          )
      )

    val rendered = renderForModels(listOf(sample))

    assertThat(rendered)
      .containsExactlyEntriesIn(
        byFence(
          gemini =
            withBasicInput(
              "[model]\ntest_output\n```\n$CALL_TEXT\n```\n```\n$RESPONSE_JSON\n```\n"
            ),
          other =
            withBasicInput(
              "[model]\ntest_output\n```tool_code\n$CALL_TEXT\n```\n" +
                "```tool_outputs\n$RESPONSE_JSON\n```\n"
            ),
        )
      )
  }

  @Test
  fun convertExamplesToText_part_rendersOnlyItsFirstMatchingKind() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            modelContent(
              Part(text = "ignored", functionCall = TEST_CALL, functionResponse = TEST_RESPONSE),
              Part(text = "ignored", functionResponse = TEST_RESPONSE),
            )
          )
      )

    val text = convertExamplesToText(listOf(sample), GEMINI)

    assertThat(text)
      .isEqualTo(withBasicInput("[model]\n```\n$CALL_TEXT\n```\n```\n$RESPONSE_JSON\n```\n"))
  }

  @Test
  fun convertExamplesToText_input_skipsEmptyAndNonTextParts() {
    val sample =
      Example(
        input =
          Content(
            role = "user",
            parts = listOf(Part(text = "q1"), IMAGE, Part(text = ""), Part(text = "q2")),
          ),
        output = listOf(Content.fromText("model", "a")),
      )

    val text = convertExamplesToText(listOf(sample), GEMINI)

    assertThat(text).isEqualTo(INTRO + example(1, "[user]\nq1\nq2\n[model]\na\n") + END)
  }

  @Test
  fun convertExamplesToText_input_withPartsButNoText_rendersAnEmptyLine() {
    val sample =
      Example(
        input = Content(role = "user", parts = listOf(IMAGE)),
        output = listOf(Content.fromText("model", "a")),
      )

    val text = convertExamplesToText(listOf(sample), GEMINI)

    assertThat(text).isEqualTo(INTRO + example(1, "[user]\n\n[model]\na\n") + END)
  }

  @Test
  fun convertExamplesToText_output_skipsEmptyAndNonTextParts() {
    val sample =
      BASIC_EXAMPLE.copy(
        output = listOf(modelContent(Part(text = "a"), IMAGE, Part(text = ""), Part(text = "b")))
      )

    val text = convertExamplesToText(listOf(sample), GEMINI)

    assertThat(text).isEqualTo(withBasicInput("[model]\na\nb\n"))
  }

  @Test
  fun convertExamplesToText_output_anyRoleButModel_writesTheUserRoleLine() {
    val sample =
      BASIC_EXAMPLE.copy(
        output =
          listOf(
            Content.fromText("model", "a"),
            Content.fromText("user", "b"),
            Content(parts = listOf(Part(text = "c"))),
            Content.fromText("tool", "d"),
            Content.fromText("model", "e"),
          )
      )

    val text = convertExamplesToText(listOf(sample), GEMINI)

    assertThat(text).isEqualTo(withBasicInput("[model]\na\n[user]\nb\nc\nd\n[model]\ne\n"))
  }

  @Test
  fun convertExamplesToText_firstOutputRoleLine_isWrittenEvenWhenItIsUser() {
    val sample = BASIC_EXAMPLE.copy(output = listOf(Content.fromText("user", "c")))

    val text = convertExamplesToText(listOf(sample), GEMINI)

    assertThat(text).isEqualTo(withBasicInput("[user]\nc\n"))
  }

  @Test
  fun convertExamplesToText_severalExamples_areNumberedAndEachStartsItsRoleLinesAgain() {
    val first = Example(Content.fromText("user", "q1"), listOf(Content.fromText("model", "a1")))
    val second = Example(Content.fromText("user", "q2"), listOf(Content.fromText("model", "a2")))

    val text = convertExamplesToText(listOf(first, second), GEMINI)

    assertThat(text)
      .isEqualTo(
        "<EXAMPLES>\nBegin few-shot\nThe following are examples of user queries and model " +
          "responses using the available tools.\n\nEXAMPLE 1:\nBegin example\n[user]\nq1\n" +
          "[model]\na1\nEnd example\n\nEXAMPLE 2:\nBegin example\n[user]\nq2\n[model]\na2\n" +
          "End example\n\nEnd few-shot\n<EXAMPLES>"
      )
  }

  @Test
  fun convertExamplesToText_functionCall_stringArguments_areQuotedLikePythonRepr() {
    val call =
      FunctionCall(
        name = "f",
        args =
          mapOf(
            "plain" to "Paris",
            "apostrophe" to "O'Brien",
            "quote" to "say \"hi\"",
            "both" to "it's \"x\"",
            "lines" to "line one\nline two",
            "tab" to "a\tb\rc",
            "backslash" to "back\\slash",
            "control" to "\u0001\u007f",
            "unicode" to "Kraków",
          ),
      )

    val text = renderFenced(Part(functionCall = call))

    assertThat(text)
      .isEqualTo(
        """f(plain='Paris', apostrophe="O'Brien", quote='say "hi"', both='it\'s "x"', """ +
          """lines='line one\nline two', tab='a\tb\rc', backslash='back\\slash', """ +
          """control='\x01\x7f', unicode='Kraków')"""
      )
  }

  @Test
  fun convertExamplesToText_functionCall_otherArguments_renderAsJson() {
    val call =
      FunctionCall(
        name = "f",
        args =
          mapOf(
            "b" to true,
            "n" to null,
            "i" to 7,
            "x" to 1.5,
            "e" to 1e7,
            "d" to mapOf("k" to "v", 1 to "int key"),
            "l" to listOf(1, "a", null, false),
            "s" to setOf("x"),
            "a" to arrayOf<Any>(2, "b"),
            "p" to intArrayOf(1, 2),
            "o" to Opaque,
          ),
      )

    val text = renderFenced(Part(functionCall = call))

    assertThat(text)
      .isEqualTo(
        """f(b=true, n=null, i=7, x=1.5, e=1.0E7, d={"k": "v", "1": "int key"}, """ +
          """l=[1, "a", null, false], s=["x"], a=[2, "b"], p=[1, 2], o="opaque value")"""
      )
  }

  @Test
  fun convertExamplesToText_functionCall_withoutArguments_rendersEmptyParentheses() {
    val text = renderFenced(Part(functionCall = FunctionCall(name = "f")))

    assertThat(text).isEqualTo("f()")
  }

  @Test
  fun convertExamplesToText_functionResponse_rendersSetFieldsInPydanticOrder() {
    val response =
      FunctionResponse(
        name = "test_function",
        response = mapOf("test_string_argument" to "test_value", "test_int_argument" to 1),
        id = "call_1",
        scheduling = FunctionResponseScheduling.SILENT,
        parts =
          listOf(
            FunctionResponsePart(
              inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1))
            )
          ),
      )

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo(
        """{"scheduling": "SILENT", "parts": [{"inlineData": {"mimeType": "image/png", """ +
          """"data": "AQ=="}}], "id": "call_1", "name": "test_function", "response": """ +
          """{"test_string_argument": "test_value", "test_int_argument": 1}}"""
      )
  }

  @Test
  fun convertExamplesToText_functionResponse_escapesLikePythonJsonAndKeepsNonAsciiText() {
    val response =
      FunctionResponse(
        name = "f",
        response = mapOf("city" to "北京", "quote" to "a\"b\\c\nd\u0001\u2028"),
      )

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo(
        """{"name": "f", "response": {"city": "北京", "quote": "a\"b\\c\nd\u0001""" + "\u2028\"}}"
      )
  }

  @Test
  fun convertExamplesToText_functionResponse_nestedValues_renderAsOneLineJson() {
    val response =
      FunctionResponse(
        name = "f",
        response =
          mapOf(
            "nested" to Content(parts = listOf(Part(text = "nested_value"))),
            "part" to Part(text = "nested_value"),
            "call" to FunctionCall(name = "lookup", args = mapOf("q" to "x")),
            "map" to
              mapOf(
                1 to "one",
                listOf(1, 2) to "pair",
                "none" to null,
                "empty" to emptyMap<String, Any>(),
              ),
            "list" to listOf(1, 2.5, null, true, "x", Opaque),
            "opaque" to Opaque,
            "bytes" to byteArrayOf(1),
          ),
      )

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo(
        """{"name": "f", "response": {"nested": {"parts": [{"text": "nested_value"}]}, """ +
          """"part": {"text": "nested_value"}, "call": {"name": "lookup", "args": {"q": "x"}}, """ +
          """"map": {"1": "one", "[1, 2]": "pair", "none": null, "empty": {}}, """ +
          """"list": [1, 2.5, null, true, "x", "opaque value"], """ +
          """"opaque": "opaque value", "bytes": "AQ=="}}"""
      )
  }

  @Test
  fun convertExamplesToText_functionResponse_nestedValueWithNoJsonForm_isWrittenAsKotlinPrintsIt() {
    val call = FunctionCall(name = "lookup", args = mapOf("o" to Opaque))
    val any = Any()
    val response =
      FunctionResponse(
        name = "f",
        response = mapOf("part" to Part(functionCall = call), "any" to any),
      )

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo(
        """{"name": "f", "response": {"part": "${Part(functionCall = call)}", "any": "$any"}}"""
      )
  }

  @Test
  fun convertExamplesToText_functionResponse_contentWithNoJsonForm_isWrittenAsKotlinPrintsIt() {
    val content =
      Content(
        role = "model",
        parts =
          listOf(Part(functionCall = FunctionCall(name = "lookup", args = mapOf("o" to Opaque)))),
      )
    val response = FunctionResponse(name = "f", response = mapOf("content" to content))

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo("""{"name": "f", "response": {"content": ${JsonPrimitive(content.toString())}}}""")
  }

  @OptIn(ExperimentalAuthApi::class)
  @Test
  fun convertExamplesToText_functionResponse_credentials_areRedacted() {
    val response =
      FunctionResponse(
        name = "f",
        response =
          mapOf("token" to Secret("s3cr3t"), "credential" to AuthCredential.ApiKey.of("sk-123")),
      )

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo(
        """{"name": "f", "response": {"token": "<redacted>", "credential": {"authType": "apiKey"}}}"""
      )
  }

  @Test
  fun convertExamplesToText_functionResponse_floats_renderAsKotlinJson() {
    val response =
      FunctionResponse(
        name = "f",
        response =
          mapOf(
            "big" to 1e16,
            "small" to 1e-5,
            "whole" to 2.0,
            "float" to 0.1f,
            "nan" to Double.NaN,
            "inf" to Double.NEGATIVE_INFINITY,
          ),
      )

    val text = renderFenced(Part(functionResponse = response))

    assertThat(text)
      .isEqualTo(
        """{"name": "f", "response": {"big": 1.0E16, "small": 1.0E-5, "whole": 2.0, """ +
          """"float": 0.1, "nan": NaN, "inf": -Infinity}}"""
      )
  }

  private fun renderForModels(examples: List<Example>): Map<String?, String> =
    MODELS.associateWith {
      convertExamplesToText(examples, it)
    }

  /** Renders [part] alone, as the line between the opening and closing fences. */
  private fun renderFenced(part: Part): String =
    convertExamplesToText(listOf(BASIC_EXAMPLE.copy(output = listOf(modelContent(part)))), GEMINI)
      .substringAfter("[model]\n```\n")
      .substringBefore("\n```\n")

  private object Opaque {
    override fun toString() = "opaque value"
  }

  companion object {
    private const val INTRO =
      "<EXAMPLES>\nBegin few-shot\nThe following are examples of user queries and model " +
        "responses using the available tools.\n\n"
    private const val END = "End few-shot\n<EXAMPLES>"
    private const val GEMINI = "gemini-2.5-flash"
    private const val CALL_TEXT =
      "test_function(test_string_argument='test_value', test_int_argument=1)"
    private const val RESPONSE_JSON =
      """{"name": "test_function", "response": {"test_string_argument": "test_value", """ +
        """"test_int_argument": 1}}"""

    private val MODELS =
      listOf(
        "gemini-2.5-flash",
        "gemini-3.5-flash",
        "google.gemini-2.5-flash",
        "llama3_vertex_agent",
        null,
      )

    private val BASIC_EXAMPLE =
      Example(
        input = Content.fromText("user", "test_input"),
        output = listOf(Content.fromText("model", "test_output")),
      )

    private val TEST_CALL =
      FunctionCall(
        name = "test_function",
        args = mapOf("test_string_argument" to "test_value", "test_int_argument" to 1),
      )

    private val TEST_RESPONSE =
      FunctionResponse(
        name = "test_function",
        response = mapOf("test_string_argument" to "test_value", "test_int_argument" to 1),
      )

    private val IMAGE = Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))

    private fun example(number: Int, body: String) =
      "EXAMPLE $number:\nBegin example\n${body}End example\n\n"

    private fun withBasicInput(output: String) =
      INTRO + example(1, "[user]\ntest_input\n$output") + END

    private fun modelContent(vararg parts: Part) = Content(role = "model", parts = parts.toList())

    private fun sameForModels(expected: String): Map<String?, String> = MODELS.associateWith {
      expected
    }

    /** Expected text per model: [gemini] for Gemini models and for no model, [other] otherwise. */
    private fun byFence(gemini: String, other: String): Map<String?, String> =
      mapOf(
        "gemini-2.5-flash" to gemini,
        "gemini-3.5-flash" to gemini,
        "google.gemini-2.5-flash" to gemini,
        "llama3_vertex_agent" to other,
        null to gemini,
      )
  }
}
