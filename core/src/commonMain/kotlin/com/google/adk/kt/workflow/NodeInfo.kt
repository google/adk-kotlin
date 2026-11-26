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

package com.google.adk.kt.workflow

import com.google.adk.kt.annotations.AdkJavaInteropApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonNames

// BEGIN_GENERATED_CODE: NodeInfo
// Do not edit, code generation overwrites it.
/**
 * Identifies the workflow-node activation that emitted an [com.google.adk.kt.events.Event]; `null`
 * outside a workflow.
 *
 * @property path The emitting node's path. Segments are `/`-separated and each is `name@runId`, so
 *   a node of workflow `wf` reads `wf@1/a@1`. An empty path denotes the workflow's top-level node.
 * @property outputFor The node paths this event's output counts for within its invocation: the
 *   emitter's own path, then each ancestor linked to it by `useAsOutput` (a `runNode` caller, or
 *   the workflow of a terminal node). Set on an event carrying the node's output, in `output` or as
 *   message-as-output content.
 * @property messageAsOutput When true, this event's output is a message: its `content` when
 *   `output` is null, or its `output` when that holds a [com.google.adk.kt.types.Content], which a
 *   stored session holds as its JSON form. On a final event with `content` and a non-message
 *   `output`, the live run uses `output` while the emitted event drops `output`, so resume reads
 *   `content`.
 */
@Serializable
data class NodeInfo
@JvmOverloads
constructor(
  val path: String = "",
  @JsonNames("output_for") val outputFor: List<String>? = null,
  @JsonNames("message_as_output") val messageAsOutput: Boolean = false,
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder().path(path).outputFor(outputFor).messageAsOutput(messageAsOutput)

  // END_GENERATED_CODE: NodeInfo

  /**
   * The emitting node's name: the last segment of [path] without its run ID, such as `a` for
   * `wf@1/a@2`, or null when [path] is empty. Mirrors ADK Python's `NodeInfo.name`, which returns
   * an empty string instead of null.
   */
  val name: String?
    get() = if (path.isEmpty()) null else path.substringAfterLast('/').substringBeforeLast('@')

  /**
   * The emitting node's run ID: the part of [path]'s last segment after `@`, such as `2` for
   * `wf@1/a@2`, or null when the segment has none. Mirrors ADK Python's `NodeInfo.run_id`, which
   * returns an empty string instead of null.
   */
  val runId: String?
    get() = runIdOf(path.substringAfterLast('/'))

  /**
   * The run ID of the emitting node's parent: the part of [path]'s second-to-last segment after
   * `@`, such as `1` for `wf@1/a@2`. Returns null when [path] has no parent segment or the segment
   * has no run ID. Mirrors ADK Python's `NodeInfo.parent_run_id`.
   */
  val parentRunId: String?
    get() {
      val segments = path.split('/')
      return segments.getOrNull(segments.size - 2)?.let(::runIdOf)
    }

  // BEGIN_GENERATED_CODE: NodeInfo_Builder
  // Do not edit, code generation overwrites it.
  /**
   * Fluent builder for [NodeInfo], provided primarily for Java callers. Any property left unset
   * falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var path: String = ""
    private var outputFor: List<String>? = null
    private var messageAsOutput: Boolean = false

    fun path(path: String): Builder = apply { this.path = path }

    fun outputFor(outputFor: List<String>?): Builder = apply { this.outputFor = outputFor }

    fun messageAsOutput(messageAsOutput: Boolean): Builder = apply {
      this.messageAsOutput = messageAsOutput
    }

    fun build(): NodeInfo =
      NodeInfo(path = path, outputFor = outputFor, messageAsOutput = messageAsOutput)
    // END_GENERATED_CODE: NodeInfo_Builder
  }

  // BEGIN_GENERATED_CODE: NodeInfo_Companion
  // Do not edit, code generation overwrites it.
  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
    // END_GENERATED_CODE: NodeInfo_Companion
  }
}

/** Returns the run ID after the `@` in a [NodeInfo.path] segment, or null when it has no `@`. */
private fun runIdOf(segment: String): String? =
  if ('@' in segment) segment.substringAfterLast('@') else null

/**
 * Decodes an all-empty [NodeInfo] to `null`, matching adk-go. adk-python declares the field
 * non-optional and writes it on every event, so a foreign session would otherwise decode a non-null
 * [NodeInfo] on non-workflow events and break the `null` outside a workflow invariant. Encoding
 * writes `null` as a JSON null and a non-null value through the delegate.
 */
internal object NodeInfoNullIfEmptySerializer : KSerializer<NodeInfo?> {
  private val delegate: KSerializer<NodeInfo?> = NodeInfo.serializer().nullable
  override val descriptor: SerialDescriptor = delegate.descriptor

  override fun serialize(encoder: Encoder, value: NodeInfo?) {
    delegate.serialize(encoder, value)
  }

  override fun deserialize(decoder: Decoder): NodeInfo? =
    delegate.deserialize(decoder)?.takeUnless {
      it.path.isEmpty() && it.outputFor.isNullOrEmpty() && !it.messageAsOutput
    }
}
