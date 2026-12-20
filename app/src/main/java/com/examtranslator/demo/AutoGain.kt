package com.examtranslator.demo

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v0.11 — software gain in front of Vosk (replaces the v0.8 auto-gain).
 *
 * The old gain adapted on every 100 ms block above -55 dB, so in pauses (desktop hiss, -40..-50 dB) it climbed
 * towards 8x and the first word after every pause was hard-clipped (distorted) before Vosk heard it.
 * Now:
 *  - the gain only adapts while there is speech (adaptive noise floor + 12 dB), slowly up (~3 s), faster down;
 *  - it is limited per block so the output peak stays below -1 dBFS -> the software never clips;
 *  - the gain is ramped across the block, so there are no clicks when it changes.
 * It also measures the RAW input: speech level and clipped samples (clipping that happened before the phone,
 * i.e. desktop volume too high for the sound card's mic input) — sent per sentence to the admin panel.
 *
 * v0.14 — a high-pass filter (2nd order, 90 Hz) runs first. The sound card's PINK port is a mic input: it adds a
 * DC offset (mic bias) and picks up 50/60 Hz mains hum from the aux cable. Both sit below speech, but they eat
 * headroom, lift the measured level (so the noise floor / speech detection is wrong) and reach Vosk as rumble.
 * Clipping is still counted on the raw samples, before the filter.
 */
class AutoGain(
    private val targetDb: Double = -22.0,
    private val maxGain: Double = 8.0,
    sampleRate: Int = 16000,
    highPassHz: Double = 90.0
) {
    // RBJ biquad high-pass, Q = 0.707 (Butterworth), direct form I
    private val b0: Double; private val b1: Double; private val b2: Double
    private val a1: Double; private val a2: Double
    private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
    private var work = DoubleArray(0)

    init {
        val w0 = 2 * Math.PI * highPassHz / sampleRate
        val cosW = Math.cos(w0)
        val alpha = Math.sin(w0) / (2 * 0.7071)
        val a0 = 1 + alpha
        b0 = (1 + cosW) / 2 / a0; b1 = -(1 + cosW) / a0; b2 = (1 + cosW) / 2 / a0
        a1 = -2 * cosW / a0; a2 = (1 - alpha) / a0
    }

    var gain = 1.0; private set
    var floorDb = -60.0; private set

    /** Result for the last block. */
    var rmsDb = -90.0; private set
    var isSpeech = false; private set
    var clipped = 0; private set          // raw samples at (or within 0.2% of) full scale

    fun process(input: ShortArray, out: ShortArray, n: Int) {
        if (work.size < n) work = DoubleArray(n)
        val f = work
        var sum = 0.0; var peak = 0.0; var clip = 0
        for (i in 0 until n) {
            val x = input[i].toDouble()
            if (abs(input[i].toInt()) >= CLIP_LEVEL) clip++          // raw input: clipped before the phone
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2    // high-pass: no DC, no hum
            x2 = x1; x1 = x; y2 = y1; y1 = y
            f[i] = y
            val a = abs(y)
            if (a > peak) peak = a
            sum += y * y
        }
        clipped = clip
        rmsDb = toDb(if (n > 0) sqrt(sum / n) else 0.0)

        // adaptive noise floor: follows quiet blocks at once, rises slowly (~0.2 dB/s)
        floorDb = if (rmsDb < floorDb) rmsDb else min(floorDb + 0.02, -20.0)
        // v0.24 (session #176, Xiaomi on a weak card: floor -67 dB, voice -51..-56 dB): the fixed -50 dB line made the
        // phone treat ALL of it as silence — gain stayed 1.0x and short real phrases ("overtaking", "interior lights")
        // were dropped as "no real signal". The line is now -62 dB; with a normal input floor+12 dB decides as before.
        isSpeech = rmsDb > max(floorDb + 12, -62.0)

        val prev = gain
        var g = gain
        if (isSpeech) {
            val wanted = 10.0.pow((targetDb - rmsDb) / 20).coerceIn(1.0, maxGain)
            g = if (wanted < g) g * 0.7 + wanted * 0.3 else g * 0.97 + wanted * 0.03
        }
        val limit = max(1.0, LIMIT_PEAK / max(peak, 1.0)) // never push this block's peak above -1 dBFS
        g = min(g, limit)
        gain = g

        // ramp prev -> g across the block; start no higher than the limit
        val start = min(prev, limit)
        for (i in 0 until n) {
            val gi = start + (g - start) * i / n
            out[i] = (f[i] * gi).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    companion object {
        private const val CLIP_LEVEL = 32700
        private const val LIMIT_PEAK = 0.89 * 32767          // -1 dBFS
        fun toDb(v: Double) = 20 * log10(v.coerceAtLeast(1.0) / 32768.0)
    }
}
