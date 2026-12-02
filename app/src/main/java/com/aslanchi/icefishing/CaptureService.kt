package com.aslanchi.icefishing

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val running = AtomicBoolean(false)
    private var armed = true
    private var lastTargetCenter = -1
    private var lastTapAt = 0L

    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        createNotification()
        val code = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data = intent.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mgr.getMediaProjection(code, data)
        val metrics = resources.displayMetrics
        reader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
        display = projection?.createVirtualDisplay("FishingCapture", metrics.widthPixels, metrics.heightPixels, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, null)
        running.set(true)
        reader?.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try { analyze(image) } finally { image.close() }
        }, Handler(Looper.getMainLooper()))
        return START_STICKY
    }

    private fun analyze(image: Image) {
        if (!running.get()) return
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val w = image.width; val h = image.height
        val rowPadding = rowStride - pixelStride * w
        val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buffer)
        val sx = bmp.width.toFloat() / w
        // The screenshots place the mini-game gauge in the left third. Scan a normalized ROI.
        val left = (w * 0.265f).toInt().coerceAtLeast(0)
        val right = (w * 0.345f).toInt().coerceAtMost(w - 1)
        val top = (h * 0.38f).toInt()
        val bottom = (h * 0.90f).toInt().coerceAtMost(h - 1)
        var minX = right; var maxX = left; var minY = bottom; var maxY = top
        // Find saturated orange/yellow pixels; the target is the tall, narrow colored block.
        for (y in top until bottom step 2) for (x in left until right step 2) {
            val c = bmp.getPixel((x * sx).toInt(), y)
            val red = (c shr 16) and 255; val green = (c shr 8) and 255; val blue = c and 255
            if (red > 190 && green in 65..205 && blue < 90 && red - blue > 110) {
                minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
            }
        }
        if (maxY - minY < h * 0.025 || maxX - minX < 5) { bmp.recycle(); return }
        // The white marker is a short bright horizontal line crossing the colored bar.
        val cx = (minX + maxX) / 2
        var markerY = -1
        var best = 0
        for (y in minY - 12..maxY + 12) {
            if (y !in 0 until h) continue
            var count = 0
            for (x in minX - 5..maxX + 5) {
                if (x !in 0 until w) continue
                val c = bmp.getPixel((x * sx).toInt(), y)
                val rr = (c shr 16) and 255; val gg = (c shr 8) and 255; val bb = c and 255
                if (rr > 220 && gg > 220 && bb > 220) count++
            }
            if (count > best && count >= (maxX - minX) * 0.55f) { best = count; markerY = y }
        }
        val targetCenter = (minY + maxY) / 2
        if (markerY >= 0) {
            val inside = abs(markerY - targetCenter) <= maxOf(2, (maxY - minY) * 0.12f)
            if (!inside) armed = true
            if (inside && armed && System.currentTimeMillis() - lastTapAt > 180) {
                val tapService = TapAccessibilityService.instance
                if (tapService != null) {
                    tapService.tap(w * 0.5f, h * 0.5f)
                    lastTapAt = System.currentTimeMillis()
                    armed = false
                }
            }
        }
        lastTargetCenter = targetCenter
        bmp.recycle()
    }

    private fun createNotification() {
        val channel = "fishing_capture"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(channel, "Fishing helper", NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, CaptureService::class.java).setAction("STOP"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, channel).setContentTitle("Ice Fishing AutoClicker").setContentText("Screen analysis is running").setSmallIcon(android.R.drawable.ic_media_play).addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
        startForeground(7, n)
    }
    override fun onDestroy() {
        running.set(false); reader?.close(); display?.release(); projection?.stop()
        super.onDestroy()
    }
}
