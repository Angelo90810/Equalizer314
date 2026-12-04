package com.bearinmind.equalizer314.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.log10
import kotlin.math.max

private fun toDb(v: Float) = if (v <= 1e-5f) -80f else 20f * log10(v)

/**
 * Epicenter tab, left card: scrolling history (~15 s at 30 fps) of the harmonics the restoration listens to
 * (outline) and the bass it restores (filled), with the Bass Output ceiling dashed.
 */
class EpicenterMeterView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val size = 450
    private val input = FloatArray(size) { -80f }
    private val restored = FloatArray(size) { -80f }
    private var write = 0

    /** Bass Output ceiling, linear (0.25..1). */
    var ceiling = 0.5f
        set(v) { field = v; invalidate() }

    private val dbMax = 0f
    private val dbMin = -48f

    private val density = resources.displayMetrics.density
    private val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFFBB86FC.toInt())
    private val onVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF888888.toInt())
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0xFF444444.toInt())

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = outline; strokeWidth = density }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = onVariant; textSize = 9 * density }
    private val inputPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onVariant; style = Paint.Style.STROKE; strokeWidth = 1.2f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary; alpha = 90; style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primary; style = Paint.Style.STROKE; strokeWidth = 1.5f * density
    }
    private val ceilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primary; style = Paint.Style.STROKE; strokeWidth = density
        pathEffect = DashPathEffect(floatArrayOf(6 * density, 4 * density), 0f)
    }
    private val path = Path()
    private val fill = Path()

    fun push(inputPeak: Float, restoredPeak: Float) {
        input[write] = toDb(inputPeak)
        restored[write] = toDb(restoredPeak)
        write = (write + 1) % size
        invalidate()
    }

    private fun y(db: Float, h: Float): Float = ((dbMax - db.coerceIn(dbMin, dbMax)) / (dbMax - dbMin)) * h

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        for (db in intArrayOf(-12, -24, -36)) {
            val yy = y(db.toFloat(), h)
            canvas.drawLine(0f, yy, w, yy, gridPaint)
            canvas.drawText("$db dB", 4 * density, yy - 2 * density, labelPaint)
        }
        val step = w / (size - 1)
        // Restored bass, filled.
        fill.reset(); path.reset()
        fill.moveTo(0f, h)
        for (i in 0 until size) {
            val v = restored[(write + i) % size]
            val x = i * step; val yy = y(v, h)
            fill.lineTo(x, yy)
            if (i == 0) path.moveTo(x, yy) else path.lineTo(x, yy)
        }
        fill.lineTo(w, h); fill.close()
        canvas.drawPath(fill, fillPaint)
        canvas.drawPath(path, strokePaint)
        // Harmonics heard, outline.
        path.reset()
        for (i in 0 until size) {
            val x = i * step; val yy = y(input[(write + i) % size], h)
            if (i == 0) path.moveTo(x, yy) else path.lineTo(x, yy)
        }
        canvas.drawPath(path, inputPaint)
        val cy = y(toDb(ceiling), h)
        canvas.drawLine(0f, cy, w, cy, ceilPaint)
    }
}

/** Epicenter tab, right card: the restored bass now (bar with peak hold) against the Bass Output ceiling. */
class EpicenterLevelView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var ceiling = 0.5f
        set(v) { field = v; invalidate() }

    private var levelDb = -80f
    private var holdDb = -80f
    private var holdFrames = 0
    private val dbMin = -48f

    private val density = resources.displayMetrics.density
    private val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFFBB86FC.toInt())
    private val onVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF888888.toInt())
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0xFF444444.toInt())

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = outline }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary }
    private val holdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary; strokeWidth = 2 * density }
    private val ceilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onVariant; strokeWidth = density
        pathEffect = DashPathEffect(floatArrayOf(4 * density, 3 * density), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onVariant; textSize = 11 * density; textAlign = Paint.Align.CENTER
    }

    fun push(restoredPeak: Float) {
        val db = toDb(restoredPeak)
        // Fast up, ~20 dB/s down at 30 fps.
        levelDb = if (db > levelDb) db else max(db, levelDb - 0.7f)
        if (db >= holdDb) { holdDb = db; holdFrames = 45 } else if (--holdFrames <= 0) holdDb = max(db, holdDb - 0.7f)
        invalidate()
    }

    private fun frac(db: Float) = ((db.coerceIn(dbMin, 0f) - dbMin) / -dbMin)

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val textH = 20 * density
        val top = 8 * density; val bottom = h - textH
        val barW = w * 0.35f
        val left = (w - barW) / 2
        val r = 4 * density
        canvas.drawRoundRect(left, top, left + barW, bottom, r, r, trackPaint)
        val span = bottom - top
        val lvlTop = bottom - span * frac(levelDb)
        if (levelDb > dbMin) canvas.drawRoundRect(left, lvlTop, left + barW, bottom, r, r, barPaint)
        if (holdDb > dbMin) {
            val hy = bottom - span * frac(holdDb)
            canvas.drawLine(left, hy, left + barW, hy, holdPaint)
        }
        val cy = bottom - span * frac(toDb(ceiling))
        canvas.drawLine(left - 6 * density, cy, left + barW + 6 * density, cy, ceilPaint)
        val label = if (levelDb <= dbMin) "-∞ dB" else "%.0f dB".format(levelDb)
        canvas.drawText(label, w / 2, h - 6 * density, textPaint)
    }
}
