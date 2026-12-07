package com.dayflowapp.mobile.data.sync

import android.util.Log
import com.dayflowapp.mobile.data.local.MutationQueueDao
import com.dayflowapp.mobile.data.local.MutationQueueEntity
import com.dayflowapp.mobile.data.model.CategoryDto
import com.dayflowapp.mobile.data.model.DayTemplateDto
import com.dayflowapp.mobile.data.model.CreateTodoRequest
import com.dayflowapp.mobile.data.model.DeleteSlotRequest
import com.dayflowapp.mobile.data.model.LogHabitRequest
import com.dayflowapp.mobile.data.model.SaveNotesRequest
import com.dayflowapp.mobile.data.model.SaveSlotRequest
import com.dayflowapp.mobile.data.model.UpdateTodoRequest
import com.dayflowapp.mobile.data.remote.DayFlowApiService
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.domain.util.CategoryColorValidator
import com.dayflowapp.mobile.domain.util.DateTimeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.json.JSONObject
import retrofit2.Response
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

sealed class DrainResult {
    data class Success(val processedCount: Int) : DrainResult()
    data class NetworkError(val error: Throwable) : DrainResult()
    data class PartialSuccess(val processedCount: Int, val failedError: Throwable) : DrainResult()
    data class RateLimited(val processedCount: Int, val retryAfterSeconds: Int?) : DrainResult()
    data class PayloadTooLarge(val processedCount: Int, val errorMessage: String) : DrainResult()
}

private sealed class MutationOutcome {
    object Success : MutationOutcome()
    data class RateLimited(val retryAfterSeconds: Int?) : MutationOutcome()
    data class AuthPaused(val statusCode: Int) : MutationOutcome()
    data class PayloadTooLarge(val message: String) : MutationOutcome()
    data class ServerError(val statusCode: Int) : MutationOutcome()
    data class ClientError(val statusCode: Int) : MutationOutcome()
}

@Singleton
class MutationDrainer @Inject constructor(
    private val mutationQueueDao: MutationQueueDao,
    private val apiService: DayFlowApiService,
    private val tokenManager: TokenManager,
    private val json: Json
) {
    private val _payloadTooLargeEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val payloadTooLargeEvents: SharedFlow<String> = _payloadTooLargeEvents.asSharedFlow()

    companion object {
        private const val TAG = "MutationDrainer"
        private const val DEFAULT_413_MESSAGE =
            "Note content exceeds the 50,000-character or 150 KB weekly limit. Please shorten it or split into a new sheet."
    }

    suspend fun drain(): DrainResult = withContext(Dispatchers.IO) {
        if (tokenManager.isDemoMode()) {
            mutationQueueDao.clearQueue()
            return@withContext DrainResult.Success(0)
        }

        val pending = mutationQueueDao.getAllPendingMutations()
        if (pending.isEmpty()) {
            return@withContext DrainResult.Success(0)
        }

        var processedCount = 0
        var lastPayloadTooLargeMessage: String? = null

        for (mutation in pending) {
            try {
                when (val outcome = processMutation(mutation)) {
                    is MutationOutcome.Success -> {
                        mutationQueueDao.deleteMutation(mutation.id)
                        processedCount++
                    }
                    is MutationOutcome.RateLimited -> {
                        // H1: Never drop queued mutations on HTTP 429; stop draining batch and retry with backoff
                        Log.w(TAG, "HTTP 429 rate limited on ${mutation.endpoint} (retryAfter=${outcome.retryAfterSeconds}s); preserving queue")
                        return@withContext DrainResult.RateLimited(processedCount, outcome.retryAfterSeconds)
                    }
                    is MutationOutcome.AuthPaused -> {
                        // M6-b: Preserve pending offline mutations on 401/403 so work survives re-auth/reactivation
                        Log.w(TAG, "HTTP ${outcome.statusCode} on ${mutation.endpoint}; halting drain while preserving offline queue")
                        val err = IOException("Authentication paused (HTTP ${outcome.statusCode})")
                        return@withContext if (processedCount > 0) {
                            DrainResult.PartialSuccess(processedCount, err)
                        } else {
                            DrainResult.NetworkError(err)
                        }
                    }
                    is MutationOutcome.PayloadTooLarge -> {
                        // H1 UX: Non-retryable 413 error; remove oversized mutation and surface error to user
                        mutationQueueDao.deleteMutation(mutation.id)
                        lastPayloadTooLargeMessage = outcome.message
                        _payloadTooLargeEvents.tryEmit(outcome.message)
                        Log.w(TAG, "HTTP 413 payload too large discarded for ${mutation.endpoint}: ${outcome.message}")
                    }
                    is MutationOutcome.ServerError -> {
                        val err = IOException("Transient server error HTTP ${outcome.statusCode}")
                        Log.w(TAG, "Transient server error HTTP ${outcome.statusCode} on ${mutation.endpoint}; preserving queue")
                        return@withContext if (processedCount > 0) {
                            DrainResult.PartialSuccess(processedCount, err)
                        } else {
                            DrainResult.NetworkError(err)
                        }
                    }
                    is MutationOutcome.ClientError -> {
                        // Non-fatal 4xx client error (e.g., 400, 404) - discard poison pill
                        mutationQueueDao.deleteMutation(mutation.id)
                        Log.w(TAG, "Poison pill mutation (HTTP ${outcome.statusCode}) discarded: ${mutation.endpoint}")
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Network failure while draining mutation queue", e)
                return@withContext if (processedCount > 0) {
                    DrainResult.PartialSuccess(processedCount, e)
                } else {
                    DrainResult.NetworkError(e)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error processing mutation", e)
                mutationQueueDao.deleteMutation(mutation.id)
            }
        }

        if (lastPayloadTooLargeMessage != null) {
            DrainResult.PayloadTooLarge(processedCount, lastPayloadTooLargeMessage)
        } else {
            DrainResult.Success(processedCount)
        }
    }

    private fun <T> classifyResponse(resp: Response<T>): MutationOutcome {
        if (resp.isSuccessful) return MutationOutcome.Success
        return when (val code = resp.code()) {
            429 -> {
                val rawErr = safeErrorBody(resp)
                val retryAfter = parseRetryAfterSeconds(rawErr, resp.headers()["Retry-After"])
                MutationOutcome.RateLimited(retryAfter)
            }
            401, 403 -> MutationOutcome.AuthPaused(code)
            413 -> {
                val rawErr = safeErrorBody(resp)
                val msg = extractErrorMessage(rawErr) ?: DEFAULT_413_MESSAGE
                MutationOutcome.PayloadTooLarge(msg)
            }
            in 500..599 -> MutationOutcome.ServerError(code)
            in 400..499 -> MutationOutcome.ClientError(code)
            else -> MutationOutcome.ServerError(code)
        }
    }

    private fun <T> safeErrorBody(resp: Response<T>): String? {
        return try {
            resp.errorBody()?.string()
        } catch (_: Exception) {
            null
        }
    }

    private fun extractErrorMessage(rawError: String?): String? {
        if (rawError.isNullOrBlank()) return null
        return try {
            val trimmed = rawError.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val obj = JSONObject(trimmed)
                when {
                    obj.has("error") -> obj.optString("error").takeIf { it.isNotBlank() }
                    obj.has("message") -> obj.optString("message").takeIf { it.isNotBlank() }
                    else -> null
                }
            } else trimmed
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRetryAfterSeconds(rawError: String?, retryAfterHeader: String?): Int? {
        retryAfterHeader?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        if (rawError.isNullOrBlank()) return null
        return try {
            val trimmed = rawError.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val obj = JSONObject(trimmed)
                if (obj.has("retryAfterSeconds")) {
                    obj.optInt("retryAfterSeconds", 0).takeIf { it > 0 }
                } else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun processMutation(mutation: MutationQueueEntity): MutationOutcome {
        val endpoint = mutation.endpoint
        val method = mutation.httpMethod
        val payload = mutation.payloadJson

        return when {
            // Schedule slot mutations
            endpoint == "schedule/slot" && method == "POST" -> {
                val req = json.decodeFromString<SaveSlotRequest>(payload)
                classifyResponse(apiService.saveSlot(req))
            }
            endpoint == "schedule/slot" && method == "DELETE" -> {
                val req = json.decodeFromString<DeleteSlotRequest>(payload)
                val normalizedReq = if (req.weekStart.isNullOrBlank()) {
                    val (slotDate, _) = DateTimeUtils.parseSlotKey(req.slotKey)
                    req.copy(weekStart = DateTimeUtils.getWeekKey(slotDate))
                } else {
                    req
                }
                classifyResponse(apiService.deleteSlot(normalizedReq))
            }

            // Habit mutations
            endpoint == "habits/log" && method == "POST" -> {
                val req = json.decodeFromString<LogHabitRequest>(payload)
                classifyResponse(apiService.logHabit(req))
            }
            endpoint.startsWith("habits/") && method == "DELETE" -> {
                val habitId = endpoint.removePrefix("habits/")
                classifyResponse(apiService.deleteHabit(habitId))
            }

            // Todo mutations
            endpoint == "todos/todo" && method == "POST" -> {
                val req = json.decodeFromString<CreateTodoRequest>(payload)
                classifyResponse(apiService.createTodo(req))
            }
            endpoint.startsWith("todos/") && method == "PATCH" -> {
                val todoId = endpoint.removePrefix("todos/")
                val req = json.decodeFromString<UpdateTodoRequest>(payload)
                classifyResponse(apiService.updateTodo(todoId, req))
            }
            endpoint.startsWith("todos/") && method == "DELETE" -> {
                val todoId = endpoint.removePrefix("todos/")
                classifyResponse(apiService.deleteTodo(todoId))
            }
            // Category mutations (H3: enforce 6-digit #RRGGBB color hex)
            endpoint == "categories" && method == "POST" -> {
                val req = json.decodeFromString<CategoryDto>(payload)
                val normalizedReq = req.copy(color = CategoryColorValidator.normalizeToHex6(req.color))
                classifyResponse(apiService.createCategory(normalizedReq))
            }
            endpoint.startsWith("categories/") && method == "DELETE" -> {
                val catId = endpoint.removePrefix("categories/")
                classifyResponse(apiService.deleteCategory(catId))
            }

            endpoint == "todos/notes" && method == "POST" -> {
                val req = json.decodeFromString<SaveNotesRequest>(payload)
                // H1 UX: Strip duplicate legacy `notes` when `noteSheets` is present
                val compactReq = if (!req.noteSheets.isNullOrEmpty() && !req.notes.isNullOrEmpty()) {
                    req.copy(notes = null)
                } else {
                    req
                }
                classifyResponse(apiService.saveNotes(compactReq))
            }

            // Template mutations
            endpoint == "templates" && method == "POST" -> {
                val req = json.decodeFromString<DayTemplateDto>(payload)
                classifyResponse(apiService.createTemplate(req))
            }
            endpoint.startsWith("templates/") && method == "PUT" -> {
                val templateId = endpoint.removePrefix("templates/")
                val req = json.decodeFromString<DayTemplateDto>(payload)
                classifyResponse(apiService.updateTemplate(templateId, req))
            }
            endpoint.startsWith("templates/") && method == "DELETE" -> {
                val templateId = endpoint.removePrefix("templates/")
                classifyResponse(apiService.deleteTemplate(templateId))
            }

            else -> {
                Log.w(TAG, "Unknown mutation endpoint/method: $method $endpoint")
                MutationOutcome.Success
            }
        }
    }
}
