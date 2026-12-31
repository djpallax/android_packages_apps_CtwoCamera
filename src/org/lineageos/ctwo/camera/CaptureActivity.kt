/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.app.AlertDialog
import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.widget.ImageView
import java.util.concurrent.Executors

/** One photo or one video for another app. */
class CaptureActivity : MainActivity() {
    private val copier = Executors.newSingleThreadExecutor()
    private var asking = false

    override val only: Mode
        get() = if (intent?.action == MediaStore.ACTION_VIDEO_CAPTURE) Mode.VIDEO else Mode.PHOTO

    override fun onCreate(b: Bundle?) {
        setResult(RESULT_CANCELED)
        super.onCreate(b)
    }

    override fun onDestroy() {
        copier.shutdown()
        super.onDestroy()
    }

    override fun onSaved(uri: Uri, thumb: Bitmap?) {
        super.onSaved(uri, thumb)
        runOnUiThread {
            if (asking || isFinishing) return@runOnUiThread
            asking = true
            val picture = ImageView(this).apply {
                setImageBitmap(thumb)
                adjustViewBounds = true
            }
            AlertDialog.Builder(this)
                .setView(picture)
                .setCancelable(false)
                .setPositiveButton(R.string.use) { _, _ -> give(uri, thumb) }
                .setNegativeButton(R.string.retry) { _, _ ->
                    asking = false
                    copier.execute { contentResolver.delete(uri, null, null) }
                }
                .show()
        }
    }

    private fun give(uri: Uri, thumb: Bitmap?) {
        val out = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
        if (out == null) {
            if (only.video) setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            else setResult(RESULT_OK, Intent("inline-data").putExtra("data", thumb))
            return finish()
        }
        // Only write where the caller handed us access, never with our own permissions.
        val granted = out.scheme == ContentResolver.SCHEME_CONTENT &&
            intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0 &&
            intent.clipData?.let { c -> (0 until c.itemCount).any { c.getItemAt(it).uri == out } } == true
        copier.execute {
            val done = granted && runCatching {
                checkNotNull(contentResolver.openInputStream(uri)).use { from ->
                    checkNotNull(contentResolver.openOutputStream(out, "wt")).use { from.copyTo(it) }
                }
            }.onFailure { Log.e("CtwoCamera", "handing over", it) }.isSuccess
            // On failure the picture stays in the gallery.
            if (done) contentResolver.delete(uri, null, null)
            runOnUiThread {
                if (done) setResult(RESULT_OK, Intent().setData(out)) else onMessage(R.string.error_save)
                finish()
            }
        }
    }
}
