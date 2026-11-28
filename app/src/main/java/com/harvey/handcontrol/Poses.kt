package com.harvey.handcontrol

import android.content.Context
import android.content.Intent
import kotlin.math.hypot

/** One detected hand: 21 landmarks as x,y pairs (normalized, mirrored like a selfie). */
class Hand(val pts: FloatArray, val isRight: Boolean, val z: FloatArray? = null)

class HandFrame(val hands: List<Hand>, val aspect: Float, val face: FaceData? = null)

/**
 * Eyes + head in 3D.
 *  gx/gy   = where the irises sit inside the eyes (0..1)
 *  hx/hy   = nose position in the image (fallback head pointer)
 *  tx/ty   = head position sideways/up (cm, from the camera)
 *  dist    = head distance from the camera (cm)
 *  yaw/pitch = head turn (radians)
 * Gaze on screen ≈ head position + distance × (head angle + eye angle): the same calibration works near or far.
 */
class FaceData(
    val gx: Float, val gy: Float, val hx: Float, val hy: Float,
    val blinkL: Float, val blinkR: Float,
    val tx: Float, val ty: Float, val dist: Float, val yaw: Float, val pitch: Float
) {
    fun featuresX() = floatArrayOf(1f, tx, dist * yaw, dist * gx)
    fun featuresY() = floatArrayOf(1f, ty, dist * pitch, dist * gy)
}

/** A static hand pose that can be bound to an action. pattern = Thumb Index Middle Ring Pinky (1 up, 0 down, * any). */
class PoseTemplate(
    val id: String,
    val emoji: String,
    val title: String,
    val pattern: String,
    val holdMs: Long,
    val defaultAction: String,
    val needThumbUp: Boolean = false
)

/** Measurements of one hand. */
class HandFeatures(val pts: FloatArray, private val aspect: Float, private val z: FloatArray? = null) {
    constructor(h: Hand, aspect: Float) : this(h.pts, aspect, h.z)
    fun x(i: Int) = pts[i * 2]
    fun y(i: Int) = pts[i * 2 + 1]
    fun d(i: Int, j: Int): Float = hypot((x(i) - x(j)) * aspect, y(i) - y(j))

    val handSize: Float = d(0, 9).coerceAtLeast(1e-4f)
    val indexRatio: Float = d(8, 0) / d(5, 0).coerceAtLeast(1e-4f)
    /** Thumb tip ↔ index tip gap in 3D (includes depth), relative to hand size. ~0.1 = touching. */
    val pinch: Float = run {
        val dz = if (z != null) (z[4] - z[8]) * aspect else 0f
        val dx = (x(4) - x(8)) * aspect
        val dy = y(4) - y(8)
        kotlin.math.sqrt(dx * dx + dy * dy + dz * dz) / handSize
    }
    val thumbOut: Float = d(4, 9) / handSize

    /** 1 = extended, 0 = curled, -1 = unsure. Order: thumb, index, middle, ring, pinky. */
    val states = IntArray(5)

    init {
        val thumbFromIndex = d(4, 5) / handSize
        states[0] = when {
            thumbOut > 0.85f && thumbFromIndex > 0.45f -> 1
            thumbOut < 0.65f -> 0
            else -> -1
        }
        states[1] = when {
            indexRatio > 1.5f -> 1
            indexRatio < 1.15f -> 0
            else -> -1
        }
        states[2] = finger(12, 10)
        states[3] = finger(16, 14)
        states[4] = finger(20, 18)
    }

    private fun finger(tip: Int, pip: Int): Int {
        val r = d(tip, 0) / d(pip, 0).coerceAtLeast(1e-4f)
        return when {
            r > 1.2f -> 1
            r < 1.05f -> 0
            else -> -1
        }
    }

    /** Palm centre (wrist + knuckles): moves with the whole hand, barely moves when only a finger bends. */
    val palmX: Float get() = (x(0) + x(5) + x(9) + x(13) + x(17)) / 5f
    val palmY: Float get() = (y(0) + y(5) + y(9) + y(13) + y(17)) / 5f
    fun aimX(wholeHand: Boolean) = if (wholeHand) palmX else x(8)
    fun aimY(wholeHand: Boolean) = if (wholeHand) palmY else y(8)

    val thumbPointsUp: Boolean get() = y(4) < y(5) - 0.03f

    fun matches(pattern: String): Boolean {
        for (k in 0 until 5) {
            val c = pattern[k]
            if (c == '*') continue
            val want = if (c == '1') 1 else 0
            if (states[k] != want) return false
        }
        return true
    }

    val isFist: Boolean get() = states[1] == 0 && states[2] == 0 && states[3] == 0 && states[4] == 0 && states[0] != 1
    val isPalm: Boolean get() = states.all { it == 1 } && pinch > 0.6f
    val isPoint: Boolean get() = states[1] == 1 && states[2] == 0 && states[3] == 0 && states[4] == 0
}

object Poses {
    const val TIKTOK = "com.zhiliaoapp.musically"
    const val TIKTOK_ALT = "com.ss.android.ugc.trill"

    val templates = listOf(
        PoseTemplate("middle", "🖕", "Middle finger", "*0100", 600, "open_app:$TIKTOK"),
        PoseTemplate("thumbs_up", "👍", "Thumbs up", "10000", 700, "home", needThumbUp = true),
        PoseTemplate("peace", "✌️", "Peace sign", "*1100", 700, "back"),
        PoseTemplate("three", "🤟", "Three fingers", "*1110", 700, "notifications"),
        PoseTemplate("four", "🖖", "Four fingers (thumb in)", "01111", 700, "quick_settings"),
        PoseTemplate("rock", "🤘", "Rock on", "*1001", 700, "play_pause"),
        PoseTemplate("shaka", "🤙", "Call me", "10001", 700, "recents"),
        PoseTemplate("pinky", "🩷", "Pinky only", "*0001", 700, "volume_down"),
        PoseTemplate("ring_pinky", "💍", "Ring + pinky", "*0011", 700, "volume_up"),
        PoseTemplate("gun", "👉", "Finger gun (thumb + index)", "11000", 1100, "none")
    )

    /** Eye gestures (eyes mode). Bindable like hand signs. */
    val faceTemplates = listOf(
        PoseTemplate("wink_left", "😉", "Wink (left)", "-----", 450, "back"),
        PoseTemplate("wink_right", "😜", "Wink (right)", "-----", 450, "none")
    )
    val allTemplates get() = templates + faceTemplates

    fun byId(id: String) = allTemplates.firstOrNull { it.id == id }

    fun detect(f: HandFeatures): PoseTemplate? =
        templates.firstOrNull { f.matches(it.pattern) && (!it.needThumbUp || f.thumbPointsUp) }

    fun describe(f: HandFeatures): String = when {
        f.pinch < 0.17f && f.indexRatio > 1.2f -> "🤏 Pinch"
        f.isPalm -> "🖐 Open palm"
        f.isFist -> "✊ Fist"
        else -> detect(f)?.let { "${it.emoji} ${it.title}" } ?: if (f.isPoint) "☝️ Pointing" else "…"
    }
}

/** Things a gesture can do. */
object Actions {
    val list = listOf(
        "none" to "Do nothing",
        "back" to "Back",
        "home" to "Home",
        "recents" to "Recent apps",
        "notifications" to "Notifications",
        "quick_settings" to "Quick settings",
        "screenshot" to "Screenshot",
        "lock" to "Lock screen",
        "volume_up" to "Volume up",
        "volume_down" to "Volume down",
        "play_pause" to "Play / pause",
        "next_track" to "Next track",
        "prev_track" to "Previous track",
        "flashlight" to "Flashlight",
        "scroll_next" to "Scroll next",
        "scroll_prev" to "Scroll back",
        "swipe_left" to "Swipe left",
        "swipe_right" to "Swipe right",
        "pause_tracking" to "Pause tracking"
    )

    fun label(ctx: Context, action: String): String {
        if (action.startsWith("open_app:")) return "Open " + appLabel(ctx, action.removePrefix("open_app:"))
        return list.firstOrNull { it.first == action }?.second ?: action
    }

    fun appLabel(ctx: Context, pkg: String): String {
        val pm = ctx.packageManager
        return try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            if (pkg == Poses.TIKTOK) "TikTok" else pkg
        }
    }

    fun launchableApps(ctx: Context): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .filter { it.first != ctx.packageName }
            .sortedBy { it.second.lowercase() }
    }
}

/** Gesture → action bindings, globally ("*") or per app (package name). */
object Bindings {
    const val ALL = "*"
    private fun key(scope: String, pose: String) = "bind|$scope|$pose"

    fun get(ctx: Context, scope: String, pose: String): String? =
        Prefs.get(ctx).getString(key(scope, pose), null)

    fun set(ctx: Context, scope: String, pose: String, action: String?) {
        val e = Prefs.get(ctx).edit()
        if (action == null) e.remove(key(scope, pose)) else e.putString(key(scope, pose), action)
        e.apply()
    }

    fun global(ctx: Context, pose: String): String =
        get(ctx, ALL, pose) ?: Poses.byId(pose)?.defaultAction ?: "none"

    fun resolve(ctx: Context, pkg: String?, pose: String): String =
        (if (pkg != null) get(ctx, pkg, pose) else null) ?: global(ctx, pose)
}
