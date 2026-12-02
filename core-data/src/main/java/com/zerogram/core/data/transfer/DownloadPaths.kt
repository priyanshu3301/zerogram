package com.zerogram.core.data.transfer

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.StatFs
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

interface DownloadStorage {
    fun getDownloadsDirectory(): File
    fun resolveTargetFile(displayName: String): File
    fun resolveTempPartFile(displayName: String, jobId: String): File
    fun ensureWritableDownloadsDir(): String?
    fun getAvailableBytes(dir: File): Long
    fun getCacheDir(): File
    fun getTdlibFilesDir(): File
    fun notifyMediaScanner(file: File, mimeType: String)
}

object DownloadPaths {
    private val INVALID_FILE_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

    fun sanitizeFileName(displayName: String): String {
        val leaf = displayName.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = leaf
            .replace(INVALID_FILE_CHARS, "_")
            .trim()
            .trimStart('.')
        return cleaned.ifBlank { "zerogram_file" }
    }
}

@Singleton
class AndroidDownloadStorage @Inject constructor(
    @ApplicationContext private val context: Context
) : DownloadStorage {

    override fun getDownloadsDirectory(): File {
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return File(publicDownloads, "Zerogram")
    }

    override fun resolveTargetFile(displayName: String): File {
        return File(getDownloadsDirectory(), DownloadPaths.sanitizeFileName(displayName))
    }

    override fun resolveTempPartFile(displayName: String, jobId: String): File {
        val safeName = DownloadPaths.sanitizeFileName(displayName)
        return File(getDownloadsDirectory(), ".$safeName.$jobId.zerogram.part")
    }

    override fun ensureWritableDownloadsDir(): String? {
        val dir = getDownloadsDirectory()
        if (!dir.exists() && !dir.mkdirs()) {
            return if (!Environment.isExternalStorageManager()) {
                "Storage permission required: enable All Files Access for Zerogram"
            } else {
                "Cannot create Downloads/Zerogram folder"
            }
        }
        if (!dir.isDirectory) {
            return "Downloads/Zerogram is not a directory"
        }
        // Probe actual write capability (handles Android 11+ permission revocations)
        return try {
            val probe = File(dir, ".zerogram_write_probe_${System.nanoTime()}")
            if (probe.createNewFile()) {
                probe.delete()
                null
            } else {
                "Cannot write to Downloads/Zerogram"
            }
        } catch (e: Exception) {
            if (!Environment.isExternalStorageManager()) {
                "Storage permission required: enable All Files Access for Zerogram"
            } else {
                "Cannot write to Downloads/Zerogram: ${e.message}"
            }
        }
    }

    override fun getAvailableBytes(dir: File): Long {
        return try {
            val checkDir = if (dir.exists()) dir else dir.parentFile ?: context.filesDir
            StatFs(checkDir.absolutePath).availableBytes
        } catch (e: Exception) {
            Long.MAX_VALUE
        }
    }

    override fun getCacheDir(): File = context.cacheDir

    override fun getTdlibFilesDir(): File = File(context.filesDir, "tdlib_files")

    override fun notifyMediaScanner(file: File, mimeType: String) {
        try {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                arrayOf(mimeType),
                null
            )
        } catch (_: Exception) {
        }
    }
}
