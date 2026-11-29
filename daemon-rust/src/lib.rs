//! openmonitor-daemon library surface.
//!
//! The crate is still exposed as a library so host-side unit tests can drive
//! the frame codec and APK signature parser without touching Android.
//!
//! Runtime entry is `core::run_daemon`.

pub mod activity;
pub mod apk_sign;
pub mod auth;
pub mod battery;
pub mod binder;
pub mod collectors;
pub mod core;
pub mod decoded_ie;
pub mod diag;
pub mod diag_dci;
pub mod diag_hdlc;
pub mod diag_ims;
pub mod diag_log;
pub mod diag_log_stream;
pub mod diag_nas;
pub mod events;
pub mod diag_rrc;
pub mod diag_sms;
pub mod fg;
pub mod focus;
pub mod fps;
pub mod ipc;
pub mod launcher;
pub mod logging;
pub mod logtap;
pub mod pcap_writer;
pub mod peer_uid;
pub mod perfetto;
pub mod procops;
pub mod refresh;
pub mod snapshot;
pub mod subproc;
pub mod watchdog;
