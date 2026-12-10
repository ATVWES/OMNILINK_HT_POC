package com.omnilink.ht

import android.content.Context

class AppConfig(context: Context) {
    private val prefs = context.getSharedPreferences("omnilink_ht", Context.MODE_PRIVATE)

    var loudspeaker: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER, true)
        set(v) = prefs.edit().putBoolean(KEY_SPEAKER, v).apply()

    var communicationMode: Boolean
        get() = prefs.getBoolean(KEY_COMM, true)
        set(v) = prefs.edit().putBoolean(KEY_COMM, v).apply()

    var bluetoothAudio: Boolean
        get() = prefs.getBoolean(KEY_BT_AUDIO, false)
        set(v) = prefs.edit().putBoolean(KEY_BT_AUDIO, v).apply()

    var keepAlive: Boolean
        get() = prefs.getBoolean(KEY_KEEP_ALIVE, true)
        set(v) = prefs.edit().putBoolean(KEY_KEEP_ALIVE, v).apply()

    var captureDpad: Boolean
        get() = prefs.getBoolean(KEY_DPAD, false)
        set(v) = prefs.edit().putBoolean(KEY_DPAD, v).apply()

    var customActions: List<String>
        get() = parseActions(prefs.getString(KEY_ACTIONS, "") ?: "")
        set(v) = prefs.edit().putString(KEY_ACTIONS, v.joinToString("\n")).apply()

    var shortcutCreated: Boolean
        get() = prefs.getBoolean(KEY_SHORTCUT, false)
        set(v) = prefs.edit().putBoolean(KEY_SHORTCUT, v).apply()

    companion object {
        const val UI_URL = "file:///android_asset/index.html"

        private const val KEY_SPEAKER = "loudspeaker"
        private const val KEY_COMM = "communication_mode"
        private const val KEY_BT_AUDIO = "bluetooth_audio"
        private const val KEY_KEEP_ALIVE = "keep_alive"
        private const val KEY_DPAD = "capture_dpad"
        private const val KEY_ACTIONS = "custom_actions"
        private const val KEY_SHORTCUT = "shortcut_created"

        private val ACTION_RE = Regex("^[A-Za-z0-9_.$:-]+$")

        fun parseActions(text: String): List<String> =
            text.lines().map { it.trim() }.filter { it.isNotEmpty() && ACTION_RE.matches(it) }.distinct()
    }
}
