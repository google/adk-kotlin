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
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.SanitizedText
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Language
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.UsageMetadata
import com.google.cloud.storage.StorageException
import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.time.LocalDate
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class ParserTest {

  private val parser = Parser(maxLength = 1000)

  private fun parse(
    vararg parts: Part,
    maxLength: Int = 1000,
    connectionId: String? = null,
    gcsPathPrefix: String? = null,
    traceId: String = "",
    spanId: String = "",
    uid: String = "uid1",
    offloader: ContentOffloader? = null,
  ): Parser.ParsedContent = runBlocking {
    Parser(
        maxLength,
        connectionId,
        gcsPathPrefix,
        dateProvider = { FIXED_DATE },
        uidProvider = { uid },
      )
      .parse(Content(role = "user", parts = parts.toList()), traceId, spanId, offloader)
  }

  /** Returns the object name that an image part is uploaded to. */
  private fun uploadedImagePath(
    gcsPathPrefix: String? = null,
    traceId: String = "tr-1",
    spanId: String = "sp-2",
    uid: String = "uid1",
  ): String {
    val offloader = RecordingOffloader()
    val unused =
      parse(
        Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
        gcsPathPrefix = gcsPathPrefix,
        traceId = traceId,
        spanId = spanId,
        uid = uid,
        offloader = offloader,
      )
    return offloader.uploads.single().path
  }

  private fun fileUriPart(uri: String): JsonNode =
    parse(Part(fileData = FileData(fileUri = uri, mimeType = "application/pdf"))).parts.single()

  private fun partAttributes(part: JsonNode): JsonNode =
    JsonFormatter.mapper.readTree(part.get("part_attributes").asText())

  private fun jsonOf(text: String): JsonNode = JsonFormatter.mapper.readTree(text)

  /** Returns the query that a file URI with [query] is logged with. */
  private fun loggedQuery(query: String): String =
    fileUriPart("https://example.com/f?$query").get("uri").asText().substringAfter('?')

  /** Returns the records the parser logs while [block] runs. */
  private fun logRecordsDuring(block: () -> Unit): List<LogRecord> {
    val records = mutableListOf<LogRecord>()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord?) {
          record?.let { records += it }
        }

        override fun flush() {}

        override fun close() {}
      }
    val julLogger = Logger.getLogger(Parser::class.java.name)
    julLogger.addHandler(handler)
    try {
      block()
    } finally {
      julLogger.removeHandler(handler)
    }
    return records
  }

  @Test
  fun fileUri_signedUrl_redactsTheCredentialQueryValues() {
    val parsed =
      parse(
        Part(
          fileData =
            FileData(
              fileUri =
                "https://storage.googleapis.com/bucket/report.pdf" +
                  "?X-Goog-Algorithm=GOOG4-RSA-SHA256" +
                  "&X-Goog-Credential=sa%40project.iam.gserviceaccount.com%2F20260101" +
                  "&X-Goog-Expires=900&X-Goog-Signature=0a1b2c3d",
              mimeType = "application/pdf",
            )
        )
      )

    val part = parsed.parts.single()
    assertEquals(
      "https://storage.googleapis.com/bucket/report.pdf?X-Goog-Algorithm=GOOG4-RSA-SHA256" +
        "&X-Goog-Credential=%5BREDACTED%5D&X-Goog-Expires=900&X-Goog-Signature=%5BREDACTED%5D",
      part.get("uri").asText(),
    )
    assertEquals("EXTERNAL_URI", part.get("storage_mode").asText())
    assertTrue(parsed.isTruncated)
  }

  @Test
  fun fileUri_withoutCredentials_isKeptAndNotFlagged() {
    val parsed =
      parse(Part(fileData = FileData(fileUri = "gs://bucket/image.png", mimeType = "image/png")))

    val part = parsed.parts.single()
    assertEquals("gs://bucket/image.png", part.get("uri").asText())
    assertEquals("image/png", part.get("mime_type").asText())
    assertEquals("EXTERNAL_URI", part.get("storage_mode").asText())
    assertTrue(part.get("object_ref").isNull)
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun fileUri_withUserinfo_isReplacedWhole() {
    assertEquals(
      "[REDACTED_SENSITIVE_URI]",
      fileUriPart("https://user:pass@example.com/file.pdf").get("uri").asText(),
    )
  }

  @Test
  fun fileUri_sensitivePathSegment_redactsItAndTheSegmentAfterIt() {
    assertEquals(
      "https://example.com/v1/%5BREDACTED%5D/%5BREDACTED%5D/file.pdf",
      fileUriPart("https://example.com/v1/token/abc123/file.pdf").get("uri").asText(),
    )
  }

  @Test
  fun fileUri_encodedCredentialInAPathSegment_replacesTheSegment() {
    assertEquals(
      "https://example.com/cb/%5BREDACTED_SENSITIVE_TEXT%5D/file.pdf",
      fileUriPart("https://example.com/cb/access_token%3Dya29.X/file.pdf").get("uri").asText(),
    )
  }

  @Test
  fun fileUri_doubleEncodedSensitivePathSegment_redactsItAndTheSegmentAfterIt() {
    assertEquals(
      "https://example.com/v1/%5BREDACTED%5D/%5BREDACTED%5D/file.pdf",
      fileUriPart("https://example.com/v1/access%255Ftoken/abc123/file.pdf").get("uri").asText(),
    )
  }

  @Test
  fun fileUri_fragmentCredentials_areRedacted() {
    assertEquals(
      "https://example.com/callback#access_token=[REDACTED]&state=xyz",
      fileUriPart("https://example.com/callback#access_token=ya29.abc&state=xyz")
        .get("uri")
        .asText(),
    )
  }

  @Test
  fun fileUri_jsonInAComponent_isRedactedByKey() {
    val json = """{"token": {"access_token": "ya29.X"}}"""
    val encodedJson = "%7B%22token%22%3A+%7B%22access_token%22%3A+%22ya29.X%22%7D%7D"
    val redactedJson = "%7B%22token%22%3A%22%5BREDACTED%5D%22%7D"

    assertEquals(
      """https://example.com/$redactedJson/cb?state=$redactedJson#{"token":"[REDACTED]"}""",
      fileUriPart("https://example.com/$json/cb?state=$encodedJson#$json").get("uri").asText(),
    )
  }

  @Test
  fun fileUri_semicolonsInQuery_doNotSplitSensitiveValuesAndStillScrubEmbeddedKeys() {
    val cleanUri = "https://example.com/search?q=foo;bar"
    val cleanParsed = parse(Part(fileData = FileData(fileUri = cleanUri, mimeType = "text/plain")))
    assertEquals(cleanUri, cleanParsed.parts.single().get("uri").asText())
    assertFalse(cleanParsed.isTruncated)

    assertEquals("token=%5BREDACTED%5D", loggedQuery("token=abc;def"))
    assertEquals("token=%5BREDACTED%5D", loggedQuery("token=secret;api_key=other"))
    assertEquals("q=api_key%3D%22%5BREDACTED%5D%22", loggedQuery("q=api_key%3D%22abc;def%22"))
    assertEquals(
      "foo=1%3Btoken%3D%5BREDACTED%5D&bar=2%3BX-Goog-Signature%3D%5BREDACTED%5D",
      loggedQuery("foo=1;token=secret&bar=2;X-Goog-Signature=abc"),
    )
    assertEquals("foo=1%3BBearer%20%5BREDACTED%5D", loggedQuery("foo=1;Bearer%20secret"))
    assertEquals("a=1&&b=2%3B%3Btoken%3D%5BREDACTED%5D%3B", loggedQuery("a=1&&b=2;;token=secret;"))
  }

  @Test
  fun fileUri_plusInAQueryWithoutCredentials_isKeptAndNotFlagged() {
    val uri = "https://example.com/search?q=c++&expr=1+2"

    val parsed = parse(Part(fileData = FileData(fileUri = uri, mimeType = "text/html")))

    assertEquals(uri, parsed.parts.single().get("uri").asText())
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun fileUri_redactedQueryValue_isEncodedAgainAsRfc3986() {
    assertEquals(
      "q=a%20b%2Ac~d%20Bearer%20%5BREDACTED%5D",
      loggedQuery("q=a%20b*c~d%20Bearer%20fake-token"),
    )
  }

  @Test
  fun fileUri_escapedOrPaddedSensitiveQueryKey_isRedacted() {
    for (key in
      listOf(
        "access%255Ftoken",
        "%20token",
        "+token",
        "token%20",
        "token+",
        "%C2%A0token",
        "%EF%BB%BFtoken",
        "token%EF%BB%BF",
      )) {
      assertEquals("$key=%5BREDACTED%5D&page=2", loggedQuery("$key=secret&page=2"), key)
    }
    assertEquals(
      "%20temp%3ABearer%20%5BREDACTED%5D=%5BREDACTED%5D",
      loggedQuery("%20temp:Bearer%20secret=1"),
    )
    assertEquals(
      "%20temp%3ABearer%20%5BREDACTED%5D=%5BREDACTED%5D",
      loggedQuery("+temp:Bearer+secret=1"),
    )
    // Inline credentials inside non-sensitive query keys are still redacted.
    assertEquals("Bearer%20%5BREDACTED%5D=1", loggedQuery("Bearer%20secret=1"))
    // Non-sensitive compound keys keep their values unchanged.
    for (query in
      listOf("page.token=1", "q.sig=1", "foo+token=1", "foo-token=1", "filter[token]=1")) {
      assertEquals(query, loggedQuery(query), query)
    }
  }

  @Test
  fun fileUri_plusInQueryValueWithCredentials_redactsOrFailsClosed() {
    // Only form reading redacts (`+` acts as a space).
    assertEquals("q=Bearer%20%5BREDACTED%5D", loggedQuery("q=Bearer+fake-token"))
    assertEquals("q=Bearer%20%5BREDACTED%5D", loggedQuery("q=Bearer+abc%2Bdef"))
    // Only literal reading redacts (`+` keeps the Base64 Basic credential intact).
    assertEquals("q=Basic%20%5BREDACTED%5D", loggedQuery("q=Basic%20YWI+OmFi"))
    // Both readings redact to the exact same text.
    assertEquals("q=Authorization%3A%20%5BREDACTED%5D", loggedQuery("q=Authorization%3A%20abc+def"))
    // Both readings redact differently, so the component fails closed.
    for (query in
      listOf(
        "q=Bearer%20abc+def",
        "q=1+1%20Bearer%20fake-token",
        "q=%22api_key%22%3A%22x%22+Bearer+s",
        "q=Bearer%20abc+def%20Bearer+xyz",
        "q=Bearer%20abc+def%201%2B1%20Bearer+xyz",
        "q=Bearer%20tok1+Bearer%20secret",
        "q=Bearer%20tok1+api_key%3A%20fake",
        "q=%7B%22note%22%3A+%22Bearer%20abc+def%22%7D",
        "q=%7B%22a%22%3A+%22b%5C%22%20Bearer%20abc+def%22%7D",
        "q=%7B%22token%22%3A+%22x%22%7D+Bearer+secret",
      )) {
      assertEquals("q=%5BREDACTED_SENSITIVE_TEXT%5D", loggedQuery(query), query)
    }
    // Form-encoded JSON array with `+` only in structural whitespace keeps structured redaction.
    assertEquals(
      "q=%5B%7B%22token%22%3A%22%5BREDACTED%5D%22%7D%5D",
      loggedQuery("q=%5B%7B%22token%22%3A+%22ya29.X%22%7D%5D"),
    )
  }

  @Test
  fun fileUri_invalidUtf8EscapesInAQuery_areKeptOrRedactedWithoutError() {
    val cleanUri = "https://example.com/f?q=%FF%FE"
    val parsed = parse(Part(fileData = FileData(fileUri = cleanUri, mimeType = "text/plain")))
    assertEquals(cleanUri, parsed.parts.single().get("uri").asText())
    assertFalse(parsed.isTruncated)

    assertEquals(
      "q=%EF%BF%BD%EF%BF%BD%20Bearer%20%5BREDACTED%5D",
      loggedQuery("q=%FF%FE%20Bearer%20secret"),
    )
  }

  @Test
  fun fileUri_malformedEscapeInAQuery_isKeptWhileTheOthersAreDecoded() {
    assertEquals(
      "q=100%GG&p=Bearer%20%5BREDACTED%5D",
      loggedQuery("q=100%GG&p=Bearer%20fake-token"),
    )
    assertEquals(
      "q=100%25ZZ%20Bearer%20%5BREDACTED%5D",
      loggedQuery("q=100%ZZ%20Bearer%20fake-token"),
    )
    assertEquals("q=Bearer%20%5BREDACTED%5D%20100%25", loggedQuery("q=Bearer%20fake-token%20100%"))
    assertEquals("q=Bearer%20%5BREDACTED%5D%20%252", loggedQuery("q=Bearer%20fake-token%20%2"))
  }

  @Test
  fun fileUri_valuelessQueryParameters_gainNoEqualsSign() {
    assertEquals("Bearer%20%5BREDACTED%5D&page=2", loggedQuery("Bearer%20fake-token&page=2"))
    assertEquals("token%3D%5BREDACTED%5D", loggedQuery("token%3Dsecret"))
    assertEquals("%20temp%3ABearer%20%5BREDACTED%5D", loggedQuery("%20temp:Bearer%20secret"))
    for (query in listOf("what+is+a+token", "top%20secret", "a+token", "search+the+password")) {
      val uri = "https://example.com/f?$query"
      val parsed = parse(Part(fileData = FileData(fileUri = uri, mimeType = "text/plain")))
      assertEquals(uri, parsed.parts.single().get("uri").asText(), query)
      assertFalse(parsed.isTruncated, query)
    }
  }

  @Test
  fun fileUri_multibyteEscapesInARedactedQueryValue_areKept() {
    assertEquals(
      "q=caf%C3%A9%20%E4%B8%96%20Bearer%20%5BREDACTED%5D",
      loggedQuery("q=caf%C3%A9%20%E4%B8%96%20Bearer%20fake-token"),
    )
  }

  @Test
  fun textPart_overBudget_isTruncatedAndFlagged() {
    val parsed = parse(Part(text = "a".repeat(50)), maxLength = 20)

    assertEquals("aaaaaa...[TRUNCATED]", parsed.parts.single().get("text").asText())
    assertTrue(parsed.isTruncated)
  }

  @Test
  fun textPart_json_isRedactedByKey() {
    val text = """{"token": {"access_token": "ya29.X"}, "city": "Paris"}"""

    val part = parse(Part(text = text)).parts.single()

    assertEquals("""{"token":"[REDACTED]","city":"Paris"}""", part.get("text").asText())
  }

  @Test
  fun textPart_bracketLedProse_isKept() {
    val parsed = parse(Part(text = "[INFO] done"))

    assertEquals("[INFO] done", parsed.parts.single().get("text").asText())
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun stringContent_bracketLedProse_isKept(): Unit = runBlocking {
    val parsed = parser.parse("[System] Be brief.")

    assertEquals("[System] Be brief.", parsed.content.asText())
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun functionCallPart_recordsTheFunctionNameAndTheCall() {
    val parsed =
      parse(
        Part(functionCall = FunctionCall(name = "get_weather", args = mapOf("city" to "Paris")))
      )

    val part = parsed.parts.single()
    assertEquals("Function: get_weather", part.get("text").asText())
    assertEquals("application/json", part.get("mime_type").asText())
    assertEquals(
      jsonOf(
        """{"function_name":"get_weather",""" +
          """"function_call":{"name":"get_weather","args":{"city":"Paris"}}}"""
      ),
      partAttributes(part),
    )
    assertEquals("", parsed.content.get("text_summary").asText())
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun functionCallPart_withAnId_recordsIt() {
    val part =
      parse(Part(functionCall = FunctionCall(name = "get_weather", id = "call-1"))).parts.single()

    assertEquals(
      jsonOf("""{"name":"get_weather","args":{},"id":"call-1"}"""),
      partAttributes(part).get("function_call"),
    )
  }

  @Test
  fun functionCallPart_sensitiveKeyInArguments_isRedactedWithoutSettingTruncated() {
    val args = mapOf("city" to "Paris", "api_key" to "k-123")

    val parsed = parse(Part(functionCall = FunctionCall(name = "lookup", args = args)))

    assertEquals(
      jsonOf("""{"city":"Paris","api_key":"[REDACTED]"}"""),
      partAttributes(parsed.parts.single()).at("/function_call/args"),
    )
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun functionCallPart_inlineCredentialsInArguments_areRedactedAndFlagged() {
    val args = mapOf("city" to "Paris", "note" to "access%5Ftoken=ya29.SECRET")

    val parsed = parse(Part(functionCall = FunctionCall(name = "lookup", args = args)))

    assertEquals(
      jsonOf("""{"city":"Paris","note":"[REDACTED_SENSITIVE_TEXT]"}"""),
      partAttributes(parsed.parts.single()).at("/function_call/args"),
    )
    assertTrue(parsed.isTruncated)
  }

  @Test
  fun functionCallPart_overBudgetArgument_isTruncatedAndFlagged() {
    val call = FunctionCall(name = "echo", args = mapOf("text" to "a".repeat(50)))

    val parsed = parse(Part(functionCall = call), maxLength = 20)

    assertEquals(
      "aaaaaa...[TRUNCATED]",
      partAttributes(parsed.parts.single()).at("/function_call/args/text").asText(),
    )
    assertTrue(parsed.isTruncated)
  }

  @Test
  fun functionCallPart_withoutAName_isLoggedAsUnknown() {
    val part = parse(Part(functionCall = FunctionCall(name = ""))).parts.single()

    assertEquals("Function: unknown", part.get("text").asText())
    assertEquals("unknown", partAttributes(part).get("function_name").asText())
  }

  @Test
  fun functionResponsePart_isSummarizedAndRedacted() {
    val parsed =
      parse(
        Part(
          functionResponse =
            FunctionResponse(
              name = "lookup",
              id = "call-1",
              response = mapOf("result" to "ok", "api_key" to "k-123"),
            )
        )
      )

    val part = parsed.parts.single()
    assertEquals("Function response: lookup", part.get("text").asText())
    assertEquals("application/json", part.get("mime_type").asText())
    val response = partAttributes(part).at("/function_response/response")
    assertEquals("ok", response.get("result").asText())
    assertEquals(JsonFormatter.REDACTED_MESSAGE, response.get("api_key").asText())
    assertEquals("Function response: lookup", parsed.content.get("text_summary").asText())
  }

  @Test
  fun executableCodePart_rendersTheLanguageAndRedactedCode() {
    val parsed =
      parse(
        Part(
          executableCode =
            ExecutableCode(code = "x = 1\ntoken=abc\nprint(x)", language = Language.PYTHON)
        )
      )

    val part = parsed.parts.single()
    assertEquals("x = 1\ntoken=[REDACTED]\nprint(x)", part.get("text").asText())
    assertEquals("PYTHON", partAttributes(part).at("/executable_code/language").asText())
    assertEquals(
      "Executable code (PYTHON): x = 1\ntoken=[REDACTED]\nprint(x)",
      parsed.content.get("text_summary").asText(),
    )
  }

  @Test
  fun codeExecutionResultPart_rendersTheOutcomeAndOutput() {
    val parsed =
      parse(
        Part(
          codeExecutionResult =
            CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "42", id = "exec-1")
        )
      )

    val part = parsed.parts.single()
    assertEquals("42", part.get("text").asText())
    assertEquals("exec-1", partAttributes(part).at("/code_execution_result/id").asText())
    assertEquals(
      "Code execution result (OUTCOME_OK): 42",
      parsed.content.get("text_summary").asText(),
    )
  }

  @Test
  fun llmRequest_logsThePromptAndSystemInstruction(): Unit = runBlocking {
    val request =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Hi")))),
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "Be brief.")))
          ),
      )

    val parsed = parser.parse(request)

    assertEquals("Be brief.", parsed.content.get("system_prompt").asText())
    assertEquals("user", parsed.content.at("/prompt/0/role").asText())
    assertEquals("Hi", parsed.content.at("/prompt/0/content").asText())
    assertEquals(listOf("Hi", "Be brief."), parsed.parts.map { it.get("text").asText() })
  }

  @Test
  fun llmRequest_overBudgetSystemInstruction_isFlagged(): Unit = runBlocking {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "b".repeat(50))))
          )
      )

    val parsed = Parser(maxLength = 20).parse(request)

    assertEquals("bbbbbb...[TRUNCATED]", parsed.content.get("system_prompt").asText())
    assertTrue(parsed.isTruncated)
  }

  @Test
  fun formatText_joinsTextsLikePythonAdk() {
    assertEquals(
      SanitizedText("text: 'Done' | text: 'Bye'", false),
      parser.formatText(listOf("Done", "Bye")),
    )
  }

  @Test
  fun formatText_reportsRedaction() {
    assertEquals(
      SanitizedText("text: 'bearer [REDACTED]'", true),
      parser.formatText(listOf("bearer abc")),
    )
  }

  @Test
  fun formatText_truncatesJoinedResultWithinMaxLength() {
    assertEquals(
      SanitizedText("text: 'aaa...[TRUNCATED]", true),
      Parser(maxLength = 24).formatText(listOf("aaa", "bbb")),
    )
  }

  @Test
  fun llmResponse_formatsResponseStringAndLeavesContentPartsEmpty(): Unit = runBlocking {
    val response =
      LlmResponse(
        content =
          Content(
            role = "model",
            parts =
              listOf(
                Part(text = "Hi"),
                Part(functionCall = FunctionCall(name = "get_weather", args = emptyMap())),
                Part(
                  functionResponse =
                    FunctionResponse(name = "get_weather", id = "c1", response = emptyMap())
                ),
                Part(
                  executableCode = ExecutableCode(code = "print(1)", language = Language.PYTHON)
                ),
                Part(
                  codeExecutionResult =
                    CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "1")
                ),
              ),
          ),
        usageMetadata =
          UsageMetadata(promptTokenCount = 5, candidatesTokenCount = 7, totalTokenCount = 12),
      )

    val parsed = parser.parse(response)

    assertEquals(
      "text: 'Hi' | call: get_weather | resp: get_weather | " +
        "Executable code (PYTHON): print(1) | Code execution result (OUTCOME_OK): 1",
      parsed.content.get("response").asText(),
    )
    assertEquals(5, parsed.content.at("/usage/prompt").asInt())
    assertEquals(7, parsed.content.at("/usage/completion").asInt())
    assertEquals(12, parsed.content.at("/usage/total").asInt())
    assertTrue(parsed.parts.isEmpty())
    assertFalse(parsed.isTruncated)
  }

  @Test
  fun llmResponse_emptyContentAndRedactedResponse(): Unit = runBlocking {
    val emptyParts = parser.parse(LlmResponse(content = Content(parts = emptyList())))
    assertEquals("None", emptyParts.content.get("response").asText())

    val emptyResponse = parser.parse(LlmResponse())
    assertTrue(emptyResponse.content.isNull)

    val redacted =
      parser.parse(LlmResponse(content = Content(parts = listOf(Part(text = "bearer secret")))))
    assertEquals("text: 'bearer [REDACTED]'", redacted.content.get("response").asText())
    assertTrue(redacted.isTruncated)
  }

  @Test
  fun partModels_redactEscapedCredentialsAndFlagTruncation() {
    val codeOutput =
      parse(
        Part(
          codeExecutionResult =
            CodeExecutionResult(
              outcome = Outcome.OUTCOME_OK,
              output = "access%5Ftoken=ya29.SECRET",
              id = "exec-1",
            )
        )
      )
    val codeOutputPart = codeOutput.parts.single()
    assertEquals("[REDACTED_SENSITIVE_TEXT]", codeOutputPart.get("text").asText())
    assertEquals(
      "[REDACTED_SENSITIVE_TEXT]",
      partAttributes(codeOutputPart).at("/code_execution_result/output").asText(),
    )
    assertEquals(
      "Code execution result (OUTCOME_OK): [REDACTED_SENSITIVE_TEXT]",
      codeOutput.content.get("text_summary").asText(),
    )
    assertTrue(codeOutput.isTruncated)

    val execCode =
      parse(
        Part(
          executableCode =
            ExecutableCode(code = "access%5Ftoken=ya29.SECRET", language = Language.PYTHON)
        )
      )
    val execCodePart = execCode.parts.single()
    assertEquals("[REDACTED_SENSITIVE_TEXT]", execCodePart.get("text").asText())
    assertEquals(
      "[REDACTED_SENSITIVE_TEXT]",
      partAttributes(execCodePart).at("/executable_code/code").asText(),
    )
    assertEquals(
      "Executable code (PYTHON): [REDACTED_SENSITIVE_TEXT]",
      execCode.content.get("text_summary").asText(),
    )
    assertTrue(execCode.isTruncated)

    val fnResponse =
      parse(
        Part(
          functionResponse =
            FunctionResponse(
              name = "lookup",
              id = "call-1",
              response = mapOf("out" to "access%5Ftoken=ya29.SECRET", "access%5Ftoken" to "raw"),
            )
        )
      )
    val fnPart = fnResponse.parts.single()
    val responseAttrs = partAttributes(fnPart).at("/function_response/response")
    assertEquals("[REDACTED_SENSITIVE_TEXT]", responseAttrs.get("out").asText())
    assertEquals("[REDACTED]", responseAttrs.get("access%5Ftoken").asText())
    assertTrue(fnResponse.isTruncated)
  }

  @Test
  fun inlineDataPart_offloadsToGcsWithObjectRefAndSanitizedFallbackPaths(): Unit = runBlocking {
    val noOffload = parse(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2))))
    assertEquals("INLINE", noOffload.parts.single().get("storage_mode").asText())
    assertEquals("[BINARY DATA]", noOffload.parts.single().get("text").asText())
    assertTrue(noOffload.parts.single().get("object_ref").isNull)

    val offloader = RecordingOffloader()
    val bytes = byteArrayOf(0x89.toByte(), 0x50)
    val parsed =
      parse(
        Part(inlineData = Blob(mimeType = "image/png", data = bytes)),
        connectionId = "us.conn",
        traceId = "tr-1",
        spanId = "sp-2",
        offloader = offloader,
      )
    val expectedPath = "2026-11-13/tr-1/sp-2_uid1_c0_p0.png"
    val expectedUri = "gs://my-bucket/$expectedPath"
    assertEquals(expectedPath, offloader.uploads.single().path)
    assertContentEquals(bytes, offloader.uploads.single().data)
    val part = parsed.parts.single()
    assertEquals("GCS_REFERENCE", part.get("storage_mode").asText())
    assertEquals(expectedUri, part.get("uri").asText())
    assertEquals("[MEDIA OFFLOADED]", part.get("text").asText())
    val ref = part.get("object_ref")
    assertEquals(expectedUri, ref.get("uri").asText())
    assertTrue(ref.has("version") && ref.get("version").isNull)
    assertEquals("us.conn", ref.get("authorizer").asText())
    assertEquals("""{"gcs_metadata":{"content_type":"image/png"}}""", ref.get("details").asText())
    assertFalse(parsed.isTruncated)

    val fallbackOffloader = RecordingOffloader()
    val fallback =
      parse(
        Part(inlineData = Blob(mimeType = "", data = byteArrayOf(9))),
        offloader = fallbackOffloader,
      )
    assertEquals("application/octet-stream", fallback.parts.single().get("mime_type").asText())
    assertEquals(
      "2026-11-13/no_trace/no_span_uid1_c0_p0.bin",
      fallbackOffloader.uploads.single().path,
    )

    val reqOffloader = RecordingOffloader()
    val sysInstruction =
      Content(
        parts = listOf(Part(text = "s"), Part(inlineData = Blob(mimeType = "application/pdf")))
      )
    val req =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "hi")))),
        config = GenerateContentConfig(systemInstruction = sysInstruction),
      )
    val reqParsed =
      Parser(1000, dateProvider = { FIXED_DATE }, uidProvider = { "u2" })
        .parse(req, traceId = "../tr/ace:1", spanId = "sp an?2", offloader = reqOffloader)
    assertEquals(3, reqParsed.parts.size)
    assertEquals("2026-11-13/___tr_ace_1/sp_an_2_u2_c1_p1.pdf", reqOffloader.uploads.single().path)
    assertEquals(0, reqOffloader.uploads.single().data.size)
  }

  @Test
  fun inlineDataPart_withAnEmptyMimeTypeAndNoOffloader_isLabeledAsOctetStream() {
    val part = parse(Part(inlineData = Blob(mimeType = "", data = byteArrayOf(1)))).parts.single()

    assertEquals("application/octet-stream", part.get("mime_type").asText())
    assertEquals("[BINARY DATA]", part.get("text").asText())
    assertEquals("INLINE", part.get("storage_mode").asText())
  }

  @Test
  fun llmRequest_inlineDataInTwoMessages_uploadsToDistinctPaths(): Unit = runBlocking {
    val offloader = RecordingOffloader()
    fun imageMessage(byte: Byte) =
      Content(
        role = "user",
        parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(byte)))),
      )
    val request = LlmRequest(contents = listOf(imageMessage(1), imageMessage(2)))

    val parsed =
      Parser(1000, dateProvider = { FIXED_DATE }, uidProvider = { "uid1" })
        .parse(request, traceId = "t", spanId = "s", offloader = offloader)

    // Each message numbers its parts from 0, so the message ordinal keeps the objects apart.
    assertEquals(
      listOf("2026-11-13/t/s_uid1_c0_p0.png", "2026-11-13/t/s_uid1_c1_p0.png"),
      offloader.uploads.map { it.path },
    )
    assertEquals(
      offloader.uploads.map { "gs://my-bucket/${it.path}" },
      parsed.parts.map { it.get("uri").asText() },
    )
  }

  @Test
  fun gcsPathPrefix_startsTheObjectNamesOfUploadedParts() {
    val offloader = RecordingOffloader()

    val parsed =
      parse(
        Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
        Part(text = "x".repeat(40_000)),
        gcsPathPrefix = "/exports//agents/",
        traceId = "tr-1",
        spanId = "sp-2",
        offloader = offloader,
      )

    assertEquals(
      listOf(
        "exports/agents/2026-11-13/tr-1/sp-2_uid1_c0_p0.png",
        "exports/agents/2026-11-13/tr-1/sp-2_uid1_c0_p1.txt",
      ),
      offloader.uploads.map { it.path },
    )
    assertEquals(
      "gs://my-bucket/exports/agents/2026-11-13/tr-1/sp-2_uid1_c0_p0.png",
      parsed.parts.first().get("uri").asText(),
    )
  }

  @Test
  fun gcsPathPrefix_withoutAPathSegment_leavesObjectNamesUnprefixed() {
    for (prefix in listOf(null, "", "/", "///")) {
      assertEquals("2026-11-13/tr-1/sp-2_uid1_c0_p0.png", uploadedImagePath(gcsPathPrefix = prefix))
    }
  }

  @Test
  fun gcsPathPrefix_withADotSegment_isRejectedWhenTheParserIsCreated() {
    assertFailsWith<IllegalArgumentException> { Parser(maxLength = 1000, gcsPathPrefix = "a/../b") }
  }

  @Test
  fun overlongIds_areCutToEndInAHashOfTheWholeId() {
    val path =
      uploadedImagePath(traceId = "t".repeat(300), spanId = "s".repeat(300), uid = "u".repeat(100))

    // The trace and span ids keep 128 bytes and the uid 64, hash included.
    assertEquals(
      "2026-11-13/${"t".repeat(111)}_0afa5eb0871c38e7/" +
        "${"s".repeat(111)}_2955c7328c57ca39_${"u".repeat(47)}_aae37f9f7de39641_c0_p0.png",
      path,
    )
  }

  @Test
  fun overlongIdsThatStartAlike_keepDistinctObjectNames() {
    assertNotEquals(
      uploadedImagePath(traceId = "t".repeat(300)),
      uploadedImagePath(traceId = "t".repeat(299) + "a"),
    )
  }

  @Test
  fun longestPrefix_leavesRoomForATraceIdOf32CharactersInAFolderOf512Bytes() {
    val prefix = "p".repeat(467)
    val traceId = "0af7651916cd43dd8448eb211c80319c"

    val path = uploadedImagePath(gcsPathPrefix = prefix, traceId = traceId)

    assertEquals("$prefix/2026-11-13/$traceId/sp-2_uid1_c0_p0.png", path)
    assertEquals(512, utf8ByteLength(path.substringBeforeLast('/') + "/"))
  }

  @Test
  fun longestPrefix_cutsALongerTraceIdToKeepTheFolderWithin512Bytes() {
    val prefix = "p".repeat(467)

    val path =
      uploadedImagePath(gcsPathPrefix = prefix, traceId = "0af7651916cd43dd8448eb211c80319cf")

    assertEquals("$prefix/2026-11-13/0af7651916cd43d_bc1d069e4c6e7008/sp-2_uid1_c0_p0.png", path)
  }

  @Test
  fun overlongPrefixAndIds_keepTheFolderWithin512BytesAndTheObjectNameWithin1024() {
    val path =
      uploadedImagePath(
        gcsPathPrefix = "é".repeat(1_000),
        traceId = "t".repeat(2_000),
        spanId = "s".repeat(2_000),
        uid = "ü".repeat(2_000),
      )

    val folderBytes = utf8ByteLength(path.substringBeforeLast('/') + "/")
    val pathBytes = utf8ByteLength(path)
    assertTrue(folderBytes <= 512, "folder of $folderBytes bytes")
    assertTrue(pathBytes <= 1024, "object name of $pathBytes bytes")
    assertTrue(path.endsWith("_c0_p0.png"))
  }

  @Test
  fun largeTextPart_redactsBeforeUploadCutsUtf8PreviewAndExcludesFromSummary() {
    val offloader = RecordingOffloader()
    // "Bearer [REDACTED] " is 18 bytes + 181 'a's = 199 bytes, then 3-byte '世' straddles byte 200.
    val raw = "Bearer ya29.secret " + "a".repeat(181) + "世" + "z".repeat(400)
    val parsed =
      parse(
        Part(text = "Intro"),
        Part(text = raw),
        maxLength = 500,
        connectionId = "us.conn",
        offloader = offloader,
      )
    val upload = offloader.uploads.single()
    assertEquals("2026-11-13/no_trace/no_span_uid1_c0_p1.txt", upload.path)
    assertEquals("text/plain", upload.contentType)
    assertEquals(
      "Bearer [REDACTED] " + "a".repeat(181) + "世" + "z".repeat(400),
      upload.data.toString(UTF_8),
    )
    val part = parsed.parts[1]
    assertEquals("GCS_REFERENCE", part.get("storage_mode").asText())
    assertEquals("text/plain", part.get("mime_type").asText())
    assertEquals(
      "Bearer [REDACTED] " + "a".repeat(181) + "... [OFFLOADED]",
      part.get("text").asText(),
    )
    assertEquals(
      """{"gcs_metadata":{"content_type":"text/plain"}}""",
      part.at("/object_ref/details").asText(),
    )
    assertEquals("Intro", parsed.content.get("text_summary").asText())
    assertFalse(parsed.isTruncated)

    val unlimitedOffloader = RecordingOffloader()
    val exact32k =
      parse(
        Part(text = "x".repeat(32 * 1024)),
        maxLength = Int.MAX_VALUE,
        offloader = unlimitedOffloader,
      )
    assertEquals("INLINE", exact32k.parts.single().get("storage_mode").asText())
    assertTrue(unlimitedOffloader.uploads.isEmpty())

    val over32k =
      parse(
        Part(text = "x".repeat(32 * 1024 + 1)),
        maxLength = Int.MAX_VALUE,
        offloader = unlimitedOffloader,
      )
    assertEquals("GCS_REFERENCE", over32k.parts.single().get("storage_mode").asText())
    assertEquals("x".repeat(200) + "... [OFFLOADED]", over32k.parts.single().get("text").asText())
    assertEquals("", over32k.content.get("text_summary").asText())
    assertFalse(over32k.isTruncated)

    val tinyBudget =
      parse(Part(text = "abcdefghij"), maxLength = 5, offloader = RecordingOffloader())
    assertEquals("... [OFFLOADED]", tinyBudget.parts.single().get("text").asText())
  }

  @Test
  fun offloadFailure_fallsBackInlineWhileCancellationRethrows() {
    val failing = RecordingOffloader(failure = IOException("gcs unavailable"))
    val binaryPart =
      parse(
          Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
          offloader = failing,
        )
        .parts
        .single()
    assertEquals("INLINE", binaryPart.get("storage_mode").asText())
    assertTrue(binaryPart.get("object_ref").isNull)
    assertEquals("[UPLOAD FAILED]", binaryPart.get("text").asText())

    val text = parse(Part(text = "a".repeat(60)), maxLength = 20, offloader = failing)
    val textPart = text.parts.single()
    assertEquals("INLINE", textPart.get("storage_mode").asText())
    assertTrue(textPart.get("object_ref").isNull)
    assertEquals("aaaaaa...[TRUNCATED]", textPart.get("text").asText())
    assertEquals("aaaaaa...[TRUNCATED]", text.content.get("text_summary").asText())
    assertTrue(text.isTruncated)

    val cancelling = RecordingOffloader(failure = CancellationException("cancelled"))
    assertFailsWith<CancellationException> {
      val unused =
        parse(
          Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
          offloader = cancelling,
        )
    }
    assertFailsWith<CancellationException> {
      val unused = parse(Part(text = "a".repeat(60)), maxLength = 20, offloader = cancelling)
    }
  }

  @Test
  fun offloadFailure_logsTheExceptionClassAndAnyHttpStatusButNotTheMessage() {
    val image = Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))
    val forbidden = RecordingOffloader(failure = StorageException(403, "Forbidden: secret-detail"))
    // A failure without an HTTP response, such as a timeout, has no status to log.
    val noResponse = RecordingOffloader(failure = StorageException(IOException("secret-detail")))

    val logs = logRecordsDuring {
      val unusedForbidden = parse(image, offloader = forbidden)
      val unusedNoResponse = parse(image, offloader = noResponse)
    }

    assertEquals(
      listOf(
        "Failed to offload binary content to GCS (StorageException, HTTP 403).",
        "Failed to offload binary content to GCS (StorageException).",
      ),
      logs.map { SimpleFormatter().formatMessage(it) },
    )
  }

  companion object {
    private val FIXED_DATE: LocalDate = LocalDate.of(2026, 11, 13)
  }
}

private class RecordingOffloader(private val failure: Exception? = null) : ContentOffloader {
  class Uploaded(val data: ByteArray, val contentType: String, val path: String)

  val uploads = mutableListOf<Uploaded>()

  override suspend fun uploadContent(data: ByteArray, contentType: String, path: String): String {
    failure?.let { throw it }
    uploads += Uploaded(data, contentType, path)
    return "gs://my-bucket/$path"
  }
}
