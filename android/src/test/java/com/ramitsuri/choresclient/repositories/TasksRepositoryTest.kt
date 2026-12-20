package com.ramitsuri.choresclient.repositories

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.ramitsuri.choresclient.android.testutils.FakeAlarmHandler
import com.ramitsuri.choresclient.data.db.Database
import com.ramitsuri.choresclient.db.ChoresDatabase
import com.ramitsuri.choresclient.db.HouseEntity
import com.ramitsuri.choresclient.db.MemberEntity
import com.ramitsuri.choresclient.db.TaskAssignmentEntity
import com.ramitsuri.choresclient.db.TaskEntity
import com.ramitsuri.choresclient.db.TaskOutboxEntity
import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.model.enums.ActiveStatus
import com.ramitsuri.choresclient.model.enums.CreateType
import com.ramitsuri.choresclient.model.enums.ProgressStatus
import com.ramitsuri.choresclient.model.enums.RepeatUnit
import com.ramitsuri.choresclient.model.error.EditTaskError
import com.ramitsuri.choresclient.network.api.TasksApi
import com.ramitsuri.choresclient.utils.ContentDownloadRequestHandler
import com.ramitsuri.choresclient.utils.DispatcherProvider
import com.ramitsuri.choresclient.utils.LogHelper
import com.ramitsuri.choresclient.utils.SyncStatus
import com.ramitsuri.choresclient.utils.SyncWorkState
import com.ramitsuri.choresclient.utils.TaskUploadRequestHandler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.time.Clock
import kotlin.time.Instant

class TasksRepositoryTest {

    private lateinit var database: Database
    private lateinit var fakeTaskUploadRequestHandler: FakeTaskUploadRequestHandler
    private lateinit var fakeAlarmHandler: FakeAlarmHandler
    private lateinit var fakeContentDownloadRequestHandler: FakeContentDownloadRequestHandler

    @Before
    fun setUp() {
        startKoin {
            modules(module {
                single {
                    LogHelper(
                        enableLocal = false,
                        enableRemote = false,
                        deviceDetails = "test"
                    )
                }
            })
        }

        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        ChoresDatabase.Schema.create(driver)
        val dispatcherProvider = DispatcherProvider()
        database = Database(driver, dispatcherProvider)
        fakeTaskUploadRequestHandler = FakeTaskUploadRequestHandler()
        fakeAlarmHandler = FakeAlarmHandler()
        fakeContentDownloadRequestHandler = FakeContentDownloadRequestHandler()
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun testFetchTasksSuccess() = runTest {
        val responseJson = """
            [
                {
                    "id": "task1",
                    "name": "Clean Kitchen",
                    "description": "Clean counters",
                    "dueDateTime": "2023-10-01T10:00:00",
                    "repeatValue": 1,
                    "repeatUnit": "2",
                    "repeatEndDateTime": null,
                    "houseId": "house1",
                    "memberId": "member1",
                    "rotateMember": true,
                    "createdDate": "2023-10-01T10:00:00Z",
                    "status": 1
                }
            ]
        """.trimIndent()

        val mockEngine = MockEngine { request ->
            if (request.url.encodedPath == "/tasks/batch") {
                respond(
                    content = """{"successfulRequestIds":[],"deleteTaskAssignmentsTaskIds":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                assertEquals("/tasks", request.url.encodedPath)
                respond(
                    content = responseJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
        }

        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val result = repository.fetchTasks()
        assertTrue(result is Result.Success)

        val savedTask = database.taskDao.get("task1")
        assertNotNull(savedTask)
        assertEquals("Clean Kitchen", savedTask?.name)
    }

    @Test
    fun testGetTasksFlowResolvesMemberAndHouseNames() = runTest {
        database.memberDao.clearAndInsert(listOf(MemberEntity("member1", "Ramit")))
        database.houseDao.clearAndInsert(
            listOf(
                HouseEntity(
                    id = "house1",
                    name = "Home",
                    createdByMemberId = "member1",
                    createdDate = Instant.fromEpochMilliseconds(1000L),
                    status = ActiveStatus.ACTIVE
                )
            )
        )

        val responseJson = """
            [
                {
                    "id": "task1",
                    "name": "Clean Kitchen",
                    "description": "Clean counters",
                    "dueDateTime": "2023-10-01T10:00:00",
                    "repeatValue": 1,
                    "repeatUnit": "2",
                    "repeatEndDateTime": null,
                    "houseId": "house1",
                    "memberId": "member1",
                    "rotateMember": true,
                    "createdDate": "2023-10-01T10:00:00Z",
                    "status": 1
                }
            ]
        """.trimIndent()

        val fetchApi = TasksApi(
            HttpClient(MockEngine { request ->
                respond(
                    if (request.url.encodedPath == "/tasks/batch") """{"successfulRequestIds":[],"deleteTaskAssignmentsTaskIds":[]}""" else responseJson,
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json")
                )
            }) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } },
            "http://localhost",
            Dispatchers.Unconfined
        )
        val fetchRepo = DefaultTasksRepository(
            fetchApi,
            database.taskDao,
            database.taskOutboxDao,
            database.taskAssignmentDao,
            database.memberDao,
            database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )
        fetchRepo.fetchTasks()

        val taskDetailsList = fetchRepo.getTasksFlow().first()
        assertEquals(1, taskDetailsList.size)
        val details = taskDetailsList.first()
        assertEquals("task1", details.task.id)
        assertEquals("Ramit", details.memberName)
        assertEquals("Home", details.houseName)
    }

    @Test
    fun testAddTaskSavesToOutboxAndRequestsSync() = runTest {
        val mockEngine = MockEngine { respond("""{"successfulRequestIds":[],"deleteTaskAssignmentsTaskIds":[]}""", HttpStatusCode.OK) }
        val client = HttpClient(mockEngine)
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val result = repository.addTask(
            name = "Test Task",
            description = "Test Description",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false
        )

        assertTrue(result is Result.Success)
        assertTrue(fakeTaskUploadRequestHandler.delayedUploadRequested)

        val outboxItems = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, outboxItems.size)
        val pendingTask = outboxItems.first()
        assertEquals("Test Task", pendingTask.name)
        assertEquals("add", pendingTask.type)
    }

    @Test
    fun testEditTaskSavesToOutboxAndRequestsSync() = runTest {
        val existingTask = TaskEntity(
            id = "task1",
            name = "Original Name",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            createdDate = Instant.fromEpochMilliseconds(1000L),
            status = ActiveStatus.ACTIVE
        )
        database.taskDao.insert(existingTask)

        val mockEngine = MockEngine { respond("""{"successfulRequestIds":[],"deleteTaskAssignmentsTaskIds":[]}""", HttpStatusCode.OK) }
        val client = HttpClient(mockEngine)
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val result = repository.editTask(
            taskId = "task1",
            name = "Updated Name",
            description = null,
            dueDateTime = null,
            repeatValue = null,
            repeatUnit = null,
            repeatEndDateTime = null,
            rotateMember = null,
            status = null
        )

        assertTrue(result is Result.Success)
        assertTrue(fakeTaskUploadRequestHandler.delayedUploadRequested)

        val outboxItems = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, outboxItems.size)
        val updatedTask = outboxItems.first()
        assertEquals("Updated Name", updatedTask.name)
        assertEquals("edit", updatedTask.type)
        assertEquals("task1", updatedTask.taskId)
    }

    @Test
    fun testUploadLocalSuccessDeletesOutboxItems() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_1",
            type = "add",
            taskId = null,
            name = "New Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val mockEngine = MockEngine { request ->
            assertEquals("/tasks/batch", request.url.encodedPath)
            respond(
                content = """{"successfulRequestIds":["outbox_1"],"deleteTaskAssignmentsTaskIds":[]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            defaultRequest {
                contentType(ContentType.Application.Json)
            }
        }
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val uploadedIds = repository.uploadLocal()
        assertEquals(1, uploadedIds.size)
        assertEquals("outbox_1", uploadedIds.first())

        val pendingAfter = database.taskOutboxDao.getOutboxItems()
        assertTrue(pendingAfter.isEmpty())
    }

    @Test
    fun testUploadLocalDeleteTaskAssignmentsTaskIdsOnlyDeletesUnsyncedTodo() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_1",
            type = "edit",
            taskId = "task1",
            name = "Updated Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val assign1 = TaskAssignmentEntity(
            id = "assign1",
            progressStatus = ProgressStatus.TODO,
            progressStatusDate = Instant.fromEpochMilliseconds(1000L),
            taskId = "task1",
            memberId = "member1",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            createDate = Instant.fromEpochMilliseconds(500L),
            createType = CreateType.AUTO,
            shouldUpload = false,
            shouldTransfer = false
        )
        val assign2 = TaskAssignmentEntity(
            id = "assign2",
            progressStatus = ProgressStatus.DONE,
            progressStatusDate = Instant.fromEpochMilliseconds(1000L),
            taskId = "task1",
            memberId = "member1",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            createDate = Instant.fromEpochMilliseconds(500L),
            createType = CreateType.AUTO,
            shouldUpload = false,
            shouldTransfer = false
        )
        val assign3 = TaskAssignmentEntity(
            id = "assign3",
            progressStatus = ProgressStatus.WONT_DO,
            progressStatusDate = Instant.fromEpochMilliseconds(1000L),
            taskId = "task1",
            memberId = "member1",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            createDate = Instant.fromEpochMilliseconds(500L),
            createType = CreateType.AUTO,
            shouldUpload = false,
            shouldTransfer = false
        )
        val assign4 = TaskAssignmentEntity(
            id = "assign4",
            progressStatus = ProgressStatus.TODO,
            progressStatusDate = Instant.fromEpochMilliseconds(1000L),
            taskId = "task1",
            memberId = "member1",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            createDate = Instant.fromEpochMilliseconds(500L),
            createType = CreateType.AUTO,
            shouldUpload = true,
            shouldTransfer = true
        )
        database.taskAssignmentDao.insert(listOf(assign1, assign2, assign3, assign4))

        fakeAlarmHandler.schedule(
            listOf(
                com.ramitsuri.choresclient.model.entities.AssignmentAlarm(
                    assignmentId = "assign1",
                    showAtTime = LocalDateTime(2025, 1, 15, 10, 0)
                )
            )
        )

        val mockEngine = MockEngine { request ->
            assertEquals("/tasks/batch", request.url.encodedPath)
            respond(
                content = """{"successfulRequestIds":["outbox_1"],"deleteTaskAssignmentsTaskIds":["task1"]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            defaultRequest { contentType(ContentType.Application.Json) }
        }
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val uploadedIds = repository.uploadLocal()
        assertEquals(1, uploadedIds.size)

        val remainingAssignments = database.taskAssignmentDao.getAll().map { it.id }.toSet()
        assertEquals(3, remainingAssignments.size)
        assertTrue(remainingAssignments.contains("assign2"))
        assertTrue(remainingAssignments.contains("assign3"))
        assertTrue(remainingAssignments.contains("assign4"))
        assertTrue(!remainingAssignments.contains("assign1"))

        // Verify alarm for assign1 cancelled
        assertEquals(null, fakeAlarmHandler.get("assign1"))
        // Verify delayed download requested
        assertTrue(fakeContentDownloadRequestHandler.delayedDownloadRequested)
    }

    @Test
    fun testUploadLocalWithResultReturnsNothingToUploadWhenOutboxEmpty() = runTest {
        val mockEngine = MockEngine { respond("""{"successfulRequestIds":[],"deleteTaskAssignmentsTaskIds":[]}""", HttpStatusCode.OK) }
        val client = HttpClient(mockEngine)
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val result = repository.uploadLocalWithResult()
        assertEquals(TaskUploadResult.NothingToUpload, result)
    }

    @Test
    fun testUploadLocalWithResultReturnsSuccessWhenApiSucceeds() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_1",
            type = "add",
            taskId = null,
            name = "New Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val mockEngine = MockEngine { respond("""{"successfulRequestIds":["outbox_1"],"deleteTaskAssignmentsTaskIds":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val result = repository.uploadLocalWithResult()
        assertEquals(TaskUploadResult.Success(listOf("outbox_1")), result)
        assertTrue(database.taskOutboxDao.getOutboxItems().isEmpty())
    }

    @Test
    fun testUploadLocalWithResultReturnsFailureOnNetworkErrorLeavingOutboxIntact() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_1",
            type = "add",
            taskId = null,
            name = "New Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val mockEngine = MockEngine { respond("Server error", HttpStatusCode.InternalServerError) }
        val client = HttpClient(mockEngine)
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)

        val repository = DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )

        val result = repository.uploadLocalWithResult()
        assertEquals(TaskUploadResult.Failure(retryable = true), result)
        assertEquals(1, database.taskOutboxDao.getOutboxItems().size)
    }

    @Test
    fun testAddTaskFollowedByGetTaskReturnsUnsyncedTask() = runTest {
        val repository = createRepository()
        val addResult = repository.addTask(
            name = "New Unsynced Task",
            description = "Task Description",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false
        )
        assertTrue(addResult is Result.Success)

        val outboxItems = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, outboxItems.size)
        val newId = outboxItems.first().id

        val task = repository.getTask(newId)
        assertNotNull(task)
        assertEquals(newId, task?.id)
        assertEquals("New Unsynced Task", task?.name)
        assertEquals("Task Description", task?.description)
    }

    @Test
    fun testAddTaskFollowedByEditTaskUpdatesAddOutboxRow() = runTest {
        val repository = createRepository()
        repository.addTask(
            name = "Original Name",
            description = "Original Description",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false
        )

        val outboxItemsBefore = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, outboxItemsBefore.size)
        val newId = outboxItemsBefore.first().id

        val editResult = repository.editTask(
            taskId = newId,
            name = "B",
            description = null,
            dueDateTime = null,
            repeatValue = null,
            repeatUnit = null,
            repeatEndDateTime = null,
            rotateMember = null,
            status = null
        )
        assertTrue(editResult is Result.Success)

        val outboxItemsAfter = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, outboxItemsAfter.size)
        val outboxRow = outboxItemsAfter.first()
        assertEquals(newId, outboxRow.id)
        assertEquals("add", outboxRow.type)
        assertEquals("B", outboxRow.name)
        assertEquals("Original Description", outboxRow.description)
    }

    @Test
    fun testSyncedTaskEditedTwicePreservesBothEdits() = runTest {
        val existingTask = TaskEntity(
            id = "task1",
            name = "Original Name",
            description = "Original Description",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            createdDate = Clock.System.now(),
            status = ActiveStatus.ACTIVE
        )
        database.taskDao.insert(listOf(existingTask))

        val repository = createRepository()

        // 1st edit: change name to "B"
        repository.editTask(
            taskId = "task1",
            name = "B",
            description = null,
            dueDateTime = null,
            repeatValue = null,
            repeatUnit = null,
            repeatEndDateTime = null,
            rotateMember = null,
            status = null
        )

        // 2nd edit: change description to "D2"
        repository.editTask(
            taskId = "task1",
            name = null,
            description = "D2",
            dueDateTime = null,
            repeatValue = null,
            repeatUnit = null,
            repeatEndDateTime = null,
            rotateMember = null,
            status = null
        )

        val outboxItems = database.taskOutboxDao.getOutboxItems()
        assertEquals(2, outboxItems.size)

        val secondEdit = outboxItems[1]
        assertEquals("B", secondEdit.name)
        assertEquals("D2", secondEdit.description)

        val taskFromGet = repository.getTask("task1")
        assertNotNull(taskFromGet)
        assertEquals("B", taskFromGet?.name)
        assertEquals("D2", taskFromGet?.description)
    }

    @Test
    fun testUploadLocal_nonRetryableFailure_removedFromOutbox() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_1",
            type = "add",
            taskId = null,
            name = "New Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val mockEngine = MockEngine { request ->
            assertEquals("/tasks/batch", request.url.encodedPath)
            respond(
                content = """
                    {
                        "successfulRequestIds": [],
                        "deleteTaskAssignmentsTaskIds": [],
                        "failedRequests": [
                            {
                                "clientRequestId": "outbox_1",
                                "reason": "House not found",
                                "retryable": false
                            }
                        ]
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val repository = createRepository(mockEngine)

        val result = repository.uploadLocalWithResult()
        assertTrue(result is TaskUploadResult.Success)
        val successResult = result as TaskUploadResult.Success
        assertTrue(successResult.ids.isEmpty())

        val pendingAfter = database.taskOutboxDao.getOutboxItems()
        assertTrue(pendingAfter.isEmpty())
    }

    @Test
    fun testUploadLocal_retryableFailure_staysInOutboxAndReturnsFailure() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_1",
            type = "add",
            taskId = null,
            name = "New Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val mockEngine = MockEngine { request ->
            assertEquals("/tasks/batch", request.url.encodedPath)
            respond(
                content = """
                    {
                        "successfulRequestIds": [],
                        "deleteTaskAssignmentsTaskIds": [],
                        "failedRequests": [
                            {
                                "clientRequestId": "outbox_1",
                                "reason": "Database locked",
                                "retryable": true
                            }
                        ]
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val repository = createRepository(mockEngine)

        val result = repository.uploadLocalWithResult()
        assertTrue(result is TaskUploadResult.Failure)
        val failureResult = result as TaskUploadResult.Failure
        assertTrue(failureResult.retryable)

        val pendingAfter = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, pendingAfter.size)
        assertEquals("outbox_1", pendingAfter.first().id)
    }

    @Test
    fun testUploadLocal_mixedSuccessRetryableAndNonRetryable() = runTest {
        val item1 = TaskOutboxEntity(
            id = "outbox_success",
            type = "add",
            taskId = null,
            name = "Task 1",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        val item2 = TaskOutboxEntity(
            id = "outbox_non_retryable",
            type = "add",
            taskId = null,
            name = "Task 2",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        val item3 = TaskOutboxEntity(
            id = "outbox_retryable",
            type = "add",
            taskId = null,
            name = "Task 3",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(item1)
        database.taskOutboxDao.insert(item2)
        database.taskOutboxDao.insert(item3)

        val mockEngine = MockEngine { request ->
            assertEquals("/tasks/batch", request.url.encodedPath)
            respond(
                content = """
                    {
                        "successfulRequestIds": ["outbox_success"],
                        "deleteTaskAssignmentsTaskIds": [],
                        "failedRequests": [
                            {
                                "clientRequestId": "outbox_non_retryable",
                                "reason": "Invalid data",
                                "retryable": false
                            },
                            {
                                "clientRequestId": "outbox_retryable",
                                "reason": "Server busy",
                                "retryable": true
                            }
                        ]
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val repository = createRepository(mockEngine)

        val result = repository.uploadLocalWithResult()
        assertTrue(result is TaskUploadResult.Failure)
        val failureResult = result as TaskUploadResult.Failure
        assertTrue(failureResult.retryable)

        val pendingAfter = database.taskOutboxDao.getOutboxItems()
        assertEquals(1, pendingAfter.size)
        assertEquals("outbox_retryable", pendingAfter.first().id)
    }

    @Test
    fun testEditUnsyncedTaskWhileUploadInFlight_waitsForUploadAndReportsTaskNotFound() = runTest {
        val outboxItem = TaskOutboxEntity(
            id = "outbox_inflight",
            type = "add",
            taskId = null,
            name = "Original Task",
            description = "Desc",
            dueDateTime = LocalDateTime(2025, 1, 15, 10, 0),
            repeatValue = 1,
            repeatUnit = RepeatUnit.DAY,
            repeatEndDateTime = null,
            houseId = "house1",
            memberId = "member1",
            rotateMember = false,
            status = ActiveStatus.ACTIVE,
            createdDate = Clock.System.now()
        )
        database.taskOutboxDao.insert(outboxItem)

        val uploadStarted = CompletableDeferred<Unit>()
        val allowUploadToFinish = CompletableDeferred<Unit>()
        val mockEngine = MockEngine {
            uploadStarted.complete(Unit)
            allowUploadToFinish.await()
            respond(
                content = """
                    {
                        "successfulRequestIds": ["outbox_inflight"],
                        "deleteTaskAssignmentsTaskIds": [],
                        "tasks": [
                            {
                                "id": "server_task_1",
                                "name": "Original Task",
                                "description": "Desc",
                                "dueDateTime": "2025-01-15T10:00:00",
                                "repeatValue": 1,
                                "repeatUnit": 2,
                                "repeatEndDateTime": null,
                                "houseId": "house1",
                                "memberId": "member1",
                                "rotateMember": false,
                                "createdDate": "2025-01-15T10:00:00Z",
                                "status": 1
                            }
                        ],
                        "failedRequests": []
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            )
        }
        val repository = createRepository(mockEngine)

        val uploadJob = launch { repository.uploadLocalWithResult() }
        uploadStarted.await()

        val editDeferred = async {
            repository.editTask(
                taskId = "outbox_inflight",
                name = "Edited While Uploading",
                description = null,
                dueDateTime = null,
                repeatValue = null,
                repeatUnit = null,
                repeatEndDateTime = null,
                rotateMember = null,
                status = null,
            )
        }

        // Wait until edit has started and is suspended behind uploadMutex
        yield()
        assertTrue(!editDeferred.isCompleted)

        allowUploadToFinish.complete(Unit)
        uploadJob.join()
        val editResult = editDeferred.await()

        assertTrue(editResult is Result.Failure)
        assertEquals(EditTaskError.TaskNotFound, (editResult as Result.Failure).error)
        assertTrue(database.taskOutboxDao.getOutboxItems().isEmpty())
    }

    private fun createRepository(mockEngine: MockEngine = MockEngine { respond("", HttpStatusCode.OK) }): DefaultTasksRepository {
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        val api = TasksApi(client, "http://localhost", Dispatchers.Unconfined)
        return DefaultTasksRepository(
            api = api,
            taskDao = database.taskDao,
            taskOutboxDao = database.taskOutboxDao,
            taskAssignmentDao = database.taskAssignmentDao,
            memberDao = database.memberDao,
            houseDao = database.houseDao,
            memberHouseAssociationDao = database.memberHouseAssociationDao,
            taskUploadRequestHandler = fakeTaskUploadRequestHandler,
            alarmHandler = fakeAlarmHandler,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
        )
    }

    private class FakeTaskUploadRequestHandler : TaskUploadRequestHandler {
        var immediateUploadRequested = false
        var delayedUploadRequested = false

        override fun requestImmediateUpload(): Flow<Boolean> {
            immediateUploadRequested = true
            return flowOf(false)
        }

        override fun requestDelayedUpload() {
            delayedUploadRequested = true
        }

        override fun getUploadStatusFlow(): Flow<SyncStatus> {
            return flowOf(SyncStatus())
        }
    }

    private class FakeContentDownloadRequestHandler : ContentDownloadRequestHandler {
        var delayedDownloadRequested = false

        override fun requestImmediateDownload(
            forceDownload: Boolean,
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ): Flow<SyncWorkState> {
            return flowOf(SyncWorkState.SUCCEEDED)
        }

        override fun requestDelayedDownload(
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ) {
            delayedDownloadRequested = true
        }

        override fun getSyncStatusFlow(): Flow<SyncStatus> {
            return flowOf(SyncStatus())
        }
    }
}
