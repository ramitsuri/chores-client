package com.ramitsuri.choresclient.android.work

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ramitsuri.choresclient.android.R
import com.ramitsuri.choresclient.android.utils.NotificationId
import com.ramitsuri.choresclient.utils.ContentDownloadRequestHandler
import com.ramitsuri.choresclient.utils.ContentDownloader
import com.ramitsuri.choresclient.utils.LogHelper
import com.ramitsuri.choresclient.utils.SyncStatus
import com.ramitsuri.choresclient.utils.SyncWorkState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ContentDownloadWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {
    private val contentDownloader: ContentDownloader by inject()

    override suspend fun doWork(): Result {
        logger.v(TAG, "Doing work")
        if (!isRunning.compareAndSet(false, true)) {
            logger.v(TAG, "Already running, will retry")
            return Result.retry()
        }
        try {
            val forceDownload = inputData.getBoolean(FORCE_DOWNLOAD_ARG, false)
            val forceRemindPastDue = inputData.getBoolean(FORCE_REMIND_PAST_DUE_ARG, false)
            val forceRemindFuture = inputData.getBoolean(FORCE_REMIND_FUTURE_ARG, false)
            setProgress(workDataOf(RUNNING_STATUS to true))
            val success = contentDownloader.download(
                now = Clock.System.now(),
                forceDownload = forceDownload,
                forceRemindPastDue = forceRemindPastDue,
                forceRemindFuture = forceRemindFuture,
            )
            logger.v(TAG, "Run complete")
            return if (success) {
                Result.success()
            } else if (runAttemptCount >= MAX_RETRY_ATTEMPTS) {
                logger.v(TAG, "Max retry attempts ($MAX_RETRY_ATTEMPTS) reached, failing")
                Result.failure()
            } else {
                Result.retry()
            }
        } finally {
            isRunning.set(false)
            withContext(NonCancellable) {
                setProgress(workDataOf(RUNNING_STATUS to false))
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(
            applicationContext, applicationContext.getString(
                R.string.notification_worker_id
            )
        ).apply {
            setSmallIcon(R.drawable.ic_notification)
            setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            setContentTitle(applicationContext.getString(R.string.notification_worker_title))
        }.build()
        return ForegroundInfo(NOTIFICATION_ID, notification)
    }

    companion object : ContentDownloadRequestHandler, KoinComponent {
        private const val WORK_NAME_PERIODIC = "AssignmentsDownloader"
        private const val REPEAT_HOURS: Long = 4
        private const val WORK_NAME_ONE_TIME = "AssignmentsDownloader_OneTime"
        private const val TAG = "AssignmentsDownloader"
        private const val NOTIFICATION_ID = NotificationId.CONTENT_DOWNLOAD_FOREGROUND_WORKER
        private const val RUNNING_STATUS = "running_status"
        private const val FORCE_DOWNLOAD_ARG = "force_download"
        private const val FORCE_REMIND_PAST_DUE_ARG = "force_remind_past_due"
        private const val FORCE_REMIND_FUTURE_ARG = "force_remind_future"
        private const val MAX_RETRY_ATTEMPTS = 5

        private val isRunning = AtomicBoolean(false)

        private val logger: LogHelper by inject()

        fun enqueuePeriodic(context: Context) {
            val builder = PeriodicWorkRequest
                .Builder(ContentDownloadWorker::class.java, REPEAT_HOURS, TimeUnit.HOURS)
                .addTag(WORK_NAME_PERIODIC)
                .setConstraints(getConstraints())

            WorkManager
                .getInstance(context)
                .enqueueUniquePeriodicWork(
                    WORK_NAME_PERIODIC,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    builder.build()
                )
        }

        override fun requestImmediateDownload(
            forceDownload: Boolean,
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ): Flow<SyncWorkState> {
            logger.v(TAG, "Immediate download scheduled")
            return enqueue(
                get<Context>(),
                forceDownload = forceDownload,
                forceRemindPastDue = forceRemindPastDue,
                forceRemindFuture = forceRemindFuture,
                expedite = true
            )
        }

        override fun requestDelayedDownload(
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ) {
            logger.v(TAG, "Delayed download scheduled")
            enqueue(
                get<Context>(),
                forceDownload = false,
                forceRemindPastDue = forceRemindPastDue,
                forceRemindFuture = forceRemindFuture,
                expedite = false
            )
        }

        override fun getSyncStatusFlow(): Flow<SyncStatus> {
            val context = get<Context>()
            return WorkManager.getInstance(context)
                .getWorkInfosByTagFlow(WORK_NAME_ONE_TIME)
                .map { workInfos ->
                    val isRunning = workInfos.any {
                        it.state == WorkInfo.State.RUNNING ||
                            it.progress.getBoolean(RUNNING_STATUS, false)
                    }
                    val isScheduled = workInfos.any {
                        it.state == WorkInfo.State.ENQUEUED
                    }
                    SyncStatus(
                        isUploading = isRunning,
                        isScheduled = isScheduled,
                    )
                }
        }

        private fun enqueue(
            context: Context,
            forceDownload: Boolean,
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean,
            expedite: Boolean = false,
        ): Flow<SyncWorkState> {
            val inputData = workDataOf(
                FORCE_DOWNLOAD_ARG to forceDownload,
                FORCE_REMIND_PAST_DUE_ARG to forceRemindPastDue,
                FORCE_REMIND_FUTURE_ARG to forceRemindFuture,
            )
            val builder = OneTimeWorkRequest
                .Builder(ContentDownloadWorker::class.java)
                .addTag(WORK_NAME_ONE_TIME)
                .setConstraints(getConstraints())
                .setInputData(inputData)
                .apply {
                    if (expedite) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    } else {
                        setInitialDelay(Duration.ofMinutes(1))
                    }
                }

            val workRequest = builder.build()

            val policy = if (forceDownload || forceRemindPastDue) {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else {
                ExistingWorkPolicy.KEEP
            }

            WorkManager
                .getInstance(context)
                .enqueueUniqueWork(
                    WORK_NAME_ONE_TIME,
                    policy,
                    workRequest
                )

            val workInfoFlow = if (policy == ExistingWorkPolicy.KEEP) {
                WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK_NAME_ONE_TIME)
                    .map { workInfos ->
                        workInfos.firstOrNull { !it.state.isFinished } ?: workInfos.firstOrNull()
                    }
            } else {
                WorkManager.getInstance(context).getWorkInfoByIdFlow(workRequest.id)
            }

            return workInfoFlow
                .map { workInfo ->
                    when (workInfo?.state) {
                        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> SyncWorkState.ENQUEUED
                        WorkInfo.State.RUNNING -> SyncWorkState.RUNNING
                        WorkInfo.State.SUCCEEDED -> SyncWorkState.SUCCEEDED
                        WorkInfo.State.FAILED -> SyncWorkState.FAILED
                        WorkInfo.State.CANCELLED -> SyncWorkState.CANCELLED
                        null -> SyncWorkState.UNKNOWN
                    }
                }
        }

        private fun getConstraints(): Constraints {
            return Constraints.Builder()
                .setRequiresCharging(false)
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
        }
    }
}
