/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.ln

/**
 * What the user prefers, learnt from the photos they chose between. A fixed rule decides at first;
 * each choice moves it a little, for photos like that one (a logistic regression that starts from
 * the rule and is pulled back to it). Only a few numbers about each photo are kept, never the photo.
 */
class Taste(dir: File) {
    /** How the improved photo compares with the camera's, and how it was taken. */
    class Shot(detail: Float, grain: Float, recovered: Float, iso: Int, zoom: Float) {
        /** What the measurements alone say. */
        val rule = detail > 1.05f || (grain < 0.8f && detail > 0.7f) || (recovered > 0.015f && detail > 0.6f)
        val x = floatArrayOf(
            1f,
            ln(detail.coerceIn(0.2f, 5f)),
            -ln(grain.coerceIn(0.1f, 5f)),
            (recovered / 0.03f).coerceIn(0f, 1.5f),
            (ln(iso.coerceIn(50, 12800) / 400f) / 2).coerceIn(-1.5f, 1.5f),
            if (zoom < 0.95f) 1f else 0f,
            if (zoom >= 2.9f) 1f else 0f,
        )
    }

    private val file = AtomicFile(File(dir, "taste.json"))

    @Synchronized
    private fun choices(): JSONArray =
        runCatching { JSONArray(String(file.readFully())) }.getOrDefault(JSONArray())

    val count get() = choices().length()

    /** Notes that for the photo [id] the user kept the improved version, or did not. */
    @Synchronized
    fun learn(id: String, shot: Shot, improved: Boolean) {
        val all = choices()
        val next = JSONArray()
        // Changing one's mind replaces the earlier choice; the oldest ones are forgotten.
        for (i in (all.length() - MOST + 1).coerceAtLeast(0) until all.length()) {
            val c = all.getJSONObject(i)
            if (c.getString("id") != id) next.put(c)
        }
        next.put(JSONObject().put("id", id).put("x", Later.array(shot.x)).put("rule", shot.rule).put("yes", improved))
        val out = file.startWrite()
        try {
            out.write(next.toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    @Synchronized
    fun forget() = file.delete()

    /** How likely the user is to prefer the improved version, 0..1. */
    fun likes(shot: Shot): Float {
        val all = choices()
        val xs = ArrayList<FloatArray>()
        val rule = ArrayList<Float>()
        val yes = ArrayList<Float>()
        for (i in 0 until all.length()) {
            val c = all.getJSONObject(i)
            val a = c.getJSONArray("x")
            if (a.length() != shot.x.size) continue
            xs += FloatArray(a.length()) { a.getDouble(it).toFloat() }
            rule += start(c.getBoolean("rule"))
            yes += if (c.getBoolean("yes")) 1f else 0f
        }
        val w = FloatArray(shot.x.size)
        // Convex and tiny: plain descent reaches the same answer every time.
        val step = 1f / (PULL + xs.size * 1.5f)
        repeat(if (xs.isEmpty()) 0 else 400) {
            val g = FloatArray(w.size) { PULL * w[it] }
            for (i in xs.indices) {
                val e = squash(rule[i] + dot(w, xs[i])) - yes[i]
                for (k in g.indices) g[k] += e * xs[i][k]
            }
            for (k in w.indices) w[k] -= step * g[k]
        }
        return squash(start(shot.rule) + dot(w, shot.x))
    }

    private fun start(rule: Boolean) = if (rule) 1.5f else -1.5f
    private fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }
    private fun squash(v: Float) = 1 / (1 + exp(-v))

    private companion object {
        const val MOST = 300
        /** How strongly the rule holds against the choices. */
        const val PULL = 0.5f
    }
}
