package com.omnilink.ht

/**
 * The first moments of the microphone on each PTT press. Android reports the chirp as finished while
 * the radio's audio buffers are still playing its end, and the mic itself clicks as it turns on.
 * Both went out on the air as a pop, so the first [skip] samples are dropped and the next [fade] ones
 * rise from silence.
 */
class TxStart(private val skip: Int, private val fade: Int) {
    private var seen = 0

    /** Changes [frame] in place; false when nothing in it should be sent. */
    fun pass(frame: ShortArray): Boolean {
        val from = seen
        seen = minOf(seen + frame.size, skip + fade)
        if (from >= skip + fade) return true
        for (i in frame.indices) {
            val at = from + i - skip
            if (at < fade) frame[i] = if (at <= 0) 0 else (frame[i] * at / fade).toShort()
        }
        return from + frame.size > skip
    }
}
