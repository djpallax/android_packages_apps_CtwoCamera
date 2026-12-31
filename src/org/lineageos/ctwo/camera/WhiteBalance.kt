/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

/** Turns a colour temperature into sensor gains with the factory colour matrices. */
object WhiteBalance {
    /** CIE xy of a daylight (>= 4000 K) or black body source. */
    fun xy(kelvin: Int): Pair<Double, Double> {
        val t = kelvin.coerceIn(1700, 25000).toDouble()
        if (t >= 4000) {
            val x = if (t <= 7000) -4.6070e9 / (t * t * t) + 2.9678e6 / (t * t) + 99.11 / t + 0.244063
            else -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + 247.48 / t + 0.237040
            return x to (-3.0 * x * x + 2.870 * x - 0.275)
        }
        val x = -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 877.6956 / t + 0.179910
        val y = if (t <= 2222) -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
        else -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
        return x to y
    }

    /** Correlated temperature of a SENSOR_REFERENCE_ILLUMINANT1 value. */
    fun illuminant(code: Int): Int = when (code) {
        17 -> 2856                       // A
        2, 14 -> 4200                    // fluorescent
        3 -> 2850                        // tungsten
        18 -> 4874                       // B
        19 -> 6774                       // C
        20 -> 5503                       // D55
        22 -> 7504                       // D75
        23 -> 5003                       // D50
        24 -> 3200                       // ISO studio tungsten
        else -> 6504                     // D65 and daylight
    }

    /** R, G and B gains, G = 1. m1 and m2 are XYZ to camera, row major. */
    fun gains(kelvin: Int, m1: DoubleArray, t1: Int, m2: DoubleArray, t2: Int): FloatArray {
        val k = if (t1 == t2) 0.0
        else ((1.0 / kelvin - 1.0 / t1) / (1.0 / t2 - 1.0 / t1)).coerceIn(0.0, 1.0)
        val (x, y) = xy(kelvin)
        val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val n = DoubleArray(3) { r ->
            (0..2).sumOf { c -> (m1[3 * r + c] * (1 - k) + m2[3 * r + c] * k) * xyz[c] }.coerceAtLeast(1e-3)
        }
        return floatArrayOf((n[1] / n[0]).toFloat().coerceIn(1f, 8f), 1f, (n[1] / n[2]).toFloat().coerceIn(1f, 8f))
    }
}
