package io.github.project.vault.core.root

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object RootShell {
    private const val TAG = "RootShell"

    @Volatile
    private var isRootedCache: Boolean? = null

    @Volatile
    private var mountMasterOption: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isRootAvailableSync(): Boolean? = isRootedCache

    suspend fun isRootAvailable(forceCheck: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!forceCheck && isRootedCache == true) return@withContext true
        val result = execute("id", timeoutMs = 25_000L)
        val isRoot = result.isSuccess && (result.stdout.contains("uid=0(root)") || result.stdout.contains("uid=0"))
        if (isRoot) {
            isRootedCache = true
        } else {
            isRootedCache = false
        }
        isRoot
    }

    private fun getSuExecutable(): String {
        val candidates = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "su"
        )
        return candidates.firstOrNull { File(it).canExecute() } ?: "su"
    }

    private fun getMountMasterFlag(suBinary: String): String {
        mountMasterOption?.let { return it }
        // Test mount-master flags: --mount-master (KernelSU / Magisk), -mm (Magisk), -M (KernelSU)
        val candidates = listOf("--mount-master", "-mm", "-M")
        for (flag in candidates) {
            try {
                val p = ProcessBuilder(suBinary, flag, "-c", "id").start()
                val text = p.inputStream.bufferedReader().use { it.readText() }
                val ok = p.waitFor() == 0 && (text.contains("uid=0") || text.contains("root"))
                if (ok) {
                    Log.d(TAG, "Root shell using global mount namespace flag: $flag")
                    mountMasterOption = flag
                    return flag
                }
            } catch (_: Exception) {
            }
        }
        mountMasterOption = ""
        return ""
    }

    suspend fun execute(command: String, timeoutMs: Long = 60_000L): ShellResult = withContext(Dispatchers.IO) {
        val suBinary = getSuExecutable()
        val mmFlag = getMountMasterFlag(suBinary)

        val direct = buildList {
            add(suBinary)
            if (mmFlag.isNotBlank()) add(mmFlag)
            add("-c")
            add(command)
        }

        // Preferred path: su -c "<command>"
        try {
            return@withContext runProcess(direct, stdin = null, command = command, timeoutMs = timeoutMs)
        } catch (e: Exception) {
            Log.w(TAG, "Direct su -c failed, falling back to stdin piping", e)
        }

        // Fallback: open an interactive su and pipe the script in
        val interactive = buildList {
            add(suBinary)
            if (mmFlag.isNotBlank()) add(mmFlag)
        }
        try {
            runProcess(interactive, stdin = "$command\nexit\n", command = command, timeoutMs = timeoutMs)
        } catch (e: Exception) {
            Log.e(TAG, "Execution error on: $command", e)
            ShellResult(-1, "", e.message ?: "Execution error")
        }
    }

    /**
     * Runs the process with a watchdog that actually kills it.
     *
     * Coroutine cancellation cannot interrupt a blocking readText()/waitFor(), so a
     * withTimeoutOrNull wrapper returns a "timed out" result while the su process and its
     * reader threads stay wedged forever. Here the timeout destroys the process, which
     * unblocks both readers and lets the threads be reclaimed.
     */
    private suspend fun runProcess(
        cmdList: List<String>,
        stdin: String?,
        command: String,
        timeoutMs: Long
    ): ShellResult = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(cmdList).start()
        val timedOut = AtomicBoolean(false)

        val watchdog = scope.launch {
            delay(timeoutMs)
            if (process.isAlive) {
                timedOut.set(true)
                Log.w(TAG, "Timeout after ${timeoutMs}ms, killing: $command")
                runCatching { process.destroyForcibly() }
            }
        }

        // Drain both pipes concurrently. Reading them sequentially deadlocks as soon as
        // either buffer fills.
        val stdoutDeferred = async(Dispatchers.IO) {
            runCatching { process.inputStream.bufferedReader().use { it.readText().trim() } }
                .getOrDefault("")
        }
        val stderrDeferred = async(Dispatchers.IO) {
            runCatching { process.errorStream.bufferedReader().use { it.readText().trim() } }
                .getOrDefault("")
        }

        if (stdin != null) {
            runCatching {
                process.outputStream.bufferedWriter().use { writer ->
                    writer.write(stdin)
                    writer.flush()
                }
            }
        }

        val exitCode = try {
            process.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "waitFor failed for: $command", e)
            -1
        }

        watchdog.cancel()
        runCatching { if (process.isAlive) process.destroyForcibly() }

        val stdout = stdoutDeferred.await()
        val stderr = stderrDeferred.await()

        if (timedOut.get()) {
            ShellResult(-2, stdout, "Command timed out after ${timeoutMs}ms and was killed")
        } else {
            Log.d(TAG, "[$exitCode] $command${if (stderr.isNotBlank()) " | ERR: $stderr" else ""}")
            ShellResult(exitCode, stdout, stderr)
        }
    }

    suspend fun executeBatch(commands: List<String>, timeoutMs: Long = 180_000L): ShellResult =
        withContext(Dispatchers.IO) {
            execute(commands.joinToString("\n"), timeoutMs)
        }

    fun clearCache() {
        isRootedCache = null
        mountMasterOption = null
    }
}
