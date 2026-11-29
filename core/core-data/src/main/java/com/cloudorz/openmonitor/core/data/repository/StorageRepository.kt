package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.StorageDataSource
import com.cloudorz.openmonitor.core.data.pollingFlow
import com.cloudorz.openmonitor.core.model.storage.MountInfo
import com.cloudorz.openmonitor.core.model.storage.StorageInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class StorageRepository @Inject constructor(
    private val storageDataSource: StorageDataSource,
) {
    fun observeStorageInfo(intervalMs: Long = 5000L): Flow<StorageInfo> =
        pollingFlow(intervalMs) { storageDataSource.getStorageInfo() }
            .distinctUntilChanged()

    suspend fun getStorageInfo(): StorageInfo = storageDataSource.getStorageInfo()

    suspend fun getAllMounts(): List<MountInfo> = storageDataSource.getAllMounts()
}
