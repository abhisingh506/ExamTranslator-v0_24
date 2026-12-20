package com.examtranslator.demo

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v0.16 — diagnostic log of one admin session ("black box").
 *
 * Everything needed to understand a problem afterwards without the phone in hand: phone + app + speech model,
 * the audio devices Android sees, which input source / device the capture really uses, the input level every
 * 5 s, every Vosk result with per-word confidence, what the noise filter removed and why, joined fragments,
 * translation time / engine / errors, voice start, USB re-plugs and every automatic recovery.
 *
 * One text file per session: files/logs/s<sessionId>.log, one line per event:
 *     16:11:55.204 ASR   final wait=612ms lag=0ms words=[no:0.98 left:1.00 turns:0.91]
 * It is uploaded in pieces to POST /api/device/<uid>/sessions/<id>/log?offset=<bytes already on the server>
 * (every 15 s while a session runs, at STOP, and at app start for anything left over). The server only appends
 * a piece that starts exactly at its current file size, so a retry can never duplicate or lose lines.
 * Admin panel -> Sessions -> View -> "Debug log (.txt)".
 *
 * Thread-safe. Logging never throws and never blocks the audio thread on the network.
 *
 * v0.19 — session #78 (Samsung A07, Urdu) left an EMPTY log: the log only began when translation began, and that
 * phone never got that far. Now the log covers everything before START as well:
 *  - [note]: set-up events (app start, speech model unpack, language model download, voice, permission, network).
 *    They are kept in memory too and copied to the top of every new session log, so the log of a session shows
 *    what happened on the phone BEFORE the admin pressed START.
 *  - [begin] is called as soon as the phone sees the admin's session, not when translation starts, and writes a
 *    phone report ([phoneInfo]): Android, memory, free storage, Google Play services, network.
 *  - a crash is written to the log (or to last-crash.txt and into the next log).
 *  - the upload also carries app version / speech model / voice, so the admin header is filled without any sentence.
 */
object DiagLog {
    private const val TAG = "DiagLog"
    private const val MAX_FILE_BYTES = 3L * 1024 * 1024       // ~4 h of a busy session; then only WARN/ERR lines
    private const val MAX_CHUNK = 200 * 1024
    private const val KEEP_DAYS = 5L
    private val NAME = Regex("""s(\d+)\.log""")

    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)

    private var dir: File? = null
    private var store: DeviceStore? = null
    private var started = false
    private var current: File? = null          // file of the running session (guarded by lock)
    private var currentSize = 0L

    @Volatile var sessionId = -1L
        private set

    // v0.19
    private const val CRASH_FILE = "last-crash.txt"
    private const val MAX_NOTES = 60
    private val notes = ArrayDeque<String>()   // set-up events, already formatted (guarded by lock)
    private var appCtx: Context? = null
    /** Sent with every log piece -> admin header "App / Speech model / Voice" even if no sentence was ever saved. */
    @Volatile var asrModel: String? = null
    @Volatile var ttsVoice: String? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (started) return
            started = true
            val app = context.applicationContext
            appCtx = app
            store = DeviceStore(app)
            dir = File(app.filesDir, "logs").apply { mkdirs() }
            exec.scheduleWithFixedDelay({ safeUpload() }, 5, 15, TimeUnit.SECONDS)
            installCrashHandler()
        }
    }

    /**
     * Start (or continue) the log of [id]. v0.19: called when the phone first SEES the session; calling it again
     * for the same session (when translation really starts) changes nothing.
     */
    fun begin(id: Long) {
        var earlier: List<String> = emptyList()
        var crash: String? = null
        synchronized(lock) {
            val d = dir ?: return
            val f = File(d, "s$id.log")
            if (sessionId == id && current == f) return
            current = f
            currentSize = if (f.exists()) f.length() else 0L
            sessionId = id
            earlier = notes.toList()
            crash = try { File(d, CRASH_FILE).takeIf { it.exists() }?.let { c -> c.readText().also { c.delete() } } } catch (_: Exception) { null }
        }
        log("SESS", "===== log start ${dayFmt.format(Date())} session #$id app ${BuildConfig.VERSION_NAME} " +
            "(${BuildConfig.VERSION_CODE}) ${DeviceStore.modelInfo()} =====")
        log("PHONE", phoneInfo())
        crash?.let { raw("---- the app CRASHED before this session:\n$it\n") }
        if (earlier.isNotEmpty()) raw("---- what happened on the phone before this session (set-up) ----\n" +
            earlier.joinToString("") + "---- end of set-up history ----\n")
        kick()
    }

    /** True while the log of [id] is open (the phone has seen that session). */
    fun isOpen(id: Long) = sessionId == id

    /**
     * v0.19: a set-up event (model, voice, permission, network). Written to the running session's log, and kept
     * in memory so that it also appears at the top of the NEXT session's log.
     */
    fun note(tag: String, msg: String) {
        try {
            val line = "${fmt.format(Date())} ${tag.padEnd(5)} ${msg.replace('\n', ' ')}\n"
            synchronized(lock) {
                notes.addLast(line)
                while (notes.size > MAX_NOTES) notes.removeFirst()
            }
            raw(line)
        } catch (e: Exception) { Log.e(TAG, "note failed", e) }
    }

    /** Append text as it is (already has its own time stamps / line ends). */
    private fun raw(text: String) {
        try {
            synchronized(lock) {
                val f = current ?: return
                f.appendText(text, Charsets.UTF_8)
                currentSize += text.toByteArray(Charsets.UTF_8).size
            }
        } catch (e: Exception) { Log.e(TAG, "raw failed", e) }
    }

    /** One line about the phone: what differs between a phone where it works and one where it does not. */
    fun phoneInfo(): String {
        val c = appCtx ?: return "?"
        fun <T> safe(f: () -> T): T? = try { f() } catch (_: Exception) { null }
        val mem = safe {
            val mi = android.app.ActivityManager.MemoryInfo()
            (c.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
            "RAM ${mi.availMem / 1048576}/${mi.totalMem / 1048576} MB free" + if (mi.lowMemory) " LOW-MEMORY" else ""
        }
        val disk = safe { "storage ${c.filesDir.usableSpace / 1048576} MB free" }
        val gms = safe {
            val pi = c.packageManager.getPackageInfo("com.google.android.gms", 0)
            "Google Play services ${pi.versionName}" + if (pi.applicationInfo?.enabled == false) " DISABLED" else ""
        } ?: "Google Play services NOT INSTALLED (language models cannot be downloaded)"
        val saver = safe { if ((c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode) "POWER SAVING ON" else null }
        // v0.22: with battery optimisation ON, MIUI / ColorOS / One UI may stop the app in the background -> phone OFFLINE
        val batt = safe { if (!(c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(c.packageName)) "BATTERY OPTIMISATION ON (Android may stop the app)" else null }
        return listOfNotNull(
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}", "Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})",
            "cpu ${android.os.Build.SUPPORTED_ABIS.joinToString("/")}", mem, disk, gms, "network ${network()}", saver, batt,
            "phone language ${Locale.getDefault().toLanguageTag()}"
        ).joinToString(" • ")
    }

    /** "wifi+internet", "mobile, NOT validated", "NONE" … */
    fun network(): String = try {
        val cm = appCtx?.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (caps == null) "NONE" else {
            val kind = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
            kind + (if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "" else " (NO INTERNET on it)") +
                (if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) " +vpn" else "")
        }
    } catch (e: Exception) { "? (${e.javaClass.simpleName})" }

    /** A crash is the one problem the app cannot report afterwards — write it down before the process dies. */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val text = "${fmt.format(Date())} ERR   APP CRASHED on thread ${t.name}: " +
                    Log.getStackTraceString(e).lines().filter { it.isNotBlank() }.take(25).joinToString(" | ") + "\n"
                synchronized(lock) {
                    val f = current
                    if (f != null) f.appendText(text, Charsets.UTF_8)
                    else dir?.let { File(it, CRASH_FILE).appendText("${dayFmt.format(Date())} $text", Charsets.UTF_8) }
                }
            } catch (_: Throwable) { }
            previous?.uncaughtException(t, e)
        }
    }

    /** The session stopped: later lines (late translations) still go to its file until the next [begin]. */
    fun end() {
        log("SESS", "===== log end =====")
        kick()
    }

    fun log(tag: String, msg: String) {
        try {
            synchronized(lock) {
                val f = current ?: return
                val important = tag == "WARN" || tag == "ERR" || tag == "SESS"
                if (currentSize > MAX_FILE_BYTES && !important) return
                val line = "${fmt.format(Date())} ${tag.padEnd(5)} ${msg.replace('\n', ' ')}\n"
                f.appendText(line, Charsets.UTF_8)
                currentSize += line.toByteArray(Charsets.UTF_8).size
            }
        } catch (e: Exception) { Log.e(TAG, "log failed", e) }
    }

    fun warn(msg: String) = log("WARN", msg)
    fun err(msg: String) = log("ERR", msg)

    /** Upload now (called at STOP), without waiting for the 15 s timer. */
    fun kick() { exec.execute { safeUpload() } }

    // ------------------------------------------------------------------ upload

    private fun safeUpload() {
        try { upload() } catch (e: Exception) { Log.e(TAG, "upload failed", e) }
    }

    private fun upload() {
        val d = dir ?: return
        val st = store ?: return
        if (!st.isRegistered) return
        val files = d.listFiles { f -> NAME.matches(f.name) }?.sortedBy { it.lastModified() } ?: return
        val now = System.currentTimeMillis()
        for (f in files) {
            val sid = NAME.matchEntire(f.name)!!.groupValues[1].toLong()
            val isCurrent = synchronized(lock) { current == f }
            val offFile = File(d, "s$sid.off")
            var offset = try { offFile.readText().trim().toLong() } catch (_: Exception) { 0L }
            var gone = false
            // send everything that is new, piece by piece
            while (true) {
                val len = f.length()
                if (offset > len) offset = 0L
                if (offset == len) break
                val chunk = ByteArray(minOf(MAX_CHUNK.toLong(), len - offset).toInt())
                RandomAccessFile(f, "r").use { it.seek(offset); it.readFully(chunk) }
                val meta = "&app=${Uri.encode(BuildConfig.VERSION_NAME)}" +
                    (if (isCurrent) (asrModel?.let { "&asr=${Uri.encode(it)}" } ?: "") + (ttsVoice?.let { "&voice=${Uri.encode(it)}" } ?: "") else "")
                val r = post(st, "api/device/${Uri.encode(st.deviceUid)}/sessions/$sid/log?offset=$offset$meta", chunk) ?: return
                when {
                    r.first in 200..299 -> offset += chunk.size
                    // the server has a different length (lost answer / restored backup): continue from its size
                    r.first == 409 && r.second in 0..len && r.second != offset -> offset = r.second
                    r.first in 400..499 && r.first != 408 && r.first != 429 -> { gone = true; break }   // session deleted
                    else -> return                                                                      // server trouble: later
                }
                offFile.writeText(offset.toString())
            }
            val old = now - f.lastModified() > KEEP_DAYS * 24 * 3600_000L
            if (!isCurrent && (gone || old || (offset == f.length() && now - f.lastModified() > 10 * 60_000L))) {
                f.delete(); offFile.delete()
            }
        }
    }

    /** Returns (HTTP status, server's file size or -1), or null if the server could not be reached. */
    private fun post(st: DeviceStore, path: String, bytes: ByteArray): Pair<Int, Long>? {
        return try {
            val conn = (URL(st.baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 20_000
                useCaches = false
                doOutput = true
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setFixedLengthStreamingMode(bytes.size)
            }
            try {
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
                val size = json.optLong("size", json.optJSONObject("error")?.optJSONObject("fields")?.optLong("size", -1L) ?: -1L)
                code to size
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }
}
