package com.cloudorz.openmonitor.feature.signaling.data

import com.cloudorz.openmonitor.core.data.signaling.DaemonSignalingDataSource
import com.cloudorz.openmonitor.core.data.signaling.SignalingDataSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Binds the daemon-backed signaling data source to the public
 * [SignalingDataSource] contract. The source consumes
 * `diag_log_record` frames pushed over the existing daemon IPC
 * channel; until Phase 3.0 stream activation lands, real data only
 * appears when `OPENMONITOR_DIAG_LOG_SYNTH=1` is set in the daemon
 * environment, which publishes a synthesised rotation for dev.
 *
 * `FakeSignalingDataSource` is retained in `core-data` as a unit-test
 * helper and as a reference for the row shape — it is no longer the
 * default UI binding.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SignalingDataModule {

    @Binds
    @Singleton
    abstract fun bindSignalingDataSource(impl: DaemonSignalingDataSource): SignalingDataSource
}
