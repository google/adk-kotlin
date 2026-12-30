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

package com.google.adk.firebase.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Retrieval
import com.google.adk.kt.types.Tool
import com.google.common.truth.Truth.assertThat
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.Tool as FirebaseTool
import kotlin.test.assertFailsWith
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversionsRobolectricTest {

  private fun warnings(): List<String> =
    ShadowLog.getLogsForTag("Conversions").filter { it.type == Log.WARN }.map { it.msg }

  private fun FirebaseTool.declaredField(name: String): Any? =
    FirebaseTool::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_imagePart_encodesPngWithMetadataAndAlpha() {
    val conversions = Conversions()
    val opaquePixel = Color.argb(0xFF, 0x12, 0x34, 0x56)
    val transparentPixel = Color.argb(0x00, 0x00, 0x00, 0x00)
    val bitmap =
      Bitmap.createBitmap(intArrayOf(opaquePixel, transparentPixel), 2, 1, Bitmap.Config.ARGB_8888)
    var decoded: Bitmap? = null
    try {
      val imagePart =
        ImagePart.createWithThinking(
          bitmap,
          "chart.png",
          isThought = true,
          thoughtSignature = "AQID",
        )

      val adkPart = conversions.toAdkPart(imagePart)

      assertThat(adkPart.thought).isTrue()
      assertThat(adkPart.thoughtSignature).isEqualTo(byteArrayOf(1, 2, 3))
      val blob = checkNotNull(adkPart.inlineData)
      assertThat(blob.mimeType).isEqualTo("image/png")
      assertThat(blob.displayName).isEqualTo("chart.png")
      val bytes = checkNotNull(blob.data)
      assertThat(bytes.copyOfRange(0, 8))
        .isEqualTo(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

      decoded = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
      assertThat(decoded.width).isEqualTo(2)
      assertThat(decoded.height).isEqualTo(1)
      assertThat(decoded.getPixel(0, 0)).isEqualTo(opaquePixel)
      assertThat(Color.alpha(decoded.getPixel(1, 0))).isEqualTo(0)
    } finally {
      bitmap.recycle()
      decoded?.recycle()
    }
  }

  @Test
  fun toFirebasePart_convertedImageBlob_replaysAsInlineDataPart() {
    val conversions = Conversions()
    val bitmap =
      Bitmap.createBitmap(
        intArrayOf(Color.argb(0xFF, 0xAB, 0xCD, 0xEF)),
        1,
        1,
        Bitmap.Config.ARGB_8888,
      )
    try {
      val adkPart = conversions.toAdkPart(ImagePart(bitmap, "photo.png"))
      val replayed = conversions.toFirebasePart(adkPart)

      assertThat(replayed).isInstanceOf(InlineDataPart::class.java)
      val inlineDataPart = replayed as InlineDataPart
      assertThat(inlineDataPart.mimeType).isEqualTo("image/png")
      assertThat(inlineDataPart.displayName).isEqualTo("photo.png")
      assertThat(inlineDataPart.inlineData).isEqualTo(adkPart.inlineData?.data)
      assertThat(inlineDataPart.isThought).isFalse()
      assertThat(inlineDataPart.thoughtSignature).isNull()
    } finally {
      bitmap.recycle()
    }
  }

  @Test
  fun toAdkPart_imagePart_realRecycledBitmap_throwsIllegalStateException() {
    val conversions = Conversions()
    val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    bitmap.recycle()

    assertFailsWith<IllegalStateException> { conversions.toAdkPart(ImagePart(bitmap)) }
  }

  @Test
  fun toFirebaseTools_retrievalAlone_logsWarningAndReturnsEmpty() {
    val conversions = Conversions()
    ShadowLog.clear()

    val result = conversions.toFirebaseTools(Tool(retrieval = Retrieval()))

    assertThat(result).isEmpty()
    assertThat(warnings()).containsExactly("Retrieval tool is not supported in Firebase")
  }

  @Test
  fun toFirebaseTools_retrievalWithFunctionDeclarations_logsWarningAndKeepsFunctions() {
    val conversions = Conversions()
    val declaration = FunctionDeclaration(name = "get_weather", description = "Gets weather")
    ShadowLog.clear()

    val result =
      conversions.toFirebaseTools(
        Tool(retrieval = Retrieval(), functionDeclarations = listOf(declaration))
      )

    assertThat(result).hasSize(1)
    val declarations = result.single().declaredField("functionDeclarations") as List<*>
    assertThat(declarations).hasSize(1)
    assertThat(warnings()).containsExactly("Retrieval tool is not supported in Firebase")
  }
}
