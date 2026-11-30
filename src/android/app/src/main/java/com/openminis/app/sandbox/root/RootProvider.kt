package com.openminis.app.sandbox.root

import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Result of executing a shell command via a [RootProvider].
 */
data class RootExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    val ok: Boolean get() = exitCode == 0

    val combinedOutput: String
        get() = when {
            stderr.isEmpty() -> stdout
            stdout.isEmpty() -> stderr
            else -> "${stdout.trimEnd('\n')}\n$stderr"
        }
}

/**
 * Result of probing a [RootProvider] for live `uid=0` privileges.
 */
data class RootProbeResult(
    val available: Boolean,
    val uid: Int = -1,
    val suPath: String? = null,
    val selinuxContext: String = "",
    val backendLabel: String = "",
    val error: String? = null,
)

/**
 * Pluggable root privilege backend (e.g., Magisk/KernelSU/APatch `su`, Sui,
 * or a runtime-registered temporary root provider).
 */
interface RootProvider {
    /** Stable machine-readable identifier (e.g. `"su_binary"`, `"sui"`). */
    val id: String

    /** Human-readable backend name shown in UI/diagnostics. */
    val displayName: String

    /** Selection priority — higher value wins when multiple providers are active. */
    val priority: Int

    /** Synchronously probe whether this provider currently grants `uid=0`. */
    fun probe(): RootProbeResult

    /**
     * Build an argv vector suitable for [ProcessBuilder] / PTY spawn that runs
     * [shellScript] as `uid=0`. Returns an empty list if this provider cannot
     * launch direct child processes (e.g. binder-only IPC backends).
     */
    fun buildRootCommand(shellScript: String, globalMountNamespace: Boolean = true): List<String>

    /** Execute [shellScript] as `uid=0` with a wall-clock [timeoutMs] limit. */
    fun exec(
        shellScript: String,
        timeoutMs: Long = 15_000L,
        globalMountNamespace: Boolean = true,
    ): RootExecResult
}

/**
 * Thread-safe runtime registry for dynamic / temporary root providers
 * (Feature #2: Temporary Root). Registered providers are evaluated alongside
 * built-in providers by [RootSandboxManager.refresh] in priority order.
 */
object ExternalTempRootRegistry {
    private val registered = ConcurrentHashMap<String, RootProvider>()

    fun register(provider: RootProvider) {
        registered[provider.id] = provider
    }

    fun unregister(id: String) {
        registered.remove(id)
    }

    fun providers(): List<RootProvider> = registered.values.toList()
}

/**
 * Standard `su` binary provider supporting Magisk, KernelSU, SukiSU, APatch,
 * and generic `su` implementations.
 */
class SuBinaryRootProvider : RootProvider {
    override val id: String = "su_binary"
    override val displayName: String = "su (Root)"
    override val priority: Int = 100

    @Volatile
    private var cachedSuPath: String? = null

    @Volatile
    private var supportsMountMaster: Boolean = true

    override fun probe(): RootProbeResult {
        val candidates = discoverCandidateSuPaths()
        var lastError: String? = null

        for (candidate in candidates) {
            val probeScript = PROBE_SCRIPT
            // Prefer mount-master (-mm) so root operations see the global Android mount namespace.
            var useMountMaster = true
            var result = runProcessWithTimeout(
                command = listOf(candidate, "-mm", "-c", probeScript),
                timeoutMs = PROBE_TIMEOUT_MS,
            )

            if (!result.ok || !isUidZero(result.stdout)) {
                val fallback = runProcessWithTimeout(
                    command = listOf(candidate, "-c", probeScript),
                    timeoutMs = PROBE_TIMEOUT_MS,
                )
                if (fallback.ok && isUidZero(fallback.stdout)) {
                    result = fallback
                    useMountMaster = false
                } else {
                    lastError = fallback.combinedOutput.trim().ifEmpty {
                        result.combinedOutput.trim().ifEmpty {
                            "$candidate exited with code ${fallback.exitCode}"
                        }
                    }
                    continue
                }
            }

            if (isUidZero(result.stdout)) {
                cachedSuPath = candidate
                supportsMountMaster = useMountMaster
                val selinuxContext = extractSelinuxContext(result.stdout)
                val flavor = detectFlavor(candidate, result.stdout)
                AppLogger.info(
                    TAG,
                    "Root probe succeeded: path=$candidate mm=$useMountMaster flavor=$flavor ctx=$selinuxContext",
                )
                return RootProbeResult(
                    available = true,
                    uid = 0,
                    suPath = candidate,
                    selinuxContext = selinuxContext,
                    backendLabel = flavor,
                )
            }
        }

        return RootProbeResult(
            available = false,
            uid = -1,
            suPath = null,
            error = lastError ?: "No working su binary found",
        )
    }

    override fun buildRootCommand(shellScript: String, globalMountNamespace: Boolean): List<String> {
        val su = cachedSuPath ?: discoverCandidateSuPaths().firstOrNull() ?: "su"
        return if (globalMountNamespace && supportsMountMaster) {
            listOf(su, "-mm", "-c", shellScript)
        } else {
            listOf(su, "-c", shellScript)
        }
    }

    override fun exec(
        shellScript: String,
        timeoutMs: Long,
        globalMountNamespace: Boolean,
    ): RootExecResult {
        val cmd = buildRootCommand(shellScript, globalMountNamespace)
        return runProcessWithTimeout(cmd, timeoutMs)
    }

    private fun discoverCandidateSuPaths(): List<String> {
        val seen = LinkedHashSet<String>()
        val existing = mutableListOf<String>()

        fun consider(path: String) {
            if (!seen.add(path)) return
            val f = File(path)
            if (f.exists() && !f.isDirectory) {
                existing.add(path)
            }
        }

        for (path in STANDARD_SU_PATHS) {
            consider(path)
        }

        val envPath = System.getenv("PATH").orEmpty()
        if (envPath.isNotEmpty()) {
            for (dir in envPath.split(':')) {
                if (dir.isBlank()) continue
                val normalized = dir.trimEnd('/')
                consider("$normalized/su")
            }
        }

        // Always keep bare "su" as last resort in case stat() is restricted by SELinux/hide.
        if (existing.isEmpty()) {
            existing.add("su")
        } else if ("su" !in seen) {
            existing.add("su")
        }
        return existing
    }

    private fun detectFlavor(suPath: String, probeOutput: String): String {
        val markerIdx = probeOutput.indexOf(FLAVOR_MARKER)
        val flavorSection = if (markerIdx >= 0) {
            probeOutput.substring(markerIdx + FLAVOR_MARKER.length)
        } else {
            ""
        }

        val lines = flavorSection.lineSequence().map { it.trim().lowercase() }.toSet()
        if ("ksu" in lines) return "KernelSU"
        if ("apatch" in lines) return "APatch"
        if ("magisk" in lines) return "Magisk"

        // Fallback to `su -v` inspection.
        val ver = runProcessWithTimeout(listOf(suPath, "-v"), timeoutMs = 2_000L)
        val verText = ver.combinedOutput.trim()
        return when {
            verText.contains("KernelSU", ignoreCase = true) ||
                verText.contains("KSU", ignoreCase = true) -> "KernelSU"
            verText.contains("SukiSU", ignoreCase = true) -> "SukiSU"
            verText.contains("APatch", ignoreCase = true) -> "APatch"
            verText.contains("MAGISK", ignoreCase = true) -> "Magisk"
            verText.isNotEmpty() && ver.ok -> "su ($verText)"
            else -> "Generic su"
        }
    }

    companion object {
        private const val TAG = "SuBinaryRootProvider"
        private const val PROBE_TIMEOUT_MS = 5_000L
        private const val FLAVOR_MARKER = "---MINIS-ROOT-FLAVOR---"

        private val STANDARD_SU_PATHS = listOf(
            "/debug_ramdisk/su",
            "/sbin/su",
            "/su/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/vendor/bin/su",
        )

        private val PROBE_SCRIPT = buildString {
            append("id; getenforce 2>/dev/null || true; ")
            append("echo '").append(FLAVOR_MARKER).append("'; ")
            append("[ -d /data/adb/ksu ] && echo ksu; ")
            append("[ -d /data/adb/ap ] && echo apatch; ")
            append("[ -d /data/adb/magisk ] && echo magisk; ")
            append("true")
        }
    }
}

/**
 * Root provider backed by Sui (root-mode Shizuku Zygisk module) via [ShizukuManager].
 */
class SuiRootProvider : RootProvider {
    override val id: String = "sui"
    override val displayName: String = "Sui (Root)"
    override val priority: Int = 80

    override fun probe(): RootProbeResult {
        if (!ShizukuManager.isReady()) {
            return RootProbeResult(
                available = false,
                error = "Shizuku/Sui is not ready (state=${ShizukuManager.snapshot.value.state})",
            )
        }
        if (!ShizukuManager.isSui()) {
            return RootProbeResult(
                available = false,
                error = "Active Shizuku binder is not Sui",
            )
        }

        val res = try {
            ShizukuManager.runProcess(
                argv = arrayOf("sh", "-c", "id"),
                timeoutMs = 5_000L,
            )
        } catch (t: Throwable) {
            return RootProbeResult(
                available = false,
                error = "Sui probe failed: ${t.message}",
            )
        }

        if (res.exitCode != 0 || !isUidZero(res.stdout)) {
            return RootProbeResult(
                available = false,
                error = res.combined.trim().ifEmpty { "Sui id did not return uid=0 (exit=${res.exitCode})" },
            )
        }

        val ctx = extractSelinuxContext(res.stdout)
        AppLogger.info(TAG, "Sui root probe succeeded: uid=0 ctx=$ctx")
        return RootProbeResult(
            available = true,
            uid = 0,
            suPath = "sui",
            selinuxContext = ctx,
            backendLabel = "Sui (Root)",
        )
    }

    override fun buildRootCommand(shellScript: String, globalMountNamespace: Boolean): List<String> {
        // Sui executes via binder IPC rather than a local spawnable executable.
        return emptyList()
    }

    override fun exec(
        shellScript: String,
        timeoutMs: Long,
        globalMountNamespace: Boolean,
    ): RootExecResult {
        if (!ShizukuManager.isReady() || !ShizukuManager.isSui()) {
            return RootExecResult(
                exitCode = 126,
                stdout = "",
                stderr = "Sui root provider is not ready",
            )
        }
        return try {
            val r = ShizukuManager.runProcess(
                argv = arrayOf("sh", "-c", shellScript),
                timeoutMs = timeoutMs,
            )
            RootExecResult(exitCode = r.exitCode, stdout = r.stdout, stderr = r.stderr)
        } catch (t: Throwable) {
            RootExecResult(
                exitCode = 1,
                stdout = "",
                stderr = "Sui exec failed: ${t.message}",
            )
        }
    }

    companion object {
        private const val TAG = "SuiRootProvider"
    }
}

private val UID_ZERO_REGEX = Regex("""\buid=0\b""")
private val SELINUX_CONTEXT_REGEX = Regex("""context=([^\s]+)""")

internal fun isUidZero(idOutput: String): Boolean = UID_ZERO_REGEX.containsMatchIn(idOutput)

internal fun extractSelinuxContext(idOutput: String): String =
    SELINUX_CONTEXT_REGEX.find(idOutput)?.groupValues?.getOrNull(1).orEmpty()

/**
 * Execute a local command with concurrent stdout/stderr draining and a hard wall-clock timeout.
 */
internal fun runProcessWithTimeout(
    command: List<String>,
    timeoutMs: Long,
    stdinBytes: ByteArray? = null,
): RootExecResult {
    if (command.isEmpty()) {
        return RootExecResult(exitCode = 126, stdout = "", stderr = "Empty root command")
    }
    var process: Process? = null
    return try {
        process = ProcessBuilder(command).start()

        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()

        val outThread = startDrainThread("root-exec-stdout", process.inputStream, stdoutBuf)
        val errThread = startDrainThread("root-exec-stderr", process.errorStream, stderrBuf)

        if (stdinBytes != null) {
            runCatching {
                process.outputStream.use { os ->
                    os.write(stdinBytes)
                    os.flush()
                }
            }
        } else {
            runCatching { process.outputStream.close() }
        }

        val safeTimeout = timeoutMs.coerceAtLeast(100L)
        val finished = process.waitFor(safeTimeout, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(500L, TimeUnit.MILLISECONDS)
        }

        outThread.join(1_000L)
        errThread.join(1_000L)

        val stdout = stdoutBuf.toString(Charsets.UTF_8.name())
        val stderr = stderrBuf.toString(Charsets.UTF_8.name())
        if (!finished) {
            val timeoutMsg = "Command timed out after ${safeTimeout}ms"
            val fullErr = if (stderr.isBlank()) timeoutMsg else "${stderr.trimEnd('\n')}\n$timeoutMsg"
            RootExecResult(exitCode = 124, stdout = stdout, stderr = fullErr)
        } else {
            RootExecResult(exitCode = process.exitValue(), stdout = stdout, stderr = stderr)
        }
    } catch (t: Throwable) {
        runCatching { process?.destroyForcibly() }
        RootExecResult(
            exitCode = 127,
            stdout = "",
            stderr = t.message ?: t.javaClass.simpleName,
        )
    }
}

private fun startDrainThread(
    name: String,
    stream: InputStream,
    sink: ByteArrayOutputStream,
): Thread = Thread({
    try {
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (n > 0) sink.write(buf, 0, n)
        }
    } catch (_: Throwable) {
        // Stream closed on process termination.
    }
}, name).apply {
    isDaemon = true
    start()
}
