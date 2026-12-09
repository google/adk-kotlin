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

import kotlin.jvm.JvmSynthetic

/**
 * Returns the IO failure that shows the live socket itself was lost, such as a peer that reset or
 * closed the connection without a close frame, or null when this failure is not a socket loss.
 * Failures a new connection would hit again, such as a failed TLS handshake, an auth error, or a
 * close the server sent, return null.
 */
@JvmSynthetic internal expect fun Throwable.liveSocketLossCause(): Throwable?
