package com.omnilink.ht

/** G.711 mu-law codec (8 kHz, 16-bit PCM <-> 8-bit ulaw). */
object G711 {
    private val decodeTable = ShortArray(256) { ulawToLinear(it) }

    fun decode(ulaw: ByteArray): ShortArray = ShortArray(ulaw.size) { decodeTable[ulaw[it].toInt() and 0xFF] }

    fun encode(pcm: ShortArray): ByteArray = ByteArray(pcm.size) { linearToUlaw(pcm[it].toInt()) }

    private fun ulawToLinear(value: Int): Short {
        val u = value.inv() and 0xFF
        val exponent = (u shr 4) and 0x07
        val sample = ((((u and 0x0F) shl 3) + 0x84) shl exponent) - 0x84
        return (if (u and 0x80 != 0) -sample else sample).toShort()
    }

    private fun linearToUlaw(pcm: Int): Byte {
        val sign = if (pcm < 0) 0x80 else 0
        val sample = minOf(if (pcm < 0) -pcm else pcm, 32635) + 0x84
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && sample and mask == 0) {
            exponent--
            mask = mask shr 1
        }
        val mantissa = (sample shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }
}
