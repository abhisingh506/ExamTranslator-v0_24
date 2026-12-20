package com.examtranslator.demo

/**
 * v0.14 — turns Vosk's raw output ("what is your name") into a normal sentence ("What is your name?")
 * before it is translated.
 *
 * Vosk gives lower-case words without punctuation. Translation models are trained on normal sentences; on
 * bare lower-case fragments they guess more and tend to add or repeat words. A capital first letter and
 * end punctuation give a clearly better translation, and the voice gets proper sentence intonation.
 *
 * A wrong "?" changes the meaning, so it is only added for clear question shapes ("what is…", "do you…",
 * "how many…"). Exam instructions like "do not open the booklet" or "when you finish, raise your hand" stay
 * statements.
 */
object TextPrep {

    private val WH = setOf("what", "why", "how", "when", "where", "who", "whom", "whose", "which")
    private val AUX = setOf(
        "is", "are", "am", "was", "were", "do", "does", "did", "can", "could", "will", "would",
        "shall", "should", "have", "has", "had", "may", "might"
    )
    private val SUBJECT = setOf("you", "we", "i", "they", "he", "she", "it", "there", "anyone", "anybody", "everyone")
    private val HOW_Q = setOf("many", "much", "long", "often", "old", "far", "big", "about")
    private val WHAT_Q = setOf("kind", "type", "time", "about", "else", "happens", "happened")
    private val I_FORMS = Regex("""(?<![\p{L}\p{N}'])i(?=('(m|ll|ve|d))?(?![\p{L}\p{N}]))""")
    private val END_PUNCT = setOf('.', '!', '?', ':', ';', ',')

    fun sentence(raw: String): String {
        var s = raw.trim().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) return s
        s = I_FORMS.replace(s, "I")
        s = s.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        if (s.last() in END_PUNCT) return s
        return s + if (isQuestion(s)) "?" else "."
    }

    internal fun isQuestion(s: String): Boolean {
        val w = s.lowercase().split(' ').filter { it.isNotEmpty() }
        if (w.size < 2) return false
        val first = w[0]; val second = w[1]
        return when {
            first in WH && second in AUX -> true                    // "what is", "where did", "who can"
            first == "how" && second in HOW_Q -> true               // "how many", "how long"
            first == "what" && second in WHAT_Q -> true             // "what time", "what kind"
            first == "which" && (second == "one" || second == "of") -> true
            first in AUX && second in SUBJECT -> true               // "do you", "is there", "can we"
            else -> false                                           // "do not open…", "when you finish…"
        }
    }
}
