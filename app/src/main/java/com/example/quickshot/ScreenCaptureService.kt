package com.example.quickshot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class ScreenCaptureService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var projectionManager: MediaProjectionManager
    private var floatingButton: Button? = null
    private var mediaProjection: MediaProjection? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isCapturing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startForegroundWithNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -999) ?: -999
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != -999 && resultData != null) {
            mediaProjection?.stop()
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        mediaProjection = null
                        Toast.makeText(
                            this@ScreenCaptureService,
                            "Phiên chụp đã dừng, mở app cấp lại 1 lần",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }, mainHandler)

            if (floatingButton == null) {
                showFloatingButton()
            } else {
                floatingButton?.visibility = View.VISIBLE
            }
            Toast.makeText(this, "Sẵn sàng chụp 1 chạm", Toast.LENGTH_SHORT).show()
        }
        return START_STICKY
    }

    private fun showFloatingButton() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 400
        }

        val button = Button(this).apply {
            text = "CHỤP"
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isMoved = false

        button.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isMoved = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        isMoved = true
                        params.x = initialX + dx
                        params.y = initialY + dy
                        windowManager.updateViewLayout(v, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isMoved) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }

        button.setOnClickListener {
            captureOnce()
        }

        floatingButton = button
        windowManager.addView(button, params)
    }

    private fun captureOnce() {
        if (isCapturing) return

        val projection = mediaProjection
        if (projection == null) {
            Toast.makeText(this, "Chưa có quyền chụp, hãy mở app cấp quyền", Toast.LENGTH_SHORT).show()
            return
        }

        isCapturing = true
        val btn = floatingButton
        btn?.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            runCaptureAttempt(projection, attempt = 1)
        }, 180)
    }

    private fun runCaptureAttempt(projection: MediaProjection, attempt: Int) {
        val btn = floatingButton
        var virtualDisplay: VirtualDisplay? = null
        var imageReader: ImageReader? = null
        var finished = false

        fun finishAttempt(successMsg: String? = null, retryIfNeeded: Boolean = false) {
            if (finished) return
            finished = true
            try {
                virtualDisplay?.release()
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
            } catch (_: Exception) {
            }

            if (retryIfNeeded && attempt < 2) {
                mainHandler.postDelayed({
                    runCaptureAttempt(projection, attempt + 1)
                }, 200)
                return
            }

            btn?.visibility = View.VISIBLE
            isCapturing = false
            if (successMsg != null) {
                Toast.makeText(this, successMsg, Toast.LENGTH_SHORT).show()
            }
        }

        val timeoutRunnable = Runnable {
            finishAttempt(
                successMsg = if (attempt >= 2) "Không lấy được khung hình, thử bấm lại" else null,
                retryIfNeeded = attempt < 2
            )
        }

        try {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            val width = metrics.widthPixels.coerceAtLeast(1)
            val height = metrics.heightPixels.coerceAtLeast(1)
            val density = metrics.densityDpi

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader?.setOnImageAvailableListener({ reader ->
                if (finished) return@setOnImageAvailableListener
                val image = try {
                    reader.acquireLatestImage() ?: reader.acquireNextImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener

                try {
                    val plane = image.planes[0]
                    val buffer: ByteBuffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = (rowStride - pixelStride * width).coerceAtLeast(0)
                    val paddedWidth = width + rowPadding / pixelStride

                    val rawBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                    buffer.rewind()
                    rawBitmap.copyPixelsFromBuffer(buffer)

                    val finalBitmap = if (paddedWidth != width) {
                        val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
                        rawBitmap.recycle()
                        cropped
                    } else {
                        rawBitmap
                    }

                    saveBitmapToGallery(finalBitmap)
                    finalBitmap.recycle()

                    mainHandler.removeCallbacks(timeoutRunnable)
                    finishAttempt(successMsg = "Đã lưu ảnh vào Pictures/chupmanhinh")
                } catch (e: Exception) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    finishAttempt(
                        successMsg = if (attempt >= 2) "Lỗi lưu ảnh: ${e.message}" else null,
                        retryIfNeeded = attempt < 2
                    )
                } finally {
                    try {
                        image.close()
                    } catch (_: Exception) {
                    }
                }
            }, mainHandler)

            virtualDisplay = projection.createVirtualDisplay(
                "chupmanhinhDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                mainHandler
            )

            mainHandler.postDelayed(timeoutRunnable, 2000)
        } catch (e: Exception) {
            mainHandler.removeCallbacks(timeoutRunnable)
            finishAttempt(
                successMsg = if (attempt >= 2) "Lỗi tạo khung hình: ${e.message}" else null,
                retryIfNeeded = attempt < 2
            )
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "chupmanhinh_$timestamp.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/chupmanhinh")
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
    }

    private fun startForegroundWithNotification() {
        val channelId = "quickshot_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "chupmanhinh Background",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("chupmanhinh đang chạy")
            .setContentText("Nhấn nút nổi trên màn hình để chụp ảnh")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                1,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        floatingButton?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingButton = null
        mediaProjection?.stop()
        mediaProjection = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
    }
}
