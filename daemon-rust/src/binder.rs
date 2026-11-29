//! Minimal client for system binder services through `libbinder_ndk.so`.
//!
//! The library is `dlopen`ed at runtime instead of linked: the NDK stub does
//! not export `AServiceManager_*`, and a missing library (host builds,
//! stripped ROMs) must degrade to the old `dumpsys` / `service call` paths
//! rather than refuse to start. Every entry point returns `None` / `Err` in
//! that case.
//!
//! - [`dump`] — `IBinder::dump(fd, args)` into a pipe. Byte-for-byte what
//!   `dumpsys <service> <args>` prints, minus fork + exec + dumpsys start-up
//!   on every call. [`dumpsys`] wraps it with the subprocess fallback.
//! - [`transact`] — one raw user transaction. [`Header::None`] reproduces a
//!   Java `Parcel.obtain()` request without `writeInterfaceToken`, which some
//!   vendor services (vivo `rms`) expect.

use std::collections::HashMap;
use std::ffi::{c_char, c_void, CString};
use std::io::Read;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::ptr::null_mut;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

type AIBinder = c_void;
type AParcel = c_void;
type AIBinderClass = c_void;
type Status = i32;

type OnCreate = unsafe extern "C" fn(*mut c_void) -> *mut c_void;
type OnDestroy = unsafe extern "C" fn(*mut c_void);
type OnTransact = unsafe extern "C" fn(*mut AIBinder, u32, *const AParcel, *mut AParcel) -> Status;

pub const FLAG_ONEWAY: u32 = 0x01;

struct Api {
    check_service: unsafe extern "C" fn(*const c_char) -> *mut AIBinder,
    dec_strong: unsafe extern "C" fn(*mut AIBinder),
    dump: unsafe extern "C" fn(*mut AIBinder, i32, *const *const c_char, u32) -> Status,
    class_define: unsafe extern "C" fn(*const c_char, OnCreate, OnDestroy, OnTransact) -> *mut AIBinderClass,
    associate_class: unsafe extern "C" fn(*mut AIBinder, *const AIBinderClass) -> bool,
    prepare_transaction: unsafe extern "C" fn(*mut AIBinder, *mut *mut AParcel) -> Status,
    transact: unsafe extern "C" fn(*mut AIBinder, u32, *mut *mut AParcel, *mut *mut AParcel, u32) -> Status,
    parcel_delete: unsafe extern "C" fn(*mut AParcel),
    set_data_position: unsafe extern "C" fn(*const AParcel, i32) -> Status,
    write_i32: unsafe extern "C" fn(*mut AParcel, i32) -> Status,
    write_i64: unsafe extern "C" fn(*mut AParcel, i64) -> Status,
    write_string: unsafe extern "C" fn(*mut AParcel, *const c_char, i32) -> Status,
    read_i32: unsafe extern "C" fn(*const AParcel, *mut i32) -> Status,
    read_f32: unsafe extern "C" fn(*const AParcel, *mut f32) -> Status,
}

fn api() -> Option<&'static Api> {
    static API: OnceLock<Option<Api>> = OnceLock::new();
    API.get_or_init(|| unsafe { load() }).as_ref()
}

// Each `transmute` target is pinned by the `Api` field it initializes.
#[allow(clippy::missing_transmute_annotations)]
unsafe fn load() -> Option<Api> {
    let handle = libc::dlopen(c"libbinder_ndk.so".as_ptr(), libc::RTLD_NOW);
    if handle.is_null() {
        log::info!("binder: libbinder_ndk.so unavailable, using dumpsys fallback");
        return None;
    }
    macro_rules! sym {
        ($name:literal) => {{
            let p = libc::dlsym(handle, concat!($name, "\0").as_ptr() as *const c_char);
            if p.is_null() {
                log::warn!("binder: missing symbol {}", $name);
                return None;
            }
            std::mem::transmute(p)
        }};
    }
    Some(Api {
        check_service: sym!("AServiceManager_checkService"),
        dec_strong: sym!("AIBinder_decStrong"),
        dump: sym!("AIBinder_dump"),
        class_define: sym!("AIBinder_Class_define"),
        associate_class: sym!("AIBinder_associateClass"),
        prepare_transaction: sym!("AIBinder_prepareTransaction"),
        transact: sym!("AIBinder_transact"),
        parcel_delete: sym!("AParcel_delete"),
        set_data_position: sym!("AParcel_setDataPosition"),
        write_i32: sym!("AParcel_writeInt32"),
        write_i64: sym!("AParcel_writeInt64"),
        write_string: sym!("AParcel_writeString"),
        read_i32: sym!("AParcel_readInt32"),
        read_f32: sym!("AParcel_readFloat"),
    })
}

/// Strong ref from `AServiceManager_checkService`, released on drop.
struct Service {
    ptr: *mut AIBinder,
    api: &'static Api,
}

// The NDK binder object is thread-safe; the raw pointer just isn't marked so.
unsafe impl Send for Service {}

impl Drop for Service {
    fn drop(&mut self) {
        unsafe { (self.api.dec_strong)(self.ptr) }
    }
}

fn service(name: &str) -> Option<Service> {
    let api = api()?;
    let c = CString::new(name).ok()?;
    let ptr = unsafe { (api.check_service)(c.as_ptr()) };
    (!ptr.is_null()).then_some(Service { ptr, api })
}

/// `true` if `name` is registered with servicemanager right now.
pub fn has_service(name: &str) -> bool {
    service(name).is_some()
}

// ── dump ────────────────────────────────────────────────────────────

/// `IBinder::dump` of service `name`. `None` = binder path unusable (no
/// library / service, or the dump call itself failed with nothing written).
/// On timeout returns whatever was read, matching [`crate::subproc::run`].
pub fn dump(name: &str, args: &[&str], timeout: Duration) -> Option<Vec<u8>> {
    let svc = service(name)?;
    let (rfd, wfd) = cloexec_pipe()?;
    let cargs: Vec<CString> = args.iter().filter_map(|a| CString::new(*a).ok()).collect();

    // The service writes synchronously inside the transaction, so the dump
    // call must run off-thread while we drain the pipe — otherwise anything
    // past the 64 KiB pipe buffer deadlocks both sides.
    let worker = std::thread::Builder::new()
        .name("om-bdump".into())
        .spawn(move || {
            let svc = svc; // capture the Send wrapper whole, not its raw-pointer field
            let ptrs: Vec<*const c_char> = cargs.iter().map(|c| c.as_ptr()).collect();
            let st = unsafe { (svc.api.dump)(svc.ptr, wfd.as_raw_fd(), ptrs.as_ptr(), ptrs.len() as u32) };
            drop(wfd);
            st
        })
        .ok()?;

    match read_to_eof(rfd, timeout) {
        Ok(buf) => match worker.join() {
            Ok(0) => Some(buf),
            Ok(st) => {
                log::warn!("binder: dump {name} {args:?} status={st}");
                (!buf.is_empty()).then_some(buf)
            }
            Err(_) => None,
        },
        Err(partial) => {
            // Dropping the read end makes the service hit EPIPE; the worker
            // then returns on its own — never block on it here.
            log::warn!("binder: dump {name} {args:?} timed out after {timeout:?}");
            Some(partial)
        }
    }
}

/// `dumpsys <name> <args>` via binder, falling back to the real `dumpsys`
/// subprocess when the binder path is unavailable.
pub fn dumpsys(name: &str, args: &[&str], timeout: Duration) -> Vec<u8> {
    if let Some(out) = dump(name, args, timeout) {
        return out;
    }
    let mut argv = vec!["dumpsys", name];
    argv.extend_from_slice(args);
    crate::subproc::run(&argv, timeout).0
}

fn cloexec_pipe() -> Option<(OwnedFd, OwnedFd)> {
    let mut fds = [0 as libc::c_int; 2];
    // CLOEXEC matters: a concurrently spawned `subproc` child inheriting the
    // write end would hold off EOF until it exits.
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let rc = unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) };
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    let rc = unsafe {
        let rc = libc::pipe(fds.as_mut_ptr());
        if rc == 0 {
            for fd in fds {
                libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC);
            }
        }
        rc
    };
    if rc != 0 {
        return None;
    }
    Some(unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) })
}

/// `Ok` on EOF, `Err(partial)` on timeout / read error.
fn read_to_eof(fd: OwnedFd, timeout: Duration) -> Result<Vec<u8>, Vec<u8>> {
    let deadline = Instant::now() + timeout;
    let mut file = std::fs::File::from(fd);
    let mut buf = Vec::new();
    let mut chunk = vec![0u8; 64 * 1024];
    loop {
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(buf);
        }
        let mut pfd = libc::pollfd { fd: file.as_raw_fd(), events: libc::POLLIN, revents: 0 };
        let n = unsafe { libc::poll(&mut pfd, 1, left.as_millis().min(i32::MAX as u128) as i32) };
        if n < 0 {
            if std::io::Error::last_os_error().kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(buf);
        }
        if n == 0 {
            return Err(buf);
        }
        match file.read(&mut chunk) {
            Ok(0) => return Ok(buf),
            Ok(k) => buf.extend_from_slice(&chunk[..k]),
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Err(_) => return Err(buf),
        }
    }
}

// ── transact ────────────────────────────────────────────────────────

pub enum Header {
    /// Standard `writeInterfaceToken(descriptor)` — AIDL / `CHECK_INTERFACE`.
    Interface,
    /// No token: payload starts at offset 0, like a bare Java `Parcel`.
    None,
}

/// Owned `AParcel`, deleted on drop.
pub struct Parcel {
    ptr: *mut AParcel,
    api: &'static Api,
}

impl Drop for Parcel {
    fn drop(&mut self) {
        if !self.ptr.is_null() {
            unsafe { (self.api.parcel_delete)(self.ptr) }
        }
    }
}

fn ok(st: Status) -> Result<(), Status> {
    if st == 0 { Ok(()) } else { Err(st) }
}

impl Parcel {
    pub fn write_i32(&mut self, v: i32) -> Result<(), Status> {
        ok(unsafe { (self.api.write_i32)(self.ptr, v) })
    }
    pub fn write_i64(&mut self, v: i64) -> Result<(), Status> {
        ok(unsafe { (self.api.write_i64)(self.ptr, v) })
    }
    /// Java `Parcel.writeString` (UTF-16 on the wire).
    pub fn write_str(&mut self, s: &str) -> Result<(), Status> {
        let c = CString::new(s).map_err(|_| -22)?;
        ok(unsafe { (self.api.write_string)(self.ptr, c.as_ptr(), s.len() as i32) })
    }
    pub fn read_i32(&self) -> Result<i32, Status> {
        let mut v = 0;
        ok(unsafe { (self.api.read_i32)(self.ptr, &mut v) }).map(|_| v)
    }
    pub fn read_f32(&self) -> Result<f32, Status> {
        let mut v = 0.0;
        ok(unsafe { (self.api.read_f32)(self.ptr, &mut v) }).map(|_| v)
    }
}

/// One transaction `code` against service `name`. `write` fills the request,
/// `read` parses the reply (`flags` = 0 or [`FLAG_ONEWAY`]).
pub fn transact<T>(
    name: &str,
    code: u32,
    header: Header,
    flags: u32,
    write: impl FnOnce(&mut Parcel) -> Result<(), Status>,
    read: impl FnOnce(&Parcel) -> Result<T, Status>,
) -> Result<T, String> {
    let api = api().ok_or("libbinder_ndk unavailable")?;
    let svc = service(name).ok_or_else(|| format!("service {name} not found"))?;
    // NDK refuses remote transactions on a binder without an associated
    // class, and association checks the descriptor against the remote's.
    let desc = descriptor(name).ok_or_else(|| format!("{name}: interface descriptor unknown"))?;
    let class = class_for(api, &desc).ok_or("AIBinder_Class_define failed")?;
    unsafe {
        if !(api.associate_class)(svc.ptr, class) {
            return Err(format!("{name}: class association failed ({desc})"));
        }
        let mut input: *mut AParcel = null_mut();
        ok((api.prepare_transaction)(svc.ptr, &mut input)).map_err(|st| format!("prepareTransaction: {st}"))?;
        let mut req = Parcel { ptr: input, api };
        if matches!(header, Header::None) {
            // NDK always writes the token; rewind and overwrite it. Any token
            // bytes past the payload's end are trailing data the service
            // never reads.
            (api.set_data_position)(req.ptr, 0);
        }
        write(&mut req).map_err(|st| format!("write request: {st}"))?;
        let mut out: *mut AParcel = null_mut();
        let st = (api.transact)(svc.ptr, code, &mut req.ptr, &mut out, flags);
        req.ptr = null_mut(); // ownership of `in` passed to transact
        let reply = Parcel { ptr: out, api };
        if st != 0 {
            return Err(format!("{name} transact {code}: status {st}"));
        }
        read(&reply).map_err(|st| format!("{name} transact {code}: read reply {st}"))
    }
}

unsafe extern "C" fn on_create(args: *mut c_void) -> *mut c_void {
    args
}
unsafe extern "C" fn on_destroy(_: *mut c_void) {}
unsafe extern "C" fn on_transact(_: *mut AIBinder, _: u32, _: *const AParcel, _: *mut AParcel) -> Status {
    -libc::EBADMSG // STATUS_UNKNOWN_TRANSACTION — we never host a local binder
}

fn class_for(api: &Api, descriptor: &str) -> Option<*const AIBinderClass> {
    static CLASSES: OnceLock<Mutex<HashMap<String, usize>>> = OnceLock::new();
    let mut map = CLASSES.get_or_init(Default::default).lock().ok()?;
    if let Some(&p) = map.get(descriptor) {
        return Some(p as *const AIBinderClass);
    }
    let c = CString::new(descriptor).ok()?;
    let p = unsafe { (api.class_define)(c.as_ptr(), on_create, on_destroy, on_transact) };
    if p.is_null() {
        return None;
    }
    map.insert(descriptor.to_string(), p as usize);
    Some(p as *const AIBinderClass)
}

/// Interface descriptor of `name` as listed by `service list`.
// ponytail: one `service list` per daemon lifetime; a service registered
// later (none of ours are) would need a re-scan on miss.
fn descriptor(name: &str) -> Option<String> {
    static MAP: OnceLock<HashMap<String, String>> = OnceLock::new();
    MAP.get_or_init(|| {
        let (out, _) = crate::subproc::run(&["service", "list"], Duration::from_secs(5));
        parse_service_list(&String::from_utf8_lossy(&out))
    })
    .get(name)
    .cloned()
}

/// `service list` lines look like `176\tSurfaceFlinger: [android.ui.ISurfaceComposer]`.
fn parse_service_list(text: &str) -> HashMap<String, String> {
    text.lines()
        .filter_map(|line| {
            let rest = line.split_once('\t')?.1;
            let (name, desc) = rest.split_once(": [")?;
            Some((name.to_string(), desc.strip_suffix(']')?.to_string()))
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn service_list_parsing() {
        let text = "Found 3 services:\n\
0\tSurfaceFlinger: [android.ui.ISurfaceComposer]\n\
1\trms: []\n\
2\toplus_vrr_service: [com.oplus.vrr.IOplusVRRService]\n";
        let m = parse_service_list(text);
        assert_eq!(m["SurfaceFlinger"], "android.ui.ISurfaceComposer");
        assert_eq!(m["rms"], "");
        assert_eq!(m.len(), 3);
    }

    #[test]
    fn pipe_roundtrip_and_timeout() {
        use std::io::Write;
        let (r, w) = cloexec_pipe().unwrap();
        let mut wf = std::fs::File::from(w);
        wf.write_all(b"hello").unwrap();
        drop(wf);
        assert_eq!(read_to_eof(r, Duration::from_secs(1)).unwrap(), b"hello");

        let (r, _w) = cloexec_pipe().unwrap();
        assert!(read_to_eof(r, Duration::from_millis(50)).is_err());
    }

    #[test]
    fn host_has_no_binder() {
        assert!(dump("SurfaceFlinger", &[], Duration::from_millis(10)).is_none());
    }
}
