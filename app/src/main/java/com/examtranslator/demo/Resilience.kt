package com.examtranslator.demo

/**
 * v0.21 — the decisions that make a session start (and keep running) on phones that misbehave.
 * Pure Kotlin, no Android classes, so it is tested off the phone (see tools/devsim: 100 simulated phones).
 *
 * Session #164 (OPPO CPH2059, Android 11): the microphone could not be opened at START. v0.20 tried 3 sources once,
 * gave up, and waited for "INPUT TEST + admin Stop/Start" — the candidate heard nothing until the app was killed
 * and opened again. Now the session starts anyway and the capture thread keeps re-opening the input (every source,
 * two buffer sizes, with and without the USB preference) until it works.
 *
 * Session #166 (Samsung SM-A075F, Android 16, also #78): ML Kit's Arabic model "downloading" for 950 s, Hindi and
 * Tagalog before it never finished either. v0.20 waited for it for ever. Now: while the phone model is not ready the
 * server translates online (fallback), a watchdog asks ML Kit every 10 s whether the model is in fact on the phone
 * (the download callback can be lost) and starts the download again every 60 s.
 */
object StartGate {

    /** Everything autoStart() needs to know, in one value. */
    data class State(
        val langKnown: Boolean,
        val inputTestRunning: Boolean,
        val langSwitching: Boolean,
        val micPermission: Boolean,
        val speechModelReady: Boolean,
        val speechModelFailed: Boolean,
        val hasPhoneModel: Boolean,          // ML Kit has a model for this language (false: Malayalam)
        val phoneModelReady: Boolean,
        val phoneModelFailed: Boolean,
        val onlineAvailable: Boolean,        // the server translates this language now (online-only or fallback)
        val recognizerRetryAt: Long = 0L,    // Vosk Recognizer could not be created: next try not before this
        val now: Long = 0L
    )

    /** null = START now; otherwise the wait code sent to the admin panel. */
    fun decide(s: State): String? = when {
        !s.langKnown -> "lang_unknown"
        s.inputTestRunning -> "input_test"
        s.langSwitching -> "lang_loading"
        !s.micPermission -> "mic_permission"
        !s.speechModelReady -> if (s.speechModelFailed) "speech_model_failed" else "speech_model"
        !s.phoneModelReady && !s.onlineAvailable -> when {
            !s.hasPhoneModel -> "tr_online"
            s.phoneModelFailed -> "tr_model_failed"
            else -> "tr_model"
        }
        s.now < s.recognizerRetryAt -> "recognizer_failed"
        else -> null
    }
}

/** Which engine translates the next sentence. */
object TranslateRoute {
    enum class Engine { PHONE, ONLINE, NONE }

    /**
     * [onlineFirst]: the server is the normal engine for this language (Malayalam, TRANSLATE_ONLINE_LANGS).
     * [onlineFallback]: the server may translate it while the phone model is not ready (v0.21).
     * [onlinePaused]: the server failed twice in a row — use the phone for 30 s if the phone can.
     */
    fun choose(phoneReady: Boolean, onlineFirst: Boolean, onlineFallback: Boolean, onlinePaused: Boolean): Engine = when {
        onlineFirst && !(onlinePaused && phoneReady) -> Engine.ONLINE
        phoneReady -> Engine.PHONE
        onlineFirst || onlineFallback -> Engine.ONLINE      // paused or not: it is the only engine there is
        else -> Engine.NONE
    }
}

/** Ways to open the microphone, in the order they are tried. Sources are MediaRecorder.AudioSource values. */
object MicPlan {
    const val DEFAULT = 0
    const val MIC = 1
    const val CAMCORDER = 5
    const val VOICE_RECOGNITION = 6
    const val VOICE_COMMUNICATION = 7
    const val UNPROCESSED = 9

    data class Attempt(val source: Int, val bufferBytes: Int, val preferUsb: Boolean)

    /**
     * [quick] = the first pass only (used on the main thread at START); the capture thread uses the full plan.
     * Pass 1: every source with the 3 s buffer, on the USB card if there is one.
     * Pass 2: a small buffer and no preferred device — some phones refuse a big buffer or a forced route.
     * VOICE_COMMUNICATION is last: it adds echo cancelling / noise suppression, which hurts recognition.
     */
    fun attempts(saved: Int, minBuf: Int, bigBuf: Int, usbPresent: Boolean, quick: Boolean = false): List<Attempt> {
        val order = listOf(saved, VOICE_RECOGNITION, MIC, DEFAULT, UNPROCESSED, CAMCORDER, VOICE_COMMUNICATION).distinct()
        val big = maxOf(minBuf, bigBuf)
        val small = maxOf(minBuf, minOf(bigBuf, minBuf * 2))
        val pass1 = order.map { Attempt(it, big, usbPresent) }
        if (quick) return pass1.take(3)
        val pass2 = order.map { Attempt(it, small, false) }
        return (pass1 + pass2).distinct()
    }
}

/** Growing pause between retries: 0.7 s, 1.1 s, 1.8 s, 2.9 s, 3 s … */
class Backoff(private val firstMs: Long = 700, private val maxMs: Long = 3000, private val factor: Double = 1.6) {
    private var next = firstMs
    var tries = 0
        private set
    fun next(): Long { val n = next; next = minOf(maxMs, (next * factor).toLong()); tries++; return n }
    fun reset() { next = firstMs; tries = 0 }
}

/**
 * Looks after an ML Kit model that is "downloading". Called from the 5-second status poll.
 * PROBE: ask ML Kit whether the model is on the phone (and translate a test word) — the download task's callback
 *        is sometimes never delivered although the file arrived.
 * RETRY: start the download again (a stuck DownloadManager entry is replaced).
 */
class ModelWatchdog(
    private val probeEveryMs: Long = 10_000,
    private val retryEveryMs: Long = 60_000,
    private val maxRetries: Int = 6
) {
    enum class Action { NONE, PROBE, RETRY }

    private var startedAt = -1L
    private var lastProbeAt = 0L
    private var lastRetryAt = 0L
    var retries = 0
        private set
    val active get() = startedAt >= 0

    fun start(now: Long) { startedAt = now; lastProbeAt = now; lastRetryAt = now; retries = 0 }
    fun stop() { startedAt = -1 }
    fun waitedMs(now: Long) = if (startedAt < 0) 0L else now - startedAt

    fun tick(now: Long): Action {
        if (startedAt < 0) return Action.NONE
        if (retries < maxRetries && now - lastRetryAt >= retryEveryMs) {
            lastRetryAt = now; lastProbeAt = now; retries++
            return Action.RETRY
        }
        if (now - lastProbeAt >= probeEveryMs) { lastProbeAt = now; return Action.PROBE }
        return Action.NONE
    }
}

/** Per-language model state for the admin panel: "hi:1,tl:1,ja:0,ar:d,ur:f" (1 ready, d downloading, f failed, 0 not on phone). */
object ModelReport {
    fun encode(states: Map<String, Char>): String = states.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
}

/**
 * v0.21 — what the speech recognizer may hear (session #164: OPPO without its USB card).
 * The phone's own microphone hears the ROOM: people talking next to it ("this device that they have is listening to
 * you") and the phone's OWN translated voice from its speaker — 6 of 14 lines began 0.1–0.4 s after the Malayalam
 * voice started ("Minnesota never give up in america" = the voice saying "മിനസോട്ട…"), a feedback loop.
 *  - PAUSED_NO_USB: [requireUsb] and the capture is not on the USB card for more than [graceMs] -> nothing is
 *    recognised (the phone mic is never translated in an exam). Server REQUIRE_USB=0 for demos without a card.
 *  - MUTE_ECHO: the input can hear the phone's speaker (not on USB, or [echoGuard] = "always" for a USB card whose
 *    output leaks into its mic-in) and the voice is speaking, or stopped less than [tailMs] ago -> silence instead.
 */
object ListenGate {
    enum class Mode { LISTEN, MUTE_ECHO, PAUSED_NO_USB }

    fun decide(
        onUsb: Boolean, requireUsb: Boolean, notUsbForMs: Long,
        ttsTalking: Boolean, msSinceTtsEnd: Long, echoGuard: String,
        graceMs: Long = 3000, tailMs: Long = 400
    ): Mode {
        if (requireUsb && !onUsb && notUsbForMs >= graceMs) return Mode.PAUSED_NO_USB
        val echoRisk = when (echoGuard) { "off" -> false; "always" -> true; else -> !onUsb }
        if (echoRisk && (ttsTalking || msSinceTtsEnd < tailMs)) return Mode.MUTE_ECHO
        return Mode.LISTEN
    }
}

/**
 * v0.22 — which warning the phone shows about its input (the code is also sent to the admin panel).
 * Order matters: the first match wins. "weak" (v0.21, session #168): the level is under the silence line but the
 * recognizer still finds words — the desktop audio arrives, far too low; v0.20 called that "no desktop sound".
 */
object InputWarning {
    fun decide(
        paused: Boolean, zeroBlocks: Int, usbPresent: Boolean, wrongRoute: Boolean, clipRun: Int,
        silentSec: Long, msSinceWords: Long
    ): String = when {
        paused -> "paused"
        zeroBlocks > 20 -> "zero"
        !usbPresent -> "nousb"
        wrongRoute -> "nousb"
        clipRun >= 3 -> "clip"
        silentSec >= 10 && msSinceWords < 30_000 -> "weak"
        silentSec >= 30 -> "silent"
        else -> "ok"
    }
}

/**
 * v0.22 (session #169, Samsung S938B, Arabic): the teacher spoke without stopping, the Arabic voice is longer than the
 * English, and the voice queue only grew: 15 sentences waiting, the candidate heard each translation 30–40 s late.
 * v0.21 only made the voice at most 25 % faster. Now:
 *  - the backlog is measured in SECONDS of speech still to come (not in number of pieces);
 *  - the voice speeds up with it: 1.0× up to 3 s, then up to 1.5× (Google voices stay clear up to ~1.6×);
 *  - above [maxLagMs] (server TTS_MAX_LAG_SEC, default 15 s) the waiting sentences are skipped and the newest is
 *    spoken: a translation 40 s late is useless in a timed exam. Skipped lines stay in the transcript / admin.
 *  - a sentence identical to one still waiting is not queued twice ("Isn't he playing cricket." ×3).
 */
class VoiceBacklog(startCharsPerSec: Double = 12.0) {
    /** chars per second of THIS voice at 1.0×, learned from every piece spoken (Arabic ~10, Hindi ~13 …). */
    @Volatile var charsPerSec = startCharsPerSec
        private set
    private data class Item(val id: String, val key: String?, val chars: Int, val rate: Float)
    private val waiting = ArrayDeque<Item>()
    private var current: Item? = null
    private var currentStart = 0L

    private fun durMs(i: Item) = (i.chars / (charsPerSec * i.rate) * 1000).toLong()

    /** [sentenceKey] only on a sentence's first piece (for repeats). */
    @Synchronized fun queued(id: String, text: String, rate: Float, sentenceKey: String?) { waiting.addLast(Item(id, sentenceKey, text.length, rate)) }
    @Synchronized fun started(id: String, now: Long) {
        val it = waiting.firstOrNull { w -> w.id == id } ?: return
        waiting.remove(it); current = it; currentStart = now
    }
    @Synchronized fun ended(id: String, now: Long = 0L) {
        val c = current
        if (c?.id == id) {
            val secs = (now - currentStart) / 1000.0
            // a full piece of 8+ chars spoken in a plausible time: learn the voice's speed
            if (now > 0 && c.chars >= 8 && secs in 0.4..30.0)
                charsPerSec = (0.7 * charsPerSec + 0.3 * (c.chars / (secs * c.rate))).coerceIn(5.0, 30.0)
            current = null
        }
        waiting.removeAll { it.id == id }
    }
    @Synchronized fun clear() { waiting.clear(); current = null }
    @Synchronized fun waitingSentences() = waiting.count { it.key != null }

    /** Seconds of voice still to come: everything waiting + the rest of the piece being spoken. */
    @Synchronized fun backlogMs(now: Long): Long {
        val rest = current?.let { maxOf(0L, durMs(it) - (now - currentStart)) } ?: 0L
        return rest + waiting.sumOf { durMs(it) }
    }

    @Synchronized fun isWaiting(sentenceKey: String) = waiting.any { it.key == sentenceKey }

    companion object {
        fun key(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

        fun rateFor(backlogMs: Long): Float = when {
            backlogMs <= 3_000 -> 1.0f
            backlogMs <= 6_000 -> 1.15f
            backlogMs <= 10_000 -> 1.3f
            else -> 1.5f
        }

        /** true = skip what is waiting and speak the newest (0 = never skip). */
        fun mustCatchUp(backlogMs: Long, maxLagMs: Long) = maxLagMs > 0 && backlogMs > maxLagMs
    }
}

/**
 * v0.22 (session #169): a speaker who never pauses for 280 ms produced 10–16 s "sentences" (50+ words): the voice
 * starts only after the whole run, and on-phone translation of such run-ons is poor. The pause needed to cut gets
 * shorter the longer the sentence already is.
 */
object SegmentPolicy {
    fun pauseFor(speechMs: Long, baseMs: Int): Int = when {
        speechMs < 6_000 -> baseMs
        speechMs < 10_000 -> minOf(baseMs, 160)
        else -> minOf(baseMs, 100)
    }
}
