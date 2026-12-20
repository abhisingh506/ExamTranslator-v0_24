package com.examtranslator.demo

import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build

/**
 * v0.21 — the facts that tell WHY a language model does not arrive or the microphone does not open.
 * Session #166 only said "downloading for 951 s"; session #164 only "mic busy / permission?".
 */
object ModelDiag {

    /**
     * ML Kit downloads its models through Android's DownloadManager, inside this app. One line about every download
     * of this app that is not finished: "#41 PAUSED (waiting for network) 0.0/31.4 MB, 812 s old". Empty = none.
     */
    fun downloads(ctx: Context): String {
        val parts = mutableListOf<String>()
        try {
            val enabled = ctx.packageManager.getApplicationEnabledSetting("com.android.providers.downloads")
            if (enabled == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                enabled == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                enabled == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED)
                parts += "Android 'Download Manager' app is DISABLED — enable it: Settings > Apps > show system > Download Manager"
        } catch (_: Exception) { }
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) parts += "DATA SAVER is ON"
        } catch (_: Exception) { }
        try {
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.query(DownloadManager.Query()).use { c ->
                val now = System.currentTimeMillis()
                while (c.moveToNext()) {
                    val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                    val changed = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP))
                    val st = when (status) {
                        DownloadManager.STATUS_PENDING -> "PENDING"
                        DownloadManager.STATUS_RUNNING -> "RUNNING"
                        DownloadManager.STATUS_PAUSED -> "PAUSED (${pauseReason(reason)})"
                        DownloadManager.STATUS_SUCCESSFUL -> "SUCCESSFUL"
                        DownloadManager.STATUS_FAILED -> "FAILED (error $reason)"
                        else -> "status $status"
                    }
                    // finished long ago = an old model, not interesting
                    if (status == DownloadManager.STATUS_SUCCESSFUL && now - changed > 30 * 60_000L) continue
                    parts += "#$id $st %.1f/%s MB, changed %ds ago".format(done / 1048576.0,
                        if (total > 0) "%.1f".format(total / 1048576.0) else "?", (now - changed) / 1000)
                }
            }
        } catch (e: Exception) { parts += "DownloadManager not readable (${e.javaClass.simpleName})" }
        return parts.joinToString(" | ")
    }

    private fun pauseReason(r: Int) = when (r) {
        DownloadManager.PAUSED_WAITING_TO_RETRY -> "waiting to retry"
        DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "waiting for network"
        DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "queued for Wi-Fi"
        else -> "reason $r"
    }

    /**
     * Why AudioRecord could not be opened: is the app on the screen, is another app recording, is a call active.
     * [foreground] comes from the activity's lifecycle.
     */
    fun mic(ctx: Context, am: AudioManager, foreground: Boolean): String {
        val parts = mutableListOf("app ${if (foreground) "ON screen" else "NOT on screen (Android blocks the mic in the background)"}")
        try {
            val recs = am.activeRecordingConfigurations
            parts += if (recs.isEmpty()) "no other recording active"
            else "${recs.size} recording(s) ALREADY active (sources ${recs.joinToString("/") { it.clientAudioSource.toString() }}) — another app / voice assistant holds the mic"
        } catch (_: Exception) { }
        try {
            when (am.mode) {
                AudioManager.MODE_IN_CALL -> parts += "PHONE CALL active"
                AudioManager.MODE_IN_COMMUNICATION -> parts += "VoIP call active (WhatsApp / Meet …)"
                else -> { }
            }
        } catch (_: Exception) { }
        try { if (am.isMicrophoneMute) parts += "microphone MUTED" } catch (_: Exception) { }
        if (Build.VERSION.SDK_INT >= 31) parts += "check the quick-settings 'Microphone access' toggle"
        return parts.joinToString(", ")
    }
}
