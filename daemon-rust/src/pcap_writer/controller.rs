//! Long-running PCAP capture controller — one active writer per daemon.
//!
//! Start spawns a thread that subscribes to [`crate::diag_log_stream::global`]
//! and pipes every record into a [`PcapFileWriter`]. Stop signals the thread
//! to drain its pending channel, flush the file, and return the on-disk
//! `(bytes, records)` totals to the caller.
//!
//! Only one capture is active at a time. Start while a previous capture is
//! still running rejects with `AlreadyRunning` so the App doesn't end up
//! with two writers racing on the same file descriptor.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use super::PcapFileWriter;
use crate::diag_log::DiagLogRecord;
use crate::diag_log_stream;

/// Errors surfaced to the IPC layer.
#[derive(Debug)]
pub enum CaptureError {
    AlreadyRunning(PathBuf),
    NotRunning,
    Io(std::io::Error),
}

impl std::fmt::Display for CaptureError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            CaptureError::AlreadyRunning(p) => {
                write!(f, "pcap capture already running ({})", p.display())
            }
            CaptureError::NotRunning => write!(f, "no pcap capture is running"),
            CaptureError::Io(e) => write!(f, "pcap io: {e}"),
        }
    }
}

impl std::error::Error for CaptureError {}

impl From<std::io::Error> for CaptureError {
    fn from(e: std::io::Error) -> Self {
        CaptureError::Io(e)
    }
}

/// Final stats handed back to the App on Stop.
#[derive(Debug, Clone)]
pub struct CaptureSummary {
    pub path: PathBuf,
    pub bytes: u64,
    pub records: u64,
}

struct Active {
    path: PathBuf,
    stop_flag: Arc<AtomicBool>,
    join: JoinHandle<std::io::Result<(PathBuf, u64, u64)>>,
}

static ACTIVE: OnceLock<Mutex<Option<Active>>> = OnceLock::new();

fn slot() -> &'static Mutex<Option<Active>> {
    ACTIVE.get_or_init(|| Mutex::new(None))
}

/// Build the default capture path under `<data_dir>/captures/`.
pub fn default_path(data_dir: &Path) -> PathBuf {
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    data_dir.join("captures").join(format!("openmonitor-{ts}.pcap"))
}

/// Begin capturing into `path`. Returns the resolved on-disk path.
pub fn start(path: PathBuf) -> Result<PathBuf, CaptureError> {
    let mut guard = slot().lock().unwrap_or_else(|p| p.into_inner());
    if let Some(active) = guard.as_ref() {
        return Err(CaptureError::AlreadyRunning(active.path.clone()));
    }

    let writer = PcapFileWriter::create(path.clone())?;
    let resolved = writer.path().clone();
    let stop_flag = Arc::new(AtomicBool::new(false));
    // Live-only: the replay buffer holds records from before Start (possibly
    // from a previous capture), which would leak stale frames into the file.
    let rx = diag_log_stream::global().subscribe_live();

    let stop_clone = stop_flag.clone();
    let join = thread::Builder::new()
        .name("om-pcap".into())
        .spawn(move || run(writer, rx, stop_clone))
        .map_err(|e| CaptureError::Io(std::io::Error::other(e)))?;

    log::info!("pcap_writer: capture started -> {}", resolved.display());
    *guard = Some(Active { path: resolved.clone(), stop_flag, join });
    Ok(resolved)
}

/// Stop the active capture. Blocks until the writer thread has flushed.
pub fn stop() -> Result<CaptureSummary, CaptureError> {
    let active = {
        let mut guard = slot().lock().unwrap_or_else(|p| p.into_inner());
        guard.take().ok_or(CaptureError::NotRunning)?
    };
    active.stop_flag.store(true, Ordering::Release);
    let result = active
        .join
        .join()
        .map_err(|_| CaptureError::Io(std::io::Error::other("pcap writer thread panicked")))??;
    let summary = CaptureSummary {
        path: result.0,
        bytes: result.1,
        records: result.2,
    };
    log::info!(
        "pcap_writer: capture stopped -> {} ({} records, {} bytes)",
        summary.path.display(),
        summary.records,
        summary.bytes
    );
    Ok(summary)
}

/// Whether a capture is currently active; cheap (mutex try-lock).
pub fn active_path() -> Option<PathBuf> {
    slot()
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|a| a.path.clone()))
}

fn run(
    mut writer: PcapFileWriter,
    rx: mpsc::Receiver<DiagLogRecord>,
    stop_flag: Arc<AtomicBool>,
) -> std::io::Result<(PathBuf, u64, u64)> {
    while !stop_flag.load(Ordering::Acquire) {
        match rx.recv_timeout(Duration::from_millis(200)) {
            Ok(rec) => {
                if let Err(e) = writer.write_record(&rec) {
                    log::warn!("pcap_writer: write failed: {e} — stopping capture");
                    break;
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
    // Drain anything that arrived after the stop flag flipped but before
    // we noticed — small race window, but harmless to consume.
    while let Ok(rec) = rx.try_recv() {
        if writer.write_record(&rec).is_err() {
            break;
        }
    }
    writer.close()
}

#[cfg(test)]
mod tests {
    //! These tests share process-global state (`ACTIVE`, the diag log bus),
    //! so we use a per-test mutex to serialize them.
    use super::*;
    use crate::diag_log::{Decoded, DiagLogRecord, DiagSource};
    use std::fs;
    use std::sync::Mutex;
    use std::time::Duration;
    use tempfile::TempDir;

    fn lock_test() -> std::sync::MutexGuard<'static, ()> {
        static M: OnceLock<Mutex<()>> = OnceLock::new();
        M.get_or_init(|| Mutex::new(()))
            .lock()
            .unwrap_or_else(|p| p.into_inner())
    }

    fn reset_active() {
        if let Ok(mut g) = slot().lock() {
            if let Some(a) = g.take() {
                a.stop_flag.store(true, Ordering::Release);
                let _ = a.join.join();
            }
        }
    }

    fn fake_record() -> DiagLogRecord {
        DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB0C0,
            log_code_name: "LTE_RRC_OTA".into(),
            qclock_raw: 0,
            received_at_ms: 1_700_000_000_000,
            payload: vec![],
            decoded: Some(Decoded::LteRrcOta {
                channel: "DL_DCCH".into(),
                earfcn: 100,
                pci: 1,
                sfn: 0,
                rrc_rel_maj: 15,
                rrc_rel_min: 2,
                pdu_hex: "01 02 03".into(),
                ies: vec![],
                encrypted: false,
            }),
        }
    }

    #[test]
    fn start_stop_roundtrip_captures_published_records() {
        let _g = lock_test();
        reset_active();

        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("captures").join("test.pcap");
        let started = start(path.clone()).expect("start");
        assert_eq!(started, path);
        assert_eq!(active_path().as_deref(), Some(path.as_path()));

        // Give the writer thread a moment to register its subscription
        // before we publish.
        thread::sleep(Duration::from_millis(50));
        diag_log_stream::global().publish(fake_record());
        diag_log_stream::global().publish(fake_record());
        // Allow drain.
        thread::sleep(Duration::from_millis(150));

        let summary = stop().expect("stop");
        assert_eq!(summary.path, path);
        assert!(summary.records >= 2, "expected >=2 records, got {}", summary.records);
        assert!(fs::metadata(&path).unwrap().len() > super::super::PCAP_GLOBAL_HEADER_LEN as u64);
        assert!(active_path().is_none());
    }

    #[test]
    fn start_twice_returns_already_running() {
        let _g = lock_test();
        reset_active();

        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("first.pcap");
        let _ = start(path.clone()).unwrap();
        let second = start(tmp.path().join("second.pcap"));
        match second {
            Err(CaptureError::AlreadyRunning(p)) => assert_eq!(p, path),
            other => panic!("expected AlreadyRunning, got {other:?}"),
        }
        let _ = stop().unwrap();
    }

    #[test]
    fn stop_without_start_is_an_error() {
        let _g = lock_test();
        reset_active();
        match stop() {
            Err(CaptureError::NotRunning) => (),
            other => panic!("expected NotRunning, got {other:?}"),
        }
    }

    #[test]
    fn default_path_lives_under_captures_subdir() {
        let p = default_path(Path::new("/tmp/foo"));
        assert!(p.starts_with("/tmp/foo/captures"));
        assert_eq!(p.extension().and_then(|s| s.to_str()), Some("pcap"));
        let name = p.file_name().unwrap().to_string_lossy().to_string();
        assert!(name.starts_with("openmonitor-"));
    }
}
