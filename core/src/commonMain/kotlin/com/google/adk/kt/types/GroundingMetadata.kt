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
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/** Metadata returned to client when grounding is enabled. */
@Serializable
data class GroundingMetadata
@JvmOverloads
constructor(
  /** The image search queries used to retrieve grounding sources. */
  @JsonNames("image_search_queries") val imageSearchQueries: List<String>? = null,
  /** The cited source chunks that ground the response. */
  @JsonNames("grounding_chunks") val groundingChunks: List<GroundingChunk>? = null,
  /** Maps response segments to the grounding chunks that support them. */
  @JsonNames("grounding_supports") val groundingSupports: List<GroundingSupport>? = null,
  /** The web search queries used to retrieve grounding sources. */
  @JsonNames("web_search_queries") val webSearchQueries: List<String>? = null,
  /** The retrieval queries used to retrieve grounding sources. */
  @JsonNames("retrieval_queries") val retrievalQueries: List<String>? = null,
  /** The Google Search entry point for rendering search suggestions. */
  @JsonNames("search_entry_point") val searchEntryPoint: SearchEntryPoint? = null,
  /** Metadata about the retrieval step. */
  @JsonNames("retrieval_metadata") val retrievalMetadata: RetrievalMetadata? = null,
  /**
   * A token for rendering a Google Maps widget that shows the places the response cites. Set only
   * for Google Maps grounding that asked for it with [GoogleMaps.enableWidget]. The API is
   * deprecating this widget, so the token may be absent.
   */
  @JsonNames("google_maps_widget_context_token") val googleMapsWidgetContextToken: String? = null,
  /** URIs for flagging a Google Maps place or review as inappropriate, set only on Vertex AI. */
  @JsonNames("source_flagging_uris")
  val sourceFlaggingUris: List<GroundingMetadataSourceFlaggingUri>? = null,
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .imageSearchQueries(imageSearchQueries)
      .groundingChunks(groundingChunks)
      .groundingSupports(groundingSupports)
      .webSearchQueries(webSearchQueries)
      .retrievalQueries(retrievalQueries)
      .searchEntryPoint(searchEntryPoint)
      .retrievalMetadata(retrievalMetadata)
      .googleMapsWidgetContextToken(googleMapsWidgetContextToken)
      .sourceFlaggingUris(sourceFlaggingUris)

  /**
   * Fluent builder for [GroundingMetadata], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var imageSearchQueries: List<String>? = null
    private var groundingChunks: List<GroundingChunk>? = null
    private var groundingSupports: List<GroundingSupport>? = null
    private var webSearchQueries: List<String>? = null
    private var retrievalQueries: List<String>? = null
    private var searchEntryPoint: SearchEntryPoint? = null
    private var retrievalMetadata: RetrievalMetadata? = null
    private var googleMapsWidgetContextToken: String? = null
    private var sourceFlaggingUris: List<GroundingMetadataSourceFlaggingUri>? = null

    fun imageSearchQueries(imageSearchQueries: List<String>?): Builder = apply {
      this.imageSearchQueries = imageSearchQueries
    }

    fun groundingChunks(groundingChunks: List<GroundingChunk>?): Builder = apply {
      this.groundingChunks = groundingChunks
    }

    fun groundingSupports(groundingSupports: List<GroundingSupport>?): Builder = apply {
      this.groundingSupports = groundingSupports
    }

    fun webSearchQueries(webSearchQueries: List<String>?): Builder = apply {
      this.webSearchQueries = webSearchQueries
    }

    fun retrievalQueries(retrievalQueries: List<String>?): Builder = apply {
      this.retrievalQueries = retrievalQueries
    }

    fun searchEntryPoint(searchEntryPoint: SearchEntryPoint?): Builder = apply {
      this.searchEntryPoint = searchEntryPoint
    }

    fun retrievalMetadata(retrievalMetadata: RetrievalMetadata?): Builder = apply {
      this.retrievalMetadata = retrievalMetadata
    }

    fun googleMapsWidgetContextToken(googleMapsWidgetContextToken: String?): Builder = apply {
      this.googleMapsWidgetContextToken = googleMapsWidgetContextToken
    }

    fun sourceFlaggingUris(sourceFlaggingUris: List<GroundingMetadataSourceFlaggingUri>?): Builder =
      apply {
        this.sourceFlaggingUris = sourceFlaggingUris
      }

    fun build(): GroundingMetadata =
      GroundingMetadata(
        imageSearchQueries = imageSearchQueries,
        groundingChunks = groundingChunks,
        groundingSupports = groundingSupports,
        webSearchQueries = webSearchQueries,
        retrievalQueries = retrievalQueries,
        searchEntryPoint = searchEntryPoint,
        retrievalMetadata = retrievalMetadata,
        googleMapsWidgetContextToken = googleMapsWidgetContextToken,
        sourceFlaggingUris = sourceFlaggingUris,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
