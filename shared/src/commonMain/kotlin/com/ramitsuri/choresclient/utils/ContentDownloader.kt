package com.ramitsuri.choresclient.utils

import com.ramitsuri.choresclient.data.settings.PrefManager
import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.repositories.SyncRepository
import com.ramitsuri.choresclient.repositories.TaskAssignmentsRepository
import com.ramitsuri.choresclient.repositories.TaskUploadResult
import com.ramitsuri.choresclient.repositories.TasksRepository
import kotlinx.coroutines.CancellationException
import kotlin.time.Instant
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class ContentDownloader(
    private val taskAssignmentsRepository: TaskAssignmentsRepository,
    private val tasksRepository: TasksRepository,
    private val syncRepository: SyncRepository,
    private val prefManager: PrefManager,
    private val isDebug: Boolean
) : KoinComponent {

    private val logger: LogHelper by inject()
    suspend fun download(
        now: Instant,
        forceDownload: Boolean = false,
        forceRemindPastDue: Boolean = false,
        forceRemindFuture: Boolean = false,
    ): Boolean {
        try {
            var allSucceeded = true

            val uploadResult = tasksRepository.uploadLocalWithResult()
            if (uploadResult is TaskUploadResult.Failure) {
                allSucceeded = false
            }

            val shouldDownloadSyncStuff = isDebug
                .or(forceDownload)
                .or(lastSyncThresholdReached(now))
            if (shouldDownloadSyncStuff) {
                val syncResult = syncRepository.refresh()
                val tasksResult = tasksRepository.fetchTasks()
                if (syncResult is Result.Success && tasksResult is Result.Success) {
                    prefManager.setLastSyncTime()
                } else {
                    allSucceeded = false
                }
            }

            val shouldFetchCompleted = isDebug
                .or(forceDownload)
                .or(lastCompletedFetchThresholdReached(now))
            if (shouldFetchCompleted) {
                taskAssignmentsRepository.deleteOldCompleted(now)
                val completedResult = taskAssignmentsRepository.fetchAndSaveCompleted()
                if (completedResult is Result.Success) {
                    prefManager.setLastCompletedFetchTime()
                } else {
                    allSucceeded = false
                }
            }

            taskAssignmentsRepository.refresh(
                forceRemindPastDue = forceRemindPastDue,
                forceRemindFuture = forceRemindFuture,
            )

            return allSucceeded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v(TAG, e.message ?: e.toString())
            return false
        }
    }

    private fun lastSyncThresholdReached(now: Instant): Boolean {
        return now.minus(prefManager.getLastSyncTime()) > syncMinDuration
    }

    private fun lastCompletedFetchThresholdReached(now: Instant): Boolean {
        return now.minus(prefManager.getLastCompletedFetchTime()) > completedFetchMinDuration
    }

    companion object {
        private const val TAG = "ContentDownloader"
        private val syncMinDuration: Duration = 7.days
        private val completedFetchMinDuration: Duration = 24.hours
    }
}
