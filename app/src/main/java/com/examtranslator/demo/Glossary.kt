package com.examtranslator.demo

import org.json.JSONArray

/**
 * v0.10 — glossary from the admin panel (Admin -> Glossary). Downloaded when the server's
 * `glossary_rev` changes and cached in prefs, so it also works offline after the first download.
 *
 *  1. [correct]: words Vosk mis-hears are replaced with the correct English before translation,
 *     e.g. "need kumar" -> "Puneet Kumar". The original is kept as `english_raw` for the admin.
 *  2. [protect] / [restore]: a name with a fixed translation for the session language is swapped for a
 *     placeholder (XQ1, XQ2 …) before ML Kit and replaced with the fixed translation afterwards, so ML Kit
 *     cannot mangle it ("Baloonit Kumar"). If ML Kit drops or changes a placeholder, [restore] returns null
 *     and the caller translates the sentence normally — never worse than without the glossary.
 */
class Glossary private constructor(
    private val corrections: List<Pair<Regex, String>>,           // heard -> correct English
    private val fixed: List<Triple<String, Regex, String>>         // language, English term, fixed translation
) {
    val size get() = corrections.size + fixed.size

    fun correct(text: String): String {
        var out = text
        for ((re, english) in corrections) out = re.replace(out, Regex.escapeReplacement(english))
        return out
    }

    class Protected(val text: String, val tokens: Map<String, String>)

    fun protect(text: String, lang: String): Protected {
        var out = text
        val tokens = LinkedHashMap<String, String>()
        for ((l, re, translation) in fixed) {
            if (l != lang || !re.containsMatchIn(out)) continue
            val token = "XQ${tokens.size + 1}"
            out = re.replace(out, token)
            tokens[token] = translation
        }
        return Protected(out, tokens)
    }

    /** null = a placeholder was lost or changed by the translator -> translate without the glossary. */
    fun restore(translated: String, p: Protected): String? {
        if (p.tokens.isEmpty()) return translated
        var out = translated
        for ((token, translation) in p.tokens) {
            val n = token.removePrefix("XQ")
            val re = Regex("""(?i)X\s?Q\s?$n(?!\d)""")
            if (!re.containsMatchIn(out)) return null
            out = re.replace(out, Regex.escapeReplacement(translation))
        }
        return if (LEFTOVER.containsMatchIn(out)) null else out
    }

    companion object {
        private val LEFTOVER = Regex("""(?i)X\s?Q\s?\d""")
        val EMPTY = Glossary(emptyList(), emptyList())

        /** Whole words / phrases only, any case, flexible spaces ("need  kumar" matches "need kumar"). */
        private fun phrase(text: String): Regex? {
            val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            val body = parts.joinToString("\\s+") { Regex.escape(it) }
            return Regex("(?<![\\p{L}\\p{N}])$body(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        }

        /** entries = GET /api/device/{uid}/glossary -> entries */
        fun fromJson(entries: JSONArray): Glossary {
            val corrections = mutableListOf<Triple<Int, Regex, String>>()
            val fixed = mutableListOf<Triple<String, Regex, String>>()
            for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                val english = e.optString("english").trim()
                if (english.isEmpty()) continue
                val heard = e.optJSONArray("heard")
                if (heard != null) for (j in 0 until heard.length()) {
                    val h = heard.optString(j).trim()
                    phrase(h)?.let { corrections += Triple(h.length, it, english) }
                }
                val lang = if (e.isNull("language")) "" else e.optString("language")
                val tr = if (e.isNull("translation")) "" else e.optString("translation").trim()
                if (lang.isNotEmpty() && tr.isNotEmpty()) phrase(english)?.let { fixed += Triple(lang, it, tr) }
            }
            // longest mis-hearing first, so "need kumar ji" wins over "need kumar"
            return Glossary(
                corrections.sortedByDescending { it.first }.map { it.second to it.third },
                fixed.sortedByDescending { it.second.pattern.length }
            )
        }
    }
}
