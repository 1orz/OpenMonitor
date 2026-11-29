#!/system/bin/sh
# OpenMonitor v3 — DIAG path bootstrap helper.
#
# Run as root once after installing the app, OR put under
# `/data/adb/post-fs-data.d/` for KernelSU / Magisk / APatch to apply
# automatically on boot.
#
# What this does
# ──────────────
# 1. Detects the active root scheme (KernelSU / Magisk / APatch / native).
# 2. Adds an SELinux allow-rule so the daemon's domain can talk to the
#    AF_QIPCRTR socket family (`qipcrtr_socket`). On the project test
#    devices (OnePlus 8 Elite, Xiaomi 12 Pro, both KernelSU 1.x) the
#    `mlstrustedsubject` attribute on the `su` domain already covers
#    everything we need, so this script is a no-op there. It exists for
#    other root combinations where the policy is stricter.
#
# What it does NOT do
# ───────────────────
# - It does not set `enforce 0`. We never disable SELinux globally.
# - It does not patch `vendor_qmuxd_socket` rules. The v3 path uses
#   AF_QIPCRTR, not `/dev/socket/qmux_radio`.

set -u

log() { echo "[setup-diag] $*"; }

if [ "$(id -u)" != "0" ]; then
    log "must run as root (uid 0). Try: su -c $0"
    exit 1
fi

if ! command -v getenforce >/dev/null 2>&1; then
    log "getenforce missing — assuming permissive"
else
    mode="$(getenforce)"
    log "SELinux mode: $mode"
    if [ "$mode" = "Disabled" ] || [ "$mode" = "Permissive" ]; then
        log "SELinux is not enforcing — no policy work needed."
        exit 0
    fi
fi

# Detect root scheme.
root_scheme="unknown"
patch_cmd=""

if command -v ksud >/dev/null 2>&1; then
    root_scheme="kernelsu"
    patch_cmd="ksud sepolicy patch"
elif command -v magiskpolicy >/dev/null 2>&1; then
    root_scheme="magisk"
    patch_cmd="magiskpolicy --live"
elif command -v apd >/dev/null 2>&1 && apd module sepolicy --help >/dev/null 2>&1; then
    root_scheme="apatch"
    patch_cmd="apd module sepolicy"
fi

log "root scheme: $root_scheme"

if [ -z "$patch_cmd" ]; then
    log "no recognised sepolicy patch command — skipping. The daemon"
    log "may still work if your domain has 'mlstrustedsubject' (KernelSU"
    log "default su domain does)."
    exit 0
fi

apply_rule() {
    rule="$1"
    if [ "$root_scheme" = "kernelsu" ]; then
        # ksud sepolicy patch takes a single rule string.
        if ksud sepolicy patch "$rule" 2>&1; then
            log "applied: $rule"
        else
            log "WARN failed to apply: $rule (continuing)"
        fi
    elif [ "$root_scheme" = "magisk" ]; then
        if magiskpolicy --live "$rule" 2>&1; then
            log "applied (live): $rule"
        else
            log "WARN failed to apply: $rule"
        fi
    elif [ "$root_scheme" = "apatch" ]; then
        # APatch uses a slightly different syntax — best-effort.
        apd module sepolicy "$rule" 2>&1 || log "WARN failed to apply: $rule"
    fi
}

# QRTR socket family (AF_QIPCRTR=42). KernelSU's `u:r:su:s0` already has
# mlstrustedsubject which covers most type-enforcement, but a few
# devices have additional `neverallow` constraints — these allow rules
# are best-effort.
apply_rule "allow su qipcrtr_socket socket *"
apply_rule "allow su self qipcrtr_socket *"

log "done."
