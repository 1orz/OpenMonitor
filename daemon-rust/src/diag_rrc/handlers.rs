//! `LogHandler` adapters for 0xB0C0 (LTE) / 0xB821 (NR5G) — emit
//! structured `Decoded` variants.
//!
//! Phase 3.2 Stage B: for DL-DCCH-Message PDUs we run the
//! [`asn1`](super::asn1) outer-CHOICE decoder and attach the resulting
//! `Vec<DecodedIe>` to the `Decoded::*RrcOta` record. Other channels
//! (BCCH, CCCH, PCCH, MCCH) still ship `ies: vec![]` — they'll get
//! their own decoders as Phase 3.4 needs them.
//!
//! v30 LTE subpackets (and any future segmented NR layout) feed the
//! per-handler [`Reassembler`](super::reassembly::Reassembler). The
//! handler delays IE decode until the final segment arrives — the
//! reassembled PDU then drops into hampi exactly as a single-frame PDU
//! would.

use std::cell::RefCell;
use std::time::Instant;

use crate::decoded_ie::DecodedIe;
use crate::diag_log::{hex, Decoded, LogHandler, LogPacket};

use super::{
    asn1,
    lte::{parse_lte_rrc_ota, LtePduChannel},
    nr::{parse_nr5g_rrc_ota, Nr5gPduChannel},
    reassembly::{Key, Outcome, Rat, Reassembler},
};

/// Per-channel dispatcher for LTE: every LTE RRC channel that 36.331 defines
/// gets routed to its hampi-backed decoder. Unknown / not-yet-mapped channels
/// fall back to an empty `Vec<DecodedIe>` so the UI still shows the hex.
fn lte_decode(channel: LtePduChannel, pdu: &[u8]) -> Vec<DecodedIe> {
    match channel {
        LtePduChannel::DlDcch => asn1::lte_dl_dcch_to_ies(pdu),
        LtePduChannel::UlDcch => asn1::lte_ul_dcch_to_ies(pdu),
        LtePduChannel::DlCcch => asn1::lte_dl_ccch_to_ies(pdu),
        LtePduChannel::UlCcch => asn1::lte_ul_ccch_to_ies(pdu),
        LtePduChannel::BcchBch => asn1::lte_bcch_bch_to_ies(pdu),
        LtePduChannel::BcchDlSch => asn1::lte_bcch_dl_sch_to_ies(pdu),
        LtePduChannel::PcchBch => asn1::lte_pcch_to_ies(pdu),
        LtePduChannel::McchBcch => asn1::lte_mcch_to_ies(pdu),
    }
}

/// Per-channel dispatcher for NR. UL-CCCH1 is a Rel-16 extension carried on
/// `UlCcch` in the Qualcomm subpacket header; we currently can't tell them
/// apart from the diag log alone, so UL-CCCH PDUs try `UL_CCCH_Message`
/// first and only the hampi UPER decode failure path is left to flag the
/// alternative shape via the hex fallback.
fn nr_decode(channel: Nr5gPduChannel, pdu: &[u8]) -> Vec<DecodedIe> {
    match channel {
        Nr5gPduChannel::DlDcch => asn1::nr_dl_dcch_to_ies(pdu),
        Nr5gPduChannel::UlDcch => asn1::nr_ul_dcch_to_ies(pdu),
        Nr5gPduChannel::DlCcch => asn1::nr_dl_ccch_to_ies(pdu),
        Nr5gPduChannel::UlCcch => asn1::nr_ul_ccch_to_ies(pdu),
        Nr5gPduChannel::UlCcch1 => asn1::nr_ul_ccch1_to_ies(pdu),
        Nr5gPduChannel::BcchBch => asn1::nr_bcch_bch_to_ies(pdu),
        Nr5gPduChannel::BcchDlSch => asn1::nr_bcch_dl_sch_to_ies(pdu),
        Nr5gPduChannel::Pcch => asn1::nr_pcch_to_ies(pdu),
    }
}

// Thread-local reassemblers — one per (LTE/NR) bearer. Threading model:
// a single dispatch thread per DIAG transport drives both handlers, so
// per-thread state is equivalent to per-transport state. Keeping the
// handler structs zero-sized lets registration sites construct them via
// `Arc::new(LteRrcOtaHandler)` without touching files outside `diag_rrc/`.
thread_local! {
    static LTE_REASM: RefCell<Reassembler> = RefCell::new(Reassembler::new());
    static NR_REASM: RefCell<Reassembler> = RefCell::new(Reassembler::new());
}

pub struct LteRrcOtaHandler;

impl LogHandler for LteRrcOtaHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        let p = match parse_lte_rrc_ota(pkt.payload) {
            Ok(p) => p,
            Err(e) => return Decoded::Raw {
                description: format!("LTE_RRC_OTA parse_err={:?} payload={} bytes", e, pkt.payload.len()),
            },
        };

        // Fast path: v2-v29 always emit `total_segments=Some(1)`/`is_last=true`,
        // so the reassembler completes on the first push.
        let key = Key { rat: Rat::Lte, pci: p.pci, sfn: p.sfn, channel: p.channel as u8 };
        let outcome = LTE_REASM.with(|r| {
            r.borrow_mut().push(
                key, p.segment_id, p.total_segments, p.is_last, &p.pdu, Instant::now(),
            )
        });
        match outcome {
            Outcome::Complete { pdu } => {
                let ies = lte_decode(p.channel, &pdu);
                // X80 (8 Elite) firmware ciphers a subset of RRC bodies
                // with RSA-2048 — we still get the subpacket header so
                // PCI / channel / EARFCN are visible, but the PDU bytes
                // look like noise and never decode. Flag for the UI.
                let encrypted = ies.is_empty() && looks_encrypted(&pdu);
                Decoded::LteRrcOta {
                    channel: p.channel.name().to_string(),
                    earfcn: p.earfcn,
                    pci: p.pci,
                    sfn: p.sfn,
                    rrc_rel_maj: p.rrc_rel_maj,
                    rrc_rel_min: p.rrc_rel_min,
                    pdu_hex: hex(&pdu),
                    ies,
                    encrypted,
                }
            }
            Outcome::Pending => Decoded::Raw {
                description: format!(
                    "rrc-reassembly-pending pci={} sfn={} channel={} segment={}",
                    p.pci, p.sfn, p.channel.name(), p.segment_id,
                ),
            },
            Outcome::Incomplete { pci, sfn, channel, segments_seen, reason } => Decoded::Raw {
                description: format!(
                    "rrc-reassembly-incomplete pci={} sfn={} channel={} segments={} reason={}",
                    pci, sfn, channel, segments_seen, reason,
                ),
            },
        }
    }
}

/// Shannon entropy in bits/byte. Cipher output is uniform (~8.0); plain
/// ASN.1 PER (small alphabet, fixed framing) sits well below ~6.0. We
/// flag bodies ≥ [`ENCRYPTION_ENTROPY_BITS`] as suspected ciphertext.
fn shannon_bits_per_byte(bytes: &[u8]) -> f32 {
    if bytes.len() < 16 {
        // Too short to estimate entropy meaningfully — skip the check.
        return 0.0;
    }
    let mut counts = [0u32; 256];
    for &b in bytes {
        counts[b as usize] += 1;
    }
    let len = bytes.len() as f32;
    let mut h = 0.0f32;
    for &c in counts.iter() {
        if c == 0 {
            continue;
        }
        let p = c as f32 / len;
        h -= p * p.log2();
    }
    h
}

const ENCRYPTION_ENTROPY_BITS: f32 = 7.5;

fn looks_encrypted(bytes: &[u8]) -> bool {
    shannon_bits_per_byte(bytes) >= ENCRYPTION_ENTROPY_BITS
}

pub struct Nr5gRrcOtaHandler;

impl LogHandler for Nr5gRrcOtaHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        let p = match parse_nr5g_rrc_ota(pkt.payload) {
            Ok(p) => p,
            Err(e) => return Decoded::Raw {
                description: format!("NR5G_RRC_OTA parse_err={:?} payload={} bytes", e, pkt.payload.len()),
            },
        };
        let key = Key { rat: Rat::Nr, pci: p.pci, sfn: p.sfn, channel: p.channel as u8 };
        let outcome = NR_REASM.with(|r| {
            r.borrow_mut().push(
                key, p.segment_id, p.total_segments, p.is_last, &p.pdu, Instant::now(),
            )
        });
        match outcome {
            Outcome::Complete { pdu } => {
                let ies = nr_decode(p.channel, &pdu);
                let encrypted = ies.is_empty() && looks_encrypted(&pdu);
                Decoded::Nr5gRrcOta {
                    channel: p.channel.name().to_string(),
                    nr_arfcn: p.nr_arfcn,
                    pci: p.pci,
                    sfn: p.sfn,
                    nr_cell_id: p.nr_cell_id,
                    rrc_rel_maj: p.nr_rrc_rel_maj,
                    rrc_rel_min: p.nr_rrc_rel_min,
                    pdu_hex: hex(&pdu),
                    ies,
                    encrypted,
                }
            }
            Outcome::Pending => Decoded::Raw {
                description: format!(
                    "rrc-reassembly-pending pci={} sfn={} channel={} segment={}",
                    p.pci, p.sfn, p.channel.name(), p.segment_id,
                ),
            },
            Outcome::Incomplete { pci, sfn, channel, segments_seen, reason } => Decoded::Raw {
                description: format!(
                    "rrc-reassembly-incomplete pci={} sfn={} channel={} segments={} reason={}",
                    pci, sfn, channel, segments_seen, reason,
                ),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_log::{DiagSource, LogPacket, LogRouter};
    use std::sync::Arc;

    /// Build an LTE 0xB0C0 log packet with a v17 (SCAT v8-v24 layout)
    /// subpacket: 19-byte header + pdu.
    fn synth_lte_log_packet() -> Vec<u8> {
        // pdu_num=6 = DL_DCCH under the v15+ table that v17 subpackets use.
        synth_lte_log_packet_with_channel(6, &[0xAA, 0xBB, 0xCC, 0xDD])
    }

    fn synth_lte_log_packet_with_channel(channel: u8, pdu: &[u8]) -> Vec<u8> {
        let mut buf = vec![
            0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0xC0, 0xB0,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        ];
        let mut sub = Vec::new();
        sub.push(17);                                       // pkt_version (v17 → v8-v24 layout)
        sub.push(15);                                       // rrc_rel_maj
        sub.push(2);                                        // rrc_rel_min
        sub.push(0);                                        // rb_id
        sub.extend_from_slice(&453u16.to_le_bytes());       // pci
        sub.extend_from_slice(&627u32.to_le_bytes());       // earfcn
        sub.extend_from_slice(&12345u16.to_le_bytes());     // sfn_subfn (packed)
        sub.push(channel);                                  // pdu_num
        sub.extend_from_slice(&0u32.to_le_bytes());         // sib_mask
        sub.extend_from_slice(&(pdu.len() as u16).to_le_bytes()); // len
        sub.extend_from_slice(pdu);
        buf.extend_from_slice(&sub);
        let n = buf.len() as u16;
        buf[2..4].copy_from_slice(&n.to_le_bytes());
        buf[4..6].copy_from_slice(&n.to_le_bytes());
        buf
    }

    #[test]
    fn lte_handler_emits_structured() {
        let raw = synth_lte_log_packet();
        let pkt = LogPacket::parse(&raw).unwrap();
        let d = LteRrcOtaHandler.handle(&pkt);
        match d {
            Decoded::LteRrcOta { channel, pci, earfcn, sfn, pdu_hex, .. } => {
                assert_eq!(channel, "DL_DCCH");
                assert_eq!(pci, 453);
                assert_eq!(earfcn, 627);
                assert_eq!(sfn, 12345);
                assert_eq!(pdu_hex, "AA BB CC DD");
            }
            other => panic!("expected LteRrcOta, got {other:?}"),
        }
    }

    #[test]
    fn router_emits_record_with_decoded() {
        let raw = synth_lte_log_packet();
        let mut router = LogRouter::new();
        router.register(0xB0C0, Arc::new(LteRrcOtaHandler));
        let rec = router.dispatch(&raw, DiagSource::Fixture, 1_700_000_000).unwrap();
        assert_eq!(rec.log_code, 0xB0C0);
        assert!(matches!(rec.decoded, Some(Decoded::LteRrcOta { .. })));
    }

    fn synth_nr_log_packet() -> Vec<u8> {
        let mut buf = vec![
            0x10, 0x00, 0, 0, 0, 0, 0x21, 0xB8,
            0, 0, 0, 0, 0, 0, 0, 0,
        ];
        let pdu = [0xDE, 0xAD];
        buf.push(15); buf.push(2); buf.push(1); buf.push(0);
        buf.extend_from_slice(&627264u32.to_le_bytes());
        buf.extend_from_slice(&776u16.to_le_bytes());
        buf.extend_from_slice(&0u32.to_le_bytes());
        buf.extend_from_slice(&0u32.to_le_bytes());
        buf.extend_from_slice(&6789u32.to_le_bytes());
        buf.push(4);
        buf.extend_from_slice(&(pdu.len() as u16).to_le_bytes());
        buf.extend_from_slice(&pdu);
        let n = buf.len() as u16;
        buf[2..4].copy_from_slice(&n.to_le_bytes());
        buf[4..6].copy_from_slice(&n.to_le_bytes());
        buf
    }

    #[test]
    fn nr_handler_emits_structured() {
        let raw = synth_nr_log_packet();
        let pkt = LogPacket::parse(&raw).unwrap();
        let d = Nr5gRrcOtaHandler.handle(&pkt);
        match d {
            Decoded::Nr5gRrcOta { channel, nr_arfcn, pci, sfn, pdu_hex, .. } => {
                assert_eq!(channel, "DL_DCCH");
                assert_eq!(nr_arfcn, 627264);
                assert_eq!(pci, 776);
                assert_eq!(sfn, 6789);
                assert_eq!(pdu_hex, "DE AD");
            }
            other => panic!("expected Nr5gRrcOta, got {other:?}"),
        }
    }

    /// Synthesise an LTE DL-DCCH packet whose PDU starts with `0x40`
    /// (= outer c1, idx=4 → rrcConnectionReconfiguration) and verify the
    /// `ies` field carries the decode out to the consumer. Uses the new
    /// v17 SCAT layout (matching real X65 hardware shape).
    fn synth_lte_log_packet_with_pdu(pdu: &[u8]) -> Vec<u8> {
        // v17 (≥ v15) uses the new table: pdu_num=6 → DL_DCCH.
        synth_lte_log_packet_with_channel(6, pdu)
    }

    #[test]
    fn lte_handler_attaches_ies_for_dl_dcch() {
        use crate::decoded_ie::IeValue;
        let raw = synth_lte_log_packet_with_pdu(&[0x40, 0x00, 0x00]);
        let pkt = LogPacket::parse(&raw).unwrap();
        let d = LteRrcOtaHandler.handle(&pkt);
        match d {
            Decoded::LteRrcOta { ies, .. } => {
                assert_eq!(ies.len(), 1, "Stage B should produce 1 outer IE");
                match &ies[0].value {
                    IeValue::Named { code, name } => {
                        assert_eq!(*code, 4);
                        assert_eq!(name, "rrcConnectionReconfiguration");
                    }
                    other => panic!("expected Named, got {other:?}"),
                }
            }
            other => panic!("expected LteRrcOta, got {other:?}"),
        }
    }

    fn synth_nr_log_packet_with_pdu(channel: u8, pdu: &[u8]) -> Vec<u8> {
        let mut buf = vec![
            0x10, 0x00, 0, 0, 0, 0, 0x21, 0xB8,
            0, 0, 0, 0, 0, 0, 0, 0,
        ];
        buf.push(15); buf.push(2); buf.push(1); buf.push(0);
        buf.extend_from_slice(&627264u32.to_le_bytes());
        buf.extend_from_slice(&776u16.to_le_bytes());
        buf.extend_from_slice(&0u32.to_le_bytes());
        buf.extend_from_slice(&0u32.to_le_bytes());
        buf.extend_from_slice(&6789u32.to_le_bytes());
        buf.push(channel);
        buf.extend_from_slice(&(pdu.len() as u16).to_le_bytes());
        buf.extend_from_slice(pdu);
        let n = buf.len() as u16;
        buf[2..4].copy_from_slice(&n.to_le_bytes());
        buf[4..6].copy_from_slice(&n.to_le_bytes());
        buf
    }

    #[test]
    fn nr_handler_attaches_ies_for_dl_dcch() {
        use crate::decoded_ie::IeValue;
        // 0x00 = outer c1, idx=0 → rrcReconfiguration. Hampi decodes
        // this all the way to the empty-default RrcReconfiguration shell,
        // so the resulting IE is a `List` tree, not the old `Named` leaf.
        let raw = synth_nr_log_packet_with_pdu(4, &[0x00, 0x00]);
        let pkt = LogPacket::parse(&raw).unwrap();
        let d = Nr5gRrcOtaHandler.handle(&pkt);
        match d {
            Decoded::Nr5gRrcOta { ies, .. } => {
                assert_eq!(ies.len(), 1);
                let tree = format!("{:?}", ies[0].value);
                assert!(
                    matches!(ies[0].value, IeValue::List { .. }),
                    "expected hampi List tree, got {:?}", ies[0].value
                );
                assert!(
                    tree.contains("RrcReconfiguration"),
                    "expected variant name in tree, got: {tree}"
                );
            }
            other => panic!("expected Nr5gRrcOta, got {other:?}"),
        }
    }

    #[test]
    fn lte_handler_decodes_ul_dcch_via_hampi() {
        // UL_DCCH = pdu_num 8 under the v15+ table this v17 synth uses.
        // Phase 3.2 Stage C wires every LTE channel into hampi, so we
        // expect either a full IE tree (hampi succeeded) or a
        // `*-undecoded` hex IE (short fixture, hampi rejected) — but
        // never an empty vec.
        let buf = synth_lte_log_packet_with_channel(8, &[0x42, 0x88]);
        let pkt = LogPacket::parse(&buf).unwrap();
        let d = LteRrcOtaHandler.handle(&pkt);
        match d {
            Decoded::LteRrcOta { channel, ies, .. } => {
                assert_eq!(channel, "UL_DCCH");
                assert_eq!(ies.len(), 1, "Stage C must surface exactly one root IE");
                assert!(ies[0].name.contains("UL-DCCH-Message"));
            }
            other => panic!("expected LteRrcOta, got {other:?}"),
        }
    }

    // Synth a v30 LTE subpacket (23-byte header @ [1:24]) inside a full
    // 0xB0C0 log packet. v30 is the only band that carries segmentation.
    fn synth_lte_v30_packet(
        channel: u8,
        pci: u16,
        sfn_subfn: u16,
        segment_id: u8,
        total: u8,
        is_last: bool,
        pdu: &[u8],
    ) -> Vec<u8> {
        let mut buf = vec![
            0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0xC0, 0xB0,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        ];
        let mut sub = Vec::new();
        sub.push(30);                                       // pkt_version (v30)
        sub.push(15);                                       // rrc_rel_maj
        sub.push(2);                                        // rrc_rel_min
        sub.push(0x10);                                     // nr_rrc_rel_maj
        sub.push(0x60);                                     // nr_rrc_rel_min
        sub.push(0);                                        // rb_id
        sub.extend_from_slice(&pci.to_le_bytes());          // pci
        sub.extend_from_slice(&1506u32.to_le_bytes());      // earfcn
        sub.extend_from_slice(&sfn_subfn.to_le_bytes());    // sfn_subfn
        sub.push(channel);                                  // pdu_num
        sub.extend_from_slice(&0u32.to_le_bytes());         // sib_mask
        sub.extend_from_slice(&(pdu.len() as u16).to_le_bytes()); // len
        sub.push(total);                                    // unk1 = total_segments
        sub.push(if is_last { 1 } else { 0 });              // unk2 = is_last
        sub.push(segment_id);                               // segment_id
        sub.extend_from_slice(pdu);
        buf.extend_from_slice(&sub);
        let n = buf.len() as u16;
        buf[2..4].copy_from_slice(&n.to_le_bytes());
        buf[4..6].copy_from_slice(&n.to_le_bytes());
        buf
    }

    fn handle_lte(raw: &[u8]) -> Decoded {
        let pkt = LogPacket::parse(raw).unwrap();
        LteRrcOtaHandler.handle(&pkt)
    }

    // Acceptance #1: single-packet v30 (seg 0, total 1) — passes through
    // exactly like a v17 single frame; no buffering lingers.
    #[test]
    fn lte_v30_single_segment_passes_through() {
        // channel=4 (DL_DCCH), PDU `0x40 0x00 0x00` = outer c1 idx=4 →
        // rrcConnectionReconfiguration. Stage B IE decode should fire.
        let raw = synth_lte_v30_packet(6, 1001, 1, 0, 1, true, &[0x40, 0x00, 0x00]);
        match handle_lte(&raw) {
            Decoded::LteRrcOta { channel, pci, ies, pdu_hex, .. } => {
                assert_eq!(channel, "DL_DCCH");
                assert_eq!(pci, 1001);
                assert_eq!(pdu_hex, "40 00 00");
                assert_eq!(ies.len(), 1, "single-frame Stage B IE expected");
            }
            other => panic!("expected LteRrcOta, got {other:?}"),
        }
    }

    // Acceptance #2: two segments in order — final segment yields the
    // reassembled PDU and the IE tree decodes off the joined bytes.
    #[test]
    fn lte_v30_two_segment_in_order_reassembles() {
        // Same DL_DCCH 3-byte PDU split into 2 + 1.
        let raw0 = synth_lte_v30_packet(6, 2002, 2, 0, 2, false, &[0x40, 0x00]);
        let raw1 = synth_lte_v30_packet(6, 2002, 2, 1, 2, true,  &[0x00]);
        // First push pends.
        match handle_lte(&raw0) {
            Decoded::Raw { description } => assert!(description.starts_with("rrc-reassembly-pending"), "got {description}"),
            other => panic!("expected pending Raw, got {other:?}"),
        }
        // Second push completes — IE tree should decode.
        match handle_lte(&raw1) {
            Decoded::LteRrcOta { pdu_hex, ies, channel, .. } => {
                assert_eq!(channel, "DL_DCCH");
                assert_eq!(pdu_hex, "40 00 00", "joined bytes reach the consumer");
                assert_eq!(ies.len(), 1, "hampi sees the reassembled PDU");
            }
            other => panic!("expected reassembled LteRrcOta, got {other:?}"),
        }
    }

    // Acceptance #3: out-of-order — segment 1 arriving before segment 0
    // emits a raw `incomplete` so the UI sees something instead of silence.
    #[test]
    fn lte_v30_out_of_order_emits_incomplete_raw() {
        // Use a distinct (pci, sfn) so this test doesn't interfere with
        // residue from the prior in-order test (thread-local persists across
        // tests in the same #[cfg(test)] thread).
        let raw1 = synth_lte_v30_packet(6, 3003, 3, 1, 2, true, &[0x00]);
        match handle_lte(&raw1) {
            Decoded::Raw { description } => {
                assert!(
                    description.starts_with("rrc-reassembly-incomplete"),
                    "got {description}"
                );
                assert!(description.contains("orphan-tail-no-head"));
            }
            other => panic!("expected incomplete Raw, got {other:?}"),
        }
    }

    // Acceptance #4: TTL expiry — an orphan seg 0 from one "subscribe
    // session" must not pollute the next. We can't fast-forward the
    // handler's clock from outside, so drive the reassembler directly to
    // prove the sweep contract; the handler shares that exact buffer.
    #[test]
    fn ttl_expiry_drops_orphan_segment_zero() {
        use super::super::reassembly::{Key, Outcome, Rat, Reassembler};
        use std::time::{Duration, Instant};
        let mut r = Reassembler::new();
        let t0 = Instant::now();
        let key = Key { rat: Rat::Lte, pci: 4004, sfn: 4, channel: 4 };
        r.push(key, 0, Some(2), false, &[0xAA], t0);
        assert_eq!(r.pending_len(), 1, "seg 0 buffered");
        // After 6s, sweep on any subsequent push must drop the orphan.
        let t1 = t0 + Duration::from_secs(6);
        let probe = Key { rat: Rat::Lte, pci: 9999, sfn: 9, channel: 4 };
        let out = r.push(probe, 0, Some(1), true, &[0x00], t1);
        assert!(matches!(out, Outcome::Complete { .. }));
        assert_eq!(r.pending_len(), 0, "next subscribe state is clean");
    }
}
