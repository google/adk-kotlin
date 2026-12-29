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

import com.google.genai.kotlin.types.ClientOptions

/**
 * Android keeps `ktor-client-okhttp` `compileOnly` (apps using [Gemini] on Android are guided to
 * Firebase AI instead), so ADK leaves the GenAI SDK's default HTTP engine in place.
 */
internal actual fun defaultGenAiClientOptions(): ClientOptions? = null
