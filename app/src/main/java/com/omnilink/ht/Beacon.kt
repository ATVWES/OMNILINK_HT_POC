package com.omnilink.ht

import kotlin.math.abs

/** When to send the next position. No Android in here, so it can be tested on a PC. */
object Beacon {
    /** One GPS reading: seconds, metres moved since the last sent one, speed, heading (null when standing). */
    class Fix(val t: Long, val movedM: Double, val mph: Double, val heading: Double?)

    /** SmartBeaconing: fast rate above `highMph`, slow rate below `lowMph`, in between by distance, and at every corner. */
    class Plan(val smart: Boolean, val everyS: Int, val highMph: Int, val fastS: Int, val lowMph: Int, val slowS: Int, val turnDeg: Int)

    fun due(p: Plan, lastT: Long, lastHeading: Double?, f: Fix): Boolean {
        val gone = f.t - lastT
        if (!p.smart) return gone >= PARKED_S || (f.movedM > MOVED_M && gone >= p.everyS - SLACK_S)
        // Slower than the low speed but really going somewhere (on foot): a point every three minutes.
        if (f.mph < p.lowMph) return gone >= p.slowS || (f.movedM > MOVED_M && gone >= ON_FOOT_S)
        if (gone >= rate(p, f.mph)) return true
        if (f.heading == null || lastHeading == null || gone < CORNER_S) return false
        return turned(lastHeading, f.heading) > minOf(p.turnDeg + TURN_SLOPE / f.mph, 120.0)
    }

    fun rate(p: Plan, mph: Double): Double =
        if (mph >= p.highMph) p.fastS.toDouble() else minOf(p.fastS * p.highMph / mph, p.slowS.toDouble())

    fun turned(a: Double, b: Double): Double = abs((b - a + 540.0) % 360.0 - 180.0)

    const val MOVED_M = 60.0
    private const val PARKED_S = 600L
    private const val ON_FOOT_S = 180L
    private const val CORNER_S = 15L
    private const val SLACK_S = 2L       // GPS readings land a second or so off the interval asked for
    private const val TURN_SLOPE = 240.0 // slower means a wider turn is needed, the usual value for miles per hour
}
