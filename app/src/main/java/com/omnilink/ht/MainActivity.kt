package com.omnilink.ht

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.json.JSONObject

/** The light version for the KSUN ZL60 (160x128, keypad, 400 MB): AllStar, PTT and APRS with plain Android screens. */
class MainActivity : Activity(), RadioEngine.Listener, Tracker.Listener {
    private class Item(val label: String, val hold: (() -> Unit)? = null, val go: () -> Unit)
    private class Page(val title: String, val items: () -> List<Item>)

    private lateinit var config: AppConfig
    private lateinit var accounts: Accounts
    private lateinit var bridge: HardwareButtonBridge
    private lateinit var audio: AudioManager
    private lateinit var face: FaceView
    private val main = Handler(Looper.getMainLooper())
    private val pages = ArrayList<Page>()
    private var list: ListView? = null
    private var editing = false

    private var state = JSONObject()
    private var chan = 0
    private var links: List<String> = emptyList()
    private var pendingLink = ""
    private var digits = ""
    private var note = ""
    private var noteUntil = 0L
    private var track = JSONObject()
    private var talking = false
    private var lastTap = 0L
    private var testing = false

    private val connected get() = state.optString("state") == "connected"
    private val busy get() = state.optString("state") in setOf("connecting", "connected") || accounts.auto

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AppConfig(this)
        accounts = Accounts(this)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        RadioEngine.init(this)
        Tracker.init(this)
        RadioEngine.setMicGainDb(config.micGainDb)
        RadioEngine.micSource = config.micSource
        face = FaceView(this).apply { defaultFocusHighlightEnabled = false; setOnClickListener { select() }; setOnLongClickListener { menu(); true } }
        bridge = HardwareButtonBridge(this, config) { s, code, _ -> button(s == "down", code) }
        bridge.start()
        audio.mode = if (config.communicationMode) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
        volumeControlStream = if (config.communicationMode) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = config.loudspeaker
        RadioEngine.communicationAudio = config.communicationMode
        RadioEngine.listener = this
        Tracker.listener = this
        if (config.keepAlive) startForegroundService(Intent(this, RadioKeepAliveService::class.java))
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        state = JSONObject(RadioEngine.stateJson())
        pointAtLinked()
        setContentView(face)
        if (aprsOn()) Tracker.start()
        if (accounts.auto && Rules.missing(accounts.current) == null) connect() else accounts.auto = false
        paint()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent) }

    override fun onResume() {
        super.onResume()
        accounts.takeInbox()?.let { say(it); if (busy) { hangUp() }; pointAtLinked(); home() }
    }

    override fun onPause() { bridge.releaseAll("pause"); ptt(false); super.onPause() }

    override fun onDestroy() {
        bridge.releaseAll("destroy"); bridge.stop()
        main.removeCallbacksAndMessages(null)
        if (RadioEngine.listener === this) RadioEngine.listener = null
        if (Tracker.listener === this) Tracker.listener = null
        if (aprsOn()) Tracker.stop()
        RadioEngine.disconnect()
        stopService(Intent(this, RadioKeepAliveService::class.java))
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = false
        audio.mode = AudioManager.MODE_NORMAL
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        if (Manifest.permission.ACCESS_FINE_LOCATION in names) Tracker.start()
    }

    // ---------- buttons ----------

    private fun button(down: Boolean, code: String) {
        if (testing) { if (down) say("Button: $code"); return }
        if (code in config.pttCodes) { hardwarePtt(down); return }
        if (!down) return
        when (code) {
            "HT_CALL" -> if (pages.isEmpty()) toggleConnect()
        }
    }

    /** Moves the highlighted line in a list, around the ends too. */
    private fun move(dir: Int) {
        val l = list
        if (l != null && l.count > 0) l.setSelection((l.selectedItemPosition.coerceAtLeast(0) + dir + l.count) % l.count)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val does = if (testing) null else Zl60Keys.does(code, pages.isEmpty())
        if (does == Zl60Keys.Does.MENU) {
            if (e.action == KeyEvent.ACTION_UP) { if (pages.isEmpty()) menu() else home() }
            return true
        }
        if (does != null && !editing) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) when (does) {
                Zl60Keys.Does.NEXT_CHANNEL -> step(1)
                Zl60Keys.Does.PREVIOUS_CHANNEL -> step(-1)
                Zl60Keys.Does.LINE_UP -> move(-1)
                Zl60Keys.Does.LINE_DOWN -> move(1)
                else -> Unit
            }
            return true
        }
        if (bridge.onKeyEvent(e)) return true
        if (testing && code != KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) say("Button: " + KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_"))
            return true
        }
        if (editing) return super.dispatchKeyEvent(e)
        if (pages.isEmpty() && mainKey(e)) return true
        val l = list
        if (l != null && pages.isNotEmpty() && e.action == KeyEvent.ACTION_DOWN && l.count > 0) {
            val i = code - KeyEvent.KEYCODE_1   // number keys open that line, as in the app menu
            if (i in 0..8 && i < l.count && e.repeatCount == 0) { openLine(i); return true }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun mainKey(e: KeyEvent): Boolean {
        val code = e.keyCode
        val first = e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (e.isLongPress) { held = true; menu() }
                else if (first) held = false
                else if (e.action == KeyEvent.ACTION_UP && !held) select()
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> if (first) digit(code - KeyEvent.KEYCODE_0)
            else -> return false
        }
        return true
    }
    private var held = false

    @Deprecated("Needed by Android versions before 13")
    override fun onBackPressed() {
        when {
            testing -> { testing = false; back() }
            pages.isNotEmpty() -> back()
            else -> moveTaskToBack(true)
        }
    }

    private fun hardwarePtt(down: Boolean) {
        if (!config.pttTap) { ptt(down); return }
        if (!down) return
        val now = SystemClock.elapsedRealtime()
        val repeat = now - lastTap < 400L
        lastTap = now
        if (!repeat) ptt(!talking)
    }

    private val talkLimit = Runnable { if (talking) { ptt(false); say("PTT stopped after 2 minutes") } }

    private fun ptt(on: Boolean) {
        if (on == talking) return
        main.removeCallbacks(talkLimit)
        if (on) {
            val error = RadioEngine.ptt(true)
            if (error != null) { say(error); return }
            talking = true
            if (config.pttTap) main.postDelayed(talkLimit, 120_000L)
        } else {
            talking = false
            RadioEngine.ptt(false)
            if (aprsOn()) Tracker.beacon(true)
        }
        paint()
    }

    // ---------- connection and channels ----------

    private fun connect() {
        Rules.missing(accounts.current)?.let { say(it); return }
        val error = RadioEngine.connect(accounts.current.toString())
        if (error != null) { say(error); return }
        accounts.auto = true
        paint()
    }

    private fun hangUp() { pendingLink = ""; accounts.auto = false; RadioEngine.disconnect(); paint() }

    private fun toggleConnect() { if (busy) hangUp() else connect() }

    private fun pointAtLinked() {
        links = listOf(accounts.linked).filter(Rules::isNode)
        val c = accounts.channels()
        chan = (0 until c.length()).firstOrNull { c.getJSONObject(it).optString("id") in links } ?: 0
        links = emptyList()
    }

    /** The shown channel links once the buttons rest, like a radio's channel knob. */
    private val tune = Runnable { if (connected) currentChannel()?.let { if (it.optString("id") !in links) link(it.optString("id")) } }

    private fun currentChannel(): JSONObject? = accounts.channels().optJSONObject(chan)

    private fun step(dir: Int) {
        val n = accounts.channels().length()
        if (n == 0 || talking) return
        chan = (chan + dir + n) % n
        main.removeCallbacks(tune)
        main.postDelayed(tune, 800L)
        paint()
    }

    private val dial = Runnable {
        val i = (digits.toIntOrNull() ?: 0) - 1
        digits = ""
        if (i in 0 until accounts.channels().length()) { chan = i; link(currentChannel()!!.optString("id")) } else say("No such channel")
        paint()
    }

    private fun digit(d: Int) {
        digits = (digits + d).takeLast(3)
        main.removeCallbacks(dial)
        main.postDelayed(dial, 1200L)
        paint()
    }

    /** The green button: connect first, then link the shown channel, or unlink it when it is already linked. */
    private fun select() {
        main.removeCallbacks(tune)
        val id = currentChannel()?.optString("id")
        when {
            !busy -> connect()
            id == null -> say("Add a channel first")
            connected && id in links -> { RadioEngine.dtmf(Rules.unlink(id))?.let(::say) ?: run { links = emptyList(); accounts.linked = "" }; paint() }
            else -> link(id)
        }
    }

    private fun link(id: String) {
        if (!Rules.isNode(id)) { say("Node numbers are 3 to 7 digits"); return }
        if (!connected) { pendingLink = id; if (!busy) connect(); paint(); return }
        for (code in Rules.link(id, links + accounts.linked)) RadioEngine.dtmf(code)?.let { say(it); return }
        pendingLink = ""
        links = listOf(id)
        accounts.linked = id
        paint()
    }

    // ---------- main screen ----------

    private fun aprsOn() = getSharedPreferences("omnilink_track", MODE_PRIVATE).getBoolean("on", false)

    private fun say(text: String) {
        note = text
        noteUntil = SystemClock.elapsedRealtime() + 4000L
        titleView?.text = text
        main.removeCallbacks(clearNote)
        main.postDelayed(clearNote, 4100L)
        paint()
    }
    private val clearNote = Runnable { titleView?.text = pages.lastOrNull()?.title.orEmpty(); paint() }

    private fun paint() {
        val s = state.optString("state")
        val rx = state.optBoolean("remoteKeyed")
        face.tx = talking
        face.status = when {
            talking -> "TALKING"
            connected && rx -> "RECEIVING"
            connected -> "CONNECTED"
            busy -> if (s == "failed") "RETRYING" else "CONNECTING"
            else -> "OFFLINE"
        }
        face.statusColor = when { talking -> Color.WHITE; connected -> FaceView.GREEN; busy -> FaceView.AMBER; else -> FaceView.GREY }
        face.account = accounts.current?.let(::label) ?: "No account"
        val c = currentChannel()
        val id = c?.optString("id").orEmpty()
        face.channel = if (digits.isNotEmpty()) "CH $digits" else c?.optString("name")?.ifBlank { "Node $id" } ?: "No channels"
        face.sub = when {
            c == null -> "Menu to add one"
            id in links -> "$id  LINKED"
            pendingLink == id -> "$id  linking..."
            else -> "CH ${chan + 1}  node $id"
        }
        face.foot = when {
            SystemClock.elapsedRealtime() < noteUntil -> note
            busy && !connected -> state.optString("detail")
            !busy -> "Green connect   Menu settings"
            else -> "Green link   Menu settings"
        }
        val on = aprsOn()
        face.aprs = if (on) "APRS" else ""
        face.aprsColor = when {
            track.optString("aprsProblem").isNotEmpty() -> FaceView.RED
            track.optLong("aprsSent") > 0 -> FaceView.GREEN
            else -> FaceView.AMBER
        }
        face.invalidate()
    }

    private fun label(a: JSONObject) = a.optString("name").ifBlank { "Node " + a.optString("node") }

    // ---------- lists and text entry ----------

    private var titleView: TextView? = null
    private fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics).toInt()

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(FaceView.AMBER); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(px(6f), px(2f), px(6f), px(2f)); maxLines = 2
        titleView = this
    }

    private fun frame(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(FaceView.BG)
        views.forEach { addView(it) }
    }

    private fun open(p: Page) { pages.add(p); show(0) }

    private fun back() { pages.removeAt(pages.size - 1); if (pages.isEmpty()) home() else show(at[pages.size] ?: 0) }

    private fun home() {
        pages.clear(); at.clear(); list = null; titleView = null; editing = false; testing = false
        setContentView(face); paint()
    }

    private val at = HashMap<Int, Int>()

    private fun refresh() { if (pages.isNotEmpty() && !editing) show(list?.selectedItemPosition ?: 0) }

    private fun openLine(i: Int) { at[pages.size] = i; shown[i].go() }

    /** New wording for the open list without rebuilding it, so a button press in progress is not lost. */
    private fun relabel() {
        val l = list ?: return
        shown = pages.last().items()
        @Suppress("UNCHECKED_CAST")
        (l.adapter as ArrayAdapter<String>).apply { setNotifyOnChange(false); clear(); addAll(shown.map { it.label }); notifyDataSetChanged() }
    }
    private var shown: List<Item> = emptyList()

    private fun show(select: Int) {
        editing = false
        val p = pages.last()
        val items = p.items()
        shown = items
        val l = ListView(this).apply {
            divider = null
            selector = ColorDrawable(Color.rgb(140, 84, 10))
            isFocusableInTouchMode = true
            adapter = object : ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_list_item_1, items.map { it.label }.toMutableList()) {
                override fun getView(i: Int, v: View?, g: ViewGroup) = (super.getView(i, v, g) as TextView).apply {
                    setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    minHeight = px(26f); minimumHeight = px(26f); gravity = Gravity.CENTER_VERTICAL; setPadding(px(8f), px(2f), px(8f), px(2f))
                }
            }
            setOnItemClickListener { _, _, i, _ -> openLine(i) }
            setOnItemLongClickListener { _, _, i, _ -> at[pages.size] = i; val hold = shown[i].hold; hold?.invoke(); hold != null }
        }
        list = l
        setContentView(frame(title(p.title)).apply { addView(l, LinearLayout.LayoutParams(-1, 0, 1f)) })
        l.requestFocusFromTouch()   // so the first press opens a line instead of only lighting it up
        if (items.isNotEmpty()) l.setSelection(select.coerceIn(0, items.size - 1))
    }

    private fun edit(what: String, value: String, max: Int, number: Boolean = false, secret: Boolean = false, done: (String) -> String?) {
        editing = true
        val box = EditText(this).apply {
            setText(value); setTextColor(Color.WHITE); setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            inputType = when {
                secret && number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_NUMBER
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            filters = arrayOf(InputFilter.LengthFilter(max))
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSelection(text.length)
        }
        fun finish() {
            val error = done(box.text.toString().trim())
            if (error != null) { say(error); return }
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
            show(at[pages.size] ?: 0)
        }
        box.setOnEditorActionListener { _, _, e -> if (e == null || e.action == KeyEvent.ACTION_DOWN) finish(); true }
        box.setOnKeyListener { _, k, e ->
            if (k == KeyEvent.KEYCODE_DPAD_CENTER) { if (e.action == KeyEvent.ACTION_UP) finish(); true }
            else if (k == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP) show(at[pages.size] ?: 0); true }
            else false
        }
        list = null
        setContentView(frame(title(what), box))
        box.requestFocus()
    }

    private fun pick(what: String, options: List<Pair<String, () -> Unit>>) =
        open(Page(what) { options.map { (label, set) -> Item(label) { set(); back() } } })

    // ---------- menus ----------

    private fun menu() = open(Page("OmniLink ${BuildConfig.VERSION_NAME}") {
        listOf(
            Item("Channels") { channelsPage() },
            Item(if (busy) "Disconnect" else "Connect") { toggleConnect(); home() },
            Item("Account: " + (accounts.current?.let(::label) ?: "none")) { accountsPage() },
            Item("APRS: " + if (aprsOn()) "on" else "off") { aprsPage() },
            Item("WiFi") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
            Item("Sound") { soundPage() },
            Item("PTT: " + if (config.pttTap) "tap to talk" else "hold to talk") { config.pttTap = !config.pttTap; refresh() },
            Item("Button test") { testing = true; open(Page("Press a button") { emptyList() }) },
            Item("Android settings") { startActivity(Intent(Settings.ACTION_SETTINGS)) },
        )
    })

    private fun channelsPage() = open(Page("Channels (hold to edit)") {
        val c = accounts.channels()
        (0 until c.length()).map { i ->
            val o = c.getJSONObject(i)
            val id = o.optString("id")
            Item("${i + 1} ${if (id in links) "\u25cf " else ""}${o.optString("name").ifBlank { id }}", hold = { channelPage(i) }) {
                chan = i; home(); link(id)
            }
        } + Item("Add a node") {
            edit("Node number", "", 7, number = true) { id ->
                when {
                    accounts.current == null -> "Add an account first"
                    !Rules.isNode(id) -> "Node numbers are 3 to 7 digits"
                    (0 until c.length()).any { c.getJSONObject(it).optString("id") == id } -> "Already in the list"
                    else -> { c.put(JSONObject().put("id", id).put("name", "")); accounts.save(); null }
                }
            }
        }
    })

    private fun channelPage(i: Int) {
        val o = accounts.channels().getJSONObject(i)
        open(Page(o.optString("name").ifBlank { o.optString("id") }) {
            listOf(
                Item("Name: " + o.optString("name")) { edit("Channel name", o.optString("name"), 16) { o.put("name", it); accounts.save(); null } },
                Item("Delete channel") { pick("Delete it?", listOf("Cancel" to {}, "Delete" to { accounts.channels().remove(i); chan = 0; accounts.save(); pages.removeAt(pages.size - 2); Unit })) },
            )
        })
    }

    private fun accountsPage() = open(Page("Accounts (hold to edit)") {
        accounts.list.mapIndexed { i, a ->
            Item((if (i == accounts.index) "\u25cf " else "") + label(a), hold = { accountPage(a) }) {
                if (i == accounts.index) accountPage(a) else { hangUp(); accounts.index = i; links = emptyList(); chan = 0; home() }
            }
        } + Item("Add account") {
            val a = JSONObject().put("name", "").put("host", "").put("port", 4569).put("intHost", "").put("intPort", 4569).put("node", "")
                .put("username", "").put("password", "").put("callerId", "").put("pttMode", "key").put("rxGain", 0).put("channels", Rules.starterChannels())
            accounts.list.add(a); accounts.save(); accountPage(a)
        }
    })

    private fun accountPage(a: JSONObject) {
        fun field(name: String, key: String, max: Int, number: Boolean = false) = Item("$name: " + a.optString(key)) {
            edit(name, a.optString(key), max, number) {
                if (number && it.toIntOrNull() !in 1..65535) return@edit "Use 1 to 65535"
                a.put(key, if (number) it.toInt() else if (key == "callerId") it.uppercase() else it); accounts.save(); null
            }
        }
        open(Page(label(a)) {
            listOf(
                field("Name", "name", 40), field("Node", "node", 32), field("External IP", "host", 253), field("External port", "port", 5, true),
                field("Internal IP", "intHost", 253), field("Internal port", "intPort", 5, true), field("Username", "username", 64),
                Item("Password: " + if (a.optString("password").isEmpty()) "not set" else "set") {
                    edit("Password", "", 128, secret = true) { if (it.isNotEmpty()) { a.put("password", it); accounts.save() }; null }
                },
                field("Callsign", "callerId", 16),
                Item("Receive volume: " + a.optInt("rxGain")) {
                    pick("Receive volume", (2 downTo -2).map { v -> v.toString() to { a.put("rxGain", v); accounts.save() } })
                },
                Item("Delete account") {
                    pick("Delete it?", listOf("Cancel" to {}, "Delete" to { hangUp(); accounts.list.remove(a); accounts.index = 0; accounts.save(); pages.removeAt(pages.size - 2); Unit }))
                },
            )
        })
    }

    private fun aprsPage() {
        fun set(k: String, v: Any): String? = Tracker.configure(JSONObject().put(k, v))
        Tracker.publishNow()
        open(Page(APRS) {
            val c = Tracker.configJson()
            val on = c.optBoolean("on")
            listOf(
                Item("APRS and GPS: " + if (on) "on" else "off") {
                    if (on) { set("on", false); track = JSONObject() }
                    else {
                        val error = Tracker.configure(JSONObject().put("aprs", "direct").put("srv", false).put("on", true))
                        if (error != null) say(error)
                        else if (!Tracker.allowed()) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
                        if (error == null && !Tracker.gpsOn()) startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                    refresh(); paint()
                },
                Item("GPS: " + gpsText(on)) { refresh() },
                Item("Sent: " + ago(track.optLong("aprsSent"))) { say(Tracker.beacon(false) ?: "Sending your position") },
                Item("Callsign: " + c.optString("call")) { edit("APRS callsign", c.optString("call"), 9) { set("call", it) } },
                Item("Passcode: " + if (c.optBoolean("hasPass")) "set" else "not set") { edit("APRS passcode", "", 5, number = true, secret = true) { if (it.isEmpty()) null else set("pass", it) } },
                Item("Every: ${c.optInt("every") / 60} min") { pick("Send every", listOf(1, 2, 3, 5, 10, 15).map { m -> "$m min" to { set("every", m * 60); Unit } }) },
                Item("Smart beaconing: " + if (c.optBoolean("smart")) "on" else "off") { set("smart", !c.optBoolean("smart")); refresh() },
                Item("Send after PTT: " + if (c.optBoolean("pttBeacon")) "on" else "off") { set("pttBeacon", !c.optBoolean("pttBeacon")); refresh() },
            )
        })
    }

    private fun gpsText(on: Boolean) = when {
        !on -> "off"
        track.optString("problem").isNotEmpty() -> track.optString("problem")
        !Tracker.gpsOn() -> "off in Android"
        track.optLong("fix") > 0 -> "position " + ago(track.optLong("fix"))
        else -> "searching, ${track.optInt("seen")} satellites"
    }

    private fun ago(t: Long): String {
        if (track.optString("aprsProblem").isNotEmpty() && t == track.optLong("aprsSent") && t != track.optLong("fix")) return track.optString("aprsProblem")
        if (t <= 0) return "not yet"
        val m = (System.currentTimeMillis() - t) / 60_000
        return if (m < 1) "just now" else "$m min ago"
    }

    private fun soundPage() = open(Page("Sound") {
        listOf(
            Item("Mic boost: ${config.micGainDb} dB") {
                pick("Mic boost", listOf(0, 3, 6, 9, 12, 18, 24).map { db -> "$db dB" to { config.micGainDb = db; RadioEngine.setMicGainDb(db) } })
            },
            Item("Mic: ${config.micSource}") {
                pick("Mic", listOf("auto", "mic", "voice_rec", "camcorder", "default").map { m -> m to { config.micSource = m; RadioEngine.micSource = m } })
            },
        )
    })

    // ---------- from the radio engine and the tracker ----------

    override fun onRadioState(json: String) {
        val was = connected
        state = JSONObject(json)
        if (!state.optBoolean("tx") && talking && !connected) talking = false
        if (connected && !was) {
            links = emptyList()
            if (pendingLink.isNotEmpty()) link(pendingLink)
        }
        if (!connected) links = emptyList()
        paint()
    }

    override fun onRadioLevels(rx: Int, tx: Int) {
        val v = if (talking) tx else rx
        if (v != face.level) { face.level = v; if (pages.isEmpty()) face.invalidate() }
    }

    override fun onRadioText(text: String) { if (text.startsWith("TX error")) say(text) }
    override fun onRadioError(text: String) = say(text)

    override fun onTracker(state: JSONObject) { main.post { track = state; if (pages.isEmpty()) paint() else if (pages.last().title == APRS) relabel() } }

    companion object { private const val APRS = "APRS" }
}
