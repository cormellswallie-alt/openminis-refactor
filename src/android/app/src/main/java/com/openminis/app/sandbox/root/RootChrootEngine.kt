package com.openminis.app.sandbox.root

import android.content.Context
import com.openminis.app.BuildConfig
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.NativeOffloadServer
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.sandbox.RootfsManager
import java.io.File

/**
 * Command and environment builder for executing Alpine Linux workloads inside a
 * real `uid=0` chroot with an isolated mount namespace (`CLONE_NEWNS` + `MS_SLAVE`)
 * and direct Android host bind mounts.
 *
 * Uses `<nativeLibDir>/libminis_root_exec.so` when available, with a POSIX shell
 * fallback (`unshare -m` + `mount --bind` + `chroot`) if the native launcher is
 * absent.
 */
object RootChrootEngine {
    private const val TAG = "RootChrootEngine"

    const val ROOT_EXEC_LIB_NAME = "libminis_root_exec.so"
    const val OFFLOAD_CLI_LIB_NAME = "libminis_offload_cli.so"
    const val GUEST_OFFLOAD_CLI_PATH = "/usr/local/bin/.minis-offload-cli"

    private const val DEFAULT_PATH =
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/opt/bin"
    private const val HELPER_MARKER = "openminis-root-helper"

    val ANDROID_HOST_BINDS: List<String> = listOf(
        "/system",
        "/vendor",
        "/product",
        "/system_ext",
        "/apex",
        "/odm",
        "/oem",
        "/data",
        "/sdcard",
        "/storage",
        "/mnt",
        "/metadata",
        "/linkerconfig",
        "/persist",
        "/efs",
    )

    /**
     * Build a [ProcessBuilder] that launches [guestArgs] inside the real root
     * Alpine chroot for [sessionId], or `null` if Root Sandbox is not active or
     * cannot spawn child processes.
     */
    fun buildProcessBuilder(
        context: Context,
        sessionId: String,
        sessionBindMounts: Map<String, String>,
        guestArgs: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        redirectErrorStream: Boolean = false,
        cwd: String = "/root",
    ): ProcessBuilder? {
        if (!RootSandboxManager.isRootActive) return null
        val rootfsManager = RootfsManager.getInstance(context)
        val rootfsDir = rootfsManager.rootfsDir
        val nativeLibDir = rootfsManager.nativeLibDir

        installRootHelpers(
            rootfsDir = rootfsDir,
            nativeLibDir = nativeLibDir.absolutePath,
            offloadSocketName = NativeOffloadServer.socketName,
            registeredHandlers = NativeOffloadServer.registeredHandlers,
        )

        val env = buildGuestEnvironment(
            sessionId = sessionId,
            extraEnv = extraEnv,
            interactive = false,
        )

        val script = buildLaunchScript(
            rootfsDir = rootfsDir,
            nativeLibDir = nativeLibDir,
            sessionBindMounts = sessionBindMounts,
            guestArgs = guestArgs,
            env = env,
            cwd = cwd,
        )

        val cmd = RootSandboxManager.buildRootProcessCommand(
            shellScript = script,
            globalMountNamespace = true,
        ) ?: return null

        return ProcessBuilder(cmd).apply {
            redirectErrorStream(redirectErrorStream)
        }
    }

    /**
     * Build an argv vector for [com.openminis.app.sandbox.TerminalSession] that
     * spawns an interactive login shell (`/bin/sh -l -i`) inside the real root
     * Alpine chroot with `TERM=xterm-256color`, or `null` if Root Sandbox is not
     * active.
     */
    fun buildInteractivePtyCommand(
        context: Context,
        sessionId: String?,
        sessionBindMounts: Map<String, String>,
    ): List<String>? {
        if (!RootSandboxManager.isRootActive) return null
        val rootfsManager = RootfsManager.getInstance(context)
        val rootfsDir = rootfsManager.rootfsDir
        val nativeLibDir = rootfsManager.nativeLibDir

        installRootHelpers(
            rootfsDir = rootfsDir,
            nativeLibDir = nativeLibDir.absolutePath,
            offloadSocketName = NativeOffloadServer.socketName,
            registeredHandlers = NativeOffloadServer.registeredHandlers,
        )

        val env = buildGuestEnvironment(
            sessionId = sessionId,
            extraEnv = mapOf("TERM" to "xterm-256color"),
            interactive = true,
        )

        val script = buildLaunchScript(
            rootfsDir = rootfsDir,
            nativeLibDir = nativeLibDir,
            sessionBindMounts = sessionBindMounts,
            guestArgs = listOf("/bin/sh", "-l", "-i"),
            env = env,
            cwd = "/root",
        )

        return RootSandboxManager.buildRootProcessCommand(
            shellScript = script,
            globalMountNamespace = true,
        )
    }

    /**
     * Install or refresh root helper commands and native-offload stubs inside
     * `<rootfsDir>/usr/local/bin/`.
     *
     * PRoot intercepts `execve("/usr/local/bin/<handler>")` before the kernel
     * executes the script, so writing stubs that delegate to
     * `/usr/local/bin/.minis-offload-cli` keeps PRoot mode 100% unaffected while
     * making every `android-*-cli` and `minis-*` offload work identically inside
     * Real Root Chroot.
     */
    fun installRootHelpers(
        rootfsDir: File,
        nativeLibDir: String,
        offloadSocketName: String,
        registeredHandlers: Set<String>,
    ) {
        val binDir = File(rootfsDir, "usr/local/bin").also { it.mkdirs() }
        // Ensure /host mountpoint exists inside rootfs.
        File(rootfsDir, "host").mkdirs()

        // Placeholder file for binding libminis_offload_cli.so inside chroot.
        val offloadCliBin = File(nativeLibDir, OFFLOAD_CLI_LIB_NAME)
        if (offloadCliBin.exists()) {
            val placeholder = File(binDir, ".minis-offload-cli")
            if (!placeholder.exists()) {
                runCatching {
                    placeholder.createNewFile()
                    placeholder.setExecutable(true, false)
                }
            }
        }

        writeScriptIfChanged(
            File(binDir, "host-exec"),
            """#!/bin/sh
            |# $HELPER_MARKER
            |exec android-root-cli host-exec "${'$'}@"
            |""".trimMargin(),
        )

        writeScriptIfChanged(
            File(binDir, "remount-rw"),
            """#!/bin/sh
            |# $HELPER_MARKER
            |exec android-root-cli remount-rw "${'$'}@"
            |""".trimMargin(),
        )

        val quotedSock = shellQuote(offloadSocketName.ifBlank { "native-offload" })
        val stubContent = """#!/bin/sh
            |# $HELPER_MARKER (native offload bridge; PRoot intercepts execve before this runs)
            |if [ -z "${'$'}{MINIS_OFFLOAD_SOCKET:-}" ]; then
            |    MINIS_OFFLOAD_SOCKET=$quotedSock
            |fi
            |export MINIS_OFFLOAD_SOCKET
            |if [ -x "$GUEST_OFFLOAD_CLI_PATH" ]; then
            |    exec "$GUEST_OFFLOAD_CLI_PATH" "${'$'}0" "${'$'}@"
            |fi
            |echo "minis-offload: $GUEST_OFFLOAD_CLI_PATH not available" >&2
            |exit 127
            |""".trimMargin()

        for (handler in registeredHandlers) {
            if (handler.isBlank() || '/' in handler) continue
            writeScriptIfChanged(File(binDir, handler), stubContent)
        }
    }

    /**
     * Pure JVM-testable POSIX single-quote shell escaper.
     */
    internal fun shellQuote(s: String): String =
        "'${s.replace("'", "'\"'\"'")}'"

    /**
     * Pure JVM-testable argument builder for `libminis_root_exec.so`.
     */
    internal fun buildRootExecArgs(
        rootExecBinary: String,
        rootfsDir: File,
        sessionBindMounts: Map<String, String>,
        guestArgs: List<String>,
        env: Map<String, String>,
        cwd: String = "/root",
        offloadCliHostPath: String? = null,
        hostBinds: List<String> = ANDROID_HOST_BINDS,
    ): List<String> = buildList {
        add(rootExecBinary)
        add("--rootfs"); add(rootfsDir.absolutePath)
        add("--cwd"); add(cwd)

        // Essential pseudo-filesystems + full Android root at /host.
        add("--rbind"); add("/dev:/dev")
        add("--bind"); add("/proc:/proc")
        add("--bind"); add("/sys:/sys")
        add("--bind"); add("/:/host")

        // Optional Android host partitions/trees bound directly at matching paths.
        for (dir in hostBinds) {
            add("--opt-rbind"); add("$dir:$dir")
        }

        // Native offload CLI client binary for android-*-cli inside chroot.
        if (!offloadCliHostPath.isNullOrBlank()) {
            add("--opt-bind"); add("$offloadCliHostPath:$GUEST_OFFLOAD_CLI_PATH")
        }

        // OpenMinis per-session, global, and user external folder mounts.
        for ((linuxPath, hostPath) in sessionBindMounts) {
            val flag = if (linuxPath.startsWith("/var/minis/mounts/")) "--opt-bind" else "--bind"
            add(flag); add("$hostPath:$linuxPath")
        }

        for ((k, v) in env) {
            if (k.isBlank() || '=' in k) continue
            add("--env"); add("$k=$v")
        }

        add("--")
        addAll(guestArgs)
    }

    /**
     * Pure-shell fallback script (`unshare -m` + `mount --bind` + `chroot`)
     * used when `libminis_root_exec.so` is not packaged in `nativeLibDir`.
     */
    internal fun buildShellFallbackScript(
        rootfsDir: File,
        sessionBindMounts: Map<String, String>,
        guestArgs: List<String>,
        env: Map<String, String>,
        cwd: String = "/root",
        offloadCliHostPath: String? = null,
        hostBinds: List<String> = ANDROID_HOST_BINDS,
    ): String {
        val rootfs = rootfsDir.absolutePath.trimEnd('/')
        val inner = buildString {
            append("set -e\n")
            append("ROOTFS=").append(shellQuote(rootfs)).append('\n')
            append("mount --make-rslave / 2>/dev/null || mount --make-rprivate / 2>/dev/null || true\n")
            append("bind_dir() { src=\"\$1\"; dst=\"\$ROOTFS\$2\"; rec=\"\$3\"; opt=\"\$4\"; ")
            append("if [ ! -e \"${'$'}src\" ]; then [ \"${'$'}opt\" = 1 ] && return 0; echo \"missing: ${'$'}src\" >&2; return 1; fi; ")
            append("if [ -d \"${'$'}src\" ]; then mkdir -p \"${'$'}dst\" 2>/dev/null || true; ")
            append("else mkdir -p \"${'$'}(dirname \"${'$'}dst\")\" 2>/dev/null || true; touch \"${'$'}dst\" 2>/dev/null || true; fi; ")
            append("if [ \"${'$'}rec\" = 1 ]; then ")
            append("mount --rbind \"${'$'}src\" \"${'$'}dst\" 2>/dev/null || mount -o bind \"${'$'}src\" \"${'$'}dst\" 2>/dev/null || [ \"${'$'}opt\" = 1 ]; ")
            append("else ")
            append("mount -o bind \"${'$'}src\" \"${'$'}dst\" 2>/dev/null || mount --bind \"${'$'}src\" \"${'$'}dst\" 2>/dev/null || [ \"${'$'}opt\" = 1 ]; ")
            append("fi; }\n")

            append("bind_dir /dev /dev 1 0\n")
            append("bind_dir /proc /proc 0 0\n")
            append("bind_dir /sys /sys 0 0\n")
            append("bind_dir / /host 0 0\n")

            for (dir in hostBinds) {
                append("bind_dir ").append(shellQuote(dir)).append(' ')
                    .append(shellQuote(dir)).append(" 1 1\n")
            }

            if (!offloadCliHostPath.isNullOrBlank()) {
                append("bind_dir ").append(shellQuote(offloadCliHostPath)).append(' ')
                    .append(shellQuote(GUEST_OFFLOAD_CLI_PATH)).append(" 0 1\n")
            }

            for ((linuxPath, hostPath) in sessionBindMounts) {
                val optFlag = if (linuxPath.startsWith("/var/minis/mounts/")) "1" else "0"
                append("bind_dir ").append(shellQuote(hostPath)).append(' ')
                    .append(shellQuote(linuxPath)).append(" 0 ").append(optFlag).append('\n')
            }

            for ((k, v) in env) {
                if (k.isBlank() || !VALID_ENV_KEY.matches(k)) continue
                append("export ").append(k).append('=').append(shellQuote(v)).append('\n')
            }

            val guestCmd = guestArgs.joinToString(" ") { shellQuote(it) }
            val chrootRunner = "cd ${shellQuote(cwd)} 2>/dev/null || cd /; exec $guestCmd"
            append("CHROOT_BIN=\"\"; ")
            append("for c in chroot /system/bin/chroot /sbin/chroot; do ")
            append("if command -v \"${'$'}c\" >/dev/null 2>&1; then CHROOT_BIN=\"${'$'}c\"; break; fi; done; ")
            append("if [ -n \"${'$'}CHROOT_BIN\" ]; then ")
            append("exec \"${'$'}CHROOT_BIN\" \"${'$'}ROOTFS\" /bin/sh -c ").append(shellQuote(chrootRunner)).append("; ")
            append("else exec toybox chroot \"${'$'}ROOTFS\" /bin/sh -c ").append(shellQuote(chrootRunner)).append("; fi\n")
        }

        return "if command -v unshare >/dev/null 2>&1; then " +
            "exec unshare -m sh -c ${shellQuote(inner)}; " +
            "else exec sh -c ${shellQuote(inner)}; fi"
    }

    private fun buildLaunchScript(
        rootfsDir: File,
        nativeLibDir: File,
        sessionBindMounts: Map<String, String>,
        guestArgs: List<String>,
        env: Map<String, String>,
        cwd: String,
    ): String {
        val rootExecFile = File(nativeLibDir, ROOT_EXEC_LIB_NAME)
        val offloadCliFile = File(nativeLibDir, OFFLOAD_CLI_LIB_NAME)
        val offloadCliPath = offloadCliFile.absolutePath.takeIf { offloadCliFile.exists() }

        return if (rootExecFile.exists()) {
            val argv = buildRootExecArgs(
                rootExecBinary = rootExecFile.absolutePath,
                rootfsDir = rootfsDir,
                sessionBindMounts = sessionBindMounts,
                guestArgs = guestArgs,
                env = env,
                cwd = cwd,
                offloadCliHostPath = offloadCliPath,
            )
            "exec " + argv.joinToString(" ") { shellQuote(it) }
        } else {
            AppLogger.warning(
                TAG,
                "$ROOT_EXEC_LIB_NAME not found in ${nativeLibDir.absolutePath}; using shell chroot fallback",
            )
            buildShellFallbackScript(
                rootfsDir = rootfsDir,
                sessionBindMounts = sessionBindMounts,
                guestArgs = guestArgs,
                env = env,
                cwd = cwd,
                offloadCliHostPath = offloadCliPath,
            )
        }
    }

    private fun buildGuestEnvironment(
        sessionId: String?,
        extraEnv: Map<String, String>,
        interactive: Boolean,
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["PATH"] = DEFAULT_PATH
        env["HOME"] = "/root"
        env["TERM"] = if (interactive) "xterm-256color" else "dumb"
        if (!interactive) {
            env["PS1"] = ""
        }
        env["TZ"] = PRootKernel.posixTz()
        env["MINIS_OFFLOAD_SOCKET"] = NativeOffloadServer.socketName
        env["MINIS_ROOT_SANDBOX"] = "1"
        if (BuildConfig.DEV_TOOLS) {
            env["MINIS_NOFF_DEBUG"] = "1"
        }
        if (!sessionId.isNullOrEmpty()) {
            env["MINIS_CHAT_SESSION_ID"] = sessionId
        }

        // Copy PRootKernel custom environment, stripping host-bionic / PRoot-only vars
        // that would break Alpine musl binaries inside the real chroot.
        for ((k, v) in PRootKernel.customEnvironment) {
            if (isDisallowedGuestEnvKey(k)) continue
            env[k] = v
        }
        for ((k, v) in extraEnv) {
            if (isDisallowedGuestEnvKey(k)) continue
            env[k] = v
        }
        if (interactive && env["TERM"].isNullOrBlank()) {
            env["TERM"] = "xterm-256color"
        }
        return env
    }

    private fun isDisallowedGuestEnvKey(key: String): Boolean =
        key == "LD_LIBRARY_PATH" ||
            key == "LD_PRELOAD" ||
            key.startsWith("PROOT_")

    private fun writeScriptIfChanged(target: File, content: String) {
        try {
            val current = if (target.exists()) runCatching { target.readText() }.getOrNull() else null
            if (current != content) {
                target.writeText(content)
            }
            if (!target.canExecute()) {
                target.setExecutable(true, false)
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "writeScriptIfChanged(${target.absolutePath}) failed: ${t.message}")
        }
    }

    private val VALID_ENV_KEY = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
}
