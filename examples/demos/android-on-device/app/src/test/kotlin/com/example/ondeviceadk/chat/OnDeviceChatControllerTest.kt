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

package com.example.ondeviceadk.chat

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceChatControllerTest {

  @Test
  fun isToolErrorResponse_detectsTopLevelAndWrappedErrors() {
    assertTrue(isToolErrorResponse(mapOf(FunctionTool.ERROR_KEY to "bad argument")))
    assertTrue(
      isToolErrorResponse(
        mapOf(BaseTool.RESULT_KEY to mapOf(FunctionTool.ERROR_KEY to "unknown property"))
      )
    )
    assertFalse(isToolErrorResponse(mapOf(BaseTool.RESULT_KEY to mapOf("battery_percent" to 80))))
    assertFalse(isToolErrorResponse(mapOf(BaseTool.RESULT_KEY to "ok")))
    assertFalse(isToolErrorResponse(emptyMap()))
  }
}
