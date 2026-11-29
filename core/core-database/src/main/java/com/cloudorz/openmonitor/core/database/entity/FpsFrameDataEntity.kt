package com.cloudorz.openmonitor.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "fps_frame_data",
    foreignKeys = [
        ForeignKey(
            entity = FpsSessionEntity::class,
            parentColumns = ["sessionId"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sessionId")],
)
data class FpsFrameDataEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val timestamp: Long,
    val fps: Double,
    val jankCount: Int,
    val bigJankCount: Int,
    val maxFrameTimeMs: Int,
    val frameTimesJson: String,
    /** Mean present-to-present frame time in the window (ms). Added in DB v13;
     *  `0.0` for rows written before then. */
    val avgFrameTimeMs: Double = 0.0,
    // System metrics collected alongside FPS
    val cpuLoad: Double = 0.0,
    val cpuTemp: Double = 0.0,
    val gpuLoad: Double = 0.0,
    val gpuTemp: Double = 0.0,
    val gpuFreqMhz: Int = 0,
    val batteryCapacity: Int = 0,
    val batteryCurrentMa: Int = 0,
    val batteryTemp: Double = 0.0,
    val powerW: Double = 0.0,
    val cpuCoreLoadsJson: String = "",
    val cpuCoreFreqsJson: String = "",
    val packageName: String = "",
    val ddrFreqMbps: Int = 0,
    val memUsedMb: Int = 0,
    val memTotalMb: Int = 0,
    // Per-cluster cycles/sec (CSV of Longs, index = cluster index).
    // Derived from coreLoads × coreFreqs at sample time so the chart can
    // show "where the work landed" without re-fetching cluster topology.
    val cpuClusterCyclesJson: String = "",
    /** How cycles were measured: 0=estimate, 1=residency, 2=PMU. Added DB v14. */
    val cycleSource: Int = 0,
)
