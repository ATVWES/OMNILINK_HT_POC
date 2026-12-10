package com.omnilink.ht

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** AllStarLink node directory (astdb: node|callsign|description|location), cached on the device and refreshed weekly. */
object NodeDirectory {
    private const val TAG = "OmniLinkHT"
    // HTTPS first; Android 5.x lacks the newer root CAs, so fall back to the plain-HTTP mirror of the same public list.
    private val SOURCES = listOf("https://allmondb.allstarlink.org/", "http://allmondb.allstarlink.org/")
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val MIN_VALID_BYTES = 100_000L
    private val NODE_RE = Regex("^\\d{3,7}$")

    private lateinit var file: File
    private val cache = ConcurrentHashMap<String, String>()
    @Volatile private var loading = false

    /** Called on a background thread after a fresh directory has been downloaded. */
    var onUpdated: (() -> Unit)? = null

    fun init(context: Context) {
        if (!::file.isInitialized) file = File(context.filesDir, "astdb.txt")
        refreshIfStale()
    }

    fun refreshIfStale() {
        if (loading || (file.exists() && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS)) return
        loading = true
        thread(name = "astdb", isDaemon = true) {
            try {
                if (download()) {
                    cache.clear()
                    onUpdated?.invoke()
                }
            } finally {
                loading = false
            }
        }
    }

    /** "W2ECR East Coast HUB1 Wilmington, NC, USA" for 27339, or "" when unknown. */
    fun describe(node: String): String {
        if (!NODE_RE.matches(node) || !::file.isInitialized) return ""
        cache[node]?.let { return it }
        if (!file.exists()) return ""
        val prefix = "$node|"
        val line = runCatching { file.bufferedReader().useLines { lines -> lines.firstOrNull { it.startsWith(prefix) } } }.getOrNull()
            ?: return ""
        val text = line.split('|').drop(1).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        cache[node] = text
        return text
    }

    private fun download(): Boolean {
        for (src in SOURCES) {
            try {
                val conn = URL(src).openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 30_000
                if (conn.responseCode != HttpURLConnection.HTTP_OK) continue
                val tmp = File(file.path + ".tmp")
                conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (tmp.length() >= MIN_VALID_BYTES && tmp.renameTo(file)) {
                    Log.i(TAG, "Node directory updated from $src (${file.length()} bytes)")
                    return true
                }
                tmp.delete()
            } catch (e: Exception) {
                Log.w(TAG, "Node directory download failed from $src: ${e.message}")
            }
        }
        return false
    }
}
