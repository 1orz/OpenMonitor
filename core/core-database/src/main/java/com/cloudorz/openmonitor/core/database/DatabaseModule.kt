package com.cloudorz.openmonitor.core.database

import android.content.Context
import androidx.room.Room
import com.cloudorz.openmonitor.core.database.dao.ChargeStatDao
import com.cloudorz.openmonitor.core.database.dao.FpsSessionDao
import com.cloudorz.openmonitor.core.database.dao.PowerStatDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): MonitorDatabase {
        return Room.databaseBuilder(
            context,
            MonitorDatabase::class.java,
            "cloud_monitor.db",
        ).addMigrations(*MonitorDatabase.ALL_MIGRATIONS)
            // Only the pre-migration schemas (v1–v4) are wiped; a missing
            // step from v5 on is a bug and must crash rather than silently
            // drop the user's FPS / power history.
            .fallbackToDestructiveMigrationFrom(
                true,
                *MonitorDatabase.DESTRUCTIVE_FROM_VERSIONS,
            )
            // Sideloading an older build can't read a newer schema anyway.
            .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
            .build()
    }

    @Provides
    fun providePowerStatDao(db: MonitorDatabase): PowerStatDao {
        return db.powerStatDao()
    }

    @Provides
    fun provideChargeStatDao(db: MonitorDatabase): ChargeStatDao {
        return db.chargeStatDao()
    }

    @Provides
    fun provideFpsSessionDao(db: MonitorDatabase): FpsSessionDao {
        return db.fpsSessionDao()
    }
}
