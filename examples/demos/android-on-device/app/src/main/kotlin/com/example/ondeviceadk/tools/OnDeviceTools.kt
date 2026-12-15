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

package com.example.ondeviceadk.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.tools.FunctionTool
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class SavedNote(val title: String, val content: String, val createdAt: String)

internal fun encodeNotes(notes: List<SavedNote>): String {
  val array =
    JsonArray(
      notes.map { note ->
        JsonObject(
          mapOf(
            "title" to JsonPrimitive(note.title),
            "content" to JsonPrimitive(note.content),
            "createdAt" to JsonPrimitive(note.createdAt),
          )
        )
      }
    )
  return Json.encodeToString(JsonArray.serializer(), array)
}

internal fun decodeNotes(raw: String): List<SavedNote> =
  runCatching {
      Json.parseToJsonElement(raw).jsonArray.mapNotNull { element ->
        val obj = element.jsonObject
        val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val createdAt = obj["createdAt"]?.jsonPrimitive?.contentOrNull.orEmpty()
        SavedNote(title = title, content = content, createdAt = createdAt)
      }
    }
    .getOrDefault(emptyList())

interface NoteStore {
  fun save(note: SavedNote): Int

  fun list(): List<SavedNote>

  fun clear()
}

class InMemoryNoteStore : NoteStore {
  private val notes = mutableListOf<SavedNote>()

  @Synchronized
  override fun save(note: SavedNote): Int {
    val existingIndex = notes.indexOfFirst { it.title.equals(note.title, ignoreCase = true) }
    if (existingIndex >= 0) {
      notes[existingIndex] = note
    } else {
      notes.add(note)
    }
    return notes.size
  }

  @Synchronized override fun list(): List<SavedNote> = notes.toList()

  @Synchronized override fun clear() = notes.clear()
}

class SharedPrefsNoteStore(context: Context) : NoteStore {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  @Synchronized
  override fun save(note: SavedNote): Int {
    val current = list().toMutableList()
    val existingIndex = current.indexOfFirst { it.title.equals(note.title, ignoreCase = true) }
    if (existingIndex >= 0) {
      current[existingIndex] = note
    } else {
      current.add(note)
    }
    prefs.edit().putString(KEY_NOTES, encodeNotes(current)).apply()
    return current.size
  }

  @Synchronized
  override fun list(): List<SavedNote> {
    val raw = prefs.getString(KEY_NOTES, null) ?: return emptyList()
    return decodeNotes(raw)
  }

  @Synchronized
  override fun clear() {
    prefs.edit().remove(KEY_NOTES).apply()
  }

  private companion object {
    const val PREFS_NAME = "on_device_adk_notes"
    const val KEY_NOTES = "notes_json"
  }
}

data class BatterySnapshot(
  val percent: Int?,
  val chargingState: String,
  val powerSource: String,
  val temperatureCelsius: Double?,
)

data class DeviceSnapshot(
  val model: String,
  val manufacturer: String,
  val androidVersion: String,
  val apiLevel: Int,
)

data class StorageSnapshot(val availableBytes: Long, val totalBytes: Long)

/**
 * On-device tools exposed to the ADK [com.google.adk.kt.agents.LlmAgent] via KSP `@Tool` code
 * generation (`OnDeviceTools.generatedTools()`).
 *
 * Every tool reads real local state or mutates local app storage with zero runtime permissions, so
 * responses citing real device values or saved notes prove the on-device tool round trip ran.
 */
class OnDeviceTools(
  private val batteryProvider: () -> BatterySnapshot,
  private val deviceProvider: () -> DeviceSnapshot,
  private val clockProvider: () -> ZonedDateTime,
  private val storageProvider: () -> StorageSnapshot,
  val noteStore: NoteStore,
) {

  constructor(
    context: Context
  ) : this(
    batteryProvider = { readAndroidBattery(context) },
    deviceProvider = {
      DeviceSnapshot(
        model = Build.MODEL,
        manufacturer = Build.MANUFACTURER,
        androidVersion = Build.VERSION.RELEASE,
        apiLevel = Build.VERSION.SDK_INT,
      )
    },
    clockProvider = { ZonedDateTime.now() },
    storageProvider = { readAndroidStorage() },
    noteStore = SharedPrefsNoteStore(context),
  )

  @Tool(
    name = "get_battery_status",
    description =
      "Returns this device's current battery percentage, charging state, power source, and temperature.",
  )
  fun getBatteryStatus(): Map<String, Any> {
    val snapshot = batteryProvider()
    val percent = snapshot.percent
    if (percent == null || percent !in 0..100) {
      return mapOf(FunctionTool.ERROR_KEY to "This device does not report its battery level.")
    }
    return buildMap {
      put("battery_percent", percent)
      put("charging_state", snapshot.chargingState)
      put("power_source", snapshot.powerSource)
      snapshot.temperatureCelsius?.let { put("temperature_celsius", it) }
    }
  }

  @Tool(
    name = "get_device_info",
    description =
      "Returns hardware or Android OS details for this device. Use 'all' for a full summary.",
  )
  fun getDeviceInfo(
    @Param("Property to read: 'model', 'manufacturer', 'android_version', 'api_level', or 'all'.")
    property: String
  ): Map<String, Any> {
    val info = deviceProvider()
    return when (property.trim().lowercase(Locale.US)) {
      "model" -> mapOf("property" to "model", "value" to info.model)
      "manufacturer" -> mapOf("property" to "manufacturer", "value" to info.manufacturer)
      "android_version" -> mapOf("property" to "android_version", "value" to info.androidVersion)
      "api_level" -> mapOf("property" to "api_level", "value" to info.apiLevel)
      "all",
      "summary",
      "" ->
        mapOf(
          "manufacturer" to info.manufacturer,
          "model" to info.model,
          "android_version" to info.androidVersion,
          "api_level" to info.apiLevel,
        )
      else ->
        mapOf(
          FunctionTool.ERROR_KEY to
            "Unknown property '$property'. Use model, manufacturer, android_version, api_level, or all."
        )
    }
  }

  @Tool(
    name = "get_current_time",
    description = "Returns the device's current local date, time, day of week, and timezone.",
  )
  fun getCurrentTime(): Map<String, Any> {
    val now = clockProvider()
    return mapOf(
      "date" to now.format(DateTimeFormatter.ISO_LOCAL_DATE),
      "time" to now.format(DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)),
      "day_of_week" to now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US),
      "timezone" to now.zone.id,
    )
  }

  @Tool(
    name = "get_storage_info",
    description = "Returns available and total internal device storage in gigabytes.",
  )
  fun getStorageInfo(): Map<String, Any> {
    val storage = storageProvider()
    if (storage.totalBytes <= 0L) {
      return mapOf(FunctionTool.ERROR_KEY to "Unable to read device storage.")
    }
    val bytesPerGb = 1_000_000_000.0
    val availableGb = ((storage.availableBytes / bytesPerGb) * 10.0).roundToInt() / 10.0
    val totalGb = ((storage.totalBytes / bytesPerGb) * 10.0).roundToInt() / 10.0
    val usedPercent =
      (((storage.totalBytes - storage.availableBytes).toDouble() / storage.totalBytes) * 100.0)
        .roundToInt()
        .coerceIn(0, 100)
    return mapOf(
      "available_gb" to availableGb,
      "total_gb" to totalGb,
      "used_percent" to usedPercent,
    )
  }

  @Tool(
    name = "save_note",
    description = "Saves a short note locally on this device. Overwrites if a note with the same title exists.",
  )
  fun saveNote(
    @Param("Short title for the note, e.g. 'Groceries'.") title: String,
    @Param("Body text of the note.") content: String,
  ): Map<String, Any> {
    val cleanTitle = title.trim()
    val cleanContent = content.trim()
    if (cleanTitle.isEmpty()) {
      return mapOf(FunctionTool.ERROR_KEY to "Note title cannot be empty.")
    }
    val timestamp = clockProvider().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US))
    val totalCount = noteStore.save(SavedNote(cleanTitle, cleanContent, timestamp))
    return mapOf(
      "saved" to true,
      "title" to cleanTitle,
      "content" to cleanContent,
      "total_notes" to totalCount,
    )
  }

  @Tool(
    name = "list_notes",
    description = "Returns all notes currently saved locally on this device.",
  )
  fun listNotes(): Map<String, Any> {
    val saved = noteStore.list()
    return mapOf(
      "count" to saved.size,
      "notes" to
        saved.map { note ->
          mapOf("title" to note.title, "content" to note.content, "created_at" to note.createdAt)
        },
    )
  }

  companion object {
    private fun readAndroidBattery(context: Context): BatterySnapshot {
      val batteryManager = context.getSystemService(BatteryManager::class.java)
      val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

      val percent =
        batteryManager
          ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
          ?.takeIf { it in 0..100 }
          ?: intent?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) (level * 100) / scale else null
          }

      val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
      val chargingState =
        when (status) {
          BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
          BatteryManager.BATTERY_STATUS_FULL -> "full"
          BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
          BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
          else -> "unknown"
        }

      val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
      val powerSource =
        when {
          plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "ac_adapter"
          plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "usb"
          plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "wireless"
          else -> "battery"
        }

      val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
      val temperatureCelsius =
        tempTenths?.takeIf { it != Int.MIN_VALUE }?.let { (it / 10.0) }

      return BatterySnapshot(
        percent = percent,
        chargingState = chargingState,
        powerSource = powerSource,
        temperatureCelsius = temperatureCelsius,
      )
    }

    private fun readAndroidStorage(): StorageSnapshot {
      val stat = StatFs(Environment.getDataDirectory().path)
      return StorageSnapshot(
        availableBytes = stat.availableBytes,
        totalBytes = stat.totalBytes,
      )
    }
  }
}
