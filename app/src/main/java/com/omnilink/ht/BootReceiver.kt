package com.omnilink.ht

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/** Opens OmniLink HT when the radio finishes booting. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in BOOT_ACTIONS) return
        val launch = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Android 10+ blocks activity starts from the background; older PoC ROMs allow it.
        runCatching { context.startActivity(launch) }.onFailure { Log.w("OmniLinkHT", "Boot launch blocked: ${it.message}") }
        // Bundled PoC apps (Zello) open their own screen after boot; come back to the front once they have.
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        RELAUNCH_DELAYS_MS.forEachIndexed { i, delay ->
            val pi = PendingIntent.getActivity(context, 100 + i, launch, flags)
            alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, pi)
        }
    }

    companion object {
        private val RELAUNCH_DELAYS_MS = longArrayOf(12_000L, 30_000L)
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
    }
}
