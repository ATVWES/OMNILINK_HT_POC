package com.omnilink.ht

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** AllStar accounts and their channels, kept as one JSON list. Same fields as the full version's accounts. */
class Accounts(private val context: Context) {
    private val prefs = context.getSharedPreferences("omnilink_lite", Context.MODE_PRIVATE)
    val list = ArrayList<JSONObject>()

    var index: Int
        get() = prefs.getInt("index", 0).coerceIn(0, (list.size - 1).coerceAtLeast(0))
        set(v) = prefs.edit().putInt("index", v).apply()

    /** Whether to connect when the app opens: the way it was left. */
    var auto: Boolean
        get() = prefs.getBoolean("auto", false)
        set(v) = prefs.edit().putBoolean("auto", v).apply()

    /** The node last linked, which the AllStar node may still hold after a restart. */
    var linked: String
        get() = prefs.getString("linked", "").orEmpty()
        set(v) = prefs.edit().putString("linked", v).apply()

    val current: JSONObject? get() = list.getOrNull(index)

    init {
        val a = JSONArray(prefs.getString("accounts", "[]"))
        // An account that was added but never filled in is dropped.
        for (i in 0 until a.length()) a.getJSONObject(i).let { o -> if (listOf("node", "username", "host", "intHost").any { o.optString(it).isNotEmpty() }) list.add(o) }
    }

    fun save() = prefs.edit().putString("accounts", JSONArray(list as Collection<*>).toString()).apply()

    fun channels(a: JSONObject? = current): JSONArray =
        a?.optJSONArray("channels") ?: JSONArray().also { a?.put("channels", it) }

    /**
     * Settings sent once from the PC form. Returns what to tell the user, or null when there was nothing.
     * The file holds passwords, so it is deleted as soon as it has been read.
     */
    fun takeInbox(): String? {
        val f = File(context.filesDir, INBOX)
        if (!f.exists()) return null
        val text = f.readText()
        f.delete()
        return runCatching {
            val o = JSONObject(text)
            val done = ArrayList<String>()
            o.optJSONObject("account")?.let { a ->
                val i = Rules.merge(list, a)
                if (list[i].optJSONArray("channels") == null) list[i].put("channels", Rules.starterChannels())
                index = i; save(); done += "account"
            }
            // The PC app sends the whole list, so accounts it left out are deleted.
            o.optJSONArray("accounts")?.let { a ->
                val keep = index
                val new = Rules.replace(list, a) ?: return@runCatching "Accounts changed on the radio. Read them again on the PC"
                list.clear(); list.addAll(new)
                index = (0 until a.length()).firstOrNull { a.getJSONObject(it).optInt("was", -1) == keep } ?: 0
                save(); done += "accounts"
            }
            o.optJSONObject("aprs")?.let { a ->
                val error = Tracker.configure(a)
                if (error != null) return@runCatching error
                done += "APRS"
            }
            "Saved from PC: " + done.joinToString(" and ")
        }.getOrElse { Log.w("OmniLinkHT", "Bad settings from PC: ${it.javaClass.simpleName}"); "The PC settings could not be read" }
    }

    companion object { const val INBOX = "inbox.json" }
}

/** The parts with no Android in them, so they can be tested on the PC. */
object Rules {
    private val NODE = Regex("^\\d{3,7}$")
    fun isNode(s: String) = NODE.matches(s)

    /** Adds [a], or updates the account with the same node and username. A blank password or missing field keeps the old one. */
    fun merge(list: MutableList<JSONObject>, a: JSONObject): Int {
        val i = list.indexOfFirst { it.optString("node") == a.optString("node") && it.optString("username") == a.optString("username") }
        if (i < 0) { list.add(a); return list.size - 1 }
        for (k in a.keys()) if (!(k == "password" && a.optString(k).isEmpty())) list[i].put(k, a.get(k))
        return i
    }

    /**
     * The account list as the PC app wants it. "was" is an account's place in [old]; fields the PC did not send, and
     * a blank password, keep the old value. Null when [old] is not the list the PC read, so nothing is mixed up.
     */
    fun replace(old: List<JSONObject>, new: JSONArray): List<JSONObject>? = (0 until new.length()).map { n ->
        val a = new.getJSONObject(n)
        val was = a.optInt("was", -1)
        val base = if (was < 0) JSONObject().put("pttMode", "key").put("rxGain", 0) else {
            val o = old.getOrNull(was) ?: return null
            if (o.optString("node") != a.optString("wasNode") || o.optString("username") != a.optString("wasUser")) return null
            JSONObject(o.toString())
        }
        for (k in a.keys()) if (!k.startsWith("was") && !(k == "password" && a.optString(k).isEmpty())) base.put(k, a.get(k))
        base
    }

    /** Codes that leave [target] as the only link: drop what is or may still be linked, then link it. */
    fun link(target: String, held: Collection<String>): List<String> =
        held.filter { it != target && isNode(it) }.distinct().map { "*1$it" } + "*3$target"

    fun unlink(node: String) = "*1$node"

    fun missing(a: JSONObject?): String? = when {
        a == null -> "Add an account first"
        a.optString("host").isBlank() && a.optString("intHost").isBlank() -> "Add the node's IP address"
        a.optString("node").isBlank() -> "Add the node number"
        a.optString("username").isBlank() -> "Add the username"
        a.optString("password").isEmpty() -> "Add the password"
        else -> null
    }

    fun starterChannels() = JSONArray().apply {
        for ((id, name) in STARTER) put(JSONObject().put("id", id).put("name", name))
    }

    private val STARTER = listOf(
        "2039" to "SCR Austin", "2439" to "SCR Houston", "2239" to "SCR Dallas", "28528" to "Crossroads TX",
        "43136" to "HR 2.0", "679210" to "Harris Aux", "49580" to "NWH - CYPR", "529292" to "Tri-County SA",
        "27339" to "ECR Hub 1", "45192" to "ECR Hub 2", "45225" to "ECR West", "2560" to "WIN System",
        "2135" to "WAN System", "2210" to "Kansas Super", "503680" to "US West Ref", "503681" to "US Cent Ref",
        "503682" to "US East Ref", "2248" to "Canada Hub", "2166" to "FreeSTAR USA", "2002" to "ASL Parrot",
    )
}
