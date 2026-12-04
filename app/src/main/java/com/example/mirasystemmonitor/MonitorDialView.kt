package com.example.mirasystemmonitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class MonitorDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val design = 360f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val background: Bitmap
    private var snapshot = MonitorSnapshot.Disconnected
    private var displayedCpu = 0f
    private var displayedMemory = 0f
    private var elapsedMs = 0L
    private var lastFrameMs = 0L
    private val downloadWave = Path()
    private val uploadWave = Path()
    private val downloadHistory = FloatArray(WAVE_SAMPLES)
    private val uploadHistory = FloatArray(WAVE_SAMPLES)

    // Reused across frames: allocating these inside onDraw was the main source of GC churn.
    private val arcBounds = RectF()
    private val litTicks = Path()
    private val dashTicks = Path()
    private val coolPath = Path()
    private val warmPath = Path()
    private val fanBladePath = Path()
    private val designRect = RectF(0f, 0f, design, design)
    private val connBoundsA = RectF(169f, 122f, 181f, 130f)
    private val connBoundsB = RectF(184f, 123f, 190f, 132f)
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)
    private var clockText = ""
    private var clockMinute = -1L
    private val sansTypeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    // Gradients are immutable for a given geometry; rebuilding them per frame forced a
    // shader upload 40 times per second.
    private val downloadFillShader: LinearGradient by lazy {
        LinearGradient(0f, 85f, 0f, 113f, Color.argb(150, 56, 207, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }
    private val uploadFillShader: LinearGradient by lazy {
        LinearGradient(0f, 85f, 0f, 113f, Color.argb(150, 255, 92, 100), Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }
    private val waveFillPath = Path()

    // Geometry of the 360dp design space inside the view; the plate is rasterised by
    // buildStaticBitmap() into a separate layer.
    private var layerScale = 1f
    private var layerOffsetX = 0f
    private var layerOffsetY = 0f

    private val ticker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || visibility != VISIBLE) return
            val now = android.os.SystemClock.uptimeMillis()
            elapsedMs += if (lastFrameMs == 0L) FRAME_INTERVAL_MS else (now - lastFrameMs).coerceIn(0L, 120L)
            lastFrameMs = now

            val previousCpu = displayedCpu
            val previousMemory = displayedMemory
            displayedCpu = approach(displayedCpu, snapshot.cpuPercent, 0.45f)
            displayedMemory = approach(displayedMemory, snapshot.memoryPercent, 0.45f)
            val minute = System.currentTimeMillis() / 60_000L
            val clockDirty = minute != clockMinute

            val animating = displayedCpu != previousCpu ||
                displayedMemory != previousMemory ||
                clockDirty ||
                fanIsSpinning()
            if (animating) {
                invalidate()
                postDelayed(this, FRAME_INTERVAL_MS)
            } else {
                // Idle: nothing on screen changes, so stop rasterising entirely.
                postDelayed(this, IDLE_INTERVAL_MS)
            }
        }
    }

    private fun fanIsSpinning(): Boolean {
        val rpm = snapshot.chassisRpm ?: snapshot.psuRpm ?: snapshot.gpuRpm
        val percent = if (rpm == null) snapshot.gpuPercent else null
        return (rpm != null && rpm > 0) || (percent != null && percent > 0f)
    }

    init {
        // Hardware rendering: setShadowLayer blurs are CPU-only on 5.1, so the halo is
        // built from layered strokes instead (see glowPath/glowArc).
        background = BitmapFactory.decodeResource(resources, R.drawable.monitor_background)
    }

    fun setSnapshot(value: MonitorSnapshot) {
        if (!value.connected) {
            snapshot = MonitorSnapshot.Disconnected
            displayedCpu = 0f
            displayedMemory = 0f
            downloadHistory.fill(0f)
            uploadHistory.fill(0f)
            invalidate()
            return
        }
        val calculatedMemoryPercent = if (value.memoryTotalBytes > 0L) {
            value.memoryUsedBytes * 100f / value.memoryTotalBytes
        } else {
            value.memoryPercent
        }
        snapshot = value.copy(memoryPercent = calculatedMemoryPercent.coerceIn(0f, 100f))
        appendNetworkSample(downloadHistory, value.downloadBytesPerSecond)
        appendNetworkSample(uploadHistory, value.uploadBytesPerSecond)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameMs = 0L
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            layerScale = min(w / design, h / design)
            layerOffsetX = (w - design * layerScale) / 2f
            layerOffsetY = (h - design * layerScale) / 2f
        }
    }

    override fun onDraw(canvas: Canvas) {
        // The plate lives in its own ImageView, so only the moving parts are redrawn here.
        canvas.save()
        canvas.translate(layerOffsetX, layerOffsetY)
        canvas.scale(layerScale, layerScale)
        drawDynamic(canvas)
        canvas.restore()
    }

    /** Renders the immutable plate at native pixel size for the backing ImageView. */
    fun buildStaticBitmap(width: Int, height: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        layerScale = min(width / design, height / design)
        layerOffsetX = (width - design * layerScale) / 2f
        layerOffsetY = (height - design * layerScale) / 2f

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(15, 15, 15))
        canvas.save()
        canvas.translate(layerOffsetX, layerOffsetY)
        canvas.scale(layerScale, layerScale)
        // The supplied plate already contains the circular bezel and divider lines.
        canvas.drawBitmap(background, Rect(0, 6, background.width, 489), designRect, backgroundPaint)
        drawNetworkStatic(canvas)
        drawGaugeStatic(canvas, 87f, 182f, 68f, GREEN, "CPU", true)
        drawGaugeStatic(canvas, 273f, 182f, 68f, ORANGE, "RAM", false)
        drawBottomStatic(canvas)
        canvas.restore()
        return bitmap
    }

    private fun drawDynamic(canvas: Canvas) {
        drawNetworkDynamic(canvas)
        drawGaugeDynamic(canvas, 87f, 182f, 68f, displayedCpu, GREEN, "CPU", snapshot.connected)
        drawGaugeDynamic(canvas, 273f, 182f, 68f, displayedMemory, ORANGE, "RAM", snapshot.connected)
        drawConnectionMark(canvas)
        drawBottomDynamic(canvas)
    }

    // ---------- static layer ----------

    private fun drawNetworkStatic(canvas: Canvas) {
        // These accents follow the same circular boundary as the supplied plate.
        // Using two small ellipses made them look like detached eyebrows.
        val rim = RectF(4f, 4f, 356f, 356f)
        glowArc(canvas, rim, 205f, 61f, CYAN, 2.5f)
        glowArc(canvas, rim, 274f, 61f, RED, 2.5f)
    }

    private fun drawGaugeStatic(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
        label: String,
        cpu: Boolean
    ) {
        arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
        stroke(Color.argb(95, Color.red(color), Color.green(color), Color.blue(color)), 3.8f)
        canvas.drawArc(arcBounds, GAUGE_START, GAUGE_SWEEP, false, paint)

        // All 34 tick slots are baked into one path; the lit subset is drawn per frame.
        dashTicks.reset()
        buildTicks(dashTicks, cx, cy, radius)
        line(dashTicks, Color.rgb(26, 56, 51), 2f, canvas)

        drawChipIcon(canvas, cx, cy - 31f, color, cpu)
        text(canvas, label, cx, cy + 2f, 14f, Color.WHITE, Paint.Align.CENTER)
    }

    private fun buildTicks(path: Path, cx: Float, cy: Float, radius: Float) {
        for (i in 0 until TICK_COUNT) {
            val angle = Math.toRadians((GAUGE_START + i * (GAUGE_SWEEP / (TICK_COUNT - 1))).toDouble())
            val r1 = radius - 10f
            val r2 = radius - if (i % 5 == 0) 2f else 6f
            val c = cos(angle).toFloat()
            val s = sin(angle).toFloat()
            path.moveTo(cx + c * r1, cy + s * r1)
            path.lineTo(cx + c * r2, cy + s * r2)
        }
    }

    // ---------- dynamic layer ----------

    private fun drawGaugeDynamic(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        value: Float,
        color: Int,
        label: String,
        connected: Boolean
    ) {
        val progressSweep = GAUGE_SWEEP * (value / 100f).coerceIn(0f, 1f)
        if (progressSweep > 0f) {
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
            glowArc(canvas, arcBounds, GAUGE_START, progressSweep, color, 4.2f)
            drawGaugeEndpoint(canvas, cx, cy, radius, GAUGE_START + progressSweep, color)

            // Single path + single shadow layer instead of one per lit tick.
            litTicks.reset()
            val lastLit = ((TICK_COUNT - 1) * (value / 100f)).toInt().coerceIn(-1, TICK_COUNT - 1)
            for (i in 0..lastLit) {
                val angle = Math.toRadians((GAUGE_START + i * (GAUGE_SWEEP / (TICK_COUNT - 1))).toDouble())
                val r1 = radius - 10f
                val r2 = radius - if (i % 5 == 0) 2f else 6f
                val c = cos(angle).toFloat()
                val s = sin(angle).toFloat()
                litTicks.moveTo(cx + c * r1, cy + s * r1)
                litTicks.lineTo(cx + c * r2, cy + s * r2)
            }
            if (lastLit >= 0) line(litTicks, color, 2.2f, canvas)
        }

        val valueText = if (connected) "${percent(value)}%" else "--"
        glowingText(canvas, valueText, cx, cy + 20f, 16f, Color.WHITE, Paint.Align.CENTER)
        if (label == "RAM") {
            val memoryText = if (connected && snapshot.memoryTotalBytes > 0L) {
                formatBytes(snapshot.memoryUsedBytes) + " / " + formatBytes(snapshot.memoryTotalBytes)
            } else {
                "-- / --"
            }
            text(canvas, memoryText, cx, cy + 31f, 6.5f, color, Paint.Align.CENTER)
        }
    }

    private fun drawNetworkDynamic(canvas: Canvas) {
        drawSpeed(canvas, 101f, 69f, "↓", if (snapshot.connected) speed(snapshot.downloadBytesPerSecond) else "--", snapshot.downloadBytesPerSecond, CYAN)
        drawSpeed(canvas, 259f, 69f, "↑", if (snapshot.connected) speed(snapshot.uploadBytesPerSecond) else "--", snapshot.uploadBytesPerSecond, RED)
        drawWave(canvas, downloadWave, downloadHistory, 37f, 82f, 122f, CYAN, snapshot.downloadBytesPerSecond)
        drawWave(canvas, uploadWave, uploadHistory, 201f, 82f, 122f, RED, snapshot.uploadBytesPerSecond)
    }

    private fun drawConnectionMark(canvas: Canvas) {
        val color = if (snapshot.connected) Color.rgb(173, 202, 224) else Color.rgb(90, 95, 106)
        stroke(color, 1.1f)
        canvas.drawRoundRect(connBoundsA, 0.8f, 0.8f, paint)
        line(canvas, color, 1f, 175f, 130f, 175f, 132f)
        line(canvas, color, 1f, 172f, 132f, 178f, 132f)
        canvas.drawRoundRect(connBoundsB, 0.7f, 0.7f, paint)
        fillCircle(canvas, color, 187f, 129.8f, 0.65f, 0f)
        text(canvas, "SYSTEM", 180f, 244f, 6.5f, color, Paint.Align.CENTER)
        text(canvas, "STATUS", 180f, 252f, 6.5f, color, Paint.Align.CENTER)
    }

    private fun drawBottomStatic(canvas: Canvas) {
        coolPath.reset()
        coolPath.moveTo(29f, 276f)
        coolPath.cubicTo(52f, 302f, 77f, 329f, 99f, 329f)
        coolPath.cubicTo(116f, 329f, 122f, 304f, 141f, 304f)
        coolPath.cubicTo(153f, 304f, 168f, 304f, 180f, 304f)
        warmPath.reset()
        warmPath.moveTo(180f, 304f)
        warmPath.cubicTo(192f, 304f, 207f, 304f, 219f, 304f)
        warmPath.cubicTo(238f, 304f, 244f, 329f, 261f, 329f)
        warmPath.cubicTo(283f, 329f, 308f, 302f, 331f, 276f)
        drawNeonPath(canvas, coolPath, CYAN)
        drawNeonPath(canvas, warmPath, ORANGE_GLOW)

        // Thermometer housing and fan cage never change.
        stroke(CYAN, 1.3f)
        paint.setShadowLayer(4f, 0f, 0f, CYAN)
        canvas.drawRoundRect(RectF(72f - 2.2f, 287f - 9f, 72f + 2.2f, 287f + 3f), 2.2f, 2.2f, paint)
        canvas.drawCircle(72f, 287f + 5f, 4.3f, paint)
        paint.clearShadowLayer()
        line(canvas, CYAN, 1.4f, 72f, 287f - 5.5f, 72f, 287f + 5f)
        line(canvas, CYAN, 0.9f, 72f + 4.5f, 287f - 5f, 72f + 7f, 287f - 5f)
        line(canvas, CYAN, 0.9f, 72f + 4.5f, 287f - 1f, 72f + 7f, 287f - 1f)

        stroke(ORANGE_ICON, 1.2f)
        paint.setShadowLayer(4f, 0f, 0f, ORANGE_ICON)
        canvas.drawCircle(208f, 286f, 8.5f, paint)
        canvas.drawCircle(208f, 286f, 1.7f, paint)
        paint.clearShadowLayer()

        text(canvas, "MONITORING", 180f, 319f, 7.5f, Color.rgb(143, 158, 177), Paint.Align.CENTER)
        listOf("机箱" to 284f, "电源" to 297f, "GPU" to 310f).forEach { (label, y) ->
            text(canvas, label, 239f, y, 5.2f, Color.rgb(190, 166, 122), Paint.Align.LEFT)
        }
    }

    private fun drawBottomDynamic(canvas: Canvas) {
        drawThermometerDynamic(canvas, 72f, 287f, CYAN, snapshot.temperatureC)
        val fanRpmForIcon = snapshot.chassisRpm ?: snapshot.psuRpm ?: snapshot.gpuRpm
        val fanPercentForIcon = if (fanRpmForIcon == null) snapshot.gpuPercent else null
        drawFanBlades(canvas, 208f, 286f, ORANGE_ICON, fanRpmForIcon, fanPercentForIcon)

        val temperature = if (snapshot.connected) {
            snapshot.temperatureC?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--"
        } else {
            "--"
        }
        text(canvas, temperature, 107f, 291f, 8.5f, Color.rgb(188, 211, 225), Paint.Align.CENTER)

        val fans = listOf(snapshot.chassisRpm, snapshot.psuRpm, snapshot.gpuRpm)
        fans.forEachIndexed { index, rpm ->
            val y = 284f + index * 13f
            text(
                canvas,
                if (snapshot.connected) rpm?.let { "$it" } ?: "--" else "--",
                281f,
                y,
                6.2f,
                Color.rgb(236, 198, 132),
                Paint.Align.RIGHT
            )
        }

        val minute = System.currentTimeMillis() / 60_000L
        if (minute != clockMinute) {
            clockMinute = minute
            clockText = clockFormat.format(Date())
        }
        glowingText(canvas, clockText, 180f, 343f, 20f, Color.WHITE, Paint.Align.CENTER)
    }

    private fun drawNeonPath(canvas: Canvas, path: Path, color: Int) {
        // Layered strokes create the soft tube glow and a crisp luminous core.
        glowPath(canvas, path, color, 2.8f, 8f)
        glowPath(canvas, path, color, 1.9f, 4f)
        glowPath(canvas, path, color, 0.9f, 1.5f)
    }

    private fun drawThermometerDynamic(canvas: Canvas, cx: Float, cy: Float, color: Int, temperatureC: Float?) {
        val temperature = temperatureC?.coerceIn(0f, 100f) ?: return
        val fillHeight = 7f + temperature / 100f * 10f
        // No continuous pulse: the display idles without redrawing, so animation would stall.
        fillCircle(canvas, color, cx, cy + 5f, 3.2f, 0f)
        stroke(color, 2.1f)
        paint.setShadowLayer(3f, 0f, 0f, color)
        canvas.drawLine(cx, cy + 4f, cx, cy - 9f + fillHeight, paint)
        paint.clearShadowLayer()
    }

    private fun drawFanBlades(canvas: Canvas, cx: Float, cy: Float, color: Int, fanRpm: Int?, fanPercent: Float?) {
        val visibleRevolutionsPerSecond = when {
            fanRpm != null && fanRpm > 0 -> fanRpm.coerceIn(300, 2400) / 1200f
            fanPercent != null && fanPercent > 0f -> (fanPercent.coerceIn(1f, 100f) / 100f) * 1.8f
            else -> 0f
        }
        // Blades stay drawn at 0 RPM; only the rotation stops.
        val rotation = if (visibleRevolutionsPerSecond <= 0f) 0f
        else (elapsedMs / 1000.0 * visibleRevolutionsPerSecond * 360.0 % 360.0).toFloat()
        canvas.save()
        canvas.rotate(rotation, cx, cy)
        fanBladePath.reset()
        for (i in 0 until 4) {
            val angle = Math.toRadians((i * 90f - 20f).toDouble())
            val tipX = cx + cos(angle).toFloat() * 6.8f
            val tipY = cy + sin(angle).toFloat() * 6.8f
            val sideAngle = angle + Math.toRadians(62.0)
            val sideX = cx + cos(sideAngle).toFloat() * 3.2f
            val sideY = cy + sin(sideAngle).toFloat() * 3.2f
            fanBladePath.moveTo(cx, cy)
            fanBladePath.quadTo(sideX, sideY, tipX, tipY)
        }
        glowPath(canvas, fanBladePath, color, 1.2f, 3f)
        canvas.restore()
    }

    private fun drawGaugeEndpoint(canvas: Canvas, cx: Float, cy: Float, radius: Float, angleDegrees: Float, color: Int) {
        val angle = Math.toRadians(angleDegrees.toDouble())
        val x = cx + cos(angle).toFloat() * radius
        val y = cy + sin(angle).toFloat() * radius
        fillCircle(canvas, color, x, y, 2.2f, 5f)
        fillCircle(canvas, Color.WHITE, x, y, 0.75f, 0f)
    }

    private fun drawChipIcon(canvas: Canvas, cx: Float, cy: Float, color: Int, cpu: Boolean) {
        stroke(color, 1.25f)
        if (cpu) {
            val half = 4.5f
            canvas.drawRoundRect(RectF(cx - half, cy - half, cx + half, cy + half), 1f, 1f, paint)
            canvas.drawRect(cx - 2.4f, cy - 2.4f, cx + 2.4f, cy + 2.4f, paint)
            for (offset in floatArrayOf(-3f, 0f, 3f)) {
                line(canvas, color, 1f, cx - half - 2.5f, cy + offset, cx - half, cy + offset)
                line(canvas, color, 1f, cx + half, cy + offset, cx + half + 2.5f, cy + offset)
                line(canvas, color, 1f, cx + offset, cy - half - 2.5f, cx + offset, cy - half)
                line(canvas, color, 1f, cx + offset, cy + half, cx + offset, cy + half + 2.5f)
            }
        } else {
            canvas.drawRoundRect(RectF(cx - 6.5f, cy - 3.8f, cx + 6.5f, cy + 3.8f), 0.8f, 0.8f, paint)
            for (offset in floatArrayOf(-4f, -2f, 0f, 2f, 4f)) {
                line(canvas, color, 0.9f, cx + offset, cy - 2.4f, cx + offset, cy + 2.4f)
            }
            for (offset in floatArrayOf(-4f, 0f, 4f)) {
                line(canvas, color, 0.9f, cx + offset, cy - 3.8f, cx + offset, cy - 6f)
                line(canvas, color, 0.9f, cx + offset, cy + 3.8f, cx + offset, cy + 6f)
            }
        }
    }

    private fun drawWave(
        canvas: Canvas,
        path: Path,
        history: FloatArray,
        left: Float,
        top: Float,
        width: Float,
        color: Int,
        amount: Long
    ) {
        path.reset()
        val baseline = top + 24f
        val isIdle = amount < IDLE_BYTES_PER_SECOND
        val step = width / history.lastIndex
        path.moveTo(left, baseline)
        // Catmull-Rom style cubic segments built inline, no intermediate point list.
        for (i in 0 until history.lastIndex) {
            val x0 = left + step * (i - 1).coerceAtLeast(0)
            val y0 = baseline - (if (isIdle) 0f else history[(i - 1).coerceAtLeast(0)]) * 18f
            val x1 = left + step * i
            val y1 = baseline - (if (isIdle) 0f else history[i]) * 18f
            val x2 = left + step * (i + 1)
            val y2 = baseline - (if (isIdle) 0f else history[i + 1]) * 18f
            val x3 = left + step * (i + 2).coerceAtMost(history.lastIndex)
            val y3 = baseline - (if (isIdle) 0f else history[(i + 2).coerceAtMost(history.lastIndex)]) * 18f
            path.cubicTo(
                x1 + (x2 - x0) / 6f,
                y1 + (y2 - y0) / 6f,
                x2 - (x3 - x1) / 6f,
                y2 - (y3 - y1) / 6f,
                x2,
                y2
            )
        }

        val fillBottom = baseline + 7f
        waveFillPath.set(path)
        waveFillPath.lineTo(left + width, fillBottom)
        waveFillPath.lineTo(left, fillBottom)
        waveFillPath.close()
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.isAntiAlias = true
        paint.shader = if (color == CYAN) downloadFillShader else uploadFillShader
        canvas.drawPath(waveFillPath, paint)
        paint.shader = null
        glowPath(canvas, path, color, 1.5f, 6f)
    }

    private fun appendNetworkSample(history: FloatArray, bytesPerSecond: Long) {
        val displayedAsZero = bytesPerSecond < IDLE_BYTES_PER_SECOND
        if (displayedAsZero) {
            history.fill(0f)
            return
        }
        for (i in 0 until history.lastIndex) history[i] = history[i + 1]
        val megabytesPerSecond = bytesPerSecond.coerceAtLeast(0L) / 1_000_000f
        // A square-root scale keeps small LAN traffic visible without making high-speed traffic too tall.
        history[history.lastIndex] = sqrt(megabytesPerSecond.coerceIn(0f, 1f)).coerceIn(0.08f, 1f)
    }

    private fun drawSpeed(canvas: Canvas, centerX: Float, baseline: Float, arrow: String, value: String, bytesPerSecond: Long, color: Int) {
        val main = "$arrow $value"
        textPaint.reset()
        textPaint.isAntiAlias = true
        textPaint.typeface = sansTypeface
        textPaint.textSize = 16f
        textPaint.color = color
        textPaint.textAlign = Paint.Align.LEFT
        val mainWidth = textPaint.measureText(main)
        val unit = if (value == "--") "MB/s"
        else if (bytesPerSecond < 1_000_000L) "KB/s" else "MB/s"
        textPaint.textSize = 7.5f
        val unitWidth = textPaint.measureText(unit)
        val gap = 4f
        val start = centerX - (mainWidth + gap + unitWidth) / 2f
        textPaint.textSize = 16f
        textPaint.setShadowLayer(5f, 0f, 0f, color)
        canvas.drawText(main, start, baseline, textPaint)
        textPaint.clearShadowLayer()
        textPaint.textSize = 7.5f
        textPaint.color = Color.rgb(166, 178, 190)
        canvas.drawText(unit, start + mainWidth + gap, baseline, textPaint)
    }

    private fun text(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align) {
        textPaint.reset()
        textPaint.isAntiAlias = true
        textPaint.typeface = sansTypeface
        textPaint.textSize = size
        textPaint.color = color
        textPaint.textAlign = align
        canvas.drawText(value, x, y, textPaint)
    }

    private fun glowingText(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align) {
        textPaint.reset()
        textPaint.isAntiAlias = true
        textPaint.typeface = sansTypeface
        textPaint.textSize = size
        textPaint.color = color
        textPaint.textAlign = align
        textPaint.setShadowLayer(5f, 0f, 0f, color)
        canvas.drawText(value, x, y, textPaint)
        textPaint.clearShadowLayer()
    }

    private fun stroke(color: Int, width: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = color
        paint.isAntiAlias = true
        paint.shader = null
    }

    private fun line(canvas: Canvas, color: Int, width: Float, x1: Float, y1: Float, x2: Float, y2: Float) {
        stroke(color, width)
        canvas.drawLine(x1, y1, x2, y2, paint)
    }

    private fun line(path: Path, color: Int, width: Float, canvas: Canvas) {
        stroke(color, width)
        canvas.drawPath(path, paint)
    }

    private fun glowArc(canvas: Canvas, bounds: RectF, start: Float, sweep: Float, color: Int, width: Float) {
        stroke(color, width + 3f)
        paint.color = alphaOf(color, 0.14f)
        canvas.drawArc(bounds, start, sweep, false, paint)
        stroke(color, width + 1.4f)
        paint.color = alphaOf(color, 0.32f)
        canvas.drawArc(bounds, start, sweep, false, paint)
        stroke(color, width)
        canvas.drawArc(bounds, start, sweep, false, paint)
    }

    private fun glowPath(canvas: Canvas, path: Path, color: Int, width: Float, glow: Float) {
        // Two faint, slightly wider passes read as a halo without a CPU blur.
        stroke(color, width + glow * 0.5f)
        paint.color = alphaOf(color, 0.14f)
        canvas.drawPath(path, paint)
        stroke(color, width + glow * 0.22f)
        paint.color = alphaOf(color, 0.32f)
        canvas.drawPath(path, paint)
        stroke(color, width)
        canvas.drawPath(path, paint)
    }

    private fun fillCircle(canvas: Canvas, color: Int, x: Float, y: Float, radius: Float, glow: Float) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.isAntiAlias = true
        paint.shader = null
        if (glow > 0f) {
            paint.color = alphaOf(color, 0.18f)
            canvas.drawCircle(x, y, radius + glow, paint)
            paint.color = alphaOf(color, 0.42f)
            canvas.drawCircle(x, y, radius + glow * 0.45f, paint)
            paint.color = color
        }
        canvas.drawCircle(x, y, radius, paint)
    }

    private fun alphaOf(color: Int, factor: Float): Int =
        Color.argb(
            (Color.alpha(color) * factor).toInt().coerceIn(0, 255),
            Color.red(color), Color.green(color), Color.blue(color)
        )

    private fun percent(value: Float): String = value.coerceIn(0f, 100f).toInt().toString()
    private fun approach(current: Float, target: Float, factor: Float): Float {
        val next = current + (target - current) * factor
        return if (kotlin.math.abs(target - next) < 0.05f) target else next
    }
    private fun speed(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        return if (safeBytes < 1_000_000L) {
            val kilobytesPerSecond = safeBytes / 1_000f
            if (kilobytesPerSecond < 1f) "0" else String.format(Locale.US, "%.0f", kilobytesPerSecond)
        } else {
            String.format(Locale.US, "%.1f", safeBytes / 1_000_000f)
        }
    }
    private fun formatBytes(bytes: Long): String = if (bytes >= 1_000_000_000L) {
        String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000f)
    } else {
        String.format(Locale.US, "%.0f MB", bytes / 1_000_000f)
    }

    private companion object {
        const val WAVE_SAMPLES = 13
        const val IDLE_BYTES_PER_SECOND = 1_000L
        const val FRAME_INTERVAL_MS = 50L
        const val IDLE_INTERVAL_MS = 250L
        const val TICK_COUNT = 34
        const val GAUGE_START = 140f
        const val GAUGE_SWEEP = 260f

        val CYAN = Color.rgb(56, 207, 255)
        val RED = Color.rgb(255, 92, 100)
        val GREEN = Color.rgb(101, 240, 112)
        val ORANGE = Color.rgb(255, 170, 57)
        val ORANGE_GLOW = Color.rgb(255, 137, 68)
        val ORANGE_ICON = Color.rgb(255, 170, 57)
    }
}
