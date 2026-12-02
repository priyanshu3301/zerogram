package com.zerogram.core.data.transfer

import com.zerogram.core.logging.SecureLogger
import com.zerogram.crypto.CryptoManager
import com.zerogram.data.local.dao.FileDao
import com.zerogram.data.local.dao.TransferJobDao
import com.zerogram.data.local.dao.VaultConfigDao
import com.zerogram.data.local.entity.FileEntity
import com.zerogram.data.local.entity.TransferJobEntity
import com.zerogram.domain.model.AppError
import com.zerogram.domain.model.AppResult
import com.zerogram.domain.repository.CredentialsManager
import com.zerogram.domain.repository.DownloadEvent
import com.zerogram.domain.repository.ITelegramRepository
import com.zerogram.domain.repository.IVaultManager
import com.zerogram.domain.repository.TelegramAuthState
import com.zerogram.domain.repository.TelegramConnectionState
import com.zerogram.domain.repository.UploadEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.pow

@Singleton
class TransferEngine internal constructor(
    private val transferJobDao: TransferJobDao,
    private val fileDao: FileDao,
    private val vaultConfigDao: VaultConfigDao,
    private val telegramRepository: ITelegramRepository,
    private val cryptoManager: CryptoManager,
    private val vaultManager: IVaultManager,
    private val apiCredentialsProvider: () -> Pair<Int, String>?,
    private val connectivityObserver: ConnectivityObserver,
    private val downloadStorage: DownloadStorage,
    private val serviceLauncher: TransferServiceLauncher,
    private val ioDispatcher: CoroutineDispatcher,
    autoStartObservers: Boolean
) {

    @Inject
    constructor(
        transferJobDao: TransferJobDao,
        fileDao: FileDao,
        vaultConfigDao: VaultConfigDao,
        telegramRepository: ITelegramRepository,
        cryptoManager: CryptoManager,
        vaultManager: IVaultManager,
        credentialsManager: CredentialsManager,
        connectivityObserver: ConnectivityObserver,
        downloadStorage: DownloadStorage,
        serviceLauncher: TransferServiceLauncher
    ) : this(
        transferJobDao = transferJobDao,
        fileDao = fileDao,
        vaultConfigDao = vaultConfigDao,
        telegramRepository = telegramRepository,
        cryptoManager = cryptoManager,
        vaultManager = vaultManager,
        apiCredentialsProvider = {
            val id = credentialsManager.getApiId()
            val hash = credentialsManager.getApiHash()
            if (id != null && hash != null) id to hash else null
        },
        connectivityObserver = connectivityObserver,
        downloadStorage = downloadStorage,
        serviceLauncher = serviceLauncher,
        ioDispatcher = Dispatchers.IO,
        autoStartObservers = true
    )

    companion object {
        const val MAX_CONCURRENT_DOWNLOADS = 2
        const val MAX_CONCURRENT_UPLOADS = 1
        private const val MAX_DOWNLOAD_RETRIES = 4
        private const val MAX_UPLOAD_RETRIES = 3
        private const val MAX_RATE_LIMIT_RETRIES = 5
        private const val TWO_GB_BYTES = 2L * 1024 * 1024 * 1024
        private const val AUTH_WAIT_TIMEOUT_MS = 45_000L
        private const val CONNECTION_WAIT_TIMEOUT_MS = 20_000L
        private const val ATTEMPT_HARD_TIMEOUT_MS = 12L * 60 * 60 * 1000L
        private const val MIN_SPACE_BUFFER_BYTES = 1024L * 1024L
    }

    private val engineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val schedulerMutex = Mutex()
    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()
    private val activeUploadJobs = ConcurrentHashMap<String, Job>()
    private val activeJobDisplayNames = ConcurrentHashMap<String, String>()
    private val activeProgressPercent = ConcurrentHashMap<String, Int>()

    private val _runtimeInfo = MutableStateFlow<Map<String, TransferRuntimeInfo>>(emptyMap())
    val runtimeInfo: StateFlow<Map<String, TransferRuntimeInfo>> = _runtimeInfo.asStateFlow()

    private val _notificationState = MutableStateFlow(TransferNotificationState())
    val notificationState: StateFlow<TransferNotificationState> = _notificationState.asStateFlow()

    init {
        if (autoStartObservers) {
            startObservers()
        }
    }

    private fun startObservers() {
        engineScope.launch {
            transferJobDao.observePendingOrActiveJobsCount()
                .distinctUntilChanged()
                .collect { count ->
                    if (count > 0) {
                        scheduleNow()
                    } else {
                        schedulerMutex.withLock {
                            updateNotificationStateLocked(0)
                        }
                    }
                }
        }

        engineScope.launch {
            connectivityObserver.isNetworkAvailable
                .collect { available ->
                    if (available) {
                        scheduleNow()
                    }
                }
        }

        engineScope.launch {
            telegramRepository.observeConnectionState()
                .distinctUntilChanged()
                .collect { state ->
                    if (state == TelegramConnectionState.CONNECTED || state == TelegramConnectionState.UPDATING) {
                        scheduleNow()
                    }
                }
        }

        engineScope.launch {
            telegramRepository.observeAuthState()
                .distinctUntilChanged()
                .collect { auth ->
                    if (auth == TelegramAuthState.READY) {
                        scheduleNow()
                    }
                }
        }
    }

    fun kick(startForeground: Boolean = false) {
        if (startForeground) {
            serviceLauncher.ensureServiceRunning()
        }
        engineScope.launch {
            scheduleNow()
        }
    }

    suspend fun recoverAndResumePendingTransfers() {
        val pendingCount = withContext(ioDispatcher) {
            transferJobDao.getPendingOrActiveJobsCount()
        }
        if (pendingCount > 0) {
            kick(startForeground = true)
        }
    }

    suspend fun hasPendingOrActiveWork(): Boolean = withContext(ioDispatcher) {
        activeDownloadJobs.isNotEmpty() ||
            activeUploadJobs.isNotEmpty() ||
            (vaultManager.getActiveKey() != null && transferJobDao.getPendingOrActiveJobsCount() > 0)
    }

    suspend fun enqueueOrOpenFile(fileId: String): EnqueueDownloadOutcome = withContext(ioDispatcher) {
        val fileEntity = fileDao.getFileById(fileId)
            ?: return@withContext EnqueueDownloadOutcome.Error("File not found in vault")

        val targetFile = downloadStorage.resolveTargetFile(fileEntity.displayName)
        if (targetFile.exists() && targetFile.isFile && targetFile.length() > 0L) {
            return@withContext EnqueueDownloadOutcome.OpenExistingFile(targetFile, fileEntity.mimeType)
        }

        if (fileEntity.telegramFileId == null && fileEntity.telegramMessageId == null) {
            return@withContext EnqueueDownloadOutcome.Error("File hasn't finished uploading to Telegram yet")
        }

        val existingJob = transferJobDao.getJobByFileIdAndType(fileId, "download")
        val now = System.currentTimeMillis()

        if (existingJob == null) {
            val jobEntity = TransferJobEntity(
                id = UUID.randomUUID().toString(),
                fileId = fileId,
                type = "download",
                status = "queued",
                progressBytes = 0L,
                totalBytes = fileEntity.sizeBytes,
                retryCount = 0,
                lastError = null,
                createdAt = now,
                updatedAt = now
            )
            transferJobDao.insertJob(jobEntity)
            kick(startForeground = true)
            return@withContext EnqueueDownloadOutcome.Enqueued(
                displayName = fileEntity.displayName,
                message = "Download started for ${fileEntity.displayName}"
            )
        }

        if (existingJob.status == "downloading" && activeDownloadJobs.containsKey(existingJob.id)) {
            return@withContext EnqueueDownloadOutcome.AlreadyInProgress(fileEntity.displayName)
        }

        if (existingJob.status == "queued") {
            kick(startForeground = true)
            val msg = if (activeDownloadJobs.isNotEmpty()) {
                "Queued ${fileEntity.displayName} for download"
            } else {
                "Starting download for ${fileEntity.displayName}"
            }
            return@withContext EnqueueDownloadOutcome.Enqueued(fileEntity.displayName, msg)
        }

        // Covers paused, failed, canceled, stale "downloading" after crash, or "completed" when user deleted local file
        transferJobDao.resetJobForDownload(existingJob.id, fileEntity.sizeBytes, now)
        kick(startForeground = true)
        return@withContext EnqueueDownloadOutcome.Enqueued(
            displayName = fileEntity.displayName,
            message = "Download started for ${fileEntity.displayName}"
        )
    }

    suspend fun pauseJob(jobId: String) = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            transferJobDao.updateJobStatus(jobId, "paused")
            cancelActiveJobLocked(jobId, "Paused by user")
            updateNotificationStateLocked()
        }
    }

    suspend fun resumeJob(jobId: String) = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            transferJobDao.requeueJob(jobId)
        }
        kick(startForeground = true)
    }

    suspend fun cancelJob(jobId: String) = withContext(ioDispatcher) {
        val job = transferJobDao.getJobById(jobId)
        schedulerMutex.withLock {
            transferJobDao.updateJobStatus(jobId, "canceled")
            cancelActiveJobLocked(jobId, "Canceled by user")
            updateNotificationStateLocked()
        }
        if (job?.type == "download") {
            cleanupDownloadTempAndCache(job)
        }
    }

    suspend fun pauseAll(type: String) = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            transferJobDao.updateJobsStatusByTypeAndCurrentStatuses(
                type = type,
                targetStatus = "paused",
                currentStatuses = listOf("uploading", "downloading", "queued")
            )
            val targetMap = if (type == "download") activeDownloadJobs else activeUploadJobs
            targetMap.keys.toList().forEach { id ->
                cancelActiveJobLocked(id, "Paused all $type")
            }
            updateNotificationStateLocked()
        }
    }

    suspend fun resumeAll(type: String) = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            transferJobDao.requeueJobsByTypeAndStatuses(
                type = type,
                currentStatuses = listOf("paused", "failed", "canceled")
            )
        }
        kick(startForeground = true)
    }

    suspend fun pauseJobs(jobIds: Set<String>) = withContext(ioDispatcher) {
        if (jobIds.isEmpty()) return@withContext
        schedulerMutex.withLock {
            transferJobDao.updateJobStatuses(jobIds.toList(), "paused")
            jobIds.forEach { cancelActiveJobLocked(it, "Paused selection") }
            updateNotificationStateLocked()
        }
    }

    suspend fun resumeJobs(jobIds: Set<String>) = withContext(ioDispatcher) {
        if (jobIds.isEmpty()) return@withContext
        schedulerMutex.withLock {
            transferJobDao.requeueJobs(jobIds.toList())
        }
        kick(startForeground = true)
    }

    suspend fun cancelJobs(jobIds: Set<String>) = withContext(ioDispatcher) {
        if (jobIds.isEmpty()) return@withContext
        val jobs = jobIds.mapNotNull { transferJobDao.getJobById(it) }
        schedulerMutex.withLock {
            transferJobDao.updateJobStatuses(jobIds.toList(), "canceled")
            jobIds.forEach { cancelActiveJobLocked(it, "Canceled selection") }
            updateNotificationStateLocked()
        }
        jobs.filter { it.type == "download" }.forEach { cleanupDownloadTempAndCache(it) }
    }

    suspend fun removeJobs(
        jobIds: Set<String>,
        deleteFromVault: Boolean,
        deleteFromStorage: Boolean
    ): RemoveTransfersResult = withContext(ioDispatcher) {
        if (jobIds.isEmpty()) return@withContext RemoveTransfersResult(0, 0)

        var filesDeleted = 0
        var removedCount = 0

        for (jobId in jobIds) {
            val job = transferJobDao.getJobById(jobId)
            schedulerMutex.withLock {
                cancelActiveJobLocked(jobId, "Removed by user")
            }
            if (job != null) {
                val file = fileDao.getFileById(job.fileId)
                if (file != null) {
                    if (deleteFromVault && job.type == "upload") {
                        fileDao.moveFilesToTrash(listOf(file.id), System.currentTimeMillis())
                        filesDeleted++
                    }
                    if (deleteFromStorage && job.type == "download") {
                        val localFile = downloadStorage.resolveTargetFile(file.displayName)
                        if (localFile.exists() && localFile.delete()) {
                            filesDeleted++
                        }
                        val partFile = downloadStorage.resolveTempPartFile(file.displayName, job.id)
                        if (partFile.exists()) partFile.delete()
                    }
                    file.telegramFileId?.let { tFileId ->
                        telegramRepository.deleteLocalFile(tFileId)
                    }
                }
                transferJobDao.deleteJob(jobId)
                removedCount++
            }
        }

        if (filesDeleted > 0 && deleteFromVault) {
            vaultManager.syncDatabase()
        }

        schedulerMutex.withLock {
            updateNotificationStateLocked()
        }
        RemoveTransfersResult(removedCount = removedCount, filesDeletedCount = filesDeleted)
    }

    suspend fun scheduleNow() {
        schedulerMutex.withLock {
            scheduleJobsLocked()
        }
    }

    private suspend fun scheduleJobsLocked() {
        var vaultKey = vaultManager.getActiveKey()
        if (vaultKey == null) {
            vaultManager.restoreSavedVault()
            vaultKey = vaultManager.getActiveKey()
        }
        if (vaultKey == null) {
            // Vault is locked — keep queued jobs untouched until unlocked.
            _notificationState.value = TransferNotificationState(isActive = false)
            return
        }

        val config = vaultConfigDao.getVaultConfig()
        val storageChatId = config?.storageChatId

        cleanupOrphanedUploadCacheFiles()

        // Recover orphaned "downloading" / "uploading" jobs not backed by a live worker
        val dbActiveDownloads = transferJobDao.getActiveJobs("download")
        for (job in dbActiveDownloads) {
            if (!activeDownloadJobs.containsKey(job.id)) {
                transferJobDao.updateJobStatus(job.id, "queued")
            }
        }
        val dbActiveUploads = transferJobDao.getActiveJobs("upload")
        for (job in dbActiveUploads) {
            if (!activeUploadJobs.containsKey(job.id)) {
                transferJobDao.updateJobStatus(job.id, "queued")
            }
        }

        // Fill upload slots
        if (storageChatId != null && activeUploadJobs.size < MAX_CONCURRENT_UPLOADS) {
            val availableUploadSlots = MAX_CONCURRENT_UPLOADS - activeUploadJobs.size
            val nextUploads = transferJobDao.getNextPendingJobs("upload", availableUploadSlots)
            for (uploadJob in nextUploads) {
                if (activeUploadJobs.containsKey(uploadJob.id)) continue
                val fileName = fileDao.getFileById(uploadJob.fileId)?.displayName ?: "File"
                val worker = engineScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        executeUpload(uploadJob, vaultKey, storageChatId)
                    } finally {
                        withContext(NonCancellable) {
                            schedulerMutex.withLock {
                                activeUploadJobs.remove(uploadJob.id)
                                activeJobDisplayNames.remove(uploadJob.id)
                                activeProgressPercent.remove(uploadJob.id)
                                clearRuntimeInfo(uploadJob.id)
                                scheduleJobsLocked()
                            }
                        }
                    }
                }
                activeUploadJobs[uploadJob.id] = worker
                activeJobDisplayNames[uploadJob.id] = fileName
                worker.start()
            }
        }

        // Fill download slots
        if (activeDownloadJobs.size < MAX_CONCURRENT_DOWNLOADS) {
            val availableDownloadSlots = MAX_CONCURRENT_DOWNLOADS - activeDownloadJobs.size
            val nextDownloads = transferJobDao.getNextPendingJobs("download", availableDownloadSlots)
            for (downloadJob in nextDownloads) {
                if (activeDownloadJobs.containsKey(downloadJob.id)) continue
                val fileName = fileDao.getFileById(downloadJob.fileId)?.displayName ?: "File"
                val worker = engineScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        executeDownload(downloadJob, vaultKey, storageChatId)
                    } finally {
                        withContext(NonCancellable) {
                            schedulerMutex.withLock {
                                activeDownloadJobs.remove(downloadJob.id)
                                activeJobDisplayNames.remove(downloadJob.id)
                                activeProgressPercent.remove(downloadJob.id)
                                clearRuntimeInfo(downloadJob.id)
                                scheduleJobsLocked()
                            }
                        }
                    }
                }
                activeDownloadJobs[downloadJob.id] = worker
                activeJobDisplayNames[downloadJob.id] = fileName
                worker.start()
            }
        }

        updateNotificationStateLocked()
    }

    private fun cancelActiveJobLocked(jobId: String, reason: String) {
        activeDownloadJobs[jobId]?.cancel(CancellationException(reason))
        activeUploadJobs[jobId]?.cancel(CancellationException(reason))
        clearRuntimeInfo(jobId)
    }

    private suspend fun updateNotificationStateLocked(knownPendingCount: Int? = null) {
        val activeTotal = activeDownloadJobs.size + activeUploadJobs.size
        if (activeTotal == 0) {
            val pending = knownPendingCount ?: if (vaultManager.getActiveKey() != null) {
                transferJobDao.getPendingOrActiveJobsCount()
            } else 0
            if (pending == 0) {
                _notificationState.value = TransferNotificationState(isActive = false)
                return
            }
        }

        val downloadCount = activeDownloadJobs.size
        val uploadCount = activeUploadJobs.size
        val runtimeMap = _runtimeInfo.value

        val (content, progress, indeterminate) = when {
            downloadCount == 1 && uploadCount == 0 -> {
                val id = activeDownloadJobs.keys.firstOrNull()
                val name = id?.let { activeJobDisplayNames[it] } ?: "file"
                val info = id?.let { runtimeMap[it] }
                val pct = id?.let { activeProgressPercent[it] } ?: 0
                val text = when (info?.phase) {
                    TransferPhase.WAITING_FOR_NETWORK -> "Waiting for network ($name)"
                    TransferPhase.WAITING_FOR_AUTH -> "Signing in to Telegram..."
                    TransferPhase.CONNECTING -> "Connecting to Telegram..."
                    TransferPhase.DECRYPTING -> "Decrypting $name..."
                    TransferPhase.RATE_LIMITED -> info.detailText ?: "Rate limited..."
                    TransferPhase.RETRYING -> info.detailText ?: "Retrying $name..."
                    else -> "Downloading $name..."
                }
                val isIndet = info?.phase != TransferPhase.DOWNLOADING || pct <= 0
                Triple(text, pct, isIndet)
            }
            uploadCount == 1 && downloadCount == 0 -> {
                val id = activeUploadJobs.keys.firstOrNull()
                val name = id?.let { activeJobDisplayNames[it] } ?: "file"
                val info = id?.let { runtimeMap[it] }
                val pct = id?.let { activeProgressPercent[it] } ?: 0
                val text = when (info?.phase) {
                    TransferPhase.ENCRYPTING -> "Encrypting $name..."
                    TransferPhase.WAITING_FOR_NETWORK -> "Waiting for network ($name)"
                    TransferPhase.RATE_LIMITED -> info.detailText ?: "Rate limited..."
                    TransferPhase.RETRYING -> info.detailText ?: "Retrying $name..."
                    else -> "Uploading $name..."
                }
                val isIndet = info?.phase != TransferPhase.UPLOADING || pct <= 0
                Triple(text, pct, isIndet)
            }
            activeTotal > 1 -> {
                val avgPct = if (activeProgressPercent.isEmpty()) 0 else activeProgressPercent.values.average().toInt()
                val parts = buildList {
                    if (downloadCount > 0) add("$downloadCount downloading")
                    if (uploadCount > 0) add("$uploadCount uploading")
                }.joinToString(", ")
                Triple(parts.replaceFirstChar { it.uppercase() }, avgPct, avgPct <= 0)
            }
            else -> Triple("Preparing transfers...", 0, true)
        }

        _notificationState.value = TransferNotificationState(
            isActive = true,
            title = "Zerogram Transfers",
            content = content,
            progressPercent = progress,
            isIndeterminate = indeterminate
        )
    }

    private fun refreshNotificationAsync() {
        engineScope.launch {
            schedulerMutex.withLock {
                updateNotificationStateLocked()
            }
        }
    }

    private suspend fun executeDownload(
        initialJob: TransferJobEntity,
        vaultKey: ByteArray,
        storageChatId: Long?
    ) {
        val jobId = initialJob.id
        val currentCheck = transferJobDao.getJobById(jobId)
        if (currentCheck == null || currentCheck.status == "paused" || currentCheck.status == "canceled") {
            return
        }

        val fileEntity = fileDao.getFileById(initialJob.fileId)
        if (fileEntity == null) {
            transferJobDao.markJobFailed(jobId, initialJob.retryCount, "File record not found in vault", System.currentTimeMillis())
            return
        }
        if (fileEntity.telegramFileId == null && fileEntity.telegramMessageId == null) {
            transferJobDao.markJobFailed(jobId, initialJob.retryCount, "File upload was not completed", System.currentTimeMillis())
            return
        }

        // Pre-flight storage checks before touching Telegram
        val storageDirError = downloadStorage.ensureWritableDownloadsDir()
        if (storageDirError != null) {
            transferJobDao.markJobFailed(jobId, initialJob.retryCount, storageDirError, System.currentTimeMillis())
            return
        }

        if (fileEntity.sizeBytes > 0L) {
            val downloadsFree = downloadStorage.getAvailableBytes(downloadStorage.getDownloadsDirectory())
            val required = fileEntity.sizeBytes + MIN_SPACE_BUFFER_BYTES
            if (downloadsFree < required) {
                transferJobDao.markJobFailed(
                    jobId,
                    initialJob.retryCount,
                    "Insufficient storage space in Downloads",
                    System.currentTimeMillis()
                )
                return
            }
        }

        transferJobDao.updateJobStatus(jobId, "downloading")

        val tempPartFile = downloadStorage.resolveTempPartFile(fileEntity.displayName, jobId)
        val finalTargetFile = downloadStorage.resolveTargetFile(fileEntity.displayName)
        var currentRemoteFileId = fileEntity.telegramFileId.orEmpty()
        var currentMessageId = fileEntity.telegramMessageId
        var remoteIdChanged = false
        var refreshedMessage = false
        var evictedCorruptCache = false

        suspend fun applyRefreshedReference(newRemoteFileId: String, newMessageId: Long?): Boolean {
            val remoteChanged = newRemoteFileId.isNotEmpty() && newRemoteFileId != currentRemoteFileId
            val msgChanged = newMessageId != null && newMessageId != currentMessageId
            if (!remoteChanged && !msgChanged) return false
            if (remoteChanged) currentRemoteFileId = newRemoteFileId
            if (newMessageId != null) currentMessageId = newMessageId
            remoteIdChanged = true
            val persistedMsgId = currentMessageId
            if (persistedMsgId != null && currentRemoteFileId.isNotEmpty()) {
                fileDao.updateTelegramFileReference(fileEntity.id, persistedMsgId, currentRemoteFileId, System.currentTimeMillis())
            } else if (currentRemoteFileId.isNotEmpty()) {
                fileDao.updateTelegramFileId(fileEntity.id, currentRemoteFileId, System.currentTimeMillis())
            }
            return true
        }

        var retryCount = 0
        var rateLimitRetries = 0
        var lastError: String? = null

        try {
            while (true) {
                ensureJobRunnable(jobId)

                try {
                    awaitTelegramReadyAndConnected(jobId, fileEntity.displayName)
                } catch (e: TerminalTransferException) {
                    transferJobDao.markJobFailed(jobId, retryCount, e.message, System.currentTimeMillis())
                    return
                } catch (e: RetryableTransferException) {
                    lastError = e.message
                    retryCount++
                    if (retryCount > MAX_DOWNLOAD_RETRIES) {
                        transferJobDao.markJobFailed(jobId, retryCount, lastError, System.currentTimeMillis())
                        return
                    }
                    val backoffMs = (2000L * (1 shl (retryCount - 1))).coerceAtMost(20_000L)
                    transferJobDao.updateJobRetryState(jobId, retryCount, lastError, System.currentTimeMillis())
                    updateRuntimeInfo(
                        jobId,
                        TransferRuntimeInfo(jobId, TransferPhase.RETRYING, detailText = "Retrying in ${backoffMs / 1000}s ($retryCount/$MAX_DOWNLOAD_RETRIES)...")
                    )
                    refreshNotificationAsync()
                    delay(backoffMs)
                    continue
                }

                ensureJobRunnable(jobId)
                updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.DOWNLOADING, detailText = "Starting..."))
                refreshNotificationAsync()

                val speedTracker = SpeedTracker()
                var lastDbProgressMs = 0L
                var lastUiProgressMs = 0L
                var attemptSucceeded = false
                var attemptFailure: AppError? = null

                val flowResult = withTimeoutOrNull(ATTEMPT_HARD_TIMEOUT_MS) {
                    telegramRepository.downloadDocument(
                        telegramFileId = currentRemoteFileId,
                        offset = 0L,
                        priority = 32,
                        chatId = storageChatId,
                        messageId = currentMessageId
                    ).collect { event ->
                        ensureJobRunnable(jobId)
                        when (event) {
                            is DownloadEvent.RemoteFileRefreshed -> {
                                applyRefreshedReference(event.remoteFileId, event.messageId)
                            }
                            is DownloadEvent.Progress -> {
                                val now = System.currentTimeMillis()
                                val totalBytes = maxOf(event.totalBytes, fileEntity.sizeBytes, 0L)
                                val speed = speedTracker.sample(event.downloadedBytes, now)
                                val eta = if (speed > 0L && totalBytes > event.downloadedBytes) {
                                    (totalBytes - event.downloadedBytes) / speed
                                } else null

                                if (totalBytes > 0L) {
                                    activeProgressPercent[jobId] = ((event.downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                                }

                                if (now - lastUiProgressMs >= 250L) {
                                    updateRuntimeInfo(
                                        jobId,
                                        TransferRuntimeInfo(
                                            jobId = jobId,
                                            phase = TransferPhase.DOWNLOADING,
                                            speedBytesPerSec = speed,
                                            etaSeconds = eta
                                        )
                                    )
                                    lastUiProgressMs = now
                                    refreshNotificationAsync()
                                }

                                if (now - lastDbProgressMs >= 500L) {
                                    transferJobDao.updateJobProgressIfActive(
                                        id = jobId,
                                        progressBytes = event.downloadedBytes,
                                        totalBytes = totalBytes,
                                        updatedAt = now
                                    )
                                    lastDbProgressMs = now
                                }
                            }
                            is DownloadEvent.Completed -> {
                                ensureJobRunnable(jobId)
                                val now = System.currentTimeMillis()
                                val totalBytes = maxOf(fileEntity.sizeBytes, File(event.localPath).length())
                                transferJobDao.updateJobProgressIfActive(jobId, totalBytes, totalBytes, now)
                                activeProgressPercent[jobId] = 100
                                updateRuntimeInfo(
                                    jobId,
                                    TransferRuntimeInfo(
                                        jobId = jobId,
                                        phase = TransferPhase.DECRYPTING,
                                        detailText = "Decrypting..."
                                    )
                                )
                                refreshNotificationAsync()

                                if (tempPartFile.exists()) tempPartFile.delete()
                                val encryptedFile = File(event.localPath)
                                val decryptResult = cryptoManager.decryptFile(encryptedFile, tempPartFile, vaultKey)

                                when (decryptResult) {
                                    is AppResult.Success -> {
                                        ensureJobRunnable(jobId)
                                        if (finalTargetFile.exists()) {
                                            finalTargetFile.delete()
                                        }
                                        val moved = tempPartFile.renameTo(finalTargetFile) || run {
                                            tempPartFile.copyTo(finalTargetFile, overwrite = true)
                                            tempPartFile.delete()
                                            true
                                        }
                                        if (!moved || !finalTargetFile.exists()) {
                                            attemptFailure = AppError.UnknownError("Failed moving decrypted file to Downloads")
                                            return@collect
                                        }

                                        downloadStorage.notifyMediaScanner(finalTargetFile, fileEntity.mimeType)

                                        val finalSize = maxOf(fileEntity.sizeBytes, finalTargetFile.length())
                                        transferJobDao.markJobCompleted(jobId, finalSize, System.currentTimeMillis())

                                        val cleanupId = currentRemoteFileId.ifBlank { fileEntity.telegramFileId.orEmpty() }
                                        if (cleanupId.isNotBlank()) {
                                            telegramRepository.deleteLocalFile(cleanupId)
                                        }
                                        if (remoteIdChanged) {
                                            vaultManager.syncDatabase()
                                        }
                                        attemptSucceeded = true
                                    }
                                    is AppResult.Failure -> {
                                        if (tempPartFile.exists()) tempPartFile.delete()
                                        attemptFailure = decryptResult.error
                                    }
                                }
                            }
                            is DownloadEvent.Failed -> {
                                attemptFailure = event.error
                            }
                        }
                    }
                }

                if (attemptSucceeded) {
                    return
                }

                val error = attemptFailure ?: if (flowResult == null) {
                    AppError.NetworkError("Download timed out", isRetryable = true)
                } else {
                    AppError.NetworkError("Download interrupted unexpectedly", isRetryable = true)
                }
                lastError = error.message

                when (error) {
                    is AppError.RateLimitError -> {
                        rateLimitRetries++
                        if (rateLimitRetries > MAX_RATE_LIMIT_RETRIES) {
                            transferJobDao.markJobFailed(jobId, retryCount, error.message, System.currentTimeMillis())
                            return
                        }
                        val waitSec = error.retryAfterSeconds.coerceIn(1, 300)
                        updateRuntimeInfo(
                            jobId,
                            TransferRuntimeInfo(
                                jobId = jobId,
                                phase = TransferPhase.RATE_LIMITED,
                                detailText = "Rate limited, waiting ${waitSec}s..."
                            )
                        )
                        refreshNotificationAsync()
                        delay(waitSec * 1000L)
                        continue
                    }
                    is AppError.InsufficientStorageError,
                    is AppError.PermissionError -> {
                        transferJobDao.markJobFailed(jobId, retryCount, error.message, System.currentTimeMillis())
                        return
                    }
                    is AppError.CryptoError -> {
                        if (!evictedCorruptCache) {
                            evictedCorruptCache = true
                            val cleanupId = currentRemoteFileId.ifBlank { fileEntity.telegramFileId.orEmpty() }
                            if (cleanupId.isNotBlank()) {
                                telegramRepository.deleteLocalFile(cleanupId)
                            }
                            updateRuntimeInfo(
                                jobId,
                                TransferRuntimeInfo(
                                    jobId = jobId,
                                    phase = TransferPhase.RETRYING,
                                    detailText = "Cached copy corrupted, re-downloading..."
                                )
                            )
                            delay(1000L)
                            continue
                        } else {
                            transferJobDao.markJobFailed(jobId, retryCount, error.message, System.currentTimeMillis())
                            return
                        }
                    }
                    is AppError.FileNotFoundError -> {
                        if (!refreshedMessage && storageChatId != null && (currentMessageId != null || currentRemoteFileId.isNotBlank())) {
                            refreshedMessage = true
                            val refreshed = telegramRepository.refreshFileFromMessage(
                                chatId = storageChatId,
                                messageId = currentMessageId,
                                fallbackRemoteFileId = currentRemoteFileId
                            )
                            if (refreshed is AppResult.Success) {
                                applyRefreshedReference(refreshed.data.remoteFileId, refreshed.data.messageId)
                                continue
                            } else if (refreshed is AppResult.Failure && refreshed.error is AppError.FileNotFoundError) {
                                transferJobDao.markJobFailed(jobId, retryCount, refreshed.error.message, System.currentTimeMillis())
                                return
                            }
                        }
                        if (error.isMissingRemotely) {
                            transferJobDao.markJobFailed(jobId, retryCount, error.message, System.currentTimeMillis())
                            return
                        }
                    }
                    else -> {
                        // Refresh file reference once on generic errors too if chat/message or remote ID is available
                        if (!refreshedMessage && storageChatId != null && (currentMessageId != null || currentRemoteFileId.isNotBlank())) {
                            refreshedMessage = true
                            val refreshed = telegramRepository.refreshFileFromMessage(
                                chatId = storageChatId,
                                messageId = currentMessageId,
                                fallbackRemoteFileId = currentRemoteFileId
                            )
                            if (refreshed is AppResult.Success) {
                                applyRefreshedReference(refreshed.data.remoteFileId, refreshed.data.messageId)
                            }
                        }
                    }
                }

                retryCount++
                if (retryCount > MAX_DOWNLOAD_RETRIES) {
                    transferJobDao.markJobFailed(
                        jobId,
                        retryCount,
                        lastError ?: "Download failed after ${MAX_DOWNLOAD_RETRIES + 1} attempts",
                        System.currentTimeMillis()
                    )
                    return
                }

                val backoffMs = (2000L * (1 shl (retryCount - 1))).coerceAtMost(20_000L)
                transferJobDao.updateJobRetryState(jobId, retryCount, lastError, System.currentTimeMillis())
                updateRuntimeInfo(
                    jobId,
                    TransferRuntimeInfo(
                        jobId = jobId,
                        phase = TransferPhase.RETRYING,
                        detailText = "Retrying in ${backoffMs / 1000}s ($retryCount/$MAX_DOWNLOAD_RETRIES)..."
                    )
                )
                refreshNotificationAsync()
                delay(backoffMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SecureLogger.e("TransferEngine", "Unexpected error in download worker: ${e.message}", e)
            transferJobDao.markJobFailed(
                jobId,
                retryCount,
                e.message ?: "Unexpected download error",
                System.currentTimeMillis()
            )
        } finally {
            if (tempPartFile.exists()) {
                tempPartFile.delete()
            }
        }
    }

    private suspend fun executeUpload(
        initialJob: TransferJobEntity,
        vaultKey: ByteArray,
        storageChatId: Long
    ) {
        val jobId = initialJob.id
        val currentCheck = transferJobDao.getJobById(jobId)
        if (currentCheck == null || currentCheck.status == "paused" || currentCheck.status == "canceled") {
            return
        }

        val fileEntity = fileDao.getFileById(initialJob.fileId)
        if (fileEntity == null) {
            transferJobDao.markJobFailed(jobId, initialJob.retryCount, "File record not found", System.currentTimeMillis())
            return
        }

        if (initialJob.totalBytes > TWO_GB_BYTES) {
            transferJobDao.markJobFailed(jobId, initialJob.retryCount, "File exceeds 2GB Telegram limit", System.currentTimeMillis())
            return
        }

        transferJobDao.updateJobStatus(jobId, "uploading")
        val cacheDir = downloadStorage.getCacheDir()
        val encryptedFile = File(cacheDir, "encrypted_$jobId")
        val tempEncryptedFile = File(cacheDir, "encrypted_$jobId.tmp")

        try {
            if (!encryptedFile.exists()) {
                updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.ENCRYPTING, detailText = "Encrypting..."))
                refreshNotificationAsync()

                val sourcePath = initialJob.sourcePath
                if (sourcePath == null) {
                    transferJobDao.markJobFailed(jobId, initialJob.retryCount, "Missing source file path", System.currentTimeMillis())
                    return
                }

                if (tempEncryptedFile.exists()) tempEncryptedFile.delete()
                val inputFile = File(sourcePath)
                if (!inputFile.exists() || !inputFile.canRead()) {
                    transferJobDao.markJobFailed(jobId, initialJob.retryCount, "Source file is unreadable or missing", System.currentTimeMillis())
                    return
                }

                val encryptResult = FileInputStream(inputFile).use { fis ->
                    cryptoManager.encryptStream(fis, tempEncryptedFile, vaultKey)
                }
                if (encryptResult is AppResult.Failure || !tempEncryptedFile.renameTo(encryptedFile)) {
                    if (tempEncryptedFile.exists()) tempEncryptedFile.delete()
                    val msg = (encryptResult as? AppResult.Failure)?.error?.message ?: "Encryption failed"
                    transferJobDao.markJobFailed(jobId, initialJob.retryCount, msg, System.currentTimeMillis())
                    return
                }
            }

            var retryCount = 0
            var rateLimitRetries = 0
            var lastError: String? = null

            while (true) {
                ensureJobRunnable(jobId)

                try {
                    awaitTelegramReadyAndConnected(jobId, fileEntity.displayName)
                } catch (e: TerminalTransferException) {
                    transferJobDao.markJobFailed(jobId, retryCount, e.message, System.currentTimeMillis())
                    return
                } catch (e: RetryableTransferException) {
                    lastError = e.message
                    retryCount++
                    if (retryCount > MAX_UPLOAD_RETRIES) {
                        transferJobDao.markJobFailed(jobId, retryCount, lastError, System.currentTimeMillis())
                        return
                    }
                    val backoffMs = 3000L * 3.0.pow((retryCount - 1).toDouble()).toLong()
                    transferJobDao.updateJobRetryState(jobId, retryCount, lastError, System.currentTimeMillis())
                    updateRuntimeInfo(
                        jobId,
                        TransferRuntimeInfo(jobId, TransferPhase.RETRYING, detailText = "Retrying in ${backoffMs / 1000}s ($retryCount/$MAX_UPLOAD_RETRIES)...")
                    )
                    refreshNotificationAsync()
                    delay(backoffMs)
                    continue
                }

                ensureJobRunnable(jobId)
                updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.UPLOADING, detailText = "Uploading..."))
                refreshNotificationAsync()

                val speedTracker = SpeedTracker()
                var lastDbProgressMs = 0L
                var lastUiProgressMs = 0L
                var uploadSucceeded = false
                var uploadError: AppError? = null

                val flowResult = withTimeoutOrNull(ATTEMPT_HARD_TIMEOUT_MS) {
                    telegramRepository.uploadDocument(encryptedFile.absolutePath, storageChatId, "")
                        .collect { event ->
                            ensureJobRunnable(jobId)
                            when (event) {
                                is UploadEvent.Progress -> {
                                    val now = System.currentTimeMillis()
                                    val total = maxOf(event.totalBytes, encryptedFile.length())
                                    val speed = speedTracker.sample(event.uploadedBytes, now)
                                    val eta = if (speed > 0L && total > event.uploadedBytes) {
                                        (total - event.uploadedBytes) / speed
                                    } else null
                                    if (total > 0L) {
                                        activeProgressPercent[jobId] = ((event.uploadedBytes * 100) / total).toInt().coerceIn(0, 100)
                                    }
                                    if (now - lastUiProgressMs >= 250L) {
                                        updateRuntimeInfo(
                                            jobId,
                                            TransferRuntimeInfo(jobId, TransferPhase.UPLOADING, speedBytesPerSec = speed, etaSeconds = eta)
                                        )
                                        lastUiProgressMs = now
                                        refreshNotificationAsync()
                                    }
                                    if (now - lastDbProgressMs >= 500L) {
                                        transferJobDao.updateJobProgressIfActive(jobId, event.uploadedBytes, total, now)
                                        lastDbProgressMs = now
                                    }
                                }
                                is UploadEvent.Completed -> {
                                    val total = maxOf(initialJob.totalBytes, fileEntity.sizeBytes)
                                    transferJobDao.markJobCompleted(jobId, total, System.currentTimeMillis())
                                    val updatedFile = fileEntity.copy(
                                        telegramMessageId = event.messageId,
                                        telegramFileId = event.remoteFileId,
                                        uploadStatus = "completed",
                                        encryptedSizeBytes = encryptedFile.length(),
                                        updatedAt = System.currentTimeMillis()
                                    )
                                    fileDao.updateFile(updatedFile)
                                    telegramRepository.deleteLocalFile(event.remoteFileId)
                                    vaultManager.syncDatabase()
                                    uploadSucceeded = true
                                }
                                is UploadEvent.Failed -> {
                                    uploadError = event.error
                                }
                            }
                        }
                }

                if (uploadSucceeded) {
                    return
                }

                val err = uploadError ?: if (flowResult == null) {
                    AppError.NetworkError("Upload timed out", isRetryable = true)
                } else {
                    AppError.NetworkError("Upload interrupted unexpectedly", isRetryable = true)
                }
                lastError = err.message

                if (err is AppError.RateLimitError) {
                    rateLimitRetries++
                    if (rateLimitRetries > MAX_RATE_LIMIT_RETRIES) {
                        transferJobDao.markJobFailed(jobId, retryCount, err.message, System.currentTimeMillis())
                        return
                    }
                    val waitSec = err.retryAfterSeconds.coerceIn(1, 300)
                    updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.RATE_LIMITED, detailText = "Rate limited, waiting ${waitSec}s..."))
                    refreshNotificationAsync()
                    delay(waitSec * 1000L)
                    continue
                }

                retryCount++
                if (retryCount > MAX_UPLOAD_RETRIES) {
                    transferJobDao.markJobFailed(
                        jobId,
                        retryCount,
                        lastError ?: "Upload failed after ${MAX_UPLOAD_RETRIES + 1} attempts",
                        System.currentTimeMillis()
                    )
                    return
                }

                val backoffMs = 3000L * 3.0.pow((retryCount - 1).toDouble()).toLong()
                transferJobDao.updateJobRetryState(jobId, retryCount, lastError, System.currentTimeMillis())
                updateRuntimeInfo(
                    jobId,
                    TransferRuntimeInfo(jobId, TransferPhase.RETRYING, detailText = "Retrying in ${backoffMs / 1000}s ($retryCount/$MAX_UPLOAD_RETRIES)...")
                )
                refreshNotificationAsync()
                delay(backoffMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SecureLogger.e("TransferEngine", "Unexpected error in upload worker: ${e.message}", e)
            transferJobDao.markJobFailed(jobId, initialJob.retryCount, e.message ?: "Upload failed", System.currentTimeMillis())
        } finally {
            withContext(NonCancellable) {
                val jobAfter = transferJobDao.getJobById(jobId)
                if (jobAfter?.status != "paused") {
                    if (encryptedFile.exists()) encryptedFile.delete()
                    if (tempEncryptedFile.exists()) tempEncryptedFile.delete()
                }
            }
        }
    }

    private suspend fun awaitTelegramReadyAndConnected(jobId: String, displayName: String) {
        val authFlow = telegramRepository.observeAuthState()
        val currentAuth = authFlow.first()
        if (currentAuth != TelegramAuthState.READY) {
            if (currentAuth == TelegramAuthState.WAIT_TDLIB_PARAMETERS) {
                val creds = apiCredentialsProvider()
                if (creds != null) {
                    telegramRepository.initializeTdlib(creds.first, creds.second)
                }
            }
            if (isTerminalUnauthenticatedState(currentAuth)) {
                throw TerminalTransferException("Telegram login required to transfer $displayName")
            }

            updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.WAITING_FOR_AUTH, detailText = "Waiting for Telegram session..."))
            refreshNotificationAsync()

            val readyAuth = withTimeoutOrNull(AUTH_WAIT_TIMEOUT_MS) {
                authFlow.first { it == TelegramAuthState.READY || isTerminalUnauthenticatedState(it) }
            }
            if (readyAuth == null) {
                throw RetryableTransferException("Telegram client did not become ready in time")
            }
            if (isTerminalUnauthenticatedState(readyAuth)) {
                throw TerminalTransferException("Telegram login required")
            }
        }

        val connFlow = telegramRepository.observeConnectionState()
        val netAvailable = connectivityObserver.isNetworkAvailable.value
        val currentConn = connFlow.first()
        if (!netAvailable || currentConn == TelegramConnectionState.WAITING_FOR_NETWORK) {
            updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.WAITING_FOR_NETWORK, detailText = "Waiting for network..."))
            refreshNotificationAsync()

            combine(connectivityObserver.isNetworkAvailable, connFlow) { hasNet, conn ->
                hasNet && conn != TelegramConnectionState.WAITING_FOR_NETWORK
            }.first { it }
        }

        val postNetConn = connFlow.first()
        if (postNetConn == TelegramConnectionState.CONNECTING || postNetConn == TelegramConnectionState.CONNECTING_TO_PROXY) {
            updateRuntimeInfo(jobId, TransferRuntimeInfo(jobId, TransferPhase.CONNECTING, detailText = "Connecting to Telegram..."))
            refreshNotificationAsync()
            withTimeoutOrNull(CONNECTION_WAIT_TIMEOUT_MS) {
                connFlow.first { it == TelegramConnectionState.CONNECTED || it == TelegramConnectionState.UPDATING }
            }
        }
    }

    private fun isTerminalUnauthenticatedState(state: TelegramAuthState): Boolean {
        return state == TelegramAuthState.WAIT_PHONE_NUMBER ||
            state == TelegramAuthState.WAIT_CODE ||
            state == TelegramAuthState.WAIT_PASSWORD ||
            state == TelegramAuthState.LOGGING_OUT ||
            state == TelegramAuthState.CLOSED ||
            state == TelegramAuthState.ERROR
    }

    private suspend fun ensureJobRunnable(jobId: String) {
        val current = transferJobDao.getJobById(jobId)
        if (current == null || current.status == "paused" || current.status == "canceled") {
            throw CancellationException("Job $jobId is no longer active (${current?.status})")
        }
    }

    private suspend fun cleanupDownloadTempAndCache(job: TransferJobEntity) {
        val file = fileDao.getFileById(job.fileId) ?: return
        val partFile = downloadStorage.resolveTempPartFile(file.displayName, job.id)
        if (partFile.exists()) partFile.delete()
        file.telegramFileId?.let { telegramRepository.deleteLocalFile(it) }
    }

    private suspend fun cleanupOrphanedUploadCacheFiles() {
        try {
            val files = downloadStorage.getCacheDir().listFiles() ?: return
            for (file in files) {
                if (file.name.startsWith("encrypted_")) {
                    val idPart = file.name.removePrefix("encrypted_").removeSuffix(".tmp")
                    if (idPart.isNotEmpty() && !activeUploadJobs.containsKey(idPart)) {
                        val job = transferJobDao.getJobById(idPart)
                        if (job == null || (job.status != "paused" && job.status != "queued" && job.status != "uploading")) {
                            file.delete()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            SecureLogger.e("TransferEngine", "Error during cache cleanup", e)
        }
    }

    private fun updateRuntimeInfo(jobId: String, info: TransferRuntimeInfo) {
        _runtimeInfo.update { it + (jobId to info) }
    }

    private fun clearRuntimeInfo(jobId: String) {
        _runtimeInfo.update { it - jobId }
    }

    private class SpeedTracker {
        private var lastTimeMs = 0L
        private var lastBytes = 0L
        private var smoothedBps = 0L

        fun sample(currentBytes: Long, nowMs: Long): Long {
            if (lastTimeMs == 0L) {
                lastTimeMs = nowMs
                lastBytes = currentBytes
                return 0L
            }
            val dtMs = nowMs - lastTimeMs
            if (dtMs < 500L) {
                return smoothedBps
            }
            val deltaBytes = (currentBytes - lastBytes).coerceAtLeast(0L)
            val instantBps = (deltaBytes * 1000L) / dtMs
            smoothedBps = if (smoothedBps == 0L) {
                instantBps
            } else {
                ((instantBps * 3) + (smoothedBps * 7)) / 10
            }
            lastTimeMs = nowMs
            lastBytes = currentBytes
            return smoothedBps
        }
    }

    private class TerminalTransferException(override val message: String) : Exception(message)
    private class RetryableTransferException(override val message: String) : Exception(message)
}
