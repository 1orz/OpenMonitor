package com.cloudorz.openmonitor.core.data.ipc

import android.content.Context
import com.cloudorz.openmonitor.core.data.RefreshIntervalProvider
import com.cloudorz.openmonitor.core.data.ScreenStateTracker
import com.cloudorz.openmonitor.daemon.DaemonSnapshot
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.cloudorz.openmonitor.core.data.signaling.PcapRecordingResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Client for the Rust openmonitor-daemon process.
 *
 * Transport: **TCP loopback** `127.0.0.1:9876`. The daemon listens on
 * loopback only; off-device debug clients go through `adb forward`.
 *
 * Authentication has no shared secret (see daemon-rust/src/auth.rs): the
 * daemon looks up the uid owning our socket and only accepts it if the
 * installed APK of this package is signed with the certificate the daemon
 * was built for. A rejected peer gets `auth_fail` with `code = "rejected"`.
 *
 * Hello — protocol-version agreement:
 *
 *   1. C → S    `hello` + `proto_version`
 *   2. S → C    `auth_ok` (with daemon identity)
 *         or    `auth_fail` { code: "rejected" | "protocol", reason,
 *                             daemon_version, git_commit } + close()
 *
 * After `auth_ok` the client sends `subscribe` and the daemon streams
 * snapshot frames at the configured interval.
 *
 * Wire format: `[u32 BE payload_len] [payload_len bytes UTF-8 JSON]`.
 */
@Singleton
class DaemonClient @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val refreshIntervalProvider: RefreshIntervalProvider,
    private val screenStateTracker: ScreenStateTracker,
) {

    companion object {
        private const val TAG = "OM-DaemonClient"
        const val PROTOCOL_VERSION = 7
        private const val MAX_FRAME_BYTES = 1 * 1024 * 1024
        private const val DEFAULT_RPC_TIMEOUT_MS = 3000L
        /**
         * Slightly higher cap for the PCAP export RPCs. The daemon's
         * stop path does a final flush + fsync before responding, which
         * can take a few hundred ms on a long capture; 5 s gives us a
         * comfortable margin while still failing fast if the daemon is
         * actually wedged.
         */
        private const val PCAP_RPC_TIMEOUT_MS = 5000L
        /** Per-chunk timeout for [pcapExportRead]. */
        private const val PCAP_READ_RPC_TIMEOUT_MS = 30_000L
        /** Raw bytes pulled per [pcapExportRead] chunk. Must match the
         *  daemon's MAX_EXPORT_CHUNK_BYTES (256 KiB) — hex-doubled to
         *  512 KiB, safely under the 1 MiB frame cap. */
        private const val PCAP_READ_CHUNK_BYTES = 256 * 1024
        /** Lock / unlock shell out to `settings` a few times plus a binder
         *  round-trip or two on the daemon side. */
        private const val REFRESH_RPC_TIMEOUT_MS = 10_000L
        /** perfetto start waits 500 ms for setup errors; stop waits for the
         *  final flush (daemon bounds it at 15 s). */
        private const val PERFETTO_RPC_TIMEOUT_MS = 20_000L
        private const val TCP_CONNECT_TIMEOUT_MS = 1000
        private const val HANDSHAKE_READ_TIMEOUT_MS = 3000
        /** `auth_fail.code` values sent by the daemon (daemon-rust/src/auth.rs). */
        private const val AUTH_FAIL_REJECTED = "rejected"
        /** Daemon's listener port (bound on 127.0.0.1). */
        const val TCP_PORT = 9876
        const val TCP_HOST = "127.0.0.1"
    }

    /**
     * Categorised connection failure. Callers (specifically [MonitorLauncher])
     * branch on these — `ProtocolMismatch` triggers self-healing kill +
     * respawn, `Rejected` is reported to the user (after at most one respawn
     * of a stale daemon), `IoError` means "not running yet".
     */
    enum class ConnectFailure {
        /** Connection succeeded and hello completed. Not actually a failure. */
        Ok,
        /** TCP connect / read errored before/after the hello. */
        IoError,
        /**
         * Daemon spoke an incompatible wire protocol — `proto_version`
         * disagreed, the daemon answered `auth_fail` with `code = "protocol"`,
         * or (pre-v7 daemon) any other unexpected first reply. Recovery:
         * pkill the stale daemon and respawn.
         */
        ProtocolMismatch,
        /**
         * Daemon refused this app: our uid is not the one it verified, or our
         * APK's signing certificate is not the one it was built for. Details
         * in [lastRejection].
         */
        Rejected,
    }

    /** Details of the daemon's last `auth_fail { code: "rejected" }`. */
    data class Rejection(
        val reason: String,
        val daemonVersion: String,
        val gitCommit: String,
    )

    /** Set on [ConnectFailure.Rejected]; cleared by the next successful connect. */
    @Volatile
    var lastRejection: Rejection? = null
        private set

    /**
     * In-flight RPCs awaiting a `response` frame with the matching id. The
     * reader coroutine fulfils / rejects each deferred when the frame lands.
     */
    private val nextRequestId = AtomicLong(1L)
    private val inFlight = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private var readerJob: Job? = null
    private var intervalWatcherJob: Job? = null
    private var socket: Socket? = null
    private var dataIn: DataInputStream? = null
    private var dataOut: DataOutputStream? = null
    /** Bumped on every connect / disconnect so a reader that outlives its
     *  connection can tell it is stale and must not tear down a newer one. */
    @Volatile private var connGen = 0L

    // Desired daemon topic flags. The daemon keeps them per process in
    // memory (all off at startup), so the full set is re-sent on every
    // connect — see [setTopics] / [sendTopics].
    private val topicsLock = Any()
    private var wantThermalZones = false
    private var wantProcTop = false
    private var wantThreadsPid = 0

    // Per-owner subsystem interest (see [setInterest]). Like topics it is
    // per connection on the daemon side, so it is replayed on every connect.
    private val interestLock = Any()
    private val interestByOwner = HashMap<String, Set<String>>()
    /** Effective interest last written on the current connection; `null` =
     *  everything, which is also what a fresh connection starts with. */
    private var sentInterest: Set<String>? = null

    private val json = DaemonWireJson

    init {
        // Forward screen on/off as it happens: the daemon otherwise only
        // notices screen-on at its next (slow, screen-off) power probe, and
        // stays at the idle cadence until then. Replayed on every connect.
        scope.launch {
            screenStateTracker.interactive.collect {
                try {
                    sendScreen()
                } catch (e: Exception) {
                    Log.d(TAG, "sendScreen failed (best-effort): $e")
                }
            }
        }
    }

    private val _snapshots = MutableSharedFlow<DaemonSnapshot>(
        replay = 1,
        extraBufferCapacity = 8,
    )
    val snapshots: SharedFlow<DaemonSnapshot> = _snapshots.asSharedFlow()

    /** Daemon-pushed DIAG indications. Each frame carries a `source` tag
     *  (sig_info / sys_info / serving_system / rf_band) and a typed
     *  payload — the App's [DiagRepository] re-uses the same JSON
     *  decoders the one-shot `diag_query` responses already use. The
     *  flow is hot; collectors subscribe via Lifecycle and don't have
     *  to drive request/response themselves. */
    private val _diagIndications = MutableSharedFlow<DiagIndicationFrame>(
        replay = 0,
        extraBufferCapacity = 64,
    )
    val diagIndications: SharedFlow<DiagIndicationFrame> = _diagIndications.asSharedFlow()

    /** Daemon-pushed `DiagLogRecord` push frames (signaling tab). Hot flow;
     *  `DaemonSignalingDataSource` subscribes once and bounds its own
     *  ring buffer. `extraBufferCapacity` is sized for ~5 s of headroom
     *  at the expected real-modem rate (~50 frames/s of RRC + NAS). */
    private val _diagLogRecords = MutableSharedFlow<DiagLogRecordFrame>(
        replay = 0,
        extraBufferCapacity = 256,
    )
    val diagLogRecords: SharedFlow<DiagLogRecordFrame> = _diagLogRecords.asSharedFlow()

    /** Daemon-pushed `CellularEvent` push frames (events tab). Hot flow;
     *  `DaemonEventsDataSource` subscribes once and bounds its own ring
     *  buffer. Event rate is far lower than the signaling stream (one row
     *  per recognised NAS / RRC transition), so the buffer is sized
     *  modestly. */
    private val _cellularEvents = MutableSharedFlow<CellularEventFrame>(
        replay = 0,
        extraBufferCapacity = 256,
    )
    val cellularEvents: SharedFlow<CellularEventFrame> = _cellularEvents.asSharedFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Identity captured from the `auth_ok` handshake; null while disconnected. */
    data class DaemonInfo(
        val daemonVersion: String,
        val gitCommit: String,
        val runner: String, // "root" | "shell"
        /**
         * Daemon's own classification of how it was launched:
         * "libsu" / "kernelsu" / "magisk" / "root" / "shizuku" / "adb" /
         * "sui" / "shell" / "unknown". Source of truth for the Daemon-detail
         * UI — replaces the App's local "which button did the user press"
         * memory which can mismatch the actual transport (e.g. user picks
         * Shizuku, but Shizuku itself runs on top of sui).
         */
        val launcher: String,
        val pid: Int,
        val startTimeEpochMs: Long,
    )

    private val _daemonInfo = MutableStateFlow<DaemonInfo?>(null)
    val daemonInfo: StateFlow<DaemonInfo?> = _daemonInfo.asStateFlow()

    /**
     * Try to connect to the daemon. Convenience wrapper around [connectDetailed]
     * that throws away the failure category — kept so existing call sites
     * (`if (daemonClient.connect()) ...`) don't break. Use [connectDetailed]
     * when the caller needs to react to a specific failure (e.g.
     * `ProtocolMismatch` triggering daemon restart).
     */
    suspend fun connect(): Boolean = connectDetailed() == ConnectFailure.Ok

    /**
     * Connect + hello; returns the categorised outcome. See [ConnectFailure].
     * Idempotent: if a connection already exists this returns `Ok` without
     * touching the wire.
     */
    suspend fun connectDetailed(): ConnectFailure = connectMutex.withLock {
        if (_connected.value && socket != null) {
            return@withLock ConnectFailure.Ok
        }
        disconnect()
        lastRejection = null

        val sock = Socket()
        try {
            sock.connect(InetSocketAddress(TCP_HOST, TCP_PORT), TCP_CONNECT_TIMEOUT_MS)
            // Frames are small request/response JSON; don't let Nagle hold a
            // frame back waiting for the daemon's delayed ACK.
            sock.tcpNoDelay = true
        } catch (e: IOException) {
            Log.d(TAG, "tcp connect failed: ${e.message}")
            runCatching { sock.close() }
            return@withLock ConnectFailure.IoError
        }

        Log.i(TAG, "connecting to tcp $TCP_HOST:$TCP_PORT")
        sock.soTimeout = HANDSHAKE_READ_TIMEOUT_MS
        val din = DataInputStream(sock.inputStream)
        val dout = DataOutputStream(sock.outputStream)

        val outcome = runHello(din, dout)
        if (outcome != ConnectFailure.Ok) {
            runCatching { sock.close() }
            return@withLock outcome
        }

        // Drop the long handshake timeout now that we're streaming snapshots.
        sock.soTimeout = 0
        val gen = synchronized(this) {
            connGen++
            socket = sock
            dataIn = din
            dataOut = dout
            connGen
        }

        try {
            sendCmd("""{"cmd":"subscribe","interval_ms":${refreshIntervalProvider.intervalMs.value}}""")
            // Replay topic flags: a fresh (restarted) daemon starts with all
            // topics off, and setTopics() calls made while disconnected were
            // never delivered.
            sendTopics()
            // Fresh connection = interested in everything; only narrow it
            // when some owner asked to.
            sendInterest(resetConnection = true)
            sendScreen()
        } catch (e: IOException) {
            Log.w(TAG, "post-hello write failed: ${e.message}")
            disconnect()
            return@withLock ConnectFailure.IoError
        }
        startReader(gen, din)
        startIntervalWatcher()
        // Publish `connected` last, so collectors reacting to it (stream
        // re-subscribes, topic holders) find the reader already running —
        // and only if the reader hasn't already torn this connection down.
        synchronized(this) {
            if (gen != connGen) return@withLock ConnectFailure.IoError
            _connected.value = true
        }
        ConnectFailure.Ok
    }

    /**
     * Re-issue `subscribe` to the daemon whenever the user picks a new
     * refresh-interval ordinal. Daemon's `ClientCmd::Subscribe` overwrites the
     * stored interval (verified at `daemon-rust/src/ipc.rs:294`), so a single
     * frame is enough — no reconnect, no flow restart on the client side.
     *
     * `drop(1)` skips the StateFlow's initial value: we already sent that one
     * synchronously above and don't want a duplicate Subscribe right after.
     */
    private fun startIntervalWatcher() {
        intervalWatcherJob?.cancel()
        intervalWatcherJob = scope.launch {
            refreshIntervalProvider.intervalMs.drop(1).collect { ms ->
                if (!_connected.value) return@collect
                Log.i(TAG, "interval changed → resubscribing at ${ms}ms")
                sendCmd("""{"cmd":"subscribe","interval_ms":$ms}""")
            }
        }
    }

    /**
     * Send `hello` and read the daemon's verdict on the freshly-connected
     * stream. On success returns [ConnectFailure.Ok] with daemon info
     * already populated. On any failure the caller is responsible for
     * closing the socket.
     */
    private fun runHello(
        din: DataInputStream,
        dout: DataOutputStream,
    ): ConnectFailure {
        // 1. C → S: hello. A rejected peer gets auth_fail without the daemon
        // reading this, so a failed write may still leave a frame to read.
        val helloPayload = buildJsonObject {
            put("cmd", "hello")
            put("proto_version", PROTOCOL_VERSION)
        }
        val helloWriteError = try {
            writeFrame(dout, json.encodeToString(JsonObject.serializer(), helloPayload))
            null
        } catch (e: IOException) {
            e
        }

        // 2. S → C: auth_ok | auth_fail
        val raw = try {
            readFrame(din)
        } catch (e: IOException) {
            Log.w(TAG, "hello failed: ${(helloWriteError ?: e).message}")
            return ConnectFailure.IoError
        } ?: run {
            Log.w(TAG, "daemon closed before auth_ok")
            return ConnectFailure.IoError
        }

        val element = try {
            json.parseToJsonElement(raw)
        } catch (e: Exception) {
            Log.w(TAG, "hello reply parse failed: ${e.message}")
            return ConnectFailure.IoError
        }

        when (val type = element.jsonObject["type"]?.jsonPrimitive?.content) {
            "auth_ok" -> {
                if (helloWriteError != null) {
                    Log.w(TAG, "hello write failed: ${helloWriteError.message}")
                    return ConnectFailure.IoError
                }
                val frame = json.decodeFromJsonElement(DaemonFrame.AuthOk.serializer(), element)
                if (frame.version != PROTOCOL_VERSION) {
                    Log.w(TAG, "proto version mismatch daemon=${frame.version} client=$PROTOCOL_VERSION")
                    return ConnectFailure.ProtocolMismatch
                }
                lastRejection = null
                _daemonInfo.value = DaemonInfo(
                    daemonVersion = frame.daemonVersion,
                    gitCommit = frame.gitCommit,
                    runner = frame.runner,
                    launcher = frame.launcher,
                    pid = frame.pid,
                    startTimeEpochMs = frame.startTimeMs,
                )
                Log.i(TAG,
                    "connected via tcp $TCP_HOST:$TCP_PORT " +
                        "(proto v${frame.version}, daemon v${frame.daemonVersion}@${frame.gitCommit}, " +
                        "runner=${frame.runner}, launcher=${frame.launcher}, pid=${frame.pid})"
                )
                return ConnectFailure.Ok
            }
            "auth_fail" -> {
                val frame = json.decodeFromJsonElement(DaemonFrame.AuthFail.serializer(), element)
                // Pre-v7 daemons send no code; their auth_fail (HMAC / hello
                // parse) means "stale daemon" just like code = "protocol".
                if (frame.code == AUTH_FAIL_REJECTED) {
                    Log.e(TAG,
                        "daemon v${frame.daemonVersion}@${frame.gitCommit} rejected this app: ${frame.reason}"
                    )
                    lastRejection = Rejection(frame.reason, frame.daemonVersion, frame.gitCommit)
                    return ConnectFailure.Rejected
                }
                Log.w(TAG, "daemon auth_fail (code=${frame.code}): ${frame.reason}")
                return ConnectFailure.ProtocolMismatch
            }
            else -> {
                // e.g. a v6 daemon's `server_hello`.
                Log.w(TAG, "unexpected first frame type: $type — treating as protocol mismatch")
                return ConnectFailure.ProtocolMismatch
            }
        }
    }

    fun requestExit() {
        sendCmdAsync("""{"cmd":"exit"}""", tag = "requestExit")
    }

    /**
     * Synchronously write `cmd:exit` to the daemon and return when the bytes
     * have been flushed to the socket. The daemon's main loop ticks ~200 ms
     * checking `exit_flag`, so the listener (and TCP binding) goes away
     * within a few hundred ms after this returns.
     *
     * Use this from the privilege-mode-relaunch path where calling [disconnect]
     * before the exit cmd makes it to the wire is the bug we're working
     * around: [requestExit] is fire-and-forget on a coroutine, so it loses
     * the race against an immediately-following [disconnect].
     */
    suspend fun requestExitBlocking() = withContext(Dispatchers.IO) {
        try {
            sendCmd("""{"cmd":"exit"}""")
        } catch (e: Exception) {
            Log.d(TAG, "requestExitBlocking failed: ${e.message}")
        }
    }

    /**
     * Ask the daemon to start its app-liveness watchdog. While running, the
     * daemon polls `pidof` for this package every 5 s and broadcasts
     * `WATCHDOG_RESTART` to [BootReceiver] if the app process disappears,
     * which re-starts [FloatMonitorService] when `float_service_active` is
     * persisted. Best-effort; silently no-ops if not connected.
     */
    fun startWatchdog() {
        sendCmdAsync("""{"cmd":"watchdog_start"}""", tag = "startWatchdog")
    }

    /** Stop the daemon-side watchdog. Best-effort. */
    fun stopWatchdog() {
        sendCmdAsync("""{"cmd":"watchdog_stop"}""", tag = "stopWatchdog")
    }

    /**
     * Push the user's battery-recording preference to the daemon. Fire-and-forget —
     * the daemon persists the flag durably to its own data dir and parks its
     * sampler when disabled, so we don't need a response here. A no-op when
     * disconnected; on reconnect the caller should replay via
     * [BatteryRepository.syncRecordingStateToDaemon].
     */
    fun setBatteryRecording(enabled: Boolean) {
        val payload = buildJsonObject {
            put("cmd", "set_battery_recording")
            put("enabled", enabled)
        }
        sendCmdAsync(json.encodeToString(JsonObject.serializer(), payload), tag = "setBatteryRecording")
    }

    /**
     * Read the daemon's current recording flag. Used for cross-checking /
     * diagnostics — the app owns the source-of-truth flag itself in
     * SharedPreferences and just replays it on connect. Returns false if the
     * RPC fails, times out, or the payload is malformed.
     */
    suspend fun getBatteryRecording(): Boolean {
        return try {
            val data = sendRequest("get_battery_recording", JsonObject(emptyMap()))
            data.jsonObject["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        } catch (e: Exception) {
            Log.d(TAG, "getBatteryRecording failed: ${e.message}")
            false
        }
    }

    /**
     * Delete every persisted battery CSV segment on disk. Returns the
     * number of files the daemon removed (0 on empty or error). Safe to
     * call while recording is active — the sampler drops its open writer
     * on the next tick and starts a fresh segment.
     */
    suspend fun clearBatteryHistory(): Int {
        return try {
            val data = sendRequest("clear_battery_history", JsonObject(emptyMap()))
            data.jsonObject["removed_files"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            Log.d(TAG, "clearBatteryHistory failed: ${e.message}")
            0
        }
    }

    /**
     * Wipe every `*.log` segment across both candidate logtap dirs (the
     * root-mode `<filesDir>/logs` and the shell-mode `/data/local/tmp/...`).
     * The app uid hits SELinux denials when trying to unlink stale entries
     * left under `/data/local/tmp` from a previous shell-mode daemon run,
     * so we route the unlink through the daemon. Returns the number of
     * files actually removed (0 on empty or IPC error).
     */
    suspend fun clearAllLogs(): Int {
        return try {
            val data = sendRequest("clear_all_logs", JsonObject(emptyMap()))
            data.jsonObject["removed_files"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            Log.d(TAG, "clearAllLogs failed: ${e.message}")
            0
        }
    }

    /**
     * Push the app's persisted log-level preference to the daemon. The
     * daemon's logtap drops entries below this priority before they reach
     * disk. Fire-and-forget — call on every successful connect so a fresh
     * daemon (or one whose `MIN_PRIORITY` was reset by a restart) snaps
     * back to the user's choice. Scale: 0=V, 1=D, 2=I, 3=W, 4=E.
     */
    fun setLogLevel(priority: Int) {
        val payload = buildJsonObject {
            put("cmd", "set_log_level")
            put("priority", priority.coerceIn(0, 4))
        }
        sendCmdAsync(payload.toString(), "set_log_level")
    }

    /**
     * Probe whether the daemon's cellular DIAG subsystem is reachable.
     * Returns the raw `session_status` JSON (per
     * `daemon-rust/src/diag/json.rs`) on success, or `null`
     * if the RPC failed / DIAG init failed (no QRTR support, modem
     * offline, sepolicy denial). The daemon lazy-initialises the
     * QrtrSocket on first call and reuses it across IPC clients.
     */
    suspend fun diagStatus(): JsonObject? {
        return try {
            val data = sendRequest("diag_status", JsonObject(emptyMap()))
            data.jsonObject
        } catch (e: Exception) {
            Log.d(TAG, "diagStatus failed: ${e.message}")
            null
        }
    }

    /**
     * Subscribe this connection to NAS indication push frames. Every
     * subsequent indication arrives via [diagIndications] until
     * [diagUnsubscribe] is called or the connection drops.
     */
    suspend fun diagSubscribe(): Boolean {
        return try {
            sendRequest("diag_subscribe", JsonObject(emptyMap()))
            true
        } catch (e: Exception) {
            Log.d(TAG, "diagSubscribe failed: ${e.message}")
            false
        }
    }

    suspend fun diagUnsubscribe(): Boolean {
        return try {
            sendRequest("diag_unsubscribe", JsonObject(emptyMap()))
            true
        } catch (e: Exception) {
            Log.d(TAG, "diagUnsubscribe failed: ${e.message}")
            false
        }
    }

    /**
     * Rebind the daemon's DIAG sockets to the modem's current
     * NAS/DMS ports. Use after a modem reset / RAT change makes
     * existing queries time out repeatedly. Returns `true` on
     * success; the caller still needs to re-issue [diagSubscribe]
     * afterwards if it had been subscribed.
     */
    suspend fun diagRefresh(): Boolean {
        return try {
            sendRequest("diag_refresh", JsonObject(emptyMap()))
            true
        } catch (e: Exception) {
            Log.d(TAG, "diagRefresh failed: ${e.message}")
            false
        }
    }

    /**
     * Issue a synchronous QMI query through the daemon. Returns the
     * decoded payload on success or `null` on failure (RPC timeout,
     * unknown service/message, modem error). Service / message
     * vocabulary is daemon-side; see `qmi-fields-v3.md` §7 for the
     * complete list (e.g. `nas`/`signal_info`, `dms`/`ids`,
     * `dms`/`band_capabilities`).
     */
    suspend fun diagQuery(service: String, message: String): JsonObject? {
        return try {
            val args = buildJsonObject {
                put("service", service)
                put("message", message)
            }
            val data = sendRequest("diag_query", args)
            data.jsonObject
        } catch (e: Exception) {
            Log.d(TAG, "diagQuery $service/$message failed: ${e.message}")
            null
        }
    }

    /**
     * Start a GSMTAPv2 PCAP recording on the daemon. The daemon writes
     * the file under its own `data_dir` (the path the daemon was
     * launched with) — we do not pass a directory because the IPC enum
     * `ClientCmd::PcapExportStart` only carries an `id`, and the daemon
     * picks the path via `pcap_writer::default_path(data_dir)`.
     *
     * Returns the absolute path the daemon picked, or `null` if the
     * RPC timed out / failed / replied without a `path` field.
     *
     * Wraps [sendRequest] in [withTimeoutOrNull] so the UI never blocks
     * its toggle on an unresponsive daemon (e.g. when the socket has
     * silently died mid-session and the reader hasn't noticed yet).
     */
    suspend fun pcapExportStart(): PcapRecordingResult? {
        return withTimeoutOrNull(PCAP_RPC_TIMEOUT_MS) {
            try {
                val data = sendRequest(
                    "pcap_export_start",
                    JsonObject(emptyMap()),
                    timeoutMs = PCAP_RPC_TIMEOUT_MS,
                )
                val obj = data.jsonObject
                val path = obj["path"]?.jsonPrimitive?.contentOrNull
                    ?: return@withTimeoutOrNull null
                // Daemon's start reply only carries `path`; we mirror the
                // path back into `id` so the stop side has a stable
                // recording identifier without inventing one client-side.
                PcapRecordingResult(id = path, path = path, bytes = 0L, records = 0L)
            } catch (e: Exception) {
                Log.w(TAG, "pcapExportStart failed: ${e.message}")
                null
            }
        }
    }

    /**
     * Stop the active PCAP recording. The daemon does not require a
     * client-side id here (it tracks at most one active recording) — the
     * [id] parameter is accepted purely so the data-source layer can
     * thread the start-time id through for symmetry. Returns the final
     * stats `{path, bytes, records}` the daemon hands back, or `null`
     * on RPC failure / timeout.
     */
    suspend fun pcapExportStop(id: String): PcapRecordingResult? {
        return withTimeoutOrNull(PCAP_RPC_TIMEOUT_MS) {
            try {
                val data = sendRequest(
                    "pcap_export_stop",
                    JsonObject(emptyMap()),
                    timeoutMs = PCAP_RPC_TIMEOUT_MS,
                )
                val obj = data.jsonObject
                val path = obj["path"]?.jsonPrimitive?.contentOrNull
                    ?: return@withTimeoutOrNull null
                val bytes = obj["bytes"]?.jsonPrimitive?.longOrNull ?: 0L
                val records = obj["records"]?.jsonPrimitive?.longOrNull ?: 0L
                PcapRecordingResult(id = id, path = path, bytes = bytes, records = records)
            } catch (e: Exception) {
                Log.w(TAG, "pcapExportStop failed: ${e.message}")
                null
            }
        }
    }

    /**
     * Read a finished capture file back over the IPC socket. The daemon
     * writes `.pcap` files under its own `data_dir`, which the App can't
     * reach directly in ADB/shell mode (SELinux) — so we stream the bytes
     * through the existing channel and let the App re-home them into public
     * Downloads. The daemon validates [path] is under `<data_dir>/captures/`.
     *
     * Chunked: the IPC frame layer caps a single frame at ~1 MiB and hex
     * doubles the payload, so we pull [PCAP_READ_CHUNK_BYTES] at a time and
     * concatenate until the daemon's reported total `size` is reached.
     *
     * Returns the fully-assembled file bytes, or `null` on RPC failure /
     * timeout / a malformed reply.
     */
    suspend fun pcapExportRead(path: String): ByteArray? {
        val buf = java.io.ByteArrayOutputStream()
        return if (readDaemonFile("pcap_export_read", path, buf)) buf.toByteArray() else null
    }

    /**
     * Chunked read-back loop shared by the pcap and Perfetto exports: pull
     * [PCAP_READ_CHUNK_BYTES] at a time into [out] until the daemon's
     * reported total `size` is reached. `false` on RPC failure / timeout /
     * a malformed reply.
     */
    private suspend fun readDaemonFile(cmd: String, path: String, out: OutputStream): Boolean {
        return try {
            var offset = 0L
            var total = -1L
            while (true) {
                val data = sendRequest(
                    cmd,
                    buildJsonObject {
                        put("path", path)
                        put("offset", offset)
                        put("len", PCAP_READ_CHUNK_BYTES)
                    },
                    timeoutMs = PCAP_READ_RPC_TIMEOUT_MS,
                )
                val obj = data.jsonObject
                if (total < 0) total = obj["size"]?.jsonPrimitive?.longOrNull ?: return false
                val hexStr = obj["data_hex"]?.jsonPrimitive?.contentOrNull ?: return false
                val chunk = decodeHexBytes(hexStr)
                if (chunk.isEmpty()) break
                out.write(chunk)
                offset += chunk.size
                if (offset >= total) break
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "$cmd failed: ${e.message}")
            false
        }
    }

    // -- refresh rate (daemon-rust/src/refresh.rs) --------------------------------

    /** Refresh-rate panel state, or `null` when the daemon is unreachable. */
    suspend fun refreshRateState(): RefreshRateState? =
        refreshRateRpc("refresh_rate_state")
            .onFailure { Log.d(TAG, "refreshRateState failed: ${it.message}") }
            .getOrNull()

    /** Pin the display to [hz]; the failure message carries the daemon's reason. */
    suspend fun refreshRateLock(hz: Int): Result<RefreshRateState> =
        refreshRateRpc("refresh_rate_lock", buildJsonObject { put("hz", hz) })

    suspend fun refreshRateUnlock(): Result<RefreshRateState> = refreshRateRpc("refresh_rate_unlock")

    suspend fun refreshRateSetLtpo(enabled: Boolean): Result<RefreshRateState> =
        refreshRateRpc("refresh_rate_set_ltpo", buildJsonObject { put("enabled", enabled) })

    private suspend fun refreshRateRpc(
        cmd: String,
        args: JsonObject = JsonObject(emptyMap()),
    ): Result<RefreshRateState> = runCatching {
        json.decodeFromJsonElement(RefreshRateState.serializer(), sendRequest(cmd, args, REFRESH_RPC_TIMEOUT_MS))
    }

    // -- Perfetto trace (daemon-rust/src/perfetto.rs) -----------------------------

    /** Start a system trace; success carries the daemon-side trace path. */
    suspend fun perfettoStart(): Result<String> = runCatching {
        sendRequest("perfetto_start", timeoutMs = PERFETTO_RPC_TIMEOUT_MS)
            .jsonObject["path"]!!.jsonPrimitive.content
    }

    /** Stop and finalize the trace; success carries the daemon-side path. */
    suspend fun perfettoStop(): Result<String> = runCatching {
        sendRequest("perfetto_stop", timeoutMs = PERFETTO_RPC_TIMEOUT_MS)
            .jsonObject["path"]!!.jsonPrimitive.content
    }

    /** Elapsed ms of the running trace; `null` when none is running or unreachable. */
    suspend fun perfettoElapsedMs(): Long? = runCatching {
        val obj = sendRequest("perfetto_status").jsonObject
        if (obj["recording"]?.jsonPrimitive?.booleanOrNull == true) {
            obj["elapsed_ms"]?.jsonPrimitive?.longOrNull
        } else {
            null
        }
    }.getOrNull()

    /** Stream a finished trace into [out]. Traces can run to hundreds of MB,
     *  so unlike [pcapExportRead] nothing is buffered in memory. */
    suspend fun perfettoRead(path: String, out: OutputStream): Boolean =
        readDaemonFile("perfetto_read", path, out)

    /**
     * Fire-and-forget send that always dispatches to the IO pool. Must be
     * used for any sendCmd call reachable from the main thread — raw
     * `Socket.getOutputStream().write()` hits `NetworkOnMainThreadException`
     * on Android otherwise.
     */
    private fun sendCmdAsync(jsonStr: String, tag: String) {
        scope.launch {
            try {
                sendCmd(jsonStr)
            } catch (e: Exception) {
                Log.d(TAG, "$tag failed (best-effort): $e")
            }
        }
    }

    /**
     * Update per-topic subscription flags on the daemon. Each parameter is
     * nullable — `null` leaves the current flag untouched, so callers can
     * flip one topic without resetting the others. Fire-and-forget; the
     * daemon does not respond.
     *
     * The client remembers the desired flags and always sends the full set,
     * read at write time: async sends that race each other converge on the
     * latest state, and [connectDetailed] replays it on every new connection
     * (the daemon's topic store does not survive a daemon restart).
     */
    fun setTopics(
        thermalZones: Boolean? = null,
        procTop: Boolean? = null,
        threadsPid: Int? = null,
    ) {
        if (thermalZones == null && procTop == null && threadsPid == null) return
        synchronized(topicsLock) {
            if (thermalZones != null) wantThermalZones = thermalZones
            if (procTop != null) wantProcTop = procTop
            if (threadsPid != null) wantThreadsPid = threadsPid
        }
        // Must not block the calling thread — subscription start/stop is
        // often driven off Flow.onStart/onCompletion, which run on the
        // collector's dispatcher (typically Main for Compose).
        scope.launch {
            try {
                sendTopics()
            } catch (e: Exception) {
                Log.d(TAG, "setTopics failed (best-effort): $e")
            }
        }
    }

    /**
     * Declare which daemon subsystems [owner] needs ([DaemonInterest] names),
     * or `null` to withdraw its declaration. The daemon gets the union over
     * all owners and skips collectors nobody needs; with no owner at all it
     * samples everything, as before `set_interest` existed. Fire-and-forget,
     * replayed on reconnect.
     */
    fun setInterest(owner: String, subsystems: Set<String>?) {
        synchronized(interestLock) {
            if (subsystems == null) interestByOwner.remove(owner)
            else interestByOwner[owner] = subsystems.toSet()
        }
        scope.launch {
            try {
                sendInterest(resetConnection = false)
            } catch (e: Exception) {
                Log.d(TAG, "setInterest failed (best-effort): $e")
            }
        }
    }

    /**
     * Write the effective interest if it differs from what this connection
     * already has. No-op while disconnected. [resetConnection] marks a new
     * connection, whose daemon-side state is the "everything" default.
     */
    @Synchronized
    private fun sendInterest(resetConnection: Boolean) {
        if (resetConnection) sentInterest = null
        val out = dataOut ?: return
        val effective = synchronized(interestLock) {
            DaemonInterest.effective(interestByOwner.values)
        }
        if (effective == sentInterest) return
        val payload = buildJsonObject {
            put("cmd", "set_interest")
            if (effective != null) {
                putJsonArray("subsystems") { effective.sorted().forEach { add(it) } }
            }
        }
        writeFrame(out, json.encodeToString(JsonObject.serializer(), payload))
        sentInterest = effective
        Log.i(TAG, "interest → ${effective ?: "all"}")
    }

    /** Write the app's current screen state. No-op while disconnected. */
    @Synchronized
    private fun sendScreen() {
        val out = dataOut ?: return
        val payload = buildJsonObject {
            put("cmd", "set_screen")
            put("on", screenStateTracker.interactive.value)
        }
        writeFrame(out, json.encodeToString(JsonObject.serializer(), payload))
    }

    /** Write the current desired topic flags. No-op while disconnected. */
    @Synchronized
    private fun sendTopics() {
        val out = dataOut ?: return
        val payload = synchronized(topicsLock) {
            buildJsonObject {
                put("cmd", "set_topics")
                put("thermal_zones", wantThermalZones)
                put("proc_top", wantProcTop)
                put("threads_pid", wantThreadsPid)
            }
        }
        writeFrame(out, json.encodeToString(JsonObject.serializer(), payload))
    }

    /**
     * Issue a correlated RPC to the daemon. Returns the `data` field from
     * the `response` frame. Throws [IllegalStateException] if the daemon
     * replied with `ok: false`, or [kotlinx.coroutines.TimeoutCancellationException]
     * if no reply arrives within [timeoutMs].
     *
     * Callers should JSON-decode the returned element themselves — we keep
     * the wire format decoupled so each RPC's payload shape can evolve
     * without touching this layer.
     */
    suspend fun sendRequest(
        cmd: String,
        args: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = DEFAULT_RPC_TIMEOUT_MS,
    ): JsonElement {
        val reqId = nextRequestId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        inFlight[reqId] = deferred

        val payload = buildJsonObject {
            put("cmd", cmd)
            put("id", reqId)
            // Merge args at top level — the daemon's tagged enum expects
            // cmd-specific fields (filter / sort / pid / …) as siblings of
            // id, not nested under `args`.
            for ((k, v) in args) put(k, v)
        }
        try {
            // Blocking socket write; callers are often on Main (ViewModel
            // scope), so switch to IO before touching the stream. Unlike
            // [sendCmd] this fails fast when disconnected instead of waiting
            // out the full timeout for a reply that can never come. The
            // deferred is registered before the check, and [disconnect]
            // drains [inFlight] under the same lock, so it can't be orphaned.
            withContext(Dispatchers.IO) {
                val frame = json.encodeToString(JsonObject.serializer(), payload)
                synchronized(this@DaemonClient) {
                    val out = dataOut ?: throw IOException("daemon not connected")
                    writeFrame(out, frame)
                }
            }
        } catch (e: Exception) {
            inFlight.remove(reqId)
            throw IllegalStateException("send request failed: ${e.message}", e)
        }

        try {
            return withTimeout(timeoutMs) { deferred.await() }
        } finally {
            inFlight.remove(reqId)
        }
    }

    /** Decode the daemon's continuous lowercase-hex capture dump to bytes.
     *  Odd-length / malformed input yields an empty array rather than throwing. */
    private fun decodeHexBytes(hex: String): ByteArray {
        if (hex.length % 2 != 0) return ByteArray(0)
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return ByteArray(0)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    @Synchronized
    fun disconnect() {
        connGen++
        _connected.value = false
        _daemonInfo.value = null
        readerJob?.cancel()
        readerJob = null
        intervalWatcherJob?.cancel()
        intervalWatcherJob = null
        dataOut = null
        dataIn = null
        runCatching { socket?.close() }
        socket = null
        // Fail any in-flight RPCs so callers don't hang past disconnect.
        val ids = inFlight.keys().toList()
        for (reqId in ids) {
            inFlight.remove(reqId)?.completeExceptionally(
                IllegalStateException("daemon disconnected before response to id=$reqId")
            )
        }
    }

    // -- internals ----------------------------------------------------------------

    @Synchronized
    private fun sendCmd(jsonStr: String) {
        val out = dataOut ?: return
        writeFrame(out, jsonStr)
    }

    private fun writeFrame(out: DataOutputStream, jsonStr: String) {
        val bytes = jsonStr.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FRAME_BYTES) {
            throw IOException("outbound frame too large: ${bytes.size}")
        }
        // Header + body in one write: split writes can land in separate TCP
        // segments, and a daemon read that times out between them loses
        // frame sync.
        val frame = ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array()
        out.write(frame)
        out.flush()
    }

    private fun readFrame(din: DataInputStream): String? {
        val len = try {
            din.readInt()
        } catch (_: java.io.EOFException) {
            return null
        }
        if (len < 0 || len > MAX_FRAME_BYTES) {
            throw IOException("frame size out of range: $len")
        }
        val buf = ByteArray(len)
        din.readFully(buf)
        return String(buf, Charsets.UTF_8)
    }

    private fun startReader(gen: Long, din: DataInputStream) {
        readerJob?.cancel()
        readerJob = scope.launch {
            try {
                while (isActive) {
                    val payload = readFrame(din) ?: run {
                        Log.i(TAG, "daemon closed connection (EOF)")
                        break
                    }

                    val element = try {
                        json.parseToJsonElement(payload)
                    } catch (e: Exception) {
                        Log.w(TAG, "failed to parse frame JSON: ${e.message}")
                        continue
                    }

                    // One malformed frame (non-object JSON, schema drift in a
                    // snapshot / error frame) costs that frame, not the stream.
                    try {
                        handleFrame(element)
                    } catch (e: Exception) {
                        Log.w(TAG, "failed to handle frame: ${e.message}")
                    }
                }
            } catch (_: IOException) {
                Log.i(TAG, "reader: socket closed / IO error")
            } catch (e: Exception) {
                Log.e(TAG, "reader: unexpected error: ${e.message}")
            } finally {
                // Tear the whole connection down (close the socket, fail
                // in-flight RPCs) — unless a newer connection has replaced
                // ours, in which case this reader is stale and must not touch it.
                synchronized(this@DaemonClient) {
                    if (gen == connGen) disconnect()
                }
            }
        }
    }

    private fun handleFrame(element: JsonElement) {
        val type = (element as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
        when (type) {
            "snapshot" -> {
                val snap = json.decodeFromJsonElement(
                    DaemonSnapshot.serializer(), element
                )
                _snapshots.tryEmit(snap)
            }

            "pong" -> {
                Log.d(TAG, "pong")
            }

            "diag_indication" -> {
                val obj = element.jsonObject
                val source = obj["source"]?.jsonPrimitive?.contentOrNull
                val tsUs = obj["ts_us"]?.jsonPrimitive?.longOrNull ?: 0L
                val payload = obj["payload"]?.let { p ->
                    if (p is JsonObject) p else null
                } ?: JsonObject(emptyMap())
                if (source != null) {
                    _diagIndications.tryEmit(
                        DiagIndicationFrame(source, tsUs, payload),
                    )
                }
            }

            "diag_log_record" -> {
                val record = element.jsonObject["record"]?.let { r ->
                    if (r is JsonObject) r else null
                }
                if (record != null) {
                    _diagLogRecords.tryEmit(DiagLogRecordFrame(record))
                } else {
                    Log.w(TAG, "diag_log_record frame missing record obj")
                }
            }

            "cellular_event" -> {
                val event = element.jsonObject["event"]?.let { e ->
                    if (e is JsonObject) e else null
                }
                if (event != null) {
                    _cellularEvents.tryEmit(CellularEventFrame(event))
                } else {
                    Log.w(TAG, "cellular_event frame missing event obj")
                }
            }

            "error" -> {
                val frame = json.decodeFromJsonElement(
                    DaemonFrame.Error.serializer(), element
                )
                Log.w(TAG, "daemon error ${frame.code}: ${frame.msg}")
            }

            "response" -> {
                val obj = element.jsonObject
                val reqId = obj["id"]?.jsonPrimitive?.content?.toLongOrNull()
                if (reqId == null) {
                    Log.w(TAG, "response frame missing id")
                } else {
                    val deferred = inFlight.remove(reqId)
                    if (deferred == null) {
                        Log.d(TAG, "response id=$reqId has no waiter (timed out?)")
                    } else {
                        val ok = obj["ok"]?.jsonPrimitive?.content == "true"
                        if (ok) {
                            deferred.complete(obj["data"] ?: JsonNull)
                        } else {
                            val err = obj["err"]?.jsonPrimitive?.content ?: "unknown"
                            deferred.completeExceptionally(
                                IllegalStateException("rpc id=$reqId failed: $err")
                            )
                        }
                    }
                }
            }

            else -> {
                Log.d(TAG, "ignoring frame type: $type")
            }
        }
    }
}

// =============================================================================
// Wire-protocol types for non-snapshot frames (kotlinx.serialization)
// =============================================================================

/**
 * Decoder for every daemon frame. Lenient so an older app keeps working
 * against a daemon that grew fields; `DaemonContractTest` re-checks the
 * shared fixtures with this config made strict.
 */
internal val DaemonWireJson = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }

@Serializable
sealed class DaemonFrame {
    @Serializable
    @SerialName("auth_ok")
    data class AuthOk(
        val version: Int,
        @SerialName("daemon_version") val daemonVersion: String = "",
        @SerialName("git_commit") val gitCommit: String = "",
        val runner: String = "",
        val launcher: String = "",
        val pid: Int = 0,
        @SerialName("start_time_ms") val startTimeMs: Long = 0L,
    ) : DaemonFrame()

    @Serializable
    @SerialName("auth_fail")
    data class AuthFail(
        /** "rejected" | "protocol"; empty from pre-v7 daemons. */
        val code: String = "",
        val reason: String = "",
        @SerialName("daemon_version") val daemonVersion: String = "",
        @SerialName("git_commit") val gitCommit: String = "",
    ) : DaemonFrame()

    @Serializable
    @SerialName("pong")
    data object Pong : DaemonFrame()

    @Serializable
    @SerialName("error")
    data class Error(val code: Int, val msg: String) : DaemonFrame()
}
