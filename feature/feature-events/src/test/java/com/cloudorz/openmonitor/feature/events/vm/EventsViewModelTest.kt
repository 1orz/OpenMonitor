package com.cloudorz.openmonitor.feature.events.vm

import com.cloudorz.openmonitor.core.data.events.EventsDataSource
import com.cloudorz.openmonitor.core.model.events.CellularEvent
import com.cloudorz.openmonitor.core.model.events.EventCategory
import com.cloudorz.openmonitor.core.model.events.EventKind
import com.cloudorz.openmonitor.core.model.events.EventOutcome
import com.cloudorz.openmonitor.core.model.events.EventRat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EventsViewModelTest {

    private lateinit var fakeDataSource: FakeDataSource
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fakeDataSource = FakeDataSource()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state is empty`() = runTest(dispatcher) {
        val vm = EventsViewModel(fakeDataSource)
        assertEquals(emptyList<CellularEvent>(), vm.uiState.value.events)
        assertNull(vm.uiState.value.selectedId)
    }

    @Test
    fun `events forwarded from data source in order`() = runTest(dispatcher) {
        val vm = EventsViewModel(fakeDataSource)
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        fakeDataSource.emit(
            makeEvent(category = EventCategory.NAS, kind = EventKind.LTE_ATTACH_REQUEST, ts = 1L),
        )
        fakeDataSource.emit(
            makeEvent(category = EventCategory.RRC, kind = EventKind.LTE_RRC_CONNECTION_SETUP, ts = 2L),
        )
        fakeDataSource.emit(
            makeEvent(category = EventCategory.NAS, kind = EventKind.LTE_ATTACH_ACCEPT, ts = 3L),
        )
        advanceUntilIdle()

        val events = vm.uiState.value.events
        assertEquals(3, events.size)
        assertEquals(EventKind.LTE_ATTACH_REQUEST, events[0].kind)
        assertEquals(EventKind.LTE_RRC_CONNECTION_SETUP, events[1].kind)
        assertEquals(EventKind.LTE_ATTACH_ACCEPT, events[2].kind)

        collectJob.cancel()
    }

    @Test
    fun `select resolves to the matching event`() = runTest(dispatcher) {
        val vm = EventsViewModel(fakeDataSource)
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        val ev = makeEvent(category = EventCategory.NAS, kind = EventKind.LTE_ATTACH_REJECT, ts = 100L)
        fakeDataSource.emit(ev)
        advanceUntilIdle()

        vm.select(ev.id)
        advanceUntilIdle()

        val selected = vm.uiState.value.selectedEvent
        assertEquals(ev.id, selected?.id)
        assertEquals(EventKind.LTE_ATTACH_REJECT, selected?.kind)

        collectJob.cancel()
    }

    @Test
    fun `select drops when target event is evicted`() = runTest(dispatcher) {
        val vm = EventsViewModel(fakeDataSource)
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        val ev = makeEvent(category = EventCategory.NAS, kind = EventKind.LTE_ATTACH_REQUEST, ts = 5L)
        fakeDataSource.emit(ev)
        advanceUntilIdle()

        vm.select(ev.id)
        advanceUntilIdle()
        assertEquals(ev.id, vm.uiState.value.selectedEvent?.id)

        fakeDataSource.replaceWith(
            listOf(makeEvent(category = EventCategory.RRC, kind = EventKind.LTE_RRC_CONNECTION_SETUP, ts = 6L)),
        )
        advanceUntilIdle()

        assertNull(vm.uiState.value.selectedEvent)

        collectJob.cancel()
    }

    private fun subscribeOn(scope: TestScope, vm: EventsViewModel) = scope.launch {
        vm.uiState.collect { /* sink for SharingStarted.WhileSubscribed */ }
    }

    private class FakeDataSource : EventsDataSource {
        private val _events = MutableStateFlow<List<CellularEvent>>(emptyList())
        override val events: StateFlow<List<CellularEvent>> = _events.asStateFlow()
        override fun start() = Unit
        override fun stop() = Unit
        override fun clear() {
            _events.value = emptyList()
        }
        fun emit(ev: CellularEvent) {
            _events.value = _events.value + ev
        }
        fun replaceWith(list: List<CellularEvent>) {
            _events.value = list
        }
    }

    private fun makeEvent(
        category: EventCategory,
        kind: EventKind,
        ts: Long,
    ): CellularEvent = CellularEvent(
        timestampMs = ts,
        rat = EventRat.LTE,
        category = category,
        outcome = EventOutcome.IN_PROGRESS,
        kind = kind,
        summary = "Test event",
        details = JsonObject(emptyMap()),
    )
}
