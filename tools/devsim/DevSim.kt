import com.examtranslator.demo.*
import kotlin.random.Random

/**
 * 100 simulated phones, each with its own faults, run through the START logic of v0.20 (old) and v0.21 (new).
 * Time step 100 ms, 10 minutes per phone. Status poll every 5 s (as on the phone). The new run uses the REAL
 * v0.21 classes (StartGate, TranslateRoute, MicPlan, Backoff, ModelWatchdog); the old run re-states v0.20's rules.
 */
enum class Lang(val code: String, val mlkit: Boolean) { HI("hi", true), TL("tl", true), JA("ja", true), AR("ar", true), UR("ur", true), ML("ml", false) }

data class Phone(
    val id: Int, val lang: Lang,
    val micBusyUntilMs: Long,            // every source refuses until then (another app / assistant / call)
    val blockedSources: Set<Int>,        // these sources never open (ROM quirk)
    val bigBufferFails: Boolean,         // AudioRecord refuses the 3 s buffer
    val usbRouteFails: Boolean,          // setPreferredDevice(USB) makes start fail
    val modelOnPhone: Boolean,
    val downloadMs: Long,                // real download time; Long.MAX = never arrives
    val callbackLost: Boolean,           // file arrives but ML Kit's success callback never comes (stuck task)
    val retryFixes: Boolean,             // a new download request completes the stuck download
    val speechModelMs: Long,
    val serverOnline: Boolean,           // server reachable + provider configured
    val desc: String
)

fun phones(seed: Int): List<Phone> {
    val r = Random(seed)
    return (1..100).map { i ->
        val lang = Lang.values()[r.nextInt(Lang.values().size)]
        val micRoll = r.nextDouble()
        val micBusy = when { micRoll < 0.70 -> 0L; micRoll < 0.92 -> r.nextLong(1_000, 45_000); else -> Long.MAX_VALUE }
        val blocked = if (r.nextDouble() < 0.08) setOf(MicPlan.VOICE_RECOGNITION, MicPlan.MIC) else emptySet()
        val bigBuf = r.nextDouble() < 0.05
        val usbFail = r.nextDouble() < 0.04
        val mRoll = r.nextDouble()
        val onPhone = lang.mlkit && mRoll < 0.45
        val dl = when { !lang.mlkit || onPhone -> 0L; mRoll < 0.70 -> r.nextLong(8_000, 120_000); mRoll < 0.85 -> r.nextLong(20_000, 200_000); else -> Long.MAX_VALUE }
        val lost = lang.mlkit && !onPhone && mRoll in 0.70..0.85
        val retryFix = dl == Long.MAX_VALUE && r.nextDouble() < 0.5
        val server = r.nextDouble() < 0.95
        val d = buildList {
            if (micBusy == Long.MAX_VALUE) add("mic busy all session") else if (micBusy > 0) add("mic busy ${micBusy / 1000}s")
            if (blocked.isNotEmpty()) add("VR+MIC blocked"); if (bigBuf) add("big buffer refused"); if (usbFail) add("USB route fails")
            if (lang.mlkit) add(when { onPhone -> "model on phone"; lost -> "model arrives ${dl / 1000}s, callback LOST"; dl == Long.MAX_VALUE -> "download STUCK" + if (retryFix) " (retry fixes)" else ""; else -> "download ${dl / 1000}s" })
            if (!server) add("server/provider DOWN")
        }.joinToString(", ")
        Phone(i, lang, micBusy, blocked, bigBuf, usbFail, onPhone, dl, lost, retryFix, r.nextLong(1_000, 15_000), server, d)
    }
}

/** Does this attempt open on this phone at time t? */
fun opens(p: Phone, a: MicPlan.Attempt, t: Long, usb: Boolean): Boolean {
    if (t < p.micBusyUntilMs) return false
    if (a.source in p.blockedSources) return false
    if (a.source == MicPlan.UNPROCESSED) return false           // most phones: not supported
    if (p.bigBufferFails && a.bufferBytes > 64_000) return false
    if (p.usbRouteFails && a.preferUsb && usb) return false
    return true
}

data class Result(val startMs: Long?, val audioMs: Long?, val firstTranslationMs: Long?, val manual: Boolean, val note: String)

const val STEP = 100L; const val POLL = 5_000L; const val END = 600_000L
// The phone is switched on, the app opened, then the admin presses START 20 s later (a normal exam morning).
const val START_AT = 20_000L

fun oldRun(p: Phone): Result {
    var started: Long? = null; var audio: Long? = null; var failedOnce = false
    for (t in 0..END step POLL) {
        if (t < START_AT) continue
        val speech = t >= p.speechModelMs
        val modelReady = !p.lang.mlkit || p.modelOnPhone || (!p.callbackLost && p.downloadMs != Long.MAX_VALUE && t >= p.downloadMs)
        val canTr = if (p.lang.mlkit) modelReady else p.serverOnline
        if (!speech || !canTr) continue
        if (failedOnce) return Result(null, null, null, true, "v0.20: waits for INPUT TEST + admin Stop/Start")
        // v0.20 openInput: saved(VR), VR, MIC with the 3 s buffer on the USB card, once
        val ok = listOf(MicPlan.VOICE_RECOGNITION, MicPlan.MIC).any { opens(p, MicPlan.Attempt(it, 96_000, true), t, true) }
        if (!ok) { failedOnce = true; continue }
        started = t; audio = t; break
    }
    if (started == null) return Result(null, null, null, p.lang.mlkit, if (p.lang.mlkit) "v0.20: model never ready -> never starts" else "server down")
    val trOk = if (p.lang.mlkit) true else p.serverOnline
    return Result(started - START_AT, audio!! - START_AT, if (trOk) audio - START_AT else null, false, "")
}

fun newRun(p: Phone): Result {
    val watch = ModelWatchdog(); watch.start(0)
    var modelReady = !p.lang.mlkit || p.modelOnPhone
    var downloadRequestedAt = 0L
    var started: Long? = null; var audio: Long? = null; var firstTr: Long? = null
    val backoff = Backoff(); var nextOpenAt = 0L
    var t = 0L
    while (t <= END) {
        // ML Kit: the download finishes (callback) unless the callback is lost or it is stuck
        if (!modelReady && p.lang.mlkit && !p.callbackLost && p.downloadMs != Long.MAX_VALUE && t >= downloadRequestedAt + p.downloadMs) modelReady = true
        if (t % POLL == 0L) {
            if (!modelReady && p.lang.mlkit) when (watch.tick(t)) {
                ModelWatchdog.Action.PROBE -> if (p.callbackLost && t >= p.downloadMs) modelReady = true    // isModelDownloaded() = true
                ModelWatchdog.Action.RETRY -> if (p.retryFixes) { downloadRequestedAt = t; /* fresh request: completes in ~40 s */
                    if (p.downloadMs == Long.MAX_VALUE) modelReady = false }
                else -> {}
            }
            if (p.retryFixes && watch.retries > 0 && t >= 60_000 + 40_000) modelReady = true
            if (started == null && t >= START_AT) {
                val online = p.serverOnline
                val code = StartGate.decide(StartGate.State(true, false, false, true, t >= p.speechModelMs, false,
                    p.lang.mlkit, modelReady, false, online && true /* fallback or online-only */, 0, t))
                if (code == null) {
                    started = t
                    // main thread: quick pass of the plan
                    val ok = MicPlan.attempts(MicPlan.VOICE_RECOGNITION, 1280, 96_000, true, quick = true).any { opens(p, it, t, true) }
                    if (ok) audio = t else nextOpenAt = t + backoff.next()
                }
            }
        }
        // capture thread: full plan with backoff
        if (started != null && audio == null && t >= nextOpenAt) {
            if (MicPlan.attempts(MicPlan.VOICE_RECOGNITION, 1280, 96_000, true).any { opens(p, it, t, true) }) audio = t
            else nextOpenAt = t + backoff.next()
        }
        if (audio != null && firstTr == null) {
            val e = TranslateRoute.choose(modelReady, !p.lang.mlkit, p.lang.mlkit, false)
            val works = when (e) { TranslateRoute.Engine.PHONE -> true; TranslateRoute.Engine.ONLINE -> p.serverOnline; else -> false }
            if (works) firstTr = t
        }
        if (firstTr != null) break
        t += STEP
    }
    fun rel(x: Long?) = x?.let { it - START_AT }
    return Result(rel(started), rel(audio), rel(firstTr), false,
        when { started == null -> "never starts"; audio == null -> "mic never opened (held all session) — warning shown, keeps trying"; firstTr == null -> "no translation engine (server down + model not ready)"; else -> "" })
}

fun main(args: Array<String>) {
    val ps = phones(args.firstOrNull()?.toInt() ?: 164166)
    var oldOk = 0; var newOk = 0; var oldManual = 0; val oldT = mutableListOf<Long>(); val newT = mutableListOf<Long>()
    println("%-4s %-3s %-62s | %-26s | %s".format("#", "lng", "phone faults", "v0.20 (old)", "v0.21 (new)"))
    for (p in ps) {
        val o = oldRun(p); val n = newRun(p)
        if (o.firstTranslationMs != null) { oldOk++; oldT += o.firstTranslationMs }
        if (n.firstTranslationMs != null) { newOk++; newT += n.firstTranslationMs }
        if (o.manual) oldManual++
        fun f(r: Result) = r.firstTranslationMs?.let { "OK after %5.1fs".format(it / 1000.0) } ?: ("FAIL: " + r.note).take(70)
        println("%-4d %-3s %-62s | %-26s | %s".format(p.id, p.lang.code, p.desc.take(62), f(o).take(26), f(n)))
    }
    fun med(l: List<Long>) = if (l.isEmpty()) "-" else "%.1fs".format(l.sorted()[l.size / 2] / 1000.0)
    fun p90(l: List<Long>) = if (l.isEmpty()) "-" else "%.1fs".format(l.sorted()[(l.size * 9 / 10).coerceAtMost(l.size - 1)] / 1000.0)
    println()
    println("v0.20: $oldOk/100 phones translate within 10 min, $oldManual need a manual fix; time START->ready median ${med(oldT)}, p90 ${p90(oldT)}")
    println("v0.21: $newOk/100 phones translate within 10 min; time START->ready median ${med(newT)}, p90 ${p90(newT)}")
}
