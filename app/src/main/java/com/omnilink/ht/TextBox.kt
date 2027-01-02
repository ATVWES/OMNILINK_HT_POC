package com.omnilink.ht

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.R as Compat
import androidx.appcompat.widget.AppCompatEditText

/**
 * The box for typing into a page field. It looks like the dialog it replaces, but it is built once and kept in the activity's
 * own window: making a new dialog window for every field took 1 to 4 seconds on these radios.
 */
class TextBox(activity: Context, private val done: (id: String, value: String) -> Unit, private val closed: () -> Unit) :
    FrameLayout(ContextThemeWrapper(activity, R.style.Theme_OmniLinkHT_Dialog)) {
    private val title = TextView(context)
    private val input = AppCompatEditText(context)
    private val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private val cancel = button(android.R.string.cancel) { close() }
    private val ok = button(android.R.string.ok) { accept() }
    private var id = ""
    private var openedAt = 0L

    var isOpen = false
        private set

    init {
        setBackgroundColor(0x99000000.toInt())
        isClickable = true   // touches must not reach the page behind
        setOnClickListener { close() }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply { setColor(0xFF424242.toInt()); cornerRadius = 2 * resources.displayMetrics.density }
        }
        title.apply {
            setTextColor(context.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(dp(24), dp(18), dp(24), 0)
            maxLines = 2
        }
        input.setSingleLine()
        input.setOnEditorActionListener { _, action, _ -> (action == EditorInfo.IME_ACTION_DONE).also { if (it) accept() } }
        val buttons = LinearLayout(context).apply {
            gravity = Gravity.END
            setPadding(dp(12), dp(4), dp(12), dp(4))
            addView(cancel)
            addView(ok)
        }
        box.addView(title, match())
        box.addView(input, match())
        box.addView(buttons, match())
        addView(box, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
            .apply { setMargins(dp(20), dp(20), dp(20), 0) })
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
    private fun match() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun button(text: Int, press: () -> Unit) = Button(context, null, Compat.attr.buttonBarButtonStyle).apply {
        setText(text)
        setOnClickListener { press() }
    }

    fun open(id: String, label: String, value: String, hint: String, type: Int, max: Int) {
        this.id = id
        openedAt = android.os.SystemClock.uptimeMillis()
        title.text = label
        input.inputType = type
        input.hint = hint
        input.filters = if (max > 0) arrayOf(InputFilter.LengthFilter(max)) else arrayOf()
        input.setText(value)
        input.imeOptions = EditorInfo.IME_ACTION_DONE
        input.setSelection(input.length())
        isOpen = true
        visibility = View.VISIBLE
        input.requestFocus()
        post { if (isOpen) keyboard.showSoftInput(input, 0) }   // the box is drawn first; the keyboard follows
    }

    private fun accept() {
        val value = input.text.toString()
        close()
        done(id, value)
    }

    fun close() {
        if (!isOpen) return
        keyboard.hideSoftInputFromWindow(windowToken, 0)
        isOpen = false
        visibility = View.INVISIBLE
        input.setText("")   // may have been a password
        closed()
    }

    /** Drawn once behind the splash picture, so the first field opens as fast as the next ones. Invisible, not gone: the layout is kept. */
    fun warmedUp() { if (!isOpen) visibility = View.INVISIBLE }

    /** All keys belong to the box while it is open; the one that opened it is over. */
    fun key(event: KeyEvent): Boolean = event.downTime <= openedAt && event.keyCode != KeyEvent.KEYCODE_BACK

    // Up and Down step through text, OK, Cancel and never leave the box: most of these radios have no other keys.
    override fun focusSearch(focused: View?, direction: Int): View? {
        val order = listOf(input, ok, cancel)
        val at = order.indexOf(focused)
        return when {
            at < 0 -> input
            direction == View.FOCUS_DOWN || direction == View.FOCUS_FORWARD -> order[minOf(at + 1, 2)]
            direction == View.FOCUS_UP || direction == View.FOCUS_BACKWARD -> order[maxOf(at - 1, 0)]
            focused === input -> input
            else -> if (direction == View.FOCUS_LEFT) cancel else ok
        }
    }
}
