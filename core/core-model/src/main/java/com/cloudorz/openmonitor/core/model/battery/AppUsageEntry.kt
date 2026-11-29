package com.cloudorz.openmonitor.core.model.battery

import android.graphics.Bitmap

data class AppUsageEntry(
    val packageName: String,
    val appLabel: String,
    val iconBitmap: Bitmap?,
    val avgPowerW: Double,
    val avgTemp: Double,
    val maxTemp: Double,
    val durationMs: Long,
    /**
     * Android multi-user ID the record was attributed to. `0` = primary user
     * / owner, non-zero = a clone (ColorOS 分身 → 999, Work Profile →
     * typically 10). UI layers surface this as a label suffix so cloned apps
     * don't collapse into one row with the host.
     */
    val userId: Int = 0,
)
