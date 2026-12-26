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

package com.google.adk.kt.examples.classifiers;

import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.apps.App;
import com.google.adk.kt.classifiers.Answer;
import com.google.adk.kt.classifiers.Binary;
import com.google.adk.kt.classifiers.BinaryAnswer;
import com.google.adk.kt.classifiers.Choice;
import com.google.adk.kt.classifiers.ChoiceAnswer;
import com.google.adk.kt.classifiers.Classifier;
import com.google.adk.kt.classifiers.ClassifierNode;
import com.google.adk.kt.classifiers.ClassifierRequest;
import com.google.adk.kt.classifiers.ClassifierResponse;
import com.google.adk.kt.classifiers.GeminiDecisionsClassifier;
import com.google.adk.kt.classifiers.Question;
import com.google.adk.kt.classifiers.RefusalAnswer;
import com.google.adk.kt.classifiers.Score;
import com.google.adk.kt.classifiers.ScoreAnswer;
import com.google.adk.kt.events.Event;
import com.google.adk.kt.events.EventActions;
import com.google.adk.kt.interop.CompletableFutureClassifier;
import com.google.adk.kt.interop.FunctionNodes;
import com.google.adk.kt.interop.PublisherRunner;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.Model;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.types.Content;
import com.google.adk.kt.types.Role;
import com.google.adk.kt.workflow.FunctionNode;
import com.google.adk.kt.workflow.Workflow;
import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import reactor.core.publisher.Flux;

/**
 * Demonstrates {@link GeminiDecisionsClassifier} batch classification ({@link Choice}, {@link
 * Binary}, and {@link Score}) and {@link ClassifierNode} workflow routing.
 */
public final class GeminiDecisionsWorkflowDemoJava {

  private static final String LLM_MODEL_NAME = "gemini-4-hydrogen";
  private static final String URGENCY_KEY = "urgency_answer";

  /** Creates a {@link GeminiDecisionsClassifier} from environment configuration. */
  public static GeminiDecisionsClassifier createClassifier() {
    String apiKey = resolveApiKey();
    if (apiKey != null) {
      return GeminiDecisionsClassifier.builder().apiKey(apiKey).build();
    }
    String project = trimmedEnv("GOOGLE_CLOUD_PROJECT");
    if (project != null) {
      return GeminiDecisionsClassifier.builder()
          .vertexCredentials(
              VertexCredentials.builder().project(project).location("global").build())
          .build();
    }
    return GeminiDecisionsClassifier.builder().build();
  }

  /** Creates a {@link Gemini} model matching the active environment configuration. */
  public static Model createModel() {
    String apiKey = resolveApiKey();
    if (apiKey != null) {
      return new Gemini(LLM_MODEL_NAME, apiKey);
    }
    String project = trimmedEnv("GOOGLE_CLOUD_PROJECT");
    return new Gemini(
        LLM_MODEL_NAME,
        VertexCredentials.builder().project(project).location("global").build());
  }

  /** Runs a batch request combining {@link Choice}, {@link Binary}, and {@link Score} questions. */
  public static ClassifierResponse classifySupportTicket(Classifier classifier, String ticket) {
    Map<String, Question> questions =
        Map.of(
            "team",
            Choice.builder()
                .instructions("Which support team should handle this ticket?")
                .criterion("billing", "Invoices, refunds, or subscription charges")
                .criterion("technical", "API errors, outages, or product bugs")
                .criterion("general", "Account questions and anything else")
                .build(),
            "urgent",
            Binary.builder()
                .instructions("Does this ticket describe an active production outage or blocker?")
                .criteria("Production traffic is failing or core workflows are blocked.")
                .build(),
            "severity",
            Score.builder()
                .instructions("Rate the customer impact severity.")
                .criteria(
                    "Informational question or cosmetic issue",
                    "Minor degradation with a workaround",
                    "Major feature impaired for multiple users",
                    "Complete production outage")
                .build());
    ClassifierRequest request =
        ClassifierRequest.builder()
            .input(com.google.adk.kt.classifiers.ClassifierInput.of(ticket))
            .questions(questions)
            .build();
    try (CompletableFutureClassifier futureClassifier =
        CompletableFutureClassifier.of(classifier)) {
      return futureClassifier.classify(request).join();
    }
  }

  /** Builds a multi-branch {@link Workflow} routed by {@link ClassifierNode} instances. */
  public static Workflow createWorkflow(Classifier classifier, Model model) {
    ClassifierNode triage =
        ClassifierNode.builder()
            .name("triage")
            .classifier(classifier)
            .question(
                Choice.builder()
                    .instructions("Which team should handle this support ticket?")
                    .criterion("billing", "Invoices, refunds, or subscription charges")
                    .criterion("technical", "Bugs, errors, outages, or API problems")
                    .criterion("general", "Product questions and anything else")
                    .build())
            .answerKey("triage_answer")
            .build();
    ClassifierNode isUrgent =
        ClassifierNode.builder()
            .name("is_urgent")
            .classifier(classifier)
            .question(
                Binary.builder()
                    .instructions(
                        "Is this an outage, or does it block the customer's production use?")
                    .build())
            .threshold(0.7)
            .answerKey(URGENCY_KEY)
            .build();
    return Workflow.builder()
        .name("gemini_decisions_workflow")
        .edges(
            g -> {
              g.fromStart()
                  .chain(processInput(), triage)
                  .route(
                      r -> {
                        r.on("billing").then(billingAgent(model));
                        r.on("technical").then(isUrgent);
                        r.on("general").then(faqAgent(model));
                      });
              g.from(isUrgent)
                  .route(
                      r -> {
                        r.on(true).then(pageOncall());
                        r.on(false).then(engQueue());
                      });
            })
        .build();
  }

  /** Runs batch classification and workflow routing on sample support tickets. */
  public static void main(String[] args) {
    Classifier classifier = createClassifier();
    Model model = createModel();
    List<String> tickets =
        List.of(
            "My invoice charged me twice this month.",
            "The checkout API returns 500 for every request and production is down.",
            "Do you offer a dark mode theme?");

    System.out.println("=== Batch Classification");
    for (String ticket : tickets) {
      System.out.println("Ticket: " + ticket);
      ClassifierResponse batch = classifySupportTicket(classifier, ticket);
      for (Map.Entry<String, Answer> entry : batch.getAnswers().entrySet()) {
        System.out.println("  " + entry.getKey() + " -> " + formatAnswer(entry.getValue()));
      }
    }

    System.out.println("\n=== ClassifierNode Workflow Routing");
    Workflow workflow = createWorkflow(classifier, model);
    try (PublisherRunner runner =
        PublisherRunner.inMemory(
            App.builder().appName("gemini_decisions_workflow").rootNode(workflow).build())) {
      for (int index = 0; index < tickets.size(); index++) {
        String ticket = tickets.get(index);
        System.out.println("\n--- " + ticket);
        Content message = Content.fromText(Role.USER, ticket);
        for (Event event :
            Flux.from(runner.runAsync("user", "session_" + index, null, message)).toIterable()) {
          String text = event.contentText(" ");
          if (!text.isBlank()) {
            System.out.println("[" + event.getAuthor() + "] " + text);
          }
        }
      }
    }
  }

  private static String formatAnswer(Answer answer) {
    if (answer instanceof ChoiceAnswer choice) {
      return "choice=" + choice.getChoice() + " (" + choice.getProbabilities() + ")";
    }
    if (answer instanceof BinaryAnswer binary) {
      return "probability=" + binary.getProbability();
    }
    if (answer instanceof ScoreAnswer score) {
      return "score=" + score.getScore();
    }
    if (answer instanceof RefusalAnswer) {
      return "refused";
    }
    return answer.toString();
  }

  private static String resolveApiKey() {
    String googleKey = trimmedEnv("GOOGLE_API_KEY");
    return googleKey != null ? googleKey : trimmedEnv("GEMINI_API_KEY");
  }

  private static String trimmedEnv(String name) {
    String value = System.getenv(name);
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private static FunctionNode<String, Event> processInput() {
    return FunctionNodes.of(
        "process_input",
        String.class,
        Event.class,
        (ctx, ticket) ->
            Event.builder()
                .output(ticket)
                .actions(EventActions.builder().stateDelta(Map.of("ticket", ticket)).build())
                .build());
  }

  private static FunctionNode<String, Event> pageOncall() {
    return FunctionNodes.of(
        "page_oncall",
        String.class,
        Event.class,
        (ctx, ticket) -> {
          Map<?, ?> answer = (Map<?, ?>) ctx.getState().get(URGENCY_KEY);
          String urgency =
              NumberFormat.getPercentInstance(Locale.ROOT).format(answer.get("probability"));
          return message("Paged the on-call engineer (urgency " + urgency + "): " + ticket);
        });
  }

  private static FunctionNode<String, Event> engQueue() {
    return FunctionNodes.of(
        "eng_queue",
        String.class,
        Event.class,
        (ctx, ticket) -> message("Filed in the engineering queue: " + ticket));
  }

  private static Event message(String text) {
    return Event.builder().content(Content.fromText(Role.MODEL, text)).build();
  }

  private static LlmAgent billingAgent(Model model) {
    return LlmAgent.builder()
        .name("billing_agent")
        .model(model)
        .instruction("You are a billing specialist. Reply concisely to: {ticket}")
        .build();
  }

  private static LlmAgent faqAgent(Model model) {
    return LlmAgent.builder()
        .name("faq_agent")
        .model(model)
        .instruction("You answer general product questions concisely. Reply to: {ticket}")
        .build();
  }

  private GeminiDecisionsWorkflowDemoJava() {}
}
