package com.omnilink.ht

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * The PC setup app's way in, over USB only: it puts one request in the app's private folder and opens OmniLink, and the answer
 * goes in a second file there. A request can hold new passwords, so it is deleted as soon as it is read. Only the
 * answer to "copy" holds passwords, for putting on another radio; the PC app deletes it once read and keeps it in memory only.
 */
class PcLink(private val context: Context) {
    private val ask = File(context.filesDir, "pc_in.json")
    private val answer = File(context.filesDir, "pc_out.json")

    /** The waiting request, or null. */
    fun take(): JSONObject? {
        if (!ask.exists()) return null
        val text = runCatching { ask.readText() }.getOrNull()
        ask.delete()
        // Never log the text or the parser's message: both can hold a password.
        return runCatching { JSONObject(text!!) }.onFailure { Log.w("OmniLinkHT", "Unreadable request from the PC") }.getOrNull()
    }

    fun reply(id: String, error: String, data: JSONObject?) {
        val o = JSONObject().put("id", id).put("error", error).put("data", data ?: JSONObject.NULL)
        if (data != null) o.put("aprs", aprs())
        if (data?.has("page") == true) data.put("native", JSONObject().put("ht", all(HT, HT_OWN)).put("track", all(TRACK, TRACK_OWN)))
        val tmp = File(answer.path + ".tmp")
        runCatching { tmp.writeText(o.toString()); check(tmp.renameTo(answer)) }.onFailure { Log.w("OmniLinkHT", "No answer for the PC: ${it.javaClass.simpleName}") }
    }

    private fun aprs(): JSONObject = Tracker.configJson().let { c ->
        JSONObject().put("on", c.optBoolean("on") && c.optString("aprs") == "direct").put("smart", c.optBoolean("smart")).put("pttBeacon", c.optBoolean("pttBeacon"))
            .put("srv", ownServer(c)).put("url", c.optString("url")).put("hasKey", c.optBoolean("hasKey"))
            .put("call", c.optString("call")).put("every", c.optInt("every")).put("hasPass", c.optBoolean("hasPass"))
            .also { o -> MORE.forEach { k -> o.put(k, c.opt(k)) } }
    }

    /** Positions go to the owner's own server now. */
    private fun ownServer(c: JSONObject) = c.optBoolean("on") && c.optBoolean("srv") && c.optString("url").isNotEmpty() && c.optBoolean("hasKey")

    /** Sets APRS and tracking to the owner's own server. Without "srv" the server part stays as it was. Returns an error, or null. */
    fun setAprs(a: JSONObject): String? {
        val c = Tracker.configJson()
        val server = if (a.has("srv")) a.optBoolean("srv") else ownServer(c)
        if (server && (a.optString("url", c.optString("url")).isBlank() || (a.optString("key").isBlank() && !c.optBoolean("hasKey")))) return "Your own server needs its address and this radio's key"
        val on = a.optBoolean("on")
        val m = JSONObject().put("on", on || server).put("aprs", if (on) "direct" else "off")
        if (on || a.has("srv")) m.put("srv", server)
        for (k in listOf("smart", "pttBeacon", "call", "every", "pass", "url", "key") + MORE) if (a.has(k)) m.put(k, a.get(k))
        if (on || server) Tracker.setGps(true)
        return Tracker.configure(m)
    }

    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun all(name: String, own: Set<String>) = JSONObject().also { o -> prefs(name).all.forEach { (k, v) -> if (k !in own) o.put(k, v) } }

    /** Takes over another radio's audio, button, GPS and APRS settings. The PC app restarts OmniLink afterwards. Returns an error, or null. */
    fun paste(n: JSONObject): String? {
        val ht = n.optJSONObject("ht"); val track = n.optJSONObject("track")
        if (ht == null || track == null) return "The copy can't be used"
        // Tracking to the owner's own server stays as it was here: the key says which radio this is.
        val p = prefs(TRACK)
        val server = p.getBoolean("on", false) && p.getBoolean("srv", false) && !p.getString("key", "").isNullOrEmpty()
        val on = (track.optBoolean("on") && track.optString("aprs") == "direct") || server
        track.put("on", on)
        if (!replace(HT, ht, HT_OWN) || !replace(TRACK, track, TRACK_OWN)) return "The radio could not save the copy"
        if (on) Tracker.setGps(true)
        return null
    }

    private fun replace(name: String, from: JSONObject, own: Set<String>): Boolean {
        val p = prefs(name); val e = p.edit()
        p.all.keys.filter { it !in own }.forEach { e.remove(it) }
        from.keys().forEach { k -> if (k !in own) when (val v = from.get(k)) { is Boolean -> e.putBoolean(k, v); is Int -> e.putInt(k, v); is String -> e.putString(k, v) } }
        return e.commit()
    }

    private companion object {
        const val HT = "omnilink_ht"
        const val TRACK = "omnilink_track"
        /** What stays with each radio. */
        val HT_OWN = setOf("shortcut_created")
        val TRACK_OWN = setOf("url", "key", "srv", "msgs")
        /** The rest of the APRS and beacon pages. The PC app may show only some of them. */
        val MORE = listOf("symbol", "comment", "mice", "status", "high", "fast", "low", "slow", "turn", "ishost", "isport", "msgs", "contacts", "quick")
    }
}
