package com.cloudorz.openmonitor.feature.signal.data

import com.cloudorz.openmonitor.core.data.signal.CellularRepository
import com.cloudorz.openmonitor.core.data.signal.SignalDataSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the live [CellularRepository] to the [SignalDataSource] contract. */
@Module
@InstallIn(SingletonComponent::class)
abstract class SignalModule {
    @Binds
    @Singleton
    abstract fun bindSignalDataSource(impl: CellularRepository): SignalDataSource
}
