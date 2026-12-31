/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.format.DateUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/** The photos that can be improved and the ones that already were. */
class ImproveActivity : Activity() {
    private val back = Executors.newSingleThreadExecutor()
    private lateinit var later: Later
    private lateinit var page: LinearLayout
    private lateinit var all: TextView
    private val thumbs = HashMap<String, Bitmap>()
    private val watcher = { reload() }

    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).roundToInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        later = Later(this)
        page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        all = button("", true) {}
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("←", 24f).apply {
                gravity = Gravity.CENTER
                contentDescription = getString(R.string.back)
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(label(getString(R.string.improve), 22f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(all, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(16) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(head)
            addView(ScrollView(context).apply { addView(page) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            setOnApplyWindowInsetsListener { v, i ->
                val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(s.left, s.top, s.right, 0)
                page.setPadding(dp(16), dp(8), dp(16), s.bottom + dp(24))
                WindowInsets.CONSUMED
            }
        })
    }

    override fun onResume() {
        super.onResume()
        ImproveService.watchers.add(watcher)
        reload()
    }

    override fun onPause() {
        ImproveService.watchers.remove(watcher)
        super.onPause()
    }

    override fun onDestroy() {
        back.shutdown()
        super.onDestroy()
    }

    /** Does something with the files and shows the result. */
    private fun act(run: Boolean = false, what: () -> Unit) {
        back.execute {
            runCatching(what).onFailure { Log.e("CtwoCamera", "improve list", it) }
            if (run) runOnUiThread { ImproveService.run(this) }
            reload()
        }
    }

    private fun reload() {
        if (back.isShutdown) return
        runCatching {
            back.execute {
                val jobs = later.jobs()
                for (j in jobs) if (j.id !in thumbs) small(j.original.path, 256)?.let { thumbs[j.id] = it }
                val learnt = later.taste.count
                runOnUiThread { fill(jobs, learnt) }
            }
        }
    }

    private fun fill(jobs: List<Later.Job>, learnt: Int) {
        page.removeAllViews()
        val waiting = jobs.filter { !it.done }
        val going = waiting.any { it.go && !it.failed }
        all.visibility = if (waiting.isEmpty()) View.GONE else View.VISIBLE
        all.text = if (going) getString(R.string.pause) else getString(R.string.improve_all, waiting.size)
        all.setOnClickListener {
            if (going) act { waiting.forEach { it.wait() } } else act(true) { waiting.forEach { it.start() } }
        }
        val now = ImproveService.state
        if (now.why != 0 && going) page.addView(label(getString(now.why), 14f, ACCENT).apply { setPadding(dp(16), 0, dp(16), dp(12)) })
        if (jobs.isEmpty()) page.addView(label(getString(R.string.improve_none), 15f, GREY).apply { setPadding(dp(16), dp(24), dp(16), 0) })
        for (j in jobs) page.addView(card(j, j.id == now.id), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            .apply { bottomMargin = dp(10) })
        if (learnt > 0) {
            page.addView(label(resources.getQuantityString(R.plurals.learnt, learnt, learnt), 13f, GREY).apply { setPadding(dp(16), dp(12), dp(16), dp(8)) })
            page.addView(button(getString(R.string.forget), false) { act { later.taste.forget() } },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(16) })
        }
    }

    private fun card(j: Later.Job, working: Boolean) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(0xFF1C1C1E.toInt()) }
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply { cornerRadius = 12 * d; setColor(0xFF2A2A2E.toInt()) }
            setImageBitmap(thumbs[j.id])
        }, LinearLayout.LayoutParams(dp(76), dp(76)))
        val buttons = LinearLayout(context)
        fun add(text: Int, strong: Boolean = false, click: () -> Unit) = buttons.addView(button(getString(text), strong, click),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
        val state = when {
            j.done && j.chosen -> if (j.kept) R.string.state_chose_first else R.string.state_chose_better
            j.kept -> R.string.state_kept
            j.done -> R.string.state_done
            working -> R.string.state_working
            j.failed -> R.string.state_failed
            j.go -> R.string.state_queued
            else -> R.string.state_waiting
        }
        when {
            working && !j.done -> {}
            j.done -> {
                if (!j.kept || j.better.exists()) add(R.string.compare, !j.chosen) { compare(j) }
                add(R.string.remove) { act { j.drop() } }
            }
            j.go && !j.failed -> add(R.string.pause) { act { j.wait() } }
            else -> {
                add(if (j.failed) R.string.retry else R.string.improve_one, true) { act(true) { j.start() } }
                add(R.string.improve_no) { act { j.drop() } }
            }
        }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            addView(label(DateUtils.formatDateTime(context, j.taken, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME), 15f))
            addView(label(getString(state), 13f, if (working) ACCENT else GREY))
            if (buttons.childCount > 0) addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    /** The improved photo; the first one while the finger is down. What the user keeps teaches [Taste]. */
    private fun compare(j: Later.Job) {
        back.execute {
            val first = small(j.original.path, 2400)
            val better = if (j.better.exists()) small(j.better.path, 2400) else runCatching {
                contentResolver.openFileDescriptor(j.uri, "r")?.use { f -> small(2400) { BitmapFactory.decodeFileDescriptor(f.fileDescriptor, null, it) } }
            }.getOrNull()
            if (first != null && better != null) runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val name = label(getString(R.string.compare_better), 15f).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(16), dp(16), dp(12))
                }
                val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
                val choices = LinearLayout(this).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(16), 0, dp(16), dp(48))
                    // Both look the same: a highlighted one would teach our choice, not theirs.
                    for ((text, improved) in listOf(R.string.keep_first to false, R.string.keep_better to true))
                        addView(button(getString(text), false) {
                            dialog.dismiss()
                            act { j.choose(improved, Storage(this@ImproveActivity)) }
                        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6); marginEnd = dp(6) })
                }
                val picture = ImageView(this).apply { setImageBitmap(better) }
                val box = FrameLayout(this).apply {
                    setBackgroundColor(Color.BLACK)
                    addView(picture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(name)
                        addView(choices)
                    }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
                }
                box.setOnTouchListener { _, e ->
                    val down = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
                    picture.setImageBitmap(if (down) first else better)
                    name.text = getString(if (down) R.string.compare_first else R.string.compare_better)
                    true
                }
                dialog.setContentView(box)
                dialog.show()
            }
        }
    }

    private fun small(path: String, side: Int): Bitmap? {
        val b = small(side) { BitmapFactory.decodeFile(path, it) } ?: return null
        val turn = Later.turnOf(android.media.ExifInterface(path))
        return if (turn == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height,
            android.graphics.Matrix().apply { postRotate(turn.toFloat()) }, true)
    }

    private fun small(side: Int, read: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        read(o)
        o.inJustDecodeBounds = false
        while (max(o.outWidth, o.outHeight) / (o.inSampleSize.coerceAtLeast(1) * 2) >= side) o.inSampleSize = o.inSampleSize.coerceAtLeast(1) * 2
        return read(o)
    }

    private fun label(t: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
    }

    private fun button(t: String, strong: Boolean, click: () -> Unit) = label(t, 14f, if (strong) Color.BLACK else Color.WHITE).apply {
        gravity = Gravity.CENTER
        minHeight = dp(40)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(if (strong) ACCENT else 0xFF36363A.toInt()) }
        setOnClickListener { click() }
    }

    private companion object {
        const val ACCENT = 0xFFFFC24B.toInt()
        const val GREY = 0xFFA8A8AE.toInt()
    }
}
