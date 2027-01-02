package com.omnilink.ht

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** APRS messages for the page: keeps the connection while "Receive messages" is on and OmniLink is running. */
@SuppressLint("StaticFieldLeak") // the application context lives as long as the app
object AprsMail : AprsLink.Events {
    interface Listener { fun onMail(state: JSONObject); fun onNewMail(call: String, text: String) }

    @Volatile var listener: Listener? = null
    private lateinit var app: Context
    private val chat by lazy { AprsChat(File(app.filesDir, "aprs_messages.txt")) }
    @Volatile private var link: AprsLink? = null
    @Volatile private var up = false
    @Volatile private var problem = ""

    fun init(context: Context) { app = context.applicationContext }

    /** Connects, disconnects or logs in again, whatever the settings now ask for. */
    @Synchronized fun apply() {
        val want = Tracker.mailLogin()
        if (link?.login == want) { publish(); return }
        link?.stop(); up = false; problem = ""
        link = want?.let { AprsLink(it, BuildConfig.VERSION_NAME.substringBefore('-'), chat, this).also(AprsLink::start) }
        publish()
    }

    @Synchronized fun stop() { link?.stop(); link = null; up = false }

    /** Sends a position over the open connection; false when there is none. */
    fun offer(line: String) = link?.offer(line) ?: false

    /** A request from the page. Returns an error for the user, or null. */
    fun ask(m: JSONObject): String? {
        val call = m.optString("call")
        when (m.optString("do")) {
            "send" -> {
                val me = link?.login?.call ?: return "Turn on Receive messages first"
                chat.send(me, call, m.optString("text"))?.let { return it }
            }
            "again" -> { if (link == null) return "Turn on Receive messages first"; chat.again(m.optLong("n")) }
            "read" -> if (!chat.read(call)) return null
            "delete" -> chat.delete(call)
        }
        publish()
        return null
    }

    override fun onLink(up: Boolean, problem: String) { this.up = up; this.problem = problem; publish() }
    override fun onMessage(m: AprsChat.Msg) { listener?.onNewMail(m.call, m.text) }
    override fun onChat() = publish()

    private fun publish() { listener?.onMail(state()) }

    fun state(): JSONObject = JSONObject().put("on", link != null).put("up", up).put("problem", problem).put("unread", chat.unread())
        .put("call", link?.login?.call ?: "")
        .put("list", JSONArray().also { a -> chat.all().forEach { m -> a.put(JSONObject().put("n", m.n).put("out", m.out).put("call", m.call).put("at", m.at).put("text", m.text).put("state", m.state)) } })
}
