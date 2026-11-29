//! `log` crate → Android logcat bridge.
//!
//! Every macro call routes to `__android_log_print` with the given tag;
//! persistence is owned by [`crate::logtap`], which subscribes to the
//! system-wide `logd` and rolls files under `{data_dir}/logs/`. Keeping
//! this module narrow (no locks, no file I/O, no rotation) means the
//! sampler threads never block on logging.

use std::ffi::CString;
use std::sync::Once;

static INIT: Once = Once::new();

pub fn init(tag: &str) {
    INIT.call_once(|| {
        let logger = AndroidLogger {
            tag: CString::new(tag).unwrap_or_else(|_| CString::new("openmonitor").unwrap()),
            tag_str: tag.to_string(),
        };
        let _ = log::set_boxed_logger(Box::new(logger));
        log::set_max_level(log::LevelFilter::Info);
    });
}

struct AndroidLogger {
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    tag: CString,
    #[cfg_attr(target_os = "android", allow(dead_code))]
    tag_str: String,
}

impl log::Log for AndroidLogger {
    fn enabled(&self, _: &log::Metadata) -> bool {
        true
    }

    fn log(&self, record: &log::Record) {
        let msg_str = format!("{}", record.args());

        #[cfg(target_os = "android")]
        {
            let prio = match record.level() {
                log::Level::Error => android_log_sys::LogPriority::ERROR,
                log::Level::Warn => android_log_sys::LogPriority::WARN,
                log::Level::Info => android_log_sys::LogPriority::INFO,
                log::Level::Debug => android_log_sys::LogPriority::DEBUG,
                log::Level::Trace => android_log_sys::LogPriority::VERBOSE,
            };
            if let Ok(msg) = CString::new(msg_str.clone()) {
                unsafe {
                    android_log_sys::__android_log_write(
                        prio as libc::c_int,
                        self.tag.as_ptr(),
                        msg.as_ptr(),
                    );
                }
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let level_char = match record.level() {
                log::Level::Error => 'E',
                log::Level::Warn => 'W',
                log::Level::Info => 'I',
                log::Level::Debug => 'D',
                log::Level::Trace => 'V',
            };
            eprintln!("[{}] {}: {}", level_char, self.tag_str, msg_str);
        }
    }

    fn flush(&self) {}
}
