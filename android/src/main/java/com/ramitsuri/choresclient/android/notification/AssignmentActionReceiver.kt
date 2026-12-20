package com.ramitsuri.choresclient.android.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ramitsuri.choresclient.android.utils.NotificationAction
import com.ramitsuri.choresclient.android.utils.NotificationActionExtra
import com.ramitsuri.choresclient.model.enums.SnoozeType
import com.ramitsuri.choresclient.repositories.TaskAssignmentsRepository
import com.ramitsuri.choresclient.utils.LogHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Clock
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

open class AssignmentActionReceiver : BroadcastReceiver(), KoinComponent {
    private val coroutineScope: CoroutineScope by inject()
    private val repository: TaskAssignmentsRepository by inject()
    private val logger: LogHelper by inject()

    override fun onReceive(context: Context?, intent: Intent?) {
        val action = getAction(intent) ?: return
        val assignmentId = getAssignmentId(intent)
        if (assignmentId.isNullOrBlank()) {
            return
        }
        when (action) {
            NotificationAction.SNOOZE.action, "SNOOZE_HOUR", "SNOOZE_DAY" -> {
                val pendingResult = callGoAsync()
                coroutineScope.launch {
                    try {
                        repository.onSnoozeRequested(
                            assignmentId,
                            snoozeType = SnoozeType.NextBatch
                        )
                    } catch (e: Exception) {
                        logger.v(TAG, e.message ?: e.toString())
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            NotificationAction.COMPLETE.action -> {
                logger.v(TAG, "Marked $assignmentId as done")
                val pendingResult = callGoAsync()
                coroutineScope.launch {
                    try {
                        repository.markTaskAssignmentDone(assignmentId, Clock.System.now())
                    } catch (e: Exception) {
                        logger.v(TAG, e.message ?: e.toString())
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            NotificationAction.WONT_DO.action -> {
                logger.v(TAG, "Marked $assignmentId as won't do")
                val pendingResult = callGoAsync()
                coroutineScope.launch {
                    try {
                        repository.markTaskAssignmentWontDo(assignmentId, Clock.System.now())
                    } catch (e: Exception) {
                        logger.v(TAG, e.message ?: e.toString())
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            else -> {
                // Do nothing
            }
        }
    }

    internal open fun getAction(intent: Intent?): String? = intent?.action

    internal open fun getAssignmentId(intent: Intent?): String? =
        intent?.getStringExtra(NotificationActionExtra.KEY_ASSIGNMENT_ID)

    internal open fun callGoAsync(): PendingResultWrapper {
        val pendingResult = goAsync()
        return object : PendingResultWrapper {
            override fun finish() {
                pendingResult?.finish()
            }
        }
    }

    interface PendingResultWrapper {
        fun finish()
    }

    companion object {
        private const val TAG = "AssignmentActionReceiver"
    }
}
