package com.kevin.bulkuplog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service behind one rest period.
 *
 * The ongoing notification uses Android's own countdown chronometer, so the seconds keep ticking
 * even if this process is throttled, and a progress bar that shrinks as the rest runs out. When
 * the rest ends it posts a separate heads-up "rest over" notification with sound and vibration.
 */
class RestTimerService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var endAt = 0L
    private var total = 0L
    private var nextText: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            val left = endAt - System.currentTimeMillis()
            if (left <= 0) {
                finishRest()
                return
            }
            notificationManager().notify(ONGOING_ID, ongoing(left))
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRest()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                endAt = intent.getLongExtra(EXTRA_END, 0L)
                total = intent.getLongExtra(EXTRA_TOTAL, 0L).coerceAtLeast(1L)
                nextText = intent.getStringExtra(EXTRA_NEXT)
                ensureChannels(this)
                val left = (endAt - System.currentTimeMillis()).coerceAtLeast(0L)
                ServiceCompat.startForeground(
                    this,
                    ONGOING_ID,
                    ongoing(left),
                    if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
                )
                // A new rest replaces any "rest over" banner left from the previous one.
                notificationManager().cancel(DONE_ID)
                handler.removeCallbacks(ticker)
                handler.post(ticker)
            }
        }
        return START_NOT_STICKY
    }

    private fun ongoing(left: Long): Notification {
        val endLabel = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(endAt))
        val max = 1000
        val remaining = ((left.toDouble() / total) * max).toInt().coerceIn(0, max)
        return NotificationCompat.Builder(this, CHANNEL_REST)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle(getString(R.string.rest_title))
            .setContentText(getString(R.string.rest_ends_at, endLabel))
            // The system draws and ticks this countdown itself.
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setWhen(endAt)
            .setShowWhen(true)
            // Bar shrinks from full to empty as the rest runs out.
            .setProgress(max, remaining, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setColor(ContextCompat.getColor(this, R.color.accent))
            .setContentIntent(openApp())
            .addAction(0, getString(R.string.stop), stopIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun finishRest() {
        handler.removeCallbacks(ticker)
        val done = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle(getString(R.string.rest_done_title))
            .setContentText(nextText?.takeIf { it.isNotBlank() } ?: getString(R.string.rest_done_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_SOUND)
            .setVibrate(VIBRATION)
            .setAutoCancel(true)
            .setTimeoutAfter(DONE_TIMEOUT_MS)
            .setColor(ContextCompat.getColor(this, R.color.accent))
            .setContentIntent(openApp())
            .build()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // On screen, the page already shows its own alert; don't ring twice.
        if (!MainActivity.visible) notificationManager().notify(DONE_ID, done)
        stopSelf()
    }

    private fun stopRest() {
        handler.removeCallbacks(ticker)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this, 1,
        Intent(this, RestTimerService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun notificationManager() = getSystemService(NotificationManager::class.java)

    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val EXTRA_END = "end"
        private const val EXTRA_TOTAL = "total"
        private const val EXTRA_NEXT = "next"
        private const val CHANNEL_REST = "rest"
        // Version 2 rings through Do Not Disturb as an alarm. A channel's sound and DND settings
        // are fixed once created, so the old one is replaced instead of edited.
        private const val CHANNEL_DONE = "rest_done_alarm"
        private const val CHANNEL_DONE_OLD = "rest_done"
        private const val ONGOING_ID = 1
        private const val DONE_ID = 2
        private const val TICK_MS = 1000L
        private const val DONE_TIMEOUT_MS = 2 * 60_000L
        private val VIBRATION = longArrayOf(0, 400, 150, 400, 150, 400)

        fun start(context: Context, endEpochMs: Long, totalMs: Long, nextText: String?) {
            val intent = Intent(context, RestTimerService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_END, endEpochMs)
                .putExtra(EXTRA_TOTAL, totalMs)
                .putExtra(EXTRA_NEXT, nextText)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RestTimerService::class.java).setAction(ACTION_STOP))
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel(CHANNEL_DONE_OLD)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_REST,
                    context.getString(R.string.channel_rest),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DONE,
                    context.getString(R.string.channel_rest_done),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    // Honoured only when the app has Do Not Disturb access.
                    setBypassDnd(true)
                    enableVibration(true)
                    vibrationPattern = VIBRATION
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                }
            )
        }
    }
}
