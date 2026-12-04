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

package com.google.adk.kt.examples.live;

import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.annotations.Param;
import com.google.adk.kt.annotations.Tool;
import com.google.adk.kt.apps.App;
import com.google.adk.kt.events.Event;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.types.Content;
import com.google.adk.kt.types.Role;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.webserver.dev.AdkDevServer;
import java.time.Duration;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A live agent whose streaming tool talks to two audiences: each {@link Event} it publishes goes
 * straight to the caller, and each other value goes to the model as a result. The model stops it by
 * calling {@code stopStreaming}.
 *
 * <p>{@link #main} serves it over the ADK web API, so a browser can talk to it.
 */
public final class LiveStreamingToolEventsJava {

  /** Builds the agent on the live {@code model}. */
  public static LlmAgent create(Model model) {
    StockFeedTools tools = new StockFeedTools();
    return LlmAgent.builder()
        .name("streaming_tool_events_agent")
        .model(model)
        .instruction(
            """
            You are a monitoring agent. You can monitor a stock price using
            monitorStockPrice.
            CRITICAL: Only call monitorStockPrice at most once per request. Once
            called, it runs continuously in the background. Do NOT call it again to
            "poll" or "check" for updates. Simply wait for it to stream a new price
            alert to you, and then report that alert to the user.
            If you need to stop the monitor, call stopStreaming.
            Don't ask too many questions. Don't be too talkative.\
            """)
        .tools(
            ReflectiveTools.fromMethod(tools, "monitorStockFeed"),
            ReflectiveTools.fromMethod(tools, "stopStockFeed"))
        .build();
  }

  public static void main(String[] args) {
    int port = AdkServerConfig.DEFAULT_PORT;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--port" -> {
          if (i + 1 >= args.length) {
            throw new IllegalArgumentException("--port requires a value.");
          }
          port = Integer.parseInt(args[++i]);
        }
        default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
      }
    }

    // Live models are served from a region, not the global endpoint other examples use.
    Model model =
        new Gemini("gemini-3.8-live", VertexCredentials.builder().location("us-central1").build());
    App app = App.builder().appName("streaming_tool_events").rootAgent(create(model)).build();
    System.out.println("Serving " + app.getAppName() + " at http://localhost:" + port + "/dev-ui");
    new AdkDevServer(AdkServerConfig.inMemory(app, port)).start(/* wait= */ true);
  }

  /** The agent's tools. {@link ReflectiveTools} builds them, as this module has no KSP. */
  static final class StockFeedTools {

    @Tool(
        name = "monitorStockPrice",
        description =
            "Starts a background monitor for the price of the given stock, which streams price"
                + " alerts. Call it only once: it keeps running, so do not call it again to check"
                + " for updates.")
    public Publisher<Object> monitorStockFeed(
        @Param(name = "stockSymbol", description = "The stock symbol to monitor.")
            String stockSymbol) {
      return Flux.<Object>concat(
          // An Event skips the model, so status chatter costs no model turn and cannot derail it.
          Mono.just(message("Connected to the " + stockSymbol + " price feed.")),
          // Any other value reaches the model as a function response, and the model reports it.
          priceAlert(stockSymbol, 4, 300),
          Mono.just(message("Trading is getting busy, prices are moving fast.")),
          priceAlert(stockSymbol, 4, 400),
          // Each value has one audience, so narrating and reporting at once takes two values.
          priceAlert(stockSymbol, 10, 900),
          Mono.just(message("That is my last " + stockSymbol + " update for now.")));
    }

    @Tool(name = "stopStreaming", description = "Stops the streaming function with the given name.")
    public void stopStockFeed(
        @Param(name = "functionName", description = "The name of the streaming function to stop.")
            String functionName) {
      // A live run intercepts stopStreaming and stops the named tool, so this body never runs.
    }

    private static Mono<String> priceAlert(String stockSymbol, int waitSeconds, int price) {
      return Mono.delay(Duration.ofSeconds(waitSeconds))
          .thenReturn("the price for " + stockSymbol + " is " + price);
    }

    /**
     * An event carrying only {@code text}; a live run delivers it to the caller alone, filling in
     * its author, branch, and invocation id.
     */
    private static Event message(String text) {
      return Event.builder().content(Content.fromText(Role.USER, text)).build();
    }
  }

  private LiveStreamingToolEventsJava() {}
}
