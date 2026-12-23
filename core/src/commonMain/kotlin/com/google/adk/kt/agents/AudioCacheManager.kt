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

import com.google.adk.kt.artifacts.adkLiveArtifactReference
import com.google.adk.kt.events.Event
import com.google.adk.kt.logging.Logger
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.DEFAULT_AUDIO_INPUT_MIME_TYPE
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.errorprone.annotations.CanIgnoreReturnValue
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One chunk of realtime audio or one image frame, kept until the turn that produced it ends. */
internal class RealtimeCacheEntry(
  /** [Role.USER] for what the caller sent, [Role.MODEL] for audio the model spoke. */
  val role: String,
  val data: Blob,
  /** When the chunk was cached, in epoch milliseconds. */
  val timestamp: Long,
)

/**
 * One side's audio, or the caller's image frames, since the last flush.
 *
 * It lives on the [LiveRun], so a restarted turn keeps recording into it; a transfer or a completed
 * step saves it first, so the next agent starts empty. Its state stays private behind [add] and
 * [take], under a lock, because the send and receive coroutines both reach it.
 */
internal class RealtimeCache(private val maxEntries: Int = Int.MAX_VALUE) {
  init {
    require(maxEntries >= 1) { "maxEntries must be at least 1, was $maxEntries" }
  }

  private val lock = Mutex()
  private val entries = mutableListOf<RealtimeCacheEntry>()

  /**
   * Adds [blob] for [role], unless it holds no bytes, first dropping the oldest entries past
   * [maxEntries], and returns how many it dropped. An audio cache has no limit; it empties only
   * when a flush takes it.
   */
  @CanIgnoreReturnValue
  suspend fun add(role: String, blob: Blob): Int {
    // An empty chunk adds nothing and would otherwise save an empty recording or frame.
    if ((blob.data?.size ?: 0) == 0) return 0
    return lock.withLock {
      val excess = (entries.size + 1 - maxEntries).coerceAtLeast(0)
      entries.subList(0, excess).clear()
      entries.add(RealtimeCacheEntry(role, blob, Clock.System.now().toEpochMilliseconds()))
      excess
    }
  }

  /** Empties the cache under the lock and returns what it held, so a flush cannot race a chunk. */
  suspend fun take(): List<RealtimeCacheEntry> = lock.withLock {
    val taken = entries.toList()
    entries.clear()
    taken
  }
}

/** Where a live blob [AudioCacheManager] does not save came from, as its warning names it. */
internal enum class BlobSource(val label: String) {
  AUDIO_INPUT("RealtimeInput.Audio"),
  VIDEO_INPUT("RealtimeInput.Video"),
  MODEL_OUTPUT("model"),
}

/** A kind of live blob that is not saved, which [AudioCacheManager] warns about once per run. */
internal data class UnsavedBlobKind(val source: BlobSource, val mediaType: String)

/**
 * Collects a live run's audio and the caller's image frames, and writes them to the artifact
 * service a turn at a time, as [LiveRunConfig.saveLiveBlob] asks.
 *
 * Both accumulate on the live run's [RealtimeCache]s, and when a turn ends, [flush] saves each
 * side's audio as one file and the frames as one ZIP archive, returning an event that references
 * each. Other blobs are not saved, and the first of each kind in a run logs a warning.
 */
internal class AudioCacheManager(
  private val context: InvocationContext,
  private val logger: Logger = defaultLogger,
) {

  private val liveRun: LiveRun = checkNotNull(context.liveRun) { "only a live run records audio" }

  /**
   * Caches a chunk the caller sent as audio; a chunk without a mime type is recorded as
   * [DEFAULT_AUDIO_INPUT_MIME_TYPE], the format it is sent to the model as. A chunk of another
   * media type is not saved, since the recording is one audio file.
   */
  suspend fun cacheInput(blob: Blob) {
    // Only audio input reaches here, so unlike Python a missing mime type still means audio.
    val mimeType = blob.mimeType?.takeIf { it.isNotBlank() } ?: DEFAULT_AUDIO_INPUT_MIME_TYPE
    if (!mimeType.startsWith("audio/")) {
      warnNotSaved(BlobSource.AUDIO_INPUT, blob.mimeType)
      return
    }
    // A copy, since callers often refill one capture buffer for every chunk.
    liveRun.inputRealtimeCache.add(
      Role.USER,
      blob.copy(mimeType = mimeType, data = blob.data?.copyOf()),
    )
  }

  /**
   * Caches a frame the caller sent as video if its mime type starts with `image/`, keeping the
   * newest [MAX_VISUAL_FRAMES] of a turn. A frame of another media type is not saved, since the
   * archive holds images only, and the first of each media type logs a warning.
   */
  suspend fun cacheVideoInput(blob: Blob) {
    if (blob.mimeType?.startsWith("image/") != true) {
      warnNotSaved(BlobSource.VIDEO_INPUT, blob.mimeType)
      return
    }
    // A copy, since callers often refill one capture buffer for every frame.
    val dropped = liveRun.inputVisualCache.add(Role.USER, blob.copy(data = blob.data?.copyOf()))
    if (dropped > 0) logger.debug { "Dropped the $dropped oldest image frames to stay in limits." }
  }

  /** Caches a chunk the model spoke; anything else the model sends, such as video, is not saved. */
  suspend fun cacheOutput(blob: Blob) {
    // Audio only: every downstream step names and joins the cache as one audio file.
    if (blob.mimeType?.startsWith("audio/") != true) {
      warnNotSaved(BlobSource.MODEL_OUTPUT, blob.mimeType)
      return
    }
    liveRun.outputRealtimeCache.add(Role.MODEL, blob)
  }

  /**
   * Warns that blobs like this one from [source] are not saved, once per kind in the live run. A
   * live avatar streams many frames a second, so a warning per blob would flood the log.
   */
  private fun warnNotSaved(source: BlobSource, mimeType: String?) {
    val kind = UnsavedBlobKind(source, mediaTypeOf(mimeType))
    if (!liveRun.claimUnsavedBlobWarning(kind)) return
    logger.warn {
      "Not saving ${source.label} live blobs of media type ${kind.mediaType}: saveLiveBlob saves " +
        "only audio sent as RealtimeInput.Audio, image/* frames sent as RealtimeInput.Video and " +
        "the model's audio. Later blobs of this kind are skipped without a warning."
    }
  }

  /**
   * The top-level type of [mimeType] for a log: "none" without one, and "other" for a type outside
   * [REGISTERED_MEDIA_TYPES], since the rest of a mime type is caller-chosen text.
   */
  private fun mediaTypeOf(mimeType: String?): String {
    if (mimeType.isNullOrBlank()) return "none"
    // Case-sensitive like the checks for saved types, so AUDIO/PCM is not logged as audio.
    val type = mimeType.substringBefore('/', missingDelimiterValue = "")
    return if (type in REGISTERED_MEDIA_TYPES) type else "other"
  }

  /**
   * Writes the requested caches out, returning one event per recording saved: the caller's audio,
   * the model's audio, then the caller's frames, each only when that cache held something. A
   * recording whose save fails or is cancelled is dropped.
   *
   * @param flushUserAudio whether to write out what the caller has said.
   * @param flushModelAudio whether to write out what the model has said.
   * @param flushUserVisual whether to write out the image frames the caller has sent.
   */
  suspend fun flush(
    flushUserAudio: Boolean = true,
    flushModelAudio: Boolean = true,
    flushUserVisual: Boolean = true,
  ): List<Event> = buildList {
    write(take(flushUserAudio, flushModelAudio, flushUserVisual)) { add(it) }
  }

  /** Empties the requested caches now, so a turn boundary stays exact while [write] runs later. */
  suspend fun take(
    flushUserAudio: Boolean = true,
    flushModelAudio: Boolean = true,
    flushUserVisual: Boolean = true,
  ): TakenBlobs =
    TakenBlobs(
      input = if (flushUserAudio) liveRun.inputRealtimeCache.take() else emptyList(),
      output = if (flushModelAudio) liveRun.outputRealtimeCache.take() else emptyList(),
      frames = if (flushUserVisual) liveRun.inputVisualCache.take() else emptyList(),
    )

  /**
   * Writes [taken] out as [flush] does, handing [onSaved] each recording's event as soon as it is
   * saved, so a save cancelled after another finished does not lose the finished one.
   */
  suspend fun write(taken: TakenBlobs, onSaved: suspend (Event) -> Unit) {
    writeAudio(taken.input, INPUT_AUDIO)?.let { onSaved(it) }
    writeAudio(taken.output, OUTPUT_AUDIO)?.let { onSaved(it) }
    writeFrames(taken.frames)?.let { onSaved(it) }
  }

  /**
   * Writes [taken] out detached and waits at most [timeout], returning what was saved by then. A
   * store that ignores cancellation thus cannot hold the caller past the bound; such a save still
   * lands in the store, but its event is dropped. [where] names the moment in the log.
   */
  @OptIn(ExperimentalAtomicApi::class)
  suspend fun writeWithin(
    taken: TakenBlobs,
    where: String,
    timeout: Duration = SAVE_TIMEOUT,
  ): List<Event> {
    if (taken.isEmpty) return emptyList()
    val saved = AtomicReference(emptyList<Event>())
    // Cancelled in the finally, so a cancel during the wait does not leave the save running.
    val saveScope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
    val timedOut =
      try {
        val job = launchSave(saveScope, taken, saved, where)
        withTimeoutOrNull(timeout) { job.join() } == null
      } finally {
        saveScope.cancel()
      }
    if (timedOut) logger.error { "Dropped live recordings still saving at $where after $timeout." }
    return saved.load()
  }

  /**
   * Starts writing [taken] out detached in [scope], publishing what it has saved to [saved] after
   * each recording, so a reader cut short still sees those. A failed save is logged, naming the
   * moment [where] when given, rather than thrown.
   */
  // write reads only taken and the context; saved is atomic.
  @OptIn(ExperimentalAtomicApi::class)
  @Suppress("UnsafeCoroutineCrossing")
  fun launchSave(
    scope: CoroutineScope,
    taken: TakenBlobs,
    saved: AtomicReference<List<Event>>,
    where: String? = null,
  ): Job = scope.launch {
    try {
      val acc = mutableListOf<Event>()
      write(taken) { event ->
        acc += event
        saved.store(acc.toList())
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      // Logged, not rethrown: an uncaught throw here would crash the process on Android.
      val at = where?.let { " at $it" }.orEmpty()
      logger.error { "Failed to save live recordings$at (${e::class.simpleName})." }
    }
  }

  /** The audio and frames taken from the caches at one turn boundary. */
  class TakenBlobs(
    val input: List<RealtimeCacheEntry>,
    val output: List<RealtimeCacheEntry>,
    val frames: List<RealtimeCacheEntry>,
  ) {
    /** Whether nothing was taken, so there is nothing to save. */
    val isEmpty: Boolean
      get() = input.isEmpty() && output.isEmpty() && frames.isEmpty()
  }

  private suspend fun writeAudio(entries: List<RealtimeCacheEntry>, kind: String): Event? {
    val first = entries.firstOrNull() ?: return null
    // Both caches hold a mime type: input gets the default when cached, and output must be audio.
    val mimeType = checkNotNull(first.data.mimeType)
    // Mime type and timestamp come from the FIRST chunk, so the name records when it began.
    val extension = mimeType.substringBefore(';').trim().substringAfterLast('/')
    val filename = "adk_live_audio_storage_${kind}_${first.timestamp}.$extension"
    return writeArtifact(first, filename, mimeType, kind) {
      // Joined once; appending per chunk would be quadratic in the total audio.
      val combined = ByteArray(entries.sumOf { it.data.data?.size ?: 0 })
      var offset = 0
      for (entry in entries) {
        val bytes = entry.data.data ?: continue
        bytes.copyInto(combined, offset)
        offset += bytes.size
      }
      ArtifactPayload(combined)
    }
  }

  private suspend fun writeFrames(entries: List<RealtimeCacheEntry>): Event? {
    val first = entries.firstOrNull() ?: return null
    val filename = "adk_live_visual_storage_${INPUT_VISUAL}_${first.timestamp}.zip"
    return writeArtifact(first, filename, ZIP_MIME_TYPE, INPUT_VISUAL) {
      // The archive rejects a decreasing time, and the wall clock can step back.
      val times = entries.map { it.timestamp }.runningReduce { latest, time -> maxOf(latest, time) }
      val packed =
        packVisualFrames(entries.zip(times) { entry, time -> VisualFrame(entry.data, time) })
      ArtifactPayload(packed.archive, packed.metadata)
    }
  }

  /** The bytes of one recording and the custom metadata to save with them. */
  private class ArtifactPayload(
    val data: ByteArray,
    val customMetadata: Map<String, Any?> = emptyMap(),
  )

  /**
   * Saves the payload [build] returns as [filename] and returns an event referencing it, authored
   * and timed as the [first] entry. A failed save, or a failed [build], is logged and dropped.
   */
  private suspend fun writeArtifact(
    first: RealtimeCacheEntry,
    filename: String,
    mimeType: String,
    kind: String,
    build: () -> ArtifactPayload,
  ): Event? {
    val artifactService = context.artifactService ?: return null
    val revision =
      try {
        val payload = build()
        val part = Part(inlineData = Blob(mimeType = mimeType, data = payload.data))
        // Without metadata, a wrapper overriding only the three-argument save still sees it.
        if (payload.customMetadata.isEmpty()) {
          artifactService.saveArtifact(context.session.key, filename, part)
        } else {
          artifactService.saveArtifact(context.session.key, filename, part, payload.customMetadata)
        }
      } catch (e: CancellationException) {
        // Rethrow coroutine cancellation so catching Exception below does not swallow it.
        throw e
      } catch (e: Exception) {
        // Drop the recording, but log only the type: errors can name users and files.
        logger.error { "Failed to flush $kind to the artifact service (${e::class.simpleName})." }
        return null
      }

    val key = context.session.key
    val reference = adkLiveArtifactReference(key, filename, revision)
    logger.debug { "Flushed $kind to the artifact service." }

    return Event(
      invocationId = context.invocationId,
      branch = context.branch,
      // The model's audio is authored by this agent; the user's has no agent to name.
      author = if (first.role == Role.MODEL) context.agent.name else first.role,
      content =
        Content(
          role = first.role,
          parts = listOf(Part(fileData = FileData(fileUri = reference, mimeType = mimeType))),
        ),
      timestamp = first.timestamp,
    )
  }

  companion object {
    /** How long to wait for live recordings still saving before moving on without them. */
    val SAVE_TIMEOUT = 10.seconds

    /** The most image frames a turn keeps; past it, the oldest are dropped first. */
    const val MAX_VISUAL_FRAMES = 600

    private const val INPUT_AUDIO = "input_audio"
    private const val OUTPUT_AUDIO = "output_audio"
    private const val INPUT_VISUAL = "input_visual"
    private const val ZIP_MIME_TYPE = "application/zip"

    /** The top-level media types a warning may name; any other is logged as "other". */
    private val REGISTERED_MEDIA_TYPES =
      setOf(
        "application",
        "audio",
        "font",
        "image",
        "message",
        "model",
        "multipart",
        "text",
        "video",
      )

    private val defaultLogger = LoggerFactory.getLogger(AudioCacheManager::class)
  }
}
