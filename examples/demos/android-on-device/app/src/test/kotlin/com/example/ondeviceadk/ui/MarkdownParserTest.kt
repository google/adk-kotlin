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

package com.example.ondeviceadk.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownParserTest {

  @Test
  fun parseMarkdownBlocks_handlesHeadingsListsCodeAndParagraphs() {
    val input =
      """
      ## Device Summary
      Here is your **status**:

      - Battery: `82%`
      - Model: Pixel 11

      1. First step
      2. Second step

      ```kotlin
      val ok = true
      ```
      """
        .trimIndent()

    val blocks = parseMarkdownBlocks(input)
    assertEquals(
      listOf(
        MarkdownBlock.Heading(2, "Device Summary"),
        MarkdownBlock.Paragraph("Here is your **status**:"),
        MarkdownBlock.BulletItem("Battery: `82%`", indentLevel = 0),
        MarkdownBlock.BulletItem("Model: Pixel 11", indentLevel = 0),
        MarkdownBlock.NumberedItem("1", "First step", indentLevel = 0),
        MarkdownBlock.NumberedItem("2", "Second step", indentLevel = 0),
        MarkdownBlock.CodeBlock("kotlin", "val ok = true"),
      ),
      blocks,
    )
  }

  @Test
  fun parseMarkdownBlocks_handlesUnclosedStreamingCodeFence() {
    val blocks = parseMarkdownBlocks("```json\n{\"battery\": 80}")
    assertEquals(listOf(MarkdownBlock.CodeBlock("json", "{\"battery\": 80}")), blocks)
  }

  @Test
  fun parseInlineTokens_parsesFormattingAndPreservesSnakeCase() {
    val tokens =
      parseInlineTokens(
        "Called `get_battery_status` and get_device_info: **82%** (*charging*) ~~old~~ [ADK](https://example.com)"
      )
    assertEquals(
      listOf(
        InlineToken.Plain("Called "),
        InlineToken.Code("get_battery_status"),
        InlineToken.Plain(" and get_device_info: "),
        InlineToken.Bold("82%"),
        InlineToken.Plain(" ("),
        InlineToken.Italic("charging"),
        InlineToken.Plain(") "),
        InlineToken.Strike("old"),
        InlineToken.Plain(" "),
        InlineToken.Link("ADK", "https://example.com"),
      ),
      tokens,
    )
  }

  @Test
  fun parseInlineTokens_handlesUnclosedStreamingBoldGracefully() {
    val tokens = parseInlineTokens("Battery is **82")
    assertEquals(listOf(InlineToken.Plain("Battery is **82")), tokens)
  }
}
