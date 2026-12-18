package com.t3code.voicekeyboard.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.sin

/**
 * Lightweight 60fps-friendly custom waveform bar visualizer for the voice keyboard IME.
 */
class WaveformView(context: Context) : View(context) {
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val barCount = 24
    private val levels = FloatArray(barCount) { 0.08f }

    private var activeRecording = false
    private var processing = false
    private var phase = 0f

    var idleColor: Int = 0xFF475569.toInt()
    var activeColor: Int = 0xFFEF4444.toInt()
    var processingColor: Int = 0xFF38BDF8.toInt()

    private val pulseRunnable = object : Runnable {
        override fun run() {
            if (processing) {
                phase += 0.25f
                for (i in 0 until barCount) {
                    val wave = (sin((phase + i * 0.45f).toDouble()).toFloat() + 1f) * 0.5f
                    levels[i] = 0.14f + wave * 0.55f
                }
                invalidate()
                postDelayed(this, 33L)
            }
        }
    }

    fun setIdle() {
        activeRecording = false
        processing = false
        removeCallbacks(pulseRunnable)
        for (i in 0 until barCount) {
            levels[i] = 0.08f
        }
        invalidate()
    }

    fun setProcessing() {
        activeRecording = false
        if (!processing) {
            processing = true
            removeCallbacks(pulseRunnable)
            post(pulseRunnable)
        }
    }

    fun pushMeteringDb(db: Double) {
        activeRecording = true
        if (processing) {
            processing = false
            removeCallbacks(pulseRunnable)
        }
        // Map typical voice dBFS [-55, -2] to [0.10, 1.0]
        val normalized = ((db + 55.0) / 53.0).coerceIn(0.08, 1.0).toFloat()
        // Shift bars outward from center for a symmetric voice visualizer look
        val half = barCount / 2
        for (i in 0 until half - 1) {
            levels[i] = levels[i + 1]
        }
        for (i in barCount - 1 downTo half + 1) {
            levels[i] = levels[i - 1]
        }
        levels[half - 1] = normalized
        levels[half] = normalized
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(pulseRunnable)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        barPaint.color = when {
            activeRecording -> activeColor
            processing -> processingColor
            else -> idleColor
        }

        val totalSlots = barCount
        val slotWidth = w / totalSlots
        val barWidth = (slotWidth * 0.52f).coerceAtLeast(3f)
        val radius = barWidth / 2f
        val centerY = h / 2f
        val maxBarHeight = (h * 0.88f).coerceAtLeast(8f)

        for (i in 0 until barCount) {
            val barH = (levels[i] * maxBarHeight).coerceAtLeast(barWidth)
            val left = i * slotWidth + (slotWidth - barWidth) / 2f
            val top = centerY - barH / 2f
            barRect.set(left, top, left + barWidth, top + barH)
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
        }
    }
}
