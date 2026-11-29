package com.cloudorz.openmonitor.core.data.diag

import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.DiagIndicationFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Typed wrapper around [DaemonClient.diagStatus] / [DaemonClient.diagQuery].
 *
 * Decodes the daemon's `session_status` / `signal_info` / DMS payloads
 * (schema: `daemon-rust/src/diag/json.rs`) into Kotlin data
 * classes so feature modules don't have to depend on
 * `kotlinx.serialization.json`. Every method returns `null` on failure
 * — callers should treat that as "DIAG path not available right now"
 * and fall back to public Telephony API data.
 */
@Singleton
class DiagRepository @Inject constructor(
    private val daemon: DaemonClient,
) {

    /** Raw indication stream — exposed only for IPC-layer diagnostics.
     *  UI consumers should subscribe to [events] instead, which carries
     *  typed Kotlin objects and shields callers from `JsonObject`. */
    val indications: SharedFlow<DiagIndicationFrame> = daemon.diagIndications

    /** Typed indication stream for UI / business-logic layers.
     *
     *  Each daemon-pushed `DiagIndicationFrame` is decoded into a
     *  [DiagEvent] subtype using the same parsers as the one-shot
     *  `diag_query` responses. `serving_system` indications carry
     *  no decoded payload yet (TLV layout TBD) so they're surfaced
     *  as the marker [DiagEvent.ServingSystemChanged] for the VM to
     *  trigger a fresh `cellLocation()` call. */
    val events: Flow<DiagEvent> = daemon.diagIndications.mapNotNull { frame ->
        when (frame.source) {
            "sig_info" -> DiagEvent.SignalInfoChanged(parseSignalInfoStatic(frame.payload))
            "sys_info" -> DiagEvent.SysInfoChanged(parseSysInfoStatic(frame.payload))
            "rf_band" -> DiagEvent.RfBandChanged(parseRfBandStatic(frame.payload))
            "serving_system" -> DiagEvent.ServingSystemChanged
            else -> null
        }
    }

    /** Daemon connectivity. The indication subscription is per connection
     *  (the daemon drops it on disconnect), so consumers must call
     *  [subscribe] again each time this turns true. */
    val connected: StateFlow<Boolean> = daemon.connected

    suspend fun subscribe(): Boolean = daemon.diagSubscribe()

    suspend fun unsubscribe(): Boolean = daemon.diagUnsubscribe()

    /** Trigger a daemon-side rebinding of DIAG sockets after a modem
     *  reset. Caller must re-subscribe afterwards. */
    suspend fun refresh(): Boolean = daemon.diagRefresh()

    /** Probe daemon DIAG readiness. Lazily initialises QrtrSocket. */
    suspend fun status(): DiagSessionStatus? {
        val obj = daemon.diagStatus() ?: return null
        return parseSessionStatus(obj)
    }

    /** One-shot NAS_GET_SIGNAL_INFO. */
    suspend fun signalInfo(): DiagSignalInfo? {
        val obj = daemon.diagQuery("nas", "signal_info") ?: return null
        return parseSignalInfo(obj)
    }

    /** One-shot DMS_GET_IDS — per-slot IMEI. */
    suspend fun deviceIds(): DiagIds? {
        val obj = daemon.diagQuery("dms", "ids") ?: return null
        return parseIds(obj)
    }

    /** One-shot DMS_GET_DEVICE_REV_ID — baseband version. */
    suspend fun deviceRevId(): DiagDeviceRev? {
        val obj = daemon.diagQuery("dms", "device_rev_id") ?: return null
        return DiagDeviceRev(
            basebandVersion = obj["baseband_version"]?.jsonPrimitive?.contentOrNull,
            bootCodeRevision = obj["boot_code_revision"]?.jsonPrimitive?.contentOrNull,
            priRevision = obj["pri_revision"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /** One-shot DMS_GET_SOFTWARE_VERSION. */
    suspend fun softwareVersion(): String? {
        val obj = daemon.diagQuery("dms", "software_version") ?: return null
        return obj["version"]?.jsonPrimitive?.contentOrNull
    }

    /** One-shot DMS_GET_DEVICE_MFR. */
    suspend fun manufacturer(): String? {
        val obj = daemon.diagQuery("dms", "manufacturer") ?: return null
        return obj["value"]?.jsonPrimitive?.contentOrNull
    }

    /** One-shot DMS_GET_DEVICE_MODEL_ID. */
    suspend fun model(): String? {
        val obj = daemon.diagQuery("dms", "model") ?: return null
        return obj["value"]?.jsonPrimitive?.contentOrNull
    }

    /** One-shot DMS_GET_OPERATING_MODE — Online / LowPower / etc. */
    suspend fun operatingMode(): DiagOperatingMode? {
        val obj = daemon.diagQuery("dms", "operating_mode") ?: return null
        return DiagOperatingMode(
            mode = obj["mode"]?.jsonPrimitive?.intOrNull,
            modeText = obj["mode_text"]?.jsonPrimitive?.contentOrNull,
            offlineReason = obj["offline_reason"]?.jsonPrimitive?.intOrNull,
        )
    }

    /** One-shot DMS_GET_DEVICE_HARDWARE_REV. */
    suspend fun hardwareRev(): String? {
        val obj = daemon.diagQuery("dms", "hardware_rev") ?: return null
        return obj["value"]?.jsonPrimitive?.contentOrNull
    }

    /** One-shot NAS_GET_SYS_INFO — LTE/NR service status + EN-DC NSA flag. */
    suspend fun sysInfo(): DiagSysInfo? {
        val obj = daemon.diagQuery("nas", "sys_info") ?: return null
        return DiagSysInfo(
            lteSrvStatus = obj["lte_srv_status"]?.jsonPrimitive?.intOrNull,
            nr5gSrvStatus = obj["nr5g_srv_status"]?.jsonPrimitive?.intOrNull,
            nr5gSrvStatusText = obj["nr5g_srv_status_text"]?.jsonPrimitive?.contentOrNull,
            endcValue = obj["endc_value"]?.jsonPrimitive?.longOrNull,
            isNr5gSa = obj["is_nr5g_sa"]?.jsonPrimitive?.booleanOrNull ?: false,
            isEndcNsa = obj["is_endc_nsa"]?.jsonPrimitive?.booleanOrNull ?: false,
            servingPlmn = obj["serving_plmn"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /** One-shot NAS_GET_CELL_LOCATION_INFO — NR5G serving cell + ARFCN
     *  + LTE serving cell when registered on LTE/EN-DC. */
    suspend fun cellLocation(): DiagCellLocation? {
        val obj = daemon.diagQuery("nas", "cell_location") ?: return null
        val nrObj = obj["nr5g_serving"]
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
        val lteObj = obj["lte_serving"]
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
        return DiagCellLocation(
            nr5gArfcn = obj["nr5g_arfcn"]?.jsonPrimitive?.longOrNull,
            servingPlmnAscii = obj["serving_plmn_ascii"]?.jsonPrimitive?.contentOrNull,
            nr5gServing = nrObj?.let {
                DiagNr5gServingCell(
                    mcc = it["mcc"]?.jsonPrimitive?.intOrNull,
                    mnc = it["mnc"]?.jsonPrimitive?.intOrNull,
                    tac = it["tac"]?.jsonPrimitive?.longOrNull,
                    tacHex = it["tac_hex"]?.jsonPrimitive?.contentOrNull,
                    nci = it["nci"]?.jsonPrimitive?.longOrNull,
                    nciHex = it["nci_hex"]?.jsonPrimitive?.contentOrNull,
                    pci = it["pci"]?.jsonPrimitive?.intOrNull,
                    rsrpRaw = it["rsrp_raw"]?.jsonPrimitive?.intOrNull,
                    rsrqRaw = it["rsrq_raw"]?.jsonPrimitive?.intOrNull,
                    snr0p1db = it["snr_0p1db"]?.jsonPrimitive?.intOrNull,
                )
            },
            lteServing = lteObj?.let {
                DiagLteServingCell(
                    ueInIdle = it["ue_in_idle"]?.jsonPrimitive?.booleanOrNull ?: false,
                    mcc = it["mcc"]?.jsonPrimitive?.intOrNull,
                    mnc = it["mnc"]?.jsonPrimitive?.intOrNull,
                    tac = it["tac"]?.jsonPrimitive?.intOrNull,
                    tacHex = it["tac_hex"]?.jsonPrimitive?.contentOrNull,
                    globalCellId = it["global_cell_id"]?.jsonPrimitive?.longOrNull,
                    globalCellIdHex = it["global_cell_id_hex"]?.jsonPrimitive?.contentOrNull,
                )
            },
        )
    }

    /** One-shot NAS_GET_TX_RX_INFO for LTE (radio_if = 8). */
    suspend fun txRxInfoLte(): DiagTxRxInfo? {
        val obj = daemon.diagQuery("nas", "tx_rx_info_lte") ?: return null
        return parseTxRxInfo(obj)
    }

    /** One-shot NAS_GET_TX_RX_INFO for NR5G (radio_if = 9). */
    suspend fun txRxInfoNr5g(): DiagTxRxInfo? {
        val obj = daemon.diagQuery("nas", "tx_rx_info_nr5g") ?: return null
        return parseTxRxInfo(obj)
    }

    private fun parseTxRxInfo(obj: JsonObject): DiagTxRxInfo {
        fun chain(key: String): DiagRxChain? {
            val c = obj[key]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
                ?: return null
            return DiagRxChain(
                isRadioTuned = c["is_radio_tuned"]?.jsonPrimitive?.booleanOrNull ?: false,
                rxPower0p1dbm = c["rx_power_0p1dbm"]?.jsonPrimitive?.intOrNull,
                ecio0p1db = c["ecio_0p1db"]?.jsonPrimitive?.intOrNull,
                rsrp0p1dbm = c["rsrp_0p1dbm"]?.jsonPrimitive?.intOrNull,
                phase = c["phase"]?.jsonPrimitive?.intOrNull,
                rsrq0p1db = c["rsrq_0p1db"]?.jsonPrimitive?.intOrNull,
            )
        }
        val txObj = obj["tx"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
        return DiagTxRxInfo(
            rx0 = chain("rx0"),
            rx1 = chain("rx1"),
            rx2 = chain("rx2"),
            rx3 = chain("rx3"),
            tx = txObj?.let {
                DiagTxInfo(
                    isInTraffic = it["is_in_traffic"]?.jsonPrimitive?.booleanOrNull ?: false,
                    txPower0p1dbm = it["tx_power_0p1dbm"]?.jsonPrimitive?.intOrNull,
                )
            },
        )
    }

    /** One-shot NAS_GET_LTE_CPHY_CA_INFO — Carrier Aggregation status. */
    suspend fun lteCphyCa(): DiagLteCphyCa? {
        val obj = daemon.diagQuery("nas", "lte_cphy_ca") ?: return null
        return DiagLteCphyCa(
            caActive = obj["ca_active"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    /** One-shot NAS_GET_RF_BAND_INFO — current band + channel per RAT. */
    suspend fun rfBandInfo(): DiagRfBandInfo? {
        val obj = daemon.diagQuery("nas", "rf_band_info") ?: return null
        val entries = obj["entries"]?.jsonArray
            ?.mapNotNull { entry ->
                val e = entry.jsonObject
                DiagRfBandEntry(
                    radioIf = e["radio_if"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
                    radioIfText = e["radio_if_text"]?.jsonPrimitive?.contentOrNull ?: "unknown",
                    activeBand = e["active_band"]?.jsonPrimitive?.intOrNull ?: 0,
                    activeChannel = e["active_channel"]?.jsonPrimitive?.longOrNull ?: 0L,
                )
            } ?: emptyList()
        return DiagRfBandInfo(entries = entries)
    }

    /** One-shot NAS_GET_HOME_NETWORK — SIM home network mcc/mnc/desc. */
    suspend fun homeNetwork(): DiagHomeNetwork? {
        val obj = daemon.diagQuery("nas", "home_network") ?: return null
        return DiagHomeNetwork(
            mcc = obj["mcc"]?.jsonPrimitive?.intOrNull,
            mnc = obj["mnc"]?.jsonPrimitive?.intOrNull,
            description = obj["description"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /** One-shot NAS_GET_OPERATOR_NAME — first UTF-16BE name (e.g. "中国联通"). */
    suspend fun operatorName(): String? {
        val obj = daemon.diagQuery("nas", "operator_name") ?: return null
        return obj["name"]?.jsonPrimitive?.contentOrNull
    }

    /** One-shot DMS_GET_BAND_CAPABILITIES — see qmi-fields-v3.md §3.
     *
     *  Wire format on Snapdragon X80 / 8 Elite is `u16 count + u16[]`
     *  band-number lists in TLV 0x12 (sub-6 LTE+NR refarmable) and
     *  TLV 0x13 (NR5G FR1 subset incl. n77/n78), not the older
     *  4×u64 NR5G bitmask documented in libqmi-glib. The legacy
     *  `lte_bitmask_hex` is still parsed and kept for older modems
     *  that emit TLV 0x11 instead of TLV 0x12. */
    suspend fun bandCapabilities(): DiagBandCaps? {
        val obj = daemon.diagQuery("dms", "band_capabilities") ?: return null
        val tlv12 = obj["bands_tlv12"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.intOrNull }
            ?: emptyList()
        val tlv13 = obj["bands_tlv13"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.intOrNull }
            ?: emptyList()
        return DiagBandCaps(
            legacyBitmaskHex = obj["legacy_bitmask_hex"]?.jsonPrimitive?.contentOrNull,
            lteBitmaskHex = obj["lte_bitmask_hex"]?.jsonPrimitive?.contentOrNull,
            bandsTlv12 = tlv12,
            bandsTlv13 = tlv13,
            vendorTlv10RawHex = obj["vendor_tlv10_raw_hex"]?.jsonPrimitive?.contentOrNull,
        )
    }

    companion object {
        /** Decode a `diag_indication.payload` of `source = "sig_info"`
         *  into a typed [DiagSignalInfo]. The SIG_INFO_IND wire
         *  format mirrors GET_SIGNAL_INFO, so this delegates to
         *  [parseSignalInfo]. */
        fun parseSignalInfoPayload(payload: JsonObject): DiagSignalInfo =
            parseSignalInfoStatic(payload)

        fun parseSysInfoPayload(payload: JsonObject): DiagSysInfo =
            parseSysInfoStatic(payload)

        fun parseRfBandPayload(payload: JsonObject): DiagRfBandInfo =
            parseRfBandStatic(payload)

        // ── Internal static parsers — keep instance methods using
        //    these to avoid duplicating logic.

        internal fun parseSignalInfoStatic(obj: JsonObject): DiagSignalInfo {
            val lte = obj["lte"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
            val nr = obj["nr5g"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
            val nrExt = obj["nr5g_ext"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
            val gsm = obj["gsm"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
            val wcdma = obj["wcdma"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
            return DiagSignalInfo(
                lte = lte?.let {
                    DiagLteSignal(
                        rssiDbm = it["rssi_dbm"]?.jsonPrimitive?.intOrNull,
                        rsrqDb = it["rsrq_db"]?.jsonPrimitive?.intOrNull,
                        rsrpDbm = it["rsrp_dbm"]?.jsonPrimitive?.intOrNull,
                        snr0p1db = it["snr_0p1db"]?.jsonPrimitive?.intOrNull,
                    )
                },
                nr5g = nr?.let {
                    DiagNr5gSignal(
                        rsrpDbm = it["rsrp_dbm"]?.jsonPrimitive?.intOrNull,
                        snr0p1db = it["snr_0p1db"]?.jsonPrimitive?.intOrNull,
                    )
                },
                nr5gExtRsrq0p5db = nrExt?.get("rsrq_0p5db")?.jsonPrimitive?.intOrNull,
                gsmRssiDbm = gsm?.get("rssi_dbm")?.jsonPrimitive?.intOrNull,
                wcdma = wcdma?.let {
                    DiagWcdmaSignal(
                        rssiDbm = it["rssi_dbm"]?.jsonPrimitive?.intOrNull,
                        ecio0p5dbNeg = it["ecio_0p5db_neg"]?.jsonPrimitive?.intOrNull,
                    )
                },
            )
        }

        internal fun parseSysInfoStatic(obj: JsonObject): DiagSysInfo = DiagSysInfo(
            lteSrvStatus = obj["lte_srv_status"]?.jsonPrimitive?.intOrNull,
            nr5gSrvStatus = obj["nr5g_srv_status"]?.jsonPrimitive?.intOrNull,
            nr5gSrvStatusText = obj["nr5g_srv_status_text"]?.jsonPrimitive?.contentOrNull,
            endcValue = obj["endc_value"]?.jsonPrimitive?.longOrNull,
            isNr5gSa = obj["is_nr5g_sa"]?.jsonPrimitive?.booleanOrNull ?: false,
            isEndcNsa = obj["is_endc_nsa"]?.jsonPrimitive?.booleanOrNull ?: false,
            servingPlmn = obj["serving_plmn"]?.jsonPrimitive?.contentOrNull,
        )

        internal fun parseRfBandStatic(obj: JsonObject): DiagRfBandInfo {
            val entries = obj["entries"]?.jsonArray
                ?.mapNotNull { entry ->
                    val e = entry.jsonObject
                    DiagRfBandEntry(
                        radioIf = e["radio_if"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
                        radioIfText = e["radio_if_text"]?.jsonPrimitive?.contentOrNull ?: "unknown",
                        activeBand = e["active_band"]?.jsonPrimitive?.intOrNull ?: 0,
                        activeChannel = e["active_channel"]?.jsonPrimitive?.longOrNull ?: 0L,
                    )
                } ?: emptyList()
            return DiagRfBandInfo(entries = entries)
        }
    }

    private fun parseSessionStatus(obj: JsonObject): DiagSessionStatus {
        val ids = obj["announced_service_ids_hex"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: emptyList()
        return DiagSessionStatus(
            nasAvailable = obj["nas_available"]?.jsonPrimitive?.boolean ?: false,
            dmsAvailable = obj["dms_available"]?.jsonPrimitive?.boolean ?: false,
            announcedServers = obj["announced_servers"]?.jsonPrimitive?.intOrNull ?: 0,
            announcedServiceIdsHex = ids,
        )
    }

    private fun parseSignalInfo(obj: JsonObject): DiagSignalInfo = parseSignalInfoStatic(obj)

    private fun parseIds(obj: JsonObject): DiagIds {
        val perSlot = obj["imei_per_slot"]?.jsonArray
            ?.mapNotNull { entry ->
                val e = entry.jsonObject
                val slot = e["slot"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val imei = e["imei"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                slot to imei
            } ?: emptyList()
        return DiagIds(
            esn = obj["esn"]?.jsonPrimitive?.contentOrNull,
            imei = obj["imei"]?.jsonPrimitive?.contentOrNull,
            meid = obj["meid"]?.jsonPrimitive?.contentOrNull,
            imeiSv = obj["imei_sv"]?.jsonPrimitive?.contentOrNull,
            imeiPerSlot = perSlot,
        )
    }
}

// ── Data classes ────────────────────────────────────────────────────────

data class DiagSessionStatus(
    val nasAvailable: Boolean,
    val dmsAvailable: Boolean,
    val announcedServers: Int,
    val announcedServiceIdsHex: List<String>,
)

data class DiagSignalInfo(
    val lte: DiagLteSignal? = null,
    val nr5g: DiagNr5gSignal? = null,
    val nr5gExtRsrq0p5db: Int? = null,
    val gsmRssiDbm: Int? = null,
    val wcdma: DiagWcdmaSignal? = null,
) {
    /** True when no per-RAT TLV came back (modem in NO_SERVICE). */
    fun isEmpty(): Boolean =
        lte == null && nr5g == null && gsmRssiDbm == null && wcdma == null
}

data class DiagLteSignal(
    val rssiDbm: Int?,
    val rsrqDb: Int?,
    val rsrpDbm: Int?,
    val snr0p1db: Int?,
)

data class DiagNr5gSignal(
    val rsrpDbm: Int?,
    val snr0p1db: Int?,
)

data class DiagWcdmaSignal(
    val rssiDbm: Int?,
    val ecio0p5dbNeg: Int?,
)

data class DiagIds(
    val esn: String?,
    val imei: String?,
    val meid: String?,
    val imeiSv: String?,
    /** `(slot_index, imei)` pairs for dual-SIM modems. */
    val imeiPerSlot: List<Pair<Int, String>>,
)

data class DiagDeviceRev(
    val basebandVersion: String?,
    val bootCodeRevision: String?,
    val priRevision: String?,
)

data class DiagOperatingMode(
    val mode: Int?,
    val modeText: String?,
    val offlineReason: Int?,
)

data class DiagSysInfo(
    val lteSrvStatus: Int?,
    val nr5gSrvStatus: Int?,
    val nr5gSrvStatusText: String?,
    val endcValue: Long?,
    val isNr5gSa: Boolean,
    val isEndcNsa: Boolean,
    val servingPlmn: String?,
)

data class DiagCellLocation(
    val nr5gArfcn: Long?,
    val servingPlmnAscii: String?,
    val nr5gServing: DiagNr5gServingCell?,
    val lteServing: DiagLteServingCell? = null,
)

/** LTE serving cell (TLV 0x13 of NAS_GET_CELL_LOCATION_INFO).
 *  Populated only when the modem is registered on LTE/EN-DC NSA;
 *  null while idle on NR5G SA or out of coverage. */
data class DiagLteServingCell(
    val ueInIdle: Boolean,
    val mcc: Int?,
    val mnc: Int?,
    val tac: Int?,
    val tacHex: String?,
    val globalCellId: Long?,
    val globalCellIdHex: String?,
)

/** NAS_GET_TX_RX_INFO snapshot: per-receive-chain RSRP/Ec/Io and TX
 *  power. RX/TX values are quantised to 0.1 dBm; UI divides by 10
 *  before display. Daemon emits null when the modem returns the
 *  i32::MIN sentinel (chain idle / not measured). */
data class DiagTxRxInfo(
    val rx0: DiagRxChain?,
    val rx1: DiagRxChain?,
    val rx2: DiagRxChain?,
    val rx3: DiagRxChain?,
    val tx: DiagTxInfo?,
)

data class DiagRxChain(
    val isRadioTuned: Boolean,
    val rxPower0p1dbm: Int?,
    val ecio0p1db: Int?,
    val rsrp0p1dbm: Int?,
    val phase: Int?,
    val rsrq0p1db: Int?,
)

data class DiagTxInfo(
    val isInTraffic: Boolean,
    val txPower0p1dbm: Int?,
)

data class DiagNr5gServingCell(
    val mcc: Int?,
    val mnc: Int?,
    val tac: Long?,
    val tacHex: String?,
    val nci: Long?,
    val nciHex: String?,
    val pci: Int?,
    val rsrpRaw: Int?,
    val rsrqRaw: Int?,
    val snr0p1db: Int?,
)

data class DiagLteCphyCa(
    val caActive: Boolean,
)

data class DiagRfBandInfo(
    val entries: List<DiagRfBandEntry>,
)

data class DiagRfBandEntry(
    val radioIf: Int,
    val radioIfText: String,
    val activeBand: Int,
    val activeChannel: Long,
)

data class DiagHomeNetwork(
    val mcc: Int?,
    val mnc: Int?,
    val description: String?,
)

/** Typed indication event, one variant per daemon `source` tag. */
sealed class DiagEvent {
    data class SignalInfoChanged(val info: DiagSignalInfo) : DiagEvent()
    data class SysInfoChanged(val info: DiagSysInfo) : DiagEvent()
    data class RfBandChanged(val info: DiagRfBandInfo) : DiagEvent()
    /** Modem reported a serving-system change (PLMN / RAT / roaming).
     *  No decoded payload — VM should re-query `cellLocation`. */
    object ServingSystemChanged : DiagEvent()
}

data class DiagBandCaps(
    val legacyBitmaskHex: String?,
    val lteBitmaskHex: String?,
    /** 3GPP band numbers from TLV 0x12 (sub-6 LTE+NR refarmable
     *  superset on Snapdragon 8 Elite). Empty when the modem emits
     *  the legacy bitmask form instead. */
    val bandsTlv12: List<Int>,
    /** 3GPP band numbers from TLV 0x13 (NR5G FR1 subset). */
    val bandsTlv13: List<Int>,
    /** TLV 0x10 raw 8-byte hex — vendor-private semantics, kept
     *  surface-level for diagnostics. */
    val vendorTlv10RawHex: String?,
)
