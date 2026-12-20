package com.ramitsuri.choresclient.repositories

import com.ramitsuri.choresclient.data.db.dao.HouseDao
import com.ramitsuri.choresclient.data.db.dao.MemberDao
import com.ramitsuri.choresclient.data.db.dao.MemberHouseAssociationDao
import com.ramitsuri.choresclient.data.db.dao.TaskAssignmentDao
import com.ramitsuri.choresclient.data.db.dao.TaskDao
import com.ramitsuri.choresclient.data.db.dao.TaskOutboxDao
import com.ramitsuri.choresclient.db.TaskEntity
import com.ramitsuri.choresclient.db.TaskOutboxEntity
import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.model.entities.Task
import com.ramitsuri.choresclient.model.enums.ActiveStatus
import com.ramitsuri.choresclient.model.enums.RepeatUnit
import com.ramitsuri.choresclient.model.error.EditTaskError
import com.ramitsuri.choresclient.model.view.TaskDetails
import com.ramitsuri.choresclient.network.api.TasksApi
import com.ramitsuri.choresclient.network.model.TaskBatchDto
import com.ramitsuri.choresclient.network.model.toTaskEntity
import com.ramitsuri.choresclient.reminder.AlarmHandler
import com.ramitsuri.choresclient.utils.ContentDownloadRequestHandler
import com.ramitsuri.choresclient.utils.LogHelper
import com.ramitsuri.choresclient.utils.TaskUploadRequestHandler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

sealed interface TaskUploadResult {
    data object NothingToUpload : TaskUploadResult
    data class Success(val ids: List<String>) : TaskUploadResult
    data class Failure(val retryable: Boolean) : TaskUploadResult
}

class DefaultTasksRepository(
    private val api: TasksApi,
    private val taskDao: TaskDao,
    private val taskOutboxDao: TaskOutboxDao,
    private val taskAssignmentDao: TaskAssignmentDao,
    private val memberDao: MemberDao,
    private val houseDao: HouseDao,
    private val memberHouseAssociationDao: MemberHouseAssociationDao,
    private val taskUploadRequestHandler: TaskUploadRequestHandler,
    private val alarmHandler: AlarmHandler,
    private val contentDownloadRequestHandler: ContentDownloadRequestHandler,
) : TasksRepository, KoinComponent {

    private val logger: LogHelper by inject()
    private val uploadMutex = Mutex()
    private val outboxMutex = Mutex()
    private val inFlightAddIds = mutableSetOf<String>()

    override suspend fun uploadLocalWithResult(): TaskUploadResult = uploadMutex.withLock {
        val outboxItems = outboxMutex.withLock {
            val items = taskOutboxDao.getOutboxItems()
            inFlightAddIds.clear()
            items.filter { it.type == "add" }.mapTo(inFlightAddIds) { it.id }
            items
        }
        try {
            logger.v(TAG, "Outbox items for upload: ${outboxItems.joinToString { it.id }}")
            if (outboxItems.isEmpty()) {
                return@withLock TaskUploadResult.NothingToUpload
            }

            val batchRequests = outboxItems.map { item ->
                val clientRequestId = item.id
                val repeatUnit = if (item.repeatUnit == RepeatUnit.NONE) null else item.repeatUnit
                val repeatValue = if (item.repeatUnit == RepeatUnit.NONE) null else item.repeatValue?.toInt()

                if (item.type == "add") {
                    TaskBatchDto.Add(
                        name = item.name ?: "",
                        description = item.description ?: "",
                        dueDateTime = item.dueDateTime ?: Clock.System.now().toLocalDateTime(TimeZone.UTC),
                        houseId = item.houseId ?: "",
                        memberId = item.memberId ?: "",
                        clientRequestId = clientRequestId,
                        repeatValue = repeatValue,
                        repeatUnit = repeatUnit,
                        repeatEndDateTime = item.repeatEndDateTime,
                        rotateMember = item.rotateMember,
                        status = item.status ?: ActiveStatus.ACTIVE,
                    )
                } else {
                    TaskBatchDto.Edit(
                        taskId = item.taskId ?: "",
                        clientRequestId = clientRequestId,
                        name = item.name,
                        description = item.description,
                        dueDateTime = item.dueDateTime,
                        repeatValue = repeatValue,
                        repeatUnit = repeatUnit,
                        repeatEndDateTime = item.repeatEndDateTime,
                        rotateMember = item.rotateMember,
                        status = item.status,
                    )
                }
            }

            when (val result = api.batchTasks(batchRequests)) {
                is Result.Failure -> {
                    logger.v(TAG, "Upload tasks failed: ${result.error}")
                    TaskUploadResult.Failure(retryable = true)
                }

                is Result.Success -> {
                    val batchResponse = result.data
                    val succeededClientRequestIds = batchResponse.successfulRequestIds
                    logger.v(TAG, "Succeeded clientRequestIds: ${succeededClientRequestIds.joinToString()}")
                    logger.v(TAG, "Delete task assignment task IDs: ${batchResponse.deleteTaskAssignmentsTaskIds.joinToString()}")
                    logger.v(TAG, "Returned tasks: ${batchResponse.tasks.joinToString { it.id }}")

                    val failedRequests = batchResponse.failedRequests
                    val nonRetryableFailures = failedRequests.filter { !it.retryable }
                    if (nonRetryableFailures.isNotEmpty()) {
                        logger.v(
                            TAG,
                            "Non-retryable failed requests: ${nonRetryableFailures.joinToString { "${it.clientRequestId}: ${it.reason}" }}"
                        )
                    }

                    val retryableFailures = failedRequests.filter { it.retryable }
                    if (retryableFailures.isNotEmpty()) {
                        logger.v(
                            TAG,
                            "Retryable failed requests: ${retryableFailures.joinToString { "${it.clientRequestId}: ${it.reason}" }}"
                        )
                    }

                    outboxMutex.withLock {
                        taskOutboxDao.delete(succeededClientRequestIds)
                        if (nonRetryableFailures.isNotEmpty()) {
                            taskOutboxDao.delete(nonRetryableFailures.map { it.clientRequestId })
                        }
                    }

                    if (batchResponse.deleteTaskAssignmentsTaskIds.isNotEmpty()) {
                        val deletedIds = taskAssignmentDao.getTodoForTasks(batchResponse.deleteTaskAssignmentsTaskIds)
                        alarmHandler.cancel(deletedIds)
                        taskAssignmentDao.deleteForTasks(batchResponse.deleteTaskAssignmentsTaskIds)
                        contentDownloadRequestHandler.requestDelayedDownload()
                    }

                    if (batchResponse.tasks.isNotEmpty()) {
                        val taskEntities = batchResponse.tasks.map { it.toTaskEntity() }
                        taskDao.insert(taskEntities)
                    }

                    if (retryableFailures.isNotEmpty()) {
                        TaskUploadResult.Failure(retryable = true)
                    } else {
                        TaskUploadResult.Success(succeededClientRequestIds)
                    }
                }
            }
        } finally {
            outboxMutex.withLock {
                inFlightAddIds.clear()
            }
        }
    }

    override suspend fun uploadLocal(): List<String> {
        return when (val result = uploadLocalWithResult()) {
            is TaskUploadResult.Success -> result.ids
            else -> emptyList()
        }
    }

    override suspend fun fetchTasks(): Result<Unit> {
        return when (val result = api.getTasks()) {
            is Result.Failure -> Result.Failure(result.error)
            is Result.Success -> {
                val serverTaskEntities = result.data.map { it.toTaskEntity() }
                taskDao.clearAndInsert(serverTaskEntities)
                logger.v(TAG, "Fetched tasks: ${result.data.joinToString { it.id }}")
                Result.Success(Unit)
            }
        }
    }

    override fun getTasksFlow(): Flow<List<TaskDetails>> {
        return combine(taskDao.getAllFlow(), taskOutboxDao.getOutboxFlow()) { taskEntities, outboxEntities ->
            val members = memberDao.get().associateBy { it.id }
            val houses = houseDao.get().associateBy { it.id }

            val tasksMap = taskEntities.associateBy { it.id }.toMutableMap()

            // Apply pending edits from outbox
            outboxEntities.filter { it.type == "edit" }.forEach { editOutbox ->
                val taskId = editOutbox.taskId ?: return@forEach
                val existing = tasksMap[taskId] ?: return@forEach
                tasksMap[taskId] = TaskEntity(
                    id = existing.id,
                    name = editOutbox.name ?: existing.name,
                    description = editOutbox.description ?: existing.description,
                    dueDateTime = editOutbox.dueDateTime ?: existing.dueDateTime,
                    repeatValue = editOutbox.repeatValue ?: existing.repeatValue,
                    repeatUnit = editOutbox.repeatUnit ?: existing.repeatUnit,
                    repeatEndDateTime = editOutbox.repeatEndDateTime ?: existing.repeatEndDateTime,
                    houseId = existing.houseId,
                    memberId = existing.memberId,
                    rotateMember = editOutbox.rotateMember ?: existing.rotateMember,
                    createdDate = existing.createdDate,
                    status = editOutbox.status ?: existing.status
                )
            }

            val syncedTaskDetails = tasksMap.values.map { entity ->
                val task = Task(entity)
                val memberName = members[task.memberId]?.name ?: ""
                val houseName = houses[task.houseId]?.name ?: ""
                val isSharedList = memberHouseAssociationDao.getForHouse(task.houseId).size > 1
                val isPendingEdit = outboxEntities.any { it.type == "edit" && it.taskId == entity.id }
                TaskDetails(
                    task = task,
                    memberName = memberName,
                    houseName = houseName,
                    isSharedList = isSharedList,
                    isSyncPending = isPendingEdit
                )
            }

            // Add pending additions from outbox
            val pendingAddDetails = outboxEntities.filter { it.type == "add" }.map { addOutbox ->
                val task = Task(
                    id = addOutbox.id,
                    name = addOutbox.name ?: "",
                    description = addOutbox.description ?: "",
                    dueDateTime = addOutbox.dueDateTime ?: Clock.System.now().toLocalDateTime(TimeZone.UTC),
                    repeatValue = addOutbox.repeatValue?.toInt() ?: 0,
                    repeatUnit = addOutbox.repeatUnit ?: RepeatUnit.NONE,
                    repeatEndDateTime = addOutbox.repeatEndDateTime,
                    houseId = addOutbox.houseId ?: "",
                    memberId = addOutbox.memberId ?: "",
                    rotateMember = addOutbox.rotateMember ?: false,
                    createdDate = addOutbox.createdDate,
                    status = addOutbox.status ?: ActiveStatus.ACTIVE
                )
                val memberName = members[task.memberId]?.name ?: ""
                val houseName = houses[task.houseId]?.name ?: ""
                val isSharedList = memberHouseAssociationDao.getForHouse(task.houseId).size > 1
                TaskDetails(
                    task = task,
                    memberName = memberName,
                    houseName = houseName,
                    isSharedList = isSharedList,
                    isSyncPending = true
                )
            }

            syncedTaskDetails + pendingAddDetails
        }
    }

    override fun getUnsyncedTasksFlow(): Flow<List<TaskDetails>> {
        return taskOutboxDao.getOutboxFlow().map { outboxEntities ->
            val members = memberDao.get().associateBy { it.id }
            val houses = houseDao.get().associateBy { it.id }

            outboxEntities.map { outboxItem ->
                val taskId = outboxItem.taskId ?: outboxItem.id
                val task = Task(
                    id = taskId,
                    name = outboxItem.name ?: "",
                    description = outboxItem.description ?: "",
                    dueDateTime = outboxItem.dueDateTime ?: Clock.System.now().toLocalDateTime(TimeZone.UTC),
                    repeatValue = outboxItem.repeatValue?.toInt() ?: 0,
                    repeatUnit = outboxItem.repeatUnit ?: RepeatUnit.NONE,
                    repeatEndDateTime = outboxItem.repeatEndDateTime,
                    houseId = outboxItem.houseId ?: "",
                    memberId = outboxItem.memberId ?: "",
                    rotateMember = outboxItem.rotateMember ?: false,
                    createdDate = outboxItem.createdDate,
                    status = outboxItem.status ?: ActiveStatus.ACTIVE
                )
                val memberName = members[task.memberId]?.name ?: ""
                val houseName = houses[task.houseId]?.name ?: ""
                val isSharedList = memberHouseAssociationDao.getForHouse(task.houseId).size > 1
                TaskDetails(
                    task = task,
                    memberName = memberName,
                    houseName = houseName,
                    isSharedList = isSharedList,
                    isSyncPending = true
                )
            }
        }
    }

    override suspend fun getTask(id: String): Task? {
        val outboxItems = taskOutboxDao.getOutboxItems()
        val taskEntity = taskDao.get(id)
        val baseTask = if (taskEntity != null) {
            Task(taskEntity)
        } else {
            val addOutbox = outboxItems.firstOrNull { it.type == "add" && it.id == id } ?: return null
            Task(
                id = addOutbox.id,
                name = addOutbox.name ?: "",
                description = addOutbox.description ?: "",
                dueDateTime = addOutbox.dueDateTime ?: Clock.System.now().toLocalDateTime(TimeZone.UTC),
                repeatValue = addOutbox.repeatValue?.toInt() ?: 0,
                repeatUnit = addOutbox.repeatUnit ?: RepeatUnit.NONE,
                repeatEndDateTime = addOutbox.repeatEndDateTime,
                houseId = addOutbox.houseId ?: "",
                memberId = addOutbox.memberId ?: "",
                rotateMember = addOutbox.rotateMember ?: false,
                createdDate = addOutbox.createdDate,
                status = addOutbox.status ?: ActiveStatus.ACTIVE
            )
        }

        val pendingEdits = outboxItems.filter { it.type == "edit" && it.taskId == id }
        var currentTask = baseTask
        for (edit in pendingEdits) {
            currentTask = currentTask.copy(
                name = edit.name ?: currentTask.name,
                description = edit.description ?: currentTask.description,
                dueDateTime = edit.dueDateTime ?: currentTask.dueDateTime,
                repeatValue = edit.repeatValue?.toInt() ?: currentTask.repeatValue,
                repeatUnit = edit.repeatUnit ?: currentTask.repeatUnit,
                repeatEndDateTime = edit.repeatEndDateTime ?: currentTask.repeatEndDateTime,
                rotateMember = edit.rotateMember ?: currentTask.rotateMember,
                status = edit.status ?: currentTask.status
            )
        }
        return currentTask
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun editTask(
        taskId: String,
        name: String?,
        description: String?,
        dueDateTime: LocalDateTime?,
        repeatValue: Long?,
        repeatUnit: RepeatUnit?,
        repeatEndDateTime: LocalDateTime?,
        rotateMember: Boolean?,
        status: ActiveStatus?,
    ): Result<Unit> {
        val pendingAddResult = tryUpdatePendingAdd(
            taskId = taskId,
            name = name,
            description = description,
            dueDateTime = dueDateTime,
            repeatValue = repeatValue,
            repeatUnit = repeatUnit,
            repeatEndDateTime = repeatEndDateTime,
            rotateMember = rotateMember,
            status = status,
        )
        if (pendingAddResult == PendingAddEditOutcome.UPDATED) {
            taskUploadRequestHandler.requestDelayedUpload()
            return Result.Success(Unit)
        }
        if (pendingAddResult == PendingAddEditOutcome.IN_FLIGHT) {
            val afterUploadOutcome = uploadMutex.withLock {
                tryUpdatePendingAdd(
                    taskId = taskId,
                    name = name,
                    description = description,
                    dueDateTime = dueDateTime,
                    repeatValue = repeatValue,
                    repeatUnit = repeatUnit,
                    repeatEndDateTime = repeatEndDateTime,
                    rotateMember = rotateMember,
                    status = status,
                )
            }
            if (afterUploadOutcome == PendingAddEditOutcome.UPDATED) {
                taskUploadRequestHandler.requestDelayedUpload()
                return Result.Success(Unit)
            }
        }

        val existingTask = taskDao.get(taskId) ?: return Result.Failure(EditTaskError.TaskNotFound)

        val outboxItems = taskOutboxDao.getOutboxItems()
        val pendingEdits = outboxItems.filter { it.type == "edit" && it.taskId == taskId }
        var mergedName = existingTask.name
        var mergedDescription = existingTask.description
        var mergedDueDateTime = existingTask.dueDateTime
        var mergedRepeatValue = existingTask.repeatValue
        var mergedRepeatUnit = existingTask.repeatUnit
        var mergedRepeatEndDateTime = existingTask.repeatEndDateTime
        var mergedRotateMember = existingTask.rotateMember
        var mergedStatus = existingTask.status

        for (edit in pendingEdits) {
            mergedName = edit.name ?: mergedName
            mergedDescription = edit.description ?: mergedDescription
            mergedDueDateTime = edit.dueDateTime ?: mergedDueDateTime
            mergedRepeatValue = edit.repeatValue ?: mergedRepeatValue
            mergedRepeatUnit = edit.repeatUnit ?: mergedRepeatUnit
            mergedRepeatEndDateTime = edit.repeatEndDateTime ?: mergedRepeatEndDateTime
            mergedRotateMember = edit.rotateMember ?: mergedRotateMember
            mergedStatus = edit.status ?: mergedStatus
        }

        val outboxId = Uuid.random().toString()
        val outboxEntity = TaskOutboxEntity(
            id = outboxId,
            type = "edit",
            taskId = taskId,
            name = name ?: mergedName,
            description = description ?: mergedDescription,
            dueDateTime = dueDateTime ?: mergedDueDateTime,
            repeatValue = repeatValue ?: mergedRepeatValue,
            repeatUnit = repeatUnit ?: mergedRepeatUnit,
            repeatEndDateTime = repeatEndDateTime ?: mergedRepeatEndDateTime,
            houseId = existingTask.houseId,
            memberId = existingTask.memberId,
            rotateMember = rotateMember ?: mergedRotateMember,
            createdDate = Clock.System.now(),
            status = status ?: mergedStatus
        )

        logger.v(TAG, "Edit task requested: $outboxEntity")
        taskOutboxDao.insert(outboxEntity)
        taskUploadRequestHandler.requestDelayedUpload()
        return Result.Success(Unit)
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun addTask(
        name: String,
        description: String,
        dueDateTime: LocalDateTime,
        repeatValue: Long,
        repeatUnit: RepeatUnit,
        repeatEndDateTime: LocalDateTime?,
        houseId: String,
        memberId: String,
        rotateMember: Boolean,
    ): Result<Unit> {
        val outboxId = Uuid.random().toString()
        val outboxEntity = TaskOutboxEntity(
            id = outboxId,
            type = "add",
            taskId = null,
            name = name,
            description = description,
            dueDateTime = dueDateTime,
            repeatValue = repeatValue,
            repeatUnit = repeatUnit,
            repeatEndDateTime = repeatEndDateTime,
            houseId = houseId,
            memberId = memberId,
            rotateMember = rotateMember,
            createdDate = Clock.System.now(),
            status = ActiveStatus.ACTIVE
        )

        logger.v(TAG, "Add task requested: $outboxEntity")
        taskOutboxDao.insert(outboxEntity)
        taskUploadRequestHandler.requestDelayedUpload()
        return Result.Success(Unit)
    }

    private suspend fun tryUpdatePendingAdd(
        taskId: String,
        name: String?,
        description: String?,
        dueDateTime: LocalDateTime?,
        repeatValue: Long?,
        repeatUnit: RepeatUnit?,
        repeatEndDateTime: LocalDateTime?,
        rotateMember: Boolean?,
        status: ActiveStatus?,
    ): PendingAddEditOutcome = outboxMutex.withLock {
        val pendingAdd = taskOutboxDao.getOutboxItems()
            .firstOrNull { it.type == "add" && it.id == taskId }
            ?: return@withLock PendingAddEditOutcome.NOT_FOUND
        if (pendingAdd.id in inFlightAddIds) {
            return@withLock PendingAddEditOutcome.IN_FLIGHT
        }
        val updatedAdd = pendingAdd.copy(
            name = name ?: pendingAdd.name,
            description = description ?: pendingAdd.description,
            dueDateTime = dueDateTime ?: pendingAdd.dueDateTime,
            repeatValue = repeatValue ?: pendingAdd.repeatValue,
            repeatUnit = repeatUnit ?: pendingAdd.repeatUnit,
            repeatEndDateTime = repeatEndDateTime ?: pendingAdd.repeatEndDateTime,
            rotateMember = rotateMember ?: pendingAdd.rotateMember,
            status = status ?: pendingAdd.status,
        )
        logger.v(TAG, "Edit task requested for unsynced task, updating add outbox item: $updatedAdd")
        taskOutboxDao.insert(updatedAdd)
        PendingAddEditOutcome.UPDATED
    }

    private enum class PendingAddEditOutcome {
        NOT_FOUND,
        IN_FLIGHT,
        UPDATED,
    }

    companion object {
        private const val TAG = "TasksRepository"
    }
}

interface TasksRepository {

    suspend fun fetchTasks(): Result<Unit>

    suspend fun uploadLocal(): List<String>

    suspend fun uploadLocalWithResult(): TaskUploadResult

    fun getTasksFlow(): Flow<List<TaskDetails>>

    fun getUnsyncedTasksFlow(): Flow<List<TaskDetails>>

    suspend fun getTask(id: String): Task?

    suspend fun addTask(
        name: String,
        description: String,
        dueDateTime: LocalDateTime,
        repeatValue: Long,
        repeatUnit: RepeatUnit,
        repeatEndDateTime: LocalDateTime?,
        houseId: String,
        memberId: String,
        rotateMember: Boolean,
    ): Result<Unit>

    suspend fun editTask(
        taskId: String,
        name: String?,
        description: String?,
        dueDateTime: LocalDateTime?,
        repeatValue: Long?,
        repeatUnit: RepeatUnit?,
        repeatEndDateTime: LocalDateTime?,
        rotateMember: Boolean?,
        status: ActiveStatus?
    ): Result<Unit>
}
