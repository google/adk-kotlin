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

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal sealed interface MarkdownBlock {
  data class Heading(val level: Int, val text: String) : MarkdownBlock

  data class Paragraph(val text: String) : MarkdownBlock

  data class BulletItem(val text: String, val indentLevel: Int = 0) : MarkdownBlock

  data class NumberedItem(val number: String, val text: String, val indentLevel: Int = 0) :
    MarkdownBlock

  data class BlockQuote(val text: String) : MarkdownBlock

  data class CodeBlock(val language: String?, val code: String) : MarkdownBlock

  data object Divider : MarkdownBlock
}

internal sealed interface InlineToken {
  data class Plain(val text: String) : InlineToken

  data class Bold(val text: String) : InlineToken

  data class Italic(val text: String) : InlineToken

  data class BoldItalic(val text: String) : InlineToken

  data class Strike(val text: String) : InlineToken

  data class Code(val text: String) : InlineToken

  data class Link(val label: String, val url: String) : InlineToken
}

private val HEADING_REGEX = Regex("^(#{1,6})\\s+(.+)$")
private val BULLET_REGEX = Regex("^(\\s*)[-*+•]\\s+(.+)$")
private val NUMBERED_REGEX = Regex("^(\\s*)(\\d+)\\.\\s+(.+)$")
private val DIVIDER_REGEX = Regex("^\\s*([-*_])\\1{2,}\\s*$")

/**
 * Parses a Markdown string into renderable blocks. Tolerates incomplete/streaming Markdown (e.g.,
 * an unclosed fenced code block while tokens are still arriving).
 */
internal fun parseMarkdownBlocks(markdown: String): List<MarkdownBlock> {
  val blocks = mutableListOf<MarkdownBlock>()
  val lines = markdown.replace("\r\n", "\n").split("\n")
  val paragraphLines = mutableListOf<String>()

  fun flushParagraph() {
    if (paragraphLines.isNotEmpty()) {
      blocks.add(MarkdownBlock.Paragraph(paragraphLines.joinToString("\n")))
      paragraphLines.clear()
    }
  }

  var i = 0
  while (i < lines.size) {
    val line = lines[i]
    val trimmed = line.trim()

    if (trimmed.startsWith("```")) {
      flushParagraph()
      val language = trimmed.removePrefix("```").trim().ifEmpty { null }
      val codeLines = mutableListOf<String>()
      i += 1
      while (i < lines.size && !lines[i].trim().startsWith("```")) {
        codeLines.add(lines[i])
        i += 1
      }
      blocks.add(MarkdownBlock.CodeBlock(language = language, code = codeLines.joinToString("\n")))
      i += 1
      continue
    }

    if (trimmed.isEmpty()) {
      flushParagraph()
      i += 1
      continue
    }

    if (DIVIDER_REGEX.matches(line)) {
      flushParagraph()
      blocks.add(MarkdownBlock.Divider)
      i += 1
      continue
    }

    HEADING_REGEX.matchEntire(trimmed)?.let { match ->
      flushParagraph()
      blocks.add(MarkdownBlock.Heading(level = match.groupValues[1].length, text = match.groupValues[2].trim()))
      i += 1
      continue
    }

    if (trimmed.startsWith(">")) {
      flushParagraph()
      val quoteLines = mutableListOf<String>()
      while (i < lines.size && lines[i].trim().startsWith(">")) {
        quoteLines.add(lines[i].trim().removePrefix(">").trimStart())
        i += 1
      }
      blocks.add(MarkdownBlock.BlockQuote(quoteLines.joinToString("\n")))
      continue
    }

    BULLET_REGEX.matchEntire(line)?.let { match ->
      flushParagraph()
      val indent = (match.groupValues[1].length / 2).coerceAtMost(3)
      blocks.add(MarkdownBlock.BulletItem(text = match.groupValues[2].trim(), indentLevel = indent))
      i += 1
      continue
    }

    NUMBERED_REGEX.matchEntire(line)?.let { match ->
      flushParagraph()
      val indent = (match.groupValues[1].length / 2).coerceAtMost(3)
      blocks.add(
        MarkdownBlock.NumberedItem(
          number = match.groupValues[2],
          text = match.groupValues[3].trim(),
          indentLevel = indent,
        )
      )
      i += 1
      continue
    }

    paragraphLines.add(line)
    i += 1
  }

  flushParagraph()
  return blocks
}

/**
 * Parses inline Markdown spans (`**bold**`, `*italic*`, `***bold italic***`, `~~strike~~`,
 * `` `code` ``, `[label](url)`). Unclosed markers fall back to plain text so partial streaming
 * output renders cleanly.
 */
internal fun parseInlineTokens(text: String): List<InlineToken> {
  val tokens = mutableListOf<InlineToken>()
  val plain = StringBuilder()

  fun flushPlain() {
    if (plain.isNotEmpty()) {
      tokens.add(InlineToken.Plain(plain.toString()))
      plain.setLength(0)
    }
  }

  var i = 0
  val n = text.length
  while (i < n) {
    // Inline code: `...`
    if (text[i] == '`') {
      val close = text.indexOf('`', i + 1)
      if (close > i + 1) {
        flushPlain()
        tokens.add(InlineToken.Code(text.substring(i + 1, close)))
        i = close + 1
        continue
      }
    }

    // Link: [label](url)
    if (text[i] == '[') {
      val closeBracket = text.indexOf(']', i + 1)
      if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
        val closeParen = text.indexOf(')', closeBracket + 2)
        if (closeParen > closeBracket + 2) {
          flushPlain()
          tokens.add(
            InlineToken.Link(
              label = text.substring(i + 1, closeBracket),
              url = text.substring(closeBracket + 2, closeParen),
            )
          )
          i = closeParen + 1
          continue
        }
      }
    }

    // Bold + italic: ***...***
    if (text.startsWith("***", i)) {
      val close = text.indexOf("***", i + 3)
      if (close > i + 3) {
        flushPlain()
        tokens.add(InlineToken.BoldItalic(text.substring(i + 3, close)))
        i = close + 3
        continue
      }
    }

    // Bold: **...** or __...__
    if (text.startsWith("**", i) || text.startsWith("__", i)) {
      val delim = text.substring(i, i + 2)
      val close = text.indexOf(delim, i + 2)
      if (close > i + 2) {
        flushPlain()
        tokens.add(InlineToken.Bold(text.substring(i + 2, close)))
        i = close + 2
        continue
      }
    }

    // Strikethrough: ~~...~~
    if (text.startsWith("~~", i)) {
      val close = text.indexOf("~~", i + 2)
      if (close > i + 2) {
        flushPlain()
        tokens.add(InlineToken.Strike(text.substring(i + 2, close)))
        i = close + 2
        continue
      }
    }

    // Italic: *...* or _..._ (avoid breaking snake_case words like get_battery_status)
    if (text[i] == '*' || (text[i] == '_' && (i == 0 || !text[i - 1].isLetterOrDigit()))) {
      val delim = text[i]
      val close = findClosingSingleDelimiter(text, i + 1, delim)
      if (close > i + 1) {
        flushPlain()
        tokens.add(InlineToken.Italic(text.substring(i + 1, close)))
        i = close + 1
        continue
      }
    }

    plain.append(text[i])
    i += 1
  }

  flushPlain()
  return tokens
}

private fun findClosingSingleDelimiter(text: String, start: Int, delim: Char): Int {
  var idx = start
  while (idx < text.length) {
    if (text[idx] == delim) {
      val prevOk = idx > start && !text[idx - 1].isWhitespace()
      val nextOk =
        if (delim == '_') idx + 1 >= text.length || !text[idx + 1].isLetterOrDigit() else true
      val notDouble = idx + 1 >= text.length || text[idx + 1] != delim
      if (prevOk && nextOk && notDouble) return idx
    }
    idx += 1
  }
  return -1
}

@Composable
fun MarkdownText(
  markdown: String,
  modifier: Modifier = Modifier,
  style: TextStyle = MaterialTheme.typography.bodyLarge,
  color: Color = MaterialTheme.colorScheme.onSurface,
) {
  val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
  val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
  val codeColor = MaterialTheme.colorScheme.onSurface
  val linkColor = MaterialTheme.colorScheme.primary
  val quoteBarColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
  val quoteTextColor = MaterialTheme.colorScheme.onSurfaceVariant

  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
    blocks.forEach { block ->
      when (block) {
        is MarkdownBlock.Heading -> {
          val headingStyle =
            when (block.level) {
              1 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
              2 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
              else -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
            }
          Text(
            text = buildInlineAnnotatedString(block.text, codeBg, codeColor, linkColor),
            style = headingStyle,
            color = color,
          )
        }

        is MarkdownBlock.Paragraph -> {
          Text(
            text = buildInlineAnnotatedString(block.text, codeBg, codeColor, linkColor),
            style = style,
            color = color,
          )
        }

        is MarkdownBlock.BulletItem -> {
          Row(modifier = Modifier.padding(start = (block.indentLevel * 14).dp)) {
            Text(text = "•", style = style, color = color)
            Spacer(Modifier.width(8.dp))
            Text(
              text = buildInlineAnnotatedString(block.text, codeBg, codeColor, linkColor),
              style = style,
              color = color,
            )
          }
        }

        is MarkdownBlock.NumberedItem -> {
          Row(modifier = Modifier.padding(start = (block.indentLevel * 14).dp)) {
            Text(
              text = "${block.number}.",
              style = style.copy(fontWeight = FontWeight.Medium),
              color = color,
            )
            Spacer(Modifier.width(6.dp))
            Text(
              text = buildInlineAnnotatedString(block.text, codeBg, codeColor, linkColor),
              style = style,
              color = color,
            )
          }
        }

        is MarkdownBlock.BlockQuote -> {
          Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
              modifier =
                Modifier.width(3.dp)
                  .fillMaxHeight()
                  .background(quoteBarColor, RoundedCornerShape(2.dp))
            )
            Spacer(Modifier.width(10.dp))
            Text(
              text = buildInlineAnnotatedString(block.text, codeBg, codeColor, linkColor),
              style = style.copy(fontStyle = FontStyle.Italic),
              color = quoteTextColor,
            )
          }
        }

        is MarkdownBlock.CodeBlock -> {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = codeBg,
          ) {
            Column(Modifier.padding(10.dp)) {
              if (!block.language.isNullOrBlank()) {
                Text(
                  text = block.language,
                  style =
                    MaterialTheme.typography.labelSmall.copy(
                      fontFamily = FontFamily.Monospace,
                      fontWeight = FontWeight.SemiBold,
                    ),
                  color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(4.dp))
              }
              Text(
                text = block.code,
                style =
                  MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                  ),
                color = codeColor,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
              )
            }
          }
        }

        MarkdownBlock.Divider -> {
          HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
          )
        }
      }
    }
  }
}

private fun buildInlineAnnotatedString(
  text: String,
  codeBg: Color,
  codeColor: Color,
  linkColor: Color,
): AnnotatedString = buildAnnotatedString {
  for (token in parseInlineTokens(text)) {
    when (token) {
      is InlineToken.Plain -> append(token.text)
      is InlineToken.Bold ->
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(token.text) }
      is InlineToken.Italic ->
        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(token.text) }
      is InlineToken.BoldItalic ->
        withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
          append(token.text)
        }
      is InlineToken.Strike ->
        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(token.text) }
      is InlineToken.Code ->
        withStyle(
          SpanStyle(
            fontFamily = FontFamily.Monospace,
            background = codeBg,
            color = codeColor,
            fontSize = 13.sp,
          )
        ) {
          append(" ${token.text} ")
        }
      is InlineToken.Link ->
        withStyle(
          SpanStyle(
            color = linkColor,
            textDecoration = TextDecoration.Underline,
            fontWeight = FontWeight.Medium,
          )
        ) {
          append(token.label)
        }
    }
  }
}
