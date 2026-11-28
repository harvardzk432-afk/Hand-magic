package com.harvey.handcontrol

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

class HandControlService : AccessibilityService(), GestureEngine.Output {

    private var wm: WindowManager? = null
    private var cursorView: CursorView? = null
    private var overlayRoot: FrameLayout? = null
    private var labelView: TextView? = null
    private val engine = GestureEngine(this)
    private var screenW = 1080
    private var screenH = 2400
    private var cursorSizePx = 0
    private var showLabels = true
    private var currentPkg: String? = null
    private var torchOn = false

    // 120 Hz renderer: camera gives ~30 positions/s, the cursor glides between them every screen refresh
    private var tgtX = 0f
    private var tgtY = 0f
    private var tgtTime = 0L
    private var velX = 0f
    private var velY = 0f
    private var rX = 0f
    private var rY = 0f
    private var hasTarget = false
    private var looping = false
    private var lastFrameMs = 0L
    private val vsync = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!looping) return
            renderFrame()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // continued-stroke state for press/drag
    private var stroke: GestureDescription.StrokeDescription? = null
    private var inFlight = false
    private var pendingX = Float.NaN
    private var pendingY = Float.NaN
    private var pendingUp = false
    private var lastX = 0f
    private var lastY = 0f
    private var lastSend = 0L
    private var jitter = 1f

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> loadSettings() }
    private val hideLabel = Runnable { labelView?.visibility = View.GONE }

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        updateScreenSize()
        addOverlays()
        loadSettings()
        Prefs.get(this).registerOnSharedPreferenceChangeListener(prefListener)
        HandBridge.onFrame = { frame -> engine.process(frame, SystemClock.uptimeMillis(), screenW, screenH) }
        HandBridge.onStopped = { engine.stop() }
        runCatching {
            (getSystemService(CAMERA_SERVICE) as CameraManager).registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { torchOn = enabled }
            }, null)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui") return
        currentPkg = pkg
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenSize()
    }

    override fun onDestroy() {
        HandBridge.onFrame = null
        HandBridge.onStopped = null
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        looping = false
        overlayRoot?.let { runCatching { wm?.removeView(it) } }
        labelView?.let { runCatching { wm?.removeView(it) } }
        cursorView = null
        labelView = null
        super.onDestroy()
    }

    private fun loadSettings() {
        val p = Prefs.get(this)
        engine.reach = p.getInt(Prefs.REACH, 20) / 100f
        engine.smoothing = p.getInt(Prefs.SMOOTH, 5)
        engine.calib = Prefs.calibration(this)
        engine.handPref = p.getString(Prefs.HAND, "auto") ?: "auto"
        engine.zoomEnabled = p.getBoolean(Prefs.ZOOM, true)
        engine.pinchTightness = p.getInt(Prefs.PINCH, 7)
        engine.eyeMode = Prefs.eyeMode(this)
        engine.eyeCoef = Prefs.eyeCoef(this)
        engine.blinkTap = p.getBoolean(Prefs.BLINK_TAP, true)
        val follow = Prefs.followHand(this)
        if (follow != engine.followHand) {
            engine.followHand = follow
            // calibration was recorded for the other mode — fall back to sensitivity until recalibrated
            if (p.getString("cal_mode", "finger") != (if (follow) "hand" else "finger")) engine.calib = null
        } else if (p.getString("cal_mode", "finger") != (if (follow) "hand" else "finger")) engine.calib = null
        showLabels = p.getBoolean(Prefs.LABELS, true)
        cursorView?.color = Prefs.cursorColor(this)
        val newSize = (76 * resources.displayMetrics.density * Prefs.cursorScale(this)).toInt()
        if (newSize != cursorSizePx) {
            cursorSizePx = newSize
            cursorView?.scale = Prefs.cursorScale(this)
            cursorView?.layoutParams = FrameLayout.LayoutParams(newSize, newSize)
        }
    }

    private fun display(): Display? =
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)

    private fun updateScreenSize() {
        val w = wm ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            val b = w.maximumWindowMetrics.bounds
            screenW = b.width(); screenH = b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            w.defaultDisplay.getRealMetrics(dm)
            screenW = dm.widthPixels; screenH = dm.heightPixels
        }
    }

    private fun overlayParams(width: Int, height: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        // Ask for the highest refresh rate (120 Hz) instead of letting the phone fall back to 60 Hz
        Refresh.apply(lp, display())
        return lp
    }

    /** Transparent layer that never takes touches; the cursor slides on it via GPU translation every refresh. */
    private fun addOverlays() {
        cursorSizePx = (76 * resources.displayMetrics.density * Prefs.cursorScale(this)).toInt()
        val root = FrameLayout(this)
        val view = CursorView(this)
        view.color = Prefs.cursorColor(this)
        view.scale = Prefs.cursorScale(this)
        view.visibility = View.GONE
        root.addView(view, FrameLayout.LayoutParams(cursorSizePx, cursorSizePx))
        if (Build.VERSION.SDK_INT >= 35) {
            root.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
        val lp = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        lp.gravity = Gravity.TOP or Gravity.START
        wm?.addView(root, lp)
        overlayRoot = root
        cursorView = view

        val d = resources.displayMetrics.density
        val label = TextView(this).apply {
            setTextColor(0xFFF5F0E8.toInt())
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding((18 * d).toInt(), (10 * d).toInt(), (18 * d).toInt(), (10 * d).toInt())
            background = GradientDrawable().apply {
                setColor(0xEE2B2A27.toInt())
                cornerRadius = 24 * d
                setStroke((1 * d).toInt(), 0x55D97757)
            }
            visibility = View.GONE
        }
        val llp = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        llp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        llp.y = (56 * d).toInt()
        wm?.addView(label, llp)
        labelView = label
    }

    // ---------- GestureEngine.Output ----------

    override fun showCursor(x: Float, y: Float, mode: CursorMode, progress: Float) {
        val v = cursorView ?: return
        val now = SystemClock.uptimeMillis()
        val moving = mode == CursorMode.POINT || mode == CursorMode.DRAG || mode == CursorMode.PINCH
        if (!hasTarget || v.visibility != View.VISIBLE) {
            rX = x; rY = y; velX = 0f; velY = 0f
        } else if (moving) {
            val dt = (now - tgtTime).coerceIn(1L, 100L).toFloat()
            velX = velX * 0.5f + (x - tgtX) / dt * 0.5f
            velY = velY * 0.5f + (y - tgtY) / dt * 0.5f
        } else {
            velX = 0f; velY = 0f
        }
        tgtX = x; tgtY = y; tgtTime = now; hasTarget = true
        if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
        v.set(mode, progress)
        if (!looping) {
            looping = true
            lastFrameMs = now
            Choreographer.getInstance().postFrameCallback(vsync)
        }
    }

    /** Runs every screen refresh (120 Hz): predicts a little ahead of the last camera position and glides there. */
    private fun renderFrame() {
        val v = cursorView ?: return
        val now = SystemClock.uptimeMillis()
        val dt = (now - lastFrameMs).coerceIn(1L, 50L).toFloat()
        lastFrameMs = now
        val ahead = (now - tgtTime).coerceAtMost(28L).toFloat()
        val px = tgtX + velX * ahead
        val py = tgtY + velY * ahead
        val k = 1f - exp(-dt / 26f)
        rX += (px - rX) * k
        rY += (py - rY) * k
        rX = rX.coerceIn(0f, screenW - 1f)
        rY = rY.coerceIn(0f, screenH - 1f)
        v.translationX = rX - cursorSizePx / 2f
        v.translationY = rY - cursorSizePx / 2f
        // a held press/drag follows the smooth cursor too, so dragged things move at the screen's rate
        if (stroke != null && !pendingUp) {
            pendingX = rX; pendingY = rY
            if (!inFlight) flush()
        }
    }

    override fun hideCursor() {
        cursorView?.visibility = View.GONE
        hasTarget = false
        if (stroke == null) looping = false
    }

    override fun label(text: String) {
        if (!showLabels) return
        val l = labelView ?: return
        l.text = text
        l.visibility = View.VISIBLE
        l.removeCallbacks(hideLabel)
        l.postDelayed(hideLabel, 1300)
    }

    override fun tap(x: Float, y: Float) {
        if (stroke != null) return
        val path = Path().apply { moveTo(x, y) }
        send(GestureDescription.StrokeDescription(path, 0, 60), null)
        cursorView?.pulse()
        Haptics.tick(this)
    }

    override fun swipe(dir: String) {
        if (stroke != null) return
        val cx = screenW / 2f
        val cy = screenH / 2f
        val path = Path()
        when (dir) {
            "up" -> { path.moveTo(cx, screenH * 0.72f); path.lineTo(cx, screenH * 0.28f) }
            "down" -> { path.moveTo(cx, screenH * 0.28f); path.lineTo(cx, screenH * 0.72f) }
            "left" -> { path.moveTo(screenW * 0.85f, cy); path.lineTo(screenW * 0.15f, cy) }
            else -> { path.moveTo(screenW * 0.15f, cy); path.lineTo(screenW * 0.85f, cy) }
        }
        send(GestureDescription.StrokeDescription(path, 0, 220), null)
        Haptics.tick(this)
        label(
            when (dir) {
                "up" -> "↑  Next"
                "down" -> "↓  Previous"
                "left" -> "←  Swipe left"
                else -> "→  Swipe right"
            }
        )
    }

    override fun zoom(cx: Float, cy: Float, scale: Float) {
        if (stroke != null || abs(scale - 1f) < 0.12f) return
        val s0 = screenW * 0.25f
        val s1 = (s0 * scale).coerceIn(40f, screenW * 0.9f)
        val p1 = Path().apply { moveTo(cx - s0 / 2, cy); lineTo(cx - s1 / 2, cy) }
        val p2 = Path().apply { moveTo(cx + s0 / 2, cy); lineTo(cx + s1 / 2, cy) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 300))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, 300))
            .build()
        dispatchGesture(g, null, null)
        Haptics.tick(this)
        label(if (scale > 1f) "🔍  Zoom in" else "🔍  Zoom out")
    }

    override fun runAction(poseId: String) {
        val action = Bindings.resolve(this, currentPkg, poseId)
        if (action == "none") return
        val emoji = Poses.byId(poseId)?.emoji ?: ""
        Haptics.tick(this)
        when {
            action.startsWith("open_app:") -> openApp(action.removePrefix("open_app:"))
            action == "back" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            action == "home" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            action == "recents" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            action == "notifications" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            action == "quick_settings" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            action == "screenshot" -> if (Build.VERSION.SDK_INT >= 28) performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
            action == "lock" -> if (Build.VERSION.SDK_INT >= 28) performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            action == "volume_up" -> volume(AudioManager.ADJUST_RAISE)
            action == "volume_down" -> volume(AudioManager.ADJUST_LOWER)
            action == "play_pause" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            action == "next_track" -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            action == "prev_track" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            action == "flashlight" -> toggleTorch()
            action == "scroll_next" -> { swipe("up"); return }
            action == "scroll_prev" -> { swipe("down"); return }
            action == "swipe_left" -> { swipe("left"); return }
            action == "swipe_right" -> { swipe("right"); return }
            action == "pause_tracking" -> { engine.togglePause(); return }
        }
        label("$emoji  ${Actions.label(this, action)}")
    }

    private fun openApp(pkg: String) {
        val pm = packageManager
        var intent = pm.getLaunchIntentForPackage(pkg)
        if (intent == null && pkg == Poses.TIKTOK) intent = pm.getLaunchIntentForPackage(Poses.TIKTOK_ALT)
        if (intent == null) {
            label("App not installed")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { startActivity(intent) }
    }

    private fun volume(dir: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    private fun mediaKey(code: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun toggleTorch() {
        try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                val c = cm.getCameraCharacteristics(it)
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: return
            cm.setTorchMode(id, !torchOn)
        } catch (_: Exception) {
            label("Flashlight unavailable")
        }
    }

    override fun touchDown(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val s = GestureDescription.StrokeDescription(path, 0, 30, true)
        stroke = s
        lastX = x; lastY = y
        pendingX = Float.NaN; pendingUp = false
        inFlight = true
        lastSend = SystemClock.uptimeMillis()
        send(s, strokeCallback)
        Haptics.tick(this)
    }

    override fun touchMove(x: Float, y: Float) {
        if (stroke == null || looping) return
        pendingX = x; pendingY = y
        if (!inFlight) flush()
    }

    override fun touchUp(x: Float, y: Float) {
        if (stroke == null) return
        pendingX = x; pendingY = y
        pendingUp = true
        if (!inFlight) flush()
    }

    /** Sends the next piece of the held-down stroke once the previous piece finished. */
    private fun flush() {
        val s = stroke ?: return
        val now = SystemClock.uptimeMillis()
        var tx = if (pendingX.isNaN()) lastX else pendingX
        var ty = if (pendingX.isNaN()) lastY else pendingY
        if (!pendingUp && hypot(tx - lastX, ty - lastY) < 1.5f) {
            // finger is still: tiny keep-alive wiggle now and then so the press stays held
            if (now - lastSend < 200) {
                if (!looping) cursorView?.postDelayed({ if (!inFlight && stroke != null) flush() }, 60)
                return
            }
            jitter = -jitter
            tx = lastX + jitter; ty = lastY
        }
        if (hypot(tx - lastX, ty - lastY) < 0.5f) tx = lastX + 1f
        val path = Path().apply { moveTo(lastX, lastY); lineTo(tx, ty) }
        val end = pendingUp
        val next = try {
            s.continueStroke(path, 0, 8, !end)
        } catch (e: Exception) {
            stroke = null; inFlight = false
            return
        }
        lastX = tx; lastY = ty
        pendingX = Float.NaN
        lastSend = now
        inFlight = true
        if (end) {
            stroke = null
            pendingUp = false
            send(next, endCallback)
        } else {
            stroke = next
            send(next, strokeCallback)
        }
    }

    private val strokeCallback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            inFlight = false
            if (stroke != null) flush()
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            inFlight = false
            stroke = null
            pendingUp = false
        }
    }

    private val endCallback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) { inFlight = false }
        override fun onCancelled(gestureDescription: GestureDescription?) { inFlight = false }
    }

    private fun send(s: GestureDescription.StrokeDescription, cb: AccessibilityService.GestureResultCallback?) {
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(s).build(), cb, null)
        if (!ok && cb != null) { inFlight = false; stroke = null }
    }
}

/** The cursor itself: a warm clay ring with a soft glow, progress ring for held poses and a pulse on tap. */
class CursorView(ctx: Context) : View(ctx) {
    var color: Int = 0xFFD97757.toInt()
        set(v) { field = v; invalidate() }
    var scale = 1f
        set(v) { field = v; invalidate() }
    private var mode = CursorMode.POINT
    private var progress = 0f
    private var pulse = 0f
    private val dp = resources.displayMetrics.density

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arc = RectF()

    fun set(m: CursorMode, p: Float) {
        if (m == mode && abs(p - progress) < 0.01f) return
        mode = m; progress = p
        invalidate()
    }

    fun pulse() {
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 380
            addUpdateListener { pulse = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun alpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = 12 * dp * scale
        val c = if (mode == CursorMode.SCROLL_ARMED) 0xFFE8A23D.toInt() else color

        if (mode == CursorMode.PAUSED) {
            ring.strokeWidth = 2 * dp; ring.color = Color.argb(120, 245, 240, 232)
            canvas.drawCircle(cx, cy, r * 0.7f, ring)
            return
        }
        // soft glow
        fill.color = alpha(c, 45); canvas.drawCircle(cx, cy, r * 1.9f, fill)
        fill.color = alpha(c, 70); canvas.drawCircle(cx, cy, r * 1.35f, fill)
        // tap pulse
        if (pulse > 0f) {
            ring.strokeWidth = 3 * dp; ring.color = alpha(c, (200 * pulse).toInt())
            canvas.drawCircle(cx, cy, r * (1f + (1f - pulse) * 1.2f), ring)
        }
        when (mode) {
            CursorMode.PINCH, CursorMode.DRAG -> {
                fill.color = c; canvas.drawCircle(cx, cy, r * 0.75f, fill)
                ring.strokeWidth = 2.5f * dp; ring.color = 0xFFF5F0E8.toInt()
                canvas.drawCircle(cx, cy, if (mode == CursorMode.DRAG) r * 1.15f else r * 0.75f, ring)
            }
            CursorMode.ZOOM -> {
                ring.strokeWidth = 3 * dp; ring.color = c
                canvas.drawCircle(cx, cy, r, ring)
                canvas.drawCircle(cx, cy, r * 0.5f, ring)
            }
            CursorMode.SCROLL_ARMED -> {
                ring.strokeWidth = 3 * dp; ring.color = c
                canvas.drawCircle(cx, cy, r, ring)
                fill.color = c
                val a = Path().apply {
                    moveTo(cx, cy - 6 * dp * scale); lineTo(cx - 5 * dp * scale, cy + 3 * dp * scale)
                    lineTo(cx + 5 * dp * scale, cy + 3 * dp * scale); close()
                }
                canvas.drawPath(a, fill)
            }
            else -> {
                ring.strokeWidth = 3 * dp; ring.color = 0xFFF5F0E8.toInt()
                canvas.drawCircle(cx, cy, r, ring)
                fill.color = c; canvas.drawCircle(cx, cy, 4.5f * dp * scale, fill)
            }
        }
        if (mode == CursorMode.HOLDING && progress > 0f) {
            ring.strokeWidth = 4 * dp; ring.color = c
            val rr = r * 1.45f
            arc.set(cx - rr, cy - rr, cx + rr, cy + rr)
            canvas.drawArc(arc, -90f, 360f * progress, false, ring)
        }
    }
}
