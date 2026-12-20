package com.examtranslator.demo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * v0.17 — keeps the microphone (USB card) and the network alive while the app is not on the screen.
 *
 * Session #63: twice, for ~10 s, the phone received pure ZERO audio and could not reach the server — exactly
 * when the operator left the app to send a screenshot. Android gives an app in the background silence instead
 * of microphone audio, unless it runs a foreground service of type "microphone". This service does nothing
 * else: it shows the "session running" notification while a session is translating. The capture itself stays
 * in MainActivity.
 *
 * v0.21 (session #164): the service now runs from the moment the app is on the screen with the mic allowed
 * ("standby") until the app is closed — not only while translating. Android 11+ lets an app open the microphone
 * only while it is on the screen OR runs this service, and the service itself may only be started while the app is
 * on the screen. v0.20 started it AFTER opening the mic at START, too late when START arrived with the screen off.
 */
class CaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() { active = false; super.onDestroy() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Exam session", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, CHANNEL)
                .setContentTitle("Exam Translator — ready")
                .setContentText("Mic ready for the exam session. App ko band mat karo.")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .setContentIntent(open)
                .build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, n)
            if (!active) DiagLog.note("APP", "microphone foreground service running (mic allowed even when the app leaves the screen)")
            active = true
        } catch (e: Exception) {
            // e.g. START arrived while the app was not on the screen (Android 12+ does not allow it then)
            DiagLog.warn("foreground service could not start: $e — audio stops if the app leaves the screen")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "session"
        private const val ID = 63

        /** v0.21: true while the service runs in the foreground (a second start from the background could throw). */
        @Volatile var active = false
            private set

        fun start(ctx: Context) {
            if (active) return
            try { ctx.startForegroundService(Intent(ctx, CaptureService::class.java)) }
            catch (e: Exception) { DiagLog.warn("foreground service not started: $e") }
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, CaptureService::class.java)) } catch (_: Exception) { }
        }
    }
}
