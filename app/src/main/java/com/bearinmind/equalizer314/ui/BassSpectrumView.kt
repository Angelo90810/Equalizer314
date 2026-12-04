package com.bearinmind.equalizer314.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Epicenter tab: live bass spectrum (20-400 Hz, log axis) as a smooth filled curve, with the SWEEP marker. */
class BassSpectrumView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val fMin = 20f
    private val fMax = 400f
    private val dbTop = -6f
    private val dbBottom = -66f

    private var freqs = FloatArray(0)
    private var smoothed = FloatArray(0)

    /** Boosted-frequency marker (Hz); 0 hides it. The drawn marker glides to a new value instead of jumping. */
    var markerHz = 55f
        set(v) { field = v; invalidate() }
    private var shownMarkerHz = 0f

    /** The accepted band (WIDE) drawn as a shaded zone; it moves with SWEEP in AUTO. 0 hides it. */
    var bandCenterHz = 0f
        set(v) { field = v; invalidate() }
    var bandHalfOct = 0.25f
        set(v) { field = v; invalidate() }
    private var shownBandCenter = 0f

    private val density = resources.displayMetrics.density
    private val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFFE0A030.toInt())
    private val onVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF888888.toInt())
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0xFF444444.toInt())

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = outline; strokeWidth = density; alpha = 120 }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onVariant; textSize = 10 * density; textAlign = Paint.Align.CENTER
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primary; style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary; strokeWidth = 1.5f * density; alpha = 200 }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary; alpha = 70 }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primary; textSize = 11 * density; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val curve = Path()
    private val fill = Path()
    private val pill = RectF()

    /** "Without the generated sub": the observed spectrum minus the sub's power around its frequency (and 2×). */
    private var original = FloatArray(0)

    /**
     * Removes the generated sub from the observed spectrum: its window is only 21 ms, so a sine spreads over a
     * Hann main lobe ±~94 Hz — subtracting a narrow spike left two humps behind (the artifact that moved with the
     * generated frequency). Each component is subtracted with the lobe's own shape.
     */
    private fun estimateOriginal(
        db: FloatArray, subHz: Float, fundAmp: Float, h2Amp: Float, h3Amp: Float,
    ) {
        original = db.copyOf()
        if (subHz <= 0f) return
        val lobeHz = 94.0
        fun subtract(freq: Float, amp: Float) {
            if (amp <= 1e-4f) return
            val ampLin = amp.toDouble()
            for (i in freqs.indices) {
                val offset = abs(freqs[i] - freq)
                if (offset >= lobeHz) continue
                val w = cos(PI / 2.0 * (offset / lobeHz)) // Hann main-lobe amplitude shape: 1 at the centre, 0 at the edges
                val obs = Math.pow(10.0, (db[i] / 20f).toDouble())
                val sub = ampLin * w
                val orig = Math.sqrt(max(0.0, obs * obs - sub * sub))
                original[i] = (20.0 * Math.log10(max(orig, 1e-5))).toFloat()
            }
        }
        subtract(subHz, fundAmp)
        subtract(subHz * 2f, h2Amp)
        subtract(subHz * 3f, h3Amp)
    }

    /**
     * New frame: [db] at [f] (same length) — what plays, generated sub included — plus the sub itself
     * ([subHz], [subAmp] linear). Rises fast, falls slowly, like the reference.
     */
    fun push(f: FloatArray, db: FloatArray, subHz: Float = 0f, fundAmp: Float = 0f, h2Amp: Float = 0f, h3Amp: Float = 0f) {
        if (freqs.size != f.size) { freqs = f.copyOf(); smoothed = FloatArray(f.size) { dbBottom } }
        estimateOriginal(db, subHz, fundAmp, h2Amp, h3Amp)
        for (i in db.indices) {
            val v = db[i].coerceIn(dbBottom, dbTop)
            smoothed[i] = if (v > smoothed[i]) smoothed[i] + 0.6f * (v - smoothed[i]) else max(v, smoothed[i] - 1.2f)
        }
        invalidate()
    }

    private fun x(f: Float, w: Float) = (ln(f / fMin) / ln(fMax / fMin)) * w
    private fun y(db: Float, top: Float, h: Float) = top + (dbTop - db.coerceIn(dbBottom, dbTop)) / (dbTop - dbBottom) * h

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val labelH = 18 * density
        val top = 26 * density
        val h = height - top - labelH
        if (w <= 0f || h <= 0f) return
        for (f in floatArrayOf(45f, 100f, 225f)) {
            val xx = x(f, w)
            canvas.drawLine(xx, top, xx, top + h, gridPaint)
            canvas.drawText(f.toInt().toString(), xx, top + h + 14 * density, labelPaint)
        }
        // Shaded WIDE band: from center/2^half to center×2^half (clipped to the view's range).
        if (bandCenterHz > 0f) {
            shownBandCenter = if (shownBandCenter <= 0f) bandCenterHz
                else kotlin.math.exp(ln(shownBandCenter) + 0.25f * (ln(bandCenterHz) - ln(shownBandCenter)))
            if (abs(shownBandCenter - bandCenterHz) > 0.05f) postInvalidateOnAnimation() else shownBandCenter = bandCenterHz
            val half = bandHalfOct.toDouble()
            val lo = x((shownBandCenter * Math.pow(2.0, -half)).toFloat().coerceAtLeast(fMin), w)
            val hi = x((shownBandCenter * Math.pow(2.0, half)).toFloat().coerceAtMost(fMax), w)
            pillPaint.alpha = 28
            canvas.drawRect(lo, top, hi, top + h, pillPaint)
            pillPaint.alpha = 70
        }
        if (freqs.isNotEmpty()) {
            // Outline: the music without the generated sub (dim), drawn under the boosted curve.
            if (original.isNotEmpty()) {
                curve.reset()
                val ostep = w / (original.size - 1)
                for (i in original.indices) {
                    val xx = i * ostep; val yy = y(original[i], top, h)
                    if (i == 0) curve.moveTo(xx, yy) else curve.lineTo(xx, yy)
                }
                canvas.drawPath(curve, gridPaint)
            }
            // Catmull-Rom through the points for the smooth look.
            curve.reset(); fill.reset()
            val pts = freqs.indices.map { x(freqs[it], w) to y(smoothed[it], top, h) }
            curve.moveTo(pts[0].first, pts[0].second)
            for (i in 0 until pts.size - 1) {
                val p0 = pts[max(i - 1, 0)]; val p1 = pts[i]; val p2 = pts[i + 1]; val p3 = pts[minOf(i + 2, pts.size - 1)]
                curve.cubicTo(
                    p1.first + (p2.first - p0.first) / 6f, p1.second + (p2.second - p0.second) / 6f,
                    p2.first - (p3.first - p1.first) / 6f, p2.second - (p3.second - p1.second) / 6f,
                    p2.first, p2.second,
                )
            }
            fill.addPath(curve)
            fill.lineTo(pts.last().first, top + h)
            fill.lineTo(pts[0].first, top + h)
            fill.close()
            fillPaint.shader = LinearGradient(0f, top, 0f, top + h, (primary and 0x00FFFFFF) or 0x80000000.toInt(),
                primary and 0x00FFFFFF, Shader.TileMode.CLAMP)
            canvas.drawPath(fill, fillPaint)
            canvas.drawPath(curve, strokePaint)
        }
        if (markerHz > 0f) {
            // Glide on a log axis: ~25 % of the remaining distance per frame (≈ 150 ms to settle at 30 fps).
            shownMarkerHz = if (shownMarkerHz <= 0f) markerHz
                else kotlin.math.exp(ln(shownMarkerHz) + 0.25f * (ln(markerHz) - ln(shownMarkerHz)))
            if (kotlin.math.abs(shownMarkerHz - markerHz) > 0.05f) postInvalidateOnAnimation() else shownMarkerHz = markerHz
            val mx = x(shownMarkerHz.coerceIn(fMin, fMax), w)
            canvas.drawLine(mx, top - 4 * density, mx, top + h, markerPaint)
            val label = "${Math.round(shownMarkerHz)} Hz"
            val tw = pillText.measureText(label) + 12 * density
            val left = (mx - tw / 2).coerceIn(0f, w - tw)
            pill.set(left, 2 * density, left + tw, 22 * density)
            canvas.drawRoundRect(pill, 6 * density, 6 * density, pillPaint)
            canvas.drawText(label, left + tw / 2, 16 * density, pillText)
        } else shownMarkerHz = 0f
    }
}

/** Segmented limiter gain-reduction bar (estimated, as on the Limiter tab): lit segments = dB reduced, 0..12 dB. */
class LimiterGrBarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val segments = 24
    private val maxDb = 12f
    var grDb = 0f
        set(v) { field = v; invalidate() }
    private val density = resources.displayMetrics.density
    private val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFFE0A030.toInt())
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0xFF444444.toInt())
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = outline }
    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f) return
        val gap = 2 * density
        val segW = (w - gap * (segments - 1)) / segments
        val lit = Math.round((grDb.coerceIn(0f, maxDb) / maxDb) * segments)
        for (i in 0 until segments) {
            val l = i * (segW + gap)
            canvas.drawRoundRect(l, 0f, l + segW, h, density, density, if (i < lit) on else off)
        }
    }
}
