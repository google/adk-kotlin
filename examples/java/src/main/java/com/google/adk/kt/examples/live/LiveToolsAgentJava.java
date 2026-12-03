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

import com.google.adk.kt.agents.LiveRequest;
import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.annotations.Param;
import com.google.adk.kt.annotations.Tool;
import com.google.adk.kt.apps.App;
import com.google.adk.kt.interop.AsyncJavaHelpers;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.LlmRequest;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.models.RealtimeInput;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.types.Blob;
import com.google.adk.kt.types.Content;
import com.google.adk.kt.types.GenerateContentConfig;
import com.google.adk.kt.types.Part;
import com.google.adk.kt.types.Role;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.webserver.dev.AdkDevServer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A live agent with two streaming tools: one streams price alerts for a stock, the other watches
 * the caller's camera and reports when the number of people in view changes. The model stops either
 * one by calling {@code stopStreaming}.
 *
 * <p>{@link #main} serves it over the ADK web API, so a browser can talk to it and share its
 * camera.
 */
public final class LiveToolsAgentJava {

  /** Builds the agent on the live {@code model}, counting people with {@code visionModel}. */
  public static LlmAgent create(Model model, Model visionModel) {
    MonitorTools tools = new MonitorTools(visionModel);
    return LlmAgent.builder()
        .name("video_streaming_agent")
        .model(model)
        .instruction(
            """
            You are a monitoring agent. You can do video monitoring and stock price monitoring
            using the provided tools/functions.
            When users want to monitor a video stream, you can use monitorVideoStream to do
            that. When monitorVideoStream returns the alert, you should tell the users.
            When users want to monitor a stock price, you can use monitorStockPrice.
            CRITICAL: Only call the monitor tools (monitorVideoStream, monitorStockPrice) at
            most once per request. Once called, these tools run continuously in the
            background. Do NOT call them again to "poll" or "check" for updates. Instead,
            simply wait for the background tool to stream a new message/alert to you, and
            then report that alert to the user.
            If you need to stop a monitor, call stopStreaming. Only after stopping can you
            call the monitor tool again if needed.
            Don't ask too many questions. Don't be too talkative.\
            """)
        .tools(
            ReflectiveTools.fromMethod(tools, "monitorStockPrice"),
            ReflectiveTools.fromMethod(tools, "monitorVideoStream"),
            ReflectiveTools.fromMethod(tools, "stopStreaming"))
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
    Model visionModel =
        new Gemini("gemini-4-hydrogen", VertexCredentials.builder().location("global").build());
    App app = App.builder().appName("tools_agent").rootAgent(create(model, visionModel)).build();
    System.out.println("Serving " + app.getAppName() + " at http://localhost:" + port + "/dev-ui");
    new AdkDevServer(AdkServerConfig.inMemory(app, port)).start(/* wait= */ true);
  }

  /**
   * The agent's tools. In a live run, a tool that returns a {@link Publisher} streams each value to
   * the model. {@link ReflectiveTools} builds them, as this module has no KSP.
   */
  static final class MonitorTools {

    private static final Part COUNT_PROMPT =
        Part.builder()
            .text("Count the number of people in this image. Just respond with a numeric number.")
            .build();
    private static final Content COUNT_INSTRUCTION =
        Content.fromText(
            Role.USER,
            "You are a helpful video analysis assistant. You can count the number of people in"
                + " this image or video. Just respond with a numeric number.");

    private final Model visionModel;

    MonitorTools(Model visionModel) {
      this.visionModel = visionModel;
    }

    @Tool(
        description =
            "Starts a background monitor for the price of the given stock, which streams price"
                + " alerts. Call it only once: it keeps running, so do not call it again to check"
                + " for updates.")
    public Publisher<String> monitorStockPrice(
        @Param(name = "stockSymbol", description = "The stock symbol to monitor.")
            String stockSymbol) {
      // Mocked price changes: how long to wait, then the new price.
      return Flux.concat(
          priceAlert(stockSymbol, 4, 300),
          priceAlert(stockSymbol, 4, 400),
          priceAlert(stockSymbol, 20, 900),
          priceAlert(stockSymbol, 20, 500));
    }

    @Tool(
        description =
            "Starts a background monitor for the video stream, which reports whenever the number"
                + " of people in view changes. Call it only once: it keeps running, so do not call"
                + " it again to check for updates.")
    public Publisher<String> monitorVideoStream(Publisher<LiveRequest> liveRequests) {
      return Flux.from(liveRequests)
          .mapNotNull(request ->
              request.getInput() instanceof RealtimeInput.Video video ? video.getBlob() : null)
          .filter(frame -> Objects.equals(frame.getMimeType(), "image/jpeg"))
          // Counting takes longer than the camera's frame interval, so count only the newest frame.
          .onBackpressureLatest()
          .concatMap(this::countPeople)
          // The first count is the starting point; after that, only a change is reported.
          .distinctUntilChanged()
          .skip(1);
    }

    @Tool(description = "Stops the streaming function with the given name.")
    public void stopStreaming(
        @Param(name = "functionName", description = "The name of the streaming function to stop.")
            String functionName) {
      // A live run handles this call itself, stopping the named tool, so this body never runs.
    }

    private static Mono<String> priceAlert(String stockSymbol, int waitSeconds, int price) {
      return Mono.delay(Duration.ofSeconds(waitSeconds))
          .thenReturn("the price for " + stockSymbol + " is " + price);
    }

    private Mono<String> countPeople(Blob frame) {
      LlmRequest request =
          LlmRequest.builder()
              .contents(
                  List.of(
                      new Content(
                          Role.USER,
                          List.of(Part.builder().inlineData(frame).build(), COUNT_PROMPT))))
              .config(GenerateContentConfig.builder().systemInstruction(COUNT_INSTRUCTION).build())
              .build();
      return Flux.from(
              AsyncJavaHelpers.asPublisher(
                  visionModel.generateContent(request, /* stream= */ false)))
          .last()
          .map(response ->
              response.getContent() == null ? "" : response.getContent().text().strip());
    }
  }

  private LiveToolsAgentJava() {}
}
