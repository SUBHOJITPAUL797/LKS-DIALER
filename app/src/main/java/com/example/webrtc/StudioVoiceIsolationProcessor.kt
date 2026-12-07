package com.example.webrtc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * StudioVoiceIsolationProcessor
 *
 * Real-time, zero-allocation 16-bit PCM voice isolation and surrounding noise cancellation processor
 * invoked directly on WebRTC's recorded microphone [ByteBuffer] via [org.webrtc.audio.AudioRecordDataCallback]
 * before `nativeDataIsRecorded` encodes the audio into Opus.
 *
 * Pipeline stages:
 * 1. 2nd-order High-Pass IIR Filter (~115 Hz cutoff):
 *    Strips ceiling fan wind, AC compressor hum, traffic rumble, and microphone handling thumps
 *    below fundamental human voice pitch without thinning male or female vocal warmth.
 * 2. Gentle High-Frequency Hiss De-Esser (~7.2 kHz single-pole roll-off):
 *    Removes harsh high-frequency room hiss and electronic white noise while preserving consonant clarity.
 * 3. Adaptive Minimum-Statistics Ambient Noise Floor Estimator + Voice-Band Energy Ratio (VAD):
 *    Continuously tracks steady background noise (fans, street noise, room ambience) and distinguishes
 *    human vocal bursts (150 Hz – 3800 Hz formant energy & zero-crossing structure) from surrounding noise.
 * 4. Soft-Knee Downward Expander & Voice Isolation Gate with 160ms Hangover:
 *    - Opens in ~2ms when the user speaks so initial syllables are never clipped.
 *    - Holds open for 160ms (16 frames) after speech pauses so trailing consonants stay natural.
 *    - Attenuates surrounding background noise by up to -26 dB (~95% reduction) during non-speech
 *      using per-sample gain interpolation (zero clicks or robotic artifacts).
 */
class StudioVoiceIsolationProcessor {

    @Volatile
    var isEnabled: Boolean = true

    // Biquad high-pass filter state (115 Hz at 48 kHz default, recalculated if sampleRate differs)
    private var lastSampleRate: Int = 0
    private var b0: Float = 0.9894f
    private var b1: Float = -1.9788f
    private var b2: Float = 0.9894f
    private var a1: Float = -1.9787f
    private var a2: Float = 0.9789f

    private var x1: Float = 0f
    private var x2: Float = 0f
    private var y1: Float = 0f
    private var y2: Float = 0f

    // Single-pole low-pass state for 7.2 kHz hiss smoothing
    private var lpState: Float = 0f
    private var lpAlpha: Float = 0.62f

    // Adaptive ambient noise floor & voice isolation gate state
    private var noiseFloorRms: Float = 180f
    private var currentGateGain: Float = 1.0f
    private var speechHoldFrames: Int = 0
    private var initialized: Boolean = false

    companion object {
        // -26 dB floor (~5% residual) suppresses 95% of surrounding fan/ambient noise while avoiding "dead line" feel
        private const val MIN_NOISE_GATE_GAIN = 0.05f
        // Hangover of 16 frames (~160ms at 10ms/frame) prevents clipping quiet trailing syllables
        private const val SPEECH_HANGOVER_FRAMES = 16
        // Speech presence SNR threshold above tracked ambient noise floor
        private const val SPEECH_SNR_THRESHOLD = 2.15f
        // Absolute minimum RMS where voice activity can trigger in a quiet room
        private const val MIN_VOICE_RMS_THRESHOLD = 220f
    }

    @Synchronized
    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
        lpState = 0f
        noiseFloorRms = 180f
        currentGateGain = 1.0f
        speechHoldFrames = 0
        initialized = false
    }

    private fun updateFilterCoefficientsIfNeeded(sampleRate: Int) {
        val sr = if (sampleRate > 8000) sampleRate else 48000
        if (sr == lastSampleRate) return
        lastSampleRate = sr

        // 2nd-order Butterworth High-Pass at fc = 115 Hz
        val fc = 115.0
        val w0 = 2.0 * Math.PI * fc / sr
        val cosW0 = kotlin.math.cos(w0)
        val sinW0 = kotlin.math.sin(w0)
        val alpha = sinW0 / (2.0 * 0.70710678) // Q = 1/sqrt(2)

        val a0 = 1.0 + alpha
        b0 = (((1.0 + cosW0) / 2.0) / a0).toFloat()
        b1 = ((-(1.0 + cosW0)) / a0).toFloat()
        b2 = (((1.0 + cosW0) / 2.0) / a0).toFloat()
        a1 = ((-2.0 * cosW0) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()

        // Single-pole low-pass cutoff at ~7200 Hz (if sampleRate > 16000)
        lpAlpha = if (sr >= 32000) {
            val rc = 1.0 / (2.0 * Math.PI * 7200.0)
            val dt = 1.0 / sr
            (dt / (rc + dt)).toFloat().coerceIn(0.45f, 0.88f)
        } else {
            0.85f
        }
    }

    /**
     * Processes a 16-bit signed little-endian PCM [byteBuffer] in-place.
     */
    fun processInPlace(sampleRate: Int, channelCount: Int, byteBuffer: ByteBuffer) {
        if (!isEnabled) return
        val totalBytes = byteBuffer.capacity()
        if (totalBytes < 4) return

        updateFilterCoefficientsIfNeeded(sampleRate)
        val originalOrder = byteBuffer.order()
        byteBuffer.order(ByteOrder.LITTLE_ENDIAN)

        val sampleCount = totalBytes / 2
        var sumSq = 0.0
        var voiceBandDiffSq = 0.0
        var zeroCrossings = 0
        var prevFiltered = y1

        // Pass 1: Apply 115 Hz High-Pass + 7.2 kHz Hiss Filter in-place and measure voice-band energy & ZCR
        for (i in 0 until sampleCount) {
            val byteIndex = i * 2
            val rawShort = byteBuffer.getShort(byteIndex)
            val x0 = rawShort.toFloat()

            // 115 Hz 2nd-order Butterworth High-Pass (removes fan wind, AC hum, traffic rumble)
            val hp = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = hp

            // Gentle 7.2 kHz roll-off (removes high-frequency ambient hiss)
            lpState += lpAlpha * (hp - lpState)
            val clean = lpState

            sumSq += (clean * clean).toDouble()
            val diff = clean - prevFiltered
            voiceBandDiffSq += (diff * diff).toDouble()
            if ((clean >= 0f && prevFiltered < 0f) || (clean < 0f && prevFiltered >= 0f)) {
                zeroCrossings++
            }
            prevFiltered = clean

            val clamped = clean.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            byteBuffer.putShort(byteIndex, clamped)
        }

        val frameRms = sqrt(sumSq / sampleCount).toFloat()
        val diffRms = sqrt(voiceBandDiffSq / sampleCount).toFloat()

        if (!initialized) {
            noiseFloorRms = frameRms.coerceIn(90f, 650f)
            initialized = true
        }

        // Normalized zero-crossing rate (human voice typically sits between 0.02 and 0.38 at 48kHz)
        val zcr = zeroCrossings.toFloat() / sampleCount.toFloat()
        val isVoiceFrequencyProfile = zcr in 0.012f..0.42f && diffRms < frameRms * 1.45f

        val snr = frameRms / noiseFloorRms.coerceAtLeast(60f)
        val isSpeechActive = frameRms >= MIN_VOICE_RMS_THRESHOLD &&
            isVoiceFrequencyProfile &&
            (snr >= SPEECH_SNR_THRESHOLD || frameRms >= noiseFloorRms + 380f)

        // Update adaptive noise floor using asymmetric minimum-statistics tracking:
        // - Drops quickly when ambient noise quiets down
        // - Rises slowly only during non-speech steady background noise (clamped to <= 1200 RMS)
        if (!isSpeechActive) {
            val alpha = if (frameRms < noiseFloorRms) 0.18f else 0.025f
            noiseFloorRms = (noiseFloorRms * (1f - alpha) + frameRms * alpha).coerceIn(75f, 1200f)
        } else if (frameRms < noiseFloorRms) {
            noiseFloorRms = (noiseFloorRms * 0.85f + frameRms * 0.15f).coerceIn(75f, 1200f)
        }

        val targetGain: Float
        if (isSpeechActive) {
            speechHoldFrames = SPEECH_HANGOVER_FRAMES
            // Subtle clarity presence gain (up to 1.12x) when speech is well above noise floor
            targetGain = if (frameRms in 400f..9000f && snr >= 3.0f) 1.08f else 1.0f
        } else if (speechHoldFrames > 0) {
            speechHoldFrames--
            // Smooth taper during the last 6 frames of hangover
            targetGain = if (speechHoldFrames >= 6) 1.0f else {
                0.35f + 0.65f * (speechHoldFrames.toFloat() / 6f)
            }
        } else {
            // Soft-knee downward expander when only surrounding noise is present
            val ratio = (snr / SPEECH_SNR_THRESHOLD).coerceIn(0f, 1f)
            targetGain = (MIN_NOISE_GATE_GAIN + (ratio * ratio) * 0.30f).coerceIn(MIN_NOISE_GATE_GAIN, 0.35f)
        }

        // Fast attack (opens in ~2ms when person talks), smooth release (closes without clicks)
        val startGain = currentGateGain
        val endGain = if (targetGain > startGain) {
            startGain + 0.72f * (targetGain - startGain)
        } else {
            startGain + 0.28f * (targetGain - startGain)
        }
        currentGateGain = endGain

        // Pass 2: Apply per-sample interpolated voice isolation gain + soft limiter
        val gainStep = (endGain - startGain) / sampleCount.toFloat()
        var g = startGain
        for (i in 0 until sampleCount) {
            val byteIndex = i * 2
            val s = byteBuffer.getShort(byteIndex).toFloat() * g
            g += gainStep
            val out = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            byteBuffer.putShort(byteIndex, out)
        }

        byteBuffer.order(originalOrder)
    }
}
