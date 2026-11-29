package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.common.SysfsReader
import com.cloudorz.openmonitor.core.data.battery.BatteryFrameworkMath
import com.cloudorz.openmonitor.core.data.util.MonitorParser
import com.cloudorz.openmonitor.core.model.battery.BatteryChargingStatus
import com.cloudorz.openmonitor.core.model.battery.BatteryStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

@Singleton
class BatteryDataSource @Inject constructor(
    private val sysfsReader: SysfsReader,
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "OM-BatteryDataSource"

        private val CURRENT_SYSFS_PATHS = arrayOf(
            "/sys/class/power_supply/battery/current_now",
            "/sys/class/power_supply/battery/batt_current_now",
            "/sys/class/power_supply/battery/batt_current_ua_now",
            "/sys/class/power_supply/bms/current_now",
            "/sys/class/power_supply/battery/batt_current",
            "/sys/class/power_supply/battery/batt_chg_current",
            "/sys/class/power_supply/max77843-fuelgauge/current_now",
            "/sys/class/power_supply/max170xx_battery/current_now",
            "/sys/class/power_supply/max77693-fuelgauge/current_now",
            "/sys/class/power_supply/sec-fuelgauge/current_now",
            "/sys/class/power_supply/sec-charger/current_now",
            "/sys/class/power_supply/mtp-fuelgauge/current_now",
            "/sys/devices/platform/htc_battery/power_supply/battery/batt_current_now",
            "/sys/devices/platform/sec-battery/power_supply/battery/current_now",
            "/sys/devices/platform/battery/power_supply/battery/current_now",
            "/sys/devices/platform/ds2784-battery/getcurrent",
        )

        private const val UEVENT_PATH = "/sys/class/power_supply/battery/uevent"

        /** `BatteryManager.BATTERY_PLUGGED_DOCK` — public only from API 33. */
        private const val BATTERY_PLUGGED_DOCK = 8

        /**
         * Hidden ACTION_BATTERY_CHANGED extras the framework fills from the
         * health HAL (µA / µV). Not public API — read defensively.
         */
        private const val EXTRA_MAX_CHARGING_CURRENT = "max_charging_current"
        private const val EXTRA_MAX_CHARGING_VOLTAGE = "max_charging_voltage"

        private const val STATUS_CHANGE_SETTLE_MS = 2000L
    }
    private val batteryPath = "/sys/class/power_supply/battery"

    // Cached working sysfs path: null=not probed, ""=none found
    @Volatile private var resolvedCurrentPath: String? = null

    private val capacityMah: Double by lazy { readDesignCapacity() }
    private val batteryManager: BatteryManager by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    }

    @Volatile private var lastChargingStatus: BatteryChargingStatus? = null
    @Volatile private var statusChangeTimeMs: Long = 0L

    suspend fun getBatteryStatus(): BatteryStatus = withContext(Dispatchers.IO) {
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )

        val level: Int
        val temperature: Double
        val voltageV: Double
        val status: BatteryChargingStatus
        val statusStr: String
        val technology: String
        val health: String

        if (batteryIntent != null) {
            val rawLevel = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            level = if (rawLevel >= 0 && scale > 0) (rawLevel * 100) / scale else -1

            val tempRaw = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            temperature = tempRaw / 10.0

            val voltageRaw = batteryIntent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
            voltageV = if (voltageRaw > 1000) voltageRaw / 1000.0 else voltageRaw.toDouble()

            val statusInt = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            status = when (statusInt) {
                BatteryManager.BATTERY_STATUS_CHARGING -> BatteryChargingStatus.CHARGING
                BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryChargingStatus.DISCHARGING
                BatteryManager.BATTERY_STATUS_FULL -> BatteryChargingStatus.FULL
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> BatteryChargingStatus.NOT_CHARGING
                else -> BatteryChargingStatus.UNKNOWN
            }
            statusStr = when (status) {
                BatteryChargingStatus.CHARGING -> "Charging"
                BatteryChargingStatus.DISCHARGING -> "Discharging"
                BatteryChargingStatus.FULL -> "Full"
                BatteryChargingStatus.NOT_CHARGING -> "Not charging"
                BatteryChargingStatus.UNKNOWN -> "Unknown"
            }

            technology = batteryIntent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: ""

            val healthInt = batteryIntent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)
            health = when (healthInt) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
                BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Unspecified failure"
                BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
                else -> "Unknown"
            }
        } else {
            level = -1
            temperature = 0.0
            voltageV = 0.0
            status = BatteryChargingStatus.UNKNOWN
            statusStr = "Unavailable"
            technology = ""
            health = "Unavailable"
        }

        // current_now: multi-tier fallback (sysfs paths → API → uevent → intent)
        val rawCurrentMa = readBatteryCurrent(batteryIntent)
        val isCharging = status == BatteryChargingStatus.CHARGING || status == BatteryChargingStatus.FULL
        var currentMa = MonitorParser.ensureCurrentSign(rawCurrentMa, isCharging).toLong()

        // Noise filter: detect status transitions and suppress mismatched samples
        val now = System.currentTimeMillis()
        if (lastChargingStatus != null && lastChargingStatus != status) {
            statusChangeTimeMs = now
        }
        lastChargingStatus = status
        if (now - statusChangeTimeMs < STATUS_CHANGE_SETTLE_MS && currentMa != 0L) {
            val currentIsDischarge = currentMa < 0
            val statusIsDischarge = status == BatteryChargingStatus.DISCHARGING
            if (currentIsDischarge != statusIsDischarge) {
                Log.d(TAG, "Noise filter: rejecting transient sample (current=${currentMa}mA, status=$status)")
                currentMa = 0L
            }
        }

        // sysfs charge_type is root-only on most Android 10+ builds; fall
        // back to the plug source from the sticky battery intent.
        val chargeType = sysfsReader.readString("$batteryPath/charge_type")
            ?: pluggedLabel(batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0)
        val powerW = abs(currentMa / 1000.0 * voltageV)

        // Extended battery info from sysfs (available on ROOT mode, null on
        // BASIC) with public-API fallbacks where the framework has one.
        val cycleCount = sysfsReader.readInt("$batteryPath/cycle_count")
            ?: readCycleCountFromIntent(batteryIntent)
        val sysfsChargeFullUah = sysfsReader.readLong("$batteryPath/charge_full")
        val chargeFullDesignUah = sysfsReader.readLong("$batteryPath/charge_full_design")
        val chargeCounterUah = sysfsReader.readLong("$batteryPath/charge_counter")
            ?: BatteryFrameworkMath.supportedOrNull(
                batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            )?.toLong()
        // No sysfs charge_full: estimate it as CHARGE_COUNTER / level. Noisy
        // (level is 1 % quantised) but the only root-free approximation.
        val estimatedChargeFullUah = if (sysfsChargeFullUah == null) {
            BatteryFrameworkMath.estimateFullChargeUah(chargeCounterUah, level)
        } else {
            null
        }
        val chargeFullUah = sysfsChargeFullUah ?: estimatedChargeFullUah
        val currentAverageMa = BatteryFrameworkMath.supportedOrNull(
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
        )?.let { MonitorParser.normalizeCurrentToMa(it.toLong()) }
        val maxChargerPowerW = if (isCharging && batteryIntent != null) {
            BatteryFrameworkMath.chargerWatts(
                batteryIntent.getIntExtra(EXTRA_MAX_CHARGING_CURRENT, 0),
                batteryIntent.getIntExtra(EXTRA_MAX_CHARGING_VOLTAGE, 0),
            )
        } else {
            null
        }

        BatteryStatus(
            capacity = level,
            temperatureCelsius = temperature,
            status = status,
            currentMa = currentMa.toInt(),
            voltageV = voltageV,
            technology = technology,
            health = health,
            chargerType = chargeType,
            statusText = statusStr,
            chargerPower = powerW,
            capacityMah = capacityMah,
            timestamp = System.currentTimeMillis(),
            cycleCount = cycleCount,
            chargeFullMah = chargeFullUah?.let { it / 1000.0 },
            // With an estimated charge_full, pair it with the PowerProfile
            // design capacity so the UI can still show an (estimated)
            // health %; both halves are flagged via isEstimatedCapacity.
            chargeFullDesignMah = chargeFullDesignUah?.let { it / 1000.0 }
                ?: capacityMah.takeIf { estimatedChargeFullUah != null && it > 0.0 },
            chargeCounterMah = chargeCounterUah?.let { it / 1000.0 },
            chargingPolicy = readChargingPolicy(batteryIntent),
            isEstimatedCapacity = estimatedChargeFullUah != null,
            currentAverageMa = currentAverageMa,
            maxChargerPowerW = maxChargerPowerW,
            chargeTimeRemainingMs = if (isCharging) readChargeTimeRemaining() else null,
            dischargePredictionMs = if (!isCharging && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                readDischargePredictionApi31()
            } else {
                null
            },
        )
    }

    /** `BatteryManager.computeChargeTimeRemaining()` — -1 when the platform has no estimate. */
    private fun readChargeTimeRemaining(): Long? = try {
        batteryManager.computeChargeTimeRemaining().takeIf { it > 0L }
    } catch (e: Exception) {
        Log.d(TAG, "computeChargeTimeRemaining failed", e)
        null
    }

    /**
     * `PowerManager.getBatteryDischargePrediction()` — the same estimate the
     * system battery page shows ("until ~3 PM"). Null while charging or when
     * the platform has none.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun readDischargePredictionApi31(): Long? = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.batteryDischargePrediction?.toMillis()?.takeIf { it > 0L }
    } catch (e: Exception) {
        Log.d(TAG, "getBatteryDischargePrediction failed", e)
        null
    }

    /** `EXTRA_CYCLE_COUNT` (API 34+) from the sticky battery intent. */
    private fun readCycleCountFromIntent(intent: Intent?): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (intent == null) return null
        return intent.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1).takeIf { it >= 0 }
    }

    /** `EXTRA_CHARGING_STATUS` (API 34+): CHARGING_POLICY_* (adaptive / long-life / …). */
    private fun readChargingPolicy(intent: Intent?): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (intent == null) return null
        return intent.getIntExtra(BatteryManager.EXTRA_CHARGING_STATUS, -1).takeIf { it >= 0 }
    }

    private fun pluggedLabel(plugged: Int): String = when (plugged) {
        BatteryManager.BATTERY_PLUGGED_AC -> "AC"
        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
        BATTERY_PLUGGED_DOCK -> "Dock"
        else -> ""
    }

    @Suppress("PrivateApi")
    private fun readDesignCapacity(): Double {
        return try {
            val powerProfileClass = Class.forName("com.android.internal.os.PowerProfile")
            val constructor = powerProfileClass.getConstructor(Context::class.java)
            val powerProfile = constructor.newInstance(context)
            val method = powerProfileClass.getMethod("getBatteryCapacity")
            (method.invoke(powerProfile) as? Double) ?: 0.0
        } catch (e: Exception) {
            Log.d(TAG, "readDesignCapacity via PowerProfile failed", e)
            0.0
        }
    }

    /**
     * Multi-tier battery current reading:
     * 1. Probe sysfs paths (cached after first success)
     * 2. BatteryManager API
     * 3. Parse uevent file
     * 4. Intent broadcast extra
     */
    private suspend fun readBatteryCurrent(batteryIntent: Intent?): Int {
        // Tier 1: Sysfs paths with probing and caching
        val sysfsValue = readCurrentFromSysfs()
        if (sysfsValue != null && sysfsValue != 0) return sysfsValue

        // Tier 2: BatteryManager API
        val apiValue = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (apiValue != Int.MIN_VALUE && apiValue != 0) {
            return MonitorParser.normalizeCurrentToMa(apiValue.toLong())
        }

        // Tier 3: Parse uevent file
        val ueventValue = readCurrentFromUevent()
        if (ueventValue != null && ueventValue != 0) return ueventValue

        // Tier 4: Intent broadcast extra
        if (batteryIntent != null) {
            val intentValue = batteryIntent.getIntExtra("current_now", 0)
            if (intentValue != 0) return MonitorParser.normalizeCurrentToMa(intentValue.toLong())
        }

        return 0
    }

    private suspend fun readCurrentFromSysfs(): Int? {
        val cached = resolvedCurrentPath
        if (cached != null) {
            if (cached.isEmpty()) return null // already probed, none found
            val raw = sysfsReader.readLong(cached) ?: return null
            return MonitorParser.normalizeCurrentToMa(raw)
        }

        // Probe all paths to find the first readable one
        for (path in CURRENT_SYSFS_PATHS) {
            val raw = sysfsReader.readLong(path)
            if (raw != null) {
                resolvedCurrentPath = path
                Log.d(TAG, "Battery current sysfs path resolved: $path")
                return MonitorParser.normalizeCurrentToMa(raw)
            }
        }
        resolvedCurrentPath = "" // mark as probed, none found
        Log.d(TAG, "No readable sysfs path found for battery current")
        return null
    }

    private suspend fun readCurrentFromUevent(): Int? {
        val content = sysfsReader.readString(UEVENT_PATH) ?: return null
        return MonitorParser.parseBatteryCurrentFromUevent(content)
    }

}
