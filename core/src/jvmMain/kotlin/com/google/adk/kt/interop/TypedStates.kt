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

import com.fasterxml.jackson.core.type.TypeReference
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.agents.decodeStateValue
import com.google.adk.kt.agents.encodeStateValue
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalWorkflowApi

/**
 * Reads and writes typed session state from Java, as Kotlin's `getState` and `setState` do. Jackson
 * writes a value as JSON and reads it back into the requested type, as for a Java `FunctionNode`
 * port, so a record or POJO reads back as itself live and after a persistent session service
 * reloads the session:
 * ```java
 * TypedStates.set(ctx, "order", new Order("o-1", 3));
 * Order order = TypedStates.get(ctx, "order", Order.class);
 * ```
 */
@AdkJavaInteropApi
@ExperimentalWorkflowApi
object TypedStates {
  /**
   * Returns the state value under [key] read as [type], or `null` if there is none.
   *
   * @throws IllegalArgumentException if the value does not convert to [type].
   */
  @JvmStatic
  @Suppress("UNCHECKED_CAST") // Class.cast would reject a boxed value for a primitive class.
  fun <T : Any> get(context: ReadonlyContext, key: String, type: Class<T>): T? =
    decodeStateValue(context.state[key], key, type.kotlin) { javaStateReader<T>(type, key) } as T?

  /** Like [get] with a class, for a generic type such as `List<String>`. */
  @JvmStatic
  @Suppress("UNCHECKED_CAST")
  fun <T : Any> get(context: ReadonlyContext, key: String, type: TypeReference<T>): T? =
    decodeStateValue(context.state[key], key, javaRawClass(type)) { javaStateReader<T>(type, key) }
      as T?

  /**
   * Stores [value] under [key] as Jackson writes it, so [get] reads it back as its class. A typed
   * credential is stored as it is, so output that redacts secrets still hides it, and may not sit
   * inside another value.
   *
   * @throws IllegalArgumentException if Jackson cannot write [value], it holds a non-finite number
   *   or a credential inside it, or as [Context.updateState] does under a state schema.
   */
  @JvmStatic
  fun set(context: Context, key: String, value: Any) {
    val stored = encodeStateValue(value, key) { what -> encodeJavaStateValue(value, what) }
    context.updateState(key, stored)
  }
}
