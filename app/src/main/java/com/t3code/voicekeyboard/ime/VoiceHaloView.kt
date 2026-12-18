package com.t3code.voicekeyboard.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.View
import kotlin.math.sin

/**
 * Single clean voice-reactive ring around the mic button edge: expands smoothly outward when
 * voice input is heard and contracts back in when silent — no ripple trails or extra motion.
 */
class VoiceHaloView(context: Context) : View(context) {
    private val haloFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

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
            applyColors()
            invalidate()
        }

    private val animator = object : Runnable {
        override fun run() {
            if (activeRecording) {
                val factor = if (targetLevel > currentLevel) 0.35f else 0.18f
                currentLevel += (targetLevel - currentLevel) * factor
                invalidate()
                postDelayed(this, 16L)
            } else if (processing) {
                phase += 0.10f
                currentLevel = 0.15f + 0.18f * ((sin(phase.toDouble()).toFloat() + 1f) * 0.5f)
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
        applyColors()
    }

    private fun applyColors() {
        val rgb = haloBaseColor and 0x00FFFFFF
        haloFillPaint.color = (0x38 shl 24) or rgb
        haloEdgePaint.color = (0x88 shl 24) or rgb
        haloEdgePaint.strokeWidth = 1.5f * dpScale
    }

    fun setIdle() {
        activeRecording = false
        processing = false
        hasAudioSample = false
        noiseFloorDb = -48.0
        targetLevel = 0f
        removeCallbacks(animator)
        if (currentLevel > 0f) post(animator) else invalidate()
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
                noiseFloorDb = noiseFloorDb * 0.85 + db * 0.15
            } else if (db < noiseFloorDb + 4.0) {
                noiseFloorDb = (noiseFloorDb * 0.985 + db * 0.015).coerceAtMost(-30.0)
            }

            val aboveFloor = (db - noiseFloorDb).coerceAtLeast(0.0)
            val voiceEnergy = ((aboveFloor - 2.5) / 22.0).coerceIn(0.0, 1.0).toFloat()
            val absoluteEnergy = ((db + 42.0) / 30.0).coerceIn(0.0, 1.0).toFloat()
            targetLevel = maxOf(voiceEnergy, absoluteEnergy * 0.8f).coerceIn(0f, 1f)
        } else {
            targetLevel = 0f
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
        if (!activeRecording && !processing && currentLevel <= 0.005f) return

        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = (minOf(width, height) / 2f).coerceAtLeast(1f)
        // Mic FAB is 66dp (33dp radius); single ring rests ~3dp past edge and grows up to ~16dp on voice
        val restingRadius = (36f * dpScale).coerceAtMost(maxRadius * 0.72f)
        val maxExpand = minOf(15f * dpScale, (maxRadius - restingRadius - 2f * dpScale).coerceAtLeast(2f))
        val radius = restingRadius + maxExpand * currentLevel

        canvas.drawCircle(cx, cy, radius, haloFillPaint)
        canvas.drawCircle(cx, cy, radius, haloEdgePaint)
    }
}
