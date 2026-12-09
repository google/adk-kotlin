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

package com.google.adk.kt.platform

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal actual fun storedZip(members: List<Pair<String, ByteArray>>): ByteArray {
  // 30 + 46 header bytes per member and a 22-byte end record avoid regrows for ASCII entry names.
  val initialCapacity =
    (22L + members.sumOf { (name, data) -> 30L + 46L + 2L * name.length + data.size })
      .coerceAtMost(Int.MAX_VALUE - 8L)
      .toInt()
  val buffer = ByteArrayOutputStream(initialCapacity)
  ZipOutputStream(buffer).use { zip ->
    for ((name, data) in members) {
      // A stored entry's header is written before its data, so its size and CRC are needed first.
      val entry =
        ZipEntry(name).apply {
          method = ZipEntry.STORED
          size = data.size.toLong()
          crc = CRC32().apply { update(data) }.value
        }
      zip.putNextEntry(entry)
      zip.write(data)
      zip.closeEntry()
    }
  }
  return buffer.toByteArray()
}
