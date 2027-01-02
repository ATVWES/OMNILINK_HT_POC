package com.omnilink.ht

import java.io.File

/**
 * APRS text messages: what was sent and received, what still needs an answer, and the lines to send. Kept in one file, newest 100.
 * No Android and no network in here, so it can be tested on a PC.
 */
class AprsChat(private val file: File?, private val clock: () -> Long = System::currentTimeMillis) {
    /** state: wait, sent, ok, no, fail for ours; new, read for theirs. */
    class Msg(val n: Long, val out: Boolean, val call: String, val id: String, val at: Long, val text: String, var state: String) {
        var tries = 0
        var next = 0L
    }

    /** What one line from the server calls for: answers to send at once, and the message if it is a new one. */
    class Got(val answers: List<String>, val fresh: Msg?)

    private val list = ArrayList<Msg>()
    private var count = 0L
    private var ids = (clock() / 1000 % IDS).toInt()

    init { load() }

    @Synchronized fun all(): List<Msg> = list.toList()
    @Synchronized fun unread() = list.count { !it.out && it.state == "new" }

    /** Queues a message. Returns what is wrong with it in words for the user, or null. */
    @Synchronized fun send(me: String, to: String, text: String): String? {
        val t = text.trim()
        val call = address(to) ?: return "Enter a call sign like W1AW-9, or a 10 digit phone number"
        if (call == me) return "That is this radio's own call sign"
        if (t.isEmpty()) return "Write a message first"
        if (!TEXT.matches(t)) return "Up to 67 plain letters, numbers and signs, but not | ~ or {"
        val room = 67 - prefix(call).length
        if (t.length > room) return "A text to a phone can have up to $room letters"
        ids = (ids + 1) % IDS
        add(Msg(++count, true, call, ids.toString(36).uppercase().padStart(3, '0'), clock(), t, "wait"))
        return null
    }

    /** Sends one that got no answer again. */
    @Synchronized fun again(n: Long): Boolean {
        val m = list.find { it.n == n && it.out && (it.state == "fail" || it.state == "no") } ?: return false
        list.remove(m)
        add(Msg(++count, true, m.call, m.id, clock(), m.text, "wait"))
        return true
    }

    @Synchronized fun read(call: String): Boolean {
        val m = list.filter { !it.out && it.call == call && it.state == "new" }
        m.forEach { it.state = "read" }
        if (m.isNotEmpty()) store()
        return m.isNotEmpty()
    }

    @Synchronized fun delete(call: String) { if (list.removeAll { it.call == call }) store() }

    /** Lines to send now. Each is repeated, further and further apart, until the other station confirms it. */
    @Synchronized fun due(me: String): List<String> {
        val now = clock(); val lines = ArrayList<String>(); var changed = false
        for (m in list) {
            if (!m.out || (m.state != "wait" && m.state != "sent") || now < m.next) continue
            changed = true
            if (m.tries >= GAPS.size || now - m.at > TOO_OLD_MS) { m.state = "fail"; continue }
            lines += line(me, station(m.call), prefix(m.call) + m.text + "{" + m.id)
            m.state = "sent"; m.next = now + GAPS[m.tries++]
        }
        if (changed) store()
        return lines
    }

    /** Handles one line from the server. Anything that is not a message to this exact call sign is ignored. */
    @Synchronized fun take(me: String, raw: String): Got {
        val none = Got(emptyList(), null)
        // An iGate may wrap a packet heard on the air in one of its own.
        val packet = if (raw.contains(":}")) raw.substringAfter(":}") else raw
        val colon = packet.indexOf(':'); val arrow = packet.indexOf('>')
        if (arrow !in 1 until colon) return none
        val from = packet.substring(0, arrow).uppercase(); val body = packet.substring(colon + 1)
        if (from == me || !TO.matches(from) || body.length < 11 || body[0] != ':' || body[10] != ':') return none
        if (body.substring(1, 10).trim().uppercase() != me) return none
        var text = body.substring(11).filter { it >= ' ' && it != '\u007f' }.trim()
        ANSWER.matchEntire(text)?.let { a -> answered(from, a.groupValues[2], a.groupValues[1] == "ack"); return none }
        var id = ""
        WITH_ID.matchEntire(text)?.let { m ->
            text = m.groupValues[1].trimEnd(); id = m.groupValues[2]
            // "AB}CD" is message AB that also confirms our CD.
            id.substringAfter('}', "").let { if (it.isNotEmpty()) answered(from, it, true) }
        }
        val answers = if (id.isEmpty()) emptyList() else listOf(line(me, from, "ack$id"))
        text = text.take(200)
        // A phone's answer comes from the gateway as "@5551234567 text": show it as that phone's conversation.
        var who = from
        if (from == GATEWAY) FROM_PHONE.matchEntire(text)?.let { m -> address(PHONE + m.groupValues[1])?.let { who = it; text = m.groupValues[2] } }
        if (text.isEmpty()) return Got(answers, null)
        val now = clock(); val window = if (id.isEmpty()) 60_000L else 3_600_000L
        // A repeat means our confirmation got lost: confirm again, show it once.
        if (list.any { !it.out && it.call == who && it.id == id && it.text == text && now - it.at < window }) return Got(answers, null)
        return Got(answers, add(Msg(++count, false, who, id, now, text, "new")))
    }

    private fun answered(from: String, id: String, yes: Boolean) {
        val m = list.find { it.out && station(it.call) == from && it.id == id && it.state in listOf("wait", "sent", "fail") } ?: return
        m.state = if (yes) "ok" else "no"
        store()
    }

    private fun line(me: String, to: String, text: String) = "$me>${Aprs.TOCALL},TCPIP*::${to.padEnd(9)}:$text"

    private fun add(m: Msg): Msg {
        list += m
        while (list.size > KEEP) list.removeAt(0)
        store()
        return m
    }

    private fun store() {
        val f = file ?: return
        runCatching {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(list.joinToString("") { listOf(it.n, it.out, it.call, it.id, it.at, it.state, it.text).joinToString("\t") + "\n" })
            tmp.renameTo(f) || (f.delete() && tmp.renameTo(f))
        }
    }

    private fun load() {
        val f = file?.takeIf { it.exists() } ?: return
        runCatching { f.readLines() }.getOrDefault(emptyList()).forEach { s ->
            val p = s.split("\t", limit = 7)
            if (p.size == 7) runCatching { list += Msg(p[0].toLong(), p[1] == "true", p[2], p[3], p[4].toLong(), p[6], p[5]) }
        }
        count = list.maxOfOrNull { it.n } ?: 0
    }

    companion object {
        private const val KEEP = 100
        private const val IDS = 36 * 36 * 36
        private const val TOO_OLD_MS = 3_600_000L
        private val GAPS = longArrayOf(30_000, 60_000, 120_000, 240_000, 60_000)
        /** Stations, and services with names such as SMSGTE. */
        val TO = Regex("^(?=.{3,9}$)[A-Z0-9]+(-[A-Z0-9]{1,2})?$")
        /** The gateway that turns APRS messages into phone texts (aprs.wiki): send it "@5551234567 text". */
        private const val GATEWAY = "SMS"
        private const val PHONE = "$GATEWAY@"
        private val NUMBER = Regex("^(?:SMS ?@? ?)?\\+?([0-9(][0-9 ().-]*)$")
        private val FROM_PHONE = Regex("^@([0-9]{10,12})[ :]+(.+)$")

        /** What the user typed as it is kept: a call sign, or SMS@ and the digits of a phone number. Null when it is neither. */
        fun address(raw: String): String? {
            val s = raw.trim().uppercase()
            if (TO.matches(s)) return s
            val d = (NUMBER.matchEntire(s) ?: return null).groupValues[1].filter { it in '0'..'9' }
            // US and Canada have 10 digits, without the 1 in front; Australia 11 and the UK 12, with the country code.
            val n = if (d.length == 11 && d[0] == '1') d.drop(1) else d
            return if (n.length in 11..12 || n.length == 10 && n[0] > '1') PHONE + n else null
        }
        private fun station(call: String) = if (call.startsWith(PHONE)) GATEWAY else call
        private fun prefix(call: String) = if (call.startsWith(PHONE)) "@" + call.removePrefix(PHONE) + " " else ""
        val TEXT = Regex("^[ -z}]{1,67}$")
        private val ANSWER = Regex("^(ack|rej)([A-Za-z0-9]{1,5})(\\}.*)?$")
        private val WITH_ID = Regex("^(.*)\\{([A-Za-z0-9]{1,5}|[A-Za-z0-9]{1,2}\\}[A-Za-z0-9]{0,2})$")
    }
}
