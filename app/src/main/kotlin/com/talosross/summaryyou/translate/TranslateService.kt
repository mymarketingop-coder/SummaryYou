package com.talosross.summaryyou.translate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.talosross.summaryyou.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the translation going while other apps are used, and tells when it is finished. */
class TranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(WORK, getString(R.string.translate_channel), NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(DONE, getString(R.string.translate_done_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        startForeground(ID, progress(PdfTranslator.state.value))
        if (!watching) {
            watching = true
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "summaryyou:translate")
                .apply { acquire(6 * 60 * 60 * 1000L) }
            scope.launch {
                PdfTranslator.state.collect { state ->
                    if (state.running) {
                        manager.notify(ID, progress(state))
                    } else {
                        if (state.message != getString(R.string.translate_cancelled)) {
                            manager.notify(ID + 1, finished(state))
                        }
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun openApp(): PendingIntent? = packageManager.getLaunchIntentForPackage(packageName)?.let {
        PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun progress(state: TranslationState): Notification = NotificationCompat.Builder(this, WORK)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(getString(R.string.translate_channel))
        .setContentText(state.message)
        .setProgress(100, (state.progress * 100).toInt(), false)
        .setOnlyAlertOnce(true)
        .setContentIntent(openApp())
        .build()

    private fun finished(state: TranslationState): Notification {
        val tap = state.result?.let {
            PendingIntent.getActivity(this, 1, viewPdf(it), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } ?: openApp()
        return NotificationCompat.Builder(this, DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.translate_channel))
            .setContentText(state.message)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ID = 301
        private const val WORK = "translation"
        private const val DONE = "translation_done"
        fun start(context: Context) {
            context.startForegroundService(Intent(context, TranslateService::class.java))
        }
    }
}

fun viewPdf(uri: android.net.Uri): Intent = Intent(Intent.ACTION_VIEW)
    .setDataAndType(uri, "application/pdf")
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
