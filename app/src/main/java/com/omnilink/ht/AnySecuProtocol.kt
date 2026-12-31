package com.omnilink.ht

/**
 * Binary messages of the AnySecu W6 PRO's UHF/DMR module, as its factory "Poc-DMR" app sends them:
 * 68, command, read/write, set/result, checksum (2), length (2), data, 10. No Android dependencies.
 */
object AnySecuProtocol {
    const val SET_DIGITAL = 0x22
    const val SET_ANALOG = 0x23
    const val SET_INIT = 0x27
    const val SET_VOLUME = 0x2E
    const val QUERY_CALLER = 0x2B   // QUERY_DIGITAL_VOICE_INFORMATION; the factory app never uses it
    const val QUERY_VERSION = 0x34
    const val STATE = 0x36

    const val RECEIVE_START = 1
    const val RECEIVE_END = 2
    const val SEND_START = 3
    const val SEND_END = 4

    private const val HEAD = 0x68
    private const val END = 0x10
    private const val OVERHEAD = 9
    private const val MAX_DATA = 512
    private const val MAX_ID = 16776415
    private const val ALL_CALL = 16777215
    private const val GROUPS = 32

    private val CTCSS = ("62.5 67.0 69.3 71.9 74.4 77.0 79.7 82.5 85.4 88.5 91.5 94.8 97.4 100.0 103.5 107.2 110.9 114.8 118.8 123.0 " +
        "127.3 131.8 136.5 141.3 146.2 151.4 156.7 159.8 162.2 165.5 167.9 171.3 173.8 177.3 179.9 183.5 186.2 189.9 192.8 196.6 " +
        "199.5 203.5 206.5 210.7 218.1 225.7 229.1 233.6 241.8 250.3 254.1").split(' ')
    private val DCS = ("023 025 026 031 032 043 047 051 054 065 071 072 073 074 114 115 116 125 131 132 134 143 152 155 156 162 165 172 " +
        "174 205 223 226 243 244 245 251 261 263 265 271 306 311 315 331 343 346 351 364 365 371 411 412 413 423 431 432 445 464 465 " +
        "466 503 506 516 532 546 565 606 612 624 627 631 632 654 662 664 703 712 723 731 732 734 743 754").split(' ')
    private val DCS_RE = Regex("^D(\\d{3})([NI])$")

    /** One message from the module; [result] 0 means success in replies. */
    class Frame(val cmd: Int, val write: Boolean, val result: Int, val data: ByteArray)

    fun frame(cmd: Int, data: ByteArray): ByteArray {
        val b = ByteArray(OVERHEAD + data.size)
        b[0] = HEAD.toByte(); b[1] = cmd.toByte(); b[2] = 1; b[3] = 1
        b[6] = (data.size shr 8).toByte(); b[7] = data.size.toByte()
        data.copyInto(b, 8)
        b[b.size - 1] = END.toByte()
        val sum = checksum(b, b.size)
        b[4] = (sum shr 8).toByte(); b[5] = sum.toByte()
        return b
    }

    fun frame(cmd: Int, value: Int) = frame(cmd, byteArrayOf(value.toByte()))

    /** Ones' complement of the 16-bit ones' complement sum; 0 over a whole message whose checksum is right. */
    private fun checksum(b: ByteArray, n: Int): Int {
        var sum = 0
        for (i in 0 until n step 2) sum += ((b[i].toInt() and 255) shl 8) + (if (i + 1 < n) b[i + 1].toInt() and 255 else 0)
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    /** Data of a SET_ANALOG message; null when any field is not acceptable. */
    fun analogChannel(wide: Boolean, rx: String, tx: String, rxTone: String, txTone: String, squelch: Int, high: Boolean,
                      save: Boolean, volume: Int): ByteArray? {
        if (!UhfProtocol.freqOk(rx) || !UhfProtocol.freqOk(tx) || squelch !in 0..9) return null
        val r = tone(rxTone) ?: return null
        val t = tone(txTone) ?: return null
        return hz(rx) + hz(tx) + byteArrayOf(
            if (wide) 1 else 0, if (high) 1 else 0, squelch.coerceAtMost(8).toByte(),
            r.first.toByte(), r.second.toByte(), t.first.toByte(), t.second.toByte(),
            if (save) 1 else 2, volume.coerceIn(1, 9).toByte(),
            2,   // monitor off
            2,   // repeater talk-around off
        )
    }

    /**
     * Data of a SET_DIGITAL message; null when any field is not acceptable. [call]: "group", "private" or "all"; [to]: the
     * talkgroup or radio ID called; [groups]: further talkgroups to listen to; [id]: this radio's own DMR ID.
     */
    fun digitalChannel(rx: String, tx: String, id: Int, call: String, to: Int, groups: List<Int>, cc: Int, slot: Int, high: Boolean,
                       save: Boolean, volume: Int): ByteArray? {
        if (!UhfProtocol.freqOk(rx) || !UhfProtocol.freqOk(tx) || id !in 1..MAX_ID || cc !in 0..15 || slot !in 1..2) return null
        val type = listOf("private", "group", "all").indexOf(call)
        if (type < 0 || (call != "all" && to !in 1..MAX_ID)) return null
        val listen = ((if (call == "group") listOf(to) else emptyList()) + groups).distinct()
        if (listen.size > GROUPS || listen.any { it !in 1..MAX_ID }) return null
        var list = ByteArray(0)
        for (i in 0 until GROUPS) list += le(listen.getOrElse(i) { 0 })
        return hz(rx) + hz(tx) + le(id) + list + le(if (call == "all") ALL_CALL else to) + byteArrayOf(
            type.toByte(), if (high) 1 else 0, cc.toByte(), (slot - 1).toByte(), (slot - 1).toByte(),
            0,   // direct mode, also used through repeaters
            2,   // encryption off
        ) + ByteArray(8) { 0x30 } + byteArrayOf(if (save) 1 else 2, volume.coerceIn(1, 9).toByte(),
            0,   // microphone gain
            2,   // repeater talk-around off
        )
    }

    /** DMR ID of the caller in a QUERY_CALLER reply (call type, caller, called), or 0 when there is none. */
    fun caller(d: ByteArray): Int =
        if (d.size != 9) 0 else (0..3).fold(0) { v, i -> v or ((d[1 + i].toInt() and 255) shl (8 * i)) }.takeIf { it in 1..ALL_CALL } ?: 0

    private fun le(v: Int) = ByteArray(4) { (v shr (8 * it)).toByte() }

    /** "462.58750" -> 462587500 Hz, least significant byte first. */
    private fun hz(f: String): ByteArray {
        val v = f.replace(".", "").toInt() * 10
        return ByteArray(4) { (v shr (8 * it)).toByte() }
    }

    /** (type, index): 0 = none, 1 = CTCSS, 2 = normal DCS, 3 = inverted DCS; null when the module has no such tone. */
    fun tone(t: String): Pair<Int, Int>? {
        if (t.isEmpty()) return 0 to 0
        DCS_RE.matchEntire(t)?.let {
            val i = DCS.indexOf(it.groupValues[1])
            return if (i < 0) null else (if (it.groupValues[2] == "N") 2 else 3) to i
        }
        val i = CTCSS.indexOf(if ('.' in t) t else "$t.0")
        return if (i < 0) null else 1 to i
    }

    /** Collects serial bytes into messages, skipping text and damaged data. */
    class Parser(private val onFrame: (Frame) -> Unit) {
        private val buf = ByteArray(OVERHEAD + MAX_DATA)
        private var n = 0

        fun feed(src: ByteArray, count: Int) {
            for (i in 0 until count) {
                buf[n++] = src[i]
                while (n > 0 && !step()) { /* keep looking for a message start */ }
            }
        }

        /** True when more bytes are needed. */
        private fun step(): Boolean {
            if (buf[0].toInt() != HEAD) { drop(1); return false }
            if (n < 8) return true
            val len = ((buf[6].toInt() and 255) shl 8) or (buf[7].toInt() and 255)
            if (len > MAX_DATA) { drop(1); return false }
            val total = OVERHEAD + len
            if (n < total) return true
            if (buf[total - 1].toInt() != END || checksum(buf, total) != 0) { drop(1); return false }
            val f = Frame(buf[1].toInt() and 255, buf[2].toInt() == 1, buf[3].toInt() and 255, buf.copyOfRange(8, 8 + len))
            drop(total)
            onFrame(f)
            return false
        }

        private fun drop(k: Int) { buf.copyInto(buf, 0, k, n); n -= k }
    }
}
