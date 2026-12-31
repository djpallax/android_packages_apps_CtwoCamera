/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CaptureResult
import android.location.Location
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves to DCIM/Camera through MediaStore. */
class Storage(private val context: Context) {
    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())

    /** Creates a pending item; [finish] or [discard] must follow. */
    fun create(name: String, mime: String): Uri {
        val video = mime.startsWith("video/")
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera")
            put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val root = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return checkNotNull(context.contentResolver.insert(root, v)) { "MediaStore insert" }
    }

    fun finish(uri: Uri) {
        context.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
    }

    fun discard(uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    fun write(name: String, mime: String, body: (OutputStream) -> Unit): Uri {
        val uri = create(name, mime)
        try {
            checkNotNull(context.contentResolver.openOutputStream(uri)) { "openOutputStream" }.use(body)
            finish(uri)
            return uri
        } catch (e: Throwable) {
            discard(uri)
            throw e
        }
    }

    /** Encodes a bitmap that still has to be rotated, with the EXIF data we know. */
    fun writeBitmap(name: String, bmp: Bitmap, rotation: Int, mirror: Boolean, exif: Map<String, String>,
                    where: Location?): Uri {
        val upright = if (rotation % 360 == 0 && !mirror) bmp else {
            val m = Matrix().apply {
                postRotate(rotation.toFloat())
                if (mirror) postScale(-1f, 1f)
            }
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val uri = create(name, "image/jpeg")
        try {
            checkNotNull(context.contentResolver.openOutputStream(uri)) { "openOutputStream" }.use {
                check(upright.compress(Bitmap.CompressFormat.JPEG, 96, it)) { "compress" }
            }
            tag(uri, exif, where)
            finish(uri)
            return uri
        } catch (e: Throwable) {
            discard(uri)
            throw e
        } finally {
            if (upright !== bmp) upright.recycle()
        }
    }

    private fun tag(uri: Uri, exif: Map<String, String>, where: Location?) {
        context.contentResolver.openFileDescriptor(uri, "rw")?.use { fd ->
            val e = ExifInterface(fd.fileDescriptor)
            exif.forEach { (k, v) -> e.setAttribute(k, v) }
            e.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            if (where != null) {
                fun dms(v: Double): String {
                    val a = Math.abs(v)
                    val m = (a - a.toInt()) * 60
                    return "${a.toInt()}/1,${m.toInt()}/1,${Math.round((m - m.toInt()) * 60000)}/1000"
                }
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(where.latitude))
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (where.latitude < 0) "S" else "N")
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(where.longitude))
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (where.longitude < 0) "W" else "E")
            }
            e.saveAttributes()
        }
    }

    companion object {
        fun exif(lens: Lens, r: CaptureResult?): Map<String, String> = buildMap {
            put(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            put(ExifInterface.TAG_MODEL, Build.MODEL)
            put(ExifInterface.TAG_DATETIME, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT).format(Date()))
            put(ExifInterface.TAG_DATETIME_ORIGINAL, getValue(ExifInterface.TAG_DATETIME))
            put(ExifInterface.TAG_F_NUMBER, lens.aperture.toString())
            put(ExifInterface.TAG_FOCAL_LENGTH, "${Math.round(lens.focal * 1000)}/1000")
            put(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, lens.equivalent.toString())
            r?.get(CaptureResult.SENSOR_SENSITIVITY)?.let { put(ExifInterface.TAG_ISO_SPEED_RATINGS, it.toString()) }
            r?.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { put(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        }
    }
}
