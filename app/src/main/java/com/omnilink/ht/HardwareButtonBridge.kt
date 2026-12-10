package com.omnilink.ht

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Turns physical HT buttons (Android KeyEvents) and OEM PoC PTT broadcasts into synthetic
 * DOM keydown/keyup events, so the web UI's "Assign, then press button" mapper sees them.
 */
class HardwareButtonBridge(
    context: Context,
    private val config: AppConfig,
    private val webView: () -> WebView?,
) {
    data class Signal(val key: String, val code: String, val keyCode: Int)

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val held = LinkedHashMap<String, Signal>()
    private val log = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var receiver: BroadcastReceiver? = null

    /** While true (config dialog open) buttons are logged but not sent to the page. */
    var paused = false
        set(v) {
            if (v) releaseAll("config open")
            field = v
        }

    /** Called on the main thread with each new log line. */
    var monitor: ((String) -> Unit)? = null

    fun activeActions(): List<String> = (BUILT_IN_ACTIONS + config.customActions).distinct()

    fun start() {
        if (receiver != null) return
        val filter = IntentFilter().apply { activeActions().forEach { addAction(it) } }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = onBroadcast(intent)
        }
        ContextCompat.registerReceiver(appContext, r, filter, ContextCompat.RECEIVER_EXPORTED)
        receiver = r
    }

    fun stop() {
        receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        receiver = null
    }

    fun restart() {
        stop()
        start()
    }

    fun logLines(): List<String> = synchronized(log) { log.toList() }

    fun clearLog() = synchronized(log) { log.clear() }

    /** Returns true when the event was consumed as a radio button. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val kc = event.keyCode
        val firstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (!isCaptured(event)) {
            if (firstDown && event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) {
                record("KEY  ${describe(kc)} scan=${event.scanCode} (not captured)")
            }
            return false
        }
        val signal = signalFor(kc)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) return true
                record("KEY  DOWN ${describe(kc)} scan=${event.scanCode} -> ${signal.code}")
                press(signal)
            }
            KeyEvent.ACTION_UP -> {
                record("KEY  UP   ${describe(kc)} -> ${signal.code}")
                release(signal)
            }
        }
        return true
    }

    /** Sends keyup for every button still held so TX can never stay latched. */
    fun releaseAll(reason: String) {
        if (held.isEmpty()) return
        val signals = held.values.toList()
        held.clear()
        signals.forEach { dispatch("keyup", it) }
        record("RELEASE ${signals.joinToString { it.code }} ($reason)")
    }

    private fun press(signal: Signal) {
        if (paused || held.containsKey(signal.code)) return
        held[signal.code] = signal
        dispatch("keydown", signal)
    }

    private fun release(signal: Signal) {
        if (held.remove(signal.code) == null) return
        dispatch("keyup", signal)
    }

    private fun dispatch(type: String, s: Signal) {
        // Direct call instead of a synthetic KeyboardEvent: old WebViews (Chrome 49) lack KeyboardEvent.key.
        val state = if (type == "keydown") "down" else "up"
        webView()?.evaluateJavascript(
            "window.HT&&HT.onButton('$state',${JSONObject.quote(s.code)},${JSONObject.quote(s.key)})", null,
        )
    }

    private fun onBroadcast(intent: Intent) {
        val action = intent.action ?: return
        val base = STATE_SUFFIX.replace(action, "")
        val signal = Signal("HT_BC:$base", "HT_BC:$base", 0)
        val down = when {
            DOWN_SUFFIX.containsMatchIn(action) -> true
            UP_SUFFIX.containsMatchIn(action) -> false
            else -> stateFromExtras(intent) ?: !held.containsKey(signal.code)
        }
        record("BCST ${if (down) "DOWN" else "UP  "} $action${extrasSummary(intent)}")
        if (down) press(signal) else release(signal)
    }

    private fun stateFromExtras(intent: Intent): Boolean? = runCatching {
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)?.let {
            return@runCatching it.action == KeyEvent.ACTION_DOWN
        }
        val extras = intent.extras ?: return@runCatching null
        for (name in STATE_EXTRAS) {
            @Suppress("DEPRECATION")
            when (val v = extras.get(name)) {
                is Boolean -> return@runCatching v
                is Int -> return@runCatching v != 0
                is String -> when (v.lowercase(Locale.US)) {
                    "down", "press", "pressed", "true", "1" -> return@runCatching true
                    "up", "release", "released", "false", "0" -> return@runCatching false
                }
            }
        }
        null
    }.getOrNull()

    private fun extrasSummary(intent: Intent): String = runCatching {
        val extras = intent.extras ?: return@runCatching ""
        @Suppress("DEPRECATION")
        extras.keySet().joinToString(", ", " {", "}") { "$it=${extras.get(it)}" }
    }.getOrDefault("")

    private fun isCaptured(event: KeyEvent): Boolean {
        val kc = event.keyCode
        if (kc <= 0 || kc in NEVER) return false
        val textOrNav = event.isPrintingKey || KeyEvent.isModifierKey(kc) || kc in EDIT_KEYS || kc in DPAD_KEYS
        return !textOrNav || (config.captureDpad && kc in DPAD_KEYS)
    }

    private fun record(line: String) {
        val entry = "${timeFmt.format(Date())}  $line"
        Log.i(TAG, line)
        synchronized(log) {
            log.addLast(entry)
            while (log.size > LOG_SIZE) log.removeFirst()
        }
        main.post { monitor?.invoke(entry) }
    }

    companion object {
        private const val TAG = "OmniLinkHT"
        private const val LOG_SIZE = 40

        val BUILT_IN_ACTIONS = listOf(
            "com.android.ptt.key.down", "com.android.ptt.key.up",
            "android.intent.action.PTT.down", "android.intent.action.PTT.up",
            "com.zed3.sipua.ui_call_call_ptt_down", "com.zed3.sipua.ui_call_call_ptt_up",
        )

        private val STATE_SUFFIX = Regex("(?i)(?:[._-]|(?<=ptt)|(?<=key))(down|up|pressed|released|press|release)$")
        private val DOWN_SUFFIX = Regex("(?i)(?:[._-]|(?<=ptt)|(?<=key))(down|pressed|press)$")
        private val UP_SUFFIX = Regex("(?i)(?:[._-]|(?<=ptt)|(?<=key))(up|released|release)$")
        private val STATE_EXTRAS = listOf("state", "keyState", "key_state", "pressed", "isDown", "down", "ptt")

        private val NEVER = setOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP,
            // Device volume keys always control the device volume.
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        )
        private val DPAD_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        )
        private val EDIT_KEYS = setOf(
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_INSERT,
        )

        fun describe(kc: Int) = "${KeyEvent.keyCodeToString(kc)}($kc)"

        /** F-keys and arrows keep their standard DOM names; everything else gets a stable HT_ code. */
        fun signalFor(kc: Int): Signal {
            val name = KeyEvent.keyCodeToString(kc).removePrefix("KEYCODE_")
            val dom = when (kc) {
                in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> name
                KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
                KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
                KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
                KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "Enter"
                else -> if (name.all { it.isDigit() }) "HT_KEY_$kc" else "HT_$name"
            }
            return Signal(dom, dom, kc)
        }
    }
}
