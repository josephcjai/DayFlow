package com.dayflowapp.mobile.data

import com.dayflowapp.mobile.data.local.MutationQueueDao
import com.dayflowapp.mobile.data.local.MutationQueueEntity
import com.dayflowapp.mobile.data.local.ScheduleSlotEntity
import com.dayflowapp.mobile.data.local.TodoDao
import com.dayflowapp.mobile.data.local.TodoEntity
import com.dayflowapp.mobile.data.local.WeeklyNotesDao
import com.dayflowapp.mobile.data.local.WeeklyNotesEntity
import com.dayflowapp.mobile.data.model.*
import com.dayflowapp.mobile.data.remote.AuthInterceptor
import com.dayflowapp.mobile.data.remote.DayFlowApiService
import com.dayflowapp.mobile.data.remote.InMemorySharedPreferences
import com.dayflowapp.mobile.data.remote.SessionRevokedEvent
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.data.repository.AuthRepositoryImpl
import com.dayflowapp.mobile.data.repository.PayloadTooLargeException
import com.dayflowapp.mobile.data.repository.RateLimitedException
import com.dayflowapp.mobile.data.repository.TodoRepositoryImpl
import com.dayflowapp.mobile.domain.model.NoteSheet
import com.dayflowapp.mobile.domain.util.CategoryColorValidator
import com.dayflowapp.mobile.notification.SlotNotificationScheduler
import com.dayflowapp.mobile.presentation.widget.WidgetRefresher
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class SecurityHardeningTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    // =========================================================
    // Item 2 (M6-a): Persist refreshed JWT on changePassword()
    // =========================================================
    @Test
    fun changePassword_persistsRefreshedJwtToken() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = "old-token-v1")
        val api = SecurityFakeApiService(
            changePasswordResponse = Response.success(
                ChangePasswordResponse(
                    message = "Password updated successfully",
                    token = "fresh-token-v2"
                )
            )
        )
        val repo = AuthRepositoryImpl(api, tokenManager, database = null, widgetRefresher = WidgetRefresher(null))

        val result = repo.changePassword("oldPass123", "newPass456")

        assertTrue(result.isSuccess)
        assertEquals("Password updated successfully", result.getOrNull())
        assertEquals("fresh-token-v2", tokenManager.getToken())
    }

    // =========================================================
    // Item 4 (M2): Server-side logout before local token clear
    // =========================================================
    @Test
    fun logout_callsServerRevocationBeforeClearingLocalToken() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = "active-jwt")
        var tokenSeenDuringApiCall: String? = null
        val api = SecurityFakeApiService(
            onLogout = { req ->
                tokenSeenDuringApiCall = tokenManager.getToken()
                Response.success(MessageResponse(if (req.allDevices) "Signed out all" else "Signed out"))
            }
        )
        val repo = AuthRepositoryImpl(api, tokenManager, database = null, widgetRefresher = WidgetRefresher(null))

        repo.logout(allDevices = true)

        assertEquals("active-jwt", tokenSeenDuringApiCall)
        assertEquals(listOf(true), api.logoutRequests.map { it.allDevices })
        assertNull(tokenManager.getToken())
    }

    @Test
    fun logout_stillClearsLocalTokenWhenOffline() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = "active-jwt")
        val api = SecurityFakeApiService(
            onLogout = { throw IOException("Offline") }
        )
        val repo = AuthRepositoryImpl(api, tokenManager, database = null, widgetRefresher = WidgetRefresher(null))

        repo.logout(allDevices = false)

        assertNull(tokenManager.getToken())
    }

    // =========================================================
    // Item 1 (C1): Forgot Password HTTP 429 parsing
    // =========================================================
    @Test
    fun forgotPassword_surfaces429AsRateLimitedExceptionWithRetryAfter() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = null)
        val rawResp = okhttp3.Response.Builder()
            .code(429)
            .message("Too Many Requests")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("https://dayflowlive.com/api/auth/forgot-password").build())
            .headers(Headers.headersOf("Retry-After", "120"))
            .build()
        val api = SecurityFakeApiService(
            forgotPasswordResponse = Response.error(
                """{"error":"Too many password reset requests. Please try again later.","retryAfterSeconds":120}"""
                    .toResponseBody("application/json".toMediaType()),
                rawResp
            )
        )
        val repo = AuthRepositoryImpl(api, tokenManager, database = null, widgetRefresher = WidgetRefresher(null))

        val result = repo.forgotPassword("user@example.com")

        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertTrue(err is RateLimitedException)
        assertEquals(120, (err as RateLimitedException).retryAfterSeconds)
        assertTrue(err.message!!.contains("Too many password reset requests"))
    }

    // =========================================================
    // Item 3 (M6-b): AuthInterceptor handles HTTP 403 suspension
    // =========================================================
    @Test
    fun authInterceptor_clearsTokenAndEmitsEventOn403ProtectedEndpoint() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = "valid-jwt")
        val interceptor = AuthInterceptor(tokenManager)
        val request = Request.Builder().url("https://dayflowlive.com/api/schedule/week/2026-10-05").build()
        val chain = FakeInterceptorChain(
            request = request,
            responseCode = 403,
            responseBody = """{"error":"This account has been suspended. Please contact support."}"""
        )

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { tokenManager.sessionRevokedEvents.first() }
        val response = interceptor.intercept(chain)
        val event: SessionRevokedEvent = withTimeout(2000L) { eventDeferred.await() }

        assertEquals(403, response.code)
        assertNull(tokenManager.getToken())
        assertEquals(403, event.statusCode)
        assertTrue(event.message.contains("suspended", ignoreCase = true))
    }

    @Test
    fun authInterceptor_doesNotClearTokenOn403FromLoginEndpoint() {
        val tokenManager = RecordingTokenManager(initialToken = "existing-jwt")
        val interceptor = AuthInterceptor(tokenManager)
        val request = Request.Builder().url("https://dayflowlive.com/api/auth/login").build()
        val chain = FakeInterceptorChain(
            request = request,
            responseCode = 403,
            responseBody = """{"error":"Account suspended"}"""
        )

        val response = interceptor.intercept(chain)

        assertEquals(403, response.code)
        // Public login endpoint error is handled directly by AuthViewModel, not interceptor forced logout
        assertEquals("existing-jwt", tokenManager.getToken())
    }

    // =========================================================
    // Item 7 (M6-e): Volatile in-memory fallback SharedPreferences
    // =========================================================
    @Test
    fun inMemorySharedPreferences_storesAndClearsValuesWithoutDisk() {
        val prefs = InMemorySharedPreferences()
        prefs.edit().putString("jwt_token", "secret-jwt").putBoolean("biometrics", true).apply()

        assertEquals("secret-jwt", prefs.getString("jwt_token", null))
        assertTrue(prefs.getBoolean("biometrics", false))

        prefs.edit().remove("jwt_token").apply()
        assertNull(prefs.getString("jwt_token", null))
    }

    // =========================================================
    // Item 8 (H3): 6-digit #RRGGBB Category Color Normalization
    // =========================================================
    @Test
    fun categoryColorValidator_normalizesAndValidatesStrictHex6() {
        assertEquals("#3B82F6", CategoryColorValidator.normalizeToHex6("#3b82f6"))
        assertEquals("#3B82F6", CategoryColorValidator.normalizeToHex6("3b82f6"))
        assertEquals("#FF00AA", CategoryColorValidator.normalizeToHex6("#f0a"))
        assertEquals("#10B981", CategoryColorValidator.normalizeToHex6("#FF10B981"))
        assertEquals(CategoryColorValidator.DEFAULT_HEX, CategoryColorValidator.normalizeToHex6("not-a-color"))
        assertEquals(CategoryColorValidator.DEFAULT_HEX, CategoryColorValidator.normalizeToHex6(null))

        assertTrue(CategoryColorValidator.isValidHex6("#3B82F6"))
        assertFalse(CategoryColorValidator.isValidHex6("#FFF"))
        assertFalse(CategoryColorValidator.isValidHex6("blue"))
    }

    // =========================================================
    // Item 9 (H1 UX): SaveNotes avoids duplication & handles 413
    // =========================================================
    @Test
    fun todoRepositorySaveNotes_omitsLegacyNotesWhenNoteSheetsProvided() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = "jwt")
        val queueDao = InMemoryMutationQueueDao()
        val api = SecurityFakeApiService()
        val repo = TodoRepositoryImpl(
            todoDao = NoopTodoDao(),
            weeklyNotesDao = NoopWeeklyNotesDao(),
            mutationQueueDao = queueDao,
            apiService = api,
            tokenManager = tokenManager,
            json = json
        )
        val sheets = listOf(
            NoteSheet(id = "journal", title = "Weekly Journal", icon = "📓", content = "Hello world")
        )

        val result = repo.saveNotes("2026-10-05", notes = "Hello world", noteSheets = sheets)

        assertTrue(result.isSuccess)
        assertEquals(1, api.savedNotes.size)
        assertNull(api.savedNotes.single().notes)
        assertEquals(1, api.savedNotes.single().noteSheets?.size)
        assertTrue(queueDao.getAllPendingMutations().isEmpty())
    }

    @Test
    fun todoRepositorySaveNotes_returnsPayloadTooLargeOn413WithoutEnqueuing() = runBlocking {
        val tokenManager = RecordingTokenManager(initialToken = "jwt")
        val queueDao = InMemoryMutationQueueDao()
        val api = SecurityFakeApiService(
            saveNotesResponse = Response.error(
                413,
                """{"error":"Note sheet \"Weekly Journal\" exceeds the 50,000-character limit."}"""
                    .toResponseBody("application/json".toMediaType())
            )
        )
        val repo = TodoRepositoryImpl(
            todoDao = NoopTodoDao(),
            weeklyNotesDao = NoopWeeklyNotesDao(),
            mutationQueueDao = queueDao,
            apiService = api,
            tokenManager = tokenManager,
            json = json
        )
        val sheets = listOf(
            NoteSheet(id = "journal", title = "Weekly Journal", icon = "📓", content = "x".repeat(50_001))
        )

        val result = repo.saveNotes("2026-10-05", notes = "", noteSheets = sheets)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is PayloadTooLargeException)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("50,000"))
        // Must NOT enqueue an oversized 413 payload for infinite retries
        assertTrue(queueDao.getAllPendingMutations().isEmpty())
    }

    // =========================================================
    // Notification Scheduler boundary calculation
    // =========================================================
    @Test
    fun slotNotificationScheduler_computesNext25And55ReminderTimes() {
        val t1 = SlotNotificationScheduler.nextReminderDateTime(LocalDateTime.of(2026, 12, 7, 10, 10))
        assertEquals(LocalDateTime.of(2026, 12, 7, 10, 25, 0, 0), t1)

        val t2 = SlotNotificationScheduler.nextReminderDateTime(LocalDateTime.of(2026, 12, 7, 10, 25))
        assertEquals(LocalDateTime.of(2026, 12, 7, 10, 55, 0, 0), t2)

        val t3 = SlotNotificationScheduler.nextReminderDateTime(LocalDateTime.of(2026, 12, 7, 10, 56))
        assertEquals(LocalDateTime.of(2026, 12, 7, 11, 25, 0, 0), t3)
    }

    // =========================================================
    // Widget Display Selection & Boundary Tick Logic
    // =========================================================
    @Test
    fun widgetRefresher_selectsCurrentActualTaskOrNextUpcomingSlot() {
        val actualOnlyCurrent = ScheduleSlotEntity(
            slotKey = "2026-12-14_16:00",
            weekStart = "2026-12-14",
            plannedTask = "",
            actualTask = "Ad-hoc Debug Session",
            category = "Work"
        )
        val upcomingSlot = ScheduleSlotEntity(
            slotKey = "2026-12-14_16:30",
            weekStart = "2026-12-14",
            plannedTask = "Release Upload",
            actualTask = "",
            category = "Work"
        )
        val tomorrowSlot = ScheduleSlotEntity(
            slotKey = "2026-12-15_09:00",
            weekStart = "2026-12-14",
            plannedTask = "Tomorrow Standup",
            actualTask = "",
            category = "Work"
        )

        // 1. Current slot with only actualTask still renders on widget
        val d1 = WidgetRefresher.selectWidgetDisplaySlot(
            currentSlotKey = "2026-12-14_16:00",
            todayDatePrefix = "2026-12-14_",
            allSlots = listOf(actualOnlyCurrent, upcomingSlot, tomorrowSlot)
        )
        assertEquals("Ad-hoc Debug Session", d1.displayTitle)
        assertFalse(d1.isUpcoming)
        assertEquals("2026-12-14_16:00", d1.displaySlotKey)

        // 2. Free current slot falls back to next upcoming slot today
        val d2 = WidgetRefresher.selectWidgetDisplaySlot(
            currentSlotKey = "2026-12-14_16:00",
            todayDatePrefix = "2026-12-14_",
            allSlots = listOf(upcomingSlot, tomorrowSlot)
        )
        assertEquals("Release Upload", d2.displayTitle)
        assertTrue(d2.isUpcoming)
        assertEquals("2026-12-14_16:30", d2.displaySlotKey)

        // 3. No current or remaining today slot shows empty available block
        val d3 = WidgetRefresher.selectWidgetDisplaySlot(
            currentSlotKey = "2026-12-14_17:00",
            todayDatePrefix = "2026-12-14_",
            allSlots = listOf(upcomingSlot, tomorrowSlot)
        )
        assertNull(d3.slot)
        assertEquals("", d3.displayTitle)
        assertFalse(d3.isUpcoming)
    }

    @Test
    fun slotNotificationScheduler_computesNextWidgetBoundaryTick() {
        val t1 = SlotNotificationScheduler.nextWidgetTickDateTime(LocalDateTime.of(2026, 12, 14, 16, 12))
        assertEquals(LocalDateTime.of(2026, 12, 14, 16, 30, 0, 0), t1)

        val t2 = SlotNotificationScheduler.nextWidgetTickDateTime(LocalDateTime.of(2026, 12, 14, 16, 30))
        assertEquals(LocalDateTime.of(2026, 12, 14, 17, 0, 0, 0), t2)
    }

    @Test
    fun widgetRefresher_formatsCompactTimeRangesFor12hAnd24h() {
        assertEquals(
            "9:00-9:30 AM",
            WidgetRefresher.formatWidgetTimeRange(LocalTime.of(9, 0), LocalTime.of(9, 30), is24Hour = false)
        )
        assertEquals(
            "11:30 AM-12:00 PM",
            WidgetRefresher.formatWidgetTimeRange(LocalTime.of(11, 30), LocalTime.of(12, 0), is24Hour = false)
        )
        assertEquals(
            "09:00 - 09:30",
            WidgetRefresher.formatWidgetTimeRange(LocalTime.of(9, 0), LocalTime.of(9, 30), is24Hour = true)
        )
    }
}

private class RecordingTokenManager(initialToken: String?) : TokenManager(null) {
    private var token: String? = initialToken
    private var demo = false

    override fun saveToken(token: String) { this.token = token }
    override fun getToken(): String? = token
    override fun clearToken() { this.token = null }
    override fun setDemoMode(isDemo: Boolean) { this.demo = isDemo }
    override fun isDemoMode(): Boolean = demo
}

private class SecurityFakeApiService(
    private val changePasswordResponse: Response<ChangePasswordResponse> =
        Response.success(ChangePasswordResponse("Updated", "new-token")),
    private val forgotPasswordResponse: Response<MessageResponse> =
        Response.success(MessageResponse("Sent")),
    private val saveNotesResponse: Response<MessageResponse> =
        Response.success(MessageResponse("Saved")),
    private val onLogout: (LogoutRequest) -> Response<MessageResponse> = {
        Response.success(MessageResponse("Signed out"))
    }
) : DayFlowApiService {
    val logoutRequests = mutableListOf<LogoutRequest>()
    val savedNotes = mutableListOf<SaveNotesRequest>()

    override suspend fun changePassword(request: ChangePasswordRequest): Response<ChangePasswordResponse> =
        changePasswordResponse

    override suspend fun logout(request: LogoutRequest): Response<MessageResponse> {
        logoutRequests.add(request)
        return onLogout(request)
    }

    override suspend fun forgotPassword(request: ForgotPasswordRequest): Response<MessageResponse> =
        forgotPasswordResponse

    override suspend fun saveNotes(request: SaveNotesRequest): Response<MessageResponse> {
        savedNotes.add(request)
        return saveNotesResponse
    }

    override suspend fun register(request: RegisterRequest): Response<AuthResponse> = TODO()
    override suspend fun login(request: LoginRequest): Response<AuthResponse> = TODO()
    override suspend fun googleLogin(request: GoogleLoginRequest): Response<AuthResponse> = TODO()
    override suspend fun getAuthConfig(): Response<AuthConfigResponse> = TODO()
    override suspend fun getCurrentUser(): Response<UserProfileResponse> = TODO()
    override suspend fun deleteAccount(request: DeleteAccountRequest): Response<MessageResponse> = TODO()
    override suspend fun getWeekSchedule(weekStart: String): Response<WeekScheduleResponse> = TODO()
    override suspend fun saveSlot(request: SaveSlotRequest): Response<SaveSlotResponse> = TODO()
    override suspend fun deleteSlot(request: DeleteSlotRequest): Response<MessageResponse> = TODO()
    override suspend fun logHabit(request: LogHabitRequest): Response<LogHabitResponse> = TODO()
    override suspend fun deleteHabit(id: String): Response<MessageResponse> = TODO()
    override suspend fun getWeekTodos(weekStart: String): Response<WeekTodosResponse> = TODO()
    override suspend fun createTodo(request: CreateTodoRequest): Response<TodoItemDto> = TODO()
    override suspend fun updateTodo(id: String, request: UpdateTodoRequest): Response<TodoItemDto> = TODO()
    override suspend fun deleteTodo(id: String): Response<MessageResponse> = TODO()
    override suspend fun getCategories(): Response<CategoriesResponse> = TODO()
    override suspend fun createCategory(request: CategoryDto): Response<CategoryDto> = TODO()
    override suspend fun deleteCategory(id: String): Response<Unit> = TODO()
    override suspend fun getTemplates(): Response<TemplatesResponse> = TODO()
    override suspend fun createTemplate(request: DayTemplateDto): Response<TemplateUpsertResponse> = TODO()
    override suspend fun updateTemplate(id: String, request: DayTemplateDto): Response<TemplateUpsertResponse> = TODO()
    override suspend fun deleteTemplate(id: String): Response<Unit> = TODO()
}

private class FakeInterceptorChain(
    private val request: Request,
    private val responseCode: Int,
    private val responseBody: String
) : Interceptor.Chain {
    override fun request(): Request = request

    override fun proceed(request: Request): okhttp3.Response {
        return okhttp3.Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(responseCode)
            .message("HTTP $responseCode")
            .body(responseBody.toResponseBody("application/json".toMediaType()))
            .build()
    }

    override fun connection(): Connection? = null
    override fun call(): Call = TODO()
    override fun connectTimeoutMillis(): Int = 1000
    override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun readTimeoutMillis(): Int = 1000
    override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun writeTimeoutMillis(): Int = 1000
    override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
}

private class InMemoryMutationQueueDao : MutationQueueDao {
    private val items = mutableListOf<MutationQueueEntity>()
    private var nextId = 1L
    override suspend fun getAllPendingMutations(): List<MutationQueueEntity> = items.toList()
    override suspend fun enqueue(mutation: MutationQueueEntity): Long {
        val id = nextId++
        items.add(mutation.copy(id = id))
        return id
    }
    override suspend fun deleteMutation(id: Long) { items.removeAll { it.id == id } }
    override suspend fun clearQueue() { items.clear() }
}

private class NoopTodoDao : TodoDao {
    override fun getTodosForWeek(weekStart: String): Flow<List<TodoEntity>> = emptyFlow()
    override suspend fun getAllTodos(): List<TodoEntity> = emptyList()
    override suspend fun upsertTodo(todo: TodoEntity) {}
    override suspend fun upsertTodos(todos: List<TodoEntity>) {}
    override suspend fun updateCompletion(id: String, isCompleted: Boolean, isSyncPending: Boolean) {}
    override suspend fun getTodoById(id: String): TodoEntity? = null
    override suspend fun updateScheduledSlot(id: String, slotKey: String?, isSyncPending: Boolean) {}
    override suspend fun deleteTodo(id: String) {}
    override suspend fun clearTodosForWeek(weekStart: String) {}
    override suspend fun clearAllTodos() {}
}

private class NoopWeeklyNotesDao : WeeklyNotesDao {
    override fun getNotesForWeek(weekStart: String): Flow<WeeklyNotesEntity?> = emptyFlow()
    override suspend fun getAllNotes(): List<WeeklyNotesEntity> = emptyList()
    override suspend fun upsertNotes(notes: WeeklyNotesEntity) {}
    override suspend fun upsertNotesList(notes: List<WeeklyNotesEntity>) {}
    override suspend fun clearAllNotes() {}
}
