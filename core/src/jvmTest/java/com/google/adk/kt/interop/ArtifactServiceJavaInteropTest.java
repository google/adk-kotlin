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
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;

import com.google.adk.kt.artifacts.ArtifactVersion;
import com.google.adk.kt.sessions.SessionKey;
import com.google.adk.kt.types.Part;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import kotlin.coroutines.EmptyCoroutineContext;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exercises artifact version metadata interop from plain Java against the Java-facing surface. */
@RunWith(JUnit4.class)
public final class ArtifactServiceJavaInteropTest {

  private static final SessionKey KEY = new SessionKey("app", "user", "session");

  private static final ArtifactVersion V0 =
      ArtifactVersion.builder()
          .version(0)
          .canonicalUri("test://report.txt/0")
          .createTimeEpochMillis(1_000L)
          .mimeType("text/plain")
          .customMetadata(Map.of("stage", "draft"))
          .build();

  private static final ArtifactVersion V2 =
      ArtifactVersion.builder()
          .version(2)
          .canonicalUri("test://report.txt/2")
          .createTimeEpochMillis(2_000L)
          .mimeType("text/plain")
          .customMetadata(Map.of("stage", "final"))
          .build();

  private static final List<ArtifactVersion> versions = List.of(V0, V2);

  @Test
  public void minimalSubclass_listAndGetArtifactVersion_failFuturesWithUnsupportedOperation() {
    try (CompletableFutureArtifactService service =
        CompletableFutureArtifactService.of(new MinimalArtifactService())) {
      ExecutionException listError =
          assertThrows(
              ExecutionException.class,
              () -> service.listArtifactVersions(KEY, "report.txt").get(5, SECONDS));
      ExecutionException getError =
          assertThrows(
              ExecutionException.class,
              () -> service.getArtifactVersion(KEY, "report.txt").get(5, SECONDS));

      assertThat(listError).hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
      assertThat(getError).hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
    }
  }

  @Test
  public void minimalSubclass_superDefaultVersionHooks_returnFailedFuturesWithoutThrowing() {
    SuperCallingArtifactService service = new SuperCallingArtifactService();

    CompletableFuture<List<ArtifactVersion>> listFuture =
        service.callDefaultListArtifactVersionsAsync(KEY, "report.txt");
    CompletableFuture<ArtifactVersion> getFuture =
        service.callDefaultGetArtifactVersionAsync(KEY, "report.txt", null);

    assertThat(listFuture.isCompletedExceptionally()).isTrue();
    assertThat(getFuture.isCompletedExceptionally()).isTrue();
    ExecutionException listError =
        assertThrows(ExecutionException.class, () -> listFuture.get(5, SECONDS));
    ExecutionException getError =
        assertThrows(ExecutionException.class, () -> getFuture.get(5, SECONDS));
    assertThat(listError).hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
    assertThat(getError).hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  public void listHookOverridden_listAndDerivedGetArtifactVersion_returnExpectedVersions()
      throws Exception {
    try (CompletableFutureArtifactService service =
        CompletableFutureArtifactService.of(new ListingArtifactService())) {
      assertThat(service.listArtifactVersions(KEY, "report.txt").get(5, SECONDS))
          .containsExactly(V0, V2)
          .inOrder();
      assertThat(service.getArtifactVersion(KEY, "report.txt").get(5, SECONDS)).isEqualTo(V2);
      assertThat(service.getArtifactVersion(KEY, "report.txt", Integer.valueOf(0)).get(5, SECONDS))
          .isEqualTo(V0);
      assertThat(service.getArtifactVersion(KEY, "report.txt", Integer.valueOf(1)).get(5, SECONDS))
          .isNull();
    }
  }

  @Test
  public void getHookOverriddenDirectly_getArtifactVersion_returnsOverrideResult()
      throws Exception {
    DirectGetArtifactService delegate = new DirectGetArtifactService();
    try (CompletableFutureArtifactService service = CompletableFutureArtifactService.of(delegate)) {
      ArtifactVersion found =
          service.getArtifactVersion(KEY, "report.txt", Integer.valueOf(7)).get(5, SECONDS);

      assertThat(found).isEqualTo(V0);
      assertThat(delegate.requestedVersions).containsExactly(7);
      ExecutionException listError =
          assertThrows(
              ExecutionException.class,
              () -> service.listArtifactVersions(KEY, "report.txt").get(5, SECONDS));
      assertThat(listError).hasCauseThat().isInstanceOf(UnsupportedOperationException.class);
    }
  }

  @Test
  public void completableFutureArtifactService_allVersionMetadataOverloads_callableFromJava()
      throws Exception {
    try (CompletableFutureArtifactService service =
        CompletableFutureArtifactService.of(new ListingArtifactService())) {
      assertThat(service.listArtifactVersions(KEY, "report.txt").get(5, SECONDS))
          .containsExactly(V0, V2)
          .inOrder();
      assertThat(
              service
                  .listArtifactVersions(KEY, "report.txt", EmptyCoroutineContext.INSTANCE)
                  .get(5, SECONDS))
          .containsExactly(V0, V2)
          .inOrder();

      assertThat(service.getArtifactVersion(KEY, "report.txt").get(5, SECONDS)).isEqualTo(V2);
      assertThat(service.getArtifactVersion(KEY, "report.txt", Integer.valueOf(0)).get(5, SECONDS))
          .isEqualTo(V0);
      assertThat(service.getArtifactVersion(KEY, "report.txt", (Integer) null).get(5, SECONDS))
          .isEqualTo(V2);
      assertThat(
              service
                  .getArtifactVersion(
                      KEY, "report.txt", Integer.valueOf(0), EmptyCoroutineContext.INSTANCE)
                  .get(5, SECONDS))
          .isEqualTo(V0);
    }
  }

  @Test
  public void saveHookOnly_saveArtifactWithCustomMetadata_savesThroughThreeArgumentHook()
      throws Exception {
    SavingArtifactService delegate = new SavingArtifactService();
    try (CompletableFutureArtifactService service = CompletableFutureArtifactService.of(delegate)) {
      Part part = Part.builder().text("draft").build();

      int version =
          service.saveArtifact(KEY, "report.txt", part, Map.of("stage", "draft")).get(5, SECONDS);

      assertThat(version).isEqualTo(3);
      assertThat(delegate.savedFilenames).containsExactly("report.txt");
    }
  }

  @Test
  public void metadataSaveHookOverridden_saveArtifact_passesCustomMetadataFromJava()
      throws Exception {
    MetadataSavingArtifactService delegate = new MetadataSavingArtifactService();
    try (CompletableFutureArtifactService service = CompletableFutureArtifactService.of(delegate)) {
      Part part = Part.builder().text("final").build();

      int first =
          service.saveArtifact(KEY, "report.txt", part, Map.of("stage", "draft")).get(5, SECONDS);
      int second =
          service
              .saveArtifact(
                  KEY, "report.txt", part, Map.of("stage", "final"), EmptyCoroutineContext.INSTANCE)
              .get(5, SECONDS);

      assertThat(first).isEqualTo(7);
      assertThat(second).isEqualTo(7);
      assertThat(delegate.savedMetadata)
          .containsExactly(Map.of("stage", "draft"), Map.of("stage", "final"))
          .inOrder();
    }
  }

  /** Overrides only the six required hooks to verify version metadata hooks stay optional. */
  private static class MinimalArtifactService extends BaseFutureArtifactService {
    @Override
    protected CompletableFuture<Integer> saveArtifactAsync(
        SessionKey sessionKey, String filename, Part artifact) {
      throw new AssertionError("Not called by these tests");
    }

    @Override
    protected CompletableFuture<Part> loadArtifactAsync(
        SessionKey sessionKey, String filename, Integer version) {
      throw new AssertionError("Not called by these tests");
    }

    @Override
    protected CompletableFuture<List<String>> listArtifactKeysAsync(SessionKey sessionKey) {
      throw new AssertionError("Not called by these tests");
    }

    @Override
    protected CompletableFuture<Void> deleteArtifactAsync(SessionKey sessionKey, String filename) {
      throw new AssertionError("Not called by these tests");
    }

    @Override
    protected CompletableFuture<List<Integer>> listVersionsAsync(
        SessionKey sessionKey, String filename) {
      throw new AssertionError("Not called by these tests");
    }

    @Override
    protected CompletableFuture<Part> saveAndReloadArtifactAsync(
        SessionKey sessionKey, String filename, Part artifact) {
      throw new AssertionError("Not called by these tests");
    }
  }

  /** Exposes super calls to the default version hooks to verify they return failed futures. */
  private static final class SuperCallingArtifactService extends MinimalArtifactService {
    CompletableFuture<List<ArtifactVersion>> callDefaultListArtifactVersionsAsync(
        SessionKey sessionKey, String filename) {
      return super.listArtifactVersionsAsync(sessionKey, filename);
    }

    CompletableFuture<ArtifactVersion> callDefaultGetArtifactVersionAsync(
        SessionKey sessionKey, String filename, Integer version) {
      return super.getArtifactVersionAsync(sessionKey, filename, version);
    }
  }

  /** Overrides only {@link #listArtifactVersionsAsync} so {@code getArtifactVersion} derives. */
  private static final class ListingArtifactService extends MinimalArtifactService {
    @Override
    protected CompletableFuture<List<ArtifactVersion>> listArtifactVersionsAsync(
        SessionKey sessionKey, String filename) {
      return CompletableFuture.completedFuture(versions);
    }
  }

  /** Overrides only the three-argument save hook, so a save with metadata falls back to it. */
  private static final class SavingArtifactService extends MinimalArtifactService {
    final List<String> savedFilenames = new ArrayList<>();

    @Override
    protected CompletableFuture<Integer> saveArtifactAsync(
        SessionKey sessionKey, String filename, Part artifact) {
      savedFilenames.add(filename);
      return CompletableFuture.completedFuture(3);
    }
  }

  /** Overrides the save hook that receives custom metadata. */
  private static final class MetadataSavingArtifactService extends MinimalArtifactService {
    final List<Map<String, Object>> savedMetadata = new ArrayList<>();

    @Override
    protected CompletableFuture<Integer> saveArtifactAsync(
        SessionKey sessionKey, String filename, Part artifact, Map<String, Object> customMetadata) {
      savedMetadata.add(customMetadata);
      return CompletableFuture.completedFuture(7);
    }
  }

  /** Overrides only {@link #getArtifactVersionAsync} directly. */
  private static final class DirectGetArtifactService extends MinimalArtifactService {
    final List<Integer> requestedVersions = new ArrayList<>();

    @Override
    protected CompletableFuture<ArtifactVersion> getArtifactVersionAsync(
        SessionKey sessionKey, String filename, Integer version) {
      requestedVersions.add(version);
      return CompletableFuture.completedFuture(V0);
    }
  }
}
