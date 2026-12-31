/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.location.Location
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Owns the camera. Everything named "...OnCam" runs on the camera thread. */
class Engine(
    private val context: Context,
    private val preview: Preview,
    private val settings: Settings,
    private val storage: Storage,
    private val listener: Listener,
) {
    /** Callbacks arrive on the camera or worker threads. */
    interface Listener {
        fun onStatus(s: Status)
        fun onFocus(state: Int)
        /** Focus and exposure are now fixed where [focusAt] asked. */
        fun onHeld()
        fun onSaved(uri: Uri, thumb: Bitmap?)
        fun onShutter()
        fun onBusy(jobs: Int)
        /** A photo that can be improved is ready. */
        fun onLater()
        fun onMessage(text: Int, detail: String? = null)
        fun onRecording(active: Boolean)
    }

    data class Status(
        val iso: Int, val exposure: Long, val focus: Float, val faces: List<Rect>, val physical: String?,
        val fps: Float,
    )

    private val cm = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val cam = Handler(thread.looper)
    private val io = Executors.newSingleThreadExecutor()
    private val develop = Executors.newSingleThreadExecutor()
    private val disk = Executors.newSingleThreadExecutor()
    private val writing = AtomicInteger()
    private val later = Later(context)
    private val jobs = AtomicInteger()

    val lenses: List<Lens> = Lens.all(cm)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var generation = 0
    private var surface: Surface? = null
    private var jpeg: ImageReader? = null
    private var raw: ImageReader? = null
    private var recorder: Recorder? = null

    @Volatile var lens: Lens? = null
        private set
    @Volatile var mode = Mode.PHOTO
        private set
    @Volatile var zoom = 1f
    /** As [Settings.improve]. Set before [start]. */
    @Volatile var improve = 0
    /** Rotation of the phone, in degrees clockwise from portrait. */
    @Volatile var rotation = 0
    @Volatile var location: Location? = null
    /** Holds exposure and white balance, for pictures joined from many frames. */
    @Volatile var locked = false
    /** Set by the UI from the gyroscope: the phone rests on something. */
    @Volatile var steady = false

    private var iso = 400
    private var exposure = 10_000_000L
    private var boost = 100
    private var aeState = 0
    private var afState = 0
    private var focusArea: Array<MeteringRectangle>? = null
    /** Exposure stays where it was when the chosen point was in focus. */
    private var held = false

    /**
     * Values held for a high speed recording. Its session starts the metering again, so a lock would
     * freeze the wrong exposure: the values themselves are carried over.
     */
    private class Fixed(var light: Double, val exposure: Long, val ev: Int, val focus: Float)
    private var fixed: Fixed? = null

    /** Mean brightness of the preview, while [meter] is on. */
    @Volatile private var luma = 0f
    private val meter = Preview.Grab(Size(48, 64), 0) { px, _ ->
        var sum = 0
        for (i in 0 until 48 * 64) sum += px.get(4 * i + 1).toInt() and 255
        luma = sum / (48f * 64)
    }
    private var distance = 0f
    private var lastFrame = 0L
    private var fps = 0f
    private var statusCount = 0
    private var pendingShot: Runnable? = null
    private var holding = false
    /** The high speed session exists only while recording: the HAL rejects it with just the preview. */
    private var fast = false

    val recording get() = recorder?.active == true
    val paused get() = recorder?.paused == true

    // ------------------------------------------------------------- lifecycle

    fun start(mode: Mode, lens: Lens) = cam.post {
        if (recorder?.active == true) return@post
        closeOnCam()
        this.mode = mode
        this.lens = lens
        openOnCam(lens)
    }

    /** What is being recorded, or null. */
    val recorded get() = recorder?.takeIf { it.active }?.spec

    /**
     * Goes on recording the same file with another camera. The picture stays still while it opens;
     * the sound does not stop.
     */
    fun switchTo(l: Lens) = cam.post {
        val r = recorder?.takeIf { it.active && !it.spec.highSpeed } ?: return@post
        if (l.id == lens?.id || !l.sustains(r.spec.size, r.spec.fps)) return@post
        generation++
        focusArea = null
        letGoOnCam()
        shot?.abort()
        shot = null
        runCatching { session?.close() }
        session = null
        device?.close()
        device = null
        jpeg?.close()
        jpeg = null
        surface?.release()
        surface = null
        lastFrame = 0
        lens = l
        openOnCam(l)
    }

    fun stop() = cam.post { closeOnCam() }

    fun release() {
        // Pending saves finish on their own threads.
        cam.post {
            closeOnCam()
            io.shutdown()
            develop.shutdown()
            disk.shutdown()
        }
        thread.quitSafely()
    }

    @SuppressLint("MissingPermission")
    private fun openOnCam(l: Lens) {
        val gen = ++generation
        try {
            cm.openCamera(l.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (gen != generation) return d.close()
                    device = d
                    try {
                        sessionOnCam(d, l)
                    } catch (e: Exception) {
                        fail(R.string.error_session, e)
                    }
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (gen == generation) closeOnCam()
                }

                override fun onError(d: CameraDevice, e: Int) {
                    d.close()
                    if (gen == generation) {
                        closeOnCam()
                        listener.onMessage(R.string.error_open, "$e")
                    }
                }
            }, cam)
        } catch (e: Exception) {
            fail(R.string.error_open, e)
        }
    }

    private fun fail(text: Int, e: Exception) {
        Log.e(TAG, "mode $mode, camera ${lens?.id}", e)
        listener.onMessage(text, e.message)
    }

    private fun closeOnCam() {
        generation++
        pendingShot?.let { cam.removeCallbacks(it) }
        pendingShot = null
        holding = false
        focusArea = null
        letGoOnCam()
        locked = false
        stopRecordingOnCam()
        fast = false
        shot?.abort()
        shot = null
        laterShot?.finish()
        laterShot = null
        runCatching { session?.close() }
        session = null
        device?.close()
        device = null
        recorder?.release()
        recorder = null
        jpeg?.close()
        jpeg = null
        // Queued DNG files and bursts still read from this one.
        raw?.let { r -> io.execute { disk.execute { r.close() } } }
        raw = null
        pairs.clear()
        surface?.release()
        surface = null
        lastFrame = 0
        fps = 0f
    }

    /** The high speed video that recording would start. Until then the preview runs in a normal session. */
    private var upcoming: Recorder.Spec? = null

    /** What the current mode records, or null. */
    private fun videoSpec(l: Lens, mode: Mode = this.mode): Recorder.Spec? = when (mode) {
        Mode.SLOW -> {
            val s = settings.slowSize
            l.highSpeed(s).lastOrNull { it <= settings.slowFps }?.let { Recorder.Spec(s, it, highSpeed = true, slow = true) }
        }
        Mode.LAPSE -> Recorder.Spec(l.videoSize(settings), 30, lapse = settings.lapse)
        Mode.VIDEO, Mode.PRO_VIDEO -> {
            val s = l.videoSize(settings)
            val rate = l.rate(settings, mode)
            Recorder.Spec(s, rate, highSpeed = rate > 60, hlg = settings.hlg && l.tenBit && rate <= 60)
        }
        else -> null
    }

    private fun previewAspect() = settings.aspect(mode)

    private fun sessionOnCam(d: CameraDevice, l: Lens) {
        // Set when only the camera changes, see [switchTo].
        val going = recorder?.takeIf { it.active }
        val wanted = going?.spec ?: videoSpec(l)
        if (mode == Mode.SLOW && wanted == null) return listener.onMessage(R.string.error_unsupported)
        val spec = wanted?.takeIf { !it.highSpeed || fast }
        upcoming = wanted?.takeIf { spec == null }
        val size = if (wanted?.highSpeed == true) wanted.size else l.previewSize(previewAspect())
        val view = preview.surface(size) ?: return
        surface = view
        val outputs = mutableListOf(OutputConfiguration(view).apply {
            // Some devices do not mix SDR and HLG streams in one session.
            if (spec?.hlg == true && l.hlgAlone) dynamicRangeProfile = DynamicRangeProfiles.HLG10
        })
        if (spec != null) {
            val r = going ?: Recorder(context, spec, settings, storage)
            recorder = r
            outputs.add(OutputConfiguration(r.surface).apply {
                if (spec.hlg) dynamicRangeProfile = DynamicRangeProfiles.HLG10
            })
        }
        val own = usesRaw(l)
        val wantsJpeg = when (mode) {
            Mode.PHOTO, Mode.PRO, Mode.PORTRAIT, Mode.DOCUMENT -> true
            Mode.VIDEO, Mode.PRO_VIDEO -> spec != null && spec.fps <= 30 && !spec.hlg
            else -> false
        }
        if (wantsJpeg) {
            val limit = if (mode == Mode.PORTRAIT) l.bokeh else if (spec != null) Size(3840, 2160)
            else if (mode == Mode.DOCUMENT || own) null else settings.photoLimit()
            val s = l.photoSize(if (mode == Mode.DOCUMENT) 4f / 3 else previewAspect(), limit)
            jpeg = ImageReader.newInstance(s.width, s.height, ImageFormat.JPEG, 6).also {
                it.setOnImageAvailableListener({ r -> onJpeg(r) }, cam)
                outputs.add(OutputConfiguration(it.surface))
            }
        }
        if (own || (mode == Mode.PRO && l.raw && settings.saveRaw)) {
            l.rawSize()?.let { s ->
                raw = ImageReader.newInstance(s.width, s.height, ImageFormat.RAW_SENSOR, if (mode == Mode.PHOTO) LATER_FRAMES + 2 else 6).also {
                    it.setOnImageAvailableListener({ r -> onRaw(r) }, cam)
                    outputs.add(OutputConfiguration(it.surface))
                }
            }
        }
        val gen = generation
        val type = if (spec?.highSpeed == true) SessionConfiguration.SESSION_HIGH_SPEED
        else SessionConfiguration.SESSION_REGULAR
        val config = SessionConfiguration(type, outputs, { cam.post(it) }, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != generation) return s.close()
                session = s
                if (fast) recordOnCam() else repeatOnCam()
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (gen != generation) return
                listener.onMessage(R.string.error_session)
                if (fast) return start(mode, l).let { }
                if (spec?.hlg == true) {
                    settings.hlg = false
                    start(mode, l)
                }
            }
        })
        if (spec?.highSpeed != true) {
            // Stream-size-like keys must be the same in the first and later requests.
            requestOnCam(if (spec != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                ?.let { config.sessionParameters = it.build() }
        }
        d.createCaptureSession(config)
    }

    /** Photos developed here instead of by the camera: night, and photo when chosen. */
    private fun usesRaw(l: Lens) = l.raw && !l.logical && (mode == Mode.NIGHT || (mode == Mode.PHOTO && improve != 0))

    // -------------------------------------------------------------- requests

    private fun requestOnCam(template: Int): CaptureRequest.Builder? {
        val d = device ?: return null
        val l = lens ?: return null
        val b = d.createCaptureRequest(template)
        val video = recorder?.spec
        if (video?.highSpeed == true) {
            // At 120 and 240 this HAL takes no face detection nor stabilization.
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(video.fps, video.fps))
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            focusArea?.let {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, it)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, it)
            }
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, settings.ev.coerceIn(l.evRange.lower, l.evRange.upper))
            if (l.zoom.upper > 1f) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(l.zoom.lower, l.zoom.upper))
            flashOnCam(b, l)
            fixed?.let { fixedOnCam(b, l, it, video.fps) }
            if (manualMode()) manualOnCam(b, l, video.fps)
            if (mode == Mode.PRO_VIDEO && settings.flat) {
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                b.set(CaptureRequest.TONEMAP_CURVE, FLAT)
            }
            return b
        }
        b.set(CaptureRequest.CONTROL_AF_MODE, when {
            focusArea != null -> CaptureRequest.CONTROL_AF_MODE_AUTO
            video != null -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            else -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        })
        focusArea?.let {
            b.set(CaptureRequest.CONTROL_AF_REGIONS, it)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, it)
        }
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, settings.ev.coerceIn(l.evRange.lower, l.evRange.upper))
        if (l.zoom.upper > 1f) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(l.zoom.lower, l.zoom.upper))
        val rate = video?.fps ?: if (upcoming != null && l.fpsRange(60, true) != null) 60 else 30
        l.fpsRange(rate, fixed = video != null || upcoming != null)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (l.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (mode.video && settings.stabilization == Settings.STILL) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (video != null && video.lapse == 1 && settings.stabilization in l.stabilization) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, settings.stabilization)
        }
        if (mode == Mode.PORTRAIT && l.bokeh != null) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_EXTENDED_SCENE_MODE)
            b.set(CaptureRequest.CONTROL_EXTENDED_SCENE_MODE,
                CameraMetadata.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS)
        }
        b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        if (raw != null) {
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        if (locked || held) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        if (locked) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        flashOnCam(b, l)
        if (upcoming != null) fixed?.let { fixedOnCam(b, l, it, rate) }
        if (manualMode()) manualOnCam(b, l, rate)
        if (mode == Mode.PRO_VIDEO && settings.flat) {
            b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, FLAT)
        }
        return b
    }

    private fun manualMode() = mode == Mode.PRO || mode == Mode.PRO_VIDEO

    private fun flashOnCam(b: CaptureRequest.Builder, l: Lens) {
        if (!l.flash) return
        val torch = settings.flash == 3 || (mode.video && settings.flash == 2)
        when {
            torch -> {
                b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                if (l.torchLevels > 1) b.set(CaptureRequest.FLASH_STRENGTH_LEVEL, settings.torch.coerceIn(1, l.torchLevels))
            }
            mode.video || usesRaw(l) -> {}
            settings.flash == 1 -> b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
            settings.flash == 2 -> b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
        }
    }

    private fun manualOnCam(b: CaptureRequest.Builder, l: Lens, rate: Int) {
        val i = settings.iso
        val e = settings.exposure
        if (i != null || e != null) {
            // Only one fixed: the other keeps the brightness the automatic exposure had.
            val total = iso.toDouble() * exposure
            val exp = (e ?: (total / i!!).toLong()).coerceIn(l.exposure.lower, longest(l))
            exposureOnCam(b, l, i ?: (total / exp).toInt(), exp, 1_000_000_000L / rate)
        }
        settings.focus?.let { focusOnCam(b, l, it) }
        settings.kelvin?.let { k ->
            val g = gains(l, k)
            if (g != null) {
                val m = colorMatrix(l, g[0] / g[2])
                val t = ColorSpaceTransform(IntArray(18) { if (it % 2 == 0) (m[it / 2] * 1024).roundToInt() else 1024 })
                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[1], g[2]))
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, t)
            }
        }
    }

    private fun fixedOnCam(b: CaptureRequest.Builder, l: Lens, f: Fixed, rate: Int) {
        val light = f.light * 2.0.pow(((settings.ev - f.ev) * l.evStep).toDouble())
        val exp = min(f.exposure, longest(l))
        exposureOnCam(b, l, (light / exp).toInt(), exp, 1_000_000_000L / rate)
        focusOnCam(b, l, f.focus)
    }

    /**
     * Fixed values lose the brightening of the shadows that comes with the automatic exposure. Before
     * a high speed recording, looks for the values that bring the picture back to what was locked.
     */
    private fun matchOnCam() {
        luma = 0f
        preview.grab = meter
        cam.postDelayed({
            if (held && luma > 0) {
                fixed = Fixed(iso.toDouble() * exposure, exposure, settings.ev, distance)
                repeatOnCam()
                matchOnCam(fixed, luma, 4)
            }
        }, 150)
    }

    private fun matchOnCam(f: Fixed?, goal: Float, left: Int) {
        cam.postDelayed({
            val l = lens
            val on = f != null && f === fixed && l != null && !fast && settings.ev == f.ev
            if (on) {
                val off = (goal / luma.coerceAtLeast(1f)).toDouble().pow(1 / TONE).coerceIn(0.5, 4.0)
                f!!.light = min(f.light * off, longest(l!!).toDouble() * highestIso(l))
                repeatOnCam()
            }
            if (on && left > 1) matchOnCam(f, goal, left - 1) else if (preview.grab === meter) preview.grab = null
        }, 200)
    }

    /** At 120 and 240 the main camera of ctwo silently stops at ISO 6400, whatever the request says. */
    fun highestIso(l: Lens, mode: Mode = this.mode) =
        if (videoSpec(l, mode)?.highSpeed == true) min(l.iso.upper, FAST_ISO) else l.iso.upper

    private fun focusOnCam(b: CaptureRequest.Builder, l: Lens, distance: Float) {
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, distance.coerceIn(0f, l.minFocus))
    }

    /**
     * The longest exposure that keeps the frame rate of a mode. It has to leave the sensor some time
     * between frames: the automatic exposure of the camera never goes over this either.
     */
    fun longest(l: Lens, mode: Mode = this.mode) =
        videoSpec(l, mode)?.let { min(l.exposure.upper, 1_000_000_000L / it.fps - BLANKING) } ?: l.exposure.upper

    /**
     * How bright a high speed recording will be over the preview before it, which has more time per
     * frame. Measured on the main camera of ctwo: in the dark the automatic exposure of the
     * preview adds some gain it does not report. At 120 and 240 there is none, and it stops at ISO 6400. With manual
     * values, and on the front camera, both look the same.
     */
    private fun recordedLight(l: Lens): Float {
        if (upcoming == null || fast || l.front || fixed != null) return 1f
        if (manualMode() && (settings.iso != null || settings.exposure != null)) return 1f
        val now = iso.toDouble() * exposure
        val most = longest(l).toDouble() * highestIso(l)
        // The automatic exposure makes up for the gain while it can; locked values cannot.
        // Nothing in good light, and all of it five stops below.
        val hidden = 1 - HIDDEN * (log2(now / GOOD_LIGHT) / 5).coerceIn(0.0, 1.0)
        return min(1.0, (if (held) min(now, most) else most) * hidden / now).pow(TONE).toFloat()
    }

    private fun exposureOnCam(b: CaptureRequest.Builder, l: Lens, iso: Int, exp: Long, minFrame: Long) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(l.iso.lower, highestIso(l)))
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp.coerceIn(l.exposure.lower, l.exposure.upper))
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, minFrame))
    }

    private fun gains(l: Lens, kelvin: Int): FloatArray? {
        fun m(k: CameraCharacteristics.Key<ColorSpaceTransform>): DoubleArray? {
            val t = l.chars.get(k) ?: return null
            return DoubleArray(9) { t.getElement(it % 3, it / 3).toDouble() }
        }
        val a = m(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return null
        val b = m(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2) ?: a
        val ta = WhiteBalance.illuminant(l.chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21)
        val tb = WhiteBalance.illuminant(l.chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 21)
        return WhiteBalance.gains(kelvin, a, ta, b, tb)
    }

    private val updating = AtomicBoolean()

    /**
     * Applies the current settings to the running preview. A slider moves faster than the camera:
     * requests in between are skipped, or they would pile up and the picture would trail the finger.
     */
    fun update() {
        if (updating.compareAndSet(false, true)) cam.postDelayed({
            updating.set(false)
            repeatOnCam()
        }, 16)
    }

    private fun repeatOnCam() {
        val s = session ?: return
        try {
            val b = requestOnCam(if (recorder != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                ?: return
            b.addTarget(surface ?: return)
            recorder?.takeIf { (it.active || it.ready && it.spec.highSpeed) && !it.ending && it.spec.lapse == 1 }?.let { b.addTarget(it.surface) }
            if (s is CameraConstrainedHighSpeedCaptureSession) {
                s.setRepeatingBurst(s.createHighSpeedRequestList(b.build()), results, cam)
            } else {
                s.setRepeatingRequest(b.build(), results, cam)
            }
        } catch (e: Exception) {
            fail(R.string.error_session, e)
        }
    }

    private val results = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
            // High speed results come from a session inside ours.
            if (s !== session && session !is CameraConstrainedHighSpeedCaptureSession) return
            r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso = it }
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exposure = it }
            r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)?.let { boost = it }
            val af = r.get(CaptureResult.CONTROL_AF_STATE) ?: 0
            if (af != afState) {
                afState = af
                listener.onFocus(af)
            }
            aeState = r.get(CaptureResult.CONTROL_AE_STATE) ?: 0
            lens?.let { preview.light = recordedLight(it) }
            distance = r.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
            recorder?.telemetry?.frame(r)
            r.get(CaptureResult.SENSOR_TIMESTAMP)?.let { t ->
                if (lastFrame != 0L && t > lastFrame) fps = fps * 0.9f + 0.1f * (1e9f / (t - lastFrame))
                lastFrame = t
            }
            // The preview runs at 30 or more; the UI needs far less.
            if (statusCount++ % 5 == 0) {
                val faces = r.get(CaptureResult.STATISTICS_FACES)?.map { it.bounds } ?: emptyList()
                listener.onStatus(Status(iso, exposure, r.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f, faces,
                    r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID), fps))
            }
        }
    }

    private fun letGoOnCam() {
        held = false
        fixed = null
        cam.removeCallbacks(hold)
    }

    private var holdSince = 0L

    /** Fixes the exposure once the lens stopped and the metering settled. */
    private val hold = object : Runnable {
        override fun run() {
            val waited = SystemClock.elapsedRealtime() - holdSince
            val sharp = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            val metered = aeState != CaptureResult.CONTROL_AE_STATE_SEARCHING
            if (waited < 300 || (waited < 2500 && !(sharp && metered))) {
                cam.postDelayed(this, 50)
                return
            }
            held = true
            repeatOnCam()
            listener.onHeld()
            if (upcoming != null) matchOnCam()
        }
    }

    /**
     * x, y: position in the upright picture, 0..1. Null returns to continuous focus.
     * With [keep], focus and exposure stay fixed until the next call.
     */
    fun focusAt(x: Float?, y: Float?, keep: Boolean = false) = cam.post {
        val s = session ?: return@post
        val l = lens ?: return@post
        letGoOnCam()
        if (x == null || y == null) {
            if (focusArea == null) return@post
            focusArea = null
            repeatOnCam()
            return@post
        }
        focusArea = arrayOf(MeteringRectangle(sensorRect(l, x, y, 0.07f, previewAspect()), MeteringRectangle.METERING_WEIGHT_MAX))
        repeatOnCam()
        if (s is CameraConstrainedHighSpeedCaptureSession) return@post
        try {
            val b = requestOnCam(if (recorder != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                ?: return@post
            b.addTarget(surface ?: return@post)
            recorder?.takeIf { it.active }?.let { b.addTarget(it.surface) }
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), results, cam)
            if (keep) {
                holdSince = SystemClock.elapsedRealtime()
                cam.post(hold)
            }
        } catch (e: Exception) {
            Log.w(TAG, "focus", e)
        }
    }

    // --------------------------------------------------------------- picture

    private fun jpegRotation(l: Lens) =
        if (l.front) (l.orientation - rotation + 360) % 360 else (l.orientation + rotation) % 360

    fun takePhoto() = cam.post {
        ImproveService.lastShot = SystemClock.elapsedRealtime()
        photoOnCam()
    }

    /** Keeps shooting until [endBurst]. */
    fun startBurst() = cam.post {
        if (jpeg == null || recording || holding) return@post
        holding = true
        repeat(2) { jpegShotOnCam() }
    }

    fun endBurst() = cam.post { holding = false }

    private fun photoOnCam() {
        val l = lens ?: return
        if (session == null) return
        when {
            mode == Mode.NIGHT && usesRaw(l) && raw != null -> burstShotOnCam(l)
            jpeg == null -> listener.onMessage(R.string.error_unsupported)
            // The flash needs a metering flash first.
            !recording && !mode.video && l.flash && settings.iso == null && settings.exposure == null &&
                (settings.flash == 2 || (settings.flash == 1 && aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)) ->
                precaptureOnCam()
            usesRaw(l) && raw != null && !recording && settings.flash != 2 -> laterShotOnCam(l)
            else -> jpegShotOnCam()
        }
    }

    private fun precaptureOnCam() {
        val s = session ?: return
        if (pendingShot != null) return
        try {
            val b = requestOnCam(CameraDevice.TEMPLATE_PREVIEW) ?: return
            b.addTarget(surface ?: return)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            s.capture(b.build(), results, cam)
        } catch (e: Exception) {
            return fail(R.string.error_capture, e)
        }
        val limit = SystemClock.elapsedRealtime() + 2000
        val earliest = SystemClock.elapsedRealtime() + 200
        val wait = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val done = now > earliest && (aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)
                if (done || now > limit) {
                    pendingShot = null
                    jpegShotOnCam()
                } else {
                    cam.postDelayed(this, 30)
                }
            }
        }
        pendingShot = wait
        cam.post(wait)
    }

    private val jpegResults = LinkedHashMap<Long, CaptureResult>()
    private var dng = false

    private fun stillOnCam(l: Lens, out: ImageReader): CaptureRequest.Builder? {
        val b = requestOnCam(if (recording) CameraDevice.TEMPLATE_VIDEO_SNAPSHOT
            else CameraDevice.TEMPLATE_STILL_CAPTURE) ?: return null
        b.addTarget(out.surface)
        b.set(CaptureRequest.JPEG_ORIENTATION, jpegRotation(l))
        b.set(CaptureRequest.JPEG_QUALITY, 97)
        location?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
        if (!recording && mode != Mode.PRO) b.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
        return b
    }

    private fun jpegShotOnCam() {
        val s = session ?: return
        val l = lens ?: return
        val out = jpeg ?: return
        val steps = if (mode == Mode.PRO) settings.bracket.coerceIn(1, 5) else 1
        try {
            val requests = (0 until steps).map { i ->
                val b = stillOnCam(l, out) ?: return
                if (recording) {
                    surface?.let { b.addTarget(it) }
                    recorder?.let { b.addTarget(it.surface) }
                }
                if (mode == Mode.PRO) raw?.let { b.addTarget(it.surface) }
                if (steps > 1) {
                    val k = 2.0.pow((i - steps / 2) * 4.0 / (steps - 1))
                    exposureOnCam(b, l, iso, (exposure * k).toLong(), 33_333_333L)
                }
                b.build()
            }
            dng = raw != null && mode == Mode.PRO
            s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, q: CaptureRequest, t: Long, n: Long) =
                    listener.onShutter()

                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
                    val t = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    jpegResults[t] = r
                    while (jpegResults.size > 24) jpegResults.remove(jpegResults.keys.first())
                    if (dng) pairs.result(t, r)
                }

                override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest,
                                             f: android.hardware.camera2.CaptureFailure) {
                    holding = false
                    listener.onMessage(R.string.error_capture, "${f.reason}")
                }
            }, cam)
        } catch (e: Exception) {
            holding = false
            fail(R.string.error_capture, e)
        }
    }

    private fun onJpeg(reader: ImageReader) {
        val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        val t = img.timestamp
        val bytes = img.use { i -> i.planes[0].buffer.let { b -> ByteArray(b.remaining()).also { b.get(it) } } }
        if (holding) {
            ImproveService.lastShot = SystemClock.elapsedRealtime()
            jpegShotOnCam()
        }
        val l = lens ?: return
        val r = jpegResults.remove(t)
        val job = Finish(l, r, mode, Look.entries[settings.look], settings.ratio == 2,
            l.front && settings.mirror, location, improvable.remove(t))
        busy(1)
        io.execute {
            try {
                savePhoto(bytes, job)
            } catch (e: Throwable) {
                job.later?.photo(null, "")
                Log.e(TAG, "save", e)
                listener.onMessage(R.string.error_save, e.message)
            } finally {
                busy(-1)
            }
        }
    }

    private class Finish(val lens: Lens, val result: CaptureResult?, val mode: Mode, val look: Look,
                         val square: Boolean, val mirror: Boolean, val where: Location?,
                         val later: LaterShot?)

    private fun savePhoto(bytes: ByteArray, f: Finish) {
        val stem = "IMG_${storage.stamp()}"
        val name = "$stem.jpg"
        val document = f.mode == Mode.DOCUMENT
        val square = f.square && (f.mode == Mode.PHOTO || f.mode == Mode.PRO)
        val look = f.look != Look.NONE && (f.mode == Mode.PHOTO || f.mode == Mode.PORTRAIT)
        if (!document && !square && !look && !f.mirror) {
            val uri = storage.write(name, "image/jpeg") { it.write(bytes) }
            listener.onSaved(uri, thumbnail(bytes))
            f.later?.photo(uri, stem)
            return
        }
        val turn = turnOf(bytes)
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inMutable = true })
        var rotate = turn
        if (document) {
            // Work on the upright page so the corners keep their order.
            bmp = upright(bmp, turn)
            rotate = 0
            val c = Native.findPageBitmap(bmp)
            if (c == null) listener.onMessage(R.string.page_not_found) else bmp = page(bmp, c)
        }
        if (square) {
            val s = min(bmp.width, bmp.height)
            bmp = Bitmap.createBitmap(bmp, (bmp.width - s) / 2, (bmp.height - s) / 2, s, s)
                .let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
        }
        if (look) Native.look(bmp, f.look.v)
        val uri = storage.writeBitmap(name, bmp, rotate, f.mirror, Storage.exif(f.lens, f.result), f.where)
        listener.onSaved(uri, small(bmp, rotate))
        f.later?.photo(uri, stem)
    }

    private fun page(src: Bitmap, c: FloatArray): Bitmap {
        fun d(a: Int, b: Int) = Math.hypot((c[2 * a] - c[2 * b]).toDouble(), (c[2 * a + 1] - c[2 * b + 1]).toDouble())
        val w = max(d(0, 1), d(3, 2)).toInt().coerceIn(64, 4096)
        val h = max(d(0, 3), d(1, 2)).toInt().coerceIn(64, 4096)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return if (Native.scanPage(src, c, out, true)) out else src
    }

    private fun upright(b: Bitmap, degrees: Int): Bitmap = if (degrees == 0) b else
        Bitmap.createBitmap(b, 0, 0, b.width, b.height,
            android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }, true)

    private fun small(b: Bitmap, degrees: Int): Bitmap {
        val k = 256f / max(b.width, b.height)
        return upright(Bitmap.createScaledBitmap(b, max(1, (b.width * k).toInt()), max(1, (b.height * k).toInt()), true), degrees)
    }

    /** Clockwise degrees the EXIF orientation of a JPEG asks for. */
    private fun turnOf(bytes: ByteArray) = Later.turnOf(android.media.ExifInterface(bytes.inputStream()))

    private fun thumbnail(bytes: ByteArray): Bitmap? = runCatching {
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 16 })
        small(b, turnOf(bytes))
    }.getOrNull()

    private fun busy(n: Int) = listener.onBusy(jobs.addAndGet(n))

    // ------------------------------------------------------------------- raw

    /** Pairs DNG images with their results; both arrive in any order. */
    private val pairs = object {
        private val images = LinkedHashMap<Long, Image>()
        private val waiting = LinkedHashMap<Long, CaptureResult>()

        fun clear() {
            images.values.forEach { it.close() }
            images.clear()
            waiting.clear()
        }

        fun image(i: Image) {
            val r = waiting.remove(i.timestamp)
            if (r != null) return save(i, r)
            images[i.timestamp] = i
            // Never keep the reader starved by an image nobody claims.
            while (images.size > 4) images.remove(images.keys.first())?.close()
        }

        fun result(t: Long, r: CaptureResult) {
            val i = images.remove(t)
            if (i != null) return save(i, r)
            waiting[t] = r
            while (waiting.size > 8) waiting.remove(waiting.keys.first())
        }

        private fun save(i: Image, r: CaptureResult) {
            val l = lens ?: return i.close()
            val turn = jpegRotation(l)
            busy(1)
            io.execute {
                try {
                    storage.write("IMG_${storage.stamp()}.dng", "image/x-adobe-dng") { out ->
                        DngCreator(l.chars, r).use { it.setOrientation(exifTurn(turn)).writeImage(out, i) }
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "dng", e)
                    listener.onMessage(R.string.error_save, e.message)
                } finally {
                    i.close()
                    busy(-1)
                }
            }
        }
    }

    private fun exifTurn(degrees: Int) = when (degrees) {
        90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
        180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
        270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
        else -> android.media.ExifInterface.ORIENTATION_NORMAL
    }

    private var shot: BurstShot? = null

    private fun onRaw(reader: ImageReader) {
        val i = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        val b = shot
        val k = laterShot
        if (b != null) b.image(i) else if (k != null) k.image(i) else if (dng) pairs.image(i) else i.close()
    }

    /** A burst copied to native memory frame by frame, then merged off the camera thread. */
    private inner class BurstShot(val lens: Lens, val total: Int, val gain: Float, size: Size) {
        private val handle = Native.burstCreate(size.width, size.height)
        private val size = size
        private val rotation = jpegRotation(lens)
        private val where = location
        private val zoom = this@Engine.zoom.coerceAtLeast(1f)
        private val aspect = if (settings.square(mode)) 1f else previewAspect()
        private val keepRaw = settings.saveRaw
        private var got = 0
        private var lost = 0
        private var result: CaptureResult? = null
        private var done = false

        fun image(i: Image) {
            i.use { if (!done && Native.burstAdd(handle, it.planes[0].buffer, it.planes[0].rowStride)) got++ else lost++ }
            check()
        }

        fun result(r: CaptureResult) {
            if (result == null) result = r
            check()
        }

        fun failed() {
            lost++
            check()
        }

        private fun check() {
            if (done || got + lost < total || (result == null && got > 0)) return
            finish()
        }

        /** Runs with whatever arrived; also the way out when frames never come. */
        fun finish() {
            if (done) return
            done = true
            if (shot === this) shot = null
            val r = result
            if (got == 0 || r == null) {
                Native.burstDestroy(handle)
                listener.onMessage(R.string.error_capture)
                return
            }
            busy(1)
            develop.execute {
                try {
                    process(r)
                } catch (e: Throwable) {
                    Log.e(TAG, "develop", e)
                    listener.onMessage(R.string.error_save, e.message)
                } finally {
                    Native.burstDestroy(handle)
                    busy(-1)
                }
            }
        }

        fun abort() = finish()

        private fun process(r: CaptureResult) {
            var bmp = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            val map = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            val shading = map?.let { m -> FloatArray(m.gainFactorCount).also { m.copyGainFactors(it, 0) } }
            map?.let { m ->
                val at = { x: Int, y: Int -> (0..3).map { "%.2f".format(m.getGainFactor(it, x, y)) } }
                Log.i(TAG, "shading ${m.columnCount}x${m.rowCount}: corner ${at(0, 0)}, " +
                    "centre ${at(m.columnCount / 2, m.rowCount / 2)}")
            }
            val info = Native.burstDevelop(handle, params(lens, r, gain), shading,
                map?.columnCount ?: 0, map?.rowCount ?: 0, bmp)
            checkNotNull(info) { "develop" }
            Log.i(TAG, "burst: ${info.joinToString()} (reference, used %, merge ms, develop ms)")
            lens.warp?.let { Native.unwarp(bmp, it) }
            bmp = Later.framed(bmp, zoom, aspect)
            val name = "IMG_${storage.stamp()}_NIGHT"
            val uri = storage.writeBitmap("$name.jpg", bmp, rotation, false, Storage.exif(lens, r), where)
            listener.onSaved(uri, small(bmp, rotation))
            bmp.recycle()
            if (keepRaw) {
                val buf = ByteBuffer.allocateDirect(size.width * size.height * 2).order(ByteOrder.nativeOrder())
                if (Native.burstRaw(handle, buf)) {
                    storage.write("$name.dng", "image/x-adobe-dng") { out ->
                        DngCreator(lens.chars, r).use {
                            it.setOrientation(exifTurn(rotation)).writeByteBuffer(out, size, buf, 0)
                        }
                    }
                }
            }
        }
    }

    private var laterShot: LaterShot? = null
    /** The photo of each [LaterShot], by the time of its frame. */
    private val improvable = java.util.concurrent.ConcurrentHashMap<Long, LaterShot>()

    /** The photo of the camera, plus a RAW burst that goes to disk to improve it later. */
    private inner class LaterShot(private val lens: Lens, private val gain: Float, size: Size) {
        private val draft = later.Draft(size.width, size.height)
        private val look = Look.entries[settings.look]
        private val info = JSONObject()
            .put("turn", jpegRotation(lens))
            .put("mirror", lens.front && settings.mirror)
            .put("zoom", zoom.coerceAtLeast(1f).toDouble())
            .put("zoomed", when (size.width) { 3840 -> 0.5; 4624 -> 3.0; else -> 1.0 })
            .put("aspect", (if (settings.square(mode)) 1f else previewAspect()).toDouble())
        private val go = improve == 1
        private var came = 0
        private var result: CaptureResult? = null
        private var uri: Uri? = null
        private var name = ""
        private var photoDone = false
        private var closed = false
        @Volatile private var broken = false

        fun image(i: Image) {
            came++
            writing.incrementAndGet()
            disk.execute {
                try {
                    i.use { draft.add(it.planes[0].buffer, it.planes[0].rowStride) }
                } catch (e: Throwable) {
                    Log.e(TAG, "burst", e)
                    broken = true
                } finally {
                    writing.decrementAndGet()
                }
            }
            check()
        }

        fun result(r: CaptureResult) {
            if (result == null) result = r
            check()
        }

        fun lost() {
            came++
            check()
        }

        /** From any thread: where the photo was saved, or null. */
        fun photo(u: Uri?, stem: String) {
            cam.post {
                uri = u
                name = stem
                photoDone = true
                check()
            }
        }

        private fun check() {
            if (came < LATER_FRAMES || result == null) return
            // Lets the next shot begin while the camera finishes this photo.
            if (laterShot === this) laterShot = null
            if (photoDone) finish()
        }

        fun finish() {
            if (closed) return
            closed = true
            if (laterShot === this) laterShot = null
            improvable.values.remove(this)
            val r = result
            val u = uri
            if (r == null || u == null) return disk.execute { draft.cancel() }
            info.put("params", Later.array(params(lens, r, gain)))
            r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { m ->
                info.put("shading", Later.array(FloatArray(m.gainFactorCount).also { m.copyGainFactors(it, 0) }))
                info.put("sw", m.columnCount).put("sh", m.rowCount)
            }
            lens.warp?.let { info.put("warp", Later.array(it)) }
            if (look != Look.NONE) info.put("look", Later.array(look.v))
            busy(1)
            disk.execute {
                try {
                    if (broken) draft.cancel() else draft.commit(u, name, info, go)
                    if (!broken) listener.onLater()
                } catch (e: Throwable) {
                    // The photo is safe; only the chance to improve it is lost.
                    Log.e(TAG, "burst", e)
                    draft.cancel()
                    listener.onMessage(R.string.error_later)
                } finally {
                    busy(-1)
                }
            }
        }
    }

    private fun laterShotOnCam(l: Lens) {
        val s = session ?: return
        val out = raw ?: return
        val photo = jpeg ?: return
        if (laterShot != null || writing.get() > 0) return listener.onMessage(R.string.wait_burst)
        if (!later.room) {
            listener.onMessage(R.string.error_room)
            return jpegShotOnCam()
        }
        // A boosted frame is already that much darker in the RAW: do not take light away twice.
        val under = (HDR / (boost / 100f)).coerceIn(1f, HDR)
        val b = LaterShot(l, boost / 100f * under, Size(out.width, out.height))
        laterShot = b
        try {
            // Under-expose to keep the highlights; the merge pays for the noise.
            val exp = max(l.exposure.lower, (exposure / under).toLong())
            val burst = (0 until LATER_FRAMES).map {
                val q = requestOnCam(CameraDevice.TEMPLATE_STILL_CAPTURE)!!
                q.addTarget(out.surface)
                q.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                exposureOnCam(q, l, iso, exp, 33_333_333L)
                q.build()
            }
            val first = stillOnCam(l, photo)!!.build()
            s.captureBurst(listOf(first) + burst, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, q: CaptureRequest, t: Long, n: Long) {
                    if (q !== first && q != first) return
                    improvable[t] = b
                    listener.onShutter()
                }

                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
                    if (q != first) return b.result(r)
                    r.get(CaptureResult.SENSOR_TIMESTAMP)?.let { jpegResults[it] = r }
                    while (jpegResults.size > 24) jpegResults.remove(jpegResults.keys.first())
                }

                override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest,
                                             f: android.hardware.camera2.CaptureFailure) {
                    if (q != first) return b.lost()
                    listener.onMessage(R.string.error_capture, "${f.reason}")
                    b.photo(null, "")
                }
            }, cam)
            cam.postDelayed({ b.finish() }, 10_000)
        } catch (e: Exception) {
            b.finish()
            fail(R.string.error_capture, e)
        }
    }

    /**
     * White balanced sensor colour to linear sRGB, row by row. This HAL reports an identity
     * COLOR_CORRECTION_TRANSFORM, so the matrix comes from the calibration of the sensor,
     * between its two illuminants according to [redBlue], the ratio of the white balance gains.
     */
    private fun colorMatrix(l: Lens, redBlue: Float): FloatArray {
        val one = l.chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
            ?: return FloatArray(9) { if (it % 4 == 0) 1f else 0f }
        val two = l.chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2) ?: one
        val day = gains(l, 6504)?.let { it[0] / it[2] }
        val lamp = gains(l, 2856)?.let { it[0] / it[2] }
        val t = if (day == null || lamp == null || day - lamp < 0.05f) 0f
        else ((day - redBlue) / (day - lamp)).coerceIn(0f, 1f)
        val f = FloatArray(9) {
            one.getElement(it % 3, it / 3).toFloat() * (1 - t) + two.getElement(it % 3, it / 3).toFloat() * t
        }
        val m = FloatArray(9) { i -> (0..2).fold(0f) { a, k -> a + D50_SRGB[i / 3 * 3 + k] * f[k * 3 + i % 3] } }
        // Rounding in the calibration must not tint the greys.
        for (row in 0..2) {
            val sum = m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2]
            for (c in 0..2) m[row * 3 + c] /= sum
        }
        return m
    }

    private fun params(l: Lens, r: CaptureResult, gain: Float): FloatArray {
        val p = FloatArray(24)
        val black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pattern = l.chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        for (i in 0..3) p[i] = black?.getOrNull(i) ?: pattern?.getOffsetForIndex(i % 2, i / 2)?.toFloat() ?: 64f
        p[4] = (r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: l.chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        // The greens carry most of the luma: the second pair in RGGB order.
        r.get(CaptureResult.SENSOR_NOISE_PROFILE)?.let { n ->
            val k = n.getOrNull(1) ?: n[0]
            p[5] = k.first.toFloat()
            p[6] = k.second.toFloat()
        }
        p[7] = (l.chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0).toFloat()
        val g = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        p[8] = g?.red ?: 2f
        p[9] = g?.greenEven ?: 1f
        p[10] = g?.greenOdd ?: 1f
        p[11] = g?.blue ?: 1.6f
        colorMatrix(l, p[8] / p[11]).copyInto(p, 12)
        Log.i(TAG, "develop: black/white/noise/cfa/wb/ccm ${p.take(21)} gain $gain")
        p[21] = gain
        p[22] = 0.45f
        p[23] = 0.8f
        return p
    }

    private fun burstShotOnCam(l: Lens) {
        val s = session ?: return
        val out = raw ?: return
        if (shot != null) return listener.onMessage(R.string.wait_burst)
        val total = iso.toDouble() * exposure
        var gain = boost / 100f
        // Longer frames at a lower ISO. By hand, 1/10 s is what the OIS can hold.
        // In good light the lowest ISO sets the limit.
        val exp = (if (steady) 250_000_000L else max(exposure, 100_000_000L).coerceAtMost(125_000_000L))
            .coerceAtMost((total / l.iso.lower).toLong())
        val sens = (total / exp).toInt().coerceAtLeast(l.iso.lower)
        val frames = if (steady) 16 else 12
        val realExp = exp.coerceIn(l.exposure.lower, l.exposure.upper)
        val realIso = sens.coerceIn(l.iso.lower, l.iso.upper)
        gain *= (total / (realExp.toDouble() * realIso)).toFloat().coerceIn(1f, 8f)
        val b = BurstShot(l, frames, gain, Size(out.width, out.height))
        shot = b
        try {
            val requests = (0 until frames).map {
                val q = requestOnCam(CameraDevice.TEMPLATE_STILL_CAPTURE)!!
                q.addTarget(out.surface)
                q.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                exposureOnCam(q, l, realIso, realExp, 33_333_333L)
                q.build()
            }
            listener.onShutter()
            s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) = b.result(r)
                override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest,
                                             f: android.hardware.camera2.CaptureFailure) = b.failed()
            }, cam)
            cam.postDelayed({ b.finish() }, 4000 + frames * realExp / 1_000_000 * 2)
        } catch (e: Exception) {
            b.finish()
            fail(R.string.error_capture, e)
        }
    }

    // ----------------------------------------------------------------- video

    fun toggleRecording() = cam.post {
        if (recorder == null && session != null && lens?.let { videoSpec(it) }?.highSpeed == true) {
            return@post sessionAgainOnCam(true)
        }
        val r = recorder ?: return@post
        if (r.active) {
            stopRecordingOnCam()
            if (fast) sessionAgainOnCam(false)
            return@post
        }
        if (!fast) recordOnCam()
    }

    private fun sessionAgainOnCam(highSpeed: Boolean) {
        val d = device ?: return
        val l = lens ?: return
        fast = highSpeed
        if (!held) fixed = null
        else if (highSpeed && fixed == null) fixed = Fixed(iso.toDouble() * exposure, exposure, settings.ev, distance)
        session = null
        recorder?.release()
        recorder = null
        val old = surface
        try {
            sessionOnCam(d, l)
        } catch (e: Exception) {
            fail(R.string.error_session, e)
        }
        old?.release()
    }

    private fun recordOnCam() {
        val r = recorder ?: return
        try {
            r.prepare(lens?.let { jpegRotation(it) } ?: 90, location)
            if (!r.spec.highSpeed) return startOnCam(r)
            // The first frames come unevenly while the camera picks up speed: the recorder drops them.
            // It cannot start paused, because Android ignores a resume that comes before the first
            // encoded frame, nor can the preview run alone, because that hangs the camera of ctwo.
            repeatOnCam()
            cam.postDelayed({ if (r === recorder && !r.active) startOnCam(r) }, 500)
        } catch (e: Exception) {
            r.cancel()
            fail(R.string.error_record, e)
            if (fast) sessionAgainOnCam(false)
        }
    }

    private fun startOnCam(r: Recorder) {
        try {
            r.start(cam)
            repeatOnCam()
            ImproveService.recording = true
            if (r.spec.lapse > 1) cam.post(lapseTick)
            listener.onRecording(true)
        } catch (e: Exception) {
            r.cancel()
            fail(R.string.error_record, e)
            if (fast) sessionAgainOnCam(false)
        }
    }

    /** Time lapse: the recorder gets one frame out of every [Recorder.Spec.lapse]. */
    private val lapseTick = object : Runnable {
        override fun run() {
            val r = recorder?.takeIf { it.active && !it.ending && it.spec.lapse > 1 } ?: return
            if (!r.paused) runCatching {
                val b = requestOnCam(CameraDevice.TEMPLATE_RECORD) ?: return
                b.addTarget(surface ?: return)
                b.addTarget(r.surface)
                session?.capture(b.build(), null, cam)
            }.onFailure { Log.w(TAG, "time lapse", it) }
            cam.postDelayed(this, 1000L * r.spec.lapse / 30)
        }
    }

    fun pauseRecording() = cam.post {
        recorder?.togglePause()
        listener.onRecording(true)
    }

    /** Leaves a "look here" mark in the log of this recording. */
    fun mark() = cam.post { recorder?.telemetry?.mark(lastFrame) }

    /** Peak since the last call, 0..32767. */
    fun amplitude(): Int = runCatching { recorder?.amplitude(lastFrame) ?: 0 }.getOrDefault(0)

    private fun stopRecordingOnCam() {
        val r = recorder?.takeIf { it.active } ?: return
        // The camera must stop feeding the surface while something still reads it.
        r.ending = true
        if (fast) runCatching { session?.stopRepeating() } else if (session != null) repeatOnCam()
        cam.removeCallbacks(lapseTick)
        val uri = r.stop()
        ImproveService.recording = false
        listener.onRecording(false)
        if (uri == null) return listener.onMessage(R.string.error_record)
        io.execute {
            val t = runCatching { context.contentResolver.loadThumbnail(uri, Size(256, 256), null) }.getOrNull()
            listener.onSaved(uri, t)
        }
    }

    // -------------------------------------------------- pictures from the preview

    /** Saves something the UI built from preview frames. */
    fun save(suffix: String, build: () -> Bitmap?) {
        busy(1)
        val l = lens
        val where = location
        develop.execute {
            try {
                val b = build()
                if (b == null || l == null) return@execute listener.onMessage(R.string.nothing_to_save)
                val uri = storage.writeBitmap("IMG_${storage.stamp()}_$suffix.jpg", b, 0, false,
                    Storage.exif(l, null), where)
                listener.onSaved(uri, small(b, 0))
            } catch (e: Throwable) {
                Log.e(TAG, "save $suffix", e)
                listener.onMessage(R.string.error_save, e.message)
            } finally {
                busy(-1)
            }
        }
    }

    companion object {
        private const val LATER_FRAMES = 8
        private const val BLANKING = 600_000L
        private const val FAST_ISO = 6400
        private const val HIDDEN = 0.33
        /** ISO by nanoseconds of a well lit scene. */
        private const val GOOD_LIGHT = 2e9
        /** From light to pixel value, around the middle tones. */
        private const val TONE = 0.77
        private const val TAG = "CtwoCamera"
        private const val HDR = 2.83f  // 1.5 stops

        // XYZ under D50, the space of the forward matrices, to linear sRGB (Bradford adapted).
        private val D50_SRGB = floatArrayOf(
            3.1339f, -1.6169f, -0.4906f, -0.9788f, 1.9161f, 0.0335f, 0.0719f, -0.2290f, 1.4052f,
        )

        /** Upright picture position to active array coordinates. */
        fun sensorRect(l: Lens, x: Float, y: Float, half: Float, aspect: Float): Rect {
            val a = l.array
            // The front preview is mirrored.
            val px = if (l.front) 1 - x else x
            val (sx, cropped) = when (l.orientation) {
                90 -> y to 1 - px
                270 -> 1 - y to px
                180 -> 1 - px to 1 - y
                else -> px to y
            }
            val sy = 0.5f + (cropped - 0.5f) * shown(l, aspect)
            val r = (half * min(a.width(), a.height())).toInt()
            val cx = (a.left + sx * a.width()).toInt().coerceIn(a.left + r, a.right - r - 1)
            val cy = (a.top + sy * a.height()).toInt().coerceIn(a.top + r, a.bottom - r - 1)
            return Rect(cx - r, cy - r, cx + r, cy + r)
        }

        /** Part of the sensor's short side that a stream with that aspect shows. */
        private fun shown(l: Lens, aspect: Float) =
            (l.array.width().toFloat() / l.array.height() / aspect).coerceAtMost(1f)

        /** Inverse of [sensorRect]: a sensor rectangle in the upright picture, 0..1. */
        fun uprightRect(l: Lens, r: Rect, aspect: Float): RectF {
            fun point(x: Int, y: Int): PointF {
                val sx = (x - l.array.left).toFloat() / l.array.width()
                val sy = 0.5f + ((y - l.array.top).toFloat() / l.array.height() - 0.5f) / shown(l, aspect)
                val (px, py) = when (l.orientation) {
                    90 -> 1 - sy to sx
                    270 -> sy to 1 - sx
                    180 -> 1 - sx to 1 - sy
                    else -> sx to sy
                }
                return PointF(if (l.front) 1 - px else px, py)
            }
            val a = point(r.left, r.top)
            val b = point(r.right, r.bottom)
            return RectF(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))
        }

        /** Low contrast curve that leaves room for grading. */
        private val FLAT: TonemapCurve = FloatArray(64) { i ->
            val x = (i / 2) / 31f
            if (i % 2 == 0) x else (0.09f + 0.82f * (Math.log10(1.0 + 45 * x) / Math.log10(46.0)).toFloat())
        }.let { TonemapCurve(it, it, it) }
    }
}
