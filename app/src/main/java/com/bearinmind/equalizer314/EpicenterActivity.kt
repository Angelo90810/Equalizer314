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
import android.util.Log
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
    private lateinit var statusText: TextView
    private lateinit var genStatus: TextView
    private lateinit var spectrum: BassSpectrumView
    private lateinit var grBar: LimiterGrBarView
    private lateinit var grValue: TextView
    private lateinit var sampleRate: TextView
    /** Live-tuning sliders: slider id -> spec (value TextView id, setter). */
    private lateinit var tuneSliders: Map<Int, TuneSpec>

    private class TuneSpec(val valueViewId: Int, val setter: (Float, Epicenter.Settings) -> Epicenter.Settings)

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
            // The first applyRestore ran before the binder was ready - engage the restore now.
            val st0 = Epicenter.settings
            if (st0.enabled) applyRestore(if (st0.restoreDb > 0f) st0.restoreDb else 0f)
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
            // GR works while the Epicenter runs, even with the EQ's limiter off: the generated sub's own
            // overage against the limiter threshold. With the EQ limiter on, the combined (music + sub) estimate.
            val subDb = (20.0 * log10(SubSynthService.subLevelNow.coerceAtLeast(1e-5f).toDouble())).toFloat()
            val combinedLin = 10.0.pow(BassAnalyzer.peakDb / 20.0) + SubSynthService.subLevelNow
            val combinedDb = (20.0 * log10(combinedLin.coerceAtLeast(1e-5))).toFloat()
            val thr = eqPrefs.getLimiterThreshold()
            val restoreOn = Epicenter.settings.enabled && Epicenter.settings.restoreDb > 0f &&
                eqService?.dynamicsManager?.isActive == true
            val gr = when {
                // With the restore boosting the music, the limiter holds the RESTORED bass back:
                // read the music's real peak against the threshold.
                restoreOn -> (BassAnalyzer.peakDb - thr).coerceAtLeast(0f)
                eqPrefs.getLimiterEnabled() -> (combinedDb - thr).coerceAtLeast(0f)
                Epicenter.settings.enabled -> (subDb - thr).coerceAtLeast(0f)
                else -> 0f
            }
            grBar.grDb = gr
            grValue.text = "%.1f dB".format(-gr)
            sampleRate.text = getString(R.string.epic_khz, fmtKhz(BassAnalyzer.sampleRateHz))
            val s = Epicenter.settings
            val note = Epicenter.liveNoteHz
            // Keep the restore engaged if anything else dropped the engine's effect.
            if (s.enabled && s.restoreDb > 0f) {
                eqService?.dynamicsManager?.let { mgr ->
                    if (mgr.isActive &&
                        com.bearinmind.equalizer314.audio.DynamicsProcessingManager.bassRestoreDb != s.restoreDb) mgr.setBassRestore(s.restoreDb, s.restoreCenterHz)
                }
            }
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
                // AUTO moves the restore shelf to the music's bass center (the reference's AI AUTO).
                if (s.restoreDb > 0f && kotlin.math.abs(note - s.restoreCenterHz) > 6f) {
                    val st2 = s.copy(restoreCenterHz = Math.round(note).toFloat())
                    Epicenter.settings = st2
                    eqPrefs.saveEpicenter(st2)
                    eqService?.dynamicsManager?.setBassRestore(st2.restoreDb, st2.restoreCenterHz)
                }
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
                !s.enabled || !SubSynthService.running -> ""
                !s.subGenerator -> if (s.restoreDb > 0f)
                    getString(R.string.epic_restore_active, s.restoreDb.toInt(), Math.round(s.restoreCenterHz))
                else ""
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
        statusText = findViewById(R.id.epicStatus)
        genStatus = findViewById(R.id.epicGenStatus)
        spectrum = findViewById(R.id.epicSpectrum)
        grBar = findViewById(R.id.epicGrBar)
        grValue = findViewById(R.id.epicGrValue)
        sampleRate = findViewById(R.id.epicSampleRate)
        sweepSlider = findViewById(R.id.epicSweepSlider)
        tuneSliders = mapOf(
            R.id.epicTuneharm2Slider to TuneSpec(R.id.epicTuneharm2Value) { v, t -> t.copy(harm2Pct = v) },
            R.id.epicTuneharm3Slider to TuneSpec(R.id.epicTuneharm3Value) { v, t -> t.copy(harm3Pct = v) },
            R.id.epicTuneharm4Slider to TuneSpec(R.id.epicTuneharm4Value) { v, t -> t.copy(harm4Pct = v) },
            R.id.epicTuneampmaxSlider to TuneSpec(R.id.epicTuneampmaxValue) { v, t -> t.copy(subAmpMax = v / 100f) },
            R.id.epicTuneceilSlider to TuneSpec(R.id.epicTuneceilValue) { v, t -> t.copy(outCeiling = v / 100f) },
            R.id.epicTunedriveSlider to TuneSpec(R.id.epicTunedriveValue) { v, t -> t.copy(driveMax = v / 100f) },
            R.id.epicTuneattSlider to TuneSpec(R.id.epicTuneattValue) { v, t -> t.copy(envAttackMs = v) },
            R.id.epicTunefallSlider to TuneSpec(R.id.epicTunefallValue) { v, t -> t.copy(envFallMs = v) },
            R.id.epicTunesubminSlider to TuneSpec(R.id.epicTunesubminValue) { v, t -> t.copy(subMinHz = v) },
        )
        wideSlider = findViewById(R.id.epicWideSlider)
        levelSlider = findViewById(R.id.epicLevelSlider)
        sweepValue = findViewById(R.id.epicSweepValue)
        wideValue = findViewById(R.id.epicWideValue)
        levelValue = findViewById(R.id.epicLevelValue)

        val subGenButton = findViewById<com.google.android.material.button.MaterialButton>(R.id.epicSubGenButton)
        subGenButton.addOnCheckedChangeListener { _, on -> if (!syncing) save(Epicenter.settings.copy(subGenerator = on)) }
        bindTuneListeners()
        val restoreSlider = findViewById<Slider>(R.id.epicRestoreSlider)
        restoreSlider.addOnChangeListener { _, v, fromUser ->
            findViewById<TextView>(R.id.epicRestoreValue)?.text = getString(R.string.epic_db, v.toInt())
            if (!fromUser || syncing) return@addOnChangeListener
            save(Epicenter.settings.copy(restoreDb = v))
        }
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
        // Reconcile with the SERVICE's truth: a foreground service survives the activity leaving, so when the
        // user returns the switch must reflect what is actually running - never show OFF while it plays.
        if (s.enabled && !SubSynthService.running) SubSynthService.start(this)
        else if (!s.enabled && SubSynthService.running) {
            val adopted = s.copy(enabled = true)
            Epicenter.settings = adopted
            eqPrefs.saveEpicenter(adopted)
            masterSwitch.isChecked = true
        }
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
        sweepSlider.value = Math.round(s.sweepHz.coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)).toFloat()
        wideSlider.value = Math.round(s.widePct.coerceIn(0f, 100f)).toFloat()
        levelSlider.value = Math.round(s.levelPct.coerceIn(0f, 100f)).toFloat()
        syncing = false
        sweepValue.text = getString(R.string.epic_hz, sweepSlider.value.toInt())
        wideValue.text = getString(R.string.epic_pct, wideSlider.value.toInt())
        levelValue.text = getString(R.string.epic_pct, levelSlider.value.toInt())
        findViewById<com.google.android.material.button.MaterialButton>(R.id.epicSubGenButton)?.isChecked = s.subGenerator
        syncTune()
        val rs = findViewById<Slider>(R.id.epicRestoreSlider)
        if (rs.value != s.restoreDb.coerceIn(rs.valueFrom, rs.valueTo)) rs.value = s.restoreDb.coerceIn(rs.valueFrom, rs.valueTo)
        findViewById<TextView>(R.id.epicRestoreValue)?.text = getString(R.string.epic_db, s.restoreDb.toInt())
        applyRestore(s.restoreDb)
        // On after a restart (process killed): the generator comes back with the screen.
        applyRunState(s)
        applyLook(s)
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    private fun syncTune() {
        val st = Epicenter.settings
        for ((id, spec) in tuneSliders) {
            val slider = findViewById<Slider>(id) ?: continue
            val value = when (id) {
                R.id.epicTuneharm2Slider -> st.harm2Pct
                R.id.epicTuneharm3Slider -> st.harm3Pct
                R.id.epicTuneharm4Slider -> st.harm4Pct
                R.id.epicTuneampmaxSlider -> st.subAmpMax * 100f
                R.id.epicTuneceilSlider -> st.outCeiling * 100f
                R.id.epicTunedriveSlider -> st.driveMax * 100f
                R.id.epicTuneattSlider -> st.envAttackMs
                R.id.epicTunefallSlider -> st.envFallMs
                else -> st.subMinHz
            }
            val step = slider.stepSize
            val snapped = (Math.round(value / step) * step).coerceIn(slider.valueFrom, slider.valueTo)
            if (slider.value != snapped) slider.value = snapped
            findViewById<TextView>(spec.valueViewId)?.text = "%.0f".format(snapped)
        }
    }

    private fun applyRestore(db: Float) {
        // Never let the engine bring-up crash the tab: the DP may still be binding when the screen opens.
        runCatching {
            val mgr = eqService?.dynamicsManager
            if (db <= 0f || !Epicenter.settings.enabled) {
                mgr?.setBassRestore(0f); return@runCatching
            }
            if (mgr != null && !mgr.isActive) {
                EqService.start(this)
                val eq = com.bearinmind.equalizer314.dsp.ParametricEqualizer()
                eqPrefs.restoreState(eq)
                mgr.start(eq)
            }
            mgr?.setBassRestore(db)
        }.onFailure { Log.w("EpicenterActivity", "bass restore apply failed", it) }
    }

    private fun bindTuneListeners() {
        for ((id, spec) in tuneSliders) {
            val slider = findViewById<Slider>(id) ?: continue
            slider.addOnChangeListener { _, v, fromUser ->
                if (!fromUser || syncing) return@addOnChangeListener
                findViewById<TextView>(spec.valueViewId)?.text = "%.0f".format(v)
                save(spec.setter(v, Epicenter.settings))
            }
        }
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
