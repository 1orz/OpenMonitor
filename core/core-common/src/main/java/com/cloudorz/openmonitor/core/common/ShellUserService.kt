package com.cloudorz.openmonitor.core.common

import android.os.Process
import com.cloudorz.openmonitor.core.common.logging.Log
import java.io.File

/**
 * Shizuku UserService implementation that runs in a separate process with
 * shell (UID 2000) or root (UID 0) privileges.
 *
 * This is NOT an Android Service component — it is launched by Shizuku via
 * `app_process` and communicates with the app via Binder IPC.
 */
class ShellUserService : IShellService.Stub() {

    companion object {
        private const val TAG = "OM-ShellUserService"
    }

    override fun destroy() {
        Process.killProcess(Process.myPid())
    }

    /**
     * Executes a shell command and returns result as:
     * `exitCode\nSTDOUT_START\n<stdout>\nSTDERR_START\n<stderr>`
     */
    override fun executeCommand(command: String): String {
        return try {
            val out = ProcessRunner.run(command, timeoutSeconds = 30)
            if (out == null) {
                "ERROR:timeout"
            } else {
                "${out.exitCode}\nSTDOUT_START\n${out.stdout}\nSTDERR_START\n${out.stderr}"
            }
        } catch (e: Exception) {
            "ERROR:${e.message}"
        }
    }

    override fun readFileContent(path: String): String? {
        return try {
            val file = File(path)
            if (file.exists() && file.canRead()) {
                file.readText()
            } else {
                // Fall back to cat for files needing elevated access
                val out = ProcessRunner.run("cat '$path'", timeoutSeconds = 10)
                if (out != null && out.exitCode == 0) out.stdout else null
            }
        } catch (e: Exception) {
            Log.d(TAG, "readFileContent failed: $path", e)
            null
        }
    }

}
