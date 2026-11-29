package com.cloudorz.openmonitor.core.data.datasource

import com.cloudorz.openmonitor.core.common.PlatformDetector
import com.cloudorz.openmonitor.core.common.PlatformDetector.SocVendor
import com.cloudorz.openmonitor.core.common.SysfsReader
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ThermalDataSource @Inject constructor(
    private val sysfsReader: SysfsReader,
    private val platformDetector: PlatformDetector,
) {
    private val thermalBasePath = "/sys/class/thermal"

    private val cachedCpuTempPath = AtomicReference<String?>(null)

    suspend fun getAllThermalZones(): List<ThermalZone> = withContext(Dispatchers.IO) {
        val zones = mutableListOf<ThermalZone>()
        for (i in 0..50) {
            val zonePath = "$thermalBasePath/thermal_zone$i"
            val type = try { java.io.File("$zonePath/type").readText().trim() } catch (_: Exception) { break }
            val tempRaw = try { java.io.File("$zonePath/temp").readText().trim().toIntOrNull() } catch (_: Exception) { null } ?: continue
            val temperature = if (tempRaw > 1000) tempRaw / 1000.0 else tempRaw.toDouble()
            zones.add(
                ThermalZone(
                    index = i,
                    name = "thermal_zone$i",
                    type = type,
                    temperatureCelsius = temperature,
                )
            )
        }
        zones
    }

    suspend fun getCpuTemperature(): Double? {
        val zones = getAllThermalZones()
        val patterns = cpuZonePatterns(platformDetector.socVendor)
        for (pattern in patterns) {
            val max = zones
                .filter { pattern.containsMatchIn(it.type) }
                .mapNotNull { it.temperatureCelsius.takeIf { t -> t > -40 && t < 200 } }
                .maxOrNull()
            if (max != null) return max
        }
        return readCpuTempFromFallbackPaths()
    }

    suspend fun getGpuTemperature(): Double? {
        val zones = getAllThermalZones()
        val patterns = gpuZonePatterns(platformDetector.socVendor)
        for (pattern in patterns) {
            val max = zones
                .filter { pattern.containsMatchIn(it.type) }
                .mapNotNull { it.temperatureCelsius.takeIf { t -> t > -40 && t < 200 } }
                .maxOrNull()
            if (max != null) return max
        }
        return null
    }

    suspend fun getBatteryTemperature(): Double? {
        val zones = getAllThermalZones()
        return zones.firstOrNull { zone ->
            zone.type.contains("battery", ignoreCase = true) ||
                zone.type.contains("pm8998_tz", ignoreCase = true)
        }?.temperatureCelsius
    }

    private fun cpuZonePatterns(vendor: SocVendor): List<Regex> = when (vendor) {
        SocVendor.MEDIATEK -> listOf(
            // Legacy MT6xxx/MT8xxx per-cluster CPU sensors
            Regex("^mtktscpu", RegexOption.IGNORE_CASE),
            // Mainline / GKI-based Dimensity big/little cluster zones
            Regex("^cpu-(big|little|mid)\\d*-thermal", RegexOption.IGNORE_CASE),
            // AP / SoC aggregate sensors on some MTK boards
            Regex("^(soc_max|tsen_max|mtktsAP|ap_thermal)", RegexOption.IGNORE_CASE),
            Regex("cpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.QUALCOMM -> listOf(
            // OEM downstream tsens channel naming: cpu-0-0-usr, cpu-1-0-usr …
            Regex("^cpu-\\d+-\\d+-usr", RegexOption.IGNORE_CASE),
            // Mainline aggregate: cpuss0-thermal … (SM8550+), cluster0-thermal (SM8250)
            Regex("^(cpuss\\d*|cluster\\d+)-thermal", RegexOption.IGNORE_CASE),
            // Mainline per-core: cpu0-thermal, cpu2-top-thermal, cpu7-middle-thermal …
            Regex("^cpu\\d+(-(top|bottom|middle))?-thermal", RegexOption.IGNORE_CASE),
            // Legacy tsens: tsens_tz_sensor0..N are CPU cores
            Regex("^tsens_tz_sensor\\d+", RegexOption.IGNORE_CASE),
            Regex("^(soc_thermal|apc\\d+-thermal)", RegexOption.IGNORE_CASE),
            Regex("cpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.SAMSUNG_EXYNOS -> listOf(
            // Samsung downstream (Exynos 9810..2400, Galaxy S9..S24): bare all-caps labels
            Regex("^(BIG|MID|LITTLE)$"),
            // Mainline Exynos: atlas0-thermal (big), atlas1-thermal, apollo-thermal (little)
            Regex("^(atlas\\d*|apollo|mngs|mongoose)-thermal", RegexOption.IGNORE_CASE),
            // Exynos cluster-style
            Regex("^(big|mid|little)_?cpu", RegexOption.IGNORE_CASE),
            Regex("^exynos.*cpu", RegexOption.IGNORE_CASE),
            Regex("cpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.GOOGLE_TENSOR -> listOf(
            // Google downstream (gs101/gs201/zuma, Pixel 6..9): inherits Samsung naming
            Regex("^(BIG|MID|LITTLE)$"),
            Regex("^(neutral_cpu|cpu\\d+)", RegexOption.IGNORE_CASE),
            Regex("^cpu-(big|mid|little)", RegexOption.IGNORE_CASE),
            Regex("cpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.UNKNOWN -> listOf(
            Regex("cpu", RegexOption.IGNORE_CASE),
            Regex("^tsens_tz_sensor", RegexOption.IGNORE_CASE),
        )
    }

    private fun gpuZonePatterns(vendor: SocVendor): List<Regex> = when (vendor) {
        SocVendor.MEDIATEK -> listOf(
            Regex("^mtktsgpu", RegexOption.IGNORE_CASE),
            Regex("^gpu", RegexOption.IGNORE_CASE),
            Regex("gpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.QUALCOMM -> listOf(
            // Mainline: gpuss-0-thermal (SM8550), gpuss0-thermal (SM8650), gpu-top/bottom-thermal (SM8250)
            Regex("^gpuss?-?\\d*(-(top|bottom))?-thermal", RegexOption.IGNORE_CASE),
            // OEM downstream tsens channels
            Regex("^gpuss?-\\d+-usr", RegexOption.IGNORE_CASE),
            Regex("^tsens_tz_sensor1[0-4]$", RegexOption.IGNORE_CASE),
            Regex("^gpu", RegexOption.IGNORE_CASE),
            Regex("gpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.SAMSUNG_EXYNOS,
        SocVendor.GOOGLE_TENSOR -> listOf(
            // Samsung / Google downstream bare label: "G3D"
            Regex("^G3D$"),
            Regex("^g3d", RegexOption.IGNORE_CASE),
            Regex("^gpu", RegexOption.IGNORE_CASE),
            Regex("gpu", RegexOption.IGNORE_CASE),
        )
        SocVendor.UNKNOWN -> listOf(Regex("gpu", RegexOption.IGNORE_CASE))
    }

    private suspend fun readCpuTempFromFallbackPaths(): Double? {
        val path = cachedCpuTempPath.get()
        if (!path.isNullOrEmpty()) {
            val temp = readTempFromPath(path)
            if (temp != null) return temp
            cachedCpuTempPath.set(null)
        }
        if (path == PROBED_NONE) return null

        return probeCpuTempPaths()
    }

    private suspend fun probeCpuTempPaths(): Double? {
        for (candidate in CPU_TEMP_FALLBACK_PATHS) {
            val temp = readTempFromPath(candidate)
            if (temp != null) {
                cachedCpuTempPath.set(candidate)
                return temp
            }
        }
        cachedCpuTempPath.set(PROBED_NONE)
        return null
    }

    private suspend fun readTempFromPath(path: String): Double? {
        val raw = sysfsReader.readInt(path) ?: return null
        val celsius = if (raw > 1000) raw / 1000.0 else raw.toDouble()
        return if (celsius > -40 && celsius < 200) celsius else null
    }

    companion object {
        private const val PROBED_NONE = ""

        private val CPU_TEMP_FALLBACK_PATHS = listOf(
            "/sys/devices/system/cpu/cpu0/cpufreq/cpu_temp",
            "/sys/devices/system/cpu/cpu0/cpufreq/FakeShmoo_cpu_temp",
            "/sys/class/thermal/thermal_zone0/temp",
            "/sys/class/i2c-adapter/i2c-4/4-004c/temperature",
            "/sys/devices/platform/tegra-i2c.3/i2c-4/4-004c/temperature",
            "/sys/devices/platform/omap/omap_temp_sensor.0/temperature",
            "/sys/devices/platform/tegra_tmon/temp1_input",
            "/sys/kernel/debug/tegra_thermal/temp_tj",
            "/sys/devices/platform/s5p-tmu/temperature",
            "/sys/class/thermal/thermal_zone1/temp",
            "/sys/class/hwmon/hwmon0/device/temp1_input",
            "/sys/devices/virtual/thermal/thermal_zone1/temp",
            "/sys/devices/virtual/thermal/thermal_zone0/temp",
            "/sys/class/thermal/thermal_zone3/temp",
            "/sys/class/thermal/thermal_zone4/temp",
            "/sys/class/hwmon/hwmon0/temp1_input",
            "/sys/class/hwmon/hwmon1/temp1_input",
            "/sys/devices/platform/s5p-tmu/curr_temp",
            "/sys/htc/cpu_temp",
            "/sys/devices/platform/tegra-i2c.3/i2c-4/4-004c/ext_temperature",
            "/sys/devices/platform/tegra-tsensor/tsensor_temperature",
            "/sys/module/msm_thermal/parameters/cpu_temp",
            "/sys/devices/platform/coretemp.0/temp2_input",
        )
    }
}
