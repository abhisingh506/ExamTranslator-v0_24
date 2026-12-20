package com.examtranslator.demo

/**
 * Splits a translation into pieces for TTS.
 *
 * v0.13 cut the first piece after ~6 words so the voice started sooner. That made the voice choppy: every piece
 * is a separate utterance, so the engine ended it like a sentence, paused, and started the next one with a new
 * intonation — in the middle of a phrase.
 *
 * v0.14 — natural pieces only:
 *  - always split after a sentence end (. ! ? ؟ ۔ । 。);
 *  - split after a comma / clause mark (, ، ؛ ; : 、) only when both sides are at least [minPiece] words — a pause
 *    is natural there;
 *  - a clause longer than [maxWords] words is cut into equal parts (never a short tail).
 * Japanese (no spaces) is only split at punctuation.
 */
object TtsChunker {
    private val SENTENCE_END = Regex("""(?<=[.!?؟۔।。！？])\s+|(?<=[。！？])""")
    private val CLAUSE_END = Regex("""(?<=[,;:،؛])\s+|(?<=、)""")      // "1,000" and "10:30" are not split
    private val SPACES = Regex("\\s+")

    fun split(text: String, spaced: Boolean = true, maxWords: Int = 18, minPiece: Int = 4): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val sentences = clean.split(SENTENCE_END).map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        for (sentence in sentences) {
            val clauses = sentence.split(CLAUSE_END).map { it.trim() }.filter { it.isNotEmpty() }
            // no spaces (Japanese): punctuation only; clauses of 6 characters or fewer stay with their neighbour
            if (!spaced) { out += mergeTiny(clauses, 6, "") { it.length }; continue }
            for (piece in mergeTiny(clauses, minPiece - 1, " ") { wordCount(it) }) {
                val words = piece.split(SPACES)
                if (words.size <= maxWords) { out += piece; continue }
                val parts = (words.size + maxWords - 1) / maxWords          // equal parts, no short tail
                val per = (words.size + parts - 1) / parts
                words.chunked(per).forEach { out += it.joinToString(" ") }
            }
        }
        // v0.18: "A." / "الإجابة C." in front of an option is not spoken as an utterance of its own. Sessions #64–#66:
        // the letter alone took 0.6–0.75 s (engine start + sentence pause) on every option, and the voice fell up to
        // 4 s behind. Joined to its option it is one utterance; the engine still makes the short pause at the ".".
        if (out.size >= 2 && (if (spaced) wordCount(out[0]) <= 2 else out[0].length <= 6)) {
            out[1] = out[0] + (if (spaced) " " else "") + out[1]
            out.removeAt(0)
        }
        return out
    }

    private fun wordCount(s: String) = s.split(SPACES).count { it.isNotEmpty() }

    /** A piece of size <= [tiny] joins a neighbour (the one before it, or the one after if it is the first). */
    private fun mergeTiny(pieces: List<String>, tiny: Int, sep: String, size: (String) -> Int): List<String> {
        val out = mutableListOf<String>()
        var carry = ""
        for (p in pieces) {
            val cur = if (carry.isEmpty()) p else carry + sep + p
            carry = ""
            when {
                out.isNotEmpty() && size(p) <= tiny -> out[out.size - 1] = out.last() + sep + cur
                out.isEmpty() && size(cur) <= tiny -> carry = cur       // tiny first piece: join the next one
                else -> out += cur
            }
        }
        if (carry.isNotEmpty()) out += carry
        return out
    }
}
