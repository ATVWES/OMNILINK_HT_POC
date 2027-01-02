package com.omnilink.ht

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Stays logged in to an APRS-IS server so messages to this call sign arrive, and sends ours. No Android in here. */
class AprsLink(val login: Login, private val version: String, private val chat: AprsChat, private val events: Events, private val firstWaitMs: Long = 10_000L) {
    data class Login(val host: String, val port: Int, val call: String, val pass: String) { override fun toString() = "$call at $host" }
    interface Events { fun onLink(up: Boolean, problem: String); fun onMessage(m: AprsChat.Msg); fun onChat() }

    @Volatile private var stopped = false
    @Volatile private var ready = false
    @Volatile private var socket: Socket? = null
    private val writing = Any()
    private val thread = Thread({ run() }, "aprs-link").apply { isDaemon = true }

    fun start() = thread.start()
    /** Closing the connection can block, so it happens off the caller's thread. */
    fun stop() { stopped = true; ready = false; thread.interrupt(); val s = socket; Thread { runCatching { s?.close() } }.start() }

    /** Sends one line, such as a position, over this connection. False when it is not up. A second login would push this one out. */
    fun offer(line: String): Boolean = ready && runCatching { write(listOf(line)) }.isSuccess

    private fun write(lines: List<String>) {
        val out = socket?.getOutputStream() ?: throw IOException("closed")
        synchronized(writing) { out.write(lines.joinToString("") { "$it\r\n" }.toByteArray()); out.flush() }
    }

    private fun run() {
        var wait = firstWaitMs; var drops = 0
        while (!stopped) {
            events.onLink(false, "")
            val began = System.nanoTime()
            val wasUp = booleanArrayOf(false)
            val problem = try { session(wasUp) } catch (e: IOException) { if (wasUp[0]) "" else "Can't reach the APRS server" }
            ready = false
            runCatching { socket?.close() }
            if (stopped) return
            val seconds = (System.nanoTime() - began) / 1_000_000_000L
            if (seconds > 300) wait = firstWaitMs
            // A server lets a call sign in once: the newest login pushes out the one before.
            drops = if (wasUp[0] && seconds < 120) drops + 1 else 0
            events.onLink(false, if (drops >= 3) "Another device may be using ${login.call}" else problem.ifEmpty { "Connecting again" })
            try { Thread.sleep(if ("passcode" in problem) LONGEST_WAIT_MS else wait) } catch (e: InterruptedException) { return }
            wait = (wait * 2).coerceAtMost(LONGEST_WAIT_MS)
        }
    }

    /** One connection, from login until it ends. */
    private fun session(up: BooleanArray): String {
        val s = Socket(); socket = s
        if (stopped) return ""
        s.connect(InetSocketAddress(login.host, login.port), 15_000)
        s.soTimeout = 1_000; s.keepAlive = true
        write(listOf("user ${login.call} pass ${login.pass} vers OmniLinkHT $version filter g/${login.call}"))
        val input = s.getInputStream(); val buf = ByteArray(2048); val line = ByteArrayOutputStream()
        var heard = System.nanoTime()
        while (!stopped) {
            val n = try { input.read(buf) } catch (e: SocketTimeoutException) { 0 }
            if (n < 0) return if (up[0]) "" else "APRS server did not answer"
            // The server says something at least every half minute, so silence means the signal is gone.
            if (n > 0) heard = System.nanoTime()
            else if (System.nanoTime() - heard > (if (up[0]) 90 else 20) * 1_000_000_000L) return if (up[0]) "" else "APRS server did not answer"
            for (i in 0 until n) {
                if (buf[i] != '\n'.code.toByte()) { if (line.size() < 1024) line.write(buf[i].toInt()); continue }
                val t = line.toString("UTF-8").trimEnd('\r'); line.reset()
                if (!t.startsWith("#")) { if (up[0]) take(t) }
                else if (!up[0] && "logresp" in t) {
                    if (" unverified" in t || " verified" !in t) return "APRS passcode not accepted"
                    up[0] = true; ready = true; events.onLink(true, "")
                }
            }
            if (up[0]) chat.due(login.call).let { if (it.isNotEmpty()) { events.onChat(); write(it) } }
        }
        return ""
    }

    private fun take(t: String) {
        val got = chat.take(login.call, t)
        if (got.answers.isNotEmpty()) write(got.answers)
        if (got.fresh != null) events.onMessage(got.fresh)
        events.onChat()
    }

    private companion object { const val LONGEST_WAIT_MS = 300_000L }
}
