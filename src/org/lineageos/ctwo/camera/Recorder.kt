/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File

/**
 * MediaRecorder over a persistent surface, so the camera session is configured once
 * and recording starts and stops without interrupting the preview.
 */
class Recorder(
    private val context: Context, val spec: Spec, private val settings: Settings, private val storage: Storage,
) {
    data class Spec(val size: Size, val fps: Int, val highSpeed: Boolean = false, val slow: Boolean = false,
                    val lapse: Int = 1, val hlg: Boolean = false) {
        val silent get() = slow || lapse > 1
        val bitrate: Int get() {
            val base = when {
                size.width * size.height > 4_000_000 -> 60_000_000
                size.width * size.height > 1_000_000 -> 24_000_000
                else -> 14_000_000
            }
            return when {
                // Counted at the speed it plays, 30: at 240 the encoder really writes 8 times this.
                slow -> base
                fps > 120 -> base * 10 / 3
                fps > 60 -> base * 5 / 2
                fps > 30 -> base * 5 / 3
                else -> base
            }
        }
    }

    private val audio = !spec.silent &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val surface: Surface = MediaCodec.createPersistentInputSurface()
    private var recorder: MediaRecorder? = null
    private var uri: Uri? = null
    private var file: ParcelFileDescriptor? = null
    var telemetry: Telemetry? = null
        private set
    @Volatile var active = false
        private set
    @Volatile var paused = false
    var ready = false
        private set
    private var name = ""
        private set
    /** Still recording, but the camera should send no more frames. */
    var ending = false

    init {
        // A prepared recorder gives the surface its size and format before the session exists.
        val tmp = File.createTempFile("probe", ".mp4", context.cacheDir)
        try {
            build(0, null).run {
                setOutputFile(tmp)
                prepare()
                release()
            }
        } finally {
            tmp.delete()
        }
    }

    private fun build(orientation: Int, where: Location?) = MediaRecorder(context).apply {
        if (audio) {
            setAudioSource(when (settings.microphone) {
                1 -> MediaRecorder.AudioSource.UNPROCESSED
                2 -> MediaRecorder.AudioSource.VOICE_RECOGNITION
                else -> MediaRecorder.AudioSource.CAMCORDER
            })
        }
        setVideoSource(MediaRecorder.VideoSource.SURFACE)
        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        val hevc = settings.hevc || spec.hlg
        setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
        if (spec.hlg) {
            setVideoEncodingProfileLevel(CodecProfileLevel.HEVCProfileMain10,
                if (spec.fps > 30) CodecProfileLevel.HEVCMainTierLevel51 else CodecProfileLevel.HEVCMainTierLevel5)
        }
        setVideoSize(spec.size.width, spec.size.height)
        // Slow motion and time lapse files play at 30.
        setVideoFrameRate(if (spec.silent) 30 else spec.fps)
        if (spec.slow) setCaptureRate(spec.fps.toDouble())
        if (spec.lapse > 1) setCaptureRate(30.0 / spec.lapse)
        setVideoEncodingBitRate(spec.bitrate)
        if (audio) {
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioChannels(2)
            setAudioSamplingRate(48_000)
            setAudioEncodingBitRate(256_000)
        }
        setOrientationHint(orientation)
        where?.let { setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
        // Plain "surface" would be MediaRecorder.getSurface() here.
        setInputSurface(this@Recorder.surface)
    }

    /** From here until [start] the encoder takes the frames of the camera and drops them. */
    fun prepare(orientation: Int, where: Location?) {
        val name = "VID_${storage.stamp()}"
        val u = storage.create("$name.mp4", "video/mp4").also { uri = it }
        val fd = checkNotNull(context.contentResolver.openFileDescriptor(u, "rw")).also { file = it }
        val r = build(orientation, where).also { recorder = it }
        r.setOutputFile(fd.fileDescriptor)
        r.prepare()
        this.name = name
        ready = true
    }

    fun start(handler: Handler) {
        checkNotNull(recorder).start()
        active = true
        paused = false
        if (settings.telemetry) {
            telemetry = Telemetry(context, name, handler).apply {
                note("spec", spec)
                note("stabilization", settings.stabilization)
            }
        }
    }

    fun togglePause() {
        val r = recorder ?: return
        if (!active) return
        if (paused) r.resume() else r.pause()
        paused = !paused
    }

    fun amplitude(timestamp: Long): Int {
        if (!active || !audio) return 0
        val a = recorder?.maxAmplitude ?: 0
        telemetry?.audio(timestamp, a)
        return a
    }

    /** The finished video, or null when nothing usable was written. */
    fun stop(): Uri? {
        val u = uri
        val ok = runCatching { recorder?.stop() }.onFailure { Log.w("CtwoCamera", "stop", it) }.isSuccess
        close()
        if (u == null) return null
        if (ok) storage.finish(u) else storage.discard(u)
        return u.takeIf { ok }
    }

    /** After a failed start. */
    fun cancel() {
        val u = uri
        close()
        u?.let { storage.discard(it) }
    }

    private fun close() {
        ready = false
        active = false
        ending = false
        paused = false
        telemetry?.close()
        telemetry = null
        recorder?.release()
        recorder = null
        runCatching { file?.close() }
        file = null
        uri = null
    }

    fun release() {
        if (active) stop() else cancel()
        surface.release()
    }
}
