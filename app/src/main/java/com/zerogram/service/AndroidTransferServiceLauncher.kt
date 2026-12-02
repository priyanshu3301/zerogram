package com.zerogram.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.zerogram.core.data.transfer.TransferServiceLauncher
import com.zerogram.core.logging.SecureLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidTransferServiceLauncher @Inject constructor(
    @ApplicationContext private val context: Context
) : TransferServiceLauncher {

    override fun ensureServiceRunning() {
        try {
            val intent = Intent(context, TransferService::class.java)
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                SecureLogger.w("TransferServiceLauncher", "Cannot promote TransferService to foreground from background: ${e.message}")
            } else {
                SecureLogger.e("TransferServiceLauncher", "Failed to start TransferService", e)
            }
        }
    }
}
