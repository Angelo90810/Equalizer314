package com.bearinmind.equalizer314.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.abs

/**
 * Epicenter tab: animated virtual subwoofer in the BASS FREQ. style — the cone's excursion follows the generated
 * sub sample by sample, so it visibly pumps at the generated frequency (20 Hz = slow and wide, 90 Hz = fast).
 * Reads SubSynthService.subWave (the synth's own output) and subHzNow.
 */
class EpicenterSubView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFFE0A030.toInt())
    private val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, 0xFFEEEEEE.toInt())

    private val basketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF161616.toInt() }
    private val basketRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF242424.toInt(); style = Paint.Style.STROKE; strokeWidth = 6f
    }
    private val surroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD8C9A3.toInt() }
    private val surroundInner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0E0E0E.toInt() }
    private val conePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val magnetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101010.toInt() }
    private val magnetRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2A2A2A.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val hzPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primary; textSize = 22f; textAlign = Paint.Align.RIGHT; isFakeBoldText = true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = com.bearinmind.equalizer314.audio.SubSynthService

        val cx = w / 2f
        val cy = h * 0.44f
        val r = minOf(w, h) * 0.36f

        // Excursion: the generated sub's newest sample, scaled — the cone visibly pumps at the generated frequency.
        var excursion = 0f
        if (s.subWaveWritten > 0) {
            val n = s.subWave.size
            excursion = s.subWave[((s.subWaveWritten - 1) % n).toInt()].coerceIn(-1f, 1f)
        }
        val dy = excursion * r * 0.45f

        // Magnet "boot" below (static).
        val bootW = r * 0.9f; val bootH = h * 0.16f
        canvas.drawRoundRect(RectF(cx - bootW / 2, cy + r * 0.86f, cx + bootW / 2, cy + r * 0.86f + bootH), 8f, 8f, magnetPaint)
        canvas.drawRoundRect(RectF(cx - bootW / 2, cy + r * 0.86f, cx + bootW / 2, cy + r * 0.86f + bootH), 8f, 8f, magnetRing)

        // Basket.
        canvas.drawCircle(cx, cy, r, basketPaint)
        canvas.drawCircle(cx, cy, r - 3f, basketRing)

        // Surround ring (the foam edge), static — the cone moves under it.
        canvas.drawCircle(cx, cy, r * 0.86f, surroundPaint)
        canvas.drawCircle(cx, cy, r * 0.74f, surroundInner)

        // Cone (moves with the excursion).
        conePaint.shader = RadialGradient(cx, cy + dy, r * 0.74f,
            intArrayOf(0xFF3A3A3A.toInt(), 0xFF141414.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy + dy, r * 0.74f, conePaint)

        // Dust cap.
        capPaint.shader = RadialGradient(cx - r * 0.1f, cy + dy - r * 0.1f, r * 0.34f,
            intArrayOf(0xFF4A4A4A.toInt(), 0xFF101010.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy + dy, r * 0.34f, capPaint)
        canvas.drawCircle(cx, cy + dy, r * 0.34f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF050505.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f
        })

        // Current generated frequency, big, top-right (like BASS FREQ's display).
        val hz = com.bearinmind.equalizer314.dsp.Epicenter.liveSubHz
        if (hz > 0f) {
            hzPaint.textSize = h * 0.16f
            canvas.drawText("${hz.toInt()} Hz", w - 8f, h * 0.14f, hzPaint)
        }
        // Excursion meter hint: a thin bar under the sub, filled by the sub's level.
        val level = abs(excursion)
        canvas.drawRoundRect(RectF(cx - r, h - 10f, cx + r, h - 4f), 3f, 3f, Paint().apply { color = 0xFF242424.toInt() })
        canvas.drawRoundRect(RectF(cx - r, h - 10f, cx - r + 2f * r * level, h - 4f), 3f, 3f,
            Paint().apply { color = primary })
    }
}
