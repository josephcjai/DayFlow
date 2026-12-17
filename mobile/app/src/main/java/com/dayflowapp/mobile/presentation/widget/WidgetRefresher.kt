package com.dayflowapp.mobile.presentation.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.glance.appwidget.updateAll
import com.dayflowapp.mobile.data.local.ScheduleSlotEntity
import com.dayflowapp.mobile.domain.util.DateTimeUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class WidgetSlotDisplay(
    val slot: ScheduleSlotEntity?,
    val displayTitle: String,
    val isUpcoming: Boolean,
    val displaySlotKey: String
)

@Singleton
open class WidgetRefresher @Inject constructor(
    @ApplicationContext private val context: Context?
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Any()
    private var pendingRefreshJob: Job? = null

    /**
     * Coalesces rapid back-to-back slot writes/syncs into a single Glance widget update,
     * and skips Glance/WorkManager spin-up completely when no DayFlow widget is pinned.
     */
    open fun refreshAsync() {
        val ctx = context ?: return
        synchronized(refreshLock) {
            pendingRefreshJob?.cancel()
            pendingRefreshJob = scope.launch {
                delay(DEBOUNCE_MS)
                refreshNowInternal(ctx)
            }
        }
    }

    open suspend fun refreshNow() {
        val ctx = context ?: return
        synchronized(refreshLock) {
            pendingRefreshJob?.cancel()
            pendingRefreshJob = null
        }
        refreshNowInternal(ctx)
    }

    private suspend fun refreshNowInternal(ctx: Context) {
        try {
            val appWidgetManager = AppWidgetManager.getInstance(ctx)
            val widgetIds = appWidgetManager.getAppWidgetIds(
                ComponentName(ctx, DayFlowWidgetReceiver::class.java)
            )
            if (widgetIds.isEmpty()) {
                return
            }
            DayFlowWidget().updateAll(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "Widget refresh skipped/failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "WidgetRefresher"
        private const val DEBOUNCE_MS = 250L

        /**
         * Selects the slot to render on the home-screen widget:
         * 1. Active current 30-min block if it has either plannedTask or actualTask.
         * 2. Otherwise, the next upcoming scheduled slot later today ("Up Next").
         * 3. Otherwise, an empty "Available 30-min block" state for currentSlotKey.
         */
        fun selectWidgetDisplaySlot(
            currentSlotKey: String,
            todayDatePrefix: String,
            allSlots: List<ScheduleSlotEntity>
        ): WidgetSlotDisplay {
            val currentSlot = allSlots.firstOrNull { it.slotKey == currentSlotKey }
            val currentTitle = currentSlot?.let { resolveTitle(it) }.orEmpty()
            if (currentSlot != null && currentTitle.isNotBlank()) {
                return WidgetSlotDisplay(
                    slot = currentSlot,
                    displayTitle = currentTitle,
                    isUpcoming = false,
                    displaySlotKey = currentSlot.slotKey
                )
            }

            val nextTodaySlot = allSlots
                .asSequence()
                .filter {
                    it.slotKey.startsWith(todayDatePrefix) &&
                        it.slotKey > currentSlotKey &&
                        resolveTitle(it).isNotBlank()
                }
                .minByOrNull { it.slotKey }

            if (nextTodaySlot != null) {
                return WidgetSlotDisplay(
                    slot = nextTodaySlot,
                    displayTitle = resolveTitle(nextTodaySlot),
                    isUpcoming = true,
                    displaySlotKey = nextTodaySlot.slotKey
                )
            }

            return WidgetSlotDisplay(
                slot = null,
                displayTitle = "",
                isUpcoming = false,
                displaySlotKey = currentSlotKey
            )
        }

        private fun resolveTitle(slot: ScheduleSlotEntity): String {
            return slot.plannedTask.trim().ifBlank { slot.actualTask.trim() }
        }

        /**
         * Compact time-range label so header title, time range, and refresh button
         * never overflow horizontally on a 3x2 (180dp) home-screen widget.
         */
        fun formatWidgetTimeRange(startTime: LocalTime, endTime: LocalTime, is24Hour: Boolean): String {
            if (is24Hour) {
                return "${DateTimeUtils.formatTimeLabel(startTime, true)} - ${DateTimeUtils.formatTimeLabel(endTime, true)}"
            }
            val startPeriod = if (startTime.hour >= 12) "PM" else "AM"
            val endPeriod = if (endTime.hour >= 12) "PM" else "AM"
            val startHour12 = (startTime.hour % 12).let { if (it == 0) 12 else it }
            val endHour12 = (endTime.hour % 12).let { if (it == 0) 12 else it }
            val startStr = String.format("%d:%02d", startHour12, startTime.minute)
            val endStr = String.format("%d:%02d", endHour12, endTime.minute)
            return if (startPeriod == endPeriod) {
                "$startStr-$endStr $endPeriod"
            } else {
                "$startStr $startPeriod-$endStr $endPeriod"
            }
        }
    }
}
