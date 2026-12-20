import com.examtranslator.demo.VoiceBacklog
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Replays session #169 (Samsung S938B, Arabic): every translated line enters the voice queue at its real time. */
fun parseCsv(line: String): List<String> {
    val out = mutableListOf<String>(); val sb = StringBuilder(); var q = false; var i = 0
    while (i < line.length) { val c = line[i]
        if (q) { if (c == '"' && i + 1 < line.length && line[i + 1] == '"') { sb.append('"'); i++ } else if (c == '"') q = false else sb.append(c) }
        else if (c == '"') q = true else if (c == ',') { out += sb.toString(); sb.clear() } else sb.append(c); i++ }
    out += sb.toString(); return out
}
val fmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
fun ms(s: String) = LocalDateTime.parse(s, fmt).atZone(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()

data class L(val en: String, val tr: String, val t2: Long, val ready: Long)

/** chars/s of the Arabic voice at 1.0×: fitted so that the OLD rule reproduces the delays really measured. */
fun replay(lines: List<L>, cps: Double, new: Boolean, maxLag: Long): Pair<List<Long?>, Int> {
    val q = VoiceBacklog()            // the app's default: it must LEARN the voice speed (true speed = cps)
    var curId: String? = null; var curEnd = 0L
    fun startNext(idx: Int, s: Long, dur: Long) { curId?.let { q.ended(it, curEnd) }; q.started("l$idx", s); curId = "l$idx"; curEnd = s + dur }
    data class P(val idx: Int, val dur: Long)
    val queue = ArrayDeque<P>(); var busyUntil = 0L; val t3 = MutableList<Long?>(lines.size) { null }
    var skipped = 0
    fun advance(to: Long) {
        while (queue.isNotEmpty()) { val start = maxOf(busyUntil, 0); if (busyUntil > to) return
            val p = queue.removeFirst(); val s = maxOf(busyUntil, start); t3[p.idx] = t3[p.idx] ?: s; q.started("l${p.idx}", s); busyUntil = s + p.dur; q.ended("l${p.idx}".let { "x" }) }
    }
    for ((i, l) in lines.withIndex()) {
        // speak everything that could start before this line is ready
        while (queue.isNotEmpty() && busyUntil <= l.ready) { val p = queue.removeFirst(); val s = busyUntil; if (t3[p.idx] == null) t3[p.idx] = s; startNext(p.idx, s, p.dur); busyUntil = s + p.dur }
        if (curId != null && curEnd <= l.ready) { q.ended(curId!!, curEnd); curId = null }
        if (queue.isEmpty() && busyUntil < l.ready) busyUntil = l.ready
        val waiting = queue.size
        var rate: Float
        if (new) {
            val key = VoiceBacklog.key(l.tr)
            if (q.isWaiting(key)) { continue }
            var backlog = q.backlogMs(l.ready)
            if (VoiceBacklog.mustCatchUp(backlog, maxLag)) { skipped += q.waitingSentences(); queue.clear(); q.clear(); busyUntil = l.ready; backlog = 0 }
            rate = VoiceBacklog.rateFor(backlog)
            q.queued("l$i", l.tr, rate, key)
        } else rate = when { waiting <= 0 -> 1.0f; waiting == 1 -> 1.10f; waiting == 2 -> 1.18f; else -> 1.25f }
        queue.addLast(P(i, (l.tr.length / (cps * rate) * 1000).toLong()))
        if (!new) { }
    }
    while (queue.isNotEmpty()) { val p = queue.removeFirst(); val s = busyUntil; if (t3[p.idx] == null) t3[p.idx] = s; busyUntil = s + p.dur }
    return t3 to skipped
}

fun main() {
    val rows = File("tools/devsim/session-169-latency.csv").readLines().drop(1).map { parseCsv(it) }
    val lines = rows.map { L(it[2], it[4], ms(it[6]), ms(it[8])) }
    val measured = rows.map { it[11].toDoubleOrNull() }
    // fit cps
    var best = 0.0; var bestErr = Double.MAX_VALUE
    for (c in 80..250) { val cps = c / 10.0; val (t3, _) = replay(lines, cps, false, 0)
        val err = lines.indices.filter { measured[it] != null }.sumOf { val d = (t3[it]!! - lines[it].t2) / 1000.0 - measured[it]!!; d * d }
        if (err < bestErr) { bestErr = err; best = cps } }
    val (old, _) = replay(lines, best, false, 0)
    val (new, sk) = replay(lines, best, true, 15_000)
    println("Arabic voice speed fitted from the log: %.1f chars/s at 1.0× (old rule reproduces the measured delays, rms error %.1f s)".format(best, Math.sqrt(bestErr / measured.count { it != null })))
    println("%-3s %-48s %9s %9s %9s".format("#", "English", "measured", "old-sim", "v0.22"))
    for (i in lines.indices) println("%-3d %-48s %9s %9s %9s".format(i + 1, lines[i].en.take(48),
        measured[i]?.let { "%.1fs".format(it) } ?: "-", "%.1fs".format((old[i]!! - lines[i].t2) / 1000.0),
        new[i]?.let { "%.1fs".format((it - lines[i].t2) / 1000.0) } ?: "skipped"))
    fun stats(t: List<Long?>) = lines.indices.mapNotNull { i -> t[i]?.let { (it - lines[i].t2) / 1000.0 } }.sorted().let { "avg %.1fs  p90 %.1fs  max %.1fs".format(it.average(), it[(it.size * 9 / 10).coerceAtMost(it.size - 1)], it.last()) }
    println("\nEnd -> voice   v0.21 (old rule): ${stats(old)}")
    println("(v0.22 started at 12 chars/s and learned the voice speed itself)")
    println("End -> voice   v0.22           : ${stats(new)}   skipped/not repeated: ${lines.size - new.count { it != null }} lines")
}
