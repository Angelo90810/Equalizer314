package com.bearinmind.equalizer314

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlin.math.log10
import kotlin.math.pow
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.bearinmind.equalizer314.audio.BassAnalyzer
import com.bearinmind.equalizer314.audio.EqService
import com.bearinmind.equalizer314.audio.SubSynthService
import com.bearinmind.equalizer314.dsp.Epicenter
import com.bearinmind.equalizer314.state.EqPreferencesManager
import com.bearinmind.equalizer314.ui.BassSpectrumView
import com.bearinmind.equalizer314.ui.BottomNavHelper
import com.bearinmind.equalizer314.ui.LimiterGrBarView
import com.bearinmind.equalizer314.ui.NavScreen
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

/** Epicenter tab: generated sub-bass (dsp/Epicenter, audio/SubSynthService), screen after the reference app. */
class EpicenterActivity : AppCompatActivity() {

    private companion object { const val OWNER = "epicenter-tab"; const val REQ_RECORD = 314 }

    private lateinit var eqPrefs: EqPreferencesManager
    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var autoButton: MaterialButton
    private lateinit var octaveButton: MaterialButton
    private lateinit var testButton: MaterialButton
    private lateinit var statusText: TextView
    private lateinit var genStatus: TextView
    private lateinit var spectrum: BassSpectrumView
    private lateinit var grBar: LimiterGrBarView
    private lateinit var grValue: TextView
    private lateinit var sampleRate: TextView
    private lateinit var sweepSlider: Slider
    private lateinit var wideSlider: Slider
    private lateinit var levelSlider: Slider
    private lateinit var sweepValue: TextView
    private lateinit var wideValue: TextView
    private lateinit var levelValue: TextView

    private var syncing = false

    private var eqService: EqService? = null
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            eqService = (service as EqService.EqBinder).service
            BottomNavHelper.setPowerFabInstant(this@EpicenterActivity, eqService?.dynamicsManager?.isActive == true)
        }
        override fun onServiceDisconnected(name: ComponentName?) { eqService = null }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            BottomNavHelper.updateStatus(this@EpicenterActivity, eqPrefs)
            syncStatus()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            spectrum.push(BassAnalyzer.FREQS, BassAnalyzer.spectrumDb)
            // Same estimate as the Limiter tab: peak over the limiter threshold.
            // The generated sub plays on its own track, so the limiter never "sees" it directly - the estimate
            // below is the combined loudness the ear faces (music peak + sub level summed linearly).
            val combinedLin = 10.0.pow(BassAnalyzer.peakDb / 20.0) + SubSynthService.subLevelNow
            val combinedDb = (20.0 * log10(combinedLin.coerceAtLeast(1e-5))).toFloat()
            val gr = if (eqPrefs.getLimiterEnabled()) (combinedDb - eqPrefs.getLimiterThreshold()).coerceAtLeast(0f) else 0f
            grBar.grDb = gr
            grValue.text = if (eqPrefs.getLimiterEnabled()) "%.1f dB".format(-gr) else "--"
            sampleRate.text = getString(R.string.epic_khz, fmtKhz(BassAnalyzer.sampleRateHz))
            val s = Epicenter.settings
            val note = Epicenter.liveNoteHz
            // Marker = the note being followed (the reference's peak marker tracks the fundamental, not the sub).
            spectrum.markerHz = when {
                !s.enabled -> 0f
                note > 0f -> note
                else -> s.sweepHz
            }
            if (s.auto && note > 0f) {
                syncing = true
                sweepSlider.value = Math.round(note).toFloat().coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)
                syncing = false
                sweepValue.text = getString(R.string.epic_hz, Math.round(note))
            }
            // The WIDE band rides with SWEEP in manual mode. In AUTO every note from 40 to 120 Hz is followed
            // (WIDE is inert there), so the drawn band is the full range.
            spectrum.bandCenterHz = if (s.enabled) {
                if (s.auto) kotlin.math.sqrt(Epicenter.SWEEP_MIN * Epicenter.SWEEP_MAX)
                else if (note > 0f) note else s.sweepHz
            } else 0f
            spectrum.bandHalfOct = if (s.enabled && s.auto)
                kotlin.math.ln(Epicenter.SWEEP_MAX / Epicenter.SWEEP_MIN) / kotlin.math.ln(2f) / 2f
            else Epicenter.halfWidthOct(s)
            genStatus.text = when {
                Epicenter.testTone -> getString(R.string.epic_test_on)
                !s.enabled || !SubSynthService.running -> ""
                Epicenter.liveSubHz > 0f -> if (s.auto && note > 0f)
                    getString(R.string.epic_following, Math.round(note), Math.round(Epicenter.liveSubHz))
                else getString(R.string.epic_following_on_note, Math.round(Epicenter.liveSubHz))
                BassAnalyzer.detectedHz > 0f -> getString(R.string.epic_note_outside,
                    Math.round(BassAnalyzer.detectedHz), Math.round(s.sweepHz))
                else -> getString(R.string.epic_no_note)
            }
            genStatus.visibility = if (genStatus.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            handler.postDelayed(this, 33)
        }
    }

    private fun fmtKhz(hz: Int): String {
        val k = hz / 1000f
        return if (k % 1f == 0f) k.toInt().toString() else "%.1f".format(k)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_epicenter)
        eqPrefs = EqPreferencesManager(this)

        masterSwitch = findViewById(R.id.epicMasterSwitch)
        autoButton = findViewById(R.id.epicAutoButton)
        octaveButton = findViewById(R.id.epicOctaveButton)
        testButton = findViewById(R.id.epicTestButton)
        statusText = findViewById(R.id.epicStatus)
        genStatus = findViewById(R.id.epicGenStatus)
        spectrum = findViewById(R.id.epicSpectrum)
        grBar = findViewById(R.id.epicGrBar)
        grValue = findViewById(R.id.epicGrValue)
        sampleRate = findViewById(R.id.epicSampleRate)
        sweepSlider = findViewById(R.id.epicSweepSlider)
        wideSlider = findViewById(R.id.epicWideSlider)
        levelSlider = findViewById(R.id.epicLevelSlider)
        sweepValue = findViewById(R.id.epicSweepValue)
        wideValue = findViewById(R.id.epicWideValue)
        levelValue = findViewById(R.id.epicLevelValue)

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

        masterSwitch.setOnCheckedChangeListener { _, on ->
            if (syncing) return@setOnCheckedChangeListener
            if (on && !hasRecordPermission()) {
                // Don't start without the permission: a running generator with no meter looks exactly like
                // "turned on but nothing happens".
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_RECORD)
                syncing = true
                masterSwitch.isChecked = false
                syncing = false
                return@setOnCheckedChangeListener
            }
            save(Epicenter.settings.copy(enabled = on))
        }
        autoButton.addOnCheckedChangeListener { _, on -> if (!syncing) save(Epicenter.settings.copy(auto = on)) }
        octaveButton.addOnCheckedChangeListener { _, on -> if (!syncing) save(Epicenter.settings.copy(octaveDown = on)) }
        testButton.addOnCheckedChangeListener { _, on ->
            Epicenter.testTone = on
            // Standalone: the tone must sound even with the master switch off.
            if (on && !SubSynthService.running) SubSynthService.start(this)
            else if (!on && !Epicenter.settings.enabled && SubSynthService.running) SubSynthService.stop(this)
            syncStatus()
        }
        sweepSlider.addOnChangeListener { _, v, fromUser ->
            sweepValue.text = getString(R.string.epic_hz, v.toInt())
            if (fromUser && !syncing) save(Epicenter.settings.copy(sweepHz = v))
        }
        wideSlider.addOnChangeListener { _, v, fromUser ->
            wideValue.text = getString(R.string.epic_pct, v.toInt())
            if (fromUser && !syncing) save(Epicenter.settings.copy(widePct = v))
        }
        levelSlider.addOnChangeListener { _, v, fromUser ->
            levelValue.text = getString(R.string.epic_pct, v.toInt())
            if (fromUser && !syncing) save(Epicenter.settings.copy(levelPct = v))
        }

        syncAll()
        bindService(Intent(this, EqService::class.java), serviceConnection, BIND_AUTO_CREATE)
    }

    private fun hasRecordPermission() =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD && hasRecordPermission()) {
            // The meter failed to open without the permission: reopen it (the generator shares it), and finish the
            // switch-on the user asked for before the permission dialog appeared.
            BassAnalyzer.stop(OWNER); BassAnalyzer.start(OWNER)
            if (masterSwitch.isChecked) save(Epicenter.settings.copy(enabled = true))
        }
        syncStatus()
    }

    /** Saves; the generator reads the settings live, and runs exactly while the Epicenter is on. */
    private fun save(s: Epicenter.Settings) {
        Epicenter.settings = s
        eqPrefs.saveEpicenter(s)
        applyRunState(s)
        applyLook(s)
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    private fun applyRunState(s: Epicenter.Settings) {
        if (s.enabled && !SubSynthService.running) SubSynthService.start(this)
        else if (!s.enabled && SubSynthService.running) SubSynthService.stop(this)
    }

    /** AUTO dims SWEEP and WIDE (any note is followed), like the reference dims its locked controls. */
    private fun applyLook(s: Epicenter.Settings) {
        sweepSlider.isEnabled = !s.auto
        wideSlider.isEnabled = !s.auto
        for (id in intArrayOf(R.id.epicSweepSliderLabel, R.id.epicWideSliderLabel)) findViewById<View>(id).alpha = if (s.auto) 0.5f else 1f
        val icon = findViewById<android.widget.ImageButton>(R.id.navEpicenterButton)
        icon.imageTintList = android.content.res.ColorStateList.valueOf(
            if (s.enabled) com.google.android.material.color.MaterialColors.getColor(
                icon, com.google.android.material.R.attr.colorPrimary, 0xFFE0A030.toInt()
            ) else 0xFF555555.toInt()
        )
    }

    private fun syncAll() {
        val s = eqPrefs.getEpicenter()
        Epicenter.settings = s
        syncing = true
        masterSwitch.isChecked = s.enabled
        autoButton.isChecked = s.auto
        testButton.isChecked = Epicenter.testTone
        octaveButton.isChecked = s.octaveDown
        sweepSlider.value = Math.round(s.sweepHz.coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)).toFloat()
        wideSlider.value = Math.round(s.widePct.coerceIn(0f, 100f)).toFloat()
        levelSlider.value = Math.round(s.levelPct.coerceIn(0f, 100f)).toFloat()
        syncing = false
        sweepValue.text = getString(R.string.epic_hz, sweepSlider.value.toInt())
        wideValue.text = getString(R.string.epic_pct, wideSlider.value.toInt())
        levelValue.text = getString(R.string.epic_pct, levelSlider.value.toInt())
        // On after a restart (process killed): the generator comes back with the screen.
        applyRunState(s)
        applyLook(s)
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    private fun syncStatus() {
        statusText.text = if (Epicenter.settings.enabled && !hasRecordPermission()) getString(R.string.epic_status_no_meter) else ""
        statusText.visibility = if (statusText.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        syncAll()
        BottomNavHelper.setPowerFabInstant(this, eqPrefs.getPowerState())
        BottomNavHelper.updateHighlight(this, NavScreen.EPICENTER)
        BassAnalyzer.start(OWNER)
        ContextCompat.registerReceiver(this, stateReceiver, IntentFilter(SubSynthService.ACTION_STATE), ContextCompat.RECEIVER_NOT_EXPORTED)
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
        BassAnalyzer.stop(OWNER)
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        super.onDestroy()
    }
}
