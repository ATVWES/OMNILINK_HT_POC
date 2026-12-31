package com.omnilink.ht

import android.content.Context

class AppConfig(context: Context) {
    private val prefs = context.getSharedPreferences("omnilink_ht", Context.MODE_PRIVATE)

    var loudspeaker: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER, true)
        set(v) = prefs.edit().putBoolean(KEY_SPEAKER, v).apply()

    // Off by default: the ZL8668 call-audio speaker path is very quiet; media path drives the speaker at full level.
    var communicationMode: Boolean
        get() = prefs.getBoolean(KEY_COMM, false)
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

    var micGainDb: Int
        get() = prefs.getInt(KEY_MIC_GAIN, 6)
        set(v) = prefs.edit().putInt(KEY_MIC_GAIN, v.coerceIn(0, MAX_MIC_GAIN_DB)).apply()

    var micSource: String
        get() = prefs.getString(KEY_MIC_SOURCE, "mic") ?: "mic"
        set(v) = prefs.edit().putString(KEY_MIC_SOURCE, v).apply()

    /** One press talks, the next stops: for buttons that can't report being held. */
    var pttTap: Boolean
        get() = prefs.getBoolean("ptt_tap", false)
        set(v) = prefs.edit().putBoolean("ptt_tap", v).apply()

    /** Button codes assigned to PTT in the page; F1 is the ZL8668 side PTT key, the other one the ZL60's. */
    var pttCodes: Set<String>
        get() = (prefs.getString(KEY_PTT_CODES, PTT_DEFAULT) ?: PTT_DEFAULT).split('\n').filter { it.isNotBlank() }.toSet()
        set(v) = prefs.edit().putString(KEY_PTT_CODES, v.joinToString("\n")).apply()

    companion object {
        const val MAX_MIC_GAIN_DB = 24

        private const val PTT_DEFAULT = "F1\nHT_BC:com.zello.ptt"
        private const val KEY_SPEAKER = "loudspeaker"
        private const val KEY_COMM = "communication_mode"
        private const val KEY_BT_AUDIO = "bluetooth_audio"
        private const val KEY_KEEP_ALIVE = "keep_alive"
        private const val KEY_DPAD = "capture_dpad"
        private const val KEY_ACTIONS = "custom_actions"
        private const val KEY_SHORTCUT = "shortcut_created"
        private const val KEY_MIC_GAIN = "mic_gain_db"
        private const val KEY_MIC_SOURCE = "mic_source"
        private const val KEY_PTT_CODES = "ptt_codes"

        private val ACTION_RE = Regex("^[A-Za-z0-9_.$:-]+$")

        fun parseActions(text: String): List<String> =
            text.lines().map { it.trim() }.filter { it.isNotEmpty() && ACTION_RE.matches(it) }.distinct()
    }
}
