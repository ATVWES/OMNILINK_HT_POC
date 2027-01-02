package com.omnilink.ht

import android.content.Context
import org.json.JSONObject

/** What the app needs from a radio's built-in UHF module. One implementation per radio model. */
interface UhfRadio {
    var listener: UhfEngine.Listener?
    val active: Boolean
    /** Whether the module also does DMR digital channels. */
    val dmr: Boolean get() = false
    /** Repeat Mode: the recording input that carries what UHF hears, and the boost in dB it needs on this radio. */
    val relaySource: String get() = "mic"
    val relayBoostDb: Int get() = 0
    fun available(): Boolean
    fun init(context: Context)
    fun start()
    fun stop()
    fun channel(c: JSONObject): String?
    fun clearChannel()
    fun config(c: JSONObject)
    fun relay(on: Boolean)
    fun ptt(on: Boolean): String?
    fun networkAudio(on: Boolean)
    fun stateJson(): String
}

/** The UHF module of the radio this app is running on. */
object UhfEngine : UhfRadio by pickRadio() {
    interface Listener { fun onUhfState(json: String) }
}

private fun pickRadio(): UhfRadio = if (AnySecuUhf.available()) AnySecuUhf else Zl8668Uhf
