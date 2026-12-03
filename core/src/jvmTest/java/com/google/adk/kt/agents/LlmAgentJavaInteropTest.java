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

package com.google.adk.kt.agents;

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.kt.apps.App;
import com.google.adk.kt.events.Event;
import com.google.adk.kt.interop.AsyncJavaHelpers;
import com.google.adk.kt.interop.BasePublisherModel;
import com.google.adk.kt.models.LlmRequest;
import com.google.adk.kt.models.LlmResponse;
import com.google.adk.kt.runners.InMemoryRunner;
import com.google.adk.kt.types.Content;
import com.google.adk.kt.workflow.NodeConfig;
import com.google.adk.kt.workflow.RetryConfig;
import com.google.adk.kt.workflow.Workflow;
import com.google.common.collect.ImmutableList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Publisher;

/** Sets an {@link LlmAgent}'s node config from Java, through its builder. */
@RunWith(JUnit4.class)
public final class LlmAgentJavaInteropTest {

  /** A model that fails its first call and answers "recovered" afterwards. */
  private static final class FailsOnceModel extends BasePublisherModel {
    final AtomicInteger calls = new AtomicInteger();

    FailsOnceModel() {
      super("fails-once");
    }

    @Override
    protected Publisher<LlmResponse> generateContentJava(LlmRequest request, boolean stream) {
      if (calls.incrementAndGet() == 1) {
        throw new IllegalStateException("unavailable");
      }
      return AsyncJavaHelpers.publisherOf(
          ImmutableList.of(
              LlmResponse.builder().content(Content.fromText("model", "recovered")).build()));
    }
  }

  @Test
  public void builder_nodeConfigWithARetryPolicy_retriesTheAgentNode() {
    // Arrange
    FailsOnceModel model = new FailsOnceModel();
    NodeConfig config =
        NodeConfig.builder()
            .retryConfig(RetryConfig.builder().maxAttempts(2).initialDelayMillis(0).build())
            .timeoutMillis(10_000)
            .build();
    LlmAgent agent = LlmAgent.builder().name("worker").model(model).nodeConfig(config).build();
    Workflow workflow = Workflow.builder().name("wf").edges(g -> g.fromStart().then(agent)).build();

    // Act
    List<Event> events;
    try (InMemoryRunner runner =
        InMemoryRunner.builder()
            .app(App.builder().appName("wf").rootNode(workflow).build())
            .build()) {
      events =
          AsyncJavaHelpers.collect(
              runner.runAsync("user", "session", null, Content.fromText("user", "go"), null, null));
    }

    // Assert
    assertThat(agent.getConfig()).isEqualTo(config);
    assertThat(model.calls.get()).isEqualTo(2);
    assertThat(events.stream().map(Event::getErrorCode).filter(code -> code != null))
        .containsExactly("IllegalStateException");
  }
}
