package com.cloudorz.openmonitor.core.common

/**
 * Parsed log row consumed by the logs UI. App / daemon both write to `logd`
 * via `android.util.Log` / `__android_log_print`, and the daemon's
 * `om-logtap` thread persists the interleaved stream to
 * `{data_dir}/logs/<ts>.log`. `LogViewModel` reads those files and turns
 * each line into one of these.
 *
 * The file used to host `AppLogger.init()` + a whole xLog configuration
 * (dual printer, level filter, 7-day cleanup). All of that went away with
 * the logtap migration — this shell is kept only so the UI / LogViewModel
 * imports stay stable.
 */
data class AppLogEntry(
    val time: String,
    val level: Char,
    val tag: String,
    val message: String,
    /** Which on-disk archive this line came from. Drives the small UI badge. */
    val source: Source = Source.Daemon,
) {
    enum class Source { App, Daemon }
}
