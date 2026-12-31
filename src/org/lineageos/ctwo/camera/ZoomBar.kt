/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** The lens buttons. Sliding over them turns them into a ruler that follows the finger. */
class ZoomBar(context: Context, private val buttons: View) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * d }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    var low = 1f
    var high = 1f
    /** Lenses and other usual marks, in order. */
    var stops: List<Float> = emptyList()
    /** The new zoom, and whether the finger is gone. */
    var onZoom: (Float, Boolean) -> Unit = { _, _ -> }

    private var zoom = 1f
    /** Where the finger is, before it sticks to a stop. */
    private var exact = 1f
    private var lastX = 0f
    private var sliding = false
    private var ruler = false
    private val hide = Runnable { showRuler(false) }

    init {
        setWillNotDraw(false)
        addView(buttons, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
    }

    /** Shows the ruler for a zoom that changed elsewhere, such as a pinch. */
    fun show(f: Float) {
        zoom = f
        exact = f
        showRuler(true)
        removeCallbacks(hide)
        postDelayed(hide, LINGER)
        invalidate()
    }

    /** The zoom to start from, without showing anything. */
    fun set(f: Float) {
        if (sliding) return
        zoom = f
        exact = f
    }

    private fun showRuler(on: Boolean) {
        ruler = on
        buttons.visibility = if (on) INVISIBLE else VISIBLE
        invalidate()
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) lastX = e.x
        return ruler || (e.actionMasked == MotionEvent.ACTION_MOVE && abs(e.x - lastX) > slop)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (high <= low) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> lastX = e.x
            MotionEvent.ACTION_MOVE -> {
                if (!sliding) {
                    if (!ruler && abs(e.x - lastX) <= slop) return true
                    sliding = true
                    lastX = e.x
                    removeCallbacks(hide)
                    showRuler(true)
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                // The ruler moves with the finger, so sliding left zooms in.
                exact = (exact * exp((lastX - e.x) / step())).coerceIn(low, high)
                lastX = e.x
                val next = stops.firstOrNull { abs(exact / it - 1) < 0.025f } ?: exact
                if (next != zoom) {
                    if (stops.any { (it - zoom) * (it - next) <= 0 && it != zoom }) {
                        performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
                    }
                    zoom = next
                    onZoom(zoom, false)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (sliding) {
                sliding = false
                exact = zoom
                onZoom(zoom, true)
                postDelayed(hide, LINGER)
            }
        }
        return true
    }

    /** Pixels for a zoom change of e. */
    private fun step() = width * 1.4f / ln(high / low)

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (!ruler) return
        val mid = width / 2f
        val base = height - 6 * d
        val from = ln(low)
        val marks = 60
        for (i in 0..marks) {
            val x = mid + (from + (ln(high) - from) * i / marks - ln(exact)) * step()
            if (x < 0 || x > width) continue
            line.color = Color.WHITE
            line.alpha = fade(x, 110)
            c.drawLine(x, base - 6 * d, x, base, line)
        }
        text.textSize = 11 * d
        for (s in stops) {
            val x = mid + (ln(s) - ln(exact)) * step()
            if (x < 0 || x > width) continue
            line.color = Color.WHITE
            line.alpha = fade(x, 255)
            c.drawLine(x, base - 11 * d, x, base, line)
            if (abs(x - mid) < 34 * d) continue
            text.color = Color.WHITE
            text.alpha = fade(x, 220)
            c.drawText(label(s), x, base - 15 * d, text)
        }
        line.color = ACCENT
        c.drawLine(mid, base - 14 * d, mid, base, line)
        text.color = ACCENT
        text.textSize = 16 * d
        c.drawText(label(zoom), mid, base - 18 * d, text)
    }

    private fun fade(x: Float, alpha: Int) = (alpha * (1 - abs(2 * x / width - 1)).coerceIn(0f, 0.4f) / 0.4f).toInt()

    companion object {
        private const val LINGER = 1000L
        private const val ACCENT = 0xFFFFC24B.toInt()

        fun label(f: Float) = "%.1f×".format(f).replace(Regex("[.,]0×"), "×")
    }
}
