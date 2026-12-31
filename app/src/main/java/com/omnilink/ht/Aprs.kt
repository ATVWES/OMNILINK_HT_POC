package com.omnilink.ht

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** APRS packets and a send-only visit to an APRS-IS server. No Android in here, so it can be tested on a PC. */
object Aprs {
    class Point(val lat: Double, val lon: Double, val metresPerSec: Double?, val heading: Double?, val battery: Int?)

    val CALL = Regex("^[A-Z]{1,2}[0-9][A-Z]{1,3}(-([1-9]|1[0-5]))?$")   // amateur calls only, never GMRS
    // Emergency and Priority are left out on purpose: they set off alarms at other stations.
    val STATUS = linkedMapOf("Off Duty" to "111", "En Route" to "110", "In Service" to "101", "Returning" to "100", "Committed" to "011", "Special" to "010")
    private const val TOCALL = "APZOLH"   // APZ: the prefix set aside for experimental software

    /** One line for an APRS-IS server. `symbol` is table then code, such as "/>" for a car. */
    fun packet(call: String, p: Point, symbol: String, comment: String, micE: Boolean, status: String): String {
        val (dest, body) = if (micE) micE(p, symbol, comment, status) else TOCALL to plain(p, symbol, comment)
        return "$call>$dest,TCPIP*:$body"
    }

    private fun hundredths(v: Double) = Math.round(abs(v) * 6000).toInt()
    private fun angle(v: Double, width: Int, pos: Char, neg: Char): String {
        val t = hundredths(v)
        return String.format(Locale.US, "%0${width}d%02d.%02d", t / 6000, t % 6000 / 100, t % 100) + if (v >= 0) pos else neg
    }

    private fun knots(p: Point) = ((p.metresPerSec ?: 0.0) * 1.94384).roundToInt().coerceIn(0, 799)
    private fun course(p: Point) = if (p.heading == null || knots(p) == 0) 0 else (p.heading.roundToInt() % 360).let { if (it == 0) 360 else it }
    private fun tail(p: Point, comment: String, limit: Int): String {
        val all = comment + (p.battery?.let { " Batt $it%" } ?: "")
        return (if (all.length <= limit) all else comment).trim()
    }

    private fun plain(p: Point, symbol: String, comment: String): String {
        val c = course(p)
        val motion = if (c > 0) String.format(Locale.US, "%03d/%03d", c, knots(p)) else ""
        return "!" + angle(p.lat, 2, 'N', 'S') + symbol[0] + angle(p.lon, 3, 'E', 'W') + symbol[1] + motion + tail(p, comment, 36)
    }

    /** Mic-E: position packed into the destination and nine characters (APRS spec, chapter 10). */
    private fun micE(p: Point, symbol: String, comment: String, status: String): Pair<String, String> {
        val lat = hundredths(p.lat); val lon = hundredths(p.lon)
        val deg = lon / 6000; val min = lon % 6000 / 100; val hun = lon % 100
        val digits = String.format(Locale.US, "%02d%04d", lat / 6000, lat % 6000)
        val bits = (STATUS[status] ?: "111").map { it == '1' } + listOf(p.lat >= 0, deg < 10 || deg >= 100, p.lon < 0)
        val dest = digits.toList().zip(bits).joinToString("") { (d, b) -> (if (b) d + 32 else d).toString() }
        val kn = knots(p); val co = course(p)
        val packed = listOf(
            if (deg < 10) deg + 118 else if (deg < 100) deg + 28 else if (deg < 110) deg + 8 else deg - 72,
            if (min < 10) min + 88 else min + 28, hun + 28,
            kn / 10 + if (kn < 200) 108 else 28, kn % 10 * 10 + co / 100 + 32, co % 100 + 28)
        return dest to "`" + packed.joinToString("") { it.toChar().toString() } + symbol[1] + symbol[0] + tail(p, comment, 34)
    }

    /** Logs in, sends the lines and leaves. Returns null when done, or what went wrong in words for the user. */
    fun send(host: String, port: Int, call: String, passcode: String, version: String, lines: List<String>): String? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 12_000)
            s.soTimeout = 12_000
            val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val out = s.getOutputStream()
            out.write("user $call pass $passcode vers OmniLinkHT $version\r\n".toByteArray(Charsets.US_ASCII)); out.flush()
            var answer = ""
            for (i in 0 until 20) { answer = input.readLine() ?: break; if ("logresp" in answer) break }
            when {
                "logresp" !in answer -> "APRS server did not answer"
                " unverified" in answer || " verified" !in answer -> "APRS passcode not accepted"
                else -> {
                    out.write(lines.joinToString("") { "$it\r\n" }.toByteArray(Charsets.US_ASCII)); out.flush()
                    // Let the server read everything before the connection goes away.
                    s.shutdownOutput(); s.soTimeout = 2_000
                    runCatching { val end = System.nanoTime() + 3_000_000_000L; while (System.nanoTime() < end && input.readLine() != null) Unit }
                    null
                }
            }
        }
    } catch (e: IOException) { "Can't reach the APRS server" }
}
