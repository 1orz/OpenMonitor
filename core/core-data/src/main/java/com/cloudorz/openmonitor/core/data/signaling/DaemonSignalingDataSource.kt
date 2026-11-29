package com.cloudorz.openmonitor.core.data.signaling

import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.DiagLogRecordFrame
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.EnumMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OM-DaemonSigDS"

/**
 * Production [SignalingDataSource] backed by the daemon's
 * `diag_log_stream` IPC push channel.
 *
 * On [start] we begin collecting `diagLogRecords` from [DaemonClient] and
 * issue `diag_log_stream_subscribe` (an RPC ack) on every connect. Each pushed
 * `DiagLogRecord` JSON is converted into a [SignalingMessage] and
 * appended to a bounded ring buffer (cap = [MAX_BUFFERED_MESSAGES],
 * shared with [FakeSignalingDataSource] to keep eviction semantics
 * uniform across implementations).
 *
 * The surrounding `MonitorLauncher` is responsible for
 * `DaemonClient.connect()`. The daemon's stream receiver is per connection,
 * so the subscribe is re-issued each time [DaemonClient.connected] turns
 * true; until then the UI keeps showing an empty list rather than blocking.
 */
@Singleton
class DaemonSignalingDataSource @Inject constructor(
    private val daemonClient: DaemonClient,
) : SignalingDataSource {

    private val _messages = MutableStateFlow<List<SignalingMessage>>(emptyList())
    override val messages: StateFlow<List<SignalingMessage>> = _messages.asStateFlow()

    private var scope: CoroutineScope? = null
    @Volatile private var collectJob: Job? = null

    // Outlives [scope] so stop()'s unsubscribe actually reaches the wire;
    // [rpcMutex] keeps subscribe / unsubscribe RPCs in order.
    private val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rpcMutex = Mutex()
    private var receivedFrames = 0
    private var mappedMessages = 0
    private var evictedTotal = 0
    private val evictedByFamily = EnumMap<SignalingFamily, Int>(SignalingFamily::class.java)

    override fun start() {
        if (collectJob?.isActive == true) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s

        collectJob = s.launch {
            // The daemon's stream receiver lives on the connection, so
            // (re-)subscribe on every connect. `connected` is a StateFlow:
            // this covers "already connected" and every later reconnect.
            //
            // `live = true` asks the daemon to skip its 256-frame replay
            // buffer so we only see frames that arrive *after* this RPC.
            // Without it, opening the Signaling tab would surface records
            // from before the user got there, which looks like persistence.
            launch {
                daemonClient.connected.filter { it }.collect {
                    rpcMutex.withLock {
                        runCatching {
                            daemonClient.sendRequest(
                                "diag_log_stream_subscribe",
                                buildJsonObject { put("live", JsonPrimitive(true)) },
                            )
                            Log.i(TAG, "diag_log_stream_subscribe live ok")
                        }.onFailure { e ->
                            Log.w(TAG, "diag_log_stream_subscribe failed: ${e.message}")
                        }
                    }
                }
            }

            daemonClient.diagLogRecords.collect { frame ->
                receivedFrames += 1
                val msg = mapRecord(frame)
                if (msg != null) {
                    mappedMessages += 1
                    appendBounded(msg)
                }
                if (receivedFrames <= 5 || receivedFrames % 50 == 0) {
                    val code = frame.record["log_code"]?.jsonPrimitive?.intOrNull
                    val kind = frame.record["decoded"]
                        ?.let { if (it is JsonObject) it else null }
                        ?.get("kind")
                        ?.jsonPrimitive
                        ?.contentOrNull
                    Log.i(TAG, "diag_log_record received=$receivedFrames mapped=$mappedMessages code=$code kind=$kind")
                }
            }
        }
    }

    override fun clear() {
        _messages.value = emptyList()
        evictedTotal = 0
        evictedByFamily.clear()
    }

    override suspend fun refresh() {
        // Wipe the local buffer first so the user sees the list empty
        // immediately — the daemon's re-handshake takes a couple seconds.
        clear()
        runCatching {
            daemonClient.sendRequest("diag_log_stream_reinit")
            Log.i(TAG, "diag_log_stream_reinit ok")
        }.onFailure { e ->
            Log.w(TAG, "diag_log_stream_reinit failed: ${e.message}")
        }
    }

    override fun stop() {
        if (scope == null) return
        collectJob?.cancel()
        collectJob = null
        scope?.cancel()
        scope = null
        // Fire-and-forget on a scope that isn't being cancelled — the daemon
        // prunes the receiver on disconnect anyway; if the socket is already
        // torn down this RPC will just raise and we ignore it. Skipped when a
        // newer start() has taken over by the time we hold the lock — its
        // subscribe must win.
        rpcScope.launch {
            rpcMutex.withLock {
                if (collectJob == null) {
                    runCatching {
                        daemonClient.sendRequest("diag_log_stream_unsubscribe")
                    }
                }
            }
        }
    }

    override suspend fun startPcapRecording(dir: String): Result<String> {
        // `dir` is ignored here on purpose: the daemon's PcapExportStart IPC
        // enum only carries an id, and the daemon picks the file path via
        // its own data_dir + pcap_writer::default_path. We keep the
        // interface parameter so the ViewModel can still surface "default
        // dir" to the user, and to leave room for a future per-call dir
        // override if the IPC schema ever grows one.
        val result = daemonClient.pcapExportStart()
            ?: return Result.failure(IllegalStateException("daemon pcap_export_start did not respond"))
        return Result.success(result.id)
    }

    override suspend fun stopPcapRecording(id: String): Result<PcapRecordingResult> {
        val result = daemonClient.pcapExportStop(id)
            ?: return Result.failure(IllegalStateException("daemon pcap_export_stop did not respond"))
        return Result.success(result)
    }

    override suspend fun readPcapExport(path: String): Result<ByteArray> {
        val bytes = daemonClient.pcapExportRead(path)
            ?: return Result.failure(IllegalStateException("daemon pcap_export_read did not respond"))
        return Result.success(bytes)
    }

    private fun appendBounded(msg: SignalingMessage) {
        _messages.update { current ->
            val withNew = current + msg
            if (withNew.size <= MAX_BUFFERED_MESSAGES) return@update withNew
            // Type-aware eviction. A plain FIFO drops by absolute age, which
            // means a flood of LTE_RRC / serving-cell noise (0xB0C0, 0xB0C1,
            // 0xB0C2 fire several times per second) silently pushes the
            // user's sparse IMS / NAS rows out from under them — when they
            // filter to IMS, they watch entries vanish. Instead, every
            // overflow drops the OLDEST entry from whichever family is
            // currently the most populous, so rare families (IMS, NAS) keep
            // their full history regardless of RRC volume.
            val (result, evictedFamily) = evictOldestOfMostPopulousFamily(withNew)
            evictedTotal += 1
            evictedByFamily[evictedFamily] = (evictedByFamily[evictedFamily] ?: 0) + 1
            if (evictedTotal <= 5 || evictedTotal % 100 == 0) {
                Log.i(TAG, "eviction#$evictedTotal dropped=$evictedFamily by_family=$evictedByFamily")
            }
            result
        }
    }
}

private enum class SignalingFamily { IMS, LTE_RRC, NR_RRC, LTE_NAS, NR_NAS, OTHER }

private fun familyOf(msg: SignalingMessage): SignalingFamily = when {
    msg.channel == RrcChannel.IMS -> SignalingFamily.IMS
    msg.channel == RrcChannel.NAS && msg.rat == Rat.NR5G -> SignalingFamily.NR_NAS
    msg.channel == RrcChannel.NAS -> SignalingFamily.LTE_NAS
    msg.rat == Rat.NR5G -> SignalingFamily.NR_RRC
    msg.rat == Rat.LTE -> SignalingFamily.LTE_RRC
    else -> SignalingFamily.OTHER
}

private fun evictOldestOfMostPopulousFamily(
    list: List<SignalingMessage>,
): Pair<List<SignalingMessage>, SignalingFamily> {
    val counts = EnumMap<SignalingFamily, Int>(SignalingFamily::class.java)
    for (m in list) counts[familyOf(m)] = (counts[familyOf(m)] ?: 0) + 1
    val biggest = counts.maxByOrNull { it.value }?.key
        ?: return list.drop(1) to SignalingFamily.OTHER
    val idx = list.indexOfFirst { familyOf(it) == biggest }
    if (idx < 0) return list.drop(1) to SignalingFamily.OTHER
    return (list.subList(0, idx) + list.subList(idx + 1, list.size)) to biggest
}

/**
 * Convert one canonical daemon `DiagLogRecord` JSON object into a
 * [SignalingMessage] for the UI. Pure function — extracted for unit
 * tests in `DaemonSignalingMapperTest`. Returns null when the record
 * cannot be turned into a meaningful row (no `decoded` block, or the
 * `decoded.kind` is unknown).
 */
internal fun mapRecord(frame: DiagLogRecordFrame): SignalingMessage? {
    val rec = frame.record
    val logCode = rec["log_code"]?.jsonPrimitive?.intOrNull ?: return null
    val logCodeName = rec["log_code_name"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
    val ts = rec["received_at_ms"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
    // Top-level `source` field on `DiagLogRecord`. Older daemon builds
    // omit this entirely, in which case we leave the model field null
    // and the row is treated as real (no "M" badge).
    val source = rec["source"]?.jsonPrimitive?.contentOrNull
    val decoded = rec["decoded"]?.let { if (it is JsonObject) it else null }
        ?: return null
    val kind = decoded["kind"]?.jsonPrimitive?.contentOrNull ?: return null
    return when (kind) {
        "lte_rrc_ota" -> mapLteRrc(ts, logCode, logCodeName, source, decoded)
        "nr5g_rrc_ota" -> mapNrRrc(ts, logCode, logCodeName, source, decoded)
        "lte_emm_plain" -> mapLteNas(ts, logCode, logCodeName, source, decoded, isEmm = true)
        "lte_esm_plain" -> mapLteNas(ts, logCode, logCodeName, source, decoded, isEmm = false)
        "nr5gmm_plain" -> mapNrNas(ts, logCode, logCodeName, source, decoded, isMm = true)
        "nr5gsm_plain" -> mapNrNas(ts, logCode, logCodeName, source, decoded, isMm = false)
        "ims_sip" -> mapImsSip(ts, logCode, logCodeName, source, decoded)
        "sms" -> mapSms(ts, logCode, logCodeName, source, decoded)
        "dtap_cc" -> mapDtapCc(ts, logCode, logCodeName, source, decoded)
        "raw" -> mapRaw(ts, logCode, logCodeName, source, rec, decoded)
            .takeIf { isUsefulRawSignaling(logCode, decoded) }
        else -> null
    }
}

/**
 * Daemon `Decoded::Sms` → row. Surface the SMS text body + the remote
 * address right in the row title so the user sees "短信 ← +10010 \"您的
 * 流量…\"" without needing to open the detail. The decoded JSON keeps
 * every CP/RP/TPDU field for the IE tree view.
 */
private fun mapSms(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
): SignalingMessage {
    val dir = parseDirection(decoded["direction"]?.jsonPrimitive?.contentOrNull)
    val address = decoded["address"]?.jsonPrimitive?.contentOrNull
    val text = decoded["text"]?.jsonPrimitive?.contentOrNull
    val pdu = decoded["pdu_hex"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val ratGuess = guessRat(logCode)
    // Row title carries the gist of the SMS so it's readable at a glance.
    val arrow = when (dir) {
        Direction.UPLINK -> "→"      // UE → network (sent)
        Direction.DOWNLINK -> "←"    // network → UE (received)
        else -> "·"
    }
    val preview = text?.let { t ->
        if (t.length > 60) t.substring(0, 60) + "…" else t
    }
    val msgName = buildString {
        append("SMS ")
        append(arrow)
        if (!address.isNullOrEmpty()) {
            append(' ')
            append(address)
        }
        if (!preview.isNullOrEmpty()) {
            append(" \"")
            append(preview)
            append('"')
        }
    }
    return SignalingMessage(
        timestamp = ts,
        rat = ratGuess,
        direction = dir,
        channel = RrcChannel.NAS,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(pci = -1, arfcn = -1, rat = ratGuess),
        pduHex = pdu,
        pduLengthBytes = pduByteCount(pdu),
        messageName = msgName,
        decodedJson = jsonObjectToString(decoded),
        source = source,
    )
}

/**
 * Daemon `Decoded::DtapCc` → row. CS-domain Call Control (TS 24.008 §9.3)
 * carried alongside SMS inside the NAS Transport container.
 */
private fun mapDtapCc(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
): SignalingMessage {
    val dir = parseDirection(decoded["direction"]?.jsonPrimitive?.contentOrNull)
    val msgName = decoded["msg_name"]?.jsonPrimitive?.contentOrNull
    val ieHex = decoded["ie_bytes_hex"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val ratGuess = guessRat(logCode)
    return SignalingMessage(
        timestamp = ts,
        rat = ratGuess,
        direction = dir,
        channel = RrcChannel.NAS,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(pci = -1, arfcn = -1, rat = ratGuess),
        pduHex = ieHex,
        pduLengthBytes = pduByteCount(ieHex),
        messageName = "DTAP CC · ${msgName ?: "unknown"}",
        decodedJson = jsonObjectToString(decoded),
        source = source,
    )
}

private fun mapImsSip(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
): SignalingMessage {
    val dir = parseDirection(decoded["direction"]?.jsonPrimitive?.contentOrNull)
    val text = decoded["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val headerHex = decoded["header_hex"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val textBytes = text.toByteArray(Charsets.UTF_8)
    val summary = decoded["summary"]?.jsonPrimitive?.contentOrNull
        ?: decoded["start_line"]?.jsonPrimitive?.contentOrNull
        ?: "IMS_SIP_MESSAGE"
    // Append the IMS Log Header hex (bytes before the SIP start line)
    // as a trailing annotation. The SIP highlighter ignores everything
    // after the SIP body, but exports + the detail view get the raw
    // header bytes for layout-RE / debug purposes.
    val combined = if (headerHex.isEmpty()) {
        text
    } else {
        "$text\n\n--- IMS Log Header (raw hex, pre-SIP) ---\n$headerHex"
    }
    return SignalingMessage(
        timestamp = ts,
        rat = Rat.UNKNOWN,
        direction = dir,
        channel = RrcChannel.IMS,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(pci = -1, arfcn = -1, rat = Rat.UNKNOWN),
        pduHex = textBytes.joinToString(" ") { b ->
            b.toInt().and(0xFF).toString(16).uppercase().padStart(2, '0')
        },
        pduLengthBytes = textBytes.size,
        messageName = summary,
        decodedJson = combined,
        source = source,
    )
}

private fun mapRaw(
    ts: Long, logCode: Int, logCodeName: String, source: String?,
    rec: JsonObject, decoded: JsonObject,
): SignalingMessage {
    val payloadHex = payloadHex(rec)
    val description = decoded["description"]?.jsonPrimitive?.contentOrNull
    val rat = guessRat(logCode)
    val channel = rawChannelFor(logCode)
    return SignalingMessage(
        timestamp = ts,
        rat = rat,
        direction = Direction.DOWNLINK,
        channel = channel,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(pci = -1, arfcn = -1, rat = rat),
        pduHex = payloadHex,
        pduLengthBytes = pduByteCount(payloadHex),
        messageName = rawTitle(logCode, logCodeName, description),
        decodedJson = rawDetailText(description, payloadHex),
        source = source,
    )
}

private fun isUsefulRawSignaling(logCode: Int, decoded: JsonObject): Boolean {
    val description = decoded["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (logCode in lowLevelNoiseLogCodes) return false
    if (description.startsWith("log_code=", ignoreCase = true)) return false
    // X65 5GMM stats snapshots — vendor-internal 1.5 KB counter dumps
    // that share log codes 0xB97F/0xB980 with the real plain NAS PDUs.
    // The daemon flags them with this prefix so we can drop them at the
    // App boundary without polluting the signaling list.
    if (description.startsWith("5GMM stats snapshot")) return false
    // IMS SIP encrypted-form duplicates: log_code 0x1568 carries the
    // post-IPSec-ESP ciphertext of every SIP packet (including link-layer
    // retransmissions), while 0x156E carries the same SIP messages in
    // plaintext after IPsec decap. 166 vs 9 in a real call. Drop the
    // encrypted form — without the IPSec SA keys we can't decrypt, and
    // the user already sees the same SIP messages via 0x156E.
    if (logCode == 0x1568 && description.startsWith("IMS_SIP no printable SIP text")) {
        return false
    }
    return logCode in highLayerSignalingLogCodes
}

private fun mapLteRrc(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
): SignalingMessage {
    val channelStr = decoded["channel"]?.jsonPrimitive?.contentOrNull ?: ""
    val channel = parseRrcChannel(channelStr)
    val pdu = decoded["pdu_hex"]?.jsonPrimitive?.contentOrNull ?: ""
    val encrypted = decoded["encrypted"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
    return SignalingMessage(
        timestamp = ts,
        rat = Rat.LTE,
        direction = directionFromChannel(channel),
        channel = channel,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(
            pci = decoded["pci"]?.jsonPrimitive?.intOrNull ?: -1,
            arfcn = decoded["earfcn"]?.jsonPrimitive?.intOrNull ?: -1,
            rat = Rat.LTE,
        ),
        pduHex = pdu,
        pduLengthBytes = pduByteCount(pdu),
        messageName = rrcRowTitle(decoded),
        decodedJson = jsonObjectToString(decoded),
        source = source,
        encrypted = encrypted,
    )
}

private fun mapNrRrc(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
): SignalingMessage {
    val channelStr = decoded["channel"]?.jsonPrimitive?.contentOrNull ?: ""
    val channel = parseRrcChannel(channelStr)
    val pdu = decoded["pdu_hex"]?.jsonPrimitive?.contentOrNull ?: ""
    val encrypted = decoded["encrypted"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
    return SignalingMessage(
        timestamp = ts,
        rat = Rat.NR5G,
        direction = directionFromChannel(channel),
        channel = channel,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(
            pci = decoded["pci"]?.jsonPrimitive?.intOrNull ?: -1,
            arfcn = decoded["nr_arfcn"]?.jsonPrimitive?.intOrNull ?: -1,
            rat = Rat.NR5G,
        ),
        pduHex = pdu,
        pduLengthBytes = pduByteCount(pdu),
        messageName = rrcRowTitle(decoded),
        decodedJson = jsonObjectToString(decoded),
        source = source,
        encrypted = encrypted,
    )
}

private fun mapLteNas(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
    isEmm: Boolean,
): SignalingMessage {
    val dir = parseDirection(decoded["direction"]?.jsonPrimitive?.contentOrNull)
    val msgName = decoded["msg_name"]?.jsonPrimitive?.contentOrNull
    val ieHex = decoded["ie_bytes_hex"]?.jsonPrimitive?.contentOrNull ?: ""
    // Sub-protocol prefix: [EMM] for Mobility,
    // [ESM] for Session. Lets the list reader scan flow at a glance.
    val prefix = if (isEmm) "[EMM]" else "[ESM]"
    val title = msgName?.let { "$prefix $it" } ?: prefix
    return SignalingMessage(
        timestamp = ts,
        rat = Rat.LTE,
        direction = dir,
        channel = RrcChannel.NAS,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(pci = -1, arfcn = -1, rat = Rat.LTE),
        pduHex = ieHex,
        pduLengthBytes = pduByteCount(ieHex),
        messageName = title,
        decodedJson = jsonObjectToString(decoded),
        source = source,
    )
}

private fun mapNrNas(
    ts: Long, logCode: Int, logCodeName: String, source: String?, decoded: JsonObject,
    isMm: Boolean,
): SignalingMessage {
    val dir = parseDirection(decoded["direction"]?.jsonPrimitive?.contentOrNull)
    val msgName = decoded["msg_name"]?.jsonPrimitive?.contentOrNull
    val ieHex = decoded["ie_bytes_hex"]?.jsonPrimitive?.contentOrNull ?: ""
    val prefix = if (isMm) "[5GMM]" else "[5GSM]"
    val title = msgName?.let { "$prefix $it" } ?: prefix
    return SignalingMessage(
        timestamp = ts,
        rat = Rat.NR5G,
        direction = dir,
        channel = RrcChannel.NAS,
        logCode = logCode,
        logCodeName = logCodeName,
        cell = CellRef(pci = -1, arfcn = -1, rat = Rat.NR5G),
        pduHex = ieHex,
        pduLengthBytes = pduByteCount(ieHex),
        messageName = title,
        decodedJson = jsonObjectToString(decoded),
        source = source,
    )
}

/**
 * Build an RRC row title by walking the hampi-decoded
 * IE tree:
 *
 *  - Outer wrapper `LTE UL-CCCH-Message` / `NR DL-DCCH-Message` etc.
 *  - `.message.c1.<name>` → the actual message type (`RRCConnectionRequest`,
 *    `RRCConnectionSetup`, `Paging`, ...)
 *  - For `systemInformation`, descend further into the SIB list and
 *    aggregate the contained SIB types: "SystemInformation(Sib3,Sib4,Sib5)".
 *
 * Returns titles like "[RRC] RRC Connection Setup", "[RRC] Paging",
 * "[RRC] Master Information Block", "[RRC] System Information(Sib2)".
 *
 * Falls back to null when the tree is empty / decode failed — the row
 * UI then synthesises a generic "channel · logCodeName" fallback.
 */
private fun rrcRowTitle(decoded: JsonObject): String? {
    val ies = decoded["ies"] as? kotlinx.serialization.json.JsonArray ?: return null
    val outer = ies.firstOrNull() as? JsonObject ?: return null
    // Outer name = "LTE UL-CCCH-Message" / "NR DL-DCCH-Message" / etc.
    val innerName = unwrapMessageC1(outer) ?: return null
    val pretty = prettyAsn1Name(innerName)
    return when {
        innerName.equals("systemInformation", ignoreCase = true) -> {
            val sibs = collectSibTypes(outer)
            if (sibs.isNotEmpty()) "[RRC] System Information(${sibs.joinToString(",")})"
            else "[RRC] $pretty"
        }
        else -> "[RRC] $pretty"
    }
}

/** Descend `message → c1 → <name>` and return the name of the inner choice. */
private fun unwrapMessageC1(outer: JsonObject): String? {
    val outerEntries = entriesOf(outer) ?: return null
    val messageNode = outerEntries.firstObjectWith("message") ?: return null
    val msgEntries = entriesOf(messageNode) ?: return null
    // Some MIB-style envelopes go directly to the type (no c1 layer).
    val c1Node = msgEntries.firstObjectWith("c1")
    if (c1Node == null) {
        return msgEntries.firstObjectOrNull()?.get("name")?.jsonPrimitive?.contentOrNull
    }
    val c1Entries = entriesOf(c1Node) ?: return null
    return c1Entries.firstObjectOrNull()?.get("name")?.jsonPrimitive?.contentOrNull
}

/** SIB type names directly under sib-TypeAndInfo. */
private fun collectSibTypes(outer: JsonObject): List<String> {
    val outerEntries = entriesOf(outer) ?: return emptyList()
    val message = outerEntries.firstObjectWith("message") ?: return emptyList()
    fun deepFindSibList(node: JsonObject): kotlinx.serialization.json.JsonArray? {
        val entries = entriesOf(node) ?: return null
        for (raw in entries) {
            val e = raw as? JsonObject ?: continue
            if (e.nameLower() == "sib-typeandinfo") return entriesOf(e)
            val nested = deepFindSibList(e)
            if (nested != null) return nested
        }
        return null
    }
    val sibList = deepFindSibList(message) ?: return emptyList()
    return sibList.mapNotNull { sib ->
        (sib as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
            ?.replace("SystemInformationBlockType", "Sib")
            ?.replace(Regex("-r\\d+"), "")
    }
}

private fun entriesOf(node: JsonObject): kotlinx.serialization.json.JsonArray? {
    val value = node["value"] as? JsonObject ?: return null
    return value["entries"] as? kotlinx.serialization.json.JsonArray
}

private fun JsonObject.nameLower(): String =
    this["name"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()

private fun kotlinx.serialization.json.JsonArray.firstObjectWith(lcName: String): JsonObject? =
    firstOrNull { (it as? JsonObject)?.nameLower() == lcName } as? JsonObject

private fun kotlinx.serialization.json.JsonArray.firstObjectOrNull(): JsonObject? =
    firstOrNull() as? JsonObject

/**
 * Turn hampi's PascalCase/camelCase names ("RrcConnectionSetup",
 * "rrcConnectionRequest") into spaced human form: "RRC Connection Setup",
 * "RRC Connection Request". Acronyms (RRC, MIB, SIB) stay uppercase.
 */
private fun prettyAsn1Name(raw: String): String {
    if (raw.isEmpty()) return raw
    // Drop any trailing `-r17` release tag.
    val core = raw.replace(Regex("-r\\d+"), "")
    val withSpaces = core.replace(Regex("(?<=[a-z0-9])([A-Z])"), " $1")
        .replace(Regex("(?<=[A-Z])([A-Z][a-z])"), " $1")
    return withSpaces.split(' ')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { word ->
            // Keep canonical acronyms uppercase.
            val asUpper = word.uppercase()
            if (asUpper in ACRONYMS) asUpper
            else word.replaceFirstChar { it.titlecase() }
        }
}

private val ACRONYMS = setOf("RRC", "NAS", "MIB", "SIB", "PCCH", "BCCH", "DCCH", "CCCH", "PDN", "QoS", "PLMN", "TAU", "GUTI", "MME")

private fun parseRrcChannel(name: String): RrcChannel = when (name) {
    "UL_CCCH" -> RrcChannel.UL_CCCH
    // NR has a second UL_CCCH variant (TS 38.331 §6.2.1): UL-CCCH1 carries
    // RRCSetupRequest while UL-CCCH carries RRCResumeRequest1, etc. Both
    // are uplink, so we fold them into UL_CCCH for the App's channel enum.
    "UL_CCCH1" -> RrcChannel.UL_CCCH
    "UL_DCCH" -> RrcChannel.UL_DCCH
    "DL_CCCH" -> RrcChannel.DL_CCCH
    "DL_DCCH" -> RrcChannel.DL_DCCH
    "BCCH_BCH" -> RrcChannel.BCCH_BCH
    "BCCH_DL_SCH" -> RrcChannel.BCCH_DL_SCH
    "PCCH" -> RrcChannel.PCCH
    "MCCH" -> RrcChannel.MCCH
    else -> RrcChannel.UNKNOWN
}

private fun directionFromChannel(c: RrcChannel): Direction = when (c) {
    RrcChannel.UL_CCCH, RrcChannel.UL_DCCH -> Direction.UPLINK
    RrcChannel.DL_CCCH, RrcChannel.DL_DCCH,
    RrcChannel.BCCH_BCH, RrcChannel.BCCH_DL_SCH,
    RrcChannel.PCCH, RrcChannel.MCCH -> Direction.DOWNLINK
    // IMS / NAS direction is carried in the underlying decoder, not the
    // channel — return UNKNOWN here so the caller's explicit direction
    // wins. UNKNOWN channel (parser miss) also stays UNKNOWN so the user
    // sees · instead of a misleading ↓.
    RrcChannel.IMS, RrcChannel.NAS, RrcChannel.UNKNOWN -> Direction.UNKNOWN
}

private fun parseDirection(raw: String?): Direction = when (raw) {
    "uplink" -> Direction.UPLINK
    "downlink" -> Direction.DOWNLINK
    else -> Direction.UNKNOWN
}

private fun guessRat(logCode: Int): Rat = when (logCode) {
    0xB887, 0xB8C9 -> Rat.LTE
    0xB821, 0xB822, 0xB823, in 0xB97A..0xB9FF -> Rat.NR5G
    in 0xB000..0xB7FF -> Rat.LTE
    else -> Rat.UNKNOWN
}

private fun rawChannelFor(logCode: Int): RrcChannel = when (logCode) {
    0xB0C0, 0xB821 -> RrcChannel.UNKNOWN
    0xB0E2, 0xB0E3, 0xB0E5, 0xB0E6, 0xB0EA, 0xB0EB, 0xB0EC, 0xB0ED,
    0xB97F, 0xB980, 0xB981, 0xB982 -> RrcChannel.NAS
    else -> RrcChannel.UNKNOWN
}

private fun rawTitle(logCode: Int, logCodeName: String, description: String?): String {
    return when (logCode) {
        0xB0C0 -> "LTE RRC OTA packet"
        0xB821 -> "NR RRC OTA packet"
        0xB0E2, 0xB0E3 -> "LTE ESM NAS packet"
        0xB0E5 -> "LTE ESM bearer context state"
        0xB0EC, 0xB0ED -> "LTE EMM NAS packet"
        0xB97F, 0xB980 -> "5GMM NAS packet"
        0xB981, 0xB982 -> "5GSM NAS packet"
        0x1568, 0x156E -> "IMS SIP packet"
        // #5 IMS RTP / RTCP capture
        0x156B -> "IMS RTP audio packet"
        0x156D -> "IMS RTCP report"
        // #4 IMS XCAP (supplementary services over Ut interface)
        0x1571 -> "IMS XCAP request/response"
        0x1572 -> "IMS WiFi-calling supplementary"
        // #7 ML1 — PHY measurements
        0xB179 -> "LTE ML1 serving cell"
        0xB17F -> "LTE ML1 cell measurement"
        0xB97A -> "NR ML1 measurement result"
        0xB97E -> "NR ML1 searcher / beam"
        // #3 NR MAC / RLC layer-2
        0xB883 -> "NR MAC DCI"
        0xB880 -> "NR MAC PDSCH stats"
        0xB888 -> "NR MAC PUSCH stats"
        0xB870 -> "NR RLC UL stats"
        0xB871 -> "NR RLC DL stats"
        0xB887, 0xB8C9 -> "LTE DIAG · ${shortLogName(logCodeName)}"
        in 0xB800..0xB9FF -> "NR DIAG · ${shortLogName(logCodeName)}"
        in 0xB000..0xB7FF -> "LTE DIAG · ${shortLogName(logCodeName)}"
        else -> "DIAG · ${shortLogName(logCodeName)}"
    }
}

private fun rawDetailText(description: String?, payloadHex: String): String {
    val lines = mutableListOf<String>()
    lines += "decoder=raw"
    if (!description.isNullOrBlank()) lines += "reason=$description"
    if (payloadHex.isNotBlank()) lines += "payload_preview=${payloadHex.take(96)}"
    return lines.joinToString("\n")
}

private fun shortLogName(name: String): String =
    name.removePrefix("NR5G_")
        .removePrefix("LTE_")
        .replace('_', ' ')
        .lowercase()
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

private fun payloadHex(rec: JsonObject): String {
    val payload = rec["payload"] ?: return ""
    return runCatching {
        payload.jsonArray.joinToString(" ") { elem ->
            val v = elem.jsonPrimitive.intOrNull ?: 0
            v.and(0xFF).toString(16).uppercase().padStart(2, '0')
        }
    }.getOrDefault("")
}

private fun pduByteCount(hex: String): Int {
    if (hex.isEmpty()) return 0
    // Daemon emits space-separated bytes; count tokens.
    return hex.split(' ').count { it.isNotBlank() }
}

private fun jsonObjectToString(obj: JsonObject): String =
    buildJsonObject { for ((k, v) in obj) put(k, v) }.toString()

private val highLayerSignalingLogCodes = setOf(
    // Real signaling decoded inline (these only hit the raw fallback when
    // their parser fails — we still want to surface them as rows so the
    // user knows the modem emitted them).
    0x1568, 0x156E,
    0xB0C0,
    0xB0E2, 0xB0E3, 0xB0E5, 0xB0E6, 0xB0EA, 0xB0EB, 0xB0EC, 0xB0ED,
    0xB821,
    0xB97F, 0xB980, 0xB981, 0xB982,
    // Wide-scope additions (scaffolding pass — these currently land as raw
    // until per-code decoders are written). Listed so the App passes them
    // through to the list with descriptive titles.
    0x156B, 0x156D, 0x1571, 0x1572,   // IMS RTP/RTCP/XCAP/WiFi-calling
    0xB179, 0xB17F,                    // LTE ML1
    0xB97A, 0xB97E,                    // NR ML1
    0xB883, 0xB880, 0xB888,            // NR MAC
    0xB870, 0xB871,                    // NR RLC
)

private val lowLevelNoiseLogCodes = setOf(
    0x1D15,
    0xB885, 0xB887, 0xB8C9,
)
