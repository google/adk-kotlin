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

package com.example.ondeviceadk

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.ondeviceadk.chat.OnDeviceChatController
import com.example.ondeviceadk.ui.ChatScreen
import com.example.ondeviceadk.ui.OnDeviceAdkTheme

class OnDeviceChatViewModel(application: Application) : AndroidViewModel(application) {
  val controller = OnDeviceChatController(application).also { it.start() }

  override fun onCleared() {
    controller.close()
  }
}

class MainActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    val controller = ViewModelProvider(this)[OnDeviceChatViewModel::class.java].controller

    setContent {
      OnDeviceAdkTheme {
        val state by controller.uiState.collectAsState()
        ChatScreen(
          state = state,
          onSend = controller::sendMessage,
          onStreamingChange = controller::setStreamingEnabled,
          onDebugChange = controller::setDebugEnabled,
          onNewSession = controller::startNewSession,
          onClearNotes = controller::clearSavedNotes,
        )
      }
    }
  }
}
