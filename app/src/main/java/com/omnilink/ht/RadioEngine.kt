package com.omnilink.ht

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/** Owns the HamVoIP link: IAX2 call, RX playback, PTT mic capture, levels, and auto-reconnect. */
object RadioEngine : IaxClient.Listener {

    interface Listener {
        fun onRadioState(json: String)
        fun onRadioLevels(rx: Int, tx: Int)
        fun onRadioText(text: String)
        fun onRadioError(text: String)
    }

    var listener: Listener? = null

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val client = IaxClient(this)

    /** One address to reach the node; an account may have an external and an internal (LAN) route. */
    private class Route(val label: String, val account: IaxClient.Account)

    private var routes: List<Route> = emptyList()
    private var routeIdx = 0
    private val account: IaxClient.Account? get() = routes.getOrNull(routeIdx)?.account
    private var dtmfPtt = false
    /** Per-account receive volume trim (account setting -2..+2, RX_STEP_DB each). */
    @Volatile private var rxGain = 1f
    @Volatile private var rxGainDb = 0.0
    @Volatile private var micGain = 1f

    /** auto | mic | voice_rec | camcorder | default */
    @Volatile var micSource = "auto"

    /** Global transmit mic boost in dB (applied with clipping). */
    fun setMicGainDb(db: Int) {
        micGain = Math.pow(10.0, db.coerceIn(0, 24) / 20.0).toFloat()
    }
    /** Repeat Mode: boost in dB for what UHF hears on its way to the network. */
    @Volatile var relayGainDb = RelayVolume.USUAL_DB
        set(v) { field = v.coerceIn(0, RelayVolume.MAX_DB) }
    private var wanted = false
    private var retry = 0
    private var state = IaxClient.State.IDLE
    private var detail = ""
    private var remoteKeyed = false

    @Volatile private var transmitting = false
    val isTransmitting get() = transmitting
    /** This transmission carries UHF receive audio instead of the microphone (Repeat Mode). */
    @Volatile private var relayTx = false
    @Volatile private var releaseRequested = false
    private var txThread: Thread? = null
    private val dtmfQueue = LinkedBlockingQueue<String>()
    private var dtmfThread: Thread? = null

    private var track: AudioTrack? = null
    private var playThread: Thread? = null
    @Volatile private var playing = false
    private val rxQueue = LinkedBlockingQueue<ShortArray>(50)
    @Volatile private var rxLevel = 0
    @Volatile private var txLevel = 0
    @Volatile private var lastRxAt = 0L
    private var lastSentRx = -1
    private var lastSentTx = -1

    var communicationAudio = true

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        Thread({ SpeakerAmp.preload(app) }, "chirp-load").start()
    }

    // ---------- control (main thread) ----------

    fun connect(json: String): String? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return "Bad account data"
        val extHost = o.optString("host").trim()
        val extPort = o.optInt("port", 4569)
        val intHost = o.optString("intHost").trim()
        val intPort = o.optInt("intPort", extPort)
        val node = o.optString("node").trim()
        val user = o.optString("username").trim()
        if (extHost.isEmpty() && intHost.isEmpty()) return "Enter the node's IP address or hostname"
        if (extHost.isNotEmpty() && !HOST_RE.matches(extHost)) return "Enter a valid external IP address or hostname"
        if (intHost.isNotEmpty() && !HOST_RE.matches(intHost)) return "Enter a valid internal IP address or hostname"
        if (extPort !in 1..65535 || intPort !in 1..65535) return "Port must be 1-65535"
        if (!NODE_RE.matches(node)) return "Enter the node number"
        if (user.isEmpty()) return "Enter the IAX username"
        val pass = o.optString("password")
        val callerId = o.optString("callerId").trim()
        // External first; the internal (LAN) address is the fallback when the external one doesn't answer.
        val list = ArrayList<Route>(2)
        if (extHost.isNotEmpty()) list.add(Route("External", IaxClient.Account(extHost, extPort, node, user, pass, callerId)))
        if (intHost.isNotEmpty() && !(intHost.equals(extHost, true) && intPort == extPort)) {
            list.add(Route("Internal", IaxClient.Account(intHost, intPort, node, user, pass, callerId)))
        }
        routes = list
        routeIdx = 0
        dtmfPtt = o.optString("pttMode") == "dtmf"
        rxGainDb = o.optInt("rxGain", 0).coerceIn(-2, 2) * RX_STEP_DB
        rxGain = Math.pow(10.0, rxGainDb / 20.0).toFloat()
        wanted = true
        retry = 0
        main.removeCallbacks(reconnect)
        startPlayback()
        client.connect(routes[0].account)
        startLevels()
        return null
    }

    fun disconnect() {
        wanted = false
        main.removeCallbacks(reconnect)
        ptt(false)
        client.disconnect()
        stopPlayback()
        remoteKeyed = false
        publish(IaxClient.State.IDLE, "Disconnected")
    }

    /** Returns an error message, or null when TX started/stopped. */
    fun ptt(on: Boolean): String? = talk(on, false)

    /** Repeat Mode: sends what the UHF side is receiving to the node. */
    fun relayPtt(on: Boolean) {
        if (on) { if (!transmitting) talk(true, true) } else if (relayTx) talk(false, true)
    }

    private fun talk(on: Boolean, relay: Boolean): String? {
        if (!on) {
            if (transmitting) releaseRequested = true
            transmitting = false
            return null
        }
        if (transmitting) return null
        if (txThread?.isAlive == true) return "PTT finishing; try again"
        if (client.state != IaxClient.State.CONNECTED) return "Not connected"
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "Microphone permission is off"
        }
        releaseRequested = false
        relayTx = relay
        transmitting = true
        rxQueue.clear()
        txThread = Thread({ txLoop() }, "ptt-tx").apply { priority = Thread.MAX_PRIORITY; start() }
        publishState()
        return null
    }

    fun dtmf(digits: String): String? {
        if (client.state != IaxClient.State.CONNECTED) return "Not connected"
        if (!DTMF_RE.matches(digits)) return "DTMF: 0-9 * # A-D"
        dtmfQueue.offer(digits)
        if (dtmfThread?.isAlive != true) dtmfThread = Thread({ dtmfLoop() }, "dtmf").apply { isDaemon = true; start() }
        return null
    }

    fun askKeyed(node: String) = client.askKeyed(node, account?.callerId.orEmpty())

    fun stateJson(): String = JSONObject()
        .put("state", state.name.lowercase())
        .put("detail", detail)
        .put("tx", transmitting)
        .put("remoteKeyed", remoteKeyed)
        .put("node", account?.node ?: "")
        .put("route", if (routes.size > 1) routes[routeIdx].label.lowercase() else "")
        .toString()

    // ---------- IaxClient.Listener (network thread) ----------

    override fun onState(state: IaxClient.State, detail: String) {
        main.post {
            // IaxClient goes IDLE briefly while switching to a retry/fallback route; keep showing progress instead.
            if (state == IaxClient.State.IDLE && wanted) return@post
            if (state == IaxClient.State.CONNECTED) retry = 0
            if (state == IaxClient.State.FAILED) {
                transmitting = false
                remoteKeyed = false
                if (wanted) {
                    val wasConnected = this.state == IaxClient.State.CONNECTED
                    if (!wasConnected && routeIdx + 1 < routes.size) {
                        val failed = routes[routeIdx].label
                        routeIdx++
                        publish(IaxClient.State.CONNECTING, "$failed failed – trying ${routes[routeIdx].label.lowercase()}…")
                        client.connect(routes[routeIdx].account)
                        return@post
                    }
                    routeIdx = 0
                    val delay = min(30_000L, 2_000L shl min(retry++, 4))
                    main.postDelayed(reconnect, delay)
                    publish(state, "$detail – retry in ${delay / 1000}s")
                    return@post
                }
            }
            val d = if (state == IaxClient.State.CONNECTING && routes.size > 1) "${routes[routeIdx].label}: $detail" else detail
            publish(state, d)
        }
    }

    override fun onVoice(ulaw: ByteArray) {
        val pcm = G711.decode(ulaw)
        val g = rxGain
        if (g != 1f) for (i in pcm.indices) pcm[i] = (pcm[i] * g).toInt().coerceIn(-32768, 32767).toShort()
        rxLevel = max(rxLevel, levelOf(pcm))
        lastRxAt = System.currentTimeMillis()
        if (transmitting) return
        if (!rxQueue.offer(pcm)) {
            rxQueue.poll()
            rxQueue.offer(pcm)
        }
    }

    override fun onText(text: String) {
        main.post { listener?.onRadioText(text) }
    }

    override fun onRemoteKey(keyed: Boolean) {
        main.post {
            remoteKeyed = keyed
            publishState()
        }
    }

    // ---------- internals ----------

    private val reconnect = Runnable {
        val a = account
        if (wanted && a != null) client.connect(a)
    }

    private fun publish(s: IaxClient.State, d: String) {
        state = s
        detail = d
        publishState()
    }

    private fun publishState() {
        val json = stateJson()
        main.post { listener?.onRadioState(json) }
    }

    private fun txLoop() {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        var frames = 0
        var rawPeak = 0
        var rawSum = 0.0   // Repeat Mode only
        var rawTop = 0
        var srcName = ""
        var keyed = false
        var chirp: SpeakerAmp.Chirp? = null
        val pressedAt = SystemClock.elapsedRealtime()
        val relay = relayTx   // the UHF side has already set the audio switches
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            if (!relay) MicRoute.toAndroid()
            // Key the node and chirp first; the mic is opened while the chirp plays and starts recording after it.
            client.startTalkspurt()
            keyed = true
            if (dtmfPtt) sendDigits("*99") else client.sendRadioKey(true)
            if (transmitting && !relay) chirp = SpeakerAmp.startChirp(app, communicationAudio)
            val chirpMs = SystemClock.elapsedRealtime() - pressedAt
            Thread.sleep(MIC_SWITCH_SETTLE_MS)
            val sources = when (if (relay) UhfEngine.relaySource else micSource) {
                "mic" -> listOf("MIC" to MediaRecorder.AudioSource.MIC)
                "voice_rec" -> listOf("VOICE_RECOGNITION" to MediaRecorder.AudioSource.VOICE_RECOGNITION, "MIC" to MediaRecorder.AudioSource.MIC)
                "camcorder" -> listOf("CAMCORDER" to MediaRecorder.AudioSource.CAMCORDER, "MIC" to MediaRecorder.AudioSource.MIC)
                "default" -> listOf("DEFAULT" to MediaRecorder.AudioSource.DEFAULT)
                else -> listOf("VOICE_COMMUNICATION" to MediaRecorder.AudioSource.VOICE_COMMUNICATION, "MIC" to MediaRecorder.AudioSource.MIC)
            }
            for ((name, src) in sources) {
                rec = openRecorder(src, minBuf)
                if (rec != null) { srcName = name; break }
            }
            if (rec == null) throw IllegalStateException("Microphone unavailable")
            chirp?.let { c -> chirp = null; SpeakerAmp.awaitChirp(c) { transmitting } }
            if (!transmitting) return
            rec.startRecording()
            Log.i(TAG, "PTT timing: chirp started +${chirpMs}ms, mic live +${SystemClock.elapsedRealtime() - pressedAt}ms")
            Log.i(TAG, "TX mic source=$srcName state=${rec.recordingState} routed=${rec.routedDevice?.let { "${it.productName}/type${it.type}" }}")
            val frame = ShortArray(FRAME)
            val volume = RelayVolume()
            while (transmitting) {
                var off = 0
                while (off < FRAME && transmitting) {
                    val n = rec.read(frame, off, FRAME - off)
                    if (n <= 0) break
                    off += n
                }
                if (off < FRAME) continue
                frames++
                rawPeak = max(rawPeak, levelOf(frame))
                if (relay) for (s in frame) { rawSum += s.toDouble() * s; rawTop = max(rawTop, kotlin.math.abs(s.toInt())) }
                val g = micGain
                if (relay) volume.apply(frame, relayGainDb + UhfEngine.relayBoostDb)
                else if (g != 1f) for (i in frame.indices) frame[i] = (frame[i] * g).toInt().coerceIn(-32768, 32767).toShort()
                txLevel = max(txLevel, levelOf(frame))
                client.sendVoice(G711.encode(frame))
            }
        } catch (e: Exception) {
            Log.w(TAG, "TX failed: ${e.message}")
            main.post { listener?.onRadioText("TX error: ${e.message}") }
        } finally {
            transmitting = false
            chirp?.let { c -> SpeakerAmp.awaitChirp(c) { false } }
            if (relay && frames > 0) Log.i(TAG, "Relay heard ${"%.1f".format(10 * log10(rawSum / frames / FRAME / (32768.0 * 32768.0) + 1e-12))}dB, top $rawTop")
            Log.i(TAG, "TX done source=$srcName frames=$frames rawPeakLevel=$rawPeak/100 gain=${if (relay) "${relayGainDb}+${UhfEngine.relayBoostDb}dB relay" else "%.1fx".format(micGain)}")
            runCatching { rec?.stop() }
            rec?.release()
            if (!relay) MicRoute.restore()
            if (keyed) runCatching { if (dtmfPtt) sendDigits("#") else client.sendRadioKey(false) }
            if (!relay && keyed && releaseRequested && wanted && client.state == IaxClient.State.CONNECTED) {
                SpeakerAmp.beep(if (communicationAudio) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC)
            }
            publishState()
        }
    }

    @Suppress("MissingPermission")
    private fun openRecorder(source: Int, minBuf: Int): AudioRecord? {
        val r = AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, FRAME * 2 * 8))
        if (r.state == AudioRecord.STATE_INITIALIZED) return r
        r.release()
        return null
    }

    private fun dtmfLoop() {
        try {
            while (true) {
                val digits = dtmfQueue.take()
                sendDigits(digits)
                Thread.sleep(COMMAND_GAP_MS)
            }
        } catch (e: InterruptedException) {
            Log.w(TAG, "DTMF interrupted")
        }
    }

    private fun sendDigits(digits: String) {
        for (c in digits) {
            client.sendDtmfDigit(c)
            Thread.sleep(DIGIT_GAP_MS)
        }
    }

    private fun startPlayback() {
        if (playing) return
        val attrs = AudioAttributes.Builder()
            .setUsage(if (communicationAudio) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val fmt = AudioFormat.Builder()
            .setSampleRate(RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack(attrs, fmt, max(minBuf, FRAME * 2 * 10), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            return
        }
        t.play()
        track = t
        playing = true
        rxQueue.clear()
        playThread = Thread({ playLoop(t) }, "rx-play").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    private fun playLoop(t: AudioTrack) {
        var idleSince = 0L
        var rxActive = false
        var ampCheckAt = 0L
        val gate = RelayGate()
        try {
            while (playing) {
                val pcm = rxQueue.poll(100, TimeUnit.MILLISECONDS)
                if (UhfEngine.active) {
                    // Repeat Mode: only real sound keys UHF, and only that is passed on.
                    rxActive = false
                    val was = gate.open
                    val now = SystemClock.elapsedRealtime()
                    val open = if (pcm == null) gate.idle(now) else gate.frame(pcm, rxGainDb, now)
                    if (open != was) {
                        Log.i(TAG, if (open) "Relay: network talking" else if (pcm == null) "Relay: network quiet, no packets" else "Relay: network quiet, silent packets")
                        UhfEngine.networkAudio(open)
                        // The transmitter needs a moment to come up and listeners' squelch to open; the sound waits in the queue.
                        if (open) Thread.sleep(RELAY_LEAD_MS)
                    }
                    if (open && pcm != null) t.write(pcm, 0, pcm.size)
                    continue
                }
                if (gate.open) { gate.reset(); UhfEngine.networkAudio(false) }
                if (pcm == null) {
                    if (idleSince == 0L) idleSince = System.currentTimeMillis()
                    if (rxActive && System.currentTimeMillis() - idleSince > RX_HANG_MS) {
                        rxActive = false
                        rxAudio(false)
                    }
                    continue
                }
                if (!rxActive) {
                    rxActive = true
                    rxAudio(true)
                    ampCheckAt = System.currentTimeMillis() + AMP_CHECK_MS
                } else if (!transmitting && System.currentTimeMillis() >= ampCheckAt) {
                    // The launcher mutes the amp on every PTT release, also in the middle of a long RX burst.
                    ampCheckAt = System.currentTimeMillis() + AMP_CHECK_MS
                    SpeakerAmp.keepOn(app)
                }
                if (idleSince != 0L && System.currentTimeMillis() - idleSince > 200) {
                    Thread.sleep(PREBUFFER_MS) // small jitter cushion at the start of each RX burst
                }
                idleSince = 0L
                t.write(pcm, 0, pcm.size)
            }
        } catch (e: Exception) {
            Log.w(TAG, "RX playback stopped: ${e.message}")
        }
        if (gate.open) UhfEngine.networkAudio(false)
        if (rxActive) rxAudio(false)
        runCatching { t.stop() }
        t.release()
    }

    /** In UHF mode the UHF side owns the speaker; otherwise tell the factory launcher. */
    private fun rxAudio(on: Boolean) {
        if (UhfEngine.active) return
        if (on) SpeakerAmp.rxStart(app) else SpeakerAmp.rxStop(app)
    }

    private fun stopPlayback() {
        playing = false
        playThread?.join(500)
        playThread = null
        track = null
    }

    /** Restart RX output after the audio routing (speaker / Bluetooth / mode) changed. */
    fun restartPlayback() {
        if (!playing) return
        stopPlayback()
        startPlayback()
    }

    private fun startLevels() {
        main.removeCallbacks(levels)
        main.post(levels)
    }

    private val levels: Runnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val rx = if (now - lastRxAt > 300) 0 else rxLevel
            val tx = if (transmitting) txLevel else 0
            rxLevel = (rxLevel * 0.6).toInt()
            txLevel = (txLevel * 0.6).toInt()
            if (rx != lastSentRx || tx != lastSentTx) {
                lastSentRx = rx
                lastSentTx = tx
                listener?.onRadioLevels(rx, tx)
            }
            if (wanted) main.postDelayed(this, 80) else listener?.onRadioLevels(0, 0)
        }
    }

    private fun levelOf(pcm: ShortArray): Int {
        var sum = 0.0
        for (s in pcm) sum += (s / 32768.0) * (s / 32768.0)
        val db = 10 * log10(sum / pcm.size + 1e-12)
        return if (db < -45) 0 else min(100, ((db + 45) / 45 * 100).toInt())
    }

    private const val TAG = "OmniLinkHT"
    private const val RATE = 8000
    private const val FRAME = 160
    private const val PREBUFFER_MS = 60L
    private const val MIC_SWITCH_SETTLE_MS = 40L
    private const val RX_HANG_MS = 800L
    private const val RELAY_LEAD_MS = 500L   // the queue holds 1000 ms
    private const val AMP_CHECK_MS = 500L
    private const val RX_STEP_DB = 5.0
    private const val DIGIT_GAP_MS = 120L
    private const val COMMAND_GAP_MS = 600L
    private val HOST_RE = Regex("^[A-Za-z0-9.:\\-\\[\\]]{1,253}$")
    private val NODE_RE = Regex("^[A-Za-z0-9*#_+-]{1,32}$")
    private val DTMF_RE = Regex("^[0-9*#A-Da-d]{1,32}$")
}
