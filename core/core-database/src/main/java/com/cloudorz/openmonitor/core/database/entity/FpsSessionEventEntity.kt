package com.cloudorz.openmonitor.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Cellular / system event captured during an FPS recording (session
 * timeline). Added in DB v15. `category` stores
 * `SessionEventCategory.storageName`.
 */
@Entity(
    tableName = "fps_session_events",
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
data class FpsSessionEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val timestamp: Long,
    val category: String,
    val kind: String,
    val label: String,
    val detail: String,
)
