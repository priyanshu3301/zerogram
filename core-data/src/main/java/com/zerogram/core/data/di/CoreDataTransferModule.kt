package com.zerogram.core.data.di

import com.zerogram.core.data.transfer.AndroidConnectivityObserver
import com.zerogram.core.data.transfer.AndroidDownloadStorage
import com.zerogram.core.data.transfer.ConnectivityObserver
import com.zerogram.core.data.transfer.DownloadStorage
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class CoreDataTransferModule {

    @Binds
    @Singleton
    abstract fun bindConnectivityObserver(impl: AndroidConnectivityObserver): ConnectivityObserver

    @Binds
    @Singleton
    abstract fun bindDownloadStorage(impl: AndroidDownloadStorage): DownloadStorage
}
