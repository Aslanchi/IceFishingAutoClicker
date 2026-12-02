package com.aslanchi.icefishing

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val running = AtomicBoolean(false)
    private var armed = true
    private var lastTapAt = 0L

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            createNotification()
            val code = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
                ?: throw IllegalArgumentException("Missing screen-capture result")
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra("data", Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra("data")
            }
            if (code != Activity.RESULT_OK || data == null) {
                throw IllegalArgumentException("Screen-capture permission was not granted")
            }

            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(code, data)
                ?: throw IllegalStateException("Android did not create MediaProjection")

            // Android 14+ requires a callback to be registered before creating the virtual display.
            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() {
                    running.set(false)
                    stopSelf()
                }
            }
            projection!!.registerCallback(projectionCallback!!, Handler(Looper.getMainLooper()))

            val metrics = resources.displayMetrics
            reader = ImageReader.newInstance(
                metrics.widthPixels,
                metrics.heightPixels,
                PixelFormat.RGBA_8888,
                3
            )
            display = projection!!.createVirtualDisplay(
                "FishingCapture",
                metrics.widthPixels,
                metrics.heightPixels,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader!!.surface,
                null,
                Handler(Looper.getMainLooper())
            ) ?: throw IllegalStateException("Could not create screen virtual display")

            running.set(true)
            reader!!.setOnImageAvailableListener({ imageReader ->
                val image = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    analyze(image)
                } catch (e: Exception) {
                    Log.e("IceFishing", "Frame analysis failed", e)
                } finally {
                    image.close()
                }
            }, Handler(Looper.getMainLooper()))

            return START_NOT_STICKY
        } catch (e: Exception) {
            Log.e("IceFishing", "Could not start screen capture service", e)
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun analyze(image: Image) {
        if (!running.get()) return
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val w = image.width
        val h = image.height
        val rowPadding = rowStride - pixelStride * w
        val bmp = Bitmap.createBitmap(
            w + rowPadding / pixelStride,
            h,
            Bitmap.Config.ARGB_8888
        )
        try {
            bmp.copyPixelsFromBuffer(buffer)
            val sx = bmp.width.toFloat() / w
            val left = (w * 0.265f).toInt().coerceAtLeast(0)
            val right = (w * 0.345f).toInt().coerceAtMost(w - 1)
            val top = (h * 0.25f).toInt().coerceAtLeast(0)
            val bottom = (h * 0.70f).toInt().coerceAtMost(h - 1)
            var minX = right
            var maxX = left
            var minY = bottom
            var maxY = top

            for (y in top until bottom step 2) {
                for (x in left until right step 2) {
                    val c = bmp.getPixel((x * sx).toInt(), y)
                    val red = (c shr 16) and 255
                    val green = (c shr 8) and 255
                    val blue = c and 255
                    if (red > 190 && green in 65..205 && blue < 90 && red - blue > 110) {
                        minX = minOf(minX, x)
                        maxX = maxOf(maxX, x)
                        minY = minOf(minY, y)
                        maxY = maxOf(maxY, y)
                    }
                }
            }

            if (maxY - minY < h * 0.025f || maxX - minX < 5) return

            var markerY = -1
            var best = 0
            for (y in (minY - 12).coerceAtLeast(0)..(maxY + 12).coerceAtMost(h - 1)) {
                var count = 0
                for (x in (minX - 5).coerceAtLeast(0)..(maxX + 5).coerceAtMost(w - 1)) {
                    val c = bmp.getPixel((x * sx).toInt(), y)
                    val rr = (c shr 16) and 255
                    val gg = (c shr 8) and 255
                    val bb = c and 255
                    if (rr > 220 && gg > 220 && bb > 220) count++
                }
                if (count > best && count >= (maxX - minX) * 0.55f) {
                    best = count
                    markerY = y
                }
            }

            if (markerY >= 0) {
                val center = (minY + maxY) / 2
                val inside = abs(markerY - center) <= maxOf(2f, (maxY - minY) * 0.12f)
                if (!inside) armed = true
                if (inside && armed && System.currentTimeMillis() - lastTapAt > 180) {
                    TapAccessibilityService.instance?.let { service ->
                        service.tap(w * 0.5f, h * 0.5f)
                        lastTapAt = System.currentTimeMillis()
                        armed = false
                    }
                }
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun createNotification() {
        val channel = "fishing_capture"
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channel, "Fishing helper", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, CaptureService::class.java).setAction("STOP"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, channel)
            .setContentTitle("Ice Fishing AutoClicker")
            .setContentText("Screen analysis is running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(7, notification)
        }
    }

    override fun onDestroy() {
        running.set(false)
        reader?.setOnImageAvailableListener(null, null)
        display?.release()
        reader?.close()
        projectionCallback?.let { callback ->
            try { projection?.unregisterCallback(callback) } catch (_: Exception) {}
        }
        projection?.stop()
        projection = null
        super.onDestroy()
    }
}
