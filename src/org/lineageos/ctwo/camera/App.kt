/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.app.Application
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        thread(name = "network") {
            try {
                Native.network(assets.open("clean.net").use { it.readBytes() }, File(codeCacheDir, "clean.bin").path)
            } catch (e: Exception) {
                // The engine does without it.
                Log.w("CtwoCamera", "network", e)
            }
        }
    }
}
