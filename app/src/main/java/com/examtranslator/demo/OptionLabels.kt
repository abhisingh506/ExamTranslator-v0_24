package com.examtranslator.demo

/**
 * v0.17 — option letters of a multiple-choice question ("A", "B", "C", "D") and the word "Answer".
 *
 * The exam audio reads a letter on its own, with a pause before and after it. Vosk has no word for a spoken
 * letter and writes the nearest word: A -> "a" / "he", B -> "be", C -> "see", D -> "d" / "da", and "Answer" often
 * as "unser" (session #63). In one long sentence these were translated as words ("be allowed in pocket" ->
 * "जेब में अनुमति दी जाए"). Now that every pause ends a piece (PauseCutter), a letter arrives as a piece of exactly
 * ONE short word — that is what this recognises. The letter is not translated: it is put in front of the option
 * that follows ("B: allowed in pocket" -> "B. जेब में अनुमति है").
 *
 * Weak forms that are also everyday noise words ("a", "he", "the") need a clear recognition; "the" counts as D
 * only directly after a C or after "Answer".
 *
 * v0.18 (session #64):
 *  - the pause after a letter is sometimes shorter than the cut (0.12–0.15 s), so the letter stays glued to its
 *    option ("a driving straight", "he only parking") or to the end of the question ("… manage risk by a").
 *    [split] finds it by the word times: a spoken letter is 0.36–0.39 s long with a gap next to it, an article
 *    "a" / "the" is 0.03–0.15 s with no gap at all (measured on the session #64 recording);
 *  - "A" was once written as "be" with a low confidence (0.42; a real B is 0.82 every time). A weak "be" where
 *    an A is due — first letter after a question — is A;
 *  - after "Answer" the next short word is always a letter: "the" there is D (it was dropped as noise).
 */
object OptionLabels {
    const val ANSWER = "Answer"
    private val ANSWER_WORDS = setOf("answer", "answers", "unser", "anser", "ansa")
    private val STRONG = mapOf(
        "be" to "B", "b" to "B", "bee" to "B",
        "see" to "C", "c" to "C", "sea" to "C",
        "d" to "D", "dee" to "D", "da" to "D", "de" to "D"
    )
    private val WEAK_A = setOf("a", "he", "hey", "ay", "eh", "hay")
    const val MAX_MS = 900L             // a spoken letter is 0.3–0.6 s
    const val STRONG_CONF = 0.30
    const val WEAK_CONF = 0.45
    const val AFTER_C_MS = 30_000L

    /**
     * [durMs] = length of the piece; [prev] = the label before this one and how long ago it was.
     * Returns "A" / "B" / "C" / "D" / [ANSWER], or null when the piece is normal text.
     */
    fun detect(words: List<AsrFilter.Word>, durMs: Long, prev: String?, prevAgeMs: Long, answerPending: Boolean = false): String? {
        if (words.size != 1 || durMs > MAX_MS) return null
        return letterOf(words[0], prev, prevAgeMs, answerPending)
    }

    /**
     * The label one word stands for, or null. [prev] = last label ("A".."D", or [ANSWER] after a whole
     * "Answer X" line), [answerPending] = "Answer" was just heard and its letter is still missing.
     */
    private fun letterOf(word: AsrFilter.Word, prev: String?, prevAgeMs: Long, answerPending: Boolean): String? {
        val w = word.text.lowercase().trim()
        val conf = word.conf
        if (w in ANSWER_WORDS) return if (conf >= STRONG_CONF) ANSWER else null
        STRONG[w]?.let { letter ->
            if (conf < STRONG_CONF) return null
            // a weak "be" where an A is due (first letter after a question): the speaker said "A"
            val aDue = !answerPending && (prev == null || prev == "D" || prev == ANSWER)
            return if (letter == "B" && conf < WEAK_B_CONF && aDue) "A" else letter
        }
        if (w in WEAK_A) return if (conf >= WEAK_CONF) "A" else null
        if (w == "the" && conf >= WEAK_CONF && (answerPending || (prev == "C" && prevAgeMs < AFTER_C_MS))) return "D"
        return null
    }

    const val WEAK_B_CONF = 0.70       // a real "be" = B is 0.82 every time; the misheard A was 0.42 (phone) / 0.60 (replay)
    const val GLUED_MIN_LEN = 0.25      // seconds: a spoken letter is 0.36–0.39 s, an article "a" 0.03–0.15 s
    const val GLUED_MIN_GAP = 0.10      // seconds of silence between the letter and the word next to it

    /** A piece of several words with a letter glued to its start or end: [before] + [label] + [after]. */
    class Split(val before: List<AsrFilter.Word>, val label: String, val after: List<AsrFilter.Word>)

    /**
     * Looks for a spoken letter at the START ("a | driving straight") or at the END ("… manage risk by | a") of
     * a piece of two or more words, using the word times. Returns null when there is none (or no word times).
     */
    fun split(words: List<AsrFilter.Word>, prev: String?, prevAgeMs: Long, answerPending: Boolean = false): Split? {
        if (words.size < 2) return null
        // After "Answer" the next word is always the letter, glued or not (session #66: "Answer" + "see it" +
        // "eighty seven meters" became "Answer: See it."). In a piece of two words the second one is a scrap of
        // the option that follows ("it" = the start of "eighty") and is left out.
        if (answerPending) {
            val l = letterOf(words[0], prev, prevAgeMs, true)
            if (l != null && l != ANSWER) return Split(emptyList(), l, if (words.size == 2) emptyList() else words.drop(1))
        }
        fun timed(w: AsrFilter.Word) = w.start >= 0 && w.end > w.start
        val first = words[0]; val second = words[1]
        if (timed(first) && timed(second) && first.end - first.start >= GLUED_MIN_LEN && second.start - first.end >= GLUED_MIN_GAP) {
            val l = letterOf(first, prev, prevAgeMs, answerPending)
            if (l != null && l != ANSWER) return Split(emptyList(), l, words.drop(1))
        }
        val last = words[words.size - 1]; val before = words[words.size - 2]
        if (timed(last) && timed(before) && last.end - last.start >= GLUED_MIN_LEN && last.start - before.end >= GLUED_MIN_GAP) {
            val l = letterOf(last, prev, prevAgeMs, false)
            if (l != null && l != ANSWER) return Split(words.dropLast(1), l, emptyList())
        }
        return null
    }

    /** "Answer" in the candidate's language (the letters stay A–D, as printed on the paper). */
    private val ANSWER_IN = mapOf(
        "hi" to "उत्तर", "ur" to "جواب", "ar" to "الإجابة", "ja" to "答え", "tl" to "Sagot", "ml" to "ഉത്തരം"
    )

    /** Label as it is shown in English: "A", "Answer", "Answer C". */
    fun english(label: String) = label

    /** Label as it is spoken / shown to the candidate: "A.", "उत्तर C." */
    fun spoken(label: String, lang: String): String {
        val ans = ANSWER_IN[lang] ?: ANSWER
        return when {
            label == ANSWER -> "$ans:"
            label.startsWith("$ANSWER ") -> "$ans ${label.removePrefix("$ANSWER ")}."
            else -> "$label."
        }
    }
}
