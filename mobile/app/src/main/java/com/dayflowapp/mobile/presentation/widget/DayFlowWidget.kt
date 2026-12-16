package com.dayflowapp.mobile.presentation.widget

import android.content.Context
import android.content.Intent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.Button
import androidx.glance.ButtonDefaults
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.dayflowapp.mobile.data.local.CategoryDao
import com.dayflowapp.mobile.data.local.ScheduleSlotDao
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.data.repository.ScheduleRepository
import com.dayflowapp.mobile.data.sync.SyncManager
import com.dayflowapp.mobile.domain.model.Category
import com.dayflowapp.mobile.domain.util.DateTimeUtils
import com.dayflowapp.mobile.presentation.MainActivity
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DayFlowWidgetEntryPoint {
    fun slotDao(): ScheduleSlotDao
    fun categoryDao(): CategoryDao
    fun tokenManager(): TokenManager
    fun syncManager(): SyncManager
    fun scheduleRepository(): ScheduleRepository
}

class RefreshWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            DayFlowWidgetEntryPoint::class.java
        )
        val tokenManager = entryPoint.tokenManager()
        val scheduleRepo = entryPoint.scheduleRepository()
        if (!tokenManager.getToken().isNullOrBlank() && !tokenManager.isDemoMode()) {
            try {
                val weekStart = DateTimeUtils.getWeekKey(LocalDateTime.now().toLocalDate())
                scheduleRepo.refreshWeekSchedule(weekStart)
            } catch (_: Exception) {
                // Offline fallback: still re-render from local Room cache
            }
        }
        DayFlowWidget().updateAll(context)
    }
}

class DayFlowWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            DayFlowWidgetEntryPoint::class.java
        )
        val slotDao = entryPoint.slotDao()
        val categoryDao = entryPoint.categoryDao()
        val tokenManager = entryPoint.tokenManager()

        val now = LocalDateTime.now()
        val currentSlotKey = DateTimeUtils.getCurrentSlotKey(now)
        val todayDatePrefix = "${now.toLocalDate()}_"
        val is24Hour = tokenManager.getTimeFormat() == "24h"

        val (displaySlot, activeCategories) = withContext(Dispatchers.IO) {
            val allSlots = slotDao.getAllSlots()
            val selected = WidgetRefresher.selectWidgetDisplaySlot(
                currentSlotKey = currentSlotKey,
                todayDatePrefix = todayDatePrefix,
                allSlots = allSlots
            )
            val cats = try {
                categoryDao.getActiveCategoriesSync()
            } catch (_: Exception) {
                emptyList()
            }
            selected to cats
        }

        val (_, displayStartTime) = DateTimeUtils.parseSlotKey(displaySlot.displaySlotKey)
        val displayEndTime = displayStartTime.plusMinutes(30)
        val timeRangeLabel = WidgetRefresher.formatWidgetTimeRange(displayStartTime, displayEndTime, is24Hour)
        val slotEntity = displaySlot.slot

        provideContent {
            val bgDark = ColorProvider(Color(0xFF0F172A))
            val surfaceDark = ColorProvider(Color(0xFF1E293B))
            val primaryCyan = ColorProvider(Color(0xFF38BDF8))
            val amberAccent = ColorProvider(Color(0xFFF59E0B))
            val textWhite = ColorProvider(Color(0xFFF8FAFC))
            val textMuted = ColorProvider(Color(0xFF94A3B8))
            val doneGreen = ColorProvider(Color(0xFF10B981))

            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .background(bgDark)
                    .cornerRadius(16.dp)
                    .padding(12.dp)
                    .clickable(actionStartActivity(Intent(context, MainActivity::class.java)))
            ) {
                Column(
                    modifier = GlanceModifier.fillMaxSize()
                ) {
                    // 1. Header Row: explicit height & explicit refresh-button bounds prevent
                    // Glance 1.1.0 normalizeSizes() from promoting clickable ripple Box/Row to Fill.
                    Row(
                        modifier = GlanceModifier
                            .fillMaxWidth()
                            .height(26.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (displaySlot.isUpcoming) "DayFlow • Next" else "DayFlow",
                            modifier = GlanceModifier.defaultWeight(),
                            style = TextStyle(
                                color = if (displaySlot.isUpcoming) amberAccent else primaryCyan,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            maxLines = 1
                        )
                        Spacer(modifier = GlanceModifier.width(4.dp))
                        Text(
                            text = timeRangeLabel,
                            style = TextStyle(
                                color = textMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            maxLines = 1
                        )
                        Spacer(modifier = GlanceModifier.width(6.dp))
                        Box(
                            modifier = GlanceModifier
                                .width(28.dp)
                                .height(24.dp)
                                .background(surfaceDark)
                                .cornerRadius(6.dp)
                                .clickable(actionRunCallback<RefreshWidgetAction>()),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "↻",
                                style = TextStyle(
                                    color = primaryCyan,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                ),
                                maxLines = 1
                            )
                        }
                    }

                    Spacer(modifier = GlanceModifier.height(8.dp))

                    // 2. Middle Task Card
                    Box(
                        modifier = GlanceModifier
                            .fillMaxWidth()
                            .defaultWeight()
                            .background(surfaceDark)
                            .cornerRadius(10.dp)
                            .padding(8.dp)
                    ) {
                        Column(
                            modifier = GlanceModifier.fillMaxSize()
                        ) {
                            if (slotEntity != null && displaySlot.displayTitle.isNotBlank()) {
                                Text(
                                    text = displaySlot.displayTitle,
                                    style = TextStyle(
                                        color = textWhite,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    maxLines = 1
                                )
                                Spacer(modifier = GlanceModifier.height(2.dp))
                                val customCat = activeCategories.firstOrNull {
                                    it.name.equals(slotEntity.category, ignoreCase = true)
                                }
                                val fallbackCat = Category.fromString(slotEntity.category)
                                val catIcon = customCat?.icon ?: fallbackCat.icon
                                val catName = customCat?.name ?: slotEntity.category.ifBlank { fallbackCat.displayName }
                                val isProdSlot = slotEntity.isProductive ?: (customCat?.isProductive ?: fallbackCat.defaultProductive)
                                val durationMin = if (slotEntity.plannedDuration > 0) slotEntity.plannedDuration else 30

                                Row(
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${if (isProdSlot) "⚡ " else ""}$catIcon $catName • ${durationMin}m",
                                        style = TextStyle(
                                            color = primaryCyan,
                                            fontSize = 11.sp
                                        ),
                                        maxLines = 1
                                    )
                                    Spacer(modifier = GlanceModifier.width(6.dp))
                                    Text(
                                        text = if (displaySlot.isUpcoming) "• Up Next" else "• ${slotEntity.status}",
                                        style = TextStyle(
                                            color = when {
                                                displaySlot.isUpcoming -> amberAccent
                                                slotEntity.status == "Done" -> doneGreen
                                                else -> textMuted
                                            },
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        ),
                                        maxLines = 1
                                    )
                                }
                            } else {
                                Text(
                                    text = "Available 30-min block",
                                    style = TextStyle(
                                        color = textMuted,
                                        fontSize = 13.sp
                                    ),
                                    maxLines = 1
                                )
                                Spacer(modifier = GlanceModifier.height(2.dp))
                                Text(
                                    text = "Tap to schedule focus task",
                                    style = TextStyle(
                                        color = primaryCyan,
                                        fontSize = 11.sp
                                    ),
                                    maxLines = 1
                                )
                            }
                        }
                    }

                    Spacer(modifier = GlanceModifier.height(6.dp))

                    // 3. Bottom Action Row (explicit height keeps vertical layout consistent across states)
                    Row(
                        modifier = GlanceModifier
                            .fillMaxWidth()
                            .height(32.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (slotEntity != null && !displaySlot.isUpcoming && displaySlot.displayTitle.isNotBlank() && slotEntity.status != "Done") {
                            Button(
                                text = "✓ Mark Done",
                                onClick = actionRunCallback<MarkDoneAction>(
                                    actionParametersOf(MarkDoneAction.slotKeyParam to currentSlotKey)
                                ),
                                colors = ButtonDefaults.buttonColors(
                                    backgroundColor = doneGreen,
                                    contentColor = ColorProvider(Color.White)
                                ),
                                modifier = GlanceModifier.fillMaxWidth().height(32.dp)
                            )
                        } else if (slotEntity != null && !displaySlot.isUpcoming && slotEntity.status == "Done") {
                            Text(
                                text = "✓ Completed on Schedule",
                                style = TextStyle(
                                    color = doneGreen,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        } else if (displaySlot.isUpcoming) {
                            Text(
                                text = "Upcoming today • Tap to open DayFlow",
                                style = TextStyle(
                                    color = textMuted,
                                    fontSize = 10.sp
                                ),
                                maxLines = 1
                            )
                        } else {
                            Text(
                                text = "DayFlow Focus Mode",
                                style = TextStyle(
                                    color = textMuted,
                                    fontSize = 10.sp
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}
