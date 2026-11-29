package com.cloudorz.openmonitor.core.model.signal

import com.cloudorz.openmonitor.core.model.PrivilegeMode

/**
 * Single immutable snapshot of cellular state at [timestampMs]. [slots] holds
 * one entry per active SIM, ordered by physical slot index. [device] holds
 * the static device-info block that the UI device tab renders.
 *
 * Battery is intentionally embedded in [DeviceInfo] — the device tab renders
 * battery+hardware+system as one column-of-tables, so the snapshot pre-bakes
 * everything the UI needs without forcing it to compose a separate flow.
 *
 * [augmentation], [baseband], and [capability] are populated by the
 * privileged-mode augmenters (dumpsys / getprop / Shizuku binder); they are
 * null on a stock BASIC snapshot. [accessMode] reflects the privilege tier
 * the snapshot was sampled under so the UI can label the data source.
 */
data class CellularSnapshot(
    val timestampMs: Long = 0L,
    val slots: List<Slot> = emptyList(),
    val activeSlotIndex: Int = 0,
    val device: DeviceInfo = DeviceInfo(),
    val augmentation: TelephonyAugmentation? = null,
    val baseband: BasebandAugmentation? = null,
    val accessMode: PrivilegeMode = PrivilegeMode.BASIC,
    val capability: SourceCapability? = null,
) {
    val activeSlot: Slot? get() = slots.getOrNull(activeSlotIndex)

    val activeCell: Cell? get() = activeSlot?.cell?.takeIf { it.hasId() || it.hasSignal() }

    val activeNeighbors: List<Cell> get() = activeSlot?.ncells.orEmpty()
}

/**
 * Static device info block. Field names mirror the keys rendered on the
 * Device tab one-to-one; values that need OS-specific formatting are
 * pre-formatted by the collector so the ViewModel/UI stay free of `Build.*`
 * and `ActivityManager.*` lookups.
 */
data class DeviceInfo(
    // Battery
    val batteryState: String? = null,
    val batteryTechnology: String? = null,
    val batteryHealth: String? = null,
    val batteryPowerSource: String? = null,
    val batteryPercent: Float? = null,
    val batteryVoltage: Float? = null,
    val batteryTemperature: Float? = null,
    val batteryCapacityMah: Int? = null,

    // Hardware
    val brand: String? = null,
    val model: String? = null,
    val hardware: String? = null,
    val supportedAbis: String? = null,
    val buildId: String? = null,
    val buildDisplay: String? = null,
    val board: String? = null,
    val product: String? = null,
    val device: String? = null,
    val radio: String? = null,
    val serial: String? = null,
    val screenSizeInches: Float? = null,
    val screenWidthPx: Int? = null,
    val screenHeightPx: Int? = null,
    val displayWidthPx: Int? = null,
    val displayHeightPx: Int? = null,
    val screenDensityDpi: Int? = null,
    val screenRefreshHz: Int? = null,
    val ramTotalGb: Float? = null,
    val ramUsedGb: Float? = null,
    val romTotalGb: Float? = null,
    val romUsedGb: Float? = null,

    // System
    val sdkInt: Int? = null,
    val release: String? = null,
    val versionName: String? = null,
    val bootloader: String? = null,
    val javaVm: String? = null,
    val osArchitecture: String? = null,
    val osVersion: String? = null,
    val runtimeVersion: String? = null,
)
