/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * Improves the photos that are ready, one at a time, on half of the cores and at low priority. It
 * waits while photos are being taken, when the phone is warm, and when the battery is low.
 */
class ImproveService : Service() {
    @Volatile private var stop = false
    private var lastStart = 0

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        startForeground(1, note(getString(R.string.improving), 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        synchronized(lock) {
            lastStart = id
            if (worker == null) worker = thread(name = "improve") { work() }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(id: Int, type: Int) {
        // The rest goes on the next time the camera opens.
        stop = true
        stopSelf()
    }

    override fun onDestroy() {
        stop = true
        super.onDestroy()
    }

    private fun work() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val later = Later(this)
        val storage = Storage(this)
        val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CtwoCamera:improve")
        var made = 0
        try {
            while (!stop) {
                val ready = later.jobs().filter { it.go && !it.done && !it.failed }
                val next = ready.lastOrNull()
                if (next == null) {
                    // A start that arrives now must not find a worker about to end.
                    synchronized(lock) {
                        if (later.jobs().none { it.go && !it.done && !it.failed }) {
                            worker = null
                            stopSelf(lastStart)
                            return
                        }
                    }
                    continue
                }
                val why = reason()
                state = State(next.id.takeIf { why == 0 }, why)
                show(if (why == 0) getString(R.string.improving) else getString(why), made, made + ready.size)
                if (why != 0) {
                    changed()
                    SystemClock.sleep(if (why == R.string.wait_shooting) 500 else 5000)
                    continue
                }
                changed()
                awake.acquire(60_000)
                Native.threads((Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1))
                try {
                    next.improve(storage)
                    made++
                } catch (e: Throwable) {
                    Log.e(TAG, "improve ${next.id}", e)
                } finally {
                    Native.threads(0)
                    if (awake.isHeld) awake.release()
                }
            }
        } finally {
            synchronized(lock) { if (worker === Thread.currentThread()) worker = null }
            state = State(null, 0)
            changed()
        }
    }

    /** Why it cannot go on right now, or 0. */
    private fun reason(): Int {
        val power = getSystemService(PowerManager::class.java)
        val battery = getSystemService(BatteryManager::class.java)
        return when {
            recording || SystemClock.elapsedRealtime() - lastShot < 2500 -> R.string.wait_shooting
            power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> R.string.wait_heat
            !battery.isCharging && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) < 15 -> R.string.wait_battery
            else -> 0
        }
    }

    private fun show(text: String, made: Int, all: Int) =
        getSystemService(NotificationManager::class.java).notify(1, note(text, made, all))

    private fun note(text: String, made: Int, all: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("improve", getString(R.string.improve), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, ImproveActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "improve")
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle(text)
            .apply {
                if (all > 0) {
                    setContentText(getString(R.string.improve_count, made + 1, all))
                    setProgress(all, made, false)
                }
            }
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    /** The photo in progress, or why it waits. */
    class State(val id: String?, val why: Int)

    companion object {
        private const val TAG = "CtwoCamera"
        private val lock = Any()
        private var worker: Thread? = null
        /** When the last photo was taken, on the elapsed clock. */
        @Volatile var lastShot = 0L
        @Volatile var recording = false
        @Volatile var state = State(null, 0)
            private set
        /** Told on the worker thread when something moves. */
        val watchers = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

        fun changed() = watchers.forEach { it() }

        /** Goes on with what is ready. Needs an open screen, as any foreground service. */
        fun run(c: Context) {
            runCatching { c.startForegroundService(Intent(c, ImproveService::class.java)) }
                .onFailure { Log.w(TAG, "improve service", it) }
        }
    }
}
