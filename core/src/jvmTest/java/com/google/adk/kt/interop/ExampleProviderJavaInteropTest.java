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

package com.google.adk.kt.interop;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.kt.examples.Example;
import com.google.adk.kt.examples.ExampleProvider;
import com.google.adk.kt.types.Content;
import com.google.common.collect.ImmutableList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Implements an example provider in plain Java, against only the Java-facing surface. */
@RunWith(JUnit4.class)
public final class ExampleProviderJavaInteropTest {

  private static final Example ROLL =
      new Example(
          Content.fromText("user", "Roll a die"),
          ImmutableList.of(Content.fromText("model", "It's a 4.")));

  @Test
  public void getExamples_javaProvider_returnsItsExamplesForTheQuery() {
    ExampleProvider provider = new QueryEchoProvider();

    List<Example> examples = getExamples(provider, "roll");

    assertThat(examples)
        .containsExactly(new Example(Content.fromText("user", "roll"), ImmutableList.of()), ROLL)
        .inOrder();
  }

  @Test
  public void getExamples_failedFuture_throwsItsError() {
    ExampleProvider provider =
        new FutureProvider(
            CompletableFuture.failedFuture(new IllegalStateException("store unavailable")));

    IllegalStateException thrown =
        assertThrows(IllegalStateException.class, () -> getExamples(provider, "roll"));

    assertThat(thrown).hasMessageThat().isEqualTo("store unavailable");
  }

  @Test
  public void getExamples_futureCompletedWithNull_throwsIllegalStateException() {
    ExampleProvider provider = new FutureProvider(CompletableFuture.completedFuture(null));

    IllegalStateException thrown =
        assertThrows(IllegalStateException.class, () -> getExamples(provider, "roll"));

    assertThat(thrown).hasMessageThat().contains("empty list");
  }

  private static List<Example> getExamples(ExampleProvider provider, String query) {
    return AsyncJavaHelpers.await(c -> provider.getExamples(query, c));
  }

  /** Returns an example built from the query, then a fixed one. */
  private static final class QueryEchoProvider extends BaseFutureExampleProvider {
    @Override
    protected CompletableFuture<List<Example>> getExamplesAsync(String query) {
      return CompletableFuture.supplyAsync(() ->
          ImmutableList.of(new Example(Content.fromText("user", query), ImmutableList.of()), ROLL));
    }
  }

  /** Returns the same future for every query. */
  private static final class FutureProvider extends BaseFutureExampleProvider {
    private final CompletableFuture<List<Example>> future;

    FutureProvider(CompletableFuture<List<Example>> future) {
      this.future = future;
    }

    @Override
    protected CompletableFuture<List<Example>> getExamplesAsync(String query) {
      return future;
    }
  }
}
