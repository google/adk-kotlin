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

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.artifacts.ArtifactService
import com.google.adk.kt.artifacts.InMemoryArtifactService
import com.google.adk.kt.events.Event
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.SaveHookArtifactService
import com.google.adk.kt.testing.storedBytes
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Role
import java.io.File
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

@OptIn(FrameworkInternalApi::class)
class VisualFramesTest {

  @Test
  fun packVisualFrames_mixedMimeTypes_roundTripsToTheSameFrames() {
    val frames =
      listOf(
        frame("image/jpeg", "jpeg-bytes", timestampMillis = 1_000),
        frame("image/png", "png-bytes", timestampMillis = 2_000),
        frame("image/webp", "webp-bytes", timestampMillis = 3_000),
      )

    assertEquals(frames, unpack(packVisualFrames(frames).archive))
  }

  @Test
  fun packVisualFrames_singleFrame_roundTripsToTheSameFrame() {
    val frames = frames(count = 1)

    assertEquals(frames, unpack(packVisualFrames(frames).archive))
  }

  @Test
  fun packVisualFrames_twentyFiveFrames_keepTheirOrder() {
    val frames = frames(count = 25, step = 40)

    val archive = packVisualFrames(frames).archive

    assertEquals(frames, unpack(archive))
    assertEquals(
      List(25) { "frames/frame_${it.toString().padStart(4, '0')}.jpeg" } + "metadata.json",
      readArchive(archive).keys.toList(),
    )
  }

  @Test
  fun packVisualFrames_anyFrames_storesEveryMemberUncompressedWithItsCrc() {
    val archive =
      packVisualFrames(
          listOf(frame("image/png", "png-bytes"), frame(null, "unknown-bytes", timestampMillis = 1))
        )
        .archive

    readZipEntries(archive).forEach { (entry, data) ->
      assertEquals(ZipEntry.STORED, entry.method, entry.name)
      assertEquals(data.size.toLong(), entry.size, entry.name)
      assertEquals(data.size.toLong(), entry.compressedSize, entry.name)
      assertEquals(crc32(data), entry.crc, entry.name)
    }
  }

  @Test
  fun packVisualFrames_mimeType_namesTheFrameWithItsExtension() {
    val expectedExtensions =
      listOf(
        "image/jpeg" to "jpeg",
        // Two names for one encoding share an extension, so one sequence never mixes them.
        "image/jpg" to "jpeg",
        "image/png" to "png",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/svg+xml" to "svg",
        "image/bmp" to "bmp",
        "image/tiff" to "tiff",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "image/avif" to "avif",
        "IMAGE/PNG" to "png",
        "image/png;codecs=foo" to "png",
        "image/png " to "png",
        // An unknown mime type falls back rather than failing the whole sequence.
        "notamimetype" to "jpeg",
        "image/" to "jpeg",
        "" to "jpeg",
        null to "jpeg",
        "video/mp4" to "jpeg",
      )

    for ((mimeType, extension) in expectedExtensions) {
      assertEquals(
        "frames/frame_0000.$extension",
        firstMemberName(packVisualFrames(listOf(frame(mimeType))).archive),
        "mime type: $mimeType",
      )
    }
  }

  @Test
  fun packVisualFrames_mimeTypeWithPathSeparators_staysInTheFramesDirectory() {
    for (mimeType in listOf("image/../../etc/passwd", "image/..\\..\\etc\\passwd", "image/..")) {
      assertEquals(
        "frames/frame_0000.jpeg",
        firstMemberName(packVisualFrames(listOf(frame(mimeType))).archive),
        "mime type: $mimeType",
      )
    }
  }

  @Test
  fun packVisualFrames_fiveFramesAQuarterSecondApart_describesTheSequence() {
    val manifest =
      manifestOf(packVisualFrames(frames(count = 5, start = 10_000, step = 250)).archive)

    assertEquals("video_frame_sequence", manifest.getValue("type").jsonPrimitive.content)
    assertEquals(5, manifest.getValue("frameCount").jsonPrimitive.int)
    assertEquals(10_000, manifest.getValue("startTimestampMs").jsonPrimitive.long)
    assertEquals(11_000, manifest.getValue("endTimestampMs").jsonPrimitive.long)
    assertEquals(1_000, manifest.getValue("durationMs").jsonPrimitive.long)
    // Four intervals in one second, not five frames.
    assertEquals(4.0, manifest.getValue("estimatedFps").jsonPrimitive.double)
  }

  @Test
  fun packVisualFrames_rateBetweenHundredths_roundsToTheNearest() {
    val manifest = manifestOf(packVisualFrames(frames(count = 2, step = 150)).archive)

    // 1000 / 150 = 6.666..., which truncation would record as 6.66.
    assertEquals(6.67, manifest.getValue("estimatedFps").jsonPrimitive.double)
  }

  @Test
  fun packVisualFrames_singleFrame_reportsNoFrameRate() {
    val manifest = manifestOf(packVisualFrames(frames(count = 1)).archive)

    assertEquals(1, manifest.getValue("frameCount").jsonPrimitive.int)
    assertEquals(0, manifest.getValue("durationMs").jsonPrimitive.long)
    assertEquals(0.0, manifest.getValue("estimatedFps").jsonPrimitive.double)
  }

  @Test
  fun packVisualFrames_framesSharingOneTimestamp_reportNoFrameRate() {
    val manifest = manifestOf(packVisualFrames(frames(count = 3, step = 0)).archive)

    assertEquals(0, manifest.getValue("durationMs").jsonPrimitive.long)
    assertEquals(0.0, manifest.getValue("estimatedFps").jsonPrimitive.double)
    assertEquals(
      listOf(0L, 0L, 0L),
      manifest.getValue("frames").jsonArray.map {
        it.jsonObject.getValue("offsetMs").jsonPrimitive.long
      },
    )
  }

  @Test
  fun packVisualFrames_frameWithoutMimeType_recordsJpeg() {
    for (mimeType in listOf(null, "")) {
      val manifest = manifestOf(packVisualFrames(listOf(frame(mimeType))).archive)

      assertEquals(
        "image/jpeg",
        firstFrameEntry(manifest).getValue("mimeType").jsonPrimitive.content,
        "mime type: ${mimeType?.let { "\"$it\"" } ?: "null"}",
      )
    }
  }

  @Test
  fun packVisualFrames_upperCaseMimeType_recordsItLowercased() {
    val manifest = manifestOf(packVisualFrames(listOf(frame(mimeType = "IMAGE/PNG"))).archive)

    assertEquals("image/png", firstFrameEntry(manifest).getValue("mimeType").jsonPrimitive.content)
  }

  @Test
  fun packVisualFrames_twoFrames_writesTheManifestKeysInOrderWithTwoSpaceIndent() {
    val archive =
      packVisualFrames(
          listOf(
            frame("image/png", "a", timestampMillis = 1_000),
            frame("image/jpeg", "bc", timestampMillis = 1_500),
          )
        )
        .archive

    assertEquals(
      """
      {
        "formatVersion": 1,
        "type": "video_frame_sequence",
        "frameCount": 2,
        "startTimestampMs": 1000,
        "endTimestampMs": 1500,
        "durationMs": 500,
        "estimatedFps": 2.0,
        "frames": [
          {
            "frameIndex": 0,
            "offsetMs": 0,
            "fileName": "frames/frame_0000.png",
            "mimeType": "image/png",
            "sizeBytes": 1
          },
          {
            "frameIndex": 1,
            "offsetMs": 500,
            "fileName": "frames/frame_0001.jpeg",
            "mimeType": "image/jpeg",
            "sizeBytes": 2
          }
        ]
      }
      """
        .trimIndent(),
      readArchive(archive).getValue("metadata.json").decodeToString(),
    )
  }

  @Test
  fun packVisualFrames_twoFrames_returnsTheManifestWithoutFramesAsMetadata() {
    val packed =
      packVisualFrames(
        listOf(
          frame("image/png", "a", timestampMillis = 1_000),
          frame("image/jpeg", "bc", timestampMillis = 1_500),
        )
      )

    assertEquals(
      mapOf(
        "formatVersion" to 1L,
        "type" to "video_frame_sequence",
        "frameCount" to 2L,
        "startTimestampMs" to 1_000L,
        "endTimestampMs" to 1_500L,
        "durationMs" to 500L,
        "estimatedFps" to 2.0,
      ),
      packed.metadata,
    )
    assertEquals(manifestOf(packed.archive).keys.toList() - "frames", packed.metadata.keys.toList())
  }

  @Test
  fun packVisualFrames_metadata_doesNotGrowWithTheFrameCount() {
    // Some stores cap custom metadata at a few kilobytes, which a per-frame index would pass.
    val short = packVisualFrames(frames(count = 2)).metadata
    val long = packVisualFrames(frames(count = AudioCacheManager.MAX_VISUAL_FRAMES)).metadata

    assertEquals(short.keys, long.keys)
    assertTrue(anyToJsonElement(long).toString().encodeToByteArray().size < 1024)
  }

  @Test
  fun packVisualFrames_emptyList_throws() {
    val error = assertFailsWith<IllegalArgumentException> { packVisualFrames(emptyList()) }

    assertEquals("Cannot pack an empty frame list.", error.message)
  }

  @Test
  fun packVisualFrames_decreasingTimestamps_throws() {
    val frames =
      listOf(
        frame("image/jpeg", timestampMillis = 5_000),
        frame("image/jpeg", timestampMillis = 4_900),
      )

    val error = assertFailsWith<IllegalArgumentException> { packVisualFrames(frames) }

    assertEquals("Frame timestamps must be non-decreasing (frame 1).", error.message)
  }

  @Test
  fun packVisualFrames_frameWithEmptyBytes_throws() {
    val frames = frames(count = 3).toMutableList()
    frames[1] =
      VisualFrame(Blob(mimeType = "image/jpeg", data = ByteArray(0)), frames[1].timestampMillis)

    val error = assertFailsWith<IllegalArgumentException> { packVisualFrames(frames) }

    assertEquals("Frame 1 must contain non-empty byte data.", error.message)
  }

  @Test
  fun packVisualFrames_frameWithNullBytes_throws() {
    val frames =
      listOf(VisualFrame(Blob(mimeType = "image/jpeg", data = null), timestampMillis = 1_000))

    val error = assertFailsWith<IllegalArgumentException> { packVisualFrames(frames) }

    assertEquals("Frame 0 must contain non-empty byte data.", error.message)
  }

  @Test
  fun packVisualFrames_referenceArchiveFrames_writesTheSameMembersAndManifestBytes() {
    val reference = readArchive(referenceArchive())

    val packedFrames = packVisualFrames(REFERENCE_FRAMES)
    val packed = readArchive(packedFrames.archive)

    // The reference packer returns its manifest without the frame list as the metadata.
    assertEquals(
      JsonObject(manifestOf(referenceArchive()) - "frames"),
      anyToJsonElement(packedFrames.metadata),
    )
    assertEquals(reference.keys.toList(), packed.keys.toList())
    assertEquals(
      reference.getValue("metadata.json").decodeToString(),
      packed.getValue("metadata.json").decodeToString(),
    )
    for ((name, data) in reference) {
      assertContentEquals(data, packed.getValue(name), name)
    }
  }

  @Test
  fun flush_imageFrames_archiveUnpacksToTheFramesSentInOrder(): Unit = runBlocking {
    val artifacts = InMemoryArtifactService()
    val context = liveContext(artifacts)
    val manager = AudioCacheManager(context)
    val sent =
      listOf(
        Blob(mimeType = "image/jpeg", data = "jpeg-frame".encodeToByteArray()),
        Blob(mimeType = "image/png", data = "png-frame".encodeToByteArray()),
      )
    for (frame in sent) manager.cacheVideoInput(frame)

    val event = manager.flush().single()

    val archive = assertNotNull(artifacts.storedBytes(event, context.session.key))
    assertEquals(sent, unpack(archive).map { it.blob })
    // The event, the artifact's name and the manifest all carry the first frame's time.
    val start = manifestOf(archive).getValue("startTimestampMs").jsonPrimitive.long
    assertEquals(event.timestamp, start)
    assertEquals(
      "adk_live_visual_storage_input_visual_$start.zip#0",
      event.content?.parts?.single()?.fileData?.fileUri?.substringAfterLast('/'),
    )
  }

  @Test
  fun flush_imageFrames_savesTheManifestWithoutFramesAsCustomMetadata(): Unit = runBlocking {
    val artifacts = InMemoryArtifactService()
    val context = liveContext(artifacts)
    val manager = AudioCacheManager(context)
    manager.cacheVideoInput(Blob(mimeType = "image/jpeg", data = "frame_1".encodeToByteArray()))
    manager.cacheVideoInput(Blob(mimeType = "image/png", data = "frame_2".encodeToByteArray()))

    val event = manager.flush().single()

    val archive = assertNotNull(artifacts.storedBytes(event, context.session.key))
    val reference = event.content?.parts?.single()?.fileData?.fileUri?.substringAfterLast('/')
    val filename = assertNotNull(reference).substringBefore('#')
    val version = assertNotNull(artifacts.getArtifactVersion(context.session.key, filename))
    assertEquals(
      JsonObject(manifestOf(archive) - "frames"),
      anyToJsonElement(version.customMetadata),
    )
  }

  @Test
  fun flush_afterAFailedSave_dropsThatSavesFrames(): Unit = runBlocking {
    val artifacts = InMemoryArtifactService()
    val context = liveContext(SaveHookArtifactService(artifacts) { if (it == 0) error("failed") })
    val manager = AudioCacheManager(context)
    manager.cacheVideoInput(Blob(mimeType = "image/jpeg", data = "first".encodeToByteArray()))
    val failed = manager.flush()
    manager.cacheVideoInput(Blob(mimeType = "image/jpeg", data = "second".encodeToByteArray()))

    val event = manager.flush().single()

    assertEquals(emptyList(), failed)
    val archive = assertNotNull(artifacts.storedBytes(event, context.session.key))
    assertEquals(listOf("second"), unpack(archive).map { it.blob.data?.decodeToString() })
  }

  @Test
  fun write_framesStampedBackwards_savesNonDecreasingOffsets(): Unit = runBlocking {
    // The wall clock can step back, and the archive rejects a decreasing time.
    val artifacts = InMemoryArtifactService()
    val context = liveContext(artifacts)
    val frames =
      listOf(100_000L, 99_000L, 101_000L).map { time ->
        RealtimeCacheEntry(Role.USER, Blob(mimeType = "image/jpeg", data = byteArrayOf(1)), time)
      }
    val saved = mutableListOf<Event>()

    AudioCacheManager(context).write(
      AudioCacheManager.TakenBlobs(input = emptyList(), output = emptyList(), frames = frames)
    ) {
      saved += it
    }

    val archive = assertNotNull(artifacts.storedBytes(saved.single(), context.session.key))
    assertEquals(
      listOf(0L, 0L, 1_000L),
      manifestOf(archive).getValue("frames").jsonArray.map {
        it.jsonObject.getValue("offsetMs").jsonPrimitive.long
      },
    )
  }

  private companion object {
    // Written by ADK Python 2.15.0's pack_visual_frames (google.adk.live._visual_frames) from these
    // frames, whose times it stores as whole milliseconds:
    // frames = [
    //     VisualFrame(blob=types.Blob(data=b'jpeg-frame-0', mime_type='image/jpeg'),
    //                 timestamp=1760000000.0006),
    //     VisualFrame(blob=types.Blob(data=b'jpg-frame-1', mime_type='image/jpg'),
    //                 timestamp=1760000000.25),
    //     VisualFrame(blob=types.Blob(data=b'png-frame-2', mime_type='IMAGE/PNG;foo=bar'),
    //                 timestamp=1760000000.5),
    //     VisualFrame(blob=types.Blob(data=b'webp-frame-3', mime_type='image/webp'),
    //                 timestamp=1760000000.5),
    // ]
    // archive, _ = pack_visual_frames(frames)
    // print(base64.b64encode(archive).decode())
    private const val REFERENCE_ARCHIVE =
      "UEsDBBQAAAAAAFqJeV2Vg1ChDAAAAAwAAAAWAAAAZnJhbWVzL2ZyYW1lXzAwMDAuanBlZ2pwZWctZnJhbWUtMFBL" +
        "AwQUAAAAAABaiXldCpa+iQsAAAALAAAAFgAAAGZyYW1lcy9mcmFtZV8wMDAxLmpwZWdqcGctZnJhbWUtMVBLAwQU" +
        "AAAAAABaiXldpOqJZQsAAAALAAAAFQAAAGZyYW1lcy9mcmFtZV8wMDAyLnBuZ3BuZy1mcmFtZS0yUEsDBBQAAAAA" +
        "AFqJeV11YjJfDAAAAAwAAAAWAAAAZnJhbWVzL2ZyYW1lXzAwMDMud2VicHdlYnAtZnJhbWUtM1BLAwQUAAAAAABa" +
        "iXldqbJQrEsDAABLAwAADQAAAG1ldGFkYXRhLmpzb257CiAgImZvcm1hdFZlcnNpb24iOiAxLAogICJ0eXBlIjog" +
        "InZpZGVvX2ZyYW1lX3NlcXVlbmNlIiwKICAiZnJhbWVDb3VudCI6IDQsCiAgInN0YXJ0VGltZXN0YW1wTXMiOiAx" +
        "NzYwMDAwMDAwMDAxLAogICJlbmRUaW1lc3RhbXBNcyI6IDE3NjAwMDAwMDA1MDAsCiAgImR1cmF0aW9uTXMiOiA0" +
        "OTksCiAgImVzdGltYXRlZEZwcyI6IDYuMDEsCiAgImZyYW1lcyI6IFsKICAgIHsKICAgICAgImZyYW1lSW5kZXgi" +
        "OiAwLAogICAgICAib2Zmc2V0TXMiOiAwLAogICAgICAiZmlsZU5hbWUiOiAiZnJhbWVzL2ZyYW1lXzAwMDAuanBl" +
        "ZyIsCiAgICAgICJtaW1lVHlwZSI6ICJpbWFnZS9qcGVnIiwKICAgICAgInNpemVCeXRlcyI6IDEyCiAgICB9LAog" +
        "ICAgewogICAgICAiZnJhbWVJbmRleCI6IDEsCiAgICAgICJvZmZzZXRNcyI6IDI0OSwKICAgICAgImZpbGVOYW1l" +
        "IjogImZyYW1lcy9mcmFtZV8wMDAxLmpwZWciLAogICAgICAibWltZVR5cGUiOiAiaW1hZ2UvanBnIiwKICAgICAg" +
        "InNpemVCeXRlcyI6IDExCiAgICB9LAogICAgewogICAgICAiZnJhbWVJbmRleCI6IDIsCiAgICAgICJvZmZzZXRN" +
        "cyI6IDQ5OSwKICAgICAgImZpbGVOYW1lIjogImZyYW1lcy9mcmFtZV8wMDAyLnBuZyIsCiAgICAgICJtaW1lVHlw" +
        "ZSI6ICJpbWFnZS9wbmc7Zm9vPWJhciIsCiAgICAgICJzaXplQnl0ZXMiOiAxMQogICAgfSwKICAgIHsKICAgICAg" +
        "ImZyYW1lSW5kZXgiOiAzLAogICAgICAib2Zmc2V0TXMiOiA0OTksCiAgICAgICJmaWxlTmFtZSI6ICJmcmFtZXMv" +
        "ZnJhbWVfMDAwMy53ZWJwIiwKICAgICAgIm1pbWVUeXBlIjogImltYWdlL3dlYnAiLAogICAgICAic2l6ZUJ5dGVz" +
        "IjogMTIKICAgIH0KICBdCn1QSwECFAMUAAAAAABaiXldlYNQoQwAAAAMAAAAFgAAAAAAAAAAAAAAgAEAAAAAZnJh" +
        "bWVzL2ZyYW1lXzAwMDAuanBlZ1BLAQIUAxQAAAAAAFqJeV0Klr6JCwAAAAsAAAAWAAAAAAAAAAAAAACAAUAAAABm" +
        "cmFtZXMvZnJhbWVfMDAwMS5qcGVnUEsBAhQDFAAAAAAAWol5XaTqiWULAAAACwAAABUAAAAAAAAAAAAAAIABfwAA" +
        "AGZyYW1lcy9mcmFtZV8wMDAyLnBuZ1BLAQIUAxQAAAAAAFqJeV11YjJfDAAAAAwAAAAWAAAAAAAAAAAAAACAAb0A" +
        "AABmcmFtZXMvZnJhbWVfMDAwMy53ZWJwUEsBAhQDFAAAAAAAWol5XamyUKxLAwAASwMAAA0AAAAAAAAAAAAAAIAB" +
        "/QAAAG1ldGFkYXRhLmpzb25QSwUGAAAAAAUABQBKAQAAcwQAAAAA"

    private val REFERENCE_FRAMES =
      listOf(
        frame("image/jpeg", "jpeg-frame-0", timestampMillis = 1_760_000_000_001),
        frame("image/jpg", "jpg-frame-1", timestampMillis = 1_760_000_000_250),
        frame("IMAGE/PNG;foo=bar", "png-frame-2", timestampMillis = 1_760_000_000_500),
        frame("image/webp", "webp-frame-3", timestampMillis = 1_760_000_000_500),
      )

    fun referenceArchive(): ByteArray = Base64.getDecoder().decode(REFERENCE_ARCHIVE)

    /** A live run's context that saves to [artifacts]. */
    fun liveContext(artifacts: ArtifactService) =
      testInvocationContext(agent = DummyAgent(name = "agent"), artifactService = artifacts).apply {
        openLiveRun(LiveRequestQueue())
      }

    fun frame(mimeType: String?, data: String = "x", timestampMillis: Long = 0): VisualFrame =
      VisualFrame(Blob(mimeType = mimeType, data = data.encodeToByteArray()), timestampMillis)

    /** Frames whose bytes name their index. */
    fun frames(count: Int, start: Long = 100_000, step: Long = 200): List<VisualFrame> =
      List(count) { index -> frame("image/jpeg", "frame-$index-payload", start + index * step) }

    /**
     * Reads [archive] with the JDK's reader, which locates members through the central directory.
     */
    fun readZipEntries(archive: ByteArray): List<Pair<ZipEntry, ByteArray>> {
      val file = File.createTempFile("visual-frames", ".zip")
      try {
        file.writeBytes(archive)
        return ZipFile(file).use { zip ->
          zip.entries().toList().map { entry ->
            entry to
              checkNotNull(zip.getInputStream(entry)) { "Missing stream for ${entry.name}" }
                .use { it.readBytes() }
          }
        }
      } finally {
        file.delete()
      }
    }

    /** Returns each member's bytes by name, in archive order. */
    fun readArchive(archive: ByteArray): Map<String, ByteArray> =
      readZipEntries(archive).associate { (entry, data) -> entry.name to data }

    fun firstMemberName(archive: ByteArray): String = readArchive(archive).keys.first()

    fun manifestOf(archive: ByteArray): JsonObject =
      Json.parseToJsonElement(readArchive(archive).getValue("metadata.json").decodeToString())
        .jsonObject

    fun firstFrameEntry(manifest: JsonObject): JsonObject =
      manifest.getValue("frames").jsonArray.first().jsonObject

    /** Rebuilds the frames an archive holds from its manifest, as a reader would. */
    fun unpack(archive: ByteArray): List<VisualFrame> {
      val members = readArchive(archive)
      val manifest =
        Json.parseToJsonElement(members.getValue("metadata.json").decodeToString()).jsonObject
      val start = manifest.getValue("startTimestampMs").jsonPrimitive.long
      return manifest.getValue("frames").jsonArray.map {
        val entry = it.jsonObject
        VisualFrame(
          Blob(
            mimeType = entry.getValue("mimeType").jsonPrimitive.content,
            data = members.getValue(entry.getValue("fileName").jsonPrimitive.content),
          ),
          start + entry.getValue("offsetMs").jsonPrimitive.long,
        )
      }
    }

    fun crc32(data: ByteArray): Long = CRC32().apply { update(data) }.value
  }
}
