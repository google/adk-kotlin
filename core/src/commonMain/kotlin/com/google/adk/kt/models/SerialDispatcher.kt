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

package com.google.adk.kt.models

import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher

/**
 * A dispatcher that runs one coroutine at a time on [context]'s dispatcher, or on a single thread
 * of the default one when it has none, one that cannot be limited, or one that may resume a
 * coroutine in place, such as a direct or an immediate main dispatcher.
 */
internal fun serialDispatcherFor(context: CoroutineContext): CoroutineDispatcher {
  val dispatcher = context[ContinuationInterceptor] as? CoroutineDispatcher
  // One resuming in place (Unconfined, Main.immediate) would re-enter its caller inside a cancel.
  if (dispatcher == null || !dispatcher.isDispatchNeeded(context) || dispatcher.isImmediateMain()) {
    return Dispatchers.Default.limitedParallelism(1)
  }
  return try {
    dispatcher.limitedParallelism(1)
  } catch (e: UnsupportedOperationException) {
    Dispatchers.Default.limitedParallelism(1)
  }
}

/** Whether this is an immediate main dispatcher, which is immediate only on its own thread. */
private fun CoroutineDispatcher.isImmediateMain(): Boolean =
  this is MainCoroutineDispatcher &&
    try {
      immediate === this
    } catch (e: UnsupportedOperationException) {
      false
    }
