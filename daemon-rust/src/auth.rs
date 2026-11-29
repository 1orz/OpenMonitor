//! Daemon ↔ App handshake authentication (HMAC-SHA256, manual key rotation).
//!
//! A single 256-bit pre-shared key `K` is embedded in both the daemon binary
//! (via `build.rs` from `OPENMONITOR_HANDSHAKE_KEY`) and the app
//! (`BuildConfig.DAEMON_HANDSHAKE_KEY`). Each TCP connection performs a
//! 4-message challenge with two fresh nonces and direction-tagged HMACs:
//!
//!   server_proof = HMAC(K, b"S2C\0" || c_nonce || s_nonce)
//!   client_proof = HMAC(K, b"C2S\0" || c_nonce || s_nonce)
//!
//! The role tag prevents reflection attacks; constant-time compare prevents
//! timing leaks; the daemon emits `auth_ok` (carrying its identity) only after
//! `client_proof` checks out.
//!
//! `K` ships inside the APK, which every app on the device can read, so the
//! handshake alone does not keep other apps from driving the privileged
//! daemon. The primary control is the peer-UID check in
//! [`crate::peer_uid`], applied in `ipc::serve` before the handshake runs;
//! HMAC is defence in depth. `K` is generated per checkout (see
//! `rotateHandshakeKey` in the root build script) and never committed;
//! `MonitorLauncher` self-heals when the live daemon still holds a previous
//! `K` after an APK update.

use hmac::{Hmac, KeyInit, Mac};
use sha2::Sha256;
use subtle::ConstantTimeEq;

include!(concat!(env!("OUT_DIR"), "/handshake_key.rs"));

type HmacSha256 = Hmac<Sha256>;

/// Direction tag for the daemon → app proof. Prevents an attacker from
/// replaying a proof captured in one direction back across the other.
pub const ROLE_S2C: &[u8] = b"S2C\0";
/// Direction tag for the app → daemon proof.
pub const ROLE_C2S: &[u8] = b"C2S\0";

/// Runtime-visible policy used by the IPC layer.
#[derive(Clone, Copy, Debug)]
pub struct AuthConfig {
    /// 32-byte pre-shared HMAC key embedded by `build.rs`.
    pub handshake_key: [u8; 32],
}

impl AuthConfig {
    pub fn from_build() -> Self {
        Self {
            handshake_key: HANDSHAKE_KEY,
        }
    }

    /// Returns true when the build-time key is the all-zero sentinel — i.e.
    /// the env var was unset (plain `cargo check` on a dev laptop). Caller
    /// must refuse every connection in that state.
    pub fn is_sentinel(&self) -> bool {
        self.handshake_key.iter().all(|&b| b == 0)
    }
}

/// Compute `HMAC(K, role || c_nonce || s_nonce)` and return the 32-byte tag.
pub fn compute_proof(
    role: &[u8],
    c_nonce: &[u8; 32],
    s_nonce: &[u8; 32],
    key: &[u8; 32],
) -> [u8; 32] {
    let mut mac = HmacSha256::new_from_slice(key).expect("HMAC accepts any key length");
    mac.update(role);
    mac.update(c_nonce);
    mac.update(s_nonce);
    let result = mac.finalize().into_bytes();
    let mut out = [0u8; 32];
    out.copy_from_slice(&result);
    out
}

/// Constant-time check that `received` matches the proof we compute locally.
pub fn verify_proof(
    received: &[u8; 32],
    role: &[u8],
    c_nonce: &[u8; 32],
    s_nonce: &[u8; 32],
    key: &[u8; 32],
) -> bool {
    let expected = compute_proof(role, c_nonce, s_nonce, key);
    expected.ct_eq(received).into()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key1() -> [u8; 32] {
        let mut k = [0u8; 32];
        for (i, b) in k.iter_mut().enumerate() {
            *b = (i as u8).wrapping_mul(7).wrapping_add(3);
        }
        k
    }

    fn key2() -> [u8; 32] {
        let mut k = [0u8; 32];
        for (i, b) in k.iter_mut().enumerate() {
            *b = (i as u8).wrapping_mul(11).wrapping_add(5);
        }
        k
    }

    fn nonce(seed: u8) -> [u8; 32] {
        let mut n = [0u8; 32];
        for (i, b) in n.iter_mut().enumerate() {
            *b = seed.wrapping_add(i as u8);
        }
        n
    }

    #[test]
    fn proof_round_trip_match() {
        let k = key1();
        let cn = nonce(0x10);
        let sn = nonce(0x20);
        let p = compute_proof(ROLE_S2C, &cn, &sn, &k);
        assert!(verify_proof(&p, ROLE_S2C, &cn, &sn, &k));
    }

    #[test]
    fn proof_rejects_wrong_key() {
        let cn = nonce(0x10);
        let sn = nonce(0x20);
        let p = compute_proof(ROLE_S2C, &cn, &sn, &key1());
        assert!(!verify_proof(&p, ROLE_S2C, &cn, &sn, &key2()));
    }

    #[test]
    fn proof_rejects_role_swap() {
        let k = key1();
        let cn = nonce(0x10);
        let sn = nonce(0x20);
        let s2c = compute_proof(ROLE_S2C, &cn, &sn, &k);
        // An attacker who captures the daemon's S2C proof must not be able
        // to replay it as the client's C2S proof.
        assert!(!verify_proof(&s2c, ROLE_C2S, &cn, &sn, &k));
    }

    #[test]
    fn proof_rejects_nonce_swap() {
        let k = key1();
        let cn = nonce(0x10);
        let sn = nonce(0x20);
        let p = compute_proof(ROLE_S2C, &cn, &sn, &k);
        assert!(!verify_proof(&p, ROLE_S2C, &sn, &cn, &k));
    }

    #[test]
    fn sentinel_zero_key() {
        let cfg = AuthConfig {
            handshake_key: [0u8; 32],
        };
        assert!(cfg.is_sentinel());
    }

    #[test]
    fn non_sentinel_key() {
        let cfg = AuthConfig { handshake_key: key1() };
        assert!(!cfg.is_sentinel());
    }
}
