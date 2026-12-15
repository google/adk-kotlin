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

package com.google.adk.kt.callbacks

import com.google.adk.kt.agents.CallbackContext

/** Callback executed when an unhandled exception escapes an agent's execution. */
internal interface OnAgentErrorCallback : Callback {
  /**
   * Invoked when the agent fails, before the error is re-raised. Notification-only: the error still
   * propagates unless this callback throws a cancellation or an [Error].
   *
   * @param callbackContext The context of the agent call that failed.
   * @param error The error that escaped the agent's execution.
   */
  suspend fun call(callbackContext: CallbackContext, error: Throwable)

  companion object {
    // Manual SAM factory: gradle's generated SAM conversion mangles suspend functional interfaces.
    operator fun invoke(
      block: suspend (callbackContext: CallbackContext, error: Throwable) -> Unit
    ): OnAgentErrorCallback =
      object : OnAgentErrorCallback {
        override suspend fun call(callbackContext: CallbackContext, error: Throwable) =
          block(callbackContext, error)
      }
  }
}
