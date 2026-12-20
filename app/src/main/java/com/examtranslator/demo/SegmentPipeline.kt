package com.examtranslator.demo

/**
 * v0.17 — what happens to one finished piece of speech before it is translated. Pure logic (no Android), so it
 * is unit-tested with the pieces of the real session #63 recording.
 *
 *   piece -> option letter / "Answer"?  (OptionLabels)  -> waits for the option text that follows it
 *         -> noise filter               (AsrFilter)
 *         -> unfinished fragment?       (SentenceJoiner) -> waits for the rest of the line
 *
 * Every call returns the lines that are ready now: [Line.text] is sent to the translator, [Line.label] ("A",
 * "Answer C", or null) is put in front of it untranslated. A line with an empty text is a label on its own.
 * [log] receives one line per decision for the debug log.
 *
 * [T] = what travels with the text (timing); [merge] joins the data of two pieces (first, second).
 * Not thread-safe: capture thread only.
 */
class SegmentPipeline<T : Any>(
    private val useLabels: Boolean,
    private val labelWaitMs: Long = 2500,
    private val labelMaxWaitMs: Long = 9000,
    /**
     * v0.18, off by default. An option read with commas ("A: observing front, sides and rear") arrives as three
     * pieces, because each comma pause ends a piece; only the first carries the letter (session #67: "A: Observing
     * front." / "Sides." / "Andrea."). When this is on, an option waits for the piece after it: more text is joined
     * to it, a letter (or 0.15 s of silence) sends it. The price is that every option is heard about 0.9 s later —
     * the time it takes to hear what comes next. A pause after a comma and a pause before the next letter cannot
     * be told apart sooner (measured: speech resumes 0.00 s vs 0.03–0.11 s after the cut).
     */
    private val joinOptionParts: Boolean = false,
    private val merge: (first: T, second: T) -> T,
    private val log: (tag: String, msg: String) -> Unit = { _, _ -> }
) {
    data class Line<T : Any>(val text: String, val label: String?, val data: T)

    private val joiner = SentenceJoiner<T>(maxHoldMs = 3000, merge = merge)
    private var pendingLabel: String? = null
    private var pendingData: T? = null
    private var pendingAt = 0L
    private var lastLabel: String? = null
    private var lastLabelAt = 0L
    private var heldOption: Line<T>? = null        // joinOptionParts: option waiting for a possible continuation
    private var heldOptionAt = 0L
    private var heldOptionParts = 0

    /** Words the noise filter removed from the last piece (for the phone's debug line). */
    var lastRemoved: List<String> = emptyList(); private set

    /**
     * A final result of the recogniser. [durMs] = first word start .. last word end, [speechMs] = time the input
     * was above the noise floor, [waitMs] = end of the last word .. final result (null = unknown).
     */
    fun onFinal(words: List<AsrFilter.Word>, durMs: Long, speechMs: Long, waitMs: Long?, data: T, now: Long): List<Line<T>> {
        val out = ArrayList<Line<T>>()
        lastRemoved = emptyList()
        if (words.isEmpty()) return out
        val answerPending = pendingLabel == OptionLabels.ANSWER
        // v0.18: a letter glued to the start / end of the piece (pause after it was shorter than the cut)
        val sp = if (useLabels) OptionLabels.split(words, lastLabel, now - lastLabelAt, answerPending) else null
        if (sp != null) {
            log("ASR", "piece [${words.joinToString(" ") { it.text }}] has the letter ${sp.label} glued to it -> split")
            if (sp.before.isNotEmpty()) text(sp.before, speechMs, waitMs, data, now, out)
            label(sp.label, "glued", data, now, out)
            if (sp.after.isNotEmpty()) text(sp.after, speechMs, waitMs, data, now, out)
            return out
        }
        val label = if (useLabels) OptionLabels.detect(words, durMs, lastLabel, now - lastLabelAt, answerPending) else null
        if (label != null) {
            log("ASR", "final wait=${waitMs ?: "?"}ms ${durMs}ms words=[${words[0].text}:${"%.2f".format(words[0].conf)}] -> LABEL $label")
            label(label, "alone", data, now, out)
            return out
        }
        text(words, speechMs, waitMs, data, now, out)
        return out
    }

    private fun releaseOption(out: MutableList<Line<T>>) {
        heldOption?.let { out += it }
        heldOption = null
    }

    private fun label(label: String, how: String, data: T, now: Long, out: MutableList<Line<T>>) {
        releaseOption(out)                                                // the option before this letter is complete
        joiner.flush()?.let { out += Line(it.text, null, it.data) }       // the question before "A" is complete
        val pl = pendingLabel
        val pd = pendingData
        if (pl == OptionLabels.ANSWER && label != OptionLabels.ANSWER) {
            pendingLabel = "$pl $label"                                    // "Answer" + "C"; the next letter due is A
        } else {
            if (pl != null && pd != null) { log("LABEL", "\"$pl\" sent alone (another label followed)"); out += Line("", pl, pd) }
            pendingLabel = label; pendingData = data
            lastLabel = label
        }
        lastLabelAt = now
        pendingAt = now
    }

    private fun text(words: List<AsrFilter.Word>, speechMs: Long, waitMs: Long?, data: T, now: Long, out: MutableList<Line<T>>) {
        val shown = words.joinToString(" ") { "${it.text}:${"%.2f".format(it.conf)}" }

        // After "Answer" comes a letter. One short word that is no known letter is the letter mis-heard (session #67:
        // "Answer" + "some" -> "Answer." alone and the option without it): leave it out and keep waiting for the option.
        if (pendingLabel == OptionLabels.ANSWER && words.size == 1 && words[0].end - words[0].start <= OptionLabels.MAX_MS / 1000.0) {
            log("ASR", "words=[$shown] after \"Answer\": a letter that was not recognised -> left out")
            pendingAt = now
            return
        }
        val heard = AsrFilter.clean(words, speechMs, waitMs, expected = pendingLabel != null)
        lastRemoved = heard.removed
        log("ASR", "final wait=${waitMs ?: "?"}ms speech=${speechMs}ms words=[$shown]" +
            (if (heard.removed.isNotEmpty()) " removed=[${heard.removed.joinToString(" ")}]" else "") +
            (if (heard.reason.isNotEmpty()) " (${heard.reason})" else "") +
            (if (heard.kept == null) " -> DROPPED" else ""))
        val text = heard.kept ?: return

        val pl = pendingLabel
        val pd = pendingData
        if (pl != null && pd != null) {                                       // "B" + "allowed in pocket" -> one line
            pendingLabel = null; pendingData = null
            val line = Line(text, pl, merge(pd, data))
            if (joinOptionParts) { heldOption = line; heldOptionAt = now; heldOptionParts = 1 } else out += line
            return
        }
        val ho = heldOption
        if (ho != null) {                                                     // "A: observing front" + "sides" + "and rear"
            val joined = Line(ho.text + " " + text, ho.label, merge(ho.data, data))
            heldOptionParts++
            log("JOIN", "option part $heldOptionParts -> \"${ho.label}: ${joined.text}\"")
            if (heldOptionParts >= MAX_OPTION_PARTS) { heldOption = null; out += joined } else { heldOption = joined; heldOptionAt = now }
            return
        }
        val j = joiner.offer(text, data, now)
        if (j != null) {
            if (j.joined > 1) log("JOIN", "${j.joined} fragments -> \"${j.text}\"")
            out += Line(j.text, null, j.data)
        } else log("JOIN", "holding unfinished \"$text\"")
    }

    /** Call for every audio block. [speechOngoing] = the recogniser is hearing words right now. */
    fun poll(now: Long, speechOngoing: Boolean): List<Line<T>> {
        val pl = pendingLabel
        val pd = pendingData
        val j = joiner.poll(now, speechOngoing)
        // v0.18: while somebody is speaking the option is on its way (session #64: an option of 2.7 s arrived
        // after the 2.5 s wait, so "D." was spoken alone and the option without its letter)
        val ho = heldOption
        val optionDue = ho != null && (if (speechOngoing) now - heldOptionAt > OPTION_MAX_WAIT_MS else now - heldOptionAt > OPTION_SILENCE_MS)
        val waited = now - pendingAt
        val labelDue = pl != null && pd != null && (if (speechOngoing) waited > labelMaxWaitMs else waited > labelWaitMs)
        if (j == null && !labelDue && !optionDue) return emptyList()
        val out = ArrayList<Line<T>>()
        if (optionDue) releaseOption(out)
        if (j != null) { log("JOIN", "nothing followed — sent as it is"); out += Line(j.text, null, j.data) }
        if (labelDue) {
            log("LABEL", "\"$pl\" sent alone (no option followed)")
            out += Line("", pl, pd!!)
            pendingLabel = null; pendingData = null
        }
        return out
    }

    /** The session stops: everything that is still waiting goes out. */
    fun flush(): List<Line<T>> {
        val out = ArrayList<Line<T>>()
        releaseOption(out)
        joiner.flush()?.let { out += Line(it.text, null, it.data) }
        val pl = pendingLabel
        val pd = pendingData
        if (pl != null && pd != null) out += Line("", pl, pd)
        pendingLabel = null; pendingData = null
        return out
    }

    companion object {
        const val OPTION_SILENCE_MS = 150L      // a continuation or a letter starts within 0.11 s of the cut; a new question after 0.3 s
        const val OPTION_MAX_WAIT_MS = 4000L
        const val MAX_OPTION_PARTS = 4
    }
}
