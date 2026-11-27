package com.harvey.handcontrol

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var btnCamera: Button
    private lateinit var btnAccess: Button
    private lateinit var btnStart: Button
    private lateinit var txtStatus: TextView

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnCamera = findViewById(R.id.btnCamera)
        btnAccess = findViewById(R.id.btnAccess)
        btnStart = findViewById(R.id.btnStart)
        txtStatus = findViewById(R.id.txtStatus)

        btnCamera.setOnClickListener {
            val perms = mutableListOf(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            permLauncher.launch(perms.toTypedArray())
        }
        btnAccess.setOnClickListener {
            Toast.makeText(this, "Find \"Hand Control\" and turn it on", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btnStart.setOnClickListener {
            if (CameraService.running) {
                CameraService.stop(this)
            } else {
                when {
                    !hasCamera() -> Toast.makeText(this, "Allow camera first", Toast.LENGTH_SHORT).show()
                    !accessibilityOn() -> Toast.makeText(this, "Turn on Accessibility first", Toast.LENGTH_SHORT).show()
                    else -> {
                        CameraService.start(this)
                        Toast.makeText(this, "Started — show your hand to the front camera", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            btnStart.postDelayed({ refresh() }, 400)
        }

        val prefs = Prefs.get(this)
        val lblReach = findViewById<TextView>(R.id.lblReach)
        val seekReach = findViewById<SeekBar>(R.id.seekReach)
        val lblSmooth = findViewById<TextView>(R.id.lblSmooth)
        val seekSmooth = findViewById<SeekBar>(R.id.seekSmooth)

        // Reach: 5..35 %, stored as int
        seekReach.progress = prefs.getInt(Prefs.REACH, 20) - 5
        lblReach.text = "Sensitivity (less hand movement): ${seekReach.progress + 5}"
        seekReach.setOnSeekBarChangeListener(simpleSeek { v ->
            prefs.edit().putInt(Prefs.REACH, v + 5).apply()
            lblReach.text = "Sensitivity (less hand movement): ${v + 5}"
        })

        seekSmooth.progress = prefs.getInt(Prefs.SMOOTH, 5) - 1
        lblSmooth.text = "Smoothing (less shaky): ${seekSmooth.progress + 1}"
        seekSmooth.setOnSeekBarChangeListener(simpleSeek { v ->
            prefs.edit().putInt(Prefs.SMOOTH, v + 1).apply()
            lblSmooth.text = "Smoothing (less shaky): ${v + 1}"
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val cam = hasCamera()
        val acc = accessibilityOn()
        btnCamera.text = if (cam) "1. Camera allowed ✓" else "1. Allow camera"
        btnCamera.isEnabled = !cam
        btnAccess.text = if (acc) "2. Accessibility on ✓" else "2. Turn on Accessibility"
        btnStart.text = if (CameraService.running) "Stop" else "Start"
        txtStatus.text = when {
            CameraService.running -> "Tracking is on"
            cam && acc -> "Ready"
            else -> "Finish steps 1 and 2"
        }
    }

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun accessibilityOn(): Boolean {
        val me = ComponentName(this, HandControlService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { if (fromUser) onChange(progress) }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}
