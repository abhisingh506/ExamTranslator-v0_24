package com.examtranslator.demo

/**
 * v0.14 — removes words Vosk "hears" in noise, so they are not translated and spoken (the "extra words").
 *
 * Small Vosk models turn hiss, clicks and breath into short words: "the" is the classic one, also "huh", "a",
 * "i", "oh", "and". Before v0.14 every such result was translated and read to the candidate.
 *
 * Rules (per final Vosk result, using its per-word confidence):
 *  1. filler sounds ("huh", "uh", "um", "hmm" …) are removed anywhere;
 *  2. a first / last word with very low confidence is removed — or a low-confidence function word
 *     ("the", "a", "and" …), which is what noise at the edge of a sentence usually becomes;
 *  3. what is left is dropped completely when it is
 *       - a single function word on its own ("the"),
 *       - 1–2 words with low average confidence,
 *       - 1–2 words while the input level never rose above the noise floor ([speechMs] ≈ 0).
 * Real short answers ("yes", "no", "next", "two") are not function words and pass when heard clearly.
 *
 * v0.16 (session #60):
 *  - a sentence came out as "give way to the" — its last word had been thrown away by rule 2 because its
 *    confidence was under 0.35. Small models give real words a low confidence when the audio is not clean, and
 *    a sentence without its last word is worse than one unsure word. A normal (non-function) word at the edge is
 *    now only removed below [EDGE_DROP_CONF] = 0.15, and never from a sentence of [LONG_WORDS]+ words;
 *  - "no" and "this" were spoken ~5 s after any sound. That delay is Vosk's "nothing was said" timeout: its
 *    best guess for those 5 s was silence, and the word only appeared in the final clean-up pass. A 1–2 word
 *    result that Vosk needed [LATE_MS]+ to end is such a ghost word -> dropped (rule 4).
 * [Result.reason] says which rule fired; it goes to the debug log.
 */
object AsrFilter {

    /** [start] / [end] = seconds in the audio given to the recogniser (-1 = unknown). */
    data class Word(val text: String, val conf: Double, val start: Double = -1.0, val end: Double = -1.0)

    /** kept = text to translate (null = nothing left), removed = what was thrown away (for the debug line). */
    data class Result(val kept: String?, val removed: List<String>, val reason: String = "")

    private val FILLERS = setOf(
        "huh", "uh", "uhh", "um", "umm", "hmm", "hm", "mm", "mmm", "mhm", "ah", "ahh", "eh", "er", "erm", "[unk]", "<unk>"
    )

    /** Never a complete utterance on their own; typical noise output of small Vosk models. */
    private val NOISE_WORDS = setOf(
        "the", "a", "an", "and", "but", "of", "in", "it", "i", "oh", "he", "to", "is", "so", "or", "at", "on", "as", "be"
    )

    const val EDGE_DROP_CONF = 0.15          // any first/last word below this is noise (v0.14: 0.35 — cut real words)
    const val LONG_WORDS = 4                 // from this many words on, only function words are cut at the edges
    const val LATE_MS = 3500L                // Vosk ends a real sentence within ~2 s; later = its 5 s "nothing said" rule
    const val EDGE_NOISE_CONF = 0.60         // a first/last function word below this is noise
    const val SHORT_MIN_AVG_CONF = 0.55      // 1–2 word results need at least this average confidence
    const val EXPECTED_MIN_AVG_CONF = 0.20   // … but only this much for the option right after its letter
    const val SHORT_MIN_SPEECH_MS = 150L     // 1–2 word results need at least this much real signal

    /**
     * [speechMs] = how long the input was above the noise floor during this result.
     * [asrWaitMs] = time between the end of the last word and Vosk's final result (null = unknown).
     * [expected] = an option letter was just heard, so a short piece is exactly what should come now: it is only
     *   dropped when it is very unsure (v0.18 — session #65: "A" … "any time" (0.52) was dropped, so the candidate
     *   heard "A." and never option A).
     */
    fun clean(words: List<Word>, speechMs: Long, asrWaitMs: Long? = null, expected: Boolean = false): Result {
        val removed = mutableListOf<String>()
        val list = words.filter { w ->
            val keep = w.text.isNotBlank() && w.text.lowercase() !in FILLERS
            if (!keep && w.text.isNotBlank()) removed += w.text
            keep
        }.toMutableList()

        fun edgeNoise(w: Word): Boolean {
            val function = w.text.lowercase() in NOISE_WORDS
            if (function) return w.conf < EDGE_NOISE_CONF
            return list.size < LONG_WORDS && w.conf < EDGE_DROP_CONF
        }
        while (list.isNotEmpty() && edgeNoise(list.first())) removed += list.removeAt(0).text
        while (list.isNotEmpty() && edgeNoise(list.last())) removed += list.removeAt(list.size - 1).text

        if (list.isEmpty()) return Result(null, removed, if (removed.isEmpty()) "empty" else "only noise words")
        val short = list.size <= 2
        val avg = list.sumOf { it.conf } / list.size
        val reason = when {
            !short -> null
            list.all { it.text.lowercase() in NOISE_WORDS } -> "function word alone"
            avg < (if (expected) EXPECTED_MIN_AVG_CONF else SHORT_MIN_AVG_CONF) -> "short + unsure (avg conf %.2f)".format(avg)
            expected -> null
            speechMs < SHORT_MIN_SPEECH_MS -> "short + no real signal (${speechMs}ms)"
            asrWaitMs != null && asrWaitMs >= LATE_MS -> "ghost word: Vosk ended it ${asrWaitMs}ms after the sound"
            else -> null
        }
        if (reason != null) return Result(null, removed + list.map { it.text }, reason)
        return Result(list.joinToString(" ") { it.text }, removed, if (removed.isEmpty()) "" else "edge noise")
    }
}
