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

@file:OptIn(ExperimentalClassifierApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.models.GoogleCredentials
import com.google.auth.oauth2.ServiceAccountCredentials
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

private const val MAX_SUCCESS_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_BAD_REQUEST_BODY_BYTES = 64 * 1024
private const val MAX_OTHER_ERROR_DRAIN_BYTES = 4 * 1024
private const val IO_BUFFER_BYTES = 8 * 1024

internal actual fun defaultDecisionsTransport(): DecisionsTransport = JvmAndroidDecisionsTransport

internal actual fun defaultVertexAuthProvider(): VertexAuthProvider = JvmAndroidVertexAuthProvider

private object JvmAndroidDecisionsTransport : DecisionsTransport {
  override suspend fun post(
    url: String,
    headers: Map<String, String>,
    body: String,
    timeout: Duration?,
  ): DecisionsHttpResponse {
    val connection =
      try {
        URI.create(url).toURL().openConnection() as HttpURLConnection
      } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw GeminiDecisionsException(
          "Failed to initialize Gemini Decisions API connection.",
          cause = e,
        )
      } catch (e: IllegalArgumentException) {
        throw GeminiDecisionsException(
          "Failed to initialize Gemini Decisions API connection.",
          cause = e,
        )
      }
    val socketTracker = SocketTracker()
    if (connection is HttpsURLConnection) {
      val delegate =
        connection.sslSocketFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
      connection.sslSocketFactory = TrackingSSLSocketFactory(delegate, socketTracker)
    }
    return try {
      runCancellableIo(
        onCancel = {
          socketTracker.closeAll()
          disconnectQuietly(connection)
        }
      ) {
        try {
          executePost(connection, headers, body, timeout)
        } finally {
          socketTracker.closeAll()
          disconnectQuietly(connection)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: GeminiDecisionsException) {
      throw e
    } catch (e: IOException) {
      currentCoroutineContext().ensureActive()
      throw GeminiDecisionsException("Gemini Decisions API HTTP request failed.", cause = e)
    }
  }
}

private suspend fun <T> runCancellableIo(onCancel: () -> Unit = {}, block: () -> T): T {
  currentCoroutineContext().ensureActive()
  return suspendCancellableCoroutine { cont ->
    val workerThread = AtomicReference<Thread?>(null)
    cont.invokeOnCancellation {
      workerThread.getAndSet(null)?.interrupt()
      try {
        Dispatchers.IO.dispatch(EmptyCoroutineContext) { onCancel() }
      } catch (_: Exception) {}
    }
    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
      if (!cont.isActive) return@dispatch
      workerThread.set(Thread.currentThread())
      if (!cont.isActive) {
        workerThread.set(null)
        return@dispatch
      }
      try {
        val result = block()
        workerThread.set(null)
        Thread.interrupted()
        cont.resume(result)
      } catch (e: Throwable) {
        workerThread.set(null)
        Thread.interrupted()
        if (cont.isActive) {
          cont.resumeWithException(e)
        }
      } finally {
        workerThread.set(null)
      }
    }
  }
}

private class SocketTracker {
  private val lock = Any()
  private var closed = false
  private val sockets = mutableListOf<Socket>()

  fun track(socket: Socket): Socket {
    val shouldClose =
      synchronized(lock) {
        if (closed) {
          true
        } else {
          sockets.add(socket)
          false
        }
      }
    if (shouldClose) {
      closeSocketQuietly(socket)
    }
    return socket
  }

  fun closeAll() {
    val toClose =
      synchronized(lock) {
        closed = true
        sockets.toList().also { sockets.clear() }
      }
    for (socket in toClose) {
      closeSocketQuietly(socket)
    }
  }
}

private class TrackingSSLSocketFactory(
  private val delegate: SSLSocketFactory,
  private val tracker: SocketTracker,
) : SSLSocketFactory() {
  override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

  override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

  override fun createSocket(): Socket = tracker.track(delegate.createSocket())

  override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
    tracker.track(delegate.createSocket(s, host, port, autoClose))

  override fun createSocket(host: String, port: Int): Socket =
    tracker.track(delegate.createSocket(host, port))

  override fun createSocket(
    host: String,
    port: Int,
    localHost: InetAddress,
    localPort: Int,
  ): Socket = tracker.track(delegate.createSocket(host, port, localHost, localPort))

  override fun createSocket(host: InetAddress, port: Int): Socket =
    tracker.track(delegate.createSocket(host, port))

  override fun createSocket(
    address: InetAddress,
    port: Int,
    localAddress: InetAddress,
    localPort: Int,
  ): Socket = tracker.track(delegate.createSocket(address, port, localAddress, localPort))
}

private fun executePost(
  connection: HttpURLConnection,
  headers: Map<String, String>,
  body: String,
  timeout: Duration?,
): DecisionsHttpResponse {
  connection.requestMethod = "POST"
  connection.instanceFollowRedirects = false
  connection.doInput = true
  connection.doOutput = true
  connection.useCaches = false
  if (timeout != null) {
    val timeoutMs = timeout.inWholeMilliseconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    connection.connectTimeout = timeoutMs
    connection.readTimeout = timeoutMs
  }
  for ((name, value) in headers) {
    connection.setRequestProperty(name, value)
  }
  val payload = body.toByteArray(StandardCharsets.UTF_8)
  connection.setFixedLengthStreamingMode(payload.size)
  connection.outputStream.use { it.write(payload) }

  val statusCode = connection.responseCode
  val responseHeaders = collectHeaders(connection.headerFields)
  val responseBody = readResponseBody(connection, statusCode, responseHeaders)
  return DecisionsHttpResponse(
    statusCode = statusCode,
    body = responseBody,
    headers = responseHeaders,
  )
}

private fun collectHeaders(rawHeaders: Map<String?, List<String>>): Map<String, String> = buildMap {
  for ((name, values) in rawHeaders) {
    if (name == null) continue
    val first = values.firstOrNull { it.isNotBlank() } ?: continue
    put(name, first)
  }
}

private fun readResponseBody(
  connection: HttpURLConnection,
  statusCode: Int,
  responseHeaders: Map<String, String>,
): String {
  if (statusCode in 200..299) {
    val bytes =
      connection.inputStream.use { stream -> readBounded(stream, MAX_SUCCESS_BODY_BYTES + 1) }
    if (bytes.size > MAX_SUCCESS_BODY_BYTES) {
      throw GeminiDecisionsException(
        "Gemini Decisions API response exceeded maximum size limit.",
        requestId = extractRequestId(responseHeaders),
      )
    }
    return try {
      decodeUtf8Strictly(bytes)
    } catch (_: CharacterCodingException) {
      throw GeminiDecisionsException(
        "Gemini Decisions API returned invalid UTF-8 in response body.",
        requestId = extractRequestId(responseHeaders),
      )
    }
  }
  val errorStream = connection.errorStream ?: openInputStreamOrNull(connection) ?: return ""
  return errorStream.use { stream ->
    if (statusCode == 400) {
      val bytes = readBounded(stream, MAX_BAD_REQUEST_BODY_BYTES)
      try {
        decodeUtf8Strictly(bytes)
      } catch (_: CharacterCodingException) {
        ""
      }
    } else {
      drainBounded(stream, MAX_OTHER_ERROR_DRAIN_BYTES)
      ""
    }
  }
}

private fun decodeUtf8Strictly(bytes: ByteArray): String =
  StandardCharsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes))
    .toString()

private fun openInputStreamOrNull(connection: HttpURLConnection): InputStream? =
  try {
    connection.inputStream
  } catch (_: IOException) {
    null
  }

private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
  val output = ByteArrayOutputStream()
  val buffer = ByteArray(IO_BUFFER_BYTES)
  var remaining = maxBytes
  while (remaining > 0) {
    val toRead = minOf(buffer.size, remaining)
    val count = stream.read(buffer, 0, toRead)
    if (count < 0) break
    output.write(buffer, 0, count)
    remaining -= count
  }
  return output.toByteArray()
}

private fun drainBounded(stream: InputStream, maxBytes: Int) {
  val buffer = ByteArray(IO_BUFFER_BYTES)
  var remaining = maxBytes
  while (remaining > 0) {
    val toRead = minOf(buffer.size, remaining)
    val count = stream.read(buffer, 0, toRead)
    if (count < 0) break
    remaining -= count
  }
}

private fun closeSocketQuietly(socket: Socket) {
  try {
    socket.close()
  } catch (_: Exception) {}
}

private fun disconnectQuietly(connection: HttpURLConnection) {
  try {
    connection.disconnect()
  } catch (_: Exception) {}
}

private object JvmAndroidVertexAuthProvider : VertexAuthProvider {
  @Suppress("UnusedException") // Omitting cause avoids exposing raw OAuth HTTP bodies or tokens.
  override suspend fun acquireToken(credentials: GoogleCredentials?): VertexAuthToken {
    return try {
      runCancellableIo {
        val base = credentials ?: GoogleCredentials.getApplicationDefault()
        val scoped =
          if (base.createScopedRequired()) {
            base.createScoped(listOf(VERTEX_CLOUD_PLATFORM_SCOPE))
          } else {
            base
          }
        scoped.refreshIfExpired()
        val tokenValue =
          scoped.accessToken?.tokenValue?.takeIf { it.isNotBlank() }
            ?: throw GeminiDecisionsException(
              "Vertex AI credentials produced an empty access token."
            )
        val projectId =
          (scoped as? ServiceAccountCredentials)?.projectId?.trim()?.ifEmpty { null }
        val quotaProjectId = scoped.quotaProjectId?.trim()?.ifEmpty { null }
        VertexAuthToken(
          accessToken = tokenValue,
          quotaProjectId = quotaProjectId,
          projectId = projectId,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: GeminiDecisionsException) {
      throw e
    } catch (e: IOException) {
      currentCoroutineContext().ensureActive()
      throw GeminiDecisionsException("Failed to load or refresh Vertex AI credentials.")
    } catch (e: RuntimeException) {
      throw GeminiDecisionsException("Failed to resolve Vertex AI credentials.")
    }
  }
}
