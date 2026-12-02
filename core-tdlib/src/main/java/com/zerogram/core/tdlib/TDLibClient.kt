package com.zerogram.core.tdlib

import android.content.Context
import android.os.Build
import com.zerogram.core.logging.SecureLogger
import com.zerogram.domain.model.AppError
import com.zerogram.domain.model.AppResult
import com.zerogram.domain.repository.DownloadEvent
import com.zerogram.domain.repository.ITelegramRepository
import com.zerogram.domain.repository.RefreshedTelegramFile
import com.zerogram.domain.repository.TelegramAuthState
import com.zerogram.domain.repository.TelegramChannel
import com.zerogram.domain.repository.TelegramConnectionState
import com.zerogram.domain.repository.TelegramMessage
import com.zerogram.domain.repository.TelegramUser
import com.zerogram.domain.repository.UploadEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TDLib client implementation of [ITelegramRepository].
 * Wraps the TDLib JNI interface (libtdjni.so) for all Telegram operations.
 *
 * SECURITY: This class must NEVER log phone numbers, OTP codes, 2FA passwords,
 * API hashes, or any user-specific metadata. (FR-1.8, NFR-1.3)
 */
@Singleton
class TDLibClient @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ITelegramRepository, Client.ResultHandler {

    companion object {
        private var isLibraryLoaded = false
        private const val DOWNLOAD_STALL_TIMEOUT_MS = 45_000L
        private const val DOWNLOAD_POLL_INTERVAL_MS = 5_000L
        
        fun loadLibrary() {
            if (isLibraryLoaded) return
            try {
                System.loadLibrary("tdjni")
                SecureLogger.d("TDLibClient", "libtdjni.so loaded successfully")
                isLibraryLoaded = true
            } catch (e: UnsatisfiedLinkError) {
                SecureLogger.e("TDLibClient", "Failed to load libtdjni.so — TDLib unavailable")
            }
        }
    }

    private val _authState = MutableStateFlow(TelegramAuthState.LOADING)
    private val _connectionState = MutableStateFlow(TelegramConnectionState.CONNECTING)

    /** Broadcasts TDLib UpdateFile events to active upload collectors without dropping newest updates. */
    private val _fileUpdates = MutableSharedFlow<TdApi.UpdateFile>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val fileUpdates = _fileUpdates.asSharedFlow()

    /** Lossless per-file update channels keyed by TDLib local file ID so downloads never miss completion. */
    private val perFileUpdateChannels = ConcurrentHashMap<Int, CopyOnWriteArrayList<Channel<TdApi.UpdateFile>>>()

    /** Lossless per-chat send-status channels so uploads resolve the final server message ID. */
    private val perChatSendChannels = ConcurrentHashMap<Long, CopyOnWriteArrayList<Channel<TdApi.Update>>>()

    private val client: Client by lazy {
        loadLibrary()
        Client.create(this, null, null)
    }

    override suspend fun warmUp() {
        withContext(Dispatchers.IO) {
            loadLibrary()
            try {
                Client.execute(TdApi.SetLogVerbosityLevel(1))
            } catch (e: Exception) {
                SecureLogger.e("TDLibClient", "Failed to set TDLib log verbosity: ${e.message}")
            }
            client.send(TdApi.GetOption("version")) { }
        }
    }

    override fun observeAuthState(): Flow<TelegramAuthState> = _authState.asStateFlow()
    override fun observeConnectionState(): Flow<TelegramConnectionState> = _connectionState.asStateFlow()

    override fun onResult(result: TdApi.Object?) {
        when (result) {
            is TdApi.UpdateAuthorizationState -> handleAuthorizationState(result.authorizationState)
            is TdApi.UpdateConnectionState -> handleConnectionState(result.state)
            is TdApi.UpdateFile -> {
                perFileUpdateChannels[result.file.id]?.forEach { channel ->
                    channel.trySend(result)
                }
                _fileUpdates.tryEmit(result)
            }
            is TdApi.UpdateMessageSendSucceeded -> dispatchSendUpdate(result.message.chatId, result)
            is TdApi.UpdateMessageSendFailed -> dispatchSendUpdate(result.message.chatId, result)
        }
    }

    private fun handleAuthorizationState(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> _authState.value = TelegramAuthState.WAIT_TDLIB_PARAMETERS
            is TdApi.AuthorizationStateWaitPhoneNumber -> _authState.value = TelegramAuthState.WAIT_PHONE_NUMBER
            is TdApi.AuthorizationStateWaitCode -> _authState.value = TelegramAuthState.WAIT_CODE
            is TdApi.AuthorizationStateWaitPassword -> _authState.value = TelegramAuthState.WAIT_PASSWORD
            is TdApi.AuthorizationStateReady -> _authState.value = TelegramAuthState.READY
            is TdApi.AuthorizationStateLoggingOut -> _authState.value = TelegramAuthState.LOGGING_OUT
            is TdApi.AuthorizationStateClosed -> _authState.value = TelegramAuthState.CLOSED
            else -> _authState.value = TelegramAuthState.LOADING
        }
    }

    private fun handleConnectionState(state: TdApi.ConnectionState) {
        when (state) {
            is TdApi.ConnectionStateConnecting -> _connectionState.value = TelegramConnectionState.CONNECTING
            is TdApi.ConnectionStateReady -> _connectionState.value = TelegramConnectionState.CONNECTED
            is TdApi.ConnectionStateUpdating -> _connectionState.value = TelegramConnectionState.UPDATING
            is TdApi.ConnectionStateWaitingForNetwork -> _connectionState.value = TelegramConnectionState.WAITING_FOR_NETWORK
            is TdApi.ConnectionStateConnectingToProxy -> _connectionState.value = TelegramConnectionState.CONNECTING_TO_PROXY
            else -> _connectionState.value = TelegramConnectionState.CONNECTING
        }
    }

    // --- Auth ---

    override suspend fun initializeTdlib(apiId: Int, apiHash: String): AppResult<Unit> {
        val databaseDir = File(context.filesDir, "tdlib")
        val filesDir = File(context.filesDir, "tdlib_files")
        databaseDir.mkdirs()
        filesDir.mkdirs()

        val parameters = TdApi.SetTdlibParameters()
        parameters.useTestDc = false
        parameters.databaseDirectory = databaseDir.absolutePath
        parameters.filesDirectory = filesDir.absolutePath
        parameters.useFileDatabase = true
        parameters.useChatInfoDatabase = true
        parameters.useMessageDatabase = true
        parameters.useSecretChats = false
        parameters.apiId = apiId
        parameters.apiHash = apiHash
        parameters.systemLanguageCode = "en"
        parameters.deviceModel = "Android"
        parameters.systemVersion = Build.VERSION.RELEASE
        parameters.applicationVersion = "1.0"

        return when (val result = client.sendSuspend<TdApi.Ok>(parameters)) {
            is AppResult.Success -> AppResult.Success(Unit)
            is AppResult.Failure -> {
                // If TDLib is already initialized, it replies with 400 "Unexpected setTdlibParameters".
                // We can safely ignore this error and consider it a success.
                if (result.error.message.contains("setTdlibParameters", ignoreCase = true)) {
                    AppResult.Success(Unit)
                } else {
                    result
                }
            }
        }
    }

    override suspend fun sendPhoneNumber(phoneNumber: String): AppResult<Unit> {
        val request = TdApi.SetAuthenticationPhoneNumber().apply {
            this.phoneNumber = phoneNumber
        }
        return client.sendSuspend<TdApi.Ok>(request).map { Unit }
    }

    override suspend fun checkAuthenticationCode(code: String): AppResult<Unit> {
        val request = TdApi.CheckAuthenticationCode().apply {
            this.code = code
        }
        return client.sendSuspend<TdApi.Ok>(request).map { Unit }
    }

    override suspend fun checkAuthenticationPassword(password: String): AppResult<Unit> {
        val request = TdApi.CheckAuthenticationPassword().apply {
            this.password = password
        }
        return client.sendSuspend<TdApi.Ok>(request).map { Unit }
    }

    override suspend fun logOut(): AppResult<Unit> {
        return client.sendSuspend<TdApi.Ok>(TdApi.LogOut()).map { Unit }
    }

    override suspend fun getCurrentUser(): AppResult<TelegramUser> {
        return client.sendSuspend<TdApi.User>(TdApi.GetMe()).map { user ->
            TelegramUser(
                id = user.id,
                firstName = user.firstName,
                lastName = user.lastName,
                phoneNumber = user.phoneNumber ?: "",
                isPremium = user.isPremium
            )
        }
    }

    // --- Channel management ---

    override suspend fun getOwnedChannels(): AppResult<List<TelegramChannel>> = withContext(Dispatchers.IO) {
        val getChats = TdApi.GetChats().apply {
            chatList = TdApi.ChatListMain()
            limit = 100
        }
        return@withContext client.sendSuspend<TdApi.Chats>(getChats).map { chats ->
            val ownedChannels = mutableListOf<TelegramChannel>()
            for (chatId in chats.chatIds) {
                val chatResult = client.sendSuspend<TdApi.Chat>(TdApi.GetChat().apply { this.chatId = chatId })
                if (chatResult is AppResult.Success) {
                    val chat = chatResult.data
                    val type = chat.type
                    if (type is TdApi.ChatTypeSupergroup) {
                        val supergroupResult = client.sendSuspend<TdApi.Supergroup>(TdApi.GetSupergroup().apply { supergroupId = type.supergroupId })
                        if (supergroupResult is AppResult.Success && supergroupResult.data.status is TdApi.ChatMemberStatusCreator) {
                            var photoPath: String? = null
                            val small = chat.photo?.small
                            if (small != null) {
                                if (small.local.isDownloadingCompleted && small.local.path.isNotEmpty() && File(small.local.path).exists()) {
                                    photoPath = small.local.path
                                } else {
                                    try {
                                        val dlRes = kotlinx.coroutines.withTimeoutOrNull(2500L) {
                                            client.sendSuspend<TdApi.File>(TdApi.DownloadFile(small.id, 1, 0, 0, true))
                                        }
                                        if (dlRes is AppResult.Success && dlRes.data.local.isDownloadingCompleted && File(dlRes.data.local.path).exists()) {
                                            photoPath = dlRes.data.local.path
                                        }
                                    } catch (ignored: Exception) {}
                                }
                            }
                            ownedChannels.add(TelegramChannel(chat.id, chat.title, supergroupResult.data.memberCount, photoPath))
                        }
                    }
                }
            }
            ownedChannels
        }
    }

    override suspend fun createPrivateChannel(title: String): AppResult<TelegramChannel> {
        val request = TdApi.CreateNewSupergroupChat().apply {
            this.title = title
            isChannel = true
            isForum = false
        }
        return client.sendSuspend<TdApi.Chat>(request).map { chat ->
            TelegramChannel(chat.id, chat.title, 0)
        }
    }

    override suspend fun validateChannel(chatId: Long): AppResult<Boolean> {
        val result = client.sendSuspend<TdApi.Chat>(TdApi.GetChat().apply { this.chatId = chatId })
        return when (result) {
            is AppResult.Success -> {
                val type = result.data.type
                if (type is TdApi.ChatTypeSupergroup) {
                    val supergroupResult = client.sendSuspend<TdApi.Supergroup>(TdApi.GetSupergroup().apply { supergroupId = type.supergroupId })
                    if (supergroupResult is AppResult.Success) {
                        AppResult.Success(supergroupResult.data.status is TdApi.ChatMemberStatusCreator)
                    } else {
                        AppResult.Success(false)
                    }
                } else {
                    AppResult.Success(false)
                }
            }
            is AppResult.Failure -> AppResult.Success(false)
        }
    }

    // --- File transfer ---

    private fun mapTdError(code: Int, message: String?, isUpload: Boolean = false): AppError {
        val msg = message.orEmpty()
        return when (code) {
            420 -> {
                val waitSeconds = Regex("""(\d+)""").find(msg)?.groupValues?.get(1)?.toIntOrNull() ?: 30
                AppError.RateLimitError("Rate limited by Telegram", waitSeconds)
            }
            404 -> {
                if (isUpload) {
                    AppError.NetworkError("Upload failed ($code): $msg", isRetryable = true)
                } else {
                    AppError.FileNotFoundError("Telegram file not found: $msg", isMissingRemotely = true)
                }
            }
            else -> {
                val prefix = if (isUpload) "Upload failed" else "Download failed"
                AppError.NetworkError("$prefix ($code): $msg", isRetryable = !(isUpload && code == 400))
            }
        }
    }

    override fun uploadDocument(localPath: String, storageChatId: Long, caption: String?): Flow<UploadEvent> = callbackFlow {
        val document = TdApi.InputMessageDocument().apply {
            this.document = TdApi.InputDocument(TdApi.InputFileLocal(localPath), null, false)
            if (caption != null) {
                this.caption = TdApi.FormattedText(caption, emptyArray<TdApi.TextEntity>())
            }
        }
        val request = TdApi.SendMessage().apply {
            chatId = storageChatId
            inputMessageContent = document
        }

        val trackedFileId = AtomicReference<Int?>(null)
        val pendingMessageId = AtomicReference<Long?>(null)
        val confirmedMessageId = AtomicReference<Long?>(null)
        val awaitingSendConfirmation = AtomicBoolean(true)
        val completed = AtomicBoolean(false)

        val sendChannel = Channel<TdApi.Update>(Channel.UNLIMITED)
        registerPerChatSendListener(storageChatId, sendChannel)

        fun completeUpload(messageId: Long, remoteFileId: String) {
            if (completed.compareAndSet(false, true)) {
                trySend(UploadEvent.Completed(messageId = messageId, remoteFileId = remoteFileId))
                close()
            }
        }

        fun failUpload(error: AppError) {
            if (completed.compareAndSet(false, true)) {
                trySend(UploadEvent.Failed(error))
                close()
            }
        }

        // Collect file update events and send-confirmation updates before issuing SendMessage
        // so fast/deduplicated uploads or immediate confirmations are never dropped.
        val subscribed = CompletableDeferred<Unit>()
        val fileUpdateJob = launch {
            var lastEmitTime = 0L
            _fileUpdates.asSharedFlow()
                .onSubscription { subscribed.complete(Unit) }
                .collect { update ->
                    val file = update.file
                    val targetId = trackedFileId.get() ?: return@collect
                    if (file.id != targetId) return@collect

                    val totalSize = maxOf(file.size, file.expectedSize, 0L)
                    if (totalSize > 0) {
                        val now = System.currentTimeMillis()
                        val uploaded = if (file.remote.isUploadingCompleted) totalSize else file.remote.uploadedSize
                        if (file.remote.isUploadingCompleted || now - lastEmitTime >= 300) {
                            trySend(UploadEvent.Progress(uploadedBytes = uploaded, totalBytes = totalSize))
                            lastEmitTime = now
                        }
                    }

                    // Only emit Completed early if the message is no longer pending server confirmation;
                    // otherwise wait for UpdateMessageSendSucceeded so we persist the real server messageId.
                    if (!awaitingSendConfirmation.get() && file.remote.isUploadingCompleted && file.remote.id.isNotBlank()) {
                        val msgId = confirmedMessageId.get() ?: pendingMessageId.get()
                        if (msgId != null) {
                            completeUpload(msgId, file.remote.id)
                        }
                    }
                }
        }
        subscribed.await()

        val sendStartResult = CompletableDeferred<TdApi.Object?>()
        client.send(request) { result ->
            sendStartResult.complete(result)
        }

        val sendUpdateJob = launch {
            when (val result = sendStartResult.await()) {
                is TdApi.Message -> {
                    pendingMessageId.set(result.id)
                    val content = result.content
                    val docFile = (content as? TdApi.MessageDocument)?.document?.document
                    if (docFile != null) {
                        trackedFileId.set(docFile.id)
                    }
                    if (result.sendingState == null) {
                        confirmedMessageId.set(result.id)
                        awaitingSendConfirmation.set(false)
                        if (docFile != null && docFile.remote.isUploadingCompleted && docFile.remote.id.isNotBlank()) {
                            completeUpload(result.id, docFile.remote.id)
                            return@launch
                        }
                    }
                    val targetMsgId = result.id
                    for (update in sendChannel) {
                        when (update) {
                            is TdApi.UpdateMessageSendSucceeded -> {
                                if (update.oldMessageId != targetMsgId) continue
                                val msg = update.message
                                val doc = (msg.content as? TdApi.MessageDocument)?.document?.document
                                val remoteId = doc?.remote?.id.orEmpty()
                                confirmedMessageId.set(msg.id)
                                awaitingSendConfirmation.set(false)
                                if (remoteId.isNotBlank()) {
                                    completeUpload(msg.id, remoteId)
                                    break
                                }
                            }
                            is TdApi.UpdateMessageSendFailed -> {
                                if (update.oldMessageId != targetMsgId) continue
                                failUpload(mapTdError(update.error.code, update.error.message, isUpload = true))
                                break
                            }
                            else -> Unit
                        }
                    }
                }
                is TdApi.Error -> {
                    failUpload(mapTdError(result.code, result.message, isUpload = true))
                }
                else -> {
                    failUpload(AppError.NetworkError("Unexpected TDLib response for SendMessage", isRetryable = true))
                }
            }
        }

        awaitClose {
            fileUpdateJob.cancel()
            sendUpdateJob.cancel()
            unregisterPerChatSendListener(storageChatId, sendChannel)
            sendChannel.close()
            val msgId = confirmedMessageId.get() ?: pendingMessageId.get()
            if (msgId != null && !completed.get()) {
                client.send(TdApi.DeleteMessages(storageChatId, longArrayOf(msgId), true)) { }
            }
        }
    }

    private suspend fun findDocumentInChatByRemoteUniqueId(
        chatId: Long,
        remoteFileId: String
    ): RefreshedTelegramFile? {
        val remoteFileRes = client.sendSuspend<TdApi.File>(TdApi.GetRemoteFile(remoteFileId, null))
        val targetUniqueId = (remoteFileRes as? AppResult.Success)?.data?.remote?.uniqueId.orEmpty()
        if (targetUniqueId.isBlank()) return null

        client.sendSuspend<TdApi.Chat>(TdApi.GetChat().apply { this.chatId = chatId })

        var fromMessageId = 0L
        repeat(25) {
            val historyRes = client.sendSuspend<TdApi.Messages>(
                TdApi.GetChatHistory().apply {
                    this.chatId = chatId
                    this.fromMessageId = fromMessageId
                    this.offset = 0
                    this.limit = 100
                    this.onlyLocal = false
                }
            )
            val messages = (historyRes as? AppResult.Success)?.data?.messages ?: return null
            if (messages.isEmpty()) return null
            for (msg in messages) {
                val doc = (msg.content as? TdApi.MessageDocument)?.document?.document ?: continue
                if (doc.remote.uniqueId == targetUniqueId) {
                    val total = maxOf(doc.size, doc.expectedSize, 0L)
                    return RefreshedTelegramFile(
                        localFileId = doc.id,
                        remoteFileId = doc.remote.id,
                        sizeBytes = total,
                        messageId = msg.id
                    )
                }
            }
            val oldestId = messages.last().id
            if (oldestId == fromMessageId) return null
            fromMessageId = oldestId
        }
        return null
    }

    override suspend fun refreshFileFromMessage(
        chatId: Long,
        messageId: Long?,
        fallbackRemoteFileId: String?
    ): AppResult<RefreshedTelegramFile> =
        withContext(Dispatchers.IO) {
            var notFoundError: AppError.FileNotFoundError? = null

            if (messageId != null) {
                var messageRes = client.sendSuspend<TdApi.Message>(
                    TdApi.GetMessage().apply {
                        this.chatId = chatId
                        this.messageId = messageId
                    }
                )
                if (messageRes is AppResult.Failure) {
                    // Ensure the chat is loaded in TDLib before retrying GetMessage (important on fresh sessions)
                    client.sendSuspend<TdApi.Chat>(TdApi.GetChat().apply { this.chatId = chatId })
                    messageRes = client.sendSuspend<TdApi.Message>(
                        TdApi.GetMessage().apply {
                            this.chatId = chatId
                            this.messageId = messageId
                        }
                    )
                }

                when (messageRes) {
                    is AppResult.Success -> {
                        val content = messageRes.data.content
                        return@withContext if (content is TdApi.MessageDocument) {
                            val doc = content.document.document
                            val total = maxOf(doc.size, doc.expectedSize, 0L)
                            AppResult.Success(
                                RefreshedTelegramFile(
                                    localFileId = doc.id,
                                    remoteFileId = doc.remote.id,
                                    sizeBytes = total,
                                    messageId = messageRes.data.id
                                )
                            )
                        } else {
                            AppResult.Failure(
                                AppError.FileNotFoundError(
                                    "Telegram message does not contain a document",
                                    isMissingRemotely = true
                                )
                            )
                        }
                    }
                    is AppResult.Failure -> {
                        val msg = messageRes.error.message
                        if (msg.contains("404") || msg.contains("Not Found", ignoreCase = true)) {
                            notFoundError = AppError.FileNotFoundError(
                                "File message was deleted or is missing from the storage channel",
                                isMissingRemotely = true
                            )
                        } else if (fallbackRemoteFileId.isNullOrBlank()) {
                            return@withContext messageRes
                        }
                    }
                }
            }

            if (!fallbackRemoteFileId.isNullOrBlank()) {
                val recovered = findDocumentInChatByRemoteUniqueId(chatId, fallbackRemoteFileId)
                if (recovered != null) {
                    return@withContext AppResult.Success(recovered)
                }
            }

            AppResult.Failure(
                notFoundError ?: AppError.FileNotFoundError(
                    "File message was deleted or is missing from the storage channel",
                    isMissingRemotely = true
                )
            )
        }

    private fun registerPerFileListener(fileId: Int, channel: Channel<TdApi.UpdateFile>) {
        val list = perFileUpdateChannels.computeIfAbsent(fileId) { CopyOnWriteArrayList() }
        list.add(channel)
    }

    private fun unregisterPerFileListener(fileId: Int, channel: Channel<TdApi.UpdateFile>) {
        val list = perFileUpdateChannels[fileId] ?: return
        list.remove(channel)
        if (list.isEmpty()) {
            perFileUpdateChannels.remove(fileId, list)
        }
    }

    private fun registerPerChatSendListener(chatId: Long, channel: Channel<TdApi.Update>) {
        val list = perChatSendChannels.computeIfAbsent(chatId) { CopyOnWriteArrayList() }
        list.add(channel)
    }

    private fun unregisterPerChatSendListener(chatId: Long, channel: Channel<TdApi.Update>) {
        val list = perChatSendChannels[chatId] ?: return
        list.remove(channel)
        if (list.isEmpty()) {
            perChatSendChannels.remove(chatId, list)
        }
    }

    private fun dispatchSendUpdate(chatId: Long, update: TdApi.Update) {
        perChatSendChannels[chatId]?.forEach { channel ->
            channel.trySend(update)
        }
    }

    private fun isValidLocalFile(path: String?): Boolean {
        if (path.isNullOrEmpty()) return false
        val file = File(path)
        return file.exists() && file.isFile && file.length() > 0L
    }

    override fun downloadDocument(
        telegramFileId: String,
        offset: Long,
        priority: Int,
        chatId: Long?,
        messageId: Long?
    ): Flow<DownloadEvent> = callbackFlow {
        val effectivePriority = priority.coerceIn(1, 32)
        var resolvedFile: TdApi.File? = null
        var activeRemoteId = telegramFileId

        if (telegramFileId.isNotBlank()) {
            val remoteFileRes = client.sendSuspend<TdApi.File>(
                TdApi.GetRemoteFile().apply {
                    this.remoteFileId = telegramFileId
                    this.fileType = null
                }
            )
            if (remoteFileRes is AppResult.Success) {
                resolvedFile = remoteFileRes.data
            }
        }

        if (resolvedFile != null && resolvedFile.local.isDownloadingCompleted && isValidLocalFile(resolvedFile.local.path)) {
            trySend(DownloadEvent.Completed(resolvedFile.local.path))
            close()
            return@callbackFlow
        }

        // If GetRemoteFile failed or TDLib says the file isn't downloadable, refresh via the source message.
        if ((resolvedFile == null || !resolvedFile.local.canBeDownloaded) && chatId != null && (messageId != null || telegramFileId.isNotBlank())) {
            when (val refreshed = refreshFileFromMessage(chatId, messageId, telegramFileId)) {
                is AppResult.Success -> {
                    val ref = refreshed.data
                    activeRemoteId = ref.remoteFileId
                    trySend(DownloadEvent.RemoteFileRefreshed(ref.remoteFileId, ref.sizeBytes, ref.messageId))
                    val getFileRes = client.sendSuspend<TdApi.File>(TdApi.GetFile(ref.localFileId))
                    if (getFileRes is AppResult.Success) {
                        resolvedFile = getFileRes.data
                    }
                }
                is AppResult.Failure -> {
                    if (resolvedFile == null) {
                        trySend(DownloadEvent.Failed(refreshed.error))
                        close()
                        return@callbackFlow
                    }
                }
            }
        } else if (resolvedFile != null && chatId != null && messageId != null) {
            // Opportunistically load the source message so TDLib attaches FileSourceMessage
            // for automatic FILE_REFERENCE_EXPIRED repair during DownloadFile.
            var msgRes = client.sendSuspend<TdApi.Message>(TdApi.GetMessage(chatId, messageId))
            if (msgRes is AppResult.Failure) {
                client.sendSuspend<TdApi.Chat>(TdApi.GetChat().apply { this.chatId = chatId })
                msgRes = client.sendSuspend<TdApi.Message>(TdApi.GetMessage(chatId, messageId))
            }
            if (msgRes is AppResult.Success) {
                val content = msgRes.data.content
                if (content is TdApi.MessageDocument) {
                    val doc = content.document.document
                    if (doc.remote.id.isNotBlank() && doc.remote.id != activeRemoteId) {
                        activeRemoteId = doc.remote.id
                        val total = maxOf(doc.size, doc.expectedSize, 0L)
                        trySend(DownloadEvent.RemoteFileRefreshed(doc.remote.id, total, msgRes.data.id))
                    }
                    resolvedFile = doc
                }
            }
        }

        var initialFile = resolvedFile
        if (initialFile == null) {
            trySend(DownloadEvent.Failed(AppError.FileNotFoundError("Could not resolve Telegram file ID", isMissingRemotely = false)))
            close()
            return@callbackFlow
        }

        // Handle stale local-completed metadata pointing to a deleted file on disk.
        if (initialFile.local.isDownloadingCompleted) {
            if (isValidLocalFile(initialFile.local.path)) {
                trySend(DownloadEvent.Completed(initialFile.local.path))
                close()
                return@callbackFlow
            } else {
                client.sendSuspend<TdApi.Ok>(TdApi.DeleteFile(initialFile.id))
                val reResolved = if (activeRemoteId.isNotBlank()) {
                    client.sendSuspend<TdApi.File>(TdApi.GetRemoteFile(activeRemoteId, null))
                } else {
                    AppResult.Failure(AppError.UnknownError("Empty remoteFileId"))
                }
                if (reResolved is AppResult.Success) {
                    initialFile = reResolved.data
                } else if (chatId != null && (messageId != null || telegramFileId.isNotBlank())) {
                    val refreshed = refreshFileFromMessage(chatId, messageId, activeRemoteId.ifBlank { telegramFileId })
                    if (refreshed is AppResult.Success) {
                        activeRemoteId = refreshed.data.remoteFileId
                        trySend(DownloadEvent.RemoteFileRefreshed(refreshed.data.remoteFileId, refreshed.data.sizeBytes, refreshed.data.messageId))
                        val f = client.sendSuspend<TdApi.File>(TdApi.GetFile(refreshed.data.localFileId))
                        if (f is AppResult.Success) initialFile = f.data
                    }
                }
            }
        }

        val fileId = initialFile.id

        if (!initialFile.local.canBeDownloaded) {
            trySend(DownloadEvent.Failed(AppError.FileNotFoundError("File is no longer downloadable from Telegram", isMissingRemotely = true)))
            close()
            return@callbackFlow
        }

        // Only cancel if TDLib already thinks a previous transfer is active for this file,
        // so we reset a potentially stalled request before subscribing.
        if (initialFile.local.isDownloadingActive) {
            client.sendSuspend<TdApi.Ok>(TdApi.CancelDownloadFile(fileId, false))
        }

        val updateChannel = Channel<TdApi.UpdateFile>(Channel.UNLIMITED)
        registerPerFileListener(fileId, updateChannel)
        val completed = AtomicBoolean(false)
        val tdlibSettled = AtomicBoolean(false)

        val coordinatorJob = launch {
            val pollTicker = Channel<Unit>(Channel.CONFLATED)
            val tickerJob = launch {
                while (isActive) {
                    delay(DOWNLOAD_POLL_INTERVAL_MS)
                    pollTicker.trySend(Unit)
                }
            }

            try {
                // Re-check once after registering the channel in case completion raced ahead.
                val precheck = client.sendSuspend<TdApi.File>(TdApi.GetFile(fileId))
                if (precheck is AppResult.Success && precheck.data.local.isDownloadingCompleted) {
                    if (isValidLocalFile(precheck.data.local.path)) {
                        completed.set(true)
                        tdlibSettled.set(true)
                        trySend(DownloadEvent.Completed(precheck.data.local.path))
                        close()
                        return@launch
                    } else {
                        client.sendSuspend<TdApi.Ok>(TdApi.DeleteFile(fileId))
                    }
                }

                // Use synchronous = true so TDLib keeps this request open across internal startup,
                // chunk scheduling, and file-reference repairs, and surfaces the exact TdApi.Error
                // if the download actually fails. Progress continues streaming via updateChannel.
                val downloadResult = CompletableDeferred<TdApi.Object?>()
                val request = TdApi.DownloadFile().apply {
                    this.fileId = fileId
                    this.priority = effectivePriority
                    this.offset = offset
                    this.limit = 0
                    this.synchronous = true
                }
                client.send(request) { result ->
                    downloadResult.complete(result)
                }

                var lastEmitTime = 0L
                var maxDownloadedBytes = -1L
                var lastDataAdvanceMs = System.currentTimeMillis()
                var terminal = false

                fun handleActiveProgress(file: TdApi.File) {
                    val local = file.local
                    val totalBytes = maxOf(file.size, file.expectedSize, 0L)
                    val now = System.currentTimeMillis()
                    if (local.downloadedSize > maxDownloadedBytes) {
                        maxDownloadedBytes = local.downloadedSize
                        lastDataAdvanceMs = now
                    }
                    if (lastEmitTime == 0L || now - lastEmitTime >= 250L) {
                        trySend(DownloadEvent.Progress(local.downloadedSize, totalBytes))
                        lastEmitTime = now
                    }
                }

                while (isActive && !terminal) {
                    select<Unit> {
                        downloadResult.onAwait { result ->
                            tdlibSettled.set(true)
                            terminal = true
                            when (result) {
                                is TdApi.Error -> {
                                    SecureLogger.w("TDLibClient", "DownloadFile failed (${result.code}): ${result.message}")
                                    trySend(DownloadEvent.Failed(mapTdError(result.code, result.message)))
                                }
                                is TdApi.File -> {
                                    val local = result.local
                                    if (local.isDownloadingCompleted) {
                                        if (isValidLocalFile(local.path)) {
                                            completed.set(true)
                                            trySend(DownloadEvent.Completed(local.path))
                                        } else {
                                            client.sendSuspend<TdApi.Ok>(TdApi.DeleteFile(fileId))
                                            trySend(
                                                DownloadEvent.Failed(
                                                    AppError.NetworkError("Cached file missing on disk, retrying download", isRetryable = true)
                                                )
                                            )
                                        }
                                    } else {
                                        val err = if (!local.canBeDownloaded) {
                                            AppError.FileNotFoundError("File is no longer downloadable from Telegram", isMissingRemotely = true)
                                        } else {
                                            AppError.NetworkError("Telegram download stopped unexpectedly", isRetryable = true)
                                        }
                                        trySend(DownloadEvent.Failed(err))
                                    }
                                }
                                else -> {
                                    trySend(DownloadEvent.Failed(AppError.NetworkError("Unexpected TDLib response for DownloadFile", isRetryable = true)))
                                }
                            }
                        }

                        updateChannel.onReceive { update ->
                            val local = update.file.local
                            if (local.isDownloadingCompleted && isValidLocalFile(local.path)) {
                                completed.set(true)
                                tdlibSettled.set(true)
                                trySend(DownloadEvent.Completed(local.path))
                                terminal = true
                            } else if (local.isDownloadingActive) {
                                handleActiveProgress(update.file)
                            }
                        }

                        pollTicker.onReceive {
                            val polled = client.sendSuspend<TdApi.File>(TdApi.GetFile(fileId))
                            if (polled is AppResult.Success) {
                                val file = polled.data
                                if (file.local.isDownloadingCompleted && isValidLocalFile(file.local.path)) {
                                    completed.set(true)
                                    tdlibSettled.set(true)
                                    trySend(DownloadEvent.Completed(file.local.path))
                                    terminal = true
                                    return@onReceive
                                }
                                if (file.local.isDownloadingActive) {
                                    handleActiveProgress(file)
                                }
                            }

                            val conn = _connectionState.value
                            val auth = _authState.value
                            val isOnlineAndReady = auth == TelegramAuthState.READY &&
                                (conn == TelegramConnectionState.CONNECTED || conn == TelegramConnectionState.UPDATING)
                            if (isOnlineAndReady) {
                                val elapsedSinceAdvance = System.currentTimeMillis() - lastDataAdvanceMs
                                if (elapsedSinceAdvance > DOWNLOAD_STALL_TIMEOUT_MS) {
                                    trySend(
                                        DownloadEvent.Failed(
                                            AppError.NetworkError(
                                                "Download stalled (no progress for ${DOWNLOAD_STALL_TIMEOUT_MS / 1000}s)",
                                                isRetryable = true
                                            )
                                        )
                                    )
                                    terminal = true
                                }
                            } else {
                                // Pause stall timer while waiting for network or connection.
                                lastDataAdvanceMs = System.currentTimeMillis()
                            }
                        }
                    }
                }
            } finally {
                tickerJob.cancel()
                pollTicker.close()
                close()
            }
        }

        awaitClose {
            coordinatorJob.cancel()
            unregisterPerFileListener(fileId, updateChannel)
            updateChannel.close()
            if (!completed.get() && !tdlibSettled.get()) {
                client.send(TdApi.CancelDownloadFile(fileId, false)) { }
            }
        }
    }

    override suspend fun getFileDownloadedPrefixSize(telegramFileId: String, offset: Long): AppResult<Long> {
        val getRemoteReq = TdApi.GetRemoteFile().apply {
            this.remoteFileId = telegramFileId
            this.fileType = null
        }
        val remoteFileRes = client.sendSuspend<TdApi.File>(getRemoteReq)
        if (remoteFileRes is AppResult.Failure) {
            return AppResult.Failure(AppError.UnknownError("Failed to resolve remote file ID: ${remoteFileRes.error.message}"))
        }
        val fileId = (remoteFileRes as AppResult.Success).data.id

        val request = TdApi.GetFileDownloadedPrefixSize().apply {
            this.fileId = fileId
            this.offset = offset
        }
        return client.sendSuspend<TdApi.Count>(request).map { it.count.toLong() }
    }

    override suspend fun getLocalFilePath(telegramFileId: String): String? {
        val getRemoteReq = TdApi.GetRemoteFile().apply {
            this.remoteFileId = telegramFileId
            this.fileType = null
        }
        val remoteFileRes = client.sendSuspend<TdApi.File>(getRemoteReq)
        if (remoteFileRes is AppResult.Failure) return null
        val fileId = (remoteFileRes as AppResult.Success).data.id

        val request = TdApi.GetFile().apply {
            this.fileId = fileId
        }
        val result = client.sendSuspend<TdApi.File>(request)
        if (result is AppResult.Success) {
            val local = result.data.local
            if (local.isDownloadingCompleted && local.path.isNotEmpty() && File(local.path).exists()) {
                return local.path
            }
        }
        return null
    }

    override suspend fun deleteLocalFile(telegramFileId: String): AppResult<Unit> {
        val remoteId = telegramFileId

        val getRemoteReq = TdApi.GetRemoteFile().apply {
            this.remoteFileId = remoteId
            this.fileType = null
        }
        val remoteFileRes = client.sendSuspend<TdApi.File>(getRemoteReq)
        if (remoteFileRes is AppResult.Failure) {
            return AppResult.Failure(AppError.UnknownError("Failed to resolve remote file ID for cache eviction: ${remoteFileRes.error.message}"))
        }

        val localFileId = (remoteFileRes as AppResult.Success).data.id

        val request = TdApi.DeleteFile().apply {
            this.fileId = localFileId
        }
        return client.sendSuspend<TdApi.Ok>(request).map { Unit }
    }

    override suspend fun optimizeStorage(): AppResult<Unit> {
        val request = TdApi.OptimizeStorage().apply {
            size = 0
            ttl = 86400
            count = 0
            immunityDelay = 3600
            fileTypes = arrayOf(TdApi.FileTypeDocument())
        }
        return client.sendSuspend<TdApi.Ok>(request).map { Unit }
    }

    override suspend fun deleteMessages(chatId: Long, messageIds: List<Long>): AppResult<Unit> {
        val request = TdApi.DeleteMessages().apply {
            this.chatId = chatId
            this.messageIds = messageIds.toLongArray()
            revoke = true
        }
        return client.sendSuspend<TdApi.Ok>(request).map { Unit }
    }

    override suspend fun searchMessages(chatId: Long, query: String, limit: Int, onlyDocuments: Boolean): AppResult<List<TelegramMessage>> {
        val request = TdApi.SearchChatMessages().apply {
            this.chatId = chatId
            this.query = query
            this.limit = limit
            if (onlyDocuments) {
                this.filter = TdApi.SearchMessagesFilterDocument()
            }
        }
        return client.sendSuspend<TdApi.FoundChatMessages>(request).map { messages ->
            messages.messages.mapNotNull { it.toTelegramMessage() }
        }
    }

    override suspend fun getChatHistory(chatId: Long, fromMessageId: Long, limit: Int): AppResult<List<TelegramMessage>> {
        val request = TdApi.GetChatHistory().apply {
            this.chatId = chatId
            this.fromMessageId = fromMessageId
            this.limit = limit
        }
        return client.sendSuspend<TdApi.Messages>(request).map { messages ->
            messages.messages.mapNotNull { it.toTelegramMessage() }
        }
    }

    private fun TdApi.Message.toTelegramMessage(): TelegramMessage? {
        val content = this.content
        if (content !is TdApi.MessageDocument) return null
        return TelegramMessage(
            id = this.id,
            date = this.date,
            text = (content.caption?.text ?: ""),
            documentFileId = content.document.document.remote.id,
            documentFileName = content.document.fileName,
            documentSize = content.document.document.size.toLong()
        )
    }
}