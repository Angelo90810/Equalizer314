package com.bearinmind.equalizer314.audio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.bearinmind.equalizer314.R
import com.bearinmind.equalizer314.state.EqPreferencesManager

/**
 * Starts the app-audio capture ([VirtualSurroundService]) from a screen: the shared checks, the record permission,
 * then Android's "start recording?" consent; the service starts on consent. Construct it as a property of the
 * activity (it registers activity-result launchers). [onDone] gets true once the service was asked to start,
 * false when a check, the permission or the consent stopped it.
 */
class CaptureStarter(
    private val activity: ComponentActivity,
    private val needsAndroid10: Int,
    private val needsRecordPermission: Int,
    private val onDone: (started: Boolean) -> Unit,
) {
    private val consent = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val ok = result.resultCode == ComponentActivity.RESULT_OK && data != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (ok) {
            ContextCompat.startForegroundService(
                activity,
                Intent(activity, VirtualSurroundService::class.java)
                    .setAction(VirtualSurroundService.ACTION_START)
                    .putExtra(VirtualSurroundService.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(VirtualSurroundService.EXTRA_RESULT_DATA, data)
            )
        }
        onDone(ok)
    }

    private val recordPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestConsent() else {
            toast(activity.getString(needsRecordPermission))
            onDone(false)
        }
    }

    /** The checks every user of the capture shares; null when it can start. */
    fun problem(): Int? {
        val prefs = EqPreferencesManager(activity)
        return when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> needsAndroid10
            // Session mode keeps per-app DPs on the very sessions the capture mutes.
            prefs.getAudioRoutingMode() == 1 -> R.string.vs_needs_system_wide
            // Compatibility mode puts the EQ on each app's session too, the same clash.
            prefs.getOutputSessionCompatibility() -> R.string.vs_needs_no_compat
            else -> null
        }
    }

    fun start() {
        problem()?.let {
            toast(activity.getString(it))
            onDone(false)
            return
        }
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestConsent()
        }
    }

    private fun requestConsent() {
        val mpm = activity.getSystemService(android.media.projection.MediaProjectionManager::class.java)
        if (mpm == null) { onDone(false); return }
        // Android 14+: preselect the whole device; a single-app share would capture nothing else.
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        try {
            consent.launch(intent)
        } catch (_: Exception) {
            onDone(false)
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
