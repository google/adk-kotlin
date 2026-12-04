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

import com.google.adk.kt.agents.Context;
import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.annotations.Param;
import com.google.adk.kt.annotations.Tool;
import com.google.adk.kt.apps.App;
import com.google.adk.kt.interop.BaseFutureTool;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.tools.FunctionTool;
import com.google.adk.kt.tools.ToolContext;
import com.google.adk.kt.types.FunctionDeclaration;
import com.google.adk.kt.types.GenerateContentConfig;
import com.google.adk.kt.types.HarmBlockThreshold;
import com.google.adk.kt.types.HarmCategory;
import com.google.adk.kt.types.SafetySetting;
import com.google.adk.kt.types.Schema;
import com.google.adk.kt.types.Type;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.webserver.dev.AdkDevServer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A live voice agent that rolls dice and checks which numbers are prime, calling a tool for each.
 * Every roll is kept in the session state under {@code rolls}.
 *
 * <p>{@link #main} serves it over the ADK web API, so a browser can talk to it through the bundled
 * dev UI's microphone button: typed text goes to {@code /run_sse}, which a live-only model rejects.
 */
public final class LiveSingleAgentJava {

  /** Builds the agent on {@code model}. */
  public static LlmAgent create(Model model) {
    return LlmAgent.builder()
        .name("roll_dice_agent")
        .model(model)
        .description("hello world agent that can roll a dice of 6 sides and check prime numbers.")
        .instruction(
            """
            You roll dice and answer questions about the outcome of the dice rolls.
            You can roll dice of different sizes. When the user doesn't specify the number of
            sides, you should assume 6 sides.
            You can use multiple tools in parallel by calling functions in parallel (in one
            request and in one round).
            It is ok to discuss previous dice rolls, and comment on the dice rolls.
            When you are asked to roll a die, you must call the roll_die tool with the number of
            sides. Be sure to pass in an integer. Do not pass in a string.
            You should never roll a die on your own.
            When checking prime numbers, call the check_prime tool with a list of integers. Be
            sure to pass in a list of integers. You should never pass in a string.
            You should not check prime numbers before calling the tool.
            When you are asked to roll a die and check prime numbers, you should always make the
            following two function calls:
            1. You should first call the roll_die tool to get a roll. Wait for the function
               response before calling the check_prime tool.
            2. After you get the function response from roll_die tool, you should call the
               check_prime tool with the roll_die result.
              2.1 If user asks you to check primes based on previous rolls, make sure you include
                  the previous rolls in the list.
            3. When you respond, you must include the roll_die result from step 1.
            You should always perform the previous 3 steps when asking for a roll and checking
            prime numbers.
            You should not rely on the previous history on prime results.\
            """)
        .tools(ReflectiveTools.fromMethod(new DiceTools(), "rollDie"), new CheckPrimeTool())
        .generateContentConfig(
            GenerateContentConfig.builder()
                .safetySettings(
                    List.of(
                        // Avoids false alarms about rolling dice.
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
    App app = App.builder().appName("single_agent").rootAgent(create(model)).build();
    System.out.println("Serving " + app.getAppName() + " at http://localhost:" + port + "/dev-ui");
    new AdkDevServer(AdkServerConfig.inMemory(app, port)).start(/* wait= */ true);
  }

  /** The dice tool. {@link ReflectiveTools} builds it, as this module has no KSP. */
  static final class DiceTools {

    @Tool(name = "roll_die", description = "Rolls a die and returns the rolled result.")
    public int rollDie(
        Context context,
        @Param(name = "sides", description = "The integer number of sides the die has.")
            int sides) {
      int result = ThreadLocalRandom.current().nextInt(1, sides + 1);
      List<Object> rolls = new ArrayList<>();
      if (context.getState().get("rolls") instanceof List<?> previous) {
        rolls.addAll(previous);
      }
      rolls.add(result);
      context.updateState("rolls", rolls);
      return result;
    }
  }

  /**
   * Checks which numbers are prime. Hand-written because {@link ReflectiveTools} maps only scalar
   * and enum parameters, not the list this tool takes.
   */
  private static final class CheckPrimeTool extends BaseFutureTool {
    CheckPrimeTool() {
      super("check_prime", "Checks which of the given numbers are prime.");
    }

    @Override
    public FunctionDeclaration declaration() {
      Schema nums =
          Schema.builder()
              .type(Type.ARRAY)
              .description("The list of numbers to check.")
              .items(Schema.builder().type(Type.INTEGER).build())
              .build();
      return FunctionDeclaration.builder()
          .name(getName())
          .description(getDescription())
          .parameters(
              Schema.builder()
                  .type(Type.OBJECT)
                  .properties(Map.of("nums", nums))
                  .required("nums")
                  .build())
          .build();
    }

    @Override
    protected CompletableFuture<Object> runAsync(ToolContext context, Map<String, Object> args) {
      // Answers a missing or malformed list with an error instead of throwing.
      if (!(args.get("nums") instanceof List<?> nums)) {
        return CompletableFuture.completedFuture(
            Map.of(FunctionTool.ERROR_KEY, "Parameter nums must be a list of integers."));
      }
      String primes =
          nums.stream()
              .filter(Number.class::isInstance)
              .mapToInt(num -> ((Number) num).intValue())
              .filter(CheckPrimeTool::isPrime)
              .distinct()
              .mapToObj(String::valueOf)
              .collect(Collectors.joining(", "));
      return CompletableFuture.completedFuture(
          primes.isEmpty() ? "No prime numbers found." : primes + " are prime numbers.");
    }

    private static boolean isPrime(int n) {
      return n > 1 && IntStream.rangeClosed(2, (int) Math.sqrt(n)).noneMatch(d -> n % d == 0);
    }
  }

  private LiveSingleAgentJava() {}
}
