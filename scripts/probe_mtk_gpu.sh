#!/system/bin/sh
# ============================================================
# OpenMonitor - MediaTek GPU Frequency Probe Script
# Run with root on MTK device: sh probe_mtk_gpu.sh
# ============================================================

echo "========================================"
echo " OpenMonitor MTK GPU Probe"
echo " $(date)"
echo "========================================"

# --- Device Info ---
echo ""
echo ">>> [Device Info]"
echo "Model: $(getprop ro.product.model)"
echo "SoC: $(getprop ro.hardware)"
echo "Chipset: $(getprop ro.board.platform)"
echo "Kernel: $(uname -r)"
echo "Android: $(getprop ro.build.version.release)"
echo "SDK: $(getprop ro.build.version.sdk)"
echo "MTK Platform: $(getprop ro.mediatek.platform)"
echo "GPU Model: $(getprop ro.hardware.gpu)"

# --- Helper ---
try_read() {
    local path="$1"
    if [ -e "$path" ]; then
        local val
        val=$(cat "$path" 2>/dev/null)
        if [ -n "$val" ]; then
            echo "  [OK] $path = $val"
        else
            echo "  [EMPTY] $path (exists but empty)"
        fi
    else
        echo "  [--] $path (not found)"
    fi
}

try_read_head() {
    local path="$1"
    local lines="${2:-20}"
    if [ -e "$path" ]; then
        echo "  [OK] $path (first $lines lines):"
        head -n "$lines" "$path" 2>/dev/null | sed 's/^/       /'
    else
        echo "  [--] $path (not found)"
    fi
}

list_dir() {
    local path="$1"
    if [ -d "$path" ]; then
        echo "  [DIR] $path contents:"
        ls -la "$path" 2>/dev/null | sed 's/^/       /'
    else
        echo "  [--] $path (not found)"
    fi
}

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 1: /proc/gpufreq (Legacy MTK)"
echo "========================================"
list_dir "/proc/gpufreq"
try_read_head "/proc/gpufreq/gpufreq_var_dump" 30
try_read_head "/proc/gpufreq/gpufreq_opp_dump" 30
try_read_head "/proc/gpufreq/gpufreq_opp_freq" 20
try_read_head "/proc/gpufreq/gpufreq_opp_table" 30
try_read "/proc/gpufreq/gpufreq_cur_freq"
try_read "/proc/gpufreq/gpufreq_cur_volt"
try_read "/proc/gpufreq/gpufreq_cur_opp"
try_read "/proc/gpufreq/gpufreq_power_limited"
try_read "/proc/gpufreq/gpufreq_state"
try_read "/proc/gpufreq/gpufreq_fixed_freq_volt"
try_read "/proc/gpufreq/gpufreq_sb_param"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 2: /proc/gpufreqv2 (New MTK - Dimensity)"
echo "========================================"
list_dir "/proc/gpufreqv2"
try_read_head "/proc/gpufreqv2/gpufreq_status" 40
try_read_head "/proc/gpufreqv2/gpu_working_opp_table" 40
try_read_head "/proc/gpufreqv2/gpu_signed_opp_table" 40
try_read_head "/proc/gpufreqv2/stack_signed_opp_table" 40
try_read "/proc/gpufreqv2/gpu_limit_table"
try_read "/proc/gpufreqv2/gpu_aging_table"
try_read "/proc/gpufreqv2/gpufreq_history"
# some newer MTK kernels
try_read "/proc/gpufreqv2/gpuppm_status"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 3: /proc/mali"
echo "========================================"
try_read "/proc/mali/utilization"
try_read "/proc/mali/dvfs_status"
try_read "/proc/mali/frequency"
list_dir "/proc/mali"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 4: MTK GPU DVFS debugfs"
echo "========================================"
try_read_head "/sys/kernel/debug/ged/gpu_dvfs" 20
try_read "/sys/kernel/debug/ged/hal/gpu_utilization"
try_read_head "/sys/kernel/debug/ged/hal/gpu_dvfs_info" 20
try_read_head "/sys/kernel/debug/ged/hal/dvfs_info" 20
list_dir "/sys/kernel/debug/ged"
list_dir "/sys/kernel/debug/ged/hal"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 5: MTK GED (GPU Event Driven) module"
echo "========================================"
try_read "/sys/module/ged/parameters/gpu_dvfs_enable"
try_read "/sys/module/ged/parameters/gpu_cust_boost_freq"
try_read "/sys/module/ged/parameters/gpu_cust_upbound_freq"
try_read "/sys/module/ged/parameters/gpu_debug_enable"
try_read "/sys/module/ged/parameters/ged_log_perf_trace_enable"
try_read "/sys/module/ged/parameters/gx_dfps"
try_read "/sys/module/ged/parameters/gpu_loading"
try_read "/sys/module/ged/parameters/gpu_block"
try_read "/sys/module/ged/parameters/gpu_idle"
try_read "/sys/module/ged/parameters/gpu_freq"
list_dir "/sys/module/ged/parameters"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 6: Standard Mali sysfs paths"
echo "========================================"
# mali0 misc device (current project path)
try_read "/sys/class/misc/mali0/device/clock"
try_read "/sys/class/misc/mali0/device/cur_freq"
try_read "/sys/class/misc/mali0/device/utilization"
try_read "/sys/class/misc/mali0/device/dvfs_utilization"
try_read "/sys/class/misc/mali0/device/dvfs_max_freq"
try_read "/sys/class/misc/mali0/device/dvfs_min_freq"
list_dir "/sys/class/misc/mali0/device"

# platform mali
try_read "/sys/devices/platform/mali.0/devfreq/mali.0/cur_freq"
try_read "/sys/devices/platform/mali.0/devfreq/mali.0/max_freq"
try_read "/sys/devices/platform/mali.0/devfreq/mali.0/min_freq"
try_read "/sys/devices/platform/mali.0/utilization"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 7: devfreq (all GPU-related)"
echo "========================================"
# Search for any gpu-related devfreq device
for dev in /sys/class/devfreq/*gpu* /sys/class/devfreq/*mali* /sys/class/devfreq/*13000000* /sys/class/devfreq/*mtk*; do
    if [ -d "$dev" ]; then
        echo "  Found devfreq device: $dev"
        try_read "$dev/cur_freq"
        try_read "$dev/max_freq"
        try_read "$dev/min_freq"
        try_read "$dev/governor"
        try_read "$dev/polling_interval"
        try_read_head "$dev/available_frequencies" 5
        try_read_head "$dev/available_governors" 5
        try_read "$dev/target_freq"
        try_read "$dev/trans_stat"
        echo ""
    fi
done
# Also list all devfreq devices
echo "  All devfreq devices:"
ls /sys/class/devfreq/ 2>/dev/null | sed 's/^/       /'

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 8: Platform device search (MTK GPU)"
echo "========================================"
# MTK typically registers GPU at 13000000.mali or similar
for dev in /sys/devices/platform/*mali* /sys/devices/platform/*gpu* /sys/devices/platform/*13???000*; do
    if [ -d "$dev" ]; then
        echo "  Found platform device: $dev"
        list_dir "$dev"
        try_read "$dev/clock"
        try_read "$dev/cur_freq"
        try_read "$dev/utilization"
        # Check for devfreq subdir
        for df in "$dev"/devfreq/*; do
            if [ -d "$df" ]; then
                echo "  devfreq subdir: $df"
                try_read "$df/cur_freq"
                try_read "$df/max_freq"
                try_read "$df/min_freq"
                try_read "$df/governor"
            fi
        done
        echo ""
    fi
done

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 9: /sys/kernel/gpu"
echo "========================================"
list_dir "/sys/kernel/gpu"
try_read "/sys/kernel/gpu/gpu_clock"
try_read "/sys/kernel/gpu/gpu_busy"
try_read "/sys/kernel/gpu/gpu_freq"
try_read "/sys/kernel/gpu/gpu_max_clock"
try_read "/sys/kernel/gpu/gpu_min_clock"
try_read "/sys/kernel/gpu/gpu_tmu"
try_read "/sys/kernel/gpu/gpu_model"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 10: mali_kbase / mali module info"
echo "========================================"
try_read "/sys/module/mali_kbase/parameters/pm_poweroff"
list_dir "/sys/module/mali_kbase/parameters"
list_dir "/sys/module/mali/parameters"

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 11: Wildcard search - brute force"
echo "========================================"
echo "  Searching /sys for files named *cur_freq* under gpu/mali paths..."
for f in $(find /sys -path "*mali*cur_freq*" -o -path "*gpu*cur_freq*" -o -path "*kgsl*cur_freq*" 2>/dev/null); do
    try_read "$f"
done

echo ""
echo "  Searching /sys for files named *gpufreq*..."
for f in $(find /sys -name "*gpufreq*" 2>/dev/null); do
    try_read "$f"
done

echo ""
echo "  Searching /sys for files named *gpu_clock* or *gpu_freq*..."
for f in $(find /sys -name "*gpu_clock*" -o -name "*gpu_freq*" 2>/dev/null); do
    try_read "$f"
done

echo ""
echo "  Searching /sys for files containing 'gpu' and 'util'..."
for f in $(find /sys -name "*gpu*util*" 2>/dev/null); do
    try_read "$f"
done

echo ""
echo "  Searching /proc for gpu-related directories..."
for f in $(find /proc -maxdepth 2 -name "*gpu*" -type d 2>/dev/null); do
    list_dir "$f"
done

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 12: MTK Power/Thermal GPU freq"
echo "========================================"
try_read "/proc/ppm/policy_status"
try_read_head "/proc/mtk_batoc_throttling/battery_oc_protect_ut" 5
try_read "/sys/devices/system/cpu/cpufreq/mtk/.gpu_freq_et"
try_read_head "/proc/perfmgr/syslimiter/gpu_limit" 10
try_read_head "/proc/perfmgr/tchbst/gpu/gpu_ceiling" 5
try_read_head "/proc/perfmgr/tchbst/gpu/gpu_floor" 5

# ============================================================
echo ""
echo "========================================"
echo ">>> Section 13: dumpsys GPU info"
echo "========================================"
echo "  dumpsys gpu (first 30 lines):"
dumpsys gpu 2>/dev/null | head -n 30 | sed 's/^/       /'
echo ""
echo "  dumpsys SurfaceFlinger GPU info:"
dumpsys SurfaceFlinger 2>/dev/null | grep -i -A2 "gpu\|mali\|freq" | head -n 20 | sed 's/^/       /'

# ============================================================
echo ""
echo "========================================"
echo " PROBE COMPLETE"
echo "========================================"
echo ""
echo "Please copy the full output above and paste it back."
echo "Focus on [OK] results - those are the readable interfaces."
