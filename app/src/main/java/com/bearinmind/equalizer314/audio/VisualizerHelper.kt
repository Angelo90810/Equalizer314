package com.bearinmind.equalizer314.audio

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Build
import android.util.Log
import com.bearinmind.equalizer314.ui.EqGraphView

/**
 * Feeds the EQ graph's spectrum. Since the Epicenter's generator, this does NOT open its own Visualizer: a second
 * one on session 0 breaks this device's effect chain (the EQ's spectrum and the DynamicsProcessing effects die), so
 * it subscribes to [BassAnalyzer], the single session-0 Visualizer. Compat Mode keeps its per-app-session
 * Visualizer (the session-0 mix isn't what compat mode processes).
 */
class VisualizerHelper {

    companion object {
        private const val TAG = "VisualizerHelper"
    }

    private var visualizer: Visualizer? = null
    private var captureSessionId = 0

    fun refreshSession(graphView: EqGraphView) {
        if (isRunning && captureSessionId != requestedSession(graphView.context)) start(graphView)
    }

    private fun requestedSession(context: Context): Int =
        if (com.bearinmind.equalizer314.state.EqPreferencesManager(context).getOutputSessionCompatibility()) {
            SessionEffectManager.visualizerSessionId
        } else 0
    val renderer = SpectrumAnalyzerRenderer()
    var isRunning = false
        private set

    // Playback state detection (no permissions needed, API 26+)
    private var audioManager: AudioManager? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    @Volatile
    var isMusicPlaying = true  // assume playing until told otherwise
    private var graphViewRef: EqGraphView? = null
    // Primary output rate — used when the Visualizer's reported capture rate can't be trusted (issue #137).
    @Volatile
    private var fallbackRateHz = 48000

    // Calibration: offset between normalized spectrum dB and absolute dBFS
    // Apply this to normalized per-band levels to get absolute dBFS for compressor math
    @Volatile
    var normToAbsoluteOffset = 0f
        private set

    private var waveTag: String? = null

    fun start(graphView: EqGraphView) {
        stop()
        graphViewRef = graphView

        // Register AudioPlaybackCallback to detect play/pause (works on speaker AND Bluetooth)
        val context = graphView.context
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fallbackRateHz = audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        isMusicPlaying = true  // assume playing on start

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playbackCallback = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                    val wasPlaying = isMusicPlaying
                    // Check if ANY playback config exists (regardless of volume level)
                    isMusicPlaying = configs != null && configs.isNotEmpty()
                    if (wasPlaying && !isMusicPlaying) {
                        Log.d(TAG, "Playback stopped — fading spectrum")
                    }
                    if (!wasPlaying && isMusicPlaying) {
                        renderer.resetOpacity()
                        Log.d(TAG, "Playback started — showing spectrum")
                    }
                }
            }
            audioManager?.registerAudioPlaybackCallback(playbackCallback!!, null)
        }

        captureSessionId = requestedSession(context)
        if (captureSessionId == 0) {
            // Shared session-0 waveform from BassAnalyzer. The shared Visualizer runs in AS_PLAYED scaling, so the
            // waveform's own RMS is the absolute level: anchor the calibration offset with it (the old code used
            // the Visualizer's PeakRms measurement, which tracked the same scaling).
            waveTag = "eq-graph-${graphView.hashCode()}"
            val tag = waveTag!!
            BassAnalyzer.addWaveListener(tag) { waveform, samplingRate ->
                onWave(waveform, samplingRate)
            }
            BassAnalyzer.start(tag)
            isRunning = true
        } else {
            try {
                visualizer = Visualizer(captureSessionId).apply {
                    captureSize = Visualizer.getCaptureSizeRange()[1]
                    scalingMode = Visualizer.SCALING_MODE_NORMALIZED
                    measurementMode = Visualizer.MEASUREMENT_MODE_PEAK_RMS

                    setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(
                            v: Visualizer?, waveform: ByteArray?, samplingRate: Int
                        ) {
                            if (waveform == null || waveform.size < 64 || v == null) return
                            if (isMusicPlaying) {
                                renderer.setSampleRate(SpectrumAnalyzerRenderer.captureRateHz(samplingRate, fallbackRateHz))
                                renderer.updateWaveformData(waveform)
                                val measurement = Visualizer.MeasurementPeakRms()
                                try {
                                    v.getMeasurementPeakRms(measurement)
                                } catch (_: Exception) { return }
                                updateCalibration(waveform, measurement.mRms / 100f)
                            } else {
                                renderer.feedSilence()
                                renderer.fadeOut(0.04f)
                            }
                            graphView.postInvalidate()
                        }

                        override fun onFftDataCapture(
                            v: Visualizer?, fft: ByteArray?, samplingRate: Int
                        ) { }
                    },
                        Visualizer.getMaxCaptureRate(),
                        true, false
                    )

                    enabled = true
                }
                isRunning = true
                Log.d(TAG, "Visualizer started (compat per-app session), capture size: ${visualizer?.captureSize}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Visualizer", e)
                visualizer = null
                isRunning = false
            }
        }
    }

    private fun onWave(waveform: ByteArray, samplingRate: Int) {
        if (waveform.size < 64) return
        val graphView = graphViewRef
        if (isMusicPlaying) {
            renderer.setSampleRate(SpectrumAnalyzerRenderer.captureRateHz(samplingRate, fallbackRateHz))
            renderer.updateWaveformData(waveform)
            var sum = 0.0
            for (b in waveform) {
                val v = ((b.toInt() and 0xFF) - 128) / 128f
                sum += (v * v).toDouble()
            }
            val absoluteRmsDb = if (waveform.isNotEmpty()) (10.0 * Math.log10(sum / waveform.size)).toFloat() else -90f
            updateCalibration(waveform, absoluteRmsDb)
        } else {
            renderer.feedSilence()
            renderer.fadeOut(0.04f)
        }
        graphView?.postInvalidate()
    }

    /** Absolute RMS (dBFS) minus the renderer's normalized RMS, when the smoothed spectrum is out. */
    private fun updateCalibration(waveform: ByteArray, absoluteRmsDb: Float) {
        val specLinear = renderer.getSmoothedLinear()
        if (specLinear != null && specLinear.isNotEmpty()) {
            var sumPower = 0.0
            var count = 0
            for (i in 1 until specLinear.size) {
                if (specLinear[i] > 1e-10f) {
                    sumPower += (specLinear[i] * specLinear[i]).toDouble()
                    count++
                }
            }
            if (count > 0 && sumPower > 0) {
                val normalizedRmsDb = (10.0 * Math.log10(sumPower / count)).toFloat()
                normToAbsoluteOffset = absoluteRmsDb - normalizedRmsDb
            }
        }
    }

    fun stop() {
        // Unregister playback callback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playbackCallback?.let { audioManager?.unregisterAudioPlaybackCallback(it) }
        }
        playbackCallback = null
        audioManager = null
        graphViewRef = null

        waveTag?.let { BassAnalyzer.removeWaveListener(it) }
        waveTag = null

        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing Visualizer", e)
        }
        visualizer = null
        isRunning = false
        // Don't call renderer.release() — it kills opacity and smoothedLinear.
        // The renderer will reset naturally when new waveform data arrives.
    }
}
