package com.examtranslator.demo

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * v0.17 — finds the short pauses of the speaker, so a sentence can be ended there instead of waiting for
 * Vosk's own end-of-sentence rule (0.5–1.0 s of silence).
 *
 * Session #63: the test machine reads "question · A · option · B · option · C · option · D · option" with pauses
 * of only 0.32–0.6 s. Vosk never saw a long enough silence, so one "sentence" was 13–18 s long: the candidate
 * heard the translation up to 19 s after the question started, and the option letters were glued into the text
 * ("… theory test be completing lessons one and to see completing …").
 *
 * [feed] gets every 100 ms block that goes to Vosk and looks at 20 ms frames. A frame is quiet when it is
 * [relDb] below the recent speech level (which follows loud frames at once and falls 1 dB per second), so it
 * works at any input volume. When [pauseMs] of quiet follow at least [minSpeechMs] of sound, feed() returns
 * true ONCE: the caller then gives Vosk a second of the same quiet audio ([quietBlock]), which makes Vosk end
 * the sentence by its own rule — that keeps Vosk's speaker adaptation, unlike a reset (tested on the session #63
 * recording: every letter and every option became its own, correctly recognised piece).
 *
 * Not thread-safe (capture thread only).
 */
class PauseCutter(sampleRate: Int = 16000, var pauseMs: Int = 280, private val relDb: Double = 25.0, private val minSpeechMs: Int = 60) {
    private val frame = sampleRate / 50                 // 20 ms
    private var speechDb = -90.0
    private var quietMs = 0
    private var speechMs = 0
    private var fired = false

    /** The last block that was quiet from start to end (real room / card noise). Zeros until one was seen. */
    val quietBlock = ShortArray(sampleRate / 10)
    var hasQuietBlock = false; private set
    val level get() = speechDb

    /** Sound was heard within the last 0.3 s (somebody is speaking right now). */
    val inSpeech get() = quietMs < 300

    /** Returns true when a pause has just become long enough (once per pause). */
    fun feed(pcm: ShortArray, n: Int): Boolean {
        if (pauseMs <= 0) return false
        var cut = false
        var allQuiet = true
        var i = 0
        while (i + frame <= n) {
            var sum = 0.0
            for (k in i until i + frame) { val v = pcm[k].toDouble(); sum += v * v }
            val db = 20 * log10(sqrt(sum / frame + 1.0) / 32768.0)
            speechDb = max(db, speechDb - 0.02)
            val thr = max(speechDb - relDb, -50.0)
            if (db < thr) {
                quietMs += 20
                if (!fired && quietMs >= pauseMs && speechMs >= minSpeechMs) { cut = true; fired = true }
            } else {
                quietMs = 0; speechMs += 20; fired = false; allQuiet = false
            }
            i += frame
        }
        if (allQuiet && n == quietBlock.size) { System.arraycopy(pcm, 0, quietBlock, 0, n); hasQuietBlock = true }
        if (cut) speechMs = 0
        return cut
    }

    /** Vosk ended a sentence by itself: the sound heard so far belongs to it. */
    fun sentenceEnded() { speechMs = 0 }
}
