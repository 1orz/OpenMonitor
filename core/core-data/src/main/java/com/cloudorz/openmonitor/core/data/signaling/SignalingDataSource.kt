package com.cloudorz.openmonitor.core.data.signaling

import com.cloudorz.openmonitor.core.model.signaling.SignalingMessage
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract the signaling data layer fulfils. The UI subscribes to a
 * read-only [messages] StateFlow holding the most recent N decoded
 * RRC/NAS PDUs (newest last). [start] / [stop] gate the underlying
 * daemon connection so the IPC link isn't held open when no Signaling
 * screen is on top.
 *
 * Production implementation is [DaemonSignalingDataSource]. The older
 * [FakeSignalingDataSource] remains in `core-data` as a unit-test helper;
 * app builds use the daemon IPC stream, whose daemon side may currently be
 * fed by marked fixture records while the real DIAG transport remains parked.
 */
interface SignalingDataSource {
    /**
     * Ring buffer of the last N decoded messages. Newest at the tail so a
     * `LazyColumn` reading the list in order can scroll-to-bottom on each
     * update.
     */
    val messages: StateFlow<List<SignalingMessage>>

    fun start()
    fun stop()

    /**
     * Drop every buffered message. Used by the section ViewModel on
     * Cellular-section teardown (so the buffer doesn't survive
     * across-section re-entry) and by the manual "clear" button on the
     * Signaling tab. Does not affect the underlying subscription — new
     * pushes continue to land normally.
     */
    fun clear()

    /**
     * Refresh: clear the buffer AND ask the daemon to re-run its DCI
     * init handshake. Used to recover from situations where another
     * DIAG consumer hijacked the modem's MD session
     * and left it dangling — our DCI registration stays valid but the
     * modem stops pushing frames, so a clean re-handshake is needed.
     * The Signaling tab's refresh button calls this.
     */
    suspend fun refresh()

    /**
     * Ask the daemon to start a GSMTAPv2 PCAP recording under [dir].
     * Returns the recording id on success (which the caller must pass to
     * [stopPcapRecording]), or a `Result.failure` on IPC error / timeout.
     *
     * The data source layer owns the daemon RPC so the ViewModel doesn't
     * have to depend on `DaemonClient` directly — keeping the tab's DI
     * graph identical between real and fake bindings.
     */
    suspend fun startPcapRecording(dir: String): Result<String>

    /**
     * Stop the recording previously returned by [startPcapRecording] and
     * resolve to the daemon's final stats. The result carries the file
     * path, byte count and record count needed by the post-stop snackbar.
     */
    suspend fun stopPcapRecording(id: String): Result<PcapRecordingResult>

    /**
     * Read a finished capture's bytes back from the daemon so the App can
     * re-home it into public Downloads. The daemon writes captures under
     * its own `data_dir`, unreachable by the App in ADB/shell mode
     * (SELinux), so the bytes are streamed over the IPC channel instead of
     * read off disk directly. [path] is the daemon-reported capture path
     * from [stopPcapRecording]. `Result.failure` on IPC error / timeout.
     */
    suspend fun readPcapExport(path: String): Result<ByteArray>
}
