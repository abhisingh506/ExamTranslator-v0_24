package com.examtranslator.demo

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.util.Locale
import java.util.UUID

/**
 * Device identity + settings saved on the phone.
 *
 * Device ID: Android ID (Settings.Secure.ANDROID_ID). IMEI cannot be read by normal apps on
 * Android 10+, so Android ID is used instead — unique per device, stays the same after the app
 * is reinstalled (changes only on factory reset).
 */
class DeviceStore(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("device", Context.MODE_PRIVATE)

    @get:SuppressLint("HardwareIds")
    val deviceUid: String
        get() {
            val androidId = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
            if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c") return androidId
            // very rare fallback: random id generated once and kept
            return prefs.getString(KEY_FALLBACK_ID, null) ?: UUID.randomUUID().toString().replace("-", "").take(16)
                .also { prefs.edit().putString(KEY_FALLBACK_ID, it).apply() }
        }

    var deviceName: String
        get() = prefs.getString(KEY_NAME, null) ?: defaultName()
        set(v) = prefs.edit().putString(KEY_NAME, v.trim()).apply()

    var isRegistered: Boolean
        get() = prefs.getBoolean(KEY_REGISTERED, false)
        set(v) = prefs.edit().putBoolean(KEY_REGISTERED, v).apply()

    /** API server address, editable from the registration screen. */
    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, null) ?: BuildConfig.API_BASE_URL
        set(v) = prefs.edit().putString(KEY_BASE_URL, normaliseUrl(v)).apply()

    companion object {
        private const val KEY_NAME = "device_name"
        private const val KEY_REGISTERED = "registered"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_FALLBACK_ID = "fallback_id"

        fun defaultName(): String {
            val maker = Build.MANUFACTURER.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            return if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else "$maker ${Build.MODEL}"
        }

        fun modelInfo() = "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}"

        fun normaliseUrl(raw: String): String {
            var u = raw.trim()
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
            if (!u.endsWith("/")) u += "/"
            return u
        }
    }
}
