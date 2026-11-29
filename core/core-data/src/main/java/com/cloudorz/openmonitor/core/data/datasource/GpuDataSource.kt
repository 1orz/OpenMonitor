package com.cloudorz.openmonitor.core.data.datasource

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.common.PlatformDetector
import com.cloudorz.openmonitor.core.common.SysfsReader
import com.cloudorz.openmonitor.core.model.gpu.GpuInfo
import com.cloudorz.openmonitor.core.model.gpu.GpuVendor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GpuDataSource @Inject constructor(
    private val sysfsReader: SysfsReader,
    private val platformDetector: PlatformDetector,
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "OM-GpuDataSource"
    }

    // Qualcomm Adreno paths
    private val adrenoBasePath = "/sys/class/kgsl/kgsl-3d0"

    // ARM Mali paths
    private val maliBasePath = "/sys/class/misc/mali0/device"

    // MediaTek gpufreqv2 paths (Dimensity series)
    private val mtkGpuStatusPath = "/proc/gpufreqv2/gpufreq_status"
    private val mtkGpuOppTablePath = "/proc/gpufreqv2/gpu_working_opp_table"

    private val glesVersion: String by lazy { readGlesVersion() }
    private val vulkanVersion: String by lazy { readVulkanVersion() }
    private val vulkanInfoJson: String by lazy { VulkanInfoBridge.getVulkanInfoJson() }
    private val glStrings: EglHelper.GlStrings by lazy { EglHelper.queryGlStrings() }

    suspend fun getGpuInfo(): GpuInfo = withContext(Dispatchers.IO) {
        when (platformDetector.gpuType) {
            PlatformDetector.GpuType.ADRENO -> readAdrenoInfo()
            PlatformDetector.GpuType.MALI -> {
                if (platformDetector.socVendor == PlatformDetector.SocVendor.MEDIATEK) {
                    readMtkMaliInfo()
                } else {
                    readMaliInfo()
                }
            }
            else -> readGenericGpuInfo()
        }
    }

    private suspend fun readAdrenoInfo(): GpuInfo {
        val curFreq = sysfsReader.readLong("$adrenoBasePath/gpuclk")?.div(1000000) ?: 0L
        val maxFreq = sysfsReader.readLong("$adrenoBasePath/max_gpuclk")?.div(1000000) ?: 0L
        val minFreq = sysfsReader.readLong("$adrenoBasePath/min_gpuclk")?.div(1000000) ?: 0L
        val busy = sysfsReader.readString("$adrenoBasePath/gpu_busy_percentage")
            ?.replace("%", "")?.trim()?.toDoubleOrNull() ?: 0.0
        val governor = sysfsReader.readString("$adrenoBasePath/devfreq/governor") ?: ""
        val model = sysfsReader.readString("$adrenoBasePath/gpu_model") ?: "Adreno"

        // Adreno chip ID — from gpu_model or chipid sysfs
        val chipId = sysfsReader.readString("$adrenoBasePath/chipid")?.trim() ?: ""

        // GMEM size (on-chip memory) — kgsl sysfs
        val gmemSizeKB = readAdrenoGmemSize()

        return GpuInfo(
            vendor = GpuVendor.QUALCOMM_ADRENO,
            model = model,
            currentFreqMHz = curFreq,
            minFreqMHz = minFreq,
            maxFreqMHz = maxFreq,
            loadPercent = busy,
            governor = governor,
            glesVersion = glesVersion,
            vulkanVersion = vulkanVersion,
            vulkanInfoJson = vulkanInfoJson,
            glRenderer = glStrings.renderer,
            glVersionFull = glStrings.version,
            glVendor = glStrings.vendor,
            glExtensionsCount = glStrings.extensionsCount,
            chipId = chipId,
            gmemSizeKB = gmemSizeKB,
        )
    }

    private suspend fun readAdrenoGmemSize(): Int {
        // Try reading from sysfs (some kernels expose this)
        val gmemPaths = listOf(
            "$adrenoBasePath/gmem_size",
            "/sys/kernel/gpu/gmem_size",
        )
        for (path in gmemPaths) {
            val value = sysfsReader.readLong(path)
            if (value != null && value > 0) {
                return (value / 1024).toInt() // bytes → KB
            }
        }
        // Try parsing from debug info
        val debugInfo = sysfsReader.readString("$adrenoBasePath/gpu_model")
        // Some kernels include GMEM in the gpu_model info string
        return 0
    }

    private suspend fun readMaliInfo(): GpuInfo {
        val curFreq = sysfsReader.readLong("$maliBasePath/clock")?.div(1000000) ?: run {
            sysfsReader.readLong("$maliBasePath/devfreq/cur_freq")?.div(1000000) ?: 0L
        }
        val maxFreq = sysfsReader.readLong("$maliBasePath/devfreq/max_freq")?.div(1000000) ?: 0L
        val minFreq = sysfsReader.readLong("$maliBasePath/devfreq/min_freq")?.div(1000000) ?: 0L
        val load = sysfsReader.readString("$maliBasePath/utilization")
            ?.trim()?.toDoubleOrNull() ?: 0.0
        val governor = sysfsReader.readString("$maliBasePath/devfreq/governor") ?: ""

        // Mali GPU model — try multiple paths
        val model = readMaliModel()

        // Mali hardware info
        val shaderCores = readMaliShaderCores()
        val busWidth = readMaliBusWidth()
        val l2CacheKB = readMaliL2Cache()

        return GpuInfo(
            vendor = GpuVendor.ARM_MALI,
            model = model,
            currentFreqMHz = curFreq,
            minFreqMHz = minFreq,
            maxFreqMHz = maxFreq,
            loadPercent = load,
            governor = governor,
            glesVersion = glesVersion,
            vulkanVersion = vulkanVersion,
            vulkanInfoJson = vulkanInfoJson,
            glRenderer = glStrings.renderer,
            glVersionFull = glStrings.version,
            glVendor = glStrings.vendor,
            glExtensionsCount = glStrings.extensionsCount,
            shaderCores = shaderCores,
            busWidthBits = busWidth,
            l2CacheKB = l2CacheKB,
        )
    }

    private suspend fun readMtkMaliInfo(): GpuInfo {
        // Current frequency from gpufreq_status (root-only)
        val curFreq = parseMtkGpuCurrentFreq()

        // Min/max from gpu_working_opp_table (world-readable)
        val (minFreq, maxFreq) = parseMtkGpuFreqRange()

        // GPU load from GED
        val load = readMtkGpuLoad()

        // Mali model — try sysfs, fall back to GL renderer
        val model = readMaliModel().let { name ->
            if (name == "Mali" && glStrings.renderer.contains("Mali", ignoreCase = true)) {
                glStrings.renderer
            } else name
        }

        // Hardware info (may not be available on MTK)
        val shaderCores = readMaliShaderCores()
        val busWidth = readMaliBusWidth()
        val l2CacheKB = readMaliL2Cache()

        return GpuInfo(
            vendor = GpuVendor.ARM_MALI,
            model = model,
            currentFreqMHz = curFreq,
            minFreqMHz = minFreq,
            maxFreqMHz = maxFreq,
            loadPercent = load,
            glesVersion = glesVersion,
            vulkanVersion = vulkanVersion,
            vulkanInfoJson = vulkanInfoJson,
            glRenderer = glStrings.renderer,
            glVersionFull = glStrings.version,
            glVendor = glStrings.vendor,
            glExtensionsCount = glStrings.extensionsCount,
            shaderCores = shaderCores,
            busWidthBits = busWidth,
            l2CacheKB = l2CacheKB,
        )
    }

    /**
     * Parses current GPU frequency from /proc/gpufreqv2/gpufreq_status.
     * Prefers [GPU REALOPP] OutFreq (actual measured), falls back to [GPU OPP] Freq (target).
     * Returns MHz.
     */
    private suspend fun parseMtkGpuCurrentFreq(): Long {
        // 1. gpufreq_status — root-only, most accurate
        val lines = sysfsReader.readLines(mtkGpuStatusPath)
        if (lines.isNotEmpty()) {
            // Try REALOPP OutFreq first (actual measured frequency)
            for (line in lines) {
                if (line.startsWith("[GPU   REALOPP]")) {
                    parseMtkField(line, "OutFreq:")?.let { return it / 1000 }
                }
            }
            // Fallback to OPP target frequency
            for (line in lines) {
                if (line.startsWith("[GPU   OPP]")) {
                    parseMtkField(line, "Freq:")?.let { return it / 1000 }
                }
            }
        }
        // 2. /sys/kernel/thermal/gpu_freq — world-readable fallback
        //    format: "338000,0,338000,75000,666666666,1" — first field is freq KHz
        sysfsReader.readString("/sys/kernel/thermal/gpu_freq")?.let { raw ->
            raw.substringBefore(",").trim().toLongOrNull()?.let { return it / 1000 }
        }
        return 0L
    }

    /**
     * Parses min/max GPU frequency from /proc/gpufreqv2/gpu_working_opp_table.
     * Format: "[00] freq: 1612000, volt:  83750, vsram:  83750"
     * Returns (minMHz, maxMHz).
     */
    private suspend fun parseMtkGpuFreqRange(): Pair<Long, Long> {
        val lines = sysfsReader.readLines(mtkGpuOppTablePath)
        if (lines.isEmpty()) return 0L to 0L

        var maxFreq = 0L
        var minFreq = Long.MAX_VALUE
        for (line in lines) {
            val freqStr = line.substringAfter("freq:", "").substringBefore(",").trim()
            val freq = freqStr.toLongOrNull() ?: continue
            if (freq > maxFreq) maxFreq = freq
            if (freq < minFreq) minFreq = freq
        }
        if (minFreq == Long.MAX_VALUE) minFreq = 0
        return (minFreq / 1000) to (maxFreq / 1000) // KHz → MHz
    }

    /** Reads MTK GPU load from GED hal or module parameter. */
    private suspend fun readMtkGpuLoad(): Double {
        // Try GED hal utilization: "busy block idle" e.g. "8 0 92"
        sysfsReader.readString("/sys/kernel/ged/hal/gpu_utilization")?.let { raw ->
            raw.split(" ").firstOrNull()?.toDoubleOrNull()?.let { return it }
        }
        // Fallback to GED module parameter (world-readable)
        sysfsReader.readInt("/sys/module/ged/parameters/gpu_loading")?.let { return it.toDouble() }
        return 0.0
    }

    /** Extracts a numeric value after the given key from a gpufreqv2 line. */
    private fun parseMtkField(line: String, key: String): Long? {
        val idx = line.indexOf(key)
        if (idx < 0) return null
        val rest = line.substring(idx + key.length).trimStart()
        val numStr = rest.substringBefore(",").trim()
        return numStr.toLongOrNull()
    }

    private suspend fun readMaliModel(): String {
        // Try reading from sysfs gpu_name or product_id
        val gpuNamePaths = listOf(
            "/sys/kernel/gpu/gpu_model",
            "$maliBasePath/gpuinfo",
            "$maliBasePath/gpu_name",
        )
        for (path in gpuNamePaths) {
            val value = sysfsReader.readString(path)
            if (value != null && value.isNotBlank() && value != "0") {
                return value.trim()
            }
        }
        // Try parsing product ID to model name
        val productId = sysfsReader.readString("$maliBasePath/product_id")
        if (productId != null) {
            val id = productId.trim().removePrefix("0x").toIntOrNull(16)
            if (id != null) {
                return maliProductIdToName(id)
            }
        }
        return "Mali"
    }

    private fun maliProductIdToName(productId: Int): String {
        // Mali product ID mapping
        return when (productId and 0xFFFF) {
            in 0x7500..0x75FF -> "Mali-T760"
            in 0x8600..0x86FF -> "Mali-T860"
            in 0x8800..0x88FF -> "Mali-T880"
            in 0x7000..0x70FF -> "Mali-G71"
            in 0x7200..0x72FF -> "Mali-G72"
            in 0x7400..0x74FF -> "Mali-G76"
            in 0x9000..0x90FF -> "Mali-G77"
            in 0x9200..0x92FF -> "Mali-G78"
            in 0x9400..0x94FF -> "Mali-G710"
            in 0xA000..0xA0FF -> "Mali-G715"
            in 0xA200..0xA2FF -> "Mali-G720"
            in 0xB000..0xB0FF -> "Mali-G310"
            in 0xB200..0xB2FF -> "Mali-G510"
            in 0xB400..0xB4FF -> "Mali-G610"
            in 0xB600..0xB6FF -> "Mali-G615"
            in 0xB800..0xB8FF -> "Mali-G620"
            else -> "Mali (0x${productId.toString(16)})"
        }
    }

    private suspend fun readMaliShaderCores(): Int {
        val paths = listOf(
            "$maliBasePath/core_count",
            "$maliBasePath/num_shader_cores",
        )
        for (path in paths) {
            val value = sysfsReader.readInt(path)
            if (value != null && value > 0) return value
        }
        // Fallback: parse from gpuinfo "Mali-G925-Immortalis 12 cores r0p1 ..."
        val gpuinfo = sysfsReader.readString("$maliBasePath/gpuinfo")
        if (gpuinfo != null) {
            val match = Regex("(\\d+)\\s+cores?").find(gpuinfo)
            if (match != null) return match.groupValues[1].toIntOrNull() ?: 0
        }
        return 0
    }

    private suspend fun readMaliBusWidth(): Int {
        val value = sysfsReader.readInt("$maliBasePath/bus_width")
        return value ?: 0
    }

    private suspend fun readMaliL2Cache(): Int {
        // L2 cache size in bytes, convert to KB
        val paths = listOf(
            "$maliBasePath/l2_cache_size",
            "$maliBasePath/l2_size",
        )
        for (path in paths) {
            val value = sysfsReader.readLong(path)
            if (value != null && value > 0) {
                return (value / 1024).toInt()
            }
        }
        return 0
    }

    private fun readGenericGpuInfo(): GpuInfo {
        return GpuInfo(
            vendor = GpuVendor.UNKNOWN,
            glesVersion = glesVersion,
            vulkanVersion = vulkanVersion,
            vulkanInfoJson = vulkanInfoJson,
            glRenderer = glStrings.renderer,
            glVersionFull = glStrings.version,
            glVendor = glStrings.vendor,
            glExtensionsCount = glStrings.extensionsCount,
        )
    }

    private fun readGlesVersion(): String {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val configInfo = am?.deviceConfigurationInfo
            configInfo?.glEsVersion ?: ""
        } catch (e: Exception) {
            Log.d(TAG, "readGlesVersion failed", e)
            ""
        }
    }

    private fun readVulkanVersion(): String {
        return try {
            val features = context.packageManager.systemAvailableFeatures
            val vulkanFeature = features.firstOrNull {
                it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
            }
            if (vulkanFeature != null) {
                val major = (vulkanFeature.version shr 22) and 0x3FF
                val minor = (vulkanFeature.version shr 12) and 0x3FF
                val patch = vulkanFeature.version and 0xFFF
                "$major.$minor.$patch"
            } else {
                ""
            }
        } catch (e: Exception) {
            Log.d(TAG, "readVulkanVersion failed", e)
            ""
        }
    }
}
