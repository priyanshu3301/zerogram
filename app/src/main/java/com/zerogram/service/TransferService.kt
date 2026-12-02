package com.zerogram.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.zerogram.core.data.transfer.TransferEngine
import com.zerogram.core.data.transfer.TransferNotificationState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@AndroidEntryPoint
class TransferService : Service() {

    @Inject lateinit var transferEngine: TransferEngine

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val hasScheduledOnce = AtomicBoolean(false)
    @Volatile private var latestStartId: Int = 0

    companion object {
        const val CHANNEL_ID = "TransferServiceChannel"
        const val NOTIFICATION_ID = 101

        fun startService(context: Context) {
            val startIntent = Intent(context, TransferService::class.java)
            ContextCompat.startForegroundService(context, startIntent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        observeTransferNotifications()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val currentState = transferEngine.notificationState.value
        val initialNotification = if (currentState.isActive) {
            createNotification(currentState.content, currentState.progressPercent, currentState.isIndeterminate)
        } else {
            createNotification("Checking transfers...", 0, true)
        }
        startForeground(NOTIFICATION_ID, initialNotification)

        serviceScope.launch {
            transferEngine.scheduleNow()
            hasScheduledOnce.set(true)
            if (!transferEngine.hasPendingOrActiveWork()) {
                stopForegroundAndSelf(startId)
            }
        }
        return START_STICKY
    }

    private fun observeTransferNotifications() {
        serviceScope.launch {
            transferEngine.notificationState.collect { state ->
                if (state.isActive) {
                    updateNotification(state)
                } else if (hasScheduledOnce.get()) {
                    // Brief debounce avoids racing with back-to-back job transitions
                    delay(250L)
                    if (!transferEngine.notificationState.value.isActive && !transferEngine.hasPendingOrActiveWork()) {
                        stopForegroundAndSelf(latestStartId)
                    }
                }
            }
        }
    }

    private suspend fun stopForegroundAndSelf(startId: Int) {
        withContext(Dispatchers.Main.immediate) {
            if (startId > 0) {
                if (stopSelfResult(startId)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            CHANNEL_ID,
            "Transfers",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(serviceChannel)
    }

    private fun createNotification(content: String, progress: Int, indeterminate: Boolean): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.zerogram.R.mipmap.ic_launcher)
            .setContentTitle("Zerogram Transfers")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (!indeterminate && progress in 0..100) {
            builder.setProgress(100, progress, false)
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun updateNotification(state: TransferNotificationState) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            NOTIFICATION_ID,
            createNotification(state.content, state.progressPercent, state.isIndeterminate)
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
