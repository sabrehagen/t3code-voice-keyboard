package com.t3code.voicekeyboard.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import kotlin.math.sin

/**
 * Voice-reactive concentric halo & pulsing rings rendered behind the centered circular mic button.
 *
 * Tracks a live ambient noise floor from incoming RMS dBFS so quiet silence stays calm while
 * spoken audio visibly swells the concentric rings, brightens the ring strokes, and emits
 * expanding pulse waves to confirm voice input is being heard.
 */
class VoiceHaloView(context: Context) : View(context) {
    private val outerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val innerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rippleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private data class PulseWave(
        var progress: Float = 0f,
        val strength: Float = 1f,
    )

    private val pulseWaves = mutableListOf<PulseWave>()
    private var lastWaveSpawnMs = 0L

    private var targetLevel = 0f
    private var currentLevel = 0f
    private var noiseFloorDb = -48.0
    private var hasAudioSample = false
    private var activeRecording = false
    private var processing = false
    private var phase = 0f

    private val dpScale = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        1f,
        resources.displayMetrics,
    )

    var haloBaseColor: Int = 0xFF8AB4F8.toInt()
        set(value) {
            field = value
            invalidate()
        }

    private val animator = object : Runnable {
        override fun run() {
            if (activeRecording) {
                // Fast attack so voice hits immediately; smooth decay so pulses feel fluid
                val factor = if (targetLevel > currentLevel) 0.42f else 0.16f
                currentLevel += (targetLevel - currentLevel) * factor
                phase += 0.08f
                advancePulseWaves()
                invalidate()
                postDelayed(this, 16L)
            } else if (processing) {
                phase += 0.14f
                currentLevel = 0.20f + 0.30f * ((sin(phase.toDouble()).toFloat() + 1f) * 0.5f)
                advancePulseWaves()
                invalidate()
                postDelayed(this, 20L)
            } else if (currentLevel > 0.01f || pulseWaves.isNotEmpty()) {
                currentLevel *= 0.76f
                if (currentLevel <= 0.01f) currentLevel = 0f
                advancePulseWaves()
                invalidate()
                postDelayed(this, 16L)
            }
        }
    }

    private fun advancePulseWaves() {
        val it = pulseWaves.iterator()
        while (it.hasNext()) {
            val wave = it.next()
            wave.progress += 0.036f
            if (wave.progress >= 1f) {
                it.remove()
            }
        }
    }

    fun setIdle() {
        activeRecording = false
        processing = false
        hasAudioSample = false
        noiseFloorDb = -48.0
        targetLevel = 0f
        removeCallbacks(animator)
        if (currentLevel > 0f || pulseWaves.isNotEmpty()) post(animator) else invalidate()
    }

    fun setProcessing() {
        activeRecording = false
        hasAudioSample = false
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

        if (db > -150.0) {
            if (!hasAudioSample) {
                hasAudioSample = true
                noiseFloorDb = db.coerceIn(-58.0, -34.0)
            } else if (db < noiseFloorDb) {
                // Track downward quickly to capture true room silence
                noiseFloorDb = noiseFloorDb * 0.85 + db * 0.15
            } else if (db < noiseFloorDb + 4.0) {
                // Drift slowly upward only for steady background noise
                noiseFloorDb = (noiseFloorDb * 0.985 + db * 0.015).coerceAtMost(-30.0)
            }

            // Speech typically sits 6..28 dB above the ambient noise floor
            val aboveFloor = (db - noiseFloorDb).coerceAtLeast(0.0)
            val voiceEnergy = ((aboveFloor - 2.5) / 22.0).coerceIn(0.0, 1.0).toFloat()
            val absoluteEnergy = ((db + 42.0) / 30.0).coerceIn(0.0, 1.0).toFloat()
            val level = maxOf(voiceEnergy, absoluteEnergy * 0.85f).coerceIn(0.04f, 1.0f)
            targetLevel = level

            val now = SystemClock.uptimeMillis()
            if (level >= 0.24f && now - lastWaveSpawnMs >= 220L && pulseWaves.size < 3) {
                lastWaveSpawnMs = now
                pulseWaves.add(PulseWave(progress = 0f, strength = level))
            }
        } else {
            targetLevel = 0.04f
        }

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
        if (!activeRecording && !processing && currentLevel <= 0.005f && pulseWaves.isEmpty()) return

        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = (minOf(width, height) / 2f).coerceAtLeast(1f)
        // Base radius aligns right at the edge of the 66dp mic FAB inside the 124dp halo canvas
        val baseRadius = (33f * dpScale).coerceAtMost(maxRadius * 0.62f)
        val maxGrow = (maxRadius - baseRadius - 2f * dpScale).coerceAtLeast(4f)
        val rgb = haloBaseColor and 0x00FFFFFF

        val subtleBreath = if (activeRecording) {
            0.03f * ((sin(phase.toDouble()).toFloat() + 1f) * 0.5f)
        } else {
            0f
        }
        val effective = (currentLevel + subtleBreath).coerceIn(0f, 1f)

        // 1. Soft reactive concentric glow fills
        val outerRadius = baseRadius + maxGrow * (0.20f + 0.72f * effective)
        val innerRadius = baseRadius + maxGrow * (0.10f + 0.48f * effective)

        val outerFillAlpha = (20 + (42 * effective).toInt()).coerceIn(16, 72)
        val innerFillAlpha = (36 + (68 * effective).toInt()).coerceIn(28, 115)
        outerFillPaint.color = (outerFillAlpha shl 24) or rgb
        innerFillPaint.color = (innerFillAlpha shl 24) or rgb

        canvas.drawCircle(cx, cy, outerRadius, outerFillPaint)
        canvas.drawCircle(cx, cy, innerRadius, innerFillPaint)

        // 2. Crisp concentric pulsing rings that brighten and thicken as voice is heard
        val innerStrokeAlpha = (95 + (145 * effective).toInt()).coerceIn(85, 240)
        val outerStrokeAlpha = (50 + (120 * effective).toInt()).coerceIn(40, 175)
        innerRingPaint.color = (innerStrokeAlpha shl 24) or rgb
        innerRingPaint.strokeWidth = (1.5f + 1.5f * effective) * dpScale
        outerRingPaint.color = (outerStrokeAlpha shl 24) or rgb
        outerRingPaint.strokeWidth = (1.1f + 1.0f * effective) * dpScale

        canvas.drawCircle(cx, cy, innerRadius, innerRingPaint)
        canvas.drawCircle(cx, cy, outerRadius, outerRingPaint)

        // 3. Expanding ripple waves spawned on vocal input
        for (wave in pulseWaves) {
            val eased = 1f - (1f - wave.progress) * (1f - wave.progress)
            val waveRadius = baseRadius + maxGrow * (0.18f + 0.86f * eased)
            val alpha = ((1f - wave.progress) * (150f + 85f * wave.strength)).toInt().coerceIn(0, 235)
            rippleRingPaint.color = (alpha shl 24) or rgb
            rippleRingPaint.strokeWidth = (2.2f * (1f - 0.45f * wave.progress)) * dpScale
            canvas.drawCircle(cx, cy, waveRadius, rippleRingPaint)
        }
    }
}
