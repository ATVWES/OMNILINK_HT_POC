package com.omnilink.ht

import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Minimal IAX2 (RFC 5456) client for calling a HamVoIP / AllStar app_rpt node directly,
 * the way IAXRpt and DVSwitch Mobile do: ulaw audio, radio key/unkey control frames, DTMF.
 */
class IaxClient(private val listener: Listener) {

    interface Listener {
        fun onState(state: State, detail: String)
        fun onVoice(ulaw: ByteArray)
        fun onText(text: String)
        fun onRemoteKey(keyed: Boolean)
    }

    enum class State { IDLE, CONNECTING, CONNECTED, FAILED }

    data class Account(
        val host: String,
        val port: Int,
        val node: String,
        val username: String,
        val password: String,
        val callerId: String,
    )

    private class Pending(val seq: Int, val packet: ByteArray, var sentAt: Long, var tries: Int = 1)

    private val lock = Any()
    private var socket: DatagramSocket? = null
    private var remote: InetSocketAddress? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var account: Account? = null

    private var localCall = 0
    private var remoteCall = 0
    private var oseq = 0
    private var iseq = 0
    private var startedAt = 0L
    private var lastTs = 0L
    private var lastVoiceTs = 0L
    private var lastFullVoiceHigh = -1L
    private var lastRxAt = 0L
    private var lastPingAt = 0L
    private var callToken: ByteArray? = null
    private var tokenRetries = 0
    private val pending = ArrayList<Pending>()

    @Volatile var state = State.IDLE
        private set

    fun connect(acct: Account) {
        disconnect()
        account = acct
        running = true
        thread = Thread({ run(acct) }, "iax2").apply { isDaemon = true; start() }
    }

    fun disconnect() {
        val t = thread
        synchronized(lock) {
            if (running && remoteCall != 0) runCatching { sendIax(IAX_HANGUP, ies { str(IE_CAUSE, "Bye") }) }
            running = false
        }
        socket?.close()
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(1500) }
        thread = null
        if (state != State.IDLE) setState(State.IDLE, "Disconnected")
    }

    fun sendVoice(ulaw: ByteArray) {
        synchronized(lock) { sendVoiceLocked(ulaw) }
    }

    private fun sendVoiceLocked(ulaw: ByteArray) {
        if (state != State.CONNECTED) return
        var ts = elapsed() / 20 * 20
        if (ts <= lastVoiceTs) ts = lastVoiceTs + 20
        lastVoiceTs = ts
        if (ts shr 16 != lastFullVoiceHigh) {
            // Full voice frame whenever the upper timestamp bits change (and for the first frame).
            lastFullVoiceHigh = ts shr 16
            sendFull(FRAME_VOICE, FORMAT_ULAW, ulaw, ts)
        } else {
            val p = ByteArray(4 + ulaw.size)
            p[0] = (localCall shr 8 and 0x7F).toByte()
            p[1] = (localCall and 0xFF).toByte()
            p[2] = (ts shr 8 and 0xFF).toByte()
            p[3] = (ts and 0xFF).toByte()
            System.arraycopy(ulaw, 0, p, 4, ulaw.size)
            send(p)
        }
    }

    /** New TX burst: start with a full voice frame so the node resyncs timestamps. */
    fun startTalkspurt() = synchronized(lock) { lastFullVoiceHigh = -1L }

    fun sendRadioKey(keyed: Boolean) = synchronized(lock) {
        if (state == State.CONNECTED) sendFull(FRAME_CONTROL, if (keyed) CONTROL_KEY else CONTROL_UNKEY, ByteArray(0))
    }

    /** Asks one node of the network (app_rpt's "K?") whether it is keyed; it answers with a "K" text. [me]: our name on the node. */
    fun askKeyed(node: String, me: String) = synchronized(lock) {
        if (state == State.CONNECTED && NAME_RE.matches(node) && NAME_RE.matches(me)) sendFull(FRAME_TEXT, 0, "K? $node $me 0 0\u0000".toByteArray())
    }

    fun sendDtmfDigit(digit: Char) = synchronized(lock) {
        if (state == State.CONNECTED) sendFull(FRAME_DTMF, digit.code, ByteArray(0))
    }

    // ---------- worker ----------

    private fun run(acct: Account) {
        try {
            setState(State.CONNECTING, "Resolving ${acct.host}…")
            val addr = InetAddress.getByName(acct.host)
            val sock = DatagramSocket().apply { soTimeout = 200 }
            synchronized(lock) {
                remote = InetSocketAddress(addr, acct.port)
                socket = sock
                callToken = null
                tokenRetries = 0
                startCall()
            }
            val buf = ByteArray(4096)
            while (running) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    if (pkt.address == addr && pkt.port == acct.port) handle(buf.copyOf(pkt.length))
                    else Log.d(TAG, "IAX ignored ${pkt.length} bytes from ${pkt.address}:${pkt.port}")
                } catch (e: SocketTimeoutException) {
                    // periodic housekeeping below
                }
                synchronized(lock) { if (running) tick() }
            }
        } catch (e: Exception) {
            if (running) fail(e.message ?: e.javaClass.simpleName)
        } finally {
            socket?.close()
        }
    }

    private fun startCall() {
        localCall = Random.nextInt(1, 0x7FFF)
        remoteCall = 0
        oseq = 0
        iseq = 0
        startedAt = System.currentTimeMillis()
        lastTs = 0
        lastVoiceTs = 0
        lastFullVoiceHigh = -1
        lastRxAt = startedAt
        lastPingAt = startedAt
        pending.clear()
        val a = account ?: return
        setState(State.CONNECTING, "Calling node ${a.node}…")
        sendIax(IAX_NEW, ies {
            short(IE_VERSION, 2)
            str(IE_CALLED_NUMBER, a.node)
            str(IE_USERNAME, a.username)
            if (a.callerId.isNotEmpty()) {
                str(IE_CALLING_NAME, a.callerId)
                str(IE_CALLING_NUMBER, a.callerId)
            }
            int(IE_FORMAT, FORMAT_ULAW)
            int(IE_CAPABILITY, FORMAT_ULAW)
            raw(IE_CALLTOKEN, callToken ?: ByteArray(0))
        })
    }

    private fun handle(d: ByteArray) {
        if (d.size < 4) return
        if (d[0].toInt() and 0x80 == 0) {
            if (d[0].toInt() == 0 && d[1].toInt() == 0) return // meta/trunk frame
            synchronized(lock) { lastRxAt = System.currentTimeMillis() }
            if (state == State.CONNECTED && d.size > 4) listener.onVoice(d.copyOfRange(4, d.size))
            return
        }
        if (d.size < 12) return
        var voice: ByteArray? = null
        var text: String? = null
        var remoteKey: Boolean? = null
        synchronized(lock) {
            val scall = (u8(d, 0) and 0x7F) shl 8 or u8(d, 1)
            val dcall = (u8(d, 2) and 0x7F) shl 8 or u8(d, 3)
            if (dcall != localCall) return
            val ts = u32(d, 4)
            val fOseq = u8(d, 8)
            val fIseq = u8(d, 9)
            val type = u8(d, 10)
            val raw = u8(d, 11)
            val sub = if (raw and 0x80 != 0) 1 shl (raw and 0x7F) else raw
            val payload = d.copyOfRange(12, d.size)
            Log.d(TAG, "IAX rx type=$type sub=$sub scall=$scall dcall=$dcall oseq=$fOseq iseq=$fIseq len=${payload.size}")
            lastRxAt = System.currentTimeMillis()
            if (remoteCall == 0 && !(type == FRAME_IAX && sub == IAX_CALLTOKEN)) remoteCall = scall
            ackThrough(fIseq)

            val isAckLike = type == FRAME_IAX && sub in NO_SEQ_COMMANDS
            if (type == FRAME_IAX && sub == IAX_CALLTOKEN) {
                val token = parseIes(payload)[IE_CALLTOKEN]
                if (token == null || ++tokenRetries > 2) { failLocked("Node requires a call token we could not satisfy"); return }
                callToken = token
                startCall()
                return
            }
            if (!isAckLike) {
                if (fOseq != iseq) {
                    val behind = (iseq - fOseq) and 0xFF
                    if (behind in 1..127) sendAck(ts) // retransmitted duplicate
                    return
                }
                iseq = (iseq + 1) and 0xFF
                sendAck(ts)
            }

            when (type) {
                FRAME_IAX -> handleIax(sub, payload, ts)
                FRAME_CONTROL -> when (sub) {
                    CONTROL_ANSWER -> setState(State.CONNECTED, "Connected")
                    CONTROL_KEY -> remoteKey = true
                    CONTROL_UNKEY -> remoteKey = false
                    CONTROL_HANGUP -> failLocked("Node hung up")
                    CONTROL_BUSY -> failLocked("Node busy")
                    CONTROL_CONGESTION -> failLocked("Node congested")
                }
                FRAME_VOICE -> if (state == State.CONNECTED) voice = payload
                FRAME_TEXT -> text = String(payload, Charsets.UTF_8).trimEnd('\u0000')
            }
        }
        voice?.let { listener.onVoice(it) }
        text?.let { if (it.isNotBlank()) { Log.d(TAG, "IAX text: ${it.take(400)}"); listener.onText(it) } }
        remoteKey?.let { listener.onRemoteKey(it) }
    }

    private fun handleIax(sub: Int, payload: ByteArray, ts: Long) {
        when (sub) {
            IAX_PING, IAX_POKE -> sendFull(FRAME_IAX, IAX_PONG, ByteArray(0), ts)
            IAX_LAGRQ -> sendFull(FRAME_IAX, IAX_LAGRP, ByteArray(0), ts)
            IAX_AUTHREQ -> {
                val ie = parseIes(payload)
                val methods = ie[IE_AUTHMETHODS]?.let { (u8(it, 0) shl 8) or u8(it, 1) } ?: 0
                val challenge = ie[IE_CHALLENGE]?.let { String(it, Charsets.US_ASCII) } ?: ""
                val a = account ?: return
                when {
                    methods and AUTH_MD5 != 0 -> sendIax(IAX_AUTHREP, ies {
                        str(IE_USERNAME, a.username)
                        str(IE_MD5_RESULT, md5Hex(challenge + a.password))
                    })
                    methods and AUTH_PLAINTEXT != 0 -> sendIax(IAX_AUTHREP, ies {
                        str(IE_USERNAME, a.username)
                        str(IE_PASSWORD, a.password)
                    })
                    else -> failLocked("Node wants RSA auth; set auth=md5 for this user in iax.conf")
                }
                setState(State.CONNECTING, "Authenticating…")
            }
            IAX_ACCEPT -> {
                val fmt = parseIes(payload)[IE_FORMAT]?.let { u32(it, 0) } ?: FORMAT_ULAW.toLong()
                if (fmt and FORMAT_ULAW.toLong() == 0L) {
                    failLocked("Node did not accept ulaw (allow=ulaw in iax.conf)")
                } else {
                    setState(State.CONNECTED, "Connected")
                }
            }
            IAX_REJECT -> failLocked("Rejected: " + causeOf(payload, "check username/password/node"))
            IAX_HANGUP -> failLocked("Node hung up: " + causeOf(payload, "no reason"))
            IAX_INVAL -> failLocked("Call no longer valid on node")
            IAX_TXREQ -> sendIax(IAX_TXREJ, ByteArray(0))
            IAX_VNAK -> pending.forEach { resend(it) }
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        for (p in pending.toList()) {
            if (now - p.sentAt < RETRANSMIT_MS) continue
            if (p.tries >= MAX_TRIES) {
                failLocked(if (state == State.CONNECTED) "Link lost (no ACK from node)" else "No answer from ${remote?.hostString}:${remote?.port}")
                return
            }
            resend(p)
        }
        if (state == State.CONNECTED) {
            if (now - lastPingAt > PING_MS) {
                lastPingAt = now
                sendIax(IAX_PING, ByteArray(0))
            }
            if (now - lastRxAt > TIMEOUT_MS) failLocked("Link timed out")
        }
    }

    // ---------- framing ----------

    private fun elapsed(): Long = System.currentTimeMillis() - startedAt

    private fun nextTs(): Long {
        val t = maxOf(elapsed(), lastTs + 1)
        lastTs = t
        return t
    }

    private fun sendIax(sub: Int, ies: ByteArray) = sendFull(FRAME_IAX, sub, ies)

    private fun sendFull(type: Int, sub: Int, payload: ByteArray, ts: Long = nextTs()) {
        val p = ByteArray(12 + payload.size)
        p[0] = (0x80 or (localCall shr 8 and 0x7F)).toByte()
        p[1] = (localCall and 0xFF).toByte()
        p[2] = (remoteCall shr 8 and 0x7F).toByte()
        p[3] = (remoteCall and 0xFF).toByte()
        putU32(p, 4, ts)
        p[8] = oseq.toByte()
        p[9] = iseq.toByte()
        p[10] = type.toByte()
        p[11] = sub.toByte()
        System.arraycopy(payload, 0, p, 12, payload.size)
        if (type != FRAME_VOICE) Log.d(TAG, "IAX tx type=$type sub=$sub call=$localCall/$remoteCall oseq=$oseq iseq=$iseq to=$remote")
        pending.add(Pending(oseq, p, System.currentTimeMillis()))
        oseq = (oseq + 1) and 0xFF
        send(p)
    }

    private fun sendAck(ts: Long) {
        val p = ByteArray(12)
        p[0] = (0x80 or (localCall shr 8 and 0x7F)).toByte()
        p[1] = (localCall and 0xFF).toByte()
        p[2] = (remoteCall shr 8 and 0x7F).toByte()
        p[3] = (remoteCall and 0xFF).toByte()
        putU32(p, 4, ts)
        p[8] = oseq.toByte()
        p[9] = iseq.toByte()
        p[10] = FRAME_IAX.toByte()
        p[11] = IAX_ACK.toByte()
        send(p)
    }

    private fun resend(p: Pending) {
        p.packet[2] = (0x80 or (remoteCall shr 8 and 0x7F)).toByte() // R bit + now-known dest call
        p.packet[3] = (remoteCall and 0xFF).toByte()
        p.packet[9] = iseq.toByte()
        p.sentAt = System.currentTimeMillis()
        p.tries++
        send(p.packet)
    }

    /** Peer's iseqno = next frame it expects from us: everything before it is acknowledged. */
    private fun ackThrough(peerIseq: Int) {
        pending.removeAll { ((peerIseq - it.seq) and 0xFF) in 1..127 }
    }

    private fun send(p: ByteArray) {
        val s = socket ?: return
        val r = remote ?: return
        try {
            s.send(DatagramPacket(p, p.size, r))
        } catch (e: Exception) {
            Log.w(TAG, "send failed: ${e.message}")
        }
    }

    // ---------- state ----------

    private fun setState(s: State, detail: String) {
        state = s
        listener.onState(s, detail)
    }

    private fun fail(msg: String) = synchronized(lock) { failLocked(msg) }

    private fun failLocked(msg: String) {
        if (!running) return
        if (remoteCall != 0) runCatching { sendIax(IAX_HANGUP, ies { str(IE_CAUSE, "Client error") }) }
        running = false
        Log.w(TAG, "IAX failed: $msg")
        setState(State.FAILED, msg)
    }

    // ---------- information elements ----------

    private class IeWriter {
        val out = ByteArrayOutputStream()
        fun raw(id: Int, v: ByteArray) { out.write(id); out.write(v.size); out.write(v) }
        fun str(id: Int, v: String) = raw(id, v.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(255, it.size)) })
        fun short(id: Int, v: Int) = raw(id, byteArrayOf((v shr 8).toByte(), v.toByte()))
        fun int(id: Int, v: Int) = raw(id, byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
    }

    private fun ies(block: IeWriter.() -> Unit): ByteArray = IeWriter().apply(block).out.toByteArray()

    private fun parseIes(d: ByteArray): Map<Int, ByteArray> {
        val m = HashMap<Int, ByteArray>()
        var i = 0
        while (i + 2 <= d.size) {
            val id = u8(d, i)
            val len = u8(d, i + 1)
            if (i + 2 + len > d.size) break
            m[id] = d.copyOfRange(i + 2, i + 2 + len)
            i += 2 + len
        }
        return m
    }

    private fun causeOf(payload: ByteArray, fallback: String): String =
        parseIes(payload)[IE_CAUSE]?.let { String(it, Charsets.UTF_8) }?.takeIf { it.isNotBlank() } ?: fallback

    companion object {
        private const val TAG = "OmniLinkHT"
        private const val RETRANSMIT_MS = 1000L
        private const val MAX_TRIES = 6
        private const val PING_MS = 15_000L
        private const val TIMEOUT_MS = 60_000L

        const val FRAME_DTMF = 0x01
        const val FRAME_VOICE = 0x02
        const val FRAME_CONTROL = 0x04
        const val FRAME_IAX = 0x06
        const val FRAME_TEXT = 0x07
        private val NAME_RE = Regex("^[A-Za-z0-9-]{1,20}$")
        const val FORMAT_ULAW = 0x04

        const val CONTROL_HANGUP = 1
        const val CONTROL_ANSWER = 4
        const val CONTROL_BUSY = 5
        const val CONTROL_CONGESTION = 8
        const val CONTROL_KEY = 12
        const val CONTROL_UNKEY = 13

        const val IAX_NEW = 0x01
        const val IAX_PING = 0x02
        const val IAX_PONG = 0x03
        const val IAX_ACK = 0x04
        const val IAX_HANGUP = 0x05
        const val IAX_REJECT = 0x06
        const val IAX_ACCEPT = 0x07
        const val IAX_AUTHREQ = 0x08
        const val IAX_AUTHREP = 0x09
        const val IAX_INVAL = 0x0A
        const val IAX_LAGRQ = 0x0B
        const val IAX_LAGRP = 0x0C
        const val IAX_VNAK = 0x12
        const val IAX_TXREQ = 0x16
        const val IAX_TXCNT = 0x17
        const val IAX_TXACC = 0x18
        const val IAX_TXREJ = 0x1B
        const val IAX_POKE = 0x1E
        const val IAX_CALLTOKEN = 0x28
        private val NO_SEQ_COMMANDS = setOf(IAX_ACK, IAX_INVAL, IAX_VNAK, IAX_TXCNT, IAX_TXACC)

        const val IE_CALLED_NUMBER = 0x01
        const val IE_CALLING_NUMBER = 0x02
        const val IE_CALLING_NAME = 0x04
        const val IE_USERNAME = 0x06
        const val IE_PASSWORD = 0x07
        const val IE_CAPABILITY = 0x08
        const val IE_FORMAT = 0x09
        const val IE_VERSION = 0x0B
        const val IE_AUTHMETHODS = 0x0E
        const val IE_CHALLENGE = 0x0F
        const val IE_MD5_RESULT = 0x10
        const val IE_CAUSE = 0x16
        const val IE_CALLTOKEN = 0x36
        const val AUTH_PLAINTEXT = 1
        const val AUTH_MD5 = 2

        private fun u8(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
        private fun u32(d: ByteArray, i: Int): Long =
            if (d.size < i + 4) 0L
            else (u8(d, i).toLong() shl 24) or (u8(d, i + 1).toLong() shl 16) or (u8(d, i + 2).toLong() shl 8) or u8(d, i + 3).toLong()

        private fun putU32(p: ByteArray, i: Int, v: Long) {
            p[i] = (v shr 24).toByte(); p[i + 1] = (v shr 16).toByte(); p[i + 2] = (v shr 8).toByte(); p[i + 3] = v.toByte()
        }

        private fun md5Hex(s: String): String =
            MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
