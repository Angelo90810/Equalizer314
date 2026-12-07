package com.bearinmind.equalizer314.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.bearinmind.equalizer314.EpicenterActivity
import com.bearinmind.equalizer314.R
import com.bearinmind.equalizer314.dsp.Epicenter
import kotlin.math.max
import kotlin.math.abs
import kotlin.math.pow
import com.bearinmind.equalizer314.dsp.SubSynth

/**
 * Epicenter generator: follows the bass note through [BassAnalyzer] (session-0 Visualizer: sees Spotify too, no
 * screen capture) and plays the generated sub-octave ([SubSynth]) on its own media stream, on top of the music.
 */
class SubSynthService : Service() {


    // Held note + slow level envelope, shared with the engine thread (the pause path clears them).
    @Volatile private var lastNoteHz = 0f
    @Volatile private var lastPhase = 0f
    @Volatile private var envAmp = 0f
    private var lastCallbackMs = 0L
    private var envFallMs = 1500.0
    private var noNoteMs = 0L
    private var noAcceptMs = 0L
    private var musicEnv = 0f
    private var lastAcceptAt = 0L


    companion object {
        private const val TAG = "SubSynth"
        private const val OWNER = "epicenter-generator"
        const val ACTION_STOP = "com.bearinmind.equalizer314.SUBSYNTH_STOP"
        /** Package-local broadcast when the service starts or stops. */
        const val ACTION_STATE = "com.bearinmind.equalizer314.SUBSYNTH_STATE"
        private const val CHANNEL_ID = "epicenter_generator_channel"
        private const val NOTIFICATION_ID = 33
        private const val CHUNK_FRAMES = 256
        private const val IDLE_PAUSE_MS = 3000

        @Volatile var running = false
            private set

        /** The generated sub's frequency (Hz) and current level (linear), for the spectrum's comparison view. */
        @Volatile var subHzNow = 0f
            private set
        @Volatile var subLevelNow = 0f
            private set

        /** Amplitude of the generated wave's fundamental, for the spectrum's "without sub" outline. */
        @Volatile var subFundAmp = 0f
            private set

        /** Ring of the last ~200 ms of generated samples, for the live waveform view (written by the engine). */
        val subWave = FloatArray(9600)
        /** Monotonic write counter (never wraps) — views use it to know how much of the ring is real. */
        @Volatile var subWaveWritten = 0L

        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, SubSynthService::class.java))

        fun stop(context: Context) = context.stopService(Intent(context, SubSynthService::class.java))
    }

    @Volatile private var active = false
    private var thread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Epicenter.settings = Epicenter.settings.copy(enabled = false)
            com.bearinmind.equalizer314.state.EqPreferencesManager(this).saveEpicenter(Epicenter.settings)
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        try {
            createChannel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "startForeground refused", e)
            stopSelf()
            return START_NOT_STICKY
        }
        active = true
        running = true
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
        val fs = (getSystemService(AudioManager::class.java)
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000).coerceIn(44100, 48000)
        val synth = SubSynth(fs)
        var lastLogged = ""

        /**
         * Level compensation: the Visualizer's waveform scales with the media volume (AS_PLAYED), so at a low phone
         * volume the note reads tiny and the generated sub would shrink with it. Divide by the stream's attenuation
         * (and the app's preamp) so the sub keeps the same loudness relative to FULL volume; the ceiling keeps the
         * result from clipping when the volume factor is small.
         */
        fun effAmp(noteAmp: Float): Float {
            var factor = 1f
            try {
                val am = getSystemService(android.media.AudioManager::class.java)
                if (am != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val device = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).let { outs ->
                        // API 33 added the AudioDeviceInfo overload; older builds take the device type (Int).
                        outs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                            ?: outs.firstOrNull { it.isSink && it.type != android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
                    }
                    if (device != null) {
                        // The Int overload is deprecated on API 33 but present everywhere; the AudioDeviceInfo
                        // overload resolves ambiguously under AGP 8.2.
                        @Suppress("DEPRECATION")
                        val db = am.getStreamVolumeDb(
                            android.media.AudioManager.STREAM_MUSIC,
                            am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC),
                            device.type,
                        )
                        factor = 10f.pow(db / 20f).coerceIn(0.03f, 1f)
                    }
                }
            } catch (_: Throwable) {}
            // Only the preamp that is LIVE on the effect counts: with the engine off, the Visualizer's level
            // already is the music's level, and the saved pref must not touch the sub.
            val preamp = 10f.pow(com.bearinmind.equalizer314.audio.DynamicsProcessingManager.preampLiveDb / 20f)
                .coerceIn(0.25f, 4f)
            return noteAmp / factor * preamp
        }
        /**
         * Sustain: the sub never waits for a fresh fit. The note is HELD across weak fits (between kicks) and the
         * level follows a slow envelope (instant rise, ~1.5 s fall), so it doesn't pump with every beat — the
         * "waiting for a note" status and the cut-outs both came from the 150 ms hold expiring on weak frames.
         * Manual mode generates at SWEEP unconditionally (only true silence lets it idle).
         */
        BassAnalyzer.onNote = setOnNote@{ hz, amp, phase ->
            if (Epicenter.soloGen) return@setOnNote // solo holds the generator; tracking resumes when it ends
            val s = Epicenter.settings
            // Live tuning from the SINTONIA FINA card, ADAPTIVE by frequency: the octave-up carries the
            // sensation on small drivers, and a deep sub (24-45 Hz) needs much more of it than a shallow one
            // (60-120 Hz, which small drivers already reproduce). HARM 2X sets the value at the deep end.
            // NOTE: this shadows nothing - the callback's `hz` below is the DETECTED note, used for accepting.
            val subHzLive = Epicenter.liveSubHz
            val adapt = (1.6f - subHzLive / 75f).coerceIn(0.15f, 1f)
            // Measured from the reference app's output (its dominant sub at 55 Hz):
            // h2 ~10.5%, h3 ~8.9%, h4 ~8.1% - warm, not a pure sine, "grave limpo".
            val h2 = 0.105f * adapt
            synth.harm = floatArrayOf(1f, h2, 0.089f * adapt, 0.081f)
            synth.ceiling = s.outCeiling.toDouble()
            envFallMs = s.envFallMs.toDouble()
            val now = android.os.SystemClock.uptimeMillis()
            val dtMs = (now - lastCallbackMs).coerceIn(0L, 200L)
            lastCallbackMs = now
            val accepted = hz > 0f && Epicenter.accepts(s, hz)
            if (accepted) { lastNoteHz = hz; lastPhase = phase; lastAcceptAt = now }
            // If the music's bass leaves the band (or the fit keeps reporting out-of-band content), the held note
            // must NOT drone forever: release it after ~2 s without an accepted note (AUTO). Manual mode holds.
            noAcceptMs = if (accepted || !s.auto) 0L else noAcceptMs + dtMs
            if (noAcceptMs > 2000L) lastNoteHz = 0f
            // Slow envelope: ~250 ms rise (the reference's sub swells smoothly; a fast re-strike each kick makes
            // the sub breathe), slow ~1.5 s fall between them.
            envAmp = if (amp > envAmp) envAmp + (amp - envAmp) * (1 - kotlin.math.exp(-dtMs / 250.0)).toFloat()
                     else envAmp * kotlin.math.exp(-dtMs / envFallMs).toFloat()
            // When the fit has NO note at all for ~0.8 s the music is paused (or genuinely silent): kill the
            // envelope HARD. Without this the volume compensation keeps inflating the residual forever and the
            // sub drones on after the pause (a tiny env x a big compensation factor never reaches zero).
            noNoteMs = if (amp <= 0f) noNoteMs + dtMs else 0L
            if (noNoteMs > 800L) envAmp = 0f
            if (!s.subGenerator) {
                // The epicenter core is the BASS RESTORE (the music's own bass through the effect engine) -
                // no generated tone unless the SUB-HARMONIC extra is explicitly on. The note tracker still
                // runs: AUTO and the spectrum marker ride on the music's detected note.
                Epicenter.liveSubHz = 0f
                Epicenter.liveNoteHz = if (s.auto) lastNoteHz else 0f
                BassAnalyzer.excludeHz = 0f
            } else if (lastNoteHz > 0f || !s.auto) {
                val note = if (s.auto) lastNoteHz else 0f
                val sub = if (s.auto) Epicenter.generationHz(s, note)
                          else Epicenter.subHz(s.sweepHz, s.octaveDown)
                // The PATENT circuit (US 4,698,842): the divider's output amplitude IS the filtered bass
                // envelope of the music - the sub is the music's own bass waveform at half frequency, not a
                // steady tone. LEVEL is the remix amount (the dash knob). No music bass = no output.
                val remix = s.levelPct.coerceIn(0f, 100f) / 100f * 2.5f
                val captured = 10.0.pow(BassAnalyzer.peakDb / 20.0).toFloat()
                val musicPeakNow = (captured - 0.7f * synth.level.toFloat()).coerceAtLeast(0.05f)
                musicEnv = if (musicPeakNow > musicEnv) musicEnv + (musicPeakNow - musicEnv) * (1 - kotlin.math.exp(-dtMs / 300.0)).toFloat()
                           else musicEnv * kotlin.math.exp(-dtMs / 2000.0).toFloat()
                val headroom = (0.98f - musicEnv).coerceAtLeast(0.25f)
                val targetAmp = (envAmp * remix * (if (s.auto) 1f else max(1f, 10.0.pow(BassAnalyzer.peakDb / 20.0).toFloat() / envAmp.coerceAtLeast(0.02f))))
                    .coerceAtMost(s.subAmpMax).coerceAtMost(headroom)
                synth.setTarget(sub, targetAmp, if (s.auto) lastPhase else 0f)
                // In phone mode the generated sine sits on the note itself, so it can't be excluded from tracking —
                // the fit then reads note + sub (their amplitudes add up; the ceiling handles the peaks).
                BassAnalyzer.excludeHz = if (s.octaveDown && (s.auto || note > 0f)) sub else 0f
                Epicenter.liveNoteHz = if (s.auto) note else s.sweepHz
                Epicenter.liveSubHz = sub
            } else {
                if (synth.level < 1e-5) { BassAnalyzer.excludeHz = 0f; Epicenter.liveSubHz = 0f }
            }
            // One line per note change, at I level (MIUI's logger drops debug lines).
            val tag = "%.0f".format(hz)
            if (tag != lastLogged) { lastLogged = tag; Log.i(TAG, "note=$tag Hz amp=$amp accepted=$accepted sub=${"%.0f".format(if (Epicenter.liveSubHz > 0f) Epicenter.liveSubHz else 0f)}")}
        }
        BassAnalyzer.start(OWNER)
        thread = Thread({ runEngine(synth, fs) }, "EpicenterGenerator").also { it.start() }
        return START_NOT_STICKY
    }

    private fun runEngine(synth: SubSynth, fs: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var track: AudioTrack? = null
        var subLimiter: android.media.audiofx.DynamicsProcessing? = null
        try {
            val t = buildTrack(fs); track = t
            t.play()
            var lastSample = 0f
            // A DynamicsProcessing limiter ON THE SUB'S OWN SESSION: the EQ's limiter never sees this track,
            // so the generated wave was never limited - this one is, at the same threshold, and its gain
            // reduction is what the LIMITER GR meter shows.
            try {
                val thr = com.bearinmind.equalizer314.state.EqPreferencesManager(this).getLimiterThreshold()
                val dp = android.media.audiofx.DynamicsProcessing(t.audioSessionId)
                dp.setEnabled(true)
                val lim = android.media.audiofx.DynamicsProcessing.Limiter(
                    true, true, 0 /* link group */, 1f /* attack ms */, 60f /* release ms */, 10f /* ratio */,
                    thr, 0f /* post gain */)
                dp.setLimiterAllChannelsTo(lim)
                subLimiter = dp
                Log.i(TAG, "sub limiter on at %.0f dB (session %d)".format(thr, t.audioSessionId))
            } catch (e: Throwable) {
                Log.w(TAG, "sub limiter unavailable", e)
            }
            val out = FloatArray(CHUNK_FRAMES * 2)
            var silentFrames = 0
            var paused = false
            var announced = false
            while (active) {
                if (Epicenter.soloGen && !Epicenter.testTone) {
                    // Solo preview: the generated sub alone at a fixed audible level - at the note being followed,
                    // or the SWEEP when nothing was tracked yet. Works with the music paused.
                    val st = Epicenter.settings
                    val hz = if (Epicenter.liveSubHz > 0f) Epicenter.liveSubHz
                             else Epicenter.subHz(st.sweepHz, st.octaveDown)
                    synth.setTarget(hz, 0.45f)
                    Epicenter.liveSubHz = hz
                    silentFrames = 0
                    if (paused) { t.play(); paused = false }
                }
                if (Epicenter.testTone) {
                    // Diagnostic: a constant 90 Hz tone at -6 dBFS, independent of note tracking and pauses.
                    synth.setTarget(90f, 0.5f)
                    Epicenter.liveSubHz = 90f
                    if (paused) { t.play(); paused = false }
                    silentFrames = 0
                    if (!announced) { announced = true; Log.i(TAG, "test tone on, fs=$fs") }
                }
                synth.render(out, CHUNK_FRAMES)
                // Click watch: a continuous <=120 Hz wave moves < ~0.03/sample; anything bigger is a real pop.
                if (out[0] - lastSample > 0.15f || lastSample - out[0] > 0.15f ||
                    out[0].let { v -> var big = false; for (k in 1 until CHUNK_FRAMES) { val d = abs(out[2 * k] - out[2 * (k - 1)]); if (d > 0.15f) big = true }; big }) {
                    Log.i(TAG, "CLICK hz=${"%.1f".format(Epicenter.liveSubHz)} amp=${"%.2f".format(synth.level.toFloat())} silent=$silentFrames paused=$paused solo=${Epicenter.soloGen} test=${Epicenter.testTone}")
                }
                lastSample = out[2 * (CHUNK_FRAMES - 1)]
                for (k in 0 until CHUNK_FRAMES) {
                    subWave[(subWaveWritten % subWave.size).toInt()] = out[2 * k]
                    subWaveWritten++
                }
                subLevelNow = synth.level.toFloat()
                subHzNow = if (synth.level > 1e-5) Epicenter.liveSubHz else 0f
                subFundAmp = subLevelNow * synth.harm[0]
                if (synth.level < 1e-5) silentFrames += CHUNK_FRAMES else silentFrames = 0
                if (silentFrames > fs * IDLE_PAUSE_MS / 1000) {
                    // Nothing to play: stop the stream (no idle output keeping the audio HAL awake), poll for a note.
                    if (!paused) { t.pause(); t.flush(); paused = true; Epicenter.liveNoteHz = 0f; BassAnalyzer.excludeHz = 0f; lastNoteHz = 0f; envAmp = 0f }
                    Thread.sleep(20)
                    continue
                }
                if (paused) { t.play(); paused = false }
                t.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "generator stopped", e)
        } finally {
            try { subLimiter?.setEnabled(false); subLimiter?.release() } catch (_: Throwable) {}
            try { track?.stop() } catch (_: Throwable) {}
            track?.release()
        }
    }

    // Media stream; the session-0 EQ and limiter process it like any other app's audio.
    private fun buildTrack(fs: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(fs, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(fs)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            // PERFORMANCE_MODE_LOW_LATENCY gets clipped to the fast path's ~5 ms on many ROMs (the requested
            // buffer is ignored): every GC pause underruns and pops. Underrun-free beats latency for a sub track.
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(min * 4)
            .build()
    }

    override fun onDestroy() {
        active = false
        BassAnalyzer.onNote = null
        BassAnalyzer.excludeHz = 0f
        BassAnalyzer.stop(OWNER)
        thread?.join(1000)
        thread = null
        Epicenter.liveNoteHz = 0f
        Epicenter.liveSubHz = 0f
        subHzNow = 0f
        subLevelNow = 0f
        subFundAmp = 0f
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.epic_generator_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, EpicenterActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, SubSynthService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_epicenter)
            .setContentTitle(getString(R.string.epic_generator_notif))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .addAction(R.drawable.ic_nav_power, getString(R.string.turn_off), stop)
            .build()
    }
}
