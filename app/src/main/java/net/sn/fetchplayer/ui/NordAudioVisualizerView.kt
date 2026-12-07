package net.sn.fetchplayer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

class NordAudioVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val numBars = 36
    private val barHeights = FloatArray(numBars) { 0.15f }
    private val targetHeights = FloatArray(numBars) { 0.15f }
    private val peakHeights = FloatArray(numBars) { 0.15f }
    private val peakVelocities = FloatArray(numBars) { 0.0f }
    private var maxObservedMag = 35.0f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val baseLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x4488C0D0.toInt()
    }

    private var isPlaying = false
    private var phase = 0f
    private var lastFftTime = 0L

    private val barRect = RectF()
    private val peakRect = RectF()

    // Retro Vinyl Record Background Layer (modeled after SNfetchPLAYER-Universal)
    private var vinylDiscBitmap: Bitmap? = null
    private var vinylLabelBitmap: Bitmap? = null
    private var vinylRadius = 0f
    private var vinylCenterX = 0f
    private var vinylCenterY = 0f
    private var vinylAngleDeg = 0f
    private var lastFrameTimeMs = 0L
    private val vinylPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var sheenRadius = 0f

    // Nord Palette Colors (Frost & Aurora)
    private val nord10 = 0xFF5E81AC.toInt() // Deep Blue
    private val nord9  = 0xFF81A1C1.toInt() // Ice Blue
    private val nord8  = 0xFF88C0D0.toInt() // Frost Cyan
    private val nord7  = 0xFF8FBCBB.toInt() // Teal
    private val nord14 = 0xFFA3BE8C.toInt() // Green
    private val nord13 = 0xFFEBCB8B.toInt() // Yellow
    private val nord12 = 0xFFD08770.toInt() // Orange
    private val nord11 = 0xFFBF616A.toInt() // Red
    private val nord15 = 0xFFB48EAD.toInt() // Purple

    private val gradientColors = intArrayOf(
        nord10, nord9, nord8, nord7, nord14, nord13, nord12, nord11
    )
    private val gradientPositions = floatArrayOf(
        0.0f, 0.2f, 0.35f, 0.5f, 0.65f, 0.8f, 0.9f, 1.0f
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && w > 0) {
            val shader = LinearGradient(
                0f, h.toFloat(), 0f, 0f,
                gradientColors,
                gradientPositions,
                Shader.TileMode.CLAMP
            )
            barPaint.shader = shader
            rebuildVinylBitmaps(w.toFloat(), h.toFloat())
        }
    }

    private fun rebuildVinylBitmaps(w: Float, h: Float) {
        vinylDiscBitmap?.recycle()
        vinylLabelBitmap?.recycle()
        vinylDiscBitmap = null
        vinylLabelBitmap = null

        // Upper half vinyl protruding from bottom center, ~90% of height
        val r = minOf(w * 0.45f, h * 0.90f)
        if (r < 24f) return

        vinylRadius = r
        vinylCenterX = w / 2f
        vinylCenterY = h

        val fullSize = (r * 2f).toInt().coerceAtLeast(2)
        val halfH = r.toInt().coerceAtLeast(1)
        val cx = r
        val cy = r

        // 1. Pre-render upper half of vinyl disc with 19 concentric grooves
        val discBmp = Bitmap.createBitmap(fullSize, halfH, Bitmap.Config.ARGB_8888)
        val dc = Canvas(discBmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.style = Paint.Style.FILL
        p.color = 0xFF12161C.toInt()
        dc.drawCircle(cx, cy, r, p)

        p.style = Paint.Style.STROKE
        p.strokeWidth = (r * 0.012f).coerceAtLeast(2f)
        p.color = 0xFF1C232E.toInt()
        dc.drawCircle(cx, cy, r - p.strokeWidth * 0.5f, p)

        p.strokeWidth = 1.5f
        p.color = 0x8C88C0D0.toInt()
        dc.drawCircle(cx, cy, r - 2f, p)

        val groovePcts = floatArrayOf(
            0.97f, 0.94f, 0.91f, 0.88f, 0.85f, 0.82f, 0.79f, 0.76f,
            0.73f, 0.70f, 0.67f, 0.64f, 0.61f, 0.58f, 0.55f, 0.52f,
            0.49f, 0.46f, 0.43f
        )
        for (pct in groovePcts) {
            val isTrackGap = (pct == 0.91f || pct == 0.76f || pct == 0.61f)
            p.strokeWidth = if (isTrackGap) 2f else 1f
            p.color = if (isTrackGap) 0xFF2A3444.toInt() else 0xFF1C2430.toInt()
            dc.drawCircle(cx, cy, r * pct, p)
        }
        vinylDiscBitmap = discBmp

        // 2. Pre-render rotating Nord8 center label + spindle pin
        val labelR = r * 0.35f
        val labelSize = (labelR * 2f).toInt().coerceAtLeast(2)
        val labelBmp = Bitmap.createBitmap(labelSize, labelSize, Bitmap.Config.ARGB_8888)
        val lc = Canvas(labelBmp)
        val lcx = labelR
        val lcy = labelR

        p.style = Paint.Style.FILL
        p.color = nord8
        lc.drawCircle(lcx, lcy, labelR, p)

        p.style = Paint.Style.STROKE
        p.strokeWidth = (labelR * 0.03f).coerceAtLeast(2f)
        p.color = 0xFF649BAF.toInt()
        lc.drawCircle(lcx, lcy, labelR - p.strokeWidth * 0.5f, p)

        p.strokeWidth = 1.2f
        p.color = 0xFF3C5564.toInt()
        lc.drawCircle(lcx, lcy, labelR * 0.88f, p)

        p.color = 0xFF465F6E.toInt()
        lc.drawCircle(lcx, lcy, labelR * 0.60f, p)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = (labelR * 0.17f).coerceAtLeast(10f)
        }
        textPaint.color = 0xFF2E3440.toInt()
        lc.drawText("STATION NORTH", lcx, lcy - labelR * 0.32f, textPaint)
        textPaint.color = 0xFF434C5E.toInt()
        lc.drawText("RADIO 33 RPM", lcx, lcy + labelR * 0.42f, textPaint)

        // Metallic spindle pin with chrome highlight
        val pinR = (labelR * 0.11f).coerceAtLeast(5f)
        p.style = Paint.Style.FILL
        p.color = 0xFF10141A.toInt()
        lc.drawCircle(lcx, lcy, pinR, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f
        p.color = 0xFFD8DEE9.toInt()
        lc.drawCircle(lcx, lcy, pinR, p)
        p.style = Paint.Style.FILL
        p.color = 0xFFFFFFFF.toInt()
        lc.drawCircle(lcx - pinR * 0.25f, lcy - pinR * 0.25f, (pinR * 0.23f).coerceAtLeast(1.5f), p)

        vinylLabelBitmap = labelBmp

        // 3. Soft 2-o'clock radial sheen gradient
        sheenRadius = r * 0.34f
        sheenPaint.shader = RadialGradient(
            0f, 0f, sheenRadius,
            intArrayOf(0x20D7EBFF, 0x10D7EBFF, 0x00D7EBFF),
            floatArrayOf(0.0f, 0.55f, 1.0f),
            Shader.TileMode.CLAMP
        )
    }

    interface OnBassPulseListener {
        fun onBassPulse(amplitude: Float)
    }

    private var bassPulseListener: OnBassPulseListener? = null

    fun setOnBassPulseListener(listener: OnBassPulseListener?) {
        this.bassPulseListener = listener
    }

    fun setAudioPlaying(playing: Boolean) {
        if (isPlaying != playing) {
            isPlaying = playing
            invalidate()
        }
    }

    /**
     * Process raw Android FFT byte array using Logarithmic Frequency Binning,
     * Dynamic Automatic Gain Control (AGC), and Balanced Amplitude Normalization.
     */
    fun updateFft(fft: ByteArray) {
        if (!isPlaying || fft.size < 8) return
        lastFftTime = System.currentTimeMillis()

        val n = fft.size
        val sampleRate = 44100 // Standard Audio sampling rate
        val minFreq = 40.0     // Sub-bass 40Hz
        val maxFreq = 14000.0  // High treble 14kHz

        val numBins = n / 2
        val binWidth = sampleRate.toDouble() / n

        var maxFrameMag = 0f

        for (i in 0 until numBars) {
            // Logarithmic frequency bounds for bar i
            val fLow = minFreq * (maxFreq / minFreq).pow(i.toDouble() / numBars)
            val fHigh = minFreq * (maxFreq / minFreq).pow((i + 1).toDouble() / numBars)

            var kStart = (fLow / binWidth).toInt().coerceIn(1, numBins - 1)
            var kEnd = (fHigh / binWidth).toInt().coerceIn(1, numBins - 1)
            if (kEnd < kStart) kEnd = kStart

            var sumMag = 0f
            var count = 0
            for (k in kStart..kEnd) {
                val rIndex = k * 2
                val iIndex = k * 2 + 1
                if (iIndex < fft.size) {
                    val r = fft[rIndex].toFloat()
                    val im = fft[iIndex].toFloat()
                    val mag = hypot(r, im)
                    sumMag += mag
                    count++
                }
            }

            val avgMag = if (count > 0) sumMag / count else 0f
            if (avgMag > maxFrameMag) {
                maxFrameMag = avgMag
            }

            // Gentle frequency weighting to balance bass and high-end presence
            val freqWeight = 0.85f + (i.toFloat() / numBars.toFloat()) * 0.45f

            // Dynamic gain normalization (prevents sticking to 100% max ceiling)
            val normMag = if (maxObservedMag > 0.1f) (avgMag / maxObservedMag) * freqWeight else 0f
            val normalized = (normMag * 0.78f).coerceIn(0.08f, 0.82f)

            targetHeights[i] = normalized
        }

        // Smooth Automatic Gain Control (AGC) tracking
        if (maxFrameMag > maxObservedMag) {
            maxObservedMag += (maxFrameMag - maxObservedMag) * 0.25f
        } else {
            maxObservedMag = Math.max(25f, maxObservedMag * 0.992f)
        }

        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0 || height <= 0) return

        val gap = 6f
        val totalGaps = (numBars - 1) * gap
        val barWidth = (width - totalGaps) / numBars

        val now = System.currentTimeMillis()
        val dtMs = if (lastFrameTimeMs > 0L) (now - lastFrameTimeMs).coerceIn(0L, 100L) else 16L
        lastFrameTimeMs = now

        if (isPlaying) {
            vinylAngleDeg = (vinylAngleDeg + dtMs * 0.045f) % 360f
        }

        // Background Layer: Rotating Retro Vinyl Record (upper half anchored at bottom center)
        val discBmp = vinylDiscBitmap
        val labelBmp = vinylLabelBitmap
        if (discBmp != null && labelBmp != null && vinylRadius > 0f) {
            val discLeft = vinylCenterX - vinylRadius
            val discTop = vinylCenterY - vinylRadius
            canvas.drawBitmap(discBmp, discLeft, discTop, vinylPaint)

            // Gliding 2-o'clock light sheen with gentle +/- 8 deg sway
            val radT = Math.toRadians(vinylAngleDeg.toDouble())
            val wobbleAngle = sin(radT) * 8.0
            val theta = Math.toRadians(325.0 + wobbleAngle)
            val rMid = vinylRadius * 0.675f
            val spotX = vinylCenterX + (cos(theta) * rMid).toFloat()
            val spotY = vinylCenterY + (sin(theta) * rMid).toFloat()
            val wobbleAlpha = (255 * (0.88 + 0.12 * cos(radT * 2.0))).toInt().coerceIn(0, 255)
            sheenPaint.alpha = wobbleAlpha
            canvas.save()
            canvas.translate(spotX, spotY)
            canvas.rotate((-55.0 - wobbleAngle).toFloat())
            canvas.scale(0.65f, 1.05f)
            canvas.drawCircle(0f, 0f, sheenRadius, sheenPaint)
            canvas.restore()

            // Rotating Nord8 center label
            canvas.save()
            canvas.rotate(vinylAngleDeg, vinylCenterX, vinylCenterY)
            canvas.drawBitmap(
                labelBmp,
                vinylCenterX - labelBmp.width / 2f,
                vinylCenterY - labelBmp.height / 2f,
                vinylPaint
            )
            canvas.restore()
        }

        val useSyntheticWave = isPlaying && (now - lastFftTime > 600)

        if (useSyntheticWave) {
            phase += 0.12f
            for (i in 0 until numBars) {
                val bassPulse = sin(phase * 1.1f) * 0.28f
                val midPulse = sin(phase * 0.75f + i * 0.32f) * 0.20f
                val treblePulse = sin(phase * 1.6f + i * 0.55f) * 0.15f
                val freqWeight = (1.0f - (i.toFloat() / numBars.toFloat()) * 0.35f)
                val base = 0.15f + (bassPulse + midPulse + treblePulse) * freqWeight
                targetHeights[i] = base.coerceIn(0.08f, 0.72f)
            }
        }

        // Draw glowing baseline at bottom
        canvas.drawRect(0f, height - 3f, width, height, baseLinePaint)

        val peakCapHeight = (barWidth * 0.8f).coerceIn(4f, 12f)

        for (i in 0 until numBars) {
            if (isPlaying) {
                barHeights[i] += (targetHeights[i] - barHeights[i]) * 0.35f
            } else {
                barHeights[i] += (0.06f - barHeights[i]) * 0.15f
            }

            // Peak cap physics (gravity & bounce)
            if (barHeights[i] > peakHeights[i]) {
                peakHeights[i] = barHeights[i]
                peakVelocities[i] = 0.004f
            } else {
                peakVelocities[i] += 0.007f // Gravity
                peakHeights[i] = (peakHeights[i] - peakVelocities[i]).coerceAtLeast(barHeights[i])
            }

            val minBarHeight = 10f
            val maxBarHeight = height - peakCapHeight - 4f
            val actualBarH = Math.max(minBarHeight, barHeights[i] * maxBarHeight)
            val left = i * (barWidth + gap)
            val bottom = height - 2f
            val top = bottom - actualBarH
            val right = left + barWidth

            // Draw Bar
            barRect.set(left, top, right, bottom)
            val cornerRadius = barWidth / 2f
            canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, barPaint)

            // Draw Floating Peak Cap
            val peakH = Math.max(actualBarH + peakCapHeight + 2f, peakHeights[i] * maxBarHeight + peakCapHeight)
            val peakTop = (bottom - peakH).coerceAtLeast(0f)
            val peakBottom = peakTop + peakCapHeight

            peakRect.set(left, peakTop, right, peakBottom)

            // Color peak cap dynamically based on frequency bar position
            val peakColor = when {
                i < numBars * 0.3 -> nord8  // Bass: Cyan
                i < numBars * 0.6 -> nord14 // Mids: Green
                i < numBars * 0.8 -> nord13 // High-Mids: Yellow
                else -> nord11               // Treble: Aurora Red
            }
            peakPaint.color = peakColor

            canvas.drawRoundRect(peakRect, cornerRadius, cornerRadius, peakPaint)
        }

        if (isPlaying) {
            val bassEnergy = ((barHeights[0] + barHeights[1] + barHeights[2] + barHeights[3]) / 4f).coerceIn(0f, 1f)
            bassPulseListener?.onBassPulse(bassEnergy)
        }

        if (isPlaying || barHeights.any { it > 0.08f }) {
            postInvalidateOnAnimation()
        }
    }
}
