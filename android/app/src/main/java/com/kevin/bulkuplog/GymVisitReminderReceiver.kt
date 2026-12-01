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
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class GymVisitReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            GymVisitReminders.ACTION_ALARM -> {
                val type = intent.getIntExtra(GymVisitReminders.EXTRA_TYPE, 0)
                val day = intent.getLongExtra(GymVisitReminders.EXTRA_DAY, Long.MIN_VALUE)
                val at = intent.getLongExtra(GymVisitReminders.EXTRA_AT, 0L)
                GymVisitReminders.deliver(context, type, day, at)
            }
            GymVisitReminders.ACTION_POSTPONE -> {
                if (intent.getBooleanExtra(GymVisitReminders.EXTRA_TEST, false)) GymVisitReminders.showTestPostponed(context)
                else GymVisitReminders.postpone(context, intent.getLongExtra(GymVisitReminders.EXTRA_DAY, Long.MIN_VALUE))
            }
            GymVisitReminders.ACTION_LEFT -> {
                if (intent.getBooleanExtra(GymVisitReminders.EXTRA_TEST, false)) GymVisitReminders.dismissTest(context)
                else GymVisitReminders.markLeft(context, intent.getLongExtra(GymVisitReminders.EXTRA_DAY, Long.MIN_VALUE))
            }
            else -> GymVisitReminders.scheduleNext(context)
        }
    }
}

/** Office departure reminders for a 16:00 weekday gym arrival and a ten-minute commute. */
object GymVisitReminders {
    const val ACTION_ALARM = "com.kevin.bulkuplog.GYM_VISIT_ALARM"
    const val ACTION_POSTPONE = "com.kevin.bulkuplog.GYM_VISIT_POSTPONE"
    const val ACTION_LEFT = "com.kevin.bulkuplog.GYM_VISIT_LEFT"
    const val EXTRA_TYPE = "type"
    const val EXTRA_DAY = "day"
    const val EXTRA_AT = "at"
    const val EXTRA_TEST = "test"

    private const val TYPE_PREPARE = 1
    private const val TYPE_LEAVE = 2
    private const val PREFS = "gym_visit_reminders"
    private const val ENABLED = "enabled"
    private const val DEFER_DAY = "defer_day"
    private const val DEFER_AT = "defer_at"
    private const val LEFT_DAY = "left_day"
    private const val CHANNEL = "gym_visit_v1"
    private const val NOTIFICATION_ID = 4100
    private const val TEST_NOTIFICATION_ID = 4101
    private const val MINUTE = 60_000L
    private val TIME_FORMAT = DateTimeFormatter.ofPattern("H:mm")

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(ENABLED, enabled).apply()
        scheduleNext(context)
        WorkoutReminders.scheduleNext(context) // Re-evaluate the weekday 16:00 quote slot.
        if (!enabled) NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    fun exactAlarmAllowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || alarmManager(context).canScheduleExactAlarms()

    fun notificationsEnabled(context: Context): Boolean {
        ensureChannel(context)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun scheduleNext(context: Context) {
        ensureChannel(context)
        for (type in TYPE_PREPARE..TYPE_LEAVE) {
            val alarm = alarmManager(context)
            val operation = alarmIntent(context, type)
            alarm.cancel(operation)
            if (!isEnabled(context)) continue
            val next = nextOccurrence(context, type) ?: continue
            val scheduled = PendingIntent.getBroadcast(
                context, 300 + type,
                Intent(context, GymVisitReminderReceiver::class.java)
                    .setAction(ACTION_ALARM)
                    .putExtra(EXTRA_TYPE, type)
                    .putExtra(EXTRA_DAY, next.first)
                    .putExtra(EXTRA_AT, next.second),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (exactAlarmAllowed(context)) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.second, scheduled)
            } else {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.second, scheduled)
            }
        }
    }

    fun deliver(context: Context, type: Int, day: Long, scheduledAt: Long) {
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toEpochDay()
        val maxAge = if (type == TYPE_PREPARE) 15 * MINUTE else 45 * MINUTE
        if (isEnabled(context) && day == today && prefs(context).getLong(LEFT_DAY, Long.MIN_VALUE) != day &&
            type in TYPE_PREPARE..TYPE_LEAVE && scheduledAt > 0 && now - scheduledAt in 0..maxAge
        ) show(context, type, day)
        scheduleNext(context)
    }

    fun postpone(context: Context, day: Long) {
        if (!isEnabled(context) || day != LocalDate.now().toEpochDay() ||
            prefs(context).getLong(LEFT_DAY, Long.MIN_VALUE) == day) return
        val now = System.currentTimeMillis()
        val currentAt = prefs(context).takeIf { it.getLong(DEFER_DAY, Long.MIN_VALUE) == day }
            ?.getLong(DEFER_AT, 0L) ?: 0L
        val newAt = maxOf(now, currentAt) + 30 * MINUTE
        val cutoff = LocalDate.now().atTime(20, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (newAt > cutoff) return
        prefs(context).edit().putLong(DEFER_DAY, day).putLong(DEFER_AT, newAt).apply()
        scheduleNext(context)
        if (!notificationsEnabled(context)) return
        val depart = formatTime(newAt)
        val arrive = formatTime(newAt + 10 * MINUTE)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle("출발 시간을 미뤘어요")
            .setContentText("$depart 사무실 출발 · $arrive 헬스장 도착 목표")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }

    fun markLeft(context: Context, day: Long) {
        if (day != LocalDate.now().toEpochDay()) return
        prefs(context).edit().putLong(LEFT_DAY, day).apply()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        scheduleNext(context)
    }

    fun showTest(context: Context) = show(
        context, TYPE_LEAVE, LocalDate.now().toEpochDay(), true
    )

    fun showTestPostponed(context: Context) {
        if (!notificationsEnabled(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle("30분 미루기 테스트 완료")
            .setContentText("실제 운동 알림 시간은 바뀌지 않았어요.")
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()
        NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
    }

    fun dismissTest(context: Context) {
        NotificationManagerCompat.from(context).cancel(TEST_NOTIFICATION_ID)
    }

    private fun show(context: Context, type: Int, day: Long, test: Boolean = false) {
        if (!notificationsEnabled(context)) return
        val isPrepare = type == TYPE_PREPARE
        val title = if (test) "헬스장 출발 알림 테스트"
            else if (isPrepare) "운동 갈 준비할 시간" else "헬스장으로 출발할 시간"
        val message = if (isPrepare) "오후 4시 도착 목표예요. 사무실 일을 마무리해요."
            else "지금 사무실에서 출발하면 약 10분 뒤 도착해요."
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
        if (!isPrepare) {
            builder.addAction(0, "출발했어", actionIntent(context, ACTION_LEFT, day, test))
            builder.addAction(0, "30분 미루기", actionIntent(context, ACTION_POSTPONE, day, test))
        }
        NotificationManagerCompat.from(context).notify(
            if (test) TEST_NOTIFICATION_ID else NOTIFICATION_ID, builder.build()
        )
    }

    private fun nextOccurrence(context: Context, type: Int): Pair<Long, Long>? {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val pref = prefs(context)
        for (offset in 0..7) {
            val date = today.plusDays(offset.toLong())
            if (date.dayOfWeek.value > 5 || pref.getLong(LEFT_DAY, Long.MIN_VALUE) == date.toEpochDay()) continue
            val time = if (type == TYPE_PREPARE) LocalTime.of(15, 30) else LocalTime.of(15, 50)
            val normalAt = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
            val at = if (type == TYPE_LEAVE && pref.getLong(DEFER_DAY, Long.MIN_VALUE) == date.toEpochDay())
                pref.getLong(DEFER_AT, normalAt) else normalAt
            if (at > now + 1000L) return date.toEpochDay() to at
        }
        return null
    }

    private fun actionIntent(context: Context, action: String, day: Long, test: Boolean): PendingIntent {
        val intent = Intent(context, GymVisitReminderReceiver::class.java)
            .setAction(action)
            .setData(Uri.parse("bulkuplog://gym/${action.substringAfterLast('.')}/$day/${if (test) "test" else "real"}"))
            .putExtra(EXTRA_DAY, day)
            .putExtra(EXTRA_TEST, test)
        return PendingIntent.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun alarmIntent(context: Context, type: Int): PendingIntent = PendingIntent.getBroadcast(
        context, 300 + type,
        Intent(context, GymVisitReminderReceiver::class.java).setAction(ACTION_ALARM),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 4100, Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun formatTime(at: Long): String =
        Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalTime().format(TIME_FORMAT)

    private fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "헬스장 출발 알림", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "평일 오후 4시 헬스장 도착을 위한 준비와 출발 알림"
                enableVibration(true)
            }
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)
}
