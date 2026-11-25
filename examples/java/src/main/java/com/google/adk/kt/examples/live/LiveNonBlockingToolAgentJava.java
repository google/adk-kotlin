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
import com.google.adk.kt.interop.BaseFutureTool;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.tools.FunctionTool;
import com.google.adk.kt.tools.ToolContext;
import com.google.adk.kt.types.Behavior;
import com.google.adk.kt.types.FunctionDeclaration;
import com.google.adk.kt.types.Schema;
import com.google.adk.kt.types.Type;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.webserver.dev.AdkDevServer;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A live agent whose one tool takes ten seconds and is declared non-blocking, so a live run calls
 * it in the background and the model keeps talking until the answer arrives.
 *
 * <p>{@link #main} serves it over the ADK web API, so a browser can talk to it through the bundled
 * dev UI's microphone button: typed text goes to {@code /run_sse}, which a live-only model rejects.
 */
public final class LiveNonBlockingToolAgentJava {

  /**
   * The agent's tool, standing in for slow work such as a long data job. Hand-written so its wait
   * holds no thread: a {@code ReflectiveTools} method runs on the live run's thread, where sleeping
   * would stall the conversation.
   */
  static final class SlowBackgroundTaskTool extends BaseFutureTool {

    SlowBackgroundTaskTool() {
      super(
          "slow_background_task",
          "Performs a long-running background computation or data retrieval.");
    }

    @Override
    public Behavior getBehavior() {
      return Behavior.NON_BLOCKING;
    }

    @Override
    public FunctionDeclaration declaration() {
      Schema taskDescription =
          Schema.builder()
              .type(Type.STRING)
              .description("Description of the task to run in the background.")
              .build();
      return FunctionDeclaration.builder()
          .name(getName())
          .description(getDescription())
          .parameters(
              Schema.builder()
                  .type(Type.OBJECT)
                  .properties(Map.of("task_description", taskDescription))
                  .required("task_description")
                  .build())
          .build();
    }

    @Override
    protected CompletableFuture<Object> runAsync(ToolContext context, Map<String, Object> args) {
      if (!(args.get("task_description") instanceof String taskDescription)) {
        return CompletableFuture.completedFuture(
            Map.of(FunctionTool.ERROR_KEY, "Missing required parameter task_description"));
      }
      // Prints no arguments, which come from the model.
      System.out.println("Background task started.");
      return CompletableFuture.supplyAsync(
          () -> {
            System.out.println("Background task finished.");
            return Map.of(
                "status", "completed",
                "task", taskDescription,
                "result", "Background task finished successfully after 10 seconds.");
          },
          CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS));
    }
  }

  /** Builds the agent on {@code model}. */
  public static LlmAgent create(Model model) {
    return LlmAgent.builder()
        .name("non_blocking_tool_agent")
        .model(model)
        .description("Agent demonstrating non-blocking tool execution in ADK Live mode.")
        .instruction(
            """
            You are a helpful assistant for testing live mode non-blocking tool execution.

            You have access to a tool `slow_background_task` which is configured with
            NON_BLOCKING behavior.

            When the user asks you to run a long-running or background task, call the
            `slow_background_task` tool. Inform the user that the task has started and
            continue conversing with them normally while the task runs in the background.\
            """)
        .tools(new SlowBackgroundTaskTool())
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
    LlmAgent agent =
        create(
            new Gemini(
                "gemini-3.8-live", VertexCredentials.builder().location("us-central1").build()));
    System.out.println("Serving " + agent.getName() + " at http://localhost:" + port + "/dev-ui");
    new AdkDevServer(AdkServerConfig.inMemory(agent, port)).start(/* wait= */ true);
  }

  private LiveNonBlockingToolAgentJava() {}
}
