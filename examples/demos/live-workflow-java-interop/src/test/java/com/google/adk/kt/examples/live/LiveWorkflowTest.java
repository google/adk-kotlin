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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.adk.kt.apps.App;
import com.google.adk.kt.events.Event;
import com.google.adk.kt.interop.AsyncJavaHelpers;
import com.google.adk.kt.interop.BasePublisherModel;
import com.google.adk.kt.interop.CompletableFutureSessionService;
import com.google.adk.kt.interop.PublisherRunner;
import com.google.adk.kt.interop.ReflectiveTools;
import com.google.adk.kt.models.LlmRequest;
import com.google.adk.kt.models.LlmResponse;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.runners.InMemoryRunner;
import com.google.adk.kt.sessions.SessionKey;
import com.google.adk.kt.tools.BaseTool;
import com.google.adk.kt.types.Content;
import com.google.adk.kt.types.FunctionCall;
import com.google.adk.kt.types.FunctionDeclaration;
import com.google.adk.kt.types.Part;
import com.google.adk.kt.types.Role;
import com.google.adk.kt.webserver.AdkServerConfig;
import com.google.adk.kt.workflow.Workflow;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import picocli.CommandLine;

class LiveWorkflowTest {

  @Test
  void patientRecordsToolDeclarationExposesDobOnly() {
    BaseTool tool =
        ReflectiveTools.fromMethod(new LiveWorkflow.PatientRecords(), "validateDateOfBirth");

    assertEquals("validate_date_of_birth", tool.getName());
    FunctionDeclaration declaration = tool.declaration();
    assertNotNull(declaration);
    assertEquals("validate_date_of_birth", declaration.getName());
    assertNotNull(declaration.getParameters());
    assertNotNull(declaration.getParameters().getProperties());
    assertTrue(declaration.getParameters().getProperties().containsKey("dob"));
    assertFalse(declaration.getParameters().getProperties().containsKey("toolContext"));
  }

  @Test
  void verifiedCallerReachesGoalsAgent() {
    ScriptedModel model =
        new ScriptedModel(
            List.of(
                // greeter_agent confirms John Doe
                functionCallResponse("finish_task", Map.of("result", "John Doe")),
                // dob_verifier_agent validates matching DOB
                functionCallResponse("validate_date_of_birth", Map.of("dob", "1991-01-01")),
                // dob_verifier_agent finishes as verified
                functionCallResponse("finish_task", Map.of("result", "verified")),
                // goals_agent shares appointment and finishes
                textResponse("Your appointment is on Tuesday, June 16th at 3 PM. Goodbye."),
                functionCallResponse("finish_task", Map.of())));

    List<Event> events = runWorkflow(model);

    assertTrue(
        events.stream().anyMatch(e -> "goals_agent".equals(e.getAuthor())),
        "Expected verified caller to reach goals_agent; authors were: " + authors(events));
    assertFalse(
        events.stream().anyMatch(e -> "closing_agent".equals(e.getAuthor())),
        "Verified caller must not reach closing_agent");
  }

  @Test
  void unverifiedCallerReachesClosingAgent() {
    ScriptedModel model =
        new ScriptedModel(
            List.of(
                functionCallResponse("finish_task", Map.of("result", "John Doe")),
                functionCallResponse("validate_date_of_birth", Map.of("dob", "1990-01-01")),
                functionCallResponse("finish_task", Map.of("result", "unverified")),
                textResponse("Could not verify your identity. Goodbye."),
                functionCallResponse("finish_task", Map.of())));

    List<Event> events = runWorkflow(model);

    assertTrue(
        events.stream().anyMatch(e -> "closing_agent".equals(e.getAuthor())),
        "Expected unverified caller to reach closing_agent; authors were: " + authors(events));
    assertFalse(
        events.stream().anyMatch(e -> "goals_agent".equals(e.getAuthor())),
        "Unverified caller must not reach goals_agent");
  }

  @Test
  void spoofedVerifiedResultWithoutToolMatchStillRoutesToClosingAgent() {
    ScriptedModel model =
        new ScriptedModel(
            List.of(
                functionCallResponse("finish_task", Map.of("result", "John Doe")),
                // Claims verified without ever getting dob_verified=true from the tool
                functionCallResponse("finish_task", Map.of("result", "verified")),
                textResponse("Could not verify your identity. Goodbye."),
                functionCallResponse("finish_task", Map.of())));

    List<Event> events = runWorkflow(model);

    assertTrue(
        events.stream().anyMatch(e -> "closing_agent".equals(e.getAuthor())),
        "Expected spoofed verification to route to closing_agent; authors were: "
            + authors(events));
    assertFalse(
        events.stream().anyMatch(e -> "goals_agent".equals(e.getAuthor())),
        "Spoofed verification must not reach goals_agent");
  }

  @Test
  void commandLineParsesDefaultsAndOptions() {
    LiveWorkflow.LiveWorkflowCommand cmd = new LiveWorkflow.LiveWorkflowCommand();
    CommandLine cli = new CommandLine(cmd);
    StringWriter out = new StringWriter();
    cli.setOut(new PrintWriter(out));

    int helpExit = cli.execute("--help");
    assertEquals(0, helpExit);
    assertTrue(out.toString().contains("--port"));
    assertTrue(out.toString().contains("--project"));
    assertTrue(out.toString().contains("--location"));
    assertTrue(out.toString().contains("--model"));

    LiveWorkflow.LiveWorkflowCommand parsed = new LiveWorkflow.LiveWorkflowCommand();
    new CommandLine(parsed).parseArgs("--port", "9090", "--model", "gemini-live-test");
    assertEquals(9090, parsed.port);
    assertEquals("gemini-live-test", parsed.modelName);

    LiveWorkflow.LiveWorkflowCommand defaults = new LiveWorkflow.LiveWorkflowCommand();
    new CommandLine(defaults).parseArgs();
    assertEquals(AdkServerConfig.DEFAULT_PORT, defaults.port);
    assertEquals("gemini-3.8-live", defaults.modelName);
    String envProject = System.getenv("GOOGLE_CLOUD_PROJECT");
    assertEquals(envProject == null ? "" : envProject, defaults.project);
  }

  private static List<Event> runWorkflow(Model model) {
    Workflow workflow = LiveWorkflow.create(model);
    App app = App.builder().appName("workflow").rootNode(workflow).build();
    InMemoryRunner inMemoryRunner = new InMemoryRunner(app);
    try (CompletableFutureSessionService sessions =
            CompletableFutureSessionService.of(inMemoryRunner.getSessionService());
        PublisherRunner runner = PublisherRunner.of(inMemoryRunner)) {
      sessions.createSession(new SessionKey("workflow", "user-1", "session-1")).join();
      Content openingMessage = Content.fromText(Role.USER, "Hello, this is John Doe.");
      List<Event> events = new ArrayList<>();
      AsyncJavaHelpers.forEach(
          runner.runAsync("user-1", "session-1", null, openingMessage), events::add);
      return events;
    }
  }

  private static List<String> authors(List<Event> events) {
    return events.stream().map(Event::getAuthor).filter(Objects::nonNull).toList();
  }

  private static LlmResponse functionCallResponse(String name, Map<String, Object> args) {
    FunctionCall call = FunctionCall.builder().name(name).args(args).build();
    Content content = new Content(Role.MODEL, List.of(Part.builder().functionCall(call).build()));
    return LlmResponse.builder().content(content).build();
  }

  private static LlmResponse textResponse(String text) {
    return LlmResponse.builder().content(Content.fromText(Role.MODEL, text)).build();
  }

  private static final class ScriptedModel extends BasePublisherModel {
    private final Deque<LlmResponse> responses;

    ScriptedModel(List<LlmResponse> responses) {
      super("scripted-test-model");
      this.responses = new ArrayDeque<>(responses);
    }

    @Override
    protected Publisher<LlmResponse> generateContentJava(LlmRequest request, boolean stream) {
      LlmResponse next = responses.pollFirst();
      if (next == null) {
        return AsyncJavaHelpers.publisherOf(List.of(functionCallResponse("finish_task", Map.of())));
      }
      return AsyncJavaHelpers.publisherOf(List.of(next));
    }
  }
}
