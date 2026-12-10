package com.omnilink.ht

import android.os.Build
import android.view.KeyEvent
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat

/** Native "Audio & Advanced" dialog: audio routing, keep-alive, raw button capture log, OEM PTT intents. */
class ConfigDialog(
    private val activity: AppCompatActivity,
    private val config: AppConfig,
    private val bridge: HardwareButtonBridge,
    private val onApply: () -> Unit,
    private val onExit: () -> Unit,
) {
    private var dialog: AlertDialog? = null

    val isShowing: Boolean get() = dialog?.isShowing == true

    fun dismiss() = dialog?.dismiss()

    fun show() {
        if (isShowing) return
        val view = activity.layoutInflater.inflate(R.layout.dialog_config, null)
        val loudspeaker = view.findViewById<CheckBox>(R.id.optLoudspeaker)
        val commMode = view.findViewById<CheckBox>(R.id.optCommMode)
        val keepAlive = view.findViewById<CheckBox>(R.id.optKeepAlive)
        val dpad = view.findViewById<CheckBox>(R.id.optDpad)
        val liveLog = view.findViewById<TextView>(R.id.liveLog)
        val customActions = view.findViewById<EditText>(R.id.customActions)

        val webViewVersion = WebViewCompat.getCurrentWebViewPackage(activity)?.versionName ?: "?"
        view.findViewById<TextView>(R.id.infoLine).text =
            "App ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · WebView $webViewVersion"

        loudspeaker.isChecked = config.loudspeaker
        commMode.isChecked = config.communicationMode
        keepAlive.isChecked = config.keepAlive
        dpad.isChecked = config.captureDpad
        customActions.setText(config.customActions.joinToString("\n"))
        view.findViewById<TextView>(R.id.builtInActions).text =
            "Built-in:\n" + HardwareButtonBridge.BUILT_IN_ACTIONS.joinToString("\n")

        fun paintLog() {
            val lines = bridge.logLines()
            liveLog.text = if (lines.isEmpty()) activity.getString(R.string.live_empty) else lines.asReversed().joinToString("\n")
        }
        paintLog()
        view.findViewById<Button>(R.id.clearLog).setOnClickListener { bridge.clearLog(); paintLog() }

        val dlg = AlertDialog.Builder(activity)
            .setTitle(R.string.config_title)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                config.loudspeaker = loudspeaker.isChecked
                config.communicationMode = commMode.isChecked
                config.keepAlive = keepAlive.isChecked
                config.captureDpad = dpad.isChecked
                config.customActions = AppConfig.parseActions(customActions.text.toString())
                onApply()
            }
            .setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.exit_app) { _, _ -> onExit() }
            .create()

        // Hardware keys go to the dialog window while it is open; log them here instead of the page.
        dlg.setOnKeyListener { _, _, event -> event.keyCode != KeyEvent.KEYCODE_BACK && bridge.onKeyEvent(event) }
        dlg.setOnShowListener {
            bridge.paused = true
            bridge.monitor = { paintLog() }
        }
        dlg.setOnDismissListener {
            bridge.monitor = null
            bridge.paused = false
            dialog = null
        }
        dialog = dlg
        dlg.show()
    }
}
