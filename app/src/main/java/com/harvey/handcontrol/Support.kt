package com.harvey.handcontrol

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

object Prefs {
    const val NAME = "settings"
    const val REACH = "reach"             // 5..35 (%)
    const val SMOOTH = "smoothing"        // 1..10
    const val CURSOR_SIZE = "cursor_size" // 0 small, 1 medium, 2 large
    const val CURSOR_COLOR = "cursor_color" // clay, ivory, sky, mint
    const val HAND = "hand"               // auto, right, left
    const val HAPTICS = "haptics"
    const val BATTERY = "battery_saver"
    const val LABELS = "labels"
    const val ZOOM = "two_hand_zoom"
    const val FOLLOW = "cursor_follows"     // hand (palm) or finger (index tip)
    const val PINCH = "pinch_tightness"  // 1..10, higher = fingers must touch more firmly
    const val ONBOARDED = "onboarded"
    const val CALIBRATED = "calibrated"
    const val CAL_MINX = "cal_minx"
    const val CAL_MAXX = "cal_maxx"
    const val CAL_MINY = "cal_miny"
    const val CAL_MAXY = "cal_maxy"

    fun get(ctx: Context): SharedPreferences = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun calibration(ctx: Context): FloatArray? {
        val p = get(ctx)
        if (!p.getBoolean(CALIBRATED, false)) return null
        return floatArrayOf(
            p.getFloat(CAL_MINX, 0.2f), p.getFloat(CAL_MAXX, 0.8f),
            p.getFloat(CAL_MINY, 0.2f), p.getFloat(CAL_MAXY, 0.8f)
        )
    }

    fun followHand(ctx: Context) = get(ctx).getString(FOLLOW, "hand") != "finger"

    fun cursorColor(ctx: Context): Int = when (get(ctx).getString(CURSOR_COLOR, "clay")) {
        "ivory" -> 0xFFF5F0E8.toInt()
        "sky" -> 0xFF6AA8F7.toInt()
        "mint" -> 0xFF5DCFA0.toInt()
        else -> 0xFFD97757.toInt()
    }

    fun cursorScale(ctx: Context): Float = when (get(ctx).getInt(CURSOR_SIZE, 1)) {
        0 -> 0.75f
        2 -> 1.35f
        else -> 1f
    }
}

/** Keeps the screen at its highest refresh rate (e.g. 120 Hz) while our windows are visible. */
object Refresh {
    fun bestMode(display: Display?): Display.Mode? {
        val d = display ?: return null
        val cur = d.mode
        return d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate }
    }

    fun apply(lp: WindowManager.LayoutParams, display: Display?) {
        val m = bestMode(display) ?: return
        lp.preferredDisplayModeId = m.modeId
        lp.preferredRefreshRate = m.refreshRate
    }

    fun apply(activity: Activity) {
        val display: Display? = if (Build.VERSION.SDK_INT >= 30) activity.display
        else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay
        val lp = activity.window.attributes
        apply(lp, display)
        activity.window.attributes = lp
    }
}

object Haptics {
    fun tick(ctx: Context) {
        if (!Prefs.get(ctx).getBoolean(Prefs.HAPTICS, true)) return
        val v = ctx.getSystemService(Vibrator::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 29) v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            else v.vibrate(VibrationEffect.createOneShot(18, 120))
        } catch (_: Exception) {
        }
    }
}

/** Front camera → MediaPipe hand landmarks. Used by the background service and the calibration screen. */
class HandTracker(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val onFrame: (HandFrame?) -> Unit
) {
    var surfaceProvider: Preview.SurfaceProvider? = null
    @Volatile var batterySaver = true
    var onError: ((String) -> Unit)? = null

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var landmarker: HandLandmarker? = null
    @Volatile private var active = false
    private var provider: ProcessCameraProvider? = null
    private var lastTs = 0L
    @Volatile private var lastHandAt = 0L
    private var frameCount = 0

    fun start() {
        active = true
        lastHandAt = SystemClock.uptimeMillis()
        executor.execute {
            val lm = createLandmarker()
            landmarker = lm
            main.post {
                if (!active) return@post
                if (lm == null) onError?.invoke("Hand model failed to load") else bindCamera()
            }
        }
    }

    fun stop() {
        active = false
        runCatching { provider?.unbindAll() }
        val lm = landmarker
        landmarker = null
        executor.execute { runCatching { lm?.close() } }
        executor.shutdown()
    }

    private fun createLandmarker(): HandLandmarker? {
        for (delegate in listOf(Delegate.GPU, Delegate.CPU)) {
            try {
                val base = BaseOptions.builder()
                    .setModelAssetPath("hand_landmarker.task")
                    .setDelegate(delegate)
                    .build()
                val opts = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(base)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.5f)
                    .setMinHandPresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .setRunningMode(RunningMode.LIVE_STREAM)
                    .setResultListener { result, image ->
                        val lms = result.landmarks()
                        val sides = result.handedness()
                        val hands = ArrayList<Hand>(lms.size)
                        for (h in lms.indices) {
                            val l = lms[h]
                            val arr = FloatArray(42)
                            val zs = FloatArray(21)
                            for (i in 0 until 21) {
                                arr[i * 2] = l[i].x()
                                arr[i * 2 + 1] = l[i].y()
                                zs[i] = l[i].z()
                            }
                            val right = sides.getOrNull(h)?.firstOrNull()?.categoryName() == "Right"
                            hands.add(Hand(arr, right, zs))
                        }
                        if (hands.isNotEmpty()) lastHandAt = SystemClock.uptimeMillis()
                        val frame = if (hands.isEmpty()) null
                        else HandFrame(hands, image.width.toFloat() / image.height.toFloat())
                        main.post { if (active) onFrame(frame) }
                    }
                    .setErrorListener { e -> Log.e("HandControl", "MediaPipe error", e) }
                    .build()
                return HandLandmarker.createFromOptions(ctx, opts)
            } catch (e: Exception) {
                Log.w("HandControl", "Landmarker with $delegate failed", e)
            }
        }
        return null
    }

    private fun selector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
        ).build()

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            if (!active) return@addListener
            try {
                val p = future.get()
                provider = p
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    val lm = landmarker
                    val now = SystemClock.uptimeMillis()
                    frameCount++
                    // Battery saver: only look at every 3rd frame when no hand has been seen for 5 s
                    if (lm == null || (batterySaver && now - lastHandAt > 5000 && frameCount % 3 != 0)) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    val bmp = proxy.toBitmap()
                    val rot = proxy.imageInfo.rotationDegrees
                    proxy.close()
                    val m = Matrix().apply { postRotate(rot.toFloat()); postScale(-1f, 1f) }
                    val upright = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    var ts = now
                    if (ts <= lastTs) ts = lastTs + 1
                    lastTs = ts
                    try {
                        lm.detectAsync(BitmapImageBuilder(upright).build(), ts)
                    } catch (e: Exception) {
                        Log.w("HandControl", "detect failed", e)
                    }
                }
                p.unbindAll()
                val sp = surfaceProvider
                if (sp != null) {
                    val preview = Preview.Builder().setResolutionSelector(selector()).build()
                    preview.setSurfaceProvider(sp)
                    p.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis, preview)
                } else {
                    p.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                }
            } catch (e: Exception) {
                Log.e("HandControl", "Camera start failed", e)
                onError?.invoke("Camera failed to start")
            }
        }, ContextCompat.getMainExecutor(ctx))
    }
}
