package com.ramitsuri.choresclient.utils

import kotlinx.coroutines.flow.Flow

enum class SyncWorkState {
    ENQUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    UNKNOWN;

    val isTerminal: Boolean
        get() = this == SUCCEEDED || this == FAILED || this == CANCELLED
}

data class SyncStatus(
    val isUploading: Boolean = false,
    val isScheduled: Boolean = false,
)

interface ContentDownloadRequestHandler {
    fun requestImmediateDownload(
        forceDownload: Boolean = false,
        forceRemindPastDue: Boolean = false,
        forceRemindFuture: Boolean = false
    ): Flow<SyncWorkState>

    fun requestDelayedDownload(
        forceRemindPastDue: Boolean = false,
        forceRemindFuture: Boolean = false
    )

    fun getSyncStatusFlow(): Flow<SyncStatus>
}
