#!/system/bin/sh
# ============================================================
# OpenMonitor - MTK GPU Probe (Shell/ADB permission test)
# Run as ROOT: sh probe_mtk_gpu_shell.sh
# This script re-reads all GPU interfaces as uid=2000 (shell)
# to determine which paths are accessible without root.
# ============================================================

echo "========================================"
echo " OpenMonitor MTK GPU Permission Probe"
echo " $(date)"
echo "========================================"
echo ""
echo "Current UID: $(id)"
echo "Will test as: shell (uid=2000)"
echo ""

# Run a command as shell user (uid=2000)
as_shell() {
    su 2000 -c "$1" 2>/dev/null
}

# Try reading a file as both root and shell, compare results
probe() {
    local path="$1"
    if [ ! -e "$path" ]; then
        return
    fi

    local root_val shell_val perms
    perms=$(ls -la "$path" 2>/dev/null | awk '{print $1, $3, $4}')
    root_val=$(cat "$path" 2>/dev/null | head -c 200)
    shell_val=$(as_shell "cat '$path' 2>/dev/null | head -c 200")

    if [ -n "$shell_val" ]; then
        # Truncate display
        local display=$(echo "$shell_val" | head -n 1 | cut -c1-80)
        echo "  [SHELL OK] $path = $display"
        echo "             perms: $perms"
    elif [ -n "$root_val" ]; then
        echo "  [ROOT ONLY] $path"
        echo "             perms: $perms"
    else
        echo "  [EMPTY] $path"
        echo "             perms: $perms"
    fi
}

# Same as probe but for multi-line files, show first N lines
probe_head() {
    local path="$1"
    local lines="${2:-5}"
    if [ ! -e "$path" ]; then
        return
    fi

    local perms
    perms=$(ls -la "$path" 2>/dev/null | awk '{print $1, $3, $4}')
    local shell_val
    shell_val=$(as_shell "head -n $lines '$path' 2>/dev/null")

    if [ -n "$shell_val" ]; then
        echo "  [SHELL OK] $path (first $lines lines):"
        echo "$shell_val" | sed 's/^/             /'
        echo "             perms: $perms"
    else
        local root_val
        root_val=$(head -n "$lines" "$path" 2>/dev/null)
        if [ -n "$root_val" ]; then
            echo "  [ROOT ONLY] $path"
            echo "             perms: $perms"
        else
            echo "  [EMPTY] $path"
            echo "             perms: $perms"
        fi
    fi
}

echo "========================================"
echo ">>> GPU Frequency interfaces"
echo "========================================"
echo ""
echo "--- MTK gpufreqv2 ---"
probe_head "/proc/gpufreqv2/gpufreq_status" 5
probe_head "/proc/gpufreqv2/gpu_working_opp_table" 5
probe_head "/proc/gpufreqv2/gpu_signed_opp_table" 5
probe_head "/proc/gpufreqv2/stack_working_opp_table" 5
probe_head "/proc/gpufreqv2/stack_signed_opp_table" 5
probe "/proc/gpufreqv2/limit_table"
probe "/proc/gpufreqv2/mfgsys_config"
probe "/proc/gpufreqv2/asensor_info"

echo ""
echo "--- MTK gpufreq v1 (legacy) ---"
probe "/proc/gpufreq/gpufreq_cur_freq"
probe "/proc/gpufreq/gpufreq_cur_opp"
probe_head "/proc/gpufreq/gpufreq_var_dump" 5
probe_head "/proc/gpufreq/gpufreq_opp_dump" 5

echo ""
echo "--- Standard sysfs (Adreno/Mali) ---"
probe "/sys/class/kgsl/kgsl-3d0/gpuclk"
probe "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq"
probe "/sys/kernel/gpu/gpu_clock"
probe "/sys/class/misc/mali0/device/clock"
probe "/sys/class/misc/mali0/device/devfreq/gpufreq/cur_freq"
probe "/sys/devices/platform/mali.0/devfreq/mali.0/cur_freq"

echo ""
echo "--- devfreq ---"
for dev in /sys/class/devfreq/*gpu* /sys/class/devfreq/*mali* /sys/class/devfreq/*mtk*; do
    if [ -d "$dev" ]; then
        echo "  devfreq: $dev"
        probe "$dev/cur_freq"
        probe "$dev/max_freq"
        probe "$dev/min_freq"
        probe "$dev/governor"
        probe "$dev/available_frequencies"
    fi
done

echo ""
echo "--- Thermal gpu_freq ---"
probe "/sys/kernel/thermal/gpu_freq"

echo ""
echo "========================================"
echo ">>> GPU Load interfaces"
echo "========================================"
echo ""
echo "--- MTK GED hal ---"
probe "/sys/kernel/ged/hal/gpu_utilization"
probe "/sys/kernel/ged/hal/custom_boost_gpu_freq"
probe "/sys/kernel/ged/hal/custom_upbound_gpu_freq"
probe "/sys/kernel/ged/hal/total_gpu_freq_level_count"

echo ""
echo "--- MTK GED module parameters ---"
probe "/sys/module/ged/parameters/gpu_loading"
probe "/sys/module/ged/parameters/gpu_block"
probe "/sys/module/ged/parameters/gpu_idle"
probe "/sys/module/ged/parameters/gpu_dvfs_enable"
probe "/sys/module/ged/parameters/gpu_cust_boost_freq"
probe "/sys/module/ged/parameters/gpu_cust_upbound_freq"
probe "/sys/module/ged/parameters/gpu_bottom_freq"
probe "/sys/module/ged/parameters/gpu_opp_logs_enable"
probe "/sys/module/ged/parameters/boost_gpu_enable"
probe "/sys/module/ged/parameters/ged_boost_enable"
probe "/sys/module/ged/parameters/ged_smart_boost"
probe "/sys/module/ged/parameters/is_GED_KPI_enabled"

echo ""
echo "--- Standard sysfs load ---"
probe "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage"
probe "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load"
probe "/sys/kernel/gpu/gpu_busy"
probe "/sys/class/misc/mali0/device/utilization"
probe "/sys/devices/platform/mali.0/utilization"

echo ""
echo "========================================"
echo ">>> Other GPU info"
echo "========================================"
echo ""
echo "--- GPU model / hardware ---"
probe "/sys/class/kgsl/kgsl-3d0/gpu_model"
probe "/sys/kernel/gpu/gpu_model"
probe "/sys/class/misc/mali0/device/gpuinfo"
probe "/sys/class/misc/mali0/device/gpu_name"
probe "/sys/class/misc/mali0/device/product_id"
probe "/sys/class/misc/mali0/device/core_count"
probe "/sys/class/misc/mali0/device/bus_width"
probe "/sys/class/misc/mali0/device/l2_cache_size"

echo ""
echo "--- GPUEB ---"
probe "/proc/gpueb/gpueb_status"
probe "/proc/gpueb/gpueb_dram_user_status"

echo ""
echo "========================================"
echo " SUMMARY"
echo "========================================"
echo ""
echo " [SHELL OK]  = readable without root (app direct I/O)"
echo " [ROOT ONLY] = needs root (daemon or shell executor)"
echo " [EMPTY]     = exists but empty content"
echo " (unlisted)  = path does not exist on this device"
echo ""
echo "========================================"
echo " PROBE COMPLETE"
echo "========================================"
