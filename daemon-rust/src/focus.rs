//! Shared foreground-task detection.
//!
//! Both `fg` (2 s cadence, owner of `snapshot.focus`) and `fps` (scopes
//! timestats to the active pkg) parse the same `dumpsys activity activities`
//! output, so the parser lives here once.
//!
//! The task-block walker also filters Android small-window modes (freeform,
//! pinned) so that a transient PiP / OEM floating window does not flip the
//! reported focus package. Consumers see the underlying "main" app instead,
//! which is the behaviour the thread / FPS / battery monitors all want.

use std::fmt;

/// Parsed foreground info: the package name of the resumed activity plus the
/// Android multi-user ID it runs under.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct FocusInfo {
    pub pkg: String,
    pub user_id: u32,
}

impl fmt::Display for FocusInfo {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "u{} {}", self.user_id, self.pkg)
    }
}

/// Walk the `dumpsys activity activities` output, find the first visible,
/// non-small-window task that has a resumed activity, and return its pkg +
/// user ID.
///
/// If every visible task is a small window (pure PiP, nothing behind), this
/// returns `None` rather than lying about "the app" — callers typically keep
/// their previous value, which is what the user actually cares about.
pub fn detect_from_activity_dump(text: &str) -> Option<FocusInfo> {
    let mut best: Option<FocusInfo> = None;
    let mut current_header: Option<TaskHeader> = None;
    let mut current_resumed: Option<FocusInfo> = None;

    for line in text.lines() {
        let trimmed = line.trim_start();
        if let Some(header) = parse_task_header(trimmed) {
            // Finalise the previous task block before starting a new one.
            if let Some(hdr) = current_header.take() {
                if best.is_none() {
                    best = hdr.accept(current_resumed.take());
                }
            }
            current_header = Some(header);
            current_resumed = None;
            continue;
        }

        if current_resumed.is_none() && current_header.is_some() && is_resumed_activity(trimmed) {
            current_resumed = parse_uid_pkg_token(trimmed);
        }
    }
    if best.is_none() {
        if let Some(hdr) = current_header {
            best = hdr.accept(current_resumed);
        }
    }
    best
}

/// Walk `dumpsys window displays` for the `mFocusedApp=` line. Unlike the
/// activity dump, this has no task-mode metadata, so small-window filtering is
/// not possible here. This is the last-resort fallback when activities dump
/// is unavailable.
pub fn detect_from_window_dump(text: &str) -> Option<FocusInfo> {
    for line in text.lines() {
        if line.contains("mFocusedApp=") {
            if let Some(info) = parse_uid_pkg_token(line) {
                return Some(info);
            }
        }
    }
    None
}

// ── Internals ───────────────────────────────────────────────────────

/// A `* Task{...}` header line, parsed into the fields we care about.
struct TaskHeader {
    visible: bool,
    mode: TaskMode,
}

impl TaskHeader {
    /// Decide whether this task's resumed activity counts as "main foreground".
    fn accept(&self, resumed: Option<FocusInfo>) -> Option<FocusInfo> {
        if !self.visible || self.mode.is_small_window() {
            return None;
        }
        resumed
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum TaskMode {
    Fullscreen,
    Undefined,
    Freeform,
    Pinned,
    MultiWindow,
    Other,
}

impl TaskMode {
    fn is_small_window(self) -> bool {
        matches!(self, TaskMode::Freeform | TaskMode::Pinned)
    }

    fn from_str(s: &str) -> Self {
        match s {
            "fullscreen" => TaskMode::Fullscreen,
            "undefined" => TaskMode::Undefined,
            "freeform" => TaskMode::Freeform,
            "pinned" => TaskMode::Pinned,
            // Split-screen parents historically show up as "multi-window" in the
            // header; children are still standard fullscreen tasks we want to
            // keep, so do not filter on this.
            "multi-window" => TaskMode::MultiWindow,
            _ => TaskMode::Other,
        }
    }
}

fn parse_task_header(line: &str) -> Option<TaskHeader> {
    let rest = line.strip_prefix("* Task{")?;
    let visible = extract_word_value(rest, "visible=").is_some_and(|v| v == "true");
    let mode = TaskMode::from_str(extract_word_value(rest, "mode=").unwrap_or(""));
    Some(TaskHeader { visible, mode })
}

/// Extract the token following `key=` up to the next whitespace, `}`, or `,`.
/// Returns `None` when the key is not present.
fn extract_word_value<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    let start = line.find(key)? + key.len();
    let tail = &line[start..];
    let end = tail
        .find(|c: char| c.is_whitespace() || c == '}' || c == ',')
        .unwrap_or(tail.len());
    Some(&tail[..end])
}

fn is_resumed_activity(trimmed: &str) -> bool {
    // Both `topResumedActivity=...` and `mResumedActivity: ...` contain
    // the ActivityRecord payload we parse.
    trimmed.contains("topResumedActivity=") || trimmed.contains("mResumedActivity:")
}

/// Parse the ` uN <pkg>/<activity>` token out of any dumpsys record line.
///
/// Android multi-user mode places cloned apps under user IDs other than 0
/// (ColorOS 分身 → 999, Work Profile → typically 10). We parse the full
/// integer rather than whitelisting known IDs, so clones under any user are
/// detected.
pub(crate) fn parse_uid_pkg_token(line: &str) -> Option<FocusInfo> {
    let mut cursor = 0;
    while let Some(rel) = line[cursor..].find(" u") {
        let marker = cursor + rel;
        let after_u = &line[marker + 2..];
        let digit_end = after_u.bytes().take_while(|b| b.is_ascii_digit()).count();
        if digit_end == 0 {
            cursor = marker + 2;
            continue;
        }
        let Ok(user_id) = after_u[..digit_end].parse::<u32>() else {
            cursor = marker + 2;
            continue;
        };
        let Some(pkg_start) = after_u[digit_end..].strip_prefix(' ') else {
            cursor = marker + 2;
            continue;
        };
        let Some(slash) = pkg_start.find('/') else {
            cursor = marker + 2;
            continue;
        };
        let pkg = &pkg_start[..slash];
        if pkg.contains('.') {
            return Some(FocusInfo {
                pkg: pkg.to_string(),
                user_id,
            });
        }
        cursor = marker + 2;
    }
    None
}

// ── Tests ───────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    fn info(pkg: &str, user_id: u32) -> FocusInfo {
        FocusInfo {
            pkg: pkg.to_string(),
            user_id,
        }
    }

    #[test]
    fn uid_pkg_token_u0() {
        let line =
            "    mResumedActivity: ActivityRecord{abc1234 u0 com.example.app/.MainActivity t42}";
        assert_eq!(parse_uid_pkg_token(line), Some(info("com.example.app", 0)));
    }

    #[test]
    fn uid_pkg_token_u999_multiapp_clone() {
        let line = "  topResumedActivity=ActivityRecord{118271524 u999 com.tencent.mobileqq/.activity.SplashActivity t9092}";
        assert_eq!(
            parse_uid_pkg_token(line),
            Some(info("com.tencent.mobileqq", 999)),
        );
    }

    #[test]
    fn uid_pkg_token_rejects_pkg_without_dot() {
        let line = "    mResumedActivity: ActivityRecord{abc u0 nopkg/.Main t42}";
        assert_eq!(parse_uid_pkg_token(line), None);
    }

    #[test]
    fn window_dump_fallback() {
        let text = "  mFocusedApp=AppWindowToken{abcd u0 com.game.test/.GameActivity}\n";
        assert_eq!(
            detect_from_window_dump(text),
            Some(info("com.game.test", 0)),
        );
    }

    #[test]
    fn activity_dump_picks_visible_fullscreen() {
        let text = "\
  * Task{a #1 type=standard A=10000:com.foo.hidden U=0 visible=false visibleRequested=false mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{x u0 com.foo.hidden/.X t1}
  * Task{b #2 type=standard A=10001:com.foo.main U=0 visible=true visibleRequested=true mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{y u0 com.foo.main/.M t2}
";
        assert_eq!(
            detect_from_activity_dump(text),
            Some(info("com.foo.main", 0)),
        );
    }

    #[test]
    fn activity_dump_skips_freeform_small_window() {
        // OEM freeform (OPPO 小窗) sits on top of the user's main app. The
        // parser must walk past it and report the fullscreen task underneath.
        let text = "\
  * Task{a #1 type=standard A=10000:com.oem.miniwindow U=0 visible=true visibleRequested=true mode=freeform sz=1}
    topResumedActivity=ActivityRecord{x u0 com.oem.miniwindow/.X t1}
  * Task{b #2 type=standard A=10001:com.main.app U=0 visible=true visibleRequested=true mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{y u0 com.main.app/.M t2}
";
        assert_eq!(
            detect_from_activity_dump(text),
            Some(info("com.main.app", 0)),
        );
    }

    #[test]
    fn activity_dump_skips_pinned_pip() {
        let text = "\
  * Task{a #1 type=standard A=10000:com.video.pip U=0 visible=true visibleRequested=true mode=pinned sz=1}
    topResumedActivity=ActivityRecord{x u0 com.video.pip/.X t1}
  * Task{b #2 type=standard A=10001:com.main.app U=0 visible=true visibleRequested=true mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{y u0 com.main.app/.M t2}
";
        assert_eq!(
            detect_from_activity_dump(text),
            Some(info("com.main.app", 0)),
        );
    }

    #[test]
    fn activity_dump_only_pip_returns_none() {
        // When nothing but a PiP is visible we decline to report focus at all,
        // so callers keep their previous value. `None` here is load-bearing.
        let text = "\
  * Task{a #1 type=standard A=10000:com.video.pip U=0 visible=true visibleRequested=true mode=pinned sz=1}
    topResumedActivity=ActivityRecord{x u0 com.video.pip/.X t1}
";
        assert_eq!(detect_from_activity_dump(text), None);
    }

    #[test]
    fn activity_dump_ignores_invisible_tasks() {
        let text = "\
  * Task{a #1 type=standard A=10000:com.recent U=0 visible=false visibleRequested=false mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{x u0 com.recent/.X t1}
  * Task{b #2 type=standard A=10001:com.main U=0 visible=true visibleRequested=true mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{y u0 com.main/.M t2}
";
        assert_eq!(
            detect_from_activity_dump(text),
            Some(info("com.main", 0)),
        );
    }

    #[test]
    fn activity_dump_keeps_multi_window_split_screen() {
        // multi-window is split-screen, not a mini floating window — treat it
        // as a legitimate foreground state.
        let text = "\
  * Task{a #1 type=standard A=10001:com.split.top U=0 visible=true visibleRequested=true mode=multi-window sz=1}
    topResumedActivity=ActivityRecord{x u0 com.split.top/.T t1}
";
        assert_eq!(
            detect_from_activity_dump(text),
            Some(info("com.split.top", 0)),
        );
    }

    #[test]
    fn activity_dump_u999_clone_task() {
        // Regression: clones appear under user 999; the header has U=999 and
        // the resumed record uses " u999 ".
        let text = "\
  * Task{a #9147 type=standard A=99910376:com.tencent.mobileqq U=999 visible=true visibleRequested=true mode=fullscreen sz=1}
    topResumedActivity=ActivityRecord{x u999 com.tencent.mobileqq/.activity.SplashActivity t9147}
";
        assert_eq!(
            detect_from_activity_dump(text),
            Some(info("com.tencent.mobileqq", 999)),
        );
    }
}
