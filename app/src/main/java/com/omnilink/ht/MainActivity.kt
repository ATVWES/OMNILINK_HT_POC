package com.omnilink.ht

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Vibrator
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import java.io.File

class MainActivity : AppCompatActivity(), RadioEngine.Listener, UhfEngine.Listener, Tracker.Listener, AprsMail.Listener {
    private lateinit var config: AppConfig
    private lateinit var pc: PcLink
    private var pcAprs: JSONObject? = null
    private var pcNative: JSONObject? = null
    private lateinit var bridge: HardwareButtonBridge
    private lateinit var audio: AudioManager
    private lateinit var configDialog: ConfigDialog
    private lateinit var geckoView: GeckoView
    private var session: GeckoSession? = null
    private var extension: WebExtension? = null
    private var port: WebExtension.Port? = null
    private var pttCodes: Set<String> = emptySet()
    private var pttLearning = false
    private var uhfWanted = false
    private lateinit var textBox: TextBox

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == false) toast("Microphone permission denied - PTT transmit will not work")
        if (result.containsKey(Manifest.permission.ACCESS_FINE_LOCATION)) Tracker.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AppConfig(this)
        pc = PcLink(this)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        RadioEngine.init(this)
        UhfEngine.init(this)
        Tracker.init(this)
        AprsMail.init(this)
        RadioEngine.setMicGainDb(config.micGainDb)
        RadioEngine.micSource = config.micSource
        pttCodes = config.pttCodes
        setContentView(R.layout.activity_main)
        geckoView = findViewById(R.id.geckoView)
        textBox = TextBox(this, { id, value -> post(msg("editResult").put("id", id).put("value", value)) }, { geckoView.requestFocus() })
        (geckoView.parent as ViewGroup).addView(textBox, 1, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))   // over the page, under the splash

        bridge = HardwareButtonBridge(this, config) { state, code, key ->
            // PTT is handled natively: a round trip through the page adds ~1 s on this CPU.
            if (!pttLearning && code in pttCodes) hardwarePtt(state == "down")
            else post(msg("button").put("state", state).put("code", code).put("key", key))
        }
        bridge.start()
        ScreenWake.start(this)
        configDialog = ConfigDialog(this, config, bridge, onApply = ::applyConfig, onExit = ::exitApp)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // The page closes an open dialog first; otherwise it answers backResult=false and we go to background.
                if (textBox.isOpen) textBox.close()
                else if (port == null) moveTaskToBack(true) else post(msg("back"))
            }
        })

        applyAudioRouting()
        requestStartupPermissions()
        updateKeepAlive()
        RadioEngine.listener = this
        UhfEngine.listener = this
        Tracker.listener = this
        AprsMail.listener = this
        seedTracker()
        Tracker.start()
        AprsMail.apply()
        showSplash()
    }

    private fun showSplash() {
        val image = findViewById<ImageView>(R.id.splashImage)
        val bitmap = runCatching {
            assets.open("splash.jpg").use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 4 })
            }
        }.getOrNull()
        if (bitmap == null) {
            image.visibility = View.GONE
            textBox.warmedUp()
            startUi()
            return
        }
        image.setImageBitmap(bitmap)
        image.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            private var scheduled = false

            override fun onDraw() {
                if (scheduled) return
                scheduled = true
                image.post {
                    if (image.viewTreeObserver.isAlive) image.viewTreeObserver.removeOnDrawListener(this)
                    image.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            image.visibility = View.GONE
                            image.setImageDrawable(null)
                            textBox.warmedUp()
                            startUi()
                        }
                    }, 3500L)
                }
            }
        })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // The press that woke the screen does nothing else, except PTT.
        if (ScreenWake.wokeWith(event) && HardwareButtonBridge.signalFor(event.keyCode).code !in pttCodes) return true
        if (textBox.isOpen) return textBox.key(event) || super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) post(msg("openSettings"))
            return true
        }
        if (bridge.onKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    // The PC setup app opens OmniLink after leaving a request.
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); takePc() }

    override fun onResume() { super.onResume(); takePc() }

    private fun takePc() {
        if (port == null) return   // taken once the page is up
        val m = pc.take() ?: return
        val id = m.optString("id")
        if (talking && m.optString("do") != "read") { pc.reply(id, "The radio is transmitting. Try again when it is done", null); return }
        pcAprs = m.optJSONObject("aprs")   // saved once the page has accepted the rest
        m.remove("aprs")
        pcNative = m.optJSONObject("native")
        m.remove("native")
        post(msg("pc").put("m", m))
    }

    override fun onPause() {
        bridge.releaseAll("pause")
        ptt(false)
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        if (uhfWanted) UhfEngine.start()
        wake.run()
    }

    /** With the screen on, keeps the page's menus in memory so that the first press after a rest is quick. */
    private val wake = object : Runnable {
        override fun run() {
            geckoView.removeCallbacks(this)
            if (!textBox.isOpen) post(msg("wake"))
            geckoView.postDelayed(this, WAKE_MS)
        }
    }

    override fun onStop() {
        geckoView.removeCallbacks(wake)
        bridge.releaseAll("stop")
        ptt(false)
        // Another app or the home screen is in front: give the UHF module back. With only the screen off, keep listening.
        if ((getSystemService(POWER_SERVICE) as PowerManager).isInteractive) UhfEngine.stop()
        super.onStop()
    }

    override fun onDestroy() {
        bridge.releaseAll("destroy")
        bridge.stop()
        ScreenWake.stop(this)
        configDialog.dismiss()
        if (RadioEngine.listener === this) RadioEngine.listener = null
        if (UhfEngine.listener === this) UhfEngine.listener = null
        if (Tracker.listener === this) Tracker.listener = null
        Tracker.stop()
        if (AprsMail.listener === this) AprsMail.listener = null
        AprsMail.stop()
        UhfEngine.stop()
        RadioEngine.disconnect()
        stopService(Intent(this, RadioKeepAliveService::class.java))
        restoreAudio()
        port = null
        geckoView.releaseSession()
        session?.close()
        session = null
        super.onDestroy()
    }

    private fun exitApp() {
        uhfWanted = false
        UhfEngine.stop()
        RadioEngine.disconnect()
        finish()
    }

    // ---------- GeckoView (bundled UI as a built-in extension page) ----------

    private fun startUi() {
        runtime(this).webExtensionController.ensureBuiltIn(EXT_URI, EXT_ID).accept({ ext ->
            if (ext == null) return@accept
            extension = ext
            ext.setMessageDelegate(messageDelegate, NATIVE_APP)
            openSession(ext)
        }, { e ->
            Log.e(TAG, "UI extension install failed", e)
            toast("UI engine failed: ${e?.message}")
        })
    }

    private fun openSession(ext: WebExtension) {
        port = null
        geckoView.releaseSession()
        session?.let { runCatching { it.close() } }
        val s = GeckoSession()
        s.webExtensionController.setMessageDelegate(ext, messageDelegate, NATIVE_APP)
        s.promptDelegate = Prompts()
        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) = recover("crash")
            override fun onKill(session: GeckoSession) = recover("killed")
        }
        s.open(runtime(this))
        geckoView.setSession(s)
        session = s
        s.loadUri(ext.metaData.baseUrl + "index.html")
        geckoView.requestFocus()
    }

    private fun recover(why: String) {
        Log.w(TAG, "Gecko content process $why - reloading UI")
        val ext = extension ?: return
        geckoView.post { if (!isFinishing) openSession(ext) }
    }

    private val portDelegate = object : WebExtension.PortDelegate {
        override fun onPortMessage(message: Any, p: WebExtension.Port) {
            (message as? JSONObject)?.let(::onPageMessage)
        }

        override fun onDisconnect(p: WebExtension.Port) {
            if (port === p) port = null
        }
    }

    private val messageDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(p: WebExtension.Port) {
            port = p
            p.setDelegate(portDelegate)
            p.postMessage(initMessage())
            takePc()
        }
    }

    private fun onPageMessage(m: JSONObject) {
        when (m.optString("t")) {
            "connect" -> RadioEngine.connect(m.optString("json"))?.let(::pageError)
            "disconnect" -> RadioEngine.disconnect()
            "ptt" -> ptt(m.optBoolean("on"))?.let(::pageError)
            "uhfOn" -> { uhfWanted = m.optBoolean("on"); if (uhfWanted) UhfEngine.start() else UhfEngine.stop() }
            "uhfChannel" -> m.optJSONObject("ch").let { if (it == null) UhfEngine.clearChannel() else UhfEngine.channel(it)?.let(::pageError) }
            "uhfConfig" -> { RadioEngine.relayGainDb = m.optInt("gain", RelayVolume.USUAL_DB); UhfEngine.config(m) }
            "uhfRelay" -> UhfEngine.relay(m.optBoolean("on"))
            "uhfSeedDone" -> getSharedPreferences(SEED_PREFS, MODE_PRIVATE).edit().remove("uhfZones").remove("dmrContacts").apply()
            "gpsPower" -> {
                // Without the one-time permission, open Android's own location page instead.
                if (!Tracker.setGps(m.optBoolean("on"))) runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                geckoView.postDelayed({ post(msg("trackConfig").put("c", Tracker.configJson())) }, 600)
            }
            "trackConfig" -> {
                if (m.optBoolean("on")) Tracker.setGps(true)
                Tracker.configure(m)?.let(::pageError)
                post(msg("trackConfig").put("c", Tracker.configJson()))
                if (m.optBoolean("on") && !Tracker.allowed()) permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            "beacon" -> (Tracker.beacon(false) ?: "Sending your position").let(::pageError)
            "trackState" -> Tracker.publishNow()
            "mail" -> AprsMail.ask(m)?.let(::pageError)
            "dtmf" -> RadioEngine.dtmf(m.optString("digits"))?.let(::pageError)
            "askKeyed" -> RadioEngine.askKeyed(m.optString("node"))
            "btAudio" -> {
                config.bluetoothAudio = m.optBoolean("on")
                applyAudioRouting()
            }
            "advanced" -> configDialog.show()
            "releaseAll" -> bridge.releaseAll("js")
            "backResult" -> if (!m.optBoolean("handled")) moveTaskToBack(true)
            "pttTap" -> { ptt(false); config.pttTap = m.optBoolean("on") }
            "micGain" -> {
                config.micGainDb = m.optInt("db")
                RadioEngine.setMicGainDb(config.micGainDb)
            }
            "micSource" -> {
                config.micSource = m.optString("src", "auto")
                RadioEngine.micSource = config.micSource
            }
            "edit" -> m.optJSONObject("field")?.let(::editField)
            "channelImportStatus" -> Log.i(TAG, "GMRSHUB channel import: ${m.optString("status")} count=${m.optInt("count")}")
            "allstarImportStatus" -> Log.i(TAG, "ALLSTAR channel import: ${m.optString("status")} count=${m.optInt("count")}")
            "pttCodes" -> {
                pttLearning = m.optBoolean("learning")
                // No PTT assignment in the page: keep the saved default (F1).
                val arr = m.optJSONArray("codes") ?: return
                val codes = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet()
                if (codes != pttCodes) {
                    pttCodes = codes
                    config.pttCodes = codes
                }
            }
            "pcDone" -> {
                val bad = m.optString("error").ifEmpty { pcAprs?.let(pc::setAprs).orEmpty() }.ifEmpty { pcNative?.let(pc::paste).orEmpty() }
                val track = pcAprs != null
                pcAprs = null
                pcNative = null
                pc.reply(m.optString("id"), bad, if (bad.isEmpty()) m.optJSONObject("data") else null)
                if (m.optBoolean("reload")) port = null   // the page starts over with the new settings
                else if (track) post(msg("trackConfig").put("c", Tracker.configJson()))   // it stays open: give it the new contacts and quick messages
            }
            "mergeDone" -> getSharedPreferences(SEED_PREFS, MODE_PRIVATE).edit().remove("accounts").apply()
        }
    }

    private fun editField(f: JSONObject) {
        val type = when {
            f.optBoolean("password") -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            f.optBoolean("decimal") -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            f.optBoolean("numeric") -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        bridge.releaseAll("typing")
        textBox.open(f.optString("id"), f.optString("label").ifBlank { "Enter text" }, f.optString("value"), f.optString("hint"), type, f.optInt("max"))
    }

    private fun pageError(text: String) = post(msg("error").put("msg", text))

    private fun hardwarePtt(down: Boolean) {
        if (!config.pttTap) { if (down) ptt(true)?.let(::pageError) else ptt(false); return }
        if (!down) return
        // Some buttons repeat while held: only a press after a short gap counts.
        val now = SystemClock.elapsedRealtime()
        val repeat = now - lastTap < TAP_GAP_MS
        lastTap = now
        if (repeat) return
        if (talking) { ptt(false); return }
        ptt(true)?.let(::pageError)
        if (talking) geckoView.postDelayed(tapLimit, TAP_LIMIT_MS)
    }

    private var lastTap = 0L
    private val tapLimit = Runnable { if (talking) { ptt(false); pageError("PTT stopped after 2 minutes") } }

    /** One PTT for the mode on screen. A release always reaches both sides. */
    private var talking = false
    private fun ptt(on: Boolean): String? {
        if (on) return (if (uhfWanted) UhfEngine.ptt(true) else RadioEngine.ptt(true)).also { talking = it == null }
        geckoView.removeCallbacks(tapLimit)
        UhfEngine.ptt(false)
        if (talking) Tracker.beacon(true)
        talking = false
        return if (uhfWanted) null else RadioEngine.ptt(false)
    }

    private fun msg(type: String) = JSONObject().put("t", type)

    private fun post(m: JSONObject) = runOnUiThread { port?.postMessage(m) }

    private fun initMessage(): JSONObject = msg("init")
        .put("state", RadioEngine.stateJson())
        .put("bt", config.bluetoothAudio)
        .put("version", BuildConfig.VERSION_NAME)
        .put("micGain", config.micGainDb)
        .put("pttTap", config.pttTap)
        .put("micSource", config.micSource)
        .put("uhf", UhfEngine.available()).put("dmr", UhfEngine.dmr)
        .put("track", Tracker.configJson()).put("mail", AprsMail.state())
        .also { m -> seedList("uhfZones")?.let { m.put("uhfZones", it) }; seedList("dmrContacts")?.let { m.put("dmrContacts", it) } }
        .also { m -> seedAccount()?.let { m.put("seed", it) } }
        .also { m -> mergeAccounts()?.let { m.put("merge", it) } }

    /** Accounts pushed once via the omnilink_seed prefs file; cleared after the page merges them. */
    private fun mergeAccounts(): JSONArray? {
        val raw = getSharedPreferences(SEED_PREFS, MODE_PRIVATE).getString("accounts", null) ?: return null
        return runCatching { JSONArray(raw) }.onFailure { Log.w(TAG, "Bad seed accounts", it) }.getOrNull()
    }

    /** Tracking server address and key pushed once via the omnilink_seed prefs file, so nobody types a long key on the radio. */
    private fun seedTracker() {
        val seed = getSharedPreferences(SEED_PREFS, MODE_PRIVATE)
        val raw = seed.getString("tracker", null) ?: return
        runCatching { Tracker.configure(JSONObject(raw)) }.onFailure { Log.w(TAG, "Bad tracker seed") }
        seed.edit().remove("tracker").apply()
    }

    /** UHF zones or DMR contacts pushed once via the omnilink_seed prefs file; the page adds the ones it does not have yet. */
    private fun seedList(key: String): JSONArray? {
        val raw = getSharedPreferences(SEED_PREFS, MODE_PRIVATE).getString(key, null) ?: return null
        return runCatching { JSONArray(raw) }.onFailure { Log.w(TAG, "Bad UHF seed", it) }.getOrNull()
    }

    /** Account entered in the earlier native build, handed to the page on first run only. */
    private fun seedAccount(): JSONObject? {
        val p = getSharedPreferences(NATIVE_PREFS, MODE_PRIVATE)
        val host = p.getString("host", "") ?: ""
        val intHost = p.getString("intHost", "") ?: ""
        if (host.isBlank() && intHost.isBlank()) return null
        val port = p.getInt("port", 4569)
        return JSONObject()
            .put("name", p.getString("accountName", "") ?: "")
            .put("host", host)
            .put("port", port)
            .put("intHost", intHost)
            .put("intPort", if (intHost.isBlank()) "" else p.getInt("intPort", port))
            .put("node", p.getString("node", "") ?: "")
            .put("username", p.getString("user", "") ?: "")
            .put("password", p.getString("pass", "") ?: "")
            .put("callerId", (p.getString("caller", "") ?: "").uppercase())
            .put("pttMode", if (p.getBoolean("dtmfPtt", false)) "dtmf" else "key")
            .put("rxGain", 0)
            .put("channels", JSONArray()
                .put(JSONObject().put("id", "27339").put("name", "East Coast Ref"))
                .put(JSONObject().put("id", "2439").put("name", "")))
    }

    // ---------- RadioEngine.Listener ----------

    override fun onRadioState(json: String) = post(msg("state").put("s", JSONObject(json)))

    override fun onRadioLevels(rx: Int, tx: Int) = post(msg("level").put("rx", rx).put("tx", tx))

    override fun onRadioError(text: String) = pageError(text)

    override fun onTracker(state: JSONObject) = post(msg("track").put("s", state))

    override fun onMail(state: JSONObject) = post(msg("mail").put("s", state))

    /** Lights the screen, buzzes and beeps twice. No beep while talking or in UHF mode, where it could go out on the air. */
    override fun onNewMail(call: String, text: String) {
        post(msg("mailNew").put("call", call).put("text", text))
        runOnUiThread {
            ScreenWake.wake(this, "APRS message")
            @Suppress("DEPRECATION") runCatching { (getSystemService(VIBRATOR_SERVICE) as Vibrator).vibrate(longArrayOf(0, 200, 150, 200), -1) }
            if (!talking && !uhfWanted) Thread({ repeat(2) { if (!talking) SpeakerAmp.beep(AudioManager.STREAM_MUSIC) } }, "aprs-beep").start()
        }
    }

    override fun onUhfState(json: String) = post(msg("uhf").put("s", JSONObject(json)))

    override fun onRadioText(text: String) = post(msg("text").put("text", text))

    // ---------- page dialogs (alert / confirm / <select>) ----------

    private inner class Prompts : PromptDelegate {
        override fun onAlertPrompt(session: GeckoSession, prompt: PromptDelegate.AlertPrompt): GeckoResult<PromptResponse> {
            val r = GeckoResult<PromptResponse>()
            AlertDialog.Builder(this@MainActivity)
                .setMessage(prompt.message)
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener { r.complete(prompt.dismiss()) }
                .show()
            return r
        }

        override fun onButtonPrompt(session: GeckoSession, prompt: PromptDelegate.ButtonPrompt): GeckoResult<PromptResponse> {
            val r = GeckoResult<PromptResponse>()
            var yes = false
            AlertDialog.Builder(this@MainActivity)
                .setMessage(prompt.message)
                .setPositiveButton(android.R.string.ok) { _, _ -> yes = true }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener {
                    r.complete(prompt.confirm(if (yes) PromptDelegate.ButtonPrompt.Type.POSITIVE else PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                }
                .show()
            return r
        }

        override fun onChoicePrompt(session: GeckoSession, prompt: PromptDelegate.ChoicePrompt): GeckoResult<PromptResponse> {
            val r = GeckoResult<PromptResponse>()
            val choices = prompt.choices.filter { !it.separator && !it.disabled && it.items == null }
            var picked: PromptDelegate.ChoicePrompt.Choice? = null
            AlertDialog.Builder(this@MainActivity)
                .setTitle(prompt.title)
                .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), choices.indexOfFirst { it.selected }) { d, which ->
                    picked = choices[which]
                    d.dismiss()
                }
                .setOnDismissListener { r.complete(picked?.let { prompt.confirm(it) } ?: prompt.dismiss()) }
                .show()
            return r
        }
    }

    // ---------- config / audio ----------

    private fun applyConfig() {
        bridge.restart()
        applyAudioRouting()
        updateKeepAlive()
    }

    private fun applyAudioRouting() {
        val comm = config.communicationMode || config.bluetoothAudio
        audio.mode = if (comm) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
        volumeControlStream = if (comm) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
        if (!(config.bluetoothAudio && routeBluetooth(true))) {
            if (config.bluetoothAudio) toast("No Bluetooth headset audio found - pair it in Android Bluetooth settings")
            routeBluetooth(false)
            setLoudspeaker(config.loudspeaker)
        }
        if (RadioEngine.communicationAudio != comm) {
            RadioEngine.communicationAudio = comm
            RadioEngine.restartPlayback()
        }
    }

    private fun routeBluetooth(on: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
            if (!on) {
                if (audio.communicationDevice?.type in btTypes) audio.clearCommunicationDevice()
                return true
            }
            val device = audio.availableCommunicationDevices.firstOrNull { it.type in btTypes } ?: return false
            return audio.setCommunicationDevice(device)
        }
        @Suppress("DEPRECATION")
        if (on) {
            if (!audio.isBluetoothScoAvailableOffCall) return false
            audio.startBluetoothSco()
            audio.isBluetoothScoOn = true
        } else if (audio.isBluetoothScoOn) {
            audio.stopBluetoothSco()
            audio.isBluetoothScoOn = false
        }
        return true
    }

    private fun setLoudspeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (on) {
                audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { audio.setCommunicationDevice(it) }
            } else {
                audio.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = on
        }
    }

    private fun restoreAudio() {
        routeBluetooth(false)
        setLoudspeaker(false)
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun requestStartupPermissions() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private fun updateKeepAlive() {
        val intent = Intent(this, RadioKeepAliveService::class.java)
        if (config.keepAlive) ContextCompat.startForegroundService(this, intent) else stopService(intent)
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    companion object {
        private const val TAP_GAP_MS = 400L
        private const val TAP_LIMIT_MS = 120_000L
        private const val WAKE_MS = 60_000L
        private const val TAG = "OmniLinkHT"
        private const val EXT_URI = "resource://android/assets/olht/"
        private const val EXT_ID = "olht@omnilink.ht"
        private const val NATIVE_APP = "olht"
        private const val NATIVE_PREFS = "omnilink_native"
        private const val SEED_PREFS = "omnilink_seed"

        /**
         * On radios with little memory Gecko draws inside the app instead of in a helper process. With the screen off Android shuts
         * that helper down to free memory (the app itself is kept by its foreground service), and the first press after waking then
         * waited over 4 seconds for a new one. Empty means Gecko's own defaults.
         */
        private fun geckoConfig(context: Context): String = runCatching {
            if (!(context.getSystemService(ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice) return ""
            val file = File(context.filesDir, "gecko.yaml")
            val text = "prefs:\n  layers.gpu-process.enabled: false\n"
            if (!file.exists() || file.readText() != text) file.writeText(text)
            file.path
        }.getOrDefault("")

        // Gecko allows exactly one runtime per process.
        private var geckoRuntime: GeckoRuntime? = null

        fun runtime(context: Context): GeckoRuntime = geckoRuntime ?: GeckoRuntime.create(
            context.applicationContext,
            GeckoRuntimeSettings.Builder()
                .consoleOutput(BuildConfig.DEBUG)
                .remoteDebuggingEnabled(BuildConfig.DEBUG)
                .configFilePath(geckoConfig(context))
                .build(),
        ).also { geckoRuntime = it }
    }
}
