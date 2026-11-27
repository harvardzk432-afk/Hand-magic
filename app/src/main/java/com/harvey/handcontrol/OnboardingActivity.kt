package com.harvey.handcontrol

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import android.widget.ViewFlipper
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton

/** First-run setup wizard: welcome → camera → accessibility → placement/calibration. */
class OnboardingActivity : BaseActivity() {

    private lateinit var flipper: ViewFlipper
    private lateinit var txtStep: TextView
    private lateinit var btnNext: MaterialButton
    private lateinit var btnBack: MaterialButton
    private lateinit var btnCamera: MaterialButton
    private lateinit var btnAccess: MaterialButton

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)
        flipper = findViewById(R.id.flipper)
        txtStep = findViewById(R.id.txtStep)
        btnNext = findViewById(R.id.btnObNext)
        btnBack = findViewById(R.id.btnObBack)
        btnCamera = findViewById(R.id.btnObCamera)
        btnAccess = findViewById(R.id.btnObAccess)

        btnCamera.setOnClickListener {
            val perms = mutableListOf(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            permLauncher.launch(perms.toTypedArray())
        }
        btnAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.btnObAppInfo).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
        findViewById<MaterialButton>(R.id.btnObCalibrate).setOnClickListener {
            finishOnboarding()
            startActivity(Intent(this, CalibrateActivity::class.java))
        }
        btnNext.setOnClickListener {
            if (flipper.displayedChild == flipper.childCount - 1) finishOnboarding()
            else { flipper.showNext(); refresh() }
        }
        btnBack.setOnClickListener {
            if (flipper.displayedChild > 0) { flipper.showPrevious(); refresh() } else finish()
        }
        // jump to the first unfinished step
        if (Prefs.get(this).getBoolean(Prefs.ONBOARDED, false)) {
            flipper.displayedChild = when {
                !Perms.hasCamera(this) -> 1
                !Perms.accessibilityOn(this) -> 2
                else -> 3
            }
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun finishOnboarding() {
        Prefs.get(this).edit().putBoolean(Prefs.ONBOARDED, true).apply()
        finish()
    }

    private fun refresh() {
        val i = flipper.displayedChild
        txtStep.text = "Step ${i + 1} of ${flipper.childCount}"
        val cam = Perms.hasCamera(this)
        val acc = Perms.accessibilityOn(this)
        btnCamera.text = if (cam) "Camera allowed ✓" else "Allow camera"
        btnCamera.isEnabled = !cam
        btnAccess.text = if (acc) "Accessibility on ✓" else "Open accessibility settings"
        btnNext.text = when {
            i == flipper.childCount - 1 -> "Finish"
            i == 1 && !cam -> "Skip"
            i == 2 && !acc -> "Skip"
            else -> "Next"
        }
        btnBack.text = if (i == 0) "Close" else "Back"
    }
}
