package com.bearinmind.equalizer314.audio

import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.bearinmind.equalizer314.dsp.BassPitch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Session-0 Visualizer shared by the Epicenter tab (spectrum, limiter meter) and AUTO (note tracking in the DP
 * manager): opened while anyone holds it, released when the last owner lets go. Needs RECORD_AUDIO, like the
 * spectrum and the Limiter tab's meter; without it [running] stays false and nothing is measured.
 */
object BassAnalyzer {
    private const val TAG = "BassAnalyzer"

    /** Display grid: 64 log-spaced points from 20 to 400 Hz. */
    val FREQS = FloatArray(64) { 20f * 20f.pow(it / 63f) }

    @Volatile var spectrumDb = FloatArray(FREQS.size) { -90f }
        private set
    @Volatile var peakDb = -80f
        private set
    /** Median of the recent note estimates (Hz); 0 while silent or before enough estimates. */
    @Volatile var trackedHz = 0f
        private set
    /** Ring of the last captured waveform (floats, ±1), for the live waveform view; written per capture. */
    val musicWave = FloatArray(9600)
    /** Monotonic write counter (never wraps) — views use it to know how much of the ring is real. */
    @Volatile var musicWaveWritten = 0L

    /** Median-tracked note (Hz) and level (linear), whatever the Epicenter's band does with them, for the UI. */
    @Volatile var detectedHz = 0f
        private set
    @Volatile var detectedAmp = 0f
        private set
    @Volatile var running = false
        private set
    @Volatile var sampleRateHz = 48000
        private set

    /** Every capture's strongest note (Hz, amplitude, phase); silent when amp is 0. Called on the capture thread. */
    @Volatile var onNote: ((hz: Float, amp: Float, phase: Float) -> Unit)? = null

    // Single Visualizer on session 0: a second one breaks this device's effect chain (the EQ's spectrum and the
    // DynamicsProcessing effects die), so every meter subscribes here instead of opening its own.
    private val waveListeners = java.util.concurrent.CopyOnWriteArrayList<Pair<String, (ByteArray, Int) -> Unit>>()
    @Volatile private var lastWaveform: ByteArray? = null

    /** Adds a per-frame waveform consumer; [listener] gets the raw 8-bit waveform and the capture rate (Hz·1000). */
    fun addWaveListener(tag: String, listener: (ByteArray, Int) -> Unit) = main.post {
        waveListeners.removeIf { it.first == tag }
        waveListeners.add(tag to listener)
    }

    fun removeWaveListener(tag: String) = main.post {
        waveListeners.removeIf { it.first == tag }
    }
    /** Frequency to ignore when tracking (the generated sub, which the Visualizer also hears). */
    @Volatile var excludeHz = 0f

    private val owners = HashSet<String>()
    private var visualizer: Visualizer? = null
    private val main = Handler(Looper.getMainLooper())
    private val pitch = BassPitch()
    private val history = FloatArray(15)
    private var historyCount = 0
    private var historyIdx = 0
    private var samples = FloatArray(0)
    private var window = FloatArray(0)

    /** Below this fitted amplitude the window counts as silence for tracking. */
    private const val MIN_NOTE_AMP = 0.008f

    @Volatile private var lastCaptureMs = 0L

    /** Watchdog: some ROMs stop a session-0 Visualizer's callbacks (another effect re-attaching, a route change)
     *  without any error; reopen it when the data goes stale, and let the display fall instead of freezing. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (owners.isEmpty()) return
            val stale = android.os.SystemClock.uptimeMillis() - lastCaptureMs > 1500
            if (stale) {
                spectrumDb = FloatArray(FREQS.size) { -90f }
                peakDb = -80f
                close()
                open()
            }
            main.postDelayed(this, 1000)
        }
    }

    fun start(owner: String) = main.post {
        val first = owners.isEmpty()
        owners.add(owner)
        if (visualizer == null) open()
        if (first) { main.removeCallbacks(watchdog); main.postDelayed(watchdog, 1500) }
    }

    fun stop(owner: String) = main.post {
        owners.remove(owner)
        if (owners.isEmpty()) { main.removeCallbacks(watchdog); close() }
    }

    private fun open() {
        try {
            visualizer = Visualizer(0).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1]
                scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                        if (waveform != null) analyze(waveform, samplingRate / 1000)
                    }
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {}
                }, Visualizer.getMaxCaptureRate(), true, false)
                enabled = true
            }
            lastCaptureMs = android.os.SystemClock.uptimeMillis()
            running = true
        } catch (e: Throwable) {
            Log.w(TAG, "Visualizer unavailable (RECORD_AUDIO?)", e)
            visualizer = null
            running = false
        }
    }

    private fun close() {
        lastWaveform = null
        try { visualizer?.enabled = false; visualizer?.release() } catch (_: Throwable) {}
        visualizer = null
        running = false
        peakDb = -80f
        trackedHz = 0f
        historyCount = 0
        spectrumDb = FloatArray(FREQS.size) { -90f }
    }

    private fun analyze(waveform: ByteArray, fs: Int, samplingRate: Int = fs * 1000) {
        val n = waveform.size
        if (n < 64 || fs <= 0) return
        lastCaptureMs = android.os.SystemClock.uptimeMillis()
        sampleRateHz = fs
        if (samples.size != n) {
            samples = FloatArray(n)
            window = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / (n - 1))).toFloat() }
        }
        lastWaveform = waveform.copyOf()
        for (k in 0 until n) {
            musicWave[(musicWaveWritten % musicWave.size).toInt()] = samples[k]
            musicWaveWritten++
        }
        var peak = 0f
        for (i in 0 until n) {
            val v = ((waveform[i].toInt() and 0xFF) - 128) / 128f
            samples[i] = v
            val a = kotlin.math.abs(v)
            if (a > peak) peak = a
        }
        peakDb = if (peak > 1e-4f) 20f * log10(peak) else -80f

        // Display spectrum: Hann-windowed DTFT at the grid points (Goertzel).
        var wSum = 0f
        for (w in window) wSum += w
        val spec = FloatArray(FREQS.size)
        for (k in FREQS.indices) {
            val coeff = 2 * cos(2 * PI * FREQS[k] / fs)
            var s1 = 0.0; var s2 = 0.0
            for (i in 0 until n) {
                val s0 = samples[i] * window[i] + coeff * s1 - s2
                s2 = s1; s1 = s0
            }
            val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
            val amp = 2 * sqrt(power.coerceAtLeast(0.0)) / wSum
            spec[k] = if (amp > 1e-5) (20 * log10(amp)).toFloat() else -90f
        }
        spectrumDb = spec

        // Note tracking: median of the last estimates, so the 21 ms windows' scatter doesn't move SWEEP.
        val fit = pitch.estimate(samples, fs, excludeHz)
        val hz = fit.hz; val amp = fit.amp
        if (amp >= MIN_NOTE_AMP && hz > 0f) {
            history[historyIdx] = hz
            historyIdx = (historyIdx + 1) % history.size
            if (historyCount < history.size) historyCount++
            if (historyCount >= 5) {
                val recent = history.copyOf(historyCount)
                recent.sort()
                trackedHz = recent[historyCount / 2]
            }
        } else if (amp < MIN_NOTE_AMP) { trackedHz = 0f }
        // Consumers get the median (stable), not the per-frame fit, and the level per frame (it follows the beat).
        detectedHz = trackedHz
        detectedAmp = if (amp >= MIN_NOTE_AMP) amp else 0f
        onNote?.invoke(detectedHz, detectedAmp, if (detectedAmp > 0f) fit.phaseRad else 0f)
        lastWaveform?.let { w -> for ((_, l) in waveListeners) l(w, samplingRate) }
    }
}
