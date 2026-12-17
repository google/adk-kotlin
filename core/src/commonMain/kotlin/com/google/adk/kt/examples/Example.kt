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

package com.google.adk.kt.examples

import com.google.adk.kt.types.Content
import kotlinx.serialization.Serializable

/**
 * A few-shot example: a user turn and the turns that should follow it.
 *
 * @property input The user turn of the example.
 * @property output The expected turns after [input], such as model replies, function calls and
 *   function responses.
 */
@Serializable data class Example(val input: Content, val output: List<Content>)
