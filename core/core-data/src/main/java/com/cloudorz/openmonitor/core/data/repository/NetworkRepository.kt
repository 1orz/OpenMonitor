package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.NetworkDataSource
import com.cloudorz.openmonitor.core.data.pollingFlow
import com.cloudorz.openmonitor.core.model.network.NetworkInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NetworkRepository @Inject constructor(
    private val networkDataSource: NetworkDataSource,
) {
    fun observeNetworkInfo(intervalMs: Long = 2000L): Flow<NetworkInfo> =
        pollingFlow(intervalMs) { networkDataSource.getNetworkInfo() }
            .distinctUntilChanged()

    suspend fun getNetworkInfo(): NetworkInfo = networkDataSource.getNetworkInfo()
}
