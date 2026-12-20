package com.ramitsuri.choresclient.data.db.dao

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.ramitsuri.choresclient.db.ChoresDatabaseQueries
import com.ramitsuri.choresclient.db.TaskAssignmentEntity
import com.ramitsuri.choresclient.model.entities.TaskAssignmentUpdate
import com.ramitsuri.choresclient.utils.DispatcherProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlin.time.Instant

class TaskAssignmentDao(
    private val dbQueries: ChoresDatabaseQueries,
    private val dispatcherProvider: DispatcherProvider
) {
    fun getAllFlow(): Flow<List<TaskAssignmentEntity>> {
        return dbQueries
            .selectAssignments()
            .asFlow()
            .mapToList(dispatcherProvider.io)
    }

    fun getTodoFlow(): Flow<List<TaskAssignmentEntity>> {
        return dbQueries
            .selectTodoAssignments()
            .asFlow()
            .mapToList(dispatcherProvider.io)
    }

    fun getCompletedFlow(): Flow<List<TaskAssignmentEntity>> {
        return dbQueries
            .selectCompletedAssignments()
            .asFlow()
            .mapToList(dispatcherProvider.io)
    }

    suspend fun getAll(): List<TaskAssignmentEntity> {
        return withContext(dispatcherProvider.io) {
            dbQueries
                .selectAssignments()
                .executeAsList()
        }
    }

    suspend fun get(id: String): TaskAssignmentEntity? {
        return withContext(dispatcherProvider.io) {
            return@withContext dbQueries.selectAssignment(id).executeAsOneOrNull()
        }
    }

    suspend fun getForUpload(): List<TaskAssignmentEntity> {
        return withContext(dispatcherProvider.io) {
            return@withContext dbQueries.selectAssignmentsForUpload().executeAsList()
        }
    }

    suspend fun update(taskAssignmentUpdate: TaskAssignmentUpdate) {
        withContext(dispatcherProvider.io) {
            dbQueries.updateAssignment(
                progressStatus = taskAssignmentUpdate.progressStatus,
                progressStatusDate = taskAssignmentUpdate.progressStatusDate,
                shouldUpload = taskAssignmentUpdate.shouldUpload,
                shouldTransfer = taskAssignmentUpdate.shouldTransfer,
                id = taskAssignmentUpdate.id
            )
        }
    }

    suspend fun markTransfer(id: String) {
        withContext(dispatcherProvider.io) {
            dbQueries.markTransfer(id)
        }
    }

    suspend fun clearTodoAndInsert(taskAssignmentEntities: List<TaskAssignmentEntity>) {
        withContext(dispatcherProvider.io) {
            dbQueries.transaction {
                val pendingUploadIds = dbQueries.selectIdsForUpload().executeAsList().toSet()
                dbQueries.deleteTodo()
                taskAssignmentEntities.forEach { entity ->
                    if (!pendingUploadIds.contains(entity.id)) {
                        insert(entity)
                    }
                }
            }
        }
    }

    suspend fun insert(taskAssignmentEntities: List<TaskAssignmentEntity>) {
        withContext(dispatcherProvider.io) {
            dbQueries.transaction {
                val pendingUploadIds = dbQueries.selectIdsForUpload().executeAsList().toSet()
                taskAssignmentEntities.forEach { entity ->
                    if (!pendingUploadIds.contains(entity.id)) {
                        insert(entity)
                    }
                }
            }
        }
    }

    suspend fun markUploaded(ids: List<String>) {
        withContext(dispatcherProvider.io) {
            dbQueries.transaction {
                ids.forEach {
                    dbQueries.markUploaded(it)
                }
            }
        }
    }

    suspend fun deleteOldCompleted(before: Instant) {
        withContext(dispatcherProvider.io) {
            dbQueries.deleteOldCompleted(before)
        }
    }

    suspend fun delete(ids: List<String>) {
        withContext(dispatcherProvider.io) {
            dbQueries.transaction {
                ids.forEach {
                    delete(it)
                }
            }
        }
    }

    suspend fun getTodoForTasks(taskIds: List<String>): List<String> {
        if (taskIds.isEmpty()) return emptyList()
        return withContext(dispatcherProvider.io) {
            dbQueries.selectTodoAssignmentIdsForTasks(taskIds).executeAsList()
        }
    }

    suspend fun deleteForTasks(taskIds: List<String>) {
        if (taskIds.isEmpty()) return
        withContext(dispatcherProvider.io) {
            dbQueries.deleteAssignmentsForTasks(taskIds)
        }
    }

    private fun delete(id: String) {
        dbQueries.deleteAssignment(id)
    }

    private fun insert(taskAssignmentEntity: TaskAssignmentEntity) {
        dbQueries.insertAssignment(
            taskAssignmentEntity.id,
            taskAssignmentEntity.progressStatus,
            taskAssignmentEntity.progressStatusDate,
            taskAssignmentEntity.taskId,
            taskAssignmentEntity.memberId,
            taskAssignmentEntity.dueDateTime,
            taskAssignmentEntity.createDate,
            taskAssignmentEntity.createType,
            taskAssignmentEntity.shouldUpload,
            taskAssignmentEntity.shouldTransfer
        )
    }
}
