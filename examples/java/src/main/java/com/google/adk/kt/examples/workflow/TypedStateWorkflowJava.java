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

package com.google.adk.kt.examples.workflow;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.google.adk.kt.agents.Context;
import com.google.adk.kt.apps.App;
import com.google.adk.kt.events.Event;
import com.google.adk.kt.interop.BasePublisherNode;
import com.google.adk.kt.interop.FunctionNodes;
import com.google.adk.kt.interop.PublisherRunner;
import com.google.adk.kt.interop.TypedStates;
import com.google.adk.kt.types.Content;
import com.google.adk.kt.types.Role;
import com.google.adk.kt.workflow.FunctionNode;
import com.google.adk.kt.workflow.Workflow;
import java.util.Arrays;
import java.util.List;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;

/**
 * Stores and reads typed values in session state: a function node stores an order with {@link
 * TypedStates#update}, a custom node reads it with {@link TypedStates#read} and stores a shipment,
 * and a last function node reads both. State keeps each value's JSON form, so the reads also work
 * after a persistent session service reloads the session.
 */
public final class TypedStateWorkflowJava {

  /** Units that fit in one parcel. */
  private static final int PARCEL_SIZE = 5;

  private static final String ORDER_FORMAT =
      "Write an order as '<count> <item>, ...', such as '3 apple, 1 pear'.";

  /** Builds the workflow. It calls no model. */
  public static Workflow create() {
    return Workflow.builder()
        .name("typed_state")
        .edges(g -> g.fromStart().chain(takeOrder(), new ShipOrder(), summarize()))
        .build();
  }

  /** Runs the workflow on one order and prints each node's state changes and output. */
  public static void main(String[] args) {
    PublisherRunner runner =
        PublisherRunner.inMemory(App.builder().appName("typed_state").rootNode(create()).build());
    Content message = Content.fromText(Role.USER, "3 apple, 4 pear, 2 plum");
    for (Event event : Flux.from(runner.runAsync("user", "session", null, message)).toIterable()) {
      String path = event.getNodeInfo() == null ? null : event.getNodeInfo().getPath();
      // State holds the JSON form of each typed value: maps, lists, strings and numbers.
      if (!event.getActions().getStateDelta().isEmpty()) {
        System.out.println("[" + path + "] state: " + event.getActions().getStateDelta());
      }
      if (event.getOutput() != null) {
        System.out.println("[" + path + "] output: " + event.getOutput());
      }
    }
  }

  /** Parses an order such as "3 apple, 1 pear" into an {@link Order} and stores it in state. */
  private static FunctionNode<String, String> takeOrder() {
    return FunctionNodes.of(
        "take_order",
        // START hands the first node the user's message, which a String input receives as text.
        String.class,
        String.class,
        (ctx, text) -> {
          List<LineItem> items =
              Arrays.stream(text.split(","))
                  .filter(item -> !item.isBlank())
                  .map(TypedStateWorkflowJava::parseItem)
                  .toList();
          if (items.isEmpty()) {
            throw new IllegalArgumentException(ORDER_FORMAT);
          }
          TypedStates.update(ctx, "order", new Order("order-1", items));
          return "Took an order of " + items.size() + " items.";
        });
  }

  /** Parses one item such as "3 apple" into a {@link LineItem}. */
  private static LineItem parseItem(String item) {
    String[] parts = item.strip().split("\\s+", 2);
    int quantity;
    try {
      quantity = Integer.parseInt(parts[0]);
    } catch (NumberFormatException e) {
      quantity = 0;
    }
    if (parts.length != 2 || quantity <= 0) {
      throw new IllegalArgumentException(ORDER_FORMAT);
    }
    return new LineItem(parts[1], quantity);
  }

  /** A custom node: reads the {@link Order} from state and stores the {@link Shipment} for it. */
  private static final class ShipOrder extends BasePublisherNode {
    ShipOrder() {
      super("ship_order");
    }

    @Override
    protected Publisher<?> runNodeJava(Context context, Object nodeInput) {
      Order order =
          requireNonNull(TypedStates.read(context, "order", Order.class), "No order in state.");
      int units = order.items().stream().mapToInt(LineItem::quantity).sum();
      Shipment shipment = new Shipment(order.id(), (units + PARCEL_SIZE - 1) / PARCEL_SIZE);
      TypedStates.update(context, "shipment", shipment);
      return Flux.just("Packed " + units + " units into " + shipment.parcels() + " parcels.");
    }
  }

  /** Reads both typed values back and outputs a summary. */
  private static FunctionNode<Object, String> summarize() {
    return FunctionNodes.of(
        "summarize",
        Object.class,
        String.class,
        (ctx, input) -> {
          Order order = requireNonNull(TypedStates.read(ctx, "order", Order.class));
          Shipment shipment = requireNonNull(TypedStates.read(ctx, "shipment", Shipment.class));
          String items =
              order.items().stream()
                  .map(item -> item.quantity() + " x " + item.name())
                  .collect(joining(", "));
          return "Order "
              + order.id()
              + " ("
              + items
              + ") ships in "
              + shipment.parcels()
              + " parcels.";
        });
  }

  /** One item of an {@link Order}. */
  record LineItem(String name, int quantity) {}

  /** An order, stored in state under {@code order}. */
  record Order(String id, List<LineItem> items) {}

  /** The shipment for an {@link Order}, stored in state under {@code shipment}. */
  record Shipment(String orderId, int parcels) {}

  private TypedStateWorkflowJava() {}
}
