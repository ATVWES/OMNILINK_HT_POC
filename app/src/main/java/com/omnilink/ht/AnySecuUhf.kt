package com.omnilink.ht

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileDescriptor
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Drives the UHF/DMR module of the AnySecu W6 PRO (Unisoc SC8541E) on analog and DMR channels: channel, receive audio and PTT.
 * In Repeat Mode it moves the same switches as the factory app's "gateway". Port, messages and switches are the ones its factory "Poc-DMR" app uses;
 * that app has to be closed; this one can't close it or see whether it is running.
 *
 * Never read /sys/class/misc/flyscale_misc: doing so restarted the radio.
 */
object AnySecuUhf : UhfRadio {
    @Volatile override var listener: UhfEngine.Listener? = null
    @Volatile override var active = false; private set
    override val dmr get() = available()
    // Measured on the radio 2027-01-02: "mic" records only zeros while relaying and "voice_rec" hears the room. "camcorder" is the
    // second input; with HEADSET_MIC on it carries the module, about 20 dB louder than the room and without hum.
    override val relaySource get() = "camcorder"

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val h by lazy { Handler(HandlerThread("uhf").apply { start() }.looper) }
    private val replies = LinkedBlockingQueue<AnySecuProtocol.Frame>()

    @Volatile private var fd: FileDescriptor? = null
    @Volatile private var wantMic = false
    @Volatile private var ready = false
    @Volatile private var channelSet = false
    @Volatile private var digital = false
    @Volatile private var dmrId = 0          // this radio's own ID; 0 = not set, listen only
    @Volatile private var rx = 0
    @Volatile private var caller = 0         // DMR ID of whoever is being received; 0 = not known
    private var callerTries = 0
    @Volatile private var keyed = false
    @Volatile private var keyedByNet = false // Repeat Mode: the network is being sent out on UHF
    @Volatile private var relay = false
    @Volatile private var netActive = false
    private var netBlocked = false
    private var userVolume = -1              // what the volume keys were set to before Repeat Mode
    private var version = ""
    private var detail = ""
    private var chan: JSONObject? = null
    private var saver = true
    private var limitS = 60
    private var volume = -1
    private var helloTries = 0
    private var keyedAt = 0L
    private var guard: Process? = null
    private var guardIn: OutputStream? = null

    override fun available() = RELAY_STATE.exists() && File(PORT).let { it.canRead() && it.canWrite() } && POWER.canWrite() && PTT.canWrite()

    override fun init(context: Context) {
        if (!::app.isInitialized) app = context.applicationContext
    }

    // ---------- control (any thread) ----------

    override fun start() {
        if (active || !available()) return
        active = true
        h.post(::open)
    }

    override fun stop() {
        if (!active) return
        wantMic = false
        active = false
        h.removeCallbacksAndMessages(null)
        h.post(::close)
    }

    override fun channel(c: JSONObject): String? {
        if (channelData(c, 1) == null) return "This UHF channel has a value the radio can't use"
        channelSet = false
        digital = c.has("dmr")
        h.post { chan = c; if (ready) applyChannel() }
        return null
    }

    override fun clearChannel() {
        channelSet = false
        h.post { chan = null; unkey() }
    }

    override fun config(c: JSONObject) {
        val save = c.optBoolean("save", true)
        val limit = c.optInt("limit", 60).coerceIn(15, MAX_LIMIT_S)
        val id = c.optInt("dmrId")
        h.post {
            limitS = limit
            val again = saver != save || (digital && dmrId != id)
            saver = save; dmrId = id
            if (again && ready) applyChannel()
        }
    }

    override fun relay(on: Boolean) {
        relay = on
        if (on) wantMic = false
        h.post {
            netBlocked = false
            if (on) { if (active && ready) relayOn() } else relayOff()
        }
    }

    private fun relayOn() {
        unkey()
        write(RELAY_SWITCH, "1")
        // The network reaches UHF through Android's own volume, so at zero nothing would be sent.
        if (userVolume < 0) userVolume = keyVolume()
        setKeyVolume((audio().getStreamMaxVolume(stream()) * RELAY_VOLUME).toInt().coerceAtLeast(1))
        speaker()
        pollSoon()
    }

    private fun relayOff() {
        unkey()
        main.post { RadioEngine.relayPtt(false) }
        relayState("0"); write(RELAY_SWITCH, "0"); write(HEADSET_MIC, "0")
        if (userVolume >= 0) { setKeyVolume(userVolume); userVolume = -1 }
        speaker()
    }

    /** Sends the network out on UHF while someone there is talking and the channel is free. */
    private fun followNetwork() {
        if (!relay || !active || !ready || !channelSet) return
        if (!netActive) {
            netBlocked = false
            if (keyedByNet) unkey()
        } else if (!keyed && rx == 0 && !netBlocked && !RadioEngine.isTransmitting) key(true)
    }

    override fun ptt(on: Boolean): String? {
        if (!on) {
            wantMic = false
            if (active) h.post { if (!wantMic) unkey() }
            return null
        }
        if (!active) return "UHF mode is off"
        if (relay) return "Repeat Mode is on"
        if (!ready) return "UHF radio is starting"
        if (!channelSet) return "Pick a UHF channel first"
        if (digital && dmrId == 0) return "Set your DMR ID in RF Settings first"
        if (rx != 0) return "Channel is busy"   // the factory app also refuses to transmit while receiving
        wantMic = true
        h.post { if (wantMic) key(false) }
        return null
    }

    /** Someone on AllStar started or stopped talking (from RadioEngine, which goes by the sound). */
    override fun networkAudio(on: Boolean) {
        netActive = on
        if (relay && active) h.post(::followNetwork)
    }

    override fun stateJson(): String = JSONObject().put("on", active).put("ready", ready).put("detail", detail).put("version", version)
        .put("rx", rx).put("caller", caller).put("signal", if (rx != 0) 100 else 0)   // the module only reports signal or no signal
        .put("tx", keyed).put("net", keyedByNet).put("relay", relay).toString()

    // ---------- module thread ----------

    private fun open() {
        if (!active) return
        detail = "Starting UHF"; publish()
        val f = runCatching { Os.open(PORT, OsConstants.O_RDWR or OsConstants.O_NOCTTY or OsConstants.O_NONBLOCK, 0) }.getOrElse {
            Log.w(TAG, "UHF port: ${it.message}")
            portFailed()
            return
        }
        if (!setSpeed()) { runCatching { Os.close(f) }; portFailed(); return }
        write(PTT, "0")   // in case an earlier run died while transmitting
        write(MIC, "0"); relayNow = ""; relayState("0")
        // The module is often already on, in whatever state it was left: always begin with a fresh start.
        write(POWER, "0"); SystemClock.sleep(POWER_OFF_MS); write(POWER, "1")
        fd = f
        Thread({ readLoop(f) }, "uhf-read").start()
        startGuard()
        helloTries = 0
        hello()
    }

    private fun portFailed() {
        detail = "UHF port not available"; publish()
        h.postDelayed(::open, 5000)
    }

    /** The module takes a few seconds to start, so keep asking until it answers. */
    private fun hello() {
        if (!active) return
        if (ask(AnySecuProtocol.SET_INIT, byteArrayOf(1))?.result != 0) {
            detail = if (++helloTries < 15) "Waiting for UHF" else "No answer - close PoC DMR"; publish()
            h.postDelayed(::hello, 700)
            return
        }
        version = ask(AnySecuProtocol.QUERY_VERSION, byteArrayOf(1))?.takeIf { it.result == 0 }?.data?.toString(Charsets.US_ASCII)?.trim('\u0000', ' ') ?: ""
        Log.i(TAG, "UHF module $version")
        ready = true; detail = ""; rx = 0; volume = -1
        speaker()
        applyChannel()
        if (relay) relayOn()
        publish()
        h.removeCallbacks(poll); h.postDelayed(poll, POLL_IDLE_MS)
    }

    private fun channelData(c: JSONObject, vol: Int): ByteArray? {
        val d = c.optJSONObject("dmr") ?: return if (c.has("dmr")) null else analogData(c, vol)
        val g = d.optJSONArray("groups")
        return AnySecuProtocol.digitalChannel(c.optString("rx"), c.optString("tx"), if (dmrId == 0) 1 else dmrId, d.optString("call"),
            d.optInt("to"), (0 until (g?.length() ?: 0)).map { g!!.optInt(it) }, d.optInt("cc", -1), d.optInt("slot"), c.optBoolean("high"), saver, vol)
    }

    private fun analogData(c: JSONObject, vol: Int) = AnySecuProtocol.analogChannel(c.optBoolean("wide", true), c.optString("rx"), c.optString("tx"),
        c.optString("rxTone"), c.optString("txTone"), c.optInt("sq", -1), c.optBoolean("high"), saver, vol)

    private fun applyChannel() {
        val c = chan ?: return
        unkey()
        channelSet = false
        volume = wantedVolume()
        val data = channelData(c, volume)
        val cmd = if (c.has("dmr")) AnySecuProtocol.SET_DIGITAL else AnySecuProtocol.SET_ANALOG
        val r = data?.let { ask(cmd, it) ?: ask(cmd, it) }
        channelSet = r?.result == 0
        detail = if (channelSet) "" else "Channel not accepted"
        Log.i(TAG, "UHF ${if (c.has("dmr")) "DMR" else "analog"} channel ${c.optString("rx")} result ${r?.result}")
        publish()
    }

    private fun close() {
        relay = false; netActive = false
        relayOff()
        h.removeCallbacksAndMessages(null)
        write(MIC, "0"); write(HEADSET_MIC, "0"); write(NET_TO_UHF, "0")
        rx = 0; ready = false; channelSet = false
        speaker()
        stopGuard()
        fd?.let { f ->
            fd = null
            write(POWER, "0")
            runCatching { Os.close(f) }
        }
        replies.clear()
        detail = ""; publish()
        if (active) h.post(::open)   // switched on again while closing
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (!active || !ready) return
            if (read(POWER) != "1") {   // the factory app switches the module off when it closes
                unkey(); rx = 0; speaker()
                if (relay) main.post { RadioEngine.relayPtt(false) }
                ready = false; channelSet = false
                write(POWER, "1")
                helloTries = 0; hello()
                return
            }
            if (keyed) {
                guardSay("t")
                if (SystemClock.elapsedRealtime() - keyedAt > limitS * 1000L) {
                    netBlocked = keyedByNet   // wait for the network to go quiet before sending again
                    wantMic = false; unkey(); fail("Transmit time limit (${limitS}s)")
                }
            } else {
                if (rx != 0 && read(BUSY) == "1") receive(false)   // missed the end-of-signal message
                val v = wantedVolume()
                if (channelSet && v != volume) { volume = v; ask(AnySecuProtocol.SET_VOLUME, byteArrayOf(v.toByte())) }
                if (rx != 0) { speaker(); askCaller() }
                if (relay) { if (rx != 0) main.post { RadioEngine.relayPtt(true) } else followNetwork() }
            }
            h.postDelayed(this, if (keyed || rx != 0) POLL_BUSY_MS else POLL_IDLE_MS)
        }
    }

    private fun askCaller() {
        if (!digital || caller != 0 || callerTries >= CALLER_TRIES) return
        callerTries++
        val r = ask(AnySecuProtocol.QUERY_CALLER, byteArrayOf(1))
        caller = if (r?.result == 0) AnySecuProtocol.caller(r.data) else 0
        if (caller != 0) publish()
        Log.i(TAG, "UHF caller reply ${r?.result} ${r?.data?.joinToString("") { "%02X".format(it) }}")
    }

    private fun pollSoon() { h.removeCallbacks(poll); h.postDelayed(poll, POLL_BUSY_MS) }

    private fun receive(on: Boolean) {
        val v = if (on) 2 else 0
        if (v == rx || !active || !ready || keyed) return
        rx = v
        caller = 0; callerTries = 0
        speaker()
        if (relay) main.post { RadioEngine.relayPtt(on) }
        publish()
        pollSoon()
    }

    private fun key(net: Boolean) {
        if (keyed || !active || !ready || !channelSet || rx != 0 || (digital && dmrId == 0)) return
        h.removeCallbacks(micOff)
        guardSay("t")
        if (net) {
            // The same switches, in the same order, as the factory app's network to UHF relay.
            relayState("1"); write(NET_TO_UHF, "1"); write(MIC, "1")
            if (!headset()) write(HEADSET_MIC, "1")
        } else {
            write(MIC, "1")
            write(HEADSET_MIC, if (headset()) "1" else "0")
        }
        if (!net && !wantMic) { micOff.run(); return }
        keyed = true; keyedByNet = net; keyedAt = SystemClock.elapsedRealtime()
        write(PTT, "1")
        if (read(PTT) != "1") { unkey(); fail("UHF transmit failed"); return }
        if (net) write(SPEAKER, "0")
        Log.i(TAG, if (net) "UHF TX on (network)" else "UHF TX on")
        publish()
        pollSoon()
    }

    private fun unkey() {
        if (!keyed) return
        var off = false
        for (i in 1..5) { write(PTT, "0"); if (read(PTT) == "0") { off = true; break } }
        Log.i(TAG, "UHF TX off after ${SystemClock.elapsedRealtime() - keyedAt}ms confirmed=$off")
        if (!off) { write(POWER, "0"); fail("UHF did not confirm stop - UHF module switched off") }
        if (keyedByNet) relayState("0")
        keyed = false; keyedByNet = false
        guardSay("i")
        h.postDelayed(micOff, MIC_OFF_MS)   // the factory app lets the last words out first
        publish()
        if (active) pollSoon()
    }

    private val micOff = Runnable { write(NET_TO_UHF, "0"); write(MIC, "0"); write(HEADSET_MIC, "0") }

    private fun fail(msg: String) {
        Log.w(TAG, msg)
        main.post { RadioEngine.listener?.onRadioError(msg) }
    }

    // ---------- audio ----------

    private fun audio() = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Suppress("DEPRECATION")
    private fun headset() = audio().isWiredHeadsetOn

    /** Module audio reaches the speaker or headset only while a signal is being received. */
    private fun speaker() {
        val on = active && ready && rx != 0 && !keyed
        if (relay && !keyed) { relayState(if (on) "1" else "0"); put(HEADSET_MIC, if (on) "1" else "0") }
        val plug = on && !relay && headset()
        put(RX_AUDIO, if (on && (relay || keyVolume() > 0)) "1" else "0")
        put(SPEAKER, if (on && !relay && !plug) "1" else "0")   // the factory app keeps the speaker off while it relays
        put(HEADSET, if (plug) "1" else "0")
    }

    /** The volume the keys change while this app is open. */
    private fun stream() = if (RadioEngine.communicationAudio) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
    private fun keyVolume() = audio().getStreamVolume(stream())
    private fun setKeyVolume(v: Int) { runCatching { audio().setStreamVolume(stream(), v, 0) }.onFailure { Log.w(TAG, "UHF volume: ${it.message}") } }

    /** The module has its own volume, 1 to 9; it follows the volume keys. */
    private fun wantedVolume(): Int {
        if (relay) return RELAY_MODULE_VOLUME
        val max = audio().getStreamMaxVolume(stream()).coerceAtLeast(1)
        return ((keyVolume() * 9 + max - 1) / max).coerceIn(1, 9)
    }

    // ---------- switches ----------

    private var relayNow = ""
    /** Written only when it changes; the sound driver acts on every write. */
    private fun relayState(v: String) { if (relayNow != v) { relayNow = v; write(RELAY_STATE, v) } }
    private fun put(f: File, v: String) { if (read(f) != v) write(f, v) }
    private fun read(f: File) = runCatching { f.readText().trim() }.getOrDefault("")
    private fun write(f: File, v: String) { runCatching { f.writeText(v) }.onFailure { Log.w(TAG, "UHF switch ${f.path}: ${it.message}") } }

    // ---------- serial port ----------

    /**
     * 57600 8N1, no flow control, no text conversion. This radio's stty reports success but ignores "57600", and its "raw"
     * leaves flow control on, so load the whole setup in its saved form ("stty -g") and read it back.
     */
    private fun setSpeed(): Boolean {
        stty(PORT_SETUP)
        val now = stty("-g")
        if (now != PORT_SETUP) Log.w(TAG, "UHF port setup is $now")
        return now == PORT_SETUP
    }

    @SuppressLint("NewApi")   // this radio runs Android 10
    private fun stty(arg: String): String = runCatching {
        val p = ProcessBuilder("/system/bin/stty", "-F", PORT, arg).redirectErrorStream(true).start()
        if (!p.waitFor(3, TimeUnit.SECONDS)) { p.destroy(); "timeout" } else p.inputStream.bufferedReader().readText().trim()
    }.getOrElse { it.message ?: "failed" }

    private fun send(bytes: ByteArray): Boolean {
        val f = fd ?: return false
        return runCatching { var off = 0; while (off < bytes.size) off += Os.write(f, bytes, off, bytes.size - off) }
            .onFailure { Log.w(TAG, "UHF write: ${it.message}") }.isSuccess
    }

    /** Sends one command and returns its reply, or null when none came in time. */
    private fun ask(cmd: Int, data: ByteArray): AnySecuProtocol.Frame? {
        replies.clear()
        if (!send(AnySecuProtocol.frame(cmd, data))) return null
        val end = SystemClock.elapsedRealtime() + REPLY_MS
        while (true) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            val r = replies.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (r.cmd == cmd && !r.write) return r
        }
    }

    private fun readLoop(f: FileDescriptor) {
        val buf = ByteArray(256)
        val parser = AnySecuProtocol.Parser(::onFrame)
        val p = StructPollfd().apply { fd = f; events = OsConstants.POLLIN.toShort() }
        while (fd === f) {
            try {
                if (Os.poll(arrayOf(p), 500) <= 0) continue
                val n = Os.read(f, buf, 0, buf.size)
                if (n > 0) parser.feed(buf, n) else Thread.sleep(20)
            } catch (e: Exception) {
                if (fd === f) Log.w(TAG, "UHF read: ${e.message}")
                Thread.sleep(100)
            }
        }
    }

    private fun onFrame(m: AnySecuProtocol.Frame) {
        if (m.cmd != AnySecuProtocol.STATE) { replies.offer(m); return }
        val state = m.data.firstOrNull()?.toInt() ?: return
        h.post {
            send(AnySecuProtocol.frame(AnySecuProtocol.STATE, 1))   // the module expects every state message acknowledged
            Log.i(TAG, "UHF state $state")
            when (state) {
                AnySecuProtocol.RECEIVE_START -> receive(true)
                AnySecuProtocol.RECEIVE_END -> receive(false)
            }
        }
    }

    // ---------- stuck transmitter guard ----------

    /** A small shell process that outlives this app: if the app dies, or stalls while transmitting, it releases the PTT line. */
    private fun startGuard() {
        stopGuard()
        val script = "s=i; while :; do if [ \"\$s\" = t ]; then read -t $GUARD_S s || { echo 0 > ${PTT.path}; s=i; }; " +
            "else read s || { echo 0 > ${PTT.path}; exit; }; fi; done"
        runCatching {
            guard = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true).start()
            guardIn = guard?.outputStream
        }.onFailure { Log.w(TAG, "UHF guard: ${it.message}") }
    }

    private fun guardSay(s: String) {
        runCatching { guardIn?.let { it.write("$s\n".toByteArray()); it.flush() } }.onFailure { Log.w(TAG, "UHF guard lost"); startGuard() }
    }

    private fun stopGuard() {
        val p = guard ?: return
        guard = null; guardIn = null
        p.destroy()   // only reached when the PTT line is already released
    }

    private fun publish() { val j = stateJson(); main.post { listener?.onUhfState(j) } }

    private fun gpio(n: Int) = File("/sys/class/gpio/gpio$n/value")

    private const val TAG = "OmniLinkHT"
    private const val PORT = "/dev/ttyS1"
    private const val PORT_SETUP = "0:0:18b1:0:3:1c:7f:15:4:0:1:0:11:13:1a:0:12:f:17:16:0:0:0"
    private val RELAY_STATE = File("/sys/kernel/relay_state/relay_state")
    private val RELAY_SWITCH = File("/sys/kernel/relay_switch/relay_switch")
    private val NET_TO_UHF = gpio(223)
    private val POWER = gpio(190)
    private val PTT = gpio(188)
    private val BUSY = gpio(189)          // 0 while a signal is being received
    private val MIC = gpio(222)
    private val HEADSET_MIC = gpio(179)
    private val RX_AUDIO = gpio(183)
    private val SPEAKER = gpio(233)
    private val HEADSET = gpio(249)
    private const val RELAY_MODULE_VOLUME = 9   // the factory app uses 4 with its own sound tuning file; without that 9 came in at a good level
    private const val RELAY_VOLUME = 0.28       // the factory app sets 7 of 25; to be tuned by ear
    private const val POWER_OFF_MS = 300L
    private const val REPLY_MS = 500L
    private const val CALLER_TRIES = 6
    private const val POLL_IDLE_MS = 2000L
    private const val POLL_BUSY_MS = 250L
    private const val MIC_OFF_MS = 400L
    private const val GUARD_S = 3
    private const val MAX_LIMIT_S = 180
}
