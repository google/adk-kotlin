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
package com.google.adk.kt.models.anthropic

import com.anthropic.core.JsonValue
import com.anthropic.core.jsonMapper
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.ThinkingConfigAdaptive
import com.anthropic.models.messages.ToolResultBlockParam
import com.google.adk.kt.agents.ContextCacheConfig
import com.google.adk.kt.annotations.ExperimentalContextCachingFeature
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours
import org.junit.Test

@OptIn(ExperimentalContextCachingFeature::class)
class AnthropicConvertersTest {

  @Test
  fun toMessageCreateParams_rendersToolResultsAsPythonAdkDoes() {
    fun resultText(response: Map<String, Any?>): String =
      LlmRequest(
          contents =
            listOf(
              Content(
                role = Role.USER,
                parts =
                  listOf(
                    Part(
                      functionResponse =
                        FunctionResponse(name = "f", response = response, id = "call-1")
                    )
                  ),
              )
            )
        )
        .toParams()
        .messages()
        .single()
        .content()
        .asBlockParams()
        .single()
        .asToolResult()
        .content()
        .get()
        .asString()

    assertThat(resultText(mapOf("result" to "sunny"))).isEqualTo("sunny")
    assertThat(resultText(mapOf("result" to 21))).isEqualTo("21")
    assertThat(resultText(mapOf("result" to mapOf("temp" to 21)))).isEqualTo("""{"temp":21}""")
    assertThat(resultText(mapOf("content" to "done"))).isEqualTo("done")
    assertThat(resultText(mapOf("content" to listOf(mapOf("type" to "text", "text" to "a"), "b"))))
      .isEqualTo("a\nb")
    assertThat(resultText(mapOf("temp" to 21, "unit" to "C")))
      .isEqualTo("""{"temp":21,"unit":"C"}""")
    assertThat(resultText(emptyMap())).isEmpty()
  }

  @Test
  fun toMessageCreateParams_marksAToolResultReportingIsErrorAsAnError() {
    val result = toolResult(mapOf("isError" to true))

    assertThat(result.isError().get()).isTrue()
  }

  @Test
  fun toMessageCreateParams_marksAToolResultReportingSnakeCaseIsErrorAsAnError() {
    val result = toolResult(mapOf("is_error" to true))

    assertThat(result.isError().get()).isTrue()
  }

  @Test
  fun toMessageCreateParams_doesNotMarkAToolResultWithIsErrorFalseAsAnError() {
    val result = toolResult(mapOf("content" to "ok", "isError" to false, "is_error" to false))

    assertThat(result.isError().get()).isFalse()
  }

  @Test
  fun toMessageCreateParams_sendsAToolImageAfterTheResultText() {
    val image =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png", data = DATA))

    val blocks = toolResult(mapOf("title" to "Revenue"), image).blocks()

    assertThat(blocks).hasSize(2)
    assertThat(blocks[0].asText().text()).isEqualTo("""{"title":"Revenue"}""")
    val source = blocks[1].asImage().source().asBase64()
    assertThat(source.mediaType().asString()).isEqualTo("image/png")
    assertThat(source.data()).isEqualTo("AQID")
  }

  @Test
  fun toMessageCreateParams_sendsNoTextBlockBeforeMediaOfAnEmptyResult() {
    val image =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png", data = DATA))

    val block = toolResult(emptyMap(), image).blocks().single()

    assertThat(block.isImage()).isTrue()
  }

  @Test
  fun toMessageCreateParams_sendsAToolPdfAsADocument() {
    val pdf =
      FunctionResponsePart(
        inlineData = FunctionResponseBlob(mimeType = "application/pdf", data = DATA)
      )

    val block = toolResult(emptyMap(), pdf).blocks().single()

    assertThat(block.asDocument().source().asBase64().data()).isEqualTo("AQID")
  }

  @Test
  fun toMessageCreateParams_dropsToolMediaClaudeCannotTake() {
    val audio =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "audio/wav", data = DATA))
    val image =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png", data = DATA))

    val block = toolResult(emptyMap(), audio, image).blocks().single()

    assertThat(block.isImage()).isTrue()
  }

  @Test
  fun toMessageCreateParams_keepsPlainTextWhenEveryToolAttachmentIsDropped() {
    val audio =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "audio/wav", data = DATA))

    val content = toolResult(mapOf("duration" to 3), audio).content().get()

    assertThat(content.asString()).isEqualTo("""{"duration":3}""")
  }

  @Test
  fun toMessageCreateParams_dropsToolFiles() {
    val file =
      FunctionResponsePart(
        fileData = FunctionResponseFileData(fileUri = "gs://b/a.png", mimeType = "image/png")
      )
    val image =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png", data = DATA))

    val block = toolResult(emptyMap(), file, image).blocks().single()

    assertThat(block.isImage()).isTrue()
  }

  @Test
  fun toMessageCreateParams_dropsToolMediaOnIsErrorAndWarnsOnce() {
    val image =
      FunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png", data = DATA))
    val warnings = mutableListOf<String>()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord?) {
          if (record?.level == Level.WARNING) warnings.add(record.message)
        }

        override fun flush() {}

        override fun close() {}
      }
    val logger = Logger.getLogger(Claude::class.java.name)
    warnedToolResultErrorMedia.set(false)
    logger.addHandler(handler)
    val first: ToolResultBlockParam
    val second: ToolResultBlockParam
    try {
      first = toolResult(mapOf("isError" to true, "error" to "failed"), image)
      second = toolResult(mapOf("isError" to true, "error" to "failed again"), image)
    } finally {
      logger.removeHandler(handler)
      warnedToolResultErrorMedia.set(false)
    }

    assertThat(first.isError().get()).isTrue()
    assertThat(first.content().get().isString()).isTrue()
    assertThat(first.content().get().asString()).isEqualTo("""{"isError":true,"error":"failed"}""")
    assertThat(second.isError().get()).isTrue()
    assertThat(second.content().get().isString()).isTrue()
    assertThat(warnings).hasSize(1)
  }

  @Test
  fun toMessageCreateParams_dropsToolPdfOnSnakeCaseIsError() {
    val pdf =
      FunctionResponsePart(
        inlineData = FunctionResponseBlob(mimeType = "application/pdf", data = DATA)
      )

    val result = toolResult(mapOf("is_error" to true, "error" to "bad pdf"), pdf)

    assertThat(result.isError().get()).isTrue()
    assertThat(result.content().get().isString()).isTrue()
    assertThat(result.content().get().asString())
      .isEqualTo("""{"is_error":true,"error":"bad pdf"}""")
  }

  @Test
  fun toLlmResponse_mapsStopReasonsAsPythonAdkDoes() {
    fun finishReason(stopReason: String?): FinishReason? =
      message(stopReason).toLlmResponse().finishReason

    assertThat(finishReason("end_turn")).isEqualTo(FinishReason.STOP)
    assertThat(finishReason("tool_use")).isEqualTo(FinishReason.STOP)
    assertThat(finishReason("max_tokens")).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(finishReason("refusal")).isEqualTo(FinishReason.SAFETY)
    assertThat(finishReason(null)).isNull()
    assertThat(finishReason("model_context_window_exceeded"))
      .isEqualTo(FinishReason.FINISH_REASON_UNSPECIFIED)
    assertThat(finishReason("new_reason")).isEqualTo(FinishReason.FINISH_REASON_UNSPECIFIED)
  }

  @Test
  fun toMessageCreateParams_mapsThinkingBudgetsAsPythonAdkDoes() {
    assertThat(params(thinkingBudget = 0).thinking().get().isDisabled()).isTrue()
    val adaptive = params(thinkingBudget = -1).thinking().get().asAdaptive()
    assertThat(adaptive.display().get()).isEqualTo(ThinkingConfigAdaptive.Display.SUMMARIZED)
    assertThat(params(thinkingBudget = 2048).thinking().get().asEnabled().budgetTokens())
      .isEqualTo(2048)
    assertThat(params().thinking()).isEmpty()
  }

  @Test
  fun toMessageCreateParams_requiresThinkingBudgetWhenThinkingIsConfigured() {
    val request =
      LlmRequest(
        contents = listOf(userText("Hi")),
        config = GenerateContentConfig(thinkingConfig = ThinkingConfig(includeThoughts = true)),
      )

    assertFailsWith<IllegalArgumentException> { request.toParams() }
  }

  @Suppress("DEPRECATION")
  @Test
  fun toMessageCreateParams_dropsSamplingWhileThinkingOrEffortIsOn() {
    assertThat(params(temperature = 0.5f).temperature()).isPresent()
    assertThat(params(temperature = 0.5f, thinkingBudget = 2048).temperature()).isEmpty()
    assertThat(params(temperature = 0.5f, effort = OutputConfig.Effort.LOW).temperature()).isEmpty()
    assertThat(params(temperature = 0.5f, thinkingBudget = 0).temperature()).isPresent()
  }

  @Test
  fun toMessageCreateParams_sendsEffortAndResponseSchemaInOutputConfig() {
    val schema =
      Schema(type = Type.OBJECT, properties = mapOf("answer" to Schema(type = Type.STRING)))

    val outputConfig =
      params(effort = OutputConfig.Effort.HIGH, responseSchema = schema).outputConfig().get()

    assertThat(outputConfig.effort().get()).isEqualTo(OutputConfig.Effort.HIGH)
    val jsonSchema = outputConfig.format().get().schema()._additionalProperties()
    assertThat(jsonSchema["type"]!!.asString().get()).isEqualTo("object")
    assertThat(jsonSchema["properties"]!!.asObject().get().keys).containsExactly("answer")
    assertThat(params().outputConfig()).isEmpty()
  }

  @Test
  fun toMessageCreateParams_forbidsUndeclaredPropertiesOnEveryOutputObject() {
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "items" to
              Schema(
                type = Type.ARRAY,
                items =
                  Schema(
                    type = Type.OBJECT,
                    properties = mapOf("name" to Schema(type = Type.STRING)),
                  ),
              )
          ),
      )

    val jsonSchema = outputSchema(schema)

    assertThat(jsonSchema["additionalProperties"]!!.asBoolean().get()).isFalse()
    val item =
      jsonSchema["properties"]!!
        .asObject()
        .get()["items"]!!
        .asObject()
        .get()["items"]!!
        .asObject()
        .get()
    assertThat(item["additionalProperties"]!!.asBoolean().get()).isFalse()
  }

  @Test
  fun toMessageCreateParams_marksToolsSystemAndLastCacheableBlockForCaching() {
    val request =
      LlmRequest(
        contents =
          listOf(
            userText("Hi"),
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(text = "Hello"),
                  Part(text = "reasoning", thought = true, thoughtSignature = byteArrayOf(65)),
                ),
            ),
          ),
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "Be brief"))),
            tools =
              listOf(
                Tool(
                  functionDeclarations =
                    listOf(
                      FunctionDeclaration(name = "a", description = "A"),
                      FunctionDeclaration(name = "b", description = "B"),
                    )
                )
              ),
          ),
        cacheConfig = ContextCacheConfig(),
      )

    val params = request.toParams()

    val tools = params.tools().get().map { it.asTool() }
    assertThat(tools[0].cacheControl()).isEmpty()
    assertThat(tools[1].cacheControl().get().ttl()).isEmpty()
    assertThat(params.system().get().asTextBlockParams().single().cacheControl()).isPresent()
    val modelTurn = params.messages()[1].content().asBlockParams()
    // The trailing thinking block cannot take a breakpoint, so it goes on the text before it.
    assertThat(modelTurn[0].asText().cacheControl()).isPresent()
    assertThat(modelTurn[1].isThinking()).isTrue()
    assertThat(params.messages()[0].content().asBlockParams()[0].asText().cacheControl()).isEmpty()
  }

  @Test
  fun toMessageCreateParams_asksForTheHourLongCacheForLongTtls() {
    val request =
      LlmRequest(contents = listOf(userText("Hi")), cacheConfig = ContextCacheConfig(ttl = 2.hours))

    val block = request.toParams().messages()[0].content().asBlockParams()[0]

    assertThat(block.asText().cacheControl().get().ttl().get())
      .isEqualTo(CacheControlEphemeral.Ttl.TTL_1H)
  }

  @Test
  fun toMessageCreateParams_skipsCachingBelowMinTokens() {
    val request =
      LlmRequest(
        contents = listOf(userText("Hi")),
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "Be brief")))
          ),
        cacheConfig = ContextCacheConfig(minTokens = 1000),
        cacheableContentsTokenCount = 500,
      )

    val params = request.toParams()

    assertThat(params.system().get().isString()).isTrue()
    assertThat(params.messages()[0].content().asBlockParams()[0].asText().cacheControl()).isEmpty()
  }

  @Test
  fun toMessageCreateParams_sendsSignedThoughtsBackAndDropsUnsignedOnes() {
    val request =
      LlmRequest(
        contents =
          listOf(
            userText("Hi"),
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(text = "plan", thought = true, thoughtSignature = "sig".toByteArray()),
                  // Newer models omit the thinking text but still need the block back as is.
                  Part(text = "", thought = true, thoughtSignature = "omitted".toByteArray()),
                  Part(thought = true, thoughtSignature = "encrypted".toByteArray()),
                  Part(text = "unsigned", thought = true),
                  Part(text = "empty signature", thought = true, thoughtSignature = ByteArray(0)),
                  Part(text = "Hello"),
                ),
            ),
          )
      )

    val blocks = request.toParams().messages()[1].content().asBlockParams()

    assertThat(blocks).hasSize(4)
    assertThat(blocks[0].asThinking().thinking()).isEqualTo("plan")
    assertThat(blocks[0].asThinking().signature()).isEqualTo("sig")
    assertThat(blocks[1].asThinking().thinking()).isEmpty()
    assertThat(blocks[1].asThinking().signature()).isEqualTo("omitted")
    assertThat(blocks[2].asRedactedThinking().data()).isEqualTo("encrypted")
    assertThat(blocks[3].asText().text()).isEqualTo("Hello")
  }

  @Test
  fun toMessageCreateParams_dropsEarlierTurnsThoughtsAndKeepsTheCurrentTurns() {
    val call = FunctionCall(name = "get_weather", args = emptyMap(), id = "call-1")
    val request =
      LlmRequest(
        contents =
          listOf(
            userText("Hi"),
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(
                    text = "first plan",
                    thought = true,
                    thoughtSignature = "sig-1".toByteArray(),
                  ),
                  Part(thought = true, thoughtSignature = "encrypted".toByteArray()),
                  Part(text = "Hello"),
                ),
            ),
            userText("What is the weather?"),
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(
                    text = "second plan",
                    thought = true,
                    thoughtSignature = "sig-2".toByteArray(),
                  ),
                  Part(functionCall = call),
                ),
            ),
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(name = "get_weather", response = mapOf(), id = "call-1")
                  )
                ),
            ),
          )
      )

    val messages = request.toParams().messages()

    assertThat(messages[1].content().asBlockParams().single().asText().text()).isEqualTo("Hello")
    val currentTurn = messages[3].content().asBlockParams()
    assertThat(currentTurn[0].asThinking().signature()).isEqualTo("sig-2")
    assertThat(currentTurn[1].asToolUse().id()).isEqualTo("call-1")
  }

  @Test
  fun toMessageCreateParams_dropsThoughtsBeforeUserContentAfterToolResults() {
    val call = FunctionCall(name = "get_weather", args = emptyMap(), id = "call-1")
    val result = FunctionResponse(name = "get_weather", response = mapOf(), id = "call-1")
    val request =
      LlmRequest(
        contents =
          listOf(
            userText("What is the weather?"),
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(text = "plan", thought = true, thoughtSignature = "sig".toByteArray()),
                  Part(functionCall = call),
                ),
            ),
            Content(role = Role.USER, parts = listOf(Part(functionResponse = result))),
            // A new user message, or the dynamic instruction ADK moves here from before the call.
            userText("Answer briefly."),
          )
      )

    val blocks = request.toParams().messages()[1].content().asBlockParams()

    assertThat(blocks.single().asToolUse().id()).isEqualTo("call-1")
  }

  @Test
  fun toMessageCreateParams_sendsTheImageOfAPartWithEmptyText() {
    val image = Part(text = "", inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)))
    val request = LlmRequest(contents = listOf(Content(role = Role.USER, parts = listOf(image))))

    val block = request.toParams().messages().single().content().asBlockParams().single()

    assertThat(block.isImage()).isTrue()
  }

  @Test
  fun toMessageCreateParams_putsTheCacheBreakpointOnATrailingToolResultOrImage() {
    val call = FunctionCall(name = "get_weather", args = emptyMap(), id = "call-1")
    val result = FunctionResponse(name = "get_weather", response = mapOf("result" to "sunny"))
    val toolLoop =
      LlmRequest(
        contents =
          listOf(
            userText("Weather?"),
            Content(role = Role.MODEL, parts = listOf(Part(functionCall = call))),
            Content(role = Role.USER, parts = listOf(Part(functionResponse = result))),
          ),
        cacheConfig = ContextCacheConfig(),
      )
    val withImage =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(text = "What is this?"),
                  Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1))),
                ),
            )
          ),
        cacheConfig = ContextCacheConfig(),
      )

    val toolLoopMessages = toolLoop.toParams().messages()
    val imageBlocks = withImage.toParams().messages().single().content().asBlockParams()

    assertThat(toolLoopMessages[2].content().asBlockParams().single().asToolResult().cacheControl())
      .isPresent()
    assertThat(toolLoopMessages[1].content().asBlockParams().single().asToolUse().cacheControl())
      .isEmpty()
    assertThat(imageBlocks[1].asImage().cacheControl()).isPresent()
    assertThat(imageBlocks[0].asText().cacheControl()).isEmpty()
  }

  @Test
  fun toMessageCreateParams_readsTheModelIdFromAVertexResourceName() {
    fun modelFor(name: String) =
      LlmRequest(contents = listOf(userText("Hi")))
        .toMessageCreateParams(modelName = name, defaultMaxTokens = 8192, effort = null)
        .model()
        .asString()

    assertThat(modelFor("projects/p/locations/l/publishers/anthropic/models/claude-x"))
      .isEqualTo("claude-x")
    assertThat(modelFor("projects/p/locations/l/endpoints/123")).isEqualTo("123")
    assertThat(modelFor("claude-x")).isEqualTo("claude-x")
  }

  @Test
  fun toMessageCreateParams_movesBoundsClaudeRejectsIntoTheDescription() {
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "count" to Schema(type = Type.INTEGER, description = "How many", minimum = 1.0),
            "tags" to Schema(type = Type.ARRAY, items = Schema(type = Type.STRING), minItems = 2),
            "notes" to Schema(type = Type.ARRAY, items = Schema(type = Type.STRING), minItems = 1),
            "code" to Schema(type = Type.STRING, minLength = 2, maxLength = 3, format = "iata"),
            "when" to Schema(type = Type.STRING, format = "date-time"),
          ),
      )

    val properties = outputSchema(schema)["properties"]!!.asObject().get()
    val count = properties["count"]!!.asObject().get()
    val tags = properties["tags"]!!.asObject().get()
    val code = properties["code"]!!.asObject().get()

    assertThat(count).doesNotContainKey("minimum")
    assertThat(count["description"]!!.asString().get()).isEqualTo("How many (minimum: 1.0)")
    assertThat(tags).doesNotContainKey("minItems")
    assertThat(tags["description"]!!.asString().get()).isEqualTo("(minItems: 2)")
    assertThat(properties["notes"]!!.asObject().get()).containsKey("minItems")
    // Claude rejects string length limits and formats outside a short list.
    assertThat(code.keys).containsNoneOf("minLength", "maxLength", "format")
    assertThat(code["description"]!!.asString().get())
      .isEqualTo("(format: iata, minLength: 2, maxLength: 3)")
    assertThat(properties["when"]!!.asObject().get()["format"]!!.asString().get())
      .isEqualTo("date-time")
  }

  @Test
  fun toMessageCreateParams_allowsNullForNullableSchemas() {
    val schema =
      Schema(
        type = Type.OBJECT,
        properties =
          mapOf(
            "note" to Schema(type = Type.STRING, nullable = true),
            "size" to Schema(type = Type.STRING, enum = listOf("S", "L"), nullable = true),
            "value" to
              Schema(
                anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.INTEGER)),
                nullable = true,
              ),
            "owner" to
              Schema(
                type = Type.OBJECT,
                properties = mapOf("name" to Schema(type = Type.STRING)),
                nullable = true,
              ),
            "id" to Schema(type = Type.STRING, nullable = false),
          ),
      )

    val properties = outputSchema(schema)["properties"]!!.asObject().get()
    fun property(name: String) = properties[name]!!.asObject().get()
    fun strings(value: JsonValue?) = value!!.asArray().get().map { it.asString().orElse(null) }

    // Claude accepts `nullable` but ignores it, so the field could never be null.
    assertThat(property("note")).doesNotContainKey("nullable")
    assertThat(strings(property("note")["type"])).containsExactly("string", "null").inOrder()
    // Claude rejects an enum under a type list.
    assertThat(property("size")).doesNotContainKey("type")
    assertThat(strings(property("size")["enum"])).containsExactly("S", "L", null).inOrder()
    assertThat(property("value")["anyOf"]!!.asArray().get().last().asObject().get()["type"])
      .isEqualTo(JsonValue.from("null"))
    // A nullable object still forbids undeclared properties, which the API requires.
    assertThat(strings(property("owner")["type"])).containsExactly("object", "null").inOrder()
    assertThat(property("owner")["additionalProperties"]).isEqualTo(JsonValue.from(false))
    assertThat(property("id")).doesNotContainKey("nullable")
    assertThat(property("id")["type"]).isEqualTo(JsonValue.from("string"))
  }

  @Test
  fun toMessageCreateParams_sendsAThoughtFlaggedFunctionCallAsToolUse() {
    val call = FunctionCall(name = "get_weather", args = emptyMap(), id = "call-1")
    val request =
      LlmRequest(
        contents =
          listOf(
            userText("Hi"),
            Content(role = Role.MODEL, parts = listOf(Part(functionCall = call, thought = true))),
          )
      )

    val block = request.toParams().messages()[1].content().asBlockParams().single()

    assertThat(block.asToolUse().id()).isEqualTo("call-1")
  }

  private fun params(
    thinkingBudget: Int? = null,
    temperature: Float? = null,
    responseSchema: Schema? = null,
    effort: OutputConfig.Effort? = null,
  ): MessageCreateParams =
    LlmRequest(
        contents = listOf(userText("Hi")),
        config =
          GenerateContentConfig(
            thinkingConfig = thinkingBudget?.let { ThinkingConfig(thinkingBudget = it) },
            temperature = temperature,
            responseSchema = responseSchema,
          ),
      )
      .toMessageCreateParams(modelName = "claude-x", defaultMaxTokens = 8192, effort = effort)

  private fun outputSchema(schema: Schema): Map<String, JsonValue> =
    params(responseSchema = schema)
      .outputConfig()
      .get()
      .format()
      .get()
      .schema()
      ._additionalProperties()

  private fun LlmRequest.toParams(): MessageCreateParams =
    toMessageCreateParams(modelName = "claude-x", defaultMaxTokens = 8192, effort = null)

  private fun message(stopReason: String?): Message =
    jsonMapper()
      .readValue(
        """{"id":"msg_1","type":"message","role":"assistant","model":"claude-x",""" +
          """"content":[{"type":"text","text":"ok"}],""" +
          """"stop_reason":${stopReason?.let { "\"$it\"" } ?: "null"},"stop_sequence":null,""" +
          """"usage":{"input_tokens":3,"output_tokens":2}}""",
        Message::class.java,
      )

  private fun userText(text: String): Content = Content.fromText(Role.USER, text)

  private fun toolResult(
    response: Map<String, Any?>,
    vararg parts: FunctionResponsePart,
  ): ToolResultBlockParam {
    val result =
      FunctionResponse(name = "f", response = response, id = "call-1", parts = parts.toList())
    return LlmRequest(
        contents =
          listOf(Content(role = Role.USER, parts = listOf(Part(functionResponse = result))))
      )
      .toParams()
      .messages()
      .single()
      .content()
      .asBlockParams()
      .single()
      .asToolResult()
  }

  /** The blocks of this tool result, asserting it sends blocks rather than a plain string. */
  private fun ToolResultBlockParam.blocks(): List<ToolResultBlockParam.Content.Block> {
    assertWithMessage("tool_result content is blocks").that(content().get().isBlocks()).isTrue()
    return content().get().asBlocks()
  }

  private companion object {
    val DATA = byteArrayOf(1, 2, 3)
  }
}
