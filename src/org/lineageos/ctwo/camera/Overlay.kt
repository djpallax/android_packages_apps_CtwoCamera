/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.abs

/** Everything drawn over the preview. Positions are 0..1 of the picture. */
class Overlay(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 72 * d
    }

    private val small = Paint(text).apply { textSize = 14 * d }

    var grid = false
    var level: Float? = null
    var faces: List<RectF> = emptyList()
    var focus: Pair<Float, Float>? = null
    var focusColor = Color.WHITE
    /** Shown next to the focus ring. */
    var note: String? = null
    /** Brightness chosen next to the ring, -1..1. */
    var light: Float? = null
    /** Focus and exposure are fixed. */
    var held = false
    var page: FloatArray? = null
    var histogram: FloatArray? = null
    var countdown = 0
    var audio = -1f

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (grid) {
            line.color = 0x55FFFFFF
            line.strokeWidth = d
            for (i in 1..2) {
                c.drawLine(w * i / 3, 0f, w * i / 3, h, line)
                c.drawLine(0f, h * i / 3, w, h * i / 3, line)
            }
        }
        level?.let { a ->
            val straight = floatArrayOf(0f, 90f).firstOrNull { abs(a - it) < 0.8f }
            line.color = if (straight != null) 0xFFFFC24B.toInt() else 0xAAFFFFFF.toInt()
            line.strokeWidth = 2 * d
            c.save()
            c.rotate(straight ?: a, w / 2, h / 2)
            c.drawLine(w / 2 - 50 * d, h / 2, w / 2 + 50 * d, h / 2, line)
            c.restore()
        }
        line.strokeWidth = 1.5f * d
        line.color = 0xCCFFC24B.toInt()
        for (f in faces) c.drawRoundRect(f.left * w, f.top * h, f.right * w, f.bottom * h, 8 * d, 8 * d, line)
        focus?.let { (x, y) ->
            line.color = if (held) 0xFFFFC24B.toInt() else focusColor
            c.drawCircle(x * w, y * h, 34 * d, line)
            if (held) lock(c, x * w, y * h - 34 * d)
            note?.let { c.drawText(it, (x * w).coerceIn(40 * d, w - 40 * d), y * h + (if (held) 58 else -44) * d, small) }
            light?.let { v ->
                val side = if (x * w > w - 70 * d) -52 * d else 52 * d
                val sx = x * w + side
                val sy = y * h - 40 * d * v.coerceIn(-1f, 1f)
                // The track leaves room for the sun.
                if (sy - 14 * d > y * h - 52 * d) c.drawLine(sx, y * h - 52 * d, sx, sy - 14 * d, line)
                if (sy + 14 * d < y * h + 52 * d) c.drawLine(sx, sy + 14 * d, sx, y * h + 52 * d, line)
                sun(c, sx, sy)
            }
        }
        page?.let { p ->
            val path = Path().apply {
                moveTo(p[0] * w, p[1] * h)
                for (i in 1..3) lineTo(p[2 * i] * w, p[2 * i + 1] * h)
                close()
            }
            fill.color = 0x3300C8FF
            c.drawPath(path, fill)
            line.color = 0xFF00C8FF.toInt()
            c.drawPath(path, line)
        }
        histogram?.let { b ->
            val bw = 1.6f * d
            val x0 = 12 * d
            val y0 = 60 * d
            fill.color = 0x66000000
            c.drawRect(x0, 12 * d, x0 + b.size * bw, y0, fill)
            fill.color = 0xDDFFFFFF.toInt()
            for (i in b.indices) c.drawRect(x0 + i * bw, y0 - 46 * d * b[i], x0 + (i + 1) * bw, y0, fill)
        }
        if (audio >= 0) {
            val x = w - 16 * d
            fill.color = 0x66000000
            c.drawRect(x, h * 0.3f, x + 6 * d, h * 0.7f, fill)
            fill.color = if (audio > 0.9f) Color.RED else 0xFF5CD65C.toInt()
            c.drawRect(x, h * (0.7f - 0.4f * audio), x + 6 * d, h * 0.7f, fill)
        }
        if (countdown > 0) c.drawText(countdown.toString(), w / 2, h / 2 + 26 * d, text)
    }

    /** A padlock over the top of the focus ring. */
    private fun lock(c: Canvas, x: Float, y: Float) {
        fill.color = 0x99000000.toInt()
        c.drawCircle(x, y, 13 * d, fill)
        fill.color = line.color
        c.drawRoundRect(x - 6 * d, y - 1.5f * d, x + 6 * d, y + 7 * d, 1.5f * d, 1.5f * d, fill)
        c.drawArc(x - 3.8f * d, y - 7.5f * d, x + 3.8f * d, y + 1.5f * d, 180f, 180f, false, line)
        for (side in floatArrayOf(-3.8f, 3.8f)) c.drawLine(x + side * d, y - 3 * d, x + side * d, y - d, line)
    }

    private fun sun(c: Canvas, x: Float, y: Float) {
        fill.color = line.color
        c.drawCircle(x, y, 4.5f * d, fill)
        c.save()
        repeat(8) {
            c.drawLine(x, y - 7 * d, x, y - 10 * d, line)
            c.rotate(45f, x, y)
        }
        c.restore()
    }
}
