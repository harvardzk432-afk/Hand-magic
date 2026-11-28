package com.harvey.handcontrol

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.camera.view.PreviewView
import com.google.android.material.button.MaterialButton
import kotlin.math.hypot

/** Live camera view with your hand skeleton, a gesture tester, and 4-corner cursor calibration. */
class CalibrateActivity : BaseActivity() {

    private lateinit var skeleton: SkeletonView
    private lateinit var target: CalibTargetView
    private lateinit var txtPose: TextView
    private lateinit var txtFingers: TextView
    private lateinit var txtInstruction: TextView
    private lateinit var btnCalib: MaterialButton
    private var tracker: HandTracker? = null
    private var restartService = false

    private lateinit var btnEyes: MaterialButton
    private var eyeStep = -1
    private var eyeStepStart = 0L
    private val eyeTargets = listOf(
        0.5f to 0.5f, 0.08f to 0.5f, 0.92f to 0.5f, 0.5f to 0.24f, 0.5f to 0.76f
    )
    private val eyeRows = ArrayList<FloatArray>()
    private val eyeRowsY = ArrayList<FloatArray>()
    private val eyeTx = ArrayList<Float>()
    private val eyeTy = ArrayList<Float>()
    private var step = -1
    private val captured = Array(4) { FloatArray(2) }
    private var stillX = 0f
    private var stillY = 0f
    private var stillStart = 0L

    private val followHand by lazy { Prefs.followHand(this) }
    private val cornerNames = arrayOf("top-left", "top-right", "bottom-right", "bottom-left")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibrate)
        skeleton = findViewById(R.id.skeleton)
        target = findViewById(R.id.target)
        txtPose = findViewById(R.id.txtPose)
        txtFingers = findViewById(R.id.txtFingers)
        txtInstruction = findViewById(R.id.txtInstruction)
        btnCalib = findViewById(R.id.btnCalib)
        val preview = findViewById<PreviewView>(R.id.preview)
        preview.scaleType = PreviewView.ScaleType.FIT_CENTER

        txtPose.text = "Show your hand"
        findViewById<MaterialButton>(R.id.btnDone).setOnClickListener { finish() }
        btnCalib.setOnClickListener { if (step < 0) startCalibration() else cancelCalibration() }
        btnEyes = findViewById(R.id.btnEyes)
        btnEyes.setOnClickListener { if (eyeStep < 0) startEyes() else stopEyes("Eye calibration cancelled.") }

        // the background tracker and this screen can't both use the camera
        if (CameraService.running) {
            restartService = true
            CameraService.stop(this)
        }
        val t = HandTracker(this, this) { frame -> onFrame(frame) }
        t.batterySaver = false
        t.faceEnabled = true
        t.surfaceProvider = preview.surfaceProvider
        t.onError = { msg -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        tracker = t
        // give the service a moment to release the camera
        preview.postDelayed({ if (!isFinishing) t.start() }, if (restartService) 600L else 0L)
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing && restartService && Perms.ready(this)) {
            restartService = false
            tracker?.stop()
            tracker = null
            preview().postDelayed({ CameraService.start(applicationContext) }, 500)
        }
    }

    private fun preview(): View = findViewById(R.id.preview)

    override fun onDestroy() {
        tracker?.stop()
        tracker = null
        super.onDestroy()
    }

    private fun startCalibration() {
        step = 0
        stillStart = SystemClock.uptimeMillis()
        btnCalib.text = "Cancel"
        target.corner = 0
        target.progress = 0f
        target.visibility = View.VISIBLE
        updateInstruction()
    }

    private fun cancelCalibration() {
        step = -1
        btnCalib.text = "Calibrate"
        target.corner = -1
        txtInstruction.text = "Calibration cancelled."
    }

    private fun updateInstruction() {
        val what = if (followHand) "Move your hand (index finger up)" else "Point your index finger"
        txtInstruction.text = "$what to where the ${cornerNames[step]} corner should be, and hold still. (${step + 1}/4)"
    }

    private fun onFrame(frame: HandFrame?) {
        skeleton.setFrame(frame)
        val face = frame?.face
        if (eyeStep >= 0) { eyeFrame(face); return }
        val hand = frame?.hands?.firstOrNull()
        if (hand == null && face != null) {
            txtPose.text = when {
                face.blinkL > 0.5f && face.blinkR > 0.5f -> "😌 Blink"
                face.blinkL > 0.6f && face.blinkR < 0.3f -> "😉 Wink (left)"
                face.blinkR > 0.6f && face.blinkL < 0.3f -> "😜 Wink (right)"
                else -> "👁 Eyes tracked"
            }
            txtFingers.text = "Distance ≈ " + face.dist.toInt() + " cm   ·   head " +
                Math.toDegrees(face.yaw.toDouble()).toInt() + "° / " + Math.toDegrees(face.pitch.toDouble()).toInt() + "°" +
                "\nEyes L " + String.format("%.2f", face.blinkL) + "  R " + String.format("%.2f", face.blinkR) + "  (1 = closed)"
            return
        }
        if (hand == null) {
            txtPose.text = "No hand in view"
            txtFingers.text = "Hold your hand 30–50 cm from the front camera"
            target.progress = 0f
            return
        }
        val f = HandFeatures(hand, frame.aspect)
        txtPose.text = Poses.describe(f)
        val names = arrayOf("Thumb", "Index", "Middle", "Ring", "Pinky")
        txtFingers.text = names.indices.joinToString("  ") { i ->
            names[i] + " " + when (f.states[i]) { 1 -> "↑"; 0 -> "↓"; else -> "·" }
        } + (if (frame.hands.size > 1) "   ·   2 hands" else "") +
            "\nPinch gap " + String.format("%.2f", f.pinch) + if (f.pinch < 0.17f) "  — touching ✓" else ""

        if (step in 0..3) {
            val now = SystemClock.uptimeMillis()
            val x = f.aimX(followHand)
            val y = f.aimY(followHand)
            if (f.states[1] == 1 && hypot(x - stillX, y - stillY) < 0.02f) {
                val p = (now - stillStart) / 900f
                target.progress = p.coerceAtMost(1f)
                if (p >= 1f) capture(x, y)
            } else {
                stillX = x; stillY = y
                stillStart = now
                target.progress = 0f
            }
        }
    }

    // ---------- eye calibration: look at 9 dots ----------
    private fun startEyes() {
        if (step >= 0) cancelCalibration()
        eyeRows.clear(); eyeRowsY.clear(); eyeTx.clear(); eyeTy.clear()
        eyeStep = 0
        eyeStepStart = SystemClock.uptimeMillis()
        btnEyes.text = "Cancel"
        skeleton.visibility = View.INVISIBLE
        target.setPoint(eyeTargets[0].first, eyeTargets[0].second)
        txtInstruction.text = "One-time setup: look at each dot until it fills (1/5). After this it works at any distance."
    }

    private fun stopEyes(msg: String) {
        eyeStep = -1
        btnEyes.text = "Eyes 👁"
        skeleton.visibility = View.VISIBLE
        target.setPoint(-1f, -1f)
        txtInstruction.text = msg
    }

    private fun eyeFrame(face: FaceData?) {
        val now = SystemClock.uptimeMillis()
        val t = now - eyeStepStart
        target.progress = ((t - 600) / 900f).coerceIn(0f, 1f)
        // skip the first 0.7 s (eyes still moving), then sample for ~1.1 s
        if (face != null && t > 600 && face.blinkL < 0.35f && face.blinkR < 0.35f) {
            eyeRows += face.featuresX()
            eyeRowsY += face.featuresY()
            eyeTx += eyeTargets[eyeStep].first
            eyeTy += eyeTargets[eyeStep].second
        }
        if (t < 1500) return
        Haptics.tick(this)
        eyeStep++
        eyeStepStart = now
        if (eyeStep < eyeTargets.size) {
            target.setPoint(eyeTargets[eyeStep].first, eyeTargets[eyeStep].second)
            txtInstruction.text = "Look at the dot until it fills (${eyeStep + 1}/5)."
            return
        }
        val cx = if (eyeRows.size >= 30) Fit.solve(eyeRows, eyeTx) else null
        val cy = if (eyeRowsY.size >= 30) Fit.solve(eyeRowsY, eyeTy) else null
        if (cx == null || cy == null) {
            stopEyes("Couldn't see your eyes well enough — try better light, face the camera, and keep your head still.")
            return
        }
        Prefs.get(this).edit().putString(Prefs.EYE_COEF, (cx + cy).joinToString(",")).apply()
        stopEyes("Eyes calibrated ✓  Saved for good — works near or far. Settings → Cursor follows → Eyes.")
    }

    private fun capture(x: Float, y: Float) {
        captured[step][0] = x
        captured[step][1] = y
        Haptics.tick(this)
        step++
        stillStart = SystemClock.uptimeMillis()
        stillX = -1f
        if (step < 4) {
            target.corner = step
            target.progress = 0f
            updateInstruction()
            return
        }
        val minX = (captured[0][0] + captured[3][0]) / 2f
        val maxX = (captured[1][0] + captured[2][0]) / 2f
        val minY = (captured[0][1] + captured[1][1]) / 2f
        val maxY = (captured[2][1] + captured[3][1]) / 2f
        step = -1
        target.corner = -1
        btnCalib.text = "Calibrate again"
        if (maxX - minX < 0.12f || maxY - minY < 0.12f) {
            txtInstruction.text = "That area was too small — try moving your finger further out to each corner."
            return
        }
        Prefs.get(this).edit()
            .putBoolean(Prefs.CALIBRATED, true)
            .putString("cal_mode", if (followHand) "hand" else "finger")
            .putFloat(Prefs.CAL_MINX, minX).putFloat(Prefs.CAL_MAXX, maxX)
            .putFloat(Prefs.CAL_MINY, minY).putFloat(Prefs.CAL_MAXY, maxY)
            .apply()
        txtInstruction.text = "Calibrated ✓  The cursor now fits your reach."
    }
}

/** Draws the detected hand skeleton over the camera preview. */
class SkeletonView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var frame: HandFrame? = null
    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD97757.toInt(); strokeWidth = 4 * dp; strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF5F0E8.toInt() }
    private val tip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD97757.toInt() }

    private val bones = intArrayOf(
        0, 1, 1, 2, 2, 3, 3, 4,
        0, 5, 5, 6, 6, 7, 7, 8,
        5, 9, 9, 10, 10, 11, 11, 12,
        9, 13, 13, 14, 14, 15, 15, 16,
        13, 17, 17, 18, 18, 19, 19, 20, 0, 17
    )

    fun setFrame(f: HandFrame?) {
        frame = f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val f = frame ?: return
        val a = f.aspect
        val vw = width.toFloat()
        val vh = height.toFloat()
        // fit the camera image (aspect a) inside the view, like the preview does
        val rw: Float
        val rh: Float
        if (vw / vh > a) { rh = vh; rw = vh * a } else { rw = vw; rh = vw / a }
        val ox = (vw - rw) / 2f
        val oy = (vh - rh) / 2f
        for (hand in f.hands) {
            val p = hand.pts
            fun px(i: Int) = ox + p[i * 2] * rw
            fun py(i: Int) = oy + p[i * 2 + 1] * rh
            var k = 0
            while (k < bones.size) {
                canvas.drawLine(px(bones[k]), py(bones[k]), px(bones[k + 1]), py(bones[k + 1]), line)
                k += 2
            }
            for (i in 0 until 21) {
                val isTip = i == 4 || i == 8 || i == 12 || i == 16 || i == 20
                canvas.drawCircle(px(i), py(i), if (isTip) 6 * dp else 4 * dp, if (isTip) tip else dot)
            }
        }
    }
}

/** The pulsing corner target shown during calibration. */
class CalibTargetView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var corner = -1
        set(v) { field = v; invalidate() }
    private var fx = -1f
    private var fy = -1f
    fun setPoint(x: Float, y: Float) { fx = x; fy = y; invalidate() }
    var progress = 0f
        set(v) { field = v; invalidate() }
    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5 * dp; strokeCap = Paint.Cap.ROUND; color = 0xFFD97757.toInt()
    }
    private val arc = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (corner < 0 && fx < 0f) return
        val inset = 44 * dp
        val x = if (fx >= 0f) fx * width else if (corner == 0 || corner == 3) inset else width - inset
        val y = if (fx >= 0f) fy * height else if (corner == 0 || corner == 1) inset + 60 * dp else height - inset - 160 * dp
        val pulse = ((SystemClock.uptimeMillis() % 1200) / 1200f)
        fill.color = Color.argb((90 * (1 - pulse)).toInt(), 217, 119, 87)
        canvas.drawCircle(x, y, 22 * dp + 18 * dp * pulse, fill)
        fill.color = 0xFFD97757.toInt()
        canvas.drawCircle(x, y, 12 * dp, fill)
        fill.color = 0xFFF5F0E8.toInt()
        canvas.drawCircle(x, y, 4 * dp, fill)
        if (progress > 0f) {
            val r = 26 * dp
            arc.set(x - r, y - r, x + r, y + r)
            canvas.drawArc(arc, -90f, 360f * progress, false, ring)
        }
        postInvalidateOnAnimation()
    }
}
