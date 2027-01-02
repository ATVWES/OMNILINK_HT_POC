package com.omnilink.ht

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * Raises what the UHF side hears before it goes to the network, and holds loud stations under the top so they don't distort.
 * No Android in here, so it can be tested on a PC.
 */
class RelayVolume {
    private var peak = 0.0

    fun apply(pcm: ShortArray, db: Int) {
        val g = 10.0.pow(db / 20.0)
        for (i in pcm.indices) {
            val x = pcm[i] * g
            peak = max(abs(x), peak * RELEASE)
            pcm[i] = (if (peak > TOP) x * TOP / peak else x).toInt().toShort()
        }
    }

    companion object {
        const val USUAL_DB = 15
        const val MAX_DB = 30
        private const val TOP = 26000.0
        /** Lets go over about 150 ms at 8000 samples a second. */
        private const val RELEASE = 0.99917
    }
}
