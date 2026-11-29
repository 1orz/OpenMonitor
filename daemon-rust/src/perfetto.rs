//! Perfetto system-trace recording via `/system/bin/perfetto`.
//!
//! One session at a time. The config (sched / freq / binder ftrace, app
//! atrace, process stats, SurfaceFlinger FrameTimeline) is piped on stdin;
//! the trace streams to `/data/misc/perfetto-traces` — the only directory
//! traced may write to on user builds. SIGTERM makes perfetto stop and
//! finalize the file. The App pulls the result back over IPC
//! (`perfetto_read`) and opens it in ui.perfetto.dev.

use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

pub const TRACE_DIR: &str = "/data/misc/perfetto-traces";
pub const FILE_PREFIX: &str = "openmonitor-";
pub const FILE_EXT: &str = "perfetto-trace";

const CONFIG: &str = r#"
buffers { size_kb: 65536 fill_policy: RING_BUFFER }
data_sources { config {
  name: "linux.ftrace"
  ftrace_config {
    ftrace_events: "sched/sched_switch"
    ftrace_events: "sched/sched_waking"
    ftrace_events: "sched/sched_wakeup_new"
    ftrace_events: "sched/sched_process_exit"
    ftrace_events: "sched/sched_process_free"
    ftrace_events: "task/task_newtask"
    ftrace_events: "task/task_rename"
    ftrace_events: "power/cpu_frequency"
    ftrace_events: "power/cpu_idle"
    ftrace_events: "binder/binder_transaction"
    ftrace_events: "binder/binder_transaction_received"
    atrace_categories: "gfx"
    atrace_categories: "view"
    atrace_categories: "input"
    atrace_categories: "wm"
    atrace_categories: "am"
    atrace_categories: "dalvik"
    atrace_categories: "binder_driver"
    atrace_apps: "*"
    drain_period_ms: 250
  }
} }
data_sources { config {
  name: "linux.process_stats"
  process_stats_config { scan_all_processes_on_start: true proc_stats_poll_ms: 1000 }
} }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
write_into_file: true
file_write_period_ms: 2500
# The App streams the file back over IPC; keep it bounded.
max_file_size_bytes: 536870912
# Safety cap if the App never sends stop (crash / disconnect).
duration_ms: 1800000
"#;

/// `compression_type` is unknown to the perfetto cmdline before Android 12
/// and a text-config parse error aborts the whole session.
const COMPRESSION: &str = "compression_type: COMPRESSION_TYPE_DEFLATE\n";

struct Session {
    child: Child,
    path: PathBuf,
    started: Instant,
    stderr: Arc<Mutex<String>>,
}

static SESSION: Mutex<Option<Session>> = Mutex::new(None);

pub fn start() -> Result<Value, String> {
    let mut slot = SESSION.lock().map_err(|e| e.to_string())?;
    if let Some(s) = slot.as_mut() {
        if matches!(s.child.try_wait(), Ok(None)) {
            return Err("a trace is already recording".into());
        }
    }
    remove_old_traces();

    let ms = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis());
    let path = PathBuf::from(format!("{TRACE_DIR}/{FILE_PREFIX}{ms}.{FILE_EXT}"));
    let mut child = Command::new("/system/bin/perfetto")
        .args(["--txt", "-c", "-", "-o"])
        .arg(&path)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("spawn perfetto: {e}"))?;

    let mut config = CONFIG.to_string();
    if crate::subproc::getprop("ro.build.version.sdk").parse::<u32>().unwrap_or(0) >= 31 {
        config.push_str(COMPRESSION);
    }
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(config.as_bytes()); // dropped → EOF ends the config
    }
    let stderr = drain_stderr(&mut child);

    // perfetto parses the config and connects to traced before tracing
    // starts; an early exit is a setup failure (traced off, bad config).
    std::thread::sleep(Duration::from_millis(500));
    if let Ok(Some(status)) = child.try_wait() {
        return Err(format!("perfetto exited ({status}): {}", tail(&stderr)));
    }
    log::info!("perfetto: recording to {}", path.display());
    let reply = json!({ "path": path.to_string_lossy() });
    *slot = Some(Session { child, path, started: Instant::now(), stderr });
    Ok(reply)
}

pub fn stop() -> Result<Value, String> {
    let Session { mut child, path, started, stderr } =
        SESSION.lock().map_err(|e| e.to_string())?.take().ok_or("no trace recording")?;

    unsafe { libc::kill(child.id() as libc::pid_t, libc::SIGTERM) };
    let deadline = Instant::now() + Duration::from_secs(15);
    while matches!(child.try_wait(), Ok(None)) {
        if Instant::now() >= deadline {
            log::warn!("perfetto: no exit 15 s after SIGTERM, killing");
            let _ = child.kill();
            let _ = child.wait();
            break;
        }
        std::thread::sleep(Duration::from_millis(100));
    }

    let bytes = std::fs::metadata(&path).map_or(0, |m| m.len());
    if bytes == 0 {
        return Err(format!("trace file empty: {}", tail(&stderr)));
    }
    log::info!("perfetto: stopped, {} bytes in {:.0}s", bytes, started.elapsed().as_secs_f64());
    Ok(json!({ "path": path.to_string_lossy(), "bytes": bytes }))
}

/// `{ "recording": bool, "elapsed_ms": N }` so a reopened screen can resume.
pub fn status() -> Value {
    if let Ok(mut slot) = SESSION.lock() {
        if let Some(s) = slot.as_mut() {
            if matches!(s.child.try_wait(), Ok(None)) {
                return json!({ "recording": true, "elapsed_ms": s.started.elapsed().as_millis() as u64 });
            }
        }
    }
    json!({ "recording": false })
}

fn drain_stderr(child: &mut Child) -> Arc<Mutex<String>> {
    let buf = Arc::new(Mutex::new(String::new()));
    if let Some(mut pipe) = child.stderr.take() {
        let sink = buf.clone();
        let _ = std::thread::Builder::new().name("om-perfetto-err".into()).spawn(move || {
            let mut chunk = [0u8; 4096];
            while let Ok(n) = pipe.read(&mut chunk) {
                if n == 0 {
                    break;
                }
                if let Ok(mut s) = sink.lock() {
                    s.push_str(&String::from_utf8_lossy(&chunk[..n]));
                    if s.len() > 16 * 1024 {
                        let cut = s.len() - 8 * 1024;
                        let cut = (cut..s.len()).find(|&i| s.is_char_boundary(i)).unwrap_or(cut);
                        s.drain(..cut);
                    }
                }
            }
        });
    }
    buf
}

fn tail(stderr: &Mutex<String>) -> String {
    let s = stderr.lock().map(|s| s.trim().to_string()).unwrap_or_default();
    let start = s.len().saturating_sub(600);
    let start = (start..s.len()).find(|&i| s.is_char_boundary(i)).unwrap_or(s.len());
    s[start..].to_string()
}

/// Keep only the trace being recorded: older ones were already exported
/// (or abandoned) and can be hundreds of MB.
fn remove_old_traces() {
    let Ok(dir) = std::fs::read_dir(TRACE_DIR) else { return };
    for e in dir.flatten() {
        let p = e.path();
        if is_our_trace(&p) {
            let _ = std::fs::remove_file(&p);
        }
    }
}

pub fn is_our_trace(p: &Path) -> bool {
    p.parent() == Some(Path::new(TRACE_DIR))
        && p.extension().and_then(|s| s.to_str()) == Some(FILE_EXT)
        && p.file_name().and_then(|s| s.to_str()).is_some_and(|n| n.starts_with(FILE_PREFIX))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trace_path_filter() {
        assert!(is_our_trace(Path::new("/data/misc/perfetto-traces/openmonitor-1.perfetto-trace")));
        assert!(!is_our_trace(Path::new("/data/misc/perfetto-traces/other.perfetto-trace")));
        assert!(!is_our_trace(Path::new("/data/local/tmp/openmonitor-1.perfetto-trace")));
        assert!(!is_our_trace(Path::new("/data/misc/perfetto-traces/openmonitor-1.pcap")));
    }

    #[test]
    fn stop_without_session() {
        assert!(stop().is_err());
        assert_eq!(status()["recording"], false);
    }
}
