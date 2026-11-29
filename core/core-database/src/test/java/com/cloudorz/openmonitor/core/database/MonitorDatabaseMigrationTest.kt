package com.cloudorz.openmonitor.core.database

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Validates every migration against the exported schemas in
 * `core-database/schemas/` (wired in as unit-test assets by
 * build.gradle.kts), plus the production builder's fallback policy:
 * only the pre-migration schemas may be wiped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MonitorDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        MonitorDatabase::class.java,
    )

    @Test
    fun `migrations cover every step from the oldest supported version`() {
        val starts = MonitorDatabase.ALL_MIGRATIONS.map { it.startVersion }
        val ends = MonitorDatabase.ALL_MIGRATIONS.map { it.endVersion }
        assertEquals((OLDEST_MIGRATABLE until LATEST).toList(), starts)
        assertEquals((OLDEST_MIGRATABLE + 1..LATEST).toList(), ends)
        assertEquals(
            (1 until OLDEST_MIGRATABLE).toList(),
            MonitorDatabase.DESTRUCTIVE_FROM_VERSIONS.toList(),
        )
    }

    @Test
    fun `each single step validates against the next schema`() {
        for (migration in MonitorDatabase.ALL_MIGRATIONS) {
            val name = "step-${migration.startVersion}.db"
            helper.createDatabase(name, migration.startVersion).close()
            helper.runMigrationsAndValidate(name, migration.endVersion, true, migration).close()
        }
    }

    @Test
    fun `every supported version migrates to latest`() {
        for (start in OLDEST_MIGRATABLE until LATEST) {
            val name = "from-$start.db"
            helper.createDatabase(name, start).close()
            helper.runMigrationsAndValidate(name, LATEST, true, *MonitorDatabase.ALL_MIGRATIONS).close()
        }
    }

    @Test
    fun `history survives the full migration chain`() {
        helper.createDatabase(TEST_DB, OLDEST_MIGRATABLE).use { db -> insertV5History(db) }

        helper.runMigrationsAndValidate(TEST_DB, LATEST, true, *MonitorDatabase.ALL_MIGRATIONS).use { db ->
            assertEquals(1L, count(db, "fps_sessions"))
            assertEquals(1L, count(db, "fps_frame_data"))
            assertEquals(1L, count(db, "power_stat_sessions"))
            db.query("SELECT fps, packageName, cycleSource, avgFrameTimeMs FROM fps_frame_data").use { c ->
                c.moveToFirst()
                assertEquals(59.9, c.getDouble(0), 0.001)
                assertEquals("com.example.game", c.getString(1))
                assertEquals(0, c.getInt(2))
                assertEquals(0.0, c.getDouble(3), 0.0)
            }
        }
    }

    @Test
    fun `production builder keeps data from a migratable version`() {
        helper.createDatabase(PROD_DB, OLDEST_MIGRATABLE).use { db -> insertV5History(db) }

        val room = DatabaseModule.provideDatabase(context())
        try {
            val db = room.openHelper.writableDatabase
            assertEquals(LATEST, db.version)
            assertEquals(1L, count(db, "fps_sessions"))
            assertEquals(1L, count(db, "fps_frame_data"))
        } finally {
            room.close()
        }
    }

    @Test
    fun `production builder wipes only the pre-migration schemas`() {
        helper.createDatabase(PROD_DB, OLDEST_MIGRATABLE - 1).use { db ->
            db.execSQL(
                "INSERT INTO fps_sessions (packageName, appName, avgFps, avgPowerW, beginTime, " +
                    "durationSeconds, mode, packageVersion, sessionDesc, viewSize) " +
                    "VALUES ('com.example.game', 'Game', 60.0, 2.5, 1000, 60, 'root', '1.0', '', '')",
            )
        }

        val room = DatabaseModule.provideDatabase(context())
        try {
            val db = room.openHelper.writableDatabase
            assertEquals(LATEST, db.version)
            assertEquals(0L, count(db, "fps_sessions"))
        } finally {
            room.close()
        }
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    /** Rows shaped for the v5 schema (schemas/.../5.json). */
    private fun insertV5History(db: SupportSQLiteDatabase) {
        db.execSQL(
            "INSERT INTO fps_sessions (sessionId, packageName, appName, avgFps, avgPowerW, beginTime, " +
                "durationSeconds, mode, packageVersion, sessionDesc, viewSize) " +
                "VALUES (1, 'com.example.game', 'Game', 60.0, 2.5, 1000, 60, 'root', '1.0', '', '')",
        )
        db.execSQL(
            "INSERT INTO fps_frame_data (sessionId, timestamp, fps, jankCount, bigJankCount, " +
                "maxFrameTimeMs, frameTimesJson, cpuLoad, cpuTemp, gpuLoad, gpuFreqMhz, " +
                "batteryCapacity, batteryCurrentMa, batteryTemp, powerW, cpuCoreLoadsJson, " +
                "cpuCoreFreqsJson, packageName) " +
                "VALUES (1, 1500, 59.9, 1, 0, 33, '[]', 40.0, 45.0, 30.0, 680, 80, -500, 31.5, " +
                "2.4, '[]', '[]', 'com.example.game')",
        )
        db.execSQL(
            "INSERT INTO power_stat_sessions (beginTime, endTime, usedPercent, avgPowerW) " +
                "VALUES (1000, 2000, 5, 1.2)",
        )
    }

    private fun count(db: SupportSQLiteDatabase, table: String): Long =
        db.query("SELECT COUNT(*) FROM $table").use { c ->
            c.moveToFirst()
            c.getLong(0)
        }

    private companion object {
        const val OLDEST_MIGRATABLE = 5
        const val LATEST = 14
        const val TEST_DB = "migration-test.db"
        /** Must match the name in [DatabaseModule.provideDatabase]. */
        const val PROD_DB = "cloud_monitor.db"
    }
}
