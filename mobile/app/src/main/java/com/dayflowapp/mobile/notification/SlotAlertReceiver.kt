package com.dayflowapp.mobile.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dayflowapp.mobile.data.local.ScheduleSlotDao
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.domain.model.Category
import com.dayflowapp.mobile.presentation.widget.WidgetRefresher
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@AndroidEntryPoint
class SlotAlertReceiver : BroadcastReceiver() {

    @Inject
    lateinit var tokenManager: TokenManager

    @Inject
    lateinit var slotDao: ScheduleSlotDao

    @Inject
    lateinit var widgetRefresher: WidgetRefresher

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == SlotNotificationScheduler.ACTION_WIDGET_TICK) {
            Log.d(TAG, "Received widget boundary tick broadcast")
            SlotNotificationScheduler.scheduleNextWidgetTick(context)
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    widgetRefresher.refreshNow()
                } catch (e: Exception) {
                    Log.e(TAG, "Error updating Glance widget on boundary tick", e)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        if (action != SlotNotificationScheduler.ACTION_SLOT_REMINDER) {
            Log.w(TAG, "Ignoring unexpected broadcast action: $action")
            return
        }
        Log.d(TAG, "Received broadcast action: $action")

        // 1. Always reschedule next reminder cycle immediately while broadcast wakelock is active
        SlotNotificationScheduler.scheduleNextReminder(context)

        // 2. Acquire goAsync() so Android does not freeze the process before widget + DB + notify finish
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Always trigger widget refresh on slot boundary (skips cleanly if no widget pinned)
                try {
                    widgetRefresher.refreshNow()
                } catch (e: Exception) {
                    Log.e(TAG, "Error updating Glance widget", e)
                }

                // 3. User login validation
                if (tokenManager.getToken() == null && !tokenManager.isDemoMode()) {
                    Log.d(TAG, "No logged in user; skipping notification")
                    return@launch
                }

                if (!tokenManager.isNotificationsEnabled()) {
                    Log.d(TAG, "Notifications globally disabled by user")
                    return@launch
                }

                val now = LocalDateTime.now()

                // 4. Weekend Mute Check
                val dayOfWeek = now.dayOfWeek
                if (tokenManager.isMuteWeekends() && (dayOfWeek == DayOfWeek.SATURDAY || dayOfWeek == DayOfWeek.SUNDAY)) {
                    Log.d(TAG, "Notification suppressed: Weekend Mute active ($dayOfWeek)")
                    return@launch
                }

                // 5. Active Hours Window (Quiet Hours) Check
                if (tokenManager.isActiveWindowEnabled()) {
                    val currentHour = now.hour
                    val startHour = tokenManager.getNotifyStartHour()
                    val endHour = tokenManager.getNotifyEndHour()

                    val inActiveWindow = if (startHour <= endHour) {
                        currentHour in startHour until endHour
                    } else {
                        currentHour >= startHour || currentHour < endHour
                    }

                    if (!inActiveWindow) {
                        Log.d(TAG, "Notification suppressed: Quiet Hours active (currentHour=$currentHour, window=$startHour-$endHour)")
                        return@launch
                    }
                }

                // 6. Productive-Only Filter Check
                if (tokenManager.isOnlyProductive()) {
                    val minute = now.minute
                    val targetTime = when {
                        minute < 30 -> now.withMinute(30).withSecond(0).withNano(0)
                        else -> now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
                    }
                    val slotKey = targetTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH:mm"))
                    val slot = slotDao.getSlotByKey(slotKey)

                    val isProductive = slot?.isProductive ?: slot?.let {
                        Category.fromString(it.category).defaultProductive
                    } ?: true

                    if (!isProductive) {
                        Log.d(TAG, "Notification suppressed: Productive-only filter active for slot $slotKey (productive=$isProductive)")
                        return@launch
                    }
                }

                SlotNotificationScheduler.postNotification(
                    context = context,
                    title = "DayFlow • Slot Ending Soon",
                    body = "Your current 30-min block finishes in 5 minutes. Tap to record your progress!",
                    notificationId = NOTIFICATION_ID
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error handling slot alert broadcast", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "SlotAlertReceiver"
        const val CHANNEL_ID = SlotNotificationScheduler.CHANNEL_ID
        const val NOTIFICATION_ID = SlotNotificationScheduler.NOTIFICATION_ID
    }
}
