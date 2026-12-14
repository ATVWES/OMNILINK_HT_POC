package com.omnilink.ht

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), RadioEngine.Listener {
    private lateinit var config: AppConfig
    private lateinit var bridge: HardwareButtonBridge
    private lateinit var audio: AudioManager
    private lateinit var configDialog: ConfigDialog
    private var webView: WebView? = null

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == false) toast("Microphone permission denied - PTT transmit will not work")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        config = AppConfig(this)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        RadioEngine.init(this)
        NodeDirectory.onUpdated = { js("window.HT&&HT.onDirectory&&HT.onDirectory()") }
        NodeDirectory.init(this)
        setContentView(R.layout.activity_main)

        val wv = createWebView()
        findViewById<FrameLayout>(R.id.webContainer).addView(
            wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        webView = wv
        bridge = HardwareButtonBridge(this, config) { webView }
        bridge.start()
        configDialog = ConfigDialog(this, config, bridge, onApply = ::applyConfig, onExit = ::exitApp)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv == null) {
                    moveTaskToBack(true)
                    return
                }
                // Let the page close an open dialog first; otherwise keep running in the background.
                wv.evaluateJavascript("!!(window.HT&&HT.back&&HT.back())") { handled ->
                    if (handled != "true") moveTaskToBack(true)
                }
            }
        })

        applyAudioRouting()
        requestStartupPermissions()
        updateKeepAlive()
        addHomeShortcut()
        RadioEngine.listener = this
        wv.loadUrl(AppConfig.UI_URL)
    }

    // AppCompat + Android 5.x WebView resource crash workaround: keep the base configuration.
    override fun applyOverrideConfiguration(overrideConfiguration: Configuration?) {
        if (overrideConfiguration != null && Build.VERSION.SDK_INT <= Build.VERSION_CODES.LOLLIPOP_MR1) {
            val uiMode = overrideConfiguration.uiMode
            overrideConfiguration.setTo(baseContext.resources.configuration)
            overrideConfiguration.uiMode = uiMode
        }
        super.applyOverrideConfiguration(overrideConfiguration)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) js("window.HT&&HT.openSettings()")
            return true
        }
        if (bridge.onKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        bridge.releaseAll("pause")
        RadioEngine.ptt(false)
        super.onPause()
    }

    override fun onStop() {
        bridge.releaseAll("stop")
        RadioEngine.ptt(false)
        super.onStop()
    }

    override fun onDestroy() {
        bridge.releaseAll("destroy")
        bridge.stop()
        configDialog.dismiss()
        if (RadioEngine.listener === this) RadioEngine.listener = null
        RadioEngine.disconnect()
        stopService(Intent(this, RadioKeepAliveService::class.java))
        restoreAudio()
        webView?.let {
            it.stopLoading()
            it.removeJavascriptInterface(JS_NAME)
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }

    private fun exitApp() {
        RadioEngine.disconnect()
        finish()
    }

    // ---------- WebView (bundled UI only) ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(this).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            userAgentString = "$userAgentString OmniLinkHT/${BuildConfig.VERSION_NAME}"
        }
        setBackgroundColor(Color.parseColor("#050505"))
        isFocusable = true
        isFocusableInTouchMode = true
        addJavascriptInterface(JsBridge(), JS_NAME)
        webViewClient = object : WebViewClient() {
            // The UI is fully bundled: never navigate anywhere else.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !request.url.toString().startsWith(ASSET_PREFIX)

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !url.startsWith(ASSET_PREFIX)
        }
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Log.d(TAG, "js ${message.messageLevel()}: ${message.message()} @${message.lineNumber()}")
                return true
            }
        }
    }

    private fun js(code: String) {
        runOnUiThread { webView?.evaluateJavascript(code, null) }
    }

    // ---------- RadioEngine.Listener ----------

    override fun onRadioState(json: String) = js("window.HT&&HT.onState($json)")

    override fun onRadioLevels(rx: Int, tx: Int) = js("window.HT&&HT.onLevel($rx,$tx)")

    override fun onRadioText(text: String) = js("window.HT&&HT.onText(${JSONObject.quote(text)})")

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
        if (config.bluetoothAudio && routeBluetooth(true)) {
            Log.i(TAG, "Audio routed to Bluetooth headset")
        } else {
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

    /** One-time home-screen icon on legacy launchers (API < 26 installs it silently, no prompt). */
    private fun addHomeShortcut() {
        if (config.shortcutCreated || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return
        val launch = Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        val info = ShortcutInfoCompat.Builder(this, "omnilink-home")
            .setShortLabel(getString(R.string.app_name))
            .setIcon(IconCompat.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(launch)
            .build()
        if (ShortcutManagerCompat.requestPinShortcut(this, info, null)) config.shortcutCreated = true
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    /** Runs [block] on the UI thread and waits for its result (JavascriptInterface calls arrive on a binder thread). */
    private fun <T> onMain(fallback: T, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result = fallback
        runOnUiThread {
            result = block()
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        return result
    }

    // ---------- window.AndroidHT ----------

    inner class JsBridge {
        /** Returns "" on success, else an error message. */
        @JavascriptInterface fun radioConnect(accountJson: String): String = onMain("Busy") { RadioEngine.connect(accountJson) ?: "" }

        @JavascriptInterface fun radioDisconnect() = runOnUiThread { RadioEngine.disconnect() }

        @JavascriptInterface fun radioPtt(on: Boolean): String = onMain("Busy") { RadioEngine.ptt(on) ?: "" }

        @JavascriptInterface fun radioDtmf(digits: String): String = onMain("Busy") { RadioEngine.dtmf(digits) ?: "" }

        @JavascriptInterface fun radioState(): String = RadioEngine.stateJson()

        /** AllStarLink directory text for a node, e.g. "W2ECR East Coast HUB1 Wilmington, NC, USA". */
        @JavascriptInterface fun describeNode(node: String): String = NodeDirectory.describe(node.trim())

        @JavascriptInterface fun isBtAudio(): Boolean = config.bluetoothAudio

        @JavascriptInterface fun setBtAudio(on: Boolean) = runOnUiThread {
            config.bluetoothAudio = on
            applyAudioRouting()
        }

        @JavascriptInterface fun openAdvanced() = runOnUiThread { configDialog.show() }

        @JavascriptInterface fun releaseAll() = runOnUiThread { bridge.releaseAll("js") }

        @JavascriptInterface fun getButtonLog(): String = JSONArray(bridge.logLines()).toString()

        @JavascriptInterface fun getVersion(): String = BuildConfig.VERSION_NAME
    }

    companion object {
        private const val TAG = "OmniLinkHT"
        private const val JS_NAME = "AndroidHT"
        private const val ASSET_PREFIX = "file:///android_asset/"
    }
}
