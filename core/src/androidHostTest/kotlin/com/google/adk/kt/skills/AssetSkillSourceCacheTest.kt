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

package com.google.adk.kt.skills

import android.content.res.AssetManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.withSettings

/** Unit tests verifying in-memory metadata caching behavior in [AssetSkillSource]. */
@RunWith(AndroidJUnit4::class)
class AssetSkillSourceCacheTest {

  private class FakeAssets {
    private val files = ConcurrentHashMap<String, ByteArray>()
    val listCalls = AtomicInteger()
    val openCalls = AtomicInteger()
    val openedPaths = CopyOnWriteArrayList<String>()

    val manager: AssetManager =
      mock(AssetManager::class.java, withSettings().stubOnly()).also { assets ->
        `when`(assets.list(anyString())).thenAnswer { invocation ->
          val dir = invocation.getArgument<String>(0)
          listCalls.incrementAndGet()
          val prefix = if (dir.isEmpty()) "" else "$dir/"
          files.keys
            .asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).substringBefore('/') }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .toList()
            .toTypedArray()
        }
        `when`(assets.open(anyString())).thenAnswer { invocation ->
          val path = invocation.getArgument<String>(0)
          openCalls.incrementAndGet()
          openedPaths.add(path)
          val bytes = files[path] ?: throw FileNotFoundException(path)
          ByteArrayInputStream(bytes)
        }
      }

    fun putFile(path: String, content: String) {
      files[path] = content.toByteArray(Charsets.UTF_8)
    }

    fun putSkill(
      baseDir: String,
      name: String,
      description: String = "Description for $name",
      body: String = "Instructions for $name",
    ) {
      val content = "---\nname: $name\ndescription: $description\n---\n\n$body"
      putFile("$baseDir/$name/SKILL.md", content)
    }

    fun resetCounts() {
      listCalls.set(0)
      openCalls.set(0)
      openedPaths.clear()
    }
  }

  @Test
  fun listFrontmatters_secondCallUsesCacheWithZeroAssetCalls() = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha")
    fake.putSkill("skills", "beta")
    val source = AssetSkillSource(fake.manager, "skills")

    val first = source.listFrontmatters().getOrThrow()
    assertThat(first.map { it.name }).containsExactly("alpha", "beta")
    assertThat(fake.listCalls.get()).isGreaterThan(0)
    assertThat(fake.openCalls.get()).isGreaterThan(0)

    fake.resetCounts()
    val second = source.listFrontmatters().getOrThrow()
    assertThat(second).isEqualTo(first)
    assertThat(fake.listCalls.get()).isEqualTo(0)
    assertThat(fake.openCalls.get()).isEqualTo(0)
  }

  @Test
  fun loadFrontmatter_hitsCachePopulatedByListFrontmatters() = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha")
    fake.putSkill("skills", "beta")
    val source = AssetSkillSource(fake.manager, "skills")

    source.listFrontmatters().getOrThrow()
    fake.resetCounts()

    val alpha = source.loadFrontmatter("alpha").getOrThrow()
    val beta = source.loadFrontmatter("beta").getOrThrow()
    assertThat(alpha.name).isEqualTo("alpha")
    assertThat(beta.name).isEqualTo("beta")
    assertThat(fake.listCalls.get()).isEqualTo(0)
    assertThat(fake.openCalls.get()).isEqualTo(0)
  }

  @Test
  fun listFrontmatters_reusesFrontmatterPopulatedByLoadFrontmatter() = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha")
    fake.putSkill("skills", "beta")
    val source = AssetSkillSource(fake.manager, "skills")

    source.loadFrontmatter("alpha").getOrThrow()
    fake.resetCounts()

    val all = source.listFrontmatters().getOrThrow()
    assertThat(all.map { it.name }).containsExactly("alpha", "beta")
    assertThat(fake.openedPaths).doesNotContain("skills/alpha/SKILL.md")
    assertThat(fake.openedPaths).contains("skills/beta/SKILL.md")
  }

  @Test
  fun listResources_cachesByNormalizedPath() = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha")
    fake.putFile("skills/alpha/references/guide.md", "guide")
    fake.putFile("skills/alpha/assets/logo.txt", "logo")
    val source = AssetSkillSource(fake.manager, "skills")

    val refsFirst = source.listResources("alpha", "references").getOrThrow()
    assertThat(refsFirst).containsExactly("references/guide.md")

    fake.resetCounts()
    val refsSecond = source.listResources("alpha", "references/").getOrThrow()
    val refsThird = source.listResources("alpha", "./references").getOrThrow()
    assertThat(refsSecond).isEqualTo(refsFirst)
    assertThat(refsThird).isEqualTo(refsFirst)
    assertThat(fake.listCalls.get()).isEqualTo(0)
    assertThat(fake.openCalls.get()).isEqualTo(0)

    val rootFirst = source.listResources("alpha", "").getOrThrow()
    assertThat(rootFirst).containsExactly("references/guide.md", "assets/logo.txt")

    fake.resetCounts()
    val rootSecond = source.listResources("alpha", ".").getOrThrow()
    assertThat(rootSecond).isEqualTo(rootFirst)
    assertThat(fake.listCalls.get()).isEqualTo(0)
    assertThat(fake.openCalls.get()).isEqualTo(0)
  }

  @Test
  fun loadResource_skipsSkillMdWhenCachedButReadsResourceBytesEveryTime() = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha")
    fake.putFile("skills/alpha/references/doc.txt", "v1")
    val source = AssetSkillSource(fake.manager, "skills")

    assertThat(source.loadResource("alpha", "references/doc.txt").getOrThrow().decodeToString())
      .isEqualTo("v1")
    fake.resetCounts()

    // Update the underlying fake bytes to confirm payloads are never cached.
    fake.putFile("skills/alpha/references/doc.txt", "v2")
    assertThat(source.loadResource("alpha", "references/doc.txt").getOrThrow().decodeToString())
      .isEqualTo("v2")
    assertThat(fake.openedPaths).doesNotContain("skills/alpha/SKILL.md")
    assertThat(fake.openedPaths).contains("skills/alpha/references/doc.txt")
    assertThat(fake.listCalls.get()).isEqualTo(0)
  }

  @Test
  fun loadInstructions_readsSkillMdEveryTimeAndWarmsFrontmatterCache() = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha", body = "first body")
    val source = AssetSkillSource(fake.manager, "skills")

    assertThat(source.loadInstructions("alpha").getOrThrow()).isEqualTo("first body")
    fake.resetCounts()

    fake.putSkill("skills", "alpha", body = "second body")
    assertThat(source.loadInstructions("alpha").getOrThrow()).isEqualTo("second body")
    assertThat(fake.openedPaths).contains("skills/alpha/SKILL.md")

    fake.resetCounts()
    val frontmatter = source.loadFrontmatter("alpha").getOrThrow()
    assertThat(frontmatter.name).isEqualTo("alpha")
    assertThat(fake.openCalls.get()).isEqualTo(0)
    assertThat(fake.listCalls.get()).isEqualTo(0)
  }

  @Test
  fun failures_areNotCached(): Unit = runBlocking {
    val fake = FakeAssets()
    val source = AssetSkillSource(fake.manager, "skills")

    // Missing base directory is not cached.
    assertThat(source.loadFrontmatter("alpha").isFailure).isTrue()
    assertThat(source.listFrontmatters().isFailure).isTrue()

    // Missing skill is not cached once base dir exists.
    fake.putSkill("skills", "existing")
    assertThat(source.loadFrontmatter("alpha").isFailure).isTrue()

    // Malformed skill is not cached (and prevents listFrontmatters from caching a partial list).
    fake.putFile("skills/alpha/SKILL.md", "not valid frontmatter")
    assertThat(source.loadFrontmatter("alpha").isFailure).isTrue()
    assertThat(source.listFrontmatters().isFailure).isTrue()

    // Once valid SKILL.md is provided, subsequent calls succeed.
    fake.putSkill("skills", "alpha")
    assertThat(source.loadFrontmatter("alpha").getOrThrow().name).isEqualTo("alpha")
    assertThat(source.listFrontmatters().getOrThrow().map { it.name })
      .containsExactly("alpha", "existing")

    // Missing resource directory is not cached.
    assertThat(source.listResources("alpha", "references").isFailure).isTrue()
    fake.putFile("skills/alpha/references/new.md", "hello")
    assertThat(source.listResources("alpha", "references").getOrThrow())
      .containsExactly("references/new.md")
  }

  @Test
  @Suppress("UNCHECKED_CAST")
  fun returnedLists_areUnmodifiable(): Unit = runBlocking {
    val fake = FakeAssets()
    fake.putSkill("skills", "alpha")
    fake.putFile("skills/alpha/references/doc.md", "doc")
    val source = AssetSkillSource(fake.manager, "skills")

    val frontmatters = source.listFrontmatters().getOrThrow() as MutableList<Frontmatter>
    assertFailsWith<UnsupportedOperationException> {
      frontmatters.add(Frontmatter(name = "injected", description = "should fail"))
    }
    val cachedFrontmatters = source.listFrontmatters().getOrThrow() as MutableList<Frontmatter>
    assertFailsWith<UnsupportedOperationException> { cachedFrontmatters.clear() }

    val resources = source.listResources("alpha", "references").getOrThrow() as MutableList<String>
    assertFailsWith<UnsupportedOperationException> { resources.add("references/injected.md") }
    val cachedResources =
      source.listResources("alpha", "references").getOrThrow() as MutableList<String>
    assertFailsWith<UnsupportedOperationException> { cachedResources.clear() }
  }

  @Test
  fun concurrentCalls_succeedWithConsistentResults(): Unit = runBlocking {
    val fake = FakeAssets()
    val skillNames = (0 until 10).map { "skill-$it" }
    for (name in skillNames) {
      fake.putSkill("skills", name)
      fake.putFile("skills/$name/references/info.txt", "info-$name")
    }
    val source = AssetSkillSource(fake.manager, "skills")

    val jobs =
      (0 until 32).map { i ->
        async(Dispatchers.Default) {
          val target = skillNames[i % skillNames.size]
          val all = source.listFrontmatters().getOrThrow()
          assertThat(all.map { it.name }).containsExactlyElementsIn(skillNames)

          val fm = source.loadFrontmatter(target).getOrThrow()
          assertThat(fm.name).isEqualTo(target)

          val resources = source.listResources(target, "references").getOrThrow()
          assertThat(resources).containsExactly("references/info.txt")

          val bytes = source.loadResource(target, "references/info.txt").getOrThrow()
          assertThat(bytes.decodeToString()).isEqualTo("info-$target")
        }
      }
    jobs.awaitAll()
  }
}
