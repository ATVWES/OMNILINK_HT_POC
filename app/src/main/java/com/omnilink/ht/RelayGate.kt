package com.omnilink.ht

import kotlin.math.log10

/**
 * Decides when the network is really talking, for keying UHF in Repeat Mode. Many nodes send packets all the time, silent ones
 * included, so it goes by the sound in them. No Android in here, so it can be tested on a PC.
 */
class RelayGate {
    var open = false; private set
    private var loud = 0
    private var heardAt = 0L

    /** One 20 ms frame from the network; [gainDb] is the volume trim already applied to it. Returns whether the gate is open. */
    fun frame(pcm: ShortArray, gainDb: Double, now: Long): Boolean {
        val db = level(pcm) - gainDb
        loud = if (db >= OPEN_DB) loud + 1 else 0
        if (open && db >= KEEP_DB) heardAt = now
        if (!open && loud >= OPEN_FRAMES) { open = true; heardAt = now }
        return idle(now)
    }

    /** Also called when nothing arrives, so the gate closes either way. */
    fun idle(now: Long): Boolean {
        if (open && now - heardAt > HANG_MS) reset()
        return open
    }

    fun reset() { open = false; loud = 0 }

    companion object {
        const val OPEN_DB = -45.0
        const val KEEP_DB = -50.0
        /** A single click does not key the transmitter. */
        const val OPEN_FRAMES = 2
        /** Long enough for the pauses between words. */
        const val HANG_MS = 1200L

        fun level(pcm: ShortArray): Double {
            var sum = 0.0
            for (s in pcm) sum += (s / 32768.0) * (s / 32768.0)
            return 10 * log10(sum / pcm.size + 1e-12)
        }
    }
}
