package com.zerogram.core.data.transfer

import java.io.File

enum class TransferPhase {
    QUEUED,
    WAITING_FOR_AUTH,
    WAITING_FOR_NETWORK,
    CONNECTING,
    DOWNLOADING,
    DECRYPTING,
    ENCRYPTING,
    UPLOADING,
    RETRYING,
    RATE_LIMITED
}

data class TransferRuntimeInfo(
    val jobId: String,
    val phase: TransferPhase,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long? = null,
    val detailText: String? = null
)

data class TransferNotificationState(
    val isActive: Boolean = false,
    val title: String = "Zerogram Transfers",
    val content: String = "Idle",
    val progressPercent: Int = 0,
    val isIndeterminate: Boolean = true
)

sealed class EnqueueDownloadOutcome {
    data class OpenExistingFile(val file: File, val mimeType: String) : EnqueueDownloadOutcome()
    data class Enqueued(val displayName: String, val message: String) : EnqueueDownloadOutcome()
    data class AlreadyInProgress(val displayName: String) : EnqueueDownloadOutcome()
    data class Error(val message: String) : EnqueueDownloadOutcome()
}

data class RemoveTransfersResult(
    val removedCount: Int,
    val filesDeletedCount: Int
)
