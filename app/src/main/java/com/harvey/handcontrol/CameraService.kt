package com.harvey.handcontrol

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Foreground service: front camera -> MediaPipe hand landmarks -> HandBridge. */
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
            ctx.startService(Intent(ctx, CameraService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var executor: ExecutorService
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var landmarker: HandLandmarker? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var lastTs = 0L

    override fun onCreate() {
        super.onCreate()
        executor = Executors.newSingleThreadExecutor()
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
        executor.execute {
            landmarker = createLandmarker()
            main.post { if (running) startCamera() }
        }
        return START_NOT_STICKY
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
                    .setNumHands(1)
                    .setMinHandDetectionConfidence(0.5f)
                    .setMinHandPresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .setRunningMode(RunningMode.LIVE_STREAM)
                    .setResultListener { result, image ->
                        val hands = result.landmarks()
                        val frame = if (hands.isEmpty()) null else {
                            val l = hands[0]
                            val arr = FloatArray(42)
                            for (i in 0 until 21) {
                                arr[i * 2] = l[i].x()
                                arr[i * 2 + 1] = l[i].y()
                            }
                            HandFrame(arr, image.width.toFloat() / image.height.toFloat())
                        }
                        main.post { if (running) HandBridge.onFrame?.invoke(frame) }
                    }
                    .setErrorListener { e -> Log.e("HandControl", "MediaPipe error", e) }
                    .build()
                return HandLandmarker.createFromOptions(this, opts)
            } catch (e: Exception) {
                Log.w("HandControl", "Landmarker with $delegate failed", e)
            }
        }
        return null
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                val rotation = (getSystemService(DISPLAY_SERVICE) as DisplayManager)
                    .getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                                )
                            ).build()
                    )
                    .setTargetRotation(rotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    val lm = landmarker
                    if (lm == null) { proxy.close(); return@setAnalyzer }
                    val bmp = proxy.toBitmap()
                    val rot = proxy.imageInfo.rotationDegrees
                    proxy.close()
                    // rotate upright and mirror (front camera) so it matches what you see
                    val m = Matrix().apply { postRotate(rot.toFloat()); postScale(-1f, 1f) }
                    val upright = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    var ts = SystemClock.uptimeMillis()
                    if (ts <= lastTs) ts = lastTs + 1
                    lastTs = ts
                    try {
                        lm.detectAsync(BitmapImageBuilder(upright).build(), ts)
                    } catch (e: Exception) {
                        Log.w("HandControl", "detect failed", e)
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            } catch (e: Exception) {
                Log.e("HandControl", "Camera start failed", e)
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Hand tracking", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, CameraService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Hand Control is on")
            .setContentText("Your hand is controlling the phone")
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    override fun onDestroy() {
        running = false
        runCatching { cameraProvider?.unbindAll() }
        HandBridge.onStopped?.invoke()
        val lm = landmarker
        landmarker = null
        executor.execute { runCatching { lm?.close() } }
        executor.shutdown()
        super.onDestroy()
    }
}
