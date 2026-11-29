package com.cloudorz.openmonitor.feature.events.data

import com.cloudorz.openmonitor.core.data.events.DaemonEventsDataSource
import com.cloudorz.openmonitor.core.data.events.EventsDataSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Binds the daemon-backed events data source to the public
 * [EventsDataSource] contract. The source consumes `cellular_event`
 * push frames published by `daemon-rust/src/events`; the daemon's
 * `OPENMONITOR_EVENTS_SYNTH=1` env var supplies a deterministic
 * synthetic feed during development before a real DIAG decoder run
 * fills the stream.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EventsDataModule {

    @Binds
    @Singleton
    abstract fun bindEventsDataSource(impl: DaemonEventsDataSource): EventsDataSource
}
