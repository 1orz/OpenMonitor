package com.cloudorz.openmonitor.core.common.logging

import android.os.Process
import java.io.File
import java.util.Calendar
import java.util.Locale

/**
 * Drop-in replacement for `android.util.Log`. Mirrors every line into a
 * rolling file under `<filesDir>/applogs/<ts>.log` AND forwards to the
 * platform logger so `logcat` (and the daemon's logtap) still see it.
 *
 * Call sites stay shaped like `Log.i(tag, msg)` — only the import flips
 * from `android.util.Log` to this one. The daemon's logtap no longer has
 * to capture app-side tags (and therefore no longer drags app lines into
 * `/data/local/tmp` under shell mode).
 */
object Log {
    fun v(tag: String, msg: String): Int {
        AppLogSink.write('V', tag, msg)
        return android.util.Log.v(tag, msg)
    }

    fun v(tag: String, msg: String, t: Throwable?): Int {
        AppLogSink.write('V', tag, withTrace(msg, t))
        return android.util.Log.v(tag, msg, t)
    }

    fun d(tag: String, msg: String): Int {
        AppLogSink.write('D', tag, msg)
        return android.util.Log.d(tag, msg)
    }

    fun d(tag: String, msg: String, t: Throwable?): Int {
        AppLogSink.write('D', tag, withTrace(msg, t))
        return android.util.Log.d(tag, msg, t)
    }

    fun i(tag: String, msg: String): Int {
        AppLogSink.write('I', tag, msg)
        return android.util.Log.i(tag, msg)
    }

    fun i(tag: String, msg: String, t: Throwable?): Int {
        AppLogSink.write('I', tag, withTrace(msg, t))
        return android.util.Log.i(tag, msg, t)
    }

    fun w(tag: String, msg: String): Int {
        AppLogSink.write('W', tag, msg)
        return android.util.Log.w(tag, msg)
    }

    fun w(tag: String, msg: String, t: Throwable?): Int {
        AppLogSink.write('W', tag, withTrace(msg, t))
        return android.util.Log.w(tag, msg, t)
    }

    fun w(tag: String, t: Throwable?): Int {
        AppLogSink.write('W', tag, withTrace("", t))
        return android.util.Log.w(tag, t)
    }

    fun e(tag: String, msg: String): Int {
        AppLogSink.write('E', tag, msg)
        return android.util.Log.e(tag, msg)
    }

    fun e(tag: String, msg: String, t: Throwable?): Int {
        AppLogSink.write('E', tag, withTrace(msg, t))
        return android.util.Log.e(tag, msg, t)
    }

    fun getStackTraceString(t: Throwable?): String = android.util.Log.getStackTraceString(t)

    private fun withTrace(msg: String, t: Throwable?): String =
        if (t == null) msg else "$msg\n${android.util.Log.getStackTraceString(t)}"
}

/**
 * Shared sink for [Log]. Initialised once by `MonitorApp.onCreate()`. Lines
 * arriving before init are dropped silently — they still reach `logcat`,
 * just not the on-disk archive (early-startup volume is small enough that
 * this is acceptable).
 *
 * Format matches the daemon's logtap header byte-for-byte so a single
 * regex in `LogViewModel` parses both streams.
 */
object AppLogSink {
    private const val MAX_BYTES = 4 * 1024 * 1024L
    private const val LRU_CAP = 10
    const val DIR_NAME = "applogs"

    /** Default minimum priority (WARN). Persisted preference overrides on init. */
    const val DEFAULT_MIN_PRIORITY = 3

    @Volatile private var dir: File? = null
    private var current: File? = null
    private var bytes: Long = 0L
    private val lock = Any()
    private val pid = Process.myPid()
    private val uid = Process.myUid()
    @Volatile private var minPriority: Int = DEFAULT_MIN_PRIORITY

    /**
     * Drop log lines below [priority] before they reach disk. The wrapper's
     * forwarding to `android.util.Log` is unaffected — `logcat` and the
     * daemon still see every line for live debugging. 0=V, 1=D, 2=I, 3=W, 4=E.
     */
    fun setMinPriority(priority: Int) {
        minPriority = priority.coerceIn(0, 4)
    }

    fun getMinPriority(): Int = minPriority

    fun init(filesDir: File) {
        synchronized(lock) {
            dir = File(filesDir, DIR_NAME).apply { mkdirs() }
            current = null
            bytes = 0L
        }
    }

    fun write(level: Char, tag: String, msg: String) {
        val d = dir ?: return
        if (priorityOf(level) < minPriority) return
        synchronized(lock) {
            try {
                val tid = Process.myTid()
                val cal = Calendar.getInstance()
                val header = String.format(
                    Locale.ROOT,
                    "[ %04d-%02d-%02dT%02d:%02d:%02d.%03d %5d:%6d:%6d %c/%-15s ] ",
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH) + 1,
                    cal.get(Calendar.DAY_OF_MONTH),
                    cal.get(Calendar.HOUR_OF_DAY),
                    cal.get(Calendar.MINUTE),
                    cal.get(Calendar.SECOND),
                    cal.get(Calendar.MILLISECOND),
                    uid,
                    pid,
                    tid,
                    level,
                    tag,
                )
                val line = "$header$msg\n"
                ensureCurrent(d, line.length.toLong())
                current?.appendText(line)
                bytes += line.length
            } catch (_: Throwable) {
                // Never crash the app from a logging side effect.
            }
        }
    }

    /** Wipe every segment in the applogs dir. Returns count removed. */
    fun clearAll(): Int {
        val d = dir ?: return 0
        var removed = 0
        synchronized(lock) {
            d.listFiles()?.forEach {
                if (it.extension == "log" && it.nameWithoutExtension.toLongOrNull() != null) {
                    if (it.delete()) removed++
                }
            }
            current = null
            bytes = 0L
        }
        return removed
    }

    private fun ensureCurrent(d: File, additional: Long) {
        if (current == null || bytes + additional > MAX_BYTES) {
            val ts = System.currentTimeMillis()
            current = File(d, "$ts.log").apply { createNewFile() }
            bytes = 0L
            prune(d)
        }
    }

    private fun prune(d: File) {
        val files = d.listFiles { f ->
            f.extension == "log" && f.nameWithoutExtension.toLongOrNull() != null
        }?.sortedBy { it.nameWithoutExtension.toLong() } ?: return
        if (files.size > LRU_CAP) {
            files.take(files.size - LRU_CAP).forEach { it.delete() }
        }
    }

    private fun priorityOf(c: Char): Int = when (c) {
        'V' -> 0; 'D' -> 1; 'I' -> 2; 'W' -> 3; 'E', 'F' -> 4; else -> 0
    }
}
