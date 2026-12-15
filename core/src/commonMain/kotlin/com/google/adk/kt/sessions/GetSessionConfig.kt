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

package com.google.adk.kt.sessions

import com.google.adk.kt.annotations.AdkJavaInteropApi
import kotlin.jvm.JvmStatic
import kotlin.time.Instant

/**
 * Configuration for getting a session.
 *
 * @property numRecentEvents Maximum number of most recent events to return, or `null` to return all
 *   events.
 * @property afterTimestamp Only return events at or after this timestamp, or `null` to return
 *   events from any time.
 * @throws IllegalArgumentException if [numRecentEvents] is negative.
 */
data class GetSessionConfig(val numRecentEvents: Int? = null, val afterTimestamp: Instant? = null) {
  init {
    require(numRecentEvents == null || numRecentEvents >= 0) {
      "numRecentEvents must be greater than or equal to 0."
    }
  }

  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder().numRecentEvents(numRecentEvents).afterTimestamp(afterTimestamp)

  /**
   * Fluent builder for [GetSessionConfig], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var numRecentEvents: Int? = null
    private var afterTimestamp: Instant? = null

    fun numRecentEvents(numRecentEvents: Int?): Builder = apply {
      this.numRecentEvents = numRecentEvents
    }

    fun afterTimestamp(afterTimestamp: Instant?): Builder = apply {
      this.afterTimestamp = afterTimestamp
    }

    fun build(): GetSessionConfig =
      GetSessionConfig(numRecentEvents = numRecentEvents, afterTimestamp = afterTimestamp)
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
