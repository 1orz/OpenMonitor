//! DCI wire-protocol helpers.
//!
//! The activation sequence sent to diag-router is a short series of
//! standard Qualcomm DIAG commands, followed by one `LOG_CONFIG_F`
//! (cmd 0x73) `SET_MASK` (sub-op 0x03) frame per `equip_id`, wrapped in
//! USER_SPACE_DATA (0x20) frames:
//!
//! | # | cmd  | meaning                              |
//! |---|------|--------------------------------------|
//! | 0 | 0x28 | clear all log masks                  |
//! | 1 | 0x33 | DCI lifecycle marker                 |
//! | 2 | 0x07 | SWITCH_LOGGING mode=2 (→ internal 1) |
//! | 3 | 0x33 | DCI lifecycle marker                 |
//! | 4 | 0x17 | DCI register (peripheral mask=ALL)   |
//! | 5…| 0x20 | USER_SPACE_DATA LOG_CONFIG_F SET per equip_id |
//!
//! Sending only SWITCH_LOGGING is not enough: the trailing SET_MASK frames
//! tell the modem **which log codes** to actually emit.
//!
//! Input mode 2 maps to internal mode 1 (MD subscription) in diag-router.
//! Only the SWITCH_LOGGING packet needs runtime patching: bytes [28..32]
//! are the client PID.

/// Cmd byte at offset 0 of every router-to-client frame.
pub const DCI_TYPE_BULK_LOG: u32 = 0x01;
pub const DCI_TYPE_LOG_FRAME: u32 = 0x02;
pub const DCI_TYPE_EXTENDED_HEADER: u32 = 0x04;
/// USER_SPACE_DATA frames carry the actual modem log packets we need.
pub const DCI_TYPE_USER_SPACE_DATA: u32 = 0x20;

/// Bytes 0..20 of a USER_SPACE_DATA frame are DCI's own wrapper. The
/// remaining bytes are the standard DIAG log packet (header starts with
/// cmd_code 0x10) that our existing `diag_log::LogPacket::parse` consumes.
pub const USER_SPACE_DATA_WRAPPER_LEN: usize = 20;

/// Returns the inner DIAG-log byte slice if `buf` is a USER_SPACE_DATA
/// frame, or `None` otherwise (bulk dumps / control frames / too-short).
pub fn extract_diag_log_bytes(buf: &[u8]) -> Option<&[u8]> {
    if buf.len() < USER_SPACE_DATA_WRAPPER_LEN + 16 {
        return None;
    }
    let cmd_field: [u8; 4] = buf[0..4].try_into().ok()?;
    if u32::from_le_bytes(cmd_field) != DCI_TYPE_USER_SPACE_DATA {
        return None;
    }
    Some(&buf[USER_SPACE_DATA_WRAPPER_LEN..])
}

// The control commands (clear-mask / lifecycle / switch-logging / DCI
// register) are generic diag-router protocol — same bytes for any client,
// not vendor-specific data. We spell them out as literals rather than
// replaying captured blobs so their meaning is auditable. The LOG_MASK
// SET frames are generated from scratch by `log_mask` from our own
// log-code list (no vendor bitmap bytes).

/// cmd 0x28 — clear all log masks.
const CMD_CLEAR_LOG_MASK: &[u8] = &[0x28, 0x00, 0x00, 0x00];
/// cmd 0x33 — DCI lifecycle marker.
const CMD_LIFECYCLE: &[u8] = &[0x33, 0x00, 0x00, 0x00];
/// cmd 0x17 — DCI register client. peripheral_mask = 0xFFFFFFFF (all),
/// then a fixed 14-byte tail observed identical across clients/firmware
/// (signal type + reserved). Not vendor data — it's the register opcode.
const CMD_DCI_REG: &[u8] = &[
    0x17, 0x00, 0x00, 0x00, 0xff, 0xff, 0xff, 0xff,
    0x07, 0x00, 0x12, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
];

/// SWITCH_LOGGING (cmd 0x07): mode=2 (→ internal MD subscription),
/// peripheral_mask=0xFFF, device_mask=1, hw_id=0xFFFFFFEA, the trailing
/// reserved=7 word, then a 4-byte PID slot patched at runtime.
fn switch_logging_packet(pid: u32) -> Vec<u8> {
    let mut p = vec![
        0x07, 0x00, 0x00, 0x00, // cmd 7
        0x02, 0x00, 0x00, 0x00, // mode = 2
        0xff, 0x0f, 0x00, 0x00, // peripheral_mask = 0xFFF
        0x00, 0x00, 0x00, 0x00, // pd_mask = 0
        0x01, 0x00, 0x00, 0x00, // device_mask = 1
        0xea, 0xff, 0xff, 0xff, // hw_id = -22
        0x07, 0x00, 0x00, 0x00, // reserved = 7
        0x00, 0x00, 0x00, 0x00, // pid (patched below)
    ];
    p[28..32].copy_from_slice(&pid.to_le_bytes());
    p
}

/// Build the full activation sequence:
///   clear-mask → lifecycle → SWITCH_LOGGING → lifecycle → DCI-register
///   → one self-generated LOG_CONFIG_F SET_MASK frame per equip_id.
///
/// The SET_MASK frames are produced by [`super::log_mask`] from
/// `SIGNALING_LOG_CODES` using the public DIAG format — no captured
/// vendor bitmaps. Only SWITCH_LOGGING carries our runtime PID.
pub fn init_packets(pid: u32) -> Vec<Vec<u8>> {
    let mut pkts = vec![
        CMD_CLEAR_LOG_MASK.to_vec(),
        CMD_LIFECYCLE.to_vec(),
        switch_logging_packet(pid),
        CMD_LIFECYCLE.to_vec(),
        CMD_DCI_REG.to_vec(),
    ];
    pkts.extend(crate::diag_dci::log_mask::signaling_set_mask_frames());
    pkts
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn init_sequence_control_then_masks() {
        let pkts = init_packets(0xDEADBEEF);
        // 5 control commands + one SET_MASK frame per equip (1 + 0xB) = 7.
        assert_eq!(pkts.len(), 7);
        assert_eq!(pkts[0][0], 0x28, "clear log mask");
        assert_eq!(pkts[1][0], 0x33, "lifecycle");
        assert_eq!(pkts[2][0], 0x07, "switch_logging");
        assert_eq!(pkts[3][0], 0x33, "lifecycle");
        assert_eq!(pkts[4][0], 0x17, "dci register");
        // Remaining are USER_SPACE_DATA SET_MASK frames.
        for sm in &pkts[5..] {
            assert_eq!(&sm[0..4], &[0x20, 0x00, 0x00, 0x00]);
            assert_eq!(sm[4], 0x73, "LOG_CONFIG_F");
        }
    }

    #[test]
    fn switch_logging_patches_pid() {
        let pkts = init_packets(0xDEADBEEF);
        let sw = &pkts[2];
        assert_eq!(u32::from_le_bytes(sw[0..4].try_into().unwrap()), 7);
        // Mode 2 → internal 1 (MD subscription).
        assert_eq!(u32::from_le_bytes(sw[4..8].try_into().unwrap()), 2);
        // Peripheral mask = 0xFFF (all).
        assert_eq!(u32::from_le_bytes(sw[8..12].try_into().unwrap()), 0x0FFF);
        // PID slot patched.
        assert_eq!(u32::from_le_bytes(sw[28..32].try_into().unwrap()), 0xDEADBEEF);
    }

    #[test]
    fn user_space_data_wrapper_strip() {
        let buf: Vec<u8> = vec![
            0x20, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0xf4, 0x00, 0x00, 0x00,
            0x98, 0x01, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00,
            0x10, 0x00, 0xe4, 0x00, 0xe4, 0x00, 0x81, 0xb1,
            0xcc, 0xa8, 0x51, 0x3b, 0xe5, 0x97, 0x10, 0x01,
        ];
        let inner = extract_diag_log_bytes(&buf).expect("strip");
        assert_eq!(inner[0], 0x10);
        assert_eq!(u16::from_le_bytes([inner[6], inner[7]]), 0xB181);
    }

    #[test]
    fn non_user_space_data_returns_none() {
        let mut buf = vec![0u8; 64];
        buf[0] = 0x02;
        assert!(extract_diag_log_bytes(&buf).is_none());
    }
}
