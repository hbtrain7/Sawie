package com.example.overlayapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "overlay_channel"
        private const val NOTIFICATION_ID = 1
    }

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: View
    private lateinit var floatingButton: Button
    private lateinit var windowParams: WindowManager.LayoutParams

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenshotFile: File? = null
    private var isScreenshotTaken = false

    private val mainHandler = Handler(Looper.getMainLooper())

    // MediaProjection이 중단될 때 리소스 정리
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                releaseProjectionResources()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1

        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode != -1 && data != null) {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = manager.getMediaProjection(resultCode, data)
            mediaProjection?.registerCallback(projectionCallback, mainHandler)
        }

        setupOverlayWindow()
        return START_NOT_STICKY
    }

    // ──────────────────────────────────────────────
    // 오버레이 윈도우 설정
    // ──────────────────────────────────────────────

    private fun setupOverlayWindow() {
        val inflater = LayoutInflater.from(this)
        overlayView = inflater.inflate(R.layout.overlay_layout, null)
        floatingButton = overlayView.findViewById(R.id.floatingButton)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        windowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 50
            y = 200
        }

        attachDragAndClickListener()
        windowManager.addView(overlayView, windowParams)
    }

    // 버튼에 드래그 + 클릭 동시 처리
    private fun attachDragAndClickListener() {
        var initX = 0
        var initY = 0
        var initTouchX = 0f
        var initTouchY = 0f
        var isDragging = false

        floatingButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = windowParams.x
                    initY = windowParams.y
                    initTouchX = event.rawX
                    initTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initTouchX).toInt()
                    val dy = (event.rawY - initTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) {
                        isDragging = true
                        windowParams.x = initX + dx
                        windowParams.y = initY + dy
                        windowManager.updateViewLayout(overlayView, windowParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        handleButtonClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ──────────────────────────────────────────────
    // 버튼 클릭 처리
    // ──────────────────────────────────────────────

    private fun handleButtonClick() {
        if (!isScreenshotTaken) {
            takeScreenshot()
        } else {
            sendScreenshotViaSms()
        }
    }

    // ──────────────────────────────────────────────
    // 스크린샷 촬영
    // ──────────────────────────────────────────────

    private fun takeScreenshot() {
        if (mediaProjection == null) {
            Toast.makeText(this, "화면 캡처 권한이 없습니다. 앱을 재시작해주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "OverlayScreenCapture",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null, null
        )

        // 오버레이가 스크린샷에 찍히지 않도록 잠시 숨김
        overlayView.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            captureImageFromReader(width, height)
        }, 350)
    }

    private fun captureImageFromReader(width: Int, height: Int) {
        val image: Image? = imageReader?.acquireLatestImage()
        if (image != null) {
            try {
                val bitmap = imageToBitmap(image, width, height)
                saveScreenshotToFile(bitmap)
                bitmap.recycle()

                // 촬영 완료 → 버튼을 "보내기"로 전환
                floatingButton.text = getString(R.string.btn_send)
                isScreenshotTaken = true
                Toast.makeText(this, "스크린샷 촬영 완료! '보내기'를 눌러 전송하세요.", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "스크린샷 저장 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                image.close()
            }
        } else {
            Toast.makeText(this, "이미지 캡처에 실패했습니다. 다시 시도해주세요.", Toast.LENGTH_SHORT).show()
        }

        releaseProjectionResources()
        overlayView.visibility = View.VISIBLE
    }

    private fun imageToBitmap(image: Image, targetWidth: Int, targetHeight: Int): Bitmap {
        val planes = image.planes
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val rowPadding = rowStride - pixelStride * image.width

        // rowPadding 때문에 실제 bitmap 너비가 image.width보다 클 수 있음
        val rawBitmap = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888
        )
        rawBitmap.copyPixelsFromBuffer(buffer)

        val croppedBitmap = Bitmap.createBitmap(rawBitmap, 0, 0, targetWidth, targetHeight)
        rawBitmap.recycle()
        return croppedBitmap
    }

    private fun saveScreenshotToFile(bitmap: Bitmap) {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = "Screenshot_$timeStamp.png"

        // getExternalFilesDir은 Android 10+ 에서 별도 권한 불필요
        val dir = getExternalFilesDir("Screenshots")
        dir?.mkdirs()

        screenshotFile = File(dir, fileName)
        screenshotFile?.let { file ->
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.flush()
            }
        }
    }

    // ──────────────────────────────────────────────
    // 문자 앱으로 전송
    // ──────────────────────────────────────────────

    private fun sendScreenshotViaSms() {
        val file = screenshotFile
        if (file == null || !file.exists()) {
            Toast.makeText(this, "스크린샷 파일을 찾을 수 없습니다", Toast.LENGTH_SHORT).show()
            resetButtonState()
            return
        }

        val uri: Uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            file
        )

        // ACTION_SEND + image/png → 문자(MMS) 앱 포함한 공유 선택창 표시
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val chooser = Intent.createChooser(shareIntent, "스크린샷 보내기").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        startActivity(chooser)
        resetButtonState()
    }

    private fun resetButtonState() {
        floatingButton.text = getString(R.string.btn_capture)
        isScreenshotTaken = false
        screenshotFile = null
    }

    // ──────────────────────────────────────────────
    // 리소스 정리
    // ──────────────────────────────────────────────

    private fun releaseProjectionResources() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
    }

    // ──────────────────────────────────────────────
    // 포그라운드 서비스 알림
    // ──────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "오버레이 서비스",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "플로팅 버튼 오버레이 실행 중"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("오버레이 서비스 실행 중")
            .setContentText("플로팅 버튼이 활성화되어 있습니다")
            .setSmallIcon(R.drawable.ic_app_icon)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        if (::overlayView.isInitialized && overlayView.isAttachedToWindow) {
            windowManager.removeView(overlayView)
        }
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        releaseProjectionResources()
    }
}
