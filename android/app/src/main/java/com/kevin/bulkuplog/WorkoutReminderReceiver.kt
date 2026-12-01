package com.kevin.bulkuplog

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Daily workout messages at 08:00–24:00 KST, including when the app is closed. */
class WorkoutReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!WorkoutReminders.isEnabled(context)) return
        if (intent.action == WorkoutReminders.ACTION_REMINDER) {
            val scheduledAt = intent.getLongExtra(WorkoutReminders.EXTRA_AT, 0L)
            val age = System.currentTimeMillis() - scheduledAt
            try {
                if (scheduledAt > 0 && age in 0 until 2 * 60 * 60_000L) {
                    WorkoutReminders.show(
                        context,
                        intent.getLongExtra(WorkoutReminders.EXTRA_DAY, 0L),
                        intent.getIntExtra(WorkoutReminders.EXTRA_SLOT, 0)
                    )
                }
            } finally {
                WorkoutReminders.scheduleNext(context)
            }
        } else {
            WorkoutReminders.scheduleNext(context)
        }
    }
}

object WorkoutReminders {
    const val ACTION_REMINDER = "com.kevin.bulkuplog.WORKOUT_REMINDER"
    const val EXTRA_AT = "at"
    const val EXTRA_DAY = "day"
    const val EXTRA_SLOT = "slot"
    private const val PREFS = "workout_reminders"
    private const val ENABLED = "enabled"
    private const val CHANNEL = "workout_quotes_v1"
    private val ZONE = ZoneId.of("Asia/Seoul")
    private val HOURS = intArrayOf(8, 10, 12, 14, 16, 18, 20, 22, 24)

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        if (enabled) scheduleNext(context) else alarmManager(context).cancel(pendingIntent(context))
    }

    fun scheduleNext(context: Context) {
        if (!isEnabled(context)) return
        ensureChannel(context)
        val now = System.currentTimeMillis()
        val today = Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate()
        for (day in listOf(today, today.plusDays(1))) {
            HOURS.forEachIndexed { index, hour ->
                if (hour == 16 && day.dayOfWeek.value <= 5 && GymVisitReminders.isEnabled(context)) return@forEachIndexed
                val at = day.atStartOfDay(ZONE).plusHours(hour.toLong()).toInstant().toEpochMilli()
                if (at > now + 1000L) {
                    val intent = Intent(context, WorkoutReminderReceiver::class.java)
                        .setAction(ACTION_REMINDER)
                        .putExtra(EXTRA_AT, at)
                        .putExtra(EXTRA_DAY, day.toEpochDay())
                        .putExtra(EXTRA_SLOT, index)
                    val operation = PendingIntent.getBroadcast(
                        context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    alarmManager(context).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                    return
                }
            }
        }
    }

    fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun showTest(context: Context) {
        val today = LocalDate.now(ZONE).toEpochDay()
        show(context, today, 0)
    }

    fun show(context: Context, day: Long, slot: Int) {
        ensureChannel(context)
        if (!notificationsEnabled(context)) return
        val lines = JSONArray(context.assets.open("workout_lines.json").bufferedReader().use { it.readText() })
        val index = Math.floorMod(day * HOURS.size + slot, lines.length().toLong()).toInt()
        val line = lines.getString(index)
        val openApp = PendingIntent.getActivity(
            context, 2, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle(context.getString(R.string.workout_title))
            .setContentText(line)
            .setStyle(NotificationCompat.BigTextStyle().bigText(line))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .build()
        NotificationManagerCompat.from(context).notify((day * HOURS.size + slot).toInt(), notification)
    }

    private fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL, context.getString(R.string.channel_workout), NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "매일 08시부터 자정까지 두 시간마다"
                enableVibration(true)
            }
        )
    }

    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun pendingIntent(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, WorkoutReminderReceiver::class.java).setAction(ACTION_REMINDER),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
