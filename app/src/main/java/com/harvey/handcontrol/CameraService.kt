package com.harvey.handcontrol

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService

/** Simple hand-off between the camera service and the accessibility service (both on main thread). */
object HandBridge {
    var onFrame: ((HandFrame?) -> Unit)? = null
    var onStopped: (() -> Unit)? = null
}

/** Foreground service that runs the front camera + hand tracking while you use other apps. */
class CameraService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "com.harvey.handcontrol.STOP"
        private const val CHANNEL = "tracking"
        private const val NOTIF_ID = 7

        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, CameraService::class.java))
        }

        fun stop(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, CameraService::class.java).setAction(ACTION_STOP))
        }

        fun refreshTile(ctx: Context) {
            runCatching { TileService.requestListeningState(ctx, ComponentName(ctx, HandTileService::class.java)) }
        }
    }

    private var tracker: HandTracker? = null
    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        tracker?.faceEnabled = Prefs.eyeMode(this)
        tracker?.batterySaver = Prefs.get(this).getBoolean(Prefs.BATTERY, true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
            )
        } catch (e: Exception) {
            Log.e("HandControl", "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        refreshTile(this)
        val t = HandTracker(this, this) { frame -> HandBridge.onFrame?.invoke(frame) }
        t.batterySaver = Prefs.get(this).getBoolean(Prefs.BATTERY, true)
        t.faceEnabled = Prefs.eyeMode(this)
        Prefs.get(this).registerOnSharedPreferenceChangeListener(prefListener)
        t.onError = { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            stopSelf()
        }
        tracker = t
        t.start()
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Hand tracking", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, CameraService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setColor(0xFFD97757.toInt())
            .setContentTitle("Hand Control is on")
            .setContentText("Your hand is controlling the phone")
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    override fun onDestroy() {
        running = false
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        tracker?.stop()
        tracker = null
        HandBridge.onStopped?.invoke()
        refreshTile(this)
        super.onDestroy()
    }
}
