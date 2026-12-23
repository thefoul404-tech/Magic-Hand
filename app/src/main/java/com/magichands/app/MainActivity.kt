package com.magichands.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var overlay: MagicOverlayView
    private lateinit var cameraExecutor: ExecutorService
    private var handLandmarker: HandLandmarker? = null
    @Volatile private var lastTimestamp = 0L
    @Volatile private var lastStatus = ""

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else statusText.text = "Izin kamera diperlukan."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        overlay = MagicOverlayView(this)
        statusText = TextView(this).apply {
            text = "MAGIC HANDS • MEMUAT MODEL..."
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(24, 24, 24, 24)
            setShadowLayer(8f, 0f, 0f, Color.CYAN)
        }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(statusText)
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        setStatus("Memuat model deteksi tangan...")
        cameraExecutor.execute {
            try {
                val options = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(
                        BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build()
                    )
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumHands(1)
                    .build()
                handLandmarker = HandLandmarker.createFromOptions(this, options)
            } catch (e: Exception) {
                setStatus("Model gagal dimuat: ${e.message}")
                return@execute
            }

            val providerFuture = ProcessCameraProvider.getInstance(this)
            providerFuture.addListener({
                try {
                    val provider = providerFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()
                    analysis.setAnalyzer(cameraExecutor) { analyzeFrame(it) }
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                    )
                    setStatus("MAGIC HANDS • ARAHKAN SATU TANGAN")
                } catch (e: Exception) {
                    setStatus("Kamera gagal dibuka: ${e.message}")
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    private fun analyzeFrame(image: ImageProxy) {
        try {
            val detector = handLandmarker ?: return
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val pixels = IntArray(image.width * image.height)

            for (y in 0 until image.height) {
                for (x in 0 until image.width) {
                    val i = y * plane.rowStride + x * plane.pixelStride
                    if (i + 2 < bytes.size) {
                        pixels[y * image.width + x] = Color.rgb(
                            bytes[i].toInt() and 255,
                            bytes[i + 1].toInt() and 255,
                            bytes[i + 2].toInt() and 255
                        )
                    }
                }
            }

            val source = android.graphics.Bitmap.createBitmap(
                pixels, image.width, image.height, android.graphics.Bitmap.Config.ARGB_8888
            )
            val rotation = android.graphics.Matrix().apply {
                postRotate(image.imageInfo.rotationDegrees.toFloat())
            }
            val upright = android.graphics.Bitmap.createBitmap(
                source, 0, 0, source.width, source.height, rotation, true
            )
            source.recycle()

            val mpImage = BitmapImageBuilder(upright).build()
            val timestamp = maxOf(SystemClock.uptimeMillis(), lastTimestamp + 1)
            lastTimestamp = timestamp
            val result = detector.detectForVideo(mpImage, timestamp)
            val hand = result.landmarks().firstOrNull()

            if (hand != null && hand.size > 17) {
                val points = intArrayOf(0, 5, 9, 13, 17)
                var x = 0f
                var y = 0f
                for (point in points) {
                    x += hand[point].x()
                    y += hand[point].y()
                }
                overlay.updatePalm(x / points.size, y / points.size, true)
                setStatus("MAGIC HANDS • TANGAN TERDETEKSI")
            } else {
                overlay.updatePalm(0f, 0f, false)
                setStatus("MAGIC HANDS • CARI TANGAN...")
            }
            upright.recycle()
        } catch (_: Exception) {
            // Abaikan frame yang gagal; frame berikutnya tetap diproses.
        } finally {
            image.close()
        }
    }

    private fun setStatus(message: String) {
        if (lastStatus == message) return
        lastStatus = message
        runOnUiThread { if (!isFinishing) statusText.text = message }
    }

    override fun onDestroy() {
        cameraExecutor.execute {
            handLandmarker?.close()
            handLandmarker = null
        }
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}

private class MagicOverlayView(context: android.content.Context) : View(context) {
    @Volatile private var palmX = 0f
    @Volatile private var palmY = 0f
    @Volatile private var visible = false

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        setShadowLayer(34f, 0f, 0f, Color.CYAN)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.rgb(70, 230, 255)
        setShadowLayer(14f, 0f, 0f, Color.CYAN)
    }
    private val detail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.MAGENTA
    }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(20f, 0f, 0f, Color.CYAN)
    }

    init { setLayerType(View.LAYER_TYPE_SOFTWARE, null) }

    fun updatePalm(x: Float, y: Float, show: Boolean) {
        palmX = x
        palmY = y
        visible = show
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!visible) return
        val cx = palmX * width
        val cy = palmY * height
        val radius = minOf(width, height) * 0.075f
        canvas.drawCircle(cx, cy, radius * 1.5f, glow)
        canvas.drawCircle(cx, cy, radius, ring)
        canvas.drawCircle(cx, cy, radius * 0.68f, detail)
        canvas.drawCircle(cx, cy, radius * 0.23f, core)
        val oval = android.graphics.RectF(
            cx - radius * 1.3f, cy - radius * 1.3f,
            cx + radius * 1.3f, cy + radius * 1.3f
        )
        canvas.drawArc(oval, -35f, 105f, false, detail)
        canvas.drawArc(oval, 145f, 105f, false, ring)
    }
}
