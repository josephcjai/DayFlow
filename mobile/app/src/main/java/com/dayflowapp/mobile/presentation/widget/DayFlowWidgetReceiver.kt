package com.dayflowapp.mobile.presentation.widget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import com.dayflowapp.mobile.notification.SlotNotificationScheduler

class DayFlowWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DayFlowWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        SlotNotificationScheduler.scheduleNextWidgetTick(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        SlotNotificationScheduler.cancelWidgetTick(context)
    }
}
