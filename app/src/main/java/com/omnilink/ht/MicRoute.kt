package com.omnilink.ht

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ZL8668 hardware mic switch: the single mic feeds either Android or the UHF/DMR module.
 * Same sysfs files the youdo launcher's GpioCtrl.GpioMicAndroid()/GpioMicDmr() write.
 */
object MicRoute {
    private const val TAG = "OmniLinkHT"
    private val NB = File("/sys/class/leds/rpt_nb_sw/brightness")
    private val WB = File("/sys/class/leds/rpt_wb_sw/brightness")
    private var saved: Pair<String, String>? = null

    /** Routes the mic to Android for a transmission; remembers the prior routing. */
    @Synchronized
    fun toAndroid() {
        if (!NB.exists() || !WB.exists()) return
        val prev = read(NB) to read(WB)
        if (saved == null) saved = prev
        if (prev.first != "1") write(NB, "1")
        if (prev.second != "0") write(WB, "0")
        Log.i(TAG, "Mic route -> Android (was nb=${prev.first} wb=${prev.second})")
    }

    /** Puts the mic routing back exactly as it was before [toAndroid]. */
    @Synchronized
    fun restore() {
        val s = saved ?: return
        saved = null
        write(NB, s.first)
        write(WB, s.second)
        Log.i(TAG, "Mic route restored nb=${s.first} wb=${s.second}")
    }

    private fun read(f: File) = runCatching { f.readText().trim() }.getOrDefault("")

    private fun write(f: File, v: String) {
        if (v.isEmpty()) return
        runCatching { f.writeText(v) }.onFailure { Log.w(TAG, "Mic route write ${f.path} failed: ${it.message}") }
    }
}

/**
 * ZL8668 speaker amplifier. The launcher turns it off after every PTT release and only turns it
 * back on for PoC receive audio it is told about (wf.rx.start / wf.rx.stop, as its built-in PoC apps send).
 */
object SpeakerAmp {
    private const val TAG = "OmniLinkHT"
    private const val LAUNCHER = "com.youdo.dmr.launcher"
    private val AMP = File("/sys/class/walktalk_speaker_control/walktalk_speaker_control_enable")
    private val main = Handler(Looper.getMainLooper())

    fun rxStart(ctx: Context) {
        ctx.sendBroadcast(Intent("wf.rx.start").setPackage(LAUNCHER))
        // Fallback when the launcher ignores the broadcast (e.g. POC off in its settings).
        main.postDelayed({
            if (AMP.exists() && runCatching { AMP.readText().trim() }.getOrDefault("1") == "0") {
                runCatching { AMP.writeText("1") }
                Log.i(TAG, "Speaker amp forced on")
            }
        }, 150)
    }

    /** Turns the amp back on if something switched it off while receive audio is still playing. */
    fun keepOn(ctx: Context) {
        if (!AMP.exists() || runCatching { AMP.readText().trim() }.getOrDefault("1") != "0") return
        Log.i(TAG, "Speaker amp was off during RX - turning it back on")
        ctx.sendBroadcast(Intent("wf.rx.start").setPackage(LAUNCHER))
        runCatching { AMP.writeText("1") }.onFailure { Log.w(TAG, "Speaker amp write failed: ${it.message}") }
    }

    fun rxStop(ctx: Context) {
        ctx.sendBroadcast(Intent("wf.rx.stop").setPackage(LAUNCHER))
    }

    /** Talk-permit chirp as plain samples, read once so a PTT press never waits for a file or decoder. */
    @Volatile private var chirp: ShortArray? = null

    fun preload(ctx: Context) {
        if (chirp != null) return
        chirp = runCatching {
            val wav = ctx.assets.open("ptt_chirp.wav").use { it.readBytes() }
            ShortArray((wav.size - WAV_HEADER) / 2).also {
                ByteBuffer.wrap(wav, WAV_HEADER, it.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
                for (i in it.indices) it[i] = (it[i] * CHIRP_VOLUME).toInt().toShort()
            }
        }.onFailure { Log.w(TAG, "PTT sound not loaded: ${it.message}") }.getOrNull()
    }

    /** Starts the chirp and returns at once; [awaitChirp] waits for its end and must always be called. */
    fun startChirp(ctx: Context, communicationAudio: Boolean): Chirp? {
        preload(ctx)
        val pcm = chirp ?: return null
        val prev = runCatching { AMP.readText().trim() }.getOrDefault("")
        var t: AudioTrack? = null
        return try {
            t = AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(if (communicationAudio) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
                AudioFormat.Builder().setSampleRate(CHIRP_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                pcm.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            t.write(pcm, 0, pcm.size)
            if (prev == "0") AMP.writeText("1")
            t.play()
            Chirp(t, pcm.size, prev, SystemClock.elapsedRealtime() + pcm.size * 1000L / CHIRP_RATE + 250L)
        } catch (e: Exception) {
            Log.w(TAG, "PTT sound failed: ${e.message}")
            t?.release()
            if (prev == "0") runCatching { AMP.writeText("0") }
            null
        }
    }

    class Chirp(val track: AudioTrack, val frames: Int, val prevAmp: String, val deadline: Long)

    fun awaitChirp(c: Chirp, held: () -> Boolean) {
        try {
            while (held() && SystemClock.elapsedRealtime() < c.deadline && c.track.playbackHeadPosition < c.frames) {
                if (AMP.exists() && AMP.readText().trim() == "0") AMP.writeText("1")
                Thread.sleep(10L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "PTT sound interrupted: ${e.message}")
        } finally {
            c.track.release()
            if (c.prevAmp == "0") runCatching { AMP.writeText("0") }
        }
    }

    /** Plays a local short beep with the speaker amplifier temporarily enabled. */
    fun beep(stream: Int) {
        val prev = runCatching { AMP.readText().trim() }.getOrDefault("")
        if (prev == "0") runCatching { AMP.writeText("1") }
        val tg = runCatching { ToneGenerator(stream, 90) }.getOrNull()
        try {
            tg?.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_MS)
            Thread.sleep(BEEP_MS + 40L)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            tg?.release()
            if (prev == "0") runCatching { AMP.writeText("0") }
        }
    }

    private const val BEEP_MS = 120
    private const val CHIRP_RATE = 48000
    /** 5 dB down, which sounds about 30% quieter than the file. */
    private const val CHIRP_VOLUME = 0.56f
    private const val WAV_HEADER = 44
}
