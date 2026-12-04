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

package com.google.adk.kt.interop

import com.google.adk.kt.annotations.AdkJavaInteropApi

/**
 * Marks a [com.google.adk.kt.annotations.Tool] method returning a Reactive Streams
 * [org.reactivestreams.Publisher] (such as a Reactor `Mono` or RxJava `Single.toFlowable()`) as
 * single-result rather than streaming. The tool awaits at most one item (an empty publisher returns
 * `Unit`, `FunctionResponse` passes through, and other values wrap under
 * [com.google.adk.kt.tools.BaseTool.RESULT_KEY]), runs in both turn-based and live runs, and
 * persists its final [com.google.adk.kt.types.FunctionResponse] in session history. Emitting a
 * second item cancels the subscription and fails the call.
 */
@AdkJavaInteropApi
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class SingleResult
