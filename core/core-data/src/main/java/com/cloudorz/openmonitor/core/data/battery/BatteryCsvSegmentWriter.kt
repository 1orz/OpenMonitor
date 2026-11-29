package com.cloudorz.openmonitor.core.data.battery

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException

/**
 * Kotlin port of the daemon's `battery/writer.rs` so BASIC mode (no daemon)
 * can produce the exact same archive: append-only CSV segments under
 * `<root>/{charge,discharge}/<start_ts>.csv`, a new segment on the first
 * sample, on a charge ↔ discharge flip, or after [MAX_SEGMENT_MS].
 *
 * [BatteryCsvDataSource] already probes `filesDir/battery`, so charts, the
 * per-app list, screen-on time and the estimate work unchanged on top of it.
 *
 * Not thread-safe; [AppBatteryRecorder] drives it from one coroutine.
 */
class BatteryCsvSegmentWriter(private val root: File) {

    /** One row; field semantics match the daemon's `Sample`. */
    data class Row(
        val timestampMs: Long,
        val isCharging: Boolean,
        val packageName: String,
        val userId: Int,
        val capacity: Int,
        val screenOn: Boolean,
        val tempX10: Int,
        val voltageUv: Long,
        val currentRaw: Long,
    ) {
        /** `voltage × current`, raw units like the daemon (saturating). */
        val powerRaw: Long
            get() {
                val product = voltageUv.toBigInteger() * currentRaw.toBigInteger()
                return when {
                    product > Long.MAX_VALUE.toBigInteger() -> Long.MAX_VALUE
                    product < Long.MIN_VALUE.toBigInteger() -> Long.MIN_VALUE
                    else -> product.toLong()
                }
            }
    }

    private var writer: BufferedWriter? = null
    private var segmentCharging: Boolean = false
    private var segmentStartMs: Long = 0L

    @Throws(IOException::class)
    fun write(row: Row) {
        if (shouldRotate(row)) rotate(row)
        val w = writer ?: return
        w.write(formatLine(row))
        w.newLine()
        // Flush per row, like the daemon: rows arrive every few seconds and
        // a process kill must not lose the buffered tail.
        w.flush()
    }

    fun close() {
        try {
            writer?.flush()
            writer?.close()
        } catch (_: IOException) {
            // Best effort — the file is append-only and flushed per row.
        }
        writer = null
    }

    private fun shouldRotate(row: Row): Boolean {
        if (writer == null) return true
        return segmentCharging != row.isCharging ||
            row.timestampMs - segmentStartMs > MAX_SEGMENT_MS
    }

    private fun rotate(row: Row) {
        close()
        val dir = File(root, if (row.isCharging) BatteryCalibration.CHARGE_DIR else BatteryCalibration.DISCHARGE_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("mkdirs failed: ${dir.path}")
        val file = File(dir, "${row.timestampMs}.csv")
        val isNew = !file.exists() || file.length() == 0L
        val w = BufferedWriter(FileWriter(file, true))
        if (isNew) {
            w.write(CSV_HEADER)
            w.newLine()
        }
        writer = w
        segmentCharging = row.isCharging
        segmentStartMs = row.timestampMs
    }

    companion object {
        /** Same as the daemon's `MAX_SEGMENT_MS`. */
        const val MAX_SEGMENT_MS = 24 * 60 * 60 * 1000L

        const val CSV_HEADER =
            "timestamp,power,packageName,userId,capacity,isDisplayOn,temp,voltage,current"

        /**
         * One CSV line (no terminator). Plain integer `toString()` so the
         * output never depends on the default locale.
         */
        fun formatLine(row: Row): String = buildString {
            append(row.timestampMs).append(',')
            append(row.powerRaw).append(',')
            append(sanitizePackage(row.packageName)).append(',')
            append(row.userId).append(',')
            append(row.capacity).append(',')
            append(if (row.screenOn) 1 else 0).append(',')
            append(row.tempX10).append(',')
            append(row.voltageUv).append(',')
            append(row.currentRaw)
        }

        /** Strip delimiters that would break the 9-column schema. */
        fun sanitizePackage(pkg: String): String =
            pkg.filterNot { it == ',' || it == '\n' || it == '\r' }
    }
}
