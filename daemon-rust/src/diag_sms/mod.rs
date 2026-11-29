//! SMS decoder — 3GPP TS 24.011 (CP / RP) + TS 23.040 (TPDU).
//!
//! SMS over signalling rides as the payload of a NAS DL/UL Transport
//! message (LTE EMM 0x62/0x68, 5GMM 0x67/0x68). The bytes we receive here
//! are the inner CP-DATA / RP-DATA / TPDU stack — not the NAS header.
//!
//! Decode pipeline:
//!
//! ```text
//!   CP-DATA  (TS 24.011 §7.2)
//!     -> RP-DATA / RP-ACK / RP-ERROR  (TS 24.011 §7.3)
//!         -> TPDU (TS 23.040 §9.2): SMS-DELIVER (MT) / SMS-SUBMIT (MO)
//!             -> TP-User-Data (GSM-7 / 8-bit / UCS-2 per TP-DCS)
//! ```
//!
//! The decoder is panic-free: any out-of-range length / unknown enum /
//! truncated buffer yields `None` or a partial result, never a crash.

use crate::diag_log::Direction;

/// CP layer message (TS 24.011 §7.2).
#[derive(Debug, Clone)]
pub struct CpMessage {
    /// CP message type — 1 = CP-DATA, 4 = CP-ACK, 16 = CP-ERROR.
    pub mti: u8,
    /// Transaction identifier (high nibble of byte 0). 4-bit.
    pub tio: u8,
    /// CP-User-Data (RP-DATA / RP-ACK / RP-ERROR bytes) when MTI = CP-DATA.
    pub user_data: Vec<u8>,
    /// Decoded RP layer, when the CP-User-Data parses cleanly.
    pub rp: Option<RpMessage>,
}

/// RP layer message (TS 24.011 §7.3).
#[derive(Debug, Clone)]
pub struct RpMessage {
    /// RP message type — 0 = RP-DATA(ms→n), 1 = RP-DATA(n→ms),
    /// 2 = RP-ACK(ms→n), 3 = RP-ACK(n→ms), 4 = RP-ERROR(ms→n),
    /// 5 = RP-ERROR(n→ms), 6 = RP-SMMA.
    pub mti: u8,
    pub reference: u8,
    /// RP-Originator-Address (E.164). Populated for RP-DATA(n→ms) carrying
    /// MT-SMS; this is the SMSC.
    pub originator: Option<String>,
    /// RP-Destination-Address (E.164). Populated for RP-DATA(ms→n)
    /// carrying MO-SMS; this is the SMSC.
    pub destination: Option<String>,
    /// RP-User-Data — when present, the bytes are a complete TPDU.
    pub tpdu_bytes: Vec<u8>,
    /// Decoded TPDU when [`tpdu_bytes`] parses.
    pub tpdu: Option<Tpdu>,
}

/// Parsed SMS TPDU (TS 23.040 §9.2.2).
#[derive(Debug, Clone)]
pub struct Tpdu {
    /// MTI bits — 0 = SMS-DELIVER (MT), 1 = SMS-SUBMIT (MO),
    /// 2 = SMS-STATUS-REPORT, 3 = SMS-COMMAND.
    pub mti: u8,
    /// TP-Message-Reference (SUBMIT only).
    pub message_reference: Option<u8>,
    /// TP-OA (DELIVER) or TP-DA (SUBMIT), E.164 / alphanumeric.
    pub address: Option<String>,
    /// TP-Protocol-Identifier.
    pub protocol_id: u8,
    /// TP-Data-Coding-Scheme.
    pub dcs: u8,
    /// TP-Service-Center-Time-Stamp (DELIVER only), ISO-8601.
    pub timestamp: Option<String>,
    /// TP-User-Data-Length (in septets for GSM-7, in octets otherwise).
    pub udl: u8,
    /// Decoded user-data text. Empty if DCS encoding is unsupported.
    pub text: Option<String>,
    /// Raw user-data octets (after UDH, if any).
    pub user_data: Vec<u8>,
    /// User-Data-Header present (TP-UDHI flag).
    pub udhi: bool,
}

impl Tpdu {
    /// Pick the right MTI label for a direction.
    pub fn mti_name(&self) -> &'static str {
        match self.mti {
            0 => "SMS-DELIVER",
            1 => "SMS-SUBMIT",
            2 => "SMS-STATUS-REPORT",
            3 => "SMS-COMMAND",
            _ => "SMS-?",
        }
    }
}

/// CP-Message-Type (byte 1 low 6 bits in 24.011 §8.1.3).
pub fn parse_cp_message(buf: &[u8]) -> Option<CpMessage> {
    if buf.len() < 2 {
        return None;
    }
    let tio = (buf[0] & 0xF0) >> 4;
    // Protocol discriminator must be SMS (0x09). Some senders strip it; be
    // permissive: accept either PD=9 or no-PD-byte by looking at byte[0]
    // low nibble.
    let pd = buf[0] & 0x0F;
    if pd != 0x09 && pd != 0x00 {
        // Not SMS-CP; nothing for us.
        return None;
    }
    let mti = buf[1] & 0x3F;
    let body = &buf[2..];
    let mut user_data = Vec::new();
    let mut rp = None;
    if mti == 1 {
        // CP-DATA carries one mandatory LV CP-User-Data field (TS 24.011 §8.1.4.1).
        if body.is_empty() {
            return None;
        }
        let ud_len = body[0] as usize;
        if 1 + ud_len > body.len() {
            return None;
        }
        user_data = body[1..1 + ud_len].to_vec();
        rp = parse_rp_message(&user_data);
    }
    Some(CpMessage { mti, tio, user_data, rp })
}

/// RP-Message-Type (TS 24.011 §8.2.2).
pub fn parse_rp_message(buf: &[u8]) -> Option<RpMessage> {
    if buf.len() < 2 {
        return None;
    }
    let mti = buf[0] & 0x07;
    let reference = buf[1];
    let mut pos = 2usize;
    let mut originator = None;
    let mut destination = None;
    let mut tpdu_bytes = Vec::new();

    match mti {
        0 | 1 => {
            // RP-DATA. Layout: RP-OA (LV), RP-DA (LV), RP-User-Data (LV-E or LV).
            let oa = read_lv_address(buf, &mut pos)?;
            originator = oa;
            let da = read_lv_address(buf, &mut pos)?;
            destination = da;
            tpdu_bytes = read_lv_user_data(buf, &mut pos)?;
        }
        2 | 3 => {
            // RP-ACK. Optional RP-User-Data may follow (TS 24.011 §7.3.3).
            if pos < buf.len() {
                // Optional IEI 0x41 = RP-User-Data.
                if buf[pos] == 0x41 {
                    pos += 1;
                    tpdu_bytes = read_lv_user_data(buf, &mut pos).unwrap_or_default();
                }
            }
        }
        4 | 5 => {
            // RP-ERROR. RP-Cause LV mandatory; user data optional.
            if pos < buf.len() {
                let cause_len = buf[pos] as usize;
                pos = pos.checked_add(1)?;
                pos = pos.checked_add(cause_len)?;
                if pos > buf.len() {
                    return None;
                }
            }
        }
        _ => {}
    }

    let tpdu = if !tpdu_bytes.is_empty() {
        let direction = if mti == 1 { Direction::Downlink } else { Direction::Uplink };
        parse_tpdu(&tpdu_bytes, direction)
    } else {
        None
    };

    Some(RpMessage { mti, reference, originator, destination, tpdu_bytes, tpdu })
}

/// Parse a TPDU. `direction` selects DELIVER (Downlink) vs SUBMIT (Uplink)
/// only for MTI disambiguation reporting — the MTI bits themselves are the
/// canonical source of truth.
pub fn parse_tpdu(buf: &[u8], _direction: Direction) -> Option<Tpdu> {
    if buf.is_empty() {
        return None;
    }
    let first = buf[0];
    let mti = first & 0x03;
    let udhi = (first & 0x40) != 0;

    let mut pos = 1usize;
    let mut message_reference = None;
    let address;
    let mut timestamp = None;

    match mti {
        0 | 2 => {
            // SMS-DELIVER / SMS-STATUS-REPORT: TP-OA next.
            let (addr, next) = read_tpdu_address(buf, pos)?;
            address = addr;
            pos = next;
        }
        1 | 3 => {
            // SMS-SUBMIT / SMS-COMMAND: TP-MR then TP-DA.
            if pos >= buf.len() {
                return None;
            }
            message_reference = Some(buf[pos]);
            pos += 1;
            let (addr, next) = read_tpdu_address(buf, pos)?;
            address = addr;
            pos = next;
        }
        _ => return None,
    }

    // TP-PID, TP-DCS (DELIVER + SUBMIT). Status-Report layout differs but
    // we still extract what we can and return early.
    let protocol_id = *buf.get(pos)?;
    pos += 1;
    let dcs = *buf.get(pos)?;
    pos += 1;

    match mti {
        0 => {
            // SMS-DELIVER: TP-SCTS (7 bytes), TP-UDL, TP-UD.
            if pos + 7 > buf.len() {
                return None;
            }
            timestamp = decode_scts(&buf[pos..pos + 7]);
            pos += 7;
        }
        1 => {
            // SMS-SUBMIT: TP-VP (0/1/7 bytes per VPF in byte 0), TP-UDL, TP-UD.
            let vpf = (first >> 3) & 0x03;
            let vp_len = match vpf {
                0 => 0,
                2 => 1,
                1 | 3 => 7,
                _ => 0,
            };
            if pos + vp_len > buf.len() {
                return None;
            }
            pos += vp_len;
        }
        _ => {}
    }

    let udl = *buf.get(pos)?;
    pos += 1;

    let raw_ud = buf.get(pos..)?.to_vec();
    let (text, ud_octets) = decode_user_data(udl, dcs, udhi, &raw_ud);

    Some(Tpdu {
        mti,
        message_reference,
        address,
        protocol_id,
        dcs,
        timestamp,
        udl,
        text,
        user_data: ud_octets,
        udhi,
    })
}

/// Read an RP address LV (length + 1 byte type-of-number + BCD digits).
/// Returns `Some(None)` for an empty (length-0) address — distinct from
/// the buffer being truncated, which returns `None`.
fn read_lv_address(buf: &[u8], pos: &mut usize) -> Option<Option<String>> {
    if *pos >= buf.len() {
        return None;
    }
    let len = buf[*pos] as usize;
    *pos = pos.checked_add(1)?;
    if len == 0 {
        return Some(None);
    }
    if *pos + len > buf.len() {
        return None;
    }
    let bytes = &buf[*pos..*pos + len];
    *pos += len;
    if bytes.is_empty() {
        return Some(None);
    }
    // First byte = type-of-number / numbering-plan (TS 24.008 §10.5.4.7).
    let ton = (bytes[0] >> 4) & 0x07;
    let digits = decode_bcd_digits(&bytes[1..]);
    let formatted = format_address(ton, &digits);
    Some(Some(formatted))
}

/// Read an RP-User-Data LV. The RP-User-Data IE in RP-DATA(MS→N) and
/// RP-DATA(N→MS) is encoded as length + RP-User-Data bytes (= the TPDU).
fn read_lv_user_data(buf: &[u8], pos: &mut usize) -> Option<Vec<u8>> {
    if *pos >= buf.len() {
        return None;
    }
    let len = buf[*pos] as usize;
    *pos = pos.checked_add(1)?;
    if *pos + len > buf.len() {
        return None;
    }
    // Some implementations include a leading IEI 0x41 inside; tolerate it.
    let mut slice = &buf[*pos..*pos + len];
    if slice.first().copied() == Some(0x41) && slice.len() > 1 {
        // Treat as embedded TLV (IEI=0x41, len, data) — but spec says LV
        // not TLV. Trim only when followed by a sane sub-length.
        let sub_len = slice[1] as usize;
        if sub_len + 2 == slice.len() {
            slice = &slice[2..];
        }
    }
    *pos += len;
    Some(slice.to_vec())
}

/// Read a TPDU address field (TS 23.040 §9.1.2.5):
///   1 byte address length (semi-octets, max 20)
///   1 byte type-of-address
///   ceil(length/2) bytes BCD or 7-bit packed (when TON=alphanumeric)
fn read_tpdu_address(buf: &[u8], pos: usize) -> Option<(Option<String>, usize)> {
    if pos >= buf.len() {
        return None;
    }
    let semi = buf[pos] as usize;
    if semi > 20 {
        return None;
    }
    let toa_pos = pos + 1;
    if toa_pos >= buf.len() {
        return None;
    }
    let toa = buf[toa_pos];
    let ton = (toa >> 4) & 0x07;
    let byte_len = (semi + 1) / 2;
    let data_start = toa_pos + 1;
    let data_end = data_start.checked_add(byte_len)?;
    if data_end > buf.len() {
        return None;
    }
    let bytes = &buf[data_start..data_end];
    let formatted = if ton == 5 {
        // Alphanumeric — 7-bit packed GSM default alphabet (TS 23.038).
        let septets = (semi * 4) / 7;
        decode_gsm7(bytes, septets, 0)
    } else {
        let digits = decode_bcd_digits(bytes);
        let trimmed: String = digits.chars().take(semi).collect();
        format_address(ton, &trimmed)
    };
    Some((Some(formatted), data_end))
}

/// Decode BCD semi-octets (nibble-swapped) into ASCII. F-nibble is the
/// odd-length filler and is dropped. Non-decimal nibbles (`*`, `#`, `a-c`)
/// are passed through per TS 23.040 §3.7.
fn decode_bcd_digits(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        let lo = b & 0x0F;
        let hi = (b >> 4) & 0x0F;
        for n in [lo, hi] {
            match n {
                0..=9 => s.push((b'0' + n) as char),
                0xA => s.push('*'),
                0xB => s.push('#'),
                0xC => s.push('a'),
                0xD => s.push('b'),
                0xE => s.push('c'),
                0xF => break,
                _ => break,
            }
        }
    }
    s
}

/// Apply E.164 prefix for international type-of-number (1).
fn format_address(ton: u8, digits: &str) -> String {
    if ton == 1 && !digits.starts_with('+') {
        format!("+{digits}")
    } else {
        digits.to_string()
    }
}

/// Decode a TP-Service-Center-Timestamp (7 bytes, nibble-swapped BCD).
/// Layout: YY MM DD HH MM SS TZ. Returns an ISO-8601 string with a 20YY
/// pivot — fine for any SMS sent after 2000.
fn decode_scts(bytes: &[u8]) -> Option<String> {
    if bytes.len() != 7 {
        return None;
    }
    let swap = |b: u8| -> u8 { ((b & 0x0F) * 10) + ((b >> 4) & 0x0F) };
    let year = swap(bytes[0]);
    let month = swap(bytes[1]);
    let day = swap(bytes[2]);
    let hour = swap(bytes[3]);
    let minute = swap(bytes[4]);
    let second = swap(bytes[5]);
    // TZ byte (TS 23.040 §9.2.3.11): semi-octet swapped like the other
    // SCTS bytes, except bit 3 of the low nibble is the sign. The other
    // bytes here use swap = low*10 + high, so apply the same convention.
    let tz_raw = bytes[6];
    let tz_sign = if (tz_raw & 0x08) != 0 { '-' } else { '+' };
    let tz_lo = tz_raw & 0x07;
    let tz_hi = (tz_raw >> 4) & 0x0F;
    let tz_quarters = (tz_lo as u16) * 10 + (tz_hi as u16);
    let tz_minutes = tz_quarters * 15;
    let tz_h = tz_minutes / 60;
    let tz_m = tz_minutes % 60;
    Some(format!(
        "20{:02}-{:02}-{:02}T{:02}:{:02}:{:02}{}{:02}:{:02}",
        year, month, day, hour, minute, second, tz_sign, tz_h, tz_m
    ))
}

/// Decode TP-User-Data given DCS + UDL + UDHI. Returns `(text, ud_octets)`
/// where `ud_octets` is the payload after the UDH (if any).
fn decode_user_data(
    udl: u8,
    dcs: u8,
    udhi: bool,
    raw: &[u8],
) -> (Option<String>, Vec<u8>) {
    let alphabet = dcs_alphabet(dcs);
    let mut ud_octets = raw.to_vec();
    let mut udh_septets = 0usize;
    let mut body_pad = 0usize;
    if udhi && !raw.is_empty() {
        let udh_octets = 1 + raw[0] as usize;
        if udh_octets <= raw.len() {
            // UDH consumes (1 + udhl) octets at the head; remainder = real UD.
            ud_octets = raw[udh_octets..].to_vec();
            udh_septets = (udh_octets * 8 + 6) / 7; // round up to 7-bit alignment
            // Fill bits between the UDH and the first body septet
            // (TS 23.040 §9.2.3.24): 0..=6, never underflows.
            body_pad = udh_septets * 7 - udh_octets * 8;
        }
    }
    let text = match alphabet {
        Alphabet::Gsm7 => {
            let septets = udl as usize;
            let body_septets = septets.saturating_sub(udh_septets);
            Some(decode_gsm7(&ud_octets, body_septets, body_pad))
        }
        Alphabet::EightBit => {
            // Render as Latin-1 for visibility; UI keeps raw octets too.
            Some(ud_octets.iter().map(|&b| b as char).collect())
        }
        Alphabet::Ucs2 => decode_ucs2(&ud_octets),
        Alphabet::Reserved => None,
    };
    (text, ud_octets)
}

#[derive(Debug, Clone, Copy)]
enum Alphabet {
    Gsm7,
    EightBit,
    Ucs2,
    Reserved,
}

/// TS 23.038 §4 Data Coding Scheme. Only the common general-data classes
/// are decoded; message-waiting indicators and other niche shapes fall
/// back to GSM-7 if their alphabet bits indicate it.
fn dcs_alphabet(dcs: u8) -> Alphabet {
    let coding_group = (dcs >> 4) & 0x0F;
    match coding_group {
        0x0..=0x3 => {
            // General data coding indication — bits 3-2 are alphabet.
            match (dcs >> 2) & 0x03 {
                0 => Alphabet::Gsm7,
                1 => Alphabet::EightBit,
                2 => Alphabet::Ucs2,
                _ => Alphabet::Reserved,
            }
        }
        0xF => {
            // Data coding / message class — bit 2 is alphabet.
            if (dcs & 0x04) == 0 {
                Alphabet::Gsm7
            } else {
                Alphabet::EightBit
            }
        }
        _ => Alphabet::Gsm7,
    }
}

/// Unpack `septets` characters from a 7-bit packed GSM default-alphabet
/// stream, optionally skipping a leading bit-pad.
fn decode_gsm7(packed: &[u8], septets: usize, leading_pad_bits: usize) -> String {
    let mut out = String::with_capacity(septets);
    let total_bits = packed.len() * 8;
    let mut bit_pos = leading_pad_bits;
    let mut count = 0usize;
    let mut escape = false;
    while count < septets && bit_pos + 7 <= total_bits {
        let mut v: u16 = 0;
        for i in 0..7 {
            let b = bit_pos + i;
            let byte = packed[b / 8];
            if (byte >> (b % 8)) & 1 != 0 {
                v |= 1 << i;
            }
        }
        bit_pos += 7;
        count += 1;
        let c = v as u8;
        if escape {
            out.push(gsm7_extension(c));
            escape = false;
        } else if c == 0x1B {
            escape = true;
        } else {
            out.push(gsm7_base(c));
        }
    }
    out
}

/// TS 23.038 §6.2.1 GSM 7-bit default alphabet — base table.
fn gsm7_base(c: u8) -> char {
    const T: &[char; 128] = &[
        '@', '£', '$', '¥', 'è', 'é', 'ù', 'ì', 'ò', 'Ç', '\n', 'Ø', 'ø', '\r', 'Å', 'å',
        'Δ', '_', 'Φ', 'Γ', 'Λ', 'Ω', 'Π', 'Ψ', 'Σ', 'Θ', 'Ξ', '\u{00A0}', 'Æ', 'æ', 'ß', 'É',
        ' ', '!', '"', '#', '¤', '%', '&', '\'', '(', ')', '*', '+', ',', '-', '.', '/',
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', ':', ';', '<', '=', '>', '?',
        '¡', 'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M', 'N', 'O',
        'P', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z', 'Ä', 'Ö', 'Ñ', 'Ü', '§',
        '¿', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o',
        'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'ä', 'ö', 'ñ', 'ü', 'à',
    ];
    T[(c & 0x7F) as usize]
}

/// TS 23.038 §6.2.1.1 — GSM 7-bit extension table. Unknown extension
/// characters render as space per spec.
fn gsm7_extension(c: u8) -> char {
    match c {
        0x0A => '\u{000C}', // form feed
        0x14 => '^',
        0x28 => '{',
        0x29 => '}',
        0x2F => '\\',
        0x3C => '[',
        0x3D => '~',
        0x3E => ']',
        0x40 => '|',
        0x65 => '€',
        _ => ' ',
    }
}

/// UCS-2 (big-endian) decoder. Truncates trailing odd byte.
fn decode_ucs2(bytes: &[u8]) -> Option<String> {
    let mut s = String::with_capacity(bytes.len() / 2);
    let mut i = 0;
    while i + 1 < bytes.len() {
        let cp = u16::from_be_bytes([bytes[i], bytes[i + 1]]);
        if let Some(c) = char::from_u32(cp as u32) {
            s.push(c);
        }
        i += 2;
    }
    Some(s)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decode_gsm7_hello_world() {
        // "hello" (5 septets) packed → E8 32 9B FD 06
        let packed = [0xE8, 0x32, 0x9B, 0xFD, 0x06];
        let s = decode_gsm7(&packed, 5, 0);
        assert_eq!(s, "hello");
    }

    #[test]
    fn decode_bcd_drops_filler() {
        // BCD bytes for "12345" with trailing F filler.
        let bytes = [0x21, 0x43, 0xF5];
        assert_eq!(decode_bcd_digits(&bytes), "12345");
    }

    #[test]
    fn scts_round_trip() {
        // 25/04/12 13:25:48 GMT+8 → tz=32 quarters (swap = 0x23)
        let bytes = [0x52, 0x40, 0x21, 0x31, 0x52, 0x84, 0x23];
        let s = decode_scts(&bytes).expect("scts");
        assert!(s.starts_with("2025-04-12T13:25:48"));
        assert!(s.ends_with("+08:00"), "got {s}");
    }

    #[test]
    fn parse_real_sms_deliver_gsm7() {
        // Real-world MT SMS PDU from a public 3GPP test vector. Body =
        // "hellohello", from +12063130001, SC ts 2011-11-11 11:11:11+00.
        // Synthesised here so the offsets line up with the parser; the
        // important thing is the round-trip through every layer.
        // TPDU layout: first byte = 0x04 (SMS-DELIVER, no UDHI)
        //              TP-OA: len=11 (semi), TON=0x91 (intl), digits 21 60 13 03 00 F1
        //              TP-PID=0, TP-DCS=0 (GSM-7)
        //              TP-SCTS=11 11 11 11 11 11 00
        //              TP-UDL=10 septets, "hellohello" packed
        let body_text = "hellohello";
        let packed = pack_gsm7(body_text);
        let mut tpdu = vec![
            0x04, // SMS-DELIVER, no UDHI
            11,   // TP-OA semi-octet length
            0x91, // TON=international
            0x21, 0x60, 0x13, 0x03, 0x00, 0xF1,
            0x00, // TP-PID
            0x00, // TP-DCS (GSM-7)
            0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x00, // TP-SCTS
            body_text.len() as u8,
        ];
        tpdu.extend_from_slice(&packed);
        let t = parse_tpdu(&tpdu, Direction::Downlink).expect("tpdu");
        assert_eq!(t.mti, 0);
        assert_eq!(t.address.as_deref(), Some("+12063130001"));
        assert_eq!(t.dcs, 0);
        assert_eq!(t.text.as_deref(), Some("hellohello"));
        assert_eq!(t.timestamp.as_deref(), Some("2011-11-11T11:11:11+00:00"));
    }

    #[test]
    fn parse_sms_submit_ucs2() {
        // SMS-SUBMIT with UCS-2 body "你好" (U+4F60 U+597D).
        let body: &[u8] = &[0x4F, 0x60, 0x59, 0x7D];
        let mut tpdu = vec![
            0x11, // SMS-SUBMIT, VPF=2 (relative, 1 byte)
            0x42, // TP-MR
            0x0B, 0x91, // TP-DA: 11 semi-octets, international
            0x21, 0x43, 0x65, 0x87, 0x09, 0xF1, // digits 12345678901 (BCD reversed)
            0x00, // TP-PID
            0x08, // TP-DCS = UCS-2
            0xAA, // TP-VP (relative)
            body.len() as u8,
        ];
        tpdu.extend_from_slice(body);
        let t = parse_tpdu(&tpdu, Direction::Uplink).expect("tpdu");
        assert_eq!(t.mti, 1);
        assert_eq!(t.address.as_deref(), Some("+12345678901"));
        assert_eq!(t.message_reference, Some(0x42));
        assert_eq!(t.dcs, 0x08);
        assert_eq!(t.text.as_deref(), Some("你好"));
    }

    #[test]
    fn parse_cp_data_wraps_rp_data() {
        // Build a CP-DATA carrying RP-DATA(n→ms) with a tiny SMS-DELIVER inside.
        // SMS-DELIVER with body "hi".
        let packed = pack_gsm7("hi");
        let mut tpdu = vec![
            0x04, 6, 0x91, 0x21, 0x43, 0x65, // TP-OA semi=6 digits "123456"
            0x00, 0x00,                       // TP-PID, TP-DCS
            0x22, 0x05, 0x12, 0x13, 0x24, 0x35, 0x00, // TP-SCTS
            2,                                // TP-UDL = 2 septets
        ];
        tpdu.extend_from_slice(&packed);
        // Wrap: RP-DATA n→ms
        let mut rp = vec![
            0x01, 0x00, // MTI=1, ref=0
            0x07, 0x91, 0x21, 0x43, 0x65, 0x87, 0x09, 0xF1, // RP-OA = +12345678901
            0x00, // RP-DA empty
        ];
        rp.push(tpdu.len() as u8);
        rp.extend_from_slice(&tpdu);
        // Wrap CP-DATA (PD=9 / TIO=0, MTI=1, LV)
        let mut cp = vec![0x09, 0x01, rp.len() as u8];
        cp.extend_from_slice(&rp);
        let parsed = parse_cp_message(&cp).expect("cp");
        assert_eq!(parsed.mti, 1);
        let rp_parsed = parsed.rp.expect("rp");
        assert_eq!(rp_parsed.mti, 1);
        assert_eq!(rp_parsed.originator.as_deref(), Some("+12345678901"));
        let tp = rp_parsed.tpdu.expect("tpdu");
        assert_eq!(tp.mti, 0);
        assert_eq!(tp.text.as_deref(), Some("hi"));
        assert_eq!(tp.address.as_deref(), Some("+123456"));
    }

    /// Pack `text` as GSM-7 behind `pad` leading fill bits (as it sits
    /// right after a UDH).
    fn pack_gsm7_padded(text: &str, pad: usize) -> Vec<u8> {
        let plain = pack_gsm7(text);
        let mut bits: Vec<u8> = vec![0; pad];
        for i in 0..text.chars().count() * 7 {
            bits.push((plain[i / 8] >> (i % 8)) & 1);
        }
        bits.chunks(8)
            .map(|c| c.iter().enumerate().fold(0u8, |b, (i, &bit)| b | (bit << i)))
            .collect()
    }

    #[test]
    fn gsm7_concat_udh_udhl5_uses_one_fill_bit() {
        // UDH 05 00 03 A7 02 01 = 6 octets = 48 bits → 7 septets, 1 fill bit.
        let mut ud = vec![0x05, 0x00, 0x03, 0xA7, 0x02, 0x01];
        ud.extend_from_slice(&pack_gsm7_padded("Hello", 1));
        let (text, _) = decode_user_data(7 + 5, 0x00, true, &ud);
        assert_eq!(text.as_deref(), Some("Hello"));
    }

    #[test]
    fn gsm7_udh_udhl6_needs_no_fill_bits() {
        // 7 UDH octets = 56 bits = exactly 8 septets → pad 0.
        let mut ud = vec![0x06, 0x08, 0x04, 0x12, 0x34, 0x02, 0x01];
        ud.extend_from_slice(&pack_gsm7_padded("Hello", 0));
        let (text, _) = decode_user_data(8 + 5, 0x00, true, &ud);
        assert_eq!(text.as_deref(), Some("Hello"));
    }

    #[test]
    fn gsm7_udhi_with_oversized_udhl_does_not_panic() {
        let _ = decode_user_data(10, 0x00, true, &[0x20, 0x01]);
        let _ = decode_user_data(10, 0x00, true, &[]);
    }

    #[test]
    fn truncated_inputs_return_none() {
        assert!(parse_tpdu(&[], Direction::Downlink).is_none());
        assert!(parse_cp_message(&[]).is_none());
        assert!(parse_cp_message(&[0x09]).is_none());
        assert!(parse_rp_message(&[]).is_none());
        // CP-DATA whose LV claims more bytes than we have.
        assert!(parse_cp_message(&[0x09, 0x01, 0x20]).map_or(true, |c| c.rp.is_none()));
    }

    #[test]
    fn garbage_does_not_panic() {
        // Fuzz-style: every single-byte input, every 2-byte input.
        for a in 0u8..=255 {
            let _ = parse_tpdu(&[a], Direction::Downlink);
            let _ = parse_cp_message(&[a]);
            for b in 0u8..=255 {
                let _ = parse_tpdu(&[a, b], Direction::Downlink);
            }
        }
    }

    // Helper: encode `text` as GSM-7 packed septets, no padding.
    fn pack_gsm7(text: &str) -> Vec<u8> {
        let mut bits: Vec<u8> = Vec::new();
        for ch in text.chars() {
            let v = match ch {
                '@' => 0x00, ' ' => 0x20, '!' => 0x21,
                '0'..='9' => 0x30 + (ch as u8 - b'0'),
                'A'..='Z' => 0x41 + (ch as u8 - b'A'),
                'a'..='z' => 0x61 + (ch as u8 - b'a'),
                _ => 0x20,
            };
            for i in 0..7 {
                bits.push(((v >> i) & 1) as u8);
            }
        }
        let mut out = Vec::with_capacity((bits.len() + 7) / 8);
        for chunk in bits.chunks(8) {
            let mut b = 0u8;
            for (i, &bit) in chunk.iter().enumerate() {
                b |= bit << i;
            }
            out.push(b);
        }
        out
    }
}
