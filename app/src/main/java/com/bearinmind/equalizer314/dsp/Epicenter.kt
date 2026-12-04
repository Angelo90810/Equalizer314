package com.bearinmind.equalizer314.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tan

/**
 * Epicenter-style bass restoration, modelled on AudioControl's Epicenter (US patent 4,698,842 and the Concert Series
 * manual):
 *  - L+R is band-passed to 55-120 Hz with a slope that favours the lower end (the "weighted filter"), where the
 *    second harmonics of the bass that mastering removed still live;
 *  - a demodulator flips the polarity of that band on every other cycle (a flip-flop clocked by its zero crossings),
 *    which puts a component at half the frequency, i.e. the missing fundamental, one octave down;
 *  - a voice detector holds the effect off when the program is mono-like (speech: L-R much smaller than L+R);
 *  - the restored bass goes through Para-Bass (Sweep 27-63 Hz, Width 30-250 Hz), the PFM subsonic filter and the
 *    Bass Output limiter, then the dash knob (Intensity) sets how much is added back to both channels.
 *
 * Interleaved stereo float, in place, on the capture thread. Settings are read from [settings] once per block.
 */
class Epicenter(private val sampleRate: Int) {

    data class Settings(
        val enabled: Boolean = false,
        /** Dash knob, 0..1. */
        val intensity: Float = 0.5f,
        /** Para-Bass Sweep: centre of the restored bass, 27..63 Hz (factory 40). */
        val sweepHz: Float = 40f,
        /** Para-Bass Width: bandwidth of the restored bass, 30..250 Hz (factory "Wide"). */
        val widthHz: Float = 250f,
        /** Bass Output Control jumper: 0 = 2.5 V, 1 = 5 V (factory), 2 = 7.5 V, 3 = 10 V. */
        val outputLevel: Int = 1,
        /** PFM subsonic filter on the restored bass, one of [PFM_STEPS] (factory 33 Hz). */
        val pfmHz: Float = 33f,
        /** Patent's voice detector: no restoration while the program is speech-like (mono). */
        val voiceGuard: Boolean = true,
    )

    companion object {
        const val SWEEP_MIN = 27f
        const val SWEEP_MAX = 63f
        const val WIDTH_MIN = 30f
        const val WIDTH_MAX = 250f
        val PFM_STEPS = floatArrayOf(25f, 30f, 33f, 35f, 40f, 45f)
        /** Peak ceiling of the restored bass per Bass Output setting (2.5 / 5 / 7.5 / 10 V of a 10 V full scale). */
        val OUTPUT_CEILINGS = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f)
        /** Restored-bass gain at full Intensity (+18 dB). */
        private const val MAX_GAIN = 8f
        /** Voice when L-R stays this far below L+R (-18 dB). */
        private const val VOICE_RATIO = 0.125f
        /** Output safety ceiling; the added bass must not clip the media stream. */
        private const val OUT_CEILING = 0.98f

        /** Shared by the UI and the capture thread (same process); the engine picks a new value up on its next block. */
        @Volatile var settings = Settings()

        /** Restored-bass peak of the last block (after gating), for the meter. */
        @Volatile var activity = 0f
            private set

        /** Peak of the 55-120 Hz harmonics the restoration listens to, last block, for the meter. */
        @Volatile var inputLevel = 0f
            private set
    }

    /** Direct-form-II-transposed biquad, mono, double state. */
    private class Biquad {
        private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0
        private var a1 = 0.0; private var a2 = 0.0
        private var z1 = 0.0; private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() { z1 = 0.0; z2 = 0.0 }

        private fun set(nb0: Double, nb1: Double, nb2: Double, na0: Double, na1: Double, na2: Double) {
            b0 = nb0 / na0; b1 = nb1 / na0; b2 = nb2 / na0; a1 = na1 / na0; a2 = na2 / na0
        }

        // RBJ cookbook.
        fun lowPass(fs: Int, f: Double, q: Double) {
            val w = 2 * PI * f / fs; val c = cos(w); val al = sin(w) / (2 * q)
            set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al)
        }

        fun highPass(fs: Int, f: Double, q: Double) {
            val w = 2 * PI * f / fs; val c = cos(w); val al = sin(w) / (2 * q)
            set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al)
        }

        /** Band-pass with 0 dB at the centre. */
        fun bandPass(fs: Int, f: Double, q: Double) {
            val w = 2 * PI * f / fs; val c = cos(w); val al = sin(w) / (2 * q)
            set(al, 0.0, -al, 1 + al, -2 * c, 1 - al)
        }

        /** First-order low-pass (b2 = a2 = 0, bilinear). */
        fun lowPass1(fs: Int, f: Double) {
            val k = tan(PI * f / fs)
            set(k, k, 0.0, k + 1, k - 1, 0.0)
        }
    }

    private val fs = sampleRate

    // Detection: 55-120 Hz, weighted toward the low end.
    private val detHp1 = Biquad().apply { highPass(fs, 55.0, 0.707) }
    private val detHp2 = Biquad().apply { highPass(fs, 55.0, 0.707) }
    private val detLp = Biquad().apply { lowPass(fs, 120.0, 0.707) }
    private val detSlope = Biquad().apply { lowPass1(fs, 70.0) }

    // Voice detector inputs: HF noise is filtered out first so voice over noise still reads as voice.
    private val midLp = Biquad().apply { lowPass(fs, 2000.0, 0.707) }
    private val sideLp = Biquad().apply { lowPass(fs, 2000.0, 0.707) }

    // Restored path.
    private val paraBass = Biquad()
    private val cleanLp = Biquad().apply { lowPass(fs, 100.0, 0.707) }
    private val pfm1 = Biquad()
    private val pfm2 = Biquad()

    private var applied: Settings? = null
    private var ceiling = 0.5

    // Demodulator.
    private var bandEnv = 0.0
    private var armed = false
    private var polarity = 1.0

    // Envelopes and gains.
    private var midEnv = 0.0
    private var sideEnv = 0.0
    private var gate = 0.0
    private var limEnv = 0.0
    private var outEnv = 0.0
    private var wet = 0.0
    private var act = 0.0

    private fun coef(ms: Double) = exp(-1.0 / (fs * ms / 1000.0))
    private val bandAtt = coef(1.0); private val bandRel = coef(60.0)
    private val vdAtt = coef(80.0); private val vdRel = coef(300.0)
    private val gateUp = coef(40.0); private val gateDown = coef(150.0)
    private val limAtt = coef(2.0); private val limRel = coef(150.0)
    private val outRel = coef(120.0)
    private val wetStep = 1.0 / (fs * 0.03)

    private fun apply(s: Settings) {
        val sweep = s.sweepHz.coerceIn(SWEEP_MIN, SWEEP_MAX).toDouble()
        val width = s.widthHz.coerceIn(WIDTH_MIN, WIDTH_MAX).toDouble()
        paraBass.bandPass(fs, sweep, (sweep / width).coerceAtLeast(0.1))
        val pfm = s.pfmHz.coerceIn(PFM_STEPS.first(), PFM_STEPS.last()).toDouble()
        // 4th-order Butterworth = two 2nd-order sections at Q 0.541 / 1.307.
        pfm1.highPass(fs, pfm, 0.5412)
        pfm2.highPass(fs, pfm, 1.3066)
        ceiling = OUTPUT_CEILINGS[s.outputLevel.coerceIn(0, OUTPUT_CEILINGS.size - 1)].toDouble()
        applied = s
    }

    fun reset() {
        listOf(detHp1, detHp2, detLp, detSlope, midLp, sideLp, paraBass, cleanLp, pfm1, pfm2).forEach { it.reset() }
        bandEnv = 0.0; armed = false; polarity = 1.0
        midEnv = 0.0; sideEnv = 0.0; gate = 0.0; limEnv = 0.0; outEnv = 0.0; act = 0.0
        activity = 0f
        inputLevel = 0f
    }

    fun process(buf: FloatArray, frames: Int) {
        val s = settings
        if (s !== applied) apply(s)
        if (!s.enabled && wet == 0.0) {
            if (act != 0.0) { act = 0.0; activity = 0f; inputLevel = 0f }
            return
        }
        val target = if (s.enabled) 1.0 else 0.0
        val gain = MAX_GAIN * s.intensity.coerceIn(0f, 1f).toDouble()
        val ceil = ceiling
        var peakAct = 0.0
        var peakIn = 0.0

        for (i in 0 until frames) {
            val l = buf[2 * i].toDouble()
            val r = buf[2 * i + 1].toDouble()
            val mid = 0.5 * (l + r)

            // Weighted 55-120 Hz band: the second harmonics of the missing bass.
            val band = detSlope.process(detLp.process(detHp2.process(detHp1.process(mid))))

            // Demodulator: polarity flips at every rising zero crossing, so it changes every other cycle and the
            // product carries half the band's frequency. Hysteresis keeps noise from clocking the flip-flop.
            val a = abs(band)
            if (a > peakIn) peakIn = a
            bandEnv = if (a > bandEnv) bandAtt * bandEnv + (1 - bandAtt) * a else bandRel * bandEnv + (1 - bandRel) * a
            val th = 0.1 * bandEnv + 1e-6
            if (band < -th) armed = true
            else if (armed && band > th) { polarity = -polarity; armed = false }
            val sub = band * polarity

            // Voice detector: music is stereo (L-R comparable to L+R), speech is mono.
            if (s.voiceGuard) {
                val m = abs(midLp.process(mid))
                val d = abs(sideLp.process(0.5 * (l - r)))
                midEnv = if (m > midEnv) vdAtt * midEnv + (1 - vdAtt) * m else vdRel * midEnv + (1 - vdRel) * m
                sideEnv = if (d > sideEnv) vdAtt * sideEnv + (1 - vdAtt) * d else vdRel * sideEnv + (1 - vdRel) * d
            }
            val music = !s.voiceGuard || midEnv < 1e-5 || sideEnv > VOICE_RATIO * midEnv
            gate = if (music) gateUp * gate + (1 - gateUp) else gateDown * gate

            // Para-Bass, clean-up of the flip-flop's upper products, PFM subsonic, then the dash knob.
            var restored = pfm2.process(pfm1.process(cleanLp.process(paraBass.process(sub)))) * gain

            // Bass Output Control: holds the restored bass under its ceiling ("restraining destructive bursts").
            val ra = abs(restored)
            limEnv = if (ra > limEnv) limAtt * limEnv + (1 - limAtt) * ra else limRel * limEnv + (1 - limRel) * ra
            if (limEnv > ceil) restored *= ceil / limEnv
            if (restored > ceil) restored = ceil else if (restored < -ceil) restored = -ceil

            if (wet < target) wet = (wet + wetStep).coerceAtMost(target)
            else if (wet > target) wet = (wet - wetStep).coerceAtLeast(target)
            restored *= gate * wet
            val ar = abs(restored)
            if (ar > peakAct) peakAct = ar

            var outL = l + restored
            var outR = r + restored
            // Output safety limiter: instant attack, smooth release; never lets the sum clip.
            val peak = maxOf(abs(outL), abs(outR))
            outEnv = if (peak > outEnv) peak else outRel * outEnv + (1 - outRel) * peak
            if (outEnv > OUT_CEILING) {
                val g = OUT_CEILING / outEnv
                outL *= g; outR *= g
            }
            buf[2 * i] = outL.toFloat()
            buf[2 * i + 1] = outR.toFloat()
        }
        act = peakAct
        activity = peakAct.toFloat()
        inputLevel = peakIn.toFloat()
    }
}