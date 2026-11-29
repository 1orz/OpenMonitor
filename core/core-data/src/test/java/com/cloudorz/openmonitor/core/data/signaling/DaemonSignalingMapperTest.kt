package com.cloudorz.openmonitor.core.data.signaling

import com.cloudorz.openmonitor.core.data.ipc.DiagLogRecordFrame
import com.cloudorz.openmonitor.core.model.signaling.Direction
import com.cloudorz.openmonitor.core.model.signaling.Rat
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Locks in the JSON wire shape produced by daemon-rust
 * `DaemonFrame::DiagLogRecord{record}` so the mapper can't silently drift
 * when either side changes the canonical [DiagLogRecord]. Each test feeds
 * a raw JSON payload representative of what the daemon actually emits
 * (verified against `cargo run --example diag_pipeline_demo` output).
 */
class DaemonSignalingMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun frame(raw: String): DiagLogRecordFrame =
        DiagLogRecordFrame(json.parseToJsonElement(raw) as JsonObject)

    @Test
    fun `lte rrc dl_dcch maps to LTE DOWNLINK message`() {
        val raw = """
            {
              "source": "fixture",
              "log_code": 45248,
              "log_code_name": "LTE_RRC_OTA",
              "qclock_raw": 0,
              "received_at_ms": 1700000000000,
              "payload": [],
              "decoded": {
                "kind": "lte_rrc_ota",
                "channel": "DL_DCCH",
                "earfcn": 1300,
                "pci": 453,
                "sfn": 100,
                "rrc_rel_maj": 15,
                "rrc_rel_min": 2,
                "pdu_hex": "20 12 34 56"
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(Rat.LTE, msg.rat)
        assertEquals(Direction.DOWNLINK, msg.direction)
        assertEquals(RrcChannel.DL_DCCH, msg.channel)
        assertEquals(0xB0C0, msg.logCode)
        assertEquals("LTE_RRC_OTA", msg.logCodeName)
        assertEquals(453, msg.cell.pci)
        assertEquals(1300, msg.cell.arfcn)
        assertEquals("20 12 34 56", msg.pduHex)
        assertEquals(4, msg.pduLengthBytes)
        assertEquals(1700000000000L, msg.timestamp)
    }

    @Test
    fun `nr rrc bcch maps to 5G with nr_arfcn`() {
        val raw = """
            {
              "source": "fixture",
              "log_code": 47137,
              "log_code_name": "NR5G_RRC_OTA",
              "qclock_raw": 0,
              "received_at_ms": 1700000000000,
              "payload": [],
              "decoded": {
                "kind": "nr5g_rrc_ota",
                "channel": "BCCH_BCH",
                "nr_arfcn": 627264,
                "pci": 776,
                "sfn": 5,
                "nr_cell_id": 74565,
                "rrc_rel_maj": 17,
                "rrc_rel_min": 1,
                "pdu_hex": "1C 8E"
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(Rat.NR5G, msg.rat)
        assertEquals(Direction.DOWNLINK, msg.direction) // BCCH is implicitly DL
        assertEquals(RrcChannel.BCCH_BCH, msg.channel)
        assertEquals(627264, msg.cell.arfcn)
        assertEquals(776, msg.cell.pci)
    }

    @Test
    fun `lte emm plain maps to NAS channel with msg name`() {
        val raw = """
            {
              "source": "fixture",
              "log_code": 45292,
              "log_code_name": "LTE_NAS_EMM_PLAIN_IN",
              "qclock_raw": 0,
              "received_at_ms": 0,
              "payload": [],
              "decoded": {
                "kind": "lte_emm_plain",
                "direction": "downlink",
                "msg_type": 66,
                "msg_name": "Attach accept",
                "ie_bytes_hex": "27 0B"
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(Rat.LTE, msg.rat)
        assertEquals(Direction.DOWNLINK, msg.direction)
        assertEquals(RrcChannel.NAS, msg.channel)
        assertEquals("[EMM] Attach accept", msg.messageName)
        assertEquals("27 0B", msg.pduHex)
    }

    @Test
    fun `5gmm plain ul maps to NR5G uplink NAS`() {
        val raw = """
            {
              "source": "fixture",
              "log_code": 47487,
              "log_code_name": "NR5G_NAS_5GMM_PLAIN_IN",
              "qclock_raw": 0,
              "received_at_ms": 0,
              "payload": [],
              "decoded": {
                "kind": "nr5gmm_plain",
                "direction": "uplink",
                "msg_type": 65,
                "msg_name": "Registration request",
                "ie_bytes_hex": "7E 00"
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(Rat.NR5G, msg.rat)
        assertEquals(Direction.UPLINK, msg.direction)
        assertEquals(RrcChannel.NAS, msg.channel)
        assertEquals("[5GMM] Registration request", msg.messageName)
    }

    @Test
    fun `ims sip maps to IMS row with plaintext detail`() {
        val raw = """
            {
              "source": "diag_router_seqpacket",
              "log_code": 5480,
              "log_code_name": "IMS_SIP_MESSAGE",
              "qclock_raw": 0,
              "received_at_ms": 1700000000000,
              "payload": [],
              "decoded": {
                "kind": "ims_sip",
                "direction": "uplink",
                "start_line": "REGISTER sip:ims.mnc001.mcc460.3gppnetwork.org SIP/2.0",
                "method": "REGISTER",
                "status_code": null,
                "reason": null,
                "summary": "IMS_SIP_REGISTER->Request",
                "text": "REGISTER sip:ims.mnc001.mcc460.3gppnetwork.org SIP/2.0\nVia: SIP/2.0/UDP 10.0.0.2"
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(Rat.UNKNOWN, msg.rat)
        assertEquals(Direction.UPLINK, msg.direction)
        assertEquals(RrcChannel.IMS, msg.channel)
        assertEquals("IMS_SIP_REGISTER->Request", msg.messageName)
        assertEquals("REGISTER sip:ims.mnc001.mcc460.3gppnetwork.org SIP/2.0\nVia: SIP/2.0/UDP 10.0.0.2", msg.decodedJson)
        assertEquals(false, msg.isMock)
    }

    @Test
    fun `raw decoded variant is hidden from main signaling list`() {
        val raw = """
            {
              "source": "diag_router_seqpacket",
              "log_code": 47305,
              "log_code_name": "LTE_PUCCH_TX_REPORT",
              "qclock_raw": 0,
              "received_at_ms": 1700000000000,
              "payload": [1, 2, 255],
              "decoded": { "kind": "raw", "description": "unparsed modem log" }
            }
        """.trimIndent()
        assertNull(mapRecord(frame(raw)))
    }

    @Test
    fun `raw high layer signaling candidate remains visible`() {
        val raw = """
            {
              "source": "diag_router_seqpacket",
              "log_code": 47137,
              "log_code_name": "NR5G_RRC_OTA",
              "qclock_raw": 0,
              "received_at_ms": 1700000000000,
              "payload": [68, 104, 12, 34],
              "decoded": { "kind": "raw", "description": "NR5G_RRC_OTA parse_err=UnknownVersion payload=4 bytes" }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(Rat.NR5G, msg.rat)
        assertEquals("NR RRC OTA packet", msg.messageName)
        assertEquals("44 68 0C 22", msg.pduHex)
    }

    @Test
    fun `record without decoded block is dropped`() {
        val raw = """
            {
              "source": "fixture",
              "log_code": 1,
              "log_code_name": "UNKNOWN",
              "qclock_raw": 0,
              "received_at_ms": 0,
              "payload": []
            }
        """.trimIndent()
        assertNull(mapRecord(frame(raw)))
    }

    @Test
    fun `fixture source flags message as mock`() {
        val raw = """
            {
              "source": "fixture",
              "log_code": 45248,
              "log_code_name": "LTE_RRC_OTA",
              "qclock_raw": 0,
              "received_at_ms": 0,
              "payload": [],
              "decoded": {
                "kind": "lte_rrc_ota",
                "channel": "DL_DCCH",
                "earfcn": 1, "pci": 1, "sfn": 0,
                "rrc_rel_maj": 15, "rrc_rel_min": 2,
                "pdu_hex": ""
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals("fixture", msg.source)
        assertEquals(true, msg.isMock)
    }

    @Test
    fun `real diag source flags message as not mock`() {
        val raw = """
            {
              "source": "diag_router_seqpacket",
              "log_code": 45248,
              "log_code_name": "LTE_RRC_OTA",
              "qclock_raw": 0,
              "received_at_ms": 0,
              "payload": [],
              "decoded": {
                "kind": "lte_rrc_ota",
                "channel": "DL_DCCH",
                "earfcn": 1, "pci": 1, "sfn": 0,
                "rrc_rel_maj": 15, "rrc_rel_min": 2,
                "pdu_hex": ""
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals("diag_router_seqpacket", msg.source)
        assertEquals(false, msg.isMock)
    }

    @Test
    fun `missing source field leaves model source null and treats as real`() {
        // Older daemon builds may omit source entirely. Mapper must not
        // crash, and the row must not get a mock badge.
        val raw = """
            {
              "log_code": 45248,
              "log_code_name": "LTE_RRC_OTA",
              "qclock_raw": 0,
              "received_at_ms": 0,
              "payload": [],
              "decoded": {
                "kind": "lte_rrc_ota",
                "channel": "DL_DCCH",
                "earfcn": 1, "pci": 1, "sfn": 0,
                "rrc_rel_maj": 15, "rrc_rel_min": 2,
                "pdu_hex": ""
              }
            }
        """.trimIndent()
        val msg = mapRecord(frame(raw))!!
        assertEquals(null, msg.source)
        assertEquals(false, msg.isMock)
    }
}
