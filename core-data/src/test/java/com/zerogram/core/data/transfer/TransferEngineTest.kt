package com.zerogram.core.data.transfer

import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import com.zerogram.crypto.CryptoManager
import com.zerogram.data.local.dao.DeletedStats
import com.zerogram.data.local.dao.FileDao
import com.zerogram.data.local.dao.FileSummary
import com.zerogram.data.local.dao.HomeStats
import com.zerogram.data.local.dao.TransferJobDao
import com.zerogram.data.local.dao.TransferJobWithFile
import com.zerogram.data.local.dao.VaultConfigDao
import com.zerogram.data.local.entity.FileEntity
import com.zerogram.data.local.entity.TransferJobEntity
import com.zerogram.data.local.entity.VaultConfigEntity
import com.zerogram.domain.model.AppError
import com.zerogram.domain.model.AppResult
import com.zerogram.domain.repository.DownloadEvent
import com.zerogram.domain.repository.ITelegramRepository
import com.zerogram.domain.repository.IVaultManager
import com.zerogram.domain.repository.RefreshedTelegramFile
import com.zerogram.domain.repository.TelegramAuthState
import com.zerogram.domain.repository.TelegramChannel
import com.zerogram.domain.repository.TelegramConnectionState
import com.zerogram.domain.repository.TelegramMessage
import com.zerogram.domain.repository.TelegramUser
import com.zerogram.domain.repository.UploadEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class TransferEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cryptoManager: CryptoManager
    private lateinit var vaultKey: ByteArray
    private lateinit var jobDao: FakeTransferJobDao
    private lateinit var fileDao: FakeFileDao
    private lateinit var vaultConfigDao: FakeVaultConfigDao
    private lateinit var telegramRepo: FakeTelegramRepository
    private lateinit var vaultManager: FakeVaultManager
    private lateinit var connectivityObserver: FakeConnectivityObserver
    private lateinit var storage: FakeDownloadStorage
    private lateinit var launcher: FakeLauncher
    private lateinit var engine: TransferEngine

    @Before
    fun setUp() {
        StreamingAeadConfig.register()
        cryptoManager = CryptoManager()
        vaultKey = cryptoManager.generateVaultKey()
        jobDao = FakeTransferJobDao()
        fileDao = FakeFileDao()
        vaultConfigDao = FakeVaultConfigDao(
            VaultConfigEntity(
                telegramUserId = 1L,
                storageChatId = 999L,
                keyVersion = 1,
                createdAt = 1L,
                updatedAt = 1L,
                vaultName = "Test Vault"
            )
        )
        telegramRepo = FakeTelegramRepository()
        vaultManager = FakeVaultManager(vaultKey)
        connectivityObserver = FakeConnectivityObserver(true)
        storage = FakeDownloadStorage(tempFolder.newFolder("downloads"), tempFolder.newFolder("cache"), tempFolder.newFolder("tdlib"))
        launcher = FakeLauncher()

        engine = TransferEngine(
            transferJobDao = jobDao,
            fileDao = fileDao,
            vaultConfigDao = vaultConfigDao,
            telegramRepository = telegramRepo,
            cryptoManager = cryptoManager,
            vaultManager = vaultManager,
            apiCredentialsProvider = { 12345 to "hash" },
            connectivityObserver = connectivityObserver,
            downloadStorage = storage,
            serviceLauncher = launcher,
            ioDispatcher = Dispatchers.IO,
            autoStartObservers = true
        )
    }

    private fun prepareEncryptedRemoteFile(id: String, name: String, payload: ByteArray): FileEntity {
        val encryptedFile = File(storage.getTdlibFilesDir(), "$id.enc")
        cryptoManager.encryptStream(ByteArrayInputStream(payload), encryptedFile, vaultKey)
        val remoteId = "remote_$id"
        telegramRepo.remoteFiles[remoteId] = encryptedFile
        val entity = FileEntity(
            id = id,
            folderId = null,
            displayName = name,
            mimeType = "text/plain",
            sizeBytes = payload.size.toLong(),
            encryptedSizeBytes = encryptedFile.length(),
            checksum = null,
            telegramMessageId = 100L + id.hashCode(),
            telegramFileId = remoteId,
            uploadStatus = "completed",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        runBlocking { fileDao.insertFile(entity) }
        return entity
    }

    @Test
    fun singleDownload_startsImmediatelyAndDecryptsAtomically(): Unit = runBlocking {
        val payload = "Hello robust Zerogram download engine!".repeat(250).toByteArray()
        val file = prepareEncryptedRemoteFile("f1", "hello.txt", payload)

        val outcome = engine.enqueueOrOpenFile(file.id)
        assertTrue(outcome is EnqueueDownloadOutcome.Enqueued)
        assertTrue(launcher.startCount.get() >= 1)

        val completed = awaitJobStatus(file.id, "completed")
        assertEquals("completed", completed.status)

        val output = storage.resolveTargetFile("hello.txt")
        assertTrue(output.exists())
        assertArrayEquals(payload, output.readBytes())
        assertFalse(storage.resolveTempPartFile("hello.txt", completed.id).exists())
        assertEquals(0, vaultManager.syncCalls.get())
    }

    @Test
    fun orphanedDownloadingAndQueuedJobs_recoverOnStartup(): Unit = runBlocking {
        val p1 = "first-payload".toByteArray()
        val p2 = "second-payload".toByteArray()
        val f1 = prepareEncryptedRemoteFile("f1", "one.txt", p1)
        val f2 = prepareEncryptedRemoteFile("f2", "two.txt", p2)

        jobDao.insertJob(
            TransferJobEntity("j1", f1.id, "download", "downloading", 10L, p1.size.toLong(), 0, null, null, 1L, 1L)
        )
        jobDao.insertJob(
            TransferJobEntity("j2", f2.id, "download", "queued", 0L, p2.size.toLong(), 0, null, null, 2L, 2L)
        )

        engine.recoverAndResumePendingTransfers()

        awaitJobStatus(f1.id, "completed")
        awaitJobStatus(f2.id, "completed")
        assertArrayEquals(p1, storage.resolveTargetFile("one.txt").readBytes())
        assertArrayEquals(p2, storage.resolveTargetFile("two.txt").readBytes())
    }

    @Test
    fun clickingStaleFailedPausedOrDeletedCompletedJob_restartsDownload(): Unit = runBlocking {
        val payload = "restartable-file".toByteArray()
        val file = prepareEncryptedRemoteFile("f1", "resume.txt", payload)

        // Case 1: failed job already exists
        jobDao.insertJob(
            TransferJobEntity("j1", file.id, "download", "failed", 0L, payload.size.toLong(), 2, "old error", null, 1L, 1L)
        )
        val outcome1 = engine.enqueueOrOpenFile(file.id)
        assertTrue(outcome1 is EnqueueDownloadOutcome.Enqueued)
        awaitJobStatus(file.id, "completed")
        assertArrayEquals(payload, storage.resolveTargetFile("resume.txt").readBytes())

        // Case 2: user deleted file from Downloads -> clicking again re-downloads it
        assertTrue(storage.resolveTargetFile("resume.txt").delete())
        val outcome2 = engine.enqueueOrOpenFile(file.id)
        assertTrue(outcome2 is EnqueueDownloadOutcome.Enqueued)
        awaitJobStatus(file.id, "completed")
        assertTrue(storage.resolveTargetFile("resume.txt").exists())

        // Case 3: file exists -> returns OpenExistingFile
        val outcome3 = engine.enqueueOrOpenFile(file.id)
        assertTrue(outcome3 is EnqueueDownloadOutcome.OpenExistingFile)
    }

    @Test
    fun offlineDownload_waitsAndResumesAutomaticallyWhenNetworkReturns(): Unit = runBlocking {
        val payload = "offline-recovery-data".toByteArray()
        val file = prepareEncryptedRemoteFile("f_net", "net.txt", payload)

        connectivityObserver.setAvailable(false)
        telegramRepo.connectionState.value = TelegramConnectionState.WAITING_FOR_NETWORK

        engine.enqueueOrOpenFile(file.id)

        // Wait until worker reaches WAITING_FOR_NETWORK phase
        withTimeout(5000L) {
            while (engine.runtimeInfo.value.values.none { it.phase == TransferPhase.WAITING_FOR_NETWORK }) {
                delay(25)
            }
        }
        val midJob = jobDao.getJobByFileIdAndType(file.id, "download")!!
        assertEquals("downloading", midJob.status)
        assertEquals(0, midJob.retryCount)

        // Restore connectivity -> download must finish automatically without burning retries
        connectivityObserver.setAvailable(true)
        telegramRepo.connectionState.value = TelegramConnectionState.CONNECTED

        val done = awaitJobStatus(file.id, "completed")
        assertArrayEquals(payload, storage.resolveTargetFile("net.txt").readBytes())
        assertEquals(0, done.retryCount)
    }

    @Test
    fun pausingHungDownload_immediatelyFreesSlotForQueuedFile(): Unit = runBlocking {
        val p1 = "hung-1".toByteArray()
        val p2 = "hung-2".toByteArray()
        val p3 = "third-unblocked".toByteArray()

        val f1 = prepareEncryptedRemoteFile("f1", "hung1.txt", p1)
        val f2 = prepareEncryptedRemoteFile("f2", "hung2.txt", p2)
        val f3 = prepareEncryptedRemoteFile("f3", "third.txt", p3)

        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        telegramRepo.downloadGates["remote_f1"] = gate1
        telegramRepo.downloadGates["remote_f2"] = gate2

        engine.enqueueOrOpenFile(f1.id)
        delay(50)
        engine.enqueueOrOpenFile(f2.id)
        delay(50)
        engine.enqueueOrOpenFile(f3.id)

        // Ensure f1 & f2 occupy the 2 slots and f3 is queued
        withTimeout(5000L) {
            while (jobDao.getJobByFileIdAndType(f1.id, "download")?.status != "downloading" ||
                jobDao.getJobByFileIdAndType(f2.id, "download")?.status != "downloading"
            ) {
                delay(25)
            }
        }
        assertEquals("queued", jobDao.getJobByFileIdAndType(f3.id, "download")?.status)

        // Pause f1 -> f3 must immediately start and complete even while f2 is still blocked!
        val j1 = jobDao.getJobByFileIdAndType(f1.id, "download")!!
        engine.pauseJob(j1.id)

        assertEquals("paused", jobDao.getJobByFileIdAndType(f1.id, "download")?.status)
        awaitJobStatus(f3.id, "completed")
        assertArrayEquals(p3, storage.resolveTargetFile("third.txt").readBytes())

        gate2.complete(Unit)
        gate1.complete(Unit)
    }

    @Test
    fun expiredRemoteFileId_recoversFromMessageAndSyncsOnce(): Unit = runBlocking {
        val payload = "refreshed-message-payload".toByteArray()
        val encryptedFile = File(storage.getTdlibFilesDir(), "refreshed.enc")
        cryptoManager.encryptStream(ByteArrayInputStream(payload), encryptedFile, vaultKey)
        telegramRepo.remoteFiles["fresh_remote_id"] = encryptedFile
        telegramRepo.refreshedByMessage[1234L] = RefreshedTelegramFile(77, "fresh_remote_id", encryptedFile.length())

        val entity = FileEntity(
            id = "f_exp",
            folderId = null,
            displayName = "refreshed.txt",
            mimeType = "text/plain",
            sizeBytes = payload.size.toLong(),
            encryptedSizeBytes = encryptedFile.length(),
            checksum = null,
            telegramMessageId = 1234L,
            telegramFileId = "expired_remote_id",
            uploadStatus = "completed",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        fileDao.insertFile(entity)

        engine.enqueueOrOpenFile(entity.id)
        awaitJobStatus(entity.id, "completed")

        assertArrayEquals(payload, storage.resolveTargetFile("refreshed.txt").readBytes())
        assertEquals("fresh_remote_id", fileDao.getFileById(entity.id)?.telegramFileId)
        assertEquals(1, vaultManager.syncCalls.get())
    }

    @Test
    fun retryableGenericError_refreshesStaleMessageAndRemoteIdAndSyncs(): Unit = runBlocking {
        val payload = "recovered-after-network-error".toByteArray()
        val encryptedFile = File(storage.getTdlibFilesDir(), "recovered.enc")
        cryptoManager.encryptStream(ByteArrayInputStream(payload), encryptedFile, vaultKey)
        telegramRepo.remoteFiles["fresh_remote_id"] = encryptedFile
        telegramRepo.refreshedByFallbackRemote["stale_remote_id"] = RefreshedTelegramFile(
            localFileId = 88,
            remoteFileId = "fresh_remote_id",
            sizeBytes = encryptedFile.length(),
            messageId = 987654L
        )

        val entity = FileEntity(
            id = "f_stale_msg",
            folderId = null,
            displayName = "recovered.txt",
            mimeType = "text/plain",
            sizeBytes = payload.size.toLong(),
            encryptedSizeBytes = encryptedFile.length(),
            checksum = null,
            telegramMessageId = 1048577L,
            telegramFileId = "stale_remote_id",
            uploadStatus = "completed",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        fileDao.insertFile(entity)

        engine.enqueueOrOpenFile(entity.id)
        awaitJobStatus(entity.id, "completed")

        assertArrayEquals(payload, storage.resolveTargetFile("recovered.txt").readBytes())
        val updated = fileDao.getFileById(entity.id)!!
        assertEquals("fresh_remote_id", updated.telegramFileId)
        assertEquals(987654L, updated.telegramMessageId)
        assertEquals(1, vaultManager.syncCalls.get())
    }

    @Test
    fun rateLimitError_waitsAndRetriesWithoutBurningFailureBudget(): Unit = runBlocking {
        val payload = "rate-limited-payload".toByteArray()
        val file = prepareEncryptedRemoteFile("f_rl", "rl.txt", payload)
        telegramRepo.failOnceWithRateLimit.add("remote_f_rl")

        engine.enqueueOrOpenFile(file.id)
        val completed = awaitJobStatus(file.id, "completed")
        assertArrayEquals(payload, storage.resolveTargetFile("rl.txt").readBytes())
        assertEquals(0, completed.retryCount)
    }

    private suspend fun awaitJobStatus(fileId: String, expectedStatus: String): TransferJobEntity {
        return withTimeout(10_000L) {
            while (true) {
                val job = jobDao.getJobByFileIdAndType(fileId, "download")
                if (job != null && job.status == expectedStatus) {
                    return@withTimeout job
                }
                delay(30)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private class FakeConnectivityObserver(initial: Boolean) : ConnectivityObserver {
        private val state = MutableStateFlow(initial)
        override val isNetworkAvailable: StateFlow<Boolean> = state
        fun setAvailable(available: Boolean) {
            state.value = available
        }
    }

    private class FakeLauncher : TransferServiceLauncher {
        val startCount = AtomicInteger(0)
        override fun ensureServiceRunning() {
            startCount.incrementAndGet()
        }
    }

    private class FakeVaultManager(private val key: ByteArray?) : IVaultManager {
        val syncCalls = AtomicInteger(0)
        override fun getActiveKey(): ByteArray? = key
        override suspend fun getActiveVaultChatId(): Long? = 999L
        override suspend fun checkDatabaseExists(chatId: Long) = AppResult.Success(true)
        override suspend fun createNewVault(chatId: Long, vaultName: String) = AppResult.Success("")
        override suspend fun initVaultOnExistingChannel(chatId: Long, vaultName: String) = AppResult.Success("")
        override suspend fun unlockVault(chatId: Long, keyBase64: String) = AppResult.Success(Unit)
        override suspend fun lockVault() = AppResult.Success(Unit)
        override suspend fun restoreSavedVault(): Boolean = key != null
        override suspend fun switchVault() = AppResult.Success(Unit)
        override suspend fun syncDatabase(): AppResult<Unit> {
            syncCalls.incrementAndGet()
            return AppResult.Success(Unit)
        }
    }

    private class FakeDownloadStorage(
        private val downloadsDir: File,
        private val cacheDir: File,
        private val tdlibDir: File
    ) : DownloadStorage {
        override fun getDownloadsDirectory(): File = downloadsDir
        override fun resolveTargetFile(displayName: String): File = File(downloadsDir, DownloadPaths.sanitizeFileName(displayName))
        override fun resolveTempPartFile(displayName: String, jobId: String): File =
            File(downloadsDir, ".${DownloadPaths.sanitizeFileName(displayName)}.$jobId.zerogram.part")
        override fun ensureWritableDownloadsDir(): String? {
            downloadsDir.mkdirs()
            return null
        }
        override fun getAvailableBytes(dir: File): Long = 10L * 1024 * 1024 * 1024
        override fun getCacheDir(): File = cacheDir
        override fun getTdlibFilesDir(): File = tdlibDir
        override fun notifyMediaScanner(file: File, mimeType: String) {}
    }

    private class FakeTelegramRepository : ITelegramRepository {
        val authState = MutableStateFlow(TelegramAuthState.READY)
        val connectionState = MutableStateFlow(TelegramConnectionState.CONNECTED)
        val remoteFiles = ConcurrentHashMap<String, File>()
        val refreshedByMessage = ConcurrentHashMap<Long, RefreshedTelegramFile>()
        val refreshedByFallbackRemote = ConcurrentHashMap<String, RefreshedTelegramFile>()
        val downloadGates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val failOnceWithRateLimit = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        override fun observeAuthState(): Flow<TelegramAuthState> = authState
        override fun observeConnectionState(): Flow<TelegramConnectionState> = connectionState
        override suspend fun warmUp() {}
        override suspend fun initializeTdlib(apiId: Int, apiHash: String) = AppResult.Success(Unit)
        override suspend fun sendPhoneNumber(phoneNumber: String) = AppResult.Success(Unit)
        override suspend fun checkAuthenticationCode(code: String) = AppResult.Success(Unit)
        override suspend fun checkAuthenticationPassword(password: String) = AppResult.Success(Unit)
        override suspend fun logOut() = AppResult.Success(Unit)
        override suspend fun getCurrentUser() = AppResult.Success(TelegramUser(1L, "Test", "", "", false))
        override suspend fun getOwnedChannels() = AppResult.Success(emptyList<TelegramChannel>())
        override suspend fun createPrivateChannel(title: String) = AppResult.Success(TelegramChannel(999L, title, 1))
        override suspend fun validateChannel(chatId: Long) = AppResult.Success(true)
        override fun uploadDocument(localPath: String, storageChatId: Long, caption: String?): Flow<UploadEvent> = flowOf()

        override fun downloadDocument(
            telegramFileId: String,
            offset: Long,
            priority: Int,
            chatId: Long?,
            messageId: Long?
        ): Flow<DownloadEvent> = flow {
            downloadGates[telegramFileId]?.await()
            if (failOnceWithRateLimit.remove(telegramFileId)) {
                emit(DownloadEvent.Failed(AppError.RateLimitError("FLOOD_WAIT", 1)))
                return@flow
            }
            val file = remoteFiles[telegramFileId]
            if (file == null) {
                val err = if (refreshedByFallbackRemote.containsKey(telegramFileId)) {
                    AppError.NetworkError("Download failed (400): Can't download file: have no valid file reference", isRetryable = true)
                } else {
                    AppError.FileNotFoundError("Missing remote file $telegramFileId", isMissingRemotely = true)
                }
                emit(DownloadEvent.Failed(err))
                return@flow
            }
            val len = file.length()
            emit(DownloadEvent.Progress(len / 2, len))
            delay(15)
            emit(DownloadEvent.Progress(len, len))
            emit(DownloadEvent.Completed(file.absolutePath))
        }

        override suspend fun refreshFileFromMessage(
            chatId: Long,
            messageId: Long?,
            fallbackRemoteFileId: String?
        ): AppResult<RefreshedTelegramFile> {
            val refreshed = (messageId?.let { refreshedByMessage[it] })
                ?: (fallbackRemoteFileId?.let { refreshedByFallbackRemote[it] })
            return if (refreshed != null) {
                AppResult.Success(refreshed)
            } else {
                AppResult.Failure(AppError.FileNotFoundError("Message missing", isMissingRemotely = true))
            }
        }

        override suspend fun getFileDownloadedPrefixSize(telegramFileId: String, offset: Long) = AppResult.Success(0L)
        override suspend fun getLocalFilePath(telegramFileId: String): String? = remoteFiles[telegramFileId]?.absolutePath
        override suspend fun deleteLocalFile(telegramFileId: String) = AppResult.Success(Unit)
        override suspend fun optimizeStorage() = AppResult.Success(Unit)
        override suspend fun deleteMessages(chatId: Long, messageIds: List<Long>) = AppResult.Success(Unit)
        override suspend fun searchMessages(chatId: Long, query: String, limit: Int, onlyDocuments: Boolean) =
            AppResult.Success(emptyList<TelegramMessage>())
        override suspend fun getChatHistory(chatId: Long, fromMessageId: Long, limit: Int) =
            AppResult.Success(emptyList<TelegramMessage>())
    }

    private class FakeTransferJobDao : TransferJobDao {
        private val jobs = MutableStateFlow<Map<String, TransferJobEntity>>(emptyMap())

        override fun getJobsByStatus(status: String): Flow<List<TransferJobEntity>> =
            jobs.map { m -> m.values.filter { it.status == status } }

        override fun observeJobsByType(type: String): Flow<List<TransferJobEntity>> =
            jobs.map { m -> m.values.filter { it.type == type }.sortedBy { it.createdAt } }

        override fun observeJobsWithFilesByType(type: String): Flow<List<TransferJobWithFile>> = flowOf(emptyList())

        override suspend fun getNextPendingJob(type: String): TransferJobEntity? =
            getNextPendingJobs(type, 1).firstOrNull()

        override suspend fun getNextPendingJobs(type: String, limit: Int): List<TransferJobEntity> =
            jobs.value.values.filter { it.type == type && it.status == "queued" }.sortedBy { it.createdAt }.take(limit)

        override fun observePendingOrActiveJobsCount(): Flow<Int> =
            jobs.map { m -> m.values.count { it.status in setOf("queued", "downloading", "uploading") } }

        override suspend fun getPendingOrActiveJobsCount(): Int =
            jobs.value.values.count { it.status in setOf("queued", "downloading", "uploading") }

        override suspend fun getActiveJobs(type: String): List<TransferJobEntity> =
            jobs.value.values.filter { it.type == type && (it.status == "uploading" || it.status == "downloading") }

        override suspend fun updateJobStatus(id: String, status: String, updatedAt: Long) {
            synchronized(this) {
                val cur = jobs.value[id] ?: return
                jobs.value = jobs.value + (id to cur.copy(status = status, updatedAt = updatedAt))
            }
        }

        override suspend fun updateJobProgressIfActive(id: String, progressBytes: Long, totalBytes: Long, updatedAt: Long) {
            synchronized(this) {
                val cur = jobs.value[id] ?: return
                if (cur.status == "downloading" || cur.status == "uploading") {
                    jobs.value = jobs.value + (id to cur.copy(progressBytes = progressBytes, totalBytes = totalBytes, updatedAt = updatedAt))
                }
            }
        }

        override suspend fun updateJobRetryState(id: String, retryCount: Int, lastError: String?, updatedAt: Long) {
            synchronized(this) {
                val cur = jobs.value[id] ?: return
                if (cur.status == "downloading" || cur.status == "uploading") {
                    jobs.value = jobs.value + (id to cur.copy(retryCount = retryCount, lastError = lastError, updatedAt = updatedAt))
                }
            }
        }

        override suspend fun markJobCompleted(id: String, totalBytes: Long, updatedAt: Long) {
            synchronized(this) {
                val cur = jobs.value[id] ?: return
                jobs.value = jobs.value + (id to cur.copy(status = "completed", progressBytes = totalBytes, totalBytes = totalBytes, lastError = null, updatedAt = updatedAt))
            }
        }

        override suspend fun markJobFailed(id: String, retryCount: Int, lastError: String?, updatedAt: Long) {
            synchronized(this) {
                val cur = jobs.value[id] ?: return
                jobs.value = jobs.value + (id to cur.copy(status = "failed", retryCount = retryCount, lastError = lastError, updatedAt = updatedAt))
            }
        }

        override suspend fun resetJobForDownload(id: String, totalBytes: Long, updatedAt: Long) {
            synchronized(this) {
                val cur = jobs.value[id] ?: return
                jobs.value = jobs.value + (id to cur.copy(status = "queued", progressBytes = 0L, totalBytes = totalBytes, retryCount = 0, lastError = null, updatedAt = updatedAt))
            }
        }

        override suspend fun requeueJob(id: String, updatedAt: Long) {
            updateJobStatus(id, "queued", updatedAt)
        }

        override suspend fun requeueJobs(ids: List<String>, updatedAt: Long) {
            updateJobStatuses(ids, "queued", updatedAt)
        }

        override suspend fun requeueJobsByTypeAndStatuses(type: String, currentStatuses: List<String>, updatedAt: Long) {
            updateJobsStatusByTypeAndCurrentStatuses(type, "queued", currentStatuses, updatedAt)
        }

        override suspend fun updateJobStatuses(ids: List<String>, status: String, updatedAt: Long) {
            synchronized(this) {
                val next = jobs.value.toMutableMap()
                ids.forEach { id -> next[id]?.let { next[id] = it.copy(status = status, updatedAt = updatedAt) } }
                jobs.value = next
            }
        }

        override suspend fun updateJobsStatusByTypeAndCurrentStatuses(type: String, targetStatus: String, currentStatuses: List<String>, updatedAt: Long) {
            synchronized(this) {
                val next = jobs.value.toMutableMap()
                next.values.filter { it.type == type && it.status in currentStatuses }.forEach {
                    next[it.id] = it.copy(status = targetStatus, updatedAt = updatedAt)
                }
                jobs.value = next
            }
        }

        override suspend fun getJobsByTypeAndStatuses(type: String, statuses: List<String>): List<TransferJobEntity> =
            jobs.value.values.filter { it.type == type && it.status in statuses }

        override suspend fun getJobById(id: String): TransferJobEntity? = jobs.value[id]

        override suspend fun deleteJobs(ids: List<String>) {
            synchronized(this) { jobs.value = jobs.value - ids.toSet() }
        }

        override suspend fun deleteJobsByTypeAndStatuses(type: String, statuses: List<String>) {
            synchronized(this) {
                val removeIds = jobs.value.values.filter { it.type == type && it.status in statuses }.map { it.id }.toSet()
                jobs.value = jobs.value - removeIds
            }
        }

        override suspend fun getJobByFileIdAndType(fileId: String, type: String): TransferJobEntity? =
            jobs.value.values.firstOrNull { it.fileId == fileId && it.type == type }

        override suspend fun insertJob(job: TransferJobEntity) {
            synchronized(this) { jobs.value = jobs.value + (job.id to job) }
        }

        override suspend fun insertJobs(jobs: List<TransferJobEntity>) {
            synchronized(this) { this.jobs.value = this.jobs.value + jobs.associateBy { it.id } }
        }

        override suspend fun updateJob(job: TransferJobEntity) {
            synchronized(this) { jobs.value = jobs.value + (job.id to job) }
        }

        override suspend fun deleteJob(id: String) {
            synchronized(this) { jobs.value = jobs.value - id }
        }
    }

    private class FakeFileDao : FileDao {
        private val files = ConcurrentHashMap<String, FileEntity>()
        override fun getHomeStats(): Flow<HomeStats> = flowOf(HomeStats(0, 0, 0, 0, 0, 0, 0L))
        override fun getFilesByCategory(category: String): Flow<List<FileSummary>> = flowOf(emptyList())
        override fun getFilesByFolderId(folderId: String?): Flow<List<FileEntity>> = flowOf(emptyList())
        override suspend fun getFilesByFolderIdOnce(folderId: String?): List<FileEntity> = emptyList()
        override suspend fun getFileById(id: String): FileEntity? = files[id]
        override suspend fun insertFile(file: FileEntity) { files[file.id] = file }
        override suspend fun insertFiles(files: List<FileEntity>) { files.forEach { this.files[it.id] = it } }
        override suspend fun updateFile(file: FileEntity) { files[file.id] = file }
        override suspend fun updateTelegramFileId(id: String, telegramFileId: String, updatedAt: Long) {
            files[id]?.let { files[id] = it.copy(telegramFileId = telegramFileId, updatedAt = updatedAt) }
        }
        override suspend fun updateTelegramFileReference(id: String, telegramMessageId: Long, telegramFileId: String, updatedAt: Long) {
            files[id]?.let {
                files[id] = it.copy(telegramMessageId = telegramMessageId, telegramFileId = telegramFileId, updatedAt = updatedAt)
            }
        }
        override suspend fun deleteFile(id: String) { files.remove(id) }
        override suspend fun moveFiles(fileIds: List<String>, targetFolderId: String?) {}
        override suspend fun moveFilesToTrash(fileIds: List<String>, timestamp: Long) {}
        override fun getDeletedFiles(): Flow<List<FileEntity>> = flowOf(emptyList())
        override fun getDeletedFilesStats(): Flow<DeletedStats> = flowOf(DeletedStats(0, 0L))
        override suspend fun deleteFilesPermanently(fileIds: List<String>) {}
        override suspend fun recoverFiles(fileIds: List<String>) {}
        override fun searchFiles(query: String): Flow<List<FileSummary>> = flowOf(emptyList())
    }

    private class FakeVaultConfigDao(private var config: VaultConfigEntity?) : VaultConfigDao {
        override fun getVaultConfigFlow(): Flow<VaultConfigEntity?> = flowOf(config)
        override suspend fun getVaultConfig(): VaultConfigEntity? = config
        override suspend fun insertOrUpdateConfig(config: VaultConfigEntity) { this.config = config }
    }
}
