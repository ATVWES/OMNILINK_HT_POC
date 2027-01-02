package com.omnilink.ht

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat

/**
 * AnySecu W6 PRO: only the small side button wakes the screen, though the other buttons still reach Android while it
 * is off. The system announces PTT, SOS and the knob to every app; [WakeKeysService] covers the rest.
 */
object ScreenWake {
    private const val VOLUME = "android.media.VOLUME_CHANGED_ACTION"
    private val ACTIONS = listOf(
        "android.intent.action.PTT.down", "fly.privkey.poc.down", "android.intent.action.SOS.down",
        "com.flyscale.analogpoc.CHANNELUP.up", "com.flyscale.analogpoc.CHANNELDOWN.down",
        VOLUME, // With the screen off, volume presses go straight to the sound system: the change is the only sign of one.
    )
    private var receiver: BroadcastReceiver? = null
    private var wokeAt = 0L
    private var app: Context? = null // Set only on the radios this is for.

    fun start(context: Context) {
        if (receiver != null || !AnySecuUhf.available()) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val same = intent.action == VOLUME && intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1) ==
                    intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -2)
                if (!same) wake(c, intent.action ?: "")
            }
        }
        ContextCompat.registerReceiver(context.applicationContext, r,
            IntentFilter().apply { ACTIONS.forEach { addAction(it) } }, ContextCompat.RECEIVER_EXPORTED)
        receiver = r
        app = context.applicationContext
    }

    fun stop(context: Context) {
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        app = null
    }

    /** True for a press that began with the screen off; the wake-up may be handled just before or just after it. */
    fun wokeWith(event: KeyEvent): Boolean {
        val c = app ?: return false
        if (!(c.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive) wokeAt = SystemClock.uptimeMillis()
        return wokeAt > 0 && event.downTime < wokeAt + 400
    }

    @Suppress("DEPRECATION") // The replacement only works for an activity that is already in front.
    fun wake(context: Context, why: String) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive) return
        Log.i("OmniLinkHT", "Screen on: $why")
        wokeAt = SystemClock.uptimeMillis()
        runCatching {
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE, "OmniLinkHT:button").acquire(1000L)
        }
    }
}

/** Off unless the owner turns it on in Android's Accessibility settings. Only sees button presses, and passes every one on. */
class WakeKeysService : AccessibilityService() {
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && event.keyCode !in NOT_BUTTONS) {
            ScreenWake.wake(this, "key ${event.keyCode}")
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private companion object {
        /** F7 and F9 are the DMR module saying a call ended or started; the side button turns the screen on and off itself. */
        val NOT_BUTTONS = setOf(KeyEvent.KEYCODE_F7, KeyEvent.KEYCODE_F9, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP)
    }
}
