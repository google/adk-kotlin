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
package com.google.adk.kt.models.openai

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionCallingConfig
import com.google.adk.kt.types.FunctionCallingConfigMode
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GoogleSearch
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ThinkingLevel
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolConfig
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ResponsesConvertersTest {

  @Test
  fun toResponsesRequest_prependsDeveloperSystemInstructionAndMapsRoles() {
    val request =
      LlmRequest(
          config =
            GenerateContentConfig(systemInstruction = Content(parts = listOf(Part(text = "Rule")))),
          contents =
            listOf(
              Content(role = Role.SYSTEM, parts = listOf(Part(text = "sys"))),
              Content(role = "developer", parts = listOf(Part(text = "dev"))),
              Content(role = Role.USER, parts = listOf(Part(text = "hi"))),
              Content(role = Role.MODEL, parts = listOf(Part(text = "hello"))),
              Content(role = "custom", parts = listOf(Part(text = "other"))),
            ),
        )
        .toResponsesRequest("gpt-5")

    assertThat(request.input.map { it["role"]?.jsonPrimitive?.content })
      .containsExactly("developer", "system", "developer", "user", "assistant", "user")
      .inOrder()
    assertThat(request.input[0]["content"]?.jsonPrimitive?.content).isEqualTo("Rule")
    assertThat(request.input[4]["content"]?.jsonPrimitive?.content).isEqualTo("hello")
    val userContent = assertNotNull(request.input[3]["content"]).jsonArray
    assertThat(userContent.single().jsonObject["type"]?.jsonPrimitive?.content)
      .isEqualTo("input_text")
  }

  @Test
  fun toResponsesRequest_preservesInterleavedOrderAndSkipsReplayedThoughts() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(text = "secret thought", thought = true),
                    Part(text = "calling tool"),
                    Part(functionCall = FunctionCall(id = "call_1", name = "lookup")),
                  ),
              ),
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_1",
                          name = "lookup",
                          response = mapOf("result" to "found"),
                        )
                    ),
                    Part(text = "thanks"),
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-5")

    assertThat(request.input.map { it["type"]?.jsonPrimitive?.content })
      .containsExactly("message", "function_call", "function_call_output", "message")
      .inOrder()
    assertThat(request.input[0]["content"]?.jsonPrimitive?.content).isEqualTo("calling tool")
    assertThat(request.input[2]["output"]?.jsonPrimitive?.content).isEqualTo("found")
  }

  @Test
  fun toResponsesRequest_formatsCodeExecutionPartsAsFencedText() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts = listOf(Part(executableCode = ExecutableCode(code = "print(1)"))),
              ),
              Content(
                role = Role.USER,
                parts = listOf(Part(codeExecutionResult = CodeExecutionResult(output = "1"))),
              ),
            )
        )
        .toResponsesRequest("gpt-4o")

    assertThat(request.input[0]["content"]?.jsonPrimitive?.content)
      .isEqualTo("Code:```python\nprint(1)\n```")
    val userText = assertNotNull(request.input[1]["content"]).jsonArray.single().jsonObject["text"]
    assertThat(userText?.jsonPrimitive?.content)
      .isEqualTo("Execution Result:```code_output\n1\n```")
  }

  @Test
  fun toResponsesRequest_dropsCrossModelHistoryPartsAndThoughtMedia() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(thoughtSignature = byteArrayOf(1)),
                    Part(
                      inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)),
                      thought = true,
                    ),
                  ),
              ),
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(thoughtSignature = byteArrayOf(2)),
                    Part(toolCall = ToolCall(id = "t1")),
                    Part(toolResponse = ToolResponse(id = "t1")),
                    Part(
                      inlineData = Blob(mimeType = "image/png", data = byteArrayOf(2)),
                      thought = true,
                    ),
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-5")

    assertThat(request.input).isEmpty()
  }

  @Test
  fun toResponsesRequest_mapsInlineAndRemoteMediaAndDropsAssistantMedia() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      inlineData =
                        Blob(mimeType = "image/png; charset=utf-8", data = byteArrayOf(1, 2))
                    ),
                    Part(
                      inlineData =
                        Blob(
                          mimeType = "application/pdf",
                          displayName = "spec.pdf",
                          data = byteArrayOf(3, 4),
                        )
                    ),
                    Part(inlineData = Blob(data = byteArrayOf(5))),
                    Part(
                      fileData = FileData(mimeType = "image/jpeg", fileUri = "https://ex/a.jpg")
                    ),
                    Part(
                      fileData = FileData(mimeType = "image/png", fileUri = "gs://bucket/a.png")
                    ),
                    Part(fileData = FileData(mimeType = "image/png", fileUri = "file-img123")),
                    Part(
                      fileData = FileData(mimeType = "application/pdf", fileUri = "file-pdf123")
                    ),
                    Part(fileData = FileData(fileUri = "https://ex/report.pdf")),
                  ),
              ),
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
                    Part(fileData = FileData(mimeType = "image/png", fileUri = "https://ex/b.png")),
                    Part(text = "kept"),
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-4o")

    val parts = assertNotNull(request.input[0]["content"]).jsonArray.map { it.jsonObject }
    assertThat(parts).hasSize(8)
    assertThat(parts[0]["type"]?.jsonPrimitive?.content).isEqualTo("input_image")
    assertThat(parts[0]["detail"]?.jsonPrimitive?.content).isEqualTo("auto")
    assertThat(parts[0]["image_url"]?.jsonPrimitive?.content)
      .isEqualTo("data:image/png;base64,AQI=")
    assertThat(parts[1]["type"]?.jsonPrimitive?.content).isEqualTo("input_file")
    assertThat(parts[1]["filename"]?.jsonPrimitive?.content).isEqualTo("spec.pdf")
    assertThat(parts[1]["file_data"]?.jsonPrimitive?.content)
      .isEqualTo("data:application/pdf;base64,AwQ=")
    assertThat(parts[2]["filename"]?.jsonPrimitive?.content).isEqualTo("inline_data")
    assertThat(parts[2]["file_data"]?.jsonPrimitive?.content)
      .isEqualTo("data:application/octet-stream;base64,BQ==")
    assertThat(parts[3]["image_url"]?.jsonPrimitive?.content).isEqualTo("https://ex/a.jpg")
    assertThat(parts[4]["image_url"]?.jsonPrimitive?.content).isEqualTo("gs://bucket/a.png")
    assertThat(parts[5]["file_id"]?.jsonPrimitive?.content).isEqualTo("file-img123")
    assertThat(parts[6]["file_id"]?.jsonPrimitive?.content).isEqualTo("file-pdf123")
    assertThat(parts[7]["file_url"]?.jsonPrimitive?.content).isEqualTo("https://ex/report.pdf")
    assertThat(request.input[1]["content"]?.jsonPrimitive?.content).isEqualTo("kept")
  }

  @Test
  fun toResponsesRequest_rejectsInvalidMediaWithoutEchoingUri() {
    val emptyBlob =
      LlmRequest(
        contents = listOf(Content(role = Role.USER, parts = listOf(Part(inlineData = Blob()))))
      )
    assertFailsWith<IllegalArgumentException> { emptyBlob.toResponsesRequest("gpt-4o") }

    val blankUri =
      LlmRequest(
        contents =
          listOf(
            Content(role = Role.USER, parts = listOf(Part(fileData = FileData(fileUri = " "))))
          )
      )
    assertFailsWith<IllegalArgumentException> { blankUri.toResponsesRequest("gpt-4o") }

    val fileScheme =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts = listOf(Part(fileData = FileData(fileUri = "file:///secret/path.txt"))),
            )
          )
      )
    val schemeError =
      assertFailsWith<IllegalArgumentException> { fileScheme.toResponsesRequest("gpt-4o") }
    assertThat(schemeError.message).doesNotContain("secret")
  }

  @Test
  fun toResponsesRequest_sanitizesInvalidIdsAndPairsMissingIdsFifo() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(functionCall = FunctionCall(id = "bad.id/1", name = "search")),
                    Part(functionCall = FunctionCall(id = "bad.id/2", name = "search")),
                    Part(functionCall = FunctionCall(id = null, name = "ping")),
                    Part(functionCall = FunctionCall(id = null, name = "ping")),
                  ),
              ),
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "bad.id/2",
                          name = "search",
                          response = mapOf("result" to 2, "extra" to true),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "bad.id/1",
                          name = "search",
                          response = mapOf("result" to 1),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = null,
                          name = "ping",
                          response = mapOf("result" to "ok-1"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = null,
                          name = "ping",
                          response = mapOf("result" to "ok-2"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(id = null, name = "pkg.orphan", response = emptyMap())
                    ),
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-5")

    val ids = request.input.map { assertNotNull(it["call_id"]).jsonPrimitive.content }
    val validPattern = Regex("[a-zA-Z0-9_-]+")
    for (id in ids) {
      assertThat(validPattern.matches(id)).isTrue()
    }
    assertThat(ids[0]).isEqualTo(ids[5])
    assertThat(ids[1]).isEqualTo(ids[4])
    assertThat(ids[0]).isNotEqualTo(ids[1])
    assertThat(ids[2]).isEqualTo(ids[6])
    assertThat(ids[3]).isEqualTo(ids[7])
    assertThat(ids[2]).isNotEqualTo(ids[3])
    assertThat(request.input[4]["output"]?.jsonPrimitive?.content)
      .isEqualTo("""{"result":2,"extra":true}""")
    assertThat(request.input[5]["output"]?.jsonPrimitive?.content).isEqualTo("1")
    assertThat(request.input[6]["output"]?.jsonPrimitive?.content).isEqualTo("ok-1")
    assertThat(request.input[7]["output"]?.jsonPrimitive?.content).isEqualTo("ok-2")
  }

  @Test
  fun toResponsesRequest_avoidsSanitizedCallIdCollisions() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    // Invalid id appears BEFORE literal call_sanitized_0.
                    Part(functionCall = FunctionCall(id = "bad.id", name = "first")),
                    Part(functionCall = FunctionCall(id = "call_sanitized_0", name = "second")),
                    // Null id also avoids existing valid ids in the same request.
                    Part(functionCall = FunctionCall(id = null, name = "third")),
                    Part(functionCall = FunctionCall(id = "call_sanitized_2", name = "fourth")),
                  ),
              ),
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "bad.id",
                          name = "first",
                          response = mapOf("result" to "1"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_sanitized_0",
                          name = "second",
                          response = mapOf("result" to "2"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = null,
                          name = "third",
                          response = mapOf("result" to "3"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_sanitized_2",
                          name = "fourth",
                          response = mapOf("result" to "4"),
                        )
                    ),
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-5")

    val ids = request.input.map { assertNotNull(it["call_id"]).jsonPrimitive.content }
    val callIds = ids.take(4)
    val resultIds = ids.drop(4)
    assertThat(callIds).containsNoDuplicates()
    assertThat(callIds).isEqualTo(resultIds)
    assertThat(callIds[0]).isEqualTo("call_sanitized_1")
    assertThat(callIds[1]).isEqualTo("call_sanitized_0")
    assertThat(callIds[2]).isEqualTo("call_sanitized_3")
    assertThat(callIds[3]).isEqualTo("call_sanitized_2")
  }

  @Test
  fun toResponsesRequest_assignsUniqueIdsToOrphanFunctionResponsesWithoutCrossLinking() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts = listOf(Part(functionCall = FunctionCall(id = "bad.id", name = "other"))),
              ),
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = null,
                          name = "orphan",
                          response = mapOf("result" to "1"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = null,
                          name = "orphan",
                          response = mapOf("result" to "2"),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = null,
                          name = "bad.id",
                          response = mapOf("result" to "3"),
                        )
                    ),
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-5")

    val ids = request.input.map { assertNotNull(it["call_id"]).jsonPrimitive.content }
    assertThat(ids).containsNoDuplicates()
  }

  @Test
  fun toResponsesRequest_flattensMcpContentAndSerializesNullResultAsEmptyObject() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_mcp",
                          name = "mcp",
                          response =
                            mapOf(
                              "content" to
                                listOf(
                                  mapOf("type" to "text", "text" to "line one"),
                                  mapOf("type" to "resource", "uri" to "mem://x"),
                                  "raw-item",
                                )
                            ),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_null",
                          name = "void_tool",
                          response = mapOf("result" to null),
                        )
                    ),
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_str",
                          name = "text_tool",
                          response = mapOf("content" to "plain content"),
                        )
                    ),
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")

    assertThat(request.input[0]["output"]?.jsonPrimitive?.content)
      .isEqualTo("line one\n{\"type\":\"resource\",\"uri\":\"mem://x\"}\nraw-item")
    assertThat(request.input[1]["output"]?.jsonPrimitive?.content).isEqualTo("{}")
    assertThat(request.input[2]["output"]?.jsonPrimitive?.content).isEqualTo("plain content")
  }

  @Test
  fun toResponsesRequest_preservesSiblingKeysWhenContentHasExtraFieldsOrError() {
    fun outputFor(response: Map<String, Any?>): String =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(id = "c1", name = "t", response = response)
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")
        .input
        .single()["output"]!!
        .jsonPrimitive
        .content

    val stringWithSibling = outputFor(mapOf("title" to "Spec", "content" to "Hello"))
    assertThat(stringWithSibling).contains("\"title\":\"Spec\"")
    assertThat(stringWithSibling).contains("\"content\":\"Hello\"")

    val mcpError =
      outputFor(
        mapOf("isError" to true, "content" to listOf(mapOf("type" to "text", "text" to "boom")))
      )
    assertThat(mcpError).contains("\"isError\":true")
    assertThat(mcpError).contains("boom")

    val mcpSuccess =
      outputFor(
        mapOf("isError" to false, "content" to listOf(mapOf("type" to "text", "text" to "ok")))
      )
    assertThat(mcpSuccess).isEqualTo("ok")

    val withStructured =
      outputFor(mapOf("content" to listOf("ok"), "structuredContent" to mapOf("a" to 1)))
    assertThat(withStructured).contains("\"structuredContent\"")
  }

  @Test
  fun toResponsesRequest_mapsInlineFunctionResponseMediaWithTextToOutputArray() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_1",
                          name = "render",
                          response = mapOf("result" to "rendered"),
                          parts =
                            listOf(
                              FunctionResponsePart(
                                inlineData =
                                  FunctionResponseBlob(
                                    mimeType = "image/png",
                                    data = byteArrayOf(1, 2),
                                  )
                              ),
                              FunctionResponsePart(
                                inlineData =
                                  FunctionResponseBlob(
                                    mimeType = "application/pdf",
                                    displayName = "spec.pdf",
                                    data = byteArrayOf(3, 4),
                                  )
                              ),
                              FunctionResponsePart(
                                inlineData =
                                  FunctionResponseBlob(
                                    mimeType = "application/pdf",
                                    data = byteArrayOf(6),
                                  )
                              ),
                            ),
                        )
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")

    val parts = assertNotNull(request.input.single()["output"]).jsonArray.map { it.jsonObject }
    assertThat(parts).hasSize(4)
    assertThat(parts[0]["type"]?.jsonPrimitive?.content).isEqualTo("input_text")
    assertThat(parts[0]["text"]?.jsonPrimitive?.content).isEqualTo("rendered")
    assertThat(parts[1]["type"]?.jsonPrimitive?.content).isEqualTo("input_image")
    assertThat(parts[1]["image_url"]?.jsonPrimitive?.content)
      .isEqualTo("data:image/png;base64,AQI=")
    assertThat(parts[2]["type"]?.jsonPrimitive?.content).isEqualTo("input_file")
    assertThat(parts[2]["filename"]?.jsonPrimitive?.content).isEqualTo("spec.pdf")
    assertThat(parts[2]["file_data"]?.jsonPrimitive?.content)
      .isEqualTo("data:application/pdf;base64,AwQ=")
    assertThat(parts[3]["type"]?.jsonPrimitive?.content).isEqualTo("input_file")
    assertThat(parts[3]["filename"]?.jsonPrimitive?.content).isEqualTo("inline_data.pdf")
    assertThat(parts[3]["file_data"]?.jsonPrimitive?.content)
      .isEqualTo("data:application/pdf;base64,Bg==")
  }

  @Test
  fun toResponsesRequest_mapsFileDataFunctionResponseMediaToOutputArray() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_1",
                          name = "render",
                          parts =
                            listOf(
                              FunctionResponsePart(
                                fileData =
                                  FunctionResponseFileData(
                                    mimeType = "image/jpeg",
                                    fileUri = "https://example.com/chart.jpg",
                                  )
                              ),
                              FunctionResponsePart(
                                fileData =
                                  FunctionResponseFileData(
                                    mimeType = "application/pdf",
                                    fileUri = "file-pdf123",
                                  )
                              ),
                              FunctionResponsePart(
                                fileData = FunctionResponseFileData(fileUri = "file-untyped123")
                              ),
                            ),
                        )
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")

    val parts = assertNotNull(request.input.single()["output"]).jsonArray.map { it.jsonObject }
    assertThat(parts).hasSize(3)
    assertThat(parts[0]["type"]?.jsonPrimitive?.content).isEqualTo("input_image")
    assertThat(parts[0]["image_url"]?.jsonPrimitive?.content)
      .isEqualTo("https://example.com/chart.jpg")
    assertThat(parts[1]["type"]?.jsonPrimitive?.content).isEqualTo("input_file")
    assertThat(parts[1]["file_id"]?.jsonPrimitive?.content).isEqualTo("file-pdf123")
    assertThat(parts[2]["type"]?.jsonPrimitive?.content).isEqualTo("input_file")
    assertThat(parts[2]["file_id"]?.jsonPrimitive?.content).isEqualTo("file-untyped123")
  }

  @Test
  fun toResponsesRequest_omitsTextItemForImageOnlyFunctionResponse() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_2",
                          name = "image_only",
                          parts =
                            listOf(
                              FunctionResponsePart(
                                inlineData =
                                  FunctionResponseBlob(
                                    mimeType = "image/png",
                                    data = byteArrayOf(5),
                                  )
                              )
                            ),
                        )
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")

    val parts = assertNotNull(request.input.single()["output"]).jsonArray.map { it.jsonObject }
    assertThat(parts).hasSize(1)
    assertThat(parts[0]["type"]?.jsonPrimitive?.content).isEqualTo("input_image")
    assertThat(parts[0]["image_url"]?.jsonPrimitive?.content)
      .isEqualTo("data:image/png;base64,BQ==")
  }

  @Test
  fun toResponsesRequest_fallsBackToStringOutputWhenFunctionResponseHasNoMedia() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_3",
                          name = "plain",
                          response = mapOf("result" to "ok"),
                        )
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")

    assertThat(request.input.single()["output"]?.jsonPrimitive?.content).isEqualTo("ok")
  }

  @Test
  fun toResponsesRequest_dropsInvalidOrUnsupportedInlineFunctionResponseParts() {
    val cases =
      listOf(
        "empty part" to FunctionResponsePart(),
        "null bytes" to
          FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png")),
        "empty bytes" to
          FunctionResponsePart(
            inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf())
          ),
        "audio/wav" to
          FunctionResponsePart(
            inlineData = FunctionResponseBlob(mimeType = "audio/wav", data = byteArrayOf(1))
          ),
        "video/mp4" to
          FunctionResponsePart(
            inlineData = FunctionResponseBlob(mimeType = "video/mp4", data = byteArrayOf(1))
          ),
        "null mimeType" to
          FunctionResponsePart(inlineData = FunctionResponseBlob(data = byteArrayOf(2))),
        "application/octet-stream" to
          FunctionResponsePart(
            inlineData =
              FunctionResponseBlob(mimeType = "application/octet-stream", data = byteArrayOf(3))
          ),
        "image/svg+xml" to
          FunctionResponsePart(
            inlineData = FunctionResponseBlob(mimeType = "image/svg+xml", data = byteArrayOf(4))
          ),
        "application/zip" to
          FunctionResponsePart(
            inlineData = FunctionResponseBlob(mimeType = "application/zip", data = byteArrayOf(5))
          ),
        "text/plain" to
          FunctionResponsePart(
            inlineData = FunctionResponseBlob(mimeType = "text/plain", data = byteArrayOf(6))
          ),
      )
    for ((label, part) in cases) {
      val request =
        LlmRequest(
            contents =
              listOf(
                Content(
                  role = Role.USER,
                  parts =
                    listOf(
                      Part(
                        functionResponse =
                          FunctionResponse(
                            id = "call_1",
                            name = "tool",
                            response = mapOf("result" to "text-only"),
                            parts = listOf(part),
                          )
                      )
                    ),
                )
              )
          )
          .toResponsesRequest("gpt-5")
      assertWithMessage("expected $label to be dropped")
        .that(request.input.single()["output"])
        .isEqualTo(JsonPrimitive("text-only"))
    }
  }

  @Test
  fun toResponsesRequest_dropsInvalidOrUnsupportedFileFunctionResponseParts() {
    val cases =
      listOf(
        "blank uri" to FunctionResponsePart(fileData = FunctionResponseFileData(fileUri = " ")),
        "audio/wav url" to
          FunctionResponsePart(
            fileData =
              FunctionResponseFileData(
                mimeType = "audio/wav",
                fileUri = "https://example.com/clip.wav",
              )
          ),
        "file:// uri" to
          FunctionResponsePart(
            fileData = FunctionResponseFileData(fileUri = "file:///local/path.png")
          ),
        "gs:// uri" to
          FunctionResponsePart(
            fileData =
              FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://bucket/a.png")
          ),
      )
    for ((label, part) in cases) {
      val request =
        LlmRequest(
            contents =
              listOf(
                Content(
                  role = Role.USER,
                  parts =
                    listOf(
                      Part(
                        functionResponse =
                          FunctionResponse(
                            id = "call_1",
                            name = "tool",
                            response = mapOf("result" to "text-only"),
                            parts = listOf(part),
                          )
                      )
                    ),
                )
              )
          )
          .toResponsesRequest("gpt-5")
      assertWithMessage("expected $label to be dropped")
        .that(request.input.single()["output"])
        .isEqualTo(JsonPrimitive("text-only"))
    }
  }

  @Test
  fun toResponsesRequest_keepsValidAttachmentAlongsideDroppedPart() {
    val request =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_1",
                          name = "mixed",
                          response = mapOf("result" to "partial"),
                          parts =
                            listOf(
                              FunctionResponsePart(
                                fileData = FunctionResponseFileData(fileUri = "file:///local.pdf")
                              ),
                              FunctionResponsePart(
                                inlineData =
                                  FunctionResponseBlob(
                                    mimeType = "image/png",
                                    data = byteArrayOf(9),
                                  )
                              ),
                            ),
                        )
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-5")

    val mixedParts = assertNotNull(request.input.single()["output"]).jsonArray.map { it.jsonObject }
    assertThat(mixedParts).hasSize(2)
    assertThat(mixedParts[0]["text"]?.jsonPrimitive?.content).isEqualTo("partial")
    assertThat(mixedParts[1]["image_url"]?.jsonPrimitive?.content)
      .isEqualTo("data:image/png;base64,CQ==")
  }

  @Test
  fun toResponsesRequest_flattensToolsAndOmitsDefaultToolChoice() {
    val tool =
      Tool(
        functionDeclarations =
          listOf(
            FunctionDeclaration(
              name = "weather",
              description = "",
              parameters =
                Schema(type = Type.OBJECT, properties = mapOf("city" to Schema(type = Type.STRING))),
            )
          )
      )
    val defaultChoice =
      LlmRequest(config = GenerateContentConfig(tools = listOf(tool))).toResponsesRequest("gpt-5")
    val encoded = openAiJson.encodeToString(defaultChoice)
    assertThat(defaultChoice.toolChoice).isNull()
    assertThat(encoded).contains(""""type":"function"""")
    assertThat(encoded).contains(""""strict":false""")
    assertThat(encoded).contains("\"description\":\"\"")

    fun choiceFor(mode: FunctionCallingConfigMode): String? =
      LlmRequest(
          config =
            GenerateContentConfig(
              tools = listOf(tool),
              toolConfig = ToolConfig(FunctionCallingConfig(mode = mode)),
            )
        )
        .toResponsesRequest("gpt-5")
        .toolChoice

    assertThat(choiceFor(FunctionCallingConfigMode.ANY)).isEqualTo("required")
    assertThat(choiceFor(FunctionCallingConfigMode.NONE)).isEqualTo("none")
    assertThat(choiceFor(FunctionCallingConfigMode.AUTO)).isEqualTo("auto")

    val noTools =
      LlmRequest(
          config =
            GenerateContentConfig(
              toolConfig = ToolConfig(FunctionCallingConfig(mode = FunctionCallingConfigMode.ANY))
            )
        )
        .toResponsesRequest("gpt-5")
    assertThat(noTools.toolChoice).isNull()

    val blankToolName =
      LlmRequest(
        config =
          GenerateContentConfig(
            tools = listOf(Tool(listOf(FunctionDeclaration(name = "", description = ""))))
          )
      )
    assertFailsWith<IllegalArgumentException> { blankToolName.toResponsesRequest("gpt-5") }
  }

  @Test
  fun toResponsesRequest_sendsUntypedAndEmptyToolSchemasAsObjects() {
    val declarations =
      listOf(
        FunctionDeclaration(name = "no_params", description = "No params"),
        FunctionDeclaration(
          name = "empty_object",
          description = "Empty",
          parameters = Schema(type = Type.OBJECT),
        ),
        FunctionDeclaration(
          name = "untyped",
          description = "Untyped",
          parameters =
            Schema(
              type = null,
              properties = mapOf("city" to Schema(type = Type.STRING)),
              required = listOf("city"),
            ),
        ),
        FunctionDeclaration(
          name = "string_typed",
          description = "Wrong type",
          parameters =
            Schema(
              type = Type.STRING,
              properties = mapOf("city" to Schema(type = Type.STRING)),
              required = listOf("city"),
            ),
        ),
      )
    val tools =
      assertNotNull(
        LlmRequest(
            config =
              GenerateContentConfig(tools = listOf(Tool(functionDeclarations = declarations)))
          )
          .toResponsesRequest("gpt-5")
          .tools
      )

    assertThat(tools).hasSize(4)
    for (tool in tools) {
      assertThat(tool.parameters["type"]).isEqualTo(JsonPrimitive("object"))
      assertNotNull(tool.parameters["properties"])
    }
    assertThat(tools[0].parameters["properties"]).isEqualTo(JsonObject(emptyMap()))
    assertThat(tools[1].parameters["properties"]).isEqualTo(JsonObject(emptyMap()))
    for (tool in tools.drop(2)) {
      assertThat(assertNotNull(tool.parameters["properties"]).jsonObject.keys)
        .containsExactly("city")
      assertThat(tool.parameters["required"]).isEqualTo(JsonArray(listOf(JsonPrimitive("city"))))
    }
  }

  @Test
  fun toResponsesRequest_dropsNonFunctionToolsAndOmitsThinkingConfig() {
    val includeThoughtsOnly =
      LlmRequest(
          config =
            GenerateContentConfig(
              tools = listOf(Tool(googleSearch = GoogleSearch())),
              thinkingConfig = ThinkingConfig(includeThoughts = true),
              stopSequences = emptyList(),
            )
        )
        .toResponsesRequest("gpt-5")
    assertThat(includeThoughtsOnly.tools).isNull()

    val withBudget =
      LlmRequest(
          config = GenerateContentConfig(thinkingConfig = ThinkingConfig(thinkingBudget = 128))
        )
        .toResponsesRequest("gpt-5")
    val encoded = openAiJson.encodeToString(withBudget)
    assertThat(encoded).doesNotContain("thinking")
    assertThat(encoded).doesNotContain("reasoning")
  }

  @Test
  fun toResponsesRequest_mapsStrictSchemaAndJsonObject() {
    val schema =
      Schema(
        type = Type.OBJECT,
        title = "bad title!",
        properties = mapOf("note" to Schema(type = Type.STRING, nullable = true)),
      )
    val structured =
      LlmRequest(config = GenerateContentConfig(responseSchema = schema))
        .toResponsesRequest("gpt-5")
    val format = assertNotNull(structured.text).format
    val strictSchema = assertNotNull(format.schema)
    assertThat(format.type).isEqualTo("json_schema")
    assertThat(format.name).isEqualTo("response")
    assertThat(format.strict).isTrue()
    assertThat(strictSchema["additionalProperties"]?.jsonPrimitive?.boolean).isFalse()
    assertThat(strictSchema["required"]).isEqualTo(JsonArray(listOf(JsonPrimitive("note"))))
    val noteType = strictSchema["properties"]?.jsonObject?.get("note")?.jsonObject?.get("type")
    assertThat(noteType)
      .isEqualTo(JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null"))))

    val jsonObject =
      LlmRequest(config = GenerateContentConfig(responseMimeType = "application/json"))
        .toResponsesRequest("gpt-5")
    assertThat(assertNotNull(jsonObject.text).format.type).isEqualTo("json_object")

    val validTitleSchema =
      Schema(
        type = Type.OBJECT,
        title = "WeatherReport",
        properties = mapOf("temp" to Schema(type = Type.INTEGER)),
      )
    val named =
      LlmRequest(config = GenerateContentConfig(responseSchema = validTitleSchema))
        .toResponsesRequest("gpt-5")
    assertThat(assertNotNull(named.text).format.name).isEqualTo("WeatherReport")
  }

  @Test
  fun toResponsesRequest_handlesSamplingAndMaxOutputTokensByModelFamily() {
    val config =
      GenerateContentConfig(
        temperature = 0.3f,
        topP = 0.8f,
        maxOutputTokens = 256,
        stopSequences = listOf("STOP"),
        seed = 7,
        presencePenalty = 0.5f,
        frequencyPenalty = 0.5f,
      )
    val reasoning = LlmRequest(config = config).toResponsesRequest("gpt-5")
    assertThat(reasoning.temperature).isNull()
    assertThat(reasoning.topP).isNull()
    assertThat(reasoning.maxOutputTokens).isEqualTo(256)
    val encoded = openAiJson.encodeToString(reasoning)
    assertThat(encoded).doesNotContain("stop")
    assertThat(encoded).doesNotContain("seed")
    assertThat(encoded).doesNotContain("penalty")

    val defaultSampling =
      LlmRequest(config = GenerateContentConfig(temperature = 1f, topP = 1f))
        .toResponsesRequest("o3-mini")
    assertThat(defaultSampling.temperature).isEqualTo(1f)
    assertThat(defaultSampling.topP).isEqualTo(1f)

    for (nonReasoning in listOf("gpt-4o", "gpt-5.1-chat", "gpt-35-turbo")) {
      val mapped = LlmRequest(config = config).toResponsesRequest(nonReasoning)
      assertThat(mapped.temperature).isEqualTo(0.3f)
      assertThat(mapped.topP).isEqualTo(0.8f)
      assertThat(mapped.maxOutputTokens).isEqualTo(256)
    }
  }

  @Test
  fun toLlmResponse_mapsTextRefusalFunctionCallReasoningAndUsage() {
    val response =
      ResponsesResponse(
          model = "gpt-5-2026",
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "reasoning",
                summary = listOf(ResponsesContentPart(type = "summary_text", text = "plan")),
                content = listOf(ResponsesContentPart(type = "reasoning_text", text = "step")),
                encryptedContent = "enc-blob",
              ),
              ResponsesOutputItem(type = "reasoning", encryptedContent = "sig-only"),
              ResponsesOutputItem(
                type = "message",
                content =
                  listOf(
                    ResponsesContentPart(type = "output_text", text = "answer"),
                    ResponsesContentPart(type = "refusal", refusal = "cannot comply"),
                  ),
              ),
              ResponsesOutputItem(
                type = "function_call",
                id = "fc_1",
                callId = "call_1",
                name = "lookup",
                arguments = JsonPrimitive("""{"q":"adk"}"""),
              ),
              ResponsesOutputItem(type = "web_search_call"),
            ),
          usage =
            ResponsesUsage(
              inputTokens = 10,
              outputTokens = 6,
              inputTokensDetails = InputTokensDetails(cachedTokens = 4),
              outputTokensDetails = OutputTokensDetails(reasoningTokens = 2),
            ),
        )
        .toLlmResponse()

    assertThat(response.modelVersion).isEqualTo("gpt-5-2026")
    assertThat(response.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(response.errorCode).isNull()
    val parts = assertNotNull(response.content).parts
    assertThat(parts).hasSize(6)
    assertThat(parts[0].text).isEqualTo("plan")
    assertThat(parts[0].thought).isTrue()
    assertThat(parts[0].thoughtSignature).isEqualTo("enc-blob".toByteArray())
    assertThat(parts[1].text).isEqualTo("step")
    assertThat(parts[2].text).isNull()
    assertThat(parts[2].thought).isTrue()
    assertThat(parts[2].thoughtSignature).isEqualTo("sig-only".toByteArray())
    assertThat(parts[3].text).isEqualTo("answer")
    assertThat(parts[4].text).isEqualTo("OpenAI refusal: cannot comply")
    assertThat(parts[5].functionCall)
      .isEqualTo(FunctionCall(id = "call_1", name = "lookup", args = mapOf("q" to "adk")))
    assertThat(response.usageMetadata?.totalTokenCount).isEqualTo(16)
    assertThat(response.usageMetadata?.cachedContentTokenCount).isEqualTo(4)
    assertThat(response.usageMetadata?.thoughtsTokenCount).isEqualTo(2)
  }

  @Test
  fun toLlmResponse_mapsStatusesAndDropsOutputOnFailedOrCancelled() {
    val failedWithOutput =
      ResponsesResponse(
          status = "failed",
          error = OpenAiError(type = "", code = "rate_limit_exceeded"),
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                callId = "call_1",
                name = "delete_file",
                arguments = JsonPrimitive("""{"path":"x"}"""),
              )
            ),
        )
        .toLlmResponse()
    assertThat(failedWithOutput.content).isNull()
    assertThat(failedWithOutput.finishReason).isEqualTo(FinishReason.OTHER)
    assertThat(failedWithOutput.errorCode).isEqualTo("OTHER")
    assertThat(failedWithOutput.errorMessage)
      .isEqualTo("Responses API status: failed (rate_limit_exceeded)")

    val cancelledWithOutput =
      ResponsesResponse(
          status = "cancelled",
          output =
            listOf(
              ResponsesOutputItem(
                type = "message",
                content = listOf(ResponsesContentPart(type = "output_text", text = "partial")),
              )
            ),
        )
        .toLlmResponse()
    assertThat(cancelledWithOutput.content).isNull()
    assertThat(cancelledWithOutput.finishReason).isEqualTo(FinishReason.OTHER)

    val failedWithType =
      ResponsesResponse(status = "failed", error = OpenAiError(type = "server_error", code = "500"))
        .toLlmResponse()
    assertThat(failedWithType.errorMessage).isEqualTo("Responses API status: failed (server_error)")

    val contentFiltered =
      ResponsesResponse(
          status = "incomplete",
          incompleteDetails = IncompleteDetails(reason = "content_filter"),
        )
        .toLlmResponse()
    assertThat(contentFiltered.finishReason).isEqualTo(FinishReason.OTHER)
    assertThat(contentFiltered.errorMessage)
      .isEqualTo("Responses API status: incomplete (content_filter)")

    assertThat(ResponsesResponse(status = "in_progress").toLlmResponse().finishReason).isNull()
  }

  @Test
  fun toLlmResponse_reportsMalformedJsonAndNonStringFunctionCallArguments() {
    val malformed =
      ResponsesResponse(
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                name = "lookup",
                arguments = JsonPrimitive("{bad"),
              )
            ),
        )
        .toLlmResponse()
    assertThat(malformed.content).isNull()
    assertThat(malformed.finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
    assertThat(malformed.errorCode).isEqualTo("MALFORMED_FUNCTION_CALL")

    val nonStringArgs =
      ResponsesResponse(
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                name = "lookup",
                arguments = JsonObject(mapOf("q" to JsonPrimitive("adk"))),
              )
            ),
        )
        .toLlmResponse()
    assertThat(nonStringArgs.content).isNull()
    assertThat(nonStringArgs.finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
  }

  @Test
  fun toLlmResponse_treatsJsonNullFunctionCallArgumentsAsEmpty() {
    val item =
      ResponsesOutputItem(
        type = "function_call",
        callId = "call_1",
        name = "ping",
        arguments = JsonNull,
      )
    assertThat(item.hasMalformedArguments).isFalse()
    assertThat(
        ResponsesOutputItem(type = "function_call", name = "ping", arguments = null)
          .hasMalformedArguments
      )
      .isFalse()

    val response = ResponsesResponse(status = "completed", output = listOf(item)).toLlmResponse()
    assertThat(response.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(response.content?.parts?.single()?.functionCall?.args).isEmpty()
  }

  @Test
  fun toLlmResponse_preservesIncompleteReasonAndCompletedCallsOnTruncation() {
    val truncatedWithMalformed =
      ResponsesResponse(
          status = "incomplete",
          incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                name = "lookup",
                arguments = JsonPrimitive("{bad"),
              )
            ),
        )
        .toLlmResponse()
    assertThat(truncatedWithMalformed.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(truncatedWithMalformed.errorMessage).contains("max_output_tokens")

    val incompleteTrailingEmptyArgs =
      ResponsesResponse(
          status = "incomplete",
          incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                status = "completed",
                callId = "call_done",
                name = "first",
                arguments = JsonPrimitive("{}"),
              ),
              ResponsesOutputItem(
                type = "function_call",
                callId = "call_cut",
                name = "second",
                arguments = JsonPrimitive(""),
              ),
            ),
        )
        .toLlmResponse()
    assertThat(incompleteTrailingEmptyArgs.content?.parts?.map { it.functionCall?.name })
      .containsExactly("first")
    assertThat(incompleteTrailingEmptyArgs.finishReason).isEqualTo(FinishReason.MAX_TOKENS)

    val completedTrailingOnIncomplete =
      ResponsesResponse(
          status = "incomplete",
          incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                status = "completed",
                callId = "call_done",
                name = "first",
                arguments = JsonPrimitive("{}"),
              )
            ),
        )
        .toLlmResponse()
    assertThat(completedTrailingOnIncomplete.content?.parts?.single()?.functionCall?.name)
      .isEqualTo("first")
  }

  @Test
  fun toLlmResponse_reportsIncompleteOrNamelessFunctionCallsAsMalformed() {
    for (itemStatus in listOf("incomplete", "in_progress")) {
      val incompleteItem =
        ResponsesResponse(
            status = "completed",
            output =
              listOf(
                ResponsesOutputItem(
                  type = "function_call",
                  status = itemStatus,
                  callId = "call_partial",
                  name = "lookup",
                  arguments = JsonPrimitive("{}"),
                )
              ),
          )
          .toLlmResponse()
      assertThat(incompleteItem.content).isNull()
      assertThat(incompleteItem.finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
    }

    for (namelessName in listOf(null, "")) {
      val nameless =
        ResponsesResponse(
            status = "completed",
            output =
              listOf(
                ResponsesOutputItem(
                  type = "function_call",
                  name = namelessName,
                  arguments = JsonPrimitive("{}"),
                )
              ),
          )
          .toLlmResponse()
      assertThat(nameless.content).isNull()
      assertThat(nameless.finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
      assertThat(nameless.errorCode).isEqualTo("MALFORMED_FUNCTION_CALL")
    }
  }

  @Test
  fun toLlmResponse_fallsBackToTextWhenRefusalIsEmpty() {
    val emptyRefusalText =
      ResponsesResponse(
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "message",
                content =
                  listOf(
                    ResponsesContentPart(type = "refusal", refusal = "", text = "fallback refusal")
                  ),
              )
            ),
        )
        .toLlmResponse()
    assertThat(emptyRefusalText.content?.parts?.single()?.text)
      .isEqualTo("OpenAI refusal: fallback refusal")
  }

  @Test
  fun toLlmResponse_appliesFallbackModelOutputAndCallId() {
    val fallbackUsed =
      ResponsesResponse(status = "completed")
        .toLlmResponse(
          fallbackModel = "gpt-5-fallback",
          fallbackOutput = { OutputParts(listOf(Part(text = "from-stream")), false) },
        )
    assertThat(fallbackUsed.modelVersion).isEqualTo("gpt-5-fallback")
    assertThat(fallbackUsed.content?.parts?.single()?.text).isEqualTo("from-stream")

    val fallbackCallId =
      ResponsesResponse(
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                id = "fc_1",
                name = "ping",
                arguments = JsonPrimitive("{}"),
              )
            ),
        )
        .toLlmResponse(fallbackCallId = { idx -> "gen_$idx" })
    assertThat(fallbackCallId.content?.parts?.single()?.functionCall?.id).isEqualTo("gen_0")
  }

  @Test
  fun toLlmResponse_fallsBackToItemIdWhenCallIdIsEmpty() {
    val emptyCallId =
      ResponsesResponse(
          status = "completed",
          output =
            listOf(
              ResponsesOutputItem(
                type = "function_call",
                id = "fc_fallback",
                callId = "",
                name = "lookup",
                arguments = JsonPrimitive("{}"),
              ),
              ResponsesOutputItem(
                type = "function_call",
                id = "",
                callId = "",
                name = "ping",
                arguments = JsonPrimitive("{}"),
              ),
            ),
        )
        .toLlmResponse()
    val callParts = assertNotNull(emptyCallId.content).parts
    assertThat(callParts[0].functionCall?.id).isEqualTo("fc_fallback")
    assertThat(callParts[1].functionCall?.id).isNull()
  }

  private fun withResetWarningFlags(block: () -> Unit) {
    val flags =
      listOf(
        warnedResponsesTools,
        warnedResponsesThinking,
        warnedResponsesStop,
        warnedResponsesAssistantMedia,
        warnedResponsesToolMedia,
      )
    for (flag in flags) flag.set(false)
    try {
      block()
    } finally {
      for (flag in flags) flag.set(false)
    }
  }

  @Test
  fun toResponsesRequest_leavesWarningFlagsUnsetForSupportedInputs() = withResetWarningFlags {
    val supported =
      LlmRequest(
        contents =
          listOf(
            Content(role = Role.MODEL, parts = listOf(Part(text = "hi"))),
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(
                        name = "draw",
                        id = "call_1",
                        response = mapOf("ok" to true),
                        parts =
                          listOf(
                            FunctionResponsePart(
                              inlineData =
                                FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1))
                            )
                          ),
                      )
                  )
                ),
            ),
          ),
        config =
          GenerateContentConfig(
            tools =
              listOf(
                Tool(
                  functionDeclarations =
                    listOf(FunctionDeclaration(name = "draw", description = "Draws"))
                )
              ),
            thinkingConfig = ThinkingConfig(includeThoughts = true),
            stopSequences = emptyList(),
          ),
      )

    val supportedReq = supported.toResponsesRequest("gpt-4.1")
    assertThat(supportedReq.tools).hasSize(1)
    assertThat(warnedResponsesTools.get()).isFalse()
    assertThat(warnedResponsesThinking.get()).isFalse()
    assertThat(warnedResponsesStop.get()).isFalse()
    assertThat(warnedResponsesAssistantMedia.get()).isFalse()
    assertThat(warnedResponsesToolMedia.get()).isFalse()
  }

  @Test
  fun toResponsesRequest_setsToolsWarningFlagForNonFunctionTool() = withResetWarningFlags {
    val toolReq =
      LlmRequest(
          config = GenerateContentConfig(tools = listOf(Tool(googleSearch = GoogleSearch())))
        )
        .toResponsesRequest("gpt-4.1")
    assertThat(toolReq.tools).isNull()
    assertThat(warnedResponsesTools.get()).isTrue()
  }

  @Test
  fun toResponsesRequest_setsThinkingWarningFlagForThinkingLevel() = withResetWarningFlags {
    val levelReq =
      LlmRequest(
          config =
            GenerateContentConfig(
              thinkingConfig = ThinkingConfig(thinkingLevel = ThinkingLevel.HIGH)
            )
        )
        .toResponsesRequest("gpt-4.1")
    assertThat(levelReq.model).isEqualTo("gpt-4.1")
    assertThat(warnedResponsesThinking.get()).isTrue()
  }

  @Test
  fun toResponsesRequest_setsThinkingWarningFlagForThinkingBudget() = withResetWarningFlags {
    val budgetReq =
      LlmRequest(
          config = GenerateContentConfig(thinkingConfig = ThinkingConfig(thinkingBudget = 128))
        )
        .toResponsesRequest("gpt-4.1")
    assertThat(budgetReq.model).isEqualTo("gpt-4.1")
    assertThat(warnedResponsesThinking.get()).isTrue()
  }

  @Test
  fun toResponsesRequest_setsStopWarningFlagForStopSequences() = withResetWarningFlags {
    val stopReq =
      LlmRequest(config = GenerateContentConfig(stopSequences = listOf("END")))
        .toResponsesRequest("gpt-4.1")
    assertThat(stopReq.model).isEqualTo("gpt-4.1")
    assertThat(warnedResponsesStop.get()).isTrue()
  }

  @Test
  fun toResponsesRequest_setsAssistantMediaWarningFlagForInlineMedia() = withResetWarningFlags {
    val assistantMediaReq =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))),
              )
            )
        )
        .toResponsesRequest("gpt-4.1")
    assertThat(assistantMediaReq.input).isEmpty()
    assertThat(warnedResponsesAssistantMedia.get()).isTrue()
  }

  @Test
  fun toResponsesRequest_setsAssistantMediaWarningFlagForFileMedia() = withResetWarningFlags {
    val assistantFileReq =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(
                      fileData =
                        FileData(fileUri = "https://example.com/a.png", mimeType = "image/png")
                    )
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-4.1")
    assertThat(assistantFileReq.input).isEmpty()
    assertThat(warnedResponsesAssistantMedia.get()).isTrue()
  }

  @Test
  fun toResponsesRequest_setsToolMediaWarningFlagForUnsupportedInlineAttachment() =
    withResetWarningFlags {
      val badMediaReq =
        LlmRequest(
            contents =
              listOf(
                Content(
                  role = Role.USER,
                  parts =
                    listOf(
                      Part(
                        functionResponse =
                          FunctionResponse(
                            name = "read",
                            id = "call_1",
                            response = mapOf("ok" to true),
                            parts =
                              listOf(
                                FunctionResponsePart(
                                  inlineData =
                                    FunctionResponseBlob(mimeType = null, data = byteArrayOf(1))
                                )
                              ),
                          )
                      )
                    ),
                )
              )
          )
          .toResponsesRequest("gpt-4.1")
      assertThat(badMediaReq.input).hasSize(1)
      assertThat(badMediaReq.input[0]["output"]).isInstanceOf(JsonPrimitive::class.java)
      assertThat(warnedResponsesToolMedia.get()).isTrue()
    }

  @Test
  fun messageOrReasoningParts_skipsEmptyReasoningWithoutEncryptedContent() {
    val emptyReasoning = ResponsesOutputItem(type = "reasoning")
    val blankEncrypted = ResponsesOutputItem(type = "reasoning", encryptedContent = "")

    assertThat(emptyReasoning.messageOrReasoningParts()).isEmpty()
    assertThat(blankEncrypted.messageOrReasoningParts()).isEmpty()
  }

  @Test
  fun toLlmResponse_malformedCallOverridesNullStatusButNotIncomplete() {
    val malformed =
      ResponsesOutputItem(
        type = "function_call",
        callId = "call_1",
        name = "f",
        arguments = JsonPrimitive("not json"),
      )

    val nullStatus = ResponsesResponse(status = null, output = listOf(malformed)).toLlmResponse()
    assertThat(nullStatus.finishReason).isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)

    val incomplete =
      ResponsesResponse(
          status = "incomplete",
          incompleteDetails = IncompleteDetails(reason = "max_output_tokens"),
          output = listOf(malformed),
        )
        .toLlmResponse()
    assertThat(incomplete.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
  }

  @Test
  fun toResponsesRequest_avoidsCollidingWithLaterValidCallOrResponseId() {
    // No matching FunctionResponse here so pre-seeding of FunctionCall IDs is tested alone.
    val withLaterCall =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(
                      functionCall = FunctionCall(id = "bad id!", name = "a", args = emptyMap())
                    ),
                    Part(
                      functionCall =
                        FunctionCall(id = "call_sanitized_0", name = "b", args = emptyMap())
                    ),
                  ),
              )
            )
        )
        .toResponsesRequest("gpt-4.1")
    assertThat(withLaterCall.input.map { it["call_id"]!!.jsonPrimitive.content })
      .containsExactly("call_sanitized_1", "call_sanitized_0")
      .inOrder()

    val withLaterResponse =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.MODEL,
                parts =
                  listOf(
                    Part(functionCall = FunctionCall(id = "bad id!", name = "a", args = emptyMap()))
                  ),
              ),
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(
                          id = "call_sanitized_0",
                          name = "other",
                          response = mapOf("ok" to true),
                        )
                    )
                  ),
              ),
            )
        )
        .toResponsesRequest("gpt-4.1")
    val responseCallIds = withLaterResponse.input.map { it["call_id"]!!.jsonPrimitive.content }
    assertThat(responseCallIds).containsExactly("call_sanitized_1", "call_sanitized_0").inOrder()
  }
}
