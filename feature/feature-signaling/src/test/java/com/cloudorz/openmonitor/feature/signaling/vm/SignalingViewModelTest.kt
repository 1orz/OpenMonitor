package com.cloudorz.openmonitor.feature.signaling.vm

import android.content.Context
import com.cloudorz.openmonitor.core.data.signaling.SignalingDataSource
import com.cloudorz.openmonitor.core.model.signaling.CellRef
import com.cloudorz.openmonitor.core.model.signaling.Direction
import com.cloudorz.openmonitor.core.model.signaling.Rat
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import com.cloudorz.openmonitor.core.model.signaling.SignalingMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import io.mockk.mockk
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SignalingViewModelTest {

    private lateinit var fakeDataSource: FakeDataSource
    private lateinit var appContext: Context
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fakeDataSource = FakeDataSource()
        appContext = mockk(relaxed = true)
    }

    private fun newViewModel(): SignalingViewModel =
        SignalingViewModel(fakeDataSource, appContext, dispatcher)

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state is empty`() = runTest(dispatcher) {
        val vm = newViewModel()
        assertEquals(emptyList<SignalingMessage>(), vm.uiState.value.messages)
        assertNull(vm.uiState.value.selectedId)
    }

    @Test
    fun `messages forwarded from data source in order`() = runTest(dispatcher) {
        val vm = newViewModel()
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        fakeDataSource.emit(makeMessage(rat = Rat.LTE, hex = "AA"))
        fakeDataSource.emit(makeMessage(rat = Rat.NR5G, hex = "BB"))
        fakeDataSource.emit(makeMessage(rat = Rat.LTE, hex = "CC"))
        advanceUntilIdle()

        val messages = vm.uiState.value.messages
        assertEquals(3, messages.size)
        assertEquals("AA", messages[0].pduHex)
        assertEquals("BB", messages[1].pduHex)
        assertEquals("CC", messages[2].pduHex)

        collectJob.cancel()
    }

    @Test
    fun `select resolves to the matching message`() = runTest(dispatcher) {
        val vm = newViewModel()
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        val msg = makeMessage(rat = Rat.LTE, hex = "DE AD BE EF")
        fakeDataSource.emit(msg)
        advanceUntilIdle()

        vm.select(msg.id)
        advanceUntilIdle()

        val selected = vm.uiState.value.selectedMessage
        assertEquals(msg.id, selected?.id)
        assertEquals("DE AD BE EF", selected?.pduHex)

        collectJob.cancel()
    }

    @Test
    fun `select drops when target message is evicted`() = runTest(dispatcher) {
        val vm = newViewModel()
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        val msg = makeMessage(rat = Rat.LTE, hex = "01")
        fakeDataSource.emit(msg)
        advanceUntilIdle()

        vm.select(msg.id)
        advanceUntilIdle()
        assertEquals(msg.id, vm.uiState.value.selectedMessage?.id)

        // Eviction: replace the buffer with a fresh frame whose ID differs.
        // The selected message must collapse to null rather than pin a
        // stale snapshot in the sheet.
        fakeDataSource.replaceWith(listOf(makeMessage(rat = Rat.LTE, hex = "FF")))
        advanceUntilIdle()

        assertNull(vm.uiState.value.selectedMessage)

        collectJob.cancel()
    }

    @Test
    fun `second record tap while start is in flight is ignored`() = runTest(dispatcher) {
        val vm = newViewModel()
        val collectJob = subscribeOn(this, vm)
        val gate = CompletableDeferred<Result<String>>()
        fakeDataSource.startGate = gate
        advanceUntilIdle()

        vm.toggleRecording()
        vm.toggleRecording()
        advanceUntilIdle()
        assertEquals(1, fakeDataSource.startCalls)
        assertTrue(vm.uiState.value.recording.busy)

        gate.complete(Result.success("rec-1"))
        advanceUntilIdle()

        val rec = vm.uiState.value.recording
        assertTrue(rec.isRecording)
        assertEquals("rec-1", rec.recordingId)
        assertFalse(rec.busy)

        collectJob.cancel()
    }

    @Test
    fun `failed start surfaces error and clears busy`() = runTest(dispatcher) {
        val vm = newViewModel()
        val collectJob = subscribeOn(this, vm)
        fakeDataSource.startGate =
            CompletableDeferred(Result.failure<String>(IllegalStateException("already running")))
        advanceUntilIdle()

        vm.toggleRecording()
        advanceUntilIdle()

        val rec = vm.uiState.value.recording
        assertFalse(rec.isRecording)
        assertFalse(rec.busy)
        assertEquals("already running", rec.errorMessage)

        collectJob.cancel()
    }

    @Test
    fun `search query is case-insensitive and applied after debounce`() = runTest(dispatcher) {
        val vm = newViewModel()
        val collectJob = subscribeOn(this, vm)
        advanceUntilIdle()

        fakeDataSource.emit(makeMessage(rat = Rat.LTE, hex = "AA BB"))
        fakeDataSource.emit(makeMessage(rat = Rat.LTE, hex = "CC DD"))
        advanceUntilIdle()

        vm.setSearchQuery("  cc ")
        // Raw query is reflected immediately for the text field.
        assertEquals("  cc ", vm.searchQuery.value)
        advanceUntilIdle()

        val messages = vm.uiState.value.messages
        assertEquals(1, messages.size)
        assertEquals("CC DD", messages[0].pduHex)

        vm.clearSearchQuery()
        advanceUntilIdle()
        assertEquals(2, vm.uiState.value.messages.size)

        collectJob.cancel()
    }

    private fun subscribeOn(scope: TestScope, vm: SignalingViewModel) = scope.launch {
        vm.uiState.collect { /* sink for SharingStarted.WhileSubscribed */ }
    }

    private class FakeDataSource : SignalingDataSource {
        private val _messages = MutableStateFlow<List<SignalingMessage>>(emptyList())
        override val messages: StateFlow<List<SignalingMessage>> = _messages.asStateFlow()
        override fun start() = Unit
        override fun stop() = Unit
        override fun clear() { _messages.value = emptyList() }
        override suspend fun refresh() = Unit
        /** When set, start awaits this instead of succeeding immediately. */
        var startGate: CompletableDeferred<Result<String>>? = null
        var startCalls = 0
        override suspend fun startPcapRecording(dir: String): Result<String> {
            startCalls++
            return startGate?.await() ?: Result.success("test-id")
        }
        override suspend fun stopPcapRecording(
            id: String,
        ): Result<com.cloudorz.openmonitor.core.data.signaling.PcapRecordingResult> =
            Result.success(
                com.cloudorz.openmonitor.core.data.signaling.PcapRecordingResult(
                    id = id,
                    path = "/tmp/$id.pcap",
                    bytes = 0L,
                    records = 0L,
                )
            )
        override suspend fun readPcapExport(path: String): Result<ByteArray> =
            Result.success(ByteArray(0))
        fun emit(msg: SignalingMessage) {
            _messages.value = _messages.value + msg
        }
        fun replaceWith(list: List<SignalingMessage>) {
            _messages.value = list
        }
    }

    private fun makeMessage(rat: Rat, hex: String): SignalingMessage = SignalingMessage(
        timestamp = System.currentTimeMillis(),
        rat = rat,
        direction = Direction.DOWNLINK,
        channel = RrcChannel.DL_DCCH,
        logCode = 0xB0C0,
        logCodeName = "TEST",
        cell = CellRef(pci = 1, arfcn = 100, rat = rat),
        pduHex = hex,
        pduLengthBytes = hex.replace(" ", "").length / 2,
        messageName = "Test PDU",
    )
}
