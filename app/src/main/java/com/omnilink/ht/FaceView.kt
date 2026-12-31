package com.omnilink.ht

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/** The main screen, drawn directly: one small view with no images, for 160x128. */
class FaceView(context: Context) : View(context) {
    var account = ""
    var status = "OFFLINE"
    var statusColor = GREY
    var channel = ""
    var sub = ""
    var foot = ""
    var aprs = ""
    var aprsColor = GREY
    var level = 0
    var tx = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val u = height / 110f
        c.drawColor(if (tx) Color.rgb(90, 12, 12) else BG)
        text(c, status, 4 * u, 12 * u, 11 * u, statusColor, true, w * 0.66f)
        if (aprs.isNotEmpty()) text(c, aprs, w - 4 * u, 12 * u, 10 * u, aprsColor, false, w * 0.3f, Paint.Align.RIGHT)
        text(c, account, w / 2, 27 * u, 10 * u, AMBER, false, w - 8 * u, Paint.Align.CENTER)
        text(c, channel, w / 2, 52 * u, 22 * u, Color.WHITE, true, w - 8 * u, Paint.Align.CENTER)
        text(c, sub, w / 2, 67 * u, 11 * u, CYAN, false, w - 8 * u, Paint.Align.CENTER)
        val bars = 20
        val step = (w - 8 * u) / bars
        for (i in 0 until bars) {
            p.color = if (level * bars > i * 100) (if (tx || i > 15) RED else GREEN) else DIM
            c.drawRect(4 * u + i * step, 74 * u, 4 * u + (i + 1) * step - u, 83 * u, p)
        }
        text(c, foot, w / 2, 101 * u, 10 * u, LIGHT, false, w - 6 * u, Paint.Align.CENTER)
    }

    /** Shrinks to fit rather than running off this narrow screen. */
    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, max: Float, align: Paint.Align = Paint.Align.LEFT) {
        p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        p.color = color
        p.textAlign = align
        p.textSize = size
        val wide = p.measureText(s)
        if (wide > max) p.textSize = size * max / wide
        c.drawText(s, x, y, p)
    }

    companion object {
        val BG = Color.rgb(14, 20, 28)
        val GREY = Color.rgb(138, 155, 170)
        val LIGHT = Color.rgb(200, 210, 220)
        val AMBER = Color.rgb(255, 179, 71)
        val CYAN = Color.rgb(79, 216, 232)
        val GREEN = Color.rgb(61, 220, 107)
        val RED = Color.rgb(255, 91, 77)
        private val DIM = Color.rgb(36, 48, 60)
    }
}
