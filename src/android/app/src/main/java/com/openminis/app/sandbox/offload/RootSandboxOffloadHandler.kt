package com.openminis.app.sandbox.offload

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import com.openminis.app.sandbox.root.RootChrootEngine
import com.openminis.app.sandbox.root.RootFileBridge
import com.openminis.app.sandbox.root.RootSandboxManager
import com.openminis.app.sandbox.root.RootSandboxSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * `android-root-cli` — Native offload CLI exposing Root Sandbox status,
 * Android host-namespace execution, partition remounting, mount table
 * inspection, and live root re-probing.
 *
 * Subcommands:
 *   status              Print current Root Sandbox snapshot as JSON envelope
 *   host-exec <cmd...>  Run a command in the real Android host mount namespace as uid=0
 *   remount-rw [path]   Remount a partition (default /system) read-write
 *   mounts [filter]     Inspect /proc/mounts (supports --format json and --filter)
 *   refresh             Re-probe all root providers and return updated snapshot
 */
class RootSandboxOffloadHandler(
    private val context: Context? = null,
) : NativeOffloadHandler {

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val argv = request.argv.drop(1)
        if (argv.isEmpty() || argv[0] == "--help" || argv[0] == "-h" || argv[0] == "help") {
            return NativeOffloadResult(0, HELP)
        }

        val sub = argv[0]
        val rest = argv.drop(1)

        return try {
            when (sub) {
                "status" -> handleStatus(OffloadArgs(rest))
                "refresh" -> handleRefresh(OffloadArgs(rest))
                "host-exec" -> handleHostExec(rest)
                "remount-rw" -> handleRemountRw(rest)
                "mounts" -> handleMounts(OffloadArgs(rest))
                else -> NativeOffloadResult(
                    2,
                    "android-root-cli: unknown subcommand '$sub'\n$HELP",
                )
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "subcommand=$sub failed: ${t.message}")
            errEnvelope("OPERATION_FAILED", t.message ?: "unknown error", OffloadArgs(rest))
        }
    }

    private fun handleStatus(args: OffloadArgs): NativeOffloadResult {
        val snap = RootSandboxManager.probeSyncIfUnchecked(context)
        return okEnvelope(snapshotToJson(snap), args)
    }

    private fun handleRefresh(args: OffloadArgs): NativeOffloadResult {
        val snap = RootSandboxManager.refreshSync(context)
        return okEnvelope(snapshotToJson(snap), args)
    }

    private fun handleHostExec(rest: List<String>): NativeOffloadResult {
        if (rest.isEmpty()) {
            return NativeOffloadResult(
                2,
                "Usage: android-root-cli host-exec [--timeout-ms N] <cmd...>\n",
            )
        }

        var timeoutMs = 30_000L
        var cmdStart = 0
        if (rest[0] == "--timeout-ms" && rest.size >= 2) {
            timeoutMs = rest[1].toLongOrNull()?.coerceIn(1_000L, 300_000L) ?: 30_000L
            cmdStart = 2
        } else if (rest[0].startsWith("--timeout-ms=")) {
            timeoutMs = rest[0].substringAfter('=').toLongOrNull()
                ?.coerceIn(1_000L, 300_000L) ?: 30_000L
            cmdStart = 1
        }

        val cmdArgs = rest.drop(cmdStart)
        if (cmdArgs.isEmpty()) {
            return NativeOffloadResult(
                2,
                "Usage: android-root-cli host-exec [--timeout-ms N] <cmd...>\n",
            )
        }

        if (!RootSandboxManager.isRootActive) {
            val snap = RootSandboxManager.probeSyncIfUnchecked(context)
            if (!RootSandboxManager.isRootActive) {
                return NativeOffloadResult(
                    126,
                    "android-root-cli: root sandbox is not active (status=${snap.status}). " +
                        "Run `android-root-cli refresh` after granting root access.\n",
                )
            }
        }

        // Single argument is treated as a raw shell expression (supports pipes/redirects);
        // multiple arguments are POSIX-quoted and joined to preserve boundaries safely.
        val shellScript = if (cmdArgs.size == 1) {
            cmdArgs[0]
        } else {
            cmdArgs.joinToString(" ") { RootChrootEngine.shellQuote(it) }
        }

        val res = RootSandboxManager.execRoot(
            shellScript = shellScript,
            timeoutMs = timeoutMs,
            globalMountNamespace = true,
        )
        val out = res.combinedOutput
        val formatted = if (out.isEmpty() || out.endsWith('\n')) out else "$out\n"
        return NativeOffloadResult(res.exitCode, formatted)
    }

    private fun handleRemountRw(rest: List<String>): NativeOffloadResult {
        val args = OffloadArgs(rest)
        val target = args.positional.firstOrNull()?.takeIf { it.isNotBlank() } ?: "/system"

        if (!RootSandboxManager.isRootActive) {
            RootSandboxManager.probeSyncIfUnchecked(context)
            if (!RootSandboxManager.isRootActive) {
                return errEnvelope(
                    "ROOT_NOT_ACTIVE",
                    "Root sandbox is not active; cannot remount $target.",
                    args,
                )
            }
        }

        val res = RootFileBridge.remountReadWrite(target)
        val out = res.combinedOutput.trim()
        if (args.get("format") == "json" || args.hasFlag("compact", "quiet", "q")) {
            return if (res.ok) {
                okEnvelope(
                    JSONObject()
                        .put("target", target)
                        .put("remounted", true)
                        .put("message", out),
                    args,
                )
            } else {
                errEnvelope("REMOUNT_FAILED", out.ifEmpty { "exitCode=${res.exitCode}" }, args)
            }
        }
        val text = if (out.isEmpty()) "" else "$out\n"
        return NativeOffloadResult(res.exitCode, text)
    }

    private fun handleMounts(args: OffloadArgs): NativeOffloadResult {
        val filter = args.get("filter") ?: args.positional.firstOrNull()
        val rawMounts = if (RootSandboxManager.isRootActive) {
            val res = RootSandboxManager.execRoot(
                shellScript = "cat /proc/mounts",
                timeoutMs = 5_000L,
                globalMountNamespace = true,
            )
            if (!res.ok) {
                return errEnvelope(
                    "OPERATION_FAILED",
                    res.combinedOutput.trim().ifEmpty { "Failed to read /proc/mounts" },
                    args,
                )
            }
            res.stdout
        } else {
            runCatching { File("/proc/mounts").readText() }.getOrElse {
                return errEnvelope("OPERATION_FAILED", "Failed to read /proc/mounts: ${it.message}", args)
            }
        }

        val lines = rawMounts.lineSequence()
            .filter { it.isNotBlank() }
            .filter { filter.isNullOrBlank() || it.contains(filter, ignoreCase = true) }
            .toList()

        if (args.get("format") == "json" || args.hasFlag("compact", "quiet", "q")) {
            val arr = JSONArray()
            for (line in lines) {
                val parts = line.split(' ')
                if (parts.size < 4) continue
                arr.put(
                    JSONObject()
                        .put("source", parts[0])
                        .put("target", parts[1])
                        .put("fstype", parts[2])
                        .put("options", parts[3]),
                )
            }
            return okEnvelope(arr, args)
        }

        val text = if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n")
        return NativeOffloadResult(0, text)
    }

    private fun snapshotToJson(snap: RootSandboxSnapshot): JSONObject = JSONObject()
        .put("status", snap.status.name)
        .put("active", snap.status.name == "ACTIVE_ROOT")
        .put("providerId", snap.providerId ?: JSONObject.NULL)
        .put("providerName", snap.providerName)
        .put("suPath", snap.suPath ?: JSONObject.NULL)
        .put("uid", snap.uid)
        .put("selinuxContext", snap.selinuxContext)
        .put("hostRootMounted", snap.hostRootMounted)
        .put("lastCheckedAtMs", snap.lastCheckedAtMs)
        .put("lastError", snap.lastError ?: JSONObject.NULL)

    private fun okEnvelope(data: Any, args: OffloadArgs): NativeOffloadResult {
        val body = JSONObject()
            .put("ok", true)
            .put("data", data)
            .toString(2)
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    private fun errEnvelope(code: String, message: String, args: OffloadArgs): NativeOffloadResult {
        val body = JSONObject()
            .put("ok", false)
            .put("error", code)
            .put("message", message)
            .toString(2)
        return NativeOffloadResult(1, OffloadOutput.formatBody(body, args) + "\n")
    }

    companion object {
        const val NAME = "android-root-cli"
        private const val TAG = "RootSandboxOffloadHandler"

        private val HELP = """
            |android-root-cli — OpenMinis Root Sandbox host bridge
            |
            |Usage:
            |  android-root-cli status [--compact|-q]
            |  android-root-cli refresh [--compact|-q]
            |  android-root-cli host-exec [--timeout-ms N] <cmd...>
            |  android-root-cli remount-rw [path] [--format json]
            |  android-root-cli mounts [filter] [--filter SUBSTR] [--format json]
            |
        """.trimMargin()
    }
}
