package com.dayflowapp.mobile.data.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.data.repository.HabitRepository
import com.dayflowapp.mobile.data.repository.ScheduleRepository
import com.dayflowapp.mobile.data.repository.TodoRepository
import com.dayflowapp.mobile.domain.util.DateTimeUtils
import com.dayflowapp.mobile.presentation.widget.WidgetRefresher
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.time.LocalDate

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SyncWorkerEntryPoint {
    fun mutationDrainer(): MutationDrainer
    fun scheduleRepository(): ScheduleRepository
    fun habitRepository(): HabitRepository
    fun todoRepository(): TodoRepository
    fun tokenManager(): TokenManager
    fun widgetRefresher(): WidgetRefresher
}

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val WORK_NAME_PERIODIC = "dayflow_periodic_sync"
        const val WORK_NAME_ONETIME = "dayflow_onetime_sync"
        private const val TAG = "SyncWorker"
    }

    override suspend fun doWork(): Result {
        Log.d(TAG, "Starting DayFlow background synchronization...")

        val hiltEntryPoint = EntryPointAccessors.fromApplication(
            applicationContext,
            SyncWorkerEntryPoint::class.java
        )

        val tokenManager = hiltEntryPoint.tokenManager()
        val token = tokenManager.getToken()

        if (token.isNullOrBlank() && !tokenManager.isDemoMode()) {
            Log.d(TAG, "User not authenticated; skipping sync.")
            return Result.success()
        }

        val mutationDrainer = hiltEntryPoint.mutationDrainer()
        val scheduleRepo = hiltEntryPoint.scheduleRepository()
        val habitRepo = hiltEntryPoint.habitRepository()
        val todoRepo = hiltEntryPoint.todoRepository()

        val drainResult = mutationDrainer.drain()
        when (drainResult) {
            is DrainResult.NetworkError,
            is DrainResult.PartialSuccess -> {
                Log.w(TAG, "Network/transient error draining mutations. Scheduling retry.")
                return Result.retry()
            }
            is DrainResult.RateLimited -> {
                Log.w(TAG, "Rate limited (HTTP 429) while draining mutations (retryAfter=${drainResult.retryAfterSeconds}s). Scheduling WorkManager backoff retry.")
                return Result.retry()
            }
            is DrainResult.PayloadTooLarge -> {
                Log.w(TAG, "Non-retryable HTTP 413 payload error during drain: ${drainResult.errorMessage}")
            }
            is DrainResult.Success -> Unit
        }

        val currentWeekStart = DateTimeUtils.getWeekKey(LocalDate.now())
        try {
            scheduleRepo.refreshWeekSchedule(currentWeekStart)
            habitRepo.getHabits(currentWeekStart)
            todoRepo.refreshTodos(currentWeekStart)
            hiltEntryPoint.widgetRefresher().refreshNow()
        } catch (e: Exception) {
            Log.w(TAG, "Error refreshing week data after drain: ${e.message}")
        }

        Log.d(TAG, "DayFlow synchronization completed successfully.")
        return Result.success()
    }
}
