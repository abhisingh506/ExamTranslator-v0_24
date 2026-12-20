package com.examtranslator.demo

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * v0.20 — the TRANSLATED voice as an audio file for the admin panel, next to the recorded English.
 *
 * The voice is played by the TTS engine (another app), so Android does not let this app record it. Instead:
 *  1. During the session every piece the voice speaks is logged: text, speech rate, the moment it STARTED and
 *     ended (onStart / onDone; a piece cut by STOP keeps only the part that was heard).
 *  2. After the session (never while one is running — it would delay the live voice) the same voice speaks every
 *     piece again into a file (synthesizeToFile, same voice + rate) and the pieces are put at the moments they
 *     were heard, with silence between them.
 *  3. The track is cut at exactly the same moments as the English recording ([SessionRecorder] parts), so part N
 *     of both covers the same minutes. Files: recordings/t<sid>_<partStart>_<durationMs>.m4a ->
 *     [SessionUploader] -> POST api/device/{uid}/sessions/{sid}/audio-tr.
 *
 * A session that starts while a track is being made stops the work at once; it is done again from the start
 * when the phone is idle (the job file stays until the track is complete).
 *
 * Threads: queued() runs on the main thread, started/ended on a TTS thread, englishPart/end on the capture
 * thread; rendering on its own thread.
 */
object TranslatedTrack {
    private const val TAG = "TranslatedTrack"
    private const val RATE = 24_000              // Google voices are 24 kHz
    private const val BIT_RATE = 48_000
    private const val PART_MS = 300_000L         // only when the English recording failed (no parts to follow)
    private const val SYNTH_TIMEOUT_MS = 20_000L
    private const val MAX_ATTEMPTS = 3

    private class Piece(val id: String, val text: String, val rate: Float) {
        var start = 0L; var end = 0L; var cut = false
    }

    private class Job(val sid: Long, val voice: String?, val lang: String?, val engine: String?) {
        val pieces = LinkedHashMap<String, Piece>()
        val parts = mutableListOf<LongArray>()     // [start epoch ms, duration ms] of the English parts
        var attempts = 0

        fun toJson(): JSONObject = JSONObject()
            .put("sid", sid).put("voice", voice ?: JSONObject.NULL).put("lang", lang ?: JSONObject.NULL)
            .put("engine", engine ?: JSONObject.NULL).put("attempts", attempts)
            .put("parts", JSONArray().also { a -> parts.forEach { a.put(JSONArray().put(it[0]).put(it[1])) } })
            .put("pieces", JSONArray().also { a ->
                pieces.values.filter { it.start > 0 }.forEach { p ->
                    a.put(JSONObject().put("id", p.id).put("text", p.text).put("rate", p.rate.toDouble())
                        .put("start", p.start).put("end", p.end).put("cut", p.cut))
                }
            })

        companion object {
            fun from(o: JSONObject): Job {
                fun str(k: String) = if (o.isNull(k)) null else o.optString(k)
                val j = Job(o.getLong("sid"), str("voice"), str("lang"), str("engine"))
                j.attempts = o.optInt("attempts")
                o.optJSONArray("parts")?.let { a -> for (i in 0 until a.length()) a.optJSONArray(i)?.let { j.parts += longArrayOf(it.getLong(0), it.getLong(1)) } }
                o.optJSONArray("pieces")?.let { a ->
                    for (i in 0 until a.length()) {
                        val p = a.getJSONObject(i)
                        val pc = Piece(p.getString("id"), p.getString("text"), p.optDouble("rate", 1.0).toFloat())
                        pc.start = p.optLong("start"); pc.end = p.optLong("end"); pc.cut = p.optBoolean("cut")
                        j.pieces[pc.id] = pc
                    }
                }
                return j
            }
        }
    }

    private val lock = Any()
    private val jobs = HashMap<Long, Job>()          // sessions still being logged
    private val byId = HashMap<String, Piece>()      // utterance id -> piece (all logged sessions)
    private var active: Job? = null                  // the session new pieces belong to
    @Volatile private var activeSid = 0L             // != 0 -> a session runs: no rendering
    private var appCtx: Context? = null
    private val exec = Executors.newSingleThreadScheduledExecutor()

    fun init(context: Context) {
        synchronized(lock) {
            if (appCtx != null) return
            appCtx = context.applicationContext
        }
        exec.schedule({ safeRun() }, 30, TimeUnit.SECONDS)     // tracks left from before (app closed / session)
    }

    private fun jobDir() = File(appCtx!!.filesDir, "tr-jobs").apply { mkdirs() }
    private fun jobFile(sid: Long) = File(jobDir(), "s$sid.json")

    // ------------------------------------------------------------------ logging (during the session)

    /** START: pieces spoken from now on belong to [sid]. A resumed session continues its saved log. */
    fun begin(sid: Long, voice: String?, lang: String?, engine: String?) {
        activeSid = sid
        synchronized(lock) {
            val saved = try { jobFile(sid).takeIf { it.exists() }?.let { Job.from(JSONObject(it.readText())) } } catch (_: Exception) { null }
            val j = jobs[sid] ?: saved?.let { Job(sid, voice ?: it.voice, lang ?: it.lang, engine ?: it.engine).apply { pieces.putAll(it.pieces); parts.addAll(it.parts) } }
                ?: Job(sid, voice, lang, engine)
            jobs[sid] = j
            active = j
        }
    }

    /** speak(): a piece was given to the voice with this rate. */
    fun queued(id: String, text: String, rate: Float) {
        synchronized(lock) {
            val j = active ?: return
            val p = Piece(id, text, rate)
            j.pieces[id] = p
            byId[id] = p
        }
    }

    fun started(id: String, at: Long) {
        synchronized(lock) { val p = byId[id] ?: return; if (p.start == 0L) p.start = at }
    }

    /** onDone (cut = false) or onStop (cut = true: STOP cut it, only start..at was heard). */
    fun ended(id: String, at: Long, cut: Boolean) {
        synchronized(lock) {
            val p = byId[id] ?: return
            if (p.start > 0 && p.end == 0L) { p.end = at; p.cut = cut }
        }
    }

    /** onError: nothing was heard. */
    fun dropped(id: String) {
        synchronized(lock) { val p = byId[id] ?: return; if (p.end == 0L) p.start = 0 }
    }

    /** SessionRecorder closed an English part (start, duration) -> the translated part covers the same time. */
    fun englishPart(sid: Long, start: Long, durationMs: Long) {
        synchronized(lock) {
            val j = jobs[sid] ?: return
            j.parts += longArrayOf(start, durationMs)
            save(j)                                   // snapshot: the app may be closed before the session ends
        }
    }

    /** The capture thread of [sid] ended (last English part closed). The track is made a moment later. */
    fun end(sid: Long) {
        if (activeSid == sid) activeSid = 0
        // onStop callbacks of tts.stop() arrive after STOP: wait for them
        exec.schedule({
            synchronized(lock) {
                val j = jobs.remove(sid) ?: return@synchronized
                if (active === j) active = null
                j.pieces.keys.forEach { byId.remove(it) }
                if (j.pieces.values.any { it.start > 0 }) save(j) else jobFile(sid).delete()
            }
            safeRun()
        }, 2, TimeUnit.SECONDS)
    }

    private fun save(j: Job) {
        try {
            val f = jobFile(j.sid)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(j.toJson().toString())
            tmp.renameTo(f)
        } catch (e: Exception) { Log.e(TAG, "save job failed", e) }
    }

    // ------------------------------------------------------------------ rendering (phone idle)

    private class Aborted : Exception()

    private fun safeRun() {
        try { runPending() } catch (e: Exception) { Log.e(TAG, "render failed", e) }
    }

    private fun runPending() {
        if (activeSid != 0L) return
        val files = jobDir().listFiles { f -> f.name.matches(Regex("""s\d+\.json""")) }?.sortedBy { it.lastModified() } ?: return
        for (f in files) {
            if (activeSid != 0L) return
            val job = try { Job.from(JSONObject(f.readText())) } catch (_: Exception) { f.delete(); continue }
            if (synchronized(lock) { jobs.containsKey(job.sid) }) continue        // still being logged
            job.attempts++
            if (job.attempts > MAX_ATTEMPTS) { Log.w(TAG, "s${job.sid}: giving up"); f.delete(); continue }
            save(job)
            try {
                if (render(job)) f.delete()
            } catch (_: Aborted) {
                job.attempts--; save(job); return                                    // a session started: later
            }
        }
    }

    /** Returns true when the job is finished (made, or nothing to make), false = try again later. */
    private fun render(job: Job): Boolean {
        val events = job.pieces.values.filter { it.start > 0 && it.text.isNotBlank() }.sortedBy { it.start }
        if (events.isEmpty()) return true
        val parts = job.parts.sortedBy { it[0] }.ifEmpty {
            // no English recording: one track from the first to the last piece, cut every 5 min
            val from = events.first().start
            val to = max(events.maxOf { max(it.end, it.start) }, from) + 3_000
            generateSequence(from) { it + PART_MS }.takeWhile { it < to }.map { longArrayOf(it, min(PART_MS, to - it)) }.toList()
        }
        val voice = Renderer.open(appCtx!!, job) ?: return false
        val outDir = SessionUploader.audioDir(appCtx!!)
        try {
            var ei = 0
            var carry: ShortArray? = null
            for ((idx, p) in parts.withIndex()) {
                val pStart = p[0]; val pDur = p[1]
                val total = pDur * RATE / 1000
                val rec = File(outDir, "t${job.sid}_$pStart.m4a.rec")
                val w = AacFileWriter(rec, RATE, BIT_RATE)
                var ok = false
                try {
                    var pos = 0L
                    fun silence(n: Long) { var left = n; while (left > 0) { val k = min(left, ZERO.size.toLong()).toInt(); w.write(ZERO, k); left -= k } }
                    carry?.let { c -> val n = min(c.size.toLong(), total).toInt(); w.write(c, n); pos += n }
                    carry = null
                    while (ei < events.size && events[ei].start < pStart + pDur) {
                        if (activeSid != 0L) throw Aborted()
                        val e = events[ei++]
                        if (e.start < pStart - 30_000) continue                     // before this part, not heard in it
                        val pcm = voice.speak(e) ?: continue
                        val at = max(pos, (e.start - pStart) * RATE / 1000)
                        if (at >= total) { carry = pcm; continue }
                        silence(at - pos); pos = at
                        val fit = min(pcm.size.toLong(), total - pos).toInt()
                        w.write(pcm, fit); pos += fit
                        if (fit < pcm.size && idx + 1 < parts.size) carry = pcm.copyOfRange(fit, pcm.size)
                    }
                    if (activeSid != 0L) throw Aborted()
                    silence(total - pos)
                    ok = true
                } finally {
                    val made = w.finish()
                    if (ok && made && rec.length() > 0) {
                        val done = File(outDir, "t${job.sid}_${pStart}_$pDur.m4a")
                        if (rec.renameTo(done)) SessionUploader.kick() else rec.delete()
                    } else rec.delete()
                }
            }
            Log.i(TAG, "s${job.sid}: translated track made (${events.size} pieces, ${parts.size} part(s), ${voice.failed} failed)")
            return true
        } finally {
            voice.close()
        }
    }

    private val ZERO = ShortArray(RATE / 10)

    /** A TTS instance of its own (same engine + voice as the live one) that speaks into files. */
    private class Renderer(private val tts: TextToSpeech, private val cache: File) {
        @Volatile private var waitId: String? = null
        @Volatile private var waitOk = false
        @Volatile private var latch: CountDownLatch? = null
        var failed = 0
        private var n = 0

        init {
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {}
                override fun onDone(utteranceId: String) { if (utteranceId == waitId) { waitOk = true; latch?.countDown() } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) { if (utteranceId == waitId) latch?.countDown() }
                override fun onError(utteranceId: String, errorCode: Int) { if (utteranceId == waitId) latch?.countDown() }
                override fun onStop(utteranceId: String, interrupted: Boolean) { if (utteranceId == waitId) latch?.countDown() }
            })
        }

        /** PCM (mono, [RATE]) of one piece as the candidate heard it, or null if the engine failed. */
        fun speak(p: Piece): ShortArray? {
            val f = File(cache, "tr-render.wav")
            f.delete()
            val id = "r${++n}"
            val l = CountDownLatch(1)
            waitId = id; waitOk = false; latch = l
            try { tts.setSpeechRate(p.rate) } catch (_: Exception) { }
            val r = try { tts.synthesizeToFile(p.text, Bundle(), f, id) } catch (_: Exception) { TextToSpeech.ERROR }
            if (r != TextToSpeech.SUCCESS) { failed++; return null }
            if (!l.await(SYNTH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { try { tts.stop() } catch (_: Exception) { }; failed++; return null }
            if (!waitOk) { failed++; return null }
            var pcm = Wav.read(f, RATE) ?: run { failed++; return null }
            f.delete()
            if (p.cut && p.end > p.start) {                  // STOP cut it: only what was heard
                val n = ((p.end - p.start) * RATE / 1000).toInt()
                if (n < pcm.size) pcm = pcm.copyOf(n)
            }
            return pcm
        }

        fun close() { try { tts.stop(); tts.shutdown() } catch (_: Exception) { } }

        companion object {
            fun open(ctx: Context, job: Job): Renderer? {
                val l = CountDownLatch(1)
                var ok = false
                val engine = job.engine          // the engine the live voice used (null = phone default)
                val listener = TextToSpeech.OnInitListener { s -> ok = s == TextToSpeech.SUCCESS; l.countDown() }
                val tts = try { if (engine != null) TextToSpeech(ctx, listener, engine) else TextToSpeech(ctx, listener) } catch (_: Exception) { return null }
                if (!l.await(15, TimeUnit.SECONDS) || !ok) { try { tts.shutdown() } catch (_: Exception) { }; return null }
                try {
                    job.lang?.let { tts.setLanguage(Locale.forLanguageTag(it)) }
                    val v = job.voice?.let { name -> tts.voices.orEmpty().firstOrNull { it.name == name } }
                    if (v != null) tts.voice = v
                } catch (_: Exception) { }
                return Renderer(tts, ctx.cacheDir)
            }
        }
    }
}

/** Reads a PCM WAV (as written by synthesizeToFile) -> 16-bit mono at [outRate]. */
internal object Wav {
    fun read(f: File, outRate: Int): ShortArray? {
        val b = try { f.readBytes() } catch (_: Exception) { return null }
        if (b.size < 12 || String(b, 0, 4, Charsets.US_ASCII) != "RIFF" || String(b, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        var channels = 1; var rate = 0; var bits = 16; var format = 1
        var dataOff = -1; var dataLen = 0
        while (p + 8 <= b.size) {
            val id = String(b, p, 4, Charsets.US_ASCII)
            val len = bb.getInt(p + 4)
            if (id == "fmt " && p + 24 <= b.size) {
                format = bb.getShort(p + 8).toInt(); channels = max(1, bb.getShort(p + 10).toInt())
                rate = bb.getInt(p + 12); bits = bb.getShort(p + 22).toInt()
            } else if (id == "data") {
                dataOff = p + 8
                dataLen = if (len <= 0 || dataOff.toLong() + len > b.size) b.size - dataOff else len   // streamed WAV: size unknown
                break
            }
            if (len < 0 || p.toLong() + 8 + len > b.size) break
            p += 8 + len + (len and 1)
        }
        if (dataOff < 0 || bits != 16 || rate <= 0 || (format != 1 && format != -2)) return null
        val frames = dataLen / (2 * channels)
        val mono = ShortArray(frames) { i ->
            var s = 0
            for (c in 0 until channels) s += bb.getShort(dataOff + (i * channels + c) * 2)
            (s / channels).toShort()
        }
        return resample(mono, rate, outRate)
    }

    private fun resample(x: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to || x.isEmpty()) return x
        val n = (x.size.toLong() * to / from).toInt()
        val step = from.toDouble() / to
        return ShortArray(n) { i ->
            val pos = i * step
            val k = pos.toInt()
            val a = x[min(k, x.size - 1)].toInt(); val b = x[min(k + 1, x.size - 1)].toInt()
            (a + (b - a) * (pos - k)).toInt().toShort()
        }
    }
}
