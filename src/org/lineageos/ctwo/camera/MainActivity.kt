/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureResult
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt

open class MainActivity : Activity(), Engine.Listener, SensorEventListener {
    private lateinit var settings: Settings
    private lateinit var preview: Preview
    private lateinit var engine: Engine
    private lateinit var storage: Storage
    private val later by lazy { Later(this) }
    /** Other apps want their picture finished, not one that will change. */
    private val improve get() = if (only == null) settings.improve else 0
    private lateinit var sensors: SensorManager
    private val sound = MediaActionSound()

    private lateinit var frame: FrameLayout
    private lateinit var texture: TextureView
    private lateinit var overlay: Overlay
    private lateinit var info: TextView
    private lateinit var top: LinearLayout
    private lateinit var lensRow: LinearLayout
    private lateinit var zoomBar: ZoomBar
    private lateinit var manualRow: LinearLayout
    private lateinit var slider: SeekBar
    private lateinit var extraRow: LinearLayout
    /** What opens under the format button: shapes, sizes and rates. */
    private lateinit var panel: LinearLayout
    private lateinit var shapeRow: LinearLayout
    private lateinit var sizeRow: LinearLayout
    private lateinit var rateRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private lateinit var side: TextView
    private lateinit var qrChip: TextView

    private var mode = Mode.PHOTO
    private var front = false
    private var started = false
    /** Lens factor relative to the main camera: 0.5, 1, 3... */
    private var factor = 1f
    private var manual: Manual? = null
    /** The lens last asked for; the engine takes a while to get there. */
    private var lens: Lens? = null
    /** The row of shapes and sizes is open. */
    private var shaping = false
    private var saved: Uri? = null
    private var recordStart = 0L
    private var pausedAt = 0L
    private var counting = 0
    private var still = 0L

    private enum class Manual(val title: String) { ISO("ISO"), SHUTTER("S"), FOCUS("F"), KELVIN("K"), EV("EV") }

    // Panorama and long exposure, fed from the GL thread.
    private val joinLock = Any()
    private var pano = 0L
    private var stack = 0L
    private var stackEnd = 0L

    /** The only mode allowed, when another app asked for a picture. */
    protected open val only: Mode? get() = null

    private val lenses get() = engine.lenses.filter { it.front == front }

    // ------------------------------------------------------------- lifecycle

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = Settings(this)
        storage = Storage(this)
        sensors = getSystemService(SensorManager::class.java)
        layout()
        preview = Preview(texture) { runOnUiThread { restart() } }
        engine = Engine(this, preview, settings, storage, this)
        openedFor(intent)
        val wanted = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (wanted.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) requestPermissions(wanted, 1)
    }

    private fun openedFor(i: Intent?) {
        only?.let { mode = it }
        if (i?.action == MediaStore.INTENT_ACTION_VIDEO_CAMERA) mode = Mode.VIDEO
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        openedFor(i)
    }

    override fun onResume() {
        super.onResume()
        started = true
        down = null
        val gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        for (s in listOfNotNull(gravity, sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE))) {
            sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        }
        locate()
        restart()
        frame.post(ticker)
        ImproveService.watchers.add(moved)
        countWaiting()
        if (only == null) decoder.execute {
            later.tidy()
            // What was cut by the end of the app or of the battery.
            if (later.jobs().any { it.go && !it.done && !it.failed }) runOnUiThread { if (started) ImproveService.run(this) }
        }
    }

    override fun onPause() {
        started = false
        ImproveService.watchers.remove(moved)
        counting = 0
        cancelJoin()
        frame.removeCallbacks(ticker)
        sensors.unregisterListener(this)
        runCatching { getSystemService(LocationManager::class.java).removeUpdates(where) }
        engine.stop()
        super.onPause()
    }

    override fun onDestroy() {
        decoder.shutdown()
        engine.release()
        preview.release()
        sound.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, granted: IntArray) {
        when (code) { 1 -> restart(); 2 -> locate() }
    }

    private val where = LocationListener { engine.location = it }

    @SuppressLint("MissingPermission")
    private fun locate() {
        engine.location = null
        if (!settings.location ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val m = getSystemService(LocationManager::class.java)
        runCatching {
            engine.location = m.getLastKnownLocation(LocationManager.FUSED_PROVIDER)
            m.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 10_000, 5f, where)
        }.onFailure { Log.w(TAG, "location", it) }
    }

    /**
     * The logical camera changes lens by itself but offers neither 60 fps nor high speed,
     * and its manual controls and RAW belong to whichever lens is active. Those modes open
     * the physical camera.
     */
    private fun pickLens(): Lens? {
        val all = lenses
        val physical = all.filter { !it.logical && it.focal > 0 }
        val logical = all.firstOrNull { it.logical && it.zoom.lower < 1f } ?: all.firstOrNull { it.logical }
        val smooth = logical != null && when (mode) {
            Mode.PHOTO -> improve == 0
            Mode.LAPSE -> true
            Mode.VIDEO -> settings.fps(mode).let { f ->
                f == 0 || logical.sustains(logical.videoSize(settings), ratesAt(logical.videoSize(settings)).lastOrNull { it <= f } ?: 30)
            }
            else -> false
        }
        if (smooth) return logical
        val main = mainLens(physical) ?: return all.firstOrNull()
        if (mode == Mode.SLOW || mode == Mode.PANORAMA) return main
        val able = able()
        return able.filter { factorOf(it, main) <= factor + 0.05f }.maxByOrNull { factorOf(it, main) }
            ?: able.minByOrNull { factorOf(it, main) } ?: main
    }

    /**
     * The physical cameras the zoom can go through. Pro video keeps what was chosen: only the cameras
     * with that rate, and while recording only the one in use.
     */
    private fun able(): List<Lens> {
        val all = lenses.filter { !it.logical && it.focal > 0 }
        val video = engine.recorded
        val f = settings.fps(mode)
        return when {
            mode == Mode.PRO_VIDEO && video != null -> all.filter { it.id == lens?.id }
            video != null -> all.filter { it.sustains(video.size, video.fps) }
            mode == Mode.PRO_VIDEO && f != 0 -> all.filter { f in it.rates(it.videoSize(settings)) }
            else -> all
        }.ifEmpty { all }
    }

    private fun mainLens(physical: List<Lens>) = physical.minByOrNull { abs(it.equivalent - 24) }

    /** Zoom of a lens over the main one, rounded to the usual marks. */
    private fun factorOf(l: Lens, main: Lens): Float {
        if (main.equivalent == 0) return 1f
        val f = l.equivalent.toFloat() / main.equivalent
        return floatArrayOf(0.5f, 1f, 2f, 3f, 5f, 10f).firstOrNull { abs(f / it - 1) < 0.15f }
            ?: ((f * 10).roundToInt() / 10f)
    }

    private fun restart() {
        if (!started || !preview.ready || checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) return
        cancelJoin()
        val l = pickLens() ?: return onMessage(R.string.error_open)
        lens = l
        factor = factor.coerceIn(lowest, highest)
        applyZoom(l)
        // What was fixed at another rate may be impossible at this one.
        settings.iso = settings.iso?.coerceAtMost(engine.highestIso(l, mode))
        settings.exposure = settings.exposure?.coerceAtMost(engine.longest(l, mode))
        engine.improve = improve
        engine.start(mode, l)
        frame.removeCallbacks(unfocus)
        overlay.focus = null
        overlay.note = null
        overlay.light = null
        overlay.held = false
        overlay.page = null
        overlay.faces = emptyList()
        qrChip.visibility = View.GONE
        refresh()
    }

    private fun applyZoom(l: Lens) {
        val main = mainLens(lenses.filter { !it.logical })
        engine.zoom = if (l.logical || main == null) factor else (factor / factorOf(l, main)).coerceAtLeast(1f)
    }

    private val lowest: Float
        get() {
            if (front || mode == Mode.SLOW) return 1f
            if (lens?.logical == false && mode.video) {
                val main = mainLens(lenses.filter { !it.logical }) ?: return 1f
                return able().minOf { factorOf(it, main) }
            }
            return lenses.minOf { it.zoom.lower }.coerceAtMost(0.5f)
        }
    private val highest get() = if (front) 4f else 20f

    /** Changing lens reopens the camera, so while a finger moves ([done] false) it only crops. */
    private fun setFactor(f: Float, done: Boolean = true) {
        factor = f.coerceIn(lowest, highest)
        val l = pickLens() ?: return
        if (done && l.id != lens?.id) {
            if (!engine.recording) return restart()
            if (mode == Mode.VIDEO) {
                lens = l
                applyZoom(l)
                engine.switchTo(l)
                return showLenses()
            }
        }
        applyZoom(lens ?: l)
        engine.update()
        if (done) showLenses()
    }

    private fun choose(m: Mode) {
        if (only != null || engine.recording || joining || counting > 0) return
        mode = m
        manual = null
        shaping = false
        factor = factor.coerceAtLeast(lowest)
        if (m != Mode.PRO && m != Mode.PRO_VIDEO) settings.auto()
        restart()
    }

    // ---------------------------------------------------------------- layout

    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).roundToInt()

    private fun chip(text: String, on: Boolean = false, click: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(if (on) ACCENT else Color.WHITE)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minWidth = dp(48)
        minHeight = dp(40)
        background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(0x59000000) }
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        setOnClickListener { click() }
    }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }

    private fun scroll(r: LinearLayout) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        clipChildren = false
        clipToPadding = false
        addView(r, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun layout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setOnApplyWindowInsetsListener { v, i ->
                val s = i.getInsets(android.view.WindowInsets.Type.systemBars() or
                    android.view.WindowInsets.Type.displayCutout())
                v.setPadding(s.left, s.top, s.right, s.bottom)
                i
            }
        }
        top = row()
        root.addView(scroll(top), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        frame = FrameLayout(this)
        texture = TextureView(this)
        overlay = Overlay(this)
        frame.addView(texture)
        frame.addView(overlay)
        info = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        frame.addView(info, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        qrChip = chip("") {}.apply { visibility = View.GONE; maxWidth = dp(300) }
        frame.addView(qrChip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(72) })
        shapeRow = row()
        sizeRow = row()
        rateRow = row()
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            // Touches between the buttons must not reach the picture.
            isClickable = true
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(0xE620262E.toInt()) }
            addView(scroll(shapeRow))
            addView(scroll(sizeRow))
            addView(scroll(rateRow))
        }
        frame.addView(panel, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(4) })
        root.addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        frame.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) frame.post { fit() }
        }

        lensRow = row()
        extraRow = row()
        manualRow = row()
        modeRow = row()
        slider = SeekBar(this).apply {
            max = 1000
            visibility = View.GONE
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) slide(p / 1000f) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        zoomBar = ZoomBar(this, lensRow).apply { onZoom = { f, done -> setFactor(f, done) } }
        for (v in listOf(scroll(extraRow), zoomBar, scroll(manualRow))) {
            root.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        root.addView(slider, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)))

        val main = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply { cornerRadius = 28 * d; setColor(0xFF20262E.toInt()) }
            contentDescription = getString(R.string.gallery)
            setOnClickListener { view() }
        }
        main.addView(thumb, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.START or Gravity.CENTER_VERTICAL)
            .apply { marginStart = dp(32) })
        shutter = View(this).apply {
            contentDescription = getString(R.string.shutter)
            setOnClickListener { press() }
            setOnLongClickListener {
                if (mode == Mode.PHOTO) { engine.startBurst(); true } else false
            }
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) engine.endBurst()
                false
            }
        }
        main.addView(shutter, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
        side = chip("⟲") { sideAction() }.apply { textSize = 26f }
        main.addView(side, FrameLayout.LayoutParams(dp(64), dp(56), Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { marginEnd = dp(28) })
        root.addView(main, LinearLayout.LayoutParams(MATCH_PARENT, dp(92)))
        if (only == null) root.addView(scroll(modeRow), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)

        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(g: ScaleGestureDetector): Boolean {
                if (mode == Mode.PANORAMA) return true
                setFactor(factor * g.scaleFactor, false)
                zoomBar.show(factor)
                return true
            }

            override fun onScaleEnd(g: ScaleGestureDetector) {
                if (mode != Mode.PANORAMA) setFactor(factor)
            }
        })
        var tapped = false
        var x0 = 0f
        var y0 = 0f
        var ev0 = 0
        val slop = dp(16)
        val press = Runnable {
            tapped = false
            texture.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            tap(x0 / texture.width, y0 / texture.height, true)
        }
        texture.setOnTouchListener { v, e ->
            pinch.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (shaping) {
                    // Touching outside closes the panel, and nothing else.
                    tapped = false
                    shaping = false
                    refresh()
                } else {
                    tapped = true
                    x0 = e.x
                    y0 = e.y
                    ev0 = settings.ev
                    frame.postDelayed(press, 500)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    tapped = false
                    frame.removeCallbacks(press)
                }
                // After choosing where to focus, sliding up or down changes the brightness.
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.x - x0) > slop || abs(e.y - y0) > slop) frame.removeCallbacks(press)
                    if (tapped && overlay.focus != null && abs(e.y - y0) > slop && abs(e.y - y0) > abs(e.x - x0)) {
                        brightness(ev0, (y0 - e.y) / v.height)
                    }
                }
                MotionEvent.ACTION_CANCEL -> frame.removeCallbacks(press)
                MotionEvent.ACTION_UP -> if (tapped) {
                    frame.removeCallbacks(press)
                    val dx = e.x - x0
                    val dy = e.y - y0
                    if (abs(dx) < slop && abs(dy) < slop && e.eventTime - e.downTime < 400) {
                        tap(e.x / v.width, e.y / v.height)
                    } else if (abs(dx) > 5 * slop && abs(dx) > 2 * abs(dy)) {
                        Mode.entries.getOrNull(mode.ordinal + if (dx < 0) 1 else -1)?.let { choose(it) }
                    }
                }
            }
            true
        }
    }

    private val square get() = settings.square(mode)

    /** Sizes the preview to the aspect of the current mode. */
    private fun fit() {
        val a = if (square) 1f else engineAspect()
        val w = frame.width
        val h = frame.height
        if (w == 0 || h == 0) return
        val vw = minOf(w, (h / a).toInt())
        val p = FrameLayout.LayoutParams(vw, (vw * a).toInt(), Gravity.CENTER)
        texture.layoutParams = p
        overlay.layoutParams = FrameLayout.LayoutParams(p)
        preview.crop = if (square) 1f / engineAspect() else 1f
    }

    private fun engineAspect() = settings.aspect(mode)

    /** Focuses there. With [keep], focus and light stay fixed until the next tap. */
    private fun tap(x: Float, y: Float, keep: Boolean = false) {
        // A high speed recording under way cannot be told when to stop focusing.
        val hold = keep && !(engine.recording && rate > 60)
        if (overlay.held && !hold) settings.ev = 0
        overlay.held = false
        overlay.light = null
        val full = 0.5f + (y - 0.5f) * preview.crop
        overlay.focus = x to y
        overlay.focusColor = Color.WHITE
        overlay.note = null
        overlay.invalidate()
        engine.focusAt(x, full, hold)
        frame.removeCallbacks(unfocus)
        if (!hold) frame.postDelayed(unfocus, 5000)
    }

    private fun brightness(from: Int, move: Float) {
        val l = engine.lens ?: return
        settings.ev = (from + move * (l.evRange.upper - l.evRange.lower)).roundToInt().coerceIn(l.evRange.lower, l.evRange.upper)
        overlay.note = "EV %+.1f".format(settings.ev * l.evStep)
        overlay.light = settings.ev.toFloat() / l.evRange.upper.coerceAtLeast(1)
        overlay.invalidate()
        engine.update()
        frame.removeCallbacks(unfocus)
        if (!overlay.held) frame.postDelayed(unfocus, 5000)
    }

    private val unfocus = Runnable {
        overlay.focus = null
        overlay.note = null
        overlay.light = null
        if (mode != Mode.PRO && mode != Mode.PRO_VIDEO) settings.ev = 0
        overlay.invalidate()
        engine.focusAt(null, null)
    }

    // --------------------------------------------------------------- refresh

    private fun refresh() {
        fit()
        val recording = engine.recording
        val busy = recording || joining
        preview.look = if (mode in LOOKS) Look.entries[settings.look].v else Look.NONE.v
        val pro = mode == Mode.PRO || mode == Mode.PRO_VIDEO
        preview.peaking = pro && settings.peaking && settings.focus != null
        preview.zebra = pro && settings.zebra
        preview.falseColor = pro && settings.falseColor
        preview.onHistogram = if (pro && settings.histogram) { h ->
            overlay.histogram = h
            overlay.postInvalidate()
        } else null
        if (preview.onHistogram == null) overlay.histogram = null
        overlay.grid = settings.grid
        if (!settings.level) overlay.level = null
        watch()

        top.removeAllViews()
        // Also while recording: a light is wanted when it gets dark, not before.
        if (engine.lens?.flash == true && mode != Mode.NIGHT && !joining) {
            val names = if (mode.video) listOf(R.string.flash_off, R.string.flash_torch)
            else listOf(R.string.flash_off, R.string.flash_auto, R.string.flash_on, R.string.flash_torch)
            val at = if (mode.video) (if (settings.flash >= 2) 1 else 0) else settings.flash
            top.addView(chip("⚡ " + getString(names[at]), at > 0) {
                settings.flash = if (mode.video) (if (at == 0) 3 else 0) else (at + 1) % 4
                engine.update()
                refresh()
            })
        }
        if (!busy) {
            if (!mode.video) top.addView(chip(if (settings.timer == 0) "⏱" else "⏱ ${settings.timer}", settings.timer > 0) {
                settings.timer = when (settings.timer) { 0 -> 3; 3 -> 10; else -> 0 }
                refresh()
            })
            shapeName()?.let { name ->
                top.addView(chip(name) { shaping = !shaping; refresh() }.apply {
                    contentDescription = getString(R.string.format, name)
                    // Unlike the others it opens something: outlined, and filled while open.
                    if (shaping) setTextColor(Color.BLACK)
                    background = GradientDrawable().apply {
                        cornerRadius = 20 * d
                        setColor(if (shaping) ACCENT else 0x59000000)
                        setStroke(dp(1), if (shaping) ACCENT else 0xB3FFFFFF.toInt())
                    }
                })
            }
            if (mode == Mode.PHOTO && only == null) {
                val names = listOf(R.string.improve_off_short, R.string.improve_now_short, R.string.improve_later_short)
                top.addView(chip("✨ " + getString(names[improve]), improve != 0) {
                    settings.improve = (improve + 1) % 3
                    toast(getString(listOf(R.string.improve_off, R.string.improve_now, R.string.improve_later)[improve]))
                    // Only to show the progress: it works without it.
                    if (improve != 0 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
                    }
                    restart()
                })
            }
            if (mode == Mode.PRO) {
                top.addView(chip("RAW", settings.saveRaw) { settings.saveRaw = !settings.saveRaw; restart() })
                top.addView(chip("BKT ${settings.bracket}", settings.bracket > 1) {
                    settings.bracket = when (settings.bracket) { 1 -> 3; 3 -> 5; else -> 1 }
                    refresh()
                })
            }
            if (mode == Mode.PRO_VIDEO) {
                if (rate <= 60) top.addView(chip("HLG", settings.hlg) { settings.hlg = !settings.hlg; restart() })
            }
            if (mode == Mode.PRO_VIDEO) top.addView(chip(getString(R.string.flat), settings.flat) {
                settings.flat = !settings.flat
                engine.update()
                refresh()
            })
            top.addView(chip("⚙") { showSettings() }.apply { contentDescription = getString(R.string.settings) })
        } else if (recording && settings.telemetry) {
            top.addView(chip(getString(R.string.mark)) {
                engine.mark()
                toast(getString(R.string.marked))
            })
        }

        extraRow.removeAllViews()
        shapeRow.removeAllViews()
        sizeRow.removeAllViews()
        rateRow.removeAllViews()
        panel.visibility = if (!busy && shaping) View.VISIBLE else View.GONE
        if (!busy && shaping) shapes()
        if (!busy && mode == Mode.PHOTO && only == null && waiting > 0) {
            extraRow.addView(chip(resources.getQuantityString(R.plurals.improve_waiting, waiting, waiting), true) {
                startActivity(Intent(this, ImproveActivity::class.java))
            })
        }
        if (!busy) when (mode) {
            in LOOKS -> for (l in Look.entries) extraRow.addView(chip(getString(l.title), settings.look == l.ordinal) {
                settings.look = l.ordinal
                refresh()
            })
            Mode.LAPSE -> for (k in intArrayOf(5, 10, 30, 60, 120, 300)) extraRow.addView(chip("${k}x", settings.lapse == k) {
                settings.lapse = k
                restart()
            })
            Mode.LONG -> {
                extraRow.addView(chip(getString(R.string.long_lighten), settings.longLighten) { settings.longLighten = true; refresh() })
                extraRow.addView(chip(getString(R.string.long_average), !settings.longLighten) { settings.longLighten = false; refresh() })
                for (s in intArrayOf(2, 4, 10, 30, 60)) extraRow.addView(chip("$s s", settings.longSeconds == s) {
                    settings.longSeconds = s
                    refresh()
                })
            }
            else -> {}
        }

        manualRow.removeAllViews()
        if (pro) for (m in Manual.entries) {
            if (m == Manual.FOCUS && engine.lens?.minFocus == 0f) continue
            manualRow.addView(chip("${m.title} ${value(m)}", manual == m) {
                if (manual == m) {
                    set(m, null)
                    manual = null
                } else {
                    manual = m
                }
                refresh()
            })
        }
        slider.visibility = if (pro && manual != null) View.VISIBLE else View.GONE
        showLenses()

        if (modeRow.childCount == 0) for (m in Mode.entries) modeRow.addView(chip(getString(m.title)) { choose(m) })
        for (m in Mode.entries) (modeRow.getChildAt(m.ordinal) as TextView).apply {
            setTextColor(if (m == mode) ACCENT else Color.WHITE)
            alpha = if (busy) 0.3f else 1f
        }
        (modeRow.parent as? HorizontalScrollView)?.let { s ->
            s.post {
                val v = modeRow.getChildAt(mode.ordinal)
                s.smoothScrollTo(v.left - (s.width - v.width) / 2, 0)
            }
        }
        shutter.background = GradientDrawable().apply {
            cornerRadius = if (busy) 14 * d else 38 * d
            setColor(if (mode.video) 0xFFE5484D.toInt() else Color.WHITE)
            setStroke(dp(4), 0xFF8A929C.toInt())
        }
        side.text = if (!recording) "⟲" else if (engine.paused) "▶" else "❚❚"
        side.contentDescription = getString(
            if (!recording) R.string.switch_camera else if (engine.paused) R.string.resume else R.string.pause
        )
        overlay.invalidate()
    }

    private fun showLenses() {
        lensRow.removeAllViews()
        turnButtons(false)
        if (front || mode == Mode.PANORAMA) return
        val main = mainLens(lenses.filter { !it.logical }) ?: return
        // Slow motion stays in the main camera, the only one of the back that has it.
        val steps = if (mode == Mode.SLOW) listOf(1f) else able().map { factorOf(it, main) }.distinct().sorted()
        val at = steps.lastOrNull { it <= factor + 0.05f } ?: steps.first()
        for (f in steps) {
            lensRow.addView(chip(ZoomBar.label(if (f == at) factor else f), f == at) { setFactor(f) })
        }
        zoomBar.low = lowest
        zoomBar.high = highest
        zoomBar.stops = steps
        zoomBar.set(factor)
        turnButtons(false)
    }

    // ----------------------------------------------------------- shape and size

    private val ratios get() = listOf(0 to "4:3", 1 to "16:9", 3 to getString(R.string.ratio_full), 2 to "1:1")

    private fun heightName(h: Int) = when {
        h == 2160 -> "4K"
        h > 1080 -> "%.1fK".format(h * 16 / 9 / 1000f)
        else -> "${h}p"
    }

    private val videoHeight get() = lens?.videoHeight(settings) ?: settings.videoHeight

    /** What the lenses this mode can use are able to record at the chosen size. */
    private val rates: List<Int>
        get() = when (mode) {
            Mode.SLOW -> lens?.highSpeed(settings.slowSize)
            // Choosing one that only the main camera has goes to it.
            Mode.PRO_VIDEO -> lenses.filter { !it.logical }.flatMap { it.rates(it.videoSize(settings)) }.distinct().sorted()
            else -> lens?.let { ratesAt(it.videoSize(settings)) }
        } ?: emptyList()

    /** Plain video: the logical camera stops at 30, but asking for 60 opens a physical one. */
    private fun ratesAt(size: Size) = lenses.flatMap { it.rates(size) }.filter { it <= 60 }.distinct().sorted()

    /** The rate it will really record at: the chosen one, or the next one down that exists. */
    private val rate: Int
        get() {
            if (mode != Mode.SLOW) return lens?.rate(settings, mode) ?: 30
            return rates.lastOrNull { it <= settings.slowFps } ?: rates.firstOrNull() ?: 30
        }

    /** What the current mode takes, for its button, or null when there is nothing to choose. */
    private fun shapeName(): String? = when (mode) {
        Mode.PHOTO, Mode.PRO, Mode.NIGHT -> ratios.first { it.first == settings.ratio }.second
        Mode.VIDEO, Mode.PRO_VIDEO, Mode.LAPSE -> heightName(videoHeight) + " " +
            ratios.first { it.first == settings.videoRatio }.second + when {
                mode == Mode.LAPSE -> ""
                settings.fps(mode) == 0 -> " · " + getString(R.string.rate_auto)
                else -> " · $rate fps"
            }
        Mode.SLOW -> heightName(settings.slowHeight) + " · $rate fps"
        else -> null
    }

    /** Fills the panel with the shapes, sizes and rates of the current mode. */
    private fun shapes() {
        var row = shapeRow
        fun option(text: String, on: Boolean, set: () -> Unit) = row.addView(chip(text, on) {
            set()
            restart()
        })
        val l = lens ?: return
        when (mode) {
            Mode.PHOTO, Mode.PRO, Mode.NIGHT -> {
                for ((k, name) in ratios) option(name, settings.ratio == k) { settings.ratio = k }
                // Our own engine develops the whole sensor.
                if (mode == Mode.NIGHT || (mode == Mode.PHOTO && improve != 0)) return
                row = sizeRow
                for (i in 0..2) {
                    val s = l.photoSize(engineAspect(), settings.photoLimit(i))
                    val w = if (square) s.height else s.width
                    option("${(w * s.height / 1e6).roundToInt()} MP", settings.photoSize == i) { settings.photoSize = i }
                }
            }
            Mode.VIDEO, Mode.PRO_VIDEO, Mode.LAPSE -> {
                for ((k, name) in ratios) option(name, settings.videoRatio == k) { settings.videoRatio = k }
                row = sizeRow
                for (h in Settings.HEIGHTS.filter { l.records(settings.videoSize(it)) }) {
                    option(heightName(h), videoHeight == h) { settings.videoHeight = h }
                }
                if (mode == Mode.LAPSE) return
                row = rateRow
                val chosen = settings.fps(mode)
                option(getString(R.string.rate_auto), chosen == 0) { settings.setFps(mode, 0) }
                for (f in rates) option("$f fps", chosen != 0 && rate == f) { settings.setFps(mode, f) }
            }
            Mode.SLOW -> {
                row = sizeRow
                for (h in intArrayOf(1080, 720)) option(heightName(h), settings.slowHeight == h) { settings.slowHeight = h }
                row = rateRow
                for (f in rates) option("$f fps", rate == f) { settings.slowFps = f }
            }
            else -> {}
        }
    }

    // ---------------------------------------------------------------- manual

    private fun value(m: Manual): String = when (m) {
        Manual.ISO -> settings.iso?.toString()
        Manual.SHUTTER -> settings.exposure?.let { shutterText(it) }
        Manual.FOCUS -> settings.focus?.let { if (it < 0.05f) "∞" else "%.2f m".format(1 / it) }
        Manual.KELVIN -> settings.kelvin?.toString()
        Manual.EV -> "%+.1f".format(settings.ev * (engine.lens?.evStep ?: 0f)).takeIf { settings.ev != 0 }
    } ?: "A"

    private fun shutterText(ns: Long) =
        if (ns >= 300_000_000L) "%.1f s".format(ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"

    private fun set(m: Manual, t: Float?) {
        val l = engine.lens ?: return
        fun log(a: Double, b: Double) = exp(ln(a) + (ln(b) - ln(a)) * t!!)
        when (m) {
            Manual.ISO -> settings.iso = t?.let { log(l.iso.lower.toDouble(), engine.highestIso(l).toDouble()).roundToInt() }
            Manual.SHUTTER -> settings.exposure = t?.let {
                log(l.exposure.lower.toDouble().coerceAtLeast(20_000.0), engine.longest(l).toDouble()).toLong()
            }
            Manual.FOCUS -> settings.focus = t?.let { it * it * l.minFocus }
            Manual.KELVIN -> settings.kelvin = t?.let { (2000 + 8000 * it).roundToInt() / 50 * 50 }
            Manual.EV -> settings.ev = if (t == null) 0 else (l.evRange.lower + t * (l.evRange.upper - l.evRange.lower)).roundToInt()
        }
        engine.update()
    }

    private fun slide(t: Float) {
        val m = manual ?: return
        set(m, t)
        val at = Manual.entries.filter { it != Manual.FOCUS || engine.lens?.minFocus != 0f }.indexOf(m)
        (manualRow.getChildAt(at) as? TextView)?.text = "${m.title} ${value(m)}"
        preview.peaking = settings.peaking && settings.focus != null
    }

    // ---------------------------------------------------------------- action

    private fun press() {
        if (counting > 0) {
            counting = 0
            return
        }
        if (mode.video || joining || settings.timer == 0) return act()
        counting = settings.timer
        count()
    }

    private fun count() {
        overlay.countdown = counting
        overlay.invalidate()
        if (counting == 0) return
        frame.postDelayed({
            if (counting == 0) {
                overlay.countdown = 0
                overlay.invalidate()
            } else if (--counting == 0) {
                overlay.countdown = 0
                overlay.invalidate()
                act()
            } else {
                count()
            }
        }, 1000)
    }

    private fun act() {
        // The faintest there is: anything stronger shakes the picture.
        shutter.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
        when {
            mode.video -> engine.toggleRecording()
            mode == Mode.PANORAMA -> if (joining) finishPanorama() else startPanorama()
            mode == Mode.LONG -> if (joining) finishStack() else startStack()
            else -> engine.takePhoto()
        }
    }

    private fun sideAction() {
        if (engine.recording) return engine.pauseRecording().let { }
        if (joining) return
        front = !front
        factor = 1f
        if (lenses.isEmpty()) front = !front
        restart()
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_CAMERA) {
            if (e.repeatCount == 0) press()
            return true
        }
        return super.onKeyDown(code, e)
    }

    // ------------------------------------------------- panorama and long exposure

    private val joining get() = pano != 0L || stack != 0L

    private fun startPanorama() {
        val l = engine.lens ?: return
        val size = Size(720, 960)
        // The upright height is the long side of the sensor.
        val sensor = l.chars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return
        synchronized(joinLock) {
            pano = Native.panoCreate(size.width, size.height, l.focal * size.height / sensor.width * engine.zoom)
        }
        engine.locked = true
        engine.update()
        preview.grab = Preview.Grab(size, 120) { px, _ ->
            val w = synchronized(joinLock) { if (pano != 0L) Native.panoAdd(pano, px, size.width) else 0 }
            runOnUiThread { if (pano != 0L) info.text = if (w < 0) getString(R.string.pano_slow) else getString(R.string.pano_width, w) }
        }
        refresh()
    }

    private fun finishPanorama() {
        preview.grab = null
        engine.locked = false
        engine.update()
        val h = synchronized(joinLock) { pano.also { pano = 0 } }
        engine.save("PANO") {
            try {
                Native.panoFinish(h)?.let { Bitmap.createBitmap(it, 2, it[0], it[0], it[1], Bitmap.Config.ARGB_8888) }
            } finally {
                Native.panoDestroy(h)
            }
        }
        refresh()
    }

    private fun startStack() {
        val size = Size(1536, 2048)
        val lighten = settings.longLighten
        synchronized(joinLock) { stack = Native.stackCreate(size.width, size.height) }
        engine.locked = true
        engine.update()
        stackEnd = SystemClock.elapsedRealtime() + settings.longSeconds * 1000L
        preview.grab = Preview.Grab(size, 0) { px, _ ->
            synchronized(joinLock) { if (stack != 0L) Native.stackAdd(stack, px, size.width, lighten) }
            val left = stackEnd - SystemClock.elapsedRealtime()
            runOnUiThread {
                if (stack != 0L) {
                    info.text = "%.1f s".format(left.coerceAtLeast(0) / 1000f)
                    if (left <= 0) finishStack()
                }
            }
        }
        refresh()
    }

    private fun finishStack() {
        preview.grab = null
        engine.locked = false
        engine.update()
        val h = synchronized(joinLock) { stack.also { stack = 0 } }
        val lighten = settings.longLighten
        engine.save("LONG") {
            try {
                val b = Bitmap.createBitmap(1536, 2048, Bitmap.Config.ARGB_8888)
                b.takeIf { Native.stackFinish(h, b, lighten) }
            } finally {
                Native.stackDestroy(h)
            }
        }
        refresh()
    }

    private fun cancelJoin() {
        preview.grab = null
        synchronized(joinLock) {
            if (pano != 0L) Native.panoDestroy(pano)
            if (stack != 0L) Native.stackDestroy(stack)
            pano = 0
            stack = 0
        }
    }

    // ---------------------------------------------------- codes and pages, live

    private fun watch() {
        if (joining) return
        val size = Size(480, 640)
        preview.grab = when {
            mode == Mode.PHOTO && settings.qr && !front -> Preview.Grab(size, 500) { px, _ -> code(px, size) }
            mode == Mode.DOCUMENT -> Preview.Grab(size, 200) { px, _ ->
                val p = Native.findPage(px, size.width, size.height)
                p?.let { for (i in it.indices) it[i] /= if (i % 2 == 0) size.width.toFloat() else size.height.toFloat() }
                overlay.page = p
                overlay.postInvalidate()
            }
            else -> null
        }
    }

    private val reader = MultiFormatReader()
    private val decoder = Executors.newSingleThreadExecutor()
    @Volatile private var decoding = false

    private class Luma(val px: ByteArray, w: Int, h: Int) : LuminanceSource(w, h) {
        override fun getMatrix() = px
        override fun getRow(y: Int, row: ByteArray?): ByteArray {
            val r = if (row != null && row.size >= width) row else ByteArray(width)
            System.arraycopy(px, y * width, r, 0, width)
            return r
        }
    }

    private fun code(px: ByteBuffer, s: Size) {
        if (decoding) return
        decoding = true
        // Green is close enough to luma for a code.
        val l = ByteArray(s.width * s.height) { px.get(4 * it + 1) }
        runCatching { decoder.execute { decode(l, s) } }
    }

    private fun decode(l: ByteArray, s: Size) {
        val text = try {
            reader.decode(BinaryBitmap(HybridBinarizer(Luma(l, s.width, s.height)))).text
        } catch (_: NotFoundException) {
            null
        } catch (e: Exception) {
            Log.w(TAG, "code", e)
            null
        } finally {
            reader.reset()
            decoding = false
        }
        if (text != null) runOnUiThread { showCode(text) }
    }

    private val hideCode = Runnable { qrChip.visibility = View.GONE }

    /** Shows the whole content; nothing opens until the user taps it. */
    private fun showCode(text: String) {
        qrChip.text = text
        qrChip.visibility = View.VISIBLE
        qrChip.setOnClickListener {
            val u = Uri.parse(text)
            if (u.scheme == "https" || u.scheme == "http") {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, u)) }
            } else {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", text))
                toast(getString(R.string.copied))
            }
        }
        frame.removeCallbacks(hideCode)
        frame.postDelayed(hideCode, 4000)
    }

    // -------------------------------------------------------------- callbacks

    override fun onStatus(s: Engine.Status) = runOnUiThread {
        val l = engine.lens ?: return@runOnUiThread
        overlay.faces = if (mode == Mode.PHOTO || mode == Mode.PORTRAIT || mode == Mode.VIDEO)
            s.faces.map { Engine.uprightRect(l, it, engineAspect()) }.onEach {
                it.top = 0.5f + (it.top - 0.5f) / preview.crop
                it.bottom = 0.5f + (it.bottom - 0.5f) / preview.crop
            } else emptyList()
        overlay.invalidate()
        if (!joining && !engine.recording) {
            val pro = mode == Mode.PRO || mode == Mode.PRO_VIDEO
            info.text = when {
                pro -> "ISO ${s.iso}  ${shutterText(s.exposure)}  " + (if (s.focus < 0.05f) "∞" else "%.2f m".format(1 / s.focus)) +
                    "  %.0f fps  cam %s".format(s.fps, s.physical ?: l.id)
                mode == Mode.NIGHT -> getString(if (engine.steady) R.string.night_tripod else R.string.night_hand)
                else -> ""
            }
        }
    }

    override fun onFocus(state: Int) = runOnUiThread {
        overlay.focusColor = when (state) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> 0xFF5CD65C.toInt()
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> 0xFFE5484D.toInt()
            else -> Color.WHITE
        }
        overlay.invalidate()
    }

    override fun onHeld() = runOnUiThread {
        if (overlay.focus == null) return@runOnUiThread
        overlay.held = true
        overlay.note = null
        overlay.light = settings.ev.toFloat() / (lens?.evRange?.upper ?: 1).coerceAtLeast(1)
        overlay.invalidate()
    }

    override fun onSaved(uri: Uri, thumb: Bitmap?) = runOnUiThread {
        saved = uri
        if (thumb != null) this.thumb.setImageBitmap(thumb)
    }

    override fun onShutter() = runOnUiThread {
        if (settings.sound && !engine.recording) sound.play(MediaActionSound.SHUTTER_CLICK)
        overlay.animate().alpha(0.2f).setDuration(40).withEndAction { overlay.animate().alpha(1f).setDuration(80) }
    }

    override fun onBusy(jobs: Int) = runOnUiThread { thumb.alpha = if (jobs > 0) 0.5f else 1f }

    override fun onLater() = runOnUiThread {
        if (improve == 1 && started) ImproveService.run(this)
        countWaiting()
    }

    /** Photos not improved yet. */
    private var waiting = 0
    private val moved = { countWaiting() }

    private fun countWaiting() {
        if (decoder.isShutdown) return
        runCatching {
            decoder.execute {
                val n = later.waiting().size
                runOnUiThread { if (n != waiting) { waiting = n; refresh() } }
            }
        }
    }

    override fun onMessage(text: Int, detail: String?) = runOnUiThread {
        Log.w(TAG, "message: ${resources.getResourceEntryName(text)} $detail")
        toast(getString(text) + if (detail != null) " ($detail)" else "")
    }

    override fun onRecording(active: Boolean) = runOnUiThread {
        val now = SystemClock.elapsedRealtime()
        if (active && recordStart == 0L) recordStart = now
        if (active && engine.paused) pausedAt = now
        if (active && !engine.paused && pausedAt != 0L) {
            recordStart += now - pausedAt
            pausedAt = 0
        }
        if (!active) {
            recordStart = 0
            pausedAt = 0
            overlay.audio = -1f
            info.text = ""
        }
        if (settings.sound && !active) sound.play(MediaActionSound.STOP_VIDEO_RECORDING)
        refresh()
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (engine.recording && recordStart != 0L) {
                val s = ((if (pausedAt != 0L) pausedAt else SystemClock.elapsedRealtime()) - recordStart) / 1000
                info.text = "● %02d:%02d".format(s / 60, s % 60)
                if (mode == Mode.VIDEO || mode == Mode.PRO_VIDEO) overlay.audio = engine.amplitude() / 32767f
                overlay.invalidate()
            }
            frame.postDelayed(this, 200)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun view() {
        val u = saved
        val i = if (u != null) Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        else Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY)
        runCatching { startActivity(i) }.onFailure { onMessage(R.string.no_gallery) }
    }

    // --------------------------------------------------------------- sensors

    /** Smoothed gravity, and when it was last updated. */
    private var down: FloatArray? = null
    private var downAt = 0L

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val moving = abs(e.values[0]) + abs(e.values[1]) + abs(e.values[2]) > 0.02f
            val now = SystemClock.elapsedRealtime()
            if (moving || still == 0L) still = now
            engine.steady = now - still > 1500
            return
        }
        // A hand is never still: without this the level trembles.
        val g = down ?: e.values.copyOf(3).also { down = it }
        val k = 1 - exp(-(e.timestamp - downAt).coerceIn(0, 1_000_000_000) / LEVEL_NS)
        downAt = e.timestamp
        for (i in 0..2) g[i] += (e.values[i] - g[i]) * k
        val (x, y, z) = g
        // Pointing down at a table or up at the sky there is still a side that hangs lower. Only
        // within some 10 degrees of flat is it a guess, and then the last one holds.
        if (hypot(x, y) < 1.7f) {
            overlay.level = null
            return
        }
        // Clockwise turn of the phone from portrait.
        val turn = (Math.toDegrees(atan2(-x.toDouble(), y.toDouble())) + 360) % 360
        val near = ((turn + 45) / 90).toInt() % 4 * 90
        val off = abs(((turn - near + 540) % 360) - 180)
        if (off < 35 && !engine.recording && engine.rotation != near) {
            engine.rotation = near
            turnButtons(true)
        }
        if (abs(z) > 9f) {
            overlay.level = null
        } else if (settings.level) {
            val nearest = (turn / 90).roundToInt() * 90
            val a = (nearest - turn).toFloat() + if (nearest % 180 == 90) 90f else 0f
            if (abs(a - (overlay.level ?: -1f)) > 0.05f) {
                overlay.level = a
                overlay.invalidate()
            }
        }
    }

    /** The screen stays in portrait: what fits turns in its place, to be read with the phone on its side. */
    private fun turnButtons(smooth: Boolean) {
        val to = ((540 - engine.rotation) % 360 - 180).toFloat()
        val all = listOf<View>(thumb, side) + listOf(top, lensRow).flatMap { r -> (0 until r.childCount).map { r.getChildAt(it) } }
        for (v in all) {
            // A long label would run over the ones next to it.
            val a = if (v is TextView && v.text.length > 6) 0f else to
            v.animate().cancel()
            if (!smooth) v.rotation = a
            else v.animate().rotationBy(((a - v.rotation) % 360 + 540) % 360 - 180).setDuration(200).start()
        }
    }

    override fun onAccuracyChanged(s: Sensor, a: Int) {}

    // -------------------------------------------------------------- settings

    private fun showSettings() = SettingsScreen(this, settings, engine.lens?.torchLevels ?: 1, { on ->
        if (on) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION), 2) else locate()
    }) { restart() }.show()

    companion object {
        private const val TAG = "CtwoCamera"
        private const val ACCENT = 0xFFFFC24B.toInt()
        private const val LEVEL_NS = 250_000_000f
        private val LOOKS = setOf(Mode.PHOTO, Mode.PORTRAIT)
    }
}
