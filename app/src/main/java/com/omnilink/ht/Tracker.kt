package com.omnilink.ht

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends the radio's GPS position to the owner's own tracking server, the APRS network or both, while OmniLink is running. Off until switched on.
 * Points wait in a file while there is no signal, and the server ignores any it already has.
 */
object Tracker : LocationListener {
    interface Listener { fun onTracker(state: JSONObject) }

    private const val TAG = "OmniLinkHT"
    private const val BATCH = 100
    private const val MAX_WAITING = 3000
    private const val MAX_ERROR_M = 200f
    private const val STILL_MS = 180_000L
    private const val PTT_GAP_MS = 5_000L
    private const val CORNER_LOOK_MS = 5_000L
    private const val PARKED_LOOK_MS = 120_000L
    private const val RETRY_MIN_MS = 30_000L
    private const val RETRY_MAX_MS = 600_000L
    private val URL_RE = Regex("^https://[A-Za-z0-9.-]+(:\\d{1,5})?(/[A-Za-z0-9._~/-]*)?$")
    private val PASS_RE = Regex("^\\d{1,5}$")
    private val FLAGS = mapOf("on" to false, "smart" to true, "pttBeacon" to true, "srv" to true, "mice" to true, "msgs" to false)
    private val NUMBERS = mapOf("every" to (180 to 15..900), "high" to (60 to 20..90), "fast" to (90 to 30..300),
        "low" to (5 to 2..15), "slow" to (20 to 5..60), "turn" to (28 to 10..60), "isport" to (14580 to 1..65535))
    private val TEXTS = mapOf("call" to ("" to Aprs.CALL), "aprs" to ("off" to Regex("^(off|direct)$")), "ishost" to ("noam.aprs2.net" to Regex("^[A-Za-z0-9.-]{1,120}$")), "symbol" to ("/>" to Regex("^/[!-{}]$")), "comment" to ("" to Regex("^[ -{}]{0,36}$")),
        "status" to ("Off Duty" to Regex("^(${Aprs.STATUS.keys.joinToString("|")})$")))
    /** Quick messages until the owner changes them in the PC setup app. */
    private val QUICK = listOf("QSL", "Yes", "No", "On my way", "Running late", "At home", "Call me on AllStar", "Where are you?", "73")
    private val KEY_RE = Regex("^[A-Za-z0-9_-]{20,100}$")

    @Volatile var listener: Listener? = null
    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("omnilink_track", Context.MODE_PRIVATE) }
    private val waiting by lazy { File(app.filesDir, "track_points.jsonl") }
    private val h by lazy { Handler(HandlerThread("track").apply { start() }.looper) }

    // Everything below is touched on the "track" thread only.
    private var running = false
    private var moving = true
    private val points = ArrayDeque<JSONObject>()
    private var kept: Location? = null
    private var latest: Location? = null
    private var sendNext = false
    private var pttSentAt = -PTT_GAP_MS
    private var movedAt = 0L
    private var used = 0
    private var seen = 0
    private var satellites: GnssStatus.Callback? = null
    private var lastFix = 0L
    private var lastSent = 0L
    private var problem = ""
    private var retryMs = RETRY_MIN_MS
    private val sendAgain = Runnable { send() }
    private var aprsSent = 0L
    private var aprsProblem = ""
    private var aprsTries = 0
    private val aprsAgain = Runnable { sendAprs() }

    fun init(context: Context) { app = context.applicationContext }

    fun allowed() = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun gpsOn() = runCatching { gps().isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)

    /** The radio's main GPS setting, the same one as in Android's own settings. False when this radio has not allowed it. */
    @Suppress("DEPRECATION")
    fun setGps(on: Boolean): Boolean = gpsOn() == on || runCatching {
        Settings.Secure.putInt(app.contentResolver, Settings.Secure.LOCATION_MODE,
            if (on) Settings.Secure.LOCATION_MODE_HIGH_ACCURACY else Settings.Secure.LOCATION_MODE_OFF)
    }.onFailure { Log.w(TAG, "GPS switch: ${it.message}") }.getOrDefault(false)

    /** What the settings pages show. The key itself never goes back to the page. */
    fun configJson(): JSONObject = JSONObject().apply {
        put("gps", gpsOn()); put("url", prefs.getString("url", "")); put("hasKey", !prefs.getString("key", "").isNullOrEmpty())
        put("hasPass", !prefs.getString("pass", "").isNullOrEmpty())
        FLAGS.forEach { (k, d) -> put(k, prefs.getBoolean(k, d)) }
        NUMBERS.forEach { (k, n) -> put(k, prefs.getInt(k, n.first)) }
        TEXTS.forEach { (k, t) -> put(k, prefs.getString(k, t.first)) }
        put("quick", prefs.getString("quick", null)?.let { q -> runCatching { JSONArray(q) }.getOrNull() } ?: JSONArray(QUICK))
        put("contacts", runCatching { JSONArray(prefs.getString("contacts", "[]")) }.getOrDefault(JSONArray()))
    }

    /** Saves the given settings; returns an error for the user, or null. */
    fun configure(m: JSONObject): String? {
        val url = if (m.has("url")) m.optString("url").trim().trimEnd('/') else null
        if (!url.isNullOrEmpty() && !URL_RE.matches(url)) return "The server address must start with https://"
        val key = m.optString("key").trim()
        if (key.isNotEmpty() && !KEY_RE.matches(key)) return "That does not look like a radio key"
        val pass = m.optString("pass").trim()
        if (pass.isNotEmpty() && !PASS_RE.matches(pass)) return "The APRS passcode is a number of up to 5 digits"
        val call = if (m.has("call")) m.optString("call").trim().uppercase() else prefs.getString("call", "").orEmpty()
        if (call.isNotEmpty() && !Aprs.CALL.matches(call)) return "Use your ham call and SSID, like W1AW-9. GMRS calls can't go on APRS"
        if (call.isEmpty() && m.optString("aprs", "off") != "off") return "Enter your ham call sign first"
        for ((k, t) in TEXTS) if (k != "call" && m.has(k) && !t.second.matches(m.optString(k))) return "That setting can't be used"
        if (m.optBoolean("msgs")) {
            if (call.isEmpty()) return "Enter your ham call sign on the APRS page first"
            if (pass.isEmpty() && prefs.getString("pass", "").isNullOrEmpty()) return "Add your APRS passcode on the APRS page first"
        }
        val contacts = m.optJSONArray("contacts")?.let { contacts(it) ?: return "That contact can't be used" }
        val quick = m.optJSONArray("quick")?.let { q -> (0 until q.length()).map { q.optString(it).trim() } }
        if (quick != null && (quick.size > 20 || !quick.all { AprsChat.TEXT.matches(it) })) return "That quick message can't be used"
        prefs.edit().apply {
            if (quick != null) putString("quick", JSONArray(quick.distinct()).toString())
            if (contacts != null) putString("contacts", contacts.toString())
            if (url != null) putString("url", url)
            if (key.isNotEmpty()) putString("key", key)
            if (pass.isNotEmpty()) putString("pass", pass)
            FLAGS.keys.forEach { if (m.has(it)) putBoolean(it, m.optBoolean(it)) }
            NUMBERS.forEach { (k, n) -> if (m.has(k)) putInt(k, m.optInt(k, n.first).coerceIn(n.second)) }
            TEXTS.keys.forEach { if (m.has(it)) putString(it, if (it == "call") call else m.optString(it)) }
            if (call.isEmpty()) putString("aprs", "off")
        }.apply()
        if (m.keys().asSequence().all { it == "t" || it == "contacts" || it == "quick" }) return null
        h.post { retryMs = RETRY_MIN_MS; problem = ""; aprsProblem = ""; stopGps(); startIfOn() }
        AprsMail.apply()
        return null
    }

    /** APRS contacts as they are kept: a call sign or phone number each, a name or none, sorted. Null when one can't be used. */
    private fun contacts(from: JSONArray): JSONArray? {
        val all = (0 until from.length()).map { i ->
            val c = from.optJSONObject(i) ?: return null
            val call = AprsChat.address(c.optString("call")) ?: return null
            call to c.optString("name").filter { it >= ' ' }.trim().take(16)
        }
        return JSONArray(all.distinctBy { it.first }.sortedBy { it.second.ifEmpty { it.first }.lowercase() }.take(50).map { JSONObject().put("call", it.first).put("name", it.second) })
    }

    /** What APRS messages need to log in, or null when they are off. They work with position sending off too. */
    fun mailLogin(): AprsLink.Login? {
        val c = configJson(); val pass = prefs.getString("pass", "").orEmpty()
        if (!c.optBoolean("msgs") || c.optString("call").isEmpty() || pass.isEmpty()) return null
        return AprsLink.Login(c.optString("ishost"), c.optInt("isport"), c.optString("call"), pass)
    }

    private fun flag(k: String) = prefs.getBoolean(k, FLAGS.getValue(k))
    private fun num(k: String) = prefs.getInt(k, NUMBERS.getValue(k).first)
    private fun plan() = Beacon.Plan(flag("smart"), num("every"), num("high"), num("fast"), num("low"), num("slow") * 60, num("turn"))

    /** Sends the latest position at once: the Beacon now button, or letting go of PTT when that is switched on. */
    fun beacon(fromPtt: Boolean): String? {
        if (!prefs.getBoolean("on", false)) return if (fromPtt) null else "Turn on Send my location first"
        if (fromPtt && !flag("pttBeacon")) return null
        h.post {
            val now = SystemClock.elapsedRealtime()
            // aprs.fi throws away positions less than 5 seconds apart, so quick key-ups share one.
            if (fromPtt && now - pttSentAt < PTT_GAP_MS) return@post
            val l = latest
            if (l == null || System.currentTimeMillis() - lastFix > 180_000L) {
                // Nothing recent: send the next reading, and ask for one soon even when parked.
                sendNext = true; movedAt = now
                if (running && !moving) { moving = true; runCatching { gps().removeUpdates(this); request() } }
                return@post
            }
            pttSentAt = now
            mark(l); send(); publish()
        }
        return null
    }

    fun start() { h.post(::startIfOn) }
    fun stop() { h.post { stopGps(); h.removeCallbacks(sendAgain); h.removeCallbacks(aprsAgain) } }

    @SuppressLint("MissingPermission")
    private fun startIfOn() {
        if (running || !prefs.getBoolean("on", false)) { publish(); return }
        if (!allowed()) { problem = "Location not allowed"; publish(); return }
        if (points.isEmpty()) load()
        runCatching { request() }.onSuccess { running = true; watchSatellites() }.onFailure { problem = "No GPS on this radio"; Log.w(TAG, "GPS: ${it.message}") }
        publish()
        send()
    }

    private fun stopGps() {
        if (running) runCatching { gps().removeUpdates(this) }
        satellites?.let { cb -> runCatching { gps().unregisterGnssStatusCallback(cb) } }
        satellites = null; used = 0; seen = 0
        running = false; kept = null; latest = null; moving = true; movedAt = SystemClock.elapsedRealtime()
        publish()
    }

    private fun gps() = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    /** Satellites in use and in view, for the settings page: the way to tell a slow first fix from a dead antenna. */
    @SuppressLint("MissingPermission")
    private fun watchSatellites() {
        if (Build.VERSION.SDK_INT < 24 || satellites != null) return
        val cb = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(st: GnssStatus) {
                val was = used * 100 + seen
                seen = (0 until st.satelliteCount).count { st.getCn0DbHz(it) > 0f }
                used = (0 until st.satelliteCount).count { st.usedInFix(it) }
                if (used * 100 + seen != was) publish()
            }
        }
        if (runCatching { gps().registerGnssStatusCallback(cb, h) }.getOrDefault(false)) satellites = cb
    }

    /** Every few seconds while moving so corners are caught; parked, a look every two minutes notices the radio leaving. */
    @SuppressLint("MissingPermission")
    private fun request() {
        val every = if (!moving) PARKED_LOOK_MS else if (flag("smart")) CORNER_LOOK_MS else num("every") * 1000L
        gps().requestLocationUpdates(LocationManager.GPS_PROVIDER, every, 0f, this, h.looper)
    }

    override fun onLocationChanged(l: Location) {
        if (!running) return
        lastFix = System.currentTimeMillis()
        if (l.hasAccuracy() && l.accuracy > MAX_ERROR_M) { publish(); return }
        latest = l
        val k = kept
        val mph = if (l.hasSpeed()) l.speed * 2.23694 else 0.0
        // Standing still, GPS wanders by about its own error; that is not movement.
        val moved = if (k == null) 0.0 else (l.distanceTo(k) - maxOf(l.accuracy, k.accuracy)).coerceAtLeast(0f).toDouble()
        val fix = Beacon.Fix(l.time / 1000, moved, mph, if (l.hasBearing() && mph > 2) l.bearing.toDouble() else null)
        val now = SystemClock.elapsedRealtime()
        if (mph >= num("low") || moved > Beacon.MOVED_M) movedAt = now
        val wasMoving = moving
        moving = now - movedAt < STILL_MS
        if (moving != wasMoving) runCatching { gps().removeUpdates(this); request() }
        val heading = k?.takeIf { it.hasBearing() && it.speed > 0.9f }?.bearing?.toDouble()
        if (k == null || sendNext || Beacon.due(plan(), k.time / 1000, heading, fix)) { mark(l); send() }
        publish()
    }

    private fun mark(l: Location) {
        kept = l; sendNext = false
        if (flag("srv")) keep(l)
        aprsTries = 0
        sendAprs()
    }

    /** Straight to the APRS network. Only the current position: an old one would show there as if it were now. */
    private fun sendAprs() {
        h.removeCallbacks(aprsAgain)
        val l = kept ?: return
        val c = configJson()
        if (!flag("on") || c.optString("aprs") != "direct") return
        val pass = prefs.getString("pass", "").orEmpty()
        if (pass.isEmpty()) { aprsProblem = "Add your APRS passcode"; return }
        val at = Aprs.Point(l.latitude, l.longitude, if (l.hasSpeed()) l.speed.toDouble() else null, if (l.hasBearing()) l.bearing.toDouble() else null, battery())
        val line = Aprs.packet(c.optString("call"), at, c.optString("symbol"), c.optString("comment").trim(), c.optBoolean("mice"), c.optString("status"))
        // With messages on, a login of its own would push the message connection out.
        val error = if (AprsMail.offer(line)) null else Aprs.send(c.optString("ishost"), c.optInt("isport"), c.optString("call"), pass, BuildConfig.VERSION_NAME.substringBefore('-'), listOf(line))
        aprsProblem = error.orEmpty()
        if (error == null) aprsSent = System.currentTimeMillis()
        else if (aprsTries++ < 3 && "passcode" !in error) h.postDelayed(aprsAgain, RETRY_MIN_MS)
        publish()
    }

    private fun keep(l: Location) {
        // Some older GPS chips report a date years off; the radio's own clock is right to the second or so.
        val now = System.currentTimeMillis()
        val p = JSONObject().put("t", (if (Math.abs(l.time - now) > 86_400_000L) now else l.time) / 1000).put("lat", l.latitude).put("lon", l.longitude)
        if (l.hasAccuracy()) p.put("acc", Math.round(l.accuracy))
        if (l.hasSpeed()) p.put("spd", Math.round(l.speed * 10) / 10.0)
        if (l.hasBearing()) p.put("hdg", Math.round(l.bearing))
        battery()?.let { p.put("bat", it) }
        points.addLast(p)
        if (points.size > MAX_WAITING) { while (points.size > MAX_WAITING) points.removeFirst(); store() }
        else runCatching { waiting.appendText("$p\n") }
    }

    private fun battery(): Int? {
        val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level >= 0 && scale > 0) level * 100 / scale else null
    }

    private fun load() {
        runCatching { if (waiting.exists()) waiting.forEachLine { s -> runCatching { points.addLast(JSONObject(s)) } } }
        while (points.size > MAX_WAITING) points.removeFirst()
    }

    private fun store() { runCatching { waiting.writeText(points.joinToString("") { "$it\n" }) } }

    private fun send() {
        h.removeCallbacks(sendAgain)
        if (points.isEmpty() || !flag("on") || !flag("srv")) { if (!flag("srv")) problem = ""; return }
        val url = prefs.getString("url", "").orEmpty()
        val key = prefs.getString("key", "").orEmpty()
        if (url.isEmpty() || key.isEmpty()) { problem = "Add the server and key"; publish(); return }
        val batch = points.take(BATCH)
        val code = runCatching { post("$url/points", key, JSONObject().put("points", JSONArray(batch))) }
            .onFailure { Log.w(TAG, "Send: ${it.javaClass.simpleName}") }.getOrDefault(0)
        if (code == 200) {
            repeat(batch.size) { points.removeFirst() }
            store()
            lastSent = System.currentTimeMillis(); problem = ""; retryMs = RETRY_MIN_MS
            if (points.isNotEmpty()) h.postDelayed(sendAgain, 500)
        } else {
            problem = when (code) { 0 -> "Waiting for signal"; 401 -> "Key not accepted"; else -> "Server error $code" }
            h.postDelayed(sendAgain, retryMs)
            retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX_MS)
        }
        publish()
    }

    private fun post(url: String, key: String, body: JSONObject): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 15_000
            c.instanceFollowRedirects = false   // the key goes to the saved address only
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer $key")
            val bytes = body.toString().toByteArray()
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            return c.responseCode
        } finally { c.disconnect() }
    }

    fun publishNow() { h.post(::publish) }

    private fun publish() {
        listener?.onTracker(JSONObject().put("running", running).put("fix", lastFix).put("sent", lastSent)
            .put("waiting", points.size).put("problem", problem).put("gps", gpsOn()).put("used", used).put("seen", seen)
            .put("aprsSent", aprsSent).put("aprsProblem", aprsProblem))
    }

    @Deprecated("Needed by Android versions before 10") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    override fun onProviderEnabled(p: String) { h.post { problem = ""; publish() } }
    override fun onProviderDisabled(p: String) { h.post { problem = ""; lastFix = 0; publish() } }
}
