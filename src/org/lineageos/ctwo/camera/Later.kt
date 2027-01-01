/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Photos waiting to be improved. Each has a folder with its RAW burst and what is needed to develop
 * it, so nothing depends on the camera, on memory, or on the app staying alive. The photo itself is
 * already in the gallery; its content changes only once the better one is complete, and the first
 * one is kept here.
 */
class Later(private val context: Context) {
    /** Bursts go to a folder a computer can read after the improvement, to train the network with them. */
    private val keep get() = Settings(context).telemetry
    val taste = Taste(context.filesDir)
    private val root = File(context.filesDir, "later").apply { mkdirs() }

    /** A folder is a job only once [INFO] exists: it is written last. */
    inner class Job(val dir: File, private val info: JSONObject) {
        val id: String = dir.name
        val uri: Uri = Uri.parse(info.getString("uri"))
        val taken = info.getLong("taken")
        val frames = info.getInt("frames")
        /** Ready to improve: by itself, or because the user said so. */
        val go get() = File(dir, GO).exists()
        val done get() = info.optBoolean("done")
        /** The photo of the camera was already as good, and stays. */
        val kept get() = info.optBoolean("kept")
        val failed get() = info.optInt("tries") >= 2
        val original get() = File(dir, FIRST)

        fun start() {
            info.put("tries", 0)
            save(dir, info)
            File(dir, GO).createNewFile()
        }

        fun wait() = File(dir, GO).delete()

        /** Forgets the burst, or the first version when it is done. The photo stays as it is. */
        fun drop() = dir.deleteRecursively()

        /** The improved version, while there is one here. */
        val better get() = File(dir, BETTER)

        private val shot: Taste.Shot? get() = floats("gain")?.let {
            Taste.Shot(it[0], it[1], it[2], info.optInt("iso", 400), info.optDouble("zoomed", 1.0).toFloat())
        }

        /** The user prefers the improved version, or the one of the camera: that one goes to the gallery. */
        fun choose(improved: Boolean, storage: Storage) {
            if (improved == kept) {
                if (!better.exists()) {
                    val t = File(dir, "$BETTER.new")
                    checkNotNull(context.contentResolver.openInputStream(uri)).use { i -> FileOutputStream(t).use { i.copyTo(it) } }
                    if (!t.renameTo(better)) throw IOException("rename")
                }
                info.put("uri", place(if (improved) better else original, storage).toString()).put("kept", !improved)
            }
            info.put("chosen", true)
            save(dir, info)
            shot?.let { taste.learn(id, it, improved) }
        }

        val chosen get() = info.optBoolean("chosen")

        /** Replaces the photo, unless someone edited it: then theirs stays and this goes next to it. */
        private fun place(from: File, storage: Storage): Uri {
            val now = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            if (now == original.length() || now == better.length()) {
                copy(from, uri)
                return uri
            }
            return storage.write("${info.getString("name")}_2.jpg", "image/jpeg") { o -> from.inputStream().use { it.copyTo(o) } }
        }

        /** Merges, develops, and replaces the photo. */
        fun improve(storage: Storage) {
            info.put("tries", info.optInt("tries") + 1)
            save(dir, info)
            if (!info.optBoolean("ready")) {
                if (!develop(better)) {
                    info.put("kept", true).put("done", true)
                    save(dir, info)
                    release()
                    File(dir, GO).delete()
                    return
                }
                info.put("ready", true)
                save(dir, info)
            }
            val now = try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            } catch (_: FileNotFoundException) {
                // The user deleted the photo.
                drop()
                return
            }
            // Someone edited it meanwhile: leave theirs alone.
            val target = if (now == info.getLong("bytes") || info.optBoolean("replacing")) {
                info.put("replacing", true)
                save(dir, info)
                copy(better, uri)
                uri
            } else {
                storage.write("${info.getString("name")}_2.jpg", "image/jpeg") { o -> better.inputStream().use { it.copyTo(o) } }
            }
            info.put("uri", target.toString()).put("done", true)
            save(dir, info)
            release()
            File(dir, GO).delete()
        }

        /** The burst is no longer needed here. */
        private fun release() {
            val raw = File(dir, RAW)
            val to = File(context.getExternalFilesDir(null), "bursts/$id")
            if (keep && room) try {
                to.mkdirs()
                // The description goes last: a folder without it was cut halfway.
                for (f in listOf(raw, original, File(dir, INFO))) f.copyTo(File(to, f.name), overwrite = true)
            } catch (e: IOException) {
                Log.w(TAG, "$id: not kept", e)
                to.deleteRecursively()
            }
            raw.delete()
        }

        /** False when the user would rather have what the camera made. */
        private fun develop(out: File): Boolean {
            val w = info.getInt("w")
            val h = info.getInt("h")
            val one = w * h * 2L
            val burst = Native.burstCreate(w, h)
            var bmp: Bitmap? = null
            try {
                RandomAccessFile(File(dir, RAW), "r").use { f ->
                    for (i in 0 until frames) {
                        check(Native.burstAdd(burst, f.channel.map(FileChannel.MapMode.READ_ONLY, i * one, one), w * 2))
                    }
                }
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val s = checkNotNull(Native.burstDevelop(burst, floats("params")!!, floats("shading"),
                    info.optInt("sw"), info.optInt("sh"), bmp)) { "develop" }
                Log.i(TAG, "$id: used ${s[1]} %, merge ${s[2]} ms, develop ${s[3]} ms")
                floats("warp")?.let { Native.unwarp(bmp, it) }
                bmp = framed(bmp, info.getDouble("zoom").toFloat(), info.getDouble("aspect").toFloat())
                floats("look")?.let { Native.look(bmp, it) }
                bmp = turned(bmp, info.getInt("turn"), info.optBoolean("mirror"))
                reference()?.let { Native.matchColor(bmp, it); it.recycle() }
                val good = worth(bmp)
                FileOutputStream(out).use {
                    check(bmp.compress(Bitmap.CompressFormat.JPEG, 96, it)) { "compress" }
                    it.fd.sync()
                }
                sameTags(original, out)
                return good
            } finally {
                Native.burstDestroy(burst)
                bmp?.recycle()
            }
        }

        /** With plenty of light there is little to clean, and the camera finishes its photos well. */
        private fun worth(bmp: Bitmap): Boolean {
            val first = BitmapFactory.decodeFile(original.path)?.let { turned(it, turnOf(ExifInterface(original.path)), false) }
                ?: return true
            val g = Native.compare(bmp, first)
            first.recycle()
            if (g == null) return true
            val (detail, grain, back) = g
            val e = ExifInterface(original.path)
            info.put("gain", array(g)).put("iso", e.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 400))
            val s = shot ?: return true
            val likes = taste.likes(s)
            Log.i(TAG, "$id: detail x%.2f grain x%.2f recovered %.1f %%, liked %.0f %%".format(detail, grain, back * 100, likes * 100))
            return likes > 0.5f
        }

        /** The photo of the camera, small and upright: its colours are the ones the user saw. */
        private fun reference(): Bitmap? {
            val b = BitmapFactory.decodeFile(original.path, BitmapFactory.Options().apply { inSampleSize = 8 }) ?: return null
            return turned(b, turnOf(ExifInterface(original.path)), false)
        }

        private fun floats(key: String): FloatArray? =
            info.optJSONArray(key)?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
    }

    /** A burst being written. Nothing is kept unless [commit] is reached. */
    inner class Draft(private val w: Int, private val h: Int) {
        private val dir = File(root, System.currentTimeMillis().toString()).apply { mkdirs() }
        private val out = FileOutputStream(File(dir, RAW))
        private var frames = 0

        fun add(raw: java.nio.ByteBuffer, stride: Int) {
            val row = w * 2
            if (stride == row) raw.limit(row * h)
            if (stride == row) while (raw.hasRemaining()) out.channel.write(raw)
            else for (y in 0 until h) {
                raw.limit(y * stride + row).position(y * stride)
                while (raw.hasRemaining()) out.channel.write(raw)
            }
            frames++
        }

        fun cancel() {
            runCatching { out.close() }
            dir.deleteRecursively()
        }

        /** [info] holds what [Job] reads. The first version is copied before anything can change it. */
        fun commit(uri: Uri, name: String, info: JSONObject, go: Boolean) {
            out.close()
            if (frames < 2) return cancel()
            val first = File(dir, FIRST)
            checkNotNull(context.contentResolver.openInputStream(uri)).use { from ->
                FileOutputStream(first).use { from.copyTo(it); it.fd.sync() }
            }
            info.put("uri", uri.toString()).put("name", name).put("bytes", first.length())
                .put("w", w).put("h", h).put("frames", frames).put("taken", System.currentTimeMillis())
            if (go) File(dir, GO).createNewFile()
            save(dir, info)
        }
    }

    /** Room for a burst, leaving plenty for everything else. */
    val room get() = root.usableSpace > 6_000_000_000L

    /** Newest first. */
    fun jobs(): List<Job> = root.listFiles().orEmpty().sortedByDescending { it.name }.mapNotNull { d ->
        runCatching { Job(d, JSONObject(File(d, INFO).readText())) }.getOrNull()
    }

    fun waiting() = jobs().filter { !it.done }

    /** Removes bursts cut halfway, and first versions after a month. */
    fun tidy() {
        val old = System.currentTimeMillis() - 30L * 24 * 3600_000
        val jobs = jobs().associateBy { it.id }
        for (d in root.listFiles().orEmpty()) {
            val j = jobs[d.name]
            // One without a job may still be on its way.
            val cut = j == null && System.currentTimeMillis() - (d.name.toLongOrNull() ?: 0) > 60_000
            if (cut || (j != null && j.done && j.taken < old)) d.deleteRecursively()
        }
    }

    private fun save(dir: File, info: JSONObject) {
        val t = File(dir, "$INFO.new")
        FileOutputStream(t).use { it.write(info.toString().toByteArray()); it.fd.sync() }
        if (!t.renameTo(File(dir, INFO))) throw IOException("rename")
    }

    private fun copy(from: File, to: Uri) {
        checkNotNull(context.contentResolver.openOutputStream(to, "wt")).use { o -> from.inputStream().use { it.copyTo(o) } }
    }

    companion object {
        private const val TAG = "CtwoCamera"
        private const val INFO = "info.json"
        private const val RAW = "burst.raw"
        private const val FIRST = "first.jpg"
        private const val BETTER = "better.jpg"
        private const val GO = "go"

        /** Clockwise degrees the picture has to be turned to stand upright. */
        fun turnOf(e: ExifInterface) = when (e.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }

        fun array(v: FloatArray) = JSONArray().apply { v.forEach { put(it.toDouble()) } }

        /** RAW always covers the whole sensor: cut it to the zoom and shape on screen. */
        fun framed(b: Bitmap, zoom: Float, aspect: Float): Bitmap {
            var w = b.width / zoom
            var h = b.height / zoom
            if (w / h > aspect) w = h * aspect else h = w / aspect
            val cw = w.toInt().coerceIn(64, b.width)
            val ch = h.toInt().coerceIn(64, b.height)
            if (b.width - cw < 16 && b.height - ch < 16) return b
            val c = Bitmap.createBitmap(b, (b.width - cw) / 2, (b.height - ch) / 2, cw, ch)
            b.recycle()
            return if (c.isMutable) c else c.copy(Bitmap.Config.ARGB_8888, true).also { c.recycle() }
        }

        private fun turned(b: Bitmap, degrees: Int, mirror: Boolean): Bitmap {
            if (degrees % 360 == 0 && !mirror) return b
            val m = android.graphics.Matrix().apply {
                postRotate(degrees.toFloat())
                if (mirror) postScale(-1f, 1f)
            }
            return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true).also { if (it !== b) b.recycle() }
        }

        /** The improved photo was taken when, where and how the first one was. */
        private fun sameTags(from: File, to: File) {
            val a = ExifInterface(from.path)
            val b = ExifInterface(to.path)
            for (t in TAGS) a.getAttribute(t)?.let { b.setAttribute(t, it) }
            b.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            b.saveAttributes()
        }

        private val TAGS = arrayOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        )
    }
}
