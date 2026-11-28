package com.harvey.handcontrol

import android.os.Bundle
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

class SettingsActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val p = Prefs.get(this)
        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }

        val lblReach = findViewById<TextView>(R.id.lblReach)
        val sReach = findViewById<Slider>(R.id.sliderReach)
        sReach.value = p.getInt(Prefs.REACH, 20).coerceIn(5, 35).toFloat()
        lblReach.text = "Sensitivity · ${sReach.value.toInt()}"
        sReach.addOnChangeListener { _, v, _ ->
            p.edit().putInt(Prefs.REACH, v.toInt()).apply()
            lblReach.text = "Sensitivity · ${v.toInt()}"
        }

        val lblSmooth = findViewById<TextView>(R.id.lblSmooth)
        val sSmooth = findViewById<Slider>(R.id.sliderSmooth)
        sSmooth.value = p.getInt(Prefs.SMOOTH, 5).coerceIn(1, 10).toFloat()
        lblSmooth.text = "Smoothing · ${sSmooth.value.toInt()}"
        sSmooth.addOnChangeListener { _, v, _ ->
            p.edit().putInt(Prefs.SMOOTH, v.toInt()).apply()
            lblSmooth.text = "Smoothing · ${v.toInt()}"
        }

        val lblPinch = findViewById<TextView>(R.id.lblPinch)
        val sPinch = findViewById<Slider>(R.id.sliderPinch)
        fun pinchText(v: Int) = "Pinch tightness · $v  " + when {
            v >= 8 -> "(fingers must press together)"
            v >= 5 -> "(fingers must touch)"
            else -> "(close is enough)"
        }
        sPinch.value = p.getInt(Prefs.PINCH, 7).coerceIn(1, 10).toFloat()
        lblPinch.text = pinchText(sPinch.value.toInt())
        sPinch.addOnChangeListener { _, v, _ ->
            p.edit().putInt(Prefs.PINCH, v.toInt()).apply()
            lblPinch.text = pinchText(v.toInt())
        }

        val txtCalib = findViewById<TextView>(R.id.txtCalib)
        val btnReset = findViewById<MaterialButton>(R.id.btnResetCalib)
        fun calibText() {
            val c = p.getBoolean(Prefs.CALIBRATED, false)
            txtCalib.text = if (c) "Calibrated ✓ (sensitivity is set by calibration)" else "Not calibrated"
            btnReset.isEnabled = c
        }
        calibText()
        btnReset.setOnClickListener {
            p.edit().putBoolean(Prefs.CALIBRATED, false).apply()
            calibText()
        }

        bindChips(R.id.chipsSize, mapOf(R.id.sizeS to "0", R.id.sizeM to "1", R.id.sizeL to "2"),
            p.getInt(Prefs.CURSOR_SIZE, 1).toString()) { p.edit().putInt(Prefs.CURSOR_SIZE, it.toInt()).apply() }
        bindChips(R.id.chipsColor, mapOf(R.id.colClay to "clay", R.id.colIvory to "ivory", R.id.colSky to "sky", R.id.colMint to "mint"),
            p.getString(Prefs.CURSOR_COLOR, "clay") ?: "clay") { p.edit().putString(Prefs.CURSOR_COLOR, it).apply() }
        bindChips(R.id.chipsHand, mapOf(R.id.handAuto to "auto", R.id.handRight to "right", R.id.handLeft to "left"),
            p.getString(Prefs.HAND, "auto") ?: "auto") { p.edit().putString(Prefs.HAND, it).apply() }

        bindChips(R.id.chipsFollow, mapOf(R.id.followHand to "hand", R.id.followFinger to "finger", R.id.followEyes to "eyes"),
            p.getString(Prefs.FOLLOW, "hand") ?: "hand") { p.edit().putString(Prefs.FOLLOW, it).apply() }

        bindSwitch(R.id.swBlink, Prefs.BLINK_TAP)
        bindSwitch(R.id.swZoom, Prefs.ZOOM)
        bindSwitch(R.id.swHaptics, Prefs.HAPTICS)
        bindSwitch(R.id.swLabels, Prefs.LABELS)
        bindSwitch(R.id.swBattery, Prefs.BATTERY)
    }

    private fun bindChips(groupId: Int, values: Map<Int, String>, current: String, save: (String) -> Unit) {
        val g = findViewById<ChipGroup>(groupId)
        values.entries.firstOrNull { it.value == current }?.let { g.check(it.key) }
        g.setOnCheckedStateChangeListener { _, ids ->
            val v = ids.firstOrNull()?.let { values[it] } ?: return@setOnCheckedStateChangeListener
            save(v)
        }
    }

    private fun bindSwitch(id: Int, key: String) {
        val p = Prefs.get(this)
        val s = findViewById<MaterialSwitch>(id)
        s.isChecked = p.getBoolean(key, true)
        s.setOnCheckedChangeListener { _, on -> p.edit().putBoolean(key, on).apply() }
    }
}
