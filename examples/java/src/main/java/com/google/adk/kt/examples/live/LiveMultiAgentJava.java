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
import com.google.adk.kt.interop.BaseFutureTool;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.tools.FunctionTool;
import com.google.adk.kt.tools.ToolContext;
import com.google.adk.kt.types.FunctionDeclaration;
import com.google.adk.kt.types.GenerateContentConfig;
import com.google.adk.kt.types.HarmBlockThreshold;
import com.google.adk.kt.types.HarmCategory;
import com.google.adk.kt.types.PrebuiltVoiceConfig;
import com.google.adk.kt.types.SafetySetting;
import com.google.adk.kt.types.Schema;
import com.google.adk.kt.types.SpeechConfig;
import com.google.adk.kt.types.Type;
import com.google.adk.kt.types.VoiceConfig;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.webserver.dev.AdkDevServer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A live root agent that answers weather questions itself and hands the call over to {@code
 * roll_agent} for dice and to {@code prime_agent} for prime numbers. Each agent has its own voice,
 * so a hand-over changes the voice you hear.
 *
 * <p>{@link #main} serves it over the ADK web API, so a browser can talk to the agents through the
 * bundled dev UI's microphone button: typed text goes to {@code /run_sse}, which a live-only model
 * rejects.
 */
public final class LiveMultiAgentJava {

  /** Starts every agent's instruction: no app-wide instruction reaches a live connection. */
  private static final String PERSONA =
      "You are DicePrimeBot, ready to roll dice and check prime numbers.\n\n";

  /** Builds the root agent with its two sub-agents. */
  public static LlmAgent create() {
    return LlmAgent.builder()
        .name("root_agent")
        .model(liveModel("Zephyr"))
        .instruction(
            PERSONA
                + """
                You are a helpful assistant that can check the weather, roll dice and check if
                numbers are prime.
                You can check the weather on your own.
                You delegate rolling dice tasks to the roll_agent and prime checking tasks to the
                prime_agent.
                Follow these steps:
                1. If the user asks to roll a die, delegate to the roll_agent.
                2. If the user asks to check primes, delegate to the prime_agent.
                3. If the user asks to roll a die and then check if the result is prime, call
                   roll_agent first, then pass the result to prime_agent.
                Always clarify the results before proceeding.\
                """)
        .subAgents(rollAgent(), primeAgent())
        .tools(ReflectiveTools.fromMethod(new RootAgentTools(), "getCurrentWeather"))
        .generateContentConfig(safetyConfig())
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

    App app = App.builder().appName("multi_agent").rootAgent(create()).build();
    System.out.println("Serving " + app.getAppName() + " at http://localhost:" + port + "/dev-ui");
    new AdkDevServer(AdkServerConfig.inMemory(app, port)).start(/* wait= */ true);
  }

  /** The root agent's tool. {@link ReflectiveTools} builds it, as this module has no KSP. */
  static final class RootAgentTools {

    @Tool(name = "get_current_weather", description = "Returns the current weather.")
    public String getCurrentWeather(
        @Param(name = "location", description = "The city to get the weather for.")
            String location) {
      return location.equals("New York") ? "Sunny" : "Raining";
    }
  }

  /** The roll agent's tool. {@link ReflectiveTools} builds it, as this module has no KSP. */
  static final class RollAgentTools {

    @Tool(name = "roll_die", description = "Rolls a die and returns the rolled result.")
    public int rollDie(
        @Param(name = "sides", description = "The integer number of sides the die has.")
            int sides) {
      return ThreadLocalRandom.current().nextInt(1, sides + 1);
    }
  }

  /**
   * The prime agent's tool. Hand-written because {@link ReflectiveTools} maps only scalar and enum
   * parameters, not the list this tool takes.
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

  private static LlmAgent rollAgent() {
    return LlmAgent.builder()
        .name("roll_agent")
        .model(liveModel("Kore"))
        .description("Handles rolling dice of different sizes.")
        .instruction(
            PERSONA
                + """
                You are responsible for rolling dice based on the user's request.
                When asked to roll a die, you must call the roll_die tool with the number of sides
                as an integer.\
                """)
        .tools(ReflectiveTools.fromMethod(new RollAgentTools(), "rollDie"))
        .generateContentConfig(safetyConfig())
        .build();
  }

  private static LlmAgent primeAgent() {
    return LlmAgent.builder()
        .name("prime_agent")
        .model(liveModel("Puck"))
        .description("Handles checking if numbers are prime.")
        .instruction(
            PERSONA
                + """
                You are responsible for checking whether numbers are prime.
                When asked to check primes, you must call the check_prime tool with a list of
                integers.
                Never attempt to determine prime numbers manually.
                Return the prime number results to the root agent.\
                """)
        .tools(new CheckPrimeTool())
        .generateContentConfig(safetyConfig())
        .build();
  }

  /** A live model that speaks in the prebuilt voice {@code voiceName} on each connection. */
  private static Gemini liveModel(String voiceName) {
    VoiceConfig voice =
        VoiceConfig.builder().prebuiltVoiceConfig(new PrebuiltVoiceConfig(voiceName)).build();
    // Live models are served from a region, not the global endpoint other examples use.
    return new Gemini(
        "gemini-3.8-live",
        VertexCredentials.builder().location("us-central1").build(),
        new SpeechConfig(voice, /* languageCode= */ null, /* multiSpeakerVoiceConfig= */ null));
  }

  /** Turns off blocking for dangerous content, which dice rolls can falsely trigger. */
  private static GenerateContentConfig safetyConfig() {
    return GenerateContentConfig.builder()
        .safetySettings(
            List.of(
                new SafetySetting(
                    HarmCategory.HARM_CATEGORY_DANGEROUS_CONTENT,
                    HarmBlockThreshold.OFF,
                    /* method= */ null)))
        .build();
  }

  private LiveMultiAgentJava() {}
}
