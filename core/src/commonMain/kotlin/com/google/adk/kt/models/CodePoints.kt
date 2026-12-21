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

/**
 * True when [codePoint] is a Unicode format character (general category `Cf`).
 *
 * [FileUriPolicy] uses this to strip format characters from the placeholder it shows for a denied
 * file part. A per-`Char` `CharCategory.FORMAT` check misses the ones outside the Basic
 * Multilingual Plane — most importantly the Tags block (U+E0000–U+E007F), an invisible
 * instruction-smuggling channel — because each half of a surrogate pair has category `SURROGATE`,
 * not `FORMAT`. This is a platform primitive because `commonMain` cannot call
 * `java.lang.Character.getType`; the JVM and Android actuals delegate to it, matching the parser
 * the ADK Java port uses.
 */
internal expect fun isFormatCodePoint(codePoint: Int): Boolean
