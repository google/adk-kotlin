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

import com.google.genai.kotlin.GenAiApiException
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlin.jvm.JvmSynthetic

@JvmSynthetic
internal actual fun Throwable.liveSocketLossCause(): Throwable? {
  var loss: Throwable? = null
  // Bounded, so a cause chain that loops back on itself still ends.
  for (failure in generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH)) {
    when (failure) {
      // The server's verdict, a JVM error, a thread interrupt, or a TLS failure that would repeat.
      is Error,
      is GenAiApiException,
      is ClosedByInterruptException,
      is SSLHandshakeException,
      is SSLPeerUnverifiedException,
      is SSLKeyException,
      is SSLProtocolException -> return null
      // A bare IOException is not enough: an auth token refresh throws one for an HTTP error.
      is EOFException,
      is SocketException,
      is SocketTimeoutException,
      is ClosedChannelException,
      // Other SSLExceptions stay losses, since Conscrypt reports a peer reset as a plain one.
      is SSLException -> loss = failure
    }
  }
  return loss
}

/** How far down a cause chain [liveSocketLossCause] looks for the lost socket's IO failure. */
private const val MAX_CAUSE_DEPTH = 8
