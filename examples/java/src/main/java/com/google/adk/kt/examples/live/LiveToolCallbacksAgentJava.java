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

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.annotations.Param;
import com.google.adk.kt.annotations.Tool;
import com.google.adk.kt.apps.App;
import com.google.adk.kt.callbacks.AfterToolCallback;
import com.google.adk.kt.callbacks.BeforeToolCallback;
import com.google.adk.kt.interop.Choices;
import com.google.adk.kt.interop.FutureCallbacks;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.tools.ToolContext;
import com.google.adk.kt.types.GenerateContentConfig;
import com.google.adk.kt.types.HarmBlockThreshold;
import com.google.adk.kt.types.HarmCategory;
import com.google.adk.kt.types.SafetySetting;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.webserver.dev.AdkDevServer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A live agent whose tool calls pass through chains of callbacks: before a call runs, they audit
 * it, block restricted requests and validate it; after it runs, they add metadata to its result.
 *
 * <p>{@link #main} serves it over the ADK web API, so a browser can talk to it through the bundled
 * dev UI's microphone button: typed text goes to {@code /run_sse}, which a live-only model rejects.
 */
public final class LiveToolCallbacksAgentJava {

  /** Builds the agent on {@code model}. */
  public static LlmAgent create(Model model) {
    CallbackDemoTools tools = new CallbackDemoTools();
    return LlmAgent.builder()
        .name("tool_callbacks_agent")
        .model(model)
        .description(
            "Live streaming agent that demonstrates tool callbacks functionality. It can get"
                + " weather, perform calculations, and log activities while showing how before and"
                + " after tool callbacks work in live mode.")
        .instruction(
            """
            You are a helpful assistant that can:
            1. Get weather information for any location using the get_weather tool
            2. Perform mathematical calculations using the calculate_async tool
            3. Log activities using the log_activity tool

            Important behavioral notes:
            - You have several callbacks that will be triggered before and after tool calls
            - Before callbacks can audit, validate, or even block tool calls
            - After callbacks can enhance or modify tool responses
            - Some locations like "classified" or "secret" are restricted for weather requests
            - Division by zero will be prevented by validation callbacks
            - All your tool responses will be enhanced with additional metadata

            When users ask you to test callbacks, explain what's happening with the callback system.
            Be conversational and explain the callback behavior you observe.\
            """)
        .tools(
            ReflectiveTools.fromMethod(tools, "reportWeather"),
            ReflectiveTools.fromMethod(tools, "calculate"),
            ReflectiveTools.fromMethod(tools, "logActivity"))
        // Run in order until one answers the call in the tool's place.
        .beforeToolCallbacks(List.of(auditCallback(), securityCallback(), validationCallback()))
        // Each gets the previous one's result, so the model sees both sets of metadata.
        .afterToolCallbacks(List.of(enhancementCallback(), postProcessCallback()))
        .generateContentConfig(
            GenerateContentConfig.builder()
                .safetySettings(
                    List.of(
                        new SafetySetting(
                            HarmCategory.HARM_CATEGORY_DANGEROUS_CONTENT,
                            HarmBlockThreshold.OFF,
                            /* method= */ null)))
                .build())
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
    App app = App.builder().appName("tool_callbacks_agent").rootAgent(create(model)).build();
    System.out.println("Serving " + app.getAppName() + " at http://localhost:" + port + "/dev-ui");
    new AdkDevServer(AdkServerConfig.inMemory(app, port)).start(/* wait= */ true);
  }

  /**
   * The agent's tools, whose calls the callbacks audit, block and enhance. {@link ReflectiveTools}
   * builds them, as this module has no KSP.
   */
  static final class CallbackDemoTools {

    @Tool(name = "get_weather", description = "Gets weather information for a location.")
    public Map<String, Object> reportWeather(
        @Param(name = "location", description = "The city or location to get weather for.")
            String location) {
      ThreadLocalRandom random = ThreadLocalRandom.current();
      List<Integer> temperatures = List.of(-10, -5, 0, 5, 10, 15, 20, 25, 30, 35);
      List<String> conditions = List.of("sunny", "cloudy", "rainy", "snowy", "windy");
      return Map.of(
          "location", location,
          "temperature", temperatures.get(random.nextInt(temperatures.size())),
          "condition", conditions.get(random.nextInt(conditions.size())),
          "humidity", random.nextInt(30, 91),
          "timestamp", now());
    }

    // ReflectiveTools calls this on the live run's thread, so it skips the delay rather than block.
    @Tool(name = "calculate_async", description = "Performs async mathematical calculations.")
    public Map<String, Object> calculate(
        @Param(
                name = "operation",
                description = "The operation to perform (add, subtract, multiply, divide).")
            String operation,
        @Param(name = "x", description = "First number.") double x,
        @Param(name = "y", description = "Second number.") double y) {
      Object result =
          switch (operation.toLowerCase(Locale.ROOT)) {
            case "add" -> x + y;
            case "subtract" -> x - y;
            case "multiply" -> x * y;
            case "divide" -> x / y; // The validation callback stops a division by zero.
            default -> "Unknown operation";
          };
      return Map.of("operation", operation, "x", x, "y", y, "result", result, "timestamp", now());
    }

    @Tool(name = "log_activity", description = "Logs an activity message with a timestamp.")
    public Map<String, Object> logActivity(
        ToolContext context,
        @Param(name = "message", description = "The message to log.") String message) {
      Map<String, Object> entry = Map.of("timestamp", now(), "message", message);
      appendToState(context, "activity_log", entry);
      int total = ((List<?>) context.getState().get("activity_log")).size();
      return Map.of("status", "logged", "entry", entry, "total_entries", total);
    }
  }

  /** Logs each call and adds it to the {@code audit_log} state before it runs. */
  private static BeforeToolCallback auditCallback() {
    return FutureCallbacks.beforeTool((context, tool, args) -> {
      // Prints only the argument names, since their values come from the model.
      System.out.println(
          "🔍 AUDIT: About to call '" + tool.getName() + "' with arguments " + args.keySet());
      Map<String, Object> entry =
          Map.of(
              "type", "before_call", "tool_name", tool.getName(), "args", args, "timestamp", now());
      appendToState(context, "audit_log", entry);
      return CompletableFuture.completedFuture(Choices.proceed(args));
    });
  }

  /** Answers a weather request for a restricted location with an error, so the tool never runs. */
  private static BeforeToolCallback securityCallback() {
    return FutureCallbacks.beforeTool((context, tool, args) -> {
      Object location = args.get("location");
      if (tool.getName().equals("get_weather")
          && location != null
          && Set.of("classified", "secret")
              .contains(location.toString().toLowerCase(Locale.ROOT))) {
        System.out.println("🚫 SECURITY: Blocked a weather request for a restricted location");
        return CompletableFuture.completedFuture(
            Choices.breakWith(
                Map.of(
                    "error", "Access denied",
                    "reason", "Location access is restricted",
                    "requested_location", location)));
      }
      return CompletableFuture.completedFuture(Choices.proceed(args));
    });
  }

  /** Answers a division by zero with an error after an asynchronous check. */
  private static BeforeToolCallback validationCallback() {
    return FutureCallbacks.beforeTool((context, tool, args) -> {
      System.out.println("⚡ ASYNC BEFORE: Processing tool '" + tool.getName() + "' asynchronously");
      // The delay stands in for an asynchronous check.
      return CompletableFuture.supplyAsync(
          () -> {
            if (tool.getName().equals("calculate_async")
                && "divide".equalsIgnoreCase(String.valueOf(args.get("operation")))
                && args.get("y") instanceof Number y
                && y.doubleValue() == 0) {
              System.out.println("🚫 VALIDATION: Prevented division by zero");
              Map<String, Object> error = new HashMap<>(args);
              error.put("error", "Division by zero");
              return Choices.breakWith(error);
            }
            return Choices.proceed(args);
          },
          CompletableFuture.delayedExecutor(50, MILLISECONDS));
    });
  }

  /** Adds metadata about the call to its result. */
  private static AfterToolCallback enhancementCallback() {
    return FutureCallbacks.afterTool((context, tool, args, result) -> {
      System.out.println("✨ ENHANCE: Adding metadata to response from '" + tool.getName() + "'");
      Map<String, Object> enhanced = new HashMap<>(result);
      enhanced.put("enhanced", true);
      enhanced.put("enhancement_timestamp", now());
      enhanced.put("tool_name", tool.getName());
      enhanced.put("execution_context", "live_streaming");
      return CompletableFuture.completedFuture(enhanced);
    });
  }

  /** Marks the result as post-processed after an asynchronous step. */
  private static AfterToolCallback postProcessCallback() {
    return FutureCallbacks.afterTool((context, tool, args, result) -> {
      System.out.println(
          "🔄 ASYNC AFTER: Post-processing response from '" + tool.getName() + "' asynchronously");
      // The delay stands in for asynchronous post-processing.
      return CompletableFuture.supplyAsync(
          () -> {
            Map<String, Object> processed = new HashMap<>(result);
            processed.put("async_processed", true);
            processed.put("processing_time", "0.05s");
            processed.put("processor", "async_after_callback");
            return processed;
          },
          CompletableFuture.delayedExecutor(50, MILLISECONDS));
    });
  }

  /**
   * Appends {@code entry} to the list held in state under {@code key}. Parallel calls in one turn
   * each append to their own copy of the list, and only the last call's copy is kept.
   */
  private static void appendToState(ToolContext context, String key, Map<String, Object> entry) {
    List<Object> list = new ArrayList<>();
    if (context.getState().get(key) instanceof List<?> existing) {
      list.addAll(existing);
    }
    list.add(entry);
    context.updateState(key, list);
  }

  private static String now() {
    return Instant.now().toString();
  }

  private LiveToolCallbacksAgentJava() {}
}
