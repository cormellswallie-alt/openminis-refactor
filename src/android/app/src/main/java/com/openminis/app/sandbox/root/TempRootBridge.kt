package com.openminis.app.sandbox.root

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.openminis.app.capture.PacketCaptureManager
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Transport mechanism for an external user-managed temporary root channel.
 */
enum class BridgeKind {
    NONE,
    CUSTOM_SU_BINARY,
    UNIX_SOCKET,
}

/**
 * Persisted configuration for [TempRootBridge].
 */
data class TempRootBridgeConfig(
    val kind: BridgeKind = BridgeKind.NONE,
    val target: String = "",
    val label: String = "External Temp Root",
    val useMountMaster: Boolean = true,
    val abstractSocket: Boolean = false,
)

/**
 * Connects user-managed external temporary-root channels (a custom `su`/`ksud` binary path
 * or a local Unix domain socket daemon) into [ExternalTempRootRegistry] at priority 200 so
 * OpenMinis Root Sandbox can hot-takeover without restarting the app.
 */
object TempRootBridge {

    const val PROVIDER_ID = "external_temp_root"
    private const val BRIDGE_PRIORITY = 200
    private const val TAG = "TempRootBridge"

    private const val PREFS_NAME = "temp_root_bridge_prefs"
    private const val KEY_KIND = "bridge_kind"
    private const val KEY_TARGET = "bridge_target"
    private const val KEY_LABEL = "bridge_label"
    private const val KEY_USE_MOUNT_MASTER = "bridge_use_mount_master"
    private const val KEY_ABSTRACT_SOCKET = "bridge_abstract_socket"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeConfig = MutableStateFlow(TempRootBridgeConfig())
    val activeConfig: StateFlow<TempRootBridgeConfig> = _activeConfig.asStateFlow()

    /** Load the last saved [TempRootBridgeConfig] from SharedPreferences. */
    fun loadSaved(context: Context): TempRootBridgeConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val kindName = prefs.getString(KEY_KIND, BridgeKind.NONE.name).orEmpty()
        val kind = runCatching { BridgeKind.valueOf(kindName) }.getOrDefault(BridgeKind.NONE)
        val target = prefs.getString(KEY_TARGET, "").orEmpty()
        val label = prefs.getString(KEY_LABEL, "External Temp Root").orEmpty().ifBlank { "External Temp Root" }
        val useMountMaster = prefs.getBoolean(KEY_USE_MOUNT_MASTER, true)
        val abstractSocket = prefs.getBoolean(KEY_ABSTRACT_SOCKET, false)
        return TempRootBridgeConfig(
            kind = kind,
            target = target,
            label = label,
            useMountMaster = useMountMaster,
            abstractSocket = abstractSocket,
        )
    }

    /**
     * Register a custom `su` / `ksud` executable at priority 200, probe `uid=0`, and promote
     * [RootSandboxManager] to [SandboxRuntimeStatus.ACTIVE_ROOT]. Unregisters cleanly on failure.
     */
    suspend fun connectCustomSu(
        context: Context,
        binaryPath: String,
        label: String = "Temp Root (su)",
        useMountMaster: Boolean = true,
    ): Result<RootSandboxSnapshot> = withContext(Dispatchers.IO) {
        val cleanPath = binaryPath.trim()
        if (cleanPath.isEmpty() || !cleanPath.startsWith("/")) {
            return@withContext Result.failure(
                IllegalArgumentException("Binary path must be an absolute path (e.g. /data/local/tmp/su)"),
            )
        }
        val cleanLabel = label.trim().ifEmpty { "Temp Root (su)" }
        val provider = CustomSuBridgeProvider(
            binaryPath = cleanPath,
            displayName = cleanLabel,
            preferMountMaster = useMountMaster,
        )

        val probe = provider.probe()
        if (!probe.available || probe.uid != 0) {
            val err = probe.error?.takeIf { it.isNotBlank() }
                ?: "Probe failed: $cleanPath did not return uid=0"
            AppLogger.warning(TAG, "Custom su probe failed for $cleanPath: $err")
            return@withContext Result.failure(IllegalStateException(err))
        }

        val appCtx = context.applicationContext
        ExternalTempRootRegistry.register(provider)
        val snapshot = RootSandboxManager.refresh(appCtx)
        if (snapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT && snapshot.providerId == PROVIDER_ID) {
            val config = TempRootBridgeConfig(
                kind = BridgeKind.CUSTOM_SU_BINARY,
                target = cleanPath,
                label = cleanLabel,
                useMountMaster = useMountMaster,
                abstractSocket = false,
            )
            saveConfig(appCtx, config)
            _activeConfig.value = config
            AppLogger.info(TAG, "Connected custom su bridge: path=$cleanPath mm=$useMountMaster")
            Result.success(snapshot)
        } else {
            ExternalTempRootRegistry.unregister(PROVIDER_ID)
            RootSandboxManager.refresh(appCtx)
            val err = snapshot.lastError ?: "RootSandboxManager did not activate $PROVIDER_ID"
            Result.failure(IllegalStateException(err))
        }
    }

    /**
     * Register a local Unix domain socket root daemon at priority 200, probe `uid=0`, and promote
     * [RootSandboxManager] to [SandboxRuntimeStatus.ACTIVE_ROOT]. Unregisters cleanly on failure.
     */
    suspend fun connectUnixSocket(
        context: Context,
        socketAddress: String,
        abstractNamespace: Boolean = false,
        label: String = "Temp Root (Socket)",
    ): Result<RootSandboxSnapshot> = withContext(Dispatchers.IO) {
        val rawAddr = socketAddress.trim()
        val cleanAddr = if (abstractNamespace) rawAddr.removePrefix("@") else rawAddr
        if (cleanAddr.isEmpty()) {
            return@withContext Result.failure(
                IllegalArgumentException("Socket address must not be empty"),
            )
        }
        if (!abstractNamespace && !cleanAddr.startsWith("/")) {
            return@withContext Result.failure(
                IllegalArgumentException("Filesystem Unix socket path must start with '/'"),
            )
        }
        val cleanLabel = label.trim().ifEmpty { "Temp Root (Socket)" }
        val provider = UnixSocketRootProvider(
            socketAddress = cleanAddr,
            abstractNamespace = abstractNamespace,
            displayName = cleanLabel,
        )

        val probe = provider.probe()
        if (!probe.available || probe.uid != 0) {
            val err = probe.error?.takeIf { it.isNotBlank() }
                ?: "Socket probe failed: $cleanAddr did not return uid=0"
            AppLogger.warning(TAG, "Unix socket probe failed for $cleanAddr (abstract=$abstractNamespace): $err")
            return@withContext Result.failure(IllegalStateException(err))
        }

        val appCtx = context.applicationContext
        ExternalTempRootRegistry.register(provider)
        val snapshot = RootSandboxManager.refresh(appCtx)
        if (snapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT && snapshot.providerId == PROVIDER_ID) {
            val config = TempRootBridgeConfig(
                kind = BridgeKind.UNIX_SOCKET,
                target = cleanAddr,
                label = cleanLabel,
                useMountMaster = false,
                abstractSocket = abstractNamespace,
            )
            saveConfig(appCtx, config)
            _activeConfig.value = config
            AppLogger.info(TAG, "Connected Unix socket bridge: addr=$cleanAddr abstract=$abstractNamespace")
            Result.success(snapshot)
        } else {
            ExternalTempRootRegistry.unregister(PROVIDER_ID)
            RootSandboxManager.refresh(appCtx)
            val err = snapshot.lastError ?: "RootSandboxManager did not activate $PROVIDER_ID"
            Result.failure(IllegalStateException(err))
        }
    }

    /**
     * Safely tear down active packet captures, unregister the external temp-root provider,
     * clear saved bridge settings, and refresh [RootSandboxManager] so OpenMinis falls back
     * to Standard PRoot (or permanent `su` if present).
     */
    suspend fun disconnect(context: Context): RootSandboxSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        runCatching { PacketCaptureManager.stopAll() }
            .onFailure { AppLogger.warning(TAG, "PacketCaptureManager.stopAll() warning: ${it.message}") }
        ExternalTempRootRegistry.unregister(PROVIDER_ID)
        clearSavedConfig(appCtx)
        _activeConfig.value = TempRootBridgeConfig()
        AppLogger.info(TAG, "Disconnected external temp-root bridge; refreshing sandbox")
        RootSandboxManager.refresh(appCtx)
    }

    /**
     * Non-blocking startup restore. If the user previously connected a temporary root bridge,
     * silently probes and re-attaches it; safely ignores failure (e.g. after a reboot clears
     * RAM-only temporary root).
     */
    fun restoreIfSaved(context: Context) {
        val appCtx = context.applicationContext
        scope.launch {
            val saved = loadSaved(appCtx)
            if (saved.kind == BridgeKind.NONE || saved.target.isBlank()) return@launch
            val result = when (saved.kind) {
                BridgeKind.CUSTOM_SU_BINARY -> connectCustomSu(
                    context = appCtx,
                    binaryPath = saved.target,
                    label = saved.label,
                    useMountMaster = saved.useMountMaster,
                )
                BridgeKind.UNIX_SOCKET -> connectUnixSocket(
                    context = appCtx,
                    socketAddress = saved.target,
                    abstractNamespace = saved.abstractSocket,
                    label = saved.label,
                )
                BridgeKind.NONE -> return@launch
            }
            result.onFailure { err ->
                AppLogger.info(
                    TAG,
                    "Saved temp-root bridge (${saved.kind}:${saved.target}) unavailable on startup: ${err.message}",
                )
                _activeConfig.value = TempRootBridgeConfig()
            }
        }
    }

    private fun saveConfig(context: Context, config: TempRootBridgeConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_KIND, config.kind.name)
            .putString(KEY_TARGET, config.target)
            .putString(KEY_LABEL, config.label)
            .putBoolean(KEY_USE_MOUNT_MASTER, config.useMountMaster)
            .putBoolean(KEY_ABSTRACT_SOCKET, config.abstractSocket)
            .apply()
    }

    private fun clearSavedConfig(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    /**
     * Priority-200 [RootProvider] backed by a user-specified `su` or `ksud` binary path.
     */
    private class CustomSuBridgeProvider(
        private val binaryPath: String,
        override val displayName: String,
        private val preferMountMaster: Boolean,
    ) : RootProvider {
        override val id: String = PROVIDER_ID
        override val priority: Int = BRIDGE_PRIORITY

        @Volatile
        private var effectiveMountMaster: Boolean = preferMountMaster

        override fun probe(): RootProbeResult {
            var useMm = preferMountMaster
            var result = if (useMm) {
                runProcessWithTimeout(
                    command = listOf(binaryPath, "-mm", "-c", PROBE_CMD),
                    timeoutMs = PROBE_TIMEOUT_MS,
                )
            } else {
                runProcessWithTimeout(
                    command = listOf(binaryPath, "-c", PROBE_CMD),
                    timeoutMs = PROBE_TIMEOUT_MS,
                )
            }

            if (useMm && (!result.ok || !isUidZero(result.stdout))) {
                val fallback = runProcessWithTimeout(
                    command = listOf(binaryPath, "-c", PROBE_CMD),
                    timeoutMs = PROBE_TIMEOUT_MS,
                )
                if (fallback.ok && isUidZero(fallback.stdout)) {
                    result = fallback
                    useMm = false
                }
            }

            if (!result.ok || !isUidZero(result.stdout)) {
                val err = result.combinedOutput.trim().ifEmpty {
                    "$binaryPath exited with code ${result.exitCode}"
                }
                return RootProbeResult(
                    available = false,
                    uid = -1,
                    suPath = binaryPath,
                    error = err,
                )
            }

            effectiveMountMaster = useMm
            val ctx = extractSelinuxContext(result.stdout)
            return RootProbeResult(
                available = true,
                uid = 0,
                suPath = binaryPath,
                selinuxContext = ctx,
                backendLabel = displayName,
            )
        }

        override fun buildRootCommand(
            shellScript: String,
            globalMountNamespace: Boolean,
        ): List<String> = if (globalMountNamespace && effectiveMountMaster) {
            listOf(binaryPath, "-mm", "-c", shellScript)
        } else {
            listOf(binaryPath, "-c", shellScript)
        }

        override fun exec(
            shellScript: String,
            timeoutMs: Long,
            globalMountNamespace: Boolean,
        ): RootExecResult = runProcessWithTimeout(
            command = buildRootCommand(shellScript, globalMountNamespace),
            timeoutMs = timeoutMs,
        )

        companion object {
            private const val PROBE_CMD = "id"
            private const val PROBE_TIMEOUT_MS = 5_000L
        }
    }

    /**
     * Priority-200 [RootProvider] communicating with a user-managed local Unix domain
     * socket daemon via [LocalSocket].
     */
    private class UnixSocketRootProvider(
        private val socketAddress: String,
        private val abstractNamespace: Boolean,
        override val displayName: String,
    ) : RootProvider {
        override val id: String = PROVIDER_ID
        override val priority: Int = BRIDGE_PRIORITY

        override fun probe(): RootProbeResult {
            val res = exec("id", timeoutMs = 5_000L, globalMountNamespace = true)
            if (!res.ok || !isUidZero(res.stdout)) {
                val err = res.combinedOutput.trim().ifEmpty {
                    "Unix socket '$socketAddress' returned exit=${res.exitCode} without uid=0"
                }
                return RootProbeResult(
                    available = false,
                    uid = -1,
                    suPath = formatTarget(),
                    error = err,
                )
            }
            return RootProbeResult(
                available = true,
                uid = 0,
                suPath = formatTarget(),
                selinuxContext = extractSelinuxContext(res.stdout),
                backendLabel = displayName,
            )
        }

        override fun buildRootCommand(
            shellScript: String,
            globalMountNamespace: Boolean,
        ): List<String> {
            // Local Unix sockets communicate over IPC rather than spawning a direct child executable.
            return emptyList()
        }

        override fun exec(
            shellScript: String,
            timeoutMs: Long,
            globalMountNamespace: Boolean,
        ): RootExecResult {
            val socket = LocalSocket()
            return try {
                val ns = if (abstractNamespace) {
                    LocalSocketAddress.Namespace.ABSTRACT
                } else {
                    LocalSocketAddress.Namespace.FILESYSTEM
                }
                val timeout = timeoutMs.coerceIn(500L, 60_000L).toInt()
                socket.connect(LocalSocketAddress(socketAddress, ns))
                socket.soTimeout = timeout

                val payload = buildString {
                    append(shellScript)
                    if (!shellScript.endsWith('\n')) append('\n')
                    append("printf '\\n")
                    append(EXIT_MARKER)
                    append("%d\\n' \$?\n")
                    append("exit\n")
                }

                val out = socket.outputStream
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { socket.shutdownOutput() }

                val rawOutput = readBounded(socket.inputStream, MAX_RESPONSE_BYTES)
                parseSocketResponse(rawOutput)
            } catch (t: Throwable) {
                RootExecResult(
                    exitCode = 127,
                    stdout = "",
                    stderr = "LocalSocket($socketAddress) error: ${t.message ?: t.javaClass.simpleName}",
                )
            } finally {
                runCatching { socket.close() }
            }
        }

        private fun formatTarget(): String =
            if (abstractNamespace) "unix:@$socketAddress" else "unix:$socketAddress"

        private fun readBounded(stream: java.io.InputStream, maxBytes: Int): String {
            val sink = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n < 0) break
                if (n > 0) {
                    sink.write(buf, 0, n)
                    total += n
                }
            }
            return sink.toString(Charsets.UTF_8.name())
        }

        private fun parseSocketResponse(raw: String): RootExecResult {
            val markerIdx = raw.lastIndexOf(EXIT_MARKER)
            if (markerIdx >= 0) {
                val stdout = raw.substring(0, markerIdx).trimEnd('\n')
                val tail = raw.substring(markerIdx + EXIT_MARKER.length).trim()
                val exitCode = tail.lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: 0
                return RootExecResult(exitCode = exitCode, stdout = stdout, stderr = "")
            }
            return RootExecResult(exitCode = 0, stdout = raw, stderr = "")
        }

        companion object {
            private const val EXIT_MARKER = "__OPENMINIS_SOCKET_EXIT__:"
            private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        }
    }
}
