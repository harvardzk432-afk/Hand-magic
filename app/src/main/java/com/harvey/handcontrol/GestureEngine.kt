package com.harvey.handcontrol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/** 21 hand landmarks (x,y pairs, normalized 0..1, already mirrored) + image aspect (w/h). */
class HandFrame(val pts: FloatArray, val aspect: Float)

enum class CursorMode { POINT, PINCH, DRAG, SCROLL_ARMED, PAUSED }

/**
 * Turns hand landmarks into cursor movement + actions.
 *  - index finger tip moves the cursor
 *  - pinch thumb+index: quick = tap, hold = press/drag
 *  - fist then flick index up = scroll next, fist then pop thumb = scroll back
 *  - peace sign hold = back, open palm hold = pause/resume
 */
class GestureEngine(private val out: Output) {

    interface Output {
        fun showCursor(x: Float, y: Float, mode: CursorMode)
        fun hideCursor()
        fun tap(x: Float, y: Float)
        fun touchDown(x: Float, y: Float)
        fun touchMove(x: Float, y: Float)
        fun touchUp(x: Float, y: Float)
        fun scrollNext()
        fun scrollPrev()
        fun back()
        fun label(text: String)
    }

    // Settings
    var reach = 0.20f            // fraction of camera frame ignored on each side (bigger = less hand movement needed)
    var smoothing = 5            // 1..10

    private val fx = OneEuro(1.5f, 0.006f)
    private val fy = OneEuro(1.5f, 0.006f)
    private val history = ArrayDeque<FloatArray>() // [t, x, y]

    private var cursorX = 0f
    private var cursorY = 0f
    private var lastSeen = 0L
    private var hidden = true
    private var freezeUntil = 0L
    private var paused = false

    // pinch
    private var pinching = false
    private var dragging = false
    private var pinchStart = 0L
    private var anchorX = 0f
    private var anchorY = 0f
    private var offX = 0f
    private var offY = 0f

    // scroll
    private var fistStart = -1L
    private var fistLast = 0L
    private var armed = false
    private var thumbBase = 0f
    private var cooldownUntil = 0L

    // hold gestures
    private var palmStart = -1L
    private var palmFired = false
    private var peaceStart = -1L
    private var peaceFired = false

    fun process(frame: HandFrame?, now: Long, w: Int, h: Int) {
        if (frame == null) {
            handleLost(now)
            return
        }
        if (now - lastSeen > 300) {
            fx.reset(); fy.reset(); history.clear()
        }
        lastSeen = now
        val minCut = 3.3f - smoothing.coerceIn(1, 10) * 0.3f
        fx.minCutoff = minCut; fy.minCutoff = minCut

        val p = frame.pts
        val a = frame.aspect
        fun d(i: Int, j: Int): Float =
            hypot((p[i * 2] - p[j * 2]) * a, p[i * 2 + 1] - p[j * 2 + 1])

        val hs = d(0, 9).coerceAtLeast(1e-4f)
        val indexRatio = d(8, 0) / d(5, 0).coerceAtLeast(1e-4f)
        val indexExt = indexRatio > 1.55f
        val indexCurled = indexRatio < 1.12f
        fun curled(tip: Int, pip: Int) = d(tip, 0) < d(pip, 0) * 1.05f
        fun ext(tip: Int, pip: Int) = d(tip, 0) > d(pip, 0) * 1.2f
        val midC = curled(12, 10); val ringC = curled(16, 14); val pinkC = curled(20, 18)
        val midE = ext(12, 10); val ringE = ext(16, 14); val pinkE = ext(20, 18)
        val pinchR = d(4, 8) / hs
        val thumbOut = d(4, 9) / hs

        val isFist = indexCurled && midC && ringC && pinkC
        val isPeace = indexExt && midE && ringC && pinkC && pinchR > 0.5f
        val isPalm = indexExt && midE && ringE && pinkE && thumbOut > 0.85f && pinchR > 0.6f

        // Cursor target from index fingertip (landmark 8)
        val r = reach.coerceIn(0.02f, 0.4f)
        val nx = ((p[16] - r) / (1f - 2f * r)).coerceIn(0f, 1f)
        val ny = ((p[17] - r) / (1f - 2f * r)).coerceIn(0f, 1f)
        val tx = fx.filter(nx * w, now)
        val ty = fy.filter(ny * h, now)
        history.addLast(floatArrayOf(now.toFloat(), tx, ty))
        while (history.size > 2 && now - history.first()[0] > 500) history.removeFirst()

        // --- Open palm hold: pause / resume (always active) ---
        if (isPalm && !pinching) {
            if (palmStart < 0) palmStart = now
            if (!palmFired && now - palmStart > 1500) {
                palmFired = true
                paused = !paused
                out.label(if (paused) "Paused" else "Resumed")
            }
            show(if (paused) CursorMode.PAUSED else CursorMode.POINT)
            return
        } else {
            palmStart = -1L; palmFired = false
        }

        if (paused) {
            cursorX = tx; cursorY = ty
            show(CursorMode.PAUSED)
            return
        }

        // --- Pinch: tap / hold / drag ---
        if (!pinching && pinchR < 0.30f && indexRatio > 1.2f && !armed) {
            pinching = true
            dragging = false
            pinchStart = now
            // use where the cursor was ~120 ms ago, before the finger dipped into the pinch
            val past = history.lastOrNull { now - it[0] >= 120 } ?: history.first()
            anchorX = past[1]; anchorY = past[2]
            offX = anchorX - tx; offY = anchorY - ty
        }
        if (pinching) {
            val cx = (tx + offX).coerceIn(0f, w - 1f)
            val cy = (ty + offY).coerceIn(0f, h - 1f)
            if (pinchR > 0.45f) {
                pinching = false
                if (dragging) out.touchUp(cx, cy) else out.tap(anchorX, anchorY)
                dragging = false
                freezeUntil = now + 150
                show(CursorMode.POINT)
                return
            }
            val moved = hypot(cx - anchorX, cy - anchorY)
            if (!dragging && (now - pinchStart > 250 || moved > 40f)) {
                dragging = true
                out.touchDown(anchorX, anchorY)
            }
            cursorX = cx; cursorY = cy
            if (dragging) out.touchMove(cx, cy)
            show(if (dragging) CursorMode.DRAG else CursorMode.PINCH)
            return
        }

        // --- Fist scroll ---
        if (isFist) {
            fistLast = now
            if (fistStart < 0) fistStart = now
            if (!armed && now - fistStart > 100) {
                armed = true
                thumbBase = thumbOut
            }
            if (armed) {
                thumbBase = minOf(thumbBase, thumbOut)
                if (now > cooldownUntil && thumbOut > thumbBase + 0.35f && thumbOut > 0.75f) {
                    out.scrollPrev()
                    cooldownUntil = now + 600
                    thumbBase = thumbOut
                    armed = false
                    fistStart = now
                }
            }
            show(CursorMode.SCROLL_ARMED)
            return
        } else {
            fistStart = -1L
        }
        if (armed) {
            if (now - fistLast < 700) {
                if (indexExt && now > cooldownUntil) {
                    out.scrollNext()
                    cooldownUntil = now + 600
                    armed = false
                    freezeUntil = now + 350
                    show(CursorMode.POINT)
                    return
                }
                show(CursorMode.SCROLL_ARMED)
                return
            }
            armed = false
        }

        // --- Peace sign hold: Back ---
        if (isPeace) {
            if (peaceStart < 0) peaceStart = now
            if (!peaceFired && now - peaceStart > 900) {
                peaceFired = true
                out.back()
                out.label("Back")
            }
            show(CursorMode.POINT)
            return
        } else {
            peaceStart = -1L; peaceFired = false
        }

        // --- Normal cursor ---
        if (now >= freezeUntil) {
            cursorX = tx; cursorY = ty
        }
        show(CursorMode.POINT)
    }

    private fun show(mode: CursorMode) {
        hidden = false
        out.showCursor(cursorX, cursorY, mode)
    }

    private fun handleLost(now: Long) {
        if (pinching) {
            if (dragging) out.touchUp(cursorX, cursorY)
            pinching = false; dragging = false
        }
        armed = false; fistStart = -1L; palmStart = -1L; peaceStart = -1L
        if (!hidden && now - lastSeen > 400) {
            hidden = true
            out.hideCursor()
        }
    }

    fun stop() {
        if (pinching && dragging) out.touchUp(cursorX, cursorY)
        pinching = false; dragging = false; armed = false
        hidden = true
        out.hideCursor()
    }
}

/** One Euro filter: smooth when slow, responsive when fast. */
class OneEuro(var minCutoff: Float, var beta: Float, private val dCutoff: Float = 1f) {
    private var xPrev = 0f
    private var dxPrev = 0f
    private var tPrev = -1L

    fun reset() { tPrev = -1L }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }

    fun filter(x: Float, tMs: Long): Float {
        if (tPrev < 0) {
            tPrev = tMs; xPrev = x; dxPrev = 0f
            return x
        }
        val dt = (tMs - tPrev).coerceAtLeast(1L) / 1000f
        tPrev = tMs
        val dx = (x - xPrev) / dt
        val aD = alpha(dCutoff, dt)
        val dxHat = aD * dx + (1 - aD) * dxPrev
        val a = alpha(minCutoff + beta * abs(dxHat), dt)
        val xHat = a * x + (1 - a) * xPrev
        xPrev = xHat; dxPrev = dxHat
        return xHat
    }
}
