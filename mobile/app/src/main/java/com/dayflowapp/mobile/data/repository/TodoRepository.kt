package com.dayflowapp.mobile.data.repository

import com.dayflowapp.mobile.data.local.MutationQueueDao
import com.dayflowapp.mobile.data.local.MutationQueueEntity
import com.dayflowapp.mobile.data.local.TodoDao
import com.dayflowapp.mobile.data.local.TodoEntity
import com.dayflowapp.mobile.data.local.WeeklyNotesDao
import com.dayflowapp.mobile.data.local.WeeklyNotesEntity
import com.dayflowapp.mobile.data.model.CreateTodoRequest
import com.dayflowapp.mobile.data.model.SaveNotesRequest
import com.dayflowapp.mobile.data.model.UpdateTodoRequest
import com.dayflowapp.mobile.data.remote.DayFlowApiService
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.domain.model.NoteSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

class PayloadTooLargeException(message: String) : Exception(message)

interface TodoRepository {
    fun getTodos(weekStart: String): Flow<List<TodoEntity>>
    fun getNotes(weekStart: String): Flow<String?>
    suspend fun refreshTodos(weekStart: String): Result<Unit>
    suspend fun createTodo(weekStart: String, title: String, priority: String = "Medium", category: String = "General"): Result<TodoEntity>
    suspend fun updateScheduledSlot(id: String, slotKey: String?): Result<Unit>
    suspend fun toggleTodo(id: String, isCompleted: Boolean): Result<Unit>
    suspend fun deleteTodo(id: String): Result<Unit>
    suspend fun saveNotes(weekStart: String, notes: String, noteSheets: List<NoteSheet>? = null): Result<Unit>
    suspend fun seedDemoTodos(weekStart: String)
}

@Singleton
class TodoRepositoryImpl @Inject constructor(
    private val todoDao: TodoDao,
    private val weeklyNotesDao: WeeklyNotesDao,
    private val mutationQueueDao: MutationQueueDao,
    private val apiService: DayFlowApiService,
    private val tokenManager: TokenManager,
    private val json: Json
) : TodoRepository {

    override fun getTodos(weekStart: String): Flow<List<TodoEntity>> {
        return todoDao.getTodosForWeek(weekStart)
    }

    override fun getNotes(weekStart: String): Flow<String?> {
        return weeklyNotesDao.getNotesForWeek(weekStart).map { it?.notes }
    }

    override suspend fun refreshTodos(weekStart: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (tokenManager.isDemoMode()) return@withContext Result.success(Unit)

        try {
            val response = apiService.getWeekTodos(weekStart)
            if (response.isSuccessful && response.body() != null) {
                val data = response.body()!!
                val todoEntities = data.todos.map {
                    TodoEntity(
                        id = it.id,
                        weekStart = weekStart,
                        title = it.title,
                        isCompleted = it.isCompleted,
                        priority = it.priority.ifBlank { "Medium" },
                        category = it.category.ifBlank { "General" },
                        scheduledSlotKey = null,
                        isSyncPending = false
                    )
                }
                todoDao.upsertTodos(todoEntities)
                if (data.notes != null) {
                    weeklyNotesDao.upsertNotes(
                        WeeklyNotesEntity(
                            weekStart = weekStart,
                            notes = data.notes,
                            isSyncPending = false
                        )
                    )
                }
                if (!data.noteSheets.isNullOrEmpty() && tokenManager.getNoteSheetsJson(weekStart).isNullOrBlank()) {
                    try {
                        tokenManager.saveNoteSheetsJson(weekStart, json.encodeToString(data.noteSheets))
                    } catch (_: Exception) {
                    }
                }
                Result.success(Unit)
            } else {
                Result.failure(Exception("Failed to fetch todos"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun createTodo(
        weekStart: String,
        title: String,
        priority: String,
        category: String
    ): Result<TodoEntity> = withContext(Dispatchers.IO) {
        val tempId = UUID.randomUUID().toString()
        val todo = TodoEntity(
            id = tempId,
            weekStart = weekStart,
            title = title.trim(),
            isCompleted = false,
            priority = priority,
            category = category,
            scheduledSlotKey = null,
            isSyncPending = true
        )
        todoDao.upsertTodo(todo)

        if (tokenManager.isDemoMode()) {
            val confirmed = todo.copy(isSyncPending = false)
            todoDao.upsertTodo(confirmed)
            return@withContext Result.success(confirmed)
        }

        val request = CreateTodoRequest(weekStart = weekStart, title = title.trim())
        try {
            val response = apiService.createTodo(request)
            if (response.isSuccessful && response.body() != null) {
                val serverTodo = response.body()!!
                val confirmed = todo.copy(id = serverTodo.id, isSyncPending = false)
                todoDao.deleteTodo(tempId)
                todoDao.upsertTodo(confirmed)
                Result.success(confirmed)
            } else {
                enqueueMutation("todos/todo", "POST", json.encodeToString(request))
                Result.success(todo)
            }
        } catch (e: Exception) {
            enqueueMutation("todos/todo", "POST", json.encodeToString(request))
            Result.success(todo)
        }
    }

    override suspend fun updateScheduledSlot(id: String, slotKey: String?): Result<Unit> = withContext(Dispatchers.IO) {
        todoDao.updateScheduledSlot(id, slotKey, isSyncPending = false)
        Result.success(Unit)
    }

    override suspend fun toggleTodo(id: String, isCompleted: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        todoDao.updateCompletion(id, isCompleted, isSyncPending = true)

        if (tokenManager.isDemoMode()) {
            todoDao.updateCompletion(id, isCompleted, isSyncPending = false)
            return@withContext Result.success(Unit)
        }

        val request = UpdateTodoRequest(isCompleted = isCompleted)
        try {
            val response = apiService.updateTodo(id, request)
            if (response.isSuccessful) {
                todoDao.updateCompletion(id, isCompleted, isSyncPending = false)
            } else {
                enqueueMutation("todos/$id", "PATCH", json.encodeToString(request))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            enqueueMutation("todos/$id", "PATCH", json.encodeToString(request))
            Result.success(Unit)
        }
    }

    override suspend fun deleteTodo(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        todoDao.deleteTodo(id)

        if (tokenManager.isDemoMode()) return@withContext Result.success(Unit)

        try {
            val response = apiService.deleteTodo(id)
            if (!response.isSuccessful) {
                enqueueMutation("todos/$id", "DELETE", "")
            }
            Result.success(Unit)
        } catch (e: Exception) {
            enqueueMutation("todos/$id", "DELETE", "")
            Result.success(Unit)
        }
    }

    override suspend fun saveNotes(
        weekStart: String,
        notes: String,
        noteSheets: List<NoteSheet>?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val localJournalText = noteSheets?.find { it.id == "journal" }?.content ?: notes
        weeklyNotesDao.upsertNotes(
            WeeklyNotesEntity(
                weekStart = weekStart,
                notes = localJournalText,
                isSyncPending = true
            )
        )

        if (tokenManager.isDemoMode()) {
            weeklyNotesDao.upsertNotes(
                WeeklyNotesEntity(
                    weekStart = weekStart,
                    notes = localJournalText,
                    isSyncPending = false
                )
            )
            return@withContext Result.success(Unit)
        }

        // H1 UX: Avoid duplicating primary journal text inside `notes` when `noteSheets` is provided
        val request = if (!noteSheets.isNullOrEmpty()) {
            SaveNotesRequest(weekStart = weekStart, notes = null, noteSheets = noteSheets)
        } else {
            SaveNotesRequest(weekStart = weekStart, notes = notes, noteSheets = null)
        }

        try {
            val response = apiService.saveNotes(request)
            if (response.isSuccessful) {
                weeklyNotesDao.upsertNotes(
                    WeeklyNotesEntity(
                        weekStart = weekStart,
                        notes = localJournalText,
                        isSyncPending = false
                    )
                )
                Result.success(Unit)
            } else if (response.code() == 413) {
                // Non-retryable payload size rejection: do NOT enqueue in MutationQueue
                val serverErr = parseErrorMessage(
                    response.errorBody()?.string(),
                    "Note exceeds the 50,000-character or 150 KB weekly limit. Please shorten it or split into a new sheet."
                )
                Result.failure(PayloadTooLargeException(serverErr))
            } else {
                enqueueMutation("todos/notes", "POST", json.encodeToString(request))
                Result.success(Unit)
            }
        } catch (e: Exception) {
            enqueueMutation("todos/notes", "POST", json.encodeToString(request))
            Result.success(Unit)
        }
    }

    private fun parseErrorMessage(rawError: String?, fallback: String): String {
        if (rawError.isNullOrBlank()) return fallback
        return try {
            val trimmed = rawError.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val obj = JSONObject(trimmed)
                when {
                    obj.has("error") -> obj.optString("error").takeIf { it.isNotBlank() } ?: fallback
                    obj.has("message") -> obj.optString("message").takeIf { it.isNotBlank() } ?: fallback
                    else -> fallback
                }
            } else trimmed
        } catch (_: Exception) {
            fallback
        }
    }

    override suspend fun seedDemoTodos(weekStart: String) = withContext(Dispatchers.IO) {
        val sampleTodos = listOf(
            TodoEntity(
                id = UUID.randomUUID().toString(),
                weekStart = weekStart,
                title = "Ship DayFlow Mobile Alpha",
                isCompleted = false,
                isSyncPending = false
            ),
            TodoEntity(
                id = UUID.randomUUID().toString(),
                weekStart = weekStart,
                title = "Review 30-min schedule baseline time-locks",
                isCompleted = true,
                isSyncPending = false
            )
        )
        todoDao.upsertTodos(sampleTodos)
        weeklyNotesDao.upsertNotes(
            WeeklyNotesEntity(
                weekStart = weekStart,
                notes = "Focus this week: Consistent time-blocking & zero missed slots.",
                isSyncPending = false
            )
        )
    }

    private suspend fun enqueueMutation(endpoint: String, method: String, payloadJson: String) {
        mutationQueueDao.enqueue(
            MutationQueueEntity(
                endpoint = endpoint,
                httpMethod = method,
                payloadJson = payloadJson
            )
        )
    }
}
