package com.cloudorz.openmonitor.core.common

import com.cloudorz.openmonitor.core.common.logging.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * [ShellExecutor] implementation that uses [Runtime.getRuntime] to execute shell commands.
 * This executor provides standard shell-level access without root privileges, equivalent
 * to the permissions available through an ADB shell session.
 *
 * All I/O operations are dispatched to [Dispatchers.IO].
 */
class AdbExecutor @Inject constructor() : ShellExecutor {

    override val mode: PrivilegeMode = PrivilegeMode.ADB

    companion object {
        private const val TAG = "OM-AdbExecutor"
        private const val PROCESS_TIMEOUT_SECONDS = 30L
    }

    override suspend fun execute(command: String): CommandResult = withContext(Dispatchers.IO) {
        try {
            val out = ProcessRunner.run(command, PROCESS_TIMEOUT_SECONDS)
            if (out == null) {
                CommandResult.failure("Command timed out after $PROCESS_TIMEOUT_SECONDS seconds")
            } else {
                CommandResult(
                    exitCode = out.exitCode,
                    stdout = out.stdout,
                    stderr = out.stderr,
                )
            }
        } catch (e: Exception) {
            CommandResult.failure("ADB shell execution failed: ${e.message}")
        }
    }

    override suspend fun executeAsRoot(command: String): CommandResult {
        // ADB mode runs as shell uid — no root available, execute with normal shell privilege.
        return execute(command)
    }

    override suspend fun readFile(path: String): String? = withContext(Dispatchers.IO) {
        // Try direct Java File I/O first for better performance on readable files.
        try {
            val file = File(path)
            if (file.exists() && file.canRead()) {
                return@withContext file.readText()
            }
        } catch (e: Exception) {
            Log.d(TAG, "readFile direct IO failed: $path", e)
            // Fall through to shell-based read.
        }

        // Fall back to shell command for files that need elevated permissions.
        try {
            val out = ProcessRunner.run("cat '$path'", PROCESS_TIMEOUT_SECONDS)
                ?: return@withContext null
            if (out.exitCode == 0) out.stdout else null
        } catch (e: Exception) {
            Log.d(TAG, "readFile shell fallback failed: $path", e)
            null
        }
    }

    override suspend fun isAvailable(): Boolean = true
}
