package com.examtranslator.demo

/**
 * v0.16 — keeps one spoken line in one piece ("ek line break ho rahi hai", session #60).
 *
 * Vosk ends a "sentence" at every short pause (0.5 s when it is confident). A speaker who pauses inside a line
 * gives two results: "give way to the" … "right". Each half was translated and spoken on its own; a half that
 * ends in "the" / "to" / "of" cannot be translated correctly at all.
 *
 * Now a result that is clearly unfinished — it ends in an article, preposition, conjunction, auxiliary or
 * possessive — is held back for a moment:
 *  - the next result arrives -> both are joined and go on as ONE sentence (still unfinished: held again,
 *    at most [maxWords] words / [maxHoldMs] in total);
 *  - nothing more is being said for [holdMs] -> it goes on as it is (so nothing is ever lost).
 * A complete-looking result is never delayed, so normal sentences are exactly as fast as before.
 *
 * Not thread-safe: used from the capture thread only. [T] = whatever travels with the text (timing).
 */
class SentenceJoiner<T : Any>(
    private val holdMs: Long = 1300,
    private val maxHoldMs: Long = 6000,
    private val maxWords: Int = 40,
    private val merge: (first: T, second: T) -> T
) {
    data class Out<T : Any>(val text: String, val data: T, val joined: Int)

    private var heldText: String? = null
    private var heldData: T? = null
    private var heldSince = 0L          // when the first piece arrived
    private var heldLast = 0L           // when the newest piece arrived
    private var pieces = 0

    val holding get() = heldText != null

    /** A new final result. Returns the sentence to translate now, or null if it is being held. */
    fun offer(text: String, data: T, now: Long): Out<T>? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val prevText = heldText
        val prevData = heldData
        val full: String
        val d: T
        if (prevText != null && prevData != null) {
            full = "$prevText $t"; d = merge(prevData, data); pieces++
        } else {
            full = t; d = data; pieces = 1; heldSince = now
        }
        val words = full.split(' ').count { it.isNotEmpty() }
        if (isUnfinished(full) && words < maxWords && now - heldSince < maxHoldMs) {
            heldText = full; heldData = d; heldLast = now
            return null
        }
        val out = Out(full, d, pieces)
        clear()
        return out
    }

    /**
     * Call often. [speechOngoing] = Vosk is hearing words right now (its partial result is not empty).
     * Returns the held text when nothing more came in time.
     */
    fun poll(now: Long, speechOngoing: Boolean): Out<T>? {
        val t = heldText ?: return null
        val d = heldData ?: return null
        val waited = now - heldLast
        val give = if (speechOngoing) now - heldSince >= maxHoldMs else waited >= holdMs
        if (!give) return null
        val out = Out(t, d, pieces)
        clear()
        return out
    }

    /** Session stops: whatever is held goes out now. */
    fun flush(): Out<T>? {
        val t = heldText ?: return null
        val d = heldData ?: return null
        val out = Out(t, d, pieces)
        clear()
        return out
    }

    private fun clear() { heldText = null; heldData = null; pieces = 0 }

    companion object {
        /** A line cannot end on these words. */
        private val DANGLING = setOf(
            "the", "a", "an",
            "to", "of", "in", "on", "at", "for", "with", "from", "by", "into", "onto", "than", "as", "about",
            "between", "under", "over", "through", "during", "before", "after", "without", "towards", "toward",
            "and", "or", "but", "because", "if", "which", "when", "while", "unless", "until", "so",
            "is", "are", "was", "were", "am", "be", "been", "will", "would", "shall", "should", "can", "could",
            "must", "may", "might", "has", "have", "had", "do", "does", "did", "not",
            "your", "my", "our", "their", "his", "its", "these", "those", "every", "each", "any", "some", "no"
        )
        /** Short complete answers / phrases that end in one of the words above. */
        private val COMPLETE = setOf(
            "no", "not", "so", "that", "before", "after", "over", "under", "about", "through", "between",
            "yes it is", "no it is not", "yes i do", "yes i can", "yes i am", "yes i have", "yes i will",
            "of course not", "i do", "i can", "i am", "i will", "i have", "it is", "that is so", "i think so"
        )

        fun isUnfinished(text: String): Boolean {
            val clean = text.lowercase().trim().trimEnd('.', '?', '!', ',')
            val w = clean.split(' ').filter { it.isNotEmpty() }
            if (w.isEmpty()) return false
            if (clean in COMPLETE) return false
            val last = w.last()
            if (last !in DANGLING) return false
            // "… turn over", "… come in", "… go on", "… what it is": common complete endings
            if (w.size >= 2) {
                val two = w[w.size - 2] + " " + last
                if (two in ENDINGS_OK) return false
            }
            return true
        }

        private val ENDINGS_OK = setOf(
            "turn over", "come in", "go on", "carry on", "log in", "sign in", "hand in", "fill in", "move on",
            "it is", "you can", "you do", "you are", "you have", "you must", "you will", "you should", "you may",
            "they are", "we are", "he is", "she is", "there is", "there are", "i am", "i do", "i can", "i have",
            "all that", "like that", "do that", "for that", "of that", "is that", "of these", "of those",
            "do so", "think so", "or not", "is not", "are not", "do not", "does not", "did not", "can not",
            "look at that", "what is that", "who is that"
        )
    }
}
