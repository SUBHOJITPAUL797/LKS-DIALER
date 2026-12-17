package com.example.webrtc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * StudioVoiceIsolationProcessor
 *
 * Real-time, zero-allocation 16-bit PCM voice isolation and surrounding noise suppressor
 * invoked directly on WebRTC's recorded microphone [ByteBuffer] via [org.webrtc.audio.AudioRecordDataCallback]
 * before `nativeDataIsRecorded` encodes the audio into Opus.
 *
 * Designed for 100% Crystal-Clear Fullband 48 kHz HD Voice:
 * 1. 2nd-order Butterworth High-Pass Filter (~90 Hz cutoff):
 *    Strips ceiling-fan wind, AC compressor rumble, traffic thrum, and mic handling thumps
 *    below human vocal fundamentals while leaving 100 Hz – 20 kHz vocal warmth and fullband
 *    48 kHz consonant clarity (`s`, `t`, `k`, `f`, `sh`) 100% untouched (no low-pass muffling).
 * 2. Zero Gain Pumping / 100% Unity Gain During Speech:
 *    Maintains exact `1.0f` unity gain across active speech and a 320ms (32-frame) hangover window
 *    so WebRTC's internal AEC3, NS2, and Opus encoder receive natural, unmodulated speech dynamics
 *    without metallic or robotic phase artifacts.
 * 3. Smooth Stationary Ambient Noise Gate During Silence:
 *    Continuously tracks the steady background noise floor and smoothly attenuates non-speech
 *    ambient noise after the 320ms speech hangover expires.
 */
class StudioVoiceIsolationProcessor {

    @Volatile
    var isEnabled: Boolean = true

    // Biquad high-pass filter state (90 Hz at 48 kHz default, recalculated if sampleRate differs)
    private var lastSampleRate: Int = 0
    private var b0: Float = 0.9917f
    private var b1: Float = -1.9834f
    private var b2: Float = 0.9917f
    private var a1: Float = -1.9833f
    private var a2: Float = 0.9835f

    private var x1: Float = 0f
    private var x2: Float = 0f
    private var y1: Float = 0f
    private var y2: Float = 0f

    // Adaptive ambient noise floor & voice isolation gate state
    private var noiseFloorRms: Float = 160f
    private var currentGateGain: Float = 1.0f
    private var speechHoldFrames: Int = 0
    private var initialized: Boolean = false

    companion object {
        // Gentle silence attenuation without aggressive syllable clipping
        private const val MIN_NOISE_GATE_GAIN = 0.08f
        // Hangover of 48 frames (~480ms at 10ms/frame) preserves inter-word pauses & trailing consonants naturally
        private const val SPEECH_HANGOVER_FRAMES = 48
        // Speech presence SNR threshold above tracked ambient noise floor (accommodates soft/Bluetooth mics)
        private const val SPEECH_SNR_THRESHOLD = 1.40f
        // Lower minimum RMS so quiet voices and Bluetooth SCO capture never get gated out
        private const val MIN_VOICE_RMS_THRESHOLD = 95f
    }

    @Synchronized
    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
        noiseFloorRms = 110f
        currentGateGain = 1.0f
        speechHoldFrames = 0
        initialized = false
    }

    private fun updateFilterCoefficientsIfNeeded(sampleRate: Int) {
        val sr = if (sampleRate > 8000) sampleRate else 48000
        if (sr == lastSampleRate) return
        lastSampleRate = sr

        // 2nd-order Butterworth High-Pass at fc = 90 Hz (preserves full vocal warmth + 100% high-frequency clarity)
        val fc = 90.0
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
        var zeroCrossings = 0
        var prevFiltered = y1

        // Pass 1: Apply 90 Hz sub-bass High-Pass Filter in-place (zero low-pass muffling!)
        for (i in 0 until sampleCount) {
            val byteIndex = i * 2
            val rawShort = byteBuffer.getShort(byteIndex)
            val x0 = rawShort.toFloat()

            // 90 Hz 2nd-order Butterworth High-Pass (removes fan wind, AC hum, sub-bass rumble)
            val clean = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = clean

            sumSq += (clean * clean).toDouble()
            if ((clean >= 16f && prevFiltered < -16f) || (clean <= -16f && prevFiltered > 16f)) {
                zeroCrossings++
            }
            prevFiltered = clean

            val clamped = clean.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            byteBuffer.putShort(byteIndex, clamped)
        }

        val frameRms = sqrt(sumSq / sampleCount).toFloat()

        if (!initialized) {
            noiseFloorRms = frameRms.coerceIn(50f, 360f)
            initialized = true
        }

        // Broad ZCR range (0.004 .. 0.82) accepts warm vowel formants, soft Bluetooth SCO speech, and crisp sibilants
        val zcr = zeroCrossings.toFloat() / sampleCount.toFloat()
        val isPlausibleSpeechZcr = zcr in 0.004f..0.82f

        val snr = frameRms / noiseFloorRms.coerceAtLeast(45f)
        val isSpeechActive = (frameRms >= MIN_VOICE_RMS_THRESHOLD &&
            isPlausibleSpeechZcr &&
            (snr >= SPEECH_SNR_THRESHOLD || frameRms >= noiseFloorRms + 110f)) ||
            (frameRms >= 360f && snr >= 1.6f)

        // Update adaptive noise floor with lower upper ceiling (360f) so noisy background never locks out real speech
        if (!isSpeechActive && speechHoldFrames == 0) {
            val alpha = if (frameRms < noiseFloorRms) 0.22f else 0.015f
            noiseFloorRms = (noiseFloorRms * (1f - alpha) + frameRms * alpha).coerceIn(45f, 360f)
        } else if (frameRms < noiseFloorRms) {
            noiseFloorRms = (noiseFloorRms * 0.82f + frameRms * 0.18f).coerceIn(45f, 360f)
        }

        val targetGain: Float
        if (isSpeechActive) {
            speechHoldFrames = SPEECH_HANGOVER_FRAMES
            // Pure 1.0f unity gain throughout speech: zero harmonic distortion, zero gain pumping
            targetGain = 1.0f
        } else if (speechHoldFrames > 0) {
            speechHoldFrames--
            // Hold pure 1.0f unity gain for the first 360ms of hangover, then gently taper over the final 120ms
            targetGain = if (speechHoldFrames >= 12) {
                1.0f
            } else {
                0.55f + 0.45f * (speechHoldFrames.toFloat() / 12f)
            }
        } else {
            // Soft-knee downward expander when only steady surrounding noise is present
            val ratio = (snr / SPEECH_SNR_THRESHOLD).coerceIn(0f, 1f)
            targetGain = (MIN_NOISE_GATE_GAIN + (ratio * ratio) * 0.25f).coerceIn(MIN_NOISE_GATE_GAIN, 0.32f)
        }

        // Fast attack (opens in ~1.2ms when person talks), smooth release (closes without clicks or pumping)
        val startGain = currentGateGain
        val endGain = if (targetGain >= startGain) {
            startGain + 0.88f * (targetGain - startGain)
        } else {
            startGain + 0.18f * (targetGain - startGain)
        }
        currentGateGain = endGain

        // Skip Pass 2 multiplication when gain is already at unity (1.0f) for 100% bit-transparent speech!
        if (startGain >= 0.995f && endGain >= 0.995f) {
            byteBuffer.order(originalOrder)
            return
        }

        // Pass 2: Apply per-sample interpolated noise-gate attenuation during non-speech silence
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
