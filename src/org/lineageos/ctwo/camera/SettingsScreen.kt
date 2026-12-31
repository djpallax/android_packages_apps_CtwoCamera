/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.hardware.camera2.CameraMetadata
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

/** Every setting with what it does, in groups. [closed] runs when the user leaves. */
class SettingsScreen(private val a: Activity, private val s: Settings, private val torchLevels: Int,
                     private val locate: (Boolean) -> Unit, private val closed: () -> Unit) {
    private class Option(val name: String, val text: Int)

    private val d = a.resources.displayMetrics.density
    private val page = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private lateinit var card: LinearLayout

    private fun dp(v: Int) = (v * d).roundToInt()

    fun show() {
        val dialog = Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar)
        val head = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("←", 24f, Color.WHITE).apply {
                gravity = Gravity.CENTER
                contentDescription = a.getString(R.string.back)
                background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, null)
                setOnClickListener { dialog.dismiss() }
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(label(a.getString(R.string.settings), 22f, Color.WHITE))
        }
        fill()
        dialog.setContentView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(head)
            addView(ScrollView(a).apply { addView(page) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            setOnApplyWindowInsetsListener { v, i ->
                val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, 0)
                page.setPadding(dp(16), 0, dp(16), b.bottom + dp(24))
                WindowInsets.CONSUMED
            }
        })
        dialog.setOnDismissListener { closed() }
        dialog.show()
    }

    private fun fill() {
        page.removeAllViews()

        group(R.string.group_photo)
        choice(R.string.improve, listOf(
            Option(a.getString(R.string.improve_off), R.string.improve_off_text),
            Option(a.getString(R.string.improve_now), R.string.improve_now_text),
            Option(a.getString(R.string.improve_later), R.string.improve_later_text),
        ), s.improve) { s.improve = it }
        line(a.getString(R.string.improve_list), a.getString(R.string.improve_list_text), label("›", 22f, GREY)) {
            a.startActivity(android.content.Intent(a, ImproveActivity::class.java))
        }
        flag(R.string.set_raw, R.string.set_raw_text, s.saveRaw) { s.saveRaw = it }
        flag(R.string.set_mirror, R.string.set_mirror_text, s.mirror) { s.mirror = it }
        flag(R.string.set_qr, R.string.set_qr_text, s.qr) { s.qr = it }

        group(R.string.group_video)
        val modes = listOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, Settings.STILL)
        choice(R.string.set_stabilization, listOf(
            Option(a.getString(R.string.stab_video), R.string.stab_video_text),
            Option(a.getString(R.string.stab_preview), R.string.stab_preview_text),
            Option(a.getString(R.string.stab_ois), R.string.stab_ois_text),
            Option(a.getString(R.string.stab_off), R.string.stab_off_text),
        ), modes.indexOf(s.stabilization)) { s.stabilization = modes[it] }
        flag(R.string.set_hlg, R.string.set_hlg_text, s.hlg) { s.hlg = it }
        flag(R.string.set_hevc, R.string.set_hevc_text, s.hevc) { s.hevc = it }
        choice(R.string.set_microphone, listOf(
            Option(a.getString(R.string.mic_camera), R.string.mic_camera_text),
            Option(a.getString(R.string.mic_raw), R.string.mic_raw_text),
            Option(a.getString(R.string.mic_voice), R.string.mic_voice_text),
        ), s.microphone) { s.microphone = it }

        group(R.string.group_pro)
        flag(R.string.flat_long, R.string.flat_text, s.flat) { s.flat = it }
        flag(R.string.set_histogram, R.string.set_histogram_text, s.histogram) { s.histogram = it }
        flag(R.string.set_peaking, R.string.set_peaking_text, s.peaking) { s.peaking = it }
        flag(R.string.set_zebra, R.string.set_zebra_text, s.zebra) { s.zebra = it }
        flag(R.string.set_false_color, R.string.set_false_color_text, s.falseColor) { s.falseColor = it }

        group(R.string.group_screen)
        flag(R.string.set_grid, R.string.set_grid_text, s.grid) { s.grid = it }
        flag(R.string.set_level, R.string.set_level_text, s.level) { s.level = it }
        flag(R.string.set_sound, R.string.set_sound_text, s.sound) { s.sound = it }
        if (torchLevels > 1) choice(R.string.set_torch, (1..torchLevels).map { Option("$it", 0) },
            (s.torch - 1).coerceIn(0, torchLevels - 1)) { s.torch = it + 1 }

        group(R.string.group_more)
        flag(R.string.set_location, R.string.set_location_text, s.location) {
            s.location = it
            locate(it)
        }
        flag(R.string.set_telemetry, R.string.set_telemetry_text, s.telemetry) { s.telemetry = it }
        line(a.getString(R.string.set_reset), a.getString(R.string.set_reset_text), null) {
            AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.set_reset)
                .setMessage(R.string.set_reset_ask)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.set_reset_do) { _, _ ->
                    s.reset()
                    fill()
                }
                .show()
        }
    }

    private fun label(t: String, size: Float, color: Int) = TextView(a).apply {
        text = t
        textSize = size
        setTextColor(color)
    }

    private fun group(title: Int) {
        page.addView(label(a.getString(title), 14f, ACCENT).apply { setPadding(dp(16), dp(24), dp(16), dp(8)) })
        card = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(0xFF1C1C1E.toInt()) }
            clipToOutline = true
        }
        page.addView(card)
    }

    /** A row with a title, what it does, and maybe something at the end. */
    private fun line(title: String, text: String, end: View?, click: () -> Unit): TextView {
        val under = label(text, 13f, GREY).apply { setPadding(0, dp(2), 0, 0) }
        card.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), null, View(a).background)
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(title, 16f, Color.WHITE))
                addView(under)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            end?.let { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(16) }) }
            setOnClickListener { click() }
        })
        return under
    }

    private fun flag(title: Int, text: Int, value: Boolean, set: (Boolean) -> Unit) {
        val switch = Switch(a).apply {
            isChecked = value
            contentDescription = a.getString(title)
            setOnCheckedChangeListener { _, v -> set(v) }
        }
        line(a.getString(title), a.getString(text), switch) { switch.toggle() }
    }

    private fun choice(title: Int, options: List<Option>, now: Int, set: (Int) -> Unit) {
        var at = now
        lateinit var under: TextView
        under = line(a.getString(title), options.getOrNull(at)?.name ?: "", label("›", 22f, GREY)) {
            lateinit var box: AlertDialog
            val list = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), 0)
            }
            options.forEachIndexed { i, o ->
                list.addView(LinearLayout(a).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    addView(RadioButton(a).apply {
                        isChecked = i == at
                        isClickable = false
                        contentDescription = o.name
                    })
                    addView(LinearLayout(a).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(8), 0, 0, 0)
                        addView(label(o.name, 16f, Color.WHITE))
                        if (o.text != 0) addView(label(a.getString(o.text), 13f, GREY))
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    setOnClickListener {
                        at = i
                        set(i)
                        under.text = o.name
                        box.dismiss()
                    }
                })
            }
            box = AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setView(ScrollView(a).apply { addView(list) })
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private companion object {
        const val ACCENT = 0xFFFFC24B.toInt()
        const val GREY = 0xFFA8A8AE.toInt()
    }
}
