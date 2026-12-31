/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import android.util.Range
import android.util.Size

/** A camera ID and what it can really do, read from its characteristics. */
class Lens(val id: String, val chars: CameraCharacteristics) {
    val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
    val logical = chars.physicalCameraIds.isNotEmpty()
    val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
    val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
    val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    val iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
    val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        ?: Range(100_000L, 100_000_000L)
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val zoom = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    /** Torch levels a request can ask for, 1 when it is not adjustable. */
    val torchLevels = chars.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL) ?: 1
    val ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(1) == true
    val stabilization = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        ?: intArrayOf(0)
    private val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
    val raw = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities
    val tenBit = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in capabilities

    /** HLG10 cannot share a request with SDR streams. */
    val hlgAlone: Boolean
        get() {
            val p = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES) ?: return false
            val hlg = DynamicRangeProfiles.HLG10
            if (hlg !in p.supportedProfiles) return false
            val with = p.getProfileCaptureRequestConstraints(hlg)
            return with.isNotEmpty() && DynamicRangeProfiles.STANDARD !in with
        }

    /** Focal length for a 36 x 24 mm frame, by the diagonal. */
    val equivalent: Int
        get() {
            val s = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0
            return Math.round(focal * 43.27f / Math.hypot(s.width.toDouble(), s.height.toDouble()).toFloat())
        }

    /**
     * How the lens bends the RAW frames, for [Native.unwarp], or null when it hardly does. The camera
     * reports none: this was fitted to its own photos, which do come out straight.
     */
    val warp: FloatArray? =
        if (!front && rawSize() == Size(3840, 2880)) floatArrayOf(-0.200944f, 1.042652f, -1.731601f, 0.954367f, -0.104167f)
        else null

    /** Largest size the background blur supports, or null. */
    val bokeh: Size? = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_EXTENDED_SCENE_MODE_CAPABILITIES)
        ?.firstOrNull { it.mode == CameraCharacteristics.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS }
        ?.maxStreamingSize

    fun rawSize(): Size? = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }

    /** Largest JPEG with the given aspect (long / short). */
    fun photoSize(aspect: Float, limit: Size? = null): Size {
        val all = map.getOutputSizes(ImageFormat.JPEG).toList()
        val ok = all.filter { limit == null || (it.width <= limit.width && it.height <= limit.height) }
        return ok.filter { near(it, aspect) }.maxByOrNull { it.width * it.height }
            ?: ok.maxByOrNull { it.width * it.height } ?: all.first()
    }

    fun previewSize(aspect: Float): Size {
        val s = map.getOutputSizes(SurfaceTexture::class.java)
        return s.filter { near(it, aspect) && it.width <= 1920 }.maxByOrNull { it.width * it.height }
            ?: s.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height } ?: s.first()
    }

    /** True when both the size and the exposure range allow that rate in a normal session. */
    fun sustains(size: Size, fps: Int): Boolean {
        val sizes = map.getOutputSizes(MediaRecorder::class.java) ?: return false
        val min = if (size in sizes) map.getOutputMinFrameDuration(MediaRecorder::class.java, size) else return false
        return min <= 1_010_000_000L / fps && fpsRange(fps, true) != null
    }

    fun fpsRange(fps: Int, fixed: Boolean): Range<Int>? {
        val all = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        val top = all.filter { it.upper == fps }
        return if (fixed) top.firstOrNull { it.lower == fps } else top.minByOrNull { it.lower }
    }

    /** High speed rates for a size, 120 or more. */
    fun highSpeed(size: Size): List<Int> =
        if (map.highSpeedVideoSizes?.contains(size) != true) emptyList()
        else map.getHighSpeedVideoFpsRangesFor(size).filter { it.lower == it.upper }.map { it.upper }.sorted()

    /** Every rate that can be recorded at a size, slowest first. */
    fun rates(size: Size): List<Int> = listOf(24, 30, 60).filter { sustains(size, it) } + highSpeed(size)

    /**
     * The rate a video will have: the chosen one, or the next one down. Left to the app, plain video
     * takes 30, where the logical camera moves between lenses by itself, and pro video up to 60.
     */
    fun rate(s: Settings, mode: Mode): Int {
        val all = rates(videoSize(s)).filter { mode == Mode.PRO_VIDEO || it <= 60 }
        val wanted = s.fps(mode)
        return all.lastOrNull { it <= if (wanted > 0) wanted else if (mode == Mode.PRO_VIDEO) 60 else 30 } ?: 30
    }

    private val videoSizes by lazy { map.getOutputSizes(MediaRecorder::class.java)?.toSet() ?: emptySet() }

    /** The camera offers larger videos than the encoder takes. */
    fun records(size: Size) = size in videoSizes && encoder?.isSizeSupported(size.width, size.height) != false

    /** The chosen video height, or the next one down that this camera has. */
    fun videoHeight(s: Settings): Int =
        Settings.HEIGHTS.firstOrNull { it <= s.videoHeight && records(s.videoSize(it)) } ?: 720

    fun videoSize(s: Settings) = s.videoSize(videoHeight(s))

    companion object {
        private val encoder by lazy {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { it.isEncoder && it.isHardwareAccelerated && MediaFormat.MIMETYPE_VIDEO_HEVC in it.supportedTypes }
                ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)?.videoCapabilities
        }

        private fun near(s: Size, a: Float) = Math.abs(s.width.toFloat() / s.height - a) < 0.02f

        /**
         * Every camera, including the physical ones: on ctwo they can be opened on their
         * own ID and publish 4K60 and high speed, which the logical camera does not.
         */
        fun all(cm: CameraManager): List<Lens> {
            val ids = linkedSetOf<String>()
            for (id in cm.cameraIdList) {
                ids.add(id)
                ids.addAll(cm.getCameraCharacteristics(id).physicalCameraIds)
            }
            return ids.mapNotNull { id ->
                runCatching { Lens(id, cm.getCameraCharacteristics(id)) }
                    .onFailure { Log.w("CtwoCamera", "camera $id", it) }.getOrNull()
            }
        }
    }
}
