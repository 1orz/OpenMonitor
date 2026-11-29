//! Cellular DIAG path (v3, work-in-progress scaffold).
//!
//! This subtree lays the groundwork for talking to the Qualcomm modem via
//! QMI over `AF_QIPCRTR` (with a `/dev/socket/qmux_radio/ril_ipc`
//! fallback).
//!
//! Phase 1 — what is in this commit — is **types and a vendor-lib FFI
//! skeleton only**. There is no runtime wiring: no thread, no socket
//! listener, and `core::run_daemon` does not invoke any of these modules.
//! Host (`cargo test --lib` on macOS / x86_64 Linux) exercises the QMUX
//! codec via unit tests; Android cross-builds get an additional
//! `qmi_client` module behind `cfg(target_os = "android")` that holds the
//! `libqmi_client_qmux.so` symbol contract.
//!
//! Subsequent phases:
//!
//!   2. dlopen `/vendor/lib64/libqmi_client_qmux.so` and resolve
//!      `qmi_linux_get_internal_use_port` / `qmi_linux_get_conn_id_by_name`.
//!   3. AF_UNIX listener (abstract namespace `\0openmonitor.diag`) so the
//!      App can subscribe to GSMTAPv3 frames.
//!   4. Plug ASN.1 RRC/NAS decoders (3GPP 36.331 / 38.331 / 24.301 / 24.501)
//!      via `rasn`.

pub mod dms;
pub mod json;
pub mod nas;
pub mod qmi_client;
pub mod qmux;
pub mod session;
pub mod tlv;
