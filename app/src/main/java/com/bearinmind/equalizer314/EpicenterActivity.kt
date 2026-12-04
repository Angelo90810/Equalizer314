package com.bearinmind.equalizer314

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.bearinmind.equalizer314.audio.BassAnalyzer
import com.bearinmind.equalizer314.audio.EqService
import com.bearinmind.equalizer314.dsp.Epicenter
import com.bearinmind.equalizer314.state.EqPreferencesManager
import com.bearinmind.equalizer314.ui.BassSpectrumView
import com.bearinmind.equalizer314.ui.BottomNavHelper
import com.bearinmind.equalizer314.ui.LimiterGrBarView
import com.bearinmind.equalizer314.ui.NavScreen
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

/** Epicenter tab: bass restorer on the session-0 DynamicsProcessing (dsp/Epicenter), screen after the reference app. */
class EpicenterActivity : AppCompatActivity() {

    private companion object { const val OWNER = "epicenter-tab"; const val REQ_RECORD = 314 }

    private lateinit var eqPrefs: EqPreferencesManager
    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var autoButton: MaterialButton
    private lateinit var octaveButton: MaterialButton
    private lateinit var generateButton: MaterialButton
    private lateinit var generateStatus: TextView
    private lateinit var statusText: TextView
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
            syncStatus()
        }
        override fun onServiceDisconnected(name: ComponentName?) { eqService = null }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            spectrum.push(BassAnalyzer.FREQS, BassAnalyzer.spectrumDb)
            // Same estimate as the Limiter tab: peak over the limiter threshold.
            val gr = if (eqPrefs.getLimiterEnabled()) (BassAnalyzer.peakDb - eqPrefs.getLimiterThreshold()).coerceAtLeast(0f) else 0f
            grBar.grDb = gr
            grValue.text = "%.1f dB".format(-gr + 0f)
            sampleRate.text = getString(R.string.epic_khz, fmtKhz(BassAnalyzer.sampleRateHz))
            val s = Epicenter.settings
            val sweep = Epicenter.effectiveSweep(s)
            // The marker shows the frequency being boosted (an octave below the note, or the note).
            spectrum.markerHz = if (s.enabled) Epicenter.targetHz(s, sweep) else 0f
            if (s.auto) {
                // AUTO moves the SWEEP slider to the tracked note.
                syncing = true
                sweepSlider.value = Math.round(sweep).toFloat().coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)
                syncing = false
                sweepValue.text = getString(R.string.epic_hz, Math.round(sweep))
            }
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
        generateButton = findViewById(R.id.epicGenerateButton)
        generateStatus = findViewById(R.id.epicGenerateStatus)
        statusText = findViewById(R.id.epicStatus)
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
            syncStatus()
        }

        masterSwitch.setOnCheckedChangeListener { _, on -> if (!syncing) save(Epicenter.settings.copy(enabled = on)) }
        autoButton.addOnCheckedChangeListener { _, on ->
            if (syncing) return@addOnCheckedChangeListener
            if (on && !hasRecordPermission()) requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_RECORD)
            if (!on) Epicenter.autoSweepHz = 0f
            save(Epicenter.settings.copy(auto = on))
        }
        generateButton.addOnCheckedChangeListener { _, on ->
            if (syncing) return@addOnCheckedChangeListener
            if (on) startGenerate() else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                com.bearinmind.equalizer314.audio.SubBassService.stop(this)
            }
        }
        octaveButton.addOnCheckedChangeListener { _, on ->
            if (!syncing) save(Epicenter.settings.copy(octaveDown = on))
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

    // ---- GERAR: record permission → Android's "start recording?" consent → SubBassService ----

    private val generateConsent = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            androidx.core.content.ContextCompat.startForegroundService(
                this,
                Intent(this, com.bearinmind.equalizer314.audio.SubBassService::class.java)
                    .setAction(com.bearinmind.equalizer314.audio.SubBassService.ACTION_START)
                    .putExtra(com.bearinmind.equalizer314.audio.SubBassService.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(com.bearinmind.equalizer314.audio.SubBassService.EXTRA_RESULT_DATA, data)
            )
        }
        syncGenerate()
    }

    private val generateRecordPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            BassAnalyzer.stop(OWNER); BassAnalyzer.start(OWNER)
            requestGenerateConsent()
        } else {
            android.widget.Toast.makeText(this, getString(R.string.epic_generate_needs_record), android.widget.Toast.LENGTH_LONG).show()
            syncGenerate()
        }
    }

    private val generateStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) = syncGenerate()
    }

    private fun startGenerate() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            android.widget.Toast.makeText(this, getString(R.string.epic_generate_needs_android_10), android.widget.Toast.LENGTH_LONG).show()
            syncGenerate()
            return
        }
        if (!hasRecordPermission()) generateRecordPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        else requestGenerateConsent()
    }

    private fun requestGenerateConsent() {
        val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java) ?: return syncGenerate()
        // Android 14+: preselect the whole device; a single-app share would capture nothing else.
        val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        try { generateConsent.launch(intent) } catch (_: Exception) { syncGenerate() }
    }

    private fun syncGenerate() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            generateButton.isEnabled = false
            return
        }
        val svc = com.bearinmind.equalizer314.audio.SubBassService
        syncing = true
        generateButton.isChecked = svc.isRunning
        syncing = false
        generateStatus.text = when (svc.status) {
            com.bearinmind.equalizer314.audio.SubBassService.Status.STARTING -> getString(R.string.epic_generate_starting)
            com.bearinmind.equalizer314.audio.SubBassService.Status.RUNNING -> getString(R.string.epic_generate_running)
            com.bearinmind.equalizer314.audio.SubBassService.Status.FAILED -> getString(
                R.string.epic_generate_stopped,
                getString(if (svc.lastError == "revoked") R.string.epic_generate_err_revoked else R.string.epic_generate_err_capture)
            )
            else -> ""
        }
        generateStatus.visibility = if (generateStatus.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun hasRecordPermission() =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD && hasRecordPermission()) {
            // The analyzer failed to open without the permission: reopen it, and let AUTO start tracking.
            BassAnalyzer.stop(OWNER); BassAnalyzer.start(OWNER)
            eqService?.dynamicsManager?.applyEpicenter()
        }
        syncStatus()
    }

    /** Saves and pushes to the live effect (curve + MBC bass band rewritten in place). */
    private fun save(s: Epicenter.Settings) {
        Epicenter.settings = s
        eqPrefs.saveEpicenter(s)
        eqService?.dynamicsManager?.applyEpicenter()
        applyEnabledLook(s)
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    /** AUTO dims SWEEP (it follows the note), like the reference dims its locked controls. */
    private fun applyEnabledLook(s: Epicenter.Settings) {
        sweepSlider.isEnabled = !s.auto
        findViewById<View>(R.id.epicSweepSliderLabel).alpha = if (s.auto) 0.5f else 1f
        sweepValue.alpha = if (s.auto) 0.7f else 1f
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
        octaveButton.isChecked = s.octaveDown
        sweepSlider.value = Math.round(s.sweepHz.coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX)).toFloat()
        wideSlider.value = Math.round(s.widePct.coerceIn(0f, 100f)).toFloat()
        levelSlider.value = Math.round(s.levelPct.coerceIn(0f, 100f)).toFloat()
        syncing = false
        sweepValue.text = getString(R.string.epic_hz, sweepSlider.value.toInt())
        wideValue.text = getString(R.string.epic_pct, wideSlider.value.toInt())
        levelValue.text = getString(R.string.epic_pct, levelSlider.value.toInt())
        applyEnabledLook(s)
        BottomNavHelper.updateStatus(this, eqPrefs)
        syncStatus()
    }

    private fun syncStatus() {
        val dm = eqService?.dynamicsManager
        statusText.text = when {
            !Epicenter.settings.enabled -> ""
            dm != null && !dm.isActive -> getString(R.string.epic_status_power_off)
            !hasRecordPermission() -> getString(R.string.epic_status_no_meter)
            eqPrefs.getMbcEnabled() -> getString(R.string.epic_status_compressor)
            else -> ""
        }
        statusText.visibility = if (statusText.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        syncAll()
        BottomNavHelper.setPowerFabInstant(this, eqPrefs.getPowerState())
        BottomNavHelper.updateHighlight(this, NavScreen.EPICENTER)
        BassAnalyzer.start(OWNER)
        handler.post(tick)
        androidx.core.content.ContextCompat.registerReceiver(
            this, generateStateReceiver,
            android.content.IntentFilter(com.bearinmind.equalizer314.audio.SubBassService.ACTION_STATE),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        syncGenerate()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
        BassAnalyzer.stop(OWNER)
        try { unregisterReceiver(generateStateReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        super.onDestroy()
    }
}
