package com.omnilink.ht

import android.app.ActivityManager
import android.content.Context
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

/** Text commands of the ZL8668 UHF module, checked before anything is sent to it. No Android dependencies. */
object UhfProtocol {
    const val MIN_MHZ = 400.0
    const val MAX_MHZ = 470.0
    private val FREQ_RE = Regex("^\\d{3}\\.\\d{5}$")
    private val CTCSS_RE = Regex("^\\d{2,3}(\\.\\d)?$")
    private val DCS_RE = Regex("^D(\\d{3})([NI])$")

    /** AT+DMOSETCH=bandwidth,rx,tx,rxTone,txTone,squelch,power; null when any field is not acceptable. */
    fun setChannel(wide: Boolean, rx: String, tx: String, rxTone: String, txTone: String, squelch: Int, high: Boolean): String? {
        if (!freqOk(rx) || !freqOk(tx) || squelch !in 0..9) return null
        val r = tone(rxTone) ?: return null
        val t = tone(txTone) ?: return null
        return "AT+DMOSETCH=${if (wide) 1 else 0},$rx,$tx,$r,$t,$squelch,${if (high) 1 else 0}"
    }

    fun freqOk(f: String) = FREQ_RE.matches(f) && f.toDouble() in MIN_MHZ..MAX_MHZ

    /** "" = none, "141.3" = CTCSS, "D132N" / "D132I" = DCS (the module wants DN132 / DI132). */
    fun tone(t: String): String? {
        if (t.isEmpty()) return "0"
        DCS_RE.matchEntire(t)?.let { return "D${it.groupValues[2]}${it.groupValues[1]}" }
        return if (CTCSS_RE.matches(t) && t.toDouble() in 60.0..260.0) t else null
    }

    fun ptt(on: Boolean) = "AT+DMOSETTXON=${if (on) 1 else 0},0"
    fun awake(on: Boolean) = "AT+DMOPWRCTRL=${if (on) 1 else 0}"

    /** Value part of "+DMOxxx:value", or null when the line is a different reply. */
    fun value(line: String, name: String): String? {
        val i = line.indexOf("+$name:")
        return if (i < 0) null else line.substring(i + name.length + 2).trim()
    }

    /** +DMOSTATQ:tx,rx,signal,adc,... -> (rx state, signal 0..100). A strong nearby signal reads about 20. */
    fun status(value: String): Pair<Int, Int>? {
        val p = value.split(',').map { it.trim().toIntOrNull() }
        if (p.size < 4) return null
        return Pair(p[1] ?: return null, ((p[2] ?: 0) * 5).coerceIn(0, 100))
    }
}

/**
 * Drives the ZL8668's analog UHF module over its internal serial port: channel, receive audio, PTT and the
 * UHF <-> AllStar relay. The factory launcher normally does this; it is closed while UHF mode is on.
 *
 * Audio switches (sysfs, the same files the launcher's GpioCtrl writes): the module's microphone input is the real
 * mic or Android's audio output (rpt_nb_sw), and Android's microphone input is the real mic or the module's receive
 * audio (rpt_wb_sw). That crossover is what the factory "transfer" switch uses.
 */
object Zl8668Uhf : UhfRadio {
    @Volatile override var listener: UhfEngine.Listener? = null

    /** True while UHF mode owns the module and the audio switches. */
    @Volatile override var active = false; private set

    private enum class Key { NONE, MIC, NETWORK }

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val h by lazy { Handler(HandlerThread("uhf").apply { start() }.looper) }
    private val replies = LinkedBlockingQueue<String>()

    @Volatile private var fd: FileDescriptor? = null
    @Volatile private var wantMic = false
    @Volatile private var ready = false
    @Volatile private var channelSet = false
    @Volatile private var relay = false
    @Volatile private var netActive = false
    private var netBlocked = false
    private var keyed = Key.NONE
    private var rx = 0
    private var signal = 0
    private var version = ""
    private var detail = ""
    private var channelCmd: String? = null
    private var powerBefore = ""
    private var saver = true
    private var limitS = 60
    private var monitor = true
    private var silentPolls = 0
    private var keyedAt = 0L
    private var guard: Process? = null
    private var guardIn: OutputStream? = null

    override fun available(): Boolean = File(PORT).let { it.exists() && it.canRead() && it.canWrite() } && POWER.canWrite()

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

    /** Returns an error message when the channel is not usable. */
    override fun channel(c: JSONObject): String? {
        if (c.has("dmr")) return "This radio can't use DMR channels"
        val cmd = UhfProtocol.setChannel(c.optBoolean("wide", true), c.optString("rx"), c.optString("tx"), c.optString("rxTone"),
            c.optString("txTone"), c.optInt("sq", -1), c.optBoolean("high")) ?: return "This UHF channel has a value the radio can't use"
        channelSet = false
        h.post { channelCmd = cmd; if (ready) applyChannel() }
        return null
    }

    override fun clearChannel() {
        channelSet = false
        h.post { channelCmd = null; unkey() }
    }

    override fun config(c: JSONObject) {
        val save = c.optBoolean("save", true)
        val limit = c.optInt("limit", 60).coerceIn(15, MAX_LIMIT_S)
        val speaker = c.optBoolean("monitor", true)
        h.post {
            limitS = limit; monitor = speaker
            if (saver != save) { saver = save; if (ready && rx == 0 && keyed == Key.NONE) ask(UhfProtocol.awake(!save), "DMOPWRCTRL") }
        }
    }

    override fun relay(on: Boolean) {
        relay = on
        if (on) wantMic = false
        h.post {
            if (on) return@post
            netBlocked = false
            if (keyed == Key.NETWORK) unkey()
            main.post { RadioEngine.relayPtt(false) }
            if (keyed == Key.NONE) audioIdleOrReceive()
        }
    }

    override fun ptt(on: Boolean): String? {
        if (!on) {
            wantMic = false
            if (active) h.post { if (keyed == Key.MIC && !wantMic) unkey() }
            return null
        }
        if (!active) return "UHF mode is off"
        if (relay) return "Repeat Mode is on"
        if (!ready) return "UHF radio is starting"
        if (!channelSet) return "Pick a UHF channel first"
        wantMic = true
        h.post { if (wantMic && keyed == Key.NONE) key(Key.MIC) }
        return null
    }

    /** Someone on AllStar started or stopped talking (from RadioEngine, which goes by the sound). */
    override fun networkAudio(on: Boolean) {
        netActive = on
        if (relay && active) h.post(::followNetwork)
    }

    override fun stateJson(): String = JSONObject().put("on", active).put("ready", ready).put("detail", detail).put("version", version)
        .put("rx", rx).put("signal", signal).put("tx", keyed != Key.NONE).put("net", keyed == Key.NETWORK).put("relay", relay).toString()

    // ---------- module thread ----------

    private fun open() {
        if (!active) return
        detail = "Starting UHF"; publish()
        closeFactoryApp()
        powerBefore = read(POWER)
        if (powerBefore != "1") write(POWER, "1")
        val f = runCatching { Os.open(PORT, OsConstants.O_RDWR or OsConstants.O_NOCTTY, 0) }.getOrElse {
            Log.w(TAG, "UHF port: ${it.message}")
            detail = "UHF port not available"; publish()
            h.postDelayed(::open, 5000)
            return
        }
        fd = f
        Thread({ readLoop(f) }, "uhf-read").start()
        startGuard()
        hello()
    }

    /** The module needs a few seconds after power-on, so keep asking until it answers. */
    private fun hello() {
        if (!active) return
        if (ask("AT+DMOCONNECT", "DMOCONNECT") == null) {   // answers 0, or 1 while a signal is being received
            detail = "Waiting for UHF"; publish()
            h.postDelayed(::hello, 700)
            return
        }
        forceUnkey()   // in case an earlier run died while transmitting
        version = ask("AT+DMOVERQ", "DMOVERQ") ?: ""
        Log.i(TAG, "UHF module $version")
        ask(UhfProtocol.awake(!saver), "DMOPWRCTRL")
        ready = true; detail = ""; silentPolls = 0; rx = 0
        audioIdleOrReceive()
        applyChannel()
        publish()
        h.postDelayed(poll, POLL_IDLE_MS)
    }

    private fun applyChannel() {
        val cmd = channelCmd ?: return
        if (keyed != Key.NONE) unkey()
        val r = ask(cmd, "DMOSETCH") ?: ask(cmd, "DMOSETCH")
        channelSet = r == "0"
        detail = if (channelSet) "" else "Channel not accepted"
        if (!channelSet) Log.w(TAG, "UHF channel refused: $cmd -> $r")
        publish()
    }

    private fun close() {
        unkey()
        if (rx != 0) { rx = 0; main.post { RadioEngine.relayPtt(false) } }
        ready = false; channelSet = false; relay = false; netActive = false
        audioIdleOrReceive()
        stopGuard()
        fd?.let { f -> fd = null; runCatching { Os.close(f) } }
        if (powerBefore == "0") write(POWER, "0")
        replies.clear()
        detail = ""; publish()
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (!active) return
            val busy = rx != 0 || keyed != Key.NONE
            if (keyed != Key.NONE) {
                guardSay("t")
                setAudio()
                if (SystemClock.elapsedRealtime() - keyedAt > limitS * 1000L) timeLimit()
            } else {
                val s = ask("AT+DMOSTATQ", "DMOSTATQ")?.let(UhfProtocol::status)
                if (s == null) {
                    if (++silentPolls >= 4) { ready = false; channelSet = false; Log.w(TAG, "UHF module stopped answering"); hello(); return }
                } else {
                    silentPolls = 0
                    signal = if (s.first == 0) 0 else s.second
                    receive(s.first)
                    if (rx != 0) { setAudio(); publish() }
                }
                if (relay) { if (rx == 2) main.post { RadioEngine.relayPtt(true) } else followNetwork() }
            }
            if (!busy) closeFactoryApp()
            h.postDelayed(this, if (keyed != Key.NONE) POLL_TX_MS else if (rx != 0) POLL_RX_MS else POLL_IDLE_MS)
        }
    }

    private fun pollSoon() { h.removeCallbacks(poll); h.postDelayed(poll, POLL_TX_MS) }

    /** 0 = quiet, 1 = a signal without the right tone, 2 = audio. */
    private fun receive(state: Int) {
        if (state == rx || !active || !ready || keyed != Key.NONE) return
        rx = state
        if (state == 0) signal = 0
        if (saver) ask(UhfProtocol.awake(state != 0), "DMOPWRCTRL")
        audioIdleOrReceive()
        if (relay) main.post { RadioEngine.relayPtt(state == 2) }
        publish()
        pollSoon()
    }

    private fun followNetwork() {
        if (!relay || !active || !ready || !channelSet) return
        if (!netActive) {
            netBlocked = false
            if (keyed == Key.NETWORK) unkey()
        } else if (keyed == Key.NONE && rx != 2 && !netBlocked && !RadioEngine.isTransmitting) key(Key.NETWORK)
    }

    private fun key(who: Key) {
        rx = 0; signal = 0
        keyed = who; keyedAt = SystemClock.elapsedRealtime()
        setAudio()
        ask(UhfProtocol.awake(true), "DMOPWRCTRL")
        guardSay("t")
        // Released (or closed) while the module was waking up: never go on the air.
        if (!active || (who == Key.MIC && !wantMic)) { unkey(); return }
        val r = ask(UhfProtocol.ptt(true), "DMOSETTXON")
        if (r != "0") {
            unkey()
            fail("UHF transmit failed")
            return
        }
        Log.i(TAG, "UHF TX on ($who) +${SystemClock.elapsedRealtime() - keyedAt}ms")
        publish()
        pollSoon()
    }

    private fun unkey() {
        if (keyed == Key.NONE) return
        val ms = SystemClock.elapsedRealtime() - keyedAt
        val ok = forceUnkey()
        Log.i(TAG, "UHF TX off after ${ms}ms confirmed=$ok")
        if (!ok) { fail("UHF did not confirm stop - turn Analog off"); write(POWER, "0"); ready = false; h.postDelayed({ write(POWER, "1"); hello() }, 1500) }
        keyed = Key.NONE
        if (ok) guardSay("i")
        if (saver && ready) ask(UhfProtocol.awake(false), "DMOPWRCTRL")
        audioIdleOrReceive()
        publish()
        if (active) pollSoon()
    }

    private fun forceUnkey(): Boolean {
        repeat(5) { if (ask(UhfProtocol.ptt(false), "DMOSETTXON") == "0") return true }
        return false
    }

    private fun timeLimit() {
        val net = keyed == Key.NETWORK
        wantMic = false
        netBlocked = net   // wait for the network to go quiet before relaying again
        unkey()
        fail("Transmit time limit (${limitS}s)")
    }

    private fun fail(msg: String) {
        Log.w(TAG, msg)
        main.post { RadioEngine.listener?.onRadioError(msg) }
    }

    // ---------- audio switches ----------

    private fun audioIdleOrReceive() = setAudio()

    /** Puts every switch where the current state needs it; repeated while busy because the factory app may move them. */
    private fun setAudio() {
        val own = active && ready
        val receiving = own && keyed == Key.NONE && rx == 2
        val fromNet = own && keyed == Key.NETWORK
        // Speaker: module audio while receiving, else Android's.
        put(NB_SPK, if (receiving) "0" else "1"); put(WB_SPK, if (receiving) "1" else "0")
        put(AMP_AUTO, if (receiving || (own && keyed != Key.NONE)) "0" else "1")
        put(AMP, if ((receiving || fromNet) && (!relay || monitor)) "1" else "0")
        // Module mic: the real mic only while talking on UHF. Android mic: the module only while relaying UHF to the network.
        val moduleTalks = own && (keyed == Key.MIC || (relay && receiving))
        put(MIC_NB, if (moduleTalks) "0" else "1"); put(MIC_WB, if (moduleTalks) "1" else "0")
    }

    private fun put(f: File, v: String) { if (read(f) != v) write(f, v) }
    private fun read(f: File) = runCatching { f.readText().trim() }.getOrDefault("")
    private fun write(f: File, v: String) { runCatching { f.writeText(v) }.onFailure { Log.w(TAG, "UHF switch ${f.path}: ${it.message}") } }

    /** The factory launcher reads the same port and moves the same switches; it restarts by itself with the HOME key. */
    private fun closeFactoryApp() {
        runCatching { (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).killBackgroundProcesses(LAUNCHER) }
    }

    // ---------- serial port ----------

    /** Sends one command and returns the value of its reply, or null when none came in time. */
    private fun ask(cmd: String, name: String): String? {
        val f = fd ?: return null
        replies.clear()
        val bytes = (cmd + "\r\n").toByteArray(Charsets.US_ASCII)
        val sent = runCatching { var off = 0; while (off < bytes.size) off += Os.write(f, bytes, off, bytes.size - off) }
        if (sent.isFailure) { Log.w(TAG, "UHF write: ${sent.exceptionOrNull()?.message}"); return null }
        val end = SystemClock.elapsedRealtime() + REPLY_MS
        while (true) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            val line = replies.poll(left, TimeUnit.MILLISECONDS) ?: return null
            UhfProtocol.value(line, name)?.let { return it }
        }
    }

    private fun readLoop(f: FileDescriptor) {
        val buf = ByteArray(256)
        val line = StringBuilder()
        val p = StructPollfd().apply { fd = f; events = OsConstants.POLLIN.toShort() }
        while (fd === f) {
            try {
                if (Os.poll(arrayOf(p), 500) <= 0) continue
                val n = Os.read(f, buf, 0, buf.size)
                if (n <= 0) { Thread.sleep(20); continue }
                for (i in 0 until n) {
                    val c = buf[i].toInt().toChar()
                    if (c == '\r' || c == '\n') {
                        if (line.isNotEmpty()) onLine(line.toString())
                        line.setLength(0)
                    } else if (line.length < 200) line.append(c)
                }
            } catch (e: Exception) {
                if (fd === f) Log.w(TAG, "UHF read: ${e.message}")
                Thread.sleep(100)
            }
        }
    }

    private fun onLine(line: String) {
        val state = UhfProtocol.value(line, "DMORXSTATE")
        if (state == null) { replies.offer(line); return }
        val v = state.substringBefore(',').trim().toIntOrNull() ?: return
        h.post { receive(v) }
    }

    // ---------- stuck transmitter guard ----------

    /**
     * A small shell process that outlives this app: if the app dies, or stops reporting while transmitting, it tells the
     * module to stop transmitting.
     */
    private fun startGuard() {
        stopGuard()
        val script = "U() { for n in 1 2 3; do printf 'AT+DMOSETTXON=0,0\\r\\n' > $PORT; sleep 0.2; done; }; s=i; while :; do " +
            "if [ \"\$s\" = t ]; then read -t $GUARD_S s || { U; s=i; }; else read s || { U; exit; }; fi; done"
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
        p.destroy()   // only reached when the module is already unkeyed
    }

    private fun publish() { val j = stateJson(); main.post { listener?.onUhfState(j) } }

    private const val TAG = "OmniLinkHT"
    private const val PORT = "/dev/ttyHSL1"
    private const val LAUNCHER = "com.youdo.dmr.launcher"
    private val POWER = File("/sys/class/leds/nb_pdn/brightness")
    private val NB_SPK = File("/sys/class/leds/nb_spk_en/brightness")
    private val WB_SPK = File("/sys/class/leds/wb_spk_en/brightness")
    private val MIC_NB = File("/sys/class/leds/rpt_nb_sw/brightness")
    private val MIC_WB = File("/sys/class/leds/rpt_wb_sw/brightness")
    private val AMP = File("/sys/class/walktalk_speaker_control/walktalk_speaker_control_enable")
    private val AMP_AUTO = File("/sys/class/walktalk_speaker_enable_control/walktalk_speaker_enable_control_enable")
    private const val REPLY_MS = 400L
    private const val POLL_IDLE_MS = 5000L
    private const val POLL_RX_MS = 700L
    private const val POLL_TX_MS = 250L
    private const val GUARD_S = 3
    private const val MAX_LIMIT_S = 180
}
