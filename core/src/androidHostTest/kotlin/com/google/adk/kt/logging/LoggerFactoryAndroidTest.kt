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

package com.google.adk.kt.logging

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

@RunWith(AndroidJUnit4::class)
class LoggerFactoryAndroidTest {

  private class TagDefaultInfo

  private class TagDebug

  private class TagVerbose

  private class TagError

  private class TagThrows

  private class TagPriorityAndCause

  private class TagDynamic

  private class TagWithNameExceedingTwentyThreeChars

  @Before
  fun setUp() {
    ShadowLog.clear()
  }

  @After
  fun tearDown() {
    ShadowLog.clear()
  }

  @Test
  fun getLogger_namedClass_usesTheSimpleName() {
    val logger = LoggerFactory.getLogger(LoggerFactoryAndroidTest::class)

    assertEquals("LoggerFactoryAndroidTest", logger.name)
  }

  @Test
  fun getLogger_anonymousClass_usesUnknown() {
    val anonymous = object {}

    val logger = LoggerFactory.getLogger(anonymous::class)

    assertEquals("Unknown", logger.name)
  }

  @Test
  fun log_defaultThresholdInfo_skipsTraceAndDebugLambdas() {
    val logger = LoggerFactory.getLogger(TagDefaultInfo::class)
    val evaluated = mutableListOf<Level>()

    for (level in Level.entries) {
      logger.log(level) {
        evaluated.add(level)
        "msg-$level"
      }
    }

    assertEquals(listOf(Level.INFO, Level.WARN, Level.ERROR), evaluated)
    assertEquals(3, ShadowLog.getLogsForTag(logger.name).size)
  }

  @Test
  fun log_debugThreshold_evaluatesDebugAndAboveButSkipsTrace() {
    val logger = LoggerFactory.getLogger(TagDebug::class)
    ShadowLog.setLoggable(logger.name, Log.DEBUG)
    val evaluated = mutableListOf<Level>()

    for (level in Level.entries) {
      logger.log(level) {
        evaluated.add(level)
        "msg-$level"
      }
    }

    assertEquals(listOf(Level.DEBUG, Level.INFO, Level.WARN, Level.ERROR), evaluated)
  }

  @Test
  fun log_verboseThreshold_evaluatesAllLevels() {
    val logger = LoggerFactory.getLogger(TagVerbose::class)
    ShadowLog.setLoggable(logger.name, Log.VERBOSE)
    val evaluated = mutableListOf<Level>()

    for (level in Level.entries) {
      logger.log(level) {
        evaluated.add(level)
        "msg-$level"
      }
    }

    assertEquals(Level.entries, evaluated)
  }

  @Test
  fun log_errorThreshold_evaluatesOnlyError() {
    val logger = LoggerFactory.getLogger(TagError::class)
    ShadowLog.setLoggable(logger.name, Log.ERROR)
    val evaluated = mutableListOf<Level>()

    for (level in Level.entries) {
      logger.log(level) {
        evaluated.add(level)
        "msg-$level"
      }
    }

    assertEquals(listOf(Level.ERROR), evaluated)
  }

  @Test
  fun log_mapsPrioritiesAndForwardsCause() {
    val logger = LoggerFactory.getLogger(TagPriorityAndCause::class)
    ShadowLog.setLoggable(logger.name, Log.VERBOSE)
    val cause = IllegalStateException("boom")

    logger.trace(cause) { "t" }
    logger.debug(cause) { "d" }
    logger.info(cause) { "i" }
    logger.warn(cause) { "w" }
    logger.error(cause) { "e" }

    val logs = ShadowLog.getLogsForTag(logger.name)
    assertEquals(
      listOf(Log.VERBOSE, Log.DEBUG, Log.INFO, Log.WARN, Log.ERROR),
      logs.map { it.type },
    )
    for (entry in logs) {
      assertSame(cause, entry.throwable)
    }
  }

  @Test
  fun log_throwingLambda_caughtWhenEnabledAndSkippedWhenDisabled() {
    val logger = LoggerFactory.getLogger(TagThrows::class)

    logger.trace { throw AssertionError("disabled lambda must not run") }
    assertTrue(ShadowLog.getLogsForTag(logger.name).isEmpty())

    logger.info { throw RuntimeException("boom") }
    val logs = ShadowLog.getLogsForTag(logger.name)
    assertEquals(1, logs.size)
    assertTrue(logs[0].msg.startsWith("Log message evaluation failed:"))
  }

  @Test
  fun log_rechecksLoggableDynamicallyWithoutCaching() {
    val logger = LoggerFactory.getLogger(TagDynamic::class)
    var count = 0

    logger.trace {
      count++
      "t1"
    }
    assertEquals(0, count)

    ShadowLog.setLoggable(logger.name, Log.VERBOSE)
    logger.trace {
      count++
      "t2"
    }
    assertEquals(1, count)

    ShadowLog.setLoggable(logger.name, Log.ASSERT)
    logger.error {
      count++
      "e1"
    }
    assertEquals(1, count)
  }

  @Test
  fun log_tagLongerThan23Chars_succeedsOnApi26Plus() {
    val logger = LoggerFactory.getLogger(TagWithNameExceedingTwentyThreeChars::class)
    assertTrue(logger.name.length > 23)

    logger.info { "long-tag-ok" }

    assertEquals(1, ShadowLog.getLogsForTag(logger.name).size)
  }
}
