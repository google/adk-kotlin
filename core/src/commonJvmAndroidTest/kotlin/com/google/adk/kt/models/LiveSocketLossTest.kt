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

package com.google.adk.kt.models

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.genai.kotlin.GenAiApiException
import java.io.EOFException
import java.io.IOError
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlin.test.Test

/** Covers which failures of a live socket count as the socket being lost. */
class LiveSocketLossTest {

  @Test
  fun lostSocket_isALoss() {
    val lost =
      listOf(
        EOFException(),
        ConnectException("Connection refused"),
        SocketException("Connection reset"),
        ClosedChannelException(),
        SocketTimeoutException(),
        // How TLS stacks report a peer that reset the connection mid-session.
        SSLException("Read error: Connection reset by peer"),
      )

    for (failure in lost) {
      assertWithMessage("$failure should be a loss")
        .that(failure.liveSocketLossCause())
        .isSameInstanceAs(failure)
    }
  }

  @Test
  fun wrappedLoss_returnsTheInnermostLoss() {
    val reset = SocketException("reset")
    val eof = EOFException()

    assertThat(IllegalStateException("outer", eof).liveSocketLossCause()).isSameInstanceAs(eof)
    assertThat(SSLException("outer", reset).liveSocketLossCause()).isSameInstanceAs(reset)
    assertThat(IOException("outer", eof).liveSocketLossCause()).isSameInstanceAs(eof)
  }

  @Test
  fun failureANewConnectionWouldRepeat_isNotALoss() {
    val permanent =
      listOf(
        // How an auth token refresh reports an HTTP error, such as missing scopes.
        IOException("Error getting access token: 404"),
        IOException("wrapped", IOException("400 invalid_grant")),
        SSLHandshakeException("handshake"),
        SSLPeerUnverifiedException("peer"),
        SSLKeyException("key"),
        SSLProtocolException("protocol"),
        UnknownHostException(),
        MalformedURLException(),
        ProtocolException(),
        IllegalStateException("wrapped", SSLHandshakeException("handshake")),
        SSLHandshakeException("handshake").apply { initCause(SocketException("reset")) },
        IOError(EOFException()),
      )

    for (failure in permanent) {
      assertWithMessage("$failure should not be a loss")
        .that(failure.liveSocketLossCause())
        .isNull()
    }
  }

  @Test
  fun threadInterrupt_isNotALoss() {
    val interrupts =
      listOf(
        InterruptedIOException("interrupted"),
        ClosedByInterruptException(),
        IllegalStateException("wrapped", ClosedByInterruptException()),
      )

    for (failure in interrupts) {
      assertWithMessage("$failure should not be a loss")
        .that(failure.liveSocketLossCause())
        .isNull()
    }
  }

  @Test
  fun serverCloseCausedByAnIoFailure_isNotALoss() {
    // A policy close is the server's verdict even when an IO error caused it; retrying would loop.
    val refusal =
      object : GenAiApiException(1008, "ConnectionClosed", "policy") {
        override val cause: Throwable = EOFException()
      }

    assertThat(refusal.liveSocketLossCause()).isNull()
  }

  @Test
  fun causeChainThatLoopsBackOnItself_endsAndIsNotALoss() {
    val looping =
      object : IllegalStateException("loops") {
        override val cause: Throwable
          get() = this
      }

    assertThat(looping.liveSocketLossCause()).isNull()
  }

  @Test
  fun causeDepthBoundary_stopsAtTheLimit() {
    fun wrapped(depth: Int, leaf: Throwable): Throwable =
      (1 until depth).fold(leaf) { cause, _ -> IllegalStateException("wrap", cause) }

    assertThat(wrapped(8, EOFException()).liveSocketLossCause())
      .isInstanceOf(EOFException::class.java)
    assertThat(wrapped(9, EOFException()).liveSocketLossCause()).isNull()
  }
}
