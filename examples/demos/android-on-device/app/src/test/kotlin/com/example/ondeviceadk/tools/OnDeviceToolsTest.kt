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

import com.google.adk.kt.tools.FunctionTool
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceToolsTest {

  private fun createTools(
    battery: BatterySnapshot = BatterySnapshot(82, "charging", "usb", 31.5),
    device: DeviceSnapshot = DeviceSnapshot("Pixel 10 Pro", "Google", "16", 36),
    clock: ZonedDateTime = ZonedDateTime.of(2026, 12, 13, 22, 15, 30, 0, ZoneId.of("Europe/Warsaw")),
    storage: StorageSnapshot = StorageSnapshot(64_000_000_000L, 128_000_000_000L),
    notes: NoteStore = InMemoryNoteStore(),
  ): OnDeviceTools =
    OnDeviceTools(
      batteryProvider = { battery },
      deviceProvider = { device },
      clockProvider = { clock },
      storageProvider = { storage },
      noteStore = notes,
    )

  @Test
  fun generatedTools_exposesAllSixTools() {
    val tools = createTools().generatedTools()
    val names = tools.map { it.name }.toSet()
    assertEquals(
      setOf(
        "get_battery_status",
        "get_device_info",
        "get_current_time",
        "get_storage_info",
        "save_note",
        "list_notes",
      ),
      names,
    )
  }

  @Test
  fun getBatteryStatus_returnsSnapshotFields() {
    val result = createTools().getBatteryStatus()
    assertEquals(82, result["battery_percent"])
    assertEquals("charging", result["charging_state"])
    assertEquals("usb", result["power_source"])
    assertEquals(31.5, result["temperature_celsius"])
  }

  @Test
  fun getBatteryStatus_handlesMissingCapacity() {
    val result = createTools(battery = BatterySnapshot(null, "unknown", "battery", null)).getBatteryStatus()
    assertTrue(result.containsKey(FunctionTool.ERROR_KEY))
  }

  @Test
  fun getDeviceInfo_readsIndividualAndAllProperties() {
    val tools = createTools()
    assertEquals("Pixel 10 Pro", tools.getDeviceInfo("model")["value"])
    assertEquals("Google", tools.getDeviceInfo("manufacturer")["value"])
    assertEquals("16", tools.getDeviceInfo("android_version")["value"])
    assertEquals(36, tools.getDeviceInfo("api_level")["value"])

    val all = tools.getDeviceInfo("all")
    assertEquals("Pixel 10 Pro", all["model"])
    assertEquals("Google", all["manufacturer"])

    val invalid = tools.getDeviceInfo("serial")
    assertTrue(invalid.containsKey(FunctionTool.ERROR_KEY))
  }

  @Test
  fun getCurrentTime_formatsLocalClock() {
    val result = createTools().getCurrentTime()
    assertEquals("2026-12-13", result["date"])
    assertEquals("22:15:30", result["time"])
    assertEquals("Sunday", result["day_of_week"])
    assertEquals("Europe/Warsaw", result["timezone"])
  }

  @Test
  fun getStorageInfo_calculatesGbAndUsedPercent() {
    val result = createTools().getStorageInfo()
    assertEquals(64.0, result["available_gb"])
    assertEquals(128.0, result["total_gb"])
    assertEquals(50, result["used_percent"])
  }

  @Test
  fun saveAndListNotes_persistsAndOverwritesByTitle() {
    val tools = createTools()
    assertEquals(0, tools.listNotes()["count"])

    val saved1 = tools.saveNote("Demo", "Show on-device tool calling")
    assertEquals(true, saved1["saved"])
    assertEquals(1, saved1["total_notes"])

    val saved2 = tools.saveNote("demo", "Updated demo script")
    assertEquals(1, saved2["total_notes"])

    val listed = tools.listNotes()
    assertEquals(1, listed["count"])
    @Suppress("UNCHECKED_CAST")
    val notes = listed["notes"] as List<Map<String, Any>>
    assertEquals("Updated demo script", notes.single()["content"])
  }

  @Test
  fun encodeAndDecodeNotes_roundTripsWithoutPlugin() {
    val original =
      listOf(
        SavedNote("Demo", "On-device ADK works offline", "2026-12-14 11:50"),
        SavedNote("Coffee", "Buy \"espresso\" beans\nsoon", "2026-12-14 11:51"),
      )
    val encoded = encodeNotes(original)
    assertEquals(original, decodeNotes(encoded))
  }
}
