/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.graphics.Bitmap
import java.nio.ByteBuffer

/** Image engine in jni/. Handles must be destroyed by whoever creates them. */
object Native {
    init {
        System.loadLibrary("ctwocamera_jni")
    }

    /** Straightens what the lens bends, by the terms of [Lens.warp]. */
    @JvmStatic external fun unwarp(bmp: Bitmap, terms: FloatArray)

    /** Detail and grain of [now] against [before], and the share of blown light it got back. Null if the sizes differ. */
    @JvmStatic external fun compare(now: Bitmap, before: Bitmap): FloatArray?

    /** Gives [bmp] the colours of [reference], a small version of the same picture. */
    @JvmStatic external fun matchColor(bmp: Bitmap, reference: Bitmap)

    /** The most cores the engine takes, or 0 for all. */
    @JvmStatic external fun threads(most: Int)

    /** The network for the NPU that cleans the bursts, and the file where it can keep it compiled. */
    @JvmStatic external fun network(data: ByteArray, cache: String)

    @JvmStatic external fun burstCreate(w: Int, h: Int): Long
    @JvmStatic external fun burstAdd(handle: Long, raw: ByteBuffer, rowStride: Int): Boolean

    /**
     * params: black[4], white, noise S, noise O, cfa, wb[4], ccm[9], evGain, sharpen, localTone.
     * Returns the reference frame, used %, merge ms and develop ms.
     */
    @JvmStatic external fun burstDevelop(
        handle: Long, params: FloatArray, shading: FloatArray?, sw: Int, sh: Int, out: Bitmap,
    ): IntArray?
    @JvmStatic external fun burstRaw(handle: Long, out: ByteBuffer): Boolean
    @JvmStatic external fun burstDestroy(handle: Long)

    @JvmStatic external fun panoCreate(w: Int, h: Int, focalPx: Float): Long
    @JvmStatic external fun panoAdd(handle: Long, rgba: ByteBuffer, stride: Int): Int

    /** Width, height and ARGB pixels, or null when there is nothing to join. */
    @JvmStatic external fun panoFinish(handle: Long): IntArray?
    @JvmStatic external fun panoDestroy(handle: Long)

    @JvmStatic external fun stackCreate(w: Int, h: Int): Long
    @JvmStatic external fun stackAdd(handle: Long, rgba: ByteBuffer, stride: Int, lighten: Boolean)
    @JvmStatic external fun stackFinish(handle: Long, out: Bitmap, lighten: Boolean): Boolean
    @JvmStatic external fun stackDestroy(handle: Long)

    /** Corners TL, TR, BR, BL as x, y pairs, or null. */
    @JvmStatic external fun findPage(rgba: ByteBuffer, w: Int, h: Int): FloatArray?
    @JvmStatic external fun findPageBitmap(bitmap: Bitmap): FloatArray?
    @JvmStatic external fun scanPage(src: Bitmap, corners: FloatArray, out: Bitmap, clean: Boolean): Boolean

    /** look: saturation, contrast, warmth, fade, vignette, mono. */
    @JvmStatic external fun look(bitmap: Bitmap, look: FloatArray): Boolean
}
