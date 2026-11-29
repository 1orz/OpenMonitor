package com.cloudorz.openmonitor.core.model.cpu

data class CpuStatus(
    val clusters: List<CpuClusterStatus> = emptyList(),
    val coreOnline: List<Boolean> = emptyList(),
    val gpuMinFreqKHz: Long = 0,
    val gpuMaxFreqKHz: Long = 0,
    val adrenoGovernor: String = "",
    val cpusetBg: String = "",
    val cpusetSysBg: String = "",
    val cpusetFg: String = "",
    val cpusetTop: String = "",
    val cpusetRestricted: String = "",
) {
    val onlineCoreCount: Int
        get() = coreOnline.count { it }

    val totalCoreCount: Int
        get() = coreOnline.size
}

data class CpuGlobalStatus(
    val cpuName: String = "",
    val totalLoadPercent: Double = 0.0,
    val temperatureCelsius: Double? = null,
    val uptimeSeconds: Long = 0,
    val cores: List<CpuCoreInfo> = emptyList(),
    val clusters: List<CpuClusterStatus> = emptyList(),
    val cpuStatus: CpuStatus = CpuStatus(),
    val cacheInfo: CpuCacheInfo = CpuCacheInfo(),
    val hasArmNeon: Boolean? = null,
    val socInfo: SocInfo = SocInfo(),
    val cpuFeatures: List<String> = emptyList(),
    val rawCpuInfo: String = "",
    /**
     * True when [totalLoadPercent] / per-core loads are a BASIC-mode estimate
     * (cpuidle residency or frequency ratio), not `/proc/stat` deltas.
     */
    val isLoadEstimated: Boolean = false,
    /** True when the estimate is the cur/max frequency ratio (weakest proxy). */
    val isLoadFrequencyRatio: Boolean = false,
    /** `PowerManager` throttling status (THERMAL_STATUS_*), null when unknown. */
    val thermalStatus: Int? = null,
    /** `PowerManager.getThermalHeadroom(0)`; 1.0 == SEVERE. */
    val thermalHeadroom: Float? = null,
) {
    val coreCount: Int
        get() = cores.size

    val onlineCoreCount: Int
        get() = cores.count { it.isOnline }

    val averageFreqMHz: Double
        get() {
            val onlineCores = cores.filter { it.isOnline }
            return if (onlineCores.isEmpty()) 0.0
            else onlineCores.sumOf { it.currentFreqKHz } / (onlineCores.size * 1000.0)
        }
}
