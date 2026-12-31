/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureResult
import android.os.Handler
import android.os.PowerManager
import java.io.BufferedWriter
import java.io.File
import java.util.Locale

/**
 * Per-frame log of a recording, one JSON object per line. Camera and motion samples share
 * the sensor clock, so tools/informe.py can line them up with the video.
 */
class Telemetry(context: Context, name: String, private val handler: Handler) : SensorEventListener {
    val file = File(File(context.getExternalFilesDir(null), "telemetry").apply { mkdirs() }, "$name.jsonl")
    private val out: BufferedWriter = file.bufferedWriter()
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private var frames = 0
    private var closed = false

    init {
        for (t in intArrayOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER)) {
            sensors.getDefaultSensor(t)?.let { sensors.registerListener(this, it, 2500, 0, handler) }
        }
    }

    private fun line(s: String) {
        if (!closed) out.append(s).append('\n')
    }

    fun note(key: String, value: Any) = line("{\"k\":\"note\",\"$key\":\"$value\"}")

    fun mark(timestamp: Long) = line("{\"k\":\"mark\",\"t\":$timestamp}")

    fun audio(timestamp: Long, amplitude: Int) = line("{\"k\":\"audio\",\"t\":$timestamp,\"a\":$amplitude}")

    fun frame(r: CaptureResult) {
        val s = StringBuilder("{\"k\":\"f\"")
        fun put(k: String, v: Any?) {
            if (v != null) s.append(",\"").append(k).append("\":").append(v)
        }
        put("t", r.get(CaptureResult.SENSOR_TIMESTAMP))
        put("iso", r.get(CaptureResult.SENSOR_SENSITIVITY))
        put("exp", r.get(CaptureResult.SENSOR_EXPOSURE_TIME))
        put("dur", r.get(CaptureResult.SENSOR_FRAME_DURATION))
        put("skew", r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW))
        put("focus", r.get(CaptureResult.LENS_FOCUS_DISTANCE))
        put("lens", r.get(CaptureResult.LENS_STATE))
        put("af", r.get(CaptureResult.CONTROL_AF_STATE))
        put("ae", r.get(CaptureResult.CONTROL_AE_STATE))
        put("awb", r.get(CaptureResult.CONTROL_AWB_STATE))
        put("ois", r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE))
        put("eis", r.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE))
        put("zoom", r.get(CaptureResult.CONTROL_ZOOM_RATIO))
        put("phys", r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { "\"$it\"" })
        r.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { put("wb", "[${it.red},${it.greenEven},${it.blue}]") }
        if (frames++ % 30 == 0) put("thermal", power.currentThermalStatus)
        line(s.append('}').toString())
    }

    override fun onSensorChanged(e: SensorEvent) {
        val k = if (e.sensor.type == Sensor.TYPE_GYROSCOPE) "g" else "a"
        line(String.format(Locale.ROOT, "{\"k\":\"%s\",\"t\":%d,\"v\":[%.5f,%.5f,%.5f]}", k, e.timestamp,
            e.values[0], e.values[1], e.values[2]))
    }

    override fun onAccuracyChanged(s: Sensor, a: Int) {}

    /** Safe from any thread; queued samples are written first. */
    fun close() {
        sensors.unregisterListener(this)
        handler.post {
            closed = true
            out.close()
        }
    }
}
