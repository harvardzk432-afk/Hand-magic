package com.harvey.handcontrol

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot

/** Simple hand-off between the camera service and the accessibility service (both on main thread). */
object HandBridge {
    var onFrame: ((HandFrame?) -> Unit)? = null
    var onStopped: (() -> Unit)? = null
}

object Prefs {
    const val NAME = "settings"
    const val REACH = "reach"       // 5..35 (%)
    const val SMOOTH = "smoothing"  // 1..10
    fun get(ctx: Context): SharedPreferences = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}

class HandControlService : AccessibilityService(), GestureEngine.Output {

    private var wm: WindowManager? = null
    private var cursorView: CursorView? = null
    private val engine = GestureEngine(this)
    private var screenW = 1080
    private var screenH = 2400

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

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        updateScreenSize()
        addOverlay()
        loadSettings()
        Prefs.get(this).registerOnSharedPreferenceChangeListener(prefListener)
        HandBridge.onFrame = { frame -> engine.process(frame, SystemClock.uptimeMillis(), screenW, screenH) }
        HandBridge.onStopped = { engine.stop() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenSize()
    }

    override fun onDestroy() {
        HandBridge.onFrame = null
        HandBridge.onStopped = null
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        cursorView?.let { runCatching { wm?.removeView(it) } }
        cursorView = null
        super.onDestroy()
    }

    private fun loadSettings() {
        val p = Prefs.get(this)
        engine.reach = p.getInt(Prefs.REACH, 20) / 100f
        engine.smoothing = p.getInt(Prefs.SMOOTH, 5)
    }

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

    private fun addOverlay() {
        val view = CursorView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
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
        wm?.addView(view, lp)
        cursorView = view
    }

    // ---------- GestureEngine.Output ----------

    override fun showCursor(x: Float, y: Float, mode: CursorMode) { cursorView?.update(x, y, mode) }
    override fun hideCursor() { cursorView?.hideCursor() }
    override fun label(text: String) { cursorView?.showLabel(text) }

    override fun tap(x: Float, y: Float) {
        if (stroke != null) return
        val path = Path().apply { moveTo(x, y) }
        send(GestureDescription.StrokeDescription(path, 0, 60), null)
    }

    override fun scrollNext() = swipe(screenH * 0.72f, screenH * 0.28f, "Next")
    override fun scrollPrev() = swipe(screenH * 0.28f, screenH * 0.72f, "Previous")

    private fun swipe(fromY: Float, toY: Float, text: String) {
        if (stroke != null) return
        val x = screenW / 2f
        val path = Path().apply { moveTo(x, fromY); lineTo(x, toY) }
        send(GestureDescription.StrokeDescription(path, 0, 220), null)
        label(text)
    }

    override fun back() { performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }

    override fun touchDown(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val s = GestureDescription.StrokeDescription(path, 0, 30, true)
        stroke = s
        lastX = x; lastY = y
        pendingX = Float.NaN; pendingUp = false
        inFlight = true
        lastSend = SystemClock.uptimeMillis()
        send(s, strokeCallback)
    }

    override fun touchMove(x: Float, y: Float) {
        if (stroke == null) return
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
            // finger is still: send a tiny keep-alive wiggle now and then so the press stays held
            if (now - lastSend < 200) {
                cursorView?.postDelayed({ if (!inFlight && stroke != null) flush() }, 60)
                return
            }
            jitter = -jitter
            tx = lastX + jitter; ty = lastY
        }
        if (hypot(tx - lastX, ty - lastY) < 0.5f) tx = lastX + 1f
        val path = Path().apply { moveTo(lastX, lastY); lineTo(tx, ty) }
        val end = pendingUp
        val next = try {
            s.continueStroke(path, 0, 16, !end)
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

/** Full-screen, non-touchable overlay that draws the cursor and short labels. */
class CursorView(ctx: Context) : View(ctx) {
    private var cx = -100f
    private var cy = -100f
    private var mode = CursorMode.POINT
    private var visibleCursor = false
    private var label: String? = null
    private var labelUntil = 0L
    private val dp = resources.displayMetrics.density
    private val loc = IntArray(2)

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 6 * dp; color = Color.argb(90, 0, 0, 0)
    }
    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 20, 22, 28) }
    private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 16 * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }

    fun update(x: Float, y: Float, m: CursorMode) {
        cx = x; cy = y; mode = m; visibleCursor = true
        invalidate()
    }

    fun hideCursor() { visibleCursor = false; invalidate() }

    fun showLabel(t: String) {
        label = t
        labelUntil = SystemClock.uptimeMillis() + 1100
        invalidate()
        postDelayed({ invalidate() }, 1200)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(loc)
        val x = cx - loc[0]
        val y = cy - loc[1]
        if (visibleCursor) {
            val r = 13 * dp
            when (mode) {
                CursorMode.POINT -> {
                    canvas.drawCircle(x, y, r, shadow)
                    ring.color = Color.WHITE; canvas.drawCircle(x, y, r, ring)
                    fill.color = Color.parseColor("#3DDC97"); canvas.drawCircle(x, y, 4 * dp, fill)
                }
                CursorMode.PINCH -> {
                    fill.color = Color.argb(170, 61, 220, 151); canvas.drawCircle(x, y, r * 0.8f, fill)
                    ring.color = Color.WHITE; canvas.drawCircle(x, y, r * 0.8f, ring)
                }
                CursorMode.DRAG -> {
                    fill.color = Color.parseColor("#3DDC97"); canvas.drawCircle(x, y, r * 0.7f, fill)
                    ring.color = Color.WHITE; canvas.drawCircle(x, y, r * 1.2f, ring)
                }
                CursorMode.SCROLL_ARMED -> {
                    canvas.drawCircle(x, y, r, shadow)
                    ring.color = Color.parseColor("#FFB020"); canvas.drawCircle(x, y, r, ring)
                    fill.color = Color.parseColor("#FFB020")
                    val a = Path().apply {
                        moveTo(x, y - 6 * dp); lineTo(x - 5 * dp, y + 3 * dp); lineTo(x + 5 * dp, y + 3 * dp); close()
                    }
                    canvas.drawPath(a, fill)
                }
                CursorMode.PAUSED -> {
                    ring.color = Color.argb(110, 255, 255, 255); canvas.drawCircle(x, y, r * 0.7f, ring)
                }
            }
        }
        val t = label
        if (t != null && SystemClock.uptimeMillis() < labelUntil) {
            val w = labelText.measureText(t) + 32 * dp
            val top = 56 * dp - loc[1]
            val cxs = width / 2f
            canvas.drawRoundRect(RectF(cxs - w / 2, top, cxs + w / 2, top + 40 * dp), 20 * dp, 20 * dp, labelBg)
            canvas.drawText(t, cxs, top + 26 * dp, labelText)
        }
    }
}
