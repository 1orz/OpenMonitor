//! Daemon ↔ App authentication: app identity by APK signing certificate.
//!
//! There is no shared secret. Anything compiled into the APK is readable by
//! every app on the device, so a pre-shared key could not tell the
//! OpenMonitor app apart from an impostor. Instead (same model as KernelSU's
//! manager "crowning"):
//!
//! 1. The SHA-256 of the certificate that signs the OpenMonitor APK is
//!    baked into the daemon at build time ([`EXPECTED_SIGNERS`], generated
//!    by `build.rs` from `OPENMONITOR_SIGNER_SHA256`). It is public data.
//! 2. At runtime [`crate::peer_uid::PeerPolicy`] asks PackageManager for the
//!    app id and installed APK path of `com.cloudorz.openmonitor`, reads the
//!    APK Signing Block ([`crate::apk_sign`]) and only trusts that app id
//!    when every signer certificate matches. The package name alone is never
//!    trusted.
//! 3. Each accepted TCP connection is attributed to a uid by the kernel
//!    (`/proc/net/tcp*`, see [`crate::peer_uid`]); only the crowned app id,
//!    uid 0 and the daemon's own uid get past `accept()`. Everyone else gets
//!    an `auth_fail` frame with code [`FAIL_REJECTED`] and is disconnected.
//!
//! After that the client and daemon exchange `hello` / `auth_ok` purely to
//! agree on [`crate::ipc::PROTOCOL_VERSION`]; a mismatch is answered with
//! `auth_fail` code [`FAIL_PROTOCOL`] so the app can kill and respawn a stale
//! daemon.
//!
//! App updates keep the uid and (as PackageManager enforces) the signing
//! certificate, so they keep working; the policy re-verifies whenever the
//! crowned APK path disappears or an unknown uid connects.
//!
//! A daemon built without `OPENMONITOR_SIGNER_SHA256` (plain `cargo build`)
//! trusts no app uid at all and says so loudly at startup.

include!(concat!(env!("OUT_DIR"), "/signer_digest.rs"));

/// `auth_fail` code: the peer is not an authorised uid / not the genuinely
/// signed OpenMonitor app. Respawning the daemon does not help.
pub const FAIL_REJECTED: &str = "rejected";
/// `auth_fail` code: `hello` missing, malformed or for another protocol
/// version — a stale daemon or app; kill-and-respawn fixes it.
pub const FAIL_PROTOCOL: &str = "protocol";

/// Runtime-visible policy used by the IPC layer.
#[derive(Clone, Copy, Debug)]
pub struct AuthConfig {
    /// Accepted SHA-256 digests of the app's signing certificate. Empty when
    /// the build did not provide one.
    pub expected_signers: &'static [[u8; 32]],
}

impl AuthConfig {
    pub fn from_build() -> Self {
        Self { expected_signers: EXPECTED_SIGNERS }
    }

    /// True when no expected signer was compiled in. The app uid can then
    /// never be trusted; the caller must log that loudly.
    pub fn is_unconfigured(&self) -> bool {
        self.expected_signers.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unconfigured_when_empty() {
        assert!(AuthConfig { expected_signers: &[] }.is_unconfigured());
        assert!(!AuthConfig { expected_signers: &[[1u8; 32]] }.is_unconfigured());
    }
}
