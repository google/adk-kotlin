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

@file:OptIn(ExperimentalWorkflowApi::class)

package com.google.adk.kt.examples.workflow

import com.google.adk.kt.agents.Context
import com.google.adk.kt.annotations.ExperimentalWorkflowApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

/**
 * Stores and reads typed values in session state: a function node stores an order with
 * `Context.setState`, a custom node reads it with `Context.getState` and stores a shipment, and a
 * last function node reads both. State keeps each value's JSON form, so the reads also work after a
 * persistent session service reloads the session.
 */
object TypedStateWorkflow {

  /** Builds the workflow. It calls no model. */
  fun create(): Workflow = workflow("typed_state") { chain(Start, takeOrder, ShipOrder, summarize) }

  /** Parses an order such as "3 apple, 1 pear" into an [Order] and stores it in state. */
  private val takeOrder =
    node<String, String>("take_order") { context, text ->
      // START hands the first node the user's message, which a String input receives as text.
      val items = text.split(",").filter { it.isNotBlank() }.map(::parseItem)
      require(items.isNotEmpty()) { ORDER_FORMAT }
      context.setState("order", Order(id = "order-1", items = items))
      "Took an order of ${items.size} items."
    }

  /** Parses one item such as "3 apple" into a [LineItem]. */
  private fun parseItem(item: String): LineItem {
    val parts = item.trim().split(Regex("\\s+"), limit = 2)
    val quantity = parts.first().toIntOrNull()?.takeIf { it > 0 && parts.size == 2 }
    return LineItem(name = parts.last(), quantity = requireNotNull(quantity) { ORDER_FORMAT })
  }

  /** A custom node: reads the [Order] from state and stores the [Shipment] for it. */
  private object ShipOrder : Node {
    override val name = "ship_order"

    override fun runNode(context: Context, nodeInput: Any?): Flow<Any?> = flow {
      val order = checkNotNull(context.getState<Order>("order")) { "No order in state." }
      val units = order.items.sumOf { it.quantity }
      val shipment = Shipment(orderId = order.id, parcels = (units + PARCEL_SIZE - 1) / PARCEL_SIZE)
      context.setState("shipment", shipment)
      emit("Packed $units units into ${shipment.parcels} parcels.")
    }
  }

  /** Reads both typed values back and outputs a summary. */
  private val summarize =
    node<Any?, String>("summarize") { context, _ ->
      val order = checkNotNull(context.getState<Order>("order"))
      val shipment = checkNotNull(context.getState<Shipment>("shipment"))
      val items = order.items.joinToString { "${it.quantity} x ${it.name}" }
      "Order ${order.id} ($items) ships in ${shipment.parcels} parcels."
    }

  /** Units that fit in one parcel. */
  private const val PARCEL_SIZE = 5

  private const val ORDER_FORMAT =
    "Write an order as '<count> <item>, ...', such as '3 apple, 1 pear'."

  /** One item of an [Order]. */
  @Serializable private data class LineItem(val name: String, val quantity: Int)

  /** An order, stored in state under `order`. */
  @Serializable private data class Order(val id: String, val items: List<LineItem>)

  /** The shipment for an [Order], stored in state under `shipment`. */
  @Serializable private data class Shipment(val orderId: String, val parcels: Int)
}

/** Runs the workflow on one order and prints each node's state changes and output. */
fun main() = runBlocking {
  val runner =
    InMemoryRunner(app = App(appName = "typed_state", rootNode = TypedStateWorkflow.create()))
  val message = Content.fromText(Role.USER, "3 apple, 4 pear, 2 plum")
  runner.runAsync(userId = "user", sessionId = "session", newMessage = message).collect { event ->
    val path = event.nodeInfo?.path
    // State holds the JSON form of each typed value: maps, lists, strings and numbers.
    if (event.actions.stateDelta.isNotEmpty()) println("[$path] state: ${event.actions.stateDelta}")
    event.output?.let { println("[$path] output: $it") }
  }
}
