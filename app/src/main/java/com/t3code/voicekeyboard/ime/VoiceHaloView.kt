package com.t3code.voicekeyboard.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.sin

/**
 * Smooth concentric voice-reactive halo rings rendered behind the centered circular mic button,
 * matching native Google Voice Typing's calm audio feedback.
 */
class VoiceHaloView(context: Context) : View(context) {
    private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var targetLevel = 0f
    private var currentLevel = 0f
    private var activeRecording = false
    private var processing = false
    private var phase = 0f

    var haloBaseColor: Int = 0xFF8AB4F8.toInt()
        set(value) {
            field = value
            applyColorAlphas()
            invalidate()
        }

    private val animator = object : Runnable {
        override fun run() {
            if (activeRecording) {
                // Smoothly ease towards live voice amplitude
                currentLevel += (targetLevel - currentLevel) * 0.28f
                invalidate()
                postDelayed(this, 16L)
            } else if (processing) {
                phase += 0.12f
                currentLevel = 0.25f + 0.25f * ((sin(phase.toDouble()).toFloat() + 1f) * 0.5f)
                invalidate()
                postDelayed(this, 24L)
            } else if (currentLevel > 0.01f) {
                currentLevel *= 0.78f
                if (currentLevel <= 0.01f) currentLevel = 0f
                invalidate()
                postDelayed(this, 16L)
            }
        }
    }

    init {
        applyColorAlphas()
    }

    private fun applyColorAlphas() {
        val rgb = haloBaseColor and 0x00FFFFFF
        innerPaint.color = (0x36 shl 24) or rgb
        outerPaint.color = (0x18 shl 24) or rgb
    }

    fun setIdle() {
        activeRecording = false
        processing = false
        targetLevel = 0f
        removeCallbacks(animator)
        if (currentLevel > 0f) post(animator) else invalidate()
    }

    fun setProcessing() {
        activeRecording = false
        if (!processing) {
            processing = true
            removeCallbacks(animator)
            post(animator)
        }
    }

    fun pushMeteringDb(db: Double) {
        val wasActive = activeRecording
        activeRecording = true
        processing = false
        // Map typical voice dBFS [-54, -4] into [0.18, 1.0]
        targetLevel = ((db + 54.0) / 50.0).coerceIn(0.18, 1.0).toFloat()
        if (!wasActive) {
            removeCallbacks(animator)
            post(animator)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(animator)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (currentLevel <= 0.005f) return

        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = (minOf(width, height) / 2f).coerceAtLeast(1f)
        // Base radius matches the ~68dp mic FAB inside a ~116dp halo canvas
        val baseRadius = maxRadius * 0.56f
        val maxGrow = maxRadius - baseRadius

        val innerRadius = baseRadius + maxGrow * (0.30f + 0.42f * currentLevel)
        val outerRadius = baseRadius + maxGrow * (0.52f + 0.48f * currentLevel)

        canvas.drawCircle(cx, cy, outerRadius, outerPaint)
        canvas.drawCircle(cx, cy, innerRadius, innerPaint)
    }
}
