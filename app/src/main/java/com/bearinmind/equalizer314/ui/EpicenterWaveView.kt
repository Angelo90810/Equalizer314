package com.bearinmind.equalizer314.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors

/**
 * Epicenter tab: live oscilloscope of the generated sub-bass (bright, scrolling) with the music's own waveform
 * above it (dim, the Visualizer's latest capture) — the before/after of the generation, in real time.
 * Reads SubSynthService.subWave and BassAnalyzer.musicWave directly.
 */
class EpicenterWaveView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFFE0A030.toInt())
    private val onVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF888888.toInt())
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0xFF444444.toInt())

    private val musicPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onVariant; style = Paint.Style.STROKE; strokeWidth = 1.2f * density; alpha = 170
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primary; style = Paint.Style.STROKE; strokeWidth = 1.8f * density
    }
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = outline; strokeWidth = density; alpha = 120 }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = onVariant; textSize = 9 * density }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val m = com.bearinmind.equalizer314.audio.BassAnalyzer
        val s = com.bearinmind.equalizer314.audio.SubSynthService

        // Music (dim): the latest capture, as a sweep across the top half.
        if (m.musicWaveWritten > 0) {
            canvas.drawLine(0f, h / 4f, w, h / 4f, midPaint)
            trace(canvas, m.musicWave, m.musicWaveWritten, 1024, 0f, h / 4f, h / 5f, musicPaint)
            canvas.drawText("MÚSICA", 6 * density, 12 * density, labelPaint)
        }

        // Generated sub (bright): scrolls with its own ring, bottom half.
        if (s.subWaveWritten > 0) {
            canvas.drawLine(0f, 3f * h / 4f, w, 3f * h / 4f, midPaint)
            trace(canvas, s.subWave, s.subWaveWritten, 2400, 0f, 3f * h / 4f, h / 5f, subPaint)
            canvas.drawText("SUB GERADO", 6 * density, h / 2f + 14 * density, labelPaint)
        }
    }

    /**
     * Draws the last [count] samples of [ring] (ending at [idx]) across the width. While the ring hasn't wrapped yet
     * only the filled part is drawn — reading behind a fresh ring draws a spike where stale zeros meet real samples.
     */
    private fun trace(canvas: Canvas, ring: FloatArray, written: Long, count: Int, x0: Float, yCenter: Float, half: Float, paint: Paint) {
        val n = ring.size
        // Only the filled part is ever drawn; "written" never wraps, so the trace never shrinks-and-grows again.
        val shown = minOf(count, written.toInt())
        if (shown < 2) return
        val start = ((written - shown) % n).toInt()
        val step = width / (shown - 1).coerceAtLeast(1)
        path.reset()
        for (i in 0 until shown) {
            val v = ring[(start + i) % n].coerceIn(-1f, 1f)
            val x = x0 + i * step
            val y = yCenter - v * half
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }
}
