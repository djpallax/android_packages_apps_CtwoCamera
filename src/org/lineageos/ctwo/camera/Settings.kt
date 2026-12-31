/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.content.Context
import android.hardware.camera2.CameraMetadata
import android.util.Size

enum class Mode(val title: Int, val video: Boolean = false) {
    PRO(R.string.mode_pro),
    NIGHT(R.string.mode_night),
    PORTRAIT(R.string.mode_portrait),
    PHOTO(R.string.mode_photo),
    VIDEO(R.string.mode_video, true),
    PRO_VIDEO(R.string.mode_pro_video, true),
    SLOW(R.string.mode_slow, true),
    LAPSE(R.string.mode_lapse, true),
    PANORAMA(R.string.mode_panorama),
    LONG(R.string.mode_long),
    DOCUMENT(R.string.mode_document),
}

/** saturation, contrast, warmth, fade, vignette, mono: the same numbers in GPU and native. */
enum class Look(val title: Int, val v: FloatArray) {
    NONE(R.string.look_none, floatArrayOf(1f, 1f, 0f, 0f, 0f, 0f)),
    VIVID(R.string.look_vivid, floatArrayOf(1.3f, 1.08f, 0f, 0f, 0f, 0f)),
    FOOD(R.string.look_food, floatArrayOf(1.25f, 1.05f, 0.5f, 0f, 0.35f, 0f)),
    WARM(R.string.look_warm, floatArrayOf(1.05f, 1f, 0.8f, 0.05f, 0f, 0f)),
    COOL(R.string.look_cool, floatArrayOf(0.95f, 1.03f, -0.7f, 0f, 0f, 0f)),
    FILM(R.string.look_film, floatArrayOf(0.85f, 0.95f, 0.3f, 0.25f, 0.4f, 0f)),
    MONO(R.string.look_mono, floatArrayOf(1f, 1.15f, 0f, 0f, 0.2f, 1f)),
}

/** What the user chose. Persistent except for the manual values, which reset with the app. */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("camera", Context.MODE_PRIVATE)

    private fun flag(key: String, def: Boolean) = object {
        operator fun getValue(t: Any?, k: Any?) = p.getBoolean(key, def)
        operator fun setValue(t: Any?, k: Any?, v: Boolean) = p.edit().putBoolean(key, v).apply()
    }

    private fun number(key: String, def: Int) = object {
        operator fun getValue(t: Any?, k: Any?) = p.getInt(key, def)
        operator fun setValue(t: Any?, k: Any?, v: Int) = p.edit().putInt(key, v).apply()
    }

    var grid by flag("grid", true)
    var level by flag("level", true)
    var sound by flag("sound", true)
    var location by flag("location", false)
    var qr by flag("qr", true)
    var histogram by flag("histogram", true)
    var peaking by flag("peaking", true)
    var zebra by flag("zebra", false)
    var falseColor by flag("falseColor", false)
    var saveRaw by flag("saveRaw", true)
    var telemetry by flag("diagnostics", false)
    var hlg by flag("hlg", false)
    var flat by flag("flat", false)
    var hevc by flag("hevc", true)
    var mirror by flag("mirror", false)

    /** Improve photos with our own multi-frame engine: 0 never, 1 right away, 2 when the user says. */
    var improve by number("improve", 0)
    var timer by number("timer", 0)
    var flash by number("flash", 0)          // 0 off, 1 auto, 2 on, 3 torch
    var torch by number("torch", 3)
    var ratio by number("ratio", 0)          // 0 4:3, 1 16:9, 2 1:1, 3 20:9
    var photoSize by number("photoSize", 0)  // 0 largest, 1 medium, 2 small
    var videoHeight by number("videoHeight", 2160)
    var videoRatio by number("videoRatio", 1) // as ratio
    /** Frames per second of video and of pro video. 0 lets the app choose. */
    private var plainFps by number("plainFps", 0)
    private var proFps by number("videoFps", 0)
    var slowHeight by number("slowHeight", 1080)
    var slowFps by number("slowFps", 240)
    var lapse by number("lapse", 10)
    /** A video stabilization mode of Camera2, or [STILL] to stop the lens too. */
    var stabilization by number("stabilization", CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
    var microphone by number("microphone", 0) // 0 camcorder, 1 unprocessed, 2 voice
    var longSeconds by number("longSeconds", 4)
    var longLighten by flag("longLighten", true)
    var bracket by number("bracket", 1)       // shots of the exposure bracket
    var look by number("look", 0)

    fun fps(mode: Mode) = if (mode == Mode.PRO_VIDEO) proFps else plainFps
    fun setFps(mode: Mode, v: Int) = if (mode == Mode.PRO_VIDEO) proFps = v else plainFps = v

    fun reset() = p.edit().clear().apply()

    // Manual controls. Null means automatic.
    var iso: Int? = null
    var exposure: Long? = null
    var focus: Float? = null
    var kelvin: Int? = null
    var ev = 0

    fun auto() {
        iso = null
        exposure = null
        focus = null
        kelvin = null
        ev = 0
    }

    /** Long side over short side of what the camera sends in a mode. */
    fun aspect(mode: Mode) = when (mode) {
        // Square pictures are cut from the 4:3 stream.
        Mode.PHOTO, Mode.PRO, Mode.NIGHT -> when (ratio) { 1 -> 16f / 9; 3 -> 20f / 9; else -> 4f / 3 }
        Mode.VIDEO, Mode.PRO_VIDEO, Mode.LAPSE -> videoSize(1080).let { it.width.toFloat() / it.height }
        Mode.SLOW, Mode.PORTRAIT -> 16f / 9
        else -> 4f / 3
    }

    fun square(mode: Mode) = ratio == 2 && (mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.NIGHT)

    /** The chosen shape at one of [HEIGHTS]. Not every camera has all of them, see [Lens.videoHeight]. */
    fun videoSize(height: Int): Size {
        val w = height * 16 / 9
        return when (videoRatio) {
            0 -> Size(w, w * 3 / 4)
            2 -> Size(height, height)
            // The camera rounds this one its own way.
            3 -> Size(w, if (w == 4096) 1842 else (w * 9 / 20 + 1) / 2 * 2)
            else -> Size(w, height)
        }
    }

    val slowSize get() = Size(slowHeight * 16 / 9, slowHeight)

    /** Longest side of a photo, or null for all the camera has. */
    fun photoLimit(choice: Int = photoSize) = when (choice) { 1 -> Size(3264, 3264); 2 -> Size(1920, 1920); else -> null }

    companion object {
        const val STILL = -1
        /** Video sizes, by the height they have at 16:9. */
        val HEIGHTS = intArrayOf(2304, 2160, 1836, 1080, 720, 540)
    }
}
