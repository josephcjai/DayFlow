package com.dayflowapp.mobile.data.sync

import com.dayflowapp.mobile.data.local.MutationQueueDao
import com.dayflowapp.mobile.data.local.MutationQueueEntity
import com.dayflowapp.mobile.data.model.AuthResponse
import com.dayflowapp.mobile.data.model.ChangePasswordResponse
import com.dayflowapp.mobile.data.model.DayTemplateDto
import com.dayflowapp.mobile.data.model.LogoutRequest
import com.dayflowapp.mobile.data.model.TemplatesResponse
import com.dayflowapp.mobile.data.model.TemplateUpsertResponse
import com.dayflowapp.mobile.data.model.CategoriesResponse
import com.dayflowapp.mobile.data.model.CategoryDto
import com.dayflowapp.mobile.data.model.CreateTodoRequest
import com.dayflowapp.mobile.data.model.DeleteSlotRequest
import com.dayflowapp.mobile.data.model.DeleteAccountRequest
import com.dayflowapp.mobile.data.model.ForgotPasswordRequest
import com.dayflowapp.mobile.data.model.HabitLogDto
import com.dayflowapp.mobile.data.model.LogHabitRequest
import com.dayflowapp.mobile.data.model.LogHabitResponse
import com.dayflowapp.mobile.data.model.LoginRequest
import com.dayflowapp.mobile.data.model.MessageResponse
import com.dayflowapp.mobile.data.model.RegisterRequest
import com.dayflowapp.mobile.data.model.SaveNotesRequest
import com.dayflowapp.mobile.data.model.SaveSlotRequest
import com.dayflowapp.mobile.data.model.SaveSlotResponse
import com.dayflowapp.mobile.data.model.SlotDto
import com.dayflowapp.mobile.data.model.TodoItemDto
import com.dayflowapp.mobile.data.model.UpdateTodoRequest
import com.dayflowapp.mobile.data.model.UserProfileResponse
import com.dayflowapp.mobile.data.model.WeekScheduleResponse
import com.dayflowapp.mobile.data.model.WeekTodosResponse
import com.dayflowapp.mobile.data.remote.DayFlowApiService
import com.dayflowapp.mobile.data.remote.TokenManager
import com.dayflowapp.mobile.domain.model.NoteSheet
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.io.IOException

class MutationDrainerTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private lateinit var fakeDao: FakeMutationQueueDao
    private lateinit var fakeApiService: FakeDayFlowApiService
    private lateinit var fakeTokenManager: FakeTokenManager
    private lateinit var drainer: MutationDrainer

    @Before
    fun setup() {
        fakeDao = FakeMutationQueueDao()
        fakeApiService = FakeDayFlowApiService()
        fakeTokenManager = FakeTokenManager()
        drainer = MutationDrainer(fakeDao, fakeApiService, fakeTokenManager, json)
    }

    @Test
    fun testEmptyQueueReturnsSuccessZero() = runBlocking {
        val result = drainer.drain()
        assertTrue(result is DrainResult.Success)
        assertEquals(0, (result as DrainResult.Success).processedCount)
    }

    @Test
    fun testDemoModeClearsQueueImmediately() = runBlocking {
        fakeTokenManager.setDemoMode(true)
        fakeDao.enqueue(MutationQueueEntity(id = 1, endpoint = "schedule/slot", httpMethod = "POST", payloadJson = "{}"))

        val result = drainer.drain()
        assertTrue(result is DrainResult.Success)
        assertEquals(0, (result as DrainResult.Success).processedCount)
        assertTrue(fakeDao.getAllPendingMutations().isEmpty())
    }

    @Test
    fun testDrainProcessesAndDeletesSuccessfulMutations() = runBlocking {
        val saveRequest = SaveSlotRequest(
            weekStart = "2026-10-05",
            slotKey = "2026-10-05_09:00",
            plannedTask = "Offline Task",
            actualTask = "Offline Task",
            category = "Work"
        )
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 10,
                endpoint = "schedule/slot",
                httpMethod = "POST",
                payloadJson = json.encodeToString(saveRequest)
            )
        )

        val result = drainer.drain()
        assertTrue(result is DrainResult.Success)
        assertEquals(1, (result as DrainResult.Success).processedCount)
        assertTrue(fakeDao.getAllPendingMutations().isEmpty())
        assertEquals(1, fakeApiService.savedSlots.size)
        assertEquals("Offline Task", fakeApiService.savedSlots[0].plannedTask)
    }

    @Test
    fun testPoisonPillMutationRemovedOnClientError() = runBlocking {
        fakeApiService.shouldFailWith400 = true
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 99,
                endpoint = "schedule/slot",
                httpMethod = "POST",
                payloadJson = "{}"
            )
        )

        val result = drainer.drain()
        assertTrue(result is DrainResult.Success)
        assertTrue(fakeDao.getAllPendingMutations().isEmpty())
    }

    @Test
    fun testNetworkErrorHaltsQueueProcessing() = runBlocking {
        fakeApiService.shouldThrowNetworkError = true
        val validRequest = SaveSlotRequest(
            weekStart = "2026-10-05",
            slotKey = "2026-10-05_09:00",
            plannedTask = "Offline Task"
        )
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 101,
                endpoint = "schedule/slot",
                httpMethod = "POST",
                payloadJson = json.encodeToString(validRequest)
            )
        )

        val result = drainer.drain()
        assertTrue(result is DrainResult.NetworkError)
        assertEquals(1, fakeDao.getAllPendingMutations().size)
    }
    @Test
    fun testDrainCategoryMutationProcessesSuccessfully() = runBlocking {
        val cat = CategoryDto(id = "c1", name = "Test Cat", color = "#f0a", icon = "🎯")
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 10,
                endpoint = "categories",
                httpMethod = "POST",
                payloadJson = json.encodeToString(cat)
            )
        )

        val result = drainer.drain()

        assertTrue(result is DrainResult.Success)
        assertEquals(1, (result as DrainResult.Success).processedCount)
        assertTrue(fakeDao.getAllPendingMutations().isEmpty())
        assertEquals("#FF00AA", fakeApiService.createdCategories.single().color)
    }

    @Test
    fun testHttp429PreservesQueuedMutationAndReturnsRateLimited() = runBlocking {
        fakeApiService.shouldFailWith429 = true
        val saveRequest = SaveSlotRequest(
            weekStart = "2026-10-05",
            slotKey = "2026-10-05_09:00",
            plannedTask = "Rate Limited Slot"
        )
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 42,
                endpoint = "schedule/slot",
                httpMethod = "POST",
                payloadJson = json.encodeToString(saveRequest)
            )
        )

        val result = drainer.drain()

        assertTrue(result is DrainResult.RateLimited)
        assertEquals(45, (result as DrainResult.RateLimited).retryAfterSeconds)
        // Mutation MUST remain queued for retry
        assertEquals(1, fakeDao.getAllPendingMutations().size)
    }

    @Test
    fun testHttp403SuspensionPreservesOfflineMutationQueue() = runBlocking {
        fakeApiService.shouldFailWith403 = true
        val saveRequest = SaveSlotRequest(
            weekStart = "2026-10-05",
            slotKey = "2026-10-05_10:00",
            plannedTask = "Offline Work Preserved"
        )
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 43,
                endpoint = "schedule/slot",
                httpMethod = "POST",
                payloadJson = json.encodeToString(saveRequest)
            )
        )

        val result = drainer.drain()

        assertTrue(result is DrainResult.NetworkError)
        // Local pending mutations must NOT be dropped on 403
        assertEquals(1, fakeDao.getAllPendingMutations().size)
    }

    @Test
    fun testHttp413DiscardsOversizedNotesAndEmitsErrorEvent() = runBlocking {
        fakeApiService.shouldFailNotesWith413 = true
        val notesReq = SaveNotesRequest(
            weekStart = "2026-10-05",
            notes = "duplicate text",
            noteSheets = listOf(NoteSheet(id = "journal", title = "Weekly Journal", icon = "📓", content = "huge"))
        )
        fakeDao.enqueue(
            MutationQueueEntity(
                id = 55,
                endpoint = "todos/notes",
                httpMethod = "POST",
                payloadJson = json.encodeToString(notesReq)
            )
        )

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { drainer.payloadTooLargeEvents.first() }
        val result = drainer.drain()
        val emittedMsg = withTimeout(2000L) { eventDeferred.await() }

        assertTrue(result is DrainResult.PayloadTooLarge)
        assertTrue(emittedMsg.contains("50,000"))
        // Oversized payload is discarded so it does not retry forever
        assertTrue(fakeDao.getAllPendingMutations().isEmpty())
        // Duplicate legacy notes field was stripped before sending
        assertNull(fakeApiService.savedNotesRequests.single().notes)
    }
}

class FakeMutationQueueDao : MutationQueueDao {
    private val queue = mutableListOf<MutationQueueEntity>()
    private var nextId = 1L

    override suspend fun getAllPendingMutations(): List<MutationQueueEntity> {
        return queue.toList()
    }

    override suspend fun enqueue(mutation: MutationQueueEntity): Long {
        val assignedId = if (mutation.id > 0) mutation.id else nextId++
        queue.add(mutation.copy(id = assignedId))
        return assignedId
    }

    override suspend fun deleteMutation(id: Long) {
        queue.removeAll { it.id == id }
    }

    override suspend fun clearQueue() {
        queue.clear()
    }
}

class FakeTokenManager : TokenManager(null) {
    private var isDemo = false
    override fun saveToken(token: String) {}
    override fun getToken(): String? = "mock-token"
    override fun clearToken() {}
    override fun setDemoMode(isDemo: Boolean) { this.isDemo = isDemo }
    override fun isDemoMode(): Boolean = isDemo
}

class FakeDayFlowApiService : DayFlowApiService {
    var shouldFailWith400 = false
    var shouldFailWith403 = false
    var shouldFailWith429 = false
    var shouldFailNotesWith413 = false
    var shouldThrowNetworkError = false
    val savedSlots = mutableListOf<SaveSlotRequest>()
    val createdCategories = mutableListOf<CategoryDto>()
    val savedNotesRequests = mutableListOf<SaveNotesRequest>()

    override suspend fun register(request: RegisterRequest): Response<AuthResponse> = TODO()
    override suspend fun login(request: LoginRequest): Response<AuthResponse> = TODO()
    override suspend fun googleLogin(request: com.dayflowapp.mobile.data.model.GoogleLoginRequest): Response<AuthResponse> = TODO()
    override suspend fun getAuthConfig(): Response<com.dayflowapp.mobile.data.model.AuthConfigResponse> = TODO()
    override suspend fun getCurrentUser(): Response<UserProfileResponse> = TODO()
    override suspend fun forgotPassword(request: ForgotPasswordRequest): Response<MessageResponse> = TODO()
    override suspend fun changePassword(request: com.dayflowapp.mobile.data.model.ChangePasswordRequest): Response<ChangePasswordResponse> = TODO()
    override suspend fun logout(request: LogoutRequest): Response<MessageResponse> = Response.success(MessageResponse("Signed out"))
    override suspend fun getWeekSchedule(weekStart: String): Response<WeekScheduleResponse> = TODO()

    override suspend fun saveSlot(request: SaveSlotRequest): Response<SaveSlotResponse> {
        if (shouldThrowNetworkError) throw IOException("Simulated network disconnection")
        if (shouldFailWith429) {
            val rawResponse = okhttp3.Response.Builder()
                .code(429)
                .message("Too Many Requests")
                .protocol(Protocol.HTTP_1_1)
                .request(Request.Builder().url("https://dayflowlive.com/api/schedule/slot").build())
                .headers(Headers.headersOf("Retry-After", "45"))
                .build()
            return Response.error(
                """{"error":"Rate limit exceeded","retryAfterSeconds":45}""".toResponseBody("application/json".toMediaType()),
                rawResponse
            )
        }
        if (shouldFailWith403) {
            return Response.error(
                403,
                """{"error":"Account suspended"}""".toResponseBody("application/json".toMediaType())
            )
        }
        if (shouldFailWith400) {
            return Response.error(400, "Bad Request".toResponseBody("application/json".toMediaType()))
        }
        savedSlots.add(request)
        return Response.success(
            SaveSlotResponse(
                message = "Saved",
                slot = SlotDto(
                    slotKey = request.slotKey,
                    plannedTask = request.plannedTask,
                    actualTask = request.actualTask,
                    category = request.category,
                    plannedDuration = request.plannedDuration,
                    actualDuration = request.actualDuration,
                    status = request.status,
                    notes = request.notes
                )
            )
        )
    }

    override suspend fun deleteSlot(request: DeleteSlotRequest): Response<MessageResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(MessageResponse("Deleted"))
    }

    override suspend fun logHabit(request: LogHabitRequest): Response<LogHabitResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(
            LogHabitResponse(
                message = "Logged",
                habit = HabitLogDto(
                    id = "h1",
                    habitName = request.habitName,
                    category = request.category,
                    pointsImpact = request.pointsImpact,
                    notes = request.notes,
                    logTime = "2026-10-05T09:00:00Z"
                )
            )
        )
    }

    override suspend fun deleteHabit(id: String): Response<MessageResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(MessageResponse("Deleted"))
    }

    override suspend fun getWeekTodos(weekStart: String): Response<WeekTodosResponse> = TODO()

    override suspend fun createTodo(request: CreateTodoRequest): Response<TodoItemDto> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(
            TodoItemDto(
                id = "t1",
                weekStart = request.weekStart,
                title = request.title,
                isCompleted = false
            )
        )
    }

    override suspend fun updateTodo(id: String, request: UpdateTodoRequest): Response<TodoItemDto> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(
            TodoItemDto(
                id = id,
                weekStart = "2026-10-05",
                title = "Todo",
                isCompleted = request.isCompleted ?: false
            )
        )
    }

    override suspend fun deleteTodo(id: String): Response<MessageResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(MessageResponse("Deleted"))
    }

    override suspend fun saveNotes(request: SaveNotesRequest): Response<MessageResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        savedNotesRequests.add(request)
        if (shouldFailNotesWith413) {
            return Response.error(
                413,
                """{"error":"Note sheet \"Weekly Journal\" exceeds the 50,000-character limit. Please shorten it or split into a new sheet."}"""
                    .toResponseBody("application/json".toMediaType())
            )
        }
        return Response.success(MessageResponse("Saved"))
    }

    override suspend fun getCategories(): Response<CategoriesResponse> = TODO()

    override suspend fun createCategory(request: CategoryDto): Response<CategoryDto> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        createdCategories.add(request)
        return Response.success(request)
    }

    override suspend fun deleteCategory(id: String): Response<Unit> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(Unit)
    }
    override suspend fun getTemplates(): Response<TemplatesResponse> = TODO()

    override suspend fun createTemplate(request: DayTemplateDto): Response<TemplateUpsertResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(TemplateUpsertResponse(template = request))
    }

    override suspend fun updateTemplate(id: String, request: DayTemplateDto): Response<TemplateUpsertResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(TemplateUpsertResponse(template = request))
    }

    override suspend fun deleteTemplate(id: String): Response<Unit> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(Unit)
    }

    override suspend fun deleteAccount(request: DeleteAccountRequest): Response<MessageResponse> {
        if (shouldThrowNetworkError) throw IOException("Network error")
        return Response.success(MessageResponse("Account deleted"))
    }
}
