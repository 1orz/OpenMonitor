package com.cloudorz.openmonitor.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "fps_thread_samples",
    foreignKeys = [
        ForeignKey(
            entity = FpsSessionEntity::class,
            parentColumns = ["sessionId"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sessionId"), Index("sessionId", "tid")],
)
data class FpsThreadSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val timestamp: Long,
    val tid: Int,
    val name: String,
    val cpuPctX10: Int,
)
