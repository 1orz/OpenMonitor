package com.cloudorz.openmonitor.core.data.datasource

import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.MonitorSnapshotAdapter
import com.cloudorz.openmonitor.core.model.fps.FpsData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FpsDataSource @Inject constructor(
    private val daemonClient: DaemonClient,
) {
    suspend fun getDaemonFps(): FpsData? = withContext(Dispatchers.IO) {
        if (!daemonClient.connected.value) return@withContext null
        val snap = daemonClient.snapshots.replayCache.firstOrNull() ?: return@withContext null
        MonitorSnapshotAdapter.toDomain(snap).fpsData
    }

    /**
     * Foreground app's actual render resolution as `"WxH"`, sourced from the
     * daemon's last `dumpsys SurfaceFlinger` probe of the tracked BLAST/buffer
     * layer. Returns `null` when the daemon hasn't latched a layer yet or the
     * dump didn't carry buffer dimensions. This is the **render target** the
     * app is drawing into — for games it's typically lower than the device
     * screen.
     */
    suspend fun getRenderResolution(): String? = withContext(Dispatchers.IO) {
        if (!daemonClient.connected.value) return@withContext null
        val fps = daemonClient.snapshots.replayCache.firstOrNull()?.fps ?: return@withContext null
        if (fps.renderW > 0 && fps.renderH > 0) "${fps.renderW}x${fps.renderH}" else null
    }
}
