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
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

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
    const val FOLLOW = "cursor_follows"     // hand (palm), finger (index tip) or eyes
    const val BLINK_TAP = "blink_tap"
    const val EYE_COEF = "eye_coef_3d"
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

    fun followHand(ctx: Context) = get(ctx).getString(FOLLOW, "hand") == "hand"
    fun eyeMode(ctx: Context) = get(ctx).getString(FOLLOW, "hand") == "eyes"

    fun eyeCoef(ctx: Context): FloatArray? {
        val s = get(ctx).getString(EYE_COEF, null) ?: return null
        val v = s.split(',').mapNotNull { it.toFloatOrNull() }
        return if (v.size == 8) v.toFloatArray() else null
    }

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

/** Front camera → MediaPipe hand (+ optional face/iris) landmarks. Used by the background service and the calibration screen. */
class HandTracker(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val onFrame: (HandFrame?) -> Unit
) {
    var surfaceProvider: Preview.SurfaceProvider? = null
    @Volatile var batterySaver = true
    /** Also track the face/eyes (loaded the first time it's needed). */
    @Volatile var faceEnabled = false
    var onError: ((String) -> Unit)? = null

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var landmarker: HandLandmarker? = null
    @Volatile private var faceLm: FaceLandmarker? = null
    private var faceTried = false
    @Volatile private var active = false
    private var provider: ProcessCameraProvider? = null
    private var lastTs = 0L
    @Volatile private var lastSeenAt = 0L
    private var frameCount = 0

    fun start() {
        active = true
        lastSeenAt = SystemClock.uptimeMillis()
        executor.execute {
            val lm = createHand()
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
        val fl = faceLm
        landmarker = null
        faceLm = null
        executor.execute { runCatching { lm?.close() }; runCatching { fl?.close() } }
        executor.shutdown()
    }

    private fun base(model: String, d: Delegate) =
        BaseOptions.builder().setModelAssetPath(model).setDelegate(d).build()

    private fun createHand(): HandLandmarker? {
        for (d in listOf(Delegate.GPU, Delegate.CPU)) {
            try {
                val opts = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(base("hand_landmarker.task", d))
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.5f)
                    .setMinHandPresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .setRunningMode(RunningMode.VIDEO)
                    .build()
                return HandLandmarker.createFromOptions(ctx, opts)
            } catch (e: Exception) {
                Log.w("HandControl", "Hand landmarker with $d failed", e)
            }
        }
        return null
    }

    private fun createFace(): FaceLandmarker? {
        for (d in listOf(Delegate.GPU, Delegate.CPU)) {
            try {
                val opts = FaceLandmarker.FaceLandmarkerOptions.builder()
                    .setBaseOptions(base("face_landmarker.task", d))
                    .setNumFaces(1)
                    .setOutputFaceBlendshapes(true)
                    .setOutputFacialTransformationMatrixes(true)
                    .setMinFaceDetectionConfidence(0.5f)
                    .setMinFacePresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .setRunningMode(RunningMode.VIDEO)
                    .build()
                return FaceLandmarker.createFromOptions(ctx, opts)
            } catch (e: Exception) {
                Log.w("HandControl", "Face landmarker with $d failed", e)
            }
        }
        return null
    }

    private fun selector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
        ).build()

    /** Runs on the camera thread: both models, synchronously, then one combined frame to the main thread. */
    private fun analyze(upright: Bitmap, ts: Long) {
        val lm = landmarker ?: return
        val img = BitmapImageBuilder(upright).build()
        val aspect = upright.width.toFloat() / upright.height.toFloat()
        val hands = ArrayList<Hand>(2)
        try {
            val r = lm.detectForVideo(img, ts)
            val lms = r.landmarks()
            val sides = r.handedness()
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
        } catch (e: Exception) {
            Log.w("HandControl", "hand detect failed", e)
        }

        var face: FaceData? = null
        if (faceEnabled) {
            if (faceLm == null && !faceTried) { faceTried = true; faceLm = createFace() }
            val fl = faceLm
            if (fl != null) {
                try {
                    val r = fl.detectForVideo(img, ts)
                    val pts = r.faceLandmarks().firstOrNull()
                    if (pts != null && pts.size >= 478) {
                        var bl = 0f
                        var br = 0f
                        r.faceBlendshapes().orElse(null)?.firstOrNull()?.forEach { c ->
                            when (c.categoryName()) {
                                "eyeBlinkLeft" -> bl = c.score()
                                "eyeBlinkRight" -> br = c.score()
                            }
                        }
                        fun x(i: Int) = pts[i].x()
                        fun y(i: Int) = pts[i].y()
                        val gx1 = (x(468) - x(33)) / (x(133) - x(33)).let { if (abs(it) < 1e-4f) 1e-4f else it }
                        val gx2 = (x(473) - x(362)) / (x(263) - x(362)).let { if (abs(it) < 1e-4f) 1e-4f else it }
                        val gy1 = (y(468) - y(159)) / (y(145) - y(159)).let { if (abs(it) < 1e-4f) 1e-4f else it }
                        val gy2 = (y(473) - y(386)) / (y(374) - y(386)).let { if (abs(it) < 1e-4f) 1e-4f else it }
                        // head pose: MediaPipe's metric face model gives position (cm) + rotation
                        val m = r.facialTransformationMatrixes().orElse(null)?.firstOrNull()
                        val ipd = hypot((x(468) - x(473)) * aspect, y(468) - y(473)).coerceAtLeast(1e-4f)
                        val midX = (x(468) + x(473)) / 2f
                        val midY = (y(468) + y(473)) / 2f
                        val tx: Float; val ty: Float; val dist: Float; val yaw: Float; val pitch: Float
                        if (m != null && m.size >= 16 && abs(m[14]) > 1f) {
                            tx = m[12]; ty = m[13]; dist = abs(m[14])
                            yaw = atan2(m[8], m[10]); pitch = atan2(-m[9], m[10])
                        } else {
                            // fallback: eye spacing tells distance (≈6.3 cm between pupils)
                            dist = 6.3f / ipd * 0.75f
                            tx = (midX - 0.5f) * dist; ty = (midY - 0.5f) * dist
                            yaw = (x(1) - midX) * aspect / ipd; pitch = (y(1) - midY) / ipd
                        }
                        face = FaceData((gx1 + gx2) / 2f, (gy1 + gy2) / 2f, x(1), y(1), bl, br, tx, ty, dist, yaw, pitch)
                    }
                } catch (e: Exception) {
                    Log.w("HandControl", "face detect failed", e)
                }
            }
        }

        if (hands.isNotEmpty() || face != null) lastSeenAt = SystemClock.uptimeMillis()
        val frame = if (hands.isEmpty() && face == null) null else HandFrame(hands, aspect, face)
        main.post { if (active) onFrame(frame) }
    }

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
                    val now = SystemClock.uptimeMillis()
                    frameCount++
                    // Battery saver: only look at every 3rd frame when nothing has been seen for 5 s
                    if (landmarker == null || (batterySaver && now - lastSeenAt > 5000 && frameCount % 3 != 0)) {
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
                    analyze(upright, ts)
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

/** Least-squares fit (with a tiny ridge) for the eye → screen mapping. rows = feature vectors, y = targets. */
object Fit {
    fun solve(rows: List<FloatArray>, y: List<Float>): FloatArray? {
        val n = rows.firstOrNull()?.size ?: return null
        val a = Array(n) { DoubleArray(n + 1) }
        for ((k, r) in rows.withIndex()) {
            for (i in 0 until n) {
                for (j in 0 until n) a[i][j] += r[i].toDouble() * r[j]
                a[i][n] += r[i].toDouble() * y[k]
            }
        }
        for (i in 1 until n) a[i][i] += 1e-4
        for (c in 0 until n) {
            var piv = c
            for (r in c + 1 until n) if (abs(a[r][c]) > abs(a[piv][c])) piv = r
            if (abs(a[piv][c]) < 1e-12) return null
            val t = a[c]; a[c] = a[piv]; a[piv] = t
            for (r in 0 until n) if (r != c) {
                val f = a[r][c] / a[c][c]
                for (k in c..n) a[r][k] -= f * a[c][k]
            }
        }
        return FloatArray(n) { (a[it][n] / a[it][it]).toFloat() }
    }
}
