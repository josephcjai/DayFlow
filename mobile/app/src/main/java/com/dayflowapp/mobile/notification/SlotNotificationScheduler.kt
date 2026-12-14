package com.dayflowapp.mobile.notification

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dayflowapp.mobile.R
import com.dayflowapp.mobile.presentation.MainActivity
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object SlotNotificationScheduler {
    private const val TAG = "SlotNotificationScheduler"
    const val ACTION_SLOT_REMINDER = "com.dayflowapp.mobile.ACTION_SLOT_REMINDER"
    const val ACTION_WIDGET_TICK = "com.dayflowapp.mobile.ACTION_WIDGET_TICK"
    const val CHANNEL_ID = "dayflow_slot_alerts"
    const val NOTIFICATION_ID = 8801
    private const val TEST_NOTIFICATION_ID = 8802
    private const val REQUEST_CODE = 4201
    private const val WIDGET_TICK_REQUEST_CODE = 4202

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    fun hasNotificationPermission(context: Context): Boolean {
        val enabledInSystem = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (!enabledInSystem) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun nextReminderDateTime(now: LocalDateTime = LocalDateTime.now()): LocalDateTime {
        val minute = now.minute
        // Target next :25 or :55 mark (5 min before :30 and :00 slot boundaries)
        return when {
            minute < 25 -> now.withMinute(25).withSecond(0).withNano(0)
            minute < 55 -> now.withMinute(55).withSecond(0).withNano(0)
            else -> now.plusHours(1).withMinute(25).withSecond(0).withNano(0)
        }
    }

    fun nextWidgetTickDateTime(now: LocalDateTime = LocalDateTime.now()): LocalDateTime {
        // Target next exact :00 or :30 slot boundary so the home-screen widget flips cleanly on time
        return if (now.minute < 30) {
            now.withMinute(30).withSecond(0).withNano(0)
        } else {
            now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        }
    }

    fun nextReminderLabel(is24Hour: Boolean = false): String {
        val next = nextReminderDateTime()
        val pattern = if (is24Hour) "HH:mm" else "h:mm a"
        return next.format(DateTimeFormatter.ofPattern(pattern))
    }

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "DayFlow Slot Reminders"
            val descriptionText = "Reminders 5 minutes before your focus slots end"
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
                enableVibration(true)
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun postNotification(
        context: Context,
        title: String,
        body: String,
        notificationId: Int = NOTIFICATION_ID
    ): Boolean {
        if (!hasNotificationPermission(context)) {
            Log.w(TAG, "Cannot post notification: POST_NOTIFICATIONS permission or system notifications disabled")
            return false
        }
        createNotificationChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dayflow)
            .setColor(0xFF38BDF8.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        return try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(notificationId, notification)
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException posting notification", e)
            false
        }
    }

    fun sendTestNotification(context: Context): Boolean {
        return postNotification(
            context = context,
            title = "DayFlow • Reminders Active",
            body = "Notifications are working! Your next slot boundary reminder is scheduled for ${nextReminderLabel()}.",
            notificationId = TEST_NOTIFICATION_ID
        )
    }

    fun scheduleNextReminder(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, SlotAlertReceiver::class.java).apply {
            action = ACTION_SLOT_REMINDER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val targetDateTime = nextReminderDateTime()
        val triggerMillis = targetDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        Log.d(TAG, "Scheduling next slot reminder for $targetDateTime ($triggerMillis)")

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent
                    )
                } else {
                    Log.w(TAG, "Exact alarm permission not granted; falling back to inexact setAndAllowWhileIdle")
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent
                    )
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerMillis,
                    pendingIntent
                )
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarm permission not granted, falling back", e)
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerMillis,
                pendingIntent
            )
        }
    }

    fun cancelReminder(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, SlotAlertReceiver::class.java).apply {
            action = ACTION_SLOT_REMINDER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
        Log.d(TAG, "Cancelled slot reminders")
    }

    fun scheduleNextWidgetTick(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, SlotAlertReceiver::class.java).apply {
            action = ACTION_WIDGET_TICK
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            WIDGET_TICK_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val targetDateTime = nextWidgetTickDateTime()
        val triggerMillis = targetDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        Log.d(TAG, "Scheduling next widget boundary tick for $targetDateTime ($triggerMillis)")

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent
                    )
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerMillis,
                    pendingIntent
                )
            }
        } catch (e: SecurityException) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerMillis,
                pendingIntent
            )
        }
    }

    fun cancelWidgetTick(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, SlotAlertReceiver::class.java).apply {
            action = ACTION_WIDGET_TICK
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            WIDGET_TICK_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
        Log.d(TAG, "Cancelled widget boundary ticks")
    }
}
