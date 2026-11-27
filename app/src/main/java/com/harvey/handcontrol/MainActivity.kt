package com.harvey.handcontrol

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

object Perms {
    fun hasCamera(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun accessibilityOn(ctx: Context): Boolean {
        val me = ComponentName(ctx, HandControlService::class.java)
        val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    fun ready(ctx: Context) = hasCamera(ctx) && accessibilityOn(ctx)
}

/** Base for every screen: asks for the highest refresh rate. */
open class BaseActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Refresh.apply(this as Activity)
    }
}

class MainActivity : BaseActivity() {

    private lateinit var btnStart: MaterialButton
    private lateinit var txtStatus: TextView
    private lateinit var cardSetup: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.get(this).getBoolean(Prefs.ONBOARDED, false)) {
            startActivity(Intent(this, OnboardingActivity::class.java))
        }
        setContentView(R.layout.activity_main)
        btnStart = findViewById(R.id.btnStart)
        txtStatus = findViewById(R.id.txtStatus)
        cardSetup = findViewById(R.id.cardSetup)

        btnStart.setOnClickListener {
            if (CameraService.running) {
                CameraService.stop(this)
            } else if (!Perms.ready(this)) {
                startActivity(Intent(this, OnboardingActivity::class.java))
            } else {
                CameraService.start(this)
                Toast.makeText(this, "Show your hand to the front camera", Toast.LENGTH_SHORT).show()
            }
            btnStart.postDelayed({ refresh() }, 400)
        }
        findViewById<View>(R.id.btnSetup).setOnClickListener {
            startActivity(Intent(this, OnboardingActivity::class.java))
        }
        findViewById<View>(R.id.navGestures).setOnClickListener {
            startActivity(Intent(this, GesturesActivity::class.java))
        }
        findViewById<View>(R.id.navCalibrate).setOnClickListener {
            if (!Perms.hasCamera(this)) startActivity(Intent(this, OnboardingActivity::class.java))
            else startActivity(Intent(this, CalibrateActivity::class.java))
        }
        findViewById<View>(R.id.navSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val ready = Perms.ready(this)
        cardSetup.visibility = if (ready) View.GONE else View.VISIBLE
        val on = CameraService.running
        btnStart.text = if (on) "Stop" else "Start"
        btnStart.setBackgroundColor(ContextCompat.getColor(this, if (on) R.color.text else R.color.clay))
        btnStart.setTextColor(ContextCompat.getColor(this, if (on) R.color.bg else R.color.on_clay))
        txtStatus.text = when {
            on -> "Tracking — your hand is in control"
            ready -> "Ready when you are"
            else -> "A couple of permissions to go"
        }
    }
}
