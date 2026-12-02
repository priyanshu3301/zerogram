package com.zerogram.feature.transfers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zerogram.core.data.transfer.DownloadStorage
import com.zerogram.core.data.transfer.TransferEngine
import com.zerogram.core.data.transfer.TransferRuntimeInfo
import com.zerogram.data.local.ZerogramDatabase
import com.zerogram.data.local.dao.TransferJobWithFile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class TransfersViewModel @Inject constructor(
    private val database: ZerogramDatabase,
    private val transferEngine: TransferEngine,
    private val downloadStorage: DownloadStorage
) : ViewModel() {

    private val _uiEvents = MutableSharedFlow<String>()
    val uiEvents = _uiEvents.asSharedFlow()

    val runtimeInfo: StateFlow<Map<String, TransferRuntimeInfo>> = transferEngine.runtimeInfo

    private fun sortJobs(list: List<TransferJobWithFile>): List<TransferJobWithFile> {
        return list.sortedWith(
            compareBy<TransferJobWithFile> {
                when (it.job.status) {
                    "uploading", "downloading" -> 0
                    "queued", "paused" -> 1
                    else -> 2
                }
            }.thenByDescending { it.job.createdAt }
        )
    }

    val uploads: StateFlow<List<TransferJobWithFile>> = database.transferJobDao().observeJobsWithFilesByType("upload")
        .map { sortJobs(it) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val downloads: StateFlow<List<TransferJobWithFile>> = database.transferJobDao().observeJobsWithFilesByType("download")
        .map { sortJobs(it) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun pauseJob(jobId: String) {
        viewModelScope.launch {
            transferEngine.pauseJob(jobId)
        }
    }

    fun resumeJob(jobId: String) {
        viewModelScope.launch {
            transferEngine.resumeJob(jobId)
        }
    }

    fun retryJob(jobId: String) {
        resumeJob(jobId)
    }

    fun cancelJob(jobId: String) {
        viewModelScope.launch {
            transferEngine.cancelJob(jobId)
            _uiEvents.emit("Transfer canceled")
        }
    }

    fun pauseAll(type: String) {
        viewModelScope.launch {
            transferEngine.pauseAll(type)
            _uiEvents.emit("Paused all $type transfers")
        }
    }

    fun resumeAll(type: String) {
        viewModelScope.launch {
            transferEngine.resumeAll(type)
            _uiEvents.emit("Resumed all $type transfers")
        }
    }

    fun clearCompleted(type: String) {
        viewModelScope.launch {
            database.transferJobDao().deleteJobsByTypeAndStatuses(
                type = type,
                statuses = listOf("completed", "canceled")
            )
            _uiEvents.emit("Cleared completed transfers")
        }
    }

    fun pauseJobs(jobIds: Set<String>) {
        viewModelScope.launch {
            transferEngine.pauseJobs(jobIds)
            _uiEvents.emit("Paused ${jobIds.size} transfers")
        }
    }

    fun resumeJobs(jobIds: Set<String>) {
        viewModelScope.launch {
            transferEngine.resumeJobs(jobIds)
            _uiEvents.emit("Resumed ${jobIds.size} transfers")
        }
    }

    fun retryJobs(jobIds: Set<String>) {
        resumeJobs(jobIds)
    }

    fun cancelJobs(jobIds: Set<String>) {
        viewModelScope.launch {
            transferEngine.cancelJobs(jobIds)
            _uiEvents.emit("Canceled ${jobIds.size} transfers")
        }
    }

    fun removeJobs(jobIds: Set<String>, deleteFromVault: Boolean, deleteFromStorage: Boolean) {
        viewModelScope.launch {
            val result = transferEngine.removeJobs(jobIds, deleteFromVault, deleteFromStorage)
            if (result.filesDeletedCount > 0) {
                _uiEvents.emit("Removed ${result.removedCount} items and deleted ${result.filesDeletedCount} files.")
            } else {
                _uiEvents.emit("Removed ${result.removedCount} items.")
            }
        }
    }

    fun resolveDownloadedFile(displayName: String): File {
        return downloadStorage.resolveTargetFile(displayName)
    }

    fun getDownloadsDirectory(): File {
        return downloadStorage.getDownloadsDirectory()
    }

    suspend fun getLocationPath(fileId: String, type: String): String {
        return withContext(Dispatchers.IO) {
            if (type == "download") {
                downloadStorage.getDownloadsDirectory().absolutePath
            } else {
                val file = database.fileDao().getFileById(fileId) ?: return@withContext "Unknown"
                var currentFolderId = file.folderId
                val pathParts = mutableListOf<String>()
                while (currentFolderId != null) {
                    val folder = database.folderDao().getFolderById(currentFolderId)
                    if (folder != null) {
                        pathParts.add(0, folder.name)
                        currentFolderId = folder.parentId
                    } else {
                        break
                    }
                }
                pathParts.add(0, "All files")
                pathParts.joinToString(" / ")
            }
        }
    }

    suspend fun getFileFolderId(fileId: String): String? {
        return withContext(Dispatchers.IO) {
            database.fileDao().getFileById(fileId)?.folderId
        }
    }
}
