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
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.bearinmind.equalizer314.EpicenterActivity
import com.bearinmind.equalizer314.R
import com.bearinmind.equalizer314.dsp.Epicenter
import com.bearinmind.equalizer314.dsp.SubOctaveSynth

/**
 * Epicenter GERAR: captures the other apps' audio (AudioPlaybackCapture), generates the sub-octave of the bass note
 * ([SubOctaveSynth]) and plays ONLY that sub-bass on its own stream, on top of the untouched music. Nothing is muted;
 * the sub arrives a capture round-trip late (~50-80 ms). Apps that opt out of capture (Spotify, Chrome) get no sub.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class SubBassService : Service() {

    enum class Status { OFF, STARTING, RUNNING, FAILED }

    companion object {
        private const val TAG = "SubBass"
        const val ACTION_START = "com.bearinmind.equalizer314.SUB_START"
        const val ACTION_STOP = "com.bearinmind.equalizer314.SUB_STOP"
        /** Package-local broadcast on every [status] change. */
        const val ACTION_STATE = "com.bearinmind.equalizer314.SUB_STATE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "epicenter_generate_channel"
        private const val NOTIFICATION_ID = 32
        /** ~5 ms at 48 kHz: small blocks keep the added latency down. */
        private const val CHUNK_FRAMES = 256
        /** Pause the output after this much silent capture. */
        private const val IDLE_PAUSE_MS = 3000

        @Volatile var status = Status.OFF
            private set
        @Volatile var lastError: String? = null
            private set
        /** Peak of the generated sub, last block, for the UI. */
        @Volatile var subPeak = 0f
            private set

        val isRunning: Boolean get() = status == Status.STARTING || status == Status.RUNNING

        fun stop(context: Context) {
            if (isRunning) context.startService(Intent(context, SubBassService::class.java).setAction(ACTION_STOP))
        }
    }

    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var audioThread: Thread? = null
    private var sampleRate = 48000

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running) start(intent) else Unit
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        // Foreground first: Android 14+ only hands the projection to a running mediaProjection-type service.
        try {
            createChannel()
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground refused", e)
            fail("capture")
            return
        }
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        val mp = try {
            data?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra(EXTRA_RESULT_CODE, 0), it) }
        } catch (e: Exception) {
            Log.w(TAG, "getMediaProjection failed", e)
            null
        }
        if (mp == null) { fail("revoked"); return }
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (running) fail("revoked") }
        }, Handler(Looper.getMainLooper()))
        projection = mp
        lastError = null
        setStatus(Status.STARTING)
        sampleRate = (getSystemService(AudioManager::class.java)
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000).coerceIn(44100, 48000)
        running = true
        audioThread = Thread({ runEngine(mp) }, "EpicenterGenerate").also { it.start() }
    }

    private fun runEngine(mp: MediaProjection) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val synth = SubOctaveSynth(sampleRate)
        var rec: AudioRecord? = null
        var track: AudioTrack? = null
        try {
            val r = buildRecord(mp); rec = r; record = r
            val t = buildTrack(); track = t
            r.startRecording()
            t.play()
            Handler(Looper.getMainLooper()).post { setStatus(Status.RUNNING) }
            val buf = FloatArray(CHUNK_FRAMES * 2)
            val out = FloatArray(CHUNK_FRAMES * 2)
            var silentFrames = 0
            var paused = false
            while (running) {
                val n = r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n < 0) throw IllegalStateException("AudioRecord.read = $n")
                if (n == 0 || !running) continue
                val frames = n / 2
                var silent = true
                for (i in 0 until n) if (buf[i] > 1e-5f || buf[i] < -1e-5f) { silent = false; break }
                if (silent) silentFrames += frames else silentFrames = 0
                if (silentFrames > sampleRate * IDLE_PAUSE_MS / 1000) {
                    if (!paused) { t.pause(); t.flush(); synth.reset(); subPeak = 0f; paused = true }
                    continue
                }
                if (paused) { t.play(); paused = false }
                val s = Epicenter.settings
                synth.process(buf, out, frames, s, Epicenter.effectiveSweep(s))
                subPeak = synth.lastPeak
                t.write(out, 0, frames * 2, AudioTrack.WRITE_BLOCKING)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "engine stopped", e)
            if (running) Handler(Looper.getMainLooper()).post { fail("capture") }
        } finally {
            record = null
            try { rec?.stop() } catch (_: Throwable) {}
            rec?.release()
            try { track?.stop() } catch (_: Throwable) {}
            track?.release()
            subPeak = 0f
        }
    }

    private fun buildRecord(mp: MediaProjection): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            )
            .setBufferSizeInBytes(maxOf(min, CHUNK_FRAMES * 8 * 4))
            .build()
            .also { if (it.state != AudioRecord.STATE_INITIALIZED) { it.release(); throw IllegalStateException("AudioRecord not initialized") } }
    }

    // Media stream (the session-0 EQ and limiter process it too), never capturable, so it can't feed back.
    private fun buildTrack(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, CHUNK_FRAMES * 8 * 2))
            .build()
    }

    private fun fail(error: String) {
        lastError = error
        setStatus(Status.FAILED)
        stopSelf()
    }

    private fun setStatus(s: Status) {
        if (status == s) return
        status = s
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
    }

    override fun onDestroy() {
        running = false
        try { record?.stop() } catch (_: Throwable) {}
        audioThread?.join(1500)
        audioThread = null
        projection?.stop()
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (status != Status.FAILED) setStatus(Status.OFF) else sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.epic_generate_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, EpicenterActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, SubBassService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_epicenter)
            .setContentTitle(getString(R.string.epic_generate_notif))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .addAction(R.drawable.ic_nav_power, getString(R.string.turn_off), stop)
            .build()
    }
}
