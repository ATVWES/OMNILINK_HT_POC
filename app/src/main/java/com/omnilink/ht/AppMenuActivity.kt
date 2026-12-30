package com.omnilink.ht

import android.app.Activity
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Minimal D-pad app menu for radios whose stock home screen has no launcher (e.g. the Zello ZL60).
 * Exposed as the disabled-by-default HOME alias .HomeMenu; enable it per device with pm.
 */
class AppMenuActivity : Activity() {
    private lateinit var list: ListView
    private var apps: List<ResolveInfo> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
        val title = TextView(this).apply {
            text = "APPS"
            setTextColor(Color.parseColor("#FFB347"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
        }
        list = ListView(this).apply {
            setBackgroundColor(Color.BLACK)
            divider = null
            itemsCanFocus = false
            selector = resources.getDrawable(android.R.drawable.list_selector_background, theme)
            onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ -> open(pos) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(title)
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packageManager.queryIntentActivities(main, 0)
            .filter { it.activityInfo.name != AppMenuActivity::class.java.name }
            .distinctBy { it.activityInfo.packageName + "/" + it.activityInfo.name }
        apps = found.sortedWith(compareBy({ rank(it.activityInfo.packageName) }, { it.loadLabel(packageManager).toString().lowercase() }))
        val labels = apps.mapIndexed { i, r -> (if (i < 9) "${i + 1}  " else "   ") + r.loadLabel(packageManager) }
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.parseColor("#E6EDF3"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    minHeight = dp(28f)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8f), 0, dp(8f), 0)
                }
        }
        list.requestFocus()
        if (list.selectedItemPosition < 0 && apps.isNotEmpty()) list.setSelection(0)
    }

    private fun rank(pkg: String) = when (pkg) {
        packageName -> 0
        "com.loudtalks" -> 1
        "com.android.settings" -> 2
        else -> 3
    }

    private fun open(pos: Int) {
        val r = apps.getOrNull(pos) ?: return
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(r.activityInfo.packageName, r.activityInfo.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { startActivity(i) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val n = list.count
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> if (n > 0 && list.selectedItemPosition >= n - 1) { list.setSelection(0); return true }
            KeyEvent.KEYCODE_DPAD_UP -> if (n > 0 && list.selectedItemPosition <= 0) { list.setSelection(n - 1); return true }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_CALL -> {
                open(list.selectedItemPosition.coerceAtLeast(0)); return true
            }
            in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> { open(keyCode - KeyEvent.KEYCODE_1); return true }
            KeyEvent.KEYCODE_BACK -> return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
