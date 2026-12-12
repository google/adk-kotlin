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

package com.google.adk.kt.types

import com.google.adk.kt.annotations.AdkJavaInteropApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

class GroundingMetadataTest {
  private val flaggingUri =
    GroundingMetadataSourceFlaggingUri(flagContentUri = "https://flag/1", sourceId = "places/1")

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun toBuilder_matchesCopy() {
    val metadata =
      GroundingMetadata(
        imageSearchQueries = listOf("image"),
        groundingChunks = listOf(GroundingChunk(web = GroundingChunkWeb(title = "atlas"))),
        groundingSupports = listOf(GroundingSupport(groundingChunkIndices = listOf(0))),
        webSearchQueries = listOf("web"),
        retrievalQueries = listOf("retrieval"),
        searchEntryPoint = SearchEntryPoint(renderedContent = "<div/>"),
        retrievalMetadata = RetrievalMetadata(googleSearchDynamicRetrievalScore = 0.5f),
        googleMapsWidgetContextToken = "widget-token",
        sourceFlaggingUris = listOf(flaggingUri),
      )

    assertEquals(metadata.copy(), metadata.toBuilder().build())
    assertEquals(
      metadata.copy(googleMapsWidgetContextToken = null),
      metadata.toBuilder().googleMapsWidgetContextToken(null).build(),
    )
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_unset_matchesTheConstructorDefaults() {
    assertEquals(GroundingMetadata(), GroundingMetadata.builder().build())
  }

  @Test
  fun decode_snakeCaseMapsFields_readsBoth() {
    val metadata =
      Json.decodeFromString(
        GroundingMetadata.serializer(),
        """
        {
          "google_maps_widget_context_token": "widget-token",
          "source_flagging_uris": [{"flag_content_uri": "https://flag/1", "source_id": "places/1"}]
        }
        """,
      )

    assertEquals(
      GroundingMetadata(
        googleMapsWidgetContextToken = "widget-token",
        sourceFlaggingUris = listOf(flaggingUri),
      ),
      metadata,
    )
  }
}
