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
        ).addMigrations(
            MonitorDatabase.MIGRATION_5_6,
            MonitorDatabase.MIGRATION_6_7,
            MonitorDatabase.MIGRATION_7_8,
            MonitorDatabase.MIGRATION_8_9,
            MonitorDatabase.MIGRATION_9_10,
            MonitorDatabase.MIGRATION_10_11,
            MonitorDatabase.MIGRATION_11_12,
            MonitorDatabase.MIGRATION_12_13,
            MonitorDatabase.MIGRATION_13_14,
            MonitorDatabase.MIGRATION_14_15,
        )
            .fallbackToDestructiveMigration(dropAllTables = true)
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
