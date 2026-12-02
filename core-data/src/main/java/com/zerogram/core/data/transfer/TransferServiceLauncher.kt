package com.zerogram.core.data.transfer

/**
 * Abstracts starting the foreground [com.zerogram.service.TransferService] from `:core-data`
 * without introducing a dependency on `:app`.
 */
interface TransferServiceLauncher {
    fun ensureServiceRunning()
}
