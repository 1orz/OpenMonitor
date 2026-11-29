package com.cloudorz.openmonitor.core.common

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs `sh -c <command>` with a timeout that actually holds.
 *
 * stdout and stderr are drained concurrently on pool threads: reading one to
 * EOF before the other deadlocks once the child fills the other pipe
 * (~64 KB), and blocks forever if a background child keeps the pipe open.
 * The timeout is enforced on the process itself ([Process.waitFor]); readers
 * are then given a short bounded grace period, so a grandchild that inherited
 * the pipes can't pin the caller either.
 *
 * Shared by [BasicExecutor], [AdbExecutor] and [ShellUserService] (which runs
 * in Shizuku's process but loads the same classes).
 */
internal object ProcessRunner {

    /** Extra wait for the readers after the process exited / was killed. */
    private const val DRAIN_GRACE_MS = 2_000L

    data class Output(val exitCode: Int, val stdout: String, val stderr: String)

    private val drainPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "om-proc-drain").apply { isDaemon = true }
    }

    /** Returns null if the process did not exit within [timeoutSeconds] (it is killed). */
    fun run(command: String, timeoutSeconds: Long): Output? {
        val process = ProcessBuilder("sh", "-c", command).start()
        runCatching { process.outputStream.close() }
        val stdout = Drain(process.inputStream).also { drainPool.execute(it) }
        val stderr = Drain(process.errorStream).also { drainPool.execute(it) }
        val completed = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            throw e
        }
        if (!completed) {
            process.destroyForcibly()
            stdout.await(DRAIN_GRACE_MS)
            stderr.await(DRAIN_GRACE_MS)
            return null
        }
        return Output(
            exitCode = process.exitValue(),
            stdout = stdout.await(DRAIN_GRACE_MS),
            stderr = stderr.await(DRAIN_GRACE_MS),
        )
    }

    /** Reads a stream to EOF, keeping what it has read so far available. */
    private class Drain(private val input: InputStream) : Runnable {
        private val buf = ByteArrayOutputStream()
        private val done = CountDownLatch(1)

        override fun run() {
            try {
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    synchronized(buf) { buf.write(chunk, 0, n) }
                }
            } catch (_: IOException) {
                // Pipe closed under us (process killed) — keep what we have.
            } finally {
                runCatching { input.close() }
                done.countDown()
            }
        }

        /** Waits up to [timeoutMs] for EOF, then returns whatever was read. */
        fun await(timeoutMs: Long): String {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
            return synchronized(buf) { String(buf.toByteArray(), Charsets.UTF_8) }
        }
    }
}
