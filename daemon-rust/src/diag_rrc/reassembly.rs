//! RRC OTA multi-segment reassembly.
//!
//! Qualcomm's v30+ LTE and v17+ NR subpacket layouts carry a `segment_id`
//! byte; large RRC messages get chopped across multiple log packets and
//! the modem expects the consumer to glue them back together by matching
//! `(pci, sfn, channel)` (sometimes plus a per-frame sequence id).
//!
//! Buffer rules (bounded memory, drop-on-disorder):
//!   - Key = `(rat, pci, sfn, channel)`. Segment 0 starts a group.
//!   - Segments must arrive in ascending order with `segment_id == next`.
//!     Out-of-order = drop group, return `Incomplete`.
//!   - Group is finalised when an arriving segment carries `is_last = true`
//!     OR when `segment_id + 1 == total_segments` (if total advertised).
//!   - TTL: 5s from last touch. Sweep on every `push`.
//!   - Cap: at most 10 pending groups; LRU-eviction beyond that.
//!
//! Total fixed budget ~ 10 * 16 KB (PDU cap) + overhead < 64 KB.

use std::collections::HashMap;
use std::time::{Duration, Instant};

const MAX_PENDING_GROUPS: usize = 10;
const TTL: Duration = Duration::from_secs(5);
const PER_GROUP_PDU_CAP: usize = 16 * 1024;

/// Radio access tech tag for the reassembly key — keeps LTE and NR pools
/// from colliding on identical `(pci, sfn, channel)` tuples.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Rat {
    Lte = 0,
    Nr = 1,
}

/// Reassembly key. `channel` is the per-RAT raw `pdu_num` byte; we don't
/// need to know what it means here, just that it tags the bearer.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Key {
    pub rat: Rat,
    pub pci: u16,
    pub sfn: u32,
    pub channel: u8,
}

/// Outcome of pushing a segment into the buffer.
#[derive(Debug)]
pub enum Outcome {
    /// Segment buffered; group not yet complete.
    Pending,
    /// Group completed — caller should treat `pdu` as the reassembled PDU.
    Complete { pdu: Vec<u8> },
    /// Group dropped (out-of-order, oversize, gap). Caller should emit
    /// `Decoded::Raw` with a diagnostic describing what was lost.
    Incomplete {
        pci: u16,
        sfn: u32,
        channel: u8,
        segments_seen: u8,
        reason: &'static str,
    },
}

#[derive(Debug)]
struct Group {
    buf: Vec<u8>,
    next_expected: u8,
    total_hint: Option<u8>,
    last_touch: Instant,
    segments_seen: u8,
}

/// Bounded segment buffer. Cheap to construct; safe to wrap in a `Mutex`
/// for shared handler ownership.
pub struct Reassembler {
    pending: HashMap<Key, Group>,
}

impl Reassembler {
    pub fn new() -> Self {
        Self { pending: HashMap::new() }
    }

    /// Push one segment. `total_segments` of `Some(n)` means the header
    /// carries an explicit segment count; `None` defers the decision to
    /// `is_last`. `is_last` overrides `total_segments` when set.
    pub fn push(
        &mut self,
        key: Key,
        segment_id: u8,
        total_segments: Option<u8>,
        is_last: bool,
        chunk: &[u8],
        now: Instant,
    ) -> Outcome {
        self.sweep(now);

        // Segment 0 always starts a fresh group, even if a stale one lingers.
        if segment_id == 0 {
            // single-frame fast path: seg 0 + (total==1 OR is_last)
            let single = is_last || matches!(total_segments, Some(1));
            if single {
                return Outcome::Complete { pdu: chunk.to_vec() };
            }
            self.evict_if_full(now);
            let mut buf = Vec::with_capacity(chunk.len().min(PER_GROUP_PDU_CAP));
            if chunk.len() > PER_GROUP_PDU_CAP {
                return Outcome::Incomplete {
                    pci: key.pci, sfn: key.sfn, channel: key.channel,
                    segments_seen: 1, reason: "first-segment-oversize",
                };
            }
            buf.extend_from_slice(chunk);
            self.pending.insert(key, Group {
                buf,
                next_expected: 1,
                total_hint: total_segments,
                last_touch: now,
                segments_seen: 1,
            });
            return Outcome::Pending;
        }

        // Mid-stream segment.
        let group = match self.pending.remove(&key) {
            Some(g) => g,
            None => {
                // Orphan tail (seg N>0 with no group). Surface as incomplete.
                return Outcome::Incomplete {
                    pci: key.pci, sfn: key.sfn, channel: key.channel,
                    segments_seen: 0, reason: "orphan-tail-no-head",
                };
            }
        };

        if segment_id != group.next_expected {
            // out-of-order or duplicate — drop group.
            return Outcome::Incomplete {
                pci: key.pci, sfn: key.sfn, channel: key.channel,
                segments_seen: group.segments_seen, reason: "out-of-order",
            };
        }

        let mut group = group;
        if group.buf.len() + chunk.len() > PER_GROUP_PDU_CAP {
            return Outcome::Incomplete {
                pci: key.pci, sfn: key.sfn, channel: key.channel,
                segments_seen: group.segments_seen, reason: "reassembled-oversize",
            };
        }
        group.buf.extend_from_slice(chunk);
        group.next_expected = segment_id.saturating_add(1);
        group.segments_seen = group.segments_seen.saturating_add(1);
        group.last_touch = now;
        // hint update: explicit total_segments wins, else keep prior.
        if total_segments.is_some() {
            group.total_hint = total_segments;
        }

        let done = is_last
            || matches!(group.total_hint, Some(n) if group.segments_seen >= n);
        if done {
            return Outcome::Complete { pdu: group.buf };
        }
        self.pending.insert(key, group);
        Outcome::Pending
    }

    fn sweep(&mut self, now: Instant) {
        self.pending.retain(|_, g| now.duration_since(g.last_touch) < TTL);
    }

    fn evict_if_full(&mut self, _now: Instant) {
        if self.pending.len() < MAX_PENDING_GROUPS {
            return;
        }
        // Find oldest by last_touch and drop it.
        if let Some(oldest_key) = self
            .pending
            .iter()
            .min_by_key(|(_, g)| g.last_touch)
            .map(|(k, _)| *k)
        {
            self.pending.remove(&oldest_key);
        }
    }

    #[cfg(test)]
    pub fn pending_len(&self) -> usize {
        self.pending.len()
    }
}

impl Default for Reassembler {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn k(pci: u16, sfn: u32, ch: u8) -> Key {
        Key { rat: Rat::Lte, pci, sfn, channel: ch }
    }

    #[test]
    fn single_segment_with_is_last_completes_immediately() {
        let mut r = Reassembler::new();
        let now = Instant::now();
        let out = r.push(k(1, 100, 4), 0, Some(1), true, &[0xAA, 0xBB], now);
        match out {
            Outcome::Complete { pdu } => assert_eq!(pdu, vec![0xAA, 0xBB]),
            o => panic!("expected Complete, got {o:?}"),
        }
        assert_eq!(r.pending_len(), 0);
    }

    #[test]
    fn two_segments_in_order_reassemble() {
        let mut r = Reassembler::new();
        let now = Instant::now();
        let p1 = r.push(k(1, 100, 4), 0, Some(2), false, &[0xAA], now);
        assert!(matches!(p1, Outcome::Pending));
        let p2 = r.push(k(1, 100, 4), 1, Some(2), false, &[0xBB], now);
        match p2 {
            Outcome::Complete { pdu } => assert_eq!(pdu, vec![0xAA, 0xBB]),
            o => panic!("expected Complete, got {o:?}"),
        }
    }

    #[test]
    fn out_of_order_drops_group() {
        let mut r = Reassembler::new();
        let now = Instant::now();
        // seg 1 arrives before seg 0 — should surface as incomplete (orphan tail).
        let p = r.push(k(1, 100, 4), 1, None, false, &[0xBB], now);
        assert!(matches!(p, Outcome::Incomplete { reason: "orphan-tail-no-head", .. }));
    }

    #[test]
    fn duplicate_segment_drops_group() {
        let mut r = Reassembler::new();
        let now = Instant::now();
        r.push(k(1, 100, 4), 0, Some(3), false, &[0xAA], now);
        let p = r.push(k(1, 100, 4), 0, Some(3), false, &[0xAA], now);
        // seg 0 again starts a new group; this fast-path drops the prior one.
        assert!(matches!(p, Outcome::Pending));
        assert_eq!(r.pending_len(), 1);
    }

    #[test]
    fn ttl_expires_orphan() {
        let mut r = Reassembler::new();
        let t0 = Instant::now();
        r.push(k(1, 100, 4), 0, Some(2), false, &[0xAA], t0);
        assert_eq!(r.pending_len(), 1);
        let t1 = t0 + Duration::from_secs(6);
        // Trigger sweep via any push; orphan should be gone before this lands.
        let p = r.push(k(9, 999, 4), 0, Some(1), true, &[0x00], t1);
        assert!(matches!(p, Outcome::Complete { .. }));
        assert_eq!(r.pending_len(), 0);
    }

    #[test]
    fn cap_at_10_pending_evicts_oldest() {
        let mut r = Reassembler::new();
        let t0 = Instant::now();
        for i in 0..10u16 {
            let now = t0 + Duration::from_millis(i as u64);
            r.push(k(i, 1, 4), 0, Some(3), false, &[0x00], now);
        }
        assert_eq!(r.pending_len(), 10);
        // 11th distinct key — oldest (pci=0) gets evicted.
        let now = t0 + Duration::from_millis(20);
        r.push(k(99, 1, 4), 0, Some(3), false, &[0x00], now);
        assert_eq!(r.pending_len(), 10);
        // Probe: pci=0 is gone, so its seg 1 becomes an orphan tail.
        let p = r.push(k(0, 1, 4), 1, Some(3), false, &[0x00], now);
        assert!(matches!(p, Outcome::Incomplete { reason: "orphan-tail-no-head", .. }));
    }

    #[test]
    fn is_last_flag_completes_without_total() {
        let mut r = Reassembler::new();
        let now = Instant::now();
        r.push(k(2, 50, 4), 0, None, false, &[0x01], now);
        let p = r.push(k(2, 50, 4), 1, None, true, &[0x02, 0x03], now);
        match p {
            Outcome::Complete { pdu } => assert_eq!(pdu, vec![0x01, 0x02, 0x03]),
            o => panic!("expected Complete, got {o:?}"),
        }
    }

    #[test]
    fn nr_and_lte_keys_dont_collide() {
        let mut r = Reassembler::new();
        let now = Instant::now();
        let lte = Key { rat: Rat::Lte, pci: 1, sfn: 100, channel: 4 };
        let nr = Key { rat: Rat::Nr, pci: 1, sfn: 100, channel: 4 };
        r.push(lte, 0, Some(2), false, &[0xAA], now);
        let p = r.push(nr, 1, Some(2), false, &[0xCC], now);
        // NR side has no head — surfaces as incomplete; LTE side still pending.
        assert!(matches!(p, Outcome::Incomplete { .. }));
        assert_eq!(r.pending_len(), 1);
    }
}
