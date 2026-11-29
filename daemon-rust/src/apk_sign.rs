//! APK Signing Block reader: SHA-256 of the signer certificates in an
//! installed APK (same idea as KernelSU's `apk_sign.c`).
//!
//! Layout (all integers little-endian):
//!
//! ```text
//! [zip entries] [APK Signing Block] [central directory] [EOCD]
//!
//! APK Signing Block:
//!   u64 size_of_block            (excludes this field)
//!   repeated { u64 len; u32 id; u8 value[len - 4] }
//!   u64 size_of_block            (same value)
//!   "APK Sig Block 42"           (16-byte magic)
//!
//! v2 / v3 / v3.1 value:
//!   len-prefixed sequence of len-prefixed signer {
//!     len-prefixed signed_data {
//!       len-prefixed digests
//!       len-prefixed sequence of len-prefixed X.509 DER certificate
//!       ...
//!     }
//!     ...
//!   }
//! ```
//!
//! "len-prefixed" means a `u32` byte length followed by that many bytes.
//!
//! Signatures are **not** verified here. The only files we read are the
//! ones PackageManager installed (and verified) under `/data/app`, which no
//! app can write. What matters is that we look at the same certificates PM
//! trusted:
//!
//! * PM uses v3.1 / v3 when present and then never looks at v2, so a v2
//!   block can be a copy lifted from the genuine APK next to the attacker's
//!   own v3 block. Every signature-scheme block present must therefore match
//!   — checking "v2 or v3" would be bypassable.
//! * A v3 block may carry several signers for different SDK ranges, and PM
//!   only verifies the one for the running SDK. Every signer must match, not
//!   just the first.
//!
//! The input is untrusted and the release profile aborts on panic, so every
//! offset is bounds-checked (`get`, `checked_*`) and every size is capped.

use std::fmt;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

use sha2::{Digest, Sha256};

/// APK Signature Scheme v2 block id.
pub const BLOCK_ID_V2: u32 = 0x7109_871a;
/// APK Signature Scheme v3 block id.
pub const BLOCK_ID_V3: u32 = 0xf053_68c0;
/// APK Signature Scheme v3.1 block id (Android 13+ rotation targeting).
pub const BLOCK_ID_V31: u32 = 0x1b93_ad61;

const EOCD_MAGIC: u32 = 0x0605_4b50;
const ZIP64_LOCATOR_MAGIC: u32 = 0x0706_4b50;
/// EOCD record without its trailing comment.
const EOCD_SIZE: u64 = 22;
const MAX_COMMENT: u64 = 0xffff;
const SIG_BLOCK_MAGIC: &[u8; 16] = b"APK Sig Block 42";
/// `u64 size_of_block` + 16-byte magic at the end of the block.
const SIG_BLOCK_FOOTER: u64 = 24;
/// Real signing blocks are a few KiB (plus up to 4 KiB of verity padding).
const MAX_SIG_BLOCK: u64 = 8 << 20;
/// An RSA-4096 certificate is ~1.5 KiB.
const MAX_CERT: usize = 16 << 10;
const MAX_SIGNERS: usize = 8;

/// Certificate digests found in one signature-scheme block: SHA-256 of the
/// first certificate of each signer, in block order.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SchemeSigners {
    pub block_id: u32,
    pub cert_sha256: Vec<[u8; 32]>,
}

#[derive(Debug)]
pub enum ApkSignError {
    Io(io::Error),
    /// Not a well-formed (non-ZIP64) APK with an APK Signing Block.
    Malformed(&'static str),
}

impl fmt::Display for ApkSignError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ApkSignError::Io(e) => write!(f, "read failed: {e}"),
            ApkSignError::Malformed(what) => write!(f, "malformed APK: {what}"),
        }
    }
}

impl std::error::Error for ApkSignError {}

impl From<io::Error> for ApkSignError {
    fn from(e: io::Error) -> Self {
        ApkSignError::Io(e)
    }
}

fn malformed<T>(what: &'static str) -> Result<T, ApkSignError> {
    Err(ApkSignError::Malformed(what))
}

/// [`read_signers`] on the file at `path`.
pub fn read_signers_from_path(path: &Path) -> Result<Vec<SchemeSigners>, ApkSignError> {
    read_signers(&mut File::open(path)?)
}

/// Locate the APK Signing Block and return the signer certificate digests
/// of every v2 / v3 / v3.1 block in it. Other block ids (verity padding,
/// source stamp, dependency info, ...) are skipped. Duplicate scheme blocks
/// are rejected (PM would only look at one of them).
pub fn read_signers<R: Read + Seek>(r: &mut R) -> Result<Vec<SchemeSigners>, ApkSignError> {
    let file_len = r.seek(SeekFrom::End(0))?;
    let eocd = find_eocd(r, file_len)?;

    // ZIP64 APKs are not valid for v2+ signing; refuse rather than guess.
    if eocd >= 20 {
        let mut m = [0u8; 4];
        read_at(r, eocd - 20, &mut m)?;
        if u32::from_le_bytes(m) == ZIP64_LOCATOR_MAGIC {
            return malformed("ZIP64 not supported");
        }
    }

    let mut rec = [0u8; 8];
    read_at(r, eocd + 12, &mut rec)?;
    let cd_size = u64::from(u32::from_le_bytes([rec[0], rec[1], rec[2], rec[3]]));
    let cd_offset = u64::from(u32::from_le_bytes([rec[4], rec[5], rec[6], rec[7]]));
    if cd_offset.checked_add(cd_size) != Some(eocd) {
        return malformed("central directory does not end at EOCD");
    }
    if cd_offset < SIG_BLOCK_FOOTER + 8 {
        return malformed("no APK Signing Block");
    }

    let mut footer = [0u8; SIG_BLOCK_FOOTER as usize];
    read_at(r, cd_offset - SIG_BLOCK_FOOTER, &mut footer)?;
    if footer.get(8..) != Some(&SIG_BLOCK_MAGIC[..]) {
        return malformed("no APK Signing Block");
    }
    let size_of_block = le_u64(&footer, 0).ok_or(ApkSignError::Malformed("block size"))?;
    if size_of_block < SIG_BLOCK_FOOTER || size_of_block > MAX_SIG_BLOCK || size_of_block > cd_offset - 8 {
        return malformed("signing block size out of range");
    }

    // Whole block including the leading size field; at most MAX_SIG_BLOCK + 8.
    let block_len = size_of_block + 8;
    let mut block = vec![0u8; block_len as usize];
    read_at(r, cd_offset - block_len, &mut block)?;
    if le_u64(&block, 0) != Some(size_of_block) {
        return malformed("signing block size fields disagree");
    }
    let pairs_end = block.len() - SIG_BLOCK_FOOTER as usize;
    let pairs = block.get(8..pairs_end).ok_or(ApkSignError::Malformed("signing block"))?;
    parse_pairs(pairs)
}

/// Walk the id-value pairs of a signing block (without its size fields /
/// magic) and collect the signature-scheme blocks.
pub fn parse_pairs(mut pairs: &[u8]) -> Result<Vec<SchemeSigners>, ApkSignError> {
    let mut out: Vec<SchemeSigners> = Vec::new();
    while !pairs.is_empty() {
        let len = le_u64(pairs, 0).ok_or(ApkSignError::Malformed("pair length"))?;
        let rest = pairs.get(8..).ok_or(ApkSignError::Malformed("pair length"))?;
        if len < 4 || len > rest.len() as u64 {
            return malformed("pair length out of range");
        }
        let (pair, tail) = rest.split_at(len as usize);
        pairs = tail;

        let id = le_u32(pair, 0).ok_or(ApkSignError::Malformed("pair id"))?;
        if !matches!(id, BLOCK_ID_V2 | BLOCK_ID_V3 | BLOCK_ID_V31) {
            continue;
        }
        if out.iter().any(|s| s.block_id == id) {
            return malformed("duplicate signature scheme block");
        }
        let value = pair.get(4..).ok_or(ApkSignError::Malformed("pair value"))?;
        out.push(SchemeSigners { block_id: id, cert_sha256: parse_scheme_block(value)? });
    }
    Ok(out)
}

/// SHA-256 of the first certificate of every signer in a v2 / v3 / v3.1
/// block value. Those three schemes share the prefix of the layout we need.
fn parse_scheme_block(mut value: &[u8]) -> Result<Vec<[u8; 32]>, ApkSignError> {
    let mut signers = take_prefixed(&mut value).ok_or(ApkSignError::Malformed("signers"))?;
    let mut digests = Vec::new();
    while !signers.is_empty() {
        if digests.len() >= MAX_SIGNERS {
            return malformed("too many signers");
        }
        let mut signer = take_prefixed(&mut signers).ok_or(ApkSignError::Malformed("signer"))?;
        let mut signed_data =
            take_prefixed(&mut signer).ok_or(ApkSignError::Malformed("signed data"))?;
        take_prefixed(&mut signed_data).ok_or(ApkSignError::Malformed("digests"))?;
        let mut certs =
            take_prefixed(&mut signed_data).ok_or(ApkSignError::Malformed("certificates"))?;
        let cert = take_prefixed(&mut certs).ok_or(ApkSignError::Malformed("certificate"))?;
        if cert.is_empty() || cert.len() > MAX_CERT {
            return malformed("certificate size out of range");
        }
        digests.push(sha256(cert));
    }
    if digests.is_empty() {
        return malformed("no signers");
    }
    Ok(digests)
}

/// Check that every signer of every signature-scheme block is one of the
/// `accepted` certificate digests. Returns a human-readable reason on
/// failure (the digests are public, so they are fine to log / send).
pub fn verify(found: &[SchemeSigners], accepted: &[[u8; 32]]) -> Result<(), String> {
    if accepted.is_empty() {
        return Err("no expected signer digest compiled in".into());
    }
    if found.is_empty() {
        return Err("APK has no v2/v3 signature block".into());
    }
    for scheme in found {
        for d in &scheme.cert_sha256 {
            if !accepted.contains(d) {
                return Err(format!(
                    "{} signer cert sha256 {} is not the expected signer",
                    scheme_name(scheme.block_id),
                    hex(d)
                ));
            }
        }
    }
    Ok(())
}

pub fn scheme_name(id: u32) -> &'static str {
    match id {
        BLOCK_ID_V2 => "v2",
        BLOCK_ID_V3 => "v3",
        BLOCK_ID_V31 => "v3.1",
        _ => "unknown",
    }
}

pub fn hex(d: &[u8]) -> String {
    d.iter().map(|b| format!("{b:02x}")).collect()
}

fn sha256(data: &[u8]) -> [u8; 32] {
    let mut out = [0u8; 32];
    out.copy_from_slice(&Sha256::digest(data));
    out
}

/// Offset of the End Of Central Directory record. Like PM (and KernelSU),
/// take the record closest to the end whose comment-length field matches
/// its distance from EOF.
fn find_eocd<R: Read + Seek>(r: &mut R, file_len: u64) -> Result<u64, ApkSignError> {
    if file_len < EOCD_SIZE {
        return malformed("file too short");
    }
    let tail_len = file_len.min(EOCD_SIZE + MAX_COMMENT);
    let tail_start = file_len - tail_len;
    let mut tail = vec![0u8; tail_len as usize];
    read_at(r, tail_start, &mut tail)?;

    let mut comment = 0u64;
    while comment <= MAX_COMMENT && EOCD_SIZE + comment <= tail_len {
        let pos = (tail_len - EOCD_SIZE - comment) as usize;
        if le_u32(&tail, pos) == Some(EOCD_MAGIC)
            && le_u16(&tail, pos + 20).map(u64::from) == Some(comment)
        {
            return Ok(tail_start + pos as u64);
        }
        comment += 1;
    }
    malformed("no end of central directory")
}

fn read_at<R: Read + Seek>(r: &mut R, offset: u64, buf: &mut [u8]) -> io::Result<()> {
    r.seek(SeekFrom::Start(offset))?;
    r.read_exact(buf)
}

/// Split a `u32`-length-prefixed field off the front of `buf`.
fn take_prefixed<'a>(buf: &mut &'a [u8]) -> Option<&'a [u8]> {
    let len = le_u32(buf, 0)? as usize;
    let rest = buf.get(4..)?;
    if len > rest.len() {
        return None;
    }
    let (value, tail) = rest.split_at(len);
    *buf = tail;
    Some(value)
}

fn le_u16(b: &[u8], off: usize) -> Option<u16> {
    Some(u16::from_le_bytes(b.get(off..off.checked_add(2)?)?.try_into().ok()?))
}

fn le_u32(b: &[u8], off: usize) -> Option<u32> {
    Some(u32::from_le_bytes(b.get(off..off.checked_add(4)?)?.try_into().ok()?))
}

fn le_u64(b: &[u8], off: usize) -> Option<u64> {
    Some(u64::from_le_bytes(b.get(off..off.checked_add(8)?)?.try_into().ok()?))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    const CERT_A: &[u8] = b"\x30\x82fake-der-certificate-A";
    const CERT_B: &[u8] = b"\x30\x82fake-der-certificate-B";

    fn prefixed(body: &[u8]) -> Vec<u8> {
        let mut v = (body.len() as u32).to_le_bytes().to_vec();
        v.extend_from_slice(body);
        v
    }

    /// One signer: signed_data { digests, certificates { certs... }, minSdk,
    /// maxSdk }, then signatures + public key (contents irrelevant here).
    fn signer(certs: &[&[u8]]) -> Vec<u8> {
        let digests = prefixed(&prefixed(b"\x01\x01\x00\x00digest"));
        let cert_seq: Vec<u8> = certs.iter().flat_map(|c| prefixed(c)).collect();
        let mut signed_data = digests;
        signed_data.extend(prefixed(&cert_seq));
        signed_data.extend(28u32.to_le_bytes());
        signed_data.extend(i32::MAX.to_le_bytes());
        let mut s = prefixed(&signed_data);
        s.extend(prefixed(b"signatures"));
        s.extend(prefixed(b"public-key"));
        s
    }

    fn scheme_value(signers: &[Vec<u8>]) -> Vec<u8> {
        let seq: Vec<u8> = signers.iter().flat_map(|s| prefixed(s)).collect();
        prefixed(&seq)
    }

    fn pair(id: u32, value: &[u8]) -> Vec<u8> {
        let mut p = ((value.len() + 4) as u64).to_le_bytes().to_vec();
        p.extend(id.to_le_bytes());
        p.extend_from_slice(value);
        p
    }

    /// Minimal APK: one fake local entry, signing block, central directory
    /// (one fake record) and EOCD with `comment`.
    fn apk(pairs: &[Vec<u8>], comment: &[u8]) -> Vec<u8> {
        let mut out = b"PK\x03\x04local-file-entry".to_vec();
        let body: Vec<u8> = pairs.concat();
        let size_of_block = (body.len() + 24) as u64;
        out.extend(size_of_block.to_le_bytes());
        out.extend(body);
        out.extend(size_of_block.to_le_bytes());
        out.extend_from_slice(SIG_BLOCK_MAGIC);
        let cd_offset = out.len() as u32;
        let cd = b"PK\x01\x02central-directory-record";
        out.extend_from_slice(cd);
        out.extend(EOCD_MAGIC.to_le_bytes());
        out.extend([0u8; 8]); // disk numbers + entry counts
        out.extend((cd.len() as u32).to_le_bytes());
        out.extend(cd_offset.to_le_bytes());
        out.extend((comment.len() as u16).to_le_bytes());
        out.extend_from_slice(comment);
        out
    }

    fn read(bytes: Vec<u8>) -> Result<Vec<SchemeSigners>, ApkSignError> {
        read_signers(&mut Cursor::new(bytes))
    }

    #[test]
    fn v2_first_cert_of_signer() {
        let bytes = apk(&[pair(BLOCK_ID_V2, &scheme_value(&[signer(&[CERT_A, CERT_B])]))], b"");
        let found = read(bytes).unwrap();
        assert_eq!(
            found,
            vec![SchemeSigners { block_id: BLOCK_ID_V2, cert_sha256: vec![sha256(CERT_A)] }]
        );
        assert!(verify(&found, &[sha256(CERT_A)]).is_ok());
        assert!(verify(&found, &[sha256(CERT_B)]).is_err());
        assert!(verify(&found, &[]).is_err());
    }

    #[test]
    fn skips_other_blocks_and_handles_comment() {
        let padding = pair(0x4272_6577, &[0u8; 64]);
        let v2 = pair(BLOCK_ID_V2, &scheme_value(&[signer(&[CERT_A])]));
        let v3 = pair(BLOCK_ID_V3, &scheme_value(&[signer(&[CERT_A])]));
        // A comment containing a fake EOCD magic must not confuse the scan.
        let mut comment = EOCD_MAGIC.to_le_bytes().to_vec();
        comment.extend_from_slice(b"trailing zip comment");
        let found = read(apk(&[v2, padding, v3], &comment)).unwrap();
        assert_eq!(found.len(), 2);
        assert_eq!(found[1].block_id, BLOCK_ID_V3);
        assert!(verify(&found, &[sha256(CERT_A)]).is_ok());
    }

    #[test]
    fn every_scheme_block_must_match() {
        // Genuine v2 block copied next to an attacker's v3 block: PM
        // verifies only v3, so this must be rejected.
        let v2 = pair(BLOCK_ID_V2, &scheme_value(&[signer(&[CERT_A])]));
        let v3 = pair(BLOCK_ID_V3, &scheme_value(&[signer(&[CERT_B])]));
        let found = read(apk(&[v2, v3], b"")).unwrap();
        assert!(verify(&found, &[sha256(CERT_A)]).is_err());
        // Rotation: both certs explicitly accepted.
        assert!(verify(&found, &[sha256(CERT_A), sha256(CERT_B)]).is_ok());
    }

    #[test]
    fn every_signer_must_match() {
        let v3 = pair(BLOCK_ID_V3, &scheme_value(&[signer(&[CERT_A]), signer(&[CERT_B])]));
        let found = read(apk(&[v3], b"")).unwrap();
        assert_eq!(found[0].cert_sha256, vec![sha256(CERT_A), sha256(CERT_B)]);
        assert!(verify(&found, &[sha256(CERT_A)]).is_err());
    }

    #[test]
    fn unsigned_apk_has_no_schemes() {
        let found = read(apk(&[pair(0x4272_6577, &[0u8; 8])], b"")).unwrap();
        assert!(found.is_empty());
        assert!(verify(&found, &[sha256(CERT_A)]).is_err());
    }

    #[test]
    fn rejects_duplicate_scheme_block() {
        let v2 = pair(BLOCK_ID_V2, &scheme_value(&[signer(&[CERT_A])]));
        assert!(read(apk(&[v2.clone(), v2], b"")).is_err());
    }

    #[test]
    fn rejects_missing_signing_block() {
        // Plain zip: central directory directly after the entries.
        let mut z = b"PK\x03\x04local-file-entry-padding-padding-padding".to_vec();
        let cd_offset = z.len() as u32;
        z.extend_from_slice(b"PK\x01\x02cd");
        z.extend(EOCD_MAGIC.to_le_bytes());
        z.extend([0u8; 8]);
        z.extend(6u32.to_le_bytes());
        z.extend(cd_offset.to_le_bytes());
        z.extend(0u16.to_le_bytes());
        assert!(matches!(read(z), Err(ApkSignError::Malformed(_))));
    }

    #[test]
    fn rejects_zip64() {
        let mut bytes = apk(&[pair(BLOCK_ID_V2, &scheme_value(&[signer(&[CERT_A])]))], b"");
        // Overwrite the 4 bytes 20 before the EOCD (inside the fake central
        // directory record) with the ZIP64 locator magic.
        let eocd = bytes.len() - 22;
        bytes[eocd - 20..eocd - 16].copy_from_slice(&ZIP64_LOCATOR_MAGIC.to_le_bytes());
        assert!(read(bytes).is_err());
    }

    #[test]
    fn rejects_short_and_garbage_input() {
        assert!(read(Vec::new()).is_err());
        assert!(read(vec![0u8; 21]).is_err());
        assert!(read(vec![0xffu8; 4096]).is_err());
    }

    #[test]
    fn truncations_and_corruptions_never_panic() {
        let good = apk(
            &[
                pair(BLOCK_ID_V2, &scheme_value(&[signer(&[CERT_A])])),
                pair(BLOCK_ID_V3, &scheme_value(&[signer(&[CERT_A])])),
            ],
            b"c",
        );
        assert!(read(good.clone()).is_ok());
        for cut in 0..good.len() {
            let _ = read(good[..cut].to_vec());
        }
        for i in 0..good.len() {
            for v in [0x00u8, 0x7f, 0xff] {
                let mut b = good.clone();
                b[i] = v;
                let _ = read(b);
            }
        }
    }

    #[test]
    fn length_fields_cannot_overrun() {
        // Signer claims more bytes than the sequence holds.
        let mut v = 100u32.to_le_bytes().to_vec();
        v.extend(u32::MAX.to_le_bytes());
        assert!(parse_pairs(&pair(BLOCK_ID_V2, &v)).is_err());
        // Pair length larger than the remaining block.
        let mut p = u64::MAX.to_le_bytes().to_vec();
        p.extend(BLOCK_ID_V2.to_le_bytes());
        assert!(parse_pairs(&p).is_err());
        // Pair shorter than its id.
        assert!(parse_pairs(&3u64.to_le_bytes()).is_err());
        // Empty certificate.
        let empty: &[u8] = b"";
        let empty_cert = pair(BLOCK_ID_V2, &scheme_value(&[signer(&[empty])]));
        assert!(parse_pairs(&empty_cert).is_err());
    }

    #[test]
    fn hex_is_lowercase() {
        assert_eq!(hex(&[0x00, 0xab, 0x0f]), "00ab0f");
    }
}
