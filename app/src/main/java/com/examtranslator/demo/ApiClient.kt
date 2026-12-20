package com.examtranslator.demo

import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Tiny REST client for the Exam Translator API (no extra libraries, no auth in demo mode).
 * Calls run on a background thread; callbacks arrive on the main thread.
 */
class ApiClient(private val store: DeviceStore) {

    sealed class Result {
        data class Ok(val json: JSONObject) : Result()
        data class Err(
            val httpStatus: Int,           // 0 = no network / server unreachable
            val code: String,
            val message: String,
            val fields: JSONObject? = null
        ) : Result()
    }

    /** First start: save device name + device ID in the database. Safe to call again (updates). */
    fun register(deviceName: String, cb: (Result) -> Unit) =
        request(
            "POST", "api/device/register",
            JSONObject()
                .put("device_uid", store.deviceUid)
                .put("device_name", deviceName)
                .put("model", DeviceStore.modelInfo())
                .put("app_version", BuildConfig.VERSION_NAME),
            cb
        )

    /** Polled every few seconds: assigned candidate + active session (if admin started one). */
    fun status(inputState: String = "", inputDb: Double = -90.0, wait: String = "", models: String = "", engine: String = "", cb: (Result) -> Unit) =
        request(
            "GET", "api/device/${Uri.encode(store.deviceUid)}/status?v=${Uri.encode(BuildConfig.VERSION_NAME)}" +
                // v0.16: while translating, tell the admin panel whether desktop audio is arriving
                (if (inputState.isEmpty()) "" else "&in=${Uri.encode(inputState)}&db=${Math.round(inputDb)}") +
                // v0.19: a session was started but the phone is not translating yet — tell the admin why
                (if (wait.isEmpty()) "" else "&wait=${Uri.encode(wait)}") +
                // v0.21: which language models are on the phone ("hi:1,ar:d"), and "fallback" while the server translates
                (if (models.isEmpty()) "" else "&m=${Uri.encode(models)}") +
                (if (engine.isEmpty()) "" else "&tr=${Uri.encode(engine)}"),
            null, cb
        )

    /** v0.10: glossary (corrections + fixed translations). Fetched when status.glossary_rev changes. */
    fun glossary(cb: (Result) -> Unit) =
        request("GET", "api/device/${Uri.encode(store.deviceUid)}/glossary", null, cb)

    /**
     * v0.14: online translation by the server (languages without an on-device model, e.g. Malayalam, or languages
     * the admin switched to online translation). Own single thread: sentences are translated one after the other,
     * and a slow status poll can never delay a translation. Short timeouts — a late translation is useless.
     */
    fun translate(text: String, target: String, fallback: Boolean = false, cb: (Result) -> Unit) =
        request(
            "POST", "api/device/${Uri.encode(store.deviceUid)}/translate",
            // v0.21: fallback = the phone has a model for this language but it is not downloaded yet
            JSONObject().put("text", text).put("target", target).put("fallback", fallback), cb,
            pool = translateExecutor, connectMs = 2500, readMs = 5000
        )

    private fun request(
        method: String, path: String, body: JSONObject?, cb: (Result) -> Unit,
        pool: ExecutorService = executor, connectMs: Int = 8000, readMs: Int = 10000
    ) {
        val base = store.baseUrl
        pool.execute {
            val result = try {
                val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = connectMs
                    readTimeout = readMs
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                    if (body != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                }
                try {
                    if (body != null) conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val status = conn.responseCode
                    val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    val json = try { if (text.isNotBlank()) JSONObject(text) else JSONObject() } catch (e: Exception) { JSONObject() }
                    if (status in 200..299 && json.optBoolean("success", false)) {
                        Result.Ok(json)
                    } else {
                        val e = json.optJSONObject("error")
                        Result.Err(
                            status,
                            e?.optString("code")?.takeIf { it.isNotBlank() } ?: "HTTP_$status",
                            e?.optString("message")?.takeIf { it.isNotBlank() } ?: "Server error ($status)",
                            e?.optJSONObject("fields")
                        )
                    }
                } finally {
                    // the response was read to the end above, so the connection goes back to the keep-alive pool;
                    // disconnect() would close it and every translation would pay a new TLS handshake (~0.2–0.5 s)
                    if (pool !== translateExecutor) conn.disconnect()
                }
            } catch (e: Exception) {
                Result.Err(0, "NETWORK", "Server se connect nahi ho paya. Internet / server address check karo.")
            }
            main.post { cb(result) }
        }
    }

    companion object {
        private val executor: ExecutorService = Executors.newFixedThreadPool(2)
        // v0.18: two at a time. With one, a sentence waited for the one before it: session #65 (Malayalam, online)
        // had translations of 1–2.6 s arriving every ~2 s. The order of the sentences is kept by the caller
        // (MainActivity.deliverInOrder), not by this pool.
        private val translateExecutor: ExecutorService = Executors.newFixedThreadPool(2)
        private val main = Handler(Looper.getMainLooper())
    }
}
