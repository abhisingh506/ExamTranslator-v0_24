package com.examtranslator.demo

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v0.8 — sends the session's translated text and recorded audio to the admin panel.
 *
 *  - Text: every translated sentence is queued ([addLine]) and posted in batches to
 *    POST api/device/{uid}/sessions/{sid}/lines. The queue is also saved to a file, so nothing is
 *    lost if the network is down or the app is closed; each line has a random id, so retries never
 *    create duplicates on the server.
 *  - Audio: finished .m4a parts from [SessionRecorder] are posted to
 *    POST api/device/{uid}/sessions/{sid}/audio?part=..&duration_ms=.. and deleted from the phone
 *    after the server confirms.
 *
 * Everything runs on one background thread: every 5 s, and immediately after [kick].
 *
 * v0.10 — latency: a line carries src_start / src_end / asr_at / tr_at (epoch ms). It is held back until
 * the translated voice starts ([markSpoken] adds tts_at = T3) or TTS gives up ([release]); after
 * [VOICE_WAIT_MS] it is sent anyway, so text never gets stuck. The batch also reports the ASR model.
 */
object SessionUploader {

    private const val TAG = "SessionUploader"
    private const val QUEUE_FILE = "pending-lines.json"
    private const val MAX_BATCH = 100
    private const val HOLD = "_hold_until"            // local only, never sent
    private const val VOICE_WAIT_MS = 90_000L         // long TTS queues (long passages) still get their T3
    private val PART_NAME = Regex("""^s(\d+)_(\d+)_(\d+)\.m4a$""")
    /** v0.20: translated voice track, same parts as the English (TranslatedTrack). An old server answers 404 -> dropped. */
    private val TR_PART_NAME = Regex("""^t(\d+)_(\d+)_(\d+)\.m4a$""")

    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val pending = mutableListOf<Pair<Long, JSONObject>>()   // guarded by `pending`
    private var store: DeviceStore? = null
    private var appDir: File? = null
    private var started = false

    @Volatile var lastError: String? = null
        private set

    /** Vosk model name (assets/model-en-us/uuid), sent with every text batch -> shown per session in admin. */
    @Volatile var asrModel: String? = null

    /** TTS voice in use (v0.12: voice name, e.g. "ar-xa-x-arz-local", "+ (network)" if online-only) or "missing:<lang>". */
    @Volatile var ttsVoice: String? = null

    fun init(context: Context) {
        synchronized(this) {
            if (started) return
            started = true
            val app = context.applicationContext
            store = DeviceStore(app)
            appDir = app.filesDir
            loadQueue()
            exec.scheduleWithFixedDelay({ safeFlush() }, 3, 5, TimeUnit.SECONDS)
        }
    }

    /** Folder where SessionRecorder writes audio parts. */
    fun audioDir(context: Context) = File(context.applicationContext.filesDir, "recordings").apply { mkdirs() }

    /**
     * Queue one translated sentence (translated = null if translation failed).
     * extra = timing fields (english_raw, src_start, src_end, asr_at, tr_at). waitForVoice = hold the line
     * until TTS starts speaking it (utterance id = [id]) so tts_at (T3) is included.
     */
    fun addLine(
        sessionId: Long, id: String, english: String, translated: String?,
        atMs: Long = System.currentTimeMillis(), extra: JSONObject? = null, waitForVoice: Boolean = false
    ) {
        if (sessionId <= 0 || english.isBlank()) return
        val line = JSONObject()
            .put("id", id)
            .put("english", english)
            .put("translated", translated ?: JSONObject.NULL)
            .put("at", atMs)
        extra?.let { e -> e.keys().forEach { k -> line.put(k, e.get(k)) } }
        if (waitForVoice) line.put(HOLD, System.currentTimeMillis() + VOICE_WAIT_MS)
        synchronized(pending) { pending.add(sessionId to line) }
        kick()
    }

    /** TTS onStart for utterance [id] -> T3. */
    fun markSpoken(id: String, atMs: Long) {
        if (update(id) { if (!it.has("tts_at")) it.put("tts_at", atMs); it.remove(HOLD) }) kick()
    }

    /** TTS error / stopped / not spoken -> send the line without T3. */
    fun release(id: String) {
        if (update(id) { it.remove(HOLD) }) kick()
    }

    /** v0.14: session stopped -> nothing more will be spoken; send every waiting line now (without T3). */
    fun releaseAll() {
        val any = synchronized(pending) {
            var n = 0
            pending.forEach { if (it.second.has(HOLD)) { it.second.remove(HOLD); n++ } }
            n > 0
        }
        if (any) kick()
    }

    private fun update(id: String, fn: (JSONObject) -> Unit): Boolean = synchronized(pending) {
        val line = pending.firstOrNull { it.second.optString("id") == id }?.second ?: return@synchronized false
        fn(line); true
    }

    /** Upload now (e.g. a new audio part is ready). */
    fun kick() { exec.execute { safeFlush() } }

    /** Lines + audio parts still waiting for upload (shown on the dashboard). */
    fun pendingCount(): Int {
        val lines = synchronized(pending) { pending.size }
        val parts = appDir?.let { File(it, "recordings").listFiles { f -> f.name.endsWith(".m4a") }?.size } ?: 0
        return lines + parts
    }

    // ------------------------------------------------------------------ worker

    private fun safeFlush() {
        try { flush() } catch (e: Exception) { Log.e(TAG, "flush failed", e) }
    }

    private fun flush() {
        val st = store ?: return
        persistQueue()
        if (!flushLines(st)) return          // offline -> try again later
        flushAudio(st)
        cleanup()
    }

    /** Returns false if the server was not reachable. */
    private fun flushLines(st: DeviceStore): Boolean {
        while (true) {
            val now = System.currentTimeMillis()
            // pick + serialise under the lock: TTS callbacks change lines from another thread
            var sid = 0L
            var batch: List<Pair<Long, JSONObject>> = emptyList()
            var body = ""
            synchronized(pending) {
                val ready = pending.filter { it.second.optLong(HOLD, 0L) <= now }
                if (ready.isEmpty()) return true
                sid = ready.first().first
                batch = ready.filter { it.first == sid }.take(MAX_BATCH)
                val arr = JSONArray()
                batch.forEach { arr.put(JSONObject(it.second.toString()).apply { remove(HOLD) }) }
                body = JSONObject().put("lines", arr)
                    .put("asr_model", asrModel ?: JSONObject.NULL)
                    .put("tts_voice", ttsVoice ?: JSONObject.NULL)
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .toString()
            }
            val r = post(st, "api/device/${Uri.encode(st.deviceUid)}/sessions/$sid/lines",
                "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8), null)
            if (r == null) return false                        // network error
            if (r in 200..299 || isPermanent(r)) {             // saved, or session no longer exists
                synchronized(pending) { pending.removeAll(batch.toSet()) }
                persistQueue()
                lastError = if (r in 200..299) null else "Text for session $sid rejected (HTTP $r)"
            } else {
                lastError = "Text upload failed (HTTP $r)"
                return false
            }
        }
    }

    private fun flushAudio(st: DeviceStore) {
        val dir = File(appDir ?: return, "recordings")
        // English first, then the translated track (v0.20)
        val parts = dir.listFiles { f -> PART_NAME.matches(f.name) || TR_PART_NAME.matches(f.name) }
            ?.sortedWith(compareBy<File>({ it.name.startsWith("t") }, { it.name })) ?: return
        for (f in parts) {
            val tr = f.name.startsWith("t")
            val m = (if (tr) TR_PART_NAME else PART_NAME).matchEntire(f.name) ?: continue
            val (sid, part, dur) = m.destructured
            val r = post(st, "api/device/${Uri.encode(st.deviceUid)}/sessions/$sid/${if (tr) "audio-tr" else "audio"}?part=$part&duration_ms=$dur",
                "audio/mp4", null, f)
            if (r == null) return
            if (r in 200..299 || isPermanent(r)) {
                f.delete()
                lastError = if (r in 200..299) null else "Audio part rejected (HTTP $r)"
            } else {
                lastError = "Audio upload failed (HTTP $r)"
                return
            }
        }
    }

    /** 4xx except timeout / rate limit: retrying will never succeed (e.g. admin deleted the session). */
    private fun isPermanent(code: Int) = code in 400..499 && code != 408 && code != 429

    /** Remove broken recordings (app killed mid-part) and very old parts so the phone never fills up. */
    private fun cleanup() {
        val dir = File(appDir ?: return, "recordings")
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            val age = now - f.lastModified()
            if (f.name.endsWith(".rec") && age > 6 * 3600_000L) f.delete()
            else if (f.name.endsWith(".m4a") && age > 7 * 24 * 3600_000L) f.delete()
        }
    }

    /** POST bytes or a file. Returns the HTTP status, or null if the server could not be reached. */
    private fun post(st: DeviceStore, path: String, contentType: String, bytes: ByteArray?, file: File?): Int? {
        return try {
            val conn = (URL(st.baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 60_000
                useCaches = false
                doOutput = true
                setRequestProperty("Content-Type", contentType)
                setRequestProperty("Accept", "application/json")
                setFixedLengthStreamingMode(bytes?.size?.toLong() ?: file!!.length())
            }
            try {
                conn.outputStream.use { out ->
                    if (bytes != null) out.write(bytes) else file!!.inputStream().use { it.copyTo(out, 64 * 1024) }
                }
                val code = conn.responseCode
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() }
                code
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            lastError = "Upload: server not reachable"
            null
        }
    }

    // ------------------------------------------------------------------ queue file

    private fun queueFile() = appDir?.let { File(it, QUEUE_FILE) }

    private fun persistQueue() {
        val f = queueFile() ?: return
        val text = synchronized(pending) {
            if (pending.isEmpty()) null
            else JSONArray().also { arr -> pending.forEach { (sid, line) -> arr.put(JSONObject().put("sid", sid).put("line", line)) } }.toString()
        }
        try {
            if (text == null) { f.delete(); return }
            val tmp = File(f.parentFile, "$QUEUE_FILE.tmp")
            tmp.writeText(text)
            tmp.renameTo(f)
        } catch (e: Exception) { Log.e(TAG, "save queue failed", e) }
    }

    private fun loadQueue() {
        val f = queueFile() ?: return
        if (!f.exists()) return
        try {
            val arr = JSONArray(f.readText())
            synchronized(pending) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    pending.add(o.getLong("sid") to o.getJSONObject("line"))
                }
            }
        } catch (e: Exception) { Log.e(TAG, "load queue failed", e); f.delete() }
    }
}
