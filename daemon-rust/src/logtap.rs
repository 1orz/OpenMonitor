//! Logcat tap — daemon-side `logd` reader that persists filtered log lines
//! to rotating files.
//!
//! Inspired by JingMatrix/Vector's `LogcatMonitor`. Runs in its own thread
//! (`om-logtap`), subscribes to Android's `logd` through the
//! `android_logger_list_*` native API (the same one `adb logcat` uses), and
//! writes matching entries to `{data_dir}/logs/<ts>.log`.
//!
//! Centralising persistence here means:
//!
//! * App and daemon both just call `android.util.Log` / `__android_log_print`
//!   — no bespoke file writers on either side.
//! * One format, one directory, one reader in the UI. Cross-process log lines
//!   are interleaved by `logd`'s own timestamps; `LogViewModel` doesn't have
//!   to merge two sources.
//!
//! Filter:
//!   * record pid == our pid → keep (everything the daemon itself emits)
//!   * everything else → drop. The app captures its own log output
//!     in-process via `AppLogSink` and persists it under
//!     `<filesDir>/applogs/`, so daemon-side tag-prefix scraping would
//!     just duplicate that — and under shell mode it would also drag
//!     app lines into `/data/local/tmp/`, which is exactly what we want
//!     to avoid. `LogViewModel` merges the two archives at read time.
//!
//! `LOG_ID_CRASH` is intentionally not subscribed: it carries every
//! process's debuggerd tombstone (third-party crashes, system services).
//! Our own crashes still land in the archive via the app's
//! uncaught-exception handler, which logs through `AppLogSink`.
//!
//! Rotation: one open segment, 4 MB cap, filenames are millisecond
//! start-timestamps. An LRU cap keeps at most [`LRU_CAPACITY`] files on disk.

// On non-Android targets the tap's FFI + run loop are elided (the platform
// doesn't export `liblog`), leaving the shared writer + filter logic as
// test-only code. Suppress the cascade of dead-code warnings in that case.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use std::fs::{File, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

// ── Config ──────────────────────────────────────────────────────────

const MAX_FILE_BYTES: u64 = 4 * 1024 * 1024;
const LRU_CAPACITY: usize = 10;

// Priority → single-character label matching `adb logcat -v brief`.
// Index is the `android_LogPriority` enum value.
const LEVEL_CHAR: [u8; 9] = *b"??VDIWEFS";

/// Minimum priority on our normalised 0–4 scale (V/D/I/W/E). Updated
/// at runtime by the `set_log_level` IPC. Default WARN so a fresh
/// daemon (with no app yet) doesn't flood disk with framework chatter.
pub static MIN_PRIORITY: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(3);

/// Spawn the logcat-tap thread. Returns immediately. The thread exits when
/// `exit` flips true. No-op on non-Android hosts (unit tests, linter runs);
/// `liblog` isn't available there.
pub fn start(data_dir: PathBuf, exit: Arc<AtomicBool>) {
    #[cfg(target_os = "android")]
    {
        std::thread::Builder::new()
            .name("om-logtap".into())
            .spawn(move || platform::run_loop(data_dir, exit))
            .expect("spawn logtap thread");
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (data_dir, exit);
    }
}

// ── Shared: filter + writer ─────────────────────────────────────────
//
// Both of these are exercised by unit tests on host, so they live outside
// the android-only FFI module.

/// Daemon-side filter: keep only entries whose pid matches our own.
///
/// The app captures its own log lines through [`AppLogSink`] in-process
/// and persists them under `<filesDir>/applogs/`, so the daemon no longer
/// has any reason to also pull app-side tags out of `logd`. Restricting
/// to `entry_pid == my_pid` keeps third-party crashes / framework noise
/// out of the daemon archive too — `tag` is no longer consulted.
fn keep(_tag: &[u8], entry_pid: i32, my_pid: i32) -> bool {
    entry_pid == my_pid
}

struct Writer {
    dir: PathBuf,
    current: Option<OpenSegment>,
    /// Existing segment paths, oldest first. Invariant: `.len() <=
    /// LRU_CAPACITY`. When appending a new file puts us over, we drop the
    /// oldest.
    files: Vec<PathBuf>,
}

struct OpenSegment {
    file: File,
    bytes: u64,
}

impl Writer {
    fn new(dir: PathBuf) -> Self {
        Self {
            dir,
            current: None,
            files: Vec::new(),
        }
    }

    /// Recover the file index across daemon restarts.
    fn reindex(&mut self) {
        let mut entries: Vec<PathBuf> = std::fs::read_dir(&self.dir)
            .map(|it| {
                it.filter_map(Result::ok)
                    .map(|e| e.path())
                    .filter(|p| {
                        p.extension().and_then(|s| s.to_str()) == Some("log")
                            && parse_segment_ts(p).is_some()
                    })
                    .collect()
            })
            .unwrap_or_default();
        entries.sort_by_key(|p| parse_segment_ts(p).unwrap_or(0));
        self.files = entries;
        self.prune();
    }

    fn prune(&mut self) {
        while self.files.len() > LRU_CAPACITY {
            let oldest = self.files.remove(0);
            let _ = std::fs::remove_file(&oldest);
        }
    }

    fn rotate_if_needed(&mut self, additional: u64) {
        let must_rotate = match &self.current {
            // Detect unlink-from-under-us so the "Clear logs" UI button
            // takes effect immediately: once the app deletes the active
            // segment, fstat reports nlink == 0 and we open a fresh file
            // instead of silently appending to the unlinked inode for the
            // full 4 MB rotation window.
            Some(seg) => {
                seg.bytes + additional > MAX_FILE_BYTES || is_unlinked(&seg.file)
            }
            None => true,
        };
        if must_rotate {
            self.open_new();
        }
    }

    fn open_new(&mut self) {
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let path = self.dir.join(format!("{ts}.log"));
        match OpenOptions::new().create(true).append(true).open(&path) {
            Ok(file) => {
                self.current = Some(OpenSegment { file, bytes: 0 });
                self.files.push(path);
                self.prune();
            }
            Err(e) => {
                eprintln!("om-logtap: open {:?}: {e}", path);
                self.current = None;
            }
        }
    }

    /// Append a formatted header (already includes timestamp/uid/pid/tid/
    /// tag) plus the raw log message. Guarantees a trailing newline.
    fn write_raw(&mut self, header: &[u8], message: &[u8]) {
        let mut out: Vec<u8> = Vec::with_capacity(header.len() + message.len() + 1);
        out.extend_from_slice(header);
        out.extend_from_slice(message);
        if out.last() != Some(&b'\n') {
            out.push(b'\n');
        }
        let total = out.len() as u64;
        self.rotate_if_needed(total);
        if let Some(seg) = self.current.as_mut() {
            if seg.file.write_all(&out).is_ok() {
                seg.bytes += total;
            }
        }
    }
}

fn parse_segment_ts(path: &std::path::Path) -> Option<u64> {
    path.file_stem()?.to_str()?.parse::<u64>().ok()
}

/// True when our open file has been removed from the directory tree.
/// The OS keeps the inode alive while we hold the fd; we want to know so
/// the next write opens a fresh on-disk segment instead.
#[cfg(unix)]
fn is_unlinked(file: &File) -> bool {
    use std::os::unix::fs::MetadataExt;
    file.metadata().map(|m| m.nlink() == 0).unwrap_or(false)
}

#[cfg(not(unix))]
fn is_unlinked(_file: &File) -> bool {
    false
}

// ── Android-only FFI + run loop ─────────────────────────────────────

#[cfg(target_os = "android")]
mod platform {
    use super::*;
    use std::ffi::c_void;
    use std::os::raw::{c_int, c_long, c_uint};
        use std::sync::atomic::Ordering;
    use std::thread;
    use std::time::Duration;

    //
    // These symbols aren't in the public NDK headers since API 30 but remain
    // exported from the platform's `liblog.so`. LSPosed / Magisk / Vector /
    // xLog all rely on them unchanged — stable in practice, if not
    // contractually.
    //

    const LOG_ID_MAIN: u32 = 0;
    const LOGGER_ENTRY_MAX_LEN: usize = 5 * 1024;

    /// Bump logd's per-buffer ring capacity on modern devices. Default is
    /// ~64KB, which drops lines under sampler bursts. 128KB trades a hair
    /// of RAM for losslessness.
    const LOGD_BUFFER_SIZE: libc::c_ulong = 128 * 1024;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct LoggerEntry {
        len: u16,
        hdr_size: u16,
        pid: i32,
        tid: u32,
        sec: u32,
        nsec: u32,
        lid: u32,
        uid: u32,
    }

    /// 4-byte aligned buffer whose prefix is a [`LoggerEntry`] followed by
    /// the raw payload. Direct translation of C's `struct log_msg` union.
    #[repr(C, align(4))]
    struct LogMsg {
        buf: [u8; LOGGER_ENTRY_MAX_LEN + 1],
    }

    #[repr(C)]
    struct AndroidLogEntry {
        tv_sec: libc::time_t,
        tv_nsec: c_long,
        priority: c_int,
        uid: i32,
        pid: i32,
        tid: i32,
        tag: *const libc::c_char,
        tag_len: libc::size_t,
        message_len: libc::size_t,
        message: *const libc::c_char,
    }

    // These `android_logger_*` + `android_log_processLogBuffer` symbols
    // live in the device's runtime `liblog.so` but the NDK sysroot stub
    // stopped exporting them around r23. Resolve them manually via
    // `dlsym` on first use so we don't fight the linker.

    type FnListAlloc = unsafe extern "C" fn(c_int, c_uint, libc::pid_t) -> *mut c_void;
    type FnListFree = unsafe extern "C" fn(*mut c_void);
    type FnOpen = unsafe extern "C" fn(*mut c_void, u32) -> *mut c_void;
    type FnListRead = unsafe extern "C" fn(*mut c_void, *mut LogMsg) -> c_int;
    type FnGetSize = unsafe extern "C" fn(*mut c_void) -> c_long;
    type FnSetSize = unsafe extern "C" fn(*mut c_void, libc::c_ulong) -> c_int;
    type FnProcessBuffer = unsafe extern "C" fn(*mut LoggerEntry, *mut AndroidLogEntry) -> c_int;

    struct LogApi {
        list_alloc: FnListAlloc,
        list_free: FnListFree,
        open: FnOpen,
        list_read: FnListRead,
        get_log_size: FnGetSize,
        set_log_size: FnSetSize,
        process_log_buffer: FnProcessBuffer,
    }

    static LOG_API: std::sync::OnceLock<Option<LogApi>> = std::sync::OnceLock::new();

    fn log_api() -> Option<&'static LogApi> {
        LOG_API
            .get_or_init(|| unsafe {
                // liblog.so is already loaded into the process (we link it
                // for `__android_log_write` via android_log-sys). RTLD_NOLOAD
                // just hands us a handle without re-loading.
                let mut handle = libc::dlopen(
                    c"liblog.so".as_ptr(),
                    libc::RTLD_LAZY | libc::RTLD_NOLOAD,
                );
                if handle.is_null() {
                    handle = libc::dlopen(c"liblog.so".as_ptr(), libc::RTLD_LAZY);
                }
                if handle.is_null() {
                    return None;
                }

                fn resolve<F: Copy>(h: *mut c_void, name: &std::ffi::CStr) -> Option<F> {
                    unsafe {
                        let p = libc::dlsym(h, name.as_ptr());
                        if p.is_null() {
                            None
                        } else {
                            Some(std::mem::transmute_copy::<_, F>(&p))
                        }
                    }
                }

                Some(LogApi {
                    list_alloc: resolve::<FnListAlloc>(handle, c"android_logger_list_alloc")?,
                    list_free: resolve::<FnListFree>(handle, c"android_logger_list_free")?,
                    open: resolve::<FnOpen>(handle, c"android_logger_open")?,
                    list_read: resolve::<FnListRead>(handle, c"android_logger_list_read")?,
                    get_log_size: resolve::<FnGetSize>(handle, c"android_logger_get_log_size")?,
                    set_log_size: resolve::<FnSetSize>(handle, c"android_logger_set_log_size")?,
                    process_log_buffer: resolve::<FnProcessBuffer>(
                        handle,
                        c"android_log_processLogBuffer",
                    )?,
                })
            })
            .as_ref()
    }

    pub fn run_loop(data_dir: PathBuf, exit: Arc<AtomicBool>) {
        let log_dir = data_dir.join("logs");
        if let Err(e) = std::fs::create_dir_all(&log_dir) {
            // `log::*` from inside the tap thread would feed back through
            // us. stderr goes to stdio.log (or /dev/null), enough for
            // bootstrap errors.
            eprintln!("om-logtap: mkdir {log_dir:?}: {e}");
            return;
        }
        // Root mode lands the dir under /data/data/<pkg>/files/, owned by
        // root with the default 0755. The app uid (u0_aXXX) needs the
        // write bit on the directory to unlink files when the user taps
        // "Clear logs". We don't relax file mode (still 0644) — only the
        // directory entry-list. Files themselves remain root-owned and
        // app-readable. shell mode already lands in /data/local/tmp/...
        // which is world-writable, so this no-ops there.
        use std::os::unix::fs::PermissionsExt;
        if let Err(e) = std::fs::set_permissions(&log_dir, std::fs::Permissions::from_mode(0o777))
        {
            eprintln!("om-logtap: chmod {log_dir:?}: {e}");
        }

        let Some(api) = log_api() else {
            eprintln!("om-logtap: liblog symbols not available; tap disabled");
            return;
        };

        let my_pid = unsafe { libc::getpid() };
        let mut writer = Writer::new(log_dir);
        writer.reindex();

        // Start from "now"; on reconnect after logd restart, a small tail
        // gives us context for the crash message itself.
        let mut tail: c_uint = 0;

        while !exit.load(Ordering::Acquire) {
            let list = unsafe { (api.list_alloc)(0, tail, 0) };
            if list.is_null() {
                backoff_sleep(&exit);
                tail = 10;
                continue;
            }

            let logger = unsafe { (api.open)(list, LOG_ID_MAIN) };
            if !logger.is_null() {
                let cur = unsafe { (api.get_log_size)(logger) };
                if cur >= 0 && (cur as libc::c_ulong) < LOGD_BUFFER_SIZE {
                    unsafe { (api.set_log_size)(logger, LOGD_BUFFER_SIZE) };
                }
            }

            loop {
                if exit.load(Ordering::Acquire) {
                    break;
                }
                let mut msg = LogMsg {
                    buf: [0u8; LOGGER_ENTRY_MAX_LEN + 1],
                };
                let n = unsafe { (api.list_read)(list, &mut msg) };
                if n <= 0 {
                    break;
                }
                process(api, &mut msg, my_pid, &mut writer);
            }

            unsafe { (api.list_free)(list) };
            tail = 10;
            backoff_sleep(&exit);
        }
    }

    fn backoff_sleep(exit: &AtomicBool) {
        // Short responsive ticks so exit is honoured within 100 ms even
        // when we'd otherwise be sleeping for the whole reconnect delay.
        for _ in 0..10 {
            if exit.load(Ordering::Acquire) {
                return;
            }
            thread::sleep(Duration::from_millis(100));
        }
    }

    fn process(api: &LogApi, msg: &mut LogMsg, my_pid: libc::pid_t, writer: &mut Writer) {
        let entry_ptr = msg.buf.as_mut_ptr() as *mut LoggerEntry;

        let mut parsed: AndroidLogEntry = unsafe { std::mem::zeroed() };
        if unsafe { (api.process_log_buffer)(entry_ptr, &mut parsed) } < 0 {
            return;
        }

        // `tag_len` is reported including the trailing NUL between tag and
        // message in the payload.
        let tag_len = parsed.tag_len.saturating_sub(1);
        let tag: &[u8] = if tag_len > 0 && !parsed.tag.is_null() {
            unsafe { std::slice::from_raw_parts(parsed.tag as *const u8, tag_len) }
        } else {
            &[]
        };

        if !super::keep(tag, parsed.pid, my_pid) {
            return;
        }

        // Drop entries below the configured minimum priority. Android
        // `liblog` priority is 2=V, 3=D, 4=I, 5=W, 6=E, 7=F — convert to
        // the 0–4 scale shared with the app-side `AppLogSink`.
        let normalised = match parsed.priority {
            2 => 0u8,
            3 => 1,
            4 => 2,
            5 => 3,
            6 | 7 => 4,
            _ => 4,
        };
        if normalised < super::MIN_PRIORITY.load(Ordering::Acquire) {
            return;
        }

        let message: &[u8] = if parsed.message_len > 0 && !parsed.message.is_null() {
            unsafe { std::slice::from_raw_parts(parsed.message as *const u8, parsed.message_len) }
        } else {
            &[]
        };

        let header = format_header(&parsed, tag);
        writer.write_raw(&header, message);
    }

    fn format_header(entry: &AndroidLogEntry, tag: &[u8]) -> Vec<u8> {
        let mut tm: libc::tm = unsafe { std::mem::zeroed() };
        let sec = entry.tv_sec;
        unsafe { libc::localtime_r(&sec, &mut tm) };
        let prio = entry.priority as usize;
        let level = if prio < LEVEL_CHAR.len() {
            LEVEL_CHAR[prio] as char
        } else {
            '?'
        };
        let tag_str = std::str::from_utf8(tag).unwrap_or("?");
        format!(
            "[ {:04}-{:02}-{:02}T{:02}:{:02}:{:02}.{:03} {:>5}:{:>6}:{:>6} {}/{:<15} ] ",
            tm.tm_year + 1900,
            tm.tm_mon + 1,
            tm.tm_mday,
            tm.tm_hour,
            tm.tm_min,
            tm.tm_sec,
            entry.tv_nsec / 1_000_000,
            entry.uid,
            entry.pid,
            entry.tid,
            level,
            tag_str,
        )
        .into_bytes()
    }

}

// ── Tests ───────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_own_pid() {
        assert!(keep(b"unrelated", 42, 42));
    }

    #[test]
    fn rejects_other_processes_regardless_of_tag() {
        // App-side OM-* tags now reach disk via AppLogSink in the app
        // process; the daemon has no business pulling them out of logd.
        assert!(!keep(b"OpenMonitor", 999, 42));
        assert!(!keep(b"openmonitor-daemon", 999, 42));
        assert!(!keep(b"OM-DaemonClient", 999, 42));
        assert!(!keep(b"om-fg", 999, 42));
    }

    #[test]
    fn rejects_framework_tags_in_app_process() {
        // Framework code that runs inside the app's process uses its own
        // tags (SurfaceControl, OplusBracketLog, …). Before the tag-only
        // rule they polluted the archive.
        assert!(!keep(b"SurfaceControl", 333, 42));
        assert!(!keep(b"OplusBracketLog", 333, 42));
        assert!(!keep(b"WindowOnBackDispatcher", 333, 42));
        assert!(!keep(b"LocalFloatingToolbarPopupExtImpl", 333, 42));
        assert!(!keep(b"", 333, 42));
    }

    #[test]
    fn rejects_third_party_crashes() {
        // LOG_ID_CRASH is no longer treated specially — system-wide crash
        // buffer entries from other apps / debuggerd (AndroidRuntime /
        // DEBUG / OplusExceptionHelper) should not leak in.
        assert!(!keep(b"AndroidRuntime", 444, 42));
        assert!(!keep(b"DEBUG", 444, 42));
        assert!(!keep(b"OplusExceptionHelper", 444, 42));
    }

    #[test]
    fn reindex_drops_excess_files() {
        let tmp = tempfile::TempDir::new().unwrap();
        for i in 0..(LRU_CAPACITY + 3) {
            let p = tmp.path().join(format!("{}.log", i + 1));
            std::fs::write(&p, b"x").unwrap();
        }
        let mut w = Writer::new(tmp.path().to_path_buf());
        w.reindex();
        assert_eq!(w.files.len(), LRU_CAPACITY);
        // Oldest 3 files should have been deleted from disk.
        for removed in 1..=3 {
            let p = tmp.path().join(format!("{}.log", removed));
            assert!(!p.exists(), "{removed} should be gone");
        }
    }

    #[test]
    fn write_rotates_at_size_and_respects_lru() {
        let tmp = tempfile::TempDir::new().unwrap();
        let mut w = Writer::new(tmp.path().to_path_buf());
        // Force rotation by writing MAX_FILE_BYTES+1 of payload across
        // many small records.
        let header = b"H:";
        let chunk = vec![b'x'; 4096];
        let mut total = 0u64;
        while total < MAX_FILE_BYTES + (chunk.len() as u64) {
            w.write_raw(header, &chunk);
            total += (header.len() + chunk.len() + 1) as u64;
        }
        // At least two segments should exist now.
        assert!(w.files.len() >= 2, "expected rotation, got {:?}", w.files);
    }
}
