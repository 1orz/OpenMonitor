package com.cloudorz.openmonitor.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.cloudorz.openmonitor.core.database.dao.ChargeStatDao
import com.cloudorz.openmonitor.core.database.dao.FpsSessionDao
import com.cloudorz.openmonitor.core.database.dao.PowerStatDao
import com.cloudorz.openmonitor.core.database.entity.ChargeStatRecordEntity
import com.cloudorz.openmonitor.core.database.entity.ChargeStatSessionEntity
import com.cloudorz.openmonitor.core.database.entity.FpsFrameDataEntity
import com.cloudorz.openmonitor.core.database.entity.FpsSessionEntity
import com.cloudorz.openmonitor.core.database.entity.FpsSessionEventEntity
import com.cloudorz.openmonitor.core.database.entity.FpsThreadSampleEntity
import com.cloudorz.openmonitor.core.database.entity.PowerStatRecordEntity
import com.cloudorz.openmonitor.core.database.entity.PowerStatSessionEntity

@Database(
    entities = [
        PowerStatSessionEntity::class,
        PowerStatRecordEntity::class,
        ChargeStatSessionEntity::class,
        ChargeStatRecordEntity::class,
        FpsSessionEntity::class,
        FpsFrameDataEntity::class,
        FpsThreadSampleEntity::class,
        FpsSessionEventEntity::class,
    ],
    version = 15,
    exportSchema = true,
)
abstract class MonitorDatabase : RoomDatabase() {
    abstract fun powerStatDao(): PowerStatDao
    abstract fun chargeStatDao(): ChargeStatDao
    abstract fun fpsSessionDao(): FpsSessionDao

    companion object {
        /** v15: session timeline — cellular / system events captured during an FPS recording. */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS fps_session_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL,
                        category TEXT NOT NULL,
                        kind TEXT NOT NULL,
                        label TEXT NOT NULL,
                        detail TEXT NOT NULL,
                        FOREIGN KEY(sessionId) REFERENCES fps_sessions(sessionId) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_fps_session_events_sessionId ON fps_session_events (sessionId)")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN cycleSource INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN avgFrameTimeMs REAL NOT NULL DEFAULT 0.0")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN cpuClusterCyclesJson TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS fps_thread_samples (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL,
                        tid INTEGER NOT NULL,
                        name TEXT NOT NULL,
                        cpuPctX10 INTEGER NOT NULL,
                        FOREIGN KEY(sessionId) REFERENCES fps_sessions(sessionId) ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_fps_thread_samples_sessionId ON fps_thread_samples (sessionId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_fps_thread_samples_sessionId_tid ON fps_thread_samples (sessionId, tid)")
            }
        }

        /**
         * v10: drop `battery_records`. Battery history is now owned by the
         * Rust daemon and persisted as CSV segments under the daemon's data
         * dir; the Room-backed loop that populated this table was removed
         * with the switch to `BatteryCsvDataSource`.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS index_battery_records_timestamp")
                db.execSQL("DROP INDEX IF EXISTS index_battery_records_packageName")
                db.execSQL("DROP TABLE IF EXISTS battery_records")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN memUsedMb INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN memTotalMb INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN ddrFreqMbps INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE fps_frame_data ADD COLUMN gpuTemp REAL NOT NULL DEFAULT 0.0")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS battery_records (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        capacity INTEGER NOT NULL,
                        currentMa INTEGER NOT NULL,
                        voltageV REAL NOT NULL,
                        powerW REAL NOT NULL,
                        temperatureCelsius REAL NOT NULL,
                        isCharging INTEGER NOT NULL,
                        isScreenOn INTEGER NOT NULL,
                        packageName TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_battery_records_timestamp ON battery_records (timestamp)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_battery_records_packageName ON battery_records (packageName)")
            }
        }

        /**
         * Schema versions with no migration path: v1–v4 predate the first
         * hand-written migration (v1–v2 also shipped under the old
         * `com.cloudorz.monitor` package). Only these may be wiped on
         * upgrade; any other missing migration must fail loudly instead of
         * silently dropping FPS / power history.
         */
        val DESTRUCTIVE_FROM_VERSIONS = intArrayOf(1, 2, 3, 4)

        /** Every migration, oldest first. Declared last so the vals above are initialised. */
        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
        )
    }
}
