package com.magichands.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var diagnosticsText: TextView
    private lateinit var flashButton: Button
    private lateinit var overlay: MagicOverlayView
    private var activeCamera: Camera? = null
    private var flashEnabled = false
    private lateinit var cameraExecutor: ExecutorService
    private var handLandmarker: HandLandmarker? = null
    @Volatile private var lastTimestamp = 0L
    @Volatile private var lastStatus = ""
    @Volatile private var cameraFps = 0f
    @Volatile private var trackingFps = 0f
    @Volatile private var detectionLatencyMs = 0f
    @Volatile private var preparationLatencyMs = 0f
    private var cameraFramesWindow = 0
    private var trackingFramesWindow = 0
    private var fpsWindowStart = 0L
    private var lastDiagnosticsUpdate = 0L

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
        diagnosticsText = TextView(this).apply {
            text = "CAM: -- FPS  TRACK: -- FPS\nPREP: -- ms  DETECT: -- ms\nRENDER: -- FPS"
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setPadding(18, 12, 18, 12)
            setBackgroundColor(Color.argb(165, 12, 12, 18))
        }
        val diagnosticsParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply {
            val margin = (12 * resources.displayMetrics.density).toInt()
            setMargins(margin, (66 * resources.displayMetrics.density).toInt(), margin, margin)
        }
        root.addView(diagnosticsText, diagnosticsParams)
        flashButton = Button(this).apply {
            text = "FLASH: OFF"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(190, 35, 25, 18))
            setOnClickListener { toggleFlash() }
        }
        val flashParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { setMargins(12, 12, 16, 12) }
        root.addView(flashButton, flashParams)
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
                        // Lower analysis resolution reduces per-frame work; preview stays full quality.
                        .setTargetResolution(android.util.Size(480, 360))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()
                    analysis.setAnalyzer(cameraExecutor) { analyzeFrame(it) }
                    provider.unbindAll()
                    activeCamera = provider.bindToLifecycle(
                        this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                    )
                    flashEnabled = false
                    if (activeCamera?.cameraInfo?.hasFlashUnit() == true) {
                        flashButton.isEnabled = true
                        flashButton.text = "FLASH: OFF"
                    } else {
                        flashButton.isEnabled = false
                        flashButton.text = "FLASH: N/A"
                    }
                    setStatus("MAGIC HANDS • ARAHKAN SATU TANGAN")
                } catch (e: Exception) {
                    setStatus("Kamera gagal dibuka: ${e.message}")
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    private fun analyzeFrame(image: ImageProxy) {
        val frameStart = SystemClock.elapsedRealtime()
        cameraFramesWindow++
        var frameBitmap: android.graphics.Bitmap? = null
        try {
            val detector = handLandmarker ?: return
            val preparationStart = SystemClock.elapsedRealtimeNanos()

            // CameraX performs the pixel-format conversion; MediaPipe applies rotation
            // through ImageProcessingOptions without allocating a second rotated Bitmap.
            frameBitmap = image.toBitmap()
            val mpImage = BitmapImageBuilder(frameBitmap!!).build()
            val imageProcessingOptions = ImageProcessingOptions.builder()
                .setRotationDegrees(image.imageInfo.rotationDegrees)
                .build()

            preparationLatencyMs =
                (SystemClock.elapsedRealtimeNanos() - preparationStart) / 1_000_000f
            val timestamp = maxOf(SystemClock.uptimeMillis(), lastTimestamp + 1)
            lastTimestamp = timestamp
            val detectionStart = SystemClock.elapsedRealtimeNanos()
            val result = detector.detectForVideo(mpImage, imageProcessingOptions, timestamp)
            detectionLatencyMs =
                (SystemClock.elapsedRealtimeNanos() - detectionStart) / 1_000_000f
            trackingFramesWindow++
            val hand = result.landmarks().firstOrNull()

            if (hand != null && hand.size > 17) {
                val points = intArrayOf(0, 5, 9, 13, 17)
                var x = 0f
                var y = 0f
                for (point in points) {
                    x += hand[point].x()
                    y += hand[point].y()
                }
                val palmWidth = sqrt(
                    (hand[5].x() - hand[17].x()) * (hand[5].x() - hand[17].x()) +
                    (hand[5].y() - hand[17].y()) * (hand[5].y() - hand[17].y())
                )
                val viewWidth = previewView.width.coerceAtLeast(1)
                val viewHeight = previewView.height.coerceAtLeast(1)
                val mappedPoints = points.map { point ->
                    mapLandmarkToPreview(
                        hand[point].x(),
                        hand[point].y(),
                        image.width,
                        image.height,
                        image.imageInfo.rotationDegrees,
                        viewWidth,
                        viewHeight
                    )
                }
                val centerX = mappedPoints.sumOf { it.first.toDouble() }.toFloat() / mappedPoints.size
                val centerY = mappedPoints.sumOf { it.second.toDouble() }.toFloat() / mappedPoints.size

                val mappedThumbSide = mapLandmarkToPreview(
                    hand[5].x(), hand[5].y(), image.width, image.height,
                    image.imageInfo.rotationDegrees, viewWidth, viewHeight
                )
                val mappedPinkySide = mapLandmarkToPreview(
                    hand[17].x(), hand[17].y(), image.width, image.height,
                    image.imageInfo.rotationDegrees, viewWidth, viewHeight
                )
                val screenPalmWidth = sqrt(
                    ((mappedThumbSide.first - mappedPinkySide.first) * viewWidth).let { it * it } +
                    ((mappedThumbSide.second - mappedPinkySide.second) * viewHeight).let { it * it }
                ) / viewWidth

                overlay.updatePalm(centerX, centerY, screenPalmWidth, true)
                setStatus("MAGIC HANDS • TANGAN TERDETEKSI")
            } else {
                overlay.updatePalm(0f, 0f, 0f, false)
                setStatus("MAGIC HANDS • CARI TANGAN...")
            }
        } catch (_: Exception) {
            // Abaikan frame yang gagal; frame berikutnya tetap diproses.
        } finally {
            frameBitmap?.recycle()
            image.close()
            updatePerformanceMetrics(frameStart)
        }
    }

    /**
     * MediaPipe landmarks are normalized in the rotated image coordinate space.
     * Map that space into PreviewView's FILL_CENTER viewport so the overlay follows
     * the visible camera crop instead of treating image coordinates as screen coordinates.
     */
    private fun mapLandmarkToPreview(
        x: Float,
        y: Float,
        imageWidth: Int,
        imageHeight: Int,
        rotationDegrees: Int,
        viewWidth: Int,
        viewHeight: Int
    ): Pair<Float, Float> {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        val rotated = rotation == 90 || rotation == 270
        val uprightWidth = if (rotated) imageHeight.toFloat() else imageWidth.toFloat()
        val uprightHeight = if (rotated) imageWidth.toFloat() else imageHeight.toFloat()

        val scale = maxOf(viewWidth / uprightWidth, viewHeight / uprightHeight)
        val scaledWidth = uprightWidth * scale
        val scaledHeight = uprightHeight * scale
        val offsetX = (viewWidth - scaledWidth) * 0.5f
        val offsetY = (viewHeight - scaledHeight) * 0.5f

        val screenX = (x * scaledWidth + offsetX) / viewWidth
        val screenY = (y * scaledHeight + offsetY) / viewHeight
        return screenX.coerceIn(0f, 1f) to screenY.coerceIn(0f, 1f)
    }

    private fun updatePerformanceMetrics(frameStart: Long) {
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStart == 0L) fpsWindowStart = now
        val windowDuration = now - fpsWindowStart
        if (windowDuration >= 1000L) {
            cameraFps = cameraFramesWindow * 1000f / windowDuration
            trackingFps = trackingFramesWindow * 1000f / windowDuration
            cameraFramesWindow = 0
            trackingFramesWindow = 0
            fpsWindowStart = now
        }
        if (now - lastDiagnosticsUpdate >= 500L) {
            lastDiagnosticsUpdate = now
            val report = String.format(
                java.util.Locale.US,
                "CAM: %.1f FPS  TRACK: %.1f FPS\nPREP: %.1f ms  DETECT: %.1f ms\nRENDER: %.1f FPS",
                cameraFps,
                trackingFps,
                preparationLatencyMs,
                detectionLatencyMs,
                overlay.renderFps
            )
            runOnUiThread {
                if (!isFinishing) diagnosticsText.text = report
            }
        }
    }

    private fun toggleFlash() {
        val cam = activeCamera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) {
            flashButton.text = "FLASH: N/A"
            return
        }
        val requestedState = !flashEnabled
        val future = cam.cameraControl.enableTorch(requestedState)
        future.addListener({
            try {
                future.get()
                flashEnabled = requestedState
                flashButton.text = if (flashEnabled) "FLASH: ON" else "FLASH: OFF"
            } catch (_: Exception) {
                flashButton.text = if (flashEnabled) "FLASH: ON" else "FLASH: OFF"
                setStatus("Flash tidak dapat diaktifkan.")
            }
        }, ContextCompat.getMainExecutor(this))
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
    @Volatile private var targetX = 0f
    @Volatile private var targetY = 0f
    @Volatile private var targetHandWidth = 0.25f
    @Volatile private var visible = false
    @Volatile private var lastSeenAt = 0L
    @Volatile private var lastUpdateAt = 0L
    @Volatile private var velocityX = 0f
    @Volatile private var velocityY = 0f

    private var smoothX = 0f
    private var smoothY = 0f
    private var smoothRadius = 0f
    private var lastDrawTime = 0L
    private val startTime = SystemClock.uptimeMillis()
    private var renderFramesWindow = 0
    private var renderWindowStart = 0L
    @Volatile var renderFps = 0f
        private set

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 125, 24)
        setShadowLayer(42f, 0f, 0f, Color.rgb(255, 105, 10))
    }
    private val hotGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 190, 75)
        setShadowLayer(24f, 0f, 0f, Color.rgb(255, 135, 25))
    }
    private val outerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        color = Color.rgb(255, 170, 65)
        setShadowLayer(13f, 0f, 0f, Color.rgb(255, 105, 15))
    }
    private val fineRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = Color.rgb(255, 225, 165)
    }
    private val runePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(255, 188, 85)
        setShadowLayer(8f, 0f, 0f, Color.rgb(255, 115, 20))
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 225, 170)
        setShadowLayer(10f, 0f, 0f, Color.rgb(255, 125, 20))
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 245, 215)
        setShadowLayer(22f, 0f, 0f, Color.rgb(255, 150, 35))
    }

    init { setLayerType(View.LAYER_TYPE_SOFTWARE, null) }

    fun updatePalm(x: Float, y: Float, handWidth: Float, show: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (show) {
            val previousTime = lastUpdateAt
            val dt = now - previousTime
            if (previousTime > 0L && dt in 8L..120L) {
                val measuredVX = ((x - targetX) / dt).coerceIn(-0.0018f, 0.0018f)
                val measuredVY = ((y - targetY) / dt).coerceIn(-0.0018f, 0.0018f)
                velocityX = velocityX * 0.35f + measuredVX * 0.65f
                velocityY = velocityY * 0.35f + measuredVY * 0.65f
            } else {
                velocityX = 0f
                velocityY = 0f
            }
            targetX = x
            targetY = y
            targetHandWidth = handWidth.coerceIn(0.12f, 0.65f)
            lastUpdateAt = now
            lastSeenAt = now
            visible = true
        } else {
            // Keep the last valid spell visible through short detector dropouts.
            visible = now - lastSeenAt <= 550L
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        if (width == 0 || height == 0) return
        if (!visible || now - lastSeenAt > 550L) {
            visible = false
            return
        }

        if (renderWindowStart == 0L) renderWindowStart = now
        renderFramesWindow++
        val renderWindowDuration = now - renderWindowStart
        if (renderWindowDuration >= 1000L) {
            renderFps = renderFramesWindow * 1000f / renderWindowDuration
            renderFramesWindow = 0
            renderWindowStart = now
        }

        val elapsed = (now - startTime) / 1000f
        // Briefly predict motion between detector frames to reduce visible stepping.
        val predictionMs = (now - lastUpdateAt).coerceIn(0L, 70L).toFloat()
        val predictedX = (targetX + velocityX * predictionMs).coerceIn(0f, 1f)
        val predictedY = (targetY + velocityY * predictionMs).coerceIn(0f, 1f)
        val desiredX = predictedX * width
        val desiredY = predictedY * height
        val minSide = minOf(width, height).toFloat()
        val desiredRadius = (width * targetHandWidth * 0.88f)
            .coerceIn(minSide * 0.17f, minSide * 0.34f)

        if (smoothRadius == 0f) {
            smoothX = desiredX
            smoothY = desiredY
            smoothRadius = desiredRadius
        }
        // Adaptive smoothing: less lag during movement, more stability when nearly still.
        val deltaMs = if (lastDrawTime == 0L) 16L else (now - lastDrawTime).coerceIn(1L, 50L)
        lastDrawTime = now
        val dx = desiredX - smoothX
        val dy = desiredY - smoothY
        val speed = sqrt(dx * dx + dy * dy) / (deltaMs / 1000f)
        val timeConstant = if (speed > minSide * 0.65f) 0.022f else 0.055f
        val alpha = (1f - exp(-(deltaMs / 1000f) / timeConstant)).coerceIn(0.18f, 0.92f)
        smoothX += dx * alpha
        smoothY += dy * alpha
        smoothRadius += (desiredRadius - smoothRadius) * 0.18f

        val cx = smoothX
        val cy = smoothY
        val pulse = 1f + 0.035f * sin(elapsed * 3.2f)
        val radius = smoothRadius * pulse

        // Layered warm glow.
        canvas.drawCircle(cx, cy, radius * 1.18f, glow)
        canvas.drawCircle(cx, cy, radius * 0.72f, hotGlow)

        // Outer segmented ring and rotating radial geometry.
        canvas.save()
        canvas.rotate(elapsed * 25f, cx, cy)
        canvas.drawCircle(cx, cy, radius, outerRing)
        canvas.drawCircle(cx, cy, radius * 0.94f, fineRing)
        drawTicks(canvas, cx, cy, radius * 0.97f, 64, radius * 0.045f)
        drawSegmentedRing(canvas, cx, cy, radius * 1.08f, 24, 7f, outerRing)
        canvas.restore()

        // Middle ring turns in the opposite direction.
        canvas.save()
        canvas.rotate(-elapsed * 43f, cx, cy)
        canvas.drawCircle(cx, cy, radius * 0.76f, runePaint)
        drawTicks(canvas, cx, cy, radius * 0.76f, 24, radius * 0.105f)
        drawGlyphs(canvas, cx, cy, radius * 0.61f, 16, radius)
        canvas.restore()

        // Inner mandala geometry.
        canvas.save()
        canvas.rotate(elapsed * 62f, cx, cy)
        canvas.drawCircle(cx, cy, radius * 0.43f, fineRing)
        drawPolygon(canvas, cx, cy, radius * 0.40f, 8, runePaint)
        drawPolygon(canvas, cx, cy, radius * 0.29f, 8, fineRing, Math.PI.toFloat() / 8f)
        for (i in 0 until 8) {
            val a = i * (Math.PI.toFloat() * 2f / 8f)
            val x1 = cx + cos(a) * radius * 0.29f
            val y1 = cy + sin(a) * radius * 0.29f
            val x2 = cx + cos(a + 0.38f) * radius * 0.43f
            val y2 = cy + sin(a + 0.38f) * radius * 0.43f
            canvas.drawLine(x1, y1, x2, y2, runePaint)
        }
        canvas.restore()

        // Small orbiting embers, with varied paths and brightness.
        for (i in 0 until 42) {
            val phase = i * (Math.PI.toFloat() * 2f / 42f)
            val direction = if (i % 3 == 0) -1f else 1f
            val angle = phase + elapsed * direction * (0.55f + (i % 5) * 0.13f)
            val orbit = radius * (0.88f + (i % 7) * 0.055f)
            val flicker = 0.35f + 0.65f * (0.5f + 0.5f * sin(elapsed * (3f + i % 4) + phase))
            val px = cx + cos(angle) * orbit
            val py = cy + sin(angle) * orbit
            particlePaint.alpha = (90 + 165 * flicker).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, py, 1.5f + 2.8f * flicker, particlePaint)

            if (i % 2 == 0) {
                val tail = radius * (0.035f + 0.035f * flicker)
                canvas.drawLine(
                    px, py,
                    px + cos(angle) * tail,
                    py + sin(angle) * tail,
                    fineRing
                )
            }
        }

        // Bright central seal.
        canvas.drawCircle(cx, cy, radius * 0.105f, hotGlow)
        canvas.drawCircle(cx, cy, radius * 0.055f, corePaint)
        canvas.drawCircle(cx, cy, radius * 0.17f, fineRing)

        postInvalidateDelayed(16L)
    }

    private fun drawTicks(
        canvas: Canvas, cx: Float, cy: Float, r: Float,
        count: Int, length: Float
    ) {
        for (i in 0 until count) {
            val a = Math.PI.toFloat() * 2f * i / count
            val major = i % 4 == 0
            val inner = r - length * if (major) 1.8f else 0.65f
            val outer = r + length * if (major) 0.45f else 0.12f
            canvas.drawLine(
                cx + cos(a) * inner, cy + sin(a) * inner,
                cx + cos(a) * outer, cy + sin(a) * outer,
                if (major) runePaint else fineRing
            )
        }
    }

    private fun drawSegmentedRing(
        canvas: Canvas, cx: Float, cy: Float, r: Float,
        count: Int, sweep: Float, paint: Paint
    ) {
        val rect = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
        for (i in 0 until count) {
            canvas.drawArc(rect, i * (360f / count), sweep, false, paint)
        }
    }

    private fun drawGlyphs(
        canvas: Canvas, cx: Float, cy: Float, r: Float, count: Int, scale: Float
    ) {
        for (i in 0 until count) {
            val a = Math.PI.toFloat() * 2f * i / count
            val gx = cx + cos(a) * r
            val gy = cy + sin(a) * r
            val tangentX = -sin(a)
            val tangentY = cos(a)
            val s = scale * (0.035f + (i % 3) * 0.009f)
            // Repeating angular glyph-like marks rather than plain dots.
            canvas.drawLine(
                gx - tangentX * s, gy - tangentY * s,
                gx + tangentX * s, gy + tangentY * s, runePaint
            )
            canvas.drawLine(
                gx, gy,
                gx + cos(a + 0.55f) * s * 1.2f,
                gy + sin(a + 0.55f) * s * 1.2f, fineRing
            )
            if (i % 2 == 0) {
                canvas.drawCircle(gx, gy, s * 0.22f, fineRing)
            }
        }
    }

    private fun drawPolygon(
        canvas: Canvas, cx: Float, cy: Float, r: Float,
        sides: Int, paint: Paint, offset: Float = 0f
    ) {
        val path = android.graphics.Path()
        for (i in 0 until sides) {
            val a = offset + i * (Math.PI.toFloat() * 2f / sides)
            val x = cx + cos(a) * r
            val y = cy + sin(a) * r
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, paint)
    }
}
