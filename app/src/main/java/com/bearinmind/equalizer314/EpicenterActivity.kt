package com.bearinmind.equalizer314

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.bearinmind.equalizer314.audio.EqService
import com.bearinmind.equalizer314.dsp.Epicenter
import com.bearinmind.equalizer314.state.EqPreferencesManager
import com.bearinmind.equalizer314.ui.BottomNavHelper
import com.bearinmind.equalizer314.ui.EpicenterLevelView
import com.bearinmind.equalizer314.ui.EpicenterMeterView
import com.bearinmind.equalizer314.ui.NavScreen
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.hypot
import kotlin.math.log10

/** Epicenter tab: bass enhancer on the session-0 DynamicsProcessing (dsp/Epicenter), like the Limiter tab. */
class EpicenterActivity : AppCompatActivity() {

    private lateinit var eqPrefs: EqPreferencesManager
    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var statusText: TextView
    private lateinit var meter: EpicenterMeterView
    private lateinit var level: EpicenterLevelView

    private lateinit var intensitySlider: Slider
    private lateinit var sweepSlider: Slider
    private lateinit var widthSlider: Slider
    private lateinit var outputSlider: Slider
    private lateinit var pfmSlider: Slider
    private lateinit var intensityText: EditText
    private lateinit var sweepText: EditText
    private lateinit var widthText: EditText
    private lateinit var outputText: EditText
    private lateinit var pfmText: EditText

    private var syncing = false

    private var eqService: EqService? = null
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            eqService = (service as EqService.EqBinder).service
            BottomNavHelper.setPowerFabInstant(this@EpicenterActivity, eqService?.dynamicsManager?.isActive == true)
            syncStatus()
        }
        override fun onServiceDisconnected(name: ComponentName?) { eqService = null }
    }

    // Metering: session-0 Visualizer (as on the Limiter tab), full-band peak + bass below 120 Hz.
    private var visualizer: android.media.audiofx.Visualizer? = null
    @Volatile private var fullDb = -80f
    @Volatile private var bassDb = -80f
    private val meterHandler = Handler(Looper.getMainLooper())
    private val meterTick = object : Runnable {
        override fun run() {
            meter.push(fullDb, bassDb)
            level.push(bassDb)
            meterHandler.postDelayed(this, 33)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_epicenter)
        eqPrefs = EqPreferencesManager(this)

        masterSwitch = findViewById(R.id.epicMasterSwitch)
        statusText = findViewById(R.id.epicStatus)
        meter = findViewById(R.id.epicMeter)
        level = findViewById(R.id.epicLevel)
        intensitySlider = findViewById(R.id.epicIntensitySlider)
        sweepSlider = findViewById(R.id.epicSweepSlider)
        widthSlider = findViewById(R.id.epicWidthSlider)
        outputSlider = findViewById(R.id.epicOutputSlider)
        pfmSlider = findViewById(R.id.epicPfmSlider)
        intensityText = findViewById(R.id.epicIntensityText)
        sweepText = findViewById(R.id.epicSweepText)
        widthText = findViewById(R.id.epicWidthText)
        outputText = findViewById(R.id.epicOutputText)
        pfmText = findViewById(R.id.epicPfmText)

        BottomNavHelper.setup(this, NavScreen.EPICENTER, eqPrefs)
        // Power FAB toggles DynamicsProcessing, as on the Limiter tab.
        findViewById<android.widget.ImageButton>(R.id.powerFab).setOnClickListener {
            val svc = eqService ?: return@setOnClickListener
            if (svc.dynamicsManager.isActive) {
                svc.dynamicsManager.stop()
            } else {
                EqService.start(this)
                val eq = com.bearinmind.equalizer314.dsp.ParametricEqualizer()
                eqPrefs.restoreState(eq)
                svc.dynamicsManager.start(eq)
            }
            val on = svc.dynamicsManager.isActive
            BottomNavHelper.setPowerState(this, eqPrefs, on)
            android.widget.Toast.makeText(this, getString(if (on) R.string.dp_start else R.string.dp_stop), android.widget.Toast.LENGTH_SHORT).show()
            syncStatus()
        }

        setupControls()
        syncAll()
        bindService(Intent(this, EqService::class.java), serviceConnection, BIND_AUTO_CREATE)
    }

    private fun setupControls() {
        masterSwitch.setOnCheckedChangeListener { _, on ->
            if (!syncing) save(Epicenter.settings.copy(enabled = on))
        }
        bind(intensitySlider, intensityText, { it.toInt().toString() }, { it }) { v ->
            save(Epicenter.settings.copy(intensity = v / 100f))
        }
        bind(sweepSlider, sweepText, { it.toInt().toString() }, { it }) { v -> save(Epicenter.settings.copy(sweepHz = v)) }
        bind(widthSlider, widthText, { it.toInt().toString() }, { it }) { v -> save(Epicenter.settings.copy(widthHz = v)) }
        // Discrete: the slider holds the index, the box shows/accepts volts or hertz and snaps to the nearest step.
        bind(outputSlider, outputText, { fmt(Epicenter.OUTPUT_VOLTS[it.toInt()]) }, { nearest(Epicenter.OUTPUT_VOLTS, it).toFloat() }) { v ->
            save(Epicenter.settings.copy(outputLevel = v.toInt()))
        }
        bind(pfmSlider, pfmText, { fmt(Epicenter.PFM_STEPS[it.toInt()]) }, { nearest(Epicenter.PFM_STEPS, it).toFloat() }) { v ->
            save(Epicenter.settings.copy(pfmHz = Epicenter.PFM_STEPS[v.toInt()]))
        }
    }

    private fun fmt(v: Float) = if (v % 1f == 0f) v.toInt().toString() else v.toString()

    private fun nearest(steps: FloatArray, v: Float) = steps.indices.minByOrNull { kotlin.math.abs(steps[it] - v) } ?: 0

    /** Slider + text box pair: dragging updates the box; typing (Done / focus lost) snaps into the slider's range. */
    private fun bind(
        slider: Slider, text: EditText,
        show: (Float) -> String, parse: (Float) -> Float,
        onValue: (Float) -> Unit,
    ) {
        slider.addOnChangeListener { _, v, fromUser ->
            text.setText(show(v))
            if (fromUser && !syncing) onValue(v)
        }
        fun commitText() {
            val typed = text.text.toString().replace(',', '.').toFloatOrNull()
            if (typed == null) { text.setText(show(slider.value)); return }
            val step = if (slider.stepSize > 0f) slider.stepSize else 1f
            val raw = parse(typed).coerceIn(slider.valueFrom, slider.valueTo)
            val v = (Math.round((raw - slider.valueFrom) / step) * step + slider.valueFrom).coerceIn(slider.valueFrom, slider.valueTo)
            slider.value = v
            text.setText(show(v))
            onValue(v)
        }
        text.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { commitText(); v.clearFocus() }
            false
        }
        text.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commitText() }
    }

    /** Saves and pushes to the live effect: the curve and the MBC bass band are rewritten in place. */
    private fun save(s: Epicenter.Settings) {
        Epicenter.settings = s
        eqPrefs.saveEpicenter(s)
        eqService?.dynamicsManager?.applyEpicenter()
        meter.ceilingDb = Epicenter.thresholdDb(s)
        level.ceilingDb = meter.ceilingDb
        updateNavIcon()
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    private fun syncAll() {
        val s = eqPrefs.getEpicenter()
        Epicenter.settings = s
        syncing = true
        masterSwitch.isChecked = s.enabled
        intensitySlider.value = Math.round(s.intensity * 100f).toFloat().coerceIn(0f, 100f)
        sweepSlider.value = Math.round(s.sweepHz.coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)).toFloat()
        widthSlider.value = (Math.round((s.widthHz.coerceIn(Epicenter.WIDTH_MIN, Epicenter.WIDTH_MAX) - 30f) / 10f) * 10f + 30f)
            .coerceIn(Epicenter.WIDTH_MIN, Epicenter.WIDTH_MAX)
        outputSlider.value = s.outputLevel.coerceIn(0, 3).toFloat()
        pfmSlider.value = nearest(Epicenter.PFM_STEPS, s.pfmHz).toFloat()
        syncing = false
        intensityText.setText(intensitySlider.value.toInt().toString())
        sweepText.setText(sweepSlider.value.toInt().toString())
        widthText.setText(widthSlider.value.toInt().toString())
        outputText.setText(fmt(Epicenter.OUTPUT_VOLTS[outputSlider.value.toInt()]))
        pfmText.setText(fmt(Epicenter.PFM_STEPS[pfmSlider.value.toInt()]))
        meter.ceilingDb = Epicenter.thresholdDb(s)
        level.ceilingDb = meter.ceilingDb
        updateNavIcon()
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    private fun updateNavIcon() {
        val icon = findViewById<android.widget.ImageButton>(R.id.navEpicenterButton)
        icon.imageTintList = android.content.res.ColorStateList.valueOf(
            if (masterSwitch.isChecked) com.google.android.material.color.MaterialColors.getColor(
                icon, com.google.android.material.R.attr.colorPrimary, 0xFFBB86FC.toInt()
            ) else 0xFF555555.toInt()
        )
    }

    private fun syncStatus() {
        val dm = eqService?.dynamicsManager
        statusText.text = when {
            !Epicenter.settings.enabled -> ""
            dm != null && !dm.isActive -> getString(R.string.epic_status_power_off)
            eqPrefs.getMbcEnabled() -> getString(R.string.epic_status_compressor)
            else -> ""
        }
        statusText.visibility = if (statusText.text.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun startMetering() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        try {
            visualizer = android.media.audiofx.Visualizer(0).apply {
                captureSize = android.media.audiofx.Visualizer.getCaptureSizeRange()[1]
                scalingMode = android.media.audiofx.Visualizer.SCALING_MODE_AS_PLAYED
                setDataCaptureListener(object : android.media.audiofx.Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: android.media.audiofx.Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                        if (waveform == null || waveform.isEmpty()) return
                        var peak = 0f
                        for (b in waveform) {
                            val x = kotlin.math.abs(((b.toInt() and 0xFF) - 128) / 128f)
                            if (x > peak) peak = x
                        }
                        fullDb = if (peak > 1e-4f) 20f * log10(peak) else -80f
                    }

                    // FFT bytes: [0] DC, [1] Nyquist, then (re, im) per bin k = 1..n/2-1; bin k is at k·fs/n.
                    override fun onFftDataCapture(v: android.media.audiofx.Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft == null || fft.size < 4) return
                        val n = fft.size
                        val fs = samplingRate / 1000f
                        var energy = 0.0
                        var k = 1
                        while (2 * k + 1 < n && k * fs / n <= Epicenter.MBC_CUTOFF_HZ) {
                            val m = hypot(fft[2 * k].toDouble(), fft[2 * k + 1].toDouble()) / 128.0
                            energy += m * m
                            k++
                        }
                        val amp = kotlin.math.sqrt(energy)
                        bassDb = if (amp > 1e-4) (20 * log10(amp)).toFloat() else -80f
                    }
                }, android.media.audiofx.Visualizer.getMaxCaptureRate(), true, true)
                enabled = true
            }
        } catch (_: Exception) {
            visualizer = null
        }
    }

    private fun stopMetering() {
        try { visualizer?.enabled = false; visualizer?.release() } catch (_: Exception) {}
        visualizer = null
        fullDb = -80f; bassDb = -80f
    }

    override fun onResume() {
        super.onResume()
        syncAll()
        BottomNavHelper.setPowerFabInstant(this, eqPrefs.getPowerState())
        BottomNavHelper.updateHighlight(this, NavScreen.EPICENTER)
        startMetering()
        meterHandler.post(meterTick)
    }

    override fun onPause() {
        super.onPause()
        meterHandler.removeCallbacks(meterTick)
        stopMetering()
    }

    override fun onDestroy() {
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        super.onDestroy()
    }
}
