package com.openminis.app.sandbox.root

import android.content.Context
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Active sandbox runtime mode detected by [RootSandboxManager].
 */
enum class SandboxRuntimeStatus {
    CHECKING,
    ACTIVE_ROOT,
    STANDARD_PROOT,
}

/**
 * Immutable snapshot of the root sandbox state for UI, tools, and diagnostics.
 */
data class RootSandboxSnapshot(
    val status: SandboxRuntimeStatus = SandboxRuntimeStatus.CHECKING,
    val providerId: String? = null,
    val providerName: String = "",
    val suPath: String? = null,
    val uid: Int = -1,
    val selinuxContext: String = "",
    val hostRootMounted: Boolean = false,
    val lastCheckedAtMs: Long = 0L,
    val lastError: String? = null,
)

/**
 * Central coordinator for Root Sandbox discovery, provider selection, and
 * privileged command execution.
 *
 * Automatically probes all registered providers (runtime temporary-root
 * providers from [ExternalTempRootRegistry] plus built-in [SuBinaryRootProvider]
 * and [SuiRootProvider]) in descending priority order and promotes the runtime
 * to [SandboxRuntimeStatus.ACTIVE_ROOT] as soon as any provider confirms `uid == 0`.
 */
object RootSandboxManager {
    private const val TAG = "RootSandboxManager"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probeMutex = Mutex()
    private val syncLock = Any()

    private val _snapshot = MutableStateFlow(RootSandboxSnapshot())
    val snapshot: StateFlow<RootSandboxSnapshot> = _snapshot.asStateFlow()

    val isRootActive: Boolean
        get() = _snapshot.value.status == SandboxRuntimeStatus.ACTIVE_ROOT

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentProvider: RootProvider? = null

    /**
     * Bind the application context and kick off an asynchronous root probe on
     * [Dispatchers.IO]. Safe to call multiple times.
     */
    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        scope.launch {
            refresh(appCtx)
        }
    }

    /**
     * Re-probe all root providers under a mutex on [Dispatchers.IO] and publish
     * the updated [RootSandboxSnapshot].
     */
    suspend fun refresh(context: Context? = null): RootSandboxSnapshot {
        if (context != null) appContext = context.applicationContext
        return probeMutex.withLock {
            withContext(Dispatchers.IO) {
                probeLocked()
            }
        }
    }

    /**
     * Synchronous refresh for non-coroutine background worker threads (e.g.
     * [com.openminis.app.sandbox.NativeOffloadHandler]). Do NOT call on UI thread.
     */
    fun refreshSync(context: Context? = null): RootSandboxSnapshot {
        if (context != null) appContext = context.applicationContext
        return probeLocked()
    }

    /**
     * Fast synchronous probe executed only when status is still [SandboxRuntimeStatus.CHECKING]
     * (used on first shell boot so the very first command can enter Real Root Chroot).
     */
    fun probeSyncIfUnchecked(context: Context? = null): RootSandboxSnapshot {
        if (context != null) appContext = context.applicationContext
        val existing = _snapshot.value
        if (existing.status != SandboxRuntimeStatus.CHECKING) return existing
        synchronized(syncLock) {
            val rechecked = _snapshot.value
            if (rechecked.status != SandboxRuntimeStatus.CHECKING) return rechecked
            return probeLocked()
        }
    }

    /** Returns the currently active [RootProvider], or `null` when in standard PRoot mode. */
    fun activeProvider(): RootProvider? = if (isRootActive) currentProvider else null

    /** Execute a shell script as `uid=0` using the active [RootProvider]. */
    fun execRoot(
        shellScript: String,
        timeoutMs: Long = 15_000L,
        globalMountNamespace: Boolean = true,
    ): RootExecResult {
        if (_snapshot.value.status == SandboxRuntimeStatus.CHECKING) {
            probeSyncIfUnchecked()
        }
        val provider = activeProvider() ?: return RootExecResult(
            exitCode = 126,
            stdout = "",
            stderr = "Root sandbox is not active (status=${_snapshot.value.status})",
        )
        return provider.exec(
            shellScript = shellScript,
            timeoutMs = timeoutMs,
            globalMountNamespace = globalMountNamespace,
        )
    }

    /**
     * Build a [ProcessBuilder]-ready argv vector that executes [shellScript] as
     * `uid=0` via the active provider, or `null` if root is inactive or the
     * active provider does not support direct child process spawning.
     */
    fun buildRootProcessCommand(
        shellScript: String,
        globalMountNamespace: Boolean = true,
    ): List<String>? {
        if (_snapshot.value.status == SandboxRuntimeStatus.CHECKING) {
            probeSyncIfUnchecked()
        }
        val provider = activeProvider() ?: return null
        val cmd = provider.buildRootCommand(shellScript, globalMountNamespace)
        return cmd.takeIf { it.isNotEmpty() }
    }

    /** Internal access to the bound application context for staging temp files. */
    internal fun appContextOrNull(): Context? = appContext

    /**
     * Pure JVM-testable provider selector: probes candidates in descending
     * [RootProvider.priority] order and returns the first provider that confirms
     * `available == true && uid == 0`.
     */
    internal fun selectBestProvider(
        providers: List<RootProvider>,
    ): Pair<RootProvider, RootProbeResult>? {
        for (provider in providers.sortedByDescending { it.priority }) {
            val result = try {
                provider.probe()
            } catch (_: Throwable) {
                continue
            }
            if (result.available && result.uid == 0) {
                return provider to result
            }
        }
        return null
    }

    private fun probeLocked(): RootSandboxSnapshot = synchronized(syncLock) {
        val allProviders = buildProviderList()
        val ordered = allProviders.sortedByDescending { it.priority }
        val errors = mutableListOf<String>()

        var winner: Pair<RootProvider, RootProbeResult>? = null
        for (provider in ordered) {
            val result = try {
                provider.probe()
            } catch (t: Throwable) {
                RootProbeResult(available = false, error = t.message ?: t.javaClass.simpleName)
            }
            if (result.available && result.uid == 0) {
                winner = provider to result
                break
            } else if (!result.error.isNullOrBlank()) {
                errors.add("${provider.id}: ${result.error}")
            }
        }

        val now = System.currentTimeMillis()
        val prev = _snapshot.value
        val next = if (winner != null) {
            val (provider, probe) = winner
            currentProvider = provider
            val canSpawnProcess = provider.buildRootCommand("true", true).isNotEmpty()
            RootSandboxSnapshot(
                status = SandboxRuntimeStatus.ACTIVE_ROOT,
                providerId = provider.id,
                providerName = probe.backendLabel.ifBlank { provider.displayName },
                suPath = probe.suPath,
                uid = probe.uid,
                selinuxContext = probe.selinuxContext,
                hostRootMounted = canSpawnProcess,
                lastCheckedAtMs = now,
                lastError = null,
            )
        } else {
            currentProvider = null
            RootSandboxSnapshot(
                status = SandboxRuntimeStatus.STANDARD_PROOT,
                providerId = null,
                providerName = "",
                suPath = null,
                uid = -1,
                selinuxContext = "",
                hostRootMounted = false,
                lastCheckedAtMs = now,
                lastError = errors.firstOrNull() ?: "No root provider available",
            )
        }

        _snapshot.value = next
        if (prev.status != next.status || prev.providerId != next.providerId) {
            AppLogger.info(
                TAG,
                "status=${next.status} provider=${next.providerId ?: "none"} " +
                    "name='${next.providerName}' su=${next.suPath ?: "-"} " +
                    "hostRootMounted=${next.hostRootMounted} error=${next.lastError ?: "-"}",
            )
        }
        next
    }

    private fun buildProviderList(): List<RootProvider> =
        ExternalTempRootRegistry.providers() + listOf(
            SuBinaryRootProvider(),
            SuiRootProvider(),
        )
}
