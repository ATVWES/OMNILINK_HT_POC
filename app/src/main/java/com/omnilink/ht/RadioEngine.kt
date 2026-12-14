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
    private var wanted = false
    private var retry = 0
    private var state = IaxClient.State.IDLE
    private var detail = ""
    private var remoteKeyed = false

    @Volatile private var transmitting = false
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
        if (!::app.isInitialized) app = context.applicationContext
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
        rxGain = Math.pow(10.0, o.optInt("rxGain", 0).coerceIn(-2, 2) * RX_STEP_DB / 20.0).toFloat()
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
    fun ptt(on: Boolean): String? {
        if (!on) {
            transmitting = false
            return null
        }
        if (transmitting) return null
        if (client.state != IaxClient.State.CONNECTED) return "Not connected"
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "Microphone permission is off"
        }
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
        try {
            rec = openRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION, minBuf)
                ?: openRecorder(MediaRecorder.AudioSource.MIC, minBuf)
                ?: throw IllegalStateException("Microphone unavailable")
            rec.startRecording()
            client.startTalkspurt()
            if (dtmfPtt) sendDigits("*99") else client.sendRadioKey(true)
            val frame = ShortArray(FRAME)
            while (transmitting) {
                var off = 0
                while (off < FRAME && transmitting) {
                    val n = rec.read(frame, off, FRAME - off)
                    if (n <= 0) break
                    off += n
                }
                if (off < FRAME) continue
                txLevel = max(txLevel, levelOf(frame))
                client.sendVoice(G711.encode(frame))
            }
        } catch (e: Exception) {
            Log.w(TAG, "TX failed: ${e.message}")
            main.post { listener?.onRadioText("TX error: ${e.message}") }
        } finally {
            transmitting = false
            runCatching { rec?.stop() }
            rec?.release()
            runCatching { if (dtmfPtt) sendDigits("#") else client.sendRadioKey(false) }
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
                val digits = dtmfQueue.poll(5, TimeUnit.SECONDS) ?: return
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
        try {
            while (playing) {
                val pcm = rxQueue.poll(100, TimeUnit.MILLISECONDS)
                if (pcm == null) {
                    if (idleSince == 0L) idleSince = System.currentTimeMillis()
                    continue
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
        runCatching { t.stop() }
        t.release()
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
    private const val RX_STEP_DB = 5.0
    private const val DIGIT_GAP_MS = 120L
    private const val COMMAND_GAP_MS = 2500L
    private val HOST_RE = Regex("^[A-Za-z0-9.:\\-\\[\\]]{1,253}$")
    private val NODE_RE = Regex("^[A-Za-z0-9*#_+-]{1,32}$")
    private val DTMF_RE = Regex("^[0-9*#A-Da-d]{1,32}$")
}
