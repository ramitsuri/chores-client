package com.ramitsuri.choresclient.viewmodel

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.ramitsuri.choresclient.android.testutils.FakeKeyValueStore
import com.ramitsuri.choresclient.data.db.Database
import com.ramitsuri.choresclient.data.settings.PrefManager
import com.ramitsuri.choresclient.db.ChoresDatabase
import com.ramitsuri.choresclient.db.HouseEntity
import com.ramitsuri.choresclient.db.MemberEntity
import com.ramitsuri.choresclient.db.MemberHouseEntity
import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.model.entities.Task
import com.ramitsuri.choresclient.model.enums.ActiveStatus
import com.ramitsuri.choresclient.model.enums.RepeatUnit
import com.ramitsuri.choresclient.model.view.TaskDetails
import com.ramitsuri.choresclient.network.api.SyncApi
import com.ramitsuri.choresclient.repositories.SyncRepository
import com.ramitsuri.choresclient.repositories.TaskUploadResult
import com.ramitsuri.choresclient.repositories.TasksRepository
import com.ramitsuri.choresclient.utils.DispatcherProvider
import com.ramitsuri.choresclient.utils.LogHelper
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

@OptIn(ExperimentalCoroutinesApi::class)
class AddEditTaskViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var database: Database
    private lateinit var syncRepository: SyncRepository
    private lateinit var fakeTasksRepository: FakeTasksRepository
    private lateinit var prefManager: PrefManager
    private lateinit var dispatcherProvider: DispatcherProvider

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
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
        dispatcherProvider = DispatcherProvider(
            io = testDispatcher,
            default = testDispatcher,
            main = testDispatcher
        )
        database = Database(driver, dispatcherProvider)

        val client = HttpClient(MockEngine { respond("") })
        val syncApi = SyncApi(client, "http://localhost", testDispatcher)
        syncRepository = SyncRepository(
            database.houseDao,
            database.memberHouseAssociationDao,
            database.memberDao,
            syncApi
        )

        val keyValueStore = FakeKeyValueStore()
        prefManager = PrefManager(keyValueStore, keyValueStore)
        fakeTasksRepository = FakeTasksRepository()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        stopKoin()
    }

    @Test
    fun testAddTask_defaultMemberMatchesLoggedInUser() = runTest(testDispatcher) {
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
        database.memberDao.clearAndInsert(
            listOf(
                MemberEntity("member1", "Ramit"),
                MemberEntity("member2", "Other")
            )
        )
        database.memberHouseAssociationDao.clearAndInsert(
            listOf(
                MemberHouseEntity("assoc1", "member1", "house1"),
                MemberHouseEntity("assoc2", "member2", "house1")
            )
        )
        prefManager.setLoggedInMemberId("member2")

        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        val selectedMember = viewModel.state.value.members.firstOrNull { it.getIsSelected() }
        assertEquals("member2", selectedMember?.getId())
    }

    @Test
    fun testAddTask_defaultMemberFallsBackToFirstMember_whenLoggedInUserNotInHouse() = runTest(testDispatcher) {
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
        database.memberDao.clearAndInsert(
            listOf(
                MemberEntity("member1", "Ramit"),
                MemberEntity("member2", "Other")
            )
        )
        database.memberHouseAssociationDao.clearAndInsert(
            listOf(
                MemberHouseEntity("assoc1", "member1", "house1"),
                MemberHouseEntity("assoc2", "member2", "house1")
            )
        )
        prefManager.setLoggedInMemberId("member3")

        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        val selectedMember = viewModel.state.value.members.firstOrNull { it.getIsSelected() }
        assertEquals("member1", selectedMember?.getId())
    }

    @Test
    fun testAddTask_preferActiveHouseOverPaused() = runTest(testDispatcher) {
        database.houseDao.clearAndInsert(
            listOf(
                HouseEntity(
                    id = "house1",
                    name = "Paused House",
                    createdByMemberId = "member1",
                    createdDate = Instant.fromEpochMilliseconds(1000L),
                    status = ActiveStatus.PAUSED
                ),
                HouseEntity(
                    id = "house2",
                    name = "Active House",
                    createdByMemberId = "member1",
                    createdDate = Instant.fromEpochMilliseconds(1000L),
                    status = ActiveStatus.ACTIVE
                )
            )
        )

        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        val selectedHouse = viewModel.state.value.houses.firstOrNull { it.getIsSelected() }
        assertEquals("house2", selectedHouse?.getId())
    }

    @Test
    fun testAddTaskRequested_doesNotLeaveLoadingTrue_whenInvalid() = runTest(testDispatcher) {
        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        assertFalse(viewModel.state.value.enableAddTask)

        viewModel.addTaskRequested()
        testScheduler.runCurrent()

        assertFalse(viewModel.state.value.loading)
    }

    @Test
    fun testEditTaskRequested_doesNotLeaveLoadingTrue_whenInvalid() = runTest(testDispatcher) {
        val sampleTask = createSampleTask("task1")
        fakeTasksRepository.taskToReturn = sampleTask

        val viewModel = EditTaskViewModel(
            taskId = "task1",
            tasksRepository = fakeTasksRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        viewModel.onTaskNameUpdated("")
        assertFalse(viewModel.state.value.enableEditTask)

        viewModel.editTaskRequested()
        testScheduler.runCurrent()

        assertFalse(viewModel.state.value.loading)
    }

    @Test
    fun testValidation_repeatValueZero_disablesSaveForRepeatingUnit() = runTest(testDispatcher) {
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
        database.memberDao.clearAndInsert(listOf(MemberEntity("member1", "Ramit")))
        database.memberHouseAssociationDao.clearAndInsert(listOf(MemberHouseEntity("assoc1", "member1", "house1")))

        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        viewModel.onTaskNameUpdated("Valid Task Name")
        assertTrue(viewModel.state.value.enableAddTask)

        viewModel.onRepeatUnitSelected(RepeatUnit.DAY.key.toString())
        viewModel.onRepeatValueUpdated("0")

        assertFalse(viewModel.state.value.enableAddTask)

        viewModel.onRepeatValueUpdated("1")
        assertTrue(viewModel.state.value.enableAddTask)
    }

    @Test
    fun testValidation_taskNameExceeding50Chars_disablesSave() = runTest(testDispatcher) {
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
        database.memberDao.clearAndInsert(listOf(MemberEntity("member1", "Ramit")))
        database.memberHouseAssociationDao.clearAndInsert(listOf(MemberHouseEntity("assoc1", "member1", "house1")))

        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        val name51Chars = "a".repeat(51)
        viewModel.onTaskNameUpdated(name51Chars)
        assertFalse(viewModel.state.value.enableAddTask)

        val name50Chars = "a".repeat(50)
        viewModel.onTaskNameUpdated(name50Chars)
        assertTrue(viewModel.state.value.enableAddTask)
    }

    @Test
    fun testAddTask_trimsNameAndDescriptionBeforeSubmitting() = runTest(testDispatcher) {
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
        database.memberDao.clearAndInsert(listOf(MemberEntity("member1", "Ramit")))
        database.memberHouseAssociationDao.clearAndInsert(listOf(MemberHouseEntity("assoc1", "member1", "house1")))

        val viewModel = AddTaskViewModel(
            tasksRepository = fakeTasksRepository,
            syncRepository = syncRepository,
            prefManager = prefManager,
            dispatchers = dispatcherProvider
        )
        testScheduler.runCurrent()

        viewModel.onTaskNameUpdated("  Trimmed Task  ")
        viewModel.onTaskDescriptionUpdated("  Trimmed Desc  ")
        viewModel.addTaskRequested()
        testScheduler.runCurrent()

        assertEquals("Trimmed Task", fakeTasksRepository.lastAddedName)
        assertEquals("Trimmed Desc", fakeTasksRepository.lastAddedDescription)
    }

    private fun createSampleTask(id: String) = Task(
        id = id,
        name = "Sample Task",
        description = "Sample Description",
        dueDateTime = LocalDateTime(2025, 1, 1, 10, 0),
        repeatValue = 1,
        repeatUnit = RepeatUnit.NONE,
        repeatEndDateTime = null,
        houseId = "house1",
        memberId = "member1",
        rotateMember = false,
        createdDate = Instant.fromEpochMilliseconds(1000L),
        status = ActiveStatus.ACTIVE
    )

    private class FakeTasksRepository : TasksRepository {
        var taskToReturn: Task? = null
        var lastAddedName: String? = null
        var lastAddedDescription: String? = null
        var lastEditedName: String? = null
        var lastEditedDescription: String? = null

        override suspend fun fetchTasks(): Result<Unit> = Result.Success(Unit)
        override suspend fun uploadLocal(): List<String> = emptyList()
        override suspend fun uploadLocalWithResult(): TaskUploadResult = TaskUploadResult.NothingToUpload
        override fun getTasksFlow(): Flow<List<TaskDetails>> = flowOf(emptyList())
        override fun getUnsyncedTasksFlow(): Flow<List<TaskDetails>> = flowOf(emptyList())
        override suspend fun getTask(id: String): Task? = taskToReturn

        override suspend fun addTask(
            name: String,
            description: String,
            dueDateTime: LocalDateTime,
            repeatValue: Long,
            repeatUnit: RepeatUnit,
            repeatEndDateTime: LocalDateTime?,
            houseId: String,
            memberId: String,
            rotateMember: Boolean
        ): Result<Unit> {
            lastAddedName = name
            lastAddedDescription = description
            return Result.Success(Unit)
        }

        override suspend fun editTask(
            taskId: String,
            name: String?,
            description: String?,
            dueDateTime: LocalDateTime?,
            repeatValue: Long?,
            repeatUnit: RepeatUnit?,
            repeatEndDateTime: LocalDateTime?,
            rotateMember: Boolean?,
            status: ActiveStatus?
        ): Result<Unit> {
            lastEditedName = name
            lastEditedDescription = description
            return Result.Success(Unit)
        }
    }
}
