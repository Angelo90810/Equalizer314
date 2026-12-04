package com.bearinmind.equalizer314

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.bearinmind.equalizer314.audio.CaptureStarter
import com.bearinmind.equalizer314.audio.EqService
import com.bearinmind.equalizer314.audio.VirtualSurroundService
import com.bearinmind.equalizer314.dsp.Epicenter
import com.bearinmind.equalizer314.state.EqPreferencesManager
import com.bearinmind.equalizer314.ui.BottomNavHelper
import com.bearinmind.equalizer314.ui.EpicenterLevelView
import com.bearinmind.equalizer314.ui.EpicenterMeterView
import com.bearinmind.equalizer314.ui.NavScreen
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

/** Epicenter tab: bass restoration (dsp/Epicenter) running in the app-audio capture (VirtualSurroundService). */
class EpicenterActivity : AppCompatActivity() {

    private lateinit var eqPrefs: EqPreferencesManager
    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var voiceSwitch: MaterialSwitch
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

    private val volts = floatArrayOf(2.5f, 5f, 7.5f, 10f)
    private var syncing = false

    private val meterHandler = Handler(Looper.getMainLooper())
    private val meterTick = object : Runnable {
        override fun run() {
            meter.push(Epicenter.inputLevel, Epicenter.activity)
            level.push(Epicenter.activity)
            syncStatus()
            meterHandler.postDelayed(this, 33)
        }
    }

    /** Starts the capture for the Epicenter; on a refusal the Epicenter is switched back off. */
    private val starter = CaptureStarter(this, R.string.epic_needs_android_10, R.string.epic_needs_record_permission) { started ->
        if (!started) setEnabled(false)
        syncAll()
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = syncAll()
    }

    private var eqService: EqService? = null
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            eqService = (service as EqService.EqBinder).service
            BottomNavHelper.setPowerFabInstant(this@EpicenterActivity, eqService?.dynamicsManager?.isActive == true)
        }
        override fun onServiceDisconnected(name: ComponentName?) { eqService = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_epicenter)
        eqPrefs = EqPreferencesManager(this)
        Epicenter.settings = eqPrefs.getEpicenter()

        masterSwitch = findViewById(R.id.epicMasterSwitch)
        voiceSwitch = findViewById(R.id.epicVoiceSwitch)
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
        }

        setupControls()
        syncAll()
        bindService(Intent(this, EqService::class.java), serviceConnection, BIND_AUTO_CREATE)
    }

    private fun setupControls() {
        masterSwitch.setOnCheckedChangeListener { _, on ->
            if (syncing) return@setOnCheckedChangeListener
            if (on) turnOn() else turnOff()
        }
        voiceSwitch.setOnCheckedChangeListener { _, on ->
            if (!syncing) save(Epicenter.settings.copy(voiceGuard = on))
        }

        bind(intensitySlider, intensityText, { it.toInt().toString() }, { it }) { v ->
            save(Epicenter.settings.copy(intensity = v / 100f))
        }
        bind(sweepSlider, sweepText, { it.toInt().toString() }, { it }) { v -> save(Epicenter.settings.copy(sweepHz = v)) }
        bind(widthSlider, widthText, { it.toInt().toString() }, { it }) { v -> save(Epicenter.settings.copy(widthHz = v)) }
        // Discrete: the slider holds the index, the box shows/accepts the volts or hertz and snaps to the nearest step.
        bind(outputSlider, outputText, { fmt(volts[it.toInt()]) }, { nearest(volts, it).toFloat() }) { v ->
            save(Epicenter.settings.copy(outputLevel = v.toInt()))
        }
        bind(pfmSlider, pfmText, { fmt(Epicenter.PFM_STEPS[it.toInt()]) }, { nearest(Epicenter.PFM_STEPS, it).toFloat() }) { v ->
            save(Epicenter.settings.copy(pfmHz = Epicenter.PFM_STEPS[v.toInt()]))
        }
    }

    private fun fmt(v: Float) = if (v % 1f == 0f) v.toInt().toString() else v.toString()

    private fun nearest(steps: FloatArray, v: Float) = steps.indices.minByOrNull { kotlin.math.abs(steps[it] - v) } ?: 0

    /** Slider + text box pair: dragging updates the box; typing (Done / focus lost) snaps the value into the slider's range. */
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

    /** The capture thread reads Epicenter.settings once per block, so every change is live. */
    private fun save(s: Epicenter.Settings) {
        Epicenter.settings = s
        eqPrefs.saveEpicenter(s)
        meter.ceiling = Epicenter.OUTPUT_CEILINGS[s.outputLevel.coerceIn(0, 3)]
        level.ceiling = meter.ceiling
    }

    private fun setEnabled(on: Boolean) = save(Epicenter.settings.copy(enabled = on))

    /** Joins a running capture (the surround's) or starts one. */
    private fun turnOn() {
        starter.problem()?.let {
            android.widget.Toast.makeText(this, getString(it), android.widget.Toast.LENGTH_LONG).show()
            syncAll()
            return
        }
        setEnabled(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && VirtualSurroundService.isRunning) {
            VirtualSurroundService.reload(this)
            syncAll()
        } else {
            starter.start()
        }
    }

    /** Stops the capture too unless the surround still uses it. */
    private fun turnOff() {
        setEnabled(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) VirtualSurroundService.refresh(this)
        syncAll()
    }

    private fun capturing() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && VirtualSurroundService.isRunning

    private fun syncAll() {
        val s = eqPrefs.getEpicenter()
        Epicenter.settings = s
        syncing = true
        masterSwitch.isChecked = s.enabled && capturing()
        voiceSwitch.isChecked = s.voiceGuard
        intensitySlider.value = (Math.round(s.intensity * 100f).toFloat()).coerceIn(0f, 100f)
        sweepSlider.value = Math.round(s.sweepHz.coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)).toFloat()
        widthSlider.value = (Math.round((s.widthHz.coerceIn(Epicenter.WIDTH_MIN, Epicenter.WIDTH_MAX) - 30f) / 10f) * 10f + 30f)
            .coerceIn(Epicenter.WIDTH_MIN, Epicenter.WIDTH_MAX)
        outputSlider.value = s.outputLevel.coerceIn(0, 3).toFloat()
        pfmSlider.value = nearest(Epicenter.PFM_STEPS, s.pfmHz).toFloat()
        syncing = false
        // Slider listeners fill the boxes on change only; fill them once for the initial values.
        intensityText.setText(intensitySlider.value.toInt().toString())
        sweepText.setText(sweepSlider.value.toInt().toString())
        widthText.setText(widthSlider.value.toInt().toString())
        outputText.setText(fmt(volts[outputSlider.value.toInt()]))
        pfmText.setText(fmt(Epicenter.PFM_STEPS[pfmSlider.value.toInt()]))
        meter.ceiling = Epicenter.OUTPUT_CEILINGS[s.outputLevel.coerceIn(0, 3)]
        level.ceiling = meter.ceiling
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
        val on = Epicenter.settings.enabled
        statusText.text = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> getString(R.string.epic_needs_android_10)
            VirtualSurroundService.status == VirtualSurroundService.Status.FAILED -> getString(
                R.string.epic_status_stopped,
                getString(
                    when (VirtualSurroundService.lastError) {
                        VirtualSurroundService.ERROR_REVOKED -> R.string.vs_error_revoked
                        VirtualSurroundService.ERROR_HRIR -> R.string.vs_error_hrir
                        else -> R.string.vs_error_capture
                    }
                )
            )
            !on || !capturing() -> ""
            VirtualSurroundService.status == VirtualSurroundService.Status.STARTING -> getString(R.string.epic_status_starting)
            Epicenter.activity > 0.003f -> getString(R.string.epic_status_restoring)
            else -> getString(R.string.epic_status_idle)
        }
    }

    override fun onResume() {
        super.onResume()
        androidx.core.content.ContextCompat.registerReceiver(
            this, stateReceiver, IntentFilter(VirtualSurroundService.ACTION_STATE),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        syncAll()
        BottomNavHelper.setPowerFabInstant(this, eqPrefs.getPowerState())
        BottomNavHelper.updateHighlight(this, NavScreen.EPICENTER)
        meterHandler.post(meterTick)
    }

    override fun onPause() {
        super.onPause()
        meterHandler.removeCallbacks(meterTick)
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        super.onDestroy()
    }
}
