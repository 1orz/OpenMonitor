package com.cloudorz.openmonitor.core.data.signaling

import com.cloudorz.openmonitor.core.model.signaling.CellRef
import com.cloudorz.openmonitor.core.model.signaling.Direction
import com.cloudorz.openmonitor.core.model.signaling.Rat
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import com.cloudorz.openmonitor.core.model.signaling.SignalingMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Default cadence for the generator. Matches the spec's "every 500 ms"
 * baseline. Exposed as a constant so tests can override via the
 * `intervalMs` constructor parameter without timing flakiness from
 * coroutine `delay`.
 */
private const val DEFAULT_INTERVAL_MS: Long = 500L

/**
 * Hard cap on the message ring buffer. The buffer is a single global FIFO
 * across *all* protocol families, so a high-volume type (LTE/NR RRC, ML1)
 * evicts sparse types (IMS SIP, NAS) fast. When the user filters to a
 * sparse family they then watch their few messages roll out from under
 * them. 3000 keeps a sparse family alive for several minutes of mixed
 * traffic while staying cheap on heap (each message averages ~1–2 KB once
 * the decoded IE tree is attached).
 */
internal const val MAX_BUFFERED_MESSAGES: Int = 3000

/**
 * Synthetic signaling generator used to scaffold the Signaling tab UI
 * before the daemon IPC transport lands. Emits a small rotation of
 * plausible RRC/NAS messages (`RRC Connection Setup`, `Measurement Report`,
 * NAS attach, etc.) so the screen has something to render and so
 * scroll/filter/expand interactions can be wired up end-to-end.
 *
 * **Replace, don't extend.** Once `DaemonSignalingDataSource` is ready,
 * swap the `@Binds` in `SignalingDataModule` — this class is meant to
 * be deleted in one commit, not kept around as a fallback.
 *
 * Lifecycle: each [start] launches a coroutine on a fresh [SupervisorJob]
 * scope; [stop] cancels and clears the scope. Repeated start/stop is
 * idempotent, mirroring the contract of [CellularRepository].
 */
@Singleton
class FakeSignalingDataSource @Inject constructor() : SignalingDataSource {

    private val _messages = MutableStateFlow<List<SignalingMessage>>(emptyList())
    override val messages: StateFlow<List<SignalingMessage>> = _messages.asStateFlow()

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    private val intervalMs: Long = DEFAULT_INTERVAL_MS

    override fun start() {
        if (job?.isActive == true) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s
        job = s.launch {
            var counter = 0
            while (isActive) {
                appendBounded(nextSample(counter))
                counter++
                delay(intervalMs)
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        scope?.cancel()
        scope = null
    }

    override fun clear() {
        _messages.value = emptyList()
    }

    override suspend fun refresh() {
        // Fake variant: refresh is just a clear — there's no daemon
        // to re-init.
        clear()
    }

    /**
     * Fake PCAP recording: synthesises a deterministic in-memory result so
     * the UI can drive its toggle / snackbar flow without a daemon. The
     * counters tick on every stop so successive recordings produce
     * different-looking summaries in screenshots.
     */
    override suspend fun startPcapRecording(dir: String): Result<String> {
        val id = "fake-${System.currentTimeMillis()}"
        fakeRecordingId = id
        fakeRecordingDir = dir.trimEnd('/')
        return Result.success(id)
    }

    override suspend fun stopPcapRecording(id: String): Result<PcapRecordingResult> {
        val recId = fakeRecordingId ?: return Result.failure(
            IllegalStateException("no fake recording in progress")
        )
        if (recId != id) {
            return Result.failure(IllegalStateException("fake recording id mismatch"))
        }
        fakeStopCount += 1
        val dir = fakeRecordingDir ?: "/data/local/tmp/openmonitor-pcap"
        val result = PcapRecordingResult(
            id = recId,
            path = "$dir/fake-$recId.pcap",
            bytes = 1_024L * fakeStopCount,
            records = 12L * fakeStopCount,
        )
        fakeRecordingId = null
        fakeRecordingDir = null
        return Result.success(result)
    }

    /** Returns a tiny fixed byte blob so UI tests can exercise the
     *  read-back → MediaStore copy path without a daemon. */
    override suspend fun readPcapExport(path: String): Result<ByteArray> {
        return Result.success(byteArrayOf(0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte()))
    }

    private var fakeRecordingId: String? = null
    private var fakeRecordingDir: String? = null
    private var fakeStopCount: Int = 0

    /**
     * Internal test hook: synchronously append a deterministic sample so
     * unit tests don't have to spin a dispatcher. Production callers must
     * stick to [start] / [stop]. Shares the bounded-append helper with the
     * production path so eviction semantics are identical.
     */
    internal fun emitForTest(index: Int) {
        appendBounded(nextSample(index))
    }

    /**
     * Append [msg] to the buffer, evicting oldest entries when the cap
     * would be exceeded. Shared by both the production emitter and the
     * test-only hook so neither path can drift.
     */
    private fun appendBounded(msg: SignalingMessage) {
        _messages.update { current ->
            if (current.size >= MAX_BUFFERED_MESSAGES) {
                current.drop(current.size - MAX_BUFFERED_MESSAGES + 1) + msg
            } else {
                current + msg
            }
        }
    }

    /**
     * Build the message at index [i]. Deterministic — given the same index
     * the same payload comes out — so the unit test can assert on it.
     *
     * The rotation walks through five archetypes (RRC setup, MeasReport,
     * SIB1, NAS attach, NR connection reconfig) which covers all five
     * channels the UI's row template needs to render correctly.
     */
    private fun nextSample(i: Int): SignalingMessage {
        val now = System.currentTimeMillis()
        return when (i % 5) {
            0 -> SignalingMessage(
                timestamp = now,
                rat = Rat.LTE,
                direction = Direction.UPLINK,
                channel = RrcChannel.UL_DCCH,
                logCode = 0xB0C0,
                logCodeName = "LTE_RRC_OTA",
                cell = CellRef(pci = 211, arfcn = 1850, rat = Rat.LTE),
                pduHex = "20 1A 80 41 81 22",
                pduLengthBytes = 6,
                messageName = "RRC Connection Request",
            )
            1 -> SignalingMessage(
                timestamp = now,
                rat = Rat.LTE,
                direction = Direction.DOWNLINK,
                channel = RrcChannel.DL_DCCH,
                logCode = 0xB0C0,
                logCodeName = "LTE_RRC_OTA",
                cell = CellRef(pci = 211, arfcn = 1850, rat = Rat.LTE),
                pduHex = "00 38 22 1A 80 12 F4",
                pduLengthBytes = 7,
                messageName = "RRC Connection Setup",
            )
            2 -> SignalingMessage(
                timestamp = now,
                rat = Rat.LTE,
                direction = Direction.DOWNLINK,
                channel = RrcChannel.BCCH_DL_SCH,
                logCode = 0xB0C1,
                logCodeName = "LTE_RRC_MIB_INFO",
                cell = CellRef(pci = 211, arfcn = 1850, rat = Rat.LTE),
                pduHex = "60 4C 80 00",
                pduLengthBytes = 4,
                messageName = "SystemInformationBlockType1",
            )
            3 -> SignalingMessage(
                timestamp = now,
                rat = Rat.LTE,
                direction = Direction.UPLINK,
                channel = RrcChannel.NAS,
                logCode = 0xB0E2,
                logCodeName = "LTE_NAS_EMM_OTA_OUTGOING",
                cell = CellRef(pci = 211, arfcn = 1850, rat = Rat.LTE),
                pduHex = "07 41 71 08 09 11 22 33 44 55 66 77 88",
                pduLengthBytes = 13,
                messageName = "Attach Request",
            )
            else -> SignalingMessage(
                timestamp = now,
                rat = Rat.NR5G,
                direction = Direction.DOWNLINK,
                channel = RrcChannel.DL_DCCH,
                logCode = 0xB826,
                logCodeName = "NR5G_RRC_OTA",
                cell = CellRef(pci = 437, arfcn = 633984, rat = Rat.NR5G),
                pduHex = "00 04 12 34 56 78 9A",
                pduLengthBytes = 7,
                messageName = "RRCReconfiguration",
            )
        }
    }
}
