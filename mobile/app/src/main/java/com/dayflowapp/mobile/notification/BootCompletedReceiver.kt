package com.dayflowapp.mobile.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Dedicated exported receiver for system BOOT_COMPLETED broadcasts only.
 * Separated from internal SlotAlertReceiver so third-party apps cannot forge slot alarms.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) {
            Log.w(TAG, "Ignoring unexpected broadcast action: ${intent.action}")
            return
        }
        Log.d(TAG, "Device boot completed; rescheduling DayFlow slot reminder and widget tick")
        SlotNotificationScheduler.scheduleNextReminder(context)
        SlotNotificationScheduler.scheduleNextWidgetTick(context)
    }

    companion object {
        private const val TAG = "BootCompletedReceiver"
    }
}
