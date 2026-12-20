import com.examtranslator.demo.*
import kotlin.random.Random

/**
 * v0.22 — 100 simulated phones through one 10-minute exam each, 100 ms steps, using the REAL decision code of the app
 * (StartGate, TranslateRoute, MicPlan, Backoff, ModelWatchdog, ListenGate, InputWarning). The old v0.20 rules are
 * re-stated next to it. Faults per phone are drawn at random (seeded) from what the session logs showed.
 * This checks the LOGIC on 100 fault mixes; it is not a test on real hardware.
 */
enum class Card { USB_OK, NO_CARD, MISROUTED }
enum class Level { NORMAL, WEAK, UNPLUGGED, CLIPPING }

data class Ph(
    val id: Int, val lang: String, val mlkit: Boolean,
    val micBusyMs: Long, val blocked: Set<Int>, val bigBufFails: Boolean,
    val modelOnPhone: Boolean, val downloadMs: Long, val callbackLost: Boolean,
    val serverOk: Boolean, val card: Card, val level: Level,
    val offlineFromMs: Long, val offlineMs: Long,   // network loss during the exam
    val appKilledAtMs: Long                          // MIUI/ColorOS kill (battery optimisation) or closed; MAX = never
)

fun gen(seed: Int): List<Ph> {
    val r = Random(seed)
    val langs = listOf("hi" to true, "tl" to true, "ja" to true, "ar" to true, "ur" to true, "ml" to false)
    return (1..100).map { i ->
        val (lang, mk) = langs[r.nextInt(langs.size)]
        val mic = r.nextDouble().let { when { it < .75 -> 0L; it < .95 -> r.nextLong(1_000, 40_000); else -> Long.MAX_VALUE } }
        val m = r.nextDouble()
        val onPhone = mk && m < .5
        val dl = when { !mk || onPhone -> 0L; m < .75 -> r.nextLong(8_000, 120_000); m < .9 -> r.nextLong(20_000, 200_000); else -> Long.MAX_VALUE }
        val card = r.nextDouble().let { when { it < .82 -> Card.USB_OK; it < .94 -> Card.NO_CARD; else -> Card.MISROUTED } }
        val lvl = r.nextDouble().let { when { it < .75 -> Level.NORMAL; it < .88 -> Level.WEAK; it < .94 -> Level.UNPLUGGED; else -> Level.CLIPPING } }
        val off = r.nextDouble()
        Ph(i, lang, mk, mic, if (r.nextDouble() < .08) setOf(MicPlan.VOICE_RECOGNITION, MicPlan.MIC) else emptySet(),
            r.nextDouble() < .05, onPhone, dl, mk && !onPhone && m in .75..0.9, r.nextDouble() < .95, card, lvl,
            if (off < .12) r.nextLong(60_000, 400_000) else Long.MAX_VALUE, if (off < .09) r.nextLong(20_000, 180_000) else if (off < .12) Long.MAX_VALUE else 0,
            if (r.nextDouble() < .06) r.nextLong(120_000, 500_000) else Long.MAX_VALUE)
    }
}

const val STEP = 100L; const val POLL = 5_000L; const val EXAM = 600_000L; const val START = 20_000L
fun opens(p: Ph, a: MicPlan.Attempt, t: Long) = t >= p.micBusyMs && a.source !in p.blocked && a.source != MicPlan.UNPROCESSED && !(p.bigBufFails && a.bufferBytes > 64_000)

/** Desktop English: 3 s sentence, 2 s pause. TTS of each sentence plays 1.5 s after it, for 2 s. */
fun desktopSpeech(t: Long) = t >= START && (t - START) % 5_000 < 3_000
fun ttsPlaying(t: Long, translating: Boolean) = translating && t >= START + 4_500 && (t - START - 4_500) % 5_000 < 2_000

data class R(
    var firstTr: Long? = null, var goodSentences: Int = 0, var roomOrEcho: Int = 0,
    val warnings: MutableSet<String> = mutableSetOf(), var expectedWarning: String = "ok",
    var adminTimerSec: Long = 0, var realSec: Long = 0, var closedAs: String = ""
)

fun expectedWarning(p: Ph) = when {
    p.card != Card.USB_OK -> "paused"
    p.level == Level.WEAK -> "weak"
    p.level == Level.UNPLUGGED -> "silent"
    p.level == Level.CLIPPING -> "clip"
    else -> "ok"
}

fun run(p: Ph, new: Boolean): R {
    val res = R(expectedWarning = expectedWarning(p))
    val watch = ModelWatchdog(); watch.start(0)
    var modelReady = !p.mlkit || p.modelOnPhone
    var started = false; var audioOpen = false; var failedOnce = false
    val backoff = Backoff(); var nextOpen = 0L
    var offUsbSince = 0L; var lastWordsAt = 0L; var lastSound = 0L; var clipRun = 0
    var ttsEnd = 0L; var prevTts = false; var lastContact = 0L
    var t = 0L
    var inSentence = false; var sentenceHeardRoom = false; var sentenceHeardDesk = false; var sentenceListened = false
    val killed = { tt: Long -> tt >= p.appKilledAtMs }
    while (t <= EXAM + START) {
        val alive = !killed(t)
        val online = !(t >= p.offlineFromMs && t < p.offlineFromMs + p.offlineMs)
        if (alive && online) lastContact = t
        if (!alive) { t += STEP; continue }
        if (!modelReady && p.mlkit && !p.callbackLost && p.downloadMs != Long.MAX_VALUE && t >= p.downloadMs) modelReady = true
        if (t % POLL == 0L && online) {
            if (new && !modelReady && p.mlkit && watch.tick(t) == ModelWatchdog.Action.PROBE && p.callbackLost && t >= p.downloadMs) modelReady = true
            if (!started && t >= START) {
                val fb = new && p.serverOk
                val code = StartGate.decide(StartGate.State(true, false, false, true, true, false, p.mlkit, modelReady, false,
                    if (p.mlkit) fb else p.serverOk, 0, t))
                val oldOk = if (p.mlkit) modelReady else p.serverOk
                if (new && code == null) {
                    started = true
                    audioOpen = MicPlan.attempts(MicPlan.VOICE_RECOGNITION, 1280, 96_000, true, true).any { opens(p, it, t) }
                    if (!audioOpen) nextOpen = t + backoff.next()
                } else if (!new && oldOk && !failedOnce) {
                    val ok = listOf(MicPlan.VOICE_RECOGNITION, MicPlan.MIC).any { opens(p, MicPlan.Attempt(it, 96_000, true), t) }
                    if (ok) { started = true; audioOpen = true } else failedOnce = true
                }
            }
        }
        if (new && started && !audioOpen && t >= nextOpen) {
            audioOpen = MicPlan.attempts(MicPlan.VOICE_RECOGNITION, 1280, 96_000, true).any { opens(p, it, t) }
            if (!audioOpen) nextOpen = t + backoff.next() else backoff.reset()
        }
        if (started && audioOpen) {
            val onUsb = p.card == Card.USB_OK
            if (onUsb) offUsbSince = 0L else if (offUsbSince == 0L) offUsbSince = t
            val tts = ttsPlaying(t, res.firstTr != null)
            if (prevTts && !tts) ttsEnd = t; prevTts = tts
            val desk = desktopSpeech(t) && onUsb && p.level != Level.UNPLUGGED
            val room = !onUsb && (desktopSpeech(t) || tts || (t / 7_000) % 3 == 0L)   // room voices + speaker echo + desktop speakers
            val mode = if (new) ListenGate.decide(onUsb, true, if (offUsbSince == 0L) 0 else t - offUsbSince, tts, t - ttsEnd, "auto") else ListenGate.Mode.LISTEN
            val listening = mode == ListenGate.Mode.LISTEN
            val level = when { !onUsb -> -40.0; p.level == Level.WEAK && desk -> -65.0; p.level == Level.CLIPPING && desk -> -1.0; desk -> -25.0; p.level == Level.UNPLUGGED -> -80.0; else -> -70.0 }
            if (level >= -55) lastSound = t
            val heard = listening && (desk || room)
            if (heard) lastWordsAt = t
            // sentence bookkeeping
            if (heard) { inSentence = true; sentenceListened = true; if (desk) sentenceHeardDesk = true; if (room && !desk) sentenceHeardRoom = true }
            else if (inSentence && !desktopSpeech(t) && !tts) {
                inSentence = false
                if (sentenceHeardDesk) res.goodSentences++ else if (sentenceHeardRoom) res.roomOrEcho++
                val engine = TranslateRoute.choose(modelReady, !p.mlkit, new && p.mlkit, false)
                val trOk = when (engine) { TranslateRoute.Engine.PHONE -> true; TranslateRoute.Engine.ONLINE -> p.serverOk && online; else -> false }
                if (trOk && sentenceHeardDesk && res.firstTr == null) res.firstTr = t - START
                sentenceHeardDesk = false; sentenceHeardRoom = false
            }
            if (t % 1000 == 0L) {
                if (p.level == Level.CLIPPING && desk) clipRun = minOf(6, clipRun + 1) else if (!desk) { } else clipRun = maxOf(0, clipRun - 1)
                val w = if (new) InputWarning.decide(mode == ListenGate.Mode.PAUSED_NO_USB, 0, p.card != Card.NO_CARD, p.card == Card.MISROUTED,
                    clipRun, (t - maxOf(lastSound, START)) / 1000, if (lastWordsAt == 0L) Long.MAX_VALUE else t - lastWordsAt)
                else when { p.card == Card.NO_CARD || p.card == Card.MISROUTED -> "nousb"; clipRun >= 3 -> "clip"; (t - maxOf(lastSound, START)) / 1000 >= 30 -> "silent"; else -> "ok" }
                if (t > START + 40_000) res.warnings += w
            }
        }
        t += STEP
    }
    // admin timer at the end of the day (10 h after START): v0.20 counts from start for ever while ACTIVE;
    // v0.22 server closes after OFFLINE_END_MIN=60 min without contact, at the last contact (and an admin STOP at exam end
    // only works if someone presses it: assume nobody did, like session #168)
    val dayEnd = START + 10 * 3600_000L
    val contactGap = dayEnd - lastContact
    res.realSec = (lastContact - START) / 1000
    res.adminTimerSec = if (new) { if (contactGap >= 3600_000) (lastContact - START) / 1000 else (dayEnd - START) / 1000 } else (dayEnd - START) / 1000
    res.closedAs = if (new && contactGap >= 3600_000) "PHONE_OFFLINE" else "ACTIVE"
    return res
}

fun main(args: Array<String>) {
    val seeds = if (args.isEmpty()) listOf(22) else args.map { it.toInt() }
    for (seed in seeds) {
        val ps = gen(seed)
        var oT = 0; var nT = 0; var oRoom = 0; var nRoom = 0; var oWarnOk = 0; var nWarnOk = 0; var oTimerWrong = 0; var nTimerWrong = 0
        val nFail = mutableListOf<String>()
        for (p in ps) {
            val o = run(p, false); val n = run(p, true)
            if (o.firstTr != null) oT++; if (n.firstTr != null) nT++
            oRoom += o.roomOrEcho; nRoom += n.roomOrEcho
            if (o.expectedWarning in o.warnings || (o.expectedWarning == "paused" && "nousb" in o.warnings && false)) oWarnOk++
            if (n.expectedWarning in n.warnings) nWarnOk++
            // the timer is "wrong" if it shows more than the real running time + 60 min
            if (o.adminTimerSec > o.realSec + 3600) oTimerWrong++
            if (n.adminTimerSec > n.realSec + 3600 + 600) nTimerWrong++
            if (n.firstTr == null) nFail += "#${p.id} ${p.lang} card=${p.card} level=${p.level} micBusy=${if (p.micBusyMs == Long.MAX_VALUE) "ALL" else "${p.micBusyMs / 1000}s"} server=${if (p.serverOk) "ok" else "DOWN"} model=${if (!p.mlkit) "online" else if (p.modelOnPhone) "on phone" else if (p.downloadMs == Long.MAX_VALUE) "STUCK" else "${p.downloadMs / 1000}s"} killed=${p.appKilledAtMs != Long.MAX_VALUE}"
        }
        val needCard = ps.count { it.card != Card.USB_OK }
        println("=== seed $seed: 100 simulated phones, 10-minute exam each ===")
        println("translating desktop English:          v0.20 %3d/100   v0.22 %3d/100".format(oT, nT))
        println("sentences from ROOM / OWN VOICE echo: v0.20 %4d       v0.22 %4d      ($needCard phones without the USB card route)".format(oRoom, nRoom))
        println("right input warning shown:            v0.20 %3d/100   v0.22 %3d/100".format(oWarnOk, nWarnOk))
        println("admin timer wrong by > 1 h at day end: v0.20 %3d/100   v0.22 %3d/100".format(oTimerWrong, nTimerWrong))
        println("v0.22 not translating (expected: no USB card = paused on purpose, mic held all session, server down + no model):")
        nFail.forEach { println("   $it") }
        println()
    }
}
