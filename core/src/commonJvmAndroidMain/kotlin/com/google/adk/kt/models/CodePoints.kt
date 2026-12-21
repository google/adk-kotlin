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

// Delegates to java.lang.Character.getType, which classifies a full code point (including the
// supplementary plane), so this matches the Unicode data the ADK Java port's sanitizer relies on.
internal actual fun isFormatCodePoint(codePoint: Int): Boolean =
  java.lang.Character.getType(codePoint) == java.lang.Character.FORMAT.toInt()
