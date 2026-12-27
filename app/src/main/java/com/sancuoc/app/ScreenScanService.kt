package com.sancuoc.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class ScreenScanService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var floatBtn: Button? = null

    private val handler = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var isRunning = false
    private var isBusy = false
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var scrollCount = 0

    // Trạng thái: TIM_GIA -> TIM_DANG_KY -> TIM_XAC_NHAN
    private var step = "TIM_GIA"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, buildNotification())
        }

        if (floatBtn == null) {
            addFloatingButton()
        }

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (resultCode == Activity.RESULT_OK && data != null && mediaProjection == null) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpm.getMediaProjection(resultCode, data)

            // Bắt buộc trên Android 14+ trước khi tạo VirtualDisplay
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    isRunning = false
                    handler.removeCallbacksAndMessages(null)
                    virtualDisplay?.release()
                    virtualDisplay = null
                }
            }, handler)

            imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "SanCuocDisplay",
                screenWidth, screenHeight, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, handler
            )
        }
        return START_STICKY
    }

    private fun addFloatingButton() {
        floatBtn = Button(this).apply {
            text = "CHẠY"
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                isRunning = !isRunning
                if (isRunning) {
                    text = "DỪNG"
                    setBackgroundColor(Color.parseColor("#C62828"))
                    step = "TIM_GIA"
                    scrollCount = 0
                    handler.post(scanRunnable)
                } else {
                    text = "CHẠY"
                    setBackgroundColor(Color.parseColor("#2E7D32"))
                    handler.removeCallbacks(scanRunnable)
                }
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 20
            y = 350
        }
        windowManager?.addView(floatBtn, params)
    }

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (!isBusy) {
                captureAndRecognize()
            }
            handler.postDelayed(this, 3000L)
        }
    }

    private fun captureAndRecognize() {
        val image = try {
            imageReader?.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return

        isBusy = true
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * screenWidth
            val bitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight)

            val inputImage = InputImage.fromBitmap(cropped, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    handleOcrResult(visionText)
                }
                .addOnCompleteListener {
                    isBusy = false
                    cropped.recycle()
                    bitmap.recycle()
                }
        } catch (e: Exception) {
            isBusy = false
        } finally {
            image.close()
        }
    }

    private fun handleOcrResult(visionText: com.google.mlkit.vision.text.Text) {
        val acc = AutoClickService.instance ?: return

        if (step == "TIM_GIA") {
            val priceRegex = Regex("(1[.,][0-9]|[5-9][0-9]{2}[.,]?000|[5-9][0-9]{2}k)", RegexOption.IGNORE_CASE)
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val txt = line.text.replace(" ", "")
                    if (priceRegex.containsMatchIn(txt)) {
                        val box = line.boundingBox ?: continue
                        acc.clickAt(box.centerX().toFloat(), box.centerY().toFloat())
                        step = "TIM_DANG_KY"
                        return
                    }
                }
            }
            if (scrollCount < 4) {
                scrollCount++
                acc.swipe(screenWidth * 0.5f, screenHeight * 0.75f, screenWidth * 0.5f, screenHeight * 0.30f, 350L)
            } else {
                scrollCount = 0
                acc.swipe(screenWidth * 0.5f, screenHeight * 0.25f, screenWidth * 0.5f, screenHeight * 0.85f, 450L)
            }
        } else if (step == "TIM_DANG_KY") {
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val txt = line.text.lowercase()
                    if (txt.contains("dang ky") || txt.contains("đăng ký") || txt.contains("nhan cuoc") || txt.contains("nhận")) {
                        val box = line.boundingBox ?: continue
                        acc.clickAt(box.centerX().toFloat(), box.centerY().toFloat())
                        step = "TIM_XAC_NHAN"
                        return
                    }
                }
            }
            step = "TIM_GIA"
        } else if (step == "TIM_XAC_NHAN") {
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val txt = line.text.lowercase()
                    if (txt.contains("xac nhan") || txt.contains("xác nhận") || txt.contains("dong y") || txt.contains("đồng ý")) {
                        val box = line.boundingBox ?: continue
                        acc.clickAt(box.centerX().toFloat(), box.centerY().toFloat())
                        step = "TIM_GIA"
                        return
                    }
                }
            }
            step = "TIM_GIA"
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel("sancuoc_ch", "Săn Cuốc Service", NotificationManager.IMPORTANCE_LOW)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, "sancuoc_ch")
            .setContentTitle("Săn Cuốc đang hoạt động")
            .setContentText("Bấm nút nổi để Chạy / Dừng")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        try {
            floatBtn?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        virtualDisplay?.release()
        mediaProjection?.stop()
    }
}
