package com.harvey.handcontrol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

enum class CursorMode { POINT, PINCH, DRAG, SCROLL_ARMED, HOLDING, ZOOM, PAUSED }

/**
 * Turns hand landmarks into cursor movement + actions.
 *  - index finger tip moves the cursor
 *  - pinch thumb+index: quick = tap (twice = double tap), hold = press/drag
 *  - fist then flick index up = next, fist then flick index+middle = back, fist moved sideways = swipe
 *  - both hands pinching and moving apart/together = zoom
 *  - held pose templates (🖕 👍 ✌️ 🤘 …) = whatever action you bound
 *  - open palm held = pause/resume
 */
class GestureEngine(private val out: Output) {

    interface Output {
        fun showCursor(x: Float, y: Float, mode: CursorMode, progress: Float)
        fun hideCursor()
        fun tap(x: Float, y: Float)
        fun touchDown(x: Float, y: Float)
        fun touchMove(x: Float, y: Float)
        fun touchUp(x: Float, y: Float)
        fun swipe(dir: String)
        fun zoom(cx: Float, cy: Float, scale: Float)
        fun runAction(poseId: String)
        fun label(text: String)
    }

    // Settings
    var reach = 0.20f
    var smoothing = 5
    var calib: FloatArray? = null
    var handPref = "auto"
    var zoomEnabled = true
    /** 1..10 — higher means thumb and index must really touch. */
    var pinchTightness = 7
    /** true = cursor follows the palm (finger moves for pinching don't move it); false = index fingertip. */
    var followHand = true
    /** Eyes mode: gaze (or head, before calibration) moves the cursor; hands still pinch/gesture. */
    var eyeMode = false
    var eyeCoef: FloatArray? = null
    var blinkTap = true

    private val ex = OneEuro(0.5f, 0.003f)
    private val ey = OneEuro(0.5f, 0.003f)
    private var eyeX = 0f
    private var eyeY = 0f
    private var eyeValid = false
    private var faceSeen = 0L
    private var blinkStart = -1L
    private var blinkX = 0f
    private var blinkY = 0f
    private var winkId: String? = null
    private var winkStart = 0L
    private var winkFired = false
    private var blinking = false

    private val pinchOn get() = 0.30f - pinchTightness.coerceIn(1, 10) * 0.02f   // default 0.16 ≈ touching
    private val pinchOff get() = pinchOn + 0.11f                                  // release gap (no flicker)
    private var pinchSmooth = 1f
    private var pinchFrames = 0

    var paused = false
        private set

    private val fx = OneEuro(1.5f, 0.006f)
    private val fy = OneEuro(1.5f, 0.006f)
    private val history = ArrayDeque<FloatArray>() // [t, x, y]

    private var cursorX = 0f
    private var cursorY = 0f
    private var lastSeen = 0L
    private var hidden = true
    private var freezeUntil = 0L
    private var lastRawX = 0.5f
    private var lastRawY = 0.5f

    // pinch
    private var pinching = false
    private var dragging = false
    private var pinchStart = 0L
    private var anchorX = 0f
    private var anchorY = 0f
    private var offX = 0f
    private var offY = 0f
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    // zoom
    private var zooming = false
    private var zoomStart = 1f
    private var zoomCur = 1f

    // fist scroll / swipe
    private var fistStart = -1L
    private var fistLast = 0L
    private var armed = false
    private var armX = 0f
    private var flickAt = -1L
    private var cooldownUntil = 0L

    // templates
    private var poseId: String? = null
    private var poseStart = 0L
    private var poseFired = false
    private var templatesBlocked = false

    // palm pause
    private var palmStart = -1L
    private var palmFired = false

    fun togglePause() {
        paused = !paused
        out.label(if (paused) "⏸  Paused — hold open palm to resume" else "▶  Resumed")
    }

    fun process(frame: HandFrame?, now: Long, w: Int, h: Int) {
        val face = frame?.face
        if (frame == null || (frame.hands.isEmpty() && (face == null || !eyeMode))) {
            handleLost(now)
            return
        }
        if (eyeMode && face != null) eyeUpdate(face, now, w, h)
        if (frame.hands.isEmpty()) {
            // eyes only: cursor follows gaze, blinks tap, winks run actions
            if (pinching) {
                if (dragging) out.touchUp(cursorX, cursorY)
                pinching = false; dragging = false
            }
            lastSeen = now
            if (eyeValid && !blinking && !paused) { cursorX = eyeX; cursorY = eyeY }
            show(if (paused) CursorMode.PAUSED else if (blinking) CursorMode.HOLDING else CursorMode.POINT,
                if (blinking) ((now - blinkStart) / 350f).coerceIn(0f, 1f) else 0f)
            return
        }
        val hands = frame.hands
        val primary = pickPrimary(hands)
        val secondary = hands.firstOrNull { it !== primary }
        val f = HandFeatures(primary, frame.aspect)

        if (now - lastSeen > 300) {
            fx.reset(); fy.reset(); history.clear()
            pinchSmooth = f.pinch; pinchFrames = 0
        }
        // light smoothing of the thumb–index gap so one noisy frame can't start or end a pinch
        pinchSmooth = pinchSmooth * 0.35f + f.pinch * 0.65f
        lastSeen = now
        val minCut = 3.3f - smoothing.coerceIn(1, 10) * 0.3f
        fx.minCutoff = minCut; fy.minCutoff = minCut
        ex.minCutoff = minCut * 0.35f; ey.minCutoff = minCut * 0.35f

        val ax = f.aimX(followHand)
        val ay = f.aimY(followHand)
        lastRawX = ax; lastRawY = ay
        val nx = mapX(ax)
        val ny = mapY(ay)
        var tx = fx.filter(nx * w, now)
        var ty = fy.filter(ny * h, now)
        if (eyeMode && eyeValid && now - faceSeen < 300) {
            if (blinking) { tx = cursorX; ty = cursorY } else { tx = eyeX; ty = eyeY }
        }
        history.addLast(floatArrayOf(now.toFloat(), tx, ty))
        while (history.size > 2 && now - history.first()[0] > 500) history.removeFirst()

        // --- Two-hand zoom ---
        if (zooming) {
            val g = secondary?.let { HandFeatures(it, frame.aspect) }
            if (g == null || f.pinch > pinchOff || g.pinch > pinchOff) {
                zooming = false
                out.zoom(w / 2f, h / 2f, zoomCur / zoomStart)
                freezeUntil = now + 300
                show(CursorMode.POINT)
                return
            }
            zoomCur = pinchGap(f, g, frame.aspect)
            show(CursorMode.ZOOM)
            return
        }
        if (zoomEnabled && secondary != null && !dragging && !paused) {
            val g = HandFeatures(secondary, frame.aspect)
            if (f.pinch < pinchOn && g.pinch < pinchOn) {
                zooming = true
                pinching = false
                zoomStart = pinchGap(f, g, frame.aspect).coerceAtLeast(1e-3f)
                zoomCur = zoomStart
                out.label("🔍  Zoom — move hands apart or together")
                show(CursorMode.ZOOM)
                return
            }
        }

        // --- Open palm hold: pause / resume (always active) ---
        if (f.isPalm && !pinching) {
            if (palmStart < 0) palmStart = now
            val prog = ((now - palmStart) / 1500f).coerceIn(0f, 1f)
            if (!palmFired && prog >= 1f) {
                palmFired = true
                togglePause()
            }
            show(if (paused) CursorMode.PAUSED else CursorMode.HOLDING, if (palmFired) 0f else prog)
            return
        } else {
            palmStart = -1L; palmFired = false
        }

        if (paused) {
            cursorX = tx; cursorY = ty
            show(CursorMode.PAUSED)
            return
        }

        // --- Pinch: tap / double tap / hold / drag ---
        // pinch only counts when fingertips actually touch, confirmed on 2 frames in a row
        pinchFrames = if (pinchSmooth < pinchOn && f.indexRatio > 1.1f) pinchFrames + 1 else 0
        if (!pinching && pinchFrames >= 2 && !armed) {
            pinching = true
            dragging = false
            pinchStart = now
            // where the cursor was before the fingers started closing, so the tap lands where you aimed
            val past = history.lastOrNull { now - it[0] >= 180 } ?: history.first()
            anchorX = past[1]; anchorY = past[2]
            offX = anchorX - tx; offY = anchorY - ty
        }
        if (pinching) {
            val cx = (tx + offX).coerceIn(0f, w - 1f)
            val cy = (ty + offY).coerceIn(0f, h - 1f)
            if (pinchSmooth > pinchOff) {
                pinching = false
                if (dragging) {
                    out.touchUp(cx, cy)
                } else {
                    var px = anchorX
                    var py = anchorY
                    // second quick pinch lands on the same spot = proper double tap
                    if (now - lastTapAt < 450 && hypot(px - lastTapX, py - lastTapY) < 90f) {
                        px = lastTapX; py = lastTapY
                    }
                    out.tap(px, py)
                    lastTapAt = now; lastTapX = px; lastTapY = py
                }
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

        // --- Fist: arm scrolling, move sideways to swipe ---
        if (f.isFist) {
            fistLast = now
            if (fistStart < 0) fistStart = now
            if (!armed && now - fistStart > 100) {
                armed = true
                armX = f.x(9)
                flickAt = -1L
            }
            if (armed && now > cooldownUntil) {
                val dx = (f.x(9) - armX) * frame.aspect / f.handSize
                if (abs(dx) > 0.9f) {
                    out.swipe(if (dx < 0) "left" else "right")
                    afterScroll(now)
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
                if (f.states[1] == 1 && now > cooldownUntil) {
                    if (flickAt < 0) flickAt = now
                    if (f.states[2] == 1) {
                        out.swipe("down")          // index + middle flick = previous
                        afterScroll(now)
                        show(CursorMode.POINT)
                        return
                    } else if (now - flickAt > 120) {
                        out.swipe("up")            // index flick = next
                        afterScroll(now)
                        show(CursorMode.POINT)
                        return
                    }
                }
                show(CursorMode.SCROLL_ARMED)
                return
            }
            armed = false
        }

        // --- Held pose templates ---
        val tpl = Poses.detect(f)
        if (tpl == null) {
            poseId = null
            templatesBlocked = false
        } else {
            if (tpl.id != poseId) {
                poseId = tpl.id; poseStart = now; poseFired = false
            }
            val cursorPose = tpl.pattern.substring(1) == "1000"
            val prog = ((now - poseStart).toFloat() / tpl.holdMs).coerceIn(0f, 1f)
            if (!templatesBlocked && !poseFired && prog >= 1f) {
                poseFired = true
                out.runAction(tpl.id)
            }
            if (!cursorPose) {
                show(CursorMode.HOLDING, if (poseFired || templatesBlocked) 0f else prog)
                return
            }
        }

        // --- Normal cursor ---
        if (now >= freezeUntil) {
            cursorX = tx; cursorY = ty
        }
        show(CursorMode.POINT)
    }

    private fun eyeUpdate(face: FaceData, now: Long, w: Int, h: Int) {
        if (now - faceSeen > 400) { ex.reset(); ey.reset() }
        faceSeen = now
        val bl = face.blinkL
        val br = face.blinkR
        val bothClosed = bl > 0.5f && br > 0.5f
        val anyClosed = bl > 0.35f || br > 0.35f

        // long blink = tap where you were looking
        if (bothClosed) {
            if (blinkStart < 0) { blinkStart = now; blinkX = cursorX; blinkY = cursorY }
            blinking = true
        } else if (blinkStart >= 0) {
            val d = now - blinkStart
            if (blinkTap && !paused && d in 350L..1500L) {
                out.tap(blinkX, blinkY)
                lastTapAt = now; lastTapX = blinkX; lastTapY = blinkY
            }
            blinkStart = -1L
            blinking = false
        } else {
            blinking = false
        }

        // wink = bound action
        val wink = when {
            bl > 0.6f && br < 0.3f -> "wink_left"
            br > 0.6f && bl < 0.3f -> "wink_right"
            else -> null
        }
        if (wink == null) {
            winkId = null
        } else {
            if (wink != winkId) { winkId = wink; winkStart = now; winkFired = false }
            val t = Poses.byId(wink)
            if (!winkFired && !paused && t != null && now - winkStart >= t.holdMs) {
                winkFired = true
                out.runAction(wink)
            }
        }

        // gaze → screen (eyes half closed = unreliable, keep last)
        if (anyClosed) return
        val c = eyeCoef
        val sx: Float
        val sy: Float
        if (c != null) {
            val a = face.featuresX()
            val b = face.featuresY()
            sx = c[0] * a[0] + c[1] * a[1] + c[2] * a[2] + c[3] * a[3]
            sy = c[4] * b[0] + c[5] * b[1] + c[6] * b[2] + c[7] * b[3]
        } else {
            // not calibrated yet: point with your head (nose)
            sx = (face.hx - 0.38f) / 0.24f
            sy = (face.hy - 0.36f) / 0.24f
        }
        eyeX = ex.filter(sx.coerceIn(0f, 1f) * w, now)
        eyeY = ey.filter(sy.coerceIn(0f, 1f) * h, now)
        eyeValid = true
    }

    private fun afterScroll(now: Long) {
        cooldownUntil = now + 600
        armed = false
        flickAt = -1L
        freezeUntil = now + 350
        templatesBlocked = true
    }

    private fun pickPrimary(hands: List<Hand>): Hand {
        if (hands.size == 1) return hands[0]
        val pref = when (handPref) {
            "right" -> hands.firstOrNull { it.isRight }
            "left" -> hands.firstOrNull { !it.isRight }
            else -> null
        }
        return pref ?: hands.minByOrNull {
            val i = if (followHand) 18 else 16  // middle knuckle (≈ palm) or index tip
            hypot(it.pts[i] - lastRawX, it.pts[i + 1] - lastRawY)
        } ?: hands[0]
    }

    private fun pinchGap(a: HandFeatures, b: HandFeatures, aspect: Float): Float {
        val ax = (a.x(4) + a.x(8)) / 2f; val ay = (a.y(4) + a.y(8)) / 2f
        val bx = (b.x(4) + b.x(8)) / 2f; val by = (b.y(4) + b.y(8)) / 2f
        return hypot((ax - bx) * aspect, ay - by)
    }

    private fun mapX(x: Float): Float {
        val c = calib
        if (c != null && c[1] - c[0] > 0.1f) return ((x - c[0]) / (c[1] - c[0])).coerceIn(0f, 1f)
        val r = (reach + if (followHand) 0.06f else 0f).coerceIn(0.02f, 0.44f)
        return ((x - r) / (1f - 2f * r)).coerceIn(0f, 1f)
    }

    private fun mapY(y: Float): Float {
        val c = calib
        if (c != null && c[3] - c[2] > 0.1f) return ((y - c[2]) / (c[3] - c[2])).coerceIn(0f, 1f)
        val r = (reach + if (followHand) 0.06f else 0f).coerceIn(0.02f, 0.44f)
        return ((y - r) / (1f - 2f * r)).coerceIn(0f, 1f)
    }

    private fun show(mode: CursorMode, progress: Float = 0f) {
        hidden = false
        out.showCursor(cursorX, cursorY, mode, progress)
    }

    private fun handleLost(now: Long) {
        if (pinching) {
            if (dragging) out.touchUp(cursorX, cursorY)
            pinching = false; dragging = false
        }
        zooming = false
        armed = false; fistStart = -1L; palmStart = -1L; poseId = null
        if (!hidden && now - lastSeen > 400) {
            hidden = true
            out.hideCursor()
        }
    }

    fun stop() {
        if (pinching && dragging) out.touchUp(cursorX, cursorY)
        pinching = false; dragging = false; armed = false; zooming = false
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
