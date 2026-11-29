package com.cloudorz.openmonitor.di

import com.cloudorz.openmonitor.BuildConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton

/**
 * Hilt module for application-wide dependencies.
 * ShellExecutor, SysfsReader, PlatformDetector are provided by DataModule in core-data.
 * PermissionManager is provided via @Inject constructor.
 * Database and DAOs are provided by DatabaseModule in core-database.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    @Named("appGitCommit")
    fun provideAppGitCommit(): String = BuildConfig.GIT_COMMIT
}
