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
import kotlin.math.cos
import kotlin.math.sin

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
    private val startTime = SystemClock.uptimeMillis()

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 145, 35)
        setShadowLayer(28f, 0f, 0f, Color.rgb(255, 105, 15))
    }
    private val outerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.rgb(255, 174, 65)
        setShadowLayer(12f, 0f, 0f, Color.rgb(255, 115, 20))
    }
    private val fineRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.7f
        color = Color.rgb(255, 218, 145)
    }
    private val runePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(255, 190, 90)
        setShadowLayer(7f, 0f, 0f, Color.rgb(255, 125, 25))
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 218, 150)
        setShadowLayer(9f, 0f, 0f, Color.rgb(255, 125, 25))
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 238, 195)
        setShadowLayer(15f, 0f, 0f, Color.rgb(255, 145, 35))
    }
    private val oval = android.graphics.RectF()

    init { setLayerType(View.LAYER_TYPE_SOFTWARE, null) }

    fun updatePalm(x: Float, y: Float, show: Boolean) {
        palmX = x
        palmY = y
        visible = show
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!visible || width == 0 || height == 0) return

        val elapsed = (SystemClock.uptimeMillis() - startTime) / 1000f
        val cx = palmX * width
        val cy = palmY * height
        val radius = minOf(width, height) * 0.115f

        // Soft glow beneath the spell circle.
        canvas.drawCircle(cx, cy, radius * 1.22f, glow)

        // Three rings rotate at different speeds and in opposite directions.
        canvas.save()
        canvas.rotate(elapsed * 42f, cx, cy)
        canvas.drawCircle(cx, cy, radius, outerRing)
        canvas.drawCircle(cx, cy, radius * 0.84f, fineRing)
        drawRadialMarks(canvas, cx, cy, radius * 0.91f, 32, radius * 0.075f)
        drawRunes(canvas, cx, cy, radius * 0.72f, 12, elapsed)
        canvas.restore()

        canvas.save()
        canvas.rotate(-elapsed * 68f, cx, cy)
        canvas.drawCircle(cx, cy, radius * 0.59f, runePaint)
        drawRadialMarks(canvas, cx, cy, radius * 0.59f, 16, radius * 0.12f)
        canvas.restore()

        canvas.save()
        canvas.rotate(elapsed * 105f, cx, cy)
        canvas.drawCircle(cx, cy, radius * 0.36f, fineRing)
        canvas.drawArc(
            cx - radius * 1.13f, cy - radius * 1.13f,
            cx + radius * 1.13f, cy + radius * 1.13f,
            18f, 78f, false, runePaint
        )
        canvas.drawArc(
            cx - radius * 1.13f, cy - radius * 1.13f,
            cx + radius * 1.13f, cy + radius * 1.13f,
            198f, 78f, false, runePaint
        )
        canvas.restore()

        // Orbiting sparks and small particles.
        for (i in 0 until 26) {
            val phase = i * (Math.PI.toFloat() * 2f / 26f)
            val speed = if (i % 2 == 0) 0.9f else -0.68f
            val angle = phase + elapsed * speed
            val orbit = radius * (0.78f + 0.34f * ((i % 5) / 4f))
            val pulse = 0.65f + 0.35f * sin(elapsed * 4f + phase)
            val px = cx + cos(angle) * orbit
            val py = cy + sin(angle) * orbit
            particlePaint.alpha = (130 + 125 * pulse).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, py, 1.5f + 2.1f * pulse, particlePaint)

            // Short outward-moving sparks.
            val trail = 5f + 9f * (0.5f + 0.5f * sin(elapsed * 3f + phase))
            canvas.drawLine(
                px, py,
                px + cos(angle) * trail,
                py + sin(angle) * trail,
                fineRing
            )
        }

        canvas.drawCircle(cx, cy, radius * 0.105f, corePaint)
        canvas.drawCircle(cx, cy, radius * 0.045f, fineRing)

        // Keep the effect animated while a hand is visible.
        postInvalidateDelayed(16L)
    }

    private fun drawRadialMarks(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        ringRadius: Float,
        count: Int,
        markLength: Float
    ) {
        for (i in 0 until count) {
            val angle = (Math.PI.toFloat() * 2f * i / count)
            val inner = ringRadius - markLength * if (i % 4 == 0) 1.55f else 0.65f
            val outer = ringRadius + markLength * if (i % 4 == 0) 0.45f else 0.2f
            canvas.drawLine(
                cx + cos(angle) * inner,
                cy + sin(angle) * inner,
                cx + cos(angle) * outer,
                cy + sin(angle) * outer,
                runePaint
            )
        }
    }

    private fun drawRunes(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        runeRadius: Float,
        count: Int,
        elapsed: Float
    ) {
        for (i in 0 until count) {
            val angle = (Math.PI.toFloat() * 2f * i / count)
            val x = cx + cos(angle) * runeRadius
            val y = cy + sin(angle) * runeRadius
            val tangentX = -sin(angle)
            val tangentY = cos(angle)
            val size = 5f + (i % 3) * 1.5f
            canvas.drawLine(
                x - tangentX * size, y - tangentY * size,
                x + tangentX * size, y + tangentY * size,
                runePaint
            )
            canvas.drawLine(
                x, y,
                x + cos(angle + 0.55f) * size,
                y + sin(angle + 0.55f) * size,
                fineRing
            )
        }
    }
}
